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
import baritone.api.Settings;
import baritone.api.command.Command;
import baritone.api.command.argument.IArgConsumer;
import baritone.api.command.datatypes.EntityClassById;
import baritone.api.command.exception.CommandException;
import baritone.api.command.exception.CommandInvalidStateException;
import baritone.api.command.helpers.TabCompleteHelper;
import baritone.api.process.ICombatProcess;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.EntityType;

import java.util.*;
import java.util.stream.Stream;

/**
 * CLI command {@code #combat} (alias {@code #pve}) for non-disruptive PvE self-defense,
 * tethered area guard, and explicit hunting:
 * <ul>
 *     <li>{@code #combat on|defend} — enables non-disruptive PvE self-defense alongside running goals.</li>
 *     <li>{@code #combat off|disable} — disables self-defense and stops active guard/hunt.</li>
 *     <li>{@code #combat guard [radius]} — guards current area within {@code radius} blocks (default {@code 12}).</li>
 *     <li>{@code #combat hunt [hostiles | <entity...>]} — explicitly hunts matching entities.</li>
 *     <li>{@code #combat status} — prints combat mode, tactic, leash, and survival gear flags.</li>
 *     <li>{@code #combat cancel|stop} — disengages active combat and stops guard/hunt.</li>
 * </ul>
 */
public class CombatCommand extends Command {

    public CombatCommand(IBaritone baritone) {
        super(baritone, "combat", "pve");
    }

    @Override
    public void execute(String label, IArgConsumer args) throws CommandException {
        ICombatProcess combat = baritone.getCombatProcess();
        if (combat == null) {
            throw new CommandInvalidStateException("CombatProcess is unavailable");
        }
        if (!args.hasAny()) {
            logDirect(formatStatus(combat));
            return;
        }

        String sub = args.getString().toLowerCase(Locale.ROOT);
        switch (sub) {
            case "on":
            case "enable":
            case "defend":
                args.requireMax(0);
                combat.setDefenseEnabled(true);
                logDirect("PvE self-defense ENABLED (non-disruptive alongside active goals; leash="
                        + String.format(Locale.ROOT, "%.0f", Baritone.settings().combatLeashRadius.value) + " blocks)");
                break;

            case "off":
            case "disable":
                args.requireMax(0);
                combat.setDefenseEnabled(false);
                combat.cancel();
                logDirect("Combat DISABLED");
                break;

            case "guard": {
                double radius = 12.0;
                if (args.hasAny()) {
                    radius = args.getAs(Double.class);
                    args.requireMax(0);
                }
                if (radius <= 0.0 || Double.isNaN(radius) || Double.isInfinite(radius)) {
                    throw new CommandInvalidStateException("Guard radius must be positive");
                }
                BlockPos anchor = (ctx != null && ctx.player() != null)
                        ? ctx.playerFeet()
                        : BlockPos.ZERO;
                combat.guard(anchor, radius);
                logDirect(String.format(Locale.ROOT,
                        "Guarding area around (%d, %d, %d) radius %.1f",
                        anchor.getX(), anchor.getY(), anchor.getZ(), radius));
                break;
            }

            case "hunt":
                executeHuntArgs(combat, args);
                break;

            case "status":
                args.requireMax(0);
                logDirect(formatStatus(combat));
                break;

            case "cancel":
            case "stop":
                args.requireMax(0);
                combat.cancel();
                logDirect("Disengaged combat (" + combat.statusSummary() + ")");
                break;

            default:
                throw new CommandInvalidStateException(
                        "Unknown combat subcommand: " + sub
                                + " (expected on, off, defend, guard, hunt, status, cancel)");
        }
    }

    static void executeHuntArgs(ICombatProcess combat, IArgConsumer args) throws CommandException {
        if (!args.hasAny()) {
            combat.huntHostiles();
            return;
        }
        String first = args.peekString().toLowerCase(Locale.ROOT);
        if ("hostiles".equals(first) || "mobs".equals(first)) {
            args.getString();
            args.requireMax(0);
            combat.huntHostiles();
            return;
        }
        if ("entity".equals(first) || "entities".equals(first)) {
            args.getString();
            args.requireMin(1);
        }
        Set<EntityType<?>> types = new LinkedHashSet<>();
        while (args.hasAny()) {
            EntityType<?> type = args.getDatatypeFor(EntityClassById.INSTANCE);
            types.add(type);
        }
        if (types.isEmpty()) {
            combat.huntHostiles();
        } else {
            Set<EntityType<?>> immutableTypes = Collections.unmodifiableSet(types);
            combat.hunt(e -> immutableTypes.contains(e.getType()));
        }
    }

    static String formatStatus(ICombatProcess combat) {
        Settings s = Baritone.settings();
        return String.format(Locale.ROOT,
                "Combat: %s | autoCombat=%s | radius=%.0f leash=%.0f | shield=%s ranged=%s totem=%s armor=%s eat=%s",
                combat.statusSummary(),
                s.autoCombat.value,
                s.combatSelfDefenseRadius.value,
                s.combatLeashRadius.value,
                s.combatUseShield.value,
                s.combatUseRanged.value,
                s.combatAutoTotem.value,
                s.combatAutoArmor.value,
                s.combatAutoEat.value
        );
    }

    @Override
    public Stream<String> tabComplete(String label, IArgConsumer args) throws CommandException {
        if (args.hasExactlyOne()) {
            return new TabCompleteHelper()
                    .append("on", "off", "defend", "guard", "hunt", "status", "cancel", "stop")
                    .filterPrefix(args.getString())
                    .stream();
        }
        String first = args.getString().toLowerCase(Locale.ROOT);
        if ("hunt".equals(first)) {
            if (args.hasExactlyOne()) {
                String prefix = args.getString();
                Stream<String> keywords = new TabCompleteHelper()
                        .append("hostiles", "entity")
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
        if ("guard".equals(first) && args.hasExactlyOne()) {
            return new TabCompleteHelper()
                    .append("8", "12", "16", "24")
                    .filterPrefix(args.getString())
                    .stream();
        }
        return Stream.empty();
    }

    @Override
    public String getShortDesc() {
        return "Configure non-disruptive PvE self-defense, area guard, and hunting";
    }

    @Override
    public List<String> getLongDesc() {
        return Arrays.asList(
                "Controls Baritone's MC 26.3 Combat & PvE Survival subsystem. Self-defense and guard modes run as temporary processes so active #mine, #build, #farm, #craft, and #goto goals are preserved and automatically resumed.",
                "",
                "Usage:",
                "> combat on|defend - Enable non-disruptive PvE self-defense alongside running goals",
                "> combat off - Disable combat and cancel active guard/hunt",
                "> combat guard [radius] - Guard current location within radius blocks (default 12)",
                "> combat hunt [hostiles|<entity...>] - Explicitly hunt hostiles or specific entity types",
                "> combat status - Show combat mode, tactic, and survival gear flags",
                "> combat cancel - Disengage active fight and stop guard/hunt"
        );
    }
}
