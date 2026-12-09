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

package baritone.process;

import baritone.Baritone;
import baritone.TestBootstrap;
import baritone.api.pathing.calc.IPath;
import baritone.api.pathing.goals.GoalBlock;
import baritone.api.pathing.goals.GoalComposite;
import baritone.api.pathing.goals.GoalXZ;
import baritone.api.pathing.movement.ActionCosts;
import baritone.api.pathing.movement.IMovement;
import baritone.api.process.IBaritoneProcess;
import baritone.api.process.IRideProcess.RideMode;
import baritone.api.process.IRideProcess.RidePhase;
import baritone.api.process.PathingCommand;
import baritone.api.process.PathingCommandType;
import baritone.api.utils.BetterBlockPos;
import baritone.pathing.calc.AStarPathFinder;
import baritone.pathing.calc.InMemoryTestWorld;
import baritone.pathing.calc.MoveExpander;
import baritone.pathing.calc.SearchCachePool;
import baritone.pathing.movement.CalculationContext;
import baritone.pathing.movement.Moves;
import baritone.pathing.movement.movements.MovementWindCharge;
import baritone.utils.pathing.BetterWorldBorder;
import baritone.utils.pathing.Favoring;
import baritone.utils.pathing.MutableMoveResult;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.junit.After;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.*;

import static org.junit.Assert.*;

/**
 * Sub-Project 8 Unit C tests:
 * <ul>
 *     <li>Exact {@link MoveExpander} vs {@link Moves#values()} parity with {@code allowWindCharge = true} and {@code false}.</li>
 *     <li>End-to-end {@link AStarPathFinder} searches climbing a 4-block cliff with {@code allowPlace = false}
 *     via {@code WIND_CHARGE_ASCEND_*} and leaping a 6-block ravine via {@code WIND_CHARGE_PARKOUR_*}.</li>
 *     <li>{@link RideProcess} dual-priority contract ({@code -0.7} temporary {@code AUTO_BOAT_ASSIST} strictly below
 *     {@link CraftProcess} {@code -0.6} and strictly above primary workers {@code -1.0}; explicit {@code #ride}
 *     at {@code -1.0}), worker preservation without calling {@code onLostControl()}, and 1-tick temporary
 *     {@code CANCEL_AND_SET_GOAL(null)} cleanup handoff.</li>
 * </ul>
 */
public class UnitCWindChargePathingAndRideProcessTest {

    private record EdgeKey(int destX, int destY, int destZ, byte moveOrd) {}

    @BeforeClass
    public static void bootstrap() {
        TestBootstrap.init();
    }

    @After
    public void resetSettings() {
        Baritone.settings().allowWindCharge.reset();
        Baritone.settings().windChargeMaxClimbHeight.reset();
        Baritone.settings().windChargeMaxGap.reset();
        Baritone.settings().windChargeActionPenalty.reset();
        Baritone.settings().allowPlace.reset();
        Baritone.settings().allowBreak.reset();
        Baritone.settings().allowParkour.reset();
        Baritone.settings().autoBoatOnWater.reset();
    }

    private static void assertMoveExpanderParity(String label, CalculationContext ctx, int x, int y, int z) {
        Map<EdgeKey, Double> expected = new HashMap<>();
        int expectedEmpty = 0;
        MutableMoveResult res = new MutableMoveResult();
        BetterWorldBorder wb = ctx.worldBorder;
        for (Moves m : Moves.values()) {
            int newX = x + m.xOffset;
            int newZ = z + m.zOffset;
            if ((newX >> 4 != x >> 4 || newZ >> 4 != z >> 4) && !ctx.isLoaded(newX, newZ)) {
                if (!m.dynamicXZ) {
                    expectedEmpty++;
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

        SearchCachePool.SearchBuffers buf = SearchCachePool.acquire();
        Map<EdgeKey, Double> actual = new HashMap<>();
        int actualEmpty;
        ctx.claimSearchCaches(buf);
        try {
            long stats = MoveExpander.expandNode(ctx, buf, x, y, z, (dx, dy, dz, cost, ord, outDir) -> {
                EdgeKey key = new EdgeKey(dx, dy, dz, ord);
                assertFalse(label + ": duplicate edge " + key, actual.containsKey(key));
                actual.put(key, cost);
            });
            actualEmpty = (int) (stats >>> 32);
        } finally {
            ctx.releaseSearchCaches();
            SearchCachePool.release(buf);
        }

        assertEquals(label + ": emptyChunk mismatch", expectedEmpty, actualEmpty);
        assertEquals(label + ": edge set mismatch", expected.keySet(), actual.keySet());
        for (Map.Entry<EdgeKey, Double> e : expected.entrySet()) {
            assertEquals(label + ": cost mismatch for " + Moves.values()[e.getKey().moveOrd()],
                    e.getValue(), actual.get(e.getKey()), 1e-9);
        }
    }

    @Test
    public void moveExpanderMatchesMovesExactlyWithWindChargeEnabledAndDisabled() {
        InMemoryTestWorld world = new InMemoryTestWorld();
        BlockState stone = Blocks.STONE.defaultBlockState();
        // Ground platform around (0,64,0)
        world.fillFloor(-3, 2, 63, -3, 3, stone);
        // 4-block-high cliff on east (x=1, floor at y=67 => stand at y=68)
        for (int y = 64; y <= 67; y++) {
            world.set(1, y, 0, stone);
        }
        // 6-block chasm to south (z=1..5 empty, landing platform at z=6, y=63)
        for (int z = 1; z <= 5; z++) {
            world.set(0, 63, z, Blocks.AIR.defaultBlockState());
        }
        world.fillFloor(-1, 1, 63, 6, 8, stone);

        Baritone.settings().allowParkour.value = true;
        Baritone.settings().allowPlace.value = false;
        Baritone.settings().allowBreak.value = false;

        // Disabled -> zero wind charge edges, exact parity
        Baritone.settings().allowWindCharge.value = false;
        CalculationContext disabled = world.createWindChargeContext(false, true);
        assertFalse(disabled.canUseWindCharge);
        assertMoveExpanderParity("windChargeDisabled", disabled, 0, 64, 0);

        // Enabled -> emits WIND_CHARGE_ASCEND_EAST (to y=68) and WIND_CHARGE_PARKOUR_SOUTH (to z=6), exact parity
        Baritone.settings().allowWindCharge.value = true;
        Baritone.settings().windChargeMaxClimbHeight.value = 5;
        Baritone.settings().windChargeMaxGap.value = 6;
        CalculationContext enabled = world.createWindChargeContext(false, true);
        assertTrue(enabled.canUseWindCharge);
        assertMoveExpanderParity("windChargeEnabled", enabled, 0, 64, 0);

        MutableMoveResult ascendRes = new MutableMoveResult();
        Moves.WIND_CHARGE_ASCEND_EAST.apply(enabled, 0, 64, 0, ascendRes);
        assertEquals(1, ascendRes.x);
        assertEquals(68, ascendRes.y);
        assertEquals(0, ascendRes.z);
        assertTrue(ascendRes.cost < ActionCosts.COST_INF);

        MutableMoveResult parkourRes = new MutableMoveResult();
        Moves.WIND_CHARGE_PARKOUR_SOUTH.apply(enabled, 0, 64, 0, parkourRes);
        assertEquals(0, parkourRes.x);
        assertEquals(64, parkourRes.y);
        assertEquals(6, parkourRes.z);
        assertTrue(parkourRes.cost < ActionCosts.COST_INF);

        // Low ceiling above (0,64,0) blocks 4-block vertical wind-charge climb!
        world.set(0, 67, 0, stone);
        assertMoveExpanderParity("windChargeLowCeiling", enabled, 0, 64, 0);
        MutableMoveResult blocked = new MutableMoveResult();
        Moves.WIND_CHARGE_ASCEND_EAST.apply(enabled, 0, 64, 0, blocked);
        assertTrue("Ceiling should block vertical wind-charge climb", blocked.cost >= ActionCosts.COST_INF);
    }

    @Test
    public void aStarUsesWindChargeToClimbCliffAndLeapSixBlockChasmWithoutPlacingBlocks() {
        Baritone.settings().allowPlace.value = false;
        Baritone.settings().allowBreak.value = false;
        Baritone.settings().allowParkour.value = true;
        Baritone.settings().allowWindCharge.value = true;
        Baritone.settings().windChargeMaxClimbHeight.value = 5;
        Baritone.settings().windChargeMaxGap.value = 6;

        // Scenario 1: 4-block cliff with no stairs and allowPlace=false
        InMemoryTestWorld cliffWorld = new InMemoryTestWorld();
        BlockState stone = Blocks.STONE.defaultBlockState();
        cliffWorld.fillFloor(-2, 1, 63, -2, 2, stone);
        // Solid cliff wall & plateau starting at x=2, top surface at y=67 (feet at y=68)
        for (int x = 2; x <= 6; x++) {
            for (int z = -2; z <= 2; z++) {
                for (int y = 63; y <= 67; y++) {
                    cliffWorld.set(x, y, z, stone);
                }
            }
        }
        CalculationContext cliffCtx = cliffWorld.createWindChargeContext(false, true);
        AStarPathFinder cliffFinder = new AStarPathFinder(
                new BetterBlockPos(0, 64, 0), 0, 64, 0,
                new GoalBlock(4, 68, 0), new Favoring(null, cliffCtx), cliffCtx);
        IPath cliffPath = cliffFinder.calculate(1000L, 2000L).getPath().orElse(null);
        assertNotNull("A* must find a path up the 4-block cliff using Wind Charge", cliffPath);
        assertTrue("Path must reach the cliff top (4, 68, 0)", new GoalBlock(4, 68, 0).isInGoal(cliffPath.getDest()));
        boolean usedWindClimb = cliffPath.movements().stream().anyMatch(m -> m instanceof MovementWindCharge);
        assertTrue("Cliff path must include a MovementWindCharge climb", usedWindClimb);

        // Scenario 2: 6-block ravine (beyond standard 4-block parkour) with allowPlace=false
        InMemoryTestWorld chasmWorld = new InMemoryTestWorld();
        chasmWorld.fillFloor(-1, 1, 63, -1, 1, stone); // start island at x=-1..1
        // 5 empty blocks at x=2..6 => 6-block jump from x=1 to x=7!
        chasmWorld.fillFloor(7, 10, 63, -1, 1, stone); // far island at x=7..10
        CalculationContext chasmCtx = chasmWorld.createWindChargeContext(false, true);
        AStarPathFinder chasmFinder = new AStarPathFinder(
                new BetterBlockPos(0, 64, 0), 0, 64, 0,
                new GoalBlock(9, 64, 0), new Favoring(null, chasmCtx), chasmCtx);
        IPath chasmPath = chasmFinder.calculate(1000L, 2000L).getPath().orElse(null);
        assertNotNull("A* must leap the 6-block chasm using Wind Charge parkour", chasmPath);
        assertTrue("Path must reach the far island (9, 64, 0)", new GoalBlock(9, 64, 0).isInGoal(chasmPath.getDest()));
        boolean usedWindGap = chasmPath.movements().stream().anyMatch(m -> m instanceof MovementWindCharge);
        assertTrue("Chasm path must include a MovementWindCharge gap jump", usedWindGap);
    }

    @Test
    public void rideProcessPriorityLadderZeroClobberAndTemporaryCleanupContract() {
        RideProcess ride = new RideProcess(null);

        // Idle defaults
        assertEquals(RideMode.OFF, ride.getMode());
        assertEquals(RidePhase.IDLE, ride.getPhase());
        assertFalse(ride.isActive());

        // Priority ladder checks:
        // SafetyRetreat (-0.1) > Combat (-0.15) > AutoEat (-0.2) > Supply (-0.5) > Craft (-0.6) > Ride AutoBoat (-0.7) > Workers (-1.0)
        assertTrue(CraftProcess.AUTONOMOUS_PRIORITY > RideProcess.AUTO_BOAT_PRIORITY);
        assertTrue(RideProcess.AUTO_BOAT_PRIORITY > IBaritoneProcess.DEFAULT_PRIORITY);
        assertEquals(-0.7, RideProcess.AUTO_BOAT_PRIORITY, 1e-9);
        assertEquals(-1.0, RideProcess.EXPLICIT_RIDE_PRIORITY, 1e-9);

        // Explicit travel mode: priority -1.0, non-temporary
        ride.rideTo(new GoalXZ(500, -300), "ghast");
        assertEquals(RideMode.TRAVEL, ride.getMode());
        assertEquals(RidePhase.FIND_OR_PLACE_VEHICLE, ride.getPhase());
        assertEquals("ghast", ride.getActiveVehicleKind());
        assertTrue(ride.isActive());
        assertFalse(ride.isTemporary());
        assertEquals(RideProcess.EXPLICIT_RIDE_PRIORITY, ride.priority(), 1e-9);
        ride.cancel();
        assertFalse(ride.isActive());

        // Temporary AUTO_BOAT_ASSIST mode: priority -0.7, isTemporary() == true, never clobbers lower worker,
        // and emits exactly ONE temporary CANCEL_AND_SET_GOAL(null) cleanup tick on exit when ground pathing was used!
        final int[] workerLostControlCount = {0};
        IBaritoneProcess fakeExploreWorker = new IBaritoneProcess() {
            @Override public boolean isActive() { return true; }
            @Override public PathingCommand onTick(boolean c, boolean s) { return new PathingCommand(new GoalXZ(1000, 0), PathingCommandType.SET_GOAL_AND_PATH); }
            @Override public boolean isTemporary() { return false; }
            @Override public void onLostControl() { workerLostControlCount[0]++; }
            @Override public String displayName0() { return "FakeExplore"; }
        };

        ride.engageAutoBoatForTest(new GoalXZ(1000, 0), true);
        assertTrue(ride.isActive());
        assertTrue(ride.isTemporary());
        assertEquals(RideProcess.AUTO_BOAT_PRIORITY, ride.priority(), 1e-9);

        // Simulate PathingControlManager sorting & preemption
        List<IBaritoneProcess> procs = new ArrayList<>(List.of(fakeExploreWorker, ride));
        procs.sort(Comparator.comparingDouble(IBaritoneProcess::priority).reversed());
        assertSame("AutoBoat (-0.7) must preempt Explore (-1.0)", ride, procs.get(0));
        if (!procs.get(0).isTemporary()) {
            fakeExploreWorker.onLostControl();
        }
        assertEquals("Temporary AUTO_BOAT_ASSIST must NEVER call onLostControl on paused worker", 0, workerLostControlCount[0]);

        // Cancel temporary assist -> triggers single temporary CANCEL_AND_SET_GOAL(null) tick, then goes idle
        ride.cancel();
        assertTrue("1-tick temporary segment cleanup must stay active", ride.isActive());
        assertTrue("Cleanup tick must remain temporary", ride.isTemporary());
        assertEquals(RideProcess.AUTO_BOAT_PRIORITY, ride.priority(), 1e-9);
        PathingCommand cleanup = ride.onTick(false, true);
        assertEquals(PathingCommandType.CANCEL_AND_SET_GOAL, cleanup.commandType);
        assertNull(cleanup.goal);
        assertTrue("isTemporary() MUST remain true AFTER cleanup onTick() because PathingControlManager checks it post-onTick()",
                ride.isTemporary());
        assertFalse("After single cleanup tick, RideProcess must go idle so worker resumes", ride.isActive());

        // Pure auto-boat gate checks & goal position extraction
        assertTrue(RideProcess.shouldEngageAutoBoat(true, false, true, true, 16, 12, false));
        assertFalse(RideProcess.shouldEngageAutoBoat(false, false, true, true, 16, 12, false));
        assertFalse(RideProcess.shouldEngageAutoBoat(true, true, true, true, 16, 12, false));
        assertFalse(RideProcess.shouldEngageAutoBoat(true, false, false, true, 16, 12, false));
        assertFalse(RideProcess.shouldEngageAutoBoat(true, false, true, true, 8, 12, false));
        assertFalse(RideProcess.shouldEngageAutoBoat(true, false, true, true, 16, 12, true));

        assertEquals(new BlockPos(10, 64, 20), RideProcess.extractGoalPos(new GoalBlock(10, 64, 20), BlockPos.ZERO));
        assertEquals(new BlockPos(50, 70, -40), RideProcess.extractGoalPos(new GoalXZ(50, -40), new BlockPos(0, 70, 0)));
        assertEquals(new BlockPos(5, 64, 5), RideProcess.extractGoalPos(
                new GoalComposite(new GoalBlock(50, 64, 50), new GoalBlock(5, 64, 5)), BlockPos.ZERO));
    }
}
