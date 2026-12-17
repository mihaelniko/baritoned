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

package baritone.command.manager;

import baritone.Baritone;
import baritone.api.IBaritone;
import baritone.api.command.ICommand;
import baritone.api.command.argument.ICommandArgument;
import baritone.api.command.exception.CommandException;
import baritone.api.command.exception.CommandUnhandledException;
import baritone.api.command.exception.ICommandException;
import baritone.api.command.helpers.TabCompleteHelper;
import baritone.api.command.manager.ICommandManager;
import baritone.api.command.registry.Registry;
import baritone.api.utils.Helper;
import baritone.api.utils.Pair;
import baritone.command.argument.ArgConsumer;
import baritone.command.argument.CommandArguments;
import baritone.command.argument.CommandTokenizer;
import baritone.command.defaults.DefaultCommands;
import baritone.command.macro.MacroManager;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/**
 * The default, internal implementation of {@link ICommandManager} with CLI 2.0 quoting,
 * command chaining ({@code ;} / {@code &&}), and persistent macro dispatch.
 *
 * @author Brady
 * @since 9/21/2019
 */
public class CommandManager implements ICommandManager {

    public static final int MAX_MACRO_DEPTH = 8;

    private final Registry<ICommand> registry = new Registry<>();
    private final Baritone baritone;
    private final MacroManager macroManager;
    private final ThreadLocal<Integer> macroDepth = ThreadLocal.withInitial(() -> 0);

    public CommandManager(Baritone baritone) {
        this.baritone = baritone;
        this.macroManager = new MacroManager(baritone != null ? baritone.getDirectory().resolve("macros.json") : null);
        if (baritone != null) {
            DefaultCommands.createAll(baritone).forEach(this.registry::register);
        }
    }

    public MacroManager getMacroManager() {
        return this.macroManager;
    }

    @Override
    public IBaritone getBaritone() {
        return this.baritone;
    }

    @Override
    public Registry<ICommand> getRegistry() {
        return this.registry;
    }

    @Override
    public ICommand getCommand(String name) {
        if (name == null) {
            return null;
        }
        String lower = name.toLowerCase(Locale.US);
        for (ICommand command : this.registry.entries) {
            if (command.getNames().contains(lower)) {
                return command;
            }
        }
        return null;
    }

    @Override
    public boolean execute(String string) {
        if (string == null || string.trim().isEmpty()) {
            return false;
        }
        if (isMacroDefinitionCommand(string)) {
            return this.executeSingle(expand(string));
        }
        List<CommandTokenizer.ChainSegment> chain = CommandTokenizer.splitChain(string);
        if (chain.size() <= 1) {
            return this.execute(expand(string));
        }
        boolean anyExecuted = false;
        boolean lastOk = true;
        for (CommandTokenizer.ChainSegment seg : chain) {
            if (seg.text.isEmpty()) {
                continue;
            }
            if (seg.opBefore == CommandTokenizer.ChainOp.AND && !lastOk) {
                continue;
            }
            lastOk = this.executeSingle(expand(seg.text));
            if (lastOk) {
                anyExecuted = true;
            }
        }
        return anyExecuted;
    }

    /**
     * Prevents {@code macro set <name> <cmd1> && <cmd2>} (and its aliases {@code macros}/{@code alias}
     * with {@code set}/{@code add}) from having its macro body split at top-level {@code ;}/{@code &&}
     * before {@code MacroCommand} stores it.
     */
    public static boolean isMacroDefinitionCommand(String raw) {
        String trimmed = stripLeadingWhitespace(raw);
        String[] parts = trimmed.split("\\s+", 3);
        if (parts.length < 3) {
            return false;
        }
        String cmd = parts[0].toLowerCase(Locale.US);
        String sub = parts[1].toLowerCase(Locale.US);
        boolean isMacroCmd = "macro".equals(cmd) || "macros".equals(cmd) || "alias".equals(cmd);
        boolean isSetSub = "set".equals(sub) || "add".equals(sub);
        return isMacroCmd && isSetSub;
    }

    @Override
    public boolean execute(Pair<String, List<ICommandArgument>> expanded) {
        return executeSingle(expanded);
    }

    private boolean executeSingle(Pair<String, List<ICommandArgument>> expanded) {
        ExecutionWrapper execution = this.from(expanded);
        if (execution != null) {
            return execution.execute();
        }
        // Fallback to user-defined macro invocation with recursion protection
        String label = expanded.first();
        if (macroManager.hasMacro(label)) {
            List<String> argValues = new ArrayList<>(expanded.second().size());
            for (ICommandArgument arg : expanded.second()) {
                argValues.add(arg.getValue());
            }
            return executeMacro(label, argValues);
        }
        return false;
    }

    /**
     * Executes a named macro with positional arguments under {@link #MAX_MACRO_DEPTH} recursion protection.
     */
    public boolean executeMacro(String name, List<String> argValues) {
        String macroBody = macroManager.getMacro(name);
        if (macroBody == null) {
            return false;
        }
        int depth = macroDepth.get();
        if (depth >= MAX_MACRO_DEPTH) {
            Helper.HELPER.logDirect("Macro recursion limit (" + MAX_MACRO_DEPTH + ") exceeded for '" + name + "'");
            return false;
        }
        String expandedBody = MacroManager.expandBody(macroBody, argValues);
        macroDepth.set(depth + 1);
        try {
            return this.execute(expandedBody);
        } finally {
            if (depth == 0) {
                macroDepth.remove();
            } else {
                macroDepth.set(depth);
            }
        }
    }

    @Override
    public Stream<String> tabComplete(Pair<String, List<ICommandArgument>> expanded) {
        ExecutionWrapper execution = this.from(expanded);
        return execution == null ? Stream.empty() : execution.tabComplete();
    }

    @Override
    public Stream<String> tabComplete(String prefix) {
        CommandTokenizer.ChainSegment active = CommandTokenizer.activeChainSegment(prefix);
        Pair<String, List<ICommandArgument>> pair = expand(active.text, true);
        String label = pair.first();
        List<ICommandArgument> args = pair.second();
        if (args.isEmpty()) {
            return new TabCompleteHelper()
                    .addCommands(this)
                    .append(this.macroManager.getMacroNames().stream())
                    .filterPrefix(label)
                    .stream();
        } else {
            return tabComplete(pair);
        }
    }

    private ExecutionWrapper from(Pair<String, List<ICommandArgument>> expanded) {
        String label = expanded.first();
        ArgConsumer args = new ArgConsumer(this, expanded.second());

        ICommand command = this.getCommand(label);
        return command == null ? null : new ExecutionWrapper(command, label, args);
    }

    private static Pair<String, List<ICommandArgument>> expand(String string, boolean preserveEmptyLast) {
        String trimmedLead = string == null ? "" : stripLeadingWhitespace(string);
        String[] split = trimmedLead.split("\\s", 2);
        String label = split.length > 0 ? split[0] : "";
        String remainder = trimmedLead.substring(label.length());
        List<ICommandArgument> args = CommandArguments.from(remainder, preserveEmptyLast);
        return new Pair<>(label, args);
    }

    public static Pair<String, List<ICommandArgument>> expand(String string) {
        return expand(string, false);
    }

    private static String stripLeadingWhitespace(String s) {
        int i = 0;
        int len = s.length();
        while (i < len && Character.isWhitespace(s.charAt(i))) {
            i++;
        }
        return i == 0 ? s : s.substring(i);
    }

    private static final class ExecutionWrapper {

        private final ICommand command;
        private final String label;
        private final ArgConsumer args;

        private ExecutionWrapper(ICommand command, String label, ArgConsumer args) {
            this.command = command;
            this.label = label;
            this.args = args;
        }

        private boolean execute() {
            try {
                this.command.execute(this.label, this.args);
                return true;
            } catch (Throwable t) {
                ICommandException exception = t instanceof ICommandException
                        ? (ICommandException) t
                        : new CommandUnhandledException(t);

                exception.handle(command, args.getArgs());
                return false;
            }
        }

        private Stream<String> tabComplete() {
            try {
                return this.command.tabComplete(this.label, this.args);
            } catch (CommandException ignored) {
                // NOP
            } catch (Throwable t) {
                t.printStackTrace();
            }
            return Stream.empty();
        }
    }
}
