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
import baritone.api.pathing.movement.IMovement;
import baritone.api.utils.BetterBlockPos;
import baritone.api.utils.PathCalculationResult;
import baritone.pathing.movement.CalculationContext;
import baritone.utils.pathing.Favoring;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.*;

public class AraStarAndTurnPenaltyTest {

    @BeforeClass
    public static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static InMemoryTestWorld flatWorld(int radius) {
        InMemoryTestWorld world = new InMemoryTestWorld();
        world.fillFloor(-radius, radius, 63, -radius, radius, Blocks.STONE.defaultBlockState());
        return world;
    }

    @Test
    public void araStarExpandsFewerNodesInitiallyAndConvergesToOptimal() {
        boolean prevAra = Baritone.settings().useAraStar.value;
        double prevW0 = Baritone.settings().araInitialWeight.value;
        double prevTurn = Baritone.settings().turnPenalty.value;
        boolean prevParkour = Baritone.settings().allowParkour.value;
        boolean prevBreak = Baritone.settings().allowBreak.value;
        try {
            Baritone.settings().turnPenalty.value = 0.0;
            Baritone.settings().allowParkour.value = false;
            Baritone.settings().allowBreak.value = true;

            // Construct a deep U-shaped obsidian/stone barrier forcing exploration around or mining through:
            // Thick mining wall right ahead (x = 12..15, z = -14..14) with a clear open bypass around z = 16
            InMemoryTestWorld world = flatWorld(40);
            BlockState obsidian = Blocks.OBSIDIAN.defaultBlockState();
            BlockState bedrock = Blocks.BEDROCK.defaultBlockState();
            // Bedrock U-pocket around start at x=0, z=0 with arms extending back to x=-8 and front wall at x=12 (z=-12..12)
            // plus a thin stone wall across the shortcut at z=14 and open bypass at z=18
            for (int z = -12; z <= 12; z++) {
                world.set(12, 64, z, obsidian);
                world.set(12, 65, z, obsidian);
                world.set(12, 66, z, bedrock);
            }
            for (int x = -6; x <= 12; x++) {
                world.set(x, 64, -12, bedrock);
                world.set(x, 65, -12, bedrock);
                world.set(x, 66, -12, bedrock);
                world.set(x, 64, 12, bedrock);
                world.set(x, 65, 12, bedrock);
                world.set(x, 66, 12, bedrock);
            }
            // Add high-cost soul sand floor on the north side to create an interesting non-trivial heuristic gap
            world.fillFloor(-30, 30, 63, -30, -13, Blocks.SOUL_SAND.defaultBlockState());

            BetterBlockPos start = new BetterBlockPos(0, 64, 0);
            Goal goal = new GoalBlock(24, 64, 0);

            // 1. Unweighted A* baseline (w = 1.0)
            Baritone.settings().useAraStar.value = false;
            CalculationContext ctxBase = world.createContext(false, false, true, 0, 0f);
            AStarPathFinder baseFinder = new AStarPathFinder(start, 0, 64, 0, goal, new Favoring(null, ctxBase), ctxBase);
            PathCalculationResult baseRes = baseFinder.calculate(5000L, 5000L);
            assertEquals(PathCalculationResult.Type.SUCCESS_TO_GOAL, baseRes.getType());
            IPath basePath = baseRes.getPath().orElseThrow();
            basePath.sanityCheck();
            double optimalCost = baseFinder.finalIncumbentCost;

            // 2. ARA* with refinement time: initial pass expands significantly fewer nodes and refines to optimal
            Baritone.settings().useAraStar.value = true;
            Baritone.settings().araInitialWeight.value = 1.75;
            CalculationContext ctxAra = world.createContext(false, false, true, 0, 0f);
            AStarPathFinder araFinder = new AStarPathFinder(start, 0, 64, 0, goal, new Favoring(null, ctxAra), ctxAra);
            PathCalculationResult araRes = araFinder.calculate(5000L, 5000L);
            assertEquals(PathCalculationResult.Type.SUCCESS_TO_GOAL, araRes.getType());
            IPath araPath = araRes.getPath().orElseThrow();
            araPath.sanityCheck();

            assertTrue("Expected ARA* initial pass (" + araFinder.firstGoalNodesConsidered + ") < unweighted A* (" + baseFinder.numNodesConsidered + ")",
                    araFinder.firstGoalNodesConsidered < baseFinder.numNodesConsidered);
            assertEquals("Expected ARA* to converge to w=1.0", 1.0, araFinder.lastPassWeight, 1e-9);
            assertEquals("Expected ARA* refined cost to match optimal cost", optimalCost, araFinder.finalIncumbentCost, 0.05);
        } finally {
            Baritone.settings().useAraStar.value = prevAra;
            Baritone.settings().araInitialWeight.value = prevW0;
            Baritone.settings().turnPenalty.value = prevTurn;
            Baritone.settings().allowParkour.value = prevParkour;
            Baritone.settings().allowBreak.value = prevBreak;
        }
    }

    @Test
    public void tightTimeoutReturnsValidSnapshottedIncumbentWithoutCorruption() {
        boolean prevAra = Baritone.settings().useAraStar.value;
        double prevW0 = Baritone.settings().araInitialWeight.value;
        boolean prevBreak = Baritone.settings().allowBreak.value;
        try {
            Baritone.settings().useAraStar.value = true;
            Baritone.settings().araInitialWeight.value = 2.0;
            Baritone.settings().allowBreak.value = false;

            InMemoryTestWorld world = flatWorld(35);
            BlockState bedrock = Blocks.BEDROCK.defaultBlockState();
            for (int z = -10; z <= 10; z++) {
                world.set(10, 64, z, bedrock);
                world.set(10, 65, z, bedrock);
                world.set(10, 66, z, bedrock);
            }

            BetterBlockPos start = new BetterBlockPos(0, 64, 0);
            Goal goal = new GoalBlock(25, 64, 0);

            // First measure how many nodes pass 0 needs to reach the goal
            CalculationContext probeCtx = world.createContext(false, false, true, 0, 0f);
            AStarPathFinder probe = new AStarPathFinder(start, 0, 64, 0, goal, new Favoring(null, probeCtx), probeCtx);
            assertEquals(PathCalculationResult.Type.SUCCESS_TO_GOAL, probe.calculate(5000L, 5000L).getType());
            int firstPassNodes = probe.firstGoalNodesConsidered;
            assertTrue(firstPassNodes > 0);

            // Cut off refinement mid-pass via tight maxNodes budget (firstPassNodes + 15) so refinement rewires nodes
            // and aborts mid-pass; the returned path MUST be the intact snapshotted incumbent!
            CalculationContext ctx = world.createContext(false, false, true, 0, 0f);
            AStarPathFinder finder = new AStarPathFinder(start, 0, 64, 0, goal, new Favoring(null, ctx), ctx, firstPassNodes + 15);
            PathCalculationResult res = finder.calculate(5000L, 5000L);
            assertEquals(PathCalculationResult.Type.SUCCESS_TO_GOAL, res.getType());
            IPath path = res.getPath().orElseThrow();
            path.sanityCheck();
            assertEquals(start, path.getSrc());
            assertTrue(goal.isInGoal(path.getDest()));
        } finally {
            Baritone.settings().useAraStar.value = prevAra;
            Baritone.settings().araInitialWeight.value = prevW0;
            Baritone.settings().allowBreak.value = prevBreak;
        }
    }

    @Test
    public void goalInvertedAndGoalRunAwayBypassAraInflation() {
        boolean prevAra = Baritone.settings().useAraStar.value;
        double prevW0 = Baritone.settings().araInitialWeight.value;
        try {
            Baritone.settings().useAraStar.value = true;
            Baritone.settings().araInitialWeight.value = 1.75;

            InMemoryTestWorld world = flatWorld(25);
            BetterBlockPos start = new BetterBlockPos(0, 64, 0);

            // GoalInverted: always uses w = 1.0
            CalculationContext ctxInv = world.createContext(false, false, true, 0, 0f);
            AStarPathFinder invFinder = new AStarPathFinder(start, 0, 64, 0, new GoalInverted(new GoalBlock(0, 64, 0)), new Favoring(null, ctxInv), ctxInv, 300);
            invFinder.calculate(200L, 200L);
            assertEquals("GoalInverted must bypass ARA* inflation", 1.0, invFinder.lastPassWeight, 1e-9);

            // GoalRunAway: always uses w = 1.0
            CalculationContext ctxRun = world.createContext(false, false, true, 0, 0f);
            AStarPathFinder runFinder = new AStarPathFinder(start, 0, 64, 0, new GoalRunAway(10, new BlockPos(0, 64, 0)), new Favoring(null, ctxRun), ctxRun);
            PathCalculationResult runRes = runFinder.calculate(1000L, 1000L);
            assertEquals(PathCalculationResult.Type.SUCCESS_TO_GOAL, runRes.getType());
            assertEquals("GoalRunAway must bypass ARA* inflation", 1.0, runFinder.lastPassWeight, 1e-9);
            runRes.getPath().orElseThrow().sanityCheck();
        } finally {
            Baritone.settings().useAraStar.value = prevAra;
            Baritone.settings().araInitialWeight.value = prevW0;
        }
    }

    @Test
    public void turnPenaltyPrefersStraightLPathOverEqualCostZigZag() {
        boolean prevAra = Baritone.settings().useAraStar.value;
        double prevTurn = Baritone.settings().turnPenalty.value;
        boolean prevBreak = Baritone.settings().allowBreak.value;
        boolean prevParkour = Baritone.settings().allowParkour.value;
        try {
            Baritone.settings().useAraStar.value = false;
            Baritone.settings().turnPenalty.value = 0.2;
            Baritone.settings().allowBreak.value = false;
            Baritone.settings().allowParkour.value = false;

            // Construct two equal-length strictly cardinal routes from (0,64,0) to (10,64,10) with NO shared diagonal corners:
            //   Route A (L-shaped, 20 steps, 1 turn): (0,0) -> (10,0) -> (10,10)
            //   Route B (staircase zig-zag, 20 steps, 11 turns):
            //     (0,0)->(0,2)->(2,2)->(2,4)->(4,4)->(4,6)->(6,6)->(6,8)->(8,8)->(8,10)->(10,10)
            // Because consecutive turns are 2 blocks apart and surrounded by bedrock, every diagonal is blocked!
            InMemoryTestWorld world = new InMemoryTestWorld();
            BlockState stone = Blocks.STONE.defaultBlockState();
            BlockState bedrock = Blocks.BEDROCK.defaultBlockState();
            world.fillFloor(-2, 12, 63, -2, 12, stone);
            world.fillBox(-2, 64, -2, 12, 66, 12, bedrock);

            // Carve Route A (L-shaped: 1 turn at (10, 0))
            for (int x = 0; x <= 10; x++) {
                world.set(x, 64, 0, Blocks.AIR.defaultBlockState());
                world.set(x, 65, 0, Blocks.AIR.defaultBlockState());
            }
            for (int z = 0; z <= 10; z++) {
                world.set(10, 64, z, Blocks.AIR.defaultBlockState());
                world.set(10, 65, z, Blocks.AIR.defaultBlockState());
            }

            // Carve Route B (2-step staircase zig-zag: exact same 20 cardinal steps, zero diagonals possible)
            int bx = 0, bz = 0;
            for (int seg = 0; seg < 5; seg++) {
                for (int s = 0; s < 2; s++) {
                    bz++;
                    world.set(bx, 64, bz, Blocks.AIR.defaultBlockState());
                    world.set(bx, 65, bz, Blocks.AIR.defaultBlockState());
                }
                for (int s = 0; s < 2; s++) {
                    bx++;
                    world.set(bx, 64, bz, Blocks.AIR.defaultBlockState());
                    world.set(bx, 65, bz, Blocks.AIR.defaultBlockState());
                }
            }

            BetterBlockPos start = new BetterBlockPos(0, 64, 0);
            Goal goal = new GoalBlock(10, 64, 10);
            CalculationContext ctx = world.createContext(false, false, true, 0, 0f);
            AStarPathFinder finder = new AStarPathFinder(start, 0, 64, 0, goal, new Favoring(null, ctx), ctx);
            PathCalculationResult res = finder.calculate(5000L, 5000L);
            assertEquals(PathCalculationResult.Type.SUCCESS_TO_GOAL, res.getType());

            IPath path = res.getPath().orElseThrow();
            path.sanityCheck();
            List<BetterBlockPos> positions = path.positions();

            // Count heading changes along the path
            int turns = 0;
            for (int i = 2; i < positions.size(); i++) {
                int dx1 = positions.get(i - 1).x - positions.get(i - 2).x;
                int dz1 = positions.get(i - 1).z - positions.get(i - 2).z;
                int dx2 = positions.get(i).x - positions.get(i - 1).x;
                int dz2 = positions.get(i).z - positions.get(i - 1).z;
                if (dx1 != dx2 || dz1 != dz2) {
                    turns++;
                }
            }
            assertEquals("Expected L-shaped path with exactly 1 turn, got " + turns + " turns: " + positions, 1, turns);
            assertTrue("Expected path to go through L-corner (10,64,0)", positions.contains(new BetterBlockPos(10, 64, 0)));
        } finally {
            Baritone.settings().useAraStar.value = prevAra;
            Baritone.settings().turnPenalty.value = prevTurn;
            Baritone.settings().allowBreak.value = prevBreak;
            Baritone.settings().allowParkour.value = prevParkour;
        }
    }

    @Test
    public void pathAssembledViaMoveOrdPassesSanityCheckWithoutRunBackwards() {
        boolean prevAra = Baritone.settings().useAraStar.value;
        boolean prevParkour = Baritone.settings().allowParkour.value;
        try {
            Baritone.settings().useAraStar.value = true;
            Baritone.settings().allowParkour.value = true;

            // Terrain exercising traverse, diagonal, ascend, descend, and parkour
            InMemoryTestWorld world = flatWorld(20);
            BlockState stone = Blocks.STONE.defaultBlockState();
            // Step up at x=3..5, gap for parkour at x=7..8, drop down at x=12
            for (int x = 3; x <= 6; x++) {
                for (int z = -2; z <= 2; z++) {
                    world.set(x, 64, z, stone);
                }
            }
            // Clear floor at x=7..8 to force parkour or bridge
            for (int x = 7; x <= 8; x++) {
                for (int z = -5; z <= 5; z++) {
                    world.set(x, 63, z, Blocks.AIR.defaultBlockState());
                }
            }

            BetterBlockPos start = new BetterBlockPos(0, 64, 0);
            Goal goal = new GoalBlock(14, 64, 2);
            CalculationContext ctx = world.createContext(true, true, true, 0, 0f);
            AStarPathFinder finder = new AStarPathFinder(start, 0, 64, 0, goal, new Favoring(null, ctx), ctx);
            PathCalculationResult res = finder.calculate(3000L, 3000L);
            assertEquals(PathCalculationResult.Type.SUCCESS_TO_GOAL, res.getType());

            IPath ipath = res.getPath().orElseThrow();
            ipath.sanityCheck();
            assertTrue("Expected direct Path instance", ipath instanceof Path);
            Path directPath = (Path) ipath;
            assertFalse("Path.assembleMovements() must assemble directly via moveOrd without falling back to runBackwards()",
                    directPath.usedRunBackwards());
            assertEquals(directPath.positions().size() - 1, directPath.movements().size());
            for (IMovement m : directPath.movements()) {
                assertTrue("Movement cost should be finite and positive", m.getCost() > 0 && m.getCost() < 1_000_000);
            }
        } finally {
            Baritone.settings().useAraStar.value = prevAra;
            Baritone.settings().allowParkour.value = prevParkour;
        }
    }
}
