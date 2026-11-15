package com.casimirbot.helixcompanion.spike;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.GameType;
import net.minecraft.world.phys.Vec3;

/**
 * Private server-thread transfer of one owner-thrown, existing cobblestone
 * item entity into the visible companion's canonical Survival inventory.
 * A future authenticated transport must supply the reviewed owner/region.
 * This class registers no pickup listener, packet, command, or HTTP route.
 */
public final class CompanionWorldKitPickup {
    public record Receipt(String transactionId, UUID ownerId, UUID itemEntityId,
        int itemCountBefore, int itemCountAfter, long measuredAtTick,
        CompanionInventoryCustody.Receipt custody) {}

    private final CompanionPresenceRuntime presence;
    private final CompanionInventoryCustody custody;
    private final ServerLevel level;
    private final CompanionSurvivalPlacement.Region region;
    private final UUID ownerId;
    private final Map<String, Receipt> settled = new HashMap<>();
    private final Map<String, Receipt> ownerOffers = new HashMap<>();
    private final Map<String, String> fingerprints = new HashMap<>();
    private int pickedUp;

    public CompanionWorldKitPickup(CompanionPresenceRuntime presence,
        CompanionInventoryCustody custody, ServerLevel level,
        CompanionSurvivalPlacement.Region region, UUID ownerId) {
        this.presence = Objects.requireNonNull(presence);
        this.custody = Objects.requireNonNull(custody);
        this.level = Objects.requireNonNull(level);
        this.region = Objects.requireNonNull(region);
        this.ownerId = Objects.requireNonNull(ownerId);
        requireServerThread();
        if (region.center() == null || region.radius() <= 0 || region.radius() > 16 ||
            !presence.incarnationId().equals(region.incarnationId()) ||
            presence.actor().level() != level ||
            !level.getServer().getWorldData().getLevelName().equals(region.worldName()) ||
            !level.dimension().location().toString().equals(region.dimensionId()))
            throw new IllegalArgumentException("companion_kit_scope_invalid");
    }

    public Receipt pickup(String transactionId,
        CompanionPresenceRuntime.ActionLease action, long expectedCustodyRevision,
        ItemEntity item, int requestedCount) {
        requireServerThread();
        if (transactionId == null || transactionId.isBlank() || item == null)
            throw new IllegalArgumentException("companion_kit_request_invalid");
        String fingerprint = item.getUUID() + ":" + requestedCount + ":" +
            expectedCustodyRevision;
        String prior = fingerprints.get(transactionId);
        if (prior != null && !prior.equals(fingerprint))
            throw new IllegalArgumentException("companion_kit_transaction_reused");
        Receipt replay = settled.get(transactionId);
        if (replay != null) return replay;
        long tick = level.getGameTime();
        if (!presence.checkAction(action, tick).current() ||
            tick >= region.expiresAtTick() || item.isRemoved() ||
            item.level() != level || !level.hasChunkAt(item.blockPosition()) ||
            item.blockPosition().distSqr(region.center()) >
                (long) region.radius() * region.radius() ||
            presence.actor().distanceToSqr(item) > 2.5D * 2.5D ||
            insideProtectedBox(item.blockPosition()))
            throw new IllegalStateException("companion_kit_pickup_not_current");
        Entity thrower = item.getOwner();
        if (thrower == null || !ownerId.equals(thrower.getUUID()) ||
            thrower.level() != level)
            throw new IllegalStateException("companion_kit_owner_mismatch");
        ItemStack before = item.getItem().copy();
        if (!before.is(Items.COBBLESTONE) || requestedCount < 1 ||
            requestedCount > 64 || before.getCount() != requestedCount ||
            receipts().size() >= 3 || pickedUp + requestedCount > 192)
            throw new IllegalStateException("companion_kit_item_invalid");

        SimpleContainer source = new SimpleContainer(1);
        source.setItem(0, before.copy());
        fingerprints.put(transactionId, fingerprint);
        boolean[] physicalChanged = { false };
        CompanionInventoryCustody.Receipt custodyReceipt;
        try {
            custodyReceipt = custody.pickup(transactionId, action,
                expectedCustodyRevision, source, 0, requestedCount, () -> {
                    if (item.isRemoved() || item.level() != level ||
                        item.getOwner() == null ||
                        !ownerId.equals(item.getOwner().getUUID()) ||
                        !sameStack(item.getItem(), before)) return false;
                    item.setItem(source.getItem(0).copy());
                    physicalChanged[0] = true;
                    return true;
                });
        } catch (RuntimeException failure) {
            if (physicalChanged[0]) {
                // The source entity is not discarded until custody commits,
                // so a failed commit can restore its exact prestate here.
                if (item.isRemoved())
                    throw new IllegalStateException("companion_kit_outcome_uncertain", failure);
                item.setItem(before);
            }
            fingerprints.remove(transactionId);
            throw failure;
        }
        int afterCount = source.getItem(0).getCount();
        if (afterCount == 0) item.discard();
        Receipt receipt = new Receipt(transactionId, ownerId, item.getUUID(),
            before.getCount(), afterCount, level.getGameTime(), custodyReceipt);
        pickedUp += requestedCount;
        settled.put(transactionId, receipt);
        return receipt;
    }

    public int pickedUp() { return pickedUp; }
    Receipt offeredReceipt(String transactionId) {
        return ownerOffers.get(transactionId);
    }

    /** A direct owner action can supply a stack without moving the player out
     * of a protected shelter. The server debits the Survival slot, creates an
     * owner-attributed item beside the safe actor, and settles the same
     * physical pickup before returning to the tick loop. A failed pickup
     * restores the slot whenever its outcome is still known. */
    public Receipt offerFromOwnerInventory(String transactionId,
        CompanionPresenceRuntime.ActionLease action,
        long expectedCustodyRevision, ServerPlayer owner) {
        requireServerThread();
        if (transactionId == null || transactionId.isBlank() ||
            transactionId.length() > 128 || owner == null ||
            !ownerId.equals(owner.getUUID()) || owner.level() != level ||
            owner.gameMode.getGameModeForPlayer() != GameType.SURVIVAL ||
            owner.blockPosition().distSqr(region.center()) >
                (long) region.radius() * region.radius())
            throw new IllegalStateException("companion_kit_offer_owner_invalid");
        Receipt replay = ownerOffers.get(transactionId);
        if (replay != null) return replay;
        BlockPos actorPos = presence.actor().blockPosition();
        BlockPos ground = actorPos.below();
        if (receipts().size() >= 3 || level.getGameTime() >= region.expiresAtTick() ||
            !level.hasChunkAt(actorPos) || !level.hasChunkAt(ground) ||
            actorPos.distSqr(region.center()) >
                (long) region.radius() * region.radius() ||
            insideProtectedBox(actorPos) ||
            !level.getBlockState(actorPos).isAir() ||
            !level.getBlockState(actorPos.above()).isAir() ||
            !level.getFluidState(actorPos).isEmpty() ||
            !level.getBlockState(ground).isFaceSturdy(level, ground, Direction.UP))
            throw new IllegalStateException("companion_kit_offer_site_unsafe");
        int available = 0;
        int selectedSlot = -1;
        int selectedCount = 0;
        for (int slot = 0; slot < 36; slot++) {
            ItemStack stack = owner.getInventory().getItem(slot);
            if (!stack.is(Items.COBBLESTONE)) continue;
            available += stack.getCount();
            if (stack.getCount() > selectedCount) {
                selectedSlot = slot;
                selectedCount = stack.getCount();
            }
        }
        if (selectedSlot < 0 || selectedCount < 1 || selectedCount > 64 ||
            pickedUp + available < region.maximumPlacements() ||
            pickedUp + selectedCount > 192)
            throw new IllegalStateException("companion_kit_offer_insufficient");
        long initialCustodyRevision = custody.revision();
        ItemStack before = owner.getInventory().getItem(selectedSlot).copy();
        ItemEntity item = new ItemEntity(level, presence.actor().getX(),
            presence.actor().getY() + 0.25D, presence.actor().getZ(),
            before.copy());
        item.setThrower(owner);
        item.setDeltaMovement(Vec3.ZERO);
        if (!level.addFreshEntity(item))
            throw new IllegalStateException("companion_kit_offer_spawn_failed");
        owner.getInventory().setItem(selectedSlot, ItemStack.EMPTY);
        try {
            Receipt receipt = pickup(transactionId, action,
                expectedCustodyRevision, item, selectedCount);
            ownerOffers.put(transactionId, receipt);
            return receipt;
        } catch (RuntimeException failure) {
            if (!item.isRemoved() && sameStack(item.getItem(), before) &&
                owner.getInventory().getItem(selectedSlot).isEmpty() &&
                custody.revision() == initialCustodyRevision) {
                item.discard();
                owner.getInventory().setItem(selectedSlot, before);
                throw failure;
            }
            throw new IllegalStateException("companion_kit_offer_outcome_uncertain",
                failure);
        }
    }
    /** Cheap server-thread filter for the installed session's nearby pickup
     * loop. The transfer repeats every check under its one-use action lease. */
    boolean eligibleNearby(ItemEntity item) {
        requireServerThread();
        if (receipts().size() >= 3 || item == null || item.isRemoved() ||
            item.level() != level || !level.hasChunkAt(item.blockPosition()) ||
            item.blockPosition().distSqr(region.center()) >
                (long) region.radius() * region.radius() ||
            presence.actor().distanceToSqr(item) > 2.5D * 2.5D ||
            insideProtectedBox(item.blockPosition()) ||
            !item.getItem().is(Items.COBBLESTONE) ||
            item.getItem().getCount() < 1 ||
            item.getItem().getCount() > 64) return false;
        Entity thrower = item.getOwner();
        return thrower != null && ownerId.equals(thrower.getUUID()) &&
            thrower.level() == level;
    }
    public List<Receipt> receipts() {
        return settled.values().stream()
            .sorted(java.util.Comparator.comparing(Receipt::transactionId))
            .toList();
    }
    UUID ownerId() { return ownerId; }

    public boolean boundTo(CompanionPresenceRuntime expectedPresence,
        CompanionInventoryCustody expectedCustody, ServerLevel expectedLevel,
        CompanionSurvivalPlacement.Region expectedRegion) {
        return presence == expectedPresence && custody == expectedCustody &&
            level == expectedLevel && region.equals(expectedRegion);
    }

    private boolean insideProtectedBox(BlockPos pos) {
        BlockPos min = region.protectedMin();
        BlockPos max = region.protectedMax();
        if (min == null || max == null || min.getX() > max.getX() ||
            min.getY() > max.getY() || min.getZ() > max.getZ()) return true;
        return pos.getX() >= min.getX() && pos.getX() <= max.getX() &&
            pos.getY() >= min.getY() && pos.getY() <= max.getY() &&
            pos.getZ() >= min.getZ() && pos.getZ() <= max.getZ();
    }

    private static boolean sameStack(ItemStack actual, ItemStack expected) {
        return actual.getCount() == expected.getCount() &&
            ItemStack.isSameItemSameComponents(actual, expected);
    }

    private void requireServerThread() {
        if (!level.getServer().isSameThread())
            throw new IllegalStateException("companion_kit_wrong_thread");
    }
}
