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

package baritone.process.elytra;

import baritone.Baritone;
import baritone.api.event.events.BlockChangeEvent;
import baritone.process.elytra.pathfinder.Chunk;
import baritone.process.elytra.pathfinder.NetherPathfinder;
import baritone.process.elytra.pathfinder.PathSegment;
import baritone.process.elytra.pathfinder.Raytracer;
import baritone.utils.accessor.IPalettedContainer;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.util.BitStorage;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PaletteResize;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.phys.Vec3;

import java.lang.ref.SoftReference;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * @author Brady
 */
public final class NetherPathfinderContext implements IElytraPathFinder {

    // Chunk is not synchronized, and this lock is what keeps its writers and readers apart. Packing
    // fills a chunk after the table already holds it and a block update changes one that a search
    // may be reading, so both take the write lock, as culling and a search that generates terrain
    // do; every other search, and ElytraBehavior's tick and solver, take the read lock, which also
    // makes the last write visible to them. The table itself is concurrent: a chunk generated or read
    // from a region file goes in complete, and a culled one stays valid for whoever still holds it.
    // The one ray cast without the lock is the landing check in ElytraBehavior.setPath, on the game
    // thread, which can see a chunk that is being written and so a stale block, but nothing worse.
    public final ReentrantReadWriteLock rwl = new ReentrantReadWriteLock();
    public final ReentrantReadWriteLock.ReadLock readLock = rwl.readLock();
    public final ReentrantReadWriteLock.WriteLock writeLock = rwl.writeLock();
    private final int maxHeight;

    // Visible for access in BlockStateOctreeInterface
    final NetherPathfinder context;
    private final long seed;
    // write locked operations
    private final ExecutorService writeExecutor = Executors.newSingleThreadExecutor();
    // operations that don't make changes to the chunk cache. could use multiple threads but i'm not sure if it would cause problems.
    private final ExecutorService readExecutor = Executors.newSingleThreadExecutor();
    private final ResourceKey<Level> dimension;
    final int minY;
    private final BlockStateOctreeInterface boi;

    public NetherPathfinderContext(long seed, Path cache, Level world) {
        this(
                seed,
                cache,
                world.dimension(),
                world.dimensionType().minY(),
                Math.min(world.dimensionType().height(), 384),
                Baritone.settings().elytraAllowAboveRoof.value
        );
    }

    NetherPathfinderContext(long seed, Path cache, ResourceKey<Level> dimension, int minY, int height, boolean allowAboveRoof) {
        this.dimension = dimension;
        this.minY = minY;
        final NetherPathfinder.Dimension dim;
        if (this.dimension == Level.NETHER) dim = NetherPathfinder.Dimension.NETHER;
        else if (this.dimension == Level.END) dim = NetherPathfinder.Dimension.END;
        else dim = NetherPathfinder.Dimension.OVERWORLD;
        if (!allowAboveRoof && dim == NetherPathfinder.Dimension.NETHER) height = Math.min(height, 128);
        this.maxHeight = height;
        this.context = new NetherPathfinder(seed, cache != null ? cache.toString() : null, dim, height);
        this.seed = seed;
        this.boi = new BlockStateOctreeInterface(this);
    }

    public boolean hasChunk(ChunkPos pos) {
        return this.context.hasChunkFromCaller(pos.x(), pos.z());
    }

    public void queueCacheCulling(int chunkX, int chunkZ, int maxDistanceBlocks) {
        this.writeExecutor.execute(() -> {
            writeLock.lock();
            try {
                this.boi.chunk = null;
                this.context.cullFarChunks(chunkX, chunkZ, maxDistanceBlocks);
            } finally {
                writeLock.unlock();
            }
        });
    }

    public void queueForPacking(final LevelChunk chunkIn) {
        final SoftReference<LevelChunk> ref = new SoftReference<>(chunkIn);
        this.writeExecutor.execute(() -> {
            // TODO: Prioritize packing recent chunks and/or ones that the path goes through,
            //       and prune the oldest chunks per chunkPackerQueueMaxSize
            final LevelChunk chunk = ref.get();
            if (chunk != null) {
                final Chunk packed = new Chunk();
                writeChunkData(chunk, packed);
                writeLock.lock();
                try {
                    // we might replace this chunk
                    this.boi.chunk = null;
                    this.context.putChunk(chunk.getPos().x(), chunk.getPos().z(), packed);
                } finally {
                    writeLock.unlock();
                }
            }
        });
    }

    public void queueBlockUpdate(BlockChangeEvent event) {
        this.writeExecutor.execute(() -> {
            ChunkPos chunkPos = event.getChunkPos();
            // not inserting or deleting from the cache hashmap but it would still be bad for this function to race with itself
            writeLock.lock();
            try {
                final Chunk chunk = this.context.getChunk(chunkPos.x(), chunkPos.z());
                if (chunk == null) return; // this shouldn't ever happen
                event.getBlocks().forEach(pair -> {
                    BlockPos pos = pair.first().below(minY);
                    if (pos.getY() < 0 || pos.getY() >= 384) return;
                    boolean isSolid = !isPassableForElytra(pair.second());
                    chunk.setBlock(pos.getX() & 15, pos.getY(), pos.getZ() & 15, isSolid);
                });
            } finally {
                writeLock.unlock();
            }
        });
    }

    public CompletableFuture<UnpackedSegment> pathFindAsync(final BlockPos src, final BlockPos dst) {
        boolean generate = Baritone.settings().elytraPredictTerrain.value && this.dimension == Level.NETHER;
        return pathFindAsync(src, dst, generate, Baritone.settings().elytraAllowTightSpaces.value, Baritone.settings().elytraRefinePath.value);
    }

    CompletableFuture<UnpackedSegment> pathFindAsync(final BlockPos src, final BlockPos dst, final boolean generate, final boolean allowTightSpaces) {
        return pathFindAsync(src, dst, generate, allowTightSpaces, false);
    }

    CompletableFuture<UnpackedSegment> pathFindAsync(final BlockPos src, final BlockPos dst, final boolean generate, final boolean allowTightSpaces, final boolean refine) {
        final BlockPos adjustedSrc = src.below(minY);
        final BlockPos adjustedDst = dst.below(minY);
        return CompletableFuture.supplyAsync(() -> {
            readLock.lock();
            try {
                final PathSegment segment = this.context.pathFind(
                        adjustedSrc.getX(), adjustedSrc.getY(), adjustedSrc.getZ(),
                        adjustedDst.getX(), adjustedDst.getY(), adjustedDst.getZ(),
                        !allowTightSpaces, // atleastX4
                        refine, // refine
                        10000, // timeoutMs
                        !generate, // useAirIfChunkNotLoaded
                        // TODO: Determine appropriate cost value
                        8.0 // fakeChunkCost
                );
                if (segment == null) {
                    throw new PathCalculationException("Path calculation failed");
                }

                return new UnpackedSegment(UnpackedSegment.from(segment).collect().stream().map(pos -> pos.above(minY)), segment.finished);
            } finally {
                readLock.unlock();
            }
        }, readExecutor);
    }

    /**
     * Performs a raytrace from the given start position to the given end position, returning {@code true} if there is
     * visibility between the two points.
     *
     * @param startX The start X coordinate
     * @param startY The start Y coordinate
     * @param startZ The start Z coordinate
     * @param endX   The end X coordinate
     * @param endY   The end Y coordinate
     * @param endZ   The end Z coordinate
     * @return {@code true} if there is visibility between the points
     */
    public boolean raytrace(final double startX, final double startY, final double startZ,
                            final double endX, final double endY, final double endZ) {
        return Raytracer.raytrace(this.context, startX, startY - this.minY, startZ, endX, endY - this.minY, endZ, NetherPathfinder.CacheMiss.SOLID) == null;
    }

    /**
     * Performs a raytrace from the given start position to the given end position, returning {@code true} if there is
     * visibility between the two points.
     *
     * @param start The starting point
     * @param end   The ending point
     * @return {@code true} if there is visibility between the points
     */
    public boolean raytrace(final Vec3 start, final Vec3 end) {
        return raytrace(start.x, start.y, start.z, end.x, end.y, end.z);
    }

    public boolean raytrace(final int count, final double[] src, final double[] dst, final int visibility) {
        if (src.length != count * 3 || dst.length != count * 3) {
            throw new IllegalArgumentException("Bad array lengths");
        }

        for(int i = 1; i < src.length; i+= 3) {
            src[i] -= this.minY;
            dst[i] -= this.minY;
        }

        switch (visibility) {
            case Visibility.ALL:
                for (int i = 0; i < count; i++) {
                    if (!clear(src, dst, i)) {
                        return false;
                    }
                }
                return true;
            case Visibility.NONE:
                for (int i = 0; i < count; i++) {
                    if (clear(src, dst, i)) {
                        return false;
                    }
                }
                return true;
            case Visibility.ANY:
                for (int i = 0; i < count; i++) {
                    if (clear(src, dst, i)) {
                        return true;
                    }
                }
                return false;
            default:
                throw new IllegalArgumentException("lol");
        }
    }

    /** Whether ray i of a batch already in the pathfinder's y range reaches its end. */
    private boolean clear(double[] src, double[] dst, int i) {
        final int o = i * 3;
        return Raytracer.raytrace(this.context, src[o], src[o + 1], src[o + 2], dst[o], dst[o + 1], dst[o + 2], NetherPathfinder.CacheMiss.SOLID) == null;
    }

    public void raytrace(final int count, final double[] src, final double[] dst, final boolean[] hitsOut, final double[] hitPosOut) {
        if (src.length != count * 3 || dst.length != count * 3) {
            throw new IllegalArgumentException("Bad array lengths");
        }

        for(int i = 1; i < src.length; i+= 3) {
            src[i] -= this.minY;
            dst[i] -= this.minY;
        }

        for (int i = 0; i < count; i++) {
            final int o = i * 3;
            final Vec3 hit = Raytracer.raytrace(this.context, src[o], src[o + 1], src[o + 2], dst[o], dst[o + 1], dst[o + 2], NetherPathfinder.CacheMiss.SOLID);
            hitsOut[i] = hit != null;
            if (hit != null && hitPosOut != null) {
                hitPosOut[o] = hit.x;
                hitPosOut[o + 1] = hit.y;
                hitPosOut[o + 2] = hit.z;
            }
        }
    }

    public boolean passable(int x, int y, int z) {
        return !this.boi.get0(x, y, z);
    }

    public void cancel() {
        this.context.cancel();
    }

    public void destroy() {
        this.cancel();
        // Ignore anything that was queued up, just shutdown the executor
        this.readExecutor.shutdownNow();
        this.writeExecutor.shutdownNow();

        try {
            while (!this.readExecutor.awaitTermination(Long.MAX_VALUE, TimeUnit.NANOSECONDS)) {}
            while (!this.writeExecutor.awaitTermination(Long.MAX_VALUE, TimeUnit.NANOSECONDS)) {}
        } catch (InterruptedException e) {
            e.printStackTrace();
        }

        this.context.close();
    }

    public long getSeed() {
        return this.seed;
    }

    public void acquireReadLock() {
        this.readLock.lock();
    }

    public boolean tryAcquireReadLock() {
        return this.readLock.tryLock();
    }

    public void releaseReadLock() {
        this.readLock.unlock();
    }

    public int getMaxHeight() {
        return this.maxHeight;
    }

    /**
     * Unified elytra octree passability rule used by both chunk packing and live block updates.
     * Treats air variants ({@code AIR}, {@code CAVE_AIR}, {@code VOID_AIR}) and non-colliding,
     * non-fluid, non-hazardous foliage/decorations (grass, flowers, torches, nether roots/sprouts,
     * mushrooms, signs, vines, etc.) as passable, while keeping liquids, cobwebs, powder snow,
     * sweet berry bushes, fire, and all collidable blocks solid so elytra steers clear of them.
     */
    public static boolean isPassableForElytra(BlockState state) {
        if (state == null || state.isAir()) {
            return true;
        }
        if (!state.getFluidState().isEmpty()) {
            return false;
        }
        final Block block = state.getBlock();
        if (block == Blocks.COBWEB
                || block == Blocks.POWDER_SNOW
                || block == Blocks.SWEET_BERRY_BUSH
                || block == Blocks.FIRE
                || block == Blocks.SOUL_FIRE
                || block == Blocks.WITHER_ROSE
                || block == Blocks.BUBBLE_COLUMN) {
            return false;
        }
        return state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).isEmpty();
    }

    private static void writeChunkData(LevelChunk chunk, Chunk packed) {
        try {
            LevelChunkSection[] chunkInternalStorageArray = chunk.getSections();
            final int maxSections = Math.min(chunkInternalStorageArray.length, 24); // pathfinder support stops at 384/16 sections
            for (int y0 = 0; y0 < maxSections; y0++) {
                final LevelChunkSection extendedblockstorage = chunkInternalStorageArray[y0];
                if (extendedblockstorage == null || extendedblockstorage.hasOnlyAir()) {
                    continue;
                }
                final PalettedContainer<BlockState> bsc = extendedblockstorage.getStates();
                IPalettedContainer<BlockState> iPalettedContainer = (IPalettedContainer<BlockState>) bsc;
                IPalettedContainer.IData<BlockState> data = iPalettedContainer.getData();
                if (data == null) continue;
                var palette = data.getPalette();
                final int paletteSize = palette.getSize();
                final boolean[] passableById = new boolean[paletteSize];
                boolean anyPassable = false;
                boolean allPassable = true;
                for (int i = 0; i < paletteSize; i++) {
                    BlockState bs = palette.valueFor(i);
                    boolean passable = isPassableForElytra(bs);
                    passableById[i] = passable;
                    if (passable) {
                        anyPassable = true;
                    } else {
                        allPassable = false;
                    }
                }
                if (allPassable) {
                    continue;
                }
                if (!anyPassable) {
                    packed.fillSection(y0, true);
                    continue;
                }
                // pasted from FasterWorldScanner
                final BitStorage array = data.getStorage();
                if (array == null) continue;
                final long[] longArray = array.getRaw();
                final int arraySize = array.getSize();
                int bitsPerEntry = array.getBits();
                long maxEntryValue = (1L << bitsPerEntry) - 1L;

                final int yReal = y0 << 4;
                for (int i = 0, idx = 0; i < longArray.length && idx < arraySize; ++i) {
                    long l = longArray[i];
                    for (int offset = 0; offset <= (64 - bitsPerEntry) && idx < arraySize; offset += bitsPerEntry, ++idx) {
                        int value = (int) ((l >> offset) & maxEntryValue);
                        if (value < paletteSize && passableById[value]) {
                            continue;
                        }
                        int x = (idx & 15);
                        int y = yReal + (idx >> 8);
                        int z = ((idx >> 4) & 15);

                        // Avoid unnecessary writes that may trigger a page allocation
                        packed.setBlock(x, y, z, true);
                    }
                }
            }
        } catch (Exception e) {
            e.printStackTrace();
            throw new RuntimeException(e);
        }
    }

    public static final class Visibility {
        public static final int ALL = 0;
        public static final int NONE = 1;
        public static final int ANY = 2;
        private Visibility() {}
    }
}
