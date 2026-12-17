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
import com.google.common.collect.ImmutableSet;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import java.util.Optional;
import java.util.Set;

import static baritone.pathing.precompute.PrecomputedData.*;

/**
 * 1-block-tall land crawling movement (MC 26.3 {@code Pose.SWIMMING} 0.6x0.6 hitbox).
 * Supported when already forced under a 1-block ceiling, exiting water into a 1-block passage,
 * or flipping a hand-openable trapdoor at {@code src}/{@code src.above()} closed onto the player.
 */
public class MovementCrawl extends Movement {

    private static final BetterBlockPos[] EMPTY = new BetterBlockPos[0];

    public MovementCrawl(IBaritone baritone, BetterBlockPos src, BetterBlockPos dest) {
        super(baritone, src, dest, EMPTY);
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
        return cost(context, src.x, src.y, src.z, dest.x, dest.z);
    }

    @Override
    protected Set<BetterBlockPos> calculateValidPositions() {
        return ImmutableSet.of(src, dest);
    }

    public static double cost(CalculationContext context, int x, int y, int z, int destX, int destZ) {
        if (!context.allowCrawling) {
            return COST_INF;
        }
        PrecomputedData pre = context.precomputedData;
        BlockState destHead = context.get(destX, y + 1, destZ);
        int fDestHead = pre.flags(destHead);
        // Only engage crawl when a normal 2-block-tall traverse cannot pass destHead
        if (pre.canWalkThrough(context.bsi, destX, y + 1, destZ, destHead, fDestHead, context.assumeWalkOnWater)) {
            return COST_INF;
        }
        BlockState destFeet = context.get(destX, y, destZ);
        int fDestFeet = pre.flags(destFeet);
        if ((fDestFeet & (AVOID_WALKING_INTO_MASK | IS_LIQUID_MASK)) != 0
                || !pre.canWalkThrough(context.bsi, destX, y, destZ, destFeet, fDestFeet, context.assumeWalkOnWater)) {
            return COST_INF;
        }
        BlockState destDown = context.get(destX, y - 1, destZ);
        int fDestDown = pre.flags(destDown);
        if ((fDestDown & IS_CLIMBABLE_MASK) != 0
                || !pre.canWalkOn(context.bsi, destX, y - 1, destZ, destDown, fDestDown, context.assumeWalkOnWater)) {
            return COST_INF;
        }
        BlockState srcDown = context.get(x, y - 1, z);
        if ((pre.flags(srcDown) & IS_CLIMBABLE_MASK) != 0) {
            return COST_INF;
        }

        BlockState srcHead = context.get(x, y + 1, z);
        int fSrcHead = pre.flags(srcHead);
        BlockState srcFeet = context.get(x, y, z);
        int fSrcFeet = pre.flags(srcFeet);

        double entryExtra;
        if (!pre.canWalkThrough(context.bsi, x, y + 1, z, srcHead, fSrcHead, context.assumeWalkOnWater)) {
            // Already under a 1-block ceiling (continuing in crawl pose)
            entryExtra = 0.0;
        } else if ((fSrcFeet & IS_WATER_MASK) != 0) {
            // Sprint-swim out of water into the 1-block passage
            entryExtra = 1.0;
        } else if (context.allowTrapdoors
                && (((fSrcHead & IS_HAND_OPENABLE_TRAPDOOR_MASK) != 0 && srcHead.getValue(TrapDoorBlock.OPEN))
                || ((fSrcFeet & IS_HAND_OPENABLE_TRAPDOOR_MASK) != 0
                        && srcFeet.getValue(TrapDoorBlock.OPEN)
                        && srcFeet.getValue(TrapDoorBlock.HALF) == net.minecraft.world.level.block.state.properties.Half.TOP))) {
            // Toggle hand-openable trapdoor closed to force Pose.SWIMMING (a bottom-half trapdoor at feet lies on the floor)
            entryExtra = 2.0;
        } else {
            return COST_INF;
        }

        return context.crawlOneBlockCost + entryExtra;
    }

    @Override
    public MovementState updateState(MovementState state) {
        super.updateState(state);
        if (state.getStatus() != MovementStatus.RUNNING) {
            return state;
        }
        if (ctx.playerFeet().equals(dest)) {
            return state.setStatus(MovementStatus.SUCCESS);
        }
        if (!playerInValidPosition()) {
            return state.setStatus(MovementStatus.UNREACHABLE);
        }

        boolean crawling = ctx.player().getPose() == Pose.SWIMMING || ctx.player().isVisuallyCrawling();
        if (crawling) {
            MovementHelper.moveTowards(ctx, state, dest);
            return state;
        }

        // Entering crawl from water: sprint-swim straight into the 1-block opening
        if (MovementHelper.isWater(ctx, src)) {
            Vec3 target = new Vec3(dest.x + 0.5, dest.y + 0.3, dest.z + 0.5);
            Rotation aim = RotationUtils.calcRotationFromVec3d(ctx.playerHead(), target, ctx.playerRotations());
            state.setTarget(new MovementState.MovementTarget(aim, false))
                    .setInput(Input.MOVE_FORWARD, true)
                    .setInput(Input.SPRINT, true);
            return state;
        }

        // Entering crawl via hand-openable trapdoor at src or src.above(): center in src, then close trapdoor
        if (Baritone.settings().allowTrapdoors.value) {
            BetterBlockPos trapPos = null;
            BlockState headState = BlockStateInterface.get(ctx, src.above());
            BlockState feetState = BlockStateInterface.get(ctx, src);
            if (MovementHelper.isHandOpenableTrapdoor(headState.getBlock()) && headState.getValue(TrapDoorBlock.OPEN)) {
                trapPos = src.above();
            } else if (MovementHelper.isHandOpenableTrapdoor(feetState.getBlock()) && feetState.getValue(TrapDoorBlock.OPEN)) {
                trapPos = src;
            }
            if (trapPos != null) {
                double dx = Math.abs(ctx.player().position().x - (src.x + 0.5));
                double dz = Math.abs(ctx.player().position().z - (src.z + 0.5));
                if (dx > 0.2 || dz > 0.2) {
                    MovementHelper.moveTowards(ctx, state, src);
                    return state;
                }
                Optional<Rotation> rot = RotationUtils.reachable(ctx, trapPos);
                if (rot.isPresent()) {
                    state.setTarget(new MovementState.MovementTarget(rot.get(), true))
                            .setInput(Input.CLICK_RIGHT, true);
                    return state;
                }
            }
        }

        MovementHelper.moveTowards(ctx, state, dest);
        return state;
    }

    @Override
    public boolean safeToCancel(MovementState state) {
        return true;
    }
}
