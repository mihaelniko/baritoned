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

package baritone.utils.schematic;

import baritone.api.schematic.AbstractSchematic;
import baritone.api.schematic.IStaticSchematic;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Memory-efficient sparse {@link IStaticSchematic} partitioned into {@code 16x16x16} bit-packed
 * paletted sections. All-air sections consume zero memory, and uniform non-air sections store a
 * single {@link BlockState} reference without allocating a bit-packed array.
 */
public class SparseSchematic extends AbstractSchematic implements IStaticSchematic {

    private static final BlockState AIR = Blocks.AIR.defaultBlockState();
    private static final int SECTION_VOLUME = 16 * 16 * 16;

    protected final Long2ObjectOpenHashMap<Section> sections;
    protected long nonAirCount;

    protected SparseSchematic() {
        this.sections = new Long2ObjectOpenHashMap<>();
    }

    public SparseSchematic(int widthX, int heightY, int lengthZ, Long2ObjectOpenHashMap<Section> sections, long nonAirCount) {
        super(widthX, heightY, lengthZ);
        this.sections = sections;
        this.nonAirCount = nonAirCount;
    }

    public static long sectionKey(int sx, int sy, int sz) {
        return (((long) (sx & 0x1FFFFF)) << 42)
                | (((long) (sz & 0x1FFFFF)) << 21)
                | ((long) (sy & 0x1FFFFF));
    }

    private static int localIndex(int x, int y, int z) {
        return ((y & 15) << 8) | ((z & 15) << 4) | (x & 15);
    }

    @Override
    public BlockState desiredState(int x, int y, int z, BlockState current, List<BlockState> approxPlaceable) {
        return getDirect(x, y, z);
    }

    @Override
    public BlockState getDirect(int x, int y, int z) {
        if (x < 0 || y < 0 || z < 0 || x >= this.x || y >= this.y || z >= this.z) {
            return AIR;
        }
        Section section = sections.get(sectionKey(x >> 4, y >> 4, z >> 4));
        if (section == null) {
            return AIR;
        }
        return section.get(localIndex(x, y, z));
    }

    @Override
    public BlockState[] getColumn(int x, int z) {
        BlockState[] column = new BlockState[this.y];
        Arrays.fill(column, AIR);
        if (x < 0 || z < 0 || x >= this.x || z >= this.z) {
            return column;
        }
        int sx = x >> 4;
        int sz = z >> 4;
        int numSecY = (this.y + 15) >> 4;
        int lx = x & 15;
        int lz = z & 15;
        int xzOffset = (lz << 4) | lx;
        for (int sy = 0; sy < numSecY; sy++) {
            Section section = sections.get(sectionKey(sx, sy, sz));
            if (section == null) {
                continue;
            }
            int baseY = sy << 4;
            int maxLy = Math.min(16, this.y - baseY);
            if (section.uniformState != null) {
                Arrays.fill(column, baseY, baseY + maxLy, section.uniformState);
            } else {
                for (int ly = 0; ly < maxLy; ly++) {
                    column[baseY + ly] = section.get((ly << 8) | xzOffset);
                }
            }
        }
        return column;
    }

    public int sectionCount() {
        return sections.size();
    }

    public long nonAirCount() {
        return nonAirCount;
    }

    public boolean hasSection(int sx, int sy, int sz) {
        return sections.containsKey(sectionKey(sx, sy, sz));
    }

    protected void adopt(Builder builder) {
        this.x = builder.widthX;
        this.y = builder.heightY;
        this.z = builder.lengthZ;
        this.sections.clear();
        this.nonAirCount = builder.buildSectionsInto(this.sections);
    }

    /**
     * Compact immutable 16x16x16 schematic section.
     */
    public static final class Section {
        final BlockState uniformState;
        final BlockState[] palette;
        final int bitsPerEntry;
        final int entriesPerLong;
        final long mask;
        final long[] data;

        private Section(BlockState uniformState) {
            this.uniformState = uniformState;
            this.palette = null;
            this.bitsPerEntry = 0;
            this.entriesPerLong = 0;
            this.mask = 0L;
            this.data = null;
        }

        private Section(BlockState[] palette, int bitsPerEntry, long[] data) {
            this.uniformState = null;
            this.palette = palette;
            this.bitsPerEntry = bitsPerEntry;
            this.entriesPerLong = 64 / bitsPerEntry;
            this.mask = (1L << bitsPerEntry) - 1L;
            this.data = data;
        }

        BlockState get(int index) {
            if (uniformState != null) {
                return uniformState;
            }
            int wordIdx = index / entriesPerLong;
            int bitOffset = (index - wordIdx * entriesPerLong) * bitsPerEntry;
            int paletteIdx = (int) ((data[wordIdx] >>> bitOffset) & mask);
            return palette[paletteIdx];
        }

        public boolean isUniform() {
            return uniformState != null;
        }

        public int bitsPerEntry() {
            return bitsPerEntry;
        }
    }

    /**
     * Single-pass streaming builder that packs sections on finalization without allocating a dense
     * {@code BlockState[W][L][H]} array.
     */
    public static final class Builder {
        private final int widthX;
        private final int heightY;
        private final int lengthZ;
        private final Long2ObjectOpenHashMap<MutableSection> sections = new Long2ObjectOpenHashMap<>();

        public Builder(int widthX, int heightY, int lengthZ) {
            this.widthX = Math.max(0, widthX);
            this.heightY = Math.max(0, heightY);
            this.lengthZ = Math.max(0, lengthZ);
        }

        public void set(int x, int y, int z, BlockState state) {
            if (x < 0 || y < 0 || z < 0 || x >= widthX || y >= heightY || z >= lengthZ) {
                return;
            }
            if (state == null || state == AIR) {
                long key = sectionKey(x >> 4, y >> 4, z >> 4);
                MutableSection sec = sections.get(key);
                if (sec != null) {
                    sec.set(localIndex(x, y, z), AIR);
                }
                return;
            }
            long key = sectionKey(x >> 4, y >> 4, z >> 4);
            MutableSection sec = sections.get(key);
            if (sec == null) {
                sec = new MutableSection();
                sections.put(key, sec);
            }
            sec.set(localIndex(x, y, z), state);
        }

        long buildSectionsInto(Long2ObjectOpenHashMap<Section> dest) {
            long totalNonAir = 0;
            for (Long2ObjectOpenHashMap.Entry<MutableSection> entry : sections.long2ObjectEntrySet()) {
                MutableSection ms = entry.getValue();
                if (ms.nonAirCount == 0) {
                    continue;
                }
                totalNonAir += ms.nonAirCount;
                dest.put(entry.getLongKey(), ms.pack());
            }
            return totalNonAir;
        }

        public SparseSchematic build() {
            Long2ObjectOpenHashMap<Section> packed = new Long2ObjectOpenHashMap<>(sections.size());
            long totalNonAir = buildSectionsInto(packed);
            return new SparseSchematic(widthX, heightY, lengthZ, packed, totalNonAir);
        }
    }

    private static final class MutableSection {
        private final List<BlockState> palette = new ArrayList<>();
        private final Reference2IntOpenHashMap<BlockState> paletteIndex = new Reference2IntOpenHashMap<>();
        private final short[] indices = new short[SECTION_VOLUME];
        private int nonAirCount = 0;

        MutableSection() {
            palette.add(AIR);
            paletteIndex.defaultReturnValue(-1);
            paletteIndex.put(AIR, 0);
        }

        void set(int localIdx, BlockState state) {
            int prev = indices[localIdx] & 0xFFFF;
            int next;
            if (state == AIR) {
                next = 0;
            } else {
                next = paletteIndex.getInt(state);
                if (next < 0) {
                    next = palette.size();
                    palette.add(state);
                    paletteIndex.put(state, next);
                }
            }
            if (prev == 0 && next != 0) {
                nonAirCount++;
            } else if (prev != 0 && next == 0) {
                nonAirCount--;
            }
            indices[localIdx] = (short) next;
        }

        Section pack() {
            if (nonAirCount == SECTION_VOLUME && palette.size() == 2) {
                // Entire 16x16x16 section is a single non-air block state!
                return new Section(palette.get(1));
            }
            int paletteSize = palette.size();
            int bits = Math.max(1, 32 - Integer.numberOfLeadingZeros(paletteSize - 1));
            int entriesPerLong = 64 / bits;
            int numLongs = (SECTION_VOLUME + entriesPerLong - 1) / entriesPerLong;
            long[] data = new long[numLongs];
            int wordIdx = 0;
            int bitOffset = 0;
            int inWord = 0;
            for (int i = 0; i < SECTION_VOLUME; i++) {
                long v = indices[i] & 0xFFFFL;
                data[wordIdx] |= (v << bitOffset);
                bitOffset += bits;
                inWord++;
                if (inWord == entriesPerLong) {
                    wordIdx++;
                    bitOffset = 0;
                    inWord = 0;
                }
            }
            return new Section(palette.toArray(new BlockState[0]), bits, data);
        }
    }
}
