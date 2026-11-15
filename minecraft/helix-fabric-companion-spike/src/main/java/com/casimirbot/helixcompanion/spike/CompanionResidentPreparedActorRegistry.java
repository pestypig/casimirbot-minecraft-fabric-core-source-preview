package com.casimirbot.helixcompanion.spike;

import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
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
        Set<String> capabilities, long expiresAtMs) {
        Reviewed { capabilities = capabilities == null ? null :
            Set.copyOf(capabilities); }
    }

    record Snapshot(String sessionId, String reviewId, String worldId,
        String companionId, String incarnationId, UUID ownerId,
        UUID actorId, BlockPos position, long expiresAtMs) {
        CompanionResidentInstallInbox.Expected ticketExpected() {
            return new CompanionResidentInstallInbox.Expected(worldId,
                actorId, UUID.fromString(sessionId), reviewId);
        }
    }

    private MinecraftServer server;
    private ServerLevel level;
    private ServerPlayer owner;
    private SpikeCompanionEntity actor;
    private Reviewed reviewed;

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
        candidate.setPos(scope.spawn().getX() + 0.5,
            scope.spawn().getY(), scope.spawn().getZ() + 0.5);
        AABB protectedArea = new AABB(scope.protectedMin().getX(),
            scope.protectedMin().getY(), scope.protectedMin().getZ(),
            scope.protectedMax().getX() + 1,
            scope.protectedMax().getY() + 1,
            scope.protectedMax().getZ() + 1);
        if (candidate.getBoundingBox().intersects(protectedArea) ||
            !world.noCollision(candidate) || !world.addFreshEntity(candidate))
            throw new IllegalArgumentException("resident_actor_spawn_blocked");
        server = current;
        level = world;
        owner = player;
        actor = candidate;
        reviewed = scope;
        return snapshot();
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
        if (!current()) clear(currentServer);
    }

    boolean clearForOwner(ServerPlayer player) {
        if (player == null || player.getServer() == null) return false;
        requireServerThread(player.getServer());
        if (server != player.getServer() || reviewed == null ||
            !reviewed.ownerId().equals(player.getUUID())) return false;
        clear(server);
        return true;
    }

    void clear(MinecraftServer currentServer) {
        requireServerThread(currentServer);
        if (server != currentServer) return;
        if (actor != null && !actor.isRemoved()) {
            actor.getNavigation().stop();
            // Keep a kit-bearing actor in the world for owner recovery.
            if (!actor.hasCanonicalItems()) actor.discard();
        }
        server = null;
        level = null;
        owner = null;
        actor = null;
        reviewed = null;
    }

    private Snapshot snapshot() {
        return new Snapshot(reviewed.sessionId(), reviewed.reviewId(),
            reviewed.worldId(), reviewed.companionId(),
            reviewed.incarnationId(), reviewed.ownerId(), actor.getUUID(),
            actor.blockPosition(), reviewed.expiresAtMs());
    }

    private boolean current() {
        return reviewed != null && owner != null && level != null &&
            actor != null && !actor.isRemoved() &&
            System.currentTimeMillis() < reviewed.expiresAtMs() &&
            owner.getServer() == server && owner.level() == level &&
            level.getEntity(owner.getUUID()) == owner &&
            actor.level() == level && level.getEntity(actor.getUUID()) == actor &&
            level.hasChunkAt(actor.blockPosition());
    }

    private static boolean valid(ServerLevel world, ServerPlayer player,
        Reviewed scope) {
        long now = System.currentTimeMillis();
        if (player == null || scope == null || scope.ownerId() == null ||
            scope.spawn() == null || scope.protectedMin() == null ||
            scope.protectedMax() == null ||
            scope.capabilities() == null ||
            scope.capabilities().isEmpty() ||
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
            scope.protectedMin().getZ() > scope.protectedMax().getZ() ||
            !world.hasChunkAt(scope.spawn()) ||
            !world.hasChunkAt(scope.spawn().above()) ||
            !world.hasChunkAt(scope.spawn().below()) ||
            !world.getBlockState(scope.spawn()).isAir() ||
            !world.getBlockState(scope.spawn().above()).isAir() ||
            !world.getFluidState(scope.spawn()).isEmpty() ||
            !world.getFluidState(scope.spawn().above()).isEmpty()) return false;
        try { UUID.fromString(scope.sessionId()); }
        catch (RuntimeException invalid) { return false; }
        BlockPos ground = scope.spawn().below();
        return text(scope.reviewId()) && text(scope.worldId()) &&
            text(scope.companionId()) && text(scope.incarnationId()) &&
            text(scope.hostedRoomId()) && text(scope.localRoomId()) &&
            text(scope.sourceId()) &&
            CompanionObservedPlayerRef.matches(scope.ownerPlayerRef(),
                scope.hostedRoomId(), scope.sourceId(), scope.worldId(),
                player.getUUID()) &&
            scope.capabilities().stream().allMatch(value -> Set.of(
                "follow", "navigate", "inventory", "receive_items",
                "return_items", "native_place", "command_build")
                    .contains(value)) &&
            world.getBlockState(ground).isFaceSturdy(world, ground,
                Direction.UP);
    }

    private static boolean text(String value) {
        return value != null && !value.isBlank() && value.length() <= 256;
    }

    private static void requireServerThread(MinecraftServer server) {
        if (server == null || !server.isSameThread())
            throw new IllegalStateException("resident_actor_wrong_thread");
    }
}
