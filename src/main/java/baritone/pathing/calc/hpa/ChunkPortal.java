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
 * A traversable portal along one of the four 16-block borders of a chunk.
 */
public final class ChunkPortal {

    public static final byte SIDE_NORTH = 0; // local z = 0, neighbor chunkZ - 1
    public static final byte SIDE_SOUTH = 1; // local z = 15, neighbor chunkZ + 1
    public static final byte SIDE_WEST = 2;  // local x = 0, neighbor chunkX - 1
    public static final byte SIDE_EAST = 3;  // local x = 15, neighbor chunkX + 1

    public final int localIdx;
    public final int chunkX;
    public final int chunkZ;
    public final byte side;
    /** World coordinates of the representative standing feet position of this portal. */
    public final int x;
    public final int y;
    public final int z;
    /** Inclusive world coordinate span along the border axis (world X for N/S, world Z for W/E). */
    public final int spanMin;
    public final int spanMax;
    /** Whether this portal sits in water rather than on dry walkable terrain. */
    public final boolean inWater;

    public ChunkPortal(int localIdx, int chunkX, int chunkZ, byte side, int x, int y, int z, int spanMin, int spanMax, boolean inWater) {
        this.localIdx = localIdx;
        this.chunkX = chunkX;
        this.chunkZ = chunkZ;
        this.side = side;
        this.x = x;
        this.y = y;
        this.z = z;
        this.spanMin = spanMin;
        this.spanMax = spanMax;
        this.inWater = inWater;
    }

    public static byte oppositeSide(byte side) {
        switch (side) {
            case SIDE_NORTH:
                return SIDE_SOUTH;
            case SIDE_SOUTH:
                return SIDE_NORTH;
            case SIDE_WEST:
                return SIDE_EAST;
            case SIDE_EAST:
            default:
                return SIDE_WEST;
        }
    }

    public static int neighborDx(byte side) {
        return side == SIDE_WEST ? -1 : (side == SIDE_EAST ? 1 : 0);
    }

    public static int neighborDz(byte side) {
        return side == SIDE_NORTH ? -1 : (side == SIDE_SOUTH ? 1 : 0);
    }

    public boolean spansOverlap(ChunkPortal other) {
        return this.spanMin <= other.spanMax + 1 && other.spanMin <= this.spanMax + 1;
    }

    @Override
    public String toString() {
        return "ChunkPortal{chunk=(" + chunkX + "," + chunkZ + "), side=" + side + ", pos=(" + x + "," + y + "," + z + "), span=[" + spanMin + ".." + spanMax + "]}";
    }
}
