package com.portablestorage.network;

import com.portablestorage.PortableStorage;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

public record C2STogglePinnedPayload(int slotId, long generation) implements CustomPacketPayload {
    public static final Type<C2STogglePinnedPayload> TYPE = new Type<>(PortableStorage.id("v3/toggle_pinned"));
    public static final StreamCodec<FriendlyByteBuf, C2STogglePinnedPayload> CODEC = StreamCodec.of(
            (buf, value) -> {
                buf.writeVarInt(value.slotId());
                buf.writeVarLong(value.generation());
            }, buf -> new C2STogglePinnedPayload(buf.readVarInt(), buf.readVarLong()));
    @Override public Type<? extends CustomPacketPayload> type() { return TYPE; }
}
