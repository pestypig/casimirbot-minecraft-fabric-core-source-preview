package com.casimirbot.helixcompanion.spike;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Predicate;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.ContainerHelper;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.PathfinderMob;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.EntityDimensions;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.entity.ai.attributes.AttributeSupplier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.ai.navigation.GroundPathNavigation;
import net.minecraft.world.entity.ai.navigation.PathNavigation;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.pathfinder.Path;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueOutput;

public final class SpikeCompanionEntity extends PathfinderMob {
    private final SimpleContainer canonicalInventory = new SimpleContainer(9);
    final SpikeFieldKit fieldKit = new SpikeFieldKit(this);
    private UUID kitOwnerId;
    // Lifetime only. This cannot identify an owner or grant a lease. It is
    // persisted only if a pre-existing body enters a separate storage job.
    private boolean preservePassageBody;
    private String residentReviewFingerprint;
    private boolean residentReviewRestoredFromSave;
    private CompanionResidentPlacementReceipt residentPlacement;
    private CompanionResidentRepairPickup repairPickup;
    CompanionResidentRepairPickup repairPickup() { return repairPickup; }
    void rememberRepairPickup(CompanionResidentRepairPickup receipt) { repairPickup = receipt; }
    private CompanionResidentCraftReceipt residentCraft;
    private CompanionResidentMiningReceipt residentMining;
    private CompanionResidentEquipReceipt residentEquip;
    private CompanionResidentHandoffReceipt residentHandoff;
    private CompanionResidentChestReceipt residentChest;
    private MobEffectInstance organicSlowness;
    private long organicSlownessDeadlineNs;

    public SpikeCompanionEntity(EntityType<? extends PathfinderMob> type, Level level) {
        super(type, level);
        setPersistenceRequired();
    }

    // The pose is visible to the client and participates in vanilla collision.
    // Only physical posture survives a save. Input and permission never do.
    SpikeFieldMotion fieldMotion;
    // The item persists in the normal kit. This shortcut for collecting one
    // fresh harvest without dismissing Spike is intentionally session-local.
    ItemStack fieldGathered;

    @Override
    protected EntityDimensions getDefaultDimensions(Pose pose) {
        var normal=super.getDefaultDimensions(pose);
        return pose==Pose.CROUCHING ? normal.scale(1.0F,5.0F/6.0F).withEyeHeight(1.27F) : normal;
    }

    @Override
    public void travel(Vec3 input) {
        var motion=fieldMotion;
        super.travel(motion==null ? input : motion.input());
    }

    public static AttributeSupplier.Builder createCompanionAttributes() {
        return PathfinderMob.createMobAttributes()
            .add(Attributes.MAX_HEALTH, 20.0D)
            .add(Attributes.ATTACK_DAMAGE, 1.0D)
            .add(Attributes.ATTACK_SPEED, 4.0D)
            .add(Attributes.MOVEMENT_SPEED, 0.30D)
            .add(Attributes.FOLLOW_RANGE, 24.0D);
    }

    @Override
    protected PathNavigation createNavigation(Level level) {
        return new ResidentNavigation(this, level);
    }

    void requireCheckedTurns(Predicate<Path> routeAllowed) {
        var navigation = (ResidentNavigation) getNavigation();
        navigation.checkedPath = navigation.getPath();
        navigation.routeAllowed = routeAllowed;
    }

    // Vanilla can request a jump from the low half of a stair because
    // the high half behind the body is still in the same block cell.
    void walkDownTread(boolean descending) {
        var navigation = (ResidentNavigation) getNavigation();
        navigation.treadPath = descending ? navigation.checkedPath : null;
        if (descending && navigation.treadPath != null && navigation.treadPath == navigation.getPath())
            navigation.setSpeedModifier(0.4);
    }

    boolean followingCheckedDescent() {
        var navigation = (ResidentNavigation) getNavigation();
        return navigation.treadPath != null && navigation.treadPath == navigation.getPath() &&
            navigation.treadPath == navigation.checkedPath && navigation.isInProgress();
    }

    @Override
    public void jumpFromGround() {
        if (followingCheckedDescent()) return;
        super.jumpFromGround();
    }

    private static final class ResidentNavigation extends GroundPathNavigation {
        private Path checkedPath;
        private Path treadPath;
        private Predicate<Path> routeAllowed;

        ResidentNavigation(SpikeCompanionEntity actor, Level level) {
            super(actor, level);
        }

        @Override
        protected void followThePath() {
            var path = getPath();
            int previous = path.getNextNodeIndex();
            super.followThePath();
            // Vanilla can advance to the next waypoint before the actor
            // centers in the current one. Keep the current waypoint if
            // that shortcut would cross a boundary of the checked route.
            if (path == checkedPath && path == getPath() && !path.isDone() &&
                path.getNextNodeIndex() > previous && !routeAllowed.test(path))
                path.setNextNodeIndex(previous);
        }

        @Override
        public void stop() {
            treadPath = null;
            checkedPath = null;
            routeAllowed = null;
            super.stop();
        }
    }


    public SimpleContainer canonicalInventory() {
        return canonicalInventory;
    }

    boolean applyOrganicSlowness(int ticks, int elapsedMs) {
        if (ticks < 1 || ticks > 60 || elapsedMs < 1 || elapsedMs > 3_000)
            throw new IllegalArgumentException("organic_slowness_duration_invalid");
        if (hasEffect(MobEffects.SLOWNESS)) return false;
        var effect = new MobEffectInstance(MobEffects.SLOWNESS, ticks, 0);
        if (!super.addEffect(effect, null) || getEffect(MobEffects.SLOWNESS) != effect)
            return false;
        organicSlowness = effect;
        organicSlownessDeadlineNs = System.nanoTime() + elapsedMs * 1_000_000L;
        return true;
    }

    int organicSlownessTicks() {
        return organicSlowness != null &&
            getEffect(MobEffects.SLOWNESS) == organicSlowness
            ? organicSlowness.getDuration() : 0;
    }

    void clearOrganicSlowness() {
        MobEffectInstance previous = organicSlowness;
        organicSlowness = null;
        if (previous != null && getEffect(MobEffects.SLOWNESS) == previous)
            removeEffect(MobEffects.SLOWNESS);
    }

    @Override
    public boolean addEffect(MobEffectInstance incoming, Entity source) {
        if (organicSlowness != null && incoming.getEffect().equals(MobEffects.SLOWNESS) &&
            canBeAffected(incoming)) clearOrganicSlowness();
        return super.addEffect(incoming, source);
    }

    @Override
    public void forceAddEffect(MobEffectInstance incoming, Entity source) {
        if (organicSlowness != null && incoming.getEffect().equals(MobEffects.SLOWNESS) &&
            canBeAffected(incoming)) clearOrganicSlowness();
        super.forceAddEffect(incoming, source);
    }

    @Override
    protected void tickEffects() {
        if (organicSlowness != null && System.nanoTime() - organicSlownessDeadlineNs >= 0)
            clearOrganicSlowness();
        super.tickEffects();
    }

    void bindKitOwner(UUID ownerId) {
        if (kitOwnerId != null && !kitOwnerId.equals(ownerId))
            throw new IllegalStateException("companion_kit_owner_changed");
        kitOwnerId = java.util.Objects.requireNonNull(ownerId);
    }

    void rememberResidentReview(String fingerprint) {
        residentReviewFingerprint = fingerprint;
        residentReviewRestoredFromSave = false;
    }

    boolean residentReviewRestoredFromSave() {
        return residentReviewRestoredFromSave;
    }

    boolean hasResidentReview(UUID ownerId) {
        return residentReviewFingerprint != null && kitBelongsTo(ownerId);
    }

    boolean kitBelongsTo(UUID ownerId) {
        return ownerId.equals(kitOwnerId);
    }

    boolean freeOfResidentWork() {
        return residentReviewFingerprint == null && !residentReviewRestoredFromSave &&
            residentPlacement == null && repairPickup == null && residentCraft == null &&
            residentMining == null && residentEquip == null && residentHandoff == null && residentChest == null;
    }

    void preservePassageBody() { preservePassageBody = true; }
    boolean retainedPassageBody() { return preservePassageBody; }

    boolean matchesResidentReview(String fingerprint) {
        return fingerprint.equals(residentReviewFingerprint);
    }

    void forgetResidentReview() {
        residentReviewFingerprint = null;
        residentReviewRestoredFromSave = false;
        residentPlacement = null;
        repairPickup = null;
        residentCraft = null;
        residentMining = null;
        residentEquip = null;
        residentHandoff = null;
        residentChest = null;
    }

    void rememberResidentPlacement(CompanionResidentPlacementReceipt receipt) {
        residentPlacement = receipt;
    }

    com.google.gson.JsonObject measureResidentPlacement(String sessionId) {
        return residentPlacement == null ? null : residentPlacement.measuredStatus(this, sessionId);
    }

    void rememberResidentCraft(CompanionResidentCraftReceipt receipt) {
        residentCraft = receipt;
    }

    com.google.gson.JsonObject measureResidentCraft(String sessionId) {
        return residentCraft == null ? null : residentCraft.measuredStatus(this, sessionId);
    }

    void rememberResidentMining(CompanionResidentMiningReceipt receipt) {
        residentMining = receipt;
    }

    com.google.gson.JsonObject measureResidentMining(String sessionId) {
        return residentMining == null ? null : residentMining.measuredStatus(this, sessionId);
    }

    void rememberResidentHandoff(CompanionResidentHandoffReceipt receipt) {
        residentHandoff = receipt;
    }

    com.google.gson.JsonObject measureResidentHandoff(String sessionId, ServerPlayer owner) {
        return residentHandoff == null ? null : residentHandoff.measuredStatus(this, owner, sessionId);
    }

    void rememberResidentChest(CompanionResidentChestReceipt receipt) {
        residentChest = receipt;
    }

    CompanionResidentChestReceipt residentChestReceipt() {
        return residentChest;
    }

    void rememberResidentEquip(CompanionResidentEquipReceipt receipt) {
        residentEquip = receipt;
    }

    com.google.gson.JsonObject measureResidentEquip(String sessionId) {
        return residentEquip == null ? null : residentEquip.measuredStatus(this, sessionId);
    }

    List<ItemStack> copyCanonicalInventory() {
        return canonicalInventory.getItems().stream().map(ItemStack::copy).toList();
    }

    boolean matchesCanonicalInventory(List<ItemStack> expected) {
        if (expected.size() != canonicalInventory.getContainerSize()) return false;
        for (int slot = 0; slot < expected.size(); slot++)
            if (!ItemStack.matches(expected.get(slot), canonicalInventory.getItem(slot))) return false;
        return true;
    }

    boolean hasCanonicalItems() {
        return !canonicalInventory.isEmpty();
    }

    /** Owner recovery is an all-or-nothing inventory transfer on the server
     * thread. A full owner inventory leaves the inert actor and its kit in
     * the world, including across a save and reload. */
    boolean recoverKitForOwner(ServerPlayer owner) {
        boolean empty=isAlive() && !hasCanonicalItems() && fieldMotion==null && freeOfResidentWork() &&
            SpikeInvitation.invited(this);
        boolean recovered=reclaim(owner,true);
        if(recovered && isRemoved() && empty && !hasCanonicalItems())
            SpikeInvitation.dismissedEmpty(owner,this);
        return recovered;
    }

    boolean canGiveGathered(ServerPlayer owner){
        return fieldKit.near(owner) && fieldKit.carried() && reclaim(owner,false,true);
    }

    boolean collectGathered(ServerPlayer owner){
        if(fieldKit.owned())return fieldKit.near(owner) && fieldKit.carried() && reclaim(owner,false);
        if(owner==null || !isAlive() || !freeOfResidentWork() || fieldMotion!=null ||
            owner.level()!=level() || distanceToSqr(owner)>4.5*4.5 || !owner.hasLineOfSight(this) ||
            fieldGathered==null || fieldGathered.getCount()!=1 ||
            !ItemStack.matches(fieldGathered,canonicalInventory.getItem(0)) ||
            canonicalInventory.getItems().stream().filter(item->!item.isEmpty()).count()!=1)return false;
        return reclaim(owner,false);
    }
    private boolean reclaim(ServerPlayer owner,boolean dismiss) {
        return reclaim(owner,dismiss,false);
    }
    private boolean reclaim(ServerPlayer owner,boolean dismiss,boolean preview) {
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
        boolean keepTool=!dismiss && fieldKit.owned();
        for (int source = 0; source < canonicalInventory.getContainerSize(); source++) {
            if(keepTool && source==SpikeFieldKit.TOOL)continue;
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
        if(preview)return true;
        try {
            for (int slot = 0; slot < size; slot++)
                inventory.setItem(slot, planned.get(slot));
            inventory.setChanged();
            if(keepTool){
                for(int i=0;i<SpikeFieldKit.TOOL;i++)canonicalInventory.setItem(i,ItemStack.EMPTY);
            }else canonicalInventory.clearContent();
            fieldKit.changed();
        } catch (RuntimeException failure) {
            for (int slot = 0; slot < size; slot++)
                inventory.setItem(slot, before.get(slot));
            inventory.setChanged();
            throw failure;
        }
        fieldGathered=null;
        if(dismiss){
            getNavigation().stop();
            discard();
        }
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
    public void hurtArmor(DamageSource source, float damage) {
        doHurtEquipment(source, damage, EquipmentSlot.FEET, EquipmentSlot.LEGS,
            EquipmentSlot.CHEST, EquipmentSlot.HEAD);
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
        // A saved entity must not retain a session-owned timed effect on reload.
        clearOrganicSlowness();
        super.addAdditionalSaveData(output);
        if (preservePassageBody) output.putBoolean("HelixKeepPassageBody", true);
        if (getPose()==Pose.CROUCHING) output.putBoolean("HelixLowPosture",true);
        if(fieldKit.owned())output.putBoolean("HelixFieldKit",true);
        ContainerHelper.saveAllItems(output.child("HelixCompanionInventory"),
            canonicalInventory.getItems());
        if (kitOwnerId != null)
            output.putString("HelixCompanionKitOwner", kitOwnerId.toString());
        if (residentReviewFingerprint != null)
            output.putString("HelixResidentReview", residentReviewFingerprint);
        if (repairPickup != null) output.store("HelixResidentRepairPickup", CompanionResidentRepairPickup.CODEC, repairPickup);
        if (residentPlacement != null)
            output.store("HelixResidentPlacement", CompanionResidentPlacementReceipt.CODEC, residentPlacement);
        if (residentCraft != null)
            output.store("HelixResidentCraft", CompanionResidentCraftReceipt.CODEC, residentCraft);
        if (residentMining != null)
            output.store("HelixResidentMining", CompanionResidentMiningReceipt.CODEC, residentMining);
        if (residentEquip != null)
            output.store("HelixResidentEquip", CompanionResidentEquipReceipt.CODEC, residentEquip);
        if (residentHandoff != null)
            output.store("HelixResidentHandoff", CompanionResidentHandoffReceipt.CODEC, residentHandoff);
        if (residentChest != null)
            output.store("HelixResidentChest", CompanionResidentChestReceipt.CODEC, residentChest);
    }

    @Override
    protected void readAdditionalSaveData(ValueInput input) {
        super.readAdditionalSaveData(input);
        preservePassageBody = input.getBooleanOr("HelixKeepPassageBody", false);
        if(input.getBooleanOr("HelixLowPosture",false)) setPose(Pose.CROUCHING);
        ContainerHelper.loadAllItems(
            input.childOrEmpty("HelixCompanionInventory"),
            canonicalInventory.getItems());
        kitOwnerId = null;
        String owner = input.getStringOr("HelixCompanionKitOwner", "");
        if (!owner.isBlank()) {
            try { kitOwnerId = UUID.fromString(owner); }
            catch (IllegalArgumentException invalid) { kitOwnerId = null; }
        }
        fieldGathered=null;
        fieldKit.restore(kitOwnerId!=null && input.getBooleanOr("HelixFieldKit",false));
        String review = input.getStringOr("HelixResidentReview", "");
        residentReviewFingerprint = kitOwnerId != null && review.matches("[0-9a-f]{64}")
            ? review : null;
        residentReviewRestoredFromSave = residentReviewFingerprint != null;
        repairPickup = input.read("HelixResidentRepairPickup", CompanionResidentRepairPickup.CODEC).orElse(null);
        residentPlacement = input.read("HelixResidentPlacement", CompanionResidentPlacementReceipt.CODEC)
            .orElse(null);
        residentCraft = input.read("HelixResidentCraft", CompanionResidentCraftReceipt.CODEC).orElse(null);
        residentMining = input.read("HelixResidentMining", CompanionResidentMiningReceipt.CODEC).orElse(null);
        residentEquip = input.read("HelixResidentEquip", CompanionResidentEquipReceipt.CODEC).orElse(null);
        residentHandoff = input.read("HelixResidentHandoff", CompanionResidentHandoffReceipt.CODEC).orElse(null);
        residentChest = input.read("HelixResidentChest", CompanionResidentChestReceipt.CODEC).orElse(null);
    }

    @Override
    protected void registerGoals() {
        // C1 keeps autonomous behavior empty. Only one admitted resident
        // controller may assert native movement or look controls.
    }
}
