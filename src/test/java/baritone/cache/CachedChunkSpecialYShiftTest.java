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
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderSet;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.valueproviders.UniformInt;
import net.minecraft.world.attribute.EnvironmentAttributeMap;
import net.minecraft.world.level.CardinalLighting;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.dimension.DimensionType;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;

public class CachedChunkSpecialYShiftTest {

    @BeforeClass
    public static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static DimensionType makeDimension(boolean hasCeiling, int minY, int height, int logicalHeight) {
        return new DimensionType(
                false,
                !hasCeiling,
                hasCeiling,
                false,
                1.0,
                minY,
                height,
                logicalHeight,
                HolderSet.empty(),
                0.0f,
                new DimensionType.MonsterSettings(UniformInt.of(0, 7), 0),
                DimensionType.Skybox.OVERWORLD,
                CardinalLighting.Type.DEFAULT,
                EnvironmentAttributeMap.EMPTY,
                HolderSet.empty(),
                Optional.empty()
        );
    }

    private static void setBlockType(BitSet bits, int x, int adjY, int z, PathingBlockType type) {
        int idx = CachedChunk.getPositionIndex(x, adjY, z);
        boolean[] b = type.getBits();
        bits.set(idx, b[0]);
        bits.set(idx + 1, b[1]);
    }

    @Test
    public void overworldSpecialBlocksResolveAtShiftedYWithoutPhantoms() {
        int minY = -64;
        int height = 384;
        DimensionType overworld = makeDimension(false, minY, height, 384);

        BitSet bits = new BitSet(CachedChunk.size(height));
        BlockState[] overview = new BlockState[256];
        Arrays.fill(overview, Blocks.AIR.defaultBlockState());

        // Cap the column at worldY = 120 so heightMap doesn't intercept lower lookups
        int x = 3;
        int z = 7;
        setBlockType(bits, x, 120 - minY, z, PathingBlockType.SOLID);
        overview[z << 4 | x] = Blocks.GRASS_BLOCK.defaultBlockState();

        // Mark special block positions as SOLID in bitset (just like ChunkPacker)
        int negWorldY = -50; // adjY = 14
        int posWorldY = 70;  // adjY = 134
        setBlockType(bits, x, negWorldY - minY, z, PathingBlockType.SOLID);
        setBlockType(bits, x, posWorldY - minY, z, PathingBlockType.SOLID);

        // Also mark worldY = 6 (adjY = 70, where the unshifted bug used to place the phantom chest) as SOLID
        setBlockType(bits, x, posWorldY, z, PathingBlockType.SOLID);

        Map<String, List<BlockPos>> specials = new HashMap<>();
        specials.put("spawner", List.of(new BlockPos(x, negWorldY, z)));
        specials.put("chest", List.of(new BlockPos(x, posWorldY, z)));

        CachedChunk chunk = new CachedChunk(2, -1, minY, height, bits, overview, specials, 1000L);

        // Both negative and positive world Y special blocks resolve at shifted adjY = worldY - minY
        assertEquals(Blocks.SPAWNER, chunk.getBlock(x, negWorldY - minY, z, overworld, Level.OVERWORLD).getBlock());
        assertEquals(Blocks.CHEST, chunk.getBlock(x, posWorldY - minY, z, overworld, Level.OVERWORLD).getBlock());

        // Phantom location 64 blocks below (+70 worldY -> adjY = 70 = worldY +6) must NOT return chest
        assertNotEquals(Blocks.CHEST, chunk.getBlock(x, posWorldY, z, overworld, Level.OVERWORLD).getBlock());
        assertEquals(Blocks.STONE, chunk.getBlock(x, posWorldY, z, overworld, Level.OVERWORLD).getBlock());

        // getAbsoluteBlocks preserves world Y coordinates
        assertEquals(List.of(new BlockPos(x + 32, negWorldY, z - 16)), chunk.getAbsoluteBlocks("spawner"));
        assertEquals(List.of(new BlockPos(x + 32, posWorldY, z - 16)), chunk.getAbsoluteBlocks("chest"));
    }

    @Test
    public void bedrockObsidianHeuristicTriggersAtBottomFiveLayers() {
        int overworldMinY = -64;
        int overworldHeight = 384;
        DimensionType overworld = makeDimension(false, overworldMinY, overworldHeight, 384);

        BitSet owBits = new BitSet(CachedChunk.size(overworldHeight));
        BlockState[] owOverview = new BlockState[256];
        Arrays.fill(owOverview, Blocks.AIR.defaultBlockState());

        // Fill column (1, z=2) from worldY = -64..10 as SOLID so heightMap is at adjY = 74
        for (int worldY = -64; worldY <= 10; worldY++) {
            setBlockType(owBits, 1, worldY - overworldMinY, 2, PathingBlockType.SOLID);
        }
        owOverview[2 << 4 | 1] = Blocks.STONE.defaultBlockState();

        CachedChunk owChunk = new CachedChunk(0, 0, overworldMinY, overworldHeight, owBits, owOverview, Map.of(), 1000L);
        for (int worldY = -64; worldY <= -60; worldY++) {
            assertEquals("Expected obsidian at overworld worldY=" + worldY,
                    Blocks.OBSIDIAN, owChunk.getBlock(1, worldY - overworldMinY, 2, overworld, Level.OVERWORLD).getBlock());
        }
        assertEquals(Blocks.STONE, owChunk.getBlock(1, -59 - overworldMinY, 2, overworld, Level.OVERWORLD).getBlock());

        // Nether: minY = 0, height = 256, logicalHeight = 128, hasCeiling = true
        DimensionType nether = makeDimension(true, 0, 256, 128);
        BitSet netherBits = new BitSet(CachedChunk.size(256));
        BlockState[] netherOverview = new BlockState[256];
        Arrays.fill(netherOverview, Blocks.AIR.defaultBlockState());
        for (int y = 0; y <= 128; y++) {
            setBlockType(netherBits, 4, y, 5, PathingBlockType.SOLID);
        }
        netherOverview[5 << 4 | 4] = Blocks.NETHERRACK.defaultBlockState();

        CachedChunk netherChunk = new CachedChunk(0, 0, 0, 256, netherBits, netherOverview, Map.of(), 1000L);
        for (int worldY = 0; worldY <= 4; worldY++) {
            assertEquals("Expected obsidian at nether worldY=" + worldY,
                    Blocks.OBSIDIAN, netherChunk.getBlock(4, worldY, 5, nether, Level.NETHER).getBlock());
        }
        assertEquals(Blocks.NETHERRACK, netherChunk.getBlock(4, 5, 5, nether, Level.NETHER).getBlock());
        assertEquals(Blocks.BEDROCK, netherChunk.getBlock(4, 127, 5, nether, Level.NETHER).getBlock());
    }
}
