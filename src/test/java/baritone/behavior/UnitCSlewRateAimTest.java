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

package baritone.behavior;

import baritone.api.utils.Rotation;
import org.junit.Test;

import static org.junit.Assert.*;

public class UnitCSlewRateAimTest {

    @Test
    public void boundsVelocityAndAccelerationAndConvergesWithZeroOvershoot() {
        SlewRateController ctrl = new SlewRateController();
        Rotation current = new Rotation(0.0f, 0.0f);
        Rotation target = new Rotation(120.0f, 60.0f);

        double maxYaw = 30.0;
        double maxPitch = 20.0;
        double maxAccel = 12.0;

        float prevYawVel = 0.0f;
        float prevPitchVel = 0.0f;

        for (int tick = 0; tick < 25; tick++) {
            Rotation next = ctrl.step(current, target, maxYaw, maxPitch, maxAccel);
            float dYaw = LookBehavior.shortestAngleDelta(current.getYaw(), next.getYaw(), true);
            float dPitch = next.getPitch() - current.getPitch();

            // Velocity bounds
            assertTrue("Yaw speed exceeded maxYaw: " + dYaw, Math.abs(dYaw) <= maxYaw + 1e-3);
            assertTrue("Pitch speed exceeded maxPitch: " + dPitch, Math.abs(dPitch) <= maxPitch + 1e-3);

            // Acceleration bounds (only checked while not final snap-to-zero)
            if (Math.abs(LookBehavior.shortestAngleDelta(next.getYaw(), target.getYaw(), true)) > 1e-3) {
                assertTrue("Yaw accel exceeded maxAccel: " + (dYaw - prevYawVel),
                        Math.abs(dYaw - prevYawVel) <= maxAccel + 1e-3);
            }
            if (Math.abs(target.getPitch() - next.getPitch()) > 1e-3) {
                assertTrue("Pitch accel exceeded maxAccel: " + (dPitch - prevPitchVel),
                        Math.abs(dPitch - prevPitchVel) <= maxAccel + 1e-3);
            }

            // Zero overshoot: never cross past target
            assertTrue("Yaw overshot target: " + next.getYaw(), next.getYaw() <= target.getYaw() + 1e-3);
            assertTrue("Pitch overshot target: " + next.getPitch(), next.getPitch() <= target.getPitch() + 1e-3);

            prevYawVel = dYaw;
            prevPitchVel = dPitch;
            current = next;
        }

        assertEquals(target.getYaw(), current.getYaw(), 1e-2f);
        assertEquals(target.getPitch(), current.getPitch(), 1e-2f);
    }

    @Test
    public void wrapsAcross180DegreeSeamAlongShortestArc() {
        SlewRateController ctrl = new SlewRateController();
        Rotation current = new Rotation(170.0f, 0.0f);
        Rotation target = new Rotation(-170.0f, 0.0f); // 20 degrees clockwise across +180/-180 seam!

        Rotation step1 = ctrl.step(current, target, 35.0, 25.0, 0.0);
        // Should move +20 degrees to 190 (equivalent to -170), NOT -340 degrees!
        assertEquals(0.0f, Math.abs(LookBehavior.shortestAngleDelta(step1.getYaw(), -170.0f, true)), 1e-3f);
        assertTrue("Continuous unwrapped delta should be +20", Math.abs(step1.getYaw() - 190.0f) < 1e-3f);
    }

    @Test
    public void forkMatchesOriginalDeterministically() {
        SlewRateController a = new SlewRateController();
        Rotation cur = new Rotation(-45.0f, 10.0f);
        Rotation tgt = new Rotation(80.0f, -35.0f);

        cur = a.step(cur, tgt, 25.0, 15.0, 10.0);
        SlewRateController b = a.fork();

        Rotation curA = cur;
        Rotation curB = cur;
        for (int i = 0; i < 8; i++) {
            curA = a.step(curA, tgt, 25.0, 15.0, 10.0);
            curB = b.step(curB, tgt, 25.0, 15.0, 10.0);
            assertEquals(curA.getYaw(), curB.getYaw(), 1e-5f);
            assertEquals(curA.getPitch(), curB.getPitch(), 1e-5f);
        }
    }

    @Test
    public void effectiveRotationRespectsElytraFreeLookWhenFreeLookIsOff() {
        assertTrue(LookBehavior.shouldUseServerRotation(true, false, false));
        assertFalse(LookBehavior.shouldUseServerRotation(false, true, false));
        assertTrue("elytraFreeLook must enable serverRotation while fall-flying even when freeLook=false",
                LookBehavior.shouldUseServerRotation(false, true, true));
        assertFalse(LookBehavior.shouldUseServerRotation(false, false, true));
    }
}
