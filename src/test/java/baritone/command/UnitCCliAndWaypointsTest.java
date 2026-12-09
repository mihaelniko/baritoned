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

package baritone.command;

import baritone.TestBootstrap;
import baritone.api.cache.IWaypoint;
import baritone.api.cache.Waypoint;
import baritone.api.command.ICommand;
import baritone.api.command.argument.IArgConsumer;
import baritone.api.command.argument.ICommandArgument;
import baritone.api.command.exception.CommandException;
import baritone.api.command.exception.CommandInvalidStateException;
import baritone.api.utils.BetterBlockPos;
import baritone.api.utils.Pair;
import baritone.cache.WaypointCollection;
import baritone.cache.WaypointCoordinateLinker;
import baritone.command.argument.CommandArguments;
import baritone.command.argument.CommandTokenizer;
import baritone.command.macro.MacroManager;
import baritone.command.manager.CommandManager;
import baritone.utils.WaypointRenderer;
import net.minecraft.world.level.Level;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.awt.*;
import java.nio.file.Path;
import java.util.*;
import java.util.List;
import java.util.concurrent.*;
import java.util.stream.Stream;

import static org.junit.Assert.*;

/**
 * Unit tests for Sub-Project 5 Unit C: CLI 2.0 (quoting, escaping, chaining, macros, tab ranges)
 * and Waypoints 2.0 (thread safety, rename/move, JSON export/import, 8:1 linking, 3D culling).
 */
public class UnitCCliAndWaypointsTest {

    @BeforeClass
    public static void bootstrap() {
        TestBootstrap.init();
    }

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void tokenizerHandlesQuotesEscapesChainsAndTabRanges() {
        List<ICommandArgument> args = CommandArguments.from("save user \"My Cool Base\" 'single arg' a\\ b");
        assertEquals(5, args.size());
        assertEquals("save", args.get(0).getValue());
        assertEquals("user", args.get(1).getValue());
        assertEquals("My Cool Base", args.get(2).getValue());
        assertEquals("single arg", args.get(3).getValue());
        assertEquals("a b", args.get(4).getValue());
        assertTrue(args.get(2).getRawRest().startsWith("\"My Cool Base\""));

        // Preserves trailing empty token for tab completion after whitespace
        List<ICommandArgument> trailing = CommandArguments.from("build \"my house\" ", true);
        assertEquals(3, trailing.size());
        assertEquals("", trailing.get(2).getValue());

        // Chain splitting ignores separators inside quotes
        List<CommandTokenizer.ChainSegment> chain = CommandTokenizer.splitChain(
                "wp save user \"base; #1\" && goto 10 64 20 ; echo 'a && b'"
        );
        assertEquals(3, chain.size());
        assertEquals("wp save user \"base; #1\"", chain.get(0).text);
        assertEquals(CommandTokenizer.ChainOp.START, chain.get(0).opBefore);
        assertEquals("goto 10 64 20", chain.get(1).text);
        assertEquals(CommandTokenizer.ChainOp.AND, chain.get(1).opBefore);
        assertEquals("echo 'a && b'", chain.get(2).text);
        assertEquals(CommandTokenizer.ChainOp.ALWAYS, chain.get(2).opBefore);

        // Leading whitespace trimmed cleanly in CommandManager.expand
        Pair<String, List<ICommandArgument>> expanded = CommandManager.expand("   goto 1 2 3");
        assertEquals("goto", expanded.first());
        assertEquals(3, expanded.second().size());

        // Tab-completion range calculation inside quoted tokens and after chains
        String quotedPrefix = "build \"my sch";
        assertEquals(6, CommandTokenizer.lastTokenStart(quotedPrefix));
        String chainedPrefix = "set allowBreak true; go";
        assertEquals(21, CommandTokenizer.lastTokenStart(chainedPrefix));
        assertEquals("go", CommandTokenizer.activeChainSegment(chainedPrefix).text);
        assertEquals("\"hello world\"", CommandTokenizer.quoteIfNeeded("hello world"));
        assertEquals("simple", CommandTokenizer.quoteIfNeeded("simple"));
    }

    @Test
    public void macroManagerPersistsExpandsAndCommandManagerExecutesChainsWithRecursionGuard() throws Exception {
        Path macroFile = tmp.newFolder("macros").toPath().resolve("macros.json");
        MacroManager mm = new MacroManager(macroFile);
        mm.setMacro("prep", "step $1; step $2; tail $*");
        assertEquals("step alpha; step beta; tail alpha beta gamma",
                MacroManager.expandBody(mm.getMacro("prep"), Arrays.asList("alpha", "beta", "gamma")));

        // Round-trip persistence from disk
        MacroManager reloaded = new MacroManager(macroFile);
        assertTrue(reloaded.hasMacro("prep"));
        assertEquals("step $1; step $2; tail $*", reloaded.getMacro("prep"));
        assertTrue(reloaded.removeMacro("prep"));
        assertFalse(new MacroManager(macroFile).hasMacro("prep"));

        // CommandManager chain execution (; vs &&) + macro invocation + recursion cap
        CommandManager cm = new CommandManager(null);
        List<String> executed = new ArrayList<>();
        cm.getRegistry().register(new TestCommand("rec", (label, args) -> {
            String v = args.getString();
            if ("fail".equals(v)) {
                throw new CommandInvalidStateException("intentional fail");
            }
            executed.add(v);
        }));

        // '&&' stops on failure; ';' continues
        cm.execute("rec first && rec fail && rec skipped ; rec after");
        assertEquals(Arrays.asList("first", "after"), executed);

        executed.clear();
        cm.getMacroManager().setMacro("combo", "rec $1; rec $2");
        assertTrue(cm.execute("combo one two"));
        assertEquals(Arrays.asList("one", "two"), executed);

        // Self-recursive macro terminates cleanly via MAX_MACRO_DEPTH without StackOverflowError
        cm.getMacroManager().setMacro("loop", "loop");
        assertFalse(cm.execute("loop"));
    }

    @Test
    public void waypointCollectionSupportsRenameMoveJsonRoundTripAndConcurrentAccess() throws Exception {
        Path dir = tmp.newFolder("wp").toPath();
        WaypointCollection col = new WaypointCollection(dir);

        IWaypoint wp = new Waypoint("old base", IWaypoint.Tag.HOME, new BetterBlockPos(100, 64, -200), 12345L);
        col.addWaypoint(wp);
        assertEquals(1, col.getAllWaypoints().size());

        IWaypoint renamed = col.renameWaypoint(wp, "new base");
        assertNotNull(renamed);
        assertEquals("new base", renamed.getName());
        assertEquals(wp.getLocation(), renamed.getLocation());

        IWaypoint moved = col.moveWaypoint(renamed, new BetterBlockPos(150, 70, -250));
        assertNotNull(moved);
        assertEquals(new BetterBlockPos(150, 70, -250), moved.getLocation());
        assertEquals(1, col.getByTag(IWaypoint.Tag.HOME).size());

        // Export to JSON and import into a fresh collection
        Path jsonPath = tmp.newFolder("export").toPath().resolve("waypoints.json");
        assertEquals(1, col.exportJson(jsonPath));

        WaypointCollection imported = new WaypointCollection(tmp.newFolder("wp2").toPath());
        assertEquals(1, imported.importJson(jsonPath));
        // Re-importing identical waypoints adds 0 duplicates
        assertEquals(0, imported.importJson(jsonPath));
        IWaypoint loaded = imported.getMostRecentByTag(IWaypoint.Tag.HOME);
        assertNotNull(loaded);
        assertEquals("new base", loaded.getName());
        assertEquals(new BetterBlockPos(150, 70, -250), loaded.getLocation());

        // Concurrent readers & writers must never throw ConcurrentModificationException
        ExecutorService pool = Executors.newFixedThreadPool(4);
        List<Callable<Void>> tasks = new ArrayList<>();
        for (int t = 0; t < 4; t++) {
            final int tid = t;
            tasks.add(() -> {
                for (int i = 0; i < 20; i++) {
                    IWaypoint w = new Waypoint("w_" + tid + "_" + i, IWaypoint.Tag.USER, new BetterBlockPos(tid * 100 + i, 64, i), 1000L + i);
                    col.addWaypoint(w);
                    col.getAllWaypoints().size();
                    col.getByTag(IWaypoint.Tag.USER).size();
                }
                return null;
            });
        }
        for (Future<Void> f : pool.invokeAll(tasks)) {
            f.get();
        }
        pool.shutdownNow();
        assertEquals(81, col.getAllWaypoints().size());
    }

    @Test
    public void waypointCoordinateLinkerAndRendererCullingWorkAccurately() {
        // Positive & negative Overworld -> Nether floor division by 8
        assertEquals(new BetterBlockPos(10, 64, -2), WaypointCoordinateLinker.toNether(new BetterBlockPos(85, 64, -9)));
        assertEquals(new BetterBlockPos(-1, 64, -1), WaypointCoordinateLinker.toNether(new BetterBlockPos(-1, 64, -8)));
        assertEquals(new BetterBlockPos(80, 64, -16), WaypointCoordinateLinker.toOverworld(new BetterBlockPos(10, 64, -2)));

        var owLink = WaypointCoordinateLinker.linkForDimension(new BetterBlockPos(800, 64, -160), Level.OVERWORLD);
        assertTrue(owLink.isPresent());
        assertEquals(Level.NETHER, owLink.get().targetDimension);
        assertEquals(new BetterBlockPos(100, 64, -20), owLink.get().position);

        var netherLink = WaypointCoordinateLinker.linkForDimension(new BetterBlockPos(100, 64, -20), Level.NETHER);
        assertTrue(netherLink.isPresent());
        assertEquals(Level.OVERWORLD, netherLink.get().targetDimension);
        assertEquals(new BetterBlockPos(800, 64, -160), netherLink.get().position);

        assertTrue(WaypointCoordinateLinker.linkForDimension(new BetterBlockPos(0, 64, 0), Level.END).isEmpty());

        // Renderer culling & per-tag color mapping
        List<IWaypoint> wps = Arrays.asList(
                new Waypoint("near", IWaypoint.Tag.HOME, new BetterBlockPos(10, 64, 0), 1L),
                new Waypoint("far", IWaypoint.Tag.DEATH, new BetterBlockPos(500, 64, 0), 2L)
        );
        List<IWaypoint> visible = WaypointRenderer.filterVisible(wps, 0, 64, 0, 100);
        assertEquals(1, visible.size());
        assertEquals("near", visible.get(0).getName());
        assertEquals(2, WaypointRenderer.filterVisible(wps, 0, 64, 0, 0).size());
        assertEquals(Color.RED, WaypointRenderer.colorForTag(IWaypoint.Tag.DEATH));
        assertEquals(Color.CYAN, WaypointRenderer.colorForTag(IWaypoint.Tag.HOME));
    }

    @Test
    public void macroSetPreservesChainedOperatorsWithoutPrematureSplitting() {
        CommandManager cm = new CommandManager(null);
        List<String> executed = new ArrayList<>();
        cm.getRegistry().register(new TestCommand("macro", (label, args) -> {
            String sub = args.getString();
            assertEquals("set", sub);
            String name = args.getString();
            String body = args.rawRest();
            cm.getMacroManager().setMacro(name, body);
        }));
        cm.getRegistry().register(new TestCommand("step1", (label, args) -> executed.add("step1:" + args.getString())));
        cm.getRegistry().register(new TestCommand("step2", (label, args) -> executed.add("step2:" + args.getString())));

        assertTrue(cm.execute("macro set combo step1 \"$1\" && step2 $2"));
        assertTrue("macro set must not execute chained second segment immediately", executed.isEmpty());
        assertEquals("step1 \"$1\" && step2 $2", cm.getMacroManager().getMacro("combo"));

        assertTrue(cm.execute("combo \"hello world\" 42"));
        assertEquals(Arrays.asList("step1:hello world", "step2:42"), executed);
    }

    @FunctionalInterface
    private interface TestAction {
        void run(String label, IArgConsumer args) throws CommandException;
    }

    private static final class TestCommand implements ICommand {
        private final String name;
        private final TestAction action;

        TestCommand(String name, TestAction action) {
            this.name = name;
            this.action = action;
        }

        @Override
        public void execute(String label, IArgConsumer args) throws CommandException {
            action.run(label, args);
        }

        @Override
        public Stream<String> tabComplete(String label, IArgConsumer args) {
            return Stream.empty();
        }

        @Override
        public String getShortDesc() {
            return "";
        }

        @Override
        public List<String> getLongDesc() {
            return Collections.emptyList();
        }

        @Override
        public List<String> getNames() {
            return Collections.singletonList(name);
        }
    }
}
