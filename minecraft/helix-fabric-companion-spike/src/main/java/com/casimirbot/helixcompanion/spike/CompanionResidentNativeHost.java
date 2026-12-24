package com.casimirbot.helixcompanion.spike;

import java.util.UUID;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Mob;

/** Server-tick owner of one resident actor. Installation is package-private:
 * only the exact resident claim installer may provide a reviewed session.
 * The session starts held, so installation by itself cannot move or place. */
final class CompanionResidentNativeHost {
    private MinecraftServer server;
    private CompanionResidentNativeSession session;
    private boolean bridgeAttached;

    boolean occupied() { return bridgeAttached; }

    boolean hasUnstoppedSession(MinecraftServer current) {
        requireServerThread(current);
        return server == current && session != null && !session.stopped();
    }

    String previewChestApproachForOwner(ServerPlayer owner) {
        MinecraftServer current = owner.getServer();
        requireServerThread(current);
        if (server != current || !bridgeAttached)
            throw new IllegalStateException("resident_approach_unavailable");
        return session.previewChestApproachForOwner(owner);
    }

    boolean admitsCommandBuild(MinecraftServer server, String sessionId,
        String worldId, String commandText) {
        requireServerThread(server);
        return this.server == server && bridgeAttached &&
            session.admitsCommandBuild(sessionId, worldId, commandText);
    }

    SpikeCompanionEntity crimsonDefenseTarget(MinecraftServer server, Mob hunter, boolean tracking) {
        return this.server == server && bridgeAttached && server.isSameThread()
            ? session.crimsonDefenseTarget(hunter, tracking) : null;
    }

    void installFromAuthenticatedBridge(MinecraftServer server,
        CompanionResidentNativeSession session) {
        requireServerThread(server);
        if (bridgeAttached || session == null || session.stopped() ||
            !session.held())
            throw new IllegalStateException("resident_native_install_unavailable");
        // A fresh host may have missed the old bridge's final inactive report.
        // Even a damaged Stop file vetoes that session. It can never grant one.
        var storageStop = storageStopFile(server, session.scope());
        if (storageStop != null && !Files.notExists(storageStop, LinkOption.NOFOLLOW_LINKS))
            throw new IllegalStateException("resident_storage_stopped");
        this.server = server;
        this.session = session;
        bridgeAttached = true;
    }

    void detachClosedBridge(MinecraftServer server, CompanionResidentNativeSession detached) {
        requireServerThread(server);
        if (this.server != server || session != detached || !detached.held()) return;
        // Effects are already held. Leave the old session available to direct
        // owner Stop until an authenticated attachment takes its place.
        bridgeAttached = false;
    }

    void tick(MinecraftServer server) {
        if (this.server != server || !bridgeAttached) return;
        requireServerThread(server);
        try {
            session.tickDefense();
            session.tickMining();
            session.tickMovement();
        }
        catch (RuntimeException failure) {
            // A failed tick cannot leave native navigation running while the
            // EXE is absent or is reconciling an uncertain effect.
            session.hold("resident_native_tick_failed");
        }
    }

    boolean directStopForOwner(ServerPlayer player) {
        return stopActorForOwner(player) != null;
    }

    private static Path storageStopFile(MinecraftServer server, CompanionResidentNativeSession.Scope scope) {
        if (scope.storageSearch() == null || scope.guardPost() != null ||
            !scope.reviewId().matches("subscriber_review:[a-f0-9]{64}")) return null;
        return server.getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT)
            .resolve("spike-storage-owner-stop-" + UUID.fromString(scope.sessionId()) + ".json");
    }

    UUID stopActorForOwner(ServerPlayer player) {
        MinecraftServer current = player.getServer();
        requireServerThread(current);
        if (server != current || session == null) return null;
        try { session.stopForOwner(player); }
        catch (IllegalStateException wrongOwner) { return null; }
        UUID stoppedActor = session.actorUuid();
        var scope = session.scope();
        session = null;
        server = null;
        bridgeAttached = false;
        // Keep ordinary storage vetoes separate from the guard handoff file.
        // The stop has already taken effect, including after bridge detach.
        try {
            var root = current.getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT);
            var target = scope.hasSubscriberGuardPost() ? root.resolve("spike-contract-owner-stop.json")
                : storageStopFile(current, scope);
            if (target != null) {
                var id = UUID.fromString(scope.sessionId());
                var receipt = new com.google.gson.JsonObject();
                receipt.addProperty("world", scope.worldId());
                receipt.addProperty("session", id.toString());
                receipt.addProperty("state", "owner_stopped");
                var draft = Files.createTempFile(root, ".spike-stop-", ".tmp");
                try {
                    Files.writeString(draft, receipt.toString());
                    Files.move(draft, target,
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                } finally { Files.deleteIfExists(draft); }
            }
        } catch (java.io.IOException | IllegalArgumentException | SecurityException ignored) {
            // A missing receipt cannot confirm Stop or authorize follow-up work.
        }
        return stoppedActor;
    }

    void clear(MinecraftServer server) {
        if (this.server != server || session == null) return;
        requireServerThread(server);
        session.hold("server_stopping");
        session = null;
        this.server = null;
        bridgeAttached = false;
    }

    private static void requireServerThread(MinecraftServer server) {
        if (server == null || !server.isSameThread())
            throw new IllegalStateException("resident_native_wrong_thread");
    }
}
