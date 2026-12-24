package com.casimirbot.helixcompanion.spike;

import java.io.InputStream;
import java.security.MessageDigest;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.Set;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

/** Joins an exact, consumed resident claim to its already visible actor.
 * Installation is deliberately held: a separate authenticated live lease is
 * required before any movement, inventory transfer, or placement. */
final class CompanionResidentNativeClaimInstaller {
    record Installed(CompanionResidentNativeSession session,
        String bridgeCredential) {}
    private CompanionResidentNativeClaimInstaller() {}

    static Installed install(MinecraftServer server,
        CompanionResidentPreparedActorRegistry prepared,
        CompanionResidentNativeHost host,
        CompanionResidentInstallInbox.Ticket ticket, String body) {
        if (server == null || !server.isSameThread())
            throw new IllegalStateException("resident_install_wrong_thread");
        var snapshot = prepared.inspect();
        if (snapshot == null || ticket == null ||
            !ticket.expected().equals(snapshot.ticketExpected()))
            throw new IllegalStateException("resident_install_actor_changed");
        var reviewed = prepared.reviewedForInstall(snapshot);
        ServerPlayer owner = prepared.ownerForInstall(snapshot);
        SpikeCompanionEntity actor = prepared.actorForInstall(snapshot);
        if (owner.getServer() != server || actor.isRemoved())
            throw new IllegalStateException("resident_install_actor_changed");
        long now = System.currentTimeMillis();
        // Admission checks every returned field, including room and source.
        // The bearer is intentionally unused until an authenticated mailbox
        // can refresh a short effect lease.
        var admitted = CompanionResidentClaimAdmission.admit(body, ticket,
            snapshot, reviewed, now);
        ServerLevel level = (ServerLevel) owner.level();
        long remainingTicks = (reviewed.expiresAtMs() - now) / 50L;
        if (remainingTicks < 1 || level.getGameTime() >
            Long.MAX_VALUE - remainingTicks)
            throw new IllegalStateException("resident_install_expired");
        long expiryTick = level.getGameTime() + remainingTicks;
        var nativeCapabilities = EnumSet.noneOf(
            CompanionResidentNativeSession.Capability.class);
        for (String value : reviewed.capabilities()) {
            nativeCapabilities.add(switch (value) {
                    case "follow" -> CompanionResidentNativeSession.Capability.FOLLOW;
                    case "navigate" -> CompanionResidentNativeSession.Capability.NAVIGATE;
                    case "inventory" -> CompanionResidentNativeSession.Capability.INVENTORY;
                    case "receive_items" -> CompanionResidentNativeSession.Capability.RECEIVE_ITEMS;
                    case "return_items" -> CompanionResidentNativeSession.Capability.RETURN_ITEMS;
                    case "craft" -> CompanionResidentNativeSession.Capability.CRAFT;
                    case "mine" -> CompanionResidentNativeSession.Capability.MINE;
                    case "repair_gap" -> CompanionResidentNativeSession.Capability.REPAIR_GAP;
                    case "defend" -> CompanionResidentNativeSession.Capability.DEFEND;
                    case "equip" -> CompanionResidentNativeSession.Capability.EQUIP;
                    case "native_place" -> CompanionResidentNativeSession.Capability.NATIVE_PLACE;
                    case "command_build" -> CompanionResidentNativeSession.Capability.COMMAND_BUILD;
                    case "organic_excursion" -> CompanionResidentNativeSession.Capability.ORGANIC_EXCURSION;
                    case "chest_transfer" -> CompanionResidentNativeSession.Capability.CHEST_TRANSFER;
                    default -> throw new IllegalArgumentException(
                        "resident_install_capability_invalid");
                });
        }
        if (nativeCapabilities.isEmpty())
            throw new IllegalStateException("resident_native_capability_absent");
        var presence = new CompanionPresenceRuntime(
            new CompanionPresenceRuntime.Profile(reviewed.companionId(),
                "minecraft:" + owner.getUUID(), reviewed.sessionId(),
                reviewed.ownerPlayerRef(),
                "resident.minecraft.companion.v1", controllerClassHash()),
            actor, level, reviewed.incarnationId(), reviewed.sourceId(),
            expiryTick);
        presence.admit(reviewed.sessionId(), reviewed.reviewId());
        var custody = new CompanionInventoryCustody(presence);
        var scope = new CompanionResidentNativeSession.Scope(
            reviewed.sessionId(), reviewed.reviewId(), reviewed.worldId(),
            reviewed.worldName(), reviewed.dimensionId(),
            reviewed.incarnationId(), reviewed.ownerId(),
            reviewed.protectedMin(), reviewed.protectedMax(),
            reviewed.expiresAtMs(), expiryTick, Set.copyOf(nativeCapabilities), reviewed.chestPlan(), reviewed.guard(),
            reviewed.storageSearch(), reviewed.subscriberSetupGuard());
        try {
            var session = new CompanionResidentNativeSession(level, owner,
                presence, custody, scope, System::currentTimeMillis);
            host.installFromAuthenticatedBridge(server, session);
            return new Installed(session, admitted.bridgeCredential());
        } catch (RuntimeException rejected) {
            presence.stopNavigation();
            throw rejected;
        }
    }

    private static String controllerClassHash() {
        try (InputStream source = CompanionFollowController.class
            .getResourceAsStream("CompanionFollowController.class")) {
            if (source == null)
                throw new IllegalStateException("resident_controller_missing");
            return "sha256:" + HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256")
                    .digest(source.readAllBytes()));
        } catch (Exception unavailable) {
            throw new IllegalStateException("resident_controller_missing");
        }
    }
}
