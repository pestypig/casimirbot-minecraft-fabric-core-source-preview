package com.casimirbot.helixcompanion.spike;

import java.io.InputStream;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

/** Joins a consumed one-use claim to the already prepared visible actor.
 * Only a verified EXE poll can refresh its lease; claim alone cannot move,
 * pick up kit, or place a block. This installer is server-thread only. */
final class CompanionNativeClaimSessionInstaller {
    private CompanionNativeClaimSessionInstaller() {}

    static void install(MinecraftServer server,
        CompanionPreparedActorRegistry prepared,
        CompanionNativeSessionRegistry sessions,
        CompanionNativeInstallInbox.Ticket ticket,
        CompanionLocalBridgeClient.Response response) {
        Objects.requireNonNull(server);
        Objects.requireNonNull(prepared);
        Objects.requireNonNull(sessions);
        Objects.requireNonNull(ticket);
        Objects.requireNonNull(response);
        if (!server.isSameThread())
            throw new IllegalStateException("companion_install_wrong_thread");
        CompanionPreparedActorRegistry.Reviewed review =
            prepared.reviewedForInstall();
        ServerPlayer owner = server.getPlayerList().getPlayer(review.ownerId());
        if (owner == null)
            throw new IllegalStateException("companion_install_owner_missing");
        CompanionLocalClaimAdmission.Expected expected =
            CompanionNativeClaimExpected.fromCurrent(ticket, prepared,
                server, owner, System.currentTimeMillis());
        installReviewed(server, prepared, sessions, ticket, response,
            owner, expected);
    }

    /** Post-authentication assembly seam. The production entrypoint above
     * derives both inputs from the connected player list and selected source;
     * GameTests use their already registered simulated world player. */
    static void installReviewed(MinecraftServer server,
        CompanionPreparedActorRegistry prepared,
        CompanionNativeSessionRegistry sessions,
        CompanionNativeInstallInbox.Ticket ticket,
        CompanionLocalBridgeClient.Response response,
        ServerPlayer owner,
        CompanionLocalClaimAdmission.Expected expected) {
        ServerLevel level = (ServerLevel) owner.level();
        CompanionLocalClaimAdmission.Admitted admitted =
            CompanionLocalClaimAdmission.admit(response, expected);
        CompanionSurvivalPlacement.Region region =
            prepared.regionForInstall();
        long remainingTicks = (admitted.expiresAtMs() -
            System.currentTimeMillis()) / 50L;
        if (remainingTicks < 1)
            throw new IllegalStateException("companion_install_lease_expired");
        long expiresAtTick = Math.min(region.expiresAtTick(),
            level.getGameTime() + remainingTicks);
        if (expiresAtTick <= level.getGameTime())
            throw new IllegalStateException("companion_install_lease_expired");
        CompanionPresenceRuntime presence = null;
        CompanionLocalBridgeClient client = null;
        boolean installed = false;
        try {
            SpikeCompanionEntity actor = prepared.actorForInstall(
                prepared.reviewedForInstall());
            presence = new CompanionPresenceRuntime(
                new CompanionPresenceRuntime.Profile(
                    expected.companionId(),
                    "minecraft:" + owner.getUUID(),
                    expected.nativeOwnerGrantId(),
                    expected.ownerPlayerRef(),
                    "resident.minecraft.companion-placement.v1",
                    controllerClassHash()),
                actor, level, expected.incarnationId(),
                expected.sourceBindingId(), expiresAtTick);
            presence.admit(expected.grantId(),
                expected.nativeOwnerGrantId());
            CompanionInventoryCustody custody =
                new CompanionInventoryCustody(presence);
            CompanionWorldKitPickup kit = new CompanionWorldKitPickup(
                presence, custody, level, region, owner.getUUID());
            String nativeRevision = "native-grant:" +
                expected.nativeOwnerGrantId();
            AtomicReference<CompanionNativeBridgePort.CurrentFacts> facts =
                new AtomicReference<>();
            CompanionPresenceRuntime activePresence = presence;
            CompanionNativeEffectSession session =
                new CompanionNativeEffectSession(presence,
                    new CompanionFollowController(presence,
                        CompanionFollowController.C1_PROFILE),
                    custody, kit, level,
                    new CompanionNativeEffectSession.Scope(
                        expected.grantId(), expected.nativeOwnerGrantId(),
                        expected.taskId(), expected.objectiveId(),
                        expected.worldId(), expected.sourceBindingId(),
                        expected.companionId(), nativeRevision, region),
                    () -> currentKitFacts(facts.get()) &&
                        activePresence.active());
            sessions.installPreparedClaimed(server, level, owner, prepared,
                presence, custody, kit, region, response, expected, session,
                nativeRevision);
            installed = true;
            CompanionNativeEffectSession.Identity identity =
                new CompanionNativeEffectSession.Identity(
                    expected.grantId(), expected.nativeOwnerGrantId(),
                    expected.taskId(), expected.objectiveId(),
                    expected.worldId(), expected.sourceBindingId(),
                    expected.companionId(), expected.incarnationId(),
                    expected.reviewId(), actor.getUUID(), owner.getUUID());
            client = new CompanionLocalBridgeClient(ticket.claimEndpoint(),
                admitted.bridgeCredential());
            CompanionNativeBridgePort port = new CompanionNativeBridgePort(
                server, level, sessions, identity, expected.grantId(),
                nativeRevision, expiresAtTick, facts::get,
                System::currentTimeMillis);
            CompanionLocalBridgePump pump = new CompanionLocalBridgePump(
                client, identityMap(expected), port, server::execute,
                server::isSameThread,
                () -> sessions.verifiedPoll(server, identity, facts.get()),
                facts::set);
            sessions.attachBridgePump(server, identity, pump);
        } catch (RuntimeException rejected) {
            if (installed) {
                try { sessions.directStop(server, "install_failed"); }
                catch (RuntimeException ignored) { /* Keep the original error. */ }
            }
            if (presence != null) {
                try { presence.cleanup("install_failed", "install_failed", true); }
                catch (RuntimeException ignored) { /* Actor remains fail closed. */ }
            }
            if (client != null) client.close();
            throw new IllegalStateException("companion_install_rejected");
        }
    }

    private static boolean currentKitFacts(
        CompanionNativeBridgePort.CurrentFacts facts) {
        if (facts == null || facts.manualOverride() ||
            !(facts.active() || facts.kitCollection())) return false;
        long now = System.currentTimeMillis();
        return facts.observedAtMs() <= now &&
            now - facts.observedAtMs() <= 2_000;
    }

    private static Map<String, String> identityMap(
        CompanionLocalClaimAdmission.Expected expected) {
        return Map.of(
            "grant_id", expected.grantId(),
            "native_owner_grant_id", expected.nativeOwnerGrantId(),
            "codex_task_id", expected.taskId(),
            "objective_id", expected.objectiveId(),
            "owner_review_id", expected.reviewId(),
            "world_id", expected.worldId(),
            "source_binding_id", expected.sourceBindingId(),
            "companion_id", expected.companionId(),
            "incarnation_id", expected.incarnationId());
    }

    private static String controllerClassHash() {
        try (InputStream source = CompanionFollowController.class
            .getResourceAsStream("CompanionFollowController.class")) {
            if (source == null)
                throw new IllegalStateException("companion_controller_missing");
            byte[] digest = MessageDigest.getInstance("SHA-256")
                .digest(source.readAllBytes());
            return "sha256:" + HexFormat.of().formatHex(digest);
        } catch (Exception unavailable) {
            throw new IllegalStateException("companion_controller_missing");
        }
    }
}
