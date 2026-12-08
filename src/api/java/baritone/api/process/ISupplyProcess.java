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

package baritone.api.process;

import net.minecraft.world.item.Item;

import java.util.Map;
import java.util.Set;

/**
 * Shared temporary logistics process for closed-loop material restocking and inventory offloading
 * via shulker boxes, chests, barrels, and ender chests.
 */
public interface ISupplyProcess extends IBaritoneProcess {

    /**
     * Request restocking of the given item counts from carried shulker boxes, known/nearby chests,
     * barrels, or ender chests.
     *
     * @param requestedItems Map of {@link Item} to minimum additional count desired
     * @return {@code true} if a supply task was scheduled or is already running
     */
    boolean requestRestock(Map<Item, Integer> requestedItems);

    /**
     * Request offloading surplus inventory items (preserving {@code keepItems}, tools, food, and
     * shulker boxes) into an available shulker box or storage container.
     *
     * @param keepItems Set of items to keep in player inventory
     * @return {@code true} if an offload task was scheduled or is already running
     */
    boolean requestOffload(Set<Item> keepItems);

    /**
     * @return {@code true} while a restock or offload operation is actively executing
     */
    boolean isSupplying();

    /**
     * Cancel any active restock or offload operation.
     */
    void cancel();
}
