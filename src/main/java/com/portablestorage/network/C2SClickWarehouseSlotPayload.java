package com.portablestorage.network;

import com.portablestorage.PortableStorage;
import com.portablestorage.storage.sync.WarehouseWireCodec;
import com.portablestorage.storage.key.WarehouseStackKey;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

/**
 * 点击仓库槽位。
 *
 * <h2>为什么还要带 key，而不只带槽位号</h2>
 * 槽位号只是<b>客户端窗口内的相对位置</b>。客户端现在只持有可见窗口，
 * 而在“请求发出”到“服务端处理”之间，仓库可能因为共享玩家、漏斗或自动化设备而变化，
 * 排序结果随之改变 —— 同一个位置可能已经换成另一个物品。
 *
 * <p>因此客户端把自己看到的那个物品的 key 一并发出。服务端优先按 key 定位：
 * 物品还在就直接操作它；不在（已被取空）则什么都不做。这比“按位置取”更符合玩家意图，
 * 也避免了错拿物品。
 *
 * @param containerSlot 客户端窗口内的槽位（相对位置，仅作后备与校验）
 * @param button        0 = 左键，1 = 右键
 * @param isUpgradeSlot 是否点击的是升级槽
 * @param key          客户端看到的物品 key；为 {@code null} 时（例如升级槽）退回按槽位解析
 */
public record C2SClickWarehouseSlotPayload(
        int containerSlot,
        int button,
        boolean isUpgradeSlot,
        WarehouseStackKey key) implements CustomPacketPayload {
    public static final Type<C2SClickWarehouseSlotPayload> TYPE =
            new Type<>(PortableStorage.id("click_warehouse_slot"));

    public static final StreamCodec<FriendlyByteBuf, C2SClickWarehouseSlotPayload> CODEC = StreamCodec.of(
        (buf, payload) -> {
            buf.writeInt(payload.containerSlot());
            buf.writeInt(payload.button());
            buf.writeBoolean(payload.isUpgradeSlot());
            buf.writeBoolean(payload.key() != null);
            if (payload.key() != null) {
                WarehouseWireCodec.writeKey(buf, payload.key());
            }
        },
        buf -> {
            int containerSlot = buf.readInt();
            int button = buf.readInt();
            boolean isUpgradeSlot = buf.readBoolean();
            WarehouseStackKey key = buf.readBoolean() ? WarehouseWireCodec.readKey(buf) : null;
            return new C2SClickWarehouseSlotPayload(containerSlot, button, isUpgradeSlot, key);
        }
    );

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}