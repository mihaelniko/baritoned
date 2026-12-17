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

package baritone;

import baritone.api.utils.Rotation;
import baritone.behavior.human.HumanGlanceController;
import baritone.command.argument.CommandTokenizer;
import baritone.command.macro.MacroManager;
import baritone.command.manager.CommandManager;
import baritone.pathing.calc.InMemoryTestWorld;
import baritone.pathing.movement.MovementHelper;
import baritone.process.craft.FuelCatalog;
import baritone.process.diamond.DiamondLoopPlanner;
import baritone.process.diamond.SafeBranchMineController;
import baritone.process.diamond.SurvivalInventorySnapshot;
import baritone.process.explorer.CaveFrontierTracker;
import baritone.process.explorer.NaturalTerrainCalculationContext;
import baritone.process.explorer.SurfaceRoamStrategy;
import baritone.process.human.AutoEatProcess;
import baritone.process.human.AutoTorchProcess;
import baritone.process.mine.OreVeinClusterer;
import baritone.process.ride.VehicleRoutePlanner;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.phys.Vec3;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.*;

import static org.junit.Assert.*;

/**
 * Regression tests for camera stability, sticky tree/vein mining, auto-torch safety,
 * diamond loop planning, boat shore stand positioning, cave blacklisting, and CLI macro safety.
 */
public class AuditRegressionFixesTest {

    @BeforeClass
    public static void bootstrap() {
        TestBootstrap.init();
    }

    @Test
    public void humanGlanceNeverIntegratesPitchIntoSkyOrGround() {
        HumanGlanceController controller = new HumanGlanceController(42L);
        Rotation current = new Rotation(90.0f, 0.0f);
        float maxAbsPitch = 0.0f;

        // Feed each tick's glanced pitch back as next tick's base pitch (the exact feedback loop
        // that previously caused cumulative drift to -85 degrees in the sky!).
        for (long tick = 0; tick < 600; tick++) {
            Rotation glanced = controller.applyGlance(new Rotation(90.0f, current.getPitch()), tick, true);
            maxAbsPitch = Math.max(maxAbsPitch, Math.abs(glanced.getPitch()));
            assertTrue("Pitch drifted too far upward: " + glanced.getPitch(), glanced.getPitch() >= -10.0f);
            assertTrue("Pitch drifted too far downward: " + glanced.getPitch(), glanced.getPitch() <= 10.0f);
            current = glanced;
        }
        assertTrue("Glance controller should still produce subtle variation", maxAbsPitch > 0.5f);
    }

    @Test
    public void committedVeinFinishesOneTreeCompletelyBeforeMovingToNeighboringTree() {
        List<BlockPos> twoTrees = new ArrayList<>();
        // Tree A at (4, 64..68, 0)
        for (int y = 64; y <= 68; y++) {
            twoTrees.add(new BlockPos(4, y, 0));
        }
        // Tree B at (10, 64..68, 0)
        for (int y = 64; y <= 68; y++) {
            twoTrees.add(new BlockPos(10, y, 0));
        }

        LongOpenHashSet committed = new LongOpenHashSet();
        BlockPos origin = new BlockPos(0, 64, 0);

        List<BlockPos> firstSelection = OreVeinClusterer.selectCommittedVein(twoTrees, committed, origin);
        assertEquals(5, firstSelection.size());
        assertEquals(new BlockPos(4, 64, 0), firstSelection.get(0));
        for (BlockPos p : firstSelection) {
            assertEquals("Must only include Tree A blocks", 4, p.getX());
        }

        // Simulate chopping bottom two logs of Tree A, and even moving closer to Tree B!
        twoTrees.remove(new BlockPos(4, 64, 0));
        twoTrees.remove(new BlockPos(4, 65, 0));
        List<BlockPos> secondSelection = OreVeinClusterer.selectCommittedVein(twoTrees, committed, new BlockPos(9, 64, 0));
        assertEquals(3, secondSelection.size());
        for (BlockPos p : secondSelection) {
            assertEquals("Must remain committed to remaining logs of Tree A", 4, p.getX());
        }

        // Once Tree A is completely gone, cleanly switches to Tree B bottom-to-top
        twoTrees.removeIf(p -> p.getX() == 4);
        List<BlockPos> thirdSelection = OreVeinClusterer.selectCommittedVein(twoTrees, committed, new BlockPos(9, 64, 0));
        assertEquals(5, thirdSelection.size());
        assertEquals(new BlockPos(10, 64, 0), thirdSelection.get(0));
        for (BlockPos p : thirdSelection) {
            assertEquals(10, p.getX());
        }
    }

    @Test
    public void autoTorchSkipsInteractiveSupportBlocks() {
        InMemoryTestWorld world = new InMemoryTestWorld();
        BlockPos feet = new BlockPos(10, 20, 10);
        // Floor directly under feet is a crafting table; north neighbor floor is solid stone
        world.set(10, 19, 10, Blocks.CRAFTING_TABLE.defaultBlockState());
        world.set(10, 19, 9, Blocks.STONE.defaultBlockState());

        Optional<AutoTorchProcess.TorchPlacement> spot = AutoTorchProcess.findPlacementSpot(world.toBsi(), feet);
        assertTrue(spot.isPresent());
        assertEquals("Must skip interactive CraftingTable and choose Stone floor",
                new BlockPos(10, 19, 9), spot.get().supportBlock);
    }

    @Test
    public void diamondLoopSeparatesSticksFromPlanksAndRespectsIronIngotCooldown() {
        // 1. Having 12 sticks but 0 logs/planks must NOT look plank-craftable for a crafting table!
        List<ItemStack> onlySticks = List.of(new ItemStack(Items.STICK, 12));
        SurvivalInventorySnapshot snapSticks = SurvivalInventorySnapshot.from(onlySticks, ItemStack.EMPTY, Collections.emptyMap());
        assertEquals(0, snapSticks.plankCraftableEquivalent);
        assertTrue(snapSticks.woodPlankEquivalent > 0);

        DiamondLoopPlanner.WorldContext woodCtx = new DiamondLoopPlanner.WorldContext(
                64, true, false, false, Collections.emptySet()
        );
        DiamondLoopPlanner.Directive woodDecision = DiamondLoopPlanner.decide(
                snapSticks, woodCtx, DiamondLoopPlanner.Config.defaults());
        assertEquals("Must harvest logs rather than trying to craft a table out of sticks",
                DiamondLoopPlanner.ActionType.GATHER_WOOD, woodDecision.action());

        // 2. Iron smelt cooldown keyed by IRON_INGOT must suppress SMELT even if RAW_IRON is not cooled down
        List<ItemStack> ironInv = List.of(
                new ItemStack(Items.STONE_PICKAXE, 1),
                new ItemStack(Items.CRAFTING_TABLE, 1),
                new ItemStack(Items.FURNACE, 1),
                new ItemStack(Items.RAW_IRON, 5),
                new ItemStack(Items.COAL, 4),
                new ItemStack(Items.COOKED_BEEF, 8)
        );
        SurvivalInventorySnapshot snapIron = SurvivalInventorySnapshot.from(ironInv, ItemStack.EMPTY, Collections.emptyMap());
        DiamondLoopPlanner.WorldContext ironCooldownCtx = new DiamondLoopPlanner.WorldContext(
                20, false, false, false, Set.of(Items.IRON_INGOT)
        );
        DiamondLoopPlanner.Directive ironDecision = DiamondLoopPlanner.decide(
                snapIron, ironCooldownCtx, DiamondLoopPlanner.Config.defaults());
        assertNotEquals("Must not immediately re-enter SMELT while IRON_INGOT is on failure cooldown",
                DiamondLoopPlanner.ActionType.SMELT, ironDecision.action());
    }

    @Test
    public void caveFrontierTrackerReportsBlacklistedCells() {
        CaveFrontierTracker tracker = new CaveFrontierTracker();
        BlockPos mouth = new BlockPos(16, 60, -8);
        assertFalse(tracker.isBlacklisted(mouth.getX(), mouth.getY(), mouth.getZ()));
        tracker.blacklist(mouth);
        assertTrue(tracker.isBlacklisted(mouth.getX(), mouth.getY(), mouth.getZ()));
    }

    @Test
    public void boatRoutePlannerFindsDryShoreStandBesideWaterLaunch() {
        InMemoryTestWorld world = new InMemoryTestWorld();
        // Dry grass shore at x=0..2 (y=64 solid floor, air at 65..66)
        world.fillFloor(0, 2, 64, -3, 3, Blocks.GRASS_BLOCK.defaultBlockState());
        // Water pool at x=3..12 (water at y=64, stone bed at y=63)
        world.fillFloor(3, 12, 63, -3, 3, Blocks.STONE.defaultBlockState());
        world.fillFloor(3, 12, 64, -3, 3, Blocks.WATER.defaultBlockState());

        VehicleRoutePlanner.BlockQuery query = VehicleRoutePlanner.fromBlockStateInterface(world.toBsi());
        BlockPos origin = new BlockPos(1, 65, 0);
        BlockPos launch = VehicleRoutePlanner.findBoatLaunchSpot(query, origin, new BlockPos(12, 65, 0), 8);
        assertNotNull("Expected open water launch spot", launch);
        BlockPos stand = VehicleRoutePlanner.findDryShoreStandNear(query, launch, origin);
        assertNotNull("Expected dry shore stand position within reach of launch spot", stand);
        assertEquals(65, stand.getY());
        assertTrue("Shore stand should be on dry bank (x <= 2)", stand.getX() <= 2);
    }

    @Test
    public void macroQuotingAndRecursionGuardPreventOverflowsAndChainInjection() {
        assertEquals("\"a && b\"", CommandTokenizer.quoteIfNeeded("a && b"));
        assertEquals("\"c:\\\\path\"", CommandTokenizer.quoteIfNeeded("c:\\path"));

        // Unquoted $1 with spaces gets safely quoted, while already-quoted "$1" is not double-quoted
        assertEquals("build \"my house.schem\"",
                MacroManager.expandBody("build $1", List.of("my house.schem")));
        assertEquals("build \"my house.schem\"",
                MacroManager.expandBody("build \"$1\"", List.of("my house.schem")));

        assertTrue(CommandManager.isMacroDefinitionCommand("macro set foo goto 1 2 3 && mine oak_log"));
        assertTrue(CommandManager.isMacroDefinitionCommand("  alias add bar a; b"));
        assertFalse(CommandManager.isMacroDefinitionCommand("macro run foo && goto 1 2 3"));

        // Recursive macro via executeMacro terminates cleanly at MAX_MACRO_DEPTH (no StackOverflowError!)
        CommandManager cm = new CommandManager(null);
        cm.getMacroManager().setMacro("loop", "loop");
        assertFalse(cm.executeMacro("loop", Collections.emptyList()));
    }

    @Test
    public void surfaceRoamTurnsInlandFromOceanAndRejectsTreeCanopyAsCave() {
        InMemoryTestWorld world = new InMemoryTestWorld();
        // West half (x <= 0) is dry grass plains; east half (x > 0) is deep ocean
        world.fillFloor(-45, 0, 63, -45, 45, Blocks.GRASS_BLOCK.defaultBlockState());
        world.fillFloor(1, 45, 58, -45, 45, Blocks.STONE.defaultBlockState());
        world.fillBox(1, 59, -45, 45, 62, 45, Blocks.WATER.defaultBlockState());

        // Standing on shoreline (0, 64, 0): SurfaceRoamStrategy must pick dry grass inland (x <= 0), never floating over water!
        SurfaceRoamStrategy roam = new SurfaceRoamStrategy(42L);
        for (int i = 0; i < 6; i++) {
            BlockPos wp = roam.chooseNextWaypoint(world.toBsi(), new BlockPos(0, 64, 0));
            assertTrue("Waypoint " + wp + " must land on dry inland grass (x <= 0)", wp.getX() <= 0);
            assertEquals("Waypoint must sit on ground surface y=64", 64, wp.getY());
        }

        // Birch tree canopy overhang at x=-10..-6, y=67..68 must NOT trigger false cave detection
        world.fillBox(-10, 67, -2, -6, 68, 2, Blocks.BIRCH_LEAVES.defaultBlockState());
        world.set(-8, 64, 0, Blocks.BIRCH_LOG.defaultBlockState());
        world.set(-8, 65, 0, Blocks.BIRCH_LOG.defaultBlockState());
        world.set(-8, 66, 0, Blocks.BIRCH_LOG.defaultBlockState());
        Optional<BlockPos> falseCave = SurfaceRoamStrategy.detectVisibleCaveEntrance(
                world.toBsi(), new BlockPos(-2, 64, 0), 14);
        assertTrue("Tree canopy must not be misdetected as a cave entrance", falseCave.isEmpty());
    }

    @Test
    public void autoEatPrefersCookedMeatOverRawMeatAndNaturalContextDisablesDownwardDig() {
        List<ItemStack> inv = Arrays.asList(
                new ItemStack(Items.PORKCHOP, 8),
                new ItemStack(Items.COOKED_PORKCHOP, 4)
        );
        int chosen = AutoEatProcess.selectBestFoodSlot(inv, ItemStack.EMPTY, 12);
        assertEquals("Should choose cooked porkchop over raw porkchop", 1, chosen);

        InMemoryTestWorld world = new InMemoryTestWorld();
        NaturalTerrainCalculationContext ctx = new NaturalTerrainCalculationContext(
                world.toBsi(), null, false, Collections.emptySet());
        assertFalse("NaturalTerrainCalculationContext must disable straight-down 1x1 digging", ctx.allowDownward);
        assertTrue("Walking on leaves should incur canopy penalty",
                ctx.additionalWalkOnCost(0, 64, 0, Blocks.OAK_LEAVES.defaultBlockState()) > 0.0);
        assertTrue("Walking on water should incur water penalty",
                ctx.additionalWalkOnCost(0, 62, 0, Blocks.WATER.defaultBlockState()) > 0.0);

        // Single-slot furnace fuel selection must pick 1 plank (300 ticks) over splitting 1 leaf_litter + 1 stick!
        Map<net.minecraft.world.item.Item, Integer> fuelStock = new LinkedHashMap<>();
        fuelStock.put(Items.LEAF_LITTER, 1);
        fuelStock.put(Items.STICK, 1);
        fuelStock.put(Items.OAK_PLANKS, 4);
        Map<net.minecraft.world.item.Item, Integer> picked1 = FuelCatalog.selectSingleSlotFuelForTicks(fuelStock, 200L, null);
        assertEquals("Single-slot furnace must choose planks instead of incompatible 100-tick leaf_litter+stick split",
                Map.of(Items.OAK_PLANKS, 1), picked1);
        Map<net.minecraft.world.item.Item, Integer> picked4 = FuelCatalog.selectSingleSlotFuelForTicks(fuelStock, 800L, null);
        assertEquals("Single-slot furnace must choose 3 planks for 4 items in one load",
                Map.of(Items.OAK_PLANKS, 3), picked4);

        // When Coal is also available, smelting >= 3 items (600+ ticks) must prefer Coal over burning underground wood planks!
        fuelStock.put(Items.COAL, 4);
        Map<net.minecraft.world.item.Item, Integer> pickedWithCoal = FuelCatalog.selectSingleSlotFuelForTicks(fuelStock, 800L, null);
        assertEquals("Single-slot furnace should prefer Coal over wood planks for >= 3-item batches",
                Map.of(Items.COAL, 1), pickedWithCoal);
    }

    @Test
    public void fallingLavaIsNeverSafeToMineBesideAndBranchMineStepsInShortHops() {
        InMemoryTestWorld world = new InMemoryTestWorld();
        // Vertical falling lava column (LEVEL=8) at x=5, y=20..25 with stone ledge at x=4
        for (int y = 20; y <= 25; y++) {
            world.set(5, y, 0, Blocks.LAVA.defaultBlockState().setValue(LiquidBlock.LEVEL, 8));
        }
        world.set(4, 22, 0, Blocks.GRANITE.defaultBlockState());
        world.set(4, 23, 0, Blocks.STONE.defaultBlockState());

        // Even with strictLiquidCheck=false, breaking stone directly beside a falling lava waterfall MUST be avoided!
        assertTrue("Falling lava column must block adjacent breaking even with strictLiquidCheck=false",
                MovementHelper.avoidAdjacentBreaking(world.toBsi(), 5, 23, 0, false, true, false));

        // Walking on the ledge at (4, 22, 0) right beside falling lava at (5, 23, 0) must incur a heavy proximity penalty
        NaturalTerrainCalculationContext tunnelCtx = new NaturalTerrainCalculationContext(
                world.toBsi(), null, true, Collections.emptySet());
        double lavaWallCost = tunnelCtx.additionalWalkOnCost(4, 22, 0, Blocks.GRANITE.defaultBlockState());
        assertTrue("Standing directly beside exposed lava wall must incur >= 100 penalty, got " + lavaWallCost,
                lavaWallCost >= 100.0);

        // SafeBranchMineController must keep every sub-leg strictly shorter than branchSpacing (so A* never detours
        // back into the adjacent already-dug tunnel) and perform a serpentine U-turn shift into fresh rock!
        SafeBranchMineController ctrl = new SafeBranchMineController();
        BlockPos start = new BlockPos(0, -54, 0);
        int spacing = 6;
        int branchLen = 12;
        BlockPos cur = ctrl.nextBranchWaypoint(start, -54, spacing, branchLen, false, false);
        BlockPos leg1 = ctrl.nextBranchWaypoint(cur, -54, spacing, branchLen, false, false);
        int leg1Dist = Math.abs(leg1.getX() - cur.getX()) + Math.abs(leg1.getZ() - cur.getZ());
        assertTrue("Side-branch sub-leg must be strictly < branchSpacing so straight tunneling beats detouring, got " + leg1Dist,
                leg1Dist > 0 && leg1Dist < spacing);
        // Walk outbound legs until serpentine U-turn shift
        BlockPos prev = cur;
        cur = leg1;
        for (int i = 0; i < 6 && cur.getX() == prev.getX(); i++) {
            prev = cur;
            cur = ctrl.nextBranchWaypoint(cur, -54, spacing, branchLen, false, false);
        }
        assertNotEquals("Serpentine U-turn must shift along gallery into fresh rock", prev.getX(), cur.getX());
        BlockPos ret1 = ctrl.nextBranchWaypoint(cur, -54, spacing, branchLen, false, false);
        assertEquals("Return leg must run parallel to outbound leg along shifted X", cur.getX(), ret1.getX());
    }

    @Test
    public void diamondLoopCraftsFullDiamondGearProgression() {
        DiamondLoopPlanner.Config cfg = DiamondLoopPlanner.Config.defaults();
        DiamondLoopPlanner.WorldContext deep = DiamondLoopPlanner.WorldContext.of(-54, false);
        Map<net.minecraft.world.entity.EquipmentSlot, ItemStack> worn = new EnumMap<>(net.minecraft.world.entity.EquipmentSlot.class);

        // 3 diamonds -> Diamond Pickaxe immediately
        List<ItemStack> inv = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        inv.set(0, new ItemStack(Items.CRAFTING_TABLE, 1));
        inv.set(1, new ItemStack(Items.FURNACE, 1));
        inv.set(2, new ItemStack(Items.IRON_PICKAXE, 1));
        inv.set(3, new ItemStack(Items.IRON_SWORD, 1));
        inv.set(4, new ItemStack(Items.OAK_LOG, 8));
        inv.set(5, new ItemStack(Items.COOKED_BEEF, 12));
        inv.set(6, new ItemStack(Items.TORCH, 32));
        inv.set(7, new ItemStack(Items.DIAMOND, 3));
        var d1 = DiamondLoopPlanner.decide(SurvivalInventorySnapshot.from(inv, new ItemStack(Items.SHIELD, 1), worn), deep, cfg);
        assertEquals(Items.DIAMOND_PICKAXE, d1.item());

        // Diamond Pickaxe + 2 diamonds -> Diamond Sword
        inv.set(2, new ItemStack(Items.DIAMOND_PICKAXE, 1));
        inv.set(7, new ItemStack(Items.DIAMOND, 2));
        var d2 = DiamondLoopPlanner.decide(SurvivalInventorySnapshot.from(inv, new ItemStack(Items.SHIELD, 1), worn), deep, cfg);
        assertEquals(Items.DIAMOND_SWORD, d2.item());

        // Diamond Pickaxe + Diamond Sword + 8 diamonds -> Diamond Chestplate -> Leggings -> Helmet -> Boots
        inv.set(3, new ItemStack(Items.DIAMOND_SWORD, 1));
        inv.set(7, new ItemStack(Items.DIAMOND, 8));
        assertEquals(Items.DIAMOND_CHESTPLATE,
                DiamondLoopPlanner.decide(SurvivalInventorySnapshot.from(inv, new ItemStack(Items.SHIELD, 1), worn), deep, cfg).item());

        worn.put(net.minecraft.world.entity.EquipmentSlot.CHEST, new ItemStack(Items.DIAMOND_CHESTPLATE));
        inv.set(7, new ItemStack(Items.DIAMOND, 7));
        assertEquals(Items.DIAMOND_LEGGINGS,
                DiamondLoopPlanner.decide(SurvivalInventorySnapshot.from(inv, new ItemStack(Items.SHIELD, 1), worn), deep, cfg).item());

        worn.put(net.minecraft.world.entity.EquipmentSlot.LEGS, new ItemStack(Items.DIAMOND_LEGGINGS));
        inv.set(7, new ItemStack(Items.DIAMOND, 5));
        assertEquals(Items.DIAMOND_HELMET,
                DiamondLoopPlanner.decide(SurvivalInventorySnapshot.from(inv, new ItemStack(Items.SHIELD, 1), worn), deep, cfg).item());

        worn.put(net.minecraft.world.entity.EquipmentSlot.HEAD, new ItemStack(Items.DIAMOND_HELMET));
        inv.set(7, new ItemStack(Items.DIAMOND, 4));
        assertEquals(Items.DIAMOND_BOOTS,
                DiamondLoopPlanner.decide(SurvivalInventorySnapshot.from(inv, new ItemStack(Items.SHIELD, 1), worn), deep, cfg).item());

        worn.put(net.minecraft.world.entity.EquipmentSlot.FEET, new ItemStack(Items.DIAMOND_BOOTS));
        assertTrue(SurvivalInventorySnapshot.from(inv, new ItemStack(Items.SHIELD, 1), worn).hasFullDiamondGear());
    }

    @Test
    public void visibleVeinMinerSpotsTunnelFloorLowerWallAndCeilingWithoutXray() {
        InMemoryTestWorld tunnel = new InMemoryTestWorld();
        for (int x = -2; x <= 6; x++) {
            for (int y = 14; y <= 19; y++) {
                for (int z = -2; z <= 2; z++) {
                    tunnel.set(x, y, z, Blocks.STONE.defaultBlockState());
                }
            }
        }
        // Carve 1x2 tunnel along +X at y=16..17, z=0
        for (int x = 0; x <= 5; x++) {
            tunnel.set(x, 16, 0, Blocks.AIR.defaultBlockState());
            tunnel.set(x, 17, 0, Blocks.AIR.defaultBlockState());
        }
        // Place exposed floor ore, lower-wall ore, ceiling ore, and a genuinely disconnected hidden x-ray ore behind solid stone
        BlockPos floorOre = new BlockPos(2, 15, 0);
        BlockPos lowerWallOre = new BlockPos(3, 16, 1);
        BlockPos ceilingOre = new BlockPos(2, 18, 0);
        BlockPos xrayOre = new BlockPos(5, 16, 2); // behind solid stone at (5,16,1), not connected to any exposed ore!
        tunnel.set(floorOre.getX(), floorOre.getY(), floorOre.getZ(), Blocks.DEEPSLATE_DIAMOND_ORE.defaultBlockState());
        tunnel.set(lowerWallOre.getX(), lowerWallOre.getY(), lowerWallOre.getZ(), Blocks.IRON_ORE.defaultBlockState());
        tunnel.set(ceilingOre.getX(), ceilingOre.getY(), ceilingOre.getZ(), Blocks.COAL_ORE.defaultBlockState());
        tunnel.set(xrayOre.getX(), xrayOre.getY(), xrayOre.getZ(), Blocks.DEEPSLATE_DIAMOND_ORE.defaultBlockState());

        baritone.process.explorer.VisibleVeinMiner miner = new baritone.process.explorer.VisibleVeinMiner();
        baritone.api.utils.Rotation lookEast = new baritone.api.utils.Rotation(-90.0f, 0.0f);
        Set<net.minecraft.world.level.block.Block> ores = Set.of(Blocks.DEEPSLATE_DIAMOND_ORE, Blocks.IRON_ORE, Blocks.COAL_ORE);

        // Floor diamond ore 1 block ahead must be spotted cleanly (not clipped by 80° vertical FOV!)
        miner.updateSpottedVein(tunnel.toBsi(), new BlockPos(1, 16, 0), lookEast, 1L, 12, 160.0, 1, false, 1, p -> 10, ores, Collections.emptyMap(), true);
        List<BlockPos> spotted = miner.updateSpottedVein(tunnel.toBsi(), new BlockPos(1, 16, 0), lookEast, 2L, 12, 160.0, 1, false, 1, p -> 10, ores, Collections.emptyMap(), true);
        assertTrue("Floor diamond ore 1 block ahead in 1x2 tunnel must be spotted", spotted.contains(floorOre));
        assertFalse("Hidden x-ray ore behind solid stone wall must NEVER be spotted", spotted.contains(xrayOre));

        // After mining floor ore, lower-wall iron ore must be spotted
        tunnel.set(floorOre.getX(), floorOre.getY(), floorOre.getZ(), Blocks.STONE.defaultBlockState());
        baritone.process.explorer.VisibleVeinMiner miner2 = new baritone.process.explorer.VisibleVeinMiner();
        miner2.updateSpottedVein(tunnel.toBsi(), new BlockPos(2, 16, 0), lookEast, 1L, 12, 160.0, 1, false, 1, p -> 10, Set.of(Blocks.IRON_ORE), Collections.emptyMap(), true);
        List<BlockPos> spottedWall = miner2.updateSpottedVein(tunnel.toBsi(), new BlockPos(2, 16, 0), lookEast, 2L, 12, 160.0, 1, false, 1, p -> 10, Set.of(Blocks.IRON_ORE), Collections.emptyMap(), true);
        assertTrue("Lower-wall ore 1 block ahead in 1x2 tunnel must be spotted", spottedWall.contains(lowerWallOre));

        // Ceiling ore 1 block ahead must be spotted even while looking down +25 deg digging the feet block!
        baritone.api.utils.Rotation lookDownDig = new baritone.api.utils.Rotation(-90.0f, 25.0f);
        baritone.process.explorer.VisibleVeinMiner miner3 = new baritone.process.explorer.VisibleVeinMiner();
        miner3.updateSpottedVein(tunnel.toBsi(), new BlockPos(1, 16, 0), lookDownDig, 1L, 12, 160.0, 1, false, 1, p -> 10, Set.of(Blocks.COAL_ORE), Collections.emptyMap(), true);
        List<BlockPos> spottedCeiling = miner3.updateSpottedVein(tunnel.toBsi(), new BlockPos(1, 16, 0), lookDownDig, 2L, 12, 160.0, 1, false, 1, p -> 10, Set.of(Blocks.COAL_ORE), Collections.emptyMap(), true);
        assertTrue("Ceiling ore 1 block ahead must be spotted even while digging lower tunnel block", spottedCeiling.contains(ceilingOre));
    }

    @Test
    public void tunnelingNeverJumpsIntoDarkCavesAndSwordsBeatAxesVsPacks() {
        // Underground tunneling context must never allow jumping off >= 2-block drops into unexplored caverns
        InMemoryTestWorld world = new InMemoryTestWorld();
        NaturalTerrainCalculationContext tunnelCtx = new NaturalTerrainCalculationContext(
                world.toBsi(), null, true, Collections.emptySet());
        assertEquals("Underground tunneling maxFallHeightNoWater must be 1 to prevent dropping into mob caves",
                1, tunnelCtx.maxFallHeightNoWater);

        // Against a pack (>= 2 hostiles), a Stone Sword in main inventory must beat a hotbar Stone Axe for sweep + speed!
        List<ItemStack> inv = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        inv.set(1, new ItemStack(Items.STONE_AXE, 1));
        inv.set(12, new ItemStack(Items.STONE_SWORD, 1));
        var choice = baritone.process.combat.WeaponSelector.selectBestMelee(
                inv, Set.of(baritone.process.combat.ThreatTrait.UNDEAD), 4, 0.0f, false, false, 10);
        assertEquals("Stone Sword must beat hotbar Stone Axe against a multi-mob pack", 12, choice.slot);

        // Fresh branch mine initialized right after a pivoted staircase must continue FORWARD along staircase direction,
        // never reversing 180 degrees back up the staircase!
        SafeBranchMineController nav = new SafeBranchMineController();
        nav.nextStairWaypoint(new BlockPos(0, 30, 0), 16, false, true); // pivot from +X to +Z
        nav.nextStairWaypoint(new BlockPos(0, 26, 4), 16, false, true); // pivot from +Z to -X
        assertEquals(-1, nav.stairDirX());
        BlockPos firstBranch = nav.nextBranchWaypoint(new BlockPos(-10, 16, 4), 16, 6, 48, false, false);
        assertTrue("Branch mine must continue along -X staircase heading, not reverse +X back up staircase! Got " + firstBranch,
                firstBranch.getX() < -10);

        // Stale branch waypoint far away (> 20 blocks) must re-anchor locally instead of marching 90 blocks backwards
        BlockPos reanchored = nav.nextBranchWaypoint(new BlockPos(80, 16, -90), 16, 6, 48, false, false);
        assertTrue("Stale branch waypoint must re-anchor near current position, got " + reanchored,
                reanchored.distSqr(new BlockPos(80, 16, -90)) <= 12 * 12);

        // CombatTactics must NEVER stop to COMBAT_EAT in clear LOS of a Skeleton at critical HP,
        // and must NEVER charge back into ENGAGE_MELEE at 1.6 HP when threats are still present!
        var skeleton = new baritone.process.combat.TargetSnapshot(
                99, new net.minecraft.world.phys.Vec3(13, -45, 0), new net.minecraft.world.phys.Vec3(13, -43.5, 0),
                net.minecraft.world.phys.Vec3.ZERO, 13.0, 1.99, 20.0f, 20.0f, true,
                0.0f, false, false, true, false, false,
                java.util.EnumSet.of(baritone.process.combat.ThreatTrait.RANGED, baritone.process.combat.ThreatTrait.UNDEAD)
        );
        assertEquals("Must tactically retreat behind cover instead of eating in Skeleton LOS at 1.6 HP",
                baritone.process.combat.CombatTactics.Tactic.TACTICAL_RETREAT,
                baritone.process.combat.CombatTactics.chooseTactic(
                        null, skeleton, List.of(skeleton),
                        1.6f, 20.0f, 19, 7.0f, true, false, true, true, false, false, 3.0, true, false));
        assertEquals("Must NOT charge back into melee at 1.6 HP even when skeleton is at 15m and food is 20",
                baritone.process.combat.CombatTactics.Tactic.TACTICAL_RETREAT,
                baritone.process.combat.CombatTactics.chooseTactic(
                        null, skeleton, List.of(skeleton),
                        1.6f, 20.0f, 20, 7.0f, true, false, true, true, false, false, 3.0, true, false));
    }

    @Test
    public void diamondLoopSmeltingFuelParallelFurnaceAndDeepslateFixes() {
        // 1. RecipePlanner must convert logs -> planks when mixed scraps (2 planks + 2 sticks + 2 saplings)
        //    cannot fit in ONE furnace fuel slot, preventing 4x raw-log fuel waste!
        baritone.process.craft.RecipeCatalog catalog = baritone.process.craft.RecipeCatalog.getInstance();
        baritone.process.craft.RecipePlanner planner = new baritone.process.craft.RecipePlanner(catalog);
        var smeltCtx = baritone.process.craft.RecipePlanner.PlanContext.builder()
                .addInventory(Items.RAW_IRON, 5)
                .addInventory(Items.OAK_PLANKS, 2)
                .addInventory(Items.STICK, 2)
                .addInventory(Items.OAK_SAPLING, 2)
                .addInventory(Items.OAK_LOG, 8)
                .addInventory(Items.FURNACE, 1)
                .allowGather(false)
                .allowStorage(false)
                .build();
        var smeltPlan = planner.planSmelt(Items.RAW_IRON, 5, smeltCtx);
        assertTrue("Smelt plan must succeed", smeltPlan.isSuccess());
        assertTrue("Must prepend log->planks step so furnace gets a single-slot plank stack instead of burning 4 raw logs!",
                smeltPlan.plan().steps().stream().anyMatch(s -> s.recipe() != null && s.recipe().output() == Items.OAK_PLANKS));
        assertFalse("Must never plan raw OAK_LOG as furnace fuel when convertible to planks!",
                smeltPlan.plan().fuelPlan().containsKey(Items.OAK_LOG));

        // 2. FurnaceManager must not starve a 2nd parallel furnace when only 1 discrete fuel unit (1 coal) exists
        List<baritone.process.craft.FurnaceManager.FurnaceSlotInfo> twoFurnaces = List.of(
                new baritone.process.craft.FurnaceManager.FurnaceSlotInfo(new BlockPos(0, 64, 0), baritone.process.craft.WorkstationKind.FURNACE),
                new baritone.process.craft.FurnaceManager.FurnaceSlotInfo(new BlockPos(1, 64, 0), baritone.process.craft.WorkstationKind.FURNACE)
        );
        var oneCoalSplit = baritone.process.craft.FurnaceManager.splitBatchAcrossFurnaces(
                twoFurnaces, baritone.process.craft.RecipeKind.SMELT, 6, Map.of(Items.COAL, 1), 2);
        assertEquals("With only 1 coal, must assign all 6 items to 1 furnace instead of starving furnace #2", 1, oneCoalSplit.size());
        assertEquals(6, oneCoalSplit.get(0).inputCount());

        var plankSplit = baritone.process.craft.FurnaceManager.splitBatchAcrossFurnaces(
                twoFurnaces, baritone.process.craft.RecipeKind.SMELT, 6, Map.of(Items.OAK_PLANKS, 6), 2);
        assertEquals("With 6 planks and 2 furnaces, must split 3+3 across both furnaces for 2x speed", 2, plankSplit.size());
        assertEquals(3, plankSplit.get(0).inputCount());
        assertEquals(3, plankSplit.get(1).inputCount());

        // 3. DiamondLoopPlanner crafts a 2nd furnace before smelting >= 4 raw iron when holding 1 furnace + cobble
        DiamondLoopPlanner.Config cfg = new DiamondLoopPlanner.Config(
                -54, 16, true, 3, true, true, true, 56, 2, 36, 8, 24, 7, 2, 0);
        Map<net.minecraft.world.entity.EquipmentSlot, ItemStack> worn = new EnumMap<>(net.minecraft.world.entity.EquipmentSlot.class);
        List<ItemStack> inv = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        inv.set(0, new ItemStack(Items.CRAFTING_TABLE, 1));
        inv.set(1, new ItemStack(Items.FURNACE, 1));
        inv.set(2, new ItemStack(Items.STONE_PICKAXE, 1));
        inv.set(3, new ItemStack(Items.STONE_SWORD, 1));
        inv.set(4, new ItemStack(Items.OAK_LOG, 10));
        inv.set(5, new ItemStack(Items.COOKED_BEEF, 8));
        inv.set(6, new ItemStack(Items.TORCH, 24));
        inv.set(7, new ItemStack(Items.COBBLESTONE, 32));
        inv.set(8, new ItemStack(Items.RAW_IRON, 6));
        var dFurnace = DiamondLoopPlanner.decide(SurvivalInventorySnapshot.from(inv, ItemStack.EMPTY, worn),
                DiamondLoopPlanner.WorldContext.of(38, false), cfg);
        assertEquals("Must craft 2nd furnace before smelting 6 raw iron when cobble is abundant",
                DiamondLoopPlanner.ActionType.CRAFT, dFurnace.action());
        assertEquals(Items.FURNACE, dFurnace.item());

        // 4. Already in deepslate (Y=-29 < 0) with 1 full Iron Pickaxe -> NEVER climb back up to Y=16 for a spare iron pick!
        inv.set(1, new ItemStack(Items.FURNACE, 2));
        inv.set(2, new ItemStack(Items.IRON_PICKAXE, 1));
        inv.set(8, ItemStack.EMPTY);
        var dNoClimb = DiamondLoopPlanner.decide(SurvivalInventorySnapshot.from(inv, new ItemStack(Items.SHIELD, 1), worn),
                DiamondLoopPlanner.WorldContext.of(-29, false), cfg);
        assertEquals("Must keep descending to diamonds from Y=-29 instead of climbing back up to Y=16!",
                DiamondLoopPlanner.ActionType.DESCEND_TO_DIAMOND, dNoClimb.action());

        // 5. At Y=-54 right after crafting Diamond Pickaxe with 2 sticks (wood=1p) and 18 torches -> stay mining diamonds!
        inv.set(2, new ItemStack(Items.DIAMOND_PICKAXE, 1));
        inv.set(4, new ItemStack(Items.STICK, 2));
        inv.set(6, new ItemStack(Items.TORCH, 18));
        var dStayDeep = DiamondLoopPlanner.decide(SurvivalInventorySnapshot.from(inv, new ItemStack(Items.SHIELD, 1), worn),
                DiamondLoopPlanner.WorldContext.of(-54, false), cfg);
        assertEquals("Must stay at Y=-54 mining diamonds after crafting Diamond Pickaxe with 2 sticks + 18 torches!",
                DiamondLoopPlanner.ActionType.MINE_DIAMONDS, dStayDeep.action());
    }

    @Test
    public void underwaterSurfacingAndAquiferAvoidancePreventDrowning() {
        // 1. MovementPillar must allow swimming straight UP out of a 2-deep water hole into AIR (y+2 = AIR)!
        InMemoryTestWorld pool = new InMemoryTestWorld();
        for (int x = -1; x <= 1; x++) {
            for (int y = 13; y <= 17; y++) {
                for (int z = -1; z <= 1; z++) {
                    pool.set(x, y, z, Blocks.STONE.defaultBlockState());
                }
            }
        }
        pool.set(0, 14, 0, Blocks.WATER.defaultBlockState());
        pool.set(0, 15, 0, Blocks.WATER.defaultBlockState());
        pool.set(0, 16, 0, Blocks.AIR.defaultBlockState());
        pool.set(0, 17, 0, Blocks.AIR.defaultBlockState());

        NaturalTerrainCalculationContext tunnelCtx = new NaturalTerrainCalculationContext(
                pool.toBsi(), null, true, Collections.emptySet());
        double swimUpCost = baritone.pathing.movement.movements.MovementPillar.cost(tunnelCtx, 0, 14, 0);
        assertTrue("MovementPillar must allow swimming up out of 2-deep water into AIR instead of COST_INF! Got " + swimUpCost,
                swimUpCost < baritone.api.pathing.movement.ActionCosts.COST_INF);

        // 2. MovementDescend.dynamicFallCost into underground water must include the heavy tunneling water penalty!
        InMemoryTestWorld drop = new InMemoryTestWorld();
        drop.set(0, 16, 0, Blocks.STONE.defaultBlockState());
        drop.set(0, 17, 0, Blocks.AIR.defaultBlockState());
        drop.set(0, 18, 0, Blocks.AIR.defaultBlockState());
        drop.set(1, 18, 0, Blocks.AIR.defaultBlockState());
        drop.set(1, 17, 0, Blocks.AIR.defaultBlockState());
        drop.set(1, 16, 0, Blocks.AIR.defaultBlockState());
        drop.set(1, 15, 0, Blocks.AIR.defaultBlockState());
        drop.set(1, 14, 0, Blocks.WATER.defaultBlockState());
        drop.set(1, 13, 0, Blocks.STONE.defaultBlockState());
        NaturalTerrainCalculationContext dropCtx = new NaturalTerrainCalculationContext(
                drop.toBsi(), null, true, Collections.emptySet());
        baritone.utils.pathing.MutableMoveResult res = new baritone.utils.pathing.MutableMoveResult();
        baritone.pathing.movement.movements.MovementDescend.dynamicFallCost(
                dropCtx, 0, 17, 0, 1, 0, 0.0, Blocks.AIR.defaultBlockState(), res);
        assertTrue("Dropping 3 blocks into underground water while tunneling must be heavily penalized (>= 120), got " + res.cost,
                res.cost >= 120.0);

        // 3. HumanResourceScanner.hasWaterAhead detects an aquifer directly ahead of the tunnel
        assertTrue("hasWaterAhead must detect water pool ahead at (1, 14, 0)",
                baritone.process.diamond.HumanResourceScanner.hasWaterAhead(drop.toBsi(), new BlockPos(0, 15, 0), 1, 0, 4));
        assertFalse("hasWaterAhead must be false in the dry opposite direction",
                baritone.process.diamond.HumanResourceScanner.hasWaterAhead(drop.toBsi(), new BlockPos(0, 15, 0), -1, 0, 4));

        // 4. AutoTorchProcess must place torches BEHIND the player (back floor / back side walls) BEFORE
        //    eye-level head walls, NEVER on the forward mining face, and must filter out recently broken tiles
        //    so Movement.prepared() can NEVER enter an infinite place-break-replace deadlock!
        InMemoryTestWorld tunnel = new InMemoryTestWorld();
        for (int x = -1; x <= 1; x++) {
            for (int y = -56; y <= -52; y++) {
                for (int z = -2; z <= 2; z++) {
                    tunnel.set(x, y, z, Blocks.DEEPSLATE.defaultBlockState());
                }
            }
        }
        // Carve 1x2 northbound tunnel up to z=0 (z=-1 is solid face ahead, z=+1 is open behind)
        tunnel.set(0, -55, 0, Blocks.AIR.defaultBlockState());
        tunnel.set(0, -54, 0, Blocks.AIR.defaultBlockState());
        tunnel.set(0, -55, 1, Blocks.AIR.defaultBlockState());
        tunnel.set(0, -54, 1, Blocks.AIR.defaultBlockState());
        var northCands = baritone.process.human.AutoTorchProcess.findNaturalPlacementCandidates(
                tunnel.toBsi(), new BlockPos(0, -55, 0), net.minecraft.core.Direction.NORTH);
        assertFalse("Must find torch candidates in 1x2 tunnel", northCands.isEmpty());
        assertNotEquals("Must NEVER place first-choice torch on forward NORTH mining face!",
                new BlockPos(0, -54, -1), northCands.get(0).supportBlock);
        assertEquals("First choice heading NORTH must be the traversed floor behind the player (z=+1)!",
                new BlockPos(0, -55, 1), northCands.get(0).placeAt);
        assertEquals("Second choice heading NORTH must be the right side wall behind player eyes (z=+1)!",
                new BlockPos(1, -54, 1), northCands.get(1).supportBlock);
        var filteredCands = baritone.process.human.AutoTorchProcess.filterBlockedPositions(
                northCands, Set.of(new BlockPos(0, -54, 0)));
        assertTrue("Recently broken eye-level torch tile must be excluded from retry candidates!",
                filteredCands.stream().noneMatch(c -> c.placeAt.equals(new BlockPos(0, -54, 0))));

        // 5. FurnaceManager with 1 coal + 4 raw logs must use 1 furnace (1 coal) instead of burning raw logs in furnace #2!
        List<baritone.process.craft.FurnaceManager.FurnaceSlotInfo> twoF = List.of(
                new baritone.process.craft.FurnaceManager.FurnaceSlotInfo(new BlockPos(0, -54, 0), baritone.process.craft.WorkstationKind.FURNACE),
                new baritone.process.craft.FurnaceManager.FurnaceSlotInfo(new BlockPos(1, -54, 0), baritone.process.craft.WorkstationKind.FURNACE)
        );
        Map<net.minecraft.world.item.Item, Integer> oneCoalAndLogs = new LinkedHashMap<>();
        oneCoalAndLogs.put(Items.COAL, 1);
        oneCoalAndLogs.put(Items.OAK_LOG, 4);
        var noRawLogSplit = baritone.process.craft.FurnaceManager.splitBatchAcrossFurnaces(
                twoF, baritone.process.craft.RecipeKind.SMELT, 4, oneCoalAndLogs, 2);
        assertEquals("Must use 1 furnace with 1 coal rather than burning raw logs in a 2nd furnace", 1, noRawLogSplit.size());

        // 6. Underground with 1 coal, 6 planks, 1 torch -> craft 4 torches instead of returning to surface!
        DiamondLoopPlanner.Config cfg = DiamondLoopPlanner.Config.defaults();
        Map<net.minecraft.world.entity.EquipmentSlot, ItemStack> worn = new EnumMap<>(net.minecraft.world.entity.EquipmentSlot.class);
        List<ItemStack> inv = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        inv.set(0, new ItemStack(Items.CRAFTING_TABLE, 1));
        inv.set(1, new ItemStack(Items.FURNACE, 2));
        inv.set(2, new ItemStack(Items.DIAMOND_PICKAXE, 1));
        inv.set(3, new ItemStack(Items.DIAMOND_SWORD, 1));
        inv.set(4, new ItemStack(Items.OAK_PLANKS, 6));
        inv.set(5, new ItemStack(Items.COOKED_BEEF, 4));
        inv.set(6, new ItemStack(Items.TORCH, 1));
        inv.set(7, new ItemStack(Items.COAL, 1));
        inv.set(8, new ItemStack(Items.DIAMOND, 7));
        var dTorch = DiamondLoopPlanner.decide(SurvivalInventorySnapshot.from(inv, new ItemStack(Items.SHIELD, 1), worn),
                DiamondLoopPlanner.WorldContext.of(-54, false), cfg);
        assertEquals("Must craft torches from 1 coal underground instead of returning to surface!",
                DiamondLoopPlanner.ActionType.CRAFT, dTorch.action());
        assertEquals(Items.TORCH, dTorch.item());

        // 7. Unarmored with 7 diamonds -> craft Diamond Leggings immediately instead of walking around naked!
        inv.set(6, new ItemStack(Items.TORCH, 16));
        var dLegs = DiamondLoopPlanner.decide(SurvivalInventorySnapshot.from(inv, new ItemStack(Items.SHIELD, 1), worn),
                DiamondLoopPlanner.WorldContext.of(-54, false), cfg);
        assertEquals("Must craft Diamond Leggings immediately with 7 diamonds instead of staying unarmored!",
                Items.DIAMOND_LEGGINGS, dLegs.item());

        // 8. Skeleton at 7.1m behind a corner (hasLineOfSight=false) must STILL block COMBAT_EAT!
        var cornerSkeleton = new baritone.process.combat.TargetSnapshot(
                100, new net.minecraft.world.phys.Vec3(7.1, -48, 0), new net.minecraft.world.phys.Vec3(7.1, -46.5, 0),
                net.minecraft.world.phys.Vec3.ZERO, 7.1, 1.99, 20.0f, 20.0f, false,
                0.0f, false, false, true, false, false,
                java.util.EnumSet.of(baritone.process.combat.ThreatTrait.RANGED, baritone.process.combat.ThreatTrait.UNDEAD)
        );
        assertEquals("Must retreat rather than COMBAT_EAT when a Skeleton is only 7.1m away even momentarily behind cover!",
                baritone.process.combat.CombatTactics.Tactic.TACTICAL_RETREAT,
                baritone.process.combat.CombatTactics.chooseTactic(
                        null, cornerSkeleton, List.of(cornerSkeleton),
                        4.0f, 20.0f, 17, 7.0f, true, false, true, true, false, false, 3.0, true, false));
    }

    @Test
    public void workstationNonInteractiveSupportAndDiamondPokeHoleSafety() {
        // 1. WorkstationSession must reject Furnaces & Crafting Tables as placement support faces
        //    (so placing Furnace #2 stacks against the solid tunnel wall instead of opening Furnace #1's GUI!)
        assertFalse("Must reject FURNACE as right-click placement support",
                baritone.process.craft.WorkstationSession.isNonInteractiveSupport(Blocks.FURNACE.defaultBlockState()));
        assertFalse("Must reject CRAFTING_TABLE as right-click placement support",
                baritone.process.craft.WorkstationSession.isNonInteractiveSupport(Blocks.CRAFTING_TABLE.defaultBlockState()));
        assertTrue("Must accept DEEPSLATE as placement support",
                baritone.process.craft.WorkstationSession.isNonInteractiveSupport(Blocks.DEEPSLATE.defaultBlockState()));
        assertTrue("Must accept STONE as placement support",
                baritone.process.craft.WorkstationSession.isNonInteractiveSupport(Blocks.STONE.defaultBlockState()));

        // 2. SafeBranchMineController identifies 4-block poke-hole stations along straight legs (skipping hub/corners)
        baritone.process.diamond.SafeBranchMineController ctrl = new baritone.process.diamond.SafeBranchMineController();
        BlockPos origin = new BlockPos(100, -54, 0);
        BlockPos wp1 = ctrl.nextBranchWaypoint(origin, -54, 10, 48, false, false); // hub (110, -54, 0)
        assertEquals(new BlockPos(110, -54, 0), wp1);
        assertFalse("Main gallery hub must not trigger poke-hole", ctrl.isAtPokeStation(wp1));
        BlockPos wp2 = ctrl.nextBranchWaypoint(wp1, -54, 10, 48, false, false); // SIDE_BRANCH_OUT -> (110, -54, 8)
        assertEquals(new BlockPos(110, -54, 8), wp2);
        assertTrue("First 4-block station along straight branch leg must trigger poke-hole!", ctrl.isAtPokeStation(new BlockPos(110, -54, 4)));
        assertTrue("Second 4-block station (wp2) must also trigger poke-hole!", ctrl.isAtPokeStation(wp2));
        assertFalse("Intermediate non-multiple-of-4 tile must not trigger poke-hole", ctrl.isAtPokeStation(new BlockPos(110, -54, 6)));
        assertFalse("Final turn corner (dist=48) must not trigger poke-hole", ctrl.isAtPokeStation(new BlockPos(110, -54, 48)));
        assertEquals("Poke axis must be perpendicular to Z branch leg (+X)", 1, Math.abs(ctrl.pokeAxisX()));
        assertEquals(0, ctrl.pokeAxisZ());

        // 3. DiamondLoopProcess.isSafePokeBlock accepts solid deepslate and rejects lava/water/gravel/bedrock
        InMemoryTestWorld rock = new InMemoryTestWorld();
        for (int x = -2; x <= 4; x++) {
            for (int y = -56; y <= -50; y++) {
                for (int z = -2; z <= 2; z++) {
                    rock.set(x, y, z, Blocks.DEEPSLATE.defaultBlockState());
                }
            }
        }
        assertTrue("Solid dry deepslate must be safe to poke",
                baritone.process.DiamondLoopProcess.isSafePokeBlock(rock.toBsi(), new BlockPos(1, -53, 0)));
        rock.set(2, -53, 0, Blocks.LAVA.defaultBlockState());
        assertFalse("Block adjacent to lava must NEVER be poked",
                baritone.process.DiamondLoopProcess.isSafePokeBlock(rock.toBsi(), new BlockPos(1, -53, 0)));
        rock.set(2, -53, 0, Blocks.WATER.defaultBlockState());
        assertFalse("Block adjacent to water must NEVER be poked",
                baritone.process.DiamondLoopProcess.isSafePokeBlock(rock.toBsi(), new BlockPos(1, -53, 0)));
        rock.set(2, -53, 0, Blocks.DEEPSLATE.defaultBlockState());
        rock.set(1, -52, 0, Blocks.GRAVEL.defaultBlockState());
        assertFalse("Block under falling gravel must NEVER be poked",
                baritone.process.DiamondLoopProcess.isSafePokeBlock(rock.toBsi(), new BlockPos(1, -53, 0)));
        rock.set(1, -52, 0, Blocks.DEEPSLATE.defaultBlockState());
        rock.set(1, -53, 0, Blocks.BEDROCK.defaultBlockState());
        assertFalse("Bedrock must NEVER be poked",
                baritone.process.DiamondLoopProcess.isSafePokeBlock(rock.toBsi(), new BlockPos(1, -53, 0)));

        // 4. SafeBranchMineController.nextStairWaypoint must NOT falsely mark a Y=-54 waypoint reached while still at Y=-52!
        baritone.process.diamond.SafeBranchMineController stairCtrl = new baritone.process.diamond.SafeBranchMineController();
        BlockPos s1 = stairCtrl.nextStairWaypoint(new BlockPos(180, -52, -150), -54, false, false);
        assertEquals("Exact 1:1 diagonal step down 2 blocks to Y=-54", new BlockPos(182, -54, -150), s1);
        // Moving horizontally 1 block at Y=-52 without descending must KEEP the same target waypoint (not push it forward!)
        BlockPos s2 = stairCtrl.nextStairWaypoint(new BlockPos(181, -52, -150), -54, false, false);
        assertEquals("Must not advance stair waypoint horizontally while still 2 blocks above targetY!", s1, s2);

        // 5. SafeBranchMineController.pivotGallery90 must choose a FRESH direction rather than reversing into already-mined lanes!
        baritone.process.diamond.SafeBranchMineController pivotCtrl = new baritone.process.diamond.SafeBranchMineController();
        // Simulate mining lanes along +X (dir 0) at x=10, 20, 30 across z=0..48
        pivotCtrl.nextBranchWaypoint(new BlockPos(0, -54, 0), -54, 10, 48, false, false);
        for (int x : new int[]{10, 20, 30}) {
            for (int z = 0; z <= 48; z += 4) {
                pivotCtrl.nextBranchWaypoint(new BlockPos(x, -54, z), -54, 10, 48, false, false);
            }
        }
        // Trigger 3 consecutive hazard aborts at (30, -54, 48) -> must pivot into fresh rock (+Z or -Z), NEVER -X (x=20,10)!
        pivotCtrl.nextBranchWaypoint(new BlockPos(30, -54, 48), -54, 10, 48, false, true);
        pivotCtrl.nextBranchWaypoint(new BlockPos(30, -54, 48), -54, 10, 48, false, true);
        pivotCtrl.nextBranchWaypoint(new BlockPos(30, -54, 48), -54, 10, 48, false, true);
        assertNotEquals("Pivot must NEVER reverse gallery into -X already-mined lanes!", -1, pivotCtrl.galleryDirX());

        // 6. DiamondLoopPlanner with Diamond Pickaxe + Diamond Sword + 18 torches + 0 wood underground must KEEP mining diamonds!
        DiamondLoopPlanner.Config cfg = DiamondLoopPlanner.Config.defaults();
        Map<net.minecraft.world.entity.EquipmentSlot, ItemStack> worn = new EnumMap<>(net.minecraft.world.entity.EquipmentSlot.class);
        List<ItemStack> inv = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        inv.set(0, new ItemStack(Items.CRAFTING_TABLE, 1));
        inv.set(1, new ItemStack(Items.FURNACE, 2));
        inv.set(2, new ItemStack(Items.DIAMOND_PICKAXE, 1));
        inv.set(3, new ItemStack(Items.DIAMOND_SWORD, 1));
        inv.set(4, new ItemStack(Items.COOKED_BEEF, 4));
        inv.set(5, new ItemStack(Items.TORCH, 18));
        var dNoSurfaceTrip = DiamondLoopPlanner.decide(SurvivalInventorySnapshot.from(inv, new ItemStack(Items.SHIELD, 1), worn),
                DiamondLoopPlanner.WorldContext.of(-54, false), cfg);
        assertEquals("Must stay at Y=-54 with 0 wood when holding Diamond Pickaxe + Diamond Sword + 18 torches!",
                DiamondLoopPlanner.ActionType.MINE_DIAMONDS, dNoSurfaceTrip.action());

        // 7. Underground drop collection must allow tunneling for valuable ore drops (e.g. diamonds/raw iron inside 1x1 poke-holes)
        //    so pre-dispatch drop sweeping never blacklists reachable poke-hole diamonds, while never tunneling on surface or for cobble.
        assertTrue("Must tunnel for underground DIAMOND drop inside poke-hole",
                baritone.process.DiamondLoopProcess.shouldTunnelForDrop(false, Items.DIAMOND));
        assertTrue("Must tunnel for underground RAW_IRON drop inside poke-hole",
                baritone.process.DiamondLoopProcess.shouldTunnelForDrop(false, Items.RAW_IRON));
        assertFalse("Must NOT tunnel on surface for drops",
                baritone.process.DiamondLoopProcess.shouldTunnelForDrop(true, Items.DIAMOND));
        assertFalse("Must NOT tunnel underground for plain cobblestone",
                baritone.process.DiamondLoopProcess.shouldTunnelForDrop(false, Items.COBBLESTONE));

        // 8. CraftingDriver.computeSafeBatchSize must respect concrete single-item-per-cell stacking for tag recipes
        //    (e.g. mixed birch_planks + oak_planks crafting 2 batches of sticks must NOT try batchSize=2 when only 1 birch + 3 oak exist!)
        baritone.process.craft.RecipeCatalog catalog = baritone.process.craft.RecipeCatalog.getInstance();
        baritone.process.craft.RecipeEntry stickRecipe = catalog.recipesForOutput(Items.STICK).stream()
                .filter(r -> r.gridSlots().stream().anyMatch(s -> s != null && s.accepts(Items.OAK_PLANKS)))
                .findFirst().orElseThrow();
        List<ItemStack> mixed1And3 = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        mixed1And3.set(9, new ItemStack(Items.BIRCH_PLANKS, 1));
        mixed1And3.set(29, new ItemStack(Items.OAK_PLANKS, 3));
        assertEquals("1 birch + 3 oak planks can only fill 2 stick cells with batchSize=1 per pass (cannot stack birch+oak in one cell!)",
                1, baritone.process.craft.CraftingDriver.computeSafeBatchSize(stickRecipe, 2, mixed1And3));

        List<ItemStack> mixed1And5 = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        mixed1And5.set(9, new ItemStack(Items.BIRCH_PLANKS, 1));
        mixed1And5.set(29, new ItemStack(Items.OAK_PLANKS, 5));
        assertEquals("1 birch + 5 oak planks CAN fill 2 stick cells with batchSize=2 using oak_planks",
                2, baritone.process.craft.CraftingDriver.computeSafeBatchSize(stickRecipe, 2, mixed1And5));

        // 9. SafeBranchMineController must NEVER spin infinitely when hazardAhead is true in all 4 directions
        //    at the exact same spot (e.g. descending under a river/lake or surrounded by aquifer water),
        //    and HumanResourceScanner.hasWaterAhead must ignore overhead water above a solid roof (dy = +2)!
        baritone.process.diamond.SafeBranchMineController spinCtrl = new baritone.process.diamond.SafeBranchMineController();
        BlockPos stuckPos = new BlockPos(104, 51, -62);
        BlockPos after4 = null;
        for (int i = 0; i < 4; i++) {
            after4 = spinCtrl.nextStairWaypoint(stuckPos, 16, false, true);
        }
        BlockPos tick5 = spinCtrl.nextStairWaypoint(stuckPos, 16, false, true);
        BlockPos tick6 = spinCtrl.nextStairWaypoint(stuckPos, 16, false, true);
        assertEquals("After checking all 4 cardinal directions at same spot, stair waypoint must stabilize instead of spinning every tick!",
                after4, tick5);
        assertEquals("Stair waypoint must remain committed while hazardAhead stays true in all 4 dirs!",
                after4, tick6);

        InMemoryTestWorld lakeRoof = new InMemoryTestWorld();
        for (int x = 0; x <= 6; x++) {
            for (int z = -2; z <= 2; z++) {
                lakeRoof.set(x, 50, z, Blocks.STONE.defaultBlockState());
                lakeRoof.set(x, 51, z, Blocks.STONE.defaultBlockState());
                lakeRoof.set(x, 52, z, Blocks.STONE.defaultBlockState());
                lakeRoof.set(x, 53, z, Blocks.WATER.defaultBlockState()); // overhead lake at dy = +2
            }
        }
        assertFalse("Overhead water above solid ceiling (dy=+2) must NOT trigger hasWaterAhead!",
                baritone.process.diamond.HumanResourceScanner.hasWaterAhead(lakeRoof.toBsi(), new BlockPos(0, 51, 0), 1, 0, 4));
        lakeRoof.set(2, 51, 0, Blocks.WATER.defaultBlockState()); // flooded cave at feet level (dy = 0)
        assertTrue("Water at tunnel level (dy=0) MUST still trigger hasWaterAhead!",
                baritone.process.diamond.HumanResourceScanner.hasWaterAhead(lakeRoof.toBsi(), new BlockPos(0, 51, 0), 1, 0, 4));

        // 10. SafeBranchMineController re-anchoring after resetBranch() must pick a fresh direction instead of
        //     cross-hatching back across already-mined lanes!
        baritone.process.diamond.SafeBranchMineController reanchorCtrl = new baritone.process.diamond.SafeBranchMineController();
        // Record previously mined box along +X (x=10..30, z=0..48)
        reanchorCtrl.nextBranchWaypoint(new BlockPos(0, -54, 0), -54, 10, 48, false, false);
        for (int x : new int[]{10, 20, 30}) {
            for (int z = 0; z <= 48; z += 4) {
                reanchorCtrl.nextBranchWaypoint(new BlockPos(x, -54, z), -54, 10, 48, false, false);
            }
        }
        // Reset branch (simulating mid-run iron/surface detour) and re-anchor at (0, -54, 0) where +X is already mined:
        reanchorCtrl.resetBranch();
        reanchorCtrl.nextBranchWaypoint(new BlockPos(0, -54, 0), -54, 10, 48, false, false);
        assertNotEquals("Re-anchored gallery must NOT cross-hatch back into already-mined +X box!",
                1, reanchorCtrl.galleryDirX());

        // 11. WorkstationSession.isToolBlockedByItemSaver must flag worn <= threshold tools when itemSaver=true
        //     so furnace reclamation never mistakes a blocked pickaxe for a usable one (which destroys the furnace!).
        ItemStack wornIronPick10 = new ItemStack(Items.IRON_PICKAXE, 1);
        wornIronPick10.setDamageValue(wornIronPick10.getMaxDamage() - 10);
        assertTrue("10-dur iron pickaxe must be detected as blocked when itemSaver=true, threshold=10",
                baritone.process.craft.WorkstationSession.isToolBlockedByItemSaver(wornIronPick10, true, 10));
        assertFalse("10-dur iron pickaxe must be usable when itemSaver=false",
                baritone.process.craft.WorkstationSession.isToolBlockedByItemSaver(wornIronPick10, false, 10));

        // 12. DiamondLoopPlanner with 4 iron + 4 sticks + 1 plank + 9 torches underground (even if IRON_PICKAXE is
        //     briefly on placement cooldown) must NOT trigger RETURN_TO_SURFACE!
        List<ItemStack> invSticksAndIron = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        invSticksAndIron.set(0, new ItemStack(Items.CRAFTING_TABLE, 1));
        invSticksAndIron.set(1, new ItemStack(Items.FURNACE, 2));
        invSticksAndIron.set(2, new ItemStack(Items.IRON_PICKAXE, 1));
        invSticksAndIron.set(3, new ItemStack(Items.STONE_SWORD, 1));
        invSticksAndIron.set(4, new ItemStack(Items.COOKED_BEEF, 4));
        invSticksAndIron.set(5, new ItemStack(Items.TORCH, 9));
        invSticksAndIron.set(6, new ItemStack(Items.IRON_INGOT, 4));
        invSticksAndIron.set(7, new ItemStack(Items.STICK, 4));
        invSticksAndIron.set(8, new ItemStack(Items.SPRUCE_PLANKS, 1));
        var dNoClimbWithSticks = DiamondLoopPlanner.decide(
                SurvivalInventorySnapshot.from(invSticksAndIron, new ItemStack(Items.SHIELD, 1), worn),
                DiamondLoopPlanner.WorldContext.of(-54, false),
                cfg
        );
        assertEquals("With 4 sticks + 9 torches + healthy iron pick at Y=-54, must keep mining diamonds instead of climbing!",
                DiamondLoopPlanner.ActionType.MINE_DIAMONDS, dNoClimbWithSticks.action());

        // 13. Movement.isSelfSnaggingHazard must identify cave/terrain partial-hitbox obstacles that wedge
        //     the player inside src (pointed_dripstone, amethyst_cluster, cobweb) without touching normal blocks!
        assertTrue("POINTED_DRIPSTONE at player feet must be cleared before walking",
                baritone.pathing.movement.Movement.isSelfSnaggingHazard(Blocks.POINTED_DRIPSTONE.defaultBlockState()));
        assertTrue("AMETHYST_CLUSTER at player feet must be cleared before walking",
                baritone.pathing.movement.Movement.isSelfSnaggingHazard(Blocks.AMETHYST_CLUSTER.defaultBlockState()));
        assertTrue("COBWEB at player feet must be cleared before walking",
                baritone.pathing.movement.Movement.isSelfSnaggingHazard(Blocks.COBWEB.defaultBlockState()));
        assertFalse("AIR must never be flagged as snagging hazard",
                baritone.pathing.movement.Movement.isSelfSnaggingHazard(Blocks.AIR.defaultBlockState()));
        assertFalse("LADDER must never be flagged as snagging hazard",
                baritone.pathing.movement.Movement.isSelfSnaggingHazard(Blocks.LADDER.defaultBlockState()));
        assertFalse("STONE_SLAB must never be flagged as snagging hazard",
                baritone.pathing.movement.Movement.isSelfSnaggingHazard(Blocks.STONE_SLAB.defaultBlockState()));

        // 14. WorkstationSession.chooseOpenApproachGoal must NOT return an already-satisfied GoalNear(pos, 2)
        //     when standing 1-2 blocks away behind a stair corner with occluded line-of-sight!
        BlockPos occludedFurnace = new BlockPos(72, 17, -306);
        baritone.api.utils.BetterBlockPos stairFeet = new baritone.api.utils.BetterBlockPos(72, 18, -305);
        baritone.api.pathing.goals.Goal approachGoal =
                baritone.process.craft.WorkstationSession.chooseOpenApproachGoal(stairFeet, occludedFurnace);
        assertFalse("Approach goal for occluded furnace at distSq=2 must NOT already be satisfied at stairFeet!",
                approachGoal.isInGoal(stairFeet.x, stairFeet.y, stairFeet.z));
        baritone.api.utils.BetterBlockPos adjFeet = new baritone.api.utils.BetterBlockPos(72, 17, -305);
        baritone.api.pathing.goals.Goal adjGoal =
                baritone.process.craft.WorkstationSession.chooseOpenApproachGoal(adjFeet, occludedFurnace);
        assertFalse("Approach goal for occluded furnace when already adjacent must move to another neighbor!",
                adjGoal.isInGoal(adjFeet.x, adjFeet.y, adjFeet.z));

        // 15. Underground needWood at Y=45..51 (onSurface=false) must STILL return RETURN_TO_SURFACE
        //     instead of switching to surface GATHER_WOOD (allowBreak=false) and yo-yo oscillating Y=44 <-> Y=51!
        List<ItemStack> noWoodStairInv = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        noWoodStairInv.set(0, new ItemStack(Items.CRAFTING_TABLE, 1));
        noWoodStairInv.set(1, new ItemStack(Items.FURNACE, 1));
        noWoodStairInv.set(2, new ItemStack(Items.COOKED_BEEF, 4));
        noWoodStairInv.set(3, new ItemStack(Items.OAK_PLANKS, 1));
        var dUndergroundY48 = DiamondLoopPlanner.decide(
                SurvivalInventorySnapshot.from(noWoodStairInv, new ItemStack(Items.SHIELD, 1), worn),
                DiamondLoopPlanner.WorldContext.of(48, false),
                cfg
        );
        assertEquals("Underground at Y=48 (onSurface=false) needing wood must RETURN_TO_SURFACE, never GATHER_WOOD!",
                DiamondLoopPlanner.ActionType.RETURN_TO_SURFACE, dUndergroundY48.action());

        // 16. Healthy diamond pickaxe (dur=80) + diamond sword + 15 torches + 1 plank at Y=-54
        //     must stay at Y=-54 mining the last diamonds instead of climbing 120 blocks to the surface!
        List<ItemStack> diaPick80Inv = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        ItemStack diaPick80 = new ItemStack(Items.DIAMOND_PICKAXE, 1);
        diaPick80.setDamageValue(diaPick80.getMaxDamage() - 80);
        diaPick80Inv.set(0, diaPick80);
        diaPick80Inv.set(1, new ItemStack(Items.DIAMOND_SWORD, 1));
        diaPick80Inv.set(2, new ItemStack(Items.CRAFTING_TABLE, 1));
        diaPick80Inv.set(3, new ItemStack(Items.FURNACE, 1));
        diaPick80Inv.set(4, new ItemStack(Items.COOKED_BEEF, 4));
        diaPick80Inv.set(5, new ItemStack(Items.TORCH, 15));
        diaPick80Inv.set(6, new ItemStack(Items.OAK_PLANKS, 1));
        diaPick80Inv.set(7, new ItemStack(Items.DIAMOND, 2));
        var dDia80 = DiamondLoopPlanner.decide(
                SurvivalInventorySnapshot.from(diaPick80Inv, new ItemStack(Items.SHIELD, 1), worn),
                DiamondLoopPlanner.WorldContext.of(-54, false),
                cfg
        );
        assertEquals("Healthy diamond pickaxe (80 dur) + diamond sword + 15 torches must keep MINE_DIAMONDS at Y=-54!",
                DiamondLoopPlanner.ActionType.MINE_DIAMONDS, dDia80.action());

        // 17. DiamondLoopProcess.evaluateSurfaceState must NOT flip underground -> surface mid-pillar jump
        //     (!onGround) or while still inside a 2-walled pit/trench below Y=63 (prevents Y=59<->Y=60 pit trap!).
        assertFalse("Mid-pillar airborne tick at Y=60 must NOT flip underground -> surface!",
                baritone.process.DiamondLoopProcess.evaluateSurfaceState(false, 60, false, true, true, 15, 2));
        assertFalse("Still inside 2-walled dirt trench at Y=60 must stay underground until stepping onto open ground!",
                baritone.process.DiamondLoopProcess.evaluateSurfaceState(false, 60, true, true, true, 15, 2));
        assertTrue("Landing on open surface grass (Y=62, 0 eye walls, canSeeSky, onGround) must flip to surface!",
                baritone.process.DiamondLoopProcess.evaluateSurfaceState(false, 62, true, true, true, 15, 0));
        assertTrue("Jumping while already on surface (prevSurfaceState=true) must stay on surface!",
                baritone.process.DiamondLoopProcess.evaluateSurfaceState(true, 64, false, true, true, 15, 0));

        // 18. DiamondLoopProcess.shouldUseSurfaceEntryAnchor must NOT reuse surfaceEntryPos when the player
        //     is already within 4 blocks underneath it in a pit (would immediately report "All done. At GoalNear"!).
        assertFalse("Standing 3 blocks directly underneath surfaceEntryPos must staircase up/out instead of GoalNear(entry)!",
                baritone.process.DiamondLoopProcess.shouldUseSurfaceEntryAnchor(
                        new baritone.api.utils.BetterBlockPos(11, 61, -29),
                        new BlockPos(11, 64, -29)));
        assertTrue("Standing 40 blocks underground near surfaceEntryPos should still route back toward entry!",
                baritone.process.DiamondLoopProcess.shouldUseSurfaceEntryAnchor(
                        new baritone.api.utils.BetterBlockPos(11, 16, -29),
                        new BlockPos(11, 64, -29)));

        // 19. Behind solid cave cover at 12.5m from a Skeleton (hasLineOfSight=false), the player must
        //     be allowed to COMBAT_EAT / hold cover instead of sprinting back out past the Skeleton!
        var walledSkeleton = new baritone.process.combat.TargetSnapshot(
                101, new net.minecraft.world.phys.Vec3(12.5, 56, 0), new net.minecraft.world.phys.Vec3(12.5, 57.5, 0),
                net.minecraft.world.phys.Vec3.ZERO, 12.5, 1.99, 20.0f, 20.0f, false,
                0.0f, false, false, true, false, false,
                java.util.EnumSet.of(baritone.process.combat.ThreatTrait.RANGED, baritone.process.combat.ThreatTrait.UNDEAD)
        );
        assertTrue("Skeleton 12.5m away with no LOS must count as safely behind cover!",
                baritone.process.CombatProcess.isSafelyBehindCover(List.of(walledSkeleton), 12.0));
        assertEquals("At 7 HP behind a solid cave wall 12.5m from a Skeleton, must COMBAT_EAT to heal!",
                baritone.process.combat.CombatTactics.Tactic.COMBAT_EAT,
                baritone.process.combat.CombatTactics.chooseTactic(
                        null, walledSkeleton, List.of(walledSkeleton),
                        7.0f, 20.0f, 16, 10.0f, true, false, true, true, false, false, 3.0, true, false));

        // 20. Tactical retreat MUST raise shield proactively when a Skeleton is actively drawing its bow
        //     with LOS (even before the arrow leaves the bow!), and MUST detect dead-end retreat U-turns!
        var aimingSkeleton = new baritone.process.combat.TargetSnapshot(
                102, new net.minecraft.world.phys.Vec3(148, 16, -200), new net.minecraft.world.phys.Vec3(148, 17.5, -200),
                net.minecraft.world.phys.Vec3.ZERO, 6.4, 1.99, 20.0f, 20.0f, true,
                0.0f, false, false, true, true, true,
                java.util.EnumSet.of(baritone.process.combat.ThreatTrait.RANGED, baritone.process.combat.ThreatTrait.UNDEAD)
        );
        assertNotNull("Aiming Skeleton with LOS at 6.4m must trigger proactive shield block during retreat!",
                baritone.process.CombatProcess.findImminentShieldTarget(List.of(aimingSkeleton), null));
        List<baritone.api.utils.BetterBlockPos> uTurnPath = List.of(
                new baritone.api.utils.BetterBlockPos(159, 20, -198),
                new baritone.api.utils.BetterBlockPos(156, 19, -198),
                new baritone.api.utils.BetterBlockPos(152, 18, -198)
        );
        assertTrue("Dead-end retreat path walking from 11.8m right back into 4.5m of a Skeleton must be detected!",
                baritone.process.CombatProcess.doesRetreatPathWalkIntoThreat(
                        uTurnPath, 0, new net.minecraft.world.phys.Vec3(159.5, 20, -197.5), List.of(aimingSkeleton)));

        // 21. With minIronPickaxesBeforeDeep=3 at Y=16, must craft 3rd iron pickaxe BEFORE descending or
        //     spending iron on iron sword; and must NOT descend to Y=-54 empty-handed on torches/logs!
        DiamondLoopPlanner.Config cfg3Picks = new DiamondLoopPlanner.Config(
                -54, 16, true, 3, true, true, true, 68, 2, 36, 8, 24, 7, 3, 0);
        List<ItemStack> twoPicksInv = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        ItemStack pick1 = new ItemStack(Items.IRON_PICKAXE, 1);
        pick1.setDamageValue(70); // 180 dur
        twoPicksInv.set(0, pick1);
        twoPicksInv.set(1, new ItemStack(Items.IRON_PICKAXE, 1)); // 250 dur -> 430 < 620
        twoPicksInv.set(2, new ItemStack(Items.STONE_SWORD, 1));
        twoPicksInv.set(3, new ItemStack(Items.CRAFTING_TABLE, 1));
        twoPicksInv.set(4, new ItemStack(Items.FURNACE, 1));
        twoPicksInv.set(5, new ItemStack(Items.COOKED_BEEF, 8));
        twoPicksInv.set(6, new ItemStack(Items.TORCH, 24));
        twoPicksInv.set(7, new ItemStack(Items.OAK_LOG, 10));
        twoPicksInv.set(8, new ItemStack(Items.IRON_INGOT, 4));
        var d3rdPick = DiamondLoopPlanner.decide(
                SurvivalInventorySnapshot.from(twoPicksInv, new ItemStack(Items.SHIELD, 1), Collections.emptyMap()),
                DiamondLoopPlanner.WorldContext.of(16, false),
                cfg3Picks
        );
        assertEquals("With 2 iron picks (430 dur) + 4 iron ingots at Y=16, must craft 3rd iron pickaxe first!",
                Items.IRON_PICKAXE, d3rdPick.item());

        List<ItemStack> lowTorchY16Inv = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        lowTorchY16Inv.set(0, new ItemStack(Items.IRON_PICKAXE, 1));
        lowTorchY16Inv.set(1, new ItemStack(Items.IRON_PICKAXE, 1));
        lowTorchY16Inv.set(2, new ItemStack(Items.IRON_PICKAXE, 1));
        lowTorchY16Inv.set(3, new ItemStack(Items.STONE_SWORD, 1));
        lowTorchY16Inv.set(4, new ItemStack(Items.CRAFTING_TABLE, 1));
        lowTorchY16Inv.set(5, new ItemStack(Items.FURNACE, 1));
        lowTorchY16Inv.set(6, new ItemStack(Items.COOKED_BEEF, 8));
        lowTorchY16Inv.set(7, new ItemStack(Items.TORCH, 10));
        lowTorchY16Inv.set(8, new ItemStack(Items.OAK_PLANKS, 3));
        var dRestockBeforeDeep = DiamondLoopPlanner.decide(
                SurvivalInventorySnapshot.from(lowTorchY16Inv, new ItemStack(Items.SHIELD, 1), Collections.emptyMap()),
                DiamondLoopPlanner.WorldContext.of(16, false),
                cfg3Picks
        );
        assertEquals("At Y=16 with only 10 torches and 0 logs/coal, must restock at surface instead of descending!",
                DiamondLoopPlanner.ActionType.RETURN_TO_SURFACE, dRestockBeforeDeep.action());

        // 22. Holding 3 iron ingots + 2 sticks (0 planks -> woodPlankEquivalent == 1!) at Y=-54 with worn pick
        //     must immediately craft IRON_PICKAXE instead of bare-fist climbing 60 blocks!
        //     Conversely, 0 sticks + 1 plank CANNOT craft sticks (must not attempt impossible craft).
        List<ItemStack> sticksOnlyIronInv = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        sticksOnlyIronInv.set(0, new ItemStack(Items.CRAFTING_TABLE, 1));
        sticksOnlyIronInv.set(1, new ItemStack(Items.FURNACE, 1));
        sticksOnlyIronInv.set(2, new ItemStack(Items.IRON_SWORD, 1));
        sticksOnlyIronInv.set(3, new ItemStack(Items.COOKED_BEEF, 6));
        sticksOnlyIronInv.set(4, new ItemStack(Items.TORCH, 16));
        sticksOnlyIronInv.set(5, new ItemStack(Items.IRON_INGOT, 3));
        sticksOnlyIronInv.set(6, new ItemStack(Items.STICK, 2));
        SurvivalInventorySnapshot sticksOnlySnap = SurvivalInventorySnapshot.from(
                sticksOnlyIronInv, new ItemStack(Items.SHIELD, 1), Collections.emptyMap());
        assertTrue("2 sticks with 0 planks must satisfy canSupplySticks(2)!", sticksOnlySnap.canSupplySticks(2));
        var dCraftFromSticks = DiamondLoopPlanner.decide(
                sticksOnlySnap, DiamondLoopPlanner.WorldContext.of(-54, false), cfg);
        assertEquals("With 3 iron + 2 sticks (0 planks) and no pickaxe, must craft IRON_PICKAXE!",
                Items.IRON_PICKAXE, dCraftFromSticks.item());

        List<ItemStack> singlePlankInv = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        singlePlankInv.set(0, new ItemStack(Items.OAK_PLANKS, 1));
        SurvivalInventorySnapshot singlePlankSnap = SurvivalInventorySnapshot.from(
                singlePlankInv, ItemStack.EMPTY, Collections.emptyMap());
        assertFalse("0 sticks + 1 single plank cannot craft sticks!", singlePlankSnap.canSupplySticks(1));

        // 23. When already holding 23 torches on the surface (only 1 short of 24), charcoal smelt batch
        //     must be small (2) instead of blowing 10 logs on 40 unnecessary torches!
        List<ItemStack> almostEnoughTorches = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        almostEnoughTorches.set(0, new ItemStack(Items.CRAFTING_TABLE, 1));
        almostEnoughTorches.set(1, new ItemStack(Items.FURNACE, 2));
        almostEnoughTorches.set(2, new ItemStack(Items.DIAMOND_PICKAXE, 1));
        almostEnoughTorches.set(3, new ItemStack(Items.DIAMOND_SWORD, 1));
        almostEnoughTorches.set(4, new ItemStack(Items.COOKED_BEEF, 8));
        almostEnoughTorches.set(5, new ItemStack(Items.OAK_LOG, 17));
        almostEnoughTorches.set(6, new ItemStack(Items.TORCH, 23));
        var dSmallCharcoal = DiamondLoopPlanner.decide(
                SurvivalInventorySnapshot.from(almostEnoughTorches, new ItemStack(Items.SHIELD, 1), Collections.emptyMap()),
                DiamondLoopPlanner.WorldContext.of(70, true),
                cfg
        );
        assertEquals("Should smelt CHARCOAL for 1-torch shortfall on surface",
                Items.CHARCOAL, dSmallCharcoal.item());
        assertTrue("Charcoal batch when already holding 23 torches must be <= 2 (not 10!), got " + dSmallCharcoal.count(),
                dSmallCharcoal.count() <= 2);

        // 24. MovementDiagonal MUST reject edging around a solid corner over an open drop into lava at y-2
        //     (exact World 3 death geometry: src=(434,-53,-164) -> dest=(433,-53,-165), solid wall at (433,-53,-164),
        //     air at (434,-54,-165), lava at (434,-55,-165))!
        InMemoryTestWorld lavaLedgeWorld = new InMemoryTestWorld();
        lavaLedgeWorld.set(434, -54, -164, Blocks.DEEPSLATE.defaultBlockState()); // src floor
        lavaLedgeWorld.set(433, -54, -165, Blocks.DEEPSLATE.defaultBlockState()); // dest floor
        lavaLedgeWorld.set(433, -54, -164, Blocks.DEEPSLATE.defaultBlockState()); // corner B floor
        lavaLedgeWorld.set(433, -53, -164, Blocks.DEEPSLATE.defaultBlockState()); // corner B solid wall!
        lavaLedgeWorld.set(434, -55, -165, Blocks.LAVA.defaultBlockState());      // lava 2 blocks below corner A!
        var diagCtx = new baritone.process.explorer.NaturalTerrainCalculationContext(
                lavaLedgeWorld.toBsi(), null, false, Collections.emptySet());
        var diagRes = new baritone.utils.pathing.MutableMoveResult();
        baritone.pathing.movement.movements.MovementDiagonal.cost(diagCtx, 434, -53, -164, 433, -165, diagRes);
        assertTrue("Diagonal edging around solid wall over open lava drop at y-2 must be forbidden (COST_INF)!",
                diagRes.cost >= baritone.api.pathing.movement.ActionCosts.COST_INF);

        // 25. Movement.shouldJumpInWaterWhilePrepping: shallow water stays grounded (1x mining speed),
        //     submerged rises to breathe, deep water treads calmly at srcY + 0.25 without leaping to destY + 0.6!
        assertFalse("Shallow water with solid floor and head above water must NOT jump while prepping",
                baritone.pathing.movement.Movement.shouldJumpInWaterWhilePrepping(false, true, 44.0, 44));
        assertTrue("Submerged player in water MUST jump while prepping to avoid drowning",
                baritone.pathing.movement.Movement.shouldJumpInWaterWhilePrepping(true, true, 44.0, 44));
        assertTrue("Deep water below srcY + 0.25 should gently press jump",
                baritone.pathing.movement.Movement.shouldJumpInWaterWhilePrepping(false, false, 44.1, 44));
        assertFalse("Deep water at/above srcY + 0.25 must stop jumping so aim does not bob wildly off block",
                baritone.pathing.movement.Movement.shouldJumpInWaterWhilePrepping(false, false, 44.3, 44));

        // 26. Floating-in-water 5x off-ground mining penalty in MovementAscend (exact World 3 geometry:
        //     water at (200,44,152) and (200,43,152), granite at (199,44,152), stone at (199,45..46,152))!
        InMemoryTestWorld deepWaterWorld = new InMemoryTestWorld();
        deepWaterWorld.set(200, 43, 152, Blocks.WATER.defaultBlockState());
        deepWaterWorld.set(200, 44, 152, Blocks.WATER.defaultBlockState());
        deepWaterWorld.set(199, 44, 152, Blocks.GRANITE.defaultBlockState());
        deepWaterWorld.set(199, 45, 152, Blocks.STONE.defaultBlockState());
        deepWaterWorld.set(199, 46, 152, Blocks.STONE.defaultBlockState());
        InMemoryTestWorld dryWorld = new InMemoryTestWorld();
        dryWorld.set(200, 43, 152, Blocks.STONE.defaultBlockState());
        dryWorld.set(199, 44, 152, Blocks.GRANITE.defaultBlockState());
        dryWorld.set(199, 45, 152, Blocks.STONE.defaultBlockState());
        dryWorld.set(199, 46, 152, Blocks.STONE.defaultBlockState());
        var deepCtx = deepWaterWorld.createContext();
        var dryCtx = dryWorld.createContext();
        double deepAscendCost = baritone.pathing.movement.movements.MovementAscend.cost(deepCtx, 200, 44, 152, 199, 152);
        double dryAscendCost = baritone.pathing.movement.movements.MovementAscend.cost(dryCtx, 200, 44, 152, 199, 152);
        assertTrue("Floating-in-water ascend mining must cost ~5x dry mining (got deep=" + deepAscendCost + " dry=" + dryAscendCost + ")",
                deepAscendCost > dryAscendCost * 3.5);

        // 27. FailedMovementTracker records timed-out movement destinations with escalating exact-block
        //     avoidance and expires them cleanly after TTL!
        var tracker = new baritone.behavior.PathingBehavior.FailedMovementTracker();
        var stuckDest = new baritone.api.utils.BetterBlockPos(199, 45, 152);
        tracker.recordFailure(stuckDest, 1_000L);
        var av1 = tracker.activeAvoidances(2_000L);
        assertEquals(1, av1.size());
        assertEquals(6.0, av1.get(0).coefficient(199, 45, 152), 1e-6);
        assertEquals(1.0, av1.get(0).coefficient(200, 45, 152), 1e-6);
        tracker.recordFailure(stuckDest, 3_000L);
        assertEquals(20.0, tracker.activeAvoidances(4_000L).get(0).coefficient(199, 45, 152), 1e-6);
        tracker.recordFailure(stuckDest, 5_000L);
        assertEquals(50.0, tracker.activeAvoidances(6_000L).get(0).coefficient(199, 45, 152), 1e-6);
        assertTrue("Failed movement avoidance must expire after TTL",
                tracker.activeAvoidances(25_000L).isEmpty());

        // 28. Cumulative per-drop attempt tracking in DiamondLoopProcess: intermittent oscillations
        //     must NOT reset the timeout budget; drop is blacklisted permanently once total ticks > limit!
        Map<Integer, Integer> dropTicks = new HashMap<>();
        Set<Integer> unreachableDrops = new HashSet<>();
        for (int i = 0; i < 90; i++) {
            assertFalse("Drop should still be allowed up to limit tick " + (i + 1),
                    baritone.process.DiamondLoopProcess.recordDropAttemptAndCheckExpired(dropTicks, unreachableDrops, 4242, 90));
        }
        assertTrue("91st cumulative tick on drop 4242 must blacklist it permanently",
                baritone.process.DiamondLoopProcess.recordDropAttemptAndCheckExpired(dropTicks, unreachableDrops, 4242, 90));
        assertTrue("Drop 4242 must be in unreachableDrops", unreachableDrops.contains(4242));

        // 29. SafeBranchMineController MUST NOT ping-pong EAST <-> SOUTH forever in a 2-sided lava corner
        //     even when WEST & NORTH were previously mined (exact World 3 t=41:39..45:20 loop at (452..456,-54,207))!
        var bmc = new baritone.process.diamond.SafeBranchMineController();
        // Seed visited cells to the WEST (x < 452) and NORTH (z < 207)
        for (int x = 400; x <= 452; x += 4) {
            for (int z = 160; z <= 207; z += 4) {
                bmc.nextBranchWaypoint(new BlockPos(x, -54, z), -54, 10, 32, false, false);
            }
        }
        // Now stand at the lava corner (452,-54,209) heading EAST (+X), abort EAST (3x -> pivot SOUTH),
        // then walk 4 blocks to (456,-54,207) and abort SOUTH (3x -> MUST pivot WEST or NORTH, NOT back to EAST!)
        BlockPos cornerA = new BlockPos(452, -54, 209);
        BlockPos cornerB = new BlockPos(456, -54, 207);
        for (int i = 0; i < 3; i++) {
            bmc.nextBranchWaypoint(cornerA, -54, 10, 32, true, false);
        }
        int dirAfterFirstPivotX = bmc.galleryDirX();
        int dirAfterFirstPivotZ = bmc.galleryDirZ();
        for (int i = 0; i < 3; i++) {
            bmc.nextBranchWaypoint(cornerB, -54, 10, 32, true, false);
        }
        int dirAfterSecondPivotX = bmc.galleryDirX();
        int dirAfterSecondPivotZ = bmc.galleryDirZ();
        assertFalse("Second pivot in a 2-sided lava corner must NOT ping-pong back to EAST (+1,0)! got=("
                + dirAfterSecondPivotX + "," + dirAfterSecondPivotZ + ") after first=("
                + dirAfterFirstPivotX + "," + dirAfterFirstPivotZ + ")",
                dirAfterSecondPivotX == 1 && dirAfterSecondPivotZ == 0);
        assertFalse("Second pivot must NOT stay on first aborted direction!",
                dirAfterSecondPivotX == dirAfterFirstPivotX && dirAfterSecondPivotZ == dirAfterFirstPivotZ);
        BlockPos escapeWp = bmc.currentBranchWaypoint();
        assertTrue("Escape waypoint out of 2-sided lava corner must push >= 18 blocks away, got distSq="
                + escapeWp.distSqr(cornerB), escapeWp.distSqr(cornerB) >= 18 * 18);

        // 30. Deep underground (Y=-54) or distant (>32 horiz) surfaceEntryPos must NOT trigger global
        //     cave-traversing GoalNear(entry); AND underground with 0 torches + carried coal + wood
        //     must craft TORCH BEFORE RETURN_TO_SURFACE for low food!
        assertFalse("Deep underground at Y=-54 must staircase up through solid rock, NOT route 78 blocks through caves!",
                baritone.process.DiamondLoopProcess.shouldUseSurfaceEntryAnchor(
                        new baritone.api.utils.BetterBlockPos(267, -54, -99),
                        new BlockPos(238, 69, -27)));
        assertFalse("Horizontally distant (50 blocks) anchor even at Y=16 must staircase straight up instead of cave-routing!",
                baritone.process.DiamondLoopProcess.shouldUseSurfaceEntryAnchor(
                        new baritone.api.utils.BetterBlockPos(61, 16, -29),
                        new BlockPos(11, 64, -29)));
        List<ItemStack> darkClimbInv = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        darkClimbInv.set(0, new ItemStack(Items.CRAFTING_TABLE, 1));
        darkClimbInv.set(1, new ItemStack(Items.FURNACE, 2));
        darkClimbInv.set(2, new ItemStack(Items.IRON_PICKAXE, 1));
        darkClimbInv.set(3, new ItemStack(Items.IRON_SWORD, 1));
        darkClimbInv.set(4, new ItemStack(Items.COAL, 8));
        darkClimbInv.set(5, new ItemStack(Items.OAK_PLANKS, 32));
        var darkClimbDir = DiamondLoopPlanner.decide(
                SurvivalInventorySnapshot.from(darkClimbInv, new ItemStack(Items.SHIELD, 1), Collections.emptyMap()),
                DiamondLoopPlanner.WorldContext.of(-30, false),
                cfg
        );
        assertEquals("Underground with 0 torches + 8 coal + planks + 0 food must craft TORCH before climbing in the dark!",
                Items.TORCH, darkClimbDir.item());

        // 31. SafeBranchMineController.nextStairWaypoint MUST enter horizontal bypass mode after all 4
        //     cardinal 3-block steps fail over a flooded aquifer/gravel layer (exact World 4 stall at (-56,19,30))!
        var aquiferStairCtrl = new baritone.process.diamond.SafeBranchMineController();
        BlockPos aquiferTop = new BlockPos(-56, 19, 30);
        BlockPos wp4 = null;
        for (int i = 0; i < 4; i++) {
            wp4 = aquiferStairCtrl.nextStairWaypoint(aquiferTop, 16, true, false);
        }
        assertTrue("After 4 consecutive stair calcFails, must enter horizontal bypass mode!",
                aquiferStairCtrl.isStairBypassing());
        assertEquals("Horizontal bypass must stay at feet.y=19 to clear the aquifer underneath!",
                19, wp4.getY());
        assertTrue("Horizontal bypass must push >= 10 blocks horizontally away from aquifer, got distSq="
                + wp4.distSqr(aquiferTop), wp4.distSqr(aquiferTop) >= 10 * 10);
        // Reaching the bypass target must cleanly exit bypass mode and resume diagonal staircasing to Y=16!
        BlockPos resumed = aquiferStairCtrl.nextStairWaypoint(wp4, 16, false, false);
        assertFalse("Reaching bypass target must exit bypass mode", aquiferStairCtrl.isStairBypassing());
        assertEquals("After clearing aquifer bypass, staircasing must resume descending to Y=16",
                16, resumed.getY());

        // 32. MovementTraverse MUST NOT step toward an unplaced bridge block before crouch edge-clamp
        //     is actually latched (exact World 5 41-block sulfur-ravine cliff fall at (237, 17, 369))!
        assertFalse("Must wait for player.isCrouching() before stepping toward unplaced bridge block!",
                baritone.pathing.movement.movements.MovementTraverse.canStepTowardUnplacedBridge(false, false));
        assertTrue("Once player.isCrouching() is latched, safe to step to bridge edge",
                baritone.pathing.movement.movements.MovementTraverse.canStepTowardUnplacedBridge(true, false));
        assertTrue("assumeSafeWalk allows stepping without vanilla crouch",
                baritone.pathing.movement.movements.MovementTraverse.canStepTowardUnplacedBridge(false, true));

        // 33. Exposed 1-wide bridge / ravine ledge MUST wait for tight yaw alignment (<= 22 deg)
        //     under slewRateAiming before moving forward (exact World 5 46-block ravine side-fall
        //     during 180-deg backplace turnaround at (-45, 17, 231) -> (-46, -29, 231))!
        assertTrue("180-deg turnaround on exposed 1-wide bridge must wait for yaw alignment",
                baritone.pathing.movement.MovementHelper.shouldWaitForYawAlignment(180.0f, true));
        assertTrue("60-deg sideways turn on exposed 1-wide bridge must wait for yaw alignment",
                baritone.pathing.movement.MovementHelper.shouldWaitForYawAlignment(60.0f, true));
        assertTrue("30-deg off-axis on exposed 1-wide bridge must still wait",
                baritone.pathing.movement.MovementHelper.shouldWaitForYawAlignment(30.0f, true));
        assertFalse("Aligned <= 22 deg on exposed 1-wide bridge may step forward",
                baritone.pathing.movement.MovementHelper.shouldWaitForYawAlignment(18.0f, true));
        assertTrue("Large turn > 45 deg even on normal ground must wait for yaw alignment",
                baritone.pathing.movement.MovementHelper.shouldWaitForYawAlignment(60.0f, false));
        assertFalse("Moderate turn <= 45 deg on normal ground may walk smoothly",
                baritone.pathing.movement.MovementHelper.shouldWaitForYawAlignment(30.0f, false));

        // 34. Creeper anti-suicide & blast-zone avoidance (exact World 5 08:55 Creeper blast death at (99, 24, 199)):
        //     - Swelling Creepers receive 50x inner avoidance so GoalRunAway NEVER paths straight through them!
        //     - Secondary swelling Creeper in allThreats triggers KITE_CREEPER even when primaryTarget is another mob!
        //     - DEFEND mode refuses to melee-charge a Creeper when unshielded & armor < 6!
        //     - SafetyRetreatProcess preserves exact BlockPos for close / Creeper threats without 4x4 grid distortion!
        assertTrue("Swelling Creeper must get >= 50x inner blast-zone avoidance",
                baritone.utils.pathing.Avoidance.creeperAvoidanceCoefficient(true, 1.5) >= 50.0);
        assertTrue("Non-swelling Creeper must get >= 6x inner avoidance",
                baritone.utils.pathing.Avoidance.creeperAvoidanceCoefficient(false, 1.5) >= 6.0);

        baritone.process.combat.TargetSnapshot zombiePrimary = new baritone.process.combat.TargetSnapshot(
                1, new net.minecraft.world.phys.Vec3(106, 25, 206), new net.minecraft.world.phys.Vec3(106, 26, 206),
                net.minecraft.world.phys.Vec3.ZERO, 4.0, 1.95, 20.0f, 20.0f, true,
                0.0f, false, false, true, false, false,
                java.util.EnumSet.noneOf(baritone.process.combat.ThreatTrait.class)
        );
        baritone.process.combat.TargetSnapshot creeperSecondary = new baritone.process.combat.TargetSnapshot(
                2, new net.minecraft.world.phys.Vec3(100, 24, 200), new net.minecraft.world.phys.Vec3(100, 25, 200),
                net.minecraft.world.phys.Vec3.ZERO, 3.5, 1.7, 20.0f, 20.0f, true,
                0.4f, true, false, true, false, false,
                java.util.EnumSet.of(baritone.process.combat.ThreatTrait.EXPLOSIVE)
        );
        assertEquals("Secondary swelling Creeper in allThreats must immediately trigger KITE_CREEPER",
                baritone.process.combat.CombatTactics.Tactic.KITE_CREEPER,
                baritone.process.combat.CombatTactics.chooseTactic(
                        null, zombiePrimary, java.util.List.of(zombiePrimary, creeperSecondary),
                        20.0f, 20.0f, 20, 7.0f, false, false, true, true, false, false, 3.0, true, false
                ));
        assertTrue("Unshielded unarmored DEFEND mode must NOT charge a Creeper beyond melee reach",
                baritone.process.combat.CombatTactics.shouldAvoidMeleeCreeper(true, creeperSecondary, false, 0, 3.0));
        assertFalse("With a shield equipped, DEFEND mode may fight a Creeper normally",
                baritone.process.combat.CombatTactics.shouldAvoidMeleeCreeper(true, creeperSecondary, true, 0, 3.0));
        assertFalse("In HUNT mode, player explicitly asked to attack Creepers",
                baritone.process.combat.CombatTactics.shouldAvoidMeleeCreeper(false, creeperSecondary, false, 0, 3.0));

        BlockPos exactCreeper = new BlockPos(99, 24, 201);
        BlockPos farZombie = new BlockPos(113, 24, 213);
        BlockPos[] resolved = baritone.process.human.SafetyRetreatProcess.resolveRetreatPositions(java.util.List.of(
                new baritone.process.human.SafetyRetreatProcess.ThreatSample(exactCreeper, 16.0, 2.5),
                new baritone.process.human.SafetyRetreatProcess.ThreatSample(farZombie, 144.0, 1.0)
        ));
        assertEquals("Close Creeper retreat position must stay exact (never 4x4 quantized)", exactCreeper, resolved[0]);
        assertEquals("Distant normal mob may remain 4x4 quantized", new BlockPos(112, 24, 212), resolved[1]);

        // 35. Ocean-ceiling escape during RETURN_TO_SURFACE & final-piece diamond push
        //     (exact World 5 62:00..70:00 seabed trap at Y=43 with 3/4 diamond armor + 3 diamonds!):
        baritone.pathing.calc.InMemoryTestWorld oceanWorld = new baritone.pathing.calc.InMemoryTestWorld();
        // Seabed stone up to Y=45, deep ocean water Y=46..62 around x in [120..160], dry land at x <= 119
        oceanWorld.fillBox(100, 40, 100, 170, 45, 170, Blocks.STONE.defaultBlockState());
        oceanWorld.fillBox(120, 46, 100, 170, 62, 170, Blocks.WATER.defaultBlockState());
        oceanWorld.fillBox(100, 46, 100, 119, 66, 170, Blocks.STONE.defaultBlockState());
        baritone.utils.BlockStateInterface oceanBsi = oceanWorld.toBsi();
        assertTrue("Under Y=46..62 ocean water at Y=43 must detect deep water ceiling",
                baritone.process.DiamondLoopProcess.isUnderDeepWaterCeiling(oceanBsi, new BlockPos(146, 43, 136)));
        assertFalse("Under dry stone at X=110 must NOT detect deep water ceiling",
                baritone.process.DiamondLoopProcess.isUnderDeepWaterCeiling(oceanBsi, new BlockPos(110, 43, 136)));
        int escapeDir = baritone.process.DiamondLoopProcess.chooseDryLandEscapeDirIndex(
                oceanBsi, new BlockPos(146, 43, 136), new BlockPos(45, 69, 138), (cx, cz) -> true);
        assertEquals("Ocean-ceiling escape must head WEST (-X, dir=2) straight toward dry land / surfaceEntry!",
                2, escapeDir);

        // With Diamond Pickaxe + Diamond Sword + 3/4 Diamond Armor + 24 food + 8 torches + 0 wood at Y=-54,
        // planner must stay underground and finish the last diamond piece instead of climbing 120 blocks for wood!
        java.util.List<net.minecraft.world.item.ItemStack> almostDoneInv = new java.util.ArrayList<>();
        almostDoneInv.add(new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.DIAMOND_PICKAXE));
        almostDoneInv.add(new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.DIAMOND_SWORD));
        almostDoneInv.add(new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.COOKED_BEEF, 4));
        almostDoneInv.add(new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.TORCH, 8));
        almostDoneInv.add(new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.DIAMOND, 3));
        almostDoneInv.add(new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.CRAFTING_TABLE, 1));
        almostDoneInv.add(new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.FURNACE, 1));
        java.util.Map<net.minecraft.world.entity.EquipmentSlot, net.minecraft.world.item.ItemStack> worn3 =
                new java.util.EnumMap<>(net.minecraft.world.entity.EquipmentSlot.class);
        worn3.put(net.minecraft.world.entity.EquipmentSlot.HEAD, new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.DIAMOND_HELMET));
        worn3.put(net.minecraft.world.entity.EquipmentSlot.CHEST, new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.DIAMOND_CHESTPLATE));
        worn3.put(net.minecraft.world.entity.EquipmentSlot.FEET, new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.DIAMOND_BOOTS));
        baritone.process.diamond.SurvivalInventorySnapshot almostDoneSnap =
                baritone.process.diamond.SurvivalInventorySnapshot.from(
                        almostDoneInv, new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.SHIELD), worn3);
        baritone.process.diamond.DiamondLoopPlanner.Directive almostDoneDir =
                baritone.process.diamond.DiamondLoopPlanner.decide(
                        almostDoneSnap,
                        new baritone.process.diamond.DiamondLoopPlanner.WorldContext(-54, false, false, false, java.util.Set.of()),
                        baritone.process.diamond.DiamondLoopPlanner.Config.defaults());
        assertEquals("With 3/4 diamond armor + healthy diamond pick + food, must keep mining final diamonds instead of RETURN_TO_SURFACE!",
                baritone.process.diamond.DiamondLoopPlanner.ActionType.MINE_DIAMONDS, almostDoneDir.action());

        // 36. Workstation-nudge ping-pong breaker (exact World 1 270s stair stall at (42,17,27) <-> (43,15,28)):
        //     - Already-tried spots (within distSq <= 4) are excluded so search never bounces A <-> B!
        //     - Underground after 3 failed nudges, carves a flat horizontal alcove instead of repeating stair nudges!
        it.unimi.dsi.fastutil.longs.LongOpenHashSet triedSpots = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
        triedSpots.add(new BlockPos(42, 17, 27).asLong());
        triedSpots.add(new BlockPos(43, 15, 28).asLong());
        assertTrue("Exact tried stair step must be rejected",
                baritone.process.DiamondLoopProcess.isNearTriedWorkstationSpot(new BlockPos(42, 17, 27), triedSpots));
        assertTrue("Neighbor within distSq<=4 of tried stair step must be rejected",
                baritone.process.DiamondLoopProcess.isNearTriedWorkstationSpot(new BlockPos(42, 17, 26), triedSpots));
        assertFalse("Fresh room spot 6 blocks away must be allowed",
                baritone.process.DiamondLoopProcess.isNearTriedWorkstationSpot(new BlockPos(48, 17, 27), triedSpots));
        assertFalse("First 2 nudges should look for existing open spot before carving",
                baritone.process.DiamondLoopProcess.shouldCarveWorkstationAlcove(2, true));
        assertTrue("3rd underground nudge must carve a flat alcove to break stair ping-pong",
                baritone.process.DiamondLoopProcess.shouldCarveWorkstationAlcove(3, true));
        assertFalse("Never carve an alcove on open surface",
                baritone.process.DiamondLoopProcess.shouldCarveWorkstationAlcove(3, false));

        // 37. Iron chestplate priority over spare iron pickaxes & 19-block corridor bounce breaker
        //     (exact World 3 22:00..50:00 iron-pickaxe hoarding + (650,15,48) <-> (669,17,52) loop!):
        DiamondLoopPlanner.Config cfgArmorAnd2Picks = new DiamondLoopPlanner.Config(
                -54, 16, true, 3, true, true, true, 68, 2, 36, 8, 24, 7, 2, 1);
        List<ItemStack> ironChestInv = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        ironChestInv.set(0, new ItemStack(Items.IRON_PICKAXE, 1)); // healthy pick (250 dur)
        ironChestInv.set(1, new ItemStack(Items.STONE_SWORD, 1));
        ironChestInv.set(2, new ItemStack(Items.CRAFTING_TABLE, 1));
        ironChestInv.set(3, new ItemStack(Items.FURNACE, 1));
        ironChestInv.set(4, new ItemStack(Items.COOKED_BEEF, 8));
        ironChestInv.set(5, new ItemStack(Items.TORCH, 24));
        ironChestInv.set(6, new ItemStack(Items.OAK_LOG, 10));
        ironChestInv.set(7, new ItemStack(Items.IRON_INGOT, 8));
        var dChestFirst = DiamondLoopPlanner.decide(
                SurvivalInventorySnapshot.from(ironChestInv, new ItemStack(Items.SHIELD, 1), Collections.emptyMap()),
                DiamondLoopPlanner.WorldContext.of(16, false),
                cfgArmorAnd2Picks
        );
        assertEquals("With 1 healthy iron pick + 8 iron ingots + 0 armor, MUST craft Iron Chestplate before spare pickaxe!",
                Items.IRON_CHESTPLATE, dChestFirst.item());

        // With 1 healthy iron pick (250 dur) + 5 iron ingots + 0 armor, must HOLD ingots and keep mining iron
        // for the 8-ingot chestplate rather than burning 3 ingots on a 2nd pickaxe!
        ironChestInv.set(7, new ItemStack(Items.IRON_INGOT, 5));
        var dHoldForChest = DiamondLoopPlanner.decide(
                SurvivalInventorySnapshot.from(ironChestInv, new ItemStack(Items.SHIELD, 1), Collections.emptyMap()),
                DiamondLoopPlanner.WorldContext.of(16, false),
                cfgArmorAnd2Picks
        );
        assertEquals("Must hold 5 iron ingots toward baseline Iron Chestplate instead of burning on spare pickaxe!",
                DiamondLoopPlanner.ActionType.MINE_IRON, dHoldForChest.action());

        // SafeBranchMineController: aborting WEST at (650,15,48) then walking 19 blocks EAST to (669,17,52)
        // and aborting EAST must keep both WEST & EAST masked (36-block anchor) and turn perpendicular (+Z or -Z)!
        baritone.process.diamond.SafeBranchMineController bounceCtrl = new baritone.process.diamond.SafeBranchMineController();
        BlockPos westWall = new BlockPos(650, 15, 48);
        BlockPos eastWall = new BlockPos(669, 17, 52);
        // Initialize heading EAST (+X), abort 3x at eastWall -> pivots perpendicular (SOUTH/NORTH) or WEST
        for (int i = 0; i < 3; i++) {
            bounceCtrl.nextBranchWaypoint(eastWall, 16, 10, 24, true, false);
        }
        assertTrue("Aborting EAST must immediately pick a perpendicular heading (SOUTH or NORTH), not reverse straight WEST!",
                bounceCtrl.pokeAxisX() == 0 && Math.abs(bounceCtrl.pokeAxisZ()) == 1);
        // Abort 3x at westWall (19 blocks away, inside 36-block anchor!) -> must NOT bounce back to EAST!
        for (int i = 0; i < 3; i++) {
            bounceCtrl.nextBranchWaypoint(westWall, 16, 10, 24, true, false);
        }
        assertNotEquals("19 blocks away (inside 36-block pocket) must NOT wipe aborted EAST mask and bounce back EAST!",
                1, bounceCtrl.pokeAxisX());

        // 38. Protect last low-durability Diamond Pickaxe when backup Iron Pickaxe is carried
        //     (exact World 3 65:00 shatter bug at dur=32 -> 0 while holding fresh iron(240) pickaxe!):
        List<ItemStack> lowDiaPickInv = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        ItemStack wornDiaPick = new ItemStack(Items.DIAMOND_PICKAXE, 1);
        wornDiaPick.setDamageValue(wornDiaPick.getMaxDamage() - 18); // 18 durability left
        lowDiaPickInv.set(0, wornDiaPick);
        lowDiaPickInv.set(1, new ItemStack(Items.IRON_PICKAXE, 1)); // fresh 250-dur backup
        lowDiaPickInv.set(2, new ItemStack(Items.DIAMOND_SWORD, 1));
        lowDiaPickInv.set(3, new ItemStack(Items.COOKED_BEEF, 4));
        lowDiaPickInv.set(4, new ItemStack(Items.TORCH, 8));
        lowDiaPickInv.set(5, new ItemStack(Items.CRAFTING_TABLE, 1));
        lowDiaPickInv.set(6, new ItemStack(Items.FURNACE, 1));
        SurvivalInventorySnapshot lowDiaSnap = SurvivalInventorySnapshot.from(
                lowDiaPickInv, new ItemStack(Items.SHIELD, 1), worn3);
        assertTrue("Diamond pickaxe <= 20 dur with healthy backup iron pick must enable dynamic itemSaver!",
                baritone.process.DiamondLoopProcess.shouldProtectLowDurabilityDiamondPick(lowDiaSnap));
        var dKeepMiningOnBackup = DiamondLoopPlanner.decide(
                lowDiaSnap,
                new DiamondLoopPlanner.WorldContext(-54, false, false, false, java.util.Set.of()),
                DiamondLoopPlanner.Config.defaults());
        assertEquals("With protected diamond pick + fresh iron backup + 3/4 diamond armor + 0 wood, keep mining final diamonds!",
                DiamondLoopPlanner.ActionType.MINE_DIAMONDS, dKeepMiningOnBackup.action());

        // 39. Self-defense must NOT charge out onto a >= 5-block cavern cliff OR unshielded/unarmored
        //     into Skeleton fire (exact World 3 16:46 25-block cliff knockback death at (289,17,198) -> Y=-8)!
        baritone.process.combat.TargetSnapshot cliffSkeleton = new baritone.process.combat.TargetSnapshot(
                9, new net.minecraft.world.phys.Vec3(284, 17, 199), new net.minecraft.world.phys.Vec3(284, 18.5, 199),
                net.minecraft.world.phys.Vec3.ZERO, 6.0, 1.99, 20.0f, 20.0f, true,
                0.0f, false, false, true, false, true,
                java.util.EnumSet.of(baritone.process.combat.ThreatTrait.RANGED)
        );
        assertTrue("DEFEND mode must refuse to charge out across a lethal cavern cliff!",
                baritone.process.combat.CombatTactics.shouldAvoidUnsafeMeleeCharge(true, cliffSkeleton, true, 14, 3.0, true));
        assertTrue("DEFEND mode with 0 armor and no shield must refuse to sprint into distant Skeleton arrows!",
                baritone.process.combat.CombatTactics.shouldAvoidUnsafeMeleeCharge(true, cliffSkeleton, false, 0, 3.0, false));
        assertFalse("On safe flat ground with a shield, DEFEND mode may close in on a Skeleton normally",
                baritone.process.combat.CombatTactics.shouldAvoidUnsafeMeleeCharge(true, cliffSkeleton, true, 6, 3.0, false));
        assertFalse("In HUNT mode, player explicitly asked to pursue the target",
                baritone.process.combat.CombatTactics.shouldAvoidUnsafeMeleeCharge(false, cliffSkeleton, false, 0, 3.0, true));

        // 40. Secondary iron armor must NOT steal iron from required 3rd iron pickaxe, and Y-drift exit
        //     must pivot the branch gallery 90 deg to break staircase yo-yo loops (exact World 3 32:00..60:00 bug!):
        DiamondLoopPlanner.Config cfg3Picks1Armor = new DiamondLoopPlanner.Config(
                -54, 16, true, 3, true, true, true, 68, 2, 36, 8, 24, 7, 3, 1);
        List<ItemStack> twoPicksChestInv = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        twoPicksChestInv.set(0, new ItemStack(Items.IRON_PICKAXE, 1));
        twoPicksChestInv.set(1, new ItemStack(Items.IRON_PICKAXE, 1));
        twoPicksChestInv.set(2, new ItemStack(Items.STONE_SWORD, 1));
        twoPicksChestInv.set(3, new ItemStack(Items.CRAFTING_TABLE, 1));
        twoPicksChestInv.set(4, new ItemStack(Items.FURNACE, 1));
        twoPicksChestInv.set(5, new ItemStack(Items.COOKED_BEEF, 8));
        twoPicksChestInv.set(6, new ItemStack(Items.TORCH, 24));
        twoPicksChestInv.set(7, new ItemStack(Items.OAK_LOG, 10));
        twoPicksChestInv.set(8, new ItemStack(Items.IRON_INGOT, 8)); // enough for Iron Leggings (7) OR 3rd Pick (3)!
        java.util.Map<net.minecraft.world.entity.EquipmentSlot, ItemStack> wornChest = new java.util.EnumMap<>(net.minecraft.world.entity.EquipmentSlot.class);
        wornChest.put(net.minecraft.world.entity.EquipmentSlot.CHEST, new ItemStack(Items.IRON_CHESTPLATE, 1));
        var d3rdPickNotLeggings = DiamondLoopPlanner.decide(
                SurvivalInventorySnapshot.from(twoPicksChestInv, new ItemStack(Items.SHIELD, 1), wornChest),
                DiamondLoopPlanner.WorldContext.of(16, false),
                cfg3Picks1Armor
        );
        assertEquals("With Iron Chestplate worn + 2 iron picks + 8 iron ingots + minIronPickaxesBeforeDeep=3, must craft 3rd Iron Pickaxe instead of secondary Iron Leggings!",
                Items.IRON_PICKAXE, d3rdPickNotLeggings.item());

        baritone.process.diamond.SafeBranchMineController yoyoCtrl = new baritone.process.diamond.SafeBranchMineController();
        BlockPos startY16 = new BlockPos(361, 15, 231);
        yoyoCtrl.nextBranchWaypoint(startY16, 16, 10, 24, false, false);
        int origAxisX = yoyoCtrl.pokeAxisX();
        int origAxisZ = yoyoCtrl.pokeAxisZ();
        yoyoCtrl.abortGalleryDirectionForDrift(new BlockPos(356, 9, 231), 16, 10, 24);
        assertFalse("Y-drift abort must pivot gallery 90 deg away from the staircase heading!",
                yoyoCtrl.pokeAxisX() == origAxisX && yoyoCtrl.pokeAxisZ() == origAxisZ);

        // 41. Stone-pickaxe conservation of Iron Pickaxes at Y=16 (exact World 3 23-minute stone-burning bug!):
        //     - Conserve Iron Pickaxe on STONE & IRON_ORE when Stone Pickaxe is available
        //     - STILL use Iron Pickaxe on DEEPSLATE & DIAMOND_ORE!
        //     - Planner crafts a free Stone Pickaxe before mining iron at Y=16 if carrying cobble + sticks + only Iron Pickaxes!
        ItemStack ironPickStack = new ItemStack(Items.IRON_PICKAXE, 1);
        assertTrue("Must conserve Iron Pickaxe on STONE when Stone Pickaxe is available",
                baritone.utils.ToolSet.shouldConserveIronPickaxe(ironPickStack, Blocks.STONE.defaultBlockState(), true, true));
        assertTrue("Must conserve Iron Pickaxe on IRON_ORE when Stone Pickaxe is available",
                baritone.utils.ToolSet.shouldConserveIronPickaxe(ironPickStack, Blocks.IRON_ORE.defaultBlockState(), true, true));
        assertFalse("Must STILL use Iron Pickaxe on DIAMOND_ORE!",
                baritone.utils.ToolSet.shouldConserveIronPickaxe(ironPickStack, Blocks.DIAMOND_ORE.defaultBlockState(), true, true));
        assertFalse("Must STILL use Iron Pickaxe on DEEPSLATE!",
                baritone.utils.ToolSet.shouldConserveIronPickaxe(ironPickStack, Blocks.DEEPSLATE.defaultBlockState(), true, true));
        assertFalse("Must NOT skip Iron Pickaxe when conserveIronToolsOnStone=false",
                baritone.utils.ToolSet.shouldConserveIronPickaxe(ironPickStack, Blocks.STONE.defaultBlockState(), false, true));

        List<ItemStack> ironOnlyY16Inv = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        ironOnlyY16Inv.set(0, new ItemStack(Items.IRON_PICKAXE, 1));
        ironOnlyY16Inv.set(1, new ItemStack(Items.STONE_SWORD, 1));
        ironOnlyY16Inv.set(2, new ItemStack(Items.CRAFTING_TABLE, 1));
        ironOnlyY16Inv.set(3, new ItemStack(Items.FURNACE, 1));
        ironOnlyY16Inv.set(4, new ItemStack(Items.COOKED_BEEF, 8));
        ironOnlyY16Inv.set(5, new ItemStack(Items.TORCH, 24));
        ironOnlyY16Inv.set(6, new ItemStack(Items.OAK_LOG, 10));
        ironOnlyY16Inv.set(7, new ItemStack(Items.COBBLESTONE, 32));
        var dCraftFreeStonePick = DiamondLoopPlanner.decide(
                SurvivalInventorySnapshot.from(ironOnlyY16Inv, new ItemStack(Items.SHIELD, 1), Collections.emptyMap()),
                DiamondLoopPlanner.WorldContext.of(16, false),
                cfg3Picks1Armor
        );
        assertEquals("At Y=16 needing iron with cobble+sticks and no Stone Pickaxe, must craft free Stone Pickaxe first!",
                Items.STONE_PICKAXE, dCraftFreeStonePick.item());

        // 42. VisibleVeinMiner must reject ores perched on sheer cavern walls over deep voids
        //     (exact World 5 14:12 23-block cliff-fall death chasing iron_ore at (64, 23, 179) above Y=2)!
        baritone.pathing.calc.InMemoryTestWorld cliffOreWorld = new baritone.pathing.calc.InMemoryTestWorld();
        // Sheer cavern wall at z=179 (y=2..26), open void at z=180 (y=3..26) with floor only down at y=2!
        cliffOreWorld.fillBox(60, 2, 178, 68, 26, 179, Blocks.STONE.defaultBlockState());
        cliffOreWorld.fillBox(60, 2, 180, 68, 2, 184, Blocks.STONE.defaultBlockState());
        cliffOreWorld.set(64, 23, 179, Blocks.IRON_ORE.defaultBlockState());
        // Also place a safe strip-mine wall ore at (64, 17, 179) with a solid tunnel floor at (64, 15, 180)
        cliffOreWorld.set(64, 15, 180, Blocks.STONE.defaultBlockState());
        cliffOreWorld.set(64, 17, 179, Blocks.IRON_ORE.defaultBlockState());
        baritone.utils.BlockStateInterface cliffOreBsi = cliffOreWorld.toBsi();
        assertTrue("Iron ore perched at Y=23 on sheer cavern wall above Y=2 floor must be detected as perched over deep void!",
                baritone.process.explorer.VisibleVeinMiner.isPerchedOverDeepVoid(cliffOreBsi, new BlockPos(64, 23, 179), 5));
        assertFalse("Tunnel wall iron ore at Y=17 with solid floor at Y=15 (2 blocks down) is safe!",
                baritone.process.explorer.VisibleVeinMiner.isPerchedOverDeepVoid(cliffOreBsi, new BlockPos(64, 17, 179), 5));

        // 43. Staircase goal type must depend ONLY on stable stairWp (never volatile feet.y!) so jumping
        //     from Y=12 to Y=13 cannot flip GoalNear <-> GoalBlock and cancel its own jump forever
        //     (exact World 5 150s stall at (-19, 12 <-> 13, 192) -> (-18, 16, 201))!
        var ironStairGoal = baritone.process.DiamondLoopProcess.createStairGoal(new BlockPos(-18, 16, 201), 16, false);
        assertEquals("Iron stair goal must stay stable GoalNear (never flip on Y=12<->13 jump!)",
                baritone.api.pathing.goals.GoalNear.class, ironStairGoal.getClass());
        var diamondFinalGoal = baritone.process.DiamondLoopProcess.createStairGoal(new BlockPos(0, -54, 0), -54, false);
        assertEquals("Final diamond-depth waypoint uses exact GoalBlock to land cleanly on Y=-54",
                baritone.api.pathing.goals.GoalBlock.class, diamondFinalGoal.getClass());
        var diamondMidGoal = baritone.process.DiamondLoopProcess.createStairGoal(new BlockPos(0, -30, 0), -54, false);
        assertEquals("Mid-descent diamond stair leg uses stable GoalNear",
                baritone.api.pathing.goals.GoalNear.class, diamondMidGoal.getClass());

        // 44. Dead-end retreat U-turn detector MUST also catch close threats (2.2..6.0m, e.g. Zombie 4.3m
        //     behind in a 1x2 staircase — exact World 5 08:51 death at (74,36,223) walking back to (71,32,225))!
        baritone.process.combat.TargetSnapshot stairZombie = new baritone.process.combat.TargetSnapshot(
                11, new net.minecraft.world.phys.Vec3(71.5, 33.0, 224.5), new net.minecraft.world.phys.Vec3(71.5, 34.0, 224.5),
                net.minecraft.world.phys.Vec3.ZERO, 4.3, 1.95, 20.0f, 20.0f, true,
                0.0f, false, false, true, true, false,
                java.util.EnumSet.noneOf(baritone.process.combat.ThreatTrait.class)
        );
        List<baritone.api.utils.BetterBlockPos> deadEndStairPath = List.of(
                new baritone.api.utils.BetterBlockPos(74, 36, 223),
                new baritone.api.utils.BetterBlockPos(73, 35, 223),
                new baritone.api.utils.BetterBlockPos(72, 34, 223),
                new baritone.api.utils.BetterBlockPos(71, 33, 224)
        );
        assertTrue("Retreat path walking from 4.3m straight down a dead-end staircase into a Zombie must trigger tunnel cover!",
                baritone.process.CombatProcess.doesRetreatPathWalkIntoThreat(
                        deadEndStairPath, 0, new net.minecraft.world.phys.Vec3(74.5, 36.0, 223.5), List.of(stairZombie)));

        // 45. Watchdog targetY & blocked-heading pivot during MINE_IRON (exact World 5 31:04 stall at
        //     (-11, 17, 193) where watchdog clobbered Y=16 branch state with Y=-54 every 200 ticks,
        //     resetting consecutiveBranchAborts=0 and re-picking the exact same blocked WEST waypoint)!
        assertEquals("Watchdog during MINE_IRON must preserve Y=16 (never clobber with diamond Y=-54!)",
                16, baritone.process.DiamondLoopProcess.resolveWatchdogTargetY(
                        baritone.api.process.IDiamondLoopProcess.Phase.MINE_IRON, 16, 16, -54));
        assertEquals("Watchdog during MINE_DIAMONDS must use diamond Y=-54",
                -54, baritone.process.DiamondLoopProcess.resolveWatchdogTargetY(
                        baritone.api.process.IDiamondLoopProcess.Phase.MINE_DIAMONDS, -54, 16, -54));
        assertEquals("Watchdog during surface gathering must NOT touch underground branch targetY",
                Integer.MIN_VALUE, baritone.process.DiamondLoopProcess.resolveWatchdogTargetY(
                        baritone.api.process.IDiamondLoopProcess.Phase.GATHER_WOOD, Integer.MIN_VALUE, 16, -54));

        SafeBranchMineController blockedCtrl = new SafeBranchMineController();
        BlockPos stallFeet = new BlockPos(-11, 17, 193);
        BlockPos wpInit = blockedCtrl.nextBranchWaypoint(stallFeet, 16, 10, 40, false, false);
        int initDx = Integer.compare(wpInit.getX() - stallFeet.getX(), 0);
        int initDz = Integer.compare(wpInit.getZ() - stallFeet.getZ(), 0);
        // 1st calcFailed tries perpendicular side-branch; 2nd calcFailed at SAME feet must immediately pivot 90°!
        blockedCtrl.nextBranchWaypoint(stallFeet, 16, 10, 40, true, false);
        BlockPos wpAfter2Fails = blockedCtrl.nextBranchWaypoint(stallFeet, 16, 10, 40, true, false);
        int pivotedDx = Integer.compare(wpAfter2Fails.getX() - stallFeet.getX(), 0);
        int pivotedDz = Integer.compare(wpAfter2Fails.getZ() - stallFeet.getZ(), 0);
        assertTrue("2 consecutive calcFailed calls at the same feet must pivot 90° out of blocked heading!",
                pivotedDx != initDx || pivotedDz != initDz);
        assertEquals("Pivoted waypoint must remain at Y=16!", 16, wpAfter2Fails.getY());
        // Even if branchController re-initializes inside the 36-block pocket, it must NOT re-pick the aborted heading!
        BlockPos wpAfterReinit = blockedCtrl.nextBranchWaypoint(stallFeet.offset(1, 0, 0), 16, 10, 40, false, false);
        assertEquals("Next tick after pivot at Y=16 must preserve the pivoted heading!", wpAfterReinit, wpAfter2Fails);

        // 46. Frozen low-durability Diamond Pickaxe (itemSaver dur=15) alongside a fresh Iron Pickaxe (dur=250)
        //     must STILL report bestUsablePickaxeDurability=250 (so poke-holes NEVER turn off for 23 minutes!),
        //     report hasHealthyDiamondPickaxe=false, craft a replacement Diamond Pickaxe when >= 2 armor pieces
        //     remain (with >= 3 diamonds), and NEVER dive back down from Y=-21 to Y=-54 with only 1 Iron Pickaxe!
        ItemStack frozenDiaPick = new ItemStack(Items.DIAMOND_PICKAXE, 1);
        frozenDiaPick.setDamageValue(frozenDiaPick.getMaxDamage() - 15);
        List<ItemStack> frozenDiaInv = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        frozenDiaInv.set(0, frozenDiaPick);
        frozenDiaInv.set(1, new ItemStack(Items.IRON_PICKAXE, 1));
        frozenDiaInv.set(2, new ItemStack(Items.DIAMOND_SWORD, 1));
        frozenDiaInv.set(3, new ItemStack(Items.CRAFTING_TABLE, 1));
        frozenDiaInv.set(4, new ItemStack(Items.FURNACE, 1));
        frozenDiaInv.set(5, new ItemStack(Items.COOKED_BEEF, 8));
        frozenDiaInv.set(6, new ItemStack(Items.TORCH, 24));
        frozenDiaInv.set(7, new ItemStack(Items.OAK_LOG, 10));
        frozenDiaInv.set(8, new ItemStack(Items.DIAMOND, 3));
        var frozenDiaSnap = SurvivalInventorySnapshot.from(
                frozenDiaInv, new ItemStack(Items.SHIELD, 1),
                Map.of(net.minecraft.world.entity.EquipmentSlot.CHEST, new ItemStack(Items.IRON_CHESTPLATE, 1))
        );
        assertFalse("dur=15 saved Diamond Pickaxe is NOT a healthy Diamond Pickaxe!", frozenDiaSnap.hasHealthyDiamondPickaxe());
        assertEquals("bestUsablePickaxeDurability must reflect the healthy 250-dur Iron Pickaxe (keeps poke-holes active!)",
                250, frozenDiaSnap.bestUsablePickaxeDurability);
        assertTrue("shouldProtectLowDurabilityDiamondPick still keeps itemSaver active for dur=15 Diamond Pick!",
                baritone.process.DiamondLoopProcess.shouldProtectLowDurabilityDiamondPick(frozenDiaSnap));
        var dReplaceDiaPick = DiamondLoopPlanner.decide(frozenDiaSnap, DiamondLoopPlanner.WorldContext.of(-54, false), cfg3Picks1Armor);
        assertEquals("With frozen dur=15 Diamond Pick, 3 diamonds, and >= 2 armor pieces left, must craft fresh Diamond Pickaxe!",
                Items.DIAMOND_PICKAXE, dReplaceDiaPick.item());

        // Mid-climb at Y=-21 with only 1 Iron Pickaxe (and no healthy Diamond Pickaxe): MUST keep climbing to Y=16
        // for spare Iron Pickaxes instead of diving back down to Y=-54 with only 1 pick!
        List<ItemStack> midClimbOnePickInv = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        midClimbOnePickInv.set(0, new ItemStack(Items.IRON_PICKAXE, 1));
        midClimbOnePickInv.set(1, new ItemStack(Items.DIAMOND_SWORD, 1));
        midClimbOnePickInv.set(2, new ItemStack(Items.CRAFTING_TABLE, 1));
        midClimbOnePickInv.set(3, new ItemStack(Items.FURNACE, 1));
        midClimbOnePickInv.set(4, new ItemStack(Items.COOKED_BEEF, 8));
        midClimbOnePickInv.set(5, new ItemStack(Items.TORCH, 24));
        midClimbOnePickInv.set(6, new ItemStack(Items.OAK_LOG, 10));
        var dMidClimb = DiamondLoopPlanner.decide(
                SurvivalInventorySnapshot.from(midClimbOnePickInv, new ItemStack(Items.SHIELD, 1),
                        Map.of(net.minecraft.world.entity.EquipmentSlot.CHEST, new ItemStack(Items.IRON_CHESTPLATE, 1))),
                DiamondLoopPlanner.WorldContext.of(-21, false),
                cfg3Picks1Armor
        );
        assertEquals("At Y=-21 with only 1 Iron Pickaxe, must finish MINE_IRON instead of plunging back down to Y=-54!",
                DiamondLoopPlanner.ActionType.MINE_IRON, dMidClimb.action());

        // 47. 4-direction blocked cave/aquifer/lava pocket vertical escape (exact World 5 20:00..30:00
        //     10-minute EAST<->WEST ping-pong at (48..63, 14..19, 300)): when all 4 horizontal directions
        //     abort inside the same 36-block pocket, SafeBranchMineController shifts effectiveTargetY
        //     vertically (Y=16 -> Y=28 for iron, Y=-54 -> Y=-48 for diamonds) and resets cleanly to 0
        //     once the player escapes > 36 blocks horizontally out of the pocket!
        SafeBranchMineController pocketCtrl = new SafeBranchMineController();
        BlockPos pocketCenter = new BlockPos(55, 16, 300);
        pocketCtrl.nextBranchWaypoint(pocketCenter, 16, 10, 40, false, false);
        assertEquals("Initially no vertical pocket-escape offset", 16, pocketCtrl.effectiveTargetY(16));
        for (int dirFail = 0; dirFail < 4; dirFail++) {
            pocketCtrl.abortGalleryDirectionForDrift(pocketCenter.offset(dirFail * 2, 0, 0), 16, 10, 40);
        }
        assertEquals("After all 4 horizontal directions fail at Y=16, must escalate vertically to Y=28!",
                28, pocketCtrl.effectiveTargetY(16));
        pocketCtrl.clearExpiredPocketEscape(new BlockPos(100, 28, 300));
        assertEquals("Escaping horizontally > 36 blocks must reset vertical offset back to Y=16!",
                16, pocketCtrl.effectiveTargetY(16));
        SafeBranchMineController lavaPocketCtrl = new SafeBranchMineController();
        BlockPos lavaCenter = new BlockPos(0, -54, 0);
        lavaPocketCtrl.nextBranchWaypoint(lavaCenter, -54, 10, 40, false, false);
        for (int dirFail = 0; dirFail < 4; dirFail++) {
            lavaPocketCtrl.abortGalleryDirectionForDrift(lavaCenter, -54, 10, 40);
        }
        assertEquals("After all 4 horizontal directions fail at Y=-54, must escalate UP to Y=-48 (never into bedrock!)",
                -48, lavaPocketCtrl.effectiveTargetY(-54));

        // 48. Urgent fire-afterburn / low-HP fast-saturation eating even at food==19 (exact World 5 22:29
        //     death where player climbed out of lava at 8 HP + onFire=true, food dropped to 19, and AutoEat
        //     refused to eat because 19 < 18 was false!) + deeper downward-staircase lava lookahead (dy=-5).
        assertTrue("Burning after escaping lava at 8 HP, food=19, sat=0 MUST trigger immediate eating for fast regen!",
                baritone.process.human.AutoEatProcess.shouldEatNow(19, 8.0f, 20.0f, 0.0f, true, 14, false));
        assertTrue("Critically injured (10 HP) at food=19, sat=0 MUST eat to restore fast saturation regen!",
                baritone.process.human.AutoEatProcess.shouldEatNow(19, 10.0f, 20.0f, 0.0f, false, 14, false));
        assertFalse("Full HP at food=19 must NOT waste food!",
                baritone.process.human.AutoEatProcess.shouldEatNow(19, 20.0f, 20.0f, 0.0f, false, 14, false));
        assertFalse("Already high saturation (sat=4.0) at 14 HP, food=19 must NOT waste food!",
                baritone.process.human.AutoEatProcess.shouldEatNow(19, 14.0f, 20.0f, 4.0f, false, 14, false));
        baritone.pathing.calc.InMemoryTestWorld deepLavaWorld = new baritone.pathing.calc.InMemoryTestWorld();
        deepLavaWorld.set(189, -19, 90, Blocks.LAVA.defaultBlockState());
        assertTrue("hasLavaAhead must detect lava 5 blocks below a descending diagonal staircase (dy=-5)!",
                baritone.process.diamond.HumanResourceScanner.hasLavaAhead(
                        deepLavaWorld.toBsi(), new BlockPos(186, -14, 90), 1, 0, 4));

        // 49. Underground charcoal smelting MUST keep >= 3 reserve logs (never drain wood to 1p & trap
        //     bare-handed underground!), AND RETURN_TO_SURFACE monotone water-ceiling escape MUST activate
        //     for deep flooded underground aquifers at Y=-22 (not just oceans at Y >= 28! Exact World 2
        //     43:00..75:00 softlock!).
        List<ItemStack> lowLogUnderground = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        lowLogUnderground.set(0, new ItemStack(Items.IRON_PICKAXE, 1));
        lowLogUnderground.set(1, new ItemStack(Items.IRON_SWORD, 1));
        lowLogUnderground.set(2, new ItemStack(Items.CRAFTING_TABLE, 1));
        lowLogUnderground.set(3, new ItemStack(Items.FURNACE, 2));
        lowLogUnderground.set(4, new ItemStack(Items.COOKED_BEEF, 8));
        lowLogUnderground.set(5, new ItemStack(Items.TORCH, 1));
        lowLogUnderground.set(6, new ItemStack(Items.OAK_LOG, 3));
        var dKeep3Logs = DiamondLoopPlanner.decide(
                SurvivalInventorySnapshot.from(lowLogUnderground, new ItemStack(Items.SHIELD, 1),
                        Map.of(net.minecraft.world.entity.EquipmentSlot.CHEST, new ItemStack(Items.IRON_CHESTPLATE, 1))),
                DiamondLoopPlanner.WorldContext.of(-54, false),
                cfg3Picks1Armor
        );
        assertEquals("With only 3 logs left and 1 torch underground, must RETURN_TO_SURFACE preserving those 3 logs for emergency pickaxes!",
                DiamondLoopPlanner.ActionType.RETURN_TO_SURFACE, dKeep3Logs.action());
        lowLogUnderground.set(6, new ItemStack(Items.OAK_LOG, 7));
        var dSmeltKeep3 = DiamondLoopPlanner.decide(
                SurvivalInventorySnapshot.from(lowLogUnderground, new ItemStack(Items.SHIELD, 1),
                        Map.of(net.minecraft.world.entity.EquipmentSlot.CHEST, new ItemStack(Items.IRON_CHESTPLATE, 1))),
                DiamondLoopPlanner.WorldContext.of(-54, false),
                cfg3Picks1Armor
        );
        assertEquals("With 7 logs underground, should smelt charcoal", Items.CHARCOAL, dSmeltKeep3.item());
        assertTrue("Charcoal batch from 7 logs underground must be <= 4 (preserving >= 3 reserve logs!), got " + dSmeltKeep3.count(),
                dSmeltKeep3.count() <= 4);

        baritone.pathing.calc.InMemoryTestWorld deepAquifer = new baritone.pathing.calc.InMemoryTestWorld();
        deepAquifer.fillBox(-12, -20, -196, -8, -14, -192, Blocks.WATER.defaultBlockState());
        assertTrue("Deep underground flooded aquifer at Y=-22 must trigger isUnderDeepWaterCeiling!",
                baritone.process.DiamondLoopProcess.isUnderDeepWaterCeiling(deepAquifer.toBsi(), new BlockPos(-10, -22, -195)));
        assertTrue("Monotone water-ceiling escape MUST activate at Y=-22 (not just oceans at Y >= 28)!",
                baritone.process.DiamondLoopProcess.shouldUseMonotoneWaterCeilingEscape(-22, true, false));
        assertTrue("Monotone water-ceiling escape MUST activate when stairBypassing triggers at Y=-22!",
                baritone.process.DiamondLoopProcess.shouldUseMonotoneWaterCeilingEscape(-22, false, true));

        // 50. CombatProcess tactical retreat MUST NOT quantize close threats (<= 8m) to 4x4 (which snapped
        //     a Zombie at (106,20,-30) to (104,20,-32) on the OPPOSITE side of player at (105,20,-31) and
        //     ran straight into it!) AND MUST stand & fight/knock back a solo melee mob within 3.0m even
        //     without a shield at <= 8 HP (exact World 2 09:19 death)!
        BlockPos playerAtTunnel = new BlockPos(105, 20, -31);
        BlockPos closeZombie = new BlockPos(106, 20, -30);
        BlockPos farSkeleton = new BlockPos(125, 20, -30);
        BlockPos[] resolvedRetreat = baritone.process.CombatProcess.quantizeRetreatAvoidPositions(
                new BlockPos[]{closeZombie, farSkeleton}, playerAtTunnel);
        assertEquals("Close threat within 8m must preserve exact BlockPos (never flip sides via 4x4 quantization!)",
                closeZombie, resolvedRetreat[0]);
        assertEquals("Distant threat (> 8m) still quantizes to 4x4 for cache stability",
                new BlockPos(124, 20, -32), resolvedRetreat[1]);
        assertTrue("Solo melee attacker at 1.1m MUST be fought/knocked back even at low HP without a shield!",
                baritone.process.CombatProcess.shouldStandAndFightSoloMelee(1, 1.1));
        assertFalse("Multiple melee attackers (2+) should keep retreating rather than tanking a swarm",
                baritone.process.CombatProcess.shouldStandAndFightSoloMelee(2, 2.0));

        // 51. Ranged-threat retreat radius MUST exceed Skeleton bow range (26.0m vs 16.0m — exact World 3
        //     13:00 death where GoalRunAway(16.0) stopped at "All done" 12.8m from a Skeleton!), AND
        //     unarmored nighttime surface gathering must descend immediately once 48p wood + 24 food + torches are ready!
        baritone.process.combat.TargetSnapshot nightSkeleton = new baritone.process.combat.TargetSnapshot(
                77, new net.minecraft.world.phys.Vec3(280, 69, 255), new net.minecraft.world.phys.Vec3(280, 70.5, 255),
                net.minecraft.world.phys.Vec3.ZERO, 12.8, 1.99, 20.0f, 20.0f, true,
                0.0f, true, true, true, true, false,
                java.util.EnumSet.of(baritone.process.combat.ThreatTrait.RANGED)
        );
        assertTrue("Retreat radius against a Skeleton MUST be >= 26.0m (well outside 16m bow range!)",
                baritone.process.CombatProcess.computeRetreatDistance(List.of(nightSkeleton), false) >= 26.0);

        List<ItemStack> nightSurfaceReady = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        nightSurfaceReady.set(0, new ItemStack(Items.STONE_PICKAXE, 1));
        nightSurfaceReady.set(1, new ItemStack(Items.STONE_SWORD, 1));
        nightSurfaceReady.set(2, new ItemStack(Items.STONE_AXE, 1));
        nightSurfaceReady.set(3, new ItemStack(Items.CRAFTING_TABLE, 1));
        nightSurfaceReady.set(4, new ItemStack(Items.FURNACE, 1));
        nightSurfaceReady.set(5, new ItemStack(Items.COOKED_BEEF, 4)); // 32 food
        nightSurfaceReady.set(6, new ItemStack(Items.TORCH, 32));
        nightSurfaceReady.set(7, new ItemStack(Items.OAK_LOG, 16)); // 64p (below 84p daytime target, above 48p night cap!)
        DiamondLoopPlanner.Config cfg96Wood = new DiamondLoopPlanner.Config(
                -54, 16, true, 3, true, true, true, 96, 2, 36, 8, 24, 7, 3, 1);
        var dNightDescend = DiamondLoopPlanner.decide(
                SurvivalInventorySnapshot.from(nightSurfaceReady, ItemStack.EMPTY, Collections.emptyMap()),
                new DiamondLoopPlanner.WorldContext(70, true, false, false, Collections.emptySet(), true),
                cfg96Wood
        );
        assertEquals("Unarmored on dark nighttime surface with 64p wood + 32 food + 32 torches must descend to MINE_IRON instead of roaming midnight plains!",
                DiamondLoopPlanner.ActionType.MINE_IRON, dNightDescend.action());

        // 52. Monotone water/aquifer ceiling escape hysteresis: once committed to a 24-block escape leg
        //     (escapeActive=true), MUST finish walking out past the aquifer boundary even when stepping
        //     1 block past the edge makes underWaterCeiling=false (exact World 3 54:10..75:00 x=343<->344 ping-pong)!
        assertTrue("Active 24-block aquifer escape leg MUST stay active 1 block past the edge (hysteresis)!",
                baritone.process.DiamondLoopProcess.shouldUseMonotoneWaterCeilingEscape(-24, false, false, true));
        assertFalse("Once surfaced (Y >= 60), water-ceiling escape shuts off cleanly",
                baritone.process.DiamondLoopProcess.shouldUseMonotoneWaterCeilingEscape(64, false, false, true));

        // 53. Late-game inventory clutter cleanup (exact World 5 38:10..74:10 0-free-slot collapse):
        //     must discard cave/mob clutter (ARROW, BOW, RAW_GOLD, GLOW_LICHEN, RAIL) AND superseded
        //     lower-tier gear (WOODEN/STONE pickaxes when holding healthy Diamond Pickaxe, old STONE/IRON
        //     swords when holding Diamond Sword, loose unworn IRON armor pieces) while preserving all essentials!
        List<ItemStack> lateInv = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        lateInv.set(0, new ItemStack(Items.DIAMOND_PICKAXE, 1));
        lateInv.set(1, new ItemStack(Items.DIAMOND_SWORD, 1));
        lateInv.set(2, new ItemStack(Items.COOKED_BEEF, 8));
        lateInv.set(3, new ItemStack(Items.TORCH, 24));
        lateInv.set(4, new ItemStack(Items.OAK_LOG, 12));
        lateInv.set(5, new ItemStack(Items.DIAMOND, 7));
        lateInv.set(6, new ItemStack(Items.COBBLESTONE, 64));
        lateInv.set(9, new ItemStack(Items.STONE_PICKAXE, 1));
        lateInv.set(10, new ItemStack(Items.IRON_SWORD, 1));
        lateInv.set(11, new ItemStack(Items.STONE_SWORD, 1));
        lateInv.set(12, new ItemStack(Items.IRON_CHESTPLATE, 1));
        lateInv.set(13, new ItemStack(Items.ARROW, 5));
        lateInv.set(14, new ItemStack(Items.BOW, 1));
        lateInv.set(15, new ItemStack(Items.RAW_GOLD, 3));
        lateInv.set(16, new ItemStack(Items.GLOW_LICHEN, 2));
        List<Integer> lateDiscard = baritone.process.diamond.InventoryJunkManager.selectDiscardSlots(lateInv, 64);
        assertTrue("Must discard obsolete stone pickaxe when holding healthy Diamond Pickaxe", lateDiscard.contains(9));
        assertTrue("Must discard obsolete iron sword when holding Diamond Sword", lateDiscard.contains(10));
        assertTrue("Must discard obsolete stone sword when holding Diamond Sword", lateDiscard.contains(11));
        assertTrue("Must discard loose superseded iron chestplate in backpack", lateDiscard.contains(12));
        assertTrue("Must discard Skeleton arrows/bow and cave raw gold/glow lichen",
                lateDiscard.contains(13) && lateDiscard.contains(14) && lateDiscard.contains(15) && lateDiscard.contains(16));
        assertFalse("Must NEVER discard Diamond Pickaxe, Diamond Sword, Diamonds, Logs, Torches, Food, or reserve Cobble",
                lateDiscard.contains(0) || lateDiscard.contains(1) || lateDiscard.contains(2)
                        || lateDiscard.contains(3) || lateDiscard.contains(4) || lateDiscard.contains(5) || lateDiscard.contains(6));

        // 54. Drop collector & InventoryJunkManager MUST be 100% disjoint (exact World 1 57:20..59:26
        //     infinite throw-RAW_GOLD -> walk-back-to-pick-up-RAW_GOLD loop!):
        for (net.minecraft.world.item.Item valuable : baritone.process.DiamondLoopProcess.VALUABLE_UNDERGROUND_DROPS) {
            assertFalse("VALUABLE_UNDERGROUND_DROPS item " + valuable + " must NEVER also be in InventoryJunkManager.ALWAYS_JUNK!",
                    baritone.process.diamond.InventoryJunkManager.isAlwaysJunk(valuable));
        }

        // 55. Direct-control emergency lava escape target selector (exact World 4 37:43 death at
        //     (-169, -24, 16) where A* returned openSet=0 inside lava and burned to death in place!):
        baritone.pathing.calc.InMemoryTestWorld lavaPool = new baritone.pathing.calc.InMemoryTestWorld();
        lavaPool.fillBox(-172, -25, 13, -166, -25, 19, Blocks.DEEPSLATE.defaultBlockState());
        lavaPool.fillBox(-170, -24, 15, -168, -24, 17, Blocks.LAVA.defaultBlockState());
        // Dry safe stone ledge 2 blocks away at (-169, -24, 18) with air at -24 & -23
        lavaPool.set(-169, -25, 18, Blocks.DEEPSLATE.defaultBlockState());
        // Distant lower floor at (-171, -26, 11) must NOT beat the adjacent rim!
        lavaPool.set(-171, -27, 11, Blocks.DEEPSLATE.defaultBlockState());
        BlockPos lavaRim = baritone.process.DiamondLoopProcess.findNearestLavaEscapeTarget(
                lavaPool.toBsi(), new BlockPos(-169, -24, 16), 6);
        assertNotNull("Must find nearest dry rim adjacent to the lava pool!", lavaRim);
        assertTrue("Nearest dry lava rim must be within 2 blocks horizontally (not 5 blocks away!), got " + lavaRim,
                Math.hypot(lavaRim.getX() - (-169), lavaRim.getZ() - 16) <= 2.5);

        // 56. Cavern cliff-rim avoidance + MoveExpander additionalWalkOnCost parity + SNEAK edge-clamp
        //     (exact World 4 14:02 33-block cliff fall at (-173, 43, 80) -> (-174, 10, 81)):
        baritone.pathing.calc.InMemoryTestWorld cliffWorld = new baritone.pathing.calc.InMemoryTestWorld();
        // Solid stone ledge at x=-173..-170, y=42, z=78..82; sheer 33-block cavern drop at x=-174 (y=42 down to y=10)!
        cliffWorld.fillBox(-173, 10, 78, -170, 42, 82, Blocks.STONE.defaultBlockState());
        cliffWorld.fillBox(-175, 10, 78, -174, 10, 82, Blocks.STONE.defaultBlockState());
        baritone.utils.ToolSet cliffToolSet = baritone.pathing.calc.InMemoryTestWorld.fakeToolSet();
        baritone.process.explorer.NaturalTerrainCalculationContext tunnelCliffCtx =
                new baritone.process.explorer.NaturalTerrainCalculationContext(
                        cliffWorld.toBsi(), cliffToolSet, true, Collections.emptySet());
        baritone.process.explorer.NaturalTerrainCalculationContext surfaceCliffCtx =
                new baritone.process.explorer.NaturalTerrainCalculationContext(
                        cliffWorld.toBsi(), cliffToolSet, false, Collections.emptySet());
        double rimTunnelPenalty = tunnelCliffCtx.additionalWalkOnCost(-173, 42, 80, Blocks.STONE.defaultBlockState());
        double safeRockPenalty = tunnelCliffCtx.additionalWalkOnCost(-171, 42, 80, Blocks.STONE.defaultBlockState());
        double rimSurfacePenalty = surfaceCliffCtx.additionalWalkOnCost(-173, 42, 80, Blocks.STONE.defaultBlockState());
        assertTrue("Underground tunneling MUST heavily penalize walking on sheer >=5-block cliff rims (>=50), got " + rimTunnelPenalty,
                rimTunnelPenalty >= 50.0);
        assertEquals("Enclosed solid stone away from cliff rim must have zero cliff penalty", 0.0, safeRockPenalty, 1e-6);
        assertTrue("Surface mode must also penalize sheer cliff rims (>0), got " + rimSurfacePenalty,
                rimSurfacePenalty > 0.0);

        // Verify MoveExpander applies additionalWalkOnCost identically to MovementTraverse on cliff rims!
        baritone.pathing.calc.SearchCachePool.SearchBuffers cliffBuf = baritone.pathing.calc.SearchCachePool.acquire();
        tunnelCliffCtx.claimSearchCaches(cliffBuf);
        try {
            final double[] traverseRimCost = {Double.NaN};
            final double[] traverseInlandCost = {Double.NaN};
            baritone.pathing.calc.MoveExpander.expandNode(tunnelCliffCtx, cliffBuf, -172, 43, 80,
                    (dx, dy, dz, cost, ord, outDir) -> {
                        if (dx == -173 && dy == 43 && dz == 80) {
                            traverseRimCost[0] = cost;
                        } else if (dx == -171 && dy == 43 && dz == 80) {
                            traverseInlandCost[0] = cost;
                        }
                    });
            double legacyRimCost = baritone.pathing.movement.movements.MovementTraverse.cost(tunnelCliffCtx, -172, 43, 80, -173, 80);
            assertEquals("MoveExpander traverse cost must match MovementTraverse.cost 100% identically!",
                    legacyRimCost, traverseRimCost[0], 1e-9);
            assertTrue("MoveExpander traverse onto cliff rim (-173,43,80) must include the +55 cliff penalty (got rim="
                            + traverseRimCost[0] + " vs inland=" + traverseInlandCost[0] + ")",
                    traverseRimCost[0] - traverseInlandCost[0] >= 35.0);
        } finally {
            tunnelCliffCtx.releaseSearchCaches();
            baritone.pathing.calc.SearchCachePool.release(cliffBuf);
        }

        // Verify SNEAK edge-clamp helper engages on deep-drop ledges & exposed-ledge yaw turns, never in air/water
        assertTrue("Must hold SNEAK on ground beside >=4-block deep drop",
                baritone.pathing.movement.MovementHelper.shouldSneakOnLedge(true, false, true, false, true));
        assertTrue("Must hold SNEAK while braking for yaw turn on an exposed drop ledge",
                baritone.pathing.movement.MovementHelper.shouldSneakOnLedge(true, false, false, true, true));
        assertFalse("Must NOT hold SNEAK on safe flat ground with no drop",
                baritone.pathing.movement.MovementHelper.shouldSneakOnLedge(true, false, false, true, false));
        assertFalse("Must NOT hold SNEAK in midair or in water",
                baritone.pathing.movement.MovementHelper.shouldSneakOnLedge(false, false, true, true, true)
                        || baritone.pathing.movement.MovementHelper.shouldSneakOnLedge(true, true, true, true, true));

        // 57. Unshielded swelling-Creeper cave survival (exact World 5 08:22 death at (71->72, 37, 215)
        //     where GoalRunAway(24.0) rejected the safe West dead-end and routed straight INTO the Creeper at (74,37,215)!):
        assertTrue("Swelling Creeper urgent retreat distance must clear blast/defuse radius (~9.5m) without demanding 24m",
                baritone.process.human.SafetyRetreatProcess.resolveRetreatGoalDistance(true) >= 8.5
                        && baritone.process.human.SafetyRetreatProcess.resolveRetreatGoalDistance(true) <= 12.0);
        assertTrue("Normal non-Creeper retreat distance remains 24m",
                baritone.process.human.SafetyRetreatProcess.resolveRetreatGoalDistance(false) >= 20.0);
        assertTrue("Stepping from x=71 -> x=72 toward swelling Creeper at x=74 MUST be flagged as stepping closer!",
                baritone.process.human.SafetyRetreatProcess.pathStepsCloserToThreat(
                        new net.minecraft.world.phys.Vec3(71.5, 37.0, 215.5),
                        new net.minecraft.world.phys.Vec3(74.5, 37.0, 215.5),
                        new BlockPos(72, 37, 215)));
        assertFalse("Stepping from x=71 -> x=70 away from Creeper at x=74 must NOT be flagged",
                baritone.process.human.SafetyRetreatProcess.pathStepsCloserToThreat(
                        new net.minecraft.world.phys.Vec3(71.5, 37.0, 215.5),
                        new net.minecraft.world.phys.Vec3(74.5, 37.0, 215.5),
                        new BlockPos(70, 37, 215)));
        baritone.pathing.calc.InMemoryTestWorld creeperCave = new baritone.pathing.calc.InMemoryTestWorld();
        creeperCave.fillBox(69, 36, 214, 76, 36, 216, Blocks.STONE.defaultBlockState());
        BlockPos blastShieldPos = baritone.process.human.SafetyRetreatProcess.findBlastShieldBlockPos(
                new BlockPos(71, 37, 215),
                new net.minecraft.world.phys.Vec3(71.5, 37.0, 215.5),
                new net.minecraft.world.phys.Vec3(74.5, 37.0, 215.5),
                creeperCave.toBsi());
        assertEquals("Blast-shield block MUST be placed directly at (72, 37, 215) between player and Creeper!",
                new BlockPos(72, 37, 215), blastShieldPos);
        assertTrue("Swelling Creeper inner core avoidance must be >= 100x",
                baritone.utils.pathing.Avoidance.creeperAvoidanceCoefficient(true, 1.5) >= 100.0);

        // 58. Water/aquifer ceiling escape anti-oscillation + deep-to-sea-level water scan (exact World 5
        //     39:00..75:00 x=113 <-> x=141 180-degree ping-pong under an ocean/aquifer at Y=17!):
        baritone.pathing.calc.InMemoryTestWorld aquiferWorld = new baritone.pathing.calc.InMemoryTestWorld();
        // Ocean sitting at Y=48..62 above (117, 18, -52) and at (117, 18, -36), (101, 18, -52), (117, 18, -68),
        // while ONLY East (133, 18, -52) — the exact corridor we just came from! — is dry at dist=16.
        aquiferWorld.fillBox(117, 48, -52, 117, 62, -52, Blocks.WATER.defaultBlockState());
        aquiferWorld.fillBox(117, 48, -36, 117, 62, -36, Blocks.WATER.defaultBlockState());
        aquiferWorld.fillBox(101, 48, -52, 101, 62, -52, Blocks.WATER.defaultBlockState());
        aquiferWorld.fillBox(117, 48, -68, 117, 62, -68, Blocks.WATER.defaultBlockState());
        assertTrue("isUnderDeepWaterCeiling at Y=18 MUST detect ocean/aquifer water at Y=48..62!",
                baritone.process.DiamondLoopProcess.isUnderDeepWaterCeiling(
                        aquiferWorld.toBsi(), new BlockPos(117, 18, -52)));
        // After walking West (dir=2), forbiddenDir = (2+2)&3 = 0 (+X East). MUST NEVER reverse back East to 0!
        int chosenEscapeDir = baritone.process.DiamondLoopProcess.chooseDryLandEscapeDirIndex(
                aquiferWorld.toBsi(),
                new BlockPos(117, 18, -52),
                new BlockPos(52, 65, 156),
                (cx, cz) -> true,
                0);
        assertNotEquals("Aquifer escape MUST NOT reverse 180 degrees back East (dir=0) into the exact corridor we just left!",
                0, chosenEscapeDir);

        // 59. Never mine blind in pitch-black darkness (torches=0) AND preserve final armor diamonds when
        //     raw iron can craft the replacement pickaxe (exact World 1 58:00..75:00 blind mining timeout!):
        List<ItemStack> blindDarkInv = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        blindDarkInv.set(0, new ItemStack(Items.DIAMOND_PICKAXE, 1));
        blindDarkInv.set(1, new ItemStack(Items.DIAMOND_SWORD, 1));
        blindDarkInv.set(2, new ItemStack(Items.COOKED_BEEF, 4));
        blindDarkInv.set(3, new ItemStack(Items.DIAMOND, 5));
        blindDarkInv.set(4, new ItemStack(Items.CRAFTING_TABLE, 1));
        blindDarkInv.set(5, new ItemStack(Items.FURNACE, 1));
        Map<net.minecraft.world.entity.EquipmentSlot, ItemStack> worn3Final = new java.util.EnumMap<>(net.minecraft.world.entity.EquipmentSlot.class);
        worn3Final.put(net.minecraft.world.entity.EquipmentSlot.HEAD, new ItemStack(Items.DIAMOND_HELMET));
        worn3Final.put(net.minecraft.world.entity.EquipmentSlot.LEGS, new ItemStack(Items.DIAMOND_LEGGINGS));
        worn3Final.put(net.minecraft.world.entity.EquipmentSlot.FEET, new ItemStack(Items.DIAMOND_BOOTS));
        var dBlindNoTorches = DiamondLoopPlanner.decide(
                SurvivalInventorySnapshot.from(blindDarkInv, new ItemStack(Items.SHIELD), worn3Final),
                DiamondLoopPlanner.WorldContext.of(-54, false),
                DiamondLoopPlanner.Config.defaults()
        );
        assertEquals("With 0 torches & 0 wood underground (even with 3/4 diamond armor!), MUST return to surface instead of mining blind at light=0!",
                DiamondLoopPlanner.ActionType.RETURN_TO_SURFACE, dBlindNoTorches.action());

        // With 2 logs + 2 planks + healthy Diamond Pick/Sword + 0 torches, smelt charcoal down to 1 reserve log!
        blindDarkInv.set(6, new ItemStack(Items.OAK_LOG, 2));
        blindDarkInv.set(7, new ItemStack(Items.OAK_PLANKS, 2));
        var dLateCharcoal = DiamondLoopPlanner.decide(
                SurvivalInventorySnapshot.from(blindDarkInv, new ItemStack(Items.SHIELD), worn3Final),
                DiamondLoopPlanner.WorldContext.of(-54, false),
                DiamondLoopPlanner.Config.defaults()
        );
        assertEquals("With 2 logs + 2 planks and healthy diamond tools underground at 0 torches, must smelt charcoal for torches!",
                Items.CHARCOAL, dLateCharcoal.item());

        // With frozen dur=15 Diamond Pick + 5 diamonds + 3 raw iron + 3/4 diamond armor, smelt raw iron for Iron Pick
        // instead of burning 3 of the final 5 diamonds on a 2nd Diamond Pickaxe!
        ItemStack wornOutDiaPick = new ItemStack(Items.DIAMOND_PICKAXE, 1);
        wornOutDiaPick.setDamageValue(wornOutDiaPick.getMaxDamage() - 15);
        List<ItemStack> saveFinalDiaInv = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        saveFinalDiaInv.set(0, wornOutDiaPick);
        saveFinalDiaInv.set(1, new ItemStack(Items.DIAMOND_SWORD, 1));
        saveFinalDiaInv.set(2, new ItemStack(Items.COOKED_BEEF, 4));
        saveFinalDiaInv.set(3, new ItemStack(Items.TORCH, 12));
        saveFinalDiaInv.set(4, new ItemStack(Items.DIAMOND, 5));
        saveFinalDiaInv.set(5, new ItemStack(Items.RAW_IRON, 3));
        saveFinalDiaInv.set(6, new ItemStack(Items.OAK_PLANKS, 8));
        saveFinalDiaInv.set(7, new ItemStack(Items.CRAFTING_TABLE, 1));
        saveFinalDiaInv.set(8, new ItemStack(Items.FURNACE, 1));
        var dPreserveFinalDia = DiamondLoopPlanner.decide(
                SurvivalInventorySnapshot.from(saveFinalDiaInv, new ItemStack(Items.SHIELD), worn3Final),
                DiamondLoopPlanner.WorldContext.of(-54, false),
                DiamondLoopPlanner.Config.defaults()
        );
        assertEquals("With 3/4 diamond armor + 5 diamonds + 3 raw iron and worn-out Diamond Pick, MUST smelt raw iron for Iron Pick instead of burning 3 final diamonds!",
                Items.RAW_IRON, dPreserveFinalDia.item());

        // 60. MC 26.3 Sulfur/Cinnabar cave junk classification + essential-item fallback keep-list +
        //     barren sulfur poke-hole skip (exact World 5 61:40..75:00 free=0 softlock with 23 stacks
        //     of minecraft:sulfur / minecraft:cinnabar / minecraft:sulfur_spike!):
        assertTrue("MC 26.3 sulfur, potent_sulfur, cinnabar, and sulfur_spike MUST be classified as always-junk",
                baritone.process.diamond.InventoryJunkManager.isAlwaysJunk(Items.SULFUR)
                        && baritone.process.diamond.InventoryJunkManager.isAlwaysJunk(Items.POTENT_SULFUR)
                        && baritone.process.diamond.InventoryJunkManager.isAlwaysJunk(Items.CINNABAR)
                        && baritone.process.diamond.InventoryJunkManager.isAlwaysJunk(Items.SULFUR_SPIKE));
        List<ItemStack> sulfurCloggedInv = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        sulfurCloggedInv.set(0, new ItemStack(Items.CRAFTING_TABLE, 1));
        sulfurCloggedInv.set(1, new ItemStack(Items.STONE_AXE, 1));
        sulfurCloggedInv.set(2, new ItemStack(Items.COOKED_PORKCHOP, 3));
        sulfurCloggedInv.set(3, new ItemStack(Items.STONE_SWORD, 1));
        sulfurCloggedInv.set(4, new ItemStack(Items.TORCH, 20));
        sulfurCloggedInv.set(5, new ItemStack(Items.COBBLESTONE, 64));
        sulfurCloggedInv.set(6, new ItemStack(Items.OAK_LOG, 9));
        sulfurCloggedInv.set(7, new ItemStack(Items.FURNACE, 2));
        sulfurCloggedInv.set(8, new ItemStack(Items.DIAMOND, 4));
        sulfurCloggedInv.set(9, new ItemStack(Items.SULFUR, 64));
        sulfurCloggedInv.set(10, new ItemStack(Items.CINNABAR, 64));
        sulfurCloggedInv.set(11, new ItemStack(Items.SULFUR_SPIKE, 10));
        // Even an unrecognized random decorative block must be discarded via the essential keep-list fallback!
        sulfurCloggedInv.set(12, new ItemStack(Items.PRISMARINE_SHARD, 16));
        List<Integer> sulfurDiscard = baritone.process.diamond.InventoryJunkManager.selectDiscardSlots(sulfurCloggedInv, 64);
        assertTrue("Must discard sulfur, cinnabar, sulfur_spike, AND unrecognized non-essential clutter!",
                sulfurDiscard.contains(9) && sulfurDiscard.contains(10) && sulfurDiscard.contains(11) && sulfurDiscard.contains(12));
        assertFalse("Must preserve crafting table, axe, food, sword, torches, cobble reserve, logs, furnace, and diamonds!",
                sulfurDiscard.contains(0) || sulfurDiscard.contains(1) || sulfurDiscard.contains(2)
                        || sulfurDiscard.contains(3) || sulfurDiscard.contains(4) || sulfurDiscard.contains(5)
                        || sulfurDiscard.contains(6) || sulfurDiscard.contains(7) || sulfurDiscard.contains(8));

        baritone.pathing.calc.InMemoryTestWorld sulfurCave = new baritone.pathing.calc.InMemoryTestWorld();
        sulfurCave.fillBox(350, 15, 248, 354, 19, 252, Blocks.SULFUR.defaultBlockState());
        sulfurCave.set(352, 17, 250, Blocks.AIR.defaultBlockState());
        sulfurCave.set(352, 18, 250, Blocks.AIR.defaultBlockState());
        assertFalse("Must NOT waste pickaxe durability digging poke-holes into barren sulfur/cinnabar rock!",
                baritone.process.DiamondLoopProcess.isSafePokeBlock(sulfurCave.toBsi(), new BlockPos(353, 18, 250)));
        assertTrue("Must detect barren sulfur biome around feet to punch straight through!",
                baritone.process.DiamondLoopProcess.isInBarrenSulfurBiome(sulfurCave.toBsi(), new BlockPos(352, 17, 250)));

        // 61. Staircase tooFar + Y-progress anti-yo-yo (exact World 5 31:40..47:00 15-minute
        //     (41, 50, 203) <-> (42, 43, 201) loop where A* climbed back up trying to detour East,
        //     tripped tooFar, zeroed stairConsecutiveFails, and re-emitted the exact same East heading!):
        SafeBranchMineController stairYoyoCtrl = new SafeBranchMineController();
        BlockPos topShaft = new BlockPos(41, 50, 203);
        BlockPos stairWp1 = stairYoyoCtrl.nextStairWaypoint(topShaft, 16, false, false);
        assertEquals(42, stairWp1.getY());
        int dir1X = stairYoyoCtrl.stairDirX();
        int dir1Z = stairYoyoCtrl.stairDirZ();
        BlockPos botShaft2 = new BlockPos(42, 42, 201);
        BlockPos stairWp2 = stairYoyoCtrl.nextStairWaypoint(botShaft2, 16, false, false); // advances to (50, 34, 201)
        assertEquals("Should advance deeper along initial heading on genuine Y progress", 34, stairWp2.getY());
        // Now simulate A* climbing back UP to (41, 51, 203) -> distSq to (50, 34, 201) = 81 + 289 + 4 = 374 > 324 (tooFar!)
        BlockPos climbedBack = new BlockPos(41, 51, 203);
        stairYoyoCtrl.nextStairWaypoint(climbedBack, 16, false, false);
        assertFalse("tooFar detour climb MUST rotate stairDirIndex away from the blocked heading instead of re-emitting it!",
                stairYoyoCtrl.stairDirX() == dir1X && stairYoyoCtrl.stairDirZ() == dir1Z);
        // Repeatedly reaching Y=42 without beating best depth (42) must escalate to horizontal bypass mode!
        stairYoyoCtrl.nextStairWaypoint(new BlockPos(41, 42, 203), 16, false, false);
        assertTrue("Reaching Y=42 repeatedly without beating best depth must escalate to horizontal bypass mode!",
                stairYoyoCtrl.isStairBypassing() || (stairYoyoCtrl.stairDirX() != dir1X || stairYoyoCtrl.stairDirZ() != dir1Z));

        // 62. Iron pickaxe conservation on MC 26.3 sulfur/cinnabar stone-layer blocks + 3-pickaxe deep reserve:
        assertTrue("ToolSet.shouldConserveIronPickaxe must conserve iron pickaxes on sulfur & cinnabar!",
                baritone.utils.ToolSet.shouldConserveIronPickaxe(
                        new ItemStack(Items.IRON_PICKAXE), Blocks.SULFUR.defaultBlockState(), true, true)
                        && baritone.utils.ToolSet.shouldConserveIronPickaxe(
                                new ItemStack(Items.IRON_PICKAXE), Blocks.CINNABAR.defaultBlockState(), true, true));
        assertEquals("Default diamondLoopMinIronPickaxesBeforeDeep must be 2 (paired with Fix #78 low-iron deepslate conservation to avoid over-mining unused iron at Y=16!)",
                Integer.valueOf(2), baritone.Baritone.settings().diamondLoopMinIronPickaxesBeforeDeep.defaultValue);

        // 63. Late-game quick surface restock (exact World 4 70:40..75:00 over-farming 120p wood + 40 food
        //     on the surface when already wearing 3/4 diamond armor + Diamond Pick/Sword + 3 diamonds!):
        List<ItemStack> quickRestockInv = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        quickRestockInv.set(0, new ItemStack(Items.DIAMOND_PICKAXE, 1));
        quickRestockInv.set(1, new ItemStack(Items.DIAMOND_SWORD, 1));
        quickRestockInv.set(2, new ItemStack(Items.COOKED_BEEF, 3)); // 24 food (>= 20 quick target, < 36 fresh target!)
        quickRestockInv.set(3, new ItemStack(Items.TORCH, 20)); // >= 20 quick target (< 24 fresh target!)
        quickRestockInv.set(4, new ItemStack(Items.OAK_LOG, 8)); // 32p (>= 28p quick target, < 116p fresh target!)
        quickRestockInv.set(5, new ItemStack(Items.DIAMOND, 3));
        quickRestockInv.set(6, new ItemStack(Items.CRAFTING_TABLE, 1));
        quickRestockInv.set(7, new ItemStack(Items.FURNACE, 1));
        DiamondLoopPlanner.Config cfg128Wood = new DiamondLoopPlanner.Config(
                -54, 16, true, 3, true, true, true, 128, 2, 36, 8, 24, 7, 3, 1);
        var dQuickRestockDescend = DiamondLoopPlanner.decide(
                SurvivalInventorySnapshot.from(quickRestockInv, new ItemStack(Items.SHIELD), worn3Final),
                DiamondLoopPlanner.WorldContext.of(72, true),
                cfg128Wood
        );
        assertEquals("Late-game surface restock with 3/4 diamond armor + 32p wood + 24 food + 20 torches MUST immediately descend instead of farming 128p wood + 36 food!",
                DiamondLoopPlanner.ActionType.DESCEND_TO_DIAMOND, dQuickRestockDescend.action());

        // 64. Optimal MC 26.3 diamond depth (Y=-56 -> Y=-55 poke-hole peak density), horizontal
        //     lava lookahead ignoring sealed deep lava beneath solid floor, and illuminated poke depth:
        assertEquals("Default diamondLoopTargetY must be -56 (Y=-55 eye poke-holes, Y=-54 lava-free ceiling, Y=-57 bedrock-free floor)",
                Integer.valueOf(-56), baritone.Baritone.settings().diamondLoopTargetY.defaultValue);
        assertEquals(4, baritone.process.DiamondLoopProcess.computeIlluminatedPokeDepth(5));
        assertEquals(4, baritone.process.DiamondLoopProcess.computeIlluminatedPokeDepth(12));
        assertEquals(3, baritone.process.DiamondLoopProcess.computeIlluminatedPokeDepth(4));
        assertEquals(0, baritone.process.DiamondLoopProcess.computeIlluminatedPokeDepth(1));
        assertEquals(0, baritone.process.DiamondLoopProcess.computeIlluminatedPokeDepth(0));

        baritone.pathing.calc.InMemoryTestWorld sealedDeepLava = new baritone.pathing.calc.InMemoryTestWorld();
        for (int x = 0; x <= 6; x++) {
            for (int z = -2; z <= 2; z++) {
                sealedDeepLava.set(x, -57, z, Blocks.DEEPSLATE.defaultBlockState()); // solid floor at dy=-1
                sealedDeepLava.set(x, -56, z, Blocks.AIR.defaultBlockState());
                sealedDeepLava.set(x, -55, z, Blocks.AIR.defaultBlockState());
                sealedDeepLava.set(x, -54, z, Blocks.DEEPSLATE.defaultBlockState());
            }
        }
        sealedDeepLava.set(3, -58, 0, Blocks.LAVA.defaultBlockState()); // sealed lava at dy=-2 below solid floor
        assertFalse("Horizontal branch mining at Y=-56 must NOT falsely abort over deep lava sealed under solid deepslate floor!",
                baritone.process.diamond.HumanResourceScanner.hasLavaAheadHorizontal(
                        sealedDeepLava.toBsi(), new BlockPos(0, -56, 0), 1, 0, 4));
        assertTrue("Descending staircase lookahead MUST still flag lava at dy=-2..dy=-5!",
                baritone.process.diamond.HumanResourceScanner.hasLavaAhead(
                        sealedDeepLava.toBsi(), new BlockPos(0, -56, 0), 1, 0, 4));
        sealedDeepLava.set(3, -57, 0, Blocks.AIR.defaultBlockState()); // open pit at dy=-1 into lava at dy=-2!
        assertTrue("Horizontal branch mining MUST flag deep lava exposed beneath an open floor pit!",
                baritone.process.diamond.HumanResourceScanner.hasLavaAheadHorizontal(
                        sealedDeepLava.toBsi(), new BlockPos(0, -56, 0), 1, 0, 4));
        sealedDeepLava.set(3, -57, 0, Blocks.DEEPSLATE.defaultBlockState());
        sealedDeepLava.set(3, -55, 0, Blocks.LAVA.defaultBlockState()); // lava at head level (dy=+1)
        assertTrue("Horizontal branch mining MUST flag lava at head/feet/floor/ceiling (dy=-1..+2)!",
                baritone.process.diamond.HumanResourceScanner.hasLavaAheadHorizontal(
                        sealedDeepLava.toBsi(), new BlockPos(0, -56, 0), 1, 0, 4));

        // 65. Multi-mob night pack survival, non-freezing retreat shielding, and light-armor midnight
        //     surface wood cap (exact World 4 37:18 death to Parched + Spear-Husk pack in midnight desert!):
        var parchedAiming = new baritone.process.combat.TargetSnapshot(
                701, new net.minecraft.world.phys.Vec3(4.2, 69, 0), new net.minecraft.world.phys.Vec3(4.2, 70.5, 0),
                net.minecraft.world.phys.Vec3.ZERO, 4.2, 1.99, 20.0f, 20.0f, true,
                0.0f, false, false, true, false, true,
                java.util.EnumSet.of(baritone.process.combat.ThreatTrait.RANGED, baritone.process.combat.ThreatTrait.UNDEAD)
        );
        var spearHuskClose = new baritone.process.combat.TargetSnapshot(
                702, new net.minecraft.world.phys.Vec3(3.2, 69, 0), new net.minecraft.world.phys.Vec3(3.2, 70.5, 0),
                net.minecraft.world.phys.Vec3.ZERO, 3.2, 1.95, 20.0f, 20.0f, true,
                0.0f, false, false, true, false, false,
                java.util.EnumSet.of(baritone.process.combat.ThreatTrait.HIGH_BURST_MELEE, baritone.process.combat.ThreatTrait.UNDEAD)
        );
        var swellingCreeperClose = new baritone.process.combat.TargetSnapshot(
                703, new net.minecraft.world.phys.Vec3(4.0, 69, 0), new net.minecraft.world.phys.Vec3(4.0, 70.2, 0),
                net.minecraft.world.phys.Vec3.ZERO, 4.0, 1.7, 20.0f, 20.0f, true,
                0.8f, false, false, true, false, false,
                java.util.EnumSet.of(baritone.process.combat.ThreatTrait.EXPLOSIVE)
        );
        assertNull("findImminentShieldTarget MUST NOT freeze player facing an aiming Parched/Skeleton while a melee Husk is at 3.2m!",
                baritone.process.CombatProcess.findImminentShieldTarget(List.of(parchedAiming, spearHuskClose), null));
        assertNotNull("findImminentShieldTarget MUST still shield against an aiming Parched/Skeleton when no melee mob is crowding!",
                baritone.process.CombatProcess.findImminentShieldTarget(List.of(parchedAiming), null));
        assertEquals("findImminentShieldTarget MUST still block a swelling Creeper even with a melee mob nearby!",
                swellingCreeperClose.aimPoint,
                baritone.process.CombatProcess.findImminentShieldTarget(List.of(swellingCreeperClose, spearHuskClose), null));
        assertTrue("Lightly armored (6 armor) player in DEFEND mode MUST retreat instead of melee-charging a Parched + Spear-Husk pack!",
                baritone.process.combat.CombatTactics.shouldAvoidUnsafeMeleeCharge(
                        true, parchedAiming, List.of(parchedAiming, spearHuskClose), true, 6, 3.0, false));
        assertFalse("Solo Parched with shield + 6 armor still engages in melee!",
                baritone.process.combat.CombatTactics.shouldAvoidUnsafeMeleeCharge(
                        true, parchedAiming, List.of(parchedAiming), true, 6, 3.0, false));
        assertFalse("Heavily armored (16 armor) player can engage Parched + Spear-Husk pack!",
                baritone.process.combat.CombatTactics.shouldAvoidUnsafeMeleeCharge(
                        true, parchedAiming, List.of(parchedAiming, spearHuskClose), true, 16, 3.0, false));

        List<ItemStack> midnightDesertInv = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        midnightDesertInv.set(0, new ItemStack(Items.DIAMOND_PICKAXE, 1));
        midnightDesertInv.set(1, new ItemStack(Items.DIAMOND_SWORD, 1));
        midnightDesertInv.set(2, new ItemStack(Items.OAK_LOG, 15)); // 60p wood (>= 56p light-armor midnight cap!)
        midnightDesertInv.set(3, new ItemStack(Items.TORCH, 4));
        midnightDesertInv.set(4, new ItemStack(Items.COOKED_BEEF, 1)); // 8 food (< 24)
        midnightDesertInv.set(5, new ItemStack(Items.CRAFTING_TABLE, 1));
        midnightDesertInv.set(6, new ItemStack(Items.FURNACE, 1));
        Map<net.minecraft.world.entity.EquipmentSlot, ItemStack> wornIronChest = new EnumMap<>(net.minecraft.world.entity.EquipmentSlot.class);
        wornIronChest.put(net.minecraft.world.entity.EquipmentSlot.CHEST, new ItemStack(Items.IRON_CHESTPLATE));
        var dMidnightCap = DiamondLoopPlanner.decide(
                SurvivalInventorySnapshot.from(midnightDesertInv, new ItemStack(Items.SHIELD), wornIronChest),
                new DiamondLoopPlanner.WorldContext(70, true, false, false, Collections.emptySet(), true),
                cfg128Wood
        );
        assertEquals("At midnight on surface with 1 Iron Chestplate + 60p wood + low food, MUST NOT roam 285 blocks for 128p wood (must gather food instead)!",
                DiamondLoopPlanner.ActionType.GATHER_FOOD, dMidnightCap.action());

        // 66. Hotbar stone-pickaxe conservation slot selection + no Y<0 descent bounceback
        //     (exact World 5 17:20..47:20 25-minute MINE_IRON stall where Stone Pickaxe sat in main inv
        //     while Iron Pickaxes burned on Y=16 stone, and Y=-6 descent bounced back up to Y=16!):
        List<ItemStack> fullHotbarWithIronPick = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        fullHotbarWithIronPick.set(0, new ItemStack(Items.STONE_SWORD, 1));
        fullHotbarWithIronPick.set(1, new ItemStack(Items.COOKED_BEEF, 5));
        fullHotbarWithIronPick.set(2, new ItemStack(Items.TORCH, 24));
        fullHotbarWithIronPick.set(3, new ItemStack(Items.IRON_PICKAXE, 1));
        fullHotbarWithIronPick.set(4, new ItemStack(Items.STONE_AXE, 1));
        fullHotbarWithIronPick.set(5, new ItemStack(Items.CRAFTING_TABLE, 1));
        fullHotbarWithIronPick.set(6, new ItemStack(Items.FURNACE, 1));
        fullHotbarWithIronPick.set(7, new ItemStack(Items.COBBLESTONE, 64));
        fullHotbarWithIronPick.set(8, new ItemStack(Items.OAK_LOG, 16));
        fullHotbarWithIronPick.set(12, new ItemStack(Items.STONE_PICKAXE, 1));
        assertEquals("Swapping Stone Pickaxe onto full hotbar during stone conservation MUST replace the conserved Iron Pickaxe slot (3), not Sword/Food/Torches!",
                3, baritone.process.DiamondLoopProcess.selectHotbarToolSwapSlot(
                        fullHotbarWithIronPick, Blocks.STONE.defaultBlockState(), true, true));

        // At Y=-6 (already descending into deepslate) with 2 healthy Iron Pickaxes (250 + 250 = 500) + 1 worn (110 = 610 total),
        // MUST keep DESCEND_TO_DIAMOND instead of bouncing 22 blocks back up to Y=16!
        List<ItemStack> descendingTwoIronPicks = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        descendingTwoIronPicks.set(0, new ItemStack(Items.IRON_PICKAXE, 1)); // 250 dur
        descendingTwoIronPicks.set(1, new ItemStack(Items.IRON_PICKAXE, 1)); // 250 dur
        ItemStack wornIronPick = new ItemStack(Items.IRON_PICKAXE, 1);
        wornIronPick.setDamageValue(235); // 15 dur (unhealthy)
        descendingTwoIronPicks.set(2, wornIronPick);
        descendingTwoIronPicks.set(3, new ItemStack(Items.STONE_SWORD, 1));
        descendingTwoIronPicks.set(4, new ItemStack(Items.COOKED_BEEF, 5));
        descendingTwoIronPicks.set(5, new ItemStack(Items.TORCH, 24));
        descendingTwoIronPicks.set(6, new ItemStack(Items.OAK_LOG, 16));
        descendingTwoIronPicks.set(7, new ItemStack(Items.CRAFTING_TABLE, 1));
        descendingTwoIronPicks.set(8, new ItemStack(Items.FURNACE, 2));
        var dNoBounceAtYMinus6 = DiamondLoopPlanner.decide(
                SurvivalInventorySnapshot.from(descendingTwoIronPicks, new ItemStack(Items.SHIELD), wornIronChest),
                DiamondLoopPlanner.WorldContext.of(-6, false),
                cfg128Wood
        );
        assertEquals("At Y=-6 with 2 healthy Iron Pickaxes (500+ dur), MUST keep DESCEND_TO_DIAMOND instead of bouncing back up to Y=16!",
                DiamondLoopPlanner.ActionType.DESCEND_TO_DIAMOND, dNoBounceAtYMinus6.action());

        // 67. InventoryBehavior.selectBestToolSlot MUST respect conserveIronToolsOnStone so it never
        //     kicks Stone Pickaxe off slot 0 and hotbar-ping-pongs with DiamondLoopProcess (exact
        //     World 5 12:00..75:00 softlock where slot 0 Iron Pickaxe <-> slot 22 Stone Pickaxe swapped
        //     back and forth every 4 ticks!):
        List<ItemStack> pingPongInv = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        pingPongInv.set(0, new ItemStack(Items.STONE_PICKAXE, 1));
        pingPongInv.set(22, new ItemStack(Items.IRON_PICKAXE, 1));
        assertEquals("With conserveIronToolsOnStone=true on STONE, InventoryBehavior MUST keep Stone Pickaxe (slot 0) instead of swapping Iron Pickaxe (slot 22) back over it!",
                0, baritone.behavior.InventoryBehavior.selectBestToolSlot(
                        pingPongInv, Blocks.STONE.defaultBlockState(), false, 10, true));
        // When Iron Pickaxe starts on slot 0 and Stone Pickaxe is in slot 22:
        List<ItemStack> ironOnHotbarInv = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        ironOnHotbarInv.set(0, new ItemStack(Items.IRON_PICKAXE, 1));
        ironOnHotbarInv.set(22, new ItemStack(Items.STONE_PICKAXE, 1));
        assertEquals("With conserveIronToolsOnStone=true on STONE, InventoryBehavior MUST skip conserved Iron Pickaxe (slot 0) and select Stone Pickaxe (slot 22)!",
                22, baritone.behavior.InventoryBehavior.selectBestToolSlot(
                        ironOnHotbarInv, Blocks.STONE.defaultBlockState(), false, 10, true));
        assertEquals("With conserveIronToolsOnStone=false (deepslate Y<0), InventoryBehavior MUST NOT skip Iron Pickaxe (slot 0)!",
                0, baritone.behavior.InventoryBehavior.selectBestToolSlot(
                        ironOnHotbarInv, Blocks.STONE.defaultBlockState(), false, 10, false));

        // 68. Self-defense leash MUST NEVER blind CombatProcess to a Spider/melee mob biting us at 1.1m
        //     after TACTICAL_RETREAT ran > leashRadius past engagementAnchor (exact World 5 14:38 death
        //     where player stood frozen in COMBAT_EAT with spider@1.1m at 27.5m from anchor!):
        BlockPos oldAnchor = new BlockPos(69, 35, 156);
        net.minecraft.world.phys.Vec3 retreatedPos = new net.minecraft.world.phys.Vec3(76, 26, 181);
        var spiderAtFace = new baritone.process.combat.TargetSnapshot(
                704, new net.minecraft.world.phys.Vec3(76, 26, 180), new net.minecraft.world.phys.Vec3(76, 26.5, 180),
                net.minecraft.world.phys.Vec3.ZERO, 1.1, 0.9, 16.0f, 16.0f, true,
                0.0f, false, false, true, false, false,
                java.util.EnumSet.of(baritone.process.combat.ThreatTrait.ARTHROPOD)
        );
        assertTrue("Leash check MUST NEVER filter out a hostile spider at 1.1m even when retreated 27.5m past engagementAnchor!",
                baritone.process.combat.CombatTactics.isTargetWithinDefenseBounds(
                        oldAnchor, retreatedPos, spiderAtFace, 10.0, 14.0, false));

        // 69. Tactical retreat MUST raise Shield for a swelling Creeper BEFORE ever counter-attacking a
        //     nearby Zombie at 2.8m (exact World 1 20:02 death where player held full Shield in offhand
        //     while tactical_retreat bypassed raiseShieldFacing to melee zombie@2.8m and got blown up!):
        var zombie28m = new baritone.process.combat.TargetSnapshot(
                705, new net.minecraft.world.phys.Vec3(2.8, -24, 0), new net.minecraft.world.phys.Vec3(2.8, -22.5, 0),
                net.minecraft.world.phys.Vec3.ZERO, 2.8, 1.95, 20.0f, 20.0f, true,
                0.0f, false, false, true, false, false,
                java.util.EnumSet.of(baritone.process.combat.ThreatTrait.UNDEAD)
        );
        assertTrue("With a swelling Creeper at 4.0m + Zombie at 2.8m, tactical retreat MUST block melee counter-attack so Shield blocks the Creeper!",
                baritone.process.CombatProcess.shouldBlockRetreatMeleeForCreeper(List.of(swellingCreeperClose, zombie28m)));
        assertEquals("findImminentSwellingCreeper MUST detect the swelling Creeper within 5.5m!",
                swellingCreeperClose,
                baritone.process.CombatProcess.findImminentSwellingCreeper(List.of(zombie28m, swellingCreeperClose), 5.5));
        assertFalse("Without any swelling Creeper, tactical retreat still allows solo melee counter-attack!",
                baritone.process.CombatProcess.shouldBlockRetreatMeleeForCreeper(List.of(zombie28m)));

        // 70. Conserve low-durability (<= 250) Diamond Pickaxe on Y>=0 stone AND keep lateDiamondSurfaceRestock
        //     active even if Diamond Pickaxe is worn down (exact World 2 64:00..73:10 drain where
        //     diamond(167->15) burned on RETURN_TO_SURFACE stone and reverted surface restock to 140p wood!):
        ItemStack lowDiaPick = new ItemStack(Items.DIAMOND_PICKAXE, 1);
        lowDiaPick.setDamageValue(lowDiaPick.getMaxDamage() - 167); // 167 dur remaining (<= 250)
        ItemStack freshDiaPick = new ItemStack(Items.DIAMOND_PICKAXE, 1); // 1561 dur remaining (> 250)
        assertTrue("Low-durability (167) Diamond Pickaxe MUST be conserved on STONE when conserveSetting=true and Stone Pickaxe is available!",
                baritone.utils.ToolSet.shouldConserveIronPickaxe(lowDiaPick, Blocks.STONE.defaultBlockState(), true, true));
        assertFalse("Fresh (1561) Diamond Pickaxe MUST NOT be conserved on STONE!",
                baritone.utils.ToolSet.shouldConserveIronPickaxe(freshDiaPick, Blocks.STONE.defaultBlockState(), true, true));
        assertFalse("Low-durability Diamond Pickaxe MUST NOT be conserved on DEEPSLATE!",
                baritone.utils.ToolSet.shouldConserveIronPickaxe(lowDiaPick, Blocks.DEEPSLATE.defaultBlockState(), true, true));
        // Late surface restock with worn Diamond Pickaxe (15 dur) + Diamond Sword + 2/4 Diamond Armor + 48p wood + 24 food + 20 torches
        // must NOT farm 128p wood (must immediately proceed to MINE_IRON / DESCEND)!
        List<ItemStack> wornDiaRestockInv = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        ItemStack worn15DiaPick = new ItemStack(Items.DIAMOND_PICKAXE, 1);
        worn15DiaPick.setDamageValue(worn15DiaPick.getMaxDamage() - 15);
        wornDiaRestockInv.set(0, worn15DiaPick);
        wornDiaRestockInv.set(1, new ItemStack(Items.IRON_PICKAXE, 1));
        wornDiaRestockInv.set(2, new ItemStack(Items.DIAMOND_SWORD, 1));
        wornDiaRestockInv.set(3, new ItemStack(Items.OAK_LOG, 12)); // 48p wood
        wornDiaRestockInv.set(4, new ItemStack(Items.TORCH, 20));
        wornDiaRestockInv.set(5, new ItemStack(Items.COOKED_PORKCHOP, 3)); // 24 food
        wornDiaRestockInv.set(6, new ItemStack(Items.CRAFTING_TABLE, 1));
        wornDiaRestockInv.set(7, new ItemStack(Items.FURNACE, 2));
        Map<net.minecraft.world.entity.EquipmentSlot, ItemStack> worn2Dia = new EnumMap<>(net.minecraft.world.entity.EquipmentSlot.class);
        worn2Dia.put(net.minecraft.world.entity.EquipmentSlot.CHEST, new ItemStack(Items.IRON_CHESTPLATE));
        worn2Dia.put(net.minecraft.world.entity.EquipmentSlot.LEGS, new ItemStack(Items.DIAMOND_LEGGINGS));
        worn2Dia.put(net.minecraft.world.entity.EquipmentSlot.FEET, new ItemStack(Items.DIAMOND_BOOTS));
        var dWornLateRestock = DiamondLoopPlanner.decide(
                SurvivalInventorySnapshot.from(wornDiaRestockInv, new ItemStack(Items.SHIELD), worn2Dia),
                DiamondLoopPlanner.WorldContext.of(64, true),
                cfg128Wood
        );
        assertNotEquals("Late surface restock with 2/4 Diamond Armor + Diamond Sword + 48p wood MUST NOT farm 128p wood even if Diamond Pick is worn!",
                DiamondLoopPlanner.ActionType.GATHER_WOOD, dWornLateRestock.action());

        // 71. Preserve final <= 10 armor diamonds (e.g. Helmet 5 + Boots 4 = 9) by NOT burning 3 diamonds
        //     on a 2nd Diamond Pickaxe when a healthy Iron Pickaxe is carried, AND protect the worn
        //     <= 15-durability Diamond Pickaxe from shattering while a backup Iron Pickaxe exists
        //     (exact World 2 57:00..75:00 case where 29 total diamonds were mined but 3 were wasted on Pick #2!):
        assertTrue("Low (15 dur) Diamond Pickaxe MUST be saved on DEEPSLATE when a backup Iron Pickaxe is available!",
                baritone.utils.ToolSet.shouldSaveLowDiamondPickaxe(worn15DiaPick, Blocks.DEEPSLATE.defaultBlockState(), true));
        assertFalse("Low (15 dur) Diamond Pickaxe MUST NOT be saved on OBSIDIAN!",
                baritone.utils.ToolSet.shouldSaveLowDiamondPickaxe(worn15DiaPick, Blocks.OBSIDIAN.defaultBlockState(), true));
        assertFalse("Low (15 dur) Diamond Pickaxe MUST NOT be saved when NO backup Iron/Diamond Pickaxe exists!",
                baritone.utils.ToolSet.shouldSaveLowDiamondPickaxe(worn15DiaPick, Blocks.DEEPSLATE.defaultBlockState(), false));
        List<ItemStack> helmBootsLeftInv = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        helmBootsLeftInv.set(0, worn15DiaPick);
        helmBootsLeftInv.set(1, new ItemStack(Items.IRON_PICKAXE, 1));
        helmBootsLeftInv.set(2, new ItemStack(Items.DIAMOND_SWORD, 1));
        helmBootsLeftInv.set(3, new ItemStack(Items.DIAMOND, 5));
        helmBootsLeftInv.set(4, new ItemStack(Items.OAK_PLANKS, 16));
        helmBootsLeftInv.set(5, new ItemStack(Items.TORCH, 20));
        helmBootsLeftInv.set(6, new ItemStack(Items.COOKED_BEEF, 4));
        helmBootsLeftInv.set(7, new ItemStack(Items.CRAFTING_TABLE, 1));
        helmBootsLeftInv.set(8, new ItemStack(Items.FURNACE, 2));
        Map<net.minecraft.world.entity.EquipmentSlot, ItemStack> wornChestLegs = new EnumMap<>(net.minecraft.world.entity.EquipmentSlot.class);
        wornChestLegs.put(net.minecraft.world.entity.EquipmentSlot.CHEST, new ItemStack(Items.DIAMOND_CHESTPLATE));
        wornChestLegs.put(net.minecraft.world.entity.EquipmentSlot.LEGS, new ItemStack(Items.DIAMOND_LEGGINGS));
        var dSaveForHelmBoots = DiamondLoopPlanner.decide(
                SurvivalInventorySnapshot.from(helmBootsLeftInv, new ItemStack(Items.SHIELD), wornChestLegs),
                DiamondLoopPlanner.WorldContext.of(-56, false),
                cfg128Wood
        );
        assertEquals("With Chest+Legs worn (only Helm+Boots = 9 diamonds left!) + 5 diamonds + healthy Iron Pickaxe, MUST craft DIAMOND_HELMET instead of wasting 3 diamonds on Diamond Pickaxe #2!",
                Items.DIAMOND_HELMET, dSaveForHelmBoots.item());

        // 72. Late-game surface restock food target (16 nutrition = 2 cooked meats) prevents roaming at
        //     night for 2 extra food when already holding 18 nutrition + 3/4 Diamond Armor (exact World 1 73:30):
        List<ItemStack> lateFood18Inv = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        lateFood18Inv.set(0, new ItemStack(Items.DIAMOND_PICKAXE, 1));
        lateFood18Inv.set(1, new ItemStack(Items.DIAMOND_SWORD, 1));
        lateFood18Inv.set(2, new ItemStack(Items.OAK_LOG, 12)); // 48p wood
        lateFood18Inv.set(3, new ItemStack(Items.TORCH, 24));
        lateFood18Inv.set(4, new ItemStack(Items.COOKED_BEEF, 2)); // 16 nutrition (>= 16 quick cap!)
        lateFood18Inv.set(5, new ItemStack(Items.CRAFTING_TABLE, 1));
        lateFood18Inv.set(6, new ItemStack(Items.FURNACE, 2));
        var dLateFood16 = DiamondLoopPlanner.decide(
                SurvivalInventorySnapshot.from(lateFood18Inv, new ItemStack(Items.SHIELD), worn3Final),
                DiamondLoopPlanner.WorldContext.of(89, true),
                cfg128Wood
        );
        assertEquals("Late-game surface restock with 3/4 Diamond Armor + 16 food + 24 torches + 48p wood MUST descend immediately instead of hunting animals!",
                DiamondLoopPlanner.ActionType.DESCEND_TO_DIAMOND, dLateFood16.action());

        // 73. Universal gravel/sand suffocation escape & environmental-damage retaliation guard
        //     (exact World 2 41:58 death where falling gravel triggered CombatProcess step-3 mob blame
        //     on a mob 14m behind rock and froze the player in COMBAT_EAT until suffocating to 0 HP!):
        assertTrue("Suffocation (inWall=true) MUST skip fallback nearest-mob retaliation!",
                baritone.process.CombatProcess.shouldSkipFallbackRetaliation(true, false, false));
        assertTrue("Non-entity environmental DamageSource (in_wall/fall/drown/lava) MUST skip fallback mob retaliation!",
                baritone.process.CombatProcess.shouldSkipFallbackRetaliation(false, false, true));
        assertFalse("Ordinary unknown melee/arrow hit when not inWall/inLava still allows fallback retaliation!",
                baritone.process.CombatProcess.shouldSkipFallbackRetaliation(false, false, false));
        baritone.pathing.calc.InMemoryTestWorld gravelWorld = new baritone.pathing.calc.InMemoryTestWorld();
        gravelWorld.set(-103, -49, -17, Blocks.GRAVEL.defaultBlockState());
        assertEquals("findSuffocatingBlock MUST locate the falling gravel block at eye level (-103,-49,-17)!",
                new BlockPos(-103, -49, -17),
                baritone.process.human.SafetyRetreatProcess.findSuffocatingBlock(
                        new BlockPos(-103, -49, -17), new BlockPos(-103, -50, -17), gravelWorld.toBsi()));
        gravelWorld.set(-103, -49, -17, Blocks.AIR.defaultBlockState());
        assertNull("findSuffocatingBlock MUST return null once the gravel block is cleared!",
                baritone.process.human.SafetyRetreatProcess.findSuffocatingBlock(
                        new BlockPos(-103, -49, -17), new BlockPos(-103, -50, -17), gravelWorld.toBsi()));

        // 74. Staircase multi-point LOS + point-blank shield guard (exact World 5 29:23 death where a
        //     Zombie 1 step up a downward staircase had its chest clipped by the ceiling overhang while
        //     its legs were 1.2m away, making hasLineOfSight=false, dropping shield, and deadlocking
        //     MovementAscend for 127 ticks!):
        assertEquals(0.65, baritone.process.combat.ThreatAssessor.pickVisibleAimFraction(true, true, true), 1e-6);
        assertEquals("When staircase ceiling clips upper chest, MUST fall back to visible lower torso/legs (0.35)!",
                0.35, baritone.process.combat.ThreatAssessor.pickVisibleAimFraction(false, true, false), 1e-6);
        assertEquals("When low fence/step clips chest & legs, MUST fall back to visible head (0.85)!",
                0.85, baritone.process.combat.ThreatAssessor.pickVisibleAimFraction(false, false, true), 1e-6);
        assertTrue("When all 3 points are occluded, pickVisibleAimFraction returns negative!",
                baritone.process.combat.ThreatAssessor.pickVisibleAimFraction(false, false, false) < 0.0);
        var occludedPointBlankZombie = new baritone.process.combat.TargetSnapshot(
                706, new net.minecraft.world.phys.Vec3(-23, -25, 248), new net.minecraft.world.phys.Vec3(-23, -24.2, 248),
                net.minecraft.world.phys.Vec3.ZERO, 1.2, 1.95, 20.0f, 20.0f, false,
                0.0f, false, false, true, true, false,
                java.util.EnumSet.of(baritone.process.combat.ThreatTrait.UNDEAD)
        );
        assertTrue("Point-blank Zombie at 1.2m on a staircase MUST still raise Shield while weapon recharges even if single LOS ray clips overhang!",
                baritone.process.combat.CombatExecutor.shouldRaiseShield(
                        true, true, false, null, occludedPointBlankZombie, 0.3f, 7.7f, 10.0f));

        // 75. Dead-end cave tunnel cornered melee stand-and-fight (exact World 2 22:21 death where 2
        //     Zombies at 0.7m & 1.4m chased player into a dead-end deepslate tunnel and tactical_retreat
        //     turned its back to dig deepslate instead of blocking with Shield + Iron Sword sweeping!):
        assertTrue("Cornered in dead-end tunnel with 2 Zombies at 0.7m..3.5m MUST stand and fight instead of turning back to dig deepslate!",
                baritone.process.CombatProcess.shouldStandAndFightCorneredMelee(2, 0.7, true, true));
        assertTrue("Cornered in dead-end tunnel even unshielded at 3.5m MUST fight instead of digging deepslate with back turned!",
                baritone.process.CombatProcess.shouldStandAndFightCorneredMelee(2, 3.5, false, true));
        assertTrue("With usable Shield and 2 Zombies already touching at 1.4m, MUST block + sweep instead of taking unblocked hits in the back!",
                baritone.process.CombatProcess.shouldStandAndFightCorneredMelee(2, 1.4, true, false));
        assertFalse("In open terrain unshielded with 2 Zombies at 3.2m, MUST still sprint away (5.6 m/s > 2.3 m/s)!",
                baritone.process.CombatProcess.shouldStandAndFightCorneredMelee(2, 3.2, false, false));
        assertFalse("In open terrain even with Shield when 2 Zombies are 3.2m away, MUST sprint away instead of trading with a pack!",
                baritone.process.CombatProcess.shouldStandAndFightCorneredMelee(2, 3.2, true, false));

        // 76. Universal top-priority lava escape in SafetyRetreatProcess (-0.1 > CombatProcess -0.15)
        //     so active CombatProcess (e.g. Witch 8m away!) can NEVER block direct-control lava escape
        //     (exact World 2 17:05 death at (94,3,-95) while CombatProcess tunneled sideways in lava!):
        assertTrue("Lava immersion MUST trigger top-priority SafetyRetreatProcess preemption over CombatProcess!",
                baritone.process.human.SafetyRetreatProcess.shouldPreemptForEnvironmentalEmergency(false, true));
        assertTrue("Wall suffocation MUST trigger top-priority SafetyRetreatProcess preemption over CombatProcess!",
                baritone.process.human.SafetyRetreatProcess.shouldPreemptForEnvironmentalEmergency(true, false));
        assertFalse("No environmental emergency when neither inWall nor inLava!",
                baritone.process.human.SafetyRetreatProcess.shouldPreemptForEnvironmentalEmergency(false, false));

        // 77. World 5 12:54 unarmored aquifer-cave Creeper death fixes:
        //   (a) 8-block monotone water-ceiling escape steps never drop below minEscapeY (prevents
        //       24-block waypoints from causing A* to backtrack out of a safe stone tunnel into a cavern!)
        BlockPos escapeStep = baritone.process.DiamondLoopProcess.computeOceanEscapeStepWaypoint(
                new BlockPos(5, 1, 176), 0, -1, 2);
        assertEquals(new BlockPos(5, 2, 168), escapeStep);
        //   (b) Critical-HP / RETURN_TO_SURFACE drop-sweep guard: never chase non-essential cobble/iron
        //       drops or rolling drops down a cave chasm at 4.0 HP!
        assertFalse("During RETURN_TO_SURFACE, MUST NOT detour for non-essential cobble/iron/coal drops!",
                baritone.process.DiamondLoopProcess.shouldAllowPreDispatchDrop(
                        baritone.api.process.IDiamondLoopProcess.Phase.RETURN_TO_SURFACE,
                        4.0f, false, 0, 1, false));
        assertFalse("During RETURN_TO_SURFACE at 4.0 HP, MUST NOT chase even essential drops >1 block down into a cave chasm!",
                baritone.process.DiamondLoopProcess.shouldAllowPreDispatchDrop(
                        baritone.api.process.IDiamondLoopProcess.Phase.RETURN_TO_SURFACE,
                        4.0f, true, -2, 1, false));
        assertTrue("During RETURN_TO_SURFACE, an essential food/diamond drop right at feet level is still swept!",
                baritone.process.DiamondLoopProcess.shouldAllowPreDispatchDrop(
                        baritone.api.process.IDiamondLoopProcess.Phase.RETURN_TO_SURFACE,
                        4.0f, true, 0, 1, false));
        assertFalse("Even at full HP underground, MUST NOT jump >3 blocks down a cavern ledge for a random drop!",
                baritone.process.DiamondLoopProcess.shouldAllowPreDispatchDrop(
                        baritone.api.process.IDiamondLoopProcess.Phase.MINE_IRON,
                        20.0f, false, -5, 0, false));
        //   (c) Acute mob-cave ahead MUST pivot even during horizontal stairBypassMode (fixes 5x/sec
        //       Skeleton <-> stairWaypoint ping-pong at Y=28 when unarmored!)
        var mobBypassCtrl = new baritone.process.diamond.SafeBranchMineController();
        BlockPos cavePos = new BlockPos(42, 28, 225);
        for (int i = 0; i < 4; i++) {
            mobBypassCtrl.nextStairWaypoint(cavePos, 16, true, false);
        }
        assertTrue("4 consecutive calc fails must enter stairBypassMode", mobBypassCtrl.isStairBypassing());
        int dirBeforeMob = mobBypassCtrl.stairDirX() * 10 + mobBypassCtrl.stairDirZ();
        mobBypassCtrl.nextStairWaypoint(cavePos, 16, false, true, true);
        int dirAfterMob = mobBypassCtrl.stairDirX() * 10 + mobBypassCtrl.stairDirZ();
        assertNotEquals("Acute mob-cave ahead MUST rotate stair direction even during stairBypassMode!",
                dirBeforeMob, dirAfterMob);
        //   (d) Unshielded low-HP Creeper blast shield triggers earlier (<= 6.0m, swell >= 0.25) AND
        //       supports placing primary.below() against the player's own floor block on a cave ledge!
        assertTrue("At 4.0 HP without Shield, a Creeper at 5.2m swelling >= 0.25 MUST trigger blast-shield placement!",
                baritone.process.human.SafetyRetreatProcess.shouldTriggerUnshieldedCreeperBlastShield(
                        false, 4.0f, 5.2, 0.28f, false));
        assertFalse("With a ready Shield, do NOT use unshielded throwaway blast-shield path!",
                baritone.process.human.SafetyRetreatProcess.shouldTriggerUnshieldedCreeperBlastShield(
                        true, 4.0f, 4.0, 0.5f, false));
        var ledgeWorld = new baritone.pathing.calc.InMemoryTestWorld();
        ledgeWorld.set(15, -8, 195, Blocks.DEEPSLATE.defaultBlockState()); // player floor block
        // (14, -7, 195) hangs over empty air at (14, -8, 195), while Creeper is down at (12, -9, 193)
        BlockPos ledgeShieldPos = baritone.process.human.SafetyRetreatProcess.findBlastShieldBlockPos(
                new BlockPos(15, -7, 195),
                new net.minecraft.world.phys.Vec3(15.5, -7.0, 195.5),
                new net.minecraft.world.phys.Vec3(12.5, -9.0, 193.5),
                ledgeWorld.toBsi()
        );
        assertEquals("On a cave ledge above a lower-elevation Creeper, blast shield MUST place at primary.below() against our floor!",
                new BlockPos(14, -8, 195), ledgeShieldPos);

        // 78. Last-Iron-Pickaxe deepslate conservation at Y=-56 (exact World 5 43:30 bottleneck where
        //     burning the last Iron Pickaxe down to 21 dur on plain deepslate forced a 13-minute
        //     72-block round trip Y=-56 -> Y=16 -> Y=-56 instead of saving iron(21..35) for diamond ore!):
        ItemStack lowIron30 = new ItemStack(Items.IRON_PICKAXE, 1);
        lowIron30.setDamageValue(lowIron30.getMaxDamage() - 30);
        ItemStack healthyIron200 = new ItemStack(Items.IRON_PICKAXE, 1);
        healthyIron200.setDamageValue(healthyIron200.getMaxDamage() - 200);
        assertTrue("Critically low Iron Pickaxe (<= 35 dur) MUST be conserved on DEEPSLATE when Stone Pickaxe is available!",
                baritone.utils.ToolSet.shouldConserveIronPickaxe(lowIron30, Blocks.DEEPSLATE.defaultBlockState(), true, true));
        assertFalse("Critically low Iron Pickaxe (<= 35 dur) MUST STILL be used to harvest DEEPSLATE_DIAMOND_ORE!",
                baritone.utils.ToolSet.shouldConserveIronPickaxe(lowIron30, Blocks.DEEPSLATE_DIAMOND_ORE.defaultBlockState(), true, true));
        assertFalse("Healthy Iron Pickaxe (200 dur > 35) MUST STILL mine DEEPSLATE at full speed!",
                baritone.utils.ToolSet.shouldConserveIronPickaxe(healthyIron200, Blocks.DEEPSLATE.defaultBlockState(), true, true));

        List<ItemStack> deepLowIronInv = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        ItemStack lowIron21 = new ItemStack(Items.IRON_PICKAXE, 1);
        lowIron21.setDamageValue(lowIron21.getMaxDamage() - 21);
        deepLowIronInv.set(0, lowIron21);
        deepLowIronInv.set(1, new ItemStack(Items.STONE_SWORD, 1));
        deepLowIronInv.set(2, new ItemStack(Items.CRAFTING_TABLE, 1));
        deepLowIronInv.set(3, new ItemStack(Items.FURNACE, 2));
        deepLowIronInv.set(4, new ItemStack(Items.OAK_LOG, 32));
        deepLowIronInv.set(5, new ItemStack(Items.TORCH, 25));
        deepLowIronInv.set(6, new ItemStack(Items.COOKED_BEEF, 2));
        deepLowIronInv.set(7, new ItemStack(Items.COBBLED_DEEPSLATE, 64));
        Map<net.minecraft.world.entity.EquipmentSlot, ItemStack> chestArmor = Map.of(
                net.minecraft.world.entity.EquipmentSlot.CHEST, new ItemStack(Items.IRON_CHESTPLATE, 1));
        SurvivalInventorySnapshot snapLowIronNoStone = SurvivalInventorySnapshot.from(
                deepLowIronInv, new ItemStack(Items.SHIELD, 1), chestArmor);
        DiamondLoopPlanner.Directive dCraftStone = DiamondLoopPlanner.decide(
                snapLowIronNoStone,
                DiamondLoopPlanner.WorldContext.of(-56, false),
                DiamondLoopPlanner.Config.defaults()
        );
        assertEquals("At Y=-56 with iron(21) and cobble/wood, MUST craft a free Stone Pickaxe instead of climbing 72 blocks to Y=16!",
                DiamondLoopPlanner.ActionType.CRAFT, dCraftStone.action());
        assertEquals(Items.STONE_PICKAXE, dCraftStone.item());

        deepLowIronInv.set(8, new ItemStack(Items.STONE_PICKAXE, 1));
        SurvivalInventorySnapshot snapLowIronWithStone = SurvivalInventorySnapshot.from(
                deepLowIronInv, new ItemStack(Items.SHIELD, 1), chestArmor);
        DiamondLoopPlanner.Directive dStayDiamonds = DiamondLoopPlanner.decide(
                snapLowIronWithStone,
                DiamondLoopPlanner.WorldContext.of(-56, false),
                DiamondLoopPlanner.Config.defaults()
        );
        assertEquals("At Y=-56 with iron(21) + fresh Stone Pickaxe, MUST stay in MINE_DIAMONDS instead of climbing to Y=16!",
                DiamondLoopPlanner.ActionType.MINE_DIAMONDS, dStayDiamonds.action());

        assertFalse("Below 14 dur (near itemSaverThreshold=10), canPreserveLowIronPickForDeepDiamonds MUST return false!",
                DiamondLoopPlanner.canPreserveLowIronPickForDeepDiamonds(
                        -56, -56, baritone.process.craft.ToolTier.IRON, 9));

        // 79. Multi-threat cave cover target & leaping Spider fast-chaser counter-attack radius
        //     (exact World 5 13:30..13:51 cave death where single-threat computeTunnelCoverTarget
        //     walked straight NORTH into a Skeleton to step away from a Spider, then turned its back
        //     to dig stone while a Spider at 4.0m leaped in and killed the player!):
        assertTrue("Leaping Spider at 4.5m with LOS MUST trigger fast-chaser counter-attack during retreat!",
                baritone.process.CombatProcess.shouldCounterAttackFastChaserDuringRetreat(true, 4.5, true));
        assertTrue("Occluded fast chaser at 2.0m MUST still trigger counter-attack!",
                baritone.process.CombatProcess.shouldCounterAttackFastChaserDuringRetreat(true, 2.0, false));
        assertFalse("Non-fast chaser must not use fast-chaser override!",
                baritone.process.CombatProcess.shouldCounterAttackFastChaserDuringRetreat(false, 4.5, true));
        assertFalse("Distant fast chaser at 6.5m must keep retreating!",
                baritone.process.CombatProcess.shouldCounterAttackFastChaserDuringRetreat(true, 6.5, true));

        var southSpider = new baritone.process.combat.TargetSnapshot(
                801, new net.minecraft.world.phys.Vec3(-38.0, 27.0, 330.0),
                new net.minecraft.world.phys.Vec3(-38.0, 27.4, 330.0), net.minecraft.world.phys.Vec3.ZERO,
                1.0, 0.9, 16.0f, 16.0f, true, 0.0f, false, false, true, true, false,
                java.util.EnumSet.of(baritone.process.combat.ThreatTrait.ARTHROPOD)
        );
        var northSkeleton = new baritone.process.combat.TargetSnapshot(
                802, new net.minecraft.world.phys.Vec3(-48.0, 28.0, 316.0),
                new net.minecraft.world.phys.Vec3(-48.0, 29.2, 316.0), net.minecraft.world.phys.Vec3.ZERO,
                16.4, 1.99, 20.0f, 20.0f, true, 0.0f, true, false, true, true, false,
                java.util.EnumSet.of(baritone.process.combat.ThreatTrait.RANGED, baritone.process.combat.ThreatTrait.UNDEAD)
        );
        BlockPos coverTarget = baritone.process.CombatProcess.computeTunnelCoverTarget(
                new baritone.api.utils.BetterBlockPos(-38, 27, 329), List.of(southSpider, northSkeleton));
        assertEquals("With Spider south and exposed Skeleton northwest, tunnel cover MUST step +X perpendicular away from BOTH instead of walking north into Skeleton arrows!",
                new BlockPos(-34, 27, 329), coverTarget);

        // 80. Lava-lake-depth ocean-escape guard & fuel+stick-aware charcoal smelting batch
        //     (exact World 3 60:20..63:10 bug where Y=-56 entered horizontal ocean escape due to an
        //     ocean 115 blocks overhead and ping-ponged z=417 <-> z=467 between lava lakes, AND
        //     smelting 4 charcoal from 5 logs burned all planks as fuel leaving wood=1p + coal=3!):
        assertFalse("At bedrock lava-lake depth (Y=-56 <= -44), MUST climb up first instead of tunneling horizontally through lava lakes!",
                baritone.process.DiamondLoopProcess.shouldUseMonotoneWaterCeilingEscape(-56, true, true, true));
        assertFalse("At Y=-44 (lava ceiling), MUST climb above -44 before horizontal water-ceiling escape!",
                baritone.process.DiamondLoopProcess.shouldUseMonotoneWaterCeilingEscape(-44, true, false, false));
        assertTrue("Above lava-lake depth (Y=-43), horizontal aquifer escape activates cleanly!",
                baritone.process.DiamondLoopProcess.shouldUseMonotoneWaterCeilingEscape(-43, true, false, false));
        assertEquals("From 5 logs + 1p + 0 sticks, MUST smelt at most 3 charcoal so 2+ planks remain for sticks after furnace fuel!",
                3, DiamondLoopPlanner.computeSafeCharcoalBatch(5, 1, 0, 6, 1));
        assertEquals("From 2 logs + 0p + 0 sticks, MUST smelt 1 charcoal leaving 3 planks for sticks!",
                1, DiamondLoopPlanner.computeSafeCharcoalBatch(2, 0, 0, 6, 1));
        assertEquals("From 7 logs + 0p + 0 sticks with minReserveLogs=3, smelts 4 charcoal leaving 8 planks!",
                4, DiamondLoopPlanner.computeSafeCharcoalBatch(7, 0, 0, 6, 3));

        // 81. Finish active nearby ore vein before pausing to smelt/craft (exact World 4 12:15 bug
        //     where mining 3/6 blocks of an iron_ore vein paused to smelt 3 iron, abandoned the other
        //     3 iron blocks, and spent 6.5 extra minutes hunting iron for a Shield!):
        assertTrue("With active nearby iron vein + healthy Stone Pickaxe, MUST finish vein before smelting RAW_IRON!",
                baritone.process.DiamondLoopProcess.shouldFinishActiveVeinBeforeCraftOrSmelt(
                        true, DiamondLoopPlanner.ActionType.SMELT, Items.RAW_IRON, true, 10));
        assertTrue("With active nearby diamond vein + healthy Iron Pickaxe, MUST finish vein before crafting DIAMOND_BOOTS!",
                baritone.process.DiamondLoopProcess.shouldFinishActiveVeinBeforeCraftOrSmelt(
                        true, DiamondLoopPlanner.ActionType.CRAFT, Items.DIAMOND_BOOTS, true, 8));
        assertFalse("NEVER delay urgent TORCH crafting for an active vein!",
                baritone.process.DiamondLoopProcess.shouldFinishActiveVeinBeforeCraftOrSmelt(
                        true, DiamondLoopPlanner.ActionType.CRAFT, Items.TORCH, true, 10));
        assertFalse("NEVER delay CHARCOAL smelting for an active vein!",
                baritone.process.DiamondLoopProcess.shouldFinishActiveVeinBeforeCraftOrSmelt(
                        true, DiamondLoopPlanner.ActionType.SMELT, Items.CHARCOAL, true, 10));
        assertFalse("NEVER continue vein if pickaxe is NOT healthy for that ore tier!",
                baritone.process.DiamondLoopProcess.shouldFinishActiveVeinBeforeCraftOrSmelt(
                        true, DiamondLoopPlanner.ActionType.SMELT, Items.RAW_IRON, false, 10));

        // 82. Deep diamond-gear food threshold (food=6 stays at Y=-56 instead of wasting 20 min on a
        //     surface food trip!), skip secondary IRON_BOOTS once holding Diamond Sword + Chest/Legs,
        //     and conserve critically low Diamond Pickaxe (<= 35 dur) on plain DEEPSLATE!
        List<ItemStack> deepFood6Inv = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        deepFood6Inv.set(0, new ItemStack(Items.DIAMOND_PICKAXE, 1));
        deepFood6Inv.set(1, new ItemStack(Items.DIAMOND_SWORD, 1));
        deepFood6Inv.set(2, new ItemStack(Items.CRAFTING_TABLE, 1));
        deepFood6Inv.set(3, new ItemStack(Items.FURNACE, 2));
        deepFood6Inv.set(4, new ItemStack(Items.OAK_LOG, 8));
        deepFood6Inv.set(5, new ItemStack(Items.TORCH, 21));
        deepFood6Inv.set(6, new ItemStack(Items.COOKED_MUTTON, 1)); // food=6 (>= 4 deep push threshold!)
        deepFood6Inv.set(7, new ItemStack(Items.IRON_INGOT, 5)); // enough for IRON_BOOTS (4), must NOT craft!
        Map<net.minecraft.world.entity.EquipmentSlot, ItemStack> wornDiaChestLegs = Map.of(
                net.minecraft.world.entity.EquipmentSlot.CHEST, new ItemStack(Items.DIAMOND_CHESTPLATE, 1),
                net.minecraft.world.entity.EquipmentSlot.LEGS, new ItemStack(Items.DIAMOND_LEGGINGS, 1)
        );
        DiamondLoopPlanner.Directive dKeepMiningFood6 = DiamondLoopPlanner.decide(
                SurvivalInventorySnapshot.from(deepFood6Inv, new ItemStack(Items.SHIELD, 1), wornDiaChestLegs),
                DiamondLoopPlanner.WorldContext.of(-56, false),
                DiamondLoopPlanner.Config.defaults()
        );
        assertEquals("At Y=-56 with Diamond Pick + Diamond Sword + food=6 + 21 torches, MUST stay in MINE_DIAMONDS instead of climbing to surface or crafting IRON_BOOTS!",
                DiamondLoopPlanner.ActionType.MINE_DIAMONDS, dKeepMiningFood6.action());
        ItemStack lowDia30 = new ItemStack(Items.DIAMOND_PICKAXE, 1);
        lowDia30.setDamageValue(lowDia30.getMaxDamage() - 30);
        assertTrue("Critically low Diamond Pickaxe (<= 35 dur) MUST be conserved on DEEPSLATE when Stone Pickaxe is available!",
                baritone.utils.ToolSet.shouldConserveIronPickaxe(lowDia30, Blocks.DEEPSLATE.defaultBlockState(), true, true));
        assertFalse("Critically low Diamond Pickaxe (<= 35 dur) MUST STILL harvest DEEPSLATE_DIAMOND_ORE!",
                baritone.utils.ToolSet.shouldConserveIronPickaxe(lowDia30, Blocks.DEEPSLATE_DIAMOND_ORE.defaultBlockState(), true, true));

        // 83. Exact World 5 67:00 bug: with 3/4 Diamond Armor (missing only Leggings = 7 <= 10!) +
        //     4 loose diamonds + diamond(15) (or diamond(30)) and < 3 iron, MUST NOT burn 3 of the
        //     final 4 armor diamonds on Diamond Pickaxe #2! Must craft a free Stone Pickaxe for
        //     plain deepslate and save diamond(15..30) strictly for the last 3 diamond ores!
        List<ItemStack> finalLeggingsSaveInv = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        ItemStack dia15Final = new ItemStack(Items.DIAMOND_PICKAXE, 1);
        dia15Final.setDamageValue(dia15Final.getMaxDamage() - 15);
        finalLeggingsSaveInv.set(0, dia15Final);
        finalLeggingsSaveInv.set(1, new ItemStack(Items.DIAMOND_SWORD, 1));
        finalLeggingsSaveInv.set(2, new ItemStack(Items.DIAMOND, 4));
        finalLeggingsSaveInv.set(3, new ItemStack(Items.CRAFTING_TABLE, 1));
        finalLeggingsSaveInv.set(4, new ItemStack(Items.FURNACE, 2));
        finalLeggingsSaveInv.set(5, new ItemStack(Items.OAK_LOG, 8));
        finalLeggingsSaveInv.set(6, new ItemStack(Items.TORCH, 12));
        finalLeggingsSaveInv.set(7, new ItemStack(Items.COOKED_BEEF, 4));
        finalLeggingsSaveInv.set(8, new ItemStack(Items.COBBLED_DEEPSLATE, 64));
        Map<net.minecraft.world.entity.EquipmentSlot, ItemStack> worn3MissingLegs = Map.of(
                net.minecraft.world.entity.EquipmentSlot.HEAD, new ItemStack(Items.DIAMOND_HELMET, 1),
                net.minecraft.world.entity.EquipmentSlot.CHEST, new ItemStack(Items.DIAMOND_CHESTPLATE, 1),
                net.minecraft.world.entity.EquipmentSlot.FEET, new ItemStack(Items.DIAMOND_BOOTS, 1)
        );
        DiamondLoopPlanner.Directive dPreserveFinal4 = DiamondLoopPlanner.decide(
                SurvivalInventorySnapshot.from(finalLeggingsSaveInv, new ItemStack(Items.SHIELD, 1), worn3MissingLegs),
                DiamondLoopPlanner.WorldContext.of(-56, false),
                DiamondLoopPlanner.Config.defaults()
        );
        assertEquals("With 3/4 Diamond Armor + 4 loose diamonds + diamond(15), MUST craft free STONE_PICKAXE instead of wasting 3 final armor diamonds on Diamond Pickaxe #2!",
                Items.STONE_PICKAXE, dPreserveFinal4.item());

        ItemStack dia30Final = new ItemStack(Items.DIAMOND_PICKAXE, 1);
        dia30Final.setDamageValue(dia30Final.getMaxDamage() - 30);
        finalLeggingsSaveInv.set(0, dia30Final);
        DiamondLoopPlanner.Directive dProactiveStoneAt30 = DiamondLoopPlanner.decide(
                SurvivalInventorySnapshot.from(finalLeggingsSaveInv, new ItemStack(Items.SHIELD, 1), worn3MissingLegs),
                DiamondLoopPlanner.WorldContext.of(-56, false),
                DiamondLoopPlanner.Config.defaults()
        );
        assertEquals("At diamond(30 <= 35) with 3/4 armor + 4 loose diamonds, MUST proactively craft free STONE_PICKAXE BEFORE diamond(30) burns down to 15!",
                Items.STONE_PICKAXE, dProactiveStoneAt30.item());
    }

    @Test
    public void hardModePreventiveFixesAndOptimizations84To95() {
        // 84. Universal environmental emergency preemption (drowning, powder snow, cobweb/fire) + downward magma bubble column rejection
        assertTrue("Underwater drowning MUST preempt CombatProcess at PRIORITY -0.1",
                baritone.process.human.SafetyRetreatProcess.shouldPreemptForEnvironmentalEmergency(false, false, true, false, false));
        assertTrue("Powder snow freezing MUST preempt CombatProcess at PRIORITY -0.1",
                baritone.process.human.SafetyRetreatProcess.shouldPreemptForEnvironmentalEmergency(false, false, false, true, false));
        assertTrue("Cobweb / fire block trap MUST preempt CombatProcess at PRIORITY -0.1",
                baritone.process.human.SafetyRetreatProcess.shouldPreemptForEnvironmentalEmergency(false, false, false, false, true));
        assertTrue("Movement.isSelfSnaggingHazard must include POWDER_SNOW and CAMPFIRE",
                baritone.pathing.movement.Movement.isSelfSnaggingHazard(Blocks.POWDER_SNOW.defaultBlockState())
                        && baritone.pathing.movement.Movement.isSelfSnaggingHazard(Blocks.CAMPFIRE.defaultBlockState()));
        assertEquals("Downward magma BUBBLE_COLUMN must NEVER be walkable!",
                baritone.pathing.precompute.Ternary.NO,
                baritone.pathing.movement.MovementHelper.canWalkOnBlockState(
                        Blocks.BUBBLE_COLUMN.defaultBlockState().setValue(net.minecraft.world.level.block.BubbleColumnBlock.DRAG_DOWN, true)));

        // Lava escape target must reject dy=+2 unreachable ledges and Blocks.FIRE tiles!
        InMemoryTestWorld lavaPool = new InMemoryTestWorld();
        lavaPool.set(0, -56, 0, Blocks.LAVA.defaultBlockState());
        lavaPool.set(1, -56, 0, Blocks.FIRE.defaultBlockState());
        lavaPool.set(1, -57, 0, Blocks.DEEPSLATE.defaultBlockState());
        lavaPool.set(0, -54, 1, Blocks.AIR.defaultBlockState()); // dy = +2 ledge (impossible to climb out of lava!)
        lavaPool.set(0, -53, 1, Blocks.AIR.defaultBlockState());
        lavaPool.set(0, -55, 1, Blocks.DEEPSLATE.defaultBlockState());
        lavaPool.set(-1, -56, 0, Blocks.AIR.defaultBlockState());
        lavaPool.set(-1, -55, 0, Blocks.AIR.defaultBlockState());
        lavaPool.set(-1, -57, 0, Blocks.DEEPSLATE.defaultBlockState());
        BlockPos safeEscape = baritone.process.DiamondLoopProcess.findNearestLavaEscapeTarget(lavaPool.toBsi(), new BlockPos(0, -56, 0), 4);
        assertEquals("Lava escape MUST reject Blocks.FIRE and unreachable dy=+2 ledges and pick clean dry floor (-1, -56, 0)!",
                new BlockPos(-1, -56, 0), safeEscape);

        // 85. Hard-Mode starvation protection: AutoEat blocks eating inside fire/powder snow AND allows Rotten Flesh
        //     up to food < 18 when injured (<= 14 HP) with zero safe food; JunkManager preserves Rotten Flesh when starving & Glow Berries!
        assertTrue("AutoEat must refuse to freeze eating while standing in fire!",
                baritone.process.human.AutoEatProcess.isStandingInDamagingBlockHazard(
                        Blocks.FIRE.defaultBlockState(), Blocks.STONE.defaultBlockState(), false));
        assertTrue("AutoEat must refuse to freeze eating while inside powder snow!",
                baritone.process.human.AutoEatProcess.isStandingInDamagingBlockHazard(
                        Blocks.AIR.defaultBlockState(), Blocks.STONE.defaultBlockState(), true));
        List<ItemStack> onlyRotten = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        onlyRotten.set(2, new ItemStack(Items.ROTTEN_FLESH, 8));
        assertEquals("Healthy player at food=10 must still reject Rotten Flesh",
                -1, baritone.process.human.AutoEatProcess.selectBestFoodSlot(onlyRotten, ItemStack.EMPTY, 10, 20.0f));
        assertEquals("Injured Hard-Mode player at HP=8, food=10 with ZERO safe food MUST eat Rotten Flesh to reach regen!",
                2, baritone.process.human.AutoEatProcess.selectBestFoodSlot(onlyRotten, ItemStack.EMPTY, 10, 8.0f));
        List<Integer> starvingDiscard = baritone.process.diamond.InventoryJunkManager.selectDiscardSlots(onlyRotten, 64, 0);
        assertTrue("JunkManager must preserve Rotten Flesh as Hard-Mode starvation insurance when safeFoodNutrition < 16!",
                starvingDiscard.isEmpty());
        assertFalse("Glow Berries are safe lush-cave food and must NOT be ALWAYS_JUNK!",
                baritone.process.diamond.InventoryJunkManager.isAlwaysJunk(Items.GLOW_BERRIES));

        // 86. Stride-1 Deep Dark Shrieker scan (catches odd-parity Shrieker missed 87.5% of the time by stride-2!)
        InMemoryTestWorld deepDark = new InMemoryTestWorld();
        deepDark.set(3, -51, 5, Blocks.SCULK_SHRIEKER.defaultBlockState()); // all odd offsets from (0, -52, 0)
        Optional<BlockPos> foundShrieker = baritone.process.diamond.HumanResourceScanner.detectNearbyDeepDarkHazard(
                deepDark.toBsi(), new BlockPos(0, -52, 0), 10);
        assertTrue("Stride-1 Deep Dark scanner MUST detect odd-parity SCULK_SHRIEKER!", foundShrieker.isPresent());
        assertEquals(new BlockPos(3, -51, 5), foundShrieker.get());
        assertTrue("MovementHelper.avoidWalkingInto must reject SCULK_SHRIEKER and SCULK_SENSOR",
                baritone.pathing.movement.MovementHelper.avoidWalkingInto(Blocks.SCULK_SHRIEKER.defaultBlockState())
                        && baritone.pathing.movement.MovementHelper.avoidWalkingInto(Blocks.SCULK_SENSOR.defaultBlockState()));

        // 87. Hard-Mode armor + difficulty + DOT retreat scaling AND Poison/Fire combat-eat non-abort
        float hardUnarmored = baritone.process.combat.CombatTactics.computeEffectiveRetreatHealth(8.0f, true, 0, false, 20.0f);
        float hardFullIron = baritone.process.combat.CombatTactics.computeEffectiveRetreatHealth(8.0f, true, 15, false, 20.0f);
        float hardPoisoned = baritone.process.combat.CombatTactics.computeEffectiveRetreatHealth(8.0f, true, 6, true, 20.0f);
        assertTrue("Hard Mode unarmored retreat HP must scale well above flat 8.0f (got " + hardUnarmored + ")", hardUnarmored >= 13.0f);
        assertTrue("Hard Mode unarmored must retreat earlier than full Iron", hardUnarmored > hardFullIron);
        assertTrue("Poison/Wither DOT must raise retreat threshold further", hardPoisoned > hardFullIron);
        assertFalse("Poison/Wither/Fire DOT tick (non-entity source, distant mobs) must NOT abort 32-tick combat eating!",
                baritone.process.CombatProcess.shouldAbortCombatEatOnHurt(false, 8.0));
        assertTrue("Direct entity hit MUST abort combat eating immediately!",
                baritone.process.CombatProcess.shouldAbortCombatEatOnHurt(true, 8.0));

        // 88. Hard-Mode Creeper unshielded melee ban + multi-Creeper detonation urgency sorting
        baritone.process.combat.TargetSnapshot hardCreeper = new baritone.process.combat.TargetSnapshot(
                10, new Vec3(5, 0, 0), new Vec3(5, 1, 0), Vec3.ZERO, 5.0, 1.7, 20f, 20f, true,
                0.1f, false, false, true, false, false, Set.of(baritone.process.combat.ThreatTrait.EXPLOSIVE));
        assertTrue("On Hard Mode, unshielded Iron armor (armor=15) MUST STILL avoid melee-charging a Creeper!",
                baritone.process.combat.CombatTactics.shouldAvoidMeleeCreeper(true, hardCreeper, false, 15, 3.0, true));
        assertFalse("With a ready Shield on Hard Mode, Creeper melee is permitted",
                baritone.process.combat.CombatTactics.shouldAvoidMeleeCreeper(true, hardCreeper, true, 15, 3.0, true));
        baritone.process.combat.TargetSnapshot freshNear = new baritone.process.combat.TargetSnapshot(
                11, new Vec3(3, 0, 0), new Vec3(3, 1, 0), Vec3.ZERO, 3.0, 1.7, 20f, 20f, true,
                0.15f, true, false, true, false, false, Set.of(baritone.process.combat.ThreatTrait.EXPLOSIVE));
        baritone.process.combat.TargetSnapshot explodingMid = new baritone.process.combat.TargetSnapshot(
                12, new Vec3(3.8, 0, 0), new Vec3(3.8, 1, 0), Vec3.ZERO, 3.8, 1.7, 20f, 20f, true,
                0.85f, true, false, true, false, false, Set.of(baritone.process.combat.ThreatTrait.EXPLOSIVE));
        baritone.process.combat.TargetSnapshot pickedCreeper = baritone.process.CombatProcess.findImminentSwellingCreeper(
                List.of(freshNear, explodingMid), 7.5);
        assertEquals("Multi-Creeper picker MUST prioritize imminent detonation (swell=0.85 at 3.8m) over fresh Creeper at 3.0m!",
                12, pickedCreeper.entityId);

        // 89. Witch unblockable SIDESTEP potion must NEVER freeze player raising shield, and Enderman/Breeze PROJECTILE_IMMUNE never triggers ENGAGE_RANGED
        baritone.process.combat.ProjectileThreat.Assessment witchPotion = new baritone.process.combat.ProjectileThreat.Assessment(
                99, baritone.process.combat.ProjectileThreat.Action.SIDESTEP, new Vec3(3, 1, 0), new Vec3(0, 1, 0), 5.0, 0.2);
        assertNull("findImminentShieldTarget MUST NOT raise shield for unblockable SIDESTEP Witch splash potion!",
                baritone.process.CombatProcess.findImminentShieldTarget(Collections.emptyList(), witchPotion));
        baritone.process.combat.TargetSnapshot endermanTarget = new baritone.process.combat.TargetSnapshot(
                20, new Vec3(10, 0, 0), new Vec3(10, 2, 0), Vec3.ZERO, 10.0, 2.9, 40f, 40f, true,
                0f, false, false, true, true, false,
                Set.of(baritone.process.combat.ThreatTrait.HIGH_BURST_MELEE, baritone.process.combat.ThreatTrait.PROJECTILE_IMMUNE));
        assertEquals("PROJECTILE_IMMUNE Enderman at 10m MUST NOT trigger ENGAGE_RANGED!",
                baritone.process.combat.CombatTactics.Tactic.ENGAGE_MELEE,
                baritone.process.combat.CombatTactics.chooseTactic(
                        null, endermanTarget, List.of(endermanTarget),
                        20f, 20f, 20, 8f, false, false, true, true, true, true, 3.0, true, false));
        // Close melee zombie at 2.5m must block ENGAGE_RANGED even if primary is a skeleton at 9m!
        baritone.process.combat.TargetSnapshot farSkeleton = new baritone.process.combat.TargetSnapshot(
                21, new Vec3(9, 0, 0), new Vec3(9, 1, 0), Vec3.ZERO, 9.0, 1.99, 20f, 20f, true,
                0f, false, false, true, true, false, Set.of(baritone.process.combat.ThreatTrait.RANGED));
        baritone.process.combat.TargetSnapshot closeZombie = new baritone.process.combat.TargetSnapshot(
                22, new Vec3(2.5, 0, 0), new Vec3(2.5, 1, 0), Vec3.ZERO, 2.5, 1.95, 20f, 20f, true,
                0f, false, false, true, false, false, Set.of(baritone.process.combat.ThreatTrait.UNDEAD));
        assertEquals("Must NOT stand still drawing a bow for Skeleton at 9m while Zombie at 2.5m mauls us!",
                baritone.process.combat.CombatTactics.Tactic.ENGAGE_MELEE,
                baritone.process.combat.CombatTactics.chooseTactic(
                        null, farSkeleton, List.of(farSkeleton, closeZombie),
                        20f, 20f, 20, 8f, false, false, true, true, true, true, 3.0, true, false));

        // 90. Mainhand Shield-Sword swap deadlock prevention: hotbar shield (shieldInOffhand=false) must NOT raise for melee cooldown recovery!
        assertFalse("Hotbar/mainhand shield MUST NOT raise for melee attack-cooldown recovery (prevents infinite Sword<->Shield swap deadlock!)",
                baritone.process.combat.CombatExecutor.shouldRaiseShield(
                        true, true, false, null, closeZombie, 0.2f, 20f, 8f, false));
        assertTrue("Offhand shield SHOULD still raise for melee attack-cooldown recovery",
                baritone.process.combat.CombatExecutor.shouldRaiseShield(
                        true, true, false, null, closeZombie, 0.2f, 20f, 8f, true));

        // 91. Shield durability replacement (<= 65 dur -> craft new Shield, swap healthier shield into offhand) + Stone Axe must not mask broken Sword!
        ItemStack dyingShield = new ItemStack(Items.SHIELD, 1);
        dyingShield.setDamageValue(dyingShield.getMaxDamage() - 20);
        List<ItemStack> dyingShieldInv = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        dyingShieldInv.set(0, new ItemStack(Items.IRON_PICKAXE, 1));
        dyingShieldInv.set(1, new ItemStack(Items.STONE_AXE, 1));
        dyingShieldInv.set(2, new ItemStack(Items.CRAFTING_TABLE, 1));
        dyingShieldInv.set(3, new ItemStack(Items.FURNACE, 2));
        dyingShieldInv.set(4, new ItemStack(Items.OAK_LOG, 12));
        dyingShieldInv.set(5, new ItemStack(Items.COBBLESTONE, 16));
        dyingShieldInv.set(6, new ItemStack(Items.IRON_INGOT, 2));
        dyingShieldInv.set(7, new ItemStack(Items.TORCH, 24));
        dyingShieldInv.set(8, new ItemStack(Items.COOKED_BEEF, 6));
        SurvivalInventorySnapshot dyingSnap = SurvivalInventorySnapshot.from(dyingShieldInv, dyingShield, Collections.emptyMap());
        assertFalse("20-durability Shield must report hasHealthyShield=false so replacement is crafted before shattering!",
                dyingSnap.hasHealthyShield);
        assertFalse("Day-1 Stone Axe must NOT set hasStoneOrBetterSword=true when Sword broke!",
                dyingSnap.hasStoneOrBetterSword);
        List<ItemStack> spareShieldInv = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        spareShieldInv.set(4, new ItemStack(Items.SHIELD, 1)); // full 336 dur spare
        var offhandUpgrade = baritone.process.combat.ArmorAndTotemEvaluator.evaluateOffhand(
                dyingShield, spareShieldInv, 20f, 8f, true, false, false, true, false, 10);
        assertEquals("Offhand evaluator MUST swap healthy spare Shield over dying 20-dur offhand Shield!",
                baritone.process.combat.ArmorAndTotemEvaluator.OffhandGoal.EQUIP_SHIELD, offhandUpgrade.goal);

        // 93. InventoryJunkManager tosses Hard-Mode mob-drop shovels/crossbows/tridents and includes Tier-5 emergency fallback
        List<ItemStack> mobDropInv = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        mobDropInv.set(10, new ItemStack(Items.IRON_SHOVEL, 1));
        mobDropInv.set(11, new ItemStack(Items.CROSSBOW, 1));
        mobDropInv.set(12, new ItemStack(Items.TRIDENT, 1));
        List<Integer> mobDropDiscards = baritone.process.diamond.InventoryJunkManager.selectDiscardSlots(mobDropInv, 64, 32);
        assertTrue("Hard-Mode mob drops (IRON_SHOVEL, CROSSBOW, TRIDENT) must be discarded as clutter!",
                mobDropDiscards.containsAll(List.of(10, 11, 12)));

        // 95. AutoTorch bypasses Euclidean minSpacing on pitch-black (blockLight <= 1) U-turns & Day-1 dual furnace crafting
        assertTrue("AutoTorch MUST bypass minSpacing on pitch-black blockLight <= 1 behind-wall U-turns!",
                baritone.process.human.AutoTorchProcess.shouldPlaceTorch(
                        0, 0, 5, new BlockPos(2, -56, 0), new BlockPos(0, -56, 0), 8));
        List<ItemStack> dualFurnaceInv = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        dualFurnaceInv.set(0, new ItemStack(Items.CRAFTING_TABLE, 1));
        dualFurnaceInv.set(1, new ItemStack(Items.STONE_PICKAXE, 1));
        dualFurnaceInv.set(2, new ItemStack(Items.OAK_LOG, 6));
        dualFurnaceInv.set(3, new ItemStack(Items.COBBLESTONE, 21));
        DiamondLoopPlanner.Directive dDualF = DiamondLoopPlanner.decide(
                SurvivalInventorySnapshot.from(dualFurnaceInv, ItemStack.EMPTY, Collections.emptyMap()),
                DiamondLoopPlanner.WorldContext.of(70, true),
                DiamondLoopPlanner.Config.defaults()
        );
        assertEquals("Step 3 must craft BOTH parallel furnaces in 1 session when carrying >= 16 cobble!",
                Items.FURNACE, dDualF.item());
        assertEquals(2, dDualF.count());

        // 96. Desert spawn midnight yo-yo prevention (exact h3 12:30 bug): with foodSearchExhausted=true and
        //     safeFood=0 (not actively starving!), stepping underground MUST stay in MINE_IRON instead of
        //     looping RETURN_TO_SURFACE back into midnight desert Husks!
        List<ItemStack> desertMidnightInv = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        desertMidnightInv.set(0, new ItemStack(Items.STONE_PICKAXE, 1));
        desertMidnightInv.set(1, new ItemStack(Items.STONE_SWORD, 1));
        desertMidnightInv.set(2, new ItemStack(Items.CRAFTING_TABLE, 1));
        desertMidnightInv.set(3, new ItemStack(Items.FURNACE, 2));
        desertMidnightInv.set(4, new ItemStack(Items.OAK_LOG, 20));
        desertMidnightInv.set(5, new ItemStack(Items.TORCH, 22));
        DiamondLoopPlanner.Directive dDesertDescend = DiamondLoopPlanner.decide(
                SurvivalInventorySnapshot.from(desertMidnightInv, ItemStack.EMPTY, Collections.emptyMap()),
                new DiamondLoopPlanner.WorldContext(58, false, false, true, Collections.emptySet(), false, false),
                DiamondLoopPlanner.Config.defaults()
        );
        assertEquals("With foodSearchExhausted=true and not actively starving, MUST stay descending in MINE_IRON instead of yo-yoing back to midnight desert!",
                DiamondLoopPlanner.ActionType.MINE_IRON, dDesertDescend.action());

        // 97. Light-armor midnight surface with 22 torches (>= 16 cap) MUST NOT stop in dark desert to smelt 2 charcoal!
        DiamondLoopPlanner.Directive dMidnightNoCharcoal = DiamondLoopPlanner.decide(
                SurvivalInventorySnapshot.from(desertMidnightInv, ItemStack.EMPTY, Collections.emptyMap()),
                new DiamondLoopPlanner.WorldContext(70, true, false, true, Collections.emptySet(), true, false),
                DiamondLoopPlanner.Config.defaults()
        );
        assertEquals("On dark midnight surface with light armor and 22 torches (>= 16), MUST descend immediately instead of smelting 2 extra charcoal!",
                DiamondLoopPlanner.ActionType.MINE_IRON, dMidnightNoCharcoal.action());

        // Far midnight workstation abandonment helper preserves nearby workstations and drops far ones (> 12m)
        baritone.process.craft.WorkstationSession wsSess = new baritone.process.craft.WorkstationSession();
        wsSess.recordPlacedWorkstation(new BlockPos(0, 70, 0), baritone.process.craft.WorkstationKind.FURNACE);
        wsSess.recordPlacedWorkstation(new BlockPos(35, 70, 0), baritone.process.craft.WorkstationKind.CRAFTING_TABLE);
        wsSess.abandonFarWorkstations(new BlockPos(2, 70, 0), 12.0);
        assertEquals("abandonFarWorkstations must drop >12m workstation and keep nearby workstation",
                1, wsSess.placedWorkstations().size());
        assertEquals(new BlockPos(0, 70, 0), wsSess.placedWorkstations().get(0).pos());

        // 100. Exact h3 15:20 midnight climb suicide fix: underground at Y=43 with 0 armor and no Shield
        //      while it is DARK OUTSIDE (isNightSurface=true), MUST NEVER climb out into a Skeleton-infested
        //      midnight surface for low food (even if foodSearchExhausted expired!) — stay underground mining iron!
        DiamondLoopPlanner.Directive dNoMidnightClimb = DiamondLoopPlanner.decide(
                SurvivalInventorySnapshot.from(desertMidnightInv, ItemStack.EMPTY, Collections.emptyMap()),
                new DiamondLoopPlanner.WorldContext(43, false, false, false, Collections.emptySet(), true, false),
                DiamondLoopPlanner.Config.defaults()
        );
        assertEquals("Unarmored/shieldless underground at Y=43 during night outside MUST NOT climb into pitch-black night for food!",
                DiamondLoopPlanner.ActionType.MINE_IRON, dNoMidnightClimb.action());

        // 102. SurfaceRoamStrategy barren desert-peninsula ocean-crossing escape (exact h3 05:20..12:00 bug):
        //      after roaming >= 8 distinct desert cells and hitting a dead-end peninsula surrounded by ocean
        //      in our macro heading, MUST commit to crossing water (isCrossingWater=true) instead of turning
        //      180° back onto the barren peninsula forever, and water-crossing context lowers water penalty!
        var peninsulaWorld = new baritone.pathing.calc.InMemoryTestWorld();
        // Fill ocean water everywhere at y=62
        for (int x = -60; x <= 60; x++) {
            for (int z = -60; z <= 60; z++) {
                peninsulaWorld.set(x, 62, z, Blocks.WATER.defaultBlockState());
            }
        }
        // Build a narrow sand peninsula behind the player only (leaving ocean strictly ahead in macro direction)
        var penRoam = new SurfaceRoamStrategy(777L);
        BlockPos startP = new BlockPos(0, 64, 0);
        // Visit 9 distinct 32x32 cells in a line so long-roam peninsula escape is armed
        var stepBsi = peninsulaWorld.toBsi();
        for (int step = 0; step < 9; step++) {
            BlockPos cellPos = new BlockPos(step * 40, 64, 0);
            penRoam.chooseNextWaypoint(stepBsi, cellPos);
        }
        // Place player on a small visited sand island [-12..12] surrounded by ocean; walking to chosen
        // waypoints MUST escape across open ocean (isCrossingWater=true) within <= 6 steps instead of looping!
        for (int x = -12; x <= 12; x++) {
            for (int z = -12; z <= 12; z++) {
                peninsulaWorld.set(x, 63, z, Blocks.SAND.defaultBlockState());
            }
        }
        var islandBsi = peninsulaWorld.toBsi();
        BlockPos curP = startP;
        for (int i = 0; i < 6 && !penRoam.isCrossingWater(); i++) {
            curP = penRoam.chooseNextWaypoint(islandBsi, curP);
        }
        assertTrue("When trapped on a barren island/peninsula, MUST activate ocean crossing within <= 6 steps!",
                penRoam.isCrossingWater());
        var normalWaterCtx = new baritone.process.explorer.NaturalTerrainCalculationContext(
                islandBsi, null, false, Collections.emptySet());
        var waterCrossCtx = new baritone.process.explorer.NaturalTerrainCalculationContext(
                islandBsi, null, false, Collections.emptySet()).withWaterCrossing(true);
        assertEquals("Water-crossing mode MUST remove WATER_FLOOR_WALK_PENALTY (18.0) so A* swims straight across bays!",
                18.0,
                normalWaterCtx.additionalWalkOnCost(30, 62, 30, Blocks.WATER.defaultBlockState())
                        - waterCrossCtx.additionalWalkOnCost(30, 62, 30, Blocks.WATER.defaultBlockState()),
                1e-6);

        // 103. Surface hunger conservation stays active at dusk/night while roaming with 0 food (prevents
        //      burning food 9 -> 6 in 15 seconds right at sunset before night mobs spawn!)
        assertTrue("Surface roam with food=9 and 0 inventory food MUST keep conserving sprint hunger even at dusk/night!",
                baritone.process.DiamondLoopProcess.shouldConserveSurfaceHunger(true, 9, 0, 0));
        assertFalse("Once carrying food (or underground), do NOT throttle surface sprint!",
                baritone.process.DiamondLoopProcess.shouldConserveSurfaceHunger(true, 9, 8, 0));
        assertFalse("Underground, do NOT throttle sprint!",
                baritone.process.DiamondLoopProcess.shouldConserveSurfaceHunger(false, 9, 0, 0));

        // 104. Shieldless ranged evasion geometry (Parched/Skeleton arrow dodge during SafetyRetreatProcess):
        //      dodge vector MUST be unit-length, open distance away from shooter (dot > 0.35), AND carry
        //      strong perpendicular component (|cross| >= 0.85) so arrows miss even without a Shield!
        double[] dodgeL = baritone.process.human.SafetyRetreatProcess.computeRangedDodgeVector(10.0, 0.0, 1);
        double[] dodgeR = baritone.process.human.SafetyRetreatProcess.computeRangedDodgeVector(10.0, 0.0, -1);
        assertEquals("Dodge vector must be unit length", 1.0, Math.hypot(dodgeL[0], dodgeL[1]), 1e-6);
        assertTrue("Dodge vector must still move away from shooter (dot > 0.35)", dodgeL[0] > 0.35);
        assertTrue("Dodge vector must carry strong perpendicular component (|cross| >= 0.85)", Math.abs(dodgeL[1]) >= 0.85);
        assertEquals("Opposite sideSign must mirror perpendicular dodge cleanly", -dodgeL[1], dodgeR[1], 1e-6);

        // 105 & 106. Horizon tree/green-biome attraction from Desert sand + extended 26-block tree vision:
        //            standing on flat Desert sand at (0, 64, 0) with a visible Oak tree 42 blocks East
        //            (+X), SurfaceRoamStrategy MUST immediately steer East toward the visible tree, and
        //            HumanResourceScanner.findVisibleLog MUST detect a visible trunk at 24 blocks!
        var desertHorizon = new baritone.pathing.calc.InMemoryTestWorld();
        for (int x = -50; x <= 50; x++) {
            for (int z = -50; z <= 50; z++) {
                desertHorizon.set(x, 63, z, Blocks.SAND.defaultBlockState());
            }
        }
        // Place a visible oak tree at (42, 64..68, 0)
        desertHorizon.set(42, 63, 0, Blocks.GRASS_BLOCK.defaultBlockState());
        for (int ty = 64; ty <= 67; ty++) {
            desertHorizon.set(42, ty, 0, Blocks.OAK_LOG.defaultBlockState());
        }
        desertHorizon.set(42, 68, 0, Blocks.OAK_LEAVES.defaultBlockState());
        var horizonRoam = new SurfaceRoamStrategy(12345L);
        BlockPos horizonWp = horizonRoam.chooseNextWaypoint(desertHorizon.toBsi(), new BlockPos(0, 64, 0));
        assertTrue("Standing on Desert sand with a visible tree at (+42, 64, 0), SurfaceRoamStrategy MUST steer East toward the tree (got " + horizonWp + ")!",
                horizonWp.getX() >= 20 && Math.abs(horizonWp.getZ()) <= 10);

        // Place a visible oak trunk at 24 blocks ahead along +Z (yaw=0 looks +Z)
        for (int ty = 64; ty <= 68; ty++) {
            desertHorizon.set(0, ty, 24, Blocks.OAK_LOG.defaultBlockState());
        }
        var farScanner = new baritone.process.diamond.HumanResourceScanner();
        var farTree = farScanner.findVisibleLog(
                desertHorizon.toBsi(), new BlockPos(0, 64, 0), new Rotation(0.0f, 0.0f), 100L, 26, 125.0, 0);
        assertTrue("HumanResourceScanner.findVisibleLog(radius=26) MUST detect a visible tree trunk 24 blocks away!",
                farTree.isPresent() && farTree.get().getZ() == 24);

        // 107. Multi-threat melee shield protection (exact h3 43:09 Cave Spider + Skeleton death):
        //      while engaging a melee Cave Spider at low HP (or during weapon recharge), if a SECONDARY
        //      Skeleton within 16m with LOS is actively aiming a bow, findSecondaryShieldThreat MUST
        //      return the Skeleton's aim point so we raise our Shield and block the fatal arrow!
        var caveSpiderTarget = new baritone.process.combat.TargetSnapshot(
                801, new net.minecraft.world.phys.Vec3(480, 9, -384), new net.minecraft.world.phys.Vec3(480, 9.4, -384),
                net.minecraft.world.phys.Vec3.ZERO, 2.2, 0.5, 12.0f, 12.0f, true,
                0.0f, false, false, true, true, false,
                java.util.EnumSet.of(baritone.process.combat.ThreatTrait.ARTHROPOD)
        );
        var aimingSkel = new baritone.process.combat.TargetSnapshot(
                802, new net.minecraft.world.phys.Vec3(486, 10, -382), new net.minecraft.world.phys.Vec3(486, 11.2, -382),
                net.minecraft.world.phys.Vec3.ZERO, 6.2, 1.99, 20.0f, 20.0f, true,
                0.0f, false, false, true, true, true,
                java.util.EnumSet.of(baritone.process.combat.ThreatTrait.RANGED, baritone.process.combat.ThreatTrait.UNDEAD)
        );
        var secShieldAim = baritone.process.CombatProcess.findSecondaryShieldThreat(
                List.of(caveSpiderTarget, aimingSkel), caveSpiderTarget, 1.0f, 4.7f, 14.5f);
        assertEquals("At 4.7 HP fighting a Cave Spider, MUST shield against a secondary aiming Skeleton!",
                aimingSkel.aimPoint, secShieldAim);
        var secShieldBetweenSwings = baritone.process.CombatProcess.findSecondaryShieldThreat(
                List.of(caveSpiderTarget, aimingSkel), caveSpiderTarget, 0.4f, 20.0f, 10.0f);
        assertEquals("During melee recharge (cooldown < 0.85), MUST shield against a secondary aiming Skeleton!",
                aimingSkel.aimPoint, secShieldBetweenSwings);

        // 108. Never abort RETURN_TO_SURFACE mid-climb at Y=44 when night falls if already carrying
        //      Iron Chestplate + healthy Shield (exact h3 30:20 bug that wasted 10 min yo-yoing back to Y=-56!):
        List<ItemStack> chestShieldInv = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        chestShieldInv.set(0, new ItemStack(Items.IRON_PICKAXE, 1));
        chestShieldInv.set(1, new ItemStack(Items.STONE_SWORD, 1));
        chestShieldInv.set(2, new ItemStack(Items.CRAFTING_TABLE, 1));
        chestShieldInv.set(3, new ItemStack(Items.FURNACE, 2));
        chestShieldInv.set(4, new ItemStack(Items.OAK_LOG, 12));
        chestShieldInv.set(5, new ItemStack(Items.TORCH, 23));
        SurvivalInventorySnapshot snapChestShieldNoFood = SurvivalInventorySnapshot.from(
                chestShieldInv,
                new ItemStack(Items.SHIELD, 1),
                Map.of(net.minecraft.world.entity.EquipmentSlot.CHEST, new ItemStack(Items.IRON_CHESTPLATE, 1))
        );
        DiamondLoopPlanner.Directive dFinishClimb = DiamondLoopPlanner.decide(
                snapChestShieldNoFood,
                new DiamondLoopPlanner.WorldContext(44, false, false, false, Collections.emptySet(), true, false),
                DiamondLoopPlanner.Config.defaults()
        );
        assertEquals("At Y=44 with Iron Chestplate + Shield and 0 food, MUST finish RETURN_TO_SURFACE instead of diving back to Y=-56!",
                DiamondLoopPlanner.ActionType.RETURN_TO_SURFACE, dFinishClimb.action());

        // 110. Shieldless arrow evasion in CombatProcess.tickTacticalRetreat + post-retreat roam redirect
        //      (exact h3 11:30..12:00 bug where unshielded CombatProcess walked straight away from a Skeleton
        //      and then DiamondLoop walked straight back to the stale pre-combat waypoint at 3.5 HP!):
        var dodgeOrigin = baritone.process.CombatProcess.findShieldlessRangedDodgeOrigin(
                List.of(caveSpiderTarget, aimingSkel), null);
        assertEquals("CombatProcess shieldless tactical_retreat MUST detect aiming Skeleton origin for perpendicular dodge!",
                aimingSkel.position, dodgeOrigin);
        var retreatRoam = new SurfaceRoamStrategy(99L);
        var flatSand = new baritone.pathing.calc.InMemoryTestWorld();
        for (int x = -60; x <= 60; x++) {
            for (int z = -60; z <= 60; z++) {
                flatSand.set(x, 63, z, Blocks.SAND.defaultBlockState());
            }
        }
        retreatRoam.chooseNextWaypoint(flatSand.toBsi(), new BlockPos(0, 64, 0));
        assertNotNull(retreatRoam.currentWaypoint());
        // Yaw -90 deg faces +X (East); redirectAwayFromThreat MUST clear stale waypoint and steer East!
        retreatRoam.redirectAwayFromThreat(-90.0f);
        assertNull("redirectAwayFromThreat MUST clear stale pre-combat waypoint!", retreatRoam.currentWaypoint());
        BlockPos postRetreatWp = retreatRoam.chooseNextWaypoint(flatSand.toBsi(), new BlockPos(0, 64, 0));
        assertTrue("After retreating East (yaw=-90), next roam waypoint MUST continue East (+X), never back West (got " + postRetreatWp + ")!",
                postRetreatWp.getX() > 0);

        // 112. Unarmored/shieldless nightfall surface shelter (exact h3 10:30..12:33 desert death):
        //      once Stone Pickaxe + Crafting Table + Furnace + >= 4p wood are in hand when pitch-black night
        //      falls with 0 armor and no Shield, IMMEDIATELY descend underground to MINE_IRON (and Coal!)
        //      instead of wandering dark deserts looking for bonus logs or animals!
        List<ItemStack> nightDesertStarter = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        nightDesertStarter.set(0, new ItemStack(Items.STONE_PICKAXE, 1));
        nightDesertStarter.set(1, new ItemStack(Items.STONE_SWORD, 1));
        nightDesertStarter.set(2, new ItemStack(Items.CRAFTING_TABLE, 1));
        nightDesertStarter.set(3, new ItemStack(Items.FURNACE, 2));
        nightDesertStarter.set(4, new ItemStack(Items.OAK_PLANKS, 5));
        DiamondLoopPlanner.Directive dUnarmoredNightShelter = DiamondLoopPlanner.decide(
                SurvivalInventorySnapshot.from(nightDesertStarter, ItemStack.EMPTY, Collections.emptyMap()),
                new DiamondLoopPlanner.WorldContext(70, true, false, false, Collections.emptySet(), true, false),
                DiamondLoopPlanner.Config.defaults()
        );
        assertEquals("Unarmored/shieldless at night on surface with Stone Pick + Table + Furnace + 5p wood MUST descend to MINE_IRON immediately!",
                DiamondLoopPlanner.ActionType.MINE_IRON, dUnarmoredNightShelter.action());
        // And once underground at Y=58 during night with 0 torches + 5p wood, MUST stay underground mining
        // Coal/Iron instead of yo-yoing back out into the midnight desert for torches!
        DiamondLoopPlanner.Directive dNoMidnightTorchYoYo = DiamondLoopPlanner.decide(
                SurvivalInventorySnapshot.from(nightDesertStarter, ItemStack.EMPTY, Collections.emptyMap()),
                new DiamondLoopPlanner.WorldContext(58, false, false, false, Collections.emptySet(), true, false),
                DiamondLoopPlanner.Config.defaults()
        );
        assertEquals("Underground at Y=58 during night with 0 torches + 5p wood + Stone Pick MUST stay in MINE_IRON instead of climbing into midnight desert!",
                DiamondLoopPlanner.ActionType.MINE_IRON, dNoMidnightTorchYoYo.action());

        // 113. Long-range Skeleton shield detection (11..22m) & occluded-wall melee non-suppression
        //      (exact h3 47:52..47:58 death where a Skeleton at 11..20m shot 4 consecutive arrows while
        //      shield=315 never raised because defenseRadius=10 and occluded melee within 5m suppressed shield!):
        var farAimingSkel = new baritone.process.combat.TargetSnapshot(
                805, new net.minecraft.world.phys.Vec3(420, 22, -481), new net.minecraft.world.phys.Vec3(420, 23.2, -481),
                net.minecraft.world.phys.Vec3.ZERO, 17.5, 1.99, 20.0f, 20.0f, true,
                0.0f, false, false, true, false, true,
                java.util.EnumSet.of(baritone.process.combat.ThreatTrait.RANGED, baritone.process.combat.ThreatTrait.UNDEAD)
        );
        var occludedWallZombie = new baritone.process.combat.TargetSnapshot(
                806, new net.minecraft.world.phys.Vec3(435, 18, -481), new net.minecraft.world.phys.Vec3(435, 19.2, -481),
                net.minecraft.world.phys.Vec3.ZERO, 4.0, 1.95, 20.0f, 20.0f, false,
                0.0f, false, false, true, false, false,
                java.util.EnumSet.of(baritone.process.combat.ThreatTrait.UNDEAD)
        );
        assertEquals("Aiming Skeleton at 17.5m with LOS MUST trigger Shield even when a Zombie sits occluded 4m behind rock!",
                farAimingSkel.aimPoint,
                baritone.process.CombatProcess.findImminentShieldTarget(
                        List.of(farAimingSkel, occludedWallZombie), null));
        assertTrue("RETALIATION_ENGAGE_RADIUS must cover >= 20m cave Skeleton snipers!",
                baritone.process.combat.CombatTactics.RETALIATION_ENGAGE_RADIUS >= 20.0);

        // 115. Zero-armor night surface shelter even WITH a Shield (exact h3 31:00..32:39 Night-2 death
        //      where crafting Shield with armor=0 turned off unarmoredNightSurface and marched straight
        //      into a Camel-Husk + Parched pack!):
        List<ItemStack> nightShieldNoArmor = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        nightShieldNoArmor.set(0, new ItemStack(Items.IRON_PICKAXE, 1));
        nightShieldNoArmor.set(1, new ItemStack(Items.STONE_PICKAXE, 1));
        nightShieldNoArmor.set(2, new ItemStack(Items.CRAFTING_TABLE, 1));
        nightShieldNoArmor.set(3, new ItemStack(Items.FURNACE, 2));
        nightShieldNoArmor.set(4, new ItemStack(Items.OAK_PLANKS, 2));
        nightShieldNoArmor.set(5, new ItemStack(Items.TORCH, 25));
        DiamondLoopPlanner.Directive dZeroArmorNightDescend = DiamondLoopPlanner.decide(
                SurvivalInventorySnapshot.from(nightShieldNoArmor, new ItemStack(Items.SHIELD, 1), Collections.emptyMap()),
                new DiamondLoopPlanner.WorldContext(63, true, false, false, Collections.emptySet(), true, false),
                new DiamondLoopPlanner.Config(-54, 16, true, 3, true, true, true, 160, 2, 48, 8, 24, 7, 3, 2)
        );
        assertEquals("At night on surface with armor=0 (even with Shield!), 25 torches, 2p wood, MUST descend to MINE_IRON instead of roaming pitch-black desert!",
                DiamondLoopPlanner.ActionType.MINE_IRON, dZeroArmorNightDescend.action());

        // 116. Zero-wood + zero-armor nightfall shelter (exact h3 10:30 bug where cooking 2 rabbits burned
        //      the last plank -> wood=0p right at sunset!): with Stone Pick + Table + Furnace + armor=0 at
        //      night, MUST descend to MINE_IRON (not roam dark desert for 2p!) and stay underground mining
        //      Coal & Iron (crafting Iron Chestplate from 8 ingots with 0 sticks!) until Dawn!
        List<ItemStack> nightZeroWood = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        nightZeroWood.set(0, new ItemStack(Items.STONE_PICKAXE, 1));
        nightZeroWood.set(1, new ItemStack(Items.STONE_SWORD, 1));
        nightZeroWood.set(2, new ItemStack(Items.CRAFTING_TABLE, 1));
        nightZeroWood.set(3, new ItemStack(Items.FURNACE, 2));
        DiamondLoopPlanner.Directive dZeroWoodNightSurf = DiamondLoopPlanner.decide(
                SurvivalInventorySnapshot.from(nightZeroWood, ItemStack.EMPTY, Collections.emptyMap()),
                new DiamondLoopPlanner.WorldContext(70, true, false, false, Collections.emptySet(), true, false),
                DiamondLoopPlanner.Config.defaults()
        );
        assertEquals("At night on surface with 0 wood + 0 armor + Stone Pick + Table + Furnace, MUST descend to MINE_IRON!",
                DiamondLoopPlanner.ActionType.MINE_IRON, dZeroWoodNightSurf.action());
        DiamondLoopPlanner.Directive dZeroWoodNightUnder = DiamondLoopPlanner.decide(
                SurvivalInventorySnapshot.from(nightZeroWood, ItemStack.EMPTY, Collections.emptyMap()),
                new DiamondLoopPlanner.WorldContext(58, false, false, false, Collections.emptySet(), true, false),
                DiamondLoopPlanner.Config.defaults()
        );
        assertEquals("Underground at night with 0 wood + 0 armor + Stone Pick, MUST stay in MINE_IRON until Dawn!",
                DiamondLoopPlanner.ActionType.MINE_IRON, dZeroWoodNightUnder.action());
        nightZeroWood.set(4, new ItemStack(Items.IRON_INGOT, 8));
        DiamondLoopPlanner.Directive dZeroWoodCraftChest = DiamondLoopPlanner.decide(
                SurvivalInventorySnapshot.from(nightZeroWood, ItemStack.EMPTY, Collections.emptyMap()),
                new DiamondLoopPlanner.WorldContext(20, false, false, false, Collections.emptySet(), true, false),
                DiamondLoopPlanner.Config.defaults()
        );
        assertEquals("With 8 iron ingots and 0 sticks underground at night, MUST craft IRON_CHESTPLATE immediately!",
                Items.IRON_CHESTPLATE, dZeroWoodCraftChest.item());

        // 117. Bare-hand RETURN_TO_SURFACE watchdog stall limit & proactive Stone Pickaxe replacement
        //      (exact h3 18:10..44:50 26-minute spin-in-place bug where 420t < 450t 3-block stone step!):
        assertTrue("Bare-hand stone RETURN_TO_SURFACE stall limit MUST exceed 450t (3-block stone step)!",
                baritone.process.DiamondLoopProcess.computeWatchdogStallLimit(
                        baritone.api.process.IDiamondLoopProcess.Phase.RETURN_TO_SURFACE, 37, true) >= 700);
        assertTrue("Bare-hand deepslate RETURN_TO_SURFACE stall limit MUST exceed 900t (3-block deepslate step)!",
                baritone.process.DiamondLoopProcess.computeWatchdogStallLimit(
                        baritone.api.process.IDiamondLoopProcess.Phase.RETURN_TO_SURFACE, -30, true) >= 1000);
        ItemStack wornStonePick = new ItemStack(Items.STONE_PICKAXE, 1);
        wornStonePick.setDamageValue(wornStonePick.getMaxDamage() - 45);
        List<ItemStack> lowStonePickInv = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        lowStonePickInv.set(0, wornStonePick);
        lowStonePickInv.set(1, new ItemStack(Items.CRAFTING_TABLE, 1));
        lowStonePickInv.set(2, new ItemStack(Items.FURNACE, 2));
        lowStonePickInv.set(3, new ItemStack(Items.COBBLESTONE, 16));
        lowStonePickInv.set(4, new ItemStack(Items.OAK_PLANKS, 3));
        DiamondLoopPlanner.Directive dReplaceStonePick = DiamondLoopPlanner.decide(
                SurvivalInventorySnapshot.from(lowStonePickInv, ItemStack.EMPTY, Collections.emptyMap()),
                DiamondLoopPlanner.WorldContext.of(16, false),
                DiamondLoopPlanner.Config.defaults()
        );
        assertEquals("At Y=16 with worn Stone Pick (45 dur <= 55), cobble & sticks, MUST craft fresh Stone Pick before it shatters!",
                Items.STONE_PICKAXE, dReplaceStonePick.item());

        // 118. Continuous sprint momentum during GoalRunAway retreats (exact h3 52:17..52:28 Spider chase bug
        //      where 6-tick GoalRunAway refreshes canceled sprint pathing every 0.3s, slowing speed to 1.9 m/s!):
        assertTrue("Clean retreat path MUST NOT refresh GoalRunAway every 6 ticks (must preserve >= 30t sprint momentum)!",
                baritone.process.CombatProcess.computeRetreatGoalRefreshInterval(false) >= 30);
        assertTrue("Threat-intercepted retreat path MUST refresh quickly (<= 10t)!",
                baritone.process.CombatProcess.computeRetreatGoalRefreshInterval(true) <= 10);

        // 119. Hard-Mode Skeleton retreat blacklisting, dual-Skeleton secondary shielding, AutoEat hostile
        //      proximity guard, and post-combat cover regeneration (exact h4 38:47..39:58 cave death fix!):
        assertFalse("NEVER increment offensive stall/blacklist counters while retreating!",
                baritone.process.CombatProcess.shouldTrackOffensiveTargetStall(
                        true, baritone.process.combat.CombatTactics.Tactic.TACTICAL_RETREAT, false));
        assertFalse("NEVER increment offensive stall/blacklist counters during KITE_CREEPER!",
                baritone.process.CombatProcess.shouldTrackOffensiveTargetStall(
                        false, baritone.process.combat.CombatTactics.Tactic.KITE_CREEPER, false));
        assertFalse("NEVER increment offensive stall/blacklist counters during COMBAT_EAT!",
                baritone.process.CombatProcess.shouldTrackOffensiveTargetStall(
                        false, baritone.process.combat.CombatTactics.Tactic.COMBAT_EAT, false));
        assertFalse("NEVER increment offensive stall/blacklist counters when below retreat HP!",
                baritone.process.CombatProcess.shouldTrackOffensiveTargetStall(
                        false, baritone.process.combat.CombatTactics.Tactic.ENGAGE_MELEE, true));
        assertTrue("Healthy active melee engagement MUST still track stall against unreachable mobs!",
                baritone.process.CombatProcess.shouldTrackOffensiveTargetStall(
                        false, baritone.process.combat.CombatTactics.Tactic.ENGAGE_MELEE, false));

        var primarySkelFar = new baritone.process.combat.TargetSnapshot(
                901, new net.minecraft.world.phys.Vec3(5.0, -52, 0), new net.minecraft.world.phys.Vec3(5.0, -50.5, 0),
                net.minecraft.world.phys.Vec3.ZERO, 5.0, 1.99, 20.0f, 20.0f, true,
                0.0f, false, false, true, true, false,
                java.util.EnumSet.of(baritone.process.combat.ThreatTrait.RANGED, baritone.process.combat.ThreatTrait.UNDEAD)
        );
        var primarySkelClose = new baritone.process.combat.TargetSnapshot(
                901, new net.minecraft.world.phys.Vec3(2.5, -52, 0), new net.minecraft.world.phys.Vec3(2.5, -50.5, 0),
                net.minecraft.world.phys.Vec3.ZERO, 2.5, 1.99, 20.0f, 20.0f, true,
                0.0f, false, false, true, true, false,
                java.util.EnumSet.of(baritone.process.combat.ThreatTrait.RANGED, baritone.process.combat.ThreatTrait.UNDEAD)
        );
        var secondaryAimingSkel = new baritone.process.combat.TargetSnapshot(
                902, new net.minecraft.world.phys.Vec3(7.5, -52, 2), new net.minecraft.world.phys.Vec3(7.5, -50.5, 2),
                net.minecraft.world.phys.Vec3.ZERO, 7.8, 1.99, 20.0f, 20.0f, true,
                0.0f, false, false, true, true, true,
                java.util.EnumSet.of(baritone.process.combat.ThreatTrait.RANGED, baritone.process.combat.ThreatTrait.UNDEAD)
        );
        assertNotNull("While closing on Skeleton #1 at 5.0m (even with cooldown=1.0 & 20 HP), MUST shield aiming Skeleton #2!",
                baritone.process.CombatProcess.findSecondaryShieldThreat(
                        List.of(primarySkelFar, secondaryAimingSkel), primarySkelFar, 1.0f, 20.0f, 11.5f));
        assertNull("Inside melee swing reach (2.5m) with full cooldown & healthy HP, allow landing the swing!",
                baritone.process.CombatProcess.findSecondaryShieldThreat(
                        List.of(primarySkelClose, secondaryAimingSkel), primarySkelClose, 1.0f, 20.0f, 11.5f));

        assertTrue("AutoEat MUST refuse to freeze in LOS of a Skeleton at 11.4m!",
                baritone.process.human.AutoEatProcess.isUnsafeToEatNearHostile(true, true, 11.4, 18));
        assertTrue("AutoEat MUST refuse to freeze within 10m peek range of a Skeleton even if LOS flickers!",
                baritone.process.human.AutoEatProcess.isUnsafeToEatNearHostile(true, false, 9.5, 16));
        assertFalse("AutoEat MAY eat safely behind solid cover 12.5m from a Skeleton with zero LOS!",
                baritone.process.human.AutoEatProcess.isUnsafeToEatNearHostile(true, false, 12.5, 16));
        assertTrue("AutoEat MUST refuse to freeze with a melee hostile 5.5m away in clear LOS!",
                baritone.process.human.AutoEatProcess.isUnsafeToEatNearHostile(false, true, 5.5, 14));

        assertTrue("At 3.2 HP with full food (20) right after retreating from a Skeleton, MUST hold cover to regenerate!",
                baritone.process.DiamondLoopProcess.shouldHoldPostCombatCoverToHeal(
                        1000L, 1300L, 3.2f, 20.0f, 20, false, false, false, 20));
        assertFalse("Once regenerated to 15+ HP, resume immediately!",
                baritone.process.DiamondLoopProcess.shouldHoldPostCombatCoverToHeal(
                        1050L, 1300L, 15.0f, 20.0f, 20, false, false, false, 70));
        assertFalse("If food drops below 18, release hold so AutoEat can restore regeneration!",
                baritone.process.DiamondLoopProcess.shouldHoldPostCombatCoverToHeal(
                        1050L, 1300L, 9.0f, 20.0f, 17, false, false, false, 70));
        assertFalse("Never hold cover while burning/in lava/in water or past 200-tick cap!",
                baritone.process.DiamondLoopProcess.shouldHoldPostCombatCoverToHeal(
                        1050L, 1300L, 6.0f, 20.0f, 20, false, false, true, 10));
        assertFalse("Cap cover hold at 200 ticks so bot can never stall!",
                baritone.process.DiamondLoopProcess.shouldHoldPostCombatCoverToHeal(
                        1050L, 1300L, 6.0f, 20.0f, 20, false, false, false, 200));

        // 120. Dead-end tunnel Zombie survival: Stone Sword beats Stone Axe (even from backpack vs hotbar!),
        //      point-blank aim tolerance prevents pinned-wall orbit lock, and dead-end stub paths trigger
        //      cornered stand-and-fight even against 2+ unshielded Zombies!
        List<ItemStack> swordVsAxe = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        swordVsAxe.set(1, new ItemStack(Items.STONE_SWORD, 1));
        swordVsAxe.set(12, new ItemStack(Items.STONE_AXE, 1));
        var soloWeaponChoice = baritone.process.combat.WeaponSelector.selectBestMelee(
                swordVsAxe, Set.of(baritone.process.combat.ThreatTrait.UNDEAD), 1, 0.0f, false, false, 10);
        assertEquals("Stone Sword (1.6/s, 8.0 DPS) MUST beat Stone Axe (0.8/s, 7.2 DPS) even vs 1 mob!",
                1, soloWeaponChoice.slot);

        List<ItemStack> diaAxeVsStoneSword = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        diaAxeVsStoneSword.set(1, new ItemStack(Items.STONE_SWORD, 1));
        diaAxeVsStoneSword.set(2, new ItemStack(Items.DIAMOND_AXE, 1));
        var tierChoice = baritone.process.combat.WeaponSelector.selectBestMelee(
                diaAxeVsStoneSword, Set.of(baritone.process.combat.ThreatTrait.UNDEAD), 1, 0.0f, false, false, 10);
        assertEquals("Diamond Axe (9.0 DPS) should still beat Stone Sword (8.0 DPS) vs 1 mob!",
                2, tierChoice.slot);

        assertTrue("Body-contact hitboxDist (0.4m) MUST widen aim tolerance >= 90 deg to prevent pinned-wall orbit lock!",
                baritone.process.combat.CombatExecutor.computeEffectiveAimToleranceDeg(16.0, 0.4) >= 90.0);
        assertEquals("Normal melee reach (2.2m) keeps base aim tolerance!",
                16.0, baritone.process.combat.CombatExecutor.computeEffectiveAimToleranceDeg(16.0, 2.2), 1e-6);

        assertTrue("Underground dead-end GoalRunAway stub path MUST flag physicallyCornered!",
                baritone.process.CombatProcess.isPhysicallyCorneredInTunnel(true, false, false, true, false));
        assertTrue("Two unshielded Zombies at 2.0m MUST trigger stand-and-fight knockback instead of freezing!",
                baritone.process.CombatProcess.shouldStandAndFightCorneredMelee(2, 2.0, false, false));
        assertTrue("Two unshielded Zombies at 3.2m while dead-end cornered MUST trigger stand-and-fight!",
                baritone.process.CombatProcess.shouldStandAndFightCorneredMelee(2, 3.2, false, true));

        // 121. Hard-Mode mining & torch efficiency (eliminates 27-min Y=16 iron stall & late wood climbs):
        int[] diaTorch = baritone.process.DiamondLoopProcess.resolveUndergroundTorchParams(
                baritone.api.process.IDiamondLoopProcess.Phase.MINE_DIAMONDS, true);
        assertEquals("Diamond branch mode must keep eyeLight=5 for d=4 poke-holes!", 5, diaTorch[0]);
        assertEquals("Diamond branch mode must keep spacing=8 for poke-holes!", 8, diaTorch[1]);
        int[] ironTorch = baritone.process.DiamondLoopProcess.resolveUndergroundTorchParams(
                baritone.api.process.IDiamondLoopProcess.Phase.MINE_IRON, true);
        assertEquals("Iron mining uses lean mob-proof light=3 (blockLight>=4 everywhere)!", 3, ironTorch[0]);
        assertEquals("Iron mining uses lean spacing=10 (-25% wood/torch burn)!", 10, ironTorch[1]);

        assertTrue("Keep lean 3-deep every-8-block poke-holes active during MINE_IRON!",
                baritone.process.DiamondLoopProcess.shouldDigPokeHoles(true, true));
        assertEquals("Iron poke-holes use stride 8 (60% less stone digging than stride 4)!",
                8, baritone.process.DiamondLoopProcess.resolvePokeStationStride(true));
        assertEquals("Diamond poke-holes keep stride 4!",
                4, baritone.process.DiamondLoopProcess.resolvePokeStationStride(false));
        assertEquals("Iron poke-holes cap depth at 3 (works with lean light=3 spacing=10 torches)!",
                3, baritone.process.DiamondLoopProcess.resolveEffectivePokeDepth(8, true));
        assertEquals("Diamond poke-holes reach full depth 4!",
                4, baritone.process.DiamondLoopProcess.resolveEffectivePokeDepth(8, false));

        // 122. SafetyRetreat shield-stall unpinning (prevents 70s frozen tile draining 336-dur Shield under Skeleton fire!):
        assertEquals("Unpinned SafetyRetreat shields Skeletons early at 6 draw ticks!",
                6, baritone.process.human.SafetyRetreatProcess.computeRetreatShieldMinDrawTicks(0));
        assertTrue("Pinned >= 25 ticks on same tile MUST tighten draw threshold >= 13 so GoalRunAway escapes!",
                baritone.process.human.SafetyRetreatProcess.computeRetreatShieldMinDrawTicks(25) >= 13);

        Map<net.minecraft.world.entity.EquipmentSlot, ItemStack> chestOnlyWorn =
                new java.util.EnumMap<>(net.minecraft.world.entity.EquipmentSlot.class);
        chestOnlyWorn.put(net.minecraft.world.entity.EquipmentSlot.CHEST, new ItemStack(Items.IRON_CHESTPLATE, 1));
        SurvivalInventorySnapshot snapChestOnly = SurvivalInventorySnapshot.from(
                new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY)), ItemStack.EMPTY, chestOnlyWorn);
        assertEquals("2nd Iron Armor piece after Chestplate should be cost-efficient IRON_BOOTS (4 iron, worn until final Diamond piece)!",
                Items.IRON_BOOTS, snapChestOnly.nextMissingIronArmorPiece);

        // 123. Coastal bounce anti-backtrack + non-looping open-ocean crossing (prevents 350-block ocean square!):
        assertTrue("Coastal 360-deg bounce MUST penalize 180-deg backtrack (align=-0.9) to turn along unvisited coast!",
                SurfaceRoamStrategy.computeCoastalBacktrackPenalty(false, -0.9) <= -10.0);
        assertEquals("90-deg coastal turn (align=0.0) must NOT be penalized!",
                0.0, SurfaceRoamStrategy.computeCoastalBacktrackPenalty(false, 0.0), 1e-6);
        assertTrue("Open-ocean course nudge must be gentle (<= 45 deg), never 90-deg boxes back to starting desert!",
                SurfaceRoamStrategy.computeOceanPivotRad() <= Math.PI * 0.25 + 1e-6);

        // 124. At Y=16 with 1 worn Iron Pickaxe (70 dur) + 1 fresh Iron Pickaxe (250 dur, total 320 < 390),
        //      MUST secure spare pickaxe durability BEFORE departing Y=16 so Pick #1 never breaks at Y=-11
        //      and forces an 18-minute climb back up (exact h3 40:00->58:00 waste!); AND while unarmored
        //      at Y=17 with ample wood/torches & not starving, finish Iron Chestplate before dawn food climbs!
        ItemStack wornPick70 = new ItemStack(Items.IRON_PICKAXE, 1);
        wornPick70.setDamageValue(wornPick70.getMaxDamage() - 70);
        List<ItemStack> wornTwoPicksY16 = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        wornTwoPicksY16.set(0, wornPick70);
        wornTwoPicksY16.set(1, new ItemStack(Items.IRON_PICKAXE, 1));
        wornTwoPicksY16.set(2, new ItemStack(Items.IRON_SWORD, 1));
        wornTwoPicksY16.set(3, new ItemStack(Items.CRAFTING_TABLE, 1));
        wornTwoPicksY16.set(4, new ItemStack(Items.FURNACE, 2));
        wornTwoPicksY16.set(5, new ItemStack(Items.COOKED_BEEF, 8));
        wornTwoPicksY16.set(6, new ItemStack(Items.TORCH, 24));
        wornTwoPicksY16.set(7, new ItemStack(Items.OAK_LOG, 12));
        Map<net.minecraft.world.entity.EquipmentSlot, ItemStack> worn2Iron =
                new java.util.EnumMap<>(net.minecraft.world.entity.EquipmentSlot.class);
        worn2Iron.put(net.minecraft.world.entity.EquipmentSlot.CHEST, new ItemStack(Items.IRON_CHESTPLATE, 1));
        worn2Iron.put(net.minecraft.world.entity.EquipmentSlot.FEET, new ItemStack(Items.IRON_BOOTS, 1));
        DiamondLoopPlanner.Config cfgHard2Pick = new DiamondLoopPlanner.Config(
                -56, 16, true, 3, true, true, true, 160, 2, 48, 8, 24, 7, 2, 2);
        var dPrepDurBeforeDeep = DiamondLoopPlanner.decide(
                SurvivalInventorySnapshot.from(wornTwoPicksY16, new ItemStack(Items.SHIELD, 1), worn2Iron),
                DiamondLoopPlanner.WorldContext.of(16, false),
                cfgHard2Pick
        );
        assertEquals("At Y=16 with only 320 total iron pickaxe durability (< 390), MUST mine/craft spare pick before descending!",
                DiamondLoopPlanner.ActionType.MINE_IRON, dPrepDurBeforeDeep.action());

        List<ItemStack> unarmoredDawnY17 = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        unarmoredDawnY17.set(0, new ItemStack(Items.IRON_PICKAXE, 1));
        unarmoredDawnY17.set(1, new ItemStack(Items.STONE_PICKAXE, 1));
        unarmoredDawnY17.set(2, new ItemStack(Items.CRAFTING_TABLE, 1));
        unarmoredDawnY17.set(3, new ItemStack(Items.FURNACE, 2));
        unarmoredDawnY17.set(4, new ItemStack(Items.TORCH, 15));
        unarmoredDawnY17.set(5, new ItemStack(Items.OAK_LOG, 24));
        var dFinishIronBeforeDawnFood = DiamondLoopPlanner.decide(
                SurvivalInventorySnapshot.from(unarmoredDawnY17, new ItemStack(Items.SHIELD, 1), Collections.emptyMap()),
                DiamondLoopPlanner.WorldContext.of(17, false),
                cfgHard2Pick
        );
        assertEquals("Unarmored at Y=17 with ample wood/torches and not starving, finish Iron Chestplate before dawn food climb!",
                DiamondLoopPlanner.ActionType.MINE_IRON, dFinishIronBeforeDawnFood.action());

        // 125. Aquifer-escape monotone forward projection & anti-oscillation stall pivot (exact h3 52:10..74:40
        //      22-minute X=643<->649 ping-pong fix!):
        assertEquals(6, baritone.process.DiamondLoopProcess.computeOceanEscapeProjection(
                new BlockPos(649, 20, -889), new BlockPos(643, 21, -890), 1, 0));
        assertEquals(0, baritone.process.DiamondLoopProcess.computeOceanEscapeProjection(
                new BlockPos(643, 21, -890), new BlockPos(643, 21, -890), 1, 0));
        assertTrue("Oscillating 200+ ticks with pickaxe without advancing MUST pivot aquifer escape!",
                baritone.process.DiamondLoopProcess.shouldPivotStalledOceanEscape(200, false));
        assertFalse("Bare-handed digging at Y>=0 gets full stone-break margin (< 750t) before pivoting!",
                baritone.process.DiamondLoopProcess.shouldPivotStalledOceanEscape(360, true, 48));
        assertTrue("Bare-handed oscillation >= 750t at Y>=0 MUST still pivot & climb out instead of looping 22 min!",
                baritone.process.DiamondLoopProcess.shouldPivotStalledOceanEscape(750, true, 48));
        assertFalse("Bare-handed digging in deepslate (Y<0) gets 1100t margin!",
                baritone.process.DiamondLoopProcess.shouldPivotStalledOceanEscape(750, true, -20));
        assertTrue("Bare-handed oscillation >= 1100t in deepslate MUST pivot!",
                baritone.process.DiamondLoopProcess.shouldPivotStalledOceanEscape(1100, true, -20));
        assertEquals(1, baritone.process.DiamondLoopProcess.computeOceanEscapeMinAdvance(true));
        assertEquals(3, baritone.process.DiamondLoopProcess.computeOceanEscapeMinAdvance(false));

        // 126A. Biome-aware food roaming: Mangrove Swamp / Desert / Badlands floors are livestock-barren;
        //       seekingFood MUST NOT lock onto Mangrove trees (which traps GATHER_FOOD in a 70m circle!),
        //       and MUST steer straight toward visible grassy biomes when standing on barren/mud floors!
        assertTrue(baritone.process.explorer.SurfaceRoamStrategy.isLivestockBarrenFloor(Blocks.MUD));
        assertTrue(baritone.process.explorer.SurfaceRoamStrategy.isLivestockBarrenFloor(Blocks.MUDDY_MANGROVE_ROOTS));
        assertTrue(baritone.process.explorer.SurfaceRoamStrategy.isLivestockBarrenFloor(Blocks.SAND));
        assertFalse(baritone.process.explorer.SurfaceRoamStrategy.isLivestockBarrenFloor(Blocks.GRASS_BLOCK));
        assertFalse("Food search MUST reject Mangrove tree beacons!",
                baritone.process.explorer.SurfaceRoamStrategy.isSuitableHorizonBeacon(true, true, true, false, true));
        assertFalse("Food search MUST reject random tree beacons when already on grass!",
                baritone.process.explorer.SurfaceRoamStrategy.isSuitableHorizonBeacon(true, true, false, false, false));
        assertTrue("Food search on Mangrove mud MUST lock onto visible grassy biome!",
                baritone.process.explorer.SurfaceRoamStrategy.isSuitableHorizonBeacon(true, false, false, true, true));
        assertTrue("Wood search on barren terrain MUST still lock onto Mangrove trees!",
                baritone.process.explorer.SurfaceRoamStrategy.isSuitableHorizonBeacon(false, true, true, false, true));

        // 126B. Hard-mode suicidal deep food climb prevention (exact h3 53:10 Y=-51 f=2 starvation death fix!):
        //       Climbing 120 blocks up from Y=-56 burns 2.5+ food points and kills you mid-shaft on Hard Mode!
        assertTrue("Hard Mode deep at Y=-51 with food<=3 and 0 food MUST suppress suicidal 120-block climb!",
                DiamondLoopPlanner.shouldSuppressSuicidalDeepFoodClimb(true, false, -51, -56, 2, 0, 0, true, 24));
        assertFalse("Hard Mode deep with food=5 still has margin to climb safely!",
                DiamondLoopPlanner.shouldSuppressSuicidalDeepFoodClimb(true, false, -51, -56, 5, 0, 0, true, 24));
        assertFalse("Shallow iron mine (Y=16) is close enough to climb safely!",
                DiamondLoopPlanner.shouldSuppressSuicidalDeepFoodClimb(true, false, 16, -56, 2, 0, 0, true, 24));
        List<ItemStack> deepHardLowFood = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        deepHardLowFood.set(0, new ItemStack(Items.DIAMOND_PICKAXE, 1));
        deepHardLowFood.set(1, new ItemStack(Items.DIAMOND_SWORD, 1));
        deepHardLowFood.set(2, new ItemStack(Items.CRAFTING_TABLE, 1));
        deepHardLowFood.set(3, new ItemStack(Items.FURNACE, 2));
        deepHardLowFood.set(4, new ItemStack(Items.TORCH, 24));
        deepHardLowFood.set(5, new ItemStack(Items.OAK_LOG, 24));
        Map<net.minecraft.world.entity.EquipmentSlot, ItemStack> worn3Dia =
                new java.util.EnumMap<>(net.minecraft.world.entity.EquipmentSlot.class);
        worn3Dia.put(net.minecraft.world.entity.EquipmentSlot.HEAD, new ItemStack(Items.DIAMOND_HELMET, 1));
        worn3Dia.put(net.minecraft.world.entity.EquipmentSlot.CHEST, new ItemStack(Items.DIAMOND_CHESTPLATE, 1));
        worn3Dia.put(net.minecraft.world.entity.EquipmentSlot.LEGS, new ItemStack(Items.DIAMOND_LEGGINGS, 1));
        var dNoSuicidalClimb = DiamondLoopPlanner.decide(
                SurvivalInventorySnapshot.from(deepHardLowFood, new ItemStack(Items.SHIELD, 1), worn3Dia),
                new DiamondLoopPlanner.WorldContext(-56, false, false, false, Collections.emptySet(), false, true, 2, true),
                cfgHard2Pick
        );
        assertEquals("At Y=-56 on Hard Mode with f=2 and 3/4 Diamond + 24 torches, keep flat-mining diamonds instead of starving mid-climb!",
                DiamondLoopPlanner.ActionType.MINE_DIAMONDS, dNoSuicidalClimb.action());
        var dNoSuicidalClimbY51 = DiamondLoopPlanner.decide(
                SurvivalInventorySnapshot.from(deepHardLowFood, new ItemStack(Items.SHIELD, 1), worn3Dia),
                new DiamondLoopPlanner.WorldContext(-51, false, false, false, Collections.emptySet(), false, true, 2, true),
                cfgHard2Pick
        );
        assertNotEquals("At Y=-51 on Hard Mode with f=2 and 3/4 Diamond + 24 torches, MUST NOT climb to surface!",
                DiamondLoopPlanner.ActionType.RETURN_TO_SURFACE, dNoSuicidalClimbY51.action());

        // 127A. Vertical-bounce watchdog immunity fix (exact h3 28:40..30:30 vine bounce at (550, 72..74, -556)):
        assertFalse("Bouncing +/-2 blocks in Y on the same XZ tile during GATHER_FOOD MUST NOT reset watchdog!",
                baritone.process.DiamondLoopProcess.hasMadeWatchdogProgress(
                        baritone.api.process.IDiamondLoopProcess.Phase.GATHER_FOOD, false,
                        new BlockPos(550, 72, -556), new BlockPos(550, 74, -556)));
        assertTrue("Moving >= 2 blocks horizontally during GATHER_FOOD MUST reset watchdog!",
                baritone.process.DiamondLoopProcess.hasMadeWatchdogProgress(
                        baritone.api.process.IDiamondLoopProcess.Phase.GATHER_FOOD, false,
                        new BlockPos(550, 72, -556), new BlockPos(552, 72, -556)));
        assertTrue("Normal diagonal staircasing during RETURN_TO_SURFACE still resets watchdog on +/-2 Y!",
                baritone.process.DiamondLoopProcess.hasMadeWatchdogProgress(
                        baritone.api.process.IDiamondLoopProcess.Phase.RETURN_TO_SURFACE, false,
                        new BlockPos(550, -40, -556), new BlockPos(550, -38, -556)));

        // 127B. Planks-can-supply-sticks check prevents aborting Y=-56 at wood=10p, tor=4, iron=1+2 when
        //       Diamond Pick reaches <= 24 durability (craft Iron Pickaxe underground instead of climbing!).
        List<ItemStack> lowDiaPickWithPlanksAndIron = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        ItemStack almostBrokenDiaPick = new ItemStack(Items.DIAMOND_PICKAXE, 1);
        almostBrokenDiaPick.setDamageValue(almostBrokenDiaPick.getMaxDamage() - 20);
        lowDiaPickWithPlanksAndIron.set(0, almostBrokenDiaPick);
        lowDiaPickWithPlanksAndIron.set(1, new ItemStack(Items.DIAMOND_SWORD, 1));
        lowDiaPickWithPlanksAndIron.set(2, new ItemStack(Items.CRAFTING_TABLE, 1));
        lowDiaPickWithPlanksAndIron.set(3, new ItemStack(Items.FURNACE, 2));
        lowDiaPickWithPlanksAndIron.set(4, new ItemStack(Items.TORCH, 4));
        lowDiaPickWithPlanksAndIron.set(5, new ItemStack(Items.OAK_PLANKS, 10));
        lowDiaPickWithPlanksAndIron.set(6, new ItemStack(Items.IRON_INGOT, 3));
        var dCraftIronPickUnderground = DiamondLoopPlanner.decide(
                SurvivalInventorySnapshot.from(lowDiaPickWithPlanksAndIron, new ItemStack(Items.SHIELD, 1), worn3Dia),
                new DiamondLoopPlanner.WorldContext(-56, false, false, false, Collections.emptySet(), false, true, 1, true),
                cfgHard2Pick
        );
        assertEquals("With 10 planks + 3 iron ingots + 4 torches at Y=-56, craft Iron Pickaxe instead of climbing for 'low wood'!",
                DiamondLoopPlanner.ActionType.CRAFT, dCraftIronPickUnderground.action());
        assertEquals(Items.IRON_PICKAXE, dCraftIronPickUnderground.item());

        // 128B. Surface search biome-relocation reset: walking >= 120 blocks horizontally on surface
        //       from where wood/food search timed out clears exhaustion so trees/animals in new biome are harvested!
        assertFalse("Staying within 80 blocks of barren spot MUST keep cooldown active!",
                baritone.process.DiamondLoopProcess.shouldResetSurfaceSearchExhaustion(
                        true, new BlockPos(368, 65, -829), new BlockPos(400, 65, -780)));
        assertTrue("Relocating >= 120 blocks on surface into a new biome MUST reset wood/food exhaustion!",
                baritone.process.DiamondLoopProcess.shouldResetSurfaceSearchExhaustion(
                        true, new BlockPos(368, 65, -829), new BlockPos(442, 64, -616)));
        assertFalse("Moving underground MUST NOT reset surface search exhaustion!",
                baritone.process.DiamondLoopProcess.shouldResetSurfaceSearchExhaustion(
                        false, new BlockPos(368, 65, -829), new BlockPos(442, 16, -616)));

        // 129A. Wood top-up roaming cap: >= 96p already covers 40+ torches + sticks -> 20s timeout (400t)
        //       instead of wandering 1,000 blocks across Plains/Desert for 121p -> 160p!
        assertEquals(400, baritone.process.DiamondLoopProcess.computeEffectiveWoodSearchTimeout(121));
        assertEquals(1200, baritone.process.DiamondLoopProcess.computeEffectiveWoodSearchTimeout(64));
        assertEquals(2400, baritone.process.DiamondLoopProcess.computeEffectiveWoodSearchTimeout(12));

        // 129B. Shieldless at Y=17 with Iron Chestplate + ample wood/torches: finish Shield before dawn climb!
        Map<net.minecraft.world.entity.EquipmentSlot, ItemStack> wornChestOnly =
                new java.util.EnumMap<>(net.minecraft.world.entity.EquipmentSlot.class);
        wornChestOnly.put(net.minecraft.world.entity.EquipmentSlot.CHEST, new ItemStack(Items.IRON_CHESTPLATE, 1));
        var dFinishShieldBeforeDawnFood = DiamondLoopPlanner.decide(
                SurvivalInventorySnapshot.from(unarmoredDawnY17, ItemStack.EMPTY, wornChestOnly),
                DiamondLoopPlanner.WorldContext.of(17, false),
                cfgHard2Pick
        );
        assertEquals("At Y=17 with Iron Chestplate but NO Shield and ample wood/torches, finish Shield before dawn food climb!",
                DiamondLoopPlanner.ActionType.MINE_IRON, dFinishShieldBeforeDawnFood.action());

        // 129C. Aquifer-escape triedMask prevents 180° backtracking after digging 24+ blocks under ocean!
        int triedAfterWestAndNorth = (1 << 2) | (1 << 0) | (1 << 3); // tried -X, forbade +X reverse, tried -Z
        assertEquals("Only untried direction +Z (1) may be selected, never 180° reverse +X (0)!",
                1, baritone.process.DiamondLoopProcess.chooseNextUntriedOceanEscapeDir(3, triedAfterWestAndNorth));
        assertEquals("When all 4 directions are tried/forbidden, return -1 to climb +8 blocks up!",
                -1, baritone.process.DiamondLoopProcess.chooseNextUntriedOceanEscapeDir(1, 0b1111));

        // 130A. Stronger coastal backtrack guard (-28.0 for 180° rebound, -10.0 for > 98° rebound) beats
        //       small coastal inlet penalty (-18.0) so hitting a Desert north coast turns along coast instead of U-turning!
        assertTrue("180° coastal backtrack penalty MUST exceed -18.0 water-midpoint penalty!",
                baritone.process.explorer.SurfaceRoamStrategy.computeCoastalBacktrackPenalty(false, -0.95) <= -25.0);
        assertTrue("Backward-diagonal coastal backtrack MUST also incur penalty!",
                baritone.process.explorer.SurfaceRoamStrategy.computeCoastalBacktrackPenalty(false, -0.30) < 0.0);

        // 130B. Unarmed + unarmored DEFEND guard (exact h3 07:38 fist/stick vs Hard-Mode Zombie death chain):
        assertTrue("Unarmed + 0-armor player in DEFEND mode MUST retreat instead of fist-fighting a Hard-Mode Zombie!",
                baritone.process.combat.CombatTactics.shouldAvoidUnarmedMeleeFight(true, false, 0));
        assertFalse("Player holding a real Stone/Iron Sword MUST still defend normally!",
                baritone.process.combat.CombatTactics.shouldAvoidUnarmedMeleeFight(true, true, 0));
        assertFalse("Explicit HUNT mode may still engage even unarmed!",
                baritone.process.combat.CombatTactics.shouldAvoidUnarmedMeleeFight(false, false, 0));

        // 131A. Lightly armored (< 3 pieces) underground at midnight with >= 4 torches & healthy pickaxe
        //       MUST stay underground mining iron instead of climbing out into a midnight Desert for wood!
        List<ItemStack> nightLowWoodWithTorches = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        nightLowWoodWithTorches.set(0, new ItemStack(Items.IRON_PICKAXE, 1));
        nightLowWoodWithTorches.set(1, new ItemStack(Items.STONE_SWORD, 1));
        nightLowWoodWithTorches.set(2, new ItemStack(Items.CRAFTING_TABLE, 1));
        nightLowWoodWithTorches.set(3, new ItemStack(Items.FURNACE, 2));
        nightLowWoodWithTorches.set(4, new ItemStack(Items.TORCH, 24));
        nightLowWoodWithTorches.set(5, new ItemStack(Items.COOKED_BEEF, 8));
        var dStayUndergroundMidnight = DiamondLoopPlanner.decide(
                SurvivalInventorySnapshot.from(nightLowWoodWithTorches, new ItemStack(Items.SHIELD, 1), wornChestOnly),
                new DiamondLoopPlanner.WorldContext(17, false, false, false, Collections.emptySet(), true, false, 19, true),
                cfgHard2Pick
        );
        assertEquals("At Y=17 at midnight with Iron Chestplate + Shield + 24 torches + food + 0 wood, stay underground mining iron until dawn!",
                DiamondLoopPlanner.ActionType.MINE_IRON, dStayUndergroundMidnight.action());

        // 131B. MC 26.3 Camel Husk + Parched duo (10-dmg Spear Husk + 6.8-dmg Parched archer): lightly armored
        //       player (< 12 armor) MUST tactically retreat even inside melee reach instead of trading hits!
        var spearHuskClose = new baritone.process.combat.TargetSnapshot(
                901, new Vec3(2.5, 63, 0), new Vec3(2.5, 64, 0), Vec3.ZERO, 2.5, 1.95, 20f, 20f,
                true, 0f, false, false, true, true, false,
                java.util.EnumSet.of(baritone.process.combat.ThreatTrait.HIGH_BURST_MELEE)
        );
        var parchedCompanion = new baritone.process.combat.TargetSnapshot(
                902, new Vec3(4.0, 64, 0), new Vec3(4.0, 65, 0), Vec3.ZERO, 4.0, 1.99, 20f, 20f,
                true, 0f, false, false, true, false, true,
                java.util.EnumSet.of(baritone.process.combat.ThreatTrait.RANGED)
        );
        assertTrue("Lightly armored (6) player facing Spear Husk + Parched duo MUST retreat even at 2.5m!",
                baritone.process.combat.CombatTactics.shouldAvoidUnsafeMeleeCharge(
                        true, spearHuskClose, List.of(spearHuskClose, parchedCompanion), true, 6, 3.0, false));
        // 131C. High-burst Spear Husk within 6.5m suppresses pre-aiming bow shield freeze so we run instead of getting stabbed!
        assertNull("Close HIGH_BURST_MELEE (<= 6.5m) MUST suppress pre-aiming bow shield freeze!",
                baritone.process.CombatProcess.findImminentShieldTarget(
                        List.of(spearHuskClose, parchedCompanion), null, null, 6, false));
        assertNull("Wading in water MUST suppress pre-aiming bow shield freeze!",
                baritone.process.CombatProcess.findImminentShieldTarget(
                        List.of(parchedCompanion), null, null, 6, true));

        // 132. Unarmored dusk/nightfall shelter (exact h3 10:40..12:43 open-hilltop charcoal smelt -> 2-Skeleton death):
        //      Duck underground BEFORE monsters spawn (clock >= 11800) and NEVER sit motionless on an open
        //      midnight hilltop smelting 10x charcoal with armor=0 when we can descend and smelt safely inside stone!
        assertFalse("Midday (clock 6000) is bright daylight!",
                baritone.process.DiamondLoopProcess.isDarkOrDuskSurface(false, 6000L));
        assertTrue("Sunset/dusk (clock 12200, 40s before mob spawn!) MUST count as dark/dusk surface!",
                baritone.process.DiamondLoopProcess.isDarkOrDuskSurface(false, 12200L));
        assertTrue("Pre-dawn (clock 23300, before undead burn!) MUST still hold shelter!",
                baritone.process.DiamondLoopProcess.isDarkOrDuskSurface(false, 23300L));
        assertFalse("Full morning sunrise (clock 23600) is safe daylight!",
                baritone.process.DiamondLoopProcess.isDarkOrDuskSurface(false, 23600L));
        List<ItemStack> duskHilltopLogs = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        duskHilltopLogs.set(0, new ItemStack(Items.STONE_PICKAXE, 1));
        duskHilltopLogs.set(1, new ItemStack(Items.STONE_SWORD, 1));
        duskHilltopLogs.set(2, new ItemStack(Items.CRAFTING_TABLE, 1));
        duskHilltopLogs.set(3, new ItemStack(Items.FURNACE, 2));
        duskHilltopLogs.set(4, new ItemStack(Items.OAK_LOG, 24));
        var dNoOpenHilltopCharcoalAtNight = DiamondLoopPlanner.decide(
                SurvivalInventorySnapshot.from(duskHilltopLogs, ItemStack.EMPTY, Collections.emptyMap()),
                new DiamondLoopPlanner.WorldContext(85, true, false, false, Collections.emptySet(), true, false, 9, true),
                cfgHard2Pick
        );
        assertEquals("At dusk/night with armor=0, 0 torches, and 24 logs on open surface, MUST descend into MINE_IRON first and smelt charcoal safely inside rock!",
                DiamondLoopPlanner.ActionType.MINE_IRON, dNoOpenHilltopCharcoalAtNight.action());

        // 133A. Reserve 2 sticks for a replacement Stone/Iron Pickaxe when crafting torches underground
        //       (exact h3 11:40 bug where 3p wood + 10 coal crafted 20 torches leaving 1p & 0 sticks -> bare-handed!):
        assertEquals("With 3 planks (4 sticks) + 10 coal + 7 torches underground, craft 8 torches & KEEP 2 sticks for pickaxe!",
                8, DiamondLoopPlanner.computeSafeTorchCraftCount(false, false, 7, 10, 0, 3));
        assertEquals("With only 2 sticks + 0 planks + 7 torches underground, craft 0 torches so 2 sticks stay for pickaxe!",
                0, DiamondLoopPlanner.computeSafeTorchCraftCount(false, false, 7, 10, 2, 0));
        assertEquals("With 0 torches and only 2 sticks, allow 4 emergency torches so we never mine pitch-black!",
                4, DiamondLoopPlanner.computeSafeTorchCraftCount(false, false, 0, 10, 2, 0));
        assertEquals("On surface or with Diamond Pickaxe, full torch craft (16 torches from 4 sticks) is allowed!",
                16, DiamondLoopPlanner.computeSafeTorchCraftCount(true, false, 0, 10, 0, 3));

        // 133B. Shieldless light-armor night wood search timeout capped at 400t (20s) when carrying a pickaxe!
        assertEquals(400, baritone.process.DiamondLoopProcess.computeEffectiveWoodSearchTimeout(5, true));

        // 134. Peninsula dead-end macro-revisit ocean crossing (exact h3 04:00 (83,-782) 1,300-block south Desert U-turn):
        assertTrue("Stepping back into a distinct visited 96x96 macro cell MUST count as revisited!",
                baritone.process.explorer.SurfaceRoamStrategy.isRevisitedLandTarget(false, true, false));
        assertFalse("Unvisited cell inside current 96x96 macro cell MUST NOT trigger false revisit!",
                baritone.process.explorer.SurfaceRoamStrategy.isRevisitedLandTarget(false, true, true));
        assertTrue("Coastal dead-end bounce into visited territory MUST immediately reach ocean-crossing heat (>= 4)!",
                baritone.process.explorer.SurfaceRoamStrategy.computeRevisitHeatGain(true) >= 4);

        // 135A. Underground midnight shelter when Stone Pickaxe breaks with 0 wood & 0 armor (exact h3 12:00->14:54 death!):
        //       Shelter safely inside our underground tunnel (WAIT_FOR_DAWN) instead of climbing into pitch-black Desert!
        List<ItemStack> brokenPickMidnightCave = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        brokenPickMidnightCave.set(0, new ItemStack(Items.STONE_SWORD, 1));
        brokenPickMidnightCave.set(1, new ItemStack(Items.CRAFTING_TABLE, 1));
        brokenPickMidnightCave.set(2, new ItemStack(Items.FURNACE, 2));
        brokenPickMidnightCave.set(3, new ItemStack(Items.COBBLESTONE, 32));
        var dShelterUntilDawn = DiamondLoopPlanner.decide(
                SurvivalInventorySnapshot.from(brokenPickMidnightCave, ItemStack.EMPTY, Collections.emptyMap()),
                new DiamondLoopPlanner.WorldContext(35, false, false, false, Collections.emptySet(), true, false, 19, true),
                cfgHard2Pick
        );
        assertEquals("Underground at midnight with 0 armor, 0 wood, and broken pickaxe MUST shelter (WAIT_FOR_DAWN) until sunrise!",
                DiamondLoopPlanner.ActionType.WAIT_FOR_DAWN, dShelterUntilDawn.action());

        // 135B. Don't burn last 2 sticks on optional STONE_AXE when only 3 planks exist (leaves 1p -> 0 sticks for pickaxe!):
        List<ItemStack> lowWoodAxeCheck = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        lowWoodAxeCheck.set(0, new ItemStack(Items.STONE_PICKAXE, 1));
        lowWoodAxeCheck.set(1, new ItemStack(Items.STONE_SWORD, 1));
        lowWoodAxeCheck.set(2, new ItemStack(Items.CRAFTING_TABLE, 1));
        lowWoodAxeCheck.set(3, new ItemStack(Items.FURNACE, 2));
        lowWoodAxeCheck.set(4, new ItemStack(Items.COBBLESTONE, 16));
        lowWoodAxeCheck.set(5, new ItemStack(Items.OAK_PLANKS, 3));
        var dSkipOptionalAxe = DiamondLoopPlanner.decide(
                SurvivalInventorySnapshot.from(lowWoodAxeCheck, ItemStack.EMPTY, Collections.emptyMap()),
                DiamondLoopPlanner.WorldContext.of(64, true),
                cfgHard2Pick
        );
        assertNotEquals("With only 3 planks (0 sticks spare after crafting), MUST NOT spend last sticks on optional STONE_AXE!",
                Items.STONE_AXE, dSkipOptionalAxe.item());

        // 136A. WAIT_FOR_DAWN MUST only trigger genuinely underground (Y <= 52), NEVER inside a Y=69 Desert house!
        var dNoDesertHouseShelter = DiamondLoopPlanner.decide(
                SurvivalInventorySnapshot.from(brokenPickMidnightCave, ItemStack.EMPTY, Collections.emptyMap()),
                new DiamondLoopPlanner.WorldContext(69, false, false, false, Collections.emptySet(), true, false, 19, true),
                cfgHard2Pick
        );
        assertEquals("At Y=69 under a Desert house roof, MUST exit via RETURN_TO_SURFACE instead of trapping in WAIT_FOR_DAWN!",
                DiamondLoopPlanner.ActionType.RETURN_TO_SURFACE, dNoDesertHouseShelter.action());

        // 136B. Revisit escape heading & coastal macro-heading anti-180° flip guard:
        double escapedRad = baritone.process.explorer.SurfaceRoamStrategy.computeRevisitEscapeHeading(Math.PI * 0.5, Math.PI * 0.5);
        assertTrue("Revisit escape heading MUST rotate away when macroHeadingRad aligned with revisited step!",
                Math.cos(escapedRad - Math.PI * 0.5) < 0.0);
        assertFalse("Peninsula tip MUST NOT flip macroHeadingRad 180° back where we came from!",
                baritone.process.explorer.SurfaceRoamStrategy.shouldCommitCoastalMacroHeading(-Math.PI * 0.5, Math.PI * 0.5));
        assertTrue("90° coastal turn IS allowed to commit macroHeadingRad!",
                baritone.process.explorer.SurfaceRoamStrategy.shouldCommitCoastalMacroHeading(-Math.PI * 0.5, 0.0));

        // 137A. Parabolic gravity-aware projectile evaluation (exact h4 04:37/04:58 Trident lobbed 19 blocks UP onto a cliff!):
        //       Straight-line ray misses the 3.6-block vertical gravity arc; parabolic tick kinematics catches it 11-14t before impact!
        //       Drowned at (0, 56, 0) throws trident at torso (6, 75.5, 8) with upward lob vy=+1.85 so gravity drops it onto torso at t≈13:
        var lobbedTrident = new baritone.process.combat.ProjectileThreat.ProjectileSnapshot(
                901,
                new net.minecraft.world.phys.Vec3(0.0, 56.0, 0.0),
                new net.minecraft.world.phys.Vec3(0.49, 1.90, 0.65),
                false, true, false, true
        );
        var cliffTorso = new net.minecraft.world.phys.Vec3(6.0, 75.5, 8.0);
        var tridentShieldEval = baritone.process.combat.ProjectileThreat.evaluate(lobbedTrident, cliffTorso, 3.0, false, true);
        assertEquals("Parabolic lobbed trident arcing 19 blocks up onto cliff torso MUST trigger SHIELD!",
                baritone.process.combat.ProjectileThreat.Action.SHIELD, tridentShieldEval.action);
        assertTrue("Parabolic trident MUST be caught >= 8 ticks before impact for shield warmup/sidestep!",
                tridentShieldEval.ticksToImpact >= 8.0 && tridentShieldEval.ticksToImpact <= 14.0);
        var tridentDodgeEval = baritone.process.combat.ProjectileThreat.evaluate(lobbedTrident, cliffTorso, 3.0, false, false);
        assertEquals("Without a shield, parabolic lobbed trident MUST trigger SIDESTEP dodge!",
                baritone.process.combat.ProjectileThreat.Action.SIDESTEP, tridentDodgeEval.action);
        //       Sanity check: a parabolic trident flying completely off to the side MUST still be Action.NONE
        var wideMissTrident = new baritone.process.combat.ProjectileThreat.ProjectileSnapshot(
                902,
                new net.minecraft.world.phys.Vec3(0.0, 56.0, 0.0),
                new net.minecraft.world.phys.Vec3(-1.2, 1.0, 0.0),
                false, true, false, true
        );
        assertEquals("Off-course parabolic trident MUST NOT trigger false alerts!",
                baritone.process.combat.ProjectileThreat.Action.NONE,
                baritone.process.combat.ProjectileThreat.evaluate(wideMissTrident, cliffTorso, 3.0, false, true).action);

        // 137B. Continuous-pose ranged mobs (Trident Drowned / Blaze / Pillager) MUST NOT freeze GoalRunAway:
        assertFalse("Trident Drowned (continuous isUsingItem()==true) MUST NOT trigger continuous pre-fire shieldless dodge freeze!",
                baritone.process.CombatProcess.shouldPreAimShieldlessDodge(false, 80));
        assertFalse("Skeleton early bow draw (< 13t) MUST NOT freeze shieldless retreat!",
                baritone.process.CombatProcess.shouldPreAimShieldlessDodge(true, 10));
        assertTrue("Skeleton late bow draw (>= 13t) MUST trigger shot-window shieldless dodge!",
                baritone.process.CombatProcess.shouldPreAimShieldlessDodge(true, 14));
        assertFalse("Trident Drowned beyond 9.5m (trident flight > 6t) MUST NOT pre-pin retreat shield — sprint away & block airborne trident!",
                baritone.process.CombatProcess.shouldPreAimRetreatShield(false, true, 120, 6, 14.0, 0));
        assertTrue("Point-blank Trident Drowned (<= 9.5m, unpinned) MAY pre-raise retreat shield!",
                baritone.process.CombatProcess.shouldPreAimRetreatShield(false, true, 120, 6, 8.0, 5));
        assertFalse("Even point-blank Trident Drowned MUST release pre-aim shield once pinned >= 18t!",
                baritone.process.CombatProcess.shouldPreAimRetreatShield(false, true, 120, 6, 8.0, 18));

        // 137C. Ranged retreat continuity across cliff-lip LOS flickers + underground-only cover hold:
        assertTrue("Trident Drowned 10m horiz & 19m below (21.5m 3D) during momentary LOS flicker MUST stay active while retreating in memory!",
                baritone.process.CombatProcess.isActiveRangedDefenseThreat(true, false, true, false, false, true, true, 21.5, 10.0));
        assertFalse("Once escaped >= 26m horizontally out of danger, occluded ranged threat MUST cleanly disengage!",
                baritone.process.CombatProcess.isActiveRangedDefenseThreat(true, false, true, false, false, true, true, 27.0, 26.5));
        var occludedDrownedSnap = new baritone.process.combat.TargetSnapshot(
                77, new net.minecraft.world.phys.Vec3(-264, 56, 72), new net.minecraft.world.phys.Vec3(-264, 57, 72),
                net.minecraft.world.phys.Vec3.ZERO, 21.5, 1.95, 20f, 20f,
                false, 0f, false, false, true, false, true,
                java.util.EnumSet.of(baritone.process.combat.ThreatTrait.RANGED)
        );
        assertFalse("On open sky surface, momentary LOS flicker MUST NOT freeze on cliff edge in hold-cover!",
                baritone.process.CombatProcess.shouldHoldCoverDuringRetreat(false, false, false, List.of(occludedDrownedSnap), 12.0));
        assertTrue("Underground behind solid cave stone (>= 12m, zero LOS, no projectile) MUST still hold cover!",
                baritone.process.CombatProcess.shouldHoldCoverDuringRetreat(true, false, false, List.of(occludedDrownedSnap), 12.0));

        // 137D. HumanVision 5-second object permanence so turning 180 deg to run away NEVER causes instant amnesia:
        var hv = new baritone.behavior.human.HumanVision();
        assertFalse("Unseen mob MUST NOT be remembered!", hv.wasRecentlyObserved(555L, 100L, 2, 100L));
        hv.observeAndCheckReacted(555L, 100L, 2);
        assertFalse("Mob seen for < reactionDelay MUST NOT trigger object permanence yet!",
                hv.wasRecentlyObserved(555L, 101L, 2, 100L));
        assertTrue("After reactionDelay ticks, mob is visually reacted to!",
                hv.observeAndCheckReacted(555L, 102L, 2));
        assertTrue("Turning 180 deg away (no longer in FOV) MUST remember spotted mob for up to 100t (5s)!",
                hv.wasRecentlyObserved(555L, 180L, 2, 100L));
        assertFalse("After > 100t unseen, object permanence MUST cleanly expire!",
                hv.wasRecentlyObserved(555L, 205L, 2, 100L));
        hv.markObserved(666L, 300L);
        assertTrue("Attacker that damaged player from behind MUST immediately enter 5s object permanence!",
                hv.wasRecentlyObserved(666L, 350L, 2, 100L));

        // 138A. Never staircase down into an open ocean/river (exact h3 09:50 (722,62,-1333) 3.5-min ocean freeze!):
        assertTrue("Floating in open ocean at Y=62 trying to descend to Y=16 MUST swim to dry land first!",
                baritone.process.DiamondLoopProcess.isWaterDescentBlocked(true, true, true, true, 62, 16));
        assertTrue("Standing on surface water block at Y=63 trying to descend to Y=16 MUST swim to dry land first!",
                baritone.process.DiamondLoopProcess.isWaterDescentBlocked(false, false, true, true, 63, 16));
        assertFalse("Standing on dry Desert sand at Y=68 MUST staircase down immediately!",
                baritone.process.DiamondLoopProcess.isWaterDescentBlocked(false, false, false, true, 68, 16));
        assertFalse("Already underground at Y=30 in a cave MUST NOT trigger surface ocean swim!",
                baritone.process.DiamondLoopProcess.isWaterDescentBlocked(false, false, true, false, 30, 16));

        // 138B. SafetyRetreatProcess threat-scan hysteresis prevents 16.0m boundary 1-tick oscillation:
        assertEquals(16.0, baritone.process.human.SafetyRetreatProcess.computeThreatScanRadius(false), 1e-6);
        assertEquals(20.0, baritone.process.human.SafetyRetreatProcess.computeThreatScanRadius(true), 1e-6);

        // 139A. Never counter-attack/charge a ranged Skeleton at 3.6m during TACTICAL_RETREAT (exact h3 34:02-34:04 death!):
        var caveSkelAt36 = new baritone.process.combat.TargetSnapshot(
                88, new net.minecraft.world.phys.Vec3(173, 18, 740), new net.minecraft.world.phys.Vec3(173, 19, 740),
                net.minecraft.world.phys.Vec3.ZERO, 3.6, 1.99, 20f, 20f,
                true, 0f, false, false, true, true, true,
                java.util.EnumSet.of(baritone.process.combat.ThreatTrait.RANGED, baritone.process.combat.ThreatTrait.UNDEAD)
        );
        assertFalse("Skeleton arrow hit at 3.6m MUST NOT count as close melee contact!",
                baritone.process.CombatProcess.hasCloseMeleeThreatWithin(List.of(caveSkelAt36), 3.0));
        assertFalse("Ranged Skeleton at 3.6m MUST NOT trigger cornered melee GoalNear charge while retreating!",
                baritone.process.CombatProcess.isEligibleForRetreatCornerCounterAttack(caveSkelAt36, false, false));
        var caveZombieAt20 = new baritone.process.combat.TargetSnapshot(
                89, new net.minecraft.world.phys.Vec3(173, 18, 740), new net.minecraft.world.phys.Vec3(173, 19, 740),
                net.minecraft.world.phys.Vec3.ZERO, 2.0, 1.95, 20f, 20f,
                true, 0f, false, false, true, true, false,
                java.util.EnumSet.of(baritone.process.combat.ThreatTrait.UNDEAD)
        );
        assertTrue("Zombie biting at 2.0m MUST still count as close melee contact and allow counter-attack!",
                baritone.process.CombatProcess.hasCloseMeleeThreatWithin(List.of(caveZombieAt20), 3.0));
        assertTrue("Zombie at 2.0m MUST remain eligible for cornered melee counter-attack!",
                baritone.process.CombatProcess.isEligibleForRetreatCornerCounterAttack(caveZombieAt20, false, true));

        // 139B. Underground retreat caps maxFallHeightNoWater=1 so GoalRunAway climbs BACK UP our safe staircase
        //       instead of jumping 6-9 blocks down into a dark monster cave (exact h3 33:40 Y=23->Y=14 drop!):
        assertEquals(1, baritone.process.CombatProcess.computeRetreatMaxFallHeight(true, 3));
        assertEquals(3, baritone.process.CombatProcess.computeRetreatMaxFallHeight(false, 3));

        // 140A. While holding a healthy Wooden Pickaxe underground with 0 cobble & 0 sticks, mine required cobble FIRST
        //       instead of abandoning GATHER_STONE for WAIT_FOR_DAWN with 0 cobble (exact h3 09:50 failure!):
        List<ItemStack> woodPickNoSticksNoCobble = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        woodPickNoSticksNoCobble.set(0, new ItemStack(Items.WOODEN_PICKAXE, 1));
        woodPickNoSticksNoCobble.set(1, new ItemStack(Items.CRAFTING_TABLE, 1));
        var dMineCobbleFirst = DiamondLoopPlanner.decide(
                SurvivalInventorySnapshot.from(woodPickNoSticksNoCobble, ItemStack.EMPTY, Collections.emptyMap()),
                new DiamondLoopPlanner.WorldContext(52, false, false, false, Collections.emptySet(), true, false, 9, true),
                cfgHard2Pick
        );
        assertEquals("With a healthy Wooden Pickaxe underground at Y=52 and 0 cobble, MUST mine stone FIRST before waiting for dawn!",
                DiamondLoopPlanner.ActionType.GATHER_STONE, dMineCobbleFirst.action());

        // 140B. Preserve 8 full points of combat sprint reserve (food <= 14) on barren surface with 0 food
        //       so Desert roam never drops to food=6 sprint-cutoff against Camel Husk + Parched!
        assertTrue("Surface roam at food=14 with 0 carried food MUST conserve sprint hunger!",
                baritone.process.DiamondLoopProcess.shouldConserveSurfaceHunger(true, 14, 0, 0));
        assertFalse("Full food=18 with 0 carried food still sprints briskly!",
                baritone.process.DiamondLoopProcess.shouldConserveSurfaceHunger(true, 18, 0, 0));

        // 141A. Never climb 120 vertical blocks from Y=-56 into midnight/no-sprint surface when finishing final
        //       Diamond Armor piece or on Hard Mode night/low food (exact h4 29:50 3/4 Diamond f=6 midnight climb!):
        assertTrue("With 3/4 Diamond Armor (1 piece left), Diamond Pick+Sword, food=6 at Y=-56, MUST finish final piece instead of climbing 120 blocks!",
                DiamondLoopPlanner.shouldSuppressLateDeepFoodClimb(true, false, -56, -56, false, 6, true, true, 1, 10, 194));
        assertTrue("On Hard Mode night at Y=-56 with food=10 (not starving), MUST wait for dawn instead of climbing into midnight Skeletons!",
                DiamondLoopPlanner.shouldSuppressLateDeepFoodClimb(true, false, -56, -56, true, 10, true, true, 3, 10, 80));
        assertFalse("During daytime with 3 pieces missing and healthy food=12 (ample climb margin), food climb IS allowed!",
                DiamondLoopPlanner.shouldSuppressLateDeepFoodClimb(true, false, -56, -56, false, 12, true, true, 3, 10, 80));

        // 141B. Multi-Skeleton shield-pin escalation & low-HP Spider chase guard (exact h4 38:50-40:18 190->0 shield shatter!):
        assertEquals("Staggered 2-Skeleton crossfire MUST immediately tighten pre-aim draw to 14t!",
                14, baritone.process.human.SafetyRetreatProcess.computeRetreatShieldMinDrawTicks(0, 2, 200));
        assertEquals("Pinned >= 45t within 6 blocks MUST disable pre-aim shield (MAX_VALUE) so GoalRunAway escapes!",
                Integer.MAX_VALUE, baritone.process.human.SafetyRetreatProcess.computeRetreatShieldMinDrawTicks(45, 1, 200));
        assertEquals("Critical Shield durability <= 40 MUST disable pre-aim shield (MAX_VALUE) before shattering to 0!",
                Integer.MAX_VALUE, baritone.process.human.SafetyRetreatProcess.computeRetreatShieldMinDrawTicks(5, 1, 35));
        assertFalse("MAX_VALUE minDrawTicks MUST return false in shouldPreAimRetreatShield!",
                baritone.process.CombatProcess.shouldPreAimRetreatShield(true, false, 19, Integer.MAX_VALUE, 10.0, 45));
        assertFalse("At 4.1 HP under active Skeleton crossfire, MUST NOT chase Spider 5.0m away via GoalNear!",
                baritone.process.CombatProcess.shouldCounterAttackFastChaserDuringRetreat(true, 5.0, true, 4.1f, true));
        assertTrue("At 4.1 HP under Skeleton crossfire, Spider already inside 2.6m swing reach IS still knocked back!",
                baritone.process.CombatProcess.shouldCounterAttackFastChaserDuringRetreat(true, 2.6, true, 4.1f, true));

        // 142. Never sky-bridge over >= 5-block cavern/Lush-Cave chasms & recognize CAVE_VINES as climbable
        //      (exact h4 13:59 -7 HP & 14:21 38-block chasm "fell while climbing" death!):
        InMemoryTestWorld chasmWorld = new InMemoryTestWorld();
        // 10-block sheer chasm at (10, 15, 10): solid floor way down at Y=5
        chasmWorld.set(10, 5, 10, Blocks.STONE.defaultBlockState());
        // Shallow 2-block gap at (12, 15, 10): solid floor at Y=13
        chasmWorld.set(12, 13, 10, Blocks.STONE.defaultBlockState());
        // Pillar placement at (14, 15, 10): solid floor directly below at Y=14
        chasmWorld.set(14, 14, 10, Blocks.STONE.defaultBlockState());
        NaturalTerrainCalculationContext chasmCc = new NaturalTerrainCalculationContext(
                chasmWorld.toBsi(), null, true, Collections.emptySet());
        assertEquals("Sky-bridging over a >= 5-block deep cavern chasm MUST be forbidden (COST_INF)!",
                baritone.api.pathing.movement.ActionCosts.COST_INF,
                chasmCc.costOfPlacingAt(10, 15, 10, Blocks.AIR.defaultBlockState()), 0.0);
        assertTrue("Bridging across a shallow 2-block gap MUST still remain finite!",
                chasmCc.costOfPlacingAt(12, 15, 10, Blocks.AIR.defaultBlockState())
                        < baritone.api.pathing.movement.ActionCosts.COST_INF);
        assertTrue("MovementPillar placing on top of solid floor MUST still remain finite!",
                chasmCc.costOfPlacingAt(14, 15, 10, Blocks.AIR.defaultBlockState())
                        < baritone.api.pathing.movement.ActionCosts.COST_INF);
        assertTrue("CAVE_VINES and CAVE_VINES_PLANT MUST be recognized as climbable!",
                baritone.pathing.movement.MovementHelper.isClimbable(Blocks.CAVE_VINES)
                        && baritone.pathing.movement.MovementHelper.isClimbable(Blocks.CAVE_VINES_PLANT));

        // 143. Eliminate tunnel-mouth MINE_IRON <-> RETURN_TO_SURFACE yo-yo at night / woodSearchExhausted
        //      (exact h3 51:10-56:25 5-minute starvation loop at (87,70,-488) with 0 armor, shield, 12p wood, 7 torches!):
        List<ItemStack> nightTunnelMouthInv = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        nightTunnelMouthInv.set(0, new ItemStack(Items.IRON_PICKAXE, 1));
        nightTunnelMouthInv.set(1, new ItemStack(Items.STONE_PICKAXE, 1));
        nightTunnelMouthInv.set(2, new ItemStack(Items.STONE_SWORD, 1));
        nightTunnelMouthInv.set(3, new ItemStack(Items.CRAFTING_TABLE, 1));
        nightTunnelMouthInv.set(4, new ItemStack(Items.FURNACE, 2));
        nightTunnelMouthInv.set(5, new ItemStack(Items.OAK_PLANKS, 12));
        nightTunnelMouthInv.set(6, new ItemStack(Items.TORCH, 7));
        var nightMouthSnap = SurvivalInventorySnapshot.from(
                nightTunnelMouthInv, new ItemStack(Items.SHIELD, 1), Collections.emptyMap());
        var dMouthOnSurface = DiamondLoopPlanner.decide(
                nightMouthSnap,
                new DiamondLoopPlanner.WorldContext(71, true, false, false, Collections.emptySet(), true, false, 4, true),
                cfgHard2Pick);
        var dMouthUnderTunnel = DiamondLoopPlanner.decide(
                nightMouthSnap,
                new DiamondLoopPlanner.WorldContext(70, false, false, false, Collections.emptySet(), true, false, 4, true),
                cfgHard2Pick);
        assertEquals("At night with 0 armor on surface, MUST descend into MINE_IRON!",
                DiamondLoopPlanner.ActionType.MINE_IRON, dMouthOnSurface.action());
        assertEquals("2 blocks inside the tunnel at night with 0 armor & 7 torches MUST stay MINE_IRON (NEVER yo-yo RETURN_TO_SURFACE!)",
                DiamondLoopPlanner.ActionType.MINE_IRON, dMouthUnderTunnel.action());
        //      And with woodSearchExhausted=true during daytime, MUST NOT bounce back to surface for wood/torches!
        var dExhaustedUnderTunnel = DiamondLoopPlanner.decide(
                nightMouthSnap,
                new DiamondLoopPlanner.WorldContext(70, false, true, true, Collections.emptySet(), false, false, 10, true),
                cfgHard2Pick);
        assertEquals("With woodSearchExhausted=true & 7 torches, MUST continue MINE_IRON instead of yo-yoing to surface!",
                DiamondLoopPlanner.ActionType.MINE_IRON, dExhaustedUnderTunnel.action());

        // 144. Abandon & blacklist mob-guarded surface trees/crops/animals on threat preemption & keep
        //      Desert sprint conservation active when carrying < 8 food nutrition (exact h3 14:40-16:14 fix!):
        assertTrue("Unarmored player fleeing a mob-guarded tree MUST abandon & blacklist that tree!",
                baritone.process.DiamondLoopProcess.shouldAbandonSurfaceTargetOnThreat(0, 9.5f, 8));
        assertTrue("Hurt player (14 HP) even in Diamond armor MUST abandon mob-guarded surface target!",
                baritone.process.DiamondLoopProcess.shouldAbandonSurfaceTargetOnThreat(18, 14.0f, 18));
        assertFalse("Full-HP full-Iron/Diamond player at high food may finish chopping tree after killing a stray mob!",
                baritone.process.DiamondLoopProcess.shouldAbandonSurfaceTargetOnThreat(15, 20.0f, 18));
        assertTrue("Carrying only a 2-nutrition stray berry/apple (< 8) at food=12 MUST keep conserving sprint hunger!",
                baritone.process.DiamondLoopProcess.shouldConserveSurfaceHunger(true, 12, 2, 0));
        assertFalse("Carrying >= 8 nutrition (full steak/bread) restores normal sprinting!",
                baritone.process.DiamondLoopProcess.shouldConserveSurfaceHunger(true, 12, 8, 0));

        // 145A. Point-blank Zombie at 1.5m MUST receive full-strength charged melee swing instead of turning
        //       our back to shield a secondary Skeleton permanently (exact h3 42:27-42:30 cave death!):
        var pbZombie = new baritone.process.combat.TargetSnapshot(
                951, new Vec3(341, -53, -459), new Vec3(341, -52, -459), Vec3.ZERO, 1.5, 1.95, 20f, 20f,
                true, 0f, false, false, true, true, false,
                java.util.EnumSet.of(baritone.process.combat.ThreatTrait.UNDEAD));
        var backSkel = new baritone.process.combat.TargetSnapshot(
                952, new Vec3(349, -52, -460), new Vec3(349, -51, -460), Vec3.ZERO, 8.0, 1.99, 20f, 20f,
                true, 0f, false, false, true, true, true,
                java.util.EnumSet.of(baritone.process.combat.ThreatTrait.RANGED, baritone.process.combat.ThreatTrait.UNDEAD));
        assertNull("With Zombie at 1.5m and Diamond Sword 100% charged (even at low HP=11.2), MUST land the swing instead of turning back to Skeleton!",
                baritone.process.CombatProcess.findSecondaryShieldThreat(
                        List.of(pbZombie, backSkel), pbZombie, 1.0f, 11.2f, 11.5f));
        assertNotNull("Between swings (cooldown=0.4) against Zombie at 1.5m, MUST still shield the aiming Skeleton!",
                baritone.process.CombatProcess.findSecondaryShieldThreat(
                        List.of(pbZombie, backSkel), pbZombie, 0.4f, 11.2f, 11.5f));

        // 145B. Sprint-starved (food=5) player MUST pull back into tunnel cover instead of slow-walking
        //       across a cave toward a Skeleton at 8.0m while flanked by a Zombie!
        assertTrue("Sprint-starved (food=5) with Skeleton (8m) + Zombie MUST tactically retreat to cover!",
                baritone.process.combat.CombatTactics.shouldAvoidUnsafeMeleeCharge(
                        true, backSkel, List.of(backSkel, pbZombie), true, 12, 3.0, false, 5));
        assertFalse("With healthy food=16, 12 armor & Shield, charging Skeleton is still allowed!",
                baritone.process.combat.CombatTactics.shouldAvoidUnsafeMeleeCharge(
                        true, backSkel, List.of(backSkel, pbZombie), true, 12, 3.0, false, 16));

        // 146A. Pitch-dark underground (0 torches, 0 coal) with only 2 logs + 3 planks MUST smelt emergency
        //       charcoal for 4+ torches instead of mining blind for 8 minutes at Y=16 (exact h3 11:20 fix!):
        List<ItemStack> pitchDarkY55Inv = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        pitchDarkY55Inv.set(0, new ItemStack(Items.STONE_PICKAXE, 1));
        pitchDarkY55Inv.set(1, new ItemStack(Items.STONE_SWORD, 1));
        pitchDarkY55Inv.set(2, new ItemStack(Items.CRAFTING_TABLE, 1));
        pitchDarkY55Inv.set(3, new ItemStack(Items.FURNACE, 2));
        pitchDarkY55Inv.set(4, new ItemStack(Items.OAK_LOG, 2));
        pitchDarkY55Inv.set(5, new ItemStack(Items.OAK_PLANKS, 3));
        var dPitchDarkCharcoal = DiamondLoopPlanner.decide(
                SurvivalInventorySnapshot.from(pitchDarkY55Inv, ItemStack.EMPTY, Collections.emptyMap()),
                new DiamondLoopPlanner.WorldContext(55, false, false, false, Collections.emptySet(), true, false, 12, true),
                cfgHard2Pick);
        assertEquals("Underground with 0 torches, 0 coal, 2 logs + 3 planks MUST smelt emergency charcoal instead of mining blind!",
                DiamondLoopPlanner.ActionType.SMELT, dPitchDarkCharcoal.action());
        assertEquals(Items.CHARCOAL, dPitchDarkCharcoal.item());

        // 146B. Barren-desert GATHER_WOOD <-> GATHER_FOOD 120-block ping-pong guard (exact h3 23:00-29:50 & 45:30-50:00!):
        assertFalse("Already carrying 49p wood (>= 32p) MUST NOT reset wood exhaustion after 120m walk!",
                baritone.process.DiamondLoopProcess.shouldResetSurfaceWoodExhaustion(
                        true, new BlockPos(-176, 64, 9), new BlockPos(30, 67, 76), 49, 1));
        assertTrue("Genuinely low on wood (12p < 32p) after walking >= 120m DOES reset wood exhaustion!",
                baritone.process.DiamondLoopProcess.shouldResetSurfaceWoodExhaustion(
                        true, new BlockPos(-176, 64, 9), new BlockPos(30, 67, 76), 12, 1));
        assertFalse("Already carrying 14 nutrition food (>= 12) MUST NOT reset food exhaustion after 120m walk!",
                baritone.process.DiamondLoopProcess.shouldResetSurfaceFoodExhaustion(
                        true, new BlockPos(100, 64, 100), new BlockPos(260, 64, 100), 10, 14, 0, 1));
        assertFalse("After 2 barren-desert food timeouts at healthy food=9, MUST NOT keep ping-ponging!",
                baritone.process.DiamondLoopProcess.shouldResetSurfaceFoodExhaustion(
                        true, new BlockPos(100, 64, 100), new BlockPos(260, 64, 100), 9, 0, 0, 2));

        // 146C. Once descending below Y=14 (e.g. Y=10) with 2 healthy Iron Pickaxes (360 total dur >= 260),
        //       NEVER turn around and climb back up to Y=16 for 8 minutes of extra iron (exact h3 61:50 fix!):
        ItemStack ironPick180 = new ItemStack(Items.IRON_PICKAXE, 1);
        ironPick180.setDamageValue(70); // 180 remaining
        ItemStack ironPick180b = new ItemStack(Items.IRON_PICKAXE, 1);
        ironPick180b.setDamageValue(70); // 180 remaining -> total 360 (< 390, >= 260)
        List<ItemStack> y10DescentInv = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        y10DescentInv.set(0, ironPick180);
        y10DescentInv.set(1, ironPick180b);
        y10DescentInv.set(2, new ItemStack(Items.STONE_PICKAXE, 1));
        y10DescentInv.set(3, new ItemStack(Items.STONE_SWORD, 1));
        y10DescentInv.set(4, new ItemStack(Items.CRAFTING_TABLE, 1));
        y10DescentInv.set(5, new ItemStack(Items.FURNACE, 2));
        y10DescentInv.set(6, new ItemStack(Items.OAK_PLANKS, 48));
        y10DescentInv.set(7, new ItemStack(Items.TORCH, 22));
        y10DescentInv.set(8, new ItemStack(Items.COOKED_BEEF, 6));
        Map<net.minecraft.world.entity.EquipmentSlot, ItemStack> iron2Armor =
                new java.util.EnumMap<>(net.minecraft.world.entity.EquipmentSlot.class);
        iron2Armor.put(net.minecraft.world.entity.EquipmentSlot.CHEST, new ItemStack(Items.IRON_CHESTPLATE, 1));
        iron2Armor.put(net.minecraft.world.entity.EquipmentSlot.FEET, new ItemStack(Items.IRON_BOOTS, 1));
        var dKeepDescendingY10 = DiamondLoopPlanner.decide(
                SurvivalInventorySnapshot.from(y10DescentInv, new ItemStack(Items.SHIELD, 1), iron2Armor),
                new DiamondLoopPlanner.WorldContext(10, false, false, false, Collections.emptySet(), false, false, 20, true),
                cfgHard2Pick);
        assertEquals("At Y=10 with 2 Iron Pickaxes (360 dur >= 260) + 2 iron armor + Shield, MUST keep DESCEND_TO_DIAMOND!",
                DiamondLoopPlanner.ActionType.DESCEND_TO_DIAMOND, dKeepDescendingY10.action());

        // 147. Deep Y=-56 last-Iron-Pickaxe conservation activation (exact h5 40:55 18-minute climb fix!):
        //      conserveIronToolsOnStone MUST be active at Y=-56 during MINE_DIAMONDS when down to our
        //      last Iron/Diamond Pickaxe (<= 35 dur, including preserved 14..24 dur!) so ToolSet actually
        //      uses the crafted Stone Pickaxe on plain deepslate instead of shattering our last Iron Pickaxe!
        ItemStack ironLast30 = new ItemStack(Items.IRON_PICKAXE, 1);
        ironLast30.setDamageValue(ironLast30.getMaxDamage() - 30);
        List<ItemStack> deepLastIron30Inv = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        deepLastIron30Inv.set(0, ironLast30);
        deepLastIron30Inv.set(1, new ItemStack(Items.STONE_PICKAXE, 1));
        var snapLastIron30 = SurvivalInventorySnapshot.from(deepLastIron30Inv, ItemStack.EMPTY, Collections.emptyMap());
        assertTrue("At Y=-56 during MINE_DIAMONDS with last Iron Pickaxe at 30 dur, MUST enable conserveIronToolsOnStone!",
                baritone.process.DiamondLoopProcess.shouldConserveIronToolsOnStone(
                        DiamondLoopPlanner.ActionType.MINE_DIAMONDS, -56, snapLastIron30));

        ItemStack ironLast18 = new ItemStack(Items.IRON_PICKAXE, 1);
        ironLast18.setDamageValue(ironLast18.getMaxDamage() - 18);
        List<ItemStack> deepLastIron18Inv = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        deepLastIron18Inv.set(0, ironLast18);
        deepLastIron18Inv.set(1, new ItemStack(Items.STONE_PICKAXE, 1));
        var snapLastIron18 = SurvivalInventorySnapshot.from(deepLastIron18Inv, ItemStack.EMPTY, Collections.emptyMap());
        assertTrue("At Y=-56 during MINE_DIAMONDS with preserved Iron Pickaxe at 18 dur (14..24), MUST keep conserveIronToolsOnStone active!",
                baritone.process.DiamondLoopProcess.shouldConserveIronToolsOnStone(
                        DiamondLoopPlanner.ActionType.MINE_DIAMONDS, -56, snapLastIron18));

        List<ItemStack> deepHealthyIron200Inv = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        deepHealthyIron200Inv.set(0, new ItemStack(Items.IRON_PICKAXE, 1));
        deepHealthyIron200Inv.set(1, new ItemStack(Items.STONE_PICKAXE, 1));
        var snapHealthyIron250 = SurvivalInventorySnapshot.from(deepHealthyIron200Inv, ItemStack.EMPTY, Collections.emptyMap());
        assertFalse("At Y=-56 during MINE_DIAMONDS with fresh Iron Pickaxe (250 dur > 35), MUST NOT slow down deepslate mining!",
                baritone.process.DiamondLoopProcess.shouldConserveIronToolsOnStone(
                        DiamondLoopPlanner.ActionType.MINE_DIAMONDS, -56, snapHealthyIron250));

        // 148A. Shallow underground night shelter when unarmored with ONLY 1 Stone Pickaxe and < 2 sticks:
        //       preserve enough durability (max(45, (68 - Y) * 2)) to climb back out at dawn in 20 seconds
        //       instead of shattering the only Stone Pickaxe at Y=17 (exact h3 09:50->31:48 fix!):
        ItemStack wornStone60 = new ItemStack(Items.STONE_PICKAXE, 1);
        wornStone60.setDamageValue(wornStone60.getMaxDamage() - 60); // 60 dur left
        List<ItemStack> singleStonePickDarkNight = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        singleStonePickDarkNight.set(0, wornStone60);
        singleStonePickDarkNight.set(1, new ItemStack(Items.STONE_SWORD, 1));
        singleStonePickDarkNight.set(2, new ItemStack(Items.CRAFTING_TABLE, 1));
        singleStonePickDarkNight.set(3, new ItemStack(Items.FURNACE, 2));
        singleStonePickDarkNight.set(4, new ItemStack(Items.OAK_PLANKS, 1));
        var snapSingleStoneDark = SurvivalInventorySnapshot.from(singleStonePickDarkNight, ItemStack.EMPTY, Collections.emptyMap());
        var dDuckUnderAtDusk = DiamondLoopPlanner.decide(
                snapSingleStoneDark,
                new DiamondLoopPlanner.WorldContext(70, true, false, false, Collections.emptySet(), true, false, 13, true),
                cfgHard2Pick);
        assertEquals("On surface at dusk (Y=70) with 1 Stone Pickaxe and 0 torches, MUST first duck underground via MINE_IRON!",
                DiamondLoopPlanner.ActionType.MINE_IRON, dDuckUnderAtDusk.action());
        var dHoldAtClimbReserve = DiamondLoopPlanner.decide(
                snapSingleStoneDark,
                new DiamondLoopPlanner.WorldContext(36, false, false, false, Collections.emptySet(), true, false, 13, true),
                cfgHard2Pick);
        assertEquals("At Y=36 with 60 dur left (<= 64 climb-out reserve) and < 2 sticks, MUST WAIT_FOR_DAWN instead of shattering Stone Pick down to Y=16!",
                DiamondLoopPlanner.ActionType.WAIT_FOR_DAWN, dHoldAtClimbReserve.action());

        // 148B. Emergency surface night foxhole shelter when caught unarmored & shieldless during
        //       monster-spawn night (clock 12300..23300) roaming for wood/food (exact h3 29:50->31:48 fix!):
        assertTrue("Clock 14000 (pitch-black midnight) MUST trigger monster-spawn night!",
                baritone.process.DiamondLoopProcess.isMonsterSpawnNight(false, 14000L));
        assertFalse("Clock 6000 (midday) MUST NOT trigger monster-spawn night!",
                baritone.process.DiamondLoopProcess.isMonsterSpawnNight(false, 6000L));
        assertTrue("Unarmored shieldless player roaming for wood at midnight with no locked target MUST use emergency night foxhole!",
                baritone.process.DiamondLoopProcess.shouldUseEmergencySurfaceNightFoxhole(
                        true, false, 0, false, DiamondLoopPlanner.ActionType.GATHER_WOOD, false));
        assertFalse("Armored player (6+ armor) or Shield carrier MUST NOT foxhole!",
                baritone.process.DiamondLoopProcess.shouldUseEmergencySurfaceNightFoxhole(
                        true, false, 6, false, DiamondLoopPlanner.ActionType.GATHER_WOOD, false));
        assertFalse("Daytime wood roaming MUST NOT foxhole!",
                baritone.process.DiamondLoopProcess.shouldUseEmergencySurfaceNightFoxhole(
                        false, false, 0, false, DiamondLoopPlanner.ActionType.GATHER_WOOD, false));

        // 149A. Edge-clipped sand/gravel suffocation detection across Minecraft's full eye AABB
        //       (exact h3 05:28 -15 HP suffocation bug where center column (350,61,-920) was AIR
        //       while falling sand at (351,61,-920) overlapped eyePos x=350.85 +/- 0.35!):
        InMemoryTestWorld suffWorld = new InMemoryTestWorld();
        suffWorld.set(351, 61, -920, Blocks.SAND.defaultBlockState());
        BlockPos foundEdgeSand = baritone.process.human.SafetyRetreatProcess.findSuffocatingBlock(
                new Vec3(350.85, 61.62, -919.5),
                new BlockPos(350, 61, -920),
                new BlockPos(350, 60, -920),
                suffWorld.toBsi()
        );
        assertEquals("Edge-clipped falling SAND at (351,61,-920) overlapping eye AABB MUST be detected on tick 1!",
                new BlockPos(351, 61, -920), foundEdgeSand);

        // 149B. Never pull a sheltered player out of their safe enclosed night foxhole for surface mobs
        //       outside LOS or > 3.5m away (exact h3 34:10 death fix!):
        assertTrue("Surface Creeper/Skeleton 10m away with no LOS MUST be ignored while sheltered in night foxhole!",
                baritone.process.human.SafetyRetreatProcess.shouldIgnoreThreatWhileShelteredInFoxhole(true, false, 10.0));
        assertTrue("Mob 6m away even if visible overhead MUST NOT pull player out of safe foxhole!",
                baritone.process.human.SafetyRetreatProcess.shouldIgnoreThreatWhileShelteredInFoxhole(true, true, 6.0));
        assertFalse("Mob that literally drops inside the foxhole (<= 3.5m with LOS) MUST still trigger defense!",
                baritone.process.human.SafetyRetreatProcess.shouldIgnoreThreatWhileShelteredInFoxhole(true, true, 2.0));

        // 150. Hard-mode pitch-dark underground night shelter (exact h3 10:00->12:50 cave Zombie ambush fix!):
        //      Even with 2 loose planks (canSupplySticks=true) and a fresh Stone Pickaxe, descending to Y=16
        //      in pitch darkness (0 torches, 0 coal, 0 burnable logs) on Hard Mode MUST hold WAIT_FOR_DAWN at Y<=58!
        List<ItemStack> hardPitchDarkPlanksInv = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        hardPitchDarkPlanksInv.set(0, new ItemStack(Items.STONE_PICKAXE, 1));
        hardPitchDarkPlanksInv.set(1, new ItemStack(Items.STONE_SWORD, 1));
        hardPitchDarkPlanksInv.set(2, new ItemStack(Items.CRAFTING_TABLE, 1));
        hardPitchDarkPlanksInv.set(3, new ItemStack(Items.FURNACE, 2));
        hardPitchDarkPlanksInv.set(4, new ItemStack(Items.OAK_PLANKS, 2));
        var dHardPitchDarkShelter = DiamondLoopPlanner.decide(
                SurvivalInventorySnapshot.from(hardPitchDarkPlanksInv, ItemStack.EMPTY, Collections.emptyMap()),
                new DiamondLoopPlanner.WorldContext(56, false, false, false, Collections.emptySet(), true, false, 12, true),
                cfgHard2Pick);
        assertEquals("On Hard Mode underground at Y=56 with 0 torches, 0 coal, 0 logs (even with 2 loose planks!), MUST hold WAIT_FOR_DAWN!",
                DiamondLoopPlanner.ActionType.WAIT_FOR_DAWN, dHardPitchDarkShelter.action());
        //      With >= 4 torches in hand, MUST still mine iron productively all night!
        hardPitchDarkPlanksInv.set(5, new ItemStack(Items.TORCH, 4));
        var dHardLitMineIron = DiamondLoopPlanner.decide(
                SurvivalInventorySnapshot.from(hardPitchDarkPlanksInv, ItemStack.EMPTY, Collections.emptyMap()),
                new DiamondLoopPlanner.WorldContext(56, false, false, false, Collections.emptySet(), true, false, 12, true),
                cfgHard2Pick);
        assertEquals("On Hard Mode underground at Y=56 WITH 4 torches, MUST continue MINE_IRON productively!",
                DiamondLoopPlanner.ActionType.MINE_IRON, dHardLitMineIron.action());

        // 151A. Hard-mode midnight food-climb block when < 2 armor pieces OR sprint-starved (food <= 6)
        //       (exact h3 52:10 midnight surface exit at hp=8.7, f=5, arm=6 into Camel Husk death!):
        List<ItemStack> hardMidnightLowFoodY45 = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        hardMidnightLowFoodY45.set(0, new ItemStack(Items.IRON_PICKAXE, 1));
        hardMidnightLowFoodY45.set(1, new ItemStack(Items.STONE_PICKAXE, 1));
        hardMidnightLowFoodY45.set(2, new ItemStack(Items.STONE_SWORD, 1));
        hardMidnightLowFoodY45.set(3, new ItemStack(Items.CRAFTING_TABLE, 1));
        hardMidnightLowFoodY45.set(4, new ItemStack(Items.FURNACE, 2));
        hardMidnightLowFoodY45.set(5, new ItemStack(Items.OAK_PLANKS, 96));
        hardMidnightLowFoodY45.set(6, new ItemStack(Items.TORCH, 20));
        Map<net.minecraft.world.entity.EquipmentSlot, ItemStack> oneIronChest =
                new java.util.EnumMap<>(net.minecraft.world.entity.EquipmentSlot.class);
        oneIronChest.put(net.minecraft.world.entity.EquipmentSlot.CHEST, new ItemStack(Items.IRON_CHESTPLATE, 1));
        var dNoHardMidnightFoodClimb = DiamondLoopPlanner.decide(
                SurvivalInventorySnapshot.from(hardMidnightLowFoodY45, new ItemStack(Items.SHIELD, 1), oneIronChest),
                new DiamondLoopPlanner.WorldContext(45, false, false, false, Collections.emptySet(), true, false, 5, true),
                cfgHard2Pick);
        assertEquals("On Hard Mode midnight at Y=45 with only 1 armor piece & food=5 (zero sprint!), MUST stay underground mining iron until dawn!",
                DiamondLoopPlanner.ActionType.MINE_IRON, dNoHardMidnightFoodClimb.action());

        // 151B. Shield-block charging Spear Husk / Camel Husk during tactical retreat when sprint-starved
        //       or mounted (never turn our back with an unused 336/336 Shield in offhand — exact h3 52:13 fix!):
        var chargingSpearHusk = new baritone.process.combat.TargetSnapshot(
                961, new Vec3(-102, 64.6, -290), new Vec3(-102, 65.5, -290), Vec3.ZERO, 4.8, 1.95, 20f, 20f,
                true, 0f, false, false, true, true, false,
                java.util.EnumSet.of(baritone.process.combat.ThreatTrait.HIGH_BURST_MELEE, baritone.process.combat.ThreatTrait.UNDEAD));
        var axeVindicator = new baritone.process.combat.TargetSnapshot(
                962, new Vec3(-102, 63, -290), new Vec3(-102, 64, -290), Vec3.ZERO, 3.5, 1.95, 24f, 24f,
                true, 0f, false, false, true, true, false,
                java.util.EnumSet.of(baritone.process.combat.ThreatTrait.HIGH_BURST_MELEE, baritone.process.combat.ThreatTrait.AXE_SHIELD_BREAKER));
        assertTrue("Mounted Spear Husk charging within 5.8m MUST trigger Shield raise during tactical retreat!",
                baritone.process.CombatProcess.shouldShieldCloseHighBurstInRetreat(chargingSpearHusk, false, true));
        assertTrue("Unmounted Spear Husk within 4.5m while sprint-starved MUST trigger Shield raise!",
                baritone.process.CombatProcess.shouldShieldCloseHighBurstInRetreat(
                        new baritone.process.combat.TargetSnapshot(
                                963, new Vec3(-102, 63, -290), new Vec3(-102, 64, -290), Vec3.ZERO, 4.0, 1.95, 20f, 20f,
                                true, 0f, false, false, true, true, false,
                                java.util.EnumSet.of(baritone.process.combat.ThreatTrait.HIGH_BURST_MELEE)),
                        true, false));
        assertFalse("Axe shield-breaker (Vindicator) MUST NOT raise shield (axes disable shield for 5s)!",
                baritone.process.CombatProcess.shouldShieldCloseHighBurstInRetreat(axeVindicator, true, false));

        // 152. Barren-terrain horizon scan extension (84m / 108m within loaded chunks via strict LOS)
        //      so Desert/Badlands/Ocean spawns spot visible forests 70-110 blocks away immediately
        //      instead of walking 1,400 blocks down an empty Desert corridor for 25 minutes (exact h3 fix!):
        double[] barrenRadii = baritone.process.explorer.SurfaceRoamStrategy.horizonScanRadii(true);
        double[] lushRadii = baritone.process.explorer.SurfaceRoamStrategy.horizonScanRadii(false);
        assertTrue("Barren-terrain horizon scan MUST reach >= 100m within loaded chunks!",
                barrenRadii.length >= 5 && barrenRadii[barrenRadii.length - 1] >= 100.0);
        assertEquals("Lush-terrain horizon scan stays compact at 3 rings (<= 60m)!",
                3, lushRadii.length);

        // 153. Mangrove Roots fuel priority over convertible Mangrove Logs (exact h3 10:50..70:40 100-plank
        //      waste bug where MANGROVE_ROOTS and MANGROVE_LOG tied at rank=120, causing RecipePlanner to
        //      skip plank conversion and FurnaceManager to burn 4 whole MANGROVE_LOGs = 16p per smelt!):
        Map<net.minecraft.world.item.Item, Integer> mangroveFuelStock = new LinkedHashMap<>();
        mangroveFuelStock.put(Items.MANGROVE_LOG, 32);
        mangroveFuelStock.put(Items.MANGROVE_ROOTS, 8);
        Map<net.minecraft.world.item.Item, Integer> pickedMangroveFuel = baritone.process.craft.FuelCatalog.selectSingleSlotFuelForTicks(
                mangroveFuelStock, 1200L, null);
        assertEquals("FurnaceManager MUST burn free non-plankable MANGROVE_ROOTS instead of tying with convertible MANGROVE_LOG!",
                Map.of(Items.MANGROVE_ROOTS, 4), pickedMangroveFuel);

        // 154. Aquifer-escape downward hysteresis at Y=-44..-46 (exact h3 46:00-51:18 Y=-43<->-44
        //      infinite bounce -> starvation death fix!) + preserved oceanEscapeTriedMask:
        assertTrue("Active horizontal aquifer escape leg MUST survive a 1-2 block floor dip to Y=-44/-45 without resetting!",
                baritone.process.DiamondLoopProcess.shouldUseMonotoneWaterCeilingEscape(-44, false, false, true));
        assertTrue("Active horizontal aquifer escape leg MUST survive a 2-block floor dip to Y=-45!",
                baritone.process.DiamondLoopProcess.shouldUseMonotoneWaterCeilingEscape(-45, false, false, true));
        assertFalse("Active horizontal aquifer escape MUST still cancel at Y <= -51 (near Y=-54 lava-lake floor)!",
                baritone.process.DiamondLoopProcess.shouldUseMonotoneWaterCeilingEscape(-51, true, false, true));

        // 155. MC 26.3 Mounted Camel Husk / Spear Joust 4-layer survival fix (exact h3 22:03-22:04
        //      -14.3 + -5.7 death with unused 336/336 Shield in offhand!):
        //      (A) LookBehavior MUST NEVER let non-urgent Movement.onTick() overwrite a same-tick urgent
        //          Shield/Combat/MLG aim while safeToCancel == false!
        assertTrue("Non-urgent Movement aim on the same tick MUST NOT overwrite an urgent Shield aim!",
                baritone.behavior.LookBehavior.shouldPreserveSameTickUrgentTarget(true, 100L, 100L, false));
        assertFalse("A newer urgent aim on the same tick MAY update the urgent target!",
                baritone.behavior.LookBehavior.shouldPreserveSameTickUrgentTarget(true, 100L, 100L, true));
        assertFalse("A non-urgent aim on the NEXT tick is never blocked!",
                baritone.behavior.LookBehavior.shouldPreserveSameTickUrgentTarget(true, 100L, 101L, false));
        //      (B) Audible galloping mounted hostiles (<= 13m LOS / <= 8.5m proximity) & charging Spears
        //          bypass human FOV/reaction delay well before 4.5m Spear reach!
        assertTrue("Galloping mounted Camel Husk at 11m with LOS MUST trigger immediate awareness!",
                baritone.process.combat.ThreatAssessor.isImmediateHighSpeedThreat(true, false, 11.0, true));
        assertTrue("Galloping mounted Camel Husk at 7.5m behind player MUST trigger immediate awareness!",
                baritone.process.combat.ThreatAssessor.isImmediateHighSpeedThreat(true, false, 7.5, false));
        assertTrue("Actively charging Spear Husk at 9.5m with LOS MUST trigger immediate awareness!",
                baritone.process.combat.ThreatAssessor.isImmediateHighSpeedThreat(false, true, 9.5, true));
        assertFalse("Ordinary unmounted non-charging mob at 9m does NOT bypass FOV!",
                baritone.process.combat.ThreatAssessor.isImmediateHighSpeedThreat(false, false, 9.0, true));
        //      (C) 16m high-speed defense radius + early 11.5m/9.5m mounted Spear shield (closing the
        //          6.5m->5.8m Parched dead zone!) + NEVER drop Shield to swing a 3m sword into a 4.5m Spear!
        assertEquals("Mounted/Spear hostiles expand defense radius to 16m!",
                16.0, baritone.process.CombatProcess.computeHighSpeedDefenseRadius(8.0, true, true), 1e-6);
        var mountedSpearHuskAt9m = new baritone.process.combat.TargetSnapshot(
                964, new Vec3(835, 73.6, -985), new Vec3(835, 74.5, -985), Vec3.ZERO, 9.0, 1.95, 20f, 20f,
                true, 0f, false, false, true, false, false,
                java.util.EnumSet.of(baritone.process.combat.ThreatTrait.HIGH_BURST_MELEE, baritone.process.combat.ThreatTrait.UNDEAD));
        assertTrue("Mounted Camel Husk charging Spear at 9.0m MUST raise Shield early (for 180-deg slew + 5t warmup)!",
                baritone.process.CombatProcess.shouldShieldCloseHighBurstInRetreat(mountedSpearHuskAt9m, false, true, true));
        assertTrue("Mounted Camel Husk at 9.0m MUST raise Shield even before Spear flag syncs (closing 6.5m->5.8m gap)!",
                baritone.process.CombatProcess.shouldShieldCloseHighBurstInRetreat(mountedSpearHuskAt9m, false, true, false));
        assertTrue("With a ready Shield, retreat corner counter-attack MUST be skipped against a charging Spear / mounted Camel Husk!",
                baritone.process.CombatProcess.shouldSkipRetreatCounterAttackForShieldBlock(true, true, true));
        assertFalse("Without a usable Shield, cornered player still counter-attacks!",
                baritone.process.CombatProcess.shouldSkipRetreatCounterAttackForShieldBlock(false, true, true));
        //      (D) Even in ENGAGE_MELEE with 100% weapon cooldown, MUST keep Shield raised against a charging Spear!
        assertTrue("ENGAGE_MELEE MUST keep Shield up against an actively charging Spear within 6.5m even at 1.0 attack cooldown!",
                baritone.process.combat.CombatExecutor.shouldRaiseShield(
                        true, true, false, null, chargingSpearHusk, 1.0f, 20.0f, 11.0f, true, true));

        // 156. Point-blank Skeleton shield-pin protection & instant underground tunnel cover-wall plug
        //      (exact h2 30:57-31:02 3-arrow death with 308/336 Shield disabled by pinnedShieldTicks >= 45!):
        //      (A) Within 8.5m (arrow flight <= 5.3t < 5t Shield warmup!), healthy Shield (> 40 dur)
        //          MUST keep late-draw (>= 13t) pre-aim shielding even when pinnedShieldTicks >= 45!
        assertTrue("Point-blank Skeleton at 4.0m with 308/336 Shield MUST keep late-draw (>=13t) pre-aim shielding even when pinned!",
                baritone.process.CombatProcess.shouldPreAimRetreatShield(
                        true, false, 14, Integer.MAX_VALUE, 4.0, 50, 308));
        assertFalse("Point-blank Skeleton early draw (<13t) stays free to move/plug cover!",
                baritone.process.CombatProcess.shouldPreAimRetreatShield(
                        true, false, 10, Integer.MAX_VALUE, 4.0, 50, 308));
        assertFalse("Distant Skeleton at 10.0m still allows MAX_VALUE escape (airborne projThreat has >=6.2t flight time)!",
                baritone.process.CombatProcess.shouldPreAimRetreatShield(
                        true, false, 19, Integer.MAX_VALUE, 10.0, 50, 308));
        assertFalse("Critical Shield durability (<= 40) still disables pre-aim shield to avoid shattering!",
                baritone.process.CombatProcess.shouldPreAimRetreatShield(
                        true, false, 19, Integer.MAX_VALUE, 4.0, 50, 35));
        //      (B) Underground 1x2 tunnel cover-wall plug cuts Skeleton eye-level LOS on tick 1!
        assertTrue("Underground cornered/injured player facing Skeleton at 4.0m with no close melee MUST plug tunnel cover!",
                baritone.process.CombatProcess.shouldPlaceUndergroundRangedCover(true, true, 11.5f, 4.0, 10.0));
        assertFalse("On open surface, MUST NOT freeze placing tunnel plug blocks!",
                baritone.process.CombatProcess.shouldPlaceUndergroundRangedCover(false, true, 6.0f, 4.0, 10.0));
        assertFalse("When a melee Zombie is crowding at 2.0m, MUST NOT place cover wall instead of handling melee!",
                baritone.process.CombatProcess.shouldPlaceUndergroundRangedCover(true, true, 6.0f, 4.0, 2.0));
        InMemoryTestWorld skelTunnel = new InMemoryTestWorld();
        // 1x2 tunnel along Z at x=81, y=-52..-51: solid floor, ceiling, and side walls at x=80 and x=82
        for (int z = 201; z <= 208; z++) {
            skelTunnel.set(81, -53, z, Blocks.DEEPSLATE.defaultBlockState());
            skelTunnel.set(81, -50, z, Blocks.DEEPSLATE.defaultBlockState());
            skelTunnel.set(80, -52, z, Blocks.DEEPSLATE.defaultBlockState());
            skelTunnel.set(80, -51, z, Blocks.DEEPSLATE.defaultBlockState());
            skelTunnel.set(82, -52, z, Blocks.DEEPSLATE.defaultBlockState());
            skelTunnel.set(82, -51, z, Blocks.DEEPSLATE.defaultBlockState());
        }
        BlockPos plug1 = baritone.process.human.SafetyRetreatProcess.findRangedCoverBlockPos(
                new BlockPos(81, -52, 203), new Vec3(81.5, -52.0, 203.5), new Vec3(81.5, -52.0, 207.5), skelTunnel.toBsi());
        assertEquals("In a 1x2 tunnel, first ranged cover block MUST seal eye-level (81,-51,204) immediately!",
                new BlockPos(81, -51, 204), plug1);
        skelTunnel.set(81, -51, 204, Blocks.COBBLED_DEEPSLATE.defaultBlockState());
        BlockPos plug2 = baritone.process.human.SafetyRetreatProcess.findRangedCoverBlockPos(
                new BlockPos(81, -52, 203), new Vec3(81.5, -52.0, 203.5), new Vec3(81.5, -52.0, 207.5), skelTunnel.toBsi());
        assertEquals("Once eye-level is placed, second block MUST seal feet-level (81,-52,204)!",
                new BlockPos(81, -52, 204), plug2);
        skelTunnel.set(81, -52, 204, Blocks.COBBLED_DEEPSLATE.defaultBlockState());
        assertNull("Once full 2-high tunnel wall is sealed, findRangedCoverBlockPos MUST return null!",
                baritone.process.human.SafetyRetreatProcess.findRangedCoverBlockPos(
                        new BlockPos(81, -52, 203), new Vec3(81.5, -52.0, 203.5), new Vec3(81.5, -52.0, 207.5), skelTunnel.toBsi()));

        // 157. Floating desert Sand/Gravel over surface lava lake / cave void trap prevention +
        //      deep lava drop-collection filter (exact h3 04:26 (209,73,-400)->(209,69,-400) lava fall fix!):
        InMemoryTestWorld desertLavaTrap = new InMemoryTestWorld();
        // Multi-layer floating desert Sand at Y=72..73 over air dome Y=70..71 over lava lake Y=69
        desertLavaTrap.set(209, 73, -400, Blocks.SAND.defaultBlockState());
        desertLavaTrap.set(209, 72, -400, Blocks.SAND.defaultBlockState());
        desertLavaTrap.set(209, 69, -400, Blocks.LAVA.defaultBlockState());
        // Supported Sand resting solidly on Sandstone with flat ground neighbors at X=215
        for (int ox = -1; ox <= 1; ox++) {
            for (int oz = -1; oz <= 1; oz++) {
                desertLavaTrap.set(215 + ox, 73, -400 + oz, Blocks.SAND.defaultBlockState());
                desertLavaTrap.set(215 + ox, 72, -400 + oz, Blocks.SANDSTONE.defaultBlockState());
            }
        }
        assertTrue("Multi-layer floating desert Sand over air pocket MUST be detected as unsupported!",
                NaturalTerrainCalculationContext.isUnsupportedFallingBlock(
                        desertLavaTrap.toBsi(), 209, 73, -400, Blocks.SAND.defaultBlockState()));
        assertFalse("Sand resting solidly on Sandstone MUST NOT be flagged as unsupported!",
                NaturalTerrainCalculationContext.isUnsupportedFallingBlock(
                        desertLavaTrap.toBsi(), 215, 73, -400, Blocks.SAND.defaultBlockState()));
        assertTrue("Lava 4 blocks below floating Sand MUST be detected by hasLavaBelowColumn!",
                NaturalTerrainCalculationContext.hasLavaBelowColumn(desertLavaTrap.toBsi(), 209, 73, -400, 7));
        NaturalTerrainCalculationContext desertTunnelCc = new NaturalTerrainCalculationContext(
                desertLavaTrap.toBsi(), null, true, Collections.emptySet());
        assertEquals("Walking/tunneling onto floating Sand over a surface lava lake MUST return COST_INF!",
                baritone.api.pathing.movement.ActionCosts.COST_INF,
                desertTunnelCc.additionalWalkOnCost(209, 73, -400, Blocks.SAND.defaultBlockState()),
                1e-6);
        assertTrue("Supported Sand resting on Sandstone MUST remain freely walkable!",
                desertTunnelCc.additionalWalkOnCost(215, 73, -400, Blocks.SAND.defaultBlockState()) < 20.0);
        assertTrue("Drop collection filter MUST reject cobblestone drops sitting 3 blocks above a lava lake!",
                baritone.process.DiamondLoopProcess.hasLavaAroundOrBelow(
                        desertLavaTrap.toBsi(), new BlockPos(209, 72, -400), 4));

        // 158. Critical-HP (<= 10.0) late-draw Skeleton pre-aim shield guarantee + 16m underground cover plug
        //      (exact h3 19:48-20:16 SafetyRetreat<->CombatProcess ping-pong + 12.7m arrow death with 281/336 Shield!):
        assertTrue("At critical 6.5 HP with 281/336 Shield, Skeleton at 12.7m MUST hold late-draw (>=14t) pre-aim shield even when pinned!",
                baritone.process.CombatProcess.shouldPreAimRetreatShield(
                        true, false, 15, Integer.MAX_VALUE, 12.7, 50, 281, 6.5f));
        assertFalse("At healthy 16.0 HP, distant 12.7m Skeleton still stays airborne-only (MAX_VALUE) to sprint away!",
                baritone.process.CombatProcess.shouldPreAimRetreatShield(
                        true, false, 15, Integer.MAX_VALUE, 12.7, 50, 281, 16.0f));
        assertTrue("Underground cave Skeleton at 13.5m MUST qualify for instant 1-2 tick cover-wall plug when injured!",
                baritone.process.CombatProcess.shouldPlaceUndergroundRangedCover(true, false, 9.0f, 13.5, 20.0));

        // 159. Emergency surface night foxhole overhead roof cap (exact h3 14:13 Husk dropping into
        //      open 1x1 night foxhole at (779,62,-860) fix!):
        assertTrue("DIRT is a safe non-falling foxhole roof cap block!",
                baritone.process.DiamondLoopProcess.isSafeFoxholeRoofBlock(Items.DIRT));
        assertFalse("SAND MUST NEVER be placed overhead as a foxhole roof cap (would fall & suffocate us)!",
                baritone.process.DiamondLoopProcess.isSafeFoxholeRoofBlock(Items.SAND));
        assertFalse("GRAVEL MUST NEVER be placed overhead as a foxhole roof cap!",
                baritone.process.DiamondLoopProcess.isSafeFoxholeRoofBlock(Items.GRAVEL));
        InMemoryTestWorld foxholeWorld = new InMemoryTestWorld();
        BlockPos foxFeet = new BlockPos(779, 62, -860);
        // 2-deep foxhole in flat dirt ground (walls at Y=62..63, open sky at Y=64)
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) {
                    continue;
                }
                foxholeWorld.set(779 + dx, 62, -860 + dz, Blocks.DIRT.defaultBlockState());
                foxholeWorld.set(779 + dx, 63, -860 + dz, Blocks.DIRT.defaultBlockState());
            }
        }
        BlockPos step1Roof = baritone.process.DiamondLoopProcess.findFoxholeRoofPlacement(foxFeet, foxholeWorld.toBsi());
        assertNotNull("Open 2-deep foxhole on flat ground MUST first place a side rim anchor at Y=64!", step1Roof);
        assertEquals("Rim anchor sits at Y=64 adjacent to the foxhole opening!", 64, step1Roof.getY());
        assertNotEquals("Rim anchor is adjacent (not yet roof center) until wall anchor exists!", foxFeet.above(2), step1Roof);
        foxholeWorld.set(step1Roof.getX(), step1Roof.getY(), step1Roof.getZ(), Blocks.DIRT.defaultBlockState());
        BlockPos step2Roof = baritone.process.DiamondLoopProcess.findFoxholeRoofPlacement(foxFeet, foxholeWorld.toBsi());
        assertEquals("Step 2 MUST seal directly overhead at feet.above(2) (779,64,-860)!",
                foxFeet.above(2), step2Roof);
        foxholeWorld.set(779, 64, -860, Blocks.DIRT.defaultBlockState());
        assertNull("Once roof cap is placed at (779,64,-860), findFoxholeRoofPlacement MUST return null!",
                baritone.process.DiamondLoopProcess.findFoxholeRoofPlacement(foxFeet, foxholeWorld.toBsi()));

        // 160. Emergency Hard-Mode surface starvation override (exact h3 69:05-70:21 food=0 death
        //      while standing still smelting charcoal + chopping trees after foodSearchExhausted=true!):
        List<ItemStack> starvingOnSurfaceInv = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        starvingOnSurfaceInv.set(0, new ItemStack(Items.DIAMOND_PICKAXE, 1));
        starvingOnSurfaceInv.set(1, new ItemStack(Items.DIAMOND_SWORD, 1));
        starvingOnSurfaceInv.set(2, new ItemStack(Items.CRAFTING_TABLE, 1));
        starvingOnSurfaceInv.set(3, new ItemStack(Items.FURNACE, 2));
        starvingOnSurfaceInv.set(4, new ItemStack(Items.MANGROVE_LOG, 10)); // 40p wood, 0 torches, 0 food!
        starvingOnSurfaceInv.set(5, new ItemStack(Items.DIAMOND, 3));
        Map<net.minecraft.world.entity.EquipmentSlot, ItemStack> worn3DiaStarve = new java.util.EnumMap<>(net.minecraft.world.entity.EquipmentSlot.class);
        worn3DiaStarve.put(net.minecraft.world.entity.EquipmentSlot.HEAD, new ItemStack(Items.DIAMOND_HELMET));
        worn3DiaStarve.put(net.minecraft.world.entity.EquipmentSlot.CHEST, new ItemStack(Items.DIAMOND_CHESTPLATE));
        worn3DiaStarve.put(net.minecraft.world.entity.EquipmentSlot.LEGS, new ItemStack(Items.DIAMOND_LEGGINGS));
        var dStarveOverride = DiamondLoopPlanner.decide(
                SurvivalInventorySnapshot.from(starvingOnSurfaceInv, new ItemStack(Items.SHIELD), worn3DiaStarve),
                new DiamondLoopPlanner.WorldContext(62, true, false, true, Collections.emptySet(), false, true, 0, true),
                cfgHard2Pick);
        assertEquals("On surface with food=0 and 0 safe food (even when foodSearchExhausted=true!), MUST immediately GATHER_FOOD instead of smelting charcoal or chopping wood!",
                DiamondLoopPlanner.ActionType.GATHER_FOOD, dStarveOverride.action());
        assertFalse("When carrying safe food, emergency starvation override MUST stay inactive!",
                DiamondLoopPlanner.shouldEmergencySurfaceFoodOverride(true, true, true, 0, 8, false, 3, true));

        // 161. Enclosed-tunnel restriction for ranged cover-wall plug + mainhand BlockItem conflict
        //      guard for offhand Shield + 11t late-draw margin (exact h1 16:47-18:08 open-cave
        //      cobblestone/dirt cover-plug freeze & offhand Shield interference fix!):
        InMemoryTestWorld openCaveWorld = new InMemoryTestWorld();
        for (int x = 216; x <= 226; x++) {
            for (int z = -146; z <= -130; z++) {
                openCaveWorld.set(x, 16, z, Blocks.STONE.defaultBlockState()); // wide open cavern floor
            }
        }
        assertFalse("Wide-open cavern MUST NOT count as an enclosed 1-wide tunnel!",
                baritone.process.human.SafetyRetreatProcess.isInEnclosedTunnel(
                        new BlockPos(220, 17, -142), new Vec3(220.5, 17.0, -141.5),
                        new Vec3(224.5, 18.0, -139.5), openCaveWorld.toBsi()));
        assertNull("findRangedCoverBlockPos MUST return null in a wide-open cavern so GoalRunAway keeps running!",
                baritone.process.human.SafetyRetreatProcess.findRangedCoverBlockPos(
                        new BlockPos(220, 17, -142), new Vec3(220.5, 17.0, -141.5),
                        new Vec3(224.5, 18.0, -139.5), openCaveWorld.toBsi()));
        assertTrue("BlockItem (COBBLESTONE/DIRT) in mainhand conflicts with offhand Shield!",
                baritone.process.combat.CombatExecutor.isOffhandShieldConflictingMainHand(new ItemStack(Items.COBBLESTONE)));
        assertFalse("STONE_SWORD in mainhand does NOT conflict with offhand Shield!",
                baritone.process.combat.CombatExecutor.isOffhandShieldConflictingMainHand(new ItemStack(Items.STONE_SWORD)));
        assertTrue("Point-blank Skeleton at drawTicks=11 with healthy Shield MUST pre-raise Shield with 9t margin!",
                baritone.process.CombatProcess.shouldPreAimRetreatShield(
                        true, false, 11, Integer.MAX_VALUE, 6.0, 50, 213, 13.0f));

        // 162. Hard-mode unarmored & shieldless dark-cave melee-chase guard (exact h2 09:38 death
        //      charging 4 blocks down into a dark cave after a Spider at armor=0, sh=0 into a Creeper!):
        var caveSpiderAt45m = new baritone.process.combat.TargetSnapshot(
                965, new Vec3(108, 22, 172), new Vec3(108, 22.5, 172), Vec3.ZERO, 4.5, 0.9, 16f, 16f,
                true, 0f, false, false, true, false, false,
                java.util.EnumSet.of(baritone.process.combat.ThreatTrait.ARTHROPOD));
        assertTrue("Unarmored & shieldless Hard-Mode player MUST NOT chase a Spider 4.5m away into a dark cave!",
                baritone.process.combat.CombatTactics.shouldAvoidUnsafeMeleeCharge(
                        true, caveSpiderAt45m, List.of(caveSpiderAt45m), false, 0, 3.0, false, 20, true));
        assertFalse("Once armed with a Shield (or Iron Armor), melee engagement against a solo Spider IS allowed!",
                baritone.process.combat.CombatTactics.shouldAvoidUnsafeMeleeCharge(
                        true, caveSpiderAt45m, List.of(caveSpiderAt45m), true, 0, 3.0, false, 20, true));
        assertFalse("Unarmored/shieldless retreat MUST NOT chase a Spider 4.5m away via GoalNear (only swing <= 3.0m)!",
                baritone.process.CombatProcess.shouldCounterAttackFastChaserDuringRetreat(true, 4.5, true, 20.0f, true));
        assertTrue("Unarmored/shieldless retreat STILL swings immediately once Spider enters <= 3.0m reach!",
                baritone.process.CombatProcess.shouldCounterAttackFastChaserDuringRetreat(true, 2.8, true, 20.0f, true));

        // 163. Monotone escalating staircase horizontal bypass across wide aquifer/cavern ceilings
        //      (exact h2 12:00..75:00 (121,38,161)<->(121,37,169) 8-block bounce timeout fix!):
        baritone.process.diamond.SafeBranchMineController aquiferStair = new baritone.process.diamond.SafeBranchMineController();
        BlockPos p0 = new BlockPos(121, 38, 161);
        aquiferStair.nextStairWaypoint(p0, 16, false, false);
        // Fail all 4 descent directions -> triggers Round 1 bypass (10 blocks)
        BlockPos bypass1 = null;
        for (int f = 0; f < 4; f++) {
            bypass1 = aquiferStair.nextStairWaypoint(p0, 16, true, false);
        }
        assertTrue("After 4 descent fails, MUST enter stairBypassMode!", aquiferStair.isStairBypassing());
        int b1Dist = Math.abs(bypass1.getX() - p0.getX()) + Math.abs(bypass1.getZ() - p0.getZ());
        assertEquals("Round 1 bypass step MUST be 10 blocks!", 10, b1Dist);
        int b1Dx = Integer.signum(bypass1.getX() - p0.getX());
        int b1Dz = Integer.signum(bypass1.getZ() - p0.getZ());
        // Reach bypass1, then fail descent again at bypass1 -> MUST NEVER reverse back toward p0 AND Round 2 bypass MUST escalate to 16 blocks!
        BlockPos afterBypass1 = aquiferStair.nextStairWaypoint(bypass1, 16, false, false);
        assertFalse("Arriving at bypass1 MUST exit bypass mode to attempt descent!", aquiferStair.isStairBypassing());
        BlockPos bypass2 = afterBypass1;
        for (int f = 0; f < 4; f++) {
            bypass2 = aquiferStair.nextStairWaypoint(bypass1, 16, true, false);
            if (!aquiferStair.isStairBypassing()) {
                int stepDx = Integer.signum(bypass2.getX() - bypass1.getX());
                int stepDz = Integer.signum(bypass2.getZ() - bypass1.getZ());
                assertFalse("Descent retry after bypass MUST NEVER reverse straight back toward p0!",
                        stepDx == -b1Dx && stepDz == -b1Dz);
            } else {
                break;
            }
        }
        assertTrue("Second round of blocked descents MUST re-enter stairBypassMode!", aquiferStair.isStairBypassing());
        int b2Dist = Math.abs(bypass2.getX() - bypass1.getX()) + Math.abs(bypass2.getZ() - bypass1.getZ());
        assertTrue("Round 2 horizontal bypass MUST escalate monotonically (>= 16 blocks) in the same direction!",
                b2Dist >= 16 && Integer.signum(bypass2.getX() - bypass1.getX()) == b1Dx
                        && Integer.signum(bypass2.getZ() - bypass1.getZ()) == b1Dz);

        // 164. Hard-mode iron-baseline & 12-charcoal (0-fuel-waste, 48-torch) pacing optimization
        //      (eliminating 9.5m post-Chestplate Y=16 iron stall & redundant underground micro-smelts):
        assertEquals("Hard Mode baseline iron armor gate must require Iron Chestplate (1 piece) without forcing 19-iron stalls at Y=16!",
                1, baritone.process.DiamondLoopProcess.resolveMinArmorPiecesBeforeDeep(1, true));
        assertEquals("Hard Mode baseline iron armor gate must elevate 0 -> 1 (Iron Chestplate mandatory)!",
                1, baritone.process.DiamondLoopProcess.resolveMinArmorPiecesBeforeDeep(0, true));
        assertEquals("User-configured higher baseline (e.g. 2) must still be respected!",
                2, baritone.process.DiamondLoopProcess.resolveMinArmorPiecesBeforeDeep(2, true));
        assertEquals("Torch craft cap must turn 12 charcoal into a full 48-torch batch in 1 craft!",
                48, baritone.process.diamond.DiamondLoopPlanner.computeSafeTorchCraftCount(false, true, 2, 12, 16, 40));
        // With Iron Chestplate + Shield + 1 Iron Pick + 1 ingot + 2 raw iron at Y=16 (live Hard config: 2 picks, 1 armor),
        // MUST smelt the 2 raw iron for Iron Pick #2 immediately instead of mining 7 more minutes for Iron Boots!
        DiamondLoopPlanner.Config dDef164 = DiamondLoopPlanner.Config.defaults();
        DiamondLoopPlanner.Config hardLiveCfg164 = new DiamondLoopPlanner.Config(
                -56, 16, true, 3, true, true, true, 160, dDef164.undergroundMinWoodPlanks(),
                48, dDef164.undergroundMinFoodNutrition(), dDef164.surfaceMinTorches(), dDef164.undergroundMinTorches(),
                2, baritone.process.DiamondLoopProcess.resolveMinArmorPiecesBeforeDeep(1, true));
        List<ItemStack> postChestIronInv = new java.util.ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        postChestIronInv.set(0, new ItemStack(Items.CRAFTING_TABLE, 1));
        postChestIronInv.set(1, new ItemStack(Items.FURNACE, 2));
        postChestIronInv.set(2, new ItemStack(Items.IRON_PICKAXE, 1));
        postChestIronInv.set(3, new ItemStack(Items.STONE_SWORD, 1));
        postChestIronInv.set(4, new ItemStack(Items.COOKED_PORKCHOP, 8));
        postChestIronInv.set(5, new ItemStack(Items.OAK_LOG, 30));
        postChestIronInv.set(6, new ItemStack(Items.TORCH, 24));
        postChestIronInv.set(7, new ItemStack(Items.IRON_INGOT, 1));
        postChestIronInv.set(8, new ItemStack(Items.RAW_IRON, 2));
        var dSmeltPick2 = DiamondLoopPlanner.decide(
                SurvivalInventorySnapshot.from(postChestIronInv, new ItemStack(Items.SHIELD, 1),
                        Map.of(net.minecraft.world.entity.EquipmentSlot.CHEST, new ItemStack(Items.IRON_CHESTPLATE, 1))),
                DiamondLoopPlanner.WorldContext.of(16, false),
                hardLiveCfg164
        );
        assertEquals("With Iron Chestplate + Shield + 1+2 iron at Y=16, MUST immediately smelt raw iron for spare Pick #2!",
                DiamondLoopPlanner.ActionType.SMELT, dSmeltPick2.action());
        assertEquals(Items.RAW_IRON, dSmeltPick2.item());

        // 165. Never blind self-defense / COMBAT_EAT to exposed ranged mobs past leashRadius
        //      (exact h2 29:59 death: retreated 16.5m from anchor=(118,-49,156) to (105,-51,146),
        //      leash check erased Skeleton A -> GoalRunAway ran into Skeleton A & dropped sh=244 Shield for COMBAT_EAT at 1.8 HP!):
        BlockPos combatAnchor165 = new BlockPos(118, -49, 156);
        Vec3 retreated165 = new Vec3(105, -51, 146);
        var exposedSkelPastLeash = new baritone.process.combat.TargetSnapshot(
                970, new Vec3(98, -51, 142), new Vec3(98, -49.6, 142), Vec3.ZERO, 8.1, 1.99, 20f, 20f,
                true, 0f, false, true, true, false, false,
                java.util.EnumSet.of(baritone.process.combat.ThreatTrait.RANGED, baritone.process.combat.ThreatTrait.UNDEAD));
        assertTrue("During defensive retreat, leash check MUST NEVER filter out an exposed Skeleton (LOS <= 22m) past leashRadius!",
                baritone.process.combat.CombatTactics.isTargetWithinDefenseBounds(
                        combatAnchor165, retreated165, exposedSkelPastLeash, 12.0, 14.0, false, true));
        var occludedDistantSkelPastLeash = new baritone.process.combat.TargetSnapshot(
                971, new Vec3(92, -51, 138), new Vec3(92, -49.6, 138), Vec3.ZERO, 15.2, 1.99, 20f, 20f,
                false, 0f, false, false, false, false, false,
                java.util.EnumSet.of(baritone.process.combat.ThreatTrait.RANGED, baritone.process.combat.ThreatTrait.UNDEAD));
        assertFalse("Occluded non-targeting Skeleton well past leashRadius is still filtered out cleanly!",
                baritone.process.combat.CombatTactics.isTargetWithinDefenseBounds(
                        combatAnchor165, retreated165, occludedDistantSkelPastLeash, 12.0, 14.0, false, true));
        assertTrue("Unfiltered live exposed ranged mob MUST block COMBAT_EAT so Shield stays raised!",
                baritone.process.CombatProcess.shouldBlockCombatEatForLiveThreat(false, true, false));
        assertTrue("Unfiltered live close hostile (<= 4.5m) MUST block COMBAT_EAT!",
                baritone.process.CombatProcess.shouldBlockCombatEatForLiveThreat(true, false, false));
        assertTrue("Unfiltered live swelling Creeper MUST block COMBAT_EAT!",
                baritone.process.CombatProcess.shouldBlockCombatEatForLiveThreat(false, false, true));
        assertFalse("Safely behind sealed cover with no close/exposed live threats -> COMBAT_EAT allowed!",
                baritone.process.CombatProcess.shouldBlockCombatEatForLiveThreat(false, false, false));

        // 166. Shieldless cornered cave-wall defense: never hijack a freshly issued/calculating GoalRunAway
        //      into solid-wall GoalBlock tunneling, fall back to pure 90-deg wall-hug perpendicular strafe
        //      when diagonal-away hits stone, and drop an instant 2-high cover pillar when shieldless & cornered
        //      (exact h2 12:14-12:18 wall-pinned Power-II Skeleton death fix!):
        assertFalse("Freshly issued GoalRunAway (age < 4) MUST NOT be misdiagnosed as a dead-end stub!",
                baritone.process.CombatProcess.isNoEscapeRetreatStub(true, 1, false, true));
        assertFalse("Actively calculating GoalRunAway MUST NOT be misdiagnosed as a dead-end stub!",
                baritone.process.CombatProcess.isNoEscapeRetreatStub(true, 10, true, true));
        assertTrue("Settled GoalRunAway (age >= 4, not calculating) with null/stub executor IS a true dead-end!",
                baritone.process.CombatProcess.isNoEscapeRetreatStub(true, 5, false, true));
        double[] wallHug = baritone.process.human.SafetyRetreatProcess.computePurePerpDodgeVector(10.0, 0.0, 1);
        assertEquals("Pure perpendicular wall-hug dodge must have 0 push into the wall behind us!", 0.0, wallHug[0], 1e-6);
        assertEquals("Pure perpendicular wall-hug dodge must be unit length along the wall!", 1.0, Math.abs(wallHug[1]), 1e-6);
        InMemoryTestWorld wallCornerCave = new InMemoryTestWorld();
        wallCornerCave.fillBox(-88, 15, -40, -82, 15, -34, Blocks.STONE.defaultBlockState()); // cave floor
        wallCornerCave.fillBox(-84, 16, -40, -84, 18, -34, Blocks.STONE.defaultBlockState()); // east wall behind player
        assertNull("With allowOpenWallPillar=false (shielded), open cave wall MUST still return null!",
                baritone.process.human.SafetyRetreatProcess.findRangedCoverBlockPos(
                        new BlockPos(-85, 16, -37), new Vec3(-84.5, 16.0, -36.5),
                        new Vec3(-95.5, 16.0, -35.5), wallCornerCave.toBsi(), false));
        BlockPos pillarFoot = baritone.process.human.SafetyRetreatProcess.findRangedCoverBlockPos(
                new BlockPos(-85, 16, -37), new Vec3(-84.5, 16.0, -36.5),
                new Vec3(-95.5, 16.0, -35.5), wallCornerCave.toBsi(), true);
        assertEquals("Shieldless cornered cave wall MUST place feet-level pillar block (-86,16,-37) first!",
                new BlockPos(-86, 16, -37), pillarFoot);
        wallCornerCave.set(-86, 16, -37, Blocks.COBBLESTONE.defaultBlockState());
        BlockPos pillarEye = baritone.process.human.SafetyRetreatProcess.findRangedCoverBlockPos(
                new BlockPos(-85, 16, -37), new Vec3(-84.5, 16.0, -36.5),
                new Vec3(-95.5, 16.0, -35.5), wallCornerCave.toBsi(), true);
        assertEquals("Once feet-level pillar is placed, tick 2 MUST seal eye-level (-86,17,-37) cutting Skeleton LOS!",
                new BlockPos(-86, 17, -37), pillarEye);

        // 167. Deep Y=-56 Hard-Mode food-climb suppression without requiring Diamond Sword
        //      (exact h3 34:10-61:00 27-minute wasted double surface-climb timeout fix!):
        assertTrue("At Y=-56 on Hard Mode with Diamond Pick (even without Diamond Sword!), 36 torches & food=10, MUST stay flat-mining instead of wasting 20 min climbing 120 blocks!",
                DiamondLoopPlanner.shouldSuppressLateDeepFoodClimb(true, false, -56, -56, false, 10, true, false, 4, 36, 35));
        assertTrue("At Y=-56 on Hard Mode with Diamond Pick (no Diamond Sword), 25 torches & food=6, MUST stay flat-mining instead of climbing to surface with zero sprint!",
                DiamondLoopPlanner.shouldSuppressLateDeepFoodClimb(true, false, -56, -56, false, 6, true, false, 4, 25, 8));
        assertFalse("Without torches/wood to keep lighting tunnels, surface resupply climb MUST still be allowed!",
                DiamondLoopPlanner.shouldSuppressLateDeepFoodClimb(true, false, -56, -56, false, 6, true, false, 4, 1, 8));

        // 168. Never trigger solid-wall retreat tunneling merely because food <= 6 in an open cavern,
        //      and suppress Input.CLICK_LEFT whenever Combat/SafetyRetreat is holding keyUse for Shield
        //      (exact h3 49:29-50:35 food=5 GoalBlock hijack + pickaxe block-break blocking Shield raise!):
        assertFalse("Open cavern with cannotSprint (physicallyCornered=false) MUST NOT hijack GoalRunAway into GoalBlock digging!",
                baritone.process.CombatProcess.shouldTriggerRetreatTunneling(false, false, false, false));
        assertTrue("True dead-end (physicallyCornered=true) with no close melee/lava MAY tunnel into rock cover!",
                baritone.process.CombatProcess.shouldTriggerRetreatTunneling(false, true, false, false));
        assertTrue("Active CombatProcess Shield/use hold MUST suppress CLICK_LEFT so block-breaking never cancels Shield!",
                baritone.utils.InputOverrideHandler.shouldSuppressBlockBreakForUrgentUse(true, false));
        assertTrue("Active SafetyRetreatProcess Shield hold MUST suppress CLICK_LEFT!",
                baritone.utils.InputOverrideHandler.shouldSuppressBlockBreakForUrgentUse(false, true));
        assertFalse("Normal mining with no urgent Shield/use hold keeps CLICK_LEFT active!",
                baritone.utils.InputOverrideHandler.shouldSuppressBlockBreakForUrgentUse(false, false));

        // 169. Keep deep Y=-56 food-climb suppression active when preserving a worn (15-dur) Diamond Pickaxe
        //      for the final 3 diamonds, AND never roam a pitch-black Hard-Mode desert at midnight when already
        //      at food >= 16 during lateDiamondSurfaceRestock (exact h3 61:00 climb + 74:56 desert death fix!):
        List<ItemStack> final3DiaInv = new java.util.ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        ItemStack wornDiaPick15 = new ItemStack(Items.DIAMOND_PICKAXE, 1);
        wornDiaPick15.setDamageValue(wornDiaPick15.getMaxDamage() - 15);
        final3DiaInv.set(0, wornDiaPick15);
        final3DiaInv.set(1, new ItemStack(Items.STONE_PICKAXE, 1));
        final3DiaInv.set(2, new ItemStack(Items.DIAMOND_SWORD, 1));
        final3DiaInv.set(3, new ItemStack(Items.CRAFTING_TABLE, 1));
        final3DiaInv.set(4, new ItemStack(Items.FURNACE, 2));
        final3DiaInv.set(5, new ItemStack(Items.OAK_LOG, 40));
        final3DiaInv.set(6, new ItemStack(Items.TORCH, 9));
        final3DiaInv.set(7, new ItemStack(Items.DIAMOND, 1));
        Map<net.minecraft.world.entity.EquipmentSlot, ItemStack> worn3Dia169 = Map.of(
                net.minecraft.world.entity.EquipmentSlot.CHEST, new ItemStack(Items.DIAMOND_CHESTPLATE, 1),
                net.minecraft.world.entity.EquipmentSlot.LEGS, new ItemStack(Items.DIAMOND_LEGGINGS, 1),
                net.minecraft.world.entity.EquipmentSlot.HEAD, new ItemStack(Items.DIAMOND_HELMET, 1));
        var dStayForLast3Dia = DiamondLoopPlanner.decide(
                SurvivalInventorySnapshot.from(final3DiaInv, new ItemStack(Items.SHIELD, 1), worn3Dia169),
                new DiamondLoopPlanner.WorldContext(-56, false, false, false, Collections.emptySet(), false, false, 5, true),
                DiamondLoopPlanner.Config.defaults()
        );
        assertEquals("At Y=-56 with 3/4 Diamond Armor, 15-dur preserved Diamond Pick + Stone Pick + 9 torches + 40 logs + food=5, MUST stay in MINE_DIAMONDS instead of climbing 120 blocks!",
                DiamondLoopPlanner.ActionType.MINE_DIAMONDS, dStayForLast3Dia.action());
        assertEquals("On Hard-Mode midnight surface during lateDiamondSurfaceRestock with food=19, MUST return 0 food target (descend immediately)!",
                0, DiamondLoopPlanner.resolveEffectiveSurfaceFoodTarget(48, true, false, false, true, true, 19));
        assertEquals("During daytime lateDiamondSurfaceRestock, still stocks up to 16 food nutrition!",
                16, DiamondLoopPlanner.resolveEffectiveSurfaceFoodTarget(48, true, false, false, false, true, 19));

        // 170. Aquifer-escape cave-dip hysteresis down to Y=-50 + forced +8-block climb cooldown & stale
        //      stairWaypoint reset on deep dip exit (exact h3 34:30-43:58 Y=-44<->-47 100-cycle starvation loop!):
        assertTrue("Active aquifer escape leg MUST survive a 3-block cave floor dip to Y=-47 without wiping state!",
                baritone.process.DiamondLoopProcess.shouldUseMonotoneWaterCeilingEscape(-47, false, false, true));
        assertTrue("Active aquifer escape leg MUST survive a deep cave dip down to Y=-50!",
                baritone.process.DiamondLoopProcess.shouldUseMonotoneWaterCeilingEscape(-50, false, false, true));
        assertEquals("Deep dip exit at Y=-51 MUST enforce climb cooldown up to Y=-38 before re-entering horizontal escape!",
                -38, baritone.process.DiamondLoopProcess.computeAquiferDipClimbCooldownY(-51));

        // 171. Hard-mode unarmored & shieldless Zombie charge guard down to 2.2m + shieldless cornered
        //      cover-pillar completion while melee is at 2.3..3.2m (exact h3 16:43-16:59 death fix!):
        var caveZombieAt32m = new baritone.process.combat.TargetSnapshot(
                980, new Vec3(236, 19, 772), new Vec3(236, 20.4, 772), Vec3.ZERO, 3.2, 1.95, 20f, 20f,
                true, 0f, false, false, true, false, false,
                java.util.EnumSet.of(baritone.process.combat.ThreatTrait.UNDEAD));
        assertTrue("Unarmored & shieldless Hard-Mode player MUST NOT abandon retreat to charge GoalNear into a Zombie at 3.2m!",
                baritone.process.combat.CombatTactics.shouldAvoidUnsafeMeleeCharge(
                        true, caveZombieAt32m, List.of(caveZombieAt32m), false, 0, 3.0, false, 19, true));
        assertTrue("Shieldless cornered player under Skeleton fire MUST still finish 1-tick cover pillar with melee at 2.6m!",
                baritone.process.CombatProcess.shouldPlaceUndergroundRangedCover(true, true, 13.0f, 7.0, 2.6, false));

        // 172. Keep diamond poke-holes active with a fresh Stone Pickaxe alongside a worn Iron/Diamond Pickaxe,
        //      proactively smelt carried 3 raw iron when total iron/diamond pick durability <= 60, and NEVER roam
        //      a Hard-Mode midnight surface in GATHER_FOOD while sprint-starved (food <= 6) (exact h4 51:10-74:40 fix!):
        List<ItemStack> wornIronPlusStoneInv = new java.util.ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        ItemStack wornIron25 = new ItemStack(Items.IRON_PICKAXE, 1);
        wornIron25.setDamageValue(wornIron25.getMaxDamage() - 25);
        wornIronPlusStoneInv.set(0, wornIron25);
        wornIronPlusStoneInv.set(1, new ItemStack(Items.STONE_PICKAXE, 1));
        wornIronPlusStoneInv.set(2, new ItemStack(Items.DIAMOND_SWORD, 1));
        wornIronPlusStoneInv.set(3, new ItemStack(Items.CRAFTING_TABLE, 1));
        wornIronPlusStoneInv.set(4, new ItemStack(Items.FURNACE, 2));
        wornIronPlusStoneInv.set(5, new ItemStack(Items.OAK_PLANKS, 12));
        wornIronPlusStoneInv.set(6, new ItemStack(Items.TORCH, 24));
        wornIronPlusStoneInv.set(7, new ItemStack(Items.RAW_IRON, 3));
        wornIronPlusStoneInv.set(8, new ItemStack(Items.COAL, 1));
        var wornIronPlusStoneSnap = SurvivalInventorySnapshot.from(
                wornIronPlusStoneInv, new ItemStack(Items.SHIELD, 1),
                Map.of(net.minecraft.world.entity.EquipmentSlot.CHEST, new ItemStack(Items.DIAMOND_CHESTPLATE, 1)));
        assertEquals("bestUsablePickaxeDurability MUST report the fresh 131-dur Stone Pickaxe so poke-holes stay active!",
                131, wornIronPlusStoneSnap.bestUsablePickaxeDurability);
        var dSmeltLowIronPick = DiamondLoopPlanner.decide(
                wornIronPlusStoneSnap,
                new DiamondLoopPlanner.WorldContext(-56, false, false, false, Collections.emptySet(), false, false, 6, true),
                DiamondLoopPlanner.Config.defaults()
        );
        assertEquals("At Y=-56 with <= 60 total iron/diamond pick dur + 3 raw iron + coal, MUST smelt raw iron for a fresh Iron Pickaxe!",
                DiamondLoopPlanner.ActionType.SMELT, dSmeltLowIronPick.action());
        assertEquals(Items.RAW_IRON, dSmeltLowIronPick.item());
        assertEquals("On Hard-Mode midnight surface while sprint-starved (food=6), MUST return 0 food target instead of roaming dark forests!",
                0, DiamondLoopPlanner.resolveEffectiveSurfaceFoodTarget(48, false, false, true, true, true, 6));

        // 173. Invalidate fake cave-ledge "cover" after taking a parabolic arrow hit on that spot +
        //      shield parabolic Skeleton shots over 1-block lips while escaping (exact h5 17:18-17:26 death fix!):
        BlockPos hitLedge173 = new BlockPos(12, -33, 17);
        assertTrue("Standing within 5 blocks of where we were shot 40t ago MUST invalidate 'safe cover'!",
                baritone.process.CombatProcess.isCoverInvalidatedByRecentHit(1040L, 1000L, new BlockPos(12, -33, 18), hitLedge173));
        assertFalse("Moving >= 6 blocks away from the hit tile clears cover invalidation!",
                baritone.process.CombatProcess.isCoverInvalidatedByRecentHit(1040L, 1000L, new BlockPos(4, -33, 17), hitLedge173));
        var parabolicSkel173 = new baritone.process.combat.TargetSnapshot(
                985, new Vec3(24, -36, 24), new Vec3(24, -34.6, 24), Vec3.ZERO, 13.8, 1.99, 20f, 20f,
                false, 0f, false, false, true, true, true,
                java.util.EnumSet.of(baritone.process.combat.ThreatTrait.RANGED, baritone.process.combat.ThreatTrait.UNDEAD));
        assertFalse("shouldHoldCoverDuringRetreat MUST return false when coverInvalidatedByRecentHit=true so GoalRunAway escapes!",
                baritone.process.CombatProcess.shouldHoldCoverDuringRetreat(true, false, false, List.of(parabolicSkel173), 12.0, true));
        assertNotNull("After taking a parabolic arrow hit on this ledge, findImminentShieldTarget MUST pre-aim Shield at the drawing Skeleton even with los=false!",
                baritone.process.CombatProcess.findImminentShieldTarget(
                        List.of(parabolicSkel173), null, null, 11, false, 0, 94, 8.6f, true));
        assertNull("Without a recent ranged hit on this tile, occluded Skeleton behind solid wall still does NOT raise Shield!",
                baritone.process.CombatProcess.findImminentShieldTarget(
                        List.of(parabolicSkel173), null, null, 11, false, 0, 94, 8.6f, false));

        // 174. Eliminate 57% poke-hole depth truncation + mid-branch SULFUR_CAVES extension +
        //      sealed-cave mob poke-hole filter (exact h2 14:00-65:30 75:00 timeout fix!):
        assertTrue("Player arriving at 0.45 edge of poke station MUST precision-center before digging d=1..4!",
                baritone.process.DiamondLoopProcess.needsPokeStationCentering(0.05, 0.45));
        assertFalse("Centered player within +-0.20 of block center digs immediately!",
                baritone.process.DiamondLoopProcess.needsPokeStationCentering(-0.12, 0.15));
        assertFalse("Sealed-off cave mob 9 blocks above solid deepslate (los=false) MUST NOT shut down poke-holes!",
                baritone.process.DiamondLoopProcess.isPokeThreateningHostile(false, 9.5, 4.0, 8.5));
        assertTrue("Exposed Skeleton with LOS at 12m MUST pause poke-holes!",
                baritone.process.DiamondLoopProcess.isPokeThreateningHostile(true, 12.0, 12.0, 0.0));
        assertTrue("Close same-level mob at 5m MUST pause poke-holes!",
                baritone.process.DiamondLoopProcess.isPokeThreateningHostile(false, 5.2, 5.0, 1.0));
        int[] sulfurTorch = baritone.process.DiamondLoopProcess.resolveUndergroundTorchParams(
                baritone.api.process.IDiamondLoopProcess.Phase.MINE_IRON, true, true);
        assertEquals("Barren SULFUR_CAVES punch-through uses ultra-lean light=2!", 2, sulfurTorch[0]);
        assertEquals("Barren SULFUR_CAVES punch-through uses ultra-lean spacing=11!", 11, sulfurTorch[1]);
        baritone.process.diamond.SafeBranchMineController sulfurCtrl = new baritone.process.diamond.SafeBranchMineController();
        BlockPos sOrigin = new BlockPos(0, 16, 0);
        BlockPos sCur = sulfurCtrl.nextBranchWaypoint(sOrigin, 16, 10, 48, false, false); // hub (10,16,0)
        sCur = sulfurCtrl.nextBranchWaypoint(sCur, 16, 10, 48, false, false); // SIDE_BRANCH_OUT -> (10,16,8)
        for (int step = 8; step < 48; step += 8) {
            sCur = sulfurCtrl.nextBranchWaypoint(sCur, 16, 10, 48, false, false);
        }
        assertEquals("At dist=48 before entering sulfur, next waypoint is at Z=48!", 48, sCur.getZ());
        // Entering SULFUR_CAVES mid-branch (effectiveBranchLength=128) MUST extend straight to Z=56 instead of U-turning to X=20!
        BlockPos sExtended = sulfurCtrl.nextBranchWaypoint(sCur, 16, 10, 128, false, false);
        assertEquals("Mid-branch SULFUR_CAVES extension MUST keep pushing straight along X=10!", 10, sExtended.getX());
        assertEquals("Mid-branch SULFUR_CAVES extension MUST advance to Z=56 instead of U-turning at Z=48!", 56, sExtended.getZ());

        // 175. Never climb out of an underground return shaft straight into camping Dawn Desert
        //      Mounted Spear Camel Husks / Creepers, and allow open-sky staircase CombatProcess retreats
        //      to tunnel horizontally into the wall instead of walking up the stairs into an overhead threat
        //      (exact h3 20:00-20:11 Spear Camel Husk death fix!):
        assertTrue("Camel Husk at (917,67,115) overhead of underground player at (917,56,115) MUST trigger exit detour!",
                baritone.process.DiamondLoopProcess.isOverheadSurfaceExitThreat(true, 1.0, 11.0));
        assertFalse("Distant mob 25m away horizontally does NOT block surface exit!",
                baritone.process.DiamondLoopProcess.isOverheadSurfaceExitThreat(true, 25.0, 10.0));
        BlockPos safeDetour175 = baritone.process.DiamondLoopProcess.computeSafeUndergroundExitDetour(
                new BlockPos(916, 59, 112), List.of(new Vec3(917.5, 67.0, 115.5)), 62);
        assertNotNull(safeDetour175);
        assertTrue("Underground exit detour MUST keep Y <= 59 (never climbing toward Y=67 Husk)!",
                safeDetour175.getY() <= 59);
        assertTrue("Underground exit detour MUST move >= 20 blocks horizontally AWAY from (917,67,115)!",
                Math.hypot(safeDetour175.getX() - 917.5, safeDetour175.getZ() - 115.5) >= 24.0);
        assertTrue("Open-sky staircase retreat walking UP into overhead Camel Husk MUST be treated as physically cornered so we tunnel horizontally into solid wall!",
                baritone.process.CombatProcess.isPhysicallyCorneredInTunnel(false, false, true, false, false, true));
        assertFalse("Open-sky flat surface retreat without overhead trap does NOT falsely trigger wall tunneling!",
                baritone.process.CombatProcess.isPhysicallyCorneredInTunnel(false, false, true, false, false, false));

        // 176. Near-surface scoping for overhead exit detour + deep deepslate mid-descent food-climb suppression
        //      (exact h3 04:30-08:10 water-bob cancel & 59:30-74:00 Y=-25 food-climb timeout fix!):
        assertFalse("Deep cave mob at Y=5 above player at Y=-11 MUST NOT trigger surface-exit underground detour!",
                baritone.process.DiamondLoopProcess.isOverheadSurfaceExitThreat(true, -11, false, 4.0, 16.0));
        assertTrue("Surface Camel Husk at Y=67 above player at Y=56 MUST still trigger surface-exit underground detour!",
                baritone.process.DiamondLoopProcess.isOverheadSurfaceExitThreat(true, 56, true, 1.0, 11.0));
        assertTrue("Already committed to deepslate descent at Y=-25 on Hard Mode with food=13, 44 torches & 109 planks MUST finish descending instead of wasting 15 min climbing 108 blocks!",
                DiamondLoopPlanner.shouldSuppressLateDeepFoodClimb(true, false, -25, -56, false, 13, true, false, 4, 44, 109));

        // 177. Suppress pointless 16-min Y=-56 Hard-Mode food climbs when already carrying ample torches
        //      (>= 16 pre-sword or >= 24 with food >= 13) even if woodPlanks == 30 (exact h3 59:35 fix!):
        assertTrue("At Y=-52 on Hard Mode with 43 torches, 30 planks, food=15 (pre-Diamond Sword), MUST stay mining diamonds instead of climbing 120 blocks!",
                DiamondLoopPlanner.shouldSuppressLateDeepFoodClimb(true, false, -52, -56, false, 15, true, false, 4, 43, 30));
        assertTrue("At Y=-56 on Hard Mode with 28 torches & food=14 (70+ min flat-mining endurance!), MUST stay mining diamonds!",
                DiamondLoopPlanner.shouldSuppressLateDeepFoodClimb(true, false, -56, -56, false, 14, true, true, 3, 28, 30));

        // 178. Prevent 14-minute 1-block surface-notch ping-pong (GATHER_WOOD <-> RETURN_TO_SURFACE) at Y=62
        //      when already on surface stepping through a 3-walled sky-lit notch/step-up (exact h3 39:40-56:00 fix!):
        assertTrue("Already on surface (prev=true) stepping through 3-walled Y=62 sky-lit notch MUST stay on surface!",
                baritone.process.DiamondLoopProcess.evaluateSurfaceState(true, 62, true, true, true, 15, 3));
        assertTrue("Already on surface (prev=true) stepping under bright 1-block overhang beside sky at Y=62 MUST stay on surface!",
                baritone.process.DiamondLoopProcess.evaluateSurfaceState(true, 62, true, false, true, 12, 3));
        assertFalse("Completely enclosed 4-walled 1x1 hole at Y=62 MUST still return false so we climb out!",
                baritone.process.DiamondLoopProcess.evaluateSurfaceState(true, 62, true, true, false, 15, 4));
        assertFalse("Emerging from underground (prev=false) inside a 3-walled Y=62 pit MUST still stay underground until stepping out!",
                baritone.process.DiamondLoopProcess.evaluateSurfaceState(false, 62, true, true, true, 15, 3));

        // 179. Close the food=11..12 deep-climb hole when carrying >= 24 torches on Hard Mode, and
        //      never walk back to collect mob drops in DEFEND mode at <= 13 HP (exact h3 64:00-70:01 fix!):
        assertTrue("At Y=-56 on Hard Mode with 39 torches & food=12 (2/4 Diamond Armor), MUST stay mining diamonds instead of climbing into Y=17 monster caves!",
                DiamondLoopPlanner.shouldSuppressLateDeepFoodClimb(true, false, -56, -56, false, 12, true, true, 2, 39, 44));
        assertTrue("DEFEND mode at 10.7 HP MUST skip loot collection instead of walking back into a dark cavern for Rotten Flesh!",
                baritone.process.CombatProcess.shouldSkipDefendLootCollection(baritone.api.process.ICombatProcess.CombatMode.DEFEND, 10.7f));
        assertFalse("HUNT mode (gathering food!) still collects animal drops normally!",
                baritone.process.CombatProcess.shouldSkipDefendLootCollection(baritone.api.process.ICombatProcess.CombatMode.HUNT, 10.7f));

        // 180. Enforce vertical reach envelope in WorkstationSession.findNearbyWorkstations and prefer
        //      placing a portable workstation over trekking >12 blocks or >4 blocks vertically (exact h4
        //      59:30 Y=-54 -> Y=+93 surface crafting-table climb fix!):
        int maxVert32 = baritone.process.craft.WorkstationSession.defaultMaxVerticalSearchDist(32);
        assertTrue("Default vertical workstation envelope for radius 32 must be bounded (6..12)!",
                maxVert32 >= 6 && maxVert32 <= 12);
        assertFalse("Surface crafting table 147 blocks straight up at (-579,93,19) from (-612,-54,-9) MUST be rejected!",
                baritone.process.craft.WorkstationSession.isWorkstationWithinReachEnvelope(
                        new BlockPos(-612, -54, -9), new BlockPos(-579, 93, 19), 64, maxVert32));
        assertTrue("Nearby crafting table on the same branch level (-608,-54,-11) MUST be accepted!",
                baritone.process.craft.WorkstationSession.isWorkstationWithinReachEnvelope(
                        new BlockPos(-612, -54, -9), new BlockPos(-608, -54, -11), 32, maxVert32));
        assertTrue("When carrying a portable crafting table, prefer placing locally instead of trekking 20 blocks!",
                baritone.process.craft.WorkstationSession.shouldPreferPlacingPortableWorkstation(
                        true, true, new BlockPos(-612, -54, -9), new BlockPos(-592, -54, -9)));
        assertTrue("When carrying a portable crafting table, prefer placing locally instead of climbing 7 blocks vertically!",
                baritone.process.craft.WorkstationSession.shouldPreferPlacingPortableWorkstation(
                        true, true, new BlockPos(-612, -54, -9), new BlockPos(-610, -47, -9)));
        assertFalse("When an existing crafting table is already right beside us (3 blocks, dy=0), reuse it!",
                baritone.process.craft.WorkstationSession.shouldPreferPlacingPortableWorkstation(
                        true, true, new BlockPos(-612, -54, -9), new BlockPos(-609, -54, -9)));
        assertFalse("When NOT carrying a portable workstation, do NOT prefer placement over a reachable world table!",
                baritone.process.craft.WorkstationSession.shouldPreferPlacingPortableWorkstation(
                        true, false, new BlockPos(-612, -54, -9), new BlockPos(-592, -54, -9)));

        // 181. Fix h3 19:48 Hard-mode cavern Creeper death:
        //      (a) Elevated Creeper (player Y=18, Creeper Y=19) MUST place blast shield ON TOP of the
        //          Y=18 stone step at primary.above() (Y=19), NEVER treat the low Y=18 floor step as shielded!
        var elevCreeperWorld = new baritone.pathing.calc.InMemoryTestWorld();
        elevCreeperWorld.fillBox(365, 17, -166, 372, 17, -164, Blocks.STONE.defaultBlockState());
        elevCreeperWorld.fillBox(368, 18, -166, 372, 18, -164, Blocks.STONE.defaultBlockState()); // Y=18 ledge step
        BlockPos elevShieldPos = baritone.process.human.SafetyRetreatProcess.findBlastShieldBlockPos(
                new BlockPos(367, 18, -165),
                new Vec3(367.5, 18.0, -164.5),
                new Vec3(370.5, 19.0, -164.5),
                elevCreeperWorld.toBsi()
        );
        assertEquals("Elevated Creeper at Y=19 MUST place blast shield at (368,19,-165) on top of the Y=18 stone step!",
                new BlockPos(368, 19, -165), elevShieldPos);
        //      (b) NEVER trigger slow solid-stone retreat tunneling (GoalBlock) while ANY Creeper is <= 8.5m!
        baritone.process.combat.TargetSnapshot closeCreeperSnap = new baritone.process.combat.TargetSnapshot(
                901, new Vec3(370.5, 19.0, -164.5), new Vec3(370.5, 19.8, -164.5), Vec3.ZERO,
                3.16, 1.7, 20.0f, 20.0f, true, 0.0f, false, false, true, false, false,
                java.util.EnumSet.of(baritone.process.combat.ThreatTrait.EXPLOSIVE));
        assertTrue("Approaching Creeper at 3.16m MUST block slow solid-wall retreat tunneling!",
                baritone.process.CombatProcess.hasCloseCreeperBlockingTunneling(List.of(closeCreeperSnap)));
        assertFalse("shouldTriggerRetreatTunneling MUST return false when a Creeper is within 8.5m!",
                baritone.process.CombatProcess.shouldTriggerRetreatTunneling(false, true, false, false, true));
        //      (c) Never drop wall-climbing Spiders or active retreat threats just because they stepped 2 blocks down!
        assertFalse("Wall-climbing Spider 2 blocks below player MUST NOT be dropped from threats!",
                baritone.process.CombatProcess.shouldIgnoreLowerElevationMeleeThreat(
                        false, false, false, false, false, true, 16.0, 18.0, 64.0));
        assertFalse("Active retreating threat 2 blocks below player MUST NOT be dropped (prevents GoalComposite flip-flop)!",
                baritone.process.CombatProcess.shouldIgnoreLowerElevationMeleeThreat(
                        false, false, false, true, false, false, 16.0, 18.0, 64.0));
        assertTrue("Idle non-climbing Zombie stuck 3 blocks down a pit at 8m is still safely ignored!",
                baritone.process.CombatProcess.shouldIgnoreLowerElevationMeleeThreat(
                        false, false, false, false, false, false, 15.0, 18.0, 64.0));
        //      (d) Reserve >= 14 planks for Shield + Iron smelt + Pickaxe when batch-smelting early charcoal!
        int shieldSafeBatch = DiamondLoopPlanner.computeSafeCharcoalBatch(18, 0, 0, 12, 3, 14);
        assertEquals("With 18 logs (72p) and 14p Shield reserve, charcoal batch caps at 10 (40 torches + 18p left for Shield+Pick+Smelt)!",
                10, shieldSafeBatch);

        // 182. NEVER deadlock melee swings waiting for an impossible falling crit while swimming in
        //      water/lava, knocked airborne (hurtTime > 0), fighting Baby Zombies/Spiders, packs, or <= 12 HP
        //      (exact h3 39:03-39:07 Y=63 river Zombie 6-hit zero-swing death fix!):
        assertFalse("Swimming in water (!onGround) MUST NEVER wait for a falling crit (vanilla forbids water crits)!",
                baritone.process.combat.CombatExecutor.shouldWaitForFallingCrit(
                        true, false, true, false, false, false, 1, 20.0f, 0));
        assertFalse("Knocked into mid-air by a mob hit (hurtTime > 0) MUST swing immediately instead of waiting to fall!",
                baritone.process.combat.CombatExecutor.shouldWaitForFallingCrit(
                        true, false, false, false, false, false, 1, 16.5f, 8));
        assertFalse("Fighting a Baby Zombie / Spider MUST NEVER delay swings waiting for a falling crit!",
                baritone.process.combat.CombatExecutor.shouldWaitForFallingCrit(
                        true, false, false, false, true, false, 1, 20.0f, 0));
        assertFalse("At <= 12 HP or vs multiple hostiles, NEVER delay melee swings for a crit!",
                baritone.process.combat.CombatExecutor.shouldWaitForFallingCrit(
                        true, false, false, false, false, false, 1, 11.5f, 0));
        assertTrue("Clean 1v1 intentional dry-land jump crit at full HP with hurtTime=0 STILL waits 1-3 ticks to fall!",
                baritone.process.combat.CombatExecutor.shouldWaitForFallingCrit(
                        true, false, false, false, false, false, 1, 20.0f, 0));
    }
}
