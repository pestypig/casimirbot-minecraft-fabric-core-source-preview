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
import java.util.ArrayList;
import java.util.Set;
import java.util.concurrent.CompletionException;
import java.util.function.BooleanSupplier;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.item.Item;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Polls the EXE's bearer-authenticated resident mailbox on the server
 * thread. Only an exact live response can renew the short native lease. */
final class CompanionResidentNativeBridgePump implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(CompanionResidentNativeBridgePump.class);
    private static final Set<String> REPLY = Set.of("ok", "mode",
        "lease_until_ms", "effect");
    private static final Set<String> EFFECT = Set.of("effect_id", "value");
    private final MinecraftServer server;
    private final CompanionResidentNativeSession session;
    private final BooleanSupplier actorCurrent;
    private final URI pollEndpoint;
    private final URI settleEndpoint;
    private final CompanionResidentStorageClient storage;
    private final String bearer;
    private final HttpClient client = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(2))
        .followRedirects(HttpClient.Redirect.NEVER).build();
    private final JsonObject identity;
    private final CompanionOrganicExcursionController organic;
    private boolean polling;
    private boolean settling;
    private boolean closed;
    private boolean actorHeartbeatAvailable = true;
    private long actorHeartbeatEpoch;
    private String pendingEffectId;
    private String pendingKind;
    private String pendingOutcome;
    private String pendingEvidence;
    private long receiptDeadlineNanos;
    private long receiptRetryNanos;
    private long nextPollTick;
    private long guardPollLostAt;
    // Keep the same poll identity only when no response was received. Once
    // admitted, the effect and its settlement have their own durable IDs.
    private String lostChestPoll;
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
        storage = session.scope().storageSearch() == null ? null
            : new CompanionResidentStorageClient(server, session,
                () -> !closed && actorHeartbeatAvailable && actorCurrent.getAsBoolean(),
                URI.create(base + "/play"), bearer, client);
        identity = new JsonObject();
        identity.addProperty("session_id", actor.sessionId());
        identity.addProperty("review_id", actor.reviewId());
        identity.addProperty("world_id", actor.worldId());
        identity.addProperty("actor_uuid", actor.actorId().toString());
        if (session.scope().capabilities().contains(CompanionResidentNativeSession.Capability.DEFEND))
            identity.addProperty("standby_defense_supported", true);
        if (session.scope().capabilities().contains(CompanionResidentNativeSession.Capability.NAVIGATE) &&
            (session.scope().chestPlan() != null || session.scope().guard() != null))
            identity.addProperty("approach_probe_supported", true);
        organic = session.scope().capabilities().contains(
            CompanionResidentNativeSession.Capability.ORGANIC_EXCURSION)
            ? new CompanionOrganicExcursionController(session) : null;
        if (organic == null && session.scope().capabilities().contains(
                CompanionResidentNativeSession.Capability.FOLLOW))
            identity.addProperty("direct_follow_supported", true);
    }

    void setActorHeartbeatAvailable(boolean available) {
        requireThread();
        if (closed || actorHeartbeatAvailable == available) return;
        actorHeartbeatAvailable = available;
        actorHeartbeatEpoch++;
        if (!available) session.holdForActorHeartbeatRetry();
    }

    boolean submitStoragePlay(net.minecraft.server.level.ServerPlayer player, String text) {
        requireThread();
        return storage != null && storage.submit(player, text);
    }

    void tick(long tick) {
        requireThread();
        if (closed) return;
        if (!actorCurrent.getAsBoolean() || session.stopped()) {
            close();
            return;
        }
        if (organic != null && actorHeartbeatAvailable) organic.tick();
        if (storage != null) storage.tick(tick);
        if (pendingEffectId != null && !settling) {
            if (pendingOutcome != null) {
                if (receiptDeadlineNanos != 0) {
                    long now = System.nanoTime();
                    if (now >= receiptDeadlineNanos) { close(); return; }
                    if (now < receiptRetryNanos) return;
                }
                settle(pendingOutcome, pendingEvidence);
                return;
            }
            var movement = session.settledMovement(pendingEffectId);
            if (movement != null) {
                settleMovement(movement);
                return;
            }
            var mining = session.settledMining(pendingEffectId);
            if (mining != null) {
                var receipt = mining.custody();
                var target = mining.target();
                String evidence = receipt == null ? "native:mine:" + mining.code()
                    : "native:mine:" + BuiltInRegistries.BLOCK.getKey(mining.block()) + ":"
                      + target.getX() + ":" + target.getY() + ":" + target.getZ() + ":"
                      + (-receipt.sourceDelta()) + ":"
                      + receipt.destinationDelta() + ":" + receipt.revisionAfter() + ":"
                      + receipt.stateHashAfter();
                settle(mining.outcome(), evidence);
                return;
            }
        }
        if (!actorHeartbeatAvailable || polling || settling || tick < nextPollTick) return;
        nextPollTick = tick + (organic == null ? 10 : 1);
        polling = true;
        long requestGeneration = generation;
        long requestHeartbeatEpoch = actorHeartbeatEpoch;
        long requestSentNs = System.nanoTime();
        JsonObject receipt = organic == null ? null : organic.outgoingReceipt();
        JsonObject payload = identity.deepCopy();
        JsonObject defense = session.observedDefense();
        if (defense != null) payload.add("observed_defense", defense);
        JsonObject tactics = session.observedDefenseTactics();
        if (tactics != null) payload.add("defense_tactics", tactics);
        JsonObject tacticReceipt = session.defenseTacticReceipt();
        if (tacticReceipt != null) payload.add("defense_choice_receipt", tacticReceipt);
        if (receipt != null) payload.add("organic_receipt", receipt);
        if (organic != null) payload.add("organic_status", organic.status(identity.get("actor_uuid").getAsString()));
        String pollId = nextPollId();
        HttpRequest request = HttpRequest.newBuilder(pollEndpoint)
            .header("X-Helix-Resident-Poll", pollId)
            .header("X-Helix-Resident-Sent-Ms", Long.toString(System.currentTimeMillis()))
            .timeout(organic == null ? Duration.ofSeconds(5) : Duration.ofMillis(750))
            .header("X-Helix-Companion-Chest-Recovery", "1")
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer " + bearer)
            .POST(HttpRequest.BodyPublishers.ofString(
                payload.toString(), StandardCharsets.UTF_8)).build();
        try {
            client.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream())
                .thenApply(CompanionResidentNativeBridgePump::bounded)
                .whenComplete((reply, error) -> server.execute(() -> {
                    if (closed || generation != requestGeneration) return;
                    polling = false;
                    if (!actorHeartbeatAvailable || actorHeartbeatEpoch != requestHeartbeatEpoch)
                        return;
                    if (error != null || reply == null ||
                        reply.status() != 200 || !actorCurrent.getAsBoolean()) {
                        if (reply == null && holdForGuardPollRetry(error, System.nanoTime(), pollId)) return;
                        LOGGER.warn("Resident poll ended: transport={}, HTTP={}, actor current={}",
                            error == null ? "ok" : transportCause(error).getClass().getSimpleName(),
                            reply == null ? 0 : reply.status(),
                            error == null && reply != null && reply.status() == 200 ? "false" : "unchecked");
                        close();
                        return;
                    }
                    try {
                        guardPollLostAt = 0;
                        if (organic != null) organic.acknowledge(receipt);
                        admit(reply.body(), requestSentNs);
                    }
                    catch (RuntimeException rejected) {
                        String reason = rejected.getMessage();
                        LOGGER.warn("Resident poll rejected: {}", reason != null && reason.matches("resident_[a-z_]{1,72}")
                            ? reason : rejected.getClass().getSimpleName());
                        close();
                    }
                }));
        } catch (RuntimeException unavailable) { close(); }
    }

    private static Throwable transportCause(Throwable failure) {
        return failure instanceof CompletionException && failure.getCause() != null
            ? failure.getCause() : failure;
    }

    String nextPollId() {
        requireThread();
        String id = lostChestPoll;
        lostChestPoll = null;
        return id != null ? id : java.util.UUID.randomUUID().toString();
    }

    // Revoke the lease immediately. Only an unanswered poll may reuse its
    // identity. Never retry admitted work, settlements, or HTTP denials.
    boolean holdForGuardPollRetry(Throwable error, long nowNs, String pollId) {
        requireThread();
        if (closed || session.stopped() || !actorHeartbeatAvailable || !actorCurrent.getAsBoolean()
                || organic != null || storage != null || session.scope().guardPost() == null
                || System.currentTimeMillis() >= session.scope().expiresAtMs()
                || pendingEffectId != null || settling || !(transportCause(error) instanceof IOException))
            return false;
        if (guardPollLostAt == 0) {
            guardPollLostAt = nowNs;
            LOGGER.warn("Resident guard poll interrupted ({}); holding until a fresh poll",
                transportCause(error).getClass().getSimpleName());
        }
        session.hold("resident_guard_poll_unavailable");
        if (nowNs - guardPollLostAt >= Duration.ofSeconds(15).toNanos()) return false;
        if (session.scope().chestPlan() != null) lostChestPoll = pollId;
        return true;
    }

    void admit(String body) {
        admit(body, System.nanoTime());
    }

    private void admit(String body, long requestSentNs) {
        requireThread();
        if (closed || !actorHeartbeatAvailable) return;
        JsonObject reply = JsonParser.parseString(body).getAsJsonObject();
        boolean carriesDefenseChoice = reply.has("defense_choice") &&
            reply.size() == REPLY.size() + 1 && reply.keySet().containsAll(REPLY);
        if ((!reply.keySet().equals(REPLY) && !carriesDefenseChoice) ||
            !reply.get("ok").getAsBoolean())
            throw new IllegalArgumentException("resident_bridge_reply_invalid");
        String mode = reply.get("mode").getAsString();
        if (carriesDefenseChoice && !Set.of("standby_defense", "defend", "guard").contains(mode))
            throw new IllegalArgumentException("resident_defense_choice_lane_invalid");
        if (organic != null && "organic".equals(mode)) {
            JsonObject effect = reply.getAsJsonObject("effect");
            requireFields(effect, EFFECT);
            JsonObject value = effect.getAsJsonObject("value");
            requireFields(value, Set.of("kind", "signal"));
            if (!"organic-signal".equals(effect.get("effect_id").getAsString()) ||
                !"organic_signal".equals(value.get("kind").getAsString()))
                throw new IllegalArgumentException("organic_signal_reply_invalid");
            organic.admit(value.getAsJsonObject("signal"), reply.get("lease_until_ms").isJsonNull()
                ? null : reply.get("lease_until_ms").getAsLong(), requestSentNs,
                identity.get("actor_uuid").getAsString());
            return;
        }
        if ("hold".equals(mode)) {
            if (!reply.get("lease_until_ms").isJsonNull() ||
                !reply.get("effect").isJsonNull())
                throw new IllegalArgumentException("resident_bridge_hold_invalid");
            if (storage != null) storage.authorizeSort(false);
            session.hold("resident_bridge_held");
            return;
        }
        if ("storage_idle".equals(mode)) {
            if (storage == null || session.scope().storageSearch().sort() == null || !session.held() ||
                !reply.get("effect").isJsonNull())
                throw new IllegalArgumentException("resident_bridge_storage_idle_invalid");
            if (!reply.get("lease_until_ms").isJsonNull()) {
                long now = System.currentTimeMillis();
                long until = reply.get("lease_until_ms").getAsLong();
                if (session.scope().storageSearch().standingGuard() == null ||
                    !session.scope().capabilities().contains(CompanionResidentNativeSession.Capability.DEFEND) ||
                    !actorCurrent.getAsBoolean() || until <= now || until > now + 1_200 ||
                    until > session.scope().expiresAtMs())
                    throw new IllegalArgumentException("resident_bridge_storage_guard_invalid");
                session.permitGuardPost(until);
            }
            storage.authorizeSort(true);
            return;
        }
        if (organic != null) throw new IllegalArgumentException("organic_only_scope");
        long now = System.currentTimeMillis();
        long until = reply.get("lease_until_ms").getAsLong();
        if (!("run".equals(mode) || "command".equals(mode) || "defend".equals(mode) ||
                "follow".equals(mode) || "guard".equals(mode) || "standby_defense".equals(mode)) ||
            until <= 0 ||
            until > now + 1_200 ||
            until > session.scope().expiresAtMs() ||
            !actorCurrent.getAsBoolean())
            throw new IllegalArgumentException("resident_bridge_lease_invalid");
        if (until <= now) {
            // A late read-only offer can expire behind a busy game tick.
            // Drop it without executing or renewing anything. The desktop
            // times out that observation and can offer a new one.
            if ("run".equals(mode) && pendingEffectId == null && !reply.get("effect").isJsonNull()) {
                JsonObject offer = reply.getAsJsonObject("effect");
                requireFields(offer, EFFECT);
                JsonObject value = offer.getAsJsonObject("value");
                if ("approach_probe".equals(value.get("kind").getAsString())) {
                    session.hold("resident_approach_probe_lease_expired");
                    LOGGER.info("Resident route probe discarded after its poll lease expired");
                    return;
                }
            }
            if ("standby_defense".equals(mode) && reply.get("effect").isJsonNull()) {
                session.hold("resident_standby_defense_lease_expired");
                return;
            }
            // An expired post renewal grants nothing. Stop defense and discard
            // any tactic in this reply, but allow the next authenticated poll.
            if ("guard".equals(mode) && pendingEffectId == null && reply.get("effect").isJsonNull()
                    && session.scope().guardPost() != null && now < session.scope().expiresAtMs()) {
                session.hold("resident_guard_lease_expired");
                return;
            }
            throw new IllegalArgumentException("resident_bridge_lease_invalid");
        }
        if ("standby_defense".equals(mode)) {
            if (!reply.get("effect").isJsonNull() || pendingEffectId != null)
                throw new IllegalArgumentException("resident_standby_defense_invalid");
            session.permitStandbyDefense(until);
            applyDefenseChoice(reply);
            return;
        }
        if ("follow".equals(mode)) {
            if (!reply.get("effect").isJsonNull() || pendingEffectId != null)
                throw new IllegalArgumentException("resident_direct_follow_reply_invalid");
            session.permitDirectFollow(until);
            session.permitDefense(until);
            return;
        }
        if ("guard".equals(mode)) {
            if (!reply.get("effect").isJsonNull() || pendingEffectId != null)
                throw new IllegalArgumentException("resident_guard_reply_invalid");
            session.permitGuardPost(until);
            applyDefenseChoice(reply);
            return;
        }
        if ("defend".equals(mode)) {
            if (!reply.get("effect").isJsonNull() || pendingEffectId != null ||
                !session.scope().capabilities().contains(CompanionResidentNativeSession.Capability.DEFEND))
                throw new IllegalArgumentException("resident_defense_only_invalid");
            session.holdWork("resident_defense_only");
            session.permitDefense(until);
            applyDefenseChoice(reply);
            return;
        }
        // The EXE can still have an offer whose reply was dropped during
        // the hold. An empty renewal is not a new effect or an admission
        // receipt; let the broker time out and reconcile the earlier offer.
        if (actorHeartbeatEpoch > 0 && "run".equals(mode) &&
            reply.get("effect").isJsonNull() && pendingEffectId == null) {
            session.hold("resident_bridge_prior_offer_unconfirmed");
            return;
        }
        // The EXE just checked the owner review and current world facts;
        // Fabric still checks its own actor, world, expiry, and loaded chunks.
        boolean approachProbe = "approach_probe".equals(pendingKind) ||
            !reply.get("effect").isJsonNull() &&
                "approach_probe".equals(reply.getAsJsonObject("effect").getAsJsonObject("value")
                    .get("kind").getAsString());
        if (!approachProbe) session.resumeAuthenticated();
        session.permitDefense(until);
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
        if (session.defending()) {
            immediate("measured_rejection", "native:defense:work_interrupted");
            return;
        }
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
            case "navigate", "approach_probe" -> {
                boolean checked = "navigate".equals(kind) && value.has("route_id");
                requireFields(value, checked ? Set.of("kind", "target", "route_id") : Set.of("kind", "target"));
                JsonObject target = value.getAsJsonObject("target");
                requireFields(target, Set.of("x", "y", "z"));
                BlockPos position = new BlockPos(target.get("x").getAsInt(),
                    target.get("y").getAsInt(), target.get("z").getAsInt());
                if ("approach_probe".equals(kind)) {
                    immediate("measured_success", session.probeApproach(position, until,
                        id.startsWith("probe:approach:fork:")));
                } else {
                    String route = checked ? value.get("route_id").getAsString() : null;
                    if (route != null && !route.matches("^[0-9a-f]{64}$"))
                        throw new IllegalArgumentException("resident_approach_id_invalid");
                    session.navigate(id, position, route);
                }
            }
            case "inventory" -> {
                boolean includeEquipped = value.has("include_equipped");
                requireFields(value, includeEquipped ? Set.of("kind", "include_equipped") : Set.of("kind"));
                if (includeEquipped && (!value.get("include_equipped").isJsonPrimitive() ||
                        !value.getAsJsonPrimitive("include_equipped").isBoolean() ||
                        !value.get("include_equipped").getAsBoolean()))
                    throw new IllegalArgumentException("resident_inventory_view_invalid");
                immediate("measured_success", session.inventoryEvidence(includeEquipped));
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
            case "chest_transfer" -> {
                String legName = value.get("leg").getAsString();
                var leg = switch (legName) {
                    case "withdraw" -> CompanionResidentChestTransfer.Leg.WITHDRAW;
                    case "deposit" -> CompanionResidentChestTransfer.Leg.DEPOSIT;
                    default -> throw new IllegalArgumentException("resident_chest_leg_invalid");
                };
                boolean recordSlot = leg == CompanionResidentChestTransfer.Leg.WITHDRAW &&
                    value.has("record_pickup_slot");
                boolean recoverPickup = leg == CompanionResidentChestTransfer.Leg.DEPOSIT &&
                    value.has("pickup_evidence");
                requireFields(value, recordSlot ? Set.of("kind", "leg", "record_pickup_slot")
                    : recoverPickup ? Set.of("kind", "leg", "pickup_evidence") : Set.of("kind", "leg"));
                String pickupEvidence = recoverPickup ? value.get("pickup_evidence").getAsString() : null;
                if (pickupEvidence != null && pickupEvidence.length() > 256)
                    throw new IllegalArgumentException("resident_bridge_effect_invalid");
                String measured = session.reconcileChestLeg(id, leg, recordSlot);
                if (measured != null) {
                    immediate("measured_success", measured);
                    return;
                }
                var receipt = session.moveChestLeg(id, leg, session.custodyRevision(), pickupEvidence);
                immediate("measured_success", receipt.evidence(recordSlot));
            }
            case "repair_gap" -> {
                requireFields(value, Set.of("kind", "step"));
                immediate("measured_success", session.repairStep(id, value.get("step").getAsString()));
            }
            case "native_place" -> {
                boolean hasExpectedBlock = value.has("expected_block");
                requireFields(value, hasExpectedBlock ? Set.of("kind", "target", "item", "expected_block")
                    : Set.of("kind", "target", "item"));
                JsonObject target = value.getAsJsonObject("target");
                requireFields(target, Set.of("x", "y", "z"));
                BlockPos position = new BlockPos(target.get("x").getAsInt(),
                    target.get("y").getAsInt(), target.get("z").getAsInt());
                Item item = item(value.get("item").getAsString());
                var before = session.observedBlock(position,
                    hasExpectedBlock ? exactKey(value.get("expected_block").getAsString()) : null);
                int slot = session.companionSlotFor(item, 1);
                var result = session.place(id, slot, item, position, before, session.custodyRevision());
                immediate(result.applied() && result.blockMatchesAfter()
                    ? "measured_success" :
                    "placement_outcome_uncertain".equals(result.outcome())
                        ? "uncertain" : "measured_rejection",
                    "native:placement:" + position.getX() + ":" +
                    position.getY() + ":" + position.getZ() + ":" +
                    result.outcome() + ":" + result.countBefore() + ":" +
                    result.countAfter());
            }
            case "craft" -> {
                requireFields(value, Set.of("kind", "recipe", "output", "grid", "table"));
                ResourceLocation recipe = value.get("recipe").isJsonNull()
                    ? null : exactKey(value.get("recipe").getAsString());
                ResourceLocation output = exactKey(value.get("output").getAsString());
                BlockPos table = null;
                if (!value.get("table").isJsonNull()) {
                    JsonObject position = value.getAsJsonObject("table");
                    requireFields(position, Set.of("x", "y", "z"));
                    table = new BlockPos(position.get("x").getAsInt(),
                        position.get("y").getAsInt(), position.get("z").getAsInt());
                }
                var receipt = craft(id, value, recipe, output, table);
                if (!receipt.atomic() || !receipt.operation().startsWith("craft:") ||
                    recipe != null && !receipt.operation().equals("craft:" + recipe) ||
                    receipt.sourceDelta() >= 0 || receipt.destinationDelta() <= 0 ||
                    !receipt.itemIdentity().startsWith(output + "@"))
                    throw new IllegalStateException("resident_craft_receipt_mismatch");
                immediate("measured_success", "native:craft:" + output + ":" +
                    receipt.destinationDelta() + ":" + receipt.revisionAfter() + ":" +
                    receipt.stateHashAfter());
            }
            case "equip" -> {
                boolean replacing = value.has("expected_equipped");
                requireFields(value, replacing
                    ? Set.of("kind", "slot", "item", "equipment", "expected_equipped")
                    : Set.of("kind", "slot", "item", "equipment"));
                String equipment = value.get("equipment").getAsString();
                if (!Set.of("mainhand", "offhand", "head", "chest", "legs", "feet").contains(equipment))
                    throw new IllegalArgumentException("resident_equip_slot_invalid");
                String itemId = value.get("item").getAsString();
                var expected = replacing ? equippedItem(value.getAsJsonObject("expected_equipped")) : null;
                var receipt = session.equip(id, value.get("slot").getAsInt(),
                    item(itemId), EquipmentSlot.byName(equipment), expected);
                if (!receipt.atomic() || !receipt.operation().equals("equip") ||
                    receipt.sourceDelta() != -1 || receipt.destinationDelta() != 1 ||
                    !receipt.itemIdentity().startsWith(itemId + "@"))
                    throw new IllegalStateException("resident_equip_receipt_mismatch");
                immediate("measured_success", "native:equip:" + equipment + ":" + itemId +
                    ":" + receipt.revisionAfter() + ":" + receipt.stateHashAfter() +
                    (replacing ? ":swapped" : ""));
            }
            case "mine" -> {
                requireFields(value, Set.of("kind", "target", "block", "tool"));
                JsonObject position = value.getAsJsonObject("target");
                requireFields(position, Set.of("x", "y", "z"));
                var target = new BlockPos(position.get("x").getAsInt(), position.get("y").getAsInt(),
                    position.get("z").getAsInt());
                var block = BuiltInRegistries.BLOCK.getOptional(exactKey(value.get("block").getAsString()))
                    .orElseThrow(() -> new IllegalArgumentException("resident_block_unknown"));
                Item tool = value.get("tool").isJsonNull() ? null : item(value.get("tool").getAsString());
                session.beginMining(id, target, block, tool);
            }
            default -> throw new IllegalArgumentException(
                "resident_bridge_native_effect_not_ready");
          }
        } catch (IllegalStateException blocked) {
            String reason = blocked.getMessage();
            if ("chest_transfer".equals(kind) && "resident_chest_receipt_not_current".equals(reason)) {
                immediate("uncertain", "native:chest:receipt_not_current");
                return;
            }
            if ("chest_transfer".equals(kind) && Set.of(
                "resident_chest_survival_required", "resident_chest_phase_invalid",
                "resident_chest_counts_changed", "resident_chest_identity_changed",
                "resident_chest_pickup_evidence_invalid",
                "resident_chest_inaccessible", "resident_chest_not_loaded",
                "resident_chest_inventory_unavailable", "resident_chest_out_of_reach",
                "resident_chest_no_counted_stack", "resident_chest_source_stack_changed",
                "resident_chest_destination_full", "resident_chest_slots_changed").contains(reason)) {
                immediate("measured_rejection", "native:blocked:" + reason);
                return;
            }
            if ("approach_probe".equals(kind)) {
                immediate("measured_rejection", "native:blocked:resident_approach_unavailable");
                return;
            }
            if (!Set.of("resident_approach_changed", "resident_approach_unavailable",
                "resident_owner_kit_insufficient",
                "resident_material_handoff_not_current",
                "resident_companion_kit_insufficient",
                "resident_owner_inventory_full", "resident_equip_item_changed",
                "resident_equip_slot_mismatch",
                "resident_placement_chunk_unloaded", "resident_placement_target_changed").contains(reason))
                throw blocked;
            immediate("measured_rejection", "native:blocked:" + reason);
        } catch (CompanionInventoryCustody.CustodyException blocked) {
            if (!("craft".equals(kind) || "equip".equals(kind)) ||
                !Set.of("craft_ingredient_missing", "craft_ingredients_do_not_match",
                    "craft_recipe_unavailable", "craft_recipe_requires_table",
                    "craft_table_unavailable", "craft_output_mismatch",
                    "companion_inventory_full", "equipment_slot_occupied",
                    "equipment_item_changed", "equipment_item_bound",
                    "equipment_replacement_requires_single_item", "equipment_postcondition_failed",
                    "equipment_slot_denied", "equip_source_empty").contains(blocked.code()))
                throw blocked;
            immediate("measured_rejection", custodyRejectionEvidence(blocked));
        }
    }

    static String custodyRejectionEvidence(CompanionInventoryCustody.CustodyException blocked) {
        String evidence = "native:blocked:" + blocked.code();
        if (blocked.recipeRequirements() == null) return evidence;
        String requirements = evidence + ";" + blocked.recipeRequirements();
        // The provider's 500-character event includes a timestamp and disposition.
        return requirements.length() <= 440 ? requirements : evidence;
    }

    private static CompanionInventoryCustody.EquippedItem equippedItem(JsonObject expected) {
        requireFields(expected, Set.of("item", "damage"));
        if (!expected.get("damage").isJsonPrimitive() || !expected.getAsJsonPrimitive("damage").isNumber())
            throw new IllegalArgumentException("resident_equipment_expectation_invalid");
        try {
            return new CompanionInventoryCustody.EquippedItem(item(expected.get("item").getAsString()),
                expected.get("damage").getAsBigDecimal().intValueExact());
        } catch (ArithmeticException invalid) {
            throw new IllegalArgumentException("resident_equipment_expectation_invalid");
        }
    }

    private CompanionInventoryCustody.Receipt craft(String id, JsonObject value,
        ResourceLocation recipe, ResourceLocation output, BlockPos table) {
        if (recipe == null) {
            if (!value.get("grid").isJsonNull())
                throw new IllegalArgumentException("craft_grid_size_invalid");
            return session.craftOutput(id, output, table);
        }
        var grid = value.getAsJsonArray("grid");
        if (grid == null || grid.size() != (table == null ? 4 : 9))
            throw new IllegalArgumentException("craft_grid_size_invalid");
        var slots = new ArrayList<Integer>(grid.size());
        for (var cell : grid) slots.add(cell.getAsInt());
        return session.craft(id, recipe, output, slots, table);
    }

    private static Item item(String id) {
        return BuiltInRegistries.ITEM.getOptional(exactKey(id)).orElseThrow(() ->
            new IllegalArgumentException("resident_item_unknown"));
    }

    private static ResourceLocation exactKey(String id) {
        ResourceLocation key = ResourceLocation.tryParse(id);
        if (key == null || !id.equals(key.toString()))
            throw new IllegalArgumentException("resident_item_invalid");
        return key;
    }

    private void immediate(String outcome, String evidence) {
        pendingOutcome = outcome;
        pendingEvidence = evidence;
    }

    private void settleMovement(CompanionFollowController.Snapshot result) {
        boolean validLeaseProgress = !"navigate".equals(pendingKind) &&
            "lease_expired".equals(result.outcome()) && result.ticksActive() > 0 &&
            ("stay".equals(pendingKind) ||
                result.firstMotionTick() != null ||
                result.minimumDistance() != null &&
                    result.minimumDistance() <=
                        CompanionFollowController.RESIDENT_PROFILE.stopDistance());
        // A measured obstruction or defensive interruption can admit a reviewed recovery.
        // An actual manual override still stops normal progression.
        String evidenceOutcome = "navigate".equals(pendingKind) && Set.of(
            "resident_actor_status_unavailable", "resident_interrupted_for_defense",
            "companion_obstruction_replan_required", "resident_approach_changed").contains(result.reason())
                ? result.reason() : result.outcome();
        BlockPos position = session.actorPosition();
        settle("completed".equals(result.outcome()) || validLeaseProgress
            ? "measured_success" : "measured_rejection",
            "native:movement:" + result.observedAtTick() + ":" +
            position.getX() + ":" + position.getY() + ":" +
            position.getZ() + ":" + evidenceOutcome + session.forkTiming(pendingEffectId),
            session.forkMotion(pendingEffectId, result.observedAtTick()));
    }

    private void settle(String outcome, String evidence) {
        settle(outcome, evidence, null);
    }

    private void settle(String outcome, String evidence, String forkMotion) {
        requireThread();
        settling = true;
        long requestGeneration = generation;
        JsonObject receipt = new JsonObject();
        receipt.addProperty("effect_id", pendingEffectId);
        receipt.addProperty("outcome", outcome);
        receipt.addProperty("evidence_ref", evidence);
        // A completed shared walk can be followed by a fresh route probe.
        // Only an acknowledged scheduling hint advances the usual poll.
        boolean checkFork = session.scope().chestPlan() != null && "measured_success".equals(outcome)
            && (("approach_probe".equals(pendingKind) && evidence != null && evidence.startsWith("native:approach:v2:"))
                || ("navigate".equals(pendingKind) && forkMotion != null));
        var builder = HttpRequest.newBuilder(settleEndpoint);
        if (checkFork) builder.header("X-Helix-Fork-Poll", "1");
        if (forkMotion != null) builder.header("X-Helix-Fork-Motion", forkMotion);
        HttpRequest request = builder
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
                    if (error != null || reply == null) {
                        if ("approach_probe".equals(pendingKind)) {
                            // Only a read was performed. It needs no write
                            // reconciliation, even if its acknowledgement was lost.
                            clearPendingEffect();
                            session.holdWork("resident_approach_probe_ack_lost");
                            LOGGER.info("Resident route probe acknowledgement lost; polling will continue");
                            return;
                        }
                        boolean chestReceipt = "chest_transfer".equals(pendingKind);
                        if ((chestReceipt || "native_place".equals(pendingKind) || "repair_gap".equals(pendingKind))
                            && "measured_success".equals(pendingOutcome)) {
                            // The mailbox acknowledges identical measured receipts. Do not
                            // poll for another effect or run this effect again during the retry.
                            long now = System.nanoTime();
                            if (receiptDeadlineNanos == 0) {
                                receiptDeadlineNanos = now + Duration.ofSeconds(24).toNanos();
                                session.holdWork(chestReceipt ? "resident_chest_receipt_pending"
                                    : "resident_placement_receipt_pending");
                            }
                            receiptRetryNanos = now + Duration.ofSeconds(1).toNanos();
                        } else close();
                        return;
                    }
                    if (reply.status() != 200) { close(); return; }
                    try {
                        JsonObject ack = JsonParser.parseString(reply.body())
                            .getAsJsonObject();
                        if (!ack.keySet().equals(Set.of("ok")) ||
                            !ack.get("ok").getAsBoolean())
                            throw new IllegalArgumentException();
                        holdAfterReceipt(session, pendingKind, outcome);
                        clearPendingEffect();
                        // Only advance the next ordinary authenticated poll.
                        // Its current actor, lease, geometry and Stop checks still apply.
                        if (checkFork && reply.forkPoll()) nextPollTick = 0;
                    } catch (RuntimeException invalid) { close(); }
                }));
        } catch (RuntimeException unavailable) { close(); }
    }

    static void holdAfterReceipt(CompanionResidentNativeSession session, String kind, String outcome) {
        if ("command_lease".equals(kind)) return;
        if ("approach_probe".equals(kind) && "measured_success".equals(outcome))
            session.holdAfterApproachProbe();
        else session.holdWork("resident_effect_settled");
    }

    private void clearPendingEffect() {
        pendingEffectId = null;
        pendingKind = null;
        pendingOutcome = null;
        pendingEvidence = null;
        receiptDeadlineNanos = 0;
        receiptRetryNanos = 0;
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
            return new Reply(response.statusCode(), new String(bytes, StandardCharsets.UTF_8),
                response.headers().allValues("X-Helix-Fork-Poll").equals(java.util.List.of("1")));
        } catch (IOException unavailable) {
            throw new IllegalStateException("resident_bridge_reply_unavailable",
                unavailable);
        }
    }
    private record Reply(int status, String body, boolean forkPoll) {}

    private void requireThread() {
        if (!server.isSameThread())
            throw new IllegalStateException("resident_bridge_wrong_thread");
    }

    private void applyDefenseChoice(JsonObject reply) {
        if (!reply.has("defense_choice")) return;
        JsonObject choice = reply.getAsJsonObject("defense_choice");
        requireFields(choice, Set.of("decision_id", "choice"));
        if (!choice.get("decision_id").getAsString().matches("[a-f0-9-]{36}") ||
                !Set.of("hold_position", "engage", "fall_back").contains(choice.get("choice").getAsString()))
            throw new IllegalArgumentException("resident_defense_choice_invalid");
        session.chooseDefenseTactic(choice);
    }

    boolean retireIfClosed(CompanionResidentNativeHost host) {
        requireThread();
        if (!closed) return false;
        host.detachClosedBridge(server, session);
        return true;
    }

    @Override public void close() {
        if (storage != null) storage.close();
        requireThread();
        if (closed) return;
        closed = true;
        generation++;
        session.hold("resident_bridge_closed");
        client.shutdownNow();
    }
}
