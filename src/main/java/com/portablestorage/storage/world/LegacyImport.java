package com.portablestorage.storage.world;

import com.portablestorage.PortableStorage;
import com.portablestorage.component.PlayerWarehouse;
import com.portablestorage.engine.Stock.*;
import com.portablestorage.engine.WarehouseStore;
import com.portablestorage.storage.key.*;
import com.portablestorage.storage.migration.LegacyReader;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Path;
import java.util.*;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.*;

/** Import one owner and one bounded batch at a time. The staging file is never a live world. */
final class LegacyImport implements WorldFiles.Importer, LegacyReader.Sink {
    private final HolderLookup.Provider registry;
    private final GameCodec codec;
    private final Map<UUID, Totals> expected = new LinkedHashMap<>();
    private final Map<Key, Change> pending = new LinkedHashMap<>();
    private final Set<String> pins = new LinkedHashSet<>();
    private final ListTag special = new ListTag();
    private WarehouseStore store;
    private WarehouseStore.Snapshot view;
    private UUID owner;
    private CompoundTag data;
    private int count;
    private long weight, rows;
    private BigInteger sum;
    private record Totals(int types, BigInteger amount, int metadataHash) {}

    LegacyImport(HolderLookup.Provider registry) {
        this.registry = registry;
        codec = new GameCodec(registry);
    }

    @Override public void load(Path source, WarehouseStore target) throws IOException {
        store = target;
        try {
            LegacyReader.read(source, registry, this);
            if (owner != null) throw new IOException("Incomplete legacy owner");
        } finally {
            if (view != null) view.close();
            view = null;
        }
    }
    @Override public void begin(UUID id, CompoundTag metadata) throws IOException {
        if (owner != null || expected.containsKey(id)) throw new IOException("Repeated legacy owner " + id);
        owner = id;
        data = metadata.copy();
        count = 0;
        sum = BigInteger.ZERO;
        special.clear();
        pins.clear();
        var list = data.contains("pinnedItems") ? data.getList("pinnedItems").orElseThrow() : new ListTag();
        for (int i=0;i<list.size();i++) pins.add(list.getString(i).orElseThrow());
        view = store.snapshot();
    }
    @Override public void entry(WarehouseStackKey key, long amount, long touched, boolean pinned) throws IOException {
        if (owner == null || amount <= 0) throw new IOException("Invalid legacy entry");
        if (!(key instanceof ItemWarehouseKey item)) {
            var tag = key.toNbt(registry);
            if (!key.equals(WarehouseStackKey.fromNbt(tag, registry))) throw new IOException("Special record failed round trip");
            tag.putLong("amount", amount);
            tag.putLong("lastTouched", touched);
            special.add(tag);
            return;
        }
        if (pinned) pins.add(BuiltInRegistries.ITEM.getKey(item.item()).toString());
        Variant variant = codec.encode(item);
        if (!item.equals(codec.decode(variant))) throw new IOException("Component round trip failed for " + variant.item());
        long id = variant.fingerprint();
        Key target;
        Change previous;
        while (true) {
            target = new Key(owner, id);
            previous = pending.get(target);
            Variant existing = previous == null ? view.variant(id) : previous.variant();
            if (existing == null || existing.sameKey(variant)) break;
            id = id == Long.MAX_VALUE ? 1 : id + 1;
        }
        Balance before = previous == null ? view.balance(target) : previous.before();
        Balance current = previous == null ? before : previous.after();
        long ordinal = current.amount() == 0 ? ++count : current.ordinal();
        long updated = current.amount() == 0 ? touched : Math.max(current.touched(), touched);
        Balance next = new Balance(Math.addExact(current.amount(), amount), updated, ordinal);
        pending.put(target, new Change(target, variant, before, next));
        sum = sum.add(BigInteger.valueOf(amount));
        if (previous == null) weight += 256L + variant.weight();
        if (++rows % 100_000 == 0) PortableStorage.LOGGER.info("Validated {} legacy warehouse entries", rows);
        if (weight >= (2L << 20) || pending.size() >= 4096) flush(null);
    }
    private void flush(Bytes metadata) throws IOException {
        view.close();
        view = null;
        store.commit(store.sequence()+1, new Batch(List.copyOf(pending.values()),
                metadata == null ? Map.of() : Map.of(owner,metadata), Set.of()));
        view = store.snapshot();
        for (var change : pending.values()) {
            if (!change.after().equals(view.balance(change.key())) || !change.variant().equals(view.variant(change.key().id())))
                throw new IOException("Warehouse readback mismatch " + change.key());
        }
        pending.clear();
        weight = 0;
    }
    @Override public void end() throws IOException {
        if (owner == null) throw new IOException("Unmatched legacy end");
        data.putInt("warehouse_schema_version", 2);
        data.put("unified_storage", special);
        var pinned = new ListTag();
        pins.forEach(pin -> pinned.add(StringTag.valueOf(pin)));
        data.put("pinnedItems", pinned);
        data.putInt("v3_types",count);
        data.putLong("v3_next",(long)count+1);
        data.putString("v3_sum",sum.toString());
        validateMetadata(owner,data,registry);
        Bytes encoded = GameCodec.bytes(data);
        expected.put(owner,new Totals(count,sum,encoded.hashCode()));
        flush(encoded);
        view.close();
        view = null;
        owner = null;
        data = null;
    }
    static PlayerWarehouse validateMetadata(UUID id,CompoundTag tag,HolderLookup.Provider registry) throws IOException {
        var player = new PlayerWarehouse(id,null);
        WarehouseMetadata.load(player,tag,registry);
        return player;
    }
    @Override public void verify(WarehouseStore.Snapshot snapshot) throws IOException {
        if (!expected.keySet().equals(snapshot.owners())) throw new IOException("Warehouse owner list changed");
        for (var id : snapshot.owners()) {
            var totals = expected.get(id);
            if (snapshot.metadata(id).hashCode()!=totals.metadataHash) throw new IOException("Metadata mismatch for " + id);
            var entries = snapshot.entries(id,0);
            BigInteger amount = BigInteger.ZERO;
            int types = 0;
            while (entries.hasNext()) {
                var row = entries.next();
                var variant = snapshot.variant(row.key().id());
                if (variant == null || row.balance().amount()<=0 || snapshot.resolve(variant)!=row.key().id())
                    throw new IOException("Unresolvable migrated item " + row.key());
                amount = amount.add(BigInteger.valueOf(row.balance().amount()));
                types++;
            }
            if (types!=totals.types || !amount.equals(totals.amount)) throw new IOException("Migrated balances differ for " + id);
        }
    }
}
