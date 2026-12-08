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

package baritone.process.mine;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;

import java.util.*;
import java.util.function.Consumer;

/**
 * Deterministic strip-mine lattice planner, MC {@code 26.3} triangular ore Y-distribution lookup,
 * and incremental boundary-shell voxel scanner for {@link baritone.process.MineProcess}.
 */
public final class StripMinePlanner {

    private static final Map<Block, Integer> OPTIMAL_ORE_Y = new IdentityHashMap<>();

    static {
        OPTIMAL_ORE_Y.put(Blocks.DIAMOND_ORE, -59);
        OPTIMAL_ORE_Y.put(Blocks.DEEPSLATE_DIAMOND_ORE, -59);
        OPTIMAL_ORE_Y.put(Blocks.REDSTONE_ORE, -59);
        OPTIMAL_ORE_Y.put(Blocks.DEEPSLATE_REDSTONE_ORE, -59);
        OPTIMAL_ORE_Y.put(Blocks.GOLD_ORE, -16);
        OPTIMAL_ORE_Y.put(Blocks.DEEPSLATE_GOLD_ORE, -16);
        OPTIMAL_ORE_Y.put(Blocks.LAPIS_ORE, 0);
        OPTIMAL_ORE_Y.put(Blocks.DEEPSLATE_LAPIS_ORE, 0);
        OPTIMAL_ORE_Y.put(Blocks.ANCIENT_DEBRIS, 15);
        OPTIMAL_ORE_Y.put(Blocks.NETHER_GOLD_ORE, 15);
        OPTIMAL_ORE_Y.put(Blocks.IRON_ORE, 16);
        OPTIMAL_ORE_Y.put(Blocks.DEEPSLATE_IRON_ORE, 16);
        OPTIMAL_ORE_Y.put(Blocks.COPPER_ORE, 48);
        OPTIMAL_ORE_Y.put(Blocks.DEEPSLATE_COPPER_ORE, 48);
        OPTIMAL_ORE_Y.put(Blocks.NETHER_QUARTZ_ORE, 64);
        OPTIMAL_ORE_Y.put(Blocks.COAL_ORE, 96);
        OPTIMAL_ORE_Y.put(Blocks.DEEPSLATE_COAL_ORE, 96);
        OPTIMAL_ORE_Y.put(Blocks.EMERALD_ORE, 128);
        OPTIMAL_ORE_Y.put(Blocks.DEEPSLATE_EMERALD_ORE, 128);
    }

    private final BlockPos origin;
    private final int targetY;
    private final int laneSpacing;
    private final int stripLength;

    private int laneIndex = 0;
    private int segmentIndex = 0; // 0 = advance to far end, 1 = shift to next lane, 2 = return to start, 3 = shift to next lane
    private BlockPos currentWaypoint;

    public StripMinePlanner(BlockPos origin, int targetY, int laneSpacing, int stripLength) {
        this.origin = origin.immutable();
        this.targetY = targetY;
        this.laneSpacing = Math.max(2, laneSpacing);
        this.stripLength = Math.max(12, stripLength);
        this.currentWaypoint = new BlockPos(origin.getX() + this.stripLength, this.targetY, origin.getZ());
    }

    /**
     * Returns the optimal Minecraft {@code 26.3} Y-level for the given target ore blocks, or
     * {@code fallbackY} if none of the blocks have a known ore Y distribution.
     */
    public static int optimalTargetY(Collection<Block> targetBlocks, int fallbackY) {
        if (targetBlocks == null || targetBlocks.isEmpty()) {
            return fallbackY;
        }
        List<Integer> ys = new ArrayList<>();
        for (Block b : targetBlocks) {
            Integer y = OPTIMAL_ORE_Y.get(b);
            if (y != null) {
                ys.add(y);
            }
        }
        if (ys.isEmpty()) {
            return fallbackY;
        }
        Collections.sort(ys);
        return ys.get(ys.size() / 2);
    }

    public int getTargetY() {
        return targetY;
    }

    public BlockPos currentWaypoint() {
        return currentWaypoint;
    }

    /**
     * Advances to the next parallel boustrophedon strip waypoint once {@code playerFeet} reaches
     * within 2 blocks horizontally and 2 blocks vertically of {@link #currentWaypoint()}.
     */
    public BlockPos advanceIfReached(BlockPos playerFeet) {
        if (Math.abs(playerFeet.getX() - currentWaypoint.getX()) <= 2
                && Math.abs(playerFeet.getZ() - currentWaypoint.getZ()) <= 2
                && Math.abs(playerFeet.getY() - currentWaypoint.getY()) <= 2) {
            advanceWaypoint();
        }
        return currentWaypoint;
    }

    public BlockPos advanceWaypoint() {
        segmentIndex = (segmentIndex + 1) & 3;
        if (segmentIndex == 1 || segmentIndex == 3) {
            laneIndex++;
        }
        int z = origin.getZ() + laneIndex * laneSpacing;
        int x;
        switch (segmentIndex) {
            case 0:
            case 1:
                x = origin.getX() + stripLength;
                break;
            default:
                x = origin.getX();
                break;
        }
        currentWaypoint = new BlockPos(x, targetY, z);
        return currentWaypoint;
    }

    /**
     * Visits ONLY the newly entered boundary voxels of the {@code [-radius, +radius]^3} cube
     * centered at {@code curr} relative to {@code prev}. Falls back to visiting the full cube when
     * {@code prev == null} or the player moved more than 3 blocks on any axis.
     *
     * @return number of voxel coordinates visited
     */
    public static int visitBoundaryShell(BlockPos prev, BlockPos curr, int radius, Consumer<BlockPos> visitor) {
        int cx = curr.getX();
        int cy = curr.getY();
        int cz = curr.getZ();

        boolean fullScan = prev == null
                || Math.abs(cx - prev.getX()) > 3
                || Math.abs(cy - prev.getY()) > 3
                || Math.abs(cz - prev.getZ()) > 3;

        int minX = cx - radius;
        int maxX = cx + radius;
        int minY = cy - radius;
        int maxY = cy + radius;
        int minZ = cz - radius;
        int maxZ = cz + radius;

        int count = 0;
        if (fullScan) {
            for (int x = minX; x <= maxX; x++) {
                for (int y = minY; y <= maxY; y++) {
                    for (int z = minZ; z <= maxZ; z++) {
                        visitor.accept(new BlockPos(x, y, z));
                        count++;
                    }
                }
            }
            return count;
        }

        int pMinX = prev.getX() - radius;
        int pMaxX = prev.getX() + radius;
        int pMinY = prev.getY() - radius;
        int pMaxY = prev.getY() + radius;
        int pMinZ = prev.getZ() - radius;
        int pMaxZ = prev.getZ() + radius;

        if (cx == prev.getX() && cy == prev.getY() && cz == prev.getZ()) {
            return 0;
        }

        for (int x = minX; x <= maxX; x++) {
            boolean newX = x < pMinX || x > pMaxX;
            for (int y = minY; y <= maxY; y++) {
                boolean newXY = newX || y < pMinY || y > pMaxY;
                for (int z = minZ; z <= maxZ; z++) {
                    if (newXY || z < pMinZ || z > pMaxZ) {
                        visitor.accept(new BlockPos(x, y, z));
                        count++;
                    }
                }
            }
        }
        return count;
    }
}
