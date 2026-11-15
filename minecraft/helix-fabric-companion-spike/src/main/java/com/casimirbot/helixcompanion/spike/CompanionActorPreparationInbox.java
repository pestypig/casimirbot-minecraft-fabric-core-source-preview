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
import net.fabricmc.loader.api.FabricLoader;

/** One-use local ticket for an inert actor. Deleting the claimed file before
 * network work ensures a stale or uncertain claim is never repeated. */
final class CompanionActorPreparationInbox {
    static final String FILE_NAME = "helix-fabric-companion.prepare-inbox";
    private static final String SCHEMA =
        "casimirbot.companion_actor_prepare.v1";
    private static final String CLAIM_PATH =
        "/api/desktop/companion-actor/claim";
    private static final long MAX_BYTES = 512L;
    private static final long MAX_AGE_MS = 120_000L;

    record Ticket(String claimCode, URI claimEndpoint) {}

    private CompanionActorPreparationInbox() {}

    static Ticket consumeDefault(long nowMs) throws IOException {
        return consume(FabricLoader.getInstance().getConfigDir()
            .resolve(FILE_NAME), nowMs);
    }

    static Ticket consume(Path inbox, long nowMs) throws IOException {
        if (!Files.exists(inbox, LinkOption.NOFOLLOW_LINKS)) return null;
        if (!Files.isRegularFile(inbox, LinkOption.NOFOLLOW_LINKS)) {
            Files.deleteIfExists(inbox);
            throw new IllegalArgumentException("companion_actor_inbox_invalid");
        }
        Path processing = inbox.resolveSibling(inbox.getFileName() +
            ".processing");
        if (Files.exists(processing, LinkOption.NOFOLLOW_LINKS))
            throw new IllegalArgumentException("companion_actor_inbox_busy");
        try {
            Files.move(inbox, processing, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException ignored) {
            Files.move(inbox, processing);
        }
        try {
            if (!Files.isRegularFile(processing, LinkOption.NOFOLLOW_LINKS) ||
                Files.size(processing) > MAX_BYTES)
                throw new IllegalArgumentException("companion_actor_inbox_invalid");
            long modifiedMs = Files.getLastModifiedTime(processing,
                LinkOption.NOFOLLOW_LINKS).toMillis();
            if (modifiedMs > nowMs + 5_000 ||
                nowMs - modifiedMs > MAX_AGE_MS)
                throw new IllegalArgumentException("companion_actor_inbox_stale");
            JsonObject envelope = JsonParser.parseString(Files.readString(
                processing, StandardCharsets.UTF_8)).getAsJsonObject();
            if (envelope.size() != 3 ||
                !SCHEMA.equals(envelope.get("schema").getAsString()))
                throw new IllegalArgumentException("companion_actor_inbox_invalid");
            String code = envelope.get("claim_code").getAsString();
            String endpointText = envelope.get("claim_endpoint").getAsString();
            if (!code.matches("^helix_companion_prepare_[A-Za-z0-9_-]{32}$"))
                throw new IllegalArgumentException("companion_actor_inbox_invalid");
            URI endpoint = URI.create(endpointText);
            if (!"http".equals(endpoint.getScheme()) ||
                !"127.0.0.1".equals(endpoint.getHost()) ||
                endpoint.getPort() < 1 || endpoint.getPort() > 65_535 ||
                !CLAIM_PATH.equals(endpoint.getPath()) ||
                endpoint.getRawUserInfo() != null ||
                endpoint.getRawQuery() != null ||
                endpoint.getRawFragment() != null)
                throw new IllegalArgumentException("companion_actor_inbox_invalid");
            return new Ticket(code, endpoint);
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("companion_actor_inbox_invalid",
                invalid);
        } finally {
            Files.deleteIfExists(processing);
        }
    }
}
