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

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.client.ClientRecipeBook;
import net.minecraft.client.gui.screens.recipebook.RecipeCollection;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.util.context.ContextMap;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.RecipeAccess;
import net.minecraft.world.item.crafting.SelectableRecipe;
import net.minecraft.world.item.crafting.StonecutterRecipe;
import net.minecraft.world.item.crafting.display.FurnaceRecipeDisplay;
import net.minecraft.world.item.crafting.display.RecipeDisplay;
import net.minecraft.world.item.crafting.display.RecipeDisplayEntry;
import net.minecraft.world.item.crafting.display.RecipeDisplayId;
import net.minecraft.world.item.crafting.display.ShapedCraftingRecipeDisplay;
import net.minecraft.world.item.crafting.display.ShapelessCraftingRecipeDisplay;
import net.minecraft.world.item.crafting.display.SlotDisplay;
import net.minecraft.world.item.crafting.display.SlotDisplayContext;
import net.minecraft.world.item.crafting.display.StonecutterRecipeDisplay;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.JarURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystem;
import java.nio.file.FileSystemNotFoundException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Hybrid MC {@code 26.3} recipe and item-tag catalog.
 * <p>
 * Lazily loads vanilla recipes ({@code data/minecraft/recipe/*.json}) and recursively flattened
 * item tags ({@code data/minecraft/tags/item/*.json}) directly from classpath/client JAR resources
 * using Gson's tree API ({@link JsonParser}, {@link JsonObject}, {@link JsonArray}) for ProGuard
 * safety, then optionally overlays unlocked {@link ClientRecipeBook} and
 * {@link RecipeAccess#stonecutterRecipes()} entries at planning time.
 */
public final class RecipeCatalog {

    private static final String RECIPE_ANCHOR = "data/minecraft/recipe/stick.json";
    private static final String RECIPE_PREFIX = "data/minecraft/recipe/";
    private static final String ITEM_TAG_ANCHOR = "data/minecraft/tags/item/planks.json";
    private static final String ITEM_TAG_PREFIX = "data/minecraft/tags/item/";

    private static volatile RecipeCatalog INSTANCE;

    private final List<RecipeEntry> allRecipes;
    private final Map<Item, List<RecipeEntry>> byOutput;
    private final Map<Item, List<RecipeEntry>> smeltByInput;
    private final Map<Identifier, Set<Item>> itemTags;

    public RecipeCatalog(Collection<RecipeEntry> recipes, Map<Identifier, Set<Item>> itemTags) {
        List<RecipeEntry> list = new ArrayList<>();
        Map<Item, List<RecipeEntry>> outMap = new HashMap<>();
        Map<Item, List<RecipeEntry>> smeltInMap = new HashMap<>();
        if (recipes != null) {
            for (RecipeEntry entry : recipes) {
                if (entry == null) {
                    continue;
                }
                list.add(entry);
                outMap.computeIfAbsent(entry.output(), k -> new ArrayList<>()).add(entry);
                if (entry.kind().isSmelting() && !entry.gridSlots().isEmpty()) {
                    IngredientSpec spec = entry.gridSlots().get(0);
                    if (spec != null) {
                        for (Item in : spec.acceptedItems()) {
                            smeltInMap.computeIfAbsent(in, k -> new ArrayList<>()).add(entry);
                        }
                    }
                }
            }
        }
        this.allRecipes = Collections.unmodifiableList(list);
        Map<Item, List<RecipeEntry>> frozenOut = new HashMap<>(outMap.size());
        for (Map.Entry<Item, List<RecipeEntry>> e : outMap.entrySet()) {
            frozenOut.put(e.getKey(), Collections.unmodifiableList(e.getValue()));
        }
        this.byOutput = Collections.unmodifiableMap(frozenOut);
        Map<Item, List<RecipeEntry>> frozenSmelt = new HashMap<>(smeltInMap.size());
        for (Map.Entry<Item, List<RecipeEntry>> e : smeltInMap.entrySet()) {
            frozenSmelt.put(e.getKey(), Collections.unmodifiableList(e.getValue()));
        }
        this.smeltByInput = Collections.unmodifiableMap(frozenSmelt);

        Map<Identifier, Set<Item>> frozenTags = new HashMap<>();
        if (itemTags != null) {
            for (Map.Entry<Identifier, Set<Item>> e : itemTags.entrySet()) {
                frozenTags.put(e.getKey(), Collections.unmodifiableSet(new LinkedHashSet<>(e.getValue())));
            }
        }
        this.itemTags = Collections.unmodifiableMap(frozenTags);
    }

    /**
     * Thread-safe lazy singleton loaded from MC {@code 26.3}'s bundled vanilla data resources.
     */
    public static RecipeCatalog getInstance() {
        RecipeCatalog catalog = INSTANCE;
        if (catalog == null) {
            synchronized (RecipeCatalog.class) {
                catalog = INSTANCE;
                if (catalog == null) {
                    catalog = loadBundledVanilla();
                    INSTANCE = catalog;
                }
            }
        }
        return catalog;
    }

    public List<RecipeEntry> allRecipes() {
        return allRecipes;
    }

    public List<RecipeEntry> recipesForOutput(Item output) {
        if (output == null) {
            return Collections.emptyList();
        }
        return byOutput.getOrDefault(output, Collections.emptyList());
    }

    public List<RecipeEntry> smeltRecipesForInput(Item input) {
        if (input == null) {
            return Collections.emptyList();
        }
        return smeltByInput.getOrDefault(input, Collections.emptyList());
    }

    public Set<Item> craftableOutputs() {
        return byOutput.keySet();
    }

    public Set<Item> smeltableInputs() {
        return smeltByInput.keySet();
    }

    public Set<Item> smeltableOutputs() {
        Set<Item> outputs = new LinkedHashSet<>();
        for (RecipeEntry entry : allRecipes) {
            if (entry.kind().isSmelting()) {
                outputs.add(entry.output());
            }
        }
        return outputs;
    }

    public Set<Item> resolveItemTag(Identifier tagId) {
        if (tagId == null) {
            return Collections.emptySet();
        }
        return itemTags.getOrDefault(tagId, Collections.emptySet());
    }

    public Map<Identifier, Set<Item>> itemTags() {
        return itemTags;
    }

    /**
     * Produces a per-plan snapshot overlaying live {@link ClientRecipeBook} display entries
     * (attaching {@link RecipeDisplayId}s for fast-path recipe placement and adding any custom
     * server/datapack recipes) and {@link RecipeAccess#stonecutterRecipes()}.
     */
    public RecipeCatalog overlayLiveBook(LocalPlayer player, ClientLevel level) {
        if (player == null || level == null) {
            return this;
        }
        ContextMap context;
        try {
            context = SlotDisplayContext.fromLevel(level);
        } catch (Throwable ignored) {
            return this;
        }

        List<RecipeEntry> merged = new ArrayList<>(allRecipes);
        Map<Item, List<Integer>> indicesByOutput = new HashMap<>();
        for (int i = 0; i < merged.size(); i++) {
            indicesByOutput.computeIfAbsent(merged.get(i).output(), k -> new ArrayList<>()).add(i);
        }

        int syntheticIdCounter = 0;

        // 1. Overlay ClientRecipeBook entries
        ClientRecipeBook book = player.getRecipeBook();
        if (book != null) {
            for (RecipeCollection collection : book.getCollections()) {
                for (RecipeDisplayEntry entry : collection.getRecipes()) {
                    RecipeEntry converted = convertLiveDisplayEntry(entry, context, syntheticIdCounter++);
                    if (converted == null) {
                        continue;
                    }
                    int matchIdx = findMatchingRecipeIndex(merged, indicesByOutput, converted);
                    if (matchIdx >= 0) {
                        if (converted.liveDisplayId() != null) {
                            merged.set(matchIdx, merged.get(matchIdx).withLiveDisplayId(converted.liveDisplayId()));
                        }
                    } else {
                        int idx = merged.size();
                        merged.add(converted);
                        indicesByOutput.computeIfAbsent(converted.output(), k -> new ArrayList<>()).add(idx);
                    }
                }
            }
        }

        // 2. Overlay live RecipeAccess stonecutter recipes
        RecipeAccess access = level.recipeAccess();
        if (access != null) {
            SelectableRecipe.SingleInputSet<StonecutterRecipe> stoneSet = access.stonecutterRecipes();
            if (stoneSet != null && !stoneSet.isEmpty()) {
                for (SelectableRecipe.SingleInputEntry<StonecutterRecipe> scEntry : stoneSet.entries()) {
                    ItemStack resultStack = scEntry.recipe().optionDisplay().resolveForFirstStack(context);
                    if (resultStack.isEmpty()) {
                        continue;
                    }
                    Set<Item> inputs = new LinkedHashSet<>();
                    scEntry.input().items().forEach((Holder<Item> holder) -> {
                        Item item = holder.value();
                        if (item != null && item != Items.AIR) {
                            inputs.add(item);
                        }
                    });
                    if (inputs.isEmpty()) {
                        continue;
                    }
                    Identifier syntheticId = Identifier.fromNamespaceAndPath(
                            "baritone_live",
                            "stonecutting_" + (syntheticIdCounter++)
                    );
                    RecipeEntry converted = new RecipeEntry(
                            syntheticId,
                            RecipeKind.STONECUT,
                            resultStack.getItem(),
                            Math.max(1, resultStack.getCount()),
                            0,
                            0,
                            Collections.singletonList(new IngredientSpec(inputs, "live_stonecut")),
                            0,
                            false,
                            null
                    );
                    int matchIdx = findMatchingRecipeIndex(merged, indicesByOutput, converted);
                    if (matchIdx < 0) {
                        int idx = merged.size();
                        merged.add(converted);
                        indicesByOutput.computeIfAbsent(converted.output(), k -> new ArrayList<>()).add(idx);
                    }
                }
            }
        }

        return new RecipeCatalog(merged, itemTags);
    }

    private static RecipeEntry convertLiveDisplayEntry(RecipeDisplayEntry entry, ContextMap context, int seq) {
        if (entry == null || entry.display() == null) {
            return null;
        }
        RecipeDisplay display = entry.display();
        RecipeDisplayId displayId = entry.id();
        Identifier id = Identifier.fromNamespaceAndPath("baritone_live", "recipe_" + displayId.index() + "_" + seq);

        if (display instanceof ShapedCraftingRecipeDisplay shaped) {
            ItemStack out = shaped.result().resolveForFirstStack(context);
            if (out.isEmpty()) {
                return null;
            }
            int w = shaped.width();
            int h = shaped.height();
            List<SlotDisplay> slotDisplays = shaped.ingredients();
            List<IngredientSpec> slots = new ArrayList<>(w * h);
            for (int i = 0; i < w * h; i++) {
                SlotDisplay sd = i < slotDisplays.size() ? slotDisplays.get(i) : SlotDisplay.Empty.INSTANCE;
                slots.add(slotDisplayToSpec(sd, context));
            }
            TrimmedPattern trimmed = trimShapedGrid(w, h, slots);
            if (trimmed == null) {
                return null;
            }
            RecipeKind kind = (trimmed.width <= 2 && trimmed.height <= 2) ? RecipeKind.CRAFT_2X2 : RecipeKind.CRAFT_3X3;
            return new RecipeEntry(id, kind, out.getItem(), Math.max(1, out.getCount()),
                    trimmed.width, trimmed.height, trimmed.slots, 0, false, displayId);
        }

        if (display instanceof ShapelessCraftingRecipeDisplay shapeless) {
            ItemStack out = shapeless.result().resolveForFirstStack(context);
            if (out.isEmpty()) {
                return null;
            }
            List<IngredientSpec> slots = new ArrayList<>();
            for (SlotDisplay sd : shapeless.ingredients()) {
                IngredientSpec spec = slotDisplayToSpec(sd, context);
                if (spec == null || spec.isEmpty()) {
                    return null;
                }
                slots.add(spec);
            }
            if (slots.isEmpty()) {
                return null;
            }
            RecipeKind kind = slots.size() <= 4 ? RecipeKind.CRAFT_2X2 : RecipeKind.CRAFT_3X3;
            return new RecipeEntry(id, kind, out.getItem(), Math.max(1, out.getCount()),
                    0, 0, slots, 0, false, displayId);
        }

        if (display instanceof FurnaceRecipeDisplay furnace) {
            ItemStack out = furnace.result().resolveForFirstStack(context);
            IngredientSpec input = slotDisplayToSpec(furnace.ingredient(), context);
            if (out.isEmpty() || input == null || input.isEmpty()) {
                return null;
            }
            ItemStack station = furnace.craftingStation().resolveForFirstStack(context);
            RecipeKind kind = RecipeKind.SMELT;
            int rawCook = furnace.duration() > 0 ? furnace.duration() : 200;
            int effectiveCook = rawCook;
            if (station.is(Items.BLAST_FURNACE)) {
                kind = RecipeKind.BLAST;
                effectiveCook = Math.min(rawCook, 100);
            } else if (station.is(Items.SMOKER)) {
                kind = RecipeKind.SMOKE;
                effectiveCook = Math.min(rawCook, 100);
            }
            return new RecipeEntry(id, kind, out.getItem(), Math.max(1, out.getCount()),
                    0, 0, Collections.singletonList(input), effectiveCook, false, displayId);
        }

        if (display instanceof StonecutterRecipeDisplay stone) {
            ItemStack out = stone.result().resolveForFirstStack(context);
            IngredientSpec input = slotDisplayToSpec(stone.input(), context);
            if (out.isEmpty() || input == null || input.isEmpty()) {
                return null;
            }
            return new RecipeEntry(id, RecipeKind.STONECUT, out.getItem(), Math.max(1, out.getCount()),
                    0, 0, Collections.singletonList(input), 0, false, displayId);
        }

        return null;
    }

    private static IngredientSpec slotDisplayToSpec(SlotDisplay display, ContextMap context) {
        if (display == null || display instanceof SlotDisplay.Empty) {
            return null;
        }
        List<ItemStack> stacks = display.resolveForStacks(context);
        if (stacks == null || stacks.isEmpty()) {
            return null;
        }
        Set<Item> items = new LinkedHashSet<>();
        for (ItemStack s : stacks) {
            if (!s.isEmpty() && s.getItem() != Items.AIR) {
                items.add(s.getItem());
            }
        }
        if (items.isEmpty()) {
            return null;
        }
        return new IngredientSpec(items, "live_slot");
    }

    private static int findMatchingRecipeIndex(
            List<RecipeEntry> existing,
            Map<Item, List<Integer>> indicesByOutput,
            RecipeEntry candidate
    ) {
        List<Integer> candidates = indicesByOutput.get(candidate.output());
        if (candidates == null) {
            return -1;
        }
        for (int idx : candidates) {
            RecipeEntry e = existing.get(idx);
            if (e.kind() != candidate.kind() || e.outputCount() != candidate.outputCount()) {
                continue;
            }
            if (e.isShaped() != candidate.isShaped()) {
                continue;
            }
            if (e.isShaped()) {
                if (e.width() != candidate.width() || e.height() != candidate.height()) {
                    continue;
                }
                if (slotsCompatible(e.gridSlots(), candidate.gridSlots())) {
                    return idx;
                }
            } else {
                if (e.gridSlots().size() == candidate.gridSlots().size()
                        && multisetCompatible(e.gridSlots(), candidate.gridSlots())) {
                    return idx;
                }
            }
        }
        return -1;
    }

    private static boolean slotsCompatible(List<IngredientSpec> a, List<IngredientSpec> b) {
        if (a.size() != b.size()) {
            return false;
        }
        for (int i = 0; i < a.size(); i++) {
            IngredientSpec sa = a.get(i);
            IngredientSpec sb = b.get(i);
            if (sa == null && sb == null) {
                continue;
            }
            if (sa == null || sb == null) {
                return false;
            }
            if (!intersects(sa.acceptedItems(), sb.acceptedItems())) {
                return false;
            }
        }
        return true;
    }

    private static boolean multisetCompatible(List<IngredientSpec> a, List<IngredientSpec> b) {
        if (a.size() != b.size()) {
            return false;
        }
        boolean[] used = new boolean[b.size()];
        for (IngredientSpec sa : a) {
            boolean matched = false;
            for (int j = 0; j < b.size(); j++) {
                if (!used[j] && sa != null && b.get(j) != null
                        && intersects(sa.acceptedItems(), b.get(j).acceptedItems())) {
                    used[j] = true;
                    matched = true;
                    break;
                }
            }
            if (!matched) {
                return false;
            }
        }
        return true;
    }

    private static boolean intersects(Set<Item> a, Set<Item> b) {
        for (Item item : a) {
            if (b.contains(item)) {
                return true;
            }
        }
        return false;
    }

    // -------------------------------------------------------------------------
    // Bundled MC 26.3 JSON loader (ProGuard-safe Gson Tree API)
    // -------------------------------------------------------------------------

    static RecipeCatalog loadBundledVanilla() {
        Map<String, JsonObject> tagJsons = loadJsonDirectory(ITEM_TAG_ANCHOR, ITEM_TAG_PREFIX);
        Map<Identifier, List<String>> rawTags = new HashMap<>();
        for (Map.Entry<String, JsonObject> e : tagJsons.entrySet()) {
            Identifier tagId = Identifier.fromNamespaceAndPath("minecraft", stripJsonExt(e.getKey()));
            JsonArray values = e.getValue().getAsJsonArray("values");
            if (values == null) {
                continue;
            }
            List<String> entries = new ArrayList<>(values.size());
            for (JsonElement el : values) {
                if (el.isJsonPrimitive()) {
                    entries.add(el.getAsString());
                } else if (el.isJsonObject()) {
                    JsonElement idEl = el.getAsJsonObject().get("id");
                    if (idEl != null && idEl.isJsonPrimitive()) {
                        entries.add(idEl.getAsString());
                    }
                }
            }
            rawTags.put(tagId, entries);
        }

        Map<Identifier, Set<Item>> resolvedTags = flattenItemTags(rawTags);

        Map<String, JsonObject> recipeJsons = loadJsonDirectory(RECIPE_ANCHOR, RECIPE_PREFIX);
        List<RecipeEntry> recipes = new ArrayList<>(recipeJsons.size());
        for (Map.Entry<String, JsonObject> e : recipeJsons.entrySet()) {
            Identifier recipeId = Identifier.fromNamespaceAndPath("minecraft", stripJsonExt(e.getKey()));
            RecipeEntry parsed = parseRecipeJson(recipeId, e.getValue(), resolvedTags);
            if (parsed != null) {
                recipes.add(parsed);
            }
        }
        recipes.sort(Comparator.comparing(r -> r.id().toString()));
        return new RecipeCatalog(recipes, resolvedTags);
    }

    static Map<Identifier, Set<Item>> flattenItemTags(Map<Identifier, List<String>> rawTags) {
        Map<Identifier, Set<Item>> resolved = new HashMap<>();
        for (Identifier tagId : rawTags.keySet()) {
            boolean[] touchedCycle = {false};
            Set<Item> items = resolveTagRecursive(tagId, rawTags, resolved, new HashSet<>(), touchedCycle);
            resolved.put(tagId, items);
        }
        return resolved;
    }

    private static Set<Item> resolveTagRecursive(
            Identifier tagId,
            Map<Identifier, List<String>> rawTags,
            Map<Identifier, Set<Item>> resolved,
            Set<Identifier> visiting,
            boolean[] touchedCycle
    ) {
        Set<Item> cached = resolved.get(tagId);
        if (cached != null) {
            return cached;
        }
        if (!visiting.add(tagId)) {
            // Cycle guard: do not cache partial results formed while traversing a cycle
            touchedCycle[0] = true;
            return Collections.emptySet();
        }
        Set<Item> result = new LinkedHashSet<>();
        List<String> entries = rawTags.get(tagId);
        boolean[] childCycle = {false};
        if (entries != null) {
            for (String raw : entries) {
                if (raw == null || raw.isEmpty()) {
                    continue;
                }
                if (raw.startsWith("#")) {
                    Identifier nestedId = Identifier.tryParse(raw.substring(1));
                    if (nestedId != null) {
                        result.addAll(resolveTagRecursive(nestedId, rawTags, resolved, visiting, childCycle));
                    }
                } else {
                    Identifier itemId = Identifier.tryParse(raw);
                    if (itemId != null) {
                        BuiltInRegistries.ITEM.getOptional(itemId).ifPresent(item -> {
                            if (item != Items.AIR) {
                                result.add(item);
                            }
                        });
                    }
                }
            }
        }
        visiting.remove(tagId);
        if (childCycle[0]) {
            touchedCycle[0] = true;
        }
        Set<Item> frozen = Collections.unmodifiableSet(result);
        if (!childCycle[0]) {
            resolved.put(tagId, frozen);
        }
        return frozen;
    }

    static RecipeEntry parseRecipeJson(
            Identifier recipeId,
            JsonObject obj,
            Map<Identifier, Set<Item>> resolvedTags
    ) {
        if (obj == null || !obj.has("type") || !obj.get("type").isJsonPrimitive()) {
            return null;
        }
        String type = obj.get("type").getAsString();
        switch (type) {
            case "minecraft:crafting_shaped":
                return parseShapedRecipe(recipeId, obj, resolvedTags);
            case "minecraft:crafting_shapeless":
                return parseShapelessRecipe(recipeId, obj, resolvedTags);
            case "minecraft:stonecutting":
                return parseSingleInputRecipe(recipeId, obj, RecipeKind.STONECUT, 0, false, resolvedTags);
            case "minecraft:smelting":
                return parseSingleInputRecipe(recipeId, obj, RecipeKind.SMELT, 200, false, resolvedTags);
            case "minecraft:blasting":
                return parseSingleInputRecipe(recipeId, obj, RecipeKind.BLAST, 200, true, resolvedTags);
            case "minecraft:smoking":
                return parseSingleInputRecipe(recipeId, obj, RecipeKind.SMOKE, 200, true, resolvedTags);
            default:
                return null;
        }
    }

    private static RecipeEntry parseShapedRecipe(
            Identifier recipeId,
            JsonObject obj,
            Map<Identifier, Set<Item>> resolvedTags
    ) {
        ParsedResult result = parseResult(obj);
        if (result == null) {
            return null;
        }
        JsonArray patternArr = obj.getAsJsonArray("pattern");
        JsonObject keyObj = obj.getAsJsonObject("key");
        if (patternArr == null || patternArr.isEmpty() || keyObj == null) {
            return null;
        }

        Map<Character, IngredientSpec> keyMap = new HashMap<>();
        for (Map.Entry<String, JsonElement> e : keyObj.entrySet()) {
            if (e.getKey().length() != 1) {
                continue;
            }
            IngredientSpec spec = parseIngredientElement(e.getValue(), resolvedTags);
            if (spec == null || spec.isEmpty()) {
                return null;
            }
            keyMap.put(e.getKey().charAt(0), spec);
        }

        int rawHeight = patternArr.size();
        int rawWidth = 0;
        List<String> rows = new ArrayList<>(rawHeight);
        for (JsonElement el : patternArr) {
            if (!el.isJsonPrimitive()) {
                return null;
            }
            String row = el.getAsString();
            rows.add(row);
            rawWidth = Math.max(rawWidth, row.length());
        }
        if (rawWidth <= 0 || rawWidth > 3 || rawHeight > 3) {
            return null;
        }

        List<IngredientSpec> rawGrid = new ArrayList<>(rawWidth * rawHeight);
        for (int r = 0; r < rawHeight; r++) {
            String row = rows.get(r);
            for (int c = 0; c < rawWidth; c++) {
                char ch = c < row.length() ? row.charAt(c) : ' ';
                if (ch == ' ') {
                    rawGrid.add(null);
                } else {
                    IngredientSpec spec = keyMap.get(ch);
                    if (spec == null) {
                        return null;
                    }
                    rawGrid.add(spec);
                }
            }
        }

        TrimmedPattern trimmed = trimShapedGrid(rawWidth, rawHeight, rawGrid);
        if (trimmed == null) {
            return null;
        }
        RecipeKind kind = (trimmed.width <= 2 && trimmed.height <= 2) ? RecipeKind.CRAFT_2X2 : RecipeKind.CRAFT_3X3;
        return new RecipeEntry(
                recipeId,
                kind,
                result.item,
                result.count,
                trimmed.width,
                trimmed.height,
                trimmed.slots,
                0,
                result.hasExtraComponents,
                null
        );
    }

    private static RecipeEntry parseShapelessRecipe(
            Identifier recipeId,
            JsonObject obj,
            Map<Identifier, Set<Item>> resolvedTags
    ) {
        ParsedResult result = parseResult(obj);
        if (result == null) {
            return null;
        }
        JsonArray ingredientsArr = obj.getAsJsonArray("ingredients");
        if (ingredientsArr == null || ingredientsArr.isEmpty()) {
            return null;
        }
        List<IngredientSpec> specs = new ArrayList<>(ingredientsArr.size());
        for (JsonElement el : ingredientsArr) {
            IngredientSpec spec = parseIngredientElement(el, resolvedTags);
            if (spec == null || spec.isEmpty()) {
                return null;
            }
            specs.add(spec);
        }
        RecipeKind kind = specs.size() <= 4 ? RecipeKind.CRAFT_2X2 : RecipeKind.CRAFT_3X3;
        return new RecipeEntry(
                recipeId,
                kind,
                result.item,
                result.count,
                0,
                0,
                specs,
                0,
                result.hasExtraComponents,
                null
        );
    }

    private static RecipeEntry parseSingleInputRecipe(
            Identifier recipeId,
            JsonObject obj,
            RecipeKind kind,
            int defaultCookTicks,
            boolean doubleSpeedStation,
            Map<Identifier, Set<Item>> resolvedTags
    ) {
        ParsedResult result = parseResult(obj);
        if (result == null) {
            return null;
        }
        JsonElement ingEl = obj.get("ingredient");
        IngredientSpec spec = parseIngredientElement(ingEl, resolvedTags);
        if (spec == null || spec.isEmpty()) {
            return null;
        }
        int cookTicks = defaultCookTicks;
        if (defaultCookTicks > 0) {
            if (obj.has("cookingtime") && obj.get("cookingtime").isJsonPrimitive()) {
                cookTicks = Math.max(1, obj.get("cookingtime").getAsInt());
            }
            if (doubleSpeedStation) {
                // MC 26.3 JSON lists cookingtime=200 for blasting/smoking while BlastFurnace/Smoker cook at 2x speed.
                cookTicks = Math.max(1, cookTicks / 2);
            }
        }
        return new RecipeEntry(
                recipeId,
                kind,
                result.item,
                result.count,
                0,
                0,
                Collections.singletonList(spec),
                cookTicks,
                result.hasExtraComponents,
                null
        );
    }

    private static IngredientSpec parseIngredientElement(
            JsonElement element,
            Map<Identifier, Set<Item>> resolvedTags
    ) {
        if (element == null || element.isJsonNull()) {
            return null;
        }
        Set<Item> items = new LinkedHashSet<>();
        String label;
        if (element.isJsonPrimitive()) {
            String raw = element.getAsString();
            label = raw;
            resolveItemOrTagString(raw, resolvedTags, items);
        } else if (element.isJsonArray()) {
            JsonArray arr = element.getAsJsonArray();
            StringBuilder sb = new StringBuilder("[");
            for (int i = 0; i < arr.size(); i++) {
                JsonElement entry = arr.get(i);
                if (entry.isJsonPrimitive()) {
                    String raw = entry.getAsString();
                    if (i > 0) {
                        sb.append(", ");
                    }
                    sb.append(raw);
                    resolveItemOrTagString(raw, resolvedTags, items);
                }
            }
            sb.append("]");
            label = sb.toString();
        } else {
            return null;
        }
        if (items.isEmpty()) {
            return null;
        }
        return new IngredientSpec(items, label);
    }

    private static void resolveItemOrTagString(
            String raw,
            Map<Identifier, Set<Item>> resolvedTags,
            Set<Item> out
    ) {
        if (raw == null || raw.isEmpty()) {
            return;
        }
        if (raw.startsWith("#")) {
            Identifier tagId = Identifier.tryParse(raw.substring(1));
            if (tagId != null) {
                Set<Item> tagItems = resolvedTags.get(tagId);
                if (tagItems != null) {
                    out.addAll(tagItems);
                }
            }
        } else {
            Identifier itemId = Identifier.tryParse(raw);
            if (itemId != null) {
                BuiltInRegistries.ITEM.getOptional(itemId).ifPresent(item -> {
                    if (item != Items.AIR) {
                        out.add(item);
                    }
                });
            }
        }
    }

    private static ParsedResult parseResult(JsonObject obj) {
        JsonObject resObj = obj.getAsJsonObject("result");
        if (resObj == null || !resObj.has("id") || !resObj.get("id").isJsonPrimitive()) {
            return null;
        }
        Identifier itemId = Identifier.tryParse(resObj.get("id").getAsString());
        if (itemId == null) {
            return null;
        }
        Item item = BuiltInRegistries.ITEM.getOptional(itemId).orElse(null);
        if (item == null || item == Items.AIR) {
            return null;
        }
        int count = 1;
        if (resObj.has("count") && resObj.get("count").isJsonPrimitive()) {
            count = Math.max(1, resObj.get("count").getAsInt());
        }
        boolean extraComponents = resObj.has("components")
                && resObj.get("components").isJsonObject()
                && !resObj.getAsJsonObject("components").entrySet().isEmpty();
        return new ParsedResult(item, count, extraComponents);
    }

    private static TrimmedPattern trimShapedGrid(int width, int height, List<IngredientSpec> grid) {
        int minRow = height;
        int maxRow = -1;
        int minCol = width;
        int maxCol = -1;
        for (int r = 0; r < height; r++) {
            for (int c = 0; c < width; c++) {
                if (grid.get(r * width + c) != null) {
                    minRow = Math.min(minRow, r);
                    maxRow = Math.max(maxRow, r);
                    minCol = Math.min(minCol, c);
                    maxCol = Math.max(maxCol, c);
                }
            }
        }
        if (maxRow < minRow || maxCol < minCol) {
            return null;
        }
        int tw = maxCol - minCol + 1;
        int th = maxRow - minRow + 1;
        List<IngredientSpec> trimmed = new ArrayList<>(tw * th);
        for (int r = minRow; r <= maxRow; r++) {
            for (int c = minCol; c <= maxCol; c++) {
                trimmed.add(grid.get(r * width + c));
            }
        }
        return new TrimmedPattern(tw, th, trimmed);
    }

    private static Map<String, JsonObject> loadJsonDirectory(String anchorPath, String prefix) {
        Map<String, JsonObject> result = new LinkedHashMap<>();
        URL anchor = findResourceUrl(anchorPath);
        if (anchor == null) {
            return result;
        }
        try {
            String protocol = anchor.getProtocol();
            if ("jar".equalsIgnoreCase(protocol)) {
                JarURLConnection conn = (JarURLConnection) anchor.openConnection();
                URL jarUrl = conn.getJarFileURL();
                Path jarPath = Path.of(jarUrl.toURI());
                try (ZipFile zip = new ZipFile(jarPath.toFile())) {
                    Enumeration<? extends ZipEntry> entries = zip.entries();
                    while (entries.hasMoreElements()) {
                        ZipEntry entry = entries.nextElement();
                        if (entry.isDirectory()) {
                            continue;
                        }
                        String name = entry.getName();
                        if (name.startsWith(prefix) && name.endsWith(".json")) {
                            String rel = name.substring(prefix.length());
                            try (InputStream is = zip.getInputStream(entry)) {
                                JsonObject parsed = parseJsonObject(is);
                                if (parsed != null) {
                                    result.put(rel, parsed);
                                }
                            }
                        }
                    }
                }
            } else if ("file".equalsIgnoreCase(protocol)) {
                Path anchorFile = Path.of(anchor.toURI());
                Path dir = anchorFile.getParent();
                if (dir != null && Files.isDirectory(dir)) {
                    readJsonDirFromPath(dir, result);
                }
            } else {
                // Modular/loader-specific URL schemes (e.g. NeoForge union:/modjar:, jrt:, etc.)
                URI uri = anchor.toURI();
                FileSystem createdFs = null;
                try {
                    Path anchorFile;
                    try {
                        anchorFile = Path.of(uri);
                    } catch (FileSystemNotFoundException ex) {
                        createdFs = FileSystems.newFileSystem(uri, Collections.emptyMap());
                        anchorFile = Path.of(uri);
                    }
                    Path dir = anchorFile.getParent();
                    if (dir != null && Files.isDirectory(dir)) {
                        readJsonDirFromPath(dir, result);
                    }
                } finally {
                    if (createdFs != null) {
                        try {
                            createdFs.close();
                        } catch (IOException ignored) {
                        }
                    }
                }
            }
        } catch (Exception ignored) {
            // Return whatever entries were successfully read
        }
        return result;
    }

    private static void readJsonDirFromPath(Path dir, Map<String, JsonObject> out) throws IOException {
        try (Stream<Path> walk = Files.walk(dir)) {
            List<Path> files = walk
                    .filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".json"))
                    .toList();
            for (Path p : files) {
                String rel = dir.relativize(p).toString().replace('\\', '/');
                try (InputStream is = Files.newInputStream(p)) {
                    JsonObject parsed = parseJsonObject(is);
                    if (parsed != null) {
                        out.put(rel, parsed);
                    }
                }
            }
        }
    }

    private static JsonObject parseJsonObject(InputStream is) {
        try (InputStreamReader reader = new InputStreamReader(is, StandardCharsets.UTF_8)) {
            JsonElement el = JsonParser.parseReader(reader);
            return el != null && el.isJsonObject() ? el.getAsJsonObject() : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static URL findResourceUrl(String resourcePath) {
        ClassLoader[] loaders = new ClassLoader[]{
                RecipeCatalog.class.getClassLoader(),
                Thread.currentThread().getContextClassLoader(),
                BuiltInRegistries.class.getClassLoader(),
                Items.class.getClassLoader()
        };
        for (ClassLoader cl : loaders) {
            if (cl == null) {
                continue;
            }
            URL url = cl.getResource(resourcePath);
            if (url != null) {
                return url;
            }
        }
        return ClassLoader.getSystemResource(resourcePath);
    }

    private static String stripJsonExt(String name) {
        return name.endsWith(".json") ? name.substring(0, name.length() - 5) : name;
    }

    private record ParsedResult(Item item, int count, boolean hasExtraComponents) {
    }

    private record TrimmedPattern(int width, int height, List<IngredientSpec> slots) {
    }
}
