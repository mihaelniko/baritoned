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

package baritone.process.ride;

import net.minecraft.tags.ItemTags;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.BoatItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.Vec3;

import java.util.List;

/**
 * Pure MC {@code 26.3} vehicle/mount readiness evaluator, gear matcher, and suitability ranker.
 */
public final class VehicleClassifier {

    /** Travel medium used to rank candidate vehicles or mounts. */
    public enum TerrainMedium {
        LAND,
        WATER,
        ICE,
        LAVA,
        AIR,
        UNDERWATER,
        RAIL
    }

    /** Gear that must be equipped on the mount or held in hand before steering it. */
    public enum GearRequirement {
        NONE,
        EQUIP_SADDLE,
        EQUIP_HARNESS,
        HOLD_WARPED_FUNGUS_STICK,
        HOLD_CARROT_STICK
    }

    /** Evaluation of a candidate vehicle/mount's mountability and required gear. */
    public record Readiness(boolean usable, GearRequirement gearRequirement, String reason) {
        public static Readiness ready() {
            return new Readiness(true, GearRequirement.NONE, "ready");
        }

        public static Readiness needsGear(GearRequirement gear) {
            return new Readiness(true, gear, "requires " + gear.name().toLowerCase());
        }

        public static Readiness rejected(String reason) {
            return new Readiness(false, GearRequirement.NONE, reason);
        }
    }

    /** Snapshot of relevant riding items carried by the player. */
    public record PlayerRideGear(
            boolean hasBoat,
            boolean hasSaddle,
            boolean hasHarness,
            boolean hasWarpedFungusStick,
            boolean hasCarrotStick
    ) {
        public static final PlayerRideGear NONE = new PlayerRideGear(false, false, false, false, false);

        public static PlayerRideGear fromPlayer(Player player) {
            if (player == null) {
                return NONE;
            }
            boolean boat = false;
            boolean saddle = false;
            boolean harness = false;
            boolean warpedStick = false;
            boolean carrotStick = false;
            Inventory inv = player.getInventory();
            for (int i = 0; i < 36; i++) {
                ItemStack stack = inv.getItem(i);
                if (stack.isEmpty()) {
                    continue;
                }
                if (isBoatItem(stack)) boat = true;
                if (stack.is(Items.SADDLE)) saddle = true;
                if (isHarnessItem(stack)) harness = true;
                if (stack.is(Items.WARPED_FUNGUS_ON_A_STICK)) warpedStick = true;
                if (stack.is(Items.CARROT_ON_A_STICK)) carrotStick = true;
            }
            ItemStack offhand = player.getOffhandItem();
            if (!offhand.isEmpty()) {
                if (isBoatItem(offhand)) boat = true;
                if (offhand.is(Items.SADDLE)) saddle = true;
                if (isHarnessItem(offhand)) harness = true;
                if (offhand.is(Items.WARPED_FUNGUS_ON_A_STICK)) warpedStick = true;
                if (offhand.is(Items.CARROT_ON_A_STICK)) carrotStick = true;
            }
            return new PlayerRideGear(boat, saddle, harness, warpedStick, carrotStick);
        }
    }

    private VehicleClassifier() {
    }

    public static boolean isBoatItem(ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return false;
        }
        return stack.getItem() instanceof BoatItem
                || stack.is(ItemTags.BOATS)
                || stack.is(ItemTags.CHEST_BOATS);
    }

    public static boolean isHarnessItem(ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return false;
        }
        return stack.is(ItemTags.HARNESSES);
    }

    public static final int OFFHAND_SLOT = -2;

    /**
     * Finds the first inventory slot ({@code 0..35}) or {@link #OFFHAND_SLOT} containing a boat item,
     * preferring non-chest boats so pickup never risks spilling chest contents. Returns {@code -1} if absent.
     */
    public static int findBoatSlot(Player player) {
        if (player == null) {
            return -1;
        }
        Inventory inv = player.getInventory();
        int fallbackChestBoat = -1;
        for (int i = 0; i < 36; i++) {
            ItemStack stack = inv.getItem(i);
            if (!isBoatItem(stack)) {
                continue;
            }
            if (!stack.is(ItemTags.CHEST_BOATS)) {
                return i;
            }
            if (fallbackChestBoat < 0) {
                fallbackChestBoat = i;
            }
        }
        ItemStack offhand = player.getOffhandItem();
        if (isBoatItem(offhand)) {
            if (!offhand.is(ItemTags.CHEST_BOATS)) {
                return OFFHAND_SLOT;
            }
            if (fallbackChestBoat < 0) {
                fallbackChestBoat = OFFHAND_SLOT;
            }
        }
        return fallbackChestBoat;
    }

    /**
     * Finds the first inventory slot ({@code 0..35}) or {@link #OFFHAND_SLOT} matching
     * {@code requirement}, or {@code -1} if absent.
     */
    public static int findGearSlot(Player player, GearRequirement requirement) {
        if (player == null || requirement == null || requirement == GearRequirement.NONE) {
            return -1;
        }
        Inventory inv = player.getInventory();
        for (int i = 0; i < 36; i++) {
            ItemStack stack = inv.getItem(i);
            if (matchesGear(stack, requirement)) {
                return i;
            }
        }
        if (matchesGear(player.getOffhandItem(), requirement)) {
            return OFFHAND_SLOT;
        }
        return -1;
    }

    public static boolean matchesGear(ItemStack stack, GearRequirement requirement) {
        if (stack == null || stack.isEmpty() || requirement == null) {
            return false;
        }
        return switch (requirement) {
            case NONE -> false;
            case EQUIP_SADDLE -> stack.is(Items.SADDLE);
            case EQUIP_HARNESS -> isHarnessItem(stack);
            case HOLD_WARPED_FUNGUS_STICK -> stack.is(Items.WARPED_FUNGUS_ON_A_STICK);
            case HOLD_CARROT_STICK -> stack.is(Items.CARROT_ON_A_STICK);
        };
    }

    /**
     * Evaluates whether a candidate vehicle/mount can be mounted and steered given the player's
     * carried gear and whether auto-equipping saddles/harnesses is allowed.
     */
    public static Readiness evaluateReadiness(
            VehicleSnapshot vehicle,
            PlayerRideGear gear,
            boolean allowAutoEquipGear
    ) {
        if (vehicle == null || !vehicle.kind().isSteerable()) {
            return Readiness.rejected("unsupported or non-steerable");
        }
        if (vehicle.baby()) {
            return Readiness.rejected("baby mount cannot be ridden");
        }
        if (vehicle.hasOtherPassenger() && !vehicle.controlledByPlayer()
                && vehicle.kind() != VehicleKind.BOAT
                && vehicle.kind() != VehicleKind.CAMEL
                && vehicle.kind() != VehicleKind.HAPPY_GHAST) {
            return Readiness.rejected("occupied by another passenger");
        }
        PlayerRideGear safeGear = gear != null ? gear : PlayerRideGear.NONE;

        return switch (vehicle.kind()) {
            case BOAT, MINECART -> vehicle.hasOtherPassenger() && !vehicle.controlledByPlayer()
                    ? Readiness.rejected("already occupied")
                    : Readiness.ready();
            case HORSE -> {
                if (!vehicle.tamed()) {
                    yield Readiness.rejected("untamed horse");
                }
                if (vehicle.saddled()) {
                    yield Readiness.ready();
                }
                if (allowAutoEquipGear && safeGear.hasSaddle()) {
                    yield Readiness.needsGear(GearRequirement.EQUIP_SADDLE);
                }
                yield Readiness.rejected("unsaddled horse");
            }
            case CAMEL -> {
                if (vehicle.saddled()) {
                    yield Readiness.ready();
                }
                if (allowAutoEquipGear && safeGear.hasSaddle()) {
                    yield Readiness.needsGear(GearRequirement.EQUIP_SADDLE);
                }
                yield Readiness.rejected("unsaddled camel");
            }
            case HAPPY_GHAST -> {
                if (vehicle.harnessed()) {
                    yield Readiness.ready();
                }
                if (allowAutoEquipGear && safeGear.hasHarness()) {
                    yield Readiness.needsGear(GearRequirement.EQUIP_HARNESS);
                }
                yield Readiness.rejected("unharnessed happy ghast");
            }
            case NAUTILUS -> {
                if (!vehicle.tamed()) {
                    yield Readiness.rejected("untamed nautilus");
                }
                if (vehicle.saddled()) {
                    yield Readiness.ready();
                }
                if (allowAutoEquipGear && safeGear.hasSaddle()) {
                    yield Readiness.needsGear(GearRequirement.EQUIP_SADDLE);
                }
                yield Readiness.rejected("unsaddled nautilus");
            }
            case STRIDER -> {
                if (!safeGear.hasWarpedFungusStick()) {
                    yield Readiness.rejected("missing warped_fungus_on_a_stick");
                }
                if (vehicle.saddled()) {
                    yield Readiness.needsGear(GearRequirement.HOLD_WARPED_FUNGUS_STICK);
                }
                if (allowAutoEquipGear && safeGear.hasSaddle()) {
                    yield Readiness.needsGear(GearRequirement.EQUIP_SADDLE);
                }
                yield Readiness.rejected("unsaddled strider");
            }
            case PIG -> {
                if (!safeGear.hasCarrotStick()) {
                    yield Readiness.rejected("missing carrot_on_a_stick");
                }
                if (vehicle.saddled()) {
                    yield Readiness.needsGear(GearRequirement.HOLD_CARROT_STICK);
                }
                if (allowAutoEquipGear && safeGear.hasSaddle()) {
                    yield Readiness.needsGear(GearRequirement.EQUIP_SADDLE);
                }
                yield Readiness.rejected("unsaddled pig");
            }
            case UNKNOWN -> Readiness.rejected("unknown vehicle");
        };
    }

    /**
     * Scores a usable candidate vehicle for traveling across {@code medium} from {@code playerPos}.
     * Higher scores are better; returns {@code Double.NEGATIVE_INFINITY} if rejected or mismatched by {@code requiredKind}.
     */
    public static double scoreCandidate(
            VehicleSnapshot vehicle,
            Vec3 playerPos,
            TerrainMedium medium,
            VehicleKind requiredKind,
            PlayerRideGear gear,
            boolean allowAutoEquipGear
    ) {
        if (vehicle == null) {
            return Double.NEGATIVE_INFINITY;
        }
        if (requiredKind != null && vehicle.kind() != requiredKind) {
            return Double.NEGATIVE_INFINITY;
        }
        Readiness readiness = evaluateReadiness(vehicle, gear, allowAutoEquipGear);
        if (!readiness.usable()) {
            return Double.NEGATIVE_INFINITY;
        }

        double dist = playerPos != null && vehicle.position() != null
                ? playerPos.distanceTo(vehicle.position())
                : 0.0;
        double score = 100.0 - dist * 1.6;

        // Medium affinity bonuses
        switch (medium != null ? medium : TerrainMedium.LAND) {
            case WATER -> {
                if (vehicle.kind() == VehicleKind.BOAT) score += 60.0;
                else if (vehicle.kind() == VehicleKind.NAUTILUS) score += 50.0;
                else if (vehicle.kind() == VehicleKind.HAPPY_GHAST) score += 45.0;
                else score -= 40.0;
            }
            case ICE -> {
                if (vehicle.kind() == VehicleKind.BOAT) score += 80.0;
                else if (vehicle.kind() == VehicleKind.HAPPY_GHAST) score += 35.0;
                else score -= 10.0;
            }
            case LAVA -> {
                if (vehicle.kind() == VehicleKind.STRIDER) score += 80.0;
                else if (vehicle.kind() == VehicleKind.HAPPY_GHAST) score += 65.0;
                else score -= 80.0;
            }
            case AIR -> {
                if (vehicle.kind() == VehicleKind.HAPPY_GHAST) score += 90.0;
                else score -= 50.0;
            }
            case UNDERWATER -> {
                if (vehicle.kind() == VehicleKind.NAUTILUS) score += 85.0;
                else score -= 60.0;
            }
            case RAIL -> {
                if (vehicle.kind() == VehicleKind.MINECART) score += 75.0;
                else score -= 20.0;
            }
            case LAND -> {
                if (vehicle.kind() == VehicleKind.HORSE) score += 45.0 + vehicle.maxSpeed() * 60.0 + vehicle.jumpStrength() * 12.0;
                else if (vehicle.kind() == VehicleKind.CAMEL) score += 42.0;
                else if (vehicle.kind() == VehicleKind.HAPPY_GHAST) score += 40.0;
                else if (vehicle.kind() == VehicleKind.PIG) score += 20.0;
                else if (vehicle.kind() == VehicleKind.BOAT) score += vehicle.onIce() ? 55.0 : -15.0;
                else if (vehicle.kind() == VehicleKind.STRIDER) score += 5.0;
                else if (vehicle.kind() == VehicleKind.NAUTILUS) score -= 50.0;
            }
        }

        // Prefer already-saddled/harnessed mounts and healthy mounts
        if (readiness.gearRequirement() == GearRequirement.EQUIP_SADDLE
                || readiness.gearRequirement() == GearRequirement.EQUIP_HARNESS) {
            score -= 8.0;
        }
        if (vehicle.maxHealth() > 0.0f) {
            score += (vehicle.health() / vehicle.maxHealth()) * 10.0;
        }
        if (vehicle.controlledByPlayer()) {
            score += 25.0;
        }
        return score;
    }

    /**
     * Picks the highest-scoring usable vehicle from {@code candidates}, or {@code null} if none qualify.
     */
    public static VehicleSnapshot selectBestCandidate(
            List<VehicleSnapshot> candidates,
            Vec3 playerPos,
            TerrainMedium medium,
            VehicleKind requiredKind,
            PlayerRideGear gear,
            boolean allowAutoEquipGear
    ) {
        if (candidates == null || candidates.isEmpty()) {
            return null;
        }
        VehicleSnapshot best = null;
        double bestScore = Double.NEGATIVE_INFINITY;
        for (VehicleSnapshot candidate : candidates) {
            double s = scoreCandidate(candidate, playerPos, medium, requiredKind, gear, allowAutoEquipGear);
            if (s > bestScore) {
                bestScore = s;
                best = candidate;
            }
        }
        return best;
    }
}
