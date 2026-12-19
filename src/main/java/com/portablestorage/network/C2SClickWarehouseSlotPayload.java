package com.portablestorage.network;

import com.portablestorage.PortableStorage;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

public record C2SClickWarehouseSlotPayload(int containerSlot, int button, boolean isUpgradeSlot, long generation) implements CustomPacketPayload {
    public static final Type<C2SClickWarehouseSlotPayload> TYPE = new Type<>(PortableStorage.id("v3/click_warehouse_slot"));
    public static final StreamCodec<FriendlyByteBuf, C2SClickWarehouseSlotPayload> CODEC = StreamCodec.of(
            (buf, value) -> {
                buf.writeVarInt(value.containerSlot());
                buf.writeVarInt(value.button());
                buf.writeBoolean(value.isUpgradeSlot());
                buf.writeVarLong(value.generation());
            }, buf -> new C2SClickWarehouseSlotPayload(buf.readVarInt(), buf.readVarInt(), buf.readBoolean(), buf.readVarLong()));
    @Override public Type<? extends CustomPacketPayload> type() { return TYPE; }
}
