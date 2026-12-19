package com.portablestorage.component;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;

import com.mojang.serialization.DynamicOps;
import com.portablestorage.logic.WarehouseManager;
import com.portablestorage.storage.world.WorldInventory;
import com.portablestorage.storage.core.UnifiedWarehouseStorage;
import com.portablestorage.storage.key.FluidWarehouseKey;
import com.portablestorage.storage.key.ItemWarehouseKey;
import com.portablestorage.storage.key.ToolWarehouseKey;
import com.portablestorage.storage.key.WarehouseStackKey;
import com.portablestorage.upgrade.UpgradeRegistry;
import com.portablestorage.upgrade.UpgradeType;
import com.portablestorage.util.WarehouseConstants;

import net.fabricmc.fabric.api.transfer.v1.fluid.FluidConstants;
import net.fabricmc.fabric.api.transfer.v1.fluid.FluidVariant;
import net.fabricmc.fabric.api.transfer.v1.storage.StorageView;
import net.fabricmc.fabric.api.transfer.v1.transaction.TransactionContext;
import net.fabricmc.fabric.api.transfer.v1.transaction.base.SnapshotParticipant;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.Identifier;
import net.minecraft.world.Container;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.Fluids;

/**
 * 玩家仓库数据模型。
 * 只负责数据持有、NBT schema 和基础存取接口；真实提交、脏标记与同步由服务层入口负责。
 */
public class PlayerWarehouse implements Container {
    private static final int WAREHOUSE_SCHEMA_V2 = 2;

    public enum WarehouseType {
        NONE, BASE, FULL
    }

    private final List<WarehouseEntry> storage = new ArrayList<>();
    /** 惰性视图是否与 unifiedStorage 的当前版本一致；不一致时在下次 getStorageList() 时重建。 */
    private boolean legacyViewStale = true;
    private long legacyViewRevision = -1;
    private final Map<FluidVariant, Long> fluidStorage = new LinkedHashMap<>();
    private final UnifiedWarehouseStorage unifiedStorage = new UnifiedWarehouseStorage(__ -> markDirty());

    // 升级系统数据
    private final Map<Identifier, ItemStack> upgradeStorage = new LinkedHashMap<>();
    private int upgradeScrollOffset = 0;
    private WarehouseType type = WarehouseType.NONE;
    private final List<String> hopperFilters = new ArrayList<>();
    private boolean hopperFilterBlacklist = true;
    private final List<String> foodFilters = new ArrayList<>();
    private boolean foodFilterBlacklist = true;
    private final Set<UUID> forbiddenPlayers = new HashSet<>();
    private long experience = 0; // 瓶装经验 (XP points)

    // 裂隙升级数据
    private Identifier riftReturnDim = null;
    private net.minecraft.core.BlockPos riftReturnPos = null;
    private float riftReturnYaw = 0;
    private float riftReturnPitch = 0;
    private int riftPlotX = Integer.MIN_VALUE;
    private int riftPlotZ = Integer.MIN_VALUE;
    private boolean riftInitialized = false;
    private net.minecraft.core.BlockPos riftLastPos = null;
    private float riftLastYaw = 0;
    private float riftLastPitch = 0;
    private UUID avatarUuid = null;
    private int riftBorderResendTicks = 0;

    /**
     * 专用升级容器，支持滚动窗口映射
     */
    public final net.minecraft.world.Container upgradeContainer = new net.minecraft.world.Container() {
        @Override
        public int getContainerSize() {
            return WarehouseConstants.MAX_ROWS;
        }

        @Override
        public boolean isEmpty() {
            return upgradeStorage.isEmpty();
        }

        @Override
        public ItemStack getItem(int slot) {
            List<UpgradeType> all = UpgradeRegistry.getAllUpgrades();
            int actualIndex = slot + upgradeScrollOffset;
            if (actualIndex >= 0 && actualIndex < all.size()) {
                return upgradeStorage.getOrDefault(all.get(actualIndex).getId(), ItemStack.EMPTY);
            }
            return ItemStack.EMPTY;
        }

        @Override
        public ItemStack removeItem(int slot, int amount) {
            if (!writable() || amount <= 0) return ItemStack.EMPTY;
            List<UpgradeType> all = UpgradeRegistry.getAllUpgrades();
            int actualIndex = slot + upgradeScrollOffset;
            if (actualIndex >= 0 && actualIndex < all.size()) {
                Identifier id = all.get(actualIndex).getId();
                ItemStack stack = upgradeStorage.get(id);
                if (stack != null && !stack.isEmpty()) {
                    if (amount >= stack.getCount()) {
                        ItemStack result = stack.copy();
                        setUpgrade(id, ItemStack.EMPTY);
                        return result;
                    }
                    ItemStack result = stack.split(amount);
                    markDirty();
                    return result;
                }
            }
            return ItemStack.EMPTY;
        }

        @Override
        public ItemStack removeItemNoUpdate(int slot) {
            return removeItem(slot, 64);
        }

        @Override
        public void setItem(int slot, ItemStack stack) {
            List<UpgradeType> all = UpgradeRegistry.getAllUpgrades();
            int actualIndex = slot + upgradeScrollOffset;
            if (actualIndex >= 0 && actualIndex < all.size()) {
                setUpgrade(all.get(actualIndex).getId(), stack);
            }
        }

        @Override
        public void setChanged() {
            markDirty();
        }

        @Override
        public boolean stillValid(Player player) {
            return enabled && writable();
        }

        @Override
        public void clearContent() {
            if (!writable()) return;
            upgradeStorage.clear();
            markDirty();
        }
    };

    private int scrollOffset = 0;
    private int visibleRows = 6;
    private String searchText = "";
    private boolean isFolded = true;
    private int sortMode = 0; // 0: 数量, 1: 名称, 2: ID, 3: 更新时间
    private boolean isAscending = false;
    private boolean quickInteraction = true;
    private boolean smartCollapse = false;
    private boolean craftRefill = true;
    private boolean enabled = false;
    private final Set<Identifier> pinnedItemIds = new HashSet<>();

    // 多级缓存
    private List<WarehouseEntry> baseCache = null; // 原始项 + 流体
    private List<WarehouseEntry> filteredCache = null; // 搜索过滤后
    private List<WarehouseEntry> collapsedCache = null; // 智能折叠后
    private List<WarehouseEntry> sortedCache = null; // 最终排序后
    private List<WarehouseEntry> frozenCache = null; // 锁定渲染缓存
    /** 共享组合并后的权威视图缓存；任何数据变化（含组内其它成员）都会使其失效。 */
    private WarehouseViewBuilder.View currentView = null;
    private long baseCacheRevision = -1;
    private long filteredCacheRevision = -1;
    private long collapsedCacheRevision = -1;
    private long sortedCacheRevision = -1;
    private long dirtyCount = 0;
    private long stateRevision = 0;
    private int loadedSchemaVersion = 1;
    private boolean loadedFromUnifiedStorage = false;

    private final Consumer<PlayerWarehouse> onChanged;
    private final UUID ownerUuid;
    private String ownerName = "Unknown";
    private WarehouseDirectory warehouseDirectory;
    private boolean suppressDirtyNotifications = false;
    private List<PlayerWarehouse> sharedGroupCache = null;
    /** 绑定木桶所有者的解析结果缓存；木桶升级变化时失效。 */
    private UUID barrelOwnerCache;
    private boolean barrelOwnerCacheValid;

    public PlayerWarehouse(UUID id, Consumer<PlayerWarehouse> onChanged) {
        this.ownerUuid = id;
        this.onChanged = onChanged;
        // 如果服务端配置为无条件开启，则初始设为启用状态
        if (!"NONE".equals(com.portablestorage.config.ModConfig.unconditionalWarehouse)) {
            this.enabled = true;
        }
    }

    private WorldInventory.Ledger ledger;
    private boolean staticView;
    private int itemBatchDepth;
    private boolean itemBatchDirty;

    public WorldInventory.Ledger ledger() { return ledger; }
    public void bindLedger(WorldInventory.Ledger ledger) {
        if (this.ledger != null) throw new IllegalStateException("Warehouse already attached");
        this.ledger = Objects.requireNonNull(ledger);
        windowMode = true;
    }
    public void publishWindow(List<WarehouseEntry> entries,int total,int start) {
        remoteWindow = List.copyOf(entries);
        remoteTotalEntries = total;
        scrollOffset = start / WarehouseConstants.SLOTS_PER_ROW;
    }
    public void revokeWindow() {
        if (ledger != null) {
            remoteWindow = List.of(); remoteTotalEntries = 0;
            staticView = false;
        }
    }
    public List<WarehouseEntry> derivedEntries() {
        List<WarehouseEntry> entries = new ArrayList<>();
        appendDerivedEntries(WarehouseViewBuilder.build(this),entries);
        return entries;
    }
    public boolean isFrozen() {
        if (ledger != null || windowMode) return staticView;
        return frozenCache != null;
    }

    public void setFrozen(boolean frozen) {
        // Window mirrors have no full local inventory or frozen list to rebuild.
        // Keep the key state independently of window replacement, just like the ledger view.
        if (ledger != null || windowMode) { staticView = frozen; return; }
        if (frozen) {
            if (frozenCache == null) {
                // 锁定当前排序后的列表快照
                List<WarehouseEntry> current = getSortedEntries();
                frozenCache = new ArrayList<>();
                for (WarehouseEntry entry : current) {
                    // 创建条目快照，初始数量保持一致
                    WarehouseEntry snapshot = new WarehouseEntry(entry.getItemStack(), entry.getCount());
                    snapshot.setPinned(entry.isPinned());
                    snapshot.setLastUpdated(entry.getLastUpdated());
                    frozenCache.add(snapshot);
                }
            }
        } else {
            frozenCache = null;
            // 解冻时使缓存失效以触发一次全量重排
            markDirty();
        }
    }

    public void setParentComponent(WarehouseComponent parent) {
        setWarehouseDirectory(parent);
    }

    public void setWarehouseDirectory(WarehouseDirectory directory) {
        this.warehouseDirectory = directory;
        invalidateSharedGroupCaches();
    }

    public UUID getOwnerUuid() {
        return ownerUuid;
    }

    public String getOwnerName() {
        return ownerName;
    }

    public void setOwnerName(String name) {
        if (!Objects.equals(this.ownerName, name)) {
            this.ownerName = name;
            markDirty();
        }
    }

    public UUID getBarrelOwnerUuid() {
        // 这条路径在共享关系判断里是热点：每次 commit 都会为服务器上每个仓库调用一次，
        // 而每次调用都要复制并解析绑定木桶的 CustomData NBT。缓存下来后只剩一次字段读取。
        // 缓存只在木桶升级被替换时失效（见 setUpgrade）。
        if (barrelOwnerCacheValid) {
            return barrelOwnerCache;
        }
        barrelOwnerCacheValid = true;
        barrelOwnerCache = resolveBarrelOwnerUuid();
        return barrelOwnerCache;
    }

    private UUID resolveBarrelOwnerUuid() {
        ItemStack barrel = getUpgrade(com.portablestorage.upgrade.BarrelUpgrade.ID);
        if (barrel.isEmpty() || !barrel.is(com.portablestorage.item.ModItems.BOUND_BARREL)) {
            return null;
        }
        net.minecraft.world.item.component.CustomData customData = barrel
                .get(net.minecraft.core.component.DataComponents.CUSTOM_DATA);
        if (customData == null) {
            return null;
        }
        String ownerStr = customData.copyTag().getString("owner").orElse(null);
        if (ownerStr == null) {
            return null;
        }
        try {
            return java.util.UUID.fromString(ownerStr);
        } catch (IllegalArgumentException ignored) {
            return null; // 无效 UUID，视为未绑定
        }
    }

    public List<PlayerWarehouse> getSharedGroupWarehouses() {
        if (sharedGroupCache != null) return sharedGroupCache;
        List<PlayerWarehouse> group = new ArrayList<>();
        group.add(this);
        if (warehouseDirectory != null && canShare() && !isSharingConflict()) {
            UUID target = getBarrelOwnerUuid();
            PlayerWarehouse provider = target == null ? this : warehouseDirectory.getWarehouse(target);
            if (provider != null && provider.canShare() && provider.getBarrelOwnerUuid() == null
                    && allowsSharingWith(provider)) {
                if (provider != this) group.add(provider);
                for (PlayerWarehouse member : warehouseDirectory.consumers(provider.ownerUuid)) {
                    if (member != this && member.canShare() && provider.ownerUuid.equals(member.getBarrelOwnerUuid())
                            && !member.isSharingConflict() && provider.allowsSharingWith(member)
                            && allowsSharingWith(member)) {
                        group.add(member);
                    }
                }
            }
        }
        sharedGroupCache = Collections.unmodifiableList(group);
        return sharedGroupCache;
    }

    private boolean canShare() {
        return enabled && getEffectiveType() == WarehouseType.FULL;
    }

    private boolean allowsSharingWith(PlayerWarehouse other) {
        return this == other || (!isForbidden(other.ownerUuid) && !other.isForbidden(ownerUuid));
    }

    private void invalidateSharedGroupCaches() {
        this.sharedGroupCache = null;
        if (warehouseDirectory != null) {
            warehouseDirectory.sharingChanged(this);
        }
    }

    public void invalidateSharedGroupCacheOnly() {
        this.sharedGroupCache = null;
    }

    /**
     * 检查是否存在连锁共享冲突
     */
    public boolean isSharingConflict() {
        if (warehouseDirectory == null)
            return false;
        UUID myUuid = this.ownerUuid;
        UUID myTarget = this.getBarrelOwnerUuid();
        if (myTarget == null)
            return false;

        for (PlayerWarehouse pw : warehouseDirectory.consumers(myUuid)) {
            if (pw == this || !pw.canShare())
                continue;
            if (myUuid.equals(pw.getBarrelOwnerUuid())) {
                return true; // 既持有别人的桶，又有人持有我的桶
            }
        }
        return false;
    }

    // ========== 升级系统接口 ==========

    public ItemStack getUpgrade(Identifier id) {
        return upgradeStorage.getOrDefault(id, ItemStack.EMPTY);
    }

    public void setUpgrade(Identifier id, ItemStack stack) {
        if (!writable()) return;
        ItemStack old = upgradeStorage.getOrDefault(id, ItemStack.EMPTY);
        UpgradeType type = UpgradeRegistry.get(id);

        // 如果是替换操作，先卸载旧的
        if (type != null && !old.isEmpty()) {
            type.onUninstall(this, old);
        }

        if (stack.isEmpty()) {
            upgradeStorage.remove(id);
        } else {
            upgradeStorage.put(id, stack.copy());
            // 安装新的
            if (type != null) {
                type.onInstall(this, stack);
            }
        }
        if (com.portablestorage.upgrade.BarrelUpgrade.ID.equals(id)) {
            // 木桶升级变了，绑定关系也随之变化：缓存与共享组都必须重建。
            barrelOwnerCacheValid = false;
            invalidateSharedGroupCaches();
        }
        this.markDirty();
    }

    public Map<Identifier, ItemStack> getUpgradeStorage() {
        return upgradeStorage;
    }

    public int getUpgradeScrollOffset() {
        return upgradeScrollOffset;
    }

    public void setUpgradeScrollOffset(int offset) {
        int maxOffset = Math.max(0, UpgradeRegistry.getUpgradeCount() - visibleRows);
        this.upgradeScrollOffset = Math.clamp(offset, 0, maxOffset);
    }

    public List<String> getHopperFilters() {
        return hopperFilters;
    }

    public boolean isHopperFilterBlacklist() {
        return hopperFilterBlacklist;
    }

    public void setHopperFilters(List<String> filters, boolean blacklist) {
        this.hopperFilters.clear();
        this.hopperFilters.addAll(filters);
        this.hopperFilterBlacklist = blacklist;
        this.markDirty();
    }

    public List<String> getFoodFilters() {
        return foodFilters;
    }

    public boolean isForbidden(UUID uuid) {
        return forbiddenPlayers.contains(uuid);
    }

    public void setForbidden(UUID uuid, boolean forbidden) {
        if (forbidden) {
            if (forbiddenPlayers.add(uuid)) {
                invalidateSharedGroupCaches();
                markDirty();
            }
        } else {
            if (forbiddenPlayers.remove(uuid)) {
                invalidateSharedGroupCaches();
                markDirty();
            }
        }
    }

    public Set<UUID> getForbiddenPlayers() {
        return Collections.unmodifiableSet(forbiddenPlayers);
    }

    public boolean isFoodFilterBlacklist() {
        return foodFilterBlacklist;
    }

    public void setFoodFilters(List<String> filters, boolean blacklist) {
        this.foodFilters.clear();
        this.foodFilters.addAll(filters);
        this.foodFilterBlacklist = blacklist;
        this.markDirty();
    }

    // ========== 经验系统接口 ==========

    public long getExperience() {
        return experience;
    }

    public boolean setExperience(long experience) {
        if (!writable()) return false;
        if (experience < 0) throw new IllegalArgumentException("Negative experience balance");
        this.experience = experience;
        this.markDirty();
        return true;
    }

    public boolean writable() { return ledger == null || ledger.writable(); }

    public static long saturatedSum(long a, long b) {
        return b > Long.MAX_VALUE - a ? Long.MAX_VALUE : a + b;
    }

    public boolean addExperience(long amount) {
        return writable() && setExperience(Math.addExact(experience, amount));
    }

    /** Validate every debit before changing any member or handing out a bottle. */
    public boolean spendSharedExperience(long cost) {
        if (cost <= 0 || !writable()) return false;
        var group = getSharedGroupWarehouses();
        long remaining = cost;
        for (PlayerWarehouse member : group) {
            if (!member.writable()) return false;
            remaining -= Math.min(remaining, member.experience);
            if (remaining == 0) break;
        }
        if (remaining != 0) return false;

        // The whole transfer has been admitted on the game thread. Don't split it
        // by polling the asynchronous writer again between member mutations.
        remaining = cost;
        for (PlayerWarehouse member : group) {
            long debit = Math.min(remaining, member.experience);
            if (debit == 0) continue;
            member.experience -= debit;
            remaining -= debit;
            member.markDirty();
            if (remaining == 0) break;
        }
        return true;
    }

    // ========== 裂隙升级数据接口 ==========

    public Identifier getRiftReturnDim() {
        return riftReturnDim;
    }

    public void setRiftReturnDim(Identifier dim) {
        this.riftReturnDim = dim;
        markDirty();
    }

    public net.minecraft.core.BlockPos getRiftReturnPos() {
        return riftReturnPos;
    }

    public void setRiftReturnPos(net.minecraft.core.BlockPos pos) {
        this.riftReturnPos = pos;
        markDirty();
    }

    public float getRiftReturnYaw() {
        return riftReturnYaw;
    }

    public void setRiftReturnYaw(float yaw) {
        this.riftReturnYaw = yaw;
        markDirty();
    }

    public float getRiftReturnPitch() {
        return riftReturnPitch;
    }

    public void setRiftReturnPitch(float pitch) {
        this.riftReturnPitch = pitch;
        markDirty();
    }

    public int getRiftPlotX() {
        return riftPlotX;
    }

    public void setRiftPlotX(int x) {
        this.riftPlotX = x;
        markDirty();
    }

    public int getRiftPlotZ() {
        return riftPlotZ;
    }

    public void setRiftPlotZ(int z) {
        this.riftPlotZ = z;
        markDirty();
    }

    public boolean isRiftInitialized() {
        return riftInitialized;
    }

    public void setRiftInitialized(boolean initialized) {
        this.riftInitialized = initialized;
        markDirty();
    }

    public net.minecraft.core.BlockPos getRiftLastPos() {
        return riftLastPos;
    }

    public void setRiftLastPos(net.minecraft.core.BlockPos pos) {
        this.riftLastPos = pos;
        markDirty();
    }

    public float getRiftLastYaw() {
        return riftLastYaw;
    }

    public void setRiftLastYaw(float yaw) {
        this.riftLastYaw = yaw;
        markDirty();
    }

    public float getRiftLastPitch() {
        return riftLastPitch;
    }

    public void setRiftLastPitch(float pitch) {
        this.riftLastPitch = pitch;
        markDirty();
    }

    public UUID getAvatarUuid() {
        return avatarUuid;
    }

    public void setAvatarUuid(UUID uuid) {
        this.avatarUuid = uuid;
        markDirty();
    }

    public int getRiftBorderResendTicks() {
        return riftBorderResendTicks;
    }

    public void setRiftBorderResendTicks(int ticks) {
        this.riftBorderResendTicks = Math.max(0, ticks);
    }

    public boolean tickRiftBorderResend() {
        if (riftBorderResendTicks <= 0) {
            return false;
        }
        riftBorderResendTicks--;
        return true;
    }

    public boolean hasRiftPlot() {
        return riftPlotX != Integer.MIN_VALUE;
    }

    // ========== 数据访问接口（供逻辑层使用）==========

    /**
     * 获取存储列表（只读视图）。
     *
     * <p>这是给 UI / 外部遍历使用的派生视图，由 {@link #unifiedStorage} 惰性构建：
     * 只有数据版本变化后第一次访问时才会重建，因此一次存取不会再付出“重建整张物品表”的代价。
     * 返回的列表在下次数据变更前保持稳定，可以直接用于渲染循环。
     */
    public List<WarehouseEntry> getStorageList() {
        ensureLegacyView();
        return Collections.unmodifiableList(storage);
    }

    private void ensureLegacyView() {
        long revision = unifiedStorage.getLastModified();
        if (!legacyViewStale && legacyViewRevision == revision) {
            return;
        }
        rebuildLegacyStorageViewFromUnified();
    }

    /** 使旧版视图失效（数据版本变化的下一次读取才会真正重建）。 */
    private void invalidateLegacyView() {
        legacyViewStale = true;
    }

    /**
     * 从统一存储重建旧版条目视图（物品 / 流体）。
     *
     * <p>正常情况下无需手动调用：{@link #getStorageList()} 会按需重建。
     * 仅当调用方刚改完数据、并需要立即在同一帧内读取视图时才需要显式触发。
     */
    public void rebuildLegacyStorageViewFromUnified() {
        storage.clear();
        fluidStorage.clear();
        // 用只读实时视图而不是复制整份索引：重建视图本身是 O(条目数)，
        // 再复制一份索引只会让大仓库的每次重建多一次等量分配。
        Map<WarehouseStackKey, Integer> slotIndex = unifiedStorage.slotIndexView();
        for (Map.Entry<WarehouseStackKey, Long> entry : unifiedStorage.view().entrySet()) {
            WarehouseStackKey key = entry.getKey();
            long amount = entry.getValue();
            if (amount <= 0) {
                continue;
            }
            if (key instanceof ItemWarehouseKey itemKey) {
                // 用 key 构造：百万条目时避免在这里复制 100 万份 ItemStack（每份都带组件/NBT）。
                WarehouseEntry warehouseEntry = new WarehouseEntry(itemKey, amount);
                // lastUpdated 必须来自持久化的“最后触碰时间”，否则客户端每次重建条目都会把
                // 排序键刷新成“现在”，导致“按更新时间排序”完全失效、且客户端与服务端排序不一致。
                warehouseEntry.setLastUpdated(unifiedStorage.getLastTouched(key));
                // 稳定 tiebreaker：客户端与服务端拿到相同的逻辑槽位号，排序结果才会一致。
                warehouseEntry.setSortOrdinal(slotIndex.getOrDefault(key, 0));
                warehouseEntry.setPinned(isPinnedItem(BuiltInRegistries.ITEM.getKey(itemKey.item())));
                storage.add(warehouseEntry);
            } else if (key instanceof ToolWarehouseKey) {
                // 工具容器条目保留在 unified_storage 中并计入容量，但不进入主仓库列表。
            } else if (key instanceof FluidWarehouseKey fluidKey) {
                fluidStorage.put(fluidKey.variant(), amount);
            }
        }
        legacyViewStale = false;
        legacyViewRevision = unifiedStorage.getLastModified();
    }

    /**
     * 获取流体存储映射表（只读视图，按需从统一存储重建）。
     *
     * @return 流体变体到数量的映射
     */
    public Map<FluidVariant, Long> getFluidStorageMap() {
        ensureLegacyView();
        return Collections.unmodifiableMap(fluidStorage);
    }

    /**
     * 获取指定流体的数量。
     *
     * <p>直接查权威表：这条路径在流体插入/抽取的热循环里被调用，
     * 依赖可能过期的派生视图会读到旧数量。
     *
     * @param variant 流体变体
     * @return 流体数量
     */
    public long getFluidAmount(FluidVariant variant) {
        return unifiedStorage.getAmount(new FluidWarehouseKey(variant));
    }

    public long insertItemToUnified(ItemStack stack, long amount, boolean simulate) {
        if (stack.isEmpty() || amount <= 0) {
            return 0;
        }
        ItemWarehouseKey key = new ItemWarehouseKey(stack);
        return ledger == null ? unifiedStorage.insert(key, amount, simulate) : changeItem(key, amount, true, simulate);
    }

    public long insertToolItemToUnified(int slot, ItemStack stack, long amount, boolean simulate) {
        if (stack.isEmpty() || amount <= 0 || !writable()) {
            return 0;
        }
        ToolWarehouseKey key = new ToolWarehouseKey(slot, stack);
        return unifiedStorage.insert(key, amount, simulate);
    }

    public long extractToolItemFromUnified(int slot, ItemStack stack, long amount, boolean simulate) {
        if (stack.isEmpty() || amount <= 0 || !writable()) {
            return 0;
        }
        ToolWarehouseKey key = new ToolWarehouseKey(slot, stack);
        return unifiedStorage.extract(key, amount, simulate);
    }

    public ItemStack getToolSlotStack(int slot) {
        if (slot < 0 || slot >= ToolWarehouseKey.SLOT_COUNT) {
            return ItemStack.EMPTY;
        }
        // 工具桶内至多 9 个 key，按桶遍历比“快照整张仓库表”便宜得多。
        for (WarehouseStackKey key : unifiedStorage.getTypeBucketView(WarehouseStackKey.TYPE_TOOL)) {
            if (key instanceof ToolWarehouseKey toolKey && toolKey.slot() == slot) {
                long amount = unifiedStorage.getAmount(toolKey);
                if (amount <= 0) {
                    return ItemStack.EMPTY;
                }
                ItemStack stack = toolKey.toStack();
                stack.setCount((int) Math.min(amount, stack.getMaxStackSize()));
                return stack;
            }
        }
        return ItemStack.EMPTY;
    }

    public long getToolSlotAmount(int slot) {
        if (slot < 0 || slot >= ToolWarehouseKey.SLOT_COUNT) {
            return 0;
        }
        for (WarehouseStackKey key : unifiedStorage.getTypeBucketView(WarehouseStackKey.TYPE_TOOL)) {
            if (key instanceof ToolWarehouseKey toolKey && toolKey.slot() == slot) {
                return unifiedStorage.getAmount(toolKey);
            }
        }
        return 0;
    }

    public boolean setToolSlotStack(int slot, ItemStack stack) {
        if (!writable() || slot < 0 || slot >= ToolWarehouseKey.SLOT_COUNT) {
            return false;
        }
        batchChanges(() -> {
            // 每个工具槽位只能有一个 key，先精确移除该槽的旧内容，再放入新内容。
            ToolWarehouseKey existing = null;
            for (WarehouseStackKey key : unifiedStorage.getTypeBucketView(WarehouseStackKey.TYPE_TOOL)) {
                if (key instanceof ToolWarehouseKey toolKey && toolKey.slot() == slot) {
                    existing = toolKey;
                    break;
                }
            }
            if (existing != null) {
                unifiedStorage.extract(existing, Long.MAX_VALUE, false);
            }
            if (!stack.isEmpty()) {
                unifiedStorage.insert(new ToolWarehouseKey(slot, stack), stack.getCount(), false);
            }
        });
        return true;
    }

    public long extractItemFromUnified(ItemStack stack, long amount, boolean simulate) {
        if (stack.isEmpty() || amount <= 0) {
            return 0;
        }
        ItemWarehouseKey key = new ItemWarehouseKey(stack);
        return ledger == null ? unifiedStorage.extract(key, amount, simulate) : changeItem(key, amount, false, simulate);
    }

    private long changeItem(ItemWarehouseKey key, long amount, boolean insert, boolean simulate) {
        long moved = ledger.change(key, amount, insert, simulate);
        if (moved > 0 && !simulate) {
            if (itemBatchDepth > 0) itemBatchDirty = true;
            else if (!ledger.deferred()) markDirty();
        }
        return moved;
    }

    public int totalStoredTypes() { return unifiedStorage.size() + (ledger == null ? 0 : ledger.size()); }
    public long totalStoredAmount() {
        long total = ledger == null ? 0 : ledger.total();
        for (long amount : unifiedStorage.view().values()) {
            if (Long.MAX_VALUE - total < amount) return Long.MAX_VALUE;
            total += amount;
        }
        return total;
    }
    public WarehouseEntry firstMatchingItem(java.util.function.Predicate<ItemStack> predicate, boolean newestFirst) {
        return candidate(null, predicate, newestFirst, false);
    }
    private record ItemMatch(net.minecraft.world.item.Item item) implements java.util.function.Predicate<ItemStack> {
        public boolean test(ItemStack stack) { return stack.is(item); }
    }
    public WarehouseEntry firstOfItem(net.minecraft.world.item.Item item, boolean newestFirst) {
        return candidate(item, new ItemMatch(item), newestFirst, false);
    }
    public WarehouseEntry bestFood(java.util.function.Predicate<ItemStack> predicate) {
        return candidate(null, predicate, false, true);
    }
    private WarehouseEntry candidate(net.minecraft.world.item.Item item, java.util.function.Predicate<ItemStack> predicate,
                                     boolean newestFirst, boolean food) {
        if (ledger != null) return ledger.candidate(item,predicate,newestFirst,food);
        WarehouseEntry found = null;
        for (WarehouseEntry e : getStorageList()) {
            ItemStack stack=e.getItemStack();
            if (food && !stack.has(net.minecraft.core.component.DataComponents.FOOD)) continue;
            if (!predicate.test(stack)) continue;
            if (food && found!=null && found.getCount()>=e.getCount()) continue;
            found=e;
            if (!newestFirst && !food) break;
        }
        return found;
    }

    public long insertFluidToUnified(FluidVariant variant, long amount, boolean simulate) {
        if (amount <= 0 || variant.isBlank() || !writable()) {
            return 0;
        }
        FluidWarehouseKey key = new FluidWarehouseKey(variant);
        return unifiedStorage.insert(key, amount, simulate);
    }

    public long extractFluidFromUnified(FluidVariant variant, long amount, boolean simulate) {
        if (amount <= 0 || variant.isBlank() || !writable()) {
            return 0;
        }
        FluidWarehouseKey key = new FluidWarehouseKey(variant);
        return unifiedStorage.extract(key, amount, simulate);
    }

    /**
     * 客户端应用服务端下发的“非物品状态”。
     *
     * <p>这个入口只做赋值、不触发任何上行同步，因此不会形成回环。
     * 参数很多是刻意的：它把「状态数据包里的全部字段」一次性对齐，避免遗漏某个字段导致
     * 客户端与服务端的设置长期不一致（例如排序方式改了、界面上却还是旧值）。
     */
    public void applyRemoteState(
            String ownerName,
            boolean enabled,
            WarehouseType type,
            boolean folded,
            int visibleRows,
            int upgradeScrollOffset,
            int sortMode,
            boolean ascending,
            boolean quickInteraction,
            boolean smartCollapse,
            boolean craftRefill,
            long experience,
            java.util.List<String> pinnedItemIds,
            java.util.List<com.portablestorage.network.WarehouseClientState.UpgradeEntry> upgrades,
            java.util.List<String> hopperFilters,
            boolean hopperFilterBlacklist,
            java.util.List<String> foodFilters,
            boolean foodFilterBlacklist,
            java.util.List<UUID> forbiddenPlayers,
            com.portablestorage.network.WarehouseClientState.RiftState rift) {
        this.ownerName = ownerName;
        this.enabled = enabled;
        this.type = type;
        this.isFolded = folded;
        this.visibleRows = visibleRows;
        this.upgradeScrollOffset = upgradeScrollOffset;
        this.sortMode = sortMode;
        this.isAscending = ascending;
        this.quickInteraction = quickInteraction;
        this.smartCollapse = smartCollapse;
        this.craftRefill = craftRefill;
        this.experience = experience;

        this.pinnedItemIds.clear();
        for (String id : pinnedItemIds) {
            Identifier parsed = Identifier.tryParse(id);
            if (parsed != null) {
                this.pinnedItemIds.add(parsed);
            }
        }

        this.upgradeStorage.clear();
        for (var entry : upgrades) {
            if (!entry.stack().isEmpty()) {
                this.upgradeStorage.put(entry.id(), entry.stack().copy());
            }
        }
        // 升级集合被整体替换：绑定木桶的解析缓存必须失效，否则客户端会保留旧的共享关系。
        barrelOwnerCacheValid = false;

        this.hopperFilters.clear();
        this.hopperFilters.addAll(hopperFilters);
        this.hopperFilterBlacklist = hopperFilterBlacklist;

        this.foodFilters.clear();
        this.foodFilters.addAll(foodFilters);
        this.foodFilterBlacklist = foodFilterBlacklist;

        this.forbiddenPlayers.clear();
        this.forbiddenPlayers.addAll(forbiddenPlayers);

        if (rift != null) {
            this.riftReturnDim = rift.returnDim();
            this.riftReturnPos = rift.returnX() == null ? null
                    : new net.minecraft.core.BlockPos(rift.returnX(), rift.returnY(), rift.returnZ());
            this.riftReturnYaw = rift.returnYaw();
            this.riftReturnPitch = rift.returnPitch();
            this.riftPlotX = rift.plotX();
            this.riftPlotZ = rift.plotZ();
            this.riftInitialized = rift.initialized();
            this.riftLastPos = rift.lastX() == null ? null
                    : new net.minecraft.core.BlockPos(rift.lastX(), rift.lastY(), rift.lastZ());
            this.riftLastYaw = rift.lastYaw();
            this.riftLastPitch = rift.lastPitch();
            this.avatarUuid = rift.avatarUuid();
        }
        invalidateSharedGroupCaches();
        invalidateAllCaches();
    }

    private Identifier getItemId(ItemStack stack) {
        return BuiltInRegistries.ITEM.getKey(stack.getItem());
    }

    /** 该物品 ID 是否被本仓库收藏（跨仓库共享组判断请使用 {@link WarehouseViewBuilder}）。 */
    public boolean isPinnedItem(ItemStack stack) {
        Identifier id = getItemId(stack);
        return id != null && pinnedItemIds.contains(id);
    }

    /**
     * 该物品 ID 是否被收藏。
     */
    public boolean isPinnedItem(Identifier itemId) {
        return itemId != null && pinnedItemIds.contains(itemId);
    }

    /**
     * 客户端应用同步时设置收藏状态：只更新本地集合，不回写服务端、不推进脏计数。
     * 收藏是“按物品 ID”存储的，因此同步时按 ID 合并即可。
     */
    public void setPinnedItemFromSync(Identifier itemId, boolean pinned) {
        if (itemId == null) {
            return;
        }
        if (pinned) {
            pinnedItemIds.add(itemId);
        } else {
            pinnedItemIds.remove(itemId);
        }
        for (WarehouseEntry entry : storage) {
            if (itemId.equals(getItemId(entry.getItemStack()))) {
                entry.setPinned(pinned);
            }
        }
        invalidateRenderedCaches();
    }

    public void setPinnedItem(Identifier itemId, boolean pinned) {
        if (itemId == null) {
            return;
        }
        boolean changed = pinned ? pinnedItemIds.add(itemId) : pinnedItemIds.remove(itemId);
        if (!changed) {
            return;
        }
        for (WarehouseEntry entry : storage) {
            if (itemId.equals(getItemId(entry.getItemStack()))) {
                entry.setPinned(pinned);
            }
        }
        markDirty();
    }

    /** 本仓库为某个 key 分配的逻辑槽位号（稳定排序序号）。 */
    public int getOrdinalOf(WarehouseStackKey key) {
        Integer slot = unifiedStorage.slotIndexView().get(key);
        // 未命中（例如刚被淘汰尚未重建索引）：退回哈希值。它同样是“两端可复现”的稳定值，
        // 只是不保证唯一；作为排序的最后一级 tiebreaker 足够用，且不会让客户端/服务端分叉。
        return slot != null ? slot : key.hashCode();
    }

    /**
     * 为渲染视图追加“派生条目”：流体桶（虚拟物品）与瓶装经验。
     * 这些不是仓库里真实存在的 key，而是由聚合数据合成的展示项，因此单独构建。
     */
    void appendDerivedEntries(WarehouseViewBuilder.View view, List<WarehouseEntry> out) {
        // forEachFluid：单仓库快速路径下直接过滤实时视图，不会把物品 key 误当成流体。
        view.forEachFluid((fluidKey, amount) -> {
            FluidVariant variant = fluidKey.variant();
            boolean infinite = isInfinite(variant, amount);
            long bucketCount = infinite ? WarehouseConstants.INFINITE_COUNT : (amount / FluidConstants.BUCKET);
            if (bucketCount <= 0 && !infinite) {
                return;
            }
            net.minecraft.world.item.Item virtualItem = getVirtualItemForFluid(variant);
            if (virtualItem == null) {
                return;
            }
            ItemStack fluidStack = new ItemStack(virtualItem);
            fluidStack.applyComponents(variant.getComponents());
            if (infinite) {
                net.minecraft.nbt.CompoundTag infiniteTag = new net.minecraft.nbt.CompoundTag();
                infiniteTag.putBoolean(WarehouseConstants.INFINITE_TAG, true);
                fluidStack.set(net.minecraft.core.component.DataComponents.CUSTOM_DATA,
                        net.minecraft.world.item.component.CustomData.of(infiniteTag));
            }
            WarehouseEntry fluidEntry = new WarehouseEntry(fluidStack, bucketCount);
            fluidEntry.setSortOrdinal(view.ordinal(fluidKey));
            fluidEntry.setLastUpdated(view.lastTouched(fluidKey));
            fluidEntry.setPinned(view.isPinned(fluidStack));
            out.add(fluidEntry);
        });

        if (!view.hasExperienceUpgrade()) {
            return;
        }
        ItemStack xpStack = new ItemStack(com.portablestorage.item.ModItems.BOTTLED_EXPERIENCE);
        List<net.minecraft.network.chat.Component> lore = new ArrayList<>();
        lore.add(net.minecraft.network.chat.Component
                .translatable("tooltip.portablestorage.experience.stored", view.experience())
                .withStyle(net.minecraft.ChatFormatting.GRAY));
        lore.add(net.minecraft.network.chat.Component.literal(" "));
        ItemStack upgradeStack = view.experienceUpgrade();
        int step = upgradeStack.isEmpty() ? 0
                : com.portablestorage.upgrade.ExperienceUpgrade.getStep(upgradeStack);
        boolean maintain = !upgradeStack.isEmpty()
                && com.portablestorage.upgrade.ExperienceUpgrade.isMaintaining(upgradeStack);
        net.minecraft.ChatFormatting hintColor = maintain ? net.minecraft.ChatFormatting.RED
                : net.minecraft.ChatFormatting.GRAY;
        lore.add(net.minecraft.network.chat.Component
                .translatable("tooltip.portablestorage.experience.withdraw", step).withStyle(hintColor));
        lore.add(net.minecraft.network.chat.Component
                .translatable("tooltip.portablestorage.experience.deposit", step).withStyle(hintColor));
        lore.add(net.minecraft.network.chat.Component.translatable("tooltip.portablestorage.experience.exchange")
                .withStyle(hintColor));
        if (maintain) {
            lore.add(net.minecraft.network.chat.Component
                    .translatable("tooltip.portablestorage.experience.maintain_blocked")
                    .withStyle(net.minecraft.ChatFormatting.RED));
        }
        xpStack.set(net.minecraft.core.component.DataComponents.LORE,
                new net.minecraft.world.item.component.ItemLore(lore));
        WarehouseEntry xpEntry = new WarehouseEntry(xpStack, view.experience());
        xpEntry.setPinned(view.isPinned(xpStack));
        out.add(xpEntry);
    }

    public Set<Identifier> getPinnedItemIds() {
        return Collections.unmodifiableSet(pinnedItemIds);
    }

    /**
     * 整表快照。
     *
     * <p><b>不要用它做事务回滚</b>——复制成本与仓库规模成正比。日常操作请用
     * {@link #beginUndoLog()} / {@link #endUndoLog(boolean)}，它们只记录改过的 key。
     * 这个方法保留给“确实需要整份副本”的场合（导出、调试、存档迁移）。
     */
    public Map<WarehouseStackKey, Long> unifiedStorageSnapshot() {
        return unifiedStorage.snapshot();
    }

    /**
     * 开始记录一次可回滚操作的撤销日志。
     *
     * @return {@code false} 表示当前已经在录制（嵌套），由外层负责收尾
     */
    private record Savepoint(UnifiedWarehouseStorage.Savepoint storage, long experience) {}
    private final java.util.Deque<Savepoint> savepoints = new java.util.ArrayDeque<>();
    public boolean beginUndoLog() {
        if (ledger != null) {
            ledger.begin();
            savepoints.push(new Savepoint(unifiedStorage.openSavepoint(), experience));
            return savepoints.size() == 1;
        }
        return unifiedStorage.beginUndoLog();
    }

    /**
     * 结束录制；{@code rollback} 为 {@code true} 时把本次改动全部撤销。
     *
     * @return 本次的撤销日志；{@code null} 表示处于嵌套层、由外层处理。
     *         {@link #isUndoLogOverflowed()} 为 {@code true} 时日志不完整，调用方应视为无法回滚
     */
    public Map<WarehouseStackKey, Long> endUndoLog(boolean rollback) {
        if (ledger != null) {
            var point = savepoints.pop();
            if (rollback) {
                point.storage().run();
                experience = point.experience();
            }
            unifiedStorage.releaseSavepoint(point.storage());
            ledger.end(rollback);
            if (rollback) invalidateAllCaches();
            else if (savepoints.isEmpty()) markDirty();
            return savepoints.isEmpty() ? Map.of() : null;
        }
        Map<WarehouseStackKey, Long> journal = unifiedStorage.endUndoLog(rollback);
        if (journal != null) {
            // 回滚是“整段撤销”，缓存必须一次性失效；正常提交则让下一次读取自行重建。
            invalidateAllCaches();
        }
        return journal;
    }

    public void restoreUnifiedStorageSnapshot(Map<WarehouseStackKey, Long> snapshot) {
        // 视图是惰性的，这里只替换权威数据；下一次 getStorageList() 会自动重建。
        withSuppressedDirtyNotifications(() -> {
            unifiedStorage.replaceAll(snapshot == null ? Map.of() : snapshot);
            return null;
        });
    }

    public <T> T withSuppressedDirtyNotifications(Supplier<T> action) {
        boolean previous = suppressDirtyNotifications;
        suppressDirtyNotifications = true;
        try {
            return action.get();
        } finally {
            suppressDirtyNotifications = previous;
        }
    }

    public long getStorageRevision() {
        return unifiedStorage.getLastModified() + (ledger == null ? 0 : ledger.revision());
    }

    /**
     * 在大批量写入期间折叠“版本推进 + 缓存失效 + 同步触发”。
     *
     * <p>见 {@code UnifiedWarehouseStorage#withDeferredVersion}：写 100 万条会分很多批，
     * 若每批都推进版本号，每次窗口推送都要重建并排序整座仓库。
     *
     * @return {@code action} 的返回值
     */
    public <T> T withDeferredVersion(Supplier<T> action) {
        return unifiedStorage.withDeferredVersion(action);
    }

    /** 开始跨 tick 的版本折叠（配合 {@link #endDeferredVersion()}）。 */
    public void beginDeferredVersion() {
        unifiedStorage.beginDeferredVersion();
    }

    /** 结束跨 tick 的版本折叠；深度归零时一次性推进版本并通知。 */
    public void endDeferredVersion() {
        unifiedStorage.endDeferredVersion();
    }

    public long getStateRevision() {
        return stateRevision;
    }

    public long getDirtyCount() {
        return dirtyCount;
    }

    public int getLoadedSchemaVersion() {
        return ledger == null ? loadedSchemaVersion : 3;
    }

    public boolean isLoadedFromUnifiedStorage() {
        return loadedFromUnifiedStorage;
    }

    public int getTargetSchemaVersion() {
        return ledger == null ? WAREHOUSE_SCHEMA_V2 : 3;
    }

    public Map<String, Integer> getTypeBucketStats() {
        Map<String, Integer> result = new LinkedHashMap<>();
        for (Map.Entry<String, Set<WarehouseStackKey>> entry : unifiedStorage.getTypeBucketsSnapshot().entrySet()) {
            result.put(entry.getKey(), entry.getValue().size());
        }
        if (ledger != null) result.put(WarehouseStackKey.TYPE_ITEM, ledger.size());
        return result;
    }

    public int getLogicalSlotCount() {
        return totalStoredTypes();
    }

    // ========== 供同步层使用的只读访问（避免复制整张表）==========

    /** 统一存储的只读实时视图。 */
    public Map<WarehouseStackKey, Long> getUnifiedStorageView() {
        return unifiedStorage.view();
    }

    /**
     * 获取共享组合并后的权威视图。
     *
     * <p>它和渲染缓存共享同一份聚合结果：{@code getSortedEntries()} 重建 baseCache 时顺便写入。
     * 注意这里不能用 {@code baseCache != null} 作为“视图已构建”的判断——冻结（静态模式）时
     * 渲染走 frozenCache，baseCache 可能是空的。
     */
    public WarehouseViewBuilder.View viewForSync() {
        if (currentView == null) {
            currentView = WarehouseViewBuilder.build(this);
        }
        return currentView;
    }

    /** 某个 key 的最后触碰时间（毫秒）。 */
    public long getLastTouched(WarehouseStackKey key) {
        return unifiedStorage.getLastTouched(key);
    }

    /**
     * 把一段连续的修改合并成一次脏通知 / 一次缓存失效。
     *
     * <p>典型场景：一次 shift+点击把整组物品存入仓库、一次合成补充同时扣多个材料。
     * 没有批处理时每个 key 都会独立触发一次通知，仓库越大越明显。
     */
    public boolean batchChanges(Runnable action) {
        // 注意：必须把 batch 的“最后一次通知”也放进抑制范围内。
        // unifiedStorage.batch 会在退出时调用 onChanged -> markDirty()，如果那一次通知已经发出，
        // 外面再补一次 markDirty 就会重复（脏计数 +1 两次、同步排队两次），正好抵消批处理的意义。
        boolean[] changed = {false};
        withSuppressedDirtyNotifications(() -> {
            itemBatchDepth++;
            try { changed[0] = unifiedStorage.batch(action); }
            finally {
                if (--itemBatchDepth == 0 && itemBatchDirty) { itemBatchDirty = false; changed[0] = true; }
            }
            return null;
        });
        if (changed[0]) {
            markDirty();
        }
        return changed[0];
    }

    // ========== 按需同步：客户端只持有可见窗口 ==========

    /** 客户端当前持有的窗口条目（与 {@link #getSortedEntries()} 的可见段一一对应）。 */
    private List<WarehouseEntry> remoteWindow = List.of();
    /**
     * 该实例是否处于“按需同步”模式。
     *
     * <p>为 {@code true} 时，{@link #getSortedEntries()} 直接返回服务端算好的窗口，
     * 不再尝试在本地重建全量列表 —— 客户端根本没有全量数据。
     */
    private boolean windowMode;
    /** 服务端排序+过滤后的条目总数（用于滚动条与“共 N 项”）。 */
    private int remoteTotalEntries;

    /**
     * 应用服务端推送的可见窗口。
     *
     * <p>客户端<b>只</b>持有这一窗数据：窗口之外的物品它一无所知，也不会去猜。
     * 这样仓库规模再大，客户端的常驻内存都只有一屏的量。
     *
     * <p>窗口是整体替换的，不做增量合并 —— 一窗最多几十条，重发的代价远低于
     * 维护“窗口增量”的复杂度，也天然避免了两端游标不一致。
     *
     * @param entries      窗口内的条目（已按显示顺序）
     * @param totalEntries 排序+过滤后的总数
     * @param scrollOffset 服务端当前滚动偏移（行）
     * @param visibleRows  服务端当前可见行数
     */
    public void applyRemoteWindow(List<WarehouseEntry> entries, int totalEntries, int scrollOffset,
            int visibleRows) {
        this.windowMode = true;
        this.remoteWindow = List.copyOf(entries);
        this.remoteTotalEntries = totalEntries;
        // 采纳服务端下发的偏移：窗口内容就是按这个偏移算出来的，
        // 客户端若保留自己的旧值，画面与内容就会错开一屏。
        // 客户端滚动时是“先本地更新 + 通知服务端”，服务端立即用新偏移重算，
        // 因此不会出现来回跳动。
        this.scrollOffset = scrollOffset;
        this.visibleRows = visibleRows;
        // 窗口是“服务端算好的显示结果”，客户端本地不再重排，直接落地。
        // 清理所有派生缓存，但要保留窗口本身（见 getSortedEntries 的 windowMode 分支）。
        this.baseCache = null;
        this.filteredCache = null;
        this.collapsedCache = null;
        this.frozenCache = null;
        this.currentView = null;
        this.sortedCache = new ArrayList<>(remoteWindow);
        this.baseCacheRevision = -1;
        this.filteredCacheRevision = -1;
        this.collapsedCacheRevision = -1;
        this.sortedCacheRevision = -1;
        invalidateLegacyView();
    }

    /** 客户端当前窗口内的条目数（渲染用）。 */
    public int getRemoteWindowSize() {
        return remoteWindow.size();
    }

    /** 服务端排序+过滤后的总条目数（滚动条用）。 */
    public int getRemoteTotalEntries() {
        return remoteTotalEntries;
    }

    /**
     * 把“窗口内槽位”换算成 {@link #getSortedEntries()} 里的下标。
     *
     * <p>务必使用这个入口，不要在各处手写 {@code slot + scrollOffset * 9}：
     * 窗口模式下 {@code getSortedEntries()} 返回的<b>本身就是当前可见段</b>，
     * 再叠加滚动偏移会把所有槽位访问整体错位一屏。
     */
    private int toAbsoluteIndex(int windowSlot) {
        return windowMode ? windowSlot : windowSlot + scrollOffset * WarehouseConstants.SLOTS_PER_ROW;
    }

    /**
     * 渲染与滚动条需要的“条目总数”。
     *
     * <p>窗口模式下本地只有一窗数据，用它来算滚动条会得到错误的“总行数”
     * （一屏 54 条永远只有 6 行）。因此这里统一走这个入口：
     * 客户端返回服务端告知的总数，服务端返回本地排序结果的真实大小。
     */
    public int totalDisplayEntries() {
        return windowMode ? remoteTotalEntries : getSortedEntries().size();
    }

    /** 该实例是否处于“按需同步”模式（客户端镜像）。 */
    public boolean isWindowMode() {
        return windowMode;
    }

    /** 标记该实例为按需同步的客户端镜像。 */
    public void setWindowMode(boolean windowMode) {
        this.windowMode = windowMode;
    }

    /** A missing cold row is pending, not permission to move on to another member. */
    public boolean prepareItem(ItemStack stack) {
        return ledger == null || ledger.prepare(new ItemWarehouseKey(stack));
    }

    public long getStoredItemAmount(ItemStack stack) {
        if (stack.isEmpty()) {
            return 0;
        }
        ItemWarehouseKey key = new ItemWarehouseKey(stack);
        return ledger == null ? unifiedStorage.getAmount(key) : ledger.amount(key);
    }

    public int getStoredItemTypeCount() {
        return (ledger == null ? unifiedStorage.getTypeCount(WarehouseStackKey.TYPE_ITEM) : ledger.size()) + unifiedStorage.getTypeCount(WarehouseStackKey.TYPE_TOOL);
    }

    /**
     * 标记数据已修改，触发缓存失效和同步
     */
    public void markDirty() {
        if (ledger != null && ledger.deferred()) return;
        markDirtyInternal(new HashSet<>());
        if (suppressDirtyNotifications) {
            return;
        }
        dirtyCount++;
        if (onChanged != null) {
            onChanged.accept(this);
        }
    }

    /**
     * 内部标记脏数据方法，防止循环引用
     * 
     * @param visited 已访问的 UUID 集合
     */
    private void markDirtyInternal(Set<UUID> visited) {
        if (!visited.add(this.ownerUuid))
            return;

        stateRevision++;
        invalidateRenderedCaches();
        invalidateLegacyView();

        // 通知共享组内其他成员失效缓存（共享组成员的数据变了，聚合视图必须重建）
        if (warehouseDirectory != null) {
            for (PlayerWarehouse pw : getSharedGroupWarehouses()) {
                if (pw != this) {
                    pw.invalidateRenderedCaches();
                }
            }
        }
    }

    /** 只重置渲染缓存链（base → filtered → collapsed → sorted），不改版本号。 */
    private void invalidateRenderedCaches() {
        this.baseCache = null;
        this.filteredCache = null;
        this.collapsedCache = null;
        this.sortedCache = null;
        this.currentView = null;
        this.baseCacheRevision = -1;
        this.filteredCacheRevision = -1;
        this.collapsedCacheRevision = -1;
        this.sortedCacheRevision = -1;
    }

    /**
     * 仅使 UI 缓存失效，不触发 CCA 同步和持久化
     * UI 状态改变（如搜索、排序切换）通常只需要从 filtered 级开始失效
     */
    public void markUIChanged() {
        this.filteredCache = null;
        this.collapsedCache = null;
        this.sortedCache = null;
        this.filteredCacheRevision = -1;
        this.collapsedCacheRevision = -1;
        this.sortedCacheRevision = -1;
    }

    /** 清除所有缓存（含 baseCache），不触发 onChanged。供客户端应用服务端 pinned 更新后刷新显示。 */
    public void invalidateAllCaches() {
        invalidateRenderedCaches();
        invalidateLegacyView();
    }

    // ========== Container 接口实现 ==========

    @Override
    public int getContainerSize() {
        return visibleRows * 9;
    }

    @Override
    public boolean isEmpty() {
        // 直接查权威表，避免依赖可能已过期的惰性视图。
        return totalStoredTypes() == 0;
    }

    /**
     * 检查仓库是否完全为空（包括物品、流体、经验和升级）
     */
    public boolean isFullyEmpty() {
        return totalStoredTypes() == 0 && experience == 0 && upgradeStorage.isEmpty();
    }

    @Override
    public ItemStack getItem(int slot) {
        List<WarehouseEntry> sorted = getSortedEntries();
        // 窗口模式下 sorted 已经是从当前滚动位置切好的一窗数据，不能再加偏移。
        int actualIndex = toAbsoluteIndex(slot);
        if (actualIndex >= 0 && actualIndex < sorted.size()) {
            return sorted.get(actualIndex).getItemStack();
        }
        return ItemStack.EMPTY;
    }

    @Override
    public ItemStack removeItem(int slot, int amount) {
        return WarehouseManager.removeItem(this, slot, amount, false);
    }

    @Override
    public ItemStack removeItemNoUpdate(int slot) {
        return WarehouseManager.removeItem(this, slot, Integer.MAX_VALUE, true);
    }

    @Override
    public void setItem(int slot, ItemStack stack) {
        // 仓库内容由自定义点击逻辑和 WarehouseManager 管理
        // 忽略原版容器的 setItem 调用，防止在同步过程中数量意外累加
    }

    @Override
    public void setChanged() {
        this.markDirty();
    }

    @Override
    public boolean stillValid(Player player) {
        return enabled;
    }

    @Override
    public void clearContent() {
        if (ledger != null) ledger.clear();
        unifiedStorage.clear();
        rebuildLegacyStorageViewFromUnified();

        // 卸载并清除所有升级物品
        for (Map.Entry<Identifier, ItemStack> entry : new HashMap<>(upgradeStorage).entrySet()) {
            UpgradeType type = UpgradeRegistry.get(entry.getKey());
            if (type != null && !entry.getValue().isEmpty()) {
                type.onUninstall(this, entry.getValue());
            }
        }
        upgradeStorage.clear();
        // 升级清空后绑定关系一定失效，必须同时清掉缓存与共享组，否则玩家会继续“共享”到已移除的木桶。
        barrelOwnerCacheValid = false;
        invalidateSharedGroupCaches();

        this.markDirty();
    }

    @Override
    public java.util.Iterator<ItemStack> iterator() {
        List<WarehouseEntry> sorted = getSortedEntries();
        List<ItemStack> stacks = new ArrayList<>(sorted.size());
        for (WarehouseEntry entry : sorted) {
            stacks.add(entry.getItemStack());
        }
        return stacks.iterator();
    }

    // ========== 流体存储接口实现 (不再直接实现 Storage<FluidVariant>) ==========

    public long insert(FluidVariant resource, long maxAmount, TransactionContext transaction) {
        if (maxAmount <= 0 || resource.isBlank() || !writable())
            return 0;

        List<PlayerWarehouse> group = getSharedGroupWarehouses();
        long totalInserted = 0;
        long remaining = maxAmount;

        for (PlayerWarehouse pw : group) {
            if (remaining <= 0)
                break;
            long inserted = pw.insertInternal(resource, remaining, transaction);
            totalInserted += inserted;
            remaining -= inserted;
        }

        return totalInserted;
    }

    private long insertInternal(FluidVariant resource, long maxAmount, TransactionContext transaction) {
        // 无限流体检查
        if (isInfinite(resource, getFluidAmount(resource))) {
            return maxAmount; // 假装存入了，但实际不改变数值
        }

        transfer.updateSnapshots(transaction);
        // 视图是惰性的：写入权威表即可，读取路径会自行重建，无需在这里全量重建。
        return insertFluidToUnified(resource, maxAmount, false);
    }

    public long extract(FluidVariant resource, long maxAmount, TransactionContext transaction) {
        if (maxAmount <= 0 || resource.isBlank() || !writable())
            return 0;

        List<PlayerWarehouse> group = getSharedGroupWarehouses();
        long totalExtracted = 0;
        long remaining = maxAmount;

        for (PlayerWarehouse pw : group) {
            if (remaining <= 0)
                break;
            long extracted = pw.extractInternal(resource, remaining, transaction);
            totalExtracted += extracted;
            remaining -= extracted;
        }

        return totalExtracted;
    }

    private long extractInternal(FluidVariant resource, long maxAmount, TransactionContext transaction) {
        long current = getFluidAmount(resource);
        if (current <= 0)
            return 0;

        // 无限流体检查
        if (isInfinite(resource, current)) {
            return maxAmount; // 假装提取了，但实际不改变数值
        }

        transfer.updateSnapshots(transaction);
        return extractFluidFromUnified(resource, maxAmount, false);
    }

    private boolean isInfinite(FluidVariant fluid, long amount) {
        if (fluid.isOf(Fluids.LAVA)) {
            long threshold = com.portablestorage.config.ModConfig.lavaInfiniteThreshold;
            return threshold >= 0 && amount / FluidConstants.BUCKET >= threshold;
        }
        if (fluid.isOf(Fluids.WATER)) {
            long threshold = com.portablestorage.config.ModConfig.waterInfiniteThreshold;
            return threshold >= 0 && amount / FluidConstants.BUCKET >= threshold;
        }
        return false;
    }

    public java.util.Iterator<StorageView<FluidVariant>> fluidIterator() {
        List<PlayerWarehouse> group = getSharedGroupWarehouses();
        List<StorageView<FluidVariant>> views = new ArrayList<>();

        // 聚合所有仓库的流体视图。必须走 getFluidStorageMap()（会按需重建），
        // 直接读派生字段在惰性视图下可能读到过期数据。
        Map<FluidVariant, Long> merged = new LinkedHashMap<>();
        for (PlayerWarehouse pw : group) {
            for (Map.Entry<FluidVariant, Long> e : pw.getFluidStorageMap().entrySet()) {
                merged.merge(e.getKey(), e.getValue(), PlayerWarehouse::saturatedSum);
            }
        }

        for (Map.Entry<FluidVariant, Long> e : merged.entrySet()) {
            views.add(new StorageView<FluidVariant>() {
                @Override
                public long extract(FluidVariant resource, long maxAmount, TransactionContext transaction) {
                    if (resource.equals(e.getKey())) {
                        return PlayerWarehouse.this.extract(resource, maxAmount, transaction);
                    }
                    return 0;
                }

                @Override
                public boolean isResourceBlank() {
                    return e.getKey().isBlank();
                }

                @Override
                public FluidVariant getResource() {
                    return e.getKey();
                }

                @Override
                public long getAmount() {
                    return e.getValue();
                }

                @Override
                public long getCapacity() {
                    return Long.MAX_VALUE;
                }
            });
        }
        return views.iterator();
    }

    /** Fabric tracks nested savepoints and joins an inner commit to its parent. */
    private final SnapshotParticipant<Runnable> transfer = new SnapshotParticipant<>() {
        @Override protected Runnable createSnapshot() {
            if (ledger != null) ledger.begin();
            return unifiedStorage.openSavepoint();
        }
        @Override protected void readSnapshot(Runnable rollback) { rollback.run(); }
        @Override protected void releaseSnapshot(Runnable rollback) {
            boolean aborted = unifiedStorage.releaseSavepoint(rollback);
            if (ledger != null) ledger.end(aborted);
            if (aborted) invalidateAllCaches();
        }
        @Override protected void onFinalCommit() { markDirty(); }
    };
    public void participateIn(TransactionContext transaction, Runnable onFinalCommit) {
        for (PlayerWarehouse member : getSharedGroupWarehouses()) member.transfer.updateSnapshots(transaction);
        afterCommit(transaction, onFinalCommit);
    }

    private static void afterCommit(TransactionContext transaction, Runnable callback) {
        transaction.addCloseCallback((tx, result) -> {
            if (!result.wasCommitted()) return;
            if (tx.nestingDepth() > 0) afterCommit(tx.getOpenTransaction(tx.nestingDepth() - 1), callback);
            else tx.addOuterCloseCallback(outcome -> { if (outcome.wasCommitted()) callback.run(); });
        });
    }

    // ========== 状态控制 Getter/Setter ==========

    public int getScrollOffset() {
        return scrollOffset;
    }

    public void setScrollOffset(int offset) {
        // 用 totalDisplayEntries：客户端窗口模式下本地只有一窗数据，
        // 用本地 size 会把滚动上限算成“一屏”，导致滚不动。
        int maxRows = (int) Math.ceil(totalDisplayEntries() / 9.0);
        int maxOffset = Math.max(0, maxRows - visibleRows);
        this.scrollOffset = Math.clamp(offset, 0, maxOffset);
        // 滚动不触发任何缓存失效
    }

    public int getVisibleRows() {
        return visibleRows;
    }

    public void setVisibleRows(int rows) {
        this.visibleRows = Math.clamp(rows, 1, 12);
        this.scrollOffset = 0;
        this.markDirty(); // 布局改变建议全局更新
    }

    public boolean isFolded() {
        return isFolded;
    }

    public void setFolded(boolean folded) {
        if (!enabled && !folded)
            return;
        this.isFolded = folded;
        // 折叠不影响数据，仅影响渲染，不触发缓存失效
    }

    public int getSortMode() {
        return sortMode;
    }

    public void setSortMode(int mode) {
        this.sortMode = mode;
        this.sortedCache = null; // 仅使最后一级缓存失效
    }

    /**
     * 切换某个可见槽位的收藏状态。
     *
     * @return 被切换的物品 ID；槽位越界或该条目不能收藏（例如流体/经验）时返回 {@code null}
     */
    public Identifier togglePinned(int slotIndex) {
        List<WarehouseEntry> sorted = getSortedEntries();
        int actualIndex = toAbsoluteIndex(slotIndex);
        if (actualIndex < 0 || actualIndex >= sorted.size()) {
            return null;
        }
        WarehouseEntry entry = sorted.get(actualIndex);
        Identifier itemId = getItemId(entry.getItemStack());
        if (itemId == null) {
            return null;
        }
        setPinnedItem(itemId, !isPinnedItem(itemId));
        return itemId;
    }

    public boolean isAscending() {
        return isAscending;
    }

    public void setAscending(boolean ascending) {
        this.isAscending = ascending;
        this.sortedCache = null; // 仅使最后一级缓存失效
    }

    public boolean isQuickInteraction() {
        return quickInteraction;
    }

    public void setQuickInteraction(boolean quick) {
        this.quickInteraction = quick;
    }

    public boolean isSmartCollapse() {
        return smartCollapse;
    }

    public void setSmartCollapse(boolean smart) {
        this.smartCollapse = smart;
        this.collapsedCache = null;
        this.sortedCache = null;
    }

    public boolean isCraftRefill() {
        return craftRefill;
    }

    public void setCraftRefill(boolean refill) {
        this.craftRefill = refill;
    }

    public boolean isEnabled() {
        if (!enabled)
            return false;
        WarehouseType effectiveType = getEffectiveType();
        return effectiveType != WarehouseType.NONE;
    }

    public WarehouseType getType() {
        return type;
    }

    public void setType(WarehouseType type) {
        this.type = type;
        invalidateSharedGroupCaches();
        markDirty();
    }

    public WarehouseType getEffectiveType() {
        String configType = com.portablestorage.config.ModConfig.unconditionalWarehouse;
        if ("FULL".equals(configType))
            return WarehouseType.FULL;
        if ("BASE".equals(configType))
            return WarehouseType.BASE;
        return this.type;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
        invalidateSharedGroupCaches();
        markDirty();
    }

    public int getMaxStorageTypes() {
        if (getEffectiveType() == WarehouseType.BASE)
            return com.portablestorage.config.ModConfig.baseMaxStorageTypes;
        return com.portablestorage.config.ModConfig.maxStorageTypes;
    }

    public long getMaxItemStackSize() {
        if (getEffectiveType() == WarehouseType.BASE)
            return com.portablestorage.config.ModConfig.baseMaxItemStackSize;
        return com.portablestorage.config.ModConfig.maxItemStackSize;
    }

    /**
     * 检查是否安装了工作台升级
     */
    public boolean hasWorkbenchUpgrade() {
        return !getUpgrade(com.portablestorage.upgrade.WorkbenchUpgrade.ID).isEmpty();
    }

    public String getSearchText() {
        return searchText;
    }

    public void setSearchText(String text) {
        String lower = text.strip().toLowerCase(java.util.Locale.ROOT);
        if (!lower.equals(this.searchText)) {
            this.searchText = lower;
            this.scrollOffset = 0;
            this.filteredCache = null;
            this.collapsedCache = null;
            this.sortedCache = null;
        }
    }

    public long getRealCount(int slotIndex) {
        List<WarehouseEntry> entries = getSortedEntries();
        int actualIndex = toAbsoluteIndex(slotIndex);
        if (actualIndex < 0 || actualIndex >= entries.size())
            return 0;

        WarehouseEntry entry = entries.get(actualIndex);
        if (!windowMode && isFrozen()) {
            // 冻结模式：查询该物品在当前仓库组中的实时聚合数量
            return getLiveCount(entry.getItemStack());
        }
        return entry.getCount();
    }

    /**
     * 渲染用的聚合快照：一次性返回可见槽位范围内的条目数量与空槽判断所需信息，
     * 避免每帧对每个槽位分别调用 {@link #getRealCount(int)} / {@link #getItem(int)}。
     *
     * <p>返回数组与“可见槽位”一一对应，{@code counts[i] == -1} 表示该槽位没有物品。
     */
    public long[] visibleSlotCounts() {
        List<WarehouseEntry> entries = getSortedEntries();
        int visibleSlots = visibleRows * WarehouseConstants.SLOTS_PER_ROW;
        long[] counts = new long[visibleSlots];
        // 窗口模式下 entries 本身就是当前可见段，不再加滚动偏移。
        int base = toAbsoluteIndex(0);
        // In window mode the server already supplies live amounts, including zero
        // for frozen entries. Looking in local storage would incorrectly report zero.
        boolean isFrozen = !windowMode && isFrozen();
        for (int i = 0; i < visibleSlots; i++) {
            int actual = base + i;
            if (actual < 0 || actual >= entries.size()) {
                counts[i] = Long.MIN_VALUE; // 空槽位标记
                continue;
            }
            WarehouseEntry entry = entries.get(actual);
            counts[i] = isFrozen ? getLiveCount(entry.getItemStack()) : entry.getCount();
        }
        return counts;
    }

    /**
     * 获取指定物品在整个共享组中的实时聚合数量。
     *
     * <p>这是渲染路径（静态模式/潮涌计数）的热点，因此用 key 直接查表，而不是遍历列表逐个比对组件：
     * 后者在“仓库里有几千种物品”时是每帧几十万次组件比较。
     */
    public long getLiveCount(ItemStack template) {
        if (getEffectiveType() == WarehouseType.NONE) {
            return 0;
        }
        List<PlayerWarehouse> group = getSharedGroupWarehouses();

        // 特殊处理：虚拟流体
        if (WarehouseManager.isVirtualFluid(template.getItem())) {
            FluidVariant fluid = WarehouseManager.getFluidForVirtualItem(template.getItem());
            if (fluid != null) {
                long totalFluid = 0;
                for (PlayerWarehouse pw : group) {
                    totalFluid = saturatedSum(totalFluid, pw.getFluidAmount(fluid));
                }
                return totalFluid / FluidConstants.BUCKET;
            }
        }

        // 特殊处理：瓶装经验
        if (template.is(com.portablestorage.item.ModItems.BOTTLED_EXPERIENCE)) {
            long totalXp = 0;
            for (PlayerWarehouse pw : group) {
                totalXp = saturatedSum(totalXp, pw.getExperience());
            }
            return totalXp;
        }

        // 普通物品：按 key 直接查表（O(1)/成员），不再线性扫描。
        long total = 0;
        for (PlayerWarehouse pw : group) {
            long amount = pw.getStoredItemAmount(template);
            if (amount > Long.MAX_VALUE - total) return Long.MAX_VALUE;
            total += amount;
        }
        return total;
    }

    // ========== 排序与缓存逻辑 ==========

    /**
     * 取“客户端当前可见窗口”内的条目。
     *
     * <p>这是按需同步的核心：客户端不再需要整座仓库，只需要它能看见的那几行。
     * 滚动与搜索本来就已经同步到服务端（{@code scrollOffset} / {@code searchText}），
     * 因此服务端算出的窗口与客户端要画的内容天然一致，不需要额外协商。
     *
     * <p>窗口之外的数据客户端一概不知情；调用物品时由服务端按<b>稳定 key</b>重新解析
     * （见 {@link #resolveVisibleKey}），而不是复用客户端手里的下标。
     *
     * @param from 起始条目下标（含）
     * @param count 条目数
     */
    public List<WarehouseEntry> visibleWindow(int from, int count) {
        List<WarehouseEntry> sorted = getSortedEntries();
        if (from < 0 || count <= 0 || from >= sorted.size()) {
            return List.of();
        }
        int end = Math.min(sorted.size(), from + count);
        return sorted.subList(from, end);
    }

    /** 客户端可见区域的首个条目下标（= 滚动偏移 × 每行槽位数）。 */
    public int visibleWindowStart() {
        return scrollOffset * WarehouseConstants.SLOTS_PER_ROW;
    }

    /** 当前可见窗口的条目数（行数 × 每行槽位数）。 */
    public int visibleWindowSize() {
        return visibleRows * WarehouseConstants.SLOTS_PER_ROW;
    }

    /**
     * 把“客户端窗口内的第 n 个槽位”解析为稳定的物品 key。
     *
     * <p>为什么不能直接复用下标：窗口之外的变化（其它玩家共享仓库、漏斗、自动化设备）
     * 会改变排序结果，同一个下标在下一秒可能指向别的物品。点击方与解析方必须
     * 基于“当时窗口里的第 n 项”来对齐。
     *
     * @return 对应条目；该槽位为空时返回 {@code null}
     */
    public WarehouseEntry resolveVisibleEntry(int windowSlot) {
        if (windowSlot < 0 || windowSlot >= visibleWindowSize()) {
            return null;
        }
        int index = toAbsoluteIndex(windowSlot);
        List<WarehouseEntry> sorted = getSortedEntries();
        return index < sorted.size() ? sorted.get(index) : null;
    }

    /**
     * 按客户端观测到的物品 key 定位当前条目。
     *
     * <p>为什么不在整座仓库里搜：客户端只会点它看得见的东西，而看见的东西一定来自
     * 可见窗口。只在窗口内查找即可，同时也能确认“该物品当前确实还在窗口里”
     * —— 如果它已被其它来源取空或被挤出窗口，就不该再执行这次点击。
     *
     * @return 对应的窗口条目；不在当前窗口内时返回 {@code null}
     */
    public WarehouseEntry findVisibleEntry(WarehouseStackKey key) {
        int slot = visibleSlotOf(key);
        return slot < 0 ? null : resolveVisibleEntry(slot);
    }

    /**
     * 该 key 在当前<b>可见窗口内</b>的槽位序号（0 起，相对位置）；不在窗口内时返回 -1。
     *
     * <p>返回的是相对位置而不是绝对下标，因为它要交给
     * {@code WarehouseManager.removeItem(warehouse, slot, ...)} 这类按“窗口内槽位”
     * 寻址的接口使用（那些接口内部会自己加上滚动偏移）。
     *
     * <p>这个位置由服务端在<b>处理请求的当下</b>重新计算，因此不存在客户端缓存导致的错位。
     */
    public int visibleSlotOf(WarehouseStackKey key) {
        if (key == null) {
            return -1;
        }
        int start = toAbsoluteIndex(0);
        List<WarehouseEntry> sorted = getSortedEntries();
        int end = Math.min(sorted.size(), start + visibleWindowSize());
        for (int i = start; i < end; i++) {
            if (sorted.get(i).matchesKey(key)) {
                return i - start;
            }
        }
        return -1;
    }

    public List<WarehouseEntry> getSortedEntries() {
        // 按需同步的客户端镜像：本地只有窗口，没有可重排的全量数据。
        // 直接返回服务端算好的结果，任何本地缓存/排序逻辑都不该介入。
        if (windowMode) {
            return remoteWindow;
        }
        if (frozenCache != null) {
            return frozenCache;
        }
        long revision = unifiedStorage.getLastModified();
        // 第一级：基础缓存（原始物品 + 流体 + 经验）。聚合逻辑与同步共用 WarehouseViewBuilder，
        // 保证服务端排序与客户端镜像使用完全相同的输入。
        if (baseCache == null || baseCacheRevision != revision) {
            WarehouseViewBuilder.View view = WarehouseViewBuilder.build(this);
            baseCache = WarehouseViewBuilder.toRenderedEntries(view, this);
            currentView = view;

            // 基础层变动，下游全部失效
            filteredCache = null;
            collapsedCache = null;
            sortedCache = null;
            baseCacheRevision = revision;
            filteredCacheRevision = -1;
            collapsedCacheRevision = -1;
            sortedCacheRevision = -1;
        }

        // 第二级：搜索过滤缓存
        if (filteredCache == null || filteredCacheRevision != revision) {
            if (searchText.isEmpty()) {
                filteredCache = baseCache;
            } else {
                String query = searchText.toLowerCase().trim();
                boolean startExact = query.startsWith("!");
                boolean endExact = query.endsWith("!");

                String tempQuery = query;
                if (startExact)
                    tempQuery = tempQuery.substring(1);
                if (endExact && tempQuery.length() > 0)
                    tempQuery = tempQuery.substring(0, tempQuery.length() - 1);

                final String finalQuery = tempQuery;
                filteredCache = baseCache.stream()
                        .filter(entry -> matchesQuery(entry, finalQuery, startExact, endExact))
                        .toList();
            }
            collapsedCache = null;
            sortedCache = null;
            filteredCacheRevision = revision;
            collapsedCacheRevision = -1;
            sortedCacheRevision = -1;
        }

        // 第三级：智能折叠缓存
        if (collapsedCache == null || collapsedCacheRevision != revision) {
            if (smartCollapse && searchText.isEmpty()) {
                collapsedCache = applySmartCollapse(filteredCache);
            } else {
                collapsedCache = filteredCache;
            }
            sortedCache = null;
            collapsedCacheRevision = revision;
            sortedCacheRevision = -1;
        }

        // 第四级：最终排序缓存
        if (sortedCache == null || sortedCacheRevision != revision) {
            sortedCache = new ArrayList<>(collapsedCache);
            applySorting(sortedCache);
            sortedCacheRevision = revision;
        }

        return sortedCache;
    }

    private boolean matchesQuery(WarehouseEntry entry, String finalQuery, boolean startExact, boolean endExact) {
        // 名称与 ID 都走“不物化 ItemStack”的访问器：搜索百万条目时，若每个条目都复制
        // ItemStack 再取名字，单次搜索就会产生百万份临时对象。
        String name = entry.getDisplayName().getString().toLowerCase();
        if (checkMatch(name, finalQuery, startExact, endExact))
            return true;

        Identifier itemId = entry.getItemId();
        if (itemId != null && checkMatch(itemId.toString().toLowerCase(), finalQuery, startExact, endExact))
            return true;

        // Lore 只有真正需要时（名称/ID 都不匹配）才读取，且只有这里需要完整 ItemStack。
        ItemStack stack = entry.getItemStack();
        net.minecraft.world.item.component.ItemLore lore = stack.get(net.minecraft.core.component.DataComponents.LORE);
        if (lore != null) {
            for (net.minecraft.network.chat.Component line : lore.lines()) {
                String lineText = line.getString().toLowerCase();
                if (checkMatch(lineText, finalQuery, startExact, endExact))
                    return true;
            }
        }
        return false;
    }

    private boolean checkMatch(String target, String query, boolean startExact, boolean endExact) {
        if (query.isEmpty())
            return true;
        if (startExact && endExact)
            return target.equals(query);
        if (startExact)
            return target.startsWith(query);
        if (endExact)
            return target.endsWith(query);
        return com.portablestorage.util.PinyinUtils.matches(target, query);
    }

    private List<WarehouseEntry> applySmartCollapse(List<WarehouseEntry> filtered) {
        Map<net.minecraft.world.item.Item, List<WarehouseEntry>> groups = new LinkedHashMap<>();
        for (WarehouseEntry entry : filtered) {
            groups.computeIfAbsent(entry.getItem(), k -> new ArrayList<>()).add(entry);
        }

        List<WarehouseEntry> collapsed = new ArrayList<>();
        for (Map.Entry<net.minecraft.world.item.Item, List<WarehouseEntry>> group : groups.entrySet()) {
            List<WarehouseEntry> entries = group.getValue();
            if (entries.size() > 1) {
                long totalCount = 0;
                long lastUpdated = 0;
                boolean pinned = false;
                for (WarehouseEntry e : entries) {
                    totalCount += e.getCount();
                    lastUpdated = Math.max(lastUpdated, e.getLastUpdated());
                    if (e.isPinned())
                        pinned = true;
                }

                ItemStack displayStack = new ItemStack(group.getKey());
                displayStack.set(net.minecraft.core.component.DataComponents.ENCHANTMENT_GLINT_OVERRIDE, true);
                net.minecraft.nbt.CompoundTag collapseTag = new net.minecraft.nbt.CompoundTag();
                collapseTag.putBoolean(com.portablestorage.util.WarehouseConstants.SMART_COLLAPSE_TAG, true);
                displayStack.set(net.minecraft.core.component.DataComponents.CUSTOM_DATA,
                        net.minecraft.world.item.component.CustomData.of(collapseTag));

                WarehouseEntry collapsedEntry = new WarehouseEntry(displayStack, totalCount);
                collapsedEntry.setPinned(pinned);
                // 设置正确的更新时间
                if (lastUpdated > 0) {
                    collapsedEntry.setLastUpdated(lastUpdated);
                }
                collapsed.add(collapsedEntry);
            } else {
                collapsed.add(entries.get(0));
            }
        }
        return collapsed;
    }

    /**
     * 排序比较器的唯一实现。
     *
     * <p>关键约束：<b>客户端与服务端必须对同一个仓库排出完全相同的顺序</b>，
     * 因为槽位号→物品的映射依赖顺序，一旦不同步点击就会拿错物品。
     * 因此这里除“置顶 + 排序模式”外，还固定附加两级 tiebreaker：
     * <ol>
     *   <li>物品 ID（名称/数量完全相同时的确定性次级键）；</li>
     *   <li>{@link WarehouseEntry#getSortOrdinal()}：由服务端分配的逻辑槽位号，
     *       两端通过同步包获得同一个值。没有它，同 ID 不同组件的物品排序是不稳定的。</li>
     * </ol>
     */
    private void applySorting(List<WarehouseEntry> list) {
        Comparator<WarehouseEntry> comparator = switch (sortMode) {
            case 0 -> Comparator.comparingLong(WarehouseEntry::getCount);
            // 按名称排序只读显示名（延迟条目直接读 key 里的模板，不复制 ItemStack）。
            case 1 -> Comparator.comparing(WarehouseEntry::getSortName, String.CASE_INSENSITIVE_ORDER);
            // 按物品 ID 排序：同样要兜住 null（未注册物品），否则排序会抛 NPE。
            // 用 getItemId() 而不是 getItemStack()：排序不需要完整组件，百万条目时能省下一整份 ItemStack 复制。
            case 2 -> Comparator.comparing(WarehouseEntry::getItemId,
                    Comparator.nullsFirst(Comparator.naturalOrder()));
            case 3 -> Comparator.comparingLong(WarehouseEntry::getLastUpdated);
            default -> (a, b) -> 0;
        };

        if (!isAscending)
            comparator = comparator.reversed();

        // 置顶逻辑：置顶项排在最前面
        Comparator<WarehouseEntry> finalComparator = Comparator
                .<WarehouseEntry, Boolean>comparing(WarehouseEntry::isPinned).reversed()
                .thenComparing(comparator)
                // 物品 ID 可能为 null（动态注册/未注册物品），Comparator.comparing 会 NPE；
                // 这里用 nullsFirst 显式兜住，避免排序直接把渲染打崩。
                .thenComparing(WarehouseEntry::getItemId,
                        Comparator.nullsFirst(Comparator.naturalOrder()))
                .thenComparingInt(WarehouseEntry::getSortOrdinal);

        list.sort(finalComparator);
    }

    private net.minecraft.world.item.Item getVirtualItemForFluid(FluidVariant fluid) {
        if (fluid.isOf(Fluids.LAVA))
            return com.portablestorage.item.ModItems.VIRTUAL_LAVA;
        if (fluid.isOf(Fluids.WATER))
            return com.portablestorage.item.ModItems.VIRTUAL_WATER;
        return null;
    }

    // ========== 持久化逻辑 ==========

    private void readV2Storage(CompoundTag tag, DynamicOps<Tag> ops) {
        Map<WarehouseStackKey, Long> migrated = new LinkedHashMap<>();
        // lastTouched 持久化后，“按更新时间排序”才能在重启服务器后依然有意义。
        Map<WarehouseStackKey, Long> touched = new LinkedHashMap<>();

        // 新格式（二选一）：unified_storage 可能是二进制块（写盘默认），也可能是旧的 ListTag（老存档/测试）。
        tag.getByteArray("unified_storage").ifPresentOrElse(
                bytes -> readUnifiedStorageBinary(bytes, ops, migrated, touched),
                () -> readUnifiedStorageList(tag, ops, migrated, touched));

        unifiedStorage.replaceAll(migrated, touched);
    }

    /** 读取 {@link ListTag} 形式（旧存档与部分测试仍在使用）。 */
    private void readUnifiedStorageList(CompoundTag tag, DynamicOps<Tag> ops,
            Map<WarehouseStackKey, Long> migrated, Map<WarehouseStackKey, Long> touched) {
        ListTag unifiedList = tag.getList("unified_storage").orElseGet(ListTag::new);
        for (int i = 0; i < unifiedList.size(); i++) {
            java.util.Optional<CompoundTag> entryOpt = unifiedList.getCompound(i);
            if (entryOpt.isEmpty()) {
                continue;
            }
            readUnifiedEntry(entryOpt.get(), ops, migrated, touched);
        }
    }

    /**
     * 读取二进制块形式（见 {@code writeUnifiedStorageBinary}）。
     *
     * <p>逐条解析，内存只保留当前条目，避免老格式把整棵列表树读进内存。
     * 与 ListTag 的线格式一致：元素类型 + 个数 + 连续的无名 CompoundTag。
     */
    private void readUnifiedStorageBinary(byte[] bytes, DynamicOps<Tag> ops,
            Map<WarehouseStackKey, Long> migrated, Map<WarehouseStackKey, Long> touched) {
        try {
            com.portablestorage.storage.core.BinaryTagList.forEach(bytes,
                    entryTag -> readUnifiedEntry(entryTag, ops, migrated, touched));
        } catch (java.io.IOException e) {
            com.portablestorage.PortableStorage.LOGGER.error(
                    "Failed to read binary warehouse storage, stopped at corrupted entry", e);
        }
    }

    /** 解析单条统一存储记录（两种存储形式共用）。 */
    private void readUnifiedEntry(CompoundTag entryTag, DynamicOps<Tag> ops,
            Map<WarehouseStackKey, Long> migrated, Map<WarehouseStackKey, Long> touched) {
        long amount = entryTag.getLong("amount").orElse(0L);
        if (amount <= 0) {
            return;
        }
        try {
            WarehouseStackKey key = WarehouseStackKey.fromNbt(entryTag, ops);
            migrated.put(key, migrated.getOrDefault(key, 0L) + amount);
            entryTag.getLong("lastTouched").ifPresent(value -> touched.put(key, value));
            if (entryTag.getBoolean("pinned").orElse(false) && key instanceof ItemWarehouseKey itemKey) {
                Identifier itemId = itemKey.item() == null ? null : BuiltInRegistries.ITEM.getKey(itemKey.item());
                if (itemId != null) {
                    pinnedItemIds.add(itemId);
                }
            }
        } catch (Exception e) {
            com.portablestorage.PortableStorage.LOGGER.warn("Failed to read v2 warehouse key, skip one entry", e);
        }
    }

    private void readV1AndMigrateToV2(CompoundTag tag, HolderLookup.Provider registries) {
        Map<WarehouseStackKey, Long> migrated = new LinkedHashMap<>();

        ListTag itemList = tag.getList("storage").orElseGet(ListTag::new);
        for (int i = 0; i < itemList.size(); i++) {
            java.util.Optional<CompoundTag> entryTagOpt = itemList.getCompound(i);
            if (entryTagOpt.isEmpty()) {
                continue;
            }
            try {
                WarehouseEntry entry = WarehouseEntry.fromNbt(entryTagOpt.get(), registries);
                if (entry.isPinned()) {
                    Identifier itemId = getItemId(entry.getItemStack());
                    if (itemId != null) {
                        pinnedItemIds.add(itemId);
                    }
                }
                if (entry.getCount() > 0 && !entry.getItemStack().isEmpty()) {
                    ItemWarehouseKey key = new ItemWarehouseKey(entry.getItemStack());
                    migrated.put(key, migrated.getOrDefault(key, 0L) + entry.getCount());
                }
            } catch (Exception e) {
                com.portablestorage.PortableStorage.LOGGER.warn("Failed to migrate v1 item entry, skip one entry", e);
            }
        }

        ListTag fluidList = tag.getList("fluids").orElseGet(ListTag::new);
        for (int i = 0; i < fluidList.size(); i++) {
            java.util.Optional<CompoundTag> fluidTagOpt = fluidList.getCompound(i);
            if (fluidTagOpt.isEmpty()) {
                continue;
            }
            CompoundTag fluidTag = fluidTagOpt.get();
            try {
                Identifier id = Identifier.tryParse(fluidTag.getString("fluid").orElse(""));
                if (id == null) {
                    continue;
                }
                java.util.Optional<net.minecraft.core.Holder.Reference<Fluid>> fluidHolderOpt = BuiltInRegistries.FLUID.get(id);
                if (fluidHolderOpt.isEmpty()) {
                    continue;
                }
                net.minecraft.core.component.DataComponentPatch patch = net.minecraft.core.component.DataComponentPatch.EMPTY;
                if (fluidTag.contains("components")) {
                    patch = net.minecraft.core.component.DataComponentPatch.CODEC
                            .parse(net.minecraft.nbt.NbtOps.INSTANCE, fluidTag.get("components"))
                            .result()
                            .orElse(net.minecraft.core.component.DataComponentPatch.EMPTY);
                }
                long amount = fluidTag.getLong("amount").orElse(0L);
                if (amount <= 0) {
                    continue;
                }
                FluidWarehouseKey key = new FluidWarehouseKey(FluidVariant.of(fluidHolderOpt.get().value(), patch));
                migrated.put(key, migrated.getOrDefault(key, 0L) + amount);
            } catch (Exception e) {
                com.portablestorage.PortableStorage.LOGGER.warn("Failed to migrate v1 fluid entry, skip one entry", e);
            }
        }

        unifiedStorage.replaceAll(migrated);
    }

    public void readNbt(CompoundTag tag, HolderLookup.Provider registries) {
        loadFromNbt(tag, registries);
        this.markDirty();
    }

    public void loadFromNbt(CompoundTag tag, HolderLookup.Provider registries) {
        loadFromNbt(tag, registries.createSerializationContext(net.minecraft.nbt.NbtOps.INSTANCE), registries);
    }

    public void loadFromNbt(CompoundTag tag, DynamicOps<Tag> ops) {
        loadFromNbt(tag, ops, null);
    }

    private void loadFromNbt(CompoundTag tag, DynamicOps<Tag> ops, HolderLookup.Provider registries) {
        boolean previousSuppression = suppressDirtyNotifications;
        suppressDirtyNotifications = true;
        try {
            loadFromNbtInternal(tag, ops, registries);
        } finally {
            suppressDirtyNotifications = previousSuppression;
        }
        invalidateAllCaches();
        unifiedStorage.clearDirty();
    }

    private void loadFromNbtInternal(CompoundTag tag, DynamicOps<Tag> ops, HolderLookup.Provider registries) {
        unifiedStorage.clear();
        pinnedItemIds.clear();
        int schemaVersion = tag.getInt("warehouse_schema_version").orElse(1);
        this.loadedSchemaVersion = schemaVersion;
        if (schemaVersion >= WAREHOUSE_SCHEMA_V2 && tag.contains("unified_storage")) {
            this.loadedFromUnifiedStorage = true;
            readV2Storage(tag, ops);
        } else if (registries != null) {
            this.loadedFromUnifiedStorage = false;
            readV1AndMigrateToV2(tag, registries);
        } else {
            this.loadedFromUnifiedStorage = false;
            unifiedStorage.replaceAll(Map.of());
        }
        if (tag.contains("pinnedItems")) {
            tag.getList("pinnedItems").ifPresent(pinnedList -> {
                for (int i = 0; i < pinnedList.size(); i++) {
                    Identifier itemId = Identifier.tryParse(pinnedList.getString(i).orElse(""));
                    if (itemId != null) {
                        pinnedItemIds.add(itemId);
                    }
                }
            });
        }
        // 不在这里重建旧版条目视图：loadFromNbt 结束时会 invalidateAllCaches() 把它作废，
        // 百万条目时这次预构建纯属浪费（构建 100 万个对象后立刻丢弃）。视图按需惰性重建。
        invalidateLegacyView();

        this.visibleRows = tag.contains("visibleRows") ? tag.getInt("visibleRows").orElse(6) : 6;
        this.isFolded = tag.contains("isFolded") ? tag.getBoolean("isFolded").orElse(true) : true;
        this.sortMode = tag.getInt("sortMode").orElse(0);
        this.isAscending = tag.getBoolean("isAscending").orElse(false);
        this.quickInteraction = tag.contains("quickInteraction")
                ? tag.getBoolean("quickInteraction").orElse(true)
                : true;
        this.smartCollapse = tag.getBoolean("smartCollapse").orElse(false);
        boolean craftRefillFlag = tag.getBoolean("craftRefill").orElse(true);
        this.craftRefill = !tag.contains("craftRefill") || craftRefillFlag;
        boolean enabledFlag = tag.getBoolean("enabled").orElse(true);
        this.enabled = !tag.contains("enabled") || enabledFlag;
        int activationType = tag.getInt("activationType").orElse(WarehouseType.NONE.ordinal());
        this.type = WarehouseType.values()[activationType];
        this.experience = tag.getLong("experience").orElse(0L);
        tag.getString("ownerName").ifPresent(name -> this.ownerName = name);

        // 升级系统
        upgradeStorage.clear();
        barrelOwnerCacheValid = false;
        if (tag.contains("upgrades")) {
            java.util.Optional<ListTag> upgradeListOpt = tag.getList("upgrades");
            if (upgradeListOpt.isPresent()) {
                ListTag upgradeList = upgradeListOpt.get();
                for (int i = 0; i < upgradeList.size(); i++) {
                    java.util.Optional<CompoundTag> uTagOpt = upgradeList.getCompound(i);
                    if (uTagOpt.isEmpty())
                        continue;
                    CompoundTag uTag = uTagOpt.get();

                    String idStr = uTag.getString("id").orElse("");
                    Identifier id = Identifier.tryParse(idStr);
                    if (id == null)
                        continue;

                    java.util.Optional<CompoundTag> itemTagOpt = uTag.getCompound("item");
                    if (itemTagOpt.isEmpty())
                        continue;
                    ItemStack stack = WarehouseEntry.itemFromNbt(itemTagOpt.get(), ops);
                    if (!stack.isEmpty()) {
                        upgradeStorage.put(id, stack);
                    }
                }
            }
        }
        this.upgradeScrollOffset = tag.getInt("upgradeScrollOffset").orElse(0);

        this.hopperFilters.clear();
        this.hopperFilterBlacklist = tag.getBoolean("hopperFilterBlacklist").orElse(true);
        if (tag.contains("hopperFilters")) {
            java.util.Optional<ListTag> filterListOpt = tag.getList("hopperFilters");
            if (filterListOpt.isPresent()) {
                ListTag filterList = filterListOpt.get();
                for (int i = 0; i < filterList.size(); i++) {
                    this.hopperFilters.add(filterList.getString(i).orElse(""));
                }
            }
        } else {
            // 默认黑名单
            this.hopperFilterBlacklist = true;
        }

        this.foodFilters.clear();
        this.foodFilterBlacklist = tag.getBoolean("foodFilterBlacklist").orElse(true);
        if (tag.contains("foodFilters")) {
            java.util.Optional<ListTag> filterListOpt = tag.getList("foodFilters");
            if (filterListOpt.isPresent()) {
                ListTag filterList = filterListOpt.get();
                for (int i = 0; i < filterList.size(); i++) {
                    this.foodFilters.add(filterList.getString(i).orElse(""));
                }
            }
        } else {
            // 默认黑名单
            this.foodFilterBlacklist = true;
        }

        this.forbiddenPlayers.clear();
        if (tag.contains("forbiddenPlayers")) {
            java.util.Optional<ListTag> forbiddenListOpt = tag.getList("forbiddenPlayers");
            if (forbiddenListOpt.isPresent()) {
                ListTag forbiddenList = forbiddenListOpt.get();
                for (int i = 0; i < forbiddenList.size(); i++) {
                    java.util.Optional<String> uuidStrOpt = forbiddenList.getString(i);
                    if (uuidStrOpt.isEmpty())
                        continue;
                    try {
                        java.util.UUID uuid = java.util.UUID.fromString(uuidStrOpt.get());
                        this.forbiddenPlayers.add(uuid);
                    } catch (IllegalArgumentException ignored) {
                        // 无效 UUID，忽略该条目
                    }
                }
            }
        }

        // 裂隙升级数据：使用显式字段而不是 NbtUtils.readBlockPos/UUID
        if (tag.contains("riftReturnDim")) {
            String dimStr = tag.getString("riftReturnDim").orElse("");
            this.riftReturnDim = dimStr.isEmpty() ? null : Identifier.tryParse(dimStr);

            if (tag.contains("riftReturnPosX") && tag.contains("riftReturnPosY") && tag.contains("riftReturnPosZ")) {
                int x = tag.getInt("riftReturnPosX").orElse(0);
                int y = tag.getInt("riftReturnPosY").orElse(0);
                int z = tag.getInt("riftReturnPosZ").orElse(0);
                this.riftReturnPos = new net.minecraft.core.BlockPos(x, y, z);
            } else {
                this.riftReturnPos = null;
            }
            this.riftReturnYaw = tag.getFloat("riftReturnYaw").orElse(0.0F);
            this.riftReturnPitch = tag.getFloat("riftReturnPitch").orElse(0.0F);
        } else {
            this.riftReturnDim = null;
            this.riftReturnPos = null;
        }
        this.riftPlotX = tag.getInt("riftPlotX").orElse(Integer.MIN_VALUE);
        this.riftPlotZ = tag.getInt("riftPlotZ").orElse(Integer.MIN_VALUE);
        this.riftInitialized = tag.getBoolean("riftInitialized").orElse(false);

        if (tag.contains("riftLastPosX") && tag.contains("riftLastPosY") && tag.contains("riftLastPosZ")) {
            int lx = tag.getInt("riftLastPosX").orElse(0);
            int ly = tag.getInt("riftLastPosY").orElse(0);
            int lz = tag.getInt("riftLastPosZ").orElse(0);
            this.riftLastPos = new net.minecraft.core.BlockPos(lx, ly, lz);
        } else {
            this.riftLastPos = null;
        }
        this.riftLastYaw = tag.getFloat("riftLastYaw").orElse(0.0F);
        this.riftLastPitch = tag.getFloat("riftLastPitch").orElse(0.0F);

        tag.getString("avatarUuid").ifPresent(uuidStr -> {
            try {
                this.avatarUuid = java.util.UUID.fromString(uuidStr);
            } catch (IllegalArgumentException e) {
                this.avatarUuid = null;
            }
        });
    }

    public void writeNbt(CompoundTag tag, HolderLookup.Provider registries) {
        writeNbt(tag, registries.createSerializationContext(net.minecraft.nbt.NbtOps.INSTANCE));
    }

    /**
     * 把统一存储写成“预序列化字节块”，而不是先造出百万个 CompoundTag 的 NBT 树。
     *
     * <h2>为什么不能直接构建 ListTag</h2>
     * 百万条物品的完整 NBT 树要占用接近 1 GB 堆内存；如果再经过
     * {@code CompoundTag.CODEC} 的深拷贝（见 {@code PortablestorageSavedData} 的说明），
     * 保存瞬间必然 OutOfMemoryError。26.3 的 {@link Tag} 是 sealed 接口，无法自定义
     * “流式列表”实现，因此这里改用 {@link ByteArrayTag}：
     * 在服务端线程把每条记录<b>逐条编码进一个连续字节数组</b>，编码完一条就丢弃一条的
     * CompoundTag。峰值内存 = 最终字节数组（百万条目约 50~200 MB）而不是整棵树。
     *
     * <h2>格式</h2>
     * 与 {@link ListTag} 的线格式完全相同：元素类型(1 字节，TAG_COMPOUND) + 元素个数(4 字节)
     * + 每个 CompoundTag 的无名负载。读取端按条目逐个解析，不构建整棵列表树。
     * 之所以不直接存 ListTag，是因为 ListTag 在内存中必须持有全部子标签。
     *
     * <h2>为什么收藏判断不用 toStack()</h2>
     * 收藏是按物品 ID 记录的，直接读 {@link ItemWarehouseKey#item()} 即可；
     * 百万次 {@code toStack()} 会产生百万个临时 ItemStack，白白制造 GC 压力。
     */
    private void writeUnifiedStorageBinary(CompoundTag tag, DynamicOps<Tag> ops) {
        // 先快照“条目引用 + 数量”等紧凑数据：编码发生在服务端线程（collectDirtyTagsToSave 内），
        // 但真正写盘在 IO 线程；这里生成的是自包含的 byte[]，不引用任何可能被主线程修改的状态。
        // key 本身不可变，可以安全复制引用；每条约 25 字节，百万条约 25 MB。
        int size = unifiedStorage.size();
        WarehouseStackKey[] keys = new WarehouseStackKey[size];
        long[] amounts = new long[size];
        long[] touched = new long[size];
        boolean[] pinned = new boolean[size];
        int index = 0;
        for (Map.Entry<WarehouseStackKey, Long> entry : unifiedStorage.entryView()) {
            if (index >= size) {
                break;
            }
            keys[index] = entry.getKey();
            amounts[index] = entry.getValue();
            touched[index] = unifiedStorage.getLastTouched(entry.getKey());
            pinned[index] = entry.getKey() instanceof ItemWarehouseKey itemKey
                    && pinnedItemIds.contains(BuiltInRegistries.ITEM.getKey(itemKey.item()));
            index++;
        }
        final int count = index;

        tag.put("unified_storage", new net.minecraft.nbt.ByteArrayTag(
                com.portablestorage.storage.core.BinaryTagList.encode(count, i -> {
                    CompoundTag entryTag = keys[i].toNbt(ops);
                    entryTag.putLong("amount", amounts[i]);
                    // 持久化“最后触碰时间”：否则重登后所有物品的排序都变成同时刻，更新时间排序失去意义。
                    if (touched[i] > 0) {
                        entryTag.putLong("lastTouched", touched[i]);
                    }
                    if (pinned[i]) {
                        entryTag.putBoolean("pinned", true);
                    }
                    return entryTag;
                })));
    }

    public void writeNbt(CompoundTag tag, DynamicOps<Tag> ops) {
        tag.putInt("warehouse_schema_version", WAREHOUSE_SCHEMA_V2);
        writeUnifiedStorageBinary(tag, ops);

        ListTag pinnedList = new ListTag();
        for (Identifier itemId : pinnedItemIds) {
            pinnedList.add(net.minecraft.nbt.StringTag.valueOf(itemId.toString()));
        }
        tag.put("pinnedItems", pinnedList);

        tag.putInt("visibleRows", visibleRows);
        tag.putBoolean("isFolded", isFolded);
        tag.putInt("sortMode", sortMode);
        tag.putBoolean("isAscending", isAscending);
        tag.putBoolean("quickInteraction", quickInteraction);
        tag.putBoolean("smartCollapse", smartCollapse);
        tag.putBoolean("craftRefill", craftRefill);
        tag.putBoolean("enabled", enabled);
        tag.putInt("activationType", type.ordinal());
        tag.putLong("experience", experience);
        tag.putString("ownerName", ownerName);

        // 升级系统
        ListTag upgradeList = new ListTag();
        for (Map.Entry<Identifier, ItemStack> entry : upgradeStorage.entrySet()) {
            CompoundTag uTag = new CompoundTag();
            uTag.putString("id", entry.getKey().toString());
            CompoundTag itemTag = WarehouseEntry.itemToNbt(entry.getValue(), ops);
            uTag.put("item", itemTag);
            upgradeList.add(uTag);
        }
        tag.put("upgrades", upgradeList);
        tag.putInt("upgradeScrollOffset", upgradeScrollOffset);

        ListTag filterList = new ListTag();
        for (String filter : hopperFilters) {
            filterList.add(net.minecraft.nbt.StringTag.valueOf(filter));
        }
        tag.put("hopperFilters", filterList);
        tag.putBoolean("hopperFilterBlacklist", hopperFilterBlacklist);

        ListTag foodFilterList = new ListTag();
        for (String filter : foodFilters) {
            foodFilterList.add(net.minecraft.nbt.StringTag.valueOf(filter));
        }
        tag.put("foodFilters", foodFilterList);
        tag.putBoolean("foodFilterBlacklist", foodFilterBlacklist);

        // forbiddenPlayers：持久化为 UUID 字符串列表
        ListTag forbiddenList = new ListTag();
        for (UUID uuid : forbiddenPlayers) {
            forbiddenList.add(net.minecraft.nbt.StringTag.valueOf(uuid.toString()));
        }
        tag.put("forbiddenPlayers", forbiddenList);

        // 裂隙升级数据
        if (riftReturnDim != null) {
            tag.putString("riftReturnDim", riftReturnDim.toString());
            if (riftReturnPos != null) {
                tag.putInt("riftReturnPosX", riftReturnPos.getX());
                tag.putInt("riftReturnPosY", riftReturnPos.getY());
                tag.putInt("riftReturnPosZ", riftReturnPos.getZ());
            }
            tag.putFloat("riftReturnYaw", riftReturnYaw);
            tag.putFloat("riftReturnPitch", riftReturnPitch);
        }
        tag.putInt("riftPlotX", riftPlotX);
        tag.putInt("riftPlotZ", riftPlotZ);
        tag.putBoolean("riftInitialized", riftInitialized);
        if (riftLastPos != null) {
            tag.putInt("riftLastPosX", riftLastPos.getX());
            tag.putInt("riftLastPosY", riftLastPos.getY());
            tag.putInt("riftLastPosZ", riftLastPos.getZ());
            tag.putFloat("riftLastYaw", riftLastYaw);
            tag.putFloat("riftLastPitch", riftLastPitch);
        }
        if (avatarUuid != null) {
            tag.putString("avatarUuid", avatarUuid.toString());
        }
    }

    }
