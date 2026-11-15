package com.casimirbot.helixsensor.fabric;

import com.casimirbot.helixsensor.pairing.ConnectorPairingClient;

/**
 * Checks the method that carries the exact integrated-world folder before a
 * one-time pairing inbox is consumed. Another mod can embed an older copy of
 * the connector core under the same Fabric mod ID and version.
 */
final class FabricConnectorCoreCompatibility {
    private FabricConnectorCoreCompatibility() {}

    static boolean supportsWorldBoundPairing() {
        return supportsWorldBoundPairing(ConnectorPairingClient.class);
    }

    static boolean supportsWorldBoundPairing(Class<?> pairingClientClass) {
        try {
            pairingClientClass.getMethod(
                "redeem",
                String.class,
                String.class,
                String.class,
                String.class,
                String.class,
                String.class
            );
            return true;
        } catch (NoSuchMethodException | SecurityException error) {
            return false;
        }
    }
}
