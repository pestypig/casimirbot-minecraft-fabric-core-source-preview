package com.casimirbot.helixcompanion.spike;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.ContainerHelper;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.PathfinderMob;
import net.minecraft.world.entity.ai.attributes.AttributeSupplier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueOutput;

public final class SpikeCompanionEntity extends PathfinderMob {
    private final SimpleContainer canonicalInventory = new SimpleContainer(9);
    private UUID kitOwnerId;

    public SpikeCompanionEntity(EntityType<? extends PathfinderMob> type, Level level) {
        super(type, level);
        setPersistenceRequired();
    }

    public static AttributeSupplier.Builder createCompanionAttributes() {
        return PathfinderMob.createMobAttributes()
            .add(Attributes.MAX_HEALTH, 20.0D)
            .add(Attributes.MOVEMENT_SPEED, 0.30D)
            .add(Attributes.FOLLOW_RANGE, 24.0D);
    }

    public SimpleContainer canonicalInventory() {
        return canonicalInventory;
    }

    void bindKitOwner(UUID ownerId) {
        if (kitOwnerId != null && !kitOwnerId.equals(ownerId))
            throw new IllegalStateException("companion_kit_owner_changed");
        kitOwnerId = java.util.Objects.requireNonNull(ownerId);
    }

    boolean hasCanonicalItems() {
        return !canonicalInventory.isEmpty();
    }

    /** Owner recovery is an all-or-nothing inventory transfer on the server
     * thread. A full owner inventory leaves the inert actor and its kit in
     * the world, including across a save and reload. */
    boolean recoverKitForOwner(ServerPlayer owner) {
        if (owner == null || kitOwnerId == null ||
            !kitOwnerId.equals(owner.getUUID()) || owner.level() != level() ||
            distanceToSqr(owner) > 36.0D) return false;
        Inventory inventory = owner.getInventory();
        int size = Math.min(36, inventory.getContainerSize());
        List<ItemStack> before = new ArrayList<>(size);
        List<ItemStack> planned = new ArrayList<>(size);
        for (int slot = 0; slot < size; slot++) {
            ItemStack original = inventory.getItem(slot).copy();
            before.add(original);
            planned.add(original.copy());
        }
        for (int source = 0; source < canonicalInventory.getContainerSize(); source++) {
            ItemStack remainder = canonicalInventory.getItem(source).copy();
            if (remainder.isEmpty()) continue;
            for (int slot = 0; slot < size && !remainder.isEmpty(); slot++) {
                ItemStack existing = planned.get(slot);
                if (existing.isEmpty() ||
                    !ItemStack.isSameItemSameComponents(existing, remainder)) continue;
                int moved = Math.min(remainder.getCount(),
                    existing.getMaxStackSize() - existing.getCount());
                if (moved <= 0) continue;
                existing.grow(moved);
                remainder.shrink(moved);
            }
            for (int slot = 0; slot < size && !remainder.isEmpty(); slot++) {
                if (!planned.get(slot).isEmpty()) continue;
                int moved = Math.min(remainder.getCount(),
                    remainder.getMaxStackSize());
                planned.set(slot, remainder.copyWithCount(moved));
                remainder.shrink(moved);
            }
            if (!remainder.isEmpty()) return false;
        }
        try {
            for (int slot = 0; slot < size; slot++)
                inventory.setItem(slot, planned.get(slot));
            inventory.setChanged();
            canonicalInventory.clearContent();
        } catch (RuntimeException failure) {
            for (int slot = 0; slot < size; slot++)
                inventory.setItem(slot, before.get(slot));
            inventory.setChanged();
            throw failure;
        }
        getNavigation().stop();
        discard();
        return true;
    }

    @Override
    protected InteractionResult mobInteract(Player player, InteractionHand hand) {
        if (!(player instanceof ServerPlayer owner))
            return InteractionResult.SUCCESS;
        if (kitOwnerId == null || !kitOwnerId.equals(owner.getUUID()))
            return InteractionResult.PASS;
        boolean recovered = recoverKitForOwner(owner);
        owner.sendSystemMessage(Component.literal(recovered
            ? "Helix companion kit returned to your inventory."
            : "Helix companion kit held. Free inventory space and try again."));
        return InteractionResult.SUCCESS;
    }

    @Override
    public void die(DamageSource source) {
        // The nine-slot kit is not vanilla Mob equipment. Drop each stack
        // into the real world before death removes the entity; clearing only
        // a spawned stack also prevents a second death callback duplicating it.
        if (level() instanceof ServerLevel server) {
            for (int slot = 0; slot < canonicalInventory.getContainerSize(); slot++) {
                ItemStack stack = canonicalInventory.getItem(slot);
                if (stack.isEmpty()) continue;
                if (spawnAtLocation(server, stack.copy()) != null)
                    canonicalInventory.setItem(slot, ItemStack.EMPTY);
            }
        }
        super.die(source);
    }

    @Override
    protected void addAdditionalSaveData(ValueOutput output) {
        super.addAdditionalSaveData(output);
        ContainerHelper.saveAllItems(output.child("HelixCompanionInventory"),
            canonicalInventory.getItems());
        if (kitOwnerId != null)
            output.putString("HelixCompanionKitOwner", kitOwnerId.toString());
    }

    @Override
    protected void readAdditionalSaveData(ValueInput input) {
        super.readAdditionalSaveData(input);
        ContainerHelper.loadAllItems(
            input.childOrEmpty("HelixCompanionInventory"),
            canonicalInventory.getItems());
        String owner = input.getStringOr("HelixCompanionKitOwner", "");
        if (!owner.isBlank()) {
            try { kitOwnerId = UUID.fromString(owner); }
            catch (IllegalArgumentException invalid) { kitOwnerId = null; }
        }
    }

    @Override
    protected void registerGoals() {
        // C1 keeps autonomous behavior empty. Only one admitted resident
        // controller may assert native movement or look controls.
    }
}
