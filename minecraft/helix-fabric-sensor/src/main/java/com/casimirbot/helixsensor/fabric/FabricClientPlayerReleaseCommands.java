package com.casimirbot.helixsensor.fabric;

import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.argument;
import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.literal;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import java.security.GeneralSecurityException;
import java.time.Instant;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

/**
 * This command is handled by the player's own client, not by the server
 * dispatcher. It still only makes a pending source request; it cannot grant
 * a player release or replace the later account-linked signature proof.
 */
final class FabricClientPlayerReleaseCommands {
    private static final FabricClientPlayerReleaseConsentState CONSENT =
        new FabricClientPlayerReleaseConsentState();
    private FabricClientPlayerReleaseCommands() {}

    static void register() {
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) ->
            dispatcher.register(
                literal("helixshare-client")
                    .then(literal("allow")
                        .then(allowAudience("voice", "gpt_live"))
                        .then(allowAudience("codex", "paired_codex"))
                        .then(allowAudience("responses", "responses")))
                    .then(literal("off")
                        .then(literal("voice").executes(context ->
                            send("gpt_live", false, 0)))
                        .then(literal("codex").executes(context ->
                            send("paired_codex", false, 0)))
                        .then(literal("responses").executes(context ->
                            send("responses", false, 0))))
                    .then(literal("confirm").executes(context -> confirm()))
                    .then(literal("sound-status").executes(context -> {
                        Minecraft client = Minecraft.getInstance();
                        if (client.player == null) return 0;
                        client.player.displayClientMessage(Component.literal(
                            HelixFabricClientPerceptionMod.soundDiagnostics()), false);
                        return 1;
                    }))
            )
        );
    }

    private static com.mojang.brigadier.builder.LiteralArgumentBuilder<
        net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource>
        allowAudience(String label, String audience) {
        return literal(label)
            .then(argument("hours", IntegerArgumentType.integer(1, 24))
                .executes(context -> send(audience, true,
                    IntegerArgumentType.getInteger(context, "hours"))));
    }

    private static int send(String audience, boolean allow, int hours) {
        Minecraft client = Minecraft.getInstance();
        // A local off command cancels any pending signature even when the
        // source channel cannot currently carry the remote revocation.
        if (!allow) CONSENT.clear();
        if (client.player == null ||
            !ClientPlayNetworking.canSend(ClientPlayerReleaseRequestPayload.TYPE)) {
            if (client.player != null) client.player.displayClientMessage(
                Component.literal(allow
                    ? "The Helix Fabric source is unavailable here."
                    : "Local confirmation was canceled, but the source is " +
                      "unavailable. Existing hosted sharing may remain " +
                      "active until revocation is delivered or it expires."),
                false
            );
            return 0;
        }
        if (allow) CONSENT.requested(audience, Instant.now());
        ClientPlayNetworking.send(new ClientPlayerReleaseRequestPayload(
            audience, allow, hours
        ));
        client.player.displayClientMessage(Component.literal(allow
            ? "Client sharing request sent. Player details stay private until separate confirmation."
            : "Client sharing-off request sent."), false);
        return 1;
    }

    static void clear() {
        CONSENT.clear();
    }

    static void receiveChallenge(ClientPlayerReleaseChallengePayload challenge) {
        Minecraft client = Minecraft.getInstance();
        if (client.player == null) return;
        if (!CONSENT.received(challenge, client.player.getUUID(),
            Instant.now())) {
            client.player.displayClientMessage(Component.literal(
                "A player challenge did not match this current request or " +
                "has expired. Details remain private."), false);
            return;
        }
        var fields = challenge.fields();
        String audience = "gpt_live".equals(fields.audience())
            ? "GPT Live" : "responses".equals(fields.audience())
                ? "Responses AI" : "paired Codex";
        client.player.displayClientMessage(Component.literal(
            "Helix player sharing awaits YOUR confirmation for " + audience +
            ". Room: " + fields.roomId() + ". World: " + fields.worldId() +
            ". Until: " + Instant.ofEpochMilli(fields.expiresAtMs()) +
            ". Type /helixshare-client confirm to approve this exact request, " +
            "or /helixshare-client off " +
            ("gpt_live".equals(fields.audience()) ? "voice" :
                "responses".equals(fields.audience()) ? "responses" : "codex") +
            " to decline."), false);
    }

    private static int confirm() {
        Minecraft client = Minecraft.getInstance();
        if (client.player == null) return 0;
        var confirmingPlayer = client.player;
        var playerId = client.player.getUUID();
        ClientPlayerReleaseChallengePayload challenge =
            CONSENT.takeForConfirmation(playerId, Instant.now());
        long confirmationRevision = CONSENT.revision();
        if (challenge == null || !ClientPlayNetworking.canSend(
            ClientPlayerReleaseProofPayload.TYPE)) {
            client.player.displayClientMessage(Component.literal(
                "No current exact player challenge is ready. Details remain private."
            ), false);
            return 0;
        }
        client.player.displayClientMessage(Component.literal(
            "Checking your Minecraft profile key for this one confirmation..."
        ), false);
        client.getProfileKeyPairManager().prepareKeyPair()
            .whenComplete((optionalPair, error) -> client.execute(() -> {
                if (client.player == null ||
                    client.player != confirmingPlayer ||
                    !CONSENT.isRevision(confirmationRevision) ||
                    !playerId.equals(client.player.getUUID()) ||
                    error != null || optionalPair == null ||
                    optionalPair.isEmpty() ||
                    !ClientPlayNetworking.canSend(
                        ClientPlayerReleaseProofPayload.TYPE) ||
                    Instant.now().toEpochMilli() >=
                        challenge.challengeExpiresAtMs()) {
                    if (client.player != null) client.player.displayClientMessage(
                        Component.literal("Player confirmation could not be signed. " +
                            "Details remain private."), false);
                    return;
                }
                try {
                    var signed = MinecraftProfilePlayerReleaseSigner.sign(
                        challenge.fields(), playerId, optionalPair.get(),
                        Instant.now()
                    );
                    ClientPlayNetworking.send(new ClientPlayerReleaseProofPayload(
                        challenge.fields(), signed.certificateExpiresAtMs(),
                        signed.playerPublicKeySpkiDerBase64(),
                        signed.certificateSignatureBase64(),
                        signed.playerSignatureBase64Url()
                    ));
                    client.player.displayClientMessage(Component.literal(
                        "Your exact proof was sent for hosted verification. " +
                        "Sharing stays private until it is accepted."
                    ), false);
                } catch (GeneralSecurityException | IllegalArgumentException ex) {
                    client.player.displayClientMessage(Component.literal(
                        "Your Minecraft profile key could not sign this request. " +
                        "Details remain private."
                    ), false);
                }
            }));
        return 1;
    }
}
