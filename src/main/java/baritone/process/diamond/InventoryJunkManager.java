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

package baritone.process.diamond;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

import java.util.*;

/**
 * Pure, headless-testable inventory clutter classifier for hours-long self-sustained mining.
 * <p>
 * Preserves all diamonds, ores, ingots, fuel, wood, food, tools, weapons, armor, shields,
 * workstations, buckets, torches, and a single reserve stack of building cobblestone/deepslate,
 * while selecting excess low-value mining clutter slots to discard when free slots get low.
 */
public final class InventoryJunkManager {

    public static final int DEFAULT_KEEP_COBBLE_RESERVE = 64;

    private static final Set<Item> ALWAYS_JUNK = Set.of(
            Items.TUFF,
            Items.GRANITE,
            Items.DIORITE,
            Items.ANDESITE,
            Items.DIRT,
            Items.COARSE_DIRT,
            Items.ROOTED_DIRT,
            Items.GRAVEL,
            Items.FLINT,
            Items.SAND,
            Items.RED_SAND,
            Items.CALCITE,
            Items.DRIPSTONE_BLOCK,
            Items.POINTED_DRIPSTONE,
            Items.CLAY_BALL,
            Items.MOSS_BLOCK,
            Items.MOSS_CARPET,
            Items.SCULK,
            Items.SCULK_VEIN,
            Items.ROTTEN_FLESH,
            Items.SPIDER_EYE,
            Items.POISONOUS_POTATO,
            Items.STRING,
            Items.BONE,
            Items.GUNPOWDER,
            Items.WHEAT_SEEDS,
            Items.BEETROOT_SEEDS,
            Items.MELON_SEEDS,
            Items.PUMPKIN_SEEDS,
            Items.OAK_SAPLING,
            Items.SPRUCE_SAPLING,
            Items.BIRCH_SAPLING,
            Items.JUNGLE_SAPLING,
            Items.ACACIA_SAPLING,
            Items.DARK_OAK_SAPLING,
            Items.CHERRY_SAPLING,
            Items.PALE_OAK_SAPLING,
            Items.POPLAR_SAPLING,
            Items.MANGROVE_PROPAGULE,
            Items.POPPY,
            Items.DANDELION,
            Items.LEAF_LITTER,
            Items.WILDFLOWERS,
            Items.SHORT_GRASS,
            Items.GLOW_INK_SAC,
            Items.INK_SAC,
            Items.FEATHER,
            Items.EGG,
            Items.LEATHER,
            Items.RAW_COPPER,
            Items.COPPER_INGOT,
            Items.REDSTONE,
            Items.LAPIS_LAZULI,
            Items.AMETHYST_SHARD
    );

    private static final Set<Item> RESERVE_BULK_STONE = Set.of(
            Items.COBBLESTONE,
            Items.COBBLED_DEEPSLATE,
            Items.STONE,
            Items.DEEPSLATE,
            Items.BLACKSTONE
    );

    private InventoryJunkManager() {
    }

    public static boolean isAlwaysJunk(Item item) {
        if (item == null) {
            return false;
        }
        if (ALWAYS_JUNK.contains(item)) {
            return true;
        }
        String path = BuiltInRegistries.ITEM.getKey(item).getPath();
        return path.endsWith("_wool");
    }

    public static boolean isReserveBulkStone(Item item) {
        return item != null && RESERVE_BULK_STONE.contains(item);
    }

    /**
     * Selects player inventory slot indices ({@code 0..35}) safe to toss to reclaim inventory space.
     * Always keeps at least one stack (up to {@code keepStoneReserve} items, prioritizing
     * cobblestone then cobbled deepslate) for throwaway scaffolding and furnace crafting.
     */
    public static List<Integer> selectDiscardSlots(List<ItemStack> inventory, int keepStoneReserve) {
        if (inventory == null || inventory.isEmpty()) {
            return Collections.emptyList();
        }
        int limit = Math.min(36, inventory.size());
        List<Integer> alwaysJunkSlots = new ArrayList<>();
        List<Integer> stoneSlots = new ArrayList<>();

        for (int i = 0; i < limit; i++) {
            ItemStack stack = inventory.get(i);
            if (stack == null || stack.isEmpty()) {
                continue;
            }
            Item item = stack.getItem();
            if (isAlwaysJunk(item)) {
                alwaysJunkSlots.add(i);
            } else if (isReserveBulkStone(item)) {
                stoneSlots.add(i);
            }
        }

        // Order stone slots so we KEEP cobblestone first (then cobbled deepslate), largest stacks first,
        // and discard surplus stone stacks beyond keepStoneReserve.
        stoneSlots.sort((a, b) -> {
            ItemStack sa = inventory.get(a);
            ItemStack sb = inventory.get(b);
            int pa = stoneKeepPriority(sa.getItem());
            int pb = stoneKeepPriority(sb.getItem());
            if (pa != pb) {
                return Integer.compare(pa, pb);
            }
            return Integer.compare(sb.getCount(), sa.getCount());
        });

        int keptStone = 0;
        List<Integer> excessStoneSlots = new ArrayList<>();
        int reserve = Math.max(0, keepStoneReserve);
        for (int slot : stoneSlots) {
            int count = inventory.get(slot).getCount();
            if (keptStone < reserve) {
                keptStone += count;
            } else {
                excessStoneSlots.add(slot);
            }
        }

        // Toss always-junk first, then excess bulk stone; prefer non-hotbar slots first
        List<Integer> result = new ArrayList<>(alwaysJunkSlots.size() + excessStoneSlots.size());
        alwaysJunkSlots.sort((a, b) -> Boolean.compare(a < 9, b < 9));
        excessStoneSlots.sort((a, b) -> Boolean.compare(a < 9, b < 9));
        result.addAll(alwaysJunkSlots);
        result.addAll(excessStoneSlots);
        return result;
    }

    private static int stoneKeepPriority(Item item) {
        if (item == Items.COBBLESTONE) {
            return 0;
        }
        if (item == Items.COBBLED_DEEPSLATE) {
            return 1;
        }
        if (item == Items.BLACKSTONE) {
            return 2;
        }
        return 3;
    }
}
