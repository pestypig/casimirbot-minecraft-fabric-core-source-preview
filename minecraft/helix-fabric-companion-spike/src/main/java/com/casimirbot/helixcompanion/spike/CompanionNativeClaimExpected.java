package com.casimirbot.helixcompanion.spike;

import java.util.Objects;
import java.util.UUID;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

/** Joins independently prepared native facts to the one-use install ticket.
 * Nothing in the HTTP claim response may supply an expected identity. */
final class CompanionNativeClaimExpected {
    private CompanionNativeClaimExpected() {}

    /** Production entrypoint: fetch actor, region, and selected source on
     * the game server thread immediately before inspecting the claim reply. */
    static CompanionLocalClaimAdmission.Expected fromCurrent(
        CompanionNativeInstallInbox.Ticket ticket,
        CompanionPreparedActorRegistry registry, MinecraftServer server,
        ServerPlayer connectedOwner, long nowMs) {
        try {
            Objects.requireNonNull(registry);
            Objects.requireNonNull(server);
            Objects.requireNonNull(connectedOwner);
            if (!server.isSameThread() ||
                connectedOwner.getServer() != server ||
                server.getPlayerList().getPlayer(
                    connectedOwner.getUUID()) != connectedOwner)
                throw new IllegalArgumentException();
            CompanionPreparedActorRegistry.Snapshot prepared =
                registry.inspect();
            CompanionSurvivalPlacement.Region region =
                registry.regionForInstall();
            CompanionActorPreparationPump.Source source =
                CompanionActorPreparationPump.Source.read(server);
            if (prepared == null ||
                !source.worldId().equals(prepared.worldId()))
                throw new IllegalArgumentException();
            return from(ticket, prepared, region, source.roomId(),
                source.sourceId(), connectedOwner.getUUID(), nowMs);
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException(
                "companion_claim_expected_not_current");
        }
    }

    static CompanionLocalClaimAdmission.Expected from(
        CompanionNativeInstallInbox.Ticket ticket,
        CompanionPreparedActorRegistry.Snapshot prepared,
        CompanionSurvivalPlacement.Region region,
        String currentRoomId, String currentSourceId,
        UUID connectedOwnerId, long nowMs) {
        try {
            Objects.requireNonNull(ticket);
            Objects.requireNonNull(prepared);
            Objects.requireNonNull(region);
            Objects.requireNonNull(connectedOwnerId);
            CompanionNativeInstallInbox.ClaimBinding binding =
                Objects.requireNonNull(ticket.claimBinding());
            if (nowMs < 0 || !ticket.matchesPrepared(prepared) ||
                !connectedOwnerId.equals(prepared.ownerId()) ||
                nowMs >= prepared.expiresAtMs() ||
                !prepared.reviewId().equals(region.reviewId()) ||
                !prepared.incarnationId().equals(region.incarnationId()) ||
                prepared.expiresAtTick() < region.expiresAtTick() ||
                region.center() == null || region.protectedMin() == null ||
                region.protectedMax() == null ||
                prepared.position() == null ||
                region.radius() < 1 || region.radius() > 16 ||
                region.maximumPlacements() < 1 ||
                region.maximumPlacements() > 128 ||
                prepared.position().distSqr(region.center()) >
                    (long) region.radius() * region.radius() ||
                !CompanionObservedPlayerRef.matches(
                    prepared.ownerPlayerRef(), currentRoomId,
                    currentSourceId, prepared.worldId(), connectedOwnerId))
                throw new IllegalArgumentException();
            return new CompanionLocalClaimAdmission.Expected(
                binding.grantId(), binding.nativeOwnerGrantId(),
                prepared.taskId(), prepared.objectiveId(),
                prepared.companionId(), prepared.incarnationId(),
                prepared.ownerPlayerRef(), prepared.worldId(),
                binding.sourceBindingId(), currentRoomId, currentSourceId,
                connectedOwnerId, prepared.reviewId(), region.center(),
                region.protectedMin(), region.protectedMax(),
                region.radius(), region.maximumPlacements(),
                binding.codexReleaseId(), binding.responsesReleaseId(),
                binding.responsesBudgetCeilingMicros(), nowMs);
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException(
                "companion_claim_expected_not_current");
        }
    }
}
