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

package baritone.api.pathing.goals;

import baritone.process.BuilderProcess;
import baritone.process.MineProcess;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.Random;

import static org.junit.Assert.*;

public class GoalCompositeSpatialTest {

    @BeforeClass
    public static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static boolean linearIsInGoal(Goal[] goals, int x, int y, int z) {
        for (Goal g : goals) {
            if (g.isInGoal(x, y, z)) {
                return true;
            }
        }
        return false;
    }

    private static double linearHeuristic(Goal[] goals, int x, int y, int z) {
        double min = Double.MAX_VALUE;
        for (Goal g : goals) {
            min = Math.min(min, g.heuristic(x, y, z));
        }
        return min;
    }

    private static Goal[] generateMixedGoals(int count, long seed) {
        Random rng = new Random(seed);
        Goal[] goals = new Goal[count];
        for (int i = 0; i < count; i++) {
            int x = rng.nextInt(400) - 200;
            int y = rng.nextInt(160) - 40;
            int z = rng.nextInt(400) - 200;
            BlockPos pos = new BlockPos(x, y, z);
            int kind = i % 10;
            goals[i] = switch (kind) {
                case 0 -> new GoalBlock(x, y, z);
                case 1 -> new GoalTwoBlocks(x, y, z);
                case 2 -> new GoalGetToBlock(pos);
                case 3 -> new GoalNear(pos, 1 + rng.nextInt(5));
                case 4 -> new GoalXZ(x, z);
                case 5 -> new BuilderProcess.GoalPlace(pos);
                case 6 -> new BuilderProcess.GoalAdjacent(pos, pos.east(), (i & 1) == 0);
                case 7 -> new BuilderProcess.GoalBreak(pos);
                case 8 -> new MineProcess.GoalThreeBlocks(pos);
                default -> {
                    if (i % 20 == 9) {
                        // Custom anonymous Goal (must fall back to linear evaluation)
                        final int tx = x, ty = y, tz = z;
                        yield new Goal() {
                            @Override
                            public boolean isInGoal(int qx, int qy, int qz) {
                                return qx == tx && qy == ty && qz == tz;
                            }

                            @Override
                            public double heuristic(int qx, int qy, int qz) {
                                return 500.0 + GoalBlock.calculate(qx - tx, qy - ty, qz - tz);
                            }
                        };
                    } else {
                        // Subclass of GoalBlock overriding heuristic() — must NOT be mis-indexed!
                        yield new GoalBlock(x, y, z) {
                            @Override
                            public double heuristic(int qx, int qy, int qz) {
                                return -5000.0 + super.heuristic(qx, qy, qz);
                            }
                        };
                    }
                }
            };
        }
        return goals;
    }

    @Test
    public void fuzzMixedGoalCompositesMatchLinearScanExactly() {
        int[] sizes = {50, 250, 1_500};
        for (int size : sizes) {
            Goal[] goals = generateMixedGoals(size, 10_000L + size);
            GoalComposite composite = new GoalComposite(goals);
            Random rng = new Random(99_000L + size);

            // 1,000 random + boundary query points (including exact targets, offsets, above/below AABB, and extreme Y)
            for (int q = 0; q < 1_000; q++) {
                int qx, qy, qz;
                if (q < 300) {
                    // Near or directly on an existing goal's position
                    Goal pick = goals[rng.nextInt(goals.length)];
                    if (pick instanceof ISpatialGoal sg) {
                        qx = sg.spatialMinX() + rng.nextInt(5) - 2;
                        qy = sg.spatialMinY() + rng.nextInt(5) - 2;
                        qz = sg.spatialMinZ() + rng.nextInt(5) - 2;
                    } else if (pick instanceof GoalXZ gz) {
                        qx = gz.getX() + rng.nextInt(3) - 1;
                        qy = rng.nextInt(100) - 50;
                        qz = gz.getZ() + rng.nextInt(3) - 1;
                    } else {
                        qx = rng.nextInt(500) - 250;
                        qy = rng.nextInt(300) - 100;
                        qz = rng.nextInt(500) - 250;
                    }
                } else if (q < 320) {
                    // Out-of-Y-serialization-range coordinates (|y| >= 2048 must not hash-alias into exactPoints3D!)
                    qx = rng.nextInt(40) - 20;
                    qy = (q % 2 == 0) ? 4096 + rng.nextInt(10) : -4096 - rng.nextInt(10);
                    qz = rng.nextInt(40) - 20;
                } else {
                    qx = rng.nextInt(600) - 300;
                    qy = rng.nextInt(320) - 100;
                    qz = rng.nextInt(600) - 300;
                }

                boolean expectedIn = linearIsInGoal(goals, qx, qy, qz);
                boolean actualIn = composite.isInGoal(qx, qy, qz);
                assertEquals("isInGoal mismatch (size=" + size + ", q=" + q + ", pos=" + qx + "," + qy + "," + qz + ")",
                        expectedIn, actualIn);

                double expectedH = linearHeuristic(goals, qx, qy, qz);
                double actualH = composite.heuristic(qx, qy, qz);
                assertEquals("heuristic mismatch (size=" + size + ", q=" + q + ", pos=" + qx + "," + qy + "," + qz + ")",
                        expectedH, actualH, 1e-9);
            }
        }
    }

    @Test
    public void pureBiasedBuilderGoalsMatchLinearScanBelowAndAbove() {
        // Specifically stress-test GoalPlace & GoalAdjacent (y * 100 bias) when querying strictly below minY and above maxY
        Random rng = new Random(777L);
        Goal[] goals = new Goal[200];
        for (int i = 0; i < 200; i++) {
            BlockPos pos = new BlockPos(rng.nextInt(100) - 50, rng.nextInt(80) - 20, rng.nextInt(100) - 50);
            goals[i] = (i % 2 == 0)
                    ? new BuilderProcess.GoalPlace(pos)
                    : new BuilderProcess.GoalAdjacent(pos, pos.north(), i % 4 == 0);
        }
        GoalComposite composite = new GoalComposite(goals);
        for (int q = 0; q < 500; q++) {
            int qx = rng.nextInt(160) - 80;
            int qy = (q < 150) ? -60 : (q < 300 ? 120 : rng.nextInt(120) - 40);
            int qz = rng.nextInt(160) - 80;
            assertEquals(linearIsInGoal(goals, qx, qy, qz), composite.isInGoal(qx, qy, qz));
            assertEquals(linearHeuristic(goals, qx, qy, qz), composite.heuristic(qx, qy, qz), 1e-9);
        }
    }

    @Test
    public void smallAndEmptyCompositesPreserveEqualityAndFallback() {
        GoalComposite empty = new GoalComposite();
        assertFalse(empty.isInGoal(0, 0, 0));
        assertEquals(Double.MAX_VALUE, empty.heuristic(0, 0, 0), 0.0);
        assertEquals(Double.MAX_VALUE, empty.heuristic(), 0.0);

        Goal[] small = {new GoalBlock(1, 2, 3), new GoalBlock(4, 5, 6)};
        GoalComposite c1 = new GoalComposite(small);
        GoalComposite c2 = new GoalComposite(new GoalBlock(1, 2, 3), new GoalBlock(4, 5, 6));
        assertEquals(c1, c2);
        assertEquals(c1.hashCode(), c2.hashCode());
        assertTrue(c1.isInGoal(1, 2, 3));
        assertFalse(c1.isInGoal(0, 0, 0));

        // Verify out-of-26-bit-X/Z serialization range does not hash-alias into exactPoints3D
        Goal[] originGoals = new Goal[20];
        for (int i = 0; i < 20; i++) {
            originGoals[i] = new GoalBlock(i, 64, 0);
        }
        GoalComposite originComp = new GoalComposite(originGoals);
        assertTrue(originComp.isInGoal(0, 64, 0));
        assertFalse(originComp.isInGoal(1 << 26, 64, 0));
        assertFalse(originComp.isInGoal(0, 64 + 4096, 0));
        assertFalse(originComp.isInGoal(0, 64, 1 << 26));
    }
}
