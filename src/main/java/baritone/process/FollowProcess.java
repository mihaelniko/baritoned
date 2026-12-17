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
import baritone.api.pathing.goals.Goal;
import baritone.api.pathing.goals.GoalBlock;
import baritone.api.pathing.goals.GoalComposite;
import baritone.api.pathing.goals.GoalNear;
import baritone.api.pathing.goals.GoalRunAway;
import baritone.api.process.IFollowProcess;
import baritone.api.process.PathingCommand;
import baritone.api.process.PathingCommandType;
import baritone.api.utils.BetterBlockPos;
import baritone.pathing.movement.MovementHelper;
import baritone.process.follow.VelocityPredictor;
import baritone.utils.BaritoneProcessHelper;
import baritone.utils.BlockStateInterface;
import it.unimi.dsi.fastutil.ints.Int2LongOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.Vec3;

import java.util.*;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * Velocity-predictive entity pursuit process with last-known-position tracking, heading-relative
 * offsets, optional standoff/kiting mode, nearest-K capping, and temporary failure blacklisting.
 *
 * @author leijurv
 */
public final class FollowProcess extends BaritoneProcessHelper implements IFollowProcess {

    private static final long FAILURE_BLACKLIST_TICKS = 100L;

    private Predicate<Entity> filter;
    private List<Entity> cache = Collections.emptyList();
    private boolean into; // walk straight into the target, regardless of settings

    private final VelocityPredictor velocityPredictor = new VelocityPredictor();
    private final Int2LongOpenHashMap blacklistedUntilTick = new Int2LongOpenHashMap();
    private long lastScanTick = Long.MIN_VALUE;
    private BlockPos lastKnownTargetPos;
    private long lastSeenTick = Long.MIN_VALUE;

    public FollowProcess(Baritone baritone) {
        super(baritone);
        blacklistedUntilTick.defaultReturnValue(Long.MIN_VALUE);
    }

    @Override
    public PathingCommand onTick(boolean calcFailed, boolean isSafeToCancel) {
        long now = currentTick();
        ensureScanned(now);

        if (calcFailed && !cache.isEmpty()) {
            Entity nearest = cache.get(0);
            blacklistedUntilTick.put(nearest.getId(), now + FAILURE_BLACKLIST_TICKS);
            cache = cache.stream()
                    .filter(e -> blacklistedUntilTick.get(e.getId()) <= now)
                    .collect(Collectors.toList());
        }

        if (cache.isEmpty()) {
            if (calcFailed) {
                lastKnownTargetPos = null;
                return new PathingCommand(null, PathingCommandType.DEFER);
            }
            if (!into && lastKnownTargetPos != null
                    && now - lastSeenTick <= Baritone.settings().followLostTargetTicks.value) {
                if (ctx.playerFeet().distSqr(lastKnownTargetPos) <= 4) {
                    lastKnownTargetPos = null;
                    return new PathingCommand(null, PathingCommandType.DEFER);
                }
                return new PathingCommand(
                        new GoalNear(lastKnownTargetPos, Math.max(1, Baritone.settings().followRadius.value)),
                        PathingCommandType.REVALIDATE_GOAL_AND_PATH
                );
            }
            return new PathingCommand(null, PathingCommandType.DEFER);
        }

        for (Entity e : cache) {
            velocityPredictor.update(e.getId(), e.position(), now);
        }
        velocityPredictor.pruneStale(now, 200L);

        Entity primary = cache.get(0);
        lastKnownTargetPos = primary.blockPosition();
        lastSeenTick = now;

        int maxTargets = Math.max(1, Baritone.settings().followMaxTargets.value);
        int count = Math.min(maxTargets, cache.size());
        Goal[] goals = new Goal[count];
        for (int i = 0; i < count; i++) {
            goals[i] = towards(cache.get(i));
        }
        Goal goal = count == 1 ? goals[0] : new GoalComposite(goals);
        return new PathingCommand(goal, PathingCommandType.REVALIDATE_GOAL_AND_PATH);
    }

    private Goal towards(Entity following) {
        Vec3 actualPos = following.position();
        if (into) {
            return new GoalBlock(new BetterBlockPos(actualPos.x, actualPos.y, actualPos.z));
        }

        // Compute standoff retreat from the target's ACTUAL position with hysteresis so we never kite jitter or aim into walls
        double standoff = Baritone.settings().followStandoffDistance.value;
        if (standoff > 0.0 && ctx.player() != null) {
            double dist = following.distanceTo(ctx.player());
            if (dist < standoff - 0.5) {
                return new GoalRunAway(standoff, following.blockPosition());
            }
        }

        Vec3 basePos = actualPos;
        if (Baritone.settings().followVelocityPrediction.value) {
            double dist = ctx.player() != null ? following.distanceTo(ctx.player()) : 0.0;
            double leadTicks = Math.min(12.0, Math.max(2.0, dist * 0.6));
            Vec3 predicted = velocityPredictor.predictPosition(
                    following.getId(),
                    actualPos,
                    leadTicks,
                    Baritone.settings().followLeadMaxBlocks.value
            );
            // Clamp predicted position against solid walls so we don't pathfind into an unreachable block
            if (ctx.world() != null) {
                BetterBlockPos predBlock = new BetterBlockPos(predicted.x, predicted.y, predicted.z);
                if (!MovementHelper.canWalkThrough(ctx, predBlock)) {
                    Vec3 mid = actualPos.lerp(predicted, 0.5);
                    BetterBlockPos midBlock = new BetterBlockPos(mid.x, mid.y, mid.z);
                    basePos = MovementHelper.canWalkThrough(ctx, midBlock) ? mid : actualPos;
                } else {
                    basePos = predicted;
                }
            } else {
                basePos = predicted;
            }
        }

        Vec3 targetVec = VelocityPredictor.computeTargetPosition(
                basePos,
                following.getYRot(),
                ctx.player() != null ? ctx.player().position() : null,
                Baritone.settings().followOffsetDistance.value,
                Baritone.settings().followOffsetDirection.value,
                Baritone.settings().followRelativeToTargetHeading.value,
                0.0
        );
        BlockPos pos = new BetterBlockPos(targetVec.x, targetVec.y, targetVec.z);
        return new GoalNear(pos, Baritone.settings().followRadius.value);
    }

    private boolean followable(Entity entity, long now) {
        if (entity == null) {
            return false;
        }
        if (!entity.isAlive()) {
            return false;
        }
        if (entity.equals(ctx.player())) {
            return false;
        }
        if (blacklistedUntilTick.get(entity.getId()) > now) {
            return false;
        }
        int maxDist = Baritone.settings().followTargetMaxDistance.value;
        if (maxDist != 0 && entity.distanceToSqr(ctx.player()) > (double) maxDist * maxDist) {
            return false;
        }
        return true;
    }

    private void ensureScanned(long now) {
        if (now < lastScanTick) {
            // World gameTime jumped backwards (e.g. dimension change or /time set); reset scan timestamp
            lastScanTick = Long.MIN_VALUE;
            blacklistedUntilTick.clear();
        }
        if (lastScanTick == now && cache != null) {
            return;
        }
        lastScanTick = now;
        cache = ctx.entitiesStream()
                .filter(e -> followable(e, now))
                .filter(this.filter)
                .distinct()
                .sorted(Comparator.comparingDouble(e -> ctx.player() != null ? e.distanceToSqr(ctx.player()) : 0.0))
                .collect(Collectors.toList());
    }

    private long currentTick() {
        return ctx.world() != null ? ctx.world().getGameTime() : 0L;
    }

    @Override
    public boolean isActive() {
        if (filter == null) {
            return false;
        }
        long now = currentTick();
        ensureScanned(now);
        if (!cache.isEmpty()) {
            return true;
        }
        return !into
                && lastKnownTargetPos != null
                && now - lastSeenTick <= Baritone.settings().followLostTargetTicks.value;
    }

    @Override
    public void onLostControl() {
        filter = null;
        cache = Collections.emptyList();
        velocityPredictor.clear();
        blacklistedUntilTick.clear();
        lastScanTick = Long.MIN_VALUE;
        lastKnownTargetPos = null;
        lastSeenTick = Long.MIN_VALUE;
    }

    @Override
    public String displayName0() {
        if (cache.isEmpty() && lastKnownTargetPos != null) {
            return "Following last known " + lastKnownTargetPos;
        }
        if (cache.size() > 3) {
            return "Following " + cache.size() + " entities";
        }
        return "Following " + cache;
    }

    @Override
    public void follow(Predicate<Entity> filter) {
        this.filter = filter;
        this.into = false;
        this.lastScanTick = Long.MIN_VALUE;
        this.lastKnownTargetPos = null;
        this.velocityPredictor.clear();
        this.blacklistedUntilTick.clear();
    }

    @Override
    public void pickup(Predicate<ItemStack> filter) {
        this.filter = e -> e instanceof ItemEntity && filter.test(((ItemEntity) e).getItem());
        this.into = true;
        this.lastScanTick = Long.MIN_VALUE;
        this.lastKnownTargetPos = null;
        this.velocityPredictor.clear();
        this.blacklistedUntilTick.clear();
    }

    @Override
    public List<Entity> following() {
        return cache;
    }

    @Override
    public Predicate<Entity> currentFilter() {
        return filter;
    }
}
