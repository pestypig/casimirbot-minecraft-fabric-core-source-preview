package com.casimirbot.helixsensor.fabric;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.casimirbot.helixsensor.HelixJson;
import com.casimirbot.helixsensor.HelixHttpClient;
import com.casimirbot.helixsensor.HelixSensorConfig;
import com.casimirbot.helixsensor.manifest.EnvironmentSourceManifestFactory;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

final class FabricManifestContractTest {
    @Test
    void terminalStatusKeepsTheFixedIngressCodeWithoutItsMessage() {
        assertEquals(
            "terminal_room_source_binding_revoked",
            FabricConnectorRuntime.terminalDiagnosticCode(
                "room_source_binding_revoked: private route detail [request=opaque]"
            )
        );
        assertEquals(
            "terminal_unrecognized",
            FabricConnectorRuntime.terminalDiagnosticCode("Bearer private-value")
        );
        assertEquals(
            "terminal_unknown",
            FabricConnectorRuntime.terminalDiagnosticCode(null)
        );
    }

    @Test
    void terminalRouteStatusExposesOnlyFixedRouteHttpStatusAndCode() {
        var response = new HelixHttpClient.IngressResponse(
            403, "private bearer and response body", "opaque", 1L,
            "invalid_ingress_receipt", "private detail", false, false,
            false, true
        );
        assertEquals(
            "terminal_heartbeat_http_403_invalid_ingress_receipt_non_json",
            FabricConnectorRuntime.terminalRouteDiagnosticCode(
                "heartbeat", response
            )
        );
        assertEquals(
            "terminal_route_unknown",
            FabricConnectorRuntime.terminalRouteDiagnosticCode(
                "Bearer private-value", response
            )
        );
    }

    @Test
    void terminalBodyCategoryNeverEchoesTheResponse() {
        assertEquals("empty", FabricConnectorRuntime.terminalBodyCategory(""));
        assertEquals("html_other", FabricConnectorRuntime.terminalBodyCategory(
            "<html>private bearer value</html>"));
        assertEquals("html_replit", FabricConnectorRuntime.terminalBodyCategory(
            "<!doctype html><title>Replit access denied</title>"));
        assertEquals("html_cloudflare", FabricConnectorRuntime.terminalBodyCategory(
            "<html>Cloudflare request blocked private bearer</html>"));
        assertEquals("json_csrf_required",
            FabricConnectorRuntime.terminalBodyCategory(
                "{\"error\":\"csrf_required\",\"secret\":\"private bearer\"}"));
        assertEquals("json_other", FabricConnectorRuntime.terminalBodyCategory(
            "{\"error\":\"private bearer\"}"));
    }

    @Test
    void advertisesExactlyTheImplementedReadOnlyProbeSet() {
        HelixSensorConfig config = FabricSensorConfigLoader.disabledDefaults();
        Map<String, Object> manifest = EnvironmentSourceManifestFactory.build(
            config,
            FabricConnectorRuntime.ADAPTER_VERSION,
            Instant.now().toString(),
            List.of("spatial_region", "companion_poststate", "companion_region",
                "registry_fact", "recipe_fact")
        );

        assertEquals(
            List.of(
                "actor_status",
                "nearby_entities",
                "reachability",
                "line_of_sight",
                "crop_state",
                "hazard_check",
                "inventory_check",
                "local_map_summary",
                "perception_snapshot",
                "spatial_region",
                "companion_poststate",
                "companion_region",
                "registry_fact",
                "recipe_fact"
            ),
            manifest.get("supported_probe_types")
        );
        assertEquals(14, ((List<?>) manifest.get("supported_probe_types")).size());
        Map<String, Object> execution = HelixJson.asObject(
            manifest.get("execution_policy")
        );
        assertFalse((Boolean) execution.get("may_execute_live_actions"));
        assertTrue((Boolean) execution.get("may_perform_read_only_probes"));
    }

    @Test
    void loadsACommonServerEntrypointAndAnOptionalClientPerceptionEntrypoint()
        throws Exception {
        try (
            InputStream input = getClass()
                .getClassLoader()
                .getResourceAsStream("fabric.mod.json")
        ) {
            assertTrue(input != null);
            Map<String, Object> metadata = HelixJson.asObject(
                HelixJson.parse(
                    new String(input.readAllBytes(), StandardCharsets.UTF_8)
                )
            );
            assertEquals("*", metadata.get("environment"));
            Map<String, Object> entrypoints = HelixJson.asObject(
                metadata.get("entrypoints")
            );
            assertTrue(entrypoints.containsKey("main"));
            assertTrue(entrypoints.containsKey("client"));
        }
    }

    @Test
    void clientMixinPackageDoesNotContainFabricEntrypoints() throws Exception {
        try (
            InputStream mod = getClass().getClassLoader()
                .getResourceAsStream("fabric.mod.json");
            InputStream mixins = getClass().getClassLoader()
                .getResourceAsStream("helix-fabric-sensor.client.mixins.json")
        ) {
            assertTrue(mod != null);
            assertTrue(mixins != null);
            Map<String, Object> metadata = HelixJson.asObject(
                HelixJson.parse(new String(mod.readAllBytes(), StandardCharsets.UTF_8))
            );
            Map<String, Object> config = HelixJson.asObject(
                HelixJson.parse(new String(mixins.readAllBytes(), StandardCharsets.UTF_8))
            );
            String mixinPackage = (String) config.get("package");
            Map<String, Object> entrypoints = HelixJson.asObject(
                metadata.get("entrypoints")
            );
            for (Object names : entrypoints.values()) {
                for (Object name : (List<?>) names)
                    assertFalse(((String) name).startsWith(mixinPackage + "."));
            }
            String mixinClass = mixinPackage + "." +
                ((List<?>) config.get("client")).get(0);
            assertTrue(getClass().getClassLoader().getResource(
                mixinClass.replace('.', '/') + ".class"
            ) != null);
        }
    }
}
