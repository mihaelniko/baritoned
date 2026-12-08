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

package baritone.process.farm;

import net.minecraft.core.BlockPos;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;

import java.util.*;

/**
 * Pure, headless-testable MC {@code 26.3} modern crop/forestry classifier, hoe/sapling helper,
 * and serpentine row sweep orderer for {@link baritone.process.FarmProcess}.
 */
public final class FarmCropHelper {

    public enum ActionKind {
        NONE,
        BREAK,
        RIGHT_CLICK_HARVEST
    }

    private static final Set<Item> HOE_ITEMS = Set.of(
            Items.WOODEN_HOE,
            Items.STONE_HOE,
            Items.COPPER_HOE,
            Items.IRON_HOE,
            Items.GOLDEN_HOE,
            Items.DIAMOND_HOE,
            Items.NETHERITE_HOE
    );

    private static final Map<Block, Item> LOG_TO_SAPLING = new IdentityHashMap<>();
    private static final Map<Block, Item> CROP_TO_SEED = new IdentityHashMap<>();

    static {
        LOG_TO_SAPLING.put(Blocks.OAK_LOG, Items.OAK_SAPLING);
        LOG_TO_SAPLING.put(Blocks.SPRUCE_LOG, Items.SPRUCE_SAPLING);
        LOG_TO_SAPLING.put(Blocks.BIRCH_LOG, Items.BIRCH_SAPLING);
        LOG_TO_SAPLING.put(Blocks.JUNGLE_LOG, Items.JUNGLE_SAPLING);
        LOG_TO_SAPLING.put(Blocks.ACACIA_LOG, Items.ACACIA_SAPLING);
        LOG_TO_SAPLING.put(Blocks.DARK_OAK_LOG, Items.DARK_OAK_SAPLING);
        LOG_TO_SAPLING.put(Blocks.MANGROVE_LOG, Items.MANGROVE_PROPAGULE);
        LOG_TO_SAPLING.put(Blocks.CHERRY_LOG, Items.CHERRY_SAPLING);
        LOG_TO_SAPLING.put(Blocks.PALE_OAK_LOG, Items.PALE_OAK_SAPLING);

        CROP_TO_SEED.put(Blocks.WHEAT, Items.WHEAT_SEEDS);
        CROP_TO_SEED.put(Blocks.CARROTS, Items.CARROT);
        CROP_TO_SEED.put(Blocks.POTATOES, Items.POTATO);
        CROP_TO_SEED.put(Blocks.BEETROOTS, Items.BEETROOT_SEEDS);
        CROP_TO_SEED.put(Blocks.TORCHFLOWER, Items.TORCHFLOWER_SEEDS);
        CROP_TO_SEED.put(Blocks.TORCHFLOWER_CROP, Items.TORCHFLOWER_SEEDS);
        CROP_TO_SEED.put(Blocks.PITCHER_CROP, Items.PITCHER_POD);
        CROP_TO_SEED.put(Blocks.NETHER_WART, Items.NETHER_WART);
        CROP_TO_SEED.put(Blocks.COCOA, Items.COCOA_BEANS);
    }

    private FarmCropHelper() {
    }

    /**
     * Classifies whether a block at {@code state} (with {@code belowState} directly underneath) is
     * ready to harvest and whether it should be broken or right-clicked.
     */
    public static ActionKind classifyHarvest(
            BlockState state,
            BlockState belowState,
            boolean modernCrops,
            boolean replantCrops
    ) {
        if (state == null) {
            return ActionKind.NONE;
        }
        Block block = state.getBlock();

        // Classic crops
        if (block == Blocks.WHEAT || block == Blocks.CARROTS || block == Blocks.POTATOES || block == Blocks.BEETROOTS) {
            return ((CropBlock) block).isMaxAge(state) ? ActionKind.BREAK : ActionKind.NONE;
        }
        if (block == Blocks.PUMPKIN || block == Blocks.MELON) {
            return ActionKind.BREAK;
        }
        if (block == Blocks.NETHER_WART) {
            return state.getValue(NetherWartBlock.AGE) >= 3 ? ActionKind.BREAK : ActionKind.NONE;
        }
        if (block == Blocks.COCOA) {
            return state.getValue(CocoaBlock.AGE) >= 2 ? ActionKind.BREAK : ActionKind.NONE;
        }
        if (block == Blocks.SUGAR_CANE) {
            return (!replantCrops || (belowState != null && belowState.getBlock() instanceof SugarCaneBlock))
                    ? ActionKind.BREAK : ActionKind.NONE;
        }
        if (block == Blocks.BAMBOO) {
            return (!replantCrops || (belowState != null && belowState.getBlock() instanceof BambooStalkBlock))
                    ? ActionKind.BREAK : ActionKind.NONE;
        }
        if (block == Blocks.CACTUS) {
            return (!replantCrops || (belowState != null && belowState.getBlock() instanceof CactusBlock))
                    ? ActionKind.BREAK : ActionKind.NONE;
        }

        if (!modernCrops) {
            return ActionKind.NONE;
        }

        // Modern 26.3 crops
        if (block == Blocks.SWEET_BERRY_BUSH) {
            return state.getValue(SweetBerryBushBlock.AGE) >= SweetBerryBushBlock.MAX_AGE
                    ? ActionKind.RIGHT_CLICK_HARVEST : ActionKind.NONE;
        }
        if (block == Blocks.CAVE_VINES || block == Blocks.CAVE_VINES_PLANT) {
            return CaveVines.hasGlowBerries(state) ? ActionKind.RIGHT_CLICK_HARVEST : ActionKind.NONE;
        }
        if (block == Blocks.TORCHFLOWER) {
            return ActionKind.BREAK;
        }
        if (block == Blocks.PITCHER_CROP) {
            boolean mature = state.hasProperty(PitcherCropBlock.AGE)
                    && state.getValue(PitcherCropBlock.AGE) >= PitcherCropBlock.MAX_AGE;
            boolean lower = !state.hasProperty(PitcherCropBlock.HALF)
                    || state.getValue(PitcherCropBlock.HALF) == DoubleBlockHalf.LOWER;
            return (mature && lower) ? ActionKind.BREAK : ActionKind.NONE;
        }
        if (block == Blocks.KELP || block == Blocks.KELP_PLANT) {
            return (!replantCrops || (belowState != null && belowState.is(Blocks.KELP_PLANT)))
                    ? ActionKind.BREAK : ActionKind.NONE;
        }
        if (block == Blocks.CHORUS_FLOWER) {
            return state.getValue(ChorusFlowerBlock.AGE) >= ChorusFlowerBlock.DEAD_AGE
                    ? ActionKind.BREAK : ActionKind.NONE;
        }
        if (block == Blocks.CHORUS_PLANT) {
            return (belowState != null && belowState.is(Blocks.CHORUS_PLANT))
                    ? ActionKind.BREAK : ActionKind.NONE;
        }
        if (block == Blocks.RED_MUSHROOM || block == Blocks.BROWN_MUSHROOM) {
            return ActionKind.BREAK;
        }

        return ActionKind.NONE;
    }

    public static boolean isImmatureCrop(BlockState state, boolean modernCrops) {
        if (state == null) {
            return false;
        }
        Block b = state.getBlock();
        if (b == Blocks.WHEAT || b == Blocks.CARROTS || b == Blocks.POTATOES
                || b == Blocks.BEETROOTS || b == Blocks.NETHER_WART || b == Blocks.COCOA) {
            return true;
        }
        if (!modernCrops) {
            return false;
        }
        return b == Blocks.SWEET_BERRY_BUSH
                || b == Blocks.CAVE_VINES
                || b == Blocks.CAVE_VINES_PLANT
                || b == Blocks.TORCHFLOWER_CROP
                || b == Blocks.PITCHER_CROP
                || b == Blocks.CHORUS_FLOWER;
    }

    public static Item seedForCrop(Block block) {
        return CROP_TO_SEED.get(block);
    }

    public static boolean isFarmableLog(Block block) {
        return LOG_TO_SAPLING.containsKey(block);
    }

    public static Item saplingForLog(Block log) {
        return LOG_TO_SAPLING.get(log);
    }

    public static Collection<Block> farmableLogBlocks() {
        return LOG_TO_SAPLING.keySet();
    }

    public static boolean isSaplingSoil(Block block) {
        return block == Blocks.DIRT
                || block == Blocks.GRASS_BLOCK
                || block == Blocks.PODZOL
                || block == Blocks.COARSE_DIRT
                || block == Blocks.ROOTED_DIRT
                || block == Blocks.MOSS_BLOCK
                || block == Blocks.MUD;
    }

    public static boolean isTillableSoil(Block block) {
        return block == Blocks.DIRT
                || block == Blocks.GRASS_BLOCK
                || block == Blocks.DIRT_PATH;
    }

    public static boolean isHoe(ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return false;
        }
        return HOE_ITEMS.contains(stack.getItem()) || stack.is(ItemTags.HOES);
    }

    /**
     * Orders targets into alternating serpentine rows along Z (grouped into stripes of width
     * {@code rowWidth}) so Baritone sweeps smoothly across crop plots without zig-zagging.
     */
    public static List<BlockPos> orderSerpentine(List<BlockPos> targets, BlockPos origin, int rowWidth) {
        if (targets == null || targets.size() <= 1) {
            return targets == null ? Collections.emptyList() : new ArrayList<>(targets);
        }
        int stripe = Math.max(1, rowWidth);
        int baseZ = origin.getZ();
        List<BlockPos> ordered = new ArrayList<>(targets);
        ordered.sort((a, b) -> {
            int rowA = Math.floorDiv(a.getZ() - baseZ, stripe);
            int rowB = Math.floorDiv(b.getZ() - baseZ, stripe);
            if (rowA != rowB) {
                int da = Math.abs(rowA);
                int db = Math.abs(rowB);
                if (da != db) {
                    return Integer.compare(da, db);
                }
                return Integer.compare(rowA, rowB);
            }
            boolean reverse = (Math.floorMod(rowA, 2) == 1);
            int cmpX = Integer.compare(a.getX(), b.getX());
            if (cmpX != 0) {
                return reverse ? -cmpX : cmpX;
            }
            int cmpZ = Integer.compare(a.getZ(), b.getZ());
            return cmpZ != 0 ? cmpZ : Integer.compare(a.getY(), b.getY());
        });
        return ordered;
    }
}
