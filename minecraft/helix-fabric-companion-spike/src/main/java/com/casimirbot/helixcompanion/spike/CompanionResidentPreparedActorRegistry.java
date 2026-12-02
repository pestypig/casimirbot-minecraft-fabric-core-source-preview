package com.casimirbot.helixcompanion.spike;

import com.google.gson.Gson;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.LongSupplier;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.phys.AABB;

/** Inert actor prepared for a reviewed resident hour. This has no travel or
 * placement counter: effects are admitted by the separate current session.
 * Preparing an actor alone never installs a native effect lease. */
final class CompanionResidentPreparedActorRegistry {
    record Reviewed(String sessionId, String reviewId, String worldId,
        String worldName, String dimensionId, String companionId,
        String incarnationId, String hostedRoomId, String localRoomId,
        String sourceId, String ownerPlayerRef, UUID ownerId, BlockPos spawn,
        BlockPos protectedMin, BlockPos protectedMax,
        Set<String> capabilities, long expiresAtMs, CompanionResidentChestTransfer.Plan chestPlan) {
        Reviewed(String sessionId, String reviewId, String worldId,
            String worldName, String dimensionId, String companionId,
            String incarnationId, String hostedRoomId, String localRoomId,
            String sourceId, String ownerPlayerRef, UUID ownerId, BlockPos spawn,
            BlockPos protectedMin, BlockPos protectedMax,
            Set<String> capabilities, long expiresAtMs) {
            this(sessionId, reviewId, worldId, worldName, dimensionId, companionId,
                incarnationId, hostedRoomId, localRoomId, sourceId, ownerPlayerRef, ownerId, spawn,
                protectedMin, protectedMax, capabilities, expiresAtMs, null);
        }
        Reviewed { capabilities = capabilities == null ? null :
            Set.copyOf(capabilities); }
    }

    record PriorReview(String reviewId, Set<String> capabilities, long expiresAtMs) {
        PriorReview { capabilities = Set.copyOf(capabilities); }
    }

    record Snapshot(String sessionId, String reviewId, String worldId,
        String companionId, String incarnationId, UUID ownerId,
        UUID actorId, BlockPos position, long expiresAtMs) {
        CompanionResidentInstallInbox.Expected ticketExpected() {
            return new CompanionResidentInstallInbox.Expected(worldId,
                actorId, UUID.fromString(sessionId), reviewId);
        }
    }

    private final LongSupplier nowMs;
    private MinecraftServer server;
    private ServerLevel level;
    private ServerPlayer owner;
    private SpikeCompanionEntity actor;
    private Reviewed reviewed;
    private boolean rejoinedStoppedActor;

    CompanionResidentPreparedActorRegistry() { this(System::currentTimeMillis); }

    CompanionResidentPreparedActorRegistry(LongSupplier nowMs) { this.nowMs = nowMs; }

    Snapshot prepare(ServerLevel world, ServerPlayer player, Reviewed scope) {
        MinecraftServer current = Objects.requireNonNull(world).getServer();
        requireServerThread(current);
        if (actor != null)
            throw new IllegalStateException("resident_actor_already_prepared");
        if (!valid(world, player, scope))
            throw new IllegalArgumentException("resident_actor_prepare_invalid");
        SpikeCompanionEntity candidate = new SpikeCompanionEntity(
            HelixCompanionSpikeMod.SPIKE_COMPANION, world);
        candidate.bindKitOwner(player.getUUID());
        candidate.rememberResidentReview(reviewFingerprint(scope));
        candidate.setPos(scope.spawn().getX() + 0.5,
            scope.spawn().getY(), scope.spawn().getZ() + 0.5);
        if (candidate.getBoundingBox().intersects(protectedArea(scope)) ||
            !world.noCollision(candidate) || !world.addFreshEntity(candidate))
            throw new IllegalArgumentException("resident_actor_spawn_blocked");
        server = current;
        level = world;
        owner = player;
        actor = candidate;
        reviewed = scope;
        return snapshot();
    }

    /** The retained actor keeps its UUID and kit while the desktop is
     * unavailable. A fresh, exact reviewed claim reattaches it in place,
     * including when it previously walked into the protected area. */
    void reattach(ServerLevel world, ServerPlayer player, Reviewed scope,
        UUID expectedActorId) {
        reattach(world, player, scope, expectedActorId, null);
    }

    void reattach(ServerLevel world, ServerPlayer player, Reviewed scope,
        UUID expectedActorId, PriorReview prior) {
        reattach(world, player, scope, expectedActorId, prior, false);
    }

    void reattach(ServerLevel world, ServerPlayer player, Reviewed scope,
        UUID expectedActorId, PriorReview prior, boolean rejoinStoppedActor) {
        MinecraftServer current = Objects.requireNonNull(world).getServer();
        requireServerThread(current);
        SpikeCompanionEntity candidate = loadedOwnedActor(world, player, expectedActorId);
        if ((rejoinStoppedActor && prior != null) ||
            (actor != null && actor != candidate) || !validIdentity(world, player, scope) ||
            !candidate.blockPosition().equals(scope.spawn()))
            throw new IllegalStateException("resident_actor_reattachment_rejected");
        String fingerprint = reviewFingerprint(scope);
        if (!candidate.matchesResidentReview(fingerprint)) {
            boolean stopped = rejoinStoppedActor && !candidate.hasResidentReview(player.getUUID());
            if (!stopped && !matchesExpiredReview(candidate, scope, prior))
                throw new IllegalStateException("resident_actor_reattachment_rejected");
            candidate.rememberResidentReview(fingerprint);
        }
        candidate.getNavigation().stop();
        server = current;
        level = world;
        owner = player;
        actor = candidate;
        reviewed = scope;
        rejoinedStoppedActor = rejoinStoppedActor;
    }

    private boolean matchesExpiredReview(SpikeCompanionEntity candidate,
        Reviewed scope, PriorReview prior) {
        if (prior == null || !text(prior.reviewId()) || scope.reviewId().equals(prior.reviewId()) ||
            prior.expiresAtMs() <= 0 || prior.expiresAtMs() > nowMs.getAsLong() ||
            prior.capabilities().isEmpty() || !scope.capabilities().containsAll(prior.capabilities()))
            return false;
        var previous = new Reviewed(scope.sessionId(), prior.reviewId(), scope.worldId(),
            scope.worldName(), scope.dimensionId(), scope.companionId(), scope.incarnationId(),
            scope.hostedRoomId(), scope.localRoomId(), scope.sourceId(), scope.ownerPlayerRef(),
            scope.ownerId(), scope.spawn(), scope.protectedMin(), scope.protectedMax(),
            prior.capabilities(), prior.expiresAtMs(),
            prior.capabilities().contains("chest_transfer") ? scope.chestPlan() : null);
        return candidate.matchesResidentReview(reviewFingerprint(previous));
    }

    /** A ticket can report the position of an exact owned actor. The authenticated
     * claim separately decides whether that actor may attach to a review. */
    BlockPos retainedPosition(ServerLevel world, ServerPlayer player, UUID expectedActorId) {
        return loadedOwnedActor(world, player, expectedActorId).blockPosition();
    }

    void dismissRetained(ServerLevel world, ServerPlayer player, UUID expectedActorId) {
        SpikeCompanionEntity retained = loadedOwnedActor(world, player, expectedActorId);
        retained.getNavigation().stop();
        retained.forgetResidentReview();
    }

    private static SpikeCompanionEntity loadedOwnedActor(ServerLevel world, ServerPlayer player,
        UUID expectedActorId) {
        requireServerThread(world.getServer());
        if (!(world.getEntity(expectedActorId) instanceof SpikeCompanionEntity candidate) ||
            !candidate.isAlive() || !world.hasChunkAt(candidate.blockPosition()) ||
            !candidate.kitBelongsTo(player.getUUID()))
            throw new IllegalStateException("resident_actor_reattachment_rejected");
        return candidate;
    }

    Snapshot inspect() {
        if (server == null || !server.isSameThread() || !current()) return null;
        return snapshot();
    }

    /** The actor may move after installation; position is observed state,
     * never part of the stable reviewed identity. */
    boolean sameIdentity(Snapshot expected) {
        Snapshot actual = inspect();
        return expected != null && actual != null &&
            expected.sessionId().equals(actual.sessionId()) &&
            expected.reviewId().equals(actual.reviewId()) &&
            expected.worldId().equals(actual.worldId()) &&
            expected.companionId().equals(actual.companionId()) &&
            expected.incarnationId().equals(actual.incarnationId()) &&
            expected.ownerId().equals(actual.ownerId()) &&
            expected.actorId().equals(actual.actorId()) &&
            expected.expiresAtMs() == actual.expiresAtMs();
    }

    SpikeCompanionEntity actorForInstall(Snapshot expected) {
        Snapshot current = inspect();
        if (current == null || !current.equals(expected))
            throw new IllegalStateException("resident_actor_identity_changed");
        return actor;
    }

    Reviewed reviewedForInstall(Snapshot expected) {
        actorForInstall(expected);
        return reviewed;
    }

    ServerPlayer ownerForInstall(Snapshot expected) {
        actorForInstall(expected);
        return owner;
    }

    void tick(MinecraftServer currentServer) {
        if (server != currentServer) return;
        requireServerThread(currentServer);
        // Lease expiry leaves the inert actor and its receipts available for
        // recovery. An explicit owner Stop still revokes its saved identity.
        if (!current()) clear(currentServer);
    }

    boolean clearForOwner(ServerPlayer player) {
        return clearForOwner(player, null);
    }

    boolean clearForOwner(ServerPlayer player, UUID stoppedActorId) {
        if (player == null || player.getServer() == null) return false;
        requireServerThread(player.getServer());
        if (server != player.getServer() || reviewed == null ||
            !reviewed.ownerId().equals(player.getUUID())) return false;
        if (actor != null) {
            if (rejoinedStoppedActor || actor.getUUID().equals(stoppedActorId)) {
                actor.forgetResidentReview();
            } else {
                retire(actor);
            }
        }
        clear(server);
        return true;
    }

    void clear(MinecraftServer currentServer) {
        requireServerThread(currentServer);
        if (server != currentServer) return;
        if (actor != null && !actor.isRemoved()) actor.getNavigation().stop();
        server = null;
        level = null;
        owner = null;
        actor = null;
        reviewed = null;
        rejoinedStoppedActor = false;
    }

    private static void retire(SpikeCompanionEntity actor) {
        actor.getNavigation().stop();
        actor.forgetResidentReview();
        if (!actor.hasCanonicalItems() && Arrays.stream(EquipmentSlot.values())
            .allMatch(slot -> actor.getItemBySlot(slot).isEmpty())) actor.discard();
    }

    private Snapshot snapshot() {
        return new Snapshot(reviewed.sessionId(), reviewed.reviewId(),
            reviewed.worldId(), reviewed.companionId(),
            reviewed.incarnationId(), reviewed.ownerId(), actor.getUUID(),
            actor.blockPosition(), reviewed.expiresAtMs());
    }

    private boolean current() {
        return reviewed != null && owner != null && level != null &&
            actor != null && actor.isAlive() &&
            nowMs.getAsLong() < reviewed.expiresAtMs() &&
            owner.getServer() == server && owner.level() == level &&
            level.getEntity(owner.getUUID()) == owner &&
            actor.level() == level && level.getEntity(actor.getUUID()) == actor &&
            level.hasChunkAt(actor.blockPosition());
    }

    private boolean valid(ServerLevel world, ServerPlayer player,
        Reviewed scope) {
        return validIdentity(world, player, scope)
            && world.hasChunkAt(scope.spawn())
            && world.hasChunkAt(scope.spawn().above())
            && world.hasChunkAt(scope.spawn().below())
            && world.getBlockState(scope.spawn()).isAir()
            && world.getBlockState(scope.spawn().above()).isAir()
            && world.getFluidState(scope.spawn()).isEmpty()
            && world.getFluidState(scope.spawn().above()).isEmpty()
            && world.getBlockState(scope.spawn().below())
                .isFaceSturdy(world, scope.spawn().below(), Direction.UP);
    }

    private boolean validIdentity(ServerLevel world, ServerPlayer player,
        Reviewed scope) {
        long now = nowMs.getAsLong();
        if (player == null || scope == null || scope.ownerId() == null ||
            scope.spawn() == null || scope.protectedMin() == null ||
            scope.protectedMax() == null ||
            scope.capabilities() == null ||
            scope.capabilities().isEmpty() ||
            scope.capabilities().contains("chest_transfer") != (scope.chestPlan() != null) ||
            (scope.chestPlan() != null && !scope.capabilities().contains("navigate")) ||
            !scope.ownerId().equals(player.getUUID()) ||
            player.getServer() != world.getServer() ||
            player.level() != world ||
            world.getEntity(player.getUUID()) != player ||
            !world.getServer().getWorldData().getLevelName()
                .equals(scope.worldName()) ||
            !world.dimension().location().toString()
                .equals(scope.dimensionId()) ||
            scope.expiresAtMs() <= now ||
            scope.expiresAtMs() > now + 3_600_000 ||
            scope.protectedMin().getX() > scope.protectedMax().getX() ||
            scope.protectedMin().getY() > scope.protectedMax().getY() ||
            scope.protectedMin().getZ() > scope.protectedMax().getZ()) return false;
        try { UUID.fromString(scope.sessionId()); }
        catch (RuntimeException invalid) { return false; }
        return text(scope.reviewId()) && text(scope.worldId()) &&
            text(scope.companionId()) && text(scope.incarnationId()) &&
            text(scope.hostedRoomId()) && text(scope.localRoomId()) &&
            text(scope.sourceId()) &&
            CompanionObservedPlayerRef.matchesResident(scope.ownerPlayerRef(),
                scope.hostedRoomId(), scope.sourceId(), scope.worldId(),
                player.getUUID()) &&
            scope.capabilities().stream().allMatch(value -> Set.of(
                "follow", "navigate", "inventory", "receive_items",
                "return_items", "craft", "equip", "mine", "native_place", "command_build",
                "defend", "organic_excursion", "chest_transfer")
                    .contains(value));
    }

    private static AABB protectedArea(Reviewed scope) {
        return new AABB(scope.protectedMin().getX(), scope.protectedMin().getY(),
            scope.protectedMin().getZ(), scope.protectedMax().getX() + 1.0,
            scope.protectedMax().getY() + 1.0, scope.protectedMax().getZ() + 1.0);
    }

    /** Persist identity only. A source credential and position are reacquired. */
    private static String reviewFingerprint(Reviewed scope) {
        var identity = new ArrayList<Object>(List.of("resident-review-v1",
            scope.sessionId(), scope.reviewId(), scope.worldId(), scope.worldName(),
            scope.dimensionId(), scope.companionId(), scope.incarnationId(),
            scope.hostedRoomId(), scope.localRoomId(), scope.ownerPlayerRef(),
            scope.ownerId().toString(), scope.protectedMin().toShortString(),
            scope.protectedMax().toShortString(), scope.capabilities().stream().sorted().toList(),
            scope.expiresAtMs()));
        if (scope.chestPlan() != null) identity.add(scope.chestPlan().identity());
        String review = new Gson().toJson(identity);
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(review.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("resident_actor_review_digest_unavailable", unavailable);
        }
    }

    private static boolean text(String value) {
        return value != null && !value.isBlank() && value.length() <= 256;
    }

    private static void requireServerThread(MinecraftServer server) {
        if (server == null || !server.isSameThread())
            throw new IllegalStateException("resident_actor_wrong_thread");
    }
}
