package com.casimirbot.helixcompanion.spike;

import java.util.LinkedHashMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

/** Server-thread side of one already installed, exact native session. Its
 * constructor is not an issuer: the owner-reviewed installer must bind
 * the native identity, lease, current protected facts, and placement reader. */
final class CompanionNativeBridgePort implements CompanionLocalBridgePump.NativePort {
    private static final int MAX_EFFECT_PRESTATES = 512;
    record CurrentFacts(boolean active, boolean kitCollection,
        boolean manualOverride,
        int taskGeneration, int dependencyRevision, int evidenceRevision,
        long observedAtMs) {}

    private final MinecraftServer server;
    private final ServerLevel level;
    private final CompanionNativeSessionRegistry registry;
    private final CompanionNativeEffectSession.Identity identity;
    private final String missionId;
    private final String nativeDependencyRevision;
    private final long leaseExpiryTick;
    private final Supplier<CurrentFacts> currentFacts;
    private final LongSupplier nowMs;
    private final Map<String, Map<String, Object>> effectPrestates =
        new HashMap<>();

    CompanionNativeBridgePort(MinecraftServer server, ServerLevel level,
        CompanionNativeSessionRegistry registry,
        CompanionNativeEffectSession.Identity identity,
        String missionId, String nativeDependencyRevision, long leaseExpiryTick,
        Supplier<CurrentFacts> currentFacts,
        LongSupplier nowMs) {
        this.server = Objects.requireNonNull(server);
        this.level = Objects.requireNonNull(level);
        this.registry = Objects.requireNonNull(registry);
        this.identity = Objects.requireNonNull(identity);
        if (missionId == null || !missionId.matches(
            "^[A-Za-z0-9][A-Za-z0-9:._/-]{0,255}$"))
            throw new IllegalArgumentException("companion_native_mission_required");
        this.missionId = missionId;
        if (nativeDependencyRevision == null || nativeDependencyRevision.isBlank())
            throw new IllegalArgumentException("companion_native_dependency_required");
        this.nativeDependencyRevision = nativeDependencyRevision;
        this.currentFacts = Objects.requireNonNull(currentFacts);
        this.nowMs = Objects.requireNonNull(nowMs);
        if (level.getServer() != server || leaseExpiryTick <= level.getGameTime())
            throw new IllegalArgumentException("companion_native_port_lease_invalid");
        this.leaseExpiryTick = leaseExpiryTick;
    }

    @Override public Map<String, Object> kitSnapshot() {
        requireServerThread();
        List<Map<String, Object>> receipts = registry.kitReceipts(server, identity)
            .stream().map(row -> {
                CompanionInventoryCustody.Receipt custody = row.custody();
                Map<String, Object> wire = new LinkedHashMap<>();
                wire.put("receipt_id", row.transactionId());
                wire.put("item_entity_id", row.itemEntityId().toString());
                wire.put("owner_id", row.ownerId().toString());
                wire.put("count", row.itemCountBefore() -
                    row.itemCountAfter());
                wire.put("operation", custody.operation());
                wire.put("source_delta", custody.sourceDelta());
                wire.put("destination_delta", custody.destinationDelta());
                wire.put("revision_before", custody.revisionBefore());
                wire.put("revision_after", custody.revisionAfter());
                wire.put("atomic", custody.atomic());
                return Map.copyOf(wire);
            }).toList();
        return Map.of("observed_at_ms", nowMs.getAsLong(),
            "game_tick", level.getGameTime(), "receipts", receipts,
            "current_cobblestone_count",
            registry.currentCobblestoneCount(server, identity));
    }

    @Override public Map<String, Object> admit(CompanionLocalDelivery.Effect effect) {
        requireServerThread();
        Objects.requireNonNull(effect);
        // A settled effect may be reconciled after its inventory slot, block,
        // or short preflight lease has changed. Never select a new slot or
        // repeat the physical action for the same effect ID.
        Map<String, Object> prior = registry.settledWireIfPresent(server,
            identity, effect.effectId());
        if (prior != null) {
            Object rawTarget = prior.get("target");
            String kind = "place_block".equals(effect.kind())
                ? "place" : effect.kind();
            if (!kind.equals(prior.get("kind")) ||
                !(rawTarget instanceof Map<?, ?> target) ||
                !Objects.equals(effect.target().getX(), target.get("x")) ||
                !Objects.equals(effect.target().getY(), target.get("y")) ||
                !Objects.equals(effect.target().getZ(), target.get("z")))
                throw new IllegalStateException("companion_effect_id_reused");
            return settled(effect.effectId());
        }
        requireCurrent(effect);
        // Bind native custody before the physical effect to the immutable
        // effect ID. A later settlement cannot manufacture this prestate.
        effectPrestates.computeIfAbsent(effect.effectId(), ignored -> {
            if (effectPrestates.size() >= MAX_EFFECT_PRESTATES)
                throw new IllegalStateException(
                    "companion_native_prestate_limit");
            CompanionNativeEffectSession.WorldObservation before =
                registry.observeExact(server, identity, effect.target());
            return Map.ofEntries(
                Map.entry("grant_id", identity.grantId()),
                Map.entry("native_owner_grant_id",
                    identity.nativeOwnerGrantId()),
                Map.entry("codex_task_id", identity.taskId()),
                Map.entry("objective_id", identity.objectiveId()),
                Map.entry("owner_review_id", identity.reviewId()),
                Map.entry("world_id", identity.worldId()),
                Map.entry("source_binding_id", identity.sourceBindingId()),
                Map.entry("companion_id", identity.companionId()),
                Map.entry("incarnation_id", identity.incarnationId()),
                Map.entry("effect_id", effect.effectId()),
                Map.entry("actor_entity_id",
                    before.actorEntityId().toString()),
                Map.entry("evidence_revision", effect.evidenceRevision()),
                Map.entry("evidence_ref", "companion:native:" +
                    before.actorEntityId() + ":" +
                    before.nativeObservationRevision()),
                Map.entry("kit_count", before.cobblestoneCount()),
                Map.entry("custody_revision", before.custodyRevision()),
                Map.entry("native_observation_revision",
                    before.nativeObservationRevision()));
        });
        if ("navigate".equals(effect.kind())) {
            long expiresAtTick = Math.min(level.getGameTime() + 100,
                leaseExpiryTick);
            if (expiresAtTick <= level.getGameTime())
                throw new IllegalStateException("companion_native_port_lease_expired");
            registry.navigate(server, identity, effect.effectId(),
                nativeDependencyRevision,
                Vec3.atBottomCenterOf(effect.target()), expiresAtTick);
        } else if ("place_block".equals(effect.kind())) {
            CompanionLocalDelivery.PlacementPrestate before =
                effect.placementPrestate();
            if (before == null ||
                !identity.worldId().equals(before.worldId()) ||
                !identity.sourceBindingId().equals(before.sourceBindingId()) ||
                !effect.target().equals(before.target()) ||
                !"minecraft:air".equals(before.blockBefore()) ||
                before.evidenceRevision() < effect.evidenceRevision() ||
                !fresh(before.observedAtMs(), effect.evidenceObservedAt().toEpochMilli()))
                throw new IllegalStateException("companion_placement_precondition_missing");
            BlockState expectedBefore = Blocks.AIR.defaultBlockState();
            if (!level.hasChunkAt(effect.target()) ||
                !level.getBlockState(effect.target()).equals(expectedBefore))
                throw new IllegalStateException("companion_placement_target_changed");
            // Inventory slot is selected from the exact native actor on the
            // server thread. The EXE and generated program cannot choose a
            // different slot or turn a reported kit receipt into inventory.
            int slot = registry.firstCobblestoneSlot(server, identity);
            if (slot < 0)
                throw new IllegalStateException("companion_placement_kit_insufficient");
            registry.place(server, identity, effect.effectId(),
                nativeDependencyRevision,
                slot, effect.target(), expectedBefore);
        } else throw new IllegalArgumentException("companion_native_effect_denied");
        return settled(effect.effectId());
    }

    @Override public Map<String, Object> settled(String effectId) {
        requireServerThread();
        Map<String, Object> receipt =
            registry.settledWireIfPresent(server, identity, effectId);
        if (receipt == null) return null;
        Object rawTarget = receipt.get("target");
        if (!(rawTarget instanceof Map<?, ?> target) ||
            !(target.get("x") instanceof Integer x) ||
            !(target.get("y") instanceof Integer y) ||
            !(target.get("z") instanceof Integer z))
            throw new IllegalStateException("companion_native_receipt_target_invalid");
        BlockPos pos = new BlockPos(x.intValue(), y.intValue(), z.intValue());
        Map<String, Object> wire = new LinkedHashMap<>(receipt);
        // Capture custody on the server thread before the settlement POST.
        // The EXE must still join a separate hosted scene and live authority.
        wire.put("native_custody", registry.observeExact(server, identity, pos)
            .custodyWire());
        Map<String, Object> before = effectPrestates.get(effectId);
        if (before == null)
            throw new IllegalStateException("companion_native_prestate_missing");
        wire.put("native_prestate", before);
        return Map.copyOf(wire);
    }

    /** A stop must work when source, release, or model facts have expired. */
    @Override public Map<String, Object> stop(CompanionLocalDelivery.Stop stop) {
        requireServerThread();
        if (stop == null || !missionId.equals(stop.missionId()))
            throw new IllegalArgumentException("companion_native_stop_mission_mismatch");
        CompanionNativeEffectSession.Receipt receipt =
            registry.stopFromBridge(server, identity);
        Map<String, Object> wire = new LinkedHashMap<>();
        wire.put("grant_id", identity.grantId());
        wire.put("native_owner_grant_id", identity.nativeOwnerGrantId());
        wire.put("codex_task_id", identity.taskId());
        wire.put("objective_id", identity.objectiveId());
        wire.put("owner_review_id", identity.reviewId());
        wire.put("world_id", identity.worldId());
        wire.put("source_binding_id", identity.sourceBindingId());
        wire.put("companion_id", identity.companionId());
        wire.put("incarnation_id", identity.incarnationId());
        wire.put("mission_id", missionId);
        wire.put("stopped", true);
        wire.put("stop_receipt_id", receipt.effectId() + ":" +
            receipt.measuredAtTick());
        return Map.copyOf(wire);
    }

    @Override public void hold(String reason) {
        requireServerThread();
        registry.holdExact(server, identity, reason);
    }

    private void requireCurrent(CompanionLocalDelivery.Effect effect) {
        CurrentFacts facts = currentFacts.get();
        if (facts == null || !facts.active() || facts.manualOverride() ||
            facts.taskGeneration() != effect.taskGeneration() ||
            facts.dependencyRevision() != effect.dependencyRevision() ||
            facts.evidenceRevision() < effect.evidenceRevision() ||
            !fresh(facts.observedAtMs(),
                effect.evidenceObservedAt().toEpochMilli()) ||
            level.getGameTime() >= leaseExpiryTick)
            throw new IllegalStateException("companion_native_port_facts_stale");
    }

    private boolean fresh(long observedAtMs, long evidenceAtMs) {
        long now = nowMs.getAsLong();
        return observedAtMs >= evidenceAtMs && observedAtMs <= now &&
            now - observedAtMs <= 2_000;
    }

    private void requireServerThread() {
        if (!server.isSameThread())
            throw new IllegalStateException("companion_native_port_wrong_thread");
    }
}
