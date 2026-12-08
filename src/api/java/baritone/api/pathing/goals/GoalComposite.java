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
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * A composite of many goals, any one of which satisfies the composite.
 * For example, a GoalComposite of block goals for every oak log in loaded chunks
 * would result in it pathing to the easiest oak log to get to.
 * <p>
 * When constructed with 16 or more sub-goals, builds an internal spatial KD-tree and
 * collision-free {@link LongOpenHashSet} index for indexable sub-goals while returning
 * bit-for-bit identical results to a linear scan.
 *
 * @author avecowa
 */
public class GoalComposite implements Goal {

    private static final int SPATIAL_THRESHOLD = 16;
    private static final int LEAF_SIZE = 8;
    private static final int MAX_EXACT_POINTS = 100_000;

    // Exact signed bounds of BetterBlockPos.serializeToLong (26 bits X, 12 bits Y, 26 bits Z)
    private static final int SERIALIZE_MIN_XZ = -(1 << 25);
    private static final int SERIALIZE_MAX_XZ = (1 << 25) - 1;
    private static final int SERIALIZE_MIN_Y = -(1 << 11);
    private static final int SERIALIZE_MAX_Y = (1 << 11) - 1;
    // Margin for GoalGetToBlock offsets (+/-1 X/Z, +1/-2 Y)
    private static final int SAFE_GOAL_MIN_XZ = SERIALIZE_MIN_XZ + 2;
    private static final int SAFE_GOAL_MAX_XZ = SERIALIZE_MAX_XZ - 2;
    private static final int SAFE_GOAL_MIN_Y = SERIALIZE_MIN_Y + 2;
    private static final int SAFE_GOAL_MAX_Y = SERIALIZE_MAX_Y - 2;

    /**
     * An array of goals that any one of must be satisfied
     */
    private final Goal[] goals;

    private final SpatialIndex spatialIndex;

    public GoalComposite(Goal... goals) {
        this.goals = goals;
        this.spatialIndex = goals.length >= SPATIAL_THRESHOLD ? SpatialIndex.build(goals) : null;
    }

    @Override
    public boolean isInGoal(int x, int y, int z) {
        if (spatialIndex != null) {
            return spatialIndex.isInGoal(x, y, z);
        }
        for (Goal goal : goals) {
            if (goal.isInGoal(x, y, z)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public double heuristic(int x, int y, int z) {
        if (spatialIndex != null) {
            return spatialIndex.heuristic(x, y, z);
        }
        double min = Double.MAX_VALUE;
        for (Goal g : goals) {
            // TODO technically this isn't admissible...?
            min = Math.min(min, g.heuristic(x, y, z)); // whichever is closest
        }
        return min;
    }

    @Override
    public double heuristic() {
        double min = Double.MAX_VALUE;
        for (Goal g : goals) {
            // just take the highest value that is guaranteed to be inside the goal
            min = Math.min(min, g.heuristic());
        }
        return min;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (o == null || getClass() != o.getClass()) {
            return false;
        }

        GoalComposite goal = (GoalComposite) o;
        return Arrays.equals(goals, goal.goals);
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(goals);
    }

    @Override
    public String toString() {
        return "GoalComposite" + Arrays.toString(goals);
    }

    public Goal[] goals() {
        return goals;
    }

    private static final class SpatialIndex {
        private final KdTree3D kd3D;
        private final LongOpenHashSet exactPoints3D;
        private final boolean hasRadius3D;
        private final Goal[] fallbackInGoal3D;

        private final KdTree2D kd2D;
        private final LongOpenHashSet exactPoints2D;

        private final Goal[] unindexedGoals;

        private SpatialIndex(
                KdTree3D kd3D,
                LongOpenHashSet exactPoints3D,
                boolean hasRadius3D,
                Goal[] fallbackInGoal3D,
                KdTree2D kd2D,
                LongOpenHashSet exactPoints2D,
                Goal[] unindexedGoals
        ) {
            this.kd3D = kd3D;
            this.exactPoints3D = exactPoints3D;
            this.hasRadius3D = hasRadius3D;
            this.fallbackInGoal3D = fallbackInGoal3D;
            this.kd2D = kd2D;
            this.exactPoints2D = exactPoints2D;
            this.unindexedGoals = unindexedGoals;
        }

        static SpatialIndex build(Goal[] goals) {
            List<ISpatialGoal> spatial3D = new ArrayList<>();
            List<GoalXZ> spatial2D = new ArrayList<>();
            List<Goal> unindexed = new ArrayList<>();

            for (Goal g : goals) {
                if (g instanceof ISpatialGoal sg && sg.isSpatialIndexable()) {
                    spatial3D.add(sg);
                } else if (g != null && g.getClass() == GoalXZ.class) {
                    spatial2D.add((GoalXZ) g);
                } else {
                    unindexed.add(g);
                }
            }

            if (spatial3D.isEmpty() && spatial2D.isEmpty()) {
                return null;
            }

            KdTree3D kd3D = null;
            LongOpenHashSet exact3D = null;
            boolean hasRadius3D = false;
            List<Goal> fallback3D = new ArrayList<>();

            if (!spatial3D.isEmpty()) {
                ISpatialGoal[] arr3D = spatial3D.toArray(new ISpatialGoal[0]);
                kd3D = KdTree3D.build(arr3D);

                int exactEstimateSum = 0;
                for (ISpatialGoal sg : arr3D) {
                    if (sg.spatialMaxRadiusSq() >= 0) {
                        hasRadius3D = true;
                        continue;
                    }
                    int est = sg.exactGoalPointEstimate();
                    if (est > 0
                            && exactEstimateSum + est <= MAX_EXACT_POINTS
                            && sg.spatialMinX() >= SAFE_GOAL_MIN_XZ && sg.spatialMaxX() <= SAFE_GOAL_MAX_XZ
                            && sg.spatialMinZ() >= SAFE_GOAL_MIN_XZ && sg.spatialMaxZ() <= SAFE_GOAL_MAX_XZ
                            && sg.spatialMinY() >= SAFE_GOAL_MIN_Y && sg.spatialMaxY() <= SAFE_GOAL_MAX_Y) {
                        if (exact3D == null) {
                            exact3D = new LongOpenHashSet(Math.min(MAX_EXACT_POINTS, arr3D.length * 2));
                        }
                        sg.forEachExactGoalPoint(exact3D::add);
                        exactEstimateSum += est;
                    } else {
                        fallback3D.add(sg);
                    }
                }
            }

            KdTree2D kd2D = null;
            LongOpenHashSet exact2D = null;
            if (!spatial2D.isEmpty()) {
                GoalXZ[] arr2D = spatial2D.toArray(new GoalXZ[0]);
                kd2D = KdTree2D.build(arr2D);
                exact2D = new LongOpenHashSet(arr2D.length);
                for (GoalXZ gz : arr2D) {
                    exact2D.add(packXZ(gz.getX(), gz.getZ()));
                }
            }

            return new SpatialIndex(
                    kd3D,
                    exact3D,
                    hasRadius3D,
                    fallback3D.toArray(new Goal[0]),
                    kd2D,
                    exact2D,
                    unindexed.toArray(new Goal[0])
            );
        }

        boolean isInGoal(int x, int y, int z) {
            if (exactPoints3D != null
                    && x >= SERIALIZE_MIN_XZ && x <= SERIALIZE_MAX_XZ
                    && z >= SERIALIZE_MIN_XZ && z <= SERIALIZE_MAX_XZ
                    && y >= SERIALIZE_MIN_Y && y <= SERIALIZE_MAX_Y) {
                if (exactPoints3D.contains(BetterBlockPos.serializeToLong(x, y, z))) {
                    return true;
                }
            }
            if (exactPoints2D != null && exactPoints2D.contains(packXZ(x, z))) {
                return true;
            }
            if (hasRadius3D && kd3D.isInGoalRadius(x, y, z)) {
                return true;
            }
            for (Goal g : fallbackInGoal3D) {
                if (g.isInGoal(x, y, z)) {
                    return true;
                }
            }
            for (Goal g : unindexedGoals) {
                if (g.isInGoal(x, y, z)) {
                    return true;
                }
            }
            return false;
        }

        double heuristic(int x, int y, int z) {
            double min = Double.MAX_VALUE;
            for (Goal g : unindexedGoals) {
                min = Math.min(min, g.heuristic(x, y, z));
            }
            if (kd3D != null) {
                min = kd3D.heuristic(x, y, z, min);
            }
            if (kd2D != null) {
                min = kd2D.heuristic(x, z, min);
            }
            return min;
        }

        private static long packXZ(int x, int z) {
            return (((long) x) << 32) | (z & 0xFFFFFFFFL);
        }
    }

    private static final class KdTree3D {
        private final ISpatialGoal[] items;
        private final int[] minX, maxX, minY, maxY, minZ, maxZ;
        private final double[] minBias;
        private final int[] maxRadiusSq;
        // If left[n] < 0, leaf covering items[~left[n] .. right[n] - 1]; else internal node children
        private final int[] left, right;
        private int nodeCount;

        private KdTree3D(ISpatialGoal[] items, int maxNodes) {
            this.items = items;
            this.minX = new int[maxNodes];
            this.maxX = new int[maxNodes];
            this.minY = new int[maxNodes];
            this.maxY = new int[maxNodes];
            this.minZ = new int[maxNodes];
            this.maxZ = new int[maxNodes];
            this.minBias = new double[maxNodes];
            this.maxRadiusSq = new int[maxNodes];
            this.left = new int[maxNodes];
            this.right = new int[maxNodes];
        }

        static KdTree3D build(ISpatialGoal[] items) {
            int maxNodes = Math.max(1, 2 * ((items.length + LEAF_SIZE - 1) / LEAF_SIZE) + 16);
            // Safe upper bound even for uneven splits
            maxNodes = Math.max(maxNodes, items.length * 2 + 1);
            KdTree3D tree = new KdTree3D(items, maxNodes);
            tree.buildNode(0, items.length);
            return tree;
        }

        private int buildNode(int start, int end) {
            int node = nodeCount++;
            int loX = Integer.MAX_VALUE, hiX = Integer.MIN_VALUE;
            int loY = Integer.MAX_VALUE, hiY = Integer.MIN_VALUE;
            int loZ = Integer.MAX_VALUE, hiZ = Integer.MIN_VALUE;
            double loBias = Double.POSITIVE_INFINITY;
            int hiRadSq = -1;

            for (int i = start; i < end; i++) {
                ISpatialGoal g = items[i];
                if (g.spatialMinX() < loX) loX = g.spatialMinX();
                if (g.spatialMaxX() > hiX) hiX = g.spatialMaxX();
                if (g.spatialMinY() < loY) loY = g.spatialMinY();
                if (g.spatialMaxY() > hiY) hiY = g.spatialMaxY();
                if (g.spatialMinZ() < loZ) loZ = g.spatialMinZ();
                if (g.spatialMaxZ() > hiZ) hiZ = g.spatialMaxZ();
                double b = g.spatialHeuristicBias();
                if (b < loBias) loBias = b;
                int r = g.spatialMaxRadiusSq();
                if (r > hiRadSq) hiRadSq = r;
            }

            minX[node] = loX;
            maxX[node] = hiX;
            minY[node] = loY;
            maxY[node] = hiY;
            minZ[node] = loZ;
            maxZ[node] = hiZ;
            minBias[node] = loBias;
            maxRadiusSq[node] = hiRadSq;

            if (end - start <= LEAF_SIZE) {
                left[node] = ~start;
                right[node] = end;
                return node;
            }

            long spanX = (long) hiX - loX;
            long spanY = (long) hiY - loY;
            long spanZ = (long) hiZ - loZ;
            if (spanX == 0 && spanY == 0 && spanZ == 0) {
                left[node] = ~start;
                right[node] = end;
                return node;
            }

            int axis;
            if (spanX >= spanY && spanX >= spanZ) {
                axis = 0;
            } else if (spanZ >= spanY) {
                axis = 2;
            } else {
                axis = 1;
            }

            int mid = (start + end) >>> 1;
            nthElement(items, start, end, mid, axis);

            int leftChild = buildNode(start, mid);
            int rightChild = buildNode(mid, end);
            left[node] = leftChild;
            right[node] = rightChild;
            return node;
        }

        double heuristic(int x, int y, int z, double best) {
            if (lowerBound(0, x, y, z) >= best) {
                return best;
            }
            return searchHeuristic(0, x, y, z, best);
        }

        private double searchHeuristic(int node, int x, int y, int z, double best) {
            int l = left[node];
            if (l < 0) {
                int start = ~l;
                int end = right[node];
                for (int i = start; i < end; i++) {
                    double h = items[i].heuristic(x, y, z);
                    if (h < best) {
                        best = h;
                    }
                }
                return best;
            }
            int r = right[node];
            double lbL = lowerBound(l, x, y, z);
            double lbR = lowerBound(r, x, y, z);
            if (lbL <= lbR) {
                if (lbL < best) {
                    best = searchHeuristic(l, x, y, z, best);
                }
                if (lbR < best) {
                    best = searchHeuristic(r, x, y, z, best);
                }
            } else {
                if (lbR < best) {
                    best = searchHeuristic(r, x, y, z, best);
                }
                if (lbL < best) {
                    best = searchHeuristic(l, x, y, z, best);
                }
            }
            return best;
        }

        private double lowerBound(int node, int x, int y, int z) {
            int dx = x < minX[node] ? minX[node] - x : (x > maxX[node] ? x - maxX[node] : 0);
            int dz = z < minZ[node] ? minZ[node] - z : (z > maxZ[node] ? z - maxZ[node] : 0);
            // Signed dy so GoalYLevel.calculate uses exact ascending cost (y < minY) vs descending cost (y > maxY)
            int dy = y < minY[node] ? y - minY[node] : (y > maxY[node] ? y - maxY[node] : 0);
            return minBias[node] + GoalBlock.calculate(dx, dy, dz);
        }

        boolean isInGoalRadius(int x, int y, int z) {
            return searchRadius(0, x, y, z);
        }

        private boolean searchRadius(int node, int x, int y, int z) {
            int maxRadSq = maxRadiusSq[node];
            if (maxRadSq < 0) {
                return false;
            }
            long dx = x < minX[node] ? (long) minX[node] - x : (x > maxX[node] ? (long) x - maxX[node] : 0L);
            long dy = y < minY[node] ? (long) minY[node] - y : (y > maxY[node] ? (long) y - maxY[node] : 0L);
            long dz = z < minZ[node] ? (long) minZ[node] - z : (z > maxZ[node] ? (long) z - maxZ[node] : 0L);
            if (dx * dx + dy * dy + dz * dz > maxRadSq) {
                return false;
            }
            int l = left[node];
            if (l < 0) {
                int start = ~l;
                int end = right[node];
                for (int i = start; i < end; i++) {
                    ISpatialGoal g = items[i];
                    if (g.spatialMaxRadiusSq() >= 0 && g.isInGoal(x, y, z)) {
                        return true;
                    }
                }
                return false;
            }
            return searchRadius(l, x, y, z) || searchRadius(right[node], x, y, z);
        }

        private static int coord3D(ISpatialGoal g, int axis) {
            return switch (axis) {
                case 0 -> g.spatialMinX();
                case 1 -> g.spatialMinY();
                default -> g.spatialMinZ();
            };
        }

        private static void nthElement(ISpatialGoal[] arr, int left, int rightExclusive, int k, int axis) {
            int lo = left;
            int hi = rightExclusive - 1;
            while (lo < hi) {
                int pivotIdx = (lo + hi) >>> 1;
                int pivotVal = coord3D(arr[pivotIdx], axis);
                int i = lo;
                int j = hi;
                while (i <= j) {
                    while (coord3D(arr[i], axis) < pivotVal) i++;
                    while (coord3D(arr[j], axis) > pivotVal) j--;
                    if (i <= j) {
                        ISpatialGoal tmp = arr[i];
                        arr[i] = arr[j];
                        arr[j] = tmp;
                        i++;
                        j--;
                    }
                }
                if (k <= j) {
                    hi = j;
                } else if (k >= i) {
                    lo = i;
                } else {
                    break;
                }
            }
        }
    }

    private static final class KdTree2D {
        private final GoalXZ[] items;
        private final int[] minX, maxX, minZ, maxZ;
        private final int[] left, right;
        private int nodeCount;

        private KdTree2D(GoalXZ[] items, int maxNodes) {
            this.items = items;
            this.minX = new int[maxNodes];
            this.maxX = new int[maxNodes];
            this.minZ = new int[maxNodes];
            this.maxZ = new int[maxNodes];
            this.left = new int[maxNodes];
            this.right = new int[maxNodes];
        }

        static KdTree2D build(GoalXZ[] items) {
            KdTree2D tree = new KdTree2D(items, items.length * 2 + 1);
            tree.buildNode(0, items.length);
            return tree;
        }

        private int buildNode(int start, int end) {
            int node = nodeCount++;
            int loX = Integer.MAX_VALUE, hiX = Integer.MIN_VALUE;
            int loZ = Integer.MAX_VALUE, hiZ = Integer.MIN_VALUE;
            for (int i = start; i < end; i++) {
                GoalXZ g = items[i];
                int gx = g.getX();
                int gz = g.getZ();
                if (gx < loX) loX = gx;
                if (gx > hiX) hiX = gx;
                if (gz < loZ) loZ = gz;
                if (gz > hiZ) hiZ = gz;
            }
            minX[node] = loX;
            maxX[node] = hiX;
            minZ[node] = loZ;
            maxZ[node] = hiZ;

            if (end - start <= LEAF_SIZE) {
                left[node] = ~start;
                right[node] = end;
                return node;
            }
            long spanX = (long) hiX - loX;
            long spanZ = (long) hiZ - loZ;
            if (spanX == 0 && spanZ == 0) {
                left[node] = ~start;
                right[node] = end;
                return node;
            }

            boolean splitX = spanX >= spanZ;
            int mid = (start + end) >>> 1;
            nthElement(items, start, end, mid, splitX);

            left[node] = buildNode(start, mid);
            right[node] = buildNode(mid, end);
            return node;
        }

        double heuristic(int x, int z, double best) {
            if (lowerBound(0, x, z) >= best) {
                return best;
            }
            return searchHeuristic(0, x, z, best);
        }

        private double searchHeuristic(int node, int x, int z, double best) {
            int l = left[node];
            if (l < 0) {
                int start = ~l;
                int end = right[node];
                for (int i = start; i < end; i++) {
                    double h = items[i].heuristic(x, 0, z);
                    if (h < best) {
                        best = h;
                    }
                }
                return best;
            }
            int r = right[node];
            double lbL = lowerBound(l, x, z);
            double lbR = lowerBound(r, x, z);
            if (lbL <= lbR) {
                if (lbL < best) {
                    best = searchHeuristic(l, x, z, best);
                }
                if (lbR < best) {
                    best = searchHeuristic(r, x, z, best);
                }
            } else {
                if (lbR < best) {
                    best = searchHeuristic(r, x, z, best);
                }
                if (lbL < best) {
                    best = searchHeuristic(l, x, z, best);
                }
            }
            return best;
        }

        private double lowerBound(int node, int x, int z) {
            int dx = x < minX[node] ? minX[node] - x : (x > maxX[node] ? x - maxX[node] : 0);
            int dz = z < minZ[node] ? minZ[node] - z : (z > maxZ[node] ? z - maxZ[node] : 0);
            return GoalXZ.calculate(dx, dz);
        }

        private static void nthElement(GoalXZ[] arr, int left, int rightExclusive, int k, boolean splitX) {
            int lo = left;
            int hi = rightExclusive - 1;
            while (lo < hi) {
                int pivotIdx = (lo + hi) >>> 1;
                int pivotVal = splitX ? arr[pivotIdx].getX() : arr[pivotIdx].getZ();
                int i = lo;
                int j = hi;
                while (i <= j) {
                    while ((splitX ? arr[i].getX() : arr[i].getZ()) < pivotVal) i++;
                    while ((splitX ? arr[j].getX() : arr[j].getZ()) > pivotVal) j--;
                    if (i <= j) {
                        GoalXZ tmp = arr[i];
                        arr[i] = arr[j];
                        arr[j] = tmp;
                        i++;
                        j--;
                    }
                }
                if (k <= j) {
                    hi = j;
                } else if (k >= i) {
                    lo = i;
                } else {
                    break;
                }
            }
        }
    }
}
