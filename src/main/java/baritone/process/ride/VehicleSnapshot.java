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

import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.animal.camel.Camel;
import net.minecraft.world.entity.animal.equine.AbstractHorse;
import net.minecraft.world.entity.animal.equine.Llama;
import net.minecraft.world.entity.animal.happyghast.HappyGhast;
import net.minecraft.world.entity.animal.nautilus.AbstractNautilus;
import net.minecraft.world.entity.animal.pig.Pig;
import net.minecraft.world.entity.monster.Strider;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.vehicle.boat.AbstractBoat;
import net.minecraft.world.entity.vehicle.boat.AbstractChestBoat;
import net.minecraft.world.entity.vehicle.minecart.AbstractMinecart;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/**
 * Pure immutable snapshot of a rideable vehicle or mount for deterministic classification,
 * route planning, steering control, and headless unit testing.
 */
public record VehicleSnapshot(
        int entityId,
        VehicleKind kind,
        String displayName,
        Vec3 position,
        Vec3 velocity,
        float yaw,
        float pitch,
        double width,
        double height,
        double stepHeight,
        double maxSpeed,
        double jumpStrength,
        float health,
        float maxHealth,
        boolean tamed,
        boolean saddled,
        boolean harnessed,
        boolean sitting,
        boolean baby,
        boolean inWater,
        boolean inLava,
        boolean onGround,
        boolean onIce,
        boolean hasOtherPassenger,
        boolean controlledByPlayer,
        int jumpCooldownTicks,
        boolean dashing,
        boolean hasChest,
        boolean chestHasItems
) {

    /**
     * Estimates maximum clearable jump height in blocks for horses based on MC {@code 26.3}
     * {@code Attributes.JUMP_STRENGTH} (range {@code 0.4..1.0} maps roughly to {@code 1.25..5.25} blocks).
     */
    public double estimatedMaxJumpHeight() {
        if (kind != VehicleKind.HORSE || jumpStrength <= 0.0) {
            return 0.0;
        }
        // Vanilla parabolic apex approximation with gravity 0.08 and drag 0.98:
        // jumpStrength 0.4 -> ~1.25 blocks; 0.7 -> ~3.1 blocks; 1.0 -> ~5.25 blocks.
        return -0.1817584952 * jumpStrength * jumpStrength * jumpStrength
                + 3.689713992 * jumpStrength * jumpStrength
                + 2.128599134 * jumpStrength
                - 0.343930367;
    }

    /**
     * Returns whether the given {@link Entity} is classified as a supported MC {@code 26.3} vehicle/mount.
     */
    public static VehicleKind classifyEntity(Entity entity) {
        if (entity == null) {
            return VehicleKind.UNKNOWN;
        }
        if (entity instanceof AbstractBoat) {
            return VehicleKind.BOAT;
        }
        if (entity instanceof Camel) {
            return VehicleKind.CAMEL;
        }
        if (entity instanceof Llama) {
            // Llamas can be mounted but cannot be steered by a rider.
            return VehicleKind.UNKNOWN;
        }
        if (entity instanceof AbstractHorse) {
            return VehicleKind.HORSE;
        }
        if (entity instanceof HappyGhast) {
            return VehicleKind.HAPPY_GHAST;
        }
        if (entity instanceof AbstractNautilus) {
            return VehicleKind.NAUTILUS;
        }
        if (entity instanceof Strider) {
            return VehicleKind.STRIDER;
        }
        if (entity instanceof Pig) {
            return VehicleKind.PIG;
        }
        if (entity instanceof AbstractMinecart minecart && minecart.isRideable()) {
            return VehicleKind.MINECART;
        }
        return VehicleKind.UNKNOWN;
    }

    /**
     * Builds a live {@link VehicleSnapshot} from a Minecraft {@code 26.3} entity.
     */
    public static VehicleSnapshot fromEntity(Entity entity, Player player) {
        VehicleKind kind = classifyEntity(entity);
        String name = entity.getName() != null ? entity.getName().getString() : kind.canonicalName();
        Vec3 pos = entity.position();
        Vec3 vel = entity.getDeltaMovement();
        float yaw = entity.getYRot();
        float pitch = entity.getXRot();
        double width = entity.getBbWidth();
        double height = entity.getBbHeight();
        double stepHeight = entity.maxUpStep();
        double maxSpeed = 0.25;
        double jumpStrength = 0.0;
        float health = 20.0f;
        float maxHealth = 20.0f;
        boolean tamed = true;
        boolean saddled = true;
        boolean harnessed = false;
        boolean sitting = false;
        boolean baby = false;
        boolean inWater = entity.isInWater();
        boolean inLava = entity.isInLava();
        boolean onGround = entity.onGround();
        boolean onIce = isStandingOnIce(entity);
        boolean hasOtherPassenger = false;
        for (Entity passenger : entity.getPassengers()) {
            if (passenger != player) {
                hasOtherPassenger = true;
                break;
            }
        }
        boolean controlledByPlayer = player != null
                && entity.getControllingPassenger() == player;
        int jumpCooldownTicks = 0;
        boolean dashing = false;
        boolean hasChest = false;
        boolean chestHasItems = false;

        if (entity instanceof LivingEntity living) {
            health = living.getHealth();
            maxHealth = living.getMaxHealth();
            baby = living.isBaby();
            saddled = (living instanceof Mob mob && mob.isSaddled())
                    || !living.getItemBySlot(EquipmentSlot.SADDLE).isEmpty();
            if (living.getAttribute(Attributes.MOVEMENT_SPEED) != null) {
                maxSpeed = living.getAttributeValue(Attributes.MOVEMENT_SPEED);
            }
            if (living.getAttribute(Attributes.JUMP_STRENGTH) != null) {
                jumpStrength = living.getAttributeValue(Attributes.JUMP_STRENGTH);
            }
        }

        if (entity instanceof AbstractBoat boat) {
            tamed = true;
            saddled = true;
            maxSpeed = onIce ? 1.5 : 0.4;
            inWater = inWater || boat.isUnderWater();
            if (boat instanceof AbstractChestBoat chestBoat) {
                hasChest = true;
                for (int i = 0; i < chestBoat.getContainerSize(); i++) {
                    if (!chestBoat.getItem(i).isEmpty()) {
                        chestHasItems = true;
                        break;
                    }
                }
            }
        } else if (entity instanceof Camel camel) {
            tamed = camel.isTamed();
            sitting = camel.isCamelSitting() || camel.isInPoseTransition();
            jumpCooldownTicks = camel.getJumpCooldown();
            dashing = camel.isDashing();
            stepHeight = Math.max(stepHeight, 1.5);
        } else if (entity instanceof AbstractHorse horse) {
            tamed = horse.isTamed();
            stepHeight = Math.max(stepHeight, 1.0);
        } else if (entity instanceof HappyGhast ghast) {
            tamed = !ghast.isBaby();
            harnessed = ghast.isWearingBodyArmor();
            saddled = harnessed;
            sitting = ghast.isOnStillTimeout();
            if (ghast.getAttribute(Attributes.FLYING_SPEED) != null) {
                maxSpeed = ghast.getAttributeValue(Attributes.FLYING_SPEED);
            }
        } else if (entity instanceof AbstractNautilus nautilus) {
            tamed = nautilus.isTame();
            saddled = nautilus.isSaddled();
            jumpCooldownTicks = nautilus.getJumpCooldown();
            dashing = nautilus.isDashing();
        } else if (entity instanceof Strider) {
            tamed = true;
        } else if (entity instanceof Pig) {
            tamed = true;
        } else if (entity instanceof AbstractMinecart) {
            tamed = true;
            saddled = true;
            maxSpeed = 0.4;
        }

        return new VehicleSnapshot(
                entity.getId(),
                kind,
                name,
                pos,
                vel,
                yaw,
                pitch,
                width,
                height,
                stepHeight,
                maxSpeed,
                jumpStrength,
                health,
                maxHealth,
                tamed,
                saddled,
                harnessed,
                sitting,
                baby,
                inWater,
                inLava,
                onGround,
                onIce,
                hasOtherPassenger,
                controlledByPlayer,
                jumpCooldownTicks,
                dashing,
                hasChest,
                chestHasItems
        );
    }

    private static boolean isStandingOnIce(Entity entity) {
        Level level = entity.level();
        if (level == null) {
            return false;
        }
        BlockPos below = BlockPos.containing(entity.getX(), entity.getY() - 0.15, entity.getZ());
        BlockState state = level.getBlockState(below);
        return isIceBlock(state);
    }

    public static boolean isIceBlock(BlockState state) {
        if (state == null) {
            return false;
        }
        return state.is(Blocks.ICE)
                || state.is(Blocks.PACKED_ICE)
                || state.is(Blocks.BLUE_ICE)
                || state.is(Blocks.FROSTED_ICE);
    }
}
