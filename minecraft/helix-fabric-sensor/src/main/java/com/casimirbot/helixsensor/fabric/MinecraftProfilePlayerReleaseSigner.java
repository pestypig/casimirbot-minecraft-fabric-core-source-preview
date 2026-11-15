package com.casimirbot.helixsensor.fabric;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.Signature;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;
import net.minecraft.world.entity.player.ProfileKeyPair;
import net.minecraft.world.entity.player.ProfilePublicKey;

/**
 * Produces only proof bytes. A local player confirmation must call this
 * explicitly after receiving an exact short-lived challenge; never call it
 * from a server packet handler, tick, source request, or owner command.
 */
final class MinecraftProfilePlayerReleaseSigner {
    private MinecraftProfilePlayerReleaseSigner() {}

    record SignedProof(
        long certificateExpiresAtMs,
        String playerPublicKeySpkiDerBase64,
        String certificateSignatureBase64,
        String playerSignatureBase64Url
    ) {}

    static SignedProof sign(
        MinecraftPlayerReleaseProofMessage.Fields fields,
        UUID currentClientPlayerUuid,
        ProfileKeyPair profileKeyPair,
        Instant now
    ) throws GeneralSecurityException {
        if (fields == null || currentClientPlayerUuid == null ||
            profileKeyPair == null || now == null ||
            profileKeyPair.publicKey() == null ||
            profileKeyPair.privateKey() == null) {
            throw new GeneralSecurityException("Player profile key is unavailable.");
        }
        final String message;
        try {
            message = MinecraftPlayerReleaseProofMessage.message(fields);
        } catch (IllegalArgumentException error) {
            throw new GeneralSecurityException("Player release proof is invalid.", error);
        }
        if (
            !currentClientPlayerUuid.toString().equals(fields.minecraftUuid()) ||
            !fields.playerProfileId().equals(
                "minecraft:" + currentClientPlayerUuid) ||
            fields.expiresAtMs() <= now.toEpochMilli() ||
            fields.expiresAtMs() - now.toEpochMilli() > 24 * 60 * 60_000L) {
            throw new GeneralSecurityException("Player release proof is not current.");
        }
        ProfilePublicKey.Data certificate = profileKeyPair.publicKey().data();
        if (certificate == null || certificate.key() == null ||
            certificate.keySignature() == null)
            throw new GeneralSecurityException(
                "Minecraft profile certificate is unavailable."
            );
        long certificateExpiry = certificate.expiresAt().toEpochMilli();
        if (certificateExpiry < fields.expiresAtMs() ||
            !"RSA".equalsIgnoreCase(certificate.key().getAlgorithm())) {
            throw new GeneralSecurityException(
                "A current Minecraft profile certificate is required."
            );
        }
        Signature signer = Signature.getInstance("SHA256withRSA");
        signer.initSign(profileKeyPair.privateKey());
        signer.update(message.getBytes(StandardCharsets.UTF_8));
        Base64.Encoder base64 = Base64.getEncoder();
        return new SignedProof(
            certificateExpiry,
            base64.encodeToString(certificate.key().getEncoded()),
            base64.encodeToString(certificate.keySignature()),
            Base64.getUrlEncoder().withoutPadding()
                .encodeToString(signer.sign())
        );
    }
}
