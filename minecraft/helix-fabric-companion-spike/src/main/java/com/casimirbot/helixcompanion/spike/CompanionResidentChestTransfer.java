package com.casimirbot.helixcompanion.spike;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.StringTagVisitor;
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
    private static final Pattern PICKUP_EVIDENCE = Pattern.compile(
        "^native:chest:withdraw:([0-9]{1,4}):([0-9]{1,4}):([0-9]{1,4}):([0-9]{1,4}):" +
        "([0-9]{1,4}):([0-9]{1,4})(?::slot:([0-9]{1,3}):(sha256:[0-9a-f]{64}))?$");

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

    public record ReviewedSlots(int source, int destination, String sourceHash, String destinationHash,
        String withdrawnHash, String depositedHash) {}

    public record Detour(BlockPos source, BlockPos destination) {
        public Detour {
            if (source == null && destination == null)
                throw new IllegalArgumentException("resident_chest_detour_empty");
            if (source != null) source = source.immutable();
            if (destination != null) destination = destination.immutable();
        }
    }

    public record GuardPost(BlockPos position, int radius) {
        public GuardPost {
            position = Objects.requireNonNull(position).immutable();
            if (radius < 2 || radius > 8) throw new IllegalArgumentException("resident_guard_radius_invalid");
        }
    }

    public record Plan(Target source, Target destination, Item item, int count,
        int expectedSourceCount, int expectedDestinationCount, ReviewedSlots reviewedSlots,
        Detour detour, GuardPost guardPost) {
        public Plan(Target source, Target destination, Item item, int count,
            int expectedSourceCount, int expectedDestinationCount, ReviewedSlots reviewedSlots) {
            this(source, destination, item, count, expectedSourceCount, expectedDestinationCount, reviewedSlots, null, null);
        }
        public Plan(Target source, Target destination, Item item, int count, int expectedSourceCount, int expectedDestinationCount) {
            this(source, destination, item, count, expectedSourceCount, expectedDestinationCount, null);
        }
        public Plan {
            Objects.requireNonNull(source);
            Objects.requireNonNull(destination);
            Objects.requireNonNull(item);
            if (detour != null && (!validDetour(detour.source(), source.approach()) ||
                    !validDetour(detour.destination(), destination.approach()) ||
                    overlapsChest(detour.source(), source, destination) || overlapsChest(detour.destination(), source, destination)))
                throw new IllegalArgumentException("resident_chest_detour_invalid");
            if (guardPost != null && overlapsChest(guardPost.position(), source, destination))
                throw new IllegalArgumentException("resident_guard_post_overlaps_chest");
            if (source.includes(destination.anchor()) ||
                destination.partner() != null && source.includes(destination.partner()) ||
                source.includes(source.approach()) || destination.includes(source.approach()) ||
                source.includes(destination.approach()) || destination.includes(destination.approach()) ||
                count < 1 || count > 64 || expectedSourceCount < count ||
                expectedDestinationCount < 0 || expectedDestinationCount > Integer.MAX_VALUE - count)
                throw new IllegalArgumentException("resident_chest_plan_invalid");
        }

        List<?> identity() {
            List<?> base = List.of(targetIdentity(source), targetIdentity(destination),
                BuiltInRegistries.ITEM.getKey(item).toString(), count,
                expectedSourceCount, expectedDestinationCount);
            List<?> identity = reviewedSlots == null ? base : List.of(base, reviewedSlots.toString());
            return detour == null && guardPost == null ? identity :
                List.of(identity, Objects.toString(detour, ""), Objects.toString(guardPost, ""));
        }

        String fingerprint() {
            try {
                return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(new Gson().toJson(identity()).getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            } catch (java.security.NoSuchAlgorithmException unavailable) {
                throw new IllegalStateException(unavailable);
            }
        }

        boolean permitsNavigation(BlockPos target) {
            return target.equals(source.approach()) || target.equals(destination.approach()) ||
                detour != null && (target.equals(detour.source()) || target.equals(detour.destination())) ||
                guardPost != null && target.equals(guardPost.position());
        }
    }

    private static boolean validDetour(BlockPos waypoint, BlockPos approach) {
        return waypoint == null || !waypoint.equals(approach) && waypoint.distSqr(approach) <= 256;
    }

    private static boolean overlapsChest(BlockPos cell, Target source, Target destination) {
        return cell != null && (source.includes(cell) || destination.includes(cell));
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
        Set<String> fields = value == null ? Set.of() : new java.util.HashSet<>(value.keySet());
        boolean exact = value != null && fields.remove("reviewed_slots");
        boolean detour = value != null && fields.remove("detour");
        boolean guard = value != null && fields.remove("guard_post");
        if (guard && !capabilities.contains("defend"))
            throw new IllegalArgumentException("resident_guard_post_outside_scope");
        if (!exact && (scope.has("source_room_ref") ||
            scope.has("review_id") && text(scope, "review_id").startsWith("subscriber_review:")))
            throw new IllegalArgumentException("subscriber_reviewed_slots_required");
        if (!capabilities.contains("navigate") || value == null ||
            !fields.equals(Set.of("dimension_id", "source", "destination",
                "item", "count", "source_before", "destination_before")) ||
            !text(value, "dimension_id").equals(text(scope, "dimension_id")))
            throw new IllegalArgumentException("resident_chest_plan_invalid");
        Item item = BuiltInRegistries.ITEM.getOptional(ResourceLocation.parse(text(value, "item")))
            .filter(candidate -> candidate != Items.AIR)
            .orElseThrow(() -> new IllegalArgumentException("resident_chest_item_invalid"));
        return new Plan(readTarget(value.getAsJsonObject("source")),
            readTarget(value.getAsJsonObject("destination")), item,
            number(value, "count", 1, 64), number(value, "source_before", 1, 54 * 64),
            number(value, "destination_before", 0, 54 * 64), exact ? readSlots(value.getAsJsonObject("reviewed_slots")) : null,
            detour ? readDetour(value.getAsJsonObject("detour")) : null,
            guard ? readGuardPost(value.getAsJsonObject("guard_post")) : null);
    }

    private static Detour readDetour(JsonObject value) {
        if (value == null || !Set.of("source", "destination").containsAll(value.keySet()))
            throw new IllegalArgumentException("resident_chest_detour_invalid");
        return new Detour(value.has("source") ? readPosition(value.getAsJsonObject("source")) : null,
            value.has("destination") ? readPosition(value.getAsJsonObject("destination")) : null);
    }

    private static GuardPost readGuardPost(JsonObject value) {
        if (value == null || !value.keySet().equals(Set.of("position", "radius")))
            throw new IllegalArgumentException("resident_guard_post_invalid");
        return new GuardPost(readPosition(value.getAsJsonObject("position")), number(value, "radius", 2, 8));
    }

    private static ReviewedSlots readSlots(JsonObject value) {
        if (value == null || !value.keySet().equals(Set.of("source", "destination", "source_hash", "destination_hash", "withdrawn_hash", "deposited_hash")))
            throw new IllegalArgumentException("resident_chest_slots_invalid");
        for (String field : List.of("source_hash", "destination_hash", "withdrawn_hash", "deposited_hash"))
            if (!text(value, field).matches("[a-f0-9]{64}")) throw new IllegalArgumentException("resident_chest_slots_invalid");
        return new ReviewedSlots(number(value, "source", 0, 53), number(value, "destination", 0, 53), text(value, "source_hash"),
            text(value, "destination_hash"), text(value, "withdrawn_hash"), text(value, "deposited_hash"));
    }

    static String inventoryHash(ServerLevel level, Container inventory) {
        return inventoryHash(level, inventory, -1, ItemStack.EMPTY);
    }

    private static String inventoryHash(ServerLevel level, Container inventory, int changedSlot, ItemStack after) {
        StringBuilder contents = new StringBuilder();
        for (int i = 0; i < inventory.getContainerSize(); i++) {
            ItemStack stack = i == changedSlot ? after : inventory.getItem(i);
            contents.append(stack.isEmpty() ? "-" : BuiltInRegistries.ITEM.getKey(stack.getItem()).toString())
                .append('\t').append(stack.isEmpty() ? 0 : stack.getCount());
            if (!stack.isEmpty() && !stack.getComponentsPatch().isEmpty()) {
                var ops = level.registryAccess().createSerializationContext(NbtOps.INSTANCE);
                var encoded = DataComponentPatch.CODEC.encodeStart(ops, stack.getComponentsPatch()).result();
                if (encoded.isEmpty()) return "";
                // Minecraft's SNBT visitor sorts compound keys and retains numeric tag types.
                var visitor = new StringTagVisitor();
                encoded.get().accept(visitor);
                String patch = visitor.build();
                contents.append('\t').append(patch.length()).append(':').append(patch);
            }
            contents.append('\n');
        }
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest(contents.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException unavailable) { throw new IllegalStateException(unavailable); }
    }

    /** Seal a single sorting batch from the live inventories of two already
     * admitted targets. The caller must authorize the targets before reading
     * them and must offer this same plan for both legs. No inventory is changed. */
    static Plan prepareBatch(ServerLevel level, Target sourceTarget, Target destinationTarget,
        Item item, int limit) {
        return prepareBatch(level, sourceTarget, destinationTarget, item, limit, false);
    }

    static Plan prepareBatch(ServerLevel level, Target sourceTarget, Target destinationTarget,
        Item item, int limit, boolean requireFullBatch) {
        if (!level.getServer().isSameThread() || item == Items.AIR || limit < 1 || limit > 64)
            throw new IllegalArgumentException("resident_chest_batch_invalid");
        if (sourceTarget.includes(destinationTarget.anchor()) ||
            destinationTarget.partner() != null && sourceTarget.includes(destinationTarget.partner()))
            throw new IllegalArgumentException("resident_chest_batch_overlaps");
        Container source = resolve(level, sourceTarget);
        int sourceSlot = -1;
        boolean hasCustomizedItem = false;
        for (int slot = 0; slot < source.getContainerSize(); slot++) {
            ItemStack stack = source.getItem(slot);
            if (!stack.is(item)) continue;
            if (!stack.getComponentsPatch().isEmpty()) {
                hasCustomizedItem = true;
                continue;
            }
            if (requireFullBatch && stack.getCount() < limit) continue;
            sourceSlot = slot;
            break;
        }
        if (sourceSlot < 0 && hasCustomizedItem)
            throw new IllegalStateException("resident_chest_customized_item");
        if (sourceSlot < 0) throw new IllegalStateException("resident_chest_no_counted_stack");

        Container destination = resolve(level, destinationTarget);
        ItemStack stack = source.getItem(sourceSlot);
        String sourceBefore = inventoryHash(level, source);
        String destinationBefore = inventoryHash(level, destination);
        if (sourceBefore.isEmpty() || destinationBefore.isEmpty())
            throw new IllegalStateException("resident_chest_batch_inventory_unverifiable");
        int destSlot = -1;
        int capacity = 0;
        for (int slot = 0; slot < destination.getContainerSize(); slot++) {
            int available = availableSpace(destination, slot, stack);
            if (available <= 0) continue;
            // Prefer consolidating an existing stack; use the first free slot otherwise.
            if (destSlot < 0 || !destination.getItem(slot).isEmpty()) {
                destSlot = slot;
                capacity = available;
            }
            if (!destination.getItem(slot).isEmpty()) break;
        }
        if (destSlot < 0) throw new IllegalStateException("resident_chest_destination_full");

        int count = Math.min(limit, Math.min(capacity, stack.getCount()));
        ItemStack sourceAfter = stack.copyWithCount(stack.getCount() - count);
        ItemStack destinationAfter = stack.copyWithCount(destination.getItem(destSlot).getCount() + count);
        var reviewed = new ReviewedSlots(sourceSlot, destSlot, sourceBefore, destinationBefore,
            inventoryHash(level, source, sourceSlot, sourceAfter),
            inventoryHash(level, destination, destSlot, destinationAfter));
        return new Plan(sourceTarget, destinationTarget, item, count,
            source.countItem(item), destination.countItem(item), reviewed);
    }

    static Target readTarget(JsonObject value) {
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

    static BlockPos readPosition(JsonObject value) {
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

    static int number(JsonObject parent, String key, int min, int max) {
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
        CompanionInventoryCustody.Receipt custody) {
        String evidence(boolean recordSlot) {
            String legName = leg == Leg.WITHDRAW ? "withdraw" : "deposit";
            String slot = recordSlot && leg == Leg.WITHDRAW
                ? ":slot:" + custody.destinationSlot() + ":" + custody.stateHashAfter() : "";
            return "native:chest:" + legName + ":" + sourceBefore + ":" + sourceAfter +
                ":" + actorBefore + ":" + actorAfter + ":" + destinationBefore + ":" + destinationAfter + slot;
        }
    }

    private final String sessionId;
    private final ServerLevel level;
    private final SpikeCompanionEntity actor;
    private final CompanionInventoryCustody custody;
    private final Plan plan;
    private Receipt pickup;
    private boolean deposited;

    CompanionResidentChestTransfer(String sessionId, ServerLevel level, SpikeCompanionEntity actor,
        CompanionInventoryCustody custody, Plan plan) {
        this.sessionId = sessionId;
        this.level = level;
        this.actor = actor;
        this.custody = custody;
        this.plan = plan;
    }

    /** These checks fail before custody is touched. Other transfer errors may need reconciliation. */
    static final class InventoryChanged extends IllegalStateException {
        InventoryChanged(String code) { super(code); }
    }

    Receipt advance(String effectId, Leg leg, CompanionPresenceRuntime.ActionLease action,
        long expectedCustodyRevision, String pickupEvidence) {
        boolean withdraw = leg == Leg.WITHDRAW;
        var previous = actor.residentChestReceipt();
        boolean alreadySettled = previous != null && previous.belongsTo(sessionId, plan) &&
            (withdraw || previous.evidence().startsWith("native:chest:deposit:"));
        if (alreadySettled || (withdraw ? pickup != null || pickupEvidence != null :
                deposited || pickup == null && pickupEvidence == null))
            throw new IllegalStateException("resident_chest_phase_invalid");
        Container source = resolve(level, plan.source());
        Container destination = resolve(level, plan.destination());
        ReviewedSlots reviewed = plan.reviewedSlots();
        if (reviewed != null && (!inventoryHash(level, source).equals(withdraw ? reviewed.sourceHash() : reviewed.withdrawnHash()) ||
            !inventoryHash(level, destination).equals(reviewed.destinationHash())))
            throw new InventoryChanged("resident_chest_slots_changed");
        Target target = withdraw ? plan.source() : plan.destination();
        requireReach(target, plan.detour() == null ? null :
            withdraw ? plan.detour().source() : plan.detour().destination());
        int sourceBefore = source.countItem(plan.item());
        int destinationBefore = destination.countItem(plan.item());
        int actorBefore = actor.canonicalInventory().countItem(plan.item());
        if (sourceBefore != plan.expectedSourceCount() - (withdraw ? 0 : plan.count()) ||
            destinationBefore != plan.expectedDestinationCount() ||
            !withdraw && pickup != null && actorBefore != pickup.actorAfter())
            throw new InventoryChanged("resident_chest_counts_changed");

        Container chest = withdraw ? source : destination;
        var inventory = actor.canonicalInventory();
        Container from = withdraw ? chest : inventory;
        Container to = withdraw ? inventory : chest;
        int fromSlot = withdraw
            ? (reviewed == null ? sourceSlot(from) : reviewed.source())
            : (pickup != null ? pickup.custody().destinationSlot()
                : recoveredActorSlot(source, inventory, actorBefore, pickupEvidence));
        if (fromSlot >= from.getContainerSize()) throw new IllegalStateException("resident_chest_slots_changed");
        ItemStack stack = from.getItem(fromSlot);
        if (!stack.is(plan.item()) || stack.getCount() < plan.count())
            throw new IllegalStateException("resident_chest_source_stack_changed");
        // Reject a full destination before taking custody. Capacity is checked
        // again at delivery because another player can change it during the walk.
        if (withdraw) checkedDestinationSlot(destination, stack, reviewed);
        int toSlot = withdraw ? destinationSlot(to, stack) : checkedDestinationSlot(to, stack, reviewed);
        int sourceAfter = sourceBefore - (withdraw ? plan.count() : 0);
        int actorAfter = actorBefore + (withdraw ? plan.count() : -plan.count());
        int destinationAfter = destinationBefore + (withdraw ? 0 : plan.count());
        CompanionInventoryCustody.Receipt settled = custody.transferReviewedChest(
            effectId, action, expectedCustodyRevision, withdraw, chest,
            withdraw ? fromSlot : toSlot, withdraw ? toSlot : fromSlot, plan.count(),
            () -> source.countItem(plan.item()) == sourceAfter &&
                inventory.countItem(plan.item()) == actorAfter &&
                destination.countItem(plan.item()) == destinationAfter &&
                (reviewed == null || inventoryHash(level, source).equals(reviewed.withdrawnHash()) &&
                    inventoryHash(level, destination).equals(withdraw ? reviewed.destinationHash() : reviewed.depositedHash())));
        Receipt receipt = new Receipt(leg, sourceBefore, sourceAfter,
            actorBefore, actorAfter, destinationBefore, destinationAfter, settled);
        if (withdraw) pickup = receipt;
        else deposited = true;
        actor.rememberResidentChest(new CompanionResidentChestReceipt(sessionId, plan.fingerprint(),
            effectId, receipt.evidence(true), fromSlot, toSlot,
            from.getItem(fromSlot).copy(), to.getItem(toSlot).copy()));
        actor.lookAt(EntityAnchorArgument.Anchor.EYES, Vec3.atCenterOf(target.anchor()));
        actor.swing(InteractionHand.MAIN_HAND);
        showChestUse(target.anchor(), target.block());
        if (target.partner() != null) showChestUse(target.partner(), target.block());
        return receipt;
    }

    private int recoveredActorSlot(Container source, Container inventory, int actorCount,
        String pickupEvidence) {
        // A matching durable receipt survives a JVM restart even if a legacy
        // custody hash included runtime-specific item component identities.
        var retained = actor.residentChestReceipt();
        if (retained != null && retained.belongsTo(sessionId, plan) &&
            retained.evidence().equals(pickupEvidence) && retained.evidence().startsWith("native:chest:withdraw:")) {
            if (retained.measuredStatus(actor, sessionId, plan) == null)
                throw new IllegalStateException("resident_chest_pickup_evidence_invalid");
            return retained.toSlot();
        }
        var proof = PICKUP_EVIDENCE.matcher(pickupEvidence);
        if (!proof.matches() || Integer.parseInt(proof.group(1)) != plan.expectedSourceCount() ||
            Integer.parseInt(proof.group(2)) != plan.expectedSourceCount() - plan.count() ||
            Integer.parseInt(proof.group(4)) != actorCount ||
            actorCount - Integer.parseInt(proof.group(3)) != plan.count() ||
            Integer.parseInt(proof.group(5)) != plan.expectedDestinationCount() ||
            Integer.parseInt(proof.group(6)) != plan.expectedDestinationCount())
            throw new IllegalStateException("resident_chest_pickup_evidence_invalid");
        if (proof.group(7) != null) {
            int slot = Integer.parseInt(proof.group(7));
            if (slot >= inventory.getContainerSize() || !custody.stateHash(source).equals(proof.group(8)))
                throw new IllegalStateException("resident_chest_pickup_evidence_invalid");
            return slot;
        }
        // Old receipts contain no slot. Recover only when Spike held none
        // beforehand and the full transfer is still together in one slot.
        if (actorCount == plan.count()) return sourceSlot(inventory);
        throw new IllegalStateException("resident_chest_pickup_evidence_invalid");
    }

    private void showChestUse(BlockPos position, ChestBlock block) {
        // The lid event is visual. Vanilla's scheduled recheck restores the
        // actual viewer count even if the companion is stopped or walks away.
        level.blockEvent(position, block, ChestBlock.EVENT_SET_OPEN_COUNT, 1);
        level.scheduleTick(position, block, LID_OPEN_TICKS);
    }

    static Container resolve(ServerLevel level, Target target) {
        var state = requireAvailable(level, target.anchor(), target.block());
        ChestType type = state.getValue(ChestBlock.TYPE);
        if (target.partner() == null ? type != ChestType.SINGLE : type == ChestType.SINGLE ||
            !target.anchor().relative(ChestBlock.getConnectedDirection(state)).equals(target.partner()))
            throw new IllegalStateException("resident_chest_identity_changed");
        if (target.partner() != null) {
            var partner = requireAvailable(level, target.partner(), target.block());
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

    private static BlockState requireAvailable(ServerLevel level, BlockPos pos, ChestBlock expected) {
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

    private void requireReach(Target target, BlockPos alternative) {
        requireReach(level, actor, target, alternative);
    }

    static void requireReach(ServerLevel level, SpikeCompanionEntity actor, Target target, BlockPos alternative) {
        boolean atNormalApproach = actor.distanceToSqr(Vec3.atBottomCenterOf(target.approach())) <= 1.5 * 1.5;
        boolean atReviewedAlternative = alternative != null && alternative.distSqr(target.anchor()) <= 16 &&
            actor.distanceToSqr(Vec3.atBottomCenterOf(alternative)) <= 1.5 * 1.5;
        Vec3 eye = actor.getEyePosition();
        if ((!atNormalApproach && !atReviewedAlternative) ||
            (!hasChestSightline(level, actor, target, eye, target.anchor()) &&
                (target.partner() == null || !hasChestSightline(level, actor, target, eye, target.partner()))))
            throw new IllegalStateException("resident_chest_out_of_reach");
    }

    private static boolean hasChestSightline(ServerLevel level, SpikeCompanionEntity actor, Target target, Vec3 eye, BlockPos half) {
        Vec3 point = Vec3.atCenterOf(half);
        if (eye.distanceToSqr(point) > 4.5 * 4.5) return false;
        var hit = level.clip(new ClipContext(eye, point, ClipContext.Block.COLLIDER,
            ClipContext.Fluid.NONE, actor));
        return hit.getType() == HitResult.Type.BLOCK && target.includes(hit.getBlockPos());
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
            if (availableSpace(container, slot, stack) >= plan.count()) return slot;
        }
        throw new IllegalStateException("resident_chest_destination_full");
    }

    private int checkedDestinationSlot(Container container, ItemStack stack, ReviewedSlots reviewed) {
        if (reviewed == null) return destinationSlot(container, stack);
        int slot = reviewed.destination();
        if (slot >= container.getContainerSize() || availableSpace(container, slot, stack) < plan.count())
            throw new IllegalStateException("resident_chest_slots_changed");
        return slot;
    }

    private static int availableSpace(Container container, int slot, ItemStack stack) {
        ItemStack current = container.getItem(slot);
        return container.canPlaceItem(slot, stack) &&
            (current.isEmpty() || ItemStack.isSameItemSameComponents(current, stack))
            ? Math.max(0, container.getMaxStackSize(stack) - current.getCount()) : 0;
    }
}
