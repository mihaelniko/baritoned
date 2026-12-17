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

import baritone.Baritone;
import baritone.api.Settings;
import baritone.api.behavior.ILookBehavior;
import baritone.api.behavior.look.IAimProcessor;
import baritone.api.behavior.look.ITickableAimProcessor;
import baritone.api.event.events.*;
import baritone.api.event.events.type.EventState;
import baritone.api.utils.IPlayerContext;
import baritone.api.utils.Rotation;
import baritone.behavior.human.HumanGlanceController;
import baritone.behavior.look.ForkableRandom;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Optional;

public final class LookBehavior extends Behavior implements ILookBehavior {

    private static final int SLEW_RESET_GRACE_TICKS = 3;
    private static final float LEVEL_PITCH_MIN = -12.0f;
    private static final float LEVEL_PITCH_MAX = 14.0f;
    private static final float LEVEL_PITCH_TARGET_FROM_UP = -6.0f;
    private static final float LEVEL_PITCH_TARGET_FROM_DOWN = 6.0f;

    /**
     * The current look target, may be {@code null}.
     */
    private Target target;

    /**
     * The rotation known to the server. Returned by {@link #getEffectiveRotation()} for use in {@link IPlayerContext}.
     */
    private Rotation serverRotation;

    /**
     * The last player rotation. Used to restore the player's angle when using free look.
     *
     * @see Settings#freeLook
     */
    private Rotation prevRotation;

    /**
     * Saved user camera angle before a temporary CLIENT-mode blockInteract under freeLook=true,
     * so finishing a block break/place restores the user's free-look angle instead of stranding
     * the camera staring straight up or down.
     */
    private Rotation savedFreeLookRotation;
    private Rotation lastWrittenClientRotation;

    private final AimProcessor processor;
    private final SlewRateController slewController;
    private final HumanGlanceController glanceController;
    private Rotation resolvedTickRotation;
    private Rotation resolvedMoveRotation;
    private Rotation lastSlewedRotation;
    private long lookTickCounter;
    private long targetSetTick = Long.MIN_VALUE;
    private int nullTargetTicks;

    private final Deque<Float> smoothYawBuffer;
    private final Deque<Float> smoothPitchBuffer;

    public LookBehavior(Baritone baritone) {
        super(baritone);
        this.processor = new AimProcessor(baritone.getPlayerContext());
        this.slewController = new SlewRateController();
        this.glanceController = new HumanGlanceController();
        this.smoothYawBuffer = new ArrayDeque<>();
        this.smoothPitchBuffer = new ArrayDeque<>();
    }

    @Override
    public void updateTarget(Rotation rotation, boolean blockInteract) {
        updateTarget(rotation, blockInteract, false);
    }

    /**
     * Pure same-tick urgent-aim guard: prevents non-urgent pathing {@code Movement} calls (e.g.
     * {@code MovementAscend} / {@code MovementTraverse} finishing a mid-jump step on
     * {@code safeToCancel == false}) from overwriting an urgent combat/safety Shield, MLG, or
     * deflect aim set earlier during {@code preTick()} on the exact same game tick!
     */
    public static boolean shouldPreserveSameTickUrgentTarget(
            boolean existingUrgent,
            long existingSetTick,
            long currentTick,
            boolean incomingUrgent
    ) {
        return existingUrgent && existingSetTick == currentTick && !incomingUrgent;
    }

    @Override
    public void updateTarget(Rotation rotation, boolean blockInteract, boolean urgent) {
        if (rotation == null || !Float.isFinite(rotation.getYaw()) || !Float.isFinite(rotation.getPitch())) {
            return;
        }
        if (this.target != null
                && shouldPreserveSameTickUrgentTarget(this.target.urgent, this.targetSetTick, this.lookTickCounter, urgent)) {
            return;
        }
        this.target = new Target(rotation.clamp(), Target.Mode.resolve(ctx, blockInteract, urgent), urgent, blockInteract);
        this.targetSetTick = this.lookTickCounter;
        this.resolvedTickRotation = null;
        this.resolvedMoveRotation = null;
        this.nullTargetTicks = 0;
    }

    /**
     * Returns whether current effective rotation has converged within {@code toleranceDeg} of the
     * active target (or {@code true} if no target is active, or the target is urgent outside {@code #human} mode).
     */
    public boolean isAimSettled(double toleranceDeg) {
        if (this.target == null || (this.target.urgent && !Baritone.settings().humanMode.value)) {
            return true;
        }
        Rotation current = currentAimRotation();
        return isWithinTolerance(current, this.target.rotation, toleranceDeg);
    }

    /**
     * Computes effective kinematic slew bounds {@code {maxYaw, maxPitch, maxAccel}} for a tick.
     * Under {@code #human} mode, urgent reactions use faster human reflex bounds instead of
     * teleporting instantaneously.
     */
    public static double[] resolveEffectiveSlewBounds(
            boolean humanMode,
            boolean urgent,
            double maxYaw,
            double maxPitch,
            double maxAccel
    ) {
        if (humanMode && urgent) {
            return new double[]{
                    Math.min(55.0, Math.max(maxYaw, maxYaw * 1.8)),
                    Math.min(45.0, Math.max(maxPitch, maxPitch * 1.8)),
                    maxAccel > 0.0 ? Math.min(35.0, maxAccel * 2.0) : 0.0
            };
        }
        return new double[]{maxYaw, maxPitch, maxAccel};
    }

    private Rotation currentAimRotation() {
        if (this.target != null && this.target.mode == Target.Mode.SERVER) {
            if (this.lastSlewedRotation != null) {
                return this.lastSlewedRotation;
            }
            if (this.serverRotation != null) {
                return this.serverRotation;
            }
        } else if (this.lastSlewedRotation != null && Baritone.settings().slewRateAiming.value) {
            return this.lastSlewedRotation;
        }
        return ctx.playerRotations();
    }

    /**
     * Pure angular convergence check (shortest-arc yaw + pitch Euclidean error).
     */
    public static boolean isWithinTolerance(Rotation current, Rotation desired, double toleranceDeg) {
        if (current == null || desired == null) {
            return true;
        }
        double dYaw = shortestAngleDelta(current.getYaw(), desired.getYaw(), true);
        double dPitch = desired.getPitch() - current.getPitch();
        return Math.hypot(dYaw, dPitch) <= Math.max(0.0, toleranceDeg);
    }

    private boolean canApplyIdleGlance(Settings settings) {
        if (!settings.humanMode.value
                || !settings.humanIdleGlances.value
                || !settings.slewRateAiming.value
                || this.target.urgent
                || this.target.blockInteract) {
            return false;
        }
        if (ctx.player() == null) {
            return false;
        }
        return !ctx.player().isFallFlying()
                && !ctx.player().isSwimming()
                && !ctx.player().isPassenger();
    }

    private boolean isNeutralTravelPitch(Rotation desired, Rotation current) {
        if (this.target.blockInteract || this.target.urgent) {
            return false;
        }
        if (ctx.player() != null && (ctx.player().isFallFlying() || ctx.player().isSwimming() || ctx.player().isPassenger())) {
            return false;
        }
        return Math.abs(desired.getPitch() - current.getPitch()) < 1e-3f
                || (ctx.player() != null && Math.abs(desired.getPitch() - ctx.player().getXRot()) < 1e-3f);
    }

    private Rotation applySmoothHorizonRecovery(Rotation desired, Rotation current) {
        if (!isNeutralTravelPitch(desired, current)) {
            return desired;
        }
        float p = current.getPitch();
        if (p < LEVEL_PITCH_MIN) {
            return desired.withPitch(LEVEL_PITCH_TARGET_FROM_UP);
        }
        if (p > LEVEL_PITCH_MAX) {
            return desired.withPitch(LEVEL_PITCH_TARGET_FROM_DOWN);
        }
        return desired;
    }

    /**
     * Resolves the movement/travel rotation for this tick (without idle visual glance offsets so
     * curiosity glances never push the player off bridges, ledges, or parkour jumps).
     */
    private Rotation resolveMoveRotation() {
        if (this.resolvedMoveRotation != null) {
            return this.resolvedMoveRotation;
        }
        Rotation desired = this.target.rotation;
        Settings settings = Baritone.settings();
        Rotation current = currentAimRotation();
        if (settings.slewRateAiming.value && !(this.target.urgent && settings.slewUrgentBypass.value && !settings.humanMode.value)) {
            Rotation travelDesired = applySmoothHorizonRecovery(desired, current);
            double[] bounds = resolveEffectiveSlewBounds(
                    settings.humanMode.value,
                    this.target.urgent,
                    settings.slewMaxYawDegPerTick.value,
                    settings.slewMaxPitchDegPerTick.value,
                    settings.slewMaxAccelDegPerTickSq.value
            );
            // Fork slew state so computing travel heading never double-advances slew velocity
            Rotation stepped = this.slewController.fork().step(current, travelDesired, bounds[0], bounds[1], bounds[2]);
            this.resolvedMoveRotation = stepped;
        } else {
            this.resolvedMoveRotation = desired;
        }
        return this.resolvedMoveRotation;
    }

    private Rotation resolveTargetRotation() {
        if (this.resolvedTickRotation != null) {
            return this.resolvedTickRotation;
        }
        Rotation desired = this.target.rotation;
        Settings settings = Baritone.settings();
        Rotation current = currentAimRotation();
        boolean allowGlance = canApplyIdleGlance(settings);
        boolean isGlancingNow = false;

        if (settings.slewRateAiming.value) {
            // Pull pitch smoothly back toward horizon during normal walking before applying glance or slew
            desired = applySmoothHorizonRecovery(desired, current);
            if (allowGlance) {
                desired = this.glanceController.applyGlance(desired, this.lookTickCounter, true);
                isGlancingNow = this.glanceController.isGlancing(this.lookTickCounter);
            } else {
                this.glanceController.applyGlance(desired, this.lookTickCounter, false);
            }

            if (this.target.urgent && settings.slewUrgentBypass.value && !settings.humanMode.value) {
                this.slewController.reset();
                this.lastSlewedRotation = desired;
            } else {
                double[] bounds = resolveEffectiveSlewBounds(
                        settings.humanMode.value,
                        this.target.urgent,
                        settings.slewMaxYawDegPerTick.value,
                        settings.slewMaxPitchDegPerTick.value,
                        settings.slewMaxAccelDegPerTickSq.value
                );
                desired = this.slewController.step(
                        current,
                        desired,
                        bounds[0],
                        bounds[1],
                        bounds[2]
                );
                this.lastSlewedRotation = desired;
            }
            // Quantize cleanly to mouse GCD without injecting unfiltered per-tick white noise on top of slew
            Rotation quantized = this.processor.quantizeOnly(current, desired);
            this.lastSlewedRotation = quantized;
            this.resolvedTickRotation = quantized;
            if (!isGlancingNow) {
                this.resolvedMoveRotation = quantized;
            }
            return this.resolvedTickRotation;
        }

        this.glanceController.applyGlance(desired, this.lookTickCounter, false);
        this.slewController.reset();
        this.lastSlewedRotation = null;
        // During blockInteract, suppress randomLooking113 jitter so the crosshair stays rock-steady on blocks
        this.resolvedTickRotation = this.target.blockInteract
                ? this.processor.quantizeOnly(ctx.playerRotations(), desired)
                : this.processor.peekRotation(desired);
        this.resolvedMoveRotation = this.resolvedTickRotation;
        return this.resolvedTickRotation;
    }

    @Override
    public IAimProcessor getAimProcessor() {
        return this.processor;
    }

    @Override
    public void onTick(TickEvent event) {
        if (event.getType() == TickEvent.Type.IN) {
            this.lookTickCounter++;
            this.processor.tick();
        }
    }

    @Override
    public void onPlayerUpdate(PlayerUpdateEvent event) {

        if (this.target == null) {
            if (event.getState() == EventState.POST) {
                maybeRestoreFreeLookAfterInteract();
                if (++this.nullTargetTicks > SLEW_RESET_GRACE_TICKS) {
                    this.slewController.reset();
                    this.lastSlewedRotation = null;
                    this.smoothYawBuffer.clear();
                    this.smoothPitchBuffer.clear();
                }
                this.resolvedTickRotation = null;
                this.resolvedMoveRotation = null;
            }
            return;
        }

        switch (event.getState()) {
            case PRE: {
                if (this.target.mode == Target.Mode.NONE) {
                    maybeRestoreFreeLookAfterInteract();
                    // Just return for PRE, we still want to set target to null on POST
                    return;
                }

                // If transitioning from freeLook SERVER/NONE into temporary CLIENT blockInteract,
                // save the user's camera angle so we restore it once blockInteract finishes.
                if (this.target.mode == Target.Mode.CLIENT
                        && this.target.blockInteract
                        && Baritone.settings().freeLook.value
                        && !Baritone.settings().blockFreeLook.value
                        && !Baritone.settings().humanMode.value
                        && ctx.player() != null
                        && !ctx.player().isFallFlying()) {
                    if (this.savedFreeLookRotation == null) {
                        this.savedFreeLookRotation = new Rotation(ctx.player().getYRot(), ctx.player().getXRot());
                    }
                } else if (this.target.mode == Target.Mode.SERVER) {
                    maybeRestoreFreeLookAfterInteract();
                }

                // Preserve earlier prevRotation captured by applyRidingRotation() before entity ticks
                if (this.prevRotation == null) {
                    this.prevRotation = new Rotation(ctx.player().getYRot(), ctx.player().getXRot());
                }
                final Rotation actual = resolveTargetRotation();
                ctx.player().setYRot(actual.getYaw());
                ctx.player().setXRot(actual.getPitch());
                if (this.target.mode == Target.Mode.CLIENT) {
                    this.lastWrittenClientRotation = actual;
                }
                break;
            }
            case POST: {
                // Reset the player's rotations back to their original values
                if (this.prevRotation != null) {
                    int maxSmoothTicks = Math.max(1, Baritone.settings().smoothLookTicks.value);
                    Rotation emitted = this.resolvedTickRotation != null ? this.resolvedTickRotation : this.target.rotation;
                    this.smoothYawBuffer.addLast(emitted.getYaw());
                    while (this.smoothYawBuffer.size() > maxSmoothTicks) {
                        this.smoothYawBuffer.removeFirst();
                    }
                    this.smoothPitchBuffer.addLast(emitted.getPitch());
                    while (this.smoothPitchBuffer.size() > maxSmoothTicks) {
                        this.smoothPitchBuffer.removeFirst();
                    }
                    if (this.target.mode == Target.Mode.SERVER) {
                        ctx.player().setYRot(this.prevRotation.getYaw());
                        ctx.player().setXRot(this.prevRotation.getPitch());
                    } else if (ctx.player().isFallFlying()
                            ? Baritone.settings().elytraSmoothLook.value
                            : (Baritone.settings().smoothLook.value && !Baritone.settings().slewRateAiming.value)) {
                        // Wrap averaged yaw continuously relative to prevRotation so +/-180 crossings never spin 360 deg
                        float avgYaw = averageYawCircular(this.smoothYawBuffer, this.prevRotation.getYaw());
                        float continuousYaw = this.prevRotation.getYaw()
                                + shortestAngleDelta(this.prevRotation.getYaw(), avgYaw, true);
                        ctx.player().setYRot(continuousYaw);
                        if (ctx.player().isFallFlying()) {
                            ctx.player().setXRot(averagePitch(this.smoothPitchBuffer, this.prevRotation.getPitch()));
                        }
                    }
                    this.prevRotation = null;
                }
                // The target is done being used for this game tick, so it can be invalidated
                this.target = null;
                this.targetSetTick = Long.MIN_VALUE;
                this.resolvedTickRotation = null;
                this.resolvedMoveRotation = null;
                break;
            }
            default:
                break;
        }
    }

    private void maybeRestoreFreeLookAfterInteract() {
        if (this.savedFreeLookRotation == null) {
            return;
        }
        if (ctx.player() != null
                && Baritone.settings().freeLook.value
                && !Baritone.settings().humanMode.value) {
            // Only restore if the user didn't manually move the mouse away from our last written angle
            boolean userMovedMouse = this.lastWrittenClientRotation != null
                    && !isWithinTolerance(
                            new Rotation(ctx.player().getYRot(), ctx.player().getXRot()),
                            this.lastWrittenClientRotation,
                            2.5);
            if (!userMovedMouse) {
                float restoreYaw = ctx.player().getYRot()
                        + shortestAngleDelta(ctx.player().getYRot(), this.savedFreeLookRotation.getYaw(), true);
                ctx.player().setYRot(restoreYaw);
                ctx.player().setXRot(this.savedFreeLookRotation.getPitch());
            }
        }
        this.savedFreeLookRotation = null;
        this.lastWrittenClientRotation = null;
    }

    @Override
    public void onSendPacket(PacketEvent event) {
        if (event.getState() != EventState.POST || !(event.getPacket() instanceof ServerboundMovePlayerPacket)) {
            return;
        }

        final ServerboundMovePlayerPacket packet = (ServerboundMovePlayerPacket) event.getPacket();
        if (packet instanceof ServerboundMovePlayerPacket.Rot || packet instanceof ServerboundMovePlayerPacket.PosRot) {
            this.serverRotation = new Rotation(packet.getYRot(0.0f), packet.getXRot(0.0f));
        }
    }

    @Override
    public void onWorldEvent(WorldEvent event) {
        this.serverRotation = null;
        this.target = null;
        this.targetSetTick = Long.MIN_VALUE;
        this.prevRotation = null;
        this.savedFreeLookRotation = null;
        this.lastWrittenClientRotation = null;
        this.resolvedTickRotation = null;
        this.resolvedMoveRotation = null;
        this.lastSlewedRotation = null;
        this.nullTargetTicks = 0;
        this.slewController.reset();
        this.glanceController.reset();
        this.smoothYawBuffer.clear();
        this.smoothPitchBuffer.clear();
    }

    public void pig() {
        applyRidingRotation();
    }

    /**
     * Applies the current tick's resolved yaw and pitch to the local player while riding a vehicle or mount.
     * Preserves {@link #prevRotation} so {@link PlayerUpdateEvent} ({@code POST}) restores camera rotations
     * cleanly under {@code freeLook} and updates {@code smoothLook} buffers.
     * Safe to invoke both before entity ticking (zero-tick-lag mount control) and inside {@code rideTick}.
     */
    public void applyRidingRotation() {
        if (this.target != null && this.target.mode != Target.Mode.NONE && ctx.player() != null) {
            if (this.prevRotation == null) {
                this.prevRotation = new Rotation(ctx.player().getYRot(), ctx.player().getXRot());
            }
            final Rotation actual = resolveTargetRotation();
            ctx.player().setYRot(actual.getYaw());
            ctx.player().setXRot(actual.getPitch());
        }
    }

    public Optional<Rotation> getEffectiveRotation() {
        boolean isFallFlying = ctx.player() != null && ctx.player().isFallFlying();
        if (Baritone.settings().humanMode.value && !isFallFlying) {
            // In #human mode, Target.Mode always resolves to CLIENT so visual camera & server rotation stay unified
            return Optional.empty();
        }
        if (shouldUseServerRotation(
                Baritone.settings().freeLook.value,
                Baritone.settings().elytraFreeLook.value,
                isFallFlying)) {
            return Optional.ofNullable(this.serverRotation);
        }
        // If freeLook isn't on, just defer to the player's actual rotations
        return Optional.empty();
    }

    static boolean shouldUseServerRotation(boolean freeLook, boolean elytraFreeLook, boolean isFallFlying) {
        return freeLook || (isFallFlying && elytraFreeLook);
    }

    @Override
    public void onPlayerRotationMove(RotationMoveEvent event) {
        if (this.target != null) {
            // Use travel rotation (excluding visual curiosity glance offset) so glances never veer off ledges
            final Rotation actual = resolveMoveRotation();
            event.setYaw(actual.getYaw());
            event.setPitch(actual.getPitch());
        }
    }

    static float averageYawCircular(Deque<Float> buffer, float fallback) {
        if (buffer.isEmpty()) {
            return fallback;
        }
        double sumSin = 0.0;
        double sumCos = 0.0;
        for (float yaw : buffer) {
            double rad = Math.toRadians(yaw);
            sumSin += Math.sin(rad);
            sumCos += Math.cos(rad);
        }
        if (sumSin * sumSin + sumCos * sumCos < 1e-12) {
            return fallback;
        }
        return (float) Math.toDegrees(Math.atan2(sumSin, sumCos));
    }

    static float averagePitch(Deque<Float> buffer, float fallback) {
        if (buffer.isEmpty()) {
            return fallback;
        }
        double sum = 0.0;
        for (float pitch : buffer) {
            sum += pitch;
        }
        return (float) (sum / buffer.size());
    }

    static float shortestAngleDelta(float current, float target, boolean wrapYaw) {
        final float raw = target - current;
        return wrapYaw ? Rotation.normalizeYaw(raw) : raw;
    }

    static float calculateMouseMove(float current, float target, boolean wrapYaw, double sensitivity) {
        final float delta = shortestAngleDelta(current, target, wrapYaw);
        final double deltaPx = angleToMouse(delta, sensitivity);
        return current + mouseToAngle(deltaPx, sensitivity);
    }

    private static double angleToMouse(float angleDelta, double sensitivity) {
        final float minAngleChange = mouseToAngle(1, sensitivity);
        return Math.round(angleDelta / minAngleChange);
    }

    private static float mouseToAngle(double mouseDelta, double sensitivity) {
        // casting float literals to double gets us the precise values used by mc
        final double f = sensitivity * (double) 0.6f + (double) 0.2f;
        return (float) (mouseDelta * f * f * f * 8.0d) * 0.15f; // yes, one double and one float scaling factor
    }

    private static final class AimProcessor extends AbstractAimProcessor {

        public AimProcessor(final IPlayerContext ctx) {
            super(ctx);
        }

        public Rotation quantizeOnly(Rotation prev, Rotation desired) {
            double sensitivity = ctx.minecraft().options.sensitivity().get();
            return new Rotation(
                    LookBehavior.calculateMouseMove(prev.getYaw(), desired.getYaw(), true, sensitivity),
                    LookBehavior.calculateMouseMove(prev.getPitch(), desired.getPitch(), false, sensitivity)
            ).clamp();
        }

        @Override
        protected Rotation getPrevRotation() {
            // Implementation will use LookBehavior.serverRotation
            return ctx.playerRotations();
        }
    }

    private static abstract class AbstractAimProcessor implements ITickableAimProcessor {

        protected final IPlayerContext ctx;
        private final ForkableRandom rand;
        private double randomYawOffset;
        private double randomPitchOffset;

        public AbstractAimProcessor(IPlayerContext ctx) {
            this.ctx = ctx;
            this.rand = new ForkableRandom();
        }

        private AbstractAimProcessor(final AbstractAimProcessor source) {
            this.ctx = source.ctx;
            this.rand = source.rand.fork();
            this.randomYawOffset = source.randomYawOffset;
            this.randomPitchOffset = source.randomPitchOffset;
        }

        @Override
        public final Rotation peekRotation(final Rotation rotation) {
            final Rotation prev = this.getPrevRotation();

            float desiredYaw = rotation.getYaw();
            float desiredPitch = rotation.getPitch();

            // In other words, the target doesn't care about the pitch, so it used playerRotations().getPitch()
            // and it's safe to adjust it to a normal level
            if (Math.abs(desiredPitch - prev.getPitch()) < 1e-4f) {
                desiredPitch = nudgeToLevel(desiredPitch);
            }

            if (!Baritone.settings().slewRateAiming.value) {
                desiredYaw += this.randomYawOffset;
                desiredPitch += this.randomPitchOffset;
            }

            return new Rotation(
                    this.calculateMouseMove(prev.getYaw(), desiredYaw, true),
                    this.calculateMouseMove(prev.getPitch(), desiredPitch, false)
            ).clamp();
        }

        @Override
        public final void tick() {
            // randomLooking
            this.randomYawOffset = (this.rand.nextDouble() - 0.5) * Baritone.settings().randomLooking.value;
            this.randomPitchOffset = (this.rand.nextDouble() - 0.5) * Baritone.settings().randomLooking.value;

            // randomLooking113
            double random = this.rand.nextDouble() - 0.5;
            if (Math.abs(random) < 0.1) {
                random *= 4;
            }
            this.randomYawOffset += random * Baritone.settings().randomLooking113.value;
        }

        @Override
        public final void advance(int ticks) {
            for (int i = 0; i < ticks; i++) {
                this.tick();
            }
        }

        @Override
        public Rotation nextRotation(final Rotation rotation) {
            final Rotation actual = this.peekRotation(rotation);
            this.tick();
            return actual;
        }

        @Override
        public final ITickableAimProcessor fork() {
            return new AbstractAimProcessor(this) {

                private Rotation prev = AbstractAimProcessor.this.getPrevRotation();

                @Override
                public Rotation nextRotation(final Rotation rotation) {
                    return (this.prev = super.nextRotation(rotation));
                }

                @Override
                protected Rotation getPrevRotation() {
                    return this.prev;
                }
            };
        }

        protected abstract Rotation getPrevRotation();

        /**
         * Nudges the player's pitch toward a natural level range (between {@code -12} and {@code 14} degrees).
         */
        private float nudgeToLevel(float pitch) {
            if (pitch < LEVEL_PITCH_MIN) {
                return Math.min(LEVEL_PITCH_MIN, pitch + 3.0f);
            } else if (pitch > LEVEL_PITCH_MAX) {
                return Math.max(LEVEL_PITCH_MAX, pitch - 3.0f);
            }
            return pitch;
        }

        private float calculateMouseMove(float current, float target, boolean wrapYaw) {
            return LookBehavior.calculateMouseMove(current, target, wrapYaw, ctx.minecraft().options.sensitivity().get());
        }
    }

    private static class Target {

        public final Rotation rotation;
        public final Mode mode;
        public final boolean urgent;
        public final boolean blockInteract;

        public Target(Rotation rotation, Mode mode, boolean urgent, boolean blockInteract) {
            this.rotation = rotation;
            this.mode = mode;
            this.urgent = urgent;
            this.blockInteract = blockInteract;
        }

        enum Mode {
            /**
             * Rotation will be set client-side and is visual to the player
             */
            CLIENT,

            /**
             * Rotation will be set server-side and is silent to the player
             */
            SERVER,

            /**
             * Rotation will remain unaffected on both the client and server
             */
            NONE;

            static Mode resolve(IPlayerContext ctx, boolean blockInteract, boolean urgent) {
                final Settings settings = Baritone.settings();
                final boolean antiCheat = settings.antiCheatCompatibility.value;
                final boolean blockFreeLook = settings.blockFreeLook.value;

                if (ctx.player().isFallFlying()) {
                    // always need to set angles while flying
                    return settings.elytraFreeLook.value ? SERVER : CLIENT;
                } else if (settings.humanMode.value) {
                    // #human mode always drives the real client camera smoothly so walking and interacting
                    // never split visual vs server rotations or snap when entering a block/mob interaction.
                    return CLIENT;
                } else if (ctx.player().isPassenger()) {
                    // Ridden mounts & boats steer from player yaw/pitch; SERVER preserves freeLook cleanly
                    if (blockInteract && !blockFreeLook) {
                        return CLIENT;
                    }
                    return settings.freeLook.value ? SERVER : CLIENT;
                } else if (settings.allowSwimming.value && ctx.player().isSwimming()) {
                    if (blockInteract && !blockFreeLook) {
                        return CLIENT;
                    }
                    return settings.freeLook.value ? SERVER : CLIENT;
                } else if (settings.freeLook.value) {
                    if (blockInteract) {
                        return blockFreeLook ? SERVER : CLIENT;
                    }
                    if (urgent) {
                        return SERVER;
                    }
                    return antiCheat ? SERVER : NONE;
                }

                // all freeLook settings are disabled so set the angles
                return CLIENT;
            }
        }
    }
}
