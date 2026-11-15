package com.casimirbot.helixsensor.fabric;

import java.lang.reflect.Method;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import net.minecraft.server.MinecraftServer;

/** The companion mod is optional for ordinary room commands. A request
 * explicitly marked as a resident program must, however, find its exact
 * live native session on the server thread immediately before dispatch. */
final class FabricResidentCommandGuard {
    private static final String PREFIX = "resident_program:";
    private static final Pattern SESSION_ID = Pattern.compile(
        "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"
    );

    private FabricResidentCommandGuard() {}

    static Optional<String> residentSessionId(Map<String, Object> request) {
        Object raw = request.get("provider_execution_id");
        if (!(raw instanceof String providerExecutionId))
            throw new IllegalArgumentException("command_provider_execution_invalid");
        if (!providerExecutionId.startsWith(PREFIX)) return Optional.empty();
        String sessionId = providerExecutionId.substring(PREFIX.length());
        if (!SESSION_ID.matcher(sessionId).matches() ||
            !"world_build".equals(request.get("requested_category")) ||
            !"world_mutation".equals(request.get("expected_effect")))
            throw new IllegalArgumentException("resident_command_request_invalid");
        return Optional.of(sessionId);
    }

    static boolean allows(MinecraftServer server, Map<String, Object> request,
        String commandText) {
        if (server == null || !server.isSameThread()) return false;
        final Optional<String> resident;
        try { resident = residentSessionId(request); }
        catch (IllegalArgumentException invalid) { return false; }
        if (resident.isEmpty()) return true;
        try {
            Class<?> companion = Class.forName(
                "com.casimirbot.helixcompanion.spike.HelixCompanionSpikeMod"
            );
            Method admits = companion.getMethod("admitsResidentCommand",
                MinecraftServer.class, String.class, String.class,
                String.class);
            return Boolean.TRUE.equals(admits.invoke(null, server, resident.get(),
                request.get("world_id"), commandText));
        } catch (ReflectiveOperationException | LinkageError |
                 SecurityException failure) {
            return false;
        }
    }
}
