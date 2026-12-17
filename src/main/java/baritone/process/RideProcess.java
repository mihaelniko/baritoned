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

import baritone.Baritone;
import baritone.api.event.events.TickEvent;
import baritone.api.event.events.WorldEvent;
import baritone.api.event.listener.AbstractGameEventListener;
import baritone.api.pathing.goals.*;
import baritone.api.process.IBaritoneProcess;
import baritone.api.process.IRideProcess;
import baritone.api.process.PathingCommand;
import baritone.api.process.PathingCommandType;
import baritone.api.utils.Rotation;
import baritone.api.utils.RotationUtils;
import baritone.process.ride.*;
import baritone.process.ride.VehicleClassifier.GearRequirement;
import baritone.process.ride.VehicleClassifier.PlayerRideGear;
import baritone.process.ride.VehicleClassifier.Readiness;
import baritone.process.ride.VehicleClassifier.TerrainMedium;
import baritone.process.ride.VehicleRoutePlanner.BlockQuery;
import baritone.process.ride.VehicleRoutePlanner.RoutePlan;
import baritone.process.ride.VehicleRoutePlanner.Waypoint;
import baritone.utils.BaritoneProcessHelper;
import baritone.utils.BlockStateInterface;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.vehicle.boat.AbstractBoat;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * MC {@code 26.3}-native Vehicle, Mount &amp; Boat Navigation Process.
 * <p>
 * Dual-priority contract:
 * <ul>
 *     <li><b>Explicit riding / boating ({@link RideMode#TRAVEL}, {@link RideMode#MOUNT_ONLY}):</b>
 *     priority {@link #EXPLICIT_RIDE_PRIORITY} ({@code -1.0}), {@code isTemporary() == false}.
 *     Cleanly preemptible by {@code #pause} ({@code 0.0}), {@code SafetyRetreat} ({@code -0.1}),
 *     {@code CombatProcess} ({@code -0.15}), and {@code AutoEat} ({@code -0.2}).</li>
 *     <li><b>Autonomous water crossing ({@link RideMode#AUTO_BOAT_ASSIST}):</b>
 *     priority {@link #AUTO_BOAT_PRIORITY} ({@code -0.7}), {@code isTemporary() == true}.
 *     Never calls {@code onLostControl()} on lower-priority active travel goals, places a carried boat
 *     across wide water corridors, dismounts &amp; reclaims the boat on the far shore, and emits a single
 *     temporary {@link PathingCommandType#CANCEL_AND_SET_GOAL} cleanup tick before yielding control back.</li>
 * </ul>
 */
public final class RideProcess extends BaritoneProcessHelper implements IRideProcess, AbstractGameEventListener {

    public static final double AUTO_BOAT_PRIORITY = -0.7;
    public static final double EXPLICIT_RIDE_PRIORITY = DEFAULT_PRIORITY;

    private static final int MAX_MOUNT_ATTEMPT_TICKS = 100;
    private static final int MAX_RECLAIM_TICKS = 120;
    private static final int MAX_DISMOUNT_TICKS = 160;
    private static final int STALL_REPLAN_TICKS = 60;
    private static final int STALL_ABORT_TICKS = 160;
    private static final int AUTO_BOAT_COOLDOWN_TICKS = 60;
    private static final int ROUTE_MAX_NODES = 3200;

    private final BoatSteeringController boatController = new BoatSteeringController();

    private RideMode mode = RideMode.OFF;
    private RidePhase phase = RidePhase.IDLE;
    private Goal goal;
    private VehicleKind requiredKind;
    private VehicleKind activeVehicleKind = VehicleKind.UNKNOWN;

    private int targetEntityId = -1;
    private int placedBoatEntityId = -1;
    private BlockPos pendingBoatPlacePos;
    private final Set<BlockPos> failedLaunchSpots = new HashSet<>();
    private int launchCalcFailedTicks;
    private int reclaimDropWaitTicks;
    private boolean sawBoatEntityDuringReclaim;
    private boolean pickupBoatAfterDismount;
    private boolean autoBoatHasEnteredWater;
    private boolean handoffGoalToGroundOnFinish;

    private List<Waypoint> currentWaypoints = List.of();
    private int waypointIndex;
    private long tickCounter;
    private long lastRouteTick = -1000L;
    private long suppressAutoBoatUntilTick;
    private int phaseTicks;
    private int boostCooldownTicks;
    private int interactCooldownTicks;

    private Vec3 lastProgressPos;
    private int stallTicks;

    private boolean usedGroundPathing;
    private boolean needsSegmentCleanup;
    private boolean lastWasTemporary;
    private boolean appliedVehicleInputsLastTick;
    private long lastControlTick = -1L;

    public RideProcess(Baritone baritone) {
        super(baritone);
        if (baritone != null && baritone.getGameEventHandler() != null) {
            baritone.getGameEventHandler().registerEventListener(this);
        }
    }

    @Override
    public void onTick(TickEvent event) {
        if (event.getType() != TickEvent.Type.IN) {
            return;
        }
        tickCounter++;
        if (boostCooldownTicks > 0) {
            boostCooldownTicks--;
        }
        if (interactCooldownTicks > 0) {
            interactCooldownTicks--;
        }
        // If we were preempted last tick (e.g. by CombatProcess, SafetyRetreat, AutoEat, or #pause),
        // release all forced vehicle inputs immediately so the vehicle never drifts into danger.
        if (appliedVehicleInputsLastTick && (tickCounter - lastControlTick) > 1) {
            VehicleControlOutput.clearInputs(baritone.getInputOverrideHandler());
            appliedVehicleInputsLastTick = false;
        }
    }

    @Override
    public void onWorldEvent(WorldEvent event) {
        resetInternal(true);
    }

    // ---- Public IRideProcess API ----

    @Override
    public void rideTo(Goal goal) {
        rideTo(goal, null);
    }

    @Override
    public void rideTo(Goal goal, String vehicleFilter) {
        if (goal == null) {
            cancel();
            return;
        }
        VehicleKind parsed = vehicleFilter != null ? VehicleKind.parseToken(vehicleFilter) : null;
        startExplicit(RideMode.TRAVEL, goal, parsed, parsed == VehicleKind.BOAT && Baritone.settings().ridePickupPlacedBoat.value);
    }

    @Override
    public void boatTo(Goal goal) {
        if (goal == null) {
            cancel();
            return;
        }
        startExplicit(RideMode.TRAVEL, goal, VehicleKind.BOAT, Baritone.settings().ridePickupPlacedBoat.value);
    }

    @Override
    public void mountNearest(String vehicleFilter) {
        VehicleKind parsed = vehicleFilter != null ? VehicleKind.parseToken(vehicleFilter) : null;
        startExplicit(RideMode.MOUNT_ONLY, null, parsed, false);
    }

    @Override
    public void placeBoatNearby() {
        startExplicit(RideMode.MOUNT_ONLY, null, VehicleKind.BOAT, false);
        this.targetEntityId = -1;
        this.pendingBoatPlacePos = null;
    }

    @Override
    public void dismount(boolean pickupBoat) {
        if (ctx == null || ctx.player() == null) {
            cancel();
            return;
        }
        if (ctx.player().isPassenger()) {
            Entity vehicle = ctx.player().getVehicle();
            if (pickupBoat && vehicle instanceof AbstractBoat) {
                placedBoatEntityId = vehicle.getId();
            }
            this.mode = RideMode.MOUNT_ONLY;
            this.phase = RidePhase.DISMOUNTING;
            this.pickupBoatAfterDismount = pickupBoat;
            this.phaseTicks = 0;
            this.goal = null;
            this.needsSegmentCleanup = false;
            this.lastWasTemporary = false;
        } else if (pickupBoat) {
            pickupNearbyBoat();
        } else {
            cancel();
        }
    }

    @Override
    public void pickupNearbyBoat() {
        this.mode = RideMode.MOUNT_ONLY;
        this.phase = RidePhase.RECLAIM_BOAT;
        this.goal = null;
        this.requiredKind = VehicleKind.BOAT;
        this.pickupBoatAfterDismount = true;
        this.phaseTicks = 0;
        this.needsSegmentCleanup = false;
        this.lastWasTemporary = false;
    }

    @Override
    public void cancel() {
        boolean wasTemp = this.mode == RideMode.AUTO_BOAT_ASSIST;
        boolean hadGround = this.usedGroundPathing;
        resetInternal(false);
        this.lastWasTemporary = wasTemp;
        if (wasTemp && hadGround) {
            this.needsSegmentCleanup = true;
        }
    }

    @Override
    public RideMode getMode() {
        return mode;
    }

    @Override
    public RidePhase getPhase() {
        return phase;
    }

    @Override
    public String getActiveVehicleKind() {
        return activeVehicleKind != null && activeVehicleKind != VehicleKind.UNKNOWN
                ? activeVehicleKind.canonicalName()
                : "none";
    }

    @Override
    public Goal getGoal() {
        return goal;
    }

    @Override
    public String statusSummary() {
        return String.format(Locale.ROOT,
                "mode=%s phase=%s vehicle=%s autoBoat=%s windCharge=%s",
                mode.name(),
                phase.name(),
                getActiveVehicleKind(),
                Baritone.settings().autoBoatOnWater.value,
                Baritone.settings().allowWindCharge.value);
    }

    // ---- IBaritoneProcess contract ----

    @Override
    public boolean isActive() {
        if (needsSegmentCleanup) {
            return true;
        }
        if (mode != RideMode.OFF) {
            return true;
        }
        return tryTriggerAutoBoatAssist();
    }

    @Override
    public boolean isTemporary() {
        if (mode == RideMode.AUTO_BOAT_ASSIST) {
            return true;
        }
        if (mode == RideMode.OFF) {
            return lastWasTemporary;
        }
        return false;
    }

    @Override
    public double priority() {
        if (needsSegmentCleanup) {
            return lastWasTemporary ? AUTO_BOAT_PRIORITY : EXPLICIT_RIDE_PRIORITY;
        }
        return mode == RideMode.AUTO_BOAT_ASSIST ? AUTO_BOAT_PRIORITY : EXPLICIT_RIDE_PRIORITY;
    }

    @Override
    public String displayName0() {
        if (needsSegmentCleanup) {
            return "Ride Cleanup";
        }
        return "Ride [" + mode.name() + "/" + phase.name() + ":" + getActiveVehicleKind() + "]";
    }

    @Override
    public void onLostControl() {
        resetInternal(true);
    }

    @Override
    public PathingCommand onTick(boolean calcFailed, boolean isSafeToCancel) {
        lastControlTick = tickCounter;

        if (needsSegmentCleanup) {
            if (!isSafeToCancel) {
                return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
            }
            needsSegmentCleanup = false;
            if (baritone != null && baritone.getInputOverrideHandler() != null) {
                VehicleControlOutput.clearInputs(baritone.getInputOverrideHandler());
            }
            appliedVehicleInputsLastTick = false;
            // Preserve lastWasTemporary so PathingControlManager.executeProcesses() (checked AFTER onTick)
            // and next tick's preTick() still see isTemporary() == true and NEVER kill the resumed worker!
            return new PathingCommand(null, PathingCommandType.CANCEL_AND_SET_GOAL);
        }

        if (mode == RideMode.OFF || ctx == null || ctx.player() == null || ctx.world() == null) {
            resetInternal(false);
            return new PathingCommand(null, PathingCommandType.DEFER);
        }

        phaseTicks++;
        LocalPlayer player = ctx.player();

        return switch (phase) {
            case FIND_OR_PLACE_VEHICLE -> tickFindOrPlaceVehicle(player, calcFailed);
            case EQUIP_GEAR -> tickEquipGear(player);
            case MOUNTING -> tickMounting(player);
            case ROUTING -> tickRouting(player);
            case DISMOUNTING -> tickDismounting(player);
            case RECLAIM_BOAT -> tickReclaimBoat(player);
            case IDLE -> finishProcess(false);
        };
    }

    // ---- Pure decision helpers (headless-testable) ----

    /**
     * Pure gate deciding whether non-disruptive {@code autoBoatOnWater} should temporarily engage
     * for a lower-priority walking goal.
     */
    public static boolean shouldEngageAutoBoat(
            boolean autoBoatEnabled,
            boolean alreadyRiding,
            boolean hasBoatItem,
            boolean hasActiveGoal,
            int forwardWaterRun,
            int minWaterRun,
            boolean suppressed
    ) {
        if (!autoBoatEnabled || alreadyRiding || !hasBoatItem || !hasActiveGoal || suppressed) {
            return false;
        }
        return forwardWaterRun >= Math.max(4, minWaterRun);
    }

    /**
     * Pure check determining whether a lower-priority controlling process is eligible for temporary
     * {@code autoBoatOnWater} assistance (travel/explore goals rather than mining/building/farming/crafting).
     */
    public static boolean isProcessEligibleForAutoBoat(IBaritoneProcess proc) {
        if (proc == null) {
            return false;
        }
        return proc instanceof CustomGoalProcess
                || proc instanceof ExploreProcess
                || proc instanceof RealisticExplorerProcess
                || proc instanceof FollowProcess
                || proc instanceof GetToBlockProcess;
    }

    /**
     * Pure helper extracting a representative {@link BlockPos} from common Baritone {@link Goal} types.
     */
    public static BlockPos extractGoalPos(Goal g, BlockPos fallbackOrigin) {
        if (g == null) {
            return null;
        }
        if (g instanceof GoalBlock gb) {
            return gb.getGoalPos();
        }
        if (g instanceof GoalTwoBlocks gt) {
            return gt.getGoalPos();
        }
        if (g instanceof GoalNear gn) {
            return gn.getGoalPos();
        }
        if (g instanceof GoalXZ gxz) {
            int y = fallbackOrigin != null ? fallbackOrigin.getY() : 64;
            return new BlockPos(gxz.getX(), y, gxz.getZ());
        }
        if (g instanceof GoalComposite composite && composite.goals().length > 0) {
            BlockPos best = null;
            double bestDistSq = Double.POSITIVE_INFINITY;
            for (Goal sub : composite.goals()) {
                BlockPos p = extractGoalPos(sub, fallbackOrigin);
                if (p != null) {
                    double d = fallbackOrigin != null ? p.distSqr(fallbackOrigin) : 0.0;
                    if (d < bestDistSq) {
                        bestDistSq = d;
                        best = p;
                    }
                }
            }
            return best;
        }
        return null;
    }

    // ---- Phase implementations ----

    private boolean tryTriggerAutoBoatAssist() {
        if (!Baritone.settings().autoBoatOnWater.value || tickCounter < suppressAutoBoatUntilTick) {
            return false;
        }
        if ((tickCounter % 5L) != 0L) {
            return false;
        }
        if (ctx == null || ctx.player() == null || ctx.world() == null) {
            return false;
        }
        LocalPlayer player = ctx.player();
        if (player.isPassenger()) {
            return false;
        }
        Goal activeGoal = baritone.getPathingBehavior().getGoal();
        if (activeGoal == null) {
            return false;
        }
        Optional<IBaritoneProcess> controller = baritone.getPathingControlManager().mostRecentInControl();
        if (controller.isPresent() && !isProcessEligibleForAutoBoat(controller.get())) {
            return false;
        }
        BlockPos feet = ctx.playerFeet();
        BlockPos goalPos = extractGoalPos(activeGoal, feet);
        if (goalPos == null || activeGoal.isInGoal(feet)) {
            return false;
        }
        boolean hasBoat = VehicleClassifier.findBoatSlot(player) != -1;
        if (!hasBoat) {
            return false;
        }
        BlockQuery query = VehicleRoutePlanner.fromBlockStateInterface(currentBsi());
        int minRun = Baritone.settings().rideAutoBoatMinWaterRun.value;
        int waterRun = VehicleRoutePlanner.measureForwardWaterRun(query, feet, goalPos, Math.max(24, minRun + 8));
        if (!shouldEngageAutoBoat(true, false, true, true, waterRun, minRun, false)) {
            return false;
        }

        // Engage non-disruptive temporary boat crossing assist!
        this.mode = RideMode.AUTO_BOAT_ASSIST;
        this.phase = RidePhase.FIND_OR_PLACE_VEHICLE;
        this.goal = activeGoal;
        this.requiredKind = VehicleKind.BOAT;
        this.activeVehicleKind = VehicleKind.BOAT;
        this.targetEntityId = -1;
        this.placedBoatEntityId = -1;
        this.pendingBoatPlacePos = null;
        this.pickupBoatAfterDismount = Baritone.settings().ridePickupPlacedBoat.value;
        this.autoBoatHasEnteredWater = false;
        this.currentWaypoints = List.of();
        this.waypointIndex = 0;
        this.phaseTicks = 0;
        this.stallTicks = 0;
        this.usedGroundPathing = false;
        this.needsSegmentCleanup = false;
        this.lastWasTemporary = true;
        this.boatController.reset();
        return true;
    }

    private PathingCommand tickFindOrPlaceVehicle(LocalPlayer player, boolean calcFailed) {
        // Already riding a usable vehicle?
        if (player.isPassenger() && player.getVehicle() != null) {
            VehicleSnapshot ridden = VehicleSnapshot.fromEntity(player.getVehicle(), player);
            if (ridden.kind().isSteerable() && (requiredKind == null || ridden.kind() == requiredKind)) {
                activeVehicleKind = ridden.kind();
                targetEntityId = ridden.entityId();
                if (mode == RideMode.MOUNT_ONLY) {
                    return finishProcess(false);
                }
                transitionPhase(RidePhase.ROUTING);
                return tickRouting(player);
            }
        }

        // If we just placed a boat, check whether the spawned AbstractBoat entity appeared
        if (pendingBoatPlacePos != null) {
            Entity spawned = findNearestBoatNear(pendingBoatPlacePos, 4.5);
            if (spawned != null) {
                targetEntityId = spawned.getId();
                placedBoatEntityId = spawned.getId();
                activeVehicleKind = VehicleKind.BOAT;
                pendingBoatPlacePos = null;
                transitionPhase(RidePhase.MOUNTING);
                return tickMounting(player);
            }
            if (phaseTicks > 25) {
                pendingBoatPlacePos = null;
            }
        }

        // Check existing target entity or scan nearby entities
        Entity target = findEntityById(targetEntityId);
        PlayerRideGear gear = PlayerRideGear.fromPlayer(player);
        boolean autoEquip = Baritone.settings().rideAutoEquipSaddle.value;
        if (target == null || !target.isAlive()) {
            target = findBestNearbyVehicleEntity(player, gear, autoEquip);
            targetEntityId = target != null ? target.getId() : -1;
        }

        if (target != null) {
            VehicleSnapshot snap = VehicleSnapshot.fromEntity(target, player);
            activeVehicleKind = snap.kind();
            Readiness readiness = VehicleClassifier.evaluateReadiness(snap, gear, autoEquip);
            if (!readiness.usable()) {
                targetEntityId = -1;
                return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
            }
            double reach = Math.max(2.6, ctx.playerController().getEntityReachDistance() - 0.35);
            double dist = player.position().distanceTo(target.position());
            if (dist <= reach) {
                if (readiness.gearRequirement() == GearRequirement.EQUIP_SADDLE
                        || readiness.gearRequirement() == GearRequirement.EQUIP_HARNESS) {
                    transitionPhase(RidePhase.EQUIP_GEAR);
                    return tickEquipGear(player);
                }
                transitionPhase(RidePhase.MOUNTING);
                return tickMounting(player);
            }
            if (calcFailed || phaseTicks > 240) {
                logDirect("Unable to reach " + snap.displayName() + "; stopping ride.");
                return finishProcess(true);
            }
            usedGroundPathing = true;
            return new PathingCommand(new GoalNear(target.blockPosition(), 2), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
        }

        // No nearby entity found: if boat mode / water crossing and player carries a boat, place one!
        if ((requiredKind == null || requiredKind == VehicleKind.BOAT) && gear.hasBoat()) {
            return tickPlaceCarriedBoat(player, calcFailed);
        }

        logDirect("No suitable steerable vehicle or mount found within "
                + String.format(Locale.ROOT, "%.0f", Baritone.settings().rideMountSearchRadius.value) + " blocks.");
        return finishProcess(false);
    }

    private PathingCommand tickPlaceCarriedBoat(LocalPlayer player, boolean calcFailed) {
        int boatSlot = VehicleClassifier.findBoatSlot(player);
        if (boatSlot == -1) {
            return finishProcess(false);
        }
        BlockQuery query = VehicleRoutePlanner.fromBlockStateInterface(currentBsi());
        BlockPos goalPos = extractGoalPos(goal, ctx.playerFeet());
        BlockPos launch = VehicleRoutePlanner.findBoatLaunchSpot(query, ctx.playerFeet(), goalPos, 10, failedLaunchSpots);
        if (launch == null && !failedLaunchSpots.isEmpty()) {
            failedLaunchSpots.clear();
            launch = VehicleRoutePlanner.findBoatLaunchSpot(query, ctx.playerFeet(), goalPos, 10, null);
        }
        if (launch == null) {
            logDirect("No clear water or ice launch spot found nearby for boat placement.");
            return finishProcess(false);
        }

        boolean launchIsWater = !ctx.world().getFluidState(launch).isEmpty();
        Vec3 aimTarget = new Vec3(launch.getX() + 0.5, launchIsWater ? launch.getY() + 0.85 : launch.getY() + 0.05, launch.getZ() + 0.5);
        double placeReach = Math.min(4.2, Math.max(3.5, ctx.playerController().getBlockReachDistance() - 0.3));
        double eyeDist = ctx.playerHead().distanceTo(aimTarget);
        if (eyeDist > placeReach) {
            if (calcFailed) {
                launchCalcFailedTicks++;
                failedLaunchSpots.add(launch.immutable());
                if (launchCalcFailedTicks >= 4) {
                    return finishProcess(true);
                }
                return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
            }
            if (phaseTicks > 180) {
                return finishProcess(true);
            }
            usedGroundPathing = true;
            BlockPos shoreStand = VehicleRoutePlanner.findDryShoreStandNear(query, launch, ctx.playerFeet());
            Goal approachGoal = shoreStand != null
                    ? new GoalBlock(shoreStand)
                    : new GoalNear(launch, 2);
            if (approachGoal.isInGoal(ctx.playerFeet())) {
                approachGoal = new GoalBlock(launch);
            }
            return new PathingCommand(approachGoal, PathingCommandType.REVALIDATE_GOAL_AND_PATH);
        }
        launchCalcFailedTicks = 0;

        InteractionHand boatHand = (boatSlot == VehicleClassifier.OFFHAND_SLOT)
                ? InteractionHand.OFF_HAND
                : InteractionHand.MAIN_HAND;
        if (boatHand == InteractionHand.MAIN_HAND && !ensureSlotOnHotbar(player, boatSlot)) {
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        Rotation rot = RotationUtils.calcRotationFromVec3d(ctx.playerHead(), aimTarget, ctx.playerRotations());
        baritone.getLookBehavior().updateTarget(rot, true, true);
        boolean slewWait = Baritone.settings().slewRateAiming.value && !baritone.getLookBehavior().isAimSettled(12.0);
        if (slewWait && phaseTicks < 20) {
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        if (interactCooldownTicks <= 0) {
            boolean teleportAim = !Baritone.settings().slewRateAiming.value && !Baritone.settings().humanMode.value;
            float prevYaw = player.getYRot();
            float prevPitch = player.getXRot();
            if (teleportAim) {
                player.setYRot(rot.getYaw());
                player.setXRot(rot.getPitch());
            }
            try {
                // BoatItem places via Item.use() raycast (ClipContext.Fluid.ANY) along player's look vector!
                ctx.playerController().processRightClick(player, ctx.world(), boatHand);
                if (!launchIsWater) {
                    BlockHitResult hit = new BlockHitResult(aimTarget, Direction.UP, launch.below(), false);
                    ctx.playerController().processRightClickBlock(player, ctx.world(), boatHand, hit);
                }
            } finally {
                if (teleportAim && Baritone.settings().freeLook.value) {
                    player.setYRot(prevYaw);
                    player.setXRot(prevPitch);
                }
            }
            pendingBoatPlacePos = launch;
            interactCooldownTicks = 6;
            phaseTicks = 0;
        }
        return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
    }

    private PathingCommand tickEquipGear(LocalPlayer player) {
        Entity target = findEntityById(targetEntityId);
        if (target == null || !target.isAlive()) {
            transitionPhase(RidePhase.FIND_OR_PLACE_VEHICLE);
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        VehicleSnapshot snap = VehicleSnapshot.fromEntity(target, player);
        Readiness readiness = VehicleClassifier.evaluateReadiness(
                snap, PlayerRideGear.fromPlayer(player), Baritone.settings().rideAutoEquipSaddle.value);
        if (readiness.gearRequirement() != GearRequirement.EQUIP_SADDLE
                && readiness.gearRequirement() != GearRequirement.EQUIP_HARNESS) {
            transitionPhase(RidePhase.MOUNTING);
            return tickMounting(player);
        }
        int slot = VehicleClassifier.findGearSlot(player, readiness.gearRequirement());
        if (slot == -1) {
            return finishProcess(false);
        }
        InteractionHand gearHand = (slot == VehicleClassifier.OFFHAND_SLOT)
                ? InteractionHand.OFF_HAND
                : InteractionHand.MAIN_HAND;
        if (gearHand == InteractionHand.MAIN_HAND && !ensureSlotOnHotbar(player, slot)) {
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        Rotation rot = RotationUtils.calcRotationFromVec3d(ctx.playerHead(), target.getBoundingBox().getCenter(), ctx.playerRotations());
        baritone.getLookBehavior().updateTarget(rot, true, true);
        if (interactCooldownTicks <= 0) {
            ctx.playerController().interactEntity(player, target, gearHand);
            interactCooldownTicks = 6;
        }
        if (phaseTicks > 40) {
            transitionPhase(RidePhase.MOUNTING);
        }
        return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
    }

    private PathingCommand tickMounting(LocalPlayer player) {
        if (player.isPassenger() && player.getVehicle() != null) {
            VehicleSnapshot ridden = VehicleSnapshot.fromEntity(player.getVehicle(), player);
            activeVehicleKind = ridden.kind();
            targetEntityId = ridden.entityId();
            if (mode == RideMode.MOUNT_ONLY) {
                logDirect("Mounted " + ridden.displayName() + ".");
                return finishProcess(false);
            }
            transitionPhase(RidePhase.ROUTING);
            return tickRouting(player);
        }

        Entity target = findEntityById(targetEntityId);
        if (target == null || !target.isAlive() || phaseTicks > MAX_MOUNT_ATTEMPT_TICKS) {
            targetEntityId = -1;
            transitionPhase(RidePhase.FIND_OR_PLACE_VEHICLE);
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        double reach = Math.max(2.6, ctx.playerController().getEntityReachDistance() - 0.35);
        if (player.position().distanceTo(target.position()) > reach) {
            usedGroundPathing = true;
            return new PathingCommand(new GoalNear(target.blockPosition(), 2), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
        }

        // For Strider/Pig, equip steering stick before boarding so steering works immediately
        VehicleSnapshot snap = VehicleSnapshot.fromEntity(target, player);
        selectSteeringStickIfNeeded(player, snap.kind());

        Rotation rot = RotationUtils.calcRotationFromVec3d(ctx.playerHead(), target.getBoundingBox().getCenter(), ctx.playerRotations());
        baritone.getLookBehavior().updateTarget(rot, true, true);
        if (interactCooldownTicks <= 0) {
            ctx.playerController().interactEntity(player, target, InteractionHand.MAIN_HAND);
            interactCooldownTicks = 6;
        }
        return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
    }

    private PathingCommand tickRouting(LocalPlayer player) {
        if (!player.isPassenger() || player.getVehicle() == null) {
            VehicleControlOutput.clearInputs(baritone.getInputOverrideHandler());
            appliedVehicleInputsLastTick = false;
            if (mode == RideMode.AUTO_BOAT_ASSIST) {
                return finishProcess(false);
            }
            transitionPhase(RidePhase.FIND_OR_PLACE_VEHICLE);
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        Entity vehicleEntity = player.getVehicle();
        VehicleSnapshot snap = VehicleSnapshot.fromEntity(vehicleEntity, player);
        activeVehicleKind = snap.kind();

        if (!snap.kind().isSteerable()) {
            transitionPhase(RidePhase.DISMOUNTING);
            return tickDismounting(player);
        }

        if (mode == RideMode.AUTO_BOAT_ASSIST && snap.inWater()) {
            autoBoatHasEnteredWater = true;
        }

        BlockPos vehiclePos = vehicleEntity.blockPosition();
        BlockPos goalPosEarly = extractGoalPos(goal, vehiclePos);
        if (isVehicleAtGoal(snap, vehiclePos, goal, goalPosEarly)) {
            VehicleControlOutput.clearInputs(baritone.getInputOverrideHandler());
            appliedVehicleInputsLastTick = false;
            logDirect("Arrived at goal on " + snap.displayName() + ".");
            if (mode == RideMode.AUTO_BOAT_ASSIST || Baritone.settings().rideDismountOnArrival.value) {
                transitionPhase(RidePhase.DISMOUNTING);
                return tickDismounting(player);
            }
            return finishProcess(false);
        }

        // In AUTO_BOAT_ASSIST, once the boat reaches dry shore after crossing water, dismount & reclaim
        if (mode == RideMode.AUTO_BOAT_ASSIST && autoBoatHasEnteredWater
                && !snap.inWater() && snap.onGround() && !snap.onIce()) {
            VehicleControlOutput.clearInputs(baritone.getInputOverrideHandler());
            appliedVehicleInputsLastTick = false;
            transitionPhase(RidePhase.DISMOUNTING);
            return tickDismounting(player);
        }

        // Stall progress watchdog
        if (lastProgressPos == null || snap.position().distanceToSqr(lastProgressPos) > 0.25 * 0.25) {
            lastProgressPos = snap.position();
            stallTicks = 0;
        } else {
            stallTicks++;
        }
        // If a boat reaches the far bank (no remaining water ahead toward a dry goal), dismount
        // promptly instead of ramming the stone bank for 8 seconds until STALL_ABORT_TICKS!
        if (snap.kind() == VehicleKind.BOAT && stallTicks >= 12 && goalPosEarly != null
                && (autoBoatHasEnteredWater || mode == RideMode.TRAVEL)) {
            BlockQuery shoreQuery = VehicleRoutePlanner.fromBlockStateInterface(currentBsi());
            int remainingWater = VehicleRoutePlanner.measureForwardWaterRun(shoreQuery, vehiclePos, goalPosEarly, 6);
            boolean goalDry = ctx.world().getFluidState(goalPosEarly).isEmpty()
                    && ctx.world().getFluidState(goalPosEarly.below()).isEmpty();
            if (remainingWater <= 1 && (mode == RideMode.AUTO_BOAT_ASSIST || goalDry)) {
                VehicleControlOutput.clearInputs(baritone.getInputOverrideHandler());
                appliedVehicleInputsLastTick = false;
                if (mode == RideMode.TRAVEL && goalDry && goal != null && !goal.isInGoal(vehiclePos)) {
                    handoffGoalToGroundOnFinish = true;
                }
                transitionPhase(RidePhase.DISMOUNTING);
                return tickDismounting(player);
            }
        }
        if (stallTicks >= STALL_ABORT_TICKS) {
            VehicleControlOutput.clearInputs(baritone.getInputOverrideHandler());
            appliedVehicleInputsLastTick = false;
            if (mode == RideMode.AUTO_BOAT_ASSIST) {
                transitionPhase(RidePhase.DISMOUNTING);
                return tickDismounting(player);
            }
            logDirect("Vehicle stalled on " + snap.displayName() + "; pausing ride.");
            return finishProcess(false);
        }

        // Replan route periodically or when depleted / stalled
        int replanInterval = Math.max(5, Baritone.settings().rideReplanIntervalTicks.value);
        BlockPos goalPos = extractGoalPos(goal, vehiclePos);
        if (goalPos == null) {
            return finishProcess(false);
        }
        if (currentWaypoints.isEmpty() || waypointIndex >= currentWaypoints.size()
                || (tickCounter - lastRouteTick) >= replanInterval
                || stallTicks == STALL_REPLAN_TICKS) {
            BlockQuery query = VehicleRoutePlanner.fromBlockStateInterface(currentBsi());
            RoutePlan plan = VehicleRoutePlanner.planRoute(
                    query, snap, vehiclePos, goalPos, ROUTE_MAX_NODES, Baritone.settings().rideUseCamelDash.value);
            currentWaypoints = plan.waypoints();
            waypointIndex = currentWaypoints.size() > 1 ? 1 : 0;
            lastRouteTick = tickCounter;
        }

        // Advance waypoints as we reach them
        double wpRadius = (snap.kind() == VehicleKind.BOAT || snap.kind() == VehicleKind.HAPPY_GHAST) ? 2.5 : 1.75;
        while (waypointIndex < currentWaypoints.size() - 1) {
            Vec3 wpVec = currentWaypoints.get(waypointIndex).centerVec();
            double dist = snap.kind().uses3DPitchSteering()
                    ? snap.position().distanceTo(wpVec)
                    : Math.hypot(wpVec.x - snap.position().x, wpVec.z - snap.position().z);
            if (dist <= wpRadius) {
                waypointIndex++;
            } else {
                break;
            }
        }

        Waypoint activeWp = !currentWaypoints.isEmpty() && waypointIndex < currentWaypoints.size()
                ? currentWaypoints.get(waypointIndex)
                : new Waypoint(goalPos, false, false, false, snap.onIce());
        Vec3 targetVec = activeWp.centerVec();
        Vec3 nextVec = (waypointIndex + 1 < currentWaypoints.size())
                ? currentWaypoints.get(waypointIndex + 1).centerVec()
                : null;

        // If AUTO_BOAT_ASSIST has arrived at its shore-landing waypoint, dismount & reclaim
        if (mode == RideMode.AUTO_BOAT_ASSIST && activeWp.isShoreLanding()
                && Math.hypot(targetVec.x - snap.position().x, targetVec.z - snap.position().z) <= 2.2) {
            VehicleControlOutput.clearInputs(baritone.getInputOverrideHandler());
            appliedVehicleInputsLastTick = false;
            transitionPhase(RidePhase.DISMOUNTING);
            return tickDismounting(player);
        }

        VehicleControlOutput control = computeVehicleControl(player, snap, activeWp, targetVec, nextVec);
        control.applyTo(baritone.getInputOverrideHandler(), baritone.getLookBehavior());
        appliedVehicleInputsLastTick = true;

        if (control.rightClickBoost() && boostCooldownTicks <= 0) {
            ctx.playerController().processRightClick(player, ctx.world(), InteractionHand.MAIN_HAND);
            boostCooldownTicks = 45;
        }
        if (control.sneak()) {
            transitionPhase(RidePhase.DISMOUNTING);
        }

        // Keep foot pathing paused while steering the vehicle directly
        return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
    }

    private VehicleControlOutput computeVehicleControl(
            LocalPlayer player,
            VehicleSnapshot snap,
            Waypoint activeWp,
            Vec3 targetVec,
            Vec3 nextVec
    ) {
        float jumpScale = player.getJumpRidingScale();
        return switch (snap.kind()) {
            case BOAT -> boatController.computeTick(
                    snap,
                    targetVec,
                    nextVec,
                    snap.onIce() || activeWp.isIceSurface(),
                    Baritone.settings().rideIceCornerSlowdown.value,
                    0.9
            );
            case HORSE -> MountSteeringController.computeHorseTick(
                    snap,
                    targetVec,
                    activeWp.requiresJump(),
                    Math.max(1.0, activeWp.pos().getY() - snap.position().y),
                    jumpScale,
                    0.8
            );
            case CAMEL -> MountSteeringController.computeCamelTick(
                    snap,
                    targetVec,
                    activeWp.requiresDash(),
                    jumpScale,
                    Baritone.settings().rideUseCamelDash.value,
                    0.9
            );
            case HAPPY_GHAST -> MountSteeringController.computeHappyGhastTick(
                    snap,
                    targetVec,
                    false,
                    1.4
            );
            case NAUTILUS -> MountSteeringController.computeNautilusTick(
                    snap,
                    targetVec,
                    jumpScale,
                    Baritone.settings().rideUseNautilusDash.value,
                    1.0
            );
            case STRIDER, PIG -> {
                boolean healthyStick = selectSteeringStickIfNeeded(player, snap.kind());
                yield MountSteeringController.computeItemSteeredTick(
                        snap,
                        targetVec,
                        Baritone.settings().rideUseItemSteerBoost.value,
                        healthyStick,
                        boostCooldownTicks,
                        0.85
                );
            }
            case MINECART -> MountSteeringController.computeMinecartTick(snap, targetVec, 1.0, stallTicks);
            case UNKNOWN -> VehicleControlOutput.IDLE;
        };
    }

    private PathingCommand tickDismounting(LocalPlayer player) {
        if (!player.isPassenger() || player.getVehicle() == null) {
            VehicleControlOutput.clearInputs(baritone.getInputOverrideHandler());
            appliedVehicleInputsLastTick = false;
            if (pickupBoatAfterDismount && placedBoatEntityId >= 0 && Baritone.settings().ridePickupPlacedBoat.value) {
                transitionPhase(RidePhase.RECLAIM_BOAT);
                return tickReclaimBoat(player);
            }
            return finishProcess(false);
        }

        Entity vehicle = player.getVehicle();
        VehicleSnapshot snap = VehicleSnapshot.fromEntity(vehicle, player);
        if (snap.kind() == VehicleKind.HAPPY_GHAST && !snap.onGround() && phaseTicks < MAX_DISMOUNT_TICKS - 10) {
            // Safely descend airborne Happy Ghast to ground before dismounting!
            Vec3 belowTarget = new Vec3(snap.position().x, snap.position().y - 6.0, snap.position().z);
            VehicleControlOutput descend = MountSteeringController.computeHappyGhastTick(snap, belowTarget, true, 1.5);
            descend.applyTo(baritone.getInputOverrideHandler(), baritone.getLookBehavior());
            appliedVehicleInputsLastTick = true;
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        VehicleControlOutput.dismount().applyTo(baritone.getInputOverrideHandler(), baritone.getLookBehavior());
        appliedVehicleInputsLastTick = true;
        if (phaseTicks > MAX_DISMOUNT_TICKS) {
            VehicleControlOutput.clearInputs(baritone.getInputOverrideHandler());
            appliedVehicleInputsLastTick = false;
            return finishProcess(false);
        }
        return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
    }

    private PathingCommand tickReclaimBoat(LocalPlayer player) {
        if (phaseTicks > MAX_RECLAIM_TICKS || !hasEmptyInventorySlot(player)) {
            return finishProcess(false);
        }

        Entity boat = placedBoatEntityId >= 0 ? findEntityById(placedBoatEntityId) : findNearestBoatNear(ctx.playerFeet(), 6.0);
        if (boat instanceof AbstractBoat) {
            sawBoatEntityDuringReclaim = true;
            reclaimDropWaitTicks = 0;
            VehicleSnapshot snap = VehicleSnapshot.fromEntity(boat, player);
            // Never smash a chest boat containing items — and because Minecraft does NOT sync chest-boat
            // inventory contents to the client until opened, conservatively refuse to break any chest boat
            // that was not freshly placed empty by RideProcess itself!
            if (snap.chestHasItems() || (snap.hasChest() && boat.getId() != placedBoatEntityId)) {
                logDirect("Skipping boat pickup: chest boat may contain items.");
                return finishProcess(false);
            }
            double dist = player.position().distanceTo(boat.position());
            if (dist > 3.2) {
                usedGroundPathing = true;
                return new PathingCommand(new GoalNear(boat.blockPosition(), 2), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
            }
            Rotation rot = RotationUtils.calcRotationFromVec3d(ctx.playerHead(), boat.getBoundingBox().getCenter(), ctx.playerRotations());
            baritone.getLookBehavior().updateTarget(rot, true, true);
            if (interactCooldownTicks <= 0) {
                ctx.playerController().attackEntity(player, boat);
                interactCooldownTicks = 3;
            }
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        // Boat entity broken -> collect dropped boat item if nearby
        ItemEntity droppedBoat = findNearbyDroppedBoat(player, 6.0);
        if (droppedBoat != null) {
            reclaimDropWaitTicks = 0;
            if (player.position().distanceTo(droppedBoat.position()) <= 1.4) {
                return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
            }
            usedGroundPathing = true;
            return new PathingCommand(new GoalBlock(droppedBoat.blockPosition()), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
        }

        // Wait up to 15 ticks after breaking the boat for the server ItemEntity spawn packet to arrive
        if (sawBoatEntityDuringReclaim && reclaimDropWaitTicks < 15) {
            reclaimDropWaitTicks++;
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        return finishProcess(false);
    }

    // ---- Helpers ----

    private static boolean isVehicleAtGoal(VehicleSnapshot snap, BlockPos vehiclePos, Goal goal, BlockPos goalPos) {
        if (goal == null) {
            return false;
        }
        if (goal.isInGoal(vehiclePos)) {
            return true;
        }
        if (goalPos == null || snap == null || snap.position() == null) {
            return false;
        }
        double radius = switch (snap.kind()) {
            case HAPPY_GHAST -> 3.8;
            case BOAT, CAMEL, NAUTILUS -> 2.1;
            default -> 1.6;
        };
        double dx = (goalPos.getX() + 0.5) - snap.position().x;
        double dz = (goalPos.getZ() + 0.5) - snap.position().z;
        if (snap.kind().uses3DPitchSteering()) {
            double dy = (goalPos.getY() + 0.5) - snap.position().y;
            return dx * dx + dy * dy + dz * dz <= radius * radius;
        }
        return dx * dx + dz * dz <= radius * radius;
    }

    private void startExplicit(RideMode newMode, Goal newGoal, VehicleKind filter, boolean pickupOnEnd) {
        if (baritone != null && baritone.getInputOverrideHandler() != null) {
            VehicleControlOutput.clearInputs(baritone.getInputOverrideHandler());
        }
        this.mode = newMode;
        this.phase = RidePhase.FIND_OR_PLACE_VEHICLE;
        this.goal = newGoal;
        this.requiredKind = filter;
        this.activeVehicleKind = filter != null ? filter : VehicleKind.UNKNOWN;
        this.targetEntityId = -1;
        this.pendingBoatPlacePos = null;
        this.failedLaunchSpots.clear();
        this.launchCalcFailedTicks = 0;
        this.reclaimDropWaitTicks = 0;
        this.sawBoatEntityDuringReclaim = false;
        this.pickupBoatAfterDismount = pickupOnEnd;
        this.autoBoatHasEnteredWater = false;
        this.handoffGoalToGroundOnFinish = false;
        this.currentWaypoints = List.of();
        this.waypointIndex = 0;
        this.phaseTicks = 0;
        this.stallTicks = 0;
        this.lastProgressPos = null;
        this.usedGroundPathing = false;
        this.needsSegmentCleanup = false;
        this.lastWasTemporary = false;
        this.appliedVehicleInputsLastTick = false;
        this.boatController.reset();
    }

    /** Package-private test hook verifying temporary AUTO_BOAT_ASSIST priority and cleanup transitions. */
    void engageAutoBoatForTest(Goal assistGoal, boolean usedGround) {
        this.mode = RideMode.AUTO_BOAT_ASSIST;
        this.phase = RidePhase.ROUTING;
        this.goal = assistGoal;
        this.requiredKind = VehicleKind.BOAT;
        this.activeVehicleKind = VehicleKind.BOAT;
        this.usedGroundPathing = usedGround;
        this.needsSegmentCleanup = false;
        this.lastWasTemporary = true;
    }

    private BlockStateInterface currentBsi() {
        return (baritone != null && baritone.bsi != null) ? baritone.bsi : new BlockStateInterface(ctx);
    }

    private void transitionPhase(RidePhase next) {
        this.phase = next;
        this.phaseTicks = 0;
        this.stallTicks = 0;
        this.lastProgressPos = null;
        if (next == RidePhase.RECLAIM_BOAT) {
            this.reclaimDropWaitTicks = 0;
            this.sawBoatEntityDuringReclaim = false;
        }
    }

    private PathingCommand finishProcess(boolean suppressAutoBoat) {
        boolean wasTemp = this.mode == RideMode.AUTO_BOAT_ASSIST;
        Goal handoffGoal = (!wasTemp && this.handoffGoalToGroundOnFinish) ? this.goal : null;
        if (wasTemp || suppressAutoBoat) {
            this.suppressAutoBoatUntilTick = tickCounter + AUTO_BOAT_COOLDOWN_TICKS;
        }
        resetInternal(false);
        this.needsSegmentCleanup = false;
        this.lastWasTemporary = wasTemp;
        if (wasTemp) {
            // Immediately cancel any stale pre-water/launch path segment on this final temporary tick
            // so the underlying travel process cleanly resumes from the far shore on the next tick.
            return new PathingCommand(null, PathingCommandType.CANCEL_AND_SET_GOAL);
        }
        if (handoffGoal != null && baritone != null && ctx != null && ctx.player() != null
                && !handoffGoal.isInGoal(ctx.playerFeet())) {
            logDirect("Landed on far shore; walking final stretch to goal.");
            baritone.getCustomGoalProcess().setGoalAndPath(handoffGoal);
        }
        return new PathingCommand(null, PathingCommandType.DEFER);
    }

    private void resetInternal(boolean clearCleanup) {
        if (baritone != null && baritone.getInputOverrideHandler() != null) {
            VehicleControlOutput.clearInputs(baritone.getInputOverrideHandler());
        }
        this.mode = RideMode.OFF;
        this.phase = RidePhase.IDLE;
        this.goal = null;
        this.requiredKind = null;
        this.activeVehicleKind = VehicleKind.UNKNOWN;
        this.targetEntityId = -1;
        this.placedBoatEntityId = -1;
        this.pendingBoatPlacePos = null;
        this.failedLaunchSpots.clear();
        this.launchCalcFailedTicks = 0;
        this.reclaimDropWaitTicks = 0;
        this.sawBoatEntityDuringReclaim = false;
        this.pickupBoatAfterDismount = false;
        this.autoBoatHasEnteredWater = false;
        this.handoffGoalToGroundOnFinish = false;
        this.currentWaypoints = List.of();
        this.waypointIndex = 0;
        this.phaseTicks = 0;
        this.stallTicks = 0;
        this.lastProgressPos = null;
        this.usedGroundPathing = false;
        this.appliedVehicleInputsLastTick = false;
        this.boatController.reset();
        if (clearCleanup) {
            this.needsSegmentCleanup = false;
            this.lastWasTemporary = false;
        }
    }

    private Entity findEntityById(int id) {
        if (id < 0 || ctx == null || ctx.world() == null) {
            return null;
        }
        return ctx.world().getEntity(id);
    }

    private Entity findBestNearbyVehicleEntity(LocalPlayer player, PlayerRideGear gear, boolean autoEquip) {
        double maxDist = Math.max(4.0, Baritone.settings().rideMountSearchRadius.value);
        double maxDistSq = maxDist * maxDist;
        List<VehicleSnapshot> snaps = new ArrayList<>();
        List<Entity> entities = new ArrayList<>();
        ctx.entitiesStream().forEach(e -> {
            if (e == null || !e.isAlive() || e == player) {
                return;
            }
            if (e.distanceToSqr(player) > maxDistSq) {
                return;
            }
            VehicleKind k = VehicleSnapshot.classifyEntity(e);
            if (!k.isSteerable()) {
                return;
            }
            snaps.add(VehicleSnapshot.fromEntity(e, player));
            entities.add(e);
        });
        if (snaps.isEmpty()) {
            return null;
        }
        TerrainMedium medium = inferDesiredMedium(player);
        VehicleSnapshot best = VehicleClassifier.selectBestCandidate(
                snaps, player.position(), medium, requiredKind, gear, autoEquip);
        if (best == null) {
            return null;
        }
        for (Entity e : entities) {
            if (e.getId() == best.entityId()) {
                return e;
            }
        }
        return null;
    }

    private TerrainMedium inferDesiredMedium(LocalPlayer player) {
        if (requiredKind == VehicleKind.BOAT) return TerrainMedium.WATER;
        if (requiredKind == VehicleKind.HAPPY_GHAST) return TerrainMedium.AIR;
        if (requiredKind == VehicleKind.NAUTILUS) return TerrainMedium.UNDERWATER;
        if (requiredKind == VehicleKind.STRIDER) return TerrainMedium.LAVA;
        if (requiredKind == VehicleKind.MINECART) return TerrainMedium.RAIL;
        if (player.isUnderWater()) return TerrainMedium.UNDERWATER;
        if (player.isInWater()) return TerrainMedium.WATER;
        if (player.isInLava()) return TerrainMedium.LAVA;
        return TerrainMedium.LAND;
    }

    private Entity findNearestBoatNear(BlockPos center, double radius) {
        if (ctx == null || center == null) {
            return null;
        }
        Vec3 c = Vec3.atCenterOf(center);
        double bestSq = radius * radius;
        Entity best = null;
        for (Entity e : ctx.entities()) {
            if (e instanceof AbstractBoat && e.isAlive()) {
                double dSq = e.position().distanceToSqr(c);
                if (dSq < bestSq) {
                    bestSq = dSq;
                    best = e;
                }
            }
        }
        return best;
    }

    private ItemEntity findNearbyDroppedBoat(LocalPlayer player, double radius) {
        double bestSq = radius * radius;
        ItemEntity best = null;
        for (Entity e : ctx.entities()) {
            if (e instanceof ItemEntity ie && ie.isAlive() && VehicleClassifier.isBoatItem(ie.getItem())) {
                double dSq = ie.position().distanceToSqr(player.position());
                if (dSq < bestSq) {
                    bestSq = dSq;
                    best = ie;
                }
            }
        }
        return best;
    }

    private boolean ensureSlotOnHotbar(LocalPlayer player, int invSlot) {
        if (invSlot < 0) {
            return false;
        }
        if (invSlot < 9) {
            player.getInventory().setSelectedSlot(invSlot);
            return true;
        }
        if (!Baritone.settings().allowInventory.value) {
            return false;
        }
        baritone.getInventoryBehavior().attemptToPutOnHotbar(invSlot, h -> h == 0 || h == 8);
        return false;
    }

    private boolean selectSteeringStickIfNeeded(LocalPlayer player, VehicleKind kind) {
        GearRequirement req = kind == VehicleKind.STRIDER
                ? GearRequirement.HOLD_WARPED_FUNGUS_STICK
                : (kind == VehicleKind.PIG ? GearRequirement.HOLD_CARROT_STICK : GearRequirement.NONE);
        if (req == GearRequirement.NONE) {
            return false;
        }
        int slot = VehicleClassifier.findGearSlot(player, req);
        if (slot == -1) {
            return false;
        }
        ItemStack stack;
        if (slot == VehicleClassifier.OFFHAND_SLOT) {
            stack = player.getOffhandItem();
        } else {
            if (!ensureSlotOnHotbar(player, slot)) {
                return false;
            }
            stack = player.getInventory().getItem(slot);
        }
        if (stack.isDamageableItem() && Baritone.settings().itemSaver.value) {
            int remaining = stack.getMaxDamage() - stack.getDamageValue();
            return remaining > Baritone.settings().itemSaverThreshold.value;
        }
        return true;
    }

    private static boolean hasEmptyInventorySlot(LocalPlayer player) {
        for (int i = 0; i < 36; i++) {
            if (player.getInventory().getItem(i).isEmpty()) {
                return true;
            }
        }
        return false;
    }
}
