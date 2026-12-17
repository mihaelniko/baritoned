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
import com.google.common.collect.ImmutableSet;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.phys.Vec3;

import java.util.Set;

public class MovementPillar extends Movement {

    public MovementPillar(IBaritone baritone, BetterBlockPos start, BetterBlockPos end) {
        super(baritone, start, end, new BetterBlockPos[]{start.above(2)}, start);
    }

    @Override
    public double calculateCost(CalculationContext context) {
        return cost(context, src.x, src.y, src.z);
    }

    @Override
    protected Set<BetterBlockPos> calculateValidPositions() {
        return ImmutableSet.of(src, dest);
    }

    public static double cost(CalculationContext context, int x, int y, int z) {
        BlockState fromState = context.get(x, y, z);
        Block from = fromState.getBlock();
        BlockState toBreak = context.get(x, y + 2, z);
        Block toBreakBlock = toBreak.getBlock();

        // Upward soul-sand bubble column elevator
        if (context.allowBubbleColumns && MovementHelper.isUpwardBubbleColumn(fromState)) {
            BlockState srcUp = context.get(x, y + 1, z);
            if (MovementHelper.canWalkThrough(context, x, y + 1, z, srcUp)) {
                if (MovementHelper.canWalkThrough(context, x, y + 2, z, toBreak)) {
                    return BUBBLE_COLUMN_UP_COST;
                }
                if (context.allowTrapdoors && MovementHelper.isHandOpenableTrapdoor(toBreakBlock) && !toBreak.getValue(TrapDoorBlock.OPEN)) {
                    return BUBBLE_COLUMN_UP_COST + 2.0;
                }
            }
            return COST_INF;
        }

        boolean ladder = MovementHelper.isClimbable(from)
                || (context.allowScaffolding && from == Blocks.SCAFFOLDING)
                || (context.allowTrapdoors && MovementHelper.isTrapdoorUsableAsLadder(context.bsi, x, y, z, fromState));
        BlockState fromDown = context.get(x, y - 1, z);
        if (!ladder) {
            if (MovementHelper.isClimbable(fromDown.getBlock())) {
                return COST_INF; // can't pillar from a ladder or vine onto something that isn't also climbable
            }
            if (fromDown.getBlock() instanceof SlabBlock && fromDown.getValue(SlabBlock.TYPE) == SlabType.BOTTOM) {
                return COST_INF; // can't pillar up from a bottom slab onto a non ladder
            }
        }
        if (toBreakBlock instanceof FenceGateBlock) { // see issue #172
            return COST_INF;
        }
        BlockState srcUp = null;
        if (MovementHelper.isWater(fromState)
                && !MovementHelper.isDownwardBubbleColumn(fromState)) {
            srcUp = context.get(x, y + 1, z);
            if (MovementHelper.isWater(srcUp)
                    && !MovementHelper.isDownwardBubbleColumn(srcUp)
                    && !MovementHelper.isLava(toBreak)
                    && !MovementHelper.isDownwardBubbleColumn(toBreak)
                    && (MovementHelper.isWater(toBreak)
                    || MovementHelper.canWalkThrough(context, x, y + 2, z, toBreak))) {
                return LADDER_UP_ONE_COST; // allow swimming up water columns, including surfacing into air
            }
        }
        double placeCost = 0;
        if (!ladder) {
            // we need to place a block where we started to jump on it
            placeCost = context.costOfPlacingAt(x, y, z, fromState);
            if (placeCost >= COST_INF) {
                return COST_INF;
            }
            if (fromDown.getBlock() instanceof AirBlock) {
                placeCost += 0.1; // slightly (1/200th of a second) penalize pillaring on what's currently air
            }
        }
        if ((MovementHelper.isLiquid(fromState) && !MovementHelper.canPlaceAgainst(context, x, y - 1, z, fromDown)) || (MovementHelper.isLiquid(fromDown) && !MovementHelper.isWaterloggedSolidTop(fromDown) && context.assumeWalkOnWater)) {
            // otherwise, if we're standing in water, we cannot pillar
            // if we're standing on water and assumeWalkOnWater is true, we cannot pillar
            // if we're standing on water and assumeWalkOnWater is false, we must have ascended to here, or sneak backplaced, so it is possible to pillar again
            return COST_INF;
        }
        if ((from == Blocks.LILY_PAD || from instanceof CarpetBlock) && !fromDown.getFluidState().isEmpty()) {
            // to ascend here we'd have to break the block we are standing on
            return COST_INF;
        }
        double hardness;
        boolean openableTrapdoorOverhead = context.allowTrapdoors
                && MovementHelper.isHandOpenableTrapdoor(toBreakBlock)
                && !toBreak.getValue(TrapDoorBlock.OPEN);
        if (openableTrapdoorOverhead) {
            hardness = 2.0; // toggle hatch open instead of mining it
        } else {
            hardness = MovementHelper.getMiningDurationTicks(context, x, y + 2, z, toBreak, true);
            if (hardness >= COST_INF) {
                return COST_INF;
            }
            if (hardness != 0) {
                if (MovementHelper.isClimbable(toBreakBlock) || (context.allowScaffolding && toBreakBlock == Blocks.SCAFFOLDING)) {
                    hardness = 0; // we won't actually need to break the ladder / vine / scaffolding because we're going to use it
                } else {
                    BlockState check = context.get(x, y + 3, z); // the block on top of the one we're going to break, could it fall on us?
                    if (check.getBlock() instanceof FallingBlock) {
                        // see MovementAscend's identical check for breaking a falling block above our head
                        if (srcUp == null) {
                            srcUp = context.get(x, y + 1, z);
                        }
                        if (!(toBreakBlock instanceof FallingBlock) || !(srcUp.getBlock() instanceof FallingBlock)) {
                            return COST_INF;
                        }
                    }
                }
            }
        }
        if (ladder) {
            return LADDER_UP_ONE_COST + (openableTrapdoorOverhead ? hardness : hardness * 5);
        } else {
            return JUMP_ONE_BLOCK_COST + placeCost + context.jumpPenalty + hardness;
        }
    }

    @Override
    public MovementState updateState(MovementState state) {
        super.updateState(state);
        if (state.getStatus() != MovementStatus.RUNNING) {
            return state;
        }

        if (ctx.playerFeet().y < src.y) {
            return state.setStatus(MovementStatus.UNREACHABLE);
        }

        if (!MovementHelper.openTrapdoors(ctx, state, src, dest, dest.above())) {
            return state;
        }

        BlockState fromDown = BlockStateInterface.get(ctx, src);
        BlockState destState = BlockStateInterface.get(ctx, dest);
        if (Baritone.settings().allowBubbleColumns.value && MovementHelper.isUpwardBubbleColumn(fromDown)) {
            Vec3 destCenter = VecUtils.getBlockPosCenter(dest);
            state.setTarget(new MovementState.MovementTarget(RotationUtils.calcRotationFromVec3d(ctx.playerHead(), destCenter, ctx.playerRotations()), false));
            if (Math.abs(ctx.player().position().x - destCenter.x) > 0.2 || Math.abs(ctx.player().position().z - destCenter.z) > 0.2) {
                state.setInput(Input.MOVE_FORWARD, true);
            }
            if (!MovementHelper.isUpwardBubbleColumn(destState)) {
                state.setInput(Input.JUMP, true);
            }
            if (ctx.playerFeet().equals(dest)) {
                return state.setStatus(MovementStatus.SUCCESS);
            }
            return state;
        }
        if (MovementHelper.isWater(fromDown) && MovementHelper.isWater(destState)) {
            // stay centered while swimming up a water column (and actively hold JUMP to surface!)
            state.setTarget(new MovementState.MovementTarget(RotationUtils.calcRotationFromVec3d(ctx.playerHead(), VecUtils.getBlockPosCenter(dest), ctx.playerRotations()), false));
            Vec3 destCenter = VecUtils.getBlockPosCenter(dest);
            if (Math.abs(ctx.player().position().x - destCenter.x) > 0.2 || Math.abs(ctx.player().position().z - destCenter.z) > 0.2) {
                state.setInput(Input.MOVE_FORWARD, true);
            }
            state.setInput(Input.JUMP, true);
            if (ctx.playerFeet().equals(dest)) {
                return state.setStatus(MovementStatus.SUCCESS);
            }
            return state;
        }
        boolean ladder = MovementHelper.isClimbable(fromDown.getBlock())
                || (Baritone.settings().allowScaffolding.value && fromDown.is(Blocks.SCAFFOLDING))
                || (Baritone.settings().allowTrapdoors.value && MovementHelper.isTrapdoorUsableAsLadder(new BlockStateInterface(ctx), src.x, src.y, src.z, fromDown));

        Rotation rotation = RotationUtils.calcRotationFromVec3d(ctx.playerHead(),
                VecUtils.getBlockPosCenter(positionToPlace),
                ctx.playerRotations());
        if (!ladder) {
            state.setTarget(new MovementState.MovementTarget(ctx.playerRotations().withPitch(rotation.getPitch()), true));
        }

        boolean blockIsThere = MovementHelper.canWalkOn(ctx, src) || ladder;
        if (ladder) {
            if (ctx.playerFeet().equals(dest)) {
                return state.setStatus(MovementStatus.SUCCESS);
            }

            MovementHelper.moveTowards(ctx, state, dest);
            state.setInput(Input.JUMP, true);
            return state;
        } else {
            // Get ready to place a throwaway block
            if (!((Baritone) baritone).getInventoryBehavior().selectThrowawayForLocation(true, src.x, src.y, src.z)) {
                return state.setStatus(MovementStatus.UNREACHABLE);
            }

            state.setInput(Input.SNEAK, true);
            // since (lower down) we only right click once player.isSneaking, and that happens the tick after we request to sneak

            double diffX = ctx.player().position().x - (dest.getX() + 0.5);
            double diffZ = ctx.player().position().z - (dest.getZ() + 0.5);
            double dist = Math.sqrt(diffX * diffX + diffZ * diffZ);
            double flatMotion = Math.sqrt(ctx.player().getDeltaMovement().x * ctx.player().getDeltaMovement().x + ctx.player().getDeltaMovement().z * ctx.player().getDeltaMovement().z);
            if (dist > 0.17) {//why 0.17? because it seemed like a good number, that's why
                //[explanation added after baritone port lol] also because it needs to be less than 0.2 because of the 0.3 sneak limit
                //and 0.17 is reasonably less than 0.2

                // If it's been more than forty ticks of trying to jump and we aren't done yet, go forward, maybe we are stuck
                state.setInput(Input.MOVE_FORWARD, true);

                // revise our target to both yaw and pitch if we're going to be moving forward
                state.setTarget(new MovementState.MovementTarget(rotation, true));
            } else if (flatMotion < 0.05) {
                // Under slewRateAiming, wait until pitch has slewed down toward src.below() before jumping repeatedly
                boolean aimReady = !Baritone.settings().slewRateAiming.value
                        || ctx.isLookingAt(src.below())
                        || ctx.isLookingAt(src)
                        || Math.abs(ctx.playerRotations().getPitch() - rotation.getPitch()) <= 18.0f;
                if (aimReady) {
                    // If our Y coordinate is above our goal, stop jumping
                    state.setInput(Input.JUMP, ctx.player().position().y < dest.getY());
                }
            }


            if (!blockIsThere) {
                BlockState frState = BlockStateInterface.get(ctx, src);
                Block fr = frState.getBlock();
                // TODO: Evaluate usage of getMaterial().isReplaceable()
                if (!(fr instanceof AirBlock || frState.canBeReplaced())) {
                    RotationUtils.reachable(ctx, src, ctx.playerController().getBlockReachDistance())
                            .map(rot -> new MovementState.MovementTarget(rot, true))
                            .ifPresent(state::setTarget);
                    state.setInput(Input.JUMP, false); // breaking is like 5x slower when you're jumping
                    state.setInput(Input.CLICK_LEFT, true);
                    blockIsThere = false;
                } else if (ctx.player().isCrouching() && (ctx.isLookingAt(src.below()) || ctx.isLookingAt(src)) && ctx.player().position().y > dest.getY() + 0.1) {
                    state.setInput(Input.CLICK_RIGHT, true);
                }
            }
        }

        // If we are at our goal and the block below us is placed
        if (ctx.playerFeet().equals(dest) && blockIsThere) {
            return state.setStatus(MovementStatus.SUCCESS);
        }

        return state;
    }

    @Override
    protected boolean prepared(MovementState state) {
        if (ctx.playerFeet().equals(src) || ctx.playerFeet().equals(src.below())) {
            Block block = BlockStateInterface.getBlock(ctx, src.below());
            if (MovementHelper.isClimbable(block)) {
                state.setInput(Input.SNEAK, true);
            }
        }
        BlockState overhead = BlockStateInterface.get(ctx, dest.above());
        if (MovementHelper.isWater(overhead)
                || (Baritone.settings().allowTrapdoors.value && MovementHelper.isHandOpenableTrapdoor(overhead.getBlock()))
                || (Baritone.settings().allowScaffolding.value && overhead.is(Blocks.SCAFFOLDING))
                || (Baritone.settings().allowBubbleColumns.value && MovementHelper.isUpwardBubbleColumn(overhead))) {
            return true;
        }
        return super.prepared(state);
    }
}
