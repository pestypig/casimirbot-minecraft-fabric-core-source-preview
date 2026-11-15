package com.casimirbot.helixsensor.mixin;

import com.casimirbot.helixsensor.fabric.HelixFabricClientPerceptionMod;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.SubtitleOverlay;
import net.minecraft.client.resources.sounds.SoundInstance;
import net.minecraft.client.sounds.WeighedSoundEvents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Records typed sound cues delivered to this client's subtitle listener. */
@Mixin(SubtitleOverlay.class)
public abstract class ClientSoundPlaybackMixin {
    @Inject(method = "onPlaySound", at = @At("HEAD"))
    private void helix$heardSound(SoundInstance sound,
        WeighedSoundEvents definition, float range, CallbackInfo info) {
        if (sound == null || definition == null) return;
        Minecraft client = Minecraft.getInstance();
        if (client == null || client.level == null || client.player == null) return;
        Component subtitle = definition.getSubtitle();
        if (subtitle == null ||
            !(subtitle.getContents() instanceof TranslatableContents key)) return;
        try {
            HelixFabricClientPerceptionMod.recordHeardSound(
                sound.getLocation().toString(),
                key.getKey(),
                client.level.getGameTime()
            );
        } catch (IllegalArgumentException ignored) {
            // A modded registry key outside the bounded wire format is omitted.
        }
    }
}
