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

package baritone.process.elytra.pathfinder;

import baritone.cache.CachedChunk;
import baritone.cache.CachedRegion;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.zip.GZIPInputStream;

/**
 * Reads the chunks of one of Baritone's cached region files ({@code r.X.Z.bcr2} or legacy {@code r.X.Z.bcr}).
 */
final class BaritoneRegion {

    /** What the reader hands each chunk it finds. */
    interface ChunkSink {
        void accept(int chunkX, int chunkZ, Chunk chunk);
    }

    private BaritoneRegion() {}

    /**
     * The dimension of a Baritone cache directory such as {@code .../the_nether_128/cache},
     * or null if the directory is not one.
     */
    static NetherPathfinder.Dimension dimensionOf(String dir) {
        final Path parent = Paths.get(dir).getParent();
        final String name = parent == null || parent.getFileName() == null ? "" : parent.getFileName().toString();
        switch (name) {
            case "the_nether_128": return NetherPathfinder.Dimension.NETHER;
            case "overworld_384": return NetherPathfinder.Dimension.OVERWORLD;
            case "the_end_256": return NetherPathfinder.Dimension.END;
            default: return null;
        }
    }

    static Path regionFile(String dir, int regionX, int regionZ) {
        return Paths.get(dir, "r." + regionX + "." + regionZ + ".bcr");
    }

    static Path regionFileV2(String dir, int regionX, int regionZ) {
        return Paths.get(dir, "r." + regionX + "." + regionZ + ".bcr2");
    }

    /**
     * Reads the region file for (regionX, regionZ) under dir, preferring {@code .bcr2} over legacy {@code .bcr}.
     * {@code .bcr2} files carry their own {@code minY}/{@code height}/{@code numSections} header and therefore
     * load cleanly for arbitrary custom dimensions without depending on hardcoded directory names.
     */
    static boolean load(String dir, int regionX, int regionZ, ChunkSink sink) {
        final NetherPathfinder.Dimension dim = dimensionOf(dir);
        Path file = regionFileV2(dir, regionX, regionZ);
        if (!Files.isRegularFile(file)) {
            if (dim == null) {
                return false;
            }
            file = regionFile(dir, regionX, regionZ);
            if (!Files.isRegularFile(file)) {
                return false;
            }
        }
        try (InputStream in = new GZIPInputStream(Files.newInputStream(file), 1 << 16)) {
            parse(in, regionX, regionZ, dim, sink);
        } catch (IOException | RuntimeException e) {
            System.err.println("[nether-pathfinder] exception thrown parsing region " + regionX + "," + regionZ + ": " + e);
        }
        return true;
    }

    /** Parses an already decompressed {@code .bcr2} or legacy {@code .bcr} region stream. */
    static void parse(InputStream raw, int regionX, int regionZ, NetherPathfinder.Dimension dimension, ChunkSink sink) throws IOException {
        final DataInputStream in = new DataInputStream(raw);
        final int magic = in.readInt();
        if (magic == CachedRegion.CACHED_REGION_MAGIC_V2) {
            parseV2(in, regionX, regionZ, sink);
            return;
        }
        if (magic != CachedRegion.CACHED_REGION_MAGIC) {
            System.err.println("[nether-pathfinder] bad magic for baritone region " + regionX + "," + regionZ);
            return;
        }
        if (dimension == null) {
            System.err.println("[nether-pathfinder] legacy .bcr region requires known dimension directory for " + regionX + "," + regionZ);
            return;
        }
        final int height = dimension == NetherPathfinder.Dimension.OVERWORLD ? 384 : 256;
        final byte[] data = new byte[(2 * 16 * 16 * height) / 8];
        for (int x = 0; x < 32; x++) {
            for (int z = 0; z < 32; z++) {
                final int present = in.readByte();
                if (present == 1) {
                    in.readFully(data);
                    sink.accept(x + 32 * regionX, z + 32 * regionZ, parseChunkV1(height, data));
                }
            }
        }
    }

    private static void parseV2(DataInputStream in, int regionX, int regionZ, ChunkSink sink) throws IOException {
        final short version = in.readShort();
        if (version != CachedRegion.BCR2_VERSION) {
            System.err.println("[nether-pathfinder] unsupported .bcr2 version " + version);
            return;
        }
        in.readInt(); // minY
        final int height = in.readInt();
        final int numSections = in.readUnsignedShort();
        final long[] presentMask = new long[16];
        for (int w = 0; w < 16; w++) {
            presentMask[w] = in.readLong();
        }
        final byte[] secMask = new byte[(numSections + 7) >>> 3];
        final byte[] secBuf = new byte[CachedChunk.SECTION_BYTES];
        final int maxY = Math.min(height, 384);

        for (int i = 0; i < 1024; i++) {
            if (((presentMask[i >>> 6] >>> (i & 63)) & 1L) == 0L) {
                continue;
            }
            in.readFully(secMask);
            final Chunk chunk = new Chunk();
            for (int s = 0; s < numSections; s++) {
                if ((secMask[s >>> 3] & (1 << (s & 7))) == 0) {
                    continue;
                }
                in.readFully(secBuf);
                int yBase = s << 4;
                if (yBase >= maxY) {
                    continue;
                }
                int maxLocalY = Math.min(16, maxY - yBase);
                for (int yLocal = 0; yLocal < maxLocalY; yLocal++) {
                    int y = yBase | yLocal;
                    int layerBase = yLocal << 7;
                    for (int z = 0; z < 16; z++) {
                        int rowBase = layerBase | (z << 3);
                        for (int pair = 0; pair < 8; pair++) {
                            int b = secBuf[rowBase + pair] & 0xFF;
                            if (b == 0) {
                                continue;
                            }
                            int xEven = pair << 1;
                            if ((b & 0x0F) != 0) {
                                chunk.setBlock(xEven, y, z, true);
                            }
                            if ((b & 0xF0) != 0) {
                                chunk.setBlock(xEven + 1, y, z, true);
                            }
                        }
                    }
                }
            }
            int cx = (i >>> 5) + 32 * regionX;
            int cz = (i & 31) + 32 * regionZ;
            sink.accept(cx, cz, chunk);
        }
    }

    private static int positionIndex(int x, int y, int z) {
        return (x << 1) | (z << 5) | (y << 9);
    }

    private static int get2Bits(int i, byte[] data) {
        return (data[i / 8] >> (i % 8)) & 0b11;
    }

    private static Chunk parseChunkV1(int height, byte[] data) {
        final Chunk chunk = new Chunk();
        for (int y = 0; y < height; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    if (get2Bits(positionIndex(x, y, z), data) != 0) {
                        chunk.setBlock(x, y, z, true);
                    }
                }
            }
        }
        return chunk;
    }
}
