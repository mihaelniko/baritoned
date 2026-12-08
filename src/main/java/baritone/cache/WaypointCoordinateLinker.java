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

package baritone.cache;

import baritone.api.utils.BetterBlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;

import java.util.Optional;

/**
 * Pure Overworld &lt;-&gt; Nether 8:1 coordinate linking helper for Waypoints 2.0.
 */
public final class WaypointCoordinateLinker {

    public static final class LinkedCoord {
        public final ResourceKey<Level> targetDimension;
        public final String targetDimensionName;
        public final BetterBlockPos position;

        public LinkedCoord(ResourceKey<Level> targetDimension, String targetDimensionName, BetterBlockPos position) {
            this.targetDimension = targetDimension;
            this.targetDimensionName = targetDimensionName;
            this.position = position;
        }
    }

    private WaypointCoordinateLinker() {
    }

    /**
     * Converts Overworld coordinates to Nether coordinates using exact floor division by 8.
     */
    public static BetterBlockPos toNether(BetterBlockPos overworldPos) {
        return new BetterBlockPos(
                Math.floorDiv(overworldPos.x, 8),
                overworldPos.y,
                Math.floorDiv(overworldPos.z, 8)
        );
    }

    /**
     * Converts Nether coordinates to Overworld coordinates (8x horizontal scaling).
     */
    public static BetterBlockPos toOverworld(BetterBlockPos netherPos) {
        return new BetterBlockPos(
                netherPos.x * 8,
                netherPos.y,
                netherPos.z * 8
        );
    }

    /**
     * Computes the portal-linked coordinate in the opposite dimension (Overworld &lt;-&gt; Nether),
     * returning {@link Optional#empty()} for End or custom dimensions.
     */
    public static Optional<LinkedCoord> linkForDimension(BetterBlockPos pos, ResourceKey<Level> currentDimension) {
        if (pos == null || currentDimension == null) {
            return Optional.empty();
        }
        if (currentDimension.equals(Level.OVERWORLD)) {
            return Optional.of(new LinkedCoord(Level.NETHER, "the_nether", toNether(pos)));
        }
        if (currentDimension.equals(Level.NETHER)) {
            return Optional.of(new LinkedCoord(Level.OVERWORLD, "overworld", toOverworld(pos)));
        }
        return Optional.empty();
    }
}
