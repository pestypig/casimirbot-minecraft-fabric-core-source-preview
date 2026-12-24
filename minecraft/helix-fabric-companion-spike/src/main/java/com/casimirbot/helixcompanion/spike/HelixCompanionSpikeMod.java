package com.casimirbot.helixcompanion.spike;

import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.object.builder.v1.entity.FabricDefaultAttributeRegistry;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.network.chat.Component;
import net.minecraft.commands.Commands;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.MobCategory;

public final class HelixCompanionSpikeMod implements ModInitializer {
    private static int chatCommand(ServerPlayer player,String text,boolean ask){
        if (SpikeGameChat.command(player,ask?"ask "+text:text)) return 1;
        return storageCommand(player,text);
    }
    private static int storageCommand(ServerPlayer player, String text) {
        if (RESIDENT_INSTALL.submitStoragePlay(player, text)) return 1;
        player.sendSystemMessage(Component.literal("Spike · Open a private CasimirBot Agent chat and choose Link /spike for this world. No reviewed play session is available."));
        return 0;
    }

    public static final String MOD_ID = "helix_fabric_companion_spike";
    public static final net.minecraft.server.level.TicketType PRESENCE_TICKET =
        net.minecraft.core.Registry.register(BuiltInRegistries.TICKET_TYPE,
            ResourceLocation.fromNamespaceAndPath(MOD_ID, "companion_presence"),
            new net.minecraft.server.level.TicketType(0, false,
                net.minecraft.server.level.TicketType.TicketUse.LOADING_AND_SIMULATION));
    public static final EntityType<SpikeCompanionEntity> SPIKE_COMPANION = registerCompanion();
    private static final CompanionNativeSessionRegistry NATIVE_SESSIONS =
        new CompanionNativeSessionRegistry();
    private static final CompanionResidentNativeHost RESIDENT_SESSIONS =
        new CompanionResidentNativeHost();
    private static final CompanionResidentPreparedActorRegistry
        RESIDENT_PREPARED_ACTORS =
            new CompanionResidentPreparedActorRegistry();
    private static final CompanionResidentNativeInstallService
        RESIDENT_INSTALL = new CompanionResidentNativeInstallService(
            RESIDENT_PREPARED_ACTORS, RESIDENT_SESSIONS);
    private static final CompanionResidentActorPreparationPump
        RESIDENT_ACTOR_PREPARATION = new CompanionResidentActorPreparationPump(
            RESIDENT_PREPARED_ACTORS, RESIDENT_INSTALL);
    private static final CompanionPreparedActorRegistry PREPARED_ACTORS =
        new CompanionPreparedActorRegistry();
    private static final CompanionActorPreparationPump ACTOR_PREPARATION =
        new CompanionActorPreparationPump(PREPARED_ACTORS);
    private static final CompanionNativeInstallService NATIVE_INSTALL =
        new CompanionNativeInstallService(PREPARED_ACTORS, NATIVE_SESSIONS);

    static CompanionNativeSessionRegistry nativeSessions() {
        return NATIVE_SESSIONS;
    }

    static CompanionResidentNativeHost residentSessions() {
        return RESIDENT_SESSIONS;
    }

    /** Optional cross-mod check for resident command requests only. The
     * command sensor calls this on the Minecraft server thread immediately
     * before dispatch and fails closed if this mod or session is absent. */
    public static boolean admitsResidentCommand(MinecraftServer server,
        String sessionId, String worldId, String commandText) {
        return RESIDENT_SESSIONS.admitsCommandBuild(server, sessionId,
            worldId, commandText);
    }

    static SpikeCompanionEntity crimsonDefenseTarget(Mob hunter) {
        return crimsonDefenseTarget(hunter, false);
    }

    static SpikeCompanionEntity crimsonDefenseTarget(Mob hunter, boolean tracking) {
        return hunter.level() instanceof ServerLevel level
            ? RESIDENT_SESSIONS.crimsonDefenseTarget(level.getServer(), hunter, tracking) : null;
    }

    static CompanionResidentPreparedActorRegistry residentPreparedActors() {
        return RESIDENT_PREPARED_ACTORS;
    }

    static CompanionPreparedActorRegistry preparedActors() {
        return PREPARED_ACTORS;
    }

    private static EntityType<SpikeCompanionEntity> registerCompanion() {
        ResourceLocation id = ResourceLocation.fromNamespaceAndPath(MOD_ID, "companion");
        ResourceKey<EntityType<?>> key = ResourceKey.create(Registries.ENTITY_TYPE, id);
        EntityType<SpikeCompanionEntity> type = EntityType.Builder
            .of(SpikeCompanionEntity::new, MobCategory.CREATURE)
            .sized(0.6F, 1.8F)
            .clientTrackingRange(10)
            .build(key);
        return net.minecraft.core.Registry.register(BuiltInRegistries.ENTITY_TYPE, key, type);
    }

    @Override
    public void onInitialize() {
        SpikeParty.register();
        SpikeInvitation.register();
        FabricDefaultAttributeRegistry.register(
            SPIKE_COMPANION,
            SpikeCompanionEntity.createCompanionAttributes()
        );
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
            dispatcher.register(Commands.literal("spike-chest-route-preview")
                .requires(source -> source.getEntity() instanceof ServerPlayer owner &&
                    source.getServer().isSingleplayerOwner(owner.getGameProfile()))
                .executes(context -> {
                    var source = context.getSource();
                    var owner = source.getPlayerOrException();
                    try {
                        String preview = RESIDENT_SESSIONS.previewChestApproachForOwner(owner);
                        source.sendSuccess(() -> Component.literal(preview), false);
                        return 1;
                    } catch (IllegalStateException unavailable) {
                        source.sendFailure(Component.literal("Route preview requires a current held Spike chest review."));
                        return 0;
                    }
                })));
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
            dispatcher.register(Commands.literal("spike-collect")
                .requires(source -> source.getEntity() instanceof ServerPlayer owner &&
                    source.getServer().isSingleplayerOwner(owner.getGameProfile()))
                .executes(context -> SpikeGameChat.collect(context.getSource().getPlayerOrException()))));
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
            dispatcher.register(Commands.literal("spike")
                .requires(source -> source.getEntity() instanceof ServerPlayer owner &&
                    source.getServer().isSingleplayerOwner(owner.getGameProfile()))
                .executes(context -> chatCommand(context.getSource().getPlayerOrException(), "status",false))
                .then(Commands.literal("invite").executes(context ->
                    SpikeGameChat.invite(context.getSource().getPlayerOrException())))
                .then(Commands.literal("ask").then(Commands.argument("message", StringArgumentType.greedyString())
                    .executes(context -> chatCommand(context.getSource().getPlayerOrException(),
                        StringArgumentType.getString(context, "message"),true))))
                .then(Commands.literal("storage").then(Commands.argument("message", StringArgumentType.greedyString())
                    .executes(context -> storageCommand(context.getSource().getPlayerOrException(),
                        StringArgumentType.getString(context, "message")))))
                .then(Commands.literal("discover").then(Commands.argument("goal", StringArgumentType.greedyString())
                    .executes(context -> SpikeStorageDiscovery.capture(context.getSource().getPlayerOrException(),
                        StringArgumentType.getString(context, "goal")))))
                .then(Commands.literal("repair")
                    .then(Commands.literal("gap").executes(context ->
                        SpikeRepairSurvey.markGap(context.getSource().getPlayerOrException())))
                    .then(Commands.literal("doorway").executes(context ->
                        SpikeRepairSurvey.reviewDoor(context.getSource().getPlayerOrException()))))
                .then(Commands.literal("plan").then(Commands.argument("goal", StringArgumentType.greedyString())
                    .executes(context -> SpikeWorldPlan.capture(context.getSource().getPlayerOrException(),
                        StringArgumentType.getString(context, "goal")))))
                .then(Commands.argument("request", StringArgumentType.greedyString())
                    .executes(context -> chatCommand(context.getSource().getPlayerOrException(),
                        StringArgumentType.getString(context, "request"),false)))));
        ServerTickEvents.END_SERVER_TICK.register(SpikeStorageDiscovery::pollDesktopRequest);
        ServerTickEvents.END_SERVER_TICK.register(SpikePassageLive::tick);
        ServerTickEvents.START_SERVER_TICK.register(SpikeParty::tick);
        ServerTickEvents.END_SERVER_TICK.register(SpikeFieldLive::tick);
        ServerTickEvents.END_SERVER_TICK.register(SpikeGameChat::tick);
        ServerLifecycleEvents.SERVER_STOPPING.register(SpikeParty::reset);
        ServerLifecycleEvents.SERVER_STOPPING.register(SpikeFieldLive::clear);
        ServerLifecycleEvents.SERVER_STOPPING.register(SpikePassageLive::clear);
        ServerTickEvents.END_SERVER_TICK.register(NATIVE_SESSIONS::tick);
        ServerTickEvents.END_SERVER_TICK.register(RESIDENT_SESSIONS::tick);
        ServerTickEvents.END_SERVER_TICK.register(RESIDENT_PREPARED_ACTORS::tick);
        ServerTickEvents.END_SERVER_TICK.register(RESIDENT_ACTOR_PREPARATION::tick);
        ServerTickEvents.END_SERVER_TICK.register(RESIDENT_INSTALL::tick);
        ServerTickEvents.END_SERVER_TICK.register(PREPARED_ACTORS::tick);
        ServerTickEvents.END_SERVER_TICK.register(ACTOR_PREPARATION::tick);
        ServerTickEvents.END_SERVER_TICK.register(NATIVE_INSTALL::tick);
        ServerLifecycleEvents.SERVER_STOPPING.register(NATIVE_SESSIONS::clear);
        ServerLifecycleEvents.SERVER_STOPPING.register(RESIDENT_SESSIONS::clear);
        ServerLifecycleEvents.SERVER_STOPPING.register(RESIDENT_PREPARED_ACTORS::clear);
        ServerLifecycleEvents.SERVER_STOPPING.register(RESIDENT_ACTOR_PREPARATION::stop);
        ServerLifecycleEvents.SERVER_STOPPING.register(RESIDENT_INSTALL::stop);
        ServerLifecycleEvents.SERVER_STOPPING.register(PREPARED_ACTORS::clear);
        ServerLifecycleEvents.SERVER_STOPPING.register(ACTOR_PREPARATION::stop);
        ServerLifecycleEvents.SERVER_STOPPING.register(NATIVE_INSTALL::stop);
        PayloadTypeRegistry.playC2S().register(
            CompanionOwnerStopPayload.TYPE, CompanionOwnerStopPayload.CODEC);
        PayloadTypeRegistry.playC2S().register(
            CompanionOwnerKitOfferPayload.TYPE, CompanionOwnerKitOfferPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(
            CompanionOwnerStopAckPayload.TYPE,
            CompanionOwnerStopAckPayload.CODEC);
        ServerPlayNetworking.registerGlobalReceiver(
            CompanionOwnerStopPayload.TYPE, (payload, context) -> {
                boolean stopped = NATIVE_SESSIONS.directStopForOwner(context.player());
                stopped |= SpikePassageLive.stop(context.player());
                stopped |= SpikeFieldLive.stop(context.player());
                stopped |= SpikeGameChat.stop(context.player());
                stopped |= SpikeParty.withdraw(context.player());
                var residentStoppedActor = RESIDENT_SESSIONS.stopActorForOwner(
                    context.player());
                boolean residentStopped = residentStoppedActor != null;
                if (residentStopped) RESIDENT_INSTALL.cancel();
                // Retract prepared-actor status on the same tick. An installed
                // actor remains in the world with its resident review revoked.
                boolean dismissed = ACTOR_PREPARATION.dismissForOwner(
                    context.player());
                boolean residentDismissed = RESIDENT_ACTOR_PREPARATION
                    .dismissForOwner(context.player(), residentStoppedActor);
                SpikeStorageDiscovery.stopForOwner(context.player());
                if (residentDismissed) RESIDENT_INSTALL.cancel();
                if (ServerPlayNetworking.canSend(context.player(),
                    CompanionOwnerStopAckPayload.TYPE))
                    ServerPlayNetworking.send(context.player(),
                        new CompanionOwnerStopAckPayload(
                            payload.requestId(), stopped || residentStopped ||
                                residentDismissed));
                context.player().sendSystemMessage(Component.literal(stopped || residentStopped
                    ? "Helix companion stopped locally. Right-click it to recover any remaining kit."
                    : dismissed || residentDismissed ? "Prepared Helix companion stopped. Right-click it to recover any remaining kit."
                    : "No owned Helix companion mission is active."));
            });
        ServerPlayNetworking.registerGlobalReceiver(
            CompanionOwnerKitOfferPayload.TYPE, (payload, context) -> {
                try {
                    CompanionWorldKitPickup.Receipt receipt =
                        NATIVE_SESSIONS.offerKitFromOwner(
                            context.player(), payload.requestId());
                    context.player().sendSystemMessage(Component.literal(
                        "Helix companion received " +
                        receipt.itemCountBefore() +
                        " Survival cobblestone from your inventory."));
                } catch (RuntimeException held) {
                    String reason = held.getMessage();
                    if ("companion_kit_offer_outcome_uncertain".equals(reason)) {
                        NATIVE_SESSIONS.directStopForOwner(context.player());
                        context.player().sendSystemMessage(Component.literal(
                            "Helix kit outcome uncertain; companion stopped. " +
                            "Inspect both inventories before any retry."));
                        return;
                    }
                    context.player().sendSystemMessage(Component.literal(
                        "Helix kit handoff held: " +
                        ("companion_kit_offer_insufficient".equals(reason)
                            ? "insufficient kit"
                            : "companion_kit_offer_site_unsafe".equals(reason)
                            ? "companion site unsafe"
                            : "companion_kit_offer_owner_invalid".equals(reason)
                            ? "Survival owner mismatch"
                            : "mission or lease unavailable")));
                }
            });
    }
}
