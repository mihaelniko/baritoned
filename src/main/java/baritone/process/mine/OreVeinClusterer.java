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

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.core.BlockPos;

import java.util.*;

/**
 * Pure, O(N) 26-connected ore vein clusterer, nearest-neighbor + 2-opt tour optimizer, and
 * full-vein unreachable blacklist helper for {@link baritone.process.MineProcess}.
 */
public final class OreVeinClusterer {

    public static final class Vein {
        public final List<BlockPos> blocks;
        public final double cx;
        public final double cy;
        public final double cz;

        public Vein(List<BlockPos> blocks) {
            this.blocks = blocks;
            double sx = 0, sy = 0, sz = 0;
            for (BlockPos p : blocks) {
                sx += p.getX();
                sy += p.getY();
                sz += p.getZ();
            }
            int n = Math.max(1, blocks.size());
            this.cx = sx / n;
            this.cy = sy / n;
            this.cz = sz / n;
        }

        public double distSqTo(double x, double y, double z) {
            double dx = cx - x;
            double dy = cy - y;
            double dz = cz - z;
            return dx * dx + dy * dy + dz * dz;
        }

        public double distTo(Vein other) {
            double dx = cx - other.cx;
            double dy = cy - other.cy;
            double dz = cz - other.cz;
            return Math.sqrt(dx * dx + dy * dy + dz * dz);
        }

        public BlockPos nearestBlock(BlockPos from) {
            BlockPos best = blocks.get(0);
            double bestDist = best.distSqr(from);
            for (int i = 1; i < blocks.size(); i++) {
                BlockPos cand = blocks.get(i);
                double d = cand.distSqr(from);
                if (d < bestDist) {
                    bestDist = d;
                    best = cand;
                }
            }
            return best;
        }
    }

    private OreVeinClusterer() {
    }

    /**
     * Partitions {@code positions} into 26-connected veins (Chebyshev distance 1) in O(N).
     */
    public static List<Vein> cluster(Collection<BlockPos> positions) {
        if (positions == null || positions.isEmpty()) {
            return Collections.emptyList();
        }
        Long2ObjectOpenHashMap<BlockPos> remaining = new Long2ObjectOpenHashMap<>(positions.size());
        for (BlockPos p : positions) {
            remaining.put(p.asLong(), p.immutable());
        }

        List<Vein> veins = new ArrayList<>();
        ArrayDeque<BlockPos> queue = new ArrayDeque<>();

        while (!remaining.isEmpty()) {
            long firstKey = remaining.keySet().iterator().nextLong();
            BlockPos seed = remaining.remove(firstKey);
            List<BlockPos> members = new ArrayList<>();
            queue.add(seed);

            while (!queue.isEmpty()) {
                BlockPos cur = queue.poll();
                members.add(cur);
                int cx = cur.getX();
                int cy = cur.getY();
                int cz = cur.getZ();
                for (int dx = -1; dx <= 1; dx++) {
                    for (int dy = -1; dy <= 1; dy++) {
                        for (int dz = -1; dz <= 1; dz++) {
                            if (dx == 0 && dy == 0 && dz == 0) {
                                continue;
                            }
                            long nk = BlockPos.asLong(cx + dx, cy + dy, cz + dz);
                            BlockPos neighbor = remaining.remove(nk);
                            if (neighbor != null) {
                                queue.add(neighbor);
                            }
                        }
                    }
                }
            }
            veins.add(new Vein(members));
        }
        return veins;
    }

    /**
     * Orders {@code veins} starting from {@code origin} via nearest-neighbor greedy tour followed
     * by bounded 2-opt local swaps.
     */
    public static List<Vein> orderVeins2Opt(List<Vein> veins, BlockPos origin) {
        int n = veins.size();
        if (n <= 1) {
            return new ArrayList<>(veins);
        }

        // Nearest-neighbor initial tour
        boolean[] used = new boolean[n];
        List<Vein> tour = new ArrayList<>(n);
        double curX = origin.getX();
        double curY = origin.getY();
        double curZ = origin.getZ();

        for (int step = 0; step < n; step++) {
            int bestIdx = -1;
            double bestDistSq = Double.POSITIVE_INFINITY;
            for (int i = 0; i < n; i++) {
                if (used[i]) {
                    continue;
                }
                double d = veins.get(i).distSqTo(curX, curY, curZ);
                if (d < bestDistSq) {
                    bestDistSq = d;
                    bestIdx = i;
                }
            }
            used[bestIdx] = true;
            Vein chosen = veins.get(bestIdx);
            tour.add(chosen);
            curX = chosen.cx;
            curY = chosen.cy;
            curZ = chosen.cz;
        }

        // Bounded 2-opt refinement (keep tour[0] anchored closest to player)
        int optLimit = Math.min(n, 48);
        boolean improved = true;
        int passes = 0;
        while (improved && passes < 8) {
            improved = false;
            passes++;
            for (int i = 1; i < optLimit - 1; i++) {
                for (int k = i + 1; k < optLimit; k++) {
                    double before = tour.get(i - 1).distTo(tour.get(i))
                            + (k + 1 < optLimit ? tour.get(k).distTo(tour.get(k + 1)) : 0.0);
                    double after = tour.get(i - 1).distTo(tour.get(k))
                            + (k + 1 < optLimit ? tour.get(i).distTo(tour.get(k + 1)) : 0.0);
                    if (after + 1e-4 < before) {
                        Collections.reverse(tour.subList(i, k + 1));
                        improved = true;
                    }
                }
            }
        }
        return tour;
    }

    /**
     * Produces a compact, vein-ordered goal target list: all blocks of the closest/active vein
     * (sorted nearest-first) followed by the nearest entry block of subsequent veins in 2-opt
     * order, up to {@code maxTargets}.
     */
    public static List<BlockPos> selectGoalTargets(List<BlockPos> allOres, BlockPos playerPos, int maxTargets) {
        if (allOres == null || allOres.isEmpty()) {
            return Collections.emptyList();
        }
        List<Vein> ordered = orderVeins2Opt(cluster(allOres), playerPos);
        List<BlockPos> selected = new ArrayList<>(Math.min(maxTargets, allOres.size()));

        // Include every block of the primary vein so it gets completely harvested before moving on
        Vein primary = ordered.get(0);
        List<BlockPos> primarySorted = new ArrayList<>(primary.blocks);
        primarySorted.sort(Comparator.comparingDouble(playerPos::distSqr));
        for (BlockPos p : primarySorted) {
            selected.add(p);
            if (selected.size() >= maxTargets) {
                return selected;
            }
        }

        // Add the nearest entry block of subsequent veins as fallback/lookahead goals
        BlockPos prevAnchor = primarySorted.get(primarySorted.size() - 1);
        for (int i = 1; i < ordered.size() && selected.size() < maxTargets; i++) {
            BlockPos entry = ordered.get(i).nearestBlock(prevAnchor);
            selected.add(entry);
            prevAnchor = entry;
        }
        return selected;
    }

    /**
     * Selects a single committed 26-connected vein to finish completely before moving to any other vein.
     * If {@code committedVein} still has at least one block present in {@code allBlocks}, expands the
     * full 26-connected component containing those remaining blocks (picking up any newly revealed
     * branches/logs of the same tree or vein) and updates {@code committedVein} in place.
     * Otherwise chooses the vein whose nearest block is closest to {@code origin}, commits to it,
     * and returns its blocks sorted bottom-to-top then nearest-first.
     */
    public static List<BlockPos> selectCommittedVein(
            Collection<BlockPos> allBlocks,
            LongOpenHashSet committedVein,
            BlockPos origin
    ) {
        if (allBlocks == null || allBlocks.isEmpty()) {
            committedVein.clear();
            return Collections.emptyList();
        }
        Long2ObjectOpenHashMap<BlockPos> pool = new Long2ObjectOpenHashMap<>(allBlocks.size());
        for (BlockPos p : allBlocks) {
            pool.put(p.asLong(), p.immutable());
        }

        // 1. Continue existing committed vein if any of its blocks remain
        if (!committedVein.isEmpty()) {
            List<BlockPos> seeds = new ArrayList<>();
            var it = committedVein.iterator();
            while (it.hasNext()) {
                long k = it.nextLong();
                BlockPos existing = pool.remove(k);
                if (existing != null) {
                    seeds.add(existing);
                }
            }
            if (!seeds.isEmpty()) {
                List<BlockPos> active = expandFromSeeds(seeds, pool);
                committedVein.clear();
                for (BlockPos p : active) {
                    committedVein.add(p.asLong());
                }
                active.sort(Comparator.comparingInt((BlockPos p) -> p.getY())
                        .thenComparingDouble(p -> p.distSqr(origin)));
                return active;
            }
            committedVein.clear();
        }

        // 2. Otherwise cluster and pick the vein with the closest nearest block (not 3D centroid)
        List<Vein> veins = cluster(allBlocks);
        if (veins.isEmpty()) {
            return Collections.emptyList();
        }
        Vein best = veins.get(0);
        double bestDistSq = best.nearestBlock(origin).distSqr(origin);
        for (int i = 1; i < veins.size(); i++) {
            Vein cand = veins.get(i);
            double d = cand.nearestBlock(origin).distSqr(origin);
            if (d < bestDistSq) {
                bestDistSq = d;
                best = cand;
            }
        }
        committedVein.clear();
        List<BlockPos> chosen = new ArrayList<>(best.blocks);
        for (BlockPos p : chosen) {
            committedVein.add(p.asLong());
        }
        chosen.sort(Comparator.comparingInt((BlockPos p) -> p.getY())
                .thenComparingDouble(p -> p.distSqr(origin)));
        return chosen;
    }

    private static List<BlockPos> expandFromSeeds(List<BlockPos> seeds, Long2ObjectOpenHashMap<BlockPos> pool) {
        List<BlockPos> vein = new ArrayList<>(seeds.size() + 8);
        ArrayDeque<BlockPos> queue = new ArrayDeque<>(seeds);
        while (!queue.isEmpty()) {
            BlockPos cur = queue.poll();
            vein.add(cur);
            int cx = cur.getX();
            int cy = cur.getY();
            int cz = cur.getZ();
            for (int dx = -1; dx <= 1; dx++) {
                for (int dy = -1; dy <= 1; dy++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        if (dx == 0 && dy == 0 && dz == 0) {
                            continue;
                        }
                        long nk = BlockPos.asLong(cx + dx, cy + dy, cz + dz);
                        BlockPos neighbor = pool.remove(nk);
                        if (neighbor != null) {
                            queue.add(neighbor);
                        }
                    }
                }
            }
        }
        return vein;
    }

    /**
     * Extracts the entire 26-connected vein containing {@code seed} from {@code candidates} in O(N)
     * so unreachable veins can be blacklisted cleanly in a single failure step.
     */
    public static List<BlockPos> extractConnectedVein(BlockPos seed, Collection<BlockPos> candidates) {
        if (seed == null) {
            return Collections.emptyList();
        }
        Long2ObjectOpenHashMap<BlockPos> pool = new Long2ObjectOpenHashMap<>(candidates.size());
        for (BlockPos p : candidates) {
            pool.put(p.asLong(), p.immutable());
        }
        pool.remove(seed.asLong());

        List<BlockPos> vein = new ArrayList<>();
        ArrayDeque<BlockPos> queue = new ArrayDeque<>();
        LongOpenHashSet visited = new LongOpenHashSet();
        visited.add(seed.asLong());
        queue.add(seed.immutable());

        while (!queue.isEmpty()) {
            BlockPos cur = queue.poll();
            vein.add(cur);
            int cx = cur.getX();
            int cy = cur.getY();
            int cz = cur.getZ();
            for (int dx = -1; dx <= 1; dx++) {
                for (int dy = -1; dy <= 1; dy++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        if (dx == 0 && dy == 0 && dz == 0) {
                            continue;
                        }
                        long nk = BlockPos.asLong(cx + dx, cy + dy, cz + dz);
                        if (visited.add(nk)) {
                            BlockPos neighbor = pool.remove(nk);
                            if (neighbor != null) {
                                queue.add(neighbor);
                            }
                        }
                    }
                }
            }
        }
        return vein;
    }
}
