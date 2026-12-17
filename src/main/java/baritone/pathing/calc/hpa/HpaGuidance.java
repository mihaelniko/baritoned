/*
 * This file is part of Baritone.
 *
 * Baritone is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Baritone is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with Baritone.  If not, see <https://www.gnu.org/licenses/>.
 */

package baritone.pathing.calc.hpa;

import baritone.api.pathing.goals.GoalXZ;
import baritone.api.pathing.movement.ActionCosts;
import baritone.api.utils.BetterBlockPos;
import it.unimi.dsi.fastutil.longs.Long2DoubleOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;

import java.util.Collections;
import java.util.List;

/**
 * Immutable HPA* macro corridor guidance consumed by {@link baritone.pathing.calc.AStarPathFinder}
 * during inflated ARA* passes ({@code weight > 1.0}) to steer around large terrain barriers
 * (oceans, walls, canyons) without affecting admissibility or {@code w = 1.0} optimality.
 */
public final class HpaGuidance {

    /** Ratio mapping HPA* walk-based costs onto Baritone's sprint-based heuristic scale. */
    private static final double MACRO_TO_SPRINT_SCALE = ActionCosts.SPRINT_ONE_BLOCK_COST / ActionCosts.WALK_ONE_BLOCK_COST;

    /** Mild off-corridor heuristic bias (~18 blocks of sprint cost) applied only on inflated passes. */
    private static final double OFF_CORRIDOR_PENALTY = 64.0;
    private static final double HALO_OFFSET = 14.0;

    private final List<BetterBlockPos> portals;
    private final boolean reachedGoal;
    private final double totalMacroCost;
    private final Long2ObjectOpenHashMap<CorridorCell> corridorCells;
    private final Long2DoubleOpenHashMap haloCells;

    static final class CorridorCell {
        final int targetX;
        final int targetY;
        final int targetZ;
        final double remainingAfterTarget;

        CorridorCell(int targetX, int targetY, int targetZ, double remainingAfterTarget) {
            this.targetX = targetX;
            this.targetY = targetY;
            this.targetZ = targetZ;
            this.remainingAfterTarget = remainingAfterTarget;
        }
    }

    HpaGuidance(
            List<BetterBlockPos> portals,
            boolean reachedGoal,
            double totalMacroCost,
            Long2ObjectOpenHashMap<CorridorCell> corridorCells,
            Long2DoubleOpenHashMap haloCells
    ) {
        this.portals = Collections.unmodifiableList(portals);
        this.reachedGoal = reachedGoal;
        this.totalMacroCost = totalMacroCost;
        this.corridorCells = corridorCells;
        this.haloCells = haloCells;
    }

    public List<BetterBlockPos> getPortals() {
        return portals;
    }

    public boolean reachedGoal() {
        return reachedGoal;
    }

    public double getTotalMacroCost() {
        return totalMacroCost;
    }

    public boolean isChunkOnCorridor(int chunkX, int chunkZ) {
        return corridorCells.containsKey(HpaGraph.chunkKey(chunkX, chunkZ));
    }

    /**
     * Computes a macro-guided heuristic for {@code (x, y, z)} used only on inflated ARA* passes ({@code weight > 1.0}).
     * Nodes inside the HPA* corridor receive a smooth gradient toward their chunk's exit portal plus remaining corridor cost;
     * nodes outside receive a mild off-corridor bias so the initial pass follows the macro route around barriers.
     */
    public double guidedHeuristic(int x, int y, int z, double rawH) {
        long chunkKey = HpaGraph.chunkKey(x >> 4, z >> 4);
        CorridorCell cell = corridorCells.get(chunkKey);
        if (cell != null) {
            double toExit = GoalXZ.calculate(x - cell.targetX, z - cell.targetZ);
            int dy = cell.targetY - y;
            if (dy > 0) {
                toExit += dy * ActionCosts.JUMP_ONE_BLOCK_COST;
            } else if (dy < 0) {
                toExit += (-dy) * (ActionCosts.FALL_N_BLOCKS_COST[2] * 0.5);
            }
            double corridorH = toExit + cell.remainingAfterTarget * MACRO_TO_SPRINT_SCALE;
            return Math.max(rawH, corridorH);
        }
        double haloRem = haloCells.get(chunkKey);
        if (!Double.isNaN(haloRem)) {
            return Math.max(rawH, haloRem * MACRO_TO_SPRINT_SCALE) + HALO_OFFSET;
        }
        return rawH + OFF_CORRIDOR_PENALTY;
    }
}
