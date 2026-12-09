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

import net.minecraft.world.item.Item;

import java.util.*;

/**
 * Topologically ordered execution plan produced by {@link RecipePlanner}.
 */
public final class CraftPlan {

    private final Item targetItem;
    private final int targetCount;
    private final List<CraftStep> steps;
    private final Map<Item, Integer> fuelPlan;
    private final Set<WorkstationKind> requiredWorkstations;
    private final double estimatedCost;

    public CraftPlan(
            Item targetItem,
            int targetCount,
            List<CraftStep> steps,
            Map<Item, Integer> fuelPlan,
            Set<WorkstationKind> requiredWorkstations,
            double estimatedCost
    ) {
        this.targetItem = Objects.requireNonNull(targetItem, "targetItem");
        this.targetCount = Math.max(1, targetCount);
        this.steps = steps == null
                ? Collections.emptyList()
                : Collections.unmodifiableList(new ArrayList<>(steps));
        this.fuelPlan = fuelPlan == null
                ? Collections.emptyMap()
                : Collections.unmodifiableMap(new LinkedHashMap<>(fuelPlan));
        this.requiredWorkstations = requiredWorkstations == null || requiredWorkstations.isEmpty()
                ? Collections.emptySet()
                : Collections.unmodifiableSet(EnumSet.copyOf(requiredWorkstations));
        this.estimatedCost = estimatedCost;
    }

    public Item targetItem() {
        return targetItem;
    }

    public int targetCount() {
        return targetCount;
    }

    public List<CraftStep> steps() {
        return steps;
    }

    public Map<Item, Integer> fuelPlan() {
        return fuelPlan;
    }

    public Set<WorkstationKind> requiredWorkstations() {
        return requiredWorkstations;
    }

    public double estimatedCost() {
        return estimatedCost;
    }

    public boolean isEmpty() {
        return steps.isEmpty();
    }

    public boolean hasGatherSteps() {
        for (CraftStep step : steps) {
            if (step.type() == CraftStep.Type.GATHER) {
                return true;
            }
        }
        return false;
    }

    public boolean hasRestockSteps() {
        for (CraftStep step : steps) {
            if (step.type() == CraftStep.Type.RESTOCK) {
                return true;
            }
        }
        return false;
    }
}
