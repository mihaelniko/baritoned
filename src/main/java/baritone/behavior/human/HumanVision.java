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

package baritone.behavior.human;

import baritone.api.utils.Rotation;
import baritone.api.utils.RotationUtils;
import baritone.utils.BlockStateInterface;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/**
 * Pure, headless-testable human visual perception engine for the global {@code #human} layer and
 * {@link baritone.process.RealisticExplorerProcess}.
 * <p>
 * Enforces horizontal/vertical FOV cones, light-level visibility thresholds, line-of-sight
 * occlusion (via live {@link Level#clip} or voxel DDA against {@link BlockStateInterface}), and
 * a per-target reaction-delay buffer so Baritone never exhibits 360-degree x-ray or 0-tick snaps.
 */
public final class HumanVision {

    private final Long2LongOpenHashMap firstSeenTicks = new Long2LongOpenHashMap();
    private final Long2LongOpenHashMap lastSeenTicks = new Long2LongOpenHashMap();

    public HumanVision() {
        firstSeenTicks.defaultReturnValue(Long.MIN_VALUE);
        lastSeenTicks.defaultReturnValue(Long.MIN_VALUE);
    }

    public void clear() {
        firstSeenTicks.clear();
        lastSeenTicks.clear();
    }

    /**
     * Tests whether {@code targetPos} lies inside the viewer's FOV cone centered on {@code lookRot}.
     */
    public static boolean isWithinFov(
            Rotation lookRot,
            Vec3 eyePos,
            Vec3 targetPos,
            double horizontalFovDeg,
            double verticalFovDeg
    ) {
        Vec3 toTarget = targetPos.subtract(eyePos);
        double len = toTarget.length();
        if (len < 1e-4) {
            return true;
        }
        Vec3 dir = toTarget.scale(1.0 / len);
        Vec3 forward = RotationUtils.calcLookDirectionFromRotation(lookRot).normalize();

        // Overall cone angle check against half-max FOV first
        double dot = Math.max(-1.0, Math.min(1.0, forward.dot(dir)));
        if (dot <= 0.0 && horizontalFovDeg <= 179.0) {
            return false;
        }

        // Decompose into yaw and pitch angular error relative to lookRot
        Rotation toRot = RotationUtils.calcRotationFromVec3d(eyePos, targetPos, lookRot);
        double dYaw = Math.abs(wrapAngleDeg(toRot.getYaw() - lookRot.getYaw()));
        double dPitch = Math.abs(toRot.getPitch() - lookRot.getPitch());
        return dYaw <= horizontalFovDeg * 0.5 && dPitch <= verticalFovDeg * 0.5;
    }

    private static double wrapAngleDeg(double deg) {
        double wrapped = (deg + 180.0) % 360.0;
        if (wrapped < 0.0) {
            wrapped += 360.0;
        }
        return wrapped - 180.0;
    }

    /**
     * Light-level visibility gate: pitch-black non-emissive targets cannot be spotted without
     * Night Vision.
     */
    public static boolean isLightSufficient(
            int blockLight,
            int skyLight,
            boolean hasNightVision,
            boolean targetEmissive,
            int minLight
    ) {
        if (hasNightVision || targetEmissive || minLight <= 0) {
            return true;
        }
        return Math.max(blockLight, skyLight) >= minLight;
    }

    /**
     * Headless-testable voxel line-of-sight raycast against a {@link BlockStateInterface}.
     * Returns {@code true} if no opaque solid block occludes the ray from {@code start} to
     * {@code end} before reaching {@code targetBlock} (nullable for entity targets).
     */
    public static boolean hasLineOfSight(BlockStateInterface bsi, Vec3 start, Vec3 end, BlockPos targetBlock) {
        if (bsi == null) {
            return true;
        }
        Vec3 delta = end.subtract(start);
        double dist = delta.length();
        if (dist < 1e-4) {
            return true;
        }
        int steps = Math.max(2, (int) Math.ceil(dist * 3.0));
        double stepX = delta.x / steps;
        double stepY = delta.y / steps;
        double stepZ = delta.z / steps;

        int startBx = (int) Math.floor(start.x);
        int startBy = (int) Math.floor(start.y);
        int startBz = (int) Math.floor(start.z);

        int prevBx = Integer.MIN_VALUE;
        int prevBy = Integer.MIN_VALUE;
        int prevBz = Integer.MIN_VALUE;

        for (int i = 1; i < steps; i++) {
            int bx = (int) Math.floor(start.x + stepX * i);
            int by = (int) Math.floor(start.y + stepY * i);
            int bz = (int) Math.floor(start.z + stepZ * i);
            if (bx == prevBx && by == prevBy && bz == prevBz) {
                continue;
            }
            prevBx = bx;
            prevBy = by;
            prevBz = bz;
            if (bx == startBx && by == startBy && bz == startBz) {
                continue;
            }
            if (targetBlock != null && bx == targetBlock.getX() && by == targetBlock.getY() && bz == targetBlock.getZ()) {
                return true;
            }
            BlockState state = bsi.get0(bx, by, bz);
            if (!state.isAir() && state.canOcclude()) {
                return false;
            }
        }
        return true;
    }

    /**
     * Live Minecraft {@code Level.clip} line-of-sight check using {@link ClipContext.Block#VISUAL}.
     */
    public static boolean hasLineOfSight(Level world, Entity viewer, Vec3 eyePos, Vec3 targetPos, BlockPos targetBlock) {
        if (world == null || viewer == null) {
            return true;
        }
        BlockHitResult hit = world.clip(new ClipContext(
                eyePos,
                targetPos,
                ClipContext.Block.VISUAL,
                ClipContext.Fluid.NONE,
                viewer
        ));
        if (hit.getType() == HitResult.Type.MISS) {
            return true;
        }
        return targetBlock != null && hit.getBlockPos().equals(targetBlock);
    }

    /**
     * Records a visual observation of {@code targetKey} at {@code currentTick} and returns
     * {@code true} once the target has been perceived for at least {@code reactionDelayTicks}.
     */
    public boolean observeAndCheckReacted(long targetKey, long currentTick, int reactionDelayTicks) {
        long first = firstSeenTicks.get(targetKey);
        if (first == Long.MIN_VALUE) {
            firstSeenTicks.put(targetKey, currentTick);
            lastSeenTicks.put(targetKey, currentTick);
            return reactionDelayTicks <= 0;
        }
        lastSeenTicks.put(targetKey, currentTick);
        return (currentTick - first) >= Math.max(0, reactionDelayTicks);
    }

    public boolean hasObserved(long targetKey) {
        return firstSeenTicks.get(targetKey) != Long.MIN_VALUE;
    }

    /**
     * Marks {@code targetKey} as already perceived and reacted to at {@code currentTick}
     * (e.g., an attacker that just hit the player from outside the front FOV cone).
     */
    public void markObserved(long targetKey, long currentTick) {
        if (firstSeenTicks.get(targetKey) == Long.MIN_VALUE) {
            firstSeenTicks.put(targetKey, currentTick - 100L);
        }
        lastSeenTicks.put(targetKey, currentTick);
    }

    /**
     * Returns {@code true} when {@code targetKey} was already visually spotted and reacted to
     * within the last {@code memoryTicks} ticks — preserving human object permanence after
     * turning 180 degrees to sprint away ({@code GoalRunAway}) or briefly losing LOS behind
     * a tree/cliff lip.
     */
    public boolean wasRecentlyObserved(long targetKey, long currentTick, int reactionDelayTicks, long memoryTicks) {
        long first = firstSeenTicks.get(targetKey);
        long last = lastSeenTicks.get(targetKey);
        if (first == Long.MIN_VALUE || last == Long.MIN_VALUE) {
            return false;
        }
        return (last - first) >= Math.max(0, reactionDelayTicks)
                && (currentTick - last) <= Math.max(0L, memoryTicks);
    }

    /**
     * Evicts targets not seen within {@code maxUnseenTicks}.
     */
    public void pruneStale(long currentTick, long maxUnseenTicks) {
        if (firstSeenTicks.isEmpty()) {
            return;
        }
        long[] staleKeys = null;
        int staleCount = 0;
        for (Long2LongOpenHashMap.Entry e : lastSeenTicks.long2LongEntrySet()) {
            if (currentTick - e.getLongValue() > maxUnseenTicks) {
                if (staleKeys == null) {
                    staleKeys = new long[8];
                } else if (staleCount == staleKeys.length) {
                    staleKeys = java.util.Arrays.copyOf(staleKeys, staleKeys.length * 2);
                }
                staleKeys[staleCount++] = e.getLongKey();
            }
        }
        for (int i = 0; i < staleCount; i++) {
            firstSeenTicks.remove(staleKeys[i]);
            lastSeenTicks.remove(staleKeys[i]);
        }
    }

    public int trackedCount() {
        return firstSeenTicks.size();
    }
}
