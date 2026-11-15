package com.casimirbot.helixcompanion.spike;

import com.mojang.authlib.GameProfile;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

/** Private native C4 placement candidate. A detached Survival mechanics subject
 * performs the vanilla use-on-block operation; only the visible companion owns
 * location, inventory and effects. This class has no command or mining path. */
public final class CompanionSurvivalPlacement {
    private CompanionSurvivalPlacement() {}

    public record Region(
        String reviewId,
        String worldName,
        String dimensionId,
        String incarnationId,
        BlockPos center,
        int radius,
        BlockPos protectedMin,
        BlockPos protectedMax,
        int maximumPlacements,
        long expiresAtTick
    ) {}

    /** The resident session has no travel or placement-count ceiling. Its
     * reviewed world, protected player box, expiry and short action lease
     * remain mandatory for every individual placement. */
    public record ResidentRegion(
        String reviewId,
        String worldName,
        String dimensionId,
        String incarnationId,
        BlockPos protectedMin,
        BlockPos protectedMax,
        long expiresAtTick
    ) {}

    public record Result(
        boolean applied,
        String outcome,
        BlockPos target,
        int countBefore,
        int countAfter,
        boolean blockMatchesAfter,
        CompanionInventoryCustody.PlacementReceipt custodyReceipt
    ) {}

    public static Result attempt(
        String transactionId,
        CompanionPresenceRuntime presence,
        CompanionPresenceRuntime.ActionLease lease,
        CompanionInventoryCustody custody,
        long expectedCustodyRevision,
        Region region,
        int priorPlacementCount,
        int inventorySlot,
        ServerLevel level,
        BlockPos target,
        BlockState expectedBefore
    ) {
        if (!validRegion(region)) return denied("placement_grant_invalid", target);
        return attemptChecked(transactionId, presence, lease, custody,
            expectedCustodyRevision, region.worldName(), region.dimensionId(),
            region.incarnationId(), region.protectedMin(), region.protectedMax(),
            region.expiresAtTick(), region.center(), region.radius(),
            region.maximumPlacements(), priorPlacementCount, Items.COBBLESTONE,
            inventorySlot, level, target, expectedBefore);
    }

    public static Result attemptResident(
        String transactionId,
        CompanionPresenceRuntime presence,
        CompanionPresenceRuntime.ActionLease lease,
        CompanionInventoryCustody custody,
        long expectedCustodyRevision,
        ResidentRegion region,
        Item requiredItem,
        int inventorySlot,
        ServerLevel level,
        BlockPos target,
        BlockState expectedBefore
    ) {
        if (!validResidentRegion(region) || !(requiredItem instanceof BlockItem))
            return denied("placement_grant_invalid", target);
        return attemptChecked(transactionId, presence, lease, custody,
            expectedCustodyRevision, region.worldName(), region.dimensionId(),
            region.incarnationId(), region.protectedMin(), region.protectedMax(),
            region.expiresAtTick(), null, 0, 0, 0, requiredItem,
            inventorySlot, level, target, expectedBefore);
    }

    private static Result attemptChecked(
        String transactionId,
        CompanionPresenceRuntime presence,
        CompanionPresenceRuntime.ActionLease lease,
        CompanionInventoryCustody custody,
        long expectedCustodyRevision,
        String worldName,
        String dimensionId,
        String incarnationId,
        BlockPos protectedMin,
        BlockPos protectedMax,
        long expiresAtTick,
        BlockPos center,
        int radius,
        int maximumPlacements,
        int priorPlacementCount,
        Item requiredItem,
        int inventorySlot,
        ServerLevel level,
        BlockPos target,
        BlockState expectedBefore
    ) {
        if (target == null || expectedBefore == null)
            return denied("placement_target_invalid", target);
        boolean bounded = center != null;
        Block expectedBlock = ((BlockItem) requiredItem).getBlock();
        SpikeCompanionEntity actor = presence.actor();
        long tick = level.getGameTime();
        if (!presence.checkAction(lease, tick).current() ||
            !lease.actorIncarnationId().equals(incarnationId) ||
            tick >= expiresAtTick || bounded &&
              (radius <= 0 || radius > 16 || maximumPlacements <= 0 ||
               maximumPlacements > 128 || priorPlacementCount >= maximumPlacements)) {
            return denied("placement_grant_not_current", target);
        }
        if (!level.getServer().getWorldData().getLevelName().equals(worldName) ||
            !level.dimension().location().toString().equals(dimensionId) ||
            actor.level() != level) {
            return denied("placement_world_mismatch", target);
        }
        if (bounded && target.distSqr(center) > (long) radius * radius ||
            inBox(target, protectedMin, protectedMax)) {
            return denied("placement_target_out_of_grant", target);
        }
        if (!level.hasChunkAt(target) || !level.hasChunkAt(target.below())) {
            return denied("placement_chunk_unloaded", target);
        }
        if (actor.position().distanceToSqr(Vec3.atCenterOf(target)) > 4.5D * 4.5D) {
            return denied("placement_target_out_of_reach", target);
        }
        BlockState before = level.getBlockState(target);
        if (!before.equals(expectedBefore) || !before.canBeReplaced()) {
            return denied("placement_target_changed", target);
        }
        List<LivingEntity> occupants = level.getEntitiesOfClass(
            LivingEntity.class, new AABB(target), entity -> entity.isAlive()
        );
        if (!occupants.isEmpty()) return denied("placement_entity_collision", target);
        if (inventorySlot < 0 || inventorySlot >= actor.canonicalInventory().getContainerSize()) {
            return denied("placement_slot_denied", target);
        }
        ItemStack canonicalBefore = actor.canonicalInventory().getItem(inventorySlot).copy();
        if (!canonicalBefore.is(requiredItem) || canonicalBefore.getCount() < 1) {
            return denied("placement_kit_insufficient", target);
        }
        BlockHitResult hit = supportHit(level, target);
        if (hit == null) return denied("placement_support_missing", target);

        UUID profileId = UUID.nameUUIDFromBytes(
            ("helix-companion-placement:" + lease.companionId()).getBytes(StandardCharsets.UTF_8)
        );
        ServerPlayer subject = new ServerPlayer(level.getServer(), level,
            new GameProfile(profileId, "HelixPlace"), ClientInformation.createDefault());
        subject.gameMode.changeGameModeForPlayer(GameType.SURVIVAL);
        subject.setPos(actor.getX(), actor.getY(), actor.getZ());
        subject.setOnGround(actor.onGround());
        subject.connection = new ServerGamePacketListenerImpl(
            level.getServer(), new BoundedPacketSinkConnection(64), subject,
            CommonListenerCookie.createInitial(subject.getGameProfile(), false)
        );
        if (!level.mayInteract(subject, target) ||
            subject.blockActionRestricted(level, target, GameType.SURVIVAL)) {
            return denied("placement_world_protected", target);
        }
        ItemStack working = canonicalBefore.copyWithCount(1);
        subject.setItemInHand(InteractionHand.MAIN_HAND, working);
        try {
            CompanionInventoryCustody.PlacementReceipt receipt = custody.settlePlacement(
                transactionId, lease, expectedCustodyRevision, inventorySlot,
                canonicalBefore, requiredItem,
                () -> {
                    InteractionResult result = subject.gameMode.useItemOn(
                        subject, level, working, InteractionHand.MAIN_HAND, hit
                    );
                    return result.consumesAction() && level.getBlockState(target).is(expectedBlock)
                        && working.getCount() == 0;
                }
            );
            return new Result(true, receipt.replayed() ? "placement_replayed" : "placed",
                target, receipt.itemCountBefore(), receipt.itemCountAfter(),
                level.getBlockState(target).is(expectedBlock), receipt);
        } catch (RuntimeException rejected) {
            // Vanilla use-on-block may have changed neighboring blocks or
            // fired mod callbacks before settlement failed. Replacing one
            // block here would invent a rollback receipt. Leave the measured
            // state for an owner-reviewed reconciliation; never retry this tx.
            boolean worldChanged = !level.getBlockState(target).equals(before);
            String code = rejected instanceof CompanionInventoryCustody.CustodyException custodyFailure
                ? custodyFailure.code() : "placement_native_rejected";
            return new Result(false, worldChanged ? "placement_outcome_uncertain" : code,
                target, canonicalBefore.getCount(),
                actor.canonicalInventory().getItem(inventorySlot).getCount(),
                level.getBlockState(target).is(expectedBlock), null);
        }
    }

    private static BlockHitResult supportHit(ServerLevel level, BlockPos target) {
        for (Direction face : List.of(Direction.UP, Direction.NORTH, Direction.SOUTH,
            Direction.EAST, Direction.WEST, Direction.DOWN)) {
            BlockPos support = target.relative(face.getOpposite());
            if (!level.hasChunkAt(support)) continue;
            if (!level.getBlockState(support).isFaceSturdy(level, support, face)) continue;
            Vec3 hit = Vec3.atCenterOf(support).add(
                face.getStepX() * 0.5D, face.getStepY() * 0.5D, face.getStepZ() * 0.5D
            );
            return new BlockHitResult(hit, face, support, false);
        }
        return null;
    }

    private static boolean inBox(BlockPos pos, BlockPos min, BlockPos max) {
        return pos.getX() >= min.getX() && pos.getX() <= max.getX()
            && pos.getY() >= min.getY() && pos.getY() <= max.getY()
            && pos.getZ() >= min.getZ() && pos.getZ() <= max.getZ();
    }

    private static boolean validRegion(Region region) {
        if (region == null || region.reviewId() == null || region.reviewId().isBlank() ||
            region.worldName() == null || region.worldName().isBlank() ||
            region.dimensionId() == null || region.dimensionId().isBlank() ||
            region.incarnationId() == null || region.incarnationId().isBlank() ||
            region.center() == null || region.protectedMin() == null ||
            region.protectedMax() == null) return false;
        BlockPos min = region.protectedMin();
        BlockPos max = region.protectedMax();
        return min.getX() <= max.getX() && min.getY() <= max.getY() &&
            min.getZ() <= max.getZ();
    }

    private static boolean validResidentRegion(ResidentRegion region) {
        if (region == null || region.reviewId() == null || region.reviewId().isBlank() ||
            region.worldName() == null || region.worldName().isBlank() ||
            region.dimensionId() == null || region.dimensionId().isBlank() ||
            region.incarnationId() == null || region.incarnationId().isBlank() ||
            region.protectedMin() == null || region.protectedMax() == null ||
            region.expiresAtTick() <= 0) return false;
        BlockPos min = region.protectedMin();
        BlockPos max = region.protectedMax();
        return min.getX() <= max.getX() && min.getY() <= max.getY() &&
            min.getZ() <= max.getZ();
    }

    private static Result denied(String code, BlockPos target) {
        return new Result(false, code, target, -1, -1, false, null);
    }
}
