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
import baritone.behavior.look.ForkableRandom;
import baritone.utils.BlockStateInterface;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import java.util.Optional;

/**
 * Pure, deterministic overland roaming strategy and visible cave-entrance detector for
 * {@link baritone.process.RealisticExplorerProcess}.
 */
public final class SurfaceRoamStrategy {

    private final ForkableRandom rng;
    private double headingRad;
    private BlockPos activeWaypoint;

    public SurfaceRoamStrategy() {
        this(0xCAFE_F00D_1234L);
    }

    public SurfaceRoamStrategy(long seed) {
        this.rng = new ForkableRandom(seed);
        this.headingRad = this.rng.nextDouble() * Math.PI * 2.0;
    }

    public void reset() {
        activeWaypoint = null;
    }

    public BlockPos currentWaypoint() {
        return activeWaypoint;
    }

    /**
     * Picks a scenic reachable surface waypoint {@code 24..44} blocks ahead along an organically
     * drifting heading, preferring elevated dry terrain over deep water or lava.
     */
    public BlockPos chooseNextWaypoint(BlockStateInterface bsi, BlockPos playerFeet) {
        // Gentle organic heading drift (±35°)
        headingRad += (rng.nextDouble() * 2.0 - 1.0) * Math.toRadians(35.0);
        BlockPos best = null;
        double bestScore = Double.NEGATIVE_INFINITY;

        for (int attempt = 0; attempt < 7; attempt++) {
            double angle = headingRad + (attempt - 3) * Math.toRadians(22.0);
            double dist = 24.0 + rng.nextDouble() * 20.0;
            int tx = playerFeet.getX() + (int) Math.round(Math.cos(angle) * dist);
            int tz = playerFeet.getZ() + (int) Math.round(Math.sin(angle) * dist);
            int surfaceY = findSurfaceY(bsi, tx, tz, playerFeet.getY());
            if (surfaceY == Integer.MIN_VALUE) {
                continue;
            }
            BlockState floor = bsi.get0(tx, surfaceY - 1, tz);
            if (floor.is(Blocks.WATER) || floor.is(Blocks.LAVA)) {
                continue;
            }
            double align = Math.cos(angle - headingRad);
            double elevationBonus = Math.min(12.0, Math.max(-12.0, surfaceY - playerFeet.getY())) * 0.4;
            double score = align * 10.0 + elevationBonus;
            if (score > bestScore) {
                bestScore = score;
                best = new BlockPos(tx, surfaceY, tz);
            }
        }

        if (best == null) {
            int tx = playerFeet.getX() + (int) Math.round(Math.cos(headingRad) * 28.0);
            int tz = playerFeet.getZ() + (int) Math.round(Math.sin(headingRad) * 28.0);
            best = new BlockPos(tx, playerFeet.getY(), tz);
        }
        activeWaypoint = best;
        return best;
    }

    public BlockPos advanceIfReached(BlockStateInterface bsi, BlockPos playerFeet) {
        if (activeWaypoint == null
                || (Math.abs(playerFeet.getX() - activeWaypoint.getX()) <= 4
                && Math.abs(playerFeet.getZ() - activeWaypoint.getZ()) <= 4)) {
            return chooseNextWaypoint(bsi, playerFeet);
        }
        return activeWaypoint;
    }

    /**
     * Scans for a visible cave entrance near the surface (walkable air spot with a solid stone/dirt
     * roof overhead and line of sight from the player) so {@code AUTO} mode can naturally descend
     * into discovered caves.
     */
    public static Optional<BlockPos> detectVisibleCaveEntrance(
            BlockStateInterface bsi,
            BlockPos playerFeet,
            int radius
    ) {
        if (bsi == null || playerFeet == null) {
            return Optional.empty();
        }
        Vec3 eye = new Vec3(playerFeet.getX() + 0.5, playerFeet.getY() + 1.62, playerFeet.getZ() + 0.5);
        int r = Math.max(6, Math.min(20, radius));
        BlockPos best = null;
        double bestDistSq = Double.POSITIVE_INFINITY;

        for (int dx = -r; dx <= r; dx += 2) {
            for (int dz = -r; dz <= r; dz += 2) {
                int distSqXZ = dx * dx + dz * dz;
                if (distSqXZ < 16 || distSqXZ > r * r) {
                    continue;
                }
                int x = playerFeet.getX() + dx;
                int z = playerFeet.getZ() + dz;
                for (int dy = -6; dy <= 2; dy++) {
                    int y = playerFeet.getY() + dy;
                    if (!bsi.get0(x, y, z).isAir() || !bsi.get0(x, y + 1, z).isAir()) {
                        continue;
                    }
                    BlockState floor = bsi.get0(x, y - 1, z);
                    if (!floor.isSolidRender() || floor.is(Blocks.LAVA)) {
                        continue;
                    }
                    // Must have a solid roof overhead (cave mouth / overhang) within y+2..y+5
                    boolean hasRoof = false;
                    for (int ry = 2; ry <= 5; ry++) {
                        BlockState roof = bsi.get0(x, y + ry, z);
                        if (roof.isSolidRender()) {
                            hasRoof = true;
                            break;
                        }
                    }
                    if (!hasRoof) {
                        continue;
                    }
                    double dSq = distSqXZ + dy * dy;
                    if (dSq < bestDistSq && HumanVision.hasLineOfSight(bsi, eye, new Vec3(x + 0.5, y + 1.0, z + 0.5), new BlockPos(x, y, z))) {
                        bestDistSq = dSq;
                        best = new BlockPos(x, y, z);
                    }
                }
            }
        }
        return Optional.ofNullable(best);
    }

    private static int findSurfaceY(BlockStateInterface bsi, int x, int z, int refY) {
        if (bsi == null) {
            return refY;
        }
        int top = Math.min(bsi.maxY - 2, refY + 24);
        int bottom = Math.max(bsi.minY + 2, refY - 24);
        for (int y = top; y >= bottom; y--) {
            BlockState below = bsi.get0(x, y - 1, z);
            if (!below.isAir() && bsi.get0(x, y, z).isAir() && bsi.get0(x, y + 1, z).isAir()) {
                return y;
            }
        }
        return Integer.MIN_VALUE;
    }
}
