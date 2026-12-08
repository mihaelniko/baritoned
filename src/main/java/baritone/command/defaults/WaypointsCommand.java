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
import baritone.api.cache.IWaypoint;
import baritone.api.cache.IWaypointCollection;
import baritone.api.cache.IWorldData;
import baritone.api.cache.Waypoint;
import baritone.api.command.Command;
import baritone.api.command.argument.IArgConsumer;
import baritone.api.command.datatypes.ForWaypoints;
import baritone.api.command.datatypes.RelativeBlockPos;
import baritone.api.command.datatypes.RelativeFile;
import baritone.api.command.exception.CommandException;
import baritone.api.command.exception.CommandInvalidStateException;
import baritone.api.command.exception.CommandInvalidTypeException;
import baritone.api.command.helpers.Paginator;
import baritone.api.command.helpers.TabCompleteHelper;
import baritone.api.pathing.goals.Goal;
import baritone.api.pathing.goals.GoalBlock;
import baritone.api.utils.BetterBlockPos;
import baritone.cache.WaypointCollection;
import baritone.cache.WaypointCoordinateLinker;
import baritone.command.argument.CommandTokenizer;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static baritone.api.command.IBaritoneChatControl.FORCE_COMMAND_PREFIX;

public class WaypointsCommand extends Command {

    // WeakHashMap avoids retaining closed IWorldData instances forever
    private final Map<IWorldData, List<IWaypoint>> deletedWaypoints = new WeakHashMap<>();

    public WaypointsCommand(IBaritone baritone) {
        super(baritone, "waypoints", "waypoint", "wp");
    }

    @Override
    public void execute(String label, IArgConsumer args) throws CommandException {
        Action action = args.hasAny() ? Action.getByName(args.getString()) : Action.LIST;
        if (action == null) {
            throw new CommandInvalidTypeException(args.consumed(), "an action");
        }
        IWaypointCollection collection = ForWaypoints.waypoints(this.baritone);
        if (collection == null) {
            throw new CommandInvalidStateException("No active world data for waypoints");
        }

        BetterBlockPos playerPos = ctx.player() != null ? ctx.playerFeet() : null;
        BiFunction<IWaypoint, Action, Component> toComponent = (waypoint, _action) -> {
            MutableComponent component = Component.literal("");
            MutableComponent tagComponent = Component.literal(waypoint.getTag().name() + " ");
            tagComponent.setStyle(tagComponent.getStyle().withColor(ChatFormatting.GRAY));
            String name = waypoint.getName();
            MutableComponent nameComponent = Component.literal(!name.isEmpty() ? name : "<empty>");
            nameComponent.setStyle(nameComponent.getStyle().withColor(!name.isEmpty() ? ChatFormatting.GRAY : ChatFormatting.DARK_GRAY));
            component.append(tagComponent);
            component.append(nameComponent);
            if (playerPos != null) {
                int dist = (int) Math.round(Math.sqrt(playerPos.distSqr(waypoint.getLocation())));
                MutableComponent distComp = Component.literal(String.format(" (%dm)", dist));
                distComp.setStyle(distComp.getStyle().withColor(ChatFormatting.AQUA));
                component.append(distComp);
            }
            MutableComponent timestamp = Component.literal(" @ " + new Date(waypoint.getCreationTimestamp()));
            timestamp.setStyle(timestamp.getStyle().withColor(ChatFormatting.DARK_GRAY));
            component.append(timestamp);
            component.setStyle(component.getStyle()
                    .withHoverEvent(new HoverEvent.ShowText(
                            Component.literal("Click to select")
                    ))
                    .withClickEvent(new ClickEvent.RunCommand(
                            String.format(
                                    "%s%s %s %s @ %d",
                                    FORCE_COMMAND_PREFIX,
                                    label,
                                    _action.names[0],
                                    waypoint.getTag().getName(),
                                    waypoint.getCreationTimestamp()
                            ))
                    ));
            return component;
        };
        Function<IWaypoint, Component> transform = waypoint ->
                toComponent.apply(waypoint, action == Action.LIST ? Action.INFO : action);

        if (action == Action.LIST) {
            IWaypoint.Tag tag = args.hasAny() ? IWaypoint.Tag.getByName(args.peekString()) : null;
            if (tag != null) {
                args.get();
            }
            boolean sortByDistance = false;
            if (args.hasAny()) {
                String maybeSort = args.peekString().toLowerCase(Locale.ROOT);
                if ("nearest".equals(maybeSort) || "distance".equals(maybeSort) || "dist".equals(maybeSort)) {
                    sortByDistance = true;
                    args.get();
                } else if ("recent".equals(maybeSort)) {
                    args.get();
                }
            }
            IWaypoint[] waypoints = tag != null
                    ? ForWaypoints.getWaypointsByTag(this.baritone, tag)
                    : ForWaypoints.getWaypoints(this.baritone);
            if (sortByDistance && playerPos != null) {
                Arrays.sort(waypoints, Comparator.comparingDouble(wp -> playerPos.distSqr(wp.getLocation())));
            }
            if (waypoints.length > 0) {
                args.requireMax(1);
                boolean finalSortByDist = sortByDistance;
                Paginator.paginate(
                        args,
                        waypoints,
                        () -> logDirect(
                                tag != null
                                        ? String.format("All waypoints by tag %s%s:", tag.name(), finalSortByDist ? " (nearest)" : "")
                                        : "All waypoints" + (finalSortByDist ? " (nearest):" : ":")
                        ),
                        transform,
                        String.format(
                                "%s%s %s%s%s",
                                FORCE_COMMAND_PREFIX,
                                label,
                                action.names[0],
                                tag != null ? " " + tag.getName() : "",
                                finalSortByDist ? " nearest" : ""
                        )
                );
            } else {
                args.requireMax(0);
                throw new CommandInvalidStateException(
                        tag != null
                                ? "No waypoints found by that tag"
                                : "No waypoints found"
                );
            }
        } else if (action == Action.NEAREST) {
            IWaypoint.Tag tag = args.hasAny() ? IWaypoint.Tag.getByName(args.peekString()) : null;
            if (tag != null) {
                args.get();
            }
            args.requireMax(0);
            if (playerPos == null) {
                throw new CommandInvalidStateException("Player position unavailable");
            }
            IWaypoint[] waypoints = tag != null
                    ? ForWaypoints.getWaypointsByTag(this.baritone, tag)
                    : ForWaypoints.getWaypoints(this.baritone);
            if (waypoints.length == 0) {
                throw new CommandInvalidStateException("No waypoints found");
            }
            IWaypoint nearest = Arrays.stream(waypoints)
                    .min(Comparator.comparingDouble(wp -> playerPos.distSqr(wp.getLocation())))
                    .orElseThrow();
            logDirect(toComponent.apply(nearest, Action.INFO));
            logDirect(String.format("Position: %s", nearest.getLocation()));
            MutableComponent gotoComp = Component.literal("Click to goto nearest waypoint");
            gotoComp.setStyle(gotoComp.getStyle().withClickEvent(new ClickEvent.RunCommand(
                    String.format("%s%s goto %s @ %d", FORCE_COMMAND_PREFIX, label, nearest.getTag().getName(), nearest.getCreationTimestamp())
            )));
            logDirect(gotoComp);
        } else if (action == Action.SAVE) {
            IWaypoint.Tag tag = args.hasAny() ? IWaypoint.Tag.getByName(args.peekString()) : null;
            if (tag == null) {
                tag = IWaypoint.Tag.USER;
            } else {
                args.get();
            }
            String name = (args.hasExactlyOne() || args.hasExactly(4)) ? args.getString() : "";
            BetterBlockPos pos = args.hasAny()
                    ? args.getDatatypePost(RelativeBlockPos.INSTANCE, ctx.playerFeet())
                    : ctx.playerFeet();
            args.requireMax(0);
            IWaypoint waypoint = new Waypoint(name, tag, pos);
            collection.addWaypoint(waypoint);
            MutableComponent component = Component.literal("Waypoint added: ");
            component.setStyle(component.getStyle().withColor(ChatFormatting.GRAY));
            component.append(toComponent.apply(waypoint, Action.INFO));
            logDirect(component);
        } else if (action == Action.EXPORT) {
            args.requireExactly(1);
            File file = args.getDatatypePost(RelativeFile.INSTANCE, defaultExportDir());
            if (!(collection instanceof WaypointCollection wc)) {
                throw new CommandInvalidStateException("JSON export unsupported by this waypoint collection");
            }
            try {
                int count = wc.exportJson(file.toPath());
                logDirect(String.format("Exported %d waypoints to %s", count, file.getName()));
            } catch (IOException ex) {
                throw new CommandInvalidStateException("Export failed: " + ex.getMessage());
            }
        } else if (action == Action.IMPORT) {
            args.requireExactly(1);
            File file = args.getDatatypePost(RelativeFile.INSTANCE, defaultExportDir());
            if (!(collection instanceof WaypointCollection wc)) {
                throw new CommandInvalidStateException("JSON import unsupported by this waypoint collection");
            }
            try {
                int count = wc.importJson(file.toPath());
                logDirect(String.format("Imported %d new waypoints from %s", count, file.getName()));
            } catch (IOException ex) {
                throw new CommandInvalidStateException("Import failed: " + ex.getMessage());
            }
        } else if (action == Action.CLEAR) {
            args.requireMax(1);
            String name = args.getString();
            IWaypoint.Tag tag = IWaypoint.Tag.getByName(name);
            if (tag == null) {
                throw new CommandInvalidStateException("Invalid tag, \"" + name + "\"");
            }
            IWaypoint[] waypoints = ForWaypoints.getWaypointsByTag(this.baritone, tag);
            for (IWaypoint waypoint : waypoints) {
                collection.removeWaypoint(waypoint);
            }
            deletedWaypoints.computeIfAbsent(baritone.getWorldProvider().getCurrentWorld(), k -> new ArrayList<>()).addAll(Arrays.asList(waypoints));
            MutableComponent textComponent = Component.literal(String.format("Cleared %d waypoints, click to restore them", waypoints.length));
            textComponent.setStyle(textComponent.getStyle().withClickEvent(new ClickEvent.RunCommand(
                    String.format(
                            "%s%s restore @ %s",
                            FORCE_COMMAND_PREFIX,
                            label,
                            Stream.of(waypoints).map(wp -> Long.toString(wp.getCreationTimestamp())).collect(Collectors.joining(" "))
                    )
            )));
            logDirect(textComponent);
        } else if (action == Action.RESTORE) {
            List<IWaypoint> waypoints = new ArrayList<>();
            List<IWaypoint> deleted = this.deletedWaypoints.getOrDefault(baritone.getWorldProvider().getCurrentWorld(), Collections.emptyList());
            if (args.peekString().equals("@")) {
                args.get();
                while (args.hasAny()) {
                    long timestamp = args.getAs(Long.class);
                    for (IWaypoint waypoint : deleted) {
                        if (waypoint.getCreationTimestamp() == timestamp) {
                            waypoints.add(waypoint);
                            break;
                        }
                    }
                }
            } else {
                args.requireExactly(1);
                int size = deleted.size();
                int amount = Math.min(size, args.getAs(Integer.class));
                waypoints = new ArrayList<>(deleted.subList(size - amount, size));
            }
            waypoints.forEach(collection::addWaypoint);
            deleted.removeIf(waypoints::contains);
            logDirect(String.format("Restored %d waypoints", waypoints.size()));
        } else {
            IWaypoint[] waypoints = args.getDatatypeFor(ForWaypoints.INSTANCE);
            IWaypoint waypoint = null;
            if (args.hasAny() && args.peekString().equals("@")) {
                args.requireMin(2);
                args.get();
                long timestamp = args.getAs(Long.class);
                for (IWaypoint iWaypoint : waypoints) {
                    if (iWaypoint.getCreationTimestamp() == timestamp) {
                        waypoint = iWaypoint;
                        break;
                    }
                }
                if (waypoint == null) {
                    throw new CommandInvalidStateException("Timestamp was specified but no waypoint was found");
                }
            } else {
                switch (waypoints.length) {
                    case 0:
                        throw new CommandInvalidStateException("No waypoints found");
                    case 1:
                        waypoint = waypoints[0];
                        break;
                    default:
                        break;
                }
            }
            if (waypoint == null) {
                args.requireMax(1);
                Paginator.paginate(
                        args,
                        waypoints,
                        () -> logDirect("Multiple waypoints were found:"),
                        transform,
                        String.format(
                                "%s%s %s %s",
                                FORCE_COMMAND_PREFIX,
                                label,
                                action.names[0],
                                args.consumedString()
                        )
                );
            } else {
                if (action == Action.INFO) {
                    logDirect(transform.apply(waypoint));
                    logDirect(String.format("Position: %s", waypoint.getLocation()));
                    if (ctx.world() != null) {
                        WaypointCoordinateLinker.linkForDimension(waypoint.getLocation(), ctx.world().dimension())
                                .ifPresent(linked -> logDirect(String.format("Linked (%s 8:1): %s", linked.targetDimensionName, linked.position)));
                    }
                    MutableComponent deleteComponent = Component.literal("Click to delete this waypoint");
                    deleteComponent.setStyle(deleteComponent.getStyle().withClickEvent(new ClickEvent.RunCommand(
                            String.format(
                                    "%s%s delete %s @ %d",
                                    FORCE_COMMAND_PREFIX,
                                    label,
                                    waypoint.getTag().getName(),
                                    waypoint.getCreationTimestamp()
                            )
                    )));
                    MutableComponent goalComponent = Component.literal("Click to set goal to this waypoint");
                    goalComponent.setStyle(goalComponent.getStyle().withClickEvent(new ClickEvent.RunCommand(
                            String.format(
                                    "%s%s goal %s @ %d",
                                    FORCE_COMMAND_PREFIX,
                                    label,
                                    waypoint.getTag().getName(),
                                    waypoint.getCreationTimestamp()
                            )
                    )));
                    MutableComponent recreateComponent = Component.literal("Click to show a command to recreate this waypoint");
                    recreateComponent.setStyle(recreateComponent.getStyle().withClickEvent(new ClickEvent.SuggestCommand(
                            String.format(
                                    "%s%s save %s %s %s %s %s",
                                    Baritone.settings().prefix.value,
                                    label,
                                    waypoint.getTag().getName(),
                                    CommandTokenizer.quoteIfNeeded(waypoint.getName()),
                                    waypoint.getLocation().x,
                                    waypoint.getLocation().y,
                                    waypoint.getLocation().z
                            )
                    )));
                    MutableComponent backComponent = Component.literal("Click to return to the waypoints list");
                    backComponent.setStyle(backComponent.getStyle().withClickEvent(new ClickEvent.RunCommand(
                            String.format(
                                    "%s%s list",
                                    FORCE_COMMAND_PREFIX,
                                    label
                            )
                    )));
                    logDirect(deleteComponent);
                    logDirect(goalComponent);
                    logDirect(recreateComponent);
                    logDirect(backComponent);
                } else if (action == Action.DELETE) {
                    collection.removeWaypoint(waypoint);
                    deletedWaypoints.computeIfAbsent(baritone.getWorldProvider().getCurrentWorld(), k -> new ArrayList<>()).add(waypoint);
                    MutableComponent textComponent = Component.literal("That waypoint has successfully been deleted, click to restore it");
                    textComponent.setStyle(textComponent.getStyle().withClickEvent(new ClickEvent.RunCommand(
                            String.format(
                                    "%s%s restore @ %s",
                                    FORCE_COMMAND_PREFIX,
                                    label,
                                    waypoint.getCreationTimestamp()
                            )
                    )));
                    logDirect(textComponent);
                } else if (action == Action.RENAME) {
                    args.requireExactly(1);
                    String newName = args.getString();
                    if (!(collection instanceof WaypointCollection wc)) {
                        throw new CommandInvalidStateException("Rename unsupported by this waypoint collection");
                    }
                    IWaypoint updated = wc.renameWaypoint(waypoint, newName);
                    if (updated == null) {
                        throw new CommandInvalidStateException("Failed to rename waypoint");
                    }
                    logDirect(String.format("Renamed waypoint to '%s'", updated.getName()));
                } else if (action == Action.MOVE) {
                    BetterBlockPos newPos = args.getDatatypePost(RelativeBlockPos.INSTANCE, ctx.playerFeet());
                    args.requireMax(0);
                    if (!(collection instanceof WaypointCollection wc)) {
                        throw new CommandInvalidStateException("Move unsupported by this waypoint collection");
                    }
                    IWaypoint updated = wc.moveWaypoint(waypoint, newPos);
                    if (updated == null) {
                        throw new CommandInvalidStateException("Failed to move waypoint");
                    }
                    logDirect(String.format("Moved waypoint '%s' to %s", updated.getName(), updated.getLocation()));
                } else if (action == Action.LINK) {
                    args.requireMax(0);
                    if (ctx.world() == null) {
                        throw new CommandInvalidStateException("World unavailable");
                    }
                    Optional<WaypointCoordinateLinker.LinkedCoord> linkedOpt =
                            WaypointCoordinateLinker.linkForDimension(waypoint.getLocation(), ctx.world().dimension());
                    if (linkedOpt.isEmpty()) {
                        throw new CommandInvalidStateException("8:1 portal linking is only supported between Overworld and Nether");
                    }
                    WaypointCoordinateLinker.LinkedCoord linked = linkedOpt.get();
                    BetterBlockPos p = linked.position;
                    logDirect(String.format("Linked %s coordinates (8:1): %d %d %d", linked.targetDimensionName, p.x, p.y, p.z));
                    MutableComponent gotoComp = Component.literal("Click to goto linked coordinates");
                    gotoComp.setStyle(gotoComp.getStyle().withClickEvent(new ClickEvent.RunCommand(
                            String.format("%sgoto %d %d %d", FORCE_COMMAND_PREFIX, p.x, p.y, p.z)
                    )));
                    logDirect(gotoComp);
                } else if (action == Action.GOAL) {
                    Goal goal = new GoalBlock(waypoint.getLocation());
                    baritone.getCustomGoalProcess().setGoal(goal);
                    logDirect(String.format("Goal: %s", goal));
                } else if (action == Action.GOTO) {
                    Goal goal = new GoalBlock(waypoint.getLocation());
                    baritone.getCustomGoalProcess().setGoalAndPath(goal);
                    logDirect(String.format("Going to: %s", goal));
                }
            }
        }
    }

    private File defaultExportDir() {
        if (baritone instanceof Baritone b) {
            Path dir = b.getDirectory().resolve("waypoints_export");
            return dir.toFile();
        }
        return RelativeFile.gameDir(ctx.minecraft());
    }

    @Override
    public Stream<String> tabComplete(String label, IArgConsumer args) throws CommandException {
        if (args.hasAny()) {
            if (args.hasExactlyOne()) {
                return new TabCompleteHelper()
                        .append(Action.getAllNames())
                        .sortAlphabetically()
                        .filterPrefix(args.getString())
                        .stream();
            } else {
                Action action = Action.getByName(args.getString());
                if (args.hasExactlyOne()) {
                    if (action == Action.LIST || action == Action.SAVE || action == Action.CLEAR || action == Action.NEAREST) {
                        return new TabCompleteHelper()
                                .append(IWaypoint.Tag.getAllNames())
                                .sortAlphabetically()
                                .filterPrefix(args.getString())
                                .stream();
                    } else if (action == Action.RESTORE || action == Action.EXPORT || action == Action.IMPORT) {
                        return Stream.empty();
                    } else {
                        return args.tabCompleteDatatype(ForWaypoints.INSTANCE);
                    }
                } else if (args.has(3) && action == Action.SAVE) {
                    args.get();
                    args.get();
                    return args.tabCompleteDatatype(RelativeBlockPos.INSTANCE);
                }
            }
        }
        return Stream.empty();
    }

    @Override
    public String getShortDesc() {
        return "Manage waypoints (3D markers, distance sort, rename/move, JSON, 8:1 link)";
    }

    @Override
    public List<String> getLongDesc() {
        return Arrays.asList(
                "The waypoint command allows you to manage Baritone's waypoints.",
                "",
                "Usage:",
                "> wp [l/list] [tag] [nearest|recent] - List waypoints (optionally sorted nearest-first).",
                "> wp nearest [tag] - Show and jump to the closest waypoint.",
                "> wp <s/save> [tag] [name] [pos] - Save a waypoint (supports quoted names with spaces).",
                "> wp <i/info/show> <tag/name> - Show info and 8:1 Overworld/Nether link.",
                "> wp <rename> <tag/name> <newName> - Rename a waypoint.",
                "> wp <move> <tag/name> <x> <y> <z> - Move a waypoint.",
                "> wp <link> <tag/name> - Show linked 8:1 Overworld/Nether portal coordinates.",
                "> wp <export|import> <file> - Export or import waypoints as JSON.",
                "> wp <d/delete> <tag/name> - Delete a waypoint.",
                "> wp <restore> <n> - Restore deleted waypoints.",
                "> wp <c/clear> <tag> - Delete all waypoints with the specified tag.",
                "> wp <g/goal|goto> <tag/name> - Set goal or path to a waypoint."
        );
    }

    private enum Action {
        LIST("list", "get", "l"),
        NEAREST("nearest", "near"),
        CLEAR("clear", "c"),
        SAVE("save", "s"),
        INFO("info", "show", "i"),
        DELETE("delete", "d"),
        RESTORE("restore"),
        RENAME("rename", "rn"),
        MOVE("move", "mv"),
        LINK("link", "portal"),
        EXPORT("export"),
        IMPORT("import"),
        GOAL("goal", "g"),
        GOTO("goto");
        private final String[] names;

        Action(String... names) {
            this.names = names;
        }

        public static Action getByName(String name) {
            for (Action action : Action.values()) {
                for (String alias : action.names) {
                    if (alias.equalsIgnoreCase(name)) {
                        return action;
                    }
                }
            }
            return null;
        }

        public static String[] getAllNames() {
            Set<String> names = new HashSet<>();
            for (Action action : Action.values()) {
                names.addAll(Arrays.asList(action.names));
            }
            return names.toArray(new String[0]);
        }
    }
}
