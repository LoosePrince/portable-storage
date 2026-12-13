package com.portablestorage.network;

import com.portablestorage.PortableStorage;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

/**
 * 服务端切换收藏后发往该玩家，供客户端即时刷新置顶状态。
 *
 * <p>这里刻意只带<b>物品 ID</b>，不带“排序后的槽位号”。旧实现传的是 {@code sortedIndex}，
 * 客户端再用它去 {@code getSortedEntries()} 里反查物品；一旦两端排序结果有任何差异
 * （数量变了、共享组内容不同、客户端刚收到增量），就会把收藏标记打到错误的物品上。
 * 物品 ID 是稳定的键，不依赖任何排序。
 *
 * <p>为什么收藏不走窗口同步：收藏集合保存在仓库的“状态”里而不是物品表里，
 * 不推进存储版本号；它随 {@code WarehouseClientState}（仅状态变化时附带）整体下发，
 * 日常切换则用这个轻量包即时通知，避免为了一个布尔值重发整窗。
 */
public record S2CWarehousePinnedUpdatePayload(Identifier itemId, boolean pinned) implements CustomPacketPayload {
    public static final Type<S2CWarehousePinnedUpdatePayload> TYPE =
            new Type<>(PortableStorage.id("warehouse_pinned_update"));

    public static final StreamCodec<FriendlyByteBuf, S2CWarehousePinnedUpdatePayload> CODEC =
            StreamCodec.of(
                    (buf, payload) -> {
                        buf.writeBoolean(payload.itemId() != null);
                        if (payload.itemId() != null) {
                            buf.writeIdentifier(payload.itemId());
                        }
                        buf.writeBoolean(payload.pinned());
                    },
                    buf -> {
                        Identifier id = buf.readBoolean() ? buf.readIdentifier() : null;
                        return new S2CWarehousePinnedUpdatePayload(id, buf.readBoolean());
                    }
            );

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}