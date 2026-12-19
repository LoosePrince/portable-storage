package com.portablestorage.engine;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import com.portablestorage.engine.Stock.*;

class MvWarehouseStoreTest {
    @TempDir Path temp;
    final UUID world=UUID.randomUUID(), player=UUID.randomUUID();
    final Variant v=new Variant(Kind.ITEM,"game:a","苹果",List.of("line"),new Bytes(new byte[]{7,8}),42,true);
    final Key k=new Key(player,v.fingerprint());
    final Balance one=new Balance(1,2,3), two=new Balance(2,3,3);
    Batch batch(Balance before,Balance after) {
        return new Batch(List.of(new Change(k,v,before,after)),Map.of(player,new Bytes(new byte[]{(byte)after.amount()})),Set.of());
    }
    @Test void startupPackingAccountsForGapsAndObsoletePages() {
        long limit = 64L << 20;
        assertTrue(new MvWarehouseStore.Space(limit, 100, 100, 42, 80, 3000, Map.of()).shouldPackAtStartup());
        assertFalse(new MvWarehouseStore.Space(limit, 100, 100, 50, 70, 3000, Map.of()).shouldPackAtStartup());
        assertFalse(new MvWarehouseStore.Space(limit - 1, 100, 100, 10, 10, 3000, Map.of()).shouldPackAtStartup());
        assertTrue(new MvWarehouseStore.Space(limit, 100, 201, 100, 99, 3000, Map.of()).shouldPackAtStartup());
        assertTrue(new MvWarehouseStore.Space(8L << 20, 0, 1, 100, 99, 3000, Map.of()).shouldPackAtStartup());
        assertFalse(new MvWarehouseStore.Space(limit, 0, 0, 5, 10, 3000, Map.of()).shouldPackAtStartup());
    }
    @Test void snapshotsAndReopen() {
        var file=temp.resolve("test.mv");
        try(var s=MvWarehouseStore.create(file,world)) {
            s.commit(1,batch(Balance.EMPTY,one));
            try(var prev=s.snapshot()) {
                s.commit(2,batch(one,two));
                assertEquals(one,prev.balance(k));
                assertEquals(1,prev.metadata(player).copy()[0]);
                assertEquals(v,prev.variant(k.id()));
                assertEquals(1,prev.sequence());
                assertThrows(ConcurrentModificationException.class,()->s.commit(3,batch(one,two)));
                try(var current=s.snapshot()) {
                    assertEquals(two,current.balance(k));
                    assertEquals(2,current.metadata(player).copy()[0]);
                    assertEquals(2,current.sequence());
                }
            }
        }
        assertThrows(IllegalStateException.class,()->MvWarehouseStore.open(file,UUID.randomUUID()));
        try(var s=MvWarehouseStore.open(file,world);var read=s.snapshot()) {
            assertEquals(2,s.sequence());
            assertEquals(two,read.balance(k));
            assertFalse(read.entries(UUID.randomUUID(),0).hasNext());
            assertEquals(k,read.entries(player,0).next().key());
            assertEquals(v,read.variant(k.id()));
        }
    }
    @Test void candidateRankTracksChangesAndClear() {
        var file=temp.resolve("choices.mv");
        var other=new Variant(Kind.ITEM,"game:a","b",List.of(),new Bytes(new byte[]{5}),42,true);
        var key=new Key(player,other.fingerprint());
        var more=new Balance(5,4,4);
        try(var store=MvWarehouseStore.create(file,world)) {
            store.commit(1,batch(Balance.EMPTY,one));
            store.commit(2,new Batch(List.of(new Change(key,other,Balance.EMPTY,more)),Map.of(),Set.of()));
            try(var view=store.snapshot()) {
                assertEquals(key,view.candidates(player,"game:a",false,true,0,1).get(0).key());
                assertEquals(k,view.candidates(player,null,true,true,1,10).get(0).key());
                assertTrue(view.candidates(player,"game:b",false,false,0,10).isEmpty());
                store.commit(3,batch(one,new Balance(10,8,3)));
                assertEquals(key,view.candidates(player,null,true,true,0,1).get(0).key());
            }
        }
        try(var store=MvWarehouseStore.open(file,world);var view=store.snapshot()) {
            assertEquals(k,view.candidates(player,null,true,true,0,1).get(0).key());
            store.commit(4,new Batch(List.of(),Map.of(),Set.of(player)));
            try(var cleared=store.snapshot()) {
                assertTrue(cleared.candidates(player,null,true,true,0,1).isEmpty());
                assertTrue(cleared.candidates(player,null,false,false,0,1).isEmpty());
            }
        }
    }
    @Test void tinyBatchesShareBlocksAcrossReopenAndRollback() {
        Path file = temp.resolve("small.mv");
        long[] ids = new long[130];
        for (int round=0;round<2;round++) {
            try (var store=round==0 ? MvWarehouseStore.create(file,world) : MvWarehouseStore.open(file,world);
                 var old=store.snapshot()) {
                for (int i=65*round;i<65*(round+1);i++) {
                    var variant=new Variant(Kind.ITEM,"game:x","Sample "+i,List.of("same","same"),
                            new Bytes(new byte[]{9,(byte)i}),42,false);
                    ids[i]=variant.fingerprint();
                    var put=new Change(new Key(player,ids[i]),variant,Balance.EMPTY,one);
                    store.commit(i+1,new Batch(List.of(put),Map.of(),Set.of()));
                }
                assertEquals(65*round,old.textCandidates("same",(buf,pos,n)->true,200,()->false).length);
                var duplicate=new Change(k,v,Balance.EMPTY,one);
                assertThrows(ConcurrentModificationException.class,()->store.commit(store.sequence()+1,
                        new Batch(List.of(duplicate,duplicate),Map.of(),Set.of())));
            }
        }
        try (var store=MvWarehouseStore.inspect(file); var view=store.snapshot()) {
            assertArrayEquals(ids,view.textCandidates("same",(buf,pos,n)->true,200,()->false));
            assertEquals(0,view.textCandidates("impossible",(buf,pos,n)->false,200,()->false).length);
            assertNull(view.variant(k.id()));
            assertTrue(store.space(true).pageBytes().get("textMasks") < 4096);
        }
    }

    @Test void packPrunesOrphansButRetainsSharedRowsAndMetadata() throws Exception {
        Path source = temp.resolve("source.mv"), packed = temp.resolve("packed.mv");
        UUID other = UUID.randomUUID();
        var shared = new Key(other,k.id());
        var extreme = new Balance(Long.MAX_VALUE,Long.MIN_VALUE,Long.MAX_VALUE);
        var deleted = new Variant(Kind.ITEM,"game:z","deleted",List.of("retired"),new Bytes(new byte[]{4}),42,false);
        var orphan = new Key(player,deleted.fingerprint());
        try (var store = MvWarehouseStore.create(source,world)) {
            store.commit(1,batch(Balance.EMPTY,one));
            store.commit(2,new Batch(List.of(new Change(shared,v,Balance.EMPTY,extreme),
                    new Change(orphan,deleted,Balance.EMPTY,two)),Map.of(),Set.of()));
            store.commit(3,new Batch(List.of(),Map.of(),Set.of(player)));
        }
        Path original = Files.copy(source,temp.resolve("original.mv"));
        MvWarehouseStore.pack(source,packed);
        assertEquals(-1,Files.mismatch(source,original));
        assertThrows(FileAlreadyExistsException.class,()->MvWarehouseStore.pack(source,packed));
        assertThrows(FileAlreadyExistsException.class,()->MvWarehouseStore.pack(source,source));
        try (var store = MvWarehouseStore.open(packed,world); var view = store.snapshot()) {
            assertEquals(3,view.sequence());
            assertEquals(Set.of(player,other),view.owners());
            assertArrayEquals(new byte[]{1},view.metadata(player).copy());
            assertEquals(1,store.space(false).variants());
            assertEquals(extreme,view.balance(shared));
            assertNull(view.variant(orphan.id()));
            assertEquals(v,view.variant(k.id()));
            assertEquals(shared,view.candidates(other,null,true,true,0,1).get(0).key());
            for(int mode=0;mode<4;mode++) assertArrayEquals(new long[]{k.id()},view.sorted(other,mode,true,0,1).ids());
            assertArrayEquals(new long[]{k.id()},view.textCandidates("",(buf,pos,length)->true,10,()->false));
            store.commit(4,new Batch(List.of(new Change(shared,null,extreme,two)),Map.of(),Set.of()));
            assertEquals(extreme,view.balance(shared));
        }
        try (var store = MvWarehouseStore.inspect(packed); var view = store.snapshot()) {
            assertEquals(two,view.balance(shared));
        }
    }

    @Test void oldSnapshotSurvivesReclamationAndAbort() throws Exception {
        Path file = temp.resolve("retained.mv");
        var store = MvWarehouseStore.create(file,world);
        try {
            store.commit(1,batch(Balance.EMPTY,one));
            try (var view = store.snapshot()) {
                var changes = new ArrayList<Change>();
                var random = new Random(3);
                for (int i=0;i<1024;i++) {
                    byte[] bytes = new byte[8192];
                    random.nextBytes(bytes);
                    var variant = new Variant(Kind.ITEM,"game:x","x",List.of(),new Bytes(bytes),42,false);
                    changes.add(new Change(new Key(player,variant.fingerprint()),variant,Balance.EMPTY,one));
                }
                store.commit(2,new Batch(changes,Map.of(),Set.of()));
                assertTrue(store.space(false).bytes() > (8L << 20));
                store.commit(3,batch(one,two));
                // Hold the old version past the physical retention interval.
                Thread.sleep(store.space(false).retentionMs()+50L);
                for(int i=4;i<=48;i++) store.commit(i,batch((i&1)==0?two:one,(i&1)==0?one:two));
                assertEquals(one,view.balance(k));
                assertEquals(1,view.byAmount(player,0,1).total());
                assertEquals(v,view.variant(k.id()));
            }
            store.commit(49,batch(one,two));
        } finally {store.abort();}
        assertThrows(java.io.IOException.class,()->MvWarehouseStore.pack(file,temp.resolve("invalid.mv")));
        assertFalse(Files.exists(temp.resolve("invalid.mv")));
        try(var check=MvWarehouseStore.inspect(file);var view=check.snapshot()) {
            assertTrue(check.interrupted());
            assertEquals(49,view.sequence());
            assertEquals(1025,view.byAmount(player,0,1).total());
            assertEquals(two,view.balance(k));
        }
    }

    private static final class FaultyFile extends org.h2.mvstore.SingleFileStore {
        boolean full,unsynced;
        FaultyFile() {super(new HashMap<>(Map.of("cacheSize",8,"autoCommitDelay",0)));}
        @Override protected void writeFully(org.h2.mvstore.SFChunk chunk,long pos,java.nio.ByteBuffer data) {
            if (full) throw new org.h2.mvstore.MVStoreException(org.h2.mvstore.DataUtils.ERROR_WRITING_FAILED,"Simulated disk full");
            super.writeFully(chunk,pos,data);
        }
        @Override public void sync() {
            if (unsynced) throw new org.h2.mvstore.MVStoreException(org.h2.mvstore.DataUtils.ERROR_WRITING_FAILED,"Simulated sync failure");
            super.sync();
        }
    }

    @Test void failedWriteOrSyncIsNeverAcknowledgedAndQuarantinesReopen() throws Exception {
        for(boolean full:List.of(true,false)) {
            var file=temp.resolve(full?"full.mv":"sync.mv");
            try(var store=MvWarehouseStore.create(file,world)) {store.commit(1,batch(Balance.EMPTY,one));}
            var input=new FaultyFile();
            try (var store=new MvWarehouseStore(file,world,false,false,input)) {
                input.full=full;
                input.unsynced=!full;
                assertThrows(RuntimeException.class,()->store.commit(2,batch(one,two)));
                assertEquals(1,store.sequence());
                assertThrows(IllegalStateException.class,store::snapshot);
                assertThrows(IllegalStateException.class,()->store.commit(2,batch(one,two)));
            }
            assertThrows(IllegalStateException.class,()->MvWarehouseStore.open(file,world));
            try(var check=MvWarehouseStore.inspect(file);var read=check.snapshot()) {
                assertTrue(check.interrupted());
                // A failed force may leave the complete newer version in the OS cache.
                assertTrue(read.sequence()==1 || !full && read.sequence()==2);
                assertEquals(read.sequence()==1?one:two,read.balance(k));
                assertEquals(read.sequence(),read.metadata(player).copy()[0]);
                assertArrayEquals(new long[]{k.id()},read.byAmount(player,0,1).ids());
            }
        }
    }

    @Test void failClosed() {
        var file=temp.resolve("test.mv");
        assertThrows(IllegalArgumentException.class,()->MvWarehouseStore.open(file,world));
        assertFalse(Files.exists(file));
        var s=MvWarehouseStore.create(file,world);
        s.commit(1,batch(Balance.EMPTY,one)); s.abort();
        assertThrows(IllegalStateException.class,()->MvWarehouseStore.open(file,world));
        try(var check=MvWarehouseStore.inspect(file);var read=check.snapshot()) {
            assertTrue(check.interrupted());
            assertEquals(one,read.balance(k));
        }
    }
}
