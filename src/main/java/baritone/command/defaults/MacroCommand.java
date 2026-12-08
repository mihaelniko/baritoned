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
import baritone.command.macro.MacroManager;
import baritone.command.manager.CommandManager;

import java.util.*;
import java.util.stream.Stream;

public class MacroCommand extends Command {

    public MacroCommand(IBaritone baritone) {
        super(baritone, "macro", "macros", "alias");
    }

    @Override
    public void execute(String label, IArgConsumer args) throws CommandException {
        if (!(baritone.getCommandManager() instanceof CommandManager cm)) {
            throw new CommandInvalidStateException("MacroManager unavailable");
        }
        MacroManager macros = cm.getMacroManager();
        String action = args.hasAny() ? args.getString().toLowerCase(Locale.US) : "list";
        switch (action) {
            case "set":
            case "add": {
                args.requireMin(2);
                String name = args.getString();
                String body = args.rawRest();
                macros.setMacro(name, body);
                logDirect(String.format("Saved macro '%s' -> %s", name, body));
                break;
            }
            case "remove":
            case "delete":
            case "rm": {
                args.requireExactly(1);
                String name = args.getString();
                if (macros.removeMacro(name)) {
                    logDirect("Removed macro '" + name + "'");
                } else {
                    throw new CommandInvalidStateException("No macro named '" + name + "'");
                }
                break;
            }
            case "list": {
                args.requireMax(0);
                Map<String, String> all = macros.listMacros();
                if (all.isEmpty()) {
                    logDirect("No macros defined. Use: macro set <name> <commands...>");
                } else {
                    logDirect("Defined macros (" + all.size() + "):");
                    for (Map.Entry<String, String> e : all.entrySet()) {
                        logDirect("  " + e.getKey() + " = " + e.getValue());
                    }
                }
                break;
            }
            case "run": {
                args.requireMin(1);
                String name = args.getString();
                String body = macros.getMacro(name);
                if (body == null) {
                    throw new CommandInvalidStateException("No macro named '" + name + "'");
                }
                List<String> macroArgs = new ArrayList<>();
                while (args.hasAny()) {
                    macroArgs.add(args.getString());
                }
                String expanded = MacroManager.expandBody(body, macroArgs);
                cm.execute(expanded);
                break;
            }
            default:
                throw new CommandInvalidStateException("Unknown macro subcommand: " + action + " (expected set, remove, list, run)");
        }
    }

    @Override
    public Stream<String> tabComplete(String label, IArgConsumer args) throws CommandException {
        if (args.hasExactlyOne()) {
            return new TabCompleteHelper()
                    .append("set", "remove", "list", "run")
                    .filterPrefix(args.getString())
                    .stream();
        }
        String sub = args.getString().toLowerCase(Locale.US);
        if (("remove".equals(sub) || "delete".equals(sub) || "rm".equals(sub) || "run".equals(sub))
                && args.hasExactlyOne()
                && baritone.getCommandManager() instanceof CommandManager cm) {
            return new TabCompleteHelper()
                    .append(cm.getMacroManager().getMacroNames().stream())
                    .filterPrefix(args.getString())
                    .stream();
        }
        return Stream.empty();
    }

    @Override
    public String getShortDesc() {
        return "Define and run persistent command macros/aliases";
    }

    @Override
    public List<String> getLongDesc() {
        return Arrays.asList(
                "Create persistent user command macros supporting $1..$9, $*, and command chaining (; or &&).",
                "",
                "Usage:",
                "> macro set <name> <commands...> - Define or overwrite a macro",
                "> macro remove <name> - Delete a macro",
                "> macro list - List all saved macros",
                "> macro run <name> [args...] - Execute a macro (or invoke directly as #<name> [args...])"
        );
    }
}
