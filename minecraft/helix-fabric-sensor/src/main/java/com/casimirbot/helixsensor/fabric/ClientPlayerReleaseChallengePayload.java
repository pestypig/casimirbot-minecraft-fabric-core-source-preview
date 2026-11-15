package com.casimirbot.helixsensor.fabric;

import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

/** Server courier for hosted exact fields; it does not approve disclosure. */
public record ClientPlayerReleaseChallengePayload(
    MinecraftPlayerReleaseProofMessage.Fields fields,
    long challengeExpiresAtMs
) implements CustomPacketPayload {
    static final Type<ClientPlayerReleaseChallengePayload> TYPE = new Type<>(
        ResourceLocation.fromNamespaceAndPath(
            HelixFabricSensorMod.MOD_ID, "player_release_challenge"
        )
    );
    static final StreamCodec<RegistryFriendlyByteBuf,
        ClientPlayerReleaseChallengePayload> CODEC = new StreamCodec<>() {
            @Override
            public ClientPlayerReleaseChallengePayload decode(
                RegistryFriendlyByteBuf buffer
            ) {
                return new ClientPlayerReleaseChallengePayload(
                    readFields(buffer), buffer.readVarLong()
                );
            }

            @Override
            public void encode(
                RegistryFriendlyByteBuf buffer,
                ClientPlayerReleaseChallengePayload payload
            ) {
                writeFields(buffer, payload.fields());
                buffer.writeVarLong(payload.challengeExpiresAtMs());
            }
        };

    public ClientPlayerReleaseChallengePayload {
        MinecraftPlayerReleaseProofMessage.message(fields);
        if (challengeExpiresAtMs <= 0 ||
            challengeExpiresAtMs > fields.expiresAtMs())
            throw new IllegalArgumentException("Invalid player challenge deadline.");
    }

    static MinecraftPlayerReleaseProofMessage.Fields readFields(
        RegistryFriendlyByteBuf buffer
    ) {
        return new MinecraftPlayerReleaseProofMessage.Fields(
            buffer.readUtf(512), buffer.readUtf(512), buffer.readUtf(512),
            buffer.readUtf(512), buffer.readUtf(512), buffer.readUtf(512),
            buffer.readUtf(512), buffer.readUtf(512), buffer.readUtf(512),
            buffer.readUtf(16), buffer.readUtf(128), buffer.readVarLong()
        );
    }

    static void writeFields(RegistryFriendlyByteBuf buffer,
        MinecraftPlayerReleaseProofMessage.Fields fields) {
        buffer.writeUtf(fields.playerProfileId(), 512);
        buffer.writeUtf(fields.minecraftUuid(), 512);
        buffer.writeUtf(fields.pendingReleaseId(), 512);
        buffer.writeUtf(fields.actorRef(), 512);
        buffer.writeUtf(fields.roomId(), 512);
        buffer.writeUtf(fields.bindingId(), 512);
        buffer.writeUtf(fields.sourceId(), 512);
        buffer.writeUtf(fields.worldId(), 512);
        buffer.writeUtf(fields.producerEpochRef(), 512);
        buffer.writeUtf(fields.audience(), 16);
        buffer.writeUtf(fields.challengeNonce(), 128);
        buffer.writeVarLong(fields.expiresAtMs());
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
