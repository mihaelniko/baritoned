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

package baritone.api.pathing.goals;

import baritone.api.utils.BetterBlockPos;
import baritone.api.utils.SettingsUtil;
import baritone.api.utils.interfaces.IGoalRenderPos;
import net.minecraft.core.BlockPos;

import java.util.function.LongConsumer;

/**
 * Don't get into the block, but get directly adjacent to it. Useful for chests.
 *
 * @author avecowa
 */
public class GoalGetToBlock implements Goal, IGoalRenderPos, ISpatialGoal {

    private static final int[][] CANDIDATE_OFFSETS = {
            {0, 0, 0}, {0, 0, 1}, {0, 0, -1}, {1, 0, 0}, {-1, 0, 0},
            {0, -1, 1}, {0, -1, -1}, {1, -1, 0}, {-1, -1, 0},
            {0, 1, 0}, {0, -1, 0}, {0, -2, 0}
    };

    public final int x;
    public final int y;
    public final int z;

    public GoalGetToBlock(BlockPos pos) {
        this.x = pos.getX();
        this.y = pos.getY();
        this.z = pos.getZ();
    }

    @Override
    public BlockPos getGoalPos() {
        return new BlockPos(x, y, z);
    }

    @Override
    public int spatialMinX() {
        return x;
    }

    @Override
    public int spatialMaxX() {
        return x;
    }

    @Override
    public int spatialMinY() {
        return y - 1;
    }

    @Override
    public int spatialMaxY() {
        return y;
    }

    @Override
    public int spatialMinZ() {
        return z;
    }

    @Override
    public int spatialMaxZ() {
        return z;
    }

    @Override
    public int exactGoalPointEstimate() {
        return CANDIDATE_OFFSETS.length;
    }

    @Override
    public void forEachExactGoalPoint(LongConsumer serializedPosConsumer) {
        for (int[] off : CANDIDATE_OFFSETS) {
            int px = x + off[0];
            int py = y + off[1];
            int pz = z + off[2];
            if (isInGoal(px, py, pz)) {
                serializedPosConsumer.accept(BetterBlockPos.serializeToLong(px, py, pz));
            }
        }
    }

    @Override
    public boolean isSpatialIndexable() {
        return getClass() == GoalGetToBlock.class;
    }

    @Override
    public boolean isInGoal(int x, int y, int z) {
        int xDiff = x - this.x;
        int yDiff = y - this.y;
        int zDiff = z - this.z;
        return Math.abs(xDiff) + Math.abs(yDiff < 0 ? yDiff + 1 : yDiff) + Math.abs(zDiff) <= 1;
    }

    @Override
    public double heuristic(int x, int y, int z) {
        int xDiff = x - this.x;
        int yDiff = y - this.y;
        int zDiff = z - this.z;
        return GoalBlock.calculate(xDiff, yDiff < 0 ? yDiff + 1 : yDiff, zDiff);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (o == null || getClass() != o.getClass()) {
            return false;
        }

        GoalGetToBlock goal = (GoalGetToBlock) o;
        return x == goal.x
                && y == goal.y
                && z == goal.z;
    }

    @Override
    public int hashCode() {
        return (int) BetterBlockPos.longHash(x, y, z) * -49639096;
    }

    @Override
    public String toString() {
        return String.format(
                "GoalGetToBlock{x=%s,y=%s,z=%s}",
                SettingsUtil.maybeCensor(x),
                SettingsUtil.maybeCensor(y),
                SettingsUtil.maybeCensor(z)
        );
    }
}
