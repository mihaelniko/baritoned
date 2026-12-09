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

import net.minecraft.resources.Identifier;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.crafting.display.RecipeDisplayId;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * Immutable catalog entry for a crafting, stonecutting, smelting, blasting, or smoking recipe.
 */
public final class RecipeEntry {

    private final Identifier id;
    private final RecipeKind kind;
    private final Item output;
    private final int outputCount;
    private final int width;
    private final int height;
    private final List<IngredientSpec> gridSlots;
    private final int cookTimeTicks;
    private final boolean hasExtraComponents;
    private final RecipeDisplayId liveDisplayId;

    public RecipeEntry(
            Identifier id,
            RecipeKind kind,
            Item output,
            int outputCount,
            int width,
            int height,
            List<IngredientSpec> gridSlots,
            int cookTimeTicks,
            boolean hasExtraComponents,
            RecipeDisplayId liveDisplayId
    ) {
        this.id = Objects.requireNonNull(id, "id");
        this.kind = Objects.requireNonNull(kind, "kind");
        this.output = Objects.requireNonNull(output, "output");
        this.outputCount = Math.max(1, outputCount);
        this.width = Math.max(0, width);
        this.height = Math.max(0, height);
        this.gridSlots = gridSlots == null
                ? Collections.emptyList()
                : Collections.unmodifiableList(new ArrayList<>(gridSlots));
        this.cookTimeTicks = Math.max(0, cookTimeTicks);
        this.hasExtraComponents = hasExtraComponents;
        this.liveDisplayId = liveDisplayId;
    }

    public Identifier id() {
        return id;
    }

    public RecipeKind kind() {
        return kind;
    }

    public Item output() {
        return output;
    }

    public int outputCount() {
        return outputCount;
    }

    public int width() {
        return width;
    }

    public int height() {
        return height;
    }

    /**
     * {@code true} if this recipe has an explicit shaped crafting pattern ({@code width > 0 && height > 0}).
     */
    public boolean isShaped() {
        return kind.isCrafting() && width > 0 && height > 0;
    }

    /**
     * Slot layout: size {@code width * height} with nullable empty cells for shaped recipes;
     * flat non-null list for shapeless recipes; size {@code 1} for smelt/blast/smoke/stonecut.
     */
    public List<IngredientSpec> gridSlots() {
        return gridSlots;
    }

    public List<IngredientSpec> nonEmptyIngredients() {
        List<IngredientSpec> result = new ArrayList<>();
        for (IngredientSpec spec : gridSlots) {
            if (spec != null && !spec.isEmpty()) {
                result.add(spec);
            }
        }
        return result;
    }

    public int totalInputCount() {
        int count = 0;
        for (IngredientSpec spec : gridSlots) {
            if (spec != null && !spec.isEmpty()) {
                count++;
            }
        }
        return count;
    }

    public int cookTimeTicks() {
        return cookTimeTicks;
    }

    public boolean hasExtraComponents() {
        return hasExtraComponents;
    }

    public RecipeDisplayId liveDisplayId() {
        return liveDisplayId;
    }

    public RecipeEntry withLiveDisplayId(RecipeDisplayId displayId) {
        if (Objects.equals(this.liveDisplayId, displayId)) {
            return this;
        }
        return new RecipeEntry(
                id,
                kind,
                output,
                outputCount,
                width,
                height,
                gridSlots,
                cookTimeTicks,
                hasExtraComponents,
                displayId
        );
    }

    @Override
    public String toString() {
        return "RecipeEntry{" + id + ", " + kind + " -> " + outputCount + "x " + output + "}";
    }
}
