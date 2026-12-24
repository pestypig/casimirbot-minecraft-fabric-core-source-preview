package com.casimirbot.helixcompanion.spike;

import com.google.gson.JsonObject;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.AABB;

/** Native resident effect core. It has no command, packet, or HTTP entry point;
 * an authenticated EXE bridge must verify the exact reviewed session before
 * installing it and before refreshing its short lease. */
public final class CompanionResidentNativeSession {
    public enum Capability {
        INVENTORY, RECEIVE_ITEMS, RETURN_ITEMS, CRAFT, EQUIP, MINE, NATIVE_PLACE, FOLLOW,
        NAVIGATE, COMMAND_BUILD, DEFEND, ORGANIC_EXCURSION, CHEST_TRANSFER, REPAIR_GAP
    }

    public record Scope(String sessionId, String reviewId, String worldId,
        String worldName, String dimensionId, String incarnationId,
        UUID ownerId, BlockPos protectedMin, BlockPos protectedMax,
        long expiresAtMs, long expiresAtTick, Set<Capability> capabilities,
        CompanionResidentChestTransfer.Plan chestPlan, CompanionResidentGuardPlan guard,
        CompanionResidentStorageSearch storageSearch, boolean subscriberSetupGuard) {
        public Scope(String sessionId, String reviewId, String worldId, String worldName, String dimensionId,
            String incarnationId, UUID ownerId, BlockPos protectedMin, BlockPos protectedMax, long expiresAtMs,
            long expiresAtTick, Set<Capability> capabilities, CompanionResidentChestTransfer.Plan chestPlan,
            CompanionResidentGuardPlan guard, CompanionResidentStorageSearch storageSearch) {
            this(sessionId, reviewId, worldId, worldName, dimensionId, incarnationId, ownerId, protectedMin,
                protectedMax, expiresAtMs, expiresAtTick, capabilities, chestPlan, guard, storageSearch, false);
        }
        public Scope(String sessionId, String reviewId, String worldId, String worldName,
            String dimensionId, String incarnationId, UUID ownerId, BlockPos protectedMin,
            BlockPos protectedMax, long expiresAtMs, long expiresAtTick, Set<Capability> capabilities,
            CompanionResidentChestTransfer.Plan chestPlan, CompanionResidentGuardPlan guard) {
            this(sessionId, reviewId, worldId, worldName, dimensionId, incarnationId, ownerId,
                protectedMin, protectedMax, expiresAtMs, expiresAtTick, capabilities, chestPlan, guard, null);
        }
        public Scope(String sessionId, String reviewId, String worldId, String worldName,
            String dimensionId, String incarnationId, UUID ownerId, BlockPos protectedMin,
            BlockPos protectedMax, long expiresAtMs, long expiresAtTick, Set<Capability> capabilities,
            CompanionResidentChestTransfer.Plan chestPlan) {
            this(sessionId, reviewId, worldId, worldName, dimensionId, incarnationId,
                ownerId, protectedMin, protectedMax, expiresAtMs, expiresAtTick, capabilities, chestPlan, null);
        }

        public Scope(String sessionId, String reviewId, String worldId, String worldName,
            String dimensionId, String incarnationId, UUID ownerId, BlockPos protectedMin,
            BlockPos protectedMax, long expiresAtMs, long expiresAtTick, Set<Capability> capabilities) {
            this(sessionId, reviewId, worldId, worldName, dimensionId, incarnationId,
                ownerId, protectedMin, protectedMax, expiresAtMs, expiresAtTick, capabilities, null);
        }

        public Scope {
            capabilities = capabilities == null ? null : Set.copyOf(capabilities);
        }

        CompanionResidentChestTransfer.GuardPost guardPost() {
            return guard != null ? guard.post() : storageSearch != null && storageSearch.standingGuard() != null
                ? storageSearch.standingGuard() : chestPlan == null ? null : chestPlan.guardPost();
        }

        boolean hasSubscriberGuardPost() {
            return guardPost() != null && (subscriberSetupGuard || reviewId.startsWith("subscriber_review:"));
        }
    }

    private final ServerLevel level;
    private final ServerPlayer owner;
    private final CompanionPresenceRuntime presence;
    private final CompanionInventoryCustody custody;
    private final Scope scope;
    private final CompanionNativeAdmissionLease lease;
    private final CompanionFollowController movement;
    private final CompanionResidentStorageSort storageSort;
    private final CompanionResidentApproach approach;
    private final LongSupplier nowMs;
    private final CompanionResidentDefense defense;
    private final CompanionResidentHuskRehearsal huskRehearsal = new CompanionResidentHuskRehearsal();
    private final CompanionResidentChestTransfer chestTransfer;
    private final Map<String, Object> settled = new HashMap<>();
    private final Map<String, String> fingerprints = new HashMap<>();
    private boolean held = true;
    private boolean stopped;
    private boolean waitingForLanding;
    private String movingEffectId;
    private String offeredLead;
    private String leadEffect;
    private long leadStartedMs;
    private long leadArrivedMs;
    private CompanionForkMotion leadMotion;

    String forkMotion(String effectId, long finalTick) {
        requireServerThread();
        return leadMotion != null && effectId.equals(leadEffect)
            ? leadMotion.header(leadArrivedMs, finalTick) : null;
    }

    String forkTiming(String effectId) {
        requireServerThread();
        return leadEffect != null && leadEffect.equals(effectId) && leadArrivedMs >= leadStartedMs
            ? ":fork:" + leadStartedMs + ":" + leadArrivedMs : "";
    }
    private BlockPos movingTarget;
    private String miningEffectId;
    private CompanionResidentMining mining;
    private long defenseUntilMs;
    private boolean standbyDefense;
    private boolean guarding;
    private long directFollowUntilMs;
    private boolean directFollowActive;
    private long directFollowRetryTick;
    private boolean organicSourceValid;
    private long organicSourceDeadlineNs;

    public CompanionResidentNativeSession(ServerLevel level,
        ServerPlayer owner, CompanionPresenceRuntime presence,
        CompanionInventoryCustody custody, Scope scope,
        LongSupplier nowMs) {
        this.level = Objects.requireNonNull(level);
        this.owner = Objects.requireNonNull(owner);
        this.presence = Objects.requireNonNull(presence);
        this.custody = Objects.requireNonNull(custody);
        this.scope = Objects.requireNonNull(scope);
        this.nowMs = Objects.requireNonNull(nowMs);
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
            scope.capabilities().contains(Capability.CHEST_TRANSFER) != (scope.chestPlan() != null) ||
            (scope.storageSearch() != null && (!scope.capabilities().equals(scope.storageSearch().standingGuard() == null
                    ? Set.of(Capability.INVENTORY) : Set.of(Capability.INVENTORY, Capability.DEFEND)) ||
                !scope.storageSearch().dimension().equals(scope.dimensionId()) ||
                scope.storageSearch().standingGuard() != null &&
                    CompanionResidentStorageSearch.contains(scope.protectedMin(), scope.protectedMax(),
                        scope.storageSearch().standingGuard().position()))) ||
            (scope.capabilities().contains(Capability.REPAIR_GAP) != (scope.guard() != null && scope.guard().repair() != null)) ||
            (scope.guard() != null && (!(scope.guard().repair() == null
                ? Set.of(Capability.NAVIGATE, Capability.DEFEND)
                : Set.of(Capability.NAVIGATE, Capability.DEFEND, Capability.REPAIR_GAP)).equals(scope.capabilities()) ||
                !scope.guard().validTarget(scope.dimensionId(), scope.protectedMin(), scope.protectedMax()))) ||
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
        this.approach = scope.chestPlan() != null || scope.guard() != null
            ? new CompanionResidentApproach(level, presence.actor(), owner,
                scope.protectedMin(), scope.protectedMax()) : null;
        this.movement = new CompanionFollowController(presence,
            CompanionFollowController.RESIDENT_PROFILE, approach);
        defense = scope.capabilities().contains(Capability.DEFEND)
            ? new CompanionResidentDefense(level, presence.actor(), owner, custody,
                scope.protectedMin(), scope.protectedMax(), scope.sessionId(), scope.storageSearch()) : null;
        chestTransfer = scope.chestPlan() == null ? null :
            new CompanionResidentChestTransfer(scope.sessionId(), level, presence.actor(), custody, scope.chestPlan());
        storageSort = scope.storageSearch() == null || scope.storageSearch().sort() == null ? null :
            new CompanionResidentStorageSort(level, owner, presence, custody, scope);
    }

    public Scope scope() { return scope; }
    public boolean held() { return held; }
    public boolean stopped() { return stopped; }

    boolean admitsStoragePlay(ServerPlayer player) {
        requireServerThread();
        return player == owner && scope.storageSearch() != null &&
            !stopped && !lease.expired() && identityCurrent();
    }

    ServerPlayer storagePlayOwner() {
        return admitsStoragePlay(owner) ? owner : null;
    }

    JsonObject inspectStorage(ServerPlayer player, String item) {
        if (!admitsStoragePlay(player)) throw new IllegalStateException("resident_storage_search_unavailable");
        return scope.storageSearch().inspect(level, item);
    }

    // Record position on the game thread even when a network poll is outstanding.
    // No terrain scan on this path. The client keeps a small in-memory tail.
    double[] storagePose(ServerPlayer player) {
        if (!admitsStoragePlay(player) || !held || storageSort == null || defending()
            || !scope.reviewId().startsWith("subscriber_review:")) return null;
        var actor = presence.actor();
        var area = scope.storageSearch();
        if (!actor.isAlive() || !CompanionResidentStorageSearch.contains(area.min(), area.max(), actor.blockPosition()))
            return null;
        return new double[]{level.getGameTime(), actor.getX(), actor.getY(), actor.getZ(), actor.getYRot()};
    }

    JsonObject storagePreview(ServerPlayer player) {
        if (!admitsStoragePlay(player) || !held || storageSort == null || defending()
            || !scope.reviewId().startsWith("subscriber_review:")) return null;
        var actor = presence.actor();
        var area = scope.storageSearch();
        var center = actor.blockPosition();
        if (!actor.isAlive() || !CompanionResidentStorageSearch.contains(area.min(), area.max(), center)) return null;
        var view = SpikeTerrainPreview.sample(level, center, area.min(), area.max());
        view.addProperty("actor", actor.getUUID().toString());
        view.addProperty("x", actor.getX());
        view.addProperty("y", actor.getY());
        view.addProperty("z", actor.getZ());
        view.addProperty("yaw", actor.getYRot());
        return view;
    }

    JsonObject sortStorage(ServerPlayer player, String id, JsonObject reply) {
        if (!admitsStoragePlay(player) || !held || storageSort == null)
            throw new IllegalStateException("resident_storage_sort_unavailable");
        if (defending()) {
            storageSort.stop();
            return null;
        }
        if (defense != null) defense.suspendPostNavigation();
        return storageSort.next(id, reply);
    }

    JsonObject reconcileHeldStorageSort(ServerPlayer player, String id, JsonObject reply) {
        if (!admitsStoragePlay(player) || !held || storageSort == null) return null;
        return storageSort.reconcileHeld(id, reply);
    }

    void maintainStorageSort(boolean connected) {
        if (storageSort != null) storageSort.tick(connected && held && admitsStoragePlay(owner));
    }

    /** Read on the server thread immediately before a resident command is
     * dispatched by the separate Fabric sensor. Direct owner Stop clears this
     * lease on the same thread, so an already queued command cannot pass later. */
    boolean admitsCommandBuild(String sessionId, String worldId,
        String commandText) {
        requireServerThread();
        if (stopped || held || defending() ||
            !scope.capabilities().contains(Capability.COMMAND_BUILD) ||
            !scope.sessionId().equals(sessionId) ||
            !scope.worldId().equals(worldId) ||
            !identityCurrent() || !lease.effectsAllowed()) return false;
        if (displacementHold() != null) return false;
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

    UUID actorUuid() {
        requireServerThread();
        return presence.actor().getUUID();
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
        requireStableMobility();
        clearDirectFollow("resident_effect_mode_changed");
        lease.refresh(true);
        held = false;
    }

    public void hold(String reason) {
        requireServerThread();
        if (blank(reason)) throw new IllegalArgumentException("resident_hold_reason_required");
        if (storageSort != null) storageSort.stop();
        defenseUntilMs = 0;
        standbyDefense = false;
        guarding = false;
        if (defense != null) defense.stop();
        huskRehearsal.clear();
        holdWork(reason);
        if (presence.active()) presence.actor().clearOrganicSlowness();
    }

    void holdForActorHeartbeatRetry() {
        requireServerThread();
        if (defense == null || guarding || nowMs.getAsLong() >= defenseUntilMs) {
            hold("resident_actor_status_unavailable");
            return;
        }
        // A transport retry holds all work immediately. Only the unexpired,
        // already authenticated reflex can finish, with no renewal here.
        if (storageSort != null) storageSort.stop();
        standbyDefense = true;
        holdWork("resident_actor_status_unavailable");
    }

    void holdWork(String reason) {
        requireServerThread();
        offeredLead = null;
        disarmWork(reason);
    }

    // A successful probe acknowledgment ends the poll without authorizing
    // movement. Keep only the offered digest. A subsequent authenticated
    // navigate must recompute both paths and consume it in beginMovement.
    void holdAfterApproachProbe() {
        requireServerThread();
        disarmWork("resident_effect_settled");
    }

    private void disarmWork(String reason) {
        progress.reset(movingEffectId, reason);
        held = true;
        lease.invalidate();
        clearDirectFollow(reason);
        finishMovement(reason);
        if (mining != null) finishMining(mining.reject(reason));
        if (presence.active() && !defending()) presence.stopNavigation();
    }

    /** Follow is a renewable navigation mode. It never enables the general
     * effect lease or queues an inventory, block, or command effect. */
    void permitDirectFollow(long untilMs) {
        requireServerThread();
        long now = nowMs.getAsLong();
        if (stopped || !identityCurrent() || movingEffectId != null || mining != null ||
            !scope.capabilities().contains(Capability.FOLLOW) || untilMs <= now ||
            untilMs > Math.min(now + 1_200, scope.expiresAtMs()))
            throw new IllegalStateException("resident_direct_follow_lease_invalid");
        held = true;
        lease.invalidate();
        lease.refresh(false);
        directFollowUntilMs = untilMs;
    }

    private void clearDirectFollow(String reason) {
        directFollowUntilMs = 0;
        directFollowRetryTick = 0;
        if (!directFollowActive) return;
        movement.manualRelease(reason.equals("owner_stop") ? "emergency_stop" : reason,
            level.getGameTime());
        directFollowActive = false;
    }

    private CompanionFollowController.Snapshot tickDirectFollow() {
        long tick = level.getGameTime();
        if (stopped || nowMs.getAsLong() >= directFollowUntilMs || !lease.current() || !identityCurrent() ||
            !owner.isAlive() || owner.isSpectator() || displacementHold() != null ||
            !level.hasChunkAt(presence.actor().blockPosition()) ||
            !level.hasChunkAt(owner.blockPosition())) {
            clearDirectFollow("resident_direct_follow_not_current");
            return movement.snapshot(tick);
        }
        if (defending() || tick < directFollowRetryTick)
            return movement.snapshot(tick);
        if (!directFollowActive) {
            try {
                movement.admit(new CompanionFollowController.Command("resident-direct-follow",
                    CompanionFollowController.Mode.FOLLOW, owner, null, null, tick, tick,
                    Math.min(tick + CompanionFollowController.RESIDENT_PROFILE.defaultActionLeaseTicks(),
                        scope.expiresAtTick())), tick);
                directFollowActive = true;
            } catch (CompanionFollowController.FollowException | CompanionPresenceRuntime.PresenceException rejected) {
                clearDirectFollow("resident_direct_follow_unavailable");
                return movement.snapshot(tick);
            }
        }
        var actor = presence.actor();
        if (actor.distanceTo(owner) <= CompanionFollowController.RESIDENT_PROFILE.startDistance())
            actor.getLookControl().setLookAt(owner, 30.0F, 30.0F);
        var snapshot = movement.tick(tick);
        if (snapshot.state() == CompanionFollowController.State.SUSPENDED) {
            snapshot = movement.releaseSuspended(tick);
            directFollowRetryTick = tick + 20;
        }
        if (snapshot.state() == CompanionFollowController.State.RELEASED)
            directFollowActive = false;
        return snapshot;
    }

    void permitDefense(long untilMs) {
        standbyDefense = false;
        if (scope.guard() == null && !scope.hasSubscriberGuardPost())
            refreshDefenseLease(untilMs);
        else defenseUntilMs = 0;
        if (guarding && defense != null) defense.leavePost();
        guarding = false;
    }

    void permitStandbyDefense(long untilMs) {
        requireServerThread();
        if (defense == null || scope.guard() != null || scope.storageSearch() != null)
            throw new IllegalStateException("resident_standby_defense_outside_scope");
        refreshDefenseLease(untilMs);
        if (guarding) defense.leavePost();
        guarding = false;
        standbyDefense = true;
        holdWork("resident_standby_defense");
    }

    void permitGuardPost(long untilMs) {
        if (scope.guardPost() == null || defense == null)
            throw new IllegalStateException("resident_guard_post_outside_scope");
        var post = scope.guardPost().position();
        if (!level.hasChunkAt(post) || !level.getWorldBorder().isWithinBounds(post))
            throw new IllegalStateException("resident_guard_post_not_loaded");
        if (scope.guard() != null && scope.guard().repair() != null && !repairPlaced())
            throw new IllegalStateException("resident_repair_place_unconfirmed");
        refreshDefenseLease(untilMs);
        standbyDefense = false;
        // Storage's ordinary effect lane is already held. Do not cancel an
        // admitted storage walk when the first standing-defense lease arrives.
        if (!guarding && !held) holdWork("resident_guard_post");
        guarding = true;
    }

    private void refreshDefenseLease(long untilMs) {
        requireServerThread();
        if (defense == null) return;
        long now = nowMs.getAsLong();
        if (stopped || !identityCurrent() || untilMs <= now ||
            untilMs > Math.min(now + 1_200, scope.expiresAtMs()))
            throw new IllegalStateException("resident_defense_lease_invalid");
        defenseUntilMs = untilMs;
    }

    SpikeCompanionEntity crimsonDefenseTarget(Mob hunter, boolean tracking) {
        requireServerThread();
        return defense != null && !stopped && nowMs.getAsLong() < defenseUntilMs &&
            identityCurrent() && owner.isAlive() && !owner.isSpectator() &&
            level.hasChunkAt(owner.blockPosition()) && defense.isAvailableTargetFor(hunter, tracking)
                ? presence.actor() : null;
    }

    void tickDefense() {
        requireServerThread();
        if (!stopped && presence.active()) {
            String reason = displacementHold();
            if (reason != null && !held) holdWork(reason);
        }
        if (defense == null) return;
        long now = nowMs.getAsLong();
        if (stopped || !identityCurrent() || now >= defenseUntilMs ||
            !owner.isAlive() || owner.isSpectator() || !level.hasChunkAt(owner.blockPosition())) {
            huskRehearsal.clear();
            defense.stop();
            return;
        }
        huskRehearsal.tick(level, owner, presence.actor(), scope,
            !standbyDefense && scope.chestPlan() != null && displacementHold() == null &&
                level.getServer().isSingleplayerOwner(owner.getGameProfile()) &&
                level.getServer().getPlayerList().getPlayerCount() == 1, now);
        defense.tick(() -> {
            if (storageSort != null) storageSort.stop();
            holdWork("resident_interrupted_for_defense");
        }, guarding && displacementHold() == null ? scope.guardPost() : null,
            storageSort == null || !storageSort.working());
    }

    boolean defending() {
        return defense != null && defense.engaged();
    }

    JsonObject observedDefense() {
        requireServerThread();
        if (defense == null || stopped || nowMs.getAsLong() >= defenseUntilMs || !identityCurrent()) return null;
        String activity = defense.observedActivity();
        if (activity == null) return null;
        var observation = new JsonObject();
        observation.addProperty("activity", activity);
        observation.addProperty("lease_until_ms", defenseUntilMs);
        return observation;
    }

    JsonObject observedDefenseTactics() {
        requireServerThread();
        if (defense == null || stopped || nowMs.getAsLong() >= defenseUntilMs ||
            !identityCurrent() || !owner.isAlive() || owner.isSpectator()) return null;
        return defense.tacticalObservation(defenseUntilMs);
    }

    JsonObject defenseTacticReceipt() {
        requireServerThread();
        return defense == null ? null : defense.tacticReceipt();
    }

    void chooseDefenseTactic(JsonObject choice) {
        requireServerThread();
        if (defense == null || stopped || nowMs.getAsLong() >= defenseUntilMs ||
            !identityCurrent() || !owner.isAlive() || owner.isSpectator()) return;
        defense.chooseTactic(choice, defenseUntilMs);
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
        var actor = presence.actor();
        var receipt = actor.residentChestReceipt();
        actor.forgetResidentReview();
        // A completed delivery is evidence, never a grant to act again.
        if (scope.hasSubscriberGuardPost() && receipt != null &&
            receipt.evidence().startsWith("native:chest:deposit:") &&
            receipt.belongsTo(scope.sessionId(), scope.chestPlan()))
            actor.rememberResidentChest(receipt);
    }

    private boolean repairPlaced() {
        var observation = presence.actor().measureResidentPlacement(scope.sessionId());
        if (observation == null) return false;
        var actual = CompanionResidentChestTransfer.readPosition(observation.getAsJsonObject("target"));
        return scope.guard().repair().gap().equals(actual) &&
            "minecraft:cobblestone".equals(observation.get("item").getAsString()) &&
            observation.get("count_before").getAsInt() == 1 && observation.get("count_after").getAsInt() == 0;
    }

    String repairStep(String id, String step) {
        requireEffect(Capability.REPAIR_GAP);
        var repair = scope.guard().repair();
        var actor = presence.actor();
        var inventory = actor.canonicalInventory();
        var cobble = net.minecraft.world.item.Items.COBBLESTONE;
        var gap = repair.gap();
        if (!owner.isAlive() || owner.gameMode.getGameModeForPlayer() != GameType.SURVIVAL ||
            !level.hasChunkAt(gap) || !level.getWorldBorder().isWithinBounds(gap) || level.isOutsideBuildHeight(gap))
            throw new IllegalStateException("resident_repair_world_changed");
        var pickup = actor.repairPickup();
        boolean acquired = pickup != null && pickup.session().equals(scope.sessionId());
        if ("place".equals(step)) {
            if (!acquired || !pickup.source().equals(repair.chest()) || pickup.before() != repair.sourceBefore())
                throw new IllegalStateException("resident_repair_pickup_unconfirmed");
            String evidence = "native:repair:place:" + gap.getX() + ":" + gap.getY() + ":" + gap.getZ() + ":1:0";
            if (repairPlaced()) return evidence;
            var kit = inventory.getItem(pickup.slot());
            if (!kit.is(cobble) || kit.getCount() != 1 || !kit.getComponentsPatch().isEmpty() ||
                actor.distanceToSqr(Vec3.atBottomCenterOf(repair.stance())) > 2.25 || !level.getBlockState(gap).isAir())
                throw new IllegalStateException("resident_repair_place_changed");
            var result = placeChecked(id, pickup.slot(), cobble, gap, level.getBlockState(gap), custodyRevision());
            if (!result.applied() || !repairPlaced()) throw new IllegalStateException("resident_repair_place_unconfirmed");
            return evidence;
        }
        if (!"pickup".equals(step)) throw new IllegalArgumentException("resident_repair_step_invalid");
        var target = new CompanionResidentChestTransfer.Target(repair.chest(), null, repair.approach(),
            (net.minecraft.world.level.block.ChestBlock)net.minecraft.world.level.block.Blocks.CHEST);
        var chest = CompanionResidentChestTransfer.resolve(level, target);
        var blockEntity = (net.minecraft.world.level.block.entity.ChestBlockEntity) level.getBlockEntity(repair.chest());
        if (blockEntity == null || !blockEntity.canOpen(owner) || blockEntity.hasCustomName())
            throw new IllegalStateException("resident_repair_source_unavailable");
        int before = repair.sourceBefore();
        String evidence = "native:repair:pickup:" + before + ":" + (before - 1) + ":0:1";
        if (acquired) {
            if (pickup.effect().equals(id) && pickup.source().equals(repair.chest()) && pickup.before() == before &&
                chest.countItem(cobble) == before - 1 && inventory.getItem(pickup.slot()).is(cobble) &&
                inventory.getItem(pickup.slot()).getCount() == 1) return evidence;
            throw new IllegalStateException("resident_repair_pickup_already_attempted");
        }
        CompanionResidentChestTransfer.requireReach(level, actor, target, null);
        if (chest.countItem(cobble) != before || !level.getBlockState(gap).isAir())
            throw new IllegalStateException("resident_repair_review_changed");
        int sourceSlot = -1, actorSlot = -1;
        for (int i = 0; i < chest.getContainerSize(); i++)
            if (chest.getItem(i).is(cobble) && chest.getItem(i).getComponentsPatch().isEmpty()) { sourceSlot = i; break; }
        for (int i = 0; i < Math.min(9, inventory.getContainerSize()); i++)
            if (inventory.getItem(i).isEmpty()) { actorSlot = i; break; }
        if (sourceSlot < 0 || actorSlot < 0) throw new IllegalStateException("resident_repair_material_unavailable");
        int heldBefore = inventory.countItem(cobble);
        var action = presence.issueAction(id, Math.min(level.getGameTime() + 20, scope.expiresAtTick()));
        var receipt = custody.transferReviewedChest(id, action, custodyRevision(), true, chest, sourceSlot, actorSlot,
            1, () -> chest.countItem(cobble) == before - 1 && inventory.countItem(cobble) == heldBefore + 1);
        actor.rememberRepairPickup(new CompanionResidentRepairPickup(scope.sessionId(), id, repair.chest(), before, receipt.destinationSlot()));
        actor.swing(net.minecraft.world.InteractionHand.MAIN_HAND);
        level.blockEvent(repair.chest(), target.block(), net.minecraft.world.level.block.ChestBlock.EVENT_SET_OPEN_COUNT, 1);
        level.scheduleTick(repair.chest(), target.block(), 20);
        return evidence;
    }

    public CompanionSurvivalPlacement.Result place(String effectId,
        int inventorySlot, Item requiredItem, BlockPos target,
        BlockState expectedBefore, long expectedCustodyRevision) {
        requireEffect(Capability.NATIVE_PLACE);
        return placeChecked(effectId, inventorySlot, requiredItem, target, expectedBefore, expectedCustodyRevision);
    }

    private CompanionSurvivalPlacement.Result placeChecked(String effectId, int inventorySlot, Item requiredItem,
        BlockPos target, BlockState expectedBefore, long expectedCustodyRevision) {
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
        if (result.applied() && result.blockMatchesAfter() && result.countBefore() - result.countAfter() == 1) {
            presence.actor().rememberResidentPlacement(new CompanionResidentPlacementReceipt(
                scope.sessionId(), scope.dimensionId(), effectId, target.immutable(),
                BuiltInRegistries.ITEM.getKey(requiredItem), inventorySlot,
                result.countBefore(), result.countAfter()));
        }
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
        rememberHandoff(effectId, receipt, true, count);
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
        rememberHandoff(effectId, receipt, false, count);
        settle(effectId, fingerprint, receipt);
        return receipt;
    }

    public CompanionResidentChestTransfer.Receipt moveChestLeg(String effectId,
        CompanionResidentChestTransfer.Leg leg, long expectedCustodyRevision) {
        return moveChestLeg(effectId, leg, expectedCustodyRevision, null);
    }

    /** The same effect may be offered after a lost response or bridge
     * restart. Recover its verified reply without running inventory custody. */
    String reconcileChestLeg(String effectId, CompanionResidentChestTransfer.Leg leg, boolean recordSlot) {
        requireEffect(Capability.CHEST_TRANSFER);
        var actor = presence.actor();
        var receipt = actor.residentChestReceipt();
        if (receipt == null || !receipt.effectId().equals(effectId)) return null;
        String prefix = leg == CompanionResidentChestTransfer.Leg.WITHDRAW
            ? "native:chest:withdraw:" : "native:chest:deposit:";
        if (!receipt.evidence().startsWith(prefix) ||
            receipt.measuredStatus(actor, scope.sessionId(), scope.chestPlan()) == null)
            throw new IllegalStateException("resident_chest_receipt_not_current");
        String evidence = receipt.evidence();
        int slot = evidence.indexOf(":slot:");
        return recordSlot || slot < 0 ? evidence : evidence.substring(0, slot);
    }

    public CompanionResidentChestTransfer.Receipt moveChestLeg(String effectId,
        CompanionResidentChestTransfer.Leg leg, long expectedCustodyRevision, String pickupEvidence) {
        requireEffect(Capability.CHEST_TRANSFER);
        Objects.requireNonNull(leg);
        if (owner.gameMode.getGameModeForPlayer() != GameType.SURVIVAL)
            throw new IllegalStateException("resident_chest_survival_required");
        String fingerprint = "chest_transfer:" + leg + (pickupEvidence == null ? "" : ":" + pickupEvidence);
        Object previous = prior(effectId, fingerprint);
        if (previous != null) return (CompanionResidentChestTransfer.Receipt) previous;
        CompanionPresenceRuntime.ActionLease action = presence.issueAction(
            effectId, Math.min(level.getGameTime() + 20, scope.expiresAtTick()));
        try {
            var receipt = chestTransfer.advance(effectId, leg, action, expectedCustodyRevision, pickupEvidence);
            settle(effectId, fingerprint, receipt);
            return receipt;
        } catch (CompanionInventoryCustody.CustodyException failure) {
            hold(failure.getMessage());
            throw failure;
        }
    }

    private void rememberHandoff(String effectId, CompanionInventoryCustody.Receipt receipt,
        boolean fromOwner, int count) {
        if (!receipt.atomic() || receipt.replayed() ||
            !(fromOwner ? "pickup" : "transfer_to_owner").equals(receipt.operation()) ||
            receipt.sourceDelta() != -count || receipt.destinationDelta() != count) return;
        var actor = presence.actor();
        int ownerSlot = fromOwner ? receipt.sourceSlot() : receipt.destinationSlot();
        int actorSlot = fromOwner ? receipt.destinationSlot() : receipt.sourceSlot();
        var ownerAfter = owner.getInventory().getItem(ownerSlot).copy();
        var actorAfter = actor.canonicalInventory().getItem(actorSlot).copy();
        var delivered = fromOwner ? actorAfter : ownerAfter;
        var item = BuiltInRegistries.ITEM.getKey(delivered.getItem());
        if (delivered.isEmpty() || !receipt.itemIdentity().startsWith(item + "@")) return;
        actor.rememberResidentHandoff(new CompanionResidentHandoffReceipt(scope.sessionId(),
            owner.getUUID().toString(), effectId, fromOwner, item, count, ownerSlot, actorSlot,
            ownerAfter, actorAfter, receipt.revisionAfter(), receipt.stateHashAfter()));
    }

    public CompanionInventoryCustody.Receipt craft(String effectId,
        ResourceLocation recipe, ResourceLocation output, List<Integer> grid, BlockPos table) {
        String fingerprint = "craft:" + recipe + ':' + output + ':' + grid + ':' + table;
        return craft(effectId, fingerprint, output, table, () -> new CompanionCraftingPlan(recipe, grid));
    }

    CompanionInventoryCustody.Receipt craftOutput(String effectId, ResourceLocation output, BlockPos table) {
        return craft(effectId, "craft_item:" + output + ':' + table, output, table,
            () -> CompanionCraftingPlan.find(level, presence.actor().canonicalInventory(),
                output, table == null ? 2 : 3));
    }

    private CompanionInventoryCustody.Receipt craft(String effectId, String fingerprint,
        ResourceLocation output, BlockPos table, Supplier<CompanionCraftingPlan> select) {
        requireEffect(Capability.CRAFT);
        Object existing = prior(effectId, fingerprint);
        if (existing != null) return (CompanionInventoryCustody.Receipt) existing;
        CompanionCraftingPlan plan = select.get();
        var action = presence.issueAction(effectId,
            Math.min(level.getGameTime() + 20, scope.expiresAtTick()));
        var receipt = custody.craft(effectId, action, custody.revision(),
            plan.recipe(), output, plan.slots(), table, () -> {
                requireEffect(Capability.CRAFT);
                return true;
            });
        if (receipt.atomic() && receipt.sourceDelta() < 0 && receipt.destinationDelta() > 0) {
            var actor = presence.actor();
            actor.rememberResidentCraft(new CompanionResidentCraftReceipt(scope.sessionId(), effectId,
                plan.recipe(), output, receipt.destinationDelta(), receipt.revisionAfter(),
                receipt.stateHashAfter(), actor.copyCanonicalInventory()));
        }
        settle(effectId, fingerprint, receipt);
        return receipt;
    }

    public CompanionInventoryCustody.Receipt equip(String effectId, int slot,
        Item expectedItem, EquipmentSlot equipment,
        CompanionInventoryCustody.EquippedItem expectedEquipped) {
        requireEffect(Capability.EQUIP);
        String fingerprint = "equip:" + slot + ':' +
            BuiltInRegistries.ITEM.getKey(expectedItem) + ':' + equipment.getName() +
            (expectedEquipped == null ? "" : ':' + expectedEquipped.fingerprint());
        Object existing = prior(effectId, fingerprint);
        if (existing != null) return (CompanionInventoryCustody.Receipt) existing;
        var actor = presence.actor();
        var inventory = actor.canonicalInventory();
        if (slot < 0 || slot >= inventory.getContainerSize() ||
            !inventory.getItem(slot).is(expectedItem))
            throw new IllegalStateException("resident_equip_item_changed");
        if (equipment.isArmor() &&
            actor.getEquipmentSlotForItem(inventory.getItem(slot)) != equipment)
            throw new IllegalStateException("resident_equip_slot_mismatch");
        var equipmentBefore = actor.getItemBySlot(equipment).copy();
        var action = presence.issueAction(effectId,
            Math.min(level.getGameTime() + 20, scope.expiresAtTick()));
        var receipt = custody.equip(effectId, action, custody.revision(), slot,
            equipment, expectedEquipped, () -> {
                requireEffect(Capability.EQUIP);
                return true;
            });
        if (receipt.atomic() && receipt.sourceDelta() == -1 && receipt.destinationDelta() == 1) {
            actor.rememberResidentEquip(new CompanionResidentEquipReceipt(scope.sessionId(), effectId,
                slot, equipment, equipmentBefore, actor.getItemBySlot(equipment).copy(),
                receipt.revisionAfter(), receipt.stateHashAfter(), actor.copyCanonicalInventory()));
        }
        settle(effectId, fingerprint, receipt);
        return receipt;
    }

    public int count(Item item) {
        requireEffect(Capability.INVENTORY);
        return presence.actor().canonicalInventory().countItem(
            Objects.requireNonNull(item));
    }

    void beginMining(String effectId, BlockPos target, Block block, Item tool) {
        requireEffect(Capability.MINE);
        String fingerprint = "mine:" + target + ':' + BuiltInRegistries.BLOCK.getKey(block)
            + ':' + (tool == null ? "bare" : BuiltInRegistries.ITEM.getKey(tool));
        if (prior(effectId, fingerprint) != null) return;
        if (mining != null || movingEffectId != null)
            throw new IllegalStateException("resident_native_effect_busy");
        mining = new CompanionResidentMining(level, owner, presence, custody, scope,
            effectId, target, block, tool, () -> !held && !stopped && identityCurrent()
                && lease.effectsAllowed());
        miningEffectId = effectId;
        fingerprints.put(effectId, fingerprint);
    }

    void tickMining() {
        requireServerThread();
        if (mining == null) return;
        CompanionResidentMining.Result result;
        try {
            result = mining.tick();
        } catch (RuntimeException failure) {
            result = mining.uncertain("mining_attempt_unconfirmed");
        }
        if (result == null) return;
        finishMining(result);
        if ("uncertain".equals(result.outcome())) hold(result.code());
    }

    CompanionResidentMining.Result settledMining(String effectId) {
        requireServerThread();
        return settled.get(effectId) instanceof CompanionResidentMining.Result result ? result : null;
    }

    private void finishMining(CompanionResidentMining.Result result) {
        settled.put(miningEffectId, result);
        miningEffectId = null;
        mining = null;
    }

    public String inventoryEvidence(boolean includeEquipped) {
        requireEffect(Capability.INVENTORY);
        StringBuilder evidence = new StringBuilder("native:inventory:")
            .append(custody.revision());
        var actor = presence.actor();
        var inventory = actor.canonicalInventory();
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            ItemStack stack = inventory.getItem(slot);
            if (stack.isEmpty()) continue;
            String entry = ":" + slot + "=" +
                BuiltInRegistries.ITEM.getKey(stack.getItem()) + "@" +
                stack.getCount();
            if (!appendInventoryEntry(evidence, entry)) return evidence.toString();
        }
        if (includeEquipped) {
            for (EquipmentSlot slot : CompanionInventoryCustody.EQUIPMENT_SLOTS) {
                ItemStack stack = actor.getItemBySlot(slot);
                if (stack.isEmpty()) continue;
                String entry = ":equipped." + slot.getName() + "=" +
                    BuiltInRegistries.ITEM.getKey(stack.getItem()) + "@" + stack.getCount() +
                    "#" + stack.getDamageValue() + "/" + stack.getMaxDamage();
                if (!appendInventoryEntry(evidence, entry)) break;
            }
        }
        return evidence.toString();
    }

    private static boolean appendInventoryEntry(StringBuilder evidence, String entry) {
        if (evidence.length() + entry.length() + 10 > 512) {
            evidence.append(":truncated");
            return false;
        }
        evidence.append(entry);
        return true;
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

    public BlockState observedBlock(BlockPos target, ResourceLocation expectedBlock) {
        requireEffect(Capability.NATIVE_PLACE);
        if (!level.hasChunkAt(target))
            throw new IllegalStateException("resident_placement_chunk_unloaded");
        BlockState current = level.getBlockState(target);
        if (expectedBlock != null && !BuiltInRegistries.BLOCK.getKey(current.getBlock()).equals(expectedBlock))
            throw new IllegalStateException("resident_placement_target_changed");
        return current;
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
        return navigate(effectId, target, null);
    }

    CompanionFollowController.Snapshot navigate(String effectId, BlockPos target, String routeId) {
        requireReviewedTarget(target);
        String fingerprint = "navigate:" + target + (routeId == null ? "" : ":" + routeId);
        return beginMovement(effectId, fingerprint, Capability.NAVIGATE,
            CompanionFollowController.Mode.NAVIGATE_NEARBY, target, routeId);
    }

    String probeApproach(BlockPos target, long authenticatedUntilMs) {
        return probeApproach(target, authenticatedUntilMs, false);
    }

    String probeApproach(BlockPos target, long authenticatedUntilMs, boolean includeFork) {
        requireServerThread();
        offeredLead = null;
        // A route observation uses the short authenticated poll lease. It does
        // not open the separate mutation lease when work is held.
        long now = nowMs.getAsLong();
        if (authenticatedUntilMs <= now || authenticatedUntilMs > Math.min(now + 1_200, scope.expiresAtMs()))
            throw new IllegalStateException("resident_approach_unavailable");
        var routes = readApproaches(target);
        String options = routes.stream()
            .map(CompanionResidentApproach.Route::evidence)
            .collect(java.util.stream.Collectors.joining(":"));
        if (!includeFork || scope.chestPlan() == null || routes.size() != 2)
            return "native:approach:v1:" + options;
        var lead = approach.sharedLead(routes);
        if (lead != null) offeredLead = lead.id();
        return "native:approach:v2:" + options + ":" + CompanionResidentApproach.geometry(routes)
            + (lead == null ? "" : ":" + lead.evidence());
    }

    String previewChestApproachForOwner(ServerPlayer player) {
        requireServerThread();
        if (player != owner || !held || scope.chestPlan() == null)
            throw new IllegalStateException("resident_approach_unavailable");
        BlockPos target = scope.chestPlan().source().approach();
        var routes = readApproaches(target);
        String summary = routes.isEmpty() ? "No route" :
            routes.getFirst().steps() + " steps, " + routes.getFirst().nearProtected() + " near protected space";
        if (routes.size() == 2) {
            var wider = routes.getLast();
            summary = "Shorter: " + summary + ". Wider: " + wider.steps() +
                " steps, " + wider.nearProtected() + " near protected space";
            var lead = approach.sharedLead(routes);
            summary += lead == null ? ". Choose before moving" : ". Fork in " + lead.steps() +
                " shared steps at (" + lead.end().toShortString() + ")";
        }
        return "Spike route preview from (" + actorPosition().toShortString() + ") to (" +
            target.toShortString() + "): " + summary + ".";
    }

    private List<CompanionResidentApproach.Route> readApproaches(BlockPos target) {
        requireReviewedTarget(target);
        if (approach == null || stopped || !identityCurrent() || lease.expired() ||
            !scope.capabilities().contains(Capability.NAVIGATE) || movingEffectId != null ||
            !owner.isAlive() || owner.isSpectator())
            throw new IllegalStateException("resident_approach_unavailable");
        requireStableMobility();
        return approach.routes(target);
    }

    private void requireReviewedTarget(BlockPos target) {
        Objects.requireNonNull(target);
        if (scope.chestPlan() != null && !scope.chestPlan().permitsNavigation(target))
            throw new IllegalStateException("resident_chest_navigation_outside_review");
        if (scope.guard() != null && !scope.guard().permitsNavigation(target))
            throw new IllegalStateException("resident_guard_navigation_outside_review");
    }

    private final CompanionSurvivalProgress progress = new CompanionSurvivalProgress();

    CompanionSurvivalProgress.Sample movementProgress(String effectId) {
        requireServerThread();
        return progress.read(effectId);
    }

    public CompanionFollowController.Snapshot tickMovement() {
        requireServerThread();
        if (organicSourceValid && System.nanoTime() - organicSourceDeadlineNs >= 0) {
            organicSourceValid = false;
            hold("organic_source_expired");
        }
        if (directFollowUntilMs > 0) return tickDirectFollow();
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
        if (movingTarget != null)
            progress.observe(presence.actor(), snapshot, movement.checkedInputs());
        if (movingEffectId.equals(leadEffect)) {
            long now = nowMs.getAsLong();
            Vec3 position = presence.actor().position();
            leadMotion.sample(level.getGameTime(), now, System.nanoTime(), position.x, position.z);
            if (snapshot.state() == CompanionFollowController.State.RELEASED && "completed".equals(snapshot.outcome()))
                leadArrivedMs = now;
        }
        if (snapshot.state() == CompanionFollowController.State.RELEASED) {
            settled.put(movingEffectId, snapshot);
            movingEffectId = null;
            movingTarget = null;
        }
        return snapshot;
    }

    void renewOrganicSource(long deadlineNs) {
        requireServerThread();
        if (!scope.capabilities().contains(Capability.ORGANIC_EXCURSION) ||
            System.nanoTime() - deadlineNs >= 0)
            throw new IllegalStateException("organic_source_not_current");
        resumeAuthenticated();
        organicSourceDeadlineNs = deadlineNs;
        organicSourceValid = true;
    }

    public record OrganicSlownessReceipt(UUID actor, boolean navigationHeld,
        int remainingTicks, String outcome) {}

    public OrganicSlownessReceipt organicHoldThenSlowness(String effectId,
        int nominalTicks, int maximumElapsedMs) {
        requireServerThread();
        String fingerprint = "organic_hold_then_slowness:" + nominalTicks + ":" + maximumElapsedMs;
        Object previous = prior(effectId, fingerprint);
        if (previous != null) return (OrganicSlownessReceipt) previous;
        requireEffect(Capability.ORGANIC_EXCURSION);
        if (!organicSourceValid || System.nanoTime() - organicSourceDeadlineNs >= 0)
            throw new IllegalStateException("organic_source_not_current");
        finishMovement("organic_negative_excursion");
        presence.stopNavigation();
        var actor = presence.actor();
        boolean heldNavigation = actor.getNavigation().isDone();
        boolean applied = heldNavigation && actor.applyOrganicSlowness(nominalTicks, maximumElapsedMs);
        var receipt = new OrganicSlownessReceipt(actor.getUUID(), heldNavigation,
            applied ? actor.organicSlownessTicks() : 0,
            !heldNavigation ? "navigation_release_uncertain" :
                applied ? "slowness_applied" : "slowness_conflict");
        settle(effectId, fingerprint, receipt);
        return receipt;
    }

    boolean organicMovementActive() { return movingEffectId != null; }

    void finishOrganicFollow(String reason) {
        requireServerThread();
        finishMovement(reason);
        if (presence.active()) presence.stopNavigation();
    }

    int organicSlownessTicks() {
        requireServerThread();
        return presence.active() ? presence.actor().organicSlownessTicks() : 0;
    }

    boolean organicNavigationHeld() {
        requireServerThread();
        return presence.active() && movingEffectId == null && presence.actor().getNavigation().isDone();
    }

    private CompanionFollowController.Snapshot beginMovement(String effectId,
        String fingerprint, Capability capability,
        CompanionFollowController.Mode mode, BlockPos target) {
        return beginMovement(effectId, fingerprint, capability, mode, target, null);
    }

    private CompanionFollowController.Snapshot beginMovement(String effectId,
        String fingerprint, Capability capability,
        CompanionFollowController.Mode mode, BlockPos target, String routeId) {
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
        net.minecraft.world.level.pathfinder.Path selectedRoute = null;
        if (routeId != null) {
            if (approach == null) throw new IllegalStateException("resident_approach_unavailable");
            var routes = approach.routes(target);
            if (routeId.equals(offeredLead)) {
                var lead = approach.sharedLead(routes);
                if (lead == null || !routeId.equals(lead.id()))
                    throw new IllegalStateException("resident_approach_changed");
                target = lead.end();
                selectedRoute = lead.path();
            } else {
                selectedRoute = routes.stream()
                    .filter(route -> route.id().equals(routeId))
                    .map(CompanionResidentApproach.Route::path)
                    .findFirst().orElseThrow(() -> new IllegalStateException("resident_approach_changed"));
            }
        }
        boolean isSharedSegment = routeId != null && routeId.equals(offeredLead);
        offeredLead = null;
        long tick = level.getGameTime();
        // Exact waypoints can take several seconds. tickMovement still
        // checks the short authenticated bridge lease on every game tick.
        long actionTicks = mode == CompanionFollowController.Mode.NAVIGATE_NEARBY
            ? CompanionFollowController.RESIDENT_PROFILE.defaultActionLeaseTicks() : 20;
        long expiry = Math.min(tick + actionTicks, scope.expiresAtTick());
        CompanionFollowController.Command command = new
            CompanionFollowController.Command(effectId, mode,
                mode == CompanionFollowController.Mode.FOLLOW ||
                mode == CompanionFollowController.Mode.RETURN_TO_OWNER ? owner : null,
                target == null ? null : Vec3.atBottomCenterOf(target), null,
                tick, tick, expiry);
        CompanionFollowController.Snapshot snapshot = movement.admit(command, tick, selectedRoute);
        if (isSharedSegment) {
            leadEffect = effectId;
            leadStartedMs = nowMs.getAsLong();
            leadMotion = new CompanionForkMotion(leadStartedMs);
            leadArrivedMs = -1;
        }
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
        if (stopped || held || defending() || !scope.capabilities().contains(capability) ||
            !identityCurrent() || !lease.effectsAllowed())
            throw new IllegalStateException("resident_native_effect_not_current");
        requireStableMobility();
    }

    private void requireStableMobility() {
        String reason = displacementHold();
        if (reason != null) throw new IllegalStateException(reason);
    }

    private String displacementHold() {
        var actor = presence.actor();
        if (actor.isPassenger()) {
            waitingForLanding = true;
            return "resident_native_actor_carried";
        }
        if (waitingForLanding && !actor.onGround() && !actor.isInWater())
            return "resident_native_actor_landing_required";
        waitingForLanding = false;
        return null;
    }

    private boolean identityCurrent() {
        return level.getGameTime() < scope.expiresAtTick() &&
            owner.level() == level && !owner.isRemoved() &&
            presence.active() && presence.actor().level() == level &&
            presence.actor().isAlive() &&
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
