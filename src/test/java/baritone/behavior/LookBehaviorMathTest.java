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

import org.junit.Test;

import java.util.ArrayDeque;
import java.util.Deque;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class LookBehaviorMathTest {

    @Test
    public void circularYawAverageHandlesNorthSeamWithoutSnappingToZero() {
        Deque<Float> seam = new ArrayDeque<>();
        seam.add(-179.0f);
        seam.add(179.0f);
        float avg = LookBehavior.averageYawCircular(seam, 0.0f);
        assertEquals(180.0f, Math.abs(avg), 1e-3f);

        Deque<Float> slightlyNeg = new ArrayDeque<>();
        slightlyNeg.add(-179.0f);
        slightlyNeg.add(-179.0f);
        slightlyNeg.add(179.0f);
        float avgNeg = LookBehavior.averageYawCircular(slightlyNeg, 0.0f);
        assertTrue("Expected yaw near -179.67, got " + avgNeg, avgNeg < -179.0f && avgNeg > -180.0f);

        Deque<Float> normal = new ArrayDeque<>();
        normal.add(10.0f);
        normal.add(20.0f);
        assertEquals(15.0f, LookBehavior.averageYawCircular(normal, 0.0f), 1e-3f);
    }

    @Test
    public void shortestArcYawDeltaWrapsAcrossSeamWhilePitchDoesNot() {
        assertEquals(2.0f, LookBehavior.shortestAngleDelta(179.0f, -179.0f, true), 1e-5f);
        assertEquals(-2.0f, LookBehavior.shortestAngleDelta(-179.0f, 179.0f, true), 1e-5f);
        assertEquals(0.0f, LookBehavior.shortestAngleDelta(360.0f, 0.0f, true), 1e-5f);

        // Mouse move from +179 to -179 should step ~+2 degrees (to ~181), not -358 degrees
        float movedYaw = LookBehavior.calculateMouseMove(179.0f, -179.0f, true, 0.5);
        assertEquals(181.0f, movedYaw, 0.2f);

        // Pitch stays unwrapped
        assertEquals(-120.0f, LookBehavior.shortestAngleDelta(60.0f, -60.0f, false), 1e-5f);
        float movedPitch = LookBehavior.calculateMouseMove(60.0f, -60.0f, false, 0.5);
        assertEquals(-60.0f, movedPitch, 0.2f);
    }
}
