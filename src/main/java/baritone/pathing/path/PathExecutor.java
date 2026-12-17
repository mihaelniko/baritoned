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

package baritone.pathing.path;

import baritone.Baritone;
import baritone.api.pathing.calc.IPath;
import baritone.api.pathing.movement.ActionCosts;
import baritone.api.pathing.movement.IMovement;
import baritone.api.pathing.movement.MovementStatus;
import baritone.api.pathing.path.IPathExecutor;
import baritone.api.utils.*;
import baritone.api.utils.input.Input;
import baritone.behavior.PathingBehavior;
import baritone.pathing.calc.AbstractNodeCostSearch;
import baritone.pathing.movement.CalculationContext;
import baritone.pathing.movement.Movement;
import baritone.pathing.movement.MovementHelper;
import baritone.pathing.movement.MovementState;
import baritone.pathing.movement.movements.*;
import baritone.utils.BlockStateInterface;
import it.unimi.dsi.fastutil.longs.LongArrayFIFOQueue;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Vec3i;
import net.minecraft.world.phys.Vec3;
import java.util.*;

import static baritone.api.pathing.movement.MovementStatus.*;

/**
 * Behavior to execute a precomputed path
 *
 * @author leijurv
 */
public class PathExecutor implements IPathExecutor, Helper {

    private static final double MAX_MAX_DIST_FROM_PATH = 3;
    private static final double MAX_DIST_FROM_PATH = 2;

    /**
     * Default value is equal to 10 seconds. It's find to decrease it, but it must be at least 5.5s (110 ticks).
     * For more information, see issue #102.
     *
     * @see <a href="https://github.com/cabaletta/baritone/issues/102">Issue #102</a>
     * @see <a href="https://i.imgur.com/5s5GLnI.png"></a>
     */
    private static final double MAX_TICKS_AWAY = 200;
    private static final int MAX_SELF_MODIFIED_BLOCKS = 256;

    private final IPath path;
    private int pathPosition;
    private int ticksAway;
    private int ticksOnCurrent;
    private Double currentMovementOriginalCostEstimate;
    private Integer costEstimateIndex;
    private boolean failed;
    private boolean recalcBP = true;
    private HashSet<BlockPos> toBreak = new HashSet<>();
    private HashSet<BlockPos> toPlace = new HashSet<>();
    private HashSet<BlockPos> toWalkInto = new HashSet<>();
    private Set<BlockPos> unmodifiableToBreak = Collections.unmodifiableSet(toBreak);
    private Set<BlockPos> unmodifiableToPlace = Collections.unmodifiableSet(toPlace);
    private Set<BlockPos> unmodifiableToWalkInto = Collections.unmodifiableSet(toWalkInto);

    private final LongOpenHashSet selfModifiedBlocks = new LongOpenHashSet();
    private final LongArrayFIFOQueue selfModifiedOrder = new LongArrayFIFOQueue();

    private Vec3 stuckAnchor;
    private double bestDistToDestSq = Double.POSITIVE_INFINITY;
    private int ticksStuckRunning;

    private final PathingBehavior behavior;
    private final IPlayerContext ctx;
    private final CalculationContext boundCalcContext;

    private boolean sprintNextTick;
    private SprintJump flight;
    private int lastUnsafeSprintLogPos = -1;
    private int lastSideAscendLogPos = -1;

    public PathExecutor(PathingBehavior behavior, IPath path) {
        this(behavior, path, null);
    }

    public PathExecutor(PathingBehavior behavior, IPath path, CalculationContext calcContext) {
        this.behavior = behavior;
        this.ctx = behavior == null ? null : behavior.ctx;
        this.path = path;
        this.pathPosition = 0;
        this.boundCalcContext = calcContext;
    }

    public CalculationContext getCalculationContext() {
        return boundCalcContext != null ? boundCalcContext : behavior.secretInternalGetCalculationContext();
    }

    /**
     * Tick this executor
     *
     * @return True if a movement just finished (and the player is therefore in a "stable" state, like,
     * not sneaking out over lava), false otherwise
     */
    public boolean onTick() {
        if (flight != null && fly()) {
            return false; // mid air is not a stable state, no matter what the movement we left behind thinks
        }
        if (pathPosition == path.length() - 1) {
            pathPosition++;
        }
        if (pathPosition >= path.length()) {
            return true; // stop bugging me, I'm done
        }
        Movement movement = (Movement) path.movements().get(pathPosition);
        BetterBlockPos whereAmI = ctx.playerFeet();
        if (!movement.getValidPositions().contains(whereAmI)) {
            for (int i = 0; i < pathPosition && i < path.length(); i++) {//this happens for example when you lag out and get teleported back a couple blocks
                if (((Movement) path.movements().get(i)).getValidPositions().contains(whereAmI)) {
                    int previousPos = pathPosition;
                    pathPosition = i;
                    for (int j = pathPosition; j <= previousPos; j++) {
                        path.movements().get(j).reset();
                    }
                    onChangeInPathPosition();
                    onTick();
                    return false;
                }
            }
            for (int i = pathPosition + 3; i < path.length() - 1; i++) { //dont check pathPosition+1. the movement tells us when it's done (e.g. sneak placing)
                // also don't check pathPosition+2 because reasons
                if (((Movement) path.movements().get(i)).getValidPositions().contains(whereAmI)) {
                    if (i - pathPosition > 2) {
                        logDebug("Skipping forward " + (i - pathPosition) + " steps, to " + i);
                    }
                    //System.out.println("Double skip sundae");
                    recordCompletedRange(pathPosition, i - 1);
                    pathPosition = i - 1;
                    onChangeInPathPosition();
                    onTick();
                    return false;
                }
            }
        }
        Pair<Double, BlockPos> status = closestPathPos(path);
        if (possiblyOffPath(status, MAX_DIST_FROM_PATH)) {
            ticksAway++;
            logDebug("FAR AWAY FROM PATH FOR " + ticksAway + " TICKS. Current distance: " + status.first() + ". Threshold: " + MAX_DIST_FROM_PATH);
            if (ticksAway > MAX_TICKS_AWAY) {
                logDebug("Too far away from path for too long, cancelling path");
                cancel();
                return false;
            }
        } else {
            ticksAway = 0;
        }
        if (possiblyOffPath(status, MAX_MAX_DIST_FROM_PATH)) { // ok, stop right away, we're way too far.
            logDebug("too far from path");
            cancel();
            return false;
        }
        //long start = System.nanoTime() / 1000000L;
        BlockStateInterface bsi = behavior.baritone.bsi != null ? behavior.baritone.bsi : new BlockStateInterface(ctx);
        for (int i = pathPosition, end = Math.min(path.movements().size(), pathPosition + 12); i < end; i++) {
            Movement m = (Movement) path.movements().get(i);
            if (m.toBreakAll().length == 0 && m.getPositionToPlace() == null) {
                continue;
            }
            List<BlockPos> prevBreak = m.toBreak(bsi);
            List<BlockPos> prevPlace = m.toPlace(bsi);
            List<BlockPos> prevWalkInto = m.toWalkInto(bsi);
            m.resetBlockCache();
            if (!prevBreak.equals(m.toBreak(bsi))) {
                recalcBP = true;
            }
            if (!prevPlace.equals(m.toPlace(bsi))) {
                recalcBP = true;
            }
            if (!prevWalkInto.equals(m.toWalkInto(bsi))) {
                recalcBP = true;
            }
        }
        boolean bpChangedThisTick = recalcBP;
        if (recalcBP) {
            HashSet<BlockPos> newBreak = new HashSet<>();
            HashSet<BlockPos> newPlace = new HashSet<>();
            HashSet<BlockPos> newWalkInto = new HashSet<>();
            for (int i = pathPosition; i < path.movements().size(); i++) {
                Movement m = (Movement) path.movements().get(i);
                newBreak.addAll(m.toBreak(bsi));
                newPlace.addAll(m.toPlace(bsi));
                newWalkInto.addAll(m.toWalkInto(bsi));
            }
            toBreak = newBreak;
            toPlace = newPlace;
            toWalkInto = newWalkInto;
            unmodifiableToBreak = Collections.unmodifiableSet(newBreak);
            unmodifiableToPlace = Collections.unmodifiableSet(newPlace);
            unmodifiableToWalkInto = Collections.unmodifiableSet(newWalkInto);
            recalcBP = false;
        }
        /*long end = System.nanoTime() / 1000000L;
        if (end - start > 0) {
            System.out.println("Recalculating break and place took " + (end - start) + "ms");
        }*/
        if (pathPosition < path.movements().size() - 1) {
            IMovement next = path.movements().get(pathPosition + 1);
            if (!bsi.worldContainsLoadedChunk(next.getDest().x, next.getDest().z)) {
                logDebug("Pausing since destination is at edge of loaded chunks");
                clearKeys();
                return true;
            }
        }
        CalculationContext execCalcContext = getCalculationContext();
        boolean canCancel = movement.safeToCancel();
        if (costEstimateIndex == null || costEstimateIndex != pathPosition) {
            costEstimateIndex = pathPosition;
            // do this only once, when the movement starts, and deliberately get the cost as cached when this path was calculated, not the cost as it is right now
            currentMovementOriginalCostEstimate = movement.getCost();
            for (int i = 1; i < Baritone.settings().costVerificationLookahead.value && pathPosition + i < path.length() - 1; i++) {
                if (((Movement) path.movements().get(pathPosition + i)).calculateCost(execCalcContext) >= ActionCosts.COST_INF && canCancel) {
                    handleObstacleOrCancel(pathPosition + i, "Something has changed in the world and a future movement has become impossible.");
                    return true;
                }
            }
        }
        double currentCost = movement.recalculateCost(execCalcContext);
        if (currentCost >= ActionCosts.COST_INF && canCancel) {
            handleObstacleOrCancel(pathPosition, "Something has changed in the world and this movement has become impossible.");
            return true;
        }
        if (shouldTriggerMaxCostIncrease(movement, currentCost, currentMovementOriginalCostEstimate, canCancel)) {
            handleObstacleOrCancel(pathPosition, "Original cost " + currentMovementOriginalCostEstimate + " current cost " + currentCost);
            return true;
        }
        if (shouldPause()) {
            logDebug("Pausing since current best path is a backtrack");
            clearKeys();
            return true;
        }
        MovementStatus movementStatus = movement.update();
        if (movementStatus == UNREACHABLE || movementStatus == FAILED) {
            logDebug("Movement returns status " + movementStatus);
            cancel();
            return true;
        }
        if (movementStatus == SUCCESS) {
            //System.out.println("Movement done, next path");
            recordSelfModifiedMovement(movement);
            pathPosition++;
            onChangeInPathPosition();
            return onTick();
        } else {
            sprintNextTick = shouldSprintNextTick();
            if (!sprintNextTick) {
                ctx.player().setSprinting(false); // letting go of control doesn't make you stop sprinting actually
            }
            if (flight == null && ctx.player().isAlive() && tickStuckWatchdog(movementStatus, bpChangedThisTick, ctx.player().position(), movement.getDest(), Baritone.settings().stuckWatchdogTicks.value)) {
                behavior.recordFailedMovementDest(movement.getDest());
                if (canCancel) {
                    handleObstacleOrCancel(pathPosition, "Stuck watchdog triggered after " + ticksStuckRunning + " running ticks");
                } else {
                    logDebug("Stuck watchdog triggered after " + ticksStuckRunning + " running ticks. Cancelling.");
                    cancel();
                }
                return true;
            }
            ticksOnCurrent++;
            if (ticksOnCurrent > currentMovementOriginalCostEstimate + Baritone.settings().movementTimeoutTicks.value) {
                // only cancel if the total time has exceeded the initial estimate
                // as you break the blocks required, the remaining cost goes down, to the point where
                // ticksOnCurrent is greater than recalculateCost + 100
                // this is why we cache cost at the beginning, and don't recalculate for this comparison every tick
                logDebug("This movement has taken too long (" + ticksOnCurrent + " ticks, expected " + currentMovementOriginalCostEstimate + "). Cancelling.");
                behavior.recordFailedMovementDest(movement.getDest());
                cancel();
                return true;
            }
        }
        return canCancel && flight == null; // movement is in progress, but if it reports cancellable, PathingBehavior is good to cut onto the next path
    }

    private Pair<Double, BlockPos> closestPathPos(IPath path) {
        List<IMovement> moves = path.movements();
        int size = moves.size();
        if (size == 0) {
            return new Pair<>(-1.0, null);
        }
        Vec3 playerPos = ctx.player().position();
        double px = playerPos.x;
        double py = playerPos.y;
        double pz = playerPos.z;
        double bestSq = Double.POSITIVE_INFINITY;
        BlockPos bestPos = null;

        int winStart = Math.max(0, pathPosition - 4);
        int winEnd = Math.min(size - 1, pathPosition + 8);
        for (int i = winStart; i <= winEnd; i++) {
            for (BlockPos pos : ((Movement) moves.get(i)).getValidPositions()) {
                double dx = pos.getX() + 0.5 - px;
                double dy = pos.getY() + 0.5 - py;
                double dz = pos.getZ() + 0.5 - pz;
                double distSq = dx * dx + dy * dy + dz * dz;
                if (distSq < bestSq) {
                    bestSq = distSq;
                    bestPos = pos;
                }
            }
        }
        if (bestSq <= MAX_DIST_FROM_PATH * MAX_DIST_FROM_PATH) {
            return new Pair<>(Math.sqrt(bestSq), bestPos);
        }
        for (int i = 0; i < winStart; i++) {
            for (BlockPos pos : ((Movement) moves.get(i)).getValidPositions()) {
                double dx = pos.getX() + 0.5 - px;
                double dy = pos.getY() + 0.5 - py;
                double dz = pos.getZ() + 0.5 - pz;
                double distSq = dx * dx + dy * dy + dz * dz;
                if (distSq < bestSq) {
                    bestSq = distSq;
                    bestPos = pos;
                }
            }
        }
        for (int i = winEnd + 1; i < size; i++) {
            for (BlockPos pos : ((Movement) moves.get(i)).getValidPositions()) {
                double dx = pos.getX() + 0.5 - px;
                double dy = pos.getY() + 0.5 - py;
                double dz = pos.getZ() + 0.5 - pz;
                double distSq = dx * dx + dy * dy + dz * dz;
                if (distSq < bestSq) {
                    bestSq = distSq;
                    bestPos = pos;
                }
            }
        }
        return new Pair<>(bestPos == null ? -1.0 : Math.sqrt(bestSq), bestPos);
    }

    private boolean shouldPause() {
        Optional<AbstractNodeCostSearch> current = behavior.getInProgress();
        if (!current.isPresent()) {
            return false;
        }
        if (!ctx.player().onGround()) {
            return false;
        }
        if (!MovementHelper.canWalkOn(ctx, ctx.playerFeet().below())) {
            // we're in some kind of sketchy situation, maybe parkouring
            return false;
        }
        IMovement currentMove = path.movements().get(pathPosition);
        if (!(currentMove instanceof MovementCrawl) && !(currentMove instanceof MovementSwim)) {
            if (!MovementHelper.canWalkThrough(ctx, ctx.playerFeet()) || !MovementHelper.canWalkThrough(ctx, ctx.playerFeet().above())) {
                // suffocating?
                return false;
            }
        }
        if (!currentMove.safeToCancel()) {
            return false;
        }
        return current.get().bestPathContains(ctx.playerFeet(), true, 3);
    }

    private boolean possiblyOffPath(Pair<Double, BlockPos> status, double leniency) {
        double distanceFromPath = status.first();
        if (distanceFromPath > leniency) {
            // when we're midair in the middle of a fall or descending parkour, ignore Y by using flat distance
            IMovement active = path.movements().get(pathPosition);
            if (active instanceof MovementFall
                    || (active instanceof MovementParkour && active.getDest().y < active.getSrc().y)) {
                BlockPos fallDest = path.positions().get(pathPosition + 1); // .get(pathPosition) is the block we fell off of
                return VecUtils.entityFlatDistanceToCenter(ctx.player(), fallDest) >= leniency; // ignore Y by using flat distance
            } else {
                return true;
            }
        } else {
            return false;
        }
    }

    /**
     * Regardless of current path position, snap to the current player feet if possible
     *
     * @return Whether or not it was possible to snap to the current player feet
     */
    public boolean snipsnapifpossible() {
        if (!ctx.player().onGround() && ctx.world().getFluidState(ctx.playerFeet()).isEmpty()) {
            // if we're falling in the air, and not in water, don't splice
            return false;
        } else {
            // we are either onGround or in liquid
            if (ctx.player().getDeltaMovement().y < -0.1) {
                // if we are strictly moving downwards (not stationary)
                // we could be falling through water, which could be unsafe to splice
                return false; // so don't
            }
        }
        int index = path.positions().indexOf(ctx.playerFeet());
        if (index == -1) {
            return false;
        }
        pathPosition = index; // jump directly to current position
        clearKeys();
        return true;
    }

    private boolean shouldSprintNextTick() {
        boolean requested = behavior.baritone.getInputOverrideHandler().isInputForcedDown(Input.SPRINT);

        // we'll take it from here, no need for minecraft to see we're holding down control and sprint for us
        behavior.baritone.getInputOverrideHandler().setInputForceState(Input.SPRINT, false);

        // first and foremost, if allowSprint is off, or if we don't have enough hunger, don't try and sprint
        // same thing CalculationContext.canSprint works out. this used to build a whole context every tick to read it,
        // which means a chunk provider, a ToolSet, an inventory scan and two enchantment scans for one boolean
        if (!Baritone.settings().allowSprint.value || ctx.player().getFoodData().getFoodLevel() <= 6) {
            return false;
        }
        IMovement current = path.movements().get(pathPosition);

        // Never sprint or sprint-jump directly into an unplaced bridge movement over a drop!
        if (pathPosition + 1 < path.movements().size()) {
            IMovement nextMove = path.movements().get(pathPosition + 1);
            if (nextMove instanceof MovementTraverse && !MovementHelper.canWalkOn(ctx, nextMove.getDest().below())) {
                return false;
            }
        }

        if (Baritone.settings().sprintJumping.value && !behavior.baritone.getInputOverrideHandler().isInputForcedDown(Input.SNEAK)
                && !MovementHelper.hasExposedDropNeighbor(ctx, ctx.playerFeet())
                && (flight = SprintJump.plan(ctx, path, pathPosition)) != null) {
            steer(true);
            return true;
        }

        // traverse requests sprinting, so we need to do this check first
        if (current instanceof MovementTraverse && pathPosition < path.length() - 3) {
            IMovement next = path.movements().get(pathPosition + 1);
            if (next instanceof MovementAscend && sprintableAscend(ctx, (MovementTraverse) current, (MovementAscend) next, path.movements().get(pathPosition + 2))) {
                if (skipNow(ctx, current)) {
                    logDebug("Skipping traverse to straight ascend");
                    recordSelfModifiedMovement((Movement) current);
                    pathPosition++;
                    onChangeInPathPosition();
                    onTick();
                    behavior.baritone.getInputOverrideHandler().setInputForceState(Input.JUMP, true);
                    return true;
                } else if (lastSideAscendLogPos != pathPosition) {
                    lastSideAscendLogPos = pathPosition;
                    logDebug("Too far to the side to safely sprint ascend");
                }
            }
        }

        // if the movement requested sprinting, then we're done
        if (requested) {
            if (Baritone.settings().headHitters.value) {
                headHitJump(current);
            }
            return true;
        }

        // however, descend and ascend don't request sprinting, because they don't know the context of what movement comes after it
        if (current instanceof MovementDescend) {

            if (pathPosition < path.length() - 2) {
                // keep this out of onTick, even if that means a tick of delay before it has an effect
                IMovement next = path.movements().get(pathPosition + 1);
                if (MovementHelper.canUseFrostWalker(ctx, next.getDest().below())) {
                    // frostwalker only works if you cross the edge of the block on ground so in some cases we may not overshoot
                    // Since MovementDescend can't know the next movement we have to tell it
                    if (next instanceof MovementTraverse || next instanceof MovementParkour) {
                        boolean couldPlaceInstead = Baritone.settings().allowPlace.value && behavior.baritone.getInventoryBehavior().hasGenericThrowaway() && next instanceof MovementParkour; // traverse doesn't react fast enough
                        // this is true if the next movement does not ascend or descends and goes into the same cardinal direction (N-NE-E-SE-S-SW-W-NW) as the descend
                        // in that case current.getDirection() is e.g. (0, -1, 1) and next.getDirection() is e.g. (0, 0, 3) so the cross product of (0, 0, 1) and (0, 0, 3) is taken, which is (0, 0, 0) because the vectors are colinear (don't form a plane)
                        // since movements in exactly the opposite direction (e.g. descend (0, -1, 1) and traverse (0, 0, -1)) would also pass this check we also have to rule out that case
                        // we can do that by adding the directions because traverse is always 1 long like descend and parkour can't jump through current.getSrc().down()
                        boolean sameFlatDirection = !current.getDirection().above().offset(next.getDirection()).equals(BlockPos.ZERO)
                                && current.getDirection().above().cross(next.getDirection()).equals(BlockPos.ZERO); // here's why you learn maths in school
                        if (sameFlatDirection && !couldPlaceInstead) {
                            ((MovementDescend) current).forceSafeMode();
                        }
                    }
                }
            }
            if (((MovementDescend) current).safeMode() && !((MovementDescend) current).skipToAscend()) {
                if (lastUnsafeSprintLogPos != pathPosition) {
                    lastUnsafeSprintLogPos = pathPosition;
                    logDebug("Sprinting would be unsafe");
                }
                return false;
            }

            if (pathPosition < path.length() - 2) {
                IMovement next = path.movements().get(pathPosition + 1);
                if (next instanceof MovementAscend && current.getDirection().above().equals(next.getDirection().below())) {
                    // a descend then an ascend in the same direction
                    recordSelfModifiedMovement((Movement) current);
                    pathPosition++;
                    onChangeInPathPosition();
                    onTick();
                    // okay to skip clearKeys and / or onChangeInPathPosition here since this isn't possible to repeat, since it's asymmetric
                    logDebug("Skipping descend to straight ascend");
                    return true;
                }
                if (canSprintFromDescendInto(ctx, current, next)) {

                    if (next instanceof MovementDescend && pathPosition < path.length() - 3) {
                        IMovement next_next = path.movements().get(pathPosition + 2);
                        if (next_next instanceof MovementDescend && !canSprintFromDescendInto(ctx, next, next_next)) {
                            return false;
                        }

                    }
                    if (ctx.playerFeet().equals(current.getDest())) {
                        recordSelfModifiedMovement((Movement) current);
                        pathPosition++;
                        onChangeInPathPosition();
                        onTick();
                    }

                    return true;
                }
                //logDebug("Turning off sprinting " + movement + " " + next + " " + movement.getDirection() + " " + next.getDirection().down() + " " + next.getDirection().down().equals(movement.getDirection()));
            }
        }
        if (current instanceof MovementAscend && pathPosition != 0) {
            IMovement prev = path.movements().get(pathPosition - 1);
            if (prev instanceof MovementDescend && prev.getDirection().above().equals(current.getDirection().below())) {
                BlockPos center = current.getSrc().above();
                // playerFeet adds 0.1251 to account for soul sand
                // farmland is 0.9375
                // 0.07 is to account for farmland
                if (ctx.player().position().y >= center.getY() - 0.07) {
                    behavior.baritone.getInputOverrideHandler().setInputForceState(Input.JUMP, false);
                    return true;
                }
            }
            if (pathPosition < path.length() - 2 && prev instanceof MovementTraverse && sprintableAscend(ctx, (MovementTraverse) prev, (MovementAscend) current, path.movements().get(pathPosition + 1))) {
                return true;
            }
        }
        if (current instanceof MovementFall) {
            Pair<Vec3, BlockPos> data = overrideFall((MovementFall) current);
            if (data != null) {
                BetterBlockPos fallDest = new BetterBlockPos(data.second());
                if (!path.positions().contains(fallDest)) {
                    throw new IllegalStateException(String.format(
                            "Fall override at %s returned illegal destination %s",
                            current.getSrc(), fallDest));
                }
                if (ctx.playerFeet().equals(fallDest)) {
                    int newPos = path.positions().indexOf(fallDest);
                    recordCompletedRange(pathPosition, newPos);
                    pathPosition = newPos;
                    onChangeInPathPosition();
                    onTick();
                    return true;
                }
                clearKeys();
                // we are not ticking the movement, so we gotta do this ourselves
                BetterBlockPos src = current.getSrc();
                BetterBlockPos dest = current.getDest();
                MovementState fakeState = new MovementState();
                if (!MovementHelper.openDoors(ctx, fakeState, src, new BetterBlockPos(dest.x, src.y, dest.z))) {
                    boolean forceRotations = fakeState.getTarget().hasToForceRotations();
                    fakeState.getTarget().getRotation().ifPresent(rotation ->
                            behavior.baritone.getLookBehavior().updateTarget(rotation, forceRotations));
                    fakeState.getInputStates().forEach(behavior.baritone.getInputOverrideHandler()::setInputForceState);
                    fakeState.getInputStates().clear();
                    return true;
                }
                behavior.baritone.getLookBehavior().updateTarget(RotationUtils.calcRotationFromVec3d(ctx.playerHead(), data.first(), ctx.playerRotations()), false);
                behavior.baritone.getInputOverrideHandler().setInputForceState(Input.MOVE_FORWARD, true);
                return true;
            }
        }
        return false;
    }

    /**
     * @return true if we're still in the air and this tick is handled
     */
    private boolean fly() {
        if (!ctx.player().onGround() && !ctx.player().isInWater() && !ctx.player().isInLava() && !ctx.player().onClimbable()
                && flight.ticks < SprintJump.MAX_TICKS && Baritone.settings().sprintJumping.value) {
            steer(false);
            sprintNextTick = true;
            return true;
        }
        // we probably flew over a few movements, pick up at whichever one we came down in (diagonal side cells count).
        // anywhere else and the usual valid positions / off path recovery takes it from here
        for (int i = pathPosition; i < Math.min(path.movements().size(), pathPosition + flight.floors.length); i++) {
            if (((Movement) path.movements().get(i)).getValidPositions().contains(ctx.playerFeet())) {
                recordCompletedRange(pathPosition, i);
                pathPosition = i;
                break;
            }
        }
        flight = null;
        onChangeInPathPosition();
        return false;
    }

    private void steer(boolean takeoff) {
        // the movements steer at their own dest and drop W the moment our feet are a block up ("Wrong Y coordinate"),
        // which was the mid air stall, so while we're up here nobody else gets a say. space only on takeoff: letting go
        // in the air resets the vanilla 10 tick jump delay, holding it made a jump up a step (~9 ticks) wait on landing
        clearKeys();
        behavior.baritone.getLookBehavior().updateTarget(flight.steer(ctx), false);
        behavior.baritone.getInputOverrideHandler().setInputForceState(Input.MOVE_FORWARD, true);
        behavior.baritone.getInputOverrideHandler().setInputForceState(Input.JUMP, takeoff);
    }

    /**
     * Sprint jump into a low ceiling (1x2 corridors, overhangs, etc.) for a bit of extra speed.
     * The sprint jump boost applies on the first ticks of the jump, before we bonk our head on the ceiling.
     * This runs after movement.update() has cleared and reasserted the forced inputs,
     * so a jump forced here lasts exactly one tick.
     */
    private void headHitJump(IMovement current) {
        if (!canStartHeadHitting(current) || !underHeadBonkCeiling(current.getDirection(), ctx.playerFeet()) || !clearOfLedgesAhead(current.getDirection())) {
            return;
        }
        behavior.baritone.getInputOverrideHandler().setInputForceState(Input.JUMP, true);
    }

    private boolean canStartHeadHitting(IMovement current) {
        if (!(current instanceof MovementTraverse || current instanceof MovementDiagonal) || current.getDirection().getY() != 0) {
            return false; // head hitting only applies to flat walking movements
        }
        if (current instanceof MovementDiagonal && !Baritone.settings().headHittersDiagonal.value) {
            return false;
        }
        if (!ctx.player().onGround() || MovementHelper.isLiquid(ctx, ctx.playerFeet()) || ctx.player().isInWater() || ctx.player().onClimbable()) {
            return false; // hopping in water or on a vine just sticks us to it instead
        }
        if (((Movement) current).toBreakCached == null || !((Movement) current).toBreakCached.isEmpty()) {
            return false; // breaking is like 5x slower when you're jumping
        }
        // not while sneaking either, e.g. walking on magma, a jump would break the sneak and the edge safety with it
        return !behavior.baritone.getInputOverrideHandler().isInputForcedDown(Input.SNEAK);
    }

    private boolean underHeadBonkCeiling(BlockPos dir, BetterBlockPos feet) {
        BlockPos ceiling = feet.above(2);
        if (MovementHelper.fullyPassable(ctx, ceiling) || !MovementHelper.isBlockNormalCube(ctx.world().getBlockState(ceiling))) {
            return false; // not under a ceiling yet, or the thing overhead is something like a trapdoor that we can't reliably bonk against
        }
        // diagonals can enter through either face, so clear each axis separately
        return clearOfCeilingEntrance(feet, dir.getX(), 0) && clearOfCeilingEntrance(feet, 0, dir.getZ());
    }

    private boolean clearOfCeilingEntrance(BetterBlockPos feet, int dx, int dz) {
        if (dx == 0 && dz == 0) {
            return true;
        }
        // make sure we're fully inside the corridor before we start jumping, same idea as skipNow
        BlockPos behind = feet.offset(-dx, 0, -dz).above(2);
        if (MovementHelper.fullyPassable(ctx, behind)) {
            double flatDist = Math.abs(dx * (behind.getX() + 0.5D - ctx.player().position().x)) + Math.abs(dz * (behind.getZ() + 0.5D - ctx.player().position().z));
            return flatDist >= 0.8; // just entered, wait until we're clear of the entrance face
        }
        return true;
    }

    private boolean clearOfLedgesAhead(BlockPos dir) {
        // momentum from the head bonk can carry us an extra block or two, so don't headhit unless the next two blocks
        // in this direction are also part of the path, that way momentum can never send us off it
        for (int i = 1; i <= 2; i++) {
            if (pathPosition + i > path.length() - 2 || !path.movements().get(pathPosition + i).getDirection().equals(dir)) {
                return false; // the path turns or ends within two blocks, don't add any momentum
            }
            Movement next = (Movement) path.movements().get(pathPosition + i);
            if (next.toPlaceCached != null && !next.toPlaceCached.isEmpty()) {
                return false; // the movement is going to place its own support, and momentum can arrive before those blocks do
            }
            BlockPos floor = next.getDest().below();
            if (MovementHelper.isLiquid(ctx, floor) || !MovementHelper.canWalkOn(ctx, floor)) {
                return false; // no real support under the destination yet: liquid (frostwalker ice hasn't frozen yet) or passable (ladders/vines have no floor at all), and momentum can't wait for it to appear
            }
        }
        return true;
    }

    private Pair<Vec3, BlockPos> overrideFall(MovementFall movement) {
        Vec3i dir = movement.getDirection();
        if (dir.getY() < -3) {
            return null;
        }
        if (movement.willPlaceMlg()) {
            return null; // never skip past an MLG placement fall
        }
        if (!movement.toBreakCached.isEmpty()) {
            return null; // it's breaking
        }
        Vec3i flatDir = new Vec3i(dir.getX(), 0, dir.getZ());
        int i;
        outer:
        for (i = pathPosition + 1; i < path.length() - 1 && i < pathPosition + 3; i++) {
            IMovement next = path.movements().get(i);
            if (!(next instanceof MovementTraverse)) {
                break;
            }
            if (!flatDir.equals(next.getDirection())) {
                break;
            }
            for (int y = next.getDest().y; y <= movement.getSrc().y + 1; y++) {
                BlockPos chk = new BlockPos(next.getDest().x, y, next.getDest().z);
                if (!MovementHelper.fullyPassable(ctx, chk)) {
                    break outer;
                }
            }
            if (!MovementHelper.canWalkOn(ctx, next.getDest().below())) {
                break;
            }
        }
        i--;
        if (i == pathPosition) {
            return null; // no valid extension exists
        }
        double len = i - pathPosition - 0.4;
        return new Pair<>(
                new Vec3(flatDir.getX() * len + movement.getDest().x + 0.5, movement.getDest().y, flatDir.getZ() * len + movement.getDest().z + 0.5),
                movement.getDest().offset(flatDir.getX() * (i - pathPosition), 0, flatDir.getZ() * (i - pathPosition)));
    }

    private static boolean skipNow(IPlayerContext ctx, IMovement current) {
        double offTarget = Math.abs(current.getDirection().getX() * (current.getSrc().z + 0.5D - ctx.player().position().z)) + Math.abs(current.getDirection().getZ() * (current.getSrc().x + 0.5D - ctx.player().position().x));
        if (offTarget > 0.1) {
            return false;
        }
        // we are centered
        BlockPos headBonk = current.getSrc().subtract(current.getDirection()).above(2);
        if (MovementHelper.fullyPassable(ctx, headBonk)) {
            return true;
        }
        // wait 0.3
        double flatDist = Math.abs(current.getDirection().getX() * (headBonk.getX() + 0.5D - ctx.player().position().x)) + Math.abs(current.getDirection().getZ() * (headBonk.getZ() + 0.5 - ctx.player().position().z));
        return flatDist > 0.8;
    }

    private static boolean sprintableAscend(IPlayerContext ctx, MovementTraverse current, MovementAscend next, IMovement nextnext) {
        if (!Baritone.settings().sprintAscends.value) {
            return false;
        }
        if (!current.getDirection().equals(next.getDirection().below())) {
            return false;
        }
        if (nextnext.getDirection().getX() != next.getDirection().getX() || nextnext.getDirection().getZ() != next.getDirection().getZ()) {
            return false;
        }
        if (!MovementHelper.canWalkOn(ctx, current.getDest().below())) {
            return false;
        }
        if (!MovementHelper.canWalkOn(ctx, next.getDest().below())) {
            return false;
        }
        if (!next.toBreakCached.isEmpty()) {
            return false; // it's breaking
        }
        for (int x = 0; x < 2; x++) {
            for (int y = 0; y < 3; y++) {
                BlockPos chk = current.getSrc().above(y);
                if (x == 1) {
                    chk = chk.offset(current.getDirection());
                }
                if (!MovementHelper.fullyPassable(ctx, chk)) {
                    return false;
                }
            }
        }
        if (MovementHelper.avoidWalkingInto(ctx.world().getBlockState(current.getSrc().above(3)))) {
            return false;
        }
        return !MovementHelper.avoidWalkingInto(ctx.world().getBlockState(next.getDest().above(2))); // codacy smh my head
    }

    private static boolean canSprintFromDescendInto(IPlayerContext ctx, IMovement current, IMovement next) {
        if (next instanceof MovementDescend && next.getDirection().equals(current.getDirection())) {
            return true;
        }
        if (!MovementHelper.canWalkOn(ctx, current.getDest().offset(current.getDirection()))) {
            return false;
        }
        if (next instanceof MovementTraverse && next.getDirection().equals(current.getDirection())) {
            return true;
        }
        return next instanceof MovementDiagonal && Baritone.settings().allowOvershootDiagonalDescend.value;
    }

    private void onChangeInPathPosition() {
        clearKeys();
        ticksOnCurrent = 0;
        recalcBP = true;
        stuckAnchor = null;
        bestDistToDestSq = Double.POSITIVE_INFINITY;
        ticksStuckRunning = 0;
    }

    private void handleObstacleOrCancel(int brokenIdx, String reason) {
        if (Baritone.settings().localRepairEnabled.value
                && brokenIdx < path.length() - 1
                && behavior.requestLocalRepair(this, brokenIdx)) {
            clearKeys();
            behavior.baritone.getInputOverrideHandler().getBlockBreakHelper().stopBreakingBlock();
            return;
        }
        logDebug(reason + ". Cancelling.");
        cancel();
    }

    private void recordCompletedRange(int fromInclusive, int toExclusive) {
        int limit = Math.min(toExclusive, path.movements().size());
        for (int j = Math.max(0, fromInclusive); j < limit; j++) {
            recordSelfModifiedMovement((Movement) path.movements().get(j));
        }
    }

    void recordSelfModifiedMovement(Movement m) {
        if (m == null) {
            return;
        }
        for (BlockPos bp : m.toBreakAll()) {
            recordSelfModifiedBlock(bp);
        }
        recordSelfModifiedBlock(m.getPositionToPlace());
    }

    void recordSelfModifiedBlock(BlockPos pos) {
        if (pos == null) {
            return;
        }
        long key = BetterBlockPos.serializeToLong(pos.getX(), pos.getY(), pos.getZ());
        if (selfModifiedBlocks.add(key)) {
            selfModifiedOrder.enqueue(key);
            if (selfModifiedOrder.size() > MAX_SELF_MODIFIED_BLOCKS) {
                long oldest = selfModifiedOrder.dequeueLong();
                selfModifiedBlocks.remove(oldest);
            }
        }
    }

    boolean isSelfModified(Movement m) {
        if (selfModifiedBlocks.isEmpty() || m == null) {
            return false;
        }
        for (BlockPos bp : m.toBreakAll()) {
            if (containsSelfModified(bp)) {
                return true;
            }
        }
        if (containsSelfModified(m.getPositionToPlace())) {
            return true;
        }
        BetterBlockPos src = m.getSrc();
        if (src != null && selfModifiedBlocks.contains(BetterBlockPos.serializeToLong(src.x, src.y - 1, src.z))) {
            return true;
        }
        BetterBlockPos dest = m.getDest();
        return dest != null && selfModifiedBlocks.contains(BetterBlockPos.serializeToLong(dest.x, dest.y - 1, dest.z));
    }

    private boolean containsSelfModified(BlockPos pos) {
        return pos != null && selfModifiedBlocks.contains(BetterBlockPos.serializeToLong(pos.getX(), pos.getY(), pos.getZ()));
    }

    boolean shouldTriggerMaxCostIncrease(Movement movement, double currentCost, double originalCostEstimate, boolean canCancel) {
        return currentCost - originalCostEstimate > Baritone.settings().maxCostIncrease.value
                && canCancel
                && (!movement.calculatedWhileLoaded() || !isSelfModified(movement));
    }

    int selfModifiedCount() {
        return selfModifiedBlocks.size();
    }

    private void copySelfModifiedFrom(PathExecutor other) {
        int n = other.selfModifiedOrder.size();
        for (int i = 0; i < n; i++) {
            long key = other.selfModifiedOrder.dequeueLong();
            other.selfModifiedOrder.enqueue(key);
            if (this.selfModifiedBlocks.add(key)) {
                this.selfModifiedOrder.enqueue(key);
            }
        }
    }

    boolean tickStuckWatchdog(MovementStatus status, boolean bpChangedThisTick, Vec3 playerPos, BetterBlockPos dest, int thresholdTicks) {
        if (thresholdTicks <= 0 || status != RUNNING || bpChangedThisTick) {
            ticksStuckRunning = 0;
            return false;
        }
        double dx = playerPos.x - (dest.x + 0.5);
        double dy = playerPos.y - (dest.y + 0.5);
        double dz = playerPos.z - (dest.z + 0.5);
        double distToDestSq = dx * dx + dy * dy + dz * dz;
        if (stuckAnchor == null) {
            stuckAnchor = playerPos;
            bestDistToDestSq = distToDestSq;
            ticksStuckRunning = 0;
            return false;
        }
        boolean progressed = false;
        if (playerPos.distanceToSqr(stuckAnchor) >= 0.0225) { // >= 0.15 blocks
            stuckAnchor = playerPos;
            progressed = true;
        }
        if (distToDestSq < bestDistToDestSq) {
            double improvedThreshold = Math.max(0.0, Math.sqrt(bestDistToDestSq) - 0.10);
            if (distToDestSq <= improvedThreshold * improvedThreshold) {
                bestDistToDestSq = distToDestSq;
                progressed = true;
            }
        }
        if (progressed) {
            ticksStuckRunning = 0;
            return false;
        }
        ticksStuckRunning++;
        return ticksStuckRunning > thresholdTicks;
    }

    int getTicksStuckRunning() {
        return ticksStuckRunning;
    }

    /**
     * Thread-safe failure marker invoked from async local repair fallback without calling client APIs off the main thread.
     */
    public void markFailed() {
        pathPosition = path.length() + 3;
        failed = true;
    }

    public PathExecutor replaceWithRepairedPath(IPath repairedPath, int startPosIdx) {
        PathExecutor ret = new PathExecutor(behavior, repairedPath, boundCalcContext);
        ret.pathPosition = startPosIdx;
        ret.copySelfModifiedFrom(this);
        return ret;
    }

    private void clearKeys() {
        // i'm just sick and tired of this snippet being everywhere lol
        behavior.baritone.getInputOverrideHandler().clearAllKeys();
    }

    private void cancel() {
        clearKeys();
        behavior.baritone.getInputOverrideHandler().getBlockBreakHelper().stopBreakingBlock();
        pathPosition = path.length() + 3;
        failed = true;
    }

    @Override
    public int getPosition() {
        return pathPosition;
    }

    public PathExecutor trySplice(PathExecutor next) {
        if (next == null) {
            return cutIfTooLong();
        }
        return SplicedPath.trySplice(path, next.path, false).map(path -> {
            if (!path.getDest().equals(next.getPath().getDest())) {
                throw new IllegalStateException(String.format(
                        "Path has end %s instead of %s after splicing",
                        path.getDest(), next.getPath().getDest()));
            }
            PathExecutor ret = new PathExecutor(behavior, path, boundCalcContext);
            ret.pathPosition = pathPosition;
            ret.currentMovementOriginalCostEstimate = currentMovementOriginalCostEstimate;
            ret.costEstimateIndex = costEstimateIndex;
            ret.ticksOnCurrent = ticksOnCurrent;
            ret.flight = flight; // a new path showing up doesn't make us any less airborne
            ret.stuckAnchor = stuckAnchor;
            ret.bestDistToDestSq = bestDistToDestSq;
            ret.ticksStuckRunning = ticksStuckRunning;
            ret.copySelfModifiedFrom(this);
            return ret;
        }).orElseGet(this::cutIfTooLong); // dont actually call cutIfTooLong every tick if we won't actually use it, use a method reference
    }

    private PathExecutor cutIfTooLong() {
        if (pathPosition > Baritone.settings().maxPathHistoryLength.value) {
            int cutoffAmt = Baritone.settings().pathHistoryCutoffAmount.value;
            CutoffPath newPath = new CutoffPath(path, cutoffAmt, path.length() - 1);
            if (!newPath.getDest().equals(path.getDest())) {
                throw new IllegalStateException(String.format(
                        "Path has end %s instead of %s after trimming its start",
                        newPath.getDest(), path.getDest()));
            }
            logDebug("Discarding earliest segment movements, length cut from " + path.length() + " to " + newPath.length());
            PathExecutor ret = new PathExecutor(behavior, newPath, boundCalcContext);
            ret.pathPosition = pathPosition - cutoffAmt;
            ret.currentMovementOriginalCostEstimate = currentMovementOriginalCostEstimate;
            if (costEstimateIndex != null) {
                ret.costEstimateIndex = costEstimateIndex - cutoffAmt;
            }
            ret.ticksOnCurrent = ticksOnCurrent;
            ret.flight = flight;
            ret.stuckAnchor = stuckAnchor;
            ret.bestDistToDestSq = bestDistToDestSq;
            ret.ticksStuckRunning = ticksStuckRunning;
            ret.copySelfModifiedFrom(this);
            return ret;
        }
        return this;
    }

    @Override
    public IPath getPath() {
        return path;
    }

    public boolean failed() {
        return failed;
    }

    public boolean finished() {
        return pathPosition >= path.length();
    }

    public Set<BlockPos> toBreak() {
        return unmodifiableToBreak;
    }

    public Set<BlockPos> toPlace() {
        return unmodifiableToPlace;
    }

    public Set<BlockPos> toWalkInto() {
        return unmodifiableToWalkInto;
    }

    public boolean isSprinting() {
        return sprintNextTick;
    }
}
