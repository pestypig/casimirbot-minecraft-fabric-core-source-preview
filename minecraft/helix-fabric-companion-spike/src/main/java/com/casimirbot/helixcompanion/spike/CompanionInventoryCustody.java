package com.casimirbot.helixcompanion.spike;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Container;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.CraftingInput;
import net.minecraft.world.item.crafting.CraftingRecipe;
import net.minecraft.world.item.enchantment.EnchantmentEffectComponents;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/**
 * C2's private, actor-bound inventory/equipment transaction arbiter.
 *
 * <p>The visible companion inventory and its native equipment slots are the
 * only canonical state. Every mutation validates the C0/C1 action identity and
 * one exact custody revision, snapshots all touched state, applies once, and
 * either commits an immutable receipt or restores the complete prestate. A
 * delivery retry returns the original receipt and never executes the effect a
 * second time.
 */
public final class CompanionInventoryCustody {
    public static final String PROFILE_ID = "resident.minecraft.companion-custody.v1";
    static final List<EquipmentSlot> EQUIPMENT_SLOTS = List.of(
        EquipmentSlot.MAINHAND,
        EquipmentSlot.OFFHAND,
        EquipmentSlot.HEAD,
        EquipmentSlot.CHEST,
        EquipmentSlot.LEGS,
        EquipmentSlot.FEET
    );

    private final CompanionPresenceRuntime presence;
    private final SpikeCompanionEntity actor;
    private final Map<String, SettledTransaction> settled = new HashMap<>();
    private final Map<String, PlacementReceipt> settledPlacements = new HashMap<>();
    private long revision;
    private boolean released;

    public CompanionInventoryCustody(CompanionPresenceRuntime presence) {
        this.presence = Objects.requireNonNull(presence);
        this.actor = presence.actor();
        this.revision = 1L;
    }

    public Receipt pickup(
        String transactionId,
        CompanionPresenceRuntime.ActionLease lease,
        long expectedRevision,
        Container source,
        int sourceSlot,
        int requestedCount,
        BooleanSupplier backendCommit
    ) {
        requireSlot(source, sourceSlot, "pickup_source_slot_denied");
        ItemStack sourceBefore = source.getItem(sourceSlot).copy();
        String fingerprint = fingerprint(
            "pickup",
            expectedRevision,
            sourceSlot,
            -1,
            sourceBefore,
            requestedCount,
            "drop_source"
        );
        Receipt replay = replay(transactionId, fingerprint);
        if (replay != null) return replay;
        validate(transactionId, lease, expectedRevision, requestedCount);
        if (sourceBefore.isEmpty() || requestedCount > sourceBefore.getCount()) {
            throw new CustodyException("pickup_source_insufficient");
        }
        int destinationSlot = firstAcceptingSlot(actor.canonicalInventory(), sourceBefore);
        if (destinationSlot < 0) throw new CustodyException("companion_inventory_full");

        return transact(
            transactionId,
            fingerprint,
            "pickup",
            source,
            sourceSlot,
            actor.canonicalInventory(),
            destinationSlot,
            requestedCount,
            null,
            backendCommit
        );
    }

    public Receipt transferToOwner(
        String transactionId,
        CompanionPresenceRuntime.ActionLease lease,
        long expectedRevision,
        int companionSlot,
        Container ownerInventory,
        int ownerSlot,
        int requestedCount,
        String containerScope,
        boolean containerAdmitted,
        BooleanSupplier backendCommit
    ) {
        if (!containerAdmitted || !"bound_owner_inventory".equals(containerScope)) {
            throw new CustodyException("companion_container_not_admitted");
        }
        requireSlot(actor.canonicalInventory(), companionSlot, "companion_slot_denied");
        requireSlot(ownerInventory, ownerSlot, "owner_slot_denied");
        ItemStack sourceBefore = actor.canonicalInventory().getItem(companionSlot).copy();
        String fingerprint = fingerprint(
            "transfer_to_owner",
            expectedRevision,
            companionSlot,
            ownerSlot,
            sourceBefore,
            requestedCount,
            containerScope
        );
        Receipt replay = replay(transactionId, fingerprint);
        if (replay != null) return replay;
        validate(transactionId, lease, expectedRevision, requestedCount);
        return transact(
            transactionId,
            fingerprint,
            "transfer_to_owner",
            actor.canonicalInventory(),
            companionSlot,
            ownerInventory,
            ownerSlot,
            requestedCount,
            null,
            backendCommit
        );
    }

    Receipt transferReviewedChest(String transactionId,
        CompanionPresenceRuntime.ActionLease lease, long expectedRevision,
        boolean withdraw, Container chest, int chestSlot, int actorSlot,
        int count, BooleanSupplier verifyPoststate) {
        Container actorInventory = actor.canonicalInventory();
        requireSlot(chest, chestSlot, "resident_chest_slot_denied");
        requireSlot(actorInventory, actorSlot, "companion_slot_denied");
        Container source = withdraw ? chest : actorInventory;
        Container destination = withdraw ? actorInventory : chest;
        int sourceSlot = withdraw ? chestSlot : actorSlot;
        int destinationSlot = withdraw ? actorSlot : chestSlot;
        String operation = withdraw ? "withdraw_from_chest" : "deposit_to_chest";
        String effectFingerprint = fingerprint(operation, expectedRevision, sourceSlot,
            destinationSlot, ItemStack.EMPTY, count, "reviewed_chest");
        Receipt replay = replay(transactionId, effectFingerprint);
        if (replay != null) return replay;
        validate(transactionId, lease, expectedRevision, count);
        if (source.getItem(sourceSlot).isEmpty() || source.getItem(sourceSlot).getCount() < count)
            throw new CustodyException("resident_chest_source_insufficient");
        return transact(transactionId, effectFingerprint, operation, source, sourceSlot,
            destination, destinationSlot, count, null, verifyPoststate);
    }

    public Receipt equip(
        String transactionId,
        CompanionPresenceRuntime.ActionLease lease,
        long expectedRevision,
        int companionSlot,
        EquipmentSlot equipmentSlot,
        BooleanSupplier backendCommit
    ) {
        return equip(transactionId, lease, expectedRevision, companionSlot, equipmentSlot, null, backendCommit);
    }

    Receipt equip(
        String transactionId, CompanionPresenceRuntime.ActionLease lease, long expectedRevision,
        int companionSlot, EquipmentSlot equipmentSlot, EquippedItem expectedEquipped,
        BooleanSupplier backendCommit
    ) {
        requireEquipmentSlot(equipmentSlot);
        requireSlot(actor.canonicalInventory(), companionSlot, "companion_slot_denied");
        ItemStack inventoryBefore = actor.canonicalInventory().getItem(companionSlot).copy();
        ItemStack equipmentBefore = actor.getItemBySlot(equipmentSlot).copy();
        String fingerprint = fingerprint(
            "equip:" + equipmentSlot.getName(),
            expectedRevision,
            companionSlot,
            equipmentSlot.ordinal(),
            ItemStack.EMPTY,
            expectedEquipped == null ? inventoryBefore.getCount() : 1,
            expectedEquipped == null ? equipmentSlot.getName() : expectedEquipped.fingerprint()
        );
        Receipt replay = replay(transactionId, fingerprint);
        if (replay != null) return replay;
        validate(transactionId, lease, expectedRevision, 1);
        if (inventoryBefore.isEmpty()) throw new CustodyException("equip_source_empty");
        if (expectedEquipped == null) {
            if (!equipmentBefore.isEmpty()) throw new CustodyException("equipment_slot_occupied");
        } else {
            if (!equipmentBefore.is(expectedEquipped.item()) ||
                    equipmentBefore.getDamageValue() != expectedEquipped.damage())
                throw new CustodyException("equipment_item_changed");
            if (inventoryBefore.getCount() != 1)
                throw new CustodyException("equipment_replacement_requires_single_item");
            if (EnchantmentHelper.has(equipmentBefore, EnchantmentEffectComponents.PREVENT_ARMOR_CHANGE))
                throw new CustodyException("equipment_item_bound");
        }
        if (!actor.canUseSlot(equipmentSlot)) throw new CustodyException("equipment_slot_denied");

        StateSnapshot before = snapshot(null);
        String beforeHash = stateHash(null);
        try {
            ItemStack equipped = inventoryBefore.copyWithCount(1);
            ItemStack remainder = expectedEquipped == null
                ? inventoryBefore.copyWithCount(inventoryBefore.getCount() - 1) : equipmentBefore;
            actor.canonicalInventory().setItem(companionSlot, remainder.copy());
            actor.setItemSlot(equipmentSlot, equipped.copy());
            if (!ItemStack.matches(actor.getItemBySlot(equipmentSlot), equipped) ||
                    !ItemStack.matches(actor.canonicalInventory().getItem(companionSlot), remainder))
                throw new CustodyException("equipment_postcondition_failed");
            requireBackendCommit(backendCommit);
            return commit(
                transactionId,
                fingerprint,
                "equip",
                companionSlot,
                equipmentSlot.ordinal(),
                equipped,
                1,
                beforeHash,
                stateHash(null)
            );
        } catch (RuntimeException failure) {
            restore(before, null);
            throw rollbackFailure(failure, beforeHash, stateHash(null));
        }
    }

    record EquippedItem(Item item, int damage) {
        EquippedItem {
            Objects.requireNonNull(item);
            if (damage < 0) throw new IllegalArgumentException("resident_equipment_expectation_invalid");
        }

        String fingerprint() {
            return BuiltInRegistries.ITEM.getKey(item) + "#" + damage;
        }
    }

    public Receipt unequip(
        String transactionId,
        CompanionPresenceRuntime.ActionLease lease,
        long expectedRevision,
        EquipmentSlot equipmentSlot,
        int companionSlot,
        BooleanSupplier backendCommit
    ) {
        requireEquipmentSlot(equipmentSlot);
        requireSlot(actor.canonicalInventory(), companionSlot, "companion_slot_denied");
        ItemStack equipmentBefore = actor.getItemBySlot(equipmentSlot).copy();
        String fingerprint = fingerprint(
            "unequip:" + equipmentSlot.getName(),
            expectedRevision,
            equipmentSlot.ordinal(),
            companionSlot,
            ItemStack.EMPTY,
            equipmentBefore.getCount(),
            equipmentSlot.getName()
        );
        Receipt replay = replay(transactionId, fingerprint);
        if (replay != null) return replay;
        validate(transactionId, lease, expectedRevision, 1);
        if (equipmentBefore.isEmpty()) throw new CustodyException("equipment_slot_empty");
        ensureCanMerge(actor.canonicalInventory(), companionSlot, equipmentBefore, 1);

        StateSnapshot before = snapshot(null);
        String beforeHash = stateHash(null);
        try {
            merge(actor.canonicalInventory(), companionSlot, equipmentBefore, 1);
            actor.setItemSlot(equipmentSlot, ItemStack.EMPTY);
            requireBackendCommit(backendCommit);
            return commit(
                transactionId,
                fingerprint,
                "unequip",
                equipmentSlot.ordinal(),
                companionSlot,
                equipmentBefore,
                1,
                beforeHash,
                stateHash(null)
            );
        } catch (RuntimeException failure) {
            restore(before, null);
            throw rollbackFailure(failure, beforeHash, stateHash(null));
        }
    }

    /**
     * Atomically settles one already-completed, player-semantic Survival break
     * into the canonical companion inventory. The caller owns rollback of the
     * world prestate if this transaction is rejected; this method owns all
     * canonical tool/drop state and its exact custody revision.
     */
    public Receipt settleMining(
        String transactionId,
        CompanionPresenceRuntime.ActionLease lease,
        long expectedRevision,
        int toolSlot,
        ItemStack expectedToolBefore,
        int toolDamageDelta,
        List<ItemStack> drops,
        BooleanSupplier backendCommit
    ) {
        return settleMining(transactionId, lease, expectedRevision, toolSlot, false,
            expectedToolBefore, toolDamageDelta, drops, backendCommit);
    }

    Receipt settleMainHandMining(String transactionId,
        CompanionPresenceRuntime.ActionLease lease, long expectedRevision,
        ItemStack expectedToolBefore, int toolDamageDelta, List<ItemStack> drops,
        BooleanSupplier backendCommit) {
        return settleMining(transactionId, lease, expectedRevision, -1, true,
            expectedToolBefore, toolDamageDelta, drops, backendCommit);
    }

    private Receipt settleMining(String transactionId,
        CompanionPresenceRuntime.ActionLease lease, long expectedRevision,
        int toolSlot, boolean mainHand, ItemStack expectedToolBefore, int toolDamageDelta,
        List<ItemStack> drops, BooleanSupplier backendCommit) {
        Objects.requireNonNull(expectedToolBefore);
        Objects.requireNonNull(drops);
        if (toolSlot < -1 || toolSlot >= actor.canonicalInventory().getContainerSize()) {
            throw new CustodyException("mining_tool_slot_denied");
        }
        String dropIdentity = drops.stream()
            .map(CompanionInventoryCustody::stackIdentity)
            .sorted()
            .reduce("", (left, right) -> left + ';' + right);
        String transactionFingerprint = "mining|" + expectedRevision + '|' + (mainHand ? "mainhand" : toolSlot)
            + '|' + stackIdentity(expectedToolBefore) + '|' + toolDamageDelta + '|' + dropIdentity;
        Receipt replay = replay(transactionId, transactionFingerprint);
        if (replay != null) return replay;
        validate(transactionId, lease, expectedRevision, 1);

        ItemStack currentTool = mainHand ? actor.getMainHandItem().copy() : toolSlot < 0
            ? ItemStack.EMPTY
            : actor.canonicalInventory().getItem(toolSlot).copy();
        if (!ItemStack.matches(currentTool, expectedToolBefore)) {
            throw new CustodyException("canonical_mining_tool_prestate_mismatch");
        }
        if (toolDamageDelta < 0 || (toolDamageDelta > 0 && !currentTool.isDamageableItem())) {
            throw new CustodyException("mining_tool_wear_invalid");
        }

        SimpleContainer settledInventory = new SimpleContainer(actor.canonicalInventory().getContainerSize());
        restoreContainer(settledInventory, copyContainer(actor.canonicalInventory()));
        boolean toolBroke = false;
        ItemStack settledTool = currentTool.copy();
        if ((mainHand || toolSlot >= 0) && toolDamageDelta > 0) {
            int damageAfter = settledTool.getDamageValue() + toolDamageDelta;
            toolBroke = damageAfter >= settledTool.getMaxDamage();
            if (toolBroke) settledTool = ItemStack.EMPTY;
            else settledTool.setDamageValue(damageAfter);
            if (!mainHand) settledInventory.setItem(toolSlot, settledTool);
        }
        int dropCount = 0;
        for (ItemStack drop : drops) {
            if (drop == null || drop.isEmpty()) continue;
            ItemStack remainder = drop.copy();
            dropCount += remainder.getCount();
            for (int slot = 0; slot < settledInventory.getContainerSize() && !remainder.isEmpty(); slot++) {
                ItemStack existing = settledInventory.getItem(slot);
                if (!settledInventory.canPlaceItem(slot, remainder)) continue;
                if (!existing.isEmpty() && !ItemStack.isSameItemSameComponents(existing, remainder)) continue;
                int room = remainder.getMaxStackSize() - (existing.isEmpty() ? 0 : existing.getCount());
                if (room <= 0) continue;
                int moved = Math.min(room, remainder.getCount());
                merge(settledInventory, slot, remainder, moved);
                remainder.shrink(moved);
            }
            if (!remainder.isEmpty()) throw new CustodyException("companion_inventory_full");
        }

        StateSnapshot before = snapshot(null);
        String beforeHash = stateHash(null);
        try {
            restoreContainer(actor.canonicalInventory(), copyContainer(settledInventory));
            if (mainHand) actor.setItemSlot(EquipmentSlot.MAINHAND, settledTool);
            requireBackendCommit(backendCommit);
            long beforeRevision = revision;
            revision++;
            Receipt receipt = new Receipt(
                transactionId,
                toolBroke ? "mining_settlement_tool_broke" : "mining_settlement",
                beforeRevision,
                revision,
                toolSlot,
                -1,
                "drops:" + dropIdentity,
                -toolDamageDelta,
                dropCount,
                beforeHash,
                stateHash(null),
                false,
                true,
                true,
                true,
                false,
                false,
                false,
                false,
                false
            );
            settled.put(transactionId, new SettledTransaction(transactionFingerprint, receipt));
            return receipt;
        } catch (RuntimeException failure) {
            restore(before, null);
            throw rollbackFailure(failure, beforeHash, stateHash(null));
        }
    }

    /** Swap within the visible companion's own kit for an admitted defense tick. */
    void swapDefenseHand(int slot) {
        var inventory = actor.canonicalInventory();
        requireSlot(inventory, slot, "companion_slot_denied");
        ItemStack next = inventory.getItem(slot).copy();
        if (next.getCount() > 1) throw new CustodyException("defense_hand_stack_invalid");
        var before = snapshot(null);
        try {
            inventory.setItem(slot, actor.getMainHandItem().copy());
            actor.setItemSlot(EquipmentSlot.MAINHAND, next);
            revision++;
        } catch (RuntimeException failure) {
            restore(before, null);
            throw failure;
        }
    }

    void consumeDefenseApple(int slot, ServerLevel level) {
        var inventory = actor.canonicalInventory();
        requireSlot(inventory, slot, "companion_slot_denied");
        ItemStack stock = inventory.getItem(slot);
        if (!stock.is(net.minecraft.world.item.Items.GOLDEN_APPLE))
            throw new CustodyException("defense_food_missing");
        ItemStack serving = stock.copyWithCount(1);
        // Debit before applying the native consumable effects. A mod callback
        // cannot grant a second dose by failing after it has applied an effect.
        inventory.setItem(slot, stock.copyWithCount(stock.getCount() - 1));
        revision++;
        serving.finishUsingItem(level, actor);
    }

    /** Crafts one batch from exact canonical slots using the server's current
     * recipe. A null table uses the Survival 2x2 grid. */
    public Receipt craft(
        String transactionId,
        CompanionPresenceRuntime.ActionLease lease,
        long expectedRevision,
        ResourceLocation recipeId,
        ResourceLocation expectedOutput,
        List<Integer> slots,
        BlockPos table,
        BooleanSupplier backendCommit
    ) {
        Objects.requireNonNull(recipeId);
        Objects.requireNonNull(expectedOutput);
        var layout = List.copyOf(slots);
        int width = table == null ? 2 : 3;
        if (layout.size() != width * width)
            throw new CustodyException("craft_grid_size_invalid");
        if (!(actor.level() instanceof ServerLevel level) || !level.getServer().isSameThread())
            throw new CustodyException("craft_server_thread_required");
        String fingerprint = "craft|" + expectedRevision + '|' + recipeId
            + '|' + expectedOutput + '|' + layout + '|' + table;
        Receipt replay = replay(transactionId, fingerprint);
        if (replay != null) return replay;
        validate(transactionId, lease, expectedRevision, 1);
        if (table != null) requireCraftingTable(level, table);
        var recipeHolder = level.getServer().getRecipeManager()
            .byKey(ResourceKey.create(Registries.RECIPE, recipeId)).orElse(null);
        if (recipeHolder == null || !(recipeHolder.value() instanceof CraftingRecipe recipe))
            throw new CustodyException("craft_recipe_unavailable");

        StateSnapshot before = snapshot(null);
        var staged = new SimpleContainer(before.inventory().size());
        restoreContainer(staged, before.inventory());
        List<ItemStack> ingredients = new ArrayList<>(layout.size());
        for (int slot : layout) {
            if (slot == -1) {
                ingredients.add(ItemStack.EMPTY);
                continue;
            }
            requireSlot(staged, slot, "craft_ingredient_slot_denied");
            ItemStack available = staged.getItem(slot);
            if (available.isEmpty())
                throw new CustodyException("craft_ingredient_missing");
            ingredients.add(available.copyWithCount(1));
            staged.setItem(slot, available.copyWithCount(available.getCount() - 1));
        }
        CraftingInput input = CraftingInput.ofPositioned(width, width, ingredients).input();
        if (input.isEmpty() || !recipe.matches(input, level))
            throw new CustodyException("craft_ingredients_do_not_match");
        ItemStack output = recipe.assemble(input, level.registryAccess());
        if (output.isEmpty() || !output.isItemEnabled(level.enabledFeatures()) ||
            !BuiltInRegistries.ITEM.getKey(output.getItem()).equals(expectedOutput))
            throw new CustodyException("craft_output_mismatch");
        for (ItemStack remainder : recipe.getRemainingItems(input)) {
            if (!remainder.isEmpty() && !staged.addItem(remainder.copy()).isEmpty())
                throw new CustodyException("companion_inventory_full");
        }
        if (!staged.addItem(output.copy()).isEmpty())
            throw new CustodyException("companion_inventory_full");

        String beforeHash = stateHash(null);
        try {
            restoreContainer(actor.canonicalInventory(), copyContainer(staged));
            requireBackendCommit(backendCommit);
            long beforeRevision = revision;
            revision++;
            var receipt = new Receipt(transactionId, "craft:" + recipeId, beforeRevision,
                revision, -1, -1, stackIdentity(output.copyWithCount(1)),
                -input.ingredientCount(), output.getCount(), beforeHash, stateHash(null),
                false, true, true, false, false, false, false, false, false);
            settled.put(transactionId, new SettledTransaction(fingerprint, receipt));
            return receipt;
        } catch (RuntimeException failure) {
            restore(before, null);
            throw rollbackFailure(failure, beforeHash, stateHash(null));
        }
    }

    private void requireCraftingTable(ServerLevel level, BlockPos table) {
        Vec3 eye = actor.getEyePosition();
        Vec3 center = Vec3.atCenterOf(table);
        BlockPos eyeBlock = BlockPos.containing(eye);
        int minX = Math.min(eyeBlock.getX(), table.getX());
        int minZ = Math.min(eyeBlock.getZ(), table.getZ());
        int maxX = Math.max(eyeBlock.getX(), table.getX());
        int maxZ = Math.max(eyeBlock.getZ(), table.getZ());
        if (actor.position().distanceToSqr(center) > 4.5D * 4.5D ||
            !level.hasChunksAt(minX, minZ, maxX, maxZ) ||
            !level.getBlockState(table).is(Blocks.CRAFTING_TABLE))
            throw new CustodyException("craft_table_unavailable");
        var hit = level.clip(new ClipContext(eye, center,
            ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, actor));
        if (hit.getType() != HitResult.Type.BLOCK || !hit.getBlockPos().equals(table))
            throw new CustodyException("craft_table_unavailable");
    }

    public PersistentState snapshotForRestart(DeathPolicy deathPolicy) {
        if (released) throw new CustodyException("companion_custody_released");
        return new PersistentState(
            PROFILE_ID,
            deathPolicy,
            copyContainer(actor.canonicalInventory()),
            copyEquipment(),
            revision
        );
    }

    public void restoreAfterRestart(PersistentState state) {
        if (!PROFILE_ID.equals(state.profileId())) {
            throw new CustodyException("custody_persistence_profile_mismatch");
        }
        if (state.revision() < 1L) throw new CustodyException("custody_persistence_revision_invalid");
        restoreContainer(actor.canonicalInventory(), state.inventory());
        restoreEquipment(state.equipment());
        revision = state.revision() + 1L;
        settled.clear();
    }

    public DeathReceipt settleDeath(DeathPolicy policy) {
        if (released) throw new CustodyException("companion_custody_released");
        List<ItemStack> inventory = copyContainer(actor.canonicalInventory());
        Map<EquipmentSlot, ItemStack> equipment = copyEquipment();
        List<ItemStack> drops = new ArrayList<>();
        if (policy == DeathPolicy.DROP) {
            inventory.stream().filter(stack -> !stack.isEmpty()).forEach(stack -> drops.add(stack.copy()));
            equipment.values().stream().filter(stack -> !stack.isEmpty()).forEach(stack -> drops.add(stack.copy()));
            clearCanonicalState();
        }
        revision++;
        return new DeathReceipt(
            policy,
            new PersistentState(PROFILE_ID, policy, inventory, equipment, revision),
            List.copyOf(drops),
            stateHash(null),
            false,
            false,
            false,
            false,
            false,
            false
        );
    }

    public ReleaseReceipt release(String reason) {
        if (!released) {
            released = true;
            revision++;
        }
        return new ReleaseReceipt(reason, revision, true, settled.size(), 0, 0);
    }

    public long revision() {
        return revision;
    }

    /** Debits exactly one existing Survival cobblestone after the caller's
     * native placement guard. The callback must measure the block poststate;
     * a changed world with failed settlement is uncertain and must be held
     * for reconciliation, never automatically replayed. */
    public PlacementReceipt settlePlacement(
        String transactionId,
        CompanionPresenceRuntime.ActionLease lease,
        long expectedRevision,
        int companionSlot,
        ItemStack expectedStack,
        BooleanSupplier nativePlacement
    ) {
        return settlePlacement(transactionId, lease, expectedRevision,
            companionSlot, expectedStack, Items.COBBLESTONE, nativePlacement);
    }

    /** Resident placement accepts a reviewed block item from actual custody.
     * The block type is checked by the native placement callback as well. */
    public PlacementReceipt settlePlacement(
        String transactionId,
        CompanionPresenceRuntime.ActionLease lease,
        long expectedRevision,
        int companionSlot,
        ItemStack expectedStack,
        Item requiredItem,
        BooleanSupplier nativePlacement
    ) {
        if (settledPlacements.containsKey(transactionId)) {
            throw new CustodyException("companion_placement_already_settled");
        }
        if (!(requiredItem instanceof BlockItem)) {
            throw new CustodyException("placement_block_item_required");
        }
        requireSlot(actor.canonicalInventory(), companionSlot, "companion_slot_denied");
        validate(transactionId, lease, expectedRevision, 1);
        ItemStack current = actor.canonicalInventory().getItem(companionSlot).copy();
        if (!ItemStack.matches(current, expectedStack)) {
            throw new CustodyException("placement_inventory_prestate_mismatch");
        }
        if (!current.is(requiredItem) || current.getCount() < 1) {
            throw new CustodyException(requiredItem == Items.COBBLESTONE
                ? "placement_cobblestone_unavailable"
                : "placement_material_unavailable");
        }
        StateSnapshot before = snapshot(null);
        String beforeHash = stateHash(null);
        try {
            ItemStack remainder = current.copy();
            remainder.shrink(1);
            actor.canonicalInventory().setItem(companionSlot, remainder);
            requireBackendCommit(nativePlacement);
            long beforeRevision = revision++;
            PlacementReceipt receipt = new PlacementReceipt(
                transactionId, beforeRevision, revision, companionSlot,
                current.getCount(), remainder.getCount(), beforeHash,
                stateHash(null), false, true
            );
            settledPlacements.put(transactionId, receipt);
            return receipt;
        } catch (RuntimeException failure) {
            restore(before, null);
            throw rollbackFailure(failure, beforeHash, stateHash(null));
        }
    }

    public String stateHash(Container external) {
        StringBuilder canonical = new StringBuilder("inventory[");
        appendContainer(canonical, actor.canonicalInventory());
        canonical.append("]equipment[");
        for (EquipmentSlot slot : EQUIPMENT_SLOTS) {
            canonical.append(slot.getName()).append('=').append(stackIdentity(actor.getItemBySlot(slot))).append(';');
        }
        if (external != null) {
            canonical.append("]external[");
            appendContainer(canonical, external);
        }
        canonical.append(']');
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(
                canonical.toString().getBytes(StandardCharsets.UTF_8)
            );
            return "sha256:" + java.util.HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("sha256_unavailable", impossible);
        }
    }

    private Receipt transact(
        String transactionId,
        String fingerprint,
        String operation,
        Container source,
        int sourceSlot,
        Container destination,
        int destinationSlot,
        int requestedCount,
        EquipmentSlot unusedEquipmentSlot,
        BooleanSupplier backendCommit
    ) {
        ItemStack moved = source.getItem(sourceSlot).copyWithCount(requestedCount);
        ensureCanMerge(destination, destinationSlot, moved, requestedCount);
        StateSnapshot before = snapshot(source == actor.canonicalInventory() || destination == actor.canonicalInventory()
            ? (source == actor.canonicalInventory() ? destination : source)
            : source);
        Container external = source == actor.canonicalInventory() ? destination : source;
        String beforeHash = stateHash(external);
        try {
            ItemStack sourceRemainder = source.getItem(sourceSlot).copy();
            sourceRemainder.shrink(requestedCount);
            source.setItem(sourceSlot, sourceRemainder);
            merge(destination, destinationSlot, moved, requestedCount);
            requireBackendCommit(backendCommit);
            return commit(
                transactionId,
                fingerprint,
                operation,
                sourceSlot,
                destinationSlot,
                moved,
                requestedCount,
                beforeHash,
                stateHash(external)
            );
        } catch (RuntimeException failure) {
            restore(before, external);
            throw rollbackFailure(failure, beforeHash, stateHash(external));
        }
    }

    private Receipt commit(
        String transactionId,
        String fingerprint,
        String operation,
        int sourceSlot,
        int destinationSlot,
        ItemStack moved,
        int count,
        String beforeHash,
        String afterHash
    ) {
        long beforeRevision = revision;
        revision++;
        Receipt receipt = new Receipt(
            transactionId,
            operation,
            beforeRevision,
            revision,
            sourceSlot,
            destinationSlot,
            stackIdentity(moved.copyWithCount(1)),
            -count,
            count,
            beforeHash,
            afterHash,
            false,
            true,
            true,
            false,
            false,
            false,
            false,
            false,
            false
        );
        settled.put(transactionId, new SettledTransaction(fingerprint, receipt));
        return receipt;
    }

    private void validate(
        String transactionId,
        CompanionPresenceRuntime.ActionLease lease,
        long expectedRevision,
        int requestedCount
    ) {
        requireText(transactionId, "transaction_id_required");
        if (released) throw new CustodyException("companion_custody_released");
        CompanionPresenceRuntime.ActionCheck action = presence.checkAction(
            Objects.requireNonNull(lease),
            actor.level().getGameTime()
        );
        if (!action.current()) throw new CustodyException(action.reason());
        if (expectedRevision != revision) throw new CustodyException("companion_custody_revision_stale");
        if (requestedCount <= 0) throw new CustodyException("custody_count_invalid");
    }

    private Receipt replay(String transactionId, String fingerprint) {
        requireText(transactionId, "transaction_id_required");
        SettledTransaction prior = settled.get(transactionId);
        if (prior == null) return null;
        if (!prior.fingerprint().equals(fingerprint)) {
            throw new CustodyException("companion_custody_idempotency_conflict");
        }
        return prior.receipt().asReplay();
    }

    private StateSnapshot snapshot(Container external) {
        return new StateSnapshot(
            copyContainer(actor.canonicalInventory()),
            copyEquipment(),
            external == null ? List.of() : copyContainer(external)
        );
    }

    private void restore(StateSnapshot state, Container external) {
        restoreContainer(actor.canonicalInventory(), state.inventory());
        restoreEquipment(state.equipment());
        if (external != null) restoreContainer(external, state.external());
    }

    private Map<EquipmentSlot, ItemStack> copyEquipment() {
        Map<EquipmentSlot, ItemStack> copy = new EnumMap<>(EquipmentSlot.class);
        for (EquipmentSlot slot : EQUIPMENT_SLOTS) copy.put(slot, actor.getItemBySlot(slot).copy());
        return copy;
    }

    private void restoreEquipment(Map<EquipmentSlot, ItemStack> equipment) {
        for (EquipmentSlot slot : EQUIPMENT_SLOTS) {
            actor.setItemSlot(slot, equipment.getOrDefault(slot, ItemStack.EMPTY).copy());
        }
    }

    private void clearCanonicalState() {
        actor.canonicalInventory().clearContent();
        for (EquipmentSlot slot : EQUIPMENT_SLOTS) actor.setItemSlot(slot, ItemStack.EMPTY);
    }

    private static List<ItemStack> copyContainer(Container container) {
        List<ItemStack> copy = new ArrayList<>(container.getContainerSize());
        for (int index = 0; index < container.getContainerSize(); index++) {
            copy.add(container.getItem(index).copy());
        }
        return copy;
    }

    private static void restoreContainer(Container container, List<ItemStack> contents) {
        if (contents.size() != container.getContainerSize()) {
            throw new CustodyException("custody_persistence_size_mismatch");
        }
        for (int index = 0; index < contents.size(); index++) {
            container.setItem(index, contents.get(index).copy());
        }
    }

    private static int firstAcceptingSlot(Container destination, ItemStack stack) {
        for (int slot = 0; slot < destination.getContainerSize(); slot++) {
            try {
                ensureCanMerge(destination, slot, stack, stack.getCount());
                return slot;
            } catch (CustodyException ignored) {
                // Search remains bounded by the canonical inventory size.
            }
        }
        return -1;
    }

    private static void ensureCanMerge(Container destination, int slot, ItemStack moved, int count) {
        requireSlot(destination, slot, "destination_slot_denied");
        ItemStack existing = destination.getItem(slot);
        if (!destination.canPlaceItem(slot, moved)) throw new CustodyException("destination_slot_denied");
        if (!existing.isEmpty() && !ItemStack.isSameItemSameComponents(existing, moved)) {
            throw new CustodyException("destination_item_mismatch");
        }
        int existingCount = existing.isEmpty() ? 0 : existing.getCount();
        if (existingCount + count > moved.getMaxStackSize()) {
            throw new CustodyException("destination_capacity_exceeded");
        }
    }

    private static void merge(Container destination, int slot, ItemStack moved, int count) {
        ItemStack existing = destination.getItem(slot);
        if (existing.isEmpty()) {
            destination.setItem(slot, moved.copyWithCount(count));
        } else {
            ItemStack merged = existing.copy();
            merged.grow(count);
            destination.setItem(slot, merged);
        }
    }

    private static void requireSlot(Container container, int slot, String code) {
        if (container == null || slot < 0 || slot >= container.getContainerSize()) {
            throw new CustodyException(code);
        }
    }

    private static void requireEquipmentSlot(EquipmentSlot slot) {
        if (slot == null || !EQUIPMENT_SLOTS.contains(slot)) {
            throw new CustodyException("equipment_slot_denied");
        }
    }

    private static void requireBackendCommit(BooleanSupplier backendCommit) {
        if (backendCommit == null || !backendCommit.getAsBoolean()) {
            throw new CustodyException("companion_custody_backend_failure");
        }
    }

    private static CustodyException rollbackFailure(RuntimeException failure, String beforeHash, String afterHash) {
        if (!beforeHash.equals(afterHash)) throw new CustodyException("companion_custody_rollback_failed");
        if (failure instanceof CustodyException custodyFailure) return custodyFailure;
        return new CustodyException("companion_custody_backend_failure");
    }

    private static String fingerprint(
        String operation,
        long expectedRevision,
        int sourceSlot,
        int destinationSlot,
        ItemStack item,
        int count,
        String scope
    ) {
        // The item is implicit in the exact admitted source slot and custody
        // revision. It is deliberately excluded because a successful physical
        // mutation changes that slot before a delivery retry reaches us.
        return operation + '|' + expectedRevision + '|' + sourceSlot + '|' + destinationSlot
            + '|' + count + '|' + scope;
    }

    private static String stackIdentity(ItemStack stack) {
        if (stack == null || stack.isEmpty()) return "empty";
        return BuiltInRegistries.ITEM.getKey(stack.getItem()) + "@" + stack.getCount()
            + "#" + stack.getDamageValue() + ":" + stack.getComponentsPatch().hashCode();
    }

    private static void appendContainer(StringBuilder target, Container container) {
        for (int slot = 0; slot < container.getContainerSize(); slot++) {
            target.append(slot).append('=').append(stackIdentity(container.getItem(slot))).append(';');
        }
    }

    private static void requireText(String value, String code) {
        if (value == null || value.isBlank()) throw new CustodyException(code);
    }

    public enum DeathPolicy {
        KEEP,
        DROP
    }

    public record PersistentState(
        String profileId,
        DeathPolicy deathPolicy,
        List<ItemStack> inventory,
        Map<EquipmentSlot, ItemStack> equipment,
        long revision
    ) {
        public PersistentState {
            inventory = inventory.stream().map(ItemStack::copy).toList();
            Map<EquipmentSlot, ItemStack> copied = new EnumMap<>(EquipmentSlot.class);
            equipment.forEach((slot, stack) -> copied.put(slot, stack.copy()));
            equipment = Map.copyOf(copied);
        }
    }

    public record Receipt(
        String transactionId,
        String operation,
        long revisionBefore,
        long revisionAfter,
        int sourceSlot,
        int destinationSlot,
        String itemIdentity,
        int sourceDelta,
        int destinationDelta,
        String stateHashBefore,
        String stateHashAfter,
        boolean replayed,
        boolean atomic,
        boolean controlsReleased,
        boolean miningAuthority,
        boolean craftingAuthority,
        boolean combatAuthority,
        boolean worldAuthority,
        boolean answerAuthority,
        boolean terminalAuthority
    ) {
        public Receipt asReplay() {
            return new Receipt(
                transactionId, operation, revisionBefore, revisionAfter, sourceSlot,
                destinationSlot, itemIdentity, sourceDelta, destinationDelta,
                stateHashBefore, stateHashAfter, true, atomic, controlsReleased,
                miningAuthority, craftingAuthority, combatAuthority, worldAuthority,
                answerAuthority, terminalAuthority
            );
        }
    }

    public record PlacementReceipt(
        String transactionId,
        long revisionBefore,
        long revisionAfter,
        int companionSlot,
        int itemCountBefore,
        int itemCountAfter,
        String inventoryHashBefore,
        String inventoryHashAfter,
        boolean replayed,
        boolean worldAuthority
    ) {
        public PlacementReceipt asReplay() {
            return new PlacementReceipt(transactionId, revisionBefore, revisionAfter,
                companionSlot, itemCountBefore, itemCountAfter,
                inventoryHashBefore, inventoryHashAfter, true, worldAuthority);
        }
    }

    public record DeathReceipt(
        DeathPolicy policy,
        PersistentState restartState,
        List<ItemStack> drops,
        String canonicalStateHashAfter,
        boolean miningAuthority,
        boolean craftingAuthority,
        boolean combatAuthority,
        boolean worldAuthority,
        boolean answerAuthority,
        boolean terminalAuthority
    ) {}

    public record ReleaseReceipt(
        String reason,
        long finalRevision,
        boolean released,
        int settledTransactionCount,
        int lateEffectCount,
        int duplicateEffectCount
    ) {}

    private record SettledTransaction(String fingerprint, Receipt receipt) {}

    private record StateSnapshot(
        List<ItemStack> inventory,
        Map<EquipmentSlot, ItemStack> equipment,
        List<ItemStack> external
    ) {}

    public static final class CustodyException extends RuntimeException {
        private final String code;
        private final String recipeRequirements;

        public CustodyException(String code) {
            this(code, null);
        }

        CustodyException(String code, String recipeRequirements) {
            super(code);
            this.code = code;
            this.recipeRequirements = recipeRequirements;
        }

        public String code() {
            return code;
        }

        String recipeRequirements() {
            return recipeRequirements;
        }
    }
}
