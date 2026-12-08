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
import baritone.api.pathing.goals.GoalBlock;
import baritone.pathing.calc.openset.Primitive4AryHeap;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.PriorityQueue;
import java.util.Random;

import static org.junit.Assert.*;

public class NodeArenaAndHeapTest {

    @BeforeClass
    public static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    public void nodeArenaAllocatesAcrossSlabsAndNegativeExtremeCoords() {
        Goal goal = new GoalBlock(100, 64, -100);
        NodeArena arena = new NodeArena(1024, 0.75f, true);

        // Allocate > 20,000 nodes to cross SLAB_SIZE (16,384) boundary
        int total = 20_500;
        int[] ids = new int[total];
        for (int i = 0; i < total; i++) {
            int x = (i % 100) - 50;
            int z = ((i / 100) % 100) - 50;
            int y = (i / 10_000) * 10 - 20;
            int id = arena.getOrCreateNode(x, y, z, goal);
            assertEquals(i, id);
            ids[i] = id;
            arena.relax(id, i > 0 ? i - 1 : -1, i * 1.5, (byte) (i % 22), (byte) (i % 8));
            arena.setFavor(id, 1.25f);
        }
        assertEquals(total, arena.size());

        // Verify exact retrieval of all nodes (including across slab 0 -> slab 1 and cell cache evictions)
        for (int i = 0; i < total; i++) {
            int x = (i % 100) - 50;
            int z = ((i / 100) % 100) - 50;
            int y = (i / 10_000) * 10 - 20;
            assertEquals(ids[i], arena.getOrCreateNode(x, y, z, goal));
            assertEquals(x, arena.x(ids[i]));
            assertEquals(y, arena.y(ids[i]));
            assertEquals(z, arena.z(ids[i]));
            assertEquals(i * 1.5, arena.g(ids[i]), 1e-12);
            assertEquals((byte) (i % 22), arena.moveOrd(ids[i]));
            assertEquals((byte) (i % 8), arena.prevDir(ids[i]));
            assertEquals(1.25f, arena.favor(ids[i]), 1e-6f);
            assertNotNull(arena.slabForRead(ids[i]));
        }

        // Verify negative X/Z and extreme Y (-2048 .. +2048) collision-free cell keying and 4-entry cache eviction
        int[][] extremeCoords = {
                {-1, -2048, -1},
                {-8, -2048, -8},
                {-9, -2047, -9},
                {-1_000_000, -1024, 2_000_000},
                {2_000_000, 2048, -1_000_000},
                {0, 2048, 0},
                {0, -2048, 0},
                {-30_000_000, 320, -30_000_000},
                {30_000_000, -64, 30_000_000}
        };
        int[] extremeIds = new int[extremeCoords.length];
        for (int i = 0; i < extremeCoords.length; i++) {
            int[] c = extremeCoords[i];
            extremeIds[i] = arena.getOrCreateNode(c[0], c[1], c[2], goal);
        }
        // Re-query in reverse order to force 4-entry cell cache eviction and map hits
        for (int i = extremeCoords.length - 1; i >= 0; i--) {
            int[] c = extremeCoords[i];
            int id = arena.getOrCreateNode(c[0], c[1], c[2], goal);
            assertEquals(extremeIds[i], id);
            assertEquals(c[0], arena.x(id));
            assertEquals(c[1], arena.y(id));
            assertEquals(c[2], arena.z(id));
        }
    }

    @Test(expected = IllegalStateException.class)
    public void nodeArenaRejectsNaNHeuristic() {
        NodeArena arena = new NodeArena(64, 0.75f, false);
        arena.getOrCreateNode(0, 0, 0, new Goal() {
            @Override
            public boolean isInGoal(int x, int y, int z) {
                return false;
            }

            @Override
            public double heuristic(int x, int y, int z) {
                return Double.NaN;
            }
        });
    }

    @Test
    public void primitive4AryHeapMatchesSortedOrderAcrossRandomWorkloads() {
        Random rng = new Random(42L);
        int[] sizes = {1, 2, 3, 4, 5, 17, 100, 1_000, 10_000};
        for (int n : sizes) {
            Primitive4AryHeap heap = new Primitive4AryHeap(16);
            PriorityQueue<Double> ref = new PriorityQueue<>(n);
            for (int i = 0; i < n; i++) {
                double key = rng.nextDouble() * 10_000.0 - 5_000.0;
                heap.insert(i, key);
                ref.add(key);
            }
            assertEquals(n, heap.size());
            while (!ref.isEmpty()) {
                double expected = ref.poll();
                assertEquals(expected, heap.peekMinKey(), 0.0);
                heap.removeLowestNodeId();
            }
            assertTrue(heap.isEmpty());
        }
    }

    @Test
    public void primitive4AryHeapLazyDeletionAndTieBreaking() {
        Primitive4AryHeap heap = new Primitive4AryHeap();

        // Lazy deletion: push node 7 with key 50, then improved key 20, then 10
        double[] currentG = new double[10];
        double[] h = new double[10];
        h[7] = 5.0;
        currentG[7] = 45.0;
        heap.insert(7, AStarPathFinder.heapKey(45.0, h[7], 1.0));
        currentG[7] = 15.0;
        heap.insert(7, AStarPathFinder.heapKey(15.0, h[7], 1.0));
        currentG[7] = 5.0;
        heap.insert(7, AStarPathFinder.heapKey(5.0, h[7], 1.0));

        int poppedCount = 0;
        boolean[] closed = new boolean[10];
        while (!heap.isEmpty()) {
            double key = heap.peekMinKey();
            int id = heap.removeLowestNodeId();
            if (closed[id] || key > AStarPathFinder.heapKey(currentG[id], h[id], 1.0) + 1e-12) {
                continue;
            }
            closed[id] = true;
            assertEquals(7, id);
            assertEquals(AStarPathFinder.heapKey(5.0, h[7], 1.0), key, 0.0);
            poppedCount++;
        }
        assertEquals(1, poppedCount);

        // Equal-f tie breaking with 1e-13 ULP noise: smaller h (larger g) must win
        double baseF = 100.0;
        // Node A: g = 50, h = 50 (slightly negative ULP noise -1e-13)
        double gA = 50.0 - 1e-13;
        double hA = 50.0;
        // Node B: g = 90, h = 10 (slightly positive ULP noise +1e-13)
        double gB = 90.0 + 1e-13;
        double hB = 10.0;
        // Node C: g = 99, h = 1 (+1e-13 ULP noise)
        double gC = 99.0 + 1e-13;
        double hC = 1.0;

        heap.clear();
        heap.insert(1, AStarPathFinder.heapKey(gA, hA, 1.0));
        heap.insert(2, AStarPathFinder.heapKey(gB, hB, 1.0));
        heap.insert(3, AStarPathFinder.heapKey(gC, hC, 1.0));

        assertEquals(baseF, gA + hA, 1e-12);
        assertEquals(baseF, gB + hB, 1e-12);
        assertEquals(baseF, gC + hC, 1e-12);
        assertEquals(3, heap.removeLowestNodeId()); // h = 1 wins first
        assertEquals(2, heap.removeLowestNodeId()); // h = 10 wins second
        assertEquals(1, heap.removeLowestNodeId()); // h = 50 last
    }

    @Test
    public void primitive4AryHeapBulkHeapifyMatchesSortedOrder() {
        Random rng = new Random(1337L);
        Primitive4AryHeap heap = new Primitive4AryHeap();
        PriorityQueue<Double> ref = new PriorityQueue<>();
        for (int i = 0; i < 2000; i++) {
            double k = rng.nextDouble() * 1000.0;
            heap.appendRaw(i, k);
            ref.add(k);
        }
        heap.heapify();
        while (!ref.isEmpty()) {
            assertEquals(ref.poll(), heap.peekMinKey(), 0.0);
            heap.removeLowestNodeId();
        }
        assertTrue(heap.isEmpty());
    }
}
