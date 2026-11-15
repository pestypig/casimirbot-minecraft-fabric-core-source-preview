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
import java.util.Set;
import java.util.UUID;
import net.fabricmc.loader.api.FabricLoader;

/** Consumes a resident claim ticket without accepting an old capped mission
 * grant. This only parses and binds the ticket; it never starts the actor. */
final class CompanionResidentInstallInbox {
    static final String FILE_NAME =
        "helix-fabric-companion.resident-install-inbox";
    private static final String SCHEMA =
        "casimirbot.companion_resident_native_install.v1";
    private static final String CLAIM_PATH =
        "/api/desktop/companion-resident/claim";
    private static final Set<String> FIELDS = Set.of("schema", "claim_code",
        "claim_endpoint", "expected_world_id", "expected_actor_id",
        "expected_session_id", "expected_review_id", "expires_at_ms");
    private static final long MAX_BYTES = 2048;
    private static final long MAX_AGE_MS = 120_000;

    record Expected(String worldId, UUID actorId, UUID sessionId,
        String reviewId) {}
    record Ticket(String claimCode, URI endpoint, Expected expected,
        long expiresAtMs) {}

    private CompanionResidentInstallInbox() {}

    static Ticket consumeDefault(long nowMs, Expected expected)
        throws IOException {
        return consume(FabricLoader.getInstance().getConfigDir().resolve(
            FILE_NAME), nowMs, expected);
    }

    static Ticket consume(Path inbox, long nowMs, Expected expected)
        throws IOException {
        if (!Files.exists(inbox, LinkOption.NOFOLLOW_LINKS)) return null;
        if (!Files.isRegularFile(inbox, LinkOption.NOFOLLOW_LINKS)) {
            Files.deleteIfExists(inbox);
            throw new IllegalArgumentException("resident_install_inbox_invalid");
        }
        Path processing = inbox.resolveSibling(inbox.getFileName() +
            ".processing");
        if (Files.exists(processing, LinkOption.NOFOLLOW_LINKS))
            throw new IllegalArgumentException("resident_install_inbox_busy");
        try {
            Files.move(inbox, processing, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException unavailable) {
            Files.move(inbox, processing);
        }
        try {
            if (!Files.isRegularFile(processing, LinkOption.NOFOLLOW_LINKS) ||
                Files.size(processing) > MAX_BYTES)
                throw new IllegalArgumentException("resident_install_inbox_invalid");
            long modifiedMs = Files.getLastModifiedTime(processing,
                LinkOption.NOFOLLOW_LINKS).toMillis();
            if (modifiedMs > nowMs + 5_000 ||
                nowMs - modifiedMs > MAX_AGE_MS)
                throw new IllegalArgumentException("resident_install_inbox_stale");
            JsonObject value = JsonParser.parseString(Files.readString(
                processing, StandardCharsets.UTF_8)).getAsJsonObject();
            if (!value.keySet().equals(FIELDS) ||
                !SCHEMA.equals(text(value, "schema")))
                throw new IllegalArgumentException("resident_install_inbox_invalid");
            String code = text(value, "claim_code");
            if (!code.matches("^helix_companion_resident_claim_[A-Za-z0-9_-]{32}$"))
                throw new IllegalArgumentException("resident_install_inbox_invalid");
            URI endpoint = URI.create(text(value, "claim_endpoint"));
            if (!"http".equals(endpoint.getScheme()) ||
                !"127.0.0.1".equals(endpoint.getHost()) ||
                endpoint.getPort() < 1 || endpoint.getPort() > 65_535 ||
                !CLAIM_PATH.equals(endpoint.getPath()) ||
                endpoint.getRawUserInfo() != null ||
                endpoint.getRawQuery() != null ||
                endpoint.getRawFragment() != null)
                throw new IllegalArgumentException("resident_install_inbox_invalid");
            String world = text(value, "expected_world_id");
            if (!world.matches("^minecraft:integrated-path-sha256:[a-f0-9]{64}$"))
                throw new IllegalArgumentException("resident_install_inbox_invalid");
            Expected ticketExpected = new Expected(world,
                UUID.fromString(text(value, "expected_actor_id")),
                UUID.fromString(text(value, "expected_session_id")),
                text(value, "expected_review_id"));
            long expiry = value.get("expires_at_ms").getAsLong();
            if (expiry <= nowMs || expiry > nowMs + MAX_AGE_MS ||
                expected == null || !expected.equals(ticketExpected))
                throw new IllegalArgumentException("resident_install_identity_changed");
            return new Ticket(code, endpoint, ticketExpected, expiry);
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("resident_install_inbox_invalid",
                invalid);
        } finally {
            Files.deleteIfExists(processing);
        }
    }

    private static String text(JsonObject object, String field) {
        if (!object.has(field) || !object.get(field).isJsonPrimitive() ||
            !object.getAsJsonPrimitive(field).isString())
            throw new IllegalArgumentException("resident_install_inbox_invalid");
        String value = object.get(field).getAsString();
        if (value.isBlank() || value.length() > 256)
            throw new IllegalArgumentException("resident_install_inbox_invalid");
        return value;
    }
}
