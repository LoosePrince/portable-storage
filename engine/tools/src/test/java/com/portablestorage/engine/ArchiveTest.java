package com.portablestorage.engine;

import com.portablestorage.engine.Stock.*;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class ArchiveTest {
    @TempDir Path root;
    @Test void interruptedArchiveStaysQuarantinedEvenWhenSplitIntoMoreBatches() throws Exception {
        var source = root.resolve("aborted.mv");
        var archive = root.resolve("aborted.archive");
        var target = root.resolve("copy.mv");
        var world = UUID.randomUUID();
        try (var store = MvWarehouseStore.create(source,world)) {
            var metadata = new Bytes(new byte[]{1});
            store.commit(1,new Batch(List.of(),Map.of(UUID.randomUUID(),metadata,UUID.randomUUID(),metadata),Set.of()));
            store.abort();
        }
        Archive.export(source,archive);
        Archive.restore(archive,target);
        try (var check = MvWarehouseStore.inspect(target)) {
            assertEquals(1,check.sequence());
            assertTrue(check.interrupted());
        }
        assertThrows(IllegalStateException.class, () -> MvWarehouseStore.open(target,world));
    }

    @Test void displacedIdentityRetainsEmptyProbeSlot() throws Exception {
        var source=root.resolve("source.mv");
        var world=UUID.randomUUID();
        var owner=UUID.randomUUID();
        var live=new Variant(Kind.ITEM,"test:live","live",List.of(),new Bytes(new byte[]{2}),1,false);
        var prior=new Variant(Kind.ITEM,"test:old","old",List.of(),new Bytes(new byte[]{1}),1,false);
        long slot=live.fingerprint();
        var key=new Key(owner,slot+1);
        // Force a collision in the fixture without having to generate a SHA prefix collision.
        try (var store=MvWarehouseStore.create(source,world)) {
            var first=new Key(owner,slot);
            var balance=new Balance(5,2,1);
            store.commit(1,new Batch(List.of(new Change(first,prior,Balance.EMPTY,balance),
                    new Change(key,live,Balance.EMPTY,new Balance(7,4,2))),Map.of(),Set.of()));
            store.commit(2,new Batch(List.of(new Change(first,null,balance,Balance.EMPTY)),Map.of(),Set.of()));
        }
        var backup=root.resolve("backup");
        var target=root.resolve("copy.mv");
        Archive.export(source,backup);
        Archive.restore(backup,target);
        try (var store=MvWarehouseStore.open(target,world);var view=store.snapshot()) {
            assertEquals(key.id(),view.resolve(live));
            assertEquals(prior,view.variant(slot));
            assertEquals(1,view.byAmount(owner,0,5).total());
            assertEquals(7,view.balance(key).amount());
            assertEquals(Balance.EMPTY,view.balance(new Key(owner,slot)));
        }
    }

    private Path compressed(byte[] decoded) throws Exception {
        var bytes=new java.io.ByteArrayOutputStream();
        try (var out=new java.util.zip.GZIPOutputStream(bytes)) {out.write(decoded);}
        bytes.write(java.security.MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray()));
        return Files.write(Files.createTempFile(root,"fixture",".gz"),bytes.toByteArray());
    }

    @Test void rejectsInvalidDataEvenWithMatchingChecksum() throws Exception {
        var source=root.resolve("sample.mv");
        var backup=root.resolve("backup");
        var target=root.resolve("restored.mv");
        var variant=new Variant(Kind.ITEM,"test:item","stone",List.of(),new Bytes(new byte[]{1}),1,false);
        try (var store=MvWarehouseStore.create(source,UUID.randomUUID())) {
            var key=new Key(UUID.randomUUID(),variant.fingerprint());
            store.commit(1,new Batch(List.of(new Change(key,variant,Balance.EMPTY,new Balance(7,0,1))),Map.of(),Set.of()));
        }
        Archive.export(source,backup);
        assertThrows(FileAlreadyExistsException.class,()->Archive.export(source,backup));
        byte[] original;
        try (var in=new java.util.zip.GZIPInputStream(Files.newInputStream(backup))) {original=in.readAllBytes();}
        // Header 33 bytes, UUID 16, empty metadata length 4, row 32, definition flag 1.
        for (var mutation:List.<java.util.function.Consumer<java.nio.ByteBuffer>>of(
                b->b.putInt(0,123), b->b.put(28,(byte)2), b->b.putInt(49,Integer.MAX_VALUE),
                b->b.putLong(61,-1), b->b.put(85,(byte)0), b->b.put(85,(byte)2),
                b->b.putInt(92,Integer.MAX_VALUE), b->b.put(96,(byte)0xff))) {
            byte[] bad=original.clone();
            mutation.accept(java.nio.ByteBuffer.wrap(bad));
            var file=compressed(bad);
            assertThrows(java.io.IOException.class,()->Archive.restore(file,target));
            assertFalse(Files.exists(target));
        }
        for (int size:List.of(original.length-1,original.length+1)) {
            var file=compressed(Arrays.copyOf(original,size));
            assertThrows(java.io.IOException.class,()->Archive.restore(file,target));
        }
        var repeated=java.nio.ByteBuffer.allocate(2*original.length-33);
        repeated.put(original).put(original,33,original.length-33).putInt(29,2);
        var duplicate=compressed(repeated.array());
        assertThrows(java.io.IOException.class,()->Archive.restore(duplicate,target));
        repeated.putLong(original.length,12345L);
        var redefined=compressed(repeated.array());
        assertThrows(java.io.IOException.class,()->Archive.restore(redefined,target));
        assertThrows(java.io.IOException.class,()->Archive.restore(backup,target,original.length-1));
        assertFalse(Files.exists(target));
        Archive.restore(backup,target,original.length);
        try (var files=Files.list(root)) { assertFalse(files.anyMatch(Files::isDirectory)); }
    }

    @Test void packStageAccountsForHolesAndObsoletePages() {
        long threshold = 8L << 20;
        assertFalse(new MvWarehouseStore.Space(threshold - 1,1,1,50,50,0,Map.of()).shouldPackStage());
        assertFalse(new MvWarehouseStore.Space(threshold,1,1,100,95,0,Map.of()).shouldPackStage());
        assertTrue(new MvWarehouseStore.Space(threshold,1,1,94,100,0,Map.of()).shouldPackStage());
        assertTrue(new MvWarehouseStore.Space(threshold,1,1,100,94,0,Map.of()).shouldPackStage());
        assertTrue(new MvWarehouseStore.Space(threshold,1,1,97,97,0,Map.of()).shouldPackStage());
    }

    @Test void denseRecoverySkipsRedundantCopyAndRetainsQuarantine() throws Exception {
        var source=root.resolve("large.mv");
        var world=UUID.randomUUID();
        var owner=UUID.randomUUID();
        var meta=new Bytes(new byte[]{42});
        var random=new Random(45);
        var rows=new ArrayList<Change>();
        try (var store=MvWarehouseStore.create(source,world)) {
            for (int i=1;i<=24576;i++) {
                var bytes=new byte[384];
                random.nextBytes(bytes);
                var v=new Variant(Kind.ITEM,"test:item","stone "+i,List.of(),new Bytes(bytes),1,false);
                rows.add(new Change(new Key(owner,v.fingerprint()),v,Balance.EMPTY,new Balance(i,-i,i)));
                if (i%2048==0) store.commit(store.sequence()+1,
                        new Batch(rows.subList(i-2048,i),Map.of(owner,meta),Set.of()));
            }
        }
        var archive=root.resolve("large.archive");
        var target=root.resolve("clean.mv");
        Archive.export(source,archive);
        var result=Archive.restore(archive,target);
        assertTrue(result.stagedBytes() >= (8L << 20));
        assertEquals(-1,result.packedBytes(),"Dense staging database should not be copied twice");
        assertEquals(result.stagedBytes(),Files.size(target));
        try (var store=MvWarehouseStore.inspect(target);var view=store.snapshot()) {
            assertEquals(world,store.world());
            assertEquals(12,view.sequence());
            assertEquals(meta,view.metadata(owner));
            assertEquals(rows.size(),store.space(false).balances());
            for (var row:rows) {
                assertEquals(row.after(),view.balance(row.key()));
                assertEquals(row.variant(),view.variant(row.key().id()));
            }
        }
        try (var store=MvWarehouseStore.open(source,world)) { store.abort(); }
        var interrupted=root.resolve("aborted.archive");
        var quarantined=root.resolve("aborted.mv");
        Archive.export(source,interrupted);
        var aborted=Archive.restore(interrupted,quarantined);
        assertTrue(Files.size(quarantined)>8L<<20);
        assertEquals(-1,aborted.packedBytes());
        assertEquals(aborted.stagedBytes(),Files.size(quarantined));
        assertThrows(IllegalStateException.class,()->MvWarehouseStore.open(quarantined,world));
        try (var files=Files.list(root)) { assertFalse(files.anyMatch(Files::isDirectory)); }
    }

    @Test void originalUncompressedArchiveIsStillReadable() throws Exception {
        var archive=root.resolve("legacy");
        var target=root.resolve("copy.mv");
        var digest=java.security.MessageDigest.getInstance("SHA-256");
        var world=UUID.randomUUID();
        var owner=UUID.randomUUID();
        var variant=new Variant(Kind.ITEM,"test:item","old",List.of(),new Bytes(new byte[]{7}),42,false);
        try (var raw=new java.security.DigestOutputStream(Files.newOutputStream(archive),digest);
             var out=new java.io.DataOutputStream(raw)) {
            out.writeInt(0x50535703);
            out.writeLong(world.getMostSignificantBits());out.writeLong(world.getLeastSignificantBits());
            out.writeLong(9);out.writeBoolean(false);out.writeInt(1);
            out.writeLong(owner.getMostSignificantBits());out.writeLong(owner.getLeastSignificantBits());
            out.writeInt(0);
            out.writeLong(variant.fingerprint());out.writeLong(11);out.writeLong(31);out.writeLong(5);
            out.writeByte(0);out.writeInt(42);out.writeBoolean(false);
            out.writeInt(9);out.writeBytes("test:item");out.writeInt(3);out.writeBytes("old");
            out.writeInt(0);out.writeInt(1);out.writeByte(7);out.writeLong(0);
            raw.on(false);out.write(digest.digest());
        }
        Archive.restore(archive,target);
        try (var store=MvWarehouseStore.open(target,world);var view=store.snapshot()) {
            assertEquals(9,view.sequence());
            assertEquals(variant,view.variant(variant.fingerprint()));
            assertEquals(new Balance(11,31,5),view.balance(new Key(owner,variant.fingerprint())));
        }
    }

    @Test void restoredIndexesMatchOriginalAcrossSignedOwners() throws Exception {
        var source=root.resolve("orders.mv");
        var archive=root.resolve("orders.archive");
        var target=root.resolve("orders-copy.mv");
        var world=UUID.randomUUID();
        var owners=List.of(new UUID(7,1),new UUID(-5,3),new UUID(0,-1));
        var changes=new ArrayList<Change>();
        for (int i=1;i<=350;i++) {
            var v=new Variant(Kind.ITEM,"game:m"+(i%5),"苹果"+(i%7),List.of("line"),
                    new Bytes(java.nio.ByteBuffer.allocate(4).putInt(i).array()),2,i%3==0);
            for(UUID owner:owners) if ((i+owner.getMostSignificantBits())%4!=0) {
                changes.add(new Change(new Key(owner,v.fingerprint()),v,Balance.EMPTY,
                        new Balance(i==350?Long.MAX_VALUE:i%11+1,i%13-6,i)));
            }
        }
        try (var store=MvWarehouseStore.create(source,world)) {
            store.commit(1,new Batch(changes,Map.of(),Set.of()));
        }
        Archive.export(source,archive);
        Archive.restore(archive,target);
        try (var before=MvWarehouseStore.inspect(source);var after=MvWarehouseStore.inspect(target);
             var a=before.snapshot();var b=after.snapshot()) {
            for(UUID owner:owners) for(boolean asc:List.of(false,true)) {
                for(int mode=0;mode<4;mode++) {
                    assertArrayEquals(a.sorted(owner,mode,asc,0,512).ids(),b.sorted(owner,mode,asc,0,512).ids());
                }
                for(boolean food:List.of(true,false)) {
                    assertEquals(a.candidates(owner,null,food,asc,0,512),b.candidates(owner,null,food,asc,0,512));
                }
                assertEquals(a.candidates(owner,"game:m3",false,asc,0,512),b.candidates(owner,"game:m3",false,asc,0,512));
            }
        }
    }

    @Test void sharedPayloadWrittenOnceAndRestoredForEveryOwner() throws Exception {
        var source=root.resolve("shared.mv");var archive=root.resolve("shared");var target=root.resolve("copy.mv");
        var world=UUID.randomUUID();
        byte[] payload=new byte[256*1024];
        new Random(17).nextBytes(payload);
        var variant=new Variant(Kind.ITEM,"game:a","苹果",List.of("same"),new Bytes(payload),9,true);
        var changes=new ArrayList<Change>();
        for (int i=1;i<=10;i++) changes.add(new Change(new Key(new UUID(0,i),variant.fingerprint()),variant,
                Balance.EMPTY,new Balance(i,50,i)));
        try (var store=MvWarehouseStore.create(source,world)) {
            store.commit(1,new Batch(changes,Map.of(),Set.of()));
        }
        Archive.export(source,archive);
        assertTrue(Files.size(archive)<payload.length+4096);
        Archive.restore(archive,target);
        try (var store=MvWarehouseStore.open(target,world);var view=store.snapshot()) {
            assertEquals(1,store.space(false).variants());
            assertEquals(variant,view.variant(variant.fingerprint()));
            for (var change:changes) assertEquals(change.after(),view.balance(change.key()));
        }
    }
    @Test void roundTripAndCorruption()throws Exception {
        var path=root.resolve("source.mv");var archive=root.resolve("export");var target=root.resolve("copy.mv");
        var world=UUID.randomUUID();var owner=UUID.randomUUID();
        var meta=new Bytes(new byte[]{3,5});
        var v=new Variant(Kind.ITEM,"game:test","测试",List.of("a"),meta,1,false);
        var key=new Key(owner,v.fingerprint());var balance=new Balance(Long.MAX_VALUE,14,37);
        try(var store=MvWarehouseStore.create(path,world)) {
            store.commit(1,new Batch(List.of(new Change(key,v,Balance.EMPTY,balance)),Map.of(owner,meta),Set.of()));
            store.commit(2,new Batch(List.of(),Map.of(owner,meta),Set.of()));
        }
        Archive.export(path,archive);Archive.restore(archive,target);
        try(var store=MvWarehouseStore.open(target,world);var view=store.snapshot()) {
            assertEquals(2,view.sequence());
            assertEquals(meta,view.metadata(owner));assertEquals(v,view.variant(key.id()));assertEquals(balance,view.balance(key));
        }
        assertThrows(FileAlreadyExistsException.class,()->Archive.restore(archive,path));
        byte[] bytes=Files.readAllBytes(archive);bytes[bytes.length-1]^=1;
        var damaged=Files.write(root.resolve("damaged"),bytes);var rejected=root.resolve("invalid.mv");
        assertThrows(java.io.IOException.class,()->Archive.restore(damaged,rejected));
        assertFalse(Files.exists(rejected));
    }
}
