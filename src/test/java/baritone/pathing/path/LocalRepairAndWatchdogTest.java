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

package baritone.pathing.path;

import baritone.Baritone;
import baritone.api.pathing.calc.IPath;
import baritone.api.pathing.goals.Goal;
import baritone.api.pathing.goals.GoalBlock;
import baritone.api.pathing.movement.IMovement;
import baritone.api.pathing.movement.MovementStatus;
import baritone.api.utils.BetterBlockPos;
import baritone.pathing.movement.CalculationContext;
import baritone.pathing.movement.Movement;
import baritone.pathing.movement.movements.MovementTraverse;
import baritone.utils.BlockStateInterface;
import baritone.utils.pathing.BetterWorldBorder;
import baritone.utils.pathing.PathBase;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.phys.Vec3;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

import static org.junit.Assert.*;

public class LocalRepairAndWatchdogTest {

    @BeforeClass
    public static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static final class SimplePath extends PathBase {
        private final List<BetterBlockPos> positions;
        private final List<IMovement> movements;
        private final Goal goal;
        private final int numNodes;

        SimplePath(List<BetterBlockPos> positions, Goal goal, int numNodes) {
            this.positions = List.copyOf(positions);
            List<IMovement> moves = new ArrayList<>(Math.max(0, positions.size() - 1));
            for (int i = 0; i < positions.size() - 1; i++) {
                moves.add(new MovementTraverse(null, positions.get(i), positions.get(i + 1)));
            }
            this.movements = Collections.unmodifiableList(moves);
            this.goal = goal;
            this.numNodes = numNodes;
            sanityCheck();
        }

        @Override
        public List<IMovement> movements() {
            return movements;
        }

        @Override
        public List<BetterBlockPos> positions() {
            return positions;
        }

        @Override
        public Goal getGoal() {
            return goal;
        }

        @Override
        public int getNumNodesConsidered() {
            return numNodes;
        }
    }

    private static IPath straightPath(int len, Goal goal) {
        List<BetterBlockPos> pts = new ArrayList<>(len);
        for (int i = 0; i < len; i++) {
            pts.add(new BetterBlockPos(i, 64, 0));
        }
        return new SimplePath(pts, goal, len * 3);
    }

    @Test
    public void localRejoinGoalMatchesExactWindowAndIndices() {
        Goal destGoal = new GoalBlock(25, 64, 0);
        IPath path = straightPath(26, destGoal);

        LocalRejoinGoal rejoin = new LocalRejoinGoal(path, 5, 20);
        assertEquals(16, rejoin.targetCount());

        for (int i = 0; i < path.length(); i++) {
            BetterBlockPos p = path.positions().get(i);
            boolean expectedIn = i >= 5 && i <= 20;
            assertEquals("Index " + i, expectedIn, rejoin.isInGoal(p.x, p.y, p.z));
            assertEquals("Rejoin index " + i, expectedIn ? i : -1, rejoin.getRejoinIndex(p));
        }
        assertFalse(rejoin.isInGoal(10, 65, 0));
        assertFalse(rejoin.isInGoal(10, 64, 1));
        assertEquals(-1, rejoin.getRejoinIndex(new BetterBlockPos(10, 64, 1)));
        assertEquals(0.0, rejoin.heuristic(12, 64, 0), 1e-9);
        assertEquals(GoalBlock.calculate(2, 0, 0), rejoin.heuristic(3, 64, 0), 1e-9);
    }

    @Test
    public void splicedPathSpliceRepairPreservesPrefixRepairSuffixAndGoal() {
        Goal originalGoal = new GoalBlock(12, 64, 0);
        IPath original = straightPath(13, originalGoal);

        // Detour from index 3 (3,64,0) around obstacle at (4,64,0)/(5,64,0) to rejoin at index 7 (7,64,0)
        List<BetterBlockPos> detourPositions = List.of(
                new BetterBlockPos(3, 64, 0),
                new BetterBlockPos(3, 64, 1),
                new BetterBlockPos(4, 64, 1),
                new BetterBlockPos(5, 64, 1),
                new BetterBlockPos(6, 64, 1),
                new BetterBlockPos(7, 64, 1),
                new BetterBlockPos(7, 64, 0)
        );
        IPath repair = new SimplePath(detourPositions, new LocalRejoinGoal(original, 4, 12), 42);

        Optional<SplicedPath> splicedOpt = SplicedPath.spliceRepair(original, 3, repair, 7);
        assertTrue(splicedOpt.isPresent());
        SplicedPath spliced = splicedOpt.get();
        spliced.sanityCheck();

        assertEquals(originalGoal, spliced.getGoal());
        assertEquals(original.getSrc(), spliced.getSrc());
        assertEquals(original.getDest(), spliced.getDest());
        assertEquals(original.getNumNodesConsidered() + repair.getNumNodesConsidered(), spliced.getNumNodesConsidered());

        // Expected positions: original[0..3] (4) + detour[1..6] (6) + original[8..12] (5) = 15 positions
        assertEquals(15, spliced.length());
        assertEquals(14, spliced.movements().size());
        for (int i = 0; i <= 3; i++) {
            assertEquals(original.positions().get(i), spliced.positions().get(i));
        }
        for (int i = 1; i < detourPositions.size(); i++) {
            assertEquals(detourPositions.get(i), spliced.positions().get(3 + i));
        }
        for (int i = 8; i < original.length(); i++) {
            assertEquals(original.positions().get(i), spliced.positions().get(9 + (i - 7)));
        }

        // Reject mismatched endpoints
        assertFalse(SplicedPath.spliceRepair(original, 2, repair, 7).isPresent());
        assertFalse(SplicedPath.spliceRepair(original, 3, repair, 6).isPresent());
        assertFalse(SplicedPath.spliceRepair(original, 7, repair, 7).isPresent());

        // Reject looping detour that crosses back over prefix position (2,64,0)
        List<BetterBlockPos> loopingDetour = List.of(
                new BetterBlockPos(3, 64, 0),
                new BetterBlockPos(2, 64, 0), // already in prefix!
                new BetterBlockPos(2, 64, 1),
                new BetterBlockPos(7, 64, 1),
                new BetterBlockPos(7, 64, 0)
        );
        IPath badRepair = new SimplePath(loopingDetour, new LocalRejoinGoal(original, 4, 12), 10);
        assertFalse(SplicedPath.spliceRepair(original, 3, badRepair, 7).isPresent());
    }

    @Test
    public void selfModifiedBlocksSuppressesMaxCostIncreaseForSelfEditsButFlagsExternal() {
        double prevMaxIncrease = Baritone.settings().maxCostIncrease.value;
        try {
            Baritone.settings().maxCostIncrease.value = 10.0;
            IPath path = straightPath(10, new GoalBlock(9, 64, 0));
            PathExecutor exec = new PathExecutor(null, path);

            BlockStateInterface loadedBsi = new BlockStateInterface(new BetterWorldBorder(new WorldBorder()), -64, 384) {
                @Override
                protected BlockState getUncached(int x, int y, int z) {
                    return Blocks.AIR.defaultBlockState();
                }

                @Override
                public boolean isLoaded(int x, int z) {
                    return true;
                }

                @Override
                public boolean worldContainsLoadedChunk(int blockX, int blockZ) {
                    return true;
                }
            };
            CalculationContext loadedCtx = new CalculationContext(null, true, null, null, loadedBsi, null, true, false, true, 0, 0f) {};

            Movement m0 = new MovementTraverse(null, new BetterBlockPos(0, 64, 0), new BetterBlockPos(1, 64, 0));
            Movement m1 = new MovementTraverse(null, new BetterBlockPos(1, 64, 0), new BetterBlockPos(2, 64, 0));
            Movement mFar = new MovementTraverse(null, new BetterBlockPos(5, 64, 0), new BetterBlockPos(6, 64, 0));
            m0.checkLoadedChunk(loadedCtx);
            m1.checkLoadedChunk(loadedCtx);
            mFar.checkLoadedChunk(loadedCtx);
            assertTrue(m0.calculatedWhileLoaded());
            assertTrue(m1.calculatedWhileLoaded());
            assertTrue(mFar.calculatedWhileLoaded());

            // Before any self-modifications, a loaded movement with >10 cost increase MUST trigger maxCostIncrease!
            assertFalse(exec.isSelfModified(m1));
            assertTrue(exec.shouldTriggerMaxCostIncrease(m1, 50.0, 5.0, true));
            assertFalse(exec.shouldTriggerMaxCostIncrease(m1, 50.0, 5.0, false)); // unsafe to cancel -> suppressed
            assertFalse(exec.shouldTriggerMaxCostIncrease(m1, 10.0, 5.0, true)); // delta 5 <= 10 -> suppressed

            // After completing m0 (which touched (1,63,0) as positionToPlace = m1.src.below(), and (1,64..65,0)):
            exec.recordSelfModifiedMovement(m0);
            assertTrue("m1 shares m0's placed floor (src.below()) so it should be self-modified", exec.isSelfModified(m1));
            assertFalse("Self-modified loaded movement must suppress maxCostIncrease",
                    exec.shouldTriggerMaxCostIncrease(m1, 50.0, 5.0, true));

            // Meanwhile an unrelated loaded movement (mFar) whose blocks were NOT self-modified MUST still trigger!
            assertFalse(exec.isSelfModified(mFar));
            assertTrue("Externally modified loaded movement must trigger maxCostIncrease",
                    exec.shouldTriggerMaxCostIncrease(mFar, 50.0, 5.0, true));

            // Preserved across replaceWithRepairedPath
            PathExecutor replaced = exec.replaceWithRepairedPath(path, 1);
            assertTrue(replaced.isSelfModified(m1));
            assertFalse(replaced.isSelfModified(mFar));

            // Bounded at 256 entries with FIFO eviction
            for (int i = 0; i < 300; i++) {
                exec.recordSelfModifiedBlock(new BlockPos(1000 + i, 64, 0));
            }
            assertEquals(256, exec.selfModifiedCount());
            assertFalse("Oldest entry (1,63,0) should have been evicted after 300 insertions", exec.isSelfModified(m1));
        } finally {
            Baritone.settings().maxCostIncrease.value = prevMaxIncrease;
        }
    }

    @Test
    public void stuckWatchdogOnlyFiresDuringStagnantRunningTicks() {
        IPath path = straightPath(5, new GoalBlock(4, 64, 0));
        PathExecutor exec = new PathExecutor(null, path);
        BetterBlockPos dest = new BetterBlockPos(2, 64, 0);
        Vec3 stuckPos = new Vec3(0.5, 64.0, 0.5);

        // PREPPING (e.g., mining obsidian) must NEVER increment or trigger watchdog
        for (int t = 0; t < 50; t++) {
            assertFalse(exec.tickStuckWatchdog(MovementStatus.PREPPING, false, stuckPos, dest, 25));
        }
        assertEquals(0, exec.getTicksStuckRunning());

        // First RUNNING tick anchors stuckAnchor without incrementing
        assertFalse(exec.tickStuckWatchdog(MovementStatus.RUNNING, false, stuckPos, dest, 25));
        assertEquals(0, exec.getTicksStuckRunning());

        // 20 stagnant RUNNING ticks -> still below threshold (25)
        for (int t = 0; t < 20; t++) {
            assertFalse(exec.tickStuckWatchdog(MovementStatus.RUNNING, false, stuckPos, dest, 25));
        }
        assertEquals(20, exec.getTicksStuckRunning());

        // Block progress (recalcBP) resets counter
        assertFalse(exec.tickStuckWatchdog(MovementStatus.RUNNING, true, stuckPos, dest, 25));
        assertEquals(0, exec.getTicksStuckRunning());

        // Moving >= 0.15 blocks from anchor resets counter
        for (int t = 0; t < 15; t++) {
            assertFalse(exec.tickStuckWatchdog(MovementStatus.RUNNING, false, stuckPos, dest, 25));
        }
        assertEquals(15, exec.getTicksStuckRunning());
        Vec3 moved = new Vec3(0.5, 64.0, 0.66); // 0.16 blocks lateral
        assertFalse(exec.tickStuckWatchdog(MovementStatus.RUNNING, false, moved, dest, 25));
        assertEquals(0, exec.getTicksStuckRunning());

        // Approaching dest by >= 0.10 blocks resets counter even if < 0.15 from anchor
        for (int t = 0; t < 15; t++) {
            assertFalse(exec.tickStuckWatchdog(MovementStatus.RUNNING, false, moved, dest, 25));
        }
        Vec3 closer = new Vec3(0.62, 64.0, 0.66); // ~0.12 blocks closer to (2.5, 64.5, 0.5), < 0.15 from anchor
        assertFalse(exec.tickStuckWatchdog(MovementStatus.RUNNING, false, closer, dest, 25));
        assertEquals(0, exec.getTicksStuckRunning());

        // Now stay wedged for 25 ticks -> does NOT fire yet; 26th tick (> 25) MUST trigger!
        for (int t = 1; t <= 25; t++) {
            assertFalse("Should not trigger at tick " + t, exec.tickStuckWatchdog(MovementStatus.RUNNING, false, closer, dest, 25));
        }
        assertTrue("Must trigger when ticksStuckRunning > 25", exec.tickStuckWatchdog(MovementStatus.RUNNING, false, closer, dest, 25));

        // Disabled when threshold == 0
        assertFalse(exec.tickStuckWatchdog(MovementStatus.RUNNING, false, closer, dest, 0));
    }
}
