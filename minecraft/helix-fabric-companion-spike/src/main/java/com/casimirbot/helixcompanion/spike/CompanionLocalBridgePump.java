package com.casimirbot.helixcompanion.spike;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** One-effect, fail-closed loopback delivery pump. Its native grant
 * installer must construct it with a separate bridge credential and an exact
 * server-thread port. */
final class CompanionLocalBridgePump implements AutoCloseable {
    interface NativePort {
        /** Exact-session server-thread custody, never a sensor assertion. */
        Map<String, Object> kitSnapshot();
        /** A null receipt means a native movement remains in progress. */
        Map<String, Object> admit(CompanionLocalDelivery.Effect effect);
        Map<String, Object> settled(String effectId);
        Map<String, Object> stop(CompanionLocalDelivery.Stop stop);
        /** Must release native controls without waiting for the EXE. */
        void hold(String reason);
    }

    private final CompanionLocalBridgeClient client;
    private final Map<String, String> identity;
    private final NativePort nativePort;
    private final Executor serverExecutor;
    private final BooleanSupplier serverThread;
    private final Runnable verifiedPoll;
    private final Consumer<CompanionNativeBridgePort.CurrentFacts> verifiedPreflight;
    private boolean pollInFlight;
    private boolean settlementInFlight;
    private boolean stopSettlementInFlight;
    private boolean closed;
    private String heldReason;
    private String pendingEffectId;
    private Map<String, Object> pendingReceipt;
    private long nextPollTick;

    CompanionLocalBridgePump(CompanionLocalBridgeClient client,
        Map<String, String> identity, NativePort nativePort,
        Executor serverExecutor, BooleanSupplier serverThread) {
        this(client, identity, nativePort, serverExecutor, serverThread,
            () -> {});
    }

    CompanionLocalBridgePump(CompanionLocalBridgeClient client,
        Map<String, String> identity, NativePort nativePort,
        Executor serverExecutor, BooleanSupplier serverThread,
        Runnable verifiedPoll) {
        this(client, identity, nativePort, serverExecutor, serverThread,
            verifiedPoll, ignored -> {});
    }

    CompanionLocalBridgePump(CompanionLocalBridgeClient client,
        Map<String, String> identity, NativePort nativePort,
        Executor serverExecutor, BooleanSupplier serverThread,
        Runnable verifiedPoll,
        Consumer<CompanionNativeBridgePort.CurrentFacts> verifiedPreflight) {
        this.client = Objects.requireNonNull(client);
        this.nativePort = Objects.requireNonNull(nativePort);
        this.serverExecutor = Objects.requireNonNull(serverExecutor);
        this.serverThread = Objects.requireNonNull(serverThread);
        this.verifiedPoll = Objects.requireNonNull(verifiedPoll);
        this.verifiedPreflight = Objects.requireNonNull(verifiedPreflight);
        if (identity == null ||
            !identity.keySet().equals(CompanionLocalDelivery.IDENTITY_FIELDS) ||
            identity.values().stream().anyMatch(value ->
                value == null || value.isBlank()))
            throw new IllegalArgumentException("companion_bridge_identity_invalid");
        this.identity = Map.copyOf(identity);
    }

    /** Called on Fabric's server thread. A pending movement still permits
     * bounded polls so an EXE stop can overtake it, but never resubmits it. */
    void tick(long serverTick) {
        requireServerThread();
        if (closed || heldReason != null) return;
        if (pendingEffectId != null && pendingReceipt == null) {
            try { pendingReceipt = nativePort.settled(pendingEffectId); }
            catch (RuntimeException error) { hold("native_settlement_unavailable"); return; }
        }
        if (pendingReceipt != null && !settlementInFlight) {
            settleEffect();
            return;
        }
        if (pollInFlight || settlementInFlight || serverTick < nextPollTick)
            return;
        pollInFlight = true;
        nextPollTick = serverTick + 10;
        try {
            // A stopped or removed actor may no longer have readable custody.
            // Poll without it so the EXE's stop can still reach native.
            Map<String, Object> kit = null;
            try { kit = nativePort.kitSnapshot(); }
            catch (RuntimeException ignored) { /* Regular preflight will fail. */ }
            client.poll(Map.copyOf(identity), kit)
                .whenComplete((response, error) ->
                serverExecutor.execute(() -> {
                    requireServerThread();
                    pollInFlight = false;
                    if (closed || heldReason != null) return;
                    if (error != null) { hold("bridge_poll_unavailable"); return; }
                    try {
                        CompanionLocalDelivery.Verified verified =
                            CompanionLocalDelivery.decodeVerified(response,
                                identity, System.currentTimeMillis());
                        CompanionLocalDelivery delivery = verified.delivery();
                        if (delivery instanceof CompanionLocalDelivery.Effect effect) {
                            CompanionNativeBridgePort.CurrentFacts facts =
                                verified.preflight();
                            if (facts.taskGeneration() != effect.taskGeneration() ||
                                facts.dependencyRevision() != effect.dependencyRevision() ||
                                facts.evidenceRevision() < effect.evidenceRevision() ||
                                facts.observedAtMs() <
                                    effect.evidenceObservedAt().toEpochMilli())
                                throw new IllegalArgumentException(
                                    "companion_delivery_preflight_changed");
                        }
                        if (!(delivery instanceof CompanionLocalDelivery.Stop))
                            verifiedPreflight.accept(verified.preflight());
                        if (!(delivery instanceof CompanionLocalDelivery.Stop))
                            verifiedPoll.run();
                        receive(delivery);
                    }
                    catch (RuntimeException rejected) { hold("bridge_delivery_invalid"); }
                }));
        } catch (RuntimeException error) { hold("bridge_poll_unavailable"); }
    }

    private void receive(CompanionLocalDelivery delivery) {
        if (delivery instanceof CompanionLocalDelivery.Idle) return;
        if (delivery instanceof CompanionLocalDelivery.Stop stop) {
            Map<String, Object> receipt;
            stopSettlementInFlight = true;
            try { receipt = Objects.requireNonNull(nativePort.stop(stop)); }
            catch (RuntimeException error) {
                stopSettlementInFlight = false;
                hold("native_stop_unconfirmed");
                return;
            }
            settlementInFlight = true;
            try { client.settleStop(stop.missionId(), receipt).whenComplete((response, error) ->
                serverExecutor.execute(() -> {
                    requireServerThread();
                    settlementInFlight = false;
                    stopSettlementInFlight = false;
                    if (closed || heldReason != null) return;
                    if (error != null || !acknowledged(response))
                        hold("bridge_stop_settlement_unconfirmed");
                    else { closed = true; client.close(); }
                })); }
            catch (RuntimeException error) {
                settlementInFlight = false;
                stopSettlementInFlight = false;
                hold("bridge_stop_settlement_unconfirmed");
            }
            return;
        }
        CompanionLocalDelivery.Effect effect =
            (CompanionLocalDelivery.Effect) delivery;
        if (pendingEffectId != null) {
            if (!pendingEffectId.equals(effect.effectId()))
                hold("bridge_effect_changed_while_pending");
            return;
        }
        pendingEffectId = effect.effectId();
        try { pendingReceipt = nativePort.admit(effect); }
        catch (RuntimeException error) { hold("native_effect_unconfirmed"); }
    }

    /** One POST only. An ambiguous HTTP outcome leaves the native actor held;
     * a repeated poll must never turn it into another physical action. */
    private void settleEffect() {
        String effectId = pendingEffectId;
        Map<String, Object> receipt = pendingReceipt;
        settlementInFlight = true;
        try {
            client.settleEffect(effectId, receipt).whenComplete((response, error) ->
                serverExecutor.execute(() -> {
                    requireServerThread();
                    settlementInFlight = false;
                    if (closed || heldReason != null) return;
                    if (error != null || !acknowledged(response)) {
                        hold("bridge_effect_settlement_unconfirmed");
                        return;
                    }
                    pendingEffectId = null;
                    pendingReceipt = null;
                }));
        } catch (RuntimeException error) {
            settlementInFlight = false;
            hold("bridge_effect_settlement_unconfirmed");
        }
    }

    private static boolean acknowledged(CompanionLocalBridgeClient.Response response) {
        if (response == null || !response.success()) return false;
        try {
            JsonObject body = JsonParser.parseString(response.body()).getAsJsonObject();
            return body.keySet().equals(java.util.Set.of("ok")) &&
                body.get("ok").isJsonPrimitive() &&
                body.get("ok").getAsJsonPrimitive().isBoolean() &&
                body.get("ok").getAsBoolean();
        } catch (RuntimeException error) { return false; }
    }

    private void hold(String reason) {
        if (heldReason != null) return;
        heldReason = reason;
        try { nativePort.hold(reason); }
        catch (RuntimeException ignored) {
            heldReason = "native_hold_failed";
            // No further delivery is dispatched. The direct owner stop key and
            // world-stop hook remain available to release the native actor.
        }
    }

    String heldReason() { return heldReason; }
    boolean stopSettlementInFlight() { return stopSettlementInFlight; }
    String pendingEffectId() { return pendingEffectId; }

    @Override public void close() {
        requireServerThread();
        if (closed) return;
        closed = true;
        if (heldReason == null) hold("bridge_closed");
        client.close();
    }

    private void requireServerThread() {
        if (!serverThread.getAsBoolean())
            throw new IllegalStateException("companion_bridge_wrong_thread");
    }
}
