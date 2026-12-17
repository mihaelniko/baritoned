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

import baritone.api.pathing.calc.IPath;
import baritone.api.pathing.goals.Goal;
import baritone.api.pathing.movement.ActionCosts;
import baritone.api.pathing.movement.IMovement;
import baritone.api.utils.BetterBlockPos;
import baritone.api.utils.Helper;
import baritone.pathing.movement.CalculationContext;
import baritone.pathing.movement.Movement;
import baritone.pathing.movement.Moves;
import baritone.pathing.path.CutoffPath;
import baritone.utils.pathing.PathBase;
import it.unimi.dsi.fastutil.ints.IntArrayList;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

/**
 * A node based implementation of IPath backed by primitive arrays from {@link NodeArena}.
 *
 * @author leijurv
 */
class Path extends PathBase {

    private static final Moves[] ALL_MOVES = Moves.values();

    /**
     * The start position of this path
     */
    private final BetterBlockPos start;

    /**
     * The end position of this path
     */
    private final BetterBlockPos end;

    /**
     * The blocks on the path. Guaranteed that path.get(0) equals start and
     * path.get(path.size()-1) equals end
     */
    private final List<BetterBlockPos> path;
    private final List<BetterBlockPos> unmodifiablePath;

    private final List<Movement> movements;
    private final List<IMovement> unmodifiableMovements;

    private final double[] nodeCosts;

    private final byte[] moveOrds;

    private final Goal goal;

    private final int numNodes;

    private final CalculationContext context;

    private volatile boolean verified;

    private boolean usedRunBackwards;

    static Path fromArena(BetterBlockPos realStart, NodeArena arena, int startId, int endId, int numNodes, Goal goal, CalculationContext context) {
        return (Path) createSafe(realStart, arena, startId, endId, numNodes, goal, context, Integer.MAX_VALUE)
                .orElseThrow(() -> new IllegalStateException("Failed to reconstruct path from NodeArena"));
    }

    static Optional<IPath> createSafe(BetterBlockPos realStart, NodeArena arena, int startId, int endId, int numNodes, Goal goal, CalculationContext context, int maxSteps) {
        NodeArena.Slab startSlab = arena.slabForRead(startId);
        NodeArena.Slab endSlab = arena.slabForRead(endId);
        if (startSlab == null || endSlab == null) {
            return Optional.empty();
        }

        IntArrayList reverseIds = new IntArrayList(64);
        int current = endId;
        int hare = endId;
        int steps = 0;
        while (current != -1) {
            if (steps++ > maxSteps) {
                return Optional.empty();
            }
            NodeArena.Slab curSlab = arena.slabForRead(current);
            if (curSlab == null) {
                return Optional.empty();
            }
            reverseIds.add(current);
            current = curSlab.prevId[current & NodeArena.SLAB_MASK];
            if (hare != -1) {
                NodeArena.Slab hareSlab = arena.slabForRead(hare);
                if (hareSlab == null) {
                    return Optional.empty();
                }
                hare = hareSlab.prevId[hare & NodeArena.SLAB_MASK];
                if (hare != -1) {
                    hareSlab = arena.slabForRead(hare);
                    if (hareSlab == null) {
                        return Optional.empty();
                    }
                    hare = hareSlab.prevId[hare & NodeArena.SLAB_MASK];
                }
                if (hare != -1 && hare == current) {
                    return Optional.empty();
                }
            }
        }

        int count = reverseIds.size();
        if (count == 0) {
            return Optional.empty();
        }

        int startOff = startId & NodeArena.SLAB_MASK;
        BetterBlockPos startNodePos = new BetterBlockPos(startSlab.x[startOff], startSlab.y[startOff], startSlab.z[startOff]);
        boolean prependRealStart = !realStart.equals(startNodePos) && startId == endId;
        int totalLen = prependRealStart ? count + 1 : count;

        List<BetterBlockPos> positions = new ArrayList<>(totalLen);
        double[] costs = new double[totalLen];
        byte[] ords = new byte[totalLen];

        int outIdx = 0;
        if (prependRealStart) {
            positions.add(realStart);
            costs[0] = 0.0;
            ords[0] = -1;
            outIdx = 1;
        }
        for (int i = count - 1; i >= 0; i--, outIdx++) {
            int id = reverseIds.getInt(i);
            NodeArena.Slab slab = arena.slabForRead(id);
            if (slab == null) {
                return Optional.empty();
            }
            int off = id & NodeArena.SLAB_MASK;
            positions.add(new BetterBlockPos(slab.x[off], slab.y[off], slab.z[off]));
            costs[outIdx] = slab.g[off];
            ords[outIdx] = slab.moveOrd[off];
        }

        BetterBlockPos startPos = prependRealStart ? realStart : startNodePos;
        int endOff = endId & NodeArena.SLAB_MASK;
        BetterBlockPos endPos = new BetterBlockPos(endSlab.x[endOff], endSlab.y[endOff], endSlab.z[endOff]);
        return Optional.of(new Path(startPos, endPos, positions, costs, ords, numNodes, goal, context));
    }

    static Path fromSnapshot(
            BetterBlockPos realStart,
            int startX, int startY, int startZ,
            int[] xs, int[] ys, int[] zs,
            double[] snapCosts, byte[] snapMoveOrds, int len,
            int numNodes, Goal goal, CalculationContext context
    ) {
        BetterBlockPos startNodePos = new BetterBlockPos(startX, startY, startZ);
        boolean prependRealStart = !realStart.equals(startNodePos) && len == 1;
        int totalLen = prependRealStart ? len + 1 : len;

        List<BetterBlockPos> positions = new ArrayList<>(totalLen);
        double[] costs = new double[totalLen];
        byte[] ords = new byte[totalLen];

        int outIdx = 0;
        if (prependRealStart) {
            positions.add(realStart);
            costs[0] = 0.0;
            ords[0] = -1;
            outIdx = 1;
        }
        for (int i = 0; i < len; i++, outIdx++) {
            positions.add(new BetterBlockPos(xs[i], ys[i], zs[i]));
            costs[outIdx] = snapCosts[i];
            ords[outIdx] = snapMoveOrds[i];
        }
        BetterBlockPos startPos = prependRealStart ? realStart : startNodePos;
        BetterBlockPos endPos = positions.get(positions.size() - 1);
        return new Path(startPos, endPos, positions, costs, ords, numNodes, goal, context);
    }

    private Path(
            BetterBlockPos start,
            BetterBlockPos end,
            List<BetterBlockPos> positions,
            double[] nodeCosts,
            byte[] moveOrds,
            int numNodes,
            Goal goal,
            CalculationContext context
    ) {
        this.start = start;
        this.end = end;
        this.path = positions;
        this.unmodifiablePath = Collections.unmodifiableList(positions);
        this.nodeCosts = nodeCosts;
        this.moveOrds = moveOrds;
        this.movements = new ArrayList<>(Math.max(0, positions.size() - 1));
        this.unmodifiableMovements = Collections.unmodifiableList(this.movements);
        this.numNodes = numNodes;
        this.goal = goal;
        this.context = context;
    }

    boolean usedRunBackwards() {
        return usedRunBackwards;
    }

    @Override
    public Goal getGoal() {
        return goal;
    }

    private boolean assembleMovements() {
        if (path.isEmpty() || !movements.isEmpty()) {
            throw new IllegalStateException("Path must not be empty");
        }
        for (int i = 0; i < path.size() - 1; i++) {
            BetterBlockPos src = path.get(i);
            BetterBlockPos dest = path.get(i + 1);
            double cost = nodeCosts[i + 1] - nodeCosts[i];
            byte ord = moveOrds[i + 1];
            Movement move = null;
            if (ord >= 0 && ord < ALL_MOVES.length) {
                Movement direct = ALL_MOVES[ord].createMovement(context, src, dest);
                if (direct != null && direct.getDest().equals(dest)) {
                    double calcCost = direct.calculateCost(context);
                    if (calcCost < ActionCosts.COST_INF) {
                        // Store the unfavored calculation-time cost so PathExecutor's maxCostIncrease check
                        // compares apples to apples instead of self-cancelling favored (0.5x) segments.
                        direct.override(calcCost);
                        move = direct;
                    }
                }
            }
            if (move == null) {
                usedRunBackwards = true;
                move = runBackwards(src, dest, cost);
            }
            if (move == null) {
                return true;
            }
            movements.add(move);
        }
        return false;
    }

    private Movement runBackwards(BetterBlockPos src, BetterBlockPos dest, double cost) {
        for (Moves moves : ALL_MOVES) {
            Movement move = moves.apply0(context, src);
            if (move == null) {
                continue;
            }
            if (move.getDest().equals(dest)) {
                double calcCost = move.calculateCost(context);
                if (calcCost >= ActionCosts.COST_INF) {
                    continue;
                }
                // Store the unfavored cost at calculation time so PathExecutor can accurately judge
                // real world cost increases without false positives from Favoring multipliers.
                move.override(calcCost);
                return move;
            }
        }
        // this is no longer called from bestPathSoFar, now it's in postprocessing
        Helper.HELPER.logDebug("Movement became impossible during calculation " + src + " " + dest + " " + dest.subtract(src));
        return null;
    }

    @Override
    public IPath postProcess() {
        if (verified) {
            throw new IllegalStateException("Path must not be verified twice");
        }
        verified = true;
        boolean failed = assembleMovements();
        movements.forEach(m -> m.checkLoadedChunk(context));

        if (failed) { // at least one movement became impossible during calculation
            CutoffPath res = new CutoffPath(this, movements().size());
            if (res.movements().size() != movements.size()) {
                throw new IllegalStateException("Path has wrong size after cutoff");
            }
            return res;
        }
        // more post processing here
        sanityCheck();
        return this;
    }

    @Override
    public List<IMovement> movements() {
        if (!verified) {
            // edge case note: this is called during verification
            throw new IllegalStateException("Path not yet verified");
        }
        return unmodifiableMovements;
    }

    @Override
    public List<BetterBlockPos> positions() {
        return unmodifiablePath;
    }

    @Override
    public int getNumNodesConsidered() {
        return numNodes;
    }

    @Override
    public BetterBlockPos getSrc() {
        return start;
    }

    @Override
    public BetterBlockPos getDest() {
        return end;
    }
}
