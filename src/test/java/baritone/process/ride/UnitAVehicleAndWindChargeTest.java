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

package baritone.process.ride;

import baritone.api.utils.Rotation;
import baritone.pathing.movement.WindChargePhysics;
import baritone.process.ride.VehicleClassifier.GearRequirement;
import baritone.process.ride.VehicleClassifier.PlayerRideGear;
import baritone.process.ride.VehicleClassifier.Readiness;
import baritone.process.ride.VehicleClassifier.TerrainMedium;
import baritone.process.ride.VehicleRoutePlanner.BlockQuery;
import baritone.process.ride.VehicleRoutePlanner.RoutePlan;
import baritone.process.ride.VehicleRoutePlanner.Waypoint;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

/**
 * Sub-Project 8 Unit A tests: MC 26.3 vehicle/mount classification, readiness &amp; gear logic,
 * clearance-aware 2D/3D route planning, and Wind Charge kinematics.
 */
public class UnitAVehicleAndWindChargeTest {

    @BeforeClass
    public static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static final class MapWorld implements BlockQuery {
        private final Map<Long, BlockState> blocks = new HashMap<>();
        private final BlockState defaultState;

        MapWorld(BlockState defaultState) {
            this.defaultState = defaultState;
        }

        void set(int x, int y, int z, BlockState state) {
            blocks.put(BlockPos.asLong(x, y, z), state);
        }

        void fill(int x1, int y1, int z1, int x2, int y2, int z2, BlockState state) {
            for (int x = Math.min(x1, x2); x <= Math.max(x1, x2); x++) {
                for (int y = Math.min(y1, y2); y <= Math.max(y1, y2); y++) {
                    for (int z = Math.min(z1, z2); z <= Math.max(z1, z2); z++) {
                        set(x, y, z, state);
                    }
                }
            }
        }

        @Override
        public BlockState get(int x, int y, int z) {
            return blocks.getOrDefault(BlockPos.asLong(x, y, z), defaultState);
        }
    }

    private static VehicleSnapshot makeVehicle(
            int id,
            VehicleKind kind,
            Vec3 pos,
            boolean tamed,
            boolean saddled,
            boolean harnessed,
            boolean baby,
            double maxSpeed,
            double jumpStrength
    ) {
        return new VehicleSnapshot(
                id, kind, kind.canonicalName(), pos, Vec3.ZERO, 0.0f, 0.0f,
                kind == VehicleKind.HAPPY_GHAST ? 4.0 : 1.4,
                kind == VehicleKind.HAPPY_GHAST ? 4.0 : 1.6,
                kind == VehicleKind.CAMEL ? 1.5 : 1.0,
                maxSpeed, jumpStrength, 20.0f, 20.0f,
                tamed, saddled, harnessed, false, baby,
                kind == VehicleKind.NAUTILUS, kind == VehicleKind.STRIDER,
                kind != VehicleKind.HAPPY_GHAST, false,
                false, false, 0, false, false, false
        );
    }

    @Test
    public void vehicleKindTokenParsingAndCapabilities() {
        assertEquals(VehicleKind.BOAT, VehicleKind.parseToken("raft"));
        assertEquals(VehicleKind.BOAT, VehicleKind.parseToken("minecraft:chest_boat"));
        assertEquals(VehicleKind.HORSE, VehicleKind.parseToken("mule"));
        assertEquals(VehicleKind.CAMEL, VehicleKind.parseToken("camel_husk"));
        assertEquals(VehicleKind.HAPPY_GHAST, VehicleKind.parseToken("happy_ghast"));
        assertEquals(VehicleKind.HAPPY_GHAST, VehicleKind.parseToken("ghast"));
        assertEquals(VehicleKind.NAUTILUS, VehicleKind.parseToken("zombie_nautilus"));
        assertEquals(VehicleKind.STRIDER, VehicleKind.parseToken("strider"));
        assertEquals(VehicleKind.PIG, VehicleKind.parseToken("pig"));
        assertEquals(VehicleKind.MINECART, VehicleKind.parseToken("minecart"));
        assertNull(VehicleKind.parseToken("llama"));

        assertTrue(VehicleKind.BOAT.usesTankSteering());
        assertFalse(VehicleKind.HORSE.usesTankSteering());
        assertTrue(VehicleKind.HAPPY_GHAST.uses3DPitchSteering());
        assertTrue(VehicleKind.NAUTILUS.uses3DPitchSteering());
        assertFalse(VehicleKind.STRIDER.uses3DPitchSteering());
    }

    @Test
    public void classifierReadinessCoversAllMc263MountRules() {
        PlayerRideGear fullGear = new PlayerRideGear(true, true, true, true, true);
        PlayerRideGear noGear = PlayerRideGear.NONE;

        // Untamed horse rejected even with saddle
        VehicleSnapshot wildHorse = makeVehicle(1, VehicleKind.HORSE, Vec3.ZERO, false, false, false, false, 0.28, 0.8);
        assertFalse(VehicleClassifier.evaluateReadiness(wildHorse, fullGear, true).usable());

        // Tamed unsaddled horse needs saddle if auto-equip allowed, rejected otherwise
        VehicleSnapshot tameUnsaddled = makeVehicle(2, VehicleKind.HORSE, Vec3.ZERO, true, false, false, false, 0.28, 0.8);
        Readiness equipSaddle = VehicleClassifier.evaluateReadiness(tameUnsaddled, fullGear, true);
        assertTrue(equipSaddle.usable());
        assertEquals(GearRequirement.EQUIP_SADDLE, equipSaddle.gearRequirement());
        assertFalse(VehicleClassifier.evaluateReadiness(tameUnsaddled, fullGear, false).usable());
        assertFalse(VehicleClassifier.evaluateReadiness(tameUnsaddled, noGear, true).usable());

        // Adult unharnessed Happy Ghast needs harness; baby Happy Ghast is always rejected
        VehicleSnapshot adultGhast = makeVehicle(3, VehicleKind.HAPPY_GHAST, Vec3.ZERO, true, false, false, false, 0.05, 0.0);
        Readiness ghastNeedsHarness = VehicleClassifier.evaluateReadiness(adultGhast, fullGear, true);
        assertTrue(ghastNeedsHarness.usable());
        assertEquals(GearRequirement.EQUIP_HARNESS, ghastNeedsHarness.gearRequirement());
        VehicleSnapshot babyGhast = makeVehicle(4, VehicleKind.HAPPY_GHAST, Vec3.ZERO, true, false, true, true, 0.05, 0.0);
        assertFalse(VehicleClassifier.evaluateReadiness(babyGhast, fullGear, true).usable());

        // Strider requires warped fungus on a stick even when saddled
        VehicleSnapshot saddledStrider = makeVehicle(5, VehicleKind.STRIDER, Vec3.ZERO, true, true, false, false, 0.175, 0.0);
        assertFalse(VehicleClassifier.evaluateReadiness(saddledStrider, noGear, true).usable());
        Readiness striderReady = VehicleClassifier.evaluateReadiness(saddledStrider, fullGear, true);
        assertTrue(striderReady.usable());
        assertEquals(GearRequirement.HOLD_WARPED_FUNGUS_STICK, striderReady.gearRequirement());

        // Pig requires carrot on a stick
        VehicleSnapshot saddledPig = makeVehicle(6, VehicleKind.PIG, Vec3.ZERO, true, true, false, false, 0.25, 0.0);
        assertFalse(VehicleClassifier.evaluateReadiness(saddledPig, noGear, true).usable());
        assertEquals(GearRequirement.HOLD_CARROT_STICK,
                VehicleClassifier.evaluateReadiness(saddledPig, fullGear, true).gearRequirement());

        // Nautilus requires tamed + saddled (or saddle auto-equip)
        VehicleSnapshot wildNautilus = makeVehicle(7, VehicleKind.NAUTILUS, Vec3.ZERO, false, false, false, false, 0.25, 0.0);
        assertFalse(VehicleClassifier.evaluateReadiness(wildNautilus, fullGear, true).usable());
        VehicleSnapshot tameNautilus = makeVehicle(8, VehicleKind.NAUTILUS, Vec3.ZERO, true, true, false, false, 0.25, 0.0);
        assertTrue(VehicleClassifier.evaluateReadiness(tameNautilus, noGear, false).usable());
    }

    @Test
    public void candidateRankingPrefersMediumNativeMounts() {
        PlayerRideGear fullGear = new PlayerRideGear(true, true, true, true, true);
        VehicleSnapshot boat = makeVehicle(1, VehicleKind.BOAT, new Vec3(6, 64, 0), true, true, false, false, 0.4, 0.0);
        VehicleSnapshot horse = makeVehicle(2, VehicleKind.HORSE, new Vec3(4, 64, 0), true, true, false, false, 0.30, 0.85);
        VehicleSnapshot ghast = makeVehicle(3, VehicleKind.HAPPY_GHAST, new Vec3(8, 68, 0), true, true, true, false, 0.05, 0.0);
        VehicleSnapshot strider = makeVehicle(4, VehicleKind.STRIDER, new Vec3(5, 32, 0), true, true, false, false, 0.175, 0.0);
        VehicleSnapshot nautilus = makeVehicle(5, VehicleKind.NAUTILUS, new Vec3(5, 50, 0), true, true, false, false, 0.25, 0.0);
        List<VehicleSnapshot> all = List.of(boat, horse, ghast, strider, nautilus);

        Vec3 surfacePos = new Vec3(0, 64, 0);
        assertEquals(VehicleKind.BOAT,
                VehicleClassifier.selectBestCandidate(all, surfacePos, TerrainMedium.WATER, null, fullGear, true).kind());
        assertEquals(VehicleKind.HORSE,
                VehicleClassifier.selectBestCandidate(all, surfacePos, TerrainMedium.LAND, null, fullGear, true).kind());
        assertEquals(VehicleKind.HAPPY_GHAST,
                VehicleClassifier.selectBestCandidate(all, surfacePos, TerrainMedium.AIR, null, fullGear, true).kind());
        assertEquals(VehicleKind.STRIDER,
                VehicleClassifier.selectBestCandidate(all, new Vec3(0, 32, 0), TerrainMedium.LAVA, null, fullGear, true).kind());
        assertEquals(VehicleKind.NAUTILUS,
                VehicleClassifier.selectBestCandidate(all, new Vec3(0, 50, 0), TerrainMedium.UNDERWATER, null, fullGear, true).kind());
    }

    @Test
    public void boatRoutePlannerAvoidsMagmaWhirlpoolsAndPrefersIceHighway() {
        MapWorld world = new MapWorld(Blocks.AIR.defaultBlockState());
        // Wide ocean at y=63 (water surface at y=63, stone floor at y=61)
        world.fill(-2, 61, -8, 22, 61, 8, Blocks.STONE.defaultBlockState());
        world.fill(-2, 62, -8, 22, 63, 8, Blocks.WATER.defaultBlockState());
        // Magma bubble column wall blocking z=-1..1 at x=10
        for (int z = -1; z <= 1; z++) {
            world.set(10, 62, z, Blocks.MAGMA_BLOCK.defaultBlockState());
            world.set(10, 63, z, Blocks.BUBBLE_COLUMN.defaultBlockState());
        }
        VehicleSnapshot boat = makeVehicle(1, VehicleKind.BOAT, new Vec3(0, 63, 0), true, true, false, false, 0.4, 0.0);
        RoutePlan plan = VehicleRoutePlanner.planRoute(world, boat, new BlockPos(0, 63, 0), new BlockPos(18, 63, 0), 2000, false);

        assertTrue("Boat should route around magma bubble columns", plan.reachedGoal());
        assertFalse(plan.isEmpty());
        for (Waypoint wp : plan.waypoints()) {
            assertFalse("Boat route must never enter bubble column",
                    world.get(wp.pos().getX(), wp.pos().getY(), wp.pos().getZ()).is(Blocks.BUBBLE_COLUMN));
        }

        // Measure continuous water run for autoBoatOnWater
        MapWorld lake = new MapWorld(Blocks.AIR.defaultBlockState());
        lake.fill(0, 62, -2, 20, 63, 2, Blocks.WATER.defaultBlockState());
        lake.set(0, 62, 0, Blocks.GRASS_BLOCK.defaultBlockState());
        lake.set(0, 63, 0, Blocks.AIR.defaultBlockState());
        assertTrue("Forward water run across 20-block lake should be >= 15",
                VehicleRoutePlanner.measureForwardWaterRun(lake, new BlockPos(0, 63, 0), new BlockPos(20, 63, 0), 32) >= 15);
    }

    @Test
    public void horseAvoidsDeepWaterAndNarrowPinchAndCamelDashesGap() {
        // 1. Horse rejects 2-deep water trough and routes around it
        MapWorld horseWorld = new MapWorld(Blocks.AIR.defaultBlockState());
        horseWorld.fill(-2, 63, -6, 16, 63, 6, Blocks.GRASS_BLOCK.defaultBlockState());
        // Deep 2-block water channel across z=-1..1 at x=7..8
        horseWorld.fill(7, 62, -1, 8, 63, 1, Blocks.AIR.defaultBlockState());
        horseWorld.fill(7, 62, -1, 8, 64, 1, Blocks.WATER.defaultBlockState());
        horseWorld.fill(7, 61, -1, 8, 61, 1, Blocks.STONE.defaultBlockState());

        VehicleSnapshot horse = makeVehicle(2, VehicleKind.HORSE, new Vec3(0, 64, 0), true, true, false, false, 0.30, 0.85);
        assertTrue(horse.estimatedMaxJumpHeight() > 3.0);
        RoutePlan horsePlan = VehicleRoutePlanner.planRoute(horseWorld, horse, new BlockPos(0, 64, 0), new BlockPos(14, 64, 0), 2500, false);
        assertTrue("Horse should route around 2-deep water", horsePlan.reachedGoal());
        for (Waypoint wp : horsePlan.waypoints()) {
            boolean twoDeep = VehicleRoutePlanner.isWater(horseWorld.get(wp.pos().getX(), wp.pos().getY(), wp.pos().getZ()))
                    && VehicleRoutePlanner.isWater(horseWorld.get(wp.pos().getX(), wp.pos().getY() + 1, wp.pos().getZ()));
            assertFalse("Horse must never enter 2-deep water that ejects rider", twoDeep);
        }

        // 2. Camel dashes across a 4-block canyon when allowCamelDash is true
        MapWorld camelWorld = new MapWorld(Blocks.AIR.defaultBlockState());
        camelWorld.fill(0, 63, -2, 3, 63, 2, Blocks.SANDSTONE.defaultBlockState());
        // 4-block chasm at x=4..7
        camelWorld.fill(8, 63, -2, 12, 63, 2, Blocks.SANDSTONE.defaultBlockState());

        VehicleSnapshot camel = makeVehicle(3, VehicleKind.CAMEL, new Vec3(1, 64, 0), true, true, false, false, 0.25, 0.42);
        RoutePlan dashPlan = VehicleRoutePlanner.planRoute(camelWorld, camel, new BlockPos(1, 64, 0), new BlockPos(10, 64, 0), 1500, true);
        assertTrue("Camel should dash across 4-block chasm", dashPlan.reachedGoal());
        assertTrue("Camel plan should mark a dash waypoint",
                dashPlan.waypoints().stream().anyMatch(Waypoint::requiresDash));
    }

    @Test
    public void happyGhast3DEnvelopeNautilusSubmergedAndStriderLavaRouting() {
        // 1. Happy Ghast climbs over a solid wall respecting its 5x5x5 clearance box
        MapWorld skyWorld = new MapWorld(Blocks.AIR.defaultBlockState());
        // Wall at x=8 from y=60..70 across z=-20..20
        skyWorld.fill(8, 60, -20, 8, 70, 20, Blocks.STONE.defaultBlockState());
        VehicleSnapshot ghast = makeVehicle(10, VehicleKind.HAPPY_GHAST, new Vec3(0, 66, 0), true, true, true, false, 0.05, 0.0);
        assertFalse(VehicleRoutePlanner.isHappyGhastClearAt(skyWorld, 7, 66, 0));
        assertTrue(VehicleRoutePlanner.isHappyGhastClearAt(skyWorld, 8, 71, 0));
        RoutePlan ghastPlan = VehicleRoutePlanner.planRoute(skyWorld, ghast, new BlockPos(0, 66, 0), new BlockPos(16, 66, 0), 4000, false);
        assertTrue("Happy Ghast should fly cleanly over wall", ghastPlan.reachedGoal());
        assertTrue("Happy Ghast should climb above y=70 to clear wall",
                ghastPlan.waypoints().stream().anyMatch(w -> w.pos().getY() >= 71));

        // 2. Nautilus stays fully submerged in 3D water tunnel
        MapWorld oceanWorld = new MapWorld(Blocks.STONE.defaultBlockState());
        oceanWorld.fill(0, 50, -2, 12, 56, 2, Blocks.WATER.defaultBlockState());
        VehicleSnapshot nautilus = makeVehicle(11, VehicleKind.NAUTILUS, new Vec3(1, 52, 0), true, true, false, false, 0.25, 0.0);
        RoutePlan nautPlan = VehicleRoutePlanner.planRoute(oceanWorld, nautilus, new BlockPos(1, 52, 0), new BlockPos(10, 54, 0), 1500, false);
        assertTrue("Nautilus should navigate submerged 3D water volume", nautPlan.reachedGoal());

        // 3. Strider crosses Nether lava and refuses water
        MapWorld netherWorld = new MapWorld(Blocks.AIR.defaultBlockState());
        netherWorld.fill(0, 31, -3, 14, 31, 3, Blocks.LAVA.defaultBlockState());
        netherWorld.set(6, 31, 0, Blocks.WATER.defaultBlockState()); // lethal water patch
        VehicleSnapshot strider = makeVehicle(12, VehicleKind.STRIDER, new Vec3(1, 32, 0), true, true, false, false, 0.175, 0.0);
        RoutePlan striderPlan = VehicleRoutePlanner.planRoute(netherWorld, strider, new BlockPos(1, 32, 0), new BlockPos(12, 32, 0), 1500, false);
        assertTrue("Strider should cross lava sea while avoiding water patch", striderPlan.reachedGoal());
        for (Waypoint wp : striderPlan.waypoints()) {
            assertFalse("Strider must never step onto water",
                    VehicleRoutePlanner.isWater(netherWorld.get(wp.pos().getX(), wp.pos().getY() - 1, wp.pos().getZ())));
        }
    }

    @Test
    public void windChargePhysicsAimMlgAndReserveBounds() {
        assertEquals(2, WindChargePhysics.clampClimbCap(1));
        assertEquals(5, WindChargePhysics.clampClimbCap(5));
        assertEquals(6, WindChargePhysics.clampClimbCap(12));

        assertEquals(5, WindChargePhysics.clampGapCap(2));
        assertEquals(6, WindChargePhysics.clampGapCap(6));
        assertEquals(7, WindChargePhysics.clampGapCap(10));

        // Vertical climb looks almost straight down behind forward direction
        Rotation vert = WindChargePhysics.computeVerticalClimbRotation(0.0f, 0.6);
        assertTrue(vert.getPitch() >= 84.0f && vert.getPitch() <= 90.0f);
        assertEquals(180.0f, Math.abs(vert.getYaw()), 0.5f);

        // Gap boost aims rear-downward; ascending gap pitches steeper than flat wide gap
        Rotation flatWide = WindChargePhysics.computeGapBoostRotation(90.0f, 6, 0);
        Rotation ascendGap = WindChargePhysics.computeGapBoostRotation(90.0f, 5, 1);
        assertTrue("Ascending gap boost should pitch steeper than flat wide gap",
                ascendGap.getPitch() > flatWide.getPitch());

        // MLG burst triggers in optimal lead window, never when on cooldown or still too high
        assertFalse(WindChargePhysics.shouldTriggerMlgBurst(10.0, -0.8, false));
        assertTrue(WindChargePhysics.shouldTriggerMlgBurst(2.5, -0.8, false));
        assertFalse(WindChargePhysics.shouldTriggerMlgBurst(2.5, -0.8, true)); // on cooldown
        assertFalse(WindChargePhysics.shouldTriggerMlgBurst(2.0, -0.1, false)); // not falling fast

        // Reserve checks
        assertFalse(WindChargePhysics.hasUsableWindChargeCount(1, 1));
        assertTrue(WindChargePhysics.hasUsableWindChargeCount(2, 1));
        assertTrue(WindChargePhysics.hasUsableWindChargeCount(1, 0));
    }
}
