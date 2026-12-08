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
import baritone.api.utils.input.Input;
import baritone.pathing.movement.CalculationContext;
import baritone.pathing.movement.Movement;
import baritone.pathing.movement.MovementHelper;
import baritone.pathing.movement.MovementState;
import baritone.pathing.precompute.PrecomputedData;
import baritone.utils.BlockStateInterface;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import java.util.HashSet;
import java.util.Set;

import static baritone.pathing.precompute.PrecomputedData.*;

/**
 * Full 3D underwater swimming movement supporting vertical diving/rising, 1-block-tall submerged passages
 * (MC 26.3 {@code Pose.SWIMMING} 0.6x0.6 hitbox), diagonal-vertical underwater climbs/dives, and surfacing.
 * Bypasses {@link Movement}'s surface-only waterline clamp so diving works reliably.
 */
public class MovementSwim extends Movement {

    private static final BetterBlockPos[] EMPTY = new BetterBlockPos[0];
    private static final double SQRT_2 = Math.sqrt(2.0);

    public MovementSwim(IBaritone baritone, BetterBlockPos src, BetterBlockPos dest) {
        super(baritone, src, dest, EMPTY);
    }

    @Override
    protected boolean managesOwnWaterPhysics() {
        return true;
    }

    @Override
    protected boolean suppressesInWallMining() {
        return true;
    }

    @Override
    protected boolean prepared(MovementState state) {
        return true;
    }

    @Override
    public double calculateCost(CalculationContext context) {
        return cost(context, src.x, src.y, src.z, dest.x, dest.y, dest.z);
    }

    @Override
    protected Set<BetterBlockPos> calculateValidPositions() {
        Set<BetterBlockPos> set = new HashSet<>();
        set.add(src);
        set.add(dest);
        int dx = dest.x - src.x;
        int dy = dest.y - src.y;
        int dz = dest.z - src.z;
        if (dy != 0 && (dx != 0 || dz != 0)) {
            set.add(new BetterBlockPos(src.x, dest.y, src.z));
            set.add(new BetterBlockPos(dest.x, src.y, dest.z));
        }
        return set;
    }

    public static double cost(CalculationContext context, int x, int y, int z, int destX, int destY, int destZ) {
        if (!context.allowUnderwaterSwimming) {
            return COST_INF;
        }
        if (destY < context.minY || destY > context.maxY) {
            return COST_INF;
        }
        PrecomputedData pre = context.precomputedData;
        BlockState srcState = context.get(x, y, z);
        int fSrc = pre.flags(srcState);
        if ((fSrc & IS_SUBMERSIBLE_WATER_MASK) == 0) {
            return COST_INF;
        }

        int dx = destX - x;
        int dy = destY - y;
        int dz = destZ - z;

        BlockState destState = context.get(destX, destY, destZ);
        int fDest = pre.flags(destState);
        boolean destSubmersible = (fDest & IS_SUBMERSIBLE_WATER_MASK) != 0;
        boolean surfacing = false;

        if (destSubmersible) {
            // Cannot dive down against an upward bubble column jet
            if (dy < 0 && (((fSrc & IS_BUBBLE_COLUMN_UP_MASK) != 0) || ((fDest & IS_BUBBLE_COLUMN_UP_MASK) != 0))) {
                return COST_INF;
            }
            if (dy > 0 && (dx != 0 || dz != 0)) {
                BlockState srcUp = context.get(x, y + 1, z);
                int fSrcUp = pre.flags(srcUp);
                BlockState side = context.get(destX, y, destZ);
                int fSide = pre.flags(side);
                boolean upOk = (fSrcUp & IS_SUBMERSIBLE_WATER_MASK) != 0
                        || pre.canWalkThrough(context.bsi, x, y + 1, z, srcUp, fSrcUp, context.assumeWalkOnWater);
                boolean sideOk = (fSide & IS_SUBMERSIBLE_WATER_MASK) != 0
                        || pre.canWalkThrough(context.bsi, destX, y, destZ, side, fSide, context.assumeWalkOnWater);
                if (!upOk || !sideOk) {
                    return COST_INF;
                }
            } else if (dy < 0 && (dx != 0 || dz != 0)) {
                BlockState srcDown = context.get(x, y - 1, z);
                int fSrcDown = pre.flags(srcDown);
                BlockState side = context.get(destX, y, destZ);
                int fSide = pre.flags(side);
                if ((fSrcDown & IS_SUBMERSIBLE_WATER_MASK) == 0 || (fSide & IS_SUBMERSIBLE_WATER_MASK) == 0) {
                    return COST_INF;
                }
            }
        } else if (dy == 1) {
            // Surfacing out of water vertically or climbing out onto an adjacent shore ledge
            if ((fDest & AVOID_WALKING_INTO_MASK) != 0) {
                return COST_INF;
            }
            if (!pre.canWalkThrough(context.bsi, destX, destY, destZ, destState, fDest, context.assumeWalkOnWater)) {
                return COST_INF;
            }
            BlockState destUp = context.get(destX, destY + 1, destZ);
            int fDestUp = pre.flags(destUp);
            if ((fDestUp & AVOID_WALKING_INTO_MASK) != 0
                    || !pre.canWalkThrough(context.bsi, destX, destY + 1, destZ, destUp, fDestUp, context.assumeWalkOnWater)) {
                return COST_INF;
            }
            if (dx != 0 || dz != 0) {
                // Stepping out onto a solid ledge at (destX, y, destZ)
                BlockState srcUp = context.get(x, y + 1, z);
                int fSrcUp = pre.flags(srcUp);
                boolean srcUpOk = (fSrcUp & IS_SUBMERSIBLE_WATER_MASK) != 0
                        || pre.canWalkThrough(context.bsi, x, y + 1, z, srcUp, fSrcUp, context.assumeWalkOnWater);
                if (!srcUpOk) {
                    return COST_INF;
                }
                BlockState ledge = context.get(destX, y, destZ);
                int fLedge = pre.flags(ledge);
                if (!pre.canWalkOn(context.bsi, destX, y, destZ, ledge, fLedge, context.assumeWalkOnWater)) {
                    return COST_INF;
                }
            }
            surfacing = true;
        } else {
            return COST_INF;
        }

        double base = Math.min(context.waterWalkSpeed, context.swimOneBlockCost);
        double cost;
        if (dx == 0 && dz == 0) {
            cost = dy > 0
                    ? Math.max(JUMP_ONE_BLOCK_COST, base)
                    : Math.max(FALL_N_BLOCKS_COST[2] * 0.5 + 0.1, base);
        } else if (dy == 0) {
            cost = base;
        } else {
            cost = base * SQRT_2;
        }

        if (!surfacing && context.underwaterOxygenPenalty > 0.0) {
            BlockState destAbove = context.get(destX, destY + 1, destZ);
            int fDestAbove = pre.flags(destAbove);
            // Only breathable if the block directly above dest is non-liquid passable air
            if ((fDestAbove & IS_LIQUID_MASK) != 0
                    || !pre.canWalkThrough(context.bsi, destX, destY + 1, destZ, destAbove, fDestAbove, context.assumeWalkOnWater)) {
                cost += context.underwaterOxygenPenalty;
            }
        }
        return cost;
    }

    @Override
    public MovementState updateState(MovementState state) {
        super.updateState(state);
        if (state.getStatus() != MovementStatus.RUNNING) {
            return state;
        }

        Vec3 targetCenter = new Vec3(dest.x + 0.5, dest.y + (dest.y > src.y ? 0.5 : 0.35), dest.z + 0.5);
        double distSq = ctx.player().position().distanceToSqr(targetCenter);
        if (ctx.playerFeet().equals(dest) || (MovementHelper.isWater(ctx, dest) && distSq < 0.25)) {
            return state.setStatus(MovementStatus.SUCCESS);
        }
        if (!playerInValidPosition() && distSq > 4.0) {
            return state.setStatus(MovementStatus.UNREACHABLE);
        }

        // Oxygen safety: if air supply drops below margin while diving/staying submerged, surface/replan
        boolean hasBreathing = ctx.player().hasEffect(MobEffects.WATER_BREATHING)
                || ctx.player().hasEffect(MobEffects.CONDUIT_POWER);
        if (!hasBreathing && ctx.player().isUnderWater()
                && ctx.player().getAirSupply() < Baritone.settings().swimBreathMargin.value
                && dest.y <= src.y) {
            state.setInput(Input.JUMP, true);
            return state.setStatus(MovementStatus.UNREACHABLE);
        }

        Rotation aim = RotationUtils.calcRotationFromVec3d(ctx.playerHead(), targetCenter, ctx.playerRotations());
        state.setTarget(new MovementState.MovementTarget(aim, false));

        boolean inWater = ctx.player().isInWater() || MovementHelper.isWater(ctx, ctx.playerFeet());
        if (inWater) {
            if (Baritone.settings().allowSprint.value && ctx.player().getFoodData().getFoodLevel() > 6) {
                state.setInput(Input.SPRINT, true);
                ctx.player().setSprinting(true);
            }
            state.setInput(Input.MOVE_FORWARD, true);

            if (dest.y > src.y) {
                BlockState destState = BlockStateInterface.get(ctx, dest);
                if (!MovementHelper.isWater(destState) || (dest.x == src.x && dest.z == src.z)) {
                    state.setInput(Input.JUMP, true);
                }
            } else if (dest.y < src.y && dest.x == src.x && dest.z == src.z) {
                state.setInput(Input.SNEAK, true);
            }
        } else {
            // Reached surface / dry ledge
            MovementHelper.moveTowards(ctx, state, dest);
            if (ctx.player().position().y < dest.y) {
                state.setInput(Input.JUMP, true);
            }
        }
        return state;
    }

    @Override
    public boolean safeToCancel(MovementState state) {
        return true;
    }
}
