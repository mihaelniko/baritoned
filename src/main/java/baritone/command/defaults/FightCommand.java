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
import baritone.api.command.datatypes.EntityClassById;
import baritone.api.command.exception.CommandException;
import baritone.api.command.exception.CommandInvalidStateException;
import baritone.api.command.helpers.TabCompleteHelper;
import baritone.api.process.ICombatProcess;
import net.minecraft.core.registries.BuiltInRegistries;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/**
 * Shorthand CLI command {@code #fight} / {@code #hunt} for explicit offensive hunting:
 * {@code #fight [hostiles | <entity...>]}, {@code #fight status}, {@code #fight cancel|stop}.
 */
public class FightCommand extends Command {

    public FightCommand(IBaritone baritone) {
        super(baritone, "fight", "hunt");
    }

    @Override
    public void execute(String label, IArgConsumer args) throws CommandException {
        ICombatProcess combat = baritone.getCombatProcess();
        if (combat == null) {
            throw new CommandInvalidStateException("CombatProcess is unavailable");
        }
        if (!args.hasAny()) {
            combat.huntHostiles();
            logDirect("Hunting all hostile mobs");
            return;
        }
        String first = args.peekString().toLowerCase(Locale.ROOT);
        if ("status".equals(first)) {
            args.getString();
            args.requireMax(0);
            logDirect(CombatCommand.formatStatus(combat));
            return;
        }
        if ("cancel".equals(first) || "stop".equals(first)) {
            args.getString();
            args.requireMax(0);
            combat.cancel();
            logDirect("Stopped hunting (" + combat.statusSummary() + ")");
            return;
        }
        CombatCommand.executeHuntArgs(combat, args);
        logDirect("Started hunting (" + combat.statusSummary() + ")");
    }

    @Override
    public Stream<String> tabComplete(String label, IArgConsumer args) throws CommandException {
        if (args.hasExactlyOne()) {
            String prefix = args.getString();
            Stream<String> keywords = new TabCompleteHelper()
                    .append("hostiles", "status", "cancel", "stop")
                    .filterPrefix(prefix)
                    .stream();
            Stream<String> entities = new TabCompleteHelper()
                    .append(BuiltInRegistries.ENTITY_TYPE.keySet().stream().map(Object::toString))
                    .filterPrefixNamespaced(prefix)
                    .sortAlphabetically()
                    .stream();
            return Stream.concat(keywords, entities);
        }
        while (args.has(2)) {
            args.getString();
        }
        return args.tabCompleteDatatype(EntityClassById.INSTANCE);
    }

    @Override
    public String getShortDesc() {
        return "Actively hunt hostile mobs or specific entity types";
    }

    @Override
    public List<String> getLongDesc() {
        return Arrays.asList(
                "Shorthand for explicit #combat hunt. To defend yourself without interrupting #mine or #build, use #combat defend instead.",
                "",
                "Usage:",
                "> fight [hostiles] - Actively hunt nearby hostile mobs",
                "> fight <entity1> [entity2 ...] - Actively hunt specific entity types (e.g. skeleton creeper)",
                "> fight status - Show current combat status",
                "> fight cancel - Stop hunting"
        );
    }
}
