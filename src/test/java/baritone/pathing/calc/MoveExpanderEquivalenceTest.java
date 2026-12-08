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

package baritone.pathing.calc;

import baritone.Baritone;
import baritone.api.pathing.movement.ActionCosts;
import baritone.pathing.movement.CalculationContext;
import baritone.pathing.movement.Moves;
import baritone.utils.pathing.BetterWorldBorder;
import baritone.utils.pathing.MutableMoveResult;
import net.minecraft.SharedConstants;
import net.minecraft.core.Direction;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.DoorHingeSide;
import net.minecraft.world.level.block.state.properties.SlabType;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.Random;

import static org.junit.Assert.*;

public class MoveExpanderEquivalenceTest {

    private record EdgeKey(int destX, int destY, int destZ, byte moveOrd) {}

    @BeforeClass
    public static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static void assertExactEquivalence(String scenario, CalculationContext ctx, int x, int y, int z) {
        // 1. Reference: iterate all 22 Moves.values() exactly like legacy AStarPathFinder
        Map<EdgeKey, Double> expected = new HashMap<>();
        int expectedEmptyChunks = 0;
        MutableMoveResult res = new MutableMoveResult();
        BetterWorldBorder wb = ctx.worldBorder;
        for (Moves m : Moves.values()) {
            int newX = x + m.xOffset;
            int newZ = z + m.zOffset;
            if ((newX >> 4 != x >> 4 || newZ >> 4 != z >> 4) && !ctx.isLoaded(newX, newZ)) {
                if (!m.dynamicXZ) {
                    expectedEmptyChunks++;
                }
                continue;
            }
            if (!m.dynamicXZ && !wb.entirelyContains(newX, newZ)) {
                continue;
            }
            if (y + m.yOffset > ctx.maxY || y + m.yOffset < ctx.minY) {
                continue;
            }
            res.reset();
            m.apply(ctx, x, y, z, res);
            if (res.cost >= ActionCosts.COST_INF) {
                continue;
            }
            if (m.dynamicXZ && !wb.entirelyContains(res.x, res.z)) {
                continue;
            }
            expected.put(new EdgeKey(res.x, res.y, res.z, (byte) m.ordinal()), res.cost);
        }

        // 2. Candidate: MoveExpander.expandNode
        SearchCachePool.SearchBuffers buf = SearchCachePool.acquire();
        Map<EdgeKey, Double> actual = new HashMap<>();
        int actualEmptyChunks;
        ctx.claimSearchCaches(buf);
        try {
            long stats = MoveExpander.expandNode(ctx, buf, x, y, z, (dx, dy, dz, cost, ord, outDir) -> {
                EdgeKey key = new EdgeKey(dx, dy, dz, ord);
                assertFalse(scenario + ": duplicate edge emitted " + key, actual.containsKey(key));
                actual.put(key, cost);
            });
            actualEmptyChunks = (int) (stats >>> 32);
        } finally {
            ctx.releaseSearchCaches();
            SearchCachePool.release(buf);
        }

        assertEquals(scenario + ": emptyChunk count mismatch", expectedEmptyChunks, actualEmptyChunks);
        assertEquals(scenario + ": emitted edge set mismatch\nexpected=" + expected + "\nactual=" + actual, expected.keySet(), actual.keySet());
        for (Map.Entry<EdgeKey, Double> entry : expected.entrySet()) {
            double expCost = entry.getValue();
            double actCost = actual.get(entry.getKey());
            assertEquals(scenario + ": cost mismatch for " + entry.getKey() + " (" + Moves.values()[entry.getKey().moveOrd()] + ")",
                    expCost, actCost, 1e-9);
        }
    }

    @Test
    public void flatSprintAndMiningAndBridgingAndBackplacing() {
        InMemoryTestWorld world = new InMemoryTestWorld();
        BlockState stone = Blocks.STONE.defaultBlockState();
        // Flat floor around (0, 64, 0), hole on east for backplace, hole + side support on west for side-place, stone wall on north
        world.fillFloor(-3, 3, 63, -3, 3, stone);
        world.set(1, 63, 0, Blocks.AIR.defaultBlockState()); // east gap (backplace if neighbors cleared)
        world.set(1, 63, 1, Blocks.AIR.defaultBlockState());
        world.set(1, 63, -1, Blocks.AIR.defaultBlockState());
        world.set(2, 63, 0, Blocks.AIR.defaultBlockState());
        world.set(-1, 63, 0, Blocks.AIR.defaultBlockState()); // west gap with side support at (-1,63,1)
        world.set(0, 64, -1, stone); // north wall to mine
        world.set(0, 65, -1, stone);

        CalculationContext ctx = world.createContext(true, true, true, 0, 0f);
        assertExactEquivalence("flat+bridge+backplace+mine", ctx, 0, 64, 0);

        // Also with canSprint=false and hasThrowaway=false
        CalculationContext ctxNoPlace = world.createContext(false, false, false, 0, 0f);
        assertExactEquivalence("flat+noPlace+noSprint", ctxNoPlace, 0, 64, 0);
    }

    @Test
    public void ascendingBottomSlabGravelAndPillaring() {
        InMemoryTestWorld world = new InMemoryTestWorld();
        BlockState stone = Blocks.STONE.defaultBlockState();
        BlockState bottomSlab = Blocks.STONE_SLAB.defaultBlockState().setValue(SlabBlock.TYPE, SlabType.BOTTOM);
        world.fillFloor(-3, 3, 63, -3, 3, stone);
        world.set(0, 64, -1, stone); // ascend north
        world.set(1, 64, 0, bottomSlab); // ascend onto bottom slab east
        world.set(-1, 64, 0, Blocks.SOUL_SAND.defaultBlockState()); // ascend onto soul sand west
        world.set(0, 66, 0, stone); // ceiling to mine for ascend/pillar
        world.set(0, 67, 0, Blocks.GRAVEL.defaultBlockState()); // falling block above ceiling

        assertExactEquivalence("ascend+gravel+pillar", world.createContext(), 0, 64, 0);

        // Standing on bottom slab
        world.set(0, 63, 0, bottomSlab);
        assertExactEquivalence("standing-on-bottom-slab", world.createContext(), 0, 64, 0);
    }

    @Test
    public void descendingFallingWaterAndWaterBucketMlg() {
        InMemoryTestWorld world = new InMemoryTestWorld();
        BlockState stone = Blocks.STONE.defaultBlockState();
        world.set(0, 63, 0, stone);
        // North: 1-block descend
        world.set(0, 62, -1, stone);
        // South: 3-block safe fall
        world.set(0, 60, 1, stone);
        // East: 10-block fall into water pool
        world.set(1, 54, 0, Blocks.WATER.defaultBlockState());
        world.set(1, 53, 0, stone);
        // West: 15-block MLG water-bucket fall onto stone
        world.set(-1, 49, 0, stone);
        // Ladder mid-fall on (0, 63, 0) -> north test separately

        assertExactEquivalence("descend+fall+water+mlg", world.createContext(true, true, true, 0, 0f), 0, 64, 0);
        assertExactEquivalence("descend+fall+noBucket", world.createContext(true, false, true, 0, 0f), 0, 64, 0);

        // Ladder catch during fall + downward on ladder
        world.set(-1, 55, 0, Blocks.LADDER.defaultBlockState());
        world.set(0, 63, 0, Blocks.LADDER.defaultBlockState());
        world.set(0, 62, 0, stone);
        assertExactEquivalence("ladder-downward-and-catch", world.createContext(), 0, 64, 0);
    }

    @Test
    public void diagonalsAscendDescendEdgingDoorsAndHazards() {
        InMemoryTestWorld world = new InMemoryTestWorld();
        BlockState stone = Blocks.STONE.defaultBlockState();
        world.fillFloor(-3, 3, 63, -3, 3, stone);

        // NE: diagonal ascend (1, 64, -1) solid
        world.set(1, 64, -1, stone);
        // NW: diagonal descend (-1, 63, -1) air, (-1, 62, -1) stone
        world.set(-1, 63, -1, Blocks.AIR.defaultBlockState());
        world.set(-1, 62, -1, stone);
        // SE: corner edging around stone at (1, 64, 0), open at (0, 64, 1)
        world.set(1, 64, 0, stone);
        world.set(1, 65, 0, stone);
        // SW: wooden door in corner (-1, 64, 0) and lava under cutting corner (0, 63, 1)
        BlockState door = Blocks.OAK_DOOR.defaultBlockState()
                .setValue(DoorBlock.FACING, Direction.EAST)
                .setValue(DoorBlock.HINGE, DoorHingeSide.LEFT);
        world.set(-1, 64, 0, door);
        world.set(0, 63, 1, Blocks.LAVA.defaultBlockState());

        assertExactEquivalence("diagonals-mixed", world.createContext(), 0, 64, 0);
    }

    @Test
    public void parkourGapsAscendPlaceAndOvershootSafety() {
        boolean prevParkour = Baritone.settings().allowParkour.value;
        boolean prevParkourPlace = Baritone.settings().allowParkourPlace.value;
        boolean prevParkourAscend = Baritone.settings().allowParkourAscend.value;
        try {
            Baritone.settings().allowParkour.value = true;
            Baritone.settings().allowParkourPlace.value = true;
            Baritone.settings().allowParkourAscend.value = true;

            InMemoryTestWorld world = new InMemoryTestWorld();
            BlockState stone = Blocks.STONE.defaultBlockState();
            world.set(0, 63, 0, stone);
            // North: 3-block jump landing at (0, 63, -3)
            world.set(0, 63, -3, stone);
            // South: 4-block sprint jump landing at (0, 63, 4)
            world.set(0, 63, 4, stone);
            // East: 2-block parkour ascend landing on (2, 64, 0)
            world.set(2, 64, 0, stone);
            // West: gap with lava overshoot behind (-3, 63, 0) + side support for parkour place at (-2, 63, 1)
            world.set(-3, 63, 0, stone);
            world.set(-4, 64, 0, Blocks.LAVA.defaultBlockState()); // forces break -> parkourPlace at i=2!
            world.set(-2, 63, 1, stone);

            assertExactEquivalence("parkour-all-variants", world.createContext(true, true, true, 0, 0f), 0, 64, 0);
        } finally {
            Baritone.settings().allowParkour.value = prevParkour;
            Baritone.settings().allowParkourPlace.value = prevParkourPlace;
            Baritone.settings().allowParkourAscend.value = prevParkourAscend;
        }
    }

    @Test
    public void soulSandMagmaWaterAndFrostWalkerAndCustomContextOverrides() {
        boolean prevMagma = Baritone.settings().allowWalkOnMagmaBlocks.value;
        try {
            InMemoryTestWorld world = new InMemoryTestWorld();
            BlockState stone = Blocks.STONE.defaultBlockState();
            world.fillFloor(-4, 4, 63, -4, 4, stone);
            world.set(0, 63, 0, Blocks.MAGMA_BLOCK.defaultBlockState());
            world.set(1, 63, 0, Blocks.SOUL_SAND.defaultBlockState());
            world.set(-1, 63, 0, Blocks.WATER.defaultBlockState());
            world.set(0, 63, -1, Blocks.WATER.defaultBlockState());
            world.set(0, 64, 1, Blocks.WATER.defaultBlockState());
            world.set(1, 64, 1, Blocks.MAGMA_BLOCK.defaultBlockState());

            Baritone.settings().allowWalkOnMagmaBlocks.value = false;
            assertExactEquivalence("magma-disabled", world.createContext(true, true, true, 0, 0f), 0, 64, 0);

            Baritone.settings().allowWalkOnMagmaBlocks.value = true;
            assertExactEquivalence("magma-enabled-no-frost", world.createContext(true, true, true, 0, 0f), 0, 64, 0);
            assertExactEquivalence("magma-enabled-frost2", world.createContext(true, true, true, 2, 0.5f), 0, 64, 0);

            // Water column pillar test
            world.set(0, 63, 0, stone);
            world.set(0, 64, 0, Blocks.WATER.defaultBlockState());
            world.set(0, 65, 0, Blocks.WATER.defaultBlockState());
            world.set(0, 66, 0, Blocks.WATER.defaultBlockState());
            assertExactEquivalence("water-column-pillar", world.createContext(true, true, true, 0, 0f), 0, 64, 0);

            // Custom CalculationContext subclass overrides (like BuilderCalculationContext)
            CalculationContext custom = new InMemoryTestWorld.TestCalculationContext(
                    world.toBsi(),
                    InMemoryTestWorld.fakeToolSet(),
                    true, true, true, 0, 0f
            ) {
                @Override
                public double costOfPlacingAt(int x, int y, int z, BlockState current) {
                    return (x + z) % 2 == 0 ? 0.0 : super.costOfPlacingAt(x, y, z, current) * 2.5;
                }

                @Override
                public double breakCostMultiplierAt(int x, int y, int z, BlockState current) {
                    return x < 0 ? 5.0 : 1.0;
                }
            };
            world.set(0, 64, 0, Blocks.AIR.defaultBlockState());
            world.set(0, 65, 0, Blocks.AIR.defaultBlockState());
            world.set(0, 66, 0, Blocks.AIR.defaultBlockState());
            world.set(-1, 64, 0, stone);
            world.set(1, 63, 0, Blocks.AIR.defaultBlockState());
            assertExactEquivalence("custom-calc-context", custom, 0, 64, 0);
        } finally {
            Baritone.settings().allowWalkOnMagmaBlocks.value = prevMagma;
        }
    }

    @Test
    public void randomizedTerrainFuzzMatchesAll22Moves() {
        boolean prevParkour = Baritone.settings().allowParkour.value;
        boolean prevParkourPlace = Baritone.settings().allowParkourPlace.value;
        boolean prevParkourAscend = Baritone.settings().allowParkourAscend.value;
        boolean prevDiagParkour = Baritone.settings().allowDiagonalParkour.value;
        boolean prevDescParkour = Baritone.settings().allowDescendingParkour.value;
        boolean prevSwim3D = Baritone.settings().allowUnderwaterSwimming.value;
        boolean prevCrawl = Baritone.settings().allowCrawling.value;
        boolean prevMagma = Baritone.settings().allowWalkOnMagmaBlocks.value;
        boolean prevAssumeWater = Baritone.settings().assumeWalkOnWater.value;
        try {
            Baritone.settings().allowParkour.value = true;
            Baritone.settings().allowParkourPlace.value = true;
            Baritone.settings().allowParkourAscend.value = true;
            Baritone.settings().allowDiagonalParkour.value = true;
            Baritone.settings().allowDescendingParkour.value = true;
            Baritone.settings().allowUnderwaterSwimming.value = true;
            Baritone.settings().allowCrawling.value = true;

            BlockState[] palette = {
                    Blocks.AIR.defaultBlockState(),
                    Blocks.AIR.defaultBlockState(),
                    Blocks.AIR.defaultBlockState(),
                    Blocks.AIR.defaultBlockState(),
                    Blocks.STONE.defaultBlockState(),
                    Blocks.STONE.defaultBlockState(),
                    Blocks.DIRT.defaultBlockState(),
                    Blocks.WATER.defaultBlockState(),
                    Blocks.WATER.defaultBlockState().setValue(LiquidBlock.LEVEL, 3),
                    Blocks.LAVA.defaultBlockState(),
                    Blocks.SOUL_SAND.defaultBlockState(),
                    Blocks.MAGMA_BLOCK.defaultBlockState(),
                    Blocks.GRAVEL.defaultBlockState(),
                    Blocks.LADDER.defaultBlockState(),
                    Blocks.VINE.defaultBlockState(),
                    Blocks.STONE_SLAB.defaultBlockState().setValue(SlabBlock.TYPE, SlabType.BOTTOM),
                    Blocks.STONE_SLAB.defaultBlockState().setValue(SlabBlock.TYPE, SlabType.TOP),
                    Blocks.OAK_STAIRS.defaultBlockState(),
                    Blocks.OAK_DOOR.defaultBlockState().setValue(DoorBlock.FACING, Direction.NORTH).setValue(DoorBlock.HINGE, DoorHingeSide.LEFT),
                    Blocks.OAK_DOOR.defaultBlockState().setValue(DoorBlock.FACING, Direction.EAST).setValue(DoorBlock.HINGE, DoorHingeSide.RIGHT),
                    Blocks.SNOW.defaultBlockState().setValue(SnowLayerBlock.LAYERS, 1),
                    Blocks.SNOW.defaultBlockState().setValue(SnowLayerBlock.LAYERS, 4),
                    Blocks.MOSS_CARPET.defaultBlockState(),
                    Blocks.LILY_PAD.defaultBlockState(),
                    Blocks.BEDROCK.defaultBlockState(),
                    Blocks.ICE.defaultBlockState(),
                    Blocks.GLASS.defaultBlockState(),
                    Blocks.FARMLAND.defaultBlockState(),
                    Blocks.OAK_FENCE_GATE.defaultBlockState(),
                    Blocks.OAK_TRAPDOOR.defaultBlockState(),
                    Blocks.OAK_TRAPDOOR.defaultBlockState().setValue(TrapDoorBlock.OPEN, true),
                    Blocks.OAK_TRAPDOOR.defaultBlockState().setValue(TrapDoorBlock.HALF, net.minecraft.world.level.block.state.properties.Half.TOP),
                    Blocks.IRON_TRAPDOOR.defaultBlockState(),
                    Blocks.SCAFFOLDING.defaultBlockState(),
                    Blocks.BUBBLE_COLUMN.defaultBlockState().setValue(BubbleColumnBlock.DRAG_DOWN, false),
                    Blocks.BUBBLE_COLUMN.defaultBlockState().setValue(BubbleColumnBlock.DRAG_DOWN, true),
                    Blocks.TWISTING_VINES.defaultBlockState()
            };

            Random rng = new Random(20261208L);
            for (int trial = 0; trial < 150; trial++) {
                Baritone.settings().allowWalkOnMagmaBlocks.value = (trial & 1) != 0;
                Baritone.settings().assumeWalkOnWater.value = (trial % 5) == 0;

                InMemoryTestWorld world = new InMemoryTestWorld();
                int cx = (trial % 7) * 3;
                int cy = 64;
                int cz = (trial % 5) * 3;
                for (int dx = -4; dx <= 4; dx++) {
                    for (int dz = -4; dz <= 4; dz++) {
                        for (int dy = -6; dy <= 3; dy++) {
                            world.set(cx + dx, cy + dy, cz + dz, palette[rng.nextInt(palette.length)]);
                        }
                    }
                }
                CalculationContext ctx = world.createContext(
                        (trial % 3) != 0,
                        (trial % 2) == 0,
                        (trial % 4) != 0,
                        (trial % 6) == 0 ? 2 : 0,
                        (trial % 3) * 0.5f
                );
                assertExactEquivalence("fuzz-trial-" + trial, ctx, cx, cy, cz);
            }
        } finally {
            Baritone.settings().allowParkour.value = prevParkour;
            Baritone.settings().allowParkourPlace.value = prevParkourPlace;
            Baritone.settings().allowParkourAscend.value = prevParkourAscend;
            Baritone.settings().allowDiagonalParkour.value = prevDiagParkour;
            Baritone.settings().allowDescendingParkour.value = prevDescParkour;
            Baritone.settings().allowUnderwaterSwimming.value = prevSwim3D;
            Baritone.settings().allowCrawling.value = prevCrawl;
            Baritone.settings().allowWalkOnMagmaBlocks.value = prevMagma;
            Baritone.settings().assumeWalkOnWater.value = prevAssumeWater;
        }
    }
}
