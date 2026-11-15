package com.casimirbot.helixsensor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

final class HelixHttpClientSchedulingTest {
    @Test
    void onDemandProbeTrafficRunsBeforePeriodicControlAndTelemetry() {
        assertEquals(
            HelixHttpClient.RequestLane.PRIORITY,
            HelixHttpClient.nextRequestLane(false, true, true, true)
        );
        assertEquals(
            HelixHttpClient.RequestLane.CONTROL_PLANE,
            HelixHttpClient.nextRequestLane(false, false, true, true)
        );
        assertEquals(
            HelixHttpClient.RequestLane.ORDINARY,
            HelixHttpClient.nextRequestLane(false, false, false, true)
        );
    }

    @Test
    void explicitPlayerSharingDoesNotWaitBehindContinuousProbePolling() {
        assertEquals(HelixHttpClient.RequestLane.PLAYER_RELEASE,
            HelixHttpClient.laneFor("/player-release", true, true));
        assertEquals(HelixHttpClient.RequestLane.PLAYER_RELEASE,
            HelixHttpClient.laneFor("/player-release/challenge", true, true));
        assertEquals(HelixHttpClient.RequestLane.PLAYER_RELEASE,
            HelixHttpClient.laneFor("/player-release/profile-proof", true, true));
        assertEquals(HelixHttpClient.RequestLane.PLAYER_RELEASE,
            HelixHttpClient.nextRequestLane(true, true, true, true));
        assertEquals(HelixHttpClient.RequestLane.CONTROL_PLANE,
            HelixHttpClient.laneFor("/heartbeat", true, true));
        assertEquals(HelixHttpClient.RequestLane.CONTROL_PLANE,
            HelixHttpClient.laneFor("/manifest", true, true));
        assertEquals(HelixHttpClient.RequestLane.PRIORITY,
            HelixHttpClient.laneFor("/probes/pending?limit=8", true, false));
    }

    @Test
    void periodicControlRetryYieldsToAQueuedProbe() {
        assertFalse(HelixHttpClient.retryMayContinue(true, true, true));
        assertTrue(HelixHttpClient.retryMayContinue(true, false, true));
        assertTrue(HelixHttpClient.retryMayContinue(true, true, false));
    }

}
