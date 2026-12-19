package com.portablestorage.testing;

import com.google.gson.JsonObject;
import com.portablestorage.component.PlayerWarehouse;
import com.portablestorage.engine.MvWarehouseStore;
import com.portablestorage.engine.Stock.Key;
import com.portablestorage.engine.WarehouseEngine;
import com.portablestorage.engine.WarehouseViews;
import com.portablestorage.storage.key.ItemWarehouseKey;
import com.portablestorage.storage.world.GameCodec;
import com.portablestorage.storage.world.WorldInventory;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.item.component.ItemLore;

/** Production game-thread ledger backed by an independent test database. */
final class TrialFixture {
    private final Path path;
    private final UUID world;
    private final List<UUID> owners = new ArrayList<>();
    private final List<WorldInventory.Ledger> ledgers = new ArrayList<>();
    private final UUID soloViewer = UUID.randomUUID(), sharedViewer = UUID.randomUUID();
    private final WorldInventory inventory;
    private final WarehouseEngine engine;
    private final int rows;
    private static final int PAYLOAD_DIGEST_BYTES = 32;
    private final long[][] expectedIds;
    private final byte[][] expectedPayloadDigests;
    private final java.security.MessageDigest payloadDigest = newPayloadDigest();
    private final long[] increments;
    private final ItemWarehouseKey[] hot;
    private final TrialMetrics soloTime = new TrialMetrics(), sharedTime = new TrialMetrics(), syncTime = new TrialMetrics();
    private CompletableFuture<Long> solo, shared, sync;
    private ItemWarehouseKey next;
    private long writes, peakPending;
    private int inserted, soloTurn, sharedTurn;
    private boolean seeded;

    TrialFixture(MinecraftServer server, MvWarehouseStore store, Path path, int count, int rows) {
        this.path = path;
        world = store.world();
        this.rows = rows;
        expectedIds = new long[count][rows];
        expectedPayloadDigests = new byte[count][Math.multiplyExact(rows, PAYLOAD_DIGEST_BYTES)];
        increments = new long[count];
        hot = new ItemWarehouseKey[count];
        engine = new WarehouseEngine(store, ignored -> new String[0]);
        inventory = new WorldInventory(server, engine, true);
        for (int i = 0; i < count; i++) {
            UUID id = new UUID(1, i);
            owners.add(id);
            ledgers.add(inventory.attach(new PlayerWarehouse(id, inventory::changed), new CompoundTag()));
        }
    }

    int target() { return owners.size() * rows; }
    boolean seeded() { return seeded; }
    boolean drained() {
        return !inventory.hasPendingChanges() && engine.durableSequence() == inventory.submitted()
                && solo == null && shared == null && sync == null;
    }

    void flush() { inventory.flush(true); }

    void tick(boolean load) {
        inventory.tick();
        if (!inventory.ready()) throw new IllegalStateException("Test ledger unavailable", engine.failure());
        if (solo != null && solo.isDone()) { soloTime.add(solo.join()); solo = null; }
        if (shared != null && shared.isDone()) { sharedTime.add(shared.join()); shared = null; }
        if (sync != null && sync.isDone()) { syncTime.add(sync.join()); sync = null; }
        if (!seeded) {
            long deadline = System.nanoTime() + 2_000_000;
            while (inserted < target() && System.nanoTime() < deadline) {
                int owner = inserted / rows, row = inserted % rows;
                if (next == null) next = sample(owner, row, rows);
                // Resolve known shared fixture keys first. An unresolved cold key retries next tick.
                if (ledgers.get(owner).change(next, row + 1L, true, false) != row + 1L) break;
                var variant = inventory.codec().encode(next);
                if (!inventory.codec().decode(variant).equals(next))
                    throw new IllegalStateException("Minecraft component codec did not round trip");
                expectedIds[owner][row] = variant.fingerprint();
                var digest = payloadDigest.digest(variant.payload().copy());
                System.arraycopy(digest, 0, expectedPayloadDigests[owner],
                        row * PAYLOAD_DIGEST_BYTES, PAYLOAD_DIGEST_BYTES);
                if (row == 0) hot[owner] = next;
                next = null;
                inserted++;
            }
            if (inserted == target() && drained()) seeded = true;
        } else if (load) {
            if (sync == null) {
                long start = System.nanoTime();
                long previous = inventory.submitted();
                for (int i = 0; i < ledgers.size(); i++) {
                    if (ledgers.get(i).change(hot[i], 1, true, false) == 1) {
                        increments[i]++;
                        writes++;
                    }
                }
                inventory.flush(false);
                if (inventory.submitted() != previous)
                    sync = engine.barrier().thenApply(ignored -> System.nanoTime() - start);
            }
            if (solo == null) {
                int turn = soloTurn++;
                solo = query(soloViewer, List.of(owners.get(turn % owners.size())), turn & 3, turn, rows);
            }
            if (shared == null && owners.size() > 1) {
                int turn = sharedTurn++;
                shared = query(sharedViewer, owners, 0, turn, target() - ((rows + 19) / 20) * (owners.size() - 1));
            }
        }
        peakPending = Math.max(peakPending, engine.pendingBytes());
    }

    private CompletableFuture<Long> query(UUID viewer, List<UUID> members, int mode, int turn, int expected) {
        int offset = (int) Math.floorMod(173L * turn, Math.max(1, expected - 53));
        var request = new WarehouseViews.Query(viewer, members, Set.of(), mode, false,
                "", false, false, offset, 54, List.of(), List.of());
        long start = System.nanoTime();
        return engine.query(request, (page, snapshot) -> {
            if (page.total() != expected || page.offset() != offset || page.sequence() != snapshot.sequence()
                    || page.lines().size() != Math.min(expected - offset, 54))
                throw new IllegalStateException("Unexpected window shape");
            var seen = new HashSet<Long>();
            for (var line : page.lines()) {
                long amount = 0;
                for (UUID owner : members) amount += snapshot.balance(new Key(owner, line.id())).amount();
                if (amount == 0 || amount != line.balance().amount() || !seen.add(line.id()))
                    throw new IllegalStateException("Unexpected window balance");
            }
            return System.nanoTime() - start;
        });
    }

    void record(JsonObject json) {
        json.addProperty("fixtureRowsInserted", inserted);
        json.addProperty("fixtureRowsTarget", target());
        json.addProperty("fixtureWrites", writes);
        json.addProperty("fixturePeakPendingBytes", peakPending);
        json.addProperty("fixtureDurableSequence", engine.durableSequence());
        json.addProperty("fixtureTemporaryRankBytes", engine.temporaryRankBytes());
        json.add("soloQuery", soloTime.json());
        json.add("sharedQuery", sharedTime.json());
        json.add("submitToSync", syncTime.json());
    }

    // The server thread hands off the fixture after its final ledger tick.
    void finish(JsonObject json, boolean verify, boolean requireLoad) throws IOException {
        try {
            if (solo != null) solo.cancel(false);
            if (shared != null) shared.cancel(false);
            engine.close();
            if (verify) {
                if (requireLoad && (writes == 0 || soloTime.count() == 0 || sharedTime.count() == 0 || syncTime.count() == 0))
                    throw new IllegalStateException("No complete mixed-load samples");
                verifyReopen(json);
            }
        } finally {
            if (Files.exists(path)) json.addProperty("fixtureDatabaseBytes", Files.size(path));
        }
    }

    private void verifyReopen(JsonObject json) {
        long payloadBytes = 0, verifiedRows = 0, verifiedQuantity = 0;
        try (var store = MvWarehouseStore.inspect(path); var snapshot = store.snapshot()) {
            if (store.interrupted() || !store.world().equals(world) || !snapshot.owners().equals(Set.copyOf(owners)))
                throw new IllegalStateException("Fixture did not reopen cleanly");
            for (int owner = 0; owner < owners.size(); owner++) {
                var seen = new BitSet(rows);
                long quantity = 0;
                var entries = snapshot.entries(owners.get(owner), 0);
                while (entries.hasNext()) {
                    var entry = entries.next();
                    var balance = entry.balance();
                    int row = Math.toIntExact(balance.ordinal() - 1);
                    long id = entry.key().id();
                    if (row < 0 || row >= rows || seen.get(row) || id != expectedIds[owner][row]
                            || balance.amount() != row + 1L + (row == 0 ? increments[owner] : 0))
                        throw new IllegalStateException("Persisted row differs from fixture");
                    var variant = snapshot.variant(id);
                    // All game codecs and expected stacks were checked on the server thread.
                    // The IO worker verifies canonical payload bytes without touching registries.
                    if (variant == null || variant.fingerprint() != id)
                        throw new IllegalStateException("Persisted Minecraft variant differs from fixture");
                    var digest = payloadDigest.digest(variant.payload().copy());
                    if (!java.util.Arrays.equals(digest, 0, digest.length, expectedPayloadDigests[owner],
                            row * PAYLOAD_DIGEST_BYTES, (row + 1) * PAYLOAD_DIGEST_BYTES))
                        throw new IllegalStateException("Persisted Minecraft components differ from fixture");
                    seen.set(row);
                    payloadBytes += variant.payload().length();
                    verifiedRows++;
                    quantity += balance.amount();
                }
                var metadata = GameCodec.tag(snapshot.metadata(owners.get(owner)));
                if (seen.cardinality() != rows || metadata.getInt("v3_types").orElse(-1) != rows
                        || !metadata.getString("v3_sum").orElse("").equals(Long.toString(quantity)))
                    throw new IllegalStateException("Persisted metadata differs from fixture");
                verifiedQuantity += quantity;
            }
            var space = store.space(true);
            json.addProperty("fixtureVerifiedRows", verifiedRows);
            json.addProperty("fixtureVerifiedQuantity", verifiedQuantity);
            json.addProperty("fixturePayloadBytesAcrossBalances", payloadBytes);
            json.addProperty("fixtureDistinctVariants", space.variants());
            json.addProperty("fixtureFileFillPercent", space.fileFill());
            json.addProperty("fixtureChunkFillPercent", space.chunkFill());
            var maps = new JsonObject();
            space.pageBytes().forEach(maps::addProperty);
            json.add("fixtureMapBytes", maps);
        }
    }

    private static java.security.MessageDigest newPayloadDigest() {
        try { return java.security.MessageDigest.getInstance("SHA-256"); }
        catch (java.security.NoSuchAlgorithmException error) { throw new ExceptionInInitializerError(error); }
    }

    static ItemWarehouseKey sample(int owner, int row, int rows) {
        int id = row % 20 == 0 ? row : owner * rows + row;
        var item = switch (id & 3) {
            case 0 -> Items.STONE;
            case 1 -> Items.IRON_PICKAXE;
            case 2 -> Items.BOOK;
            default -> Items.DIAMOND_AXE;
        };
        var stack = new ItemStack(item);
        if (stack.isDamageableItem()) stack.setDamageValue(id % 200);
        stack.set(DataComponents.CUSTOM_NAME, Component.literal("仓库验收组件 #" + id));
        stack.set(DataComponents.LORE, new ItemLore(List.of(Component.literal("组件索引验证"),
                Component.literal("句子长度随样本变化 ".repeat(1 + id % 12)))));
        var random = new SplittableRandom(0x505357334c41424cL + id);
        var bytes = new byte[switch (id & 15) { case 0 -> 4096; case 1, 2, 3 -> 1024; default -> 256; }];
        for (int i = 0; i < bytes.length; i += 8) {
            long bits = random.nextLong();
            for (int b = 0; b < 8; b++) bytes[i + b] = (byte) (bits >>> (b * 8));
        }
        var tag = new CompoundTag();
        tag.putInt("sample", id);
        tag.putByteArray("payload", bytes);
        stack.set(DataComponents.CUSTOM_DATA, CustomData.of(tag));
        return new ItemWarehouseKey(stack);
    }
}
