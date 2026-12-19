package com.portablestorage.storage.world;

import com.portablestorage.component.PlayerWarehouse;
import com.portablestorage.engine.*;
import com.portablestorage.storage.key.ItemWarehouseKey;
import java.nio.file.Path;
import java.nio.file.Files;
import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.zip.GZIPOutputStream;
import net.minecraft.nbt.Tag;
import java.util.*;
import com.portablestorage.MinecraftTest;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class WorldInventoryTest extends MinecraftTest {
    @TempDir Path directory;
    private static ItemStack stack(int value,boolean reversed) {
        var item = new ItemStack(Items.STONE, 7);
        var tag = new CompoundTag();
        if (reversed) tag.putInt("b", 2);
        tag.putInt("a", value);
        if (!reversed) tag.putInt("b", 2);
        item.set(DataComponents.CUSTOM_DATA,CustomData.of(tag));
        return item;
    }
    private static ItemWarehouseKey namedStone(int i) {
        var stack = stack(i, false);
        stack.set(DataComponents.CUSTOM_NAME, net.minecraft.network.chat.Component.literal("石头 #" + i));
        return new ItemWarehouseKey(stack);
    }

    // V2 stores a compound list inside a length-prefixed byte array. Spool the fixture
    // outside the world so neither the test heap nor the backup holds a second inventory.
    private void writeLegacyWarehouse(Path legacy, UUID owner, int count) throws IOException {
        var blob = directory.resolve("rows.bin");
        try (var rows = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(blob)))) {
            rows.writeByte(Tag.TAG_COMPOUND);
            rows.writeInt(count);
            for (int i = 0; i < count; i++) {
                var row = namedStone(i).toNbt(registry);
                row.putLong("amount", i + 1L);
                row.putLong("lastTouched", 1700000000000L + i);
                row.write(rows);
            }
        }
        try (var out = new DataOutputStream(new GZIPOutputStream(new BufferedOutputStream(Files.newOutputStream(legacy))))) {
            out.writeByte(Tag.TAG_COMPOUND); out.writeUTF("");
            out.writeByte(Tag.TAG_COMPOUND); out.writeUTF("data");
            out.writeByte(Tag.TAG_INT); out.writeUTF("portablestorage_schema_version"); out.writeInt(1);
            out.writeByte(Tag.TAG_LIST); out.writeUTF("warehouses"); out.writeByte(Tag.TAG_COMPOUND); out.writeInt(1);
            out.writeByte(Tag.TAG_STRING); out.writeUTF("id"); out.writeUTF(owner.toString());
            out.writeByte(Tag.TAG_COMPOUND); out.writeUTF("data");
            out.writeByte(Tag.TAG_INT); out.writeUTF("warehouse_schema_version"); out.writeInt(2);
            out.writeByte(Tag.TAG_BYTE_ARRAY); out.writeUTF("unified_storage");
            out.writeInt(Math.toIntExact(Files.size(blob)));
            Files.copy(blob, out);
            for (int i = 0; i < 4; i++) out.writeByte(Tag.TAG_END);
        }
        System.out.printf("V2 rows=%d binaryBytes=%d gzipBytes=%d%n", count, Files.size(blob), Files.size(legacy));
        Files.delete(blob);
    }

    @Test void packedMinecraftComponentsSurviveMigration() throws IOException {
        Path root = Files.createDirectory(directory.resolve("component-import"));
        Path legacy = root.resolve("legacy.dat");
        UUID owner = UUID.randomUUID();
        var codec = new GameCodec(registry);
        int count = Integer.getInteger("warehouse.component.rows", 32768);
        writeLegacyWarehouse(legacy, owner, count);
        long start = System.nanoTime();
        UUID world;
        try (var store = WorldFiles.open(root, List.of(legacy), new LegacyImport(registry))) {
            world = store.world();
            System.out.printf("V2 activationMs=%d%n", (System.nanoTime() - start) / 1_000_000);
            WorldFiles.checkpoint(root, world, store.sequence());
        }
        assertEquals(-1L, Files.mismatch(legacy, directory.resolve("component-import.pre-v3-" + world).resolve("legacy.dat")));
        try (var store = WorldFiles.open(root, List.of(legacy), null); var snapshot = store.snapshot()) {
            assertEquals(world, store.world());
            assertEquals(count, snapshot.byAmount(owner, 0, 1).total());
            var metadata = GameCodec.tag(snapshot.metadata(owner));
            assertEquals(count, metadata.getInt("v3_types").orElseThrow());
            assertEquals(Long.toString(count * (count + 1L) / 2), metadata.getString("v3_sum").orElseThrow());
            long payloadBytes = 0;
            var seen = new BitSet(count);
            var entries = snapshot.entries(owner, 0);
            while (entries.hasNext()) {
                var entry = entries.next();
                int i = Math.toIntExact(entry.balance().ordinal() - 1);
                assertTrue(i >= 0 && i < count && !seen.get(i));
                seen.set(i);
                var expected = namedStone(i);
                var variant = snapshot.variant(entry.key().id());
                payloadBytes += variant.payload().length();
                assertEquals(codec.encode(expected).fingerprint(), entry.key().id());
                assertEquals(expected, codec.decode(variant));
                assertEquals(new Stock.Balance(i+1,1700000000000L+i,i+1), entry.balance());
            }
            assertEquals(count, seen.cardinality());
            var space = ((MvWarehouseStore)store).space(false);
            System.out.printf("MC rows=%d payloadBytes=%d activeBytes=%d chunkFill=%d%n",count,payloadBytes,space.bytes(),space.chunkFill());
            assertTrue(space.chunkFill() > 85);
            assertEquals(count,space.variants());
        }
    }
    @Test void legacyDuplicateAcrossBatchesUsesFinalBalanceForRanking() throws java.io.IOException {
        var root=java.nio.file.Files.createDirectory(directory.resolve("duplicates"));
        var legacy=root.resolve("old.dat");
        var owner=UUID.randomUUID();
        var rows=new net.minecraft.nbt.ListTag();
        for(int i=0;i<=4096;i++) {
            var row=new ItemWarehouseKey(stack(i%4096,false)).toNbt(registry);
            row.putLong("amount",i==4096?9:1);
            row.putLong("lastTouched",i);
            rows.add(row);
        }
        var data=new CompoundTag();
        data.putInt("warehouse_schema_version",2);
        data.put("unified_storage",rows);
        var entry=new CompoundTag();entry.putString("id",owner.toString());entry.put("data",data);
        var owners=new net.minecraft.nbt.ListTag();owners.add(entry);
        var saved=new CompoundTag();saved.put("warehouses",owners);
        var envelope=new CompoundTag();envelope.put("data",saved);
        net.minecraft.nbt.NbtIo.writeCompressed(envelope,legacy);
        try(var store=WorldFiles.open(root,List.of(legacy),new LegacyImport(registry));var view=store.snapshot()) {
            var id=view.resolve(new GameCodec(registry).encode(new ItemWarehouseKey(stack(0,false))));
            assertEquals(new Stock.Balance(10,4096,1),view.balance(new Stock.Key(owner,id)));
            assertEquals(4096,view.byAmount(owner,0,1).total());
            assertEquals(id,view.byAmount(owner,0,1).ids()[0]);
            assertEquals(id,view.sorted(owner,3,false,0,1).ids()[0]);
            assertEquals("4105",GameCodec.tag(view.metadata(owner)).getString("v3_sum").orElseThrow());
        }
    }

    @Test void migrateCompressedInventories() throws java.io.IOException {
        for (int format=1;format<=3;format++) {
            var root=java.nio.file.Files.createDirectory(directory.resolve("legacy"+format));
            var old=root.resolve("legacy.dat");
            var id=UUID.randomUUID();
            var key=new ItemWarehouseKey(stack(24,true));
            var data=new CompoundTag();
            var row=key.toNbt(registry);
            row.putBoolean("pinned",true);
            row.putLong("amount",13);
            row.putLong("lastTouched",42);
            var list=new net.minecraft.nbt.ListTag();
            list.add(row);list.add(row);
            if(format==1) {
                row.put("item",row.getCompoundOrEmpty("stack"));
                row.putLong("lastUpdated",42);row.putLong("count",13);
                data.put("storage",list);
            } else {
                data.putInt("warehouse_schema_version",2);
                if(format==2)data.put("unified_storage",list);
                else data.putByteArray("unified_storage",com.portablestorage.storage.core.BinaryTagList.encode(2,i->row));
            }
            var owner=new CompoundTag();owner.put("data",data);owner.putString("id",id.toString());
            var owners=new net.minecraft.nbt.ListTag();owners.add(owner);
            var saved=new CompoundTag();saved.put("warehouses",owners);
            var envelope=new CompoundTag();envelope.put("data",saved);
            net.minecraft.nbt.NbtIo.writeCompressed(envelope,old);
            try(var store=WorldFiles.open(root,List.of(old),new LegacyImport(registry));var read=store.snapshot()) {
                var balance=read.entries(id,0).next().balance();
                assertEquals(26,balance.amount());assertEquals(42,balance.touched());
                var tag=GameCodec.tag(read.metadata(id));
                assertEquals(1,tag.getInt("v3_types").orElseThrow());
                assertEquals(1,tag.getList("pinnedItems").orElseThrow().size());
            }
        }
    }
    @Test void oversizedRowPreservesFollowingSlotAndEncodedSize() {
        var huge=stack(3,false);
        var tag=new CompoundTag();tag.putByteArray("large",new byte[600*1024]);
        huge.set(DataComponents.CUSTOM_DATA,CustomData.of(tag));
        var rows=new ArrayList<com.portablestorage.storage.sync.WarehouseWireCodec.Record>();
        for(var item:List.of(stack(1,false),huge,stack(2,false))) {
            rows.add(new com.portablestorage.storage.sync.WarehouseWireCodec.Record(new ItemWarehouseKey(item),rows.size(),2,1,false));
        }
        var payload=new com.portablestorage.network.S2CWarehouseWindowPayload(0,3,rows,3,0,6,null);
        int actual=com.portablestorage.storage.sync.WarehouseWindowService.fit(payload);
        var buf=new net.minecraft.network.FriendlyByteBuf(io.netty.buffer.Unpooled.buffer());
        try {
            com.portablestorage.network.S2CWarehouseWindowPayload.CODEC.encode(buf,payload);
            assertEquals(actual,buf.writerIndex());
            assertTrue(actual<768*1024);
            var result=com.portablestorage.network.S2CWarehouseWindowPayload.CODEC.decode(buf);
            assertEquals(3,result.entries().size());
            assertEquals(Items.BARRIER,((ItemWarehouseKey)result.entries().get(1).key()).item());
            assertEquals(new ItemWarehouseKey(stack(2,false)),result.entries().get(2).key());
        } finally {buf.release();}
    }
    @Test void canonicalComponentOrderAndCount() {
        var codec = new GameCodec(registry);
        ItemWarehouseKey first = new ItemWarehouseKey(stack(1,false));
        ItemWarehouseKey second = new ItemWarehouseKey(stack(1,true).copyWithCount(2));
        assertEquals(first,second);
        assertEquals(codec.encode(first),codec.encode(second));
        assertEquals(second,codec.decode(codec.encode(first)));
        assertNotEquals(first,codec.decode(codec.encode(new ItemWarehouseKey(stack(2,false)))));
    }
    @Test void strictMetadataRejectsMalformedRowsAndPermissions() throws Exception {
        var owner = UUID.randomUUID();
        var tag = new CompoundTag();
        var source = new PlayerWarehouse(owner,null);
        var forbidden = UUID.randomUUID();
        source.setForbidden(forbidden,true);
        source.writeNbt(tag,registry);
        tag.putInt("v3_types",0);
        tag.putLong("v3_next",1);
        tag.putString("v3_sum","0");
        var tool = new com.portablestorage.storage.key.ToolWarehouseKey(2,stack(15,false));
        var row = tool.toNbt(registry);
        row.putLong("amount",1);
        var list = new net.minecraft.nbt.ListTag();
        list.add(row);
        tag.put("unified_storage",list);
        var restored = LegacyImport.validateMetadata(owner,tag,registry);
        assertEquals(1L,restored.getUnifiedStorageView().get(tool));
        assertTrue(restored.isForbidden(forbidden));
        var broken = tag.copy();
        broken.putString("forbiddenPlayers","wrong type");
        assertThrows(java.io.IOException.class,()->LegacyImport.validateMetadata(owner,broken,registry));
        var truncated = tag.copy();
        truncated.putByteArray("unified_storage",new byte[]{10,0,0,0,1});
        assertThrows(java.io.IOException.class,()->LegacyImport.validateMetadata(owner,truncated,registry));
        var impossible = tag.copy();
        impossible.putString("v3_sum","1");
        assertThrows(java.io.IOException.class,()->LegacyImport.validateMetadata(owner,impossible,registry));
        list.add(row.copy());
        assertThrows(java.io.IOException.class,()->LegacyImport.validateMetadata(owner,tag,registry));
    }

    @Test void middleAbortDiscardsChildAndItsFinalCallback() {
        var inventory = new PlayerWarehouse(UUID.randomUUID(),null);
        var item = stack(13,false);
        var callbacks = new java.util.concurrent.atomic.AtomicInteger();
        try (var outer = net.fabricmc.fabric.api.transfer.v1.transaction.Transaction.openOuter()) {
            inventory.participateIn(outer,callbacks::incrementAndGet);
            inventory.insertItemToUnified(item,5,false);
            try (var middle = outer.openNested()) {
                try (var child = middle.openNested()) {
                    inventory.participateIn(child,callbacks::incrementAndGet);
                    inventory.extractItemFromUnified(item,2,false);
                    child.commit();
                }
                assertEquals(3,inventory.getStoredItemAmount(item));
            }
            assertEquals(5,inventory.getStoredItemAmount(item));
            assertEquals(0,callbacks.get());
            outer.commit();
        }
        assertEquals(1,callbacks.get());
    }
    @Test void failedWriterRetainsUnacknowledgedItemsAndStopsTransfers() throws java.io.IOException {
        var worldId=UUID.randomUUID();
        var path=directory.resolve("writer-failure.mv");
        var store=MvWarehouseStore.create(path,worldId);
        var engine=new WarehouseEngine(store,null);
        var world=new WorldInventory(registry,engine,true);
        var player=new PlayerWarehouse(UUID.randomUUID(),world::changed);
        world.attach(player,new CompoundTag());
        world.enableFailureReports(directory, worldId);
        var pickaxe=new ItemStack(Items.IRON_PICKAXE);
        var sample=stack(7,false);
        assertTrue(player.setToolSlotStack(0,pickaxe));
        assertTrue(player.setExperience(22));
        assertEquals(4,player.insertItemToUnified(sample,4,false));
        world.flush(true);
        assertEquals(7,player.insertItemToUnified(sample,7,false));
        store.abort(); // make the next asynchronous commit fail
        world.flush(false);
        assertThrows(java.util.concurrent.CompletionException.class,()->engine.barrier().join());
        world.tick();
        assertFalse(world.ready());
        assertFalse(player.writable());
        assertTrue(world.hasPendingChanges());
        var failed=engine.failedCommits().getFirst();
        assertEquals(2,failed.sequence());
        assertEquals(11,failed.batch().changes().getFirst().after().amount());
        assertTrue(failed.batch().metadata().containsKey(player.getOwnerUuid()));
        assertEquals(0,player.extractItemFromUnified(sample,1,false));
        assertEquals(0,player.insertItemToUnified(sample,1,false));
        assertEquals(0,player.extractToolItemFromUnified(0,pickaxe,1,false));
        assertEquals(0,player.insertToolItemToUnified(1,pickaxe,1,false));
        assertFalse(player.setToolSlotStack(0, ItemStack.EMPTY));
        assertTrue(player.getToolSlotStack(0).is(Items.IRON_PICKAXE));
        assertFalse(player.setExperience(0));
        assertFalse(player.addExperience(-11));
        assertFalse(player.spendSharedExperience(11));
        assertEquals(22, player.getExperience());
        world.awaitFailureReport();
        try (var paths = java.nio.file.Files.list(directory)) {
            var files = paths.filter(p -> p.getFileName().toString().startsWith("failure-")).toList();
            assertEquals(1, files.size());
            String report = java.nio.file.Files.readString(files.getFirst());
            assertTrue(report.contains("world=" + worldId + " durable=1 submitted=2"));
            assertTrue(report.contains("unacknowledged sequence=2"));
            assertTrue(report.contains("metadata owner=" + player.getOwnerUuid()));
            assertTrue(report.contains("before=4 after=11"));
            assertTrue(report.endsWith("end\n"));
        }
        assertThrows(IllegalStateException.class,world::close);
        try (var check=MvWarehouseStore.inspect(path);var view=check.snapshot()) {
            assertTrue(check.interrupted());
            assertEquals(1,view.sequence());
            assertEquals(4,view.entries(player.getOwnerUuid(),0).next().balance().amount());
        }
    }

    @Test void failedReportDoesNotEnableWritesOrMarkDatabaseClean() {
        UUID worldId = UUID.randomUUID();
        var path = directory.resolve("diagnostics.mv");
        var store = MvWarehouseStore.create(path, worldId);
        var world = new WorldInventory(registry,new WarehouseEngine(store,null),true);
        world.enableFailureReports(directory.resolve("missing"),worldId);
        var player = new PlayerWarehouse(UUID.randomUUID(),world::changed);
        world.attach(player,new CompoundTag());
        assertTrue(player.setExperience(3));
        world.fail(new java.io.IOException("Simulated write failure"));
        world.awaitFailureReport();
        assertFalse(world.ready());
        assertFalse(player.addExperience(1));
        assertThrows(IllegalStateException.class, world::close);
        try (var check = MvWarehouseStore.inspect(path)) { assertTrue(check.interrupted()); }
    }

    @Test void metadataLargerThanQueueCommitsAllOwnersTogether() {
        var path = directory.resolve("oversize.mv");
        var id = UUID.randomUUID();
        var owners = List.of(UUID.randomUUID(),UUID.randomUUID());
        var world = new WorldInventory(registry,new WarehouseEngine(MvWarehouseStore.create(path,id),null),true);
        var tool = new ItemStack(Items.IRON_PICKAXE);
        var tag = new CompoundTag();
        tag.putByteArray("custom-payload",new byte[4<<20]);
        tool.set(DataComponents.CUSTOM_DATA,CustomData.of(tag));
        try {
            for (UUID owner : owners) {
                var player = new PlayerWarehouse(owner,world::changed);
                world.attach(player,new CompoundTag());
                player.setToolSlotStack(0,tool.copy());
                assertEquals(5,player.insertItemToUnified(stack(2,false),5,false));
            }
            world.tick();
            assertEquals(1,world.submitted());
            world.flush(true);
            assertFalse(world.hasPendingChanges());
        } finally { world.close(); }
        try (var store=MvWarehouseStore.open(path,id);var snapshot=store.snapshot()) {
            assertEquals(1,snapshot.sequence());
            long size=0;
            for (UUID owner : owners) {
                size+=snapshot.metadata(owner).length();
                var restored=new PlayerWarehouse(owner,null);
                restored.loadFromNbt(GameCodec.tag(snapshot.metadata(owner)),registry);
                assertTrue(ItemStack.isSameItemSameComponents(tool,restored.getToolSlotStack(0)));
                assertEquals(5,snapshot.entries(owner,0).next().balance().amount());
            }
            assertTrue(size>WarehouseEngine.DEFAULT_BUDGET);
        }
    }

    @Test void experienceRespectsBoundsAndNestedRollback() {
        var store = MvWarehouseStore.create(directory.resolve("experience.mv"), UUID.randomUUID());
        var world = new WorldInventory(registry,new WarehouseEngine(store,null),true);
        var player = new PlayerWarehouse(UUID.randomUUID(),world::changed);
        world.attach(player,new CompoundTag());
        try {
            assertThrows(IllegalArgumentException.class, () -> player.setExperience(-1));
            assertTrue(player.setExperience(Long.MAX_VALUE));
            assertThrows(ArithmeticException.class, () -> player.addExperience(1));
            player.beginUndoLog();
            assertTrue(player.spendSharedExperience(11));
            player.beginUndoLog();
            assertTrue(player.addExperience(-22));
            player.endUndoLog(false);
            assertEquals(Long.MAX_VALUE - 33, player.getExperience());
            player.endUndoLog(true);
            assertEquals(Long.MAX_VALUE, player.getExperience());
            assertTrue(player.spendSharedExperience(Long.MAX_VALUE));
            assertFalse(player.spendSharedExperience(1));
            assertEquals(0, player.getExperience());
        } finally { world.close(); }
    }

    @Test void toolExchangeRestoresOriginalSlotOnAbort() {
        var store = MvWarehouseStore.create(directory.resolve("tools.mv"),UUID.randomUUID());
        var world = new WorldInventory(registry,new WarehouseEngine(store,null),true);
        var player = new PlayerWarehouse(UUID.randomUUID(),world::changed);
        world.attach(player,new CompoundTag());
        try {
            player.setToolSlotStack(2,new ItemStack(Items.IRON_AXE));
            player.beginUndoLog();
            player.setToolSlotStack(2,new ItemStack(Items.IRON_PICKAXE));
            assertTrue(player.getToolSlotStack(2).is(Items.IRON_PICKAXE));
            player.endUndoLog(true);
            assertTrue(player.getToolSlotStack(2).is(Items.IRON_AXE));
            assertEquals(1, player.totalStoredAmount());
        } finally { world.close(); }
    }

    private static void finishCandidates(WorldInventory world) {
        world.engine().read(view->view.sequence()).join();
        for(int i=0;i<4;i++) world.tick();
    }

    @Test void independentPredicatesResumeDifferentPages() {
        var store=MvWarehouseStore.create(directory.resolve("candidates.mv"),UUID.randomUUID());
        var world=new WorldInventory(registry,new WarehouseEngine(store,null),true);
        var player=new PlayerWarehouse(UUID.randomUUID(),world::changed);
        world.attach(player,new CompoundTag());
        try {
            for(int i=0;i<32;i++) assertEquals(1,player.insertItemToUnified(stack(i,false),1,false));
            world.flush(true);
            java.util.function.Predicate<ItemStack> late=s->ItemStack.isSameItemSameComponents(s,stack(21,false));
            java.util.function.Predicate<ItemStack> early=s->ItemStack.isSameItemSameComponents(s,stack(2,false));
            assertNull(player.firstMatchingItem(late,false));
            finishCandidates(world);
            assertNull(player.firstMatchingItem(late,false));
            finishCandidates(world);
            assertNotNull(player.firstMatchingItem(late,false));
            assertNull(player.firstMatchingItem(early,false));
            finishCandidates(world);
            assertNotNull(player.firstMatchingItem(early,false));
            assertNotNull(player.firstMatchingItem(late,false));
            assertNull(player.firstOfItem(Items.STONE,true));
            finishCandidates(world);
            assertTrue(ItemStack.isSameItemSameComponents(stack(31,false),player.firstOfItem(Items.STONE,true).getItemStack()));
        } finally {world.close();}
    }

    @Test void staleCandidateCallbackCannotBecomeNewestPage() {
        var store=MvWarehouseStore.create(directory.resolve("stale-candidates.mv"),UUID.randomUUID());
        var world=new WorldInventory(registry,new WarehouseEngine(store,null),true);
        var player=new PlayerWarehouse(UUID.randomUUID(),world::changed);
        world.attach(player,new CompoundTag());
        try {
            player.insertItemToUnified(stack(1,false),1,false);
            world.flush(true);
            assertNull(player.firstOfItem(Items.STONE,true));
            world.engine().read(view->view.sequence()).join();
            player.insertItemToUnified(stack(2,false),1,false);
            world.flush(true);
            finishCandidates(world);
            assertNull(player.firstOfItem(Items.STONE,true));
            finishCandidates(world);
            assertTrue(ItemStack.isSameItemSameComponents(stack(2,false),player.firstOfItem(Items.STONE,true).getItemStack()));
        } finally {world.close();}
    }

    @Test void recipeCandidatesKeepComponentsAndRollback() {
        var store = MvWarehouseStore.create(directory.resolve("recipes.mv"),UUID.randomUUID());
        var world = new WorldInventory(registry,new WarehouseEngine(store,null),true);
        var player = new PlayerWarehouse(UUID.randomUUID(),world::changed);
        world.attach(player,new CompoundTag());
        var first = stack(11,false);
        var second = stack(22,false);
        try {
            player.insertItemToUnified(first,2,false);
            player.insertItemToUnified(second,1,false);
            world.flush(true);
            var stone = net.minecraft.world.item.crafting.Ingredient.of(Items.STONE);
            var plan = new com.portablestorage.logic.RecipeStock(player,List.of(stone,stone),List.of());
            plan.prepare();
            world.engine().read(view -> view.sequence()).join();
            assertTrue(plan.prepare());
            player.beginUndoLog();
            assertTrue(ItemStack.isSameItemSameComponents(second,plan.take(stone)));
            assertTrue(ItemStack.isSameItemSameComponents(first,plan.take(stone)));
            assertEquals(1,player.getStoredItemAmount(first));
            assertEquals(0,player.getStoredItemAmount(second));
            player.endUndoLog(true);
            assertEquals(2,player.getStoredItemAmount(first));
            assertEquals(1,player.getStoredItemAmount(second));
        } finally { world.close(); }
    }

    @Test void pendingColdTransferRevalidatesAndRunsAtMostOnce() {
        UUID owner = UUID.randomUUID(), id = UUID.randomUUID();
        Path path = directory.resolve("cold-menu.mv");
        ItemStack first = stack(27,false);
        var key = new ItemWarehouseKey(first);
        var source = new PlayerWarehouse(owner,null);
        var metadata = new CompoundTag();
        var world = new WorldInventory(registry,new WarehouseEngine(MvWarehouseStore.create(path,id),null),true);
        try {
            world.attach(source,metadata);
            assertEquals(10,source.insertItemToUnified(first,10,false));
            source.ledger().save(metadata);
        } finally { world.close(); }
        var read = new WorldInventory(registry,new WarehouseEngine(MvWarehouseStore.open(path,id),null),false);
        var warehouse = new PlayerWarehouse(owner,read::changed);
        read.attach(warehouse,metadata);
        try {
            var valid = new java.util.concurrent.atomic.AtomicBoolean(true);
            var calls = new java.util.concurrent.atomic.AtomicInteger();
            java.util.function.BooleanSupplier prepared = () -> warehouse.ledger().prepare(key);
            Runnable take = () -> {
                assertEquals(3,warehouse.extractItemFromUnified(first,3,false));
                calls.incrementAndGet();
            };
            read.whenPrepared(owner,valid::get,prepared,take);
            assertEquals(0,calls.get());
            valid.set(false);
            read.engine().read(snapshot -> snapshot.sequence()).join();
            for (int i=0; i<5; i++) read.tick();
            assertEquals(0,calls.get());
            assertEquals(10,warehouse.getStoredItemAmount(first));
            read.whenPrepared(owner,()->true,valid::get,take);
            read.cancelInteraction(owner);
            valid.set(true);
            read.tick();
            assertEquals(0,calls.get());
            valid.set(false);
            read.whenPrepared(owner,()->true,valid::get,()->fail("Superseded operation ran"));
            read.whenPrepared(owner,()->true,valid::get,take);
            valid.set(true);
            for (int i=0; i<5; i++) read.tick();
            assertEquals(1,calls.get());
            assertEquals(7,warehouse.getStoredItemAmount(first));
        } finally { read.close(); }
    }

    @Test void clearThenInsertRejectsDelayedReads() {
        UUID owner=UUID.randomUUID(), id=UUID.randomUUID();
        Path path=directory.resolve("clear.mv");
        var engine=new WarehouseEngine(MvWarehouseStore.create(path,id),null);
        var world=new WorldInventory(registry,engine,true);
        var player=new PlayerWarehouse(owner,world::changed);
        var ledger=world.attach(player,new CompoundTag());
        var item=stack(1,false);
        var key=new ItemWarehouseKey(item);
        var variant=world.codec().encode(key);
        var row=new Stock.Key(owner,variant.fingerprint());
        try {
            assertEquals(11,player.insertItemToUnified(item,11,false));
            world.flush(true);
            var stale=engine.read(view -> new WorldInventory.Loaded(view.variant(row.id()),view.balance(row))).join();
            ledger.clear();
            world.warm(row,key,stale,1);
            assertEquals(0,ledger.amount(key));
            assertEquals(3,player.insertItemToUnified(item,3,false));
            world.flush(true);
            world.warm(row,key,stale,1);
            assertEquals(3,ledger.amount(key));
            assertEquals(3,ledger.total());
            assertEquals(1,ledger.size());
            assertEquals(2,world.submitted());
        } finally {world.close();}
        try (var store=MvWarehouseStore.inspect(path);var view=store.snapshot()) {
            assertEquals(3,view.balance(row).amount());
            assertEquals(1,view.byAmount(owner,0,1).total());
            assertEquals(1,view.candidates(owner,null,false,false,0,10).size());
            assertEquals(1,view.textCandidates("",(field,pos,n)->true,10,()->false).length);
        }
    }

    @Test void rollbackReopenAndColdWrite() {
        var id = UUID.randomUUID();
        var player = UUID.randomUUID();
        var path = directory.resolve("world.mv");
        var engine = new WarehouseEngine(MvWarehouseStore.create(path,id),cp->new String[0]);
        var world = new WorldInventory(registry,engine,true);
        var inventory = new PlayerWarehouse(player,world::changed);
        world.attach(inventory,new CompoundTag());
        var first=stack(11,false);
        var second=stack(22,false);
        try {
            assertEquals(5,inventory.insertItemToUnified(first,5,false));
            inventory.beginUndoLog();
            assertEquals(5,inventory.extractItemFromUnified(first,8,false));
            inventory.beginUndoLog();
            assertEquals(3,inventory.insertItemToUnified(second,3,false));
            inventory.endUndoLog(false);
            world.tick();
            assertEquals(0,world.submitted());
            inventory.endUndoLog(true);
            assertEquals(5,inventory.getStoredItemAmount(first));
            assertEquals(0,inventory.getStoredItemAmount(second));
            assertEquals(1,inventory.totalStoredTypes());
            assertEquals(5,inventory.totalStoredAmount());
            assertTrue(inventory.getUnifiedStorageView().isEmpty());
        } finally { world.close(); }
        var store=MvWarehouseStore.open(path,id);
        CompoundTag metadata;
        try(var snapshot=store.snapshot()) { metadata=GameCodec.tag(snapshot.metadata(player)); }
        var reopened = new WorldInventory(registry,new WarehouseEngine(store,cp->new String[0]),false);
        var restored = new PlayerWarehouse(player,reopened::changed);
        restored.loadFromNbt(metadata,registry);
        reopened.attach(restored,metadata);
        try {
            assertEquals(0,restored.insertItemToUnified(first,4,false));
            long deadline = System.nanoTime()+5_000_000_000L;
            while(restored.getStoredItemAmount(first)==0 && System.nanoTime()<deadline) {
                reopened.tick();
                Thread.yield();
            }
            assertEquals(5,restored.getStoredItemAmount(first));
            assertEquals(4,restored.insertItemToUnified(first,4,false));
            assertEquals(9,restored.totalStoredAmount());
            reopened.flush(true);
            assertEquals(9,restored.getStoredItemAmount(first));
        } finally { reopened.close(); }
    }
}
