package com.casimirbot.helixcompanion.spike;

import com.google.gson.Gson;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/** Transport only. An owner-reviewed native grant issuer must supply the
 * separate bridge credential and exact session identity before this client
 * may be constructed. This class never installs a session or executes an
 * effect, and the read-only sensor credential is not accepted here. */
final class CompanionLocalBridgeClient implements AutoCloseable {
    private static final int MAX_RESPONSE_BYTES = 16 * 1024;
    private static final Gson JSON = new Gson();

    record Response(int statusCode, String body) {
        boolean success() { return statusCode >= 200 && statusCode < 300; }
    }

    private final URI endpoint;
    private final String bearer;
    private final HttpClient client;

    CompanionLocalBridgeClient(URI endpoint, String bearer) {
        this.endpoint = requireLoopbackEndpoint(endpoint);
        if (bearer == null || !bearer.matches(
            "^helix_companion_bridge_[A-Za-z0-9_-]{43,232}$"))
            throw new IllegalArgumentException("companion_bridge_credential_invalid");
        this.bearer = bearer;
        this.client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(2))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
    }

    /** One attempt to exchange an owner-displayed, short-lived claim code for
     * the separate native bridge credential. A later server-thread installer
     * must compare the returned grant with the live owner, actor and world
     * before constructing this bearer client or installing any session. */
    static CompletableFuture<Response> claim(URI endpoint, String claimCode) {
        URI local = requireLoopbackEndpoint(endpoint);
        if (claimCode == null || !claimCode.matches(
            "^helix_companion_claim_[A-Za-z0-9_-]{32}$"))
            throw new IllegalArgumentException("companion_claim_code_invalid");
        HttpClient claimClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(2))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
        HttpRequest request = HttpRequest.newBuilder(URI.create(local + "/claim"))
            .timeout(Duration.ofSeconds(5))
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(
                JSON.toJson(Map.of("claim_code", claimCode)),
                StandardCharsets.UTF_8))
            .build();
        return claimClient.sendAsync(request,
            HttpResponse.BodyHandlers.ofInputStream())
            .thenApply(CompanionLocalBridgeClient::boundedResponse)
            .whenComplete((ignored, failure) -> claimClient.shutdownNow());
    }

    CompletableFuture<Response> poll(Map<String, Object> exactIdentity,
        Map<String, Object> nativeKit) {
        Objects.requireNonNull(exactIdentity);
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("identity", Map.copyOf(exactIdentity));
        if (nativeKit != null) body.put("native_kit", Map.copyOf(nativeKit));
        return post("/poll", body);
    }

    CompletableFuture<Response> settleEffect(String effectId,
        Map<String, Object> measuredReceipt) {
        Objects.requireNonNull(measuredReceipt);
        return post("/effect/" + pathSegment(effectId) + "/settle",
            Map.copyOf(measuredReceipt));
    }

    CompletableFuture<Response> settleStop(String missionId,
        Map<String, Object> stopReceipt) {
        Objects.requireNonNull(stopReceipt);
        return post("/stop/" + pathSegment(missionId) + "/settle",
            Map.copyOf(stopReceipt));
    }

    private CompletableFuture<Response> post(String path, Object body) {
        HttpRequest request = HttpRequest.newBuilder(URI.create(endpoint + path))
            .timeout(Duration.ofSeconds(5))
            .header("Authorization", "Bearer " + bearer)
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(JSON.toJson(body),
                StandardCharsets.UTF_8))
            .build();
        // Never retry a settlement: the EXE may have accepted the physical
        // effect even if its acknowledgement was lost.
        return client.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream())
            .thenApply(CompanionLocalBridgeClient::boundedResponse);
    }

    private static Response boundedResponse(HttpResponse<InputStream> response) {
        try (InputStream stream = response.body()) {
            byte[] bytes = stream.readNBytes(MAX_RESPONSE_BYTES + 1);
            if (bytes.length > MAX_RESPONSE_BYTES)
                throw new IllegalStateException("companion_bridge_response_too_large");
            return new Response(response.statusCode(),
                new String(bytes, StandardCharsets.UTF_8));
        } catch (IOException error) {
            throw new IllegalStateException("companion_bridge_response_unavailable", error);
        }
    }

    private static URI requireLoopbackEndpoint(URI value) {
        Objects.requireNonNull(value);
        String host = value.getHost();
        if (!"http".equals(value.getScheme()) ||
            !("127.0.0.1".equals(host) || "::1".equals(host)) ||
            value.getPort() < 1 || value.getPort() > 65535 ||
            value.getRawUserInfo() != null || value.getRawQuery() != null ||
            value.getRawFragment() != null ||
            value.getRawPath() == null || value.getRawPath().isBlank() ||
            value.getRawPath().endsWith("/"))
            throw new IllegalArgumentException("companion_bridge_endpoint_invalid");
        return value;
    }

    private static String pathSegment(String id) {
        if (id == null || !id.matches("^[A-Za-z0-9][A-Za-z0-9:._/-]{0,255}$"))
            throw new IllegalArgumentException("companion_bridge_id_invalid");
        return URLEncoder.encode(id, StandardCharsets.UTF_8);
    }

    @Override public void close() { client.shutdownNow(); }
}
