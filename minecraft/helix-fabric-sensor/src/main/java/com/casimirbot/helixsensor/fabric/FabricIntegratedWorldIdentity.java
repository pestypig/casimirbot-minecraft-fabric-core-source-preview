package com.casimirbot.helixsensor.fabric;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.HexFormat;
import java.util.Locale;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;

/** The selected integrated save is compared to the running server on every start. */
final class FabricIntegratedWorldIdentity {
    private static final String LEGACY_PREFIX = "minecraft:integrated-sha256:";
    private static final String PATH_PREFIX = "minecraft:integrated-path-sha256:";

    private FabricIntegratedWorldIdentity() {}

    static String observedFolder(MinecraftServer server) {
        return server.getWorldPath(LevelResource.ROOT)
            .toAbsolutePath().normalize().getFileName().toString();
    }

    static boolean matchesReviewedWorld(String worldId, MinecraftServer server) {
        if (worldId.startsWith(PATH_PREFIX)) {
            return worldId.equals(worldIdForPath(server.getWorldPath(LevelResource.ROOT)
                .toAbsolutePath().normalize().toString()));
        }
        return !worldId.startsWith(LEGACY_PREFIX) ||
            worldId.equals(worldIdForFolder(observedFolder(server)));
    }

    static String worldIdForPath(String worldDirectory) {
        String canonical = Normalizer.normalize(
            worldDirectory.replace('\\', '/').replaceFirst("/+$", "")
                .toLowerCase(Locale.ROOT),
            Normalizer.Form.NFC
        );
        try {
            return PATH_PREFIX + sha256(canonical);
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 is unavailable", error);
        }
    }

    static String worldIdForFolder(String folder) {
        try {
            return LEGACY_PREFIX + sha256(
                Normalizer.normalize(folder, Normalizer.Form.NFC));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 is unavailable", error);
        }
    }

    private static String sha256(String value) throws NoSuchAlgorithmException {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(
            value.getBytes(StandardCharsets.UTF_8));
        return HexFormat.of().formatHex(digest);
    }
}
