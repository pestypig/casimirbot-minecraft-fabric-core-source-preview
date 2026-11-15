package com.casimirbot.helixcompanion.spike;

import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/** Short native effect lease refreshed only after an authenticated EXE poll
 * proves its current owner, source, releases, and grant. It starts held. */
final class CompanionNativeAdmissionLease {
    private static final long MAX_HEARTBEAT_AGE_MS = 2_000;
    private final long grantExpiresAtMs;
    private final LongSupplier nowMs;
    private final BooleanSupplier serverThread;
    private long lastNowMs = -1;
    private long validUntilMs = -1;
    private boolean everRefreshed;
    private boolean effectsAllowed;

    CompanionNativeAdmissionLease(long grantExpiresAtMs,
        LongSupplier nowMs, BooleanSupplier serverThread) {
        if (grantExpiresAtMs < 1)
            throw new IllegalArgumentException("companion_lease_expiry_invalid");
        this.grantExpiresAtMs = grantExpiresAtMs;
        this.nowMs = Objects.requireNonNull(nowMs);
        this.serverThread = Objects.requireNonNull(serverThread);
    }

    void refresh() {
        refresh(true);
    }

    void refresh(boolean allowEffects) {
        requireServerThread();
        long now = nowMs.getAsLong();
        if (now < 0 || now < lastNowMs || now >= grantExpiresAtMs ||
            (everRefreshed && effectsAllowed && !allowEffects)) {
            invalidate();
            throw new IllegalStateException("companion_lease_not_current");
        }
        lastNowMs = now;
        everRefreshed = true;
        effectsAllowed = allowEffects;
        validUntilMs = Math.min(grantExpiresAtMs,
            now > Long.MAX_VALUE - MAX_HEARTBEAT_AGE_MS
                ? Long.MAX_VALUE : now + MAX_HEARTBEAT_AGE_MS);
    }

    boolean current() {
        requireServerThread();
        long now = nowMs.getAsLong();
        if (now < 0 || now < lastNowMs || now >= validUntilMs ||
            now >= grantExpiresAtMs) {
            invalidate();
            return false;
        }
        lastNowMs = now;
        return true;
    }

    void invalidate() {
        requireServerThread();
        validUntilMs = -1;
        effectsAllowed = false;
    }

    boolean effectsAllowed() {
        requireServerThread();
        return effectsAllowed && current();
    }

    boolean everRefreshed() {
        requireServerThread();
        return everRefreshed;
    }

    boolean expired() {
        requireServerThread();
        long now = nowMs.getAsLong();
        return now < 0 || now < lastNowMs || now >= grantExpiresAtMs;
    }

    private void requireServerThread() {
        if (!serverThread.getAsBoolean())
            throw new IllegalStateException("companion_lease_wrong_thread");
    }
}
