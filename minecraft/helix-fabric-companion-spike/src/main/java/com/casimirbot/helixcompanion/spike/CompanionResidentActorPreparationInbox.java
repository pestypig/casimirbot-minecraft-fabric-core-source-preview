package com.casimirbot.helixcompanion.spike;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.fabricmc.loader.api.FabricLoader;

/** Consumes the resident actor's one-use local preparation ticket before any
 * network work. This ticket has neither a status nor an effect credential. */
final class CompanionResidentActorPreparationInbox {
    static final String FILE_NAME =
        "helix-fabric-companion.resident-prepare-inbox";
    private static final String SCHEMA =
        "casimirbot.companion_resident_actor_prepare.v1";
    private static final String CLAIM_PATH =
        "/api/desktop/companion-resident/actor/claim";
    private static final Set<String> FIELDS = Set.of("schema", "claim_code",
        "claim_endpoint", "expires_at_ms", "protected_box");
    private static final long MAX_BYTES = 768;

    record SpawnBox(BlockPos min, BlockPos max) {
        boolean contains(BlockPos point) {
            return CompanionResidentStorageSearch.contains(min, max, point);
        }
    }

    record Ticket(String claimCode, URI endpoint, long expiresAtMs,
        BlockPos protectedMin, BlockPos protectedMax, UUID recoveryActorId, SpawnBox storageSpawnBox,
        String subscriberSourceRoom) {
        Ticket(String claimCode, URI endpoint, long expiresAtMs, BlockPos protectedMin,
            BlockPos protectedMax, UUID recoveryActorId, SpawnBox storageSpawnBox) {
            this(claimCode, endpoint, expiresAtMs, protectedMin, protectedMax, recoveryActorId, storageSpawnBox, null);
        }
        Ticket(String claimCode, URI endpoint, long expiresAtMs,
            BlockPos protectedMin, BlockPos protectedMax, UUID recoveryActorId) {
            this(claimCode, endpoint, expiresAtMs, protectedMin, protectedMax, recoveryActorId, null);
        }
    }
    private CompanionResidentActorPreparationInbox() {}

    static Ticket consumeDefault(long nowMs) throws IOException {
        return consume(FabricLoader.getInstance().getConfigDir().resolve(
            FILE_NAME), nowMs);
    }

    static Ticket consume(Path inbox, long nowMs) throws IOException {
        if (!Files.exists(inbox, LinkOption.NOFOLLOW_LINKS)) return null;
        if (!Files.isRegularFile(inbox, LinkOption.NOFOLLOW_LINKS)) {
            Files.deleteIfExists(inbox);
            throw new IllegalArgumentException("resident_actor_inbox_invalid");
        }
        Path processing = inbox.resolveSibling(inbox.getFileName() +
            ".processing");
        if (Files.exists(processing, LinkOption.NOFOLLOW_LINKS))
            throw new IllegalArgumentException("resident_actor_inbox_busy");
        try {
            Files.move(inbox, processing, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException unavailable) {
            Files.move(inbox, processing);
        }
        try {
            if (!Files.isRegularFile(processing, LinkOption.NOFOLLOW_LINKS) ||
                Files.size(processing) > MAX_BYTES)
                throw new IllegalArgumentException("resident_actor_inbox_invalid");
            long modifiedMs = Files.getLastModifiedTime(processing,
                LinkOption.NOFOLLOW_LINKS).toMillis();
            if (modifiedMs > nowMs + 5_000 ||
                nowMs - modifiedMs > 120_000)
                throw new IllegalArgumentException("resident_actor_inbox_stale");
            JsonObject value = JsonParser.parseString(Files.readString(
                processing, StandardCharsets.UTF_8)).getAsJsonObject();
            Set<String> fields = new HashSet<>(value.keySet());
            boolean recovering = fields.remove("recovery_actor_uuid");
            boolean storage = fields.remove("storage_spawn_box");
            String subscriberRoom = fields.remove("subscriber_source_room") ? text(value, "subscriber_source_room") : null;
            if (!fields.equals(FIELDS) ||
                !SCHEMA.equals(text(value, "schema")))
                throw new IllegalArgumentException("resident_actor_inbox_invalid");
            String code = text(value, "claim_code");
            if (!code.matches(
                "^helix_companion_resident_prepare_[A-Za-z0-9_-]{32}$"))
                throw new IllegalArgumentException("resident_actor_inbox_invalid");
            URI endpoint = URI.create(text(value, "claim_endpoint"));
            if (!"http".equals(endpoint.getScheme()) ||
                !"127.0.0.1".equals(endpoint.getHost()) ||
                endpoint.getPort() < 1 || endpoint.getPort() > 65_535 ||
                !CLAIM_PATH.equals(endpoint.getPath()) ||
                endpoint.getRawUserInfo() != null ||
                endpoint.getRawQuery() != null ||
                endpoint.getRawFragment() != null)
                throw new IllegalArgumentException("resident_actor_inbox_invalid");
            long expiry = value.get("expires_at_ms").getAsLong();
            if (expiry <= nowMs || expiry > nowMs + 120_000)
                throw new IllegalArgumentException("resident_actor_inbox_stale");
            var protectedBox = box(value.getAsJsonObject("protected_box"));
            var storageBox = storage ? box(value.getAsJsonObject("storage_spawn_box")) : null;
            UUID recoveryActorId = null;
            if (recovering) {
                String rawActorId = text(value, "recovery_actor_uuid");
                recoveryActorId = UUID.fromString(rawActorId);
                if (!recoveryActorId.toString().equals(rawActorId))
                    throw new IllegalArgumentException("resident_actor_inbox_invalid");
            }
            return new Ticket(code, endpoint, expiry, protectedBox.min(), protectedBox.max(),
                recoveryActorId, storageBox, subscriberRoom);
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("resident_actor_inbox_invalid",
                invalid);
        } finally {
            Files.deleteIfExists(processing);
        }
    }

    private static String text(JsonObject object, String field) {
        if (!object.has(field) || !object.get(field).isJsonPrimitive() ||
            !object.getAsJsonPrimitive(field).isString())
            throw new IllegalArgumentException("resident_actor_inbox_invalid");
        String value = object.get(field).getAsString();
        if (value.isBlank() || value.length() > 256)
            throw new IllegalArgumentException("resident_actor_inbox_invalid");
        return value;
    }

    private static SpawnBox box(JsonObject value) {
        if (value == null || !value.keySet().equals(Set.of("min", "max")))
            throw new IllegalArgumentException("resident_actor_inbox_invalid");
        var min = position(value.getAsJsonObject("min"));
        var max = position(value.getAsJsonObject("max"));
        if (min.getX() > max.getX() || min.getY() > max.getY() || min.getZ() > max.getZ())
            throw new IllegalArgumentException("resident_actor_inbox_invalid");
        return new SpawnBox(min, max);
    }

    private static BlockPos position(JsonObject value) {
        if (value == null || !value.keySet().equals(Set.of("x", "y", "z")))
            throw new IllegalArgumentException("resident_actor_inbox_invalid");
        return new BlockPos(coordinate(value, "x"),
            coordinate(value, "y"), coordinate(value, "z"));
    }

    private static int coordinate(JsonObject value, String key) {
        String raw = value.get(key).getAsString();
        if (!raw.matches("^-?[0-9]{1,10}$"))
            throw new IllegalArgumentException("resident_actor_inbox_invalid");
        return Integer.parseInt(raw);
    }
}
