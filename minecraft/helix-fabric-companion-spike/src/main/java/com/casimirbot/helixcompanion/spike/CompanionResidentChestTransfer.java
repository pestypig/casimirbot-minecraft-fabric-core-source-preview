package com.casimirbot.helixcompanion.spike;

import com.google.gson.JsonObject;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Container;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/** One reviewed chest route on the native companion session. */
public final class CompanionResidentChestTransfer {
    public enum Leg { WITHDRAW, DEPOSIT }
    private static final int LID_OPEN_TICKS = 20;

    public record Target(BlockPos anchor, BlockPos partner, BlockPos approach, ChestBlock block) {
        public Target {
            anchor = Objects.requireNonNull(anchor).immutable();
            approach = Objects.requireNonNull(approach).immutable();
            block = Objects.requireNonNull(block);
            if (anchor.distSqr(approach) > 16.0)
                throw new IllegalArgumentException("resident_chest_approach_invalid");
            if (partner != null) {
                partner = partner.immutable();
                if (anchor.getY() != partner.getY() || anchor.distManhattan(partner) != 1)
                    throw new IllegalArgumentException("resident_chest_pair_invalid");
            }
        }

        boolean includes(BlockPos position) {
            return anchor.equals(position) || Objects.equals(partner, position);
        }
    }

    public record Plan(Target source, Target destination, Item item, int count,
        int expectedSourceCount, int expectedDestinationCount) {
        public Plan {
            Objects.requireNonNull(source);
            Objects.requireNonNull(destination);
            Objects.requireNonNull(item);
            if (source.includes(destination.anchor()) ||
                destination.partner() != null && source.includes(destination.partner()) ||
                source.includes(source.approach()) || destination.includes(source.approach()) ||
                source.includes(destination.approach()) || destination.includes(destination.approach()) ||
                count < 1 || count > 64 || expectedSourceCount < count ||
                expectedDestinationCount < 0 || expectedDestinationCount > Integer.MAX_VALUE - count)
                throw new IllegalArgumentException("resident_chest_plan_invalid");
        }

        List<?> identity() {
            return List.of(targetIdentity(source), targetIdentity(destination),
                BuiltInRegistries.ITEM.getKey(item).toString(), count,
                expectedSourceCount, expectedDestinationCount);
        }
    }

    private static List<String> targetIdentity(Target target) {
        return List.of(BuiltInRegistries.BLOCK.getKey(target.block()).toString(),
            target.anchor().toShortString(), target.partner() == null ? "" : target.partner().toShortString(),
            target.approach().toShortString());
    }

    static Plan readReviewedPlan(JsonObject scope, Set<String> capabilities) {
        if (scope.has("chest_transfer") != capabilities.contains("chest_transfer"))
            throw new IllegalArgumentException("resident_chest_plan_outside_scope");
        if (!scope.has("chest_transfer")) return null;
        JsonObject value = scope.getAsJsonObject("chest_transfer");
        if (!capabilities.contains("navigate") || value == null ||
            !value.keySet().equals(Set.of("dimension_id", "source", "destination",
                "item", "count", "source_before", "destination_before")) ||
            !text(value, "dimension_id").equals(text(scope, "dimension_id")))
            throw new IllegalArgumentException("resident_chest_plan_invalid");
        Item item = BuiltInRegistries.ITEM.getOptional(ResourceLocation.parse(text(value, "item")))
            .filter(candidate -> candidate != Items.AIR)
            .orElseThrow(() -> new IllegalArgumentException("resident_chest_item_invalid"));
        return new Plan(readTarget(value.getAsJsonObject("source")),
            readTarget(value.getAsJsonObject("destination")), item,
            number(value, "count", 1, 64), number(value, "source_before", 1, 54 * 64),
            number(value, "destination_before", 0, 54 * 64));
    }

    private static Target readTarget(JsonObject value) {
        if (value == null || !value.keySet().equals(value.has("partner")
            ? Set.of("anchor", "partner", "approach", "block") : Set.of("anchor", "approach", "block")))
            throw new IllegalArgumentException("resident_chest_target_invalid");
        ChestBlock block = (ChestBlock) switch (text(value, "block")) {
            case "minecraft:chest" -> Blocks.CHEST;
            case "minecraft:trapped_chest" -> Blocks.TRAPPED_CHEST;
            default -> throw new IllegalArgumentException("resident_chest_target_invalid");
        };
        return new Target(readPosition(value.getAsJsonObject("anchor")),
            value.has("partner") ? readPosition(value.getAsJsonObject("partner")) : null,
            readPosition(value.getAsJsonObject("approach")), block);
    }

    private static BlockPos readPosition(JsonObject value) {
        if (value == null || !value.keySet().equals(Set.of("x", "y", "z")))
            throw new IllegalArgumentException("resident_chest_position_invalid");
        return new BlockPos(number(value, "x", -30_000_000, 30_000_000),
            number(value, "y", -2048, 2047), number(value, "z", -30_000_000, 30_000_000));
    }

    private static String text(JsonObject parent, String key) {
        var value = parent.get(key);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString())
            throw new IllegalArgumentException("resident_chest_plan_invalid");
        String text = value.getAsString();
        if (text.isBlank() || text.length() > 128)
            throw new IllegalArgumentException("resident_chest_plan_invalid");
        return text;
    }

    private static int number(JsonObject parent, String key, int min, int max) {
        var value = parent.get(key);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber())
            throw new IllegalArgumentException("resident_chest_plan_invalid");
        int number = value.getAsBigDecimal().intValueExact();
        if (number < min || number > max)
            throw new IllegalArgumentException("resident_chest_plan_invalid");
        return number;
    }

    public record Receipt(Leg leg, int sourceBefore, int sourceAfter,
        int actorBefore, int actorAfter, int destinationBefore, int destinationAfter,
        CompanionInventoryCustody.Receipt custody) {}

    private final ServerLevel level;
    private final SpikeCompanionEntity actor;
    private final CompanionInventoryCustody custody;
    private final Plan plan;
    private Receipt pickup;
    private boolean deposited;

    CompanionResidentChestTransfer(ServerLevel level, SpikeCompanionEntity actor,
        CompanionInventoryCustody custody, Plan plan) {
        this.level = level;
        this.actor = actor;
        this.custody = custody;
        this.plan = plan;
    }

    Receipt advance(String effectId, Leg leg, CompanionPresenceRuntime.ActionLease action,
        long expectedCustodyRevision) {
        boolean withdraw = leg == Leg.WITHDRAW;
        if (withdraw ? pickup != null : pickup == null || deposited)
            throw new IllegalStateException("resident_chest_phase_invalid");
        Container source = resolve(plan.source());
        Container destination = resolve(plan.destination());
        Target target = withdraw ? plan.source() : plan.destination();
        requireReach(target);
        int sourceBefore = source.countItem(plan.item());
        int destinationBefore = destination.countItem(plan.item());
        int actorBefore = actor.canonicalInventory().countItem(plan.item());
        if (sourceBefore != plan.expectedSourceCount() - (withdraw ? 0 : plan.count()) ||
            destinationBefore != plan.expectedDestinationCount() ||
            !withdraw && actorBefore != pickup.actorAfter())
            throw new IllegalStateException("resident_chest_counts_changed");

        Container chest = withdraw ? source : destination;
        var inventory = actor.canonicalInventory();
        Container from = withdraw ? chest : inventory;
        Container to = withdraw ? inventory : chest;
        int fromSlot = withdraw ? sourceSlot(from) : pickup.custody().destinationSlot();
        ItemStack stack = from.getItem(fromSlot);
        if (!stack.is(plan.item()) || stack.getCount() < plan.count())
            throw new IllegalStateException("resident_chest_source_stack_changed");
        int toSlot = destinationSlot(to, stack);
        int sourceAfter = sourceBefore - (withdraw ? plan.count() : 0);
        int actorAfter = actorBefore + (withdraw ? plan.count() : -plan.count());
        int destinationAfter = destinationBefore + (withdraw ? 0 : plan.count());
        CompanionInventoryCustody.Receipt settled = custody.transferReviewedChest(
            effectId, action, expectedCustodyRevision, withdraw, chest,
            withdraw ? fromSlot : toSlot, withdraw ? toSlot : fromSlot, plan.count(),
            () -> source.countItem(plan.item()) == sourceAfter &&
                inventory.countItem(plan.item()) == actorAfter &&
                destination.countItem(plan.item()) == destinationAfter);
        Receipt receipt = new Receipt(leg, sourceBefore, sourceAfter,
            actorBefore, actorAfter, destinationBefore, destinationAfter, settled);
        if (withdraw) pickup = receipt;
        else deposited = true;
        actor.lookAt(EntityAnchorArgument.Anchor.EYES, Vec3.atCenterOf(target.anchor()));
        actor.swing(InteractionHand.MAIN_HAND);
        showChestUse(target.anchor(), target.block());
        if (target.partner() != null) showChestUse(target.partner(), target.block());
        return receipt;
    }

    private void showChestUse(BlockPos position, ChestBlock block) {
        // The lid event is visual. Vanilla's scheduled recheck restores the
        // actual viewer count even if the companion is stopped or walks away.
        level.blockEvent(position, block, ChestBlock.EVENT_SET_OPEN_COUNT, 1);
        level.scheduleTick(position, block, LID_OPEN_TICKS);
    }

    private Container resolve(Target target) {
        var state = requireAvailable(target.anchor(), target.block());
        ChestType type = state.getValue(ChestBlock.TYPE);
        if (target.partner() == null ? type != ChestType.SINGLE : type == ChestType.SINGLE ||
            !target.anchor().relative(ChestBlock.getConnectedDirection(state)).equals(target.partner()))
            throw new IllegalStateException("resident_chest_identity_changed");
        if (target.partner() != null) {
            var partner = requireAvailable(target.partner(), target.block());
            if (partner.getValue(ChestBlock.TYPE) == ChestType.SINGLE ||
                partner.getValue(ChestBlock.TYPE) == type ||
                partner.getValue(ChestBlock.FACING) != state.getValue(ChestBlock.FACING) ||
                !target.partner().relative(ChestBlock.getConnectedDirection(partner)).equals(target.anchor()))
                throw new IllegalStateException("resident_chest_identity_changed");
        }
        Container container = ChestBlock.getContainer(target.block(), state, level, target.anchor(), false);
        if (container == null || container.getContainerSize() != (target.partner() == null ? 27 : 54))
            throw new IllegalStateException("resident_chest_inaccessible");
        return container;
    }

    private BlockState requireAvailable(BlockPos pos, ChestBlock expected) {
        if (level.isOutsideBuildHeight(pos) || !level.getWorldBorder().isWithinBounds(pos) ||
            !level.hasChunkAt(pos))
            throw new IllegalStateException("resident_chest_not_loaded");
        var state = level.getBlockState(pos);
        if (!state.is(expected) || !(level.getBlockEntity(pos) instanceof ChestBlockEntity chest))
            throw new IllegalStateException("resident_chest_identity_changed");
        if (chest.getLootTable() != null || ChestBlockEntity.getOpenCount(level, pos) > 0)
            throw new IllegalStateException("resident_chest_inventory_unavailable");
        return state;
    }

    private void requireReach(Target target) {
        Vec3 eye = actor.getEyePosition();
        Vec3 point = Vec3.atCenterOf(target.anchor());
        var hit = level.clip(new ClipContext(eye, point, ClipContext.Block.COLLIDER,
            ClipContext.Fluid.NONE, actor));
        if (actor.distanceToSqr(Vec3.atBottomCenterOf(target.approach())) > 1.5 * 1.5 ||
            eye.distanceToSqr(point) > 4.5 * 4.5 ||
            hit.getType() != HitResult.Type.BLOCK || !target.includes(hit.getBlockPos()))
            throw new IllegalStateException("resident_chest_out_of_reach");
    }

    private int sourceSlot(Container container) {
        for (int slot = 0; slot < container.getContainerSize(); slot++) {
            ItemStack stack = container.getItem(slot);
            if (stack.is(plan.item()) && stack.getCount() >= plan.count()) return slot;
        }
        throw new IllegalStateException("resident_chest_no_counted_stack");
    }

    private int destinationSlot(Container container, ItemStack stack) {
        for (int slot = 0; slot < container.getContainerSize(); slot++) {
            ItemStack current = container.getItem(slot);
            if (container.canPlaceItem(slot, stack) &&
                (current.isEmpty() || ItemStack.isSameItemSameComponents(current, stack)) &&
                current.getCount() + plan.count() <= container.getMaxStackSize(stack)) return slot;
        }
        throw new IllegalStateException("resident_chest_destination_full");
    }
}
