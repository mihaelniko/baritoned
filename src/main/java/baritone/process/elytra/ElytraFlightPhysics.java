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

import baritone.api.utils.BetterBlockPos;
import baritone.api.utils.Rotation;
import baritone.api.utils.RotationUtils;
import net.minecraft.util.Mth;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.phys.Vec3;

import java.util.List;

/**
 * Pure Minecraft 26.3 fall-flying kinematics and flight-control utilities for Elytra 2.0.
 * <p>
 * Keeps physics simulation, distance-based lookahead, corner turn detection, glide-slope energy
 * budgeting, and emergency collision flare logic decoupled from live Minecraft world state so
 * every piece can be verified deterministically in headless tests.
 */
public final class ElytraFlightPhysics {

    public static final double DEFAULT_GRAVITY = 0.08D;
    public static final double SLOW_FALLING_MAX_GRAVITY = 0.01D;
    public static final float EMERGENCY_FLARE_PITCH = -45.0F;
    public static final float TOUCHDOWN_FLARE_PITCH = -30.0F;

    /**
     * Conservative glide ratio (horizontal blocks per vertical block dropped) used when deciding
     * whether potential energy alone suffices to reach a lower flight target without burning a firework.
     */
    private static final double CONSERVATIVE_GLIDE_RATIO = 8.5D;
    private static final double MIN_GLIDE_CRUISE_SPEED = 0.65D;

    private ElytraFlightPhysics() {}

    /**
     * Mirrors MC 26.3 {@code LivingEntity.getEffectiveGravity()}: when falling ({@code vy <= 0}) with
     * Slow Falling active, gravity is capped at {@code 0.01}; otherwise returns {@code baseGravity}.
     */
    public static double effectiveGravity(double baseGravity, double vy, boolean hasSlowFalling) {
        if (vy <= 0.0D && hasSlowFalling) {
            return Math.min(baseGravity, SLOW_FALLING_MAX_GRAVITY);
        }
        return baseGravity;
    }

    /**
     * Convenience wrapper reading live entity gravity attribute and Slow Falling status.
     */
    public static double effectiveGravity(LivingEntity entity) {
        return effectiveGravity(
                entity.getGravity(),
                entity.getDeltaMovement().y,
                entity.hasEffect(MobEffects.SLOW_FALLING)
        );
    }

    /**
     * Advances fall-flying velocity by one tick using standard vanilla gravity and no Slow Falling.
     */
    public static Vec3 step(Vec3 motion, Vec3 lookDirection, float pitch) {
        return step(motion, lookDirection, pitch, DEFAULT_GRAVITY, false);
    }

    /**
     * Advances fall-flying velocity by one tick matching MC 26.3 {@code LivingEntity.updateFallFlyingMovement}.
     * <p>
     * Guards {@code pitchBase2 > 0.0} on the {@code pitchRadians < 0.0} lift branch as well as the glide and
     * alignment branches, preventing the {@code 0.0 / 0.0 = NaN} singularity when pitching straight up ({@code -90°}).
     */
    public static Vec3 step(Vec3 motion, Vec3 lookDirection, float pitch, double baseGravity, boolean hasSlowFalling) {
        double motionX = motion.x;
        double motionY = motion.y;
        double motionZ = motion.z;

        double gravity = effectiveGravity(baseGravity, motionY, hasSlowFalling);
        float pitchRadians = pitch * RotationUtils.DEG_TO_RAD_F;
        double horizLook = Math.sqrt(lookDirection.x * lookDirection.x + lookDirection.z * lookDirection.z);
        double flatMotion = Math.sqrt(motionX * motionX + motionZ * motionZ);
        double lookLength = lookDirection.length();
        double cosPitch = Math.cos(pitchRadians);
        double cosPitchSq = cosPitch * cosPitch * Math.min(1.0D, lookLength / 0.4D);

        motionY += gravity * (-1.0D + cosPitchSq * 0.75D);

        if (motionY < 0.0D && horizLook > 0.0D) {
            double speedModifier = motionY * -0.1D * cosPitchSq;
            motionY += speedModifier;
            motionX += lookDirection.x * speedModifier / horizLook;
            motionZ += lookDirection.z * speedModifier / horizLook;
        }
        if (pitchRadians < 0.0F && horizLook > 0.0D) {
            double upwardLift = flatMotion * (double) (-Mth.sin(pitchRadians)) * 0.04D;
            motionY += upwardLift * 3.2D;
            motionX -= lookDirection.x * upwardLift / horizLook;
            motionZ -= lookDirection.z * upwardLift / horizLook;
        }
        if (horizLook > 0.0D) {
            motionX += (lookDirection.x / horizLook * flatMotion - motionX) * 0.1D;
            motionZ += (lookDirection.z / horizLook * flatMotion - motionZ) * 0.1D;
        }

        motionX *= 0.99F;
        motionY *= 0.98F;
        motionZ *= 0.99F;

        return new Vec3(motionX, motionY, motionZ);
    }

    /**
     * Computes an emergency collision-avoidance flare rotation when no unobstructed pitch or yaw-bank
     * trajectory exists: pitches nose up to {@link #EMERGENCY_FLARE_PITCH} to rapidly bleed horizontal
     * kinetic energy while banking toward {@code openYawOffsetDeg}.
     */
    public static Rotation computeEmergencyFlare(Vec3 motion, float currentYaw, float openYawOffsetDeg) {
        double horizSpeedSq = motion.x * motion.x + motion.z * motion.z;
        float baseYaw = horizSpeedSq > 1e-4D
                ? (float) (Math.toDegrees(Math.atan2(-motion.x, motion.z)))
                : currentYaw;
        return new Rotation(baseYaw + openYawOffsetDeg, EMERGENCY_FLARE_PITCH).normalize();
    }

    /**
     * Resolves a speed-scaled lookahead index along {@code path} based on world-block distance
     * ({@code clamp(horizSpeed * 25.0, 24.0, 96.0)} blocks) rather than a fixed node-index count.
     */
    public static int computeLookaheadIndex(List<BetterBlockPos> path, int playerNear, double horizSpeed) {
        if (path == null || path.isEmpty()) {
            return 0;
        }
        int last = path.size() - 1;
        int start = Mth.clamp(playerNear, 0, last);
        if (start >= last) {
            return last;
        }

        double targetDist = Mth.clamp(horizSpeed * 25.0D, 24.0D, 96.0D);
        double accum = 0.0D;
        int maxSteps = Math.min(last, start + 64);
        int idx = start;
        while (idx < maxSteps && accum < targetDist) {
            BetterBlockPos a = path.get(idx);
            BetterBlockPos b = path.get(idx + 1);
            double dx = b.x - a.x;
            double dy = b.y - a.y;
            double dz = b.z - a.z;
            accum += Math.sqrt(dx * dx + dy * dy + dz * dz);
            idx++;
        }
        return idx;
    }

    /**
     * Computes the maximum horizontal heading change (in degrees, {@code [0, 180]}) along {@code path}
     * within {@code horizonBlocks} ahead of {@code playerNear}. Used to decelerate ahead of sharp bends.
     */
    public static double computeMaxUpcomingTurnAngleDeg(List<BetterBlockPos> path, int playerNear, double horizonBlocks) {
        if (path == null || path.size() < 3) {
            return 0.0D;
        }
        int last = path.size() - 1;
        int start = Mth.clamp(playerNear, 0, last);
        double walked = 0.0D;
        double prevDx = 0.0D;
        double prevDz = 0.0D;
        boolean hasPrev = false;
        double maxAngle = 0.0D;

        for (int i = start; i < last && walked < horizonBlocks; i++) {
            BetterBlockPos a = path.get(i);
            BetterBlockPos b = path.get(i + 1);
            double dx = b.x - a.x;
            double dy = b.y - a.y;
            double dz = b.z - a.z;
            walked += Math.sqrt(dx * dx + dy * dy + dz * dz);

            double horizLen = Math.hypot(dx, dz);
            if (horizLen < 1.0D) {
                continue;
            }
            double ndx = dx / horizLen;
            double ndz = dz / horizLen;
            if (hasPrev) {
                double dot = Mth.clamp(prevDx * ndx + prevDz * ndz, -1.0D, 1.0D);
                double angleDeg = Math.toDegrees(Math.acos(dot));
                if (angleDeg > maxAngle) {
                    maxAngle = angleDeg;
                }
            }
            prevDx = ndx;
            prevDz = ndz;
            hasPrev = true;
        }
        return maxAngle;
    }

    /**
     * Returns {@code true} when fireworks should be conserved because the player has enough altitude
     * surplus and airspeed to glide smoothly down to the target without boost.
     */
    public static boolean shouldConserveFireworkInGlide(
            double playerY,
            double targetY,
            double horizDist,
            double horizSpeed,
            boolean glideCruise,
            boolean conserveFireworks
    ) {
        double altitudeSurplus = playerY - targetY;
        if (conserveFireworks && altitudeSurplus >= 5.0D) {
            return true;
        }
        if (!glideCruise) {
            return false;
        }
        if (altitudeSurplus < 4.0D || horizSpeed < MIN_GLIDE_CRUISE_SPEED) {
            return false;
        }
        return altitudeSurplus * CONSERVATIVE_GLIDE_RATIO >= horizDist;
    }
}
