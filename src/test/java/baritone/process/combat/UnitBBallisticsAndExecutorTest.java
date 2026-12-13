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

package baritone.process.combat;

import baritone.TestBootstrap;
import baritone.api.utils.Rotation;
import baritone.behavior.SurvivalGearBehavior;
import net.minecraft.world.phys.Vec3;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.EnumSet;

import static org.junit.Assert.*;

/**
 * Unit tests for Sub-Project 7 Unit B:
 * <ul>
 *     <li>{@link BallisticsSolver}: gravity-compensated pitch accuracy across 10–35 blocks,
 *     moving-target velocity lead, and direct aim angles.</li>
 *     <li>{@link CombatExecutor}: attack-cooldown gating, safe jump-critical gating (headroom,
 *     water/lava, creeper exclusions), Mace smash priority, and Shield raising rules (including
 *     avoiding Axe shield-breakers while healthy).</li>
 *     <li>{@link SurvivalGearBehavior}: fatal-fall Totem trigger logic.</li>
 * </ul>
 */
public class UnitBBallisticsAndExecutorTest {

    @BeforeClass
    public static void bootstrap() {
        TestBootstrap.init();
    }

    @Test
    public void ballisticsSolverHitsStationaryAndMovingTargetsAcrossRange() {
        Vec3 shooter = new Vec3(0.0, 65.62, 0.0);

        // 1. Stationary target 20 blocks North (+Z = -20) slightly elevated
        Vec3 stationaryTarget = new Vec3(0.0, 67.5, -20.0);
        Rotation aim20 = BallisticsSolver.solveArrowAim(shooter, stationaryTarget, Vec3.ZERO, BallisticsSolver.BOW_MAX_SPEED);
        Vec3 closest20 = BallisticsSolver.simulateClosestPoint(shooter, aim20, BallisticsSolver.BOW_MAX_SPEED, stationaryTarget, 40);
        assertTrue("Full-draw bow shot at 20 blocks must pass within 0.5 blocks of target, got " + closest20.distanceTo(stationaryTarget),
                closest20.distanceTo(stationaryTarget) < 0.5);

        // 2. Stationary target 32 blocks away at lower elevation (Crossbow speed 3.15)
        Vec3 lowTarget = new Vec3(24.0, 60.0, 21.0);
        Rotation aimCrossbow = BallisticsSolver.solveArrowAim(shooter, lowTarget, Vec3.ZERO, BallisticsSolver.CROSSBOW_SPEED);
        Vec3 closestCrossbow = BallisticsSolver.simulateClosestPoint(shooter, aimCrossbow, BallisticsSolver.CROSSBOW_SPEED, lowTarget, 60);
        assertTrue("Crossbow shot at ~32 blocks must pass within 0.6 blocks of target, got " + closestCrossbow.distanceTo(lowTarget),
                closestCrossbow.distanceTo(lowTarget) < 0.6);

        // 3. Moving target strafing laterally (+X at 0.25 blocks/tick) must lead ahead in +X
        Vec3 movingStart = new Vec3(0.0, 65.62, 18.0);
        Vec3 movingVel = new Vec3(0.25, 0.0, 0.0);
        Rotation directAim = BallisticsSolver.calcDirectAim(shooter, movingStart);
        Rotation leadAim = BallisticsSolver.solveArrowAim(shooter, movingStart, movingVel, BallisticsSolver.BOW_MAX_SPEED);
        assertNotEquals("Lead yaw must shift ahead of moving target", directAim.getYaw(), leadAim.getYaw(), 1.5f);
        assertTrue("Gravity-compensated pitch must aim higher (more negative pitch) than direct sightline",
                leadAim.getPitch() < directAim.getPitch());

        // 4. Recommended draw duration scales with distance
        assertTrue(BallisticsSolver.recommendedBowDrawTicks(6.0) < BallisticsSolver.recommendedBowDrawTicks(24.0));
    }

    @Test
    public void combatExecutorEnforcesCooldownCritMaceAndShieldRules() {
        TargetSnapshot zombie = new TargetSnapshot(
                1, new Vec3(2.5, 64, 0), new Vec3(2.5, 65.2, 0), Vec3.ZERO,
                2.5, 1.95, 20.0f, 20.0f, true,
                0.0f, false, false, true, false, false,
                EnumSet.of(ThreatTrait.UNDEAD)
        );
        TargetSnapshot swellingCreeper = new TargetSnapshot(
                2, new Vec3(3.0, 64, 0), new Vec3(3.0, 65.0, 0), Vec3.ZERO,
                3.0, 1.7, 20.0f, 20.0f, true,
                0.5f, true, false, true, false, false,
                EnumSet.of(ThreatTrait.EXPLOSIVE)
        );
        TargetSnapshot vindicator = new TargetSnapshot(
                3, new Vec3(2.8, 64, 0), new Vec3(2.8, 65.2, 0), Vec3.ZERO,
                2.8, 1.95, 24.0f, 24.0f, true,
                0.0f, false, false, true, false, false,
                EnumSet.of(ThreatTrait.HIGH_BURST_MELEE, ThreatTrait.AXE_SHIELD_BREAKER)
        );

        // 1. Attack cooldown gating
        assertFalse("Must not spam uncharged 0.40 melee hit",
                CombatExecutor.shouldStrikeMelee(2.5, 3.0, 0.40f, 0.92f, true, false, true, 0.0, false));
        assertTrue("Full-charge 0.95 hit in reach with settled aim fires",
                CombatExecutor.shouldStrikeMelee(2.5, 3.0, 0.95f, 0.92f, true, false, true, 0.0, false));
        assertFalse("Out-of-reach target does not fire",
                CombatExecutor.shouldStrikeMelee(3.5, 3.0, 1.0f, 0.92f, true, false, true, 0.0, false));

        // 2. Jump-crit holds strike while rising, fires while falling
        assertFalse("Must wait while rising on crit jump",
                CombatExecutor.shouldStrikeMelee(2.5, 3.0, 1.0f, 0.92f, true, true, false, 0.25, false));
        assertTrue("Must strike on downward arc of crit jump",
                CombatExecutor.shouldStrikeMelee(2.5, 3.0, 1.0f, 0.92f, true, true, false, -0.15, false));

        // 3. Mace smash fires on descent even immediately after hotbar switch (cooldown reset to 0.05)
        assertTrue("Mace smash strikes while falling even right after hotbar switch",
                CombatExecutor.shouldStrikeMelee(2.5, 3.0, 0.05f, 0.92f, true, false, false, -0.4, true));

        // 4. Safe crit jump gating
        assertTrue(CombatExecutor.shouldJumpForCrit(true, true, false, false, true, true, 2.5, 3.0, 0.80f, zombie));
        assertFalse("Never crit-jump against a Creeper",
                CombatExecutor.shouldJumpForCrit(true, true, false, false, true, true, 2.5, 3.0, 0.80f, swellingCreeper));
        assertFalse("Never crit-jump with low ceiling",
                CombatExecutor.shouldJumpForCrit(true, true, false, false, false, true, 2.5, 3.0, 0.80f, zombie));
        assertFalse("Never crit-jump in water/lava",
                CombatExecutor.shouldJumpForCrit(true, true, true, false, true, true, 2.5, 3.0, 0.80f, zombie));

        // 5. Shield raising rules
        ProjectileThreat.Assessment incomingArrow = new ProjectileThreat.Assessment(
                9, ProjectileThreat.Action.SHIELD, new Vec3(6, 65, 0), new Vec3(1, 0, 0), 4.0, 6.0);
        assertTrue("Raise shield for incoming arrow",
                CombatExecutor.shouldRaiseShield(true, true, false, incomingArrow, zombie, 1.0f, 20.0f, 7.0f));
        assertFalse("Respect shield cooldown when disabled",
                CombatExecutor.shouldRaiseShield(true, true, true, incomingArrow, zombie, 1.0f, 20.0f, 7.0f));
        assertTrue("Raise shield for swelling Creeper within blast radius",
                CombatExecutor.shouldRaiseShield(true, true, false, null, swellingCreeper, 1.0f, 20.0f, 7.0f));
        assertFalse("Do not hand shield disable to Axe Vindicator while healthy",
                CombatExecutor.shouldRaiseShield(true, true, false, null, vindicator, 0.3f, 20.0f, 7.0f));
        assertTrue("Still block Vindicator at critical health",
                CombatExecutor.shouldRaiseShield(true, true, false, null, vindicator, 0.3f, 5.0f, 7.0f));

        TargetSnapshot farAimingSkeleton = new TargetSnapshot(
                4, new Vec3(10.0, 64, 0), new Vec3(10.0, 65.2, 0), Vec3.ZERO,
                10.0, 1.99, 20.0f, 20.0f, true,
                0.0f, false, false, true, false, true,
                EnumSet.of(ThreatTrait.RANGED, ThreatTrait.UNDEAD)
        );
        TargetSnapshot meleeAimingSkeleton = new TargetSnapshot(
                5, new Vec3(2.5, 64, 0), new Vec3(2.5, 65.2, 0), Vec3.ZERO,
                2.5, 1.99, 20.0f, 20.0f, true,
                0.0f, false, false, true, false, true,
                EnumSet.of(ThreatTrait.RANGED, ThreatTrait.UNDEAD)
        );
        assertTrue("Raise shield against distant aiming skeleton",
                CombatExecutor.shouldRaiseShield(true, true, false, null, farAimingSkeleton, 1.0f, 20.0f, 7.0f));
        assertFalse("Drop shield to swing when aiming ranged mob is inside melee reach and weapon is charged",
                CombatExecutor.shouldRaiseShield(true, true, false, null, meleeAimingSkeleton, 0.95f, 20.0f, 7.0f));
        assertTrue("Still raise shield in melee reach if an arrow is actually mid-flight",
                CombatExecutor.shouldRaiseShield(true, true, false, incomingArrow, meleeAimingSkeleton, 1.0f, 20.0f, 7.0f));
    }

    @Test
    public void survivalGearDetectsImminentFatalFallsAccurately() {
        assertFalse("Short 5-block fall at full HP is not fatal",
                SurvivalGearBehavior.isImminentFatalFall(5.0, 20.0f, false, false));
        assertTrue("22-block fall at 18 HP is fatal -> trigger Totem",
                SurvivalGearBehavior.isImminentFatalFall(22.0, 18.0f, false, false));
        assertTrue("10-block fall at 6 HP is fatal -> trigger Totem",
                SurvivalGearBehavior.isImminentFatalFall(10.0, 6.0f, false, false));
        assertFalse("Elytra gliding does not trigger fatal fall Totem",
                SurvivalGearBehavior.isImminentFatalFall(30.0, 10.0f, true, false));
        assertFalse("Falling into water does not trigger fatal fall Totem",
                SurvivalGearBehavior.isImminentFatalFall(30.0, 10.0f, false, true));
    }
}
