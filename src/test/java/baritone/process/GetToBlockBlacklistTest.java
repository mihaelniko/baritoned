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

import net.minecraft.core.BlockPos;
import org.junit.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class GetToBlockBlacklistTest {

    @Test
    public void bfsRemovesSeedClosestBlockAndAllSixConnectedVeinNeighbors() {
        BlockPos origin = new BlockPos(0, 64, 0);

        // Closest 6-connected vein around (2, 64, 0)
        BlockPos seed = new BlockPos(2, 64, 0);
        BlockPos v1 = new BlockPos(3, 64, 0);
        BlockPos v2 = new BlockPos(3, 65, 0);
        BlockPos v3 = new BlockPos(3, 65, 1);
        BlockPos v4 = new BlockPos(2, 65, 1);

        // Diagonal-only block (NOT 6-connected) and distant vein (must remain!)
        BlockPos diagonal = new BlockPos(4, 66, 2);
        BlockPos distant1 = new BlockPos(20, 64, 20);
        BlockPos distant2 = new BlockPos(21, 64, 20);

        List<BlockPos> known = new ArrayList<>(List.of(
                distant1, v3, diagonal, seed, v4, distant2, v1, v2
        ));

        List<BlockPos> blacklisted = GetToBlockProcess.extractClosestVein(origin, known);

        assertEquals(Set.of(seed, v1, v2, v3, v4), new HashSet<>(blacklisted));
        assertFalse("Seed closest block must be removed from knownLocations", known.contains(seed));
        assertEquals(Set.of(diagonal, distant1, distant2), new HashSet<>(known));

        // Second call removes the next closest block (diagonal), leaving the distant vein
        List<BlockPos> second = GetToBlockProcess.extractClosestVein(origin, known);
        assertEquals(List.of(diagonal), second);
        assertEquals(Set.of(distant1, distant2), new HashSet<>(known));

        // Third call removes the entire distant vein
        List<BlockPos> third = GetToBlockProcess.extractClosestVein(origin, known);
        assertEquals(Set.of(distant1, distant2), new HashSet<>(third));
        assertTrue(known.isEmpty());
    }
}
