package com.casimirbot.helixcompanion.spike;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.net.URI;
import java.util.UUID;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.util.ProblemReporter;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.TagValueOutput;

public final class CompanionResidentPreparedActorGameTests {
    @GameTest(maxTicks = 80, skyAccess = false)
    public void reviewedBoxKeepsAutomaticSpawnOutsideProtection(
        GameTestHelper helper) {
        for (int x = 0; x <= 24; x++) for (int z = 0; z <= 24; z++)
            helper.setBlock(new BlockPos(x, 0, z), Blocks.STONE);
        ServerPlayer owner = CompanionGameTestPlayers.add(helper,
            "resident-spawn-owner", new BlockPos(12, 1, 12));
        BlockPos min = helper.absolutePos(new BlockPos(10, 1, 10));
        BlockPos max = helper.absolutePos(new BlockPos(14, 3, 14));
        var ticket = new CompanionResidentActorPreparationInbox.Ticket(
            "test-spawn", URI.create(
                "http://127.0.0.1:4567/api/desktop/companion-resident/actor/claim"),
            System.currentTimeMillis() + 30_000, min, max, null);
        BlockPos spawn = CompanionResidentActorPreparationPump.chooseSpawn(
            helper.getLevel(), owner, ticket);
        helper.assertTrue(spawn.getY() == helper.absolutePos(
                new BlockPos(0, 1, 0)).getY() &&
            (spawn.getX() < min.getX() - 1 ||
             spawn.getX() > max.getX() + 1 ||
             spawn.getZ() < min.getZ() - 1 ||
             spawn.getZ() > max.getZ() + 1) &&
            helper.getLevel().getBlockState(spawn).isAir() &&
            helper.getLevel().getBlockState(spawn.below()).is(Blocks.STONE),
            Component.literal("Automatic spawn must be supported and outside the owner box."));
        CompanionGameTestPlayers.remove(helper, owner);
        helper.succeed();
    }

    @GameTest(maxTicks = 80, skyAccess = false)
    public void exactClaimInstallsHeldAndOwnerStopWins(GameTestHelper helper) {
        for (int x = 0; x <= 8; x++) for (int z = 0; z <= 8; z++)
            helper.setBlock(new BlockPos(x, 0, z), Blocks.STONE);
        ServerPlayer owner = CompanionGameTestPlayers.add(helper,
            "resident-claim-owner", new BlockPos(3, 1, 3));
        String sessionId = UUID.randomUUID().toString();
        long expiresAt = System.currentTimeMillis() + 60_000;
        var actors = new CompanionResidentPreparedActorRegistry();
        var reviewed = new CompanionResidentPreparedActorRegistry.Reviewed(
            sessionId, "review:claim", "world:claim",
            helper.getLevel().getServer().getWorldData().getLevelName(),
            helper.getLevel().dimension().location().toString(),
            "companion:claim", "incarnation:claim",
            "room:claim", "local:claim", "source:claim",
            CompanionObservedPlayerRef.derive("room:claim",
                "source:claim", "world:claim", owner.getUUID()),
            owner.getUUID(), helper.absolutePos(new BlockPos(6, 1, 3)),
            helper.absolutePos(new BlockPos(0, 1, 0)),
            helper.absolutePos(new BlockPos(2, 3, 2)),
            Set.of("follow", "native_place"), expiresAt);
        var snapshot = actors.prepare(helper.getLevel(), owner, reviewed);
        var companion = actors.actorForInstall(snapshot);
        companion.canonicalInventory().setItem(0,
            new ItemStack(Items.COBBLESTONE, 3));
        BlockPos placed = new BlockPos(8, 1, 3);
        helper.setBlock(placed, Blocks.COBBLESTONE);
        String effectId = UUID.randomUUID().toString();
        companion.rememberResidentPlacement(new CompanionResidentPlacementReceipt(
            sessionId, reviewed.dimensionId(), effectId, helper.absolutePos(placed),
            BuiltInRegistries.ITEM.getKey(Items.COBBLESTONE), 0, 4, 3));
        JsonObject liveStatus = CompanionResidentActorPreparationPump.statusBody(
            snapshot, true, owner, companion, true, false, false, false, false);
        JsonObject legacyStatus = CompanionResidentActorPreparationPump.statusBody(
            snapshot, true, owner, companion, false, false, false, false, false);
        JsonObject stoppedStatus = CompanionResidentActorPreparationPump.statusBody(
            snapshot, false, owner, null, false, false, false, false, false);
        helper.assertTrue(liveStatus.get("owner_safe").getAsBoolean() &&
            !stoppedStatus.get("owner_safe").getAsBoolean(),
            Component.literal("Resident status must report current owner safety."));
        helper.assertTrue(liveStatus.getAsJsonObject("actor_position")
                .get("x").getAsInt() == snapshot.position().getX() &&
            liveStatus.getAsJsonObject("owner_position")
                .get("x").getAsInt() == owner.blockPosition().getX(),
            Component.literal("Resident status must report measured positions."));
        helper.assertTrue(liveStatus.getAsJsonObject("actor_inventory")
                .get("minecraft:cobblestone").getAsInt() == 3 &&
            stoppedStatus.get("actor_inventory").isJsonNull(),
            Component.literal("Resident status must report a live counted kit."));
        JsonObject receipt = liveStatus.getAsJsonObject("placement_receipt");
        helper.assertTrue(receipt != null &&
            effectId.equals(receipt.get("effect_id").getAsString()) &&
            !legacyStatus.has("placement_receipt") && !stoppedStatus.has("placement_receipt"),
            Component.literal("Only a desktop that supports placement receipts may receive one."));
        companion.canonicalInventory().setItem(1, new ItemStack(Items.OAK_PLANKS, 4));
        String craftId = UUID.randomUUID().toString();
        var planks = BuiltInRegistries.ITEM.getKey(Items.OAK_PLANKS);
        companion.rememberResidentCraft(new CompanionResidentCraftReceipt(sessionId, craftId,
            planks, planks, 4, 1, "sha256:" + "0".repeat(64),
            companion.canonicalInventory().getItems().stream().map(ItemStack::copy).toList()));
        var supportsCraft = CompanionResidentActorPreparationPump.statusBody(
            snapshot, true, owner, companion, true, true, false, false, false);
        var placementOnly = CompanionResidentActorPreparationPump.statusBody(
            snapshot, true, owner, companion, true, false, false, false, false);
        helper.assertTrue(craftId.equals(supportsCraft.getAsJsonObject("craft_receipt").get("effect_id").getAsString())
            && !placementOnly.has("craft_receipt"),
            Component.literal("Craft receipts require their own negotiated support"));
        companion.canonicalInventory().setItem(1, ItemStack.EMPTY);
        var changedKit = CompanionResidentActorPreparationPump.statusBody(
            snapshot, true, owner, companion, true, true, false, false, false);
        helper.assertTrue(!changedKit.has("craft_receipt"),
            Component.literal("A changed inventory must withhold the saved craft receipt"));
        helper.setBlock(placed, Blocks.AIR);
        companion.canonicalInventory().setItem(0, ItemStack.EMPTY);
        var ticket = new CompanionResidentInstallInbox.Ticket(
            "test-claim", URI.create(
                "http://127.0.0.1:4567/api/desktop/companion-resident/claim"),
            snapshot.ticketExpected(), System.currentTimeMillis() + 30_000);
        JsonObject reply = claimReply(reviewed, snapshot);
        var host = new CompanionResidentNativeHost();
        var server = helper.getLevel().getServer();
        var installed = CompanionResidentNativeClaimInstaller.install(server,
            actors, host, ticket, reply.toString());
        var bridge = new CompanionResidentNativeBridgePump(server,
            installed.session(), snapshot,
            () -> actors.sameIdentity(snapshot) && host.occupied(),
            ticket.endpoint(), installed.bridgeCredential());
        helper.assertTrue(host.occupied() &&
            !actors.actorForInstall(snapshot).getNavigation().isInProgress(),
            Component.literal("Exact claim must install a held actor."));
        companion.canonicalInventory().setItem(0, new ItemStack(Items.COBBLESTONE, 5));
        host.clear(server);
        bridge.tick(server.getTickCount());
        helper.assertTrue(installed.session().held() && !host.occupied(),
            Component.literal("Connection loss must retire the native lease."));
        boolean deniedWrongActor;
        try {
            actors.reattach(helper.getLevel(), owner, reviewed, UUID.randomUUID());
            deniedWrongActor = false;
        } catch (IllegalStateException rejected) {
            deniedWrongActor = true;
        }
        helper.assertTrue(deniedWrongActor,
            Component.literal("Recovery must refuse a different actor UUID."));
        actors.reattach(helper.getLevel(), owner, reviewed, snapshot.actorId());
        helper.assertTrue(actors.actorForInstall(actors.inspect()) == companion &&
            companion.canonicalInventory().getItem(0).getCount() == 5,
            Component.literal("Recovery must keep the original actor and its kit."));
        var recovered = CompanionResidentNativeClaimInstaller.install(server,
            actors, host, ticket, reply.toString());
        helper.assertTrue(recovered.session().held(),
            Component.literal("A reattached actor must still wait for a fresh native lease."));
        companion.canonicalInventory().setItem(0, ItemStack.EMPTY);
        UUID stoppedActor = host.stopActorForOwner(owner);
        helper.assertTrue(companion.getUUID().equals(stoppedActor) && recovered.session().stopped(),
            Component.literal("Owner Stop must end the installed session for the exact actor."));
        try (var preparation = new CompanionResidentActorPreparationPump(actors, null)) {
            helper.assertTrue(preparation.dismissForOwner(owner, stoppedActor) && actors.inspect() == null,
                Component.literal("F10 must retract the installed actor's prepared status."));
        }
        bridge.tick(server.getTickCount());
        helper.assertTrue(!companion.isRemoved() && companion.getNavigation().isDone() &&
            !companion.hasResidentReview(owner.getUUID()) && installed.session().held(),
            Component.literal("F10 must leave Spike inert in the world after revoking its review."));
        var fresh = new CompanionResidentPreparedActorRegistry.Reviewed(
            UUID.randomUUID().toString(), "review:after-stop", reviewed.worldId(),
            reviewed.worldName(), reviewed.dimensionId(), reviewed.companionId(),
            reviewed.incarnationId(), reviewed.hostedRoomId(), reviewed.localRoomId(),
            reviewed.sourceId(), reviewed.ownerPlayerRef(), owner.getUUID(),
            companion.blockPosition(), reviewed.protectedMin(), reviewed.protectedMax(),
            reviewed.capabilities(), expiresAt);
        var level = helper.getLevel();
        requireRejected(helper, () -> actors.reattach(level, owner, reviewed, stoppedActor));
        requireRejected(helper, () -> actors.reattach(level, owner, fresh, UUID.randomUUID(), null, true));
        actors.reattach(level, owner, fresh, stoppedActor, null, true);
        var freshSnapshot = actors.inspect();
        helper.assertTrue(actors.actorForInstall(freshSnapshot) == companion &&
            companion.getNavigation().isDone() && !host.occupied(),
            Component.literal("Fresh review must bind the original actor and leave it inert."));
        requireRejected(helper, () -> actors.reattach(level, owner, reviewed, stoppedActor, null, true));
        helper.assertTrue(actors.clearForOwner(owner) && !companion.isRemoved() &&
            !companion.hasResidentReview(owner.getUUID()),
            Component.literal("Cancelling the held replacement must leave the original actor in the world."));
        companion.discard();
        helper.assertTrue(!host.occupied(),
            Component.literal("Stopped session must not retain native authority."));
        CompanionGameTestPlayers.remove(helper, owner);
        helper.succeed();
    }

    static JsonObject claimReply(CompanionResidentPreparedActorRegistry.Reviewed reviewed,
        CompanionResidentPreparedActorRegistry.Snapshot snapshot) {
        JsonObject scope = new JsonObject();
        scope.addProperty("session_id", reviewed.sessionId());
        scope.addProperty("review_id", reviewed.reviewId());
        scope.addProperty("world_id", reviewed.worldId());
        scope.addProperty("world_name", reviewed.worldName());
        scope.addProperty("dimension_id", reviewed.dimensionId());
        scope.addProperty("companion_id", reviewed.companionId());
        scope.addProperty("incarnation_id", reviewed.incarnationId());
        scope.addProperty("owner_uuid", reviewed.ownerId().toString());
        scope.addProperty("actor_uuid", snapshot.actorId().toString());
        scope.addProperty("hosted_room_ref", reviewed.hostedRoomId());
        scope.addProperty("local_room_ref", reviewed.localRoomId());
        scope.addProperty("source_id", reviewed.sourceId());
        scope.addProperty("owner_player_ref", reviewed.ownerPlayerRef());
        JsonObject box = new JsonObject();
        box.add("min", position(reviewed.protectedMin()));
        box.add("max", position(reviewed.protectedMax()));
        scope.add("protected_box", box);
        JsonArray capabilities = new JsonArray();
        reviewed.capabilities().stream().sorted().forEach(capabilities::add);
        scope.add("capabilities", capabilities);
        scope.addProperty("expires_at",
            java.time.Instant.ofEpochMilli(reviewed.expiresAtMs()).toString());
        JsonObject reply = new JsonObject();
        reply.addProperty("ok", true);
        reply.add("scope", scope);
        reply.addProperty("bridge_credential",
            "helix_companion_resident_bridge_" + "A".repeat(43));
        return reply;
    }

    @GameTest(maxTicks = 80, skyAccess = false)
    public void chestTransferClaimCannotChangeTheReviewedPlan(GameTestHelper helper) {
        for (int x = 0; x <= 8; x++) for (int z = 0; z <= 8; z++)
            helper.setBlock(new BlockPos(x, 0, z), Blocks.STONE);
        var owner = CompanionGameTestPlayers.add(helper, "resident-chest-claim-owner", new BlockPos(3, 1, 3));
        var level = helper.getLevel();
        String dimension = level.dimension().location().toString();
        BlockPos a = helper.absolutePos(new BlockPos(4, 1, 4));
        BlockPos b = helper.absolutePos(new BlockPos(7, 1, 4));
        Set<String> capabilities = Set.of("navigate", "chest_transfer");
        JsonObject scope = new JsonObject();
        scope.addProperty("dimension_id", dimension);
        JsonObject plan = new JsonObject();
        plan.addProperty("dimension_id", dimension);
        for (String endpoint : Set.of("source", "destination")) {
            JsonObject target = new JsonObject();
            BlockPos chest = "source".equals(endpoint) ? a : b;
            target.add("anchor", position(chest));
            target.add("approach", position(chest.south(2)));
            target.addProperty("block", "minecraft:trapped_chest");
            plan.add(endpoint, target);
        }
        plan.addProperty("item", "minecraft:cobblestone");
        plan.addProperty("count", 5);
        plan.addProperty("source_before", 128);
        plan.addProperty("destination_before", 0);
        scope.add("chest_transfer", plan);
        var reviewed = new CompanionResidentPreparedActorRegistry.Reviewed(
            UUID.randomUUID().toString(), "review:chest", "world:chest",
            level.getServer().getWorldData().getLevelName(), dimension,
            "companion:chest", "incarnation:chest", "room:chest", "local:chest", "source:chest",
            CompanionObservedPlayerRef.derive("room:chest", "source:chest", "world:chest", owner.getUUID()),
            owner.getUUID(), helper.absolutePos(new BlockPos(6, 1, 3)),
            helper.absolutePos(new BlockPos(0, 1, 0)), helper.absolutePos(new BlockPos(2, 3, 2)),
            capabilities, System.currentTimeMillis() + 60_000,
            CompanionResidentChestTransfer.readReviewedPlan(scope, capabilities));
        var actors = new CompanionResidentPreparedActorRegistry();
        var snapshot = actors.prepare(level, owner, reviewed);
        var ticket = new CompanionResidentInstallInbox.Ticket("test-claim",
            URI.create("http://127.0.0.1:4567/api/desktop/companion-resident/claim"),
            snapshot.ticketExpected(), System.currentTimeMillis() + 30_000);
        JsonObject reply = claimReply(reviewed, snapshot);
        reply.getAsJsonObject("scope").add("chest_transfer", plan);
        var host = new CompanionResidentNativeHost();
        plan.addProperty("count", 6);
        try {
            CompanionResidentNativeClaimInstaller.install(level.getServer(), actors, host, ticket, reply.toString());
            throw new AssertionError("Resident chest claim accepted a changed quantity");
        } catch (IllegalArgumentException rejected) {
            helper.assertTrue(!host.occupied(), Component.literal("A changed plan must leave the host unoccupied."));
        }
        plan.addProperty("count", 5);
        var installed = CompanionResidentNativeClaimInstaller.install(level.getServer(), actors, host, ticket, reply.toString());
        helper.assertTrue(installed.session().held() && installed.session().scope().chestPlan().equals(reviewed.chestPlan()),
            Component.literal("The exact reviewed chest plan must install held."));
        host.directStopForOwner(owner);
        actors.clearForOwner(owner);
        CompanionGameTestPlayers.remove(helper, owner);
        helper.succeed();
    }

    @GameTest(maxTicks = 80, skyAccess = false)
    public void savedResidentReattachesOnlyToItsExactLiveReview(GameTestHelper helper) {
        for (int x = 0; x <= 8; x++) for (int z = 0; z <= 8; z++) {
            helper.setBlock(new BlockPos(x, 0, z), Blocks.STONE);
        }
        var level = helper.getLevel();
        var server = level.getServer();
        var owner = CompanionGameTestPlayers.add(helper, "saved-resident-owner", new BlockPos(3, 1, 3));
        var other = CompanionGameTestPlayers.add(helper, "saved-resident-other", new BlockPos(3, 1, 4));
        var initialScope = new CompanionResidentPreparedActorRegistry.Reviewed(
            UUID.randomUUID().toString(), "review:saved", "world:saved",
            server.getWorldData().getLevelName(), level.dimension().location().toString(),
            "companion:saved", "incarnation:saved", "room:saved", "local:saved", "source:saved",
            CompanionObservedPlayerRef.deriveWorldPlayer("world:saved", owner.getUUID()), owner.getUUID(),
            helper.absolutePos(new BlockPos(6, 1, 3)), helper.absolutePos(new BlockPos(0, 1, 0)),
            helper.absolutePos(new BlockPos(2, 3, 2)), Set.of("follow", "native_place"),
            System.currentTimeMillis() + 60_000);
        var originalRegistry = new CompanionResidentPreparedActorRegistry();
        var originalState = originalRegistry.prepare(level, owner, initialScope);
        var actor = originalRegistry.actorForInstall(originalState);
        BlockPos retainedPosition = helper.absolutePos(new BlockPos(1, 1, 1));
        actor.setPos(retainedPosition.getX() + 0.5, retainedPosition.getY(),
            retainedPosition.getZ() + 0.5);
        originalRegistry.clear(server);
        helper.assertTrue(!actor.isRemoved() && originalRegistry.inspect() == null,
            Component.literal("Server shutdown must preserve even a kitless reviewed actor."));

        actor.canonicalInventory().setItem(0, new ItemStack(Items.COBBLESTONE, 4));
        var pickaxe = new ItemStack(Items.WOODEN_PICKAXE);
        pickaxe.setDamageValue(1);
        actor.setItemSlot(EquipmentSlot.MAINHAND, pickaxe);
        actor.setHealth(14);
        TagValueOutput saved = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, level.registryAccess());
        actor.saveWithoutId(saved);
        actor.discard();

        var loaded = new SpikeCompanionEntity(HelixCompanionSpikeMod.SPIKE_COMPANION, level);
        loaded.load(TagValueInput.create(ProblemReporter.DISCARDING, level.registryAccess(), saved.buildResult()));
        helper.assertTrue(loaded.getUUID().equals(originalState.actorId()) && level.addFreshEntity(loaded),
            Component.literal("The saved actor must load with its original UUID."));
        var scope = new CompanionResidentPreparedActorRegistry.Reviewed(
            initialScope.sessionId(), initialScope.reviewId(), initialScope.worldId(), initialScope.worldName(),
            initialScope.dimensionId(), initialScope.companionId(), initialScope.incarnationId(),
            initialScope.hostedRoomId(), initialScope.localRoomId(), initialScope.sourceId(),
            initialScope.ownerPlayerRef(), initialScope.ownerId(), retainedPosition, initialScope.protectedMin(),
            initialScope.protectedMax(), initialScope.capabilities(), initialScope.expiresAtMs());
        var recovered = new CompanionResidentPreparedActorRegistry();
        helper.assertTrue(recovered.inspect() == null &&
            recovered.retainedPosition(level, owner, originalState.actorId()).equals(scope.spawn()),
            Component.literal("An empty registry must discover the exact loaded owner-bound actor."));
        requireRejected(helper, () -> recovered.retainedPosition(level, other, originalState.actorId()));
        requireRejected(helper, () -> recovered.retainedPosition(level, owner, UUID.randomUUID()));

        var wrongReview = new CompanionResidentPreparedActorRegistry.Reviewed(
            scope.sessionId(), "review:different", scope.worldId(), scope.worldName(), scope.dimensionId(),
            scope.companionId(), scope.incarnationId(), scope.hostedRoomId(), scope.localRoomId(),
            scope.sourceId(), scope.ownerPlayerRef(), scope.ownerId(), scope.spawn(), scope.protectedMin(),
            scope.protectedMax(), scope.capabilities(), scope.expiresAtMs());
        requireRejected(helper, () -> recovered.reattach(level, owner, wrongReview, originalState.actorId()));
        recovered.reattach(level, owner, scope, originalState.actorId());
        helper.assertTrue(recovered.actorForInstall(recovered.inspect()) == loaded &&
            loaded.blockPosition().equals(retainedPosition) &&
            loaded.canonicalInventory().countItem(Items.COBBLESTONE) == 4 &&
            loaded.getMainHandItem().is(Items.WOODEN_PICKAXE) && loaded.getMainHandItem().getDamageValue() == 1 &&
            loaded.getHealth() == 14 && loaded.getNavigation().isDone(),
            Component.literal("Recovery must retain measured kit, wear and health while staying inert."));
        helper.assertTrue(recovered.clearForOwner(owner) && !loaded.isRemoved(),
            Component.literal("Owner Stop must leave the recovered kit available."));
        requireRejected(helper, () -> recovered.reattach(level, owner, scope, originalState.actorId()));
        TagValueOutput afterStop = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, level.registryAccess());
        loaded.saveWithoutId(afterStop);
        helper.assertTrue(!afterStop.buildResult().contains("HelixResidentReview"),
            Component.literal("A subsequent world save must keep the review retired after Stop."));
        helper.assertTrue(recovered.retainedPosition(level, owner, originalState.actorId()).equals(retainedPosition),
            Component.literal("Stop must leave the exact owned actor discoverable before the new claim."));
        requireRejected(helper, () -> recovered.retainedPosition(level, other, originalState.actorId()));

        var stoppedActorReview = new CompanionResidentPreparedActorRegistry.Reviewed(
            UUID.randomUUID().toString(), "review:rejoin-after-stop", scope.worldId(), scope.worldName(),
            scope.dimensionId(), scope.companionId(), scope.incarnationId(), scope.hostedRoomId(),
            scope.localRoomId(), scope.sourceId(), scope.ownerPlayerRef(), scope.ownerId(),
            scope.spawn(), scope.protectedMin(), scope.protectedMax(), scope.capabilities(), scope.expiresAtMs());
        requireRejected(helper, () -> recovered.reattach(level, owner, stoppedActorReview, originalState.actorId()));
        recovered.reattach(level, owner, stoppedActorReview, originalState.actorId(), null, true);
        var rejoined = recovered.inspect();
        helper.assertTrue(rejoined != null && rejoined.reviewId().equals(stoppedActorReview.reviewId()) &&
            recovered.actorForInstall(rejoined) == loaded &&
            loaded.canonicalInventory().countItem(Items.COBBLESTONE) == 4,
            Component.literal("The explicit new review must reattach the same stopped actor and its inventory."));
        loaded.discard();
        CompanionGameTestPlayers.remove(helper, other);
        CompanionGameTestPlayers.remove(helper, owner);
        helper.succeed();
    }

    private static void requireRejected(GameTestHelper helper, Runnable attempt) {
        try { attempt.run(); }
        catch (IllegalStateException expected) { return; }
        helper.assertTrue(false, Component.literal("Mismatched or retired recovery identity was accepted."));
    }

    @GameTest(maxTicks = 80, skyAccess = false)
    public void renewalKeepsExpiredActorAndRejectsStoppedActor(GameTestHelper helper) {
        BlockPos spawn = helper.absolutePos(new BlockPos(6, 1, 3));
        helper.setBlock(new BlockPos(6, 0, 3), Blocks.STONE);
        var level = helper.getLevel();
        var server = level.getServer();
        var owner = CompanionGameTestPlayers.add(helper, "renew-resident-owner", new BlockPos(3, 1, 3));
        var now = new AtomicLong(System.currentTimeMillis());
        long expiresAt = now.get() + 30_000;
        var initial = new CompanionResidentPreparedActorRegistry.Reviewed(
            UUID.randomUUID().toString(), "review:first", "world:renew",
            server.getWorldData().getLevelName(), level.dimension().location().toString(),
            "companion:renew", "incarnation:renew", "room:renew", "local:renew", "source:first",
            CompanionObservedPlayerRef.deriveWorldPlayer("world:renew", owner.getUUID()),
            owner.getUUID(), spawn, spawn.offset(-6, 0, -3), spawn.offset(-4, 2, -1),
            Set.of("follow", "native_place"), expiresAt);
        var actors = new CompanionResidentPreparedActorRegistry(now::get);
        var started = actors.prepare(level, owner, initial);
        var actor = actors.actorForInstall(started);
        actor.canonicalInventory().setItem(0, new ItemStack(Items.COBBLESTONE, 5));
        actor.setHealth(17);
        var renewed = new CompanionResidentPreparedActorRegistry.Reviewed(
            initial.sessionId(), "review:renewed", initial.worldId(), initial.worldName(),
            initial.dimensionId(), initial.companionId(), initial.incarnationId(), initial.hostedRoomId(),
            initial.localRoomId(), "source:refreshed", initial.ownerPlayerRef(), initial.ownerId(),
            spawn, initial.protectedMin(), initial.protectedMax(),
            Set.of("follow", "native_place", "inventory"), expiresAt + 30_000);
        var proof = new CompanionResidentPreparedActorRegistry.PriorReview(
            initial.reviewId(), initial.capabilities(), initial.expiresAtMs());
        requireRejected(helper, () -> actors.reattach(level, owner, renewed, started.actorId(), proof));
        now.set(expiresAt + 1);
        actors.tick(server);
        helper.assertTrue(actors.inspect() == null && actor.getNavigation().isDone(),
            Component.literal("Expiry must hold the actor and clear the old admission."));
        var wrongProof = new CompanionResidentPreparedActorRegistry.PriorReview(
            initial.reviewId(), Set.of("follow"), initial.expiresAtMs());
        requireRejected(helper, () -> actors.reattach(level, owner, renewed, started.actorId(), wrongProof));
        actors.reattach(level, owner, renewed, started.actorId(), proof);
        var recovered = actors.inspect();
        helper.assertTrue(recovered.sessionId().equals(started.sessionId()) &&
            recovered.reviewId().equals(renewed.reviewId()) &&
            actors.actorForInstall(recovered) == actor &&
            actor.canonicalInventory().countItem(Items.COBBLESTONE) == 5 &&
            actor.getHealth() == 17 && actor.blockPosition().equals(spawn),
            Component.literal("Renewal must retain the same actor, position, health and kit."));
        actors.clear(server);
        actors.reattach(level, owner, renewed, started.actorId());
        helper.assertTrue(actors.clearForOwner(owner),
            Component.literal("The renewed actor must remain subject to owner Stop."));
        requireRejected(helper, () -> actors.reattach(level, owner, renewed, started.actorId(), proof));
        actor.discard();
        CompanionGameTestPlayers.remove(helper, owner);
        helper.succeed();
    }

    private static JsonObject position(BlockPos value) {
        JsonObject position = new JsonObject();
        position.addProperty("x", value.getX());
        position.addProperty("y", value.getY());
        position.addProperty("z", value.getZ());
        return position;
    }

    @GameTest(maxTicks = 80, skyAccess = false)
    public void residentActorStartsInertAndOwnerCanDismiss(
        GameTestHelper helper) {
        for (int x = 0; x <= 8; x++) for (int z = 0; z <= 8; z++)
            helper.setBlock(new BlockPos(x, 0, z), Blocks.STONE);
        ServerPlayer owner = CompanionGameTestPlayers.add(helper,
            "resident-prepare-owner", new BlockPos(3, 1, 3));
        String sessionId = UUID.randomUUID().toString();
        CompanionResidentPreparedActorRegistry actors =
            new CompanionResidentPreparedActorRegistry();
        var reviewed = new CompanionResidentPreparedActorRegistry.Reviewed(
            sessionId, "review:resident", "world:resident",
            helper.getLevel().getServer().getWorldData().getLevelName(),
            helper.getLevel().dimension().location().toString(),
            "companion:resident", "incarnation:resident",
            "room:resident", "local:resident", "source:resident",
            CompanionObservedPlayerRef.deriveWorldPlayer("world:resident",
                owner.getUUID()),
            owner.getUUID(),
            helper.absolutePos(new BlockPos(6, 1, 3)),
            helper.absolutePos(new BlockPos(0, 1, 0)),
            helper.absolutePos(new BlockPos(2, 3, 2)),
            Set.of("follow", "native_place"),
            System.currentTimeMillis() + 60_000);
        var snapshot = actors.prepare(helper.getLevel(), owner, reviewed);
        helper.assertTrue(snapshot.equals(actors.inspect()) &&
            snapshot.ticketExpected().actorId().equals(snapshot.actorId()) &&
            !actors.actorForInstall(snapshot).isRemoved(),
            Component.literal("Resident actor must bind the exact held identity."));
        actors.actorForInstall(snapshot).setPos(
            snapshot.position().getX() + 1.5,
            snapshot.position().getY(),
            snapshot.position().getZ() + 0.5);
        helper.assertTrue(actors.sameIdentity(snapshot) &&
            !snapshot.equals(actors.inspect()),
            Component.literal("Movement must preserve reviewed identity."));
        helper.assertTrue(actors.clearForOwner(owner) && actors.inspect() == null,
            Component.literal("Owner must dismiss the inert resident actor."));
        CompanionGameTestPlayers.remove(helper, owner);
        helper.succeed();
    }
}
