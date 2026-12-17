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

package baritone.process.ride;

import baritone.utils.BlockStateInterface;
import it.unimi.dsi.fastutil.longs.Long2DoubleOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.PriorityQueue;

/**
 * Bounded, clearance-aware 2D/3D A* route planner tailored to each MC {@code 26.3} vehicle and mount's
 * physical dimensions, step height, jump/dash capability, and traversal medium.
 * <p>
 * Operates against {@link BlockQuery} so identical routing logic runs both in live worlds
 * (via {@link #fromBlockStateInterface(BlockStateInterface)}) and in headless JUnit tests.
 */
public final class VehicleRoutePlanner {

    /** Minimal world block-access adapter for live and headless vehicle routing. */
    public interface BlockQuery {
        BlockState get(int x, int y, int z);

        default boolean isLoaded(int x, int z) {
            return true;
        }

        default int minY() {
            return -64;
        }

        default int maxY() {
            return 319;
        }
    }

    /** Planned waypoint with metadata telling the steering controller whether a jump/dash/shore action is expected. */
    public record Waypoint(
            BlockPos pos,
            boolean requiresJump,
            boolean requiresDash,
            boolean isShoreLanding,
            boolean isIceSurface
    ) {
        public Vec3 centerVec() {
            return new Vec3(pos.getX() + 0.5, pos.getY(), pos.getZ() + 0.5);
        }
    }

    /** Output of a bounded vehicle route search. */
    public record RoutePlan(List<Waypoint> waypoints, boolean reachedGoal, int nodesExpanded) {
        public static final RoutePlan EMPTY = new RoutePlan(List.of(), false, 0);

        public boolean isEmpty() {
            return waypoints.isEmpty();
        }
    }

    private record QueueEntry(long packedPos, double fScore, double gScore) implements Comparable<QueueEntry> {
        @Override
        public int compareTo(QueueEntry o) {
            return Double.compare(this.fScore, o.fScore);
        }
    }

    private static final int[] DIR_8_X = {1, -1, 0, 0, 1, 1, -1, -1};
    private static final int[] DIR_8_Z = {0, 0, 1, -1, 1, -1, 1, -1};
    private static final double[] DIR_8_COST = {1.0, 1.0, 1.0, 1.0, 1.41421356, 1.41421356, 1.41421356, 1.41421356};

    private static final int[] CARD_X = {1, -1, 0, 0};
    private static final int[] CARD_Z = {0, 0, 1, -1};

    private static final double HEURISTIC_WEIGHT = 1.25;

    private VehicleRoutePlanner() {
    }

    public static BlockQuery fromBlockStateInterface(BlockStateInterface bsi) {
        return new BlockQuery() {
            @Override
            public BlockState get(int x, int y, int z) {
                return bsi.get0(x, y, z);
            }

            @Override
            public boolean isLoaded(int x, int z) {
                return bsi.worldContainsLoadedChunk(x, z);
            }

            @Override
            public int minY() {
                return bsi.minY;
            }

            @Override
            public int maxY() {
                return bsi.maxY;
            }
        };
    }

    /**
     * Plans a clearance-verified waypoint route for {@code vehicle} from {@code start} toward {@code goal}.
     * If the goal is beyond {@code maxNodes}, returns the best partial progress route toward the goal.
     */
    public static RoutePlan planRoute(
            BlockQuery world,
            VehicleSnapshot vehicle,
            BlockPos start,
            BlockPos goal,
            int maxNodes,
            boolean allowCamelDash
    ) {
        if (world == null || vehicle == null || start == null || goal == null || maxNodes <= 0) {
            return RoutePlan.EMPTY;
        }
        VehicleKind kind = vehicle.kind();
        if (!kind.isSteerable()) {
            return RoutePlan.EMPTY;
        }

        int goalToleranceSq = kind == VehicleKind.HAPPY_GHAST ? 16 : 4;
        PriorityQueue<QueueEntry> open = new PriorityQueue<>();
        Long2DoubleOpenHashMap gScore = new Long2DoubleOpenHashMap();
        gScore.defaultReturnValue(Double.POSITIVE_INFINITY);
        Long2LongOpenHashMap cameFrom = new Long2LongOpenHashMap();
        cameFrom.defaultReturnValue(Long.MIN_VALUE);
        LongOpenHashSet closed = new LongOpenHashSet();

        long startKey = start.asLong();
        gScore.put(startKey, 0.0);
        double startH = heuristic(kind, start.getX(), start.getY(), start.getZ(), goal);
        open.add(new QueueEntry(startKey, startH * HEURISTIC_WEIGHT, 0.0));

        long bestKey = startKey;
        double bestH = startH;
        boolean reached = false;
        int expanded = 0;

        while (!open.isEmpty() && expanded < maxNodes) {
            QueueEntry cur = open.poll();
            long curKey = cur.packedPos;
            if (!closed.add(curKey)) {
                continue;
            }
            int cx = BlockPos.getX(curKey);
            int cy = BlockPos.getY(curKey);
            int cz = BlockPos.getZ(curKey);
            expanded++;

            double curH = heuristic(kind, cx, cy, cz, goal);
            if (curH < bestH) {
                bestH = curH;
                bestKey = curKey;
            }
            if (isGoalReached(kind, cx, cy, cz, goal, goalToleranceSq)) {
                bestKey = curKey;
                reached = true;
                break;
            }

            double curG = gScore.get(curKey);
            expandNeighbors(world, vehicle, cx, cy, cz, curKey, curG, goal, allowCamelDash, open, gScore, cameFrom, closed);
        }

        if (bestKey == startKey && !reached) {
            return new RoutePlan(List.of(), false, expanded);
        }

        List<BlockPos> raw = reconstructPath(bestKey, cameFrom);
        List<BlockPos> smoothed = smoothWaypoints(world, vehicle, raw);
        List<Waypoint> annotated = annotateWaypoints(world, vehicle, smoothed);
        return new RoutePlan(annotated, reached, expanded);
    }

    /**
     * Checks whether a straight water corridor of at least {@code minWaterRun} blocks exists from {@code start}
     * in the direction of {@code goal}, used by non-disruptive {@code autoBoatOnWater}.
     */
    public static int measureForwardWaterRun(BlockQuery world, BlockPos start, BlockPos goal, int maxScan) {
        if (world == null || start == null || goal == null || maxScan <= 0) {
            return 0;
        }
        double dx = goal.getX() - start.getX();
        double dz = goal.getZ() - start.getZ();
        double horiz = Math.hypot(dx, dz);
        if (horiz < 1.0) {
            return 0;
        }
        double ux = dx / horiz;
        double uz = dz / horiz;
        int limit = Math.min(maxScan, (int) Math.ceil(horiz));
        int waterCount = 0;
        int dryPrefix = 0;
        for (int step = 1; step <= limit; step++) {
            int sx = (int) Math.floor(start.getX() + 0.5 + ux * step);
            int sz = (int) Math.floor(start.getZ() + 0.5 + uz * step);
            if (!world.isLoaded(sx, sz)) {
                break;
            }
            int waterY = findSurfaceWaterY(world, sx, start.getY(), sz);
            if (waterY != Integer.MIN_VALUE && isBoatClearAt(world, sx, waterY, sz)) {
                waterCount++;
            } else if (waterCount == 0 && dryPrefix < 3) {
                dryPrefix++;
            } else {
                break;
            }
        }
        return waterCount;
    }

    /**
     * Finds the nearest safe boat launch water/ice block within {@code radius} blocks of {@code origin}.
     */
    public static BlockPos findBoatLaunchSpot(BlockQuery world, BlockPos origin, BlockPos goal, int radius) {
        return findBoatLaunchSpot(world, origin, goal, radius, null);
    }

    /**
     * Finds the nearest safe boat launch water/ice block within {@code radius} blocks of {@code origin},
     * optionally skipping previously failed launch spots.
     */
    public static BlockPos findBoatLaunchSpot(
            BlockQuery world,
            BlockPos origin,
            BlockPos goal,
            int radius,
            java.util.Set<BlockPos> excluded
    ) {
        if (world == null || origin == null) {
            return null;
        }
        BlockPos best = null;
        double bestScore = Double.POSITIVE_INFINITY;
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                int x = origin.getX() + dx;
                int z = origin.getZ() + dz;
                if (!world.isLoaded(x, z)) {
                    continue;
                }
                int y = findBoatLaunchSurfaceY(world, x, origin.getY(), z);
                if (y == Integer.MIN_VALUE) {
                    continue;
                }
                BlockPos cand = new BlockPos(x, y, z);
                if (excluded != null && excluded.contains(cand)) {
                    continue;
                }
                if (!isBoatClearAt(world, x, y, z)) {
                    continue;
                }
                double distFromOrigin = Math.hypot(dx, dz);
                // Avoid placing directly inside the player's own hitbox (BoatItem.use rejects intersecting entities)
                if (distFromOrigin < 1.35) {
                    continue;
                }
                // On water, the water surface sits 0.12 blocks below an adjacent solid shore block, so a 1.375-wide
                // boat centered on a wall-adjacent water block clips the shore wall and BoatItem.use() returns FAIL!
                // Strongly prefer open water (>= 1 block off solid walls) while keeping ice-corridor spots eligible.
                boolean isWaterCell = isWater(world.get(x, y, z));
                double wallPenalty = (isWaterCell && hasAdjacentWall(world, x, y, z)) ? 25.0 : 0.0;
                double distToGoal = goal != null ? Math.hypot(goal.getX() - x, goal.getZ() - z) : 0.0;
                double score = distFromOrigin * 2.0 + distToGoal * 0.25 + wallPenalty;
                if (score < bestScore) {
                    bestScore = score;
                    best = cand;
                }
            }
        }
        return best;
    }

    /**
     * Finds a walkable dry shore block strictly within eye-placement reach ({@code <= 3.7} blocks)
     * of {@code launch}, preferring the shore edge closest to {@code launch} so the player walks
     * right up to the water's edge and places the boat cleanly.
     */
    public static BlockPos findDryShoreStandNear(BlockQuery world, BlockPos launch, BlockPos origin) {
        if (world == null || launch == null) {
            return null;
        }
        double targetY = launch.getY() + 0.85;
        BlockPos best = null;
        double bestScore = Double.POSITIVE_INFINITY;
        for (int dx = -3; dx <= 3; dx++) {
            for (int dz = -3; dz <= 3; dz++) {
                int rSq = dx * dx + dz * dz;
                if (rSq < 1 || rSq > 10) {
                    continue;
                }
                int x = launch.getX() + dx;
                int z = launch.getZ() + dz;
                if (!world.isLoaded(x, z)) {
                    continue;
                }
                for (int dy = 1; dy >= -1; dy--) {
                    int y = launch.getY() + dy;
                    // Guarantee standing here puts the player's eyes well inside boat placement reach (<= 3.7 blocks)
                    double eyeDy = (y + 1.62) - targetY;
                    double eyeDistSq = rSq + eyeDy * eyeDy;
                    if (eyeDistSq > 3.7 * 3.7) {
                        continue;
                    }
                    net.minecraft.world.level.block.state.BlockState floor = world.get(x, y - 1, z);
                    net.minecraft.world.level.block.state.BlockState feet = world.get(x, y, z);
                    net.minecraft.world.level.block.state.BlockState head = world.get(x, y + 1, z);
                    if (!isWater(floor) && !floor.isAir() && floor.isSolid()
                            && !isWater(feet) && feet.getCollisionShape(net.minecraft.world.level.EmptyBlockGetter.INSTANCE, BlockPos.ZERO).isEmpty()
                            && head.getCollisionShape(net.minecraft.world.level.EmptyBlockGetter.INSTANCE, BlockPos.ZERO).isEmpty()) {
                        BlockPos pos = new BlockPos(x, y, z);
                        // Strongly prefer the shore block right at the water's edge, breaking ties by proximity to origin
                        double originTie = origin != null ? Math.sqrt(pos.distSqr(origin)) * 0.05 : 0.0;
                        double score = eyeDistSq + originTie;
                        if (score < bestScore) {
                            bestScore = score;
                            best = pos;
                        }
                        break;
                    }
                }
            }
        }
        return best;
    }

    /**
     * Checks whether the cell at {@code (x, y, z)} is clearance-valid for {@code vehicle}.
     */
    public static boolean isCellPassable(BlockQuery world, VehicleSnapshot vehicle, int x, int y, int z) {
        if (y < world.minY() + 1 || y > world.maxY() - 5 || !world.isLoaded(x, z)) {
            return false;
        }
        return switch (vehicle.kind()) {
            case BOAT -> isBoatNavigableAt(world, x, y, z);
            case HORSE -> isHorseClearAt(world, x, y, z);
            case CAMEL -> isCamelClearAt(world, x, y, z);
            case HAPPY_GHAST -> isHappyGhastClearAt(world, x, y, z);
            case NAUTILUS -> isNautilusClearAt(world, x, y, z);
            case STRIDER -> isStriderClearAt(world, x, y, z);
            case PIG -> isPigClearAt(world, x, y, z);
            case MINECART -> isMinecartRailAt(world, x, y, z);
            case UNKNOWN -> false;
        };
    }

    private static void expandNeighbors(
            BlockQuery world,
            VehicleSnapshot vehicle,
            int cx, int cy, int cz,
            long curKey,
            double curG,
            BlockPos goal,
            boolean allowCamelDash,
            PriorityQueue<QueueEntry> open,
            Long2DoubleOpenHashMap gScore,
            Long2LongOpenHashMap cameFrom,
            LongOpenHashSet closed
    ) {
        VehicleKind kind = vehicle.kind();
        switch (kind) {
            case BOAT -> expandBoat(world, cx, cy, cz, curKey, curG, goal, open, gScore, cameFrom, closed);
            case HAPPY_GHAST -> expand3DFlight(world, vehicle, cx, cy, cz, curKey, curG, goal, open, gScore, cameFrom, closed);
            case NAUTILUS -> expand3DAquatic(world, vehicle, cx, cy, cz, curKey, curG, goal, open, gScore, cameFrom, closed);
            case HORSE -> expandHorse(world, vehicle, cx, cy, cz, curKey, curG, goal, open, gScore, cameFrom, closed);
            case CAMEL -> expandCamel(world, vehicle, cx, cy, cz, curKey, curG, goal, allowCamelDash, open, gScore, cameFrom, closed);
            case STRIDER -> expandStrider(world, cx, cy, cz, curKey, curG, goal, open, gScore, cameFrom, closed);
            case PIG -> expandPig(world, cx, cy, cz, curKey, curG, goal, open, gScore, cameFrom, closed);
            case MINECART -> expandMinecart(world, cx, cy, cz, curKey, curG, goal, open, gScore, cameFrom, closed);
            case UNKNOWN -> {
            }
        }
    }

    private static void expandBoat(
            BlockQuery world, int cx, int cy, int cz, long curKey, double curG, BlockPos goal,
            PriorityQueue<QueueEntry> open, Long2DoubleOpenHashMap gScore, Long2LongOpenHashMap cameFrom, LongOpenHashSet closed
    ) {
        for (int i = 0; i < 8; i++) {
            int nx = cx + DIR_8_X[i];
            int nz = cz + DIR_8_Z[i];
            if (!world.isLoaded(nx, nz)) {
                continue;
            }
            // Prevent diagonal corner clipping through solid shoreline blocks
            if (i >= 4 && (!isBoatClearAt(world, cx + DIR_8_X[i], cy, cz) || !isBoatClearAt(world, cx, cy, cz + DIR_8_Z[i]))) {
                continue;
            }
            int ny = findBoatSurfaceY(world, nx, cy, nz);
            if (ny == Integer.MIN_VALUE || Math.abs(ny - cy) > 1) {
                continue;
            }
            if (!isBoatClearAt(world, nx, ny, nz)) {
                continue;
            }
            double stepCost = DIR_8_COST[i];
            BlockState below = world.get(nx, ny - 1, nz);
            if (below.is(Blocks.BLUE_ICE)) {
                stepCost *= 0.35;
            } else if (below.is(Blocks.PACKED_ICE) || below.is(Blocks.ICE)) {
                stepCost *= 0.45;
            } else if (isWater(world.get(nx, ny, nz)) || isWater(below)) {
                stepCost *= 0.85;
            } else {
                // Land beaching is allowed only near goal or shore transition with high penalty
                stepCost *= 4.5;
            }
            // Extra penalty if adjacent to walls (gives boat safer center-channel routing)
            if (hasAdjacentWall(world, nx, ny, nz)) {
                stepCost += 0.6;
            }
            relax(VehicleKind.BOAT, nx, ny, nz, curKey, curG + stepCost, goal, open, gScore, cameFrom, closed);
        }
    }

    private static void expand3DFlight(
            BlockQuery world, VehicleSnapshot vehicle, int cx, int cy, int cz, long curKey, double curG, BlockPos goal,
            PriorityQueue<QueueEntry> open, Long2DoubleOpenHashMap gScore, Long2LongOpenHashMap cameFrom, LongOpenHashSet closed
    ) {
        // Use 2-block stride when far from goal so bounded search covers long 3D sky corridors swiftly
        int stride = (Math.abs(cx - goal.getX()) + Math.abs(cz - goal.getZ()) + Math.abs(cy - goal.getY())) > 14 ? 2 : 1;
        for (int dy = -stride; dy <= stride; dy += stride) {
            int ny = cy + dy;
            if (ny < world.minY() + 2 || ny > world.maxY() - 5) {
                continue;
            }
            if (dy != 0 && isHappyGhastClearAt(world, cx, ny, cz)) {
                relax(VehicleKind.HAPPY_GHAST, cx, ny, cz, curKey, curG + Math.abs(dy) * 1.15, goal, open, gScore, cameFrom, closed);
            }
            for (int i = 0; i < 8; i++) {
                int nx = cx + DIR_8_X[i] * stride;
                int nz = cz + DIR_8_Z[i] * stride;
                if (!world.isLoaded(nx, nz)) {
                    continue;
                }
                if (stride == 2 && !isHappyGhastClearAt(world, cx + DIR_8_X[i], cy + dy / 2, cz + DIR_8_Z[i])) {
                    continue;
                }
                if (!isHappyGhastClearAt(world, nx, ny, nz)) {
                    continue;
                }
                double step = Math.sqrt((double) (nx - cx) * (nx - cx) + (double) dy * dy + (double) (nz - cz) * (nz - cz));
                relax(VehicleKind.HAPPY_GHAST, nx, ny, nz, curKey, curG + step, goal, open, gScore, cameFrom, closed);
            }
        }
    }

    private static void expand3DAquatic(
            BlockQuery world, VehicleSnapshot vehicle, int cx, int cy, int cz, long curKey, double curG, BlockPos goal,
            PriorityQueue<QueueEntry> open, Long2DoubleOpenHashMap gScore, Long2LongOpenHashMap cameFrom, LongOpenHashSet closed
    ) {
        for (int dy = -1; dy <= 1; dy++) {
            int ny = cy + dy;
            if (ny < world.minY() + 1 || ny > world.maxY() - 3) {
                continue;
            }
            if (dy != 0 && isNautilusClearAt(world, cx, ny, cz)) {
                relax(VehicleKind.NAUTILUS, cx, ny, cz, curKey, curG + 1.1, goal, open, gScore, cameFrom, closed);
            }
            for (int i = 0; i < 8; i++) {
                int nx = cx + DIR_8_X[i];
                int nz = cz + DIR_8_Z[i];
                if (!world.isLoaded(nx, nz)) {
                    continue;
                }
                if (!isNautilusClearAt(world, nx, ny, nz)) {
                    continue;
                }
                double step = Math.sqrt((double) (nx - cx) * (nx - cx) + (double) dy * dy + (double) (nz - cz) * (nz - cz));
                relax(VehicleKind.NAUTILUS, nx, ny, nz, curKey, curG + step, goal, open, gScore, cameFrom, closed);
            }
        }
    }

    private static void expandHorse(
            BlockQuery world, VehicleSnapshot vehicle, int cx, int cy, int cz, long curKey, double curG, BlockPos goal,
            PriorityQueue<QueueEntry> open, Long2DoubleOpenHashMap gScore, Long2LongOpenHashMap cameFrom, LongOpenHashSet closed
    ) {
        int maxJump = Math.max(1, (int) Math.floor(vehicle.estimatedMaxJumpHeight()));
        maxJump = Math.min(maxJump, 4);
        for (int i = 0; i < 8; i++) {
            int nx = cx + DIR_8_X[i];
            int nz = cz + DIR_8_Z[i];
            if (!world.isLoaded(nx, nz)) {
                continue;
            }
            if (i >= 4 && (!isColumnPassable(world, cx + DIR_8_X[i], cy, cz, 3) || !isColumnPassable(world, cx, cy, cz + DIR_8_Z[i], 3))) {
                continue;
            }
            // Check step down (-3..0) and step/jump up (+1..maxJump)
            for (int dy = -3; dy <= maxJump; dy++) {
                int ny = cy + dy;
                if (!isHorseClearAt(world, nx, ny, nz)) {
                    continue;
                }
                if (dy > 1) {
                    // Jump needs headroom above start cell too
                    if (!isColumnPassable(world, cx, cy + 1, cz, dy + 2)) {
                        continue;
                    }
                }
                double step = DIR_8_COST[i] + (dy > 1 ? 1.8 + dy * 0.5 : (dy == 1 ? 0.35 : (dy < -1 ? 0.4 * (-dy) : 0.0)));
                if (isWater(world.get(nx, ny, nz))) {
                    step += 2.5; // shallow 1-deep water slows horses
                }
                // Horses are 1.4 blocks wide: penalize wall-adjacent cells so routes swing cleanly clear of corners!
                if (hasAdjacentWall(world, nx, ny, nz)) {
                    step += 3.5;
                }
                relax(VehicleKind.HORSE, nx, ny, nz, curKey, curG + step, goal, open, gScore, cameFrom, closed);
                break; // found the standing surface for this (nx, nz)
            }
        }
    }

    private static void expandCamel(
            BlockQuery world, VehicleSnapshot vehicle, int cx, int cy, int cz, long curKey, double curG, BlockPos goal,
            boolean allowCamelDash, PriorityQueue<QueueEntry> open, Long2DoubleOpenHashMap gScore,
            Long2LongOpenHashMap cameFrom, LongOpenHashSet closed
    ) {
        for (int i = 0; i < 8; i++) {
            int nx = cx + DIR_8_X[i];
            int nz = cz + DIR_8_Z[i];
            if (!world.isLoaded(nx, nz)) {
                continue;
            }
            if (i >= 4 && (!isColumnPassable(world, cx + DIR_8_X[i], cy, cz, 3) || !isColumnPassable(world, cx, cy, cz + DIR_8_Z[i], 3))) {
                continue;
            }
            // Camels have 1.5-block step height (can walk right over fences/walls/1.5 ledges without jumping!)
            for (int dy = -3; dy <= 1; dy++) {
                int ny = cy + dy;
                if (!isCamelClearAt(world, nx, ny, nz)) {
                    continue;
                }
                double step = DIR_8_COST[i] + (dy == 1 ? 0.25 : (dy < -1 ? 0.4 * (-dy) : 0.0));
                if (hasAdjacentWall(world, nx, ny, nz)) {
                    step += 3.5;
                }
                relax(VehicleKind.CAMEL, nx, ny, nz, curKey, curG + step, goal, open, gScore, cameFrom, closed);
                break;
            }
        }
        // Horizontal camel dash across 3..6 block ravines/gaps along cardinal directions
        if (allowCamelDash) {
            for (int d = 0; d < 4; d++) {
                int dx = CARD_X[d];
                int dz = CARD_Z[d];
                boolean airGapSeen = false;
                for (int dist = 1; dist <= 6; dist++) {
                    int tx = cx + dx * dist;
                    int tz = cz + dz * dist;
                    if (!world.isLoaded(tx, tz)) {
                        break;
                    }
                    if (!isColumnPassable(world, tx, cy, tz, 4)) {
                        break;
                    }
                    boolean hasFloor = isSolidGround(world.get(tx, cy - 1, tz));
                    if (!hasFloor) {
                        airGapSeen = true;
                        continue;
                    }
                    if (airGapSeen && dist >= 3 && isCamelClearAt(world, tx, cy, tz)) {
                        relax(VehicleKind.CAMEL, tx, cy, tz, curKey, curG + dist * 0.9 + 2.5, goal, open, gScore, cameFrom, closed);
                        break;
                    }
                    if (dist >= 2 && !airGapSeen) {
                        break; // continuous solid floor: normal walking handles it
                    }
                }
            }
        }
    }

    private static void expandStrider(
            BlockQuery world, int cx, int cy, int cz, long curKey, double curG, BlockPos goal,
            PriorityQueue<QueueEntry> open, Long2DoubleOpenHashMap gScore, Long2LongOpenHashMap cameFrom, LongOpenHashSet closed
    ) {
        for (int i = 0; i < 8; i++) {
            int nx = cx + DIR_8_X[i];
            int nz = cz + DIR_8_Z[i];
            if (!world.isLoaded(nx, nz)) {
                continue;
            }
            for (int dy = -2; dy <= 1; dy++) {
                int ny = cy + dy;
                if (!isStriderClearAt(world, nx, ny, nz)) {
                    continue;
                }
                BlockState below = world.get(nx, ny - 1, nz);
                boolean onLava = isLava(below) || isLava(world.get(nx, ny, nz));
                // Striders move much faster on lava than shivering on land!
                double step = DIR_8_COST[i] * (onLava ? 0.65 : 1.5);
                relax(VehicleKind.STRIDER, nx, ny, nz, curKey, curG + step, goal, open, gScore, cameFrom, closed);
                break;
            }
        }
    }

    private static void expandPig(
            BlockQuery world, int cx, int cy, int cz, long curKey, double curG, BlockPos goal,
            PriorityQueue<QueueEntry> open, Long2DoubleOpenHashMap gScore, Long2LongOpenHashMap cameFrom, LongOpenHashSet closed
    ) {
        for (int i = 0; i < 8; i++) {
            int nx = cx + DIR_8_X[i];
            int nz = cz + DIR_8_Z[i];
            if (!world.isLoaded(nx, nz)) {
                continue;
            }
            for (int dy = -2; dy <= 1; dy++) {
                int ny = cy + dy;
                if (!isPigClearAt(world, nx, ny, nz)) {
                    continue;
                }
                double step = DIR_8_COST[i] + (dy == 1 ? 0.35 : 0.0);
                relax(VehicleKind.PIG, nx, ny, nz, curKey, curG + step, goal, open, gScore, cameFrom, closed);
                break;
            }
        }
    }

    private static void expandMinecart(
            BlockQuery world, int cx, int cy, int cz, long curKey, double curG, BlockPos goal,
            PriorityQueue<QueueEntry> open, Long2DoubleOpenHashMap gScore, Long2LongOpenHashMap cameFrom, LongOpenHashSet closed
    ) {
        for (int d = 0; d < 4; d++) {
            int nx = cx + CARD_X[d];
            int nz = cz + CARD_Z[d];
            if (!world.isLoaded(nx, nz)) {
                continue;
            }
            for (int dy = -1; dy <= 1; dy++) {
                int ny = cy + dy;
                if (isMinecartRailAt(world, nx, ny, nz)) {
                    relax(VehicleKind.MINECART, nx, ny, nz, curKey, curG + 1.0, goal, open, gScore, cameFrom, closed);
                    break;
                }
            }
        }
    }

    private static void relax(
            VehicleKind kind,
            int nx, int ny, int nz,
            long curKey,
            double tentativeG,
            BlockPos goal,
            PriorityQueue<QueueEntry> open,
            Long2DoubleOpenHashMap gScore,
            Long2LongOpenHashMap cameFrom,
            LongOpenHashSet closed
    ) {
        long nextKey = BlockPos.asLong(nx, ny, nz);
        if (closed.contains(nextKey)) {
            return;
        }
        if (tentativeG < gScore.get(nextKey)) {
            gScore.put(nextKey, tentativeG);
            cameFrom.put(nextKey, curKey);
            double h = heuristic(kind, nx, ny, nz, goal);
            open.add(new QueueEntry(nextKey, tentativeG + h * HEURISTIC_WEIGHT, tentativeG));
        }
    }

    private static boolean isGoalReached(VehicleKind kind, int x, int y, int z, BlockPos goal, int toleranceSq) {
        long dx = x - goal.getX();
        long dz = z - goal.getZ();
        if (kind == VehicleKind.BOAT || kind == VehicleKind.STRIDER) {
            return dx * dx + dz * dz <= toleranceSq;
        }
        long dy = y - goal.getY();
        return dx * dx + dy * dy + dz * dz <= toleranceSq;
    }

    private static double heuristic(VehicleKind kind, int x, int y, int z, BlockPos goal) {
        double dx = goal.getX() - x;
        double dy = goal.getY() - y;
        double dz = goal.getZ() - z;
        if (kind == VehicleKind.BOAT || kind == VehicleKind.STRIDER) {
            return Math.hypot(dx, dz) * 0.65;
        }
        if (kind == VehicleKind.HAPPY_GHAST || kind == VehicleKind.NAUTILUS) {
            return Math.sqrt(dx * dx + dy * dy + dz * dz);
        }
        return Math.hypot(dx, dz) + Math.abs(dy) * 0.6;
    }

    private static List<BlockPos> reconstructPath(long endKey, Long2LongOpenHashMap cameFrom) {
        List<BlockPos> path = new ArrayList<>();
        long cur = endKey;
        int guard = 0;
        while (cur != Long.MIN_VALUE && guard++ < 4096) {
            path.add(BlockPos.of(cur));
            cur = cameFrom.get(cur);
        }
        Collections.reverse(path);
        return path;
    }

    /**
     * Line-of-sight waypoint pruning: skips redundant collinear/open-space intermediate nodes so mounts
     * steer smoothly instead of zig-zagging on the integer grid.
     */
    private static List<BlockPos> smoothWaypoints(BlockQuery world, VehicleSnapshot vehicle, List<BlockPos> raw) {
        if (raw.size() <= 2 || vehicle.kind() == VehicleKind.MINECART) {
            return raw;
        }
        List<BlockPos> result = new ArrayList<>();
        int anchor = 0;
        result.add(raw.get(0));
        while (anchor < raw.size() - 1) {
            int furthest = anchor + 1;
            int maxLookahead = Math.min(raw.size() - 1, anchor + 14);
            for (int probe = maxLookahead; probe > anchor + 1; probe--) {
                if (hasClearDirectLine(world, vehicle, raw.get(anchor), raw.get(probe))) {
                    furthest = probe;
                    break;
                }
            }
            result.add(raw.get(furthest));
            anchor = furthest;
        }
        return result;
    }

    private static boolean hasClearDirectLine(BlockQuery world, VehicleSnapshot vehicle, BlockPos a, BlockPos b) {
        // Don't smooth across significant vertical changes on ground mounts (jumps/steps need explicit nodes)
        if (!vehicle.kind().uses3DPitchSteering() && Math.abs(a.getY() - b.getY()) > 0) {
            return false;
        }
        double dist = Math.sqrt(a.distSqr(b));
        int steps = Math.max(2, (int) Math.ceil(dist * 2.0));
        for (int i = 1; i < steps; i++) {
            double t = (double) i / steps;
            int x = (int) Math.floor(a.getX() + 0.5 + (b.getX() - a.getX()) * t);
            int y = (int) Math.floor(a.getY() + 0.5 + (b.getY() - a.getY()) * t);
            int z = (int) Math.floor(a.getZ() + 0.5 + (b.getZ() - a.getZ()) * t);
            if (!isCellPassable(world, vehicle, x, y, z)) {
                return false;
            }
            if ((vehicle.kind() == VehicleKind.HORSE || vehicle.kind() == VehicleKind.CAMEL || vehicle.kind() == VehicleKind.BOAT)
                    && hasAdjacentWall(world, x, y, z)) {
                return false;
            }
        }
        return true;
    }

    private static List<Waypoint> annotateWaypoints(BlockQuery world, VehicleSnapshot vehicle, List<BlockPos> pts) {
        List<Waypoint> out = new ArrayList<>(pts.size());
        for (int i = 0; i < pts.size(); i++) {
            BlockPos p = pts.get(i);
            BlockPos prev = i > 0 ? pts.get(i - 1) : p;
            int dy = p.getY() - prev.getY();
            double horiz = Math.hypot(p.getX() - prev.getX(), p.getZ() - prev.getZ());
            boolean needsJump = vehicle.kind() == VehicleKind.HORSE && dy >= 2;
            boolean needsDash = vehicle.kind() == VehicleKind.CAMEL && horiz >= 2.8 && hasAirGapBetween(world, prev, p);
            BlockState below = world.get(p.getX(), p.getY() - 1, p.getZ());
            boolean isIce = VehicleSnapshot.isIceBlock(below);
            boolean isShore = vehicle.kind() == VehicleKind.BOAT
                    && !isWater(world.get(p.getX(), p.getY(), p.getZ()))
                    && !isWater(below)
                    && !isIce
                    && isSolidGround(below);
            out.add(new Waypoint(p, needsJump, needsDash, isShore, isIce));
        }
        return out;
    }

    private static boolean hasAirGapBetween(BlockQuery world, BlockPos a, BlockPos b) {
        int steps = Math.max(2, (int) Math.ceil(Math.hypot(b.getX() - a.getX(), b.getZ() - a.getZ())));
        for (int i = 1; i < steps; i++) {
            double t = (double) i / steps;
            int x = (int) Math.floor(a.getX() + 0.5 + (b.getX() - a.getX()) * t);
            int z = (int) Math.floor(a.getZ() + 0.5 + (b.getZ() - a.getZ()) * t);
            if (!isSolidGround(world.get(x, a.getY() - 1, z))) {
                return true;
            }
        }
        return false;
    }

    // ---- Per-vehicle clearance predicates ----

    public static boolean isBoatNavigableAt(BlockQuery world, int x, int y, int z) {
        BlockState at = world.get(x, y, z);
        BlockState below = world.get(x, y - 1, z);
        boolean validSurface = isWater(at) || isWater(below) || VehicleSnapshot.isIceBlock(below) || isSolidGround(below);
        return validSurface && isBoatClearAt(world, x, y, z);
    }

    public static boolean isBoatClearAt(BlockQuery world, int x, int y, int z) {
        BlockState at = world.get(x, y, z);
        BlockState above = world.get(x, y + 1, z);
        BlockState below = world.get(x, y - 1, z);
        // Avoid magma bubble columns (whirlpools sink boats!), lava, cactus, lily pads, and solid blocks
        if (isHazard(at) || isHazard(above) || isHazard(below)) {
            return false;
        }
        if (at.is(Blocks.BUBBLE_COLUMN) || below.is(Blocks.MAGMA_BLOCK) || at.is(Blocks.LILY_PAD)) {
            return false;
        }
        if (!isOpenOrWater(at) || !isOpenAir(above)) {
            return false;
        }
        // Boat width is 1.375 blocks -> verify no solid walls pinching both opposite sides
        boolean solidE = isSolidObstacle(world.get(x + 1, y, z));
        boolean solidW = isSolidObstacle(world.get(x - 1, y, z));
        boolean solidN = isSolidObstacle(world.get(x, y, z - 1));
        boolean solidS = isSolidObstacle(world.get(x, y, z + 1));
        return !(solidE && solidW) && !(solidN && solidS);
    }

    public static boolean isHorseClearAt(BlockQuery world, int x, int y, int z) {
        BlockState below = world.get(x, y - 1, z);
        if (!isSolidGround(below) || isHazard(below)) {
            return false;
        }
        // Horses eject riders in water >= 2 blocks deep!
        if (isWater(world.get(x, y, z)) && isWater(world.get(x, y + 1, z))) {
            return false;
        }
        // Horse + rider height ~2.6 blocks (needs 3-block vertical clearance) & width ~1.4 blocks
        if (!isColumnPassable(world, x, y, z, 3)) {
            return false;
        }
        boolean pinchEW = isSolidObstacle(world.get(x + 1, y, z)) && isSolidObstacle(world.get(x - 1, y, z));
        boolean pinchNS = isSolidObstacle(world.get(x, y, z + 1)) && isSolidObstacle(world.get(x, y, z - 1));
        return !pinchEW && !pinchNS;
    }

    public static boolean isCamelClearAt(BlockQuery world, int x, int y, int z) {
        BlockState below = world.get(x, y - 1, z);
        // Camels can step over fences/walls/solid blocks cleanly; reject hazards & deep water
        if (!isSolidGround(below) && !(below.getBlock() instanceof FenceBlock) && !(below.getBlock() instanceof WallBlock)) {
            return false;
        }
        if (isHazard(below)) {
            return false;
        }
        if (isWater(world.get(x, y, z)) && isWater(world.get(x, y + 1, z))) {
            return false;
        }
        // Camel width is 1.7 blocks and rider eye clearance is ~3 blocks
        if (!isColumnPassable(world, x, y, z, 3)) {
            return false;
        }
        boolean pinchEW = isSolidObstacle(world.get(x + 1, y, z)) && isSolidObstacle(world.get(x - 1, y, z));
        boolean pinchNS = isSolidObstacle(world.get(x, y, z + 1)) && isSolidObstacle(world.get(x, y, z - 1));
        return !pinchEW && !pinchNS;
    }

    /**
     * Happy Ghast has a {@code 4.0 x 4.0} block body -> verify a {@code 5x5x5} clearance envelope centered around
     * {@code (x, y..y+4, z)} (checking corners + center + midpoints for fast exact safety).
     */
    public static boolean isHappyGhastClearAt(BlockQuery world, int x, int y, int z) {
        for (int dy = 0; dy <= 4; dy++) {
            for (int dx = -2; dx <= 2; dx += 2) {
                for (int dz = -2; dz <= 2; dz += 2) {
                    BlockState s = world.get(x + dx, y + dy, z + dz);
                    if (!isOpenAir(s) || isHazard(s)) {
                        return false;
                    }
                }
            }
            // Also check cardinal ±1 blocks so narrow pillars don't slip through the 2-step grid
            for (int d = 0; d < 4; d++) {
                BlockState s = world.get(x + CARD_X[d], y + dy, z + CARD_Z[d]);
                if (!isOpenAir(s) || isHazard(s)) {
                    return false;
                }
            }
        }
        return true;
    }

    public static boolean isNautilusClearAt(BlockQuery world, int x, int y, int z) {
        BlockState at = world.get(x, y, z);
        BlockState above = world.get(x, y + 1, z);
        if (!isWater(at) || isHazard(at) || isHazard(above)) {
            return false;
        }
        return isOpenOrWater(above) && !above.is(Blocks.BUBBLE_COLUMN) && !at.is(Blocks.BUBBLE_COLUMN);
    }

    public static boolean isStriderClearAt(BlockQuery world, int x, int y, int z) {
        BlockState at = world.get(x, y, z);
        BlockState above = world.get(x, y + 1, z);
        BlockState below = world.get(x, y - 1, z);
        // Striders are hurt by water!
        if (isWater(at) || isWater(above) || isWater(below)) {
            return false;
        }
        if (at.is(Blocks.FIRE) || at.is(Blocks.SOUL_FIRE) || at.is(Blocks.CACTUS) || at.is(Blocks.SWEET_BERRY_BUSH)) {
            return false;
        }
        boolean validSupport = isLava(below) || isSolidGround(below);
        if (!validSupport) {
            return false;
        }
        // Feet must be air (or lava top surface if walking across lava); head must be air
        return (isOpenAir(at) || isLava(at)) && isOpenAir(above) && isOpenAir(world.get(x, y + 2, z));
    }

    public static boolean isPigClearAt(BlockQuery world, int x, int y, int z) {
        BlockState below = world.get(x, y - 1, z);
        if (!isSolidGround(below) || isHazard(below)) {
            return false;
        }
        return isColumnPassable(world, x, y, z, 2);
    }

    public static boolean isMinecartRailAt(BlockQuery world, int x, int y, int z) {
        BlockState at = world.get(x, y, z);
        return at.getBlock() instanceof BaseRailBlock && isOpenAir(world.get(x, y + 1, z));
    }

    /**
     * Launch-only surface finder for {@link #findBoatLaunchSpot}: accepts strictly water or ice
     * (never dry stone/dirt shoreline blocks!) so carried boats are placed on water/ice rather than
     * under the player's own dry feet.
     */
    private static int findBoatLaunchSurfaceY(BlockQuery world, int x, int hintY, int z) {
        int waterY = findSurfaceWaterY(world, x, hintY, z);
        if (waterY != Integer.MIN_VALUE) {
            return waterY;
        }
        for (int dy = 1; dy >= -1; dy--) {
            int y = hintY + dy;
            BlockState below = world.get(x, y - 1, z);
            BlockState at = world.get(x, y, z);
            if (VehicleSnapshot.isIceBlock(below) && isOpenAir(at)) {
                return y;
            }
        }
        return Integer.MIN_VALUE;
    }

    private static int findBoatSurfaceY(BlockQuery world, int x, int hintY, int z) {
        int waterY = findSurfaceWaterY(world, x, hintY, z);
        if (waterY != Integer.MIN_VALUE) {
            return waterY;
        }
        // Check ice or shore surface within [-1, +1] of hintY
        for (int dy = 1; dy >= -1; dy--) {
            int y = hintY + dy;
            BlockState below = world.get(x, y - 1, z);
            BlockState at = world.get(x, y, z);
            if ((VehicleSnapshot.isIceBlock(below) || isSolidGround(below)) && isOpenAir(at)) {
                return y;
            }
        }
        return Integer.MIN_VALUE;
    }

    private static int findSurfaceWaterY(BlockQuery world, int x, int hintY, int z) {
        for (int dy = 1; dy >= -2; dy--) {
            int y = hintY + dy;
            BlockState at = world.get(x, y, z);
            BlockState above = world.get(x, y + 1, z);
            if (isWater(at) && isOpenAir(above)) {
                return y;
            }
        }
        return Integer.MIN_VALUE;
    }

    private static boolean hasAdjacentWall(BlockQuery world, int x, int y, int z) {
        for (int d = 0; d < 4; d++) {
            if (isSolidObstacle(world.get(x + CARD_X[d], y, z + CARD_Z[d]))) {
                return true;
            }
        }
        return false;
    }

    private static boolean isColumnPassable(BlockQuery world, int x, int y, int z, int height) {
        for (int dy = 0; dy < height; dy++) {
            BlockState s = world.get(x, y + dy, z);
            if (isHazard(s)) {
                return false;
            }
            if (!isOpenOrWater(s)) {
                return false;
            }
        }
        return true;
    }

    public static boolean isWater(BlockState state) {
        if (state == null) {
            return false;
        }
        return state.getFluidState().getType() == Fluids.WATER
                || state.getFluidState().getType() == Fluids.FLOWING_WATER;
    }

    public static boolean isLava(BlockState state) {
        if (state == null) {
            return false;
        }
        return state.getFluidState().getType() == Fluids.LAVA
                || state.getFluidState().getType() == Fluids.FLOWING_LAVA;
    }

    private static boolean isHazard(BlockState state) {
        if (state == null) {
            return false;
        }
        return isLava(state)
                || state.is(Blocks.FIRE)
                || state.is(Blocks.SOUL_FIRE)
                || state.is(Blocks.CAMPFIRE)
                || state.is(Blocks.SOUL_CAMPFIRE)
                || state.is(Blocks.CACTUS)
                || state.is(Blocks.SWEET_BERRY_BUSH)
                || state.is(Blocks.WITHER_ROSE)
                || state.is(Blocks.MAGMA_BLOCK);
    }

    private static boolean hasCollision(BlockState state) {
        if (state == null || state.isAir()) {
            return false;
        }
        return !state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).isEmpty();
    }

    private static boolean isOpenAir(BlockState state) {
        if (state == null) {
            return true;
        }
        return state.isAir()
                || (!hasCollision(state) && state.getFluidState().isEmpty() && !isHazard(state));
    }

    private static boolean isOpenOrWater(BlockState state) {
        return isOpenAir(state) || isWater(state);
    }

    private static boolean isSolidObstacle(BlockState state) {
        return hasCollision(state);
    }

    private static boolean isSolidGround(BlockState state) {
        if (state == null || state.isAir() || isWater(state) || isLava(state) || isHazard(state)) {
            return false;
        }
        return hasCollision(state);
    }
}
