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
 * Deterministic tank-steering PD controller for Minecraft {@code 26.3} {@code AbstractBoat}
 * (Boats, Chest Boats, Bamboo Rafts, and Chest Rafts) across both water and high-speed Ice/Blue Ice highways.
 * <p>
 * Models MC {@code 26.3}'s {@code AbstractBoat.controlBoat()} physics:
 * <ul>
 *     <li>{@code inputLeft} decrements {@code deltaRotation} by {@code 1.0 deg/tick} (turns counter-clockwise / left)</li>
 *     <li>{@code inputRight} increments {@code deltaRotation} by {@code 1.0 deg/tick} (turns clockwise / right)</li>
 *     <li>{@code deltaRotation} decays by {@code 0.9x} each tick, so predictive derivative damping prevents spin-out</li>
 *     <li>On Ice/Packed Ice/Blue Ice, sharp upcoming corners trigger coasting/braking before overshoot</li>
 * </ul>
 */
public final class BoatSteeringController {

    private static final double YAW_DEADBAND_DEG = 3.5;
    private static final double DERIVATIVE_LEAD_TICKS = 4.5;
    private static final double FORWARD_ALIGN_WATER_DEG = 52.0;
    private static final double FORWARD_ALIGN_ICE_DEG = 30.0;
    private static final double ICE_SHARP_TURN_DEG = 32.0;

    private float lastBoatYaw = Float.NaN;

    public void reset() {
        this.lastBoatYaw = Float.NaN;
    }

    /**
     * Computes one tick of boat tank-steering inputs toward {@code target}, optionally peeking at
     * {@code nextTarget} to decelerate ahead of sharp Ice-highway corners.
     */
    public VehicleControlOutput computeTick(
            VehicleSnapshot boat,
            Vec3 target,
            Vec3 nextTarget,
            boolean onIce,
            boolean iceCornerSlowdown,
            double arrivalDist
    ) {
        if (boat == null || target == null || boat.position() == null) {
            return VehicleControlOutput.IDLE;
        }
        double dx = target.x - boat.position().x;
        double dz = target.z - boat.position().z;
        double horizDist = Math.hypot(dx, dz);

        // Estimate current angular velocity (deg/tick) from successive boat yaw readings
        double omega = Float.isNaN(lastBoatYaw)
                ? 0.0
                : Rotation.normalizeYaw(boat.yaw() - lastBoatYaw);
        lastBoatYaw = boat.yaw();

        if (horizDist <= Math.max(0.5, arrivalDist)) {
            double horizSpeed = Math.hypot(boat.velocity().x, boat.velocity().z);
            // Gently counter forward drift when docking
            boolean brake = horizSpeed > 0.18;
            return new VehicleControlOutput(
                    new Rotation(boat.yaw(), 0.0f), false,
                    false, brake, false, false, false, false, false
            );
        }

        float desiredYaw = computeYawTo(dx, dz);
        double yawErr = Rotation.normalizeYaw(desiredYaw - boat.yaw());

        // PD angular controller with derivative damping so boat stops rotating smoothly onto desiredYaw
        double predictedErr = yawErr - omega * DERIVATIVE_LEAD_TICKS;
        boolean turnRight = predictedErr > YAW_DEADBAND_DEG;
        boolean turnLeft = predictedErr < -YAW_DEADBAND_DEG;

        double horizSpeed = Math.hypot(boat.velocity().x, boat.velocity().z);
        double absErr = Math.abs(yawErr);

        boolean iceBraking = false;
        if (onIce && iceCornerSlowdown && nextTarget != null) {
            double cornerDeg = computeCornerAngleDeg(boat.position(), target, nextTarget);
            double brakeDist = Math.max(3.5, horizSpeed * 9.0 + 2.5);
            if (cornerDeg >= ICE_SHARP_TURN_DEG && horizDist <= brakeDist && horizSpeed > 0.45) {
                iceBraking = true;
            }
        }

        double maxForwardErr = onIce ? FORWARD_ALIGN_ICE_DEG : FORWARD_ALIGN_WATER_DEG;
        boolean forward = !iceBraking && absErr <= maxForwardErr;
        boolean back = iceBraking || (absErr > 125.0 && horizSpeed > 0.25 && horizDist < 4.0);

        // Gently keep camera aligned with travel heading for clean visuals/visibility
        Rotation cameraLook = new Rotation(desiredYaw, 6.0f);
        return new VehicleControlOutput(
                cameraLook, false,
                forward, back, turnLeft, turnRight,
                false, false, false
        );
    }

    /**
     * Pure Minecraft horizontal yaw angle (in degrees) pointing along {@code (dx, dz)}:
     * {@code +Z = 0}, {@code +X = -90}, {@code -X = +90}, {@code -Z = ±180}.
     */
    public static float computeYawTo(double dx, double dz) {
        return (float) Math.toDegrees(Math.atan2(-dx, dz));
    }

    /**
     * Computes the turn deflection angle in degrees ({@code 0..180}) between segment {@code (from -> mid)}
     * and {@code (mid -> next)}.
     */
    public static double computeCornerAngleDeg(Vec3 from, Vec3 mid, Vec3 next) {
        double ax = mid.x - from.x;
        double az = mid.z - from.z;
        double bx = next.x - mid.x;
        double bz = next.z - mid.z;
        double lenA = Math.hypot(ax, az);
        double lenB = Math.hypot(bx, bz);
        if (lenA < 1e-4 || lenB < 1e-4) {
            return 0.0;
        }
        double dot = (ax * bx + az * bz) / (lenA * lenB);
        dot = Math.max(-1.0, Math.min(1.0, dot));
        return Math.toDegrees(Math.acos(dot));
    }
}
