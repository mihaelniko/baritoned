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
import net.minecraft.core.BlockPos;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.GZIPOutputStream;

import static org.junit.Assert.*;

/**
 * Package-level unit tests for Sub-Project 4 Unit D pathfinder upgrades:
 * bounded/cancellable {@link PathFinder#findAir}, {@link Raytracer#refine} respecting {@link NetherPathfinder.CacheMiss},
 * and custom-dimension {@code .bcr2} loading in {@link BaritoneRegion}.
 */
public class UnitDElytraPathfinderTest {

    @Test
    public void findAirRespectsCancellationAndBoundedNodeLimit() {
        final NetherPathfinder ctx = new NetherPathfinder(1L, null, NetherPathfinder.Dimension.NETHER, 128);
        // Populate a 3x3 chunk block completely solid so findAir cannot succeed locally
        for (int cx = -1; cx <= 1; cx++) {
            for (int cz = -1; cz <= 1; cz++) {
                Chunk solid = ctx.allocateAndInsertChunk(cx, cz);
                for (int s = 0; s < 8; s++) {
                    solid.fillSection(s, true);
                }
            }
        }

        // Pre-cancelled context must abort immediately and return null
        ctx.cancel();
        assertNull(PathFinder.findAir(ctx, Size.X4, 8, 64, 8, true));
        ctx.clearCancelled();

        // Small node cap inside solid volume must terminate cleanly with null instead of hanging/throwing
        assertNull(PathFinder.findAir(ctx, Size.X4, 8, 64, 8, true, 64));
    }

    @Test
    public void raytracerRefineHonorsCacheMissWithoutGeneratingTerrain() {
        final NetherPathfinder ctx = new NetherPathfinder(12345L, null, NetherPathfinder.Dimension.OVERWORLD, 384);
        final List<BlockPos> raw = List.of(
                new BlockPos(0, 100, 0),
                new BlockPos(16, 100, 0),
                new BlockPos(32, 100, 0),
                new BlockPos(48, 100, 0)
        );

        // With CacheMiss.SOLID on unknown chunks: preserves intermediate points and generates ZERO Nether chunks
        List<BlockPos> refinedSolid = Raytracer.refine(ctx, raw, NetherPathfinder.CacheMiss.SOLID);
        assertEquals(raw.size(), refinedSolid.size());
        assertEquals("SOLID refine must not generate Nether chunks", 0, ctx.chunkCount());

        // With CacheMiss.AIR on unknown chunks: collapses straight line to endpoints without generating chunks
        List<BlockPos> refinedAir = Raytracer.refine(ctx, raw, NetherPathfinder.CacheMiss.AIR);
        assertEquals(2, refinedAir.size());
        assertEquals(raw.get(0), refinedAir.get(0));
        assertEquals(raw.get(raw.size() - 1), refinedAir.get(1));
        assertEquals("AIR refine must not generate Nether chunks", 0, ctx.chunkCount());
    }

    @Test
    public void baritoneRegionLoadsBcr2FromCustomDimensionDirectory() throws Exception {
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(bytes); DataOutputStream out = new DataOutputStream(gz)) {
            out.writeInt(CachedRegion.CACHED_REGION_MAGIC_V2);
            out.writeShort(CachedRegion.BCR2_VERSION);
            out.writeInt(-64); // minY
            out.writeInt(384); // height
            out.writeShort(24); // numSections
            long[] present = new long[16];
            int idx = (2 << 5) | 4;
            present[idx >>> 6] |= 1L << (idx & 63);
            for (long w : present) {
                out.writeLong(w);
            }
            // Section presence mask: only section 1 present (3 bytes for 24 sections)
            out.writeByte(0b0000_0010);
            out.writeByte(0);
            out.writeByte(0);
            byte[] sec1 = new byte[CachedChunk.SECTION_BYTES];
            CachedChunk.setSectionNibble(sec1, 5, 3, 7, 3); // SOLID at y = 16 + 3 = 19
            out.write(sec1);
        }

        final Path dir = Files.createTempDirectory("np-custom-dim");
        final Path regions = dir.resolve("my_custom_dimension_512").resolve("cache");
        Files.createDirectories(regions);
        Files.write(regions.resolve("r.0.0.bcr2"), bytes.toByteArray());
        try {
            // Legacy folder-name lookup still returns null for custom dimensions
            assertNull(BaritoneRegion.dimensionOf(regions.toString()));

            // Yet .bcr2 loads cleanly via its self-describing header!
            final NetherPathfinder ctx = new NetherPathfinder(1L, regions.toString(), NetherPathfinder.Dimension.OVERWORLD, 384);
            assertTrue(ctx.tryLoadRegion(2, 4) > 0);
            Chunk c = ctx.getChunk(2, 4);
            assertNotNull(c);
            assertTrue(c.isSolid(5, 19, 7));
            assertFalse(c.isSolid(5, 20, 7));
        } finally {
            Files.deleteIfExists(regions.resolve("r.0.0.bcr2"));
            Files.deleteIfExists(regions);
            Files.deleteIfExists(regions.getParent());
            Files.deleteIfExists(dir);
        }
    }
}
