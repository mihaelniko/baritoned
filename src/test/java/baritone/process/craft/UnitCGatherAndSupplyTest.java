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
import baritone.process.supply.SupplyPlanner;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemContainerContents;
import net.minecraft.world.level.block.Blocks;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.*;

import static org.junit.Assert.*;

/**
 * Unit tests for Sub-Project 6 Unit C: {@link GatherSourceRegistry}, {@link GatherPhase} gating,
 * pickaxe tool-tier bootstrapping, and {@link SupplyPlanner}/{@link SupplyHandoff} storage preference.
 */
public class UnitCGatherAndSupplyTest {

    private static RecipePlanner planner;

    @BeforeClass
    public static void bootstrap() {
        TestBootstrap.init();
        planner = new RecipePlanner(RecipeCatalog.getInstance());
    }

    @Test
    public void craftAutoGatherFalseFailsFastWhileTrueEmitsGatherStepsFromRegistry() {
        // Effective gather flag precedence: override > setting
        assertFalse(GatherPhase.isEffectiveGatherEnabled(null, false));
        assertTrue(GatherPhase.isEffectiveGatherEnabled(null, true));
        assertTrue(GatherPhase.isEffectiveGatherEnabled(true, false));
        assertFalse(GatherPhase.isEffectiveGatherEnabled(false, true));

        // Registry sanity check across key categories (logs, cobble, ores, gems, bulk)
        assertTrue(GatherSourceRegistry.lookupSource(Items.OAK_LOG).isPresent());
        assertEquals(ToolTier.NONE, GatherSourceRegistry.lookupSource(Items.OAK_LOG).get().minPickaxeTier());
        assertTrue(GatherSourceRegistry.lookupSource(Items.POPLAR_LOG).isPresent());
        assertEquals(ToolTier.WOOD, GatherSourceRegistry.lookupSource(Items.COBBLESTONE).get().minPickaxeTier());
        assertEquals(ToolTier.STONE, GatherSourceRegistry.lookupSource(Items.RAW_IRON).get().minPickaxeTier());
        assertTrue(GatherSourceRegistry.lookupSource(Items.RAW_IRON).get().preferVeinClustering());
        assertEquals(ToolTier.IRON, GatherSourceRegistry.lookupSource(Items.DIAMOND).get().minPickaxeTier());
        assertEquals(ToolTier.DIAMOND, GatherSourceRegistry.lookupSource(Items.OBSIDIAN).get().minPickaxeTier());
        assertTrue(GatherSourceRegistry.lookupSource(Items.CLAY_BALL).get().sourceBlocks().contains(Blocks.CLAY));

        // With allowGather = false and empty inventory -> fails fast with MissingMaterialsReport
        RecipePlanner.PlanContext noGatherCtx = RecipePlanner.PlanContext.builder()
                .allowGather(false)
                .allowPlaceWorkstations(true)
                .build();
        RecipePlanner.PlanResult failRes = planner.plan(Items.CRAFTING_TABLE, 1, noGatherCtx);
        assertFalse("Must fail fast when craftAutoGather = false", failRes.isSuccess());
        assertNotNull(failRes.missing());

        // With allowGather = true and empty inventory -> emits GATHER(log) -> oak_planks -> crafting_table
        RecipePlanner.PlanContext gatherCtx = RecipePlanner.PlanContext.builder()
                .allowGather(true)
                .allowPlaceWorkstations(true)
                .build();
        RecipePlanner.PlanResult okRes = planner.plan(Items.CRAFTING_TABLE, 1, gatherCtx);
        assertTrue("Must succeed when craftAutoGather = true: " + okRes.missing(), okRes.isSuccess());
        assertTrue("Expected at least one GATHER step", okRes.plan().hasGatherSteps());
        assertEquals(CraftStep.Type.GATHER, okRes.plan().steps().get(0).type());
    }

    @Test
    public void toolTierBootstrappingCraftsWoodenAndStonePickaxesBeforeGatheringRawIron() {
        // Gathering raw_iron with bare hands (ToolTier.NONE) must bootstrap wooden_pickaxe -> cobblestone -> stone_pickaxe first!
        RecipePlanner.PlanContext bareHandsCtx = RecipePlanner.PlanContext.builder()
                .allowGather(true)
                .allowPlaceWorkstations(true)
                .bestAvailablePickaxeTier(ToolTier.NONE)
                .build();

        RecipePlanner.PlanResult res = planner.plan(Items.RAW_IRON, 3, bareHandsCtx);
        assertTrue("Expected bare-hands raw_iron gather plan with tool bootstrapping to succeed: " + res.missing(),
                res.isSuccess());

        List<CraftStep> steps = res.plan().steps();
        int woodPickIdx = -1;
        int gatherCobbleIdx = -1;
        int stonePickIdx = -1;
        int gatherIronIdx = -1;

        for (int i = 0; i < steps.size(); i++) {
            CraftStep s = steps.get(i);
            if (s.recipe() != null && s.recipe().output() == Items.WOODEN_PICKAXE && woodPickIdx < 0) {
                woodPickIdx = i;
            }
            if (s.type() == CraftStep.Type.GATHER && s.gatherTargetItem() == Items.COBBLESTONE && gatherCobbleIdx < 0) {
                gatherCobbleIdx = i;
            }
            if (s.recipe() != null && s.recipe().output() == Items.STONE_PICKAXE && stonePickIdx < 0) {
                stonePickIdx = i;
            }
            if (s.type() == CraftStep.Type.GATHER && s.gatherTargetItem() == Items.RAW_IRON && gatherIronIdx < 0) {
                gatherIronIdx = i;
            }
        }

        assertTrue("Must craft wooden_pickaxe first: " + steps, woodPickIdx >= 0);
        assertTrue("Must gather cobblestone after wooden_pickaxe: " + steps, gatherCobbleIdx > woodPickIdx);
        assertTrue("Must craft stone_pickaxe after cobblestone: " + steps, stonePickIdx > gatherCobbleIdx);
        assertTrue("Must gather raw_iron only after stone_pickaxe: " + steps, gatherIronIdx > stonePickIdx);
    }

    @Test
    public void supplyPlannerStorageStockIsPreferredOverGatherWithLeadingRestockStep() {
        // Place 3 iron ingots inside a carried shulker box and 8 sticks inside a known nearby chest
        ItemStack shulker = new ItemStack(Items.SHULKER_BOX);
        shulker.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(List.of(
                new ItemStack(Items.IRON_INGOT, 3)
        )));
        List<ItemStack> inv = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        inv.set(0, shulker);

        SupplyPlanner supplyPlanner = new SupplyPlanner();
        BlockPos nearbyChest = new BlockPos(10, 64, 10);
        BlockPos farChest = new BlockPos(500, 64, 500);
        supplyPlanner.recordContainerContents(nearbyChest, List.of(new ItemStack(Items.STICK, 8)));
        supplyPlanner.recordContainerContents(farChest, List.of(new ItemStack(Items.DIAMOND, 16)));

        Map<Item, Integer> storageStock = supplyPlanner.aggregateAvailableStock(
                inv, new BlockPos(0, 64, 0), 32.0, true);
        assertEquals(Integer.valueOf(3), storageStock.get(Items.IRON_INGOT));
        assertEquals(Integer.valueOf(8), storageStock.get(Items.STICK));
        assertFalse("Chest outside search radius must not be included", storageStock.containsKey(Items.DIAMOND));

        // Even with allowGather = true, storage stock must be chosen over gathering!
        RecipePlanner.PlanContext ctx = RecipePlanner.PlanContext.builder()
                .storage(storageStock)
                .allowStorage(true)
                .allowGather(true)
                .addNearbyWorkstation(WorkstationKind.CRAFTING_TABLE)
                .build();

        RecipePlanner.PlanResult res = planner.plan(Items.IRON_PICKAXE, 1, ctx);
        assertTrue("Expected iron_pickaxe plan using storage restock to succeed: " + res.missing(), res.isSuccess());
        CraftPlan plan = res.plan();
        assertTrue("Plan must emit leading RESTOCK step", plan.hasRestockSteps());
        assertFalse("Plan must prefer storage over GATHER", plan.hasGatherSteps());
        assertEquals(CraftStep.Type.RESTOCK, plan.steps().get(0).type());
        assertEquals(Integer.valueOf(3), plan.steps().get(0).restockItems().get(Items.IRON_INGOT));
        assertEquals(Integer.valueOf(2), plan.steps().get(0).restockItems().get(Items.STICK));

        // Verify SupplyHandoff satisfaction check
        Map<Item, Integer> req = plan.steps().get(0).restockItems();
        assertTrue(SupplyHandoff.isRestockSatisfied(
                Map.of(Items.IRON_INGOT, 0, Items.STICK, 1),
                Map.of(Items.IRON_INGOT, 3, Items.STICK, 3),
                req
        ));
        assertFalse(SupplyHandoff.isRestockSatisfied(
                Map.of(Items.IRON_INGOT, 0, Items.STICK, 1),
                Map.of(Items.IRON_INGOT, 2, Items.STICK, 3),
                req
        ));
    }
}
