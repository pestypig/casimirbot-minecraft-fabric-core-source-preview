package com.casimirbot.helixsensor.fabric;

import java.util.regex.Pattern;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

/** Only the player's client may create this after an explicit local command. */
public record ClientPlayerReleaseProofPayload(
    MinecraftPlayerReleaseProofMessage.Fields fields,
    long certificateExpiresAtMs,
    String playerPublicKeySpkiDerBase64,
    String certificateSignatureBase64,
    String playerSignatureBase64Url
) implements CustomPacketPayload {
    private static final Pattern BASE64 = Pattern.compile("[A-Za-z0-9+/=]{1,2048}");
    private static final Pattern BASE64URL = Pattern.compile("[A-Za-z0-9_-]{1,1366}");
    static final Type<ClientPlayerReleaseProofPayload> TYPE = new Type<>(
        ResourceLocation.fromNamespaceAndPath(
            HelixFabricSensorMod.MOD_ID, "player_release_profile_proof"
        )
    );
    static final StreamCodec<RegistryFriendlyByteBuf,
        ClientPlayerReleaseProofPayload> CODEC = new StreamCodec<>() {
            @Override
            public ClientPlayerReleaseProofPayload decode(
                RegistryFriendlyByteBuf buffer
            ) {
                return new ClientPlayerReleaseProofPayload(
                    ClientPlayerReleaseChallengePayload.readFields(buffer),
                    buffer.readVarLong(), buffer.readUtf(2048),
                    buffer.readUtf(2048), buffer.readUtf(1366)
                );
            }

            @Override
            public void encode(RegistryFriendlyByteBuf buffer,
                ClientPlayerReleaseProofPayload payload) {
                ClientPlayerReleaseChallengePayload.writeFields(buffer,
                    payload.fields());
                buffer.writeVarLong(payload.certificateExpiresAtMs());
                buffer.writeUtf(payload.playerPublicKeySpkiDerBase64(), 2048);
                buffer.writeUtf(payload.certificateSignatureBase64(), 2048);
                buffer.writeUtf(payload.playerSignatureBase64Url(), 1366);
            }
        };

    public ClientPlayerReleaseProofPayload {
        MinecraftPlayerReleaseProofMessage.message(fields);
        if (certificateExpiresAtMs < fields.expiresAtMs() ||
            !BASE64.matcher(playerPublicKeySpkiDerBase64).matches() ||
            !BASE64.matcher(certificateSignatureBase64).matches() ||
            !BASE64URL.matcher(playerSignatureBase64Url).matches())
            throw new IllegalArgumentException("Invalid player proof packet.");
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
