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
import baritone.api.command.datatypes.ItemById;
import baritone.api.command.exception.CommandException;
import baritone.api.command.exception.CommandInvalidStateException;
import baritone.api.command.helpers.TabCompleteHelper;
import baritone.api.process.ICraftProcess;
import baritone.process.craft.RecipeCatalog;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.item.Item;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/**
 * CLI command {@code #craft [--gather|--no-gather] <item> [count]}, {@code #craft status},
 * and {@code #craft cancel|stop}.
 */
public class CraftCommand extends Command {

    public CraftCommand(IBaritone baritone) {
        super(baritone, "craft");
    }

    @Override
    public void execute(String label, IArgConsumer args) throws CommandException {
        ICraftProcess craft = baritone.getCraftProcess();
        if (craft == null) {
            throw new CommandInvalidStateException("CraftProcess is unavailable");
        }
        if (!args.hasAny()) {
            logDirect(craft.isCrafting()
                    ? "Active: " + craft.statusSummary()
                    : "CraftProcess is idle. Usage: craft [--gather|--no-gather] <item> [count]");
            return;
        }

        String first = args.peekString().toLowerCase(Locale.ROOT);
        if ("status".equals(first)) {
            args.getString();
            args.requireMax(0);
            logDirect(craft.isCrafting() ? "Active: " + craft.statusSummary() : "CraftProcess is idle");
            return;
        }
        if ("cancel".equals(first) || "stop".equals(first)) {
            args.getString();
            args.requireMax(0);
            craft.cancel();
            logDirect("Cancelled crafting task");
            return;
        }

        Boolean gatherOverride = null;
        while (args.hasAny()) {
            String peek = args.peekString().toLowerCase(Locale.ROOT);
            if ("--gather".equals(peek)) {
                args.getString();
                gatherOverride = Boolean.TRUE;
            } else if ("--no-gather".equals(peek)) {
                args.getString();
                gatherOverride = Boolean.FALSE;
            } else {
                break;
            }
        }

        args.requireMin(1);
        Item item = args.getDatatypeFor(ItemById.INSTANCE);
        int count = 1;
        boolean parsedCount = false;

        while (args.hasAny()) {
            String peek = args.peekString().toLowerCase(Locale.ROOT);
            if ("--gather".equals(peek)) {
                args.getString();
                gatherOverride = Boolean.TRUE;
            } else if ("--no-gather".equals(peek)) {
                args.getString();
                gatherOverride = Boolean.FALSE;
            } else if (!parsedCount) {
                count = args.getAs(Integer.class);
                parsedCount = true;
            } else {
                args.requireMax(0);
            }
        }

        if (count <= 0) {
            throw new CommandInvalidStateException("Count must be positive");
        }

        if (craft.craft(item, count, gatherOverride)) {
            logDirect("Started: " + craft.statusSummary());
        } else {
            String summary = craft.statusSummary();
            if (summary != null && !summary.isEmpty() && !"Idle".equalsIgnoreCase(summary)) {
                logDirect(summary);
            } else {
                logDirect("Cannot craft " + count + "x " + BuiltInRegistries.ITEM.getKey(item).getPath());
            }
        }
    }

    @Override
    public Stream<String> tabComplete(String label, IArgConsumer args) throws CommandException {
        if (args.hasExactlyOne()) {
            String prefix = args.getString();
            Stream<String> keywords = new TabCompleteHelper()
                    .append("--gather", "--no-gather", "status", "cancel", "stop")
                    .filterPrefix(prefix)
                    .stream();
            Stream<String> items = new TabCompleteHelper()
                    .append(RecipeCatalog.getInstance().craftableOutputs().stream()
                            .map(i -> BuiltInRegistries.ITEM.getKey(i).toString()))
                    .filterPrefixNamespaced(prefix)
                    .sortAlphabetically()
                    .stream();
            return Stream.concat(keywords, items);
        }
        if (args.has(2)) {
            String first = args.getString().toLowerCase(Locale.ROOT);
            if (("--gather".equals(first) || "--no-gather".equals(first)) && args.hasExactlyOne()) {
                String prefix = args.getString();
                return new TabCompleteHelper()
                        .append(RecipeCatalog.getInstance().craftableOutputs().stream()
                                .map(i -> BuiltInRegistries.ITEM.getKey(i).toString()))
                        .filterPrefixNamespaced(prefix)
                        .sortAlphabetically()
                        .stream();
            }
        }
        return Stream.empty();
    }

    @Override
    public String getShortDesc() {
        return "Craft items recursively using inventory, crafting tables, stonecutters, and furnaces";
    }

    @Override
    public List<String> getLongDesc() {
        return Arrays.asList(
                "Plans and executes recursive crafting, stonecutting, and smelting recipes using inventory, nearby/portable workstations, SupplyProcess storage, and optional raw-material gathering.",
                "",
                "Usage:",
                "> craft [--gather|--no-gather] <item> [count] - Craft the specified item (default count 1)",
                "> craft status - Show current crafting step or active furnaces",
                "> craft cancel - Safely close container, reclaim placed workstations if enabled, and cancel"
        );
    }
}
