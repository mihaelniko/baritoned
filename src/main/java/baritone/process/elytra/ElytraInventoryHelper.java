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

package baritone.process.elytra;

import baritone.Baritone;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.NonNullList;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.Fireworks;

import java.util.OptionalInt;
import java.util.function.Predicate;

/**
 * MC 26.3 component-aware elytra glider and firework inventory utilities for Elytra 2.0.
 * <p>
 * Handles {@link DataComponents#GLIDER}, {@link DataComponents#FIREWORKS} flight durations (1/2/3),
 * main-inventory + offhand firework accounting, and hand-accurate rocket selection.
 */
public final class ElytraInventoryHelper {

    public static final double SHORT_RANGE_FLIGHT1_THRESHOLD = 120.0D;

    private ElytraInventoryHelper() {}

    /**
     * Chooses the preferred firework flight duration for the current flight phase:
     * Flight 1 for takeoff, final approach, tight spaces, or short remaining distance;
     * Flight 3 for open long-distance cruise.
     */
    public static int choosePreferredFlightDuration(double remainingDist, boolean tightSpace, boolean takeoffOrApproach) {
        if (takeoffOrApproach || tightSpace || remainingDist < SHORT_RANGE_FLIGHT1_THRESHOLD) {
            return 1;
        }
        return 3;
    }

    /**
     * Picks the best available flight duration from the inventory given {@code preferredDuration}.
     * Returns {@code 1}, {@code 2}, {@code 3}, {@code 0} (fallback non-explosive firework with duration 0),
     * or {@code -1} if no safe fireworks exist.
     */
    public static int selectBestDurationFromAvailable(
            int preferredDuration,
            boolean hasFlight1,
            boolean hasFlight2,
            boolean hasFlight3,
            boolean hasOtherSafe
    ) {
        int[] order;
        if (preferredDuration <= 1) {
            order = new int[]{1, 2, 3, 0};
        } else if (preferredDuration >= 3) {
            order = new int[]{3, 2, 1, 0};
        } else {
            order = new int[]{2, 3, 1, 0};
        }
        for (int dur : order) {
            if (dur == 1 && hasFlight1) return 1;
            if (dur == 2 && hasFlight2) return 2;
            if (dur == 3 && hasFlight3) return 3;
            if (dur == 0 && hasOtherSafe) return 0;
        }
        return -1;
    }

    /**
     * Returns the firework flight duration if {@code stack} is a safe (non-explosive) firework rocket.
     */
    public static OptionalInt getFireworkDuration(ItemStack stack) {
        if (stack == null || stack.isEmpty() || !stack.is(Items.FIREWORK_ROCKET)) {
            return OptionalInt.empty();
        }
        Fireworks fw = stack.get(DataComponents.FIREWORKS);
        if (fw != null && fw.explosions().isEmpty()) {
            return OptionalInt.of(fw.flightDuration());
        }
        return OptionalInt.empty();
    }

    /**
     * Returns {@code true} if {@code stack} is a safe (non-explosive) firework rocket usable for elytra boost.
     */
    public static boolean isSafeFirework(ItemStack stack) {
        return getFireworkDuration(stack).isPresent();
    }

    /**
     * Counts all safe boost fireworks across main inventory ({@code 0..35}) AND the offhand slot.
     */
    public static int countFireworks(LocalPlayer player) {
        if (player == null) {
            return 0;
        }
        int total = 0;
        NonNullList<ItemStack> inv = player.getInventory().getNonEquipmentItems();
        for (int i = 0; i < inv.size(); i++) {
            ItemStack stack = inv.get(i);
            if (isSafeFirework(stack)) {
                total += stack.getCount();
            }
        }
        ItemStack offhand = player.getOffhandItem();
        if (isSafeFirework(offhand)) {
            total += offhand.getCount();
        }
        return total;
    }

    /**
     * Checks whether {@code stack} is a glider capable of chest-slot gliding with remaining durability
     * strictly greater than {@code minDurabilityExclusive}.
     */
    public static boolean isUsableGlider(ItemStack stack, int minDurabilityExclusive) {
        if (stack == null || stack.isEmpty()) {
            return false;
        }
        boolean glider = LivingEntity.canGlideUsing(stack, EquipmentSlot.CHEST)
                || stack.is(Items.ELYTRA)
                || stack.has(DataComponents.GLIDER);
        if (!glider || stack.nextDamageWillBreak()) {
            return false;
        }
        if (stack.getMaxDamage() <= 0) {
            return true;
        }
        return (stack.getMaxDamage() - stack.getDamageValue()) > minDurabilityExclusive;
    }

    /**
     * Checks whether the player is currently wearing a chest-slot glider with remaining durability
     * at least {@code minDurabilityInclusive}.
     */
    public static boolean isWearingUsableGlider(LocalPlayer player, int minDurabilityInclusive) {
        if (player == null) {
            return false;
        }
        ItemStack chest = player.getItemBySlot(EquipmentSlot.CHEST);
        if (chest.isEmpty()) {
            return false;
        }
        boolean glider = LivingEntity.canGlideUsing(chest, EquipmentSlot.CHEST)
                || chest.is(Items.ELYTRA)
                || chest.has(DataComponents.GLIDER);
        if (!glider || chest.nextDamageWillBreak()) {
            return false;
        }
        if (chest.getMaxDamage() <= 0) {
            return true;
        }
        return (chest.getMaxDamage() - chest.getDamageValue()) >= minDurabilityInclusive;
    }

    /**
     * Finds the inventory slot ({@code 0..35}) holding the highest-durability usable glider strictly above
     * {@code minDurabilityExclusive}, or {@code -1} if none exists.
     */
    public static int findGoodGliderSlot(LocalPlayer player, int minDurabilityExclusive) {
        if (player == null) {
            return -1;
        }
        NonNullList<ItemStack> inv = player.getInventory().getNonEquipmentItems();
        int bestSlot = -1;
        int bestRemaining = -1;
        for (int i = 0; i < inv.size(); i++) {
            ItemStack stack = inv.get(i);
            if (isUsableGlider(stack, minDurabilityExclusive)) {
                int remaining = stack.getMaxDamage() <= 0
                        ? Integer.MAX_VALUE
                        : (stack.getMaxDamage() - stack.getDamageValue());
                if (remaining > bestRemaining) {
                    bestRemaining = remaining;
                    bestSlot = i;
                }
            }
        }
        return bestSlot;
    }

    /**
     * Selects or swaps a context-appropriate firework rocket (preferring Flight 1 in tight spaces /
     * takeoff / approach and Flight 3 in open cruise) and returns the exact {@link InteractionHand}
     * currently holding it, or {@code null} if no rocket is ready this tick.
     */
    public static InteractionHand selectAndPrepareFirework(
            Baritone baritone,
            double remainingDist,
            boolean tightSpace,
            boolean takeoffOrApproach
    ) {
        LocalPlayer player = baritone.getPlayerContext().player();
        if (player == null) {
            return null;
        }
        int preferred = choosePreferredFlightDuration(remainingDist, tightSpace, takeoffOrApproach);

        // Scan available safe durations across hotbar, offhand, and (if allowed) main inventory
        boolean has1 = false, has2 = false, has3 = false, hasOther = false;
        NonNullList<ItemStack> inv = player.getInventory().getNonEquipmentItems();
        int scanLimit = Baritone.settings().allowInventory.value ? inv.size() : Math.min(9, inv.size());
        for (int i = 0; i < scanLimit; i++) {
            OptionalInt dur = getFireworkDuration(inv.get(i));
            if (dur.isPresent()) {
                int d = dur.getAsInt();
                if (d == 1) has1 = true;
                else if (d == 2) has2 = true;
                else if (d == 3) has3 = true;
                else hasOther = true;
            }
        }
        OptionalInt offDur = getFireworkDuration(player.getOffhandItem());
        if (offDur.isPresent()) {
            int d = offDur.getAsInt();
            if (d == 1) has1 = true;
            else if (d == 2) has2 = true;
            else if (d == 3) has3 = true;
            else hasOther = true;
        }

        int chosenDuration = selectBestDurationFromAvailable(preferred, has1, has2, has3, hasOther);
        if (chosenDuration < 0) {
            return null;
        }

        Predicate<ItemStack> matcher = chosenDuration == 0
                ? ElytraInventoryHelper::isSafeFirework
                : stack -> {
                    OptionalInt d = getFireworkDuration(stack);
                    return d.isPresent() && d.getAsInt() == chosenDuration;
                };

        // 1. Hotbar match: select immediately and fire MAIN_HAND
        for (int i = 0; i < 9 && i < inv.size(); i++) {
            if (matcher.test(inv.get(i))) {
                player.getInventory().setSelectedSlot(i);
                return InteractionHand.MAIN_HAND;
            }
        }

        // 2. Offhand match: fire OFF_HAND directly without disturbing hotbar
        if (matcher.test(player.getOffhandItem())) {
            return InteractionHand.OFF_HAND;
        }

        // 3. Main inventory swap via InventoryBehavior (waits safely if swap is deferred)
        if (baritone.getInventoryBehavior().throwaway(true, matcher)) {
            if (matcher.test(player.getMainHandItem())) {
                return InteractionHand.MAIN_HAND;
            }
            if (matcher.test(player.getOffhandItem())) {
                return InteractionHand.OFF_HAND;
            }
        }
        return null;
    }
}
