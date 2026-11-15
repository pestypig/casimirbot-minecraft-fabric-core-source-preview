package com.casimirbot.helixcompanion.spike;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Set;
import java.util.function.BooleanSupplier;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.item.Item;

/** Polls the EXE's bearer-authenticated resident mailbox on the server
 * thread. Only an exact live response can renew the short native lease. */
final class CompanionResidentNativeBridgePump implements AutoCloseable {
    private static final Set<String> REPLY = Set.of("ok", "mode",
        "lease_until_ms", "effect");
    private static final Set<String> EFFECT = Set.of("effect_id", "value");
    private final MinecraftServer server;
    private final CompanionResidentNativeSession session;
    private final BooleanSupplier actorCurrent;
    private final URI pollEndpoint;
    private final URI settleEndpoint;
    private final String bearer;
    private final HttpClient client = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(2))
        .followRedirects(HttpClient.Redirect.NEVER).build();
    private final JsonObject identity;
    private boolean polling;
    private boolean settling;
    private boolean closed;
    private String pendingEffectId;
    private String pendingKind;
    private String pendingOutcome;
    private String pendingEvidence;
    private long nextPollTick;
    private long generation;

    CompanionResidentNativeBridgePump(MinecraftServer server,
        CompanionResidentNativeSession session,
        CompanionResidentPreparedActorRegistry.Snapshot actor,
        BooleanSupplier actorCurrent, URI claimEndpoint, String bearer) {
        if (server == null || !server.isSameThread() ||
            session == null || actor == null || actorCurrent == null ||
            claimEndpoint == null ||
            !"/api/desktop/companion-resident/claim".equals(
                claimEndpoint.getPath()) ||
            !"127.0.0.1".equals(claimEndpoint.getHost()) ||
            !bearer.matches(
                "^helix_companion_resident_bridge_[A-Za-z0-9_-]{43}$"))
            throw new IllegalArgumentException("resident_bridge_identity_invalid");
        this.server = server;
        this.session = session;
        this.actorCurrent = actorCurrent;
        this.bearer = bearer;
        String base = claimEndpoint.toString().substring(0,
            claimEndpoint.toString().length() - "/claim".length());
        pollEndpoint = URI.create(base + "/poll");
        settleEndpoint = URI.create(base + "/settle");
        identity = new JsonObject();
        identity.addProperty("session_id", actor.sessionId());
        identity.addProperty("review_id", actor.reviewId());
        identity.addProperty("world_id", actor.worldId());
        identity.addProperty("actor_uuid", actor.actorId().toString());
    }

    void tick(long tick) {
        requireThread();
        if (closed) return;
        if (!actorCurrent.getAsBoolean() || session.stopped()) {
            close();
            return;
        }
        if (pendingEffectId != null && !settling) {
            if (pendingOutcome != null) {
                settle(pendingOutcome, pendingEvidence);
                return;
            }
            var movement = session.settledMovement(pendingEffectId);
            if (movement != null) {
                settleMovement(movement);
                return;
            }
        }
        if (polling || settling || tick < nextPollTick) return;
        nextPollTick = tick + 10;
        polling = true;
        long requestGeneration = generation;
        HttpRequest request = HttpRequest.newBuilder(pollEndpoint)
            .timeout(Duration.ofSeconds(5))
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer " + bearer)
            .POST(HttpRequest.BodyPublishers.ofString(
                identity.toString(), StandardCharsets.UTF_8)).build();
        try {
            client.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream())
                .thenApply(CompanionResidentNativeBridgePump::bounded)
                .whenComplete((reply, error) -> server.execute(() -> {
                    if (closed || generation != requestGeneration) return;
                    polling = false;
                    if (error != null || reply == null ||
                        reply.status() != 200 || !actorCurrent.getAsBoolean()) {
                        close();
                        return;
                    }
                    try { admit(reply.body()); }
                    catch (RuntimeException rejected) { close(); }
                }));
        } catch (RuntimeException unavailable) { close(); }
    }

    void admit(String body) {
        requireThread();
        JsonObject reply = JsonParser.parseString(body).getAsJsonObject();
        if (!reply.keySet().equals(REPLY) ||
            !reply.get("ok").getAsBoolean())
            throw new IllegalArgumentException("resident_bridge_reply_invalid");
        String mode = reply.get("mode").getAsString();
        if ("hold".equals(mode)) {
            if (!reply.get("lease_until_ms").isJsonNull() ||
                !reply.get("effect").isJsonNull())
                throw new IllegalArgumentException("resident_bridge_hold_invalid");
            session.hold("resident_bridge_held");
            return;
        }
        long now = System.currentTimeMillis();
        long until = reply.get("lease_until_ms").getAsLong();
        if (!("run".equals(mode) || "command".equals(mode)) ||
            until <= now ||
            until > now + 1_200 ||
            until > session.scope().expiresAtMs() ||
            !actorCurrent.getAsBoolean())
            throw new IllegalArgumentException("resident_bridge_lease_invalid");
        // The EXE just checked the owner review and current world facts;
        // Fabric still checks its own actor, world, expiry, and loaded chunks.
        session.resumeAuthenticated();
        if ("command".equals(mode)) {
            if (!reply.get("effect").isJsonNull() ||
                pendingEffectId != null)
                throw new IllegalArgumentException(
                    "resident_bridge_command_lease_invalid");
            return;
        }
        if (reply.get("effect").isJsonNull()) {
            if (pendingEffectId == null)
                throw new IllegalArgumentException("resident_bridge_effect_missing");
            return;
        }
        JsonObject effect = reply.getAsJsonObject("effect");
        if (effect == null || !effect.keySet().equals(EFFECT) ||
            pendingEffectId != null)
            throw new IllegalArgumentException("resident_bridge_effect_invalid");
        String id = effect.get("effect_id").getAsString();
        if (!id.matches("^[A-Za-z0-9:._/-]{1,128}$"))
            throw new IllegalArgumentException("resident_bridge_effect_invalid");
        JsonObject value = effect.getAsJsonObject("value");
        if (value == null || !value.has("kind"))
            throw new IllegalArgumentException("resident_bridge_effect_invalid");
        String kind = value.get("kind").getAsString();
        pendingEffectId = id;
        pendingKind = kind;
        try {
          switch (kind) {
            case "command_lease" -> {
                requireFields(value, Set.of("kind"));
                if (!session.scope().capabilities().contains(
                    CompanionResidentNativeSession.Capability.COMMAND_BUILD))
                    throw new IllegalArgumentException(
                        "resident_bridge_command_lease_denied");
                immediate("measured_success", "native:command_lease:" + id);
            }
            case "follow" -> {
                requireFields(value, Set.of("kind"));
                session.follow(id);
            }
            case "stay" -> {
                requireFields(value, Set.of("kind"));
                session.stay(id);
            }
            case "return" -> {
                requireFields(value, Set.of("kind"));
                session.returnToOwner(id);
            }
            case "navigate" -> {
                requireFields(value, Set.of("kind", "target"));
                JsonObject target = value.getAsJsonObject("target");
                requireFields(target, Set.of("x", "y", "z"));
                session.navigate(id, new BlockPos(
                    target.get("x").getAsInt(), target.get("y").getAsInt(),
                    target.get("z").getAsInt()));
            }
            case "inventory" -> {
                requireFields(value, Set.of("kind"));
                immediate("measured_success", session.inventoryEvidence());
            }
            case "receive_items", "return_items" -> {
                requireFields(value, Set.of("kind", "item", "count"));
                Item item = item(value.get("item").getAsString());
                int count = value.get("count").getAsInt();
                if (count < 1 || count > 64)
                    throw new IllegalArgumentException("resident_handoff_count_invalid");
                long revision = session.custodyRevision();
                CompanionInventoryCustody.Receipt receipt;
                if ("receive_items".equals(kind)) {
                    int slot = session.ownerSlotFor(item, count);
                    receipt = session.receiveFromOwner(id, slot, count, revision);
                } else {
                    int source = session.companionSlotFor(item, count);
                    int destination = session.ownerDestinationFor(item, count);
                    receipt = session.returnToOwner(id, source, destination,
                        count, revision);
                }
                String operation = "receive_items".equals(kind)
                    ? "pickup" : "transfer_to_owner";
                String evidenceOperation = "receive_items".equals(kind)
                    ? "transfer_from_owner" : "transfer_to_owner";
                if (!receipt.atomic() ||
                    !operation.equals(receipt.operation()) ||
                    receipt.sourceDelta() != -count ||
                    receipt.destinationDelta() != count ||
                    !receipt.itemIdentity().startsWith(
                        value.get("item").getAsString() + "@"))
                    throw new IllegalStateException(
                        "resident_handoff_receipt_mismatch");
                immediate("measured_success", "native:handoff:" +
                    evidenceOperation + ":" +
                    value.get("item").getAsString() + ":" + count +
                    ":" + receipt.revisionAfter() + ":" +
                    receipt.stateHashAfter());
            }
            case "native_place" -> {
                requireFields(value, Set.of("kind", "target", "item"));
                JsonObject target = value.getAsJsonObject("target");
                requireFields(target, Set.of("x", "y", "z"));
                BlockPos position = new BlockPos(target.get("x").getAsInt(),
                    target.get("y").getAsInt(), target.get("z").getAsInt());
                Item item = item(value.get("item").getAsString());
                int slot = session.companionSlotFor(item, 1);
                var result = session.place(id, slot, item, position,
                    session.observedBlock(position), session.custodyRevision());
                immediate(result.applied() && result.blockMatchesAfter()
                    ? "measured_success" :
                    "placement_outcome_uncertain".equals(result.outcome())
                        ? "uncertain" : "measured_rejection",
                    "native:placement:" + position.getX() + ":" +
                    position.getY() + ":" + position.getZ() + ":" +
                    result.outcome() + ":" + result.countBefore() + ":" +
                    result.countAfter());
            }
            default -> throw new IllegalArgumentException(
                "resident_bridge_native_effect_not_ready");
          }
        } catch (IllegalStateException blocked) {
            String reason = blocked.getMessage();
            if (!Set.of("resident_owner_kit_insufficient",
                "resident_companion_kit_insufficient",
                "resident_owner_inventory_full",
                "resident_placement_chunk_unloaded").contains(reason))
                throw blocked;
            immediate("measured_rejection", "native:blocked:" + reason);
        }
    }

    private static Item item(String id) {
        ResourceLocation key = ResourceLocation.tryParse(id);
        if (key == null || !id.equals(key.toString()))
            throw new IllegalArgumentException("resident_item_invalid");
        return BuiltInRegistries.ITEM.getOptional(key).orElseThrow(() ->
            new IllegalArgumentException("resident_item_unknown"));
    }

    private void immediate(String outcome, String evidence) {
        pendingOutcome = outcome;
        pendingEvidence = evidence;
    }

    private void settleMovement(CompanionFollowController.Snapshot result) {
        boolean validLeaseProgress = "lease_expired".equals(result.outcome()) &&
            result.ticksActive() > 0 &&
            ("stay".equals(pendingKind) ||
                result.firstMotionTick() != null ||
                result.minimumDistance() != null &&
                    result.minimumDistance() <=
                        CompanionFollowController.RESIDENT_PROFILE.stopDistance());
        BlockPos position = session.actorPosition();
        settle("completed".equals(result.outcome()) || validLeaseProgress
            ? "measured_success" : "measured_rejection",
            "native:movement:" + result.observedAtTick() + ":" +
            position.getX() + ":" + position.getY() + ":" +
            position.getZ() + ":" + result.outcome());
    }

    private void settle(String outcome, String evidence) {
        requireThread();
        settling = true;
        long requestGeneration = generation;
        JsonObject receipt = new JsonObject();
        receipt.addProperty("effect_id", pendingEffectId);
        receipt.addProperty("outcome", outcome);
        receipt.addProperty("evidence_ref", evidence);
        HttpRequest request = HttpRequest.newBuilder(settleEndpoint)
            .timeout(Duration.ofSeconds(5))
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer " + bearer)
            .POST(HttpRequest.BodyPublishers.ofString(receipt.toString(),
                StandardCharsets.UTF_8)).build();
        try {
            client.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream())
                .thenApply(CompanionResidentNativeBridgePump::bounded)
                .whenComplete((reply, error) -> server.execute(() -> {
                    if (closed || generation != requestGeneration) return;
                    settling = false;
                    if (error != null || reply == null ||
                        reply.status() != 200) { close(); return; }
                    try {
                        JsonObject ack = JsonParser.parseString(reply.body())
                            .getAsJsonObject();
                        if (!ack.keySet().equals(Set.of("ok")) ||
                            !ack.get("ok").getAsBoolean())
                            throw new IllegalArgumentException();
                        boolean commandLease =
                            "command_lease".equals(pendingKind);
                        pendingEffectId = null;
                        pendingKind = null;
                        pendingOutcome = null;
                        pendingEvidence = null;
                        if (!commandLease)
                            session.hold("resident_effect_settled");
                    } catch (RuntimeException invalid) { close(); }
                }));
        } catch (RuntimeException unavailable) { close(); }
    }

    private static void requireFields(JsonObject object, Set<String> fields) {
        if (object == null || !object.keySet().equals(fields))
            throw new IllegalArgumentException("resident_bridge_effect_invalid");
    }

    private static Reply bounded(HttpResponse<InputStream> response) {
        try (InputStream body = response.body()) {
            byte[] bytes = body.readNBytes(16_385);
            if (bytes.length > 16_384)
                throw new IllegalStateException("resident_bridge_reply_too_large");
            return new Reply(response.statusCode(),
                new String(bytes, StandardCharsets.UTF_8));
        } catch (IOException unavailable) {
            throw new IllegalStateException("resident_bridge_reply_unavailable",
                unavailable);
        }
    }
    private record Reply(int status, String body) {}

    private void requireThread() {
        if (!server.isSameThread())
            throw new IllegalStateException("resident_bridge_wrong_thread");
    }

    @Override public void close() {
        requireThread();
        if (closed) return;
        closed = true;
        generation++;
        session.hold("resident_bridge_closed");
        client.shutdownNow();
    }
}
