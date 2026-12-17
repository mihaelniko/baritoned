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

import baritone.pathing.calc.openset.Primitive4AryHeap;
import baritone.pathing.movement.CalculationContext;
import baritone.utils.pathing.MutableMoveResult;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import net.minecraft.world.level.block.state.BlockState;

import java.util.Arrays;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Bounded lock-free pool of reusable per-search scratch buffers (block state cache, mining duration caches,
 * primitive 4-ary heap, and ARA* INCONS list). Keeps per-search allocation near zero while keeping
 * {@link NodeArena} strictly per-search so concurrent render reads can never observe recycled slabs.
 */
public final class SearchCachePool {

    public static final int CACHE_SIZE = 1 << CalculationContext.MINING_CACHE_BITS; // 65,536
    private static final int MAX_POOLED = 2;

    private static final ConcurrentLinkedQueue<SearchBuffers> POOL = new ConcurrentLinkedQueue<>();
    private static final AtomicInteger POOL_COUNT = new AtomicInteger();

    private SearchCachePool() {
    }

    public static final class SearchBuffers {
        public final long[] bsiKeys = new long[CACHE_SIZE];
        public final BlockState[] bsiVals = new BlockState[CACHE_SIZE];
        public final long[] miningKeys = new long[CACHE_SIZE];
        public final long[] miningKeysFalling = new long[CACHE_SIZE];
        public final double[] miningVals = new double[CACHE_SIZE];
        public final double[] miningValsFalling = new double[CACHE_SIZE];
        public final Primitive4AryHeap openSet = new Primitive4AryHeap();
        public final IntArrayList inconsList = new IntArrayList(256);
        public final MutableMoveResult moveResult = new MutableMoveResult();

        public SearchBuffers() {
            reset();
        }

        public void reset() {
            Arrays.fill(bsiKeys, -1L);
            Arrays.fill(miningKeys, -1L);
            Arrays.fill(miningKeysFalling, -1L);
            openSet.clear();
            inconsList.clear();
        }
    }

    public static SearchBuffers acquire() {
        SearchBuffers buf = POOL.poll();
        if (buf != null) {
            POOL_COUNT.decrementAndGet();
            buf.reset();
            return buf;
        }
        return new SearchBuffers();
    }

    public static void release(SearchBuffers buf) {
        if (buf == null) {
            return;
        }
        buf.openSet.clear();
        buf.inconsList.clear();
        if (POOL_COUNT.incrementAndGet() <= MAX_POOLED) {
            POOL.offer(buf);
        } else {
            POOL_COUNT.decrementAndGet();
        }
    }
}
