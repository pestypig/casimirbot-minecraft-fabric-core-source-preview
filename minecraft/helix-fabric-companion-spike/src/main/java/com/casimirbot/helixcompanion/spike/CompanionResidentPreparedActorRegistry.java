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
    static final int MAX_EARLIER_REVIEWS = 8;
    record Reviewed(String sessionId, String reviewId, String worldId,
        String worldName, String dimensionId, String companionId,
        String incarnationId, String hostedRoomId, String localRoomId,
        String sourceId, String ownerPlayerRef, UUID ownerId, BlockPos spawn,
        BlockPos protectedMin, BlockPos protectedMax,
        Set<String> capabilities, long expiresAtMs, CompanionResidentChestTransfer.Plan chestPlan,
        CompanionResidentGuardPlan guard, CompanionResidentStorageSearch storageSearch, boolean subscriberSetupGuard) {
        Reviewed(String sessionId, String reviewId, String worldId, String worldName, String dimensionId,
            String companionId, String incarnationId, String hostedRoomId, String localRoomId, String sourceId,
            String ownerPlayerRef, UUID ownerId, BlockPos spawn, BlockPos protectedMin, BlockPos protectedMax,
            Set<String> capabilities, long expiresAtMs, CompanionResidentChestTransfer.Plan chestPlan,
            CompanionResidentGuardPlan guard, CompanionResidentStorageSearch storageSearch) {
            this(sessionId, reviewId, worldId, worldName, dimensionId, companionId, incarnationId, hostedRoomId,
                localRoomId, sourceId, ownerPlayerRef, ownerId, spawn, protectedMin, protectedMax, capabilities,
                expiresAtMs, chestPlan, guard, storageSearch, false);
        }
        Reviewed(String sessionId, String reviewId, String worldId,
            String worldName, String dimensionId, String companionId,
            String incarnationId, String hostedRoomId, String localRoomId,
            String sourceId, String ownerPlayerRef, UUID ownerId, BlockPos spawn,
            BlockPos protectedMin, BlockPos protectedMax, Set<String> capabilities, long expiresAtMs,
            CompanionResidentChestTransfer.Plan chestPlan, CompanionResidentGuardPlan guard) {
            this(sessionId, reviewId, worldId, worldName, dimensionId, companionId, incarnationId,
                hostedRoomId, localRoomId, sourceId, ownerPlayerRef, ownerId, spawn, protectedMin,
                protectedMax, capabilities, expiresAtMs, chestPlan, guard, null);
        }
        Reviewed(String sessionId, String reviewId, String worldId,
            String worldName, String dimensionId, String companionId,
            String incarnationId, String hostedRoomId, String localRoomId,
            String sourceId, String ownerPlayerRef, UUID ownerId, BlockPos spawn,
            BlockPos protectedMin, BlockPos protectedMax, Set<String> capabilities,
            long expiresAtMs, CompanionResidentChestTransfer.Plan chestPlan) {
            this(sessionId, reviewId, worldId, worldName, dimensionId, companionId,
                incarnationId, hostedRoomId, localRoomId, sourceId, ownerPlayerRef, ownerId, spawn,
                protectedMin, protectedMax, capabilities, expiresAtMs, chestPlan, null);
        }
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

    record PriorReview(String reviewId, Set<String> capabilities, long expiresAtMs,
        String localRoomId, boolean storageVoiceChanged, CompanionResidentStorageSearch.Voice previousStorageVoice,
        Integer previousStorageTurnLimit, Integer previousStorageBatchLimit, String hostedRoomId) {
        PriorReview(String reviewId, Set<String> capabilities, long expiresAtMs, String localRoomId,
            boolean voiceChanged, CompanionResidentStorageSearch.Voice oldVoice, Integer turnLimit, Integer batchLimit) {
            this(reviewId, capabilities, expiresAtMs, localRoomId, voiceChanged, oldVoice, turnLimit, batchLimit, null);
        }
        PriorReview(String reviewId, Set<String> capabilities, long expiresAtMs) {
            this(reviewId, capabilities, expiresAtMs, null);
        }
        PriorReview(String reviewId, Set<String> capabilities, long expiresAtMs, String localRoomId) {
            this(reviewId, capabilities, expiresAtMs, localRoomId, false, null, null, null);
        }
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

    void acceptPassage(ServerLevel world, ServerPlayer player, Reviewed scope, SpikeCompanionEntity existing) {
        requireServerThread(world.getServer());
        if (actor != null || existing != SpikePassageLive.body() || !valid(world,player,scope) ||
            world.getEntity(existing.getUUID()) != existing || !existing.blockPosition().equals(scope.spawn()) ||
            !existing.isAlive() || existing.hasCanonicalItems() || !existing.getNavigation().isDone() ||
            !world.noCollision(existing) || existing.getBoundingBox().intersects(protectedArea(scope)))
            throw new IllegalStateException("passage_handoff_invalid");
        existing.rememberResidentReview(reviewFingerprint(scope));
        if (SpikePassageLive.borrowed(existing)) existing.preservePassageBody();
        server = world.getServer();
        level = world;
        owner = player;
        actor = existing;
        reviewed = scope;
    }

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
        reattach(world, player, scope, expectedActorId, prior, rejoinStoppedActor, List.of());
    }

    void reattach(ServerLevel world, ServerPlayer player, Reviewed scope,
        UUID expectedActorId, PriorReview prior, boolean rejoinStoppedActor, List<PriorReview> earlier) {
        reattach(world, player, scope, expectedActorId, prior, rejoinStoppedActor, earlier, null, null);
    }

    // The saved sort proves identity and settled custody only. Today's
    // source may have been refilled or reversed since the old deposit.
    void reattachCompletedStorage(ServerLevel world, ServerPlayer player, Reviewed scope, UUID actorId,
        CompanionResidentActorPreparationPump.CompletedStorage old) {
        var next = scope.chestPlan();
        var storage = old.storage();
        var policy = storage == null ? null : storage.sort();
        if (!CompanionResidentActorPreparationPump.isSetupApproval(scope.reviewId()) ||
            scope.subscriberSetupGuard() || next == null || next.guardPost() != null || next.detour() != null ||
            scope.guard() != null || scope.storageSearch() != null ||
            !scope.capabilities().equals(Set.of("navigate", "chest_transfer")) ||
            old.expiry() <= 0 || old.expiry() > nowMs.getAsLong() || old.session().equals(scope.sessionId()) ||
            !old.local().equals(scope.localRoomId()) || !old.review().matches("subscriber_review:[a-f0-9]{64}") ||
            policy == null || !policy.rankSources() || policy.chests().size() != 2 ||
            storage.turnLimit() != 1 || storage.voice() != null || storage.standingGuard() != null || storage.chatOnly() ||
            !scope.dimensionId().equals(storage.dimension()) || next.expectedSourceCount() != next.count() ||
            next.expectedDestinationCount() != 0 || !policy.rules().equals(List.of(
                new CompanionResidentStorageSortPolicy.Rule(net.minecraft.core.registries.BuiltInRegistries.ITEM
                    .getKey(next.item()).toString(), List.of("source"), "destination"))))
            throw new IllegalStateException("resident_storage_claim_invalid");
        var before = policy.chests().get("source");
        var after = policy.chests().get("destination");
        if (!(sameChest(before,next.source()) && sameChest(after,next.destination()) ||
              sameChest(after,next.source()) && sameChest(before,next.destination())))
            throw new IllegalStateException("resident_storage_claim_invalid");
        var prior = new Reviewed(old.session(), old.review(), scope.worldId(), scope.worldName(),
            scope.dimensionId(), scope.companionId(), scope.incarnationId(), old.hosted(), old.local(),
            scope.sourceId(), scope.ownerPlayerRef(), scope.ownerId(), scope.spawn(), old.min(), old.max(),
            Set.of("inventory"), old.expiry(), null, null, storage);
        requireServerThread(world.getServer());
        var candidate = loadedOwnedActor(world, player, actorId);
        if (!candidate.matchesResidentReview(reviewFingerprint(scope))) {
            var receipt = candidate.residentChestReceipt();
            int count = next.count();
            if (actor != null || HelixCompanionSpikeMod.residentSessions().hasUnstoppedSession(world.getServer()) ||
                !candidate.matchesResidentReview(reviewFingerprint(prior)) || candidate.hasCanonicalItems() ||
                receipt == null || !receipt.sessionId().equals(old.session() + ":sort:1") ||
                !receipt.effectId().equals("sort:" + old.job() + ":1:deposit") ||
                !receipt.evidence().equals("native:chest:deposit:0:0:" + count + ":0:0:" + count) ||
                !receipt.fromAfter().isEmpty() || !receipt.toAfter().is(next.item()) || receipt.toAfter().getCount() != count ||
                !validIdentity(world, player, scope) || !candidate.blockPosition().equals(scope.spawn()))
                throw new IllegalStateException("resident_storage_custody_unconfirmed");
            var fresh = CompanionResidentChestTransfer.prepareBatch(world, next.source(), next.destination(), next.item(), count);
            if (fresh == null || fresh.count() != count || fresh.expectedSourceCount() != count ||
                fresh.expectedDestinationCount() != 0 ||
                (next.reviewedSlots() != null && !next.reviewedSlots().equals(fresh.reviewedSlots())))
                throw new IllegalStateException("resident_storage_chests_changed");
            // A successful handoff consumes the old fingerprint. A retry of
            // this exact new review uses normal recovery, including pickup.
            candidate.rememberResidentReview(reviewFingerprint(scope));
        }
        reattach(world, player, scope, actorId);
    }

    private static boolean sameChest(CompanionResidentChestTransfer.Target a, CompanionResidentChestTransfer.Target b) {
        return a != null && a.anchor().equals(b.anchor()) && Objects.equals(a.partner(),b.partner()) &&
            a.block().equals(b.block());
    }

    // A second job has fresh effect keys. Only the same expired review on the
    // same entity, with a measured deposit, can authorize the first handoff.
    void reattachStandingJob(ServerLevel world, ServerPlayer player, Reviewed scope,
        UUID expectedActorId, String oldSession, long oldExpiry, CompanionResidentChestTransfer.Plan oldPlan) {
        var next = scope.chestPlan();
        if (!scope.subscriberSetupGuard() || !scope.capabilities().equals(Set.of("navigate", "defend", "chest_transfer")) ||
            scope.storageSearch() != null || scope.guard() != null || oldSession.equals(scope.sessionId()) ||
            oldExpiry <= 0 || oldExpiry > nowMs.getAsLong() || !sameStandingTransfer(oldPlan, next))
            throw new IllegalStateException("resident_actor_reattachment_rejected");
        var old = new Reviewed(oldSession, scope.reviewId(), scope.worldId(), scope.worldName(),
            scope.dimensionId(), scope.companionId(), scope.incarnationId(), scope.hostedRoomId(),
            scope.localRoomId(), scope.sourceId(), scope.ownerPlayerRef(), scope.ownerId(), scope.spawn(),
            oldPlan.source().anchor(), oldPlan.source().anchor(), scope.capabilities(), oldExpiry, oldPlan, null, null, true);
        reattach(world, player, scope, expectedActorId, null, false, List.of(), old, null);
    }

    // The desktop proved an empty effect journal. Require the very same
    // saved review and verify custody independently on the server thread.
    void reattachIdleJob(ServerLevel world, ServerPlayer player, Reviewed scope,
        UUID actorId, CompanionResidentActorPreparationPump.IdleJob prior) {
        var plan = scope.chestPlan();
        if (!scope.subscriberSetupGuard() || plan == null || plan.guardPost() == null ||
            plan.reviewedSlots() == null || plan.detour() != null || scope.storageSearch() != null ||
            scope.guard() != null || !scope.capabilities().equals(Set.of("navigate", "chest_transfer", "defend")) ||
            prior.session().equals(scope.sessionId()) || prior.review().equals(scope.reviewId()) ||
            prior.expiry() <= 0 || prior.expiry() > nowMs.getAsLong() ||
            java.util.stream.Stream.of(prior.local(), prior.hosted(), scope.localRoomId(), scope.hostedRoomId())
                .distinct().count() != 4)
            throw new IllegalStateException("resident_actor_reattachment_rejected");
        var old = new Reviewed(prior.session(), prior.review(), scope.worldId(), scope.worldName(),
            scope.dimensionId(), scope.companionId(), scope.incarnationId(), prior.hosted(), prior.local(),
            scope.sourceId(), scope.ownerPlayerRef(), scope.ownerId(), scope.spawn(), plan.source().anchor(),
            plan.source().anchor(), scope.capabilities(), prior.expiry(), plan, null, null, true);
        reattach(world, player, scope, actorId, null, false, List.of(), null, old);
    }

    static boolean sameStandingTransfer(CompanionResidentChestTransfer.Plan before,
        CompanionResidentChestTransfer.Plan after) {
        return before != null && after != null && before.reviewedSlots() != null && after.reviewedSlots() != null &&
            before.guardPost() != null && before.guardPost().equals(after.guardPost()) &&
            before.detour() == null && after.detour() == null &&
            before.item() == after.item() && before.count() == after.count() &&
            ((before.source().equals(after.source()) && before.destination().equals(after.destination())) ||
            (before.source().equals(after.destination()) && before.destination().equals(after.source())));
    }

    private void reattach(ServerLevel world, ServerPlayer player, Reviewed scope, UUID expectedActorId,
        PriorReview prior, boolean rejoinStoppedActor, List<PriorReview> earlier, Reviewed completedJob, Reviewed idleJob) {
        if (!earlier.isEmpty() && (earlier.size() > MAX_EARLIER_REVIEWS || prior == null ||
            rejoinStoppedActor || scope.chestPlan() == null || scope.storageSearch() != null ||
            scope.guard() != null))
            throw new IllegalStateException("resident_actor_reattachment_rejected");
        MinecraftServer current = Objects.requireNonNull(world).getServer();
        requireServerThread(current);
        SpikeCompanionEntity candidate = loadedOwnedActor(world, player, expectedActorId);
        if ((rejoinStoppedActor && prior != null) ||
            (actor != null && actor != candidate) || !validIdentity(world, player, scope) ||
            !candidate.blockPosition().equals(scope.spawn()))
            throw new IllegalStateException("resident_actor_reattachment_rejected");
        String fingerprint = reviewFingerprint(scope);
        if (idleJob != null) {
            var receipt = candidate.residentChestReceipt();
            if (candidate.hasCanonicalItems() ||
                (receipt != null && (!receipt.evidence().startsWith("native:chest:deposit:") ||
                    receipt.sessionId().equals(idleJob.sessionId()) || receipt.sessionId().equals(scope.sessionId()))) ||
                (!candidate.matchesResidentReview(fingerprint) &&
                    !candidate.matchesResidentReview(reviewFingerprint(idleJob))))
                throw new IllegalStateException("resident_actor_reattachment_rejected");
        } else if (!candidate.matchesResidentReview(fingerprint) && completedJob != null) {
            var receipt = candidate.residentChestReceipt();
            if (!candidate.matchesResidentReview(reviewFingerprint(completedJob)) || receipt == null ||
                !receipt.evidence().startsWith("native:chest:deposit:") ||
                receipt.measuredStatus(candidate, completedJob.sessionId(), completedJob.chestPlan()) == null)
                throw new IllegalStateException("resident_actor_reattachment_rejected");
        } else if (!candidate.matchesResidentReview(fingerprint)) {
            boolean stopped = rejoinStoppedActor && !candidate.hasResidentReview(player.getUUID());
            // The desktop authenticates an explicit Stop for this exact actor.
            // A Stop recorded while Minecraft was closed cannot clear its saved review.
            boolean stoppedWhileOffline = rejoinStoppedActor && actor == null &&
                candidate.residentReviewRestoredFromSave() &&
                !HelixCompanionSpikeMod.residentSessions().hasUnstoppedSession(current);
            if (!stopped && !stoppedWhileOffline && !matchesExpiredReview(candidate, scope, prior) &&
                earlier.stream().noneMatch(review -> matchesExpiredReview(candidate, scope, review)))
                throw new IllegalStateException("resident_actor_reattachment_rejected");
            if (stoppedWhileOffline) candidate.forgetResidentReview();
        }
        candidate.rememberResidentReview(fingerprint);
        candidate.getNavigation().stop();
        server = current;
        level = world;
        owner = player;
        actor = candidate;
        reviewed = scope;
        rejoinedStoppedActor = rejoinStoppedActor;
    }

    // A disconnected guard can have a revoked fingerprint after F10. Only
    // accept an explicitly renewed guard with the very same measured deposit.
    void reattachDeliveredGuard(ServerLevel world, ServerPlayer player, Reviewed scope,
        UUID expectedActorId, PriorReview prior) {
        reattachDeliveredGuard(world, player, scope, expectedActorId, prior, List.of());
    }

    void reattachDeliveredGuard(ServerLevel world, ServerPlayer player, Reviewed scope,
        UUID expectedActorId, PriorReview prior, List<PriorReview> earlier) {
        var candidate = loadedOwnedActor(world, player, expectedActorId);
        var receipt = candidate.residentChestReceipt();
        var plan = scope.chestPlan();
        if (prior == null || prior.expiresAtMs() <= 0 || prior.expiresAtMs() > nowMs.getAsLong() ||
            !prior.reviewId().matches("subscriber_review:[a-f0-9]{64}") ||
            !scope.reviewId().matches("subscriber_review:[a-f0-9]{64}") ||
            prior.reviewId().equals(scope.reviewId()) || !prior.capabilities().equals(scope.capabilities()) ||
            !scope.capabilities().equals(Set.of("navigate","defend","chest_transfer")) ||
            plan == null || plan.reviewedSlots() == null || plan.guardPost() == null ||
            scope.guard() != null || scope.storageSearch() != null ||
            receipt == null || !receipt.evidence().startsWith("native:chest:deposit:") ||
            receipt.measuredStatus(candidate, scope.sessionId(), plan) == null)
            throw new IllegalStateException("resident_actor_reattachment_rejected");
        // A failed room setup can leave the original review on the entity.
        // Retain the same deposit, owner and post checks for every fingerprint.
        if (earlier.size() > MAX_EARLIER_REVIEWS || (!earlier.isEmpty() &&
            (prior.localRoomId() != null || prior.hostedRoomId() != null)))
            throw new IllegalStateException("resident_actor_reattachment_rejected");
        long previousExpiry = prior.expiresAtMs();
        var ids = new java.util.HashSet<>(Set.of(prior.reviewId(), scope.reviewId()));
        for (var review : earlier) {
            if (review.expiresAtMs() <= 0 || review.expiresAtMs() >= previousExpiry ||
                !review.reviewId().matches("subscriber_review:[a-f0-9]{64}") || !ids.add(review.reviewId()) ||
                !review.capabilities().equals(scope.capabilities()) ||
                review.localRoomId() != null || review.hostedRoomId() != null)
                throw new IllegalStateException("resident_actor_reattachment_rejected");
            previousExpiry = review.expiresAtMs();
        }
        if (candidate.hasResidentReview(player.getUUID()))
            reattach(world, player, scope, expectedActorId, prior, false, earlier);
        else
            reattach(world, player, scope, expectedActorId, null, true);
    }

    private boolean matchesExpiredReview(SpikeCompanionEntity candidate,
        Reviewed scope, PriorReview prior) {
        if (prior == null || !text(prior.reviewId()) || scope.reviewId().equals(prior.reviewId()) ||
            prior.expiresAtMs() <= 0 || prior.expiresAtMs() > nowMs.getAsLong() ||
            prior.capabilities().isEmpty() || !scope.capabilities().containsAll(prior.capabilities()))
            return false;
        // A guard continuation can replace a closed job's pair of rooms. Check
        // the saved actor against both old room IDs and its unchanged plan.
        if (prior.hostedRoomId() != null) {
            if (!text(prior.hostedRoomId()) || !text(prior.localRoomId()) ||
                !prior.reviewId().matches("subscriber_review:[a-f0-9]{64}") ||
                !scope.reviewId().matches("subscriber_review:[a-f0-9]{64}") ||
                !prior.capabilities().equals(Set.of("navigate", "chest_transfer", "defend")) ||
                !prior.capabilities().equals(scope.capabilities()) || scope.chestPlan() == null ||
                scope.chestPlan().guardPost() == null || scope.chestPlan().reviewedSlots() == null ||
                scope.storageSearch() != null || scope.guard() != null ||
                java.util.stream.Stream.of(prior.localRoomId(), prior.hostedRoomId(), scope.localRoomId(),
                    scope.hostedRoomId()).distinct().count() != 4) return false;
        } else if (prior.localRoomId() != null &&
            (!text(prior.localRoomId()) || prior.localRoomId().equals(scope.localRoomId()) ||
                prior.localRoomId().equals(scope.hostedRoomId()) || scope.storageSearch() == null ||
                !prior.capabilities().equals(scope.capabilities()) ||
                !prior.capabilities().contains("inventory") ||
                !scope.capabilities().equals(prior.capabilities())))
            return false;
        String previousLocalRoom = prior.localRoomId() == null ? scope.localRoomId() : prior.localRoomId();
        var previousStorage = scope.storageSearch();
        if (prior.storageVoiceChanged() || prior.previousStorageTurnLimit() != null ||
            prior.previousStorageBatchLimit() != null) {
            if (prior.localRoomId() != null || previousStorage == null ||
                !prior.capabilities().contains("inventory") || !scope.capabilities().equals(prior.capabilities()))
                return false;
            var priorTurnLimit = prior.previousStorageTurnLimit();
            if (priorTurnLimit != null && (priorTurnLimit < 1 || priorTurnLimit >= previousStorage.turnLimit()))
                return false;
            var previousSort = previousStorage.sort();
            var priorBatchLimit = prior.previousStorageBatchLimit();
            if (priorBatchLimit != null) {
                if (previousSort == null || priorBatchLimit < 1 || priorBatchLimit >= previousSort.maxBatches())
                    return false;
                previousSort = new CompanionResidentStorageSortPolicy(previousSort.chests(), previousSort.rules(),
                    priorBatchLimit, previousSort.rankSources());
            }
            previousStorage = new CompanionResidentStorageSearch(previousStorage.dimension(), previousStorage.min(),
                previousStorage.max(), priorTurnLimit == null ? previousStorage.turnLimit() : priorTurnLimit,
                previousSort, prior.storageVoiceChanged() ? prior.previousStorageVoice() : previousStorage.voice(),
                previousStorage.standingGuard(), previousStorage.chatOnly());
        }
        var previous = new Reviewed(scope.sessionId(), prior.reviewId(), scope.worldId(),
            scope.worldName(), scope.dimensionId(), scope.companionId(), scope.incarnationId(),
            prior.hostedRoomId() == null ? scope.hostedRoomId() : prior.hostedRoomId(),
            previousLocalRoom, scope.sourceId(), scope.ownerPlayerRef(),
            scope.ownerId(), scope.spawn(), scope.protectedMin(), scope.protectedMax(),
            prior.capabilities(), prior.expiresAtMs(),
            prior.capabilities().contains("chest_transfer") ? scope.chestPlan() : null, scope.guard(),
            prior.capabilities().contains("inventory") ? previousStorage : null);
        if (candidate.matchesResidentReview(reviewFingerprint(previous))) return true;
        // Setup-backed subscriber jobs include a marker in the original fingerprint.
        // A fresh timed review may carry only an intact, measured pickup across
        // that boundary. It cannot substitute a new room, plan or inventory.
        if (!CompanionResidentActorPreparationPump.isSetupApproval(prior.reviewId()) ||
            !scope.reviewId().matches("subscriber_review:[a-f0-9]{64}") ||
            prior.localRoomId() != null || prior.hostedRoomId() != null ||
            scope.storageSearch() != null || scope.guard() != null || scope.subscriberSetupGuard() ||
            !scope.capabilities().equals(Set.of("navigate", "chest_transfer", "defend")) ||
            !prior.capabilities().equals(scope.capabilities())) return false;
        var plan = scope.chestPlan();
        var receipt = candidate.residentChestReceipt();
        if (plan == null || plan.guardPost() == null || plan.guardPost().radius() != 2 ||
            plan.reviewedSlots() == null || plan.detour() != null || plan.count() != 5 ||
            plan.item() != net.minecraft.world.item.Items.COBBLESTONE ||
            receipt == null || !receipt.retainsWithdrawal(candidate, scope.sessionId(), plan) ||
            receipt.measuredStatus(candidate, scope.sessionId(), plan) == null) return false;
        var setup = new Reviewed(previous.sessionId(), previous.reviewId(), previous.worldId(),
            previous.worldName(), previous.dimensionId(), previous.companionId(), previous.incarnationId(),
            previous.hostedRoomId(), previous.localRoomId(), previous.sourceId(), previous.ownerPlayerRef(),
            previous.ownerId(), previous.spawn(), previous.protectedMin(), previous.protectedMax(),
            previous.capabilities(), previous.expiresAtMs(), plan, null, null, true);
        return candidate.matchesResidentReview(reviewFingerprint(setup));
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
            if (rejoinedStoppedActor || actor.retainedPassageBody() || actor.getUUID().equals(stoppedActorId)) {
                if (actor.hasResidentReview(player.getUUID())) actor.forgetResidentReview();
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
            && validStorageSpawn(scope)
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

    private boolean validStorageSpawn(Reviewed scope) {
        var area = scope.storageSearch();
        return area == null || area.sort() == null ||
            CompanionResidentStorageSearch.contains(area.min(), area.max(), scope.spawn()) &&
            CompanionResidentStorageSearch.contains(area.min(), area.max(), scope.spawn().above());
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
            (scope.storageSearch() != null && (!scope.capabilities().equals(scope.storageSearch().standingGuard() == null
                    ? Set.of("inventory") : Set.of("inventory", "defend")) ||
                !scope.storageSearch().dimension().equals(scope.dimensionId()) ||
                scope.storageSearch().standingGuard() != null &&
                    CompanionResidentStorageSearch.contains(scope.protectedMin(), scope.protectedMax(),
                        scope.storageSearch().standingGuard().position()))) ||
            (scope.chestPlan() != null && !scope.capabilities().contains("navigate")) ||
            (scope.capabilities().contains("repair_gap") != (scope.guard() != null && scope.guard().repair() != null)) ||
            (scope.guard() != null && (!scope.capabilities().equals(scope.guard().capabilities()) ||
                !scope.guard().validTarget(scope.dimensionId(), scope.protectedMin(), scope.protectedMax()))) ||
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
                "defend", "organic_excursion", "chest_transfer", "repair_gap")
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
        if (scope.guard() != null) identity.add(scope.guard());
        if (scope.storageSearch() != null) identity.add(scope.storageSearch().toString());
        if (scope.subscriberSetupGuard()) identity.add("subscriber_setup_guard");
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
