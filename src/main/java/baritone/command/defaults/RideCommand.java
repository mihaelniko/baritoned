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
import baritone.api.command.Command;
import baritone.api.command.argument.IArgConsumer;
import baritone.api.command.datatypes.RelativeCoordinate;
import baritone.api.command.datatypes.RelativeGoal;
import baritone.api.command.exception.CommandException;
import baritone.api.command.exception.CommandInvalidStateException;
import baritone.api.command.helpers.TabCompleteHelper;
import baritone.api.pathing.goals.Goal;
import baritone.api.process.IRideProcess;
import baritone.api.utils.BetterBlockPos;
import baritone.process.ride.VehicleKind;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/**
 * CLI command {@code #ride} (aliases {@code #mount}, {@code #vehicle}) for MC {@code 26.3}
 * vehicle/mount navigation and Wind Charge mobility toggling:
 * <ul>
 *     <li>{@code #ride goto [vehicle] <x> <z> | <x> <y> <z>} — rides to goal using current/best/specified mount.</li>
 *     <li>{@code #ride <x> <z> | <x> <y> <z>} — shorthand for {@code #ride goto}.</li>
 *     <li>{@code #ride mount [horse|camel|ghast|nautilus|strider|pig|boat|minecart]} — finds, saddles/harnesses, and mounts nearest rideable.</li>
 *     <li>{@code #ride dismount [pickup]} — safely dismounts (descending Happy Ghasts to ground first).</li>
 *     <li>{@code #ride wind on|off} — toggles {@code allowWindCharge} A* ledge-climb and chasm-boost mobility.</li>
 *     <li>{@code #ride status} — displays active vehicle, phase, and Sub-Project 8 settings.</li>
 *     <li>{@code #ride cancel|stop} — stops active riding cleanly and releases all forced inputs.</li>
 * </ul>
 */
public class RideCommand extends Command {

    private static final String[] VEHICLE_TOKENS = {
            "boat", "horse", "camel", "ghast", "nautilus", "strider", "pig", "minecart"
    };

    public RideCommand(IBaritone baritone) {
        super(baritone, "ride", "mount", "vehicle");
    }

    @Override
    public void execute(String label, IArgConsumer args) throws CommandException {
        IRideProcess ride = baritone.getRideProcess();
        if (ride == null) {
            throw new CommandInvalidStateException("RideProcess is unavailable");
        }
        if (!args.hasAny()) {
            if ("mount".equalsIgnoreCase(label)) {
                ride.mountNearest(null);
                logDirect("Searching for nearest steerable mount/vehicle to board...");
                return;
            }
            logDirect(ride.statusSummary());
            return;
        }

        // Direct coordinate shorthand: #ride <x> <z> | #ride <x> <y> <z>
        if (args.peekDatatypeOrNull(RelativeCoordinate.INSTANCE) != null) {
            executeGoalTravel(ride, null, args);
            return;
        }

        String sub = args.getString().toLowerCase(Locale.ROOT);
        switch (sub) {
            case "goto":
            case "to": {
                String filter = null;
                if (args.hasAny() && args.peekDatatypeOrNull(RelativeCoordinate.INSTANCE) == null) {
                    String candidate = args.getString();
                    VehicleKind parsed = VehicleKind.parseToken(candidate);
                    if (parsed == null) {
                        throw new CommandInvalidStateException("Unknown vehicle type: " + candidate
                                + " (expected boat|horse|camel|ghast|nautilus|strider|pig|minecart)");
                    }
                    filter = parsed.canonicalName();
                }
                executeGoalTravel(ride, filter, args);
                break;
            }

            case "mount":
            case "board": {
                String filter = null;
                if (args.hasAny()) {
                    String token = args.getString();
                    args.requireMax(0);
                    VehicleKind parsed = VehicleKind.parseToken(token);
                    if (parsed == null) {
                        throw new CommandInvalidStateException("Unknown vehicle type: " + token);
                    }
                    filter = parsed.canonicalName();
                }
                ride.mountNearest(filter);
                logDirect("Mounting nearest " + (filter != null ? filter : "suitable vehicle/mount") + "...");
                break;
            }

            case "dismount":
            case "leave": {
                boolean pickup = false;
                if (args.hasAny()) {
                    String opt = args.getString().toLowerCase(Locale.ROOT);
                    args.requireMax(0);
                    if ("pickup".equals(opt) || "reclaim".equals(opt) || "break".equals(opt)) {
                        pickup = true;
                    } else {
                        throw new CommandInvalidStateException("Unknown dismount option: " + opt + " (expected 'pickup')");
                    }
                }
                ride.dismount(pickup);
                logDirect(pickup ? "Dismounting and reclaiming boat..." : "Safely dismounting...");
                break;
            }

            case "wind":
            case "windcharge": {
                if (!args.hasAny()) {
                    logDirect("Wind Charge mobility: allowWindCharge=" + Baritone.settings().allowWindCharge.value
                            + " allowWindChargeMlg=" + Baritone.settings().allowWindChargeMlg.value
                            + " maxClimb=" + Baritone.settings().windChargeMaxClimbHeight.value
                            + " maxGap=" + Baritone.settings().windChargeMaxGap.value);
                    return;
                }
                String toggle = args.getString().toLowerCase(Locale.ROOT);
                args.requireMax(0);
                if ("on".equals(toggle) || "enable".equals(toggle) || "true".equals(toggle)) {
                    Baritone.settings().allowWindCharge.value = true;
                    logDirect("Wind Charge A* mobility ENABLED (maxClimb="
                            + Baritone.settings().windChargeMaxClimbHeight.value
                            + ", maxGap=" + Baritone.settings().windChargeMaxGap.value + ")");
                } else if ("off".equals(toggle) || "disable".equals(toggle) || "false".equals(toggle)) {
                    Baritone.settings().allowWindCharge.value = false;
                    logDirect("Wind Charge A* mobility DISABLED");
                } else {
                    throw new CommandInvalidStateException("Expected 'on' or 'off' for #ride wind");
                }
                break;
            }

            case "status":
                args.requireMax(0);
                logDirect(ride.statusSummary());
                break;

            case "cancel":
            case "stop":
                args.requireMax(0);
                ride.cancel();
                logDirect("Stopped riding (" + ride.statusSummary() + ")");
                break;

            default: {
                // Allow "#mount horse" or "#ride horse 100 -200"
                VehicleKind kind = VehicleKind.parseToken(sub);
                if (kind != null) {
                    if (args.hasAny()) {
                        executeGoalTravel(ride, kind.canonicalName(), args);
                    } else {
                        ride.mountNearest(kind.canonicalName());
                        logDirect("Mounting nearest " + kind.canonicalName() + "...");
                    }
                    return;
                }
                throw new CommandInvalidStateException("Unknown #ride subcommand: " + sub
                        + " (use goto, mount, dismount, wind, status, cancel)");
            }
        }
    }

    private void executeGoalTravel(IRideProcess ride, String vehicleFilter, IArgConsumer args) throws CommandException {
        args.requireMin(1);
        args.requireMax(3);
        BetterBlockPos origin = (ctx != null && ctx.player() != null)
                ? ctx.playerFeet()
                : BetterBlockPos.ORIGIN;
        Goal goal = args.getDatatypePost(RelativeGoal.INSTANCE, origin);
        ride.rideTo(goal, vehicleFilter);
        logDirect("Riding" + (vehicleFilter != null ? " (" + vehicleFilter + ")" : "") + " to " + goal);
    }

    @Override
    public Stream<String> tabComplete(String label, IArgConsumer args) throws CommandException {
        if (!args.hasAny()) {
            return Stream.empty();
        }
        if (args.hasExactlyOne()) {
            return new TabCompleteHelper()
                    .append("goto", "mount", "dismount", "wind", "status", "cancel")
                    .append(VEHICLE_TOKENS)
                    .filterPrefix(args.getString())
                    .stream();
        }
        String sub = args.getString().toLowerCase(Locale.ROOT);
        if (args.hasExactlyOne()) {
            if ("mount".equals(sub) || "board".equals(sub) || "goto".equals(sub) || "to".equals(sub)) {
                return new TabCompleteHelper()
                        .append(VEHICLE_TOKENS)
                        .filterPrefix(args.getString())
                        .stream();
            }
            if ("dismount".equals(sub) || "leave".equals(sub)) {
                return new TabCompleteHelper()
                        .append("pickup")
                        .filterPrefix(args.getString())
                        .stream();
            }
            if ("wind".equals(sub) || "windcharge".equals(sub)) {
                return new TabCompleteHelper()
                        .append("on", "off")
                        .filterPrefix(args.getString())
                        .stream();
            }
        }
        return Stream.empty();
    }

    @Override
    public String getShortDesc() {
        return "Ride boats, mounts (Horse/Camel/Happy Ghast/Nautilus/Strider/Pig), and control Wind Charge mobility";
    }

    @Override
    public List<String> getLongDesc() {
        return Arrays.asList(
                "Controls Baritone's MC 26.3 vehicle, mount, and Wind Charge mobility system.",
                "",
                "Usage:",
                "> ride goto [vehicle] <x> <z> | <x> <y> <z> - Travel to coordinates on current/best/specified vehicle",
                "> ride <x> <z> | <x> <y> <z> - Shorthand to travel using current or nearest suitable vehicle",
                "> ride mount [boat|horse|camel|ghast|nautilus|strider|pig|minecart] - Saddle/harness and board nearest mount",
                "> ride dismount [pickup] - Safely dismount (descends Happy Ghasts first; optionally picks up boat)",
                "> ride wind on|off - Toggle A* Wind Charge cliff climbs and chasm jumps",
                "> ride status - Show current vehicle, phase, and settings",
                "> ride cancel - Cancel active riding and release controls"
        );
    }
}
