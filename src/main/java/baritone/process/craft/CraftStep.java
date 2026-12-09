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
import net.minecraft.world.level.block.Block;

import java.util.*;

/**
 * A single executable step inside a {@link CraftPlan}.
 */
public final class CraftStep {

    public enum Type {
        RESTOCK,
        GATHER,
        CRAFT_2X2,
        CRAFT_3X3,
        STONECUT,
        SMELT
    }

    private final Type type;
    private final RecipeEntry recipe;
    private final int batches;
    private final int totalOutputCount;
    private final Map<Item, Integer> restockItems;
    private final Item gatherTargetItem;
    private final int gatherTargetCount;
    private final List<Block> gatherSourceBlocks;
    private final ToolTier gatherMinPickaxeTier;
    private final boolean gatherPreferVeinClustering;

    private CraftStep(
            Type type,
            RecipeEntry recipe,
            int batches,
            int totalOutputCount,
            Map<Item, Integer> restockItems,
            Item gatherTargetItem,
            int gatherTargetCount,
            List<Block> gatherSourceBlocks,
            ToolTier gatherMinPickaxeTier,
            boolean gatherPreferVeinClustering
    ) {
        this.type = Objects.requireNonNull(type, "type");
        this.recipe = recipe;
        this.batches = batches;
        this.totalOutputCount = totalOutputCount;
        this.restockItems = restockItems == null
                ? Collections.emptyMap()
                : Collections.unmodifiableMap(new LinkedHashMap<>(restockItems));
        this.gatherTargetItem = gatherTargetItem;
        this.gatherTargetCount = gatherTargetCount;
        this.gatherSourceBlocks = gatherSourceBlocks == null
                ? Collections.emptyList()
                : Collections.unmodifiableList(new ArrayList<>(gatherSourceBlocks));
        this.gatherMinPickaxeTier = gatherMinPickaxeTier == null ? ToolTier.NONE : gatherMinPickaxeTier;
        this.gatherPreferVeinClustering = gatherPreferVeinClustering;
    }

    public static CraftStep restock(Map<Item, Integer> items) {
        return new CraftStep(Type.RESTOCK, null, 0, 0, items, null, 0, null, ToolTier.NONE, false);
    }

    public static CraftStep gather(Item targetItem, int count, GatherSourceSpec source) {
        return new CraftStep(
                Type.GATHER,
                null,
                0,
                count,
                null,
                Objects.requireNonNull(targetItem, "targetItem"),
                Math.max(1, count),
                source.sourceBlocks(),
                source.minPickaxeTier(),
                source.preferVeinClustering()
        );
    }

    public static CraftStep recipe(RecipeEntry recipe, int batches) {
        Objects.requireNonNull(recipe, "recipe");
        int clampedBatches = Math.max(1, batches);
        Type stepType;
        switch (recipe.kind()) {
            case CRAFT_2X2:
                stepType = Type.CRAFT_2X2;
                break;
            case CRAFT_3X3:
                stepType = Type.CRAFT_3X3;
                break;
            case STONECUT:
                stepType = Type.STONECUT;
                break;
            case SMELT:
            case BLAST:
            case SMOKE:
                stepType = Type.SMELT;
                break;
            default:
                throw new IllegalArgumentException("Unsupported recipe kind: " + recipe.kind());
        }
        return new CraftStep(
                stepType,
                recipe,
                clampedBatches,
                clampedBatches * recipe.outputCount(),
                null,
                null,
                0,
                null,
                ToolTier.NONE,
                false
        );
    }

    public Type type() {
        return type;
    }

    public RecipeEntry recipe() {
        return recipe;
    }

    public int batches() {
        return batches;
    }

    public int totalOutputCount() {
        return totalOutputCount;
    }

    public Map<Item, Integer> restockItems() {
        return restockItems;
    }

    public Item gatherTargetItem() {
        return gatherTargetItem;
    }

    public int gatherTargetCount() {
        return gatherTargetCount;
    }

    public List<Block> gatherSourceBlocks() {
        return gatherSourceBlocks;
    }

    public ToolTier gatherMinPickaxeTier() {
        return gatherMinPickaxeTier;
    }

    public boolean gatherPreferVeinClustering() {
        return gatherPreferVeinClustering;
    }

    public String describe() {
        switch (type) {
            case RESTOCK:
                return "Restocking " + restockItems.size() + " item type(s)";
            case GATHER:
                return "Gathering " + gatherTargetCount + "x " + itemName(gatherTargetItem);
            case CRAFT_2X2:
            case CRAFT_3X3:
                return "Crafting " + totalOutputCount + "x " + itemName(recipe.output());
            case STONECUT:
                return "Stonecutting " + totalOutputCount + "x " + itemName(recipe.output());
            case SMELT:
                return "Smelting " + totalOutputCount + "x " + itemName(recipe.output());
            default:
                return type.name();
        }
    }

    private static String itemName(Item item) {
        return item == null ? "unknown" : BuiltInRegistries.ITEM.getKey(item).getPath();
    }

    @Override
    public String toString() {
        return "CraftStep{" + describe() + "}";
    }
}
