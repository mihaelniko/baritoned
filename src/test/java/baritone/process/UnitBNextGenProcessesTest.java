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
import baritone.process.explore.SwathFrontierPlanner;
import baritone.process.farm.FarmCropHelper;
import baritone.process.follow.VelocityPredictor;
import baritone.process.mine.OreVeinClusterer;
import baritone.process.mine.StripMinePlanner;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.phys.Vec3;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.*;

import static org.junit.Assert.*;

/**
 * Unit tests for Sub-Project 5 Unit B: MineProcess vein clustering / strip lattice / boundary shell,
 * FarmProcess modern 26.3 crops / forestry / serpentine sweep, ExploreProcess swath frontier,
 * and FollowProcess velocity prediction / heading-relative offsets / standoff kiting.
 */
public class UnitBNextGenProcessesTest {

    @BeforeClass
    public static void bootstrap() {
        TestBootstrap.init();
    }

    @Test
    public void oreVeinClustererGroups26ConnectedVeinsOrders2OptAndBlacklistsWholeVein() {
        List<BlockPos> ores = Arrays.asList(
                // Vein A (diagonal 26-connected at x=10)
                new BlockPos(10, -58, 0),
                new BlockPos(11, -57, 1),
                new BlockPos(12, -58, 1),
                // Vein B (farther at x=40)
                new BlockPos(40, -58, 0),
                new BlockPos(40, -57, 0),
                // Vein C (medium at x=22, z=2)
                new BlockPos(22, -58, 2)
        );

        List<OreVeinClusterer.Vein> veins = OreVeinClusterer.cluster(ores);
        assertEquals(3, veins.size());

        List<OreVeinClusterer.Vein> ordered = OreVeinClusterer.orderVeins2Opt(veins, new BlockPos(0, -58, 0));
        assertEquals(3, ordered.size());
        assertEquals(3, ordered.get(0).blocks.size()); // Vein A closest
        assertEquals(1, ordered.get(1).blocks.size()); // Vein C middle
        assertEquals(2, ordered.get(2).blocks.size()); // Vein B farthest

        // Compact goal targets include all 3 blocks of active Vein A + 1 entry block each for Vein C & B = 5
        List<BlockPos> goals = OreVeinClusterer.selectGoalTargets(ores, new BlockPos(0, -58, 0), 16);
        assertEquals(5, goals.size());

        // Blacklisting one block of Vein A extracts all 3 connected blocks
        List<BlockPos> extracted = OreVeinClusterer.extractConnectedVein(new BlockPos(10, -58, 0), ores);
        assertEquals(3, extracted.size());
        assertTrue(extracted.contains(new BlockPos(12, -58, 1)));
    }

    @Test
    public void stripMinePlannerSelectsOptimalYAdvancesParallelLanesAndScansBoundaryShell() {
        assertEquals(-59, StripMinePlanner.optimalTargetY(List.of(Blocks.DEEPSLATE_DIAMOND_ORE), 11));
        assertEquals(15, StripMinePlanner.optimalTargetY(List.of(Blocks.ANCIENT_DEBRIS), -59));
        assertEquals(0, StripMinePlanner.optimalTargetY(List.of(Blocks.LAPIS_ORE), -59));
        assertEquals(16, StripMinePlanner.optimalTargetY(List.of(Blocks.IRON_ORE), -59));
        assertEquals(42, StripMinePlanner.optimalTargetY(List.of(Blocks.STONE), 42));

        StripMinePlanner planner = new StripMinePlanner(new BlockPos(0, -59, 0), -59, 3, 24);
        BlockPos wp0 = planner.currentWaypoint();
        assertEquals(new BlockPos(24, -59, 0), wp0);

        // Reaching wp0 shifts to next lane z=+3
        BlockPos wp1 = planner.advanceIfReached(new BlockPos(23, -59, 0));
        assertEquals(new BlockPos(24, -59, 3), wp1);

        // Next segment returns along x=0 at z=+3
        BlockPos wp2 = planner.advanceWaypoint();
        assertEquals(new BlockPos(0, -59, 3), wp2);

        // Incremental boundary shell for radius=10 (21x21x21 = 9261 full cube vs 1-block step = 21*21 = 441)
        List<BlockPos> full = new ArrayList<>();
        int fullCount = StripMinePlanner.visitBoundaryShell(null, new BlockPos(0, 0, 0), 10, full::add);
        assertEquals(21 * 21 * 21, fullCount);

        List<BlockPos> delta = new ArrayList<>();
        int stepCount = StripMinePlanner.visitBoundaryShell(new BlockPos(0, 0, 0), new BlockPos(1, 0, 0), 10, delta::add);
        assertEquals(21 * 21, stepCount);
        for (BlockPos p : delta) {
            assertEquals(11, p.getX());
        }
    }

    @Test
    public void farmCropHelperClassifiesModern263CropsHoesAndSerpentineOrder() {
        // Sweet berry bush: mature right-click harvest, immature none
        BlockState ripeBerry = Blocks.SWEET_BERRY_BUSH.defaultBlockState().setValue(SweetBerryBushBlock.AGE, 3);
        BlockState youngBerry = Blocks.SWEET_BERRY_BUSH.defaultBlockState().setValue(SweetBerryBushBlock.AGE, 1);
        assertEquals(FarmCropHelper.ActionKind.RIGHT_CLICK_HARVEST,
                FarmCropHelper.classifyHarvest(ripeBerry, Blocks.GRASS_BLOCK.defaultBlockState(), true, true));
        assertEquals(FarmCropHelper.ActionKind.NONE,
                FarmCropHelper.classifyHarvest(youngBerry, Blocks.GRASS_BLOCK.defaultBlockState(), true, true));

        // Glow berries (CaveVines)
        BlockState glowVine = Blocks.CAVE_VINES.defaultBlockState().setValue(CaveVines.BERRIES, true);
        assertEquals(FarmCropHelper.ActionKind.RIGHT_CLICK_HARVEST,
                FarmCropHelper.classifyHarvest(glowVine, Blocks.AIR.defaultBlockState(), true, true));

        // Torchflower & Pitcher crop
        assertEquals(FarmCropHelper.ActionKind.BREAK,
                FarmCropHelper.classifyHarvest(Blocks.TORCHFLOWER.defaultBlockState(), Blocks.FARMLAND.defaultBlockState(), true, true));
        BlockState ripePitcherLower = Blocks.PITCHER_CROP.defaultBlockState()
                .setValue(PitcherCropBlock.AGE, PitcherCropBlock.MAX_AGE)
                .setValue(PitcherCropBlock.HALF, DoubleBlockHalf.LOWER);
        BlockState ripePitcherUpper = Blocks.PITCHER_CROP.defaultBlockState()
                .setValue(PitcherCropBlock.AGE, PitcherCropBlock.MAX_AGE)
                .setValue(PitcherCropBlock.HALF, DoubleBlockHalf.UPPER);
        assertEquals(FarmCropHelper.ActionKind.BREAK,
                FarmCropHelper.classifyHarvest(ripePitcherLower, Blocks.FARMLAND.defaultBlockState(), true, true));
        assertEquals(FarmCropHelper.ActionKind.NONE,
                FarmCropHelper.classifyHarvest(ripePitcherUpper, ripePitcherLower, true, true));

        // Kelp respects replantCrops (preserve bottom kelp stem)
        assertEquals(FarmCropHelper.ActionKind.NONE,
                FarmCropHelper.classifyHarvest(Blocks.KELP.defaultBlockState(), Blocks.SAND.defaultBlockState(), true, true));
        assertEquals(FarmCropHelper.ActionKind.BREAK,
                FarmCropHelper.classifyHarvest(Blocks.KELP.defaultBlockState(), Blocks.KELP_PLANT.defaultBlockState(), true, true));

        // Hoes (including MC 26.3 Copper Hoe) & Pale Oak sapling mapping
        assertTrue(FarmCropHelper.isHoe(new ItemStack(Items.COPPER_HOE)));
        assertTrue(FarmCropHelper.isHoe(new ItemStack(Items.DIAMOND_HOE)));
        assertFalse(FarmCropHelper.isHoe(new ItemStack(Items.DIAMOND_PICKAXE)));
        assertEquals(Items.PALE_OAK_SAPLING, FarmCropHelper.saplingForLog(Blocks.PALE_OAK_LOG));
        assertEquals(Items.TORCHFLOWER_SEEDS, FarmCropHelper.seedForCrop(Blocks.TORCHFLOWER));

        // Serpentine ordering alternates X direction across Z rows
        List<BlockPos> grid = Arrays.asList(
                new BlockPos(0, 64, 0), new BlockPos(2, 64, 0),
                new BlockPos(0, 64, 1), new BlockPos(2, 64, 1)
        );
        List<BlockPos> ordered = FarmCropHelper.orderSerpentine(grid, new BlockPos(0, 64, 0), 1);
        assertEquals(new BlockPos(0, 64, 0), ordered.get(0));
        assertEquals(new BlockPos(2, 64, 0), ordered.get(1));
        assertEquals(new BlockPos(2, 64, 1), ordered.get(2)); // reversed on row 1!
        assertEquals(new BlockPos(0, 64, 1), ordered.get(3));
    }

    @Test
    public void swathFrontierPlannerSpacesWaypointsDeduplicatesAndBlacklistsUnreachableSectors() {
        SwathFrontierPlanner planner = new SwathFrontierPlanner(0, 0, 8);
        assertEquals(14, planner.swathStepChunks());

        // Origin explored; ring 1 has 8 distinct swath targets spaced by 14 chunks
        List<BlockPos> targets = planner.nextFrontierTargets(
                14, 0, 1.0, 0.0, 8, 4,
                (cx, cz) -> (cx == 0 && cz == 0)
                        ? SwathFrontierPlanner.ChunkStatus.EXPLORED
                        : SwathFrontierPlanner.ChunkStatus.NOT_EXPLORED
        );
        assertNotNull(targets);
        assertEquals(8, targets.size());
        // No duplicates
        assertEquals(8, new HashSet<>(targets).size());
        // Nearest to player at chunk (14, 0) must be first!
        assertEquals(new BlockPos((14 << 4) + 8, 0, 8), targets.get(0));

        // Blacklisting (14, 0) removes it from subsequent frontier queries
        planner.blacklistChunk(14, 0);
        List<BlockPos> afterBlacklist = planner.nextFrontierTargets(
                14, 0, 1.0, 0.0, 8, 4,
                (cx, cz) -> (cx == 0 && cz == 0)
                        ? SwathFrontierPlanner.ChunkStatus.EXPLORED
                        : SwathFrontierPlanner.ChunkStatus.NOT_EXPLORED
        );
        assertNotNull(afterBlacklist);
        assertFalse(afterBlacklist.contains(new BlockPos((14 << 4) + 8, 0, 8)));
    }

    @Test
    public void velocityPredictorExtrapolatesClampsResetsOnTeleportAndComputesStandoff() {
        VelocityPredictor predictor = new VelocityPredictor(0.5);
        int id = 7;
        for (int t = 0; t <= 10; t++) {
            predictor.update(id, new Vec3(t * 0.5, 64.0, 0.0), t);
        }
        Vec3 predicted = predictor.predictPosition(id, new Vec3(5.0, 64.0, 0.0), 6.0, 4.0);
        // Velocity converges near +0.5/tick -> 6 ticks lead = +3.0 blocks (<= 4.0 clamp)
        assertTrue("Expected positive X lead, got " + predicted.x, predicted.x > 7.5 && predicted.x <= 9.0);

        // Clamp check
        Vec3 clamped = predictor.predictPosition(id, new Vec3(5.0, 64.0, 0.0), 40.0, 4.0);
        assertEquals(9.0, clamped.x, 1e-3);

        // Teleport resets EMA velocity to zero
        predictor.update(id, new Vec3(100.0, 64.0, 100.0), 11);
        assertEquals(0.0, predictor.getVelocity(id).length(), 1e-6);

        // Heading-relative offset: target facing South (yaw=0 -> +Z), offsetDir=180° (behind = -Z)
        Vec3 behind = VelocityPredictor.computeTargetPosition(
                new Vec3(10, 64, 10), 0.0f, new Vec3(10, 64, 5),
                3.0, 180.0f, true, 0.0
        );
        assertEquals(10.0, behind.x, 1e-3);
        assertEquals(7.0, behind.z, 1e-3);

        // Standoff/kiting retreats player away from close target to standoff + 1
        Vec3 retreat = VelocityPredictor.computeTargetPosition(
                new Vec3(10, 64, 10), 0.0f, new Vec3(12, 64, 10),
                0.0, 0.0f, false, 6.0
        );
        assertEquals(17.0, retreat.x, 1e-3);
        assertEquals(10.0, retreat.z, 1e-3);
    }
}
