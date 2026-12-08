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

import java.util.function.LongConsumer;

/**
 * Optional opt-in spatial metadata contract enabling {@link GoalComposite} to accelerate
 * {@link #heuristic(int, int, int)} via a 3D KD-tree and {@link #isInGoal(int, int, int)}
 * via a collision-free {@code LongOpenHashSet} or radius-pruned KD-tree lookup.
 * <p>
 * Any goal whose {@link #isSpatialIndexable()} returns {@code false} (or that does not implement
 * this interface) falls back cleanly to exact linear evaluation.
 */
public interface ISpatialGoal extends Goal {

    int spatialMinX();

    int spatialMaxX();

    int spatialMinY();

    int spatialMaxY();

    int spatialMinZ();

    int spatialMaxZ();

    /**
     * Additive constant lower-bound offset added on top of {@link GoalBlock#calculate(double, int, double)}
     * from the zero-distance core AABB (e.g., {@code y * 100.0} for {@code BuilderProcess.GoalPlace}).
     */
    default double spatialHeuristicBias() {
        return 0.0;
    }

    /**
     * @return {@code -1} for exact-point goals (indexed by {@link #forEachExactGoalPoint(LongConsumer)}),
     * or {@code rangeSq >= 0} for spherical radius goals such as {@link GoalNear}.
     */
    default int spatialMaxRadiusSq() {
        return -1;
    }

    /**
     * Upper-bound estimate of points emitted by {@link #forEachExactGoalPoint(LongConsumer)}.
     */
    default int exactGoalPointEstimate() {
        return 0;
    }

    /**
     * Emits {@link baritone.api.utils.BetterBlockPos#serializeToLong(int, int, int)} for every
     * block position satisfying {@link #isInGoal(int, int, int)}. Only invoked when {@link #spatialMaxRadiusSq()} &lt; 0.
     */
    default void forEachExactGoalPoint(LongConsumer serializedPosConsumer) {
    }

    /**
     * Must return {@code true} ONLY when the runtime class exactly conforms to this spatial contract
     * (e.g., {@code getClass() == GoalBlock.class}) so arbitrary subclasses overriding {@code heuristic}
     * or {@code isInGoal} are never mis-indexed.
     */
    boolean isSpatialIndexable();
}
