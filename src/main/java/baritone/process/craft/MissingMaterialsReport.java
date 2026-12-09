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

package baritone.process.craft;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.item.Item;

import java.util.*;

/**
 * Structured report of missing raw materials, workstations, or furnace fuel returned when
 * {@link RecipePlanner} cannot satisfy a crafting or smelting request.
 */
public final class MissingMaterialsReport {

    private final Item targetItem;
    private final int targetCount;
    private final Map<Item, Integer> missingItems;
    private final Set<WorkstationKind> missingWorkstations;
    private final long missingFuelTicks;
    private final String reason;

    public MissingMaterialsReport(
            Item targetItem,
            int targetCount,
            Map<Item, Integer> missingItems,
            Set<WorkstationKind> missingWorkstations,
            long missingFuelTicks,
            String reason
    ) {
        this.targetItem = targetItem;
        this.targetCount = Math.max(1, targetCount);
        this.missingItems = missingItems == null
                ? Collections.emptyMap()
                : Collections.unmodifiableMap(new LinkedHashMap<>(missingItems));
        this.missingWorkstations = missingWorkstations == null || missingWorkstations.isEmpty()
                ? Collections.emptySet()
                : Collections.unmodifiableSet(EnumSet.copyOf(missingWorkstations));
        this.missingFuelTicks = Math.max(0L, missingFuelTicks);
        this.reason = reason != null ? reason : "";
    }

    public Item targetItem() {
        return targetItem;
    }

    public int targetCount() {
        return targetCount;
    }

    public Map<Item, Integer> missingItems() {
        return missingItems;
    }

    public Set<WorkstationKind> missingWorkstations() {
        return missingWorkstations;
    }

    public long missingFuelTicks() {
        return missingFuelTicks;
    }

    public String reason() {
        return reason;
    }

    public int totalMissingCount() {
        int sum = 0;
        for (int c : missingItems.values()) {
            sum += Math.max(0, c);
        }
        sum += missingWorkstations.size() * 4;
        if (missingFuelTicks > 0L) {
            sum += (int) Math.max(1L, (missingFuelTicks + 1599L) / 1600L);
        }
        return sum;
    }

    public String formatHumanReadable(boolean gatherHint) {
        StringBuilder sb = new StringBuilder();
        sb.append("Cannot craft ").append(targetCount).append("x ").append(itemPath(targetItem)).append(": ");
        List<String> parts = new ArrayList<>();
        if (!missingItems.isEmpty()) {
            List<String> items = new ArrayList<>();
            for (Map.Entry<Item, Integer> e : missingItems.entrySet()) {
                items.add(e.getValue() + "x " + itemPath(e.getKey()));
            }
            parts.add("missing " + String.join(", ", items));
        }
        if (!missingWorkstations.isEmpty()) {
            List<String> ws = new ArrayList<>();
            for (WorkstationKind kind : missingWorkstations) {
                ws.add(itemPath(kind.item()));
            }
            parts.add("needs workstation " + String.join(", ", ws));
        }
        if (missingFuelTicks > 0L) {
            long coalEq = Math.max(1L, (missingFuelTicks + 1599L) / 1600L);
            parts.add("missing furnace fuel (~" + coalEq + "x coal)");
        }
        if (parts.isEmpty()) {
            sb.append(reason.isEmpty() ? "no craftable recipe found" : reason);
        } else {
            sb.append(String.join("; ", parts));
            if (!reason.isEmpty()) {
                sb.append(" (").append(reason).append(")");
            }
        }
        sb.append(".");
        if (gatherHint && (!missingItems.isEmpty() || missingFuelTicks > 0L)) {
            sb.append(" Enable craftAutoGather or pass --gather to harvest raw materials.");
        }
        return sb.toString();
    }

    private static String itemPath(Item item) {
        return item == null ? "unknown" : BuiltInRegistries.ITEM.getKey(item).getPath();
    }

    @Override
    public String toString() {
        return formatHumanReadable(false);
    }
}
