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

import baritone.cache.CachedChunk;
import baritone.cache.CachedWorld;
import baritone.utils.BlockStateInterface;
import baritone.utils.pathing.PathingBlockType4;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;

/**
 * Lightweight 4-bit block access over a single 16xHx16 chunk for HPA* portal extraction.
 */
public interface ChunkColumnAccess {

    int chunkX();

    int chunkZ();

    int minY();

    int height();

    /**
     * Returns the {@link PathingBlockType4} code at chunk-local {@code (lx, lz)} and shifted {@code adjY = worldY - minY}.
     */
    int blockType4(int lx, int adjY, int lz);

    /**
     * Upper bound on the highest non-air shifted {@code adjY} in column {@code (lx, lz)} (inclusive), or {@code -1} if empty.
     */
    int columnTopAdjY(int lx, int lz);

    /**
     * Optional fast check whether an entire 16-block vertical section is all air.
     */
    default boolean isSectionEmpty(int sectionIdx) {
        return false;
    }

    @FunctionalInterface
    interface Provider {
        ChunkColumnAccess getChunk(int chunkX, int chunkZ);
    }

    static ChunkColumnAccess fromCachedChunk(CachedChunk chunk) {
        return new CachedChunkAccess(chunk);
    }

    static ChunkColumnAccess fromLevelChunk(LevelChunk chunk) {
        return new LevelChunkAccess(chunk);
    }

    /**
     * Creates a provider that prefers live loaded {@link LevelChunk}s from {@code bsi} when loaded,
     * falling back to {@code cachedWorld} sparse 4-bit chunks for cached unloaded terrain,
     * or direct {@link BlockStateInterface} access for synthetic/in-memory worlds.
     */
    static Provider fromBlockStateInterface(BlockStateInterface bsi, CachedWorld cachedWorld) {
        return (cx, cz) -> {
            if (bsi != null) {
                LevelChunk loaded = bsi.getLoadedChunk(cx, cz);
                if (loaded != null) {
                    return new LevelChunkAccess(loaded);
                }
            }
            if (cachedWorld != null) {
                CachedChunk cached = cachedWorld.getChunk(cx, cz);
                if (cached != null) {
                    return new CachedChunkAccess(cached);
                }
            }
            if (bsi != null && bsi.isLoaded(cx << 4, cz << 4)) {
                return new BsiChunkAccess(bsi, cx, cz);
            }
            return null;
        };
    }

    final class CachedChunkAccess implements ChunkColumnAccess {
        private final CachedChunk chunk;

        CachedChunkAccess(CachedChunk chunk) {
            this.chunk = chunk;
        }

        @Override
        public int chunkX() {
            return chunk.x;
        }

        @Override
        public int chunkZ() {
            return chunk.z;
        }

        @Override
        public int minY() {
            return chunk.minY;
        }

        @Override
        public int height() {
            return chunk.height;
        }

        @Override
        public int blockType4(int lx, int adjY, int lz) {
            return chunk.getBlockType4(lx, adjY, lz);
        }

        @Override
        public int columnTopAdjY(int lx, int lz) {
            int h = chunk.getHeightAt(lx, lz);
            if (h == 0 && chunk.getBlockType4(lx, 0, lz) == PathingBlockType4.AIR.code) {
                return -1;
            }
            return h;
        }

        @Override
        public boolean isSectionEmpty(int sectionIdx) {
            return chunk.isSectionEmpty(sectionIdx);
        }
    }

    final class LevelChunkAccess implements ChunkColumnAccess {
        private final LevelChunk chunk;
        private final LevelChunkSection[] sections;
        private final int cx;
        private final int cz;
        private final int minY;
        private final int height;
        private final int highestNonEmptyAdjY;

        LevelChunkAccess(LevelChunk chunk) {
            this.chunk = chunk;
            this.sections = chunk.getSections();
            this.cx = chunk.getPos().x();
            this.cz = chunk.getPos().z();
            this.minY = chunk.getMinY();
            this.height = chunk.getLevel().dimensionType().height();
            int top = -1;
            for (int s = sections.length - 1; s >= 0; s--) {
                LevelChunkSection sec = sections[s];
                if (sec != null && !sec.hasOnlyAir()) {
                    top = Math.min(height - 1, (s << 4) + 15);
                    break;
                }
            }
            this.highestNonEmptyAdjY = top;
        }

        @Override
        public int chunkX() {
            return cx;
        }

        @Override
        public int chunkZ() {
            return cz;
        }

        @Override
        public int minY() {
            return minY;
        }

        @Override
        public int height() {
            return height;
        }

        @Override
        public boolean isSectionEmpty(int sectionIdx) {
            if (sectionIdx < 0 || sectionIdx >= sections.length) {
                return true;
            }
            LevelChunkSection sec = sections[sectionIdx];
            return sec == null || sec.hasOnlyAir();
        }

        @Override
        public int blockType4(int lx, int adjY, int lz) {
            if (adjY < 0 || adjY >= height) {
                return PathingBlockType4.AIR.code;
            }
            int s = adjY >>> 4;
            if (s >= sections.length) {
                return PathingBlockType4.AIR.code;
            }
            LevelChunkSection sec = sections[s];
            if (sec == null || sec.hasOnlyAir()) {
                return PathingBlockType4.AIR.code;
            }
            return PathingBlockType4.classifyStatic(sec.getBlockState(lx, adjY & 15, lz));
        }

        @Override
        public int columnTopAdjY(int lx, int lz) {
            if (highestNonEmptyAdjY < 0) {
                return -1;
            }
            for (int s = highestNonEmptyAdjY >>> 4; s >= 0; s--) {
                LevelChunkSection sec = sections[s];
                if (sec == null || sec.hasOnlyAir()) {
                    continue;
                }
                int base = s << 4;
                for (int yLocal = 15; yLocal >= 0; yLocal--) {
                    if (!sec.getBlockState(lx, yLocal, lz).isAir()) {
                        return base | yLocal;
                    }
                }
            }
            return -1;
        }
    }

    final class BsiChunkAccess implements ChunkColumnAccess {
        private final BlockStateInterface bsi;
        private final int cx;
        private final int cz;
        private final int baseX;
        private final int baseZ;
        private final int minY;
        private final int height;

        BsiChunkAccess(BlockStateInterface bsi, int cx, int cz) {
            this.bsi = bsi;
            this.cx = cx;
            this.cz = cz;
            this.baseX = cx << 4;
            this.baseZ = cz << 4;
            this.minY = bsi.minY;
            this.height = bsi.maxY - bsi.minY + 1;
        }

        @Override
        public int chunkX() {
            return cx;
        }

        @Override
        public int chunkZ() {
            return cz;
        }

        @Override
        public int minY() {
            return minY;
        }

        @Override
        public int height() {
            return height;
        }

        @Override
        public int blockType4(int lx, int adjY, int lz) {
            if (adjY < 0 || adjY >= height) {
                return PathingBlockType4.AIR.code;
            }
            BlockState state = bsi.get0(baseX | lx, minY + adjY, baseZ | lz);
            return PathingBlockType4.classifyStatic(state);
        }

        @Override
        public int columnTopAdjY(int lx, int lz) {
            int wx = baseX | lx;
            int wz = baseZ | lz;
            for (int y = height - 1; y >= 0; y--) {
                if (!bsi.get0(wx, minY + y, wz).isAir()) {
                    return y;
                }
            }
            return -1;
        }
    }
}
