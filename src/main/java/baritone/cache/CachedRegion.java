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
import baritone.api.cache.ICachedRegion;
import baritone.api.utils.BlockUtils;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.dimension.DimensionType;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Lock-free 32x32 chunk region storing immutable 4-bit {@link CachedChunk}s and supporting
 * atomic {@code .bcr2} persistence with transparent legacy {@code .bcr} v1 read compatibility.
 *
 * @author Brady
 * @since 8/3/2018
 */
public final class CachedRegion implements ICachedRegion {

    private static final byte CHUNK_NOT_PRESENT = 0;
    private static final byte CHUNK_PRESENT = 1;

    /**
     * Legacy v1 {@code .bcr} magic value.
     */
    public static final int CACHED_REGION_MAGIC = 456022911;

    /**
     * Sparse 4-bit v2 {@code .bcr2} magic value ("BCR2").
     */
    public static final int CACHED_REGION_MAGIC_V2 = 0x42435232;

    public static final short BCR2_VERSION = 1;

    /**
     * All of the chunks in this region: a lock-free 32x32 array indexed by {@code (chunkX << 5) | chunkZ}.
     */
    private final AtomicReferenceArray<CachedChunk> chunks = new AtomicReferenceArray<>(1024);

    /**
     * Serializes disk save/load operations on this region without ever blocking concurrent readers or chunk packing.
     */
    private final Object ioLock = new Object();

    private final int x;
    private final int z;
    private final DimensionType dimension;
    private final ResourceKey<Level> dimensionId;

    /**
     * Whether this region has unsaved modifications since its most recent load or save.
     */
    private final AtomicBoolean hasUnsavedChanges = new AtomicBoolean(false);

    CachedRegion(int x, int z, DimensionType dimension, ResourceKey<Level> dimensionId) {
        this.x = x;
        this.z = z;
        this.dimension = dimension;
        this.dimensionId = dimensionId;
    }

    private static int chunkIndex(int cx, int cz) {
        return (cx << 5) | cz;
    }

    public CachedChunk getChunk(int cx, int cz) {
        if ((cx & ~31) != 0 || (cz & ~31) != 0) {
            return null;
        }
        return chunks.get(chunkIndex(cx, cz));
    }

    @Override
    public final BlockState getBlock(int x, int y, int z) {
        int adjY = y - dimension.minY();
        CachedChunk chunk = chunks.get(chunkIndex(x >> 4, z >> 4));
        if (chunk != null) {
            return chunk.getBlock(x & 15, adjY, z & 15, dimension, dimensionId);
        }
        return null;
    }

    @Override
    public final boolean isCached(int x, int z) {
        return chunks.get(chunkIndex(x >> 4, z >> 4)) != null;
    }

    public final ArrayList<BlockPos> getLocationsOf(String block) {
        ArrayList<BlockPos> res = new ArrayList<>();
        for (int i = 0; i < 1024; i++) {
            CachedChunk chunk = chunks.get(i);
            if (chunk == null) {
                continue;
            }
            ArrayList<BlockPos> locs = chunk.getAbsoluteBlocks(block);
            if (locs != null) {
                res.addAll(locs);
            }
        }
        return res;
    }

    public final void updateCachedChunk(int chunkX, int chunkZ, CachedChunk chunk) {
        this.chunks.set(chunkIndex(chunkX, chunkZ), chunk);
        this.hasUnsavedChanges.set(true);
    }

    public final void save(String directory) {
        if (Baritone.settings().useBcr2Format.value) {
            saveV2(directory);
        } else {
            saveLegacyV1(directory);
        }
    }

    void saveV2(String directory) {
        synchronized (ioLock) {
            if (!hasUnsavedChanges.compareAndSet(true, false)) {
                return;
            }
            removeExpired();
            try {
                Path path = Paths.get(directory);
                if (!Files.exists(path)) {
                    Files.createDirectories(path);
                }
                CachedChunk[] snapshot = new CachedChunk[1024];
                long[] presentMask = new long[16];
                int presentCount = 0;
                for (int i = 0; i < 1024; i++) {
                    CachedChunk c = this.chunks.get(i);
                    if (c != null) {
                        snapshot[i] = c;
                        presentMask[i >>> 6] |= 1L << (i & 63);
                        presentCount++;
                    }
                }
                if (presentCount == 0) {
                    return;
                }

                // Build region-wide string table once for all overview & special block identifiers
                Object2IntOpenHashMap<String> stringToId = new Object2IntOpenHashMap<>();
                stringToId.defaultReturnValue(-1);
                List<String> stringTable = new ArrayList<>(64);
                java.util.IdentityHashMap<net.minecraft.world.level.block.Block, Short> blockToTableId = new java.util.IdentityHashMap<>(64);
                short[][] overviewIds = new short[1024][];
                for (int i = 0; i < 1024; i++) {
                    CachedChunk c = snapshot[i];
                    if (c == null) {
                        continue;
                    }
                    BlockState[] ov = c.getOverview();
                    short[] ids = new short[256];
                    for (int col = 0; col < 256; col++) {
                        BlockState st = ov[col];
                        net.minecraft.world.level.block.Block b = st == null ? Blocks.AIR : st.getBlock();
                        Short cachedId = blockToTableId.get(b);
                        if (cachedId == null) {
                            cachedId = (short) internString(BlockUtils.blockToString(b), stringToId, stringTable);
                            blockToTableId.put(b, cachedId);
                        }
                        ids[col] = cachedId;
                    }
                    overviewIds[i] = ids;
                    for (String specialKey : c.getRelativeBlocks().keySet()) {
                        internString(specialKey, stringToId, stringTable);
                    }
                }

                System.out.println("Saving region " + x + "," + z + " (.bcr2) to disk " + path);
                Path regionFile = getRegionFileV2(path, this.x, this.z);
                Path tempFile = regionFile.resolveSibling(regionFile.getFileName() + ".tmp");
                int height = dimension.height();
                int minY = dimension.minY();
                int numSections = CachedChunk.sectionCount(height);
                int secMaskBytes = (numSections + 7) >>> 3;
                byte[] secMask = new byte[secMaskBytes];

                try (
                        FileOutputStream fileOut = new FileOutputStream(tempFile.toFile());
                        GZIPOutputStream gzipOut = new GZIPOutputStream(fileOut, 16384);
                        DataOutputStream out = new DataOutputStream(new BufferedOutputStream(gzipOut, 65536))
                ) {
                    // Header
                    out.writeInt(CACHED_REGION_MAGIC_V2);
                    out.writeShort(BCR2_VERSION);
                    out.writeInt(minY);
                    out.writeInt(height);
                    out.writeShort(numSections);
                    for (int w = 0; w < 16; w++) {
                        out.writeLong(presentMask[w]);
                    }

                    // Block 1: Sparse 4-bit chunk sections (geometry first so BaritoneRegion can stop here)
                    for (int i = 0; i < 1024; i++) {
                        CachedChunk c = snapshot[i];
                        if (c == null) {
                            continue;
                        }
                        java.util.Arrays.fill(secMask, (byte) 0);
                        int count = Math.min(numSections, c.getSectionCount());
                        for (int s = 0; s < count; s++) {
                            if (c.getSection(s) != null) {
                                secMask[s >>> 3] |= (byte) (1 << (s & 7));
                            }
                        }
                        out.write(secMask);
                        for (int s = 0; s < count; s++) {
                            byte[] sec = c.getSection(s);
                            if (sec != null) {
                                out.write(sec, 0, CachedChunk.SECTION_BYTES);
                            }
                        }
                    }

                    // Block 2: Region string table + per-chunk overview, special blocks, timestamps
                    out.writeInt(stringTable.size());
                    for (String s : stringTable) {
                        out.writeUTF(s);
                    }
                    for (int i = 0; i < 1024; i++) {
                        CachedChunk c = snapshot[i];
                        if (c == null) {
                            continue;
                        }
                        short[] ids = overviewIds[i];
                        for (int col = 0; col < 256; col++) {
                            out.writeShort(ids[col]);
                        }
                        Map<String, List<BlockPos>> locs = c.getRelativeBlocks();
                        out.writeShort(locs.size());
                        for (Map.Entry<String, List<BlockPos>> entry : locs.entrySet()) {
                            out.writeShort(stringToId.getInt(entry.getKey()));
                            List<BlockPos> positions = entry.getValue();
                            out.writeInt(positions.size());
                            for (BlockPos pos : positions) {
                                out.writeByte((byte) ((pos.getZ() << 4) | pos.getX()));
                                out.writeShort(pos.getY() - minY);
                            }
                        }
                        out.writeLong(c.cacheTimestamp);
                    }
                }
                CacheFiles.moveIntoPlace(tempFile, regionFile);
                System.out.println("Saved region (.bcr2) successfully");
            } catch (Exception ex) {
                hasUnsavedChanges.set(true);
                ex.printStackTrace();
            }
        }
    }

    private static int internString(String s, Object2IntOpenHashMap<String> map, List<String> table) {
        int id = map.getInt(s);
        if (id >= 0) {
            return id;
        }
        id = table.size();
        table.add(s);
        map.put(s, id);
        return id;
    }

    void saveLegacyV1(String directory) {
        synchronized (ioLock) {
            if (!hasUnsavedChanges.compareAndSet(true, false)) {
                return;
            }
            removeExpired();
            try {
                Path path = Paths.get(directory);
                if (!Files.exists(path)) {
                    Files.createDirectories(path);
                }
                CachedChunk[] snapshot = new CachedChunk[1024];
                for (int i = 0; i < 1024; i++) {
                    snapshot[i] = this.chunks.get(i);
                }
                System.out.println("Saving region " + x + "," + z + " to disk " + path);
                Path regionFile = getRegionFile(path, this.x, this.z);
                Path tempFile = regionFile.resolveSibling(regionFile.getFileName() + ".tmp");
                try (
                        FileOutputStream fileOut = new FileOutputStream(tempFile.toFile());
                        GZIPOutputStream gzipOut = new GZIPOutputStream(fileOut, 16384);
                        DataOutputStream out = new DataOutputStream(new BufferedOutputStream(gzipOut, 65536))
                ) {
                    out.writeInt(CACHED_REGION_MAGIC);
                    for (int cx = 0; cx < 32; cx++) {
                        for (int cz = 0; cz < 32; cz++) {
                            CachedChunk chunk = snapshot[chunkIndex(cx, cz)];
                            if (chunk == null) {
                                out.write(CHUNK_NOT_PRESENT);
                            } else {
                                out.write(CHUNK_PRESENT);
                                byte[] chunkBytes = chunk.toByteArray();
                                out.write(chunkBytes);
                                out.write(new byte[chunk.sizeInBytes - chunkBytes.length]);
                            }
                        }
                    }
                    for (int cx = 0; cx < 32; cx++) {
                        for (int cz = 0; cz < 32; cz++) {
                            CachedChunk chunk = snapshot[chunkIndex(cx, cz)];
                            if (chunk != null) {
                                for (int i = 0; i < 256; i++) {
                                    BlockState st = chunk.getOverview()[i];
                                    out.writeUTF(BlockUtils.blockToString(st == null ? Blocks.AIR : st.getBlock()));
                                }
                            }
                        }
                    }
                    for (int cx = 0; cx < 32; cx++) {
                        for (int cz = 0; cz < 32; cz++) {
                            CachedChunk chunk = snapshot[chunkIndex(cx, cz)];
                            if (chunk != null) {
                                Map<String, List<BlockPos>> locs = chunk.getRelativeBlocks();
                                out.writeShort(locs.entrySet().size());
                                for (Map.Entry<String, List<BlockPos>> entry : locs.entrySet()) {
                                    out.writeUTF(entry.getKey());
                                    out.writeShort(entry.getValue().size());
                                    for (BlockPos pos : entry.getValue()) {
                                        out.writeByte((byte) (pos.getZ() << 4 | pos.getX()));
                                        out.writeInt(pos.getY() - dimension.minY());
                                    }
                                }
                            }
                        }
                    }
                    for (int cx = 0; cx < 32; cx++) {
                        for (int cz = 0; cz < 32; cz++) {
                            CachedChunk chunk = snapshot[chunkIndex(cx, cz)];
                            if (chunk != null) {
                                out.writeLong(chunk.cacheTimestamp);
                            }
                        }
                    }
                }
                CacheFiles.moveIntoPlace(tempFile, regionFile);
                System.out.println("Saved region successfully");
            } catch (Exception ex) {
                hasUnsavedChanges.set(true);
                ex.printStackTrace();
            }
        }
    }

    public void load(String directory) {
        load(directory, false);
    }

    public void load(String directory, boolean overwriteExisting) {
        synchronized (ioLock) {
            try {
                Path path = Paths.get(directory);
                if (!Files.exists(path)) {
                    Files.createDirectories(path);
                }

                Path v2File = getRegionFileV2(path, this.x, this.z);
                if (Files.exists(v2File)) {
                    loadV2(v2File, overwriteExisting);
                    return;
                }

                Path v1File = getRegionFile(path, this.x, this.z);
                if (Files.exists(v1File)) {
                    loadLegacyV1(v1File, overwriteExisting);
                }
            } catch (Exception ex) {
                ex.printStackTrace();
            }
        }
    }

    private void loadV2(Path regionFile, boolean overwriteExisting) throws IOException {
        System.out.println("Loading region " + x + "," + z + " (.bcr2) from disk " + regionFile.getParent());
        long start = System.nanoTime() / 1000000L;

        try (
                FileInputStream fileIn = new FileInputStream(regionFile.toFile());
                GZIPInputStream gzipIn = new GZIPInputStream(fileIn, 32768);
                DataInputStream in = new DataInputStream(new BufferedInputStream(gzipIn, 65536))
        ) {
            int magic = in.readInt();
            if (magic != CACHED_REGION_MAGIC_V2) {
                throw new IOException("Bad .bcr2 magic value " + magic);
            }
            short version = in.readShort();
            if (version != BCR2_VERSION) {
                throw new IOException("Unsupported .bcr2 version " + version);
            }
            int fileMinY = in.readInt();
            int fileHeight = in.readInt();
            int numSections = in.readUnsignedShort();
            if (fileHeight != dimension.height() || fileMinY != dimension.minY() || numSections != CachedChunk.sectionCount(fileHeight)) {
                throw new IOException("Dimension mismatch in .bcr2: file=(" + fileMinY + "," + fileHeight + "," + numSections
                        + ") dim=(" + dimension.minY() + "," + dimension.height() + ")");
            }

            long[] presentMask = new long[16];
            for (int w = 0; w < 16; w++) {
                presentMask[w] = in.readLong();
            }

            int secMaskBytes = (numSections + 7) >>> 3;
            byte[] secMask = new byte[secMaskBytes];
            byte[][][] chunkSections = new byte[1024][][];

            for (int i = 0; i < 1024; i++) {
                if (((presentMask[i >>> 6] >>> (i & 63)) & 1L) == 0L) {
                    continue;
                }
                in.readFully(secMask);
                byte[][] secs = new byte[numSections][];
                for (int s = 0; s < numSections; s++) {
                    if ((secMask[s >>> 3] & (1 << (s & 7))) != 0) {
                        byte[] sec = new byte[CachedChunk.SECTION_BYTES];
                        in.readFully(sec);
                        secs[s] = sec;
                    }
                }
                chunkSections[i] = secs;
            }

            int tableSize = in.readInt();
            if (tableSize < 0 || tableSize > 65536) {
                throw new IOException("Invalid .bcr2 string table size " + tableSize);
            }
            String[] stringTable = new String[tableSize];
            BlockState[] blockStates = new BlockState[tableSize];
            for (int i = 0; i < tableSize; i++) {
                String name = in.readUTF();
                stringTable[i] = name;
                blockStates[i] = BlockUtils.stringToBlockRequired(name).defaultBlockState();
            }

            CachedChunk[] loaded = new CachedChunk[1024];
            for (int i = 0; i < 1024; i++) {
                if (chunkSections[i] == null) {
                    continue;
                }
                BlockState[] overview = new BlockState[256];
                for (int col = 0; col < 256; col++) {
                    int id = in.readUnsignedShort();
                    overview[col] = blockStates[id];
                }
                int numSpecialTypes = in.readUnsignedShort();
                Map<String, List<BlockPos>> specials = numSpecialTypes == 0 ? new HashMap<>() : new HashMap<>(numSpecialTypes * 2);
                for (int t = 0; t < numSpecialTypes; t++) {
                    String blockName = stringTable[in.readUnsignedShort()];
                    int numPositions = in.readInt();
                    List<BlockPos> locs = new ArrayList<>(numPositions);
                    for (int j = 0; j < numPositions; j++) {
                        int xz = in.readUnsignedByte();
                        int lx = xz & 0x0F;
                        int lz = (xz >>> 4) & 0x0F;
                        int shiftedY = in.readUnsignedShort();
                        locs.add(new BlockPos(lx, shiftedY + fileMinY, lz));
                    }
                    specials.put(blockName, locs);
                }
                long timestamp = in.readLong();
                int cx = (i >>> 5) + 32 * this.x;
                int cz = (i & 31) + 32 * this.z;
                loaded[i] = new CachedChunk(cx, cz, fileMinY, fileHeight, chunkSections[i], overview, specials, timestamp);
            }

            // Publish atomically only after full stream succeeded
            boolean preservedExisting = false;
            for (int i = 0; i < 1024; i++) {
                if (loaded[i] != null) {
                    if (overwriteExisting) {
                        this.chunks.set(i, loaded[i]);
                    } else if (!this.chunks.compareAndSet(i, null, loaded[i])) {
                        preservedExisting = true;
                    }
                }
            }
        }
        removeExpired();
        if (overwriteExisting) {
            hasUnsavedChanges.set(false);
        } else if (!hasUnsavedChanges.get()) {
            hasUnsavedChanges.set(false);
        }
        long end = System.nanoTime() / 1000000L;
        System.out.println("Loaded region (.bcr2) successfully in " + (end - start) + "ms");
    }

    private void loadLegacyV1(Path regionFile, boolean overwriteExisting) throws IOException {
        System.out.println("Loading region " + x + "," + z + " from disk " + regionFile.getParent());
        long start = System.nanoTime() / 1000000L;

        try (
                FileInputStream fileIn = new FileInputStream(regionFile.toFile());
                GZIPInputStream gzipIn = new GZIPInputStream(fileIn, 32768);
                DataInputStream in = new DataInputStream(new BufferedInputStream(gzipIn, 65536))
        ) {
            int magic = in.readInt();
            if (magic != CACHED_REGION_MAGIC) {
                throw new IOException("Bad magic value " + magic);
            }
            boolean[][] present = new boolean[32][32];
            BitSet[][] bitSets = new BitSet[32][32];
            @SuppressWarnings("unchecked")
            Map<String, List<BlockPos>>[][] location = new Map[32][32];
            BlockState[][][] overview = new BlockState[32][32][];
            long[][] cacheTimestamp = new long[32][32];
            for (int cx = 0; cx < 32; cx++) {
                for (int cz = 0; cz < 32; cz++) {
                    int isChunkPresent = in.read();
                    switch (isChunkPresent) {
                        case CHUNK_PRESENT:
                            byte[] bytes = new byte[CachedChunk.sizeInBytes(CachedChunk.size(dimension.height()))];
                            in.readFully(bytes);
                            bitSets[cx][cz] = BitSet.valueOf(bytes);
                            location[cx][cz] = new HashMap<>();
                            overview[cx][cz] = new BlockState[256];
                            present[cx][cz] = true;
                            break;
                        case CHUNK_NOT_PRESENT:
                            break;
                        default:
                            throw new IOException("Malformed stream");
                    }
                }
            }
            for (int cx = 0; cx < 32; cx++) {
                for (int cz = 0; cz < 32; cz++) {
                    if (present[cx][cz]) {
                        for (int i = 0; i < 256; i++) {
                            overview[cx][cz][i] = BlockUtils.stringToBlockRequired(in.readUTF()).defaultBlockState();
                        }
                    }
                }
            }
            for (int cx = 0; cx < 32; cx++) {
                for (int cz = 0; cz < 32; cz++) {
                    if (present[cx][cz]) {
                        int numSpecialBlockTypes = in.readShort() & 0xffff;
                        for (int i = 0; i < numSpecialBlockTypes; i++) {
                            String blockName = in.readUTF();
                            BlockUtils.stringToBlockRequired(blockName);
                            List<BlockPos> locs = new ArrayList<>();
                            location[cx][cz].put(blockName, locs);
                            int numLocations = in.readShort() & 0xffff;
                            if (numLocations == 0) {
                                numLocations = 65536;
                            }
                            for (int j = 0; j < numLocations; j++) {
                                byte xz = in.readByte();
                                int lx = xz & 0x0f;
                                int lz = (xz >>> 4) & 0x0f;
                                int ly = in.readInt();
                                locs.add(new BlockPos(lx, ly + dimension.minY(), lz));
                            }
                        }
                    }
                }
            }
            for (int cx = 0; cx < 32; cx++) {
                for (int cz = 0; cz < 32; cz++) {
                    if (present[cx][cz]) {
                        cacheTimestamp[cx][cz] = in.readLong();
                    }
                }
            }
            for (int cx = 0; cx < 32; cx++) {
                for (int cz = 0; cz < 32; cz++) {
                    if (present[cx][cz]) {
                        int chunkX = cx + 32 * this.x;
                        int chunkZ = cz + 32 * this.z;
                        CachedChunk chunk = new CachedChunk(chunkX, chunkZ, dimension.minY(), dimension.height(), bitSets[cx][cz], overview[cx][cz], location[cx][cz], cacheTimestamp[cx][cz]);
                        int idx = chunkIndex(cx, cz);
                        if (overwriteExisting) {
                            this.chunks.set(idx, chunk);
                        } else {
                            this.chunks.compareAndSet(idx, null, chunk);
                        }
                    }
                }
            }
        }
        removeExpired();
        if (overwriteExisting) {
            hasUnsavedChanges.set(false);
        }
        long end = System.nanoTime() / 1000000L;
        System.out.println("Loaded region successfully in " + (end - start) + "ms");
    }

    public final void removeExpired() {
        long expiry = Baritone.settings().cachedChunksExpirySeconds.value;
        if (expiry < 0) {
            return;
        }
        long now = System.currentTimeMillis();
        long oldestAcceptableAge = now - expiry * 1000L;
        for (int i = 0; i < 1024; i++) {
            CachedChunk c = this.chunks.get(i);
            if (c != null && c.cacheTimestamp < oldestAcceptableAge) {
                int cx = i >>> 5;
                int cz = i & 31;
                System.out.println("Removing chunk " + (cx + 32 * this.x) + "," + (cz + 32 * this.z) + " because it was cached " + (now - c.cacheTimestamp) / 1000L + " seconds ago, and max age is " + expiry);
                this.chunks.compareAndSet(i, c, null);
            }
        }
    }

    public final CachedChunk mostRecentlyModified() {
        CachedChunk recent = null;
        for (int i = 0; i < 1024; i++) {
            CachedChunk c = this.chunks.get(i);
            if (c == null) {
                continue;
            }
            if (recent == null || c.cacheTimestamp > recent.cacheTimestamp) {
                recent = c;
            }
        }
        return recent;
    }

    @Override
    public final int getX() {
        return this.x;
    }

    @Override
    public final int getZ() {
        return this.z;
    }

    static Path getRegionFile(Path cacheDir, int regionX, int regionZ) {
        return Paths.get(cacheDir.toString(), "r." + regionX + "." + regionZ + ".bcr");
    }

    static Path getRegionFileV2(Path cacheDir, int regionX, int regionZ) {
        return Paths.get(cacheDir.toString(), "r." + regionX + "." + regionZ + ".bcr2");
    }
}
