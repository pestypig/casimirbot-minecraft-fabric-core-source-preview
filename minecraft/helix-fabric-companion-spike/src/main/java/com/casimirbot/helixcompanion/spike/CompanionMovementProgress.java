package com.casimirbot.helixcompanion.spike;

import java.util.HashSet;
import java.util.Set;
import net.minecraft.world.phys.Vec3;

/** Counts an actual route around an obstacle as movement, even when goal distance rises. */
final class CompanionMovementProgress {
    private record Cell(int x, int y, int z) {
        static Cell of(Vec3 position) {
            return new Cell((int) Math.floor(position.x * 2.0D),
                (int) Math.floor(position.y * 2.0D),
                (int) Math.floor(position.z * 2.0D));
        }
    }
    private final Set<Cell> explored = new HashSet<>();
    private double bestGoalDistance = Double.POSITIVE_INFINITY;
    private long noNewGroundTicks;

    boolean stalled(Vec3 position, double goalDistance, long ceilingTicks) {
        Cell cell = Cell.of(position);
        boolean newGround = explored.add(cell);
        boolean approached = goalDistance + 0.05D < bestGoalDistance;
        if (approached) {
            explored.clear();
            explored.add(cell);
        }
        if (newGround || approached) {
            bestGoalDistance = Math.min(bestGoalDistance, goalDistance);
            noNewGroundTicks = 0L;
            return false;
        }
        return ++noNewGroundTicks > ceilingTicks;
    }

    void reset() {
        explored.clear();
        bestGoalDistance = Double.POSITIVE_INFINITY;
        noNewGroundTicks = 0L;
    }
}
