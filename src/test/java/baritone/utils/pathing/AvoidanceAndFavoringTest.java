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

package baritone.utils.pathing;

import baritone.api.utils.BetterBlockPos;
import it.unimi.dsi.fastutil.longs.Long2DoubleOpenHashMap;
import org.junit.Test;

import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class AvoidanceAndFavoringTest {

    @Test
    public void lazyFavoringMatchesPreviousPathAndSphericalAvoidances() {
        List<BetterBlockPos> previousPath = List.of(
                new BetterBlockPos(10, 64, 10),
                new BetterBlockPos(11, 64, 10),
                new BetterBlockPos(12, 64, 10),
                new BetterBlockPos(30, 64, 30)
        );
        double backtrackCoeff = 0.5;
        List<Avoidance> avoidances = List.of(
                new Avoidance(10, 64, 10, 1.5, 4),
                new Avoidance(12, 64, 10, 2.0, 3)
        );

        Favoring favoring = new Favoring(previousPath, backtrackCoeff, avoidances);
        assertFalse(favoring.isEmpty());

        // Reference eager map matching the legacy behavior
        Long2DoubleOpenHashMap expected = new Long2DoubleOpenHashMap();
        expected.defaultReturnValue(1.0D);
        for (BetterBlockPos pos : previousPath) {
            expected.put(BetterBlockPos.longHash(pos), backtrackCoeff);
        }
        for (Avoidance avoid : avoidances) {
            avoid.applySpherical(expected);
        }

        // Verify exact equivalence over a bounding volume extending outside the aggregate AABB
        for (int x = 4; x <= 18; x++) {
            for (int y = 58; y <= 70; y++) {
                for (int z = 4; z <= 16; z++) {
                    double exp = expected.get(BetterBlockPos.longHash(x, y, z));
                    assertEquals("Mismatch at (" + x + "," + y + "," + z + ")", exp, favoring.calculate(x, y, z), 1e-12);
                }
            }
        }

        // Verify specific points: overlap + previous path = 0.5 * 1.5 * 2.0 = 1.5
        assertEquals(1.5, favoring.calculate(10, 64, 10), 1e-12);
        // Previous path outside AABB still gets backtrack coefficient
        assertEquals(0.5, favoring.calculate(30, 64, 30), 1e-12);
        // Point completely outside both previous path and AABB returns 1.0
        assertEquals(1.0, favoring.calculate(100, 64, 100), 1e-12);
    }

    @Test
    public void isEmptyReflectsBothPreviousPathAndAvoidances() {
        Favoring empty = new Favoring(Collections.emptyList(), 0.5, Collections.emptyList());
        assertTrue(empty.isEmpty());
        assertEquals(1.0, empty.calculate(0, 64, 0), 1e-12);

        Favoring avoidOnly = new Favoring(Collections.emptyList(), 1.0, List.of(new Avoidance(0, 64, 0, 3.0, 2)));
        assertFalse(avoidOnly.isEmpty());
        assertEquals(3.0, avoidOnly.calculate(0, 64, 0), 1e-12);
        assertEquals(3.0, avoidOnly.calculate(2, 64, 0), 1e-12);
        assertEquals(1.0, avoidOnly.calculate(2, 65, 0), 1e-12); // dist^2 = 5 > 4
        assertEquals(1.0, avoidOnly.calculate(50, 64, 50), 1e-12);
    }

    @Test
    public void farApartAvoidancesDoNotOverflowDistanceSquared() {
        Favoring favoring = new Favoring(
                Collections.emptyList(),
                1.0,
                List.of(
                        new Avoidance(0, 64, 0, 2.0, 4),
                        new Avoidance(100_000, 64, 100_000, 3.0, 4)
                )
        );
        // Midpoint is inside aggregate AABB, >46340 blocks from both centers (would overflow 32-bit int dx*dx)
        assertEquals(1.0, favoring.calculate(50_000, 64, 50_000), 1e-12);
        assertEquals(2.0, favoring.calculate(0, 64, 0), 1e-12);
        assertEquals(3.0, favoring.calculate(100_000, 64, 100_000), 1e-12);
    }
}
