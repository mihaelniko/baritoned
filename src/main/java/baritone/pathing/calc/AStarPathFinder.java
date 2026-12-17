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
import baritone.api.pathing.goals.GoalInverted;
import baritone.api.pathing.goals.GoalRunAway;
import baritone.api.pathing.movement.ActionCosts;
import baritone.api.utils.BetterBlockPos;
import baritone.api.utils.SettingsUtil;
import baritone.cache.CachedWorld;
import baritone.pathing.calc.hpa.ChunkColumnAccess;
import baritone.pathing.calc.hpa.HpaGuidance;
import baritone.pathing.calc.hpa.HpaPlanner;
import baritone.pathing.calc.openset.Primitive4AryHeap;
import baritone.pathing.movement.CalculationContext;
import baritone.pathing.movement.Moves;
import baritone.utils.pathing.Favoring;
import it.unimi.dsi.fastutil.ints.IntArrayList;

import java.util.Optional;

/**
 * Anytime Repairing A* (ARA*) / weighted-to-optimal ground pathfinder backed by SoA {@link NodeArena},
 * {@link Primitive4AryHeap}, {@link SearchCachePool}, flattened {@link MoveExpander}, and heading turn penalties.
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
    private final int maxNodes;
    private HpaGuidance hpaGuidance;
    private final boolean autoComputeHpa;

    // how much the last calculate0 chewed through. written at the end because the loop likes its locals
    public int numNodesConsidered;
    public int numMovementsConsidered;

    // Diagnostics for unit testing / telemetry
    int firstGoalNodesConsidered = -1;
    double lastPassWeight = 1.0;
    double finalIncumbentCost = Double.POSITIVE_INFINITY;

    // Per-expansion scratch fields accessed by accept() (single-threaded inside calculate0)
    private Primitive4AryHeap activeOpenSet;
    private IntArrayList activeInconsList;
    private double[] bestHeuristicSoFar;
    private double minimumImprovement;
    private double turnPenalty;
    private double activeWeight;
    private int activeSearchIter;
    private boolean inconsEnabled;
    private boolean admissiblePruning;
    private int currentNodeId;
    private int currentX;
    private int currentY;
    private int currentZ;
    private double currentG;
    private byte currentPrevDir;
    private boolean failing;

    // Incumbent tracking (snapshotted so refinement passes cannot corrupt a valid incumbent on timeout)
    private int incumbentGoalId = -1;
    private double incumbentG = Double.POSITIVE_INFINITY;
    private double incumbentH = 0.0;
    private double incumbentF = Double.POSITIVE_INFINITY;
    private int[] snapX;
    private int[] snapY;
    private int[] snapZ;
    private double[] snapG;
    private byte[] snapMoveOrd;
    private int snapLen;

    public AStarPathFinder(BetterBlockPos realStart, int startX, int startY, int startZ, Goal goal, Favoring favoring, CalculationContext context) {
        this(realStart, startX, startY, startZ, goal, favoring, context, Integer.MAX_VALUE, null, true);
    }

    public AStarPathFinder(BetterBlockPos realStart, int startX, int startY, int startZ, Goal goal, Favoring favoring, CalculationContext context, int maxNodes) {
        this(realStart, startX, startY, startZ, goal, favoring, context, maxNodes, null, maxNodes == Integer.MAX_VALUE);
    }

    public AStarPathFinder(BetterBlockPos realStart, int startX, int startY, int startZ, Goal goal, Favoring favoring, CalculationContext context, int maxNodes, HpaGuidance hpaGuidance) {
        this(realStart, startX, startY, startZ, goal, favoring, context, maxNodes, hpaGuidance, false);
    }

    private AStarPathFinder(BetterBlockPos realStart, int startX, int startY, int startZ, Goal goal, Favoring favoring, CalculationContext context, int maxNodes, HpaGuidance hpaGuidance, boolean autoComputeHpa) {
        super(realStart, startX, startY, startZ, goal, context, favoring != null && !favoring.isEmpty());
        this.favoring = favoring;
        this.calcContext = context;
        this.isFavoring = favoring != null && !favoring.isEmpty();
        this.maxNodes = maxNodes;
        this.hpaGuidance = hpaGuidance;
        this.autoComputeHpa = autoComputeHpa;
    }

    static double heapKey(double g, double h, double weight) {
        return (g + weight * h) + TIE_EPS * h;
    }

    private double effectiveH(int nodeId, double rawH, double weight) {
        HpaGuidance guidance = this.hpaGuidance;
        if (guidance != null && weight > 1.0) {
            return guidance.guidedHeuristic(arena.x(nodeId), arena.y(nodeId), arena.z(nodeId), rawH);
        }
        return rawH;
    }

    @Override
    protected Optional<IPath> calculate0(long primaryTimeout, long failureTimeout) {
        SearchCachePool.SearchBuffers buf = this.searchBuffers;
        Primitive4AryHeap openSet = buf.openSet;
        IntArrayList inconsList = buf.inconsList;
        openSet.clear();
        inconsList.clear();
        this.activeOpenSet = openSet;
        this.activeInconsList = inconsList;

        int startId = arena.getOrCreateNode(startX, startY, startZ, goal);
        arena.setG(startId, 0.0);
        double startH = arena.h(startId);
        startNodeId = startId;
        numNodesCreated = arena.size();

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
        long effectivePrimary = slowPath ? Baritone.settings().slowPathTimeoutMS.value : primaryTimeout;
        long effectiveFailure = slowPath ? Baritone.settings().slowPathTimeoutMS.value : failureTimeout;
        long primaryTimeoutTime = startTime + effectivePrimary;
        long failureTimeoutTime = startTime + effectiveFailure;

        this.failing = true;
        this.minimumImprovement = Baritone.settings().minimumImprovementRepropagation.value ? MIN_IMPROVEMENT : 0.0;
        this.turnPenalty = Math.max(0.0, Baritone.settings().turnPenalty.value);

        double w0 = Math.max(1.0, Baritone.settings().araInitialWeight.value);
        boolean araEnabled = Baritone.settings().useAraStar.value
                && w0 > 1.0
                && !slowPath
                && !(goal instanceof GoalInverted)
                && !(goal instanceof GoalRunAway)
                && startH >= 0.0;
        double[] schedule;
        if (!araEnabled) {
            schedule = new double[]{1.0};
        } else if (w0 > 1.35) {
            schedule = new double[]{w0, 1.35, 1.15, 1.0};
        } else if (w0 > 1.15) {
            schedule = new double[]{w0, 1.15, 1.0};
        } else {
            schedule = new double[]{w0, 1.0};
        }
        this.inconsEnabled = araEnabled;
        // Admissible g+h pruning is only sound when real step costs cannot drop below the standard heuristic
        // (i.e., no Favoring < 1.0 discounts and no speed effects faster than base sprint cost).
        this.admissiblePruning = !isFavoring
                && calcContext.sprintOneBlockCost >= ActionCosts.SPRINT_ONE_BLOCK_COST - 1e-6;

        // Compute HPA* macro corridor off the main thread for long-distance goals when ARA* is active
        if (araEnabled && autoComputeHpa && hpaGuidance == null && Baritone.settings().useHpaStar.value && calcContext.bsi != null) {
            CachedWorld cw = calcContext.bsi.getCachedWorld();
            if (cw != null) {
                this.hpaGuidance = HpaPlanner.planForGoal(
                        cw.getHpaGraph(),
                        ChunkColumnAccess.fromBlockStateInterface(calcContext.bsi, cw),
                        startX, startY, startZ,
                        goal,
                        Math.max(16, Baritone.settings().hpaMinDistance.value),
                        () -> this.cancelRequested
                );
            }
        }

        openSet.insert(startId, heapKey(0.0, effectiveH(startId, startH, schedule[0]), schedule[0]));

        int numNodes = 0;
        int numMoves = 0;
        int numEmptyChunk = 0;
        int timeCheckInterval = 1 << 6;
        int pathingMaxChunkBorderFetch = Baritone.settings().pathingMaxChunkBorderFetch.value;
        int searchIter = 0;
        long refineDeadline = Long.MAX_VALUE;
        boolean timedOut = false;

        for (int passIdx = 0; passIdx < schedule.length; passIdx++) {
            double weight = schedule[passIdx];
            this.activeWeight = weight;
            this.lastPassWeight = weight;
            searchIter++;
            this.activeSearchIter = searchIter;

            while (!openSet.isEmpty() && numEmptyChunk < pathingMaxChunkBorderFetch && numNodes < maxNodes && !cancelRequested) {
                if ((numNodes & (timeCheckInterval - 1)) == 0) {
                    numNodesCreated = arena.size();
                    long now = System.currentTimeMillis();
                    if (incumbentGoalId == -1) {
                        if (now - failureTimeoutTime >= 0 || (!failing && now - primaryTimeoutTime >= 0)) {
                            timedOut = true;
                            break;
                        }
                    } else {
                        if (now - refineDeadline >= 0) {
                            timedOut = true;
                            break;
                        }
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
                double curEffH = effectiveH(curId, curH, weight);
                if (poppedKey > heapKey(curG, curEffH, weight) + STALE_EPS) {
                    continue;
                }

                // Upper-bound pruning: pass at current weight is complete once f_w(current) >= f_w(incumbent)
                if (incumbentGoalId != -1) {
                    double poppedF = curG + weight * curEffH;
                    // Goal nodes have h == 0; never inflate incumbent bound with off-corridor HPA* penalty.
                    double incumbentWeightedF = incumbentG + weight * incumbentH;
                    if (poppedF >= incumbentWeightedF - minimumImprovement) {
                        // Preserve curId for subsequent lower-weight passes if it can still improve the admissible bound
                        if (!admissiblePruning || curG + curH < incumbentF - minimumImprovement) {
                            byte flags = arena.flags(curId);
                            if ((flags & NodeArena.FLAG_IN_INCONS) == 0) {
                                arena.setFlags(curId, (byte) (flags | NodeArena.FLAG_IN_INCONS));
                                inconsList.add(curId);
                            }
                        }
                        break;
                    }
                }

                arena.setClosed(curId, searchIter);
                mostRecentNodeId = curId;
                numNodes++;

                int cx = arena.x(curId);
                int cy = arena.y(curId);
                int cz = arena.z(curId);

                if (goal.isInGoal(cx, cy, cz)) {
                    double candF = curG + curH;
                    if (incumbentGoalId == -1 || candF < incumbentF - 1e-12) {
                        incumbentGoalId = curId;
                        incumbentG = curG;
                        incumbentH = curH;
                        incumbentF = candF;
                        snapshotIncumbent(curId);
                    }
                    if (firstGoalNodesConsidered == -1) {
                        firstGoalNodesConsidered = numNodes;
                    }
                    failing = false;
                    break;
                }

                this.currentNodeId = curId;
                this.currentX = cx;
                this.currentY = cy;
                this.currentZ = cz;
                this.currentG = curG;
                this.currentPrevDir = arena.prevDir(curId);

                long stats = MoveExpander.expandNode(calcContext, buf, cx, cy, cz, this);
                numEmptyChunk += (int) (stats >>> 32);
                numMoves += (int) stats;
            }

            if (cancelRequested || timedOut || incumbentGoalId == -1) {
                break;
            }
            if (weight <= 1.0 || passIdx + 1 >= schedule.length) {
                break;
            }
            if (numEmptyChunk >= pathingMaxChunkBorderFetch || numNodes >= maxNodes) {
                break;
            }

            long now = System.currentTimeMillis();
            if (refineDeadline == Long.MAX_VALUE) {
                long firstElapsed = Math.max(1L, now - startTime);
                long refineBudget = Math.min(effectivePrimary / 2, Math.max(25L, firstElapsed * 2));
                refineDeadline = Math.min(primaryTimeoutTime, now + refineBudget);
            }
            if (now >= refineDeadline) {
                break;
            }

            // Transition to next lower weight: merge remaining open nodes + INCONS, pruning by admissible bound
            double nextWeight = schedule[passIdx + 1];
            int openRawSize = openSet.size();
            for (int i = 0; i < openRawSize; i++) {
                int id = openSet.rawNodeId(i);
                if (arena.isClosed(id, searchIter)) {
                    continue;
                }
                double g = arena.g(id);
                double h = arena.h(id);
                if (openSet.rawKey(i) > heapKey(g, effectiveH(id, h, weight), weight) + STALE_EPS) {
                    continue;
                }
                byte flags = arena.flags(id);
                if ((flags & (NodeArena.FLAG_IN_INCONS | NodeArena.FLAG_REBUILD_QUEUED)) != 0) {
                    continue;
                }
                if (admissiblePruning && g + h >= incumbentF - minimumImprovement) {
                    continue;
                }
                arena.setFlags(id, (byte) (flags | NodeArena.FLAG_REBUILD_QUEUED));
                inconsList.add(id);
            }
            openSet.clear();

            int totalCandidates = inconsList.size();
            for (int i = 0; i < totalCandidates; i++) {
                int id = inconsList.getInt(i);
                byte flags = arena.flags(id);
                arena.setFlags(id, (byte) (flags & ~(NodeArena.FLAG_IN_INCONS | NodeArena.FLAG_REBUILD_QUEUED)));
                double g = arena.g(id);
                double h = arena.h(id);
                if (!admissiblePruning || g + h < incumbentF - minimumImprovement) {
                    openSet.appendRaw(id, heapKey(g, effectiveH(id, h, nextWeight), nextWeight));
                }
            }
            inconsList.clear();

            if (openSet.isEmpty()) {
                this.lastPassWeight = 1.0;
                break;
            }
            openSet.heapify();
        }

        numNodesCreated = arena.size();
        this.numNodesConsidered = numNodes;
        this.numMovementsConsidered = numMoves;
        this.finalIncumbentCost = incumbentG;

        if (cancelRequested) {
            return Optional.empty();
        }
        if (incumbentGoalId != -1) {
            logDebug("Took " + (System.currentTimeMillis() - startTime) + "ms, " + numMoves + " movements considered");
            return Optional.of(Path.fromSnapshot(
                    realStart, startX, startY, startZ,
                    snapX, snapY, snapZ, snapG, snapMoveOrd, snapLen,
                    numNodes, goal, calcContext
            ));
        }
        logDebug(numMoves + " movements considered; openSet=" + openSet.size() + " mapSize=" + mapSize());
        Optional<IPath> result = bestSoFar(true, numNodes);
        if (result.isPresent()) {
            logDebug("Took " + (System.currentTimeMillis() - startTime) + "ms, " + numMoves + " movements considered");
        }
        return result;
    }

    private void snapshotIncumbent(int goalId) {
        IntArrayList rev = new IntArrayList(64);
        int cur = goalId;
        while (cur != -1) {
            rev.add(cur);
            cur = arena.prevId(cur);
        }
        int len = rev.size();
        if (snapX == null || snapX.length < len) {
            int cap = Math.max(len, 64);
            snapX = new int[cap];
            snapY = new int[cap];
            snapZ = new int[cap];
            snapG = new double[cap];
            snapMoveOrd = new byte[cap];
        }
        for (int i = 0; i < len; i++) {
            int id = rev.getInt(len - 1 - i);
            snapX[i] = arena.x(id);
            snapY[i] = arena.y(id);
            snapZ[i] = arena.z(id);
            snapG[i] = arena.g(id);
            snapMoveOrd[i] = arena.moveOrd(id);
        }
        snapLen = len;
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

        if (turnPenalty > 0.0 && outDir >= 0 && currentPrevDir >= 0 && currentPrevDir != outDir) {
            int diff = Math.abs(outDir - currentPrevDir);
            if (diff > 4) {
                diff = 8 - diff;
            }
            actionCost += turnPenalty * (diff == 1 ? 0.5 : 1.0);
        }

        double tentativeG = currentG + actionCost;
        if (arena.g(neighborId) - tentativeG > minimumImprovement) {
            arena.relax(neighborId, currentNodeId, tentativeG, moveOrd, outDir);
            double neighborH = arena.h(neighborId);

            if (inconsEnabled && arena.isClosed(neighborId, activeSearchIter)) {
                byte flags = arena.flags(neighborId);
                if ((flags & NodeArena.FLAG_IN_INCONS) == 0) {
                    arena.setFlags(neighborId, (byte) (flags | NodeArena.FLAG_IN_INCONS));
                    activeInconsList.add(neighborId);
                }
            } else {
                if (!inconsEnabled) {
                    arena.setClosed(neighborId, 0);
                }
                if (incumbentGoalId == -1 || !admissiblePruning || tentativeG + neighborH < incumbentF - minimumImprovement) {
                    activeOpenSet.insert(neighborId, heapKey(tentativeG, effectiveH(neighborId, neighborH, activeWeight), activeWeight));
                }
            }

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
