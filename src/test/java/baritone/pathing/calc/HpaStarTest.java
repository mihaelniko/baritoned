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
import baritone.api.pathing.calc.IPath;
import baritone.api.pathing.goals.Goal;
import baritone.api.pathing.goals.GoalBlock;
import baritone.api.pathing.goals.GoalInverted;
import baritone.api.pathing.goals.GoalRunAway;
import baritone.api.pathing.goals.GoalXZ;
import baritone.api.utils.BetterBlockPos;
import baritone.api.utils.PathCalculationResult;
import baritone.pathing.calc.hpa.ChunkColumnAccess;
import baritone.pathing.calc.hpa.ChunkPortal;
import baritone.pathing.calc.hpa.ChunkPortalData;
import baritone.pathing.calc.hpa.ChunkPortalExtractor;
import baritone.pathing.calc.hpa.HpaGraph;
import baritone.pathing.calc.hpa.HpaGuidance;
import baritone.pathing.calc.hpa.HpaPlanner;
import baritone.pathing.movement.CalculationContext;
import baritone.utils.BlockStateInterface;
import baritone.utils.pathing.Favoring;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.junit.BeforeClass;
import org.junit.Test;

import static org.junit.Assert.*;

public class HpaStarTest {

    @BeforeClass
    public static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    public void portalExtractionConnectivityAndGraphInvalidation() {
        InMemoryTestWorld world = new InMemoryTestWorld();
        BlockState stone = Blocks.STONE.defaultBlockState();
        BlockState bedrock = Blocks.BEDROCK.defaultBlockState();

        // Single chunk (0, 0): floor at y=63, split completely across z=8 by a 3-high bedrock wall
        world.fillFloor(0, 15, 63, 0, 15, stone);
        world.fillBox(0, 64, 8, 15, 66, 8, bedrock);

        BlockStateInterface bsi = world.toBsi();
        ChunkColumnAccess.Provider provider = ChunkColumnAccess.fromBlockStateInterface(bsi, null);
        HpaGraph graph = new HpaGraph();

        ChunkPortalData data = graph.getOrBuild(0, 0, provider);
        assertNotNull(data);
        assertTrue("Expected portals on N and S borders", data.portalCount() >= 2);
        assertEquals(1, graph.cachedChunkCount());

        int northIdx = data.sideStart(ChunkPortal.SIDE_NORTH);
        int southIdx = data.sideStart(ChunkPortal.SIDE_SOUTH);
        assertTrue(northIdx < data.sideEnd(ChunkPortal.SIDE_NORTH));
        assertTrue(southIdx < data.sideEnd(ChunkPortal.SIDE_SOUTH));
        assertTrue("North and South halves must be disconnected by wall",
                Float.isInfinite(data.intraCost(northIdx, southIdx)));

        // Knock a doorway through the wall at x=7, invalidate chunk, and re-extract
        world.set(7, 64, 8, Blocks.AIR.defaultBlockState());
        world.set(7, 65, 8, Blocks.AIR.defaultBlockState());
        graph.invalidateChunk(0, 0);
        assertNull(graph.getIfPresent(0, 0));

        ChunkPortalData updated = graph.getOrBuild(0, 0, provider);
        assertNotNull(updated);
        int n2 = updated.sideStart(ChunkPortal.SIDE_NORTH);
        int s2 = updated.sideStart(ChunkPortal.SIDE_SOUTH);
        assertTrue("After opening doorway, North and South portals must be connected",
                Float.isFinite(updated.intraCost(n2, s2)));
    }

    private static ChunkColumnAccess.Provider fastTestProvider(InMemoryTestWorld world, BlockStateInterface bsi, int minCx, int maxCx, int minCz, int maxCz) {
        return (cx, cz) -> {
            if (cx < minCx || cx > maxCx || cz < minCz || cz > maxCz) {
                return null;
            }
            int minAdjY = world.getMinPopulatedY() - InMemoryTestWorld.MIN_Y;
            int maxAdjY = world.getMaxPopulatedY() - InMemoryTestWorld.MIN_Y;
            return new ChunkColumnAccess() {
                @Override
                public int chunkX() { return cx; }
                @Override
                public int chunkZ() { return cz; }
                @Override
                public int minY() { return InMemoryTestWorld.MIN_Y; }
                @Override
                public int height() { return InMemoryTestWorld.HEIGHT; }
                @Override
                public boolean isSectionEmpty(int sectionIdx) {
                    int secMin = sectionIdx << 4;
                    int secMax = secMin + 15;
                    return secMax < minAdjY || secMin > maxAdjY;
                }
                @Override
                public int blockType4(int lx, int adjY, int lz) {
                    if (adjY < minAdjY || adjY > maxAdjY) {
                        return baritone.utils.pathing.PathingBlockType4.AIR.code;
                    }
                    return baritone.utils.pathing.PathingBlockType4.classifyStatic(
                            bsi.get0((cx << 4) | lx, InMemoryTestWorld.MIN_Y + adjY, (cz << 4) | lz)
                    );
                }
                @Override
                public int columnTopAdjY(int lx, int lz) {
                    int wx = (cx << 4) | lx;
                    int wz = (cz << 4) | lz;
                    for (int y = maxAdjY; y >= minAdjY; y--) {
                        if (!bsi.get0(wx, InMemoryTestWorld.MIN_Y + y, wz).isAir()) {
                            return y;
                        }
                    }
                    return -1;
                }
            };
        };
    }

    @Test
    public void hpaPlannerRoutesAroundGiantBarrierAndAcceleratesAraStar() {
        boolean prevAra = Baritone.settings().useAraStar.value;
        double prevW0 = Baritone.settings().araInitialWeight.value;
        double prevTurn = Baritone.settings().turnPenalty.value;
        boolean prevParkour = Baritone.settings().allowParkour.value;
        boolean prevBreak = Baritone.settings().allowBreak.value;
        boolean prevPlace = Baritone.settings().allowPlace.value;
        try {
            Baritone.settings().useAraStar.value = true;
            Baritone.settings().araInitialWeight.value = 1.75;
            Baritone.settings().turnPenalty.value = 0.0;
            Baritone.settings().allowParkour.value = false;
            Baritone.settings().allowBreak.value = false;
            Baritone.settings().allowPlace.value = false;

            // 8x8 chunk world (x in [0..127], z in [0..127])
            InMemoryTestWorld world = new InMemoryTestWorld();
            BlockState stone = Blocks.STONE.defaultBlockState();
            BlockState bedrock = Blocks.BEDROCK.defaultBlockState();
            world.fillFloor(0, 127, 63, 0, 127, stone);

            // Outer boundary walls so A* stays inside the 8x8 chunk arena
            world.fillBox(0, 64, 0, 127, 66, 0, bedrock);
            world.fillBox(0, 64, 127, 127, 66, 127, bedrock);
            world.fillBox(0, 64, 0, 0, 66, 127, bedrock);
            world.fillBox(127, 64, 0, 127, 66, 127, bedrock);

            // Deep bedrock canyon wall at x=56 from z=1 to z=105 with a single 4-block pass at z=106..109,
            // plus a U-pocket arm trapping direct straight-line A* heading east from (10, 64, 40) to (100, 64, 40)
            world.fillBox(56, 64, 1, 56, 66, 105, bedrock);
            world.fillBox(56, 64, 110, 56, 66, 126, bedrock);
            world.fillBox(16, 64, 12, 56, 66, 12, bedrock);
            world.fillBox(16, 64, 68, 56, 66, 68, bedrock);

            BlockStateInterface bsi = world.toBsi();
            ChunkColumnAccess.Provider boundedProvider = fastTestProvider(world, bsi, 0, 7, 0, 7);
            HpaGraph graph = new HpaGraph();

            BetterBlockPos start = new BetterBlockPos(24, 64, 40);
            Goal goal = new GoalBlock(96, 64, 40);

            HpaGuidance guidance = HpaPlanner.planForGoal(graph, boundedProvider, start.x, start.y, start.z, goal, 64);
            assertNotNull("HPA* must find a macro corridor around the wall", guidance);
            assertTrue("HPA* must reach goal chunk", guidance.reachedGoal());
            assertTrue("HPA* corridor must pass through the south gap chunks (z >= 96)",
                    guidance.getPortals().stream().anyMatch(p -> p.z >= 96));

            // 1. Unguided ARA*
            CalculationContext ctxNoHpa = world.createContext(false, false, false, 0, 0f);
            AStarPathFinder unguided = new AStarPathFinder(start, start.x, start.y, start.z, goal, new Favoring(null, ctxNoHpa), ctxNoHpa, Integer.MAX_VALUE, null);
            PathCalculationResult resUnguided = unguided.calculate(5000L, 5000L);
            assertEquals(PathCalculationResult.Type.SUCCESS_TO_GOAL, resUnguided.getType());
            resUnguided.getPath().orElseThrow().sanityCheck();

            // 2. HPA*-guided ARA*
            CalculationContext ctxHpa = world.createContext(false, false, false, 0, 0f);
            AStarPathFinder guided = new AStarPathFinder(start, start.x, start.y, start.z, goal, new Favoring(null, ctxHpa), ctxHpa, Integer.MAX_VALUE, guidance);
            PathCalculationResult resGuided = guided.calculate(5000L, 5000L);
            assertEquals(PathCalculationResult.Type.SUCCESS_TO_GOAL, resGuided.getType());
            IPath guidedPath = resGuided.getPath().orElseThrow();
            guidedPath.sanityCheck();

            assertTrue("Expected HPA*-guided initial pass (" + guided.firstGoalNodesConsidered + ") < unguided initial pass (" + unguided.firstGoalNodesConsidered + ")",
                    guided.firstGoalNodesConsidered < unguided.firstGoalNodesConsidered);
            assertEquals("Expected HPA*-guided ARA* to converge to optimal cost at w=1.0",
                    unguided.finalIncumbentCost, guided.finalIncumbentCost, 0.25);
        } finally {
            Baritone.settings().useAraStar.value = prevAra;
            Baritone.settings().araInitialWeight.value = prevW0;
            Baritone.settings().turnPenalty.value = prevTurn;
            Baritone.settings().allowParkour.value = prevParkour;
            Baritone.settings().allowBreak.value = prevBreak;
            Baritone.settings().allowPlace.value = prevPlace;
        }
    }

    @Test
    public void hpaPlannerHandlesUnsupportedCloseDisconnectedAndFrontierCases() {
        InMemoryTestWorld world = new InMemoryTestWorld();
        BlockState stone = Blocks.STONE.defaultBlockState();
        BlockState bedrock = Blocks.BEDROCK.defaultBlockState();

        // Cached strip cx = 0..4, cz = 0..1
        world.fillFloor(0, 79, 63, 0, 31, stone);
        BlockStateInterface bsi = world.toBsi();
        ChunkColumnAccess.Provider stripProvider = fastTestProvider(world, bsi, 0, 4, 0, 1);
        HpaGraph graph = new HpaGraph();

        // 1. Too close (< minHorizontalDistance)
        assertNull(HpaPlanner.planForGoal(graph, stripProvider, 8, 64, 8, new GoalBlock(30, 64, 8), 64));

        // 2. Inverted / RunAway goals are ignored
        assertNull(HpaPlanner.planForGoal(graph, stripProvider, 8, 64, 8, new GoalInverted(new GoalBlock(200, 64, 8)), 64));
        assertNull(HpaPlanner.planForGoal(graph, stripProvider, 8, 64, 8, new GoalRunAway(100, new BetterBlockPos(8, 64, 8)), 64));

        // 3. Frontier fallback toward uncached distant goal at x=300
        HpaGuidance frontier = HpaPlanner.planForGoal(graph, stripProvider, 8, 64, 8, new GoalXZ(300, 8), 64);
        assertNotNull("Expected frontier guidance across cached strip toward uncached goal", frontier);
        assertFalse(frontier.reachedGoal());
        assertTrue("Frontier should advance east across cached chunks",
                frontier.getPortals().get(frontier.getPortals().size() - 1).x >= 60);

        // 4. Completely boxed-in start chunk yields null cleanly
        world.fillBox(0, 64, 0, 15, 66, 0, bedrock);
        world.fillBox(0, 64, 15, 15, 66, 15, bedrock);
        world.fillBox(0, 64, 0, 0, 66, 15, bedrock);
        world.fillBox(15, 64, 0, 15, 66, 15, bedrock);
        graph.invalidateChunk(0, 0);
        assertNull(HpaPlanner.planForGoal(graph, stripProvider, 8, 64, 8, new GoalXZ(300, 8), 64));
    }
}
