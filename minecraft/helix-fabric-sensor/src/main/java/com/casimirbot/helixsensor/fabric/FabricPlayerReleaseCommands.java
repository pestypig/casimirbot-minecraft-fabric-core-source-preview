package com.casimirbot.helixsensor.fabric;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;

/**
 * Player-owned observation sharing. This tree is separate from the
 * operator-only /helix connector controls and cannot name another player.
 * The server-side CommandSourceStack supplies the player UUID at execution.
 */
final class FabricPlayerReleaseCommands {
    private FabricPlayerReleaseCommands() {}

    static void register(HelixFabricSensorMod controller) {
        CommandRegistrationCallback.EVENT.register(
            (dispatcher, registryAccess, environment) ->
                dispatcher.register(
                    Commands.literal("helixshare")
                        .requires(FabricPlayerReleaseCommands::isPlayerCommandOutsideAgentDispatch)
                        .then(Commands.literal("allow")
                            .then(allowAudience(controller, "voice", "gpt_live"))
                            .then(allowAudience(controller, "codex", "paired_codex"))
                            .then(allowAudience(controller, "responses", "responses"))
                            .then(Commands.literal("all")
                                .then(Commands.argument("hours",
                                    IntegerArgumentType.integer(1, 24))
                                    .executes(context -> {
                                        int hours = IntegerArgumentType.getInteger(
                                            context, "hours");
                                        request(controller, context.getSource(),
                                            "gpt_live", true, hours);
                                        request(controller, context.getSource(),
                                            "paired_codex", true, hours);
                                        request(controller, context.getSource(),
                                            "responses", true, hours);
                                        return 1;
                                    }))))
                        .then(Commands.literal("off")
                            .then(offAudience(controller, "voice", "gpt_live"))
                            .then(offAudience(controller, "codex", "paired_codex"))
                            .then(offAudience(controller, "responses", "responses"))
                            .then(Commands.literal("all").executes(context -> {
                                request(controller, context.getSource(),
                                    "gpt_live", false, 0);
                                request(controller, context.getSource(),
                                    "paired_codex", false, 0);
                                request(controller, context.getSource(),
                                    "responses", false, 0);
                                return 1;
                            })))
                )
        );
    }

    // The runtime executor marks its entire parse/dispatch, including nested
    // /execute and function calls, as agent-originated. A Minecraft operator
    // can still impersonate a player with /execute; this is not a consent proof.
    static boolean isPlayerCommandOutsideAgentDispatch(CommandSourceStack source) {
        return source.getEntity() instanceof ServerPlayer
            && !FabricCommandExecutor.isAgentCommandDispatch();
    }

    private static com.mojang.brigadier.builder.LiteralArgumentBuilder<CommandSourceStack>
        allowAudience(HelixFabricSensorMod controller, String label,
            String audience) {
        return Commands.literal(label)
            .then(Commands.argument("hours", IntegerArgumentType.integer(1, 24))
                .executes(context -> {
                    request(controller, context.getSource(), audience, true,
                        IntegerArgumentType.getInteger(context, "hours"));
                    return 1;
                }));
    }

    private static com.mojang.brigadier.builder.LiteralArgumentBuilder<CommandSourceStack>
        offAudience(HelixFabricSensorMod controller, String label,
            String audience) {
        return Commands.literal(label).executes(context -> {
            request(controller, context.getSource(), audience, false, 0);
            return 1;
        });
    }

    private static void request(HelixFabricSensorMod controller,
        CommandSourceStack source, String audience, boolean allow, int hours) {
        source.sendSuccess(() -> Component.literal(
            "Recording a Helix observation sharing request for " + audience + "..."
        ), false);
        controller.playerReleaseAsync(source, audience, allow, hours);
    }
}
