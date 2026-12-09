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
 * Immutable specification of a single recipe ingredient slot accepting one or more {@link Item}s
 * (resolved from an exact item ID, item list, or recursively flattened item tag).
 */
public final class IngredientSpec {

    private final Set<Item> acceptedItems;
    private final String label;

    public IngredientSpec(Collection<Item> acceptedItems, String label) {
        LinkedHashSet<Item> copy = new LinkedHashSet<>();
        if (acceptedItems != null) {
            for (Item item : acceptedItems) {
                if (item != null) {
                    copy.add(item);
                }
            }
        }
        this.acceptedItems = Collections.unmodifiableSet(copy);
        this.label = label != null ? label : "";
    }

    public static IngredientSpec ofItem(Item item, String label) {
        return new IngredientSpec(Collections.singleton(item), label);
    }

    public Set<Item> acceptedItems() {
        return acceptedItems;
    }

    public String label() {
        return label;
    }

    public boolean accepts(Item item) {
        return item != null && acceptedItems.contains(item);
    }

    public boolean isEmpty() {
        return acceptedItems.isEmpty();
    }

    public int size() {
        return acceptedItems.size();
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof IngredientSpec other)) {
            return false;
        }
        return acceptedItems.equals(other.acceptedItems);
    }

    @Override
    public int hashCode() {
        return acceptedItems.hashCode();
    }

    @Override
    public String toString() {
        return label.isEmpty() ? acceptedItems.toString() : label;
    }
}
