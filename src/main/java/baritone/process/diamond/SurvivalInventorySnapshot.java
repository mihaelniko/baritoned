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

import baritone.process.combat.ArmorAndTotemEvaluator;
import baritone.process.combat.WeaponSelector;
import baritone.process.craft.FuelCatalog;
import baritone.process.craft.ToolReplacementMonitor;
import baritone.process.craft.ToolTier;
import baritone.process.human.AutoEatProcess;
import baritone.process.human.AutoTorchProcess;
import baritone.process.supply.SupplyPlanner;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.food.FoodProperties;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.equipment.Equippable;

import java.util.*;

/**
 * Pure, immutable inventory and gear readiness snapshot evaluated by {@link DiamondLoopPlanner}.
 */
public final class SurvivalInventorySnapshot {

    public static final int PICKAXE_HEALTHY_DURABILITY = 24;
    public static final int BOOTSTRAP_PICKAXE_DURABILITY = 14;

    private static final Set<Item> OVERWORLD_BURNABLE_LOGS = Set.of(
            Items.OAK_LOG, Items.SPRUCE_LOG, Items.BIRCH_LOG, Items.JUNGLE_LOG,
            Items.ACACIA_LOG, Items.DARK_OAK_LOG, Items.MANGROVE_LOG, Items.CHERRY_LOG,
            Items.PALE_OAK_LOG, Items.POPLAR_LOG,
            Items.OAK_WOOD, Items.SPRUCE_WOOD, Items.BIRCH_WOOD, Items.JUNGLE_WOOD,
            Items.ACACIA_WOOD, Items.DARK_OAK_WOOD, Items.MANGROVE_WOOD, Items.CHERRY_WOOD,
            Items.PALE_OAK_WOOD, Items.POPLAR_WOOD
    );

    private static final Map<Item, Integer> RAW_COOKABLE_FOOD_NUTRITION = new LinkedHashMap<>();

    static {
        RAW_COOKABLE_FOOD_NUTRITION.put(Items.BEEF, 8);
        RAW_COOKABLE_FOOD_NUTRITION.put(Items.PORKCHOP, 8);
        RAW_COOKABLE_FOOD_NUTRITION.put(Items.MUTTON, 6);
        RAW_COOKABLE_FOOD_NUTRITION.put(Items.CHICKEN, 6);
        RAW_COOKABLE_FOOD_NUTRITION.put(Items.SALMON, 6);
        RAW_COOKABLE_FOOD_NUTRITION.put(Items.RABBIT, 5);
        RAW_COOKABLE_FOOD_NUTRITION.put(Items.COD, 5);
        RAW_COOKABLE_FOOD_NUTRITION.put(Items.POTATO, 5);
    }

    public final int burnableLogs;
    public final int totalLogs;
    public final int totalPlanks;
    public final int totalSticks;
    public final int plankCraftableEquivalent;
    public final int woodPlankEquivalent;

    public final int cobbleEquivalent;
    public final int rawIronCount;
    public final int ironIngotCount;
    public final int coalAndCharcoalCount;
    public final int torchCount;
    public final int diamondCount;

    public final ToolTier bestPickaxeTier;
    public final int bestPickaxeDurability;
    public final int bestUsablePickaxeDurability;
    public final int totalIronOrBetterPickaxeDurability;
    public final int healthyDiamondPickaxes;
    public final int healthyIronOrBetterPickaxes;
    public final int healthyStoneOrBetterPickaxes;
    public final int healthyStoneOnlyPickaxes;
    public final int healthyWoodOrBetterPickaxes;

    public final boolean hasCraftingTable;
    public final boolean hasFurnace;
    public final int furnaceCount;
    public final boolean hasShield;
    public final boolean hasHealthyShield;
    public final boolean hasStoneOrBetterWeapon;
    public final boolean hasStoneOrBetterSword;
    public final boolean hasIronOrBetterWeapon;
    public final boolean hasDiamondOrBetterWeapon;
    public final boolean hasStoneOrBetterAxe;

    public final Item nextMissingIronArmorPiece;
    public final Item nextMissingDiamondArmorPiece;
    public final List<Item> missingDiamondArmorPieces;
    public final int ironOrBetterArmorCount;
    public final boolean hasFullDiamondArmor;
    public final int safeFoodNutrition;
    public final int wheatEquivalent;
    public final Item primaryRawFoodItem;
    public final int primaryRawFoodCount;
    public final int totalRawFoodCookedNutrition;
    public final long availableFuelTicks;

    public final int freeSlots;
    public final List<Integer> discardableJunkSlots;

    private SurvivalInventorySnapshot(
            int burnableLogs,
            int totalLogs,
            int totalPlanks,
            int totalSticks,
            int cobbleEquivalent,
            int rawIronCount,
            int ironIngotCount,
            int coalAndCharcoalCount,
            int torchCount,
            int diamondCount,
            ToolTier bestPickaxeTier,
            int bestPickaxeDurability,
            int bestUsablePickaxeDurability,
            int totalIronOrBetterPickaxeDurability,
            int healthyDiamondPickaxes,
            int healthyIronOrBetterPickaxes,
            int healthyStoneOrBetterPickaxes,
            int healthyStoneOnlyPickaxes,
            int healthyWoodOrBetterPickaxes,
            boolean hasCraftingTable,
            int furnaceCount,
            boolean hasShield,
            boolean hasHealthyShield,
            boolean hasStoneOrBetterWeapon,
            boolean hasStoneOrBetterSword,
            boolean hasIronOrBetterWeapon,
            boolean hasDiamondOrBetterWeapon,
            boolean hasStoneOrBetterAxe,
            Item nextMissingIronArmorPiece,
            Item nextMissingDiamondArmorPiece,
            List<Item> missingDiamondArmorPieces,
            int ironOrBetterArmorCount,
            boolean hasFullDiamondArmor,
            int safeFoodNutrition,
            int wheatEquivalent,
            Item primaryRawFoodItem,
            int primaryRawFoodCount,
            int totalRawFoodCookedNutrition,
            long availableFuelTicks,
            int freeSlots,
            List<Integer> discardableJunkSlots
    ) {
        this.burnableLogs = burnableLogs;
        this.totalLogs = totalLogs;
        this.totalPlanks = totalPlanks;
        this.totalSticks = totalSticks;
        this.plankCraftableEquivalent = totalLogs * 4 + totalPlanks;
        this.woodPlankEquivalent = this.plankCraftableEquivalent + (totalSticks / 2);
        this.cobbleEquivalent = cobbleEquivalent;
        this.rawIronCount = rawIronCount;
        this.ironIngotCount = ironIngotCount;
        this.coalAndCharcoalCount = coalAndCharcoalCount;
        this.torchCount = torchCount;
        this.diamondCount = diamondCount;
        this.bestPickaxeTier = bestPickaxeTier;
        this.bestPickaxeDurability = bestPickaxeDurability;
        this.bestUsablePickaxeDurability = bestUsablePickaxeDurability;
        this.totalIronOrBetterPickaxeDurability = totalIronOrBetterPickaxeDurability;
        this.healthyDiamondPickaxes = healthyDiamondPickaxes;
        this.healthyIronOrBetterPickaxes = healthyIronOrBetterPickaxes;
        this.healthyStoneOrBetterPickaxes = healthyStoneOrBetterPickaxes;
        this.healthyStoneOnlyPickaxes = healthyStoneOnlyPickaxes;
        this.healthyWoodOrBetterPickaxes = healthyWoodOrBetterPickaxes;
        this.hasCraftingTable = hasCraftingTable;
        this.furnaceCount = Math.max(0, furnaceCount);
        this.hasFurnace = this.furnaceCount > 0;
        this.hasShield = hasShield;
        this.hasHealthyShield = hasHealthyShield;
        this.hasStoneOrBetterWeapon = hasStoneOrBetterWeapon;
        this.hasStoneOrBetterSword = hasStoneOrBetterSword;
        this.hasIronOrBetterWeapon = hasIronOrBetterWeapon;
        this.hasDiamondOrBetterWeapon = hasDiamondOrBetterWeapon;
        this.hasStoneOrBetterAxe = hasStoneOrBetterAxe;
        this.nextMissingIronArmorPiece = nextMissingIronArmorPiece;
        this.nextMissingDiamondArmorPiece = nextMissingDiamondArmorPiece;
        this.missingDiamondArmorPieces = Collections.unmodifiableList(missingDiamondArmorPieces);
        this.ironOrBetterArmorCount = ironOrBetterArmorCount;
        this.hasFullDiamondArmor = hasFullDiamondArmor;
        this.safeFoodNutrition = safeFoodNutrition;
        this.wheatEquivalent = wheatEquivalent;
        this.primaryRawFoodItem = primaryRawFoodItem;
        this.primaryRawFoodCount = primaryRawFoodCount;
        this.totalRawFoodCookedNutrition = totalRawFoodCookedNutrition;
        this.availableFuelTicks = availableFuelTicks;
        this.freeSlots = freeSlots;
        this.discardableJunkSlots = Collections.unmodifiableList(discardableJunkSlots);
    }

    public boolean hasHealthyDiamondPickaxe() {
        return healthyDiamondPickaxes > 0;
    }

    public boolean hasHealthyIronOrBetterPickaxe() {
        return healthyIronOrBetterPickaxes > 0;
    }

    public boolean hasHealthyStoneOrBetterPickaxe() {
        return healthyStoneOrBetterPickaxes > 0;
    }

    public boolean hasHealthyWoodOrBetterPickaxe() {
        return healthyWoodOrBetterPickaxes > 0;
    }

    /**
     * Returns true if inventory already holds at least {@code neededSticks} sticks, OR has enough
     * craftable planks (2 planks -> 4 sticks) to cover the shortfall.
     */
    public boolean canSupplySticks(int neededSticks) {
        if (neededSticks <= 0 || totalSticks >= neededSticks) {
            return true;
        }
        int shortfall = neededSticks - totalSticks;
        int batches = (shortfall + 3) / 4;
        return plankCraftableEquivalent >= batches * 2;
    }

    public boolean hasSmeltFuelFor(int items) {
        if (items <= 0) {
            return true;
        }
        return availableFuelTicks >= (long) items * FuelCatalog.TICKS_PER_SMELTED_ITEM;
    }

    public static boolean isBurnableLog(Item item) {
        return item != null && OVERWORLD_BURNABLE_LOGS.contains(item);
    }

    public static boolean isAnyLog(Item item) {
        if (item == null || item == Items.AIR) {
            return false;
        }
        if (OVERWORLD_BURNABLE_LOGS.contains(item) || item == Items.CRIMSON_STEM || item == Items.WARPED_STEM) {
            return true;
        }
        String path = BuiltInRegistries.ITEM.getKey(item).getPath();
        return path.endsWith("_log") || path.endsWith("_stem");
    }

    public static boolean isAnyPlank(Item item) {
        if (item == null || item == Items.AIR) {
            return false;
        }
        return BuiltInRegistries.ITEM.getKey(item).getPath().endsWith("_planks");
    }

    public static boolean isCobbleForToolOrFurnace(Item item) {
        return item == Items.COBBLESTONE || item == Items.COBBLED_DEEPSLATE || item == Items.BLACKSTONE;
    }

    public boolean hasFullDiamondGear() {
        return bestPickaxeTier.meets(ToolTier.DIAMOND) && hasDiamondOrBetterWeapon && hasFullDiamondArmor;
    }

    public static int diamondCostForArmorPiece(Item item) {
        if (item == Items.DIAMOND_CHESTPLATE) {
            return 8;
        }
        if (item == Items.DIAMOND_LEGGINGS) {
            return 7;
        }
        if (item == Items.DIAMOND_HELMET) {
            return 5;
        }
        if (item == Items.DIAMOND_BOOTS) {
            return 4;
        }
        return 99;
    }

    public static int ironCostForArmorPiece(Item item) {
        if (item == Items.IRON_CHESTPLATE) {
            return 8;
        }
        if (item == Items.IRON_LEGGINGS) {
            return 7;
        }
        if (item == Items.IRON_HELMET) {
            return 5;
        }
        if (item == Items.IRON_BOOTS) {
            return 4;
        }
        return 99;
    }

    /**
     * Captures a pure snapshot from player inventory stacks, offhand stack, and worn armor stacks.
     */
    public static SurvivalInventorySnapshot from(
            List<ItemStack> inventory,
            ItemStack offhand,
            Map<EquipmentSlot, ItemStack> wornArmor
    ) {
        return from(inventory, offhand, wornArmor, BOOTSTRAP_PICKAXE_DURABILITY, PICKAXE_HEALTHY_DURABILITY);
    }

    public static SurvivalInventorySnapshot from(
            List<ItemStack> inventory,
            ItemStack offhand,
            Map<EquipmentSlot, ItemStack> wornArmor,
            int minBootstrapDurability,
            int minHealthyIronDurability
    ) {
        return from(inventory, offhand, wornArmor, minBootstrapDurability, minHealthyIronDurability, false, false);
    }

    public static SurvivalInventorySnapshot from(
            List<ItemStack> inventory,
            ItemStack offhand,
            Map<EquipmentSlot, ItemStack> wornArmor,
            int minBootstrapDurability,
            int minHealthyIronDurability,
            boolean hasNearbyPlacedTable,
            boolean hasNearbyPlacedFurnace
    ) {
        return from(inventory, offhand, wornArmor, minBootstrapDurability, minHealthyIronDurability,
                hasNearbyPlacedTable, hasNearbyPlacedFurnace ? 1 : 0);
    }

    public static SurvivalInventorySnapshot from(
            List<ItemStack> inventory,
            ItemStack offhand,
            Map<EquipmentSlot, ItemStack> wornArmor,
            int minBootstrapDurability,
            int minHealthyIronDurability,
            boolean hasNearbyPlacedTable,
            int nearbyPlacedFurnaces
    ) {
        int bootstrapFloor = Math.max(BOOTSTRAP_PICKAXE_DURABILITY, minBootstrapDurability);
        int ironHealthyFloor = Math.max(Math.max(PICKAXE_HEALTHY_DURABILITY, bootstrapFloor + 6), minHealthyIronDurability);
        int burnableLogs = 0;
        int totalLogs = 0;
        int totalPlanks = 0;
        int totalSticks = 0;
        int cobble = 0;
        int rawIron = 0;
        int ironIngots = 0;
        int coal = 0;
        int torches = 0;
        int diamonds = 0;

        ToolTier bestPickTier = ToolTier.NONE;
        int bestPickDur = 0;
        int bestUsableIronPickDur = 0;
        int bestUsableAnyPickDur = 0;
        int totalIronPickDur = 0;
        int healthyDiamondPicks = 0;
        int healthyIronPicks = 0;
        int healthyStonePicks = 0;
        int healthyStoneOnlyPicks = 0;
        int healthyWoodPicks = 0;

        boolean hasTable = hasNearbyPlacedTable;
        int furnaceCount = Math.max(0, nearbyPlacedFurnaces);
        boolean hasShield = WeaponSelector.isShield(offhand);
        boolean hasHealthyShield = hasShield && ToolReplacementMonitor.remainingDurability(offhand) > 65;
        boolean hasStoneWeapon = false;
        boolean hasStoneSword = false;
        boolean hasIronWeapon = false;
        boolean hasDiamondWeapon = false;
        boolean hasStoneAxe = false;

        EnumSet<EquipmentSlot> coveredArmorSlots = EnumSet.noneOf(EquipmentSlot.class);
        EnumSet<EquipmentSlot> coveredDiamondArmorSlots = EnumSet.noneOf(EquipmentSlot.class);
        if (wornArmor != null) {
            for (EquipmentSlot slot : ArmorAndTotemEvaluator.ARMOR_SLOTS) {
                ItemStack piece = wornArmor.get(slot);
                if (isIronOrBetterArmor(piece)) {
                    coveredArmorSlots.add(slot);
                }
                if (isDiamondOrBetterArmor(piece)) {
                    coveredDiamondArmorSlots.add(slot);
                }
            }
        }

        int safeFoodNutr = 0;
        int wheatEq = 0;
        if (AutoEatProcess.isAcceptableFood(offhand, false)) {
            FoodProperties fp = offhand.get(DataComponents.FOOD);
            if (fp != null) {
                safeFoodNutr += fp.nutrition() * offhand.getCount();
            }
        }
        if (AutoTorchProcess.isLightTorch(offhand)) {
            torches += offhand.getCount();
        }

        Map<Item, Integer> rawFoodCounts = new LinkedHashMap<>();
        long fuelTicks = 0L;

        int limit = inventory == null ? 0 : Math.min(36, inventory.size());
        for (int i = 0; i < limit; i++) {
            ItemStack s = inventory.get(i);
            if (s == null || s.isEmpty()) {
                continue;
            }
            Item item = s.getItem();
            int count = s.getCount();

            if (isBurnableLog(item)) {
                burnableLogs += count;
            }
            if (isAnyLog(item)) {
                totalLogs += count;
            } else if (isAnyPlank(item)) {
                totalPlanks += count;
            } else if (item == Items.STICK) {
                totalSticks += count;
            }

            if (isCobbleForToolOrFurnace(item)) {
                cobble += count;
            } else if (item == Items.RAW_IRON) {
                rawIron += count;
            } else if (item == Items.IRON_INGOT) {
                ironIngots += count;
            } else if (item == Items.COAL || item == Items.CHARCOAL) {
                coal += count;
            } else if (item == Items.DIAMOND) {
                diamonds += count;
            } else if (item == Items.WHEAT) {
                wheatEq += count;
            } else if (item == Items.HAY_BLOCK) {
                wheatEq += count * 9;
            } else if (item == Items.CRAFTING_TABLE) {
                hasTable = true;
            } else if (item == Items.FURNACE || item == Items.BLAST_FURNACE || item == Items.SMOKER) {
                furnaceCount += count;
            }

            if (AutoTorchProcess.isLightTorch(s)) {
                torches += count;
            }
            if (WeaponSelector.isShield(s)) {
                hasShield = true;
                if (ToolReplacementMonitor.remainingDurability(s) > 65) {
                    hasHealthyShield = true;
                }
            }

            // Pickaxe evaluation
            ToolTier pickTier = ToolTier.pickaxeTierOf(item);
            if (pickTier != ToolTier.NONE) {
                int dur = ToolReplacementMonitor.remainingDurability(s);
                if (pickTier.harvestLevel() > bestPickTier.harvestLevel()
                        || (pickTier == bestPickTier && dur > bestPickDur)) {
                    bestPickTier = pickTier;
                    bestPickDur = dur;
                }
                if (dur > ironHealthyFloor && pickTier.meets(ToolTier.DIAMOND)) {
                    healthyDiamondPicks++;
                }
                if (dur > ironHealthyFloor && pickTier.meets(ToolTier.IRON)) {
                    healthyIronPicks++;
                    totalIronPickDur += dur;
                    if (dur > bestUsableIronPickDur) {
                        bestUsableIronPickDur = dur;
                    }
                }
                if (dur > bootstrapFloor) {
                    if (dur > bestUsableAnyPickDur) {
                        bestUsableAnyPickDur = dur;
                    }
                    if (pickTier.meets(ToolTier.STONE)) {
                        healthyStonePicks++;
                    }
                    if (pickTier == ToolTier.STONE) {
                        healthyStoneOnlyPicks++;
                    }
                    if (pickTier.meets(ToolTier.WOOD)) {
                        healthyWoodPicks++;
                    }
                }
            }

            // Weapons & axes
            int remDur = ToolReplacementMonitor.remainingDurability(s);
            if (remDur > bootstrapFloor) {
                if (item == Items.STONE_SWORD || item == Items.COPPER_SWORD || item == Items.IRON_SWORD
                        || item == Items.DIAMOND_SWORD || item == Items.NETHERITE_SWORD) {
                    hasStoneSword = true;
                    hasStoneWeapon = true;
                } else if (item == Items.STONE_AXE || item == Items.COPPER_AXE || item == Items.IRON_AXE
                        || item == Items.DIAMOND_AXE || item == Items.NETHERITE_AXE) {
                    hasStoneWeapon = true;
                }
                if (item == Items.IRON_SWORD || item == Items.DIAMOND_SWORD || item == Items.NETHERITE_SWORD) {
                    hasIronWeapon = true;
                }
                if (item == Items.DIAMOND_SWORD || item == Items.NETHERITE_SWORD) {
                    hasDiamondWeapon = true;
                }
                if (item == Items.STONE_AXE || item == Items.COPPER_AXE || item == Items.IRON_AXE
                        || item == Items.DIAMOND_AXE || item == Items.NETHERITE_AXE) {
                    hasStoneAxe = true;
                }
            }

            // Carried iron-or-better & diamond-or-better armor (pending auto-equip)
            if (isIronOrBetterArmor(s)) {
                Equippable eq = s.get(DataComponents.EQUIPPABLE);
                if (eq != null && eq.slot().isArmor()) {
                    coveredArmorSlots.add(eq.slot());
                }
            }
            if (isDiamondOrBetterArmor(s)) {
                Equippable eq = s.get(DataComponents.EQUIPPABLE);
                if (eq != null && eq.slot().isArmor()) {
                    coveredDiamondArmorSlots.add(eq.slot());
                }
            }

            // Food evaluation
            Integer rawCookedNutr = RAW_COOKABLE_FOOD_NUTRITION.get(item);
            if (rawCookedNutr != null) {
                rawFoodCounts.merge(item, count, Integer::sum);
            } else if (AutoEatProcess.isAcceptableFood(s, false)) {
                FoodProperties fp = s.get(DataComponents.FOOD);
                if (fp != null) {
                    safeFoodNutr += fp.nutrition() * count;
                }
            }

            // Potential fuel ticks (remembering 1 burnable log -> 4 planks -> 1200 ticks!)
            if (FuelCatalog.isAutoSelectableFuel(item)) {
                int perItem = FuelCatalog.burnTicks(item);
                if (isBurnableLog(item)) {
                    perItem = Math.max(perItem, 1200);
                }
                fuelTicks += (long) count * perItem;
            }
        }

        // Pick primary raw food item with highest total cooked nutrition
        Item primaryRaw = null;
        int primaryRawCnt = 0;
        int totalRawCooked = 0;
        int bestRawNutr = 0;
        for (Map.Entry<Item, Integer> e : rawFoodCounts.entrySet()) {
            int nutrPer = RAW_COOKABLE_FOOD_NUTRITION.getOrDefault(e.getKey(), 5);
            int totalForItem = nutrPer * e.getValue();
            totalRawCooked += totalForItem;
            if (totalForItem > bestRawNutr) {
                bestRawNutr = totalForItem;
                primaryRaw = e.getKey();
                primaryRawCnt = e.getValue();
            }
        }

        // Next missing iron armor piece: Chestplate (8, +6 armor) -> Boots (4, +2 armor, stays worn
        // until the very last Diamond piece!) -> Leggings (7) -> Helmet (5)
        Item nextArmor = null;
        if (!coveredArmorSlots.contains(EquipmentSlot.CHEST)) {
            nextArmor = Items.IRON_CHESTPLATE;
        } else if (!coveredArmorSlots.contains(EquipmentSlot.FEET)) {
            nextArmor = Items.IRON_BOOTS;
        } else if (!coveredArmorSlots.contains(EquipmentSlot.LEGS)) {
            nextArmor = Items.IRON_LEGGINGS;
        } else if (!coveredArmorSlots.contains(EquipmentSlot.HEAD)) {
            nextArmor = Items.IRON_HELMET;
        }

        // Missing diamond armor pieces in protection-efficiency order: Chestplate (8) -> Leggings (7) -> Helmet (5) -> Boots (4)
        List<Item> missingDiamondArmor = new ArrayList<>(4);
        if (!coveredDiamondArmorSlots.contains(EquipmentSlot.CHEST)) {
            missingDiamondArmor.add(Items.DIAMOND_CHESTPLATE);
        }
        if (!coveredDiamondArmorSlots.contains(EquipmentSlot.LEGS)) {
            missingDiamondArmor.add(Items.DIAMOND_LEGGINGS);
        }
        if (!coveredDiamondArmorSlots.contains(EquipmentSlot.HEAD)) {
            missingDiamondArmor.add(Items.DIAMOND_HELMET);
        }
        if (!coveredDiamondArmorSlots.contains(EquipmentSlot.FEET)) {
            missingDiamondArmor.add(Items.DIAMOND_BOOTS);
        }
        Item nextDiamondArmor = missingDiamondArmor.isEmpty() ? null : missingDiamondArmor.get(0);
        boolean fullDiamondArmor = missingDiamondArmor.isEmpty();

        int free = inventory == null ? 0 : SupplyPlanner.countFreeSlots(inventory);
        List<Integer> junk = InventoryJunkManager.selectDiscardSlots(
                inventory, InventoryJunkManager.DEFAULT_KEEP_COBBLE_RESERVE, safeFoodNutr);

        int bestUsableCombined = Math.max(bestUsableIronPickDur, bestUsableAnyPickDur);
        int bestUsablePickDur = bestUsableCombined > 0 ? bestUsableCombined : bestPickDur;

        return new SurvivalInventorySnapshot(
                burnableLogs,
                totalLogs,
                totalPlanks,
                totalSticks,
                cobble,
                rawIron,
                ironIngots,
                coal,
                torches,
                diamonds,
                bestPickTier,
                bestPickDur,
                bestUsablePickDur,
                totalIronPickDur,
                healthyDiamondPicks,
                healthyIronPicks,
                healthyStonePicks,
                healthyStoneOnlyPicks,
                healthyWoodPicks,
                hasTable,
                furnaceCount,
                hasShield,
                hasHealthyShield,
                hasStoneWeapon,
                hasStoneSword,
                hasIronWeapon,
                hasDiamondWeapon,
                hasStoneAxe,
                nextArmor,
                nextDiamondArmor,
                missingDiamondArmor,
                coveredArmorSlots.size(),
                fullDiamondArmor,
                safeFoodNutr,
                wheatEq,
                primaryRaw,
                primaryRawCnt,
                totalRawCooked,
                fuelTicks,
                free,
                junk
        );
    }

    private static boolean isDiamondOrBetterArmor(ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return false;
        }
        Item item = stack.getItem();
        return item == Items.DIAMOND_HELMET || item == Items.DIAMOND_CHESTPLATE
                || item == Items.DIAMOND_LEGGINGS || item == Items.DIAMOND_BOOTS
                || item == Items.NETHERITE_HELMET || item == Items.NETHERITE_CHESTPLATE
                || item == Items.NETHERITE_LEGGINGS || item == Items.NETHERITE_BOOTS;
    }

    private static boolean isIronOrBetterArmor(ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return false;
        }
        Item item = stack.getItem();
        if (isDiamondOrBetterArmor(stack)) {
            return true;
        }
        boolean isIron = item == Items.IRON_HELMET || item == Items.IRON_CHESTPLATE
                || item == Items.IRON_LEGGINGS || item == Items.IRON_BOOTS;
        if (!isIron) {
            return false;
        }
        // Require > 20 durability on Iron armor so a 2-durability Iron Chestplate doesn't hide
        // the need to replace it before it breaks in Hard-Mode cave combat!
        return ToolReplacementMonitor.remainingDurability(stack) > 20;
    }
}
