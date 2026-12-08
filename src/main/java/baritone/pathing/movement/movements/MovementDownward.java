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
import baritone.api.utils.input.Input;
import baritone.pathing.movement.CalculationContext;
import baritone.pathing.movement.Movement;
import baritone.pathing.movement.MovementHelper;
import baritone.pathing.movement.MovementState;
import baritone.utils.BlockStateInterface;
import com.google.common.collect.ImmutableSet;
import java.util.Set;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.state.BlockState;

public class MovementDownward extends Movement {

    private int numTicks = 0;

    public MovementDownward(IBaritone baritone, BetterBlockPos start, BetterBlockPos end) {
        super(baritone, start, end, new BetterBlockPos[]{end});
    }

    @Override
    public void reset() {
        super.reset();
        numTicks = 0;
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
        if (!context.allowDownward) {
            return COST_INF;
        }
        BlockState down = context.get(x, y - 1, z);
        Block downBlock = down.getBlock();
        BlockState down2 = context.get(x, y - 2, z);
        if (context.allowBubbleColumns && MovementHelper.isDownwardBubbleColumn(down)) {
            if (MovementHelper.isDownwardBubbleColumn(down2) || MovementHelper.canWalkOn(context, x, y - 2, z, down2)) {
                return BUBBLE_COLUMN_DOWN_COST;
            }
            return COST_INF;
        }
        if (!MovementHelper.canWalkOn(context, x, y - 2, z, down2)) {
            return COST_INF;
        }
        if (MovementHelper.isClimbable(downBlock)) {
            return LADDER_DOWN_ONE_COST;
        }
        if (context.allowScaffolding && downBlock == Blocks.SCAFFOLDING) {
            return LADDER_DOWN_ONE_COST;
        }
        if (context.allowTrapdoors && MovementHelper.isHandOpenableTrapdoor(downBlock)) {
            if (!down.getValue(TrapDoorBlock.OPEN)) {
                return context.fallCost(1) + 2.0;
            }
            return MovementHelper.isTrapdoorUsableAsLadder(context.bsi, x, y - 1, z, down)
                    ? LADDER_DOWN_ONE_COST
                    : context.fallCost(1);
        }
        // we're standing on it, while it might be block falling, it'll be air by the time we get here in the movement
        double mine = MovementHelper.getMiningDurationTicks(context, x, y - 1, z, down, false);
        if (mine >= COST_INF) {
            return COST_INF;
        }
        return context.fallCost(1) + mine;
    }

    @Override
    protected boolean managesOwnWaterPhysics() {
        return Baritone.settings().allowBubbleColumns.value
                && MovementHelper.isDownwardBubbleColumn(BlockStateInterface.get(ctx, dest));
    }

    @Override
    protected boolean prepared(MovementState state) {
        BlockState down = BlockStateInterface.get(ctx, dest);
        if ((Baritone.settings().allowTrapdoors.value && MovementHelper.isHandOpenableTrapdoor(down.getBlock()))
                || (Baritone.settings().allowScaffolding.value && down.is(Blocks.SCAFFOLDING))
                || (Baritone.settings().allowBubbleColumns.value && MovementHelper.isDownwardBubbleColumn(down))) {
            return true;
        }
        return super.prepared(state);
    }

    @Override
    public MovementState updateState(MovementState state) {
        super.updateState(state);
        if (state.getStatus() != MovementStatus.RUNNING) {
            return state;
        }

        if (ctx.playerFeet().equals(dest)) {
            return state.setStatus(MovementStatus.SUCCESS);
        } else if (!playerInValidPosition()) {
            return state.setStatus(MovementStatus.UNREACHABLE);
        }

        if (!MovementHelper.openTrapdoors(ctx, state, dest) || !MovementHelper.openFenceGates(ctx, state, dest)) {
            return state;
        }

        BlockState destState = BlockStateInterface.get(ctx, dest);
        BlockState srcState = BlockStateInterface.get(ctx, src);
        boolean onScaffolding = Baritone.settings().allowScaffolding.value
                && (destState.is(Blocks.SCAFFOLDING) || srcState.is(Blocks.SCAFFOLDING));
        if (onScaffolding) {
            state.setInput(Input.SNEAK, true);
        }

        double diffX = ctx.player().position().x - (dest.getX() + 0.5);
        double diffZ = ctx.player().position().z - (dest.getZ() + 0.5);
        double ab = Math.sqrt(diffX * diffX + diffZ * diffZ);

        if (onScaffolding && ab < 0.25) {
            return state;
        }
        if (numTicks++ < 10 && ab < 0.2) {
            return state;
        }
        MovementHelper.moveTowards(ctx, state, positionsToBreak[0]);
        return state;
    }
}
