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

import baritone.api.pathing.movement.ActionCosts;
import baritone.utils.pathing.PathingBlockType4;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Extracts border {@link ChunkPortal}s and intra-chunk traversal distances from a 16xHx16 chunk
 * using a dense walkable-node graph and bounded primitive Dijkstra.
 */
public final class ChunkPortalExtractor {

    private static final int MAX_LEVELS_PER_COLUMN = 4;
    private static final int MAX_PORTAL_SPAN = 8;
    private static final int MAX_PORTALS_PER_SIDE = 8;
    private static final int MAX_DROP = 3;

    private static final float WALK_COST = (float) ActionCosts.WALK_ONE_BLOCK_COST;
    private static final float WATER_COST = (float) ActionCosts.SWIM_ONE_BLOCK_COST;
    private static final float ASCEND_COST = (float) (ActionCosts.WALK_ONE_BLOCK_COST + ActionCosts.JUMP_ONE_BLOCK_COST);
    private static final float DIAG_COST = (float) (ActionCosts.WALK_ONE_BLOCK_COST * Math.sqrt(2.0));
    private static final float[] DROP_COSTS = {
            0.0f,
            (float) (ActionCosts.WALK_OFF_BLOCK_COST + ActionCosts.FALL_N_BLOCKS_COST[1]),
            (float) (ActionCosts.WALK_OFF_BLOCK_COST + ActionCosts.FALL_N_BLOCKS_COST[2]),
            (float) (ActionCosts.WALK_OFF_BLOCK_COST + ActionCosts.FALL_N_BLOCKS_COST[3])
    };

    private static final int[] CARD_DX = {0, 0, -1, 1};
    private static final int[] CARD_DZ = {-1, 1, 0, 0};

    private ChunkPortalExtractor() {}

    public static ChunkPortalData extract(ChunkColumnAccess access) {
        if (access == null) {
            return ChunkPortalData.EMPTY;
        }
        int cx = access.chunkX();
        int cz = access.chunkZ();
        int minY = access.minY();
        int height = access.height();
        if (height < 3) {
            return new ChunkPortalData(cx, cz, new ChunkPortal[0], new int[5], new float[0]);
        }

        // 1. Collect standable levels across all 256 columns in one compact dense representation
        int[] colStart = new int[256];
        int[] colEnd = new int[256];
        int[] nodeAdjY = new int[256 * MAX_LEVELS_PER_COLUMN];
        byte[] nodeWater = new byte[256 * MAX_LEVELS_PER_COLUMN];
        int[] nodeCol = new int[256 * MAX_LEVELS_PER_COLUMN];
        int nodeCount = 0;

        for (int lz = 0; lz < 16; lz++) {
            for (int lx = 0; lx < 16; lx++) {
                int col = (lz << 4) | lx;
                colStart[col] = nodeCount;
                int top = access.columnTopAdjY(lx, lz);
                if (top >= 0) {
                    int startY = Math.min(height - 2, top + 1);
                    int foundInCol = 0;
                    int head = access.blockType4(lx, startY + 1, lz);
                    int feet = access.blockType4(lx, startY, lz);
                    for (int adjY = startY; adjY >= 1 && foundInCol < MAX_LEVELS_PER_COLUMN; adjY--) {
                        int secIdx = (adjY - 1) >>> 4;
                        if (head == PathingBlockType4.AIR.code && feet == PathingBlockType4.AIR.code && access.isSectionEmpty(secIdx)) {
                            int nextY = (secIdx << 4);
                            if (nextY < adjY) {
                                adjY = nextY;
                                if (adjY < 1) {
                                    break;
                                }
                                head = PathingBlockType4.AIR.code;
                                feet = PathingBlockType4.AIR.code;
                            }
                        }
                        int below = access.blockType4(lx, adjY - 1, lz);
                        if (isPassableForMacro(feet, head)) {
                            boolean standable = false;
                            boolean isWater = false;
                            if (feet == PathingBlockType4.WATER.code) {
                                if (head == PathingBlockType4.AIR.code
                                        && (below == PathingBlockType4.WATER.code || PathingBlockType4.isMacroWalkableFloor(below))) {
                                    standable = true;
                                    isWater = true;
                                }
                            } else if (PathingBlockType4.isMacroWalkableFloor(below)) {
                                standable = true;
                            }
                            if (standable) {
                                nodeAdjY[nodeCount] = adjY;
                                nodeWater[nodeCount] = (byte) (isWater ? 1 : 0);
                                nodeCol[nodeCount] = col;
                                nodeCount++;
                                foundInCol++;
                                // Skip 2 blocks below this floor before searching for an underground cavity
                                int jumpTo = adjY - 3;
                                if (jumpTo < 1) {
                                    break;
                                }
                                adjY = jumpTo + 1; // loop decrement brings it to jumpTo
                                head = access.blockType4(lx, jumpTo + 1, lz);
                                feet = access.blockType4(lx, jumpTo, lz);
                                continue;
                            }
                        }
                        head = feet;
                        feet = below;
                    }
                }
                colEnd[col] = nodeCount;
            }
        }

        if (nodeCount == 0) {
            return new ChunkPortalData(cx, cz, new ChunkPortal[0], new int[5], new float[0]);
        }

        // 2. Extract border portals on each of the 4 sides
        List<ChunkPortal> portalList = new ArrayList<>(16);
        int[] portalNodeIds = new int[MAX_PORTALS_PER_SIDE * 4];
        int[] sideOffsets = new int[5];
        int baseX = cx << 4;
        int baseZ = cz << 4;

        for (byte side = 0; side < 4; side++) {
            sideOffsets[side] = portalList.size();
            extractSidePortals(side, cx, cz, baseX, baseZ, minY, colStart, colEnd, nodeAdjY, nodeWater, portalList, portalNodeIds);
        }
        sideOffsets[4] = portalList.size();

        int pCount = portalList.size();
        if (pCount == 0) {
            return new ChunkPortalData(cx, cz, new ChunkPortal[0], sideOffsets, new float[0]);
        }

        ChunkPortal[] portals = portalList.toArray(new ChunkPortal[0]);
        float[] intraCosts = new float[pCount * pCount];
        Arrays.fill(intraCosts, Float.POSITIVE_INFINITY);

        // Map nodeId -> portal list index (a node on a chunk corner could belong to 2 sides)
        int[] nodeToPortalA = new int[nodeCount];
        int[] nodeToPortalB = new int[nodeCount];
        Arrays.fill(nodeToPortalA, -1);
        Arrays.fill(nodeToPortalB, -1);
        for (int p = 0; p < pCount; p++) {
            int nid = portalNodeIds[p];
            if (nodeToPortalA[nid] == -1) {
                nodeToPortalA[nid] = p;
            } else {
                nodeToPortalB[nid] = p;
            }
            intraCosts[p * pCount + p] = 0.0f;
        }

        // 3. Run bounded primitive Dijkstra from each portal inside the 16x16 chunk
        float[] dist = new float[nodeCount];
        int[] heapNodes = new int[Math.max(64, nodeCount * 2)];
        float[] heapKeys = new float[heapNodes.length];

        for (int srcP = 0; srcP < pCount; srcP++) {
            int srcNode = portalNodeIds[srcP];
            Arrays.fill(dist, Float.POSITIVE_INFINITY);
            dist[srcNode] = 0.0f;
            int heapSize = 0;
            heapSize = heapPush(heapNodes, heapKeys, heapSize, srcNode, 0.0f);

            while (heapSize > 0) {
                int cur = heapNodes[0];
                float curD = heapKeys[0];
                heapSize = heapPop(heapNodes, heapKeys, heapSize);
                if (curD > dist[cur] + 1e-4f) {
                    continue;
                }

                int hitA = nodeToPortalA[cur];
                if (hitA >= 0 && curD < intraCosts[srcP * pCount + hitA]) {
                    intraCosts[srcP * pCount + hitA] = curD;
                }
                int hitB = nodeToPortalB[cur];
                if (hitB >= 0 && curD < intraCosts[srcP * pCount + hitB]) {
                    intraCosts[srcP * pCount + hitB] = curD;
                }

                int col = nodeCol[cur];
                int lx = col & 15;
                int lz = col >>> 4;
                int curY = nodeAdjY[cur];
                boolean curWater = nodeWater[cur] != 0;

                // 4 cardinal neighbors
                for (int d = 0; d < 4; d++) {
                    int nx = lx + CARD_DX[d];
                    int nz = lz + CARD_DZ[d];
                    if ((nx & ~15) != 0 || (nz & ~15) != 0) {
                        continue;
                    }
                    int nCol = (nz << 4) | nx;
                    int start = colStart[nCol];
                    int end = colEnd[nCol];
                    for (int nid = start; nid < end; nid++) {
                        int dy = nodeAdjY[nid] - curY;
                        if (dy > 1 || dy < -MAX_DROP) {
                            continue;
                        }
                        if (dy == 1) {
                            int headAboveSrc = access.blockType4(lx, curY + 2, lz);
                            if (headAboveSrc != PathingBlockType4.AIR.code && headAboveSrc != PathingBlockType4.WATER.code) {
                                continue;
                            }
                        }
                        float stepCost = stepCost(dy, curWater || nodeWater[nid] != 0);
                        float nd = curD + stepCost;
                        if (nd < dist[nid]) {
                            dist[nid] = nd;
                            if (heapSize == heapNodes.length) {
                                heapNodes = Arrays.copyOf(heapNodes, heapNodes.length * 2);
                                heapKeys = Arrays.copyOf(heapKeys, heapKeys.length * 2);
                            }
                            heapSize = heapPush(heapNodes, heapKeys, heapSize, nid, nd);
                        }
                    }
                }

                // 4 flat diagonal neighbors (only if both cardinal columns share a passable level at curY)
                if (!curWater) {
                    for (int dx = -1; dx <= 1; dx += 2) {
                        int nx = lx + dx;
                        if ((nx & ~15) != 0) {
                            continue;
                        }
                        for (int dz = -1; dz <= 1; dz += 2) {
                            int nz = lz + dz;
                            if ((nz & ~15) != 0) {
                                continue;
                            }
                            if (!hasLevelAt(colStart, colEnd, nodeAdjY, (lz << 4) | nx, curY)
                                    || !hasLevelAt(colStart, colEnd, nodeAdjY, (nz << 4) | lx, curY)) {
                                continue;
                            }
                            int nCol = (nz << 4) | nx;
                            for (int nid = colStart[nCol]; nid < colEnd[nCol]; nid++) {
                                if (nodeAdjY[nid] == curY && nodeWater[nid] == 0) {
                                    float nd = curD + DIAG_COST;
                                    if (nd < dist[nid]) {
                                        dist[nid] = nd;
                                        if (heapSize == heapNodes.length) {
                                            heapNodes = Arrays.copyOf(heapNodes, heapNodes.length * 2);
                                            heapKeys = Arrays.copyOf(heapKeys, heapKeys.length * 2);
                                        }
                                        heapSize = heapPush(heapNodes, heapKeys, heapSize, nid, nd);
                                    }
                                    break;
                                }
                            }
                        }
                    }
                }
            }
        }

        return new ChunkPortalData(cx, cz, portals, sideOffsets, intraCosts);
    }

    private static boolean hasLevelAt(int[] colStart, int[] colEnd, int[] nodeAdjY, int col, int targetY) {
        for (int i = colStart[col]; i < colEnd[col]; i++) {
            if (nodeAdjY[i] == targetY) {
                return true;
            }
        }
        return false;
    }

    private static boolean isPassableForMacro(int feet, int head) {
        return PathingBlockType4.isMacroPassable(feet) && PathingBlockType4.isMacroPassable(head);
    }

    private static boolean isStandableAt(ChunkColumnAccess access, int lx, int adjY, int lz) {
        if (adjY < 1 || adjY + 1 >= access.height()) {
            return false;
        }
        int feet = access.blockType4(lx, adjY, lz);
        int head = access.blockType4(lx, adjY + 1, lz);
        if (!isPassableForMacro(feet, head)) {
            return false;
        }
        int below = access.blockType4(lx, adjY - 1, lz);
        if (feet == PathingBlockType4.WATER.code) {
            return head == PathingBlockType4.AIR.code
                    && (below == PathingBlockType4.WATER.code || PathingBlockType4.isMacroWalkableFloor(below));
        }
        return PathingBlockType4.isMacroWalkableFloor(below);
    }

    /**
     * Runs a fast bounded intra-chunk BFS from {@code (startWorldX, startWorldY, startWorldZ)} to find the exact
     * distances to all border portals in {@code data} that are genuinely walkable without mining or climbing walls.
     * Unreachable portals receive {@code Float.POSITIVE_INFINITY}.
     */
    public static float[] computeStartPortalCosts(ChunkColumnAccess access, ChunkPortalData data, int startWorldX, int startWorldY, int startWorldZ) {
        int pCount = data.portalCount();
        float[] result = new float[pCount];
        Arrays.fill(result, Float.POSITIVE_INFINITY);
        if (access == null || pCount == 0) {
            return result;
        }
        int minY = access.minY();
        int height = access.height();
        int slx = startWorldX & 15;
        int slz = startWorldZ & 15;
        int startAdjY = startWorldY - minY;

        // Allow snapping by up to 1 block vertically if start is mid-jump or descending onto floor
        int seedAdjY = -1;
        for (int dy = 0; dy >= -2; dy--) {
            if (isStandableAt(access, slx, startAdjY + dy, slz)) {
                seedAdjY = startAdjY + dy;
                break;
            }
        }
        if (seedAdjY < 0 && isStandableAt(access, slx, startAdjY + 1, slz)) {
            seedAdjY = startAdjY + 1;
        }
        if (seedAdjY < 0) {
            return result;
        }

        // Fast bounded BFS inside the 16x16 chunk over reachable (lx, adjY, lz)
        it.unimi.dsi.fastutil.ints.Int2FloatOpenHashMap distMap = new it.unimi.dsi.fastutil.ints.Int2FloatOpenHashMap(256);
        distMap.defaultReturnValue(Float.POSITIVE_INFINITY);
        int[] queue = new int[512];
        int qHead = 0;
        int qTail = 0;
        int seedKey = (seedAdjY << 8) | (slz << 4) | slx;
        distMap.put(seedKey, 0.0f);
        queue[qTail++] = seedKey;

        // Pre-index portal border cells for O(1) hit checks
        int[] portalKeys = new int[pCount];
        for (int i = 0; i < pCount; i++) {
            ChunkPortal p = data.portals[i];
            int pAdjY = p.y - minY;
            portalKeys[i] = (pAdjY << 8) | ((p.z & 15) << 4) | (p.x & 15);
        }

        int visited = 0;
        while (qHead < qTail && visited < 1024) {
            int curKey = queue[qHead++];
            visited++;
            float curD = distMap.get(curKey);
            int lx = curKey & 15;
            int lz = (curKey >>> 4) & 15;
            int curY = curKey >>> 8;

            for (int i = 0; i < pCount; i++) {
                if (portalKeys[i] == curKey && curD < result[i]) {
                    result[i] = curD;
                }
            }

            boolean curWater = access.blockType4(lx, curY, lz) == PathingBlockType4.WATER.code;
            for (int d = 0; d < 4; d++) {
                int nx = lx + CARD_DX[d];
                int nz = lz + CARD_DZ[d];
                if ((nx & ~15) != 0 || (nz & ~15) != 0) {
                    continue;
                }
                for (int dy = 1; dy >= -MAX_DROP; dy--) {
                    int ny = curY + dy;
                    if (ny < 1 || ny + 1 >= height) {
                        continue;
                    }
                    if (!isStandableAt(access, nx, ny, nz)) {
                        continue;
                    }
                    boolean nWater = access.blockType4(nx, ny, nz) == PathingBlockType4.WATER.code;
                    float nd = curD + stepCost(dy, curWater || nWater);
                    int nKey = (ny << 8) | (nz << 4) | nx;
                    if (nd + 1e-4f < distMap.get(nKey)) {
                        distMap.put(nKey, nd);
                        if (qTail == queue.length) {
                            queue = Arrays.copyOf(queue, queue.length * 2);
                        }
                        queue[qTail++] = nKey;
                    }
                    break; // take highest reachable standable level in neighbor column within [curY-3..curY+1]
                }
            }
        }
        return result;
    }

    static float stepCost(int dy, boolean water) {
        if (dy == 0) {
            return water ? WATER_COST : WALK_COST;
        }
        if (dy == 1) {
            return water ? WATER_COST + 3.0f : ASCEND_COST;
        }
        int drop = -dy;
        return DROP_COSTS[drop] + (water ? 2.0f : 0.0f);
    }

    private static final class ActiveRun {
        int startT;
        int endT;
        int lastAdjY;
        int midNodeId;
        int midT;
        int midAdjY;
        boolean inWater;
        int count;
        int[] tList = new int[MAX_PORTAL_SPAN];
        int[] yList = new int[MAX_PORTAL_SPAN];
        int[] nidList = new int[MAX_PORTAL_SPAN];
        boolean[] waterList = new boolean[MAX_PORTAL_SPAN];

        ActiveRun(int t, int adjY, int nid, boolean water) {
            this.startT = t;
            this.endT = t;
            this.lastAdjY = adjY;
            append(t, adjY, nid, water);
        }

        void append(int t, int adjY, int nid, boolean water) {
            tList[count] = t;
            yList[count] = adjY;
            nidList[count] = nid;
            waterList[count] = water;
            count++;
            this.endT = t;
            this.lastAdjY = adjY;
            int mid = count >>> 1;
            this.midT = tList[mid];
            this.midAdjY = yList[mid];
            this.midNodeId = nidList[mid];
            this.inWater = waterList[mid];
        }
    }

    private static void extractSidePortals(
            byte side,
            int cx,
            int cz,
            int baseX,
            int baseZ,
            int minY,
            int[] colStart,
            int[] colEnd,
            int[] nodeAdjY,
            byte[] nodeWater,
            List<ChunkPortal> outPortals,
            int[] outNodeIds
    ) {
        List<ActiveRun> finished = new ArrayList<>();
        List<ActiveRun> active = new ArrayList<>();
        List<ActiveRun> nextActive = new ArrayList<>();

        for (int t = 0; t < 16; t++) {
            int lx;
            int lz;
            switch (side) {
                case ChunkPortal.SIDE_NORTH:
                    lx = t;
                    lz = 0;
                    break;
                case ChunkPortal.SIDE_SOUTH:
                    lx = t;
                    lz = 15;
                    break;
                case ChunkPortal.SIDE_WEST:
                    lx = 0;
                    lz = t;
                    break;
                case ChunkPortal.SIDE_EAST:
                default:
                    lx = 15;
                    lz = t;
                    break;
            }
            int col = (lz << 4) | lx;
            int s = colStart[col];
            int e = colEnd[col];
            boolean[] matchedRun = new boolean[active.size()];
            nextActive.clear();

            for (int nid = s; nid < e; nid++) {
                int y = nodeAdjY[nid];
                boolean w = nodeWater[nid] != 0;
                int bestRun = -1;
                int bestDy = 2;
                for (int r = 0; r < active.size(); r++) {
                    if (matchedRun[r]) {
                        continue;
                    }
                    ActiveRun run = active.get(r);
                    if (run.count >= MAX_PORTAL_SPAN) {
                        continue;
                    }
                    int dy = Math.abs(run.lastAdjY - y);
                    if (dy <= 1 && dy < bestDy) {
                        bestDy = dy;
                        bestRun = r;
                    }
                }
                if (bestRun >= 0) {
                    matchedRun[bestRun] = true;
                    ActiveRun run = active.get(bestRun);
                    run.append(t, y, nid, w);
                    if (run.count >= MAX_PORTAL_SPAN) {
                        finished.add(run);
                    } else {
                        nextActive.add(run);
                    }
                } else {
                    nextActive.add(new ActiveRun(t, y, nid, w));
                }
            }

            for (int r = 0; r < active.size(); r++) {
                if (!matchedRun[r]) {
                    finished.add(active.get(r));
                }
            }

            List<ActiveRun> tmp = active;
            active = nextActive;
            nextActive = tmp;
        }
        finished.addAll(active);

        // Cap per side preferring widest / highest runs
        if (finished.size() > MAX_PORTALS_PER_SIDE) {
            finished.sort((a, b) -> {
                int cmp = Integer.compare(b.count, a.count);
                return cmp != 0 ? cmp : Integer.compare(b.midAdjY, a.midAdjY);
            });
            finished = finished.subList(0, MAX_PORTALS_PER_SIDE);
        }

        boolean horizontalX = (side == ChunkPortal.SIDE_NORTH || side == ChunkPortal.SIDE_SOUTH);
        for (ActiveRun run : finished) {
            int localIdx = outPortals.size();
            int wx = horizontalX ? (baseX + run.midT) : (side == ChunkPortal.SIDE_WEST ? baseX : baseX + 15);
            int wz = horizontalX ? (side == ChunkPortal.SIDE_NORTH ? baseZ : baseZ + 15) : (baseZ + run.midT);
            int wy = minY + run.midAdjY;
            int axisBase = horizontalX ? baseX : baseZ;
            outPortals.add(new ChunkPortal(
                    localIdx, cx, cz, side,
                    wx, wy, wz,
                    axisBase + run.startT, axisBase + run.endT,
                    run.inWater
            ));
            outNodeIds[localIdx] = run.midNodeId;
        }
    }

    private static int heapPush(int[] nodes, float[] keys, int size, int node, float key) {
        int i = size++;
        while (i > 0) {
            int parent = (i - 1) >>> 1;
            if (keys[parent] <= key) {
                break;
            }
            nodes[i] = nodes[parent];
            keys[i] = keys[parent];
            i = parent;
        }
        nodes[i] = node;
        keys[i] = key;
        return size;
    }

    private static int heapPop(int[] nodes, float[] keys, int size) {
        size--;
        if (size == 0) {
            return 0;
        }
        int lastNode = nodes[size];
        float lastKey = keys[size];
        int i = 0;
        int half = size >>> 1;
        while (i < half) {
            int child = (i << 1) + 1;
            int right = child + 1;
            if (right < size && keys[right] < keys[child]) {
                child = right;
            }
            if (lastKey <= keys[child]) {
                break;
            }
            nodes[i] = nodes[child];
            keys[i] = keys[child];
            i = child;
        }
        nodes[i] = lastNode;
        keys[i] = lastKey;
        return size;
    }
}
