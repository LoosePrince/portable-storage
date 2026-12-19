package com.portablestorage.component;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.portablestorage.storage.key.FluidWarehouseKey;
import com.portablestorage.storage.key.ItemWarehouseKey;
import com.portablestorage.storage.key.ToolWarehouseKey;
import com.portablestorage.storage.key.WarehouseStackKey;
import com.portablestorage.upgrade.ExperienceUpgrade;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.ItemStack;

/**
 * 把“本仓库 + 共享组内其它仓库”聚合成一份<b>唯一</b>的仓库视图。
 *
 * <p>这是服务端渲染排序、以及服务端→客户端同步的<b>同一份</b>数据源。这一点是刻意的：
 * 客户端槽位号只表示“第 N 个格子”，真正取出哪个物品由服务端按自己的排序结果决定。
 * 只要两端沿用同一套聚合顺序、同一套排序序号，槽位就不会错位。
 * 旧实现里聚合逻辑在 {@code getSortedEntries()} 内联、同步却另走一条“原始 NBT”路径，
 * 共享组场景下两端顺序很容易不一致。
 *
 * <p>序号 {@code ordinals} 在共享组内按“当前仓库优先、其余按组顺序”首次出现即固定，
 * 因此同一次会话内反复构建不会改变顺序；客户端直接接收服务端算好的序号。
 */
public final class WarehouseViewBuilder {
    private WarehouseViewBuilder() {
    }

    /** 聚合结果。所有 Map 均为只读视图或副本，调用方不得修改。 */
    public static final class View {
        private final Map<WarehouseStackKey, Long> itemAmounts;
        private final Map<WarehouseStackKey, Long> toolAmounts;
        private final Map<WarehouseStackKey, Long> fluidAmounts;
        private final Map<WarehouseStackKey, Long> lastTouched;
        private final Map<WarehouseStackKey, Integer> ordinals;
        private final Set<Identifier> pinnedIds;
        private final long experience;
        private final ItemStack experienceUpgrade;
        /**
         * 非 {@code null} 表示“没有共享成员”的单仓库快速路径。
         *
         * <p>此时不复制任何物品表：渲染视图直接遍历该仓库的实时视图，
         * 最后触碰时间/序号/收藏都按 key 现查。百万条目时这一步省掉
         * 5 张各 100 万条目的聚合 Map（约数百 MB 分配与 GC）。
         */
        private final PlayerWarehouse singleWarehouse;

        private View(Map<WarehouseStackKey, Long> itemAmounts, Map<WarehouseStackKey, Long> toolAmounts,
                Map<WarehouseStackKey, Long> fluidAmounts, Map<WarehouseStackKey, Long> lastTouched,
                Map<WarehouseStackKey, Integer> ordinals, Set<Identifier> pinnedIds, long experience,
                ItemStack experienceUpgrade, PlayerWarehouse singleWarehouse) {
            this.itemAmounts = itemAmounts;
            this.toolAmounts = toolAmounts;
            this.fluidAmounts = fluidAmounts;
            this.lastTouched = lastTouched;
            this.ordinals = ordinals;
            this.pinnedIds = pinnedIds;
            this.experience = experience;
            this.experienceUpgrade = experienceUpgrade;
            this.singleWarehouse = singleWarehouse;
        }

        /** 物品数量表：单仓库模式下为实时全表（包含非物品 key，调用方按类型过滤）。 */
        public Map<WarehouseStackKey, Long> itemAmounts() {
            return singleWarehouse != null ? singleWarehouse.getUnifiedStorageView() : itemAmounts;
        }

        public Map<WarehouseStackKey, Long> toolAmounts() {
            return singleWarehouse != null ? singleWarehouse.getUnifiedStorageView() : toolAmounts;
        }

        public Map<WarehouseStackKey, Long> fluidAmounts() {
            return singleWarehouse != null ? singleWarehouse.getUnifiedStorageView() : fluidAmounts;
        }

        /** 遍历流体条目：单仓库模式直接过滤实时视图，不复制整表。 */
        public void forEachFluid(java.util.function.BiConsumer<FluidWarehouseKey, Long> consumer) {
            if (singleWarehouse != null) {
                for (Map.Entry<WarehouseStackKey, Long> entry : singleWarehouse.getUnifiedStorageView().entrySet()) {
                    if (entry.getKey() instanceof FluidWarehouseKey fluidKey) {
                        consumer.accept(fluidKey, entry.getValue());
                    }
                }
                return;
            }
            for (Map.Entry<WarehouseStackKey, Long> entry : fluidAmounts.entrySet()) {
                consumer.accept((FluidWarehouseKey) entry.getKey(), entry.getValue());
            }
        }

        public long lastTouched(WarehouseStackKey key) {
            return singleWarehouse != null
                    ? singleWarehouse.getLastTouched(key)
                    : lastTouched.getOrDefault(key, 0L);
        }

        public int ordinal(WarehouseStackKey key) {
            return singleWarehouse != null
                    ? singleWarehouse.getOrdinalOf(key)
                    : ordinals.getOrDefault(key, 0);
        }

        public boolean isPinned(ItemStack stack) {
            if (singleWarehouse != null) {
                return singleWarehouse.isPinnedItem(stack);
            }
            Identifier id = BuiltInRegistries.ITEM.getKey(stack.getItem());
            return id != null && pinnedIds.contains(id);
        }

        /** 与 {@link #isPinned(ItemStack)} 等价，但不复制 ItemStack（批量构建条目时用）。 */
        public boolean isPinned(WarehouseStackKey key) {
            if (!(key instanceof ItemWarehouseKey itemKey) || itemKey.item() == null) {
                return false;
            }
            if (singleWarehouse != null) {
                return singleWarehouse.isPinnedItem(BuiltInRegistries.ITEM.getKey(itemKey.item()));
            }
            Identifier id = BuiltInRegistries.ITEM.getKey(itemKey.item());
            return id != null && pinnedIds.contains(id);
        }

        public long experience() {
            return experience;
        }

        public ItemStack experienceUpgrade() {
            return experienceUpgrade;
        }

        public boolean hasExperienceUpgrade() {
            return !experienceUpgrade.isEmpty();
        }

    }

    public static View build(PlayerWarehouse self) {
        List<PlayerWarehouse> group = self.getSharedGroupWarehouses();

        // 快速路径：绝大多数玩家没有共享组。此时“聚合”只是自己，没必要把整张物品表
        // 复制到 5 张新 Map 里 —— 百万条目时那是数百 MB 的纯浪费，也是排序前最大的内存峰值。
        if (group.size() == 1 && group.get(0) == self) {
            return new View(Collections.emptyMap(), Collections.emptyMap(), Collections.emptyMap(),
                    Collections.emptyMap(), Collections.emptyMap(), Collections.emptySet(), self.getExperience(),
                    self.getUpgrade(ExperienceUpgrade.ID), self);
        }

        Map<WarehouseStackKey, Long> itemAmounts = new LinkedHashMap<>();
        Map<WarehouseStackKey, Long> toolAmounts = new LinkedHashMap<>();
        Map<WarehouseStackKey, Long> fluidAmounts = new LinkedHashMap<>();
        Map<WarehouseStackKey, Long> lastTouched = new LinkedHashMap<>();
        Map<WarehouseStackKey, Integer> ordinals = new LinkedHashMap<>();
        Set<Identifier> pinned = new LinkedHashSet<>();
        long experience = 0;
        ItemStack experienceUpgrade = ItemStack.EMPTY;

        for (PlayerWarehouse member : group) {
            for (Map.Entry<WarehouseStackKey, Long> entry : member.getUnifiedStorageView().entrySet()) {
                WarehouseStackKey key = entry.getKey();
                long amount = entry.getValue();
                if (amount <= 0) {
                    continue;
                }
                switch (key) {
                    case ItemWarehouseKey itemKey -> itemAmounts.merge(itemKey, amount, PlayerWarehouse::saturatedSum);
                    case ToolWarehouseKey toolKey -> toolAmounts.merge(toolKey, amount, PlayerWarehouse::saturatedSum);
                    case FluidWarehouseKey fluidKey -> fluidAmounts.merge(fluidKey, amount, PlayerWarehouse::saturatedSum);
                    default -> {
                        // 未知 key 类型：跳过，保证向前兼容
                    }
                }
                lastTouched.merge(key, member.getLastTouched(key), Math::max);
                // 序号“首次出现即固定”：当前仓库优先，其次组内顺序，保证每次构建结果一致。
                ordinals.putIfAbsent(key, member.getOrdinalOf(key));
            }
            for (Identifier id : member.getPinnedItemIds()) {
                pinned.add(id);
            }
            experience = PlayerWarehouse.saturatedSum(experience, member.getExperience());
            if (experienceUpgrade.isEmpty()) {
                experienceUpgrade = member.getUpgrade(ExperienceUpgrade.ID);
            }
        }

        return new View(Collections.unmodifiableMap(itemAmounts), Collections.unmodifiableMap(toolAmounts),
                Collections.unmodifiableMap(fluidAmounts), Collections.unmodifiableMap(lastTouched),
                Collections.unmodifiableMap(ordinals), Collections.unmodifiableSet(pinned), experience,
                experienceUpgrade, null);
    }

    /** 供渲染层：把视图转成可排序的条目列表（物品 + 流体 + 经验）。 */
    public static List<WarehouseEntry> toRenderedEntries(View view, PlayerWarehouse self) {
        Map<WarehouseStackKey, Long> items = view.itemAmounts();
        List<WarehouseEntry> entries = new ArrayList<>(items.size() + 1);
        for (Map.Entry<WarehouseStackKey, Long> entry : items.entrySet()) {
            // 单仓库快速路径返回的是包含流体/工具的全表，按类型过滤；共享路径本来就只有物品。
            if (!(entry.getKey() instanceof ItemWarehouseKey key) || entry.getValue() <= 0) {
                continue;
            }
            // 用 key 构造：延迟到真正渲染/发送时才复制 ItemStack。
            // 百万条目时这个差别决定排序是否会 OOM（每个 ItemStack 都带完整组件与 NBT）。
            WarehouseEntry warehouseEntry = new WarehouseEntry(key, entry.getValue());
            warehouseEntry.setLastUpdated(view.lastTouched(key));
            warehouseEntry.setSortOrdinal(view.ordinal(key));
            // 用 key 版本判断收藏：避免为每个条目复制 ItemStack。
            warehouseEntry.setPinned(view.isPinned((WarehouseStackKey) key));
            entries.add(warehouseEntry);
        }
        self.appendDerivedEntries(view, entries);
        return entries;
    }
}