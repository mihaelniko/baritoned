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

import baritone.api.utils.Rotation;
import net.minecraft.util.Mth;
import net.minecraft.world.item.BowItem;
import net.minecraft.world.phys.Vec3;

/**
 * Pure MC {@code 26.3} ballistic trajectory & velocity-lead solver for Bows, Crossbows,
 * and direct entity aiming.
 * <p>
 * Models Minecraft arrow physics ({@code g = 0.05} blocks/tick², drag {@code 0.99}/tick,
 * launch speed {@code 3.0 * power} for bows and {@code 3.15} for crossbows) using iterative
 * fixed-point time-of-flight convergence.
 */
public final class BallisticsSolver {

    public static final double ARROW_GRAVITY = 0.05;
    public static final double ARROW_DRAG = 0.99;
    public static final double BOW_MAX_SPEED = 3.0;
    public static final double CROSSBOW_SPEED = 3.15;
    private static final double MAX_LEAD_TICKS = 22.0;

    private BallisticsSolver() {
    }

    /**
     * Computes direct straight-line aim {@link Rotation} (yaw, pitch in degrees) from {@code eye}
     * to {@code target}.
     */
    public static Rotation calcDirectAim(Vec3 eye, Vec3 target) {
        double dx = target.x - eye.x;
        double dy = target.y - eye.y;
        double dz = target.z - eye.z;
        double horiz = Math.hypot(dx, dz);
        float yaw = (float) (Mth.atan2(dz, dx) * (180.0 / Math.PI) - 90.0);
        float pitch = (float) -(Mth.atan2(dy, Math.max(1e-6, horiz)) * (180.0 / Math.PI));
        return new Rotation(Mth.wrapDegrees(yaw), Mth.clamp(pitch, -89.5f, 89.5f));
    }

    /**
     * Computes launch velocity (blocks/tick) for a Bow drawn for {@code drawTicks}.
     */
    public static double bowLaunchSpeed(int drawTicks) {
        float power = BowItem.getPowerForTime(Math.max(1, drawTicks));
        return Math.max(0.3, BOW_MAX_SPEED * power);
    }

    /**
     * Recommends the minimum draw duration (in ticks, {@code 10..20}) for a Bow at {@code distance}
     * blocks so close threats get fast shots while distant targets get full velocity.
     */
    public static int recommendedBowDrawTicks(double distance) {
        if (distance <= 8.0) {
            return 12;
        }
        if (distance <= 15.0) {
            return 16;
        }
        return 20;
    }

    /**
     * Solves gravity-compensated, velocity-leading projectile aim {@link Rotation} for an arrow
     * launched from {@code shooterEye} at initial speed {@code launchSpeed} toward a target at
     * {@code targetAimPos} moving with velocity {@code targetVelocity} (blocks/tick).
     */
    public static Rotation solveArrowAim(
            Vec3 shooterEye,
            Vec3 targetAimPos,
            Vec3 targetVelocity,
            double launchSpeed
    ) {
        if (shooterEye == null || targetAimPos == null) {
            return new Rotation(0.0f, 0.0f);
        }
        double v = Math.max(0.5, launchSpeed);
        Vec3 vel = targetVelocity != null ? targetVelocity : Vec3.ZERO;

        // Iterative fixed-point lead: 3 iterations converge to < 0.05 block error across 5..50 blocks
        Vec3 predicted = targetAimPos;
        double flightTicks = 0.0;
        for (int iter = 0; iter < 3; iter++) {
            double dx = predicted.x - shooterEye.x;
            double dy = predicted.y - shooterEye.y;
            double dz = predicted.z - shooterEye.z;
            double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);
            // Account for slight drag slowdown over flight
            double avgSpeed = v * Math.max(0.75, 1.0 - 0.0045 * (dist / v));
            flightTicks = Math.min(MAX_LEAD_TICKS, dist / Math.max(0.5, avgSpeed));
            // Lead full horizontal velocity and damped vertical velocity (avoid wild jumps on bouncing mobs)
            predicted = new Vec3(
                    targetAimPos.x + vel.x * flightTicks,
                    targetAimPos.y + vel.y * flightTicks * 0.45,
                    targetAimPos.z + vel.z * flightTicks
            );
        }

        double dx = predicted.x - shooterEye.x;
        double dy = predicted.y - shooterEye.y;
        double dz = predicted.z - shooterEye.z;
        double horiz = Math.hypot(dx, dz);
        float yaw = (float) (Mth.atan2(dz, dx) * (180.0 / Math.PI) - 90.0);

        if (horiz < 1e-3) {
            return new Rotation(Mth.wrapDegrees(yaw), dy >= 0 ? -89.0f : 89.0f);
        }

        // Exact closed-form discrete Minecraft drag+gravity trajectory solver:
        // Given S(t) = (1 - d^t)/(1 - d) = horiz / (v * cos(theta)),
        // exact height after t ticks is: y(t) = horiz * tan(theta) - g * (t - S) / (1 - d).
        double oneMinusD = 1.0 - ARROW_DRAG;
        double lnD = Math.log(ARROW_DRAG);
        double theta = Math.atan2(dy, horiz);
        for (int iter = 0; iter < 6; iter++) {
            double cosT = Math.max(0.15, Math.cos(theta));
            double s = horiz / (v * cosT);
            double dragTerm = oneMinusD * s;
            if (dragTerm >= 0.95) {
                theta = Math.PI / 4.0;
                break;
            }
            double t = Math.log(1.0 - dragTerm) / lnD;
            double drop = ARROW_GRAVITY * (t - s) / oneMinusD;
            theta = Math.atan2(dy + drop, horiz);
        }
        float pitch = (float) -Math.toDegrees(theta);
        return new Rotation(Mth.wrapDegrees(yaw), Mth.clamp(pitch, -89.0f, 89.0f));
    }

    /**
     * Simulates discrete Minecraft arrow tick integration (with continuous segment ray-closest
     * check matching Minecraft's per-tick raycast) for a given launch {@link Rotation} and speed.
     */
    public static Vec3 simulateClosestPoint(
            Vec3 origin,
            Rotation aim,
            double launchSpeed,
            Vec3 targetPoint,
            int maxTicks
    ) {
        double yawRad = Math.toRadians(aim.getYaw());
        double pitchRad = Math.toRadians(aim.getPitch());
        double vx = -Math.sin(yawRad) * Math.cos(pitchRad) * launchSpeed;
        double vy = -Math.sin(pitchRad) * launchSpeed;
        double vz = Math.cos(yawRad) * Math.cos(pitchRad) * launchSpeed;

        Vec3 pos = origin;
        Vec3 best = pos;
        double bestDistSq = pos.distanceToSqr(targetPoint);

        for (int t = 0; t < maxTicks; t++) {
            Vec3 next = new Vec3(pos.x + vx, pos.y + vy, pos.z + vz);
            Vec3 seg = next.subtract(pos);
            double segLenSq = seg.lengthSqr();
            Vec3 closestOnSeg = pos;
            if (segLenSq > 1e-9) {
                double u = Mth.clamp(targetPoint.subtract(pos).dot(seg) / segLenSq, 0.0, 1.0);
                closestOnSeg = pos.add(seg.scale(u));
            }
            double dSq = closestOnSeg.distanceToSqr(targetPoint);
            if (dSq < bestDistSq) {
                bestDistSq = dSq;
                best = closestOnSeg;
            }
            pos = next;
            vx *= ARROW_DRAG;
            vy = vy * ARROW_DRAG - ARROW_GRAVITY;
            vz *= ARROW_DRAG;
        }
        return best;
    }
}
