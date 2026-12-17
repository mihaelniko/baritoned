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
 * During straight non-interacting travel, periodically produces gentle yaw/pitch offsets with a
 * smooth ease-in/ease-out sine envelope anchored to the pre-glance pitch so offsets never integrate
 * cumulatively into the sky or ground. Immediately suppresses whenever an interaction, urgent
 * target, flight, swimming, or riding is active.
 */
public final class HumanGlanceController {

    private static final double MAX_YAW_OFFSET_DEG = 14.0;
    private static final double MIN_PITCH_OFFSET_DEG = -6.0;
    private static final double MAX_PITCH_OFFSET_DEG = 5.0;

    private final ForkableRandom rng;
    private long nextGlanceStartTick = -1L;
    private long glanceStartTick = -1L;
    private long glanceEndTick = -1L;
    private float anchorPitch;
    private boolean hasAnchorPitch;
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
        glanceStartTick = -1L;
        glanceEndTick = -1L;
        anchorPitch = 0.0f;
        hasAnchorPitch = false;
        targetYawOffset = 0.0f;
        targetPitchOffset = 0.0f;
    }

    /**
     * Applies an occasional subtle curiosity glance offset to {@code baseTarget} when
     * {@code allowGlance} is {@code true}. Anchors pitch at glance start and uses a smooth
     * {@code sin(pi * progress)} envelope so pitch never accumulates across ticks and returns
     * smoothly to the anchor when the glance completes.
     */
    public Rotation applyGlance(Rotation baseTarget, long tick, boolean allowGlance) {
        if (baseTarget == null || !allowGlance) {
            glanceStartTick = -1L;
            glanceEndTick = -1L;
            hasAnchorPitch = false;
            return baseTarget;
        }
        if (nextGlanceStartTick < 0L) {
            nextGlanceStartTick = tick + 35L + (long) (rng.nextDouble() * 45.0);
        }
        if (tick >= nextGlanceStartTick && tick > glanceEndTick) {
            long duration = 12L + (long) (rng.nextDouble() * 14.0);
            glanceStartTick = tick;
            glanceEndTick = tick + duration;
            nextGlanceStartTick = glanceEndTick + 50L + (long) (rng.nextDouble() * 70.0);
            anchorPitch = Math.max(-15.0f, Math.min(15.0f, baseTarget.getPitch()));
            hasAnchorPitch = true;
            double yawSign = rng.nextDouble() < 0.5 ? -1.0 : 1.0;
            double yawMag = 3.0 + rng.nextDouble() * (MAX_YAW_OFFSET_DEG - 3.0);
            targetYawOffset = (float) (yawSign * yawMag);
            targetPitchOffset = (float) (MIN_PITCH_OFFSET_DEG + rng.nextDouble() * (MAX_PITCH_OFFSET_DEG - MIN_PITCH_OFFSET_DEG));
        }
        if (tick >= glanceStartTick && tick <= glanceEndTick && glanceEndTick > glanceStartTick) {
            double progress = (double) (tick - glanceStartTick + 1L) / (double) (glanceEndTick - glanceStartTick + 1L);
            // Smooth ease-in and ease-out returning cleanly to 0 at glance end
            double envelope = Math.sin(Math.PI * Math.max(0.0, Math.min(1.0, progress)));
            float yaw = baseTarget.getYaw() + (float) (targetYawOffset * envelope);
            float baseP = hasAnchorPitch ? anchorPitch : Math.max(-15.0f, Math.min(15.0f, baseTarget.getPitch()));
            float pitch = Math.max(-35.0f, Math.min(35.0f, baseP + (float) (targetPitchOffset * envelope)));
            return new Rotation(yaw, pitch);
        }
        hasAnchorPitch = false;
        return baseTarget;
    }

    public boolean isGlancing(long tick) {
        return glanceEndTick >= 0L && tick >= glanceStartTick && tick <= glanceEndTick;
    }
}
