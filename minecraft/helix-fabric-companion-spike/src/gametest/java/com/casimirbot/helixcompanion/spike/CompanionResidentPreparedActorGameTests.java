package com.casimirbot.helixcompanion.spike;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.net.URI;
import java.util.List;
import java.util.UUID;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.util.ProblemReporter;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.LeverBlock;
import net.minecraft.world.level.block.state.properties.AttachFace;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.TagValueOutput;

public final class CompanionResidentPreparedActorGameTests {
    // guardAfterDelivery builds a 9 x 9 floor around a radius-two post.
    // Its recovery assertions require a quiet handoff, without unrelated mobs.
    private static final String GUARD_ARENA = "helix_fabric_companion_spike_gametest:resident_defense_arena";
    private static final String QUIET_GUARD = "helix_fabric_companion_spike_gametest:setup_pickup";
    // A GameTest batch shares one server thread. Keep unrelated file round trips
    // out of each other's live heartbeat and custody windows. Same game rules.
    private static final String WALK_SIGNAL = "helix_fabric_companion_spike_gametest:walk_signal";
    private static final String WALK_INPUT = "helix_fabric_companion_spike_gametest:walk_input";
    private static final String WALK_HELD = "helix_fabric_companion_spike_gametest:walk_held";
    private static final String STORAGE_FOOTING = "helix_fabric_companion_spike_gametest:storage_footing";
    @GameTest(maxTicks = 320, skyAccess = false)
    public void reviewedStorageSortWalksBetweenBatchesAndKeepsItsActor(GameTestHelper helper) {
        verifyStorageSortRecovery(helper, false);
    }

    @GameTest(maxTicks = 320, skyAccess = false)
    public void reviewedStorageSortKeepsPendingCustodyAfterExpiry(GameTestHelper helper) {
        verifyStorageSortRecovery(helper, true);
    }

    private static void verifyStorageSortRecovery(GameTestHelper helper, boolean expireBeforeDeposit) {
        for (int x = 0; x <= 8; x++) for (int z = 0; z <= 8; z++)
            helper.setBlock(new BlockPos(x, 0, z), Blocks.STONE);
        var level = helper.getLevel();
        var chests = new java.util.HashMap<String, CompanionResidentChestTransfer.Target>();
        for (var row : java.util.Map.of("supplies", 5, "hall", 7).entrySet()) {
            var local = new BlockPos(row.getValue(), 1, 3);
            helper.setBlock(local, Blocks.CHEST);
            chests.put(row.getKey(), new CompanionResidentChestTransfer.Target(helper.absolutePos(local),
                null, helper.absolutePos(local.south(2)), (ChestBlock) Blocks.CHEST));
        }
        var farHalf = new BlockPos(3, 1, 3);
        var nearHalf = farHalf.south();
        var chest = Blocks.CHEST.defaultBlockState().setValue(ChestBlock.FACING, Direction.EAST);
        var left = chest.setValue(ChestBlock.TYPE, ChestType.LEFT);
        var right = chest.setValue(ChestBlock.TYPE, ChestType.RIGHT);
        helper.setBlock(farHalf, left);
        helper.setBlock(nearHalf, right);
        helper.setBlock(farHalf.above(), left);
        helper.setBlock(nearHalf.above(), right);
        chests.put("portal", new CompanionResidentChestTransfer.Target(helper.absolutePos(farHalf),
            helper.absolutePos(nearHalf), helper.absolutePos(nearHalf.south()), (ChestBlock) Blocks.CHEST));
        var portal = (ChestBlockEntity) level.getBlockEntity(chests.get("portal").anchor());
        var hall = (ChestBlockEntity) level.getBlockEntity(chests.get("hall").anchor());
        var supplies = (ChestBlockEntity) level.getBlockEntity(chests.get("supplies").anchor());
        portal.setItem(0, new ItemStack(Items.COBBLESTONE, 5));
        hall.setItem(0, new ItemStack(Items.COBBLESTONE, 4));
        var actor = helper.spawn(HelixCompanionSpikeMod.SPIKE_COMPANION, new BlockPos(3, 1, 5));
        var owner = CompanionGameTestPlayers.add(helper, "storage-sort-owner", new BlockPos(1, 1, 2));
        owner.gameMode.changeGameModeForPlayer(net.minecraft.world.level.GameType.SURVIVAL);
        long expiry = level.getGameTime() + 310;
        var wallOffset = new AtomicLong();
        java.util.function.LongSupplier now = () -> System.currentTimeMillis() + wallOffset.get();
        var presence = new CompanionPresenceRuntime(new CompanionPresenceRuntime.Profile(
            "companion:storage:sort", "account:resident", "subject:resident", "beneficiary:resident",
            "resident.minecraft.companion-custody.v1", "sha256:resident"), actor, level,
            "incarnation:storage:sort", "epoch:storage:sort", expiry);
        presence.admit("actor-lease:storage-sort", "effect-lease:storage-sort");
        var policy = new CompanionResidentStorageSortPolicy(java.util.Map.copyOf(chests), java.util.List.of(
            new CompanionResidentStorageSortPolicy.Rule("minecraft:cobblestone", java.util.List.of("portal", "hall"),
                "supplies")), 4);
        var rankedPolicy = new CompanionResidentStorageSortPolicy(policy.chests(), policy.rules(), policy.maxBatches(), true);
        var candidates = rankedPolicy.survey(level, "minecraft:cobblestone", Set.of()).choices();
        helper.assertTrue(candidates.size() == 2 && candidates.get(0).source().equals("portal") &&
            candidates.get(1).source().equals("hall") && candidates.stream().allMatch(candidate ->
                candidate.destination().equals("supplies") && candidate.plan().reviewedSlots() != null),
            Component.literal("Offer both measured sources while preserving the reviewed destination."));
        var storage = new CompanionResidentStorageSearch(level.dimension().location().toString(),
            helper.absolutePos(new BlockPos(1, 1, 2)), helper.absolutePos(new BlockPos(8, 4, 7)), 4, policy);
        var scope = new CompanionResidentNativeSession.Scope(UUID.randomUUID().toString(), "review:sort",
            "world:sort", level.getServer().getWorldData().getLevelName(), storage.dimension(), presence.incarnationId(),
            owner.getUUID(), helper.absolutePos(new BlockPos(0, 1, 0)), helper.absolutePos(new BlockPos(1, 4, 1)),
            System.currentTimeMillis() + 45_000, expiry, Set.of(CompanionResidentNativeSession.Capability.INVENTORY),
            null, null, storage);
        var current = new AtomicReference<>(new CompanionResidentNativeSession(level, owner, presence,
            new CompanionInventoryCustody(presence), scope, now));
        var job = UUID.randomUUID().toString();
        var reply = new JsonObject();
        var sort = new JsonObject();
        sort.add("item", com.google.gson.JsonNull.INSTANCE);
        sort.add("excluded", new JsonArray());
        sort.addProperty("settled", 0);
        reply.add("sort", sort);
        var savedPickup = new AtomicReference<JsonObject>();
        helper.startSequence().thenIdle(5).thenExecute(() -> {
            var blocked = level.clip(new ClipContext(actor.getEyePosition(),
                Vec3.atCenterOf(helper.absolutePos(farHalf)), ClipContext.Block.COLLIDER,
                ClipContext.Fluid.NONE, actor));
            helper.assertTrue(blocked.getBlockPos().equals(helper.absolutePos(nearHalf.above())),
                Component.literal("The upper chest must block the aim at the far lower half."));
            var batch = current.get().sortStorage(owner, job, reply).getAsJsonObject("offer");
            helper.assertTrue(batch.get("source").getAsString().equals("portal"),
                Component.literal("Apply the first reviewed source rule."));
            batch.addProperty("number", 1);
            sort.add("batch", batch);
            reply.addProperty("check_held_receipt", true);
            helper.assertTrue(current.get().reconcileHeldStorageSort(owner, job, reply) == null,
                Component.literal("A reconnect checks for an existing receipt before considering any new transfer."));
            reply.remove("check_held_receipt");
            var proof = current.get().reconcileHeldStorageSort(owner, job, reply);
            helper.assertTrue(proof != null && "untouched".equals(
                proof.getAsJsonObject("observation").get("kind").getAsString()),
                Component.literal("The held batch can be retired only while both chest snapshots and empty custody agree."));
            portal.setItem(1, new ItemStack(Items.STICK, 1));
            helper.assertTrue(current.get().reconcileHeldStorageSort(owner, job, reply) == null,
                Component.literal("An intervening chest change makes the withdrawal uncertain."));
        }).thenWaitUntil(() -> {
            reply.addProperty("lease_until_ms", System.currentTimeMillis() + 1_000);
            var rejected = current.get().sortStorage(owner, job, reply);
            helper.assertTrue(rejected != null, Component.literal("Waiting for Spike to check the changed chest"));
            helper.assertTrue("sort_hold".equals(rejected.get("kind").getAsString()) && rejected.has("reason") &&
                "inventory_changed_before_withdrawal".equals(rejected.get("reason").getAsString()) &&
                portal.countItem(Items.COBBLESTONE) == 5 && portal.countItem(Items.STICK) == 1 &&
                supplies.countItem(Items.COBBLESTONE) == 0 && actor.residentChestReceipt() == null &&
                actor.canonicalInventory().countItem(Items.COBBLESTONE) == 0,
                Component.literal("Reject the old snapshot before withdrawal without moving anything."));
        }).thenExecute(() -> {
            sort.remove("batch");
            sort.addProperty("resurveyed", 1);
            var rescanned = current.get().sortStorage(owner, job, reply);
            helper.assertTrue(rescanned.get("after").getAsInt() == 1,
                Component.literal("The fresh survey advances beyond the rejected snapshot."));
            var batch = rescanned.getAsJsonObject("offer");
            batch.addProperty("number", 2);
            sort.add("batch", batch);
            var approach = chests.get("portal").approach();
            var center = Vec3.atBottomCenterOf(approach);
            var adjacent = Vec3.atBottomCenterOf(helper.absolutePos(new BlockPos(4, 1, 5)));
            actor.setPos(center.lerp(adjacent, 0.75));
            helper.assertTrue(!actor.blockPosition().equals(approach) &&
                actor.position().distanceToSqr(center) <= 1.0,
                Component.literal("Reproduce a near arrival on the neighboring block."));
            reply.addProperty("lease_until_ms", System.currentTimeMillis() + 1_000);
            helper.assertTrue(current.get().sortStorage(owner, job, reply) == null &&
                portal.countItem(Items.COBBLESTONE) == 5 &&
                actor.canonicalInventory().countItem(Items.COBBLESTONE) == 0,
                Component.literal("Spike must continue to the reviewed standing block before withdrawing."));
        }).thenWaitUntil(() -> {
            var pickup = stepStorageSort(helper, current.get(), owner, job, reply, "withdraw");
            helper.assertTrue(actor.blockPosition().equals(chests.get("portal").approach()),
                Component.literal("The withdrawal occurs from the reviewed standing block."));
            savedPickup.set(pickup);
        }).thenExecute(() -> {
            current.set(new CompanionResidentNativeSession(level, owner, presence,
                new CompanionInventoryCustody(presence), scope, now));
            reply.addProperty("check_held_receipt", true);
            var reconciled = current.get().reconcileHeldStorageSort(owner, job, reply).getAsJsonObject("observation");
            helper.assertTrue("withdraw".equals(reconciled.get("leg").getAsString()) &&
                reconciled.get("evidence").equals(savedPickup.get().get("evidence")),
                Component.literal("Recover the original withdrawal receipt through a read-only check."));
            var changed = savedPickup.get().deepCopy();
            changed.addProperty("batch", 1);
            helper.assertTrue(CompanionResidentStorageClient.canRetryReceipt(current.get(), owner, job, reply, savedPickup.get()) &&
                !CompanionResidentStorageClient.canRetryReceipt(current.get(), owner, job, reply, changed) &&
                !CompanionResidentStorageClient.canRetryReceipt(current.get(), owner, java.util.UUID.randomUUID().toString(), reply, savedPickup.get()),
                Component.literal("A receipt retry must prove the same job and batch without another withdrawal."));
            supplies.setItem(1, new ItemStack(Items.STICK, 1));
            helper.assertTrue(!CompanionResidentStorageClient.canRetryReceipt(current.get(), owner, job, reply, savedPickup.get()),
                Component.literal("Do not resend a stale pickup after a destination edit."));
            supplies.setItem(1, ItemStack.EMPTY);
            var replay = stepStorageSort(helper, current.get(), owner, job, reply, "withdraw");
            helper.assertTrue(replay.equals(savedPickup.get()) && portal.countItem(Items.COBBLESTONE) == 0 &&
                actor.canonicalInventory().countItem(Items.COBBLESTONE) == 5,
                Component.literal("Recover the same pickup after reconnect without withdrawing again."));
            sort.getAsJsonArray("excluded").add("portal");
            sort.getAsJsonObject("batch").addProperty("pickup", replay.get("evidence").getAsString());
            reply.remove("check_held_receipt");
            supplies.setItem(1, new ItemStack(Items.STICK, 1));
        }).thenWaitUntil(() -> {
            reply.addProperty("lease_until_ms", System.currentTimeMillis() + 1_000);
            var rejected = current.get().sortStorage(owner, job, reply);
            helper.assertTrue(rejected != null, Component.literal("Waiting for Spike to check the changed destination"));
            helper.assertTrue("sort_hold".equals(rejected.get("kind").getAsString()) && rejected.has("reason") &&
                "withdrawal_custody_confirmed".equals(rejected.get("reason").getAsString()) &&
                supplies.countItem(Items.COBBLESTONE) == 0 && supplies.countItem(Items.STICK) == 1 &&
                actor.canonicalInventory().countItem(Items.COBBLESTONE) == 5,
                Component.literal("Hold the exact stack after pickup when the destination changed."));
        }).thenExecute(() -> {
            reply.addProperty("check_held_receipt", true);
            reply.addProperty("check_held_deposit", true);
            helper.assertTrue(current.get().reconcileHeldStorageSort(owner, job, reply) == null,
                Component.literal("An altered chest must never authorize a recovery deposit."));
            supplies.setItem(1, ItemStack.EMPTY);
            var restored = current.get().reconcileHeldStorageSort(owner, job, reply);
            helper.assertTrue(restored != null, Component.literal("The restored chest can be checked again."));
            var observation = restored.getAsJsonObject("observation");
            helper.assertTrue("deposit_ready".equals(observation.get("kind").getAsString()) &&
                observation.get("evidence").equals(savedPickup.get().get("evidence")) &&
                supplies.countItem(Items.COBBLESTONE) == 0 &&
                actor.canonicalInventory().countItem(Items.COBBLESTONE) == 5,
                Component.literal("Recover the checked deposit with the original pickup receipt and no item movement."));
            reply.remove("check_held_receipt");
            reply.remove("check_held_deposit");
        })
            .thenWaitUntil(() -> stepStorageSort(helper, current.get(), owner, job, reply, "deposit"))
            .thenExecute(() -> {
                current.set(new CompanionResidentNativeSession(level, owner, presence,
                    new CompanionInventoryCustody(presence), scope, now));
                reply.addProperty("check_held_receipt", true);
                var reconciled = current.get().reconcileHeldStorageSort(owner, job, reply).getAsJsonObject("observation");
                var replay = stepStorageSort(helper, current.get(), owner, job, reply, "deposit");
                helper.assertTrue(CompanionResidentStorageClient.canRetryReceipt(current.get(), owner, job, reply, replay) &&
                    "deposit".equals(reconciled.get("leg").getAsString()) &&
                    reconciled.get("evidence").equals(replay.get("evidence")) &&
                    supplies.countItem(Items.COBBLESTONE) == 5,
                    Component.literal("Replaying a lost deposit acknowledgement must not add a second batch."));
                reply.remove("check_held_receipt");
                portal.setItem(0, new ItemStack(Items.COBBLESTONE, 2));
                sort.remove("batch");
                sort.addProperty("settled", 1);
                var batch = current.get().sortStorage(owner, job, reply).getAsJsonObject("offer");
                helper.assertTrue("hall".equals(batch.get("source").getAsString()),
                    Component.literal("The redirect must exclude the replenished portal chest."));
                batch.addProperty("number", 3);
                sort.add("batch", batch);
            }).thenWaitUntil(() -> {
                var pickup = stepStorageSort(helper, current.get(), owner, job, reply, "withdraw");
                sort.getAsJsonObject("batch").addProperty("pickup", pickup.get("evidence").getAsString());
            }).thenWaitUntil(() -> stepStorageSort(helper, current.get(), owner, job, reply, "deposit"))
            .thenExecute(() -> {
                helper.assertTrue(portal.countItem(Items.COBBLESTONE) == 2 &&
                    hall.countItem(Items.COBBLESTONE) == 0 && supplies.countItem(Items.COBBLESTONE) == 9 &&
                    actor.canonicalInventory().countItem(Items.COBBLESTONE) == 0,
                    Component.literal("Two full transfers must conserve every cobblestone across the three chests."));
                hall.setItem(0, new ItemStack(Items.COBBLESTONE, 3));
                sort.remove("batch");
                sort.addProperty("settled", 2);
                var batch = current.get().sortStorage(owner, job, reply).getAsJsonObject("offer");
                batch.addProperty("number", 4);
                sort.add("batch", batch);
            }).thenWaitUntil(() -> {
                var pickup = stepStorageSort(helper, current.get(), owner, job, reply, "withdraw");
                sort.getAsJsonObject("batch").addProperty("pickup", pickup.get("evidence").getAsString());
            }).thenExecute(() -> {
                if (expireBeforeDeposit) {
                    wallOffset.set(scope.expiresAtMs() - System.currentTimeMillis() + 100);
                    current.get().maintainStorageSort(true);
                } else {
                    var host = HelixCompanionSpikeMod.residentSessions();
                    host.installFromAuthenticatedBridge(level.getServer(), current.get());
                    CompanionGameTestPlayers.sendOwnerStop(owner);
                    helper.assertTrue(current.get().stopped() && !host.occupied(),
                        Component.literal("The real owner Stop packet must end the installed session on this tick."));
                }
                helper.assertTrue(!current.get().admitsStoragePlay(owner) && actor.getNavigation().isDone(),
                    Component.literal("The closed session must release movement and refuse storage effects."));
            }).thenIdle(6).thenExecute(() -> {
                // A reply admitted before Stop or expiry can still arrive after it.
                expectStorageBatchHold("resident_storage_sort_unavailable", () ->
                    current.get().sortStorage(owner, job, reply));
                helper.assertTrue(portal.countItem(Items.COBBLESTONE) == 2 &&
                    hall.countItem(Items.COBBLESTONE) == 0 && supplies.countItem(Items.COBBLESTONE) == 9 &&
                    actor.canonicalInventory().countItem(Items.COBBLESTONE) == 3,
                    Component.literal("A denied late deposit must leave the exact withdrawn stack with Spike."));
                presence.cleanup("storage-sort:cleanup", "completed", true);
                CompanionGameTestPlayers.remove(helper, owner);
            }).thenSucceed();
    }

    @GameTest(maxTicks = 260, skyAccess = false, structure = GUARD_ARENA, environment = STORAGE_FOOTING)
    public void storageRechecksThePathAfterLosingContact(GameTestHelper helper) {
        verifyStorageFooting(helper, false, false);
    }

    @GameTest(maxTicks = 260, skyAccess = false, structure = GUARD_ARENA, environment = STORAGE_FOOTING)
    public void storageStopDuringContactLossVetoesTheNextReply(GameTestHelper helper) {
        verifyStorageFooting(helper, true, false);
    }

    @GameTest(maxTicks = 260, skyAccess = false, structure = GUARD_ARENA, environment = STORAGE_FOOTING)
    public void exactStorageBatchLeavesTheUnrequestedRemainder(GameTestHelper helper) {
        verifyStorageFooting(helper, false, true);
    }

    @GameTest(maxTicks = 60, skyAccess = false, structure = GUARD_ARENA, environment = QUIET_GUARD)
    public void connectedPerceptionKeepsTheOriginUnderAButton(GameTestHelper helper) {
        new ConnectedPerceptionFixture(helper, false).underButton();
    }

    @GameTest(maxTicks = 60, skyAccess = false, structure = GUARD_ARENA, environment = QUIET_GUARD)
    public void connectedPerceptionChecksVisibleFrameControls(GameTestHelper helper) {
        new ConnectedPerceptionFixture(helper, true).visibleFrame();
    }

    @GameTest(maxTicks = 60, skyAccess = false, structure = GUARD_ARENA, environment = QUIET_GUARD)
    public void checkReviewRevalidatesOccupiedControl(GameTestHelper helper) {
        new ConnectedPerceptionFixture(helper, false).review(true);
    }

    @GameTest(maxTicks = 60, skyAccess = false, structure = GUARD_ARENA, environment = QUIET_GUARD)
    public void checkReviewWaitsForStableClearance(GameTestHelper helper) {
        new ConnectedPerceptionFixture(helper, false).waitForSpace();
    }

    @GameTest(maxTicks = 100, skyAccess = false, structure = GUARD_ARENA, environment = QUIET_GUARD)
    public void checkReviewPlansWhileObserving(GameTestHelper helper) {
        new ConnectedPerceptionFixture(helper, false).planWhileObserving();
    }

    @GameTest(maxTicks = 60, skyAccess = false, structure = GUARD_ARENA, environment = QUIET_GUARD)
    public void checkReviewRevalidatesVacantControl(GameTestHelper helper) {
        new ConnectedPerceptionFixture(helper, true).review(false);
    }

    @GameTest(maxTicks = 60, skyAccess = false, structure = GUARD_ARENA, environment = QUIET_GUARD)
    public void connectedPerceptionWithholdsUnsafeCells(GameTestHelper helper) {
        new ConnectedPerceptionFixture(helper, false).unsafeCells();
    }

    @GameTest(maxTicks = 60, skyAccess = false, structure = GUARD_ARENA, environment = QUIET_GUARD)
    public void connectedObservationTracksPassageWithoutAssumingControl(GameTestHelper helper) {
        var level = helper.getLevel();
        for (int x = 1; x <= 11; x++) helper.setBlock(new BlockPos(x, 1, 6), Blocks.STONE);
        var door = new BlockPos(6, 2, 6);
        var pos = helper.absolutePos(door);
        var lower = Blocks.IRON_DOOR.defaultBlockState().setValue(DoorBlock.FACING, Direction.EAST);
        level.setBlock(pos, lower, 18);
        level.setBlock(pos.above(), lower.setValue(DoorBlock.HALF, DoubleBlockHalf.UPPER), 18);
        var near = new BlockPos(5, 2, 5);
        var decoy = new BlockPos(5, 2, 7);
        helper.setBlock(near.east(), Blocks.STONE);
        helper.setBlock(near, Blocks.LEVER.defaultBlockState().setValue(LeverBlock.FACE, AttachFace.WALL)
            .setValue(LeverBlock.FACING, Direction.WEST));
        helper.setBlock(decoy.below(), Blocks.STONE);
        helper.setBlock(decoy, Blocks.LEVER.defaultBlockState().setValue(LeverBlock.FACE, AttachFace.FLOOR));
        var chest = new BlockPos(10, 2, 5);
        helper.setBlock(chest, Blocks.CHEST.defaultBlockState().setValue(ChestBlock.FACING, Direction.SOUTH));
        ((ChestBlockEntity)level.getBlockEntity(helper.absolutePos(chest))).setItem(0, new ItemStack(Items.COBBLESTONE, 20));
        var subject = CompanionGameTestPlayers.add(helper, "passage-study", new BlockPos(5, 2, 6));
        subject.gameMode.changeGameModeForPlayer(net.minecraft.world.level.GameType.SURVIVAL);
        try {
            var closed = new JsonArray();
            var before = SpikeStorageDiscovery.observeChests(subject, false, true, closed);
            System.out.println("PASSAGE_FIXTURE closed=" + closed);
            helper.assertTrue(before.isEmpty() && closed.size() == 1 &&
                closed.get(0).getAsJsonObject().getAsJsonArray("controls").size() == 2,
                Component.literal("Observe only controls on the near side of the closed passage"));
            var observed = new java.util.ArrayList<SpikeConnectedStorage.Passage>();
            SpikeConnectedStorage.candidates(level, subject.blockPosition(), new JsonArray(), observed);
            long earlier = System.currentTimeMillis() - 500;
            var pending = new SpikePassageCheck(subject, "reading", earlier, observed);
            var occupied = pending.check(subject, "reading", 0, 0);
            helper.assertTrue(occupied != null && !occupied.get("vacant").getAsBoolean() &&
                pending.check(subject, "reading", 0, 1) == null, Component.literal("Owner occupies stance, one read only"));
            var stopped = new SpikePassageCheck(subject, "reading", earlier, observed);
            stopped.stop(subject);
            helper.assertTrue(stopped.check(subject, "reading", 0, 0) == null &&
                new SpikePassageCheck(subject, "reading", earlier, observed).check(subject, "other", 0, 0) == null &&
                new SpikePassageCheck(subject, "reading", earlier - 300_000, observed).check(subject, "reading", 0, 0) == null &&
                new SpikePassageCheck(subject, "reading", earlier, observed).check(subject, "reading", 0, 2) == null,
                Component.literal("No check after Stop, mismatched reading, expiry or unknown control"));
            var changed = new SpikePassageCheck(subject, "reading", earlier, observed);
            useFixtureLever(helper, subject, decoy);
            helper.assertTrue(changed.check(subject, "reading", 0, 1) == null, Component.literal("Withdraw stale control list"));
            var unchanged = new JsonArray();
            helper.assertTrue(SpikeStorageDiscovery.observeChests(subject, false, true, unchanged).isEmpty() &&
                !level.getBlockState(pos).getValue(DoorBlock.OPEN) && !unchanged.equals(closed),
                Component.literal("A powered switch alone cannot establish access"));
            System.out.println("PASSAGE_FIXTURE decoy=" + unchanged);
            var start = net.minecraft.world.phys.Vec3.atBottomCenterOf(helper.absolutePos(new BlockPos(2, 2, 6)));
            subject.setPos(start.x, start.y, start.z);
            var later = new java.util.ArrayList<SpikeConnectedStorage.Passage>();
            var offered = new JsonArray();
            SpikeConnectedStorage.candidates(level, subject.blockPosition(), offered, later);
            var selected = new SpikePassageCheck(subject, "next", earlier, later);
            var space = selected.check(subject, "next", 0, 1);
            helper.assertTrue(unchanged.equals(offered) && space != null && space.get("vacant").getAsBoolean() &&
                space.get("steps").getAsInt() == 3 && !level.getBlockState(pos).getValue(DoorBlock.OPEN) &&
                new SpikePassageCheck(subject, "next", earlier, later).check(subject, "next", 0, 0) == null,
                Component.literal("Only check the off lever, no actuation"));
            System.out.println("PASSAGE_CHECK vacant=" + space + " occupied=" + occupied);
            var back = net.minecraft.world.phys.Vec3.atBottomCenterOf(helper.absolutePos(new BlockPos(5, 2, 6)));
            subject.setPos(back.x, back.y, back.z);
            helper.assertTrue(new SpikePassageCheck(subject, "next", earlier, later).check(subject, "next", 0, 1) == null,
                Component.literal("Cannot substitute a different approach"));
            useFixtureLever(helper, subject, near);
            var open = new JsonArray();
            var reached = SpikeStorageDiscovery.observeChests(subject, false, true, open);
            helper.assertTrue(level.getBlockState(pos).getValue(DoorBlock.OPEN) && open.isEmpty() &&
                reached.size() == 1 && reached.get(0).getAsJsonObject().getAsJsonObject("items")
                    .get("minecraft:cobblestone").getAsInt() == 20, Component.literal("Reobserve after actual opening"));
            helper.setBlock(new BlockPos(7, 2, 6), Blocks.STONE);
            helper.assertTrue(SpikeStorageDiscovery.observeChests(subject, false, true, new JsonArray()).isEmpty(),
                Component.literal("An open door does not imply standing room"));
            helper.setBlock(new BlockPos(7, 2, 6), Blocks.AIR);
            useFixtureLever(helper, subject, near);
            helper.assertTrue(!level.getBlockState(pos).getValue(DoorBlock.OPEN) &&
                SpikeStorageDiscovery.observeChests(subject, false, true, new JsonArray()).isEmpty(),
                Component.literal("Reclosing the door withdraws the observation"));
            System.out.println("PASSAGE_COUNTS closed=0 decoy=0 open=20 obstructed=0 reclosed=0");
        } finally { CompanionGameTestPlayers.remove(helper, subject); }
        helper.succeed();
    }

    // Only the disposable test player changes the world. No control use in the discovery adapter.
    private static void useFixtureLever(GameTestHelper helper, ServerPlayer subject, BlockPos relative) {
        var level = helper.getLevel();
        var pos = helper.absolutePos(relative);
        var point = level.getBlockState(pos).getShape(level, pos).bounds().move(pos).getCenter();
        var hit = level.clip(new ClipContext(subject.getEyePosition(), point,
            ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, subject));
        if (!hit.getBlockPos().equals(pos) || !subject.canInteractWithBlock(pos, 0) ||
            !subject.gameMode.useItemOn(subject, level, ItemStack.EMPTY,
                net.minecraft.world.InteractionHand.MAIN_HAND, hit).consumesAction())
            throw new AssertionError("Fixture could not reach lever " + relative);
    }

    @GameTest(maxTicks = 40, skyAccess = false, structure = GUARD_ARENA, environment = QUIET_GUARD)
    public void connectedObservationRequiresOpenChestFrontAndContinuousFloor(GameTestHelper helper) {
        var level = helper.getLevel();
        for (int x = 1; x <= 16; x++) {
            int y = 1 + Math.clamp(x - 4, 0, 3);
            helper.setBlock(new BlockPos(x, y, 6), x >= 5 && x <= 7
                ? Blocks.STONE_STAIRS.defaultBlockState().setValue(net.minecraft.world.level.block.StairBlock.FACING, Direction.EAST)
                : Blocks.STONE.defaultBlockState());
        }
        var start = new BlockPos(2, 2, 6);
        var destination = new BlockPos(3, 2, 5);
        var partial = new BlockPos(4, 2, 5);
        var supply = new BlockPos(10, 5, 5);
        var sealed = new BlockPos(13, 5, 5);
        var outside = new BlockPos(16, 5, 5);
        for (var chest : List.of(destination, partial, supply, sealed, outside))
            helper.setBlock(chest, Blocks.CHEST.defaultBlockState().setValue(ChestBlock.FACING, Direction.SOUTH));
        for (var chest : List.of(partial, supply, sealed, outside))
            ((ChestBlockEntity) level.getBlockEntity(helper.absolutePos(chest))).setItem(0,
                new ItemStack(Items.COBBLESTONE, chest.equals(partial) ? 5 : chest.equals(supply) ? 20 : 64));
        var barrier = new BlockPos(11, 5, 6);
        helper.setBlock(barrier, Blocks.STONE);
        var origin = helper.absolutePos(start);
        var owner = CompanionGameTestPlayers.add(helper, "study-counts", start);
        owner.gameMode.changeGameModeForPlayer(net.minecraft.world.level.GameType.SURVIVAL);
        var local = SpikeStorageDiscovery.observeChests(owner, false, false, new JsonArray());
        var connected = SpikeStorageDiscovery.observeChests(owner, false, true, new JsonArray());
        helper.assertTrue(local.size() == 2 && connected.size() == 3 &&
            local.toString().contains("\"minecraft:cobblestone\":5") &&
            connected.toString().contains("\"minecraft:cobblestone\":20") &&
            !connected.toString().contains("\"minecraft:cobblestone\":64"),
            Component.literal("Withhold sealed and out-of-range supplies from the connected inventory"));
        System.out.println("CONNECTED_FIXTURE local=" + local);
        System.out.println("CONNECTED_FIXTURE connected=" + connected);
        CompanionGameTestPlayers.remove(helper, owner);
        var first = SpikeConnectedStorage.candidates(level, origin);
        helper.assertTrue(first.contains(helper.absolutePos(destination)) && first.contains(helper.absolutePos(supply)) &&
            !first.contains(helper.absolutePos(sealed)) && !first.contains(helper.absolutePos(outside)),
            Component.literal("Only connected chest fronts belong in a continued search"));
        helper.setBlock(barrier, Blocks.AIR);
        var open = SpikeConnectedStorage.candidates(level, origin);
        helper.assertTrue(open.contains(helper.absolutePos(sealed)) && !open.contains(helper.absolutePos(outside)) &&
            SpikeConnectedStorage.candidates(level, helper.absolutePos(supply.south())).contains(helper.absolutePos(destination)),
            Component.literal("Recheck both directions and the range bound against current geometry"));
        helper.setBlock(new BlockPos(6, 3, 6), Blocks.AIR);
        helper.assertTrue(!SpikeConnectedStorage.candidates(level, origin).contains(helper.absolutePos(supply)),
            Component.literal("A gap in the floor must withhold the upper inventory"));
        helper.succeed();
    }

    @GameTest(maxTicks = 60, skyAccess = false, structure = GUARD_ARENA, environment = QUIET_GUARD)
    public void processorSeparatesVisibilityFromClearance(GameTestHelper helper) {
        new PassageInvestigationFixture(helper, false).checkBoundaries();
    }

    @GameTest(maxTicks = 80, skyAccess = false, structure = GUARD_ARENA, environment = QUIET_GUARD)
    public void processorStopsOnOccupiedStance(GameTestHelper helper) {
        new PassageInvestigationFixture(helper, false, PassageInvestigationFixture.Start.INVESTIGATE).occupiedStance();
    }

    @GameTest(maxTicks = 440, skyAccess = false, structure = GUARD_ARENA, environment = QUIET_GUARD)
    public void passageInvestigationKeepsOneActor(GameTestHelper helper) {
        new PassageInvestigationFixture(helper, false, PassageInvestigationFixture.Start.INVESTIGATE).run();
    }

    @GameTest(maxTicks = 440, skyAccess = false, structure = GUARD_ARENA, environment = QUIET_GUARD)
    public void passageInvestigationMirrored(GameTestHelper helper) {
        new PassageInvestigationFixture(helper, true, PassageInvestigationFixture.Start.INVESTIGATE).run();
    }

    @GameTest(maxTicks = 100, skyAccess = false, structure = GUARD_ARENA, environment = QUIET_GUARD)
    public void passageWalkStopsBeforeControl(GameTestHelper helper) {
        new PassageInvestigationFixture(helper, false, PassageInvestigationFixture.Start.INVESTIGATE).stopDuringWalk();
    }

    @GameTest(maxTicks = 200, skyAccess = false, structure = GUARD_ARENA, environment = WALK_SIGNAL)
    public void passageControllerUsesOneAuthenticatedOffer(GameTestHelper helper) {
        new PassageInvestigationFixture(helper, false).authenticatedWalk(false);
    }

    @GameTest(maxTicks = 200, skyAccess = false, structure = GUARD_ARENA, environment = WALK_SIGNAL)
    public void passageControllerStopsOnCancel(GameTestHelper helper) {
        new PassageInvestigationFixture(helper, false).authenticatedWalk(true);
    }

    @GameTest(maxTicks = 210, skyAccess = false, structure = GUARD_ARENA, environment = WALK_SIGNAL)
    public void observationWalkLost(GameTestHelper helper) {
        new PassageInvestigationFixture(helper, false).observationWalk(PassageInvestigationFixture.ObservationCase.LOST);
    }

    @GameTest(maxTicks = 210, skyAccess = false, structure = GUARD_ARENA, environment = WALK_SIGNAL)
    public void observationWalkStep(GameTestHelper helper) {
        new PassageInvestigationFixture(helper, false).observationWalk(PassageInvestigationFixture.ObservationCase.STEP);
    }

    @GameTest(maxTicks = 210, skyAccess = false, structure = GUARD_ARENA, environment = WALK_SIGNAL)
    public void observationWalkNearPlayer(GameTestHelper helper) {
        new PassageInvestigationFixture(helper, false).observationWalk(PassageInvestigationFixture.ObservationCase.NEAR_PLAYER);
    }

    @GameTest(maxTicks = 210, skyAccess = false, structure = GUARD_ARENA, environment = WALK_SIGNAL)
    public void observationWalkInterrupt(GameTestHelper helper) {
        new PassageInvestigationFixture(helper, false).observationWalk(PassageInvestigationFixture.ObservationCase.INTERRUPT);
    }

    @GameTest(maxTicks = 210, skyAccess = false, structure = GUARD_ARENA, environment = WALK_SIGNAL)
    public void observationWalkTransient(GameTestHelper helper) {
        new PassageInvestigationFixture(helper, false).observationWalk(PassageInvestigationFixture.ObservationCase.TRANSIENT);
    }

    @GameTest(maxTicks = 210, skyAccess = false, structure = GUARD_ARENA, environment = WALK_INPUT)
    public void observationWalkDisplaced(GameTestHelper helper) {
        new PassageInvestigationFixture(helper, false).observationWalk(PassageInvestigationFixture.ObservationCase.DISPLACED);
    }

    @GameTest(maxTicks = 210, skyAccess = false, structure = GUARD_ARENA, environment = WALK_INPUT)
    public void observationWalkOneTick(GameTestHelper helper) {
        new PassageInvestigationFixture(helper, false).observationWalk(PassageInvestigationFixture.ObservationCase.SHORT);
    }

    @GameTest(maxTicks = 210, skyAccess = false, structure = GUARD_ARENA, environment = WALK_INPUT)
    public void observationWalkTooLong(GameTestHelper helper) {
        new PassageInvestigationFixture(helper, false).observationWalk(PassageInvestigationFixture.ObservationCase.EXCESSIVE);
    }

    @GameTest(maxTicks = 210, skyAccess = false, structure = GUARD_ARENA, environment = WALK_INPUT)
    public void observationWalkNoTicks(GameTestHelper helper) {
        new PassageInvestigationFixture(helper, false).observationWalk(PassageInvestigationFixture.ObservationCase.BARE);
    }

    @GameTest(maxTicks = 210, skyAccess = false, structure = GUARD_ARENA, environment = WALK_INPUT)
    public void observationWalkStopInput(GameTestHelper helper) {
        new PassageInvestigationFixture(helper, false).observationWalk(PassageInvestigationFixture.ObservationCase.STOP_INPUT);
    }

    @GameTest(maxTicks = 210, skyAccess = false, structure = GUARD_ARENA, environment = WALK_INPUT)
    public void observationWalkOutOfScope(GameTestHelper helper) {
        new PassageInvestigationFixture(helper, false).observationWalk(PassageInvestigationFixture.ObservationCase.OUT_OF_SCOPE);
    }

    @GameTest(maxTicks = 210, skyAccess = false, structure = GUARD_ARENA, environment = WALK_INPUT)
    public void observationWalkReplay(GameTestHelper helper) {
        new PassageInvestigationFixture(helper, false).observationWalk(PassageInvestigationFixture.ObservationCase.REPLAY);
    }

    @GameTest(maxTicks = 210, skyAccess = false, structure = GUARD_ARENA, environment = WALK_HELD)
    public void observationWalkOtherGrant(GameTestHelper helper) {
        new PassageInvestigationFixture(helper, false).observationWalk(PassageInvestigationFixture.ObservationCase.OTHER_GRANT);
    }

    @GameTest(maxTicks = 210, skyAccess = false, structure = GUARD_ARENA, environment = WALK_HELD)
    public void observationWalkExistingBody(GameTestHelper helper) {
        new PassageInvestigationFixture(helper, false).observationWalk(PassageInvestigationFixture.ObservationCase.RETAINED);
    }

    @GameTest(maxTicks = 210, skyAccess = false, structure = GUARD_ARENA, environment = WALK_HELD)
    public void observationWalkDiscovery(GameTestHelper helper) {
        new PassageInvestigationFixture(helper, false).observationWalk(PassageInvestigationFixture.ObservationCase.DISCOVER);
    }

    @GameTest(maxTicks = 60, skyAccess = false, structure = GUARD_ARENA, environment = WALK_HELD)
    public void observationWalkSightBoundary(GameTestHelper helper) {
        new PassageInvestigationFixture(helper, false).viewBoundaries();
    }

    @GameTest(maxTicks = 210, skyAccess = false, structure = GUARD_ARENA, environment = WALK_HELD)
    public void observationWalkStopExistingBody(GameTestHelper helper) {
        new PassageInvestigationFixture(helper, false).observationWalk(PassageInvestigationFixture.ObservationCase.RETAINED_STOP);
    }

    @GameTest(maxTicks = 210, skyAccess = false, structure = GUARD_ARENA, environment = WALK_HELD)
    public void observationWalkCargoArrived(GameTestHelper helper) {
        new PassageInvestigationFixture(helper, false).observationWalk(PassageInvestigationFixture.ObservationCase.NEW_CARGO);
    }

    @GameTest(maxTicks = 210, skyAccess = false, structure = GUARD_ARENA, environment = WALK_HELD)
    public void observationWalkNewCandidate(GameTestHelper helper) {
        new PassageInvestigationFixture(helper, false).observationWalk(PassageInvestigationFixture.ObservationCase.NEW_CANDIDATE);
    }

    @GameTest(maxTicks = 440, skyAccess = false, structure = GUARD_ARENA, environment = QUIET_GUARD)
    public void storageFromPreparedStartCrossesOpenPassage(GameTestHelper helper) {
        new PassageInvestigationFixture(helper, false, PassageInvestigationFixture.Start.TRANSFER).fromPreparedStart(false);
    }

    @GameTest(maxTicks = 440, skyAccess = false, structure = GUARD_ARENA, environment = QUIET_GUARD)
    public void storageFromPreparedStartHoldsOnClosedPassage(GameTestHelper helper) {
        new PassageInvestigationFixture(helper, false, PassageInvestigationFixture.Start.TRANSFER).fromPreparedStart(true);
    }

    @GameTest(maxTicks = 80, skyAccess = false, structure = GUARD_ARENA, environment = QUIET_GUARD)
    public void passageInvestigationRequiresFreshIndependentReview(GameTestHelper helper) {
        new PassageInvestigationFixture(helper, false).denyUnsafeUses();
    }

    @GameTest(maxTicks = 80, skyAccess = false, structure = GUARD_ARENA, environment = QUIET_GUARD)
    public void passageButtonIsOnlyATemporaryObservation(GameTestHelper helper) {
        new PassageInvestigationFixture(helper, false).buttonPulse();
    }

    @GameTest(maxTicks = 80, skyAccess = false, structure = GUARD_ARENA, environment = QUIET_GUARD)
    public void connectedPerceptionRechecksTheFrameAtTheActor(GameTestHelper helper) {
        new PassageInvestigationFixture(helper, false).frameControl();
    }

    @GameTest(maxTicks = 80, skyAccess = false, structure = GUARD_ARENA, environment = QUIET_GUARD)
    public void distinguishesOwnerInterferenceFromProximity(GameTestHelper helper) {
        new PassageInvestigationFixture(helper, false).ownerContact();
    }

    @GameTest(maxTicks = 80, skyAccess = false, structure = GUARD_ARENA, environment = QUIET_GUARD)
    public void distinguishesSensorPredictionsFromShapeContacts(GameTestHelper helper) {
        new PassageInvestigationFixture(helper, false).engineReadings();
    }

    private enum Steps { UP, DOWN, STOP, MISSING, DISCONNECTED, PASSAGE, RECLOSED }

    @GameTest(maxTicks = 260, skyAccess = false, structure = GUARD_ARENA, environment = STORAGE_FOOTING)
    public void storageCarriesThroughOpenPassage(GameTestHelper helper) {
        verifyStorageFooting(helper, false, true, Steps.PASSAGE);
    }

    @GameTest(maxTicks = 260, skyAccess = false, structure = GUARD_ARENA, environment = STORAGE_FOOTING)
    public void storageReclosedPassageRetainsCargo(GameTestHelper helper) {
        verifyStorageFooting(helper, false, true, Steps.RECLOSED);
    }

    @GameTest(maxTicks = 260, skyAccess = false, structure = GUARD_ARENA, environment = STORAGE_FOOTING)
    public void storageCarriesExactBatchUpStairs(GameTestHelper helper) {
        verifyStorageFooting(helper, false, true, Steps.UP);
    }

    @GameTest(maxTicks = 260, skyAccess = false, structure = GUARD_ARENA, environment = STORAGE_FOOTING)
    public void storageCarriesExactBatchDownStairs(GameTestHelper helper) {
        verifyStorageFooting(helper, false, true, Steps.DOWN);
    }

    @GameTest(maxTicks = 260, skyAccess = false, structure = GUARD_ARENA, environment = STORAGE_FOOTING)
    public void storageStopDuringDescentRetainsCargo(GameTestHelper helper) {
        verifyStorageFooting(helper, true, true, Steps.STOP);
    }

    @GameTest(maxTicks = 260, skyAccess = false, structure = GUARD_ARENA, environment = STORAGE_FOOTING)
    public void storageMissingTreadHoldsBeforeDelivery(GameTestHelper helper) {
        verifyStorageFooting(helper, false, true, Steps.MISSING);
    }

    @GameTest(maxTicks = 260, skyAccess = false, structure = GUARD_ARENA, environment = STORAGE_FOOTING)
    public void storageLostConnectionDuringDescentDoesNotRestart(GameTestHelper helper) {
        verifyStorageFooting(helper, false, true, Steps.DISCONNECTED);
    }

    private static void verifyStorageFooting(GameTestHelper helper, boolean stop, boolean exact) {
        verifyStorageFooting(helper, stop, exact, null);
    }

    private static void verifyStorageFooting(GameTestHelper helper, boolean stop, boolean exact, Steps steps) {
        var level = helper.getLevel();
        java.util.function.IntUnaryOperator height = x -> steps == null ? 2 :
            2 + Math.clamp((steps == Steps.UP ? x : 16 - x) - 6, 0, 3);
        for (int x = 0; x < 18; x++) for (int z = 2; z <= 13; z++) {
            for (int y = 1; y < height.applyAsInt(x); y++)
                helper.setBlock(new BlockPos(x, y, z), steps == null && x >= 8 && x <= 10 && z >= 6 && z <= 8
                    ? Blocks.SLIME_BLOCK : Blocks.STONE);
            if (steps != null && x >= 7 && x <= 9)
                helper.setBlock(new BlockPos(x, height.applyAsInt(x) - 1, z),
                    Blocks.STONE_STAIRS.defaultBlockState().setValue(net.minecraft.world.level.block.StairBlock.FACING,
                        steps == Steps.UP ? Direction.EAST : Direction.WEST));
        }
        var doorway = new BlockPos(11, 2, 7);
        if (steps == Steps.PASSAGE || steps == Steps.RECLOSED) {
            for (int z = 2; z <= 13; z++) if (z != 7)
                for (int y = 2; y <= 5; y++) helper.setBlock(new BlockPos(11, y, z), Blocks.STONE);
            var lower = Blocks.IRON_DOOR.defaultBlockState().setValue(DoorBlock.FACING, Direction.EAST);
            level.setBlock(helper.absolutePos(doorway), lower, 18);
            level.setBlock(helper.absolutePos(doorway.above()), lower.setValue(DoorBlock.HALF, DoubleBlockHalf.UPPER), 18);
            helper.setBlock(doorway.north(), Blocks.REDSTONE_BLOCK);
            if (!level.getBlockState(helper.absolutePos(doorway)).getValue(DoorBlock.OPEN))
                throw new AssertionError("Missing powered passage");
        }
        var chests = new java.util.HashMap<String, CompanionResidentChestTransfer.Target>();
        for (var row : java.util.Map.of("from", 4, "end", 12).entrySet()) {
            var pos = new BlockPos(row.getValue(), height.applyAsInt(row.getValue()), 5);
            helper.setBlock(pos, Blocks.CHEST);
            chests.put(row.getKey(), new CompanionResidentChestTransfer.Target(helper.absolutePos(pos),
                null, helper.absolutePos(pos.south(2)), (ChestBlock) Blocks.CHEST));
        }
        var source = (ChestBlockEntity) level.getBlockEntity(chests.get("from").anchor());
        var end = (ChestBlockEntity) level.getBlockEntity(chests.get("end").anchor());
        int amount = exact ? 10 : 1;
        int available = exact ? 64 : 1;
        source.setItem(0, new ItemStack(Items.COBBLESTONE, available));
        var actor = helper.spawn(HelixCompanionSpikeMod.SPIKE_COMPANION, new BlockPos(4, height.applyAsInt(4), 7));
        var owner = CompanionGameTestPlayers.add(helper,
            steps != null ? "st-" + steps : exact ? "floor-count" : stop ? "floor-stop" : "floor-wall",
            steps != null ? new BlockPos(5, height.applyAsInt(5), 12) : new BlockPos(8, 2, 12));
        owner.gameMode.changeGameModeForPlayer(net.minecraft.world.level.GameType.SURVIVAL);
        long expiry = level.getGameTime() + 250;
        String job = UUID.randomUUID().toString();
        var presence = new CompanionPresenceRuntime(new CompanionPresenceRuntime.Profile(
            "companion:floor", "account:resident", "subject:resident", "beneficiary:resident",
            "resident.minecraft.companion-custody.v1", "sha256:resident"), actor, level,
            "incarnation:" + job, "epoch:" + job, expiry);
        presence.admit("actor-lease:" + job, "effect-lease:" + job);
        var policy = new CompanionResidentStorageSortPolicy(chests, List.of(
            new CompanionResidentStorageSortPolicy.Rule("minecraft:cobblestone", List.of("from"), "end")), 1);
        var min = helper.absolutePos(new BlockPos(0, 1, 2));
        var max = helper.absolutePos(new BlockPos(17, steps == null ? 5 : 8, 11));
        if (exact) {
            var wire = com.google.gson.JsonParser.parseString("""
                {"rules":[{"item":"minecraft:cobblestone","sources":["from"],"destination":"end"}],
                 "max_batches":1,"rank_sources_with_responses":true,
                 "exact_batch_v1":{"count":10,"source_before":64}}
                """).getAsJsonObject();
            var targets = new JsonArray();
            chests.forEach((id, target) -> {
                var row = new JsonObject();
                row.addProperty("id", id);
                var spec = new JsonObject();
                spec.add("anchor", position(target.anchor()));
                spec.add("approach", position(target.approach()));
                spec.addProperty("block", "minecraft:chest");
                row.add("target", spec);
                targets.add(row);
            });
            wire.add("chests", targets);
            policy = CompanionResidentStorageSortPolicy.read(wire, min, max);
            source.setItem(0, new ItemStack(Items.COBBLESTONE, 5));
            if (!policy.survey(level, null, Set.of()).choices().isEmpty())
                throw new AssertionError("Offered a partial transfer after a shortage");
            source.setItem(1, new ItemStack(Items.COBBLESTONE, available - 5));
            if (policy.survey(level, null, Set.of()).choices().size() != 1)
                throw new AssertionError("Missed the sufficient stack behind a small one");
            source.clearContent();
            source.setItem(0, new ItemStack(Items.COBBLESTONE, available));
            end.setItem(0, new ItemStack(Items.DIRT, 1));
            if (!policy.survey(level, null, Set.of()).choices().isEmpty())
                throw new AssertionError("Accepted a changed empty destination");
            end.clearContent();
        }
        var area = new CompanionResidentStorageSearch(level.dimension().location().toString(),
            min, max, exact ? 1 : 6, policy);
        var scope = new CompanionResidentNativeSession.Scope(job, "review:floor", "world:floor",
            level.getServer().getWorldData().getLevelName(), area.dimension(), presence.incarnationId(),
            owner.getUUID(), helper.absolutePos(new BlockPos(0, 1, 12)), helper.absolutePos(new BlockPos(1, 4, 13)),
            System.currentTimeMillis() + 45_000, expiry, Set.of(CompanionResidentNativeSession.Capability.INVENTORY),
            null, null, area);
        var session = new CompanionResidentNativeSession(level, owner, presence,
            new CompanionInventoryCustody(presence), scope, System::currentTimeMillis);
        var reply = new JsonObject();
        var sort = new JsonObject();
        sort.addProperty("item", "minecraft:cobblestone");
        sort.add("excluded", new JsonArray());
        sort.addProperty("settled", 0);
        reply.add("sort", sort);
        var lost = new AtomicInteger();
        var ticks = new AtomicInteger();
        var crossings = new AtomicInteger();
        reply.addProperty("measure_approach_v1", true);
        helper.startSequence().thenIdle(5).thenExecute(() -> {
            var batch = session.sortStorage(owner, job, reply).getAsJsonObject("offer");
            batch.addProperty("number", 1);
            sort.add("batch", batch);
            var receipt = stepStorageSort(helper, session, owner, job, reply, "withdraw");
            batch.addProperty("pickup", receipt.get("evidence").getAsString());
        }).thenWaitUntil(() -> {
            session.maintainStorageSort(true);
            if ((steps == Steps.PASSAGE || steps == Steps.RECLOSED) &&
                actor.blockPosition().equals(helper.absolutePos(doorway))) {
                if (!level.getBlockState(helper.absolutePos(doorway)).getValue(DoorBlock.OPEN) ||
                    actor.canonicalInventory().countItem(Items.COBBLESTONE) != amount)
                    throw new AssertionError("Unverified crossing");
                crossings.incrementAndGet();
            }
            if (!actor.onGround()) {
                if (!actor.getNavigation().isDone() || actor.canonicalInventory().countItem(Items.COBBLESTONE) != amount)
                    throw new AssertionError("Lost contact without releasing steering or retaining custody");
                if (lost.incrementAndGet() == 1) {
                    if (stop) {
                        session.stopForOwner(owner);
                        return;
                    }
                    if (steps == Steps.DISCONNECTED) {
                        session.maintainStorageSort(false);
                    } else if (steps == Steps.RECLOSED) {
                        helper.setBlock(doorway.north(), Blocks.STONE);
                        if (level.getBlockState(helper.absolutePos(doorway)).getValue(DoorBlock.OPEN))
                            throw new AssertionError("Expected passage to close");
                    } else if (steps == Steps.MISSING) {
                        for (int x = 7; x <= 9; x++) for (int z = 6; z <= 8; z++)
                            helper.setBlock(new BlockPos(x, height.applyAsInt(x) - 1, z), Blocks.AIR);
                    } else if (steps == null) {
                        for (int z = 6; z <= 8; z++) for (int y = 2; y <= 3; y++)
                            helper.setBlock(new BlockPos(10, y, z), Blocks.STONE);
                    }
                }
            }
            helper.assertTrue(ticks.incrementAndGet() % 5 == 0, Component.literal("Between storage polls"));
            if ((steps == Steps.MISSING || steps == Steps.DISCONNECTED || steps == Steps.RECLOSED) && lost.get() > 0) {
                reply.addProperty("lease_until_ms", System.currentTimeMillis() + 1_000);
                var result = session.sortStorage(owner, job, reply);
                helper.assertTrue(result != null && "sort_hold".equals(result.get("kind").getAsString()),
                    Component.literal("A missing stair or disconnect must revoke the approach"));
                session.stopForOwner(owner);
                return;
            }
            var deposit = stepStorageSort(helper, session, owner, job, reply, "deposit");
            if (stop || !actor.onGround() || lost.get() == 0) throw new AssertionError("Unverified recovery");
            var report = deposit.getAsJsonObject("approach_v1");
            if (report == null || report.get("start_tick").getAsLong() >= level.getGameTime() ||
                report.get("deposit_tick").getAsLong() != level.getGameTime() ||
                report.get("contact_pauses").getAsInt() <= 0 || report.get("path_starts").getAsInt() < 2)
                throw new AssertionError("Missing measured recovery");
            if (stepStorageSort(helper, session, owner, job, reply, "deposit").has("approach_v1"))
                throw new AssertionError("A retained receipt cannot time a new approach");
            System.out.println("STORAGE_APPROACH " + report);
            session.stopForOwner(owner);
        }).thenIdle(3).thenExecute(() -> {
            try {
                session.sortStorage(owner, job, reply);
                throw new AssertionError("Accepted late storage reply after Stop");
            } catch (IllegalStateException refused) {
                if (!"resident_storage_sort_unavailable".equals(refused.getMessage())) throw refused;
            }
            boolean retained = stop || steps == Steps.MISSING || steps == Steps.DISCONNECTED || steps == Steps.RECLOSED;
            if (steps == Steps.PASSAGE || steps == Steps.RECLOSED) {
                if ((crossings.get() > 0) != (steps == Steps.PASSAGE)) throw new AssertionError("Unexpected passage");
                System.out.println("PASSAGE_MOTION " + steps + " crossing_ticks=" + crossings.get());
            }
            helper.assertTrue(session.stopped() && actor.getNavigation().isDone() && lost.get() > 0 &&
                source.countItem(Items.COBBLESTONE) == available - amount && end.countItem(Items.COBBLESTONE) == (retained ? 0 : amount) &&
                actor.canonicalInventory().countItem(Items.COBBLESTONE) == (retained ? amount : 0),
                Component.literal("Keep exact custody after losing contact and stopping"));
            if (steps != null) System.out.println("STORAGE_STAIRS " + steps + " source=" +
                source.countItem(Items.COBBLESTONE) + " cargo=" + actor.canonicalInventory().countItem(Items.COBBLESTONE) +
                " destination=" + end.countItem(Items.COBBLESTONE) + " stopped=" + session.stopped());
            presence.cleanup("cleanup:" + job, "done", true);
            CompanionGameTestPlayers.remove(helper, owner);
        }).thenSucceed();
    }

    private static JsonObject stepStorageSort(GameTestHelper helper, CompanionResidentNativeSession session, ServerPlayer owner,
        String job, JsonObject reply, String leg) {
        reply.addProperty("lease_until_ms", System.currentTimeMillis() + 1_000);
        JsonObject step = session.sortStorage(owner, job, reply);
        helper.assertTrue(step != null, Component.literal("Waiting for Spike to finish the checked " + leg));
        if (!"sort_receipt".equals(step.get("kind").getAsString()) || !leg.equals(step.get("leg").getAsString()))
            throw new AssertionError("Unexpected storage step: " + step);
        return step;
    }

    @GameTest(maxTicks = 80, skyAccess = false)
    public void storageBatchesKeepExactCustodyAcrossThreeChests(GameTestHelper helper) {
        var level = helper.getLevel();
        var block = (ChestBlock) Blocks.CHEST;
        var targets = java.util.stream.IntStream.of(3, 5, 7).mapToObj(x -> {
            var local = new BlockPos(x, 1, 3);
            helper.setBlock(local, block);
            return new CompanionResidentChestTransfer.Target(helper.absolutePos(local), null,
                helper.absolutePos(local.south(2)), block);
        }).toList();
        var source = (ChestBlockEntity) level.getBlockEntity(targets.get(0).anchor());
        var destination = (ChestBlockEntity) level.getBlockEntity(targets.get(1).anchor());
        var secondSource = (ChestBlockEntity) level.getBlockEntity(targets.get(2).anchor());
        source.setItem(0, new ItemStack(Items.COBBLESTONE, 12));
        var enchantments = level.registryAccess().lookupOrThrow(net.minecraft.core.registries.Registries.ENCHANTMENT);
        var stored = new net.minecraft.world.item.enchantment.ItemEnchantments.Mutable(
            net.minecraft.world.item.enchantment.ItemEnchantments.EMPTY);
        stored.set(enchantments.getOrThrow(net.minecraft.world.item.enchantment.Enchantments.UNBREAKING), 1);
        var book = new ItemStack(Items.ENCHANTED_BOOK);
        book.set(net.minecraft.core.component.DataComponents.STORED_ENCHANTMENTS, stored.toImmutable());
        source.setItem(4, book.copy());
        destination.setItem(3, book.copy());
        var changedBook = book.copy();
        changedBook.set(net.minecraft.core.component.DataComponents.CUSTOM_NAME, Component.literal("Keep this book"));
        destination.setItem(1, new ItemStack(Items.COBBLESTONE, 61));
        var namedBlock = new ItemStack(Items.COBBLESTONE);
        namedBlock.set(net.minecraft.core.component.DataComponents.CUSTOM_NAME, Component.literal("Keep this block"));
        secondSource.setItem(0, namedBlock.copy());
        secondSource.setItem(1, new ItemStack(Items.COBBLESTONE, 7));
        var actor = helper.spawn(HelixCompanionSpikeMod.SPIKE_COMPANION, new BlockPos(3, 1, 5));
        actor.canonicalInventory().setItem(0, new ItemStack(Items.IRON_INGOT, 2));
        long expires = level.getGameTime() + 70;
        String sessionId = UUID.randomUUID().toString();
        var presence = new CompanionPresenceRuntime(new CompanionPresenceRuntime.Profile(
            "companion:resident:sort", "account:resident", "subject:resident", "beneficiary:resident",
            "resident.minecraft.companion-custody.v1", "sha256:resident"), actor, level,
            "incarnation:resident:sort", "epoch:resident:sort", expires);
        presence.admit("actor-lease:sort", "effect-lease:sort");
        var custody = new CompanionInventoryCustody(presence);

        var first = CompanionResidentChestTransfer.prepareBatch(level, targets.get(0), targets.get(1),
            Items.COBBLESTONE, 5);
        helper.assertTrue(first.count() == 3 && first.reviewedSlots().destination() == 1,
            Component.literal("Preflight should fill the existing stack before using an empty slot."));
        var transfer = new CompanionResidentChestTransfer(sessionId, level, actor, custody, first);
        destination.setItem(3, changedBook.copy());
        expectStorageBatchHold("resident_chest_slots_changed", () -> transfer.advance("sort:stale",
            CompanionResidentChestTransfer.Leg.WITHDRAW, presence.issueAction("sort:stale", expires),
            custody.revision(), null));
        helper.assertTrue(source.countItem(Items.COBBLESTONE) == 12 &&
            actor.canonicalInventory().countItem(Items.COBBLESTONE) == 0,
            Component.literal("A stale destination must leave source and actor inventory untouched."));
        destination.setItem(3, book.copy());
        var pickup = transfer.advance("sort:1:withdraw", CompanionResidentChestTransfer.Leg.WITHDRAW,
            presence.issueAction("sort:1:withdraw", expires), custody.revision(), null);

        actor.setPos(Vec3.atBottomCenterOf(first.destination().approach()));
        var reconnected = new CompanionResidentChestTransfer(sessionId, level, actor, custody, first);
        destination.setItem(3, changedBook.copy());
        expectStorageBatchHold("resident_chest_slots_changed", () -> reconnected.advance("sort:changed",
            CompanionResidentChestTransfer.Leg.DEPOSIT, presence.issueAction("sort:changed", expires),
            custody.revision(), pickup.evidence(true)));
        helper.assertTrue(actor.canonicalInventory().countItem(Items.COBBLESTONE) == 3 &&
            destination.countItem(Items.COBBLESTONE) == 61,
            Component.literal("A changed destination after pickup must leave the exact batch with Spike."));
        destination.setItem(3, book.copy());
        reconnected.advance("sort:1:deposit", CompanionResidentChestTransfer.Leg.DEPOSIT,
            presence.issueAction("sort:1:deposit", expires), custody.revision(), pickup.evidence(true));
        var delivery = actor.residentChestReceipt().measuredStatus(actor, sessionId, first);
        helper.assertTrue(delivery != null && "sort:1:deposit".equals(delivery.get("effect_id").getAsString()),
            Component.literal("Recover a lost deposit reply before starting another batch."));

        var next = CompanionResidentChestTransfer.prepareBatch(level, targets.get(2), targets.get(1),
            Items.COBBLESTONE, 5);
        var second = new CompanionResidentChestTransfer(sessionId, level, actor, custody, next);
        actor.setPos(Vec3.atBottomCenterOf(next.source().approach()));
        second.advance("sort:2:withdraw", CompanionResidentChestTransfer.Leg.WITHDRAW,
            presence.issueAction("sort:2:withdraw", expires), custody.revision(), null);
        actor.setPos(Vec3.atBottomCenterOf(next.destination().approach()));
        second.advance("sort:2:deposit", CompanionResidentChestTransfer.Leg.DEPOSIT,
            presence.issueAction("sort:2:deposit", expires), custody.revision(), null);
        helper.assertTrue(source.countItem(Items.COBBLESTONE) == 9 &&
            destination.countItem(Items.COBBLESTONE) == 69 &&
            secondSource.countItem(Items.COBBLESTONE) == 3 &&
            actor.canonicalInventory().countItem(Items.COBBLESTONE) == 0 &&
            actor.canonicalInventory().countItem(Items.IRON_INGOT) == 2,
            Component.literal("Two verified batches across three chests must account for every item."));
        helper.assertTrue(ItemStack.matches(book, source.getItem(4)) &&
            ItemStack.matches(book, destination.getItem(3)) &&
            ItemStack.matches(namedBlock, secondSource.getItem(0)),
            Component.literal("Neither an enchantment nor a named block may change during a plain-item sort."));
        for (int slot = 0; slot < destination.getContainerSize(); slot++)
            destination.setItem(slot, new ItemStack(Items.STICK, 64));
        expectStorageBatchHold("resident_chest_destination_full", () ->
            CompanionResidentChestTransfer.prepareBatch(level, targets.get(0), targets.get(1), Items.COBBLESTONE, 5));
        var exact = new CompanionResidentChestTransfer.Plan(first.source(), first.destination(),
            Items.COBBLESTONE, 5, 9, 0);
        var legacy = new CompanionResidentChestTransfer(sessionId, level, actor, custody, exact);
        actor.setPos(Vec3.atBottomCenterOf(exact.source().approach()));
        expectStorageBatchHold("resident_chest_destination_full", () ->
            legacy.advance("sort:full", CompanionResidentChestTransfer.Leg.WITHDRAW,
                presence.issueAction("sort:full", expires), custody.revision(), null));
        helper.assertTrue(source.countItem(Items.COBBLESTONE) == 9 &&
            actor.canonicalInventory().countItem(Items.COBBLESTONE) == 0,
            Component.literal("A full chest must be detected before Spike picks up the batch."));
        presence.cleanup("sort:cleanup", "completed", true);
        helper.succeed();
    }

    @GameTest(maxTicks = 80, skyAccess = false)
    public void reachesReviewedDoubleChestUnderBed(GameTestHelper helper) {
        var level = helper.getLevel();
        var block = (ChestBlock) Blocks.CHEST;
        var east = block.defaultBlockState().setValue(ChestBlock.FACING, Direction.EAST);
        for (int x = 2; x <= 6; x++) {
            for (int z = 3; z <= 6; z++) helper.setBlock(new BlockPos(x, 0, z), Blocks.OBSIDIAN);
            if (x > 5) continue;
            var far = new BlockPos(x, 1, 3);
            helper.setBlock(far, east.setValue(ChestBlock.TYPE, ChestType.LEFT));
            helper.setBlock(far.south(), east.setValue(ChestBlock.TYPE, ChestType.RIGHT));
            if (x <= 3) {
                var bed = Blocks.RED_BED.defaultBlockState()
                    .setValue(net.minecraft.world.level.block.BedBlock.FACING, Direction.SOUTH);
                helper.setBlock(far.above(), bed.setValue(net.minecraft.world.level.block.BedBlock.PART,
                    net.minecraft.world.level.block.state.properties.BedPart.FOOT));
                helper.setBlock(far.south().above(), bed.setValue(net.minecraft.world.level.block.BedBlock.PART,
                    net.minecraft.world.level.block.state.properties.BedPart.HEAD));
            } else {
                helper.setBlock(far.above(), east.setValue(ChestBlock.TYPE, ChestType.LEFT));
                helper.setBlock(far.south().above(), east.setValue(ChestBlock.TYPE, ChestType.RIGHT));
            }
        }
        var sourcePosition = new BlockPos(3, 1, 3);
        var destinationPosition = new BlockPos(5, 1, 3);
        var source = new CompanionResidentChestTransfer.Target(helper.absolutePos(sourcePosition),
            helper.absolutePos(sourcePosition.south()), helper.absolutePos(sourcePosition.south(2)), block);
        var destination = new CompanionResidentChestTransfer.Target(helper.absolutePos(destinationPosition),
            helper.absolutePos(destinationPosition.south()), helper.absolutePos(destinationPosition.south(2)), block);
        var sourceChest = (ChestBlockEntity) level.getBlockEntity(source.anchor());
        var destinationChest = (ChestBlockEntity) level.getBlockEntity(destination.partner());
        for (int slot = 0; slot < 3; slot++) sourceChest.setItem(slot, new ItemStack(Items.MUD, 5));
        destinationChest.setItem(0, new ItemStack(Items.MUD, 64));
        var actor = helper.spawn(HelixCompanionSpikeMod.SPIKE_COMPANION, sourcePosition.south(2));
        actor.setPos(Vec3.atLowerCornerOf(source.approach()).add(0.899, 0, 0.480));
        long expires = level.getGameTime() + 60;
        var presence = new CompanionPresenceRuntime(new CompanionPresenceRuntime.Profile(
            "companion:resident:stacked-source", "account:resident", "subject:resident", "beneficiary:resident",
            "resident.minecraft.companion-custody.v1", "sha256:resident"), actor, level,
            "incarnation:resident:stacked-source", "epoch:resident:stacked-source", expires);
        presence.admit("actor-lease:stacked-source", "effect-lease:stacked-source");
        var custody = new CompanionInventoryCustody(presence);
        var plan = CompanionResidentChestTransfer.prepareBatch(level, source, destination, Items.MUD, 5);
        var transfer = new CompanionResidentChestTransfer(UUID.randomUUID().toString(), level, actor, custody, plan);
        var pickup = transfer.advance("sort:stacked-source:withdraw", CompanionResidentChestTransfer.Leg.WITHDRAW,
            presence.issueAction("sort:stacked-source:withdraw", expires), custody.revision(), null);
        helper.assertTrue(pickup.actorAfter() == 5 && sourceChest.countItem(Items.MUD) == 10,
            Component.literal("Spike must withdraw exactly one stack from the reachable double chest under the bed."));
        presence.cleanup("storage-sort:stacked-source", "completed", true);
        helper.succeed();
    }

    private static void expectStorageBatchHold(String reason, Runnable action) {
        try {
            action.run();
            throw new AssertionError("A stale storage batch was executed");
        } catch (IllegalStateException blocked) {
            if (!reason.equals(blocked.getMessage())) throw blocked;
        }
    }

    @GameTest(maxTicks = 80, skyAccess = false)
    public void chestStorageSearchCountsBothHalvesWithoutTouchingOtherChests(GameTestHelper helper) {
        var level = helper.getLevel();
        var first = new BlockPos(4, 1, 3);
        var state = Blocks.TRAPPED_CHEST.defaultBlockState().setValue(ChestBlock.TYPE, ChestType.LEFT);
        var second = first.relative(ChestBlock.getConnectedDirection(state));
        var single = new BlockPos(7, 1, 6);
        var blocked = new BlockPos(3, 1, 6);
        helper.setBlock(first, state);
        helper.setBlock(second, state.setValue(ChestBlock.TYPE, ChestType.RIGHT));
        helper.setBlock(single, Blocks.CHEST);
        helper.setBlock(blocked, Blocks.CHEST);
        helper.setBlock(blocked.above(), Blocks.STONE);
        var a = (ChestBlockEntity) level.getBlockEntity(helper.absolutePos(first));
        var b = (ChestBlockEntity) level.getBlockEntity(helper.absolutePos(second));
        var c = (ChestBlockEntity) level.getBlockEntity(helper.absolutePos(single));
        var hidden = (ChestBlockEntity) level.getBlockEntity(helper.absolutePos(blocked));
        a.setItem(0, new ItemStack(Items.IRON_INGOT, 5));
        b.setItem(0, new ItemStack(Items.IRON_INGOT, 7));
        c.setItem(0, new ItemStack(Items.IRON_INGOT, 2));
        hidden.setItem(0, new ItemStack(Items.IRON_INGOT, 64));
        var search = new CompanionResidentStorageSearch(level.dimension().location().toString(),
            helper.absolutePos(new BlockPos(2, 1, 2)), helper.absolutePos(new BlockPos(8, 1, 7)), 3);
        var result = search.inspect(level, "minecraft:iron_ingot");
        var matches = result.getAsJsonArray("matches");
        int total = 0;
        for (var match : matches) total += match.getAsJsonObject().get("count").getAsInt();
        helper.assertTrue(matches.size() == 2 && total == 14 &&
            result.get("inaccessible_chests").getAsInt() == 1 &&
            a.getItem(0).getCount() == 5 && b.getItem(0).getCount() == 7 &&
            c.getItem(0).getCount() == 2 && hidden.getItem(0).getCount() == 64,
            Component.literal("Read both halves once, skip the blocked chest, and change no inventory."));
        var clipped = new CompanionResidentStorageSearch(level.dimension().location().toString(),
            helper.absolutePos(first), helper.absolutePos(first), 3).inspect(level, "minecraft:iron_ingot");
        helper.assertTrue(clipped.getAsJsonArray("matches").isEmpty() &&
            clipped.get("inaccessible_chests").getAsInt() == 1,
            Component.literal("Skip a double chest whose other half is outside the reviewed area."));
        helper.succeed();
    }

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
        var storageBox = new CompanionResidentActorPreparationInbox.SpawnBox(
            helper.absolutePos(new BlockPos(8, 1, 18)), helper.absolutePos(new BlockPos(16, 1, 20)));
        var storageTicket = new CompanionResidentActorPreparationInbox.Ticket(
            ticket.claimCode(), ticket.endpoint(), ticket.expiresAtMs(), min, max, null, storageBox);
        BlockPos storageSpawn = CompanionResidentActorPreparationPump.chooseSpawn(
            helper.getLevel(), owner, storageTicket);
        helper.assertTrue(!storageBox.contains(spawn) && storageBox.contains(storageSpawn) &&
            helper.getLevel().getBlockState(storageSpawn.below()).is(Blocks.STONE),
            Component.literal("A storage Spike starts in the reviewed aisle even if its owner is outside it."));
        CompanionGameTestPlayers.remove(helper, owner);
        helper.succeed();
    }

    @GameTest(maxTicks = 80, skyAccess = false)
    public void unavailableReviewedActorKeepsOneCancellableTicket(GameTestHelper helper) {
        ServerPlayer owner = CompanionGameTestPlayers.add(helper,
            "resident-recovery-wait-owner", new BlockPos(3, 1, 3));
        var level = helper.getLevel();
        var server = level.getServer();
        var now = new AtomicLong(System.currentTimeMillis());
        var inboxReads = new AtomicInteger();
        var actorId = UUID.randomUUID();
        var endpoint = URI.create("http://127.0.0.1:4567/api/desktop/companion-resident/actor/claim");
        BlockPos min = helper.absolutePos(BlockPos.ZERO);
        BlockPos max = helper.absolutePos(new BlockPos(2, 3, 2));
        var ticket = new CompanionResidentActorPreparationInbox.Ticket(
            "test-retained", endpoint, now.get() + 5_000, min, max, actorId);
        var inbox = new AtomicReference<>(ticket);
        var actors = new CompanionResidentPreparedActorRegistry();
        // This fixture skips the login path. Register its connection for the
        // pump's sole-player and owner Stop checks during this test only.
        var connectedPlayers = server.getPlayerList().getPlayers();
        connectedPlayers.add(owner);
        try (var pump = new CompanionResidentActorPreparationPump(actors, null,
            now::get, time -> {
                inboxReads.incrementAndGet();
                return inbox.getAndSet(null);
            })) {
            for (int tick = 0; tick < 40; tick++) pump.tick(server);
            helper.assertTrue(inboxReads.get() == 1 && actors.inspect() == null &&
                level.getEntity(actorId) == null,
                Component.literal("A missing retained actor must keep one local ticket without spawning."));
            helper.assertTrue(pump.dismissForOwner(owner, null),
                Component.literal("Owner Stop must cancel a retained ticket while the actor is unloaded."));
            for (int tick = 0; tick < 20; tick++) pump.tick(server);
            helper.assertTrue(inboxReads.get() == 2 && !pump.dismissForOwner(owner, null),
                Component.literal("A cancelled recovery ticket must stay cancelled."));

            var expiring = new CompanionResidentActorPreparationInbox.Ticket(
                "test-retained-expiry", endpoint, now.get() + 5_000, min, max, actorId);
            inbox.set(expiring);
            for (int tick = 0; tick < 20; tick++) pump.tick(server);
            now.set(expiring.expiresAtMs());
            for (int tick = 0; tick < 20; tick++) pump.tick(server);
            helper.assertTrue(inboxReads.get() == 4 && !pump.dismissForOwner(owner, null),
                Component.literal("At its original deadline the retained ticket must expire."));
        } finally {
            connectedPlayers.remove(owner);
            CompanionGameTestPlayers.remove(helper, owner);
        }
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

    @GameTest(maxTicks = 80, skyAccess = false, structure = GUARD_ARENA, environment = QUIET_GUARD)
    public void deliveredSpikeResumesGuardUntilOwnerStop(GameTestHelper helper) {
        guardAfterDelivery(helper, false, false);
    }

    @GameTest(maxTicks = 80, skyAccess = false, structure = GUARD_ARENA, environment = QUIET_GUARD)
    public void deliveredSpikeResumesInNewRoomsUntilOwnerStop(GameTestHelper helper) {
        guardAfterDelivery(helper, true, false);
    }

    @GameTest(maxTicks = 300, skyAccess = false, structure = GUARD_ARENA, environment = QUIET_GUARD)
    public void freshJobAfterOwnerStopUsesSameSpike(GameTestHelper helper) {
        guardAfterDelivery(helper, false, true);
    }

    @GameTest(maxTicks = 300, skyAccess = false, structure = GUARD_ARENA, environment = QUIET_GUARD)
    public void standingApprovalRetainsOneSpikeAcrossTwoJobs(GameTestHelper helper) {
        guardAfterDelivery(helper, false, true, true, false);
    }

    @GameTest(maxTicks = 500, skyAccess = false, structure = GUARD_ARENA, environment = QUIET_GUARD)
    public void stoppedSpikeWalksBothJobsUnderFreshStandingApproval(GameTestHelper helper) {
        guardAfterDelivery(helper, false, true, true, true);
    }

    private void guardAfterDelivery(GameTestHelper helper, boolean replaceRooms, boolean freshJob) {
        guardAfterDelivery(helper, replaceRooms, freshJob, false, false);
    }

    @GameTest(maxTicks = 500, skyAccess = false, structure = GUARD_ARENA, environment = QUIET_GUARD)
    public void idleSpikeRetriesAfterExpiredSetup(GameTestHelper helper) {
        guardAfterDelivery(helper, false, true, true, true, true);
    }

    private void guardAfterDelivery(GameTestHelper helper, boolean replaceRooms, boolean freshJob, boolean standing, boolean afterStop) {
        guardAfterDelivery(helper, replaceRooms, freshJob, standing, afterStop, false);
    }

    private void guardAfterDelivery(GameTestHelper helper, boolean replaceRooms, boolean freshJob, boolean standing, boolean afterStop, boolean retryIdle) {
        guardAfterDelivery(helper, replaceRooms, freshJob, standing, afterStop, retryIdle, null);
    }

    @GameTest(maxTicks = 300, skyAccess = false, structure = GUARD_ARENA, environment = QUIET_GUARD)
    public void timedDepositRecoversMeasuredSetupPickup(GameTestHelper helper) {
        guardAfterDelivery(helper, false, false, true, false, false, 0);
    }

    @GameTest(maxTicks = 300, skyAccess = false, structure = GUARD_ARENA, environment = QUIET_GUARD)
    public void timedDepositPreservesPreexistingCobblestone(GameTestHelper helper) {
        guardAfterDelivery(helper, false, false, true, false, false, 2);
    }

    private void guardAfterDelivery(GameTestHelper helper, boolean replaceRooms, boolean freshJob,
            boolean standing, boolean afterStop, boolean retryIdle, Integer cargoBeforePickup) {
        for (int x = 0; x <= 8; x++) for (int z = 0; z <= 8; z++)
            helper.setBlock(new BlockPos(x, 0, z), Blocks.STONE);
        var owner = CompanionGameTestPlayers.add(helper, afterStop ? "standing-after-stop" : standing ? "resident-standing" : freshJob ? "resident-new-job" :
            replaceRooms ? "resident-new-rooms" : "resident-delivery-guard", new BlockPos(3, 1, 3));
        var level = helper.getLevel();
        var server = level.getServer();
        var dimension = level.dimension().location().toString();
        var a = new BlockPos(4, 1, 4);
        var b = new BlockPos(7, 1, 4);
        var post = helper.absolutePos(new BlockPos(6, 1, 6));
        helper.setBlock(a, Blocks.CHEST);
        helper.setBlock(b, Blocks.CHEST);
        var source = (ChestBlockEntity) level.getBlockEntity(helper.absolutePos(a));
        var destination = (ChestBlockEntity) level.getBlockEntity(helper.absolutePos(b));
        source.setItem(0, new ItemStack(Items.COBBLESTONE, 5));
        String full = CompanionResidentChestTransfer.inventoryHash(level, source);
        String empty = CompanionResidentChestTransfer.inventoryHash(level, destination);
        var slots = new JsonObject();
        slots.addProperty("source", 0);
        slots.addProperty("destination", 0);
        slots.addProperty("source_hash", full);
        slots.addProperty("withdrawn_hash", empty);
        slots.addProperty("destination_hash", empty);
        slots.addProperty("deposited_hash", full);
        var plan = new JsonObject();
        for (String endpoint : List.of("source", "destination")) {
            var target = new JsonObject();
            var chest = helper.absolutePos("source".equals(endpoint) ? a : b);
            target.add("anchor", position(chest));
            target.add("approach", position(chest.south(2)));
            target.addProperty("block", "minecraft:chest");
            plan.add(endpoint, target);
        }
        var guard = new JsonObject();
        guard.add("position", position(post));
        guard.addProperty("radius", 2);
        plan.add("guard_post", guard);
        plan.add("reviewed_slots", slots);
        plan.addProperty("dimension_id", dimension);
        plan.addProperty("item", "minecraft:cobblestone");
        plan.addProperty("count", 5);
        plan.addProperty("source_before", 5);
        plan.addProperty("destination_before", 0);
        var scope = new JsonObject();
        scope.addProperty("dimension_id", dimension);
        scope.add("chest_transfer", plan);
        var capabilities = Set.of("navigate", "chest_transfer", "defend");
        var route = CompanionResidentChestTransfer.readReviewedPlan(scope, capabilities);
        var clock = new AtomicLong(System.currentTimeMillis());
        var actors = new CompanionResidentPreparedActorRegistry(clock::get);
        var host = new CompanionResidentNativeHost();
        String sessionId = UUID.randomUUID().toString();
        var playerRef = CompanionObservedPlayerRef.deriveWorldPlayer("world:guard", owner.getUUID());
        class Review {
            CompanionResidentPreparedActorRegistry.Reviewed create(String id, BlockPos at) {
                return create(id, at, sessionId, route);
            }
            CompanionResidentPreparedActorRegistry.Reviewed create(String id, BlockPos at, String jobId,
                    CompanionResidentChestTransfer.Plan jobRoute) {
                boolean renewed = replaceRooms && id.startsWith("b");
                if (standing) return new CompanionResidentPreparedActorRegistry.Reviewed(jobId,
                    "setup_contract_approval:11111111-1111-4111-8111-111111111111",
                    "world:guard", server.getWorldData().getLevelName(), dimension, "companion:guard",
                    "incarnation:guard", "room:guard", "local:guard", "source:guard", playerRef,
                    owner.getUUID(), at, jobRoute.source().anchor(), jobRoute.source().anchor(),
                    capabilities, clock.get() + 30_000, jobRoute, null, null, true);
                return new CompanionResidentPreparedActorRegistry.Reviewed(jobId, "subscriber_review:" + id,
                    "world:guard", server.getWorldData().getLevelName(), dimension, "companion:guard",
                    "incarnation:guard", renewed ? "room:next" : "room:guard", renewed ? "local:next" : "local:guard",
                    renewed ? "source:next" : "source:guard", playerRef, owner.getUUID(),
                    at, helper.absolutePos(new BlockPos(0, 1, 0)), helper.absolutePos(new BlockPos(2, 3, 2)),
                    capabilities, clock.get() + 30_000, jobRoute);
            }
            CompanionResidentNativeSession install(CompanionResidentPreparedActorRegistry.Reviewed review) {
                return install(review, plan);
            }
            CompanionResidentNativeSession install(CompanionResidentPreparedActorRegistry.Reviewed review, JsonObject jobPlan) {
                var snapshot = actors.inspect();
                var ticket = new CompanionResidentInstallInbox.Ticket("guard-" + review.reviewId(),
                    URI.create("http://127.0.0.1:4567/api/desktop/companion-resident/claim"),
                    snapshot.ticketExpected(), System.currentTimeMillis() + 30_000);
                var reply = claimReply(review, snapshot);
                reply.getAsJsonObject("scope").add("chest_transfer", jobPlan);
                return CompanionResidentNativeClaimInstaller.install(server, actors, host, ticket, reply.toString()).session();
            }
        }
        var reviews = new Review();
        var first = reviews.create("a".repeat(64), afterStop ? post : helper.absolutePos(new BlockPos(6, 1, 3)));
        SpikeCompanionEntity actor;
        if (afterStop) {
            // Seed the prior delivery at the post. Only this fixture setup positions
            // the actor. Both jobs on the new grant have to navigate every leg.
            var oldPlan = plan.deepCopy();
            oldPlan.add("source", plan.get("destination").deepCopy());
            oldPlan.add("destination", plan.get("source").deepCopy());
            var oldScope = scope.deepCopy();
            oldScope.add("chest_transfer", oldPlan);
            var oldRoute = CompanionResidentChestTransfer.readReviewedPlan(oldScope, capabilities);
            destination.setItem(0, source.removeItemNoUpdate(0));
            var old = new CompanionResidentPreparedActorRegistry.Reviewed(UUID.randomUUID().toString(),
                "subscriber_review:" + "a".repeat(64), first.worldId(), first.worldName(), dimension,
                first.companionId(), first.incarnationId(), "room:before", "local:before", "source:before",
                playerRef, owner.getUUID(), oldRoute.source().approach(), oldRoute.source().anchor(),
                oldRoute.source().anchor(), capabilities, clock.get() + 30_000, oldRoute);
            actor = actors.actorForInstall(actors.prepare(level, owner, old));
            var priorJob = reviews.install(old, oldPlan);
            priorJob.resumeAuthenticated();
            var priorPickup = priorJob.moveChestLeg("effect:old-pickup", CompanionResidentChestTransfer.Leg.WITHDRAW,
                priorJob.custodyRevision());
            actor.setPos(Vec3.atBottomCenterOf(oldRoute.destination().approach()));
            priorJob.moveChestLeg("effect:old-deposit", CompanionResidentChestTransfer.Leg.DEPOSIT,
                priorJob.custodyRevision(), priorPickup.evidence(true));
            actor.setPos(Vec3.atBottomCenterOf(post));
            priorJob.permitGuardPost(System.currentTimeMillis() + 1000);
            host.tick(server);
            var stopped = host.stopActorForOwner(owner);
            helper.assertTrue(actor.getUUID().equals(stopped) && actors.clearForOwner(owner, stopped) &&
                priorJob.stopped() && !actor.isRemoved() && actor.residentChestReceipt() != null &&
                actor.residentChestReceipt().measuredStatus(actor, old.sessionId(), oldRoute) != null,
                Component.literal("The original Spike must retain the stopped job's delivery proof."));
            requireRejected(helper, priorJob::resumeAuthenticated);
            requireRejected(helper, () -> actors.reattach(level, owner, first, stopped));
            if (retryIdle) {
                // Expired setup before pickup, with an older legitimate deposit still saved.
                var idle = new CompanionResidentPreparedActorRegistry.Reviewed(UUID.randomUUID().toString(),
                    "setup_contract_approval:33333333-3333-4333-8333-333333333333", first.worldId(), first.worldName(),
                    dimension, first.companionId(), first.incarnationId(), "room:idle", "local:idle", "source:idle",
                    playerRef, owner.getUUID(), post, route.source().anchor(), route.source().anchor(),
                    capabilities, clock.get()+1000, route, null, null, true);
                actors.reattach(level, owner, idle, stopped, null, true);
                var idleScope = new JsonObject();
                var proof = new JsonObject();
                proof.addProperty("review_id", idle.reviewId());
                proof.addProperty("session_id", idle.sessionId());
                proof.addProperty("expires_at", java.time.Instant.ofEpochMilli(idle.expiresAtMs()).toString());
                proof.addProperty("local_room_ref", idle.localRoomId());
                proof.addProperty("hosted_room_ref", idle.hostedRoomId());
                idleScope.add("previous_idle_job", proof);
                var prior = CompanionResidentActorPreparationPump.readIdleJob(idleScope);
                Runnable retry = () -> actors.reattachIdleJob(level, owner, first, stopped, prior);
                requireRejected(helper, retry);
                clock.addAndGet(1001);
                proof.addProperty("session_id", UUID.randomUUID().toString());
                requireRejected(helper, () -> actors.reattachIdleJob(level, owner, first, stopped,
                    CompanionResidentActorPreparationPump.readIdleJob(idleScope)));
                actor.canonicalInventory().setItem(0, new ItemStack(Items.COBBLESTONE, 1));
                requireRejected(helper, retry);
                actor.canonicalInventory().clearContent();
                retry.run();
                retry.run();
            } else {
                actors.reattach(level, owner, first, stopped, null, true);
                actors.reattach(level, owner, first, stopped, null, true);
            }
            helper.assertTrue(actors.actorForInstall(actors.inspect()) == actor && !host.occupied(),
                Component.literal("Retrying the new claim must not replace or start Spike."));
        } else actor = actors.actorForInstall(actors.prepare(level, owner, first));
        var delivery = reviews.install(first);
        class Walk {
            final CompanionResidentNativeSession job;
            Walk(CompanionResidentNativeSession job) { this.job = job; }
            void walk(String effect, BlockPos target, Runnable arrived) {
                job.navigate(effect, target);
                awaitArrival(effect, target, arrived);
            }
            void awaitArrival(String effect, BlockPos target, Runnable arrived) {
                helper.runAfterDelay(1, () -> {
                    job.resumeAuthenticated();
                    host.tick(server);
                    if (job.settledMovement(effect) == null) {
                        awaitArrival(effect, target, arrived);
                        return;
                    }
                    helper.assertTrue(target.equals(job.actorPosition()) && actor.getUUID().equals(job.actorUuid()),
                        Component.literal("Spike failed to reach " + effect + " from the prior post."));
                    arrived.run();
                });
            }
        }
        class NextJob {
            void start(CompanionResidentChestReceipt retained, java.util.function.BooleanSupplier previousInactive) {
                var reverse = plan.deepCopy();
                reverse.add("source", plan.get("destination").deepCopy());
                reverse.add("destination", plan.get("source").deepCopy());
                var secondScope = scope.deepCopy();
                secondScope.add("chest_transfer", reverse);
                var back = CompanionResidentChestTransfer.readReviewedPlan(secondScope, capabilities);
                var jobId = UUID.randomUUID().toString();
                var fresh = reviews.create("f".repeat(64), post, jobId, back);
                requireRejected(helper, () -> actors.reattach(level, owner, fresh, actor.getUUID()));
                if (standing) {
                    var previous = new JsonObject();
                    previous.addProperty("request_id", "capped:spike-" + UUID.randomUUID());
                    previous.addProperty("session_id", first.sessionId());
                    previous.addProperty("expires_at", java.time.Instant.ofEpochMilli(first.expiresAtMs()).toString());
                    previous.add("chest_transfer", plan);
                    secondScope.addProperty("source_room_ref", first.localRoomId());
                    secondScope.add("previous_standing_job", previous);
                    var parent = CompanionResidentActorPreparationPump.readStandingJob(secondScope, capabilities);
                    Runnable claim = () -> actors.reattachStandingJob(level, owner, fresh, actor.getUUID(),
                        parent.sessionId(), parent.expiresAtMs(), parent.plan());
                    requireRejected(helper, () -> actors.reattachStandingJob(level, owner, fresh, actor.getUUID(),
                        parent.sessionId(), fresh.expiresAtMs(), parent.plan()));
                    requireRejected(helper, () -> actors.reattachStandingJob(level, owner, fresh, actor.getUUID(),
                        UUID.randomUUID().toString(), first.expiresAtMs(), route));
                    destination.setItem(1, destination.removeItemNoUpdate(0));
                    requireRejected(helper, claim);
                    destination.setItem(0, destination.removeItemNoUpdate(1));
                    claim.run();
                    claim.run(); // Replaying a lost preparation reply must be idempotent.
                } else actors.reattach(level, owner, fresh, actor.getUUID(), null, true);
                var job = reviews.install(fresh, reverse);
                helper.assertTrue(job.held() && job.actorUuid().equals(actor.getUUID()) &&
                    job.scope().sessionId().equals(jobId) && retained.measuredStatus(actor, jobId, back) == null,
                    Component.literal("The new job must start held on the same Spike without inheriting delivery."));
                job.resumeAuthenticated();
                expectStorageBatchHold("resident_chest_receipt_not_current", () ->
                    job.reconcileChestLeg("effect:guard-deposit", CompanionResidentChestTransfer.Leg.DEPOSIT, true));
                class ReturnTrip extends Walk {
                    ReturnTrip(CompanionResidentNativeSession active) { super(active); }
                    void pickup() {
                        var withdrawal = job.moveChestLeg("effect:return-pickup", CompanionResidentChestTransfer.Leg.WITHDRAW,
                            job.custodyRevision(), null);
                        helper.assertTrue(destination.countItem(Items.COBBLESTONE) == 0 &&
                            actor.canonicalInventory().countItem(Items.COBBLESTONE) == 5,
                            Component.literal("Spike must carry the five blocks from the previous delivery."));
                        walk("effect:return-to-a", back.destination().approach(), () -> deposit(withdrawal.evidence(true)));
                    }
                    void deposit(String evidence) {
                        var leg = CompanionResidentChestTransfer.Leg.DEPOSIT;
                        var receipt = job.moveChestLeg("effect:return-deposit", leg, job.custodyRevision(), evidence);
                        long revision = job.custodyRevision();
                        helper.assertTrue(receipt.evidence(true).equals(job.reconcileChestLeg("effect:return-deposit", leg, true)) &&
                            job.custodyRevision() == revision && source.countItem(Items.COBBLESTONE) == 5 &&
                            destination.countItem(Items.COBBLESTONE) == 0 && actor.canonicalInventory().countItem(Items.COBBLESTONE) == 0,
                            Component.literal("Recovering a lost reply must return only the new receipt without moving items again."));
                        walk("effect:return-post", post, this::guard);
                    }
                    void guard() {
                        job.permitGuardPost(System.currentTimeMillis() + 1000);
                        host.tick(server);
                        helper.assertTrue(previousInactive.getAsBoolean() && job.observedDefense() != null &&
                            "guarding".equals(job.observedDefense().get("activity").getAsString()),
                            Component.literal("Only the second job may defend the post."));
                        var stopped = host.stopActorForOwner(owner);
                        helper.assertTrue(actor.getUUID().equals(stopped) && actors.clearForOwner(owner, stopped) &&
                            job.stopped() && job.observedDefense() == null && !actor.isRemoved(),
                            Component.literal("Second Stop must leave the original Spike idle and alive."));
                        if (standing) {
                            clock.set(fresh.expiresAtMs() + 1);
                            var third = reviews.create("c", actor.blockPosition(), UUID.randomUUID().toString(), route);
                            requireRejected(helper, () -> actors.reattachStandingJob(level, owner, third,
                                actor.getUUID(), fresh.sessionId(), fresh.expiresAtMs(), back));
                        }
                        CompanionGameTestPlayers.remove(helper, owner);
                        helper.succeed();
                    }
                }
                var trip = new ReturnTrip(job);
                trip.walk("effect:return-to-b", back.source().approach(), trip::pickup);
            }
        }
        delivery.resumeAuthenticated();
        if (cargoBeforePickup != null) {
            actor.setPos(Vec3.atBottomCenterOf(route.source().approach()));
            if (cargoBeforePickup > 0)
                actor.canonicalInventory().setItem(0, new ItemStack(Items.COBBLESTONE, cargoBeforePickup));
            var take = delivery.moveChestLeg("effect:setup-withdraw", CompanionResidentChestTransfer.Leg.WITHDRAW,
                delivery.custodyRevision());
            helper.assertTrue(take.evidence(true).startsWith("native:chest:withdraw:5:0:" + cargoBeforePickup +
                ":" + (cargoBeforePickup + 5) + ":0:0:slot:"), Component.literal("Pickup must distinguish existing cargo."));
            host.clear(server);
            actors.clear(server);
            var previous = new CompanionResidentPreparedActorRegistry.PriorReview(first.reviewId(), capabilities, first.expiresAtMs());
            var timed = new CompanionResidentPreparedActorRegistry.Reviewed(sessionId, "subscriber_review:" + "b".repeat(64),
                first.worldId(), first.worldName(), dimension, first.companionId(), first.incarnationId(),
                first.hostedRoomId(), first.localRoomId(), first.sourceId(), playerRef, owner.getUUID(),
                actor.blockPosition(), first.protectedMin(), first.protectedMax(), capabilities,
                first.expiresAtMs() + 30_000, route);
            requireRejected(helper, () -> actors.reattach(level, owner, timed, actor.getUUID(), previous));
            clock.set(first.expiresAtMs() + 1);
            destination.setItem(0, new ItemStack(Items.DIRT, 1));
            requireRejected(helper, () -> actors.reattach(level, owner, timed, actor.getUUID(), previous));
            destination.removeItemNoUpdate(0);
            if (cargoBeforePickup > 0) {
                var carried = actor.canonicalInventory().removeItemNoUpdate(0);
                actor.canonicalInventory().setItem(1, carried);
                requireRejected(helper, () -> actors.reattach(level, owner, timed, actor.getUUID(), previous));
                actor.canonicalInventory().setItem(0, actor.canonicalInventory().removeItemNoUpdate(1));
            }
            actors.reattach(level, owner, timed, actor.getUUID(), previous);
            var resumed = reviews.install(timed);
            helper.assertTrue(resumed.held() && actor.getUUID().equals(resumed.actorUuid()) &&
                actor.canonicalInventory().countItem(Items.COBBLESTONE) == cargoBeforePickup + 5,
                Component.literal("Timed recovery must hold the same Spike and stack."));
            resumed.resumeAuthenticated();
            new Walk(resumed).walk("effect:recover-walk", route.destination().approach(), () -> {
                var deposit = resumed.moveChestLeg("effect:recover-deposit", CompanionResidentChestTransfer.Leg.DEPOSIT,
                    resumed.custodyRevision(), take.evidence(true));
                helper.assertTrue(deposit.evidence(true).equals("native:chest:deposit:0:0:" +
                    (cargoBeforePickup + 5) + ":" + cargoBeforePickup + ":0:5") &&
                    deposit.evidence(true).equals(resumed.reconcileChestLeg("effect:recover-deposit",
                        CompanionResidentChestTransfer.Leg.DEPOSIT, false)) &&
                    actor.canonicalInventory().countItem(Items.COBBLESTONE) == cargoBeforePickup &&
                    source.countItem(Items.COBBLESTONE) == 0 && destination.countItem(Items.COBBLESTONE) == 5,
                    Component.literal("Recovery must deposit only the five held blocks."));
                host.clear(server);
                actors.clear(server);
                helper.succeed();
            });
            return;
        }
        if (standing) {
            var outbound = new Walk(delivery);
            outbound.walk("effect:outbound-source", route.source().approach(), () -> {
                var take = delivery.moveChestLeg("effect:guard-pickup", CompanionResidentChestTransfer.Leg.WITHDRAW,
                    delivery.custodyRevision());
                helper.assertTrue(actor.canonicalInventory().countItem(Items.COBBLESTONE) == 5 &&
                    source.countItem(Items.COBBLESTONE) == 0 && destination.countItem(Items.COBBLESTONE) == 0,
                    Component.literal("The first job must take custody of exactly five blocks."));
                outbound.walk("effect:outbound-destination", route.destination().approach(), () -> {
                    delivery.moveChestLeg("effect:guard-deposit", CompanionResidentChestTransfer.Leg.DEPOSIT,
                        delivery.custodyRevision(), take.evidence(true));
                    outbound.walk("effect:outbound-post", post, () -> {
                        delivery.permitGuardPost(System.currentTimeMillis() + 1000);
                        host.tick(server);
                        var status = delivery.observedDefense();
                        String activity = status == null ? "missing" : status.get("activity").getAsString();
                        var retained = actor.residentChestReceipt();
                        boolean verified = retained != null && retained.measuredStatus(actor, sessionId, route) != null;
                        double distanceSquared = actor.distanceToSqr(Vec3.atBottomCenterOf(post));
                        helper.assertTrue("guarding".equals(activity) && verified,
                            Component.literal("First delivery guard activity=" + activity +
                                " verified=" + verified + " postDistanceSquared=" + distanceSquared +
                                " stopped=" + delivery.stopped() + " held=" + delivery.held()));
                        host.clear(server);
                        actors.clear(server);
                        clock.set(first.expiresAtMs() + 1);
                        new NextJob().start(actor.residentChestReceipt(), delivery::held);
                    });
                });
            });
            return;
        }
        actor.setPos(Vec3.atBottomCenterOf(route.source().approach()));
        var pickup = delivery.moveChestLeg("effect:guard-pickup", CompanionResidentChestTransfer.Leg.WITHDRAW,
            delivery.custodyRevision());
        actor.setPos(Vec3.atBottomCenterOf(route.destination().approach()));
        delivery.moveChestLeg("effect:guard-deposit", CompanionResidentChestTransfer.Leg.DEPOSIT,
            delivery.custodyRevision(), pickup.evidence(true));
        var proof = actor.residentChestReceipt().measuredStatus(actor, sessionId, route);
        helper.assertTrue(proof != null, Component.literal("A verified deposit must exist before losing the session."));
        actor.setPos(Vec3.atBottomCenterOf(post));
        host.clear(server);
        actors.clear(server);
        var prior = new CompanionResidentPreparedActorRegistry.PriorReview(first.reviewId(), capabilities, first.expiresAtMs());
        clock.set(first.expiresAtMs() + 1);
        var next = reviews.create("b".repeat(64), post);
        if (replaceRooms) {
            requireRejected(helper, () -> actors.reattach(level, owner, next, actor.getUUID(), prior));
            var incorrect = new CompanionResidentPreparedActorRegistry.PriorReview(first.reviewId(), capabilities,
                first.expiresAtMs(), first.localRoomId(), false, null, null, null, "room:unrelated");
            requireRejected(helper, () -> actors.reattach(level, owner, next, actor.getUUID(), incorrect));
            actors.reattach(level, owner, next, actor.getUUID(), new CompanionResidentPreparedActorRegistry.PriorReview(
                first.reviewId(), capabilities, first.expiresAtMs(), first.localRoomId(), false, null, null, null, first.hostedRoomId()));
        } else actors.reattach(level, owner, next, actor.getUUID(), prior);
        var resumed = reviews.install(next);
        helper.assertTrue(resumed.held() && resumed.actorUuid().equals(actor.getUUID()),
            Component.literal("A new review must reattach the same Spike held."));
        // A guard-only recovery reads actor status while the transfer lane is held.
        // Never re-offer a chest effect to obtain evidence.
        var retained = actor.residentChestReceipt();
        destination.setItem(1, destination.removeItemNoUpdate(0));
        helper.assertTrue(retained.measuredStatus(actor, resumed.scope().sessionId(), resumed.scope().chestPlan()) == null,
            Component.literal("Moving the delivered stack to another slot must invalidate the receipt."));
        destination.setItem(0, destination.removeItemNoUpdate(1));
        helper.assertTrue(proof.equals(retained.measuredStatus(actor, resumed.scope().sessionId(), resumed.scope().chestPlan())),
            Component.literal("Guard recovery must remeasure the original deposit."));
        // Keep the transfer lane closed during successive guard heartbeats.
        var bridge = new CompanionResidentNativeBridgePump(server, resumed, actors.inspect(),
            host::occupied, URI.create("http://127.0.0.1:4567/api/desktop/companion-resident/claim"),
            "helix_companion_resident_bridge_" + "A".repeat(43));
        String guardLease = "{\"ok\":true,\"mode\":\"guard\",\"effect\":null,\"lease_until_ms\":%d}";
        // The bridge checks wall time. Five game ticks can exceed the whole
        // one-second lease under load, even on a healthy disposable server.
        var guardUntil = new AtomicLong();
        for (int tick = 1; tick <= 30; tick++) {
            boolean heartbeat = tick % 5 == 1;
            boolean delayed = tick == 11;
            helper.runAfterDelay(tick, () -> {
                if (guardUntil.get() > 0 && System.currentTimeMillis() >= guardUntil.get()) {
                    helper.assertTrue(resumed.held() && resumed.observedDefense() == null,
                        Component.literal("An expired guard must be inactive before a fresh poll."));
                }
                if (delayed) {
                    var timeout = new java.util.concurrent.CompletionException(
                        new java.net.http.HttpTimeoutException("guard poll"));
                    long outage = System.nanoTime();
                    String missing = bridge.nextPollId();
                    helper.assertTrue(bridge.holdForGuardPollRetry(timeout, outage, missing) &&
                        missing.equals(bridge.nextPollId()) && !missing.equals(bridge.nextPollId()) &&
                        resumed.held() && resumed.observedDefense() == null &&
                        !bridge.holdForGuardPollRetry(new IllegalArgumentException(), outage, missing) &&
                        !bridge.holdForGuardPollRetry(timeout, outage + 15_000_000_000L, missing) && !missing.equals(bridge.nextPollId()),
                        Component.literal("Guard poll loss must stop activity, bound retries and reject invalid replies."));
                    bridge.admit(guardLease.formatted(System.currentTimeMillis() - 1));
                    helper.assertTrue(resumed.held() && resumed.observedDefense() == null,
                        Component.literal("A delayed poll must not extend guard authority."));
                }
                long now = System.currentTimeMillis();
                if (heartbeat || now >= guardUntil.get() - 250) {
                    guardUntil.set(now + 1000);
                    bridge.admit(guardLease.formatted(guardUntil.get()));
                }
                host.tick(server);
                var observation = resumed.observedDefense();
                helper.assertTrue(resumed.held() && observation != null &&
                    "guarding".equals(observation.get("activity").getAsString()),
                    Component.literal("Spike must remain at the approved post while chest effects stay held."));
            });
        }
        helper.runAfterDelay(31, () -> {
            if (replaceRooms) {
                bridge.setActorHeartbeatAvailable(false);
                bridge.close();
                helper.assertTrue(bridge.retireIfClosed(host) && !host.occupied() && resumed.held()
                    && resumed.observedDefense() == null, Component.literal("A detached bridge must be inert."));
            }
            UUID stopped = host.stopActorForOwner(owner);
            helper.assertTrue(actor.getUUID().equals(stopped) && actors.clearForOwner(owner, stopped)
                && !actor.isRemoved() && !actor.hasResidentReview(owner.getUUID())
                && retained.equals(actor.residentChestReceipt()),
                Component.literal("F10 must preserve the same empty Spike and receipt, including after disconnect."));
            bridge.close();
            expectStorageBatchHold("resident_defense_lease_invalid", () ->
                resumed.permitGuardPost(System.currentTimeMillis() + 1000));
            var root = server.getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT);
            try {
                var stop = com.google.gson.JsonParser.parseString(java.nio.file.Files.readString(
                    root.resolve("spike-contract-owner-stop.json"))).getAsJsonObject();
                helper.assertTrue("owner_stopped".equals(stop.get("state").getAsString()) &&
                    sessionId.equals(stop.get("session").getAsString()) && first.worldId().equals(stop.get("world").getAsString()),
                    Component.literal("The Stop receipt must belong to this world and session."));
            } catch (java.io.IOException failure) {
                throw new AssertionError("Missing native owner Stop receipt", failure);
            }
        });
        helper.runAfterDelay(34, () -> {
            host.tick(server);
            helper.assertTrue(!host.hasUnstoppedSession(server) && resumed.stopped(),
                Component.literal("Late ticks must not reactivate the stopped session."));
            helper.assertTrue(resumed.observedDefense() == null && source.countItem(Items.COBBLESTONE) == 0 &&
                destination.countItem(Items.COBBLESTONE) == 5 && actor.canonicalInventory().countItem(Items.COBBLESTONE) == 0,
                Component.literal("Stop must end defense without repeating any transfer."));
            if (replaceRooms) {
                clock.set(next.expiresAtMs() + 1);
                var retry = reviews.create("c".repeat(64), post);
                var expired = new CompanionResidentPreparedActorRegistry.PriorReview(next.reviewId(), capabilities,
                    next.expiresAtMs(), next.localRoomId(), false, null, null, null, next.hostedRoomId());
                destination.setItem(1, destination.removeItemNoUpdate(0));
                requireRejected(helper, () -> actors.reattachDeliveredGuard(level, owner, retry, actor.getUUID(), expired));
                destination.setItem(0, destination.removeItemNoUpdate(1));
                actors.reattachDeliveredGuard(level, owner, retry, actor.getUUID(), expired);
                helper.assertTrue(actors.actorForInstall(actors.inspect()) == actor && !host.occupied(),
                    Component.literal("The same delivered actor must be inert until a fresh install."));
                clock.set(retry.expiresAtMs() + 1);
                var skipped = reviews.create("d".repeat(64), post);
                clock.set(skipped.expiresAtMs() + 1);
                var fresh = reviews.create("e".repeat(64), post);
                var lastSeen = new CompanionResidentPreparedActorRegistry.PriorReview(
                    retry.reviewId(), capabilities, retry.expiresAtMs());
                var missed = new CompanionResidentPreparedActorRegistry.PriorReview(
                    skipped.reviewId(), capabilities, skipped.expiresAtMs());
                requireRejected(helper, () -> actors.reattachDeliveredGuard(level, owner, fresh, actor.getUUID(), missed));
                requireRejected(helper, () -> actors.reattachDeliveredGuard(level, owner, fresh, actor.getUUID(), missed,
                    java.util.List.of(missed)));
                actors.reattachDeliveredGuard(level, owner, fresh, actor.getUUID(), missed, java.util.List.of(lastSeen));
                helper.assertTrue(actors.actorForInstall(actors.inspect()) == actor && !host.occupied() &&
                    retained.equals(actor.residentChestReceipt()) && destination.countItem(Items.COBBLESTONE) == 5,
                    Component.literal("Skipping an inert review must preserve custody and the original deposit."));
                actors.clear(server);
            }
            if (freshJob) {
                new NextJob().start(retained, resumed::stopped);
                return;
            }
            CompanionGameTestPlayers.remove(helper, owner);
            helper.succeed();
        });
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
        helper.setBlock(new BlockPos(4, 1, 4), Blocks.TRAPPED_CHEST);
        helper.setBlock(new BlockPos(7, 1, 4), Blocks.TRAPPED_CHEST);
        var sourceChest = (ChestBlockEntity) level.getBlockEntity(a);
        var destinationChest = (ChestBlockEntity) level.getBlockEntity(b);
        sourceChest.setItem(0, new ItemStack(Items.COBBLESTONE, 64));
        sourceChest.setItem(1, new ItemStack(Items.COBBLESTONE, 64));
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
        var clock = new AtomicLong(System.currentTimeMillis());
        var reviewed = new CompanionResidentPreparedActorRegistry.Reviewed(
            UUID.randomUUID().toString(), "review:chest", "world:chest",
            level.getServer().getWorldData().getLevelName(), dimension,
            "companion:chest", "incarnation:chest", "room:chest", "local:chest", "source:chest",
            CompanionObservedPlayerRef.derive("room:chest", "source:chest", "world:chest", owner.getUUID()),
            owner.getUUID(), helper.absolutePos(new BlockPos(6, 1, 3)),
            helper.absolutePos(new BlockPos(0, 1, 0)), helper.absolutePos(new BlockPos(2, 3, 2)),
            capabilities, clock.get() + 30_000,
            CompanionResidentChestTransfer.readReviewedPlan(scope, capabilities));
        var actors = new CompanionResidentPreparedActorRegistry(clock::get);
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
        var session = installed.session();
        var actor = actors.actorForInstall(snapshot);
        var route = reviewed.chestPlan();
        actor.canonicalInventory().setItem(0, new ItemStack(Items.COBBLESTONE, 5));
        actor.setPos(Vec3.atBottomCenterOf(route.source().approach()));
        session.resumeAuthenticated();
        var pickup = session.moveChestLeg("effect:lost-pickup", CompanionResidentChestTransfer.Leg.WITHDRAW,
            session.custodyRevision());
        var saved = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, level.registryAccess());
        actor.saveWithoutId(saved);
        var restored = new SpikeCompanionEntity(HelixCompanionSpikeMod.SPIKE_COMPANION, level);
        restored.load(TagValueInput.create(ProblemReporter.DISCARDING, level.registryAccess(), saved.buildResult()));
        var retained = restored.residentChestReceipt();
        var measured = retained == null ? null : retained.measuredStatus(restored, reviewed.sessionId(), route);
        helper.assertTrue(measured != null && measured.get("effect_id").getAsString().equals("effect:lost-pickup") &&
            measured.get("evidence").getAsString().equals(pickup.evidence(true)),
            Component.literal("The exact pickup proof must survive an actor save and be remeasured against the chests."));
        var sameCount = sourceChest.getItem(0).copy();
        sourceChest.setItem(0, ItemStack.EMPTY);
        sourceChest.setItem(2, sameCount);
        helper.assertTrue(sourceChest.countItem(Items.COBBLESTONE) == 123 &&
            retained.measuredStatus(restored, reviewed.sessionId(), route) == null,
            Component.literal("Moving the affected stack must invalidate recovery even when the chest total is unchanged."));
        sourceChest.setItem(2, ItemStack.EMPTY);
        sourceChest.setItem(0, sameCount);
        restored.discard();

        // Desktop reviews can expire while the actor still carries the first
        // native review. Reattach that exact actor and recover its withdrawal.
        var originalProof = new CompanionResidentPreparedActorRegistry.PriorReview(
            reviewed.reviewId(), capabilities, reviewed.expiresAtMs());
        var skippedFirst = new CompanionResidentPreparedActorRegistry.PriorReview(
            "review:skipped-first", capabilities, reviewed.expiresAtMs() + 30_000);
        var skippedLatest = new CompanionResidentPreparedActorRegistry.PriorReview(
            "review:skipped-latest", capabilities, reviewed.expiresAtMs() + 60_000);
        clock.set(skippedLatest.expiresAtMs() + 1);
        actors.clear(level.getServer());
        var next = new CompanionResidentPreparedActorRegistry.Reviewed(
            reviewed.sessionId(), "review:resumed", reviewed.worldId(), reviewed.worldName(),
            reviewed.dimensionId(), reviewed.companionId(), reviewed.incarnationId(),
            reviewed.hostedRoomId(), reviewed.localRoomId(), reviewed.sourceId(), reviewed.ownerPlayerRef(),
            reviewed.ownerId(), actor.blockPosition(), reviewed.protectedMin(), reviewed.protectedMax(),
            capabilities, clock.get() + 30_000, route);
        requireRejected(helper, () -> actors.reattach(level, owner, next, actor.getUUID(),
            skippedLatest, false, List.of(skippedFirst)));
        actors.reattach(level, owner, next, actor.getUUID(), skippedLatest, false,
            List.of(skippedFirst, originalProof));
        var resumed = actors.inspect();
        helper.assertTrue(actors.actorForInstall(resumed) == actor,
            Component.literal("Recovery must retain the original Spike."));
        var resumedTicket = new CompanionResidentInstallInbox.Ticket("test-resume",
            ticket.endpoint(), resumed.ticketExpected(), System.currentTimeMillis() + 30_000);
        var resumedReply = claimReply(next, resumed);
        resumedReply.getAsJsonObject("scope").add("chest_transfer", plan);
        var resumedHost = new CompanionResidentNativeHost();
        var resumedSession = CompanionResidentNativeClaimInstaller.install(
            level.getServer(), actors, resumedHost, resumedTicket, resumedReply.toString()).session();
        resumedSession.resumeAuthenticated();
        var pickupEvidence = resumedSession.reconcileChestLeg("effect:lost-pickup",
            CompanionResidentChestTransfer.Leg.WITHDRAW, true);
        helper.assertTrue(pickup.evidence(true).equals(pickupEvidence) &&
            sourceChest.countItem(Items.COBBLESTONE) == 123,
            Component.literal("Resume must reuse the original pickup without withdrawing twice."));
        actor.setPos(Vec3.atBottomCenterOf(route.destination().approach()));
        resumedSession.moveChestLeg("effect:lost-deposit", CompanionResidentChestTransfer.Leg.DEPOSIT,
            resumedSession.custodyRevision(), pickupEvidence);
        var delivery = actor.residentChestReceipt().measuredStatus(actor, reviewed.sessionId(), route);
        helper.assertTrue(delivery != null && delivery.get("effect_id").getAsString().equals("effect:lost-deposit") &&
            destinationChest.countItem(Items.COBBLESTONE) == 5 &&
            actor.canonicalInventory().countItem(Items.COBBLESTONE) == 5,
            Component.literal("Only the exact latest deposit is reported and the companion retains its original kit."));
        helper.assertTrue(delivery.get("evidence").getAsString().equals(resumedSession.reconcileChestLeg(
            "effect:lost-deposit", CompanionResidentChestTransfer.Leg.DEPOSIT, false)),
            Component.literal("A repeated native offer must return the original measured deposit reply."));
        destinationChest.setItem(0, new ItemStack(Items.COBBLESTONE, 4));
        expectStorageBatchHold("resident_chest_receipt_not_current", () ->
            resumedSession.reconcileChestLeg("effect:lost-deposit", CompanionResidentChestTransfer.Leg.DEPOSIT, false));
        destinationChest.setItem(0, new ItemStack(Items.COBBLESTONE, 5));
        resumedHost.directStopForOwner(owner);
        actors.clearForOwner(owner);
        CompanionGameTestPlayers.remove(helper, owner);
        helper.succeed();
    }

    @GameTest(maxTicks = 80, skyAccess = false)
    public void guardClaimCannotChangeTheReviewedPostOrRadius(GameTestHelper helper) {
        for (int x = 0; x <= 8; x++) for (int z = 0; z <= 8; z++)
            helper.setBlock(new BlockPos(x, 0, z), Blocks.STONE);
        var owner = CompanionGameTestPlayers.add(helper, "resident-guard-claim-owner", new BlockPos(3, 1, 3));
        var level = helper.getLevel();
        String dimension = level.dimension().location().toString();
        Set<String> capabilities = Set.of("navigate", "defend");
        var guard = new JsonObject();
        guard.addProperty("dimension_id", dimension);
        guard.add("position", position(helper.absolutePos(new BlockPos(6, 1, 5))));
        guard.add("detour", position(helper.absolutePos(new BlockPos(7, 1, 6))));
        guard.addProperty("radius", 4);
        var scope = new JsonObject();
        scope.add("guard", guard);
        var reviewed = new CompanionResidentPreparedActorRegistry.Reviewed(
            UUID.randomUUID().toString(), "review:guard", "world:guard",
            level.getServer().getWorldData().getLevelName(), dimension,
            "companion:guard", "incarnation:guard", "room:guard", "local:guard", "source:guard",
            CompanionObservedPlayerRef.derive("room:guard", "source:guard", "world:guard", owner.getUUID()),
            owner.getUUID(), helper.absolutePos(new BlockPos(6, 1, 3)),
            helper.absolutePos(new BlockPos(0, 1, 0)), helper.absolutePos(new BlockPos(2, 3, 2)),
            capabilities, System.currentTimeMillis() + 60_000, null,
            CompanionResidentGuardPlan.readReviewed(scope, capabilities));
        var actors = new CompanionResidentPreparedActorRegistry();
        var snapshot = actors.prepare(level, owner, reviewed);
        var ticket = new CompanionResidentInstallInbox.Ticket("test-claim",
            URI.create("http://127.0.0.1:4567/api/desktop/companion-resident/claim"),
            snapshot.ticketExpected(), System.currentTimeMillis() + 30_000);
        var reply = claimReply(reviewed, snapshot);
        var replyScope = reply.getAsJsonObject("scope");
        var host = new CompanionResidentNativeHost();
        var wrongPosition = guard.deepCopy();
        wrongPosition.add("position", position(helper.absolutePos(new BlockPos(6, 1, 6))));
        var wrongRadius = guard.deepCopy();
        wrongRadius.addProperty("radius", 5);
        for (var wrong : java.util.List.of(wrongPosition, wrongRadius)) {
            replyScope.add("guard", wrong);
            try {
                CompanionResidentNativeClaimInstaller.install(level.getServer(), actors, host, ticket, reply.toString());
                throw new AssertionError("Guard claim accepted changed authority");
            } catch (IllegalArgumentException rejected) {
                helper.assertTrue(!host.occupied(), Component.literal("A changed guard plan cannot install."));
            }
        }
        replyScope.add("guard", guard);
        var installed = CompanionResidentNativeClaimInstaller.install(level.getServer(), actors, host, ticket, reply.toString());
        helper.assertTrue(installed.session().held() && reviewed.guard().equals(installed.session().scope().guard()),
            Component.literal("The exact reviewed guard plan installs held."));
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
        var offlineStopReview = new CompanionResidentPreparedActorRegistry.Reviewed(
            UUID.randomUUID().toString(), "review:stop-while-offline", scope.worldId(), scope.worldName(),
            scope.dimensionId(), scope.companionId(), scope.incarnationId(), scope.hostedRoomId(),
            scope.localRoomId(), scope.sourceId(), scope.ownerPlayerRef(), scope.ownerId(), scope.spawn(),
            scope.protectedMin(), scope.protectedMax(), scope.capabilities(), scope.expiresAtMs());
        requireRejected(helper, () -> recovered.reattach(level, owner, offlineStopReview,
            originalState.actorId(), null, true));
        recovered.clear(server);
        requireRejected(helper, () -> recovered.reattach(level, owner, offlineStopReview,
            originalState.actorId(), null, true));
        var beforeOfflineStop = TagValueOutput.createWithContext(
            ProblemReporter.DISCARDING, level.registryAccess());
        loaded.saveWithoutId(beforeOfflineStop);
        helper.assertTrue(beforeOfflineStop.buildResult().contains("HelixResidentReview"),
            Component.literal("An offline Stop leaves the saved native review behind."));
        loaded.discard();
        var fromOfflineSave = new SpikeCompanionEntity(HelixCompanionSpikeMod.SPIKE_COMPANION, level);
        fromOfflineSave.load(TagValueInput.create(
            ProblemReporter.DISCARDING, level.registryAccess(), beforeOfflineStop.buildResult()));
        helper.assertTrue(level.addFreshEntity(fromOfflineSave),
            Component.literal("The same actor must still exist after loading the save."));
        requireRejected(helper, () -> recovered.reattach(level, owner, offlineStopReview,
            originalState.actorId()));
        recovered.reattach(level, owner, offlineStopReview, originalState.actorId(), null, true);
        var offlineRejoined = recovered.inspect();
        helper.assertTrue(offlineRejoined.reviewId().equals(offlineStopReview.reviewId()) &&
            recovered.actorForInstall(offlineRejoined) == fromOfflineSave &&
            fromOfflineSave.blockPosition().equals(retainedPosition) &&
            fromOfflineSave.canonicalInventory().countItem(Items.COBBLESTONE) == 4 &&
            fromOfflineSave.getHealth() == 14 && fromOfflineSave.getNavigation().isDone(),
            Component.literal("The reviewed offline Stop must recover the same inert actor and kit."));
        fromOfflineSave.discard();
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


    @GameTest(maxTicks = 80, skyAccess = false)
    public void expiredStorageRequiresItsOwnDepositAndFreshCounts(GameTestHelper helper) {
        BlockPos spawn = helper.absolutePos(new BlockPos(6, 1, 3));
        helper.setBlock(new BlockPos(6, 0, 3), Blocks.STONE);
        var level = helper.getLevel();
        var server = level.getServer();
        var owner = CompanionGameTestPlayers.add(helper, "sort-rebind", new BlockPos(3, 1, 3));
        var now = new AtomicLong(System.currentTimeMillis());
        long expiry = now.get() + 30_000;
        String dimension = level.dimension().location().toString();
        var chest = (ChestBlock) Blocks.CHEST;
        var source = new CompanionResidentChestTransfer.Target(spawn.west().north(), null, spawn.west(), chest);
        var destination = new CompanionResidentChestTransfer.Target(spawn.east().north(), null, spawn.east(), chest);
        var sort = new CompanionResidentStorageSortPolicy(java.util.Map.of("source", source, "destination", destination),
            java.util.List.of(new CompanionResidentStorageSortPolicy.Rule("minecraft:mud", java.util.List.of("source"),
                "destination")), 4, true);
        var storage = new CompanionResidentStorageSearch(dimension, spawn.offset(-1, 0, -1),
            spawn.offset(1, 2, 1), 1, sort);
        String sessionId = UUID.randomUUID().toString();
        String playerRef = CompanionObservedPlayerRef.deriveWorldPlayer("world:storage", owner.getUUID());
        var initial = new CompanionResidentPreparedActorRegistry.Reviewed(
            sessionId, "subscriber_review:" + "b".repeat(64), "world:storage", server.getWorldData().getLevelName(), dimension,
            "companion:storage", "incarnation:storage", "room:hosted", "local:old", "source:old",
            playerRef, owner.getUUID(), spawn, spawn.offset(-6, 0, -3), spawn.offset(-4, 2, -1),
            Set.of("inventory"), expiry, null, null, storage);
        var actors = new CompanionResidentPreparedActorRegistry(now::get);
        var started = actors.prepare(level, owner, initial);
        var actor = actors.actorForInstall(started);
        String job = UUID.randomUUID().toString();
        now.set(expiry + 1);
        actors.tick(server);
        var old = new CompanionResidentActorPreparationPump.CompletedStorage(job, sessionId, initial.reviewId(),
            expiry, initial.localRoomId(), initial.hostedRoomId(), initial.protectedMin(), initial.protectedMax(), storage);
        level.setBlockAndUpdate(source.anchor(), Blocks.CHEST.defaultBlockState());
        level.setBlockAndUpdate(destination.anchor(), Blocks.CHEST.defaultBlockState());
        var left = CompanionResidentChestTransfer.resolve(level, source);
        var right = CompanionResidentChestTransfer.resolve(level, destination);
        var plan = new CompanionResidentChestTransfer.Plan(source, destination, Items.MUD, 3, 3, 0);
        var fresh = new CompanionResidentPreparedActorRegistry.Reviewed(UUID.randomUUID().toString(),
            "setup_contract_approval:" + UUID.randomUUID(), initial.worldId(), initial.worldName(), dimension,
            initial.companionId(), initial.incarnationId(), initial.hostedRoomId(), initial.localRoomId(), "source:new",
            playerRef, owner.getUUID(), spawn, initial.protectedMin(), initial.protectedMax(),
            Set.of("navigate","chest_transfer"), expiry + 30_000, plan, null);
        Runnable attach = () -> actors.reattachCompletedStorage(level, owner, fresh, actor.getUUID(), old);
        left.setItem(0, new ItemStack(Items.MUD,3));
        requireRejected(helper, attach);
        actor.rememberResidentChest(new CompanionResidentChestReceipt(sessionId + ":sort:1", plan.fingerprint(),
            "sort:" + job + ":1:deposit", "native:chest:deposit:0:0:3:0:0:3", 0, 0,
            ItemStack.EMPTY, new ItemStack(Items.MUD,3)));
        actor.canonicalInventory().setItem(0, new ItemStack(Items.MUD,1));
        requireRejected(helper, attach);
        actor.canonicalInventory().clearContent();
        right.setItem(0, new ItemStack(Items.MUD,1));
        requireRejected(helper, attach);
        right.clearContent();
        var wrong = new CompanionResidentActorPreparationPump.CompletedStorage(job, sessionId, initial.reviewId(),
            expiry, initial.localRoomId(), "room:wrong", initial.protectedMin(), initial.protectedMax(), storage);
        requireRejected(helper, () -> actors.reattachCompletedStorage(level, owner, fresh, actor.getUUID(), wrong));
        attach.run();
        attach.run();
        helper.assertTrue(actors.actorForInstall(actors.inspect()) == actor && left.countItem(Items.MUD) == 3 &&
            right.isEmpty() && !actor.hasCanonicalItems() && actors.inspect().sessionId().equals(fresh.sessionId()),
            Component.literal("A fresh handoff preserves one actor and cannot transfer anything by itself."));
        actor.discard();
        CompanionGameTestPlayers.remove(helper, owner);
        helper.succeed();
    }

    @GameTest(maxTicks = 80, skyAccess = false)
    public void idleStorageActorRebindsOnlyWithTheExactPriorRoom(GameTestHelper helper) {
        BlockPos spawn = helper.absolutePos(new BlockPos(6, 1, 3));
        helper.setBlock(new BlockPos(6, 0, 3), Blocks.STONE);
        var level = helper.getLevel();
        var server = level.getServer();
        var owner = CompanionGameTestPlayers.add(helper, "storage-rebind", new BlockPos(3, 1, 3));
        var now = new AtomicLong(System.currentTimeMillis());
        long expiry = now.get() + 30_000;
        String dimension = level.dimension().location().toString();
        var chest = (ChestBlock) Blocks.CHEST;
        var source = new CompanionResidentChestTransfer.Target(spawn.west().north(), null, spawn.west(), chest);
        var destination = new CompanionResidentChestTransfer.Target(spawn.east().north(), null, spawn.east(), chest);
        var sort = new CompanionResidentStorageSortPolicy(java.util.Map.of("east", source, "supplies", destination),
            java.util.List.of(new CompanionResidentStorageSortPolicy.Rule("minecraft:mud", java.util.List.of("east"),
                "supplies")), 8);
        var storage = new CompanionResidentStorageSearch(dimension, spawn.offset(-1, 0, -1),
            spawn.offset(1, 2, 1), 12, sort);
        String sessionId = UUID.randomUUID().toString();
        String playerRef = CompanionObservedPlayerRef.deriveWorldPlayer("world:storage", owner.getUUID());
        var initial = new CompanionResidentPreparedActorRegistry.Reviewed(
            sessionId, "review:first", "world:storage", server.getWorldData().getLevelName(), dimension,
            "companion:storage", "incarnation:storage", "room:hosted", "local:old", "source:old",
            playerRef, owner.getUUID(), spawn, spawn.offset(-6, 0, -3), spawn.offset(-4, 2, -1),
            Set.of("inventory"), expiry, null, null, storage);
        var actors = new CompanionResidentPreparedActorRegistry(now::get);
        var started = actors.prepare(level, owner, initial);
        var actor = actors.actorForInstall(started);
        actor.canonicalInventory().setItem(0, new ItemStack(Items.COBBLESTONE, 5));
        var renewed = new CompanionResidentPreparedActorRegistry.Reviewed(
            sessionId, "review:renewed", initial.worldId(), initial.worldName(), dimension,
            initial.companionId(), initial.incarnationId(), initial.hostedRoomId(), "local:new", "source:new",
            playerRef, owner.getUUID(), spawn, initial.protectedMin(), initial.protectedMax(),
            initial.capabilities(), expiry + 30_000, null, null, storage);
        var exactProof = new CompanionResidentPreparedActorRegistry.PriorReview(
            initial.reviewId(), initial.capabilities(), expiry, initial.localRoomId());
        requireRejected(helper, () -> actors.reattach(level, owner, renewed, started.actorId(), exactProof));
        now.set(expiry + 1);
        actors.tick(server);
        var unknownRoom = new CompanionResidentPreparedActorRegistry.PriorReview(
            initial.reviewId(), initial.capabilities(), expiry, "local:other");
        requireRejected(helper, () -> actors.reattach(level, owner, renewed, started.actorId(), unknownRoom));
        actors.reattach(level, owner, renewed, started.actorId(), exactProof);
        helper.assertTrue(actors.inspect().sessionId().equals(started.sessionId()) &&
            actors.inspect().reviewId().equals(renewed.reviewId()) &&
            actors.actorForInstall(actors.inspect()) == actor &&
            actor.canonicalInventory().countItem(Items.COBBLESTONE) == 5,
            Component.literal("The new room must keep the same idle actor, session, and inventory."));
        var voice = new CompanionResidentStorageSearch.Voice(renewed.hostedRoomId(), false, true);
        var extendedSort = new CompanionResidentStorageSortPolicy(sort.chests(), sort.rules(), 10);
        var voicedStorage = new CompanionResidentStorageSearch(dimension, storage.min(), storage.max(),
            storage.turnLimit() + 2, extendedSort, voice);
        var voiced = new CompanionResidentPreparedActorRegistry.Reviewed(
            sessionId, "review:voice", renewed.worldId(), renewed.worldName(), dimension,
            renewed.companionId(), renewed.incarnationId(), renewed.hostedRoomId(), renewed.localRoomId(), renewed.sourceId(),
            playerRef, owner.getUUID(), spawn, renewed.protectedMin(), renewed.protectedMax(),
            renewed.capabilities(), expiry + 60_000, null, null, voicedStorage);
        var oldVoice = new CompanionResidentPreparedActorRegistry.PriorReview(
            renewed.reviewId(), renewed.capabilities(), renewed.expiresAtMs(), null, true, null, storage.turnLimit(),
            sort.maxBatches());
        requireRejected(helper, () -> actors.reattach(level, owner, voiced, started.actorId(), oldVoice));
        now.set(renewed.expiresAtMs() + 1);
        actors.tick(server);
        var wrongVoice = new CompanionResidentPreparedActorRegistry.PriorReview(
            renewed.reviewId(), renewed.capabilities(), renewed.expiresAtMs(), null, true, voice, storage.turnLimit(),
            sort.maxBatches());
        requireRejected(helper, () -> actors.reattach(level, owner, voiced, started.actorId(), wrongVoice));
        var missingTurnLimit = new CompanionResidentPreparedActorRegistry.PriorReview(
            renewed.reviewId(), renewed.capabilities(), renewed.expiresAtMs(), null, true, null, null, sort.maxBatches());
        var incorrectTurnLimit = new CompanionResidentPreparedActorRegistry.PriorReview(
            renewed.reviewId(), renewed.capabilities(), renewed.expiresAtMs(), null, true, null, storage.turnLimit() + 1,
            sort.maxBatches());
        requireRejected(helper, () -> actors.reattach(level, owner, voiced, started.actorId(), missingTurnLimit));
        requireRejected(helper, () -> actors.reattach(level, owner, voiced, started.actorId(), incorrectTurnLimit));
        var missingBatchLimit = new CompanionResidentPreparedActorRegistry.PriorReview(
            renewed.reviewId(), renewed.capabilities(), renewed.expiresAtMs(), null, true, null, storage.turnLimit(), null);
        var incorrectBatchLimit = new CompanionResidentPreparedActorRegistry.PriorReview(
            renewed.reviewId(), renewed.capabilities(), renewed.expiresAtMs(), null, true, null, storage.turnLimit(),
            sort.maxBatches() - 1);
        requireRejected(helper, () -> actors.reattach(level, owner, voiced, started.actorId(), missingBatchLimit));
        requireRejected(helper, () -> actors.reattach(level, owner, voiced, started.actorId(), incorrectBatchLimit));
        actors.reattach(level, owner, voiced, started.actorId(), oldVoice);
        helper.assertTrue(actors.inspect().sessionId().equals(started.sessionId()) &&
            actors.inspect().reviewId().equals(voiced.reviewId()) &&
            actors.actorForInstall(actors.inspect()) == actor &&
            actor.canonicalInventory().countItem(Items.COBBLESTONE) == 5,
            Component.literal("Voice and allowance renewal must preserve Spike, the session, and custody."));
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
