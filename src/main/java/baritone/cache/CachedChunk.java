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

import baritone.api.utils.BlockUtils;
import baritone.utils.pathing.PathingBlockType;
import baritone.utils.pathing.PathingBlockType4;
import com.google.common.collect.ImmutableSet;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.dimension.DimensionType;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;
import java.util.Map;

/**
 * Immutable cached representation of a single 16xHx16 chunk using sparse 4-bit per-section nibble storage
 * ({@link PathingBlockType4}), surface overview blocks, heightmap, and tracked special block coordinates.
 *
 * @author Brady
 * @since 8/3/2018
 */
public final class CachedChunk {

    public static final int SECTION_BYTES = 2048; // 16 * 16 * 16 blocks * 4 bits / 8

    // In legacy BitSet layout: bit index is bits[0] (high bit 0b10), bit index+1 is bits[1] (low bit 0b01).
    // Thus raw 2-bit little-endian extraction (word >>> index) & 3 yields:
    // 0b00 -> AIR (0), 0b01 -> AVOID (2), 0b10 -> WATER (1), 0b11 -> SOLID (3).
    private static final int[] BITSET_PAIR_TO_CODE4 = {
            PathingBlockType4.AIR.code,
            PathingBlockType4.LAVA_OR_FLOWING.code,
            PathingBlockType4.WATER.code,
            PathingBlockType4.SOLID.code
    };

    public static final ImmutableSet<Block> BLOCKS_TO_KEEP_TRACK_OF = new ImmutableSet.Builder<Block>()
        .add(
            Blocks.ENDER_CHEST,
            Blocks.FURNACE,
            Blocks.CHEST,
            Blocks.TRAPPED_CHEST,
            Blocks.BARREL,
            Blocks.SHULKER_BOX,
            Blocks.END_PORTAL,
            Blocks.END_PORTAL_FRAME,
            Blocks.SPAWNER,
            Blocks.BARRIER,
            Blocks.OBSERVER,
            Blocks.NETHER_PORTAL,
            Blocks.HOPPER,
            Blocks.BEACON,
            Blocks.BREWING_STAND,

// TODO: Maybe add a predicate for blocks to keep track of?
// This should really not need to happen
            Blocks.CREEPER_HEAD,
            Blocks.CREEPER_WALL_HEAD,
            Blocks.DRAGON_HEAD,
            Blocks.DRAGON_WALL_HEAD,
            Blocks.PLAYER_HEAD,
            Blocks.PLAYER_WALL_HEAD,
            Blocks.ZOMBIE_HEAD,
            Blocks.ZOMBIE_WALL_HEAD,
            Blocks.SKELETON_SKULL,
            Blocks.SKELETON_WALL_SKULL,
            Blocks.WITHER_SKELETON_SKULL,
            Blocks.WITHER_SKELETON_WALL_SKULL,
            Blocks.ENCHANTING_TABLE,
            Blocks.ANVIL,
            Blocks.DRAGON_EGG,
            Blocks.JUKEBOX,
            Blocks.END_GATEWAY,
            Blocks.COBWEB,
            Blocks.NETHER_WART,
            Blocks.LADDER,
            Blocks.VINE
        ).addAll(Blocks.DYED_SHULKER_BOX.asList())
        .addAll(Blocks.BED.asList())
        .build();

    public final int minY;
    public final int height;

    /**
     * Legacy 2-bit chunk data size in bits (kept for {@code .bcr} v1 compatibility).
     */
    public final int size;

    /**
     * Legacy 2-bit chunk data size in bytes (kept for {@code .bcr} v1 compatibility).
     */
    public final int sizeInBytes;

    /**
     * The chunk x coordinate
     */
    public final int x;

    /**
     * The chunk z coordinate
     */
    public final int z;

    /**
     * Sparse per-16x16x16 section 4-bit nibble arrays. All-air sections are {@code null}.
     * Nibble index inside a section: {@code n = (yLocal << 8) | (z << 4) | x};
     * byte index {@code n >>> 1}, low nibble for even {@code x}, high nibble for odd {@code x}.
     */
    private final byte[][] sections;

    private final Int2ObjectOpenHashMap<String> special;

    /**
     * The block names of each surface level block for generating an overview
     */
    private final BlockState[] overview;

    private final int[] heightMap;

    private final Map<String, List<BlockPos>> specialBlockLocations;

    public final long cacheTimestamp;

    CachedChunk(int x, int z, int height, BitSet data, BlockState[] overview, Map<String, List<BlockPos>> specialBlockLocations, long cacheTimestamp) {
        this(x, z, 0, height, data, overview, specialBlockLocations, cacheTimestamp);
    }

    CachedChunk(int x, int z, int minY, int height, BitSet data, BlockState[] overview, Map<String, List<BlockPos>> specialBlockLocations, long cacheTimestamp) {
        this.size = size(height);
        this.sizeInBytes = sizeInBytes(size);
        validateSize(data);

        this.x = x;
        this.z = z;
        this.minY = minY;
        this.height = height;
        this.sections = convertBitSetToSections(data, height);
        this.overview = overview;
        this.heightMap = new int[256];
        this.specialBlockLocations = specialBlockLocations;
        this.cacheTimestamp = cacheTimestamp;
        if (specialBlockLocations.isEmpty()) {
            this.special = null;
        } else {
            this.special = new Int2ObjectOpenHashMap<>();
            setSpecial(minY);
        }
        calculateHeightMapFromSections(this.sections, this.height, this.heightMap);
    }

    CachedChunk(int x, int z, int minY, int height, byte[][] sections, BlockState[] overview, Map<String, List<BlockPos>> specialBlockLocations, long cacheTimestamp) {
        this(x, z, minY, height, sections, overview, specialBlockLocations, cacheTimestamp, null);
    }

    CachedChunk(int x, int z, int minY, int height, byte[][] sections, BlockState[] overview, Map<String, List<BlockPos>> specialBlockLocations, long cacheTimestamp, int[] precomputedHeightMap) {
        int expectedSections = (height + 15) >>> 4;
        if (sections.length != expectedSections) {
            throw new IllegalArgumentException("Expected " + expectedSections + " sections for height " + height + ", got " + sections.length);
        }
        this.size = size(height);
        this.sizeInBytes = sizeInBytes(size);
        this.x = x;
        this.z = z;
        this.minY = minY;
        this.height = height;
        this.sections = sections;
        this.overview = overview;
        this.specialBlockLocations = specialBlockLocations;
        this.cacheTimestamp = cacheTimestamp;
        if (specialBlockLocations.isEmpty()) {
            this.special = null;
        } else {
            this.special = new Int2ObjectOpenHashMap<>();
            setSpecial(minY);
        }
        if (precomputedHeightMap != null && precomputedHeightMap.length == 256) {
            this.heightMap = precomputedHeightMap;
        } else {
            this.heightMap = new int[256];
            calculateHeightMapFromSections(this.sections, this.height, this.heightMap);
        }
    }

    public static int size(int dimension_height) {
        return 2 * 16 * 16 * dimension_height;
    }

    public static int sizeInBytes(int size) {
        return size / 8;
    }

    public static int sectionCount(int height) {
        return (height + 15) >>> 4;
    }

    public static int getSectionNibble(byte[] section, int x, int yLocal, int z) {
        int idx = (yLocal << 8) | (z << 4) | x;
        int b = section[idx >>> 1] & 0xFF;
        return (idx & 1) == 0 ? (b & 0xF) : (b >>> 4);
    }

    public static void setSectionNibble(byte[] section, int x, int yLocal, int z, int code) {
        int idx = (yLocal << 8) | (z << 4) | x;
        int byteIdx = idx >>> 1;
        if ((idx & 1) == 0) {
            section[byteIdx] = (byte) ((section[byteIdx] & 0xF0) | (code & 0xF));
        } else {
            section[byteIdx] = (byte) ((section[byteIdx] & 0x0F) | ((code & 0xF) << 4));
        }
    }

    private static byte[][] convertBitSetToSections(BitSet data, int height) {
        int numSections = sectionCount(height);
        byte[][] sections = new byte[numSections][];
        long[] words = data.toLongArray();
        if (words.length == 0) {
            return sections;
        }
        int maxY = Math.min(height, (words.length + 7) >>> 3);
        for (int y = 0; y < maxY; y++) {
            int secIdx = y >>> 4;
            int yLocal = y & 15;
            byte[] sec = sections[secIdx];
            int wordBase = y << 3;
            for (int w = 0; w < 8; w++) {
                int wi = wordBase | w;
                if (wi >= words.length) {
                    break;
                }
                long word = words[wi];
                if (word == 0L) {
                    continue;
                }
                if (sec == null) {
                    sec = new byte[SECTION_BYTES];
                    sections[secIdx] = sec;
                }
                int zEven = w << 1;
                int zOdd = zEven | 1;
                int rowEvenBase = ((yLocal << 8) | (zEven << 4)) >>> 1;
                int rowOddBase = ((yLocal << 8) | (zOdd << 4)) >>> 1;
                // Lower 32 bits of word: z = zEven, x = 0..15 (2 bits each)
                for (int pair = 0; pair < 8; pair++) {
                    int shift = pair << 2;
                    int c0 = BITSET_PAIR_TO_CODE4[(int) ((word >>> shift) & 3L)];
                    int c1 = BITSET_PAIR_TO_CODE4[(int) ((word >>> (shift + 2)) & 3L)];
                    if ((c0 | c1) != 0) {
                        sec[rowEvenBase + pair] = (byte) (c0 | (c1 << 4));
                    }
                }
                // Upper 32 bits of word: z = zOdd, x = 0..15 (2 bits each)
                long hi = word >>> 32;
                if (hi != 0L) {
                    for (int pair = 0; pair < 8; pair++) {
                        int shift = pair << 2;
                        int c0 = BITSET_PAIR_TO_CODE4[(int) ((hi >>> shift) & 3L)];
                        int c1 = BITSET_PAIR_TO_CODE4[(int) ((hi >>> (shift + 2)) & 3L)];
                        if ((c0 | c1) != 0) {
                            sec[rowOddBase + pair] = (byte) (c0 | (c1 << 4));
                        }
                    }
                }
            }
        }
        return sections;
    }

    private void setSpecial(int minY) {
        for (Map.Entry<String, List<BlockPos>> entry : specialBlockLocations.entrySet()) {
            for (BlockPos pos : entry.getValue()) {
                int shiftedY = pos.getY() - minY;
                if (shiftedY >= 0 && shiftedY < height) {
                    special.put(getPositionIndex(pos.getX(), shiftedY, pos.getZ()), entry.getKey());
                }
            }
        }
    }

    public int getBlockType4(int x, int adjY, int z) {
        if (adjY < 0 || adjY >= height) {
            return PathingBlockType4.AIR.code;
        }
        byte[] sec = sections[adjY >>> 4];
        if (sec == null) {
            return PathingBlockType4.AIR.code;
        }
        return getSectionNibble(sec, x & 15, adjY & 15, z & 15);
    }

    public int getSectionCount() {
        return sections.length;
    }

    public boolean isSectionEmpty(int sectionIdx) {
        return sectionIdx < 0 || sectionIdx >= sections.length || sections[sectionIdx] == null;
    }

    byte[] getSection(int sectionIdx) {
        return sections[sectionIdx];
    }

    byte[][] copySectionsSpine() {
        return sections.clone();
    }

    public int getHeightAt(int x, int z) {
        return heightMap[((z & 15) << 4) | (x & 15)];
    }

    public final BlockState getBlock(int x, int y, int z, DimensionType dimension, ResourceKey<Level> dimensionId) {
        if (y < 0 || y >= height) {
            return Blocks.AIR.defaultBlockState();
        }
        int code = getBlockType4(x, y, z);
        int internalPos = (z << 4) | x;
        if (heightMap[internalPos] == y
                && code != PathingBlockType4.LAVA_OR_FLOWING.code
                && code != PathingBlockType4.AIR.code
                && overview[internalPos] != null) {
            // Surface block: return exact overview BlockState except when flagged as flowing/lava hazard.
            return overview[internalPos];
        }
        if (special != null) {
            String str = special.get(getPositionIndex(x, y, z));
            if (str != null) {
                return BlockUtils.stringToBlockRequired(str).defaultBlockState();
            }
        }
        return PathingBlockType4.toBlockState(code, y, dimension, dimensionId);
    }

    static void calculateHeightMapFromSections(byte[][] sections, int height, int[] heightMap) {
        Arrays.fill(heightMap, 0);
        boolean[] found = new boolean[256];
        int left = 256;
        for (int secIdx = sections.length - 1; secIdx >= 0 && left > 0; secIdx--) {
            byte[] sec = sections[secIdx];
            if (sec == null) {
                continue;
            }
            int yBase = secIdx << 4;
            int maxLocalY = Math.min(15, height - 1 - yBase);
            for (int yLocal = maxLocalY; yLocal >= 0 && left > 0; yLocal--) {
                int y = yBase | yLocal;
                int layerOffset = yLocal << 7; // (yLocal << 8) >>> 1 = 128 bytes per Y layer
                for (int z = 0; z < 16; z++) {
                    int rowByteBase = layerOffset | (z << 3);
                    int colBase = z << 4;
                    for (int pair = 0; pair < 8; pair++) {
                        int b = sec[rowByteBase + pair] & 0xFF;
                        if (b == 0) {
                            continue;
                        }
                        int xEven = pair << 1;
                        if ((b & 0x0F) != 0) {
                            int col = colBase | xEven;
                            if (!found[col]) {
                                found[col] = true;
                                heightMap[col] = y;
                                left--;
                            }
                        }
                        if ((b & 0xF0) != 0) {
                            int col = colBase | (xEven + 1);
                            if (!found[col]) {
                                found[col] = true;
                                heightMap[col] = y;
                                left--;
                            }
                        }
                    }
                }
            }
        }
    }

    // Retained for backward compatibility and CachedChunkHeightMapTest.
    static void calculateHeightMap(BitSet data, int height, int[] heightMap) {
        Arrays.fill(heightMap, 0);
        long[] words = data.toLongArray(); // trailing zero words are cut off, those are air anyway
        // bit 2i of each word = column i still hasn't found its top block
        long[] todo = new long[8];
        Arrays.fill(todo, 0x5555555555555555L);
        int left = 256;
        for (int y = Math.min(height - 1, (words.length >> 3)); y >= 0 && left > 0; y--) {
            for (int w = 0; w < 8; w++) {
                int wi = (y << 3) | w;
                if (todo[w] == 0 || wi >= words.length) {
                    continue;
                }
                long v = words[wi];
                // either of a column's two bits set = not air, fold that onto the even bit
                long found = (v | (v >>> 1)) & todo[w];
                todo[w] &= ~found;
                while (found != 0) {
                    int bit = Long.numberOfTrailingZeros(found);
                    // bit = ((z & 1) << 5) | (x << 1), and the word is z >> 1. see getPositionIndex
                    int x = (bit & 31) >> 1;
                    int z = (w << 1) | (bit >> 5);
                    heightMap[z << 4 | x] = y;
                    left--;
                    found &= found - 1;
                }
            }
        }
    }

    public final BlockState[] getOverview() {
        return overview;
    }

    public final Map<String, List<BlockPos>> getRelativeBlocks() {
        return specialBlockLocations;
    }

    public final ArrayList<BlockPos> getAbsoluteBlocks(String blockType) {
        List<BlockPos> rel = specialBlockLocations.get(blockType);
        if (rel == null) {
            return null;
        }
        ArrayList<BlockPos> res = new ArrayList<>(rel.size());
        for (BlockPos pos : rel) {
            res.add(new BlockPos(pos.getX() + x * 16, pos.getY(), pos.getZ() + z * 16));
        }
        return res;
    }

    /**
     * Exports this chunk in the legacy 2-bit {@code .bcr} byte array layout.
     */
    public final byte[] toByteArray() {
        BitSet bits = new BitSet(size);
        for (int secIdx = 0; secIdx < sections.length; secIdx++) {
            byte[] sec = sections[secIdx];
            if (sec == null) {
                continue;
            }
            int yBase = secIdx << 4;
            int maxLocalY = Math.min(16, height - yBase);
            for (int yLocal = 0; yLocal < maxLocalY; yLocal++) {
                int y = yBase | yLocal;
                int layerBase = yLocal << 7;
                for (int z = 0; z < 16; z++) {
                    int rowBase = layerBase | (z << 3);
                    for (int pair = 0; pair < 8; pair++) {
                        int b = sec[rowBase + pair] & 0xFF;
                        if (b == 0) {
                            continue;
                        }
                        int xEven = pair << 1;
                        int lo = b & 0x0F;
                        if (lo != 0) {
                            boolean[] legacyBits = PathingBlockType4.toLegacy2Bit(lo).getBits();
                            int idx = getPositionIndex(xEven, y, z);
                            bits.set(idx, legacyBits[0]);
                            bits.set(idx + 1, legacyBits[1]);
                        }
                        int hi = b >>> 4;
                        if (hi != 0) {
                            boolean[] legacyBits = PathingBlockType4.toLegacy2Bit(hi).getBits();
                            int idx = getPositionIndex(xEven + 1, y, z);
                            bits.set(idx, legacyBits[0]);
                            bits.set(idx + 1, legacyBits[1]);
                        }
                    }
                }
            }
        }
        return bits.toByteArray();
    }

    /**
     * Returns the raw legacy 2-bit bit index of the specified position.
     */
    public static int getPositionIndex(int x, int y, int z) {
        return (x << 1) | (z << 5) | (y << 9);
    }

    private void validateSize(BitSet data) {
        if (data.size() > size) {
            throw new IllegalArgumentException("BitSet of invalid length provided");
        }
    }
}
