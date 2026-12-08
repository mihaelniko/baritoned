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

package baritone.process.elytra;

import baritone.api.utils.BetterBlockPos;
import baritone.api.utils.Rotation;
import baritone.api.utils.RotationUtils;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CampfireBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.Vec3;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

/**
 * Headless unit tests for Sub-Project 4 Unit D (Elytra 2.0):
 * flight physics, emergency flare, lookahead, corner slowdown, glide-slope conservation,
 * semantic landing zones, helical descent, firework duration selection, foliage passability,
 * and adaptive BuildLimitPathFinder cruise/descent calculations.
 */
public class UnitDElytra2Test {

    @BeforeClass
    public static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    // ---- D.1 Flight Physics & Kinematics ----

    @Test
    public void stepAtMinus90PitchProducesFiniteVelocityWithoutNaN() {
        Vec3 motion = new Vec3(1.2, -0.3, 0.4);
        // Pitch -90 deg -> lookDirection has x=0, z=0, y=1 (horizLook == 0.0)
        Vec3 lookStraightUp = new Vec3(0.0, 1.0, 0.0);
        Vec3 next = ElytraFlightPhysics.step(motion, lookStraightUp, -90.0F, 0.08D, false);

        assertTrue("motion.x must be finite at pitch -90", Double.isFinite(next.x));
        assertTrue("motion.y must be finite at pitch -90", Double.isFinite(next.y));
        assertTrue("motion.z must be finite at pitch -90", Double.isFinite(next.z));

        // Also test via RotationUtils look vector at exact -90 and +90
        Vec3 lookRotUp = RotationUtils.calcLookDirectionFromRotation(new Rotation(0.0F, -90.0F));
        Vec3 nextUp = ElytraFlightPhysics.step(motion, lookRotUp, -90.0F, 0.08D, false);
        assertTrue(Double.isFinite(nextUp.x) && Double.isFinite(nextUp.y) && Double.isFinite(nextUp.z));

        Vec3 lookRotDown = RotationUtils.calcLookDirectionFromRotation(new Rotation(0.0F, 90.0F));
        Vec3 nextDown = ElytraFlightPhysics.step(motion, lookRotDown, 90.0F, 0.08D, false);
        assertTrue(Double.isFinite(nextDown.x) && Double.isFinite(nextDown.y) && Double.isFinite(nextDown.z));
    }

    @Test
    public void stepUsesEffectiveGravityAndSlowFalling() {
        assertEquals(0.08D, ElytraFlightPhysics.effectiveGravity(0.08D, -0.2D, false), 1e-9);
        assertEquals(0.01D, ElytraFlightPhysics.effectiveGravity(0.08D, -0.2D, true), 1e-9);
        assertEquals(0.01D, ElytraFlightPhysics.effectiveGravity(0.08D, 0.0D, true), 1e-9);
        // Slow Falling only caps gravity while descending (vy <= 0)
        assertEquals(0.08D, ElytraFlightPhysics.effectiveGravity(0.08D, 0.25D, true), 1e-9);
        // Custom low gravity attribute below 0.01 stays lower
        assertEquals(0.005D, ElytraFlightPhysics.effectiveGravity(0.005D, -0.2D, true), 1e-9);

        Vec3 motion = new Vec3(0.8, -0.1, 0.0);
        Vec3 look = RotationUtils.calcLookDirectionFromRotation(new Rotation(-90.0F, 0.0F));
        Vec3 normalStep = ElytraFlightPhysics.step(motion, look, 0.0F, 0.08D, false);
        Vec3 slowFallStep = ElytraFlightPhysics.step(motion, look, 0.0F, 0.08D, true);
        Vec3 lowGravStep = ElytraFlightPhysics.step(motion, look, 0.0F, 0.02D, false);

        assertTrue("Slow Falling must fall less steeply than normal gravity", slowFallStep.y > normalStep.y);
        assertTrue("Lower gravity attribute must fall less steeply than normal gravity", lowGravStep.y > normalStep.y);
    }

    @Test
    public void emergencyFlarePitchesUpAndBleedsHorizontalSpeed() {
        Vec3 fastForward = new Vec3(1.5, -0.1, 0.0);
        Rotation flare = ElytraFlightPhysics.computeEmergencyFlare(fastForward, 0.0F, 35.0F);
        assertEquals(ElytraFlightPhysics.EMERGENCY_FLARE_PITCH, flare.getPitch(), 1e-4F);

        // Simulate 8 ticks (0.4s) of flaring straight along motion: horizontal speed must bleed substantially
        Rotation straightFlare = ElytraFlightPhysics.computeEmergencyFlare(fastForward, 0.0F, 0.0F);
        Vec3 look = RotationUtils.calcLookDirectionFromRotation(straightFlare);
        Vec3 v = fastForward;
        for (int i = 0; i < 8; i++) {
            v = ElytraFlightPhysics.step(v, look, straightFlare.getPitch());
        }
        double initialHoriz = Math.hypot(fastForward.x, fastForward.z);
        double flaredHoriz = Math.hypot(v.x, v.z);
        assertTrue("Flare must bleed horizontal speed (" + flaredHoriz + " < " + initialHoriz + ")", flaredHoriz < initialHoriz * 0.80D);
        assertTrue("Flare converts horizontal energy into upward lift", v.y > fastForward.y);
    }

    @Test
    public void lookaheadScalesByWorldBlockDistance() {
        // 100 nodes spaced 4 blocks apart -> 400 blocks total
        List<BetterBlockPos> path = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            path.add(new BetterBlockPos(i * 4, 80, 0));
        }

        // Slow speed (0.5 b/t) -> min 24 blocks -> index 6 (6 * 4 = 24 blocks)
        int slowIdx = ElytraFlightPhysics.computeLookaheadIndex(path, 0, 0.5D);
        assertEquals(6, slowIdx);

        // Fast speed (2.4 b/t) -> 60 blocks -> index 15 (15 * 4 = 60 blocks)
        int fastIdx = ElytraFlightPhysics.computeLookaheadIndex(path, 0, 2.4D);
        assertEquals(15, fastIdx);

        // Very fast speed (5.0 b/t) -> clamped at 96 blocks -> index 24 (24 * 4 = 96 blocks)
        int maxIdx = ElytraFlightPhysics.computeLookaheadIndex(path, 0, 5.0D);
        assertEquals(24, maxIdx);
    }

    @Test
    public void cornerTurnAngleDetection() {
        // Straight path -> 0 deg
        List<BetterBlockPos> straight = List.of(
                new BetterBlockPos(0, 64, 0),
                new BetterBlockPos(8, 64, 0),
                new BetterBlockPos(16, 64, 0),
                new BetterBlockPos(24, 64, 0)
        );
        assertEquals(0.0D, ElytraFlightPhysics.computeMaxUpcomingTurnAngleDeg(straight, 0, 24.0D), 1e-3);

        // 90-degree corner at x=8
        List<BetterBlockPos> corner = List.of(
                new BetterBlockPos(0, 64, 0),
                new BetterBlockPos(8, 64, 0),
                new BetterBlockPos(8, 64, 8),
                new BetterBlockPos(8, 64, 16)
        );
        assertEquals(90.0D, ElytraFlightPhysics.computeMaxUpcomingTurnAngleDeg(corner, 0, 24.0D), 1e-3);

        // Corner beyond 10-block horizon is ignored
        List<BetterBlockPos> farCorner = List.of(
                new BetterBlockPos(0, 64, 0),
                new BetterBlockPos(20, 64, 0),
                new BetterBlockPos(40, 64, 0),
                new BetterBlockPos(40, 64, 20)
        );
        assertEquals(0.0D, ElytraFlightPhysics.computeMaxUpcomingTurnAngleDeg(farCorner, 0, 15.0D), 1e-3);
    }

    @Test
    public void glideCruiseConservesFireworksOnFavorableSlope() {
        // 20 blocks above target, 100 blocks away (20 * 8.5 = 170 >= 100), good airspeed 1.0 -> conserve
        assertTrue(ElytraFlightPhysics.shouldConserveFireworkInGlide(120.0, 100.0, 100.0, 1.0, true, false));
        // Same slope, stalled airspeed 0.4 -> do NOT conserve (need rocket!)
        assertFalse(ElytraFlightPhysics.shouldConserveFireworkInGlide(120.0, 100.0, 100.0, 0.4, true, false));
        // Too far for altitude surplus (5 * 8.5 = 42.5 < 100) -> do NOT conserve
        assertFalse(ElytraFlightPhysics.shouldConserveFireworkInGlide(105.0, 100.0, 100.0, 1.0, true, false));
        // Climbing -> do NOT conserve
        assertFalse(ElytraFlightPhysics.shouldConserveFireworkInGlide(90.0, 100.0, 50.0, 1.2, true, false));
        // Legacy elytraConserveFireworks flag works even when glideCruise is disabled
        assertTrue(ElytraFlightPhysics.shouldConserveFireworkInGlide(110.0, 100.0, 200.0, 0.3, false, true));
    }

    // ---- D.2 Semantic Landing Zones & Helical Descent ----

    @Test
    public void landingZoneEvaluatorAcceptsModernBlocksAndRejectsHazards() {
        // Modern Overworld, Nether, and End terrain blocks
        assertTrue(LandingZoneEvaluator.isSafeLandingState(Blocks.DEEPSLATE.defaultBlockState(), false, false));
        assertTrue(LandingZoneEvaluator.isSafeLandingState(Blocks.BLACKSTONE.defaultBlockState(), false, false));
        assertTrue(LandingZoneEvaluator.isSafeLandingState(Blocks.BASALT.defaultBlockState(), false, false));
        assertTrue(LandingZoneEvaluator.isSafeLandingState(Blocks.CRIMSON_NYLIUM.defaultBlockState(), false, false));
        assertTrue(LandingZoneEvaluator.isSafeLandingState(Blocks.WARPED_NYLIUM.defaultBlockState(), false, false));
        assertTrue(LandingZoneEvaluator.isSafeLandingState(Blocks.PURPUR_BLOCK.defaultBlockState(), false, false));
        assertTrue(LandingZoneEvaluator.isSafeLandingState(Blocks.SOUL_SAND.defaultBlockState(), false, false));
        assertTrue(LandingZoneEvaluator.isSafeLandingState(Blocks.MUD.defaultBlockState(), false, false));
        assertTrue(LandingZoneEvaluator.isSafeLandingState(Blocks.OAK_LEAVES.defaultBlockState(), false, false));
        assertTrue(LandingZoneEvaluator.isSafeLandingState(Blocks.GRASS_BLOCK.defaultBlockState(), false, false));
        assertTrue(LandingZoneEvaluator.isSafeLandingState(Blocks.NETHERRACK.defaultBlockState(), false, false));

        // Nether fortress gate
        assertFalse(LandingZoneEvaluator.isSafeLandingState(Blocks.NETHER_BRICKS.defaultBlockState(), false, false));
        assertTrue(LandingZoneEvaluator.isSafeLandingState(Blocks.NETHER_BRICKS.defaultBlockState(), true, false));

        // Water landing toggle
        assertFalse(LandingZoneEvaluator.isSafeLandingState(Blocks.WATER.defaultBlockState(), false, false));
        assertTrue(LandingZoneEvaluator.isSafeLandingState(Blocks.WATER.defaultBlockState(), false, true));

        // Hazards and non-full blocks rejected
        assertFalse(LandingZoneEvaluator.isSafeLandingState(Blocks.LAVA.defaultBlockState(), true, true));
        assertFalse(LandingZoneEvaluator.isSafeLandingState(Blocks.MAGMA_BLOCK.defaultBlockState(), true, true));
        assertFalse(LandingZoneEvaluator.isSafeLandingState(Blocks.FIRE.defaultBlockState(), true, true));
        assertFalse(LandingZoneEvaluator.isSafeLandingState(Blocks.CACTUS.defaultBlockState(), true, true));
        assertFalse(LandingZoneEvaluator.isSafeLandingState(Blocks.POWDER_SNOW.defaultBlockState(), true, true));
        assertFalse(LandingZoneEvaluator.isSafeLandingState(Blocks.COBWEB.defaultBlockState(), true, true));
        assertFalse(LandingZoneEvaluator.isSafeLandingState(Blocks.SWEET_BERRY_BUSH.defaultBlockState(), true, true));
        assertFalse(LandingZoneEvaluator.isSafeLandingState(Blocks.WITHER_ROSE.defaultBlockState(), true, true));
        assertFalse(LandingZoneEvaluator.isSafeLandingState(Blocks.POINTED_DRIPSTONE.defaultBlockState(), true, true));
        assertFalse(LandingZoneEvaluator.isSafeLandingState(Blocks.CAMPFIRE.defaultBlockState().setValue(CampfireBlock.LIT, true), true, true));
        assertFalse(LandingZoneEvaluator.isSafeLandingState(Blocks.OAK_FENCE.defaultBlockState(), true, true));
        assertFalse(LandingZoneEvaluator.isSafeLandingState(Blocks.TORCH.defaultBlockState(), true, true));
        assertFalse(LandingZoneEvaluator.isSafeLandingState(Blocks.AIR.defaultBlockState(), true, true));
    }

    @Test
    public void padSafetySupportsAdaptiveRadiusAndRequiresTwoDeepWater() {
        SimpleBlockGetter world = new SimpleBlockGetter();
        // 3x3 stone island at y=64
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                world.set(dx, 64, dz, Blocks.STONE.defaultBlockState());
            }
        }
        BlockPos islandCenter = new BlockPos(0, 64, 0);
        assertFalse("3x3 pad should fail 5x5 (radius=2) check", LandingZoneEvaluator.isPadSafe(world, islandCenter, 2, false, true));
        assertTrue("3x3 pad should pass 3x3 (radius=1) check", LandingZoneEvaluator.isPadSafe(world, islandCenter, 1, false, true));

        // 3x3 shallow 1-deep water pool (air/stone underneath) vs 2-deep water pool
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                world.set(20 + dx, 64, dz, Blocks.WATER.defaultBlockState());
                world.set(20 + dx, 63, dz, Blocks.STONE.defaultBlockState());
            }
        }
        assertFalse("1-deep water pad must be rejected", LandingZoneEvaluator.isPadSafe(world, new BlockPos(20, 64, 0), 1, false, true));

        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                world.set(20 + dx, 63, dz, Blocks.WATER.defaultBlockState());
            }
        }
        assertTrue("2-deep still water pad must be accepted when water landing is enabled",
                LandingZoneEvaluator.isPadSafe(world, new BlockPos(20, 64, 0), 1, false, true));
        assertFalse("Water pad must be rejected when water landing is disabled",
                LandingZoneEvaluator.isPadSafe(world, new BlockPos(20, 64, 0), 1, false, false));
    }

    @Test
    public void helicalDescentShrinksRadiusAndFlaresNearTouchdown() {
        BetterBlockPos pad = new BetterBlockPos(100, 64, 200);
        Vec3 highPos = new Vec3(110.5, 95.0, 200.5);
        Vec3 midPos = new Vec3(106.5, 75.0, 200.5);
        Vec3 lowPos = new Vec3(101.5, 68.0, 200.5);

        Vec3 highTarget = LandingZoneEvaluator.computeHelicalApproachTarget(highPos, pad);
        Vec3 midTarget = LandingZoneEvaluator.computeHelicalApproachTarget(midPos, pad);
        Vec3 lowTarget = LandingZoneEvaluator.computeHelicalApproachTarget(lowPos, pad);

        double highRadius = Math.hypot(highTarget.x - (pad.x + 0.5), highTarget.z - (pad.z + 0.5));
        double midRadius = Math.hypot(midTarget.x - (pad.x + 0.5), midTarget.z - (pad.z + 0.5));
        double lowRadius = Math.hypot(lowTarget.x - (pad.x + 0.5), lowTarget.z - (pad.z + 0.5));

        assertTrue("Helix radius must shrink as player descends (" + midRadius + " < " + highRadius + ")", midRadius < highRadius);
        assertTrue("Below 5 blocks, target converges onto pad center (" + lowRadius + ")", lowRadius < 0.1D);
        assertTrue("Helix target descends below player Y", highTarget.y < highPos.y);

        assertFalse("No flare high above pad", LandingZoneEvaluator.shouldFlareForTouchdown(12.0, 1.0));
        assertFalse("No flare when already slow", LandingZoneEvaluator.shouldFlareForTouchdown(3.0, 0.2));
        assertTrue("Flare triggers close to surface at speed", LandingZoneEvaluator.shouldFlareForTouchdown(3.5, 0.8));
    }

    // ---- D.3 Firework Duration Selection ----

    @Test
    public void fireworkDurationPreferenceAndFallbacks() {
        // Short / tight / takeoff -> Flight 1
        assertEquals(1, ElytraInventoryHelper.choosePreferredFlightDuration(50.0, false, false));
        assertEquals(1, ElytraInventoryHelper.choosePreferredFlightDuration(500.0, true, false));
        assertEquals(1, ElytraInventoryHelper.choosePreferredFlightDuration(500.0, false, true));
        // Open long cruise -> Flight 3
        assertEquals(3, ElytraInventoryHelper.choosePreferredFlightDuration(500.0, false, false));

        // Selection fallbacks
        assertEquals(1, ElytraInventoryHelper.selectBestDurationFromAvailable(1, true, true, true, false));
        assertEquals(2, ElytraInventoryHelper.selectBestDurationFromAvailable(1, false, true, true, false));
        assertEquals(3, ElytraInventoryHelper.selectBestDurationFromAvailable(3, true, true, true, false));
        assertEquals(2, ElytraInventoryHelper.selectBestDurationFromAvailable(3, true, true, false, false));
        assertEquals(1, ElytraInventoryHelper.selectBestDurationFromAvailable(3, true, false, false, false));
        assertEquals(0, ElytraInventoryHelper.selectBestDurationFromAvailable(3, false, false, false, true));
        assertEquals(-1, ElytraInventoryHelper.selectBestDurationFromAvailable(3, false, false, false, false));
    }

    // ---- D.4 Foliage Passability & Adaptive BuildLimitPathFinder ----

    @Test
    public void elytraPassabilityAcceptsNonCollidingFoliageAndRejectsFluidsAndHazards() {
        assertTrue(NetherPathfinderContext.isPassableForElytra(Blocks.AIR.defaultBlockState()));
        assertTrue(NetherPathfinderContext.isPassableForElytra(Blocks.CAVE_AIR.defaultBlockState()));
        assertTrue(NetherPathfinderContext.isPassableForElytra(Blocks.VOID_AIR.defaultBlockState()));
        assertTrue(NetherPathfinderContext.isPassableForElytra(Blocks.SHORT_GRASS.defaultBlockState()));
        assertTrue(NetherPathfinderContext.isPassableForElytra(Blocks.POPPY.defaultBlockState()));
        assertTrue(NetherPathfinderContext.isPassableForElytra(Blocks.TORCH.defaultBlockState()));
        assertTrue(NetherPathfinderContext.isPassableForElytra(Blocks.RED_MUSHROOM.defaultBlockState()));
        assertTrue(NetherPathfinderContext.isPassableForElytra(Blocks.CRIMSON_ROOTS.defaultBlockState()));
        assertTrue(NetherPathfinderContext.isPassableForElytra(Blocks.WARPED_ROOTS.defaultBlockState()));
        assertTrue(NetherPathfinderContext.isPassableForElytra(Blocks.NETHER_SPROUTS.defaultBlockState()));
        assertTrue(NetherPathfinderContext.isPassableForElytra(Blocks.VINE.defaultBlockState()));

        assertFalse(NetherPathfinderContext.isPassableForElytra(Blocks.STONE.defaultBlockState()));
        assertFalse(NetherPathfinderContext.isPassableForElytra(Blocks.NETHERRACK.defaultBlockState()));
        assertFalse(NetherPathfinderContext.isPassableForElytra(Blocks.WATER.defaultBlockState()));
        assertFalse(NetherPathfinderContext.isPassableForElytra(Blocks.LAVA.defaultBlockState()));
        assertFalse(NetherPathfinderContext.isPassableForElytra(Blocks.COBWEB.defaultBlockState()));
        assertFalse(NetherPathfinderContext.isPassableForElytra(Blocks.POWDER_SNOW.defaultBlockState()));
        assertFalse(NetherPathfinderContext.isPassableForElytra(Blocks.SWEET_BERRY_BUSH.defaultBlockState()));
        assertFalse(NetherPathfinderContext.isPassableForElytra(Blocks.FIRE.defaultBlockState()));
    }

    @Test
    public void buildLimitAdaptiveCruiseAltitudeAndDescentTrigger() {
        // Nether roof: cruises at Y=136 rather than Y=271
        assertEquals(BuildLimitPathFinder.NETHER_ROOF_CRUISE_Y,
                BuildLimitPathFinder.computeAdaptiveCruiseAltitude(true, 128, 127, 0, 255, 48));

        // Overworld plains (terrain=70, margin=48) -> Y=118 (not Y=335!)
        assertEquals(118, BuildLimitPathFinder.computeAdaptiveCruiseAltitude(false, 70, 70, -64, 319, 48));

        // Overworld mountain (terrain=290, margin=48) -> clamped at worldMaxY + 16 = 335
        assertEquals(335, BuildLimitPathFinder.computeAdaptiveCruiseAltitude(false, 80, 290, -64, 319, 48));

        // Unknown terrain (< worldMinY) -> safe build limit fallback
        assertEquals(335, BuildLimitPathFinder.computeAdaptiveCruiseAltitude(false, 70, -100, -64, 319, 48));

        // Glide-slope descent trigger: max(96, (cruiseY - destY) * 6)
        assertEquals(96, BuildLimitPathFinder.computeDescentTriggerDistance(136, 128));
        assertEquals(288, BuildLimitPathFinder.computeDescentTriggerDistance(118, 70));
        assertEquals(96, BuildLimitPathFinder.computeDescentTriggerDistance(70, 100));
    }

    private static final class SimpleBlockGetter implements BlockGetter {
        private final Map<Long, BlockState> blocks = new HashMap<>();

        void set(int x, int y, int z, BlockState state) {
            blocks.put(BlockPos.asLong(x, y, z), state);
        }

        @Override
        public BlockEntity getBlockEntity(BlockPos pos) {
            return null;
        }

        @Override
        public BlockState getBlockState(BlockPos pos) {
            return blocks.getOrDefault(pos.asLong(), Blocks.AIR.defaultBlockState());
        }

        @Override
        public FluidState getFluidState(BlockPos pos) {
            return getBlockState(pos).getFluidState();
        }

        @Override
        public int getHeight() {
            return 384;
        }

        @Override
        public int getMinY() {
            return -64;
        }
    }
}
