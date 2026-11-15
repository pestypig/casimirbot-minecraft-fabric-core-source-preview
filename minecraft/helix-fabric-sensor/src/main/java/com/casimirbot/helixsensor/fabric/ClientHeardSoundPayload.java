package com.casimirbot.helixsensor.fabric;

import java.util.List;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

/** Optional C2S sound channel; older clients can still join without it. */
public record ClientHeardSoundPayload(
    List<ClientHeardSoundCue> cues
) implements CustomPacketPayload {
    static final int MAX_CUES = 4;
    static final Type<ClientHeardSoundPayload> TYPE = new Type<>(
        ResourceLocation.fromNamespaceAndPath(HelixFabricSensorMod.MOD_ID, "heard_sounds")
    );
    static final StreamCodec<RegistryFriendlyByteBuf, ClientHeardSoundPayload> CODEC =
        new StreamCodec<>() {
            @Override
            public ClientHeardSoundPayload decode(RegistryFriendlyByteBuf buffer) {
                int count = buffer.readVarInt();
                if (count < 0 || count > MAX_CUES)
                    throw new IllegalArgumentException("invalid_sound_cue_count");
                var cues = new java.util.ArrayList<ClientHeardSoundCue>(count);
                for (int index = 0; index < count; index++) {
                    cues.add(new ClientHeardSoundCue(
                        buffer.readUtf(ClientHeardSoundCue.MAX_EVENT_ID_LENGTH),
                        buffer.readUtf(ClientHeardSoundCue.MAX_SUBTITLE_KEY_LENGTH),
                        buffer.readVarLong()
                    ));
                }
                return new ClientHeardSoundPayload(cues);
            }

            @Override
            public void encode(RegistryFriendlyByteBuf buffer, ClientHeardSoundPayload payload) {
                buffer.writeVarInt(payload.cues().size());
                for (ClientHeardSoundCue cue : payload.cues()) {
                    buffer.writeUtf(cue.soundEventId(), ClientHeardSoundCue.MAX_EVENT_ID_LENGTH);
                    buffer.writeUtf(cue.subtitleKey(), ClientHeardSoundCue.MAX_SUBTITLE_KEY_LENGTH);
                    buffer.writeVarLong(cue.clientGameTick());
                }
            }
        };

    public ClientHeardSoundPayload {
        cues = cues == null ? List.of() : List.copyOf(cues);
        if (cues.size() > MAX_CUES) throw new IllegalArgumentException("too_many_sound_cues");
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
