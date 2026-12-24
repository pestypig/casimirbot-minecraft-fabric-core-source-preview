package com.casimirbot.helixcompanion.spike;

import java.util.Objects;
import java.util.Map;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/**
 * Server-tick owner for one private native mission. There is intentionally no
 * game command, packet, or network route that can install a session. The
 * authenticated bridge must perform the owner-grant and source checks before
 * calling install on the server thread.
 */
final class CompanionNativeSessionRegistry {
    private MinecraftServer server;
    private CompanionNativeEffectSession session;
    boolean occupied() { return session != null; }
    private CompanionLocalBridgePump bridgePump;
    private CompanionNativeAdmissionLease admissionLease;
    private String dependencyRevision;
    private CompanionNativeEffectSession.Receipt lastMovementReceipt;
    private CompanionNativeEffectSession.Receipt lastStopReceipt;
    private CompanionWorldKitPickup.Receipt lastKitReceipt;

    /** A client key is only an owner request. The exact native session and
     * current kit-collection lease remain authoritative. */
    CompanionWorldKitPickup.Receipt offerKitFromOwner(ServerPlayer owner,
        long requestId) {
        Objects.requireNonNull(owner);
        MinecraftServer currentServer = owner.getServer();
        requireAdmissionLease(currentServer);
        if (server != currentServer || session == null ||
            !session.belongsTo(currentServer) || session.stopped() ||
            !session.ownerId().equals(owner.getUUID()))
            throw new IllegalStateException("companion_kit_offer_session_invalid");
        lastKitReceipt = session.offerOwnerKit("owner-offer:" + requestId,
            dependencyRevision, owner);
        return lastKitReceipt;
    }

    /** Production installation must join the one-use claim to the exact
     * inert actor prepared under the same review before any effect lease. */
    CompanionLocalClaimAdmission.Admitted installPreparedClaimed(
        MinecraftServer server, ServerLevel level, ServerPlayer owner,
        CompanionPreparedActorRegistry prepared,
        CompanionPresenceRuntime presence, CompanionInventoryCustody custody,
        CompanionWorldKitPickup kit, CompanionSurvivalPlacement.Region region,
        CompanionLocalBridgeClient.Response claim,
        CompanionLocalClaimAdmission.Expected expected,
        CompanionNativeEffectSession session, String dependencyRevision) {
        requireServerThread(server);
        Objects.requireNonNull(prepared).requireClaimCurrent(expected,
            presence, region, owner);
        return installClaimed(server, level, owner, presence, custody, kit,
            region, claim, expected, session, dependencyRevision);
    }

    /** Internal continuation after the prepared-actor check. The returned bearer
     * stays local for pump construction and must never be logged. The caller
     * must still attach an exact bridge pump before dispatching effects. */
    private CompanionLocalClaimAdmission.Admitted installClaimed(
        MinecraftServer server, ServerLevel level, ServerPlayer owner,
        CompanionPresenceRuntime presence, CompanionInventoryCustody custody,
        CompanionWorldKitPickup kit, CompanionSurvivalPlacement.Region region,
        CompanionLocalBridgeClient.Response claim,
        CompanionLocalClaimAdmission.Expected expected,
        CompanionNativeEffectSession session, String dependencyRevision) {
        requireServerThread(server);
        CompanionLocalClaimAdmission.Admitted admitted =
            CompanionLocalClaimAdmission.admit(claim, expected);
        long nowMs = System.currentTimeMillis();
        if (expected.nowMs() > nowMs + 2_000 ||
            nowMs - expected.nowMs() > 2_000 ||
            admitted.expiresAtMs() <= nowMs)
            throw new IllegalArgumentException(
                "companion_install_claim_not_current");
        CompanionNativeInstallPreflight.requireCurrent(server, level, owner,
            presence, custody, kit, region, expected);
        CompanionNativeEffectSession.Identity identity =
            new CompanionNativeEffectSession.Identity(expected.grantId(),
                expected.nativeOwnerGrantId(), expected.taskId(),
                expected.objectiveId(), expected.worldId(),
                expected.sourceBindingId(), expected.companionId(),
                expected.incarnationId(), expected.reviewId(),
                presence.actor().getUUID(), owner.getUUID());
        if (session == null || !session.matches(identity) ||
            !session.matchesDependencyRevision(dependencyRevision))
            throw new IllegalArgumentException(
                "companion_install_session_mismatch");
        CompanionNativeAdmissionLease lease = new CompanionNativeAdmissionLease(
            admitted.expiresAtMs(), System::currentTimeMillis,
            server::isSameThread);
        install(server, session, dependencyRevision);
        admissionLease = lease;
        return admitted;
    }

    void install(MinecraftServer server, CompanionNativeEffectSession session,
        String dependencyRevision) {
        requireServerThread(server);
        Objects.requireNonNull(session);
        if (dependencyRevision == null || dependencyRevision.isBlank())
            throw new IllegalArgumentException("companion_dependency_required");
        if (!session.belongsTo(server) || session.stopped())
            throw new IllegalArgumentException("companion_session_not_current");
        if (this.session != null)
            throw new IllegalStateException("companion_session_already_installed");
        this.server = server;
        this.session = session;
        this.admissionLease = null;
        this.dependencyRevision = dependencyRevision;
        this.lastMovementReceipt = null;
        this.lastStopReceipt = null;
        this.lastKitReceipt = null;
        // Direct fixture installation has no admission lease. Native effects
        // remain unavailable until installPreparedClaimed admits one.
    }

    /** Attach only after a separate authenticated installer has validated the
     * exact owner grant and installed the matching native session. */
    void attachBridgePump(MinecraftServer server,
        CompanionNativeEffectSession.Identity identity,
        CompanionLocalBridgePump pump) {
        requireExactSession(server, identity);
        if (bridgePump != null)
            throw new IllegalStateException("companion_bridge_already_attached");
        bridgePump = Objects.requireNonNull(pump);
    }

    void tick(MinecraftServer server) {
        if (this.server != server || session == null) return;
        requireServerThread(server);
        try {
            if (admissionLease == null) {
                lastStopReceipt = session.stop("native_admission_lease_missing");
                closeBridgePump();
                return;
            }
            if (!admissionLease.everRefreshed()) {
                if (admissionLease.expired()) {
                    lastStopReceipt = session.stop("native_admission_lease_expired");
                    closeBridgePump();
                    return;
                }
                if (bridgePump != null) bridgePump.tick(server.getTickCount());
                return;
            }
            if (!admissionLease.current()) {
                lastStopReceipt = session.stop("native_admission_lease_expired");
                closeBridgePump();
                return;
            }
            CompanionNativeEffectSession.Receipt receipt =
                admissionLease.effectsAllowed()
                    ? session.tickMovement(dependencyRevision) : null;
            if (receipt != null) lastMovementReceipt = receipt;
            if (!session.stopped()) {
                CompanionNativeEffectSession.Receipt guard =
                    session.tickGuard(dependencyRevision);
                if (guard != null) lastStopReceipt = guard;
            }
            if (!session.stopped()) {
                CompanionWorldKitPickup.Receipt kitReceipt =
                    session.tickKitPickup(dependencyRevision);
                if (kitReceipt != null) lastKitReceipt = kitReceipt;
            }
            if (session.stopped() && (bridgePump == null ||
                !bridgePump.stopSettlementInFlight())) closeBridgePump();
            else if (bridgePump != null) bridgePump.tick(server.getTickCount());
        } catch (RuntimeException failure) {
            // The actor may have moved before a tick failed. Hold the native
            // lease and retain the session for explicit reconciliation.
            lastStopReceipt = session.stop("native_tick_failed");
            closeBridgePump();
        }
    }

    CompanionNativeEffectSession.Receipt directStop(MinecraftServer server,
        String reason) {
        requireServerThread(server);
        if (this.server != server || session == null)
            throw new IllegalStateException("companion_session_missing");
        lastStopReceipt = session.stop(reason);
        closeBridgePump();
        return lastStopReceipt;
    }

    CompanionNativeEffectSession.Receipt navigate(MinecraftServer server,
        CompanionNativeEffectSession.Identity identity, String effectId,
        String dependencyRevision, Vec3 waypoint, long expiresAtTick) {
        requireEffectLease(server);
        return requireExactSession(server, identity).navigate(effectId,
            dependencyRevision, waypoint, expiresAtTick);
    }

    CompanionWorldKitPickup.Receipt pickupKit(MinecraftServer server,
        CompanionNativeEffectSession.Identity identity, String transactionId,
        String dependencyRevision, ItemEntity item,
        long expectedCustodyRevision) {
        requireAdmissionLease(server);
        return requireExactSession(server, identity).pickupKit(transactionId,
            dependencyRevision, item, expectedCustodyRevision);
    }

    CompanionNativeEffectSession.Receipt place(MinecraftServer server,
        CompanionNativeEffectSession.Identity identity, String effectId,
        String dependencyRevision, int inventorySlot, BlockPos target,
        BlockState expectedBefore) {
        requireEffectLease(server);
        return requireExactSession(server, identity).place(effectId,
            dependencyRevision, inventorySlot, target, expectedBefore);
    }

    int firstCobblestoneSlot(MinecraftServer server,
        CompanionNativeEffectSession.Identity identity) {
        requireEffectLease(server);
        return requireExactSession(server, identity).firstCobblestoneSlot();
    }

    CompanionNativeEffectSession.Receipt stopExact(MinecraftServer server,
        CompanionNativeEffectSession.Identity identity) {
        lastStopReceipt = requireExactSession(server, identity).stop("owner_stop");
        closeBridgePump();
        return lastStopReceipt;
    }

    /** The bridge must stay alive until its stop receipt reaches the EXE. */
    CompanionNativeEffectSession.Receipt stopFromBridge(MinecraftServer server,
        CompanionNativeEffectSession.Identity identity) {
        lastStopReceipt = requireExactSession(server, identity).stop("owner_stop");
        return lastStopReceipt;
    }

    Map<String, Object> settledWire(MinecraftServer server,
        CompanionNativeEffectSession.Identity identity, String effectId) {
        return requireExactSession(server, identity).settledWire(identity, effectId);
    }

    Map<String, Object> settledWireIfPresent(MinecraftServer server,
        CompanionNativeEffectSession.Identity identity, String effectId) {
        CompanionNativeEffectSession exact = requireExactSession(server, identity);
        return exact.settled(effectId) == null ? null :
            exact.settledWire(identity, effectId);
    }

    CompanionNativeEffectSession.WorldObservation observeExact(
        MinecraftServer server, CompanionNativeEffectSession.Identity identity,
        BlockPos target) {
        return requireExactSession(server, identity).observeExact(identity, target);
    }

    CompanionNativeEffectSession.Receipt holdExact(MinecraftServer server,
        CompanionNativeEffectSession.Identity identity, String reason) {
        lastStopReceipt = requireExactSession(server, identity).stop(reason);
        return lastStopReceipt;
    }

    private CompanionNativeEffectSession requireExactSession(MinecraftServer server,
        CompanionNativeEffectSession.Identity identity) {
        requireServerThread(server);
        if (this.server != server || session == null ||
            !session.belongsTo(server) || !session.matches(identity))
            throw new IllegalStateException("companion_exact_session_missing");
        return session;
    }

    /** Called only after the EXE accepted an authenticated, current poll. */
    void verifiedPoll(MinecraftServer server,
        CompanionNativeEffectSession.Identity identity) {
        verifiedPoll(server, identity, new CompanionNativeBridgePort.CurrentFacts(
            true, false, false, 0, 0, 0, System.currentTimeMillis()));
    }

    void verifiedPoll(MinecraftServer server,
        CompanionNativeEffectSession.Identity identity,
        CompanionNativeBridgePort.CurrentFacts facts) {
        requireExactSession(server, identity);
        if (admissionLease == null || facts == null ||
            facts.manualOverride() || !(facts.active() || facts.kitCollection()))
            throw new IllegalStateException("companion_admission_lease_missing");
        admissionLease.refresh(facts.active());
    }

    private void requireAdmissionLease(MinecraftServer server) {
        requireServerThread(server);
        if (admissionLease == null)
            throw new IllegalStateException("companion_admission_lease_missing");
        if (!admissionLease.current())
            throw new IllegalStateException("companion_admission_lease_expired");
    }

    private void requireEffectLease(MinecraftServer server) {
        requireAdmissionLease(server);
        if (!admissionLease.effectsAllowed())
            throw new IllegalStateException("companion_effect_lease_inactive");
    }

    /** A stop packet is a request, not a grant. The server authenticates the
     * connected player and compares it with the kit owner's bound UUID. */
    boolean directStopForOwner(ServerPlayer player) {
        Objects.requireNonNull(player);
        MinecraftServer currentServer = player.getServer();
        requireServerThread(currentServer);
        if (server != currentServer || session == null ||
            !session.belongsTo(currentServer) ||
            !session.ownerId().equals(player.getUUID()) || session.stopped())
            return false;
        lastStopReceipt = session.stop("owner_stop");
        closeBridgePump();
        return true;
    }

    void clear(MinecraftServer server) {
        if (this.server != server) return;
        requireServerThread(server);
        if (session != null) lastStopReceipt = session.stop("world_stopping");
        closeBridgePump();
        this.server = null;
        this.session = null;
        this.admissionLease = null;
        this.dependencyRevision = null;
    }

    CompanionNativeEffectSession.Receipt lastMovementReceipt() {
        return lastMovementReceipt;
    }

    CompanionNativeEffectSession.Receipt lastStopReceipt() {
        return lastStopReceipt;
    }

    CompanionWorldKitPickup.Receipt lastKitReceipt() {
        return lastKitReceipt;
    }

    List<CompanionWorldKitPickup.Receipt> kitReceipts(MinecraftServer server,
        CompanionNativeEffectSession.Identity identity) {
        return requireExactSession(server, identity).kitReceipts();
    }

    int currentCobblestoneCount(MinecraftServer server,
        CompanionNativeEffectSession.Identity identity) {
        return requireExactSession(server, identity).currentCobblestoneCount();
    }

    private static void requireServerThread(MinecraftServer server) {
        Objects.requireNonNull(server);
        if (!server.isSameThread())
            throw new IllegalStateException("companion_registry_wrong_thread");
    }

    private void closeBridgePump() {
        CompanionLocalBridgePump pump = bridgePump;
        bridgePump = null;
        if (pump != null) pump.close();
    }
}
