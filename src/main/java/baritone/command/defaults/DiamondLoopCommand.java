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

import baritone.api.IBaritone;
import baritone.api.command.Command;
import baritone.api.command.argument.IArgConsumer;
import baritone.api.command.exception.CommandException;
import baritone.api.command.exception.CommandInvalidStateException;
import baritone.api.command.helpers.TabCompleteHelper;
import baritone.api.process.IDiamondLoopProcess;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/**
 * Command controller for the self-sustained {@code #human}-mode continuous diamond mining loop
 * ({@code #diamondloop} / {@code #autodiamond} / {@code #diamonds}).
 */
public class DiamondLoopCommand extends Command {

    public DiamondLoopCommand(IBaritone baritone) {
        super(baritone, "diamondloop", "autodiamond", "diamonds");
    }

    @Override
    public void execute(String label, IArgConsumer args) throws CommandException {
        IDiamondLoopProcess loop = baritone.getDiamondLoopProcess();
        if (loop == null) {
            throw new CommandInvalidStateException("DiamondLoopProcess is unavailable");
        }
        if (!args.hasAny()) {
            loop.start();
            logDirect("Started self-sustained human-mode diamond loop (" + loop.statusSummary() + ")");
            return;
        }
        String sub = args.getString().toLowerCase(Locale.US);
        switch (sub) {
            case "start":
            case "run":
                String preset = null;
                if (args.hasAny()) {
                    preset = args.getString().toLowerCase(Locale.US);
                    if (!preset.equals("stealth") && !preset.equals("casual") && !preset.equals("cautious")) {
                        throw new CommandInvalidStateException("Unknown human preset: " + preset + " (expected stealth, casual, cautious)");
                    }
                }
                args.requireMax(0);
                loop.start(preset);
                logDirect("Started self-sustained human-mode diamond loop"
                        + (preset != null ? " (preset: " + preset + ")" : ""));
                break;
            case "stop":
            case "cancel":
                args.requireMax(0);
                loop.cancel();
                logDirect("Stopped diamond loop (collected +" + loop.getDiamondsCollected() + " diamonds)");
                break;
            case "status":
                args.requireMax(0);
                logDirect(loop.isActive() ? "Active: " + loop.statusSummary() : "Diamond loop is idle");
                break;
            case "stealth":
            case "casual":
            case "cautious":
                args.requireMax(0);
                loop.start(sub);
                logDirect("Started self-sustained human-mode diamond loop (preset: " + sub + ")");
                break;
            default:
                throw new CommandInvalidStateException(
                        "Unknown diamondloop subcommand: " + sub + " (expected start [stealth|casual|cautious], status, stop)");
        }
    }

    @Override
    public Stream<String> tabComplete(String label, IArgConsumer args) throws CommandException {
        if (args.hasExactlyOne()) {
            return new TabCompleteHelper()
                    .append("start", "status", "stop", "cautious", "casual", "stealth")
                    .filterPrefix(args.getString())
                    .stream();
        }
        String first = args.getString().toLowerCase(Locale.US);
        if (("start".equals(first) || "run".equals(first)) && args.hasExactlyOne()) {
            return new TabCompleteHelper()
                    .append("cautious", "casual", "stealth")
                    .filterPrefix(args.getString())
                    .stream();
        }
        return Stream.empty();
    }

    @Override
    public String getShortDesc() {
        return "Self-sustained #human-mode continuous diamond mining loop from nothing";
    }

    @Override
    public List<String> getLongDesc() {
        return Arrays.asList(
                "Runs an autonomous, #human-mode-compatible continuous diamond mining loop starting from empty hands.",
                "Bootstraps wood, stone, food, torches, iron tools/shield/armor, descends safely via staircase,",
                "branch-mines visible diamond/iron/coal veins (zero x-ray), recrafts gear, discards mining clutter,",
                "fights/retreats from mobs, avoids lava & Deep Dark sculk, and resupplies on the surface when low.",
                "",
                "Usage:",
                "> diamondloop [start [cautious|casual|stealth]] - Start continuous self-sustained diamond loop",
                "> diamondloop status - Show phase, diamonds collected, gear, food, torches & free slots",
                "> diamondloop stop - Stop the loop cleanly"
        );
    }
}
