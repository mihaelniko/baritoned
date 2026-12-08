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

package baritone.process.explore;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;

import java.util.*;

/**
 * Pure, player-anchored swath-spaced frontier planner for {@link baritone.process.ExploreProcess}.
 * <p>
 * Spaces frontier waypoints by {@code max(2, 2 * renderDistance - 2)} chunks on Chebyshev rings
 * without duplicate coordinates, ranks candidate frontiers closest to the player's current
 * position (with directional continuity), and tracks unreachable sector blacklists.
 */
public final class SwathFrontierPlanner {

    public enum ChunkStatus {
        EXPLORED,
        NOT_EXPLORED,
        UNKNOWN
    }

    @FunctionalInterface
    public interface StatusLookup {
        ChunkStatus check(int chunkX, int chunkZ);
    }

    private final int originChunkX;
    private final int originChunkZ;
    private final int swathStepChunks;
    private final LongOpenHashSet blacklistedChunks = new LongOpenHashSet();
    private int completedRing = 0;

    public SwathFrontierPlanner(int originChunkX, int originChunkZ, int renderDistanceChunks) {
        this.originChunkX = originChunkX;
        this.originChunkZ = originChunkZ;
        this.swathStepChunks = computeSwathStep(renderDistanceChunks);
    }

    public static int computeSwathStep(int renderDistanceChunks) {
        int raw = 2 * Math.max(2, renderDistanceChunks) - 2;
        return Math.max(2, Math.min(32, raw));
    }

    public int swathStepChunks() {
        return swathStepChunks;
    }

    public int completedRing() {
        return completedRing;
    }

    public void blacklistChunk(int chunkX, int chunkZ) {
        blacklistedChunks.add(ChunkPos.pack(chunkX, chunkZ));
    }

    public boolean isBlacklisted(int chunkX, int chunkZ) {
        return blacklistedChunks.contains(ChunkPos.pack(chunkX, chunkZ));
    }

    public int blacklistSize() {
        return blacklistedChunks.size();
    }

    /**
     * Collects up to {@code desiredCount} unexplored swath-center block coordinates, prioritized
     * closest to {@code (playerChunkX, playerChunkZ)} with a gentle continuity bonus along
     * {@code (headingX, headingZ)}.
     *
     * @return list of block centers, or {@code null} if a region is still loading ({@link ChunkStatus#UNKNOWN})
     */
    public List<BlockPos> nextFrontierTargets(
            int playerChunkX,
            int playerChunkZ,
            double headingX,
            double headingZ,
            int desiredCount,
            int maxRingAdvance,
            StatusLookup lookup
    ) {
        int limit = Math.max(1, desiredCount);
        List<BlockPos> candidates = new ArrayList<>(limit * 2);
        int maxRing = completedRing + Math.max(4, maxRingAdvance);

        for (int ring = completedRing; ring <= maxRing; ring++) {
            boolean anyUnexploredInRing = false;
            int minD = -ring;
            int maxD = ring;

            if (ring == 0) {
                ChunkStatus status = evaluateCandidate(originChunkX, originChunkZ, lookup, candidates);
                if (status == ChunkStatus.UNKNOWN) {
                    return null;
                }
                if (status == ChunkStatus.NOT_EXPLORED) {
                    anyUnexploredInRing = true;
                }
            } else {
                // Top and bottom edges: dx in [-ring, ring], dz = ±ring
                for (int dx = minD; dx <= maxD; dx++) {
                    for (int dz : new int[]{minD, maxD}) {
                        ChunkStatus status = evaluateCandidate(
                                originChunkX + dx * swathStepChunks,
                                originChunkZ + dz * swathStepChunks,
                                lookup,
                                candidates
                        );
                        if (status == ChunkStatus.UNKNOWN) {
                            return null;
                        }
                        if (status == ChunkStatus.NOT_EXPLORED) {
                            anyUnexploredInRing = true;
                        }
                    }
                }
                // Left and right edges (excluding corners already visited above): dz in (-ring, ring)
                for (int dz = minD + 1; dz <= maxD - 1; dz++) {
                    for (int dx : new int[]{minD, maxD}) {
                        ChunkStatus status = evaluateCandidate(
                                originChunkX + dx * swathStepChunks,
                                originChunkZ + dz * swathStepChunks,
                                lookup,
                                candidates
                        );
                        if (status == ChunkStatus.UNKNOWN) {
                            return null;
                        }
                        if (status == ChunkStatus.NOT_EXPLORED) {
                            anyUnexploredInRing = true;
                        }
                    }
                }
            }

            if (!anyUnexploredInRing && ring == completedRing) {
                completedRing = ring + 1;
            }
            if (candidates.size() >= limit) {
                break;
            }
        }

        if (candidates.isEmpty()) {
            return Collections.emptyList();
        }

        // Player-anchored ranking with directional continuity bonus
        double hLen = Math.hypot(headingX, headingZ);
        double hx = hLen > 1e-4 ? headingX / hLen : 0.0;
        double hz = hLen > 1e-4 ? headingZ / hLen : 0.0;
        double px = (playerChunkX << 4) + 8.0;
        double pz = (playerChunkZ << 4) + 8.0;

        candidates.sort(Comparator.comparingDouble(pos -> {
            double dx = pos.getX() - px;
            double dz = pos.getZ() - pz;
            double dist = Math.hypot(dx, dz);
            double dot = dist > 1e-4 ? (dx * hx + dz * hz) / dist : 0.0;
            // Up to 15% effective distance discount for frontiers aligned with current travel heading
            return dist * (1.0 - 0.15 * dot);
        }));

        if (candidates.size() > limit) {
            return new ArrayList<>(candidates.subList(0, limit));
        }
        return candidates;
    }

    private ChunkStatus evaluateCandidate(int cx, int cz, StatusLookup lookup, List<BlockPos> out) {
        if (isBlacklisted(cx, cz)) {
            return ChunkStatus.EXPLORED;
        }
        ChunkStatus status = lookup.check(cx, cz);
        if (status == ChunkStatus.NOT_EXPLORED) {
            out.add(new BlockPos((cx << 4) + 8, 0, (cz << 4) + 8));
        }
        return status;
    }
}
