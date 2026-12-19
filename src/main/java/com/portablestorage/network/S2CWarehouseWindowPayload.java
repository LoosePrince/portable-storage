package com.portablestorage.network;

import java.util.ArrayList;
import java.util.List;

import com.portablestorage.PortableStorage;
import com.portablestorage.storage.sync.WarehouseWireCodec;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

/**
 * 仓库“可见窗口”：
 *
 * <p>客户端不再接收整座仓库，只接收它<b>当前需要显示</b>的那一屏条目。
 * 这是按需同步的核心 —— 仓库有 100 万条物品时，客户端依然只持有几十条。
 *
 * <h2>为什么窗口由服务端决定</h2>
 * 滚动位置与搜索文本本来就已经同步到服务端（{@code scrollOffset} / {@code searchText}），
 * 服务端据此算出的窗口与客户端要画的内容天然一致，不需要额外协商“我要哪一段”。
 *
 * <h2>窗口之外的物品怎么办</h2>
 * 客户端不知道它们的存在，也不会去猜：所有“操作第 N 格”的请求都只描述
 * <b>窗口内的相对位置</b>，最终由服务端按当时的窗口解析出稳定 key 再执行。
 *
 * @param windowStart     本窗口在排序结果中的起始下标（仅供参考与校验）
 * @param generation      服务端每次窗口内容变化时递增；客户端据此丢弃过期的异步结果
 * @param entries         窗口内条目（按显示顺序）
 * @param totalEntries    排序 + 过滤后的条目总数（用于滚动条与“共 N 项”）
 * @param scrollOffset    服务端当前的滚动偏移（行）
 * @param visibleRows     服务端当前的可见行数
 * @param state           非物品状态（经验/升级/偏好等）；仅内容变化时携带，否则为 null
 */
public record S2CWarehouseWindowPayload(
        int windowStart,
        long generation,
        List<WarehouseWireCodec.Record> entries,
        int totalEntries,
        int scrollOffset,
        int visibleRows,
        WarehouseClientState state) implements CustomPacketPayload {

    public static final Type<S2CWarehouseWindowPayload> TYPE =
            new Type<>(PortableStorage.id("v3/warehouse_window"));

    public static final StreamCodec<FriendlyByteBuf, S2CWarehouseWindowPayload> CODEC =
            StreamCodec.of(S2CWarehouseWindowPayload::encode, S2CWarehouseWindowPayload::decode);

    private static void encode(FriendlyByteBuf buf, S2CWarehouseWindowPayload payload) {
        buf.writeVarInt(payload.windowStart());
        buf.writeVarLong(payload.generation());
        buf.writeVarInt(payload.totalEntries());
        buf.writeVarInt(payload.scrollOffset());
        buf.writeVarInt(payload.visibleRows());
        boolean hasState = payload.state() != null;
        buf.writeBoolean(hasState);
        if (hasState) {
            payload.state().write(buf);
        }
        buf.writeVarInt(payload.entries().size());
        for (WarehouseWireCodec.Record record : payload.entries()) {
            WarehouseWireCodec.writeRecord(buf, record);
        }
    }

    private static S2CWarehouseWindowPayload decode(FriendlyByteBuf buf) {
        int windowStart = buf.readVarInt();
        long generation = buf.readVarLong();
        int totalEntries = buf.readVarInt();
        int scrollOffset = buf.readVarInt();
        int visibleRows = buf.readVarInt();
        WarehouseClientState state = buf.readBoolean() ? WarehouseClientState.read(buf) : null;
        int count = buf.readVarInt();
        if (count < 0 || count > 108 || count > totalEntries || windowStart < 0 || scrollOffset < 0
                || windowStart != 9L * scrollOffset || visibleRows < 1 || visibleRows > 12 || count > visibleRows * 9)
            throw new IllegalArgumentException("Invalid warehouse window");
        List<WarehouseWireCodec.Record> entries = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            WarehouseWireCodec.Record record = WarehouseWireCodec.readRecord(buf);
            if (record == null) throw new IllegalArgumentException("Unrecognized warehouse row");
            entries.add(record);
        }
        return new S2CWarehouseWindowPayload(windowStart, generation, entries, totalEntries, scrollOffset,
                visibleRows, state);
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}