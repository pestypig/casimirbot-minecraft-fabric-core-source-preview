package com.casimirbot.helixsensor.fabric;

import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

/** A bounded client-origin sharing request, never an active release. */
public record ClientPlayerReleaseRequestPayload(
    String audience,
    boolean allow,
    int durationHours
) implements CustomPacketPayload {
    static final Type<ClientPlayerReleaseRequestPayload> TYPE = new Type<>(
        ResourceLocation.fromNamespaceAndPath(
            HelixFabricSensorMod.MOD_ID, "client_player_release_request"
        )
    );
    static final StreamCodec<RegistryFriendlyByteBuf,
        ClientPlayerReleaseRequestPayload> CODEC = new StreamCodec<>() {
            @Override
            public ClientPlayerReleaseRequestPayload decode(
                RegistryFriendlyByteBuf buffer
            ) {
                return new ClientPlayerReleaseRequestPayload(
                    buffer.readUtf(16), buffer.readBoolean(), buffer.readVarInt()
                );
            }

            @Override
            public void encode(
                RegistryFriendlyByteBuf buffer,
                ClientPlayerReleaseRequestPayload payload
            ) {
                buffer.writeUtf(payload.audience(), 16);
                buffer.writeBoolean(payload.allow());
                buffer.writeVarInt(payload.durationHours());
            }
        };

    public ClientPlayerReleaseRequestPayload {
        if (!("gpt_live".equals(audience) ||
              "paired_codex".equals(audience) ||
              "responses".equals(audience)) ||
            (allow && (durationHours < 1 || durationHours > 24)) ||
            (!allow && durationHours != 0)) {
            throw new IllegalArgumentException("Invalid player release request.");
        }
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
