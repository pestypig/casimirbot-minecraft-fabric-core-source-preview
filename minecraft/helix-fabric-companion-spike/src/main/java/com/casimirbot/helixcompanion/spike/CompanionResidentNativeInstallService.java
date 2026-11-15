package com.casimirbot.helixcompanion.spike;

import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.logging.Logger;
import net.minecraft.server.MinecraftServer;

/** Claims one consumed ticket. Lost replies cannot be retried, and F10 or a
 * server restart invalidates pending callbacks. Installation remains held. */
final class CompanionResidentNativeInstallService implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger(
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
    private CompanionResidentNativeBridgePump bridge;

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
            if (bridge != null) bridge.close();
            bridge = null;
            generation++;
            server = current;
            pending = false;
            ticks = 0;
        }
        if (bridge != null) bridge.tick(current.getTickCount());
        if (++ticks % 20 != 0 || pending || host.occupied()) return;
        var snapshot = prepared.inspect();
        if (snapshot == null) return;
        CompanionResidentInstallInbox.Ticket ticket;
        try { ticket = CompanionResidentInstallInbox.consumeDefault(
            System.currentTimeMillis(), snapshot.ticketExpected()); }
        catch (Exception invalid) {
            LOG.warning("Resident install ticket rejected; actor remains inert.");
            return;
        }
        if (ticket == null) return;
        pending = true;
        long pendingGeneration = generation;
        HttpRequest request = HttpRequest.newBuilder(ticket.endpoint())
            .timeout(Duration.ofSeconds(5))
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
                if (failure != null || reply == null || reply.status() != 200 ||
                    !snapshot.equals(prepared.inspect()) || host.occupied()) {
                    LOG.warning("Resident install claim unavailable or actor changed; no native effect started.");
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
                    LOG.info("Resident native session installed held; effects require a fresh authenticated lease.");
                } catch (RuntimeException rejected) {
                    LOG.warning("Resident install rejected; actor remains inert.");
                }
                }));
        } catch (RuntimeException unavailable) {
            pending = false;
            LOG.warning("Resident install transport unavailable; actor remains inert.");
        }
    }

    void cancel() {
        generation++;
        pending = false;
        if (bridge != null) bridge.close();
        bridge = null;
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
