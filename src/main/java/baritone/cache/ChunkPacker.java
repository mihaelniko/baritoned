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
import baritone.pathing.movement.MovementHelper;
import baritone.utils.accessor.IPalettedContainer;
import baritone.utils.pathing.PathingBlockType;
import baritone.utils.pathing.PathingBlockType4;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.util.BitStorage;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.GlobalPalette;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.SingleValuePalette;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static baritone.utils.BlockStateInterface.getFromChunk;

/**
 * Packs {@link LevelChunk}s into sparse 4-bit {@link CachedChunk}s using direct palette unpacking
 * and incremental dirty-section repacking.
 *
 * @author Brady
 * @since 8/3/2018
 */
public final class ChunkPacker {

    private ChunkPacker() {}

    public static CachedChunk pack(LevelChunk chunk) {
        final int height = chunk.getLevel().dimensionType().height();
        final int minY = chunk.getMinY();
        final int numSections = CachedChunk.sectionCount(height);
        byte[][] sections = new byte[numSections][];
        Map<String, List<BlockPos>> specialBlocks = new HashMap<>();

        try {
            LevelChunkSection[] chunkSections = chunk.getSections();
            int limit = Math.min(numSections, chunkSections.length);
            for (int secIdx = 0; secIdx < limit; secIdx++) {
                LevelChunkSection section = chunkSections[secIdx];
                if (section == null || section.hasOnlyAir()) {
                    continue;
                }
                sections[secIdx] = packSection(section, chunk, secIdx, minY, specialBlocks);
            }
        } catch (Exception e) {
            e.printStackTrace();
        }

        int[] heightMap = new int[256];
        CachedChunk.calculateHeightMapFromSections(sections, height, heightMap);
        BlockState[] overview = buildOverview(chunk, sections, heightMap);
        return new CachedChunk(chunk.getPos().x(), chunk.getPos().z(), minY, height, sections, overview, specialBlocks, System.currentTimeMillis(), heightMap);
    }

    /**
     * Incrementally repacks only the sections whose bits are set in {@code dirtySectionMask},
     * reusing all clean section byte arrays from {@code previous} by reference.
     */
    public static CachedChunk repackDirtySections(CachedChunk previous, LevelChunk chunk, long dirtySectionMask) {
        if (previous == null || dirtySectionMask == -1L) {
            return pack(chunk);
        }
        final int height = chunk.getLevel().dimensionType().height();
        final int minY = chunk.getMinY();
        final int numSections = CachedChunk.sectionCount(height);
        if (previous.height != height || previous.minY != minY || previous.getSectionCount() != numSections || numSections > 64) {
            return pack(chunk);
        }

        byte[][] sections = previous.copySectionsSpine();
        Map<String, List<BlockPos>> specialBlocks = new HashMap<>();

        // Retain special block entries from clean sections
        for (Map.Entry<String, List<BlockPos>> entry : previous.getRelativeBlocks().entrySet()) {
            List<BlockPos> kept = null;
            for (BlockPos pos : entry.getValue()) {
                int secIdx = (pos.getY() - minY) >>> 4;
                if (secIdx >= 0 && secIdx < 64 && ((dirtySectionMask >>> secIdx) & 1L) != 0L) {
                    continue;
                }
                if (kept == null) {
                    kept = new ArrayList<>();
                }
                kept.add(pos);
            }
            if (kept != null && !kept.isEmpty()) {
                specialBlocks.put(entry.getKey(), kept);
            }
        }

        try {
            LevelChunkSection[] chunkSections = chunk.getSections();
            int limit = Math.min(numSections, chunkSections.length);
            long mask = dirtySectionMask;
            while (mask != 0L) {
                int secIdx = Long.numberOfTrailingZeros(mask);
                mask &= mask - 1L;
                if (secIdx >= limit) {
                    break;
                }
                LevelChunkSection section = chunkSections[secIdx];
                if (section == null || section.hasOnlyAir()) {
                    sections[secIdx] = null;
                } else {
                    sections[secIdx] = packSection(section, chunk, secIdx, minY, specialBlocks);
                }
            }
        } catch (Exception e) {
            e.printStackTrace();
            return pack(chunk);
        }

        int[] newHeightMap = new int[256];
        CachedChunk.calculateHeightMapFromSections(sections, height, newHeightMap);
        BlockState[] prevOverview = previous.getOverview();
        BlockState[] overview = prevOverview.clone();
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                int col = (z << 4) | x;
                int newTop = newHeightMap[col];
                int oldTop = previous.getHeightAt(x, z);
                int newTopSec = newTop >>> 4;
                boolean topSecDirty = newTopSec < 64 && ((dirtySectionMask >>> newTopSec) & 1L) != 0L;
                if (newTop != oldTop || topSecDirty || overview[col] == null) {
                    if (newTop == 0 && getCodeFromSections(sections, x, 0, z) == PathingBlockType4.AIR.code) {
                        overview[col] = Blocks.AIR.defaultBlockState();
                    } else {
                        overview[col] = getFromChunk(chunk, x, newTop, z);
                    }
                }
            }
        }

        return new CachedChunk(chunk.getPos().x(), chunk.getPos().z(), minY, height, sections, overview, specialBlocks, System.currentTimeMillis(), newHeightMap);
    }

    private static int getCodeFromSections(byte[][] sections, int x, int adjY, int z) {
        byte[] sec = sections[adjY >>> 4];
        if (sec == null) {
            return PathingBlockType4.AIR.code;
        }
        return CachedChunk.getSectionNibble(sec, x, adjY & 15, z);
    }

    private static BlockState[] buildOverview(LevelChunk chunk, byte[][] sections, int[] heightMap) {
        BlockState[] blocks = new BlockState[256];
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                int col = (z << 4) | x;
                int topY = heightMap[col];
                if (topY == 0 && getCodeFromSections(sections, x, 0, z) == PathingBlockType4.AIR.code) {
                    blocks[col] = Blocks.AIR.defaultBlockState();
                } else {
                    blocks[col] = getFromChunk(chunk, x, topY, z);
                }
            }
        }
        return blocks;
    }

    @SuppressWarnings("unchecked")
    private static byte[] packSection(LevelChunkSection section, LevelChunk chunk, int secIdx, int minY, Map<String, List<BlockPos>> specialBlocks) {
        PalettedContainer<BlockState> bsc = section.getStates();
        int yReal = secIdx << 4;

        if (bsc instanceof IPalettedContainer<?>) {
            IPalettedContainer.IData<BlockState> data = ((IPalettedContainer<BlockState>) bsc).getData();
            if (data != null) {
                Palette<BlockState> palette = data.getPalette();
                if (palette instanceof SingleValuePalette) {
                    BlockState single = palette.valueFor(0);
                    int code = PathingBlockType4.classifyStatic(single);
                    Block block = single.getBlock();
                    boolean special = CachedChunk.BLOCKS_TO_KEEP_TRACK_OF.contains(block);
                    if (code == PathingBlockType4.AIR.code && !special) {
                        return null;
                    }
                    if (special) {
                        String name = BlockUtils.blockToString(block);
                        List<BlockPos> list = specialBlocks.computeIfAbsent(name, k -> new ArrayList<>(4096));
                        for (int y1 = 0; y1 < 16; y1++) {
                            int worldY = (yReal | y1) + minY;
                            for (int z = 0; z < 16; z++) {
                                for (int x = 0; x < 16; x++) {
                                    list.add(new BlockPos(x, worldY, z));
                                }
                            }
                        }
                    }
                    if (code == PathingBlockType4.WATER.code) {
                        return packSectionWaterCheckOnly(single, chunk, yReal, minY);
                    }
                    byte[] out = new byte[CachedChunk.SECTION_BYTES];
                    byte packed = (byte) ((code << 4) | code);
                    Arrays.fill(out, packed);
                    return out;
                }

                BitStorage storage = data.getStorage();
                if (!(palette instanceof GlobalPalette) && storage != null) {
                    int bitsPerEntry = storage.getBits();
                    long[] raw = storage.getRaw();
                    if (bitsPerEntry > 0 && raw != null && raw.length > 0) {
                        return packSectionFromLocalPalette(palette, storage, raw, bitsPerEntry, chunk, yReal, minY, specialBlocks);
                    }
                }
            }
        }

        return packSectionFallback(bsc, chunk, yReal, minY, specialBlocks);
    }

    private static byte[] packSectionWaterCheckOnly(BlockState waterState, LevelChunk chunk, int yReal, int minY) {
        byte[] out = new byte[CachedChunk.SECTION_BYTES];
        byte packedWater = (byte) ((PathingBlockType4.WATER.code << 4) | PathingBlockType4.WATER.code);
        Arrays.fill(out, packedWater);
        // Only border cells can see flowing water outside a uniform still-water section
        for (int y1 = 0; y1 < 16; y1++) {
            int adjY = yReal | y1;
            int worldY = adjY + minY;
            for (int i = 0; i < 16; i++) {
                if (isBorderWaterFlowing(waterState, chunk, i, worldY, 0)) {
                    CachedChunk.setSectionNibble(out, i, y1, 0, PathingBlockType4.LAVA_OR_FLOWING.code);
                }
                if (isBorderWaterFlowing(waterState, chunk, i, worldY, 15)) {
                    CachedChunk.setSectionNibble(out, i, y1, 15, PathingBlockType4.LAVA_OR_FLOWING.code);
                }
                if (i > 0 && i < 15) {
                    if (isBorderWaterFlowing(waterState, chunk, 0, worldY, i)) {
                        CachedChunk.setSectionNibble(out, 0, y1, i, PathingBlockType4.LAVA_OR_FLOWING.code);
                    }
                    if (isBorderWaterFlowing(waterState, chunk, 15, worldY, i)) {
                        CachedChunk.setSectionNibble(out, 15, y1, i, PathingBlockType4.LAVA_OR_FLOWING.code);
                    }
                }
            }
        }
        return out;
    }

    private static byte[] packSectionFromLocalPalette(
            Palette<BlockState> palette,
            BitStorage storage,
            long[] raw,
            int bitsPerEntry,
            LevelChunk chunk,
            int yReal,
            int minY,
            Map<String, List<BlockPos>> specialBlocks
    ) {
        int paletteSize = palette.getSize();
        byte[] codes = new byte[paletteSize];
        BlockState[] states = new BlockState[paletteSize];
        boolean[] isStillWater = new boolean[paletteSize];
        String[] specialNames = null;
        boolean anyNonAir = false;

        for (int i = 0; i < paletteSize; i++) {
            BlockState state = palette.valueFor(i);
            states[i] = state;
            int code = PathingBlockType4.classifyStatic(state);
            codes[i] = (byte) code;
            if (code != PathingBlockType4.AIR.code) {
                anyNonAir = true;
            }
            if (code == PathingBlockType4.WATER.code) {
                isStillWater[i] = true;
            }
            Block block = state.getBlock();
            if (CachedChunk.BLOCKS_TO_KEEP_TRACK_OF.contains(block)) {
                if (specialNames == null) {
                    specialNames = new String[paletteSize];
                }
                specialNames[i] = BlockUtils.blockToString(block);
            }
        }

        if (!anyNonAir && specialNames == null) {
            return null;
        }

        byte[] out = new byte[CachedChunk.SECTION_BYTES];
        boolean wroteNonAir = false;
        int arraySize = Math.min(4096, storage.getSize());
        long maxEntryValue = (1L << bitsPerEntry) - 1L;
        int limitOffset = 64 - bitsPerEntry;

        for (int i = 0, idx = 0; i < raw.length && idx < arraySize; i++) {
            long word = raw[i];
            for (int offset = 0; offset <= limitOffset && idx < arraySize; offset += bitsPerEntry, idx++) {
                int pid = (int) ((word >>> offset) & maxEntryValue);
                if (pid >= paletteSize) {
                    continue;
                }
                int code = codes[pid];
                if (isStillWater[pid]) {
                    int x = idx & 15;
                    int z = (idx >>> 4) & 15;
                    int adjY = yReal | (idx >>> 8);
                    code = refineStillWaterCode(states[pid], chunk, x, adjY, adjY + minY, z);
                }
                if (code != 0) {
                    wroteNonAir = true;
                    int byteIdx = idx >>> 1;
                    if ((idx & 1) == 0) {
                        out[byteIdx] |= (byte) code;
                    } else {
                        out[byteIdx] |= (byte) (code << 4);
                    }
                }
                if (specialNames != null && specialNames[pid] != null) {
                    int x = idx & 15;
                    int z = (idx >>> 4) & 15;
                    int worldY = (yReal | (idx >>> 8)) + minY;
                    specialBlocks.computeIfAbsent(specialNames[pid], k -> new ArrayList<>()).add(new BlockPos(x, worldY, z));
                }
            }
        }

        return wroteNonAir ? out : null;
    }

    private static byte[] packSectionFallback(PalettedContainer<BlockState> bsc, LevelChunk chunk, int yReal, int minY, Map<String, List<BlockPos>> specialBlocks) {
        byte[] out = null;
        for (int y1 = 0; y1 < 16; y1++) {
            int adjY = yReal | y1;
            int worldY = adjY + minY;
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    BlockState state = bsc.get(x, y1, z);
                    int code = classifyWithContext(state, chunk, x, adjY, worldY, z);
                    if (code != PathingBlockType4.AIR.code) {
                        if (out == null) {
                            out = new byte[CachedChunk.SECTION_BYTES];
                        }
                        CachedChunk.setSectionNibble(out, x, y1, z, code);
                    }
                    Block block = state.getBlock();
                    if (CachedChunk.BLOCKS_TO_KEEP_TRACK_OF.contains(block)) {
                        String name = BlockUtils.blockToString(block);
                        specialBlocks.computeIfAbsent(name, b -> new ArrayList<>()).add(new BlockPos(x, worldY, z));
                    }
                }
            }
        }
        return out;
    }

    static int classifyWithContext(BlockState state, LevelChunk chunk, int x, int adjY, int worldY, int z) {
        int code = PathingBlockType4.classifyStatic(state);
        if (code == PathingBlockType4.WATER.code) {
            return refineStillWaterCode(state, chunk, x, adjY, worldY, z);
        }
        return code;
    }

    private static int refineStillWaterCode(BlockState state, LevelChunk chunk, int x, int adjY, int worldY, int z) {
        if ((x != 15 && MovementHelper.possiblyFlowing(getFromChunk(chunk, x + 1, adjY, z)))
                || (x != 0 && MovementHelper.possiblyFlowing(getFromChunk(chunk, x - 1, adjY, z)))
                || (z != 15 && MovementHelper.possiblyFlowing(getFromChunk(chunk, x, adjY, z + 1)))
                || (z != 0 && MovementHelper.possiblyFlowing(getFromChunk(chunk, x, adjY, z - 1)))) {
            return PathingBlockType4.LAVA_OR_FLOWING.code;
        }
        if (x == 0 || x == 15 || z == 0 || z == 15) {
            if (isBorderWaterFlowing(state, chunk, x, worldY, z)) {
                return PathingBlockType4.LAVA_OR_FLOWING.code;
            }
        }
        return PathingBlockType4.WATER.code;
    }

    private static boolean isBorderWaterFlowing(BlockState state, LevelChunk chunk, int x, int worldY, int z) {
        // PackerThread runs off the client thread; guard live ClientLevel fluid flow queries against chunk unload races.
        try {
            Level level = chunk.getLevel();
            if (level == null) {
                return false;
            }
            Vec3 flow = state.getFluidState().getFlow(level, new BlockPos(x + (chunk.getPos().x() << 4), worldY, z + (chunk.getPos().z() << 4)));
            return flow.x != 0.0 || flow.z != 0.0;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static BlockState pathingTypeToBlock(PathingBlockType type, DimensionType dimension, ResourceKey<Level> dimensionId) {
        switch (type) {
            case AIR:
                return Blocks.AIR.defaultBlockState();
            case WATER:
                return Blocks.WATER.defaultBlockState();
            case AVOID:
                return Blocks.LAVA.defaultBlockState();
            case SOLID:
                if (dimensionId == Level.NETHER) {
                    return Blocks.NETHERRACK.defaultBlockState();
                } else if (dimensionId == Level.END) {
                    return Blocks.END_STONE.defaultBlockState();
                } else {
                    return Blocks.STONE.defaultBlockState();
                }
            default:
                return null;
        }
    }
}
