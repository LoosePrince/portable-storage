package com.portablestorage.network;

import com.portablestorage.PortableStorage;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

public record C2SDropWarehouseItemPayload(int slotId, boolean dropFullStack, long generation) implements CustomPacketPayload {
    public static final Type<C2SDropWarehouseItemPayload> TYPE = new Type<>(PortableStorage.id("v3/drop_warehouse_item"));
    public static final StreamCodec<FriendlyByteBuf, C2SDropWarehouseItemPayload> CODEC = StreamCodec.of(
            (buf, value) -> {
                buf.writeVarInt(value.slotId());
                buf.writeBoolean(value.dropFullStack());
                buf.writeVarLong(value.generation());
            }, buf -> new C2SDropWarehouseItemPayload(buf.readVarInt(), buf.readBoolean(), buf.readVarLong()));
    @Override public Type<? extends CustomPacketPayload> type() { return TYPE; }
}
