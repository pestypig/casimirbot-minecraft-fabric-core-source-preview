package com.casimirbot.helixcompanion.spike;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.logging.Logger;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

/** Consumes the owner-staged resident ticket on the game server thread,
 * claims its reviewed scope locally, and publishes the inert actor's current
 * identity. A claim or status response never grants a movement lease. */
final class CompanionResidentActorPreparationPump implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger(
        HelixCompanionSpikeMod.MOD_ID);
    private static final Set<String> ROOT_FIELDS = Set.of("ok", "scope",
        "status_credential", "status_endpoint");
    private static final Set<String> SCOPE_FIELDS = Set.of("session_id",
        "review_id", "world_id", "world_name", "dimension_id",
        "companion_id", "incarnation_id", "owner_uuid",
        "hosted_room_ref", "local_room_ref", "source_id",
        "owner_player_ref", "spawn", "protected_box", "capabilities",
        "expires_at");
    private static final Set<String> POSITION_FIELDS = Set.of("x", "y", "z");
    private static final Set<String> CAPABILITIES = Set.of("follow",
        "navigate", "inventory", "receive_items", "return_items",
        "native_place", "command_build");
    private final CompanionResidentPreparedActorRegistry actors;
    private final HttpClient client = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(2))
        .followRedirects(HttpClient.Redirect.NEVER).build();
    private MinecraftServer server;
    private URI statusEndpoint;
    private String statusCredential;
    private boolean claimPending;
    private boolean statusPending;
    private long ticks;
    private long generation;

    CompanionResidentActorPreparationPump(
        CompanionResidentPreparedActorRegistry actors) {
        this.actors = actors;
    }

    void tick(MinecraftServer current) {
        if (!current.isSameThread())
            throw new IllegalStateException("resident_actor_wrong_thread");
        if (server != current) {
            generation++;
            server = current;
            statusEndpoint = null;
            statusCredential = null;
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
        if (claimPending || actors.inspect() != null ||
            HelixCompanionSpikeMod.preparedActors().inspect() != null) return;
        CompanionResidentActorPreparationInbox.Ticket ticket;
        try { ticket = CompanionResidentActorPreparationInbox.consumeDefault(
            System.currentTimeMillis()); }
        catch (Exception rejected) {
            LOG.warning("Resident actor preparation ticket rejected. " +
                "No actor or effect started.");
            return;
        }
        if (ticket == null) return;
        CompanionActorPreparationPump.Source source;
        ServerPlayer owner;
        BlockPos spawn;
        try {
            source = CompanionActorPreparationPump.Source.read(current);
            if (current.getPlayerList().getPlayers().size() != 1)
                throw new IllegalStateException("resident_actor_owner_ambiguous");
            owner = current.getPlayerList().getPlayers().get(0);
            spawn = chooseSpawn((ServerLevel) owner.level(), owner, ticket);
        } catch (RuntimeException unavailable) {
            LOG.warning("Resident actor claim has no unique current owner, " +
                "admitted source, or safe nearby spawn. No effect started.");
            return;
        }
        JsonObject nativeFacts = new JsonObject();
        nativeFacts.addProperty("source_id", source.sourceId());
        nativeFacts.addProperty("world_id", source.worldId());
        nativeFacts.addProperty("world_name",
            current.getWorldData().getLevelName());
        nativeFacts.addProperty("dimension_id",
            owner.level().dimension().location().toString());
        nativeFacts.addProperty("owner_uuid", owner.getUUID().toString());
        JsonObject spawnPoint = new JsonObject();
        spawnPoint.addProperty("x", spawn.getX());
        spawnPoint.addProperty("y", spawn.getY());
        spawnPoint.addProperty("z", spawn.getZ());
        nativeFacts.add("spawn", spawnPoint);
        JsonObject claim = new JsonObject();
        claim.addProperty("claim_code", ticket.claimCode());
        claim.add("native", nativeFacts);
        claimPending = true;
        long claimGeneration = generation;
        HttpRequest request = HttpRequest.newBuilder(ticket.endpoint())
            .timeout(Duration.ofSeconds(5))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(
                claim.toString(),
                StandardCharsets.UTF_8)).build();
        client.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream())
            .thenApply(CompanionResidentActorPreparationPump::bounded)
            .whenComplete((response, failure) -> current.execute(() -> {
                if (server != current || generation != claimGeneration) return;
                claimPending = false;
                if (failure != null || response == null ||
                    response.statusCode() != 200) {
                    LOG.warning("Resident actor claim unavailable; " +
                        "the one-use ticket will not be retried.");
                    return;
                }
                try {
                    admitAndPrepare(current, ticket, spawn, response.body());
                    publishStatus(current);
                } catch (RuntimeException rejected) {
                    LOG.warning("Resident actor failed a current source, " +
                        "owner, or spawn check. No native effect started.");
                }
            }));
    }

    static BlockPos chooseSpawn(ServerLevel level,
        ServerPlayer owner, CompanionResidentActorPreparationInbox.Ticket ticket) {
        BlockPos origin = owner.blockPosition();
        int[] heights = {0, 1, -1, 2, -2};
        for (int radius = 2; radius <= 12; radius++) {
            for (int dx = -radius; dx <= radius; dx++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != radius)
                        continue;
                    for (int dy : heights) {
                        BlockPos point = origin.offset(dx, dy, dz);
                        if (insideProtected(point, ticket) ||
                            !level.getWorldBorder().isWithinBounds(point) ||
                            !level.hasChunkAt(point) ||
                            !level.hasChunkAt(point.above()) ||
                            !level.hasChunkAt(point.below()) ||
                            !level.getBlockState(point).isAir() ||
                            !level.getBlockState(point.above()).isAir() ||
                            !level.getFluidState(point).isEmpty() ||
                            !level.getFluidState(point.above()).isEmpty() ||
                            !level.getBlockState(point.below()).isFaceSturdy(
                                level, point.below(), Direction.UP)) continue;
                        return point;
                    }
                }
            }
        }
        throw new IllegalStateException("resident_actor_safe_spawn_unavailable");
    }

    private static boolean insideProtected(BlockPos point,
        CompanionResidentActorPreparationInbox.Ticket ticket) {
        return point.getX() >= (long) ticket.protectedMin().getX() - 1 &&
            point.getX() <= (long) ticket.protectedMax().getX() + 1 &&
            point.getY() >= (long) ticket.protectedMin().getY() - 1 &&
            point.getY() <= (long) ticket.protectedMax().getY() + 1 &&
            point.getZ() >= (long) ticket.protectedMin().getZ() - 1 &&
            point.getZ() <= (long) ticket.protectedMax().getZ() + 1;
    }

    private void admitAndPrepare(MinecraftServer current,
        CompanionResidentActorPreparationInbox.Ticket ticket,
        BlockPos expectedSpawn, String body) {
        long now = System.currentTimeMillis();
        if (now >= ticket.expiresAtMs() || actors.inspect() != null ||
            HelixCompanionSpikeMod.preparedActors().inspect() != null ||
            body == null || body.length() > 16_384)
            throw new IllegalStateException("resident_actor_claim_stale");
        JsonObject root = JsonParser.parseString(body).getAsJsonObject();
        if (!root.keySet().equals(ROOT_FIELDS) ||
            !root.get("ok").getAsBoolean())
            throw new IllegalArgumentException("resident_actor_claim_invalid");
        JsonObject scope = root.getAsJsonObject("scope");
        if (scope == null || !scope.keySet().equals(SCOPE_FIELDS))
            throw new IllegalArgumentException("resident_actor_claim_invalid");
        String credential = text(root, "status_credential");
        if (!credential.matches(
            "^helix_companion_resident_actor_[A-Za-z0-9_-]{43}$"))
            throw new IllegalArgumentException("resident_actor_claim_invalid");
        URI endpoint = URI.create(text(root, "status_endpoint"));
        if (!"http".equals(endpoint.getScheme()) ||
            !"127.0.0.1".equals(endpoint.getHost()) ||
            endpoint.getPort() != ticket.endpoint().getPort() ||
            !"/api/desktop/companion-resident/actor/status".equals(
                endpoint.getPath()) || endpoint.getRawUserInfo() != null ||
            endpoint.getRawQuery() != null ||
            endpoint.getRawFragment() != null)
            throw new IllegalArgumentException("resident_actor_claim_invalid");
        CompanionActorPreparationPump.Source source =
            CompanionActorPreparationPump.Source.read(current);
        String worldId = text(scope, "world_id");
        String roomId = text(scope, "hosted_room_ref");
        String sourceId = text(scope, "source_id");
        if (!source.worldId().equals(worldId) ||
            !source.roomId().equals(roomId) ||
            !source.sourceId().equals(sourceId))
            throw new IllegalStateException("resident_actor_source_changed");
        UUID ownerId = UUID.fromString(text(scope, "owner_uuid"));
        ServerPlayer owner = current.getPlayerList().getPlayer(ownerId);
        if (owner == null || !CompanionObservedPlayerRef.matches(
            text(scope, "owner_player_ref"), roomId, sourceId,
            worldId, ownerId))
            throw new IllegalStateException("resident_actor_owner_changed");
        ServerLevel level = (ServerLevel) owner.level();
        if (!position(scope, "spawn").equals(expectedSpawn))
            throw new IllegalStateException("resident_actor_spawn_changed");
        JsonObject box = scope.getAsJsonObject("protected_box");
        if (box == null || !box.keySet().equals(Set.of("min", "max")))
            throw new IllegalArgumentException("resident_actor_box_invalid");
        JsonArray array = scope.getAsJsonArray("capabilities");
        if (array == null || array.isEmpty() || array.size() > 7)
            throw new IllegalArgumentException("resident_actor_capabilities_invalid");
        Set<String> capabilities = new HashSet<>();
        array.forEach(item -> capabilities.add(item.getAsString()));
        if (capabilities.size() != array.size() ||
            !CAPABILITIES.containsAll(capabilities))
            throw new IllegalArgumentException("resident_actor_capabilities_invalid");
        long expiry = Instant.parse(text(scope, "expires_at"))
            .toEpochMilli();
        var reviewed = new CompanionResidentPreparedActorRegistry.Reviewed(
            UUID.fromString(text(scope, "session_id")).toString(),
            text(scope, "review_id"), worldId,
            text(scope, "world_name"), text(scope, "dimension_id"),
            text(scope, "companion_id"), text(scope, "incarnation_id"),
            roomId, text(scope, "local_room_ref"), sourceId,
            text(scope, "owner_player_ref"), ownerId,
            position(scope, "spawn"), position(box, "min"),
            position(box, "max"), capabilities, expiry);
        actors.prepare(level, owner, reviewed);
        statusCredential = credential;
        statusEndpoint = endpoint;
        LOG.info("Reviewed resident companion prepared inert; " +
            "owner F10 can dismiss it locally.");
    }

    private void publishStatus(MinecraftServer current) {
        var snapshot = actors.inspect();
        if (server != current || snapshot == null || statusPending ||
            statusCredential == null || statusEndpoint == null) return;
        JsonObject body = statusBody(snapshot, true,
            actors.ownerForInstall(snapshot), actors.actorForInstall(snapshot));
        HttpRequest request = HttpRequest.newBuilder(statusEndpoint)
            .timeout(Duration.ofSeconds(3))
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer " + statusCredential)
            .POST(HttpRequest.BodyPublishers.ofString(body.toString(),
                StandardCharsets.UTF_8)).build();
        statusPending = true;
        long reportGeneration = generation;
        client.sendAsync(request, HttpResponse.BodyHandlers.discarding())
            .whenComplete((response, failure) -> current.execute(() -> {
                if (server != current || generation != reportGeneration) return;
                statusPending = false;
                if (failure == null && response != null &&
                    response.statusCode() == 200) return;
                HelixCompanionSpikeMod.residentSessions().clear(current);
                actors.clear(current);
                statusCredential = null;
                statusEndpoint = null;
                LOG.warning("Resident actor status lost; native session held.");
            }));
    }

    boolean dismissForOwner(ServerPlayer owner) {
        var snapshot = actors.inspect();
        if (snapshot == null) {
            // During the claim there is no actor UUID to compare yet. In the
            // selected integrated world the sole connected player can still
            // cancel the pending Start locally before its reply arrives.
            if (!claimPending || server != owner.getServer() ||
                server.getPlayerList().getPlayers().size() != 1 ||
                server.getPlayerList().getPlayers().get(0) != owner)
                return false;
            generation++;
            claimPending = false;
            return true;
        }
        if (!snapshot.ownerId().equals(owner.getUUID()) ||
            !actors.clearForOwner(owner)) return false;
        generation++;
        statusPending = false;
        if (statusCredential != null && statusEndpoint != null) {
            HttpRequest request = HttpRequest.newBuilder(statusEndpoint)
                .timeout(Duration.ofSeconds(3))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + statusCredential)
                .POST(HttpRequest.BodyPublishers.ofString(
                    statusBody(snapshot, false, owner, null).toString(),
                    StandardCharsets.UTF_8)).build();
            client.sendAsync(request, HttpResponse.BodyHandlers.discarding());
        }
        statusCredential = null;
        statusEndpoint = null;
        return true;
    }

    static JsonObject statusBody(
        CompanionResidentPreparedActorRegistry.Snapshot snapshot,
        boolean active, ServerPlayer owner, SpikeCompanionEntity actor) {
        boolean ownerSafe = active && owner != null && owner.isAlive() &&
            snapshot.ownerId().equals(owner.getUUID()) &&
            !owner.isSpectator() && owner.level() instanceof ServerLevel level &&
            level.hasChunkAt(owner.blockPosition());
        JsonObject body = new JsonObject();
        body.addProperty("session_id", snapshot.sessionId());
        body.addProperty("review_id", snapshot.reviewId());
        body.addProperty("world_id", snapshot.worldId());
        body.addProperty("incarnation_id", snapshot.incarnationId());
        body.addProperty("owner_uuid", snapshot.ownerId().toString());
        body.addProperty("actor_uuid", snapshot.actorId().toString());
        JsonObject actorPosition = new JsonObject();
        actorPosition.addProperty("x", snapshot.position().getX());
        actorPosition.addProperty("y", snapshot.position().getY());
        actorPosition.addProperty("z", snapshot.position().getZ());
        body.add("actor_position", actorPosition);
        if (owner != null) {
            JsonObject ownerPosition = new JsonObject();
            ownerPosition.addProperty("x", owner.blockPosition().getX());
            ownerPosition.addProperty("y", owner.blockPosition().getY());
            ownerPosition.addProperty("z", owner.blockPosition().getZ());
            body.add("owner_position", ownerPosition);
        } else {
            body.add("owner_position", com.google.gson.JsonNull.INSTANCE);
        }
        body.addProperty("active", active);
        body.addProperty("owner_safe", ownerSafe);
        if (active && actor != null &&
            snapshot.actorId().equals(actor.getUUID())) {
            var counts = new TreeMap<String, Integer>();
            var inventory = actor.canonicalInventory();
            for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
                var stack = inventory.getItem(slot);
                if (stack.isEmpty()) continue;
                String item = BuiltInRegistries.ITEM.getKey(stack.getItem())
                    .toString();
                counts.merge(item, stack.getCount(), Integer::sum);
            }
            JsonObject measured = new JsonObject();
            counts.forEach(measured::addProperty);
            body.add("actor_inventory", measured);
        } else body.add("actor_inventory", com.google.gson.JsonNull.INSTANCE);
        body.addProperty("observed_at_ms", System.currentTimeMillis());
        return body;
    }

    void stop(MinecraftServer current) {
        if (server != current) return;
        generation++;
        server = null;
        statusCredential = null;
        statusEndpoint = null;
        claimPending = false;
        statusPending = false;
    }

    private static BlockPos position(JsonObject parent, String key) {
        JsonObject value = parent.getAsJsonObject(key);
        if (value == null || !value.keySet().equals(POSITION_FIELDS))
            throw new IllegalArgumentException("resident_actor_position_invalid");
        return new BlockPos(value.get("x").getAsInt(),
            value.get("y").getAsInt(), value.get("z").getAsInt());
    }

    private static String text(JsonObject object, String key) {
        if (!object.has(key) || !object.get(key).isJsonPrimitive() ||
            !object.getAsJsonPrimitive(key).isString())
            throw new IllegalArgumentException("resident_actor_field_invalid");
        String value = object.get(key).getAsString();
        if (value.isBlank() || value.length() > 256)
            throw new IllegalArgumentException("resident_actor_field_invalid");
        return value;
    }

    private static Reply bounded(HttpResponse<InputStream> response) {
        try (InputStream stream = response.body()) {
            byte[] bytes = stream.readNBytes(16_385);
            if (bytes.length > 16_384)
                throw new IllegalStateException("resident_actor_reply_too_large");
            return new Reply(response.statusCode(),
                new String(bytes, StandardCharsets.UTF_8));
        } catch (IOException unavailable) {
            throw new IllegalStateException("resident_actor_reply_unavailable",
                unavailable);
        }
    }

    private record Reply(int statusCode, String body) {}

    @Override public void close() { client.shutdownNow(); }
}
