package com.casimirbot.helixcompanion.spike;

/** One outstanding local F10 sample. The server only echoes the request ID;
 * elapsed time is computed on the same client monotonic clock. */
final class CompanionOwnerStopTiming {
    private static final long MAX_ACK_NANOS = 30_000_000_000L;
    private long sequence;
    private long pendingSequence;
    private long pendingAtNanos;

    long begin(long nowNanos) {
        sequence++;
        if (sequence == 0) sequence++;
        pendingSequence = sequence;
        pendingAtNanos = nowNanos;
        return sequence;
    }

    Long acknowledge(long requestId, long nowNanos) {
        if (pendingSequence == 0 || requestId != pendingSequence)
            return null;
        pendingSequence = 0;
        long elapsed = nowNanos - pendingAtNanos;
        if (elapsed < 0 || elapsed > MAX_ACK_NANOS)
            return null;
        return elapsed / 1_000_000L;
    }
}
