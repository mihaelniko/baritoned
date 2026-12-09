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

import baritone.Baritone;
import baritone.pathing.movement.MlgHelper;
import baritone.pathing.movement.MlgStrategy;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.*;

/**
 * Sub-Project 8 Unit B tests: Boat tank-steering PD controller &amp; ice corner braking,
 * Horse/Camel/HappyGhast/Nautilus/Strider/Minecart kinematics controllers, and Wind Charge MLG integration.
 */
public class UnitBSteeringAndHooksTest {

    @BeforeClass
    public static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static VehicleSnapshot vehicle(
            VehicleKind kind,
            Vec3 pos,
            Vec3 vel,
            float yaw,
            boolean onGround,
            boolean onIce,
            boolean sitting,
            int jumpCooldown,
            double jumpStrength
    ) {
        return new VehicleSnapshot(
                1, kind, kind.canonicalName(), pos, vel, yaw, 0.0f,
                kind == VehicleKind.HAPPY_GHAST ? 4.0 : 1.4,
                kind == VehicleKind.HAPPY_GHAST ? 4.0 : 1.6,
                kind == VehicleKind.CAMEL ? 1.5 : 1.0,
                0.28, jumpStrength, 20.0f, 20.0f,
                true, true, kind == VehicleKind.HAPPY_GHAST, sitting, false,
                kind == VehicleKind.NAUTILUS, kind == VehicleKind.STRIDER,
                onGround, onIce, false, true, jumpCooldown, false, false, false
        );
    }

    @Test
    public void boatSteeringSignDampingAndIceCornerSlowdown() {
        BoatSteeringController ctrl = new BoatSteeringController();

        // Facing South (yaw=0), target is East (+X => desiredYaw=-90): must turn LEFT (decrease yaw)
        VehicleSnapshot boatSouth = vehicle(VehicleKind.BOAT, new Vec3(0, 63, 0), Vec3.ZERO, 0.0f, false, false, false, 0, 0.0);
        VehicleControlOutput turnLeftOut = ctrl.computeTick(boatSouth, new Vec3(20, 63, 0), null, false, true, 1.5);
        assertTrue("Turning from South (0) toward East (-90) must press LEFT", turnLeftOut.left());
        assertFalse(turnLeftOut.right());

        // Facing South (yaw=0), target is West (-X => desiredYaw=+90): must turn RIGHT (increase yaw)
        ctrl.reset();
        VehicleControlOutput turnRightOut = ctrl.computeTick(boatSouth, new Vec3(-20, 63, 0), null, false, true, 1.5);
        assertTrue("Turning from South (0) toward West (+90) must press RIGHT", turnRightOut.right());
        assertFalse(turnRightOut.left());

        // Derivative damping: already aligned with South (+Z) while spinning fast right (+8 deg/tick) -> counter-steer LEFT
        ctrl.reset();
        ctrl.computeTick(vehicle(VehicleKind.BOAT, Vec3.ZERO, Vec3.ZERO, -8.0f, false, false, false, 0, 0.0),
                new Vec3(0, 0, 30), null, false, true, 1.5);
        VehicleControlOutput damped = ctrl.computeTick(
                vehicle(VehicleKind.BOAT, Vec3.ZERO, Vec3.ZERO, 0.0f, false, false, false, 0, 0.0),
                new Vec3(0, 0, 30), null, false, true, 1.5);
        assertTrue("Derivative lead should counter fast rightward spin before overshoot", damped.left());

        // Blue Ice high-speed 90-degree corner triggers braking before waypoint
        ctrl.reset();
        VehicleSnapshot iceBoat = vehicle(VehicleKind.BOAT, new Vec3(0, 64, 0), new Vec3(0, 0, 1.2), 0.0f, true, true, false, 0, 0.0);
        VehicleControlOutput corner = ctrl.computeTick(
                iceBoat,
                new Vec3(0, 64, 6),       // 6 blocks ahead on Z
                new Vec3(20, 64, 6),      // sharp 90-deg left turn onto +X!
                true, true, 1.5);
        assertFalse("High-speed ice boat approaching 90-deg corner must cut forward thrust", corner.forward());
        assertTrue("High-speed ice boat approaching 90-deg corner must brake", corner.back());
    }

    @Test
    public void horseJumpBarAndCamelDashAndStandUp() {
        // Horse jump-bar holds JUMP while scale < target, releases once charged
        VehicleSnapshot horse = vehicle(VehicleKind.HORSE, Vec3.ZERO, Vec3.ZERO, -90.0f, true, false, false, 0, 0.85);
        VehicleControlOutput charging = MountSteeringController.computeHorseTick(
                horse, new Vec3(3.0, 2.0, 0.0), true, 2.0, 0.30f, 1.0);
        assertTrue(charging.forward());
        assertTrue("Horse should hold JUMP while charging below target scale", charging.jump());

        VehicleControlOutput release = MountSteeringController.computeHorseTick(
                horse, new Vec3(3.0, 2.0, 0.0), true, 2.0, 0.99f, 1.0);
        assertFalse("Horse should release JUMP once bar reaches target scale", release.jump());

        // Sitting camel pulses forward to stand up first without jumping
        VehicleSnapshot sittingCamel = vehicle(VehicleKind.CAMEL, Vec3.ZERO, Vec3.ZERO, 0.0f, true, false, true, 0, 0.42);
        VehicleControlOutput stand = MountSteeringController.computeCamelTick(
                sittingCamel, new Vec3(0, 0, 10), true, 0.0f, true, 1.0);
        assertTrue(stand.forward());
        assertFalse(stand.jump());

        // Standing camel dashes when cooldown == 0 and gap flagged; suppresses dash during cooldown
        VehicleSnapshot readyCamel = vehicle(VehicleKind.CAMEL, Vec3.ZERO, Vec3.ZERO, 0.0f, true, false, false, 0, 0.42);
        VehicleControlOutput dashCharge = MountSteeringController.computeCamelTick(
                readyCamel, new Vec3(0, 0, 6), true, 0.2f, true, 1.0);
        assertTrue(dashCharge.jump());
        VehicleControlOutput dashRelease = MountSteeringController.computeCamelTick(
                readyCamel, new Vec3(0, 0, 6), true, 0.90f, true, 1.0);
        assertFalse(dashRelease.jump());

        VehicleSnapshot coolingCamel = vehicle(VehicleKind.CAMEL, Vec3.ZERO, Vec3.ZERO, 0.0f, true, false, false, 30, 0.42);
        VehicleControlOutput noDash = MountSteeringController.computeCamelTick(
                coolingCamel, new Vec3(0, 0, 6), true, 0.0f, true, 1.0);
        assertFalse(noDash.jump());
    }

    @Test
    public void happyGhast3DFlightNautilusDiveStriderBoostAndMinecartDismount() {
        // Happy Ghast climbing steeply: negative pitch + JUMP vertical climb
        VehicleSnapshot ghast = vehicle(VehicleKind.HAPPY_GHAST, new Vec3(0, 70, 0), Vec3.ZERO, 0.0f, false, false, false, 0, 0.0);
        VehicleControlOutput climb = MountSteeringController.computeHappyGhastTick(ghast, new Vec3(0, 82, 10), false, 2.0);
        assertTrue("Happy Ghast climb must use negative look pitch", climb.lookTarget().getPitch() < -20.0f);
        assertTrue("Happy Ghast steep climb should also hold JUMP", climb.jump());

        // Happy Ghast descending: positive pitch, no JUMP
        VehicleControlOutput descend = MountSteeringController.computeHappyGhastTick(ghast, new Vec3(0, 60, 10), false, 2.0);
        assertTrue("Happy Ghast descent must use positive look pitch", descend.lookTarget().getPitch() > 20.0f);
        assertFalse(descend.jump());

        // Happy Ghast landing dismount triggers SNEAK only once grounded
        VehicleSnapshot groundedGhast = vehicle(VehicleKind.HAPPY_GHAST, new Vec3(0, 64, 0), Vec3.ZERO, 0.0f, true, false, false, 0, 0.0);
        assertTrue(MountSteeringController.computeHappyGhastTick(groundedGhast, new Vec3(0, 64, 0), true, 2.0).sneak());
        assertFalse(MountSteeringController.computeHappyGhastTick(ghast, new Vec3(0, 64, 0), true, 2.0).sneak());

        // Nautilus dives underwater and charges dash on aligned straightaways
        VehicleSnapshot nautilus = vehicle(VehicleKind.NAUTILUS, new Vec3(0, 55, 0), Vec3.ZERO, 0.0f, false, false, false, 0, 0.0);
        VehicleControlOutput diveDash = MountSteeringController.computeNautilusTick(nautilus, new Vec3(0, 48, 12), 0.2f, true, 1.5);
        assertTrue(diveDash.forward());
        assertTrue("Nautilus dive must use positive pitch", diveDash.lookTarget().getPitch() > 15.0f);
        assertTrue("Nautilus straightaway should charge underwater dash", diveDash.jump());

        // Strider boosts on aligned straightaways when healthy and off cooldown
        VehicleSnapshot strider = vehicle(VehicleKind.STRIDER, new Vec3(0, 32, 0), Vec3.ZERO, 0.0f, true, false, false, 0, 0.0);
        VehicleControlOutput boost = MountSteeringController.computeItemSteeredTick(strider, new Vec3(0, 32, 15), true, true, 0, 1.0);
        assertTrue(boost.rightClickBoost());
        VehicleControlOutput noBoostLowDurability = MountSteeringController.computeItemSteeredTick(strider, new Vec3(0, 32, 15), true, false, 0, 1.0);
        assertFalse(noBoostLowDurability.rightClickBoost());

        // Minecart pushes on rail and dismounts when arrived or stalled
        VehicleSnapshot cart = vehicle(VehicleKind.MINECART, Vec3.ZERO, Vec3.ZERO, 0.0f, true, false, false, 0, 0.0);
        VehicleControlOutput rolling = MountSteeringController.computeMinecartTick(cart, new Vec3(0, 0, 20), 1.5, 0);
        assertTrue(rolling.forward());
        assertFalse(rolling.sneak());
        assertTrue(MountSteeringController.computeMinecartTick(cart, new Vec3(0, 0, 20), 1.5, 45).sneak());
        assertTrue(MountSteeringController.computeMinecartTick(cart, new Vec3(0, 0, 1.0), 1.5, 0).sneak());
    }

    @Test
    public void windChargeMlgPriorityAndNetherSupport() {
        boolean prevAllowWindMlg = Baritone.settings().allowWindChargeMlg.value;
        try {
            Baritone.settings().allowWindChargeMlg.value = true;
            // Water bucket still wins in Overworld; Powder Snow still beats Wind Charge in Nether;
            // Wind Charge beats partial Hay Bale and works in Nether!
            assertEquals(MlgStrategy.WATER_BUCKET, MlgHelper.findBestStrategyForItems(
                    List.of(Items.WIND_CHARGE, Items.WATER_BUCKET), true, true, false));
            assertEquals(MlgStrategy.POWDER_SNOW_BUCKET, MlgHelper.findBestStrategyForItems(
                    List.of(Items.WIND_CHARGE, Items.POWDER_SNOW_BUCKET), true, true, true));
            assertEquals(MlgStrategy.WIND_CHARGE, MlgHelper.findBestStrategyForItems(
                    List.of(Items.WATER_BUCKET, Items.WIND_CHARGE, Items.HAY_BLOCK), true, true, true));
            assertTrue(MlgStrategy.WIND_CHARGE.projectileBurst);
            assertTrue(MlgStrategy.WIND_CHARGE.worksWhenWaterEvaporates);
            assertTrue(MlgHelper.canUseOnLanding(MlgStrategy.WIND_CHARGE, Blocks.NETHERRACK.defaultBlockState(), 18, 20, 15));

            // Disabling allowWindChargeMlg falls back cleanly to Hay Bale
            Baritone.settings().allowWindChargeMlg.value = false;
            assertEquals(MlgStrategy.HAY_BALE, MlgHelper.findBestStrategyForItems(
                    List.of(Items.WIND_CHARGE, Items.HAY_BLOCK), true, true, true));
        } finally {
            Baritone.settings().allowWindChargeMlg.value = prevAllowWindMlg;
        }
    }
}
