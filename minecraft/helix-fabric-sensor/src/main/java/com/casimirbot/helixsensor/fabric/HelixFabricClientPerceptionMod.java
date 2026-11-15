package com.casimirbot.helixsensor.fabric;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;

/** Captures only bounded client UI/input facts; it performs no input or action. */
public final class HelixFabricClientPerceptionMod implements ClientModInitializer {
    static final ClientHeardSoundBuffer HEARD_SOUNDS = new ClientHeardSoundBuffer();
    private static long soundCallbacks;
    private static long soundCuesSent;
    private long lastSentTick = Long.MIN_VALUE;
    private String lastSemanticState = "";
    private String lastDimension = "";

    /** Narrow bridge for the mixin package, kept outside Fabric entrypoints. */
    public static void recordHeardSound(String eventId, String subtitleKey,
        long clientTick) {
        HEARD_SOUNDS.record(new ClientHeardSoundCue(eventId, subtitleKey, clientTick));
        soundCallbacks++;
    }

    static String soundDiagnostics() {
        return "Helix subtitle cues: callbacks " + soundCallbacks +
            "; sent " + soundCuesSent + "; channel " +
            (ClientPlayNetworking.canSend(ClientHeardSoundPayload.TYPE)
                ? "available" : "unavailable") + ".";
    }

    @Override
    public void onInitializeClient() {
        FabricClientPlayerReleaseCommands.register();
        ClientPlayNetworking.registerGlobalReceiver(
            ClientPlayerReleaseChallengePayload.TYPE,
            (payload, context) -> {
                var receivingPlayer = context.player();
                context.client().execute(() -> {
                    if (context.client().player == receivingPlayer)
                        FabricClientPlayerReleaseCommands.receiveChallenge(payload);
                });
            }
        );
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
            lastSentTick = Long.MIN_VALUE;
            lastSemanticState = "";
            lastDimension = "";
            HEARD_SOUNDS.clear();
            soundCallbacks = 0L;
            soundCuesSent = 0L;
            FabricClientPlayerReleaseCommands.clear();
        });
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (client.level == null || client.player == null) {
                return;
            }
            String dimension = client.level.dimension().location().toString();
            if (!lastDimension.isEmpty() && !lastDimension.equals(dimension))
                HEARD_SOUNDS.clear();
            lastDimension = dimension;
            boolean inputActivity =
                client.options.keyUp.isDown() ||
                client.options.keyDown.isDown() ||
                client.options.keyLeft.isDown() ||
                client.options.keyRight.isDown() ||
                client.options.keyJump.isDown() ||
                client.options.keyShift.isDown() ||
                client.options.keySprint.isDown() ||
                client.options.keyAttack.isDown() ||
                client.options.keyUse.isDown();
            long clientTick = client.level.getGameTime();
            String screenState = client.screen == null ? "closed" : "open";
            String screenKind = client.screen == null
                ? "none"
                : client.screen.getClass().getSimpleName();
            String semanticState = screenState + "\n" + screenKind + "\n" + inputActivity;
            if (
                !ClientPlayNetworking.canSend(ClientPerceptionPayload.TYPE) ||
                (semanticState.equals(lastSemanticState) && clientTick - lastSentTick < 5L)
            ) {
                return;
            }
            ClientPlayNetworking.send(
                new ClientPerceptionPayload(
                    clientTick,
                    screenState,
                    screenKind,
                    inputActivity
                )
            );
            lastSentTick = clientTick;
            lastSemanticState = semanticState;
        });
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (client.level == null || client.player == null ||
                !ClientPlayNetworking.canSend(ClientHeardSoundPayload.TYPE)) return;
            var cues = HEARD_SOUNDS.drain(ClientHeardSoundPayload.MAX_CUES,
                client.level.getGameTime());
            if (!cues.isEmpty()) {
                ClientPlayNetworking.send(new ClientHeardSoundPayload(cues));
                soundCuesSent += cues.size();
            }
        });
    }
}
