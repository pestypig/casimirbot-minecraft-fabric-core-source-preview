package com.casimirbot.helixcompanion.spike;

import java.net.URI;
import java.nio.file.Path;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** Moves one local install claim from a consumed ticket back to the game
 * server thread. The injected installer must perform exact grant admission
 * and live-world checks; this pump does not create authority or effects.
 * The installed movement-only bridge uses this pump; block placement still
 * requires a separate protected prestate reader. */
final class CompanionNativeInstallClaimPump implements AutoCloseable {
    interface ClaimTransport {
        CompletableFuture<CompanionLocalBridgeClient.Response> claim(
            URI endpoint, String code);
    }

    interface Installer {
        void install(CompanionNativeInstallInbox.Ticket ticket,
            CompanionLocalBridgeClient.Response response);
    }

    private final Path inbox;
    private final Supplier<CompanionPreparedActorRegistry.Snapshot> prepared;
    private final ClaimTransport transport;
    private final Installer installer;
    private final Executor serverExecutor;
    private final BooleanSupplier serverThread;
    private boolean inFlight;
    private boolean closed;
    private String lastOutcome = "idle";

    CompanionNativeInstallClaimPump(Path inbox,
        Supplier<CompanionPreparedActorRegistry.Snapshot> prepared,
        ClaimTransport transport, Installer installer,
        Executor serverExecutor, BooleanSupplier serverThread) {
        this.inbox = Objects.requireNonNull(inbox);
        this.prepared = Objects.requireNonNull(prepared);
        this.transport = Objects.requireNonNull(transport);
        this.installer = Objects.requireNonNull(installer);
        this.serverExecutor = Objects.requireNonNull(serverExecutor);
        this.serverThread = Objects.requireNonNull(serverThread);
    }

    void tick(long nowMs) {
        requireServerThread();
        if (closed || inFlight) return;
        CompanionNativeInstallInbox.Ticket ticket;
        try {
            ticket = CompanionNativeInstallInbox.consume(inbox, nowMs,
                prepared.get());
        } catch (Exception invalid) {
            lastOutcome = "ticket_rejected";
            return;
        }
        if (ticket == null) return;
        inFlight = true;
        lastOutcome = "claim_pending";
        try {
            transport.claim(ticket.claimEndpoint(), ticket.claimCode())
                .whenComplete((response, failure) ->
                    serverExecutor.execute(() -> receive(ticket,
                        response, failure)));
        } catch (RuntimeException unavailable) {
            inFlight = false;
            lastOutcome = "claim_unavailable";
        }
    }

    private void receive(CompanionNativeInstallInbox.Ticket ticket,
        CompanionLocalBridgeClient.Response response, Throwable failure) {
        requireServerThread();
        if (closed) return;
        inFlight = false;
        if (failure != null || response == null ||
            response.statusCode() != 200) {
            lastOutcome = "claim_unavailable";
            return;
        }
        if (!ticket.matchesPrepared(prepared.get())) {
            lastOutcome = "prepared_actor_changed";
            return;
        }
        try {
            installer.install(ticket, response);
            lastOutcome = "installed";
        } catch (RuntimeException rejected) {
            // Never log the response body, credential, or ticket code.
            lastOutcome = "install_rejected";
        }
    }

    String lastOutcome() { return lastOutcome; }

    private void requireServerThread() {
        if (!serverThread.getAsBoolean())
            throw new IllegalStateException("companion_install_wrong_thread");
    }

    @Override public void close() {
        closed = true;
        inFlight = false;
    }
}
