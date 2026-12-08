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

package baritone.cache;

import baritone.utils.accessor.IPalettedContainer;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.GlobalPalette;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.SingleValuePalette;

import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Per-level inverted index mapping each {@link Block} to the 16x16x16 loaded chunk sections whose palette contains it.
 * Maintained incrementally on chunk load, chunk unload, and block change events, with lazy self-healing indexing
 * for any chunk already loaded before initialization.
 */
public final class WorldSectionIndex {

    private static final Map<Level, WorldSectionIndex> BY_LEVEL = Collections.synchronizedMap(new WeakHashMap<>());
    private static final Block[] GLOBAL_PALETTE_MARKER = new Block[0];
    private static final Block[] EMPTY_BLOCKS = new Block[0];

    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
    private final IdentityHashMap<Block, LongOpenHashSet> blockToSections = new IdentityHashMap<>(256);
    private final Long2ObjectOpenHashMap<Block[]> sectionToBlocks = new Long2ObjectOpenHashMap<>(4096);
    private final LongOpenHashSet globalPaletteSections = new LongOpenHashSet();
    private final Long2IntOpenHashMap indexedChunkSectionCounts = new Long2IntOpenHashMap(1024);

    public WorldSectionIndex() {
        this.indexedChunkSectionCounts.defaultReturnValue(-1);
    }

    public static WorldSectionIndex forLevel(Level level) {
        if (level == null) {
            return null;
        }
        synchronized (BY_LEVEL) {
            return BY_LEVEL.computeIfAbsent(level, k -> new WorldSectionIndex());
        }
    }

    public static void clearLevel(Level level) {
        if (level == null) {
            return;
        }
        WorldSectionIndex index = BY_LEVEL.remove(level);
        if (index != null) {
            index.clear();
        }
    }

    public static long chunkKey(int chunkX, int chunkZ) {
        return ((long) chunkX & 0xFFFFFFFFL) | (((long) chunkZ & 0xFFFFFFFFL) << 32);
    }

    /**
     * Packs signed 26-bit {@code chunkX}, signed 26-bit {@code chunkZ}, and 12-bit {@code sectionIdx} into a collision-free {@code long}.
     */
    public static long sectionKey(int chunkX, int sectionIdx, int chunkZ) {
        return (((long) chunkX & 0x3FFFFFFL) << 38)
                | (((long) chunkZ & 0x3FFFFFFL) << 12)
                | ((long) sectionIdx & 0xFFFL);
    }

    public static int keyChunkX(long sectionKey) {
        return (int) (sectionKey >> 38);
    }

    public static int keyChunkZ(long sectionKey) {
        return (int) ((sectionKey << 26) >> 38);
    }

    public static int keySectionIdx(long sectionKey) {
        return (int) (sectionKey & 0xFFFL);
    }

    public void clear() {
        lock.writeLock().lock();
        try {
            blockToSections.clear();
            sectionToBlocks.clear();
            globalPaletteSections.clear();
            indexedChunkSectionCounts.clear();
        } finally {
            lock.writeLock().unlock();
        }
    }

    public boolean isChunkIndexed(int chunkX, int chunkZ) {
        lock.readLock().lock();
        try {
            return indexedChunkSectionCounts.get(chunkKey(chunkX, chunkZ)) >= 0;
        } finally {
            lock.readLock().unlock();
        }
    }

    public void ensureChunkIndexed(LevelChunk chunk) {
        if (chunk == null || chunk.isEmpty()) {
            return;
        }
        int cx = chunk.getPos().x();
        int cz = chunk.getPos().z();
        if (isChunkIndexed(cx, cz)) {
            return;
        }
        indexChunk(chunk);
    }

    /**
     * Indexes all sections of {@code chunk}, extracting palettes outside the write lock.
     */
    public void indexChunk(LevelChunk chunk) {
        if (chunk == null || chunk.isEmpty()) {
            return;
        }
        int cx = chunk.getPos().x();
        int cz = chunk.getPos().z();
        LevelChunkSection[] sections = chunk.getSections();
        int numSections = sections.length;
        Block[][] extracted = new Block[numSections][];
        for (int s = 0; s < numSections; s++) {
            extracted[s] = extractSectionBlocks(sections[s]);
        }

        lock.writeLock().lock();
        try {
            long ck = chunkKey(cx, cz);
            int prevCount = indexedChunkSectionCounts.get(ck);
            if (prevCount > numSections) {
                for (int s = numSections; s < prevCount; s++) {
                    unregisterSectionLocked(sectionKey(cx, s, cz));
                }
            }
            for (int s = 0; s < numSections; s++) {
                replaceSectionLocked(sectionKey(cx, s, cz), extracted[s]);
            }
            indexedChunkSectionCounts.put(ck, numSections);
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Updates only the sections marked in {@code dirtySectionMask} for an already-loaded chunk.
     */
    public void refreshDirtySections(LevelChunk chunk, long dirtySectionMask) {
        if (chunk == null || chunk.isEmpty() || dirtySectionMask == 0L) {
            return;
        }
        int cx = chunk.getPos().x();
        int cz = chunk.getPos().z();
        if (dirtySectionMask == -1L || !isChunkIndexed(cx, cz)) {
            indexChunk(chunk);
            return;
        }
        LevelChunkSection[] sections = chunk.getSections();
        int limit = Math.min(64, sections.length);
        long mask = dirtySectionMask;
        // Extract outside write lock
        int count = Long.bitCount(mask & (limit == 64 ? -1L : ((1L << limit) - 1L)));
        if (count == 0) {
            return;
        }
        int[] secIndices = new int[count];
        Block[][] extracted = new Block[count][];
        int k = 0;
        while (mask != 0L) {
            int s = Long.numberOfTrailingZeros(mask);
            mask &= mask - 1L;
            if (s >= limit) {
                break;
            }
            secIndices[k] = s;
            extracted[k] = extractSectionBlocks(sections[s]);
            k++;
        }

        lock.writeLock().lock();
        try {
            for (int i = 0; i < k; i++) {
                replaceSectionLocked(sectionKey(cx, secIndices[i], cz), extracted[i]);
            }
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Indexes a single section directly (useful for targeted refreshes and unit tests).
     */
    public void indexSection(int chunkX, int sectionIdx, int chunkZ, LevelChunkSection section, int totalSectionsInChunk) {
        Block[] blocks = extractSectionBlocks(section);
        lock.writeLock().lock();
        try {
            replaceSectionLocked(sectionKey(chunkX, sectionIdx, chunkZ), blocks);
            long ck = chunkKey(chunkX, chunkZ);
            int cur = indexedChunkSectionCounts.get(ck);
            if (cur < totalSectionsInChunk) {
                indexedChunkSectionCounts.put(ck, totalSectionsInChunk);
            }
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Registers a pre-extracted section palette directly (for unit tests exercising GlobalPalette or palette updates).
     */
    void indexSectionBlocks(int chunkX, int sectionIdx, int chunkZ, Block[] blocks, boolean isGlobalPalette, int totalSectionsInChunk) {
        lock.writeLock().lock();
        try {
            replaceSectionLocked(sectionKey(chunkX, sectionIdx, chunkZ), isGlobalPalette ? GLOBAL_PALETTE_MARKER : blocks);
            long ck = chunkKey(chunkX, chunkZ);
            int cur = indexedChunkSectionCounts.get(ck);
            if (cur < totalSectionsInChunk) {
                indexedChunkSectionCounts.put(ck, totalSectionsInChunk);
            }
        } finally {
            lock.writeLock().unlock();
        }
    }

    public void removeChunk(int chunkX, int chunkZ) {
        lock.writeLock().lock();
        try {
            long ck = chunkKey(chunkX, chunkZ);
            int numSections = indexedChunkSectionCounts.remove(ck);
            if (numSections <= 0) {
                return;
            }
            for (int s = 0; s < numSections; s++) {
                unregisterSectionLocked(sectionKey(chunkX, s, chunkZ));
            }
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Returns all indexed section keys within {@code [centerChunkX ± radius, centerChunkZ ± radius]} whose palette
     * contains at least one block in {@code targetBlocks} (plus any GlobalPalette sections in range), sorted
     * nearest-first by {@code (chunkDistSq, |sectionIdx - playerSectionIdx|)}.
     */
    public long[] querySections(Collection<Block> targetBlocks, int centerChunkX, int centerChunkZ, int playerSectionIdx, int radius) {
        if (targetBlocks == null || targetBlocks.isEmpty() || radius < 0) {
            return new long[0];
        }
        long[] rawKeys;
        int count = 0;
        lock.readLock().lock();
        try {
            boolean needDedup = targetBlocks.size() > 1 || !globalPaletteSections.isEmpty();
            if (!needDedup) {
                Block only = targetBlocks.iterator().next();
                LongOpenHashSet set = blockToSections.get(only);
                if (set == null || set.isEmpty()) {
                    return new long[0];
                }
                rawKeys = new long[set.size()];
                LongIterator it = set.iterator();
                while (it.hasNext()) {
                    long sk = it.nextLong();
                    if (inRadius(sk, centerChunkX, centerChunkZ, radius)) {
                        rawKeys[count++] = sk;
                    }
                }
            } else {
                LongOpenHashSet matched = new LongOpenHashSet();
                for (Block b : targetBlocks) {
                    LongOpenHashSet set = blockToSections.get(b);
                    if (set == null || set.isEmpty()) {
                        continue;
                    }
                    LongIterator it = set.iterator();
                    while (it.hasNext()) {
                        long sk = it.nextLong();
                        if (inRadius(sk, centerChunkX, centerChunkZ, radius)) {
                            matched.add(sk);
                        }
                    }
                }
                if (!globalPaletteSections.isEmpty()) {
                    LongIterator it = globalPaletteSections.iterator();
                    while (it.hasNext()) {
                        long sk = it.nextLong();
                        if (inRadius(sk, centerChunkX, centerChunkZ, radius)) {
                            matched.add(sk);
                        }
                    }
                }
                if (matched.isEmpty()) {
                    return new long[0];
                }
                rawKeys = matched.toLongArray();
                count = rawKeys.length;
            }
        } finally {
            lock.readLock().unlock();
        }

        if (count == 0) {
            return new long[0];
        }
        if (count < rawKeys.length) {
            long[] trimmed = new long[count];
            System.arraycopy(rawKeys, 0, trimmed, 0, count);
            rawKeys = trimmed;
        }
        sortByDistance(rawKeys, centerChunkX, centerChunkZ, playerSectionIdx);
        return rawKeys;
    }

    public int indexedChunkCount() {
        lock.readLock().lock();
        try {
            return indexedChunkSectionCounts.size();
        } finally {
            lock.readLock().unlock();
        }
    }

    public int indexedSectionCount() {
        lock.readLock().lock();
        try {
            return sectionToBlocks.size();
        } finally {
            lock.readLock().unlock();
        }
    }

    private static boolean inRadius(long sectionKey, int centerCx, int centerCz, int radius) {
        int dx = Math.abs(keyChunkX(sectionKey) - centerCx);
        if (dx > radius) {
            return false;
        }
        int dz = Math.abs(keyChunkZ(sectionKey) - centerCz);
        return dz <= radius;
    }

    private static void sortByDistance(long[] keys, int centerCx, int centerCz, int playerSec) {
        int n = keys.length;
        if (n <= 1) {
            return;
        }
        // Pack sort key: (chunkDistSq << 16) | sectionYDist, then quicksort parallel to keys
        long[] scores = new long[n];
        for (int i = 0; i < n; i++) {
            long sk = keys[i];
            long dx = keyChunkX(sk) - centerCx;
            long dz = keyChunkZ(sk) - centerCz;
            long distSq = dx * dx + dz * dz;
            long dy = Math.abs(keySectionIdx(sk) - playerSec);
            scores[i] = (distSq << 16) | (dy & 0xFFFFL);
        }
        quickSort(keys, scores, 0, n - 1);
    }

    private static void quickSort(long[] keys, long[] scores, int low, int high) {
        while (low < high) {
            if (high - low < 16) {
                for (int i = low + 1; i <= high; i++) {
                    long k = keys[i];
                    long s = scores[i];
                    int j = i - 1;
                    while (j >= low && scores[j] > s) {
                        keys[j + 1] = keys[j];
                        scores[j + 1] = scores[j];
                        j--;
                    }
                    keys[j + 1] = k;
                    scores[j + 1] = s;
                }
                return;
            }
            int mid = (low + high) >>> 1;
            long pivot = scores[mid];
            int i = low;
            int j = high;
            while (i <= j) {
                while (scores[i] < pivot) i++;
                while (scores[j] > pivot) j--;
                if (i <= j) {
                    long tk = keys[i]; keys[i] = keys[j]; keys[j] = tk;
                    long ts = scores[i]; scores[i] = scores[j]; scores[j] = ts;
                    i++;
                    j--;
                }
            }
            if (j - low < high - i) {
                if (low < j) quickSort(keys, scores, low, j);
                low = i;
            } else {
                if (i < high) quickSort(keys, scores, i, high);
                high = j;
            }
        }
    }

    private void replaceSectionLocked(long sectionKey, Block[] newBlocks) {
        unregisterSectionLocked(sectionKey);
        if (newBlocks == null || (newBlocks != GLOBAL_PALETTE_MARKER && newBlocks.length == 0)) {
            return;
        }
        sectionToBlocks.put(sectionKey, newBlocks);
        if (newBlocks == GLOBAL_PALETTE_MARKER) {
            globalPaletteSections.add(sectionKey);
            return;
        }
        for (Block b : newBlocks) {
            LongOpenHashSet set = blockToSections.get(b);
            if (set == null) {
                set = new LongOpenHashSet(8);
                blockToSections.put(b, set);
            }
            set.add(sectionKey);
        }
    }

    private void unregisterSectionLocked(long sectionKey) {
        Block[] old = sectionToBlocks.remove(sectionKey);
        if (old == null) {
            return;
        }
        if (old == GLOBAL_PALETTE_MARKER) {
            globalPaletteSections.remove(sectionKey);
            return;
        }
        for (Block b : old) {
            LongOpenHashSet set = blockToSections.get(b);
            if (set != null) {
                set.remove(sectionKey);
                if (set.isEmpty()) {
                    blockToSections.remove(b);
                }
            }
        }
    }

    @SuppressWarnings("unchecked")
    static Block[] extractSectionBlocks(LevelChunkSection section) {
        if (section == null || section.hasOnlyAir()) {
            return EMPTY_BLOCKS;
        }
        PalettedContainer<BlockState> container = section.getStates();
        if (container instanceof IPalettedContainer<?>) {
            IPalettedContainer.IData<BlockState> data = ((IPalettedContainer<BlockState>) container).getData();
            if (data != null) {
                return extractBlocksFromPalette(data.getPalette());
            }
        }
        // Fast O(paletteSize) fallback using MC 26.3 PalettedContainer.forEachInPalette (works even without Mixin in tests)
        if (container.bitsPerEntry() > 8) {
            return GLOBAL_PALETTE_MARKER;
        }
        Set<Block> distinct = Collections.newSetFromMap(new IdentityHashMap<>(16));
        container.forEachInPalette(st -> {
            if (st != null && !st.isAir()) {
                distinct.add(st.getBlock());
            }
        });
        return distinct.isEmpty() ? EMPTY_BLOCKS : distinct.toArray(new Block[0]);
    }

    static Block[] extractBlocksFromPalette(Palette<BlockState> palette) {
        if (palette == null) {
            return EMPTY_BLOCKS;
        }
        if (palette instanceof GlobalPalette) {
            return GLOBAL_PALETTE_MARKER;
        }
        if (palette instanceof SingleValuePalette) {
            BlockState st = palette.valueFor(0);
            if (st == null || st.isAir()) {
                return EMPTY_BLOCKS;
            }
            return new Block[]{st.getBlock()};
        }
        int size = palette.getSize();
        if (size <= 0) {
            return EMPTY_BLOCKS;
        }
        Set<Block> distinct = Collections.newSetFromMap(new IdentityHashMap<>(Math.min(size, 32)));
        for (int i = 0; i < size; i++) {
            BlockState st = palette.valueFor(i);
            if (st != null && !st.isAir()) {
                distinct.add(st.getBlock());
            }
        }
        return distinct.isEmpty() ? EMPTY_BLOCKS : distinct.toArray(new Block[0]);
    }
}
