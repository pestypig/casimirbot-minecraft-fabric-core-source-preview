package com.casimirbot.helixsensor.fabric;

import com.casimirbot.helixsensor.HelixSensorConfig;
import com.casimirbot.helixsensor.pairing.ConnectorPairingClient;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;

public final class HelixFabricSensorMod implements ModInitializer {
    public static final String MOD_ID = "helix_fabric_sensor";
    private static final Logger LOGGER = Logger.getLogger(MOD_ID);

    private final FabricServerOperationSession operationSession =
        new FabricServerOperationSession();
    private final boolean worldBoundPairingAvailable =
        FabricConnectorCoreCompatibility.supportsWorldBoundPairing();
    private volatile FabricConnectorRuntime runtime;
    private volatile FabricConnectorRuntime localRuntime;
    private volatile MinecraftServer server;

    @Override
    public void onInitialize() {
        if (!worldBoundPairingAvailable) {
            LOGGER.warning(
                "Helix sensor pairing is unavailable: another installed mod " +
                "provides an older connector core. The one-time pairing " +
                "inbox will remain untouched until mod versions are aligned."
            );
        }
        HelixClientPerceptionNetworking.register(this);
        FabricConnectorCommands.register(this);
        FabricPlayerReleaseCommands.register(this);
        FabricGameplayCommands.register();
        ServerLifecycleEvents.SERVER_STARTED.register(startedServer -> {
            operationSession.start(startedServer);
            this.server = startedServer;
            restartRuntime(startedServer);
        });
        ServerTickEvents.END_SERVER_TICK.register(tickingServer -> {
            FabricConnectorRuntime current = runtime;
            if (current != null) current.tick(tickingServer);
            FabricConnectorRuntime local = localRuntime;
            if (local != null) local.tick(tickingServer);
            FabricGameplayCommands.tick(tickingServer);
            pollLocalPairingInbox(tickingServer);
        });
        ServerLifecycleEvents.SERVER_STOPPING.register(stoppingServer -> {
            if (!operationSession.stop(stoppingServer)) return;
            // A network redemption or filesystem poll can finish after this
            // integrated world closes. Its completion must not hold or alter
            // the next world's pairing session.
            server = null;
            FabricClientPerceptionBridge.clearAll();
            FabricGameplayCommands.clear(stoppingServer);
            FabricConnectorRuntime current = runtime;
            if (current != null) current.close();
            runtime = null;
            FabricConnectorRuntime local = localRuntime;
            if (local != null) local.close();
            localRuntime = null;
        });
        LOGGER.info(
            "Helix Fabric Sensor registered for integrated and dedicated server lifecycle events."
        );
    }

    synchronized void restartRuntime(MinecraftServer activeServer) {
        FabricConnectorRuntime previous = runtime;
        if (previous != null) previous.close();
        FabricConnectorRuntime previousLocal = localRuntime;
        if (previousLocal != null) previousLocal.close();
        HelixSensorConfig config = FabricSensorConfigLoader.loadOrCreate(LOGGER);
        FabricCommandConfig commandConfig =
            FabricSensorConfigLoader.loadCommandConfig(LOGGER);
        if (!commandConfig.sourceId().equals(config.sourceId()) ||
            !commandConfig.roomId().equals(config.roomId()) ||
            !commandConfig.worldId().equals(config.worldId()))
            commandConfig = FabricCommandConfig.disabled();
        FabricConnectorRuntime replacement = new FabricConnectorRuntime(
            config,
            commandConfig,
            LOGGER
        );
        runtime = replacement;
        replacement.start(activeServer);
        HelixSensorConfig localConfig =
            FabricSensorConfigLoader.loadLocalSource(LOGGER);
        FabricCommandConfig localCommand =
            FabricSensorConfigLoader.loadLocalCommandConfig(LOGGER);
        if (!localCommand.sourceId().equals(localConfig.sourceId()) ||
            !localCommand.roomId().equals(localConfig.roomId()) ||
            !localCommand.worldId().equals(localConfig.worldId()))
            localCommand = FabricCommandConfig.disabled();
        FabricConnectorRuntime localReplacement = new FabricConnectorRuntime(
            localConfig, localCommand, LOGGER
        );
        localRuntime = localReplacement;
        localReplacement.start(activeServer);
    }

    void playerReleaseAsync(
        CommandSourceStack source,
        String audience,
        boolean allow,
        int durationHours
    ) {
        playerReleaseAsync(source, audience, allow, durationHours,
            "player_command");
    }

    void playerReleaseFromClientPacket(
        ServerPlayer player,
        String audience,
        boolean allow,
        int durationHours
    ) {
        playerReleaseAsync(player.createCommandSourceStack(), audience,
            allow, durationHours, "client_packet");
    }

    void playerDisconnected(ServerPlayer player) {
        MinecraftServer activeServer = server;
        FabricConnectorRuntime current = runtime;
        if (player == null || activeServer == null || current == null ||
            !operationSession.current(activeServer) ||
            !current.active() || !current.admitted()) return;
        try {
            current.submitPlayerRelease(player, "all", false, 0,
                "server_disconnect").whenComplete((response, error) -> {
                    if (error != null || response == null ||
                        !response.success()) LOGGER.warning(
                            "Player departure release revocation was " +
                            "not confirmed."
                        );
                });
        } catch (RuntimeException error) {
            LOGGER.warning("Player departure release revocation could " +
                "not be queued.");
        }
    }

    private void playerReleaseAsync(
        CommandSourceStack source,
        String audience,
        boolean allow,
        int durationHours,
        String origin
    ) {
        MinecraftServer activeServer = server;
        FabricConnectorRuntime current = runtime;
        if (activeServer == null || current == null ||
            !operationSession.current(activeServer) ||
            !current.active() || !current.admitted()) {
            FabricConnectorCommands.failure(source,
                "The reviewed Fabric source is not ready for player sharing.");
            return;
        }
        final ServerPlayer player;
        try {
            player = source.getPlayerOrException();
        } catch (CommandSyntaxException error) {
            FabricConnectorCommands.failure(source,
                "This sharing request needs a player command source.");
            return;
        }
        current.submitPlayerRelease(player, audience, allow, durationHours,
            origin)
            .whenComplete((response, error) -> {
                if (!operationSession.current(activeServer)) return;
                activeServer.execute(() -> {
                    if (!operationSession.current(activeServer)) return;
                    if (error != null || response == null ||
                        !response.success()) {
                        FabricConnectorCommands.failure(source,
                            "Player sharing was not confirmed for " + audience +
                            ". Check the reviewed source and try again.");
                        return;
                    }
                    FabricConnectorCommands.success(source,
                        allow
                            ? "A sharing request for " + audience +
                              " was recorded. Player details remain private " +
                              "until separate confirmation."
                            : "The player observation sharing request is off for " +
                              audience + ".");
                    if (allow && "client_packet".equals(origin) &&
                        runtime == current &&
                        activeServer.getPlayerList().getPlayer(
                            player.getUUID()) == player) {
                        requestPlayerChallenge(activeServer, current,
                            player, audience, response);
                    }
                });
            });
    }

    private void requestPlayerChallenge(
        MinecraftServer activeServer,
        FabricConnectorRuntime current,
        ServerPlayer player,
        String audience,
        com.casimirbot.helixsensor.HelixHttpClient.IngressResponse request
    ) {
        String pendingId = FabricPlayerReleaseChallengeWire
            .pendingReleaseId(request);
        if (pendingId == null) {
            FabricConnectorCommands.failure(player.createCommandSourceStack(),
                "The request is pending but its challenge ID was unavailable.");
            return;
        }
        final CompletableFuture<com.casimirbot.helixsensor.HelixHttpClient.IngressResponse>
            pending;
        try {
            pending = current.requestPlayerReleaseChallenge(player, pendingId,
                audience);
        } catch (RuntimeException error) {
            FabricConnectorCommands.failure(player.createCommandSourceStack(),
                "The source could not request a player challenge.");
            return;
        }
        // A queued or stalled network request must end visibly while the
        // player's finite review is still meaningful.
        pending.orTimeout(100, TimeUnit.SECONDS)
            .whenComplete((response, error) -> activeServer.execute(() -> {
                if (!operationSession.current(activeServer) ||
                    runtime != current ||
                    activeServer.getPlayerList().getPlayer(
                        player.getUUID()) != player) return;
                ClientPlayerReleaseChallengePayload challenge = error == null
                    ? current.parsePlayerReleaseChallenge(response, player,
                        pendingId, audience) : null;
                boolean channelAvailable = ServerPlayNetworking.canSend(player,
                    ClientPlayerReleaseChallengePayload.TYPE);
                if (challenge == null || !channelAvailable) {
                    String fixedCode = FabricPlayerReleaseChallengeFailure
                        .describe(response, error, challenge != null,
                            channelAvailable);
                    FabricConnectorCommands.failure(
                        player.createCommandSourceStack(),
                        "The player challenge is unavailable (" + fixedCode +
                        "). Details remain private."
                    );
                    return;
                }
                ServerPlayNetworking.send(player, challenge);
            }));
    }

    void playerReleaseProofFromClientPacket(
        ServerPlayer player, ClientPlayerReleaseProofPayload proof
    ) {
        MinecraftServer activeServer = server;
        FabricConnectorRuntime current = runtime;
        if (activeServer == null || current == null ||
            !operationSession.current(activeServer) ||
            !current.active() || !current.admitted() ||
            activeServer.getPlayerList().getPlayer(player.getUUID()) != player) {
            FabricConnectorCommands.failure(player.createCommandSourceStack(),
                "The reviewed Fabric source is not ready for player confirmation.");
            return;
        }
        final CompletableFuture<com.casimirbot.helixsensor.HelixHttpClient.IngressResponse>
            pending;
        try {
            pending = current.submitPlayerReleaseProfileProof(player, proof);
        } catch (RuntimeException error) {
            FabricConnectorCommands.failure(player.createCommandSourceStack(),
                "This player proof does not match the current player and source.");
            return;
        }
        pending.whenComplete((response, error) -> activeServer.execute(() -> {
            if (!operationSession.current(activeServer) ||
                runtime != current ||
                activeServer.getPlayerList().getPlayer(player.getUUID()) != player)
                return;
            if (error != null || response == null || !response.success()) {
                FabricConnectorCommands.failure(player.createCommandSourceStack(),
                    "Player confirmation was not admitted. Details remain private.");
                return;
            }
            FabricConnectorCommands.success(player.createCommandSourceStack(),
                "Your finite " + proof.fields().audience() +
                " observation release is active for this exact room and world.");
        }));
    }

    private void pollLocalPairingInbox(MinecraftServer activeServer) {
        if (!worldBoundPairingAvailable) return;
        if (!operationSession.beginInboxPoll(activeServer)) return;
        // Windows filesystem metadata calls can occasionally stall for many
        // seconds under host pressure. Never make that I/O part of the server
        // tick; keep at most one poll outstanding and re-enter Minecraft only
        // to apply the bounded result.
        CompletableFuture
            .supplyAsync(() -> {
                try {
                    return FabricServerPairingInbox.consumeDefault(
                        System.currentTimeMillis()
                    );
                } catch (java.io.IOException error) {
                    throw new CompletionException(error);
                }
            })
            .whenComplete((result, error) -> {
                if (!operationSession.current(activeServer)) return;
                activeServer.execute(() -> {
                    if (!operationSession.endInboxPoll(activeServer)) return;
                    if (error != null) {
                        LOGGER.warning(
                            "The local Helix server pairing inbox could not be consumed."
                        );
                        return;
                    }
                    applyLocalPairingInboxResult(activeServer, result);
                });
            });
    }

    private void applyLocalPairingInboxResult(
        MinecraftServer activeServer,
        FabricServerPairingInbox.PollResult result
    ) {
        if (result.code() != null) {
            pairAsync(
                activeServer.createCommandSourceStack(),
                result.code(),
                result.pairingEndpoint() != null
                    ? result.pairingEndpoint()
                    : FabricSensorConfigLoader.loadPairingEndpoint(LOGGER)
            );
        } else if (!result.failureCode().isBlank()) {
            LOGGER.warning(
                "The local Helix server pairing inbox was rejected: " +
                result.failureCode()
            );
        }
    }

    void pairAsync(CommandSourceStack source, String code) {
        pairAsync(
            source,
            code,
            FabricSensorConfigLoader.loadPairingEndpoint(LOGGER)
        );
    }

    private void pairAsync(
        CommandSourceStack source,
        String code,
        String pairingEndpoint
    ) {
        if (!worldBoundPairingAvailable) {
            FabricConnectorCommands.failure(source,
                "Helix sensor pairing needs matching connector-core mod versions.");
            return;
        }
        MinecraftServer activeServer = server;
        if (activeServer == null) {
            FabricConnectorCommands.failure(source, "The server is not ready.");
            return;
        }
        final String observedWorldFolder =
            FabricIntegratedWorldIdentity.observedFolder(activeServer);
        if (!operationSession.beginConnector(activeServer)) {
            FabricConnectorCommands.failure(
                source,
                "Another Helix connector operation is already running."
            );
            return;
        }
        String nonce;
        try {
            nonce = FabricSensorConfigLoader.loadOrCreatePairingNonce(
                code,
                LOGGER
            );
        } catch (RuntimeException error) {
            operationSession.endConnector(activeServer);
            FabricConnectorCommands.failure(
                source,
                "The local connector configuration could not be prepared."
            );
            return;
        }
        CompletableFuture
            .supplyAsync(() -> {
                try (ConnectorPairingClient client =
                    new ConnectorPairingClient()) {
                    return client.redeem(
                        pairingEndpoint,
                        code,
                        nonce,
                        "minecraft.fabric_mod.v1",
                        FabricConnectorRuntime.ADAPTER_VERSION,
                        observedWorldFolder
                    );
                } catch (ConnectorPairingClient.PairingException error) {
                    throw new PairingOperationException(
                        error.code(),
                        error.getMessage()
                    );
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    throw new PairingOperationException(
                        "connector_pairing_interrupted",
                        "Connector pairing was interrupted."
                    );
                }
            })
            .whenComplete((paired, error) -> {
                if (!operationSession.current(activeServer)) return;
                activeServer.execute(() -> {
                    if (!operationSession.endConnector(activeServer)) return;
                    Throwable cause = unwrap(error);
                    if (cause != null) {
                        if (cause instanceof PairingOperationException failure) {
                            LOGGER.warning(
                                "Helix connector pairing failed: " + failure.code
                            );
                        } else {
                            LOGGER.warning(
                                "Helix connector pairing failed before a typed response was available: " +
                                cause.getClass().getName() + "."
                            );
                        }
                        String message = cause instanceof PairingOperationException failure
                            ? failure.safeMessage()
                            : "Connector pairing failed before Helix confirmed it (" +
                                cause.getClass().getName() + ").";
                        FabricConnectorCommands.failure(source, message);
                        return;
                    }
                    try {
                        FabricSensorConfigLoader.savePairedSource(
                            paired,
                            LOGGER
                        );
                        restartRuntime(activeServer);
                        FabricConnectorCommands.success(
                            source,
                            paired.commandOnly()
                                ? paired.replayed()
                                    ? "Helix command pairing recovered and command access restarted."
                                    : "Helix command access paired and the connector restarted."
                                : paired.replayed()
                                    ? "Helix pairing recovered from the prior retry and the connector restarted."
                                    : "Helix pairing succeeded and the connector started."
                        );
                    } catch (RuntimeException saveError) {
                        FabricConnectorCommands.failure(
                            source,
                            "Helix paired the source, but the local configuration could not be saved. Run the same pairing command again before its retry window closes."
                        );
                    }
                });
            });
    }

    void unpairAsync(CommandSourceStack source) {
        MinecraftServer activeServer = server;
        if (activeServer == null) {
            FabricConnectorCommands.failure(source, "The server is not ready.");
            return;
        }
        HelixSensorConfig config = FabricSensorConfigLoader.loadOrCreate(LOGGER);
        if (!config.sensorUploadsAllowed()) {
            FabricSensorConfigLoader.clearPairedSource(LOGGER);
            restartRuntime(activeServer);
            FabricConnectorCommands.success(
                source,
                "The local connector was already inactive and is now cleared."
            );
            return;
        }
        if (!operationSession.beginConnector(activeServer)) {
            FabricConnectorCommands.failure(
                source,
                "Another Helix connector operation is already running."
            );
            return;
        }
        String pairingEndpoint = FabricSensorConfigLoader.loadPairingEndpoint(
            LOGGER
        );
        ConnectorPairingClient.PairedSourceConfig paired =
            new ConnectorPairingClient.PairedSourceConfig(
                config.endpoint(),
                pairingEndpoint,
                config.bearerToken(),
                config.sourceId(),
                config.roomId(),
                config.worldId(),
                config.domainAdapter(),
                java.util.Map.of(),
                java.util.Map.of(),
                java.util.Map.of(),
                false,
                false,
                false
            );
        CompletableFuture
            .runAsync(() -> {
                try (ConnectorPairingClient client =
                    new ConnectorPairingClient()) {
                    client.unpair(paired);
                } catch (ConnectorPairingClient.PairingException error) {
                    throw new PairingOperationException(
                        error.code(),
                        error.getMessage()
                    );
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    throw new PairingOperationException(
                        "connector_unpair_interrupted",
                        "Connector unpairing was interrupted."
                    );
                }
            })
            .whenComplete((ignored, error) -> {
                if (!operationSession.current(activeServer)) return;
                activeServer.execute(() -> {
                    if (!operationSession.endConnector(activeServer)) return;
                    Throwable cause = unwrap(error);
                    if (cause != null) {
                        FabricConnectorCommands.failure(
                            source,
                            cause instanceof PairingOperationException failure
                                ? failure.safeMessage()
                                : "Connector unpairing failed before Helix confirmed revocation."
                        );
                        return;
                    }
                    FabricSensorConfigLoader.clearPairedSource(LOGGER);
                    restartRuntime(activeServer);
                    FabricConnectorCommands.success(
                        source,
                        "The Helix source binding was revoked and the local connector was cleared."
                    );
                });
            });
    }

    void reconnect(CommandSourceStack source) {
        MinecraftServer activeServer = server;
        if (activeServer == null) {
            FabricConnectorCommands.failure(source, "The server is not ready.");
            return;
        }
        restartRuntime(activeServer);
        FabricConnectorCommands.success(
            source,
            "The Helix connector reloaded its local configuration and restarted."
        );
    }

    void sendStatus(CommandSourceStack source) {
        HelixSensorConfig config = FabricSensorConfigLoader.loadOrCreate(LOGGER);
        FabricConnectorRuntime current = runtime;
        String state = current != null && current.active()
            ? current.admitted() ? "active and admitted" : "connecting"
            : config.enabled() ? "configured but inactive" : "not paired";
        FabricConnectorCommands.success(
            source,
            "Helix connector: " + state +
            "; adapter " + config.domainAdapter() +
            "; world " + config.worldId() +
            "; startup " + (current == null ? "no_runtime" : current.diagnosticCode()) +
            "; last batch bytes " + (current == null ? 0L
                : current.runtimeStatus().lastPayloadBytes) +
            "; client sound cues received " +
                FabricClientHeardSoundBridge.receivedCues() +
            ". Credentials are hidden."
        );
    }

    void sendCapabilities(CommandSourceStack source) {
        FabricConnectorCommands.success(
            source,
            "Helix Fabric capabilities: player status, inventory, nearby entities, local map, hazards, reachability, line of sight, crops, heartbeats, and bounded live Minecraft commands when separately authorized. Pairing management is operator-only and never exposed to the runtime agent."
        );
    }

    private static Throwable unwrap(Throwable error) {
        if (error == null) return null;
        Throwable current = error;
        while (
            current.getCause() != null &&
            (current instanceof java.util.concurrent.CompletionException ||
                current instanceof java.util.concurrent.ExecutionException)
        ) {
            current = current.getCause();
        }
        return current;
    }

    private static final class PairingOperationException
        extends RuntimeException {
        private final String code;
        private final String safeMessage;

        PairingOperationException(String code, String safeMessage) {
            super(code);
            this.code = code;
            this.safeMessage = safeMessage;
        }

        String safeMessage() {
            return safeMessage == null || safeMessage.isBlank()
                ? "Helix connector operation failed (" + code + ")."
                : safeMessage;
        }
    }
}
