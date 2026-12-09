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

package baritone.process.craft;

import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;

/**
 * Core world workstations supported by Baritone's crafting, smelting, and stonecutting automation.
 */
public enum WorkstationKind {
    CRAFTING_TABLE(Blocks.CRAFTING_TABLE, Items.CRAFTING_TABLE),
    FURNACE(Blocks.FURNACE, Items.FURNACE),
    BLAST_FURNACE(Blocks.BLAST_FURNACE, Items.BLAST_FURNACE),
    SMOKER(Blocks.SMOKER, Items.SMOKER),
    STONECUTTER(Blocks.STONECUTTER, Items.STONECUTTER);

    private final Block block;
    private final Item item;

    WorkstationKind(Block block, Item item) {
        this.block = block;
        this.item = item;
    }

    public Block block() {
        return block;
    }

    public Item item() {
        return item;
    }

    public boolean isFurnaceLike() {
        return this == FURNACE || this == BLAST_FURNACE || this == SMOKER;
    }

    public static WorkstationKind fromBlock(Block block) {
        if (block == Blocks.CRAFTING_TABLE) {
            return CRAFTING_TABLE;
        }
        if (block == Blocks.FURNACE) {
            return FURNACE;
        }
        if (block == Blocks.BLAST_FURNACE) {
            return BLAST_FURNACE;
        }
        if (block == Blocks.SMOKER) {
            return SMOKER;
        }
        if (block == Blocks.STONECUTTER) {
            return STONECUTTER;
        }
        return null;
    }

    public static WorkstationKind fromItem(Item item) {
        if (item == Items.CRAFTING_TABLE) {
            return CRAFTING_TABLE;
        }
        if (item == Items.FURNACE) {
            return FURNACE;
        }
        if (item == Items.BLAST_FURNACE) {
            return BLAST_FURNACE;
        }
        if (item == Items.SMOKER) {
            return SMOKER;
        }
        if (item == Items.STONECUTTER) {
            return STONECUTTER;
        }
        return null;
    }
}
