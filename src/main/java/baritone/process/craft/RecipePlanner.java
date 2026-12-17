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
import net.minecraft.world.item.Items;

import java.util.*;

/**
 * Pure, stateless, headless-testable recursive AND/OR crafting, smelting, and stonecutting planner.
 * <p>
 * Simulates virtual inventory consumption, storage restock pulls, leftover byproduct credit,
 * workstation provisioning, minimal-waste fuel budgeting, cycle prevention, and optional
 * raw-material gathering with automatic pickaxe tool-tier bootstrapping.
 */
public final class RecipePlanner {

    public static final int DEFAULT_MAX_DEPTH = 10;
    private static final int NODE_EXPANSION_BUDGET = 4000;

    private static final List<Item> CANONICAL_TAG_PREFERENCES = Arrays.asList(
            Items.OAK_PLANKS,
            Items.SPRUCE_PLANKS,
            Items.BIRCH_PLANKS,
            Items.OAK_LOG,
            Items.SPRUCE_LOG,
            Items.BIRCH_LOG,
            Items.COBBLESTONE,
            Items.COBBLED_DEEPSLATE,
            Items.IRON_INGOT,
            Items.GOLD_INGOT,
            Items.COPPER_INGOT,
            Items.DIAMOND,
            Items.COAL,
            Items.CHARCOAL,
            Items.STICK,
            Items.STONE
    );

    private final RecipeCatalog catalog;

    public RecipePlanner(RecipeCatalog catalog) {
        this.catalog = Objects.requireNonNull(catalog, "catalog");
    }

    public RecipeCatalog catalog() {
        return catalog;
    }

    /**
     * Immutable planning context describing available stock, workstations, and policy flags.
     */
    public static final class PlanContext {
        public final Map<Item, Integer> inventoryStock;
        public final Map<Item, Integer> storageStock;
        public final Set<WorkstationKind> nearbyWorkstations;
        public final boolean allowPlaceWorkstations;
        public final boolean allowGather;
        public final boolean allowStorage;
        public final int maxDepth;
        public final ToolTier bestAvailablePickaxeTier;
        public final GatherSourceLookup gatherSources;
        public final boolean consumeExistingTarget;
        public final Set<RecipeKind> allowedTopLevelKinds;

        private PlanContext(Builder b) {
            this.inventoryStock = Collections.unmodifiableMap(new LinkedHashMap<>(b.inventoryStock));
            this.storageStock = Collections.unmodifiableMap(new LinkedHashMap<>(b.storageStock));
            this.nearbyWorkstations = b.nearbyWorkstations.isEmpty()
                    ? Collections.emptySet()
                    : Collections.unmodifiableSet(EnumSet.copyOf(b.nearbyWorkstations));
            this.allowPlaceWorkstations = b.allowPlaceWorkstations;
            this.allowGather = b.allowGather;
            this.allowStorage = b.allowStorage;
            this.maxDepth = Math.max(1, b.maxDepth);
            this.bestAvailablePickaxeTier = b.bestAvailablePickaxeTier == null ? ToolTier.NONE : b.bestAvailablePickaxeTier;
            this.gatherSources = b.gatherSources == null ? GatherSourceLookup.NONE : b.gatherSources;
            this.consumeExistingTarget = b.consumeExistingTarget;
            this.allowedTopLevelKinds = b.allowedTopLevelKinds == null || b.allowedTopLevelKinds.isEmpty()
                    ? Collections.emptySet()
                    : Collections.unmodifiableSet(EnumSet.copyOf(b.allowedTopLevelKinds));
        }

        public static Builder builder() {
            return new Builder();
        }

        public Builder toBuilder() {
            Builder b = new Builder();
            b.inventoryStock.putAll(this.inventoryStock);
            b.storageStock.putAll(this.storageStock);
            b.nearbyWorkstations.addAll(this.nearbyWorkstations);
            b.allowPlaceWorkstations = this.allowPlaceWorkstations;
            b.allowGather = this.allowGather;
            b.allowStorage = this.allowStorage;
            b.maxDepth = this.maxDepth;
            b.bestAvailablePickaxeTier = this.bestAvailablePickaxeTier;
            b.gatherSources = this.gatherSources;
            b.consumeExistingTarget = this.consumeExistingTarget;
            if (!this.allowedTopLevelKinds.isEmpty()) {
                b.allowedTopLevelKinds = EnumSet.copyOf(this.allowedTopLevelKinds);
            }
            return b;
        }

        public static final class Builder {
            private final Map<Item, Integer> inventoryStock = new LinkedHashMap<>();
            private final Map<Item, Integer> storageStock = new LinkedHashMap<>();
            private final EnumSet<WorkstationKind> nearbyWorkstations = EnumSet.noneOf(WorkstationKind.class);
            private boolean allowPlaceWorkstations = true;
            private boolean allowGather = false;
            private boolean allowStorage = false;
            private int maxDepth = DEFAULT_MAX_DEPTH;
            private ToolTier bestAvailablePickaxeTier = ToolTier.NONE;
            private GatherSourceLookup gatherSources = GatherSourceRegistry.INSTANCE;
            private boolean consumeExistingTarget = true;
            private EnumSet<RecipeKind> allowedTopLevelKinds = null;

            public Builder inventory(Map<Item, Integer> stock) {
                inventoryStock.clear();
                if (stock != null) {
                    for (Map.Entry<Item, Integer> e : stock.entrySet()) {
                        if (e.getKey() != null && e.getValue() != null && e.getValue() > 0) {
                            inventoryStock.merge(e.getKey(), e.getValue(), Integer::sum);
                        }
                    }
                }
                return this;
            }

            public Builder addInventory(Item item, int count) {
                if (item != null && count > 0) {
                    inventoryStock.merge(item, count, Integer::sum);
                }
                return this;
            }

            public Builder storage(Map<Item, Integer> stock) {
                storageStock.clear();
                if (stock != null) {
                    for (Map.Entry<Item, Integer> e : stock.entrySet()) {
                        if (e.getKey() != null && e.getValue() != null && e.getValue() > 0) {
                            storageStock.merge(e.getKey(), e.getValue(), Integer::sum);
                        }
                    }
                }
                return this;
            }

            public Builder addStorage(Item item, int count) {
                if (item != null && count > 0) {
                    storageStock.merge(item, count, Integer::sum);
                }
                return this;
            }

            public Builder nearbyWorkstations(Collection<WorkstationKind> workstations) {
                nearbyWorkstations.clear();
                if (workstations != null) {
                    nearbyWorkstations.addAll(workstations);
                }
                return this;
            }

            public Builder addNearbyWorkstation(WorkstationKind kind) {
                if (kind != null) {
                    nearbyWorkstations.add(kind);
                }
                return this;
            }

            public Builder allowPlaceWorkstations(boolean allow) {
                this.allowPlaceWorkstations = allow;
                return this;
            }

            public Builder allowGather(boolean allow) {
                this.allowGather = allow;
                return this;
            }

            public Builder allowStorage(boolean allow) {
                this.allowStorage = allow;
                return this;
            }

            public Builder maxDepth(int maxDepth) {
                this.maxDepth = maxDepth;
                return this;
            }

            public Builder bestAvailablePickaxeTier(ToolTier tier) {
                this.bestAvailablePickaxeTier = tier;
                return this;
            }

            public Builder gatherSources(GatherSourceLookup lookup) {
                this.gatherSources = lookup;
                return this;
            }

            public Builder consumeExistingTarget(boolean consume) {
                this.consumeExistingTarget = consume;
                return this;
            }

            public Builder allowedTopLevelKinds(Collection<RecipeKind> kinds) {
                if (kinds == null || kinds.isEmpty()) {
                    this.allowedTopLevelKinds = null;
                } else {
                    this.allowedTopLevelKinds = EnumSet.copyOf(kinds);
                }
                return this;
            }

            public PlanContext build() {
                return new PlanContext(this);
            }
        }
    }

    /**
     * Outcome of a planning invocation: either a valid {@link CraftPlan} or a
     * {@link MissingMaterialsReport} detailing the lowest-shortfall failure.
     */
    public static final class PlanResult {
        private final CraftPlan plan;
        private final MissingMaterialsReport missing;

        private PlanResult(CraftPlan plan, MissingMaterialsReport missing) {
            this.plan = plan;
            this.missing = missing;
        }

        public static PlanResult success(CraftPlan plan) {
            return new PlanResult(Objects.requireNonNull(plan, "plan"), null);
        }

        public static PlanResult missing(MissingMaterialsReport report) {
            return new PlanResult(null, Objects.requireNonNull(report, "report"));
        }

        public boolean isSuccess() {
            return plan != null;
        }

        public CraftPlan plan() {
            return plan;
        }

        public MissingMaterialsReport missing() {
            return missing;
        }
    }

    /**
     * Plans how to satisfy {@code count} of {@code target} under {@code ctx}.
     */
    public PlanResult plan(Item target, int count, PlanContext ctx) {
        if (target == null || target == Items.AIR || count <= 0 || ctx == null) {
            return PlanResult.missing(new MissingMaterialsReport(
                    target, Math.max(1, count), Collections.emptyMap(), Collections.emptySet(), 0L, "invalid request"));
        }

        Budget budget = new Budget(NODE_EXPANSION_BUDGET);
        VirtualState initial = VirtualState.fromContext(ctx);
        Set<Item> ancestors = new HashSet<>();

        SolveOutcome outcome;
        if (ctx.consumeExistingTarget && ctx.allowedTopLevelKinds.isEmpty()) {
            outcome = satisfyItem(target, count, 0, initial, ctx, ancestors, budget, null);
        } else {
            // Produce `count` fresh units via recipes (used for explicit #craft/#smelt and tool replacement)
            outcome = produceViaRecipes(target, count, 0, initial, ctx, ancestors, budget,
                    ctx.allowedTopLevelKinds.isEmpty() ? null : ctx.allowedTopLevelKinds);
        }

        if (!outcome.success) {
            FailureInfo fail = outcome.failure;
            return PlanResult.missing(new MissingMaterialsReport(
                    target,
                    count,
                    fail.missingItems,
                    fail.missingWorkstations,
                    fail.missingFuelTicks,
                    fail.reason
            ));
        }

        // Satisfy total furnace fuel across all smelting steps in the winning plan
        VirtualState finalState = outcome.state;
        FuelResolution fuelRes = resolveTotalFuel(finalState, ctx, budget);
        if (!fuelRes.success) {
            return PlanResult.missing(new MissingMaterialsReport(
                    target,
                    count,
                    fuelRes.missingItems,
                    Collections.emptySet(),
                    fuelRes.missingFuelTicks,
                    "missing furnace fuel"
            ));
        }

        CraftPlan plan = consolidatePlan(target, count, finalState, fuelRes.fuelPlan);
        return PlanResult.success(plan);
    }

    /**
     * Convenience wrapper forcing fresh recipe production of {@code count} units of {@code target}
     * (without short-circuiting on already-owned copies of {@code target} in inventory).
     */
    public PlanResult planProduction(Item target, int count, PlanContext ctx) {
        return plan(target, count, ctx.toBuilder().consumeExistingTarget(false).build());
    }

    /**
     * Plans smelting {@code count} units of a smelting output (or smeltable input resolved to its output).
     */
    public PlanResult planSmelt(Item itemOrInput, int count, PlanContext ctx) {
        if (itemOrInput == null || count <= 0 || ctx == null) {
            return PlanResult.missing(new MissingMaterialsReport(
                    itemOrInput, Math.max(1, count), Collections.emptyMap(), Collections.emptySet(), 0L, "invalid smelt target"));
        }
        Item outputTarget = resolveSmeltOutput(itemOrInput);
        if (outputTarget == null) {
            return PlanResult.missing(new MissingMaterialsReport(
                    itemOrInput, count, Collections.emptyMap(), Collections.emptySet(), 0L, "item cannot be smelted"));
        }
        PlanContext smeltCtx = ctx.toBuilder()
                .consumeExistingTarget(false)
                .allowedTopLevelKinds(EnumSet.of(RecipeKind.SMELT, RecipeKind.BLAST, RecipeKind.SMOKE))
                .build();
        return plan(outputTarget, count, smeltCtx);
    }

    /**
     * Resolves a user-supplied item for {@code #smelt}: if {@code itemOrInput} is a smeltable input
     * (e.g. {@link Items#RAW_IRON}), returns its canonical smelting output ({@link Items#IRON_INGOT});
     * if it is already a smelting output, returns it directly; otherwise returns {@code null}.
     */
    public Item resolveSmeltOutput(Item itemOrInput) {
        if (itemOrInput == null) {
            return null;
        }
        List<RecipeEntry> byIn = catalog.smeltRecipesForInput(itemOrInput);
        if (!byIn.isEmpty()) {
            // Prefer regular smelting / blasting / smoking with plain output
            RecipeEntry chosen = byIn.get(0);
            for (RecipeEntry r : byIn) {
                if (!r.hasExtraComponents()) {
                    chosen = r;
                    break;
                }
            }
            return chosen.output();
        }
        for (RecipeEntry r : catalog.recipesForOutput(itemOrInput)) {
            if (r.kind().isSmelting()) {
                return itemOrInput;
            }
        }
        return null;
    }

    // -------------------------------------------------------------------------
    // Core AND/OR recursive search
    // -------------------------------------------------------------------------

    private SolveOutcome satisfyItem(
            Item item,
            int needed,
            int depth,
            VirtualState state,
            PlanContext ctx,
            Set<Item> ancestors,
            Budget budget,
            Set<RecipeKind> restrictKinds
    ) {
        if (needed <= 0) {
            return SolveOutcome.ok(state);
        }
        VirtualState working = state.copy();
        int remaining = needed;

        // 1. Consume from inventory first (cost 0 beyond base item consumption)
        int inInv = working.takeFromInventory(item, remaining);
        remaining -= inInv;
        working.cost += inInv * 1.0;

        // 2. Pull from storage next (if enabled)
        if (remaining > 0 && ctx.allowStorage) {
            int inStorage = working.takeFromStorage(item, remaining);
            remaining -= inStorage;
            working.cost += inStorage * 2.5;
        }

        if (remaining <= 0) {
            return SolveOutcome.ok(working);
        }

        // 3. Try recipes and/or gathering for remaining shortfall
        return produceOrGather(item, remaining, depth, working, ctx, ancestors, budget, restrictKinds);
    }

    private SolveOutcome produceOrGather(
            Item item,
            int deficit,
            int depth,
            VirtualState state,
            PlanContext ctx,
            Set<Item> ancestors,
            Budget budget,
            Set<RecipeKind> restrictKinds
    ) {
        SolveOutcome bestSuccess = null;
        FailureInfo bestFailure = FailureInfo.missingItem(item, deficit, smeltHintFor(item));

        // 3a. Recipe expansion (bounded depth & cycle guard)
        if (depth < ctx.maxDepth && !ancestors.contains(item)) {
            SolveOutcome recipeOutcome = produceViaRecipes(item, deficit, depth, state, ctx, ancestors, budget, restrictKinds);
            if (recipeOutcome.success) {
                bestSuccess = recipeOutcome;
            } else if (recipeOutcome.failure != null && shouldPreferFailure(recipeOutcome.failure, bestFailure, item, deficit)) {
                bestFailure = recipeOutcome.failure;
            }
        }

        // 3b. Gather fallback (only when allowGather is true and not restricted to smelting-only)
        if (ctx.allowGather && (restrictKinds == null || restrictKinds.isEmpty())) {
            Optional<GatherSourceSpec> gatherOpt = ctx.gatherSources.lookup(item);
            if (gatherOpt.isPresent() && !gatherOpt.get().sourceBlocks().isEmpty()) {
                SolveOutcome gatherOutcome = satisfyViaGather(item, deficit, depth, state, ctx, ancestors, budget, gatherOpt.get());
                if (gatherOutcome.success) {
                    if (bestSuccess == null || gatherOutcome.state.cost < bestSuccess.state.cost) {
                        bestSuccess = gatherOutcome;
                    }
                } else if (bestSuccess == null && gatherOutcome.failure != null
                        && gatherOutcome.failure.score() < bestFailure.score()) {
                    bestFailure = gatherOutcome.failure;
                }
            }
        }

        if (bestSuccess != null) {
            return bestSuccess;
        }
        return SolveOutcome.fail(bestFailure);
    }

    private SolveOutcome produceViaRecipes(
            Item item,
            int deficit,
            int depth,
            VirtualState state,
            PlanContext ctx,
            Set<Item> ancestors,
            Budget budget,
            Set<RecipeKind> restrictKinds
    ) {
        if (depth >= ctx.maxDepth || ancestors.contains(item) || !budget.consume()) {
            return SolveOutcome.fail(FailureInfo.missingItem(item, deficit, ""));
        }

        List<RecipeEntry> rawCandidates = catalog.recipesForOutput(item);
        if (rawCandidates.isEmpty()) {
            return SolveOutcome.fail(FailureInfo.missingItem(item, deficit, ""));
        }

        // Filter by allowed kinds & skip extra-component recipes when plain ones exist
        List<RecipeEntry> plain = new ArrayList<>();
        List<RecipeEntry> withComp = new ArrayList<>();
        for (RecipeEntry r : rawCandidates) {
            if (restrictKinds != null && !restrictKinds.isEmpty() && !restrictKinds.contains(r.kind())) {
                continue;
            }
            if (r.hasExtraComponents()) {
                withComp.add(r);
            } else {
                plain.add(r);
            }
        }
        List<RecipeEntry> candidates = !plain.isEmpty() ? plain : withComp;
        if (candidates.isEmpty()) {
            return SolveOutcome.fail(FailureInfo.missingItem(item, deficit, ""));
        }

        candidates.sort((a, b) -> Double.compare(
                heuristicRecipeRank(a, state, ctx),
                heuristicRecipeRank(b, state, ctx)
        ));

        ancestors.add(item);
        try {
            SolveOutcome bestSuccess = null;
            FailureInfo bestFailure = null;
            boolean hasAnyPrimary = false;

            for (RecipeEntry recipe : candidates) {
                if (bestSuccess != null && state.cost + minimumStepCost(recipe, state) >= bestSuccess.state.cost) {
                    continue;
                }
                if (isDecompressionRecipe(recipe) && !hasAnyDirectInputOwned(recipe, state, ctx)) {
                    // Only use storage-block decompression (e.g. iron_block -> 9 iron_ingot) if user owns it
                    continue;
                }
                hasAnyPrimary = true;

                VirtualState branch = state.copy();
                int batches = (deficit + recipe.outputCount() - 1) / recipe.outputCount();

                // 1. Ensure required workstation before executing this recipe
                WorkstationKind neededWs = recipe.kind().requiredWorkstation();
                if (neededWs != null) {
                    SolveOutcome wsOut = ensureWorkstation(neededWs, depth + 1, branch, ctx, ancestors, budget);
                    if (!wsOut.success) {
                        if (bestFailure == null || wsOut.failure.score() < bestFailure.score()) {
                            bestFailure = wsOut.failure;
                        }
                        continue;
                    }
                    branch = wsOut.state;
                }

                // 2. Group distinct IngredientSpecs in this recipe
                Map<IngredientSpec, Integer> grouped = groupIngredients(recipe, batches);
                boolean ok = true;
                FailureInfo branchFail = new FailureInfo();

                for (Map.Entry<IngredientSpec, Integer> req : grouped.entrySet()) {
                    if (bestSuccess != null && branch.cost >= bestSuccess.state.cost) {
                        ok = false;
                        break;
                    }
                    SolveOutcome ingOut = satisfyIngredientSpec(
                            req.getKey(),
                            req.getValue(),
                            depth + 1,
                            branch,
                            ctx,
                            ancestors,
                            budget
                    );
                    if (!ingOut.success) {
                        ok = false;
                        branchFail.merge(ingOut.failure);
                        // Keep collecting remaining missing items for an accurate report
                    } else {
                        branch = ingOut.state;
                    }
                }

                if (!ok) {
                    if (!branchFail.isEmpty() && (bestFailure == null || branchFail.score() < bestFailure.score())) {
                        bestFailure = branchFail;
                    }
                    continue;
                }

                // 3. Emit recipe step & credit excess byproduct back into virtual inventory!
                branch.steps.add(CraftStep.recipe(recipe, batches));
                if (neededWs != null) {
                    branch.usedWorkstations.add(neededWs);
                }
                if (recipe.kind().isSmelting()) {
                    branch.totalSmeltItems += batches * recipe.outputCount();
                    if (!canPotentiallySupplyFuel(branch, ctx)) {
                        long reqTicks = (long) branch.totalSmeltItems * FuelCatalog.TICKS_PER_SMELTED_ITEM;
                        FailureInfo fuelFail = new FailureInfo();
                        fuelFail.missingFuelTicks = Math.max(200L, reqTicks - potentialFuelTicks(branch, ctx));
                        fuelFail.reason = "missing furnace fuel";
                        if (bestFailure == null || fuelFail.score() < bestFailure.score()) {
                            bestFailure = fuelFail;
                        }
                        continue;
                    }
                }
                int produced = batches * recipe.outputCount();
                int excess = produced - deficit;
                if (excess > 0) {
                    branch.addInventory(item, excess);
                }
                // Upgrade virtual pickaxe tier if we just crafted a pickaxe
                ToolTier craftedTier = ToolTier.pickaxeTierOf(item);
                if (craftedTier.harvestLevel() > branch.pickaxeTier.harvestLevel()) {
                    branch.pickaxeTier = craftedTier;
                }
                branch.cost += recipeStepCost(recipe, batches, state);

                if (bestSuccess == null || branch.cost < bestSuccess.state.cost) {
                    bestSuccess = SolveOutcome.ok(branch);
                }
            }

            if (bestSuccess != null) {
                return bestSuccess;
            }
            if (!hasAnyPrimary || bestFailure == null || bestFailure.isEmpty()) {
                return SolveOutcome.fail(FailureInfo.missingItem(item, deficit, smeltHintFor(item)));
            }
            return SolveOutcome.fail(bestFailure);
        } finally {
            ancestors.remove(item);
        }
    }

    private SolveOutcome satisfyIngredientSpec(
            IngredientSpec spec,
            int needed,
            int depth,
            VirtualState state,
            PlanContext ctx,
            Set<Item> ancestors,
            Budget budget
    ) {
        VirtualState working = state.copy();
        int remaining = needed;

        // 1. Consume any matching items already in virtual inventory
        for (Item candidate : orderAcceptedItems(spec.acceptedItems(), working, ctx)) {
            if (remaining <= 0) {
                break;
            }
            int taken = working.takeFromInventory(candidate, remaining);
            remaining -= taken;
            working.cost += taken * 1.0;
        }

        // 2. Pull any matching items already in virtual storage
        if (remaining > 0 && ctx.allowStorage) {
            for (Item candidate : orderAcceptedItems(spec.acceptedItems(), working, ctx)) {
                if (remaining <= 0) {
                    break;
                }
                int taken = working.takeFromStorage(candidate, remaining);
                remaining -= taken;
                working.cost += taken * 2.5;
            }
        }

        if (remaining <= 0) {
            return SolveOutcome.ok(working);
        }

        // 3. Recursively satisfy remaining shortfall using the cheapest accepted item
        List<Item> candidates = selectRepresentativeItems(spec.acceptedItems(), working, ctx);
        SolveOutcome bestSuccess = null;
        FailureInfo bestFailure = null;

        for (Item candidate : candidates) {
            if (ancestors.contains(candidate)) {
                continue;
            }
            SolveOutcome out = produceOrGather(candidate, remaining, depth, working, ctx, ancestors, budget, null);
            if (out.success) {
                if (bestSuccess == null || out.state.cost < bestSuccess.state.cost) {
                    bestSuccess = out;
                }
            } else if (bestSuccess == null && out.failure != null) {
                if (bestFailure == null || out.failure.score() < bestFailure.score()) {
                    bestFailure = out.failure;
                }
            }
        }

        if (bestSuccess != null) {
            return bestSuccess;
        }
        if (bestFailure != null && !bestFailure.isEmpty()) {
            return SolveOutcome.fail(bestFailure);
        }
        Item representative = candidates.isEmpty() ? spec.acceptedItems().iterator().next() : candidates.get(0);
        return SolveOutcome.fail(FailureInfo.missingItem(representative, remaining, smeltHintFor(representative)));
    }

    private SolveOutcome ensureWorkstation(
            WorkstationKind ws,
            int depth,
            VirtualState state,
            PlanContext ctx,
            Set<Item> ancestors,
            Budget budget
    ) {
        if (state.availableWorkstations.contains(ws)) {
            return SolveOutcome.ok(state);
        }
        if (!ctx.allowPlaceWorkstations) {
            return SolveOutcome.fail(FailureInfo.missingWorkstation(ws));
        }

        VirtualState working = state.copy();
        Item wsItem = ws.item();

        // Check if already carried in virtual inventory (reserve 1 so it is not consumed as ingredient/fuel)
        if (working.takeFromInventory(wsItem, 1) == 1) {
            working.availableWorkstations.add(ws);
            working.cost += 4.0;
            return SolveOutcome.ok(working);
        }
        // Check if available in storage
        if (ctx.allowStorage && working.takeFromStorage(wsItem, 1) == 1) {
            working.availableWorkstations.add(ws);
            working.cost += 10.0;
            return SolveOutcome.ok(working);
        }
        // Otherwise recursively craft the workstation!
        if (depth >= ctx.maxDepth || ancestors.contains(wsItem)) {
            return SolveOutcome.fail(FailureInfo.missingWorkstation(ws));
        }
        SolveOutcome crafted = produceViaRecipes(wsItem, 1, depth, working, ctx, ancestors, budget, null);
        if (!crafted.success) {
            FailureInfo fail = crafted.failure != null ? crafted.failure.copy() : new FailureInfo();
            fail.missingWorkstations.add(ws);
            return SolveOutcome.fail(fail);
        }
        crafted.state.availableWorkstations.add(ws);
        crafted.state.cost += 12.0;
        return crafted;
    }

    private SolveOutcome satisfyViaGather(
            Item item,
            int deficit,
            int depth,
            VirtualState state,
            PlanContext ctx,
            Set<Item> ancestors,
            Budget budget,
            GatherSourceSpec source
    ) {
        VirtualState working = state.copy();
        ToolTier requiredTier = source.minPickaxeTier();

        // Tool-tier bootstrapping: craft the minimum required pickaxe first if current tier is insufficient
        if (!working.pickaxeTier.meets(requiredTier)) {
            Item pickaxe = requiredTier.bootstrapPickaxeItem();
            if (pickaxe == null || depth >= ctx.maxDepth || ancestors.contains(pickaxe)) {
                return SolveOutcome.fail(FailureInfo.missingItem(item, deficit, "requires " + requiredTier + " pickaxe"));
            }
            ancestors.add(item);
            try {
                SolveOutcome pickOut = satisfyItem(pickaxe, 1, depth + 1, working, ctx, ancestors, budget, null);
                if (!pickOut.success) {
                    return pickOut;
                }
                working = pickOut.state;
                if (requiredTier.harvestLevel() > working.pickaxeTier.harvestLevel()) {
                    working.pickaxeTier = requiredTier;
                }
            } finally {
                ancestors.remove(item);
            }
        }

        working.steps.add(CraftStep.gather(item, deficit, source));
        working.cost += 50.0 + 10.0 * deficit;
        return SolveOutcome.ok(working);
    }

    // -------------------------------------------------------------------------
    // Furnace fuel satisfaction (runs after ingredient reservation to avoid double-counting)
    // -------------------------------------------------------------------------

    private FuelResolution resolveTotalFuel(VirtualState state, PlanContext ctx, Budget budget) {
        if (state.totalSmeltItems <= 0) {
            return FuelResolution.ok(Collections.emptyMap());
        }
        long requiredTicks = (long) state.totalSmeltItems * FuelCatalog.TICKS_PER_SMELTED_ITEM;

        // 1a. Check if non-convertible-log inventory already has a SINGLE-SLOT fuel stack covering the batch
        //     (Minecraft furnaces only have 1 fuel slot — mixed scraps like 2 planks + 2 sticks + 2 saplings
        //     cannot load together and would otherwise cause FurnaceManager to burn whole raw logs at 4x waste!).
        Map<Item, Integer> nonLogInv = new LinkedHashMap<>();
        boolean hasConvertibleLogs = false;
        for (Map.Entry<Item, Integer> e : state.inv.entrySet()) {
            if (e.getValue() <= 0) {
                continue;
            }
            if (findPlankRecipeFromLog(e.getKey()) == null) {
                nonLogInv.put(e.getKey(), e.getValue());
            } else {
                hasConvertibleLogs = true;
            }
        }
        // When splitting items across >= 2 carried/nearby furnaces:
        // 1. Add a 1-plank rounding margin on (3k+1) items (e.g. 4 = 2+2 -> 4 planks vs 3).
        // 2. If only 1 single Coal/Charcoal is in nonLogInv (fuelable in only 1 furnace!) and
        //    convertible logs are available for a batch >= 4, convert logs to planks so BOTH
        //    furnaces run in parallel (2x faster smelting)!
        int carriedFurnaces = state.inv.getOrDefault(Items.FURNACE, 0)
                + state.inv.getOrDefault(Items.BLAST_FURNACE, 0)
                + state.inv.getOrDefault(Items.SMOKER, 0);
        boolean twoFurnaceAvail = carriedFurnaces >= 2
                || (ctx != null && ctx.nearbyWorkstations != null && ctx.nearbyWorkstations.contains(WorkstationKind.FURNACE));
        int nonLogFuelUnits = 0;
        for (Map.Entry<Item, Integer> fe : nonLogInv.entrySet()) {
            if (FuelCatalog.isAutoSelectableFuel(fe.getKey()) && fe.getValue() != null) {
                nonLogFuelUnits += fe.getValue();
            }
        }
        boolean singleCoalBottleneck = twoFurnaceAvail && state.totalSmeltItems >= 4
                && hasConvertibleLogs && nonLogFuelUnits < 2;
        long singleSlotTargetTicks = (twoFurnaceAvail && state.totalSmeltItems >= 4
                && (state.totalSmeltItems % 3 == 1) && hasConvertibleLogs)
                ? requiredTicks + 300L
                : requiredTicks;
        if (!singleCoalBottleneck && FuelCatalog.hasSingleSlotFuelCovering(nonLogInv, singleSlotTargetTicks)) {
            Map<Item, Integer> invFuel = FuelCatalog.selectSingleSlotFuelForTicks(nonLogInv, requiredTicks, null);
            if (!invFuel.isEmpty()) {
                deductMap(state.inv, invFuel);
                return FuelResolution.ok(invFuel);
            }
        }

        // 1b. Convert the minimum number of remaining burnable logs of ONE log type into planks so
        //     FurnaceManager gets a clean single plank stack covering the batch at 4x fuel efficiency
        //     (1 log = 300 ticks -> 4 planks = 1200 ticks, and planks are never smeltable inputs!).
        if (hasConvertibleLogs) {
            Item bestLog = null;
            RecipeEntry bestPlankRecipe = null;
            long bestPotentialTicks = -1L;
            for (Map.Entry<Item, Integer> e : state.inv.entrySet()) {
                int logs = e.getValue() != null ? e.getValue() : 0;
                if (logs <= 0) {
                    continue;
                }
                RecipeEntry plankRecipe = findPlankRecipeFromLog(e.getKey());
                if (plankRecipe == null || !FuelCatalog.isAutoSelectableFuel(plankRecipe.output())) {
                    continue;
                }
                int plankTicks = FuelCatalog.burnTicks(plankRecipe.output());
                int plankTicksPerLog = plankRecipe.outputCount() * plankTicks;
                if (plankTicksPerLog <= FuelCatalog.burnTicks(e.getKey())) {
                    continue;
                }
                int existingPlanks = nonLogInv.getOrDefault(plankRecipe.output(), 0);
                long potentialTicks = (long) Math.min(64, existingPlanks + logs * plankRecipe.outputCount()) * plankTicks;
                if (potentialTicks > bestPotentialTicks) {
                    bestPotentialTicks = potentialTicks;
                    bestLog = e.getKey();
                    bestPlankRecipe = plankRecipe;
                }
            }
            if (bestLog != null && bestPlankRecipe != null) {
                int logsAvail = state.inv.getOrDefault(bestLog, 0);
                int plankTicks = FuelCatalog.burnTicks(bestPlankRecipe.output());
                int plankTicksPerLog = bestPlankRecipe.outputCount() * plankTicks;
                long existingPlankTicks = (long) nonLogInv.getOrDefault(bestPlankRecipe.output(), 0) * plankTicks;
                long neededExtraTicks = Math.max(0L, singleSlotTargetTicks - existingPlankTicks);
                int neededLogs = (int) Math.min(logsAvail, (neededExtraTicks + plankTicksPerLog - 1L) / plankTicksPerLog);
                if (neededLogs > 0) {
                    state.takeFromInventory(bestLog, neededLogs);
                    int craftedPlanks = neededLogs * bestPlankRecipe.outputCount();
                    state.addInventory(bestPlankRecipe.output(), craftedPlanks);
                    nonLogInv.merge(bestPlankRecipe.output(), craftedPlanks, Integer::sum);
                    state.steps.add(0, CraftStep.recipe(bestPlankRecipe, neededLogs));
                }
            }
            if (FuelCatalog.hasSingleSlotFuelCovering(nonLogInv, requiredTicks)) {
                Map<Item, Integer> afterPlanks = FuelCatalog.selectSingleSlotFuelForTicks(nonLogInv, requiredTicks, null);
                if (!afterPlanks.isEmpty()) {
                    deductMap(state.inv, afterPlanks);
                    return FuelResolution.ok(afterPlanks);
                }
            }
            // Also convert any remaining log types if a single log type wasn't enough on its own
            long nonLogTicks = FuelCatalog.totalAvailableBurnTicks(nonLogInv);
            if (nonLogTicks < requiredTicks) {
                for (Map.Entry<Item, Integer> e : new ArrayList<>(state.inv.entrySet())) {
                    if (e.getValue() <= 0) {
                        continue;
                    }
                    RecipeEntry plankRecipe = findPlankRecipeFromLog(e.getKey());
                    if (plankRecipe != null && FuelCatalog.isAutoSelectableFuel(plankRecipe.output())) {
                        int logs = e.getValue();
                        int plankTicksPerLog = plankRecipe.outputCount() * FuelCatalog.burnTicks(plankRecipe.output());
                        if (plankTicksPerLog > FuelCatalog.burnTicks(e.getKey())) {
                            int neededLogs = (int) Math.min(logs, (requiredTicks - nonLogTicks + plankTicksPerLog - 1) / plankTicksPerLog);
                            if (neededLogs > 0) {
                                state.takeFromInventory(e.getKey(), neededLogs);
                                int craftedPlanks = neededLogs * plankRecipe.outputCount();
                                state.addInventory(plankRecipe.output(), craftedPlanks);
                                nonLogInv.merge(plankRecipe.output(), craftedPlanks, Integer::sum);
                                state.steps.add(0, CraftStep.recipe(plankRecipe, neededLogs));
                                nonLogTicks = FuelCatalog.totalAvailableBurnTicks(nonLogInv);
                                if (nonLogTicks >= requiredTicks) {
                                    break;
                                }
                            }
                        }
                    }
                }
            }
        }

        // 1c. Fallback: multi-fuel non-log combination (e.g. planks + sticks when no logs remain)
        Map<Item, Integer> multiNonLogFuel = FuelCatalog.selectMinimalFuelForTicks(nonLogInv, requiredTicks);
        if (!multiNonLogFuel.isEmpty()) {
            deductMap(state.inv, multiNonLogFuel);
            return FuelResolution.ok(multiNonLogFuel);
        }

        // 1d. Last-resort inventory fallback (including any unconvertible logs/wood)
        Map<Item, Integer> fullInvFuel = FuelCatalog.selectMinimalFuelForTicks(state.inv, requiredTicks);
        if (!fullInvFuel.isEmpty()) {
            deductMap(state.inv, fullInvFuel);
            return FuelResolution.ok(fullInvFuel);
        }

        // 2. Try combined remaining inventory + storage fuel (pulling only the additional fuel from storage)
        if (ctx.allowStorage && !state.storage.isEmpty()) {
            Map<Item, Integer> combined = new LinkedHashMap<>(state.inv);
            for (Map.Entry<Item, Integer> e : state.storage.entrySet()) {
                combined.merge(e.getKey(), e.getValue(), Integer::sum);
            }
            Map<Item, Integer> combinedFuel = FuelCatalog.selectMinimalFuelForTicks(combined, requiredTicks);
            if (!combinedFuel.isEmpty()) {
                for (Map.Entry<Item, Integer> e : combinedFuel.entrySet()) {
                    int fromInv = state.takeFromInventory(e.getKey(), e.getValue());
                    int fromStorage = e.getValue() - fromInv;
                    if (fromStorage > 0) {
                        state.takeFromStorage(e.getKey(), fromStorage);
                    }
                }
                return FuelResolution.ok(combinedFuel);
            }
        }

        // 4. If gathering is allowed, gather coal (if pickaxe tier >= WOOD or craftable) or oak logs -> planks
        if (ctx.allowGather) {
            long shortfall = Math.max(0L, requiredTicks - FuelCatalog.totalAvailableBurnTicks(state.inv));
            Optional<GatherSourceSpec> coalSource = ctx.gatherSources.lookup(Items.COAL);
            if (coalSource.isPresent()) {
                int coalNeeded = (int) Math.max(1L, (shortfall + 1599L) / 1600L);
                VirtualState coalBranch = state.copy();
                SolveOutcome gathered = satisfyViaGather(
                        Items.COAL, coalNeeded, 0, coalBranch, ctx, new HashSet<>(), budget, coalSource.get());
                if (gathered.success) {
                    // Prepend newly added gather/bootstrap steps before smelting steps
                    int addedCount = gathered.state.steps.size() - state.steps.size();
                    List<CraftStep> added = new ArrayList<>(gathered.state.steps.subList(state.steps.size(), gathered.state.steps.size()));
                    state.steps.addAll(0, added);
                    state.addInventory(Items.COAL, coalNeeded);
                    state.pickaxeTier = gathered.state.pickaxeTier;
                    state.availableWorkstations.addAll(gathered.state.availableWorkstations);
                    state.cost += addedCount * 10.0;
                    Map<Item, Integer> picked = FuelCatalog.selectMinimalFuelForTicks(state.inv, requiredTicks);
                    if (!picked.isEmpty()) {
                        deductMap(state.inv, picked);
                        return FuelResolution.ok(picked);
                    }
                }
            }
            Optional<GatherSourceSpec> logSource = ctx.gatherSources.lookup(Items.OAK_LOG);
            RecipeEntry oakPlanks = findPlankRecipeFromLog(Items.OAK_LOG);
            if (logSource.isPresent() && oakPlanks != null) {
                int logsNeeded = (int) Math.max(1L, (shortfall + 1199L) / 1200L);
                state.steps.add(0, CraftStep.recipe(oakPlanks, logsNeeded));
                state.steps.add(0, CraftStep.gather(Items.OAK_LOG, logsNeeded, logSource.get()));
                state.addInventory(Items.OAK_PLANKS, logsNeeded * 4);
                Map<Item, Integer> picked = FuelCatalog.selectMinimalFuelForTicks(state.inv, requiredTicks);
                if (!picked.isEmpty()) {
                    deductMap(state.inv, picked);
                    return FuelResolution.ok(picked);
                }
            }
        }

        long shortfallTicks = Math.max(200L, requiredTicks - FuelCatalog.totalAvailableBurnTicks(state.inv));
        return FuelResolution.fail(shortfallTicks);
    }

    private boolean canPotentiallySupplyFuel(VirtualState state, PlanContext ctx) {
        if (state.totalSmeltItems <= 0) {
            return true;
        }
        long requiredTicks = (long) state.totalSmeltItems * FuelCatalog.TICKS_PER_SMELTED_ITEM;
        if (potentialFuelTicks(state, ctx) >= requiredTicks) {
            return true;
        }
        if (ctx.allowGather) {
            return ctx.gatherSources.lookup(Items.COAL).isPresent()
                    || ctx.gatherSources.lookup(Items.OAK_LOG).isPresent();
        }
        return false;
    }

    private long potentialFuelTicks(VirtualState state, PlanContext ctx) {
        long ticks = 0L;
        for (Map.Entry<Item, Integer> e : state.inv.entrySet()) {
            int count = e.getValue() != null ? e.getValue() : 0;
            if (count <= 0) {
                continue;
            }
            if (FuelCatalog.isAutoSelectableFuel(e.getKey())) {
                int perItem = FuelCatalog.burnTicks(e.getKey());
                RecipeEntry plankRecipe = findPlankRecipeFromLog(e.getKey());
                if (plankRecipe != null && FuelCatalog.isAutoSelectableFuel(plankRecipe.output())) {
                    perItem = Math.max(perItem, plankRecipe.outputCount() * FuelCatalog.burnTicks(plankRecipe.output()));
                }
                ticks += (long) count * perItem;
            }
        }
        if (ctx.allowStorage) {
            ticks += FuelCatalog.totalAvailableBurnTicks(state.storage);
        }
        return ticks;
    }

    private RecipeEntry findPlankRecipeFromLog(Item log) {
        if (log == null) {
            return null;
        }
        String path = BuiltInRegistries.ITEM.getKey(log).getPath();
        if (!path.endsWith("_log") && !path.endsWith("_wood")) {
            return null;
        }
        for (RecipeEntry r : catalog.allRecipes()) {
            if (r.kind() == RecipeKind.CRAFT_2X2 && r.outputCount() == 4
                    && r.gridSlots().size() == 1
                    && r.gridSlots().get(0) != null
                    && r.gridSlots().get(0).accepts(log)
                    && BuiltInRegistries.ITEM.getKey(r.output()).getPath().endsWith("_planks")) {
                return r;
            }
        }
        return null;
    }

    // -------------------------------------------------------------------------
    // Plan consolidation & heuristics
    // -------------------------------------------------------------------------

    private CraftPlan consolidatePlan(
            Item target,
            int count,
            VirtualState state,
            Map<Item, Integer> fuelPlan
    ) {
        List<CraftStep> consolidated = new ArrayList<>();

        // 1. Emit single consolidated leading RESTOCK step if any items are pulled from storage
        if (!state.restockRequests.isEmpty()) {
            consolidated.add(CraftStep.restock(state.restockRequests));
        }

        // 2. Append topological steps, merging adjacent identical GATHER steps
        for (CraftStep step : state.steps) {
            if (step.type() == CraftStep.Type.GATHER && !consolidated.isEmpty()) {
                CraftStep prev = consolidated.get(consolidated.size() - 1);
                if (prev.type() == CraftStep.Type.GATHER && prev.gatherTargetItem() == step.gatherTargetItem()) {
                    GatherSourceSpec mergedSpec = new GatherSourceSpec(
                            prev.gatherSourceBlocks(),
                            prev.gatherMinPickaxeTier(),
                            prev.gatherPreferVeinClustering()
                    );
                    consolidated.set(
                            consolidated.size() - 1,
                            CraftStep.gather(prev.gatherTargetItem(), prev.gatherTargetCount() + step.gatherTargetCount(), mergedSpec)
                    );
                    continue;
                }
            }
            consolidated.add(step);
        }

        return new CraftPlan(target, count, consolidated, fuelPlan, state.usedWorkstations, state.cost);
    }

    private double heuristicRecipeRank(RecipeEntry recipe, VirtualState state, PlanContext ctx) {
        double score = 0.0;
        if (recipe.hasExtraComponents()) {
            score += 500.0;
        }
        boolean directOwned = hasAllDirectInputsInInventory(recipe, state);
        boolean directInStorage = !directOwned && ctx.allowStorage && hasAllDirectInputsInInventoryOrStorage(recipe, state);
        if (directOwned) {
            score -= 50.0;
        } else if (directInStorage) {
            score -= 20.0;
        }

        WorkstationKind ws = recipe.kind().requiredWorkstation();
        boolean wsReady = ws == null
                || state.availableWorkstations.contains(ws)
                || (ctx.allowPlaceWorkstations && state.inv.getOrDefault(ws.item(), 0) > 0);

        switch (recipe.kind()) {
            case CRAFT_2X2:
                score += 1.0;
                break;
            case STONECUT:
                score += wsReady ? 2.0 : 40.0;
                break;
            case BLAST:
            case SMOKE:
                score += wsReady ? 4.0 : 50.0;
                break;
            case CRAFT_3X3:
                score += wsReady ? 6.0 : 25.0;
                break;
            case SMELT:
                score += wsReady ? 10.0 : 35.0;
                break;
        }

        // Material efficiency ratio (inputs per output): stonecutter 1:1 beats 3x3 6:4!
        double ratio = (double) recipe.totalInputCount() / Math.max(1, recipe.outputCount());
        score += ratio * 3.0;
        return score;
    }

    private double minimumStepCost(RecipeEntry recipe, VirtualState state) {
        WorkstationKind ws = recipe.kind().requiredWorkstation();
        boolean wsReady = ws == null || state.availableWorkstations.contains(ws);
        switch (recipe.kind()) {
            case CRAFT_2X2:
                return 2.0;
            case STONECUT:
                return wsReady ? 3.0 : 15.0;
            case CRAFT_3X3:
                return wsReady ? 5.0 : 15.0;
            case BLAST:
            case SMOKE:
                return wsReady ? 8.0 : 25.0;
            case SMELT:
            default:
                return wsReady ? 12.0 : 25.0;
        }
    }

    private double recipeStepCost(RecipeEntry recipe, int batches, VirtualState stateBefore) {
        WorkstationKind ws = recipe.kind().requiredWorkstation();
        boolean wsAlreadyAvailable = ws == null || stateBefore.availableWorkstations.contains(ws);
        int produced = batches * recipe.outputCount();
        switch (recipe.kind()) {
            case CRAFT_2X2:
                return 2.0;
            case STONECUT:
                return wsAlreadyAvailable ? 3.0 : 25.0;
            case CRAFT_3X3:
                return wsAlreadyAvailable ? 5.0 : 20.0;
            case BLAST:
            case SMOKE:
                return (wsAlreadyAvailable ? 8.0 : 40.0) + 0.5 * produced;
            case SMELT:
            default:
                return (wsAlreadyAvailable ? 12.0 : 30.0) + 1.0 * produced;
        }
    }

    private boolean isDecompressionRecipe(RecipeEntry recipe) {
        if (!recipe.kind().isCrafting()) {
            return false;
        }
        return recipe.outputCount() >= 9 && recipe.totalInputCount() == 1;
    }

    private boolean hasAnyDirectInputOwned(RecipeEntry recipe, VirtualState state, PlanContext ctx) {
        for (IngredientSpec spec : recipe.nonEmptyIngredients()) {
            for (Item it : spec.acceptedItems()) {
                if (state.inv.getOrDefault(it, 0) > 0) {
                    return true;
                }
                if (ctx.allowStorage && state.storage.getOrDefault(it, 0) > 0) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean hasAllDirectInputsInInventory(RecipeEntry recipe, VirtualState state) {
        Map<IngredientSpec, Integer> grouped = groupIngredients(recipe, 1);
        for (Map.Entry<IngredientSpec, Integer> e : grouped.entrySet()) {
            int have = 0;
            for (Item it : e.getKey().acceptedItems()) {
                have += state.inv.getOrDefault(it, 0);
            }
            if (have < e.getValue()) {
                return false;
            }
        }
        return true;
    }

    private boolean hasAllDirectInputsInInventoryOrStorage(RecipeEntry recipe, VirtualState state) {
        Map<IngredientSpec, Integer> grouped = groupIngredients(recipe, 1);
        for (Map.Entry<IngredientSpec, Integer> e : grouped.entrySet()) {
            int have = 0;
            for (Item it : e.getKey().acceptedItems()) {
                have += state.inv.getOrDefault(it, 0) + state.storage.getOrDefault(it, 0);
            }
            if (have < e.getValue()) {
                return false;
            }
        }
        return true;
    }

    private static Map<IngredientSpec, Integer> groupIngredients(RecipeEntry recipe, int batches) {
        Map<IngredientSpec, Integer> grouped = new LinkedHashMap<>();
        for (IngredientSpec spec : recipe.gridSlots()) {
            if (spec != null && !spec.isEmpty()) {
                grouped.merge(spec, batches, Integer::sum);
            }
        }
        return grouped;
    }

    private List<Item> orderAcceptedItems(Set<Item> accepted, VirtualState state, PlanContext ctx) {
        if (accepted.size() <= 1) {
            return new ArrayList<>(accepted);
        }
        List<Item> ordered = new ArrayList<>(accepted);
        ordered.sort((a, b) -> {
            int aInv = state.inv.getOrDefault(a, 0);
            int bInv = state.inv.getOrDefault(b, 0);
            if ((aInv > 0) != (bInv > 0)) {
                return aInv > 0 ? -1 : 1;
            }
            int aStor = ctx.allowStorage ? state.storage.getOrDefault(a, 0) : 0;
            int bStor = ctx.allowStorage ? state.storage.getOrDefault(b, 0) : 0;
            if ((aStor > 0) != (bStor > 0)) {
                return aStor > 0 ? -1 : 1;
            }
            int aPref = canonicalPreferenceIndex(a);
            int bPref = canonicalPreferenceIndex(b);
            if (aPref != bPref) {
                return Integer.compare(aPref, bPref);
            }
            return BuiltInRegistries.ITEM.getKey(a).toString().compareTo(BuiltInRegistries.ITEM.getKey(b).toString());
        });
        return ordered;
    }

    private List<Item> selectRepresentativeItems(Set<Item> accepted, VirtualState state, PlanContext ctx) {
        if (accepted.size() <= 4) {
            return orderAcceptedItems(accepted, state, ctx);
        }
        LinkedHashSet<Item> selected = new LinkedHashSet<>();
        // 1. Any item whose direct recipe inputs are currently owned in inventory or storage
        for (Item candidate : accepted) {
            for (RecipeEntry r : catalog.recipesForOutput(candidate)) {
                if (!isDecompressionRecipe(r) && hasAnyDirectInputOwned(r, state, ctx)) {
                    selected.add(candidate);
                    break;
                }
            }
        }
        // 2. Canonical preferred items present in the tag (e.g. oak_planks, cobblestone, oak_log)
        for (Item pref : CANONICAL_TAG_PREFERENCES) {
            if (accepted.contains(pref)) {
                selected.add(pref);
            }
        }
        // 3. Any gatherable items (capped to avoid expanding 40 wood variants unnecessarily)
        if (ctx.allowGather && selected.size() < 4) {
            for (Item candidate : accepted) {
                if (ctx.gatherSources.lookup(candidate).isPresent()) {
                    selected.add(candidate);
                    if (selected.size() >= 6) {
                        break;
                    }
                }
            }
        }
        // 4. Fill up to 6 deterministic representatives if still sparse
        if (selected.size() < 4) {
            for (Item candidate : accepted) {
                selected.add(candidate);
                if (selected.size() >= 6) {
                    break;
                }
            }
        }
        return new ArrayList<>(selected);
    }

    private static int canonicalPreferenceIndex(Item item) {
        int idx = CANONICAL_TAG_PREFERENCES.indexOf(item);
        return idx >= 0 ? idx : 1000;
    }

    private String smeltHintFor(Item item) {
        for (RecipeEntry r : catalog.recipesForOutput(item)) {
            if (r.kind().isSmelting() && !r.gridSlots().isEmpty()) {
                IngredientSpec in = r.gridSlots().get(0);
                if (in != null && !in.acceptedItems().isEmpty()) {
                    Item firstIn = in.acceptedItems().iterator().next();
                    return "or smelt " + BuiltInRegistries.ITEM.getKey(firstIn).getPath() + " + fuel";
                }
            }
        }
        return "";
    }

    private boolean shouldPreferFailure(FailureInfo recipeFail, FailureInfo directFail, Item item, int deficit) {
        if (recipeFail.isEmpty()) {
            return false;
        }
        // Prefer reporting a missing workstation if that's the only blocker
        if (!recipeFail.missingWorkstations.isEmpty() && recipeFail.missingItems.isEmpty()) {
            return true;
        }
        if (recipeFail.score() < directFail.score()) {
            return true;
        }
        // For composite crafted items (e.g. iron_pickaxe with >= 2 distinct ingredient types and not a
        // smelted base material), prefer reporting the missing crafting ingredients over the item itself.
        List<RecipeEntry> recs = catalog.recipesForOutput(item);
        boolean isSmeltedBase = false;
        boolean hasCompositeCraft = false;
        for (RecipeEntry r : recs) {
            if (r.kind().isSmelting()) {
                isSmeltedBase = true;
            }
            if (r.kind().isCrafting() && !isDecompressionRecipe(r) && groupIngredients(r, 1).size() >= 2) {
                hasCompositeCraft = true;
            }
        }
        return hasCompositeCraft && !isSmeltedBase;
    }

    private static void deductMap(Map<Item, Integer> stock, Map<Item, Integer> toRemove) {
        for (Map.Entry<Item, Integer> e : toRemove.entrySet()) {
            int cur = stock.getOrDefault(e.getKey(), 0);
            int next = cur - e.getValue();
            if (next <= 0) {
                stock.remove(e.getKey());
            } else {
                stock.put(e.getKey(), next);
            }
        }
    }

    // -------------------------------------------------------------------------
    // Internal mutable planning state
    // -------------------------------------------------------------------------

    private static final class VirtualState {
        final Map<Item, Integer> inv;
        final Map<Item, Integer> storage;
        final Map<Item, Integer> restockRequests;
        final EnumSet<WorkstationKind> availableWorkstations;
        final EnumSet<WorkstationKind> usedWorkstations;
        final List<CraftStep> steps;
        ToolTier pickaxeTier;
        int totalSmeltItems;
        double cost;

        private VirtualState(
                Map<Item, Integer> inv,
                Map<Item, Integer> storage,
                Map<Item, Integer> restockRequests,
                EnumSet<WorkstationKind> availableWorkstations,
                EnumSet<WorkstationKind> usedWorkstations,
                List<CraftStep> steps,
                ToolTier pickaxeTier,
                int totalSmeltItems,
                double cost
        ) {
            this.inv = inv;
            this.storage = storage;
            this.restockRequests = restockRequests;
            this.availableWorkstations = availableWorkstations;
            this.usedWorkstations = usedWorkstations;
            this.steps = steps;
            this.pickaxeTier = pickaxeTier;
            this.totalSmeltItems = totalSmeltItems;
            this.cost = cost;
        }

        static VirtualState fromContext(PlanContext ctx) {
            EnumSet<WorkstationKind> availWs = EnumSet.noneOf(WorkstationKind.class);
            availWs.addAll(ctx.nearbyWorkstations);
            return new VirtualState(
                    new LinkedHashMap<>(ctx.inventoryStock),
                    ctx.allowStorage ? new LinkedHashMap<>(ctx.storageStock) : new LinkedHashMap<>(),
                    new LinkedHashMap<>(),
                    availWs,
                    EnumSet.noneOf(WorkstationKind.class),
                    new ArrayList<>(),
                    ctx.bestAvailablePickaxeTier,
                    0,
                    0.0
            );
        }

        VirtualState copy() {
            return new VirtualState(
                    new LinkedHashMap<>(inv),
                    new LinkedHashMap<>(storage),
                    new LinkedHashMap<>(restockRequests),
                    EnumSet.copyOf(availableWorkstations),
                    EnumSet.copyOf(usedWorkstations),
                    new ArrayList<>(steps),
                    pickaxeTier,
                    totalSmeltItems,
                    cost
            );
        }

        int takeFromInventory(Item item, int count) {
            int have = inv.getOrDefault(item, 0);
            int take = Math.min(have, count);
            if (take > 0) {
                int rem = have - take;
                if (rem <= 0) {
                    inv.remove(item);
                } else {
                    inv.put(item, rem);
                }
            }
            return take;
        }

        int takeFromStorage(Item item, int count) {
            int have = storage.getOrDefault(item, 0);
            int take = Math.min(have, count);
            if (take > 0) {
                int rem = have - take;
                if (rem <= 0) {
                    storage.remove(item);
                } else {
                    storage.put(item, rem);
                }
                restockRequests.merge(item, take, Integer::sum);
            }
            return take;
        }

        void addInventory(Item item, int count) {
            if (item != null && count > 0) {
                inv.merge(item, count, Integer::sum);
            }
        }
    }

    private static final class FailureInfo {
        final Map<Item, Integer> missingItems = new LinkedHashMap<>();
        final EnumSet<WorkstationKind> missingWorkstations = EnumSet.noneOf(WorkstationKind.class);
        long missingFuelTicks = 0L;
        String reason = "";

        static FailureInfo missingItem(Item item, int count, String reason) {
            FailureInfo f = new FailureInfo();
            if (item != null && count > 0) {
                f.missingItems.put(item, count);
            }
            f.reason = reason == null ? "" : reason;
            return f;
        }

        static FailureInfo missingWorkstation(WorkstationKind ws) {
            FailureInfo f = new FailureInfo();
            if (ws != null) {
                f.missingWorkstations.add(ws);
            }
            return f;
        }

        void merge(FailureInfo other) {
            if (other == null) {
                return;
            }
            for (Map.Entry<Item, Integer> e : other.missingItems.entrySet()) {
                missingItems.merge(e.getKey(), e.getValue(), Integer::sum);
            }
            missingWorkstations.addAll(other.missingWorkstations);
            missingFuelTicks += other.missingFuelTicks;
            if (reason.isEmpty() && !other.reason.isEmpty()) {
                reason = other.reason;
            }
        }

        FailureInfo copy() {
            FailureInfo c = new FailureInfo();
            c.merge(this);
            return c;
        }

        boolean isEmpty() {
            return missingItems.isEmpty() && missingWorkstations.isEmpty() && missingFuelTicks <= 0L;
        }

        int score() {
            int sum = 0;
            for (int v : missingItems.values()) {
                sum += Math.max(0, v);
            }
            sum += missingWorkstations.size() * 4;
            if (missingFuelTicks > 0L) {
                sum += (int) Math.max(1L, (missingFuelTicks + 1599L) / 1600L);
            }
            return sum == 0 ? Integer.MAX_VALUE : sum;
        }
    }

    private static final class SolveOutcome {
        final boolean success;
        final VirtualState state;
        final FailureInfo failure;

        private SolveOutcome(boolean success, VirtualState state, FailureInfo failure) {
            this.success = success;
            this.state = state;
            this.failure = failure;
        }

        static SolveOutcome ok(VirtualState state) {
            return new SolveOutcome(true, state, null);
        }

        static SolveOutcome fail(FailureInfo failure) {
            return new SolveOutcome(false, null, failure);
        }
    }

    private static final class FuelResolution {
        final boolean success;
        final Map<Item, Integer> fuelPlan;
        final Map<Item, Integer> missingItems;
        final long missingFuelTicks;

        private FuelResolution(boolean success, Map<Item, Integer> fuelPlan, Map<Item, Integer> missingItems, long missingFuelTicks) {
            this.success = success;
            this.fuelPlan = fuelPlan;
            this.missingItems = missingItems;
            this.missingFuelTicks = missingFuelTicks;
        }

        static FuelResolution ok(Map<Item, Integer> fuelPlan) {
            return new FuelResolution(true, fuelPlan, Collections.emptyMap(), 0L);
        }

        static FuelResolution fail(long shortfallTicks) {
            return new FuelResolution(false, Collections.emptyMap(), Collections.emptyMap(), shortfallTicks);
        }
    }

    private static final class Budget {
        int remaining;

        Budget(int max) {
            this.remaining = max;
        }

        boolean consume() {
            if (remaining <= 0) {
                return false;
            }
            remaining--;
            return true;
        }
    }
}
