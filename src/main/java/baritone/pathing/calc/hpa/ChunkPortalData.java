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

package baritone.pathing.calc.hpa;

/**
 * Immutable HPA* abstract representation of a single 16xHx16 chunk:
 * border portals grouped by side and directed intra-chunk portal-to-portal traversal costs.
 */
public final class ChunkPortalData {

    public static final ChunkPortalData EMPTY = new ChunkPortalData(0, 0, new ChunkPortal[0], new int[5], new float[0]);

    public final int chunkX;
    public final int chunkZ;
    /** All portals sorted by side (NORTH, SOUTH, WEST, EAST). */
    public final ChunkPortal[] portals;
    /** Side slices into {@link #portals}: portals for {@code side} are {@code [sideOffsets[side] .. sideOffsets[side + 1])}. */
    public final int[] sideOffsets;
    /** Directed intra-chunk cost matrix of size {@code P * P}; {@code Float.POSITIVE_INFINITY} if unreachable. */
    public final float[] intraCosts;

    public ChunkPortalData(int chunkX, int chunkZ, ChunkPortal[] portals, int[] sideOffsets, float[] intraCosts) {
        this.chunkX = chunkX;
        this.chunkZ = chunkZ;
        this.portals = portals;
        this.sideOffsets = sideOffsets;
        this.intraCosts = intraCosts;
    }

    public int portalCount() {
        return portals.length;
    }

    public int sideStart(byte side) {
        return sideOffsets[side];
    }

    public int sideEnd(byte side) {
        return sideOffsets[side + 1];
    }

    public float intraCost(int fromIdx, int toIdx) {
        return intraCosts[fromIdx * portals.length + toIdx];
    }
}
