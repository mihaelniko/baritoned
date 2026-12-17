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

package baritone.process.combat;

import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.item.ArrowItem;
import net.minecraft.world.item.BowItem;
import net.minecraft.world.item.CrossbowItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.MaceItem;
import net.minecraft.world.item.component.ItemAttributeModifiers;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.item.enchantment.ItemEnchantments;

import java.util.Collections;
import java.util.List;
import java.util.Set;

/**
 * Pure MC {@code 26.3} weapon, ranged, and shield selector using {@link DataComponents#ATTRIBUTE_MODIFIERS},
 * {@link DataComponents#ENCHANTMENTS}, {@link DataComponents#BLOCKS_ATTACKS}, and
 * {@link DataComponents#CHARGED_PROJECTILES}.
 */
public final class WeaponSelector {

    public enum RangedKind {
        NONE,
        BOW,
        CROSSBOW
    }

    public static final class WeaponChoice {
        public final int slot;
        public final double score;
        public final boolean isMaceSmash;
        public final RangedKind rangedKind;

        public WeaponChoice(int slot, double score, boolean isMaceSmash, RangedKind rangedKind) {
            this.slot = slot;
            this.score = score;
            this.isMaceSmash = isMaceSmash;
            this.rangedKind = rangedKind;
        }
    }

    private WeaponSelector() {
    }

    /**
     * Returns {@code true} if {@code stack} can block attacks via MC {@code 26.3}'s
     * {@link DataComponents#BLOCKS_ATTACKS} component (e.g., Shield).
     */
    public static boolean isShield(ItemStack stack) {
        return stack != null && !stack.isEmpty() && stack.has(DataComponents.BLOCKS_ATTACKS);
    }

    public static boolean isSword(ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return false;
        }
        return stack.is(ItemTags.SWORDS)
                || BuiltInRegistries.ITEM.getKey(stack.getItem()).getPath().endsWith("_sword");
    }

    public static boolean isAxe(ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return false;
        }
        return stack.is(ItemTags.AXES)
                || BuiltInRegistries.ITEM.getKey(stack.getItem()).getPath().endsWith("_axe");
    }

    public static boolean isSpear(ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return false;
        }
        return stack.is(ItemTags.SPEARS)
                || stack.has(DataComponents.PIERCING_WEAPON)
                || stack.has(DataComponents.KINETIC_WEAPON)
                || BuiltInRegistries.ITEM.getKey(stack.getItem()).getPath().endsWith("_spear");
    }

    public static boolean isPickaxe(ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return false;
        }
        return stack.is(ItemTags.PICKAXES)
                || BuiltInRegistries.ITEM.getKey(stack.getItem()).getPath().endsWith("_pickaxe");
    }

    /**
     * Finds the inventory slot ({@code 0..35}) of a non-nearly-broken shield, or {@code -1} if none.
     */
    public static int findShieldSlot(List<ItemStack> inventory, boolean itemSaver, int itemSaverThreshold) {
        if (inventory == null) {
            return -1;
        }
        int limit = Math.min(36, inventory.size());
        int best = -1;
        int bestRemaining = -1;
        for (int i = 0; i < limit; i++) {
            ItemStack s = inventory.get(i);
            if (!isShield(s) || isTooDamaged(s, itemSaver, itemSaverThreshold)) {
                continue;
            }
            int remaining = s.isDamageableItem() ? (s.getMaxDamage() - s.getDamageValue()) : Integer.MAX_VALUE;
            if (remaining > bestRemaining) {
                bestRemaining = remaining;
                best = i;
            }
        }
        return best;
    }

    /**
     * Selects the highest-scoring melee weapon slot ({@code 0..35}) for the given target traits
     * and combat situation. Returns {@code -1} if no weapon improves over an empty hand.
     */
    public static WeaponChoice selectBestMelee(
            List<ItemStack> inventory,
            Set<ThreatTrait> targetTraits,
            int nearbyHostiles,
            float playerFallDistance,
            boolean allowMaceSmash,
            boolean itemSaver,
            int itemSaverThreshold
    ) {
        Set<ThreatTrait> traits = targetTraits != null ? targetTraits : Collections.emptySet();
        if (inventory == null || inventory.isEmpty()) {
            return new WeaponChoice(-1, 1.0, false, RangedKind.NONE);
        }
        int limit = Math.min(36, inventory.size());

        // 1. Mace smash override while falling >= 1.5 blocks
        if (allowMaceSmash && playerFallDistance >= MaceItem.SMASH_ATTACK_FALL_THRESHOLD) {
            int bestMace = -1;
            double bestMaceScore = -1.0;
            for (int i = 0; i < limit; i++) {
                ItemStack s = inventory.get(i);
                if (s == null || s.isEmpty() || !(s.getItem() instanceof MaceItem)) {
                    continue;
                }
                if (isTooDamaged(s, itemSaver, itemSaverThreshold)) {
                    continue;
                }
                double smashBonus = 100.0
                        + playerFallDistance * 12.0
                        + getEnchantLevel(s, Enchantments.DENSITY) * 8.0
                        + getEnchantLevel(s, Enchantments.BREACH) * 6.0
                        + (i < 9 ? 2.0 : 0.0);
                if (smashBonus > bestMaceScore) {
                    bestMaceScore = smashBonus;
                    bestMace = i;
                }
            }
            if (bestMace >= 0) {
                return new WeaponChoice(bestMace, bestMaceScore, true, RangedKind.NONE);
            }
        }

        // 2. Standard melee weapon scoring across all 0..35 slots
        int bestSlot = -1;
        double bestScore = 4.0; // baseline bare hand (1 dmg * 4 spd = 4.0 DPS)
        for (int i = 0; i < limit; i++) {
            ItemStack s = inventory.get(i);
            if (s == null || s.isEmpty()) {
                continue;
            }
            if (isTooDamaged(s, itemSaver, itemSaverThreshold)) {
                continue;
            }
            double score = scoreMeleeWeapon(s, traits, nearbyHostiles, i < 9);
            if (score > bestScore) {
                bestScore = score;
                bestSlot = i;
            }
        }
        return new WeaponChoice(bestSlot, bestScore, false, RangedKind.NONE);
    }

    /**
     * Pure melee weapon score combining MC {@code 26.3} attribute attack damage, attack speed,
     * target-specific enchantments, Creeper knockback, and multi-mob sweeping edge.
     */
    public static double scoreMeleeWeapon(
            ItemStack stack,
            Set<ThreatTrait> targetTraits,
            int nearbyHostiles,
            boolean onHotbar
    ) {
        if (stack == null || stack.isEmpty()) {
            return 0.0;
        }
        ItemAttributeModifiers mods = stack.getOrDefault(DataComponents.ATTRIBUTE_MODIFIERS, ItemAttributeModifiers.EMPTY);
        double baseDamage = mods.compute(Attributes.ATTACK_DAMAGE, 1.0, EquipmentSlot.MAINHAND);
        double attackSpeed = Math.max(0.2, mods.compute(Attributes.ATTACK_SPEED, 4.0, EquipmentSlot.MAINHAND));

        // Skip non-weapons that have no attack damage bonus (blocks, food, bows, etc.)
        boolean explicitWeapon = isSword(stack)
                || isAxe(stack)
                || isSpear(stack)
                || stack.getItem() instanceof MaceItem
                || stack.is(Items.TRIDENT)
                || stack.has(DataComponents.WEAPON);
        if (!explicitWeapon && baseDamage <= 1.0) {
            return 0.0;
        }

        double bonusDamage = 0.0;
        int sharp = getEnchantLevel(stack, Enchantments.SHARPNESS);
        if (sharp > 0) {
            bonusDamage += 0.5 * sharp + 0.5;
        }
        if (targetTraits != null) {
            if (targetTraits.contains(ThreatTrait.UNDEAD)) {
                bonusDamage += 2.5 * getEnchantLevel(stack, Enchantments.SMITE);
            }
            if (targetTraits.contains(ThreatTrait.ARTHROPOD)) {
                bonusDamage += 2.5 * getEnchantLevel(stack, Enchantments.BANE_OF_ARTHROPODS);
            }
            if (targetTraits.contains(ThreatTrait.AQUATIC)) {
                bonusDamage += 2.5 * getEnchantLevel(stack, Enchantments.IMPALING);
            }
        }

        double effectiveHit = baseDamage + bonusDamage;
        double effectiveDps = effectiveHit * Math.min(attackSpeed, 4.0);

        // Blend sustained DPS (85%) + single-hit burst (40%) so fast knockback/sweep swords
        // cleanly beat same-tier slow axes (e.g. Stone Sword 1.6/s vs Stone Axe 0.8/s = 25t cooldown!)
        // while higher-tier axes still beat lower-tier swords (e.g. Diamond Axe > Stone Sword).
        double score = effectiveDps * 0.85 + effectiveHit * 0.40;

        // Tactical enchantment & weapon class bonuses
        int knockback = getEnchantLevel(stack, Enchantments.KNOCKBACK);
        int fireAspect = getEnchantLevel(stack, Enchantments.FIRE_ASPECT);
        int sweeping = getEnchantLevel(stack, Enchantments.SWEEPING_EDGE);

        if (targetTraits != null && targetTraits.contains(ThreatTrait.EXPLOSIVE)) {
            // Knockback is huge vs Creepers; Fire Aspect is mildly helpful
            score += knockback * 3.5;
        } else {
            score += knockback * 0.6;
        }
        score += fireAspect * 1.25;

        if (isSword(stack)) {
            score += 2.0; // fast 12.5t cooldown, reliable knockback lock, & natural sweep
            if (nearbyHostiles >= 2) {
                score += 3.5 + sweeping * 1.5; // AoE sweep + 2x swing speed dominates multi-mob packs over slow axes
            }
        } else if (isSpear(stack)) {
            score += 0.8; // extended lunge/pierce utility
        } else if (isPickaxe(stack) || !explicitWeapon) {
            // Prefer real combat weapons over mining tools to conserve pickaxe durability
            score *= 0.65;
        }

        if (onHotbar) {
            score += 0.75; // slight tie-breaker avoiding unnecessary inventory swap
        }
        return score;
    }

    /**
     * Selects the best usable ranged weapon ({@link BowItem} or {@link CrossbowItem}) along with
     * verified ammo availability. Prefers already-charged crossbows for instant follow-up shots.
     */
    public static WeaponChoice selectBestRanged(
            List<ItemStack> inventory,
            ItemStack offhand,
            boolean itemSaver,
            int itemSaverThreshold
    ) {
        if (inventory == null || inventory.isEmpty()) {
            return new WeaponChoice(-1, 0.0, false, RangedKind.NONE);
        }
        boolean hasArrows = hasAmmo(inventory, offhand, false);
        boolean hasCrossbowAmmo = hasArrows || hasAmmo(inventory, offhand, true);

        int limit = Math.min(36, inventory.size());
        int bestSlot = -1;
        double bestScore = 0.0;
        RangedKind bestKind = RangedKind.NONE;

        for (int i = 0; i < limit; i++) {
            ItemStack s = inventory.get(i);
            if (s == null || s.isEmpty() || isTooDamaged(s, itemSaver, itemSaverThreshold)) {
                continue;
            }
            if (s.getItem() instanceof BowItem) {
                boolean hasInfinity = getEnchantLevel(s, Enchantments.INFINITY) > 0;
                if (!hasArrows && !hasInfinity) {
                    continue;
                }
                double score = 10.0
                        + getEnchantLevel(s, Enchantments.POWER) * 2.5
                        + getEnchantLevel(s, Enchantments.FLAME) * 1.5
                        + getEnchantLevel(s, Enchantments.PUNCH) * 1.0
                        + (hasInfinity ? 0.5 : 0.0)
                        + (i < 9 ? 1.0 : 0.0);
                if (score > bestScore) {
                    bestScore = score;
                    bestSlot = i;
                    bestKind = RangedKind.BOW;
                }
            } else if (s.getItem() instanceof CrossbowItem) {
                boolean charged = CrossbowItem.isCharged(s);
                if (!charged && !hasCrossbowAmmo) {
                    continue;
                }
                double score = 9.0
                        + (charged ? 6.5 : 0.0)
                        + getEnchantLevel(s, Enchantments.QUICK_CHARGE) * 1.8
                        + getEnchantLevel(s, Enchantments.MULTISHOT) * 2.5
                        + getEnchantLevel(s, Enchantments.PIERCING) * 1.5
                        + (i < 9 ? 1.0 : 0.0);
                if (score > bestScore) {
                    bestScore = score;
                    bestSlot = i;
                    bestKind = RangedKind.CROSSBOW;
                }
            }
        }
        return new WeaponChoice(bestSlot, bestScore, false, bestKind);
    }

    public static boolean hasAmmo(List<ItemStack> inventory, ItemStack offhand, boolean allowFireworkRocket) {
        if (isAmmoStack(offhand, allowFireworkRocket)) {
            return true;
        }
        if (inventory == null) {
            return false;
        }
        int limit = Math.min(36, inventory.size());
        for (int i = 0; i < limit; i++) {
            if (isAmmoStack(inventory.get(i), allowFireworkRocket)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isAmmoStack(ItemStack stack, boolean allowFireworkRocket) {
        if (stack == null || stack.isEmpty()) {
            return false;
        }
        if (stack.is(ItemTags.ARROWS)
                || stack.getItem() instanceof ArrowItem
                || stack.is(Items.ARROW)
                || stack.is(Items.SPECTRAL_ARROW)
                || stack.is(Items.TIPPED_ARROW)) {
            return true;
        }
        return allowFireworkRocket && stack.is(Items.FIREWORK_ROCKET);
    }

    public static boolean isTooDamaged(ItemStack stack, boolean itemSaver, int threshold) {
        if (!itemSaver || stack == null || !stack.isDamageableItem() || stack.getMaxDamage() <= 1) {
            return false;
        }
        return (stack.getDamageValue() + Math.max(1, threshold)) >= stack.getMaxDamage();
    }

    public static int getEnchantLevel(ItemStack stack, ResourceKey<Enchantment> key) {
        if (stack == null || stack.isEmpty() || key == null) {
            return 0;
        }
        ItemEnchantments enchants = stack.getEnchantments();
        for (Holder<Enchantment> holder : enchants.keySet()) {
            if (holder.is(key)) {
                return enchants.getLevel(holder);
            }
        }
        return 0;
    }
}
