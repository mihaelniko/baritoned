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

import baritone.utils.pathing.PathingBlockType;
import baritone.utils.pathing.PathingBlockType4;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderSet;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.valueproviders.UniformInt;
import net.minecraft.world.attribute.EnvironmentAttributeMap;
import net.minecraft.world.level.CardinalLighting;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.level.dimension.DimensionType;
import org.junit.BeforeClass;
import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class Bcr2CacheAndLockFreeTest {

    @BeforeClass
    public static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static DimensionType overworldDim() {
        return new DimensionType(
                false, true, false, false, 1.0,
                -64, 384, 384,
                HolderSet.empty(), 0.0f,
                new DimensionType.MonsterSettings(UniformInt.of(0, 7), 0),
                DimensionType.Skybox.OVERWORLD,
                CardinalLighting.Type.DEFAULT,
                EnvironmentAttributeMap.EMPTY,
                HolderSet.empty(),
                Optional.empty()
        );
    }

    @Test
    public void all16NibbleCodesRoundTripInSparseSections() {
        DimensionType ow = overworldDim();
        int minY = -64;
        int height = 384;
        byte[][] sections = new byte[CachedChunk.sectionCount(height)][];
        sections[4] = new byte[CachedChunk.SECTION_BYTES]; // adjY 64..79 (worldY 0..15)
        sections[8] = new byte[CachedChunk.SECTION_BYTES]; // cap layer at adjY 128 so overview doesn't shadow section 4

        BlockState[] overview = new BlockState[256];
        Arrays.fill(overview, Blocks.AIR.defaultBlockState());

        for (int code = 0; code < 16; code++) {
            CachedChunk.setSectionNibble(sections[4], code, 3, 2, code);
            CachedChunk.setSectionNibble(sections[8], code, 0, 2, PathingBlockType4.SOLID.code);
            overview[(2 << 4) | code] = Blocks.GRASS_BLOCK.defaultBlockState();
        }

        CachedChunk chunk = new CachedChunk(1, -2, minY, height, sections, overview, Map.of(), 12345L);
        // Empty air sections remain null
        assertNull(chunk.getSection(0));
        assertNull(chunk.getSection(23));
        assertNotNull(chunk.getSection(4));

        for (int code = 0; code < 16; code++) {
            assertEquals("Code mismatch at x=" + code, code, chunk.getBlockType4(code, 67, 2));
            BlockState actual = chunk.getBlock(code, 67, 2, ow, Level.OVERWORLD);
            BlockState expected = PathingBlockType4.toBlockState(code, 67, ow, Level.OVERWORLD);
            assertEquals("BlockState mismatch for code=" + code, expected, actual);
        }

        // Verify waterlogged solid top state properties
        BlockState wl = chunk.getBlock(PathingBlockType4.WATERLOGGED_SOLID.code, 67, 2, ow, Level.OVERWORLD);
        assertEquals(SlabType.TOP, wl.getValue(SlabBlock.TYPE));
        assertTrue(wl.getValue(SlabBlock.WATERLOGGED));

        // Verify surface overview resolves at heightMap
        assertEquals(Blocks.GRASS_BLOCK, chunk.getBlock(5, 128, 2, ow, Level.OVERWORLD).getBlock());
        assertEquals(128, chunk.getHeightAt(5, 2));
    }

    @Test
    public void legacyBitSetConversionPreservesWaterAvoidSolidAir() {
        DimensionType ow = overworldDim();
        int height = 384;
        BitSet bits = new BitSet(CachedChunk.size(height));
        BlockState[] overview = new BlockState[256];
        Arrays.fill(overview, Blocks.AIR.defaultBlockState());

        PathingBlockType[] all = {PathingBlockType.AIR, PathingBlockType.WATER, PathingBlockType.AVOID, PathingBlockType.SOLID};
        for (int i = 0; i < all.length; i++) {
            boolean[] b = all[i].getBits();
            int idx = CachedChunk.getPositionIndex(i, 40, 3);
            bits.set(idx, b[0]);
            bits.set(idx + 1, b[1]);
            // Cap above at adjY = 80 so heightMap doesn't intercept
            int capIdx = CachedChunk.getPositionIndex(i, 80, 3);
            bits.set(capIdx, true);
            bits.set(capIdx + 1, true);
            overview[(3 << 4) | i] = Blocks.STONE.defaultBlockState();
        }

        CachedChunk chunk = new CachedChunk(0, 0, -64, height, bits, overview, Map.of(), 999L);
        assertEquals(Blocks.AIR, chunk.getBlock(0, 40, 3, ow, Level.OVERWORLD).getBlock());
        assertEquals(Blocks.WATER, chunk.getBlock(1, 40, 3, ow, Level.OVERWORLD).getBlock());
        assertEquals(Blocks.LAVA, chunk.getBlock(2, 40, 3, ow, Level.OVERWORLD).getBlock());
        assertEquals(Blocks.STONE, chunk.getBlock(3, 40, 3, ow, Level.OVERWORLD).getBlock());

        // Export back to legacy 2-bit BitSet and verify round-trip
        BitSet exported = BitSet.valueOf(chunk.toByteArray());
        for (int i = 0; i < all.length; i++) {
            int idx = CachedChunk.getPositionIndex(i, 40, 3);
            assertEquals(all[i], PathingBlockType.fromBits(exported.get(idx), exported.get(idx + 1)));
        }
    }

    @Test
    public void bcr2SaveLoadAndLegacyV1FallbackRoundTrip() throws Exception {
        DimensionType ow = overworldDim();
        int minY = -64;
        int height = 384;
        Path dir = Files.createTempDirectory("baritone-bcr2-test");
        try {
            CachedRegion region = new CachedRegion(2, -1, ow, Level.OVERWORLD);

            byte[][] sections = new byte[CachedChunk.sectionCount(height)][];
            sections[1] = new byte[CachedChunk.SECTION_BYTES]; // adjY 16..31 (worldY -48..-33)
            sections[10] = new byte[CachedChunk.SECTION_BYTES]; // adjY 160..175 (worldY 96..111)
            CachedChunk.setSectionNibble(sections[1], 3, 4, 7, PathingBlockType4.BOTTOM_SLAB.code);
            CachedChunk.setSectionNibble(sections[1], 4, 4, 7, PathingBlockType4.CLIMBABLE.code);
            CachedChunk.setSectionNibble(sections[1], 5, 4, 7, PathingBlockType4.HAZARD.code);
            CachedChunk.setSectionNibble(sections[1], 6, 4, 7, PathingBlockType4.SOLID.code);
            CachedChunk.setSectionNibble(sections[10], 3, 2, 7, PathingBlockType4.SOLID.code);
            CachedChunk.setSectionNibble(sections[10], 4, 2, 7, PathingBlockType4.SOLID.code);
            CachedChunk.setSectionNibble(sections[10], 5, 2, 7, PathingBlockType4.SOLID.code);
            CachedChunk.setSectionNibble(sections[10], 6, 2, 7, PathingBlockType4.SOLID.code);

            BlockState[] overview = new BlockState[256];
            Arrays.fill(overview, Blocks.AIR.defaultBlockState());
            for (int x = 3; x <= 6; x++) {
                overview[(7 << 4) | x] = Blocks.OAK_LEAVES.defaultBlockState();
            }

            Map<String, List<BlockPos>> specials = new HashMap<>();
            specials.put("spawner", List.of(new BlockPos(6, -44, 7))); // adjY = 20

            int chunkX = 5 + 32 * 2;
            int chunkZ = 9 + 32 * -1;
            CachedChunk chunk = new CachedChunk(chunkX, chunkZ, minY, height, sections, overview, specials, 777777L);
            region.updateCachedChunk(5, 9, chunk);

            // Save in .bcr2 format
            region.saveV2(dir.toString());
            assertTrue(Files.exists(CachedRegion.getRegionFileV2(dir, 2, -1)));
            assertFalse(Files.exists(CachedRegion.getRegionFile(dir, 2, -1)));

            // Reload into fresh CachedRegion
            CachedRegion reloaded = new CachedRegion(2, -1, ow, Level.OVERWORLD);
            reloaded.load(dir.toString());
            assertTrue(reloaded.isCached(5 * 16 + 3, 9 * 16 + 7));
            assertEquals(Blocks.STONE_SLAB, reloaded.getBlock(5 * 16 + 3, -44, 9 * 16 + 7).getBlock());
            assertEquals(Blocks.LADDER, reloaded.getBlock(5 * 16 + 4, -44, 9 * 16 + 7).getBlock());
            assertEquals(Blocks.CACTUS, reloaded.getBlock(5 * 16 + 5, -44, 9 * 16 + 7).getBlock());
            assertEquals(Blocks.SPAWNER, reloaded.getBlock(5 * 16 + 6, -44, 9 * 16 + 7).getBlock());
            assertEquals(Blocks.OAK_LEAVES, reloaded.getBlock(5 * 16 + 3, 98, 9 * 16 + 7).getBlock());
            assertEquals(777777L, reloaded.getChunk(5, 9).cacheTimestamp);
            assertNull(reloaded.getChunk(5, 9).getSection(0));
            assertNull(reloaded.getChunk(5, 9).getSection(20));

            // Also verify legacy .bcr v1 fallback when .bcr2 does not exist
            Files.delete(CachedRegion.getRegionFileV2(dir, 2, -1));
            region.updateCachedChunk(5, 9, chunk);
            region.saveLegacyV1(dir.toString());
            assertTrue(Files.exists(CachedRegion.getRegionFile(dir, 2, -1)));

            CachedRegion fromV1 = new CachedRegion(2, -1, ow, Level.OVERWORLD);
            fromV1.load(dir.toString());
            assertTrue(fromV1.isCached(5 * 16 + 3, 9 * 16 + 7));
            assertEquals(Blocks.SPAWNER, fromV1.getBlock(5 * 16 + 6, -44, 9 * 16 + 7).getBlock());
            assertEquals(Blocks.OAK_LEAVES, fromV1.getBlock(5 * 16 + 3, 98, 9 * 16 + 7).getBlock());
        } finally {
            Files.walk(dir).sorted((a, b) -> b.compareTo(a)).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (Exception ignored) {}
            });
        }
    }

    @Test
    public void lockFreeConcurrentReadsWritesAndSavesNeverFail() throws Exception {
        DimensionType ow = overworldDim();
        Path dir = Files.createTempDirectory("baritone-lockfree-test");
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            CachedRegion region = new CachedRegion(0, 0, ow, Level.OVERWORLD);
            BlockState[] overview = new BlockState[256];
            Arrays.fill(overview, Blocks.STONE.defaultBlockState());

            CountDownLatch start = new CountDownLatch(1);
            List<Future<?>> futures = new ArrayList<>();

            // Writer thread continuously publishing new immutable CachedChunks
            futures.add(pool.submit(() -> {
                start.await();
                for (int iter = 0; iter < 120; iter++) {
                    byte[][] secs = new byte[CachedChunk.sectionCount(384)][];
                    secs[4] = new byte[CachedChunk.SECTION_BYTES];
                    CachedChunk.setSectionNibble(secs[4], 2, 0, 2, (iter & 1) == 0 ? PathingBlockType4.SOLID.code : PathingBlockType4.STAIR_OR_STEP.code);
                    CachedChunk c = new CachedChunk(iter & 7, (iter >> 3) & 7, -64, 384, secs, overview, Map.of(), System.currentTimeMillis());
                    region.updateCachedChunk(iter & 7, (iter >> 3) & 7, c);
                }
                return null;
            }));

            // Two concurrent reader threads doing lock-free getBlock + isCached
            for (int r = 0; r < 2; r++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    for (int iter = 0; iter < 5000; iter++) {
                        int cx = iter & 7;
                        int cz = (iter >> 3) & 7;
                        if (region.isCached((cx << 4) + 2, (cz << 4) + 2)) {
                            BlockState st = region.getBlock((cx << 4) + 2, 0, (cz << 4) + 2);
                            assertNotNull(st);
                        }
                    }
                    return null;
                }));
            }

            // Saver thread calling saveV2 concurrently with active reads/writes
            futures.add(pool.submit(() -> {
                start.await();
                for (int i = 0; i < 6; i++) {
                    region.saveV2(dir.toString());
                }
                return null;
            }));

            start.countDown();
            for (Future<?> f : futures) {
                f.get(15, TimeUnit.SECONDS);
            }
            region.saveV2(dir.toString());
            assertTrue(Files.exists(CachedRegion.getRegionFileV2(dir, 0, 0)));
        } finally {
            pool.shutdownNow();
            Files.walk(dir).sorted((a, b) -> b.compareTo(a)).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (Exception ignored) {}
            });
        }
    }
}
