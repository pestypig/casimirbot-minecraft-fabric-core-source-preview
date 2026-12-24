package com.casimirbot.helixcompanion.spike;

import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.Items;

/** Owner-reviewed destinations and source chests for one storage session. */
record CompanionResidentStorageSortPolicy(Map<String, CompanionResidentChestTransfer.Target> chests,
                                          List<Rule> rules, int maxBatches, boolean rankSources, ExactBatch exact) {
    record ExactBatch(int count, int sourceBefore) {}

    CompanionResidentStorageSortPolicy(Map<String, CompanionResidentChestTransfer.Target> chests,
        List<Rule> rules, int maxBatches, boolean rankSources) {
        this(chests, rules, maxBatches, rankSources, null);
    }
    CompanionResidentStorageSortPolicy(Map<String, CompanionResidentChestTransfer.Target> chests,
        List<Rule> rules, int maxBatches) {
        this(chests, rules, maxBatches, false);
    }

    @Override public String toString() {
        String legacy = "CompanionResidentStorageSortPolicy[chests=" + chests + ", rules=" + rules +
            ", maxBatches=" + maxBatches;
        return legacy + (rankSources ? ", rankSources=true" : "") +
            (exact == null ? "" : ", exact_batch_v1=" + exact) + "]";
    }
    record Rule(String item, List<String> sources, String destination) {}
    record Candidate(String source, String destination, CompanionResidentChestTransfer.Plan plan) {}
    record Survey(List<Candidate> choices, boolean blocked) {}

    static CompanionResidentStorageSortPolicy read(JsonObject value, BlockPos min, BlockPos max) {
        if (value == null) throw new IllegalArgumentException("resident_storage_sort_invalid");
        var fields = new HashSet<>(value.keySet());
        boolean rank = fields.remove("rank_sources_with_responses");
        ExactBatch exact = null;
        if (fields.remove("exact_batch_v1")) {
            var cap = value.getAsJsonObject("exact_batch_v1");
            if (!cap.keySet().equals(Set.of("count", "source_before")))
                throw new IllegalArgumentException("resident_storage_sort_invalid");
            exact = new ExactBatch(CompanionResidentChestTransfer.number(cap, "count", 1, 64),
                CompanionResidentChestTransfer.number(cap, "source_before", 1, 1728));
        }
        if (!fields.equals(Set.of("chests", "rules", "max_batches")) ||
            rank && (!value.getAsJsonPrimitive("rank_sources_with_responses").isBoolean() ||
                !value.get("rank_sources_with_responses").getAsBoolean()))
            throw new IllegalArgumentException("resident_storage_sort_invalid");
        var chestRows = value.getAsJsonArray("chests");
        var ruleRows = value.getAsJsonArray("rules");
        if (chestRows.size() < 2 || chestRows.size() > 12 || ruleRows.isEmpty() || ruleRows.size() > 16)
            throw new IllegalArgumentException("resident_storage_sort_invalid");
        var chests = new TreeMap<String, CompanionResidentChestTransfer.Target>();
        var anchors = new HashSet<BlockPos>();
        for (var row : chestRows) {
            var chest = row.getAsJsonObject();
            if (!chest.keySet().equals(Set.of("id", "target"))) throw new IllegalArgumentException("resident_storage_sort_invalid");
            var id = chest.get("id").getAsString();
            var target = CompanionResidentChestTransfer.readTarget(chest.getAsJsonObject("target"));
            if (!id.matches("[a-z0-9][a-z0-9-]{0,31}") || chests.putIfAbsent(id, target) != null ||
                !anchors.add(target.anchor()) || target.partner() != null && !anchors.add(target.partner()))
                throw new IllegalArgumentException("resident_storage_sort_invalid");
        }
        if (anchors.stream().anyMatch(pos -> !CompanionResidentStorageSearch.contains(min, max, pos)) ||
            chests.values().stream().anyMatch(target -> anchors.contains(target.approach()) ||
                !CompanionResidentStorageSearch.contains(min, max, target.approach())))
            throw new IllegalArgumentException("resident_storage_sort_invalid");
        var items = new HashSet<String>();
        var rules = new ArrayList<Rule>();
        for (var row : ruleRows) {
            var rule = row.getAsJsonObject();
            if (!rule.keySet().equals(Set.of("item", "sources", "destination")))
                throw new IllegalArgumentException("resident_storage_sort_invalid");
            String item = rule.get("item").getAsString();
            String destination = rule.get("destination").getAsString();
            var sources = new ArrayList<String>();
            for (var entry : rule.getAsJsonArray("sources")) sources.add(entry.getAsString());
            if (item.length() > 128 || !item.matches("[a-z0-9_.-]+:[a-z0-9_./-]+") || !items.add(item) ||
                !chests.containsKey(destination) || sources.isEmpty() || sources.size() > 11 ||
                new HashSet<>(sources).size() != sources.size() ||
                sources.stream().anyMatch(id -> id.equals(destination) || !chests.containsKey(id)))
                throw new IllegalArgumentException("resident_storage_sort_invalid");
            rules.add(new Rule(item, List.copyOf(sources), destination));
        }
        int batches = CompanionResidentChestTransfer.number(value, "max_batches", 1, 64);
        if (exact != null && (!rank || exact.count() > exact.sourceBefore() || batches != 1 ||
            chests.size() != 2 || rules.size() != 1 || rules.getFirst().sources().size() != 1 ||
            chests.values().stream().anyMatch(c -> c.partner() != null)))
            throw new IllegalArgumentException("resident_storage_sort_invalid");
        return new CompanionResidentStorageSortPolicy(java.util.Collections.unmodifiableMap(chests),
            List.copyOf(rules), batches, rank, exact);
    }

    Survey survey(ServerLevel level, String filter, Set<String> excluded) {
        boolean blocked = false;
        var choices = new ArrayList<Candidate>();
        var offeredSources = new HashSet<String>();
        for (var rule : rules) {
            if (filter != null && !filter.equals(rule.item()) || excluded.contains(rule.destination())) continue;
            var item = BuiltInRegistries.ITEM.getOptional(ResourceLocation.parse(rule.item())).orElse(Items.AIR);
            if (item == Items.AIR) { blocked = true; continue; }
            for (String source : rule.sources()) {
                if (excluded.contains(source) || offeredSources.contains(source)) continue;
                try {
                    var plan = CompanionResidentChestTransfer.prepareBatch(level, chests.get(source),
                        chests.get(rule.destination()), item, exact == null ? 64 : exact.count(), exact != null);
                    if (exact != null && (!admits(source, rule.destination(), plan) ||
                        !CompanionResidentChestTransfer.resolve(level, plan.destination()).isEmpty())) {
                        blocked = true;
                        continue;
                    }
                    offeredSources.add(source);
                    choices.add(new Candidate(source, rule.destination(), plan));
                    if (!rankSources || choices.size() >= 3) return new Survey(choices, blocked);
                } catch (IllegalStateException failure) {
                    // An inaccessible, full or changed chest is reported to the owner.
                    if (!"resident_chest_no_counted_stack".equals(failure.getMessage())) blocked = true;
                }
            }
        }
        return new Survey(choices, blocked);
    }

    boolean admits(String source, String destination, CompanionResidentChestTransfer.Plan plan) {
        String item = BuiltInRegistries.ITEM.getKey(plan.item()).toString();
        return plan.reviewedSlots() != null && plan.guardPost() == null && plan.detour() == null &&
            (exact == null || plan.count() == exact.count() &&
                plan.expectedSourceCount() == exact.sourceBefore() && plan.expectedDestinationCount() == 0) &&
            plan.source().equals(chests.get(source)) && plan.destination().equals(chests.get(destination)) &&
            rules.stream().anyMatch(rule ->
                rule.item().equals(item) && rule.destination().equals(destination) && rule.sources().contains(source));
    }
}
