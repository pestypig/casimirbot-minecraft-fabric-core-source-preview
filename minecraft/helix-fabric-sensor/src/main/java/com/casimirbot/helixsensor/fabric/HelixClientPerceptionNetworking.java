package com.casimirbot.helixsensor.fabric;

import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;

/** Registers the finite client-to-server UI observation channel. */
final class HelixClientPerceptionNetworking {
    private HelixClientPerceptionNetworking() {}

    static void register(HelixFabricSensorMod controller) {
        PayloadTypeRegistry.playC2S().register(
            ClientPerceptionPayload.TYPE,
            ClientPerceptionPayload.CODEC
        );
        PayloadTypeRegistry.playC2S().register(
            ClientHeardSoundPayload.TYPE,
            ClientHeardSoundPayload.CODEC
        );
        PayloadTypeRegistry.playC2S().register(
            ClientPlayerReleaseRequestPayload.TYPE,
            ClientPlayerReleaseRequestPayload.CODEC
        );
        PayloadTypeRegistry.playS2C().register(
            ClientPlayerReleaseChallengePayload.TYPE,
            ClientPlayerReleaseChallengePayload.CODEC
        );
        PayloadTypeRegistry.playC2S().register(
            ClientPlayerReleaseProofPayload.TYPE,
            ClientPlayerReleaseProofPayload.CODEC
        );
        ServerPlayNetworking.registerGlobalReceiver(
            ClientPerceptionPayload.TYPE,
            (payload, context) -> FabricClientPerceptionBridge.publish(
                context.player().getUUID(),
                new FabricClientPerceptionBridge.Snapshot(
                    payload.clientGameTick(),
                    context.player().level().getGameTime(),
                    payload.screenState(),
                    payload.screenKind(),
                    payload.inputActivity()
                )
            )
        );
        ServerPlayNetworking.registerGlobalReceiver(
            ClientHeardSoundPayload.TYPE,
            (payload, context) -> FabricClientHeardSoundBridge.publish(
                context.player().getUUID(), payload.cues(),
                context.player().level().getGameTime(), System.currentTimeMillis(),
                FabricProbeExecutor.dimension(context.player())
            )
        );
        ServerPlayNetworking.registerGlobalReceiver(
            ClientPlayerReleaseRequestPayload.TYPE,
            (payload, context) -> controller.playerReleaseFromClientPacket(
                context.player(), payload.audience(), payload.allow(),
                payload.durationHours()
            )
        );
        ServerPlayNetworking.registerGlobalReceiver(
            ClientPlayerReleaseProofPayload.TYPE,
            (payload, context) -> controller.playerReleaseProofFromClientPacket(
                context.player(), payload
            )
        );
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            controller.playerDisconnected(handler.getPlayer());
            FabricClientPerceptionBridge.clear(handler.getPlayer().getUUID());
            FabricClientHeardSoundBridge.clear(handler.getPlayer().getUUID());
        });
    }
}
