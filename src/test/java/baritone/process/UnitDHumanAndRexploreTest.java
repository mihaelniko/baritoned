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

package baritone.process;

import baritone.TestBootstrap;
import baritone.api.pathing.calc.IPath;
import baritone.api.pathing.goals.GoalBlock;
import baritone.api.utils.BetterBlockPos;
import baritone.api.utils.PathCalculationResult;
import baritone.api.utils.Rotation;
import baritone.behavior.LookBehavior;
import baritone.behavior.human.HumanGlanceController;
import baritone.behavior.human.HumanVision;
import baritone.pathing.calc.AStarPathFinder;
import baritone.pathing.calc.InMemoryTestWorld;
import baritone.process.explorer.BranchMinePlanner;
import baritone.process.explorer.CaveFrontierTracker;
import baritone.process.explorer.NaturalTerrainCalculationContext;
import baritone.process.explorer.SurfaceRoamStrategy;
import baritone.process.explorer.VisibleVeinMiner;
import baritone.process.human.AutoEatProcess;
import baritone.process.human.AutoTorchProcess;
import baritone.process.human.SafetyRetreatProcess;
import baritone.utils.BlockStateInterface;
import baritone.utils.pathing.Favoring;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.*;

import static org.junit.Assert.*;

/**
 * Unit tests for Sub-Project 5 Unit D: Global #human layer (HumanVision, HumanGlanceController,
 * aim-convergence tolerance, SafetyRetreatProcess, AutoEatProcess, AutoTorchProcess) and
 * RealisticExplorerProcess (NaturalTerrainCalculationContext, CaveFrontierTracker,
 * BranchMinePlanner, SurfaceRoamStrategy, VisibleVeinMiner).
 */
public class UnitDHumanAndRexploreTest {

    @BeforeClass
    public static void bootstrap() {
        TestBootstrap.init();
    }

    @Test
    public void humanVisionEnforcesFovLightLineOfSightAndReactionDelay() {
        // Player at origin looking South (yaw=0 -> +Z, pitch=0)
        Rotation lookSouth = new Rotation(0.0f, 0.0f);
        Vec3 eye = new Vec3(0.5, 65.62, 0.5);

        assertTrue(HumanVision.isWithinFov(lookSouth, eye, new Vec3(0.5, 65.62, 10.5), 110.0, 75.0));
        assertFalse("Target behind player must be outside FOV",
                HumanVision.isWithinFov(lookSouth, eye, new Vec3(0.5, 65.62, -10.5), 110.0, 75.0));
        assertFalse("Target 80 deg sideways must be outside 110 deg FOV",
                HumanVision.isWithinFov(lookSouth, eye, new Vec3(10.5, 65.62, 2.0), 110.0, 75.0));

        // Light gating
        assertFalse(HumanVision.isLightSufficient(0, 0, false, false, 1));
        assertTrue(HumanVision.isLightSufficient(0, 0, true, false, 1));
        assertTrue(HumanVision.isLightSufficient(0, 0, false, true, 1));
        assertTrue(HumanVision.isLightSufficient(5, 0, false, false, 1));

        // Voxel line-of-sight against InMemoryTestWorld
        InMemoryTestWorld world = new InMemoryTestWorld();
        BlockPos target = new BlockPos(0, 65, 8);
        world.set(0, 65, 8, Blocks.DIAMOND_ORE.defaultBlockState());
        BlockStateInterface bsi = world.toBsi();
        assertTrue(HumanVision.hasLineOfSight(bsi, eye, new Vec3(0.5, 65.5, 8.5), target));

        // Put solid stone wall in between -> LOS blocked
        world.set(0, 65, 4, Blocks.STONE.defaultBlockState());
        assertFalse(HumanVision.hasLineOfSight(bsi, eye, new Vec3(0.5, 65.5, 8.5), target));

        // Reaction-delay buffer
        HumanVision vision = new HumanVision();
        long key = target.asLong();
        assertFalse(vision.observeAndCheckReacted(key, 100L, 5));
        assertFalse(vision.observeAndCheckReacted(key, 104L, 5));
        assertTrue(vision.observeAndCheckReacted(key, 105L, 5));
        vision.pruneStale(250L, 100L);
        assertEquals(0, vision.trackedCount());
    }

    @Test
    public void humanGlanceControllerAndAimConvergenceGatingWorkDeterministically() {
        HumanGlanceController g1 = new HumanGlanceController(42L);
        HumanGlanceController g2 = new HumanGlanceController(42L);
        Rotation heading = new Rotation(90.0f, 0.0f);

        boolean sawGlance = false;
        for (long t = 0; t < 120; t++) {
            Rotation r1 = g1.applyGlance(heading, t, true);
            Rotation r2 = g2.applyGlance(heading, t, true);
            assertEquals(r1.getYaw(), r2.getYaw(), 1e-5f);
            assertEquals(r1.getPitch(), r2.getPitch(), 1e-5f);
            assertTrue(Math.abs(r1.getYaw() - heading.getYaw()) <= 25.0f);
            if (Math.abs(r1.getYaw() - heading.getYaw()) > 0.5f) {
                sawGlance = true;
            }
        }
        assertTrue("Expected at least one idle curiosity glance over 120 ticks", sawGlance);

        // Suppressed during interaction
        Rotation suppressed = g1.applyGlance(heading, 50L, false);
        assertEquals(heading.getYaw(), suppressed.getYaw(), 1e-6f);
        assertEquals(heading.getPitch(), suppressed.getPitch(), 1e-6f);

        // Shortest-arc ±180° aim-convergence check
        assertTrue(LookBehavior.isWithinTolerance(new Rotation(179.0f, 0.0f), new Rotation(-179.0f, 1.0f), 5.0));
        assertFalse(LookBehavior.isWithinTolerance(new Rotation(0.0f, 0.0f), new Rotation(20.0f, 0.0f), 6.0));
    }

    @Test
    public void survivalReflexPureEvaluatorsWorkAccurately() {
        // 1. SafetyRetreatProcess threat scoring
        List<SafetyRetreatProcess.ThreatSample> farZombie = List.of(
                new SafetyRetreatProcess.ThreatSample(new BlockPos(12, 64, 0), 144.0, 1.0)
        );
        // Full health + far single zombie -> no retreat
        assertTrue(SafetyRetreatProcess.evaluateRetreatThreats(farZombie, 20.0f, 20.0f, 8.0f, false).isEmpty());
        // Low health + close zombie -> retreat!
        List<SafetyRetreatProcess.ThreatSample> closeZombie = List.of(
                new SafetyRetreatProcess.ThreatSample(new BlockPos(5, 64, 0), 25.0, 1.0)
        );
        assertTrue(SafetyRetreatProcess.evaluateRetreatThreats(closeZombie, 6.0f, 20.0f, 8.0f, false).isPresent());
        // Close Creeper (weight 2.5 at dist 3 -> score 0.83) triggers retreat even at full health!
        List<SafetyRetreatProcess.ThreatSample> closeCreeper = List.of(
                new SafetyRetreatProcess.ThreatSample(new BlockPos(3, 64, 0), 9.0, 2.5)
        );
        assertTrue(SafetyRetreatProcess.evaluateRetreatThreats(closeCreeper, 20.0f, 20.0f, 8.0f, false).isPresent());

        // 2. AutoEatProcess FoodSelector skips harmful foods (rotten flesh / spider eye / chorus fruit)
        List<ItemStack> inv = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        inv.set(0, new ItemStack(Items.ROTTEN_FLESH, 16));
        inv.set(1, new ItemStack(Items.CHORUS_FRUIT, 8));
        inv.set(2, new ItemStack(Items.SPIDER_EYE, 4));
        inv.set(3, new ItemStack(Items.COOKED_BEEF, 8));
        assertEquals(3, AutoEatProcess.selectBestFoodSlot(inv, ItemStack.EMPTY, 12));

        // Only rotten flesh left: rejected at food=12, accepted in emergency starvation food=3!
        inv.set(3, ItemStack.EMPTY);
        assertEquals(-1, AutoEatProcess.selectBestFoodSlot(inv, ItemStack.EMPTY, 12));
        assertEquals(0, AutoEatProcess.selectBestFoodSlot(inv, ItemStack.EMPTY, 3));

        // 3. AutoTorchProcess light, spacing & surface placement (including MC 26.3 Copper Torch)
        assertTrue(AutoTorchProcess.isLightTorch(new ItemStack(Items.TORCH)));
        assertTrue(AutoTorchProcess.isLightTorch(new ItemStack(Items.SOUL_TORCH)));
        assertTrue(AutoTorchProcess.isLightTorch(new ItemStack(Items.COPPER_TORCH)));
        assertFalse(AutoTorchProcess.isLightTorch(new ItemStack(Items.REDSTONE_TORCH)));

        BlockPos feet = new BlockPos(10, 20, 10);
        assertTrue(AutoTorchProcess.shouldPlaceTorch(2, 0, 4, feet, new BlockPos(0, 20, 10), 7));
        assertFalse(AutoTorchProcess.shouldPlaceTorch(2, 0, 4, feet, new BlockPos(8, 20, 10), 7));
        assertFalse(AutoTorchProcess.shouldPlaceTorch(2, 12, 4, feet, null, 7));

        InMemoryTestWorld cave = new InMemoryTestWorld();
        cave.fillFloor(8, 12, 19, 8, 12, Blocks.STONE.defaultBlockState());
        Optional<AutoTorchProcess.TorchPlacement> spot = AutoTorchProcess.findPlacementSpot(cave.toBsi(), feet);
        assertTrue(spot.isPresent());
        assertEquals(Direction.UP, spot.get().againstFace);
        assertEquals(feet, spot.get().placeAt);
    }

    @Test
    public void realisticExplorerModulesPreferNaturalCorridorsAndNonXrayVisibleOres() {
        // 1. NaturalTerrainCalculationContext prefers open curving cave corridor over digging straight through stone
        InMemoryTestWorld world = new InMemoryTestWorld(Blocks.STONE.defaultBlockState());
        // Carve L-shaped open cave corridor: (0,0)->(0,4)->(6,4)->(6,0) at y=20..21 with stone floor at y=19
        for (int z = 0; z <= 4; z++) {
            world.set(0, 20, z, Blocks.AIR.defaultBlockState());
            world.set(0, 21, z, Blocks.AIR.defaultBlockState());
            world.set(6, 20, z, Blocks.AIR.defaultBlockState());
            world.set(6, 21, z, Blocks.AIR.defaultBlockState());
        }
        for (int x = 0; x <= 6; x++) {
            world.set(x, 20, 4, Blocks.AIR.defaultBlockState());
            world.set(x, 21, 4, Blocks.AIR.defaultBlockState());
        }
        NaturalTerrainCalculationContext naturalCtx = new NaturalTerrainCalculationContext(
                world.toBsi(), InMemoryTestWorld.fakeToolSet(), false, Collections.emptySet()
        );
        AStarPathFinder pf = new AStarPathFinder(
                new BetterBlockPos(0, 20, 0),
                0, 20, 0,
                new GoalBlock(6, 20, 0),
                new Favoring(null, naturalCtx),
                naturalCtx
        );
        PathCalculationResult res = pf.calculate(2000L, 4000L);
        assertTrue(res.getPath().isPresent());
        IPath path = res.getPath().get();
        // Verify path walked around through the open cave (never broke the stone wall at x=3, z=0)
        boolean brokeCenterWall = path.positions().stream().anyMatch(p -> p.x == 3 && p.z == 0);
        assertFalse("NaturalTerrainCalculationContext should walk open corridor instead of tunneling straight wall", brokeCenterWall);

        // 2. CaveFrontierTracker discovers visible unvisited corridor ahead
        CaveFrontierTracker tracker = new CaveFrontierTracker();
        InMemoryTestWorld tunnel = new InMemoryTestWorld(Blocks.STONE.defaultBlockState());
        for (int x = 0; x <= 14; x++) {
            for (int z = -1; z <= 1; z++) {
                tunnel.set(x, 20, z, Blocks.AIR.defaultBlockState());
                tunnel.set(x, 21, z, Blocks.AIR.defaultBlockState());
            }
        }
        Optional<BlockPos> frontier = tracker.findNextFrontier(tunnel.toBsi(), new BlockPos(0, 20, 0), 1.0, 0.0, 16);
        assertTrue(frontier.isPresent());
        assertTrue("Frontier should advance down the open +X tunnel", frontier.get().getX() >= 5);

        // 3. VisibleVeinMiner spots exposed ore in FOV after reaction delay, NEVER hidden wall ore
        tunnel.set(6, 21, 0, Blocks.DIAMOND_ORE.defaultBlockState()); // exposed in tunnel ahead (+X -> yaw=-90)
        tunnel.set(6, 21, 3, Blocks.DIAMOND_ORE.defaultBlockState()); // buried behind solid stone wall!
        VisibleVeinMiner veinMiner = new VisibleVeinMiner();
        Rotation lookEast = new Rotation(-90.0f, 0.0f);
        // Before reaction delay -> empty
        assertTrue(veinMiner.updateSpottedVein(tunnel.toBsi(), new BlockPos(1, 20, 0), lookEast, 10L, 10, 110.0, 1, false, 4, p -> 10).isEmpty());
        // After reaction delay -> spots exposed (6,21,0) ONLY, never buried (6,21,3)
        List<BlockPos> spotted = veinMiner.updateSpottedVein(tunnel.toBsi(), new BlockPos(1, 20, 0), lookEast, 15L, 10, 110.0, 1, false, 4, p -> 10);
        assertEquals(Collections.singletonList(new BlockPos(6, 21, 0)), spotted);

        // 4. BranchMinePlanner alternates left/right side branches cleanly
        BranchMinePlanner branch = new BranchMinePlanner(new BlockPos(0, -59, 0), -59, 4, 12);
        assertEquals(new BlockPos(4, -59, 0), branch.currentWaypoint());
        assertEquals(new BlockPos(4, -59, 12), branch.advanceWaypoint()); // right branch
        assertEquals(new BlockPos(4, -59, 0), branch.advanceWaypoint());  // return to gallery
        assertEquals(new BlockPos(8, -59, 0), branch.advanceWaypoint());  // advance gallery
        assertEquals(new BlockPos(8, -59, -12), branch.advanceWaypoint()); // left branch

        // 5. SurfaceRoamStrategy detects visible cave entrance with solid roof
        InMemoryTestWorld surface = new InMemoryTestWorld();
        surface.fillFloor(-10, 20, 63, -10, 20, Blocks.GRASS_BLOCK.defaultBlockState());
        // Cave overhang roof at x=8..12, y=67, z=-2..2
        surface.fillBox(8, 67, -2, 12, 68, 2, Blocks.STONE.defaultBlockState());
        Optional<BlockPos> caveMouth = SurfaceRoamStrategy.detectVisibleCaveEntrance(surface.toBsi(), new BlockPos(0, 64, 0), 14);
        assertTrue("Expected visible cave overhang to be detected", caveMouth.isPresent());
        assertTrue(caveMouth.get().getX() >= 8);
    }

    @Test
    public void visibleVeinMinerSpotsFlushWallOreInOneWideTunnelWithRealisticSolidZeroLight() {
        InMemoryTestWorld narrow = new InMemoryTestWorld(Blocks.STONE.defaultBlockState());
        for (int x = 0; x <= 8; x++) {
            narrow.set(x, 20, 0, Blocks.AIR.defaultBlockState());
            narrow.set(x, 21, 0, Blocks.AIR.defaultBlockState());
        }
        // Flush wall diamond ore on north wall (z=-1), plus hidden buried ore at z=3
        BlockPos wallOre = new BlockPos(5, 21, -1);
        BlockPos buriedOre = new BlockPos(3, 21, 3);
        narrow.set(wallOre.getX(), wallOre.getY(), wallOre.getZ(), Blocks.DIAMOND_ORE.defaultBlockState());
        narrow.set(buriedOre.getX(), buriedOre.getY(), buriedOre.getZ(), Blocks.DIAMOND_ORE.defaultBlockState());

        // Realistic Minecraft lighting: solid blocks report 0 brightness; exposed air hallway has torch light 12
        VisibleVeinMiner.LightSampler realisticLight = pos -> narrow.toBsi().get0(pos).isAir() ? 12 : 0;

        VisibleVeinMiner miner = new VisibleVeinMiner();
        Rotation lookEast = new Rotation(-90.0f, 0.0f);
        assertTrue(miner.updateSpottedVein(narrow.toBsi(), new BlockPos(0, 20, 0), lookEast, 1L, 10, 110.0, 2, false, 4, realisticLight).isEmpty());
        List<BlockPos> spotted = miner.updateSpottedVein(narrow.toBsi(), new BlockPos(0, 20, 0), lookEast, 6L, 10, 110.0, 2, false, 4, realisticLight);
        assertEquals(Collections.singletonList(wallOre), spotted);
    }
}
