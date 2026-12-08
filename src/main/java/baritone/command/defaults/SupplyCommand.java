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
import baritone.api.process.ISupplyProcess;
import net.minecraft.world.item.Item;

import java.util.*;
import java.util.stream.Stream;

public class SupplyCommand extends Command {

    public SupplyCommand(IBaritone baritone) {
        super(baritone, "supply", "restock");
    }

    @Override
    public void execute(String label, IArgConsumer args) throws CommandException {
        ISupplyProcess supply = baritone.getSupplyProcess();
        if (supply == null) {
            throw new CommandInvalidStateException("SupplyProcess is unavailable");
        }
        String action = args.hasAny() ? args.getString().toLowerCase(Locale.ROOT) : "status";
        switch (action) {
            case "fetch":
            case "get": {
                Item item = args.getDatatypeFor(ItemById.INSTANCE);
                int count = args.hasAny() ? args.getAs(Integer.class) : 64;
                args.requireMax(0);
                if (count <= 0) {
                    throw new CommandInvalidStateException("Count must be positive");
                }
                Map<Item, Integer> req = Collections.singletonMap(item, count);
                if (supply.requestRestock(req)) {
                    logDirect(String.format("Supplying %dx %s", count, item));
                } else {
                    logDirect("Unable to schedule supply request");
                }
                break;
            }
            case "offload":
            case "deposit": {
                args.requireMax(0);
                if (supply.requestOffload(Collections.emptySet())) {
                    logDirect("Starting inventory offload");
                } else {
                    logDirect("Unable to schedule inventory offload");
                }
                break;
            }
            case "cancel":
            case "stop": {
                args.requireMax(0);
                supply.cancel();
                logDirect("Cancelled supply task");
                break;
            }
            case "status": {
                args.requireMax(0);
                logDirect(supply.isSupplying() ? "Active: " + supply.displayName0() : "SupplyProcess is idle");
                break;
            }
            default:
                throw new CommandInvalidStateException("Unknown supply subcommand: " + action + " (expected fetch, offload, status, cancel)");
        }
    }

    @Override
    public Stream<String> tabComplete(String label, IArgConsumer args) throws CommandException {
        if (args.hasExactlyOne()) {
            return new TabCompleteHelper()
                    .append("fetch", "offload", "status", "cancel")
                    .filterPrefix(args.getString())
                    .stream();
        }
        String sub = args.getString().toLowerCase(Locale.ROOT);
        if (("fetch".equals(sub) || "get".equals(sub)) && args.hasExactlyOne()) {
            return args.tabCompleteDatatype(ItemById.INSTANCE);
        }
        return Stream.empty();
    }

    @Override
    public String getShortDesc() {
        return "Restock or offload items using shulker boxes and chests";
    }

    @Override
    public List<String> getLongDesc() {
        return Arrays.asList(
                "Uses SupplyProcess to fetch items from carried shulker boxes, chests, barrels, or ender chests, or offload surplus inventory.",
                "",
                "Usage:",
                "> supply fetch <item> [count] - Restock the specified item",
                "> supply offload - Deposit surplus items into a shulker box or storage chest",
                "> supply status - Show current supply status",
                "> supply cancel - Cancel the active supply operation"
        );
    }
}
