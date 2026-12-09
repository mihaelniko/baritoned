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
import baritone.behavior.PathingBehavior;
import baritone.pathing.movement.CalculationContext;
import baritone.pathing.movement.MlgHelper;
import baritone.pathing.movement.MlgStrategy;
import baritone.pathing.movement.Movement;
import baritone.pathing.movement.MovementHelper;
import baritone.pathing.movement.MovementState;
import baritone.pathing.movement.MovementState.MovementTarget;
import baritone.pathing.movement.PlayerAttributesSnapshot;
import baritone.pathing.movement.WindChargePhysics;
import baritone.utils.pathing.MutableMoveResult;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Vec3i;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LadderBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.WaterFluid;
import net.minecraft.world.phys.Vec3;

import java.util.HashSet;
import java.util.Optional;
import java.util.Set;

public class MovementFall extends Movement {

    private Boolean willPlaceMlgCached;
    private BlockState lastDestStateChecked;
    private boolean placedMlg;
    private MlgStrategy placedStrategy;

    public MovementFall(IBaritone baritone, BetterBlockPos src, BetterBlockPos dest) {
        super(baritone, src, dest, MovementFall.buildPositionsToBreak(src, dest));
    }

    @Override
    protected boolean managesOwnWaterPhysics() {
        // Prevent Movement.update() from swimming / jumping while scooping back up a placed MLG bucket
        return placedMlg && placedStrategy != null && placedStrategy.bucketPickup;
    }

    @Override
    public double calculateCost(CalculationContext context) {
        MutableMoveResult result = new MutableMoveResult();
        MovementDescend.cost(context, src.x, src.y, src.z, dest.x, dest.z, result);
        if (result.y != dest.y) {
            return COST_INF; // doesn't apply to us, this position is a descend not a fall
        }
        return result.cost;
    }

    @Override
    protected Set<BetterBlockPos> calculateValidPositions() {
        Set<BetterBlockPos> set = new HashSet<>();
        set.add(src);
        for (int y = src.y - dest.y; y >= 0; y--) {
            set.add(dest.above(y));
        }
        return set;
    }

    @Override
    public void reset() {
        super.reset();
        willPlaceMlgCached = null;
        lastDestStateChecked = null;
        placedMlg = false;
        placedStrategy = null;
    }

    public boolean willPlaceMlg() {
        BlockState destState = ctx.world().getBlockState(dest);
        return willPlaceMlg(destState);
    }

    private boolean willPlaceMlg(BlockState destState) {
        if (willPlaceMlgCached != null && destState == lastDestStateChecked) {
            return willPlaceMlgCached;
        }
        CalculationContext context = ((PathingBehavior) baritone.getPathingBehavior()).secretInternalGetCalculationContext();
        MutableMoveResult result = new MutableMoveResult();
        boolean willPlace = MovementDescend.dynamicFallCost(context, src.x, src.y, src.z, dest.x, dest.z, 0, context.get(dest.x, src.y - 2, dest.z), result);
        willPlaceMlgCached = willPlace;
        lastDestStateChecked = destState;
        return willPlace;
    }

    @Override
    public MovementState updateState(MovementState state) {
        super.updateState(state);
        if (state.getStatus() != MovementStatus.RUNNING) {
            return state;
        }

        BlockPos playerFeet = ctx.playerFeet();
        Rotation toDest = RotationUtils.calcRotationFromVec3d(ctx.playerHead(), VecUtils.getBlockPosCenter(dest), ctx.playerRotations());
        Rotation targetRotation = null;
        boolean urgentRotation = false;
        BlockState destState = ctx.world().getBlockState(dest);
        BlockState belowState = ctx.world().getBlockState(dest.below());

        if (belowState.is(Blocks.MAGMA_BLOCK) && !MovementHelper.hasFrostWalker(ctx)
                && MovementHelper.steppingOnBlocks(ctx).stream().allMatch(block -> MovementHelper.canWalkThrough(ctx, block))) {
            state.setInput(Input.SNEAK, true);
        }

        FluidState destFluid = destState.getFluidState();
        boolean isSourceWater = destFluid.getType() instanceof WaterFluid && destFluid.isSource();
        boolean isAnyWater = destFluid.getType() instanceof WaterFluid;
        boolean isPowderSnow = destState.is(Blocks.POWDER_SNOW);
        boolean isMlgBlockPresent = isSourceWater || isPowderSnow
                || destState.is(Blocks.SLIME_BLOCK)
                || destState.is(Blocks.COBWEB)
                || destState.is(Blocks.TWISTING_VINES)
                || destState.is(Blocks.SCAFFOLDING)
                || destState.is(Blocks.HAY_BLOCK);

        MlgStrategy activeStrategy = placedStrategy;
        boolean needMlg = willPlaceMlg(destState);

        if (!isMlgBlockPresent && needMlg && !playerFeet.equals(dest)) {
            int fallHeight = (src.y - dest.y) + 1;
            boolean waterEvaporates = PlayerAttributesSnapshot.doesWaterEvaporate(ctx.world());
            MlgHelper.MlgSlot mlgSlot = MlgHelper.findBestAvailableSlot(
                    ctx.player(),
                    belowState,
                    fallHeight,
                    Baritone.settings().maxFallHeightBucket.value,
                    Baritone.settings().maxFallHeightHayBale.value,
                    Baritone.settings().allowWaterBucketFall.value,
                    Baritone.settings().allowMultiMlg.value,
                    waterEvaporates
            );
            if (mlgSlot == null) {
                return state.setStatus(MovementStatus.UNREACHABLE);
            }
            activeStrategy = mlgSlot.strategy();

            // Early predictive aim window: lead by vertical velocity + reach so 1-tick rotation lag never causes splats
            double reach = ctx.playerController().getBlockReachDistance();
            double leadWindow = reach + 3.0 + Math.abs(ctx.player().getDeltaMovement().y) * 2.0;
            double distAboveDest = ctx.player().position().y - dest.getY();
            if (distAboveDest <= leadWindow && !ctx.player().onGround()) {
                if (mlgSlot.hand() == InteractionHand.MAIN_HAND && mlgSlot.hotbarSlot() >= 0) {
                    ctx.player().getInventory().setSelectedSlot(mlgSlot.hotbarSlot());
                } else if (mlgSlot.hand() == InteractionHand.OFF_HAND) {
                    // Pick an empty or non-interactive main-hand slot if available so offhand MLG item fires cleanly
                    for (int i = 0; i < 9; i++) {
                        if (ctx.player().getInventory().getItem(i).isEmpty()) {
                            ctx.player().getInventory().setSelectedSlot(i);
                            break;
                        }
                    }
                }

                if (activeStrategy.projectileBurst) {
                    // Wind Charge MLG: aim straight down and throw in lead-compensated burst window before impact
                    targetRotation = new Rotation(ctx.player().getYRot(), 89.5f);
                    urgentRotation = true;
                    boolean onCooldown = ctx.player().getCooldowns().isOnCooldown(
                            mlgSlot.hand() == InteractionHand.OFF_HAND
                                    ? ctx.player().getOffhandItem()
                                    : ctx.player().getInventory().getItem(mlgSlot.hotbarSlot())
                    );
                    if (!placedMlg && WindChargePhysics.shouldTriggerMlgBurst(
                            distAboveDest, ctx.player().getDeltaMovement().y, onCooldown)) {
                        float prevYaw = ctx.player().getYRot();
                        float prevPitch = ctx.player().getXRot();
                        ctx.player().setYRot(targetRotation.getYaw());
                        ctx.player().setXRot(targetRotation.getPitch());
                        try {
                            ctx.playerController().processRightClick(ctx.player(), ctx.world(), mlgSlot.hand());
                        } finally {
                            if (Baritone.settings().freeLook.value) {
                                ctx.player().setYRot(prevYaw);
                                ctx.player().setXRot(prevPitch);
                            }
                        }
                        placedMlg = true;
                        placedStrategy = activeStrategy;
                    }
                } else {
                    // Aim accurately at top face center of dest.below() instead of blind pitch 90
                    Vec3 topFaceCenter = new Vec3(dest.x + 0.5, dest.y, dest.z + 0.5);
                    targetRotation = RotationUtils.calcRotationFromVec3d(ctx.playerHead(), topFaceCenter, ctx.playerRotations());
                    urgentRotation = true;

                    boolean interactiveBelow = MovementHelper.isInteractiveBlock(belowState);
                    if (activeStrategy.requiresSneakOnLanding) {
                        state.setInput(Input.SNEAK, true);
                    } else if (interactiveBelow && !activeStrategy.forbidsSneakOnLanding) {
                        state.setInput(Input.SNEAK, true);
                    } else if (activeStrategy.forbidsSneakOnLanding) {
                        // SlimeBlock ONLY negates fall damage when !isSuppressingBounce() (not sneaking)
                        state.setInput(Input.SNEAK, false);
                    }

                    if (ctx.isLookingAt(dest) || ctx.isLookingAt(dest.below())) {
                        if (interactiveBelow && activeStrategy.forbidsSneakOnLanding) {
                            state.setInput(Input.SNEAK, true);
                        }
                        state.setInput(Input.CLICK_RIGHT, true);
                        placedMlg = true;
                        placedStrategy = activeStrategy;
                    }
                }
            }
        } else if (activeStrategy != null) {
            // Post-placement touchdown sneak rules
            if (activeStrategy.forbidsSneakOnLanding) {
                state.setInput(Input.SNEAK, false);
            } else if (activeStrategy.requiresSneakOnLanding) {
                state.setInput(Input.SNEAK, true);
            }
        }

        if (!MovementHelper.openDoors(ctx, state, src, new BetterBlockPos(dest.x, src.y, dest.z))
                || !MovementHelper.openFenceGates(ctx, state, src, new BetterBlockPos(dest.x, src.y, dest.z))) {
            return state;
        }

        if (targetRotation != null) {
            state.setTarget(new MovementTarget(targetRotation, true, urgentRotation));
        } else {
            state.setTarget(new MovementTarget(toDest, false));
        }

        boolean landed = playerFeet.equals(dest) && (ctx.player().position().y - playerFeet.getY() < 0.094
                || isAnyWater || isPowderSnow || destState.is(Blocks.COBWEB)
                || destState.is(Blocks.TWISTING_VINES) || destState.is(Blocks.SCAFFOLDING));
        boolean landedOnPlacedBlock = placedMlg && placedStrategy != null && !placedStrategy.bucketPickup
                && (playerFeet.equals(dest) || playerFeet.equals(dest.above()))
                && (ctx.player().onGround() || Math.abs(ctx.player().getDeltaMovement().y) < 0.15);

        if (landed || landedOnPlacedBlock) {
            // Only pick up water / powder snow that WE placed (never steal natural lakes or loop on flowing water)
            if (placedMlg && placedStrategy != null && placedStrategy.bucketPickup) {
                boolean canScoop = (placedStrategy == MlgStrategy.WATER_BUCKET && isSourceWater)
                        || (placedStrategy == MlgStrategy.POWDER_SNOW_BUCKET && isPowderSnow);
                if (canScoop) {
                    int emptySlot = MlgHelper.findEmptyBucketSlot(ctx.player());
                    if (emptySlot >= 0) {
                        ctx.player().getInventory().setSelectedSlot(emptySlot);
                    }
                    if (emptySlot != -1) {
                        Vec3 scoopTarget = new Vec3(dest.x + 0.5, dest.y + 0.2, dest.z + 0.5);
                        Rotation scoopRot = RotationUtils.calcRotationFromVec3d(ctx.playerHead(), scoopTarget, ctx.playerRotations());
                        state.setTarget(new MovementTarget(scoopRot, true, true));
                        if (ctx.player().getDeltaMovement().y >= -0.05) {
                            return state.setInput(Input.CLICK_RIGHT, true);
                        }
                        return state;
                    }
                }
                return state.setStatus(MovementStatus.SUCCESS);
            }
            if (isAnyWater) {
                if (ctx.player().getDeltaMovement().y >= 0) {
                    return state.setStatus(MovementStatus.SUCCESS);
                }
            } else {
                return state.setStatus(MovementStatus.SUCCESS);
            }
        }

        Vec3 destCenter = VecUtils.getBlockPosCenter(dest); // we are moving to the 0.5 center not the edge (like if we were falling on a ladder)
        if (Math.abs(ctx.player().position().x + ctx.player().getDeltaMovement().x - destCenter.x) > 0.1 || Math.abs(ctx.player().position().z + ctx.player().getDeltaMovement().z - destCenter.z) > 0.1) {
            if (!ctx.player().onGround() && Math.abs(ctx.player().getDeltaMovement().y) > 0.4
                    && (activeStrategy == null || !activeStrategy.forbidsSneakOnLanding)) {
                state.setInput(Input.SNEAK, true);
            }
            state.setInput(Input.MOVE_FORWARD, true);
        }
        Vec3i avoid = Optional.ofNullable(avoid()).map(Direction::getUnitVec3i).orElse(null);
        if (avoid == null) {
            avoid = src.subtract(dest);
        } else {
            double dist = Math.abs(avoid.getX() * (destCenter.x - avoid.getX() / 2.0 - ctx.player().position().x)) + Math.abs(avoid.getZ() * (destCenter.z - avoid.getZ() / 2.0 - ctx.player().position().z));
            if (dist < 0.6) {
                state.setInput(Input.MOVE_FORWARD, true);
            } else if (!ctx.player().onGround() && (activeStrategy == null || !activeStrategy.requiresSneakOnLanding)) {
                state.setInput(Input.SNEAK, false);
            }
        }
        if (targetRotation == null) {
            Vec3 destCenterOffset = new Vec3(destCenter.x + 0.125 * avoid.getX(), destCenter.y, destCenter.z + 0.125 * avoid.getZ());
            state.setTarget(new MovementTarget(RotationUtils.calcRotationFromVec3d(ctx.playerHead(), destCenterOffset, ctx.playerRotations()), false));
        }
        return state;
    }

    private Direction avoid() {
        for (int i = 0; i < 15; i++) {
            BlockState state = ctx.world().getBlockState(ctx.playerFeet().below(i));
            if (state.getBlock() == Blocks.LADDER) {
                return state.getValue(LadderBlock.FACING);
            }
        }
        return null;
    }

    @Override
    public boolean safeToCancel(MovementState state) {
        // if we haven't started walking off the edge yet, or if we're in the process of breaking blocks before doing the fall
        // then it's safe to cancel this
        return ctx.playerFeet().equals(src) || state.getStatus() != MovementStatus.RUNNING;
    }

    private static BetterBlockPos[] buildPositionsToBreak(BetterBlockPos src, BetterBlockPos dest) {
        BetterBlockPos[] toBreak;
        int diffX = src.getX() - dest.getX();
        int diffZ = src.getZ() - dest.getZ();
        int diffY = Math.abs(src.getY() - dest.getY());
        toBreak = new BetterBlockPos[diffY + 2];
        for (int i = 0; i < toBreak.length; i++) {
            toBreak[i] = new BetterBlockPos(src.getX() - diffX, src.getY() + 1 - i, src.getZ() - diffZ);
        }
        return toBreak;
    }

    @Override
    protected boolean prepared(MovementState state) {
        if (state.getStatus() == MovementStatus.WAITING) {
            return true;
        }
        // only break if one of the first three needs to be broken
        // specifically ignore the last one which might be water
        for (int i = 0; i < 4 && i < positionsToBreak.length; i++) {
            if (!MovementHelper.canWalkThrough(ctx, positionsToBreak[i])) {
                return super.prepared(state);
            }
        }
        return true;
    }
}
