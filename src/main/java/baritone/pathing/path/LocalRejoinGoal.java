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

package baritone.pathing.path;

import baritone.api.pathing.calc.IPath;
import baritone.api.pathing.goals.Goal;
import baritone.api.pathing.goals.GoalBlock;
import baritone.api.utils.BetterBlockPos;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;

import java.util.List;

/**
 * Bounded rejoin goal targeting a short window of downstream positions {@code [rejoinStart, rejoinEnd]}
 * on an existing {@link IPath} so a fast local A* search can detour around a newly appeared obstacle.
 */
public final class LocalRejoinGoal implements Goal {

    private static final int SERIALIZE_MIN_XZ = -(1 << 25);
    private static final int SERIALIZE_MAX_XZ = (1 << 25) - 1;
    private static final int SERIALIZE_MIN_Y = -(1 << 11);
    private static final int SERIALIZE_MAX_Y = (1 << 11) - 1;

    private final Long2IntOpenHashMap posToIndex;
    private final int[] xs;
    private final int[] ys;
    private final int[] zs;
    private final int[] indices;
    private final int count;
    private final boolean allSerializable;

    public LocalRejoinGoal(IPath path, int rejoinStart, int rejoinEnd) {
        List<BetterBlockPos> positions = path.positions();
        int maxIdx = positions.size() - 1;
        int start = Math.max(0, Math.min(rejoinStart, maxIdx));
        int end = Math.max(start, Math.min(rejoinEnd, maxIdx));
        int n = end - start + 1;

        this.xs = new int[n];
        this.ys = new int[n];
        this.zs = new int[n];
        this.indices = new int[n];
        this.count = n;
        this.posToIndex = new Long2IntOpenHashMap(n * 2);
        this.posToIndex.defaultReturnValue(-1);

        boolean serializable = true;
        for (int i = 0; i < n; i++) {
            int pathIdx = start + i;
            BetterBlockPos pos = positions.get(pathIdx);
            xs[i] = pos.x;
            ys[i] = pos.y;
            zs[i] = pos.z;
            indices[i] = pathIdx;
            if (inSerializeBounds(pos.x, pos.y, pos.z)) {
                // Later iterations correspond to higher path indices, preserving the highest matching index
                posToIndex.put(BetterBlockPos.serializeToLong(pos.x, pos.y, pos.z), pathIdx);
            } else {
                serializable = false;
            }
        }
        this.allSerializable = serializable;
    }

    private static boolean inSerializeBounds(int x, int y, int z) {
        return x >= SERIALIZE_MIN_XZ && x <= SERIALIZE_MAX_XZ
                && z >= SERIALIZE_MIN_XZ && z <= SERIALIZE_MAX_XZ
                && y >= SERIALIZE_MIN_Y && y <= SERIALIZE_MAX_Y;
    }

    @Override
    public boolean isInGoal(int x, int y, int z) {
        if (allSerializable) {
            return inSerializeBounds(x, y, z) && posToIndex.containsKey(BetterBlockPos.serializeToLong(x, y, z));
        }
        if (inSerializeBounds(x, y, z) && posToIndex.containsKey(BetterBlockPos.serializeToLong(x, y, z))) {
            return true;
        }
        for (int i = 0; i < count; i++) {
            if (xs[i] == x && ys[i] == y && zs[i] == z) {
                return true;
            }
        }
        return false;
    }

    @Override
    public double heuristic(int x, int y, int z) {
        double min = Double.MAX_VALUE;
        for (int i = 0; i < count; i++) {
            double h = GoalBlock.calculate(x - xs[i], y - ys[i], z - zs[i]);
            if (h < min) {
                min = h;
            }
        }
        return min;
    }

    /**
     * Returns the highest matched path index in {@code [rejoinStart, rejoinEnd]} for {@code pos},
     * or {@code -1} if {@code pos} is not in this rejoin window.
     */
    public int getRejoinIndex(BetterBlockPos pos) {
        if (pos == null) {
            return -1;
        }
        if (allSerializable) {
            if (!inSerializeBounds(pos.x, pos.y, pos.z)) {
                return -1;
            }
            return posToIndex.get(BetterBlockPos.serializeToLong(pos.x, pos.y, pos.z));
        }
        int best = -1;
        for (int i = 0; i < count; i++) {
            if (xs[i] == pos.x && ys[i] == pos.y && zs[i] == pos.z) {
                best = indices[i];
            }
        }
        return best;
    }

    public int targetCount() {
        return count;
    }
}
