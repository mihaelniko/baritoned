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

package baritone.behavior.human;

import baritone.api.utils.Rotation;
import baritone.behavior.look.ForkableRandom;

/**
 * Pure, deterministic idle curiosity head-glance generator for {@code #human} mode.
 * <p>
 * During straight non-interacting travel, periodically produces gentle yaw/pitch offsets that
 * feed through {@link baritone.behavior.SlewRateController} and mouse-GCD quantization, then
 * smoothly returns to the travel heading. Immediately suppresses whenever an interaction or
 * urgent target is active.
 */
public final class HumanGlanceController {

    private static final double MAX_YAW_OFFSET_DEG = 24.0;
    private static final double MIN_PITCH_OFFSET_DEG = -12.0;
    private static final double MAX_PITCH_OFFSET_DEG = 10.0;

    private final ForkableRandom rng;
    private long nextGlanceStartTick = -1L;
    private long glanceEndTick = -1L;
    private float targetYawOffset;
    private float targetPitchOffset;

    public HumanGlanceController() {
        this(0x5EED_CAFE_B00CL);
    }

    public HumanGlanceController(long seed) {
        this.rng = new ForkableRandom(seed);
    }

    public void reset() {
        nextGlanceStartTick = -1L;
        glanceEndTick = -1L;
        targetYawOffset = 0.0f;
        targetPitchOffset = 0.0f;
    }

    /**
     * Applies an occasional subtle curiosity glance offset to {@code baseTarget} when
     * {@code allowGlance} is {@code true}. Returns {@code baseTarget} unmodified when suppressed
     * or during cooldown between glances.
     */
    public Rotation applyGlance(Rotation baseTarget, long tick, boolean allowGlance) {
        if (baseTarget == null || !allowGlance) {
            glanceEndTick = -1L;
            return baseTarget;
        }
        if (nextGlanceStartTick < 0L) {
            nextGlanceStartTick = tick + 30L + (long) (rng.nextDouble() * 45.0);
        }
        if (tick >= nextGlanceStartTick && tick > glanceEndTick) {
            long duration = 8L + (long) (rng.nextDouble() * 12.0);
            glanceEndTick = tick + duration;
            nextGlanceStartTick = glanceEndTick + 35L + (long) (rng.nextDouble() * 55.0);
            targetYawOffset = (float) ((rng.nextDouble() * 2.0 - 1.0) * MAX_YAW_OFFSET_DEG);
            targetPitchOffset = (float) (MIN_PITCH_OFFSET_DEG + rng.nextDouble() * (MAX_PITCH_OFFSET_DEG - MIN_PITCH_OFFSET_DEG));
        }
        if (tick <= glanceEndTick) {
            float yaw = baseTarget.getYaw() + targetYawOffset;
            float pitch = Math.max(-85.0f, Math.min(85.0f, baseTarget.getPitch() + targetPitchOffset));
            return new Rotation(yaw, pitch);
        }
        return baseTarget;
    }

    public boolean isGlancing(long tick) {
        return glanceEndTick >= 0L && tick <= glanceEndTick;
    }
}
