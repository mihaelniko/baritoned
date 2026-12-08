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

package baritone.process.explorer;

import baritone.api.IBaritone;
import baritone.pathing.movement.CalculationContext;
import baritone.utils.BlockStateInterface;
import baritone.utils.ToolSet;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

import java.util.Collections;
import java.util.Set;

import static baritone.api.pathing.movement.ActionCosts.COST_INF;

/**
 * Deterministic natural-terrain cost profile for {@link baritone.process.RealisticExplorerProcess}.
 * <p>
 * Strongly prefers walking open caves, ridges, and natural floors over robotic tunneling or
 * artificial pillaring/bridging while still permitting normal breaking of explicitly spotted
 * ore blocks or branch-mining corridors when desired.
 */
public class NaturalTerrainCalculationContext extends CalculationContext {

    private static final double TERRAIN_BREAK_MULTIPLIER = 8.0;
    private static final double TERRAIN_PLACE_MULTIPLIER = 4.0;

    private final boolean allowTunneling;
    private final Set<Block> preferredBreakBlocks;

    public NaturalTerrainCalculationContext(IBaritone baritone, boolean allowTunneling, Set<Block> preferredBreakBlocks) {
        super(baritone, true);
        this.allowTunneling = allowTunneling;
        this.preferredBreakBlocks = preferredBreakBlocks == null ? Collections.emptySet() : preferredBreakBlocks;
        applyNaturalTuning();
    }

    /**
     * Headless constructor for unit testing with {@code InMemoryTestWorld}.
     */
    public NaturalTerrainCalculationContext(
            BlockStateInterface bsi,
            ToolSet toolSet,
            boolean allowTunneling,
            Set<Block> preferredBreakBlocks
    ) {
        super(null, true, null, null, bsi, toolSet, true, false, true, 0, 0.0f);
        this.allowTunneling = allowTunneling;
        this.preferredBreakBlocks = preferredBreakBlocks == null ? Collections.emptySet() : preferredBreakBlocks;
        applyNaturalTuning();
    }

    private void applyNaturalTuning() {
        if (!allowTunneling) {
            this.jumpPenalty += 2.0;
        }
    }

    @Override
    public double breakCostMultiplierAt(int x, int y, int z, BlockState current) {
        double base = super.breakCostMultiplierAt(x, y, z, current);
        if (base >= COST_INF) {
            return COST_INF;
        }
        if (allowTunneling || preferredBreakBlocks.contains(current.getBlock())) {
            return base;
        }
        return base * TERRAIN_BREAK_MULTIPLIER;
    }

    @Override
    public double costOfPlacingAt(int x, int y, int z, BlockState current) {
        double base = super.costOfPlacingAt(x, y, z, current);
        if (base >= COST_INF) {
            return COST_INF;
        }
        if (allowTunneling) {
            return base * 1.5;
        }
        return base * TERRAIN_PLACE_MULTIPLIER;
    }
}
