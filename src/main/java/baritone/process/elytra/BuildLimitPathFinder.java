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

package baritone.process.elytra;

import baritone.Baritone;
import baritone.api.utils.BetterBlockPos;
import baritone.api.utils.IPlayerContext;
import baritone.api.utils.Pair;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Vec3i;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.levelgen.Heightmap;

import java.util.LinkedList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

public class BuildLimitPathFinder implements IElytraPathFinder {
    public static final int NETHER_ROOF_CRUISE_Y = 136;

    final int flightLevel;
    final IPlayerContext playerCtx;
    final NetherPathfinderContext netherCtx;
    private final int worldMinY;
    private final int worldMaxY;
    private final int netherMaxHeight;
    private final boolean isNether;

    public BuildLimitPathFinder(IPlayerContext ctx, NetherPathfinderContext netherCtx) {
        if (ctx == null) {
            throw new IllegalArgumentException("IPlayerContext cannot be null");
        }
        this.playerCtx = ctx;

        if (netherCtx == null) {
            throw new IllegalArgumentException("NetherPathfinderContext cannot be null");
        }

        this.worldMinY = ctx.world().getMinY();
        this.worldMaxY = ctx.world().getMaxY();
        this.flightLevel = this.worldMaxY + 16;
        this.netherCtx = netherCtx;
        this.netherMaxHeight = netherCtx.getMaxHeight() + this.worldMinY - 1;
        this.isNether = ctx.world().dimension() == Level.NETHER;

        if (netherCtx.getMaxHeight() + this.worldMinY < this.worldMaxY) {
            throw new IllegalStateException("Nether pathfinder max height is below world build limit, cannot proceed");
        }
    }

    BuildLimitPathFinder(int worldMinY, int worldMaxY, int netherHeight) {
        this.playerCtx = null;
        this.netherCtx = null;
        this.worldMinY = worldMinY;
        this.worldMaxY = worldMaxY;
        this.flightLevel = worldMaxY + 16;
        this.netherMaxHeight = netherHeight + worldMinY - 1;
        this.isNether = false;
    }

    /**
     * Computes an energy-efficient adaptive cruise altitude instead of blindly climbing to {@code worldMaxY + 16}.
     * <ul>
     *   <li>On the Nether roof ({@code isNether && srcY >= 128}): cruises at {@link #NETHER_ROOF_CRUISE_Y} ({@code Y=136}).</li>
     *   <li>In Overworld / End: cruises at {@code maxTerrainY + margin}, clamped to {@code [minSafeY, worldMaxY + 16]}.</li>
     * </ul>
     */
    public static int computeAdaptiveCruiseAltitude(
            boolean isNether,
            int srcY,
            int maxTerrainY,
            int worldMinY,
            int worldMaxY,
            int margin
    ) {
        if (isNether && srcY >= 128) {
            return NETHER_ROOF_CRUISE_Y;
        }
        final int maxCeiling = worldMaxY + 16;
        if (maxTerrainY < worldMinY) {
            return maxCeiling;
        }
        final int clampedMargin = Math.max(16, margin);
        final int minSafeY = Math.min(maxCeiling, Math.max(worldMinY + 64, srcY + 12));
        final int desired = Math.max(minSafeY, maxTerrainY + clampedMargin);
        return Mth.clamp(desired, minSafeY, maxCeiling);
    }

    /**
     * Computes the horizontal distance from destination at which cruise flight should transition down
     * onto a glide slope: {@code max(96, (cruiseY - destY) * 6)} blocks.
     */
    public static int computeDescentTriggerDistance(int cruiseY, int destY) {
        int drop = Math.max(0, cruiseY - destY);
        return Math.max(96, drop * 6);
    }

    /**
     * Generates a direct path from start to destination at the default build-limit {@link #flightLevel}.
     */
    public Pair<List<BetterBlockPos>, Boolean> generateDirectPath(BetterBlockPos start, BetterBlockPos destination, int bufferDistance, int maxPathSize) {
        return generateDirectPath(start, destination, this.flightLevel, bufferDistance, maxPathSize);
    }

    /**
     * Generates a direct path from start to destination at an explicit cruise altitude {@code cruiseY}.
     */
    public Pair<List<BetterBlockPos>, Boolean> generateDirectPath(BetterBlockPos start, BetterBlockPos destination, int cruiseY, int bufferDistance, int maxPathSize) {
        final LinkedList<BetterBlockPos> path = new LinkedList<>();
        final int stepDistance = 32;

        final BetterBlockPos startFixed = start.y == cruiseY ? start : new BetterBlockPos(start.getX(), cruiseY, start.getZ());
        final BetterBlockPos destinationFixed = destination.y == cruiseY ? destination : new BetterBlockPos(destination.getX(), cruiseY, destination.getZ());

        BetterBlockPos cur = startFixed;
        path.add(cur);

        while (path.size() < maxPathSize) {
            double deltaX = destinationFixed.getX() - cur.getX();
            double deltaZ = destinationFixed.getZ() - cur.getZ();
            double remainingDistance = Math.sqrt(deltaX * deltaX + deltaZ * deltaZ);
            double remainingDistanceSq = deltaX * deltaX + deltaZ * deltaZ;

            if (remainingDistanceSq <= (double) bufferDistance * bufferDistance) {
                return new Pair<>(path, true);
            } else if (remainingDistance <= stepDistance) {
                path.add(destinationFixed);
                return new Pair<>(path, true);
            }

            double stepRatio = stepDistance / remainingDistance;
            int nextX = (int) Math.round(cur.getX() + deltaX * stepRatio);
            int nextZ = (int) Math.round(cur.getZ() + deltaZ * stepRatio);

            cur = new BetterBlockPos(nextX, cruiseY, nextZ);
            path.add(cur);
        }

        return new Pair<>(path, false);
    }

    /**
     * Attempts to find an open spot in the sky to transition up to {@link #netherMaxHeight} + 16.
     */
    public Pair<List<BetterBlockPos>, Boolean> generateTransitionUp(BetterBlockPos start, BetterBlockPos destination) {
        return generateTransitionUp(start, destination, this.netherMaxHeight + 16);
    }

    /**
     * Attempts to find an open spot in the sky to transition up to {@code targetY}.
     */
    public Pair<List<BetterBlockPos>, Boolean> generateTransitionUp(BetterBlockPos start, BetterBlockPos destination, int targetY) {
        final double deltaX = destination.getX() - start.getX();
        final double deltaZ = destination.getZ() - start.getZ();
        final double distance = Math.sqrt(deltaX * deltaX + deltaZ * deltaZ);

        final double stepX;
        final double stepZ;
        if (distance < 1e-6) {
            stepX = 0;
            stepZ = 0;
        } else {
            final double scale = 8 / distance;
            stepX = deltaX * scale;
            stepZ = deltaZ * scale;
        }

        final ChunkPos startChunk = new ChunkPos(start.x >> 4, start.z >> 4);

        if (!isSkyClear(startChunk, start.y)) {
            return new Pair<>(new LinkedList<>(), false);
        }

        LinkedList<BetterBlockPos> path = new LinkedList<>();
        final BlockPos middlePos = startChunk.getMiddleBlockPosition(targetY);

        BetterBlockPos next = new BetterBlockPos(
                (int) (middlePos.getX() + (stepX * 2)),
                targetY,
                (int) (middlePos.getZ() + (stepZ * 2))
        );
        path.add(next);

        return new Pair<>(path, true);
    }

    /**
     * Attempts to find an open spot in the sky to transition down to a flight level the nether pathfinder can navigate at.
     */
    public Pair<List<BetterBlockPos>, Boolean> generateTransitionDown(BetterBlockPos start) {
        final int netherMaxHeight = this.netherMaxHeight;
        final ChunkPos startChunk = new ChunkPos(start.x >> 4, start.z >> 4);

        LinkedList<BetterBlockPos> path = new LinkedList<>();

        if (!isSkyClear(startChunk, netherMaxHeight - 16)) {
            return new Pair<>(new LinkedList<>(), false);
        }

        path.add(new BetterBlockPos(startChunk.getMiddleBlockPosition(netherMaxHeight - 8)));
        return new Pair<>(path, true);
    }

    public boolean isSkyClear(ChunkPos pos, int y) {
        if (!playerCtx.world().getChunkSource().hasChunk(pos.x(), pos.z())) {
            return false;
        }

        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                BlockPos blockPos = pos.getBlockAt(x, y, z);
                int height = playerCtx.world().getHeight(Heightmap.Types.MOTION_BLOCKING, blockPos.getX(), blockPos.getZ());
                if (height > y) {
                    return false;
                }
            }
        }
        return true;
    }

    private int sampleLocalMaxTerrainY(BlockPos center) {
        if (playerCtx == null || playerCtx.world() == null) {
            return this.worldMinY - 1;
        }
        final int centerCx = center.getX() >> 4;
        final int centerCz = center.getZ() >> 4;
        int maxH = this.worldMinY - 1;
        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = -2; dz <= 2; dz++) {
                int cx = centerCx + dx;
                int cz = centerCz + dz;
                if (!playerCtx.world().getChunkSource().hasChunk(cx, cz)) {
                    continue;
                }
                // Sample 4 corners + center per chunk for fast terrain ceiling estimation
                int bx = cx << 4;
                int bz = cz << 4;
                maxH = Math.max(maxH, playerCtx.world().getHeight(Heightmap.Types.MOTION_BLOCKING, bx + 2, bz + 2));
                maxH = Math.max(maxH, playerCtx.world().getHeight(Heightmap.Types.MOTION_BLOCKING, bx + 13, bz + 2));
                maxH = Math.max(maxH, playerCtx.world().getHeight(Heightmap.Types.MOTION_BLOCKING, bx + 2, bz + 13));
                maxH = Math.max(maxH, playerCtx.world().getHeight(Heightmap.Types.MOTION_BLOCKING, bx + 13, bz + 13));
                maxH = Math.max(maxH, playerCtx.world().getHeight(Heightmap.Types.MOTION_BLOCKING, bx + 8, bz + 8));
            }
        }
        return maxH;
    }

    static BetterBlockPos resolveFailedTransitionDownDest(BlockPos dst, double distanceXZSq, int worldMaxY) {
        return distanceXZSq > 32 * 32 ? new BetterBlockPos(dst) : new BetterBlockPos(dst.getX(), worldMaxY, dst.getZ());
    }

    @Override
    public CompletableFuture<UnpackedSegment> pathFindAsync(BlockPos src, BlockPos dst) {
        final int netherMaxHeight = this.netherMaxHeight;
        final int maxDirectPathSize = 500;

        // Nether roof fast path: cruise cleanly at Y=136 instead of climbing to Y=271
        if (this.isNether && src.getY() >= 128 && dst.getY() >= 128) {
            final int roofCruiseY = NETHER_ROOF_CRUISE_Y;
            final double distXZSq = src.distSqr(new Vec3i(dst.getX(), src.getY(), dst.getZ()));
            final int descentBuffer = computeDescentTriggerDistance(roofCruiseY, dst.getY());
            if (distXZSq > (double) descentBuffer * descentBuffer) {
                var directPath = generateDirectPath(new BetterBlockPos(src), new BetterBlockPos(dst), roofCruiseY, descentBuffer, maxDirectPathSize);
                return CompletableFuture.completedFuture(new UnpackedSegment(directPath.first().stream(), false));
            }
            return netherCtx.pathFindAsync(src, dst);
        }

        final int maxLocalTerrainY = sampleLocalMaxTerrainY(src);
        final int adaptiveCruiseY = computeAdaptiveCruiseAltitude(
                this.isNether,
                src.getY(),
                maxLocalTerrainY,
                this.worldMinY,
                this.worldMaxY,
                Baritone.settings().elytraCruiseAltitudeMargin.value
        );

        final int configuredThreshold = Baritone.settings().elytraLongDistanceThreshold.value;
        final int glideDescentDist = computeDescentTriggerDistance(adaptiveCruiseY, dst.getY());
        final double effectiveTriggerDist = configuredThreshold >= 32
                ? Math.min((double) configuredThreshold, (double) glideDescentDist)
                : Double.POSITIVE_INFINITY;

        final double distanceXZ = src.distSqr(new Vec3i(dst.getX(), src.getY(), dst.getZ()));
        final boolean isLongDistance = distanceXZ > effectiveTriggerDist * effectiveTriggerDist;
        final boolean srcAboveSupportedHeight = src.getY() >= netherMaxHeight;
        final boolean dstAboveSupportedHeight = dst.getY() >= netherMaxHeight;

        if (srcAboveSupportedHeight && dstAboveSupportedHeight) {
            var path = generateDirectPath(new BetterBlockPos(src), new BetterBlockPos(dst), this.flightLevel, 0, maxDirectPathSize);
            return CompletableFuture.completedFuture(new UnpackedSegment(path.first().stream(), path.second()));
        }

        if (isLongDistance) {
            final int cruiseY = srcAboveSupportedHeight ? this.flightLevel : adaptiveCruiseY;
            final int bufferDist = Math.max(32, Math.min((int) effectiveTriggerDist, glideDescentDist));

            if (srcAboveSupportedHeight || src.getY() >= cruiseY - 8) {
                var directPath = generateDirectPath(new BetterBlockPos(src), new BetterBlockPos(dst), cruiseY, bufferDist, maxDirectPathSize);
                return CompletableFuture.completedFuture(
                        new UnpackedSegment(
                                directPath.first().stream(),
                                dstAboveSupportedHeight ? directPath.second() : false
                        )
                );
            } else {
                var transition = generateTransitionUp(new BetterBlockPos(src), new BetterBlockPos(dst), cruiseY);
                var path = transition.first();
                var success = transition.second();

                if (success) {
                    var directPath = generateDirectPath(path.get(path.size() - 1), new BetterBlockPos(dst), cruiseY, bufferDist, maxDirectPathSize);
                    path.addAll(directPath.first());

                    return CompletableFuture.completedFuture(
                            new UnpackedSegment(
                                    path.stream(),
                                    dstAboveSupportedHeight ? directPath.second() : false
                            )
                    );
                }
            }

            // Failed to find a clear sky transition so navigate a segment in the right direction and retry
            final double deltaX = dst.getX() - src.getX();
            final double deltaZ = dst.getZ() - src.getZ();
            final double horizLen = Math.hypot(deltaX, deltaZ);
            final double scale = horizLen > 1e-6 ? (effectiveTriggerDist / 2.0) / horizLen : 0.0;
            final int midY = Math.min(netherMaxHeight, cruiseY);
            final BlockPos midDst = new BlockPos((int) (src.getX() + deltaX * scale), midY, (int) (src.getZ() + deltaZ * scale));

            return incompletePathfind(src, midDst);
        } else {
            if (srcAboveSupportedHeight) {
                var transition = generateTransitionDown(new BetterBlockPos(src));
                List<BetterBlockPos> path = transition.first();
                boolean success = transition.second();

                if (!success) {
                    BetterBlockPos newDest = resolveFailedTransitionDownDest(dst, distanceXZ, this.worldMaxY);
                    var directPath = generateDirectPath(new BetterBlockPos(src), newDest, this.flightLevel, 0, 2);
                    return CompletableFuture.completedFuture(new UnpackedSegment(directPath.first().stream(), directPath.second()));
                }

                // Non-blocking CompletableFuture composition (no .get() thread starvation)
                return netherCtx.pathFindAsync(path.get(path.size() - 1), dst)
                        .thenApply(np -> {
                            List<BetterBlockPos> combined = new LinkedList<>(path);
                            combined.addAll(np.collect());
                            return new UnpackedSegment(combined.stream(), np.isFinished());
                        });
            }

            if (dstAboveSupportedHeight) {
                var transition = generateTransitionUp(new BetterBlockPos(src), new BetterBlockPos(dst));
                var path = transition.first();
                var success = transition.second();

                if (success) {
                    var directPath = generateDirectPath(path.get(path.size() - 1), new BetterBlockPos(dst), this.flightLevel, 0, maxDirectPathSize);
                    path.addAll(directPath.first());
                    return CompletableFuture.completedFuture(new UnpackedSegment(path.stream(), directPath.second()));
                }

                return netherCtx.pathFindAsync(src, new BetterBlockPos(dst.getX(), netherMaxHeight, dst.getZ()));
            }

            return netherCtx.pathFindAsync(src, dst);
        }
    }

    /**
     * Wraps a nether pathfinder call non-blockingly so the returned segment always reports {@code finished == false}.
     */
    private CompletableFuture<UnpackedSegment> incompletePathfind(BlockPos src, BlockPos dst) {
        return netherCtx.pathFindAsync(src, dst)
                .thenApply(packed -> new UnpackedSegment(packed.collect().stream(), false));
    }
}
