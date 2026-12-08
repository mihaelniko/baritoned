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

package baritone.api.cache;

import baritone.api.utils.BetterBlockPos;
import org.junit.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class WaypointContractTest {

    @Test
    public void equalWaypointsWithDifferentTimestampsShareHashCodeAndDeduplicateInHashSet() {
        BetterBlockPos pos = new BetterBlockPos(120, 64, -45);
        Waypoint earlier = new Waypoint("home", IWaypoint.Tag.USER, pos, 1_000_000L);
        Waypoint later = new Waypoint("home", IWaypoint.Tag.USER, pos, 2_000_000L);

        assertEquals(earlier, later);
        assertEquals(later, earlier);
        assertEquals(earlier.hashCode(), later.hashCode());

        Set<IWaypoint> set = new HashSet<>();
        assertTrue(set.add(earlier));
        assertFalse(set.add(later));
        assertEquals(1, set.size());
        assertTrue(set.contains(later));

        assertTrue(set.remove(later));
        assertTrue(set.isEmpty());
    }
}
