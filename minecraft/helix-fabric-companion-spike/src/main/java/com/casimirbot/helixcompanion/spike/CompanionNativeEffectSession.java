package com.casimirbot.helixcompanion.spike;

import java.util.HashMap;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.time.Instant;
import java.util.function.BooleanSupplier;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/**
 * Private server-thread effect core. A future authenticated local transport must
 * supply an owner-reviewed scope; this class is deliberately not registered as
 * a command, packet handler, or HTTP endpoint. One effect is admitted at a time.
 */
public final class CompanionNativeEffectSession {
    public record Scope(
        String grantId,
        String nativeOwnerGrantId,
        String taskId,
        String objectiveId,
        String worldId,
        String sourceBindingId,
        String companionId,
        String dependencyRevision,
        CompanionSurvivalPlacement.Region region
    ) {}

    /** Every trusted transport call must name this exact live actor and
     * reviewed lease. No nearest-player or remembered-incarnation fallback. */
    public record Identity(String grantId, String nativeOwnerGrantId,
        String taskId, String objectiveId, String worldId,
        String sourceBindingId, String companionId, String incarnationId,
        String reviewId, UUID actorEntityId, UUID ownerId) {}

    public record Receipt(
        String effectId,
        String kind,
        String outcome,
        long measuredAtTick,
        Long admittedAtTick,
        Long firstMotionTick,
        BlockPos target,
        boolean blockMatchesAfter,
        int countBefore,
        int countAfter
    ) {}

    /** A separate server-thread world read. This is native evidence only: the
     * EXE must still obtain a protected source read and recheck releases and
     * authority before settling an effect. */
    public record WorldObservation(
        UUID actorEntityId, String worldId, String incarnationId,
        String reviewId, long nativeObservationRevision, long gameTick,
        Instant observedAt, Vec3 companionPosition, BlockPos target,
        String targetBlock, int cobblestoneCount, long custodyRevision
    ) {
        /** Bounded, credential-free custody half of the protected post-read.
         * The source scene and owner authority must be read separately. */
        Map<String, Object> custodyWire() {
            return Map.ofEntries(
                Map.entry("world_id", worldId),
                Map.entry("owner_review_id", reviewId),
                Map.entry("incarnation_id", incarnationId),
                Map.entry("actor_entity_id", actorEntityId.toString()),
                Map.entry("target", Map.of("x", target.getX(), "y", target.getY(),
                    "z", target.getZ())),
                Map.entry("target_block", targetBlock),
                Map.entry("companion_position", Map.of(
                    "x", companionPosition.x, "y", companionPosition.y,
                    "z", companionPosition.z)),
                Map.entry("kit_count", cobblestoneCount),
                Map.entry("custody_revision", custodyRevision),
                Map.entry("native_observation_revision", nativeObservationRevision),
                Map.entry("game_tick", gameTick),
                Map.entry("observed_at", observedAt.toString()),
                Map.entry("evidence_ref", "companion:native:" + actorEntityId +
                    ":" + nativeObservationRevision));
        }
    }

    private final CompanionPresenceRuntime presence;
    private final CompanionFollowController movement;
    private final CompanionInventoryCustody custody;
    private final CompanionWorldKitPickup kit;
    private final ServerLevel level;
    private final Scope scope;
    private final BooleanSupplier admissionCurrent;
    private final Map<String, Receipt> settled = new HashMap<>();
    private final Map<String, String> effectFingerprints = new HashMap<>();
    private String movingEffectId;
    private BlockPos movingTarget;
    private int placementCount;
    private boolean stopped;
    private Receipt stopReceipt;
    private long nativeObservationRevision;

    public CompanionNativeEffectSession(
        CompanionPresenceRuntime presence,
        CompanionFollowController movement,
        CompanionInventoryCustody custody,
        CompanionWorldKitPickup kit,
        ServerLevel level,
        Scope scope,
        BooleanSupplier admissionCurrent
    ) {
        requireServerThread(level);
        this.presence = Objects.requireNonNull(presence);
        this.movement = Objects.requireNonNull(movement);
        this.custody = Objects.requireNonNull(custody);
        this.kit = Objects.requireNonNull(kit);
        this.level = Objects.requireNonNull(level);
        this.scope = Objects.requireNonNull(scope);
        this.admissionCurrent = Objects.requireNonNull(admissionCurrent);
        requireText(scope.grantId());
        requireText(scope.nativeOwnerGrantId());
        requireText(scope.taskId());
        requireText(scope.objectiveId());
        requireText(scope.worldId());
        requireText(scope.sourceBindingId());
        requireText(scope.companionId());
        requireText(scope.dependencyRevision());
        CompanionSurvivalPlacement.Region region = Objects.requireNonNull(scope.region());
        requireText(region.reviewId());
        requireText(region.incarnationId());
        requireText(region.worldName());
        requireText(region.dimensionId());
        if (!kit.boundTo(presence, custody, level, region) ||
            !presence.incarnationId().equals(region.incarnationId()) ||
            !presence.companionId().equals(scope.companionId()) ||
            presence.actor().level() != level ||
            !level.getServer().getWorldData().getLevelName().equals(region.worldName()) ||
            !level.dimension().location().toString().equals(region.dimensionId()) ||
            region.radius() <= 0 || region.radius() > 16 ||
            region.maximumPlacements() <= 0 || region.maximumPlacements() > 128 ||
            region.protectedMin() == null || region.protectedMax() == null ||
            region.center() == null ||
            region.protectedMin().getX() > region.protectedMax().getX() ||
            region.protectedMin().getY() > region.protectedMax().getY() ||
            region.protectedMin().getZ() > region.protectedMax().getZ() ||
            level.getGameTime() >= region.expiresAtTick()) {
            throw new IllegalArgumentException("companion_effect_scope_invalid");
        }
    }

    /** Called only on the server thread after the transport rechecks authority. */
    public Receipt navigate(String effectId, String dependencyRevision,
        Vec3 waypoint, long expiresAtTick) {
        requireServerThread(level);
        requireText(effectId);
        String fingerprint = "navigate:" + waypoint + ":" + expiresAtTick;
        checkFingerprint(effectId, fingerprint);
        Receipt replay = settled.get(effectId);
        if (replay != null) return replay;
        if (movingEffectId != null && movingEffectId.equals(effectId)) return null;
        checkCurrent(dependencyRevision);
        if (movingEffectId != null) throw new IllegalStateException("companion_effect_busy");
        if (waypoint == null || !Double.isFinite(waypoint.x) ||
            !Double.isFinite(waypoint.y) || !Double.isFinite(waypoint.z) ||
            waypoint.distanceTo(Vec3.atCenterOf(scope.region().center())) >
                scope.region().radius() ||
            !level.hasChunkAt(BlockPos.containing(waypoint))) {
            throw new IllegalArgumentException("companion_waypoint_not_reviewed_or_loaded");
        }
        long tick = level.getGameTime();
        if (expiresAtTick <= tick || expiresAtTick > scope.region().expiresAtTick())
            throw new IllegalArgumentException("companion_effect_expiry_invalid");
        movingEffectId = effectId;
        try {
            movement.admit(new CompanionFollowController.Command(effectId,
                CompanionFollowController.Mode.NAVIGATE_NEARBY, null, waypoint, null,
                tick, tick, expiresAtTick), tick);
            effectFingerprints.put(effectId, fingerprint);
            movingTarget = BlockPos.containing(waypoint);
            return tickMovement(dependencyRevision);
        } catch (RuntimeException rejected) {
            movingEffectId = null;
            throw rejected;
        }
    }

    /** A terminal movement outcome is recorded once and never reexecuted. */
    public Receipt tickMovement(String dependencyRevision) {
        requireServerThread(level);
        if (movingEffectId == null) return null;
        if (!current(dependencyRevision)) {
            String interruptedId = movingEffectId;
            stop("scope_changed");
            return settled.get(interruptedId);
        }
        CompanionFollowController.Snapshot snapshot = movement.tick(level.getGameTime());
        if (snapshot.state() != CompanionFollowController.State.RELEASED &&
            snapshot.state() != CompanionFollowController.State.SUSPENDED) return null;
        if (snapshot.state() == CompanionFollowController.State.SUSPENDED)
            movement.releaseSuspended(level.getGameTime());
        String outcome = snapshot.state() == CompanionFollowController.State.SUSPENDED
            ? "movement_suspended:" + snapshot.reason() : snapshot.outcome();
        Receipt receipt = new Receipt(movingEffectId, "navigate", outcome,
            level.getGameTime(), snapshot.startedAtTick(),
            snapshot.firstMotionTick(), movingTarget,
            false, -1, -1);
        settled.put(movingEffectId, receipt);
        movingEffectId = null;
        movingTarget = null;
        return receipt;
    }

    /** Idle sessions also lose their lease on the next server tick. A model or
     * another effect request must not be needed to notice revoked authority. */
    public Receipt tickGuard(String dependencyRevision) {
        requireServerThread(level);
        if (stopped || current(dependencyRevision)) return null;
        return stop("scope_changed");
    }

    /** No slash command is accepted; vanilla Survival placement is measured. */
    int firstCobblestoneSlot() {
        requireServerThread(level);
        if (stopped) return -1;
        for (int slot = 0; slot < presence.actor().canonicalInventory()
                .getContainerSize(); slot++) {
            var stack = presence.actor().canonicalInventory().getItem(slot);
            if (stack.is(Items.COBBLESTONE) && stack.getCount() > 0)
                return slot;
        }
        return -1;
    }

    public Receipt place(String effectId, String dependencyRevision,
        int inventorySlot, BlockPos target, BlockState expectedBefore) {
        requireServerThread(level);
        requireText(effectId);
        String fingerprint = "place:" + inventorySlot + ":" + target + ":" +
            expectedBefore;
        checkFingerprint(effectId, fingerprint);
        Receipt replay = settled.get(effectId);
        if (replay != null) return replay;
        checkCurrent(dependencyRevision);
        if (movingEffectId != null) throw new IllegalStateException("companion_effect_busy");
        if (kit.receipts().size() != 3 ||
            kit.pickedUp() < scope.region().maximumPlacements())
            throw new IllegalStateException("companion_kit_not_ready");
        Objects.requireNonNull(target);
        Objects.requireNonNull(expectedBefore);
        long tick = level.getGameTime();
        CompanionPresenceRuntime.ActionLease lease = presence.issueAction(effectId,
            Math.min(tick + 20, scope.region().expiresAtTick()));
        effectFingerprints.put(effectId, fingerprint);
        CompanionSurvivalPlacement.Result result;
        try {
            result = CompanionSurvivalPlacement.attempt(effectId, presence, lease,
                custody, custody.revision(), scope.region(), placementCount,
                inventorySlot, level, target, expectedBefore);
        } catch (RuntimeException unconfirmed) {
            stopped = true;
            if (presence.active()) presence.stopNavigation();
            Receipt uncertain = new Receipt(effectId, "place", "placement_outcome_uncertain",
                level.getGameTime(), null, null, target, false, -1, -1);
            settled.put(effectId, uncertain);
            return uncertain;
        }
        if (result.applied() && !"placement_replayed".equals(result.outcome()))
            placementCount++;
        Receipt receipt = new Receipt(effectId, "place", result.outcome(), tick,
            null, null, target, result.blockMatchesAfter(), result.countBefore(),
            result.countAfter());
        settled.put(effectId, receipt);
        if (!result.applied()) {
            stopped = true;
            if (presence.active()) presence.stopNavigation();
        }
        return receipt;
    }

    /** Transfer only one real owner-thrown stack under the same session
     * lease. The kit adapter measures source and custody changes. */
    public CompanionWorldKitPickup.Receipt pickupKit(String transactionId,
        String dependencyRevision, ItemEntity item,
        long expectedCustodyRevision) {
        requireServerThread(level);
        checkCurrent(dependencyRevision);
        if (movingEffectId != null)
            throw new IllegalStateException("companion_effect_busy");
        CompanionPresenceRuntime.ActionLease action = presence.issueAction(
            transactionId, Math.min(level.getGameTime() + 20,
                scope.region().expiresAtTick()));
        return kit.pickup(transactionId, action, expectedCustodyRevision,
            item, item.getItem().getCount());
    }

    /** The authenticated owner offers one real Survival stack while the
     * native kit-collection lease is current. This never selects a block or
     * authorizes navigation on behalf of the model. */
    public CompanionWorldKitPickup.Receipt offerOwnerKit(String transactionId,
        String dependencyRevision, ServerPlayer owner) {
        requireServerThread(level);
        checkCurrent(dependencyRevision);
        if (movingEffectId != null)
            throw new IllegalStateException("companion_effect_busy");
        CompanionWorldKitPickup.Receipt replay = kit.offeredReceipt(transactionId);
        if (replay != null) return replay;
        CompanionPresenceRuntime.ActionLease action = presence.issueAction(
            transactionId, Math.min(level.getGameTime() + 20,
                scope.region().expiresAtTick()));
        return kit.offerFromOwnerInventory(transactionId, action,
            custody.revision(), owner);
    }

    /** One real owner-thrown stack per server tick. It is never armed before
     * the exact native session is installed and its grant remains current. */
    public CompanionWorldKitPickup.Receipt tickKitPickup(String dependencyRevision) {
        requireServerThread(level);
        if (stopped || movingEffectId != null || kit.receipts().size() >= 3) return null;
        checkCurrent(dependencyRevision);
        List<ItemEntity> nearby = level.getEntitiesOfClass(ItemEntity.class,
            presence.actor().getBoundingBox().inflate(2.5D),
            kit::eligibleNearby);
        nearby.sort(Comparator.comparingInt(
            (ItemEntity item) -> item.getItem().getCount()).reversed()
            .thenComparing(item -> item.getUUID().toString()));
        if (nearby.isEmpty()) return null;
        ItemEntity item = nearby.getFirst();
        return pickupKit("kit:" + item.getUUID(), dependencyRevision, item,
            custody.revision());
    }

    /** Direct owner stop is local and does not wait for a model response. */
    public Receipt stop(String reason) {
        requireServerThread(level);
        requireText(reason);
        if (stopReceipt != null) return stopReceipt;
        if (movingEffectId != null) {
            CompanionFollowController.Snapshot snapshot = movement.manualRelease(
                "emergency_stop", level.getGameTime());
            settled.put(movingEffectId, new Receipt(movingEffectId, "navigate",
                snapshot.outcome(), level.getGameTime(), snapshot.startedAtTick(),
                snapshot.firstMotionTick(),
                movingTarget, false, -1, -1));
            movingEffectId = null;
            movingTarget = null;
        }
        if (presence.active()) presence.stopNavigation();
        stopped = true;
        stopReceipt = new Receipt("stop:" + scope.taskId(), "stop", reason,
            level.getGameTime(), null, null, null, false, -1, -1);
        return stopReceipt;
    }

    public boolean stopped() { return stopped; }
    int currentCobblestoneCount() {
        requireServerThread(level);
        return presence.actor().canonicalInventory().countItem(Items.COBBLESTONE);
    }
    UUID ownerId() { return kit.ownerId(); }
    boolean matchesDependencyRevision(String revision) {
        return revision != null && scope.dependencyRevision().equals(revision);
    }
    boolean matches(Identity identity) {
        return identity != null &&
            scope.grantId().equals(identity.grantId()) &&
            scope.nativeOwnerGrantId().equals(identity.nativeOwnerGrantId()) &&
            scope.taskId().equals(identity.taskId()) &&
            scope.objectiveId().equals(identity.objectiveId()) &&
            scope.worldId().equals(identity.worldId()) &&
            scope.sourceBindingId().equals(identity.sourceBindingId()) &&
            scope.companionId().equals(identity.companionId()) &&
            scope.region().incarnationId().equals(identity.incarnationId()) &&
            scope.region().reviewId().equals(identity.reviewId()) &&
            presence.actor().getUUID().equals(identity.actorEntityId()) &&
            kit.ownerId().equals(identity.ownerId());
    }
    boolean belongsTo(MinecraftServer server) {
        return level.getServer() == server && presence.actor().level() == level &&
            !presence.actor().isRemoved();
    }
    public int placementCount() { return placementCount; }
    public int kitCount() { return kit.pickedUp(); }
    public List<CompanionWorldKitPickup.Receipt> kitReceipts() {
        return kit.receipts();
    }
    public Receipt settled(String effectId) { return settled.get(effectId); }

    /** Reads the live block and canonical Survival kit independently of the
     * effect receipt. Exact identity and a loaded, reviewed target are required;
     * this method is not registered as a command, packet, or network route. */
    WorldObservation observeExact(Identity identity, BlockPos target) {
        requireServerThread(level);
        if (!matches(identity) || !belongsTo(level.getServer()) ||
            !level.getServer().getWorldData().getLevelName().equals(
                scope.region().worldName()) ||
            !level.dimension().location().toString().equals(
                scope.region().dimensionId()))
            throw new IllegalStateException("companion_observation_identity_stale");
        if (target == null ||
            target.distSqr(scope.region().center()) >
                (long) scope.region().radius() * scope.region().radius() ||
            !level.hasChunkAt(target))
            throw new IllegalArgumentException("companion_observation_target_denied");
        nativeObservationRevision++;
        return new WorldObservation(
            presence.actor().getUUID(), scope.worldId(),
            scope.region().incarnationId(), scope.region().reviewId(),
            nativeObservationRevision, level.getGameTime(), Instant.now(),
            presence.actor().position(), target,
            BuiltInRegistries.BLOCK.getKey(
                level.getBlockState(target).getBlock()).toString(),
            presence.actor().canonicalInventory().countItem(Items.COBBLESTONE),
            custody.revision());
    }

    /** Serializes only a settled effect from this exact actor and owner. The
     * transport must not accept identity fields supplied by a polling client:
     * these values come from the admitted native session after matches().
     * The EXE still needs a separate protected post-read before success. */
    public Map<String, Object> settledWire(Identity identity, String effectId) {
        requireServerThread(level);
        if (!matches(identity))
            throw new IllegalStateException("companion_exact_session_missing");
        Receipt receipt = settled.get(effectId);
        if (receipt == null || receipt.target() == null ||
            !("navigate".equals(receipt.kind()) || "place".equals(receipt.kind())))
            throw new IllegalStateException("companion_effect_receipt_missing");
        Map<String, Object> target = Map.of("x", receipt.target().getX(),
            "y", receipt.target().getY(), "z", receipt.target().getZ());
        Map<String, Object> wire = new LinkedHashMap<>();
        wire.put("grant_id", scope.grantId());
        wire.put("native_owner_grant_id", scope.nativeOwnerGrantId());
        wire.put("codex_task_id", scope.taskId());
        wire.put("objective_id", scope.objectiveId());
        wire.put("owner_review_id", scope.region().reviewId());
        wire.put("world_id", scope.worldId());
        wire.put("source_binding_id", scope.sourceBindingId());
        wire.put("companion_id", scope.companionId());
        wire.put("incarnation_id", scope.region().incarnationId());
        wire.put("actor_entity_id", presence.actor().getUUID().toString());
        wire.put("effect_id", receipt.effectId());
        wire.put("kind", receipt.kind());
        wire.put("outcome", receipt.outcome());
        wire.put("measured_at_tick", receipt.measuredAtTick());
        if (receipt.admittedAtTick() != null)
            wire.put("admitted_at_tick", receipt.admittedAtTick());
        if (receipt.firstMotionTick() != null)
            wire.put("first_motion_tick", receipt.firstMotionTick());
        wire.put("target", target);
        wire.put("block_matches_after", receipt.blockMatchesAfter());
        wire.put("count_before", receipt.countBefore());
        wire.put("count_after", receipt.countAfter());
        return Map.copyOf(wire);
    }

    private boolean current(String dependencyRevision) {
        try {
            return !stopped && presence.active() &&
                scope.dependencyRevision().equals(dependencyRevision) &&
                admissionCurrent.getAsBoolean() &&
                level.getGameTime() < scope.region().expiresAtTick() &&
                presence.actor().level() == level && !presence.actor().isRemoved();
        } catch (RuntimeException rejected) {
            return false;
        }
    }

    private void checkCurrent(String dependencyRevision) {
        if (!current(dependencyRevision))
            throw new IllegalStateException("companion_effect_scope_not_current");
    }

    private static void requireText(String value) {
        if (value == null || value.isBlank())
            throw new IllegalArgumentException("companion_effect_identity_required");
    }

    private void checkFingerprint(String effectId, String fingerprint) {
        String previous = effectFingerprints.get(effectId);
        if (previous != null && !previous.equals(fingerprint))
            throw new IllegalArgumentException("companion_effect_id_reused");
    }

    private static void requireServerThread(ServerLevel level) {
        if (!level.getServer().isSameThread())
            throw new IllegalStateException("companion_effect_wrong_thread");
    }
}
