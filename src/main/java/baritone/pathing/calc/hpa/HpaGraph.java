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

import java.util.concurrent.ConcurrentHashMap;

/**
 * Lock-free lazy cache of per-chunk HPA* {@link ChunkPortalData} keyed by packed {@code (chunkX, chunkZ)}.
 * Automatically invalidated per chunk when cached chunks are repacked or pruned.
 */
public final class HpaGraph {

    private static final int MAX_CACHED_CHUNKS = 8192;

    private final ConcurrentHashMap<Long, ChunkPortalData> chunkPortals = new ConcurrentHashMap<>();

    public static long chunkKey(int chunkX, int chunkZ) {
        return ((long) chunkX & 0xFFFFFFFFL) | (((long) chunkZ & 0xFFFFFFFFL) << 32);
    }

    public ChunkPortalData getOrBuild(int chunkX, int chunkZ, ChunkColumnAccess.Provider provider) {
        long key = chunkKey(chunkX, chunkZ);
        ChunkPortalData cached = chunkPortals.get(key);
        if (cached != null) {
            return cached;
        }
        ChunkColumnAccess access = provider.getChunk(chunkX, chunkZ);
        if (access == null) {
            return null;
        }
        ChunkPortalData built = ChunkPortalExtractor.extract(access);
        if (chunkPortals.size() >= MAX_CACHED_CHUNKS) {
            // Evict ~25% of entries instead of wiping the entire cache at once to avoid sudden re-extraction spikes
            int targetEvict = MAX_CACHED_CHUNKS >>> 2;
            int removed = 0;
            for (Long k : chunkPortals.keySet()) {
                if (removed++ >= targetEvict) {
                    break;
                }
                chunkPortals.remove(k);
            }
        }
        ChunkPortalData raced = chunkPortals.putIfAbsent(key, built);
        return raced != null ? raced : built;
    }

    public ChunkPortalData getIfPresent(int chunkX, int chunkZ) {
        return chunkPortals.get(chunkKey(chunkX, chunkZ));
    }

    public void invalidateChunk(int chunkX, int chunkZ) {
        chunkPortals.remove(chunkKey(chunkX, chunkZ));
    }

    public void clear() {
        chunkPortals.clear();
    }

    public int cachedChunkCount() {
        return chunkPortals.size();
    }
}
