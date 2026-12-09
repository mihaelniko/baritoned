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
import net.minecraft.core.component.DataComponents;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.*;

import static org.junit.Assert.*;

/**
 * Unit tests for Sub-Project 6 Unit A: Hybrid MC 26.3 {@link RecipeCatalog},
 * {@link FuelCatalog}, and recursive {@link RecipePlanner}.
 */
public class UnitARecipeCatalogAndPlannerTest {

    private static RecipeCatalog catalog;
    private static RecipePlanner planner;

    @BeforeClass
    public static void bootstrap() {
        TestBootstrap.init();
        catalog = RecipeCatalog.getInstance();
        planner = new RecipePlanner(catalog);
    }

    @Test
    public void catalogLoadsAllBundledRecipesAndFlattensNestedItemTags() {
        assertTrue("Expected >= 1600 bundled vanilla recipes, got " + catalog.allRecipes().size(),
                catalog.allRecipes().size() >= 1600);

        EnumMap<RecipeKind, Integer> counts = new EnumMap<>(RecipeKind.class);
        for (RecipeEntry r : catalog.allRecipes()) {
            counts.merge(r.kind(), 1, Integer::sum);
        }
        assertTrue("Missing CRAFT_2X2 recipes", counts.getOrDefault(RecipeKind.CRAFT_2X2, 0) > 100);
        assertTrue("Missing CRAFT_3X3 recipes", counts.getOrDefault(RecipeKind.CRAFT_3X3, 0) > 500);
        assertTrue("Missing STONECUT recipes", counts.getOrDefault(RecipeKind.STONECUT, 0) >= 300);
        assertTrue("Missing SMELT recipes", counts.getOrDefault(RecipeKind.SMELT, 0) >= 60);
        assertTrue("Missing BLAST recipes", counts.getOrDefault(RecipeKind.BLAST, 0) >= 20);
        assertTrue("Missing SMOKE recipes", counts.getOrDefault(RecipeKind.SMOKE, 0) >= 8);

        // Verify blasting/smoking effective 2x cook time (100 ticks vs 200 smelting)
        RecipeEntry blastIron = catalog.recipesForOutput(Items.IRON_INGOT).stream()
                .filter(r -> r.kind() == RecipeKind.BLAST)
                .findFirst()
                .orElseThrow();
        assertEquals(100, blastIron.cookTimeTicks());
        RecipeEntry smeltIron = catalog.recipesForOutput(Items.IRON_INGOT).stream()
                .filter(r -> r.kind() == RecipeKind.SMELT)
                .findFirst()
                .orElseThrow();
        assertEquals(200, smeltIron.cookTimeTicks());

        // Verify nested tag flattening (#minecraft:planks, #minecraft:logs, #minecraft:iron_tool_materials)
        Set<Item> planks = catalog.resolveItemTag(Identifier.parse("minecraft:planks"));
        assertTrue(planks.contains(Items.OAK_PLANKS));
        assertTrue(planks.contains(Items.PALE_OAK_PLANKS));
        assertTrue(planks.contains(Items.POPLAR_PLANKS));

        Set<Item> logs = catalog.resolveItemTag(Identifier.parse("minecraft:logs"));
        assertTrue("Expected nested #minecraft:logs -> #minecraft:logs_that_burn -> #minecraft:oak_logs",
                logs.contains(Items.OAK_LOG));
        assertTrue(logs.contains(Items.CRIMSON_STEM));
        assertTrue(logs.contains(Items.WARPED_STEM));

        Set<Item> ironToolMats = catalog.resolveItemTag(Identifier.parse("minecraft:iron_tool_materials"));
        assertTrue(ironToolMats.contains(Items.IRON_INGOT));

        // Verify tag cycle guard does not hang or overflow
        Map<Identifier, List<String>> cyclic = new HashMap<>();
        Identifier tagA = Identifier.parse("test:cycle_a");
        Identifier tagB = Identifier.parse("test:cycle_b");
        cyclic.put(tagA, List.of("#test:cycle_b", "minecraft:stick"));
        cyclic.put(tagB, List.of("#test:cycle_a", "minecraft:coal"));
        Map<Identifier, Set<Item>> flat = RecipeCatalog.flattenItemTags(cyclic);
        assertTrue(flat.get(tagA).contains(Items.STICK));
        assertTrue(flat.get(tagA).contains(Items.COAL));
    }

    @Test
    public void recursiveMultiStepPlansForWoodenAndIronPickaxes() {
        // 1. oak_log -> oak_planks -> crafting_table + stick -> wooden_pickaxe (3 logs = 12 planks: 4 table + 2 sticks + 3 head)
        RecipePlanner.PlanContext woodCtx = RecipePlanner.PlanContext.builder()
                .addInventory(Items.OAK_LOG, 3)
                .allowPlaceWorkstations(true)
                .build();
        RecipePlanner.PlanResult woodRes = planner.plan(Items.WOODEN_PICKAXE, 1, woodCtx);
        assertTrue("Expected wooden_pickaxe plan to succeed: " + woodRes.missing(), woodRes.isSuccess());
        CraftPlan woodPlan = woodRes.plan();
        assertTrue("Should craft crafting_table before 3x3 wooden_pickaxe",
                woodPlan.steps().stream().anyMatch(s -> s.recipe() != null && s.recipe().output() == Items.CRAFTING_TABLE));
        assertTrue("Should craft sticks",
                woodPlan.steps().stream().anyMatch(s -> s.recipe() != null && s.recipe().output() == Items.STICK));
        assertEquals(Items.WOODEN_PICKAXE, woodPlan.steps().get(woodPlan.steps().size() - 1).recipe().output());

        // 2. oak_log + raw_iron + coal + cobblestone -> crafting_table + furnace + iron_ingot + stick -> iron_pickaxe
        RecipePlanner.PlanContext ironCtx = RecipePlanner.PlanContext.builder()
                .addInventory(Items.OAK_LOG, 2)
                .addInventory(Items.RAW_IRON, 3)
                .addInventory(Items.COAL, 1)
                .addInventory(Items.COBBLESTONE, 8)
                .allowPlaceWorkstations(true)
                .build();
        RecipePlanner.PlanResult ironRes = planner.plan(Items.IRON_PICKAXE, 1, ironCtx);
        assertTrue("Expected iron_pickaxe plan to succeed: " + ironRes.missing(), ironRes.isSuccess());
        CraftPlan ironPlan = ironRes.plan();
        assertTrue("Should craft crafting_table",
                ironPlan.steps().stream().anyMatch(s -> s.recipe() != null && s.recipe().output() == Items.CRAFTING_TABLE));
        assertTrue("Should craft furnace",
                ironPlan.steps().stream().anyMatch(s -> s.recipe() != null && s.recipe().output() == Items.FURNACE));
        assertTrue("Should smelt iron_ingot",
                ironPlan.steps().stream().anyMatch(s -> s.type() == CraftStep.Type.SMELT && s.recipe().output() == Items.IRON_INGOT));
        long allocatedFuelTicks = ironPlan.fuelPlan().entrySet().stream()
                .mapToLong(e -> (long) e.getValue() * FuelCatalog.burnTicks(e.getKey()))
                .sum();
        assertTrue("Expected >= 600 fuel ticks for smelting 3 raw_iron, got " + allocatedFuelTicks,
                allocatedFuelTicks >= 600L);
        assertEquals(Items.IRON_PICKAXE, ironPlan.steps().get(ironPlan.steps().size() - 1).recipe().output());
    }

    @Test
    public void excessByproductReuseAvoidsDoubleCountingLogs() {
        // 1 oak_log -> 4 oak_planks covers BOTH 2 planks (for 4 sticks) AND 2 planks (for wooden_sword blade)!
        RecipePlanner.PlanContext swordCtx = RecipePlanner.PlanContext.builder()
                .addInventory(Items.OAK_LOG, 1)
                .addNearbyWorkstation(WorkstationKind.CRAFTING_TABLE)
                .build();
        RecipePlanner.PlanResult swordRes = planner.plan(Items.WOODEN_SWORD, 1, swordCtx);
        assertTrue("1 oak_log (4 planks) must suffice for wooden_sword (2 planks + 1 stick): " + swordRes.missing(),
                swordRes.isSuccess());

        // Similarly, 2 oak_logs (8 planks) with nearby table covers wooden_pickaxe (3 planks + 2 sticks = 5 planks)
        RecipePlanner.PlanContext pickCtx = RecipePlanner.PlanContext.builder()
                .addInventory(Items.OAK_LOG, 2)
                .addNearbyWorkstation(WorkstationKind.CRAFTING_TABLE)
                .build();
        RecipePlanner.PlanResult pickRes = planner.plan(Items.WOODEN_PICKAXE, 1, pickCtx);
        assertTrue("2 oak_logs must suffice for wooden_pickaxe: " + pickRes.missing(), pickRes.isSuccess());
        int totalPlankBatches = pickRes.plan().steps().stream()
                .filter(s -> s.recipe() != null && s.recipe().output() == Items.OAK_PLANKS)
                .mapToInt(CraftStep::batches)
                .sum();
        assertEquals("Should convert at most 2 logs (not 3)", 2, totalPlankBatches);
    }

    @Test
    public void cycleGuardTerminatesCleanlyOnBlockIngotNuggetAndWheatHayCycles() {
        RecipePlanner.PlanContext empty = RecipePlanner.PlanContext.builder()
                .addNearbyWorkstation(WorkstationKind.CRAFTING_TABLE)
                .addNearbyWorkstation(WorkstationKind.FURNACE)
                .allowGather(false)
                .build();

        RecipePlanner.PlanResult ironRes = planner.plan(Items.IRON_INGOT, 3, empty);
        assertFalse(ironRes.isSuccess());
        assertNotNull(ironRes.missing());

        RecipePlanner.PlanResult wheatRes = planner.plan(Items.WHEAT, 5, empty);
        assertFalse(wheatRes.isSuccess());
        assertNotNull(wheatRes.missing());

        // When owning 1 iron_block, decompression DOES succeed cleanly without cycling back
        RecipePlanner.PlanContext hasBlock = RecipePlanner.PlanContext.builder()
                .addInventory(Items.IRON_BLOCK, 1)
                .build();
        RecipePlanner.PlanResult fromBlock = planner.plan(Items.IRON_INGOT, 5, hasBlock);
        assertTrue(fromBlock.isSuccess());
        assertEquals(RecipeKind.CRAFT_2X2, fromBlock.plan().steps().get(0).recipe().kind());
    }

    @Test
    public void prefersStonecutterBlastFurnaceAndSmokerAndReportsMissingMaterials() {
        // 1. Stonecutter preference: 4 stone -> 4 stone_stairs (1:1) beats 3x3 crafting (6:4)
        RecipePlanner.PlanContext scCtx = RecipePlanner.PlanContext.builder()
                .addInventory(Items.STONE, 6)
                .addNearbyWorkstation(WorkstationKind.CRAFTING_TABLE)
                .addNearbyWorkstation(WorkstationKind.STONECUTTER)
                .build();
        RecipePlanner.PlanResult scRes = planner.plan(Items.STONE_STAIRS, 4, scCtx);
        assertTrue(scRes.isSuccess());
        assertEquals(CraftStep.Type.STONECUT, scRes.plan().steps().get(0).type());

        // 2. Blast Furnace preference over regular Furnace for raw_iron
        RecipePlanner.PlanContext blastCtx = RecipePlanner.PlanContext.builder()
                .addInventory(Items.RAW_IRON, 4)
                .addInventory(Items.COAL, 1)
                .addNearbyWorkstation(WorkstationKind.FURNACE)
                .addNearbyWorkstation(WorkstationKind.BLAST_FURNACE)
                .build();
        RecipePlanner.PlanResult blastRes = planner.plan(Items.IRON_INGOT, 4, blastCtx);
        assertTrue(blastRes.isSuccess());
        assertEquals(RecipeKind.BLAST, blastRes.plan().steps().get(0).recipe().kind());

        // 3. Smoker preference over regular Furnace for food
        RecipePlanner.PlanContext smokeCtx = RecipePlanner.PlanContext.builder()
                .addInventory(Items.BEEF, 4)
                .addInventory(Items.COAL, 1)
                .addNearbyWorkstation(WorkstationKind.FURNACE)
                .addNearbyWorkstation(WorkstationKind.SMOKER)
                .build();
        RecipePlanner.PlanResult smokeRes = planner.plan(Items.COOKED_BEEF, 4, smokeCtx);
        assertTrue(smokeRes.isSuccess());
        assertEquals(RecipeKind.SMOKE, smokeRes.plan().steps().get(0).recipe().kind());

        // 4. Accurate MissingMaterialsReport when stock is short and allowGather = false
        RecipePlanner.PlanContext shortCtx = RecipePlanner.PlanContext.builder()
                .addInventory(Items.STICK, 2)
                .addNearbyWorkstation(WorkstationKind.CRAFTING_TABLE)
                .allowGather(false)
                .build();
        RecipePlanner.PlanResult shortRes = planner.plan(Items.IRON_PICKAXE, 1, shortCtx);
        assertFalse(shortRes.isSuccess());
        MissingMaterialsReport report = shortRes.missing();
        assertNotNull(report);
        assertTrue("Report should identify missing iron_ingot or raw_iron: " + report.formatHumanReadable(true),
                report.missingItems().containsKey(Items.IRON_INGOT) || report.missingItems().containsKey(Items.RAW_IRON));
        assertTrue(report.formatHumanReadable(true).contains("--gather"));
    }

    @Test
    public void fuelCatalogDetectsCookingFuelExcludesProtectedAndMinimizesWaste() {
        // MC 26.3 DataComponents.COOKING_FUEL detection
        assertTrue(new ItemStack(Items.COAL).has(DataComponents.COOKING_FUEL));
        assertTrue(FuelCatalog.isFuel(new ItemStack(Items.COAL)));
        assertTrue(FuelCatalog.isFuel(new ItemStack(Items.OAK_PLANKS)));
        assertTrue(FuelCatalog.isFuel(new ItemStack(Items.LAVA_BUCKET)));
        assertFalse(FuelCatalog.isFuel(new ItemStack(Items.COBBLESTONE)));
        assertFalse(FuelCatalog.isFuel(new ItemStack(Items.IRON_INGOT)));

        // Protected items must NEVER be auto-selected as fuel
        Map<Item, Integer> protectedOnly = new LinkedHashMap<>();
        protectedOnly.put(Items.SHULKER_BOX, 2);
        protectedOnly.put(Items.WOODEN_PICKAXE, 3);
        protectedOnly.put(Items.CRAFTING_TABLE, 4);
        protectedOnly.put(Items.CHEST, 4);
        protectedOnly.put(Items.BARREL, 4);
        protectedOnly.put(Items.JUKEBOX, 2);
        protectedOnly.put(Items.BOOKSHELF, 4);
        protectedOnly.put(Items.NOTE_BLOCK, 4);
        assertTrue("Protected items must never be selected automatically as fuel",
                FuelCatalog.selectMinimalFuel(protectedOnly, 1).isEmpty());

        // Minimal waste: 8 items -> 1 coal (1600 ticks), NOT 1 coal_block (16000 ticks)
        Map<Item, Integer> stock1 = new LinkedHashMap<>();
        stock1.put(Items.COAL, 10);
        stock1.put(Items.COAL_BLOCK, 2);
        Map<Item, Integer> picked8 = FuelCatalog.selectMinimalFuel(stock1, 8);
        assertEquals(Map.of(Items.COAL, 1), picked8);

        // Minimal waste: 9 items (1800 ticks) -> 1 coal (1600) + 2 sticks (200) = 1800 exact (0 waste)
        Map<Item, Integer> stock2 = new LinkedHashMap<>();
        stock2.put(Items.COAL, 10);
        stock2.put(Items.STICK, 4);
        stock2.put(Items.OAK_PLANKS, 4);
        Map<Item, Integer> picked9 = FuelCatalog.selectMinimalFuel(stock2, 9);
        long picked9Ticks = picked9.entrySet().stream()
                .mapToLong(e -> (long) e.getValue() * FuelCatalog.burnTicks(e.getKey()))
                .sum();
        assertEquals(1800L, picked9Ticks);
        assertEquals(Integer.valueOf(1), picked9.get(Items.COAL));
        assertEquals(Integer.valueOf(2), picked9.get(Items.STICK));

        // Non-smelting recipe branch wins when smelting has no fuel
        RecipePlanner.PlanContext noFuelCtx = RecipePlanner.PlanContext.builder()
                .addInventory(Items.RAW_IRON, 3)
                .addInventory(Items.IRON_NUGGET, 27)
                .addNearbyWorkstation(WorkstationKind.CRAFTING_TABLE)
                .addNearbyWorkstation(WorkstationKind.FURNACE)
                .build();
        RecipePlanner.PlanResult res = planner.plan(Items.IRON_INGOT, 3, noFuelCtx);
        assertTrue("Should fall back to crafting iron_ingot from nuggets when fuel is absent", res.isSuccess());
        assertEquals(CraftStep.Type.CRAFT_3X3, res.plan().steps().get(0).type());
    }
}
