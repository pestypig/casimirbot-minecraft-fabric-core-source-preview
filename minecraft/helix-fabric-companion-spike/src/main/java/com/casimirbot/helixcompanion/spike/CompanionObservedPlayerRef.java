package com.casimirbot.helixcompanion.spike;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;

/** Matches the server's room/source/world-scoped observed player reference.
 * A future installer must compare this with the reviewed owner_player_ref
 * using the authenticated server player, not a display name or client text. */
final class CompanionObservedPlayerRef {
    private CompanionObservedPlayerRef() {}

    static String derive(String roomId, String sourceId, String worldId,
        UUID playerId) {
        if (!validPart(roomId) || !validPart(sourceId) ||
            !validPart(worldId))
            throw new IllegalArgumentException("companion_player_ref_target_invalid");
        Objects.requireNonNull(playerId);
        String scoped = roomId + "\n" + sourceId + "\n" + worldId +
            "\n" + playerId.toString();
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(
                scoped.getBytes(StandardCharsets.UTF_8));
            return "observed_actor:" + HexFormat.of().formatHex(digest)
                .substring(0, 24);
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("companion_player_ref_hash_unavailable",
                unavailable);
        }
    }

    static boolean matches(String reviewedRef, String roomId,
        String sourceId, String worldId, UUID playerId) {
        return reviewedRef != null && reviewedRef.equals(
            derive(roomId, sourceId, worldId, playerId));
    }

    static boolean matchesResident(String reviewedRef, String roomId,
        String sourceId, String worldId, UUID playerId) {
        if (reviewedRef == null || !reviewedRef.startsWith("minecraft_world_player:"))
            return matches(reviewedRef, roomId, sourceId, worldId, playerId);
        return reviewedRef.equals(deriveWorldPlayer(worldId, playerId));
    }

    static String deriveWorldPlayer(String worldId, UUID playerId) {
        if (!validPart(worldId))
            throw new IllegalArgumentException("companion_player_ref_target_invalid");
        Objects.requireNonNull(playerId);
        String scoped = "casimir.minecraft.world_player.v1\n" + worldId + "\n" + playerId;
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(
                scoped.getBytes(StandardCharsets.UTF_8));
            return "minecraft_world_player:" + HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("companion_player_ref_hash_unavailable", unavailable);
        }
    }

    private static boolean validPart(String value) {
        return value != null && !value.isBlank() && value.length() <= 256 &&
            value.indexOf('\n') < 0 && value.indexOf('\r') < 0;
    }
}
