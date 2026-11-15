package com.casimirbot.helixcompanion.spike;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.UUID;
import java.util.Set;
import net.fabricmc.loader.api.FabricLoader;

/** Consumes one local native-install claim before any network attempt. The
 * claim response must still pass exact grant and live-world admission. */
final class CompanionNativeInstallInbox {
    static final String FILE_NAME = "helix-fabric-companion.install-inbox";
    private static final String SCHEMA =
        "casimirbot.companion_native_install.v1";
    private static final String CLAIM_PATH =
        "/api/desktop/companion-bridge";
    private static final long MAX_BYTES = 2048L;
    private static final long MAX_AGE_MS = 240_000L;
    private static final Set<String> CLAIM_BINDING_FIELDS = Set.of(
        "grant_id", "native_owner_grant_id", "source_binding_id",
        "player_release_codex_id", "player_release_responses_id",
        "responses_budget_ceiling_micros");

    record ClaimBinding(String grantId, String nativeOwnerGrantId,
        String sourceBindingId, String codexReleaseId,
        String responsesReleaseId, long responsesBudgetCeilingMicros) {}

    record Ticket(String claimCode, URI claimEndpoint,
        String expectedWorldId, UUID expectedActorId,
        ClaimBinding claimBinding) {
        boolean matchesPrepared(CompanionPreparedActorRegistry.Snapshot actor) {
            return actor != null && expectedWorldId.equals(actor.worldId()) &&
                expectedActorId.equals(actor.actorId());
        }
    }

    private CompanionNativeInstallInbox() {}

    static Ticket consumeDefault(long nowMs,
        CompanionPreparedActorRegistry.Snapshot prepared) throws IOException {
        return consume(FabricLoader.getInstance().getConfigDir()
            .resolve(FILE_NAME), nowMs, prepared);
    }

    static Ticket consume(Path inbox, long nowMs,
        CompanionPreparedActorRegistry.Snapshot prepared) throws IOException {
        if (!Files.exists(inbox, LinkOption.NOFOLLOW_LINKS)) return null;
        if (!Files.isRegularFile(inbox, LinkOption.NOFOLLOW_LINKS)) {
            Files.deleteIfExists(inbox);
            throw new IllegalArgumentException("companion_install_inbox_invalid");
        }
        Path processing = inbox.resolveSibling(inbox.getFileName() +
            ".processing");
        if (Files.exists(processing, LinkOption.NOFOLLOW_LINKS))
            throw new IllegalArgumentException("companion_install_inbox_busy");
        try {
            Files.move(inbox, processing, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException ignored) {
            Files.move(inbox, processing);
        }
        try {
            if (!Files.isRegularFile(processing, LinkOption.NOFOLLOW_LINKS) ||
                Files.size(processing) > MAX_BYTES)
                throw new IllegalArgumentException("companion_install_inbox_invalid");
            long modifiedMs = Files.getLastModifiedTime(processing,
                LinkOption.NOFOLLOW_LINKS).toMillis();
            if (modifiedMs > nowMs + 5_000 ||
                nowMs - modifiedMs > MAX_AGE_MS)
                throw new IllegalArgumentException("companion_install_inbox_stale");
            JsonObject envelope = JsonParser.parseString(Files.readString(
                processing, StandardCharsets.UTF_8)).getAsJsonObject();
            if (envelope.size() != 6 ||
                !SCHEMA.equals(envelope.get("schema").getAsString()))
                throw new IllegalArgumentException("companion_install_inbox_invalid");
            String code = envelope.get("claim_code").getAsString();
            if (!code.matches("^helix_companion_claim_[A-Za-z0-9_-]{32}$"))
                throw new IllegalArgumentException("companion_install_inbox_invalid");
            URI endpoint = URI.create(
                envelope.get("claim_endpoint").getAsString());
            if (!"http".equals(endpoint.getScheme()) ||
                !"127.0.0.1".equals(endpoint.getHost()) ||
                endpoint.getPort() < 1 || endpoint.getPort() > 65_535 ||
                !CLAIM_PATH.equals(endpoint.getPath()) ||
                endpoint.getRawUserInfo() != null ||
                endpoint.getRawQuery() != null ||
                endpoint.getRawFragment() != null)
                throw new IllegalArgumentException("companion_install_inbox_invalid");
            String worldId = envelope.get("expected_world_id").getAsString();
            if (!worldId.matches("^minecraft:integrated-path-sha256:[a-f0-9]{64}$"))
                throw new IllegalArgumentException("companion_install_inbox_invalid");
            String actorId = envelope.get("expected_actor_id").getAsString();
            if (!actorId.matches("^[a-f0-9]{8}-[a-f0-9]{4}-[1-8][a-f0-9]{3}-[89ab][a-f0-9]{3}-[a-f0-9]{12}$"))
                throw new IllegalArgumentException("companion_install_inbox_invalid");
            JsonObject binding = envelope.getAsJsonObject("claim_binding");
            if (binding == null ||
                !binding.keySet().equals(CLAIM_BINDING_FIELDS))
                throw new IllegalArgumentException("companion_install_inbox_invalid");
            long budget = binding.get("responses_budget_ceiling_micros")
                .getAsBigDecimal().longValueExact();
            if (budget < 1 || budget > 10_000_000)
                throw new IllegalArgumentException("companion_install_inbox_invalid");
            ClaimBinding claimBinding = new ClaimBinding(
                text(binding, "grant_id"),
                text(binding, "native_owner_grant_id"),
                text(binding, "source_binding_id"),
                text(binding, "player_release_codex_id"),
                text(binding, "player_release_responses_id"), budget);
            if (claimBinding.codexReleaseId().equals(
                claimBinding.responsesReleaseId()))
                throw new IllegalArgumentException("companion_install_inbox_invalid");
            Ticket ticket = new Ticket(code, endpoint, worldId,
                UUID.fromString(actorId), claimBinding);
            if (!ticket.matchesPrepared(prepared))
                throw new IllegalArgumentException("companion_install_actor_changed");
            return ticket;
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("companion_install_inbox_invalid",
                invalid);
        } finally {
            Files.deleteIfExists(processing);
        }
    }

    private static String text(JsonObject value, String key) {
        JsonPrimitive field = value.getAsJsonPrimitive(key);
        if (field == null || !field.isString())
            throw new IllegalArgumentException("companion_install_inbox_invalid");
        String text = field.getAsString();
        if (text.isBlank() || text.length() > 256)
            throw new IllegalArgumentException("companion_install_inbox_invalid");
        return text;
    }
}
