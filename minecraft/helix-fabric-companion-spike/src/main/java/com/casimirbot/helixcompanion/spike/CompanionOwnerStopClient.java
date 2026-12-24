package com.casimirbot.helixcompanion.spike;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.client.rendering.v1.EntityRendererRegistry;
import net.minecraft.client.KeyMapping;
import net.minecraft.network.chat.Component;
import org.lwjgl.glfw.GLFW;

/** Direct owner stop: one local key press, no Codex or Responses round trip. */
public final class CompanionOwnerStopClient implements ClientModInitializer {
    @Override
    public void onInitializeClient() {
        SpikeChestObservationClient.register();
        SpikeChatReviewScreen.register();
        // Prepared actors are visible before any native effect grant. Register
        // their renderer at client startup so the first inert spawn cannot
        // crash EntityRenderDispatcher with a null renderer.
        EntityRendererRegistry.register(HelixCompanionSpikeMod.SPIKE_COMPANION,
            SpikeCompanionRenderer::new);
        CompanionOwnerStopTiming timing = new CompanionOwnerStopTiming();
        ClientPlayNetworking.registerGlobalReceiver(
            CompanionOwnerStopAckPayload.TYPE, (payload, context) ->
                context.client().execute(() -> {
                    Long elapsedMs = timing.acknowledge(
                        payload.requestId(), System.nanoTime());
                    if (payload.stopped() && elapsedMs != null &&
                        context.client().player != null)
                        context.client().player.displayClientMessage(
                            Component.literal("Helix F10 stop acknowledged within " +
                                elapsedMs + " ms (client round trip)."), false);
                }));
        KeyMapping stop = KeyBindingHelper.registerKeyBinding(new KeyMapping(
            "key.helix_fabric_companion_spike.owner_stop",
            InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_F10,
            "key.categories.misc"));
        KeyMapping offerKit = KeyBindingHelper.registerKeyBinding(new KeyMapping(
            "key.helix_fabric_companion_spike.offer_kit",
            InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_F9,
            "key.categories.misc"));
        CompanionWorldOpenClient worldOpen = new CompanionWorldOpenClient();
        SpikeSoloControls.register(stop);
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            worldOpen.tick(client);
            SpikeChatReviewScreen.showIfReady(client,stop);
            while (offerKit.consumeClick()) {
                if (client.player != null &&
                    ClientPlayNetworking.canSend(CompanionOwnerKitOfferPayload.TYPE))
                    ClientPlayNetworking.send(new CompanionOwnerKitOfferPayload(
                        System.nanoTime()));
            }
            while (stop.consumeClick()) {
                SpikeSoloControls.release();
                if (client.player != null &&
                    ClientPlayNetworking.canSend(CompanionOwnerStopPayload.TYPE)) {
                    long requestId = timing.begin(System.nanoTime());
                    ClientPlayNetworking.send(
                        new CompanionOwnerStopPayload(requestId));
                }
            }
        });
    }
}
