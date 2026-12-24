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
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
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
        "organic_excursion", "chest_transfer", "repair_gap");
    private final CompanionResidentPreparedActorRegistry actors;
    private final LongSupplier nowMs;
    private final TicketReader tickets;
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
    private boolean chestReceiptsSupported;
    private boolean claimPending;
    private UUID pendingRecoveryActorId;
    private DeferredRecovery deferredRecovery;
    private boolean statusPending;
    private boolean statusSuspended;
    private Long statusTransportLostAt;
    private long ticks;
    private long generation;

    CompanionResidentActorPreparationPump(
        CompanionResidentPreparedActorRegistry actors,
        CompanionResidentNativeInstallService nativeInstall) {
        this(actors, nativeInstall, System::currentTimeMillis,
            CompanionResidentActorPreparationInbox::consumeDefault);
    }

    CompanionResidentActorPreparationPump(
        CompanionResidentPreparedActorRegistry actors,
        CompanionResidentNativeInstallService nativeInstall,
        LongSupplier nowMs, TicketReader tickets) {
        this.actors = actors;
        this.nativeInstall = nativeInstall;
        this.nowMs = nowMs;
        this.tickets = tickets;
    }

    @FunctionalInterface
    interface TicketReader {
        CompanionResidentActorPreparationInbox.Ticket consume(long nowMs) throws IOException;
    }

    private record DeferredRecovery(
        CompanionResidentActorPreparationInbox.Ticket ticket, String reason) {}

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
            deferredRecovery = null;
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
        var ticket = takeTicket();
        if (ticket == null) return;
        boolean reviewedRecovery = ticket.recoveryActorId() != null;
        var players = current.getPlayerList().getPlayers();
        if (players.size() != 1) {
            if (reviewedRecovery) deferRecovery(ticket, "the sole reviewed player");
            else LOG.warn("Resident actor preparation could not read the sole connected owner.");
            return;
        }
        ServerPlayer owner = players.get(0);
        ServerLevel level = (ServerLevel) owner.level();
        UUID recoveryActorId = reviewedRecovery
            ? ticket.recoveryActorId() : retained == null ? null : retained.actorId();
        String passage = SpikePassageLive.handoff(owner);
        if (SpikePassageLive.reserved() && (passage == null || recoveryActorId != null || ticket.storageSpawnBox() == null)) return;
        if (reviewedRecovery && !owner.isAlive()) {
            deferRecovery(ticket, "the reviewed player to respawn");
            return;
        }
        if (reviewedRecovery && level.getEntity(recoveryActorId) == null) {
            deferRecovery(ticket, "the exact reviewed Spike to appear in the loaded world");
            return;
        }
        BlockPos spawn;
        try {
            spawn = passage != null ? SpikePassageLive.body().blockPosition() : recoveryActorId == null ? chooseSpawn(level, owner, ticket)
                : actors.retainedPosition(level, owner, recoveryActorId);
        } catch (IllegalStateException unavailable) {
            deferredRecovery = null;
            LOG.warn(recoveryActorId == null
                ? "Resident actor preparation found no safe nearby spawn."
                : "The loaded resident actor failed identity or health validation. Recovery remains held.");
            return;
        }
        CompanionActorPreparationPump.Source source;
        try {
            source = CompanionActorPreparationPump.Source.read(current, ticket.subscriberSourceRoom());
        } catch (RuntimeException unavailable) {
            if (reviewedRecovery) deferRecovery(ticket, "the admitted Fabric source");
            else LOG.warn("Resident actor preparation could not read the admitted source.");
            return;
        }
        deferredRecovery = null;
        JsonObject nativeFacts = new JsonObject();
        nativeFacts.addProperty("source_id", source.sourceId());
        nativeFacts.addProperty("world_id", source.worldId());
        nativeFacts.addProperty("world_name",
            current.getWorldData().getLevelName());
        nativeFacts.addProperty("dimension_id",
            owner.level().dimension().location().toString());
        nativeFacts.addProperty("owner_uuid", owner.getUUID().toString());
        if (passage != null) {
            nativeFacts.addProperty("passage_task", passage);
            nativeFacts.addProperty("passage_actor", SpikePassageLive.body().getUUID().toString());
        }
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
        long remainingMs = ticket.expiresAtMs() - nowMs.getAsLong();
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
            .header("X-Helix-Resident-Actor-History", "v1")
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
                    admitAndPrepare(current, ticket, spawn, recoveryActorId, response.body(), passage);
                    placementReceiptsSupported = response.placementReceiptsSupported();
                    craftReceiptsSupported = response.craftReceiptsSupported();
                    miningReceiptsSupported = response.miningReceiptsSupported();
                    equipReceiptsSupported = response.equipReceiptsSupported();
                    handoffReceiptsSupported = response.handoffReceiptsSupported();
                    chestReceiptsSupported = response.chestReceiptsSupported();
                    publishStatus(current);
                } catch (RuntimeException rejected) {
                    LOG.warn("Resident actor failed a current source, " +
                        "owner, or spawn check. No native effect started.");
                }
            }));
    }

    private CompanionResidentActorPreparationInbox.Ticket takeTicket() {
        long now = nowMs.getAsLong();
        if (deferredRecovery != null) {
            var ticket = deferredRecovery.ticket();
            if (ticket.expiresAtMs() > now) return ticket;
            deferredRecovery = null;
            LOG.warn("Resident actor recovery ticket expired while waiting. No native effect started.");
        }
        try {
            var ticket = tickets.consume(now);
            if (ticket != null) LOG.info("Resident actor preparation ticket consumed.");
            return ticket;
        } catch (Exception rejected) {
            LOG.warn("Resident actor preparation ticket rejected. No actor or effect started.");
            return null;
        }
    }

    private void deferRecovery(CompanionResidentActorPreparationInbox.Ticket ticket, String reason) {
        if (deferredRecovery != null && deferredRecovery.reason().equals(reason)) return;
        deferredRecovery = new DeferredRecovery(ticket, reason);
        LOG.info("Resident actor recovery waiting for {} until the reviewed ticket expires.", reason);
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
                        if ((ticket.storageSpawnBox() != null && !ticket.storageSpawnBox().contains(point)) ||
                            insideProtected(point, ticket) ||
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
        BlockPos expectedSpawn, UUID expectedActorId, String body, String passage) {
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
        scopeFields.remove("storage_search");
        scopeFields.remove("guard");
        boolean subscriberSource = scopeFields.remove("source_room_ref");
        boolean recovering = scopeFields.remove("recovery_actor_uuid");
        boolean renewing = scopeFields.remove("prior_actor_review");
        boolean hasEarlierReviews = scopeFields.remove("earlier_actor_reviews");
        boolean rejoining = scopeFields.remove("reuse_stopped_actor");
        boolean guardRetry = scopeFields.remove("retry_delivered_guard");
        boolean standing = scopeFields.remove("previous_standing_job");
        boolean idle = scopeFields.remove("previous_idle_job");
        boolean completedStorage = scopeFields.remove("completed_storage");
        if (completedStorage && (subscriberSource || !recovering || renewing || rejoining || standing ||
            idle || hasEarlierReviews || guardRetry || !isSetupApproval(text(scope, "review_id"))))
            throw new IllegalArgumentException("resident_actor_claim_invalid");
        if (idle && (!subscriberSource || !recovering || renewing || rejoining || standing ||
            hasEarlierReviews || guardRetry || !isSetupApproval(text(scope, "review_id"))))
            throw new IllegalArgumentException("resident_actor_claim_invalid");
        if (standing && (!subscriberSource || !recovering || renewing || rejoining ||
            hasEarlierReviews || guardRetry || !isSetupApproval(text(scope, "review_id"))))
            throw new IllegalArgumentException("resident_actor_claim_invalid");
        if (guardRetry && (!subscriberSource || !renewing || rejoining ||
            !scope.get("retry_delivered_guard").isJsonPrimitive() ||
            !scope.getAsJsonPrimitive("retry_delivered_guard").isBoolean() ||
            !scope.get("retry_delivered_guard").getAsBoolean()))
            throw new IllegalArgumentException("resident_actor_claim_invalid");
        if (!scopeFields.equals(SCOPE_FIELDS) || (hasEarlierReviews && !renewing) ||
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
            CompanionActorPreparationPump.Source.read(current, ticket.subscriberSourceRoom());
        String worldId = text(scope, "world_id");
        String roomId = text(scope, "hosted_room_ref");
        String sensorRoom = roomId;
        if (ticket.subscriberSourceRoom() != null && !subscriberSource)
            throw new IllegalStateException("resident_subscriber_scope_invalid");
        if (subscriberSource) {
            sensorRoom = text(scope, "source_room_ref");
            if (!validSubscriberReview(scope, ticket) ||
                !text(scope, "owner_player_ref").matches("minecraft_world_player:[a-f0-9]{64}") ||
                !sensorRoom.equals(text(scope, "local_room_ref")) || sensorRoom.equals(roomId) ||
                (ticket.subscriberSourceRoom() != null && !sensorRoom.equals(ticket.subscriberSourceRoom())) ||
                !validSubscriberCapabilities(scope, ticket))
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
            position(box, "max"), capabilities, expiry, chestPlan,
            CompanionResidentGuardPlan.readReviewed(scope, capabilities),
            CompanionResidentStorageSearch.read(scope),
            subscriberSource && isSetupApproval(text(scope, "review_id")));
        if (recovering != (expectedActorId != null) || SpikePassageLive.reserved() != (passage != null))
            throw new IllegalStateException("resident_actor_recovery_changed");
        if (recovering) {
            UUID actorId = UUID.fromString(text(scope, "recovery_actor_uuid"));
            if (!actorId.equals(expectedActorId))
                throw new IllegalStateException("resident_actor_recovery_changed");
            var prior = renewing ? readPriorReview(scope) : null;
            var earlier = hasEarlierReviews ? readEarlierReviews(scope, prior) :
                List.<CompanionResidentPreparedActorRegistry.PriorReview>of();
            if (completedStorage) {
                actors.reattachCompletedStorage(level, owner, reviewed, actorId, readCompletedStorage(scope));
            } else if (idle) {
                var previous = readIdleJob(scope);
                actors.reattachIdleJob(level, owner, reviewed, actorId, previous);
            } else if (standing) {
                var previous = readStandingJob(scope, capabilities);
                actors.reattachStandingJob(level, owner, reviewed, actorId,
                    previous.sessionId(), previous.expiresAtMs(), previous.plan());
            } else if (guardRetry) actors.reattachDeliveredGuard(level, owner, reviewed, actorId, prior, earlier);
            else actors.reattach(level, owner, reviewed, actorId, prior, rejoining, earlier);
        } else if (passage != null) {
            try { SpikePassageLive.join(owner, passage, actors, reviewed); }
            catch (Exception rejected) { throw new IllegalStateException("passage_handoff_invalid", rejected); }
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

    record CompletedStorage(String job, String session, String review, long expiry, String local, String hosted,
        BlockPos min, BlockPos max, CompanionResidentStorageSearch storage) {}

    static CompletedStorage readCompletedStorage(JsonObject scope) {
        var prior = scope.getAsJsonObject("completed_storage");
        if (prior == null || !prior.keySet().equals(Set.of("job_id", "session_id", "review_id", "expires_at",
                "local_room_ref", "hosted_room_ref", "protected_box", "storage_search")) ||
            !text(prior, "review_id").matches("subscriber_review:[a-f0-9]{64}"))
            throw new IllegalArgumentException("resident_storage_claim_invalid");
        var box = prior.getAsJsonObject("protected_box");
        if (box == null || !box.keySet().equals(Set.of("min", "max")))
            throw new IllegalArgumentException("resident_storage_claim_invalid");
        return new CompletedStorage(UUID.fromString(text(prior,"job_id")).toString(),
            UUID.fromString(text(prior,"session_id")).toString(), text(prior,"review_id"),
            Instant.parse(text(prior,"expires_at")).toEpochMilli(), text(prior,"local_room_ref"),
            text(prior,"hosted_room_ref"), position(box,"min"), position(box,"max"),
            CompanionResidentStorageSearch.read(prior));
    }

    record IdleJob(String session, String review, long expiry, String local, String hosted) {}

    static IdleJob readIdleJob(JsonObject scope) {
        var previous = scope.getAsJsonObject("previous_idle_job");
        if (previous == null || !previous.keySet().equals(Set.of(
            "session_id", "review_id", "expires_at", "local_room_ref", "hosted_room_ref")) ||
            !isSetupApproval(text(previous, "review_id")))
            throw new IllegalArgumentException("resident_actor_claim_invalid");
        return new IdleJob(UUID.fromString(text(previous, "session_id")).toString(),
            text(previous, "review_id"), Instant.parse(text(previous, "expires_at")).toEpochMilli(),
            text(previous, "local_room_ref"), text(previous, "hosted_room_ref"));
    }

    record StandingJob(String sessionId, long expiresAtMs, CompanionResidentChestTransfer.Plan plan) {}

    static StandingJob readStandingJob(JsonObject scope, Set<String> capabilities) {
        var previous = scope.getAsJsonObject("previous_standing_job");
        if (previous == null || !previous.keySet().equals(Set.of(
            "request_id", "session_id", "expires_at", "chest_transfer")) ||
            !text(previous, "request_id").matches("capped:spike-[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}"))
            throw new IllegalArgumentException("resident_actor_claim_invalid");
        var oldScope = new JsonObject();
        oldScope.addProperty("dimension_id", text(scope, "dimension_id"));
        oldScope.addProperty("source_room_ref", text(scope, "source_room_ref"));
        oldScope.add("chest_transfer", previous.get("chest_transfer"));
        return new StandingJob(UUID.fromString(text(previous, "session_id")).toString(),
            Instant.parse(text(previous, "expires_at")).toEpochMilli(),
            CompanionResidentChestTransfer.readReviewedPlan(oldScope, capabilities));
    }

    static boolean isSetupApproval(String receipt) {
        return receipt.matches("setup_contract_approval:[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}");
    }

    static boolean validSubscriberReview(JsonObject scope, CompanionResidentActorPreparationInbox.Ticket ticket) {
        String receipt = text(scope, "review_id");
        if (receipt.matches("subscriber_review:[a-f0-9]{64}")) return true;
        return isSetupApproval(receipt) && ticket.subscriberSourceRoom() != null &&
            ticket.subscriberSourceRoom().equals(text(scope, "source_room_ref")) &&
            scope.has("chest_transfer") && scope.get("chest_transfer").isJsonObject() &&
            scope.getAsJsonObject("chest_transfer").has("guard_post");
    }

    static boolean validSubscriberCapabilities(JsonObject scope, CompanionResidentActorPreparationInbox.Ticket ticket) {
        if (scope.has("guard")) return false;
        if (scope.has("storage_search")) {
            return ticket.subscriberSourceRoom() != null && ticket.storageSpawnBox() != null &&
                !scope.has("chest_transfer") && readCapabilities(scope).equals(Set.of("inventory"));
        }
        if (!scope.has("chest_transfer") || !scope.get("chest_transfer").isJsonObject()) return false;
        JsonObject chest = scope.getAsJsonObject("chest_transfer");
        Set<String> capabilities = readCapabilities(scope);
        if (!chest.has("guard_post")) return capabilities.equals(Set.of("navigate", "chest_transfer"));
        // The signed subscriber contract names one five-cobblestone move and a two-block post.
        // readReviewedPlan subsequently checks the exact slots, positions and post geometry.
        if (ticket.subscriberSourceRoom() == null || ticket.storageSpawnBox() != null ||
            !capabilities.equals(Set.of("navigate", "chest_transfer", "defend")) ||
            !chest.has("reviewed_slots") || chest.has("detour") ||
            !chest.get("guard_post").isJsonObject() || !chest.has("item")) return false;
        return "minecraft:cobblestone".equals(chest.get("item").getAsString()) &&
            CompanionResidentChestTransfer.number(chest, "count", 1, 64) == 5 &&
            CompanionResidentChestTransfer.number(chest.getAsJsonObject("guard_post"), "radius", 2, 8) == 2;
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
        if (prior == null) throw new IllegalArgumentException("resident_actor_prior_review_invalid");
        var fields = new java.util.HashSet<>(prior.keySet());
        boolean localRoomChanged = fields.remove("local_room_ref");
        boolean hostedRoomChanged = fields.remove("hosted_room_ref");
        boolean storageVoiceChanged = fields.remove("storage_voice");
        boolean storageTurnLimitChanged = fields.remove("storage_turn_limit");
        boolean storageBatchLimitChanged = fields.remove("storage_batch_limit");
        if ((hostedRoomChanged && !localRoomChanged) ||
            (localRoomChanged && (storageVoiceChanged || storageTurnLimitChanged || storageBatchLimitChanged)) ||
            !fields.equals(Set.of("review_id", "capabilities", "expires_at")))
            throw new IllegalArgumentException("resident_actor_prior_review_invalid");
        return new CompanionResidentPreparedActorRegistry.PriorReview(text(prior, "review_id"),
            readCapabilities(prior), Instant.parse(text(prior, "expires_at")).toEpochMilli(),
            localRoomChanged ? text(prior, "local_room_ref") : null, storageVoiceChanged,
            storageVoiceChanged && !prior.get("storage_voice").isJsonNull()
                ? CompanionResidentStorageSearch.readVoice(prior.getAsJsonObject("storage_voice")) : null,
            storageTurnLimitChanged ? CompanionResidentChestTransfer.number(prior, "storage_turn_limit", 1, 24) : null,
            storageBatchLimitChanged ? CompanionResidentChestTransfer.number(prior, "storage_batch_limit", 1, 64) : null,
            hostedRoomChanged ? text(prior, "hosted_room_ref") : null);
    }

    private static List<CompanionResidentPreparedActorRegistry.PriorReview> readEarlierReviews(
        JsonObject scope, CompanionResidentPreparedActorRegistry.PriorReview prior) {
        var reviews = scope.getAsJsonArray("earlier_actor_reviews");
        if (reviews.isEmpty() || reviews.size() > CompanionResidentPreparedActorRegistry.MAX_EARLIER_REVIEWS)
            throw new IllegalArgumentException("resident_actor_prior_review_invalid");
        var result = new ArrayList<CompanionResidentPreparedActorRegistry.PriorReview>();
        var ids = new HashSet<>(Set.of(text(scope, "review_id"), prior.reviewId()));
        long laterExpiry = prior.expiresAtMs();
        for (var entry : reviews) {
            var earlier = entry.getAsJsonObject();
            if (!earlier.keySet().equals(Set.of("review_id", "capabilities", "expires_at")))
                throw new IllegalArgumentException("resident_actor_prior_review_invalid");
            var id = text(earlier, "review_id");
            long expiry = Instant.parse(text(earlier, "expires_at")).toEpochMilli();
            if (!ids.add(id) || expiry >= laterExpiry)
                throw new IllegalArgumentException("resident_actor_prior_review_invalid");
            result.add(new CompanionResidentPreparedActorRegistry.PriorReview(
                id, readCapabilities(earlier), expiry));
            laterExpiry = expiry;
        }
        return List.copyOf(result);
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
        var actor = actors.actorForInstall(snapshot);
        JsonObject body = statusBody(snapshot, true, actors.ownerForInstall(snapshot), actor,
            placementReceiptsSupported, craftReceiptsSupported, miningReceiptsSupported,
            equipReceiptsSupported, handoffReceiptsSupported);
        if (chestReceiptsSupported && body.get("owner_safe").getAsBoolean()) {
            var receipt = actor.residentChestReceipt();
            if (receipt != null) {
                var measured = receipt.measuredStatus(actor, snapshot.sessionId(),
                    actors.reviewedForInstall(snapshot).chestPlan());
                if (measured != null) body.add("chest_receipt", measured);
            }
        }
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
        // Retire transport and all pending claims, but keep the detached
        // session for owner Stop. Clearing the host here made F10 treat a
        // delivered, empty Spike as a disposable preparation.
        nativeInstall.setActorHeartbeatAvailable(current, false);
        nativeInstall.cancel();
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
            // The sole connected player can cancel before the claim is sent
            // or while its reply is still in flight.
            if ((!claimPending && deferredRecovery == null) || server != owner.getServer() ||
                server.getPlayerList().getPlayers().size() != 1 ||
                server.getPlayerList().getPlayers().get(0) != owner)
                return false;
            generation++;
            claimPending = false;
            UUID recoveryActorId = deferredRecovery == null ? pendingRecoveryActorId
                : deferredRecovery.ticket().recoveryActorId();
            pendingRecoveryActorId = null;
            deferredRecovery = null;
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
        deferredRecovery = null;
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
            boolean chestReceiptsSupported = response.headers()
                .firstValue("X-Helix-Resident-Chest-Receipt")
                .filter("v1"::equals).isPresent();
            return new Reply(response.statusCode(),
                new String(bytes, StandardCharsets.UTF_8), placementReceiptsSupported, craftReceiptsSupported,
                miningReceiptsSupported, equipReceiptsSupported, handoffReceiptsSupported, chestReceiptsSupported);
        } catch (IOException unavailable) {
            throw new IllegalStateException("resident_actor_reply_unavailable",
                unavailable);
        }
    }

    private record Reply(int statusCode, String body, boolean placementReceiptsSupported,
        boolean craftReceiptsSupported, boolean miningReceiptsSupported, boolean equipReceiptsSupported,
        boolean handoffReceiptsSupported, boolean chestReceiptsSupported) {}

    @Override public void close() { client.shutdownNow(); }
}
