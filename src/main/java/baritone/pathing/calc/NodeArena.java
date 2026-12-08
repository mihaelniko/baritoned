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

import baritone.api.pathing.goals.Goal;
import baritone.api.pathing.movement.ActionCosts;
import baritone.api.utils.SettingsUtil;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * Structure-of-Arrays (SoA) node storage with slab allocation and 8x4x8 primitive spatial cells.
 * Slabs are published via {@link AtomicReferenceArray} for JMM-safe concurrent main-thread reads
 * (rendering / live path queries) while the search thread expands nodes.
 */
final class NodeArena {

    static final int SLAB_BITS = 14;
    static final int SLAB_SIZE = 1 << SLAB_BITS; // 16,384 nodes per slab
    static final int SLAB_MASK = SLAB_SIZE - 1;
    static final int MAX_SLABS = 1024; // up to 16,777,216 nodes

    static final int CELL_BITS_X = 3;
    static final int CELL_BITS_Y = 2;
    static final int CELL_BITS_Z = 3;
    static final int CELL_SIZE = 1 << (CELL_BITS_X + CELL_BITS_Y + CELL_BITS_Z); // 256 ints = 1 KiB

    static final byte FLAG_IN_INCONS = 1;
    static final byte FLAG_REBUILD_QUEUED = 2;

    static final class Slab {
        final int[] x = new int[SLAB_SIZE];
        final int[] y = new int[SLAB_SIZE];
        final int[] z = new int[SLAB_SIZE];
        final int[] prevId = new int[SLAB_SIZE];
        final double[] g = new double[SLAB_SIZE];
        final double[] h = new double[SLAB_SIZE];
        final byte[] moveOrd = new byte[SLAB_SIZE];
        final byte[] prevDir = new byte[SLAB_SIZE];
        final int[] closedIter = new int[SLAB_SIZE];
        final byte[] flags = new byte[SLAB_SIZE];
        final float[] favor;

        Slab(boolean isFavoring) {
            Arrays.fill(prevId, -1);
            Arrays.fill(g, ActionCosts.COST_INF);
            Arrays.fill(moveOrd, (byte) -1);
            Arrays.fill(prevDir, (byte) -1);
            this.favor = isFavoring ? new float[SLAB_SIZE] : null;
        }
    }

    private final AtomicReferenceArray<Slab> slabs = new AtomicReferenceArray<>(MAX_SLABS);
    // Search-thread-local mirror of slabs (append-only, never mutated once set) to avoid volatile loads in the hot loop
    private final Slab[] localSlabs = new Slab[MAX_SLABS];
    private final Long2ObjectOpenHashMap<int[]> cells;
    private final boolean isFavoring;

    // 4-entry inline cell cache updated round-robin on miss
    private long cellKey0, cellKey1, cellKey2, cellKey3;
    private int[] cell0, cell1, cell2, cell3;
    private int cacheCursor;

    // Cached current write slab for the search thread
    private int activeSlabIdx = -1;
    private Slab activeSlab;

    private int size;

    NodeArena(int initialMapSize, float loadFactor, boolean isFavoring) {
        this.cells = new Long2ObjectOpenHashMap<>(initialMapSize, loadFactor);
        this.isFavoring = isFavoring;
    }

    int size() {
        return size;
    }

    Slab slabForRead(int nodeId) {
        int slabIdx = nodeId >>> SLAB_BITS;
        if (slabIdx < 0 || slabIdx >= MAX_SLABS) {
            return null;
        }
        return slabs.get(slabIdx);
    }

    int getOrCreateNode(int x, int y, int z, Goal goal) {
        long cellKey = ((long) ((x >> CELL_BITS_X) & 0x3FFFFFF) << 38)
                | ((long) ((z >> CELL_BITS_Z) & 0x3FFFFFF) << 12)
                | ((y >> CELL_BITS_Y) & 0xFFF);

        int[] cell;
        if (cellKey == cellKey0 && cell0 != null) {
            cell = cell0;
        } else if (cellKey == cellKey1 && cell1 != null) {
            cell = cell1;
        } else if (cellKey == cellKey2 && cell2 != null) {
            cell = cell2;
        } else if (cellKey == cellKey3 && cell3 != null) {
            cell = cell3;
        } else {
            cell = cells.get(cellKey);
            if (cell == null) {
                cell = new int[CELL_SIZE];
                cells.put(cellKey, cell);
            }
            switch (cacheCursor) {
                case 0 -> { cellKey0 = cellKey; cell0 = cell; }
                case 1 -> { cellKey1 = cellKey; cell1 = cell; }
                case 2 -> { cellKey2 = cellKey; cell2 = cell; }
                default -> { cellKey3 = cellKey; cell3 = cell; }
            }
            cacheCursor = (cacheCursor + 1) & 3;
        }

        int cellIndex = ((y & 3) << 6) | ((z & 7) << 3) | (x & 7);
        int stored = cell[cellIndex];
        if (stored != 0) {
            return stored - 1;
        }

        double heuristic = goal.heuristic(x, y, z);
        if (Double.isNaN(heuristic)) {
            throw new IllegalStateException(String.format(
                    "%s calculated implausible heuristic NaN at %s %s %s",
                    goal,
                    SettingsUtil.maybeCensor(x),
                    SettingsUtil.maybeCensor(y),
                    SettingsUtil.maybeCensor(z)));
        }

        int nodeId = size;
        int slabIdx = nodeId >>> SLAB_BITS;
        int off = nodeId & SLAB_MASK;
        Slab slab = activeSlab;
        if (slabIdx != activeSlabIdx) {
            if (slabIdx >= MAX_SLABS) {
                throw new IllegalStateException("NodeArena exceeded maximum capacity of " + (MAX_SLABS * SLAB_SIZE) + " nodes");
            }
            slab = new Slab(isFavoring);
            slabs.set(slabIdx, slab);
            localSlabs[slabIdx] = slab;
            activeSlab = slab;
            activeSlabIdx = slabIdx;
        }

        slab.x[off] = x;
        slab.y[off] = y;
        slab.z[off] = z;
        slab.h[off] = heuristic;
        // prevId = -1, g = COST_INF, moveOrd = -1, prevDir = -1, closedIter = 0, flags = 0, favor = 0f already initialized in Slab

        cell[cellIndex] = nodeId + 1;
        size = nodeId + 1;
        return nodeId;
    }

    int x(int nodeId) {
        return localSlabs[nodeId >>> SLAB_BITS].x[nodeId & SLAB_MASK];
    }

    int y(int nodeId) {
        return localSlabs[nodeId >>> SLAB_BITS].y[nodeId & SLAB_MASK];
    }

    int z(int nodeId) {
        return localSlabs[nodeId >>> SLAB_BITS].z[nodeId & SLAB_MASK];
    }

    int prevId(int nodeId) {
        return localSlabs[nodeId >>> SLAB_BITS].prevId[nodeId & SLAB_MASK];
    }

    void setPrevId(int nodeId, int prevId) {
        localSlabs[nodeId >>> SLAB_BITS].prevId[nodeId & SLAB_MASK] = prevId;
    }

    double g(int nodeId) {
        return localSlabs[nodeId >>> SLAB_BITS].g[nodeId & SLAB_MASK];
    }

    void setG(int nodeId, double g) {
        localSlabs[nodeId >>> SLAB_BITS].g[nodeId & SLAB_MASK] = g;
    }

    double h(int nodeId) {
        return localSlabs[nodeId >>> SLAB_BITS].h[nodeId & SLAB_MASK];
    }

    byte moveOrd(int nodeId) {
        return localSlabs[nodeId >>> SLAB_BITS].moveOrd[nodeId & SLAB_MASK];
    }

    void setMoveOrd(int nodeId, byte moveOrd) {
        localSlabs[nodeId >>> SLAB_BITS].moveOrd[nodeId & SLAB_MASK] = moveOrd;
    }

    byte prevDir(int nodeId) {
        return localSlabs[nodeId >>> SLAB_BITS].prevDir[nodeId & SLAB_MASK];
    }

    void setPrevDir(int nodeId, byte prevDir) {
        localSlabs[nodeId >>> SLAB_BITS].prevDir[nodeId & SLAB_MASK] = prevDir;
    }

    boolean isClosed(int nodeId, int searchIter) {
        return localSlabs[nodeId >>> SLAB_BITS].closedIter[nodeId & SLAB_MASK] == searchIter;
    }

    void setClosed(int nodeId, int searchIter) {
        localSlabs[nodeId >>> SLAB_BITS].closedIter[nodeId & SLAB_MASK] = searchIter;
    }

    byte flags(int nodeId) {
        return localSlabs[nodeId >>> SLAB_BITS].flags[nodeId & SLAB_MASK];
    }

    void setFlags(int nodeId, byte flags) {
        localSlabs[nodeId >>> SLAB_BITS].flags[nodeId & SLAB_MASK] = flags;
    }

    float favor(int nodeId) {
        return localSlabs[nodeId >>> SLAB_BITS].favor[nodeId & SLAB_MASK];
    }

    void setFavor(int nodeId, float favor) {
        localSlabs[nodeId >>> SLAB_BITS].favor[nodeId & SLAB_MASK] = favor;
    }

    /**
     * Combined relaxation write touching a single slab lookup.
     */
    void relax(int nodeId, int prevId, double g, byte moveOrd, byte prevDir) {
        Slab slab = localSlabs[nodeId >>> SLAB_BITS];
        int off = nodeId & SLAB_MASK;
        slab.prevId[off] = prevId;
        slab.g[off] = g;
        slab.moveOrd[off] = moveOrd;
        slab.prevDir[off] = prevDir;
    }
}
