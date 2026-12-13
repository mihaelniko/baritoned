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

import baritone.api.process.IDiamondLoopProcess.Phase;
import baritone.process.craft.ToolTier;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;

import java.util.Collections;
import java.util.Set;

/**
 * Pure, stateless, headless-testable progression and self-sustainment decision engine for
 * {@link baritone.process.DiamondLoopProcess}.
 * <p>
 * Evaluates current inventory, gear, supplies, depth, and cooldowns to determine the next
 * safe, human-mode-compatible action from empty hands all the way through hours-long deep
 * diamond mining.
 */
public final class DiamondLoopPlanner {

    public enum ActionType {
        DISCARD_JUNK,
        GATHER_WOOD,
        GATHER_STONE,
        GATHER_FOOD,
        CRAFT,
        SMELT,
        MINE_IRON,
        DESCEND_TO_DIAMOND,
        MINE_DIAMONDS,
        RETURN_TO_SURFACE
    }

    public record Directive(ActionType action, Phase phase, Item item, int count, String reason) {
        public static Directive of(ActionType action, Phase phase, String reason) {
            return new Directive(action, phase, null, 0, reason);
        }

        public static Directive craft(Item item, int count, String reason) {
            return new Directive(ActionType.CRAFT, Phase.CRAFT_OR_SMELT, item, Math.max(1, count), reason);
        }

        public static Directive smelt(Item itemOrInput, int count, String reason) {
            return new Directive(ActionType.SMELT, Phase.CRAFT_OR_SMELT, itemOrInput, Math.max(1, count), reason);
        }
    }

    public record Config(
            int diamondTargetY,
            int ironTargetY,
            boolean craftDiamondPickaxe,
            int diamondPickaxeReserve,
            boolean craftArmor,
            boolean craftShield,
            boolean autoDiscardJunk,
            int surfaceTargetWoodPlanks,
            int undergroundMinWoodPlanks,
            int surfaceTargetFoodNutrition,
            int undergroundMinFoodNutrition,
            int surfaceMinTorches,
            int undergroundMinTorches
    ) {
        public static Config defaults() {
            return new Config(
                    -54,
                    16,
                    true,
                    5,
                    true,
                    true,
                    true,
                    48, // 12 logs worth of planks before descending
                    6,
                    40, // ~5 cooked steaks/porkchops before descending
                    12, // ascend to restock when below 12 nutrition (~1.5 steaks)
                    20,
                    10
            );
        }
    }

    public record WorldContext(
            int playerY,
            boolean onSurface,
            boolean woodSearchExhausted,
            boolean foodSearchExhausted,
            Set<Item> craftCooldownItems
    ) {
        public boolean isOnCooldown(Item item) {
            return item != null && craftCooldownItems != null && craftCooldownItems.contains(item);
        }

        public static WorldContext of(int playerY, boolean onSurface) {
            return new WorldContext(playerY, onSurface, false, false, Collections.emptySet());
        }
    }

    private DiamondLoopPlanner() {
    }

    /**
     * Deterministically selects the next {@link Directive} for the continuous diamond loop.
     */
    public static Directive decide(SurvivalInventorySnapshot snap, WorldContext ctx, Config cfg) {
        if (snap == null || ctx == null || cfg == null) {
            return Directive.of(ActionType.MINE_DIAMONDS, Phase.MINE_DIAMONDS, "default");
        }

        // 0. Keep inventory free slots healthy so crafting, workstation reclaim, and diamond pickup never stall
        if (cfg.autoDiscardJunk && snap.freeSlots <= 4 && !snap.discardableJunkSlots.isEmpty()) {
            return Directive.of(ActionType.DISCARD_JUNK, Phase.DISCARD_JUNK, "freeing inventory space");
        }

        // 1. Bare-hand wood -> crafting table -> best available pickaxe bootstrap/replacement
        if (!snap.hasHealthyWoodOrBetterPickaxe()) {
            if (!snap.hasCraftingTable) {
                if (snap.woodPlankEquivalent >= 4 && !ctx.isOnCooldown(Items.CRAFTING_TABLE)) {
                    return Directive.craft(Items.CRAFTING_TABLE, 1, "bootstrap crafting table");
                }
                return needWood(ctx, "bootstrap logs for crafting table");
            }
            // Prefer crafting the highest-tier pickaxe we already hold materials for rather than
            // stepping down to wooden when an iron/stone pickaxe just wore below durability floor!
            if (cfg.craftDiamondPickaxe
                    && snap.diamondCount >= cfg.diamondPickaxeReserve
                    && snap.woodPlankEquivalent >= 2
                    && !ctx.isOnCooldown(Items.DIAMOND_PICKAXE)) {
                return Directive.craft(Items.DIAMOND_PICKAXE, 1, "craft diamond pickaxe replacement");
            }
            if (snap.ironIngotCount >= 3
                    && snap.woodPlankEquivalent >= 2
                    && !ctx.isOnCooldown(Items.IRON_PICKAXE)) {
                return Directive.craft(Items.IRON_PICKAXE, 1, "craft iron pickaxe replacement");
            }
            if (snap.cobbleEquivalent >= 3
                    && snap.woodPlankEquivalent >= 2
                    && !ctx.isOnCooldown(Items.STONE_PICKAXE)) {
                return Directive.craft(Items.STONE_PICKAXE, 1, "craft stone pickaxe replacement");
            }
            if (snap.woodPlankEquivalent >= 5 && !ctx.isOnCooldown(Items.WOODEN_PICKAXE)) {
                return Directive.craft(Items.WOODEN_PICKAXE, 1, "bootstrap wooden pickaxe");
            }
            return needWood(ctx, "bootstrap logs for wooden pickaxe");
        }

        // 2. Always keep a portable Crafting Table
        if (!snap.hasCraftingTable) {
            if (snap.woodPlankEquivalent >= 4 && !ctx.isOnCooldown(Items.CRAFTING_TABLE)) {
                return Directive.craft(Items.CRAFTING_TABLE, 1, "craft portable crafting table");
            }
            return needWood(ctx, "gather wood for crafting table");
        }

        // 3. Stone Pickaxe & Furnace bootstrap (before going deep or smelting)
        if (!snap.hasHealthyStoneOrBetterPickaxe() && !snap.hasHealthyIronOrBetterPickaxe()) {
            if (cfg.craftDiamondPickaxe
                    && snap.diamondCount >= cfg.diamondPickaxeReserve
                    && snap.woodPlankEquivalent >= 2
                    && !ctx.isOnCooldown(Items.DIAMOND_PICKAXE)) {
                return Directive.craft(Items.DIAMOND_PICKAXE, 1, "craft diamond pickaxe");
            }
            if (snap.ironIngotCount >= 3
                    && snap.woodPlankEquivalent >= 2
                    && !ctx.isOnCooldown(Items.IRON_PICKAXE)) {
                return Directive.craft(Items.IRON_PICKAXE, 1, "craft iron pickaxe");
            }
            if (snap.woodPlankEquivalent < 2) {
                return needWood(ctx, "gather wood for stone pickaxe sticks");
            }
            if (snap.cobbleEquivalent < 3) {
                return Directive.of(ActionType.GATHER_STONE, Phase.GATHER_STONE, "gather cobble for stone pickaxe");
            }
            if (!ctx.isOnCooldown(Items.STONE_PICKAXE)) {
                return Directive.craft(Items.STONE_PICKAXE, 1, "craft stone pickaxe");
            }
        }

        if (!snap.hasFurnace) {
            // Mine enough cobble in one quick pass for furnace (8) + stone sword (2) + stone axe (3) = 13
            int neededCobble = (!snap.hasStoneOrBetterWeapon ? 2 : 0) + (!snap.hasStoneOrBetterAxe ? 3 : 0) + 8;
            if (snap.cobbleEquivalent < neededCobble) {
                return Directive.of(ActionType.GATHER_STONE, Phase.GATHER_STONE, "gather cobble for furnace and stone gear");
            }
            if (!ctx.isOnCooldown(Items.FURNACE)) {
                return Directive.craft(Items.FURNACE, 1, "craft portable furnace");
            }
        }

        // 4. Cook raw meat/potatoes or bake bread from wheat/hay once we have a solid batch (or need food now)
        if (snap.wheatEquivalent >= 3 && snap.safeFoodNutrition < cfg.surfaceTargetFoodNutrition
                && !ctx.isOnCooldown(Items.BREAD)) {
            int loaves = Math.min(16, snap.wheatEquivalent / 3);
            return Directive.craft(Items.BREAD, loaves, "craft bread from gathered wheat/hay");
        }
        if (snap.primaryRawFoodItem != null && snap.primaryRawFoodCount > 0
                && !ctx.isOnCooldown(snap.primaryRawFoodItem)) {
            boolean enoughGatheredOnSurface = (snap.safeFoodNutrition + snap.totalRawFoodCookedNutrition) >= cfg.surfaceTargetFoodNutrition;
            boolean urgentCook = !ctx.onSurface || ctx.foodSearchExhausted || snap.primaryRawFoodCount >= 6 || enoughGatheredOnSurface;
            if (urgentCook && (snap.safeFoodNutrition < cfg.surfaceTargetFoodNutrition || snap.primaryRawFoodCount >= 6)) {
                int batch = Math.min(snap.primaryRawFoodCount, 16);
                if (snap.hasSmeltFuelFor(batch)) {
                    return Directive.smelt(snap.primaryRawFoodItem, batch, "cook gathered food");
                }
            }
        }

        // 5. Craft basic melee weapon (and stone axe on surface for fast wood stocking)
        if (!snap.hasStoneOrBetterWeapon && snap.cobbleEquivalent >= 2 && snap.woodPlankEquivalent >= 1
                && !ctx.isOnCooldown(Items.STONE_SWORD)) {
            return Directive.craft(Items.STONE_SWORD, 1, "craft stone sword for self-defense");
        }
        if (ctx.onSurface && !snap.hasStoneOrBetterAxe && snap.woodPlankEquivalent < cfg.surfaceTargetWoodPlanks
                && snap.cobbleEquivalent >= 3 && snap.woodPlankEquivalent >= 2
                && !ctx.isOnCooldown(Items.STONE_AXE)) {
            return Directive.craft(Items.STONE_AXE, 1, "craft stone axe for fast tree chopping");
        }

        // 5b. Craft ready pickaxe/armor upgrades from already-carried materials BEFORE deciding to climb
        //     all the way to the surface for low wood (never dig 110 blocks of deepslate with a worn pickaxe
        //     when you already have diamonds/iron + 2 planks in your pocket!).
        if (!snap.hasHealthyIronOrBetterPickaxe()) {
            if (cfg.craftDiamondPickaxe
                    && snap.diamondCount >= cfg.diamondPickaxeReserve
                    && snap.woodPlankEquivalent >= 2
                    && !ctx.isOnCooldown(Items.DIAMOND_PICKAXE)) {
                return Directive.craft(Items.DIAMOND_PICKAXE, 1, "craft diamond pickaxe from surplus diamonds");
            }
            if (snap.ironIngotCount >= 3
                    && snap.woodPlankEquivalent >= 2
                    && !ctx.isOnCooldown(Items.IRON_PICKAXE)) {
                return Directive.craft(Items.IRON_PICKAXE, 1, "craft iron pickaxe");
            }
        }
        if (cfg.craftDiamondPickaxe
                && snap.bestPickaxeTier.harvestLevel() < ToolTier.DIAMOND.harvestLevel()
                && snap.diamondCount >= cfg.diamondPickaxeReserve
                && snap.woodPlankEquivalent >= 2
                && !ctx.isOnCooldown(Items.DIAMOND_PICKAXE)) {
            return Directive.craft(Items.DIAMOND_PICKAXE, 1, "upgrade to diamond pickaxe");
        }
        int earlyIronReserveForPick = snap.healthyIronOrBetterPickaxes >= 2
                || snap.bestPickaxeTier.meets(ToolTier.DIAMOND) ? 0 : 3;
        if (cfg.craftArmor && snap.nextMissingIronArmorPiece != null
                && !ctx.isOnCooldown(snap.nextMissingIronArmorPiece)) {
            int pieceCost = SurvivalInventorySnapshot.ironCostForArmorPiece(snap.nextMissingIronArmorPiece);
            if (snap.ironIngotCount >= earlyIronReserveForPick + pieceCost) {
                return Directive.craft(snap.nextMissingIronArmorPiece, 1, "craft iron armor upgrade");
            }
        }

        // 6. Wood & Food reserves (stock up on surface; return to surface when critically low underground)
        if (!ctx.onSurface && snap.woodPlankEquivalent < cfg.undergroundMinWoodPlanks) {
            return Directive.of(ActionType.RETURN_TO_SURFACE, Phase.RETURN_TO_SURFACE, "low wood underground");
        }
        if (ctx.onSurface && !ctx.woodSearchExhausted && snap.woodPlankEquivalent < cfg.surfaceTargetWoodPlanks) {
            return Directive.of(ActionType.GATHER_WOOD, Phase.GATHER_WOOD, "stocking surface wood reserve");
        }

        if (!ctx.onSurface && !ctx.foodSearchExhausted
                && snap.safeFoodNutrition < cfg.undergroundMinFoodNutrition
                && snap.primaryRawFoodCount == 0) {
            return Directive.of(ActionType.RETURN_TO_SURFACE, Phase.RETURN_TO_SURFACE, "low food underground");
        }
        if (ctx.onSurface && !ctx.foodSearchExhausted
                && (snap.safeFoodNutrition + snap.totalRawFoodCookedNutrition) < cfg.surfaceTargetFoodNutrition) {
            return Directive.of(ActionType.GATHER_FOOD, Phase.GATHER_FOOD, "stocking surface food reserve");
        }
        if (ctx.onSurface && snap.primaryRawFoodItem != null && snap.primaryRawFoodCount > 0
                && !ctx.isOnCooldown(snap.primaryRawFoodItem) && snap.hasSmeltFuelFor(Math.min(snap.primaryRawFoodCount, 16))) {
            return Directive.smelt(snap.primaryRawFoodItem, Math.min(snap.primaryRawFoodCount, 16), "cook remaining raw food");
        }

        // 7. Torches & Charcoal (mandatory for #human light visibility and preventing mob spawns!)
        int minTorches = ctx.onSurface ? cfg.surfaceMinTorches : cfg.undergroundMinTorches;
        if (snap.torchCount < minTorches && !ctx.isOnCooldown(Items.TORCH)) {
            if (snap.coalAndCharcoalCount >= 2 && snap.woodPlankEquivalent >= 1) {
                // Reserve 1 coal/charcoal per 8 raw iron waiting to smelt so we don't burn precious wood planks!
                int reserveForIron = snap.rawIronCount > 0
                        ? Math.min(Math.max(0, snap.coalAndCharcoalCount - 2), (snap.rawIronCount + 7) / 8)
                        : 0;
                int usableForTorches = Math.max(2, snap.coalAndCharcoalCount - reserveForIron);
                int craftCount = Math.min(32, Math.max(8, usableForTorches * 4));
                return Directive.craft(Items.TORCH, craftCount, "craft torches for underground lighting");
            }
            if (snap.burnableLogs >= 6 && !ctx.isOnCooldown(Items.CHARCOAL) && snap.hasSmeltFuelFor(4)) {
                int charcoalBatch = Math.min(6, snap.burnableLogs - 2);
                return Directive.smelt(Items.CHARCOAL, charcoalBatch, "smelt logs into charcoal for torches");
            }
            if (!ctx.onSurface && snap.torchCount < 6) {
                return Directive.of(ActionType.RETURN_TO_SURFACE, Phase.RETURN_TO_SURFACE, "out of torches and wood");
            }
            if (ctx.onSurface && !ctx.woodSearchExhausted && snap.burnableLogs < 8) {
                return Directive.of(ActionType.GATHER_WOOD, Phase.GATHER_WOOD, "gather logs for charcoal torches");
            }
        }

        // 8. Smelt raw iron when needed for pickaxe/gear or carrying a useful batch
        if (snap.rawIronCount > 0 && !ctx.isOnCooldown(Items.IRON_INGOT)) {
            boolean needPickaxeIron = !snap.hasHealthyIronOrBetterPickaxe() && (snap.ironIngotCount + snap.rawIronCount >= 3);
            boolean needShieldIron = cfg.craftShield && !snap.hasShield && snap.ironIngotCount < 1;
            boolean batchReady = snap.rawIronCount >= 4 && snap.ironIngotCount < 14;
            boolean overflowRaw = snap.rawIronCount >= 8;
            if (needPickaxeIron || needShieldIron || batchReady || overflowRaw) {
                int batch = Math.min(snap.rawIronCount, 16);
                if (snap.hasSmeltFuelFor(batch)) {
                    return Directive.smelt(Items.RAW_IRON, batch, "smelt raw iron into ingots");
                }
                if (snap.burnableLogs >= 4 && !ctx.isOnCooldown(Items.CHARCOAL) && snap.hasSmeltFuelFor(2)) {
                    return Directive.smelt(Items.CHARCOAL, 2, "smelt charcoal for iron smelting fuel");
                }
            }
        }

        // 9. Iron or Diamond Pickaxe guarantee (required to harvest diamond ore!)
        if (!snap.hasHealthyIronOrBetterPickaxe()) {
            if (cfg.craftDiamondPickaxe
                    && snap.diamondCount >= cfg.diamondPickaxeReserve
                    && snap.woodPlankEquivalent >= 2
                    && !ctx.isOnCooldown(Items.DIAMOND_PICKAXE)) {
                return Directive.craft(Items.DIAMOND_PICKAXE, 1, "craft diamond pickaxe from surplus diamonds");
            }
            if (snap.ironIngotCount >= 3
                    && snap.woodPlankEquivalent >= 2
                    && !ctx.isOnCooldown(Items.IRON_PICKAXE)) {
                return Directive.craft(Items.IRON_PICKAXE, 1, "craft iron pickaxe");
            }
            if (snap.woodPlankEquivalent < 2) {
                return needWood(ctx, "need sticks for iron pickaxe");
            }
            return Directive.of(ActionType.MINE_IRON, Phase.MINE_IRON, "mine visible iron ore for iron pickaxe");
        }

        // 10. Upgrade to Diamond Pickaxe once surplus diamonds reach reserve (6x durability & 2x deepslate speed)
        if (cfg.craftDiamondPickaxe
                && snap.bestPickaxeTier.harvestLevel() < ToolTier.DIAMOND.harvestLevel()
                && snap.diamondCount >= cfg.diamondPickaxeReserve
                && snap.woodPlankEquivalent >= 2
                && !ctx.isOnCooldown(Items.DIAMOND_PICKAXE)) {
            return Directive.craft(Items.DIAMOND_PICKAXE, 1, "upgrade to diamond pickaxe");
        }

        // 11. Survival gear upgrades from iron ingots (always reserving 3 iron for next pickaxe unless we have a spare)
        int ironReserveForPick = snap.healthyIronOrBetterPickaxes >= 2
                || snap.bestPickaxeTier.meets(ToolTier.DIAMOND) ? 0 : 3;

        if (cfg.craftShield && !snap.hasShield
                && snap.ironIngotCount >= 1
                && snap.woodPlankEquivalent >= 6
                && !ctx.isOnCooldown(Items.SHIELD)) {
            return Directive.craft(Items.SHIELD, 1, "craft shield for cave combat defense");
        }

        if (!snap.hasIronOrBetterWeapon
                && snap.ironIngotCount >= ironReserveForPick + 2
                && snap.woodPlankEquivalent >= 1
                && !ctx.isOnCooldown(Items.IRON_SWORD)) {
            return Directive.craft(Items.IRON_SWORD, 1, "upgrade to iron sword");
        }

        if (cfg.craftArmor && snap.nextMissingIronArmorPiece != null
                && !ctx.isOnCooldown(snap.nextMissingIronArmorPiece)) {
            int pieceCost = SurvivalInventorySnapshot.ironCostForArmorPiece(snap.nextMissingIronArmorPiece);
            if (snap.ironIngotCount >= ironReserveForPick + pieceCost) {
                return Directive.craft(snap.nextMissingIronArmorPiece, 1, "craft iron armor upgrade");
            }
        }

        // 12. Descend safely to diamond depth and continuously mine diamonds!
        if (ctx.playerY > cfg.diamondTargetY + 4) {
            return Directive.of(ActionType.DESCEND_TO_DIAMOND, Phase.DESCEND_TO_DIAMOND, "descending to diamond Y=" + cfg.diamondTargetY);
        }
        return Directive.of(ActionType.MINE_DIAMONDS, Phase.MINE_DIAMONDS, "continuous diamond branch mining");
    }

    private static Directive needWood(WorldContext ctx, String reason) {
        if (!ctx.onSurface && ctx.playerY < 45) {
            return Directive.of(ActionType.RETURN_TO_SURFACE, Phase.RETURN_TO_SURFACE, reason);
        }
        return Directive.of(ActionType.GATHER_WOOD, Phase.GATHER_WOOD, reason);
    }
}
