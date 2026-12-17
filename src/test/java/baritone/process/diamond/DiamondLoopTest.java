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

package baritone.process.diamond;

import baritone.Baritone;
import baritone.TestBootstrap;
import baritone.api.Settings;
import baritone.api.utils.Rotation;
import baritone.behavior.LookBehavior;
import baritone.behavior.SlewRateController;
import baritone.command.defaults.HumanCommand;
import baritone.pathing.calc.InMemoryTestWorld;
import baritone.process.craft.RecipeCatalog;
import baritone.process.craft.RecipePlanner;
import baritone.process.craft.ToolTier;
import baritone.process.craft.WorkstationKind;
import baritone.process.diamond.DiamondLoopPlanner.ActionType;
import baritone.process.diamond.DiamondLoopPlanner.Config;
import baritone.process.diamond.DiamondLoopPlanner.Directive;
import baritone.process.diamond.DiamondLoopPlanner.WorldContext;
import baritone.process.explorer.VisibleVeinMiner;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.*;

import static org.junit.Assert.*;

/**
 * Comprehensive headless tests for the self-sustained {@code #human}-mode continuous diamond loop
 * ({@code #diamondloop}): full progression from empty hands, hours-long underground self-sustainment,
 * non-oak/deepslate crafting, junk cleanup, zero-x-ray resource/ore vision, hazard avoidance,
 * and bounded human camera movement.
 */
public class DiamondLoopTest {

    @BeforeClass
    public static void bootstrap() {
        TestBootstrap.init();
    }

    private static List<ItemStack> invOf(ItemStack... stacks) {
        List<ItemStack> inv = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        for (int i = 0; i < stacks.length && i < 36; i++) {
            inv.set(i, stacks[i]);
        }
        return inv;
    }

    @Test
    public void fullProgressionFromEmptyHandsToContinuousDiamondMining() {
        Config cfg = Config.defaults();
        WorldContext surface = WorldContext.of(68, true);
        Map<EquipmentSlot, ItemStack> noArmor = Collections.emptyMap();

        // 1. Completely empty inventory -> gather wood
        Directive d = DiamondLoopPlanner.decide(SurvivalInventorySnapshot.from(invOf(), ItemStack.EMPTY, noArmor), surface, cfg);
        assertEquals(ActionType.GATHER_WOOD, d.action());

        // 2. Gathered 3 spruce logs -> craft crafting table
        d = DiamondLoopPlanner.decide(SurvivalInventorySnapshot.from(invOf(new ItemStack(Items.SPRUCE_LOG, 3)), ItemStack.EMPTY, noArmor), surface, cfg);
        assertEquals(ActionType.CRAFT, d.action());
        assertEquals(Items.CRAFTING_TABLE, d.item());

        // 3. Have crafting table + 2 spruce logs -> craft wooden pickaxe
        d = DiamondLoopPlanner.decide(SurvivalInventorySnapshot.from(invOf(
                new ItemStack(Items.CRAFTING_TABLE, 1),
                new ItemStack(Items.SPRUCE_LOG, 2)
        ), ItemStack.EMPTY, noArmor), surface, cfg);
        assertEquals(ActionType.CRAFT, d.action());
        assertEquals(Items.WOODEN_PICKAXE, d.item());

        // 4. Have wooden pickaxe -> gather stone
        d = DiamondLoopPlanner.decide(SurvivalInventorySnapshot.from(invOf(
                new ItemStack(Items.CRAFTING_TABLE, 1),
                new ItemStack(Items.WOODEN_PICKAXE, 1),
                new ItemStack(Items.SPRUCE_LOG, 2)
        ), ItemStack.EMPTY, noArmor), surface, cfg);
        assertEquals(ActionType.GATHER_STONE, d.action());

        // 5. Have cobble -> craft stone pickaxe, then furnace, then stone sword, then stone axe
        d = DiamondLoopPlanner.decide(SurvivalInventorySnapshot.from(invOf(
                new ItemStack(Items.CRAFTING_TABLE, 1),
                new ItemStack(Items.WOODEN_PICKAXE, 1),
                new ItemStack(Items.SPRUCE_LOG, 2),
                new ItemStack(Items.COBBLESTONE, 14)
        ), ItemStack.EMPTY, noArmor), surface, cfg);
        assertEquals(ActionType.CRAFT, d.action());
        assertEquals(Items.STONE_PICKAXE, d.item());

        d = DiamondLoopPlanner.decide(SurvivalInventorySnapshot.from(invOf(
                new ItemStack(Items.CRAFTING_TABLE, 1),
                new ItemStack(Items.STONE_PICKAXE, 1),
                new ItemStack(Items.SPRUCE_LOG, 2),
                new ItemStack(Items.COBBLESTONE, 21)
        ), ItemStack.EMPTY, noArmor), surface, cfg);
        assertEquals(ActionType.CRAFT, d.action());
        assertEquals(Items.FURNACE, d.item());

        d = DiamondLoopPlanner.decide(SurvivalInventorySnapshot.from(invOf(
                new ItemStack(Items.CRAFTING_TABLE, 1),
                new ItemStack(Items.FURNACE, 1),
                new ItemStack(Items.STONE_PICKAXE, 1),
                new ItemStack(Items.SPRUCE_LOG, 2),
                new ItemStack(Items.COBBLESTONE, 6)
        ), ItemStack.EMPTY, noArmor), surface, cfg);
        assertEquals(ActionType.CRAFT, d.action());
        assertEquals(Items.STONE_SWORD, d.item());

        // 6. Stock up surface wood reserve -> gather wood, then gather food, then cook meat
        d = DiamondLoopPlanner.decide(SurvivalInventorySnapshot.from(invOf(
                new ItemStack(Items.CRAFTING_TABLE, 1),
                new ItemStack(Items.FURNACE, 1),
                new ItemStack(Items.STONE_PICKAXE, 1),
                new ItemStack(Items.STONE_SWORD, 1),
                new ItemStack(Items.STONE_AXE, 1),
                new ItemStack(Items.BIRCH_LOG, 4)
        ), ItemStack.EMPTY, noArmor), surface, cfg);
        assertEquals(ActionType.GATHER_WOOD, d.action());

        d = DiamondLoopPlanner.decide(SurvivalInventorySnapshot.from(invOf(
                new ItemStack(Items.CRAFTING_TABLE, 1),
                new ItemStack(Items.FURNACE, 1),
                new ItemStack(Items.STONE_PICKAXE, 1),
                new ItemStack(Items.STONE_SWORD, 1),
                new ItemStack(Items.STONE_AXE, 1),
                new ItemStack(Items.BIRCH_LOG, 17)
        ), ItemStack.EMPTY, noArmor), surface, cfg);
        assertEquals(ActionType.GATHER_FOOD, d.action());

        // Raw beef collected -> smelt it into steak!
        d = DiamondLoopPlanner.decide(SurvivalInventorySnapshot.from(invOf(
                new ItemStack(Items.CRAFTING_TABLE, 1),
                new ItemStack(Items.FURNACE, 1),
                new ItemStack(Items.STONE_PICKAXE, 1),
                new ItemStack(Items.STONE_SWORD, 1),
                new ItemStack(Items.STONE_AXE, 1),
                new ItemStack(Items.BIRCH_LOG, 17),
                new ItemStack(Items.BEEF, 8)
        ), ItemStack.EMPTY, noArmor), surface, cfg);
        assertEquals(ActionType.SMELT, d.action());
        assertEquals(Items.BEEF, d.item());

        // 7. Cooked food ready, no torches or coal -> smelt burnable logs into charcoal!
        d = DiamondLoopPlanner.decide(SurvivalInventorySnapshot.from(invOf(
                new ItemStack(Items.CRAFTING_TABLE, 1),
                new ItemStack(Items.FURNACE, 1),
                new ItemStack(Items.STONE_PICKAXE, 1),
                new ItemStack(Items.STONE_SWORD, 1),
                new ItemStack(Items.STONE_AXE, 1),
                new ItemStack(Items.BIRCH_LOG, 17),
                new ItemStack(Items.COOKED_BEEF, 8)
        ), ItemStack.EMPTY, noArmor), surface, cfg);
        assertEquals(ActionType.SMELT, d.action());
        assertEquals(Items.CHARCOAL, d.item());

        // Charcoal ready -> craft torches!
        d = DiamondLoopPlanner.decide(SurvivalInventorySnapshot.from(invOf(
                new ItemStack(Items.CRAFTING_TABLE, 1),
                new ItemStack(Items.FURNACE, 1),
                new ItemStack(Items.STONE_PICKAXE, 1),
                new ItemStack(Items.STONE_SWORD, 1),
                new ItemStack(Items.STONE_AXE, 1),
                new ItemStack(Items.BIRCH_LOG, 14),
                new ItemStack(Items.COOKED_BEEF, 8),
                new ItemStack(Items.CHARCOAL, 6)
        ), ItemStack.EMPTY, noArmor), surface, cfg);
        assertEquals(ActionType.CRAFT, d.action());
        assertEquals(Items.TORCH, d.item());

        // 8. Fully supplied on surface but only stone pickaxe -> mine iron!
        d = DiamondLoopPlanner.decide(SurvivalInventorySnapshot.from(invOf(
                new ItemStack(Items.CRAFTING_TABLE, 1),
                new ItemStack(Items.FURNACE, 1),
                new ItemStack(Items.STONE_PICKAXE, 1),
                new ItemStack(Items.STONE_SWORD, 1),
                new ItemStack(Items.STONE_AXE, 1),
                new ItemStack(Items.BIRCH_LOG, 14),
                new ItemStack(Items.COOKED_BEEF, 8),
                new ItemStack(Items.TORCH, 24)
        ), ItemStack.EMPTY, noArmor), surface, cfg);
        assertEquals(ActionType.MINE_IRON, d.action());

        // 9. Found raw iron underground -> smelt iron -> craft iron pickaxe -> craft shield -> descend -> mine diamonds!
        WorldContext ironDepth = WorldContext.of(16, false);
        d = DiamondLoopPlanner.decide(SurvivalInventorySnapshot.from(invOf(
                new ItemStack(Items.CRAFTING_TABLE, 1),
                new ItemStack(Items.FURNACE, 1),
                new ItemStack(Items.STONE_PICKAXE, 1),
                new ItemStack(Items.STONE_SWORD, 1),
                new ItemStack(Items.BIRCH_LOG, 12),
                new ItemStack(Items.COOKED_BEEF, 8),
                new ItemStack(Items.TORCH, 24),
                new ItemStack(Items.RAW_IRON, 5)
        ), ItemStack.EMPTY, noArmor), ironDepth, cfg);
        assertEquals(ActionType.SMELT, d.action());
        assertEquals(Items.RAW_IRON, d.item());

        d = DiamondLoopPlanner.decide(SurvivalInventorySnapshot.from(invOf(
                new ItemStack(Items.CRAFTING_TABLE, 1),
                new ItemStack(Items.FURNACE, 1),
                new ItemStack(Items.STONE_PICKAXE, 1),
                new ItemStack(Items.STONE_SWORD, 1),
                new ItemStack(Items.BIRCH_LOG, 12),
                new ItemStack(Items.COOKED_BEEF, 8),
                new ItemStack(Items.TORCH, 24),
                new ItemStack(Items.IRON_INGOT, 5)
        ), ItemStack.EMPTY, noArmor), ironDepth, cfg);
        assertEquals(ActionType.CRAFT, d.action());
        assertEquals(Items.IRON_PICKAXE, d.item());

        d = DiamondLoopPlanner.decide(SurvivalInventorySnapshot.from(invOf(
                new ItemStack(Items.CRAFTING_TABLE, 1),
                new ItemStack(Items.FURNACE, 1),
                new ItemStack(Items.IRON_PICKAXE, 1),
                new ItemStack(Items.STONE_SWORD, 1),
                new ItemStack(Items.BIRCH_LOG, 12),
                new ItemStack(Items.COOKED_BEEF, 8),
                new ItemStack(Items.TORCH, 24),
                new ItemStack(Items.IRON_INGOT, 2)
        ), ItemStack.EMPTY, noArmor), ironDepth, cfg);
        assertEquals(ActionType.CRAFT, d.action());
        assertEquals(Items.SHIELD, d.item());

        d = DiamondLoopPlanner.decide(SurvivalInventorySnapshot.from(invOf(
                new ItemStack(Items.CRAFTING_TABLE, 1),
                new ItemStack(Items.FURNACE, 1),
                new ItemStack(Items.IRON_PICKAXE, 1),
                new ItemStack(Items.STONE_SWORD, 1),
                new ItemStack(Items.BIRCH_LOG, 12),
                new ItemStack(Items.COOKED_BEEF, 8),
                new ItemStack(Items.TORCH, 24)
        ), new ItemStack(Items.SHIELD, 1), noArmor), ironDepth, cfg);
        assertEquals(ActionType.DESCEND_TO_DIAMOND, d.action());

        WorldContext diamondDepth = WorldContext.of(-54, false);
        d = DiamondLoopPlanner.decide(SurvivalInventorySnapshot.from(invOf(
                new ItemStack(Items.CRAFTING_TABLE, 1),
                new ItemStack(Items.FURNACE, 1),
                new ItemStack(Items.IRON_PICKAXE, 1),
                new ItemStack(Items.STONE_SWORD, 1),
                new ItemStack(Items.BIRCH_LOG, 12),
                new ItemStack(Items.COOKED_BEEF, 8),
                new ItemStack(Items.TORCH, 24)
        ), new ItemStack(Items.SHIELD, 1), noArmor), diamondDepth, cfg);
        assertEquals(ActionType.MINE_DIAMONDS, d.action());
    }

    @Test
    public void selfSustainmentUndergroundTriggersDiamondUpgradeResupplyAndJunkDiscard() {
        Config cfg = Config.defaults();
        WorldContext deep = WorldContext.of(-54, false);
        Map<EquipmentSlot, ItemStack> noArmor = Collections.emptyMap();

        // 1. Reached 5 diamonds with iron pickaxe -> upgrade to Diamond Pickaxe!
        Directive d = DiamondLoopPlanner.decide(SurvivalInventorySnapshot.from(invOf(
                new ItemStack(Items.CRAFTING_TABLE, 1),
                new ItemStack(Items.FURNACE, 1),
                new ItemStack(Items.IRON_PICKAXE, 1),
                new ItemStack(Items.IRON_SWORD, 1),
                new ItemStack(Items.OAK_LOG, 10),
                new ItemStack(Items.COOKED_BEEF, 12),
                new ItemStack(Items.TORCH, 32),
                new ItemStack(Items.DIAMOND, 5)
        ), new ItemStack(Items.SHIELD, 1), noArmor), deep, cfg);
        assertEquals(ActionType.CRAFT, d.action());
        assertEquals(Items.DIAMOND_PICKAXE, d.item());

        // 1b. Worn iron pickaxe + low wood (3 planks) + 5 diamonds -> craft Diamond Pickaxe BEFORE climbing!
        ItemStack wornPickLowWood = new ItemStack(Items.IRON_PICKAXE, 1);
        wornPickLowWood.setDamageValue(wornPickLowWood.getMaxDamage() - 12);
        d = DiamondLoopPlanner.decide(SurvivalInventorySnapshot.from(invOf(
                new ItemStack(Items.CRAFTING_TABLE, 1),
                new ItemStack(Items.FURNACE, 1),
                wornPickLowWood,
                new ItemStack(Items.IRON_SWORD, 1),
                new ItemStack(Items.OAK_PLANKS, 3),
                new ItemStack(Items.COOKED_BEEF, 12),
                new ItemStack(Items.TORCH, 32),
                new ItemStack(Items.DIAMOND, 5)
        ), new ItemStack(Items.SHIELD, 1), noArmor), deep, cfg);
        assertEquals(ActionType.CRAFT, d.action());
        assertEquals(Items.DIAMOND_PICKAXE, d.item());

        // 1c. 6 charcoal + 8 raw_iron + low torches -> reserves 1 charcoal for iron smelting, crafts 20 torches
        d = DiamondLoopPlanner.decide(SurvivalInventorySnapshot.from(invOf(
                new ItemStack(Items.CRAFTING_TABLE, 1),
                new ItemStack(Items.FURNACE, 1),
                new ItemStack(Items.IRON_PICKAXE, 1),
                new ItemStack(Items.IRON_SWORD, 1),
                new ItemStack(Items.OAK_LOG, 4),
                new ItemStack(Items.COOKED_BEEF, 12),
                new ItemStack(Items.TORCH, 6),
                new ItemStack(Items.CHARCOAL, 6),
                new ItemStack(Items.RAW_IRON, 8)
        ), new ItemStack(Items.SHIELD, 1), noArmor), deep, cfg);
        assertEquals(ActionType.CRAFT, d.action());
        assertEquals(Items.TORCH, d.item());
        assertEquals(20, d.count());

        // 2. Out of food deep underground -> safely return to surface!
        d = DiamondLoopPlanner.decide(SurvivalInventorySnapshot.from(invOf(
                new ItemStack(Items.CRAFTING_TABLE, 1),
                new ItemStack(Items.FURNACE, 1),
                new ItemStack(Items.DIAMOND_PICKAXE, 1),
                new ItemStack(Items.IRON_SWORD, 1),
                new ItemStack(Items.OAK_LOG, 10),
                new ItemStack(Items.TORCH, 32)
        ), new ItemStack(Items.SHIELD, 1), noArmor), deep, cfg);
        assertEquals(ActionType.RETURN_TO_SURFACE, d.action());

        // 3. Out of wood deep underground -> safely return to surface!
        d = DiamondLoopPlanner.decide(SurvivalInventorySnapshot.from(invOf(
                new ItemStack(Items.CRAFTING_TABLE, 1),
                new ItemStack(Items.FURNACE, 1),
                new ItemStack(Items.DIAMOND_PICKAXE, 1),
                new ItemStack(Items.IRON_SWORD, 1),
                new ItemStack(Items.COOKED_BEEF, 12),
                new ItemStack(Items.TORCH, 32)
        ), new ItemStack(Items.SHIELD, 1), noArmor), deep, cfg);
        assertEquals(ActionType.RETURN_TO_SURFACE, d.action());

        // 4. Pickaxe worn down below threshold (remaining <= 20) & have iron ingots -> recraft iron pickaxe!
        ItemStack wornIronPick = new ItemStack(Items.IRON_PICKAXE, 1);
        wornIronPick.setDamageValue(wornIronPick.getMaxDamage() - 12);
        d = DiamondLoopPlanner.decide(SurvivalInventorySnapshot.from(invOf(
                new ItemStack(Items.CRAFTING_TABLE, 1),
                new ItemStack(Items.FURNACE, 1),
                wornIronPick,
                new ItemStack(Items.IRON_SWORD, 1),
                new ItemStack(Items.OAK_LOG, 10),
                new ItemStack(Items.COOKED_BEEF, 12),
                new ItemStack(Items.TORCH, 32),
                new ItemStack(Items.IRON_INGOT, 4)
        ), new ItemStack(Items.SHIELD, 1), noArmor), deep, cfg);
        assertEquals(ActionType.CRAFT, d.action());
        assertEquals(Items.IRON_PICKAXE, d.item());

        // 4b. Stone pickaxe worn to itemSaverThreshold (10 durability) underground with cobble+wood ->
        //     must recraft a fresh stone_pickaxe BEFORE itemSaver refuses to equip it!
        ItemStack wornStonePick = new ItemStack(Items.STONE_PICKAXE, 1);
        wornStonePick.setDamageValue(wornStonePick.getMaxDamage() - 10);
        d = DiamondLoopPlanner.decide(SurvivalInventorySnapshot.from(invOf(
                new ItemStack(Items.CRAFTING_TABLE, 1),
                new ItemStack(Items.FURNACE, 1),
                wornStonePick,
                new ItemStack(Items.STONE_SWORD, 1),
                new ItemStack(Items.OAK_LOG, 10),
                new ItemStack(Items.COBBLESTONE, 32),
                new ItemStack(Items.COOKED_BEEF, 12),
                new ItemStack(Items.TORCH, 24)
        ), ItemStack.EMPTY, noArmor), WorldContext.of(16, false), cfg);
        assertEquals(ActionType.CRAFT, d.action());
        assertEquals(Items.STONE_PICKAXE, d.item());

        // 5. Inventory clogged with cobbled deepslate / tuff / gravel -> DISCARD_JUNK while keeping essentials + 1 cobble stack!
        List<ItemStack> fullInv = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        fullInv.set(0, new ItemStack(Items.DIAMOND_PICKAXE, 1));
        fullInv.set(1, new ItemStack(Items.IRON_SWORD, 1));
        fullInv.set(2, new ItemStack(Items.COOKED_BEEF, 16));
        fullInv.set(3, new ItemStack(Items.TORCH, 40));
        fullInv.set(4, new ItemStack(Items.OAK_LOG, 16));
        fullInv.set(5, new ItemStack(Items.CRAFTING_TABLE, 1));
        fullInv.set(6, new ItemStack(Items.FURNACE, 1));
        fullInv.set(7, new ItemStack(Items.DIAMOND, 24));
        fullInv.set(8, new ItemStack(Items.COBBLESTONE, 64));
        for (int i = 9; i < 34; i++) {
            fullInv.set(i, new ItemStack(i % 2 == 0 ? Items.COBBLED_DEEPSLATE : Items.TUFF, 64));
        }
        SurvivalInventorySnapshot fullSnap = SurvivalInventorySnapshot.from(fullInv, new ItemStack(Items.SHIELD, 1), noArmor);
        assertEquals(2, fullSnap.freeSlots);
        assertEquals(ActionType.DISCARD_JUNK, DiamondLoopPlanner.decide(fullSnap, deep, cfg).action());

        List<Integer> discardSlots = InventoryJunkManager.selectDiscardSlots(fullInv, 64);
        assertFalse(discardSlots.isEmpty());
        for (int slot : discardSlots) {
            Item item = fullInv.get(slot).getItem();
            assertNotEquals("Must NEVER discard diamonds!", Items.DIAMOND, item);
            assertNotEquals("Must NEVER discard pickaxe!", Items.DIAMOND_PICKAXE, item);
            assertNotEquals("Must NEVER discard food!", Items.COOKED_BEEF, item);
            assertNotEquals("Must NEVER discard torches!", Items.TORCH, item);
            assertNotEquals("Must NEVER discard logs!", Items.OAK_LOG, item);
            assertNotEquals("Must NEVER discard crafting table!", Items.CRAFTING_TABLE, item);
            assertNotEquals("Must NEVER discard furnace!", Items.FURNACE, item);
            assertNotEquals("Must keep 1 reserve cobblestone stack!", Items.COBBLESTONE, item);
        }
        assertEquals(25, discardSlots.size());
    }

    @Test
    public void recipePlannerHandlesNonOakLogsCharcoalAndCobbledDeepslateCleanly() {
        RecipePlanner planner = new RecipePlanner(RecipeCatalog.getInstance());

        // Smelt charcoal from birch logs alone (planner converts 1 birch log -> 4 birch planks as fuel!)
        RecipePlanner.PlanContext charcoalCtx = RecipePlanner.PlanContext.builder()
                .addInventory(Items.BIRCH_LOG, 8)
                .addInventory(Items.FURNACE, 1)
                .allowPlaceWorkstations(true)
                .allowGather(false)
                .build();
        RecipePlanner.PlanResult charcoalRes = planner.planSmelt(Items.CHARCOAL, 4, charcoalCtx);
        assertTrue("Expected valid charcoal smelt plan from birch logs: "
                + (charcoalRes.isSuccess() ? "" : charcoalRes.missing().formatHumanReadable(true)), charcoalRes.isSuccess());

        // Craft stone pickaxe and furnace from cobbled deepslate + spruce logs
        RecipePlanner.PlanContext deepCtx = RecipePlanner.PlanContext.builder()
                .addInventory(Items.SPRUCE_LOG, 2)
                .addInventory(Items.COBBLED_DEEPSLATE, 12)
                .addNearbyWorkstation(WorkstationKind.CRAFTING_TABLE)
                .allowPlaceWorkstations(true)
                .allowGather(false)
                .build();
        assertTrue(planner.planProduction(Items.STONE_PICKAXE, 1, deepCtx).isSuccess());
        assertTrue(planner.planProduction(Items.FURNACE, 1, deepCtx).isSuccess());
    }

    @Test
    public void humanResourceScannerAndVisibleVeinMinerRespectFovTierAndHazards() {
        // 1. Pickaxe tier filtering prevents breaking diamond with stone or iron with wood
        Set<Block> woodAllowed = HumanResourceScanner.allowedOresForTier(ToolTier.WOOD, true, true);
        assertTrue(woodAllowed.contains(Blocks.COAL_ORE));
        assertFalse(woodAllowed.contains(Blocks.IRON_ORE));
        assertFalse(woodAllowed.contains(Blocks.DIAMOND_ORE));

        Set<Block> stoneAllowed = HumanResourceScanner.allowedOresForTier(ToolTier.STONE, true, true);
        assertTrue(stoneAllowed.contains(Blocks.IRON_ORE));
        assertFalse(stoneAllowed.contains(Blocks.DIAMOND_ORE));

        Set<Block> ironAllowed = HumanResourceScanner.allowedOresForTier(ToolTier.IRON, true, true);
        assertTrue(ironAllowed.contains(Blocks.DIAMOND_ORE));
        assertTrue(ironAllowed.contains(Blocks.DEEPSLATE_DIAMOND_ORE));

        // 2. Visible log scanner spots exposed spruce tree in front, NEVER behind player or hidden behind stone
        InMemoryTestWorld forest = new InMemoryTestWorld();
        forest.fillFloor(-12, 12, 63, -12, 12, Blocks.GRASS_BLOCK.defaultBlockState());
        BlockPos frontTree = new BlockPos(0, 64, 6);
        BlockPos backTree = new BlockPos(0, 64, -5);
        forest.set(frontTree.getX(), frontTree.getY(), frontTree.getZ(), Blocks.SPRUCE_LOG.defaultBlockState());
        forest.set(backTree.getX(), backTree.getY(), backTree.getZ(), Blocks.OAK_LOG.defaultBlockState());

        HumanResourceScanner scanner = new HumanResourceScanner();
        Rotation lookSouth = new Rotation(0.0f, 0.0f); // +Z
        // Before reaction delay -> empty
        assertTrue(scanner.findVisibleLog(forest.toBsi(), new BlockPos(0, 64, 0), lookSouth, 10L, 12, 110.0, 4).isEmpty());
        // After reaction delay -> spots frontTree only!
        Optional<BlockPos> found = scanner.findVisibleLog(forest.toBsi(), new BlockPos(0, 64, 0), lookSouth, 15L, 12, 110.0, 4);
        assertEquals(Optional.of(frontTree), found);

        // 3. Prioritized VisibleVeinMiner picks Diamond over closer Iron and skips lava-adjacent diamond!
        InMemoryTestWorld tunnel = new InMemoryTestWorld(Blocks.DEEPSLATE.defaultBlockState());
        for (int x = 0; x <= 10; x++) {
            tunnel.set(x, -54, 0, Blocks.AIR.defaultBlockState());
            tunnel.set(x, -53, 0, Blocks.AIR.defaultBlockState());
        }
        BlockPos ironPos = new BlockPos(4, -53, -1);
        BlockPos safeDiamond = new BlockPos(7, -53, 1);
        BlockPos lavaDiamond = new BlockPos(5, -53, 1);
        tunnel.set(ironPos.getX(), ironPos.getY(), ironPos.getZ(), Blocks.DEEPSLATE_IRON_ORE.defaultBlockState());
        tunnel.set(safeDiamond.getX(), safeDiamond.getY(), safeDiamond.getZ(), Blocks.DEEPSLATE_DIAMOND_ORE.defaultBlockState());
        tunnel.set(lavaDiamond.getX(), lavaDiamond.getY(), lavaDiamond.getZ(), Blocks.DEEPSLATE_DIAMOND_ORE.defaultBlockState());
        tunnel.set(lavaDiamond.getX(), lavaDiamond.getY() - 1, lavaDiamond.getZ(), Blocks.LAVA.defaultBlockState());

        VisibleVeinMiner miner = new VisibleVeinMiner();
        Rotation lookEast = new Rotation(-90.0f, 0.0f);
        VisibleVeinMiner.LightSampler light = pos -> tunnel.toBsi().get0(pos).isAir() ? 12 : 0;
        Map<Block, Integer> pri = HumanResourceScanner.orePriorities(false);

        assertTrue(miner.updateSpottedVein(tunnel.toBsi(), new BlockPos(1, -54, 0), lookEast, 1L, 10, 110.0, 1, false, 4, light, ironAllowed, pri, true).isEmpty());
        List<BlockPos> vein = miner.updateSpottedVein(tunnel.toBsi(), new BlockPos(1, -54, 0), lookEast, 6L, 10, 110.0, 1, false, 4, light, ironAllowed, pri, true);
        assertEquals(Collections.singletonList(safeDiamond), vein);

        // 4. Deep Dark sculk shrieker detection & steering away
        tunnel.set(9, -54, 0, Blocks.SCULK_SHRIEKER.defaultBlockState());
        Optional<BlockPos> sculk = HumanResourceScanner.detectNearbyDeepDarkHazard(tunnel.toBsi(), new BlockPos(5, -54, 0), 8);
        assertTrue(sculk.isPresent());
        SafeBranchMineController nav = new SafeBranchMineController();
        BlockPos escape = nav.steerAwayFromHazard(new BlockPos(5, -54, 0), sculk.get(), -54, 4, 24);
        assertTrue("Escape gallery should steer away from +X sculk toward -X", escape.getX() < 5);
    }

    @Test
    public void safeBranchControllerStaircasesDiagonallyAndPivotsOnHazards() {
        SafeBranchMineController nav = new SafeBranchMineController();
        BlockPos start = new BlockPos(0, 64, 0);
        BlockPos leg1 = nav.nextStairWaypoint(start, -54, false, false);
        assertTrue("Staircase must move horizontally as well as down (never dig straight down!)",
                Math.abs(leg1.getX() - start.getX()) + Math.abs(leg1.getZ() - start.getZ()) >= 6);
        assertTrue("Staircase must descend", leg1.getY() < start.getY());

        // Hazard ahead rotates stair direction 90 degrees cleanly
        int dirXBefore = nav.stairDirX();
        int dirZBefore = nav.stairDirZ();
        nav.nextStairWaypoint(start, -54, false, true);
        assertFalse("Expected stair direction to rotate on hazard",
                nav.stairDirX() == dirXBefore && nav.stairDirZ() == dirZBefore);
    }

    @Test
    public void humanCameraSettingsAndUrgentReflexBoundsNeverTeleport() {
        Settings s = Baritone.settings();
        for (String preset : new String[]{"stealth", "casual", "cautious"}) {
            assertTrue(HumanCommand.applyPreset(s, preset));
            assertTrue(s.humanMode.value);
            assertTrue(s.slewRateAiming.value);
            assertFalse("Human mode preset must disable freeLook to prevent walk/interact camera snaps", s.freeLook.value);
            assertFalse("Human mode preset must disable blockFreeLook", s.blockFreeLook.value);
        }

        // Urgent reaction in #human mode stays slew-bounded (never a 1-tick 180° bot snap!)
        double[] bounds = LookBehavior.resolveEffectiveSlewBounds(true, true, 22.0, 16.0, 12.0);
        assertTrue("Human urgent yaw speed must stay bounded <= 55 deg/tick", bounds[0] <= 55.0 && bounds[0] > 22.0);
        assertTrue("Human urgent pitch speed must stay bounded <= 45 deg/tick", bounds[1] <= 45.0 && bounds[1] > 16.0);

        SlewRateController slew = new SlewRateController();
        Rotation step = slew.step(new Rotation(0.0f, 0.0f), new Rotation(180.0f, 40.0f), bounds[0], bounds[1], bounds[2]);
        assertTrue("First tick of urgent human reflex must NOT teleport 180 degrees!",
                Math.abs(Rotation.normalizeYaw(step.getYaw())) <= bounds[0] + 1e-3);
    }
}
