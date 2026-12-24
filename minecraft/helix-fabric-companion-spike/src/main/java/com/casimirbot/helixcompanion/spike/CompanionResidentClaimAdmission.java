package com.casimirbot.helixcompanion.spike;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import net.minecraft.core.BlockPos;

/** Admits a consumed local claim only for the actor and reviewed resident
 * hour that were current before the request. The response cannot widen the
 * protected box or capabilities, or select a different player or world. */
final class CompanionResidentClaimAdmission {
    private static final Set<String> RESPONSE_FIELDS = Set.of("ok", "scope",
        "bridge_credential");
    private static final Set<String> SCOPE_FIELDS = Set.of("session_id",
        "review_id", "world_id", "world_name", "dimension_id",
        "companion_id", "incarnation_id", "owner_uuid", "actor_uuid",
        "hosted_room_ref", "local_room_ref", "source_id",
        "owner_player_ref",
        "protected_box", "capabilities", "expires_at");
    private static final Set<String> BOX_FIELDS = Set.of("min", "max");
    private static final Set<String> POSITION_FIELDS = Set.of("x", "y", "z");

    record Admitted(String bridgeCredential, long expiresAtMs) {}

    private CompanionResidentClaimAdmission() {}

    static Admitted admit(String body, CompanionResidentInstallInbox.Ticket ticket,
        CompanionResidentPreparedActorRegistry.Snapshot actor,
        CompanionResidentPreparedActorRegistry.Reviewed reviewed,
        long nowMs) {
        if (body == null || body.length() > 16_384 || ticket == null ||
            actor == null || reviewed == null ||
            !ticket.expected().equals(actor.ticketExpected()) ||
            !actor.sessionId().equals(reviewed.sessionId()) ||
            !actor.reviewId().equals(reviewed.reviewId()) ||
            !actor.ownerId().equals(reviewed.ownerId()) ||
            nowMs >= ticket.expiresAtMs() ||
            nowMs >= reviewed.expiresAtMs())
            throw new IllegalArgumentException("resident_claim_identity_invalid");
        try {
            JsonObject response = JsonParser.parseString(body).getAsJsonObject();
            if (!response.keySet().equals(RESPONSE_FIELDS) ||
                !response.get("ok").getAsBoolean())
                throw new IllegalArgumentException("resident_claim_invalid");
            String credential = string(response, "bridge_credential");
            if (!credential.matches(
                "^helix_companion_resident_bridge_[A-Za-z0-9_-]{43}$"))
                throw new IllegalArgumentException("resident_claim_invalid");
            JsonObject scope = response.getAsJsonObject("scope");
            Set<String> scopeFields = scope == null ? new HashSet<>() : new HashSet<>(scope.keySet());
            scopeFields.remove("chest_transfer");
            scopeFields.remove("storage_search");
            scopeFields.remove("guard");
            if (scope == null || !scopeFields.equals(SCOPE_FIELDS) ||
                !reviewed.sessionId().equals(string(scope, "session_id")) ||
                !reviewed.reviewId().equals(string(scope, "review_id")) ||
                !reviewed.worldId().equals(string(scope, "world_id")) ||
                !reviewed.worldName().equals(string(scope, "world_name")) ||
                !reviewed.dimensionId().equals(string(scope, "dimension_id")) ||
                !reviewed.companionId().equals(string(scope, "companion_id")) ||
                !reviewed.incarnationId().equals(string(scope, "incarnation_id")) ||
                !reviewed.hostedRoomId().equals(
                    string(scope, "hosted_room_ref")) ||
                !reviewed.localRoomId().equals(
                    string(scope, "local_room_ref")) ||
                !reviewed.sourceId().equals(
                    string(scope, "source_id")) ||
                !reviewed.ownerPlayerRef().equals(
                    string(scope, "owner_player_ref")) ||
                !reviewed.ownerId().equals(UUID.fromString(
                    string(scope, "owner_uuid"))) ||
                !actor.actorId().equals(UUID.fromString(
                    string(scope, "actor_uuid"))))
                throw new IllegalArgumentException("resident_claim_identity_invalid");
            JsonObject box = scope.getAsJsonObject("protected_box");
            if (box == null || !box.keySet().equals(BOX_FIELDS) ||
                !reviewed.protectedMin().equals(position(box, "min")) ||
                !reviewed.protectedMax().equals(position(box, "max")))
                throw new IllegalArgumentException("resident_claim_box_changed");
            JsonArray array = scope.getAsJsonArray("capabilities");
            if (array == null || array.size() != reviewed.capabilities().size())
                throw new IllegalArgumentException("resident_claim_capabilities_changed");
            Set<String> capabilities = new HashSet<>();
            array.forEach(item -> capabilities.add(item.getAsString()));
            if (!capabilities.equals(reviewed.capabilities()))
                throw new IllegalArgumentException("resident_claim_capabilities_changed");
            if (!Objects.equals(reviewed.chestPlan(),
                CompanionResidentChestTransfer.readReviewedPlan(scope, capabilities)))
                throw new IllegalArgumentException("resident_claim_chest_plan_changed");
            if (!Objects.equals(reviewed.guard(), CompanionResidentGuardPlan.readReviewed(scope, capabilities)))
                throw new IllegalArgumentException("resident_claim_guard_plan_changed");
            if (!Objects.equals(reviewed.storageSearch(), CompanionResidentStorageSearch.read(scope)))
                throw new IllegalArgumentException("resident_claim_storage_search_changed");
            long expiresAt = java.time.Instant.parse(
                string(scope, "expires_at")).toEpochMilli();
            if (expiresAt != reviewed.expiresAtMs() || expiresAt <= nowMs ||
                expiresAt > nowMs + 3_600_000)
                throw new IllegalArgumentException("resident_claim_expiry_changed");
            return new Admitted(credential, expiresAt);
        } catch (RuntimeException rejected) {
            throw new IllegalArgumentException("resident_claim_invalid", rejected);
        }
    }

    private static BlockPos position(JsonObject parent, String field) {
        JsonObject object = parent.getAsJsonObject(field);
        if (object == null || !object.keySet().equals(POSITION_FIELDS))
            throw new IllegalArgumentException("resident_claim_box_changed");
        return new BlockPos(object.get("x").getAsInt(),
            object.get("y").getAsInt(), object.get("z").getAsInt());
    }

    private static String string(JsonObject object, String field) {
        if (!object.has(field) || !object.get(field).isJsonPrimitive() ||
            !object.getAsJsonPrimitive(field).isString())
            throw new IllegalArgumentException("resident_claim_invalid");
        String value = object.get(field).getAsString();
        if (value.isBlank() || value.length() > 256)
            throw new IllegalArgumentException("resident_claim_invalid");
        return value;
    }
}
