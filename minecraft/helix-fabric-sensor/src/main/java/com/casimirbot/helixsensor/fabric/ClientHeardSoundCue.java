package com.casimirbot.helixsensor.fabric;

/** Registry-typed cue received by one client; never a scraped subtitle string. */
record ClientHeardSoundCue(
    String soundEventId,
    String subtitleKey,
    long clientGameTick
) {
    static final int MAX_EVENT_ID_LENGTH = 96;
    static final int MAX_SUBTITLE_KEY_LENGTH = 128;

    ClientHeardSoundCue {
        if (!registryKey(soundEventId, MAX_EVENT_ID_LENGTH) ||
            !registryKey(subtitleKey, MAX_SUBTITLE_KEY_LENGTH)) {
            throw new IllegalArgumentException("invalid_sound_cue_key");
        }
        clientGameTick = Math.max(0L, clientGameTick);
    }

    private static boolean registryKey(String value, int maxLength) {
        return value != null && value.length() > 0 &&
            value.length() <= maxLength &&
            value.matches("[A-Za-z0-9_.:-]+");
    }
}
