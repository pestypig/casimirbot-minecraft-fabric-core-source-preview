package com.casimirbot.helixcompanion.spike;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import net.minecraft.core.BlockPos;

/** Checks the EXE's one-use loopback claim before any Fabric session is
 * installed. Expected facts must come from the authenticated owner installer
 * and the live server-thread owner/actor/world check, never from this response.
 * This parser does not install authority or start a companion. */
final class CompanionLocalClaimAdmission {
    private static final Set<String> ROOT_FIELDS =
        Set.of("ok", "grant", "bridge_credential");
    private static final Set<String> GRANT_FIELDS = Set.of(
        "schema", "grant_id", "native_owner_grant_id", "codex_task_id",
        "objective_id", "companion_id", "incarnation_id", "owner_player_ref",
        "world_id", "source_binding_id", "center", "maximum_radius_blocks",
        "protected_box", "maximum_placements", "allowed_item",
        "responses_budget_usd", "issued_at", "expires_at",
        "owner_review_id", "player_release_codex_id",
        "player_release_responses_id", "command_lane_enabled",
        "mining_enabled", "crafting_enabled", "player_control_enabled",
        "force_load_enabled");
    private static final Set<String> BLOCK_FIELDS = Set.of("x", "y", "z");
    private static final Set<String> BOX_FIELDS = Set.of("min", "max");

    /** roomId and sourceId come from the current signed source admission;
     * sourceId is the sensor source ID, not the source binding ID. The UUID
     * comes from the connected ServerPlayer on the server thread. */
    record Expected(
        String grantId, String nativeOwnerGrantId, String taskId,
        String objectiveId, String companionId, String incarnationId,
        String ownerPlayerRef, String worldId, String sourceBindingId,
        String roomId, String sourceId, UUID authenticatedOwnerId,
        String reviewId, BlockPos center, BlockPos protectedMin,
        BlockPos protectedMax, int radius, int maximumPlacements,
        String codexReleaseId, String responsesReleaseId,
        long responsesBudgetCeilingMicros, long nowMs
    ) {}

    /** The credential stays local. Never log or serialize this object. */
    static final class Admitted {
        private final String bridgeCredential;
        private final long expiresAtMs;

        private Admitted(String bridgeCredential, long expiresAtMs) {
            this.bridgeCredential = bridgeCredential;
            this.expiresAtMs = expiresAtMs;
        }

        String bridgeCredential() { return bridgeCredential; }
        long expiresAtMs() { return expiresAtMs; }
        @Override public String toString() {
            return "CompanionLocalClaimAdmission.Admitted[redacted]";
        }
    }

    static Admitted admit(CompanionLocalBridgeClient.Response response,
        Expected expected) {
        try {
            Objects.requireNonNull(response);
            Objects.requireNonNull(expected);
            if (response.statusCode() != 200 ||
                expected.nowMs() < 0 || expected.radius() < 1 ||
                expected.radius() > 16 || expected.maximumPlacements() < 1 ||
                expected.maximumPlacements() > 128 ||
                expected.responsesBudgetCeilingMicros() < 1 ||
                expected.responsesBudgetCeilingMicros() > 10_000_000 ||
                expected.center() == null || expected.protectedMin() == null ||
                expected.protectedMax() == null ||
                !CompanionObservedPlayerRef.matches(expected.ownerPlayerRef(),
                    expected.roomId(), expected.sourceId(),
                    expected.worldId(), expected.authenticatedOwnerId()))
                throw new IllegalArgumentException();
            JsonObject root = object(JsonParser.parseString(response.body()),
                ROOT_FIELDS);
            if (!bool(root, "ok")) throw new IllegalArgumentException();
            String credential = text(root, "bridge_credential");
            if (!credential.matches(
                "^helix_companion_bridge_[A-Za-z0-9_-]{43,232}$"))
                throw new IllegalArgumentException();
            JsonObject grant = object(root.get("grant"), GRANT_FIELDS);
            same(grant, "schema", "helix.companion_child.grant.v1");
            same(grant, "grant_id", expected.grantId());
            same(grant, "native_owner_grant_id",
                expected.nativeOwnerGrantId());
            same(grant, "codex_task_id", expected.taskId());
            same(grant, "objective_id", expected.objectiveId());
            same(grant, "companion_id", expected.companionId());
            same(grant, "incarnation_id", expected.incarnationId());
            same(grant, "owner_player_ref", expected.ownerPlayerRef());
            same(grant, "world_id", expected.worldId());
            same(grant, "source_binding_id", expected.sourceBindingId());
            same(grant, "owner_review_id", expected.reviewId());
            same(grant, "allowed_item", "minecraft:cobblestone");
            if (!block(grant.get("center")).equals(expected.center()) ||
                integer(grant, "maximum_radius_blocks") != expected.radius() ||
                integer(grant, "maximum_placements") !=
                    expected.maximumPlacements())
                throw new IllegalArgumentException();
            JsonObject box = object(grant.get("protected_box"), BOX_FIELDS);
            if (!block(box.get("min")).equals(expected.protectedMin()) ||
                !block(box.get("max")).equals(expected.protectedMax()))
                throw new IllegalArgumentException();
            for (String key : Set.of("command_lane_enabled", "mining_enabled",
                "crafting_enabled", "player_control_enabled",
                "force_load_enabled"))
                if (bool(grant, key)) throw new IllegalArgumentException();
            same(grant, "player_release_codex_id",
                expected.codexReleaseId());
            same(grant, "player_release_responses_id",
                expected.responsesReleaseId());
            if (expected.codexReleaseId().equals(
                expected.responsesReleaseId()))
                throw new IllegalArgumentException();
            BigDecimal budget = number(grant, "responses_budget_usd");
            if (budget.signum() <= 0 ||
                budget.multiply(BigDecimal.valueOf(1_000_000))
                    .compareTo(BigDecimal.valueOf(
                        expected.responsesBudgetCeilingMicros())) > 0)
                throw new IllegalArgumentException();
            long issued = Instant.parse(text(grant, "issued_at"))
                .toEpochMilli();
            long expires = Instant.parse(text(grant, "expires_at"))
                .toEpochMilli();
            if (issued > expected.nowMs() || expires <= expected.nowMs() ||
                expires <= issued || expires - issued > 3_600_000)
                throw new IllegalArgumentException();
            return new Admitted(credential, expires);
        } catch (RuntimeException rejected) {
            // No response body, bearer, or claim code enters a diagnostic.
            throw new IllegalArgumentException(
                "companion_claim_grant_invalid");
        }
    }

    private static JsonObject object(JsonElement value, Set<String> fields) {
        if (value == null || !value.isJsonObject() ||
            !value.getAsJsonObject().keySet().equals(fields))
            throw new IllegalArgumentException();
        return value.getAsJsonObject();
    }

    private static String text(JsonObject object, String key) {
        JsonPrimitive primitive = primitive(object.get(key));
        if (!primitive.isString()) throw new IllegalArgumentException();
        String value = primitive.getAsString();
        if (value.isBlank() || value.length() > 256)
            throw new IllegalArgumentException();
        return value;
    }

    private static void same(JsonObject object, String key, String expected) {
        if (expected == null || !text(object, key).equals(expected))
            throw new IllegalArgumentException();
    }

    private static boolean bool(JsonObject object, String key) {
        JsonPrimitive primitive = primitive(object.get(key));
        if (!primitive.isBoolean()) throw new IllegalArgumentException();
        return primitive.getAsBoolean();
    }

    private static BigDecimal number(JsonObject object, String key) {
        JsonPrimitive primitive = primitive(object.get(key));
        if (!primitive.isNumber()) throw new IllegalArgumentException();
        return primitive.getAsBigDecimal();
    }

    private static int integer(JsonObject object, String key) {
        return number(object, key).intValueExact();
    }

    private static BlockPos block(JsonElement element) {
        JsonObject value = object(element, BLOCK_FIELDS);
        return new BlockPos(integer(value, "x"), integer(value, "y"),
            integer(value, "z"));
    }

    private static JsonPrimitive primitive(JsonElement value) {
        if (value == null || !value.isJsonPrimitive())
            throw new IllegalArgumentException();
        return value.getAsJsonPrimitive();
    }
}
