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

package baritone.pathing.movement.movements;

import baritone.Baritone;
import baritone.api.IBaritone;
import baritone.api.pathing.movement.MovementStatus;
import baritone.api.utils.BetterBlockPos;
import baritone.api.utils.Rotation;
import baritone.api.utils.RotationUtils;
import baritone.api.utils.VecUtils;
import baritone.api.utils.input.Input;
import baritone.pathing.movement.CalculationContext;
import baritone.pathing.movement.Movement;
import baritone.pathing.movement.MovementHelper;
import baritone.pathing.movement.MovementState;
import baritone.utils.BlockStateInterface;
import baritone.utils.pathing.MutableMoveResult;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.WaterFluid;
import net.minecraft.world.phys.Vec3;

import java.util.HashSet;
import java.util.Set;

public class MovementParkour extends Movement {

    private static final BetterBlockPos[] EMPTY = new BetterBlockPos[]{};
    private static final double SQRT_2 = Math.sqrt(2.0);

    private final Direction direction; // null for diagonal parkour
    private final int dist;
    private final boolean ascend;
    private final boolean diagonal;
    private final int xStep;
    private final int zStep;
    private final double euclidDist;
    private boolean runwayBackedUp;
    private int runwayBackupTicks;
    private int groundMissTicks;

    private MovementParkour(IBaritone baritone, BetterBlockPos src, int dist, Direction dir, boolean ascend) {
        super(baritone, src, src.relative(dir, dist).above(ascend ? 1 : 0), EMPTY, src.relative(dir, dist).below(ascend ? 0 : 1));
        this.direction = dir;
        this.dist = dist;
        this.ascend = ascend;
        this.diagonal = false;
        this.xStep = dir.getStepX();
        this.zStep = dir.getStepZ();
        this.euclidDist = dist;
    }

    private MovementParkour(IBaritone baritone, BetterBlockPos src, BetterBlockPos dest) {
        super(baritone, src, dest, EMPTY, dest.below());
        int dx = dest.x - src.x;
        int dz = dest.z - src.z;
        this.xStep = Integer.signum(dx);
        this.zStep = Integer.signum(dz);
        this.diagonal = dx != 0 && dz != 0;
        this.direction = this.diagonal ? null : cardinalDirection(this.xStep, this.zStep);
        this.dist = Math.max(Math.abs(dx), Math.abs(dz));
        this.ascend = dest.y > src.y;
        this.euclidDist = Math.hypot(dx, dz);
    }

    private static Direction cardinalDirection(int xStep, int zStep) {
        if (xStep > 0 && zStep == 0) return Direction.EAST;
        if (xStep < 0 && zStep == 0) return Direction.WEST;
        if (zStep > 0 && xStep == 0) return Direction.SOUTH;
        if (zStep < 0 && xStep == 0) return Direction.NORTH;
        return null;
    }

    public static MovementParkour create(IBaritone baritone, BetterBlockPos src, int dist, Direction dir, boolean ascend) {
        return new MovementParkour(baritone, src, dist, dir, ascend);
    }

    public static MovementParkour create(IBaritone baritone, BetterBlockPos src, BetterBlockPos dest) {
        int dx = dest.x - src.x;
        int dz = dest.z - src.z;
        if ((dx == 0 || dz == 0) && dest.y >= src.y) {
            Direction dir = cardinalDirection(Integer.signum(dx), Integer.signum(dz));
            if (dir != null) {
                return new MovementParkour(baritone, src, Math.abs(dx) + Math.abs(dz), dir, dest.y > src.y);
            }
        }
        return new MovementParkour(baritone, src, dest);
    }

    public static MovementParkour cost(CalculationContext context, BetterBlockPos src, Direction direction) {
        MutableMoveResult res = new MutableMoveResult();
        cost(context, src.x, src.y, src.z, direction, res);
        if (res.cost >= COST_INF) {
            return null;
        }
        int dist = Math.abs(res.x - src.x) + Math.abs(res.z - src.z);
        return new MovementParkour(context.getBaritone(), src, dist, direction, res.y > src.y);
    }

    public static MovementParkour costDescend(CalculationContext context, BetterBlockPos src, Direction direction) {
        MutableMoveResult res = new MutableMoveResult();
        costDescend(context, src.x, src.y, src.z, direction.getStepX(), direction.getStepZ(), res);
        if (res.cost >= COST_INF) {
            return null;
        }
        return create(context.getBaritone(), src, new BetterBlockPos(res.x, res.y, res.z));
    }

    public static MovementParkour costDiagonal(CalculationContext context, BetterBlockPos src, int xDiff, int zDiff) {
        MutableMoveResult res = new MutableMoveResult();
        costDiagonal(context, src.x, src.y, src.z, xDiff, zDiff, res);
        if (res.cost >= COST_INF) {
            return null;
        }
        return create(context.getBaritone(), src, new BetterBlockPos(res.x, res.y, res.z));
    }

    public static void cost(CalculationContext context, int x, int y, int z, Direction dir, MutableMoveResult res) {
        if (!context.allowParkour) {
            return;
        }
        if (!context.allowJumpAtBuildLimit && y >= context.maxY) {
            return;
        }
        int xDiff = dir.getStepX();
        int zDiff = dir.getStepZ();
        if (!MovementHelper.fullyPassable(context, x + xDiff, y, z + zDiff)) {
            // most common case at the top -- the adjacent block isn't air
            return;
        }
        BlockState adj = context.get(x + xDiff, y - 1, z + zDiff);
        if (MovementHelper.canWalkOn(context, x + xDiff, y - 1, z + zDiff, adj)) { // don't parkour if we could just traverse (for now)
            // second most common case -- we could just traverse not parkour
            return;
        }
        if (MovementHelper.avoidWalkingInto(adj) && !(adj.getFluidState().getType() instanceof WaterFluid)) { // magma sucks
            return;
        }
        if (!MovementHelper.fullyPassable(context, x + xDiff, y + 1, z + zDiff)) {
            return;
        }
        if (!MovementHelper.fullyPassable(context, x + xDiff, y + 2, z + zDiff)) {
            return;
        }
        if (!MovementHelper.fullyPassable(context, x, y + 2, z)) {
            return;
        }
        BlockState standingOn = context.get(x, y - 1, z);
        if (MovementHelper.isClimbable(standingOn.getBlock()) || standingOn.getBlock() instanceof StairBlock || MovementHelper.isBottomSlab(standingOn)) {
            return;
        }
        // we can't jump from (frozen) water with assumeWalkOnWater because we can't be sure it will be frozen
        if (context.assumeWalkOnWater && !standingOn.getFluidState().isEmpty() && !MovementHelper.isWaterloggedSolidTop(standingOn)) {
            return;
        }
        if (!context.get(x, y, z).getFluidState().isEmpty()) {
            return; // can't jump out of water
        }
        int maxJump;
        if (context.allowWalkOnMagmaBlocks && standingOn.is(Blocks.MAGMA_BLOCK)) {
            maxJump = 2;
        } else if (standingOn.getBlock() == Blocks.SOUL_SAND) {
            maxJump = 2; // 1 block gap
        } else if (context.canSprint) {
            maxJump = 4;
        } else {
            maxJump = 3;
        }

        // check parkour jumps from smallest to largest for obstacles/walls and landing positions
        int verifiedMaxJump = 1; // i - 1 (when i = 2)
        for (int i = 2; i <= maxJump; i++) {
            int destX = x + xDiff * i;
            int destZ = z + zDiff * i;

            // check head/feet
            if (!MovementHelper.fullyPassable(context, destX, y + 1, destZ)) {
                break;
            }
            if (!MovementHelper.fullyPassable(context, destX, y + 2, destZ)) {
                break;
            }

            // check for ascend landing position
            BlockState destInto = context.bsi.get0(destX, y, destZ);
            if (!MovementHelper.fullyPassable(context, destX, y, destZ, destInto)) {
                if (i <= 3 && context.allowParkourAscend && context.canSprint && MovementHelper.canWalkOn(context, destX, y, destZ, destInto) && checkOvershootSafety(context.bsi, destX + xDiff, y + 1, destZ + zDiff)) {
                    res.x = destX;
                    res.y = y + 1;
                    res.z = destZ;
                    res.cost = i * context.sprintOneBlockCost + context.jumpPenalty;
                    return;
                }
                break;
            }

            // check for flat landing position
            BlockState landingOn = context.bsi.get0(destX, y - 1, destZ);
            // farmland needs to be canWalkOn otherwise farm can never work at all, but we want to specifically disallow ending a jump on farmland haha
            // frostwalker works here because we can't jump from possibly unfrozen water
            if ((landingOn.getBlock() != Blocks.FARMLAND && MovementHelper.canWalkOn(context, destX, y - 1, destZ, landingOn))
                    || (Math.min(16, context.frostWalker + 2) >= i && MovementHelper.canUseFrostWalker(context, landingOn))
            ) {
                if (checkOvershootSafety(context.bsi, destX + xDiff, y, destZ + zDiff)) {
                    res.x = destX;
                    res.y = y;
                    res.z = destZ;
                    res.cost = costFromJumpDistance(context, i) + context.jumpPenalty;
                    return;
                }
                break;
            }

            if (!MovementHelper.fullyPassable(context, destX, y + 3, destZ)) {
                break;
            }

            verifiedMaxJump = i;
        }

        // parkour place starts here
        if (!context.allowParkourPlace) {
            return;
        }
        // check parkour jumps from largest to smallest for positions to place blocks
        for (int i = verifiedMaxJump; i > 1; i--) {
            int destX = x + i * xDiff;
            int destZ = z + i * zDiff;
            BlockState toReplace = context.get(destX, y - 1, destZ);
            double placeCost = context.costOfPlacingAt(destX, y - 1, destZ, toReplace);
            if (placeCost >= COST_INF) {
                continue;
            }
            if (!MovementHelper.isReplaceable(destX, y - 1, destZ, toReplace, context.bsi)) {
                continue;
            }
            if (!checkOvershootSafety(context.bsi, destX + xDiff, y, destZ + zDiff)) {
                continue;
            }
            for (int j = 0; j < 5; j++) {
                int againstX = destX + HORIZONTALS_BUT_ALSO_DOWN_____SO_EVERY_DIRECTION_EXCEPT_UP[j].getStepX();
                int againstY = y - 1 + HORIZONTALS_BUT_ALSO_DOWN_____SO_EVERY_DIRECTION_EXCEPT_UP[j].getStepY();
                int againstZ = destZ + HORIZONTALS_BUT_ALSO_DOWN_____SO_EVERY_DIRECTION_EXCEPT_UP[j].getStepZ();
                if (againstX == destX - xDiff && againstZ == destZ - zDiff) { // we can't turn around that fast
                    continue;
                }
                if (MovementHelper.canPlaceAgainst(context, againstX, againstY, againstZ)) {
                    res.x = destX;
                    res.y = y;
                    res.z = destZ;
                    res.cost = costFromJumpDistance(context, i) + placeCost + context.jumpPenalty;
                    return;
                }
            }
        }
    }

    private static boolean checkOvershootSafety(BlockStateInterface bsi, int x, int y, int z) {
        // we're going to walk into these two blocks after the landing of the parkour anyway, so make sure they aren't avoidWalkingInto
        return !MovementHelper.avoidWalkingInto(bsi.get0(x, y, z)) && !MovementHelper.avoidWalkingInto(bsi.get0(x, y + 1, z));
    }

    private static double costFromJumpDistance(CalculationContext context, int dist) {
        switch (dist) {
            case 2:
                return context.walkOneBlockCost * 2;
            case 3:
                return context.walkOneBlockCost * 3;
            case 4:
                return context.sprintOneBlockCost * 4;
            case 5:
                return context.sprintOneBlockCost * 5;
            default:
                throw new IllegalStateException("LOL " + dist);
        }
    }

    /**
     * Cardinal descending parkour: jumps across 2..5 block gaps landing 1..3 blocks lower without fall damage.
     */
    public static void costDescend(CalculationContext context, int x, int y, int z, int xDiff, int zDiff, MutableMoveResult res) {
        if (!context.allowParkour || !context.allowDescendingParkour) {
            return;
        }
        if (!context.allowJumpAtBuildLimit && y >= context.maxY) {
            return;
        }
        int maxDrop = Math.min(3, context.maxFallHeightNoWater);
        if (maxDrop < 1) {
            return;
        }
        if (!MovementHelper.fullyPassable(context, x + xDiff, y, z + zDiff)) {
            return;
        }
        BlockState adj = context.get(x + xDiff, y - 1, z + zDiff);
        if (MovementHelper.canWalkOn(context, x + xDiff, y - 1, z + zDiff, adj)) {
            return;
        }
        if (MovementHelper.avoidWalkingInto(adj) && !(adj.getFluidState().getType() instanceof WaterFluid)) {
            return;
        }
        if (!MovementHelper.fullyPassable(context, x + xDiff, y + 1, z + zDiff)
                || !MovementHelper.fullyPassable(context, x + xDiff, y + 2, z + zDiff)
                || !MovementHelper.fullyPassable(context, x, y + 2, z)) {
            return;
        }
        BlockState standingOn = context.get(x, y - 1, z);
        if (MovementHelper.isClimbable(standingOn.getBlock())
                || standingOn.getBlock() instanceof StairBlock
                || MovementHelper.isBottomSlab(standingOn)) {
            return;
        }
        if (context.assumeWalkOnWater && !standingOn.getFluidState().isEmpty() && !MovementHelper.isWaterloggedSolidTop(standingOn)) {
            return;
        }
        if (!context.get(x, y, z).getFluidState().isEmpty()) {
            return;
        }

        int maxDist;
        if ((context.allowWalkOnMagmaBlocks && standingOn.is(Blocks.MAGMA_BLOCK)) || standingOn.getBlock() == Blocks.SOUL_SAND) {
            maxDist = 2;
        } else if (context.canSprint) {
            maxDist = 5;
        } else {
            maxDist = 4;
        }

        for (int i = 2; i <= maxDist; i++) {
            int destX = x + xDiff * i;
            int destZ = z + zDiff * i;
            if (!MovementHelper.fullyPassable(context, destX, y, destZ)
                    || !MovementHelper.fullyPassable(context, destX, y + 1, destZ)
                    || !MovementHelper.fullyPassable(context, destX, y + 2, destZ)) {
                break;
            }
            // Scan downward in this column for a descending landing (drop = 1..maxDrop)
            boolean columnClear = true;
            for (int drop = 1; drop <= maxDrop; drop++) {
                int landingY = y - drop;
                if (landingY - 1 < context.minY) {
                    columnClear = false;
                    break;
                }
                // Cell at landingY must be passable to drop through
                BlockState atLanding = context.get(destX, landingY, destZ);
                if (!MovementHelper.fullyPassable(context, destX, landingY, destZ, atLanding)) {
                    columnClear = false;
                    break;
                }
                BlockState belowLanding = context.get(destX, landingY - 1, destZ);
                if (belowLanding.getBlock() != Blocks.FARMLAND
                        && !MovementHelper.isBottomSlab(belowLanding)
                        && MovementHelper.canWalkOn(context, destX, landingY - 1, destZ, belowLanding)) {
                    if (i < 5 || (drop >= 2 && context.canSprint)) {
                        if (checkOvershootSafety(context.bsi, destX + xDiff, landingY, destZ + zDiff)) {
                            res.x = destX;
                            res.y = landingY;
                            res.z = destZ;
                            res.cost = costFromJumpDistance(context, i) + context.fallCost(drop) + context.jumpPenalty;
                            return;
                        }
                    }
                    columnClear = false;
                    break;
                }
            }
            if (!columnClear) {
                // Still allow continuing horizontally if the flat y-1 cell isn't walkable (we checked y..y+2 passable above)
            }
            if (!MovementHelper.fullyPassable(context, destX, y + 3, destZ)) {
                break;
            }
        }
    }

    /**
     * Diagonal parkour: jumps across (2*dx, dy, 2*dz) for dy in {+1, 0, -1, -2}, or (3*dx, -2, 3*dz) when sprinting
     * and descending parkour is enabled, verifying both launch and landing corner shoulders are fully clear.
     */
    public static void costDiagonal(CalculationContext context, int x, int y, int z, int xDiff, int zDiff, MutableMoveResult res) {
        if (!context.allowParkour || !context.allowDiagonalParkour) {
            return;
        }
        if (!context.allowJumpAtBuildLimit && y >= context.maxY) {
            return;
        }
        BlockState standingOn = context.get(x, y - 1, z);
        if (MovementHelper.isClimbable(standingOn.getBlock())
                || standingOn.getBlock() instanceof StairBlock
                || MovementHelper.isBottomSlab(standingOn)) {
            return;
        }
        if (context.assumeWalkOnWater && !standingOn.getFluidState().isEmpty() && !MovementHelper.isWaterloggedSolidTop(standingOn)) {
            return;
        }
        if (!context.get(x, y, z).getFluidState().isEmpty()) {
            return;
        }
        if ((context.allowWalkOnMagmaBlocks && standingOn.is(Blocks.MAGMA_BLOCK)) || standingOn.getBlock() == Blocks.SOUL_SAND) {
            return; // 2.83 diagonal blocks exceeds slow-block jump envelope
        }
        if (!MovementHelper.fullyPassable(context, x, y + 2, z)) {
            return;
        }

        // Launch midpoint (i=1) and both launch shoulders must be clear
        int midX = x + xDiff;
        int midZ = z + zDiff;
        if (!MovementHelper.fullyPassable(context, midX, y, midZ)
                || !MovementHelper.fullyPassable(context, midX, y + 1, midZ)
                || !MovementHelper.fullyPassable(context, midX, y + 2, midZ)) {
            return;
        }
        BlockState midDown = context.get(midX, y - 1, midZ);
        if (MovementHelper.canWalkOn(context, midX, y - 1, midZ, midDown)) {
            return; // could just walk diagonally
        }
        if (MovementHelper.avoidWalkingInto(midDown) && !(midDown.getFluidState().getType() instanceof WaterFluid)) {
            return;
        }
        if (!columnClear(context, x + xDiff, y, z) || !columnClear(context, x, y, z + zDiff)) {
            return;
        }

        // Distance i = 2: (x + 2*xDiff, dy, z + 2*zDiff), horizontal distance 2*sqrt(2) = 2.828 blocks
        int d2X = x + xDiff * 2;
        int d2Z = z + zDiff * 2;
        if (!columnClear(context, x + xDiff * 2, y, z + zDiff) || !columnClear(context, x + xDiff, y, z + zDiff * 2)) {
            return;
        }
        if (!MovementHelper.fullyPassable(context, d2X, y + 1, d2Z)
                || !MovementHelper.fullyPassable(context, d2X, y + 2, d2Z)) {
            return;
        }

        BlockState d2Feet = context.get(d2X, y, d2Z);
        if (!MovementHelper.fullyPassable(context, d2X, y, d2Z, d2Feet)) {
            // Diagonal parkour ascend (dy = +1)
            if (context.allowParkourAscend && context.canSprint
                    && y + 1 <= context.maxY
                    && MovementHelper.canWalkOn(context, d2X, y, d2Z, d2Feet)
                    && MovementHelper.fullyPassable(context, d2X, y + 3, d2Z)
                    && checkOvershootSafety(context.bsi, d2X + xDiff, y + 1, d2Z + zDiff)) {
                res.x = d2X;
                res.y = y + 1;
                res.z = d2Z;
                res.cost = 2.0 * SQRT_2 * context.sprintOneBlockCost + JUMP_ONE_BLOCK_COST + context.jumpPenalty;
            }
            return;
        }

        // Diagonal flat landing (dy = 0): 2.83-block jump requires sprinting for reliable clearance
        BlockState d2Down = context.get(d2X, y - 1, d2Z);
        if (context.canSprint
                && d2Down.getBlock() != Blocks.FARMLAND
                && MovementHelper.canWalkOn(context, d2X, y - 1, d2Z, d2Down)
                && checkOvershootSafety(context.bsi, d2X + xDiff, y, d2Z + zDiff)) {
            res.x = d2X;
            res.y = y;
            res.z = d2Z;
            res.cost = 2.0 * SQRT_2 * context.sprintOneBlockCost + context.jumpPenalty;
            return;
        }

        // Diagonal descending landing at i = 2 (dy in {-1, -2})
        int maxDrop = Math.min(2, context.maxFallHeightNoWater);
        if (context.allowDescendingParkour && maxDrop >= 1) {
            for (int drop = 1; drop <= maxDrop; drop++) {
                int landingY = y - drop;
                if (landingY - 1 < context.minY) {
                    break;
                }
                if (!MovementHelper.fullyPassable(context, d2X, landingY, d2Z)) {
                    break;
                }
                BlockState below = context.get(d2X, landingY - 1, d2Z);
                if (below.getBlock() != Blocks.FARMLAND
                        && !MovementHelper.isBottomSlab(below)
                        && MovementHelper.canWalkOn(context, d2X, landingY - 1, d2Z, below)) {
                    if (checkOvershootSafety(context.bsi, d2X + xDiff, landingY, d2Z + zDiff)) {
                        res.x = d2X;
                        res.y = landingY;
                        res.z = d2Z;
                        res.cost = 2.0 * SQRT_2 * (context.canSprint ? context.sprintOneBlockCost : context.walkOneBlockCost)
                                + context.fallCost(drop) + context.jumpPenalty;
                        return;
                    }
                    break;
                }
            }
        }

        // Distance i = 3 descending (dy = -2, requires sprint & descending parkour, 4.24 blocks horizontal)
        if (!context.allowDescendingParkour || !context.canSprint || maxDrop < 2) {
            return;
        }
        if (!MovementHelper.fullyPassable(context, d2X, y + 3, d2Z)) {
            return;
        }
        int d3X = x + xDiff * 3;
        int d3Z = z + zDiff * 3;
        if (!columnClear(context, x + xDiff * 3, y, z + zDiff * 2)
                || !columnClear(context, x + xDiff * 2, y, z + zDiff * 3)) {
            return;
        }
        int landingY = y - 2;
        if (landingY - 1 < context.minY) {
            return;
        }
        if (!MovementHelper.fullyPassable(context, d3X, y + 2, d3Z)
                || !MovementHelper.fullyPassable(context, d3X, y + 1, d3Z)
                || !MovementHelper.fullyPassable(context, d3X, y, d3Z)
                || !MovementHelper.fullyPassable(context, d3X, y - 1, d3Z)
                || !MovementHelper.fullyPassable(context, d3X, landingY, d3Z)) {
            return;
        }
        BlockState d3Below = context.get(d3X, landingY - 1, d3Z);
        if (d3Below.getBlock() != Blocks.FARMLAND
                && !MovementHelper.isBottomSlab(d3Below)
                && MovementHelper.canWalkOn(context, d3X, landingY - 1, d3Z, d3Below)
                && checkOvershootSafety(context.bsi, d3X + xDiff, landingY, d3Z + zDiff)) {
            res.x = d3X;
            res.y = landingY;
            res.z = d3Z;
            res.cost = 3.0 * SQRT_2 * context.sprintOneBlockCost + context.fallCost(2) + context.jumpPenalty;
        }
    }

    private static boolean columnClear(CalculationContext context, int x, int y, int z) {
        return MovementHelper.fullyPassable(context, x, y, z)
                && MovementHelper.fullyPassable(context, x, y + 1, z)
                && MovementHelper.fullyPassable(context, x, y + 2, z);
    }

    @Override
    public double calculateCost(CalculationContext context) {
        MutableMoveResult res = new MutableMoveResult();
        if (diagonal) {
            costDiagonal(context, src.x, src.y, src.z, xStep, zStep, res);
        } else if (dest.y < src.y) {
            costDescend(context, src.x, src.y, src.z, xStep, zStep, res);
        } else {
            cost(context, src.x, src.y, src.z, direction, res);
        }
        if (res.x != dest.x || res.y != dest.y || res.z != dest.z) {
            return COST_INF;
        }
        return res.cost;
    }

    @Override
    protected Set<BetterBlockPos> calculateValidPositions() {
        Set<BetterBlockPos> set = new HashSet<>();
        int minY = Math.min(src.y, dest.y);
        int maxY = Math.max(src.y, dest.y) + 2;
        for (int i = 0; i <= dist; i++) {
            int px = src.x + xStep * i;
            int pz = src.z + zStep * i;
            for (int y = minY; y <= maxY; y++) {
                set.add(new BetterBlockPos(px, y, pz));
                if (diagonal && i < dist) {
                    set.add(new BetterBlockPos(px + xStep, y, pz));
                    set.add(new BetterBlockPos(px, y, pz + zStep));
                }
            }
        }
        return set;
    }

    @Override
    public boolean safeToCancel(MovementState state) {
        // once this movement is instantiated, the state is default to PREPPING
        // but once it's ticked for the first time it changes to RUNNING
        // since we don't really know anything about momentum, it suffices to say Parkour can only be canceled on the 0th tick
        return state.getStatus() != MovementStatus.RUNNING;
    }

    @Override
    public void reset() {
        super.reset();
        runwayBackedUp = false;
        runwayBackupTicks = 0;
        groundMissTicks = 0;
    }

    @Override
    public MovementState updateState(MovementState state) {
        super.updateState(state);
        if (state.getStatus() != MovementStatus.RUNNING) {
            return state;
        }
        BetterBlockPos feet = ctx.playerFeet();
        int floorY = Math.min(src.y, dest.y);
        if (feet.y < floorY) {
            // we have fallen below target floor
            logDebug("sorry");
            return state.setStatus(MovementStatus.UNREACHABLE);
        }
        if (!diagonal && !MovementHelper.openDoors(ctx, state, src, src.relative(direction))) {
            return state;
        }
        boolean pastDestWalkable = !diagonal
                && MovementHelper.canWalkOn(ctx, dest.relative(direction).below())
                && MovementHelper.canWalkThrough(ctx, dest.relative(direction));
        boolean sprintingMove = euclidDist >= 2.8 || ascend || dest.y < src.y;
        if (sprintingMove) {
            state.setInput(Input.SPRINT, true);
        }
        if (ctx.world().getBlockState(feet.below()).is(Blocks.MAGMA_BLOCK) && !MovementHelper.hasFrostWalker(ctx)) {
            state.setInput(Input.SNEAK, true);
        }

        // Check landing (including clean 1-block overshoot past dest on cardinal flat/descend jumps)
        if (feet.equals(dest)) {
            Block d = BlockStateInterface.getBlock(ctx, dest);
            if (d == Blocks.VINE || d == Blocks.LADDER) {
                return state.setStatus(MovementStatus.SUCCESS);
            }
            if (ctx.player().position().y - feet.getY() < 0.094) { // lilypads
                return state.setStatus(MovementStatus.SUCCESS);
            }
        } else if (!diagonal && ctx.player().onGround()
                && feet.equals(dest.relative(direction))
                && MovementHelper.canWalkOn(ctx, feet.below())) {
            return state.setStatus(MovementStatus.SUCCESS);
        }

        // Fail fast if we fell onto ground below src.y without reaching dest (e.g. missed descending parkour)
        if (dest.y < src.y && ctx.player().onGround() && feet.y < src.y && !feet.equals(dest)) {
            if (++groundMissTicks >= 4) {
                return state.setStatus(MovementStatus.UNREACHABLE);
            }
        } else {
            groundMissTicks = 0;
        }

        double dirNorm = Math.hypot(xStep, zStep);
        double ux = xStep / dirNorm;
        double uz = zStep / dirNorm;
        double relX = ctx.player().position().x - (src.x + 0.5);
        double relZ = ctx.player().position().z - (src.z + 0.5);
        double forwardProj = relX * ux + relZ * uz;
        double vx = ctx.player().getDeltaMovement().x;
        double vz = ctx.player().getDeltaMovement().z;
        double forwardSpeed = vx * ux + vz * uz;

        // Under slewRateAiming, align yaw toward dest before launching off src so we never leap sideways off the pad
        if (Baritone.settings().slewRateAiming.value && feet.equals(src) && ctx.player().onGround()) {
            Rotation aimToDest = RotationUtils.calcRotationFromVec3d(
                    ctx.playerHead(), VecUtils.getBlockPosCenter(dest), ctx.playerRotations());
            double yawErr = Math.abs(Rotation.yawDistanceFromOffset(ctx.playerRotations().getYaw(), aimToDest.getYaw()));
            if (yawErr > 22.0) {
                state.setTarget(new MovementState.MovementTarget(aimToDest.withPitch(ctx.playerRotations().getPitch()), false));
                state.setInput(Input.MOVE_FORWARD, false);
                state.setInput(Input.SPRINT, false);
                // Prevent sliding off a narrow corner pad while smoothly rotating 90 degrees
                if (forwardProj > 0.25 || forwardSpeed > 0.08) {
                    state.setInput(Input.SNEAK, true);
                }
                return state;
            }
        }

        // Safe runway momentum check: if starting a long/diagonal jump from standstill near front edge of src,
        // back up briefly once while strictly checking that we do not back off a cliff behind src.
        if (!runwayBackedUp && feet.equals(src) && ctx.player().onGround() && (euclidDist >= 2.8 || ascend)) {
            BetterBlockPos behindPos = new BetterBlockPos(src.x - xStep, src.y, src.z - zStep);
            boolean behindWalkable = MovementHelper.canWalkOn(ctx, behindPos.below())
                    && MovementHelper.fullyPassable(ctx, behindPos)
                    && MovementHelper.fullyPassable(ctx, behindPos.above());
            double targetBackProj = behindWalkable ? -0.35 : -0.22;
            if (forwardSpeed < 0.14 && forwardProj > targetBackProj && runwayBackupTicks < 8) {
                runwayBackupTicks++;
                MovementHelper.moveTowards(ctx, state, dest);
                state.setInput(Input.MOVE_FORWARD, false);
                state.setInput(Input.MOVE_BACK, true);
                state.setInput(Input.SPRINT, false);
                if (!behindWalkable) {
                    state.setInput(Input.SNEAK, true);
                }
                return state;
            }
            if (forwardProj <= targetBackProj || runwayBackupTicks >= 8 || forwardSpeed >= 0.14) {
                runwayBackedUp = true;
            }
        }

        // Airborne 1x1 pillar landing control: when jumping onto an isolated block (!pastDestWalkable),
        // NEVER whip the camera 180 degrees backward on slight overshoot — keep facing along the jump
        // direction and air-brake cleanly so we land centered on dest instead of flying off its back edge!
        if (!ctx.player().onGround() && !pastDestWalkable && forwardProj > 0.5) {
            // Keep camera looking smoothly forward toward dest (or along jump direction once over dest)
            double aimAhead = Math.max(euclidDist, forwardProj + 2.0);
            Vec3 forwardPoint = new Vec3(src.x + 0.5 + ux * aimAhead, dest.y + 0.5, src.z + 0.5 + uz * aimAhead);
            Rotation forwardRot = RotationUtils.calcRotationFromVec3d(ctx.playerHead(), forwardPoint, ctx.playerRotations());
            state.setTarget(new MovementState.MovementTarget(forwardRot.withPitch(ctx.playerRotations().getPitch()), false));

            double vy = ctx.player().getDeltaMovement().y;
            double heightAbove = Math.max(0.0, ctx.player().position().y - dest.y);
            double airTicks = Math.max(1.0, (vy + Math.sqrt(Math.max(0.0, vy * vy + 0.16 * heightAbove))) / 0.08);
            // Predict natural coast distance under 0.91 air drag with zero thrust: v * (1 - 0.91^t) / 0.09
            double coastFactor = (1.0 - Math.pow(0.91, Math.min(airTicks, 14.0))) / 0.09;
            double predictedCoastProj = forwardProj + forwardSpeed * coastFactor;

            if (forwardProj >= euclidDist - 0.15 || predictedCoastProj > euclidDist + 0.20) {
                // Will overshoot the 1x1 pillar -> cut thrust & air-brake cleanly without flipping camera!
                state.setInput(Input.SPRINT, false);
                state.setInput(Input.MOVE_FORWARD, false);
                if (forwardProj >= euclidDist - 0.05 || predictedCoastProj > euclidDist + 0.35) {
                    state.setInput(Input.MOVE_BACK, true);
                }
                if (feet.equals(dest) && heightAbove < 0.45) {
                    state.setInput(Input.SNEAK, true);
                }
                return state;
            }
            if (predictedCoastProj > euclidDist - 0.05) {
                // Already have enough momentum to land squarely on dest -> coast cleanly
                state.setInput(Input.SPRINT, false);
                state.setInput(Input.MOVE_FORWARD, false);
                return state;
            }
            // Still need forward thrust to reach dest -> steer smoothly toward dest
            state.setInput(Input.MOVE_FORWARD, true);
            return state;
        }

        MovementHelper.moveTowards(ctx, state, dest);
        // Predictive edge-launch physics: player AABB stays grounded on src until forwardProj ~= 0.80
        // (0.5 block half + 0.3 player half-width; ~0.68 on diagonals). Never allow a high-speed tick
        // to step cleanly past 0.80 into mid-air without pressing JUMP on the last grounded tick!
        boolean isSprintingNow = ctx.player().isSprinting() || sprintingMove;
        double expectedStep = Math.max(forwardSpeed, isSprintingNow ? 0.28 : 0.21);
        double predictedNextProj = forwardProj + expectedStep;
        double cliffLimit = diagonal ? 0.68 : 0.76;

        if (feet.equals(src) && ctx.player().onGround()) {
            // Short 1-block flat gaps launch cleanly right from src; 2-block flat gaps onto a 1x1 pillar
            // also launch slightly earlier so we land near the pillar center instead of overshooting;
            // longer jumps also launch from src whenever the next tick would step past the edge overhang.
            boolean shortFlatReady = !diagonal && dist == 2 && !ascend && dest.y == src.y && forwardProj >= 0.28;
            boolean pillarTwoGapReady = !diagonal && dist == 3 && !ascend && dest.y == src.y && !pastDestWalkable && forwardProj >= 0.36;
            boolean lastGroundedTickOnSrc = forwardProj >= 0.22 && predictedNextProj >= cliffLimit;
            if (shortFlatReady || pillarTwoGapReady || lastGroundedTickOnSrc) {
                state.setInput(Input.JUMP, true);
            }
        } else if (!feet.equals(src)) {
            BetterBlockPos firstStep = new BetterBlockPos(src.x + xStep, src.y, src.z + zStep);
            boolean betweenSrcAndDest = forwardProj > 0.35 && forwardProj < euclidDist + 0.5;
            boolean pastLaunchEdge = feet.equals(firstStep)
                    || (diagonal && (feet.equals(new BetterBlockPos(src.x + xStep, src.y, src.z))
                    || feet.equals(new BetterBlockPos(src.x, src.y, src.z + zStep))))
                    || !ctx.player().onGround()
                    || betweenSrcAndDest
                    || ctx.player().position().y - src.y > 0.0001;
            if (pastLaunchEdge) {
                if (!diagonal && dest.y == src.y
                        && Baritone.settings().allowPlace.value // see PR #3775
                        && ((Baritone) baritone).getInventoryBehavior().hasGenericThrowaway()
                        && !MovementHelper.canWalkOn(ctx, dest.below())
                        && !ctx.player().onGround()
                        && MovementHelper.attemptToPlaceABlock(state, baritone, dest.below(), true, false) == PlaceResult.READY_TO_PLACE
                ) {
                    state.setInput(Input.CLICK_RIGHT, true);
                }
                // Only delay jump while grounded if we still have another grounded tick left before the cliff edge
                if (ctx.player().onGround() && !diagonal && !ascend && dest.y <= src.y && predictedNextProj < cliffLimit) {
                    double xDiff = (src.x + 0.5) - ctx.player().position().x;
                    double zDiff = (src.z + 0.5) - ctx.player().position().z;
                    double distFromStart = Math.max(Math.abs(xDiff), Math.abs(zDiff));
                    double edgeThresh = (dist >= 4) ? 0.64 : (dist == 3 && dest.y == src.y && pastDestWalkable ? 0.62 : 0.0);
                    if (edgeThresh > 0.0 && distFromStart < edgeThresh) {
                        return state;
                    }
                }

                // Only press JUMP when launching from takeoff edge / grounded, or climbing up (avoid random air jump spam)
                if (ctx.player().onGround() || feet.equals(firstStep) || (diagonal && forwardProj < 1.2)) {
                    state.setInput(Input.JUMP, true);
                }
            } else if (!diagonal && ctx.player().onGround() && forwardProj <= 0.0 && !feet.equals(dest.relative(direction, -1))) {
                // Only walk back onto src if we are actually behind src on solid ground (never reverse mid-air over a gap!)
                state.setInput(Input.SPRINT, false);
                if (feet.equals(src.relative(direction, -1))) {
                    MovementHelper.moveTowards(ctx, state, src);
                } else {
                    MovementHelper.moveTowards(ctx, state, src.relative(direction, -1));
                }
            }
        }
        return state;
    }
}
