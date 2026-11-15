package com.casimirbot.helixsensor.fabric;

import com.casimirbot.helixsensor.HelixHttpClient;
import java.util.concurrent.TimeoutException;

/** A bounded, credential-free explanation for a failed player challenge. */
final class FabricPlayerReleaseChallengeFailure {
    private FabricPlayerReleaseChallengeFailure() {}

    static String describe(
        HelixHttpClient.IngressResponse response,
        Throwable error,
        boolean receiptValid,
        boolean clientChannelAvailable
    ) {
        if (error instanceof TimeoutException)
            return "challenge_request_timeout";
        if (error != null) return "challenge_transport_error";
        if (response == null) return "challenge_response_missing";
        if (!response.success()) {
            String code = response.errorCode();
            String safeCode = code != null &&
                code.matches("[a-z][a-z0-9_]{0,63}")
                    ? code : "unclassified";
            int status = response.statusCode();
            return "challenge_http_" +
                (status >= 100 && status <= 599 ? status : 0) +
                "_" + safeCode;
        }
        if (!receiptValid) return "challenge_receipt_invalid";
        if (!clientChannelAvailable) return "challenge_client_channel_unavailable";
        return "challenge_available";
    }
}
