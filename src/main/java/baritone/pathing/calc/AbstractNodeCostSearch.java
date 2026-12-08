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

package baritone.pathing.calc;

import baritone.Baritone;
import baritone.api.pathing.calc.IPath;
import baritone.api.pathing.calc.IPathFinder;
import baritone.api.pathing.goals.Goal;
import baritone.api.utils.BetterBlockPos;
import baritone.api.utils.Helper;
import baritone.api.utils.PathCalculationResult;
import baritone.pathing.movement.CalculationContext;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicIntegerArray;

/**
 * Any pathfinding algorithm that keeps track of nodes recursively by their cost (e.g. A*, ARA*, dijkstra)
 *
 * @author leijurv
 */
public abstract class AbstractNodeCostSearch implements IPathFinder, Helper {

    protected final BetterBlockPos realStart;
    protected final int startX;
    protected final int startY;
    protected final int startZ;

    protected final Goal goal;

    private final CalculationContext context;

    protected final NodeArena arena;

    protected volatile int startNodeId = -1;

    protected volatile int mostRecentNodeId = -1;

    protected volatile int numNodesCreated = 0;

    protected final AtomicIntegerArray bestSoFarIds = new AtomicIntegerArray(COEFFICIENTS.length);

    protected SearchCachePool.SearchBuffers searchBuffers;

    private volatile boolean isFinished;

    protected volatile boolean cancelRequested;

    /**
     * This is really complicated and hard to explain. I wrote a comment in the old version of MineBot but it was so
     * long it was easier as a Google Doc (because I could insert charts).
     *
     * @see <a href="https://docs.google.com/document/d/1WVHHXKXFdCR1Oz__KtK8sFqyvSwJN_H4lftkHFgmzlc/edit">here</a>
     */
    protected static final double[] COEFFICIENTS = {1.5, 2, 2.5, 3, 4, 5, 10};

    // 1 / COEFFICIENTS. dividing seven times per node is for people who want slow code
    protected static final double[] INVERSE_COEFFICIENTS = new double[COEFFICIENTS.length];

    static {
        for (int i = 0; i < COEFFICIENTS.length; i++) {
            INVERSE_COEFFICIENTS[i] = 1 / COEFFICIENTS[i];
        }
    }

    /**
     * If a path goes less than 5 blocks and doesn't make it to its goal, it's not worth considering.
     */
    protected static final double MIN_DIST_PATH = 5;

    /**
     * there are floating point errors caused by random combinations of traverse and diagonal over a flat area
     * that means that sometimes there's a cost improvement of like 10 ^ -16
     * it's not worth the time to update the costs, decrease-key the heap, potentially repropagate, etc
     * <p>
     * who cares about a hundredth of a tick? that's half a millisecond for crying out loud!
     */
    protected static final double MIN_IMPROVEMENT = 0.01;

    AbstractNodeCostSearch(BetterBlockPos realStart, int startX, int startY, int startZ, Goal goal, CalculationContext context) {
        this(realStart, startX, startY, startZ, goal, context, false);
    }

    AbstractNodeCostSearch(BetterBlockPos realStart, int startX, int startY, int startZ, Goal goal, CalculationContext context, boolean isFavoring) {
        this.realStart = realStart;
        this.startX = startX;
        this.startY = startY;
        this.startZ = startZ;
        this.goal = goal;
        this.context = context;
        this.arena = new NodeArena(
                Baritone.settings().pathingMapDefaultSize.value,
                Baritone.settings().pathingMapLoadFactor.value,
                isFavoring
        );
        for (int i = 0; i < COEFFICIENTS.length; i++) {
            this.bestSoFarIds.set(i, -1);
        }
    }

    public void cancel() {
        cancelRequested = true;
    }

    @Override
    public synchronized PathCalculationResult calculate(long primaryTimeout, long failureTimeout) {
        if (isFinished) {
            throw new IllegalStateException("Path finder cannot be reused!");
        }
        cancelRequested = false;
        SearchCachePool.SearchBuffers buffers = SearchCachePool.acquire();
        this.searchBuffers = buffers;
        context.claimSearchCaches(buffers);
        try {
            IPath path = calculate0(primaryTimeout, failureTimeout).map(IPath::postProcess).orElse(null);
            if (cancelRequested) {
                return new PathCalculationResult(PathCalculationResult.Type.CANCELLATION);
            }
            if (path == null) {
                return new PathCalculationResult(PathCalculationResult.Type.FAILURE);
            }
            int previousLength = path.length();
            path = path.cutoffAtLoadedChunks(context.bsi);
            if (path.length() < previousLength) {
                Helper.HELPER.logDebug("Cutting off path at edge of loaded chunks");
                Helper.HELPER.logDebug("Length decreased by " + (previousLength - path.length()));
            } else {
                Helper.HELPER.logDebug("Path ends within loaded chunks");
            }
            previousLength = path.length();
            path = path.staticCutoff(goal);
            if (path.length() < previousLength) {
                Helper.HELPER.logDebug("Static cutoff " + previousLength + " to " + path.length());
            }
            if (goal.isInGoal(path.getDest())) {
                return new PathCalculationResult(PathCalculationResult.Type.SUCCESS_TO_GOAL, path);
            } else {
                return new PathCalculationResult(PathCalculationResult.Type.SUCCESS_SEGMENT, path);
            }
        } catch (Exception e) {
            Helper.HELPER.logDirect("Pathing exception: " + e);
            e.printStackTrace();
            return new PathCalculationResult(PathCalculationResult.Type.EXCEPTION);
        } finally {
            // this is run regardless of what exception may or may not be raised by calculate0
            isFinished = true;
            context.releaseSearchCaches();
            this.searchBuffers = null;
            SearchCachePool.release(buffers);
        }
    }

    protected abstract Optional<IPath> calculate0(long primaryTimeout, long failureTimeout);

    /**
     * Determines the distance squared from the specified node coordinates to the start node.
     */
    protected double getDistFromStartSq(int x, int y, int z) {
        int xDiff = x - startX;
        int yDiff = y - startY;
        int zDiff = z - startZ;
        return (double) xDiff * xDiff + (double) yDiff * yDiff + (double) zDiff * zDiff;
    }

    private double getDistFromStartSqSafe(int nodeId) {
        NodeArena.Slab slab = arena.slabForRead(nodeId);
        if (slab == null) {
            return 0.0;
        }
        int off = nodeId & NodeArena.SLAB_MASK;
        return getDistFromStartSq(slab.x[off], slab.y[off], slab.z[off]);
    }

    @Override
    public Optional<IPath> pathToMostRecentNodeConsidered() {
        int start = startNodeId;
        int recent = mostRecentNodeId;
        if (start < 0 || recent < 0) {
            return Optional.empty();
        }
        int maxSteps = Math.max(1024, numNodesCreated + 64);
        return Path.createSafe(realStart, arena, start, recent, 0, goal, context, maxSteps);
    }

    @Override
    public Optional<IPath> bestPathSoFar() {
        return bestSoFar(false, 0);
    }

    /**
     * Zero-allocation live query checking whether the current best path so far contains {@code (x, y, z)}.
     */
    public boolean bestPathContains(int x, int y, int z) {
        return bestPathContains(x, y, z, false, 0);
    }

    public boolean bestPathContains(BetterBlockPos pos) {
        return bestPathContains(pos.x, pos.y, pos.z, false, 0);
    }

    /**
     * Zero-allocation live query checking whether the current best path so far has at least {@code minLength}
     * positions and contains {@code pos} (optionally skipping index 0, matching {@code subList(1, size)}).
     */
    public boolean bestPathContains(BetterBlockPos pos, boolean skipFirst, int minLength) {
        return bestPathContains(pos.x, pos.y, pos.z, skipFirst, minLength);
    }

    public boolean bestPathContains(int x, int y, int z, boolean skipFirst, int minLength) {
        int start = startNodeId;
        if (start < 0) {
            return false;
        }
        int bestId = -1;
        for (int i = 0; i < COEFFICIENTS.length; i++) {
            int candidate = bestSoFarIds.get(i);
            if (candidate < 0) {
                continue;
            }
            if (getDistFromStartSqSafe(candidate) > MIN_DIST_PATH * MIN_DIST_PATH) {
                bestId = candidate;
                break;
            }
        }
        if (bestId < 0) {
            return false;
        }

        int maxSteps = Math.max(1024, numNodesCreated + 64);
        int current = bestId;
        int hare = bestId;
        int steps = 0;
        boolean matched = false;
        while (current != -1) {
            if (steps++ > maxSteps) {
                return false;
            }
            NodeArena.Slab curSlab = arena.slabForRead(current);
            if (curSlab == null) {
                return false;
            }
            int off = current & NodeArena.SLAB_MASK;
            int prev = curSlab.prevId[off];
            if (!matched && (!skipFirst || prev != -1)) {
                if (curSlab.x[off] == x && curSlab.y[off] == y && curSlab.z[off] == z) {
                    matched = true;
                }
            }
            current = prev;
            if (hare != -1) {
                NodeArena.Slab hareSlab = arena.slabForRead(hare);
                if (hareSlab == null) {
                    return false;
                }
                hare = hareSlab.prevId[hare & NodeArena.SLAB_MASK];
                if (hare != -1) {
                    hareSlab = arena.slabForRead(hare);
                    if (hareSlab == null) {
                        return false;
                    }
                    hare = hareSlab.prevId[hare & NodeArena.SLAB_MASK];
                }
                if (hare != -1 && hare == current) {
                    return false;
                }
            }
        }
        return matched && steps >= minLength;
    }

    protected Optional<IPath> bestSoFar(boolean logInfo, int numNodes) {
        int start = startNodeId;
        if (start < 0) {
            return Optional.empty();
        }
        double bestDist = 0;
        for (int i = 0; i < COEFFICIENTS.length; i++) {
            int bestId = bestSoFarIds.get(i);
            if (bestId < 0) {
                continue;
            }
            double dist = getDistFromStartSqSafe(bestId);
            if (dist > bestDist) {
                bestDist = dist;
            }
            if (dist > MIN_DIST_PATH * MIN_DIST_PATH) { // square the comparison since distFromStartSq is squared
                if (logInfo) {
                    if (COEFFICIENTS[i] >= 3) {
                        System.out.println("Warning: cost coefficient is greater than three! Probably means that");
                        System.out.println("the path I found is pretty terrible (like sneak-bridging for dozens of blocks)");
                        System.out.println("But I'm going to do it anyway, because yolo");
                    }
                    System.out.println("Path goes for " + Math.sqrt(dist) + " blocks");
                    logDebug("A* cost coefficient " + COEFFICIENTS[i]);
                    return Optional.of(Path.fromArena(realStart, arena, start, bestId, numNodes, goal, context));
                }
                int maxSteps = Math.max(1024, numNodesCreated + 64);
                return Path.createSafe(realStart, arena, start, bestId, numNodes, goal, context, maxSteps);
            }
        }
        // instead of returning bestSoFar[0], be less misleading
        // if it actually won't find any path, don't make them think it will by rendering a dark blue that will never actually happen
        if (logInfo) {
            logDebug("Even with a cost coefficient of " + COEFFICIENTS[COEFFICIENTS.length - 1] + ", I couldn't get more than " + Math.sqrt(bestDist) + " blocks");
            logDebug("No path found =(");
            logNotification("No path found =(", true);
        }
        return Optional.empty();
    }

    @Override
    public final boolean isFinished() {
        return isFinished;
    }

    @Override
    public final Goal getGoal() {
        return goal;
    }

    public BetterBlockPos getStart() {
        return new BetterBlockPos(startX, startY, startZ);
    }

    protected int mapSize() {
        return arena.size();
    }
}
