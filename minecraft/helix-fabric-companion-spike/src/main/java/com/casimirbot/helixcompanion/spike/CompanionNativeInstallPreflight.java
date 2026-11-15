package com.casimirbot.helixcompanion.spike;

import java.util.Objects;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

/** Final live-world check for an owner-reviewed claim. A future installer
 * must call this on the server thread after claim admission and immediately
 * before installing the native session. It neither issues a grant nor spawns
 * an actor. */
final class CompanionNativeInstallPreflight {
    private CompanionNativeInstallPreflight() {}

    static void requireCurrent(MinecraftServer server, ServerLevel level,
        ServerPlayer owner, CompanionPresenceRuntime presence,
        CompanionInventoryCustody custody, CompanionWorldKitPickup kit,
        CompanionSurvivalPlacement.Region region,
        CompanionLocalClaimAdmission.Expected expected) {
        try {
            Objects.requireNonNull(server);
            Objects.requireNonNull(level);
            Objects.requireNonNull(owner);
            Objects.requireNonNull(presence);
            Objects.requireNonNull(custody);
            Objects.requireNonNull(kit);
            Objects.requireNonNull(region);
            Objects.requireNonNull(expected);
            SpikeCompanionEntity actor = presence.actor();
            if (!server.isSameThread() || level.getServer() != server ||
                owner.getServer() != server || owner.level() != level ||
                level.getEntity(owner.getUUID()) != owner ||
                !owner.getUUID().equals(expected.authenticatedOwnerId()) ||
                !CompanionObservedPlayerRef.matches(
                    expected.ownerPlayerRef(), expected.roomId(),
                    expected.sourceId(), expected.worldId(), owner.getUUID()) ||
                !presence.active() || actor == null || actor.isRemoved() ||
                actor.level() != level ||
                level.getEntity(actor.getUUID()) != actor ||
                !level.hasChunkAt(actor.blockPosition()) ||
                !expected.companionId().equals(presence.companionId()) ||
                !expected.incarnationId().equals(presence.incarnationId()) ||
                !kit.ownerId().equals(owner.getUUID()) ||
                !kit.boundTo(presence, custody, level, region) ||
                !expected.reviewId().equals(region.reviewId()) ||
                !expected.center().equals(region.center()) ||
                expected.radius() != region.radius() ||
                expected.maximumPlacements() != region.maximumPlacements() ||
                !expected.protectedMin().equals(region.protectedMin()) ||
                !expected.protectedMax().equals(region.protectedMax()) ||
                !server.getWorldData().getLevelName().equals(region.worldName()) ||
                !level.dimension().location().toString().equals(
                    region.dimensionId()) ||
                level.getGameTime() >= region.expiresAtTick() ||
                actor.blockPosition().distSqr(region.center()) >
                    (long) region.radius() * region.radius())
                throw new IllegalArgumentException();
        } catch (RuntimeException rejected) {
            throw new IllegalArgumentException(
                "companion_install_world_not_current");
        }
    }
}
