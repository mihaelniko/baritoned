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

package baritone.pathing.calc.hpa;

import baritone.api.pathing.goals.Goal;
import baritone.api.pathing.goals.GoalInverted;
import baritone.api.pathing.goals.GoalRunAway;
import baritone.api.pathing.goals.GoalXZ;
import baritone.api.pathing.movement.ActionCosts;
import baritone.api.utils.BetterBlockPos;
import baritone.api.utils.interfaces.IGoalRenderPos;
import baritone.pathing.calc.openset.Primitive4AryHeap;
import it.unimi.dsi.fastutil.longs.Long2DoubleOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * Bounded abstract A* planner over the chunk-portal {@link HpaGraph}.
 * Runs in a few milliseconds before ground A* to build an {@link HpaGuidance} corridor across cached/loaded chunks.
 */
public final class HpaPlanner {

    public static final int DEFAULT_MAX_PORTALS = 4096;
    public static final long DEFAULT_TIMEOUT_MS = 25L;

    private static final double MIN_FRONTIER_PROGRESS_COST = 32.0 * ActionCosts.WALK_ONE_BLOCK_COST;

    private HpaPlanner() {}

    /**
     * Attempts to build {@link HpaGuidance} for {@code goal} if it is a supported positional goal
     * at least {@code minHorizontalDistance} blocks from {@code (startX, startZ)}.
     * Returns {@code null} if the goal is unsupported, too close, or no connected portal corridor exists.
     */
    public static HpaGuidance planForGoal(
            HpaGraph graph,
            ChunkColumnAccess.Provider provider,
            int startX,
            int startY,
            int startZ,
            Goal goal,
            int minHorizontalDistance
    ) {
        if (graph == null || provider == null || goal == null) {
            return null;
        }
        if (goal instanceof GoalInverted || goal instanceof GoalRunAway) {
            return null;
        }
        return planForGoal(graph, provider, startX, startY, startZ, goal, minHorizontalDistance, null);
    }

    public static HpaGuidance planForGoal(
            HpaGraph graph,
            ChunkColumnAccess.Provider provider,
            int startX,
            int startY,
            int startZ,
            Goal goal,
            int minHorizontalDistance,
            BooleanSupplier cancelled
    ) {
        if (graph == null || provider == null || goal == null) {
            return null;
        }
        int gx;
        int gy = 0;
        int gz;
        boolean hasY;
        if (goal instanceof GoalXZ) {
            GoalXZ g = (GoalXZ) goal;
            gx = g.getX();
            gz = g.getZ();
            hasY = false;
        } else if (goal instanceof IGoalRenderPos) {
            BlockPos pos = ((IGoalRenderPos) goal).getGoalPos();
            if (pos == null) {
                return null;
            }
            gx = pos.getX();
            gy = pos.getY();
            gz = pos.getZ();
            hasY = true;
        } else {
            return null;
        }

        long dx = (long) gx - startX;
        long dz = (long) gz - startZ;
        if (dx * dx + dz * dz < (long) minHorizontalDistance * minHorizontalDistance) {
            return null;
        }

        return plan(graph, provider, startX, startY, startZ, gx, gy, gz, hasY, DEFAULT_MAX_PORTALS, DEFAULT_TIMEOUT_MS, cancelled);
    }

    public static HpaGuidance plan(
            HpaGraph graph,
            ChunkColumnAccess.Provider provider,
            int startX,
            int startY,
            int startZ,
            int goalX,
            int goalY,
            int goalZ,
            boolean goalHasY,
            int maxExpandedPortals,
            long timeoutMs
    ) {
        return plan(graph, provider, startX, startY, startZ, goalX, goalY, goalZ, goalHasY, maxExpandedPortals, timeoutMs, null);
    }

    public static HpaGuidance plan(
            HpaGraph graph,
            ChunkColumnAccess.Provider provider,
            int startX,
            int startY,
            int startZ,
            int goalX,
            int goalY,
            int goalZ,
            boolean goalHasY,
            int maxExpandedPortals,
            long timeoutMs,
            BooleanSupplier cancelled
    ) {
        int scx = startX >> 4;
        int scz = startZ >> 4;
        int gcx = goalX >> 4;
        int gcz = goalZ >> 4;

        ChunkPortalData startChunk = graph.getOrBuild(scx, scz, provider);
        if (startChunk == null || startChunk.portalCount() == 0) {
            return null;
        }

        long deadline = System.currentTimeMillis() + Math.max(1L, timeoutMs);

        // Dense portal state table keyed by chunk -> baseStateId + localIdx
        Long2IntOpenHashMap chunkToBaseId = new Long2IntOpenHashMap(256);
        chunkToBaseId.defaultReturnValue(-1);
        List<ChunkPortalData> stateChunks = new ArrayList<>(256);

        int cap = 512;
        ChunkPortal[] statePortal = new ChunkPortal[cap];
        ChunkPortalData[] stateChunkData = new ChunkPortalData[cap];
        double[] gCost = new double[cap];
        double[] hCost = new double[cap];
        int[] parentState = new int[cap];
        boolean[] closed = new boolean[cap];
        int stateCount = 0;

        Primitive4AryHeap open = new Primitive4AryHeap(256);

        // Register start chunk states
        int startBase = 0;
        chunkToBaseId.put(HpaGraph.chunkKey(scx, scz), startBase);
        stateChunks.add(startChunk);
        int spCount = startChunk.portalCount();
        if (stateCount + spCount > cap) {
            cap = Math.max(cap * 2, stateCount + spCount);
            statePortal = Arrays.copyOf(statePortal, cap);
            stateChunkData = Arrays.copyOf(stateChunkData, cap);
            gCost = Arrays.copyOf(gCost, cap);
            hCost = Arrays.copyOf(hCost, cap);
            parentState = Arrays.copyOf(parentState, cap);
            closed = Arrays.copyOf(closed, cap);
        }
        for (int i = 0; i < spCount; i++) {
            int sid = stateCount++;
            ChunkPortal p = startChunk.portals[i];
            statePortal[sid] = p;
            stateChunkData[sid] = startChunk;
            gCost[sid] = Double.POSITIVE_INFINITY;
            hCost[sid] = macroHeuristic(p.x, p.y, p.z, goalX, goalY, goalZ, goalHasY);
            parentState[sid] = -1;
        }

        // Connect start position ONLY to portals genuinely walkable inside the start chunk
        ChunkColumnAccess startAccess = provider.getChunk(scx, scz);
        float[] startPortalCosts = ChunkPortalExtractor.computeStartPortalCosts(startAccess, startChunk, startX, startY, startZ);
        boolean seededAny = false;
        for (int i = 0; i < spCount; i++) {
            float d = startPortalCosts[i];
            if (Float.isFinite(d)) {
                int sid = startBase + i;
                gCost[sid] = d;
                open.insert(sid, d + hCost[sid]);
                seededAny = true;
            }
        }
        if (!seededAny) {
            return null;
        }

        double startMacroH = macroHeuristic(startX, startY, startZ, goalX, goalY, goalZ, goalHasY);
        int bestGoalState = -1;
        double bestGoalCost = Double.POSITIVE_INFINITY;
        int bestFrontierState = -1;
        double bestFrontierH = startMacroH;

        int expanded = 0;
        while (!open.isEmpty() && expanded < maxExpandedPortals) {
            if (expanded > 0 && (expanded & 63) == 0) {
                if ((cancelled != null && cancelled.getAsBoolean()) || System.currentTimeMillis() >= deadline) {
                    break;
                }
            }
            double poppedKey = open.peekMinKey();
            int curSid = open.removeLowestNodeId();
            if (closed[curSid]) {
                continue;
            }
            double curG = gCost[curSid];
            if (poppedKey > curG + hCost[curSid] + 1e-6) {
                continue;
            }
            if (bestGoalState != -1 && poppedKey >= bestGoalCost - 1e-3) {
                break;
            }

            closed[curSid] = true;
            expanded++;

            ChunkPortal curPortal = statePortal[curSid];
            ChunkPortalData curData = stateChunkData[curSid];
            double curH = hCost[curSid];
            if (curH < bestFrontierH) {
                bestFrontierH = curH;
                bestFrontierState = curSid;
            }

            // Check goal chunk arrival
            if (curPortal.chunkX == gcx && curPortal.chunkZ == gcz) {
                if (!goalHasY || Math.abs(curPortal.y - goalY) <= 8) {
                    double toGoal = localStepEstimate(curPortal.x, curPortal.y, curPortal.z, goalX, goalHasY ? goalY : curPortal.y, goalZ);
                    double total = curG + toGoal;
                    if (total < bestGoalCost) {
                        bestGoalCost = total;
                        bestGoalState = curSid;
                    }
                }
            }

            // 1. Intra-chunk transitions
            int curBase = chunkToBaseId.get(HpaGraph.chunkKey(curPortal.chunkX, curPortal.chunkZ));
            int pCount = curData.portalCount();
            int fromIdx = curPortal.localIdx;
            for (int toIdx = 0; toIdx < pCount; toIdx++) {
                if (toIdx == fromIdx) {
                    continue;
                }
                float ic = curData.intraCost(fromIdx, toIdx);
                if (Float.isInfinite(ic)) {
                    continue;
                }
                int nSid = curBase + toIdx;
                if (closed[nSid]) {
                    continue;
                }
                double ng = curG + ic;
                if (ng + 1e-4 < gCost[nSid]) {
                    gCost[nSid] = ng;
                    parentState[nSid] = curSid;
                    open.insert(nSid, ng + hCost[nSid]);
                }
            }

            // 2. Inter-chunk border transitions across curPortal.side
            int ncx = curPortal.chunkX + ChunkPortal.neighborDx(curPortal.side);
            int ncz = curPortal.chunkZ + ChunkPortal.neighborDz(curPortal.side);
            long nChunkKey = HpaGraph.chunkKey(ncx, ncz);
            int nBase = chunkToBaseId.get(nChunkKey);
            ChunkPortalData nData;
            if (nBase == -1) {
                nData = graph.getOrBuild(ncx, ncz, provider);
                if (nData == null || nData.portalCount() == 0) {
                    chunkToBaseId.put(nChunkKey, -2); // cached miss within this search
                    continue;
                }
                nBase = stateCount;
                chunkToBaseId.put(nChunkKey, nBase);
                stateChunks.add(nData);
                int npCount = nData.portalCount();
                if (stateCount + npCount > cap) {
                    cap = Math.max(cap * 2, stateCount + npCount);
                    statePortal = Arrays.copyOf(statePortal, cap);
                    stateChunkData = Arrays.copyOf(stateChunkData, cap);
                    gCost = Arrays.copyOf(gCost, cap);
                    hCost = Arrays.copyOf(hCost, cap);
                    parentState = Arrays.copyOf(parentState, cap);
                    closed = Arrays.copyOf(closed, cap);
                }
                for (int i = 0; i < npCount; i++) {
                    int sid = stateCount++;
                    ChunkPortal p = nData.portals[i];
                    statePortal[sid] = p;
                    stateChunkData[sid] = nData;
                    gCost[sid] = Double.POSITIVE_INFINITY;
                    hCost[sid] = macroHeuristic(p.x, p.y, p.z, goalX, goalY, goalZ, goalHasY);
                    parentState[sid] = -1;
                }
            } else if (nBase == -2) {
                continue;
            } else {
                nData = stateChunkData[nBase];
            }

            byte oppSide = ChunkPortal.oppositeSide(curPortal.side);
            int sStart = nData.sideStart(oppSide);
            int sEnd = nData.sideEnd(oppSide);
            boolean alongX = (curPortal.side == ChunkPortal.SIDE_NORTH || curPortal.side == ChunkPortal.SIDE_SOUTH);
            for (int qIdx = sStart; qIdx < sEnd; qIdx++) {
                ChunkPortal q = nData.portals[qIdx];
                if (!curPortal.spansOverlap(q)) {
                    continue;
                }
                int dy = q.y - curPortal.y;
                if (dy > 1 || dy < -3) {
                    continue;
                }
                int nSid = nBase + qIdx;
                if (closed[nSid]) {
                    continue;
                }
                int lateral = alongX ? Math.abs(q.x - curPortal.x) : Math.abs(q.z - curPortal.z);
                double borderCost = ChunkPortalExtractor.stepCost(dy, curPortal.inWater || q.inWater) + lateral * 0.5;
                double ng = curG + borderCost;
                if (ng + 1e-4 < gCost[nSid]) {
                    gCost[nSid] = ng;
                    parentState[nSid] = curSid;
                    open.insert(nSid, ng + hCost[nSid]);
                }
            }
        }

        if (cancelled != null && cancelled.getAsBoolean()) {
            return null;
        }

        boolean reached = bestGoalState != -1;
        int endState;
        double totalCost;
        if (reached) {
            endState = bestGoalState;
            totalCost = bestGoalCost;
        } else if (bestFrontierState != -1 && (startMacroH - bestFrontierH) >= MIN_FRONTIER_PROGRESS_COST) {
            // Do not steer toward a surface-only frontier when the goal is deep underground / far off in Y
            if (goalHasY
                    && Math.abs(startY - goalY) > 16
                    && Math.abs(statePortal[bestFrontierState].y - goalY) > 16) {
                return null;
            }
            endState = bestFrontierState;
            totalCost = gCost[endState] + bestFrontierH;
        } else {
            return null;
        }

        // Reconstruct portal sequence start -> end
        List<ChunkPortal> chain = new ArrayList<>(32);
        List<Double> chainG = new ArrayList<>(32);
        for (int s = endState; s != -1; s = parentState[s]) {
            chain.add(statePortal[s]);
            chainG.add(gCost[s]);
        }
        Collections.reverse(chain);
        Collections.reverse(chainG);

        if (chain.size() < 2) {
            return null;
        }

        List<BetterBlockPos> portalPositions = new ArrayList<>(chain.size());
        Long2ObjectOpenHashMap<HpaGuidance.CorridorCell> corridorCells = new Long2ObjectOpenHashMap<>(chain.size() * 2);
        Long2DoubleOpenHashMap haloCells = new Long2DoubleOpenHashMap(chain.size() * 6);
        haloCells.defaultReturnValue(Double.NaN);

        int n = chain.size();
        double endResidual = reached ? 0.0 : bestFrontierH;
        double endG = chainG.get(n - 1);

        for (int i = 0; i < n; i++) {
            ChunkPortal p = chain.get(i);
            portalPositions.add(new BetterBlockPos(p.x, p.y, p.z));
            double remHere = Math.max(0.0, (endG - chainG.get(i)) + endResidual);

            int targetX;
            int targetY;
            int targetZ;
            double remAfterTarget;
            if (i + 1 < n) {
                ChunkPortal next = chain.get(i + 1);
                targetX = next.x;
                targetY = next.y;
                targetZ = next.z;
                remAfterTarget = Math.max(0.0, (endG - chainG.get(i + 1)) + endResidual);
            } else {
                targetX = goalX;
                targetY = goalHasY ? goalY : p.y;
                targetZ = goalZ;
                remAfterTarget = 0.0;
            }

            long cKey = HpaGraph.chunkKey(p.chunkX, p.chunkZ);
            // Later portals in the same chunk (exit portals) take precedence as the chunk's exit target
            corridorCells.put(cKey, new HpaGuidance.CorridorCell(targetX, targetY, targetZ, remAfterTarget));

            // Populate 1-chunk halo around every corridor chunk
            for (int dcx = -1; dcx <= 1; dcx++) {
                for (int dcz = -1; dcz <= 1; dcz++) {
                    if (dcx == 0 && dcz == 0) {
                        continue;
                    }
                    long hKey = HpaGraph.chunkKey(p.chunkX + dcx, p.chunkZ + dcz);
                    double prevHalo = haloCells.get(hKey);
                    if (Double.isNaN(prevHalo) || remHere < prevHalo) {
                        haloCells.put(hKey, remHere);
                    }
                }
            }
        }

        // Also include the start chunk itself pointing to the first portal
        ChunkPortal first = chain.get(0);
        corridorCells.putIfAbsent(
                HpaGraph.chunkKey(scx, scz),
                new HpaGuidance.CorridorCell(first.x, first.y, first.z, Math.max(0.0, (endG - chainG.get(0)) + endResidual))
        );

        return new HpaGuidance(portalPositions, reached, totalCost, corridorCells, haloCells);
    }

    private static double macroHeuristic(int x, int y, int z, int gx, int gy, int gz, boolean hasY) {
        double dx = Math.abs(gx - x);
        double dz = Math.abs(gz - z);
        double diag = Math.min(dx, dz);
        double straight = Math.max(dx, dz) - diag;
        double h = (straight + diag * Math.sqrt(2.0)) * ActionCosts.WALK_ONE_BLOCK_COST;
        if (hasY) {
            int dy = gy - y;
            if (dy > 0) {
                h += dy * ActionCosts.JUMP_ONE_BLOCK_COST;
            } else if (dy < 0) {
                h += (-dy) * (ActionCosts.FALL_N_BLOCKS_COST[2] * 0.5);
            }
        }
        return h;
    }

    private static double localStepEstimate(int x1, int y1, int z1, int x2, int y2, int z2) {
        double dx = Math.abs(x2 - x1);
        double dz = Math.abs(z2 - z1);
        double diag = Math.min(dx, dz);
        double straight = Math.max(dx, dz) - diag;
        return (straight + diag * Math.sqrt(2.0)) * ActionCosts.WALK_ONE_BLOCK_COST + Math.abs(y2 - y1) * 3.0;
    }
}
