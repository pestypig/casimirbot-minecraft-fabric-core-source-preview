package com.casimirbot.helixsensor.fabric;

import com.casimirbot.helixsensor.HelixHttpClient;
import com.casimirbot.helixsensor.HelixJson;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/** Parses only the exact hosted receipt for this source and player. */
final class FabricPlayerReleaseChallengeWire {
    private FabricPlayerReleaseChallengeWire() {}

    static String pendingReleaseId(HelixHttpClient.IngressResponse receipt) {
        if (receipt == null || !receipt.success()) return null;
        Map<String, Object> body = object(receipt.body());
        Map<String, Object> observation = HelixJson.asObject(
            body.get("observation_ref")
        );
        if (!"helix.room_source_ingress_receipt.v1".equals(body.get("schema")) ||
            !"pending_confirmation".equals(observation.get("release_state")))
            return null;
        String id = text(observation, "pending_release_id");
        return id.matches("minecraft_player_release:[0-9a-f-]{36}")
            ? id : null;
    }

    static ClientPlayerReleaseChallengePayload challenge(
        HelixHttpClient.IngressResponse receipt,
        UUID playerId,
        String expectedPendingReleaseId,
        String expectedAudience,
        String expectedRoomId,
        String expectedSourceId,
        String expectedWorldId,
        Instant now
    ) {
        if (receipt == null || !receipt.success() || playerId == null ||
            expectedPendingReleaseId == null || now == null) return null;
        Map<String, Object> body = object(receipt.body());
        Map<String, Object> observation = HelixJson.asObject(
            body.get("observation_ref")
        );
        Map<String, Object> fields = HelixJson.asObject(
            observation.get("proof_fields")
        );
        if (!"helix.room_source_ingress_receipt.v1".equals(body.get("schema")) ||
            !"helix.minecraft_player_release_challenge.v1".equals(
                observation.get("schema")) ||
            !"pending_player_confirmation".equals(
                observation.get("release_state"))) return null;
        try {
            var exact = new MinecraftPlayerReleaseProofMessage.Fields(
                text(fields, "playerProfileId"),
                text(fields, "minecraftUuid"),
                text(fields, "pendingReleaseId"),
                text(fields, "actorRef"),
                text(fields, "roomId"),
                text(fields, "bindingId"),
                text(fields, "sourceId"),
                text(fields, "worldId"),
                text(fields, "producerEpochRef"),
                text(fields, "audience"),
                text(fields, "challengeNonce"),
                number(fields, "expiresAtMs")
            );
            long challengeEnd = number(observation,
                "challenge_expires_at_ms");
            var challenge = new ClientPlayerReleaseChallengePayload(
                exact, challengeEnd
            );
            long nowMs = now.toEpochMilli();
            if (!exact.minecraftUuid().equals(playerId.toString()) ||
                !exact.playerProfileId().equals("minecraft:" + playerId) ||
                !exact.pendingReleaseId().equals(expectedPendingReleaseId) ||
                !exact.audience().equals(expectedAudience) ||
                !exact.roomId().equals(expectedRoomId) ||
                !exact.sourceId().equals(expectedSourceId) ||
                !exact.worldId().equals(expectedWorldId) ||
                !exact.bindingId().equals(text(body, "binding_id")) ||
                challengeEnd <= nowMs ||
                challengeEnd - nowMs > 150_000L ||
                exact.expiresAtMs() <= nowMs ||
                exact.expiresAtMs() - nowMs > 24 * 60 * 60_000L)
                return null;
            return challenge;
        } catch (RuntimeException error) {
            return null;
        }
    }

    private static Map<String, Object> object(String json) {
        try {
            return HelixJson.asObject(HelixJson.parse(json));
        } catch (RuntimeException error) {
            return Map.of();
        }
    }

    private static String text(Map<String, Object> map, String key) {
        Object value = map.get(key);
        return value instanceof String text ? text : "";
    }

    private static long number(Map<String, Object> map, String key) {
        Object value = map.get(key);
        if (!(value instanceof Number number))
            throw new IllegalArgumentException("Expected finite deadline.");
        long integer = number.longValue();
        if (number.doubleValue() != (double) integer || integer < 0 ||
            integer > 9_007_199_254_740_991L)
            throw new IllegalArgumentException("Invalid finite deadline.");
        return integer;
    }
}
