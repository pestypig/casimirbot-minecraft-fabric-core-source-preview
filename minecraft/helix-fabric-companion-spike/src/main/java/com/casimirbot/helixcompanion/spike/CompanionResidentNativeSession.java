package com.casimirbot.helixcompanion.spike;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.LongSupplier;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.AABB;

/** Native resident effect core. It has no command, packet, or HTTP entry point;
 * an authenticated EXE bridge must verify the exact reviewed session before
 * installing it and before refreshing its short lease. */
public final class CompanionResidentNativeSession {
    public enum Capability {
        INVENTORY, RECEIVE_ITEMS, RETURN_ITEMS, NATIVE_PLACE, FOLLOW,
        NAVIGATE, COMMAND_BUILD
    }

    public record Scope(String sessionId, String reviewId, String worldId,
        String worldName, String dimensionId, String incarnationId,
        UUID ownerId, BlockPos protectedMin, BlockPos protectedMax,
        long expiresAtMs, long expiresAtTick, Set<Capability> capabilities) {
        public Scope {
            capabilities = capabilities == null ? null : Set.copyOf(capabilities);
        }
    }

    private final ServerLevel level;
    private final ServerPlayer owner;
    private final CompanionPresenceRuntime presence;
    private final CompanionInventoryCustody custody;
    private final Scope scope;
    private final CompanionNativeAdmissionLease lease;
    private final CompanionFollowController movement;
    private final Map<String, Object> settled = new HashMap<>();
    private final Map<String, String> fingerprints = new HashMap<>();
    private boolean held = true;
    private boolean stopped;
    private String movingEffectId;
    private BlockPos movingTarget;

    public CompanionResidentNativeSession(ServerLevel level,
        ServerPlayer owner, CompanionPresenceRuntime presence,
        CompanionInventoryCustody custody, Scope scope,
        LongSupplier nowMs) {
        this.level = Objects.requireNonNull(level);
        this.owner = Objects.requireNonNull(owner);
        this.presence = Objects.requireNonNull(presence);
        this.custody = Objects.requireNonNull(custody);
        this.scope = Objects.requireNonNull(scope);
        requireServerThread();
        if (blank(scope.sessionId()) || blank(scope.reviewId()) ||
            blank(scope.worldId()) || blank(scope.worldName()) ||
            blank(scope.dimensionId()) || blank(scope.incarnationId()) ||
            scope.ownerId() == null || scope.protectedMin() == null ||
            scope.protectedMax() == null || scope.capabilities() == null ||
            scope.capabilities().isEmpty() ||
            scope.protectedMin().getX() > scope.protectedMax().getX() ||
            scope.protectedMin().getY() > scope.protectedMax().getY() ||
            scope.protectedMin().getZ() > scope.protectedMax().getZ() ||
            scope.expiresAtMs() <= nowMs.getAsLong() ||
            scope.expiresAtTick() <= level.getGameTime() ||
            !scope.ownerId().equals(owner.getUUID()) ||
            !scope.incarnationId().equals(presence.incarnationId()) ||
            !level.getServer().getWorldData().getLevelName().equals(scope.worldName()) ||
            !level.dimension().location().toString().equals(scope.dimensionId()) ||
            owner.level() != level || presence.actor().level() != level ||
            !presence.active())
            throw new IllegalArgumentException("resident_native_scope_invalid");
        this.lease = new CompanionNativeAdmissionLease(scope.expiresAtMs(),
            nowMs, level.getServer()::isSameThread);
        this.movement = new CompanionFollowController(presence,
            CompanionFollowController.RESIDENT_PROFILE);
    }

    public Scope scope() { return scope; }
    public boolean held() { return held; }
    public boolean stopped() { return stopped; }

    /** Read on the server thread immediately before a resident command is
     * dispatched by the separate Fabric sensor. Direct owner Stop clears this
     * lease on the same thread, so an already queued command cannot pass later. */
    boolean admitsCommandBuild(String sessionId, String worldId,
        String commandText) {
        requireServerThread();
        if (stopped || held ||
            !scope.capabilities().contains(Capability.COMMAND_BUILD) ||
            !scope.sessionId().equals(sessionId) ||
            !scope.worldId().equals(worldId) ||
            !identityCurrent() || !lease.effectsAllowed()) return false;
        String[] parts = commandText == null ? new String[0] :
            commandText.trim().split("\\s+");
        boolean single = parts.length == 6 && "setblock".equals(parts[0]);
        boolean volume = parts.length == 9 && "fill".equals(parts[0]);
        if (!single && !volume) return false;
        int blockIndex = single ? 4 : 7;
        if (!parts[blockIndex].matches(
            "[a-z0-9_.-]+:[a-z0-9_./-]+") ||
            !"replace".equals(parts[blockIndex + 1])) return false;
        try {
            BlockPos from = new BlockPos(Integer.parseInt(parts[1]),
                Integer.parseInt(parts[2]), Integer.parseInt(parts[3]));
            BlockPos to = single ? from : new BlockPos(
                Integer.parseInt(parts[4]), Integer.parseInt(parts[5]),
                Integer.parseInt(parts[6]));
            if (from.getX() > to.getX() || from.getY() > to.getY() ||
                from.getZ() > to.getZ()) return false;
            long width = (long) to.getX() - from.getX() + 1;
            long height = (long) to.getY() - from.getY() + 1;
            long depth = (long) to.getZ() - from.getZ() + 1;
            if (width > 32_768 || height > 32_768 || depth > 32_768 ||
                width * height * depth > 32_768 ||
                level.isOutsideBuildHeight(from) ||
                level.isOutsideBuildHeight(to) ||
                !level.getWorldBorder().isWithinBounds(from) ||
                !level.getWorldBorder().isWithinBounds(to)) return false;
            for (int chunkX = Math.floorDiv(from.getX(), 16);
                chunkX <= Math.floorDiv(to.getX(), 16); chunkX++) {
                for (int chunkZ = Math.floorDiv(from.getZ(), 16);
                    chunkZ <= Math.floorDiv(to.getZ(), 16); chunkZ++) {
                    if (!level.hasChunkAt(new BlockPos(chunkX * 16,
                        from.getY(), chunkZ * 16))) return false;
                }
            }
            AABB target = new AABB(from.getX(), from.getY(), from.getZ(),
                to.getX() + 1, to.getY() + 1, to.getZ() + 1);
            AABB protectedBox = new AABB(scope.protectedMin().getX(),
                scope.protectedMin().getY(), scope.protectedMin().getZ(),
                scope.protectedMax().getX() + 1,
                scope.protectedMax().getY() + 1,
                scope.protectedMax().getZ() + 1);
            if (target.intersects(protectedBox) ||
                target.intersects(owner.getBoundingBox().inflate(2.0d)) ||
                target.intersects(presence.actor().getBoundingBox()
                    .inflate(0.5d)))
                return false;
            // Each command stays near the loaded companion, while the actor
            // may move and expand the working area between commands.
            return presence.actor().position().distanceToSqr(
                Vec3.atCenterOf(from)) <= 256.0d &&
                presence.actor().position().distanceToSqr(
                    Vec3.atCenterOf(to)) <= 256.0d;
        } catch (NumberFormatException invalid) {
            return false;
        }
    }

    BlockPos actorPosition() {
        requireServerThread();
        return presence.actor().blockPosition();
    }

    CompanionFollowController.Snapshot settledMovement(String effectId) {
        requireServerThread();
        Object receipt = settled.get(effectId);
        return receipt instanceof CompanionFollowController.Snapshot snapshot
            ? snapshot : null;
    }

    /** Only the authenticated bridge may call this after checking the live
     * owner review, world, source, task, player safety and Stop state. */
    public void resumeAuthenticated() {
        requireServerThread();
        if (stopped || !identityCurrent())
            throw new IllegalStateException("resident_native_session_not_current");
        lease.refresh(true);
        held = false;
    }

    public void hold(String reason) {
        requireServerThread();
        if (blank(reason)) throw new IllegalArgumentException("resident_hold_reason_required");
        held = true;
        lease.invalidate();
        finishMovement(reason);
        if (presence.active()) presence.stopNavigation();
    }

    /** Direct owner Stop is terminal, idempotent, and does not await a model. */
    public void stopForOwner(ServerPlayer player) {
        requireServerThread();
        if (!scope.ownerId().equals(Objects.requireNonNull(player).getUUID()) ||
            player.level() != level)
            throw new IllegalStateException("resident_native_owner_mismatch");
        if (stopped) return;
        stopped = true;
        hold("owner_stop");
    }

    public CompanionSurvivalPlacement.Result place(String effectId,
        int inventorySlot, Item requiredItem, BlockPos target,
        BlockState expectedBefore, long expectedCustodyRevision) {
        requireEffect(Capability.NATIVE_PLACE);
        String fingerprint = "place:" + inventorySlot + ':' + requiredItem +
            ':' + target + ':' + expectedBefore;
        Object prior = prior(effectId, fingerprint);
        if (prior != null) return (CompanionSurvivalPlacement.Result) prior;
        CompanionPresenceRuntime.ActionLease action = presence.issueAction(
            effectId, Math.min(level.getGameTime() + 20,
                scope.expiresAtTick()));
        CompanionSurvivalPlacement.ResidentRegion region = new
            CompanionSurvivalPlacement.ResidentRegion(scope.reviewId(),
                scope.worldName(), scope.dimensionId(), scope.incarnationId(),
                scope.protectedMin(), scope.protectedMax(),
                scope.expiresAtTick());
        // Record even a failed attempt. The EXE must measure and reconcile
        // uncertain outcomes before requesting a different effect ID.
        CompanionSurvivalPlacement.Result result;
        try {
            result = CompanionSurvivalPlacement.attemptResident(effectId, presence,
                action, custody, expectedCustodyRevision, region, requiredItem,
                inventorySlot, level, target, expectedBefore);
        } catch (RuntimeException uncertain) {
            hold("resident_placement_outcome_uncertain");
            throw uncertain;
        }
        settle(effectId, fingerprint, result);
        if (!result.applied()) hold(result.outcome());
        return result;
    }

    public CompanionInventoryCustody.Receipt receiveFromOwner(String effectId,
        int ownerSlot, int count, long expectedCustodyRevision) {
        requireEffect(Capability.RECEIVE_ITEMS);
        if (owner.gameMode.getGameModeForPlayer() != GameType.SURVIVAL ||
            owner.distanceToSqr(presence.actor()) > 4.5D * 4.5D ||
            count < 1 || count > 64)
            throw new IllegalStateException("resident_material_handoff_not_current");
        String fingerprint = "receive:" + ownerSlot + ':' + count;
        Object prior = prior(effectId, fingerprint);
        if (prior != null) return (CompanionInventoryCustody.Receipt) prior;
        CompanionPresenceRuntime.ActionLease action = presence.issueAction(
            effectId, Math.min(level.getGameTime() + 20,
                scope.expiresAtTick()));
        CompanionInventoryCustody.Receipt receipt;
        try {
            receipt = custody.pickup(effectId, action, expectedCustodyRevision,
                owner.getInventory(), ownerSlot, count, () -> true);
        } catch (RuntimeException uncertain) {
            hold("resident_handoff_outcome_uncertain");
            throw uncertain;
        }
        settle(effectId, fingerprint, receipt);
        return receipt;
    }

    public CompanionInventoryCustody.Receipt returnToOwner(String effectId,
        int companionSlot, int ownerSlot, int count,
        long expectedCustodyRevision) {
        requireEffect(Capability.RETURN_ITEMS);
        if (owner.gameMode.getGameModeForPlayer() != GameType.SURVIVAL ||
            owner.distanceToSqr(presence.actor()) > 4.5D * 4.5D ||
            count < 1 || count > 64)
            throw new IllegalStateException("resident_material_return_not_current");
        String fingerprint = "return:" + companionSlot + ':' + ownerSlot + ':' + count;
        Object prior = prior(effectId, fingerprint);
        if (prior != null) return (CompanionInventoryCustody.Receipt) prior;
        CompanionPresenceRuntime.ActionLease action = presence.issueAction(
            effectId, Math.min(level.getGameTime() + 20,
                scope.expiresAtTick()));
        CompanionInventoryCustody.Receipt receipt;
        try {
            receipt = custody.transferToOwner(effectId, action,
                expectedCustodyRevision, companionSlot, owner.getInventory(),
                ownerSlot, count, "bound_owner_inventory", true, () -> true);
        } catch (RuntimeException uncertain) {
            hold("resident_return_outcome_uncertain");
            throw uncertain;
        }
        settle(effectId, fingerprint, receipt);
        return receipt;
    }

    public int count(Item item) {
        requireEffect(Capability.INVENTORY);
        return presence.actor().canonicalInventory().countItem(
            Objects.requireNonNull(item));
    }

    public String inventoryEvidence() {
        requireEffect(Capability.INVENTORY);
        StringBuilder evidence = new StringBuilder("native:inventory:")
            .append(custody.revision());
        for (int slot = 0; slot < presence.actor().canonicalInventory().getContainerSize(); slot++) {
            ItemStack stack = presence.actor().canonicalInventory().getItem(slot);
            if (stack.isEmpty()) continue;
            String entry = ":" + slot + "=" +
                BuiltInRegistries.ITEM.getKey(stack.getItem()) + "@" +
                stack.getCount();
            if (evidence.length() + entry.length() + 10 > 512) {
                evidence.append(":truncated");
                break;
            }
            evidence.append(entry);
        }
        return evidence.toString();
    }

    public long custodyRevision() {
        requireServerThread();
        if (stopped || held || !identityCurrent() || !lease.effectsAllowed())
            throw new IllegalStateException("resident_native_effect_not_current");
        return custody.revision();
    }

    public int ownerSlotFor(Item item, int count) {
        requireEffect(Capability.RECEIVE_ITEMS);
        for (int slot = 0; slot < owner.getInventory().getContainerSize(); slot++) {
            ItemStack stack = owner.getInventory().getItem(slot);
            if (stack.is(item) && stack.getCount() >= count) return slot;
        }
        throw new IllegalStateException("resident_owner_kit_insufficient");
    }

    public int companionSlotFor(Item item, int count) {
        requireServerThread();
        for (int slot = 0; slot < presence.actor().canonicalInventory().getContainerSize(); slot++) {
            ItemStack stack = presence.actor().canonicalInventory().getItem(slot);
            if (stack.is(item) && stack.getCount() >= count) return slot;
        }
        throw new IllegalStateException("resident_companion_kit_insufficient");
    }

    public int ownerDestinationFor(Item item, int count) {
        requireEffect(Capability.RETURN_ITEMS);
        for (int slot = 0; slot < owner.getInventory().getContainerSize(); slot++) {
            ItemStack stack = owner.getInventory().getItem(slot);
            if (stack.isEmpty() || stack.is(item) &&
                stack.getCount() + count <= stack.getMaxStackSize()) return slot;
        }
        throw new IllegalStateException("resident_owner_inventory_full");
    }

    public BlockState observedBlock(BlockPos target) {
        requireEffect(Capability.NATIVE_PLACE);
        if (!level.hasChunkAt(target))
            throw new IllegalStateException("resident_placement_chunk_unloaded");
        return level.getBlockState(target);
    }

    /** Movement is admitted for one short native lease. The EXE must renew an
     * ongoing intent with a new effect ID after observing its last outcome. */
    public CompanionFollowController.Snapshot follow(String effectId) {
        return beginMovement(effectId, "follow", Capability.FOLLOW,
            CompanionFollowController.Mode.FOLLOW, null);
    }

    public CompanionFollowController.Snapshot stay(String effectId) {
        return beginMovement(effectId, "stay", Capability.FOLLOW,
            CompanionFollowController.Mode.HOLD, null);
    }

    public CompanionFollowController.Snapshot returnToOwner(String effectId) {
        return beginMovement(effectId, "return", Capability.FOLLOW,
            CompanionFollowController.Mode.RETURN_TO_OWNER, null);
    }

    public CompanionFollowController.Snapshot navigate(String effectId,
        BlockPos target) {
        Objects.requireNonNull(target);
        return beginMovement(effectId, "navigate:" + target, Capability.NAVIGATE,
            CompanionFollowController.Mode.NAVIGATE_NEARBY, target);
    }

    public CompanionFollowController.Snapshot tickMovement() {
        requireServerThread();
        if (movingEffectId == null) return movement.snapshot(level.getGameTime());
        if (stopped || held || !identityCurrent() || !lease.effectsAllowed() ||
            !level.hasChunkAt(presence.actor().blockPosition()) ||
            !level.hasChunkAt(owner.blockPosition()) ||
            (movingTarget != null && !level.hasChunkAt(movingTarget))) {
            hold("resident_movement_authority_or_chunk_lost");
            return movement.snapshot(level.getGameTime());
        }
        CompanionFollowController.Snapshot snapshot = movement.tick(level.getGameTime());
        if (snapshot.state() == CompanionFollowController.State.SUSPENDED) {
            snapshot = movement.releaseSuspended(level.getGameTime());
        }
        if (snapshot.state() == CompanionFollowController.State.RELEASED) {
            settled.put(movingEffectId, snapshot);
            movingEffectId = null;
            movingTarget = null;
        }
        return snapshot;
    }

    private CompanionFollowController.Snapshot beginMovement(String effectId,
        String fingerprint, Capability capability,
        CompanionFollowController.Mode mode, BlockPos target) {
        requireServerThread();
        Object previous = prior(effectId, fingerprint);
        if (previous != null) return (CompanionFollowController.Snapshot) previous;
        requireEffect(capability);
        if (effectId.equals(movingEffectId)) return movement.snapshot(level.getGameTime());
        if (movingEffectId != null)
            throw new IllegalStateException("resident_movement_busy");
        if (!level.hasChunkAt(presence.actor().blockPosition()) ||
            !level.hasChunkAt(owner.blockPosition()) ||
            (target != null && !level.hasChunkAt(target)))
            throw new IllegalStateException("resident_movement_chunk_not_loaded");
        long tick = level.getGameTime();
        long expiry = Math.min(tick + 20, scope.expiresAtTick());
        CompanionFollowController.Command command = new
            CompanionFollowController.Command(effectId, mode,
                mode == CompanionFollowController.Mode.FOLLOW ||
                mode == CompanionFollowController.Mode.RETURN_TO_OWNER ? owner : null,
                target == null ? null : Vec3.atBottomCenterOf(target), null,
                tick, tick, expiry);
        CompanionFollowController.Snapshot snapshot = movement.admit(command, tick);
        fingerprints.put(effectId, fingerprint);
        movingEffectId = effectId;
        movingTarget = target;
        return snapshot;
    }

    private void finishMovement(String reason) {
        if (movingEffectId == null) return;
        CompanionFollowController.Snapshot snapshot = movement.manualRelease(
            reason.equals("owner_stop") ? "emergency_stop" : reason,
            level.getGameTime());
        settled.put(movingEffectId, snapshot);
        movingEffectId = null;
        movingTarget = null;
    }

    private void requireEffect(Capability capability) {
        requireServerThread();
        if (stopped || held || !scope.capabilities().contains(capability) ||
            !identityCurrent() || !lease.effectsAllowed())
            throw new IllegalStateException("resident_native_effect_not_current");
    }

    private boolean identityCurrent() {
        return level.getGameTime() < scope.expiresAtTick() &&
            owner.level() == level && !owner.isRemoved() &&
            presence.active() && presence.actor().level() == level &&
            !presence.actor().isRemoved() &&
            scope.ownerId().equals(owner.getUUID()) &&
            scope.incarnationId().equals(presence.incarnationId()) &&
            level.getServer().getWorldData().getLevelName().equals(
                scope.worldName()) &&
            level.dimension().location().toString().equals(scope.dimensionId());
    }

    private Object prior(String effectId, String fingerprint) {
        if (blank(effectId) || effectId.length() > 128)
            throw new IllegalArgumentException("resident_native_effect_id_invalid");
        String previous = fingerprints.get(effectId);
        if (previous != null && !previous.equals(fingerprint))
            throw new IllegalStateException("resident_native_effect_id_reused");
        return settled.get(effectId);
    }

    private void settle(String effectId, String fingerprint, Object receipt) {
        fingerprints.put(effectId, fingerprint);
        settled.put(effectId, receipt);
    }

    private void requireServerThread() {
        if (!level.getServer().isSameThread())
            throw new IllegalStateException("resident_native_wrong_thread");
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
