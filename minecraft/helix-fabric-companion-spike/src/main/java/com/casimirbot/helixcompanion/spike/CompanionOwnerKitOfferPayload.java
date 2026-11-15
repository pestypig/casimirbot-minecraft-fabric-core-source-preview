package com.casimirbot.helixcompanion.spike;

import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

/** One direct owner request. The server derives the player, slot, actor,
 * world, review and current kit lease; this payload carries none of them. */
public record CompanionOwnerKitOfferPayload(long requestId)
    implements CustomPacketPayload {
    public static final Type<CompanionOwnerKitOfferPayload> TYPE = new Type<>(
        ResourceLocation.fromNamespaceAndPath(
            HelixCompanionSpikeMod.MOD_ID, "owner_kit_offer"));
    public static final StreamCodec<RegistryFriendlyByteBuf,
        CompanionOwnerKitOfferPayload> CODEC = new StreamCodec<>() {
            @Override
            public CompanionOwnerKitOfferPayload decode(
                RegistryFriendlyByteBuf buffer) {
                return new CompanionOwnerKitOfferPayload(buffer.readLong());
            }

            @Override
            public void encode(RegistryFriendlyByteBuf buffer,
                CompanionOwnerKitOfferPayload payload) {
                buffer.writeLong(payload.requestId());
            }
        };

    @Override
    public Type<? extends CustomPacketPayload> type() { return TYPE; }
}
