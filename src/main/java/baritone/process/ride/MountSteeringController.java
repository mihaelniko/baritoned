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

import baritone.api.utils.Rotation;
import net.minecraft.world.phys.Vec3;

/**
 * Pure deterministic steering controllers for every non-boat MC {@code 26.3} mount and vehicle:
 * Horses/Equines, Camels/Camel Husks, Happy Ghasts (3D aerial), Nautiluses (3D underwater),
 * Striders/Pigs (item-steered), and Minecarts.
 */
public final class MountSteeringController {

    private MountSteeringController() {
    }

    /**
     * Horse / Donkey / Mule / SkeletonHorse / ZombieHorse steering with calibrated jump-bar charging.
     */
    public static VehicleControlOutput computeHorseTick(
            VehicleSnapshot horse,
            Vec3 target,
            boolean requiresJump,
            double requiredJumpHeight,
            float currentJumpScale,
            double arrivalDist
    ) {
        if (horse == null || target == null || horse.position() == null) {
            return VehicleControlOutput.IDLE;
        }
        double dx = target.x - horse.position().x;
        double dz = target.z - horse.position().z;
        double horizDist = Math.hypot(dx, dz);
        if (horizDist <= Math.max(0.5, arrivalDist)) {
            return VehicleControlOutput.IDLE;
        }

        float desiredYaw = BoatSteeringController.computeYawTo(dx, dz);
        double yawErr = Math.abs(Rotation.normalizeYaw(desiredYaw - horse.yaw()));
        boolean forward = yawErr <= 70.0;

        boolean jump = false;
        if (requiresJump && horse.onGround() && horizDist <= 4.5 && horizDist >= 0.8 && yawErr <= 40.0) {
            double maxH = Math.max(1.25, horse.estimatedMaxJumpHeight());
            float targetScale = (float) Math.max(0.35, Math.min(0.98, (requiredJumpHeight + 0.35) / maxH));
            // Hold jump while charging below targetScale; release once targetScale is reached so MC executes jump
            jump = currentJumpScale < targetScale;
        }

        return new VehicleControlOutput(
                new Rotation(desiredYaw, 0.0f), false,
                forward, false, false, false,
                jump, false, false
        );
    }

    /**
     * Camel / Camel Husk steering: automatically stands up from sitting pose and triggers calibrated
     * horizontal dashes across ravines/gaps when cooldown is ready.
     */
    public static VehicleControlOutput computeCamelTick(
            VehicleSnapshot camel,
            Vec3 target,
            boolean requiresDash,
            float currentJumpScale,
            boolean allowDash,
            double arrivalDist
    ) {
        if (camel == null || target == null || camel.position() == null) {
            return VehicleControlOutput.IDLE;
        }
        double dx = target.x - camel.position().x;
        double dz = target.z - camel.position().z;
        double horizDist = Math.hypot(dx, dz);
        if (horizDist <= Math.max(0.5, arrivalDist)) {
            return VehicleControlOutput.IDLE;
        }

        float desiredYaw = BoatSteeringController.computeYawTo(dx, dz);
        double yawErr = Math.abs(Rotation.normalizeYaw(desiredYaw - camel.yaw()));

        // Sitting camels refuse to move until stood up via forward/jump input
        if (camel.sitting()) {
            return new VehicleControlOutput(
                    new Rotation(desiredYaw, 0.0f), false,
                    true, false, false, false,
                    false, false, false
            );
        }

        boolean forward = yawErr <= 65.0;
        boolean jump = false;
        if (allowDash && requiresDash && camel.onGround() && !camel.dashing()
                && camel.jumpCooldownTicks() <= 0 && yawErr <= 25.0 && horizDist >= 2.2) {
            // Charge dash bar to >= 0.85, then release to fire full-strength horizontal dash
            jump = currentJumpScale < 0.85f;
        }

        return new VehicleControlOutput(
                new Rotation(desiredYaw, 0.0f), false,
                forward, false, false, false,
                jump, false, false
        );
    }

    /**
     * MC {@code 26.3} Happy Ghast 3D aerial steering controller.
     * Uses verified {@code HappyGhast.getRiddenInput()} kinematics: negative look pitch climbs up,
     * positive look pitch descends, and {@code Input.JUMP} adds {@code +0.5f} pure vertical climb.
     */
    public static VehicleControlOutput computeHappyGhastTick(
            VehicleSnapshot ghast,
            Vec3 target,
            boolean landingForDismount,
            double arrivalDist
    ) {
        if (ghast == null || target == null || ghast.position() == null) {
            return VehicleControlOutput.IDLE;
        }
        if (landingForDismount && ghast.onGround()) {
            return VehicleControlOutput.dismount();
        }

        double dx = target.x - ghast.position().x;
        double dy = target.y - ghast.position().y;
        double dz = target.z - ghast.position().z;
        double horizDist = Math.hypot(dx, dz);
        double dist3d = Math.sqrt(dx * dx + dy * dy + dz * dz);

        if (!landingForDismount && dist3d <= Math.max(1.5, arrivalDist)) {
            return new VehicleControlOutput(
                    new Rotation(ghast.yaw(), 0.0f), false,
                    false, false, false, false,
                    false, false, false
            );
        }

        if (landingForDismount && horizDist <= 2.5) {
            // Descend gently straight down until touching ground before dismounting
            return new VehicleControlOutput(
                    new Rotation(ghast.yaw(), 72.0f), false,
                    true, false, false, false,
                    false, false, false
            );
        }

        float desiredYaw = horizDist > 0.25 ? BoatSteeringController.computeYawTo(dx, dz) : ghast.yaw();
        float desiredPitch = compute3DPitch(dy, Math.max(0.25, horizDist), 65.0f);
        boolean climbBoost = dy > 1.5;
        boolean forward = horizDist > 0.6 || dy < -0.75 || !climbBoost;

        return new VehicleControlOutput(
                new Rotation(desiredYaw, desiredPitch), false,
                forward, false, false, false,
                climbBoost, false, false
        );
    }

    /**
     * MC {@code 26.3} Nautilus / Zombie Nautilus 3D underwater steering controller.
     * Uses pitch-steered 3D swimming plus {@code PlayerRideableJumping} dash bursts on aligned straightaways.
     */
    public static VehicleControlOutput computeNautilusTick(
            VehicleSnapshot nautilus,
            Vec3 target,
            float currentJumpScale,
            boolean allowDash,
            double arrivalDist
    ) {
        if (nautilus == null || target == null || nautilus.position() == null) {
            return VehicleControlOutput.IDLE;
        }
        double dx = target.x - nautilus.position().x;
        double dy = target.y - nautilus.position().y;
        double dz = target.z - nautilus.position().z;
        double horizDist = Math.hypot(dx, dz);
        double dist3d = Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (dist3d <= Math.max(1.0, arrivalDist)) {
            return VehicleControlOutput.IDLE;
        }

        float desiredYaw = horizDist > 0.2 ? BoatSteeringController.computeYawTo(dx, dz) : nautilus.yaw();
        float desiredPitch = compute3DPitch(dy, Math.max(0.2, horizDist), 70.0f);
        double yawErr = Math.abs(Rotation.normalizeYaw(desiredYaw - nautilus.yaw()));

        boolean dashCharge = false;
        if (allowDash && nautilus.inWater() && !nautilus.dashing() && nautilus.jumpCooldownTicks() <= 0
                && dist3d >= 5.5 && yawErr <= 20.0) {
            dashCharge = currentJumpScale < 0.75f;
        }

        return new VehicleControlOutput(
                new Rotation(desiredYaw, desiredPitch), false,
                true, false, false, false,
                dashCharge, false, false
        );
    }

    /**
     * Strider (Warped Fungus on a Stick) &amp; Pig (Carrot on a Stick) yaw steering + periodic boost cadence.
     */
    public static VehicleControlOutput computeItemSteeredTick(
            VehicleSnapshot mount,
            Vec3 target,
            boolean allowBoost,
            boolean boostToolHealthy,
            int boostCooldownTicks,
            double arrivalDist
    ) {
        if (mount == null || target == null || mount.position() == null) {
            return VehicleControlOutput.IDLE;
        }
        double dx = target.x - mount.position().x;
        double dz = target.z - mount.position().z;
        double horizDist = Math.hypot(dx, dz);
        if (horizDist <= Math.max(0.75, arrivalDist)) {
            return VehicleControlOutput.IDLE;
        }

        float desiredYaw = BoatSteeringController.computeYawTo(dx, dz);
        double yawErr = Math.abs(Rotation.normalizeYaw(desiredYaw - mount.yaw()));
        boolean boost = allowBoost && boostToolHealthy && boostCooldownTicks <= 0
                && horizDist >= 5.0 && yawErr <= 22.0;

        return new VehicleControlOutput(
                new Rotation(desiredYaw, 0.0f), false,
                true, false, false, false,
                false, false, boost
        );
    }

    /**
     * Minecart rail steering: pushes forward along tracks and dismounts cleanly upon arrival or derail/stall.
     */
    public static VehicleControlOutput computeMinecartTick(
            VehicleSnapshot cart,
            Vec3 target,
            double arrivalDist,
            int stalledTicks
    ) {
        if (cart == null || target == null || cart.position() == null) {
            return VehicleControlOutput.IDLE;
        }
        double dx = target.x - cart.position().x;
        double dz = target.z - cart.position().z;
        double horizDist = Math.hypot(dx, dz);
        if (horizDist <= Math.max(1.2, arrivalDist) || stalledTicks >= 40) {
            return VehicleControlOutput.dismount();
        }
        float desiredYaw = BoatSteeringController.computeYawTo(dx, dz);
        return new VehicleControlOutput(
                new Rotation(desiredYaw, 0.0f), false,
                true, false, false, false,
                false, false, false
        );
    }

    /**
     * Computes Minecraft 3D look pitch (negative = look UP / climb, positive = look DOWN / dive),
     * clamped to {@code [-maxAbsPitch, +maxAbsPitch]}.
     */
    public static float compute3DPitch(double dy, double horizDist, float maxAbsPitch) {
        float raw = (float) -Math.toDegrees(Math.atan2(dy, horizDist));
        return Math.max(-maxAbsPitch, Math.min(maxAbsPitch, raw));
    }
}
