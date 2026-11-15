package com.casimirbot.helixcompanion.spike;

import java.util.Objects;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.AABB;

/** One inert, owner-scoped actor prepared before the native mission grant.
 * A future authenticated owner control must supply the exact reviewed facts;
 * this class registers no game command, packet, or network route. */
final class CompanionPreparedActorRegistry {
    record Reviewed(String taskId, String objectiveId, String reviewId,
        String companionId, String incarnationId, UUID ownerId,
        String roomId, String sourceId, String worldId,
        String ownerPlayerRef, String worldName, String dimensionId,
        BlockPos center, BlockPos spawn, BlockPos protectedMin,
        BlockPos protectedMax, int radius, int maximumPlacements,
        long expiresAtTick) {}

    record Snapshot(String taskId, String objectiveId, String reviewId,
        String companionId, String incarnationId, UUID ownerId,
        String ownerPlayerRef, String worldId, UUID actorId,
        BlockPos position, long expiresAtTick, long expiresAtMs) {}

    private MinecraftServer server;
    private ServerLevel level;
    private SpikeCompanionEntity actor;
    private Reviewed reviewed;
    private long expiresAtMs;

    Snapshot prepare(ServerLevel level, ServerPlayer owner, Reviewed request) {
        MinecraftServer currentServer = Objects.requireNonNull(level).getServer();
        requireServerThread(currentServer);
        if (actor != null)
            throw new IllegalStateException("companion_actor_already_prepared");
        if (!valid(level, owner, request))
            throw new IllegalArgumentException("companion_actor_prepare_not_current");
        SpikeCompanionEntity candidate = new SpikeCompanionEntity(
            HelixCompanionSpikeMod.SPIKE_COMPANION, level);
        candidate.bindKitOwner(owner.getUUID());
        candidate.setPos(request.spawn().getX() + 0.5,
            request.spawn().getY(), request.spawn().getZ() + 0.5);
        AABB box = new AABB(request.protectedMin().getX(),
            request.protectedMin().getY(), request.protectedMin().getZ(),
            request.protectedMax().getX() + 1,
            request.protectedMax().getY() + 1,
            request.protectedMax().getZ() + 1);
        if (candidate.getBoundingBox().intersects(box) ||
            !level.noCollision(candidate) ||
            !level.addFreshEntity(candidate))
            throw new IllegalArgumentException("companion_actor_spawn_blocked");
        this.server = currentServer;
        this.level = level;
        this.actor = candidate;
        this.reviewed = request;
        this.expiresAtMs = System.currentTimeMillis() +
            (request.expiresAtTick() - level.getGameTime()) * 50;
        return snapshot();
    }

    Snapshot inspect() {
        if (server == null || !server.isSameThread() || !current()) return null;
        return snapshot();
    }

    void tick(MinecraftServer currentServer) {
        if (server != currentServer) return;
        requireServerThread(currentServer);
        if (!current()) clear(currentServer);
    }

    SpikeCompanionEntity actorForInstall(Reviewed expected) {
        if (server == null || !server.isSameThread() || !current() ||
            !reviewed.equals(expected))
            throw new IllegalStateException("companion_prepared_actor_not_current");
        return actor;
    }

    Reviewed reviewedForInstall() {
        if (server == null || !server.isSameThread() || !current())
            throw new IllegalStateException("companion_prepared_actor_not_current");
        return reviewed;
    }

    /** The region comes from the same owner review that prepared the inert
     * actor. A claim response cannot supply its footprint or placement cap. */
    CompanionSurvivalPlacement.Region regionForInstall() {
        if (server == null || !server.isSameThread() || !current())
            throw new IllegalStateException("companion_prepared_actor_not_current");
        return new CompanionSurvivalPlacement.Region(reviewed.reviewId(),
            reviewed.worldName(), reviewed.dimensionId(),
            reviewed.incarnationId(), reviewed.center(), reviewed.radius(),
            reviewed.protectedMin(), reviewed.protectedMax(),
            reviewed.maximumPlacements(), reviewed.expiresAtTick());
    }

    /** Join the pre-grant actor to the claimed mission. The claim response
     * cannot choose an older or different visible actor. */
    void requireClaimCurrent(CompanionLocalClaimAdmission.Expected claim,
        CompanionPresenceRuntime presence,
        CompanionSurvivalPlacement.Region region, ServerPlayer owner) {
        if (server == null || !server.isSameThread() || !current() ||
            claim == null || presence == null || region == null || owner == null ||
            owner.getServer() != server || owner.level() != level ||
            level.getEntity(owner.getUUID()) != owner ||
            !owner.getUUID().equals(reviewed.ownerId()) ||
            !owner.getUUID().equals(claim.authenticatedOwnerId()) ||
            presence.actor() != actor ||
            !reviewed.taskId().equals(claim.taskId()) ||
            !reviewed.objectiveId().equals(claim.objectiveId()) ||
            !reviewed.reviewId().equals(claim.reviewId()) ||
            !reviewed.companionId().equals(claim.companionId()) ||
            !reviewed.incarnationId().equals(claim.incarnationId()) ||
            !reviewed.ownerPlayerRef().equals(claim.ownerPlayerRef()) ||
            !reviewed.roomId().equals(claim.roomId()) ||
            !reviewed.sourceId().equals(claim.sourceId()) ||
            !reviewed.worldId().equals(claim.worldId()) ||
            !reviewed.center().equals(claim.center()) ||
            !reviewed.protectedMin().equals(claim.protectedMin()) ||
            !reviewed.protectedMax().equals(claim.protectedMax()) ||
            reviewed.radius() != claim.radius() ||
            !reviewed.worldName().equals(region.worldName()) ||
            !reviewed.dimensionId().equals(region.dimensionId()) ||
            !reviewed.incarnationId().equals(region.incarnationId()) ||
            reviewed.expiresAtTick() < region.expiresAtTick() ||
            claim.nowMs() > expiresAtMs ||
            !region.center().equals(reviewed.center()) ||
            !region.protectedMin().equals(reviewed.protectedMin()) ||
            !region.protectedMax().equals(reviewed.protectedMax()) ||
            region.radius() != reviewed.radius() ||
            region.maximumPlacements() != reviewed.maximumPlacements() ||
            region.maximumPlacements() != claim.maximumPlacements())
            throw new IllegalStateException(
                "companion_prepared_actor_claim_mismatch");
    }

    void clear(MinecraftServer currentServer) {
        requireServerThread(currentServer);
        if (server != currentServer) return;
        if (actor != null && !actor.isRemoved()) {
            actor.getNavigation().stop();
            // A prepared actor may already hold the owner's Survival kit.
            // Keep that actor inert and saved until the owner recovers every
            // item by interacting with it; discard would erase its container.
            if (!actor.hasCanonicalItems()) actor.discard();
        }
        server = null;
        level = null;
        actor = null;
        reviewed = null;
        expiresAtMs = 0;
    }

    /** The local owner stop key can dismiss an inert prepared actor even
     * before a mission session exists. A different player cannot dismiss it. */
    boolean clearForOwner(ServerPlayer player) {
        if (player == null || player.getServer() == null) return false;
        requireServerThread(player.getServer());
        if (server != player.getServer() || reviewed == null ||
            !reviewed.ownerId().equals(player.getUUID())) return false;
        clear(server);
        return true;
    }

    private boolean current() {
        return actor != null && !actor.isRemoved() && level != null &&
            reviewed != null &&
            actor.level() == level &&
            level.getEntity(actor.getUUID()) == actor &&
            level.getEntity(reviewed.ownerId()) instanceof ServerPlayer &&
            level.hasChunkAt(actor.blockPosition()) &&
            System.currentTimeMillis() < expiresAtMs &&
            level.getGameTime() < reviewed.expiresAtTick() &&
            actor.blockPosition().distSqr(reviewed.center()) <=
                (long) reviewed.radius() * reviewed.radius();
    }

    private Snapshot snapshot() {
        return new Snapshot(reviewed.taskId(), reviewed.objectiveId(),
            reviewed.reviewId(), reviewed.companionId(),
            reviewed.incarnationId(), reviewed.ownerId(),
            reviewed.ownerPlayerRef(), reviewed.worldId(), actor.getUUID(),
            actor.blockPosition(), reviewed.expiresAtTick(), expiresAtMs);
    }

    private static boolean valid(ServerLevel level, ServerPlayer owner,
        Reviewed request) {
        if (owner == null || request == null ||
            owner.getServer() != level.getServer() || owner.level() != level ||
            level.getEntity(owner.getUUID()) != owner ||
            !owner.getUUID().equals(request.ownerId()) ||
            !text(request.taskId()) || !text(request.objectiveId()) ||
            !text(request.reviewId()) || !text(request.companionId()) ||
            !text(request.incarnationId()) ||
            !CompanionObservedPlayerRef.matches(request.ownerPlayerRef(),
                request.roomId(), request.sourceId(), request.worldId(),
                owner.getUUID()) ||
            !level.getServer().getWorldData().getLevelName().equals(
                request.worldName()) ||
            !level.dimension().location().toString().equals(
                request.dimensionId()) ||
            request.center() == null || request.spawn() == null ||
            request.protectedMin() == null || request.protectedMax() == null ||
            request.radius() < 1 || request.radius() > 16 ||
            request.maximumPlacements() < 1 ||
            request.maximumPlacements() > 128 ||
            request.protectedMin().getX() > request.protectedMax().getX() ||
            request.protectedMin().getY() > request.protectedMax().getY() ||
            request.protectedMin().getZ() > request.protectedMax().getZ() ||
            request.expiresAtTick() <= level.getGameTime() ||
            request.expiresAtTick() - level.getGameTime() > 72_000 ||
            request.spawn().distSqr(request.center()) >
                (long) request.radius() * request.radius() ||
            owner.blockPosition().distSqr(request.center()) >
                (long) request.radius() * request.radius() ||
            !level.hasChunkAt(request.spawn()) ||
            !level.hasChunkAt(request.spawn().below()) ||
            !level.hasChunkAt(request.spawn().above()) ||
            !level.getBlockState(request.spawn()).isAir() ||
            !level.getBlockState(request.spawn().above()).isAir() ||
            !level.getFluidState(request.spawn()).isEmpty() ||
            !level.getFluidState(request.spawn().above()).isEmpty())
            return false;
        BlockPos ground = request.spawn().below();
        return level.getBlockState(ground).isFaceSturdy(level, ground,
            Direction.UP);
    }

    private static boolean text(String value) {
        return value != null && !value.isBlank() && value.length() <= 256;
    }

    private static void requireServerThread(MinecraftServer server) {
        if (server == null || !server.isSameThread())
            throw new IllegalStateException("companion_prepare_wrong_thread");
    }
}
