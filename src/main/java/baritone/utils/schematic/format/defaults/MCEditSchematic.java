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

package baritone.utils.schematic.format.defaults;

import baritone.utils.schematic.SparseSchematic;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.Identifier;
import net.minecraft.util.datafix.fixes.ItemIdFix;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;

/**
 * MCEdit schematic parser backed by {@link SparseSchematic}.
 *
 * @author Brady
 * @since 12/27/2019
 */
public final class MCEditSchematic extends SparseSchematic {

    public MCEditSchematic(CompoundTag schematic) {
        super();
        String type = schematic.getString("Materials").orElseThrow();
        if (!type.equals("Alpha")) {
            throw new IllegalStateException("bad schematic " + type);
        }
        int width = schematic.getInt("Width").orElse(0);
        int height = schematic.getInt("Height").orElse(0);
        int length = schematic.getInt("Length").orElse(0);
        byte[] blocks = schematic.getByteArray("Blocks").orElseThrow();

        byte[] additional = null;
        if (schematic.contains("AddBlocks")) {
            byte[] addBlocks = schematic.getByteArray("AddBlocks").orElseThrow();
            additional = new byte[addBlocks.length * 2];
            for (int i = 0; i < addBlocks.length; i++) {
                additional[i * 2] = (byte) ((addBlocks[i] >> 4) & 0xF);
                additional[i * 2 + 1] = (byte) (addBlocks[i] & 0xF);
            }
        }
        SparseSchematic.Builder builder = new SparseSchematic.Builder(width, height, length);
        for (int y = 0; y < height; y++) {
            for (int z = 0; z < length; z++) {
                for (int x = 0; x < width; x++) {
                    int blockInd = (y * length + z) * width + x;

                    int blockID = blocks[blockInd] & 0xFF;
                    if (additional != null) {
                        blockID |= additional[blockInd] << 8;
                    }
                    Identifier blockKey = Identifier.tryParse(ItemIdFix.getItem(blockID));
                    Block block = blockKey == null
                            ? Blocks.AIR
                            : BuiltInRegistries.BLOCK.get(blockKey)
                                    .map(Holder.Reference::value)
                                    .orElse(Blocks.AIR);

                    builder.set(x, y, z, block.defaultBlockState());
                }
            }
        }
        adopt(builder);
    }
}
