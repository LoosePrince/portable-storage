package com.portablestorage.network;

import com.portablestorage.PortableStorage;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

/**
 * 调试仪表需要的一组服务端统计。
 *
 * <p>只在玩家手持调试仪表时按秒推送（见服务端发送端），因此正常游戏零开销。
 * 字段刻意保持“扁平 + 全是 long”，方便直接在屏幕上按行渲染。
 *
 * <p>全量/增量同步已随 {@code WarehouseSyncService} 删除，这里只保留按需窗口
 * 主通道的计数；旧的全量页/增量包字段已一并移除，避免界面上永远显示为 0 的死数据。
 */
public record S2CDebugStatsPayload(
        /** 仓库物品种类数（key 数，物品 + 工具 + 流体）。 */
        int warehouseTypes,
        /** 仓库物品总数量。 */
        long warehouseTotalAmount,
        /** 共享组成员数。 */
        int sharedMembers,
        /** 仓库物品表版本号。 */
        long storageRevision,
        /** 服务端累计发送的窗口包数 / 估算字节 / 携带条目数。 */
        long windowPackets,
        long windowBytes,
        long windowEntries,
        /** 同步异常次数。 */
        long errors,
        /** 最近一包的估算字节数。 */
        long lastPacketBytes,
        /** 正在进行的海量写入任务进度；没有任务时 total = 0。 */
        int stressDone,
        int stressTotal,
        /** 任务已耗时（毫秒）与预计剩余秒数（&lt;0 表示还估不出来）。 */
        long stressElapsedMillis,
        double stressEtaSeconds) implements CustomPacketPayload {

    public static final Type<S2CDebugStatsPayload> TYPE =
            new Type<>(PortableStorage.id("debug_stats"));

    public static final StreamCodec<FriendlyByteBuf, S2CDebugStatsPayload> CODEC =
            StreamCodec.of(S2CDebugStatsPayload::encode, S2CDebugStatsPayload::decode);

    private static void encode(FriendlyByteBuf buf, S2CDebugStatsPayload payload) {
        buf.writeVarInt(payload.warehouseTypes());
        buf.writeVarLong(payload.warehouseTotalAmount());
        buf.writeVarInt(payload.sharedMembers());
        buf.writeVarLong(payload.storageRevision());
        buf.writeVarLong(payload.windowPackets());
        buf.writeVarLong(payload.windowBytes());
        buf.writeVarLong(payload.windowEntries());
        buf.writeVarLong(payload.errors());
        buf.writeVarLong(payload.lastPacketBytes());
        buf.writeVarInt(payload.stressDone());
        buf.writeVarInt(payload.stressTotal());
        buf.writeVarLong(payload.stressElapsedMillis());
        buf.writeDouble(payload.stressEtaSeconds());
    }

    private static S2CDebugStatsPayload decode(FriendlyByteBuf buf) {
        return new S2CDebugStatsPayload(
                buf.readVarInt(),
                buf.readVarLong(),
                buf.readVarInt(),
                buf.readVarLong(),
                buf.readVarLong(),
                buf.readVarLong(),
                buf.readVarLong(),
                buf.readVarLong(),
                buf.readVarLong(),
                buf.readVarInt(),
                buf.readVarInt(),
                buf.readVarLong(),
                buf.readDouble());
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
