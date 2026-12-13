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

    private final AimProcessor processor;
    private final SlewRateController slewController;
    private final HumanGlanceController glanceController;
    private Rotation resolvedTickRotation;
    private Rotation lastSlewedRotation;
    private long lookTickCounter;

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

    @Override
    public void updateTarget(Rotation rotation, boolean blockInteract, boolean urgent) {
        this.target = new Target(rotation, Target.Mode.resolve(ctx, blockInteract), urgent, blockInteract);
        this.resolvedTickRotation = null;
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

    private Rotation resolveTargetRotation() {
        if (this.resolvedTickRotation != null) {
            return this.resolvedTickRotation;
        }
        Rotation desired = this.target.rotation;
        Settings settings = Baritone.settings();
        boolean allowGlance = settings.humanMode.value
                && settings.humanIdleGlances.value
                && settings.slewRateAiming.value
                && !this.target.urgent
                && !this.target.blockInteract;
        desired = this.glanceController.applyGlance(desired, this.lookTickCounter, allowGlance);
        if (settings.slewRateAiming.value) {
            if (this.target.urgent && settings.slewUrgentBypass.value && !settings.humanMode.value) {
                this.slewController.reset();
                this.lastSlewedRotation = desired;
            } else {
                Rotation current = currentAimRotation();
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
        } else {
            this.slewController.reset();
            this.lastSlewedRotation = null;
        }
        this.resolvedTickRotation = this.processor.peekRotation(desired);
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
                this.slewController.reset();
                this.lastSlewedRotation = null;
                this.smoothYawBuffer.clear();
                this.smoothPitchBuffer.clear();
                this.resolvedTickRotation = null;
            }
            return;
        }

        switch (event.getState()) {
            case PRE: {
                if (this.target.mode == Target.Mode.NONE) {
                    // Just return for PRE, we still want to set target to null on POST
                    return;
                }

                this.prevRotation = new Rotation(ctx.player().getYRot(), ctx.player().getXRot());
                final Rotation actual = resolveTargetRotation();
                ctx.player().setYRot(actual.getYaw());
                ctx.player().setXRot(actual.getPitch());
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
                        // When slewRateAiming is active in CLIENT mode, SlewRateController already provides
                        // smooth acceleration-bounded yaw & pitch in lockstep with the server; overwriting
                        // yRot with a lagging box-average buffer would desync client crosshair & server aim.
                        ctx.player().setYRot(averageYawCircular(this.smoothYawBuffer, this.prevRotation.getYaw()));
                        if (ctx.player().isFallFlying()) {
                            ctx.player().setXRot(averagePitch(this.smoothPitchBuffer, this.prevRotation.getPitch()));
                        }
                    }
                    this.prevRotation = null;
                }
                // The target is done being used for this game tick, so it can be invalidated
                this.target = null;
                this.resolvedTickRotation = null;
                break;
            }
            default:
                break;
        }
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
        this.resolvedTickRotation = null;
        this.lastSlewedRotation = null;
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
            final Rotation actual = resolveTargetRotation();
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
            if (desiredPitch == prev.getPitch()) {
                desiredPitch = nudgeToLevel(desiredPitch);
            }

            desiredYaw += this.randomYawOffset;
            desiredPitch += this.randomPitchOffset;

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
         * Nudges the player's pitch to a regular level. (Between {@code -20} and {@code 10}, increments are by {@code 1})
         */
        private float nudgeToLevel(float pitch) {
            if (pitch < -20) {
                return pitch + 1;
            } else if (pitch > 10) {
                return pitch - 1;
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

            static Mode resolve(IPlayerContext ctx, boolean blockInteract) {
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
                } else if (settings.allowSwimming.value && ctx.player().isSwimming()) {
                    // same idea as fall flying: pitch is what actually steers you up and down while
                    // swimming, so the angles always need to be set. SERVER restores the free look camera
                    // afterwards, so the user's view stays put either way.
                    // unless we're mining: the crosshair has to actually be on the block or objectMouseOver
                    // never sees it and we swim in place clicking at the user's view forever. same rule as
                    // the freeLook branch below
                    if (blockInteract && !blockFreeLook) {
                        return CLIENT;
                    }
                    return settings.freeLook.value ? SERVER : CLIENT;
                } else if (settings.freeLook.value) {
                    // Regardless of if antiCheatCompatibility is enabled, if a blockInteract is requested then the player
                    // rotation needs to be set somehow, otherwise Baritone will halt since objectMouseOver() will just be
                    // whatever the player is mousing over visually. Let's just settle for setting it silently.
                    if (blockInteract) {
                        return blockFreeLook ? SERVER : CLIENT;
                    }
                    return antiCheat ? SERVER : NONE;
                }

                // all freeLook settings are disabled so set the angles
                return CLIENT;
            }
        }
    }
}
