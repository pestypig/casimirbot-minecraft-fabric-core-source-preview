package com.casimirbot.helixcompanion.spike;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.object.builder.v1.entity.FabricDefaultAttributeRegistry;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.network.chat.Component;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.MobCategory;

public final class HelixCompanionSpikeMod implements ModInitializer {
    public static final String MOD_ID = "helix_fabric_companion_spike";
    public static final EntityType<SpikeCompanionEntity> SPIKE_COMPANION = registerCompanion();
    private static final CompanionNativeSessionRegistry NATIVE_SESSIONS =
        new CompanionNativeSessionRegistry();
    private static final CompanionResidentNativeHost RESIDENT_SESSIONS =
        new CompanionResidentNativeHost();
    private static final CompanionResidentPreparedActorRegistry
        RESIDENT_PREPARED_ACTORS =
            new CompanionResidentPreparedActorRegistry();
    private static final CompanionResidentActorPreparationPump
        RESIDENT_ACTOR_PREPARATION =
            new CompanionResidentActorPreparationPump(RESIDENT_PREPARED_ACTORS);
    private static final CompanionResidentNativeInstallService
        RESIDENT_INSTALL = new CompanionResidentNativeInstallService(
            RESIDENT_PREPARED_ACTORS, RESIDENT_SESSIONS);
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
        FabricDefaultAttributeRegistry.register(
            SPIKE_COMPANION,
            SpikeCompanionEntity.createCompanionAttributes()
        );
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
                boolean residentStopped = RESIDENT_SESSIONS.directStopForOwner(
                    context.player());
                if (residentStopped) RESIDENT_INSTALL.cancel();
                // The prepared-actor status is a separate source of grant
                // evidence. Dismiss it even when a native session was stopped,
                // so F10 also retracts that active status immediately.
                boolean dismissed = ACTOR_PREPARATION.dismissForOwner(
                    context.player());
                boolean residentDismissed = RESIDENT_ACTOR_PREPARATION
                    .dismissForOwner(context.player());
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
