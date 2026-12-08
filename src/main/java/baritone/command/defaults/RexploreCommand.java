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
import baritone.api.command.exception.CommandException;
import baritone.api.command.exception.CommandInvalidStateException;
import baritone.api.command.helpers.TabCompleteHelper;
import baritone.api.process.IRealisticExplorerProcess;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

public class RexploreCommand extends Command {

    public RexploreCommand(IBaritone baritone) {
        super(baritone, "rexplore", "realisticexplore");
    }

    @Override
    public void execute(String label, IArgConsumer args) throws CommandException {
        IRealisticExplorerProcess rexplore = baritone.getRealisticExplorerProcess();
        if (rexplore == null) {
            throw new CommandInvalidStateException("RealisticExplorerProcess is unavailable");
        }
        String sub = args.hasAny() ? args.getString().toLowerCase(Locale.US) : "auto";
        args.requireMax(0);
        switch (sub) {
            case "auto":
                ensureHumanDefaults();
                rexplore.explore(IRealisticExplorerProcess.Mode.AUTO);
                logDirect("Started Realistic Explorer (auto mode)");
                break;
            case "cave":
            case "caves":
                ensureHumanDefaults();
                rexplore.explore(IRealisticExplorerProcess.Mode.CAVE);
                logDirect("Started Realistic Explorer (cave mode)");
                break;
            case "branch":
            case "branchmine":
                ensureHumanDefaults();
                rexplore.explore(IRealisticExplorerProcess.Mode.BRANCH);
                logDirect("Started Realistic Explorer (branch-mining mode)");
                break;
            case "surface":
            case "roam":
                ensureHumanDefaults();
                rexplore.explore(IRealisticExplorerProcess.Mode.SURFACE);
                logDirect("Started Realistic Explorer (surface roaming mode)");
                break;
            case "stop":
            case "cancel":
                rexplore.cancel();
                logDirect("Stopped Realistic Explorer");
                break;
            case "status":
                logDirect(rexplore.isActive() ? "Active: " + rexplore.displayName0() : "Realistic Explorer is idle");
                break;
            default:
                throw new CommandInvalidStateException("Unknown rexplore subcommand: " + sub + " (expected auto, cave, branch, surface, status, stop)");
        }
    }

    private static void ensureHumanDefaults() {
        if (!Baritone.settings().humanMode.value) {
            HumanCommand.applyPreset(Baritone.settings(), "casual");
        }
    }

    @Override
    public Stream<String> tabComplete(String label, IArgConsumer args) throws CommandException {
        if (args.hasExactlyOne()) {
            return new TabCompleteHelper()
                    .append("auto", "cave", "branch", "surface", "status", "stop")
                    .filterPrefix(args.getString())
                    .stream();
        }
        return Stream.empty();
    }

    @Override
    public String getShortDesc() {
        return "Explore naturally (surface roaming, cave frontiers, branch mining & visible ore veins)";
    }

    @Override
    public List<String> getLongDesc() {
        return Arrays.asList(
                "Runs RealisticExplorerProcess with natural-terrain pathing, FOV/light/LOS ore spotting, and #human survival reflexes.",
                "",
                "Usage:",
                "> rexplore [auto] - Automatically roam surface, enter visible caves, and branch mine underground",
                "> rexplore cave - Explore connected open cave frontiers",
                "> rexplore branch - Dig realistic alternating underground branch mines",
                "> rexplore surface - Roam natural overland terrain",
                "> rexplore status - Show current explorer state",
                "> rexplore stop - Stop realistic exploration"
        );
    }
}
