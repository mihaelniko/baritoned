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

import baritone.TestBootstrap;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.SelectableRecipe;
import net.minecraft.world.item.crafting.StonecutterRecipe;
import net.minecraft.world.item.crafting.display.SlotDisplay;
import net.minecraft.util.context.ContextMap;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.*;

import static org.junit.Assert.*;

/**
 * Unit tests for Sub-Project 6 Unit B: {@link CraftingDriver} 2x2/3x3 mapping & batch clamping,
 * {@link StonecutterDriver} recipe index matching, {@link FurnaceManager} weighted multi-furnace
 * splitting/fuel budgeting/poll estimation, and {@link WorkstationSession} reclamation guards.
 */
public class UnitBWorkstationAndFurnaceTest {

    private static RecipeCatalog catalog;

    @BeforeClass
    public static void bootstrap() {
        TestBootstrap.init();
        catalog = RecipeCatalog.getInstance();
    }

    @Test
    public void craftingDriverMaps2x2And3x3GridsAndClampsNonStackableAndFreeSlotBounds() {
        // 1. 2x2 shaped recipe: stick ("#", "#") -> slots 1 and 3 in InventoryMenu (2x2), 1 and 4 in CraftingMenu (3x3)
        RecipeEntry stickRecipe = catalog.recipesForOutput(Items.STICK).stream()
                .filter(r -> r.kind() == RecipeKind.CRAFT_2X2 && r.isShaped())
                .findFirst()
                .orElseThrow();

        Map<Integer, IngredientSpec> map2x2 = CraftingDriver.mapGridSlots(stickRecipe, false);
        assertEquals(Set.of(1, 3), map2x2.keySet());
        assertTrue(map2x2.get(1).accepts(Items.OAK_PLANKS));
        assertTrue(map2x2.get(3).accepts(Items.OAK_PLANKS));

        Map<Integer, IngredientSpec> map3x3 = CraftingDriver.mapGridSlots(stickRecipe, true);
        assertEquals(Set.of(1, 4), map3x3.keySet());

        // 2. 2x2 shapeless recipe: oak_planks -> slot 1
        RecipeEntry planksRecipe = catalog.recipesForOutput(Items.OAK_PLANKS).stream()
                .filter(r -> r.kind() == RecipeKind.CRAFT_2X2 && !r.isShaped())
                .findFirst()
                .orElseThrow();
        Map<Integer, IngredientSpec> shapeless2x2 = CraftingDriver.mapGridSlots(planksRecipe, false);
        assertEquals(Set.of(1), shapeless2x2.keySet());
        assertTrue(shapeless2x2.get(1).accepts(Items.OAK_LOG));

        // 3. 3x3 shaped recipe: iron_pickaxe ("XXX", " # ", " # ") -> slots 1, 2, 3, 5, 8 in CraftingMenu
        RecipeEntry pickRecipe = catalog.recipesForOutput(Items.IRON_PICKAXE).stream()
                .filter(r -> r.kind() == RecipeKind.CRAFT_3X3)
                .findFirst()
                .orElseThrow();
        assertTrue("3x3 recipe must not map onto 2x2 grid",
                CraftingDriver.mapGridSlots(pickRecipe, false).isEmpty());
        Map<Integer, IngredientSpec> pickMap = CraftingDriver.mapGridSlots(pickRecipe, true);
        assertEquals(Set.of(1, 2, 3, 5, 8), pickMap.keySet());
        assertTrue(pickMap.get(1).accepts(Items.IRON_INGOT));
        assertTrue(pickMap.get(2).accepts(Items.IRON_INGOT));
        assertTrue(pickMap.get(3).accepts(Items.IRON_INGOT));
        assertTrue(pickMap.get(5).accepts(Items.STICK));
        assertTrue(pickMap.get(8).accepts(Items.STICK));

        // 4. Batch clamping for non-stackable items (tools/boats = batch 1)
        List<ItemStack> inv = emptyInv();
        inv.set(0, new ItemStack(Items.IRON_INGOT, 32));
        inv.set(1, new ItemStack(Items.STICK, 32));
        assertEquals("Non-stackable pickaxe must strictly clamp to batch size 1",
                1, CraftingDriver.computeSafeBatchSize(pickRecipe, 5, inv));

        RecipeEntry boatRecipe = catalog.recipesForOutput(Items.OAK_BOAT).stream()
                .filter(r -> r.kind() == RecipeKind.CRAFT_3X3)
                .findFirst()
                .orElseThrow();
        List<ItemStack> boatInv = emptyInv();
        boatInv.set(0, new ItemStack(Items.OAK_PLANKS, 64));
        assertEquals("Non-stackable boat must clamp to batch size 1",
                1, CraftingDriver.computeSafeBatchSize(boatRecipe, 4, boatInv));

        // 5. Stackable craft bounded by outputMaxStackSize / outputCount (planks: 64 / 4 = 16 batches max)
        List<ItemStack> logInv = emptyInv();
        logInv.set(0, new ItemStack(Items.OAK_LOG, 64));
        assertEquals(16, CraftingDriver.computeSafeBatchSize(planksRecipe, 20, logInv));

        // 6. Free-slot bound: completely full inventory with no matching partial stack -> 0 (refuses to craft & drop)
        List<ItemStack> fullInv = new ArrayList<>(Collections.nCopies(36, new ItemStack(Items.COBBLESTONE, 64)));
        fullInv.set(0, new ItemStack(Items.OAK_LOG, 16));
        assertEquals("Full inventory without free slot or partial output stack must return 0",
                0, CraftingDriver.computeSafeBatchSize(planksRecipe, 4, fullInv));

        // With a partial stack of 60 oak_planks (room for 4 = 1 batch), allows exactly 1 batch!
        fullInv.set(1, new ItemStack(Items.OAK_PLANKS, 60));
        assertEquals(1, CraftingDriver.computeSafeBatchSize(planksRecipe, 4, fullInv));
    }

    @Test
    public void stonecutterDriverMatchesSelectableRecipeOutputs() {
        List<SelectableRecipe.SingleInputEntry<StonecutterRecipe>> entries = List.of(
                new SelectableRecipe.SingleInputEntry<>(
                        Ingredient.of(Items.STONE),
                        new SelectableRecipe<>(new SlotDisplay.ItemSlotDisplay(Items.STONE_SLAB), Optional.empty())
                ),
                new SelectableRecipe.SingleInputEntry<>(
                        Ingredient.of(Items.STONE),
                        new SelectableRecipe<>(new SlotDisplay.ItemSlotDisplay(Items.STONE_STAIRS), Optional.empty())
                ),
                new SelectableRecipe.SingleInputEntry<>(
                        Ingredient.of(Items.STONE),
                        new SelectableRecipe<>(new SlotDisplay.ItemSlotDisplay(Items.STONE_BRICKS), Optional.empty())
                )
        );
        SelectableRecipe.SingleInputSet<StonecutterRecipe> visible = new SelectableRecipe.SingleInputSet<>(entries);
        ContextMap emptyCtx = ContextMap.EMPTY;

        assertEquals(0, StonecutterDriver.findRecipeButtonIndex(visible, emptyCtx, Items.STONE_SLAB));
        assertEquals(1, StonecutterDriver.findRecipeButtonIndex(visible, emptyCtx, Items.STONE_STAIRS));
        assertEquals(2, StonecutterDriver.findRecipeButtonIndex(visible, emptyCtx, Items.STONE_BRICKS));
        assertEquals(-1, StonecutterDriver.findRecipeButtonIndex(visible, emptyCtx, Items.CHISELED_STONE_BRICKS));

        // List overload check
        List<ItemStack> resolved = List.of(
                new ItemStack(Items.STONE_SLAB, 2),
                new ItemStack(Items.STONE_STAIRS, 1)
        );
        assertEquals(1, StonecutterDriver.findRecipeButtonIndex(resolved, Items.STONE_STAIRS));
    }

    @Test
    public void furnaceManagerSplitsWeightedBatchesBudgetsFuelEstimatesPollAndGuardsReclaim() {
        // 1. Weighted parallel split: BlastFurnace (2x weight, 100 ticks) + Furnace (1x weight, 200 ticks)
        BlockPos blastPos = new BlockPos(10, 64, 10);
        BlockPos furnacePos = new BlockPos(12, 64, 10);
        BlockPos smokerPos = new BlockPos(14, 64, 10); // incompatible with BLAST (raw_iron)

        List<FurnaceManager.FurnaceSlotInfo> discovered = List.of(
                new FurnaceManager.FurnaceSlotInfo(furnacePos, WorkstationKind.FURNACE),
                new FurnaceManager.FurnaceSlotInfo(smokerPos, WorkstationKind.SMOKER),
                new FurnaceManager.FurnaceSlotInfo(blastPos, WorkstationKind.BLAST_FURNACE)
        );

        Map<Item, Integer> fuelPool = new LinkedHashMap<>();
        fuelPool.put(Items.COAL, 8);

        List<FurnaceManager.FurnaceAssignment> assignments = FurnaceManager.splitBatchAcrossFurnaces(
                discovered, RecipeKind.BLAST, 30, fuelPool, 4);

        assertEquals("Smoker must be filtered out for BLAST, leaving BlastFurnace + Furnace", 2, assignments.size());
        assertEquals(WorkstationKind.BLAST_FURNACE, assignments.get(0).kind());
        assertEquals(20, assignments.get(0).inputCount());
        assertEquals(100, assignments.get(0).effectiveCookTicksPerItem());

        assertEquals(WorkstationKind.FURNACE, assignments.get(1).kind());
        assertEquals(10, assignments.get(1).inputCount());
        assertEquals(200, assignments.get(1).effectiveCookTicksPerItem());

        // Minimal fuel split budgeting: 20 items -> 3 coal (4800 >= 4000 ticks), 10 items -> 2 coal (3200 >= 2000 ticks)
        assertEquals(Integer.valueOf(3), assignments.get(0).fuelToLoad().get(Items.COAL));
        assertEquals(Integer.valueOf(2), assignments.get(1).fuelToLoad().get(Items.COAL));

        // 2. Non-blocking poll tick estimation: both finish at exact same wall-clock tick (1000 + 2000 = 3000)!
        FurnaceManager.TrackedFurnace tfBlast = new FurnaceManager.TrackedFurnace(assignments.get(0));
        tfBlast.loaded = true;
        tfBlast.estimatedReadyTick = FurnaceManager.estimateReadyTick(1000L, 20, 100);

        FurnaceManager.TrackedFurnace tfFurnace = new FurnaceManager.TrackedFurnace(assignments.get(1));
        tfFurnace.loaded = true;
        tfFurnace.estimatedReadyTick = FurnaceManager.estimateReadyTick(1000L, 10, 200);

        assertEquals(3000L, tfBlast.estimatedReadyTick);
        assertEquals(3000L, tfFurnace.estimatedReadyTick);
        assertEquals(3000L, FurnaceManager.computeNextPollTick(1000L, List.of(tfBlast, tfFurnace)));

        // 3. Portable workstation reclamation guard:
        //    - refuses to break furnace holding uncollected items
        //    - refuses to break workstation when inventory has 0 free slots
        //    - allows breaking empty furnace or crafting table when inventory has >= 1 free slot
        WorkstationSession.PlacedWorkstation placedFurnace =
                new WorkstationSession.PlacedWorkstation(furnacePos, WorkstationKind.FURNACE, Items.FURNACE);
        WorkstationSession.PlacedWorkstation placedTable =
                new WorkstationSession.PlacedWorkstation(new BlockPos(8, 64, 8), WorkstationKind.CRAFTING_TABLE, Items.CRAFTING_TABLE);

        List<ItemStack> invWithSpace = emptyInv();
        List<ItemStack> fullInv = new ArrayList<>(Collections.nCopies(36, new ItemStack(Items.STONE, 64)));

        assertFalse("Must refuse to reclaim furnace still holding items",
                WorkstationSession.canReclaimWorkstation(placedFurnace, Set.of(furnacePos), invWithSpace));
        assertTrue("May reclaim empty furnace when inventory has free slot",
                WorkstationSession.canReclaimWorkstation(placedFurnace, Collections.emptySet(), invWithSpace));
        assertFalse("Must refuse to reclaim crafting table when inventory has 0 free slots",
                WorkstationSession.canReclaimWorkstation(placedTable, Collections.emptySet(), fullInv));
        assertTrue("May reclaim crafting table when inventory has free slot",
                WorkstationSession.canReclaimWorkstation(placedTable, Set.of(furnacePos), invWithSpace));
    }

    @Test
    public void charcoalSmeltFromLogsConvertsMinimalLogsToPlanksAndNeverQuickMovesFuelSlot() {
        // 1. Vanilla AbstractFurnaceMenu.quickMoveStack routes dual input+fuel items (e.g. oak_log)
        //    to INGREDIENT_SLOT (0), never FUEL_SLOT (1), so QUICK_MOVE must be forbidden for FUEL_SLOT.
        assertFalse("FUEL_SLOT must never use QUICK_MOVE (dual input+fuel logs would land in slot 0!)",
                FurnaceManager.canUseQuickMoveForSlot(FurnaceManager.FUEL_SLOT));
        assertTrue("INGREDIENT_SLOT may use QUICK_MOVE for full matching stacks",
                FurnaceManager.canUseQuickMoveForSlot(FurnaceManager.INGREDIENT_SLOT));

        // 2. Smelting 6x charcoal with 10 oak_log and 0 planks/coal must convert 1 oak_log -> 4 oak_planks
        //    (1200 ticks) rather than wastefully burning 4 raw oak_log (1200 ticks).
        RecipePlanner planner = new RecipePlanner(catalog);
        RecipePlanner.PlanContext ctx = RecipePlanner.PlanContext.builder()
                .addInventory(Items.OAK_LOG, 10)
                .addInventory(Items.FURNACE, 1)
                .allowPlaceWorkstations(true)
                .allowGather(false)
                .build();
        RecipePlanner.PlanResult res = planner.planSmelt(Items.CHARCOAL, 6, ctx);
        assertTrue("Smelting 6x charcoal from 10 oak_log should succeed: " + res.missing(), res.isSuccess());
        CraftPlan plan = res.plan();
        assertEquals("Fuel plan should burn 4 oak_planks instead of 4 raw oak_log",
                Integer.valueOf(4), plan.fuelPlan().get(Items.OAK_PLANKS));
        assertNull("Fuel plan must not burn raw oak_log when planks conversion succeeds",
                plan.fuelPlan().get(Items.OAK_LOG));
        assertTrue("Plan should prepend 1x oak_planks 2x2 craft before smelting charcoal",
                plan.steps().size() >= 2
                        && plan.steps().get(0).type() == CraftStep.Type.CRAFT_2X2
                        && plan.steps().get(0).recipe().output() == Items.OAK_PLANKS
                        && plan.steps().get(0).batches() == 1
                        && plan.steps().get(1).type() == CraftStep.Type.SMELT
                        && plan.steps().get(1).recipe().output() == Items.CHARCOAL);
    }

    private static List<ItemStack> emptyInv() {
        return new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
    }
}
