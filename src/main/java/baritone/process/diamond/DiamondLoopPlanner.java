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
        RETURN_TO_SURFACE,
        WAIT_FOR_DAWN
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
            int undergroundMinTorches,
            int minIronPickaxesBeforeDeep,
            int minArmorPiecesBeforeDeep
    ) {
        public Config(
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
            this(diamondTargetY, ironTargetY, craftDiamondPickaxe, diamondPickaxeReserve,
                    craftArmor, craftShield, autoDiscardJunk, surfaceTargetWoodPlanks,
                    undergroundMinWoodPlanks, surfaceTargetFoodNutrition, undergroundMinFoodNutrition,
                    surfaceMinTorches, undergroundMinTorches, 1, 0);
        }

        public static Config defaults() {
            return new Config(
                    -54,
                    16,
                    true,
                    3,
                    true,
                    true,
                    true,
                    68, // 17 logs worth of planks before descending (eliminates mid-run surface wood trips)
                    2,
                    36, // ~4.5 cooked steaks/porkchops (40+ nutrition) before descending
                    8,  // ascend to restock when below 8 nutrition (1 full steak)
                    24,
                    7,
                    1,
                    0
            );
        }
    }

    public record WorldContext(
            int playerY,
            boolean onSurface,
            boolean woodSearchExhausted,
            boolean foodSearchExhausted,
            Set<Item> craftCooldownItems,
            boolean isNightSurface,
            boolean activelyStarving,
            int foodLevel,
            boolean hardDifficulty
    ) {
        public WorldContext(
                int playerY,
                boolean onSurface,
                boolean woodSearchExhausted,
                boolean foodSearchExhausted,
                Set<Item> craftCooldownItems
        ) {
            this(playerY, onSurface, woodSearchExhausted, foodSearchExhausted, craftCooldownItems, false, false, 20, false);
        }

        public WorldContext(
                int playerY,
                boolean onSurface,
                boolean woodSearchExhausted,
                boolean foodSearchExhausted,
                Set<Item> craftCooldownItems,
                boolean isNightSurface
        ) {
            this(playerY, onSurface, woodSearchExhausted, foodSearchExhausted, craftCooldownItems, isNightSurface, false, 20, false);
        }

        public WorldContext(
                int playerY,
                boolean onSurface,
                boolean woodSearchExhausted,
                boolean foodSearchExhausted,
                Set<Item> craftCooldownItems,
                boolean isNightSurface,
                boolean activelyStarving
        ) {
            this(playerY, onSurface, woodSearchExhausted, foodSearchExhausted, craftCooldownItems,
                    isNightSurface, activelyStarving, activelyStarving ? 2 : 20, false);
        }

        public boolean isOnCooldown(Item item) {
            return item != null && craftCooldownItems != null && craftCooldownItems.contains(item);
        }

        public static WorldContext of(int playerY, boolean onSurface) {
            return new WorldContext(playerY, onSurface, false, false, Collections.emptySet(), false, false, 20, false);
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
                if (snap.plankCraftableEquivalent >= 4 && !ctx.isOnCooldown(Items.CRAFTING_TABLE)) {
                    return Directive.craft(Items.CRAFTING_TABLE, 1, "bootstrap crafting table");
                }
                return needWood(snap, ctx, "bootstrap logs for crafting table");
            }
            // Prefer crafting the highest-tier pickaxe we already hold materials for rather than
            // stepping down to wooden when an iron/stone pickaxe just wore below durability floor!
            if (cfg.craftDiamondPickaxe
                    && snap.diamondCount >= cfg.diamondPickaxeReserve
                    && snap.canSupplySticks(2)
                    && !ctx.isOnCooldown(Items.DIAMOND_PICKAXE)) {
                return Directive.craft(Items.DIAMOND_PICKAXE, 1, "craft diamond pickaxe replacement");
            }
            if (snap.ironIngotCount >= 3
                    && snap.canSupplySticks(2)
                    && !ctx.isOnCooldown(Items.IRON_PICKAXE)) {
                return Directive.craft(Items.IRON_PICKAXE, 1, "craft iron pickaxe replacement");
            }
            if (snap.cobbleEquivalent >= 3
                    && snap.canSupplySticks(2)
                    && !ctx.isOnCooldown(Items.STONE_PICKAXE)) {
                return Directive.craft(Items.STONE_PICKAXE, 1, "craft stone pickaxe replacement");
            }
            if (snap.plankCraftableEquivalent >= 3
                    && (snap.totalSticks >= 2 || snap.plankCraftableEquivalent >= 5)
                    && !ctx.isOnCooldown(Items.WOODEN_PICKAXE)) {
                return Directive.craft(Items.WOODEN_PICKAXE, 1, "bootstrap wooden pickaxe");
            }
            return needWood(snap, ctx, "bootstrap logs for wooden pickaxe");
        }

        // 2. Always keep a portable Crafting Table
        if (!snap.hasCraftingTable) {
            if (snap.plankCraftableEquivalent >= 4 && !ctx.isOnCooldown(Items.CRAFTING_TABLE)) {
                return Directive.craft(Items.CRAFTING_TABLE, 1, "craft portable crafting table");
            }
            return needWood(snap, ctx, "gather wood for crafting table");
        }

        // 3. Stone Pickaxe & Furnace bootstrap (before going deep or smelting)
        //    Also replace a worn Stone Pickaxe (<= 55 dur) proactively before it shatters at Y=16 and
        //    forces a 26-minute bare-handed climb!
        boolean needStonePickReplacement = !snap.hasHealthyIronOrBetterPickaxe()
                && (!snap.hasHealthyStoneOrBetterPickaxe()
                || (snap.bestPickaxeTier == ToolTier.STONE && snap.healthyStoneOnlyPickaxes <= 1
                && snap.bestPickaxeDurability <= 55
                && snap.cobbleEquivalent >= 3 && snap.canSupplySticks(2)));
        if (needStonePickReplacement) {
            if (cfg.craftDiamondPickaxe
                    && snap.diamondCount >= cfg.diamondPickaxeReserve
                    && snap.canSupplySticks(2)
                    && !ctx.isOnCooldown(Items.DIAMOND_PICKAXE)) {
                return Directive.craft(Items.DIAMOND_PICKAXE, 1, "craft diamond pickaxe");
            }
            if (snap.ironIngotCount >= 3
                    && snap.canSupplySticks(2)
                    && !ctx.isOnCooldown(Items.IRON_PICKAXE)) {
                return Directive.craft(Items.IRON_PICKAXE, 1, "craft iron pickaxe");
            }
            if (snap.cobbleEquivalent < 3) {
                return Directive.of(ActionType.GATHER_STONE, Phase.GATHER_STONE, "gather cobble for stone pickaxe");
            }
            if (!snap.canSupplySticks(2)) {
                // Never climb bare-handed out of a safe underground tunnel (Y <= 52) into pitch-black
                // Hard-Mode night while unarmored or shieldless (< 2 armor pieces) — shelter underground until dawn!
                if (!ctx.onSurface && ctx.playerY <= 52 && ctx.isNightSurface && !ctx.activelyStarving
                        && (snap.ironOrBetterArmorCount == 0 || (!snap.hasHealthyShield && snap.ironOrBetterArmorCount < 2))) {
                    return Directive.of(ActionType.WAIT_FOR_DAWN, Phase.MINE_IRON, "sheltering underground until dawn");
                }
                return needWood(ctx, "gather wood for stone pickaxe sticks");
            }
            if (!ctx.isOnCooldown(Items.STONE_PICKAXE)) {
                return Directive.craft(Items.STONE_PICKAXE, 1, "craft stone pickaxe");
            }
        }

        if (!snap.hasFurnace) {
            // Mine enough cobble in one quick pass for 2 parallel furnaces (16) + stone sword (2) + stone axe (3) = 21
            int neededCobble = (!snap.hasStoneOrBetterSword ? 2 : 0) + (!snap.hasStoneOrBetterAxe ? 3 : 0) + 16;
            if (snap.cobbleEquivalent < neededCobble) {
                return Directive.of(ActionType.GATHER_STONE, Phase.GATHER_STONE, "gather cobble for dual furnaces and stone gear");
            }
            if (!ctx.isOnCooldown(Items.FURNACE)) {
                // Craft BOTH parallel furnaces in a single table session instead of packing up and re-placing later!
                int craftFurnaces = snap.cobbleEquivalent >= 16 ? 2 : 1;
                return Directive.craft(Items.FURNACE, craftFurnaces, "craft dual portable furnaces");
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
            boolean urgentCook = !ctx.onSurface || ctx.foodSearchExhausted || enoughGatheredOnSurface || snap.primaryRawFoodCount >= 8;
            if (urgentCook && (snap.safeFoodNutrition < cfg.surfaceTargetFoodNutrition || snap.primaryRawFoodCount >= 4)) {
                int batch = Math.min(snap.primaryRawFoodCount, 16);
                if (snap.hasSmeltFuelFor(batch)) {
                    return smeltOrAddSecondFurnace(snap, ctx, snap.primaryRawFoodItem, batch, "cook gathered food");
                }
            }
        }

        // 5. Craft basic melee sword (never masked by Day-1 Stone Axe!) and stone axe on surface
        if (!snap.hasStoneOrBetterSword && snap.cobbleEquivalent >= 2 && snap.canSupplySticks(1)
                && !ctx.isOnCooldown(Items.STONE_SWORD)) {
            return Directive.craft(Items.STONE_SWORD, 1, "craft stone sword for self-defense");
        }
        if (ctx.onSurface && !snap.hasStoneOrBetterAxe && snap.woodPlankEquivalent < cfg.surfaceTargetWoodPlanks
                && snap.cobbleEquivalent >= 3 && snap.woodPlankEquivalent >= 6 && snap.canSupplySticks(2)
                && !ctx.isOnCooldown(Items.STONE_AXE)) {
            return Directive.craft(Items.STONE_AXE, 1, "craft stone axe for fast tree chopping");
        }

        // 5b. Craft ready pickaxe/armor upgrades from already-carried materials BEFORE deciding to climb
        //     all the way to the surface for low wood (never dig 110 blocks of deepslate with a worn pickaxe
        //     when you already have diamonds/iron + 2 sticks in your pocket!).
        int remainingArmorDiamonds = 0;
        for (Item missingPiece : snap.missingDiamondArmorPieces) {
            remainingArmorDiamonds += SurvivalInventorySnapshot.diamondCostForArmorPiece(missingPiece);
        }
        boolean canPreserveDeepIronPick = canPreserveLowIronPickForDeepDiamonds(
                ctx.playerY, cfg.diamondTargetY, snap.bestPickaxeTier, snap.bestPickaxeDurability);
        boolean preserveFinalDiamonds = snap.bestPickaxeTier.meets(ToolTier.DIAMOND)
                && remainingArmorDiamonds <= 10;
        if (!snap.hasHealthyIronOrBetterPickaxe()) {
            if (preserveFinalDiamonds) {
                if (snap.ironIngotCount >= 3
                        && snap.canSupplySticks(2)
                        && !ctx.isOnCooldown(Items.IRON_PICKAXE)) {
                    return Directive.craft(Items.IRON_PICKAXE, 1, "craft iron pickaxe to preserve final armor diamonds");
                }
                if (snap.rawIronCount > 0
                        && snap.ironIngotCount + snap.rawIronCount >= 3
                        && snap.canSupplySticks(2)
                        && !ctx.isOnCooldown(Items.RAW_IRON)
                        && snap.hasSmeltFuelFor(Math.min(snap.rawIronCount, 3))) {
                    int batch = Math.min(8, Math.max(3 - snap.ironIngotCount, snap.rawIronCount));
                    return smeltOrAddSecondFurnace(snap, ctx, Items.RAW_IRON, batch,
                            "smelt raw iron for replacement pickaxe to preserve final armor diamonds");
                }
            }
            if (cfg.craftDiamondPickaxe
                    && !(preserveFinalDiamonds && canPreserveDeepIronPick)
                    && snap.diamondCount >= cfg.diamondPickaxeReserve
                    && snap.canSupplySticks(2)
                    && !ctx.isOnCooldown(Items.DIAMOND_PICKAXE)) {
                return Directive.craft(Items.DIAMOND_PICKAXE, 1, "craft diamond pickaxe from surplus diamonds");
            }
            if (snap.ironIngotCount >= 3
                    && snap.canSupplySticks(2)
                    && !ctx.isOnCooldown(Items.IRON_PICKAXE)) {
                return Directive.craft(Items.IRON_PICKAXE, 1, "craft iron pickaxe");
            }
        }
        boolean needFreshDiamondPickEarly = !snap.hasHealthyDiamondPickaxe()
                && (!snap.bestPickaxeTier.meets(ToolTier.DIAMOND)
                || remainingArmorDiamonds > 10);
        if (cfg.craftDiamondPickaxe
                && needFreshDiamondPickEarly
                && snap.diamondCount >= cfg.diamondPickaxeReserve
                && snap.canSupplySticks(2)
                && !ctx.isOnCooldown(Items.DIAMOND_PICKAXE)) {
            return Directive.craft(Items.DIAMOND_PICKAXE, 1, "upgrade to diamond pickaxe");
        }
        int earlyMissingPicks = snap.hasHealthyDiamondPickaxe()
                ? 0
                : Math.max(0, Math.max(2, cfg.minIronPickaxesBeforeDeep) - snap.healthyIronOrBetterPickaxes);
        boolean earlyNeedBaselineArmor = cfg.craftArmor && snap.ironOrBetterArmorCount < cfg.minArmorPiecesBeforeDeep;
        int earlyIronReserveForPick = (earlyNeedBaselineArmor || !snap.canSupplySticks(2))
                ? (snap.hasHealthyIronOrBetterPickaxe() || !snap.canSupplySticks(2) ? 0 : 3)
                : earlyMissingPicks * 3;
        if (cfg.craftArmor && snap.nextMissingIronArmorPiece != null
                && !snap.hasDiamondOrBetterWeapon
                && (earlyNeedBaselineArmor || earlyMissingPicks == 0 || !snap.canSupplySticks(2))
                && snap.ironOrBetterArmorCount < Math.max(2, cfg.minArmorPiecesBeforeDeep)
                && !ctx.isOnCooldown(snap.nextMissingIronArmorPiece)) {
            int pieceCost = SurvivalInventorySnapshot.ironCostForArmorPiece(snap.nextMissingIronArmorPiece);
            if (snap.ironIngotCount >= earlyIronReserveForPick + pieceCost) {
                return Directive.craft(snap.nextMissingIronArmorPiece, 1, "craft iron armor upgrade");
            }
        }

        // 6. Wood & Food reserves (stock up on surface; return to surface when critically low underground)
        // EMERGENCY HARD-MODE STARVATION GUARD: on the surface with 0 safe food while actively starving
        // (food <= 2, or Hard Mode food <= 4), NEVER stand still smelting charcoal or chopping trees while
        // losing HP to starvation (exact h3 69:05-70:21 starvation death fix!). Cook any raw meat first or
        // immediately hunt food (bypassing stale foodSearchExhausted!).
        if (shouldEmergencySurfaceFoodOverride(
                ctx.onSurface, ctx.activelyStarving, ctx.hardDifficulty, ctx.foodLevel,
                snap.safeFoodNutrition, ctx.isNightSurface, snap.ironOrBetterArmorCount, snap.hasHealthyShield)) {
            if (snap.primaryRawFoodItem != null && snap.primaryRawFoodCount > 0
                    && !ctx.isOnCooldown(snap.primaryRawFoodItem)
                    && snap.hasSmeltFuelFor(1)) {
                return smeltOrAddSecondFurnace(
                        snap, ctx, snap.primaryRawFoodItem, Math.min(4, snap.primaryRawFoodCount),
                        "emergency cook food while starving");
            }
            return Directive.of(ActionType.GATHER_FOOD, Phase.GATHER_FOOD, "emergency starvation food search");
        }
        // Once holding a healthy Diamond Pickaxe (> 24 dur) + torches + Diamond Sword, diamond armor
        // requires ZERO wood — never climb 120 blocks back to the surface at dur=80 with 15 torches
        // in your pocket just because wood == 1p!
        boolean hasHealthyDiamondPick = snap.hasHealthyDiamondPickaxe();
        // When already armed with a Diamond Pickaxe (plus healthy Iron/Diamond mining pick) + Diamond Sword
        // + 3/4 Diamond Armor + food + torches, crafting the final armor piece requires ZERO wood — stay
        // underground rather than climbing 120 blocks just for planks. However, NEVER mine blind with < 2
        // torches (light=0 blinds VisibleVeinMiner and disables poke-hole mining!).
        boolean finishingFinalDiamondPiece = snap.bestPickaxeTier.meets(ToolTier.DIAMOND)
                && snap.hasHealthyIronOrBetterPickaxe()
                && snap.hasDiamondOrBetterWeapon
                && snap.missingDiamondArmorPieces.size() <= 1
                && snap.safeFoodNutrition >= 12
                && snap.torchCount >= 2;
        int effectiveUndergroundMinWood;
        if (finishingFinalDiamondPiece || (hasHealthyDiamondPick && snap.hasDiamondOrBetterWeapon && snap.torchCount >= 4)) {
            effectiveUndergroundMinWood = 0;
        } else if ((hasHealthyDiamondPick && snap.canSupplySticks(1) && snap.torchCount >= 4)
                || (snap.canSupplySticks(2) && snap.torchCount >= 4)) {
            effectiveUndergroundMinWood = 1;
        } else {
            effectiveUndergroundMinWood = cfg.undergroundMinWoodPlanks;
        }
        boolean unsafeMidnightWoodClimb = !ctx.onSurface && ctx.isNightSurface
                && snap.hasHealthyStoneOrBetterPickaxe()
                && (snap.ironOrBetterArmorCount == 0
                        || (snap.ironOrBetterArmorCount < 3 && snap.torchCount >= 4));
        if (!ctx.onSurface && !unsafeMidnightWoodClimb && !ctx.woodSearchExhausted
                && snap.woodPlankEquivalent < effectiveUndergroundMinWood) {
            return Directive.of(ActionType.RETURN_TO_SURFACE, Phase.RETURN_TO_SURFACE, "low wood underground");
        }
        // Once torches/coal are covered, carry ample planks underground so we NEVER have to burn 13 minutes
        // and half a Diamond Pickaxe climbing back to the surface for wood or charcoal mid-run!
        // However, if night has fallen on the surface while lightly armored (< 3 armor pieces), descend
        // once compact supplies (48-56p wood + 24 food + torches) are secured instead of roaming dark
        // midnight plains/deserts for 128p bonus logs!
        boolean lightArmorNightSurface = ctx.onSurface && ctx.isNightSurface
                && snap.ironOrBetterArmorCount < 3;
        // Completely unarmored (0 armor pieces!) at night on the surface: even if carrying a Shield or 0 planks,
        // Hard-Mode Parched + Camel-Husk packs 2-shot 0-armor players from two angles in 1 second!
        // Once Stone Pick + Crafting Table + Furnace are in hand, IMMEDIATELY descend underground to mine
        // Coal + Iron Armor (which needs 0 wood!) in safety instead of wandering pitch-black deserts!
        boolean unarmoredNightSurface = ctx.onSurface && ctx.isNightSurface
                && snap.ironOrBetterArmorCount == 0
                && snap.hasHealthyStoneOrBetterPickaxe() && snap.hasCraftingTable && snap.hasFurnace;
        boolean lateDiamondSurfaceRestock = ctx.onSurface
                && snap.hasDiamondOrBetterWeapon
                && snap.missingDiamondArmorPieces.size() <= 2;
        boolean torchesCovered = snap.torchCount >= (lateDiamondSurfaceRestock ? 20 : cfg.surfaceMinTorches)
                || snap.coalAndCharcoalCount >= (lateDiamondSurfaceRestock ? 5 : 6);
        int effectiveSurfaceWoodTarget = torchesCovered
                ? Math.max(0, cfg.surfaceTargetWoodPlanks - 12)
                : cfg.surfaceTargetWoodPlanks;
        if (lateDiamondSurfaceRestock) {
            effectiveSurfaceWoodTarget = Math.min(effectiveSurfaceWoodTarget, torchesCovered ? 28 : 48);
        } else if (unarmoredNightSurface) {
            effectiveSurfaceWoodTarget = 0;
        } else if (lightArmorNightSurface) {
            int nightWoodCap = (ctx.hardDifficulty && ctx.foodLevel <= 6)
                    ? (torchesCovered ? 20 : 32)
                    : (torchesCovered ? 48 : 56);
            effectiveSurfaceWoodTarget = Math.min(effectiveSurfaceWoodTarget, nightWoodCap);
        }
        if (ctx.onSurface && !ctx.woodSearchExhausted && snap.woodPlankEquivalent < effectiveSurfaceWoodTarget) {
            return Directive.of(ActionType.GATHER_WOOD, Phase.GATHER_WOOD, "stocking surface wood reserve");
        }

        // Never climb back up from underground in pitch darkness when we ALREADY carry coal + sticks!
        if (!ctx.onSurface && snap.torchCount < 4
                && snap.coalAndCharcoalCount >= 1 && snap.canSupplySticks(1)
                && !ctx.isOnCooldown(Items.TORCH)) {
            int maxSticksAvailable = snap.totalSticks + (snap.plankCraftableEquivalent / 2) * 4;
            int craftableCoal = Math.min(snap.coalAndCharcoalCount, Math.max(1, maxSticksAvailable));
            int craftCount = Math.min(40, Math.max(4, craftableCoal * 4));
            return Directive.craft(Items.TORCH, craftCount, "craft torches from carried coal before climbing");
        }

        boolean deepDiamondFinishPush = !ctx.onSurface
                && ctx.playerY <= cfg.diamondTargetY + 24
                && snap.bestPickaxeTier.meets(ToolTier.DIAMOND)
                && snap.hasDiamondOrBetterWeapon;
        int effectiveUndergroundMinFood = deepDiamondFinishPush
                ? Math.min(cfg.undergroundMinFoodNutrition, 4)
                : cfg.undergroundMinFoodNutrition;
        // Only bypass foodSearchExhausted when the player is ACTUALLY starving (food <= 2),
        // NEVER merely because safeFoodNutrition == 0 after exhausting a barren desert at midnight!
        // Also NEVER climb up out of a safe underground mine into pitch-black night (isNightSurface=true
        // when dark outside) while UNARMORED or SHIELDLESS — stay underground mining iron for Shield +
        // Iron Chestplate until Dawn arrives! Once carrying Iron Chestplate + Shield, finish food climbs!
        boolean bypassFoodExhaustion = ctx.activelyStarving && !ctx.isNightSurface;
        boolean unsafeMidnightClimb = ctx.isNightSurface
                && (snap.ironOrBetterArmorCount < 1
                        || !snap.hasHealthyShield
                        || (ctx.hardDifficulty && !ctx.activelyStarving
                                && (snap.ironOrBetterArmorCount < 2 || ctx.foodLevel <= 6)));
        // If already mining at Y=0..28 missing baseline Iron Chestplate or Shield with ample
        // torches/wood and NOT starving, finish securing Iron Chestplate + Shield first instead of
        // aborting MINE_IRON at dawn to climb unshielded into a barren Desert!
        boolean finishUnarmoredIronFirst = !ctx.onSurface && !ctx.activelyStarving
                && ctx.playerY >= 0 && ctx.playerY <= 28
                && cfg.craftArmor && cfg.minArmorPiecesBeforeDeep >= 1
                && (snap.ironOrBetterArmorCount == 0 || !snap.hasHealthyShield)
                && snap.woodPlankEquivalent >= 16 && snap.torchCount >= 8;
        boolean canContinueDeepDiamondMining = hasHealthyDiamondPick
                || snap.hasHealthyIronOrBetterPickaxe()
                || canPreserveDeepIronPick;
        boolean suppressSuicidalDeepFoodClimb = shouldSuppressSuicidalDeepFoodClimb(
                ctx.hardDifficulty,
                ctx.onSurface,
                ctx.playerY,
                cfg.diamondTargetY,
                ctx.foodLevel,
                snap.safeFoodNutrition,
                snap.totalRawFoodCookedNutrition,
                canContinueDeepDiamondMining,
                snap.torchCount
        ) || shouldSuppressLateDeepFoodClimb(
                ctx.hardDifficulty,
                ctx.onSurface,
                ctx.playerY,
                cfg.diamondTargetY,
                ctx.isNightSurface,
                ctx.foodLevel,
                canContinueDeepDiamondMining,
                snap.hasDiamondOrBetterWeapon,
                snap.missingDiamondArmorPieces.size(),
                snap.torchCount,
                snap.woodPlankEquivalent
        );
        if (!ctx.onSurface && !unsafeMidnightClimb && !finishUnarmoredIronFirst && !suppressSuicidalDeepFoodClimb
                && (!ctx.foodSearchExhausted || bypassFoodExhaustion)
                && snap.safeFoodNutrition < effectiveUndergroundMinFood
                && (snap.primaryRawFoodCount == 0 || !snap.hasSmeltFuelFor(1))) {
            return Directive.of(ActionType.RETURN_TO_SURFACE, Phase.RETURN_TO_SURFACE, "low food underground");
        }
        int effectiveSurfaceFoodTarget = resolveEffectiveSurfaceFoodTarget(
                cfg.surfaceTargetFoodNutrition,
                lateDiamondSurfaceRestock,
                unarmoredNightSurface,
                lightArmorNightSurface,
                ctx.isNightSurface,
                ctx.hardDifficulty,
                ctx.foodLevel
        );
        if (ctx.onSurface && !ctx.foodSearchExhausted
                && (snap.safeFoodNutrition + snap.totalRawFoodCookedNutrition) < effectiveSurfaceFoodTarget) {
            return Directive.of(ActionType.GATHER_FOOD, Phase.GATHER_FOOD, "stocking surface food reserve");
        }
        if (ctx.onSurface && snap.primaryRawFoodItem != null && snap.primaryRawFoodCount > 0
                && !ctx.isOnCooldown(snap.primaryRawFoodItem) && snap.hasSmeltFuelFor(Math.min(snap.primaryRawFoodCount, 16))) {
            return smeltOrAddSecondFurnace(snap, ctx, snap.primaryRawFoodItem, Math.min(snap.primaryRawFoodCount, 16), "cook remaining raw food");
        }

        // 7. Torches & Charcoal (mandatory for #human light visibility and preventing mob spawns!)
        //    On a dark surface night with light armor, 16 torches is plenty — NEVER pause in a
        //    dark desert with 22 torches to smelt 2 extra charcoal while Zombies/Husks close in!
        int minTorches = ctx.onSurface
                ? (unarmoredNightSurface
                        ? 0
                        : (lightArmorNightSurface
                                ? Math.min(cfg.surfaceMinTorches, 16)
                                : (lateDiamondSurfaceRestock ? Math.min(cfg.surfaceMinTorches, 20) : cfg.surfaceMinTorches)))
                : cfg.undergroundMinTorches;
        if (snap.torchCount < minTorches && !ctx.isOnCooldown(Items.TORCH)) {
            int minCoalNeeded = ctx.onSurface ? 2 : 1;
            if (snap.coalAndCharcoalCount >= minCoalNeeded && snap.canSupplySticks(1)) {
                // Reserve 1 coal/charcoal per 8 raw iron waiting to smelt so we don't burn precious wood planks!
                int reserveForIron = snap.rawIronCount > 0
                        ? Math.min(Math.max(0, snap.coalAndCharcoalCount - minCoalNeeded), (snap.rawIronCount + 7) / 8)
                        : 0;
                int usableForTorches = Math.max(minCoalNeeded, snap.coalAndCharcoalCount - reserveForIron);
                int craftCount = computeSafeTorchCraftCount(
                        ctx.onSurface,
                        hasHealthyDiamondPick,
                        snap.torchCount,
                        usableForTorches,
                        snap.totalSticks,
                        snap.plankCraftableEquivalent
                );
                if (craftCount > 0) {
                    return Directive.craft(Items.TORCH, craftCount, "craft torches for underground lighting");
                }
            }
            boolean pitchDarkUnderground = !ctx.onSurface && snap.torchCount == 0 && snap.coalAndCharcoalCount == 0;
            boolean lateDiamondToolsReady = !ctx.onSurface && hasHealthyDiamondPick && snap.hasDiamondOrBetterWeapon;
            int minLogsForCharcoal = ctx.onSurface
                    ? (lateDiamondSurfaceRestock ? 4 : 6)
                    : (pitchDarkUnderground ? 1 : (lateDiamondToolsReady ? 2 : 4));
            int minFuelForCharcoal = ctx.onSurface
                    ? (lateDiamondSurfaceRestock ? 2 : 4)
                    : (pitchDarkUnderground || lateDiamondToolsReady ? 1 : 2);
            if (snap.burnableLogs >= minLogsForCharcoal && !ctx.isOnCooldown(Items.CHARCOAL)
                    && snap.hasSmeltFuelFor(minFuelForCharcoal)) {
                int torchShortfall = Math.max(4, minTorches - snap.torchCount);
                // Batch charcoal in 12-item (6 per furnace = exact 4 planks per furnace = 0 wasted fuel ticks)
                // batches on surface and underground so we carry 48 torches per stop instead of stopping twice
                // as often to place/reclaim furnaces for 24-torch micro-batches!
                int maxBatch = ctx.onSurface
                        ? (lateDiamondSurfaceRestock
                                ? Math.max(2, (torchShortfall + 3) / 4)
                                : (snap.torchCount >= 16 ? Math.max(2, (torchShortfall + 3) / 4) : 12))
                        : (pitchDarkUnderground ? 2 : 12);
                // Keep >= 3 reserve logs (12 planks) during early/mid mining so smelting never drains wood
                // to 0-1p; when pitch-dark underground (0 torches, 0 coal), allow smelting down to 0 reserve
                // logs (computeSafeCharcoalBatch still guarantees >= 2 planks or >= 4 sticks remain for torches
                // + emergency tools!) so unarmored night descents NEVER mine blind for 8 minutes at Y=16!
                int keepReserveLogs = pitchDarkUnderground
                        ? 0
                        : ((lateDiamondToolsReady || lateDiamondSurfaceRestock) ? 1 : 3);
                // When we do NOT yet own a Shield, reserve >= 14 planks AFTER charcoal fuel and torch sticks
                // (Shield 6p + initial Iron smelt fuel 4p + Iron Pickaxe / sticks 4p) so early charcoal
                // batching NEVER drains wood to 5p and strands us shieldless at Y=16!
                int shieldReservePlanks = (!snap.hasHealthyShield && cfg.craftShield && !pitchDarkUnderground) ? 14 : 0;
                int charcoalBatch = computeSafeCharcoalBatch(
                        snap.burnableLogs, snap.totalPlanks, snap.totalSticks, maxBatch, keepReserveLogs, shieldReservePlanks);
                if (charcoalBatch > 0) {
                    return smeltOrAddSecondFurnace(snap, ctx, Items.CHARCOAL, charcoalBatch, "smelt logs into charcoal for torches");
                }
            }
            int remainingFinalDiamonds = snap.missingDiamondArmorPieces.size() == 1
                    ? Math.max(0, SurvivalInventorySnapshot.diamondCostForArmorPiece(snap.missingDiamondArmorPieces.get(0)) - snap.diamondCount)
                    : Integer.MAX_VALUE;
            int minTorchesToStay = (hasHealthyDiamondPick && snap.hasDiamondOrBetterWeapon && remainingFinalDiamonds <= 3) ? 1 : 2;
            // Never yo-yo back out into a pitch-black midnight desert with 0 armor just because
            // torchCount == 0 when we already have a Stone Pick to safely mine underground Coal & Iron!
            boolean unsafeMidnightTorchClimb = ctx.isNightSurface
                    && snap.ironOrBetterArmorCount == 0
                    && snap.hasHealthyStoneOrBetterPickaxe();
            if (!ctx.onSurface && !unsafeMidnightTorchClimb && !ctx.woodSearchExhausted
                    && snap.torchCount < minTorchesToStay) {
                return Directive.of(ActionType.RETURN_TO_SURFACE, Phase.RETURN_TO_SURFACE, "out of torches and wood");
            }
            if (ctx.onSurface && !ctx.woodSearchExhausted && !unarmoredNightSurface
                    && snap.burnableLogs < (lateDiamondSurfaceRestock ? 5 : 8)) {
                return Directive.of(ActionType.GATHER_WOOD, Phase.GATHER_WOOD, "gather logs for charcoal torches");
            }
        }

        // 8. Smelt raw iron when needed for pickaxe/shield/iron chestplate (never waste deep-cave time smelting secondary iron armor!)
        //    At Y >= 0 require BOTH enough pickaxes AND minIronDurBeforeDeep (so we never depart Y=16 with
        //    a worn 70-dur Pick #1 + 250-dur Pick #2 only for Pick #1 to shatter at Y=-11 and force an
        //    18-minute climb back up to Y=16!). Once descending through deepslate (Y < 0) with >= 2 healthy
        //    Iron Pickaxes, NEVER abort the descent just because total durability dipped slightly!
        int requiredPicksForElevation = ctx.playerY < 0
                ? Math.min(2, cfg.minIronPickaxesBeforeDeep)
                : cfg.minIronPickaxesBeforeDeep;
        int minIronDurBeforeDeep = Math.max(0, requiredPicksForElevation - 1) * 230 + 160;
        // Enforce the full 390+ durability gate at iron-mining elevation (Y >= 14). Once already
        // committed below Y=14 descending toward deepslate with >= requiredPicksForElevation healthy
        // Iron Pickaxes and >= 260 total durability, NEVER turn around at Y=10 and climb back up to
        // Y=16 for an 8-minute 3rd iron pickaxe hunt just because staircasing cost 20 stone durability!
        boolean needSpareIronPick = ctx.playerY >= 14
                ? (snap.healthyIronOrBetterPickaxes < requiredPicksForElevation
                    || snap.totalIronOrBetterPickaxeDurability < minIronDurBeforeDeep)
                : (ctx.playerY >= 0
                    ? (snap.healthyIronOrBetterPickaxes < requiredPicksForElevation
                        || snap.totalIronOrBetterPickaxeDurability < Math.min(minIronDurBeforeDeep, 260))
                    : (snap.healthyIronOrBetterPickaxes < requiredPicksForElevation
                        && snap.totalIronOrBetterPickaxeDurability < minIronDurBeforeDeep));
        boolean aboveDiamondBand = ctx.playerY > cfg.diamondTargetY + 30;
        boolean stillPreparingIronBaseline = !snap.hasHealthyDiamondPickaxe()
                && aboveDiamondBand
                && (needSpareIronPick
                || (ctx.playerY >= 0 && cfg.craftArmor && snap.ironOrBetterArmorCount < cfg.minArmorPiecesBeforeDeep)
                || (cfg.craftShield && !snap.hasHealthyShield));
        if (snap.rawIronCount > 0 && !ctx.isOnCooldown(Items.RAW_IRON) && !ctx.isOnCooldown(Items.IRON_INGOT)) {
            boolean lowDeepPickIron = !snap.hasHealthyDiamondPickaxe()
                    && snap.totalIronOrBetterPickaxeDurability <= 60
                    && snap.canSupplySticks(2);
            boolean needPickaxeIron = (!snap.hasHealthyIronOrBetterPickaxe() || lowDeepPickIron)
                    && (snap.ironIngotCount + snap.rawIronCount >= 3);
            boolean needShieldIron = cfg.craftShield && !snap.hasHealthyShield && snap.hasHealthyIronOrBetterPickaxe() && snap.ironIngotCount < 1;
            boolean needPrepBatch = stillPreparingIronBaseline && snap.rawIronCount >= 8;
            boolean needChestplateBatch = cfg.craftArmor
                    && snap.ironOrBetterArmorCount < Math.max(1, cfg.minArmorPiecesBeforeDeep)
                    && !snap.hasFullDiamondArmor
                    && (snap.ironIngotCount + snap.rawIronCount >= (snap.nextMissingIronArmorPiece != null
                    ? SurvivalInventorySnapshot.ironCostForArmorPiece(snap.nextMissingIronArmorPiece) : 8));
            boolean deepAtDiamonds = ctx.playerY <= cfg.diamondTargetY + 24;
            boolean overflowRaw = !deepAtDiamonds && snap.rawIronCount >= 8 && snap.ironOrBetterArmorCount < 1 && !snap.hasFullDiamondArmor;
            if (needPickaxeIron || needShieldIron || needPrepBatch || needChestplateBatch || overflowRaw) {
                int batch = Math.min(snap.rawIronCount, 16);
                if (snap.hasSmeltFuelFor(batch)) {
                    return smeltOrAddSecondFurnace(snap, ctx, Items.RAW_IRON, batch, "smelt raw iron into ingots");
                }
                if (snap.burnableLogs >= 4 && !ctx.isOnCooldown(Items.CHARCOAL) && snap.hasSmeltFuelFor(2)) {
                    return Directive.smelt(Items.CHARCOAL, 2, "smelt charcoal for iron smelting fuel");
                }
            }
        }

        // 9. Iron or Diamond Pickaxe guarantee (required to harvest diamond ore!)
        if (!snap.hasHealthyIronOrBetterPickaxe()) {
            if (cfg.craftDiamondPickaxe
                    && !(preserveFinalDiamonds && canPreserveDeepIronPick)
                    && snap.diamondCount >= cfg.diamondPickaxeReserve
                    && snap.canSupplySticks(2)
                    && !ctx.isOnCooldown(Items.DIAMOND_PICKAXE)) {
                return Directive.craft(Items.DIAMOND_PICKAXE, 1, "craft diamond pickaxe from surplus diamonds");
            }
            if (snap.ironIngotCount >= 3
                    && snap.canSupplySticks(2)
                    && !ctx.isOnCooldown(Items.IRON_PICKAXE)) {
                return Directive.craft(Items.IRON_PICKAXE, 1, "craft iron pickaxe");
            }
            if (canPreserveDeepIronPick) {
                if (snap.healthyStoneOnlyPickaxes == 0
                        && snap.cobbleEquivalent >= 3
                        && snap.canSupplySticks(2)
                        && !ctx.isOnCooldown(Items.STONE_PICKAXE)) {
                    return Directive.craft(Items.STONE_PICKAXE, 1,
                            "craft stone pickaxe for deepslate while saving low iron/diamond pick for diamonds");
                }
            } else {
                if (shouldHoldShallowNightShelter(snap, ctx)) {
                    return Directive.of(ActionType.WAIT_FOR_DAWN, Phase.MINE_IRON, "sheltering shallow underground until dawn");
                }
                boolean shelterNightMineIron = ctx.isNightSurface
                        && snap.ironOrBetterArmorCount == 0
                        && snap.hasHealthyStoneOrBetterPickaxe();
                if (!snap.canSupplySticks(2) && !shelterNightMineIron) {
                    return needWood(ctx, "need sticks for iron pickaxe");
                }
                return Directive.of(ActionType.MINE_IRON, Phase.MINE_IRON, "mine visible iron ore for iron pickaxe");
            }
        } else if (canPreserveDeepIronPick
                && (!snap.hasHealthyDiamondPickaxe() || preserveFinalDiamonds || snap.diamondCount < cfg.diamondPickaxeReserve)
                && snap.healthyIronOrBetterPickaxes <= 1
                && snap.totalIronOrBetterPickaxeDurability <= 35
                && snap.healthyStoneOnlyPickaxes == 0
                && snap.cobbleEquivalent >= 3
                && snap.canSupplySticks(2)
                && !ctx.isOnCooldown(Items.STONE_PICKAXE)) {
            return Directive.craft(Items.STONE_PICKAXE, 1,
                    "craft stone pickaxe early to preserve last iron/diamond pickaxe (<=35 dur) for diamond ore");
        }

        // 10. Upgrade to full Diamond Gear: Diamond Pickaxe -> Diamond Sword -> Full Diamond Armor!
        //     If our previous Diamond Pickaxe was preserved at <= 20 durability by itemSaver and we still
        //     need >= 2 Diamond Armor pieces, craft a fresh 1,561-durability Diamond Pickaxe first so we
        //     keep fast deepslate mining speed instead of burning through Iron Pickaxes!
        boolean needFreshDiamondPick = !snap.hasHealthyDiamondPickaxe()
                && (!snap.bestPickaxeTier.meets(ToolTier.DIAMOND)
                || remainingArmorDiamonds > 10);
        if (cfg.craftDiamondPickaxe
                && needFreshDiamondPick
                && snap.diamondCount >= cfg.diamondPickaxeReserve
                && snap.canSupplySticks(2)
                && !ctx.isOnCooldown(Items.DIAMOND_PICKAXE)) {
            return Directive.craft(Items.DIAMOND_PICKAXE, 1, "upgrade to diamond pickaxe");
        }
        if (snap.bestPickaxeTier.meets(ToolTier.DIAMOND)) {
            if (!snap.hasDiamondOrBetterWeapon
                    && snap.diamondCount >= 2
                    && snap.canSupplySticks(1)
                    && !ctx.isOnCooldown(Items.DIAMOND_SWORD)) {
                return Directive.craft(Items.DIAMOND_SWORD, 1, "upgrade to diamond sword");
            }
            if (cfg.craftArmor && !snap.missingDiamondArmorPieces.isEmpty()) {
                // Craft the highest-protection missing diamond armor piece we can immediately afford
                // (Chestplate 8 -> Leggings 7 -> Helmet 5 -> Boots 4), so we never walk around unarmored
                // carrying 4-7 loose diamonds while waiting for an 8th!
                for (Item piece : snap.missingDiamondArmorPieces) {
                    if (ctx.isOnCooldown(piece)) {
                        continue;
                    }
                    int pieceCost = SurvivalInventorySnapshot.diamondCostForArmorPiece(piece);
                    if (snap.diamondCount >= pieceCost) {
                        return Directive.craft(piece, 1, "craft diamond armor upgrade");
                    }
                }
            }
        }

        // 11. Survival gear upgrades from iron ingots
        boolean needBaselineArmor = cfg.craftArmor
                && snap.ironOrBetterArmorCount < cfg.minArmorPiecesBeforeDeep
                && snap.nextMissingIronArmorPiece != null;

        if (cfg.craftShield && !snap.hasHealthyShield
                && snap.ironIngotCount >= 1
                && snap.plankCraftableEquivalent >= 6
                && !ctx.isOnCooldown(Items.SHIELD)) {
            return Directive.craft(Items.SHIELD, 1, "craft shield for cave combat defense");
        }

        // Lock in our required baseline Iron Chestplate FIRST whenever we already carry a healthy iron pickaxe
        // (>= 100 dur): spending every 3-iron batch on spare pickaxes first creates a hoarding loop where we
        // burn 18+ iron on Pickaxes #2-#6 and never accumulate 8 ingots for the chestplate!
        if (needBaselineArmor && snap.hasHealthyIronOrBetterPickaxe()
                && !ctx.isOnCooldown(snap.nextMissingIronArmorPiece)) {
            int pieceCost = SurvivalInventorySnapshot.ironCostForArmorPiece(snap.nextMissingIronArmorPiece);
            if (snap.ironIngotCount >= pieceCost) {
                return Directive.craft(snap.nextMissingIronArmorPiece, 1, "craft baseline iron armor before spare pickaxes");
            }
        }

        boolean holdIronForBaselineArmor = needBaselineArmor && snap.totalIronOrBetterPickaxeDurability >= 100;

        int missingBaselinePicks = snap.hasHealthyDiamondPickaxe()
                ? 0
                : Math.max(0, Math.max(2, cfg.minIronPickaxesBeforeDeep) - snap.healthyIronOrBetterPickaxes);
        int ironReserveForPick = missingBaselinePicks * 3;

        // Before spending surplus iron on secondary armor/sword above diamond depth, secure our spare deep-mining iron pickaxes
        if (!snap.hasHealthyDiamondPickaxe() && aboveDiamondBand && needSpareIronPick
                && !holdIronForBaselineArmor
                && snap.ironIngotCount >= 3 && snap.canSupplySticks(2)
                && !ctx.isOnCooldown(Items.IRON_PICKAXE)) {
            return Directive.craft(Items.IRON_PICKAXE, 1, "craft spare iron pickaxe before diamond descent");
        }

        if (cfg.craftArmor && snap.nextMissingIronArmorPiece != null
                && !snap.hasDiamondOrBetterWeapon
                && (earlyNeedBaselineArmor || earlyMissingPicks == 0 || !snap.canSupplySticks(2))
                && snap.ironOrBetterArmorCount < Math.max(2, cfg.minArmorPiecesBeforeDeep)
                && !ctx.isOnCooldown(snap.nextMissingIronArmorPiece)) {
            int pieceCost = SurvivalInventorySnapshot.ironCostForArmorPiece(snap.nextMissingIronArmorPiece);
            if (snap.ironIngotCount >= ironReserveForPick + pieceCost) {
                return Directive.craft(snap.nextMissingIronArmorPiece, 1, "craft iron armor upgrade");
            }
        }

        boolean baselineArmorReady = !cfg.craftArmor || snap.ironOrBetterArmorCount >= cfg.minArmorPiecesBeforeDeep;
        if (baselineArmorReady && !snap.hasIronOrBetterWeapon
                && snap.ironIngotCount >= ironReserveForPick + 2
                && snap.canSupplySticks(1)
                && !ctx.isOnCooldown(Items.IRON_SWORD)) {
            return Directive.craft(Items.IRON_SWORD, 1, "upgrade to iron sword");
        }

        // 11b. Before descending into deep deepslate caves (while above the diamond band Y > targetY + 24),
        //      craft baseline armor (at Y >= 0) + spare iron pickaxes so we NEVER dive back down from Y=-21
        //      with only 1 single Iron Pickaxe just to burn half of it descending and climb right back up!
        //      NEVER climb back up out of the diamond band (Y <= targetY + 24) when we hold a healthy iron pickaxe!
        if (!snap.hasHealthyDiamondPickaxe() && aboveDiamondBand) {
            boolean needStonePickForIronMining = ctx.playerY >= 0
                    && snap.hasHealthyIronOrBetterPickaxe()
                    && snap.healthyStoneOrBetterPickaxes <= snap.healthyIronOrBetterPickaxes
                    && snap.cobbleEquivalent >= 3
                    && snap.canSupplySticks(2)
                    && !ctx.isOnCooldown(Items.STONE_PICKAXE);
            if (ctx.playerY >= 0 && needBaselineArmor) {
                int pieceCost = SurvivalInventorySnapshot.ironCostForArmorPiece(snap.nextMissingIronArmorPiece);
                if (snap.rawIronCount > 0 && snap.ironIngotCount + snap.rawIronCount >= pieceCost
                        && !ctx.isOnCooldown(Items.RAW_IRON) && snap.hasSmeltFuelFor(Math.min(snap.rawIronCount, 16))) {
                    return smeltOrAddSecondFurnace(snap, ctx, Items.RAW_IRON, Math.min(snap.rawIronCount, 16), "smelt iron for cave armor");
                }
                if (needStonePickForIronMining) {
                    return Directive.craft(Items.STONE_PICKAXE, 1, "craft free stone pickaxe to conserve iron picks at Y=16");
                }
                return Directive.of(ActionType.MINE_IRON, Phase.MINE_IRON, "mine iron for cave armor before deep descent");
            }
            if (needSpareIronPick) {
                if (snap.ironIngotCount >= 3 && snap.canSupplySticks(2) && !ctx.isOnCooldown(Items.IRON_PICKAXE)) {
                    return Directive.craft(Items.IRON_PICKAXE, 1, "craft spare iron pickaxe before diamond descent");
                }
                if (snap.rawIronCount > 0 && snap.ironIngotCount + snap.rawIronCount >= 3
                        && !ctx.isOnCooldown(Items.RAW_IRON) && snap.hasSmeltFuelFor(Math.min(snap.rawIronCount, 16))) {
                    return smeltOrAddSecondFurnace(snap, ctx, Items.RAW_IRON, Math.min(snap.rawIronCount, 16), "smelt iron for spare pickaxe");
                }
                if (needStonePickForIronMining) {
                    return Directive.craft(Items.STONE_PICKAXE, 1, "craft free stone pickaxe to conserve iron picks at Y=16");
                }
                return Directive.of(ActionType.MINE_IRON, Phase.MINE_IRON, "mine iron for spare pickaxe before deep descent");
            }
            // Only restock 16 torches for deepslate AFTER iron baseline (armor + spare picks) is secured,
            // and NEVER during night or wood-search exhaustion (prevents 2-block tunnel-mouth yo-yo with
            // unarmoredNightSurface / woodSearchExhausted — exact h3 51:10-56:25 starvation loop!).
            if (ctx.playerY >= 0 && !ctx.onSurface && !ctx.isNightSurface && !ctx.woodSearchExhausted
                    && snap.torchCount < 16 && snap.burnableLogs < 4 && snap.coalAndCharcoalCount < 4) {
                return Directive.of(ActionType.RETURN_TO_SURFACE, Phase.RETURN_TO_SURFACE,
                        "restock surface wood/torches before descending to deepslate");
            }
        }

        // 12. Descend safely to diamond depth and continuously mine diamonds!
        if (ctx.playerY > cfg.diamondTargetY + 4) {
            // If descending through stone (Y >= 4) without a healthy Diamond Pickaxe (or with a worn
            // <= 250 dur Diamond Pickaxe) and no healthy Stone Pickaxe, craft 1 free Stone Pickaxe so
            // stone staircasing burns 0 Iron/Diamond Pickaxe durability before we even reach deepslate!
            if (ctx.playerY >= 4
                    && (!snap.hasHealthyDiamondPickaxe() || snap.bestPickaxeDurability <= 250)
                    && snap.healthyStoneOrBetterPickaxes <= snap.healthyIronOrBetterPickaxes
                    && snap.cobbleEquivalent >= 3 && snap.canSupplySticks(2)
                    && !ctx.isOnCooldown(Items.STONE_PICKAXE)) {
                return Directive.craft(Items.STONE_PICKAXE, 1, "craft free stone pickaxe to conserve iron/diamond pickaxe on stone descent");
            }
            return Directive.of(ActionType.DESCEND_TO_DIAMOND, Phase.DESCEND_TO_DIAMOND, "descending to diamond Y=" + cfg.diamondTargetY);
        }
        return Directive.of(ActionType.MINE_DIAMONDS, Phase.MINE_DIAMONDS, "continuous diamond branch mining");
    }

    /**
     * Pure rule: on the surface with zero safe food while actively starving ({@code activelyStarving}
     * or Hard Mode {@code foodLevel <= 4}), ALWAYS preempt wood chopping, charcoal smelting, and any
     * stale {@code foodSearchExhausted} flag to immediately find/cook food — except when completely
     * unarmored &amp; shieldless on a monster-spawn night (when sheltering/descending safely first).
     */
    public static boolean shouldEmergencySurfaceFoodOverride(
            boolean onSurface,
            boolean activelyStarving,
            boolean hardDifficulty,
            int foodLevel,
            int safeFoodNutrition,
            boolean isNightSurface,
            int ironOrBetterArmorCount,
            boolean hasHealthyShield
    ) {
        if (!onSurface || safeFoodNutrition > 0) {
            return false;
        }
        boolean urgentHunger = activelyStarving || (hardDifficulty && foodLevel <= 4);
        if (!urgentHunger) {
            return false;
        }
        if (isNightSurface && !activelyStarving && (ironOrBetterArmorCount == 0 || !hasHealthyShield)) {
            return false;
        }
        return true;
    }

    /**
     * Pure fuel+stick-aware charcoal batch calculator: guarantees that after burning logs as input
     * AND wood planks as furnace fuel (across up to 2 furnaces), at least enough planks remain to
     * craft sticks for every smelted charcoal (preventing the exact World 3 55:00 stranding with
     * {@code wood=1p, coal=3, torches=0}!).
     */
    public static int computeSafeCharcoalBatch(
            int burnableLogs,
            int totalPlanks,
            int totalSticks,
            int maxBatch,
            int minReserveLogs
    ) {
        return computeSafeCharcoalBatch(burnableLogs, totalPlanks, totalSticks, maxBatch, minReserveLogs, 0);
    }

    public static int computeSafeCharcoalBatch(
            int burnableLogs,
            int totalPlanks,
            int totalSticks,
            int maxBatch,
            int minReserveLogs,
            int minExtraReservePlanks
    ) {
        int cap = Math.min(maxBatch, Math.max(0, burnableLogs - minReserveLogs));
        int extraReserve = Math.max(0, minExtraReservePlanks);
        for (int batch = cap; batch >= 1; batch--) {
            int fuelPlanks = batch <= 1 ? 1 : (batch <= 3 ? 2 : (batch <= 6 ? 4 : ((batch * 2 + 2) / 3) + 1));
            int remPlanks = (burnableLogs - batch) * 4 + totalPlanks - fuelPlanks;
            int sticksNeeded = Math.max(0, batch - totalSticks);
            int stickPlanksNeeded = sticksNeeded > 0 ? ((sticksNeeded + 3) / 4) * 2 : 0;
            int baseKeep = totalSticks >= 4 ? stickPlanksNeeded : Math.max(2, stickPlanksNeeded);
            int minKeepPlanks = Math.max(baseKeep, stickPlanksNeeded + extraReserve);
            if (remPlanks >= minKeepPlanks) {
                return batch;
            }
        }
        return 0;
    }

    /**
     * Pure underground torch craft sizing: reserves 2 sticks whenever underground without a healthy
     * Diamond Pickaxe so crafting torches from mined coal NEVER burns the player's last planks/sticks
     * down to 0 sticks (stranding the player bare-handed when their Stone Pickaxe breaks!). Still
     * allows 4 emergency torches when {@code torchCount < 4} so the player never mines in pitch black.
     */
    public static int computeSafeTorchCraftCount(
            boolean onSurface,
            boolean hasHealthyDiamondPick,
            int torchCount,
            int usableCoal,
            int totalSticks,
            int plankCraftableEquivalent
    ) {
        if (usableCoal <= 0) {
            return 0;
        }
        int maxSticksAvailable = totalSticks + (plankCraftableEquivalent / 2) * 4;
        if (maxSticksAvailable <= 0) {
            return 0;
        }
        int reserveSticks = (!onSurface && !hasHealthyDiamondPick) ? 2 : 0;
        int usableSticks = maxSticksAvailable - reserveSticks;
        if (usableSticks <= 0) {
            return torchCount < 4 ? 4 : 0;
        }
        int craftableCoal = Math.min(usableCoal, usableSticks);
        return Math.min(48, Math.max(4, craftableCoal * 4));
    }

    /**
     * Hard-mode deep-climb starvation guard: climbing 100+ vertical blocks up from diamond depth
     * ({@code playerY <= diamondTargetY + 24}) burns 2.0-3.0 food points via staircase jumps, block
     * mining, and aquifer detours. On Hard Mode, where {@code food == 0} deals fatal -1 HP / 4s
     * starvation damage, initiating a 120-block climb for food when {@code foodLevel <= 3} with zero
     * carried food hits {@code food == 0} mid-shaft and kills the player before reaching the surface,
     * whereas flat branch mining at Y=-56 burns only ~0.07 food/min (14+ min per food point). Refuse
     * suicidal deep food climbs whenever we still have a usable pickaxe and torches to keep flat-mining.
     */
    public static boolean shouldSuppressSuicidalDeepFoodClimb(
            boolean hardDifficulty,
            boolean onSurface,
            int playerY,
            int diamondTargetY,
            int foodLevel,
            int safeFoodNutrition,
            int rawFoodCookedNutrition,
            boolean hasUsablePickaxe,
            int torchCount
    ) {
        return hardDifficulty
                && !onSurface
                && playerY <= diamondTargetY + 24
                && foodLevel <= 3
                && safeFoodNutrition == 0
                && rawFoodCookedNutrition == 0
                && hasUsablePickaxe
                && torchCount >= 2;
    }

    /**
     * Pure surface food target resolver: during a Hard-Mode midnight surface restock (especially when
     * already at {@code foodLevel >= 16} with 3/4 Diamond Armor!), NEVER roam 500 blocks across a
     * pitch-black desert fighting Husk/Parched/Skeleton packs trying to hoard 16 extra cooked rabbits
     * until our Shield shatters (exact h3 70:00-74:56 death fix!) — descend immediately!
     */
    public static int resolveEffectiveSurfaceFoodTarget(
            int configuredTarget,
            boolean lateDiamondSurfaceRestock,
            boolean unarmoredNightSurface,
            boolean lightArmorNightSurface,
            boolean isNightSurface,
            boolean hardDifficulty,
            int foodLevel
    ) {
        if (unarmoredNightSurface) {
            return 0;
        }
        // On a Hard-Mode monster night while unable to sprint (food <= 6, walking 4.3 m/s slower than
        // Zombies/Skeletons/Spiders), NEVER roam the dark surface in GATHER_FOOD (exact h4 74:10-74:40
        // death fix!) — descend underground cleanly where food=5..6 gives 30+ min of flat branch mining!
        if (isNightSurface && hardDifficulty && foodLevel <= 6) {
            return 0;
        }
        if (lateDiamondSurfaceRestock) {
            if (isNightSurface && hardDifficulty) {
                return foodLevel >= 16 ? 0 : Math.min(configuredTarget, 8);
            }
            return Math.min(configuredTarget, 16);
        }
        if (lightArmorNightSurface) {
            return Math.min(configuredTarget, 12);
        }
        return configuredTarget;
    }

    /**
     * Pure rule: when already deep at diamond depth ({@code playerY <= diamondTargetY + 24})
     * holding a healthy Diamond Pickaxe + torches/wood to light tunnels, NEVER burn 17-25 minutes
     * and 3-4 food points climbing 120 vertical blocks up and back down for surface food when:
     * <ul>
     *     <li>only {@code <= 1} diamond armor piece remains and {@code foodLevel >= 4} (flat branch
     *         mining uses only ~0.07 food/min -> 50+ minutes to finish the last 4-8 diamonds!), OR</li>
     *     <li>it is Hard Mode night ({@code isNightSurface}) and {@code foodLevel >= 4} (not starving —
     *         keep mining safely underground until dawn instead of surfacing into Skeleton packs!), OR</li>
     *     <li>it is Hard Mode with {@code foodLevel <= 10} (a 120-block climb + re-descent burns 3-5
     *         food points and 40+ torches, often losing net food in Desert/Swamp biomes, whereas flat
     *         branch mining at Y=-56 burns only ~1 food point per 14 minutes — 50-90+ min endurance!
     *         Exact h3 34:10-61:00 27-minute wasted food-climb timeout fix!).</li>
     * </ul>
     */
    public static boolean shouldSuppressLateDeepFoodClimb(
            boolean hardDifficulty,
            boolean onSurface,
            int playerY,
            int diamondTargetY,
            boolean isNightSurface,
            int foodLevel,
            boolean hasHealthyDiamondPick,
            boolean hasDiamondWeapon,
            int missingDiamondArmorPieces,
            int torchCount,
            int woodPlankEquivalent
    ) {
        if (onSurface) {
            return false;
        }
        boolean canLightMine = torchCount >= 2 || woodPlankEquivalent >= 16;
        if (!hasHealthyDiamondPick || !canLightMine) {
            return false;
        }
        // Already committed deep into deepslate descent/mining (Y <= -16) on Hard Mode with ample
        // torches (>= 16) and healthy food (>= 11) before reaching late-game Diamond Sword, OR deep
        // at diamond depth with >= 24 torches & >= 13 food (70+ min flat-mining endurance!): NEVER burn
        // 16 minutes climbing 120 blocks back up to a barren Desert surface for 1 Rabbit!
        if (hardDifficulty && playerY <= -16 && !hasDiamondWeapon
                && foodLevel >= 11 && (torchCount >= 16 || woodPlankEquivalent >= 48)) {
            return true;
        }
        if (playerY > diamondTargetY + 24) {
            return false;
        }
        // Carrying >= 24 torches at diamond depth on Hard Mode with food >= 4 (no 11..12 hole!):
        // flat branch mining burns ~1 food per 14 min (50-90+ min endurance), whereas climbing 120
        // blocks up through Y=17 monster caves burns 3-4 food and wastes 16+ min (exact h3 64:00 fix!).
        if (hardDifficulty && foodLevel >= 4 && torchCount >= 24) {
            return true;
        }
        if (missingDiamondArmorPieces <= 1 && foodLevel >= 4) {
            return true;
        }
        if (hardDifficulty && isNightSurface && foodLevel >= 4) {
            return true;
        }
        return hardDifficulty && foodLevel <= 10;
    }

    /**
     * Pure rule: when an unarmored player ducks underground at dusk/night ({@code !ctx.onSurface &&
     * ctx.isNightSurface}) without an Iron/Diamond Pickaxe, hold shallow underground once safely
     * below sea level ({@code playerY <= 58}) via {@code WAIT_FOR_DAWN} if EITHER:
     * <ul>
     *     <li>on Hard Mode with ZERO lighting capability ({@code torchCount == 0 && coal == 0 &&
     *         burnableLogs == 0}) — mining down to Y=16 in pitch darkness blinds ore vision and digs
     *         straight into unlit monster caves (exact h3 12:50 Zombie ambush & 30-min trap fix!), OR</li>
     *     <li>down to 1 Stone Pickaxe with {@code !canSupplySticks(2)} at or below the climb-out
     *         durability reserve {@code max(45, (68 - playerY) * 2)} so dawn exit takes 15s instead of
     *         a 10-minute bare-handed climb.</li>
     * </ul>
     */
    public static boolean shouldHoldShallowNightShelter(SurvivalInventorySnapshot snap, WorldContext ctx) {
        if (snap == null || ctx == null) {
            return false;
        }
        int climbOutDurabilityReserve = Math.max(45, Math.max(0, 68 - ctx.playerY) * 2);
        boolean pitchDarkHardNoLight = ctx.hardDifficulty
                && snap.torchCount == 0
                && snap.coalAndCharcoalCount == 0
                && snap.burnableLogs == 0;
        boolean lowSingleStonePick = snap.healthyStoneOrBetterPickaxes <= 1
                && snap.bestPickaxeDurability <= climbOutDurabilityReserve
                && !snap.canSupplySticks(2);
        return !ctx.onSurface
                && ctx.isNightSurface
                && !ctx.activelyStarving
                && ctx.playerY <= 58
                && snap.ironOrBetterArmorCount == 0
                && !snap.hasHealthyIronOrBetterPickaxe()
                && (pitchDarkHardNoLight || lowSingleStonePick);
    }

    /**
     * Pure rule: when already deep at diamond depth ({@code playerY <= diamondTargetY + 24}) and
     * carrying an Iron Pickaxe with {@code >= 14} durability remaining (above {@code itemSaverThreshold=10}
     * with room to harvest 3+ diamond ores for a 1,561-durability Diamond Pickaxe!), NEVER abort
     * diamond mining to climb 72 blocks back up to Y=16 for iron — instead dig plain deepslate with
     * a free Stone Pickaxe while reserving the low Iron Pickaxe strictly for diamond ore.
     */
    public static boolean canPreserveLowIronPickForDeepDiamonds(
            int playerY,
            int diamondTargetY,
            ToolTier bestPickaxeTier,
            int bestPickaxeDurability
    ) {
        return playerY <= diamondTargetY + 24
                && bestPickaxeTier != null
                && bestPickaxeTier.meets(ToolTier.IRON)
                && bestPickaxeDurability >= 14;
    }

    private static Directive smeltOrAddSecondFurnace(
            SurvivalInventorySnapshot snap,
            WorldContext ctx,
            Item item,
            int batch,
            String reason
    ) {
        if (batch >= 4 && snap.furnaceCount < 2 && snap.cobbleEquivalent >= 8 && !ctx.isOnCooldown(Items.FURNACE)) {
            return Directive.craft(Items.FURNACE, 1, "craft second furnace for 2x parallel smelting");
        }
        return Directive.smelt(item, batch, reason);
    }

    private static Directive needWood(SurvivalInventorySnapshot snap, WorldContext ctx, String reason) {
        if (!ctx.onSurface) {
            if (ctx.playerY <= 52 && ctx.isNightSurface && !ctx.activelyStarving && snap != null
                    && (snap.ironOrBetterArmorCount == 0 || (!snap.hasHealthyShield && snap.ironOrBetterArmorCount < 2))) {
                return Directive.of(ActionType.WAIT_FOR_DAWN, Phase.MINE_IRON, "sheltering underground until dawn");
            }
            return Directive.of(ActionType.RETURN_TO_SURFACE, Phase.RETURN_TO_SURFACE, reason);
        }
        return Directive.of(ActionType.GATHER_WOOD, Phase.GATHER_WOOD, reason);
    }

    private static Directive needWood(WorldContext ctx, String reason) {
        return needWood(null, ctx, reason);
    }
}
