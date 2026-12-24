package com.casimirbot.helixcompanion.spike;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.text.Normalizer;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Logger;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.storage.LevelResource;

/** An owner-staged ticket can prepare one visible inert actor. Every callback
 * returns to the same server thread before touching world state. This pump
 * has no native effect-grant or movement/placement method. */
final class CompanionActorPreparationPump implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger(
        HelixCompanionSpikeMod.MOD_ID);
    private static final String STATUS_PATH =
        "/api/desktop/companion-actor/status";
    private static final int MAX_RESPONSE_BYTES = 16 * 1024;
    private final CompanionPreparedActorRegistry actors;
    private final HttpClient client = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(2))
        .followRedirects(HttpClient.Redirect.NEVER).build();
    private MinecraftServer server;
    private String statusCredential;
    private URI statusEndpoint;
    private boolean claimPending;
    private boolean statusPending;
    private long ticks;

    CompanionActorPreparationPump(CompanionPreparedActorRegistry actors) {
        this.actors = actors;
    }

    void tick(MinecraftServer current) {
        if (server != current) {
            server = current;
            statusCredential = null;
            statusEndpoint = null;
            claimPending = false;
            statusPending = false;
            ticks = 0;
        }
        if (++ticks % 20 != 0) return;
        if (statusCredential != null) {
            if (actors.inspect() == null) {
                statusCredential = null;
                statusEndpoint = null;
            } else if (!statusPending) publishStatus(current);
            return;
        }
        if (claimPending || actors.inspect() != null || SpikePassageLive.reserved()) return;
        CompanionActorPreparationInbox.Ticket ticket;
        try {
            ticket = CompanionActorPreparationInbox.consumeDefault(
                System.currentTimeMillis());
        } catch (Exception rejected) {
            LOG.warning("Companion actor preparation inbox rejected. " +
                "No actor or world effect was started.");
            return;
        }
        if (ticket == null) return;
        claimPending = true;
        HttpRequest request = HttpRequest.newBuilder(ticket.claimEndpoint())
            .timeout(Duration.ofSeconds(5))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString("{\"claim_code\":\"" +
                ticket.claimCode() + "\"}", StandardCharsets.UTF_8)).build();
        client.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream())
            .thenApply(CompanionActorPreparationPump::bounded)
            .whenComplete((response, error) -> current.execute(() -> {
                if (server != current) return;
                claimPending = false;
                if (error != null || response == null ||
                    response.statusCode() != 200) {
                    LOG.warning("Companion actor claim was not confirmed. " +
                        "The one-use ticket will not be retried.");
                    return;
                }
                try {
                    Claim claim = Claim.parse(response.body());
                    prepare(current, claim, ticket.claimEndpoint());
                    publishStatus(current);
                } catch (RuntimeException invalid) {
                    LOG.warning("Companion actor preparation failed a local " +
                        "identity, world, or spawn check. No effect began.");
                }
            }));
    }

    private void prepare(MinecraftServer current, Claim claim,
        URI claimEndpoint) {
        if (server != current || actors.inspect() != null || SpikePassageLive.reserved() ||
            System.currentTimeMillis() >= claim.expiresAtMs())
            throw new IllegalStateException("companion_actor_claim_stale");
        Source source = Source.read(current);
        JsonObject scope = claim.scope();
        String room = text(scope, "hosted_room_ref");
        String world = text(scope, "world_ref");
        String playerRef = text(scope, "owner_player_ref");
        if (!source.roomId().equals(room) ||
            !source.worldId().equals(world))
            throw new IllegalStateException("companion_actor_source_mismatch");
        ServerPlayer owner = null;
        for (ServerPlayer candidate : current.getPlayerList().getPlayers()) {
            if (CompanionObservedPlayerRef.matches(playerRef, room,
                source.sourceId(), world, candidate.getUUID())) {
                if (owner != null) throw new IllegalStateException(
                    "companion_actor_owner_ambiguous");
                owner = candidate;
            }
        }
        if (owner == null) throw new IllegalStateException(
            "companion_actor_owner_missing");
        ServerLevel level = (ServerLevel) owner.level();
        BlockPos center = block(scope.getAsJsonObject("center"));
        JsonObject box = scope.getAsJsonObject("protected_box");
        BlockPos protectedMin = block(box.getAsJsonObject("min"));
        BlockPos protectedMax = block(box.getAsJsonObject("max"));
        int radius = scope.get("maximum_radius_blocks").getAsInt();
        if (radius < 1 || radius > 16) throw new IllegalStateException(
            "companion_actor_radius_invalid");
        long remainingMs = claim.expiresAtMs() - System.currentTimeMillis();
        long remainingTicks = Math.min(72_000, remainingMs / 50);
        if (remainingTicks < 1) throw new IllegalStateException(
            "companion_actor_claim_stale");
        for (int distance = 1; distance <= radius; distance++) {
            for (int dx = -distance; dx <= distance; dx++) {
                for (int dz = -distance; dz <= distance; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != distance ||
                        (long) dx * dx + (long) dz * dz >
                            (long) radius * radius) continue;
                    for (int dy : new int[]{0, 1, -1, 2, -2}) {
                        BlockPos spawn = center.offset(dx, dy, dz);
                        CompanionPreparedActorRegistry.Reviewed reviewed =
                            new CompanionPreparedActorRegistry.Reviewed(
                                claim.taskRef(), text(scope, "objective_ref"),
                                claim.reviewRef(), text(scope, "companion_ref"),
                                text(scope, "incarnation_ref"), owner.getUUID(),
                                room, source.sourceId(), world, playerRef,
                                current.getWorldData().getLevelName(),
                                level.dimension().location().toString(),
                                center, spawn, protectedMin, protectedMax,
                                radius,
                                scope.get("maximum_placements").getAsInt(),
                                level.getGameTime() + remainingTicks);
                        try {
                            actors.prepare(level, owner, reviewed);
                            statusCredential = claim.statusCredential();
                            statusEndpoint = URI.create(claimEndpoint.getScheme() +
                                "://" + claimEndpoint.getHost() + ":" +
                                claimEndpoint.getPort() + STATUS_PATH);
                            LOG.info("Reviewed inert companion actor prepared. " +
                                "F10 dismisses it locally.");
                            return;
                        } catch (IllegalArgumentException blocked) {
                            // Try another loaded, supported position within
                            // the same exact reviewed radius. Never load chunks.
                        }
                    }
                }
            }
        }
        throw new IllegalStateException("companion_actor_no_safe_spawn");
    }

    private void publishStatus(MinecraftServer current) {
        CompanionPreparedActorRegistry.Snapshot actor = actors.inspect();
        if (server != current || actor == null || statusPending ||
            statusCredential == null || statusEndpoint == null) return;
        JsonObject body = statusBody(actor, true);
        HttpRequest request = HttpRequest.newBuilder(statusEndpoint)
            .timeout(Duration.ofSeconds(3))
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer " + statusCredential)
            .POST(HttpRequest.BodyPublishers.ofString(body.toString(),
                StandardCharsets.UTF_8)).build();
        statusPending = true;
        client.sendAsync(request, HttpResponse.BodyHandlers.discarding())
            .whenComplete((response, error) -> current.execute(() -> {
                if (server != current) return;
                statusPending = false;
                if (error == null && response != null &&
                    response.statusCode() == 200) return;
                // A denied or uncertain status cannot underpin a grant.
                actors.clear(current);
                statusCredential = null;
                statusEndpoint = null;
                LOG.warning("Companion actor status was not confirmed; " +
                    "the inert actor was dismissed.");
            }));
    }

    /** F10 stops the actor on the server thread before any network work.
     * An actor with owner kit remains inert for local recovery. The terminal
     * report invalidates the EXE's last fresh active sample. */
    boolean dismissForOwner(ServerPlayer owner) {
        CompanionPreparedActorRegistry.Snapshot actor = actors.inspect();
        if (actor == null || !actor.ownerId().equals(owner.getUUID()) ||
            !actors.clearForOwner(owner)) return false;
        if (statusCredential != null && statusEndpoint != null) {
            HttpRequest request = HttpRequest.newBuilder(statusEndpoint)
                .timeout(Duration.ofSeconds(3))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + statusCredential)
                .POST(HttpRequest.BodyPublishers.ofString(
                    statusBody(actor, false).toString(),
                    StandardCharsets.UTF_8)).build();
            client.sendAsync(request, HttpResponse.BodyHandlers.discarding());
        }
        statusCredential = null;
        statusEndpoint = null;
        return true;
    }

    private static JsonObject statusBody(
        CompanionPreparedActorRegistry.Snapshot actor, boolean active) {
        JsonObject body = new JsonObject();
        body.addProperty("actorId", actor.actorId().toString());
        body.addProperty("companionId", actor.companionId());
        body.addProperty("incarnationId", actor.incarnationId());
        body.addProperty("ownerPlayerRef", actor.ownerPlayerRef());
        body.addProperty("worldId", actor.worldId());
        body.addProperty("active", active);
        body.addProperty("manualOverride", false);
        JsonObject position = new JsonObject();
        position.addProperty("x", actor.position().getX());
        position.addProperty("y", actor.position().getY());
        position.addProperty("z", actor.position().getZ());
        body.add("position", position);
        body.addProperty("leaseExpiresAtMs", actor.expiresAtMs());
        body.addProperty("observedAtMs", System.currentTimeMillis());
        return body;
    }

    void stop(MinecraftServer current) {
        if (server != current) return;
        server = null;
        statusCredential = null;
        statusEndpoint = null;
        claimPending = false;
        statusPending = false;
    }

    @Override public void close() { client.shutdownNow(); }

    private record Reply(int statusCode, String body) {}

    private static Reply bounded(HttpResponse<InputStream> response) {
        try (InputStream stream = response.body()) {
            byte[] bytes = stream.readNBytes(MAX_RESPONSE_BYTES + 1);
            if (bytes.length > MAX_RESPONSE_BYTES)
                throw new IllegalStateException("companion_actor_reply_too_large");
            return new Reply(response.statusCode(),
                new String(bytes, StandardCharsets.UTF_8));
        } catch (Exception error) {
            throw new IllegalStateException(
                "companion_actor_reply_unavailable", error);
        }
    }

    record Claim(String taskRef, String reviewRef,
        String statusCredential, long expiresAtMs, JsonObject scope) {
        static Claim parse(String body) {
            JsonObject root = JsonParser.parseString(body).getAsJsonObject();
            JsonObject scope = root.getAsJsonObject("scope");
            String credential = text(root, "status_credential");
            if (!root.get("ok").getAsBoolean() ||
                !"companion_mission".equals(text(scope, "branch")) ||
                !credential.matches("^helix_companion_actor_[A-Za-z0-9_-]{43}$"))
                throw new IllegalArgumentException("companion_actor_reply_invalid");
            return new Claim(text(root, "task_ref"),
                text(root, "review_ref"), credential,
                root.get("expires_at_ms").getAsLong(), scope);
        }
    }

    /** Shared with native install so actor preparation and installation use
     * the same selected-world/source derivation. */
    record Source(String roomId, String sourceId, String worldId) {
        static String integratedWorldId(MinecraftServer server) throws java.security.NoSuchAlgorithmException {
            String canonical = Normalizer.normalize(server.getWorldPath(
                LevelResource.ROOT).toAbsolutePath().normalize()
                .toString().replace('\\', '/').replaceFirst("/+$", "")
                .toLowerCase(Locale.ROOT), Normalizer.Form.NFC);
            String hash = HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(
                    canonical.getBytes(StandardCharsets.UTF_8)));
            return "minecraft:integrated-path-sha256:" + hash;
        }

        static Source read(MinecraftServer server) {
            return read(server, null);
        }

        static Source read(MinecraftServer server, String reviewedRoom) {
            Path config = FabricLoader.getInstance().getConfigDir()
                .resolve("helix-fabric-sensor.json");
            try {
                if (!Files.isRegularFile(config, LinkOption.NOFOLLOW_LINKS) ||
                    Files.size(config) > 64 * 1024)
                    throw new IllegalStateException("companion_actor_source_missing");
                JsonObject root = JsonParser.parseString(Files.readString(
                    config, StandardCharsets.UTF_8)).getAsJsonObject();
                if (reviewedRoom != null) {
                    JsonObject local = root.getAsJsonObject("local_source");
                    if (local != null && reviewedRoom.equals(text(local, "room_id"))) root = local;
                    if (!reviewedRoom.equals(text(root, "room_id")))
                        throw new IllegalStateException("companion_actor_room_mismatch");
                }
                String worldId = text(root, "world_id");
                if (!worldId.equals(integratedWorldId(server)))
                    throw new IllegalStateException("companion_actor_world_mismatch");
                return new Source(text(root, "room_id"),
                    text(root, "source_id"), worldId);
            } catch (Exception unavailable) {
                throw new IllegalStateException(
                    "companion_actor_source_unavailable", unavailable);
            }
        }
    }

    private static String text(JsonObject object, String key) {
        String value = object.get(key).getAsString();
        if (value.isBlank() || value.length() > 256)
            throw new IllegalArgumentException("companion_actor_field_invalid");
        return value;
    }

    private static BlockPos block(JsonObject object) {
        return new BlockPos(object.get("x").getAsInt(),
            object.get("y").getAsInt(), object.get("z").getAsInt());
    }
}
