package com.portablestorage.component;

import com.mojang.serialization.DynamicOps;

import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.world.item.ItemStack;

/**
 * 仓库条目
 * v1 迁移兼容结构：仅用于旧存档读取和 UI 兼容视图，不应作为新写入主存模型。
 */
public class WarehouseEntry {
    /**
     * 物品堆叠（用于存储物品类型和 NBT）。
     *
     * <p>由仓库 key 构造的条目<b>延迟</b>生成：百万条目时每个都复制一份 ItemStack
     * 会占用数 GB 内存，而真正需要显示/序列化的通常只有一屏。第一次
     * {@link #getItemStack()} 时才物化并缓存。
     */
    private ItemStack itemStack;
    /** 延迟物化用的仓库 key；由 ItemStack 构造的条目为 {@code null}。 */
    private final com.portablestorage.storage.key.WarehouseStackKey lazyKey;
    /** 物品数量 */
    private long count;
    /** 最后更新时间（毫秒时间戳） */
    private long lastUpdated;
    /** 是否置顶 */
    private boolean pinned;
    /**
     * 稳定排序序号（由服务端仓库的逻辑槽位号提供）。
     * 客户端与服务端必须对同一物品得到相同的排序结果，否则槽位索引会错位；
     * 当数量/名称/ID/更新时间全部相同时，用该序号做最终 tiebreaker。
     */
    private int sortOrdinal;

    /**
     * 构造函数
     * @param stack 物品堆叠
     * @param count 物品数量
     */
    public WarehouseEntry(ItemStack stack, long count) {
        this.itemStack = stack.copyWithCount(1);
        this.lazyKey = null;
        this.count = count;
        this.lastUpdated = System.currentTimeMillis();
        this.pinned = false;
    }

    /**
     * 从仓库 key 构造（不预先复制 ItemStack）。
     *
     * <p>用于服务端排序视图：排序常用的「数量 / 更新时间 / 物品 ID」都不需要
     * 完整 ItemStack；只有真正要显示或发送的那一窗条目才物化。
     */
    public WarehouseEntry(com.portablestorage.storage.key.WarehouseStackKey key, long count) {
        this.itemStack = null;
        this.lazyKey = key;
        this.count = count;
        this.lastUpdated = System.currentTimeMillis();
        this.pinned = false;
    }

    /**
     * 获取物品堆叠
     * @return 物品堆叠
     */
    public ItemStack getItemStack() {
        if (itemStack == null) {
            itemStack = lazyKey instanceof com.portablestorage.storage.key.ItemWarehouseKey itemKey
                    ? itemKey.toStack()
                    : ItemStack.EMPTY;
        }
        return itemStack;
    }

    /**
     * 物品类型（不物化 ItemStack）。
     *
     * <p>排序的比较器只需要物品 ID；百万条目时如果每个都调用 {@link #getItemStack()}，
     * 会为整座仓库复制一份 ItemStack，排序本身就足以把内存打满。
     */
    public net.minecraft.world.item.Item getItem() {
        if (itemStack != null) {
            return itemStack.getItem();
        }
        return lazyKey instanceof com.portablestorage.storage.key.ItemWarehouseKey itemKey
                ? itemKey.item()
                : net.minecraft.world.item.Items.AIR;
    }

    /** 排序时反复读取的物品 ID 缓存：1 万条排序约 20 万次比较，每次都查注册表没有意义。 */
    private net.minecraft.resources.Identifier cachedItemId;
    private boolean itemIdResolved;

    /** 排序时反复读取的显示名缓存（仅“按名称排序”会填）。 */
    private String cachedDisplayName;

    /** 物品 ID（不物化 ItemStack）；非物品条目或未注册物品返回 {@code null}。 */
    public net.minecraft.resources.Identifier getItemId() {
        if (!itemIdResolved) {
            itemIdResolved = true;
            net.minecraft.world.item.Item item = getItem();
            cachedItemId = item == net.minecraft.world.item.Items.AIR ? null
                    : net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(item);
        }
        return cachedItemId;
    }

    /**
     * 排序用的显示名（缓存字符串）。
     *
     * <p>比较器对同一个条目会调用很多次，每次都 {@code Component.getString()}
     * 会反复拼接/翻译；这里缓存一次。
     */
    public String getSortName() {
        if (cachedDisplayName == null) {
            cachedDisplayName = getDisplayName().getString();
        }
        return cachedDisplayName;
    }

    /** 显示名称（延迟条目直接读 key 里的模板，不复制 ItemStack）。 */
    public net.minecraft.network.chat.Component getDisplayName() {
        if (itemStack == null && lazyKey instanceof com.portablestorage.storage.key.ItemWarehouseKey itemKey) {
            return itemKey.displayName();
        }
        return getItemStack().getHoverName();
    }
    
    /**
     * 获取物品数量
     * @return 物品数量
     */
    public long getCount() { return count; }
    
    /**
     * 获取最后更新时间
     * @return 最后更新时间（毫秒时间戳）
     */
    public long getLastUpdated() { return lastUpdated; }
    
    /**
     * 是否置顶
     * @return 是否置顶
     */
    public boolean isPinned() { return pinned; }
    
    /**
     * 设置置顶状态
     * @param pinned 是否置顶
     */
    public void setPinned(boolean pinned) { this.pinned = pinned; }
    
    /**
     * 设置最后更新时间
     * @param timestamp 时间戳（毫秒）
     */
    public void setLastUpdated(long timestamp) { this.lastUpdated = timestamp; }

    /** 获取稳定排序序号（用于排序 tiebreaker，保证客户端/服务端一致）。 */
    public int getSortOrdinal() { return sortOrdinal; }

    /** 设置稳定排序序号。 */
    public void setSortOrdinal(int sortOrdinal) { this.sortOrdinal = sortOrdinal; }

    /**
     * 增加物品数量
     * @param amount 增加的数量
     */
    public void add(long amount) {
        this.count += amount;
        this.lastUpdated = System.currentTimeMillis();
    }

    /**
     * 减少物品数量
     * @param amount 减少的数量
     */
    public void subtract(long amount) {
        this.count -= amount;
        this.lastUpdated = System.currentTimeMillis();
    }

    /**
     * 检查物品是否匹配
     * 唯一标识逻辑：Item + NBT 相同则视为同一种物品
     * @param stack 待匹配的物品堆叠
     * @return 是否匹配
     */
    public boolean matches(ItemStack stack) {
        return ItemStack.isSameItemSameComponents(getItemStack(), stack);
    }

    /**
     * 该条目的仓库 key。
     *
     * <p>延迟条目直接返回构造时保存的 key（不物化 ItemStack）；由 ItemStack 构造的条目
     * 现场生成一个等价 key。窗口同步用它序列化，避免为每条发送再复制一份 ItemStack。
     */
    public com.portablestorage.storage.key.WarehouseStackKey getWarehouseKey() {
        if (lazyKey != null) {
            return lazyKey;
        }
        return new com.portablestorage.storage.key.ItemWarehouseKey(getItemStack());
    }

    /**
     * 该条目是否是给定的仓库 key。
     *
     * <p>用于“客户端点了一个物品，服务端按 key 找回它”的路径。
     * 物品条目按物品 + 组件比较；其它类型（流体/工具）目前不参与窗口点击。
     */
    public boolean matchesKey(com.portablestorage.storage.key.WarehouseStackKey key) {
        if (!(key instanceof com.portablestorage.storage.key.ItemWarehouseKey itemKey)) {
            return false;
        }
        // 延迟条目还没物化 ItemStack：直接用 key 比较，避免为了点击判定复制物品。
        if (itemStack == null && lazyKey instanceof com.portablestorage.storage.key.ItemWarehouseKey ownKey) {
            return ownKey.equals(itemKey);
        }
        return ItemStack.isSameItemSameComponents(getItemStack(), itemKey.toStack());
    }

    /**
     * 序列化为 NBT
     * @param registries 注册表提供者
     * @return NBT 标签
     */
    public CompoundTag toNbt(HolderLookup.Provider registries) {
        CompoundTag tag = new CompoundTag();
        // 使用 ItemStack.CODEC + registries 序列化
        var ops = net.minecraft.nbt.NbtOps.INSTANCE;
        var ctx = registries.createSerializationContext(ops);
        net.minecraft.world.item.ItemStack.CODEC.encodeStart(ctx, itemStack)
                .resultOrPartial(__ -> {
                })
                .ifPresent(nbt -> tag.put("item", nbt));
        tag.putLong("count", count);
        tag.putLong("lastUpdated", lastUpdated);
        tag.putBoolean("pinned", pinned);
        return tag;
    }

    /**
     * 从 NBT 反序列化
     * @param tag NBT 标签
     * @param registries 注册表提供者
     * @return 仓库条目实例
     */
    public static WarehouseEntry fromNbt(CompoundTag tag, HolderLookup.Provider registries) {
        java.util.Optional<CompoundTag> itemTagOpt = tag.getCompound("item");
        ItemStack stack = itemFromNbt(itemTagOpt.orElse(new CompoundTag()), registries);
        long count = tag.getLong("count").orElse(0L);
        WarehouseEntry entry = new WarehouseEntry(stack, count);
        entry.lastUpdated = tag.getLong("lastUpdated").orElse(0L);
        entry.pinned = tag.getBoolean("pinned").orElse(false);
        return entry;
    }

    public static ItemStack itemFromNbt(CompoundTag tag, HolderLookup.Provider registries) {
        return itemFromNbt(tag, registries.createSerializationContext(net.minecraft.nbt.NbtOps.INSTANCE));
    }

    public static ItemStack itemFromNbt(CompoundTag tag, DynamicOps<Tag> ops) {
        return net.minecraft.world.item.ItemStack.CODEC.parse(ops, tag)
                .resultOrPartial(__ -> {
                })
                .orElse(ItemStack.EMPTY);
    }

    public static CompoundTag itemToNbt(ItemStack stack, HolderLookup.Provider registries) {
        return itemToNbt(stack, registries.createSerializationContext(net.minecraft.nbt.NbtOps.INSTANCE));
    }

    public static CompoundTag itemToNbt(ItemStack stack, DynamicOps<Tag> ops) {
        CompoundTag tag = new CompoundTag();
        net.minecraft.world.item.ItemStack.CODEC.encodeStart(ops, stack)
                .resultOrPartial(__ -> {
                })
                .ifPresent(nbt -> {
                    if (nbt instanceof CompoundTag compound) {
                        tag.merge(compound);
                    } else {
                        tag.put("stack", nbt);
                    }
                });
        return tag;
    }
}

