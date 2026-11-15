package com.casimirbot.helixcompanion.spike;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.server.MinecraftServer;

/** Owns one claim pump per integrated server. A placement still requires a
 * fresh exact protected prestate in the EXE delivery and native world check. */
final class CompanionNativeInstallService {
    private final CompanionPreparedActorRegistry prepared;
    private final CompanionNativeSessionRegistry sessions;
    private MinecraftServer server;
    private CompanionNativeInstallClaimPump pump;

    CompanionNativeInstallService(CompanionPreparedActorRegistry prepared,
        CompanionNativeSessionRegistry sessions) {
        this.prepared = prepared;
        this.sessions = sessions;
    }

    void tick(MinecraftServer current) {
        if (!current.isSameThread())
            throw new IllegalStateException("companion_install_wrong_thread");
        if (server != current) {
            close();
            server = current;
            pump = new CompanionNativeInstallClaimPump(
                FabricLoader.getInstance().getConfigDir().resolve(
                    CompanionNativeInstallInbox.FILE_NAME),
                prepared::inspect, CompanionLocalBridgeClient::claim,
                (ticket, response) -> CompanionNativeClaimSessionInstaller
                    .install(current, prepared, sessions, ticket, response),
                current::execute, current::isSameThread);
        }
        pump.tick(System.currentTimeMillis());
    }

    void stop(MinecraftServer current) {
        if (server == current) close();
    }

    private void close() {
        if (pump != null) pump.close();
        pump = null;
        server = null;
    }

    String lastOutcome() { return pump == null ? "idle" : pump.lastOutcome(); }
}
