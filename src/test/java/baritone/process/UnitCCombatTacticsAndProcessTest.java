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
import baritone.api.process.IBaritoneProcess;
import baritone.api.process.ICombatProcess.CombatMode;
import baritone.api.process.PathingCommand;
import baritone.api.process.PathingCommandType;
import baritone.process.combat.*;
import baritone.process.combat.CombatTactics.Tactic;
import baritone.process.human.AutoEatProcess;
import baritone.process.human.SafetyRetreatProcess;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;
import org.junit.After;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.*;

import static org.junit.Assert.*;

/**
 * Unit tests for Sub-Project 7 Unit C:
 * <ul>
 *     <li>Non-disruptive priority &amp; temporary-mode contract of {@link CombatProcess}
 *     ({@code -0.15} temporary for {@code DEFEND}/{@code GUARD}, strictly below
 *     {@link SafetyRetreatProcess} {@code -0.1} and strictly above {@link AutoEatProcess} {@code -0.2},
 *     {@link SupplyProcess} {@code -0.5}, {@link CraftProcess} {@code -0.6}, and primary workers {@code -1.0}).</li>
 *     <li>Zero-clobber worker preservation proof: simulates preemption of an active primary worker
 *     (e.g., {@code #mine}) verifying {@code onLostControl()} is NEVER called on the worker, in-place
 *     kills require zero path cancellation, and movement-based combat emits exactly one temporary
 *     {@code CANCEL_AND_SET_GOAL(null)} cleanup tick before resuming the worker.</li>
 *     <li>{@link CombatTactics}: leash bounds, destination clamping, Creeper kiting, ranged vs melee
 *     selection, Warden/Creaking retreat, low-HP retreat hysteresis, and combat eating interruption.</li>
 *     <li>{@link SafetyRetreatProcess#shouldYieldToCombatDefense} coordination rule.</li>
 * </ul>
 */
public class UnitCCombatTacticsAndProcessTest {

    @BeforeClass
    public static void bootstrap() {
        TestBootstrap.init();
    }

    @After
    public void resetSettings() {
        Baritone.settings().autoCombat.reset();
    }

    @Test
    public void combatProcessPreservesUnderlyingWorkerAcrossDefensePreemptionAndCleanup() {
        CombatProcess combat = new CombatProcess(null);

        // Idle / OFF defaults
        assertEquals(CombatMode.OFF, combat.getMode());
        assertFalse(combat.isActive());
        assertFalse(combat.isEngaged());

        // 1. Enable DEFEND mode -> priority -0.15, isTemporary() == true
        combat.setDefenseEnabled(true);
        assertEquals(CombatMode.DEFEND, combat.getMode());
        assertTrue(combat.isSelfDefenseActive());
        assertEquals(CombatProcess.DEFENSE_PRIORITY, combat.priority(), 1e-9);
        assertTrue("DEFEND mode MUST be temporary so #mine/#build never receive onLostControl()",
                combat.isTemporary());
        assertTrue("Combat defense (-0.15) must sit below SafetyRetreat (-0.1)",
                combat.priority() < SafetyRetreatProcess.PRIORITY);
        assertTrue("Combat defense (-0.15) must sit above AutoEat (-0.2)",
                combat.priority() > AutoEatProcess.PRIORITY);
        assertTrue("Combat defense (-0.15) must sit above SupplyProcess (-0.5)",
                combat.priority() > SupplyProcess.PRIORITY);
        assertTrue("Combat defense (-0.15) must sit above autonomous CraftProcess (-0.6)",
                combat.priority() > CraftProcess.AUTONOMOUS_PRIORITY);
        assertTrue("Combat defense (-0.15) must sit above primary workers (-1.0)",
                combat.priority() > IBaritoneProcess.DEFAULT_PRIORITY);

        // 2. Simulate an in-place kill (REQUEST_PAUSE only, moved == false) alongside an active worker
        BlockPos miningSpot = new BlockPos(100, -58, 200);
        combat.simulateEngagementForTest(CombatMode.DEFEND, miningSpot, false);
        assertTrue(combat.isActive());
        assertTrue(combat.isTemporary());
        assertEquals(miningSpot, combat.getEngagementAnchor());

        // PathingControlManager only calls onLostControl() on remaining processes when !proc.isTemporary()
        boolean[] workerLostControl = {false};
        if (!combat.isTemporary()) {
            workerLostControl[0] = true;
        }
        assertFalse("Primary worker (#mine) MUST NOT lose control during DEFEND preemption", workerLostControl[0]);

        // Finishing an in-place kill needs ZERO segment cleanup -> worker keeps its calculated path!
        combat.completeEngagementForTest();
        assertFalse(combat.isEngaged());
        assertFalse("In-place kill without combat movement should not emit segment cleanup", combat.isActive());

        // 3. Simulate a movement-based combat defense (kite/chase/retreat, moved == true)
        combat.simulateEngagementForTest(CombatMode.DEFEND, miningSpot, true);
        assertTrue(combat.isActive());
        assertTrue(combat.isTemporary());

        combat.completeEngagementForTest();
        assertFalse(combat.isEngaged());
        assertTrue("Movement-based defense must stay active for 1 cleanup tick", combat.isActive());
        assertTrue("Cleanup tick MUST remain temporary so resumed worker keeps state", combat.isTemporary());
        assertEquals(CombatProcess.DEFENSE_PRIORITY, combat.priority(), 1e-9);

        PathingCommand cleanupCmd = combat.onTick(false, true);
        assertNotNull(cleanupCmd);
        assertEquals(PathingCommandType.CANCEL_AND_SET_GOAL, cleanupCmd.commandType);
        assertNull(cleanupCmd.goal);
        assertTrue("isTemporary() MUST remain true AFTER cleanup onTick() because PathingControlManager checks it post-onTick()",
                combat.isTemporary());
        assertFalse("After the single cleanup tick, CombatProcess must yield cleanly back to worker",
                combat.isActive());

        // 4. GUARD mode is also temporary at -0.15
        combat.guard(new BlockPos(0, 64, 0), 12.0);
        assertEquals(CombatMode.GUARD, combat.getMode());
        assertTrue(combat.isTemporary());
        assertEquals(CombatProcess.DEFENSE_PRIORITY, combat.priority(), 1e-9);
        assertTrue(combat.statusSummary().contains("guard"));

        // 5. Explicit HUNT mode is primary worker (-1.0, isTemporary() == false)
        combat.huntHostiles();
        assertEquals(CombatMode.HUNT, combat.getMode());
        assertFalse("Explicit HUNT is a primary worker", combat.isTemporary());
        assertEquals(IBaritoneProcess.DEFAULT_PRIORITY, combat.priority(), 1e-9);
        assertTrue(combat.isActive());

        // 6. onLostControl() cleanly stops HUNT without throwing
        combat.onLostControl();
        assertFalse(combat.isActive());
        assertFalse(combat.isEngaged());
    }

    @Test
    public void combatTacticsEnforcesLeashBoundsClampingAndFullTacticalHierarchy() {
        BlockPos anchor = new BlockPos(0, 64, 0);
        Vec3 playerNearAnchor = new Vec3(2.0, 64.0, 0.0);
        Vec3 playerAtLeash = new Vec3(15.0, 64.0, 0.0);

        TargetSnapshot closeZombie = new TargetSnapshot(
                1, new Vec3(5, 64, 0), new Vec3(5, 65.2, 0), Vec3.ZERO,
                3.0, 1.95, 20.0f, 20.0f, true,
                0.0f, false, false, true, false, false,
                EnumSet.of(ThreatTrait.UNDEAD)
        );
        TargetSnapshot farSkeleton = new TargetSnapshot(
                2, new Vec3(24, 64, 0), new Vec3(24, 65.2, 0), Vec3.ZERO,
                9.0, 1.99, 20.0f, 20.0f, true,
                0.0f, false, false, true, false, true,
                EnumSet.of(ThreatTrait.RANGED, ThreatTrait.UNDEAD)
        );

        // 1. Leash bounds: close zombie accepted; fleeing skeleton beyond leash when player is at leash rejected!
        assertTrue(CombatTactics.isTargetWithinDefenseBounds(anchor, playerNearAnchor, closeZombie, 10.0, 14.0, false));
        assertFalse("Must refuse chasing targets past leash radius from anchor",
                CombatTactics.isTargetWithinDefenseBounds(anchor, playerAtLeash, farSkeleton, 10.0, 14.0, false));

        // Destination clamping keeps path target strictly within leashRadius of anchor
        BlockPos clamped = CombatTactics.clampDestinationToLeash(anchor, new BlockPos(30, 64, 0), 14.0);
        assertTrue(clamped.distSqr(anchor) <= 14.5 * 14.5);

        // 2. Deflect incoming fireball outranks melee
        ProjectileThreat.Assessment fireball = new ProjectileThreat.Assessment(
                99, ProjectileThreat.Action.DEFLECT, new Vec3(3, 65, 0), new Vec3(1, 0, 0), 3.0, 3.0);
        assertEquals(Tactic.DEFLECT_PROJECTILE, CombatTactics.chooseTactic(
                fireball, closeZombie, List.of(closeZombie),
                20.0f, 20.0f, 20, 7.0f, false, false, true, true, true, true, 3.0, true, false));

        // 3. Unkillable Warden in defense mode -> TACTICAL_RETREAT
        TargetSnapshot warden = new TargetSnapshot(
                3, new Vec3(10, 64, 0), new Vec3(10, 66, 0), Vec3.ZERO,
                10.0, 2.9, 500.0f, 500.0f, true,
                0.0f, false, false, true, false, false,
                EnumSet.of(ThreatTrait.UNKILLABLE_AVOID)
        );
        assertEquals(Tactic.TACTICAL_RETREAT, CombatTactics.chooseTactic(
                null, null, List.of(warden),
                20.0f, 20.0f, 20, 7.0f, false, false, true, true, true, true, 3.0, true, false));

        // 4. Low HP with close threat -> TACTICAL_RETREAT; once safely distanced (>= 5 blocks) with food -> COMBAT_EAT!
        assertEquals(Tactic.TACTICAL_RETREAT, CombatTactics.chooseTactic(
                null, closeZombie, List.of(closeZombie),
                5.0f, 20.0f, 12, 7.0f, false, false, true, true, true, true, 3.0, true, false));
        TargetSnapshot distantZombie = new TargetSnapshot(
                4, new Vec3(9, 64, 0), new Vec3(9, 65.2, 0), Vec3.ZERO,
                9.0, 1.95, 20.0f, 20.0f, true,
                0.0f, false, false, true, false, false,
                EnumSet.of(ThreatTrait.UNDEAD)
        );
        assertEquals(Tactic.COMBAT_EAT, CombatTactics.chooseTactic(
                null, distantZombie, List.of(distantZombie),
                5.0f, 20.0f, 12, 7.0f, true, false, true, true, true, true, 3.0, true, false));

        // 5. Combat eating immediately interrupts if a mob rushes within 3.8 blocks!
        assertEquals(Tactic.ENGAGE_MELEE, CombatTactics.chooseTactic(
                null, closeZombie, List.of(closeZombie),
                14.0f, 20.0f, 12, 7.0f, false, true, true, true, true, true, 3.0, true, false));

        // 6. Swelling Creeper within blast radius -> KITE_CREEPER
        TargetSnapshot swellingCreeper = new TargetSnapshot(
                5, new Vec3(4, 64, 0), new Vec3(4, 65, 0), Vec3.ZERO,
                4.0, 1.7, 20.0f, 20.0f, true,
                0.45f, true, false, true, false, false,
                EnumSet.of(ThreatTrait.EXPLOSIVE)
        );
        assertEquals(Tactic.KITE_CREEPER, CombatTactics.chooseTactic(
                null, swellingCreeper, List.of(swellingCreeper),
                20.0f, 20.0f, 20, 7.0f, false, false, true, true, true, true, 3.0, true, false));

        // 7. Aerial Ghast / Blaze with bow -> ENGAGE_RANGED
        TargetSnapshot blaze = new TargetSnapshot(
                6, new Vec3(10, 70, 0), new Vec3(10, 71, 0), Vec3.ZERO,
                11.6, 1.8, 20.0f, 20.0f, true,
                0.0f, false, false, true, false, true,
                EnumSet.of(ThreatTrait.AERIAL, ThreatTrait.RANGED)
        );
        assertEquals(Tactic.ENGAGE_RANGED, CombatTactics.chooseTactic(
                null, blaze, List.of(blaze),
                20.0f, 20.0f, 20, 7.0f, false, false, true, true, true, true, 3.0, true, false));

        // 8. SafetyRetreatProcess coordination rule
        assertTrue("Healthy player with active combat defense should yield SafetyRetreat to CombatProcess",
                SafetyRetreatProcess.shouldYieldToCombatDefense(true, 18.0f, 8.0f, false, false));
        assertFalse("Low HP player MUST still trigger SafetyRetreat",
                SafetyRetreatProcess.shouldYieldToCombatDefense(true, 6.0f, 8.0f, false, false));
        assertFalse("Unkillable Warden MUST still trigger SafetyRetreat",
                SafetyRetreatProcess.shouldYieldToCombatDefense(true, 20.0f, 8.0f, true, false));
        assertFalse("Unshielded point-blank exploding Creeper MUST still trigger SafetyRetreat",
                SafetyRetreatProcess.shouldYieldToCombatDefense(true, 20.0f, 8.0f, false, true));
    }

    @Test
    public void miningLoopResumesIntactAfterTemporaryCombatDefensePreemption() {
        CombatProcess combat = new CombatProcess(null);
        combat.setDefenseEnabled(true);

        // Stub primary worker representing an active #mine diamond_ore loop
        final int[] mineTicks = {0};
        final int[] mineLostControl = {0};
        IBaritoneProcess fakeMine = new IBaritoneProcess() {
            @Override public boolean isActive() { return true; }
            @Override public PathingCommand onTick(boolean calcFailed, boolean isSafeToCancel) {
                mineTicks[0]++;
                return new PathingCommand(null, PathingCommandType.SET_GOAL_AND_PATH);
            }
            @Override public boolean isTemporary() { return false; }
            @Override public void onLostControl() { mineLostControl[0]++; }
            @Override public String displayName0() { return "FakeMine"; }
        };

        List<IBaritoneProcess> all = Arrays.asList(fakeMine, combat);

        // Helper reproducing PathingControlManager.executeProcesses() dispatch semantics
        java.util.function.Supplier<IBaritoneProcess> stepControlManager = () -> {
            List<IBaritoneProcess> active = new ArrayList<>();
            for (IBaritoneProcess p : all) {
                if (p.isActive()) {
                    active.add(p);
                }
            }
            active.sort(Comparator.comparingDouble(IBaritoneProcess::priority).reversed());
            Iterator<IBaritoneProcess> it = active.iterator();
            while (it.hasNext()) {
                IBaritoneProcess proc = it.next();
                PathingCommand cmd = (proc == combat && combat.isEngaged())
                        ? new PathingCommand(null, PathingCommandType.REVALIDATE_GOAL_AND_PATH)
                        : proc.onTick(false, true);
                if (cmd != null && cmd.commandType != PathingCommandType.DEFER) {
                    if (!proc.isTemporary()) {
                        it.forEachRemaining(IBaritoneProcess::onLostControl);
                    }
                    return proc;
                }
            }
            return null;
        };

        // Phase 1: Mining runs normally when no threats exist
        assertSame(fakeMine, stepControlManager.get());
        assertEquals(1, mineTicks[0]);
        assertEquals(0, mineLostControl[0]);

        // Phase 2: Threat appears -> CombatProcess DEFEND preempts temporarily at -0.15
        combat.simulateEngagementForTest(CombatMode.DEFEND, new BlockPos(50, -58, 50), true);
        assertSame(combat, stepControlManager.get());
        assertEquals("MineProcess MUST NOT receive onLostControl() during combat", 0, mineLostControl[0]);
        assertEquals(1, mineTicks[0]);

        // Phase 3: Threat defeated -> CombatProcess emits 1 temporary cleanup tick
        combat.completeEngagementForTest();
        assertSame(combat, stepControlManager.get());
        assertEquals("MineProcess MUST NOT receive onLostControl() during combat cleanup", 0, mineLostControl[0]);

        // Phase 4: Next tick -> MineProcess resumes automatically with zero state loss!
        assertSame(fakeMine, stepControlManager.get());
        assertEquals(2, mineTicks[0]);
        assertEquals(0, mineLostControl[0]);
    }
}
