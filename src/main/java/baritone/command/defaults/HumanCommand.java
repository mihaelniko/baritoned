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

package baritone.command.defaults;

import baritone.Baritone;
import baritone.api.IBaritone;
import baritone.api.Settings;
import baritone.api.command.Command;
import baritone.api.command.argument.IArgConsumer;
import baritone.api.command.exception.CommandException;
import baritone.api.command.exception.CommandInvalidStateException;
import baritone.api.command.helpers.TabCompleteHelper;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

public class HumanCommand extends Command {

    private static final class PreHumanSnapshot {
        final boolean freeLook;
        final boolean blockFreeLook;
        final boolean slewRateAiming;
        final double slewMaxYaw;
        final double slewMaxPitch;
        final double slewMaxAccel;
        final boolean smoothLook;
        final boolean avoidance;
        final double turnPenalty;
        final double randomLooking;
        final double randomLooking113;
        final int reactionDelay;
        final float retreatHealth;
        final int eatHunger;
        final int torchLight;
        final boolean idleGlances;
        final boolean autoRetreat;
        final boolean autoEat;
        final boolean autoTorch;

        PreHumanSnapshot(Settings s) {
            this.freeLook = s.freeLook.value;
            this.blockFreeLook = s.blockFreeLook.value;
            this.slewRateAiming = s.slewRateAiming.value;
            this.slewMaxYaw = s.slewMaxYawDegPerTick.value;
            this.slewMaxPitch = s.slewMaxPitchDegPerTick.value;
            this.slewMaxAccel = s.slewMaxAccelDegPerTickSq.value;
            this.smoothLook = s.smoothLook.value;
            this.avoidance = s.avoidance.value;
            this.turnPenalty = s.turnPenalty.value;
            this.randomLooking = s.randomLooking.value;
            this.randomLooking113 = s.randomLooking113.value;
            this.reactionDelay = s.humanReactionDelayTicks.value;
            this.retreatHealth = s.humanRetreatHealthThreshold.value;
            this.eatHunger = s.humanEatHungerThreshold.value;
            this.torchLight = s.humanTorchLightThreshold.value;
            this.idleGlances = s.humanIdleGlances.value;
            this.autoRetreat = s.humanAutoRetreat.value;
            this.autoEat = s.humanAutoEat.value;
            this.autoTorch = s.humanAutoTorch.value;
        }

        void restore(Settings s) {
            s.freeLook.value = freeLook;
            s.blockFreeLook.value = blockFreeLook;
            s.slewRateAiming.value = slewRateAiming;
            s.slewMaxYawDegPerTick.value = slewMaxYaw;
            s.slewMaxPitchDegPerTick.value = slewMaxPitch;
            s.slewMaxAccelDegPerTickSq.value = slewMaxAccel;
            s.smoothLook.value = smoothLook;
            s.avoidance.value = avoidance;
            s.turnPenalty.value = turnPenalty;
            s.randomLooking.value = randomLooking;
            s.randomLooking113.value = randomLooking113;
            s.humanReactionDelayTicks.value = reactionDelay;
            s.humanRetreatHealthThreshold.value = retreatHealth;
            s.humanEatHungerThreshold.value = eatHunger;
            s.humanTorchLightThreshold.value = torchLight;
            s.humanIdleGlances.value = idleGlances;
            s.humanAutoRetreat.value = autoRetreat;
            s.humanAutoEat.value = autoEat;
            s.humanAutoTorch.value = autoTorch;
        }
    }

    private static PreHumanSnapshot preHumanSnapshot;

    public HumanCommand(IBaritone baritone) {
        super(baritone, "human");
    }

    @Override
    public void execute(String label, IArgConsumer args) throws CommandException {
        Settings s = Baritone.settings();
        if (!args.hasAny()) {
            if (!s.humanMode.value) {
                applyPreset(s, "casual");
                logDirect("Human mode ENABLED");
            } else {
                disableHumanMode(s);
                logDirect("Human mode DISABLED");
            }
            return;
        }
        String action = args.getString().toLowerCase(Locale.US);
        switch (action) {
            case "on":
            case "enable":
                args.requireMax(0);
                applyPreset(s, "casual");
                logDirect("Human mode ENABLED (casual preset)");
                break;
            case "off":
            case "disable":
                args.requireMax(0);
                disableHumanMode(s);
                logDirect("Human mode DISABLED");
                break;
            case "status":
                args.requireMax(0);
                logDirect(String.format(
                        "Human mode: %s | slew=%s (yaw=%.0f, pitch=%.0f) | glances=%s | retreat=%s | eat=%s | torch=%s",
                        s.humanMode.value ? "ON" : "OFF",
                        s.slewRateAiming.value,
                        s.slewMaxYawDegPerTick.value,
                        s.slewMaxPitchDegPerTick.value,
                        s.humanIdleGlances.value,
                        s.humanAutoRetreat.value,
                        s.humanAutoEat.value,
                        s.humanAutoTorch.value
                ));
                break;
            case "preset":
                args.requireExactly(1);
                String preset = args.getString().toLowerCase(Locale.US);
                if (!applyPreset(s, preset)) {
                    throw new CommandInvalidStateException("Unknown preset: " + preset + " (expected stealth, casual, cautious)");
                }
                logDirect("Applied human preset: " + preset);
                break;
            default:
                throw new CommandInvalidStateException("Unknown human subcommand: " + action + " (expected on, off, status, preset)");
        }
    }

    public static void disableHumanMode(Settings s) {
        s.humanMode.value = false;
        if (preHumanSnapshot != null) {
            preHumanSnapshot.restore(s);
            preHumanSnapshot = null;
        }
    }

    public static boolean applyPreset(Settings s, String preset) {
        if (!s.humanMode.value && preHumanSnapshot == null) {
            preHumanSnapshot = new PreHumanSnapshot(s);
        }
        switch (preset) {
            case "stealth":
                s.humanMode.value = true;
                s.freeLook.value = false;
                s.blockFreeLook.value = false;
                s.slewRateAiming.value = true;
                s.slewMaxYawDegPerTick.value = 18.0;
                s.slewMaxPitchDegPerTick.value = 14.0;
                s.slewMaxAccelDegPerTickSq.value = 10.0;
                s.smoothLook.value = false;
                s.randomLooking.value = 0.0;
                s.randomLooking113.value = 0.0;
                s.avoidance.value = true;
                s.turnPenalty.value = 0.5;
                s.humanReactionDelayTicks.value = 7;
                s.humanIdleGlances.value = true;
                s.humanAutoRetreat.value = true;
                s.humanAutoEat.value = true;
                s.humanAutoTorch.value = true;
                return true;
            case "casual":
                s.humanMode.value = true;
                s.freeLook.value = false;
                s.blockFreeLook.value = false;
                s.slewRateAiming.value = true;
                s.slewMaxYawDegPerTick.value = 28.0;
                s.slewMaxPitchDegPerTick.value = 20.0;
                s.slewMaxAccelDegPerTickSq.value = 15.0;
                s.smoothLook.value = false;
                s.randomLooking.value = 0.0;
                s.randomLooking113.value = 0.0;
                s.avoidance.value = true;
                s.turnPenalty.value = 0.35;
                s.humanReactionDelayTicks.value = 5;
                s.humanIdleGlances.value = true;
                s.humanAutoRetreat.value = true;
                s.humanAutoEat.value = true;
                s.humanAutoTorch.value = true;
                return true;
            case "cautious":
                s.humanMode.value = true;
                s.freeLook.value = false;
                s.blockFreeLook.value = false;
                s.slewRateAiming.value = true;
                s.slewMaxYawDegPerTick.value = 22.0;
                s.slewMaxPitchDegPerTick.value = 16.0;
                s.slewMaxAccelDegPerTickSq.value = 12.0;
                s.smoothLook.value = false;
                s.randomLooking.value = 0.0;
                s.randomLooking113.value = 0.0;
                s.avoidance.value = true;
                s.turnPenalty.value = 0.4;
                s.humanReactionDelayTicks.value = 4;
                s.humanRetreatHealthThreshold.value = 12.0f;
                s.humanEatHungerThreshold.value = 16;
                s.humanTorchLightThreshold.value = 6;
                s.humanIdleGlances.value = true;
                s.humanAutoRetreat.value = true;
                s.humanAutoEat.value = true;
                s.humanAutoTorch.value = true;
                return true;
            default:
                return false;
        }
    }

    @Override
    public Stream<String> tabComplete(String label, IArgConsumer args) throws CommandException {
        if (args.hasExactlyOne()) {
            return new TabCompleteHelper()
                    .append("on", "off", "status", "preset")
                    .filterPrefix(args.getString())
                    .stream();
        }
        if ("preset".equalsIgnoreCase(args.getString()) && args.hasExactlyOne()) {
            return new TabCompleteHelper()
                    .append("stealth", "casual", "cautious")
                    .filterPrefix(args.getString())
                    .stream();
        }
        return Stream.empty();
    }

    @Override
    public String getShortDesc() {
        return "Toggle global realistic human behavior layer and presets";
    }

    @Override
    public List<String> getLongDesc() {
        return Arrays.asList(
                "Toggles global #human mode (FOV/light/LOS vision, slew-gated aiming, idle glances, auto-retreat, auto-eat, auto-torch).",
                "",
                "Usage:",
                "> human - Toggle human mode",
                "> human on|off|status - Enable, disable, or inspect human mode",
                "> human preset <stealth|casual|cautious> - Apply a cohesive realism preset"
        );
    }
}
