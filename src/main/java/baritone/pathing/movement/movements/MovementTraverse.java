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
import net.minecraft.world.level.block.AirBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CarpetBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.phys.Vec3;

import java.util.Optional;
import java.util.Set;

public class MovementTraverse extends Movement {

    /**
     * Did we have to place a bridge block or was it always there
     */
    private boolean wasTheBridgeBlockAlwaysThere = true;
    private int wrongYTicks = 0;

    public MovementTraverse(IBaritone baritone, BetterBlockPos from, BetterBlockPos to) {
        super(baritone, from, to, new BetterBlockPos[]{to.above(), to}, to.below());
    }

    @Override
    public void reset() {
        super.reset();
        wasTheBridgeBlockAlwaysThere = true;
        wrongYTicks = 0;
    }

    @Override
    public double calculateCost(CalculationContext context) {
        return cost(context, src.x, src.y, src.z, dest.x, dest.z);
    }

    @Override
    protected Set<BetterBlockPos> calculateValidPositions() {
        return ImmutableSet.of(src, dest);
    }

    public static double cost(CalculationContext context, int x, int y, int z, int destX, int destZ) {
        BlockState pb0 = context.get(destX, y + 1, destZ);
        BlockState pb1 = context.get(destX, y, destZ);
        BlockState destOn = context.get(destX, y - 1, destZ);
        BlockState srcDown = context.get(x, y - 1, z);
        Block srcDownBlock = srcDown.getBlock();
        boolean standingOnABlock = MovementHelper.mustBeSolidToWalkOn(context, x, y - 1, z, srcDown);
        boolean frostWalker = standingOnABlock && !context.assumeWalkOnWater && MovementHelper.canUseFrostWalker(context, destOn);
        boolean bubbleWalk = context.allowBubbleColumns
                && MovementHelper.isUpwardBubbleColumn(destOn)
                && MovementHelper.isUpwardBubbleColumn(pb1);
        if (frostWalker || bubbleWalk || MovementHelper.canWalkOn(context, destX, y - 1, destZ, destOn)) { //this is a walk, not a bridge
            double WC = context.walkOneBlockCost;
            boolean water = false;
            boolean sneaking = false;
            if (MovementHelper.isWater(pb0) || MovementHelper.isWater(pb1)) {
                WC = context.waterWalkSpeed;
                water = true;
            } else {
                if (destOn.getBlock() == Blocks.SOUL_SAND) {
                    WC += (context.soulSandWalkCost - context.walkOneBlockCost) / 2;
                } else if (context.allowWalkOnMagmaBlocks && destOn.is(Blocks.MAGMA_BLOCK)) {
                    if (context.frostWalker == 0) {
                        sneaking = true;
                    }
                    WC += sneaking ? (context.sneakOneBlockCost - context.walkOneBlockCost) / 2 : 0;
                } else if (frostWalker) {
                    // with frostwalker we can walk on water without the penalty, if we are sure we won't be using jesus
                } else if (destOn.getBlock() == Blocks.WATER) {
                    WC += context.walkOnWaterOnePenalty;
                }
                if (srcDownBlock == Blocks.SOUL_SAND) {
                    WC += (context.soulSandWalkCost - context.walkOneBlockCost) / 2;
                } else if (context.allowWalkOnMagmaBlocks && srcDownBlock.equals(Blocks.MAGMA_BLOCK)) {
                    if (context.frostWalker == 0) {
                        sneaking = true;
                    }
                    WC += sneaking ? (context.sneakOneBlockCost - context.walkOneBlockCost) / 2 : 0;
                }
            }
            WC += context.additionalWalkOnCost(destX, y - 1, destZ, destOn);
            double hardness1 = MovementHelper.getMiningDurationTicks(context, destX, y, destZ, pb1, false);
            if (hardness1 >= COST_INF) {
                return COST_INF;
            }
            double hardness2 = MovementHelper.getMiningDurationTicks(context, destX, y + 1, destZ, pb0, true); // only include falling on the upper block to break
            if (hardness2 >= COST_INF) {
                return COST_INF;
            }
            if (hardness1 == 0 && hardness2 == 0) {
                if (!water && !sneaking && context.canSprint) {
                    // If there's nothing in the way, and this isn't water, and we aren't sneak placing
                    // We can sprint =D
                    // Don't check for soul sand, since we can sprint on that too
                    WC *= context.sprintMultiplier;
                }
                return WC;
            }
            if (MovementHelper.isClimbable(srcDownBlock) || (MovementHelper.isWater(srcDown) && !standingOnABlock)) {
                hardness1 *= 5;
                hardness2 *= 5;
            }
            return WC + hardness1 + hardness2;
        } else {//this is a bridge, so we need to place a block
            if (MovementHelper.isClimbable(srcDownBlock)) {
                return COST_INF;
            }
            if (MovementHelper.isReplaceable(destX, y - 1, destZ, destOn, context.bsi)) {
                boolean throughWater = MovementHelper.isWater(pb0) || MovementHelper.isWater(pb1);
                if (MovementHelper.isWater(destOn) && throughWater) {
                    // this happens when assume walk on water is true and this is a traverse in water, which isn't allowed
                    return COST_INF;
                }
                double placeCost = context.costOfPlacingAt(destX, y - 1, destZ, destOn);
                if (placeCost >= COST_INF) {
                    return COST_INF;
                }
                double hardness1 = MovementHelper.getMiningDurationTicks(context, destX, y, destZ, pb1, false);
                if (hardness1 >= COST_INF) {
                    return COST_INF;
                }
                double hardness2 = MovementHelper.getMiningDurationTicks(context, destX, y + 1, destZ, pb0, true); // only include falling on the upper block to break
                if (hardness2 >= COST_INF) {
                    return COST_INF;
                }
                if (MovementHelper.isWater(srcDown) && !standingOnABlock) {
                    hardness1 *= 5;
                    hardness2 *= 5;
                }
                double WC = throughWater ? context.waterWalkSpeed : context.walkOneBlockCost;
                for (int i = 0; i < 5; i++) {
                    int againstX = destX + HORIZONTALS_BUT_ALSO_DOWN_____SO_EVERY_DIRECTION_EXCEPT_UP[i].getStepX();
                    int againstY = y - 1 + HORIZONTALS_BUT_ALSO_DOWN_____SO_EVERY_DIRECTION_EXCEPT_UP[i].getStepY();
                    int againstZ = destZ + HORIZONTALS_BUT_ALSO_DOWN_____SO_EVERY_DIRECTION_EXCEPT_UP[i].getStepZ();
                    if (againstX == x && againstZ == z) { // this would be a backplace
                        continue;
                    }
                    if (MovementHelper.canPlaceAgainst(context, againstX, againstY, againstZ)) { // found a side place option
                        return WC + placeCost + hardness1 + hardness2;
                    }
                }
                // now that we've checked all possible directions to side place, we actually need to backplace
                if (srcDownBlock == Blocks.SOUL_SAND || (srcDownBlock instanceof SlabBlock && srcDown.getValue(SlabBlock.TYPE) != SlabType.DOUBLE)) {
                    return COST_INF; // can't sneak and backplace against soul sand or half slabs (regardless of whether it's top half or bottom half) =/
                }
                if (!standingOnABlock) { // standing on water / swimming
                    return COST_INF; // this is obviously impossible
                }
                Block blockSrc = context.getBlock(x, y, z);
                if ((blockSrc == Blocks.LILY_PAD || blockSrc instanceof CarpetBlock) && !srcDown.getFluidState().isEmpty()) {
                    return COST_INF; // we can stand on these but can't place against them
                }
                WC = WC * (context.sneakOneBlockCost / context.walkOneBlockCost);//since we are sneak backplacing, we are sneaking lol
                return WC + placeCost + hardness1 + hardness2;
            }
            return COST_INF;
        }
    }

    @Override
    public MovementState updateState(MovementState state) {
        super.updateState(state);
        BlockState pb0 = BlockStateInterface.get(ctx, positionsToBreak[0]);
        BlockState pb1 = BlockStateInterface.get(ctx, positionsToBreak[1]);
        if (state.getStatus() != MovementStatus.RUNNING) {
            // if the setting is enabled
            if (!Baritone.settings().walkWhileBreaking.value) {
                return state;
            }
            // and if we're prepping (aka mining the block in front)
            if (state.getStatus() != MovementStatus.PREPPING) {
                return state;
            }
            // and if it's fine to walk into the blocks in front
            if (MovementHelper.avoidWalkingInto(pb0)) {
                return state;
            }
            if (MovementHelper.avoidWalkingInto(pb1)) {
                return state;
            }
            // and we aren't already pressed up against the block
            double dist = Math.max(Math.abs(ctx.player().position().x - (dest.getX() + 0.5D)), Math.abs(ctx.player().position().z - (dest.getZ() + 0.5D)));
            if (dist < 0.83) {
                return state;
            }
            if (!state.getTarget().getRotation().isPresent()) {
                // this can happen rarely when the server lags and doesn't send the falling sand entity until you've already walked through the block and are now mining the next one
                return state;
            }

            // combine the yaw to the center of the destination, and the pitch to the specific block we're trying to break
            // it's safe to do this since the two blocks we break (in a traverse) are right on top of each other and so will have the same yaw
            float yawToDest = RotationUtils.calcRotationFromVec3d(ctx.playerHead(), VecUtils.calculateBlockCenter(ctx.world(), dest), ctx.playerRotations()).getYaw();
            float pitchToBreak = state.getTarget().getRotation().get().getPitch();
            if ((MovementHelper.isBlockNormalCube(pb0) || pb0.getBlock() instanceof AirBlock && (MovementHelper.isBlockNormalCube(pb1) || pb1.getBlock() instanceof AirBlock))) {
                // in the meantime, before we're right up against the block, we can break efficiently at this angle
                pitchToBreak = 26;
            }

            boolean exposedLedge = ctx.player().onGround() && MovementHelper.hasExposedDropNeighbor(ctx, ctx.playerFeet());
            boolean deepDropLedge = ctx.player().onGround() && MovementHelper.hasDeepDropNeighbor(ctx, ctx.playerFeet(), 4);
            if (Baritone.settings().slewRateAiming.value && !Baritone.settings().freeLook.value && ctx.player().onGround()) {
                float yawErr = Math.abs(Rotation.normalizeYaw(yawToDest - ctx.playerRotations().getYaw()));
                if (MovementHelper.shouldWaitForYawAlignment(yawErr, exposedLedge)) {
                    state.setTarget(new MovementState.MovementTarget(new Rotation(yawToDest, pitchToBreak), true))
                            .setInput(Input.MOVE_FORWARD, false)
                            .setInput(Input.SPRINT, false);
                    if (MovementHelper.shouldSneakOnLedge(true, ctx.player().isInWater(), deepDropLedge, true, exposedLedge)) {
                        state.setInput(Input.SNEAK, true);
                    }
                    return state;
                }
            }

            if (MovementHelper.shouldSneakOnLedge(ctx.player().onGround(), ctx.player().isInWater(), deepDropLedge, false, exposedLedge)) {
                state.setInput(Input.SNEAK, true);
            }
            return state.setTarget(new MovementState.MovementTarget(new Rotation(yawToDest, pitchToBreak), true))
                    .setInput(Input.MOVE_FORWARD, true)
                    .setInput(Input.SPRINT, !exposedLedge && !deepDropLedge);
        }

        Block fd = BlockStateInterface.get(ctx, src.below()).getBlock();
        boolean ladder = MovementHelper.isClimbable(fd);

        // Always sneak when stepping on magma (without Frost Walker), even if knocked onto magma while allowWalkOnMagmaBlocks=false
        state.setInput(Input.SNEAK, MovementHelper.steppingOnBlocks(ctx).stream().anyMatch(block -> ctx.world().getBlockState(block).is(Blocks.MAGMA_BLOCK)) && !MovementHelper.hasFrostWalker(ctx));

        if (!MovementHelper.openDoors(ctx, state, src, dest)) {
            return state;
        }

        if (!MovementHelper.openFenceGates(ctx, state, src, src.above(), dest, dest.above())) {
            return state;
        }

        BlockState bridgeState = BlockStateInterface.get(ctx, positionToPlace);
        boolean isTheBridgeBlockThere = MovementHelper.canWalkOn(ctx, positionToPlace, bridgeState)
                || ladder
                || MovementHelper.canUseFrostWalker(ctx, positionToPlace)
                || (Baritone.settings().allowBubbleColumns.value && MovementHelper.isUpwardBubbleColumn(bridgeState));
        BlockPos feet = ctx.playerFeet();
        if (feet.getY() != dest.getY() && !ladder) {
            if (!isTheBridgeBlockThere || Math.abs(feet.getY() - dest.getY()) > 1) {
                logDebug("Wrong Y coordinate");
                return state.setStatus(MovementStatus.UNREACHABLE);
            }
            if (feet.getY() < dest.getY()) {
                if (++wrongYTicks > 14) {
                    logDebug("Wrong Y coordinate");
                    return state.setStatus(MovementStatus.UNREACHABLE);
                }
                MovementHelper.moveTowards(ctx, state, positionsToBreak[0]);
                return state.setInput(Input.JUMP, true);
            }
            // feet.y == dest.y + 1 (e.g. descending slightly off a step or solid MLG block): steer smoothly onto dest
            if (++wrongYTicks > 20) {
                logDebug("Wrong Y coordinate");
                return state.setStatus(MovementStatus.UNREACHABLE);
            }
            MovementHelper.moveTowards(ctx, state, positionsToBreak[0]);
            return state;
        }
        wrongYTicks = 0;

        if (isTheBridgeBlockThere) {
            if (feet.equals(dest)) {
                return state.setStatus(MovementStatus.SUCCESS);
            }
            BlockPos into = dest.subtract(src).offset(dest);
            BlockState intoBelow = BlockStateInterface.get(ctx, into);
            BlockState intoAbove = BlockStateInterface.get(ctx, into.above());
            boolean intoHasSafeFloor = MovementHelper.canWalkOn(ctx, into.below()) || MovementHelper.canWalkOn(ctx, into.below(2));
            boolean deepDropAhead = !intoHasSafeFloor && !MovementHelper.canWalkOn(ctx, into.below(3));
            if (Baritone.settings().overshootTraverse.value && !deepDropAhead && (feet.equals(dest.offset(getDirection())) || feet.equals(dest.offset(getDirection()).offset(getDirection())))) {
                return state.setStatus(MovementStatus.SUCCESS);
            }
            Block low = BlockStateInterface.get(ctx, src).getBlock();
            Block high = BlockStateInterface.get(ctx, src.above()).getBlock();
            if (ctx.player().position().y > src.y + 0.1D && !ctx.player().onGround() && !ctx.player().isInWater() && (MovementHelper.isClimbable(low) || MovementHelper.isClimbable(high))) {
                // hitting W could cause us to climb the ladder instead of going forward
                // wait until we're on the ground
                return state;
            }
            boolean exposedLedge = ctx.player().onGround() && MovementHelper.hasExposedDropNeighbor(ctx, feet);
            boolean deepDropLedge = ctx.player().onGround()
                    && (deepDropAhead
                    || MovementHelper.hasDeepDropNeighbor(ctx, feet, 4)
                    || MovementHelper.hasDeepDropNeighbor(ctx, dest, 4));
            boolean solidDestFloor = !ladder && !MovementHelper.isLiquid(bridgeState) && MovementHelper.canWalkOn(ctx, positionToPlace, bridgeState);
            if (solidDestFloor && MovementHelper.shouldSneakOnLedge(ctx.player().onGround(), ctx.player().isInWater(), deepDropLedge, false, exposedLedge)) {
                state.setInput(Input.SNEAK, true);
            }
            if (wasTheBridgeBlockAlwaysThere && intoHasSafeFloor && !exposedLedge && !deepDropLedge && (!MovementHelper.isLiquid(ctx, feet) || Baritone.settings().sprintInWater.value) && (!MovementHelper.avoidWalkingInto(intoBelow) || MovementHelper.isWater(intoBelow)) && !MovementHelper.avoidWalkingInto(intoAbove)) {
                state.setInput(Input.SPRINT, true);
            }

            BlockState destDown = BlockStateInterface.get(ctx, dest.below());
            if (feet.getY() != dest.getY() && ladder && MovementHelper.isClimbable(destDown.getBlock())) {
                state.setInput(Input.JUMP, true);
            }
            MovementHelper.moveTowards(ctx, state, positionsToBreak[0]);
            return state;
        } else {
            wasTheBridgeBlockAlwaysThere = false;
            if (!Baritone.settings().assumeSafeWalk.value) {
                // Always arm crouch BEFORE stepping toward an unplaced bridge block over a drop so
                // vanilla's crouch edge-clamp is engaged before reaching the ledge!
                state.setInput(Input.SNEAK, true);
            }
            Block standingOn = BlockStateInterface.get(ctx, feet.below()).getBlock();
            if (standingOn.equals(Blocks.SOUL_SAND) || standingOn instanceof SlabBlock) { // see issue #118
                double dist = Math.max(Math.abs(dest.getX() + 0.5 - ctx.player().position().x), Math.abs(dest.getZ() + 0.5 - ctx.player().position().z));
                if (dist < 0.85) { // 0.5 + 0.3 + epsilon
                    MovementHelper.moveTowards(ctx, state, dest);
                    return state.setInput(Input.MOVE_FORWARD, false)
                            .setInput(Input.MOVE_BACK, true);
                }
            }
            double dist1 = Math.max(Math.abs(ctx.player().position().x - (dest.getX() + 0.5D)), Math.abs(ctx.player().position().z - (dest.getZ() + 0.5D)));
            PlaceResult p = MovementHelper.attemptToPlaceABlock(state, baritone, dest.below(), false, !Baritone.settings().assumeSafeWalk.value);
            boolean safeToStep = canStepTowardUnplacedBridge(ctx.player().isCrouching(), Baritone.settings().assumeSafeWalk.value);
            switch (p) {
                case READY_TO_PLACE: {
                    if (safeToStep) {
                        state.setInput(Input.CLICK_RIGHT, true);
                    }
                    return state;
                }
                case ATTEMPTING: {
                    if (dist1 > 0.83) {
                        // might need to go forward a bit — only once crouch edge-clamp is active!
                        float yaw = RotationUtils.calcRotationFromVec3d(ctx.playerHead(), VecUtils.getBlockPosCenter(dest), ctx.playerRotations()).getYaw();
                        if (safeToStep && Math.abs(state.getTarget().rotation.getYaw() - yaw) < 0.1) {
                            // but only if our attempted place is straight ahead
                            return state.setInput(Input.MOVE_FORWARD, true);
                        }
                    } else if (ctx.playerRotations().isReallyCloseTo(state.getTarget().rotation)) {
                        // well i guess theres something in the way
                        return state.setInput(Input.CLICK_LEFT, true);
                    }
                    return state;
                }
                default:
                    break;
            }
            if (feet.equals(dest)) {
                // If we are in the block that we are trying to get to, we are sneaking over air and we need to place a block beneath us against the one we just walked off of
                // Out.log(from + " " + to + " " + faceX + "," + faceY + "," + faceZ + " " + whereAmI);
                double faceX = (dest.getX() + src.getX() + 1.0D) * 0.5D;
                double faceY = (dest.getY() + src.getY() - 1.0D) * 0.5D;
                double faceZ = (dest.getZ() + src.getZ() + 1.0D) * 0.5D;
                // faceX, faceY, faceZ is the middle of the face between from and to
                BlockPos goalLook = src.below(); // this is the block we were just standing on, and the one we want to place against

                Rotation backToFace = RotationUtils.calcRotationFromVec3d(ctx.playerHead(), new Vec3(faceX, faceY, faceZ), ctx.playerRotations());
                float pitch = backToFace.getPitch();
                double dist2 = Math.max(Math.abs(ctx.player().position().x - faceX), Math.abs(ctx.player().position().z - faceZ));
                if (dist2 < 0.29) { // see issue #208
                    float yaw = RotationUtils.calcRotationFromVec3d(VecUtils.getBlockPosCenter(dest), ctx.playerHead(), ctx.playerRotations()).getYaw();
                    state.setTarget(new MovementState.MovementTarget(new Rotation(yaw, pitch), true));
                    state.setInput(Input.MOVE_BACK, true);
                } else {
                    state.setTarget(new MovementState.MovementTarget(backToFace, true));
                }
                if (ctx.isLookingAt(goalLook)) {
                    return state.setInput(Input.CLICK_RIGHT, true); // wait to right click until we are able to place
                }
                // Out.log("Trying to look at " + goalLook + ", actually looking at" + Baritone.whatAreYouLookingAt());
                if (ctx.playerRotations().isReallyCloseTo(state.getTarget().rotation)) {
                    state.setInput(Input.CLICK_LEFT, true);
                }
                return state;
            }
            if (safeToStep) {
                MovementHelper.moveTowardsWithSlightRotation(ctx, state, dest);
            }
            return state;
        }
    }

    /**
     * Never step forward toward an unplaced bridge block until vanilla's crouch edge-clamp is
     * actually engaged (or {@code assumeSafeWalk} is enabled); {@code Input.SNEAK} takes 1 tick to
     * latch {@code player.isCrouching()}.
     */
    public static boolean canStepTowardUnplacedBridge(boolean isCrouching, boolean assumeSafeWalk) {
        return assumeSafeWalk || isCrouching;
    }

    @Override
    public boolean safeToCancel(MovementState state) {
        // if we're in the process of breaking blocks before walking forwards
        // or if this isn't a sneak place (the block is already there)
        // then it's safe to cancel this
        BlockState below = BlockStateInterface.get(ctx, dest.below());
        return state.getStatus() != MovementStatus.RUNNING
                || MovementHelper.canWalkOn(ctx, dest.below(), below)
                || (Baritone.settings().allowBubbleColumns.value && MovementHelper.isUpwardBubbleColumn(below));
    }

    @Override
    protected boolean prepared(MovementState state) {
        if (ctx.playerFeet().equals(src) || ctx.playerFeet().equals(src.below())) {
            Block block = BlockStateInterface.getBlock(ctx, src.below());
            if (MovementHelper.isClimbable(block)) {
                state.setInput(Input.SNEAK, true);
            }
        }
        return super.prepared(state);
    }
}
