package com.casimirbot.helixcompanion.spike;

import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

/** The request ID is only an echo for client-side timing. The server uses the
 * authenticated player and active native session, never a client-supplied
 * mission identity or authority. */
public record CompanionOwnerStopPayload(long requestId) implements CustomPacketPayload {
    public static final Type<CompanionOwnerStopPayload> TYPE = new Type<>(
        ResourceLocation.fromNamespaceAndPath(
            HelixCompanionSpikeMod.MOD_ID, "owner_stop"));
    public static final StreamCodec<RegistryFriendlyByteBuf,
        CompanionOwnerStopPayload> CODEC = new StreamCodec<>() {
            @Override
            public CompanionOwnerStopPayload decode(RegistryFriendlyByteBuf buffer) {
                return new CompanionOwnerStopPayload(buffer.readLong());
            }

            @Override
            public void encode(RegistryFriendlyByteBuf buffer,
                CompanionOwnerStopPayload payload) {
                buffer.writeLong(payload.requestId());
            }
        };

    @Override
    public Type<? extends CustomPacketPayload> type() { return TYPE; }
}
