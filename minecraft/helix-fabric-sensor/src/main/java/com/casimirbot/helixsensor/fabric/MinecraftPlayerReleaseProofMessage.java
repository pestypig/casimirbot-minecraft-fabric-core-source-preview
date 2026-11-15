package com.casimirbot.helixsensor.fabric;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.PrivateKey;
import java.security.Signature;
import java.util.Base64;
import java.util.regex.Pattern;

/**
 * Exact player-proof message shared with the hosted verifier. The profile-key
 * confirmation path signs this message with Minecraft's RSA profile key;
 * the Ed25519 helper below supports the separate registered-key path.
 * Signature possession alone never activates a release.
 */
final class MinecraftPlayerReleaseProofMessage {
    private MinecraftPlayerReleaseProofMessage() {}

    static final String SCHEMA =
        "helix.minecraft_player_release.player_proof.v1";
    private static final int MAX_FIELD_BYTES = 512;
    private static final long MAX_SAFE_INTEGER = 9_007_199_254_740_991L;
    private static final Pattern UUID = Pattern.compile(
        "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"
    );
    private static final Pattern ACTOR = Pattern.compile(
        "observed_actor:[0-9a-f]{24}"
    );
    private static final Pattern RELEASE = Pattern.compile(
        "minecraft_player_release:[0-9a-f]{8}-[0-9a-f]{4}-" +
        "[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"
    );
    private static final Pattern NONCE = Pattern.compile(
        "[A-Za-z0-9_-]{22,128}"
    );

    record Fields(
        String playerProfileId,
        String minecraftUuid,
        String pendingReleaseId,
        String actorRef,
        String roomId,
        String bindingId,
        String sourceId,
        String worldId,
        String producerEpochRef,
        String audience,
        String challengeNonce,
        long expiresAtMs
    ) {}

    static String message(Fields fields) {
        if (fields == null) throw invalid();
        String[] values = {
            fields.playerProfileId(), fields.minecraftUuid(),
            fields.pendingReleaseId(), fields.actorRef(), fields.roomId(),
            fields.bindingId(), fields.sourceId(), fields.worldId(),
            fields.producerEpochRef(), fields.audience(),
            fields.challengeNonce(),
        };
        for (String value : values) {
            if (value == null || value.isEmpty() ||
                value.getBytes(StandardCharsets.UTF_8).length > MAX_FIELD_BYTES)
                throw invalid();
        }
        if (!UUID.matcher(fields.minecraftUuid()).matches() ||
            !RELEASE.matcher(fields.pendingReleaseId()).matches() ||
            !ACTOR.matcher(fields.actorRef()).matches() ||
            !NONCE.matcher(fields.challengeNonce()).matches() ||
            !("gpt_live".equals(fields.audience()) ||
              "paired_codex".equals(fields.audience()) ||
              "responses".equals(fields.audience())) ||
            fields.expiresAtMs() < 0 ||
            fields.expiresAtMs() > MAX_SAFE_INTEGER) throw invalid();
        StringBuilder message = new StringBuilder(SCHEMA);
        Base64.Encoder encoder = Base64.getUrlEncoder().withoutPadding();
        for (String value : values) {
            message.append('\n').append(encoder.encodeToString(
                value.getBytes(StandardCharsets.UTF_8)
            ));
        }
        return message.append('\n').append(fields.expiresAtMs()).toString();
    }

    static String sign(Fields fields, PrivateKey playerKey)
        throws GeneralSecurityException {
        if (playerKey == null) throw new GeneralSecurityException(
            "A player-held key is required."
        );
        Signature signer = Signature.getInstance("Ed25519");
        signer.initSign(playerKey);
        signer.update(message(fields).getBytes(StandardCharsets.UTF_8));
        return Base64.getUrlEncoder().withoutPadding()
            .encodeToString(signer.sign());
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException(
            "Invalid exact player release proof fields."
        );
    }
}
