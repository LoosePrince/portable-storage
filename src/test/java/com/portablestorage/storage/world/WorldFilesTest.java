package com.portablestorage.storage.world;

import com.portablestorage.engine.*;
import com.portablestorage.engine.Stock.*;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class WorldFilesTest {
    @TempDir Path temp;
    @Test void onlyVerifiedDatabaseBecomesActive() throws IOException {
        Path world = Files.createDirectory(temp.resolve("world"));
        Path legacy = Files.writeString(world.resolve("old.dat"), "legacy");
        UUID owner = UUID.randomUUID();
        var importer = new WorldFiles.Importer() {
            boolean verified;
            public void load(Path source, WarehouseStore store) throws IOException {
                assertEquals(legacy,source);
                assertFalse(Files.exists(world.resolve("portable-storage.id")));
                store.commit(1,new Batch(List.of(),Map.of(owner,new Bytes(Files.readAllBytes(source))),Set.of()));
            }
            public void verify(WarehouseStore.Snapshot snapshot) throws IOException {
                assertArrayEquals(Files.readAllBytes(legacy),snapshot.metadata(owner).copy());
                verified = true;
            }
        };
        UUID id;
        try(var store=WorldFiles.open(world,List.of(legacy),importer)) {
            assertTrue(importer.verified);
            id=store.world();
            assertEquals("legacy",Files.readString(temp.resolve("world.pre-v3-"+id).resolve("old.dat")));
        }
        try(var store=WorldFiles.open(world,List.of(legacy),null)) { assertEquals(id,store.world()); }
        Path file=world.resolve("portable-storage-v3").resolve(id+".mv");
        Files.move(file,temp.resolve("removed.mv"));
        assertThrows(IllegalArgumentException.class,()->WorldFiles.open(world,List.of(legacy),importer));
        assertFalse(Files.exists(file));
        assertEquals("legacy",Files.readString(legacy));
    }
    @Test void migrationPreflightCountsExpandedBytesAndRejectsTruncatedGzipBeforeBackup() throws IOException {
        Path root = Files.createDirectory(temp.resolve("world"));
        Path file = root.resolve("legacy.dat");
        try (var gzip = new java.util.zip.GZIPOutputStream(Files.newOutputStream(file))) {
            byte[] block = new byte[65536];
            for (int i = 0; i < 256; i++) gzip.write(block);
        }
        assertTrue(Files.size(file) < 65536);
        assertEquals(16L << 20, WorldFiles.expandedSize(file));
        try (var channel = java.nio.channels.FileChannel.open(file, StandardOpenOption.WRITE)) {
            channel.truncate(channel.size() - 1);
        }
        assertThrows(IOException.class, () -> WorldFiles.open(root, List.of(file), null));
        try (var children = Files.list(temp)) { assertEquals(List.of(root), children.toList()); }
        try (var children = Files.list(root)) { assertEquals(List.of(file), children.toList()); }
    }

    @Test void concurrentOpenCannotReplaceOrResetActiveWarehouse() throws IOException {
        Path world = Files.createDirectory(temp.resolve("locked-world"));
        var owner = UUID.randomUUID();
        var first = new Bytes(new byte[]{1});
        var second = new Bytes(new byte[]{2});
        UUID identity;
        try (var writer = WorldFiles.open(world, List.of(), null)) {
            identity = writer.world();
            writer.commit(1, new Batch(List.of(), Map.of(owner, first), Set.of()));
            var active = world.resolve("portable-storage-v3/active");
            String manifest = Files.readString(active);
            assertThrows(RuntimeException.class, () -> {
                try (var duplicate = WorldFiles.open(world, List.of(), null)) {
                    fail("A second writer opened " + duplicate.world());
                }
            });
            assertEquals(manifest, Files.readString(active));
            try (var view = writer.snapshot()) { assertEquals(first, view.metadata(owner)); }
            writer.commit(2, new Batch(List.of(), Map.of(owner, second), Set.of()));
            WorldFiles.checkpoint(world, identity, writer.sequence());
        }
        try (var reopened = WorldFiles.open(world, List.of(), null); var view = reopened.snapshot()) {
            assertEquals(identity, reopened.world());
            assertEquals(2, view.sequence());
            assertEquals(second, view.metadata(owner));
        }
    }

    @Test void failedVerificationLeavesSourceAndNoActiveDatabase() throws IOException {
        var world=Files.createDirectory(temp.resolve("world"));
        var old=Files.writeString(world.resolve("old.dat"),"data");
        var importer=new WorldFiles.Importer() {
            public void load(Path source,WarehouseStore store) {}
            public void verify(WarehouseStore.Snapshot view) throws IOException {throw new IOException("interrupted");}
        };
        assertThrows(IOException.class,()->WorldFiles.open(world,List.of(old),importer));
        assertFalse(Files.exists(world.resolve("portable-storage.id")));
        assertFalse(Files.exists(world.resolve("portable-storage-v3")));
        assertEquals("data",Files.readString(old));
    }
    @Test void resumeVerifiedActivationOnlyWithMatchingSourceAndDatabase() throws IOException {
        for (String phase : List.of("receipt", "pending", "identity", "moved")) {
            Path root = Files.createDirectory(temp.resolve("world-" + phase));
            Path old = Files.writeString(root.resolve("old.dat"),"legacy");
            Path active = root.resolve("portable-storage-v3");
            UUID owner = UUID.randomUUID();
            Bytes metadata = new Bytes(new byte[]{1,2,3});
            var importer = new WorldFiles.Importer() {
                public void load(Path source, WarehouseStore store) {
                    store.commit(1,new Batch(List.of(),Map.of(owner,metadata),Set.of()));
                }
                public void verify(WarehouseStore.Snapshot snapshot) throws IOException {
                    assertEquals(metadata, snapshot.metadata(owner));
                    // Block the final rename with a nonempty directory after verification.
                    Files.writeString(Files.createDirectory(active).resolve("blocker"),"busy");
                }
            };
            assertThrows(IOException.class, () -> WorldFiles.open(root,List.of(old),importer));
            String id = Files.readString(root.resolve("portable-storage.id")).strip();
            Path stage = root.resolve(".warehouse-import-" + id);
            assertTrue(Files.isRegularFile(stage.resolve("verified")));
            Files.move(active, temp.resolve("blocker-" + phase));
            if (phase.equals("moved")) stage = Files.move(stage,active);
            if (phase.equals("receipt")) Files.move(root.resolve("portable-storage.id"), temp.resolve("saved-identity"));
            if (phase.equals("pending")) {
                Path pending = Files.move(root.resolve("portable-storage.id"), stage.resolve("identity"));
                var ambiguous = Files.createDirectory(root.resolve(".warehouse-import-" + UUID.randomUUID()));
                Files.writeString(ambiguous.resolve("verified"), "incomplete");
                assertThrows(IOException.class, () -> WorldFiles.open(root,List.of(old),null));
                Files.move(ambiguous, temp.resolve("ambiguous"));
                Files.writeString(pending, UUID.randomUUID() + "\n");
                assertThrows(IOException.class, () -> WorldFiles.open(root,List.of(old),null));
                Files.writeString(pending, id + "\n");
            }
            Files.writeString(old,"changed");
            assertThrows(IOException.class, () -> WorldFiles.open(root,List.of(old),null));
            Files.writeString(old,"legacy");
            Path db = stage.resolve(id + ".mv");
            Path original = Files.move(db,temp.resolve("saved-db-" + phase + ".mv"));
            Files.writeString(db,"changed");
            assertThrows(IOException.class, () -> WorldFiles.open(root,List.of(old),null));
            Files.move(original,db,StandardCopyOption.REPLACE_EXISTING);
            try (var store = WorldFiles.open(root,List.of(old),null); var snapshot = store.snapshot()) {
                assertEquals(id, store.world().toString());
                assertEquals(1, snapshot.sequence());
                assertEquals(metadata,snapshot.metadata(owner));
                assertFalse(Files.exists(active.resolve("verified")));
            }
            Files.move(active,root.resolve(".warehouse-import-" + id));
            assertThrows(IOException.class, () -> WorldFiles.open(root,List.of(old),null));
            assertFalse(Files.exists(active));
        }
    }

    @Test void finalSaveRefusesOlderDatabaseWithSameIdentity() throws IOException {
        Path world = Files.createDirectory(temp.resolve("world"));
        UUID id;
        try (var store = WorldFiles.open(world,List.of(),null)) { id = store.world(); }
        Path db = world.resolve("portable-storage-v3").resolve(id+".mv");
        Path old = Files.copy(db,temp.resolve("old.mv"));
        try (var store = WorldFiles.open(world,List.of(),null)) {
            store.commit(1,new Batch(List.of(),Map.of(UUID.randomUUID(),new Bytes(new byte[]{1})),Set.of()));
            WorldFiles.checkpoint(world,id,store.sequence());
        }
        try (var store = WorldFiles.open(world,List.of(),null)) { assertEquals(1,store.sequence()); }
        assertThrows(IOException.class,()->WorldFiles.checkpoint(world,id,0));
        assertThrows(IOException.class,()->WorldFiles.checkpoint(world,UUID.randomUUID(),2));
        Files.move(db,temp.resolve("latest.mv"));
        Files.move(old,db);
        assertThrows(IOException.class,()->WorldFiles.open(world,List.of(),null));
    }

    @Test void restartReclaimsDeletedVariantsOnlyAfterCheckpoint() throws IOException {
        var world=Files.createDirectory(temp.resolve("world"));
        var owner=UUID.randomUUID();
        var other=UUID.randomUUID();
        var metadata=new Bytes(new byte[]{7,5,3});
        var shared=new Variant(Kind.ITEM,"game:x","Shared",List.of(),new Bytes(new byte[]{3}),42,true);
        var balance=new Balance(11,2,3);
        var key=new Key(other,shared.fingerprint());
        UUID id;
        var random=new Random(324);
        try (var store=WorldFiles.open(world,List.of(),null)) {
            id=store.world();
            store.commit(1,new Batch(List.of(new Change(key,shared,Balance.EMPTY,balance),
                    new Change(new Key(owner,key.id()),shared,Balance.EMPTY,balance)),Map.of(owner,metadata),Set.of()));
            for(int i=0;i<33;i++) {
                var data=new byte[2<<20];
                random.nextBytes(data);
                var v=new Variant(Kind.ITEM,"game:x","Gone",List.of(),new Bytes(data),42,false);
                store.commit(i+2,new Batch(List.of(new Change(new Key(owner,v.fingerprint()),v,Balance.EMPTY,balance)),Map.of(),Set.of()));
            }
            store.commit(35,new Batch(List.of(),Map.of(),Set.of(owner)));
        }
        Path file=world.resolve("portable-storage-v3").resolve(id+".mv");
        assertTrue(Files.size(file)>=(64L<<20));
        try (var store=WorldFiles.open(world,List.of(),null)) {
            assertEquals(34,((MvWarehouseStore)store).space(false).variants());
            WorldFiles.checkpoint(world,id,store.sequence());
        }
        try (var store=WorldFiles.open(world,List.of(),null);var view=store.snapshot()) {
            assertEquals(35,view.sequence());
            assertTrue(Files.size(file)<(1L<<20));
            assertEquals(1,((MvWarehouseStore)store).space(false).variants());
            assertEquals(metadata,view.metadata(owner));
            assertFalse(view.entries(owner,0).hasNext());
            assertEquals(balance,view.balance(key));
            assertEquals(shared,view.variant(key.id()));
            assertEquals(key,view.candidates(other,null,true,true,0,1).getFirst().key());
            store.commit(36,new Batch(List.of(new Change(key,null,balance,Balance.EMPTY)),Map.of(),Set.of()));
            WorldFiles.checkpoint(world,id,36);
        }
        try (var store=WorldFiles.open(world,List.of(),null);var view=store.snapshot()) {
            assertEquals(36,view.sequence());
            assertEquals(Balance.EMPTY,view.balance(key));
        }
    }

    @Test void invalidManifestBlocksStartup() throws IOException {
        var world=Files.createDirectory(temp.resolve("world"));
        WorldFiles.open(world,List.of(),null).close();
        var manifest=world.resolve("portable-storage-v3/active");
        Files.writeString(manifest,Files.readString(manifest).replace("new","bad"));
        assertThrows(IOException.class,()->WorldFiles.open(world,List.of(),null));
    }
}
