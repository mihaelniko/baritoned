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
import baritone.api.pathing.goals.GoalBlock;
import baritone.api.pathing.movement.ActionCosts;
import baritone.api.pathing.movement.IMovement;
import baritone.api.utils.BetterBlockPos;
import baritone.api.utils.PathCalculationResult;
import baritone.pathing.movement.CalculationContext;
import baritone.pathing.movement.PlayerAttributesSnapshot;
import baritone.pathing.movement.movements.MovementCrawl;
import baritone.pathing.movement.movements.MovementParkour;
import baritone.pathing.movement.movements.MovementSwim;
import baritone.utils.pathing.Favoring;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import org.junit.BeforeClass;
import org.junit.Test;

import static org.junit.Assert.*;

public class UnitBSwimCrawlParkourTest {

    @BeforeClass
    public static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static PathCalculationResult plan(BetterBlockPos start, GoalBlock goal, CalculationContext ctx) {
        return new AStarPathFinder(start, start.x, start.y, start.z, goal, new Favoring(null, ctx), ctx).calculate(3000, 4000);
    }

    @Test
    public void underwater3DSwimmingDivesThroughOneBlockTunnelAndSurfaces() {
        boolean prevSwim3D = Baritone.settings().allowUnderwaterSwimming.value;
        boolean prevBreak = Baritone.settings().allowBreak.value;
        try {
            Baritone.settings().allowUnderwaterSwimming.value = true;
            Baritone.settings().allowBreak.value = false;

            InMemoryTestWorld world = new InMemoryTestWorld();
            BlockState stone = Blocks.STONE.defaultBlockState();
            BlockState water = Blocks.WATER.defaultBlockState();

            // Two water pools separated by a wall with a 1-block-tall submerged tunnel at y=60
            // Pool A at x=0..1, y=60..64; Pool B at x=5..6, y=60..64; stone floor at y=59
            world.fillBox(-1, 59, -1, 7, 66, 1, stone);
            // Carve Pool A (air above y=64, water y=60..64)
            world.fillBox(0, 60, 0, 1, 64, 0, water);
            world.fillBox(0, 65, 0, 1, 66, 0, Blocks.AIR.defaultBlockState());
            // Carve 1-block-tall underwater tunnel at y=60 from x=2..4 (stone at y=61 right above!)
            world.fillBox(2, 60, 0, 4, 60, 0, water);
            // Carve Pool B + exit ledge at (7, 65, 0)
            world.fillBox(5, 60, 0, 6, 64, 0, water);
            world.fillBox(5, 65, 0, 7, 66, 0, Blocks.AIR.defaultBlockState());
            world.set(7, 64, 0, stone);

            CalculationContext ctx = world.createContext(false, false, true, 0, 0f);
            PathCalculationResult res = plan(new BetterBlockPos(0, 64, 0), new GoalBlock(7, 65, 0), ctx);
            assertEquals(PathCalculationResult.Type.SUCCESS_TO_GOAL, res.getType());
            Path path = (Path) res.getPath().orElseThrow();
            assertFalse("Direct O(1) assembly must not fall back to runBackwards", path.usedRunBackwards());
            boolean hasSwimMove = path.movements().stream().anyMatch(m -> m instanceof MovementSwim);
            assertTrue("Path must use MovementSwim through the 1-block underwater tunnel", hasSwimMove);

            // Verify oxygen penalty lowers with Water Breathing / OXYGEN_BONUS
            CalculationContext noBreathCtx = world.createContext(PlayerAttributesSnapshot.DEFAULT);
            CalculationContext respCtx = world.createContext(PlayerAttributesSnapshot.builder().oxygenBonus(3.0).build());
            CalculationContext wbCtx = world.createContext(PlayerAttributesSnapshot.builder().hasWaterBreathing(true).build());
            double cDefault = MovementSwim.cost(noBreathCtx, 1, 60, 0, 2, 60, 0);
            double cResp = MovementSwim.cost(respCtx, 1, 60, 0, 2, 60, 0);
            double cWB = MovementSwim.cost(wbCtx, 1, 60, 0, 2, 60, 0);
            assertTrue("Respiration should reduce submerged depth cost", cResp < cDefault);
            assertTrue("Water Breathing should remove submerged depth cost", cWB < cResp);
        } finally {
            Baritone.settings().allowUnderwaterSwimming.value = prevSwim3D;
            Baritone.settings().allowBreak.value = prevBreak;
        }
    }

    @Test
    public void oneBlockCrawlingViaTrapdoorAndWaterEntryWorksAndRejectsDryOpenEntry() {
        boolean prevCrawl = Baritone.settings().allowCrawling.value;
        boolean prevTrap = Baritone.settings().allowTrapdoors.value;
        boolean prevBreak = Baritone.settings().allowBreak.value;
        try {
            Baritone.settings().allowCrawling.value = true;
            Baritone.settings().allowTrapdoors.value = true;
            Baritone.settings().allowBreak.value = false;

            InMemoryTestWorld world = new InMemoryTestWorld();
            BlockState stone = Blocks.STONE.defaultBlockState();
            BlockState openTrapdoor = Blocks.OAK_TRAPDOOR.defaultBlockState().setValue(TrapDoorBlock.OPEN, true);

            // Floor y=63 from x=0..6, solid ceiling y=65 from x=1..5 (1-block-tall tunnel at y=64!)
            world.fillFloor(0, 6, 63, 0, 0, stone);
            world.fillFloor(1, 5, 65, 0, 0, stone);

            // 1. Without a crawl initiator at x=0 (open 2-block dry air), cannot enter tunnel!
            CalculationContext dryCtx = world.createContext(false, false, true, 0, 0f);
            assertEquals(ActionCosts.COST_INF, MovementCrawl.cost(dryCtx, 0, 64, 0, 1, 0), 1e-6);

            // 2. With a hand-openable trapdoor at (0, 65, 0), Baritone flips it closed and crawls all the way to (6, 64, 0)!
            world.set(0, 65, 0, openTrapdoor);
            CalculationContext trapCtx = world.createContext(false, false, true, 0, 0f);
            PathCalculationResult trapRes = plan(new BetterBlockPos(0, 64, 0), new GoalBlock(6, 64, 0), trapCtx);
            assertEquals(PathCalculationResult.Type.SUCCESS_TO_GOAL, trapRes.getType());
            Path trapPath = (Path) trapRes.getPath().orElseThrow();
            assertFalse(trapPath.usedRunBackwards());
            assertTrue("Path should contain MovementCrawl steps",
                    trapPath.movements().stream().anyMatch(m -> m instanceof MovementCrawl));

            // 3. Water-to-crawl entry: replace trapdoor with water at (0, 64, 0)
            world.set(0, 65, 0, Blocks.AIR.defaultBlockState());
            world.set(0, 64, 0, Blocks.WATER.defaultBlockState());
            CalculationContext waterCtx = world.createContext(false, false, true, 0, 0f);
            PathCalculationResult waterRes = plan(new BetterBlockPos(0, 64, 0), new GoalBlock(6, 64, 0), waterCtx);
            assertEquals(PathCalculationResult.Type.SUCCESS_TO_GOAL, waterRes.getType());
            assertFalse(((Path) waterRes.getPath().orElseThrow()).usedRunBackwards());
        } finally {
            Baritone.settings().allowCrawling.value = prevCrawl;
            Baritone.settings().allowTrapdoors.value = prevTrap;
            Baritone.settings().allowBreak.value = prevBreak;
        }
    }

    @Test
    public void descendingAndDiagonalParkourCrossGapsAndVerifyValidPositions() {
        boolean prevParkour = Baritone.settings().allowParkour.value;
        boolean prevDiag = Baritone.settings().allowDiagonalParkour.value;
        boolean prevDesc = Baritone.settings().allowDescendingParkour.value;
        boolean prevAscend = Baritone.settings().allowParkourAscend.value;
        boolean prevPlace = Baritone.settings().allowPlace.value;
        try {
            Baritone.settings().allowParkour.value = true;
            Baritone.settings().allowDiagonalParkour.value = true;
            Baritone.settings().allowDescendingParkour.value = true;
            Baritone.settings().allowParkourAscend.value = true;
            Baritone.settings().allowPlace.value = false;

            InMemoryTestWorld world = new InMemoryTestWorld();
            BlockState stone = Blocks.STONE.defaultBlockState();

            // 1. Cardinal descending parkour: start (0, 64, 0), 5-block jump dropping 2 blocks to (5, 62, 0)
            world.set(0, 63, 0, stone);
            world.set(5, 61, 0, stone);

            CalculationContext ctx = world.createContext(false, false, true, 0, 0f);
            PathCalculationResult descRes = plan(new BetterBlockPos(0, 64, 0), new GoalBlock(5, 62, 0), ctx);
            assertEquals(PathCalculationResult.Type.SUCCESS_TO_GOAL, descRes.getType());
            Path descPath = (Path) descRes.getPath().orElseThrow();
            assertFalse(descPath.usedRunBackwards());
            assertEquals(1, descPath.movements().size());
            IMovement descMove = descPath.movements().get(0);
            assertTrue(descMove instanceof MovementParkour);
            // Mid-air cells must be inside validPositions so PathExecutor does not cancel mid-flight
            assertTrue(((MovementParkour) descMove).getValidPositions().contains(new BetterBlockPos(3, 63, 0)));

            // 2. Diagonal flat parkour: start (10, 64, 10) -> (12, 64, 12)
            world.set(10, 63, 10, stone);
            world.set(12, 63, 12, stone);
            CalculationContext diagCtx = world.createContext(false, false, true, 0, 0f);
            PathCalculationResult diagRes = plan(new BetterBlockPos(10, 64, 10), new GoalBlock(12, 64, 12), diagCtx);
            assertEquals(PathCalculationResult.Type.SUCCESS_TO_GOAL, diagRes.getType());
            Path diagPath = (Path) diagRes.getPath().orElseThrow();
            assertFalse(diagPath.usedRunBackwards());
            assertEquals(1, diagPath.movements().size());
            assertTrue(diagPath.movements().get(0) instanceof MovementParkour);

            // Blocking a launch corner shoulder at (11, 64, 10) must reject diagonal parkour
            world.set(11, 64, 10, stone);
            CalculationContext blockedCtx = world.createContext(false, false, true, 0, 0f);
            PathCalculationResult blockedRes = plan(new BetterBlockPos(10, 64, 10), new GoalBlock(12, 64, 12), blockedCtx);
            assertNotEquals(PathCalculationResult.Type.SUCCESS_TO_GOAL, blockedRes.getType());

            // 3. Diagonal descending parkour (3, -2, 3): start (20, 64, 20) -> (23, 62, 23)
            world.set(20, 63, 20, stone);
            world.set(23, 61, 23, stone);
            CalculationContext diagDescCtx = world.createContext(false, false, true, 0, 0f);
            PathCalculationResult diagDescRes = plan(new BetterBlockPos(20, 64, 20), new GoalBlock(23, 62, 23), diagDescCtx);
            assertEquals(PathCalculationResult.Type.SUCCESS_TO_GOAL, diagDescRes.getType());
            IPath diagDescPath = diagDescRes.getPath().orElseThrow();
            assertFalse(((Path) diagDescPath).usedRunBackwards());
            assertTrue(diagDescPath.movements().get(0) instanceof MovementParkour);
        } finally {
            Baritone.settings().allowParkour.value = prevParkour;
            Baritone.settings().allowDiagonalParkour.value = prevDiag;
            Baritone.settings().allowDescendingParkour.value = prevDesc;
            Baritone.settings().allowParkourAscend.value = prevAscend;
            Baritone.settings().allowPlace.value = prevPlace;
        }
    }
}
