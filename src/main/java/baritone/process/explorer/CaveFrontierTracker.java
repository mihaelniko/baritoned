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

package baritone.process.explorer;

import baritone.behavior.human.HumanVision;
import baritone.utils.BlockStateInterface;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import java.util.Optional;

/**
 * Pure, headless-testable cave frontier tracker for {@link baritone.process.RealisticExplorerProcess}.
 * <p>
 * Tracks explored {@code 4x4x4} voxel cells, scans visible open walkable cave spaces around the
 * player (requiring line of sight via {@link HumanVision}), scores unvisited corridors by open
 * unvisited volume, forward continuity, and safe footing, and blacklists dead ends.
 */
public final class CaveFrontierTracker {

    private final LongOpenHashSet visitedCells = new LongOpenHashSet();
    private final LongOpenHashSet blacklistedCells = new LongOpenHashSet();

    public static long cellKey(int x, int y, int z) {
        return BlockPos.asLong(x >> 2, y >> 2, z >> 2);
    }

    public void clear() {
        visitedCells.clear();
        blacklistedCells.clear();
    }

    public void markVisited(BlockPos feet) {
        int cx = feet.getX() >> 2;
        int cy = feet.getY() >> 2;
        int cz = feet.getZ() >> 2;
        for (int dx = -1; dx <= 1; dx++) {
            for (int dy = -1; dy <= 1; dy++) {
                for (int dz = -1; dz <= 1; dz++) {
                    visitedCells.add(BlockPos.asLong(cx + dx, cy + dy, cz + dz));
                }
            }
        }
    }

    public void blacklist(BlockPos pos) {
        if (pos != null) {
            blacklistedCells.add(cellKey(pos.getX(), pos.getY(), pos.getZ()));
        }
    }

    public boolean isVisited(int x, int y, int z) {
        return visitedCells.contains(cellKey(x, y, z));
    }

    public boolean isBlacklisted(int x, int y, int z) {
        return blacklistedCells.contains(cellKey(x, y, z));
    }

    public int visitedCellCount() {
        return visitedCells.size();
    }

    /**
     * Scans visible open cave floor positions within {@code radius} blocks of {@code playerFeet}
     * and returns the highest-scoring unvisited frontier.
     */
    public Optional<BlockPos> findNextFrontier(
            BlockStateInterface bsi,
            BlockPos playerFeet,
            double headingX,
            double headingZ,
            int radius
    ) {
        if (bsi == null || playerFeet == null) {
            return Optional.empty();
        }
        markVisited(playerFeet);

        Vec3 eye = new Vec3(playerFeet.getX() + 0.5, playerFeet.getY() + 1.62, playerFeet.getZ() + 0.5);
        double hLen = Math.hypot(headingX, headingZ);
        double hx = hLen > 1e-4 ? headingX / hLen : 0.0;
        double hz = hLen > 1e-4 ? headingZ / hLen : 0.0;

        int r = Math.max(6, Math.min(28, radius));
        int step = 2; // sample every 2 blocks for speed while hitting every corridor
        BlockPos bestPos = null;
        double bestScore = Double.NEGATIVE_INFINITY;

        for (int dx = -r; dx <= r; dx += step) {
            for (int dz = -r; dz <= r; dz += step) {
                int distSqXZ = dx * dx + dz * dz;
                if (distSqXZ < 25 || distSqXZ > r * r) {
                    continue;
                }
                int x = playerFeet.getX() + dx;
                int z = playerFeet.getZ() + dz;
                for (int dy = -8; dy <= 8; dy += step) {
                    int y = playerFeet.getY() + dy;
                    long ck = cellKey(x, y, z);
                    if (visitedCells.contains(ck) || blacklistedCells.contains(ck)) {
                        continue;
                    }
                    if (!isSafeWalkableCaveSpot(bsi, x, y, z)) {
                        continue;
                    }
                    Vec3 candCenter = new Vec3(x + 0.5, y + 1.0, z + 0.5);
                    if (!HumanVision.hasLineOfSight(bsi, eye, candCenter, new BlockPos(x, y, z))) {
                        continue;
                    }

                    // Score: unvisited surrounding open space + forward heading alignment - vertical climb penalty
                    int unvisitedAir = countUnvisitedOpenNeighbors(bsi, x, y, z);
                    double dist = Math.sqrt(distSqXZ + dy * dy);
                    double forwardDot = dist > 1e-4 ? (dx * hx + dz * hz) / dist : 0.0;
                    double score = unvisitedAir * 3.0 + dist * 0.4 + forwardDot * 6.0 - Math.abs(dy) * 0.8;
                    if (score > bestScore) {
                        bestScore = score;
                        bestPos = new BlockPos(x, y, z);
                    }
                }
            }
        }
        return Optional.ofNullable(bestPos);
    }

    private boolean isSafeWalkableCaveSpot(BlockStateInterface bsi, int x, int y, int z) {
        BlockState feet = bsi.get0(x, y, z);
        BlockState head = bsi.get0(x, y + 1, z);
        BlockState floor = bsi.get0(x, y - 1, z);
        if (!feet.isAir() || !head.isAir()) {
            return false;
        }
        if (floor.isAir() || floor.is(Blocks.LAVA) || floor.is(Blocks.MAGMA_BLOCK) || floor.is(Blocks.WATER)) {
            return false;
        }
        return floor.isSolidRender();
    }

    private int countUnvisitedOpenNeighbors(BlockStateInterface bsi, int x, int y, int z) {
        int count = 0;
        for (int ox = -2; ox <= 2; ox += 2) {
            for (int oz = -2; oz <= 2; oz += 2) {
                if (ox == 0 && oz == 0) {
                    continue;
                }
                int nx = x + ox;
                int nz = z + oz;
                if (!visitedCells.contains(cellKey(nx, y, nz)) && bsi.get0(nx, y, nz).isAir()) {
                    count++;
                }
            }
        }
        return count;
    }
}
