package com.portablestorage.storage.world;

import com.github.stuxuhai.jpinyin.PinyinFormat;
import com.github.stuxuhai.jpinyin.PinyinHelper;
import com.portablestorage.component.PlayerWarehouse;
import com.portablestorage.component.WarehouseDirectory;
import com.portablestorage.engine.WarehouseEngine;
import com.portablestorage.engine.WarehouseStore;
import com.portablestorage.storage.sync.WarehouseWindowService;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.*;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;

/** Owned by one server, including an integrated server. Never registers the legacy SavedData writer. */
public final class WorldDirectory implements WarehouseDirectory, AutoCloseable {
    private static final Map<MinecraftServer, WorldDirectory> OPEN = new IdentityHashMap<>();
    private final Map<UUID, PlayerWarehouse> players = new LinkedHashMap<>();
    private final Map<UUID, Set<PlayerWarehouse>> bound = new HashMap<>();
    private final Map<UUID, UUID> providers = new HashMap<>();
    private final WorldInventory inventory;
    private final MinecraftServer server;
    private final UUID world;
    private boolean loading = true;
    private boolean stopping, saved;
    private long saveSequence = -1;

    public static void start(MinecraftServer server) {
        if (OPEN.containsKey(server)) throw new IllegalStateException("Duplicate warehouse startup");
        try {
            var root = server.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
            var store = WorldFiles.open(root, List.of(
                    root.resolve("dimensions/minecraft/overworld/data/portablestorage/portablestorage.dat"),
                    root.resolve("data/portablestorage/portablestorage.dat"),
                    root.resolve("data/portablestorage.dat")), new LegacyImport(server.registryAccess()));
            OPEN.put(server, new WorldDirectory(server, store));
        } catch (IOException failure) {
            throw new UncheckedIOException("Warehouse startup refused. Preserve world and inspect the warehouse files", failure);
        }
    }

    public static WorldDirectory get(MinecraftServer server) {
        return Objects.requireNonNull(OPEN.get(server), "Warehouse not started");
    }

    public static void stop(MinecraftServer server) {
        var directory = OPEN.remove(server);
        try {
            if (directory != null) directory.close();
        } finally {
            WarehouseWindowService.reset();
        }
    }

    private WorldDirectory(MinecraftServer server, WarehouseStore store) {
        this.server = server;
        this.world = store.world();
        var engine = new WarehouseEngine(store, cp -> Character.isBmpCodePoint(cp)
                ? PinyinHelper.convertToPinyinArray((char)cp, PinyinFormat.WITHOUT_TONE) : new String[0]);
        try (var snapshot = store.snapshot()) {
            inventory = new WorldInventory(server, engine, snapshot.sequence() == 0);
            inventory.enableFailureReports(server.getWorldPath(LevelResource.ROOT).resolve("portable-storage-v3"),world);
            for (UUID id : snapshot.owners()) {
                var tag = GameCodec.tag(Objects.requireNonNull(snapshot.metadata(id)));
                if (!tag.contains("v3_types") || !tag.contains("v3_next") || !tag.contains("v3_sum"))
                    throw new IllegalStateException("Incomplete warehouse metadata for " + id);
                create(id, tag);
            }
            loading = false;
        } catch (RuntimeException | Error failure) {
            engine.abort();
            throw failure;
        }
    }

    private PlayerWarehouse create(UUID id, CompoundTag data) {
        var player = new PlayerWarehouse(id, inventory::changed);
        if (!data.isEmpty()) {
            try { WarehouseMetadata.load(player, data, server.registryAccess()); }
            catch (IOException invalid) { throw new UncheckedIOException(invalid); }
        }
        inventory.attach(player, data);
        players.put(id, player);
        player.setWarehouseDirectory(this);
        if (data.isEmpty()) inventory.changed(player);
        return player;
    }

    public PlayerWarehouse getOrCreateWarehouse(UUID id, String name) {
        var warehouse = players.get(id);
        if (warehouse == null) warehouse = create(id, new CompoundTag());
        if (name != null && !name.isBlank()) warehouse.setOwnerName(name);
        return warehouse;
    }

    @Override public PlayerWarehouse getWarehouse(UUID id) { return players.get(id); }
    @Override public Collection<PlayerWarehouse> getAllWarehouses() { return Collections.unmodifiableCollection(players.values()); }
    @Override public Collection<PlayerWarehouse> consumers(UUID provider) { return bound.getOrDefault(provider, Set.of()); }

    private void collect(UUID id, Set<PlayerWarehouse> affected) {
        if (id == null) return;
        var owner = players.get(id);
        if (owner != null) affected.add(owner);
        affected.addAll(consumers(id));
    }

    @Override public void sharingChanged(PlayerWarehouse warehouse) {
        UUID id = warehouse.getOwnerUuid();
        UUID before = providers.remove(id), after = warehouse.getBarrelOwnerUuid();
        Set<PlayerWarehouse> affected = new LinkedHashSet<>();
        if (!loading) {
            collect(id, affected);
            collect(before, affected);
            // Adding or removing a child changes its parent's eligibility in the upstream group.
            if (before != null) collect(providers.get(before), affected);
            if (after != null) collect(providers.get(after), affected);
        }
        if (before != null) {
            Set<PlayerWarehouse> set = bound.get(before);
            set.remove(warehouse);
            if (set.isEmpty()) bound.remove(before);
        }
        if (after != null) {
            providers.put(id, after);
            bound.computeIfAbsent(after, ignored -> new LinkedHashSet<>()).add(warehouse);
        }
        if (loading) return;
        collect(after, affected);
        for (var member : affected) {
            member.invalidateSharedGroupCacheOnly();
            member.invalidateAllCaches();
            member.revokeWindow();
            WarehouseWindowService.invalidate(member.getOwnerUuid());
            WarehouseWindowService.requestWindow(member.getOwnerUuid());
        }
    }

    public void markWarehouseDirty(UUID id, String reason) {
        var warehouse = players.get(id);
        if (warehouse != null) inventory.changed(warehouse);
    }

    public void disconnect(UUID viewer) {
        var player = players.get(viewer);
        if (player != null) player.revokeWindow();
        inventory.cancelInteraction(viewer);
        inventory.engine().disconnect(viewer);
    }
    public Path diagnosticDatabasePath() {
        return server.getWorldPath(LevelResource.ROOT).resolve("portable-storage-v3").resolve(world + ".mv");
    }

    public void tick() { inventory.tick(); }
    public void stopping() { stopping = true; saved = false; }
    public void beforeSave(boolean flush) {
        inventory.flush(flush || stopping);
        if (stopping) saveSequence = inventory.submitted();
    }
    public void afterSave() {
        if (stopping && saveSequence >= 0 && !inventory.hasPendingChanges()) saved = true;
    }
    @Override public void close() {
        if (!saved || inventory.hasPendingChanges() || saveSequence != inventory.submitted()) {
            try { inventory.flush(true); } finally {
                try { inventory.awaitFailureReport(); } finally { inventory.engine().abort(); }
            }
            throw new IllegalStateException("Warehouse closed without matching final world save. Inspect before recovery");
        }
        try {
            WorldFiles.checkpoint(server.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize(), world, saveSequence);
        } catch (IOException | RuntimeException error) {
            inventory.engine().abort();
            throw new IllegalStateException("Failed to checkpoint warehouse after final world save", error);
        }
        inventory.close();
    }
}
