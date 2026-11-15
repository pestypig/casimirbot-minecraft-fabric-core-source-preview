package com.casimirbot.helixsensor.fabric;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/** Bounded client queue. Duplicate ambient sounds are coalesced by tick. */
final class ClientHeardSoundBuffer {
    private static final int MAX_PENDING = 8;
    private final ArrayDeque<ClientHeardSoundCue> pending = new ArrayDeque<>();
    private ClientHeardSoundCue lastRecorded;

    synchronized void record(ClientHeardSoundCue cue) {
        if (cue == null) return;
        if (lastRecorded != null &&
            lastRecorded.soundEventId().equals(cue.soundEventId()) &&
            lastRecorded.subtitleKey().equals(cue.subtitleKey()) &&
            cue.clientGameTick() >= lastRecorded.clientGameTick() &&
            cue.clientGameTick() - lastRecorded.clientGameTick() < 5L) return;
        if (pending.size() == MAX_PENDING) pending.removeFirst();
        pending.addLast(cue);
        lastRecorded = cue;
    }

    synchronized List<ClientHeardSoundCue> drain(int maximum, long currentClientTick) {
        pending.removeIf(cue -> currentClientTick < cue.clientGameTick() ||
            currentClientTick - cue.clientGameTick() > 40L);
        int count = Math.min(Math.max(0, maximum), pending.size());
        List<ClientHeardSoundCue> result = new ArrayList<>(count);
        for (int index = 0; index < count; index++) result.add(pending.removeFirst());
        return List.copyOf(result);
    }

    synchronized void clear() {
        pending.clear();
        lastRecorded = null;
    }
}
