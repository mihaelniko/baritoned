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

import baritone.Baritone;
import baritone.api.BaritoneAPI;
import baritone.api.IBaritone;
import baritone.api.cache.ICachedWorld;
import baritone.api.cache.IWorldData;
import baritone.api.utils.Helper;
import baritone.pathing.calc.hpa.HpaGraph;
import com.google.common.cache.CacheBuilder;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.dimension.DimensionType;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;

/**
 * Lock-free cached world backed by {@link ConcurrentHashMap} region storage, per-region disk load locks,
 * incremental dirty-section packing, and chunk update invalidation hooks.
 *
 * @author Brady
 * @since 8/4/2018
 */
public final class CachedWorld implements ICachedWorld, Helper {

    /**
     * The maximum number of regions in any direction from (0,0)
     */
    private static final int REGION_MAX = 30_000_000 / 512 + 1;

    private static final ScheduledExecutorService CACHE_SAVER = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "Baritone-CacheSaver");
        thread.setDaemon(true);
        return thread;
    });

    private static final AtomicInteger CACHE_IO_THREAD_ID = new AtomicInteger(1);
    private static final ExecutorService CACHE_IO_EXECUTOR = Executors.newFixedThreadPool(2, r -> {
        Thread thread = new Thread(r, "Baritone-CacheIO-" + CACHE_IO_THREAD_ID.getAndIncrement());
        thread.setDaemon(true);
        return thread;
    });

    /**
     * Lock-free map of all loaded cached regions keyed by region ID.
     */
    private final ConcurrentHashMap<Long, CachedRegion> cachedRegions = new ConcurrentHashMap<>();

    /**
     * Per-region load locks so distinct regions load concurrently from disk while duplicate loads coalesce.
     */
    private final ConcurrentHashMap<Long, Object> regionLoadLocks = new ConcurrentHashMap<>();

    /**
     * Regions with a background load already on the way, see tryLoadFromDiskAsync.
     */
    private final Set<Long> pendingLoads = ConcurrentHashMap.newKeySet();

    /**
     * The directory that the cached region files are saved to.
     */
    private final String directory;

    /**
     * Queue of positions to pack. Refers to toPackMap, in that every queued position has an entry in toPackMap.
     */
    private final LinkedBlockingQueue<ChunkPos> toPackQueue = new LinkedBlockingQueue<>();

    /**
     * All chunk positions pending packing. Updated in-place on subsequent updates before packing runs.
     */
    private final Map<ChunkPos, LevelChunk> toPackMap = CacheBuilder.newBuilder().softValues().<ChunkPos, LevelChunk>build().asMap();

    /**
     * Dirty section bitmasks per pending chunk ({@code -1L} requests a full chunk pack).
     */
    private final ConcurrentHashMap<ChunkPos, Long> dirtySectionMasks = new ConcurrentHashMap<>();
    private final Object packQueueLock = new Object();

    private final DimensionType dimension;
    private final ResourceKey<Level> dimensionId;

    private volatile boolean closed;
    private volatile BiConsumer<Integer, Integer> chunkInvalidationListener;
    private final HpaGraph hpaGraph = new HpaGraph();

    private final FutureTask<Void> packerFuture;
    private final ScheduledFuture<?> autoSaveFuture;

    CachedWorld(Path directory, DimensionType dimension, ResourceKey<Level> dimensionId) {
        if (!Files.exists(directory)) {
            try {
                Files.createDirectories(directory);
            } catch (IOException ignored) {
            }
        }
        this.directory = directory.toString();
        this.dimension = dimension;
        this.dimensionId = dimensionId;
        System.out.println("Cached world directory: " + directory);
        this.packerFuture = new FutureTask<>(new PackerThread(), null);
        Baritone.getExecutor().execute(this.packerFuture);
        this.autoSaveFuture = CACHE_SAVER.scheduleWithFixedDelay(() -> {
            if (closed) {
                return;
            }
            try {
                save();
            } catch (Throwable th) {
                th.printStackTrace();
            }
        }, 30, 600, TimeUnit.SECONDS);
    }

    public void setChunkInvalidationListener(BiConsumer<Integer, Integer> listener) {
        this.chunkInvalidationListener = listener;
    }

    public HpaGraph getHpaGraph() {
        return hpaGraph;
    }

    public DimensionType getDimension() {
        return dimension;
    }

    public ResourceKey<Level> getDimensionId() {
        return dimensionId;
    }

    public void close() {
        closed = true;
        autoSaveFuture.cancel(false);
        packerFuture.cancel(true);
        toPackQueue.clear();
        toPackMap.clear();
        dirtySectionMasks.clear();
        regionLoadLocks.clear();
        hpaGraph.clear();
    }

    @Override
    public final void queueForPacking(LevelChunk chunk) {
        queueDirtySections(chunk, -1L);
    }

    /**
     * Queues a chunk for incremental dirty-section repacking (or full pack when {@code sectionMask == -1L}).
     */
    public final void queueDirtySections(LevelChunk chunk, long sectionMask) {
        if (closed || chunk == null || sectionMask == 0L) {
            return;
        }
        ChunkPos pos = chunk.getPos();
        boolean enqueue;
        synchronized (packQueueLock) {
            dirtySectionMasks.merge(pos, sectionMask, (oldMask, newMask) -> (oldMask == -1L || newMask == -1L) ? -1L : (oldMask | newMask));
            enqueue = (toPackMap.put(pos, chunk) == null);
        }
        if (enqueue) {
            toPackQueue.add(pos);
        }
    }

    @Override
    public final boolean isCached(int blockX, int blockZ) {
        CachedRegion region = getRegion(blockX >> 9, blockZ >> 9);
        if (region == null) {
            return false;
        }
        return region.isCached(blockX & 511, blockZ & 511);
    }

    public final CachedChunk getChunk(int chunkX, int chunkZ) {
        CachedRegion region = getRegion(chunkX >> 5, chunkZ >> 5);
        if (region == null) {
            return null;
        }
        return region.getChunk(chunkX & 31, chunkZ & 31);
    }

    public final boolean regionLoaded(int blockX, int blockZ) {
        return getRegion(blockX >> 9, blockZ >> 9) != null;
    }

    @Override
    public final ArrayList<BlockPos> getLocationsOf(String block, int maximum, int centerX, int centerZ, int maxRegionDistanceSq) {
        ArrayList<BlockPos> res = new ArrayList<>();
        int centerRegionX = centerX >> 9;
        int centerRegionZ = centerZ >> 9;

        int searchRadius = 0;
        while (searchRadius <= maxRegionDistanceSq) {
            for (int xoff = -searchRadius; xoff <= searchRadius; xoff++) {
                for (int zoff = -searchRadius; zoff <= searchRadius; zoff++) {
                    int distance = xoff * xoff + zoff * zoff;
                    if (distance != searchRadius) {
                        continue;
                    }
                    int regionX = xoff + centerRegionX;
                    int regionZ = zoff + centerRegionZ;
                    CachedRegion region = getOrCreateRegion(regionX, regionZ);
                    if (region != null) {
                        res.addAll(region.getLocationsOf(block));
                    }
                }
            }
            if (res.size() >= maximum) {
                return res;
            }
            searchRadius++;
        }
        return res;
    }

    void updateCachedChunk(CachedChunk chunk) {
        CachedRegion region = getOrCreateRegion(chunk.x >> 5, chunk.z >> 5);
        region.updateCachedChunk(chunk.x & 31, chunk.z & 31, chunk);
        hpaGraph.invalidateChunk(chunk.x, chunk.z);
        BiConsumer<Integer, Integer> listener = this.chunkInvalidationListener;
        if (listener != null) {
            listener.accept(chunk.x, chunk.z);
        }
    }

    @Override
    public final void save() {
        if (!Baritone.settings().chunkCaching.value) {
            System.out.println("Not saving to disk; chunk caching is disabled.");
            allRegions().forEach(region -> {
                if (region != null) {
                    region.removeExpired();
                }
            });
            prune();
            return;
        }
        long start = System.nanoTime() / 1000000L;
        List<CachedRegion> regions = allRegions();
        List<Future<?>> saveFutures = new ArrayList<>(regions.size());
        for (CachedRegion region : regions) {
            if (region != null) {
                saveFutures.add(CACHE_IO_EXECUTOR.submit(() -> region.save(this.directory)));
            }
        }
        for (Future<?> future : saveFutures) {
            try {
                future.get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (ExecutionException e) {
                e.getCause().printStackTrace();
            }
        }
        long now = System.nanoTime() / 1000000L;
        System.out.println("World save took " + (now - start) + "ms");
        prune();
    }

    /**
     * Delete regions that are too far from the player.
     */
    private void prune() {
        if (!Baritone.settings().pruneRegionsFromRAM.value) {
            return;
        }
        BlockPos pruneCenter = guessPosition();
        BiConsumer<Integer, Integer> listener = this.chunkInvalidationListener;
        for (CachedRegion region : allRegions()) {
            if (region == null) {
                continue;
            }
            double distX = ((region.getX() << 9) + 256) - pruneCenter.getX();
            double distZ = ((region.getZ() << 9) + 256) - pruneCenter.getZ();
            double dist = Math.sqrt(distX * distX + distZ * distZ);
            if (dist > 1024) {
                logDebug("Deleting cached region from ram");
                cachedRegions.remove(getRegionID(region.getX(), region.getZ()), region);
                int baseCx = region.getX() << 5;
                int baseCz = region.getZ() << 5;
                for (int cx = 0; cx < 32; cx++) {
                    for (int cz = 0; cz < 32; cz++) {
                        hpaGraph.invalidateChunk(baseCx + cx, baseCz + cz);
                        if (listener != null) {
                            listener.accept(baseCx + cx, baseCz + cz);
                        }
                    }
                }
            }
        }
    }

    private BlockPos guessPosition() {
        for (IBaritone ibaritone : BaritoneAPI.getProvider().getAllBaritones()) {
            IWorldData data = ibaritone.getWorldProvider().getCurrentWorld();
            if (data != null && data.getCachedWorld() == this && ibaritone.getPlayerContext().player() != null) {
                return ibaritone.getPlayerContext().playerFeet();
            }
        }
        CachedChunk mostRecentlyModified = null;
        for (CachedRegion region : allRegions()) {
            if (region == null) {
                continue;
            }
            CachedChunk ch = region.mostRecentlyModified();
            if (ch == null) {
                continue;
            }
            if (mostRecentlyModified == null || mostRecentlyModified.cacheTimestamp < ch.cacheTimestamp) {
                mostRecentlyModified = ch;
            }
        }
        if (mostRecentlyModified == null) {
            return new BlockPos(0, 0, 0);
        }
        return new BlockPos((mostRecentlyModified.x << 4) + 8, 0, (mostRecentlyModified.z << 4) + 8);
    }

    private List<CachedRegion> allRegions() {
        return new ArrayList<>(this.cachedRegions.values());
    }

    @Override
    public final void reloadAllFromDisk() {
        long start = System.nanoTime() / 1000000L;
        allRegions().forEach(region -> {
            if (region != null) {
                region.load(this.directory, true);
            }
        });
        long now = System.nanoTime() / 1000000L;
        System.out.println("World load took " + (now - start) + "ms");
    }

    @Override
    public final CachedRegion getRegion(int regionX, int regionZ) {
        return cachedRegions.get(getRegionID(regionX, regionZ));
    }

    private CachedRegion getOrCreateRegion(int regionX, int regionZ) {
        long regionId = getRegionID(regionX, regionZ);
        CachedRegion region = cachedRegions.get(regionId);
        if (region != null) {
            return region;
        }
        Object lock = regionLoadLocks.computeIfAbsent(regionId, k -> new Object());
        synchronized (lock) {
            try {
                region = cachedRegions.get(regionId);
                if (region != null) {
                    return region;
                }
                CachedRegion newRegion = new CachedRegion(regionX, regionZ, dimension, dimensionId);
                newRegion.load(this.directory, false);
                CachedRegion raced = cachedRegions.putIfAbsent(regionId, newRegion);
                return raced != null ? raced : newRegion;
            } finally {
                regionLoadLocks.remove(regionId, lock);
            }
        }
    }

    public void tryLoadFromDisk(int regionX, int regionZ) {
        getOrCreateRegion(regionX, regionZ);
    }

    public void tryLoadFromDiskAsync(int regionX, int regionZ) {
        long id = getRegionID(regionX, regionZ);
        if (!pendingLoads.add(id)) {
            return;
        }
        Baritone.getExecutor().execute(() -> {
            try {
                getOrCreateRegion(regionX, regionZ);
            } finally {
                pendingLoads.remove(id);
            }
        });
    }

    private long getRegionID(int regionX, int regionZ) {
        if (!isRegionInWorld(regionX, regionZ)) {
            return 0;
        }
        return (long) regionX & 0xFFFFFFFFL | ((long) regionZ & 0xFFFFFFFFL) << 32;
    }

    private boolean isRegionInWorld(int regionX, int regionZ) {
        return regionX <= REGION_MAX && regionX >= -REGION_MAX && regionZ <= REGION_MAX && regionZ >= -REGION_MAX;
    }

    private class PackerThread implements Runnable {

        @Override
        public void run() {
            while (!closed && !Thread.currentThread().isInterrupted()) {
                try {
                    ChunkPos pos = toPackQueue.take();
                    if (closed) {
                        break;
                    }
                    LevelChunk chunk;
                    Long maskObj;
                    synchronized (packQueueLock) {
                        chunk = toPackMap.remove(pos);
                        maskObj = dirtySectionMasks.remove(pos);
                    }
                    if (chunk == null) {
                        continue;
                    }
                    if (toPackQueue.size() > Baritone.settings().chunkPackerQueueMaxSize.value) {
                        continue;
                    }
                    long mask = maskObj != null ? maskObj : -1L;
                    CachedChunk cached;
                    if (mask != -1L) {
                        CachedChunk existing = getChunk(pos.x(), pos.z());
                        cached = existing != null
                                ? ChunkPacker.repackDirtySections(existing, chunk, mask)
                                : ChunkPacker.pack(chunk);
                    } else {
                        cached = ChunkPacker.pack(chunk);
                    }
                    CachedWorld.this.updateCachedChunk(cached);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (Throwable th) {
                    th.printStackTrace();
                }
            }
        }
    }
}
