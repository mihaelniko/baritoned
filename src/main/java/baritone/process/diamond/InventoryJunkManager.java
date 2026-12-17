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
            Items.RAW_GOLD,
            Items.GOLD_NUGGET,
            Items.REDSTONE,
            Items.LAPIS_LAZULI,
            Items.AMETHYST_SHARD,
            Items.AMETHYST_BLOCK,
            Items.SMOOTH_BASALT,
            Items.BASALT,
            Items.MOSSY_COBBLESTONE,
            Items.SANDSTONE,
            Items.RED_SANDSTONE,
            Items.CLAY,
            Items.MUD,
            Items.ARROW,
            Items.SLIME_BALL,
            Items.GLOW_LICHEN,
            Items.VINE,
            Items.BROWN_MUSHROOM,
            Items.RED_MUSHROOM,
            Items.HANGING_ROOTS,
            Items.SPORE_BLOSSOM,
            Items.AZALEA,
            Items.FLOWERING_AZALEA,
            Items.BIG_DRIPLEAF,
            Items.SMALL_DRIPLEAF,
            Items.RAIL,
            Items.POWERED_RAIL,
            Items.DETECTOR_RAIL,
            Items.ACTIVATOR_RAIL,
            Items.COBWEB,
            Items.CACTUS,
            Items.SUGAR_CANE,
            Items.BAMBOO,
            Items.KELP,
            Items.SEAGRASS,
            Items.SNOWBALL,
            Items.LILY_PAD,
            Items.DEAD_BUSH,
            Items.FERN,
            Items.LARGE_FERN,
            Items.TALL_GRASS,
            Items.PINK_PETALS,
            Items.ALLIUM,
            Items.AZURE_BLUET,
            Items.BLUE_ORCHID,
            Items.CORNFLOWER,
            Items.LILY_OF_THE_VALLEY,
            Items.ORANGE_TULIP,
            Items.OXEYE_DAISY,
            Items.PINK_TULIP,
            Items.RED_TULIP,
            Items.WHITE_TULIP,
            Items.SUNFLOWER,
            Items.LILAC,
            Items.ROSE_BUSH,
            Items.PEONY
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
        return path.endsWith("_wool")
                || path.contains("sulfur")
                || path.contains("cinnabar");
    }

    /**
     * Whitelist of survival items worth keeping during {@code #diamond}. Any unrecognized block or
     * mob drop outside this keep-list (e.g. new biome cave rocks, decorative variants, coral,
     * crystals) is automatically eligible for discard as a fallback tier so the inventory can NEVER
     * fill to 0 free slots and softlock crafting!
     */
    public static boolean isEssentialDiamondLoopItem(ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return true;
        }
        Item item = stack.getItem();
        if (isAlwaysJunk(item) || isReserveBulkStone(item)) {
            return false;
        }
        // Diamonds, iron, coal/charcoal, torches, workstations, utilities
        if (item == Items.DIAMOND || item == Items.DIAMOND_ORE || item == Items.DEEPSLATE_DIAMOND_ORE || item == Items.DIAMOND_BLOCK
                || item == Items.RAW_IRON || item == Items.IRON_INGOT || item == Items.IRON_NUGGET
                || item == Items.IRON_ORE || item == Items.DEEPSLATE_IRON_ORE || item == Items.RAW_IRON_BLOCK || item == Items.IRON_BLOCK
                || item == Items.COAL || item == Items.CHARCOAL || item == Items.COAL_BLOCK
                || item == Items.TORCH || item == Items.SOUL_TORCH
                || item == Items.STICK
                || item == Items.CRAFTING_TABLE || item == Items.FURNACE || item == Items.BLAST_FURNACE || item == Items.SMOKER
                || item == Items.WATER_BUCKET || item == Items.BUCKET || item == Items.MILK_BUCKET
                || item == Items.SHIELD || item == Items.TOTEM_OF_UNDYING || item == Items.ENDER_PEARL
                || item == Items.FLINT_AND_STEEL || item == Items.SHEARS
                || item == Items.BOW || item == Items.CROSSBOW || item == Items.TRIDENT || item == Items.MACE || item == Items.ELYTRA
                || item == Items.BOOK || item == Items.ENCHANTED_BOOK
                // Safe/raw/cooked food & bread crops
                || item == Items.WHEAT || item == Items.HAY_BLOCK || item == Items.BREAD
                || item == Items.APPLE || item == Items.GOLDEN_APPLE || item == Items.ENCHANTED_GOLDEN_APPLE || item == Items.GOLDEN_CARROT
                || item == Items.POTATO || item == Items.BAKED_POTATO || item == Items.CARROT || item == Items.BEETROOT || item == Items.MELON_SLICE
                || item == Items.COOKED_BEEF || item == Items.BEEF
                || item == Items.COOKED_PORKCHOP || item == Items.PORKCHOP
                || item == Items.COOKED_MUTTON || item == Items.MUTTON
                || item == Items.COOKED_CHICKEN || item == Items.CHICKEN
                || item == Items.COOKED_RABBIT || item == Items.RABBIT
                || item == Items.COOKED_COD || item == Items.COD
                || item == Items.COOKED_SALMON || item == Items.SALMON
                || item == Items.MUSHROOM_STEW || item == Items.RABBIT_STEW || item == Items.BEETROOT_SOUP
                || item == Items.PUMPKIN_PIE || item == Items.COOKIE || item == Items.CAKE
                || item == Items.DRIED_KELP || item == Items.SWEET_BERRIES || item == Items.GLOW_BERRIES || item == Items.HONEY_BOTTLE) {
            return true;
        }
        String path = BuiltInRegistries.ITEM.getKey(item).getPath();
        return path.endsWith("_log")
                || path.endsWith("_wood")
                || path.endsWith("_planks")
                || path.endsWith("_stem")
                || path.endsWith("_hyphae")
                || path.endsWith("_pickaxe")
                || path.endsWith("_sword")
                || path.endsWith("_axe")
                || path.endsWith("_shovel")
                || path.endsWith("_helmet")
                || path.endsWith("_chestplate")
                || path.endsWith("_leggings")
                || path.endsWith("_boots")
                || path.endsWith("_bed")
                || path.endsWith("_spear");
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
        return selectDiscardSlots(inventory, keepStoneReserve, 32);
    }

    /**
     * Food-aware junk selector: preserves {@code ROTTEN_FLESH} as Hard-Mode starvation insurance when
     * {@code safeFoodNutrition < 16}, tosses MC 26.3 copper/mob-drop gear clutter, and includes a
     * Tier-5 emergency fallback so inventory can NEVER softlock at {@code <= 2} free slots.
     */
    public static List<Integer> selectDiscardSlots(List<ItemStack> inventory, int keepStoneReserve, int safeFoodNutrition) {
        if (inventory == null || inventory.isEmpty()) {
            return Collections.emptyList();
        }
        int limit = Math.min(36, inventory.size());
        List<Integer> alwaysJunkSlots = new ArrayList<>();
        List<Integer> stoneSlots = new ArrayList<>();
        List<Integer> obsoleteGearSlots = new ArrayList<>();
        List<Integer> unneededClutterSlots = new ArrayList<>();
        int freeSlots = 0;

        // Detect highest carried pickaxe & sword tiers so obsolete wood/stone/iron gear doesn't
        // permanently consume 8-12 slots and lock the player at 0 free slots late in the run!
        int bestPickTier = 0; // 1=wood, 2=stone, 3=iron, 4=diamond/netherite
        boolean hasHealthyDiamondPick = false;
        int bestSwordTier = 0; // 1=wood, 2=stone, 3=iron, 4=diamond/netherite
        int healthyPickCount = 0;
        for (int i = 0; i < limit; i++) {
            ItemStack stack = inventory.get(i);
            if (stack == null || stack.isEmpty()) {
                freeSlots++;
                continue;
            }
            Item item = stack.getItem();
            int pt = pickTierRank(item);
            if (pt > bestPickTier) {
                bestPickTier = pt;
            }
            if (pt > 0 && (!stack.isDamageableItem() || stack.getMaxDamage() - stack.getDamageValue() > 24)) {
                healthyPickCount++;
            }
            if (pt >= 4 && (!stack.isDamageableItem() || stack.getMaxDamage() - stack.getDamageValue() > 300)) {
                hasHealthyDiamondPick = true;
            }
            int st = swordTierRank(item);
            if (st > bestSwordTier) {
                bestSwordTier = st;
            }
        }

        for (int i = 0; i < limit; i++) {
            ItemStack stack = inventory.get(i);
            if (stack == null || stack.isEmpty()) {
                continue;
            }
            Item item = stack.getItem();
            // Keep Rotten Flesh as Hard-Mode starvation insurance when low on real food!
            if (item == Items.ROTTEN_FLESH && safeFoodNutrition < 16) {
                continue;
            }
            if (isAlwaysJunk(item)) {
                alwaysJunkSlots.add(i);
            } else if (isReserveBulkStone(item)) {
                stoneSlots.add(i);
            } else if (isObsoleteGear(stack, item, bestPickTier, hasHealthyDiamondPick, bestSwordTier)) {
                obsoleteGearSlots.add(i);
            } else if (!isEssentialDiamondLoopItem(stack)) {
                unneededClutterSlots.add(i);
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

        // Toss always-junk first, then excess bulk stone, then obsolete superseded gear, then any other
        // unrecognized non-essential clutter; prefer non-hotbar first within each tier.
        List<Integer> result = new ArrayList<>(
                alwaysJunkSlots.size() + excessStoneSlots.size() + obsoleteGearSlots.size() + unneededClutterSlots.size());
        alwaysJunkSlots.sort((a, b) -> Boolean.compare(a < 9, b < 9));
        excessStoneSlots.sort((a, b) -> Boolean.compare(a < 9, b < 9));
        obsoleteGearSlots.sort((a, b) -> Boolean.compare(a < 9, b < 9));
        unneededClutterSlots.sort((a, b) -> Boolean.compare(a < 9, b < 9));
        result.addAll(alwaysJunkSlots);
        result.addAll(excessStoneSlots);
        result.addAll(obsoleteGearSlots);
        result.addAll(unneededClutterSlots);
        // Tier-5 emergency anti-softlock fallback: if inventory is critically full (<= 2 free slots) and
        // Tiers 1-4 yielded nothing, toss tiny low-value food scraps or dead worn spare pickaxes so
        // crafting / furnace harvesting / workstation reclamation can NEVER deadlock!
        if (result.isEmpty() && freeSlots <= 2) {
            List<Integer> emergencySlots = new ArrayList<>();
            for (int i = 0; i < limit; i++) {
                ItemStack stack = inventory.get(i);
                if (stack == null || stack.isEmpty()) {
                    continue;
                }
                Item item = stack.getItem();
                if (item == Items.IRON_NUGGET
                        || (stack.getCount() <= 2 && (item == Items.APPLE || item == Items.CARROT
                        || item == Items.POTATO || item == Items.MELON_SLICE
                        || item == Items.SWEET_BERRIES || item == Items.BEETROOT
                        || item == Items.GLOW_BERRIES))
                        || (healthyPickCount >= 2 && pickTierRank(item) > 0 && pickTierRank(item) < bestPickTier
                        && stack.isDamageableItem() && stack.getMaxDamage() - stack.getDamageValue() <= 24)) {
                    emergencySlots.add(i);
                }
            }
            emergencySlots.sort((a, b) -> Boolean.compare(a < 9, b < 9));
            result.addAll(emergencySlots);
        }
        return result;
    }

    private static int pickTierRank(Item item) {
        if (item == Items.NETHERITE_PICKAXE || item == Items.DIAMOND_PICKAXE) {
            return 4;
        }
        if (item == Items.IRON_PICKAXE) {
            return 3;
        }
        if (item == Items.STONE_PICKAXE || item == Items.COPPER_PICKAXE) {
            return 2;
        }
        if (item == Items.WOODEN_PICKAXE || item == Items.GOLDEN_PICKAXE) {
            return 1;
        }
        return 0;
    }

    private static int swordTierRank(Item item) {
        if (item == Items.NETHERITE_SWORD || item == Items.DIAMOND_SWORD) {
            return 4;
        }
        if (item == Items.IRON_SWORD) {
            return 3;
        }
        if (item == Items.STONE_SWORD || item == Items.COPPER_SWORD) {
            return 2;
        }
        if (item == Items.WOODEN_SWORD || item == Items.GOLDEN_SWORD) {
            return 1;
        }
        return 0;
    }

    private static boolean isObsoleteGear(
            ItemStack stack,
            Item item,
            int bestPickTier,
            boolean hasHealthyDiamondPick,
            int bestSwordTier
    ) {
        if (item == Items.WOODEN_PICKAXE && bestPickTier >= 2) {
            return true;
        }
        if ((item == Items.STONE_PICKAXE || item == Items.COPPER_PICKAXE) && hasHealthyDiamondPick) {
            return true;
        }
        int swordRank = swordTierRank(item);
        if (swordRank > 0 && swordRank < bestSwordTier) {
            return true;
        }
        if (item == Items.BOW) {
            // Unenchanted bows and worn skeleton drops (DiamondLoop tosses ARROW anyway!) are clutter
            if (!stack.isEnchanted() || (stack.isDamageableItem() && stack.getMaxDamage() - stack.getDamageValue() <= 120)) {
                return true;
            }
        }
        if (item == Items.CROSSBOW || item == Items.TRIDENT) {
            return true;
        }
        String path = BuiltInRegistries.ITEM.getKey(item).getPath();
        // Hard-mode zombie/husk/piglin mob-drop shovels, spears, and copper armor are pure backpack clutter
        if (path.endsWith("_shovel") || path.endsWith("_spear")) {
            return true;
        }
        if (path.startsWith("copper_") && (path.endsWith("_helmet") || path.endsWith("_chestplate")
                || path.endsWith("_leggings") || path.endsWith("_boots"))) {
            return true;
        }
        // Leather/chainmail/gold mob-drop armor is always clutter; loose iron armor in the backpack
        // is discarded once at diamond tier (after diamond armor pieces replace worn iron pieces).
        if (item == Items.LEATHER_HELMET || item == Items.LEATHER_CHESTPLATE
                || item == Items.LEATHER_LEGGINGS || item == Items.LEATHER_BOOTS
                || item == Items.CHAINMAIL_HELMET || item == Items.CHAINMAIL_CHESTPLATE
                || item == Items.CHAINMAIL_LEGGINGS || item == Items.CHAINMAIL_BOOTS
                || item == Items.GOLDEN_HELMET || item == Items.GOLDEN_CHESTPLATE
                || item == Items.GOLDEN_LEGGINGS || item == Items.GOLDEN_BOOTS) {
            return true;
        }
        return bestPickTier >= 4 && (item == Items.IRON_HELMET || item == Items.IRON_CHESTPLATE
                || item == Items.IRON_LEGGINGS || item == Items.IRON_BOOTS);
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
