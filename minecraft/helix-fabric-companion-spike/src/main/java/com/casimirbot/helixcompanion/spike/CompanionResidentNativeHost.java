package com.casimirbot.helixcompanion.spike;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

/** Server-tick owner of one resident actor. Installation is package-private:
 * only the exact resident claim installer may provide a reviewed session.
 * The session starts held, so installation by itself cannot move or place. */
final class CompanionResidentNativeHost {
    private MinecraftServer server;
    private CompanionResidentNativeSession session;

    boolean occupied() { return session != null; }

    boolean admitsCommandBuild(MinecraftServer server, String sessionId,
        String worldId, String commandText) {
        requireServerThread(server);
        return this.server == server && session != null &&
            session.admitsCommandBuild(sessionId, worldId, commandText);
    }

    void installFromAuthenticatedBridge(MinecraftServer server,
        CompanionResidentNativeSession session) {
        requireServerThread(server);
        if (this.session != null || session == null || session.stopped() ||
            !session.held())
            throw new IllegalStateException("resident_native_install_unavailable");
        this.server = server;
        this.session = session;
    }

    void tick(MinecraftServer server) {
        if (this.server != server || session == null) return;
        requireServerThread(server);
        try { session.tickMovement(); }
        catch (RuntimeException failure) {
            // A failed tick cannot leave native navigation running while the
            // EXE is absent or is reconciling an uncertain effect.
            session.hold("resident_native_tick_failed");
        }
    }

    boolean directStopForOwner(ServerPlayer player) {
        MinecraftServer current = player.getServer();
        requireServerThread(current);
        if (server != current || session == null) return false;
        try { session.stopForOwner(player); }
        catch (IllegalStateException wrongOwner) { return false; }
        session = null;
        server = null;
        return true;
    }

    void clear(MinecraftServer server) {
        if (this.server != server || session == null) return;
        requireServerThread(server);
        session.hold("server_stopping");
        session = null;
        this.server = null;
    }

    private static void requireServerThread(MinecraftServer server) {
        if (server == null || !server.isSameThread())
            throw new IllegalStateException("resident_native_wrong_thread");
    }
}
