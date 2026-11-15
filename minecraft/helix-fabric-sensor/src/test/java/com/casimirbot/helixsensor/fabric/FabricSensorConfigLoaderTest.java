package com.casimirbot.helixsensor.fabric;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.casimirbot.helixsensor.HelixSensorConfig;
import com.casimirbot.helixsensor.pairing.ConnectorPairingClient;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

final class FabricSensorConfigLoaderTest {
    @Test
    void createsDisabledReadOnlyFabricDefaults() {
        HelixSensorConfig config = FabricSensorConfigLoader.disabledDefaults();

        assertFalse(config.enabled());
        assertFalse(config.executionEnabled());
        assertTrue(config.readOnlyProbesEnabled());
        assertEquals(
            HelixSensorConfig.DEFAULT_HEARTBEAT_INTERVAL_TICKS,
            config.heartbeatIntervalTicks()
        );
        assertTrue(config.domainAdapter().equals("minecraft.fabric_mod.v1"));
        assertFalse(config.sendOnlyChangedSections());
        assertFalse(config.sensorUploadsAllowed());
        assertEquals(
            false,
            FabricSensorConfigLoader.disabledCommandTemplate().get(
                "command_execution_enabled"
            )
        );
        assertFalse(
            FabricSensorConfigLoader.disabledCommandTemplate().containsKey(
                "bearer_token"
            )
        );
    }

    @Test
    void sourceOnlyPairingCannotCarryAnOlderCommandCredential() {
        Map<String, Object> sourceOnly =
            FabricSensorConfigLoader.commandConfigForPairedSource(Map.of());
        assertEquals(false, sourceOnly.get("command_execution_enabled"));
        assertFalse(sourceOnly.containsKey("bearer_token"));

        Map<String, Object> pairedCommand = new LinkedHashMap<>(
            Map.of(
                "command_execution_enabled", true,
                "bearer_token", "test-only-credential"
            )
        );
        Map<String, Object> retained =
            FabricSensorConfigLoader.commandConfigForPairedSource(pairedCommand);
        assertEquals("test-only-credential", retained.get("bearer_token"));
        assertNotSame(pairedCommand, retained);
    }

    @Test
    void localRepairUsesTheConfiguredPairingEndpoint() {
        Map<String, Object> config = new LinkedHashMap<>(
            FabricSensorConfigLoader.defaultTemplate()
        );
        config.put(
            "pairing_endpoint",
            "http://127.0.0.1:64969/api/environment-connectors/v1/pairing/redeem"
        );

        assertEquals(
            "http://127.0.0.1:64969/api/environment-connectors/v1/pairing/redeem",
            FabricSensorConfigLoader.pairingEndpointFromMap(config)
        );
    }

    @Test
    void admitsOnlyBoundLoopbackOrHttpsConfiguration() {
        Map<String, Object> loopback = new LinkedHashMap<>(
            FabricSensorConfigLoader.defaultTemplate()
        );
        loopback.put("enabled", true);
        loopback.put(
            "endpoint",
            "http://127.0.0.1:1522/api/room-ingress/v1/bindings/binding:test"
        );
        loopback.put("bearer_token", "room-source-test-credential");
        assertTrue(FabricSensorConfigLoader.fromMap(loopback).sensorUploadsAllowed());

        loopback.put("endpoint", "http://example.com/ingress");
        assertFalse(FabricSensorConfigLoader.fromMap(loopback).sensorUploadsAllowed());

        loopback.put("endpoint", "https://example.com/ingress");
        loopback.put("execution_enabled", true);
        assertFalse(FabricSensorConfigLoader.fromMap(loopback).sensorUploadsAllowed());
    }

    private static ConnectorPairingClient.PairedSourceConfig paired(
        String endpoint, String room, String source,
        Map<String, Object> command, boolean commandOnly
    ) {
        return new ConnectorPairingClient.PairedSourceConfig(
            endpoint, "http://127.0.0.1:64969/pair", "test-token",
            source, room, "world:one", "minecraft.fabric_mod.v1",
            command, Map.of(), Map.of(), commandOnly, false, false
        );
    }

    @Test
    void localPairingPreservesHostedFeedAndKeepsCommandsOnMatchingSource() {
        Map<String, Object> root = new LinkedHashMap<>(
            FabricSensorConfigLoader.defaultTemplate());
        root.put("enabled", true);
        root.put("endpoint", "https://casimirbot.com/source");
        root.put("source_id", "source:hosted");
        root.put("room_id", "room:hosted");
        root.put("world_id", "world:one");
        FabricSensorConfigLoader.applyPairedSource(root, paired(
            "http://127.0.0.1:64969/source", "room:local",
            "source:local", Map.of(), false));
        assertEquals("source:hosted", root.get("source_id"));
        assertEquals("https://casimirbot.com/source", root.get("endpoint"));
        Map<String, Object> local =
            (Map<String, Object>) root.get("local_source");
        assertEquals("source:local", local.get("source_id"));
        assertEquals("room:local", local.get("room_id"));
        Map<String, Object> command = Map.of(
            "room_id", "room:local", "source_id", "source:local",
            "world_id", "world:one", "command_execution_enabled", true);
        FabricSensorConfigLoader.applyPairedSource(root, paired(
            "", "room:local", "source:local", command, true));
        assertEquals(command, ((Map<?, ?>) root.get("local_source"))
            .get("command"));
        assertEquals(false, ((Map<?, ?>) root.get("command"))
            .get("command_execution_enabled"));
        assertThrows(IllegalArgumentException.class, () ->
            FabricSensorConfigLoader.applyPairedSource(root, paired(
                "", "room:other", "source:other", command, true)));
    }

    @Test
    void hostedPairingPreservesAnExistingSameWorldLoopbackSource() {
        Map<String, Object> root = new LinkedHashMap<>(
            FabricSensorConfigLoader.defaultTemplate());
        root.put("enabled", true);
        root.put("endpoint", "http://127.0.0.1:64969/source");
        root.put("source_id", "source:local");
        root.put("room_id", "room:local");
        root.put("world_id", "world:one");
        FabricSensorConfigLoader.applyPairedSource(root, paired(
            "https://casimirbot.com/source", "room:hosted",
            "source:hosted", Map.of(), false));
        assertEquals("source:hosted", root.get("source_id"));
        assertEquals("source:local", ((Map<?, ?>)
            root.get("local_source")).get("source_id"));
        FabricSensorConfigLoader.applyPairedSource(root,
            new ConnectorPairingClient.PairedSourceConfig(
                "https://casimirbot.com/other", "https://casimirbot.com/pair",
                "test-token", "source:new", "room:new", "world:other",
                "minecraft.fabric_mod.v1", Map.of(), Map.of(), Map.of(),
                false, false, false));
        assertFalse(root.containsKey("local_source"));
    }
}
