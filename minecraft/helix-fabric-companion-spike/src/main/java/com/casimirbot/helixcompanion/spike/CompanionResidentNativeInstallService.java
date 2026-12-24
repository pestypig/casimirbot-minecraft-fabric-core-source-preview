package com.casimirbot.helixcompanion.spike;

import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Claims one consumed ticket. Lost replies cannot be retried, and F10 or a
 * server restart invalidates pending callbacks. Installation remains held. */
final class CompanionResidentNativeInstallService implements AutoCloseable {
    private static final long MAX_CLAIM_WAIT_MS = 25_000;
    private static final Logger LOG = LoggerFactory.getLogger(
        HelixCompanionSpikeMod.MOD_ID);
    private final CompanionResidentPreparedActorRegistry prepared;
    private final CompanionResidentNativeHost host;
    private final HttpClient client = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(2))
        .followRedirects(HttpClient.Redirect.NEVER).build();
    private MinecraftServer server;
    private boolean pending;
    private long generation;
    private long ticks;

    private boolean actorHeartbeatAvailable = true;
    private CompanionResidentNativeBridgePump bridge;

    boolean submitStoragePlay(ServerPlayer player, String text) {
        return bridge != null && bridge.submitStoragePlay(player, text);
    }

    CompanionResidentNativeInstallService(
        CompanionResidentPreparedActorRegistry prepared,
        CompanionResidentNativeHost host) {
        this.prepared = prepared;
        this.host = host;
    }

    void tick(MinecraftServer current) {
        if (!current.isSameThread())
            throw new IllegalStateException("resident_install_wrong_thread");
        if (server != current) {
            cancel();
            server = current;
            ticks = 0;
            actorHeartbeatAvailable = true;
        }
        if (bridge != null) {
            bridge.tick(current.getTickCount());
            if (bridge.retireIfClosed(host)) bridge = null;
        }
        if (++ticks % 20 != 0 || pending || host.occupied() ||
            !actorHeartbeatAvailable) return;
        var snapshot = prepared.inspect();
        if (snapshot == null) return;
        CompanionResidentInstallInbox.Ticket ticket;
        try { ticket = CompanionResidentInstallInbox.consumeDefault(
            System.currentTimeMillis(), snapshot.ticketExpected()); }
        catch (Exception invalid) {
            LOG.warn("Resident install ticket rejected; actor remains inert.");
            return;
        }
        if (ticket == null) return;
        long remainingMs = ticket.expiresAtMs() - System.currentTimeMillis();
        if (remainingMs <= 0) {
            LOG.warn("Resident install ticket expired before sending the claim.");
            return;
        }
        LOG.info("Resident native install ticket consumed.");
        pending = true;
        long pendingGeneration = generation;
        long claimStartedNanos = System.nanoTime();
        HttpRequest request = HttpRequest.newBuilder(ticket.endpoint())
            .timeout(Duration.ofMillis(Math.min(remainingMs, MAX_CLAIM_WAIT_MS)))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(
                "{\"claim_code\":\"" + ticket.claimCode() + "\"}",
                StandardCharsets.UTF_8)).build();
        try {
            client.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream())
                .thenApply(CompanionResidentNativeInstallService::bounded)
                .whenComplete((reply, failure) -> current.execute(() -> {
                if (server != current || generation != pendingGeneration) return;
                pending = false;
                if (failure != null || reply == null || reply.status() != 200) {
                    Throwable cause = failure instanceof CompletionException
                        ? failure.getCause() : failure;
                    long elapsedMs = TimeUnit.NANOSECONDS.toMillis(
                        System.nanoTime() - claimStartedNanos);
                    if (cause instanceof HttpTimeoutException)
                        LOG.warn("Resident install claim timed out after {} ms.", elapsedMs);
                    else if (reply == null)
                        LOG.warn("Resident install claim transport failed after {} ms.", elapsedMs);
                    else
                        LOG.warn("Resident install claim returned HTTP {} after {} ms.",
                            reply.status(), elapsedMs);
                    return;
                }
                if (!snapshot.equals(prepared.inspect()) || host.occupied()) {
                    LOG.warn("Resident install actor changed; no native effect started.");
                    return;
                }
                try {
                    var installed = CompanionResidentNativeClaimInstaller.install(current,
                        prepared, host, ticket, reply.body());
                    bridge = new CompanionResidentNativeBridgePump(current,
                        installed.session(), snapshot,
                        () -> prepared.sameIdentity(snapshot) &&
                            host.occupied(),
                        ticket.endpoint(), installed.bridgeCredential());
                    bridge.setActorHeartbeatAvailable(actorHeartbeatAvailable);
                    LOG.info("Resident native session installed held; effects require a fresh authenticated lease.");
                } catch (RuntimeException rejected) {
                    LOG.warn("Resident install rejected; actor remains inert.");
                }
                }));
        } catch (RuntimeException unavailable) {
            pending = false;
            LOG.warn("Resident install transport unavailable; actor remains inert.");
        }
    }

    void setActorHeartbeatAvailable(MinecraftServer current, boolean available) {
        if (server != current) return;
        actorHeartbeatAvailable = available;
        if (bridge != null) bridge.setActorHeartbeatAvailable(available);
    }

    void cancel() {
        generation++;
        pending = false;
        if (bridge != null) {
            bridge.close();
            bridge.retireIfClosed(host);
            bridge = null;
        }
    }

    void stop(MinecraftServer current) {
        if (server != current) return;
        cancel();
        server = null;
    }

    private static Reply bounded(HttpResponse<InputStream> response) {
        try (InputStream stream = response.body()) {
            byte[] bytes = stream.readNBytes(16_385);
            if (bytes.length > 16_384)
                throw new IllegalStateException("resident_install_reply_too_large");
            return new Reply(response.statusCode(),
                new String(bytes, StandardCharsets.UTF_8));
        } catch (IOException unavailable) {
            throw new IllegalStateException("resident_install_reply_unavailable",
                unavailable);
        }
    }

    private record Reply(int status, String body) {}

    @Override public void close() { client.shutdownNow(); }
}
