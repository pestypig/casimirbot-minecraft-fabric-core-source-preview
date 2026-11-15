package com.casimirbot.helixcompanion.spike;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.BlockPos;

/** Strict, inert decoding of one EXE mailbox delivery. Parsing never installs
 * an actor or executes an effect; the server-thread registry must independently
 * check its installed native grant and current world before acting. */
sealed interface CompanionLocalDelivery {
    record Idle() implements CompanionLocalDelivery {}
    record Stop(String missionId) implements CompanionLocalDelivery {}
    record PlacementPrestate(String worldId, String sourceBindingId,
        BlockPos target, String blockBefore, int evidenceRevision,
        long observedAtMs) {}
    record Effect(String effectId, String kind, BlockPos target,
        int taskGeneration, int dependencyRevision, int evidenceRevision,
        Instant evidenceObservedAt, PlacementPrestate placementPrestate)
        implements CompanionLocalDelivery {}
    record Verified(CompanionLocalDelivery delivery,
        CompanionNativeBridgePort.CurrentFacts preflight) {}

    /** The dedicated loopback poll carries the EXE's current owner/source
     * check. A stop intentionally has no preflight so it can overtake a
     * revoked or stale session. Effects and idle lease heartbeats require it. */
    static Verified decodeVerified(CompanionLocalBridgeClient.Response response,
        Map<String, String> expectedIdentity, long nowMs) {
        if (response == null || !response.success() || nowMs < 0)
            throw new IllegalArgumentException("companion_delivery_http_rejected");
        JsonObject envelope;
        try { envelope = JsonParser.parseString(response.body()).getAsJsonObject(); }
        catch (RuntimeException error) {
            throw new IllegalArgumentException("companion_delivery_invalid", error);
        }
        fields(envelope, Set.of("ok", "delivery", "preflight"));
        JsonObject legacy = new JsonObject();
        legacy.add("ok", envelope.get("ok"));
        legacy.add("delivery", envelope.get("delivery"));
        CompanionLocalDelivery delivery = decode(
            new CompanionLocalBridgeClient.Response(response.statusCode(),
                legacy.toString()), expectedIdentity);
        JsonElement raw = envelope.get("preflight");
        if (delivery instanceof Stop) {
            if (raw == null || !raw.isJsonNull())
                throw new IllegalArgumentException("companion_stop_preflight_invalid");
            return new Verified(delivery, null);
        }
        JsonObject current = object(raw);
        boolean kitOnly = current.has("kit_collection");
        fields(current, kitOnly
            ? Set.of("active", "kit_collection", "manual_override",
                "task_generation", "dependency_revision", "evidence_revision",
                "observed_at_ms")
            : Set.of("active", "manual_override", "task_generation",
                "dependency_revision", "evidence_revision", "observed_at_ms"));
        boolean active = bool(current, "active");
        if (bool(current, "manual_override") ||
            (kitOnly && (!bool(current, "kit_collection") || active ||
                !(delivery instanceof Idle) ||
                integer(current, "task_generation", false) != 0 ||
                integer(current, "dependency_revision", false) != 0 ||
                integer(current, "evidence_revision", false) != 0)) ||
            (!kitOnly && !active))
            throw new IllegalArgumentException("companion_preflight_inactive");
        long observedAtMs = longInteger(current, "observed_at_ms");
        if (observedAtMs > nowMs || nowMs - observedAtMs > 2_000)
            throw new IllegalArgumentException("companion_preflight_stale");
        if (delivery instanceof Effect effect &&
            effect.placementPrestate() != null &&
            (effect.placementPrestate().evidenceRevision() >
                integer(current, "evidence_revision", false) ||
             effect.placementPrestate().observedAtMs() > observedAtMs))
            throw new IllegalArgumentException(
                "companion_placement_preflight_changed");
        return new Verified(delivery,
            new CompanionNativeBridgePort.CurrentFacts(active, kitOnly, false,
                integer(current, "task_generation", false),
                integer(current, "dependency_revision", false),
                integer(current, "evidence_revision", false),
                observedAtMs));
    }

    Set<String> IDENTITY_FIELDS = Set.of("grant_id", "native_owner_grant_id",
        "codex_task_id", "objective_id", "owner_review_id", "world_id",
        "source_binding_id", "companion_id", "incarnation_id");
    Set<String> DEPENDENCY_FIELDS = Set.of("grant_id", "codex_task_id",
        "objective_id", "companion_id", "incarnation_id", "world_id",
        "source_binding_id", "task_generation", "dependency_revision",
        "evidence_revision", "evidence_observed_at");

    static CompanionLocalDelivery decode(CompanionLocalBridgeClient.Response response,
        Map<String, String> expectedIdentity) {
        if (response == null || !response.success())
            throw new IllegalArgumentException("companion_delivery_http_rejected");
        if (expectedIdentity == null || !expectedIdentity.keySet().equals(IDENTITY_FIELDS) ||
            expectedIdentity.values().stream().anyMatch(value ->
                value == null || value.isBlank()))
            throw new IllegalArgumentException("companion_delivery_identity_invalid");
        JsonObject envelope;
        try { envelope = JsonParser.parseString(response.body()).getAsJsonObject(); }
        catch (RuntimeException error) {
            throw new IllegalArgumentException("companion_delivery_invalid", error);
        }
        fields(envelope, Set.of("ok", "delivery"));
        if (!envelope.get("ok").isJsonPrimitive() ||
            !envelope.get("ok").getAsJsonPrimitive().isBoolean() ||
            !envelope.get("ok").getAsBoolean())
            throw new IllegalArgumentException("companion_delivery_invalid");
        JsonElement raw = envelope.get("delivery");
        if (raw.isJsonNull()) return new Idle();
        JsonObject delivery = object(raw);
        String kind = string(delivery, "kind");
        if ("stop".equals(kind)) {
            fields(delivery, Set.of("kind", "mission_id", "identity"));
            requireIdentity(object(delivery.get("identity")), expectedIdentity);
            return new Stop(identifier(delivery, "mission_id"));
        }
        if (!"effect".equals(kind))
            throw new IllegalArgumentException("companion_delivery_kind_denied");
        fields(delivery, Set.of("kind", "effect_id", "effect", "expected",
            "identity", "placement_prestate"));
        requireIdentity(object(delivery.get("identity")), expectedIdentity);
        String effectId = identifier(delivery, "effect_id");
        JsonObject effect = object(delivery.get("effect"));
        String effectKind = string(effect, "kind");
        if ("navigate".equals(effectKind))
            fields(effect, Set.of("kind", "target"));
        else if ("place_block".equals(effectKind)) {
            fields(effect, Set.of("kind", "target", "item"));
            if (!"minecraft:cobblestone".equals(string(effect, "item")))
                throw new IllegalArgumentException("companion_delivery_item_denied");
        } else throw new IllegalArgumentException("companion_delivery_effect_denied");
        JsonObject target = object(effect.get("target"));
        fields(target, Set.of("x", "y", "z"));
        BlockPos pos = new BlockPos(integer(target, "x", true),
            integer(target, "y", true), integer(target, "z", true));
        JsonObject expected = object(delivery.get("expected"));
        fields(expected, DEPENDENCY_FIELDS);
        for (String key : Set.of("grant_id", "codex_task_id", "objective_id",
            "companion_id", "incarnation_id", "world_id", "source_binding_id"))
            if (!expectedIdentity.get(key).equals(string(expected, key)))
                throw new IllegalArgumentException("companion_delivery_dependency_mismatch");
        Instant observed;
        try { observed = Instant.parse(string(expected, "evidence_observed_at")); }
        catch (DateTimeParseException error) {
            throw new IllegalArgumentException("companion_delivery_time_invalid", error);
        }
        PlacementPrestate placementPrestate = null;
        JsonElement rawPrestate = delivery.get("placement_prestate");
        if ("navigate".equals(effectKind)) {
            if (rawPrestate == null || !rawPrestate.isJsonNull())
                throw new IllegalArgumentException(
                    "companion_navigation_prestate_invalid");
        } else {
            JsonObject prestate = object(rawPrestate);
            fields(prestate, Set.of("world_id", "source_binding_id",
                "target", "block_before", "evidence_revision",
                "observed_at_ms"));
            JsonObject prestateTarget = object(prestate.get("target"));
            fields(prestateTarget, Set.of("x", "y", "z"));
            BlockPos measuredTarget = new BlockPos(
                integer(prestateTarget, "x", true),
                integer(prestateTarget, "y", true),
                integer(prestateTarget, "z", true));
            int measuredRevision = integer(prestate,
                "evidence_revision", false);
            long measuredAtMs = longInteger(prestate, "observed_at_ms");
            if (!expectedIdentity.get("world_id").equals(
                    string(prestate, "world_id")) ||
                !expectedIdentity.get("source_binding_id").equals(
                    string(prestate, "source_binding_id")) ||
                !pos.equals(measuredTarget) ||
                !"minecraft:air".equals(string(prestate, "block_before")) ||
                measuredRevision < integer(expected,
                    "evidence_revision", false) ||
                measuredAtMs < observed.toEpochMilli())
                throw new IllegalArgumentException(
                    "companion_placement_prestate_invalid");
            placementPrestate = new PlacementPrestate(
                string(prestate, "world_id"),
                string(prestate, "source_binding_id"), measuredTarget,
                "minecraft:air", measuredRevision, measuredAtMs);
        }
        return new Effect(effectId, effectKind, pos,
            integer(expected, "task_generation", false),
            integer(expected, "dependency_revision", false),
            integer(expected, "evidence_revision", false), observed,
            placementPrestate);
    }

    private static void requireIdentity(JsonObject actual,
        Map<String, String> expected) {
        fields(actual, IDENTITY_FIELDS);
        for (String key : IDENTITY_FIELDS)
            if (!expected.get(key).equals(string(actual, key)))
                throw new IllegalArgumentException("companion_delivery_identity_mismatch");
    }

    private static JsonObject object(JsonElement value) {
        if (value == null || !value.isJsonObject())
            throw new IllegalArgumentException("companion_delivery_invalid");
        return value.getAsJsonObject();
    }

    private static void fields(JsonObject value, Set<String> names) {
        if (!value.keySet().equals(names))
            throw new IllegalArgumentException("companion_delivery_fields_invalid");
    }

    private static String string(JsonObject value, String name) {
        JsonElement field = value.get(name);
        if (field == null || !field.isJsonPrimitive() ||
            !field.getAsJsonPrimitive().isString())
            throw new IllegalArgumentException("companion_delivery_invalid");
        String text = field.getAsString();
        if (text.isBlank() || text.length() > 256)
            throw new IllegalArgumentException("companion_delivery_invalid");
        return text;
    }

    private static String identifier(JsonObject value, String name) {
        String text = string(value, name);
        if (!text.matches("^[A-Za-z0-9][A-Za-z0-9:._/-]{0,255}$"))
            throw new IllegalArgumentException("companion_delivery_id_invalid");
        return text;
    }

    private static int integer(JsonObject value, String name, boolean signed) {
        JsonElement field = value.get(name);
        if (field == null || !field.isJsonPrimitive() ||
            !field.getAsJsonPrimitive().isNumber())
            throw new IllegalArgumentException("companion_delivery_invalid");
        String text = field.getAsString();
        if (!text.matches(signed ? "^-?(0|[1-9][0-9]*)$" :
            "^(0|[1-9][0-9]*)$"))
            throw new IllegalArgumentException("companion_delivery_integer_invalid");
        try { return Integer.parseInt(text); }
        catch (NumberFormatException error) {
            throw new IllegalArgumentException("companion_delivery_integer_invalid", error);
        }
    }

    private static boolean bool(JsonObject value, String name) {
        JsonElement field = value.get(name);
        if (field == null || !field.isJsonPrimitive() ||
            !field.getAsJsonPrimitive().isBoolean())
            throw new IllegalArgumentException("companion_delivery_boolean_invalid");
        return field.getAsBoolean();
    }

    private static long longInteger(JsonObject value, String name) {
        JsonElement field = value.get(name);
        if (field == null || !field.isJsonPrimitive() ||
            !field.getAsJsonPrimitive().isNumber() ||
            !field.getAsString().matches("^(0|[1-9][0-9]*)$"))
            throw new IllegalArgumentException("companion_delivery_time_invalid");
        try { return Long.parseLong(field.getAsString()); }
        catch (NumberFormatException error) {
            throw new IllegalArgumentException("companion_delivery_time_invalid", error);
        }
    }
}
