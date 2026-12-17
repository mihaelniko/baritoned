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

import net.minecraft.core.component.DataComponents;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemAttributeModifiers;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.item.equipment.Equippable;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Pure MC {@code 26.3} armor upgrade and offhand Totem/Shield evaluator.
 * <p>
 * Reads real {@link DataComponents#EQUIPPABLE}, {@link DataComponents#ATTRIBUTE_MODIFIERS},
 * {@link DataComponents#DEATH_PROTECTION}, {@link DataComponents#BLOCKS_ATTACKS},
 * {@link DataComponents#GLIDER}, and {@link ItemTags#PIGLIN_SAFE_ARMOR}.
 */
public final class ArmorAndTotemEvaluator {

    public static final EquipmentSlot[] ARMOR_SLOTS = new EquipmentSlot[]{
            EquipmentSlot.HEAD,
            EquipmentSlot.CHEST,
            EquipmentSlot.LEGS,
            EquipmentSlot.FEET
    };

    public static final class ArmorUpgrade {
        public final EquipmentSlot slot;
        /** Player inventory index ({@code 0..35}). */
        public final int inventorySlot;
        /** Corresponding {@link InventoryMenu} container slot ({@code 5..8}). */
        public final int armorMenuSlot;
        public final double scoreGain;

        public ArmorUpgrade(EquipmentSlot slot, int inventorySlot, int armorMenuSlot, double scoreGain) {
            this.slot = slot;
            this.inventorySlot = inventorySlot;
            this.armorMenuSlot = armorMenuSlot;
            this.scoreGain = scoreGain;
        }
    }

    public enum OffhandGoal {
        KEEP_CURRENT,
        EQUIP_TOTEM,
        EQUIP_SHIELD
    }

    public static final class OffhandDecision {
        public final OffhandGoal goal;
        /** Source inventory index ({@code 0..35}) to move to offhand, or {@code -1} if no swap needed. */
        public final int sourceInventorySlot;
        public final boolean urgent;

        public OffhandDecision(OffhandGoal goal, int sourceInventorySlot, boolean urgent) {
            this.goal = goal;
            this.sourceInventorySlot = sourceInventorySlot;
            this.urgent = urgent;
        }
    }

    private ArmorAndTotemEvaluator() {
    }

    /**
     * Maps an armor {@link EquipmentSlot} to its {@link InventoryMenu} slot index ({@code 5..8}).
     */
    public static int toArmorMenuSlot(EquipmentSlot slot) {
        return switch (slot) {
            case HEAD -> InventoryMenu.ARMOR_SLOT_START;     // 5
            case CHEST -> InventoryMenu.ARMOR_SLOT_START + 1; // 6
            case LEGS -> InventoryMenu.ARMOR_SLOT_START + 2;  // 7
            case FEET -> InventoryMenu.ARMOR_SLOT_START + 3;  // 8
            default -> -1;
        };
    }

    /**
     * Maps a player inventory index ({@code 0..35}, where {@code 0..8} is hotbar and {@code 9..35}
     * is main inventory) to its {@link InventoryMenu} slot index.
     */
    public static int toInventoryMenuSlot(int playerInvIndex) {
        if (playerInvIndex < 0 || playerInvIndex >= 36) {
            return -1;
        }
        return playerInvIndex < 9
                ? InventoryMenu.USE_ROW_SLOT_START + playerInvIndex // 36..44
                : playerInvIndex;                                   // 9..35
    }

    public static boolean isTotem(ItemStack stack) {
        return stack != null && !stack.isEmpty() && stack.has(DataComponents.DEATH_PROTECTION);
    }

    public static boolean isGlider(ItemStack stack) {
        return stack != null && !stack.isEmpty() && stack.has(DataComponents.GLIDER);
    }

    public static boolean hasCurseOfBinding(ItemStack stack) {
        return WeaponSelector.getEnchantLevel(stack, Enchantments.BINDING_CURSE) > 0;
    }

    /**
     * Returns whether {@code stack} pacifies Piglins in the Nether (checks both the live
     * {@link ItemTags#PIGLIN_SAFE_ARMOR} tag and built-in golden armor items for pre-sync/headless safety).
     */
    public static boolean isPiglinSafeArmor(ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return false;
        }
        return stack.is(ItemTags.PIGLIN_SAFE_ARMOR)
                || stack.is(Items.GOLDEN_HELMET)
                || stack.is(Items.GOLDEN_CHESTPLATE)
                || stack.is(Items.GOLDEN_LEGGINGS)
                || stack.is(Items.GOLDEN_BOOTS);
    }

    /**
     * Extracts the armor {@link EquipmentSlot} for an equippable player armor piece, or {@code null}
     * if the item is not player armor (e.g., blocks, elytra, mob-only gear, or cursed with Binding).
     */
    public static EquipmentSlot getPlayerArmorSlot(ItemStack stack) {
        if (stack == null || stack.isEmpty() || isGlider(stack)) {
            return null;
        }
        Equippable eq = stack.get(DataComponents.EQUIPPABLE);
        if (eq == null) {
            return null;
        }
        EquipmentSlot slot = eq.slot();
        if (slot != EquipmentSlot.HEAD && slot != EquipmentSlot.CHEST
                && slot != EquipmentSlot.LEGS && slot != EquipmentSlot.FEET) {
            return null;
        }
        if (!eq.canBeEquippedBy(EntityTypes.PLAYER.builtInRegistryHolder())) {
            return null;
        }
        return slot;
    }

    /**
     * Scores a single armor piece using MC {@code 26.3} attribute modifiers (armor, toughness,
     * knockback resistance), protective/utility enchantments, and durability health.
     */
    public static double scoreArmorPiece(ItemStack stack, EquipmentSlot slot) {
        if (stack == null || stack.isEmpty() || slot == null || isGlider(stack)) {
            return 0.0;
        }
        ItemAttributeModifiers mods = stack.getOrDefault(DataComponents.ATTRIBUTE_MODIFIERS, ItemAttributeModifiers.EMPTY);
        double armor = mods.compute(Attributes.ARMOR, 0.0, slot);
        double toughness = mods.compute(Attributes.ARMOR_TOUGHNESS, 0.0, slot);
        double kbRes = mods.compute(Attributes.KNOCKBACK_RESISTANCE, 0.0, slot);

        double score = armor * 2.0 + toughness * 1.5 + kbRes * 4.0;
        score += WeaponSelector.getEnchantLevel(stack, Enchantments.PROTECTION) * 1.4;
        score += WeaponSelector.getEnchantLevel(stack, Enchantments.BLAST_PROTECTION) * 0.7;
        score += WeaponSelector.getEnchantLevel(stack, Enchantments.FIRE_PROTECTION) * 0.7;
        score += WeaponSelector.getEnchantLevel(stack, Enchantments.PROJECTILE_PROTECTION) * 0.7;
        if (slot == EquipmentSlot.FEET) {
            score += WeaponSelector.getEnchantLevel(stack, Enchantments.FEATHER_FALLING) * 0.9;
            score += WeaponSelector.getEnchantLevel(stack, Enchantments.DEPTH_STRIDER) * 0.35;
        }
        if (slot == EquipmentSlot.HEAD) {
            score += WeaponSelector.getEnchantLevel(stack, Enchantments.RESPIRATION) * 0.3;
            score += WeaponSelector.getEnchantLevel(stack, Enchantments.AQUA_AFFINITY) * 0.3;
        }
        score += WeaponSelector.getEnchantLevel(stack, Enchantments.UNBREAKING) * 0.35;
        score += WeaponSelector.getEnchantLevel(stack, Enchantments.MENDING) * 0.9;
        score += WeaponSelector.getEnchantLevel(stack, Enchantments.THORNS) * 0.25;

        // Strongly penalize nearly broken armor so healthy gear wins
        if (stack.isDamageableItem() && stack.getMaxDamage() > 1) {
            int remaining = stack.getMaxDamage() - stack.getDamageValue();
            if (remaining <= 3) {
                score *= 0.2;
            } else if (remaining <= stack.getMaxDamage() * 0.08) {
                score *= 0.55;
            }
        }
        return score;
    }

    /**
     * Finds the single best armor upgrade to perform next, honoring:
     * <ul>
     *     <li>Never removes or equips {@link Enchantments#BINDING_CURSE} pieces.</li>
     *     <li>Never replaces a worn {@link DataComponents#GLIDER} (Elytra) when {@code preserveElytra} is {@code true}.</li>
     *     <li>When {@code inNether && preserveGoldInNether}, never strips the player's last
     *     {@link ItemTags#PIGLIN_SAFE_ARMOR} piece!</li>
     * </ul>
     */
    public static Optional<ArmorUpgrade> findBestArmorUpgrade(
            Map<EquipmentSlot, ItemStack> wornArmor,
            List<ItemStack> inventory,
            boolean preserveElytra,
            boolean inNether,
            boolean preserveGoldInNether
    ) {
        if (inventory == null || inventory.isEmpty()) {
            return Optional.empty();
        }
        Map<EquipmentSlot, ItemStack> worn = new EnumMap<>(EquipmentSlot.class);
        int wornGoldCount = 0;
        for (EquipmentSlot slot : ARMOR_SLOTS) {
            ItemStack w = wornArmor != null ? wornArmor.getOrDefault(slot, ItemStack.EMPTY) : ItemStack.EMPTY;
            if (w == null) {
                w = ItemStack.EMPTY;
            }
            worn.put(slot, w);
            if (isPiglinSafeArmor(w)) {
                wornGoldCount++;
            }
        }

        int limit = Math.min(36, inventory.size());
        ArmorUpgrade best = null;

        for (EquipmentSlot slot : ARMOR_SLOTS) {
            ItemStack current = worn.get(slot);
            if (!current.isEmpty() && hasCurseOfBinding(current)) {
                continue; // cannot remove bound armor
            }
            if (slot == EquipmentSlot.CHEST && preserveElytra && isGlider(current)) {
                continue; // never overwrite active/preserved Elytra
            }
            boolean currentIsOnlyGold = inNether && preserveGoldInNether
                    && isPiglinSafeArmor(current)
                    && wornGoldCount <= 1;

            double currentScore = current.isEmpty() ? 0.0 : scoreArmorPiece(current, slot);

            for (int i = 0; i < limit; i++) {
                ItemStack candidate = inventory.get(i);
                if (candidate == null || candidate.isEmpty() || hasCurseOfBinding(candidate)) {
                    continue;
                }
                EquipmentSlot candSlot = getPlayerArmorSlot(candidate);
                if (candSlot != slot) {
                    continue;
                }
                // Don't replace the player's only Piglin-safe gold armor in the Nether with non-gold
                if (currentIsOnlyGold && !isPiglinSafeArmor(candidate)) {
                    continue;
                }
                double candScore = scoreArmorPiece(candidate, slot);
                double gain = candScore - currentScore;
                if (gain > 0.5 && (best == null || gain > best.scoreGain)) {
                    best = new ArmorUpgrade(slot, i, toArmorMenuSlot(slot), gain);
                }
            }
        }
        return Optional.ofNullable(best);
    }

    /**
     * Finds the first Totem of Undying ({@link DataComponents#DEATH_PROTECTION}) slot in {@code 0..35},
     * or {@code -1} if none is carried.
     */
    public static int findTotemSlot(List<ItemStack> inventory) {
        if (inventory == null) {
            return -1;
        }
        int limit = Math.min(36, inventory.size());
        for (int i = 0; i < limit; i++) {
            if (isTotem(inventory.get(i))) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Decides whether the offhand slot ({@link InventoryMenu#SHIELD_SLOT}) should be swapped
     * to a Totem of Undying or a Shield.
     * <p>
     * Totem takes urgent priority whenever HP {@code <= totemHealthThreshold}, a fatal fall is
     * predicted, or a swelling Creeper is within blast distance; otherwise, if
     * {@code keepTotemInOffhand} is set it keeps a Totem equipped, or if {@code preferShieldWhenHealthy}
     * is set (and offhand is empty or holding a non-essential item during combat) it equips a Shield.
     */
    public static OffhandDecision evaluateOffhand(
            ItemStack currentOffhand,
            List<ItemStack> inventory,
            float health,
            float totemHealthThreshold,
            boolean autoTotemEnabled,
            boolean keepTotemInOffhand,
            boolean imminentFatalDanger,
            boolean preferShieldWhenHealthy,
            boolean itemSaver,
            int itemSaverThreshold
    ) {
        boolean holdingTotem = isTotem(currentOffhand);
        boolean holdingShield = WeaponSelector.isShield(currentOffhand);

        if (autoTotemEnabled) {
            boolean urgentTotem = health <= totemHealthThreshold || imminentFatalDanger;
            if (urgentTotem || keepTotemInOffhand) {
                if (holdingTotem) {
                    return new OffhandDecision(OffhandGoal.KEEP_CURRENT, -1, false);
                }
                int totemSlot = findTotemSlot(inventory);
                if (totemSlot >= 0) {
                    return new OffhandDecision(OffhandGoal.EQUIP_TOTEM, totemSlot, urgentTotem);
                }
            }
        }

        if (preferShieldWhenHealthy) {
            boolean dyingOffhandShield = holdingShield && currentOffhand != null && currentOffhand.isDamageableItem()
                    && (currentOffhand.getMaxDamage() - currentOffhand.getDamageValue()) <= 35;
            if (!holdingShield || dyingOffhandShield) {
                // Replace empty offhand, non-urgent totem (when keepTotem=false), OR a nearly broken shield
                // with a healthy shield in inventory so Hard-Mode Creepers/Skeletons never shatter a 1-dur shield!
                boolean safeToReplace = dyingOffhandShield
                        || currentOffhand == null || currentOffhand.isEmpty()
                        || (holdingTotem && !keepTotemInOffhand && health > totemHealthThreshold + 3.0f && !imminentFatalDanger);
                if (safeToReplace) {
                    int shieldSlot = WeaponSelector.findShieldSlot(inventory, itemSaver, itemSaverThreshold);
                    if (shieldSlot >= 0) {
                        ItemStack cand = inventory.get(shieldSlot);
                        int curRem = (holdingShield && currentOffhand != null && currentOffhand.isDamageableItem())
                                ? (currentOffhand.getMaxDamage() - currentOffhand.getDamageValue())
                                : -1;
                        int candRem = (cand != null && cand.isDamageableItem())
                                ? (cand.getMaxDamage() - cand.getDamageValue())
                                : Integer.MAX_VALUE;
                        if (!holdingShield || candRem > curRem + 30) {
                            return new OffhandDecision(OffhandGoal.EQUIP_SHIELD, shieldSlot, false);
                        }
                    }
                }
            }
        }

        return new OffhandDecision(OffhandGoal.KEEP_CURRENT, -1, false);
    }
}
