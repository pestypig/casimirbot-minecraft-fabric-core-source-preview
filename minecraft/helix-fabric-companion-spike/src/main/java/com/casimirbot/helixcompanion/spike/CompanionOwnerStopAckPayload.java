package com.casimirbot.helixcompanion.spike;

import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

/** Returned only after the server has processed the owner's direct stop. */
public record CompanionOwnerStopAckPayload(long requestId, boolean stopped)
    implements CustomPacketPayload {
    public static final Type<CompanionOwnerStopAckPayload> TYPE = new Type<>(
        ResourceLocation.fromNamespaceAndPath(
            HelixCompanionSpikeMod.MOD_ID, "owner_stop_ack"));
    public static final StreamCodec<RegistryFriendlyByteBuf,
        CompanionOwnerStopAckPayload> CODEC = new StreamCodec<>() {
            @Override
            public CompanionOwnerStopAckPayload decode(
                RegistryFriendlyByteBuf buffer) {
                return new CompanionOwnerStopAckPayload(
                    buffer.readLong(), buffer.readBoolean());
            }

            @Override
            public void encode(RegistryFriendlyByteBuf buffer,
                CompanionOwnerStopAckPayload payload) {
                buffer.writeLong(payload.requestId());
                buffer.writeBoolean(payload.stopped());
            }
        };

    @Override
    public Type<? extends CustomPacketPayload> type() { return TYPE; }
}
