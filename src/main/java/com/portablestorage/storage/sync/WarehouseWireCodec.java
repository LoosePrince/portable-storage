package com.portablestorage.storage.sync;

import com.portablestorage.storage.key.WarehouseStackKey;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.network.FriendlyByteBuf;

/**
 * 仓库窗口同步的线上格式。
 *
 * <h2>为什么不再发整份 {@code CompoundTag}</h2>
 * 旧实现把整座仓库序列化成一个 NBT 后塞进一个自定义包：单包硬上限 1 MiB，
 * 仓库越大越可能永远同步失败，而客户端不会得到任何错误提示，只是列表空着。
 *
 * <h2>现在的做法</h2>
 * 每个条目是一条独立的 {@link Record}，只有客户端当前可见的一窗（通常 6 × 9 条）
 * 会随 {@code S2CWarehouseWindowPayload} 发送。每条记录使用 VarInt 的紧凑字段，
 * 物品组件仍然走原版 NBT 表示，从而保持对所有模组的兼容。
 *
 * <h2>关于重复编码</h2>
 * 窗口很小，编码成本可以忽略；因此 {@link Record} <b>不</b>缓存编码后的 NBT。
 * 早期曾让记录随身携带 {@code keyNbt}，在百万级仓库上直接导致 {@code OutOfMemoryError}。
 */
public final class WarehouseWireCodec {
    private WarehouseWireCodec() {
    }

    /** 物品/工具条目：key 的 NBT（含 type / stack）+ 数量。 */
    public static final byte KIND_UPSERT = 0;
    /** 删除标记：只发 key，告诉客户端把该物品从镜像里移除。 */
    public static final byte KIND_REMOVE = 1;

    /**
     * 收藏标记。
     *
     * <p>只有这一位。key 的 NBT 里已经带了 {@code type}（item / fluid / tool），
     * 所以“是不是工具条目”不需要额外的标志位 —— 多一个永远不读的位只会成为格式噪音。
     */
    public static final byte FLAG_PINNED = 1;

    /**
     * 一条同步记录。
     *
     * @param key         仓库 key（物品/工具/流体各自有实现）
     * @param ordinal     逻辑槽位号（稳定排序 tiebreaker），两端必须一致
     * @param lastTouched 最后修改时间（毫秒），驱动“按更新时间排序”
     * @param amount      数量；{@code 0} 表示删除
     * @param pinned      是否收藏
     */
    public record Record(WarehouseStackKey key, int ordinal, long lastTouched, long amount, boolean pinned) {
        public boolean isRemoval() {
            return amount <= 0;
        }
    }

    /** 写出一个仓库 key（C2S 请求里用来标识“我看到的是哪个物品”）。 */
    public static void writeKey(FriendlyByteBuf buf, WarehouseStackKey key) {
        buf.writeNbt(key.toNbt(NbtOps.INSTANCE));
    }

    /**
     * 读出一个仓库 key；未知或损坏的 key 返回 {@code null}。
     *
     * <p>客户端可能装有服务端没有的模组（反之亦然），因此这里绝不能因为一个
     * 无法解析的 key 就让整包解码失败。
     */
    public static WarehouseStackKey readKey(FriendlyByteBuf buf) {
        CompoundTag tag = buf.readNbt();
        if (tag == null) {
            return null;
        }
        try {
            return WarehouseStackKey.fromNbt(tag, NbtOps.INSTANCE);
        } catch (RuntimeException e) {
            return null;
        }
    }

    // ========== 编解码 ==========

    public static void writeRecord(FriendlyByteBuf buf, Record record) {
        byte flags = 0;
        if (record.pinned()) {
            flags |= FLAG_PINNED;
        }
        buf.writeByte(record.isRemoval() ? KIND_REMOVE : KIND_UPSERT);
        buf.writeByte(flags);
        buf.writeVarInt(Math.max(0, record.ordinal()));
        buf.writeVarLong(Math.max(0, record.lastTouched()));
        buf.writeVarLong(Math.max(0, record.amount()));
        buf.writeNbt(record.key().toNbt(NbtOps.INSTANCE));
    }

    /** 解码一条记录；未知/损坏的 key 返回 {@code null}（跳过该条，不中断整窗）。 */
    public static Record readRecord(FriendlyByteBuf buf) {
        byte kind = buf.readByte();
        byte flags = buf.readByte();
        int ordinal = buf.readVarInt();
        long lastTouched = buf.readVarLong();
        long amount = buf.readVarLong();
        CompoundTag keyTag = buf.readNbt();
        if (keyTag == null) {
            return null;
        }
        WarehouseStackKey key;
        try {
            key = WarehouseStackKey.fromNbt(keyTag, NbtOps.INSTANCE);
        } catch (RuntimeException e) {
            return null;
        }
        boolean pinned = (flags & FLAG_PINNED) != 0;
        if (kind == KIND_REMOVE) {
            return new Record(key, ordinal, lastTouched, 0, pinned);
        }
        return new Record(key, ordinal, lastTouched, amount, pinned);
    }

    /**
     * 估算一条记录在缓冲区里的近似字节数（用于窗口组包时的预算裁剪）。
     *
     * <p>实现说明：{@link CompoundTag#sizeInBytes()} 是<b>内存</b>估算，不是网络编码大小。
     * 它把字符串按每字符 2 字节计算，而网络 NBT 用 UTF-8（中文、模组名等可能达每字符 3 字节），
     * 因此对含大量非 ASCII 文本的物品会<b>低估</b>；反过来，它对每个字段的结构开销估算偏高，
     * 对含大量小字段的物品又会<b>高估</b>。两者大体抵消。
     *
     * <p>最坏情况是字符串部分被低估：UTF-8 的 CJK 字符每字 3 字节，而这里按 2 字节计，
     * 也就是实际最多约为估算的 1.5 倍。窗口预算只用了单包上限的 3/4，
     * 即使整窗全是中文也仍低于硬上限，因此不需要为了精确统计再遍历一遍。
     */
    public static int estimateBytes(Record record) {
        return record.key().toNbt(NbtOps.INSTANCE).sizeInBytes() + 24;
    }
}
