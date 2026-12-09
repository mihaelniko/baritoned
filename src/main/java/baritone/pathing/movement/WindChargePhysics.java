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

package baritone.pathing.movement;

import baritone.api.utils.Rotation;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

/**
 * Pure Minecraft {@code 26.3} Wind Charge kinematics, aim geometry, MLG trigger-window math,
 * and inventory/cooldown helpers.
 * <p>
 * Constants verified directly against MC {@code 26.3} bytecode:
 * <ul>
 *     <li>{@code WindChargeItem.PROJECTILE_SHOOT_POWER = 1.5f} blocks/tick</li>
 *     <li>{@code WindCharge.explode()} radius {@code 1.2f}, knockback multiplier {@code 1.22f},
 *     {@code ExplosionInteraction.TRIGGER} (zero block destruction, fall-damage immunity to impulse origin)</li>
 *     <li>Standard item cooldown: {@code 10} ticks ({@code 0.5s})</li>
 * </ul>
 */
public final class WindChargePhysics {

    public static final float PROJECTILE_SHOOT_POWER = 1.5f;
    public static final float EXPLOSION_RADIUS = 1.2f;
    public static final float KNOCKBACK_MULTIPLIER = 1.22f;
    public static final int COOLDOWN_TICKS = 10;

    /** Absolute physical ceiling for a single grounded jump + downward wind-charge boost. */
    public static final int HARD_MAX_CLIMB_HEIGHT = 6;
    /** Minimum vertical ledge height worth spending a wind charge on (1-block ledges are normal ascents). */
    public static final int MIN_CLIMB_HEIGHT = 2;

    /** Minimum horizontal chasm distance worth spending a wind charge on (<= 4 is normal parkour). */
    public static final int MIN_PARKOUR_GAP = 5;
    /** Absolute reliable horizontal chasm distance for a sprint-jump + wind-charge boost. */
    public static final int HARD_MAX_PARKOUR_GAP = 7;

    /** Result of locating a usable {@code Items.WIND_CHARGE} stack on hotbar or offhand. */
    public record WindChargeSlot(int hotbarSlot, InteractionHand hand, ItemStack stack) {}

    private WindChargePhysics() {
    }

    /**
     * Clamps the configured vertical climb height cap into the reliable {@code [2..6]} range.
     */
    public static int clampClimbCap(int configuredCap) {
        return Math.max(MIN_CLIMB_HEIGHT, Math.min(HARD_MAX_CLIMB_HEIGHT, configuredCap));
    }

    /**
     * Clamps the configured horizontal wind-charge parkour gap cap into {@code [5..7]}.
     */
    public static int clampGapCap(int configuredCap) {
        return Math.max(MIN_PARKOUR_GAP, Math.min(HARD_MAX_PARKOUR_GAP, configuredCap));
    }

    /**
     * Computes the downward pitch (in degrees, {@code +82..+90}) for a vertical ledge wind-charge climb.
     * Aiming slightly behind the forward motion direction gives both full vertical lift and forward
     * nudge onto the target ledge.
     */
    public static Rotation computeVerticalClimbRotation(float yawTowardLedge, double horizontalDistToLedge) {
        // Flip yaw 180 degrees and pitch nearly straight down so the detonation lands just behind/under feet
        // pushing the player simultaneously UP and FORWARD toward the ledge.
        float boostYaw = Rotation.normalizeYaw(yawTowardLedge + 180.0f);
        float pitch;
        if (horizontalDistToLedge <= 0.75) {
            pitch = 88.0f;
        } else if (horizontalDistToLedge <= 1.25) {
            pitch = 85.0f;
        } else {
            pitch = 82.0f;
        }
        return new Rotation(boostYaw, pitch);
    }

    /**
     * Computes the rear-downward burst rotation for a sprint-jump horizontal chasm boost.
     * Detonating slightly behind the player at takeoff converts wind-burst knockback into horizontal
     * velocity + extra airtime.
     */
    public static Rotation computeGapBoostRotation(float yawToTarget, int gapBlocks, int deltaY) {
        float rearYaw = Rotation.normalizeYaw(yawToTarget + 180.0f);
        // Wider flat/downhill gaps want slightly shallower rear pitch (~72-76 deg) for more horizontal thrust;
        // ascending gaps want steeper downward pitch (~80-84 deg) for vertical lift.
        float pitch = 76.0f;
        if (deltaY > 0) {
            pitch += Math.min(8.0f, deltaY * 4.0f);
        } else if (gapBlocks >= 6) {
            pitch -= 3.5f;
        }
        pitch = Math.max(68.0f, Math.min(88.0f, pitch));
        return new Rotation(rearYaw, pitch);
    }

    /**
     * Determines whether a falling player should fire a downward wind charge right now to negate fall damage.
     * Accounts for projectile travel speed ({@code 1.5} blocks/tick downward) plus current vertical velocity
     * ({@code velocityY < 0}) so the burst explodes right below feet within {@code 1.2} blocks of impact.
     *
     * @param heightAboveLanding Vertical distance from player feet to the landing surface top Y
     * @param velocityY          Current vertical velocity (blocks/tick; negative when falling)
     * @param onCooldown         Whether {@code Items.WIND_CHARGE} is currently on cooldown
     * @return {@code true} when inside the optimal MLG trigger window
     */
    public static boolean shouldTriggerMlgBurst(double heightAboveLanding, double velocityY, boolean onCooldown) {
        if (onCooldown || velocityY >= -0.25 || heightAboveLanding <= 0.1) {
            return false;
        }
        // Lead time ~1 tick for projectile spawn + ground hit (speed = 1.5 + |vy|)
        double fallSpeed = -velocityY;
        double maxTriggerHeight = Math.min(4.8, 1.9 + fallSpeed * 1.45);
        return heightAboveLanding <= maxTriggerHeight;
    }

    /**
     * Estimates the tick cost of a wind-charge vertical ledge climb of {@code climbHeight} blocks.
     */
    public static double verticalClimbCost(int climbHeight, double actionPenalty) {
        // Air time for jump + wind burst (~12..18 ticks) plus configurable resource conservation penalty
        double flightTicks = 10.0 + climbHeight * 1.6;
        return flightTicks + Math.max(0.0, actionPenalty);
    }

    /**
     * Estimates the tick cost of a wind-charge horizontal parkour gap of {@code gapBlocks} blocks.
     */
    public static double gapParkourCost(int gapBlocks, int deltaY, double actionPenalty) {
        double flightTicks = gapBlocks * 2.8 + Math.max(0, deltaY) * 1.5 + 4.0;
        return flightTicks + Math.max(0.0, actionPenalty);
    }

    /**
     * Counts total {@code Items.WIND_CHARGE} carried across hotbar, main inventory, and offhand.
     */
    public static int countWindCharges(LocalPlayer player) {
        if (player == null) {
            return 0;
        }
        int total = 0;
        Inventory inv = player.getInventory();
        for (int i = 0; i < 36; i++) {
            ItemStack s = inv.getItem(i);
            if (s.is(Items.WIND_CHARGE)) {
                total += s.getCount();
            }
        }
        ItemStack offhand = player.getOffhandItem();
        if (offhand.is(Items.WIND_CHARGE)) {
            total += offhand.getCount();
        }
        return total;
    }

    /**
     * Returns whether the player carries strictly more wind charges than {@code minReserve}.
     */
    public static boolean hasUsableWindCharge(LocalPlayer player, int minReserve) {
        return countWindCharges(player) > Math.max(0, minReserve);
    }

    /**
     * Pure count check for headless testing and planning.
     */
    public static boolean hasUsableWindChargeCount(int carriedCount, int minReserve) {
        return carriedCount > Math.max(0, minReserve);
    }

    /**
     * Finds a {@code Items.WIND_CHARGE} stack on the hotbar ({@code 0..8}) or offhand.
     */
    public static WindChargeSlot findHotbarOrOffhandSlot(LocalPlayer player) {
        if (player == null) {
            return null;
        }
        Inventory inv = player.getInventory();
        for (int i = 0; i < 9; i++) {
            ItemStack s = inv.getItem(i);
            if (s.is(Items.WIND_CHARGE)) {
                return new WindChargeSlot(i, InteractionHand.MAIN_HAND, s);
            }
        }
        ItemStack offhand = player.getOffhandItem();
        if (offhand.is(Items.WIND_CHARGE)) {
            return new WindChargeSlot(-1, InteractionHand.OFF_HAND, offhand);
        }
        return null;
    }

    /**
     * Returns whether {@code stack} is a wind charge (used to guard hotbar slots from eviction).
     */
    public static boolean isWindChargeItem(ItemStack stack) {
        return stack != null && !stack.isEmpty() && stack.is(Items.WIND_CHARGE);
    }
}
