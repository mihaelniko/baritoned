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

import org.junit.Test;

import java.util.Arrays;
import java.util.Random;

import static org.junit.Assert.*;

public class SprintJumpTest {

    // steady state ground sprint: v = (v + 0.13 * 0.98) * 0.546
    private static final double ACCEL = 0.13 * 0.98, SPRINT = ACCEL * SprintJump.GROUND_FRICTION / (1 - SprintJump.GROUND_FRICTION);

    private static Double plan(double... floors) {
        return new SprintJump(floors, 1, ACCEL).plan(0, SPRINT);
    }

    @Test
    public void fullSendOnFlatGround() {
        SprintJump jump = new SprintJump(new double[]{0, 0, 0, 0, 0, 0}, 1, ACCEL);
        assertTrue(jump.safe(jump.jump(0, SPRINT, Double.NaN)));
        assertTrue(Double.isNaN(plan(0, 0, 0, 0, 0, 0)));
        assertNull(plan(0, 0, 0)); // lands past the runway
        assertNotNull(new SprintJump(new double[]{0, 0, 0, 0, 0}, Math.sqrt(2), ACCEL).plan(0, SPRINT));
    }

    @Test
    public void stepsAndHills() {
        assertTrue(Double.isNaN(plan(0, 0, 1, 1, 1, 1)));
        assertNull(plan(0, 0, 1, 2, 2, 2)); // two steps in a row is a wall
        assertNull(plan(0, -2, -2, -2, -2, -2, -2)); // 1.25 up then 2 down is past the 3 block safe fall
    }

    @Test
    public void brakesOntoTheFirstStepOfAHill() {
        SprintJump jump = new SprintJump(new double[]{0, 0, -1, -1, -2, -2, -2, -2}, 1, ACCEL);
        double target = jump.plan(0, SPRINT);
        assertFalse(Double.isNaN(target));
        assertEquals(-1, jump.jump(0, SPRINT, target).y(), 1e-9);
    }

    @Test
    public void setsUpTheNextHopToPopAStep() {
        // full send clips the step face and landing right in front of it leaves nothing to pop it with, so brake onto
        // cell 2 and come down still moving, from where the next hop clears the step
        SprintJump jump = new SprintJump(new double[]{0, 0, 0, 0, 1, 1, 1, 1, 1, 1}, 1, ACCEL);
        assertNull(jump.jump(0, SPRINT, Double.NaN));
        assertEquals(2, jump.plan(0, SPRINT), 1e-9);
        SprintJump.Landing landing = jump.jump(0, SPRINT, 2);
        SprintJump next = new SprintJump(new double[]{0, 0, 1, 1, 1, 1, 1, 1}, 1, ACCEL);
        assertTrue(next.safe(next.jump(landing.s() - 2, landing.v(), Double.NaN)));
    }

    /**
     * Exact reference copy of the original O(T^2) recursive SprintJump simulator to verify 100% mathematical equivalence.
     */
    private static final class ReferenceSprintJump {
        private static final double JUMP = 0.42, GRAVITY = 0.08, SAFE_FALL = 3, EPS = 1e-6;
        private static final double FLAT_PACE = 0.28, SLOW_PACE = 0.15;
        private static final double[] MARGINS = {0.85, 1, 1.15};
        private static final double BRAKE_THEN_PUSH = Double.NEGATIVE_INFINITY;

        private final double[] floors;
        private final double spacing, halfWidth, groundAccel;

        ReferenceSprintJump(double[] floors, double spacing, double groundAccel) {
            this.floors = floors;
            this.spacing = spacing;
            this.halfWidth = 0.3 * spacing;
            this.groundAccel = groundAccel;
        }

        Double plan(double s, double v) {
            boolean climb = stepUpAhead(0);
            Double chained = climb ? choose(s, v, MARGINS, true) : null;
            return chained != null || climb && canHop(s, v, MARGINS, true, 1) ? chained : choose(s, v, MARGINS, false);
        }

        private Double choose(double s, double v, double[] margins, boolean chain) {
            if (works(s, v, margins, Double.NaN, chain)) {
                return Double.NaN;
            }
            SprintJump.Landing full = jump(s, v, Double.NaN);
            for (int k = floors.length - 1; k >= 1; k--) {
                if ((full == null || k * spacing <= full.s() + spacing / 2) && works(s, v, margins, k * spacing, chain)) {
                    return k * spacing;
                }
            }
            return null;
        }

        private boolean works(double s, double v, double[] margins, double target, boolean chain) {
            for (double margin : margins) {
                SprintJump.Landing l = jump(s, v * margin, target);
                if (!safe(l) || !Double.isNaN(target) && l.s() - s < (l.y() < -EPS || chain ? SLOW_PACE : FLAT_PACE) * l.ticks()) {
                    return false;
                }
            }
            return !chain || chains(jump(s, v, target));
        }

        private boolean chains(SprintJump.Landing l) {
            int cell = (int) Math.round(l.s() / spacing);
            if (!stepUpAhead(cell)) {
                return true;
            }
            double[] next = new double[floors.length - cell];
            Arrays.setAll(next, i -> floors[cell + i] - l.y());
            return new ReferenceSprintJump(next, spacing, groundAccel).canHop(l.s() - cell * spacing, l.v(), new double[]{1}, false, 0);
        }

        private boolean canHop(double s, double v, double[] margins, boolean chain, int from) {
            for (int wait = 0; wait <= 2 && highest(s) <= EPS; wait++) {
                if (wait >= from && choose(s, v, margins, chain) != null) {
                    return true;
                }
                s += v + groundAccel;
                v = (v + groundAccel) * SprintJump.GROUND_FRICTION;
            }
            return false;
        }

        private boolean stepUpAhead(int cell) {
            for (int k = cell + 1; k < floors.length; k++) {
                if (floors[k] > floors[cell] + EPS) {
                    return true;
                }
            }
            return false;
        }

        SprintJump.Landing jump(double s, double v, double target) {
            return fly(s, v + SprintJump.JUMP_BOOST, 0, JUMP, 0, true, target);
        }

        private SprintJump.Landing fly(double s, double v, double y, double vy, double apex, boolean jumping, double target) {
            boolean committed = false;
            for (int tick = 0; tick < SprintJump.MAX_TICKS; tick++) {
                boolean jumpTick = jumping && tick == 0;
                int throttle = jumpTick ? 0 : target == BRAKE_THEN_PUSH ? (tick == 0 ? -1 : 1) : throttle(s, v, y, vy, apex, target, committed);
                committed = throttle > 0;
                double disp = v + (jumpTick ? groundAccel : SprintJump.AIR_ACCEL * throttle);
                y += vy;
                apex = Math.max(apex, y);
                boolean landed = vy < 0 && y <= highest(s) + EPS;
                y = landed ? highest(s) : y;
                s += disp;
                if (highest(s) > y + EPS) {
                    return null;
                }
                if (landed) {
                    return new SprintJump.Landing(s, y, apex, disp * SprintJump.AIR_FRICTION, tick + 1);
                }
                v = disp * (jumpTick ? SprintJump.GROUND_FRICTION : SprintJump.AIR_FRICTION);
                vy = (vy - GRAVITY) * 0.98;
            }
            return null;
        }

        private int throttle(double s, double v, double y, double vy, double apex, double target, boolean committed) {
            if (Double.isNaN(target) || committed) {
                return 1;
            }
            SprintJump.Landing late = fly(s, v, y, vy, apex, false, BRAKE_THEN_PUSH);
            return late == null || late.s() >= target ? -1 : 1;
        }

        private boolean safe(SprintJump.Landing l) {
            if (l == null || l.apex() - l.y() >= SAFE_FALL) {
                return false;
            }
            int cell = (int) Math.round(l.s() / spacing);
            return cell >= 0 && cell < floors.length && Math.abs(floors[cell] - l.y()) < EPS
                    && highest(l.s() + Math.max(0, l.v()) / (1 - SprintJump.GROUND_FRICTION)) != Double.POSITIVE_INFINITY;
        }

        private double highest(double s) {
            double top = Double.NEGATIVE_INFINITY;
            for (int k = (int) Math.floor((s - halfWidth) / spacing - 0.5) + 1; k <= Math.ceil((s + halfWidth) / spacing + 0.5) - 1; k++) {
                if (k >= floors.length) {
                    return Double.POSITIVE_INFINITY;
                }
                top = Math.max(top, floors[Math.max(k, 0)]);
            }
            return top;
        }
    }

    private static void assertLandingEqual(String label, SprintJump.Landing expected, SprintJump.Landing actual) {
        if (expected == null) {
            assertNull(label + " expected null but got " + actual, actual);
            return;
        }
        assertNotNull(label + " expected " + expected + " but got null", actual);
        assertEquals(label + " ticks", expected.ticks(), actual.ticks());
        assertEquals(label + " s", expected.s(), actual.s(), 1e-12);
        assertEquals(label + " y", expected.y(), actual.y(), 1e-12);
        assertEquals(label + " apex", expected.apex(), actual.apex(), 1e-12);
        assertEquals(label + " v", expected.v(), actual.v(), 1e-12);
    }

    @Test
    public void brakeTablePlannerMatchesReferenceSimulatorExhaustively() {
        double[][] curatedRunways = {
                {0, 0, 0},
                {0, 0, 0, 0},
                {0, 0, 0, 0, 0},
                {0, 0, 0, 0, 0, 0},
                {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0},
                {0, 0, 1, 1, 1, 1},
                {0, 0, 1, 2, 2, 2},
                {0, 0, 0, 0, 1, 1, 1, 1, 1, 1},
                {0, 0, -1, -1, -2, -2, -2, -2},
                {0, -1, -1, -1, 0, 0, 1, 1, 1, 1},
                {0, 0, 1, 1, 0, 0, -1, -1, -1, 0},
                {0, -2, -2, -2, -2, -2, -2},
                {0, 1, 1, 1, 1, 1}, // immediate wall-clip
                {0, 0, 0, 1, 2, 3, 3, 3, 3}
        };
        double[] spacings = {1.0, Math.sqrt(2.0)};
        double[] offsets = {-0.3, 0.0, 0.25};
        double[] speeds = {0.10, 0.20, SPRINT, SPRINT * 1.15};

        for (double[] floors : curatedRunways) {
            for (double spacing : spacings) {
                SprintJump fast = new SprintJump(floors, spacing, ACCEL);
                ReferenceSprintJump ref = new ReferenceSprintJump(floors, spacing, ACCEL);
                for (double s0 : offsets) {
                    for (double v0 : speeds) {
                        Double expPlan = ref.plan(s0, v0);
                        Double actPlan = fast.plan(s0, v0);
                        assertEquals("plan mismatch on " + Arrays.toString(floors) + " spacing=" + spacing + " s=" + s0 + " v=" + v0,
                                expPlan, actPlan);

                        assertLandingEqual("jump(NaN)", ref.jump(s0, v0, Double.NaN), fast.jump(s0, v0, Double.NaN));
                        for (int k = 1; k < floors.length; k++) {
                            double target = k * spacing;
                            assertLandingEqual("jump(" + target + ")", ref.jump(s0, v0, target), fast.jump(s0, v0, target));
                        }
                    }
                }
            }
        }

        // Randomized stepped & flat runways (200 random profiles)
        Random rng = new Random(20261208L);
        for (int trial = 0; trial < 200; trial++) {
            int len = 3 + rng.nextInt(SprintJump.MAX_RUNWAY - 1);
            double[] floors = new double[len];
            boolean flat = (trial % 4) == 0;
            for (int i = 1; i < len; i++) {
                if (flat) {
                    floors[i] = 0.0;
                } else {
                    int delta = rng.nextInt(3) - 1; // -1, 0, +1 step
                    floors[i] = floors[i - 1] + delta;
                }
            }
            double spacing = (trial % 3 == 0 && flat) ? Math.sqrt(2.0) : 1.0;
            double s0 = (rng.nextDouble() - 0.5) * 0.6;
            double v0 = 0.05 + rng.nextDouble() * 0.30;

            SprintJump fast = new SprintJump(floors, spacing, ACCEL);
            ReferenceSprintJump ref = new ReferenceSprintJump(floors, spacing, ACCEL);

            assertEquals("random plan trial=" + trial + " floors=" + Arrays.toString(floors),
                    ref.plan(s0, v0), fast.plan(s0, v0));
            assertLandingEqual("random jump(NaN) trial=" + trial,
                    ref.jump(s0, v0, Double.NaN), fast.jump(s0, v0, Double.NaN));
            for (int k = 1; k < len; k++) {
                assertLandingEqual("random jump(" + k + ") trial=" + trial,
                        ref.jump(s0, v0, k * spacing), fast.jump(s0, v0, k * spacing));
            }
        }
    }
}
