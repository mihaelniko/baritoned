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

import baritone.TestBootstrap;
import baritone.api.BaritoneAPI;
import baritone.api.IBaritone;
import baritone.api.Settings;
import baritone.api.command.ICommand;
import baritone.api.command.exception.CommandInvalidStateException;
import baritone.api.pathing.calc.IPathingControlManager;
import baritone.api.pathing.goals.Goal;
import baritone.api.pathing.goals.GoalBlock;
import baritone.api.pathing.goals.GoalXZ;
import baritone.api.process.IRideProcess;
import baritone.api.process.PathingCommand;
import baritone.api.process.PathingCommandType;
import baritone.api.utils.IPlayerContext;
import baritone.command.argument.ArgConsumer;
import baritone.command.argument.CommandArguments;
import baritone.command.defaults.BoatCommand;
import baritone.command.defaults.DefaultCommands;
import baritone.command.defaults.RideCommand;
import net.minecraft.client.Minecraft;
import org.junit.After;
import org.junit.BeforeClass;
import org.junit.Test;
import sun.misc.Unsafe;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.Assert.*;

/**
 * Sub-Project 8 Unit D tests:
 * <ul>
 *     <li>{@link RideCommand} ({@code #ride} / {@code #mount} / {@code #vehicle}) and {@link BoatCommand}
 *     ({@code #boat} / {@code #raft}) CLI parsing, validation, and tab completion.</li>
 *     <li>{@link DefaultCommands} registration of both commands.</li>
 *     <li>All 17 Sub-Project 8 {@link Settings} defaults and {@link IBaritone#getRideProcess()} contract.</li>
 * </ul>
 */
public class UnitDRideApiAndCommandsTest {

    @BeforeClass
    public static void bootstrap() {
        TestBootstrap.init();
    }

    @After
    public void resetSettings() {
        Settings s = BaritoneAPI.getSettings();
        s.allowWindCharge.reset();
        s.allowWindChargeMlg.reset();
        s.windChargeMaxClimbHeight.reset();
        s.windChargeMaxGap.reset();
        s.windChargeMinReserve.reset();
        s.windChargeActionPenalty.reset();
        s.autoBoatOnWater.reset();
        s.rideAutoBoatMinWaterRun.reset();
        s.ridePickupPlacedBoat.reset();
        s.rideAutoEquipSaddle.reset();
        s.rideMountSearchRadius.reset();
        s.rideUseCamelDash.reset();
        s.rideUseNautilusDash.reset();
        s.rideUseItemSteerBoost.reset();
        s.rideDismountOnArrival.reset();
        s.rideIceCornerSlowdown.reset();
        s.rideReplanIntervalTicks.reset();
    }

    private static final class RecordingRideProcess implements IRideProcess {
        RideMode mode = RideMode.OFF;
        RidePhase phase = RidePhase.IDLE;
        Goal lastGoal;
        String lastFilter;
        boolean lastPickupFlag;
        int boatToCalls;
        int mountCalls;
        int placeBoatCalls;
        int pickupBoatCalls;
        int dismountCalls;
        int cancelCalls;

        @Override public void rideTo(Goal goal) { rideTo(goal, null); }
        @Override public void rideTo(Goal goal, String vehicleFilter) {
            this.mode = RideMode.TRAVEL;
            this.phase = RidePhase.FIND_OR_PLACE_VEHICLE;
            this.lastGoal = goal;
            this.lastFilter = vehicleFilter;
        }
        @Override public void boatTo(Goal goal) {
            this.mode = RideMode.TRAVEL;
            this.phase = RidePhase.FIND_OR_PLACE_VEHICLE;
            this.lastGoal = goal;
            this.lastFilter = "boat";
            this.boatToCalls++;
        }
        @Override public void mountNearest(String vehicleFilter) {
            this.mode = RideMode.MOUNT_ONLY;
            this.phase = RidePhase.FIND_OR_PLACE_VEHICLE;
            this.lastFilter = vehicleFilter;
            this.mountCalls++;
        }
        @Override public void placeBoatNearby() {
            this.mode = RideMode.MOUNT_ONLY;
            this.phase = RidePhase.FIND_OR_PLACE_VEHICLE;
            this.lastFilter = "boat";
            this.placeBoatCalls++;
        }
        @Override public void dismount(boolean pickupBoat) {
            this.phase = RidePhase.DISMOUNTING;
            this.lastPickupFlag = pickupBoat;
            this.dismountCalls++;
        }
        @Override public void pickupNearbyBoat() {
            this.phase = RidePhase.RECLAIM_BOAT;
            this.pickupBoatCalls++;
        }
        @Override public void cancel() {
            this.mode = RideMode.OFF;
            this.phase = RidePhase.IDLE;
            this.lastGoal = null;
            this.cancelCalls++;
        }
        @Override public RideMode getMode() { return mode; }
        @Override public RidePhase getPhase() { return phase; }
        @Override public String getActiveVehicleKind() { return lastFilter != null ? lastFilter : "none"; }
        @Override public Goal getGoal() { return lastGoal; }
        @Override public String statusSummary() { return "mode=" + mode + " phase=" + phase; }
        @Override public boolean isActive() { return mode != RideMode.OFF; }
        @Override public PathingCommand onTick(boolean c, boolean s) { return new PathingCommand(null, PathingCommandType.DEFER); }
        @Override public boolean isTemporary() { return false; }
        @Override public void onLostControl() { cancel(); }
        @Override public String displayName0() { return "RecordingRide"; }
    }

    private static IBaritone fakeBaritone(IRideProcess ride, boolean withPlayerContext) {
        Minecraft dummyMc = null;
        if (withPlayerContext) {
            try {
                Field f = Unsafe.class.getDeclaredField("theUnsafe");
                f.setAccessible(true);
                Unsafe unsafe = (Unsafe) f.get(null);
                dummyMc = (Minecraft) unsafe.allocateInstance(Minecraft.class);
                Field gameDir = Minecraft.class.getField("gameDirectory");
                long offset = unsafe.objectFieldOffset(gameDir);
                unsafe.putObject(dummyMc, offset, new File("."));
            } catch (Throwable t) {
                throw new RuntimeException(t);
            }
        }
        final Minecraft mcRef = dummyMc;
        final IPlayerContext ctxProxy = withPlayerContext ? (IPlayerContext) Proxy.newProxyInstance(
                IPlayerContext.class.getClassLoader(),
                new Class<?>[]{IPlayerContext.class},
                (p, m, a) -> "minecraft".equals(m.getName()) ? mcRef : null
        ) : null;

        return (IBaritone) Proxy.newProxyInstance(
                IBaritone.class.getClassLoader(),
                new Class<?>[]{IBaritone.class},
                (proxy, method, args) -> {
                    if ("getRideProcess".equals(method.getName())) {
                        return ride;
                    }
                    if ("getPlayerContext".equals(method.getName())) {
                        return ctxProxy;
                    }
                    Class<?> ret = method.getReturnType();
                    if (ret.isInterface()) {
                        return Proxy.newProxyInstance(
                                ret.getClassLoader(),
                                new Class<?>[]{ret},
                                (p, m, a) -> m.getReturnType().equals(boolean.class) ? false : null
                        );
                    }
                    return null;
                });
    }

    private static IBaritone fakeBaritone(IRideProcess ride) {
        return fakeBaritone(ride, false);
    }

    private static ArgConsumer argsOf(String raw) {
        return new ArgConsumer(null, CommandArguments.from(raw, false));
    }

    private static ArgConsumer tabArgsOf(String raw) {
        return new ArgConsumer(null, CommandArguments.from(raw, true));
    }

    @Test
    public void rideCommandParsesSubcommandsGoalsVehiclesAndWindToggle() throws Exception {
        RecordingRideProcess ride = new RecordingRideProcess();
        RideCommand cmd = new RideCommand(fakeBaritone(ride));

        assertTrue(cmd.getNames().containsAll(List.of("ride", "mount", "vehicle")));

        // #ride 120 -45 (shorthand XZ goal)
        cmd.execute("ride", argsOf("120 -45"));
        assertEquals(new GoalXZ(120, -45), ride.lastGoal);
        assertNull(ride.lastFilter);

        // #ride goto ghast 10 120 -30 (filtered 3D goal)
        cmd.execute("ride", argsOf("goto ghast 10 120 -30"));
        assertEquals(new GoalBlock(10, 120, -30), ride.lastGoal);
        assertEquals("ghast", ride.lastFilter);

        // #ride mount nautilus
        cmd.execute("ride", argsOf("mount nautilus"));
        assertEquals("nautilus", ride.lastFilter);
        assertEquals(1, ride.mountCalls);

        // #mount (bare alias mounts nearest)
        cmd.execute("mount", argsOf(""));
        assertNull(ride.lastFilter);
        assertEquals(2, ride.mountCalls);

        // #ride dismount pickup
        cmd.execute("ride", argsOf("dismount pickup"));
        assertEquals(1, ride.dismountCalls);
        assertTrue(ride.lastPickupFlag);

        // #ride wind on / off
        assertFalse(BaritoneAPI.getSettings().allowWindCharge.value);
        cmd.execute("ride", argsOf("wind on"));
        assertTrue(BaritoneAPI.getSettings().allowWindCharge.value);
        cmd.execute("ride", argsOf("wind off"));
        assertFalse(BaritoneAPI.getSettings().allowWindCharge.value);

        // #ride cancel
        cmd.execute("ride", argsOf("cancel"));
        assertEquals(1, ride.cancelCalls);

        // Unknown vehicle fails cleanly
        try {
            cmd.execute("ride", argsOf("mount dragon"));
            fail("Unknown vehicle should throw CommandInvalidStateException");
        } catch (CommandInvalidStateException expected) {
            assertTrue(expected.getMessage().contains("Unknown vehicle"));
        }

        // Tab completion includes expected subcommands and MC 26.3 mount tokens
        Set<String> topCompletions = cmd.tabComplete("ride", tabArgsOf("")).collect(Collectors.toSet());
        assertTrue(topCompletions.containsAll(List.of("goto", "mount", "dismount", "wind", "status", "cancel", "ghast", "nautilus", "camel")));
        Set<String> mountCompletions = cmd.tabComplete("ride", tabArgsOf("mount n")).collect(Collectors.toSet());
        assertTrue(mountCompletions.contains("nautilus"));
    }

    @Test
    public void boatCommandParsesGoalsPlacePickupAutoAndTabCompletion() throws Exception {
        RecordingRideProcess ride = new RecordingRideProcess();
        BoatCommand cmd = new BoatCommand(fakeBaritone(ride));

        assertTrue(cmd.getNames().containsAll(List.of("boat", "raft")));

        // #boat 400 -200
        cmd.execute("boat", argsOf("400 -200"));
        assertEquals(new GoalXZ(400, -200), ride.lastGoal);
        assertEquals(1, ride.boatToCalls);

        // #boat place
        cmd.execute("boat", argsOf("place"));
        assertEquals(1, ride.placeBoatCalls);

        // #boat pickup
        cmd.execute("boat", argsOf("pickup"));
        assertEquals(1, ride.pickupBoatCalls);

        // #boat auto on / off
        assertFalse(BaritoneAPI.getSettings().autoBoatOnWater.value);
        cmd.execute("boat", argsOf("auto on"));
        assertTrue(BaritoneAPI.getSettings().autoBoatOnWater.value);
        cmd.execute("boat", argsOf("auto off"));
        assertFalse(BaritoneAPI.getSettings().autoBoatOnWater.value);

        // #boat dismount & cancel
        cmd.execute("boat", argsOf("dismount"));
        assertEquals(1, ride.dismountCalls);
        cmd.execute("boat", argsOf("cancel"));
        assertEquals(1, ride.cancelCalls);

        Set<String> boatTab = cmd.tabComplete("boat", tabArgsOf("")).collect(Collectors.toSet());
        assertTrue(boatTab.containsAll(List.of("goto", "place", "pickup", "dismount", "auto", "status", "cancel")));
        Set<String> autoTab = cmd.tabComplete("boat", tabArgsOf("auto o")).collect(Collectors.toSet());
        assertEquals(Set.of("on", "off"), autoTab);
    }

    @Test
    public void defaultCommandsRegistrationAndSubProject8SettingsDefaults() {
        IBaritone stub = fakeBaritone(new RecordingRideProcess(), true);
        List<ICommand> all = DefaultCommands.createAll(stub);
        Set<String> names = all.stream().flatMap(c -> c.getNames().stream()).collect(Collectors.toSet());
        assertTrue(names.contains("ride"));
        assertTrue(names.contains("mount"));
        assertTrue(names.contains("vehicle"));
        assertTrue(names.contains("boat"));
        assertTrue(names.contains("raft"));

        // Verify safe opt-in defaults for all 17 Sub-Project 8 Settings
        Settings s = BaritoneAPI.getSettings();
        assertFalse(s.allowWindCharge.value);
        assertTrue(s.allowWindChargeMlg.value);
        assertEquals(Integer.valueOf(5), s.windChargeMaxClimbHeight.value);
        assertEquals(Integer.valueOf(6), s.windChargeMaxGap.value);
        assertEquals(Integer.valueOf(1), s.windChargeMinReserve.value);
        assertEquals(10.0, s.windChargeActionPenalty.value, 1e-9);
        assertFalse(s.autoBoatOnWater.value);
        assertEquals(Integer.valueOf(12), s.rideAutoBoatMinWaterRun.value);
        assertTrue(s.ridePickupPlacedBoat.value);
        assertTrue(s.rideAutoEquipSaddle.value);
        assertEquals(32.0, s.rideMountSearchRadius.value, 1e-9);
        assertTrue(s.rideUseCamelDash.value);
        assertTrue(s.rideUseNautilusDash.value);
        assertTrue(s.rideUseItemSteerBoost.value);
        assertFalse(s.rideDismountOnArrival.value);
        assertTrue(s.rideIceCornerSlowdown.value);
        assertEquals(Integer.valueOf(20), s.rideReplanIntervalTicks.value);
    }
}
