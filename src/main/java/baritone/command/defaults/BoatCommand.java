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

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/**
 * CLI command {@code #boat} (alias {@code #raft}) for boat/raft ocean and ice-highway travel,
 * quick boat placement/reclamation, and non-disruptive {@code autoBoatOnWater} control.
 */
public class BoatCommand extends Command {

    public BoatCommand(IBaritone baritone) {
        super(baritone, "boat", "raft");
    }

    @Override
    public void execute(String label, IArgConsumer args) throws CommandException {
        IRideProcess ride = baritone.getRideProcess();
        if (ride == null) {
            throw new CommandInvalidStateException("RideProcess is unavailable");
        }
        if (!args.hasAny()) {
            logDirect(ride.statusSummary());
            return;
        }

        if (args.peekDatatypeOrNull(RelativeCoordinate.INSTANCE) != null) {
            executeBoatGoal(ride, args);
            return;
        }

        String sub = args.getString().toLowerCase(Locale.ROOT);
        switch (sub) {
            case "goto":
            case "to":
                executeBoatGoal(ride, args);
                break;

            case "place":
            case "launch":
                args.requireMax(0);
                ride.placeBoatNearby();
                logDirect("Placing and boarding a carried boat on nearby water or ice...");
                break;

            case "pickup":
            case "reclaim":
                args.requireMax(0);
                ride.pickupNearbyBoat();
                logDirect("Breaking and collecting nearby boat...");
                break;

            case "dismount":
            case "leave":
                args.requireMax(0);
                ride.dismount(Baritone.settings().ridePickupPlacedBoat.value);
                logDirect("Dismounting boat...");
                break;

            case "auto": {
                if (!args.hasAny()) {
                    logDirect("autoBoatOnWater=" + Baritone.settings().autoBoatOnWater.value
                            + " (minWaterRun=" + Baritone.settings().rideAutoBoatMinWaterRun.value + " blocks)");
                    return;
                }
                String toggle = args.getString().toLowerCase(Locale.ROOT);
                args.requireMax(0);
                if ("on".equals(toggle) || "enable".equals(toggle) || "true".equals(toggle)) {
                    Baritone.settings().autoBoatOnWater.value = true;
                    logDirect("Non-disruptive autoBoatOnWater ENABLED (minWaterRun="
                            + Baritone.settings().rideAutoBoatMinWaterRun.value + " blocks)");
                } else if ("off".equals(toggle) || "disable".equals(toggle) || "false".equals(toggle)) {
                    Baritone.settings().autoBoatOnWater.value = false;
                    logDirect("autoBoatOnWater DISABLED");
                } else {
                    throw new CommandInvalidStateException("Expected 'on' or 'off' for #boat auto");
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
                logDirect("Stopped boating (" + ride.statusSummary() + ")");
                break;

            default:
                throw new CommandInvalidStateException("Unknown #boat subcommand: " + sub
                        + " (use <x> <z>, goto, place, pickup, dismount, auto, status, cancel)");
        }
    }

    private void executeBoatGoal(IRideProcess ride, IArgConsumer args) throws CommandException {
        args.requireMin(1);
        args.requireMax(3);
        BetterBlockPos origin = (ctx != null && ctx.player() != null)
                ? ctx.playerFeet()
                : BetterBlockPos.ORIGIN;
        Goal goal = args.getDatatypePost(RelativeGoal.INSTANCE, origin);
        ride.boatTo(goal);
        logDirect("Boating to " + goal);
    }

    @Override
    public Stream<String> tabComplete(String label, IArgConsumer args) throws CommandException {
        if (!args.hasAny()) {
            return Stream.empty();
        }
        if (args.hasExactlyOne()) {
            return new TabCompleteHelper()
                    .append("goto", "place", "pickup", "dismount", "auto", "status", "cancel")
                    .filterPrefix(args.getString())
                    .stream();
        }
        String sub = args.getString().toLowerCase(Locale.ROOT);
        if ("auto".equals(sub) && args.hasExactlyOne()) {
            return new TabCompleteHelper()
                    .append("on", "off")
                    .filterPrefix(args.getString())
                    .stream();
        }
        return Stream.empty();
    }

    @Override
    public String getShortDesc() {
        return "Navigate water and ice highways by boat or manage autoBoatOnWater";
    }

    @Override
    public List<String> getLongDesc() {
        return Arrays.asList(
                "Controls Baritone's MC 26.3 boat/raft navigation and automatic ocean/river crossing.",
                "",
                "Usage:",
                "> boat <x> <z> | <x> <y> <z> - Travel across water or ice highways by boat (places carried boat if needed)",
                "> boat place - Place a carried boat on nearby water or ice and board it",
                "> boat pickup - Break and collect the nearest empty boat",
                "> boat dismount - Dismount current boat (reclaiming placed boats if enabled)",
                "> boat auto on|off - Toggle non-disruptive automatic boat crossing during #goto/#explore/#rexplore",
                "> boat status - Show boating status",
                "> boat cancel - Cancel active boat travel"
        );
    }
}
