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
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Consumes the owner-staged resident ticket on the game server thread,
 * claims its reviewed scope locally, and publishes the inert actor's current
 * identity. A claim or status response never grants a movement lease. */
final class CompanionResidentActorPreparationPump implements AutoCloseable {
    private static final long MAX_CLAIM_WAIT_MS = 25_000;
    private static final long STATUS_TRANSPORT_RETRY_MS = 15_000;
    private static final int STATUS_CLOCK_PENDING = 425;
    private static final long STATUS_FRESHNESS_MS = 2_000;
    private static final Logger LOG = LoggerFactory.getLogger(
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
        "craft", "equip", "mine", "native_place", "command_build", "defend",
        "organic_excursion", "chest_transfer");
    private final CompanionResidentPreparedActorRegistry actors;
    private final CompanionResidentNativeInstallService nativeInstall;
    private final HttpClient client = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(2))
        .followRedirects(HttpClient.Redirect.NEVER).build();
    private MinecraftServer server;
    private URI statusEndpoint;
    private String statusCredential;
    private boolean placementReceiptsSupported;
    private boolean craftReceiptsSupported;
    private boolean miningReceiptsSupported;
    private boolean equipReceiptsSupported;
    private boolean handoffReceiptsSupported;
    private boolean claimPending;
    private UUID pendingRecoveryActorId;
    private boolean statusPending;
    private boolean statusSuspended;
    private Long statusTransportLostAt;
    private long ticks;
    private long generation;

    CompanionResidentActorPreparationPump(
        CompanionResidentPreparedActorRegistry actors,
        CompanionResidentNativeInstallService nativeInstall) {
        this.actors = actors;
        this.nativeInstall = nativeInstall;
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
            pendingRecoveryActorId = null;
            statusPending = false;
            statusSuspended = false;
            statusTransportLostAt = null;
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
        if (claimPending || HelixCompanionSpikeMod.preparedActors().inspect() != null) return;
        var retained = actors.inspect();
        CompanionResidentActorPreparationInbox.Ticket ticket;
        try { ticket = CompanionResidentActorPreparationInbox.consumeDefault(
            System.currentTimeMillis()); }
        catch (Exception rejected) {
            LOG.warn("Resident actor preparation ticket rejected. " +
                "No actor or effect started.");
            return;
        }
        if (ticket == null) return;
        LOG.info("Resident actor preparation ticket consumed.");
        CompanionActorPreparationPump.Source source;
        ServerPlayer owner;
        BlockPos spawn;
        try {
            source = CompanionActorPreparationPump.Source.read(current);
            if (current.getPlayerList().getPlayers().size() != 1)
                throw new IllegalStateException("resident_actor_owner_ambiguous");
            owner = current.getPlayerList().getPlayers().get(0);
        } catch (RuntimeException unavailable) {
            LOG.warn("Resident actor preparation could not read the admitted " +
                "source and sole connected owner.");
            return;
        }
        UUID recoveryActorId = ticket.recoveryActorId() != null
            ? ticket.recoveryActorId() : retained == null ? null : retained.actorId();
        try {
            ServerLevel level = (ServerLevel) owner.level();
            spawn = recoveryActorId == null ? chooseSpawn(level, owner, ticket)
                : actors.retainedPosition(level, owner, recoveryActorId);
        } catch (IllegalStateException unavailable) {
            LOG.warn(recoveryActorId == null
                ? "Resident actor preparation found no safe nearby spawn."
                : "The reviewed resident actor is unavailable in the loaded world. Recovery remains held.");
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
        if (recoveryActorId != null)
            nativeFacts.addProperty("retained_actor_uuid", recoveryActorId.toString());
        JsonObject spawnPoint = new JsonObject();
        spawnPoint.addProperty("x", spawn.getX());
        spawnPoint.addProperty("y", spawn.getY());
        spawnPoint.addProperty("z", spawn.getZ());
        nativeFacts.add("spawn", spawnPoint);
        JsonObject claim = new JsonObject();
        claim.addProperty("claim_code", ticket.claimCode());
        claim.add("native", nativeFacts);
        long remainingMs = ticket.expiresAtMs() - System.currentTimeMillis();
        if (remainingMs <= 0) {
            LOG.warn("Resident actor ticket expired before the claim could be sent.");
            return;
        }
        claimPending = true;
        pendingRecoveryActorId = recoveryActorId;
        long claimGeneration = generation;
        long claimStartedNanos = System.nanoTime();
        HttpRequest request = HttpRequest.newBuilder(ticket.endpoint())
            .timeout(Duration.ofMillis(Math.min(remainingMs, MAX_CLAIM_WAIT_MS)))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(
                claim.toString(),
                StandardCharsets.UTF_8)).build();
        client.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream())
            .thenApply(CompanionResidentActorPreparationPump::bounded)
            .whenComplete((response, failure) -> current.execute(() -> {
                if (server != current || generation != claimGeneration) return;
                claimPending = false;
                pendingRecoveryActorId = null;
                if (failure != null || response == null ||
                    response.statusCode() != 200) {
                    Throwable cause = failure instanceof CompletionException
                        ? failure.getCause() : failure;
                    String outcome = cause instanceof HttpTimeoutException
                        ? "timeout" : response == null
                            ? "transport_error" : "http_" + response.statusCode();
                    LOG.warn("Resident actor claim failed after {} ms ({}).",
                        TimeUnit.NANOSECONDS.toMillis(
                            System.nanoTime() - claimStartedNanos), outcome);
                    return;
                }
                try {
                    admitAndPrepare(current, ticket, spawn, recoveryActorId, response.body());
                    placementReceiptsSupported = response.placementReceiptsSupported();
                    craftReceiptsSupported = response.craftReceiptsSupported();
                    miningReceiptsSupported = response.miningReceiptsSupported();
                    equipReceiptsSupported = response.equipReceiptsSupported();
                    handoffReceiptsSupported = response.handoffReceiptsSupported();
                    publishStatus(current);
                } catch (RuntimeException rejected) {
                    LOG.warn("Resident actor failed a current source, " +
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
        BlockPos expectedSpawn, UUID expectedActorId, String body) {
        long now = System.currentTimeMillis();
        if (now >= ticket.expiresAtMs() ||
            HelixCompanionSpikeMod.preparedActors().inspect() != null ||
            body == null || body.length() > 16_384)
            throw new IllegalStateException("resident_actor_claim_stale");
        JsonObject root = JsonParser.parseString(body).getAsJsonObject();
        if (!root.keySet().equals(ROOT_FIELDS) ||
            !root.get("ok").getAsBoolean())
            throw new IllegalArgumentException("resident_actor_claim_invalid");
        JsonObject scope = root.getAsJsonObject("scope");
        if (scope == null)
            throw new IllegalArgumentException("resident_actor_claim_invalid");
        Set<String> scopeFields = new HashSet<>(scope.keySet());
        scopeFields.remove("chest_transfer");
        boolean subscriberSource = scopeFields.remove("source_room_ref");
        boolean recovering = scopeFields.remove("recovery_actor_uuid");
        boolean renewing = scopeFields.remove("prior_actor_review");
        boolean rejoining = scopeFields.remove("reuse_stopped_actor");
        if (!scopeFields.equals(SCOPE_FIELDS) ||
            ((renewing || rejoining) && !recovering) ||
            (rejoining && (renewing || !scope.get("reuse_stopped_actor").isJsonPrimitive() ||
                !scope.getAsJsonPrimitive("reuse_stopped_actor").isBoolean() ||
                !scope.get("reuse_stopped_actor").getAsBoolean())))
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
        String sensorRoom = roomId;
        if (subscriberSource) {
            sensorRoom = text(scope, "source_room_ref");
            if (!text(scope, "review_id").matches("subscriber_review:[a-f0-9]{64}") ||
                !text(scope, "owner_player_ref").matches("minecraft_world_player:[a-f0-9]{64}") ||
                !sensorRoom.equals(text(scope, "local_room_ref")) || sensorRoom.equals(roomId) ||
                !readCapabilities(scope).equals(Set.of("navigate", "chest_transfer")))
                throw new IllegalStateException("resident_subscriber_scope_invalid");
        }
        String sourceId = text(scope, "source_id");
        if (!source.worldId().equals(worldId) ||
            !source.roomId().equals(sensorRoom) ||
            !source.sourceId().equals(sourceId))
            throw new IllegalStateException("resident_actor_source_changed");
        UUID ownerId = UUID.fromString(text(scope, "owner_uuid"));
        ServerPlayer owner = current.getPlayerList().getPlayer(ownerId);
        if (owner == null || !CompanionObservedPlayerRef.matchesResident(
            text(scope, "owner_player_ref"), roomId, sourceId,
            worldId, ownerId))
            throw new IllegalStateException("resident_actor_owner_changed");
        ServerLevel level = (ServerLevel) owner.level();
        if (!position(scope, "spawn").equals(expectedSpawn))
            throw new IllegalStateException("resident_actor_spawn_changed");
        JsonObject box = scope.getAsJsonObject("protected_box");
        if (box == null || !box.keySet().equals(Set.of("min", "max")))
            throw new IllegalArgumentException("resident_actor_box_invalid");
        Set<String> capabilities = readCapabilities(scope);
        var chestPlan = CompanionResidentChestTransfer.readReviewedPlan(scope, capabilities);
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
            position(box, "max"), capabilities, expiry, chestPlan);
        if (recovering != (expectedActorId != null))
            throw new IllegalStateException("resident_actor_recovery_changed");
        if (recovering) {
            UUID actorId = UUID.fromString(text(scope, "recovery_actor_uuid"));
            if (!actorId.equals(expectedActorId))
                throw new IllegalStateException("resident_actor_recovery_changed");
            var prior = renewing ? readPriorReview(scope) : null;
            actors.reattach(level, owner, reviewed, actorId, prior, rejoining);
        } else {
            actors.prepare(level, owner, reviewed);
        }
        statusCredential = credential;
        statusEndpoint = endpoint;
        statusTransportLostAt = null;
        statusSuspended = true;
        nativeInstall.setActorHeartbeatAvailable(current, false);
        LOG.info("Reviewed resident companion prepared inert; " +
            "owner F10 can dismiss it locally.");
    }

    private static Set<String> readCapabilities(JsonObject scope) {
        JsonArray array = scope.getAsJsonArray("capabilities");
        if (array == null || array.isEmpty() || array.size() > CAPABILITIES.size())
            throw new IllegalArgumentException("resident_actor_capabilities_invalid");
        Set<String> capabilities = new HashSet<>();
        array.forEach(item -> capabilities.add(item.getAsString()));
        if (capabilities.size() != array.size() ||
            !CAPABILITIES.containsAll(capabilities) ||
            (capabilities.contains("organic_excursion") &&
                !capabilities.equals(Set.of("follow", "organic_excursion"))))
            throw new IllegalArgumentException("resident_actor_capabilities_invalid");
        return capabilities;
    }

    private static CompanionResidentPreparedActorRegistry.PriorReview readPriorReview(JsonObject scope) {
        JsonObject prior = scope.getAsJsonObject("prior_actor_review");
        if (prior == null || !prior.keySet().equals(Set.of("review_id", "capabilities", "expires_at")))
            throw new IllegalArgumentException("resident_actor_prior_review_invalid");
        return new CompanionResidentPreparedActorRegistry.PriorReview(text(prior, "review_id"),
            readCapabilities(prior), Instant.parse(text(prior, "expires_at")).toEpochMilli());
    }

    private void publishStatus(MinecraftServer current) {
        var snapshot = actors.inspect();
        if (server != current || snapshot == null || statusPending ||
            statusCredential == null || statusEndpoint == null) return;
        if (statusTransportLostAt != null && TimeUnit.NANOSECONDS.toMillis(
            System.nanoTime() - statusTransportLostAt) >= STATUS_TRANSPORT_RETRY_MS) {
            retireStatus(current, null);
            return;
        }
        JsonObject body = statusBody(snapshot, true,
            actors.ownerForInstall(snapshot), actors.actorForInstall(snapshot),
            placementReceiptsSupported, craftReceiptsSupported, miningReceiptsSupported,
            equipReceiptsSupported, handoffReceiptsSupported);
        HttpRequest request = HttpRequest.newBuilder(statusEndpoint)
            .timeout(Duration.ofSeconds(3))
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer " + statusCredential)
            .POST(HttpRequest.BodyPublishers.ofString(body.toString(),
                StandardCharsets.UTF_8)).build();
        statusPending = true;
        long reportGeneration = generation;
        long sentAt = System.nanoTime();
        client.sendAsync(request, HttpResponse.BodyHandlers.discarding())
            .whenComplete((response, failure) -> current.execute(() -> {
                if (server != current || generation != reportGeneration) return;
                statusPending = false;
                long now = System.nanoTime();
                long outageMs = statusTransportLostAt == null ? 0 :
                    TimeUnit.NANOSECONDS.toMillis(now - statusTransportLostAt);
                Integer httpStatus = response == null ? null : response.statusCode();
                if (failure == null && response != null &&
                    response.statusCode() == 200 && outageMs < STATUS_TRANSPORT_RETRY_MS) {
                    statusTransportLostAt = null;
                    // The server can acknowledge a stale report without
                    // admitting it. Wait for a timely authenticated sample.
                    if (statusSuspended &&
                        System.nanoTime() - sentAt < TimeUnit.MILLISECONDS.toNanos(STATUS_FRESHNESS_MS)) {
                        statusSuspended = false;
                        nativeInstall.setActorHeartbeatAvailable(current, true);
                    }
                    return;
                }
                if (statusTransportLostAt == null) statusTransportLostAt = now;
                if (canRetryStatus(httpStatus, failure, outageMs)) {
                    if (!statusSuspended) {
                        statusSuspended = true;
                        nativeInstall.setActorHeartbeatAvailable(current, false);
                        LOG.warn("Resident actor heartbeat interrupted; effects held while retrying.");
                    }
                    return;
                }
                retireStatus(current, httpStatus);
            }));
    }

    private void retireStatus(MinecraftServer current, Integer httpStatus) {
        // Keep the actor and its kit for reviewed reattachment.
        nativeInstall.setActorHeartbeatAvailable(current, false);
        HelixCompanionSpikeMod.residentSessions().clear(current);
        statusCredential = null;
        statusEndpoint = null;
        LOG.warn("Resident actor status lost (HTTP status {}); native session held.",
            httpStatus == null ? "unavailable" : httpStatus);
    }

    static boolean canRetryStatus(Integer httpStatus, Throwable failure,
        long outageMs) {
        Throwable cause = failure instanceof CompletionException
            ? failure.getCause() : failure;
        return outageMs >= 0 && outageMs < STATUS_TRANSPORT_RETRY_MS &&
            (Integer.valueOf(STATUS_CLOCK_PENDING).equals(httpStatus) ||
                (httpStatus == null && cause instanceof IOException));
    }

    boolean dismissForOwner(ServerPlayer owner, UUID stoppedActorId) {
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
            UUID recoveryActorId = pendingRecoveryActorId;
            pendingRecoveryActorId = null;
            if (recoveryActorId != null && !recoveryActorId.equals(stoppedActorId)) {
                try { actors.dismissRetained((ServerLevel) owner.level(), owner, recoveryActorId); }
                catch (IllegalStateException unavailable) {
                    // The owner stop still cancels the pending claim.
                }
            }
            return true;
        }
        if (!snapshot.ownerId().equals(owner.getUUID()) ||
            !actors.clearForOwner(owner, stoppedActorId)) return false;
        generation++;
        statusPending = false;
        if (statusCredential != null && statusEndpoint != null) {
            HttpRequest request = HttpRequest.newBuilder(statusEndpoint)
                .timeout(Duration.ofSeconds(3))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + statusCredential)
                .POST(HttpRequest.BodyPublishers.ofString(
                    statusBody(snapshot, false, owner, null, false, false, false, false, false).toString(),
                    StandardCharsets.UTF_8)).build();
            client.sendAsync(request, HttpResponse.BodyHandlers.discarding());
        }
        statusCredential = null;
        statusEndpoint = null;
        return true;
    }

    static JsonObject statusBody(
        CompanionResidentPreparedActorRegistry.Snapshot snapshot,
        boolean active, ServerPlayer owner, SpikeCompanionEntity actor,
        boolean placementReceiptsSupported, boolean craftReceiptsSupported, boolean miningReceiptsSupported,
        boolean equipReceiptsSupported, boolean handoffReceiptsSupported) {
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
            if (placementReceiptsSupported) {
                var placement = actor.measureResidentPlacement(snapshot.sessionId());
                if (placement != null) body.add("placement_receipt", placement);
            }
            if (craftReceiptsSupported) {
                var craft = actor.measureResidentCraft(snapshot.sessionId());
                if (craft != null) body.add("craft_receipt", craft);
            }
            if (miningReceiptsSupported) {
                var mining = actor.measureResidentMining(snapshot.sessionId());
                if (mining != null) body.add("mining_receipt", mining);
            }
            if (equipReceiptsSupported) {
                var equip = actor.measureResidentEquip(snapshot.sessionId());
                if (equip != null) body.add("equip_receipt", equip);
            }
            if (handoffReceiptsSupported && ownerSafe) {
                var handoff = actor.measureResidentHandoff(snapshot.sessionId(), owner);
                if (handoff != null) body.add("handoff_receipt", handoff);
            }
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
        pendingRecoveryActorId = null;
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
            boolean placementReceiptsSupported = response.headers()
                .firstValue("X-Helix-Resident-Status")
                .filter("placement-receipt-v1"::equals).isPresent();
            boolean craftReceiptsSupported = response.headers()
                .firstValue("X-Helix-Resident-Craft-Receipt")
                .filter("v1"::equals).isPresent();
            boolean miningReceiptsSupported = response.headers()
                .firstValue("X-Helix-Resident-Mining-Receipt")
                .filter("v1"::equals).isPresent();
            boolean equipReceiptsSupported = response.headers()
                .firstValue("X-Helix-Resident-Equip-Receipt")
                .filter("v1"::equals).isPresent();
            boolean handoffReceiptsSupported = response.headers()
                .firstValue("X-Helix-Resident-Handoff-Receipt")
                .filter("v1"::equals).isPresent();
            return new Reply(response.statusCode(),
                new String(bytes, StandardCharsets.UTF_8), placementReceiptsSupported, craftReceiptsSupported,
                miningReceiptsSupported, equipReceiptsSupported, handoffReceiptsSupported);
        } catch (IOException unavailable) {
            throw new IllegalStateException("resident_actor_reply_unavailable",
                unavailable);
        }
    }

    private record Reply(int statusCode, String body, boolean placementReceiptsSupported,
        boolean craftReceiptsSupported, boolean miningReceiptsSupported, boolean equipReceiptsSupported,
        boolean handoffReceiptsSupported) {}

    @Override public void close() { client.shutdownNow(); }
}
