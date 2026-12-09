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

import baritone.Baritone;
import baritone.api.process.ISupplyProcess;
import baritone.api.utils.IPlayerContext;
import baritone.process.SupplyProcess;
import baritone.process.supply.SupplyPlanner;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;

import java.util.*;

/**
 * Coordinates storage stock inspection and {@link SupplyProcess} ({@code -0.5}) restock handoffs
 * for {@code CraftProcess}.
 * <p>
 * Because {@link SupplyProcess} runs at priority {@code -0.5} (strictly above both explicit
 * {@code -1.0} and autonomous {@code -0.6} crafting), requesting a restock lets
 * {@link SupplyProcess} preempt cleanly without triggering {@code CraftProcess.onLostControl()},
 * then returns control automatically once {@link ISupplyProcess#isSupplying()} becomes {@code false}.
 */
public final class SupplyHandoff {

    public enum Status {
        WAITING,
        SATISFIED,
        SHORTFALL
    }

    private Map<Item, Integer> requestedItems = Collections.emptyMap();
    private Map<Item, Integer> baselineCounts = Collections.emptyMap();
    private boolean awaitingSupply;

    /**
     * Queries {@link SupplyPlanner} for aggregated storage stock (carried shulkers + nearby known
     * containers) when {@code autoSupply} is enabled.
     */
    public static Map<Item, Integer> queryStorageStock(Baritone baritone, IPlayerContext ctx) {
        if (baritone == null || ctx == null || ctx.player() == null) {
            return Collections.emptyMap();
        }
        if (!Baritone.settings().autoSupply.value) {
            return Collections.emptyMap();
        }
        SupplyProcess supply = baritone.getSupplyProcess();
        if (supply == null) {
            return Collections.emptyMap();
        }
        SupplyPlanner planner = supply.getPlanner();
        return planner.aggregateAvailableStock(
                ctx.player().getInventory().getNonEquipmentItems(),
                ctx.playerFeet(),
                Baritone.settings().supplySearchRadius.value,
                Baritone.settings().supplyAllowShulkers.value
        );
    }

    /**
     * Begins a restock handoff to {@link SupplyProcess}.
     *
     * @return {@code true} if {@link SupplyProcess} accepted the restock request
     */
    public boolean beginRestock(Baritone baritone, IPlayerContext ctx, Map<Item, Integer> restockItems) {
        if (baritone == null || ctx == null || ctx.player() == null
                || restockItems == null || restockItems.isEmpty()) {
            return false;
        }
        ISupplyProcess supply = baritone.getSupplyProcess();
        if (supply == null) {
            return false;
        }
        this.requestedItems = new LinkedHashMap<>(restockItems);
        this.baselineCounts = snapshotRequestedCounts(ctx.player().getInventory().getNonEquipmentItems(), restockItems.keySet());
        boolean accepted = supply.requestRestock(this.requestedItems);
        this.awaitingSupply = accepted;
        return accepted;
    }

    public boolean isAwaitingSupply() {
        return awaitingSupply;
    }

    /**
     * Checks whether the active {@link SupplyProcess} restock handoff has completed and whether
     * player inventory gained all requested item counts.
     */
    public Status pollCompletion(Baritone baritone, IPlayerContext ctx) {
        if (!awaitingSupply) {
            return Status.SATISFIED;
        }
        if (baritone == null || ctx == null || ctx.player() == null) {
            reset();
            return Status.SHORTFALL;
        }
        ISupplyProcess supply = baritone.getSupplyProcess();
        if (supply != null && supply.isSupplying()) {
            return Status.WAITING;
        }
        // SupplyProcess finished! Verify whether all requested items arrived in player inventory.
        boolean ok = isRestockSatisfied(
                baselineCounts,
                snapshotRequestedCounts(ctx.player().getInventory().getNonEquipmentItems(), requestedItems.keySet()),
                requestedItems
        );
        reset();
        return ok ? Status.SATISFIED : Status.SHORTFALL;
    }

    public void reset() {
        this.requestedItems = Collections.emptyMap();
        this.baselineCounts = Collections.emptyMap();
        this.awaitingSupply = false;
    }

    /**
     * Pure verification helper checking that every requested item increased by at least the
     * requested amount between {@code beforeCounts} and {@code afterCounts}.
     */
    public static boolean isRestockSatisfied(
            Map<Item, Integer> beforeCounts,
            Map<Item, Integer> afterCounts,
            Map<Item, Integer> requested
    ) {
        if (requested == null || requested.isEmpty()) {
            return true;
        }
        for (Map.Entry<Item, Integer> e : requested.entrySet()) {
            int want = e.getValue() != null ? e.getValue() : 0;
            if (want <= 0) {
                continue;
            }
            int before = beforeCounts != null ? beforeCounts.getOrDefault(e.getKey(), 0) : 0;
            int after = afterCounts != null ? afterCounts.getOrDefault(e.getKey(), 0) : 0;
            if (after - before < want) {
                return false;
            }
        }
        return true;
    }

    private static Map<Item, Integer> snapshotRequestedCounts(List<ItemStack> inv, Set<Item> items) {
        Map<Item, Integer> counts = new LinkedHashMap<>();
        if (inv == null || items == null) {
            return counts;
        }
        int limit = Math.min(36, inv.size());
        for (int i = 0; i < limit; i++) {
            ItemStack s = inv.get(i);
            if (s != null && !s.isEmpty() && items.contains(s.getItem())) {
                counts.merge(s.getItem(), s.getCount(), Integer::sum);
            }
        }
        return counts;
    }
}
