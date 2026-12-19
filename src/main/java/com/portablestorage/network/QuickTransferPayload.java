package com.portablestorage.network;

import com.portablestorage.PortableStorage;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

public record QuickTransferPayload(int slotId, boolean isWarehouseSlot, boolean isUpgradeSlot, long generation) implements CustomPacketPayload {
    public static final Type<QuickTransferPayload> TYPE = new Type<>(PortableStorage.id("v3/quick_transfer"));
    public static final StreamCodec<FriendlyByteBuf, QuickTransferPayload> CODEC = StreamCodec.of(
            (buf, value) -> {
                buf.writeVarInt(value.slotId());
                buf.writeBoolean(value.isWarehouseSlot());
                buf.writeBoolean(value.isUpgradeSlot());
                buf.writeVarLong(value.generation());
            }, buf -> new QuickTransferPayload(buf.readVarInt(), buf.readBoolean(), buf.readBoolean(), buf.readVarLong()));
    @Override public Type<? extends CustomPacketPayload> type() { return TYPE; }
}
