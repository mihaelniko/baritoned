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

import java.util.*;
import java.util.stream.Stream;

/**
 * CLI command {@code #smelt [--gather|--no-gather] <input_or_output_item> [count]}
 * (aliases: {@code smelt}, {@code cook}), {@code #smelt status}, and {@code #smelt cancel|stop}.
 */
public class SmeltCommand extends Command {

    public SmeltCommand(IBaritone baritone) {
        super(baritone, "smelt", "cook");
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
                    : "CraftProcess is idle. Usage: smelt [--gather|--no-gather] <input_or_output_item> [count]");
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
            logDirect("Cancelled smelting task");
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

        if (craft.smelt(item, count, gatherOverride)) {
            logDirect("Started: " + craft.statusSummary());
        } else {
            String summary = craft.statusSummary();
            if (summary != null && !summary.isEmpty() && !"Idle".equalsIgnoreCase(summary)) {
                logDirect(summary);
            } else {
                logDirect("Cannot smelt " + count + "x " + BuiltInRegistries.ITEM.getKey(item).getPath());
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
            Stream<String> items = completeSmeltableItems(prefix);
            return Stream.concat(keywords, items);
        }
        if (args.has(2)) {
            String first = args.getString().toLowerCase(Locale.ROOT);
            if (("--gather".equals(first) || "--no-gather".equals(first)) && args.hasExactlyOne()) {
                return completeSmeltableItems(args.getString());
            }
        }
        return Stream.empty();
    }

    private static Stream<String> completeSmeltableItems(String prefix) {
        RecipeCatalog catalog = RecipeCatalog.getInstance();
        Set<String> ids = new LinkedHashSet<>();
        for (Item in : catalog.smeltableInputs()) {
            ids.add(BuiltInRegistries.ITEM.getKey(in).toString());
        }
        for (Item out : catalog.smeltableOutputs()) {
            ids.add(BuiltInRegistries.ITEM.getKey(out).toString());
        }
        return new TabCompleteHelper()
                .append(ids.stream())
                .filterPrefixNamespaced(prefix)
                .sortAlphabetically()
                .stream();
    }

    @Override
    public String getShortDesc() {
        return "Smelt, blast, or smoke items across parallel furnaces with minimal-waste fuel budgeting";
    }

    @Override
    public List<String> getLongDesc() {
        return Arrays.asList(
                "Smelts items across nearby or portable Furnaces, Blast Furnaces, and Smokers in parallel. Accepts either a smeltable input (e.g. raw_iron) or output (e.g. iron_ingot).",
                "",
                "Usage:",
                "> smelt [--gather|--no-gather] <input_or_output_item> [count] - Smelt the specified item (default count 1)",
                "> smelt status - Show current smelting progress and active furnaces",
                "> smelt cancel - Safely close container, reclaim placed workstations if enabled, and cancel"
        );
    }
}
