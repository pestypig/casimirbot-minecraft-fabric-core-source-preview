package com.casimirbot.helixsensor.fabric;

import java.time.Instant;
import java.util.UUID;

/** Main-client-thread, one-shot consent state; never signs on packet receipt. */
final class FabricClientPlayerReleaseConsentState {
    private String requestedAudience;
    private long requestUntilMs;
    private ClientPlayerReleaseChallengePayload challenge;
    private long revision;

    void requested(String audience, Instant now) {
        if (!("gpt_live".equals(audience) ||
              "paired_codex".equals(audience) ||
              "responses".equals(audience)) || now == null)
            throw new IllegalArgumentException("Invalid player release audience.");
        requestedAudience = audience;
        requestUntilMs = now.toEpochMilli() + 5 * 60_000L;
        challenge = null;
        revision++;
    }

    boolean received(ClientPlayerReleaseChallengePayload candidate,
        UUID playerId, Instant now) {
        if (candidate == null || playerId == null || now == null ||
            requestedAudience == null ||
            now.toEpochMilli() >= requestUntilMs ||
            challenge != null) return false;
        var fields = candidate.fields();
        long nowMs = now.toEpochMilli();
        if (!requestedAudience.equals(fields.audience()) ||
            !playerId.toString().equals(fields.minecraftUuid()) ||
            !fields.playerProfileId().equals("minecraft:" + playerId) ||
            candidate.challengeExpiresAtMs() <= nowMs ||
            candidate.challengeExpiresAtMs() - nowMs > 150_000L ||
            fields.expiresAtMs() <= nowMs ||
            fields.expiresAtMs() - nowMs > 24 * 60 * 60_000L)
            return false;
        challenge = candidate;
        return true;
    }

    ClientPlayerReleaseChallengePayload takeForConfirmation(
        UUID playerId, Instant now
    ) {
        ClientPlayerReleaseChallengePayload candidate = challenge;
        if (candidate == null || playerId == null || now == null ||
            requestedAudience == null ||
            now.toEpochMilli() >= requestUntilMs ||
            now.toEpochMilli() >= candidate.challengeExpiresAtMs() ||
            !playerId.toString().equals(candidate.fields().minecraftUuid()) ||
            !requestedAudience.equals(candidate.fields().audience())) {
            clear();
            return null;
        }
        clear();
        return candidate;
    }

    void clear() {
        requestedAudience = null;
        requestUntilMs = 0L;
        challenge = null;
        revision++;
    }

    long revision() {
        return revision;
    }

    boolean isRevision(long expected) {
        return revision == expected;
    }
}
