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

package baritone.pathing.calc.openset;

import java.util.Arrays;

/**
 * Cache-friendly 0-indexed 4-ary primitive min-heap storing (nodeId, key) pairs for lazy-deletion A* / ARA*.
 * All 4 child keys fit in 32 bytes (half a cache line), cutting tree height in half vs a binary heap
 * and eliminating random-memory {@code heapPosition} writes during sifting.
 */
public final class Primitive4AryHeap {

    private static final int DEFAULT_INITIAL_CAPACITY = 1024;

    private double[] keys;
    private int[] nodeIds;
    private int size;

    public Primitive4AryHeap() {
        this(DEFAULT_INITIAL_CAPACITY);
    }

    public Primitive4AryHeap(int initialCapacity) {
        int cap = Math.max(16, initialCapacity);
        this.keys = new double[cap];
        this.nodeIds = new int[cap];
        this.size = 0;
    }

    public int size() {
        return size;
    }

    public boolean isEmpty() {
        return size == 0;
    }

    public void clear() {
        size = 0;
    }

    public double peekMinKey() {
        if (size == 0) {
            throw new IllegalStateException("Cannot peek empty heap");
        }
        return keys[0];
    }

    public int peekMinNodeId() {
        if (size == 0) {
            throw new IllegalStateException("Cannot peek empty heap");
        }
        return nodeIds[0];
    }

    public void insert(int nodeId, double key) {
        if (size == keys.length) {
            grow();
        }
        int idx = size++;
        double[] k = keys;
        int[] ids = nodeIds;
        while (idx > 0) {
            int parent = (idx - 1) >>> 2;
            double parentKey = k[parent];
            if (key >= parentKey) {
                break;
            }
            k[idx] = parentKey;
            ids[idx] = ids[parent];
            idx = parent;
        }
        k[idx] = key;
        ids[idx] = nodeId;
    }

    public int removeLowestNodeId() {
        if (size == 0) {
            throw new IllegalStateException("Cannot remove from empty heap");
        }
        double[] k = keys;
        int[] ids = nodeIds;
        int result = ids[0];
        int newSize = --size;
        if (newSize == 0) {
            return result;
        }
        double lastKey = k[newSize];
        int lastId = ids[newSize];
        siftDown(k, ids, newSize, 0, lastId, lastKey);
        return result;
    }

    /**
     * Raw accessors for O(N) draining and rebuilding across ARA* weight passes.
     */
    public int rawNodeId(int index) {
        return nodeIds[index];
    }

    public double rawKey(int index) {
        return keys[index];
    }

    public void appendRaw(int nodeId, double key) {
        if (size == keys.length) {
            grow();
        }
        int idx = size++;
        keys[idx] = key;
        nodeIds[idx] = nodeId;
    }

    /**
     * Bottom-up O(N) Floyd 4-ary heapify after bulk {@link #appendRaw(int, double)} calls.
     */
    public void heapify() {
        int n = size;
        if (n <= 1) {
            return;
        }
        double[] k = keys;
        int[] ids = nodeIds;
        for (int i = (n - 2) >>> 2; i >= 0; i--) {
            siftDown(k, ids, n, i, ids[i], k[i]);
        }
    }

    private void grow() {
        int newCap = keys.length << 1;
        keys = Arrays.copyOf(keys, newCap);
        nodeIds = Arrays.copyOf(nodeIds, newCap);
    }

    private static void siftDown(double[] k, int[] ids, int n, int idx, int valId, double valKey) {
        while (true) {
            int c0 = (idx << 2) + 1;
            if (c0 >= n) {
                break;
            }
            int bestChild = c0;
            double bestKey = k[c0];
            int c1 = c0 + 1;
            if (c1 < n) {
                double k1 = k[c1];
                if (k1 < bestKey) {
                    bestKey = k1;
                    bestChild = c1;
                }
                int c2 = c0 + 2;
                if (c2 < n) {
                    double k2 = k[c2];
                    if (k2 < bestKey) {
                        bestKey = k2;
                        bestChild = c2;
                    }
                    int c3 = c0 + 3;
                    if (c3 < n) {
                        double k3 = k[c3];
                        if (k3 < bestKey) {
                            bestKey = k3;
                            bestChild = c3;
                        }
                    }
                }
            }
            if (valKey <= bestKey) {
                break;
            }
            k[idx] = bestKey;
            ids[idx] = ids[bestChild];
            idx = bestChild;
        }
        k[idx] = valKey;
        ids[idx] = valId;
    }
}
