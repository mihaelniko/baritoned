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

import java.util.*;

/**
 * Registry mapping raw craftable/smeltable inputs to harvestable world blocks, minimum pickaxe
 * tier requirements, and ore-vein clustering hints.
 */
public final class GatherSourceRegistry implements GatherSourceLookup {

    public static final GatherSourceRegistry INSTANCE = new GatherSourceRegistry();

    private final Map<Item, GatherSourceSpec> sources;

    private GatherSourceRegistry() {
        Map<Item, GatherSourceSpec> map = new LinkedHashMap<>();

        // Wood logs & stems (bare hands -> ToolTier.NONE)
        register(map, Items.OAK_LOG, ToolTier.NONE, false, Blocks.OAK_LOG);
        register(map, Items.SPRUCE_LOG, ToolTier.NONE, false, Blocks.SPRUCE_LOG);
        register(map, Items.BIRCH_LOG, ToolTier.NONE, false, Blocks.BIRCH_LOG);
        register(map, Items.JUNGLE_LOG, ToolTier.NONE, false, Blocks.JUNGLE_LOG);
        register(map, Items.ACACIA_LOG, ToolTier.NONE, false, Blocks.ACACIA_LOG);
        register(map, Items.DARK_OAK_LOG, ToolTier.NONE, false, Blocks.DARK_OAK_LOG);
        register(map, Items.MANGROVE_LOG, ToolTier.NONE, false, Blocks.MANGROVE_LOG);
        register(map, Items.CHERRY_LOG, ToolTier.NONE, false, Blocks.CHERRY_LOG);
        register(map, Items.PALE_OAK_LOG, ToolTier.NONE, false, Blocks.PALE_OAK_LOG);
        register(map, Items.POPLAR_LOG, ToolTier.NONE, false, Blocks.POPLAR_LOG);
        register(map, Items.CRIMSON_STEM, ToolTier.NONE, false, Blocks.CRIMSON_STEM);
        register(map, Items.WARPED_STEM, ToolTier.NONE, false, Blocks.WARPED_STEM);

        // Stone / cobble / blackstone (ToolTier.WOOD)
        register(map, Items.COBBLESTONE, ToolTier.WOOD, false, Blocks.STONE, Blocks.COBBLESTONE);
        register(map, Items.COBBLED_DEEPSLATE, ToolTier.WOOD, false, Blocks.DEEPSLATE, Blocks.COBBLED_DEEPSLATE);
        register(map, Items.BLACKSTONE, ToolTier.WOOD, false, Blocks.BLACKSTONE);
        register(map, Items.SANDSTONE, ToolTier.WOOD, false, Blocks.SANDSTONE);
        register(map, Items.GRANITE, ToolTier.WOOD, false, Blocks.GRANITE);
        register(map, Items.DIORITE, ToolTier.WOOD, false, Blocks.DIORITE);
        register(map, Items.ANDESITE, ToolTier.WOOD, false, Blocks.ANDESITE);
        register(map, Items.TUFF, ToolTier.WOOD, false, Blocks.TUFF);
        register(map, Items.CALCITE, ToolTier.WOOD, false, Blocks.CALCITE);
        register(map, Items.BASALT, ToolTier.WOOD, false, Blocks.BASALT);

        // Coal (ToolTier.WOOD, vein clustered)
        register(map, Items.COAL, ToolTier.WOOD, true, Blocks.COAL_ORE, Blocks.DEEPSLATE_COAL_ORE);

        // Raw metals (exact vanilla harvest tiers, vein clustered)
        register(map, Items.RAW_IRON, ToolTier.STONE, true, Blocks.IRON_ORE, Blocks.DEEPSLATE_IRON_ORE);
        register(map, Items.RAW_COPPER, ToolTier.STONE, true, Blocks.COPPER_ORE, Blocks.DEEPSLATE_COPPER_ORE);
        register(map, Items.RAW_GOLD, ToolTier.IRON, true, Blocks.GOLD_ORE, Blocks.DEEPSLATE_GOLD_ORE);

        // Gems & minerals (exact vanilla harvest tiers)
        register(map, Items.DIAMOND, ToolTier.IRON, true, Blocks.DIAMOND_ORE, Blocks.DEEPSLATE_DIAMOND_ORE);
        register(map, Items.REDSTONE, ToolTier.IRON, true, Blocks.REDSTONE_ORE, Blocks.DEEPSLATE_REDSTONE_ORE);
        register(map, Items.LAPIS_LAZULI, ToolTier.STONE, true, Blocks.LAPIS_ORE, Blocks.DEEPSLATE_LAPIS_ORE);
        register(map, Items.EMERALD, ToolTier.IRON, true, Blocks.EMERALD_ORE, Blocks.DEEPSLATE_EMERALD_ORE);
        register(map, Items.QUARTZ, ToolTier.WOOD, true, Blocks.NETHER_QUARTZ_ORE);
        register(map, Items.AMETHYST_SHARD, ToolTier.WOOD, false, Blocks.AMETHYST_CLUSTER);

        // Bulk / surface blocks
        register(map, Items.SAND, ToolTier.NONE, false, Blocks.SAND);
        register(map, Items.RED_SAND, ToolTier.NONE, false, Blocks.RED_SAND);
        register(map, Items.GRAVEL, ToolTier.NONE, false, Blocks.GRAVEL);
        register(map, Items.FLINT, ToolTier.NONE, false, Blocks.GRAVEL);
        register(map, Items.CLAY_BALL, ToolTier.NONE, false, Blocks.CLAY);
        register(map, Items.DIRT, ToolTier.NONE, false, Blocks.DIRT, Blocks.GRASS_BLOCK);
        register(map, Items.NETHERRACK, ToolTier.WOOD, false, Blocks.NETHERRACK);
        register(map, Items.SOUL_SAND, ToolTier.NONE, false, Blocks.SOUL_SAND);
        register(map, Items.OBSIDIAN, ToolTier.DIAMOND, false, Blocks.OBSIDIAN);
        register(map, Items.SUGAR_CANE, ToolTier.NONE, false, Blocks.SUGAR_CANE);
        register(map, Items.BAMBOO, ToolTier.NONE, false, Blocks.BAMBOO);
        register(map, Items.CACTUS, ToolTier.NONE, false, Blocks.CACTUS);

        this.sources = Collections.unmodifiableMap(map);
    }

    private static void register(
            Map<Item, GatherSourceSpec> map,
            Item item,
            ToolTier minTier,
            boolean veinCluster,
            Block... blocks
    ) {
        map.put(item, new GatherSourceSpec(Arrays.asList(blocks), minTier, veinCluster));
    }

    @Override
    public Optional<GatherSourceSpec> lookup(Item item) {
        if (item == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(sources.get(item));
    }

    public static Optional<GatherSourceSpec> lookupSource(Item item) {
        return INSTANCE.lookup(item);
    }

    public Set<Item> supportedItems() {
        return sources.keySet();
    }
}
