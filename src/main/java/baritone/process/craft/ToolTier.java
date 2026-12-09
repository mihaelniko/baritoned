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
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

import java.util.List;
import java.util.Locale;

/**
 * Mining harvest tier used for tool-tier bootstrapping during gathering and autonomous tool crafting.
 */
public enum ToolTier {
    NONE(0, null),
    WOOD(1, Items.WOODEN_PICKAXE),
    GOLD(1, Items.WOODEN_PICKAXE),
    STONE(2, Items.STONE_PICKAXE),
    COPPER(2, Items.STONE_PICKAXE),
    IRON(3, Items.IRON_PICKAXE),
    DIAMOND(4, Items.DIAMOND_PICKAXE),
    NETHERITE(5, Items.DIAMOND_PICKAXE);

    private final int harvestLevel;
    private final Item bootstrapPickaxe;

    ToolTier(int harvestLevel, Item bootstrapPickaxe) {
        this.harvestLevel = harvestLevel;
        this.bootstrapPickaxe = bootstrapPickaxe;
    }

    public int harvestLevel() {
        return harvestLevel;
    }

    public boolean meets(ToolTier required) {
        return required == null || this.harvestLevel >= required.harvestLevel;
    }

    /**
     * Canonical craftable pickaxe item that achieves at least this tier's harvest level.
     */
    public Item bootstrapPickaxeItem() {
        return bootstrapPickaxe;
    }

    public static ToolTier pickaxeTierOf(Item item) {
        if (item == Items.NETHERITE_PICKAXE) {
            return NETHERITE;
        }
        if (item == Items.DIAMOND_PICKAXE) {
            return DIAMOND;
        }
        if (item == Items.IRON_PICKAXE) {
            return IRON;
        }
        if (item == Items.COPPER_PICKAXE) {
            return COPPER;
        }
        if (item == Items.STONE_PICKAXE) {
            return STONE;
        }
        if (item == Items.GOLDEN_PICKAXE) {
            return GOLD;
        }
        if (item == Items.WOODEN_PICKAXE) {
            return WOOD;
        }
        return NONE;
    }

    /**
     * Determines the highest usable pickaxe harvest tier present in the given inventory stacks.
     */
    public static ToolTier bestPickaxeTier(List<ItemStack> inventory) {
        ToolTier best = NONE;
        if (inventory == null) {
            return best;
        }
        for (ItemStack stack : inventory) {
            if (stack == null || stack.isEmpty()) {
                continue;
            }
            ToolTier tier = pickaxeTierOf(stack.getItem());
            if (tier.harvestLevel > best.harvestLevel) {
                best = tier;
            }
        }
        return best;
    }

    /**
     * Parses a user setting string ({@code "wood"}, {@code "stone"}, {@code "copper"}, {@code "iron"},
     * {@code "diamond"}) into a {@link ToolTier}, defaulting to {@link #IRON} on unrecognized input.
     */
    public static ToolTier parseMaxCraftTier(String value) {
        if (value == null) {
            return IRON;
        }
        switch (value.trim().toLowerCase(Locale.ROOT)) {
            case "wood":
            case "wooden":
                return WOOD;
            case "stone":
                return STONE;
            case "copper":
                return COPPER;
            case "iron":
                return IRON;
            case "diamond":
                return DIAMOND;
            default:
                return IRON;
        }
    }
}
