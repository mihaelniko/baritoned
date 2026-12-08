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

import baritone.api.utils.BlockOptionalMetaLookup;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import static org.junit.Assert.*;

public class WorldSectionIndexTest {

    @BeforeClass
    public static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static LevelChunkSection newSection() {
        PalettedContainer<BlockState> states = new PalettedContainer<>(
                Blocks.AIR.defaultBlockState(),
                Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY)
        );
        return new LevelChunkSection(states, null);
    }

    @Test
    public void sectionKeyPackingRoundTripsNegativeAndExtremeCoordinates() {
        int[] xs = {-1_875_000, -1024, -1, 0, 1, 512, 1_875_000};
        int[] zs = {-1_875_000, -99, -1, 0, 7, 2048, 1_875_000};
        int[] ss = {0, 1, 15, 23, 63, 255};
        for (int cx : xs) {
            for (int cz : zs) {
                for (int s : ss) {
                    long key = WorldSectionIndex.sectionKey(cx, s, cz);
                    assertEquals(cx, WorldSectionIndex.keyChunkX(key));
                    assertEquals(cz, WorldSectionIndex.keyChunkZ(key));
                    assertEquals(s, WorldSectionIndex.keySectionIdx(key));
                }
            }
        }
    }

    @Test
    public void indexedSectionsMatchBruteForceScanAcrossRandomizedWorld() {
        WorldSectionIndex index = new WorldSectionIndex();
        Map<Long, LevelChunkSection> sections = new HashMap<>();
        Random rand = new Random(20261208L);

        Block[] paletteChoices = {
                Blocks.STONE, Blocks.DEEPSLATE, Blocks.DIRT, Blocks.COAL_ORE,
                Blocks.IRON_ORE, Blocks.DIAMOND_ORE, Blocks.ANCIENT_DEBRIS, Blocks.CHEST
        };

        // Create a 7x7 chunk grid (-3..3) x 6 sections (0..5) = 294 sections
        for (int cx = -3; cx <= 3; cx++) {
            for (int cz = -3; cz <= 3; cz++) {
                for (int s = 0; s < 6; s++) {
                    LevelChunkSection sec = newSection();
                    // Fill base stone in lower sections, leave some empty air sections
                    if (s < 4) {
                        for (int x = 0; x < 16; x += 4) {
                            sec.setBlockState(x, 0, 0, Blocks.STONE.defaultBlockState(), false);
                        }
                        if (rand.nextInt(5) == 0) {
                            int rx = rand.nextInt(16);
                            int ry = rand.nextInt(16);
                            int rz = rand.nextInt(16);
                            Block rare = paletteChoices[4 + rand.nextInt(4)];
                            sec.setBlockState(rx, ry, rz, rare.defaultBlockState(), false);
                        }
                    }
                    long sk = WorldSectionIndex.sectionKey(cx, s, cz);
                    sections.put(sk, sec);
                    index.indexSection(cx, s, cz, sec, 6);
                }
            }
        }

        // Query for DIAMOND_ORE + ANCIENT_DEBRIS within radius 2 of (0, 0), player at section 2
        BlockOptionalMetaLookup lookup = new BlockOptionalMetaLookup(Blocks.DIAMOND_ORE, Blocks.ANCIENT_DEBRIS);
        long[] hits = index.querySections(List.of(Blocks.DIAMOND_ORE, Blocks.ANCIENT_DEBRIS), 0, 0, 2, 2);

        // Verify nearest-first ordering
        long prevScore = -1L;
        for (long sk : hits) {
            int cx = WorldSectionIndex.keyChunkX(sk);
            int cz = WorldSectionIndex.keyChunkZ(sk);
            int s = WorldSectionIndex.keySectionIdx(sk);
            assertTrue(Math.abs(cx) <= 2 && Math.abs(cz) <= 2);
            long score = ((long) (cx * cx + cz * cz) << 16) | Math.abs(s - 2);
            assertTrue("Results must be sorted nearest-first", score >= prevScore);
            prevScore = score;
        }

        // Collect positions via indexed sections
        List<BlockPos> indexedPositions = new ArrayList<>();
        FasterWorldScanner.GlobalPaletteCache cache = new FasterWorldScanner.GlobalPaletteCache();
        for (long sk : hits) {
            int cx = WorldSectionIndex.keyChunkX(sk);
            int cz = WorldSectionIndex.keyChunkZ(sk);
            int s = WorldSectionIndex.keySectionIdx(sk);
            FasterWorldScanner.visitSection(lookup, sections.get(sk), indexedPositions, (long) cx << 4, -64 + (s << 4), (long) cz << 4, Integer.MAX_VALUE, cache);
        }

        // Compare against exhaustive brute-force scan across all chunks in radius 2
        Set<BlockPos> bruteForcePositions = new HashSet<>();
        for (int cx = -2; cx <= 2; cx++) {
            for (int cz = -2; cz <= 2; cz++) {
                for (int s = 0; s < 6; s++) {
                    LevelChunkSection sec = sections.get(WorldSectionIndex.sectionKey(cx, s, cz));
                    List<BlockPos> tmp = new ArrayList<>();
                    FasterWorldScanner.visitSection(lookup, sec, tmp, (long) cx << 4, -64 + (s << 4), (long) cz << 4, Integer.MAX_VALUE, cache);
                    bruteForcePositions.addAll(tmp);
                }
            }
        }

        assertEquals("Indexed scan must match brute-force recall 100%", bruteForcePositions, new HashSet<>(indexedPositions));
        assertTrue("Inverted index should skip the vast majority of 150 sections in radius 2", hits.length < 40);
    }

    @Test
    public void incrementalSectionRefreshChunkUnloadAndGlobalPaletteSafety() {
        WorldSectionIndex index = new WorldSectionIndex();
        LevelChunkSection sec = newSection();
        sec.setBlockState(1, 2, 3, Blocks.STONE.defaultBlockState(), false);
        index.indexSection(4, 2, -5, sec, 24);

        // Diamond ore absent initially
        assertEquals(0, index.querySections(List.of(Blocks.DIAMOND_ORE), 4, -5, 2, 4).length);

        // Place a diamond ore and refresh section
        sec.setBlockState(4, 5, 6, Blocks.DIAMOND_ORE.defaultBlockState(), false);
        index.indexSection(4, 2, -5, sec, 24);
        long[] found = index.querySections(List.of(Blocks.DIAMOND_ORE), 4, -5, 2, 4);
        assertEquals(1, found.length);
        assertEquals(WorldSectionIndex.sectionKey(4, 2, -5), found[0]);

        // Mine the diamond ore (replace with air) — section is cleaned up on next rebuild
        LevelChunkSection cleanSec = newSection();
        cleanSec.setBlockState(1, 2, 3, Blocks.STONE.defaultBlockState(), false);
        index.indexSection(4, 2, -5, cleanSec, 24);
        assertEquals(0, index.querySections(List.of(Blocks.DIAMOND_ORE), 4, -5, 2, 4).length);

        // GlobalPalette section inside radius must always be returned to prevent false negatives
        index.indexSectionBlocks(5, 3, -5, null, true, 24);
        long[] withGlobal = index.querySections(List.of(Blocks.EMERALD_ORE), 4, -5, 2, 4);
        assertEquals(1, withGlobal.length);
        assertEquals(WorldSectionIndex.sectionKey(5, 3, -5), withGlobal[0]);

        // Unloading chunks removes all indexed entries cleanly
        index.removeChunk(4, -5);
        index.removeChunk(5, -5);
        assertEquals(0, index.indexedChunkCount());
        assertEquals(0, index.indexedSectionCount());
        assertEquals(0, index.querySections(List.of(Blocks.STONE, Blocks.EMERALD_ORE), 4, -5, 2, 4).length);
    }
}
