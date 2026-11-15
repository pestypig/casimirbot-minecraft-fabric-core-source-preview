package com.casimirbot.helixsensor.fabric;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/** Server-owned receipt time and authenticated packet player bind each cue. */
final class FabricClientHeardSoundBridge {
    record HeardSound(
        String soundEventId,
        String subtitleKey,
        long clientGameTick,
        long receivedServerTick,
        long receivedAtMs,
        String dimension
    ) {}

    // The default world snapshot cadence is 100 ticks. Keep a cue through
    // the next snapshot, with one second of scheduling slack, then expire it.
    private static final long MAX_AGE_TICKS = 120L;
    private static final long MAX_AGE_MS = 10_000L;
    private static final int MAX_RECENT = 8;
    private static final ConcurrentHashMap<UUID, List<HeardSound>> BY_PLAYER =
        new ConcurrentHashMap<>();
    private static final AtomicLong RECEIVED_CUES = new AtomicLong();

    private FabricClientHeardSoundBridge() {}

    static void publish(UUID playerId, List<ClientHeardSoundCue> cues,
        long serverTick, long receivedAtMs, String dimension) {
        if (playerId == null || cues == null || cues.isEmpty() ||
            dimension == null || dimension.isBlank()) return;
        RECEIVED_CUES.addAndGet(Math.min(cues.size(), ClientHeardSoundPayload.MAX_CUES));
        BY_PLAYER.compute(playerId, (ignored, previous) -> {
            List<HeardSound> next = new ArrayList<>();
            if (previous != null) {
                for (HeardSound cue : previous) {
                    if (current(cue, serverTick, receivedAtMs)) next.add(cue);
                }
            }
            for (ClientHeardSoundCue cue : cues.stream()
                .limit(ClientHeardSoundPayload.MAX_CUES).toList()) {
                next.add(new HeardSound(cue.soundEventId(), cue.subtitleKey(),
                    cue.clientGameTick(), serverTick, receivedAtMs, dimension));
            }
            return List.copyOf(next.subList(Math.max(0, next.size() - MAX_RECENT),
                next.size()));
        });
    }

    static List<HeardSound> fresh(UUID playerId, long serverTick, long nowMs,
        String dimension) {
        List<HeardSound> cues = playerId == null ? null : BY_PLAYER.get(playerId);
        return cues == null ? List.of() : cues.stream()
            .filter(cue -> current(cue, serverTick, nowMs) &&
                cue.dimension().equals(dimension)).toList();
    }

    private static boolean current(HeardSound cue, long serverTick, long nowMs) {
        long tickAge = serverTick - cue.receivedServerTick();
        long timeAge = nowMs - cue.receivedAtMs();
        return tickAge >= 0 && tickAge <= MAX_AGE_TICKS &&
            timeAge >= 0 && timeAge <= MAX_AGE_MS;
    }

    static void clear(UUID playerId) {
        if (playerId != null) BY_PLAYER.remove(playerId);
    }

    static long receivedCues() { return RECEIVED_CUES.get(); }

    static void clearAll() {
        BY_PLAYER.clear();
        RECEIVED_CUES.set(0L);
    }
}
