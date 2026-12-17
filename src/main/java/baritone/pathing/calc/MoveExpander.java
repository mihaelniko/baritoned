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

package baritone.pathing.calc;

import baritone.api.pathing.movement.ActionCosts;
import baritone.pathing.movement.CalculationContext;
import baritone.pathing.movement.MlgHelper;
import baritone.pathing.movement.Movement;
import baritone.pathing.movement.MovementHelper;
import baritone.pathing.movement.Moves;
import baritone.pathing.movement.movements.MovementCrawl;
import baritone.pathing.movement.movements.MovementParkour;
import baritone.pathing.movement.movements.MovementSwim;
import baritone.pathing.movement.movements.MovementWindCharge;
import baritone.pathing.precompute.PrecomputedData;
import baritone.utils.BlockStateInterface;
import baritone.utils.pathing.BetterWorldBorder;
import baritone.utils.pathing.MutableMoveResult;
import net.minecraft.core.Direction;
import net.minecraft.core.Vec3i;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.*;

import static baritone.api.pathing.movement.ActionCosts.*;
import static baritone.pathing.precompute.PrecomputedData.*;

/**
 * Flattened, C2-inlinable successor generator replacing the 22-way megamorphic {@link Moves} enum loop.
 * Fetches the center column and 4 cardinal columns once per expanded node and reuses both {@link BlockState}
 * references and 21-bit {@link PrecomputedData} flag words across vertical, cardinal, diagonal, and parkour moves.
 * Preserves exact cost parity with {@link Moves#values()}.
 */
public final class MoveExpander {

    @FunctionalInterface
    public interface EdgeConsumer {
        void accept(int destX, int destY, int destZ, double actionCost, byte moveOrd, byte outDir);
    }

    // Horizontal heading octants: N=0, NE=1, E=2, SE=3, S=4, SW=5, W=6, NW=7; vertical=-1
    public static final byte DIR_VERTICAL = -1;
    public static final byte DIR_NORTH = 0;
    public static final byte DIR_NORTHEAST = 1;
    public static final byte DIR_EAST = 2;
    public static final byte DIR_SOUTHEAST = 3;
    public static final byte DIR_SOUTH = 4;
    public static final byte DIR_SOUTHWEST = 5;
    public static final byte DIR_WEST = 6;
    public static final byte DIR_NORTHWEST = 7;

    private static final double SQRT_2 = Math.sqrt(2.0);

    private static final byte ORD_DOWNWARD = (byte) Moves.DOWNWARD.ordinal();
    private static final byte ORD_PILLAR = (byte) Moves.PILLAR.ordinal();
    private static final byte ORD_SWIM_UP = (byte) Moves.SWIM_UP.ordinal();
    private static final byte ORD_SWIM_DOWN = (byte) Moves.SWIM_DOWN.ordinal();

    // Cardinal order: 0=NORTH, 1=SOUTH, 2=EAST, 3=WEST
    private static final int[] CARD_DX = {0, 0, 1, -1};
    private static final int[] CARD_DZ = {-1, 1, 0, 0};
    private static final byte[] CARD_DIR = {DIR_NORTH, DIR_SOUTH, DIR_EAST, DIR_WEST};
    private static final byte[] ORD_TRAVERSE = {
            (byte) Moves.TRAVERSE_NORTH.ordinal(),
            (byte) Moves.TRAVERSE_SOUTH.ordinal(),
            (byte) Moves.TRAVERSE_EAST.ordinal(),
            (byte) Moves.TRAVERSE_WEST.ordinal()
    };
    private static final byte[] ORD_ASCEND = {
            (byte) Moves.ASCEND_NORTH.ordinal(),
            (byte) Moves.ASCEND_SOUTH.ordinal(),
            (byte) Moves.ASCEND_EAST.ordinal(),
            (byte) Moves.ASCEND_WEST.ordinal()
    };
    private static final byte[] ORD_DESCEND = {
            (byte) Moves.DESCEND_NORTH.ordinal(),
            (byte) Moves.DESCEND_SOUTH.ordinal(),
            (byte) Moves.DESCEND_EAST.ordinal(),
            (byte) Moves.DESCEND_WEST.ordinal()
    };
    private static final byte[] ORD_PARKOUR = {
            (byte) Moves.PARKOUR_NORTH.ordinal(),
            (byte) Moves.PARKOUR_SOUTH.ordinal(),
            (byte) Moves.PARKOUR_EAST.ordinal(),
            (byte) Moves.PARKOUR_WEST.ordinal()
    };
    private static final byte[] ORD_SWIM = {
            (byte) Moves.SWIM_NORTH.ordinal(),
            (byte) Moves.SWIM_SOUTH.ordinal(),
            (byte) Moves.SWIM_EAST.ordinal(),
            (byte) Moves.SWIM_WEST.ordinal()
    };
    private static final byte[] ORD_SWIM_ASCEND = {
            (byte) Moves.SWIM_ASCEND_NORTH.ordinal(),
            (byte) Moves.SWIM_ASCEND_SOUTH.ordinal(),
            (byte) Moves.SWIM_ASCEND_EAST.ordinal(),
            (byte) Moves.SWIM_ASCEND_WEST.ordinal()
    };
    private static final byte[] ORD_SWIM_DESCEND = {
            (byte) Moves.SWIM_DESCEND_NORTH.ordinal(),
            (byte) Moves.SWIM_DESCEND_SOUTH.ordinal(),
            (byte) Moves.SWIM_DESCEND_EAST.ordinal(),
            (byte) Moves.SWIM_DESCEND_WEST.ordinal()
    };
    private static final byte[] ORD_CRAWL = {
            (byte) Moves.CRAWL_NORTH.ordinal(),
            (byte) Moves.CRAWL_SOUTH.ordinal(),
            (byte) Moves.CRAWL_EAST.ordinal(),
            (byte) Moves.CRAWL_WEST.ordinal()
    };
    private static final byte[] ORD_PARKOUR_DESCEND = {
            (byte) Moves.PARKOUR_DESCEND_NORTH.ordinal(),
            (byte) Moves.PARKOUR_DESCEND_SOUTH.ordinal(),
            (byte) Moves.PARKOUR_DESCEND_EAST.ordinal(),
            (byte) Moves.PARKOUR_DESCEND_WEST.ordinal()
    };

    // Diagonal order: 0=NE, 1=NW, 2=SE, 3=SW
    // Corner A = (x, y, destZ) -> NS cardinal index (0=N, 1=S)
    // Corner B = (destX, y, z) -> EW cardinal index (2=E, 3=W)
    private static final int[] DIAG_DX = {1, -1, 1, -1};
    private static final int[] DIAG_DZ = {-1, -1, 1, 1};
    private static final int[] DIAG_CORNER_A_CARD = {0, 0, 1, 1}; // N, N, S, S
    private static final int[] DIAG_CORNER_B_CARD = {2, 3, 2, 3}; // E, W, E, W
    private static final byte[] DIAG_DIR = {DIR_NORTHEAST, DIR_NORTHWEST, DIR_SOUTHEAST, DIR_SOUTHWEST};
    private static final byte[] ORD_DIAGONAL = {
            (byte) Moves.DIAGONAL_NORTHEAST.ordinal(),
            (byte) Moves.DIAGONAL_NORTHWEST.ordinal(),
            (byte) Moves.DIAGONAL_SOUTHEAST.ordinal(),
            (byte) Moves.DIAGONAL_SOUTHWEST.ordinal()
    };
    private static final byte[] ORD_PARKOUR_DIAGONAL = {
            (byte) Moves.PARKOUR_DIAGONAL_NORTHEAST.ordinal(),
            (byte) Moves.PARKOUR_DIAGONAL_NORTHWEST.ordinal(),
            (byte) Moves.PARKOUR_DIAGONAL_SOUTHEAST.ordinal(),
            (byte) Moves.PARKOUR_DIAGONAL_SOUTHWEST.ordinal()
    };
    private static final byte[] ORD_WIND_CHARGE_ASCEND = {
            (byte) Moves.WIND_CHARGE_ASCEND_NORTH.ordinal(),
            (byte) Moves.WIND_CHARGE_ASCEND_SOUTH.ordinal(),
            (byte) Moves.WIND_CHARGE_ASCEND_EAST.ordinal(),
            (byte) Moves.WIND_CHARGE_ASCEND_WEST.ordinal()
    };
    private static final byte[] ORD_WIND_CHARGE_PARKOUR = {
            (byte) Moves.WIND_CHARGE_PARKOUR_NORTH.ordinal(),
            (byte) Moves.WIND_CHARGE_PARKOUR_SOUTH.ordinal(),
            (byte) Moves.WIND_CHARGE_PARKOUR_EAST.ordinal(),
            (byte) Moves.WIND_CHARGE_PARKOUR_WEST.ordinal()
    };

    private static final Direction[] PLACE_DIRS = Movement.HORIZONTALS_BUT_ALSO_DOWN_____SO_EVERY_DIRECTION_EXCEPT_UP;

    private MoveExpander() {
    }

    /**
     * Expands all valid movements out of {@code (x, y, z)} and emits valid edges to {@code consumer}.
     *
     * @return packed {@code long}: high 32 bits = {@code emptyChunksDelta}, low 32 bits = {@code movementsConsideredDelta}
     */
    public static long expandNode(
            CalculationContext context,
            SearchCachePool.SearchBuffers buf,
            int x,
            int y,
            int z,
            EdgeConsumer consumer
    ) {
        final BlockStateInterface bsi = context.bsi;
        final PrecomputedData pre = context.precomputedData;
        final BetterWorldBorder worldBorder = context.worldBorder;
        final long[] bsiKeys = buf.bsiKeys;
        final BlockState[] bsiVals = buf.bsiVals;
        final int minY = context.minY;
        final int maxY = context.maxY;

        int emptyChunks = 0;
        int movesConsidered = 0;

        // 1. Center column loaded once
        final BlockState srcDown = bsi.getFast(x, y - 1, z, bsiKeys, bsiVals);
        final BlockState srcFeet = bsi.getFast(x, y, z, bsiKeys, bsiVals);
        final BlockState srcHead = bsi.getFast(x, y + 1, z, bsiKeys, bsiVals);
        final BlockState srcUp2 = bsi.getFast(x, y + 2, z, bsiKeys, bsiVals);

        final int fSrcDown = pre.flags(srcDown);
        final int fSrcFeet = pre.flags(srcFeet);
        final int fSrcHead = pre.flags(srcHead);
        final int fSrcUp2 = pre.flags(srcUp2);

        final Block srcDownBlock = srcDown.getBlock();
        final Block srcFeetBlock = srcFeet.getBlock();
        final boolean srcDownClimbable = (fSrcDown & IS_CLIMBABLE_MASK) != 0;
        final boolean srcDownBottomSlab = (fSrcDown & IS_BOTTOM_SLAB_MASK) != 0;
        final boolean srcStandingOnBlock = mustBeSolidToWalkOnFast(context, srcDown, fSrcDown, srcFeetBlock);
        final boolean srcFloatingInWater = (fSrcDown & IS_WATER_MASK) != 0 && !srcStandingOnBlock;
        final boolean srcOnSoulSand = srcDownBlock == Blocks.SOUL_SAND;
        final boolean srcOnMagma = srcDownBlock == Blocks.MAGMA_BLOCK;

        // Lazily computed center-column data shared by PILLAR and the 4 ASCEND directions
        BlockState srcUp3 = null;
        int fSrcUp3 = 0;
        boolean srcUp3Fetched = false;
        double srcUp2MineNoFall = -1.0;
        int ascendFallingCheck = -1; // -1=unknown, 0=ok, 1=blocked

        final boolean yInRange = y >= minY && y <= maxY;
        final boolean yUpInRange = y + 1 >= minY && y + 1 <= maxY;
        final boolean yDownInRange = y - 1 >= minY && y - 1 <= maxY;
        final boolean centerInBorder = worldBorder.entirelyContains(x, z);

        final boolean canSwim3D = context.allowUnderwaterSwimming && (fSrcFeet & IS_SUBMERSIBLE_WATER_MASK) != 0;
        final boolean canCrawl = context.allowCrawling && !srcDownClimbable;

        // 2. Vertical moves: DOWNWARD, PILLAR, SWIM_UP & SWIM_DOWN
        final boolean assumeWater = context.assumeWalkOnWater;
        if (centerInBorder) {
            if (canSwim3D) {
                if (yUpInRange) {
                    movesConsidered++;
                    double swimUp = MovementSwim.cost(context, x, y, z, x, y + 1, z);
                    if (swimUp < COST_INF) {
                        consumer.accept(x, y + 1, z, swimUp, ORD_SWIM_UP, DIR_VERTICAL);
                    }
                }
                if (yDownInRange) {
                    movesConsidered++;
                    double swimDown = MovementSwim.cost(context, x, y, z, x, y - 1, z);
                    if (swimDown < COST_INF) {
                        consumer.accept(x, y - 1, z, swimDown, ORD_SWIM_DOWN, DIR_VERTICAL);
                    }
                }
            }
            if (yDownInRange) {
                movesConsidered++;
                if (context.allowDownward) {
                    BlockState srcDown2 = bsi.getFast(x, y - 2, z, bsiKeys, bsiVals);
                    int fSrcDown2 = pre.flags(srcDown2);
                    double cost = COST_INF;
                    if (context.allowBubbleColumns && (fSrcDown & IS_BUBBLE_COLUMN_DOWN_MASK) != 0) {
                        if ((fSrcDown2 & IS_BUBBLE_COLUMN_DOWN_MASK) != 0
                                || pre.canWalkOn(bsi, x, y - 2, z, srcDown2, fSrcDown2, assumeWater)) {
                            cost = BUBBLE_COLUMN_DOWN_COST;
                        }
                    } else if (pre.canWalkOn(bsi, x, y - 2, z, srcDown2, fSrcDown2, assumeWater)) {
                        if (srcDownClimbable) {
                            cost = LADDER_DOWN_ONE_COST;
                        } else if (context.allowScaffolding && (fSrcDown & IS_SCAFFOLDING_MASK) != 0) {
                            cost = LADDER_DOWN_ONE_COST;
                        } else if (context.allowTrapdoors && (fSrcDown & IS_HAND_OPENABLE_TRAPDOOR_MASK) != 0) {
                            if ((fSrcDown & IS_TRAPDOOR_OPEN_MASK) == 0) {
                                cost = context.fallCost(1) + 2.0;
                            } else {
                                cost = MovementHelper.isTrapdoorUsableAsLadder(bsi, x, y - 1, z, srcDown)
                                        ? LADDER_DOWN_ONE_COST
                                        : context.fallCost(1);
                            }
                        } else {
                            double mine = MovementHelper.getMiningDurationTicksFast(context, buf, x, y - 1, z, srcDown, fSrcDown, false);
                            cost = mine >= COST_INF ? COST_INF : context.fallCost(1) + mine;
                        }
                    }
                    if (cost < COST_INF) {
                        consumer.accept(x, y - 1, z, cost, ORD_DOWNWARD, DIR_VERTICAL);
                    }
                }
            }

            if (yUpInRange) {
                movesConsidered++;
                if (context.allowBubbleColumns && (fSrcFeet & IS_BUBBLE_COLUMN_UP_MASK) != 0) {
                    if (pre.canWalkThrough(bsi, x, y + 1, z, srcHead, fSrcHead, assumeWater)) {
                        if (pre.canWalkThrough(bsi, x, y + 2, z, srcUp2, fSrcUp2, assumeWater)) {
                            consumer.accept(x, y + 1, z, BUBBLE_COLUMN_UP_COST, ORD_PILLAR, DIR_VERTICAL);
                        } else if (context.allowTrapdoors
                                && (fSrcUp2 & IS_HAND_OPENABLE_TRAPDOOR_MASK) != 0
                                && (fSrcUp2 & IS_TRAPDOOR_OPEN_MASK) == 0) {
                            consumer.accept(x, y + 1, z, BUBBLE_COLUMN_UP_COST + 2.0, ORD_PILLAR, DIR_VERTICAL);
                        }
                    }
                } else {
                    boolean pillarLadder = (fSrcFeet & IS_CLIMBABLE_MASK) != 0
                            || (context.allowScaffolding && (fSrcFeet & IS_SCAFFOLDING_MASK) != 0)
                            || (context.allowTrapdoors && (fSrcFeet & IS_TRAPDOOR_MASK) != 0
                            && MovementHelper.isTrapdoorUsableAsLadder(bsi, x, y, z, srcFeet));
                    boolean pillarPossible = pillarLadder || (!srcDownClimbable && !srcDownBottomSlab);
                    if (pillarPossible && (fSrcUp2 & IS_FENCE_GATE_MASK) == 0) {
                        if ((fSrcFeet & IS_WATER_MASK) != 0 && (fSrcHead & IS_WATER_MASK) != 0
                                && (fSrcFeet & IS_BUBBLE_COLUMN_DOWN_MASK) == 0
                                && (fSrcHead & IS_BUBBLE_COLUMN_DOWN_MASK) == 0
                                && (fSrcUp2 & IS_LAVA_MASK) == 0
                                && (fSrcUp2 & IS_BUBBLE_COLUMN_DOWN_MASK) == 0
                                && ((fSrcUp2 & IS_WATER_MASK) != 0
                                || pre.canWalkThrough(bsi, x, y + 2, z, srcUp2, fSrcUp2, assumeWater))) {
                            consumer.accept(x, y + 1, z, LADDER_UP_ONE_COST, ORD_PILLAR, DIR_VERTICAL);
                        } else {
                            double placeCost = 0.0;
                            boolean ok = true;
                            if (!pillarLadder) {
                                placeCost = context.costOfPlacingAt(x, y, z, srcFeet);
                                if (placeCost >= COST_INF) {
                                    ok = false;
                                } else if (srcDownBlock instanceof AirBlock) {
                                    placeCost += 0.1;
                                }
                            }
                            if (ok) {
                                boolean badLiquid = ((fSrcFeet & IS_LIQUID_MASK) != 0
                                        && !(worldBorder.canPlaceAt(x, z) && (fSrcDown & CAN_PLACE_AGAINST_MASK) != 0))
                                        || ((fSrcDown & IS_LIQUID_MASK) != 0
                                        && (fSrcDown & IS_WATERLOGGED_SOLID_TOP_MASK) == 0
                                        && assumeWater);
                                boolean badFloat = (srcFeetBlock == Blocks.LILY_PAD || srcFeetBlock instanceof CarpetBlock)
                                        && (fSrcDown & IS_LIQUID_MASK) != 0;
                                if (!badLiquid && !badFloat) {
                                    boolean openableTrapdoorOverhead = context.allowTrapdoors
                                            && (fSrcUp2 & IS_HAND_OPENABLE_TRAPDOOR_MASK) != 0
                                            && (fSrcUp2 & IS_TRAPDOOR_OPEN_MASK) == 0;
                                    double hardness;
                                    if (openableTrapdoorOverhead) {
                                        hardness = 2.0;
                                    } else {
                                        hardness = MovementHelper.getMiningDurationTicksFast(context, buf, x, y + 2, z, srcUp2, fSrcUp2, true);
                                        if (hardness >= COST_INF) {
                                            ok = false;
                                        } else if (hardness != 0.0) {
                                            if ((fSrcUp2 & IS_CLIMBABLE_MASK) != 0
                                                    || (context.allowScaffolding && (fSrcUp2 & IS_SCAFFOLDING_MASK) != 0)) {
                                                hardness = 0.0;
                                            } else {
                                                srcUp3 = bsi.getFast(x, y + 3, z, bsiKeys, bsiVals);
                                                fSrcUp3 = pre.flags(srcUp3);
                                                srcUp3Fetched = true;
                                                if ((fSrcUp3 & IS_FALLING_MASK) != 0
                                                        && ((fSrcUp2 & IS_FALLING_MASK) == 0 || (fSrcHead & IS_FALLING_MASK) == 0)) {
                                                    ok = false;
                                                }
                                            }
                                        }
                                    }
                                    if (ok) {
                                        double cost = pillarLadder
                                                ? LADDER_UP_ONE_COST + (openableTrapdoorOverhead ? hardness : hardness * 5.0)
                                                : JUMP_ONE_BLOCK_COST + placeCost + context.jumpPenalty + hardness;
                                        if (cost < COST_INF) {
                                            consumer.accept(x, y + 1, z, cost, ORD_PILLAR, DIR_VERTICAL);
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // Cached cardinal columns (0=N, 1=S, 2=E, 3=W) reused by DIAGONAL and PARKOUR
        BlockState cDown0 = null, cFeet0 = null, cHead0 = null;
        int fCDown0 = 0, fCFeet0 = 0, fCHead0 = 0;
        BlockState cDown1 = null, cFeet1 = null, cHead1 = null;
        int fCDown1 = 0, fCFeet1 = 0, fCHead1 = 0;
        BlockState cDown2 = null, cFeet2 = null, cHead2 = null;
        int fCDown2 = 0, fCFeet2 = 0, fCHead2 = 0;
        BlockState cDown3 = null, cFeet3 = null, cHead3 = null;
        int fCDown3 = 0, fCFeet3 = 0, fCHead3 = 0;

        final int srcChunkX = x >> 4;
        final int srcChunkZ = z >> 4;

        // 3. 4 Cardinal directions (TRAVERSE, ASCEND, DESCEND/FALL)
        for (int d = 0; d < 4; d++) {
            int destX = x + CARD_DX[d];
            int destZ = z + CARD_DZ[d];

            if (((destX >> 4) != srcChunkX || (destZ >> 4) != srcChunkZ) && !context.isLoaded(destX, destZ)) {
                emptyChunks += 7; // TRAVERSE + ASCEND + DESCEND + SWIM + SWIM_ASCEND + SWIM_DESCEND + CRAWL
                continue;
            }
            if (!worldBorder.entirelyContains(destX, destZ)) {
                continue;
            }

            final BlockState cDown = bsi.getFast(destX, y - 1, destZ, bsiKeys, bsiVals);
            final BlockState cFeet = bsi.getFast(destX, y, destZ, bsiKeys, bsiVals);
            final BlockState cHead = bsi.getFast(destX, y + 1, destZ, bsiKeys, bsiVals);
            final int fCDown = pre.flags(cDown);
            final int fCFeet = pre.flags(cFeet);
            final int fCHead = pre.flags(cHead);

            switch (d) {
                case 0 -> { cDown0 = cDown; cFeet0 = cFeet; cHead0 = cHead; fCDown0 = fCDown; fCFeet0 = fCFeet; fCHead0 = fCHead; }
                case 1 -> { cDown1 = cDown; cFeet1 = cFeet; cHead1 = cHead; fCDown1 = fCDown; fCFeet1 = fCFeet; fCHead1 = fCHead; }
                case 2 -> { cDown2 = cDown; cFeet2 = cFeet; cHead2 = cHead; fCDown2 = fCDown; fCFeet2 = fCFeet; fCHead2 = fCHead; }
                default -> { cDown3 = cDown; cFeet3 = cFeet; cHead3 = cHead; fCDown3 = fCDown; fCFeet3 = fCFeet; fCHead3 = fCHead; }
            }

            final byte outDir = CARD_DIR[d];

            // 3a. TRAVERSE
            if (yInRange) {
                movesConsidered++;
                double travCost = evalTraverse(
                        context, buf, bsi, pre, worldBorder, bsiKeys, bsiVals,
                        x, y, z, destX, destZ,
                        srcDown, srcDownBlock, fSrcDown, srcFeetBlock,
                        srcDownClimbable, srcStandingOnBlock, srcFloatingInWater, srcOnSoulSand, srcOnMagma,
                        cDown, fCDown, cFeet, fCFeet, cHead, fCHead
                );
                if (travCost < COST_INF) {
                    consumer.accept(destX, y, destZ, travCost, ORD_TRAVERSE[d], outDir);
                }
            }

            // 3b. ASCEND
            if (yUpInRange) {
                movesConsidered++;
                if (!srcDownClimbable) {
                    if (ascendFallingCheck == -1) {
                        if (!srcUp3Fetched) {
                            srcUp3 = bsi.getFast(x, y + 3, z, bsiKeys, bsiVals);
                            fSrcUp3 = pre.flags(srcUp3);
                            srcUp3Fetched = true;
                        }
                        if ((fSrcUp3 & IS_FALLING_MASK) != 0
                                && (pre.canWalkThrough(bsi, x, y + 1, z, srcHead, fSrcHead, assumeWater) || (fSrcUp2 & IS_FALLING_MASK) == 0)) {
                            ascendFallingCheck = 1;
                        } else {
                            ascendFallingCheck = 0;
                        }
                    }
                    if (ascendFallingCheck == 0) {
                        boolean jumpingToBottomSlab = (fCFeet & IS_BOTTOM_SLAB_MASK) != 0;
                        if (!srcDownBottomSlab || jumpingToBottomSlab || context.canStepFullBlock) {
                            double additionalPlacementCost = 0.0;
                            boolean canAscend = true;
                            if (!pre.canWalkOn(bsi, destX, y, destZ, cFeet, fCFeet, assumeWater)) {
                                additionalPlacementCost = context.costOfPlacingAt(destX, y, destZ, cFeet);
                                if (additionalPlacementCost >= COST_INF || !pre.isReplaceable(bsi, destX, y, destZ, cFeet, fCFeet)) {
                                    canAscend = false;
                                } else {
                                    canAscend = hasSideOrDownPlaceOption(bsi, pre, worldBorder, bsiKeys, bsiVals, destX, y, destZ, x, z);
                                }
                            }
                            if (canAscend) {
                                if (srcUp2MineNoFall < 0.0) {
                                    srcUp2MineNoFall = MovementHelper.getMiningDurationTicksFast(context, buf, x, y + 2, z, srcUp2, fSrcUp2, false);
                                }
                                if (srcUp2MineNoFall < COST_INF) {
                                    double walk;
                                    if (context.canStepFullBlock) {
                                        if (cFeet.is(Blocks.SOUL_SAND)) {
                                            walk = context.soulSandWalkCost;
                                        } else if (cFeet.is(Blocks.MAGMA_BLOCK)) {
                                            walk = context.frostWalker == 0 ? context.sneakOneBlockCost : context.walkOneBlockCost;
                                        } else {
                                            walk = context.walkOneBlockCost;
                                        }
                                    } else if (jumpingToBottomSlab) {
                                        if (srcDownBottomSlab) {
                                            walk = Math.max(JUMP_ONE_BLOCK_COST, context.walkOneBlockCost) + context.jumpPenalty;
                                        } else {
                                            walk = context.walkOneBlockCost;
                                        }
                                    } else {
                                        if (cFeet.is(Blocks.SOUL_SAND)) {
                                            walk = context.soulSandWalkCost;
                                        } else if (cFeet.is(Blocks.MAGMA_BLOCK)) {
                                            walk = context.frostWalker == 0 ? context.sneakOneBlockCost : context.walkOneBlockCost;
                                        } else {
                                            walk = Math.max(JUMP_ONE_BLOCK_COST, context.walkOneBlockCost);
                                        }
                                        walk += context.jumpPenalty;
                                    }
                                    double mine1 = srcUp2MineNoFall;
                                    double mine2 = MovementHelper.getMiningDurationTicksFast(context, buf, destX, y + 1, destZ, cHead, fCHead, false);
                                    if (mine2 < COST_INF) {
                                        BlockState destUp2 = bsi.getFast(destX, y + 2, destZ, bsiKeys, bsiVals);
                                        int fDestUp2 = pre.flags(destUp2);
                                        double mine3 = MovementHelper.getMiningDurationTicksFast(context, buf, destX, y + 2, destZ, destUp2, fDestUp2, true);
                                        if (mine3 < COST_INF) {
                                            if (srcFloatingInWater) {
                                                mine1 *= 5.0;
                                                mine2 *= 5.0;
                                                mine3 *= 5.0;
                                            }
                                            double totalCost = walk + additionalPlacementCost + context.additionalWalkOnCost(destX, y, destZ, cFeet) + mine1;
                                            if (totalCost < COST_INF) {
                                                totalCost += mine2;
                                                if (totalCost < COST_INF) {
                                                    totalCost += mine3;
                                                    if (totalCost < COST_INF) {
                                                        consumer.accept(destX, y + 1, destZ, totalCost, ORD_ASCEND[d], outDir);
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 3c. DESCEND / FALL
            if (yDownInRange) {
                movesConsidered++;
                if (!srcDownClimbable) {
                    evalDescendOrFall(
                            context, buf, bsi, pre, bsiKeys, bsiVals,
                            x, y, z, destX, destZ, minY,
                            srcOnSoulSand, srcFloatingInWater, cDown, fCDown, cFeet, fCFeet, cHead, fCHead,
                            ORD_DESCEND[d], outDir, consumer
                    );
                }
            }

            // 3d. 3D Underwater Swimming (SWIM, SWIM_ASCEND, SWIM_DESCEND)
            if (canSwim3D) {
                if (yInRange) {
                    movesConsidered++;
                    double sc = MovementSwim.cost(context, x, y, z, destX, y, destZ);
                    if (sc < COST_INF) {
                        consumer.accept(destX, y, destZ, sc, ORD_SWIM[d], outDir);
                    }
                }
                if (yUpInRange) {
                    movesConsidered++;
                    double sa = MovementSwim.cost(context, x, y, z, destX, y + 1, destZ);
                    if (sa < COST_INF) {
                        consumer.accept(destX, y + 1, destZ, sa, ORD_SWIM_ASCEND[d], outDir);
                    }
                }
                if (yDownInRange) {
                    movesConsidered++;
                    double sd = MovementSwim.cost(context, x, y, z, destX, y - 1, destZ);
                    if (sd < COST_INF) {
                        consumer.accept(destX, y - 1, destZ, sd, ORD_SWIM_DESCEND[d], outDir);
                    }
                }
            }

            // 3e. 1-Block Crawling (CRAWL)
            if (canCrawl && yInRange) {
                movesConsidered++;
                if (!pre.canWalkThrough(bsi, destX, y + 1, destZ, cHead, fCHead, assumeWater)) {
                    double cc = MovementCrawl.cost(context, x, y, z, destX, destZ);
                    if (cc < COST_INF) {
                        consumer.accept(destX, y, destZ, cc, ORD_CRAWL[d], outDir);
                    }
                }
            }
        }

        // 4. 4 Diagonal directions (NE, NW, SE, SW)
        for (int i = 0; i < 4; i++) {
            int destX = x + DIAG_DX[i];
            int destZ = z + DIAG_DZ[i];

            if (((destX >> 4) != srcChunkX || (destZ >> 4) != srcChunkZ) && !context.isLoaded(destX, destZ)) {
                emptyChunks++;
                continue;
            }
            if (!worldBorder.entirelyContains(destX, destZ) || !yInRange) {
                continue;
            }
            movesConsidered++;
            if (srcDownClimbable) {
                continue;
            }

            // Corner A = (x, y, destZ) -> N(0) or S(1)
            BlockState aDown, aFeet, aHead;
            int fADown, fAFeet, fAHead;
            if (DIAG_CORNER_A_CARD[i] == 0) {
                aDown = cDown0; aFeet = cFeet0; aHead = cHead0;
                fADown = fCDown0; fAFeet = fCFeet0; fAHead = fCHead0;
            } else {
                aDown = cDown1; aFeet = cFeet1; aHead = cHead1;
                fADown = fCDown1; fAFeet = fCFeet1; fAHead = fCHead1;
            }
            if (aFeet == null) {
                aDown = bsi.getFast(x, y - 1, destZ, bsiKeys, bsiVals);
                aFeet = bsi.getFast(x, y, destZ, bsiKeys, bsiVals);
                aHead = bsi.getFast(x, y + 1, destZ, bsiKeys, bsiVals);
                fADown = pre.flags(aDown);
                fAFeet = pre.flags(aFeet);
                fAHead = pre.flags(aHead);
            }

            // Corner B = (destX, y, z) -> E(2) or W(3)
            BlockState bDown, bFeet, bHead;
            int fBDown, fBFeet, fBHead;
            if (DIAG_CORNER_B_CARD[i] == 2) {
                bDown = cDown2; bFeet = cFeet2; bHead = cHead2;
                fBDown = fCDown2; fBFeet = fCFeet2; fBHead = fCHead2;
            } else {
                bDown = cDown3; bFeet = cFeet3; bHead = cHead3;
                fBDown = fCDown3; fBFeet = fCFeet3; fBHead = fCHead3;
            }
            if (bFeet == null) {
                bDown = bsi.getFast(destX, y - 1, z, bsiKeys, bsiVals);
                bFeet = bsi.getFast(destX, y, z, bsiKeys, bsiVals);
                bHead = bsi.getFast(destX, y + 1, z, bsiKeys, bsiVals);
                fBDown = pre.flags(bDown);
                fBFeet = pre.flags(bFeet);
                fBHead = pre.flags(bHead);
            }

            evalDiagonal(
                    context, bsi, pre, bsiKeys, bsiVals,
                    x, y, z, destX, destZ,
                    srcFeet, fSrcFeet, srcUp2, fSrcUp2,
                    srcStandingOnBlock, srcOnSoulSand, srcOnMagma,
                    aDown, fADown, aFeet, fAFeet, aHead, fAHead,
                    bDown, fBDown, bFeet, fBFeet, bHead, fBHead,
                    ORD_DIAGONAL[i], DIAG_DIR[i], consumer
            );
        }

        // 5. 4 Parkour directions (outer-gated once)
        if (yInRange) {
            boolean parkourOuterOk = context.allowParkour
                    && (context.allowJumpAtBuildLimit || y < maxY)
                    && !srcDownClimbable
                    && !srcDownBottomSlab
                    && !(srcDownBlock instanceof StairBlock)
                    && (fSrcFeet & IS_LIQUID_MASK) == 0
                    && !(context.assumeWalkOnWater && (fSrcDown & IS_LIQUID_MASK) != 0 && (fSrcDown & IS_WATERLOGGED_SOLID_TOP_MASK) == 0);

            int maxJump = 0;
            boolean srcUp2FullyPassable = false;
            boolean srcUp2PassableChecked = false;
            if (parkourOuterOk) {
                if (context.allowWalkOnMagmaBlocks && srcOnMagma) {
                    maxJump = 2;
                } else if (srcOnSoulSand) {
                    maxJump = 2;
                } else if (context.canSprint) {
                    maxJump = 4;
                } else {
                    maxJump = 3;
                }
            }

            for (int d = 0; d < 4; d++) {
                int xDiff = CARD_DX[d];
                int zDiff = CARD_DZ[d];
                int checkX = x + (xDiff << 2);
                int checkZ = z + (zDiff << 2);
                if (((checkX >> 4) != srcChunkX || (checkZ >> 4) != srcChunkZ) && !context.isLoaded(checkX, checkZ)) {
                    continue; // dynamicXZ == true: does not increment emptyChunks
                }
                movesConsidered++;
                if (!parkourOuterOk) {
                    continue;
                }

                // Reuse adjacent cardinal column (x + xDiff, y - 1..y + 1, z + zDiff)
                BlockState adjDown, adjFeet, adjHead;
                int fAdjDown, fAdjFeet, fAdjHead;
                switch (d) {
                    case 0 -> { adjDown = cDown0; adjFeet = cFeet0; adjHead = cHead0; fAdjDown = fCDown0; fAdjFeet = fCFeet0; fAdjHead = fCHead0; }
                    case 1 -> { adjDown = cDown1; adjFeet = cFeet1; adjHead = cHead1; fAdjDown = fCDown1; fAdjFeet = fCFeet1; fAdjHead = fCHead1; }
                    case 2 -> { adjDown = cDown2; adjFeet = cFeet2; adjHead = cHead2; fAdjDown = fCDown2; fAdjFeet = fCFeet2; fAdjHead = fCHead2; }
                    default -> { adjDown = cDown3; adjFeet = cFeet3; adjHead = cHead3; fAdjDown = fCDown3; fAdjFeet = fCFeet3; fAdjHead = fCHead3; }
                }
                int adjX = x + xDiff;
                int adjZ = z + zDiff;
                if (adjFeet == null) {
                    adjFeet = bsi.getFast(adjX, y, adjZ, bsiKeys, bsiVals);
                    fAdjFeet = pre.flags(adjFeet);
                }
                if (!pre.fullyPassable(bsi, adjX, y, adjZ, adjFeet, fAdjFeet)) {
                    continue;
                }
                if (adjDown == null) {
                    adjDown = bsi.getFast(adjX, y - 1, adjZ, bsiKeys, bsiVals);
                    fAdjDown = pre.flags(adjDown);
                }
                if (pre.canWalkOn(bsi, adjX, y - 1, adjZ, adjDown, fAdjDown, assumeWater)) {
                    continue;
                }
                if ((fAdjDown & AVOID_WALKING_INTO_MASK) != 0 && (fAdjDown & IS_WATER_MASK) == 0) {
                    continue;
                }
                if (adjHead == null) {
                    adjHead = bsi.getFast(adjX, y + 1, adjZ, bsiKeys, bsiVals);
                    fAdjHead = pre.flags(adjHead);
                }
                if (!pre.fullyPassable(bsi, adjX, y + 1, adjZ, adjHead, fAdjHead)) {
                    continue;
                }
                BlockState adjUp2 = bsi.getFast(adjX, y + 2, adjZ, bsiKeys, bsiVals);
                if (!pre.fullyPassable(bsi, adjX, y + 2, adjZ, adjUp2, pre.flags(adjUp2))) {
                    continue;
                }
                if (!srcUp2PassableChecked) {
                    srcUp2FullyPassable = pre.fullyPassable(bsi, x, y + 2, z, srcUp2, fSrcUp2);
                    srcUp2PassableChecked = true;
                }
                if (!srcUp2FullyPassable) {
                    continue;
                }

                evalParkourDirection(
                        context, bsi, pre, worldBorder, bsiKeys, bsiVals,
                        x, y, z, xDiff, zDiff, maxJump,
                        ORD_PARKOUR[d], CARD_DIR[d], consumer
                );
            }

            // 5b. Descending Cardinal Parkour (outer-gated once)
            if (parkourOuterOk && context.allowDescendingParkour) {
                MutableMoveResult pRes = buf.moveResult;
                for (int d = 0; d < 4; d++) {
                    int xDiff = CARD_DX[d];
                    int zDiff = CARD_DZ[d];
                    int checkX = x + xDiff * 5;
                    int checkZ = z + zDiff * 5;
                    if (((checkX >> 4) != srcChunkX || (checkZ >> 4) != srcChunkZ) && !context.isLoaded(checkX, checkZ)) {
                        continue;
                    }
                    movesConsidered++;
                    pRes.reset();
                    MovementParkour.costDescend(context, x, y, z, xDiff, zDiff, pRes);
                    if (pRes.cost < COST_INF && worldBorder.entirelyContains(pRes.x, pRes.z)) {
                        consumer.accept(pRes.x, pRes.y, pRes.z, pRes.cost, ORD_PARKOUR_DESCEND[d], CARD_DIR[d]);
                    }
                }
            }

            // 5c. Diagonal Parkour (outer-gated once)
            if (parkourOuterOk && context.allowDiagonalParkour) {
                MutableMoveResult pRes = buf.moveResult;
                for (int i = 0; i < 4; i++) {
                    int xDiff = DIAG_DX[i];
                    int zDiff = DIAG_DZ[i];
                    int checkX = x + xDiff * 3;
                    int checkZ = z + zDiff * 3;
                    if (((checkX >> 4) != srcChunkX || (checkZ >> 4) != srcChunkZ) && !context.isLoaded(checkX, checkZ)) {
                        continue;
                    }
                    movesConsidered++;
                    pRes.reset();
                    MovementParkour.costDiagonal(context, x, y, z, xDiff, zDiff, pRes);
                    if (pRes.cost < COST_INF && worldBorder.entirelyContains(pRes.x, pRes.z)) {
                        consumer.accept(pRes.x, pRes.y, pRes.z, pRes.cost, ORD_PARKOUR_DIAGONAL[i], DIAG_DIR[i]);
                    }
                }
            }
        }

        // 6. Wind-Charge Mobility (outer-gated once; zero overhead when allowWindCharge is false or empty)
        if (context.canUseWindCharge) {
            MutableMoveResult wRes = buf.moveResult;
            // 6a. Vertical ledge climbs (2..windChargeMaxClimbHeight)
            if (y + 2 <= context.maxY && y + 2 >= context.minY) {
                for (int d = 0; d < 4; d++) {
                    int xDiff = CARD_DX[d];
                    int zDiff = CARD_DZ[d];
                    int checkX = x + xDiff;
                    int checkZ = z + zDiff;
                    if (((checkX >> 4) != srcChunkX || (checkZ >> 4) != srcChunkZ) && !context.isLoaded(checkX, checkZ)) {
                        continue;
                    }
                    movesConsidered++;
                    wRes.reset();
                    MovementWindCharge.costAscend(context, x, y, z, xDiff, zDiff, wRes);
                    if (wRes.cost < COST_INF && worldBorder.entirelyContains(wRes.x, wRes.z)) {
                        consumer.accept(wRes.x, wRes.y, wRes.z, wRes.cost, ORD_WIND_CHARGE_ASCEND[d], CARD_DIR[d]);
                    }
                }
            }
            // 6b. Long-gap parkour boosts (5..windChargeMaxGap)
            if (yInRange && context.allowParkour && context.canSprint) {
                for (int d = 0; d < 4; d++) {
                    int xDiff = CARD_DX[d];
                    int zDiff = CARD_DZ[d];
                    int checkX = x + xDiff * 5;
                    int checkZ = z + zDiff * 5;
                    if (((checkX >> 4) != srcChunkX || (checkZ >> 4) != srcChunkZ) && !context.isLoaded(checkX, checkZ)) {
                        continue;
                    }
                    movesConsidered++;
                    wRes.reset();
                    MovementWindCharge.costParkour(context, x, y, z, xDiff, zDiff, wRes);
                    if (wRes.cost < COST_INF && worldBorder.entirelyContains(wRes.x, wRes.z)) {
                        consumer.accept(wRes.x, wRes.y, wRes.z, wRes.cost, ORD_WIND_CHARGE_PARKOUR[d], CARD_DIR[d]);
                    }
                }
            }
        }

        return (((long) emptyChunks) << 32) | (movesConsidered & 0xFFFFFFFFL);
    }

    private static double evalTraverse(
            CalculationContext context,
            SearchCachePool.SearchBuffers buf,
            BlockStateInterface bsi,
            PrecomputedData pre,
            BetterWorldBorder worldBorder,
            long[] bsiKeys,
            BlockState[] bsiVals,
            int x, int y, int z, int destX, int destZ,
            BlockState srcDown, Block srcDownBlock, int fSrcDown, Block srcFeetBlock,
            boolean srcDownClimbable, boolean srcStandingOnBlock, boolean srcFloatingInWater, boolean srcOnSoulSand, boolean srcOnMagma,
            BlockState destOn, int fDestOn,
            BlockState pb1, int fPb1,
            BlockState pb0, int fPb0
    ) {
        boolean frostWalker = srcStandingOnBlock
                && !context.assumeWalkOnWater
                && context.frostWalker != 0
                && (fDestOn & IS_FROST_WALKER_TARGET_MASK) != 0;
        boolean bubbleWalk = context.allowBubbleColumns
                && (fDestOn & IS_BUBBLE_COLUMN_UP_MASK) != 0
                && (fPb1 & IS_BUBBLE_COLUMN_UP_MASK) != 0;

        if (frostWalker || bubbleWalk || pre.canWalkOn(bsi, destX, y - 1, destZ, destOn, fDestOn, context.assumeWalkOnWater)) {
            double wc = context.walkOneBlockCost;
            boolean water = false;
            boolean sneaking = false;
            if (((fPb0 | fPb1) & IS_WATER_MASK) != 0) {
                wc = context.waterWalkSpeed;
                water = true;
            } else {
                Block destOnBlock = destOn.getBlock();
                if (destOnBlock == Blocks.SOUL_SAND) {
                    wc += (context.soulSandWalkCost - context.walkOneBlockCost) / 2;
                } else if (context.allowWalkOnMagmaBlocks && destOnBlock == Blocks.MAGMA_BLOCK) {
                    if (context.frostWalker == 0) {
                        sneaking = true;
                    }
                    wc += sneaking ? (context.sneakOneBlockCost - context.walkOneBlockCost) / 2 : 0;
                } else if (frostWalker) {
                    // no penalty
                } else if (destOnBlock == Blocks.WATER) {
                    wc += context.walkOnWaterOnePenalty;
                }
                if (srcOnSoulSand) {
                    wc += (context.soulSandWalkCost - context.walkOneBlockCost) / 2;
                } else if (context.allowWalkOnMagmaBlocks && srcOnMagma) {
                    if (context.frostWalker == 0) {
                        sneaking = true;
                    }
                    wc += sneaking ? (context.sneakOneBlockCost - context.walkOneBlockCost) / 2 : 0;
                }
            }
            wc += context.additionalWalkOnCost(destX, y - 1, destZ, destOn);
            double hardness1 = MovementHelper.getMiningDurationTicksFast(context, buf, destX, y, destZ, pb1, fPb1, false);
            if (hardness1 >= COST_INF) {
                return COST_INF;
            }
            double hardness2 = MovementHelper.getMiningDurationTicksFast(context, buf, destX, y + 1, destZ, pb0, fPb0, true);
            if (hardness2 >= COST_INF) {
                return COST_INF;
            }
            if (hardness1 == 0.0 && hardness2 == 0.0) {
                if (!water && !sneaking && context.canSprint) {
                    wc *= context.sprintMultiplier;
                }
                return wc;
            }
            if (srcDownClimbable || srcFloatingInWater) {
                hardness1 *= 5.0;
                hardness2 *= 5.0;
            }
            return wc + hardness1 + hardness2;
        }

        // Bridge
        if (srcDownClimbable) {
            return COST_INF;
        }
        if (!pre.isReplaceable(bsi, destX, y - 1, destZ, destOn, fDestOn)) {
            return COST_INF;
        }
        boolean throughWater = ((fPb0 | fPb1) & IS_WATER_MASK) != 0;
        if ((fDestOn & IS_WATER_MASK) != 0 && throughWater) {
            return COST_INF;
        }
        double placeCost = context.costOfPlacingAt(destX, y - 1, destZ, destOn);
        if (placeCost >= COST_INF) {
            return COST_INF;
        }
        double hardness1 = MovementHelper.getMiningDurationTicksFast(context, buf, destX, y, destZ, pb1, fPb1, false);
        if (hardness1 >= COST_INF) {
            return COST_INF;
        }
        double hardness2 = MovementHelper.getMiningDurationTicksFast(context, buf, destX, y + 1, destZ, pb0, fPb0, true);
        if (hardness2 >= COST_INF) {
            return COST_INF;
        }
        if (srcFloatingInWater) {
            hardness1 *= 5.0;
            hardness2 *= 5.0;
        }
        double wc = throughWater ? context.waterWalkSpeed : context.walkOneBlockCost;
        if (hasSideOrDownPlaceOption(bsi, pre, worldBorder, bsiKeys, bsiVals, destX, y - 1, destZ, x, z)) {
            return wc + placeCost + hardness1 + hardness2;
        }
        // Backplace
        if (srcOnSoulSand || (srcDownBlock instanceof SlabBlock && srcDown.getValue(SlabBlock.TYPE) != SlabType.DOUBLE)) {
            return COST_INF;
        }
        if (!srcStandingOnBlock) {
            return COST_INF;
        }
        if ((srcFeetBlock == Blocks.LILY_PAD || srcFeetBlock instanceof CarpetBlock) && (fSrcDown & IS_LIQUID_MASK) != 0) {
            return COST_INF;
        }
        wc = wc * (context.sneakOneBlockCost / context.walkOneBlockCost);
        return wc + placeCost + hardness1 + hardness2;
    }

    private static void evalDescendOrFall(
            CalculationContext context,
            SearchCachePool.SearchBuffers buf,
            BlockStateInterface bsi,
            PrecomputedData pre,
            long[] bsiKeys,
            BlockState[] bsiVals,
            int x, int y, int z, int destX, int destZ, int minY,
            boolean srcOnSoulSand, boolean srcFloatingInWater,
            BlockState destDown, int fDestDown,
            BlockState destFeet, int fDestFeet,
            BlockState destHead, int fDestHead,
            byte moveOrd, byte outDir,
            EdgeConsumer consumer
    ) {
        double totalCost = MovementHelper.getMiningDurationTicksFast(context, buf, destX, y - 1, destZ, destDown, fDestDown, false);
        if (totalCost >= COST_INF) {
            return;
        }
        totalCost += MovementHelper.getMiningDurationTicksFast(context, buf, destX, y, destZ, destFeet, fDestFeet, false);
        if (totalCost >= COST_INF) {
            return;
        }
        totalCost += MovementHelper.getMiningDurationTicksFast(context, buf, destX, y + 1, destZ, destHead, fDestHead, true);
        if (totalCost >= COST_INF) {
            return;
        }
        if (totalCost > 0.0 && srcFloatingInWater) {
            totalCost *= 5.0;
            if (totalCost >= COST_INF) {
                return;
            }
        }

        BlockState below = bsi.getFast(destX, y - 2, destZ, bsiKeys, bsiVals);
        int fBelow = pre.flags(below);
        if (!pre.canWalkOn(bsi, destX, y - 2, destZ, below, fBelow, context.assumeWalkOnWater)) {
            evalDynamicFall(
                    context, bsi, pre, bsiKeys, bsiVals,
                    y, destX, destZ, minY, totalCost, below, fBelow,
                    moveOrd, outDir, consumer
            );
            return;
        }

        if ((fDestDown & IS_CLIMBABLE_MASK) != 0 || (context.allowScaffolding && (fDestDown & IS_SCAFFOLDING_MASK) != 0)) {
            return;
        }
        if (context.frostWalker != 0 && (fDestDown & IS_FROST_WALKER_TARGET_MASK) != 0) {
            return;
        }

        double walk = context.walkOffBlockCost;
        if (srcOnSoulSand) {
            walk *= context.soulSandWalkCost / context.walkOneBlockCost;
        }
        totalCost += walk + Math.max(context.fallCost(1), context.centerAfterFallCost)
                + context.additionalWalkOnCost(destX, y - 2, destZ, below);
        if (totalCost < COST_INF) {
            consumer.accept(destX, y - 1, destZ, totalCost, moveOrd, outDir);
        }
    }

    private static void evalDynamicFall(
            CalculationContext context,
            BlockStateInterface bsi,
            PrecomputedData pre,
            long[] bsiKeys,
            BlockState[] bsiVals,
            int y, int destX, int destZ, int minY,
            double frontBreak,
            BlockState below, int fBelow,
            byte moveOrd, byte outDir,
            EdgeConsumer consumer
    ) {
        if (frontBreak != 0.0) {
            BlockState aboveHead = bsi.getFast(destX, y + 2, destZ, bsiKeys, bsiVals);
            if ((pre.flags(aboveHead) & IS_FALLING_MASK) != 0) {
                return;
            }
        }
        final boolean assumeWater = context.assumeWalkOnWater;
        if (!pre.canWalkThrough(bsi, destX, y - 2, destZ, below, fBelow, assumeWater)) {
            return;
        }
        double costSoFar = 0.0;
        int effectiveStartHeight = y;
        for (int fallHeight = 3; true; fallHeight++) {
            int newY = y - fallHeight;
            if (newY < minY) {
                return;
            }
            boolean reachedMinimum = fallHeight >= context.minFallHeight;
            BlockState ontoBlock = bsi.getFast(destX, newY, destZ, bsiKeys, bsiVals);
            int fOnto = pre.flags(ontoBlock);
            int unprotectedFallHeight = fallHeight - (y - effectiveStartHeight);
            double tentativeCost = context.walkOffBlockCost + context.fallCost(unprotectedFallHeight) + frontBreak + costSoFar;

            if (reachedMinimum && context.allowBubbleColumns && (fOnto & IS_BUBBLE_COLUMN_UP_MASK) != 0) {
                if (tentativeCost < COST_INF) {
                    consumer.accept(destX, newY, destZ, tentativeCost, moveOrd, outDir);
                }
                return;
            }
            if (reachedMinimum && (fOnto & IS_WATER_MASK) != 0 && (fOnto & IS_WATERLOGGED_SOLID_TOP_MASK) == 0) {
                if (!pre.canWalkThrough(bsi, destX, newY, destZ, ontoBlock, fOnto, assumeWater)) {
                    return;
                }
                if (assumeWater) {
                    return;
                }
                if (MovementHelper.isFlowing(destX, newY, destZ, ontoBlock, bsi)) {
                    return;
                }
                BlockState underWater = bsi.getFast(destX, newY - 1, destZ, bsiKeys, bsiVals);
                if (!pre.canWalkOn(bsi, destX, newY - 1, destZ, underWater, pre.flags(underWater), assumeWater)) {
                    return;
                }
                double waterFallCost = tentativeCost
                        + context.walkOnWaterOnePenalty
                        + context.additionalWalkOnCost(destX, newY - 1, destZ, ontoBlock);
                if (waterFallCost < COST_INF) {
                    consumer.accept(destX, newY, destZ, waterFallCost, moveOrd, outDir);
                }
                return;
            }
            if (reachedMinimum && context.allowFallIntoLava && (fOnto & IS_LAVA_MASK) != 0) {
                if (tentativeCost < COST_INF) {
                    consumer.accept(destX, newY, destZ, tentativeCost, moveOrd, outDir);
                }
                return;
            }
            if (unprotectedFallHeight <= 11 && (fOnto & IS_CLIMBABLE_MASK) != 0) {
                costSoFar += context.fallCost(unprotectedFallHeight - 1);
                costSoFar += LADDER_DOWN_ONE_COST;
                effectiveStartHeight = newY;
                continue;
            }
            if (pre.canWalkThrough(bsi, destX, newY, destZ, ontoBlock, fOnto, assumeWater)) {
                continue;
            }
            if (!pre.canWalkOn(bsi, destX, newY, destZ, ontoBlock, fOnto, assumeWater)) {
                return;
            }
            if ((fOnto & IS_BOTTOM_SLAB_MASK) != 0) {
                return;
            }
            if (reachedMinimum && unprotectedFallHeight <= context.maxFallHeightNoWater + 1) {
                double solidFallCost = tentativeCost + context.additionalWalkOnCost(destX, newY, destZ, ontoBlock);
                if (solidFallCost < COST_INF) {
                    consumer.accept(destX, newY + 1, destZ, solidFallCost, moveOrd, outDir);
                }
                return;
            }
            if (reachedMinimum
                    && context.bestMlgStrategy != null
                    && context.worldBorder.canPlaceAt(destX, destZ)
                    && !context.isPossiblyProtected(destX, newY + 1, destZ)) {
                BlockState placeIn = bsi.getFast(destX, newY + 1, destZ, bsiKeys, bsiVals);
                if (pre.isReplaceable(bsi, destX, newY + 1, destZ, placeIn, pre.flags(placeIn))
                        && MlgHelper.canUseOnLanding(context.bestMlgStrategy, ontoBlock, unprotectedFallHeight, context.maxFallHeightBucket, context.maxFallHeightHayBale)) {
                    double bucketCost = tentativeCost + context.placeBucketCost()
                            + context.additionalWalkOnCost(destX, newY, destZ, ontoBlock);
                    if (bucketCost < COST_INF) {
                        consumer.accept(destX, newY + 1, destZ, bucketCost, moveOrd, outDir);
                    }
                    return;
                }
            }
            return;
        }
    }

    private static void evalDiagonal(
            CalculationContext context,
            BlockStateInterface bsi,
            PrecomputedData pre,
            long[] bsiKeys,
            BlockState[] bsiVals,
            int x, int y, int z, int destX, int destZ,
            BlockState srcFeet, int fSrcFeet,
            BlockState srcUp2, int fSrcUp2,
            boolean srcStandingOnBlock, boolean srcOnSoulSand, boolean srcOnMagma,
            BlockState cuttingOver1, int fCuttingOver1,
            BlockState pb0, int fPb0,
            BlockState pb1, int fPb1,
            BlockState cuttingOver2, int fCuttingOver2,
            BlockState pb2, int fPb2,
            BlockState pb3, int fPb3,
            byte moveOrd, byte outDir,
            EdgeConsumer consumer
    ) {
        final boolean assumeWater = context.assumeWalkOnWater;
        BlockState destIntoUpper = bsi.getFast(destX, y + 1, destZ, bsiKeys, bsiVals);
        int fDestIntoUpper = pre.flags(destIntoUpper);
        if (!pre.canWalkThrough(bsi, destX, y + 1, destZ, destIntoUpper, fDestIntoUpper, assumeWater)) {
            return;
        }
        BlockState destInto = bsi.getFast(destX, y, destZ, bsiKeys, bsiVals);
        int fDestInto = pre.flags(destInto);
        boolean ascend = false;
        BlockState destWalkOn;
        int fDestWalkOn;
        boolean descend = false;
        boolean frostWalker = false;
        boolean sneaking = false;

        if (!pre.canWalkThrough(bsi, destX, y, destZ, destInto, fDestInto, assumeWater)) {
            ascend = true;
            if (!context.allowDiagonalAscend
                    || !pre.canWalkThrough(bsi, x, y + 2, z, srcUp2, fSrcUp2, assumeWater)
                    || !pre.canWalkOn(bsi, destX, y, destZ, destInto, fDestInto, assumeWater)) {
                return;
            }
            BlockState destUp2 = bsi.getFast(destX, y + 2, destZ, bsiKeys, bsiVals);
            if (!pre.canWalkThrough(bsi, destX, y + 2, destZ, destUp2, pre.flags(destUp2), assumeWater)) {
                return;
            }
            destWalkOn = destInto;
            fDestWalkOn = fDestInto;
        } else {
            destWalkOn = bsi.getFast(destX, y - 1, destZ, bsiKeys, bsiVals);
            fDestWalkOn = pre.flags(destWalkOn);
            frostWalker = srcStandingOnBlock && context.frostWalker != 0 && (fDestWalkOn & IS_FROST_WALKER_TARGET_MASK) != 0;
            if (!frostWalker && !pre.canWalkOn(bsi, destX, y - 1, destZ, destWalkOn, fDestWalkOn, assumeWater)) {
                descend = true;
                if (!context.allowDiagonalDescend) {
                    return;
                }
                BlockState destDown2 = bsi.getFast(destX, y - 2, destZ, bsiKeys, bsiVals);
                if (!pre.canWalkOn(bsi, destX, y - 2, destZ, destDown2, pre.flags(destDown2), assumeWater)
                        || !pre.canWalkThrough(bsi, destX, y - 1, destZ, destWalkOn, fDestWalkOn, assumeWater)) {
                    return;
                }
            }
            frostWalker &= !assumeWater;
        }

        if (((fSrcFeet & IS_DOOR_MASK) != 0 && isBlockingDoor(srcFeet, x, z, destX, destZ))
                || (ascend
                ? ((fDestIntoUpper & IS_DOOR_MASK) != 0 && isBlockingDoor(destIntoUpper, destX, destZ, x, z))
                : ((fDestInto & IS_DOOR_MASK) != 0 && isBlockingDoor(destInto, destX, destZ, x, z)))) {
            return;
        }

        double multiplier = context.walkOneBlockCost;
        Block destWalkOnBlock = destWalkOn.getBlock();
        if (destWalkOnBlock == Blocks.SOUL_SAND) {
            multiplier += (context.soulSandWalkCost - context.walkOneBlockCost) / 2;
        } else if (context.allowWalkOnMagmaBlocks && destWalkOnBlock == Blocks.MAGMA_BLOCK) {
            if (context.frostWalker == 0) {
                sneaking = true;
            }
            multiplier += sneaking ? (context.sneakOneBlockCost - context.walkOneBlockCost) / 2 : 0;
        } else if (frostWalker) {
            // no penalty
        } else if (destWalkOnBlock == Blocks.WATER) {
            multiplier += context.walkOnWaterOnePenalty * SQRT_2;
        }

        if (srcOnSoulSand) {
            multiplier += (context.soulSandWalkCost - context.walkOneBlockCost) / 2;
        } else if (context.allowWalkOnMagmaBlocks && srcOnMagma) {
            if (context.frostWalker == 0) {
                sneaking = true;
            }
            multiplier += sneaking ? (context.sneakOneBlockCost - context.walkOneBlockCost) / 2 : 0;
        }

        boolean corner1Walkable = pre.canWalkOn(bsi, x, y - 1, destZ, cuttingOver1, fCuttingOver1, assumeWater);
        if ((!context.allowWalkOnMagmaBlocks && cuttingOver1.is(Blocks.MAGMA_BLOCK))
                || (fCuttingOver1 & IS_LAVA_MASK) != 0) {
            return;
        }
        if (!corner1Walkable) {
            BlockState c1d2 = bsi.getFast(x, y - 2, destZ, bsiKeys, bsiVals);
            if ((pre.flags(c1d2) & IS_LAVA_MASK) != 0) {
                return;
            }
            BlockState c1d3 = bsi.getFast(x, y - 3, destZ, bsiKeys, bsiVals);
            if ((pre.flags(c1d3) & IS_LAVA_MASK) != 0) {
                return;
            }
        }
        boolean corner2Walkable = pre.canWalkOn(bsi, destX, y - 1, z, cuttingOver2, fCuttingOver2, assumeWater);
        if ((!context.allowWalkOnMagmaBlocks && cuttingOver2.is(Blocks.MAGMA_BLOCK))
                || (fCuttingOver2 & IS_LAVA_MASK) != 0) {
            return;
        }
        if (!corner2Walkable) {
            BlockState c2d2 = bsi.getFast(destX, y - 2, z, bsiKeys, bsiVals);
            if ((pre.flags(c2d2) & IS_LAVA_MASK) != 0) {
                return;
            }
            BlockState c2d3 = bsi.getFast(destX, y - 3, z, bsiKeys, bsiVals);
            if ((pre.flags(c2d3) & IS_LAVA_MASK) != 0) {
                return;
            }
        }

        boolean water = false;
        if (((fSrcFeet | fDestInto) & IS_WATER_MASK) != 0) {
            if (ascend) {
                return;
            }
            multiplier = context.waterWalkSpeed;
            water = true;
        }

        if (ascend) {
            BlockState aTopState = bsi.getFast(x, y + 2, destZ, bsiKeys, bsiVals);
            boolean aTop = pre.canWalkThrough(bsi, x, y + 2, destZ, aTopState, pre.flags(aTopState), assumeWater);
            boolean aMid = pre.canWalkThrough(bsi, x, y + 1, destZ, pb1, fPb1, assumeWater);
            boolean aLow = pre.canWalkThrough(bsi, x, y, destZ, pb0, fPb0, assumeWater);
            BlockState bTopState = bsi.getFast(destX, y + 2, z, bsiKeys, bsiVals);
            boolean bTop = pre.canWalkThrough(bsi, destX, y + 2, z, bTopState, pre.flags(bTopState), assumeWater);
            boolean bMid = pre.canWalkThrough(bsi, destX, y + 1, z, pb3, fPb3, assumeWater);
            boolean bLow = pre.canWalkThrough(bsi, destX, y, z, pb2, fPb2, assumeWater);
            if ((fPb0 & IS_DOOR_MASK) != 0 && isBlockingDoor(pb0, x, destZ, destX, z)) {
                aLow = false;
            }
            if ((fPb2 & IS_DOOR_MASK) != 0 && isBlockingDoor(pb2, destX, z, x, destZ)) {
                bLow = false;
            }
            if ((!(aTop && aMid && aLow) && !(bTop && bMid && bLow))
                    || (fPb0 & AVOID_WALKING_INTO_MASK) != 0
                    || (fPb2 & AVOID_WALKING_INTO_MASK) != 0
                    || (aTop && aMid && pre.canWalkOn(bsi, x, y, destZ, pb0, fPb0, assumeWater))
                    || (bTop && bMid && pre.canWalkOn(bsi, destX, y, z, pb2, fPb2, assumeWater))
                    || (!aTop && aMid && aLow)
                    || (!bTop && bMid && bLow)) {
                return;
            }
            double cost = multiplier * SQRT_2
                    + (context.canStepFullBlock ? 0.0 : JUMP_ONE_BLOCK_COST + context.jumpPenalty)
                    + context.additionalWalkOnCost(destX, y, destZ, destWalkOn);
            if (cost < COST_INF) {
                consumer.accept(destX, y + 1, destZ, cost, moveOrd, outDir);
            }
            return;
        }

        boolean blockedA = !pre.canWalkThrough(bsi, x, y, destZ, pb0, fPb0, assumeWater)
                || ((fPb0 & IS_DOOR_MASK) != 0 && isBlockingDoor(pb0, x, destZ, destX, z));
        boolean blockedB = !pre.canWalkThrough(bsi, destX, y, z, pb2, fPb2, assumeWater)
                || ((fPb2 & IS_DOOR_MASK) != 0 && isBlockingDoor(pb2, destX, z, x, destZ));
        if (blockedA && blockedB) {
            return;
        }
        if (!blockedA && !pre.canWalkThrough(bsi, x, y + 1, destZ, pb1, fPb1, assumeWater)) {
            blockedA = true;
            if (blockedB) {
                return;
            }
        }
        if (!blockedA && (((fPb2 & AVOID_WALKING_INTO_MASK) != 0 && pb2.getBlock() != Blocks.WATER)
                || (fPb3 & AVOID_WALKING_INTO_MASK) != 0)) {
            return;
        }
        if (!blockedB && !pre.canWalkThrough(bsi, destX, y + 1, z, pb3, fPb3, assumeWater)) {
            blockedB = true;
            if (blockedA) {
                return;
            }
        }
        if (!blockedB && (((fPb0 & AVOID_WALKING_INTO_MASK) != 0 && pb0.getBlock() != Blocks.WATER)
                || (fPb1 & AVOID_WALKING_INTO_MASK) != 0)) {
            return;
        }

        if (blockedA || blockedB) {
            if (blockedB && !corner1Walkable) {
                if (!descend) {
                    return;
                }
                BlockState c1d2 = bsi.getFast(x, y - 2, destZ, bsiKeys, bsiVals);
                if (!pre.canWalkOn(bsi, x, y - 2, destZ, c1d2, pre.flags(c1d2), assumeWater)) {
                    return;
                }
            }
            if (blockedA && !corner2Walkable) {
                if (!descend) {
                    return;
                }
                BlockState c2d2 = bsi.getFast(destX, y - 2, z, bsiKeys, bsiVals);
                if (!pre.canWalkOn(bsi, destX, y - 2, z, c2d2, pre.flags(c2d2), assumeWater)) {
                    return;
                }
            }
            multiplier *= SQRT_2 - 0.001;
            if ((fSrcFeet & IS_CLIMBABLE_MASK) != 0) {
                return;
            }
        } else if (context.canSprint && !water && !sneaking) {
            multiplier *= context.sprintMultiplier;
        }

        double cost = multiplier * SQRT_2;
        int destY;
        if (descend) {
            cost += Math.max(context.fallCost(1), context.centerAfterFallCost)
                    + context.additionalWalkOnCost(destX, y - 2, destZ, bsi.getFast(destX, y - 2, destZ, bsiKeys, bsiVals));
            destY = y - 1;
        } else {
            cost += context.additionalWalkOnCost(destX, y - 1, destZ, destWalkOn);
            destY = y;
        }
        if (cost < COST_INF) {
            consumer.accept(destX, destY, destZ, cost, moveOrd, outDir);
        }
    }

    private static void evalParkourDirection(
            CalculationContext context,
            BlockStateInterface bsi,
            PrecomputedData pre,
            BetterWorldBorder worldBorder,
            long[] bsiKeys,
            BlockState[] bsiVals,
            int x, int y, int z,
            int xDiff, int zDiff, int maxJump,
            byte moveOrd, byte outDir,
            EdgeConsumer consumer
    ) {
        int verifiedMaxJump = 1;
        for (int i = 2; i <= maxJump; i++) {
            int destX = x + xDiff * i;
            int destZ = z + zDiff * i;

            BlockState head = bsi.getFast(destX, y + 1, destZ, bsiKeys, bsiVals);
            if (!pre.fullyPassable(bsi, destX, y + 1, destZ, head, pre.flags(head))) {
                break;
            }
            BlockState up2 = bsi.getFast(destX, y + 2, destZ, bsiKeys, bsiVals);
            if (!pre.fullyPassable(bsi, destX, y + 2, destZ, up2, pre.flags(up2))) {
                break;
            }

            BlockState destInto = bsi.getFast(destX, y, destZ, bsiKeys, bsiVals);
            int fDestInto = pre.flags(destInto);
            if (!pre.fullyPassable(bsi, destX, y, destZ, destInto, fDestInto)) {
                if (i <= 3 && context.allowParkourAscend && context.canSprint
                        && pre.canWalkOn(bsi, destX, y, destZ, destInto, fDestInto, context.assumeWalkOnWater)
                        && checkOvershootSafetyFast(bsi, pre, bsiKeys, bsiVals, destX + xDiff, y + 1, destZ + zDiff)) {
                    double cost = i * context.sprintOneBlockCost + context.jumpPenalty;
                    if (cost < COST_INF && worldBorder.entirelyContains(destX, destZ)) {
                        consumer.accept(destX, y + 1, destZ, cost, moveOrd, outDir);
                    }
                    return;
                }
                break;
            }

            BlockState landingOn = bsi.getFast(destX, y - 1, destZ, bsiKeys, bsiVals);
            int fLandingOn = pre.flags(landingOn);
            if ((landingOn.getBlock() != Blocks.FARMLAND && pre.canWalkOn(bsi, destX, y - 1, destZ, landingOn, fLandingOn, context.assumeWalkOnWater))
                    || (Math.min(16, context.frostWalker + 2) >= i && context.frostWalker != 0 && (fLandingOn & IS_FROST_WALKER_TARGET_MASK) != 0)) {
                if (checkOvershootSafetyFast(bsi, pre, bsiKeys, bsiVals, destX + xDiff, y, destZ + zDiff)) {
                    double cost = costFromJumpDistance(context, i) + context.jumpPenalty;
                    if (cost < COST_INF && worldBorder.entirelyContains(destX, destZ)) {
                        consumer.accept(destX, y, destZ, cost, moveOrd, outDir);
                    }
                    return;
                }
                break;
            }

            BlockState up3 = bsi.getFast(destX, y + 3, destZ, bsiKeys, bsiVals);
            if (!pre.fullyPassable(bsi, destX, y + 3, destZ, up3, pre.flags(up3))) {
                break;
            }

            verifiedMaxJump = i;
        }

        if (!context.allowParkourPlace) {
            return;
        }
        for (int i = verifiedMaxJump; i > 1; i--) {
            int destX = x + i * xDiff;
            int destZ = z + i * zDiff;
            BlockState toReplace = bsi.getFast(destX, y - 1, destZ, bsiKeys, bsiVals);
            int fToReplace = pre.flags(toReplace);
            double placeCost = context.costOfPlacingAt(destX, y - 1, destZ, toReplace);
            if (placeCost >= COST_INF) {
                continue;
            }
            if (!pre.isReplaceable(bsi, destX, y - 1, destZ, toReplace, fToReplace)) {
                continue;
            }
            if (!checkOvershootSafetyFast(bsi, pre, bsiKeys, bsiVals, destX + xDiff, y, destZ + zDiff)) {
                continue;
            }
            if (hasSideOrDownPlaceOption(bsi, pre, worldBorder, bsiKeys, bsiVals, destX, y - 1, destZ, destX - xDiff, destZ - zDiff)) {
                double cost = costFromJumpDistance(context, i) + placeCost + context.jumpPenalty;
                if (cost < COST_INF && worldBorder.entirelyContains(destX, destZ)) {
                    consumer.accept(destX, y, destZ, cost, moveOrd, outDir);
                }
                return;
            }
        }
    }

    private static boolean hasSideOrDownPlaceOption(
            BlockStateInterface bsi,
            PrecomputedData pre,
            BetterWorldBorder worldBorder,
            long[] bsiKeys,
            BlockState[] bsiVals,
            int placeX, int placeY, int placeZ,
            int excludeX, int excludeZ
    ) {
        for (int i = 0; i < 5; i++) {
            Direction dir = PLACE_DIRS[i];
            int ax = placeX + dir.getStepX();
            int ay = placeY + dir.getStepY();
            int az = placeZ + dir.getStepZ();
            if (ax == excludeX && az == excludeZ) {
                continue;
            }
            if (worldBorder.canPlaceAt(ax, az)
                    && (pre.flags(bsi.getFast(ax, ay, az, bsiKeys, bsiVals)) & CAN_PLACE_AGAINST_MASK) != 0) {
                return true;
            }
        }
        return false;
    }

    private static boolean checkOvershootSafetyFast(
            BlockStateInterface bsi,
            PrecomputedData pre,
            long[] bsiKeys,
            BlockState[] bsiVals,
            int x, int y, int z
    ) {
        return (pre.flags(bsi.getFast(x, y, z, bsiKeys, bsiVals)) & AVOID_WALKING_INTO_MASK) == 0
                && (pre.flags(bsi.getFast(x, y + 1, z, bsiKeys, bsiVals)) & AVOID_WALKING_INTO_MASK) == 0;
    }

    private static double costFromJumpDistance(CalculationContext context, int dist) {
        return switch (dist) {
            case 2 -> context.walkOneBlockCost * 2;
            case 3 -> context.walkOneBlockCost * 3;
            case 4 -> context.sprintOneBlockCost * 4;
            default -> throw new IllegalStateException("Unexpected parkour jump distance: " + dist);
        };
    }

    private static boolean mustBeSolidToWalkOnFast(CalculationContext context, BlockState state, int flags, Block blockAbove) {
        if ((flags & IS_CLIMBABLE_MASK) != 0) {
            return false;
        }
        if ((flags & IS_LIQUID_MASK) == 0) {
            return true;
        }
        Block block = state.getBlock();
        if (block instanceof SlabBlock) {
            if (state.getValue(SlabBlock.TYPE) != SlabType.BOTTOM) {
                return true;
            }
        } else if (block instanceof StairBlock) {
            if (state.getValue(StairBlock.HALF) == Half.TOP) {
                return true;
            }
            StairsShape shape = state.getValue(StairBlock.SHAPE);
            if (shape == StairsShape.INNER_LEFT || shape == StairsShape.INNER_RIGHT) {
                return true;
            }
        } else if (block instanceof TrapDoorBlock) {
            if (!state.getValue(TrapDoorBlock.OPEN) && state.getValue(TrapDoorBlock.HALF) == Half.TOP) {
                return true;
            }
        } else if (block == Blocks.SCAFFOLDING) {
            return true;
        } else if (block instanceof LeavesBlock) {
            return true;
        }
        if (context.assumeWalkOnWater) {
            return false;
        }
        return !(blockAbove instanceof LiquidBlock);
    }

    private static boolean isBlockingDoor(BlockState state, int doorX, int doorZ, int otherX, int otherZ) {
        Vec3i offset = state.getValue(HorizontalDirectionalBlock.FACING).getUnitVec3i();
        int ox = offset.getX();
        int oz = offset.getZ();

        int nbrX, nbrZ;
        if (state.getValue(DoorBlock.HINGE) == DoorHingeSide.LEFT) {
            nbrX = doorX - ox + oz;
            nbrZ = doorZ - oz - ox;
        } else {
            nbrX = doorX - ox - oz;
            nbrZ = doorZ - oz + ox;
        }

        return nbrX == otherX && nbrZ == otherZ;
    }
}
