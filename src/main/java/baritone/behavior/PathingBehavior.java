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

package baritone.behavior;

import baritone.Baritone;
import baritone.api.behavior.IPathingBehavior;
import baritone.api.event.events.*;
import baritone.api.pathing.calc.IPath;
import baritone.api.pathing.goals.Goal;
import baritone.api.pathing.goals.GoalXZ;
import baritone.api.process.PathingCommand;
import baritone.api.utils.BetterBlockPos;
import baritone.api.utils.Helper;
import baritone.api.utils.PathCalculationResult;
import baritone.api.utils.input.Input;
import baritone.api.utils.interfaces.IGoalRenderPos;
import baritone.pathing.calc.AStarPathFinder;
import baritone.pathing.calc.AbstractNodeCostSearch;
import baritone.pathing.movement.CalculationContext;
import baritone.pathing.movement.MovementHelper;
import baritone.pathing.path.LocalRejoinGoal;
import baritone.pathing.path.PathExecutor;
import baritone.pathing.path.SplicedPath;
import baritone.utils.PathRenderer;
import baritone.utils.PathingCommandContext;
import baritone.utils.pathing.Avoidance;
import baritone.utils.pathing.Favoring;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.function.Supplier;

public final class PathingBehavior extends Behavior implements IPathingBehavior, Helper {

    private PathExecutor current;
    private PathExecutor next;

    private Goal goal;
    private CalculationContext context;
    private Supplier<CalculationContext> contextSupplier;

    /*eta*/
    private int ticksElapsedSoFar;
    private int totalTicksElapsed;
    private BetterBlockPos startPosition;

    private boolean safeToCancel;
    private boolean pauseRequestedLastTick;
    private boolean unpausedLastTick;
    private boolean pausedThisTick;
    private boolean cancelRequested;
    private boolean calcFailedLastTick;

    private volatile AbstractNodeCostSearch inProgress;
    private volatile AbstractNodeCostSearch repairInProgress;
    private final int[] repairAttemptTicks = new int[2];
    private int repairAttemptCount;
    private static final int LOCAL_REPAIR_THRASH_WINDOW_TICKS = 40;
    private static final int LOCAL_REPAIR_REJOIN_WINDOW = 16;

    private final FailedMovementTracker failedMovementTracker = new FailedMovementTracker();

    private final Object pathCalcLock = new Object();

    private final Object pathPlanLock = new Object();

    private boolean lastAutoJump;
    private boolean suppressedAutoJump;

    private BetterBlockPos expectedSegmentStart;

    private final LinkedBlockingQueue<PathEvent> toDispatch = new LinkedBlockingQueue<>();

    public PathingBehavior(Baritone baritone) {
        super(baritone);
    }

    private void queuePathEvent(PathEvent event) {
        toDispatch.add(event);
    }

    private void dispatchEvents() {
        ArrayList<PathEvent> curr = new ArrayList<>();
        toDispatch.drainTo(curr);
        calcFailedLastTick = curr.contains(PathEvent.CALC_FAILED);
        for (PathEvent event : curr) {
            baritone.getGameEventHandler().onPathEvent(event);
        }
    }

    @Override
    public void onTick(TickEvent event) {
        dispatchEvents();
        if (event.getType() == TickEvent.Type.OUT) {
            failedMovementTracker.clear();
            secretInternalSegmentCancel();
            baritone.getPathingControlManager().cancelEverything();
            return;
        }

        if (ctx.player() == null || !ctx.player().isAlive() || ctx.player().isDeadOrDying()) {
            baritone.getInputOverrideHandler().clearAllKeys();
            return;
        }

        expectedSegmentStart = pathStart();
        baritone.getInputOverrideHandler().beginPreTick();
        baritone.getPathingControlManager().preTick();
        tickPath();
        ticksElapsedSoFar++;
        totalTicksElapsed++;
        dispatchEvents();
    }

    @Override
    public void onPlayerSprintState(SprintStateEvent event) {
        if (isPathing()) {
            event.setState(current.isSprinting());
        }
    }

    private void tickPath() {
        pausedThisTick = false;
        if (pauseRequestedLastTick && safeToCancel) {
            pauseRequestedLastTick = false;
            if (unpausedLastTick) {
                baritone.getInputOverrideHandler().clearUntouchedKeys();
                if (!baritone.getInputOverrideHandler().isInputForcedDown(Input.CLICK_LEFT)) {
                    baritone.getInputOverrideHandler().getBlockBreakHelper().stopBreakingBlock();
                }
            }
            unpausedLastTick = false;
            pausedThisTick = true;
            return;
        }
        unpausedLastTick = true;
        if (cancelRequested) {
            cancelRequested = false;
            baritone.getInputOverrideHandler().clearAllKeys();
        }
        synchronized (pathPlanLock) {
            synchronized (pathCalcLock) {
                if (inProgress != null) {
                    // we are calculating
                    // are we calculating the right thing though? 🤔
                    BetterBlockPos calcFrom = inProgress.getStart();
                    BetterBlockPos feet = ctx.playerFeet();
                    if ((current == null || !current.getPath().getDest().equals(calcFrom)) // if current ends in inProgress's start, then we're ok
                            && !calcFrom.equals(feet) && !calcFrom.equals(expectedSegmentStart) // if current starts in our playerFeet or pathStart, then we're ok
                            && !inProgress.bestPathContains(feet) && !inProgress.bestPathContains(expectedSegmentStart)
                    ) {
                        // when it was *just* started, currentBest will be empty so we need to also check calcFrom since that's always present
                        inProgress.cancel(); // cancellation doesn't dispatch any events
                    }
                }
            }
            if (repairInProgress != null) {
                baritone.getInputOverrideHandler().clearAllKeys();
                safeToCancel = true;
                return;
            }
            if (current == null) {
                return;
            }
            safeToCancel = current.onTick();
            if (current.failed() || current.finished()) {
                current = null;
                if (goal == null || goal.isInGoal(ctx.playerFeet())) {
                    logDebug("All done. At " + goal);
                    queuePathEvent(PathEvent.AT_GOAL);
                    next = null;
                    if (Baritone.settings().disconnectOnArrival.value) {
                        if (ctx.world() instanceof ClientLevel clientLevel) {
                            clientLevel.disconnect(Component.literal("[Baritone] Arrived at goal!"));
                        }
                    }
                    return;
                }
                if (next != null && !next.getPath().positions().contains(ctx.playerFeet()) && !next.getPath().positions().contains(expectedSegmentStart)) { // can contain either one
                    // if the current path failed, we may not actually be on the next one, so make sure
                    logDebug("Discarding next path as it does not contain current position");
                    // for example if we had a nicely planned ahead path that starts where current ends
                    // that's all fine and good
                    // but if we fail in the middle of current
                    // we're nowhere close to our planned ahead path
                    // so need to discard it sadly.
                    queuePathEvent(PathEvent.DISCARD_NEXT);
                    next = null;
                }
                if (next != null) {
                    logDebug("Continuing on to planned next path");
                    queuePathEvent(PathEvent.CONTINUING_ONTO_PLANNED_NEXT);
                    current = next;
                    next = null;
                    current.onTick(); // don't waste a tick doing nothing, get started right away
                    return;
                }
                // at this point, current just ended, but we aren't in the goal and have no plan for the future
                synchronized (pathCalcLock) {
                    if (inProgress != null) {
                        queuePathEvent(PathEvent.PATH_FINISHED_NEXT_STILL_CALCULATING);
                        return;
                    }
                    // we aren't calculating
                    queuePathEvent(PathEvent.CALC_STARTED);
                    if (contextSupplier != null) {
                        context = contextSupplier.get();
                    } else if (context == null || context.getClass() == CalculationContext.class) {
                        context = new CalculationContext(baritone, true);
                    }
                    findPathInNewThread(expectedSegmentStart, true, context);
                }
                return;
            }
            // at this point, we know current is in progress
            if (safeToCancel && next != null && next.snipsnapifpossible()) {
                // a movement just ended; jump directly onto the next path
                logDebug("Splicing into planned next path early...");
                queuePathEvent(PathEvent.SPLICING_ONTO_NEXT_EARLY);
                current = next;
                next = null;
                current.onTick();
                return;
            }
            if (Baritone.settings().splicePath.value) {
                current = current.trySplice(next);
            }
            if (next != null && current.getPath().getDest().equals(next.getPath().getDest())) {
                next = null;
            }
            synchronized (pathCalcLock) {
                if (inProgress != null) {
                    // if we aren't calculating right now
                    return;
                }
                if (next != null) {
                    // and we have no plan for what to do next
                    return;
                }
                if (goal == null || goal.isInGoal(current.getPath().getDest())) {
                    // and this path doesn't get us all the way there
                    return;
                }
                if (ticksRemainingInSegment(false).get() < Baritone.settings().planningTickLookahead.value) {
                    // and this path has 7.5 seconds or less left
                    // don't include the current movement so a very long last movement (e.g. descend) doesn't trip it up
                    // if we actually included current, it wouldn't start planning ahead until the last movement was done, if the last movement took more than 7.5 seconds on its own
                    logDebug("Path almost over. Planning ahead...");
                    queuePathEvent(PathEvent.NEXT_SEGMENT_CALC_STARTED);
                    if (contextSupplier != null) {
                        context = contextSupplier.get();
                    } else if (context == null || context.getClass() == CalculationContext.class) {
                        context = new CalculationContext(baritone, true);
                    }
                    findPathInNewThread(current.getPath().getDest(), false, context);
                }
            }
        }
    }

    @Override
    public void onPlayerUpdate(PlayerUpdateEvent event) {
        switch (event.getState()) {
            case PRE:
                if (current != null && !suppressedAutoJump) {
                    lastAutoJump = ctx.minecraft().options.autoJump().get();
                    ctx.minecraft().options.autoJump().set(false);
                    suppressedAutoJump = true;
                }
                break;
            case POST:
                if (suppressedAutoJump) {
                    ctx.minecraft().options.autoJump().set(lastAutoJump);
                    suppressedAutoJump = false;
                }
                break;
            default:
                break;
        }
    }

    public void secretInternalSetGoal(Goal goal) {
        this.goal = goal;
    }

    public boolean secretInternalSetGoalAndPath(PathingCommand command) {
        secretInternalSetGoal(command.goal);
        PathingCommandContext pcc = command instanceof PathingCommandContext ? (PathingCommandContext) command : null;
        if (pcc != null) {
            if (pcc.isLazy()) {
                this.contextSupplier = pcc.getContextSupplier();
            } else {
                this.contextSupplier = null;
                this.context = pcc.desiredCalcContext;
            }
        } else {
            this.contextSupplier = null;
        }
        if (goal == null) {
            return false;
        }
        if (goal.isInGoal(ctx.playerFeet())) {
            return false;
        }
        synchronized (pathPlanLock) {
            if (current != null) {
                if (context == null && contextSupplier == null) {
                    context = new CalculationContext(baritone, true);
                }
                return false;
            }
            synchronized (pathCalcLock) {
                if (inProgress != null) {
                    return false;
                }
                if (pcc != null) {
                    context = pcc.resolveCalcContext();
                } else {
                    context = new CalculationContext(baritone, true);
                }
                if (context == null) {
                    context = new CalculationContext(baritone, true);
                }
                queuePathEvent(PathEvent.CALC_STARTED);
                findPathInNewThread(expectedSegmentStart, true, context);
                return true;
            }
        }
    }

    @Override
    public Goal getGoal() {
        return goal;
    }

    @Override
    public boolean isPathing() {
        return hasPath() && !pausedThisTick;
    }

    @Override
    public PathExecutor getCurrent() {
        return current;
    }

    @Override
    public PathExecutor getNext() {
        return next;
    }

    @Override
    public Optional<AbstractNodeCostSearch> getInProgress() {
        return Optional.ofNullable(inProgress);
    }

    public boolean isSafeToCancel() {
        if (current == null) {
            return !baritone.getElytraProcess().isActive() || baritone.getElytraProcess().isSafeToCancel();
        }
        return safeToCancel;
    }

    public void requestPause() {
        pauseRequestedLastTick = true;
    }

    public boolean cancelSegmentIfSafe() {
        if (isSafeToCancel()) {
            secretInternalSegmentCancel();
            return true;
        }
        return false;
    }

    @Override
    public boolean cancelEverything() {
        boolean doIt = isSafeToCancel();
        if (doIt) {
            secretInternalSegmentCancel();
        }
        baritone.getPathingControlManager().cancelEverything(); // regardless of if we can stop the current segment, we can still stop the processes
        return doIt;
    }

    public boolean calcFailedLastTick() { // NOT exposed on public api
        return calcFailedLastTick;
    }

    public void softCancelIfSafe() {
        synchronized (pathPlanLock) {
            getInProgress().ifPresent(AbstractNodeCostSearch::cancel); // only cancel ours
            cancelRepairLocked();
            if (!isSafeToCancel()) {
                return;
            }
            current = null;
            next = null;
        }
        cancelRequested = true;
        // do everything BUT clear keys
    }

    // just cancel the current path
    public void secretInternalSegmentCancel() {
        queuePathEvent(PathEvent.CANCELED);
        synchronized (pathPlanLock) {
            getInProgress().ifPresent(AbstractNodeCostSearch::cancel);
            cancelRepairLocked();
            if (current != null) {
                current = null;
                next = null;
                baritone.getInputOverrideHandler().clearAllKeys();
                baritone.getInputOverrideHandler().getBlockBreakHelper().stopBreakingBlock();
            }
        }
    }

    @Override
    public void forceCancel() { // exposed on public api because :sob:
        cancelEverything();
        secretInternalSegmentCancel();
        synchronized (pathCalcLock) {
            inProgress = null;
        }
        synchronized (pathPlanLock) {
            cancelRepairLocked();
        }
    }

    private void cancelRepairLocked() {
        AbstractNodeCostSearch repair = repairInProgress;
        if (repair != null) {
            repair.cancel();
            repairInProgress = null;
        }
    }

    private boolean isRepairThrottled() {
        int recent = 0;
        for (int i = 0; i < repairAttemptCount; i++) {
            int delta = totalTicksElapsed - repairAttemptTicks[i];
            if (delta >= 0 && delta < LOCAL_REPAIR_THRASH_WINDOW_TICKS) {
                recent++;
            }
        }
        return recent >= 2;
    }

    private void recordRepairAttempt() {
        if (repairAttemptCount < repairAttemptTicks.length) {
            repairAttemptTicks[repairAttemptCount++] = totalTicksElapsed;
        } else {
            repairAttemptTicks[0] = repairAttemptTicks[1];
            repairAttemptTicks[1] = totalTicksElapsed;
        }
    }

    /**
     * Dispatches a bounded asynchronous local repair search around {@code brokenIdx} on {@link Baritone#getExecutor()}.
     * Returns {@code true} if the caller should pause cleanly while repair runs, or {@code false} to fall back to full cancel/replan.
     */
    public boolean requestLocalRepair(PathExecutor exec, int brokenIdx) {
        synchronized (pathPlanLock) {
            if (repairInProgress != null) {
                return true;
            }
            CalculationContext execCtx = exec != null ? exec.getCalculationContext() : this.context;
            if (execCtx != null && execCtx.getClass() != CalculationContext.class) {
                return false;
            }
            if (exec == null || current != exec) {
                return false;
            }
            IPath execPath = exec.getPath();
            int startIdx = exec.getPosition();
            if (startIdx < 0 || startIdx >= execPath.length() - 1 || brokenIdx < startIdx || brokenIdx >= execPath.length() - 1) {
                return false;
            }
            if (isRepairThrottled()) {
                return false;
            }
            recordRepairAttempt();

            int rejoinStart = Math.min(brokenIdx + 1, execPath.length() - 1);
            int rejoinEnd = Math.min(brokenIdx + LOCAL_REPAIR_REJOIN_WINDOW, execPath.length() - 1);
            BetterBlockPos startPos = execPath.positions().get(startIdx);
            LocalRejoinGoal rejoinGoal = new LocalRejoinGoal(execPath, rejoinStart, rejoinEnd);
            CalculationContext repairCtx = new CalculationContext(baritone, true);
            Favoring repairFavoring = new Favoring(ctx, null, repairCtx, failedMovementTracker.activeAvoidances(System.currentTimeMillis()));
            int maxNodes = Math.max(1, Baritone.settings().localRepairMaxNodes.value);
            long timeout = Math.max(1L, Baritone.settings().localRepairTimeoutMS.value);
            AStarPathFinder repairFinder = new AStarPathFinder(
                    startPos, startPos.x, startPos.y, startPos.z,
                    rejoinGoal, repairFavoring, repairCtx, maxNodes
            );
            repairInProgress = repairFinder;
            logDebug("Starting async local repair from " + startPos + " around movement " + brokenIdx);

            Baritone.getExecutor().execute(() -> {
                PathCalculationResult result = repairFinder.calculate(timeout, timeout + 20L);
                synchronized (pathPlanLock) {
                    if (repairInProgress == repairFinder) {
                        repairInProgress = null;
                    }
                    if (current == exec && !exec.failed() && exec.getPosition() == startIdx
                            && result.getType() == PathCalculationResult.Type.SUCCESS_TO_GOAL
                            && result.getPath().isPresent()) {
                        IPath repairPath = result.getPath().get();
                        int rejoinIdx = rejoinGoal.getRejoinIndex(repairPath.getDest());
                        boolean isNoOpRepair = rejoinIdx > startIdx
                                && rejoinIdx < execPath.positions().size()
                                && repairPath.positions().equals(execPath.positions().subList(startIdx, rejoinIdx + 1));
                        Optional<SplicedPath> spliced = (!isNoOpRepair && rejoinIdx > startIdx)
                                ? SplicedPath.spliceRepair(execPath, startIdx, repairPath, rejoinIdx)
                                : Optional.empty();
                        if (spliced.isPresent()) {
                            current = exec.replaceWithRepairedPath(spliced.get(), startIdx);
                            if (next != null && !current.getPath().getDest().equals(next.getPath().getSrc())) {
                                next = null;
                            }
                            logDebug("Local repair succeeded (" + repairPath.length() + " positions, rejoined at " + rejoinIdx + ")");
                            return;
                        }
                    }
                    if (current == exec) {
                        logDebug("Local repair failed (" + result.getType() + "), falling back to full replan");
                        exec.markFailed();
                    }
                }
            });
            return true;
        }
    }

    public CalculationContext secretInternalGetCalculationContext() {
        if (context == null) {
            context = new CalculationContext(baritone, true);
        }
        return context;
    }

    public Optional<Double> estimatedTicksToGoal() {
        BetterBlockPos currentPos = ctx.playerFeet();
        if (goal == null || currentPos == null || startPosition == null) {
            return Optional.empty();
        }
        if (goal.isInGoal(ctx.playerFeet())) {
            resetEstimatedTicksToGoal();
            return Optional.of(0.0);
        }
        if (ticksElapsedSoFar == 0) {
            return Optional.empty();
        }
        double current = goal.heuristic(currentPos.x, currentPos.y, currentPos.z);
        double start = goal.heuristic(startPosition.x, startPosition.y, startPosition.z);
        if (current == start) {// can't check above because current and start can be equal even if currentPos and startPosition are not
            return Optional.empty();
        }
        double eta = Math.abs(current - goal.heuristic()) * ticksElapsedSoFar / Math.abs(start - current);
        return Optional.of(eta);
    }

    private void resetEstimatedTicksToGoal() {
        resetEstimatedTicksToGoal(expectedSegmentStart);
    }

    private void resetEstimatedTicksToGoal(BlockPos start) {
        resetEstimatedTicksToGoal(new BetterBlockPos(start));
    }

    private void resetEstimatedTicksToGoal(BetterBlockPos start) {
        ticksElapsedSoFar = 0;
        startPosition = start;
    }

    /**
     * See issue #209
     *
     * @return The starting {@link BlockPos} for a new path
     */
    public BetterBlockPos pathStart() { // TODO move to a helper or util class
        BetterBlockPos feet = ctx.playerFeet();
        if (!MovementHelper.canWalkOn(ctx, feet.below())) {
            if (ctx.player().onGround()) {
                double playerX = ctx.player().position().x;
                double playerZ = ctx.player().position().z;
                ArrayList<BetterBlockPos> closest = new ArrayList<>();
                for (int dx = -1; dx <= 1; dx++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        closest.add(new BetterBlockPos(feet.x + dx, feet.y, feet.z + dz));
                    }
                }
                closest.sort(Comparator.comparingDouble(pos -> ((pos.x + 0.5D) - playerX) * ((pos.x + 0.5D) - playerX) + ((pos.z + 0.5D) - playerZ) * ((pos.z + 0.5D) - playerZ)));
                for (int i = 0; i < 4; i++) {
                    BetterBlockPos possibleSupport = closest.get(i);
                    double xDist = Math.abs((possibleSupport.x + 0.5D) - playerX);
                    double zDist = Math.abs((possibleSupport.z + 0.5D) - playerZ);
                    if (xDist > 0.8 && zDist > 0.8) {
                        // can't possibly be sneaking off of this one, we're too far away
                        continue;
                    }
                    if (MovementHelper.canWalkOn(ctx, possibleSupport.below()) && MovementHelper.canWalkThrough(ctx, possibleSupport) && MovementHelper.canWalkThrough(ctx, possibleSupport.above())) {
                        // this is plausible
                        //logDebug("Faking path start assuming player is standing off the edge of a block");
                        return possibleSupport;
                    }
                }

            } else {
                // !onGround
                // we're in the middle of a jump
                if (MovementHelper.canWalkOn(ctx, feet.below().below())) {
                    //logDebug("Faking path start assuming player is midair and falling");
                    return feet.below();
                }
            }
        }
        return feet;
    }

    /**
     * In a new thread, pathfind to target blockpos
     *
     * @param start
     * @param talkAboutIt
     */
    private void findPathInNewThread(final BlockPos start, final boolean talkAboutIt, CalculationContext context) {
        // this must be called with synchronization on pathCalcLock!
        // actually, we can check this, muahaha
        if (!Thread.holdsLock(pathCalcLock)) {
            throw new IllegalStateException("Must be called with synchronization on pathCalcLock");
            // why do it this way? it's already indented so much that putting the whole thing in a synchronized(pathCalcLock) was just too much lol
        }
        if (inProgress != null) {
            throw new IllegalStateException("Already doing it"); // should have been checked by caller
        }
        if (!context.safeForThreadedUse) {
            throw new IllegalStateException("Improper context thread safety level");
        }
        Goal goal = this.goal;
        if (goal == null) {
            logDebug("no goal"); // TODO should this be an exception too? definitely should be checked by caller
            return;
        }
        long primaryTimeout;
        long failureTimeout;
        if (current == null) {
            primaryTimeout = Baritone.settings().primaryTimeoutMS.value;
            failureTimeout = Baritone.settings().failureTimeoutMS.value;
        } else {
            primaryTimeout = Baritone.settings().planAheadPrimaryTimeoutMS.value;
            failureTimeout = Baritone.settings().planAheadFailureTimeoutMS.value;
        }
        AbstractNodeCostSearch pathfinder = createPathfinder(start, goal, current == null ? null : current.getPath(), context);
        if (!Objects.equals(pathfinder.getGoal(), goal)) { // will return the exact same object if simplification didn't happen
            logDebug("Simplifying " + goal.getClass() + " to GoalXZ due to distance");
        }
        inProgress = pathfinder;
        Baritone.getExecutor().execute(() -> {
            if (talkAboutIt) {
                logDebug("Starting to search for path from " + start + " to " + goal);
            }

            try {
                PathCalculationResult calcResult = pathfinder.calculate(primaryTimeout, failureTimeout);
                synchronized (pathPlanLock) {
                    boolean stillActive;
                    synchronized (pathCalcLock) {
                        stillActive = (inProgress == pathfinder);
                    }
                    if (!stillActive || calcResult.getType() == PathCalculationResult.Type.CANCELLATION) {
                        return;
                    }
                    if (!Objects.equals(goal, this.goal)) {
                        return;
                    }
                    Optional<PathExecutor> executor = calcResult.getPath().map(p -> new PathExecutor(PathingBehavior.this, p, context));
                    if (current == null) {
                        if (executor.isPresent()) {
                            if (executor.get().getPath().positions().contains(expectedSegmentStart)) {
                                queuePathEvent(PathEvent.CALC_FINISHED_NOW_EXECUTING);
                                current = executor.get();
                                resetEstimatedTicksToGoal(start);
                            } else {
                                logDebug("Warning: discarding orphan path segment with incorrect start");
                            }
                        } else {
                            if (calcResult.getType() != PathCalculationResult.Type.EXCEPTION) {
                                // don't dispatch CALC_FAILED on cancellation
                                queuePathEvent(PathEvent.CALC_FAILED);
                            }
                        }
                    } else {
                        if (next == null) {
                            if (executor.isPresent()) {
                                if (executor.get().getPath().getSrc().equals(current.getPath().getDest())) {
                                    queuePathEvent(PathEvent.NEXT_SEGMENT_CALC_FINISHED);
                                    next = executor.get();
                                } else {
                                    logDebug("Warning: discarding orphan next segment with incorrect start");
                                }
                            } else {
                                queuePathEvent(PathEvent.NEXT_CALC_FAILED);
                            }
                        } else {
                            // no point in throwing an exception here, and it gets it stuck with inProgress being not null
                            logDirect("Warning: PathingBehavior illegal state! Discarding invalid path!");
                        }
                    }
                    if (talkAboutIt && current != null && current.getPath() != null) {
                        if (goal.isInGoal(current.getPath().getDest())) {
                            logDebug("Finished finding a path from " + start + " to " + goal + ". " + current.getPath().getNumNodesConsidered() + " nodes considered");
                        } else {
                            logDebug("Found path segment from " + start + " towards " + goal + ". " + current.getPath().getNumNodesConsidered() + " nodes considered");
                        }
                    }
                }
            } finally {
                synchronized (pathCalcLock) {
                    if (inProgress == pathfinder) {
                        inProgress = null;
                    }
                }
            }
        });
    }

    public void recordFailedMovementDest(BetterBlockPos dest) {
        if (dest != null) {
            failedMovementTracker.recordFailure(dest, System.currentTimeMillis());
        }
    }

    /**
     * Tracks movement destinations that recently timed out or triggered the stuck watchdog so the next
     * repath strongly prefers alternate routes instead of looping on the exact same broken movement.
     */
    public static final class FailedMovementTracker {
        static final long TTL_MS = 15_000L;
        static final int MAX_ENTRIES = 16;

        private static final class Entry {
            long expireMs;
            int failures;

            Entry(long expireMs, int failures) {
                this.expireMs = expireMs;
                this.failures = failures;
            }
        }

        private final LinkedHashMap<BetterBlockPos, Entry> entries = new LinkedHashMap<>();

        public synchronized void recordFailure(BetterBlockPos dest, long nowMs) {
            pruneLocked(nowMs);
            Entry prev = entries.remove(dest);
            int count = (prev == null) ? 1 : Math.min(prev.failures + 1, 5);
            entries.put(dest, new Entry(nowMs + TTL_MS, count));
            while (entries.size() > MAX_ENTRIES) {
                Iterator<BetterBlockPos> it = entries.keySet().iterator();
                if (it.hasNext()) {
                    it.next();
                    it.remove();
                } else {
                    break;
                }
            }
        }

        public synchronized List<Avoidance> activeAvoidances(long nowMs) {
            pruneLocked(nowMs);
            if (entries.isEmpty()) {
                return List.of();
            }
            List<Avoidance> out = new ArrayList<>(entries.size());
            for (Map.Entry<BetterBlockPos, Entry> e : entries.entrySet()) {
                int c = e.getValue().failures;
                double coeff = c <= 1 ? 6.0 : (c == 2 ? 20.0 : 50.0);
                out.add(new Avoidance(e.getKey(), coeff, 0));
            }
            return out;
        }

        public synchronized void clear() {
            entries.clear();
        }

        private void pruneLocked(long nowMs) {
            entries.entrySet().removeIf(e -> e.getValue().expireMs <= nowMs);
        }
    }

    private AbstractNodeCostSearch createPathfinder(BlockPos start, Goal goal, IPath previous, CalculationContext context) {
        Goal transformed = goal;
        if (Baritone.settings().simplifyUnloadedYCoord.value && goal instanceof IGoalRenderPos) {
            BlockPos pos = ((IGoalRenderPos) goal).getGoalPos();
            if (!context.bsi.worldContainsLoadedChunk(pos.getX(), pos.getZ())) {
                transformed = new GoalXZ(pos.getX(), pos.getZ());
            }
        }
        Favoring favoring = new Favoring(
                context.getBaritone().getPlayerContext(),
                previous,
                context,
                failedMovementTracker.activeAvoidances(System.currentTimeMillis()));
        BetterBlockPos feet = ctx.playerFeet();
        var realStart = new BetterBlockPos(start);
        var sub = feet.subtract(realStart);
        if (feet.getY() == realStart.getY() && Math.abs(sub.getX()) <= 1 && Math.abs(sub.getZ()) <= 1) {
            realStart = feet;
        }
        return new AStarPathFinder(realStart, start.getX(), start.getY(), start.getZ(), transformed, favoring, context);

    }

    @Override
    public void onRenderPass(RenderEvent event) {
        PathRenderer.render(event, this);
    }
}
