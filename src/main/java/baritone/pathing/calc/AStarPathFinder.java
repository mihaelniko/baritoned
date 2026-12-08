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
import baritone.api.pathing.goals.Goal;
import baritone.api.pathing.movement.ActionCosts;
import baritone.api.utils.BetterBlockPos;
import baritone.api.utils.SettingsUtil;
import baritone.pathing.calc.openset.Primitive4AryHeap;
import baritone.pathing.movement.CalculationContext;
import baritone.pathing.movement.Moves;
import baritone.utils.pathing.Favoring;

import java.util.Optional;

/**
 * The actual A* pathfinding backed by SoA {@link NodeArena}, {@link Primitive4AryHeap},
 * {@link SearchCachePool}, and flattened {@link MoveExpander}.
 *
 * @author leijurv
 */
public final class AStarPathFinder extends AbstractNodeCostSearch implements MoveExpander.EdgeConsumer {

    static final double TIE_EPS = 1e-9;
    private static final double STALE_EPS = 1e-12;
    private static final Moves[] ALL_MOVES = Moves.values();

    private final Favoring favoring;
    private final CalculationContext calcContext;
    private final boolean isFavoring;

    // how much the last calculate0 chewed through. written at the end because the loop likes its locals
    public int numNodesConsidered;
    public int numMovementsConsidered;

    // Per-expansion scratch fields accessed by accept() (single-threaded inside calculate0)
    private Primitive4AryHeap activeOpenSet;
    private double[] bestHeuristicSoFar;
    private double minimumImprovement;
    private int currentNodeId;
    private int currentX;
    private int currentY;
    private int currentZ;
    private double currentG;
    private boolean failing;

    public AStarPathFinder(BetterBlockPos realStart, int startX, int startY, int startZ, Goal goal, Favoring favoring, CalculationContext context) {
        super(realStart, startX, startY, startZ, goal, context, favoring != null && !favoring.isEmpty());
        this.favoring = favoring;
        this.calcContext = context;
        this.isFavoring = favoring != null && !favoring.isEmpty();
    }

    static double heapKey(double g, double h, double weight) {
        return (g + weight * h) + TIE_EPS * h;
    }

    @Override
    protected Optional<IPath> calculate0(long primaryTimeout, long failureTimeout) {
        SearchCachePool.SearchBuffers buf = this.searchBuffers;
        Primitive4AryHeap openSet = buf.openSet;
        openSet.clear();
        this.activeOpenSet = openSet;

        int startId = arena.getOrCreateNode(startX, startY, startZ, goal);
        arena.setG(startId, 0.0);
        double startH = arena.h(startId);
        startNodeId = startId;
        numNodesCreated = arena.size();

        openSet.insert(startId, heapKey(0.0, startH, 1.0));

        double[] bestH = new double[COEFFICIENTS.length];
        for (int i = 0; i < bestH.length; i++) {
            bestH[i] = startH;
            bestSoFarIds.set(i, startId);
        }
        this.bestHeuristicSoFar = bestH;

        long startTime = System.currentTimeMillis();
        boolean slowPath = Baritone.settings().slowPath.value;
        if (slowPath) {
            logDebug("slowPath is on, path timeout will be " + Baritone.settings().slowPathTimeoutMS.value + "ms instead of " + primaryTimeout + "ms");
        }
        long primaryTimeoutTime = startTime + (slowPath ? Baritone.settings().slowPathTimeoutMS.value : primaryTimeout);
        long failureTimeoutTime = startTime + (slowPath ? Baritone.settings().slowPathTimeoutMS.value : failureTimeout);

        this.failing = true;
        this.minimumImprovement = Baritone.settings().minimumImprovementRepropagation.value ? MIN_IMPROVEMENT : 0.0;

        int numNodes = 0;
        int numMoves = 0;
        int numEmptyChunk = 0;
        int timeCheckInterval = 1 << 6;
        int pathingMaxChunkBorderFetch = Baritone.settings().pathingMaxChunkBorderFetch.value;
        int searchIter = 1;

        while (!openSet.isEmpty() && numEmptyChunk < pathingMaxChunkBorderFetch && !cancelRequested) {
            if ((numNodes & (timeCheckInterval - 1)) == 0) {
                numNodesCreated = arena.size();
                long now = System.currentTimeMillis();
                if (now - failureTimeoutTime >= 0 || (!failing && now - primaryTimeoutTime >= 0)) {
                    break;
                }
            }
            if (slowPath) {
                try {
                    Thread.sleep(Baritone.settings().slowPathTimeDelayMS.value);
                } catch (InterruptedException ignored) {}
            }

            double poppedKey = openSet.peekMinKey();
            int curId = openSet.removeLowestNodeId();
            if (arena.isClosed(curId, searchIter)) {
                continue;
            }
            double curG = arena.g(curId);
            double curH = arena.h(curId);
            if (poppedKey > heapKey(curG, curH, 1.0) + STALE_EPS) {
                continue;
            }

            arena.setClosed(curId, searchIter);
            mostRecentNodeId = curId;
            numNodes++;

            int cx = arena.x(curId);
            int cy = arena.y(curId);
            int cz = arena.z(curId);

            if (goal.isInGoal(cx, cy, cz)) {
                numNodesCreated = arena.size();
                this.numNodesConsidered = numNodes;
                this.numMovementsConsidered = numMoves;
                logDebug("Took " + (System.currentTimeMillis() - startTime) + "ms, " + numMoves + " movements considered");
                return Optional.of(Path.fromArena(realStart, arena, startId, curId, numNodes, goal, calcContext));
            }

            this.currentNodeId = curId;
            this.currentX = cx;
            this.currentY = cy;
            this.currentZ = cz;
            this.currentG = curG;

            long stats = MoveExpander.expandNode(calcContext, buf, cx, cy, cz, this);
            numEmptyChunk += (int) (stats >>> 32);
            numMoves += (int) stats;
        }

        numNodesCreated = arena.size();
        this.numNodesConsidered = numNodes;
        this.numMovementsConsidered = numMoves;
        if (cancelRequested) {
            return Optional.empty();
        }
        System.out.println(numMoves + " movements considered");
        System.out.println("Open set size: " + openSet.size());
        System.out.println("PathNode map size: " + mapSize());
        System.out.println((int) (numNodes * 1.0 / ((System.currentTimeMillis() - startTime) / 1000F)) + " nodes per second");
        Optional<IPath> result = bestSoFar(true, numNodes);
        if (result.isPresent()) {
            logDebug("Took " + (System.currentTimeMillis() - startTime) + "ms, " + numMoves + " movements considered");
        }
        return result;
    }

    @Override
    public void accept(int destX, int destY, int destZ, double actionCost, byte moveOrd, byte outDir) {
        if (actionCost <= 0 || Double.isNaN(actionCost)) {
            throw new IllegalStateException(String.format(
                    "%s from %s %s %s calculated implausible cost %s",
                    ALL_MOVES[moveOrd],
                    SettingsUtil.maybeCensor(currentX),
                    SettingsUtil.maybeCensor(currentY),
                    SettingsUtil.maybeCensor(currentZ),
                    actionCost));
        }

        int neighborId = arena.getOrCreateNode(destX, destY, destZ, goal);
        if (isFavoring) {
            float fav = arena.favor(neighborId);
            if (fav == 0.0f) {
                fav = (float) favoring.calculate(destX, destY, destZ);
                arena.setFavor(neighborId, fav);
            }
            actionCost *= fav;
        }

        double tentativeG = currentG + actionCost;
        if (arena.g(neighborId) - tentativeG > minimumImprovement) {
            arena.relax(neighborId, currentNodeId, tentativeG, moveOrd, outDir);
            arena.setClosed(neighborId, 0); // allow re-opening on non-consistent heuristics
            double neighborH = arena.h(neighborId);
            activeOpenSet.insert(neighborId, heapKey(tentativeG, neighborH, 1.0));

            double[] bestH = this.bestHeuristicSoFar;
            for (int i = 0; i < COEFFICIENTS.length; i++) {
                double heuristic = neighborH + tentativeG * INVERSE_COEFFICIENTS[i];
                if (bestH[i] - heuristic > minimumImprovement) {
                    bestH[i] = heuristic;
                    bestSoFarIds.set(i, neighborId);
                    if (failing && getDistFromStartSq(destX, destY, destZ) > MIN_DIST_PATH * MIN_DIST_PATH) {
                        failing = false;
                    }
                }
            }
        }
    }
}
