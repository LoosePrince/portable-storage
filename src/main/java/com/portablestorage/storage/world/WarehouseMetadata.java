package com.portablestorage.storage.world;

import com.portablestorage.component.PlayerWarehouse;
import com.portablestorage.storage.core.BinaryTagList;
import com.portablestorage.storage.key.*;
import java.io.IOException;
import java.math.BigInteger;
import java.util.*;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.*;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.ItemStack;

/** The legacy loader tolerates bad rows. Never let its partial result become authoritative V3 state. */
final class WarehouseMetadata {
    private WarehouseMetadata() {}

    static void load(PlayerWarehouse player, CompoundTag tag, HolderLookup.Provider registry) throws IOException {
        try {
            int types = tag.getInt("v3_types").orElseThrow();
            long next = tag.getLong("v3_next").orElseThrow();
            BigInteger sum = new BigInteger(tag.getString("v3_sum").orElseThrow());
            if (types < 0 || next <= types || sum.compareTo(BigInteger.valueOf(types)) < 0
                    || sum.compareTo(BigInteger.valueOf(Long.MAX_VALUE).multiply(BigInteger.valueOf(types))) > 0)
                throw new IllegalArgumentException("Inconsistent inventory totals");
            if (tag.getInt("warehouse_schema_version").orElseThrow() != 2) throw new IllegalArgumentException("Unknown metadata schema");
            int rows = tag.contains("visibleRows") ? tag.getInt("visibleRows").orElseThrow() : 6;
            int mode = tag.contains("sortMode") ? tag.getInt("sortMode").orElseThrow() : 0;
            if (rows < 1 || rows > 12 || mode < 0 || mode > 3) throw new IllegalArgumentException("Invalid display settings");
            if (tag.contains("experience") && tag.getLong("experience").orElseThrow() < 0)
                throw new IllegalArgumentException("Invalid experience");
            var special = new HashMap<WarehouseStackKey,Long>();
            var slots = new BitSet(ToolWarehouseKey.SLOT_COUNT);
            java.util.function.Consumer<CompoundTag> check = row -> {
                var key = WarehouseStackKey.fromNbt(row, registry);
                long amount = row.getLong("amount").orElseThrow();
                if (amount <= 0 || key instanceof ItemWarehouseKey)
                    throw new IllegalArgumentException("Invalid special balance");
                if (key instanceof ToolWarehouseKey tool) {
                    if (slots.get(tool.slot())) throw new IllegalArgumentException("Duplicate tool slot");
                    slots.set(tool.slot());
                }
                special.merge(key, amount, Math::addExact);
            };
            if (tag.get("unified_storage") instanceof ListTag list) {
                for (int i=0; i<list.size(); i++) check.accept(list.getCompound(i).orElseThrow());
            } else {
                byte[] bytes = tag.getByteArray("unified_storage").orElseThrow();
                if (bytes.length < 5) throw new IllegalArgumentException("Missing special inventory header");
                BinaryTagList.forEach(bytes, check);
            }
            player.loadFromNbt(tag, registry);
            if (!special.equals(player.getUnifiedStorageView())) throw new IllegalArgumentException("Special inventory changed on load");
            var denied = new HashSet<UUID>();
            for (String value : strings(tag,"forbiddenPlayers")) denied.add(UUID.fromString(value));
            var pins = new HashSet<Identifier>();
            for (String value : strings(tag,"pinnedItems")) pins.add(Identifier.parse(value));
            if (!denied.equals(player.getForbiddenPlayers()) || !pins.equals(player.getPinnedItemIds())
                    || !strings(tag,"foodFilters").equals(player.getFoodFilters())
                    || !strings(tag,"hopperFilters").equals(player.getHopperFilters()))
                throw new IllegalArgumentException("Warehouse filters or permissions changed on load");
            var upgrades = list(tag,"upgrades");
            if (upgrades.size() != player.getUpgradeStorage().size()) throw new IllegalArgumentException("Missing upgrade");
            var ops = registry.createSerializationContext(NbtOps.INSTANCE);
            for (int i=0; i<upgrades.size(); i++) {
                var entry = upgrades.getCompound(i).orElseThrow();
                var id = Identifier.parse(entry.getString("id").orElseThrow());
                var stack = ItemStack.CODEC.parse(ops,entry.getCompound("item").orElseThrow()).getOrThrow();
                var actual = player.getUpgrade(id);
                if (actual.getCount() != stack.getCount() || !ItemStack.isSameItemSameComponents(stack,actual))
                    throw new IllegalArgumentException("Upgrade mismatch " + id);
            }
        } catch (RuntimeException | IOException invalid) {
            throw new IOException("Invalid warehouse metadata for " + player.getOwnerUuid(), invalid);
        }
    }

    private static ListTag list(CompoundTag tag, String field) {
        return tag.contains(field) ? tag.getList(field).orElseThrow() : new ListTag();
    }

    private static List<String> strings(CompoundTag tag, String field) {
        var list = list(tag,field);
        var values = new ArrayList<String>(list.size());
        for (int i=0; i<list.size(); i++) values.add(list.getString(i).orElseThrow());
        return values;
    }
}
