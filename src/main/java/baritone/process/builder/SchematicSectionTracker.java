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

package baritone.process.builder;

import baritone.api.schematic.ISchematic;
import baritone.api.utils.BetterBlockPos;
import baritone.utils.BlockStateInterface;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.core.Vec3i;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.function.BiPredicate;

/**
 * Chunked {@code 16x16x16} section-bitset tracker for {@link baritone.process.BuilderProcess}.
 * <p>
 * Instead of running an O(W * H * L) full scan over an entire schematic on every recalc, each
 * {@code 16x16x16} section tracks a dirty flag and a 4,096-bit {@link BitSet} of currently
 * incorrect voxels. Block changes and chunk loads mark only the intersecting sections dirty,
 * and {@link #refresh} sweeps dirty/unevaluated sections nearest-first around the player.
 */
public final class SchematicSectionTracker {

    private static final int SECTION_BITS = 16 * 16 * 16;

    private final int originX;
    private final int originY;
    private final int originZ;
    private final int widthX;
    private final int heightY;
    private final int lengthZ;
    private final int secCountX;
    private final int secCountY;
    private final int secCountZ;

    private final Long2ObjectOpenHashMap<SectionEntry> sections = new Long2ObjectOpenHashMap<>();
    private final LongOpenHashSet dirtySections = new LongOpenHashSet();
    private boolean sweepCompletedOnce = false;

    public SchematicSectionTracker(Vec3i origin, int widthX, int heightY, int lengthZ) {
        this.originX = origin.getX();
        this.originY = origin.getY();
        this.originZ = origin.getZ();
        this.widthX = Math.max(0, widthX);
        this.heightY = Math.max(0, heightY);
        this.lengthZ = Math.max(0, lengthZ);
        this.secCountX = (this.widthX + 15) >> 4;
        this.secCountY = (this.heightY + 15) >> 4;
        this.secCountZ = (this.lengthZ + 15) >> 4;
    }

    public static long sectionKey(int sx, int sy, int sz) {
        return (((long) (sx & 0x1FFFFF)) << 42)
                | (((long) (sz & 0x1FFFFF)) << 21)
                | ((long) (sy & 0x1FFFFF));
    }

    private static int localIndex(int lx, int ly, int lz) {
        return ((ly & 15) << 8) | ((lz & 15) << 4) | (lx & 15);
    }

    public int totalSections() {
        return secCountX * secCountY * secCountZ;
    }

    public int evaluatedSectionCount() {
        return sections.size();
    }

    public int dirtySectionCount() {
        return dirtySections.size();
    }

    /**
     * Marks all sections dirty (e.g., on layer change or schematic repeat).
     */
    public void invalidateAll() {
        sections.clear();
        dirtySections.clear();
        sweepCompletedOnce = false;
    }

    /**
     * Marks the section containing world block {@code (wx, wy, wz)} dirty if inside schematic bounds.
     */
    public void markBlockDirty(int wx, int wy, int wz) {
        int lx = wx - originX;
        int ly = wy - originY;
        int lz = wz - originZ;
        if (lx < 0 || ly < 0 || lz < 0 || lx >= widthX || ly >= heightY || lz >= lengthZ) {
            return;
        }
        long key = sectionKey(lx >> 4, ly >> 4, lz >> 4);
        synchronized (this) {
            dirtySections.add(key);
        }
    }

    /**
     * Marks every schematic section overlapping Minecraft chunk {@code (chunkX, chunkZ)} dirty.
     */
    public void markChunkDirty(int chunkX, int chunkZ) {
        int chunkMinX = chunkX << 4;
        int chunkMaxX = chunkMinX + 15;
        int chunkMinZ = chunkZ << 4;
        int chunkMaxZ = chunkMinZ + 15;

        int minLx = Math.max(0, chunkMinX - originX);
        int maxLx = Math.min(widthX - 1, chunkMaxX - originX);
        int minLz = Math.max(0, chunkMinZ - originZ);
        int maxLz = Math.min(lengthZ - 1, chunkMaxZ - originZ);
        if (minLx > maxLx || minLz > maxLz) {
            return;
        }

        int minSx = minLx >> 4;
        int maxSx = maxLx >> 4;
        int minSz = minLz >> 4;
        int maxSz = maxLz >> 4;

        synchronized (this) {
            for (int sx = minSx; sx <= maxSx; sx++) {
                for (int sz = minSz; sz <= maxSz; sz++) {
                    for (int sy = 0; sy < secCountY; sy++) {
                        dirtySections.add(sectionKey(sx, sy, sz));
                    }
                }
            }
        }
    }

    /**
     * Fast single-voxel update (e.g. from local tick scan around the player) without re-scanning an
     * entire section.
     */
    public void updateVoxel(int wx, int wy, int wz, boolean correct) {
        int lx = wx - originX;
        int ly = wy - originY;
        int lz = wz - originZ;
        if (lx < 0 || ly < 0 || lz < 0 || lx >= widthX || ly >= heightY || lz >= lengthZ) {
            return;
        }
        long key = sectionKey(lx >> 4, ly >> 4, lz >> 4);
        synchronized (this) {
            SectionEntry entry = sections.get(key);
            if (entry == null) {
                return;
            }
            int bit = localIndex(lx, ly, lz);
            if (correct) {
                entry.incorrectBits.clear(bit);
            } else {
                entry.incorrectBits.set(bit);
            }
        }
    }

    /**
     * Sweeps dirty and unevaluated sections nearest-first around {@code playerPos}, up to
     * {@code maxSectionsBudget} sections per call, and collects up to {@code maxIncorrect}
     * incorrect world positions into {@code outIncorrect}.
     *
     * @return {@code true} if any incorrect positions exist OR unevaluated sections remain
     */
    public boolean refresh(
            BlockStateInterface bsi,
            ISchematic schematic,
            List<BlockState> approxPlaceable,
            BetterBlockPos playerPos,
            BiPredicate<BlockState, BlockState> validator,
            LongOpenHashSet observedCompleted,
            int maxSectionsBudget,
            int maxIncorrect,
            Set<BetterBlockPos> outIncorrect
    ) {
        if (widthX <= 0 || heightY <= 0 || lengthZ <= 0) {
            outIncorrect.clear();
            return false;
        }

        int pSx = (playerPos.x - originX) >> 4;
        int pSy = (playerPos.y - originY) >> 4;
        int pSz = (playerPos.z - originZ) >> 4;

        List<SectionCoord> worklist = new ArrayList<>();
        synchronized (this) {
            if (!sweepCompletedOnce) {
                for (int sy = 0; sy < secCountY; sy++) {
                    for (int sz = 0; sz < secCountZ; sz++) {
                        for (int sx = 0; sx < secCountX; sx++) {
                            long k = sectionKey(sx, sy, sz);
                            if (!sections.containsKey(k) || dirtySections.contains(k)) {
                                worklist.add(new SectionCoord(sx, sy, sz, k));
                            }
                        }
                    }
                }
            } else if (!dirtySections.isEmpty()) {
                for (long k : dirtySections) {
                    int sx = (int) ((k >>> 42) & 0x1FFFFFL);
                    int sz = (int) ((k >>> 21) & 0x1FFFFFL);
                    int sy = (int) (k & 0x1FFFFFL);
                    if (sx < secCountX && sy < secCountY && sz < secCountZ) {
                        worklist.add(new SectionCoord(sx, sy, sz, k));
                    }
                }
            }
        }

        worklist.sort(Comparator.comparingInt(c -> c.distSq(pSx, pSy, pSz)));

        int evaluatedThisTick = 0;
        int limit = Math.max(1, maxSectionsBudget);
        for (SectionCoord sc : worklist) {
            if (evaluatedThisTick >= limit) {
                break;
            }
            // Remove from dirty BEFORE scanning so concurrent block changes during scanSection stay dirty
            synchronized (this) {
                dirtySections.remove(sc.key);
            }
            SectionEntry entry = scanSection(sc, bsi, schematic, approxPlaceable, validator, observedCompleted);
            synchronized (this) {
                sections.put(sc.key, entry);
            }
            evaluatedThisTick++;
        }

        boolean hasUnevaluated;
        synchronized (this) {
            hasUnevaluated = sections.size() < totalSections();
            if (!hasUnevaluated) {
                sweepCompletedOnce = true;
            }
        }

        // Collect incorrect positions nearest-first across evaluated sections.
        List<SectionEntry> nonEmpty = new ArrayList<>();
        synchronized (this) {
            for (SectionEntry entry : sections.values()) {
                if (!entry.incorrectBits.isEmpty()) {
                    nonEmpty.add(entry);
                }
            }
        }
        nonEmpty.sort(Comparator.comparingInt(e -> e.distSq(pSx, pSy, pSz)));

        outIncorrect.clear();
        for (SectionEntry entry : nonEmpty) {
            int baseX = originX + (entry.sx << 4);
            int baseY = originY + (entry.sy << 4);
            int baseZ = originZ + (entry.sz << 4);
            BitSet bits = entry.incorrectBits;
            for (int bit = bits.nextSetBit(0); bit >= 0; bit = bits.nextSetBit(bit + 1)) {
                int lx = bit & 15;
                int lz = (bit >>> 4) & 15;
                int ly = (bit >>> 8) & 15;
                outIncorrect.add(new BetterBlockPos(baseX + lx, baseY + ly, baseZ + lz));
                if (outIncorrect.size() >= maxIncorrect) {
                    return true;
                }
            }
        }

        return !outIncorrect.isEmpty() || hasUnevaluated || !dirtySections.isEmpty();
    }

    private SectionEntry scanSection(
            SectionCoord sc,
            BlockStateInterface bsi,
            ISchematic schematic,
            List<BlockState> approxPlaceable,
            BiPredicate<BlockState, BlockState> validator,
            LongOpenHashSet observedCompleted
    ) {
        SectionEntry entry = new SectionEntry(sc.sx, sc.sy, sc.sz);
        int startX = sc.sx << 4;
        int startY = sc.sy << 4;
        int startZ = sc.sz << 4;
        int endX = Math.min(widthX, startX + 16);
        int endY = Math.min(heightY, startY + 16);
        int endZ = Math.min(lengthZ, startZ + 16);

        for (int ly = startY; ly < endY; ly++) {
            int wy = originY + ly;
            for (int lz = startZ; lz < endZ; lz++) {
                int wz = originZ + lz;
                for (int lx = startX; lx < endX; lx++) {
                    int wx = originX + lx;
                    BlockState current = bsi.get0(wx, wy, wz);
                    if (!schematic.inSchematic(lx, ly, lz, current)) {
                        continue;
                    }
                    long hash = BetterBlockPos.longHash(wx, wy, wz);
                    if (bsi.worldContainsLoadedChunk(wx, wz)) {
                        BlockState desired = schematic.desiredState(lx, ly, lz, current, approxPlaceable);
                        if (validator.test(current, desired)) {
                            observedCompleted.add(hash);
                        } else {
                            observedCompleted.remove(hash);
                            entry.incorrectBits.set(localIndex(lx, ly, lz));
                        }
                    } else if (!observedCompleted.contains(hash)) {
                        entry.incorrectBits.set(localIndex(lx, ly, lz));
                    }
                }
            }
        }
        return entry;
    }

    private static final class SectionCoord {
        final int sx;
        final int sy;
        final int sz;
        final long key;

        SectionCoord(int sx, int sy, int sz, long key) {
            this.sx = sx;
            this.sy = sy;
            this.sz = sz;
            this.key = key;
        }

        int distSq(int pSx, int pSy, int pSz) {
            int dx = sx - pSx;
            int dy = sy - pSy;
            int dz = sz - pSz;
            return dx * dx + dy * dy + dz * dz;
        }
    }

    private static final class SectionEntry {
        final int sx;
        final int sy;
        final int sz;
        final BitSet incorrectBits = new BitSet(SECTION_BITS);

        SectionEntry(int sx, int sy, int sz) {
            this.sx = sx;
            this.sy = sy;
            this.sz = sz;
        }

        int distSq(int pSx, int pSy, int pSz) {
            int dx = sx - pSx;
            int dy = sy - pSy;
            int dz = sz - pSz;
            return dx * dx + dy * dy + dz * dz;
        }
    }
}
