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

package baritone.behavior;

import baritone.api.utils.Rotation;

/**
 * Kinematic slew-rate camera controller with bounded per-tick angular velocity and angular acceleration.
 * Uses exact discrete critically-damped braking ({@code v_brake = (-a + sqrt(a^2 + 8*a*|err|)) / 2})
 * so rotations ease smoothly into targets with zero overshoot or oscillation across the +/-180 degree yaw seam.
 */
public final class SlewRateController {

    private float yawVel;
    private float pitchVel;

    public SlewRateController() {
    }

    private SlewRateController(float yawVel, float pitchVel) {
        this.yawVel = yawVel;
        this.pitchVel = pitchVel;
    }

    public void reset() {
        this.yawVel = 0.0f;
        this.pitchVel = 0.0f;
    }

    public SlewRateController fork() {
        return new SlewRateController(this.yawVel, this.pitchVel);
    }

    public float getYawVelocity() {
        return yawVel;
    }

    public float getPitchVelocity() {
        return pitchVel;
    }

    /**
     * Advances one tick from {@code current} toward {@code desired} subject to maximum angular speed
     * (deg/tick) and acceleration (deg/tick^2).
     */
    public Rotation step(
            Rotation current,
            Rotation desired,
            double maxYawDegPerTick,
            double maxPitchDegPerTick,
            double maxAccelDegPerTickSq
    ) {
        double maxYaw = Math.max(0.1, maxYawDegPerTick);
        double maxPitch = Math.max(0.1, maxPitchDegPerTick);
        double maxAccel = Math.max(0.0, maxAccelDegPerTickSq);

        double errYaw = LookBehavior.shortestAngleDelta(current.getYaw(), desired.getYaw(), true);
        double errPitch = desired.getPitch() - current.getPitch();

        double stepYaw = stepAxis(errYaw, this.yawVel, maxYaw, maxAccel);
        double stepPitch = stepAxis(errPitch, this.pitchVel, maxPitch, maxAccel);

        this.yawVel = (float) stepYaw;
        this.pitchVel = (float) stepPitch;

        float nextYaw = current.getYaw() + (float) stepYaw;
        float nextPitch = Rotation.clampPitch(current.getPitch() + (float) stepPitch);
        return new Rotation(nextYaw, nextPitch);
    }

    /**
     * Pure single-axis kinematic step returning the angular displacement for this tick (degrees).
     */
    static double stepAxis(double error, double prevVel, double maxSpeed, double maxAccel) {
        double absErr = Math.abs(error);
        if (absErr < 1e-4) {
            return 0.0;
        }
        double dir = error > 0.0 ? 1.0 : -1.0;

        if (maxAccel <= 0.0) {
            return dir * Math.min(absErr, maxSpeed);
        }

        // Exact discrete braking velocity: v + (v - a) + ... + 0 = (v^2 + a*v) / (2a) <= |error|
        double vBrake = 0.5 * (-maxAccel + Math.sqrt(maxAccel * maxAccel + 8.0 * maxAccel * absErr));
        double desiredVel = dir * Math.min(maxSpeed, Math.min(absErr, Math.max(0.0, vBrake)));

        // Clamp velocity change by maxAccel per tick
        double minAllowed = prevVel - maxAccel;
        double maxAllowed = prevVel + maxAccel;
        double nextVel = Math.max(minAllowed, Math.min(maxAllowed, desiredVel));

        // Clamp to hard speed limit
        if (nextVel > maxSpeed) {
            nextVel = maxSpeed;
        } else if (nextVel < -maxSpeed) {
            nextVel = -maxSpeed;
        }

        // Guarantee zero overshoot when moving toward the target
        if (nextVel * dir > 0.0 && Math.abs(nextVel) > absErr) {
            nextVel = error;
        }
        return nextVel;
    }
}
