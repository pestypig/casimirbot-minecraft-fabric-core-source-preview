package com.casimirbot.helixsensor.fabric;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** Typed, bounded envelope built only from the server's player UUID. */
final class FabricPlayerReleaseIntent {
    private FabricPlayerReleaseIntent() {}

    static Map<String, Object> build(
        String roomId,
        String sourceId,
        String worldId,
        String domainAdapter,
        UUID playerId,
        String audience,
        boolean allow,
        int durationHours,
        Instant now,
        String origin
    ) {
        if (!"minecraft.fabric_mod.v1".equals(domainAdapter) ||
            playerId == null || now == null ||
            !("gpt_live".equals(audience) ||
              "paired_codex".equals(audience) ||
              "responses".equals(audience) ||
              ("all".equals(audience) && !allow &&
               "server_disconnect".equals(origin))) ||
            !("player_command".equals(origin) ||
              "client_packet".equals(origin) ||
              "server_disconnect".equals(origin)) ||
            ("server_disconnect".equals(origin) && allow) ||
            (allow && (durationHours < 1 || durationHours > 24)) ||
            (!allow && durationHours != 0)) {
            throw new IllegalArgumentException(
                "Invalid exact-player release command."
            );
        }
        Map<String, Object> intent = new LinkedHashMap<>();
        intent.put("schema", "helix.minecraft_player_release_intent.v1");
        intent.put("room_id", roomId);
        intent.put("source_id", sourceId);
        intent.put("world_id", worldId);
        intent.put("domain_adapter", domainAdapter);
        intent.put("stable_actor_id", playerId.toString());
        intent.put("command_origin", origin);
        intent.put("decision", allow ? "allow" : "revoke");
        intent.put("audience", audience);
        if (allow) intent.put("duration_seconds", durationHours * 3_600);
        intent.put("occurred_at", now.toString());
        return Map.copyOf(intent);
    }
}
