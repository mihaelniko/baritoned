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

package baritone.api.schematic;

import baritone.api.utils.BlockOptionalMetaLookup;
import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;
import net.minecraft.world.level.block.state.BlockState;

public class ReplaceSchematic extends MaskSchematic {

    private static final byte UNSET = 0;
    private static final byte FALSE = 1;
    private static final byte TRUE = 2;

    private final BlockOptionalMetaLookup filter;
    private final Long2ByteOpenHashMap cache;

    public ReplaceSchematic(ISchematic schematic, BlockOptionalMetaLookup filter) {
        super(schematic);
        this.filter = filter;
        this.cache = new Long2ByteOpenHashMap();
        this.cache.defaultReturnValue(UNSET);
    }

    private static long key(int x, int y, int z) {
        return (((long) x & 0x1FFFFFL) << 42) | (((long) z & 0x1FFFFFL) << 21) | ((long) y & 0x1FFFFFL);
    }

    @Override
    public void reset() {
        super.reset();
        synchronized (cache) {
            cache.clear();
        }
    }

    @Override
    protected boolean partOfMask(int x, int y, int z, BlockState currentState) {
        long k = key(x, y, z);
        synchronized (cache) {
            byte cached = cache.get(k);
            if (cached != UNSET) {
                return cached == TRUE;
            }
            boolean matched = filter.has(currentState);
            cache.put(k, matched ? TRUE : FALSE);
            return matched;
        }
    }
}
