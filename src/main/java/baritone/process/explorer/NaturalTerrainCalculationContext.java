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
import baritone.pathing.movement.MovementHelper;
import baritone.utils.BlockStateInterface;
import baritone.utils.ToolSet;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;

import java.util.Collections;
import java.util.Set;

import static baritone.api.pathing.movement.ActionCosts.COST_INF;

/**
 * Deterministic natural-terrain cost profile for {@link baritone.process.RealisticExplorerProcess}
 * and {@link baritone.process.DiamondLoopProcess}.
 * <p>
 * Strongly prefers walking open caves, ridges, and natural ground over robotic tunneling,
 * tree-canopy parkour, water wading, straight-down 1x1 digging, or artificial pillaring/bridging
 * while still permitting normal breaking of explicitly spotted ore blocks or branch-mining
 * corridors when desired.
 */
public class NaturalTerrainCalculationContext extends CalculationContext {

    private static final double TERRAIN_BREAK_MULTIPLIER = 8.0;
    private static final double TERRAIN_PLACE_MULTIPLIER = 4.0;
    private static final double CANOPY_WALK_PENALTY = 12.0;
    private static final double WATER_FLOOR_WALK_PENALTY = 18.0;
    private static final double LAVA_WALL_PROXIMITY_PENALTY = 120.0;
    private static final double LAVA_RIM_PROXIMITY_PENALTY = 35.0;
    private static final double CLIFF_RIM_TUNNEL_PENALTY = 55.0;
    private static final double CLIFF_RIM_SURFACE_PENALTY = 12.0;

    private final boolean allowTunneling;
    private final boolean allowThrowawayOverride;
    private final Set<Block> preferredBreakBlocks;
    private boolean waterCrossingMode;

    public NaturalTerrainCalculationContext(IBaritone baritone, boolean allowTunneling, Set<Block> preferredBreakBlocks) {
        this(baritone, allowTunneling, preferredBreakBlocks, true, false);
    }

    public NaturalTerrainCalculationContext(
            IBaritone baritone,
            boolean allowTunneling,
            Set<Block> preferredBreakBlocks,
            boolean allowThrowaway,
            boolean allowDownward
    ) {
        super(baritone, true);
        this.allowTunneling = allowTunneling;
        this.allowThrowawayOverride = allowThrowaway;
        this.preferredBreakBlocks = preferredBreakBlocks == null ? Collections.emptySet() : preferredBreakBlocks;
        this.allowDownward = allowDownward;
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
        this.allowThrowawayOverride = true;
        this.preferredBreakBlocks = preferredBreakBlocks == null ? Collections.emptySet() : preferredBreakBlocks;
        this.allowDownward = false;
        applyNaturalTuning();
    }

    public NaturalTerrainCalculationContext withWaterCrossing(boolean enabled) {
        this.waterCrossingMode = enabled;
        if (enabled && !allowTunneling) {
            this.walkOnWaterOnePenalty = Math.min(this.walkOnWaterOnePenalty, 2.0);
        }
        return this;
    }

    private void applyNaturalTuning() {
        // Never attempt risky 15-20 block Hay Bale / Powder Snow / Bucket MLG falls into unexplored dark caves
        // or during combat/retreat (village hay bales in inventory would otherwise invite 15-block drops!).
        this.bestMlgStrategy = null;
        if (!allowTunneling) {
            this.jumpPenalty += 2.0;
            this.walkOnWaterOnePenalty = Math.max(this.walkOnWaterOnePenalty, 16.0);
        } else {
            // While staircasing or branch mining underground, never jump off a >= 2-block ledge
            // or ride an underground waterfall down into an unexplored dark cavern floor!
            this.maxFallHeightNoWater = Math.min(this.maxFallHeightNoWater, 1);
            this.walkOnWaterOnePenalty = Math.max(this.walkOnWaterOnePenalty, 60.0);
            this.waterWalkSpeed = Math.max(this.waterWalkSpeed, 40.0);
        }
    }

    @Override
    public double additionalWalkOnCost(int x, int y, int z, BlockState floor) {
        double penalty = 0.0;
        // Always strongly avoid walking/standing directly adjacent to exposed lava waterfalls or lava pool rims
        // (especially under slew-rate aiming where a 0.25-block lateral drift brushes into an adjacent lava stream).
        if (this.bsi != null) {
            boolean lavaAtBody = this.bsi.get0(x + 1, y + 1, z).getBlock() == Blocks.LAVA
                    || this.bsi.get0(x - 1, y + 1, z).getBlock() == Blocks.LAVA
                    || this.bsi.get0(x, y + 1, z + 1).getBlock() == Blocks.LAVA
                    || this.bsi.get0(x, y + 1, z - 1).getBlock() == Blocks.LAVA
                    || this.bsi.get0(x + 1, y + 2, z).getBlock() == Blocks.LAVA
                    || this.bsi.get0(x - 1, y + 2, z).getBlock() == Blocks.LAVA
                    || this.bsi.get0(x, y + 2, z + 1).getBlock() == Blocks.LAVA
                    || this.bsi.get0(x, y + 2, z - 1).getBlock() == Blocks.LAVA;
            if (lavaAtBody) {
                penalty += LAVA_WALL_PROXIMITY_PENALTY;
            } else {
                boolean lavaAtFloorRim = this.bsi.get0(x + 1, y, z).getBlock() == Blocks.LAVA
                        || this.bsi.get0(x - 1, y, z).getBlock() == Blocks.LAVA
                        || this.bsi.get0(x, y, z + 1).getBlock() == Blocks.LAVA
                        || this.bsi.get0(x, y, z - 1).getBlock() == Blocks.LAVA;
                if (lavaAtFloorRim) {
                    penalty += LAVA_RIM_PROXIMITY_PENALTY;
                }
            }
            if (hasSheerCliffDropNeighbor(x, y, z)) {
                penalty += allowTunneling ? CLIFF_RIM_TUNNEL_PENALTY : CLIFF_RIM_SURFACE_PENALTY;
            }
            if (isUnsupportedFallingBlock(this.bsi, x, y, z, floor)) {
                // Floating desert Sand / Red Sand / Gravel suspended over an air pocket, cave, or
                // surface Lava lake: ANY adjacent block update collapses the entire sheet!
                if (allowTunneling || hasLavaBelowColumn(this.bsi, x, y, z, 7)) {
                    return COST_INF;
                }
                penalty += 220.0;
            } else if (allowTunneling && this.bsi.get0(x, y - 1, z).getBlock() == Blocks.LAVA) {
                penalty += 60.0;
            }
            penalty += adjacentEnvironmentalHazardPenalty(x, y, z);
        }
        if (floor == null) {
            return penalty;
        }
        Block b = floor.getBlock();
        if (b == Blocks.WATER) {
            if (!waterCrossingMode) {
                penalty += allowTunneling ? 60.0 : WATER_FLOOR_WALK_PENALTY;
            }
        } else if (b == Blocks.MAGMA_BLOCK || b == Blocks.POINTED_DRIPSTONE) {
            penalty += 80.0;
        }
        if (allowTunneling) {
            return penalty;
        }
        if (b instanceof LeavesBlock) {
            penalty += CANOPY_WALK_PENALTY;
        }
        return penalty;
    }

    /**
     * Penalizes walking directly adjacent to damaging surface/cave hazards (fire, lit campfires,
     * cactus, sweet berry bushes, magma blocks, pointed dripstone) and Deep Dark sculk blocks
     * (Shriekers/Sensors) so slew-rate aiming or combat knockback never brushes into them.
     */
    private double adjacentEnvironmentalHazardPenalty(int x, int y, int z) {
        double p = 0.0;
        boolean nearContactHazard = false;
        boolean nearSculk = false;
        int[][] offsets = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
        for (int[] off : offsets) {
            int nx = x + off[0];
            int nz = z + off[1];
            Block bHead = this.bsi.get0(nx, y + 2, nz).getBlock();
            Block bFeet = this.bsi.get0(nx, y + 1, nz).getBlock();
            Block bFloor = this.bsi.get0(nx, y, nz).getBlock();
            if (isContactHazardBlock(bHead) || isContactHazardBlock(bFeet)
                    || bFloor == Blocks.MAGMA_BLOCK || bFloor == Blocks.POINTED_DRIPSTONE) {
                nearContactHazard = true;
            }
            if (isSculkAlertBlock(bFeet) || isSculkAlertBlock(bFloor)) {
                nearSculk = true;
            }
        }
        if (nearContactHazard) {
            p += 45.0;
        }
        if (nearSculk) {
            p += 160.0;
        }
        return p;
    }

    /**
     * Detects floating gravity blocks ({@code SAND}, {@code RED_SAND}, {@code GRAVEL}) suspended
     * over air or fluid — including multi-layer 1-4 block thick desert sand roofs over surface
     * lava lakes or caves where any adjacent block break triggers a fatal collapse!
     */
    public static boolean isUnsupportedFallingBlock(
            BlockStateInterface bsi,
            int x,
            int y,
            int z,
            BlockState floor
    ) {
        if (bsi == null || floor == null || !(floor.getBlock() instanceof FallingBlock)) {
            return false;
        }
        for (int d = 1; d <= 4; d++) {
            BlockState below = bsi.get0(x, y - d, z);
            if (below.canBeReplaced() || !below.getFluidState().isEmpty()) {
                return true;
            }
            if (!(below.getBlock() instanceof FallingBlock)) {
                return false;
            }
        }
        return false;
    }

    /**
     * Returns {@code true} if {@code Blocks.LAVA} exists within {@code depth} blocks directly
     * below {@code (x, y, z)}.
     */
    public static boolean hasLavaBelowColumn(BlockStateInterface bsi, int x, int y, int z, int depth) {
        if (bsi == null || depth <= 0) {
            return false;
        }
        for (int d = 1; d <= depth; d++) {
            if (bsi.get0(x, y - d, z).getBlock() == Blocks.LAVA) {
                return true;
            }
        }
        return false;
    }

    public static boolean isContactHazardBlock(Block b) {
        return b == Blocks.CACTUS
                || b == Blocks.SWEET_BERRY_BUSH
                || b == Blocks.POINTED_DRIPSTONE
                || b == Blocks.POWDER_SNOW
                || b == Blocks.MAGMA_BLOCK
                || b == Blocks.COBWEB
                || b instanceof net.minecraft.world.level.block.BaseFireBlock
                || b instanceof net.minecraft.world.level.block.CampfireBlock;
    }

    public static boolean isSculkAlertBlock(Block b) {
        return b == Blocks.SCULK_SHRIEKER
                || b == Blocks.SCULK_SENSOR
                || b == Blocks.CALIBRATED_SCULK_SENSOR;
    }

    /**
     * Returns true when any cardinal neighbor of floor {@code (x, floorY, z)} drops at least 4 blocks
     * below {@code floorY} (i.e. a >= 5-block sheer cavern/ravine cliff from {@code feet = floorY + 1}).
     * Solid underground rock exits on the very first lookup per neighbor.
     */
    private boolean hasSheerCliffDropNeighbor(int x, int floorY, int z) {
        return isSheerCliffDropColumn(x + 1, floorY, z)
                || isSheerCliffDropColumn(x - 1, floorY, z)
                || isSheerCliffDropColumn(x, floorY, z + 1)
                || isSheerCliffDropColumn(x, floorY, z - 1);
    }

    private boolean isSheerCliffDropColumn(int nx, int floorY, int nz) {
        if (!this.bsi.worldContainsLoadedChunk(nx, nz)) {
            return false;
        }
        BlockState atFloor = this.bsi.get0(nx, floorY, nz);
        if (MovementHelper.canWalkOn(this, nx, floorY, nz, atFloor)) {
            return false;
        }
        for (int d = 1; d <= 3; d++) {
            int cy = floorY - d;
            if (cy < this.minY) {
                return true;
            }
            if (MovementHelper.canWalkOn(this, nx, cy, nz, this.bsi.get0(nx, cy, nz))) {
                return false;
            }
        }
        return true;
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
        if (!allowThrowawayOverride) {
            return COST_INF;
        }
        // Never sky-bridge horizontally out over a >= 5-block deep cavern/ravine/Lush-Cave abyss
        // (exact h4 13:59 -7 HP & 14:21 38-block chasm death!): 1-3 block gap bridges and MovementPillar
        // (solid block at y-1) have isSheerCliffDropColumn == false and keep working normally, while
        // deep chasms force A* to tunnel/route cleanly around through solid rock!
        if (this.bsi != null && isSheerCliffDropColumn(x, y, z)) {
            return COST_INF;
        }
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
