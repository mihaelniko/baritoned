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
import baritone.api.cache.ICachedWorld;
import baritone.api.cache.IWorldScanner;
import baritone.api.utils.BetterBlockPos;
import baritone.api.utils.BlockOptionalMeta;
import baritone.api.utils.BlockOptionalMetaLookup;
import baritone.api.utils.IPlayerContext;
import baritone.utils.accessor.IPalettedContainer;
import net.minecraft.core.BlockPos;
import net.minecraft.util.BitStorage;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkSource;
import net.minecraft.world.level.chunk.GlobalPalette;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.SingleValuePalette;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

public enum FasterWorldScanner implements IWorldScanner {
    INSTANCE;

    private static final boolean[] EMPTY_BOOL_ARRAY = new boolean[0];

    @Override
    public List<BlockPos> scanChunkRadius(IPlayerContext ctx, BlockOptionalMetaLookup filter, int max, int yLevelThreshold, int maxSearchRadius) {
        assert ctx.world() != null;
        if (maxSearchRadius < 0) {
            throw new IllegalArgumentException("chunkRange must be >= 0");
        }
        if (filter.blocks().isEmpty() || max == 0) {
            return Collections.emptyList();
        }
        if (ctx.minecraft() != null && ctx.minecraft().options != null) {
            maxSearchRadius = Math.min(maxSearchRadius, ctx.minecraft().options.renderDistance().get() + 2);
        }
        if (Baritone.settings().useSectionBlockIndex.value) {
            return scanChunkRadiusIndexed(ctx, filter, max, maxSearchRadius);
        }
        return scanChunksInternal(ctx, filter, getChunkRange(ctx.playerFeet().x >> 4, ctx.playerFeet().z >> 4, maxSearchRadius), max);
    }

    private List<BlockPos> scanChunkRadiusIndexed(IPlayerContext ctx, BlockOptionalMetaLookup filter, int max, int maxSearchRadius) {
        Level world = ctx.world();
        ChunkSource chunkProvider = world.getChunkSource();
        WorldSectionIndex index = WorldSectionIndex.forLevel(world);
        int playerChunkX = ctx.playerFeet().x >> 4;
        int playerChunkZ = ctx.playerFeet().z >> 4;
        int minY = world.getMinY();
        int playerSectionY = (ctx.playerFeet().y - minY) >> 4;

        // Ensure all currently loaded chunks inside radius are indexed (O(1) skip when already indexed)
        int minCx = playerChunkX - maxSearchRadius;
        int maxCx = playerChunkX + maxSearchRadius;
        int minCz = playerChunkZ - maxSearchRadius;
        int maxCz = playerChunkZ + maxSearchRadius;
        for (int cx = minCx; cx <= maxCx; cx++) {
            for (int cz = minCz; cz <= maxCz; cz++) {
                if (!index.isChunkIndexed(cx, cz) && chunkProvider.hasChunk(cx, cz)) {
                    LevelChunk chunk = chunkProvider.getChunk(cx, cz, false);
                    if (chunk != null && !chunk.isEmpty()) {
                        index.indexChunk(chunk);
                    }
                }
            }
        }

        // Collect distinct target blocks from filter
        Set<Block> targetBlocks = Collections.newSetFromMap(new IdentityHashMap<>(filter.blocks().size() * 2));
        boolean wantsAir = false;
        for (BlockOptionalMeta bom : filter.blocks()) {
            Block b = bom.getBlock();
            if (b.defaultBlockState().isAir()) {
                wantsAir = true;
            } else {
                targetBlocks.add(b);
            }
        }
        if (wantsAir) {
            // Air is excluded from the inverted index; fall back to direct scan
            return scanChunksInternal(ctx, filter, getChunkRange(playerChunkX, playerChunkZ, maxSearchRadius), max);
        }

        long[] candidateSections = index.querySections(targetBlocks, playerChunkX, playerChunkZ, playerSectionY, maxSearchRadius);
        if (candidateSections.length == 0) {
            return Collections.emptyList();
        }

        int effectiveMax = max < 0 ? Integer.MAX_VALUE : max;
        List<BlockPos> blocks = new ArrayList<>(Math.min(effectiveMax, 256));
        GlobalPaletteCache globalPaletteCache = new GlobalPaletteCache();

        for (long sk : candidateSections) {
            if (blocks.size() >= effectiveMax) {
                break;
            }
            int cx = WorldSectionIndex.keyChunkX(sk);
            int cz = WorldSectionIndex.keyChunkZ(sk);
            int secIdx = WorldSectionIndex.keySectionIdx(sk);
            if (!chunkProvider.hasChunk(cx, cz)) {
                continue;
            }
            LevelChunk chunk = chunkProvider.getChunk(cx, cz, false);
            if (chunk == null) {
                continue;
            }
            LevelChunkSection[] sections = chunk.getSections();
            if (secIdx < 0 || secIdx >= sections.length) {
                continue;
            }
            visitSection(filter, sections[secIdx], blocks, (long) cx << 4, chunk.getMinY() + (secIdx << 4), (long) cz << 4, effectiveMax, globalPaletteCache);
        }
        return blocks;
    }

    @Override
    public List<BlockPos> scanChunk(IPlayerContext ctx, BlockOptionalMetaLookup filter, ChunkPos pos, int max, int yLevelThreshold) {
        Stream<BlockPos> stream = scanChunkInternal(ctx, filter, pos, max, new GlobalPaletteCache());
        if (max >= 0) {
            stream = stream.limit(max);
        }
        return stream.collect(Collectors.toList());
    }

    @Override
    public int repack(IPlayerContext ctx) {
        return this.repack(ctx, 40);
    }

    @Override
    public int repack(IPlayerContext ctx, int range) {
        ChunkSource chunkProvider = ctx.world().getChunkSource();
        ICachedWorld cachedWorld = ctx.worldData().getCachedWorld();

        BetterBlockPos playerPos = ctx.playerFeet();

        int playerChunkX = playerPos.getX() >> 4;
        int playerChunkZ = playerPos.getZ() >> 4;

        int minX = playerChunkX - range;
        int minZ = playerChunkZ - range;
        int maxX = playerChunkX + range;
        int maxZ = playerChunkZ + range;

        int queued = 0;
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                LevelChunk chunk = chunkProvider.getChunk(x, z, false);

                if (chunk != null && !chunk.isEmpty()) {
                    queued++;
                    cachedWorld.queueForPacking(chunk);
                }
            }
        }

        return queued;
    }

    // ordered in a way that the closest blocks are generally first
    public static List<ChunkPos> getChunkRange(int centerX, int centerZ, int chunkRadius) {
        List<ChunkPos> chunks = new ArrayList<>();
        chunks.add(new ChunkPos(centerX, centerZ));
        for (int i = 1; i < chunkRadius; i++) {
            for (int j = 0; j <= i; j++) {
                chunks.add(new ChunkPos(centerX - j, centerZ - i));
                if (j != 0) {
                    chunks.add(new ChunkPos(centerX + j, centerZ - i));
                    chunks.add(new ChunkPos(centerX - j, centerZ + i));
                }
                chunks.add(new ChunkPos(centerX + j, centerZ + i));
                if (j != i) {
                    chunks.add(new ChunkPos(centerX - i, centerZ - j));
                    chunks.add(new ChunkPos(centerX + i, centerZ - j));
                    if (j != 0) {
                        chunks.add(new ChunkPos(centerX - i, centerZ + j));
                        chunks.add(new ChunkPos(centerX + i, centerZ + j));
                    }
                }
            }
        }
        return chunks;
    }

    private List<BlockPos> scanChunksInternal(IPlayerContext ctx, BlockOptionalMetaLookup lookup, List<ChunkPos> chunkPositions, int maxBlocks) {
        assert ctx.world() != null;
        try {
            GlobalPaletteCache globalPaletteCache = new GlobalPaletteCache();
            Stream<BlockPos> posStream = chunkPositions.parallelStream().flatMap(p -> scanChunkInternal(ctx, lookup, p, maxBlocks, globalPaletteCache));
            if (maxBlocks >= 0) {
                posStream = posStream.limit(maxBlocks);
            }
            return posStream.collect(Collectors.toList());
        } catch (Exception e) {
            e.printStackTrace();
            throw e;
        }
    }

    // max < 0 means no limit
    private Stream<BlockPos> scanChunkInternal(IPlayerContext ctx, BlockOptionalMetaLookup lookup, ChunkPos pos, int max, GlobalPaletteCache globalPaletteCache) {
        ChunkSource chunkProvider = ctx.world().getChunkSource();
        if (!chunkProvider.hasChunk(pos.x(), pos.z())) {
            return Stream.empty();
        }

        long chunkX = (long) pos.x() << 4;
        long chunkZ = (long) pos.z() << 4;

        int playerSectionY = (ctx.playerFeet().y - ctx.world().getMinY()) >> 4;

        LevelChunk chunk = chunkProvider.getChunk(pos.x(), pos.z(), false);
        if (chunk == null) {
            return Stream.empty();
        }
        return collectChunkSections(lookup, chunk, chunkX, chunkZ, playerSectionY, max < 0 ? Integer.MAX_VALUE : max, globalPaletteCache).stream();
    }

    private List<BlockPos> collectChunkSections(BlockOptionalMetaLookup lookup, LevelChunk chunk, long chunkX, long chunkZ, int playerSection, int max, GlobalPaletteCache globalPaletteCache) {
        List<BlockPos> blocks = new ArrayList<>();
        int chunkY = chunk.getMinY();
        LevelChunkSection[] sections = chunk.getSections();
        int l = sections.length;
        int clamped = Math.max(0, Math.min(l, playerSection));
        int i = clamped - 1;
        int j = clamped;
        for (; (i >= 0 || j < l) && blocks.size() < max; ++j, --i) {
            if (j < l) {
                visitSection(lookup, sections[j], blocks, chunkX, chunkY + j * 16, chunkZ, max, globalPaletteCache);
            }
            if (i >= 0 && blocks.size() < max) {
                visitSection(lookup, sections[i], blocks, chunkX, chunkY + i * 16, chunkZ, max, globalPaletteCache);
            }
        }
        return blocks;
    }

    @SuppressWarnings("unchecked")
    static void visitSection(BlockOptionalMetaLookup lookup, LevelChunkSection section, List<BlockPos> blocks, long chunkX, int sectionY, long chunkZ, int max, GlobalPaletteCache globalPaletteCache) {
        if (section == null || section.hasOnlyAir()) {
            return;
        }

        PalettedContainer<BlockState> sectionContainer = section.getStates();
        if (!(sectionContainer instanceof IPalettedContainer<?>)) {
            // Safe fallback when MixinPalettedContainer is not applied (e.g. headless unit tests)
            for (int y = 0; y < 16 && blocks.size() < max; y++) {
                for (int z = 0; z < 16 && blocks.size() < max; z++) {
                    for (int x = 0; x < 16 && blocks.size() < max; x++) {
                        if (lookup.has(sectionContainer.get(x, y, z))) {
                            blocks.add(new BlockPos((int) chunkX + x, sectionY + y, (int) chunkZ + z));
                        }
                    }
                }
            }
            return;
        }

        IPalettedContainer.IData<BlockState> data = ((IPalettedContainer<BlockState>) sectionContainer).getData();
        if (data == null) {
            return;
        }
        BitStorage array = data.getStorage();
        if (array == null) {
            return;
        }

        Palette<BlockState> palette = data.getPalette();

        if (palette instanceof SingleValuePalette) {
            if (lookup.has(palette.valueFor(0))) {
                for (int x = 0; x < 16 && blocks.size() < max; ++x) {
                    for (int y = 0; y < 16 && blocks.size() < max; ++y) {
                        for (int z = 0; z < 16 && blocks.size() < max; ++z) {
                            blocks.add(new BlockPos(
                                (int) chunkX + x,
                                sectionY + y,
                                (int) chunkZ + z
                            ));
                        }
                    }
                }
            }
            return;
        }

        boolean[] isInFilter = getIncludedFilterIndices(lookup, palette, globalPaletteCache);
        if (isInFilter.length == 0) {
            return;
        }

        long[] longArray = array.getRaw();
        int arraySize = array.getSize();
        int bitsPerEntry = array.getBits();
        long maxEntryValue = (1L << bitsPerEntry) - 1L;

        for (int i = 0, idx = 0; i < longArray.length && idx < arraySize; ++i) {
            long l = longArray[i];
            for (int offset = 0; offset <= (64 - bitsPerEntry) && idx < arraySize; offset += bitsPerEntry, ++idx) {
                int value = (int) ((l >> offset) & maxEntryValue);
                if (value < isInFilter.length && isInFilter[value]) {
                    if (blocks.size() >= max) {
                        return;
                    }
                    blocks.add(new BlockPos(
                        (int) chunkX + ((idx & 255) & 15),
                        sectionY + (idx >> 8),
                        (int) chunkZ + ((idx & 255) >> 4)
                    ));
                }
            }
        }
    }

    private static boolean[] getIncludedFilterIndices(BlockOptionalMetaLookup lookup, Palette<BlockState> palette, GlobalPaletteCache globalPaletteCache) {
        if (palette instanceof GlobalPalette) {
            return globalPaletteCache.get(lookup);
        }

        int size = palette.getSize();
        boolean[] isInFilter = new boolean[size];
        boolean commonBlockFound = false;

        for (int i = 0; i < size; i++) {
            BlockState state = palette.valueFor(i);
            if (lookup.has(state)) {
                isInFilter[i] = true;
                commonBlockFound = true;
            }
        }

        return commonBlockFound ? isInFilter : EMPTY_BOOL_ARRAY;
    }

    private static boolean[] getIncludedFilterIndicesFromRegistry(BlockOptionalMetaLookup lookup) {
        boolean[] isInFilter = new boolean[Block.BLOCK_STATE_REGISTRY.size()];
        boolean any = false;

        for (BlockOptionalMeta bom : lookup.blocks()) {
            for (BlockState state : bom.getAllBlockStates()) {
                isInFilter[Block.BLOCK_STATE_REGISTRY.getId(state)] = true;
                any = true;
            }
        }

        return any ? isInFilter : EMPTY_BOOL_ARRAY;
    }

    static final class GlobalPaletteCache {
        private volatile boolean[] indices;

        boolean[] get(BlockOptionalMetaLookup lookup) {
            boolean[] cached = this.indices;
            if (cached == null) {
                cached = getIncludedFilterIndicesFromRegistry(lookup);
                this.indices = cached;
            }
            return cached;
        }
    }
}
