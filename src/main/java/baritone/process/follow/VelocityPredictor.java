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

package baritone.process.follow;

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import net.minecraft.world.phys.Vec3;

/**
 * Pure, headless-testable EMA velocity predictor, heading-relative offset calculator, and
 * standoff/kiting goal vector helper for {@link baritone.process.FollowProcess}.
 */
public final class VelocityPredictor {

    private static final double DEFAULT_ALPHA = 0.35;
    private static final double TELEPORT_SPEED_SQ = 6.0 * 6.0;

    private static final class Tracked {
        Vec3 lastPos;
        Vec3 emaVel;
        long lastTick;

        Tracked(Vec3 pos, long tick) {
            this.lastPos = pos;
            this.emaVel = Vec3.ZERO;
            this.lastTick = tick;
        }
    }

    private final double alpha;
    private final Int2ObjectOpenHashMap<Tracked> tracks = new Int2ObjectOpenHashMap<>();

    public VelocityPredictor() {
        this(DEFAULT_ALPHA);
    }

    public VelocityPredictor(double alpha) {
        this.alpha = Math.max(0.05, Math.min(1.0, alpha));
    }

    public void clear() {
        tracks.clear();
    }

    /**
     * Records an observation of entity {@code entityId} at {@code pos} on {@code tick}.
     */
    public Vec3 update(int entityId, Vec3 pos, long tick) {
        Tracked tracked = tracks.get(entityId);
        if (tracked == null) {
            tracked = new Tracked(pos, tick);
            tracks.put(entityId, tracked);
            return Vec3.ZERO;
        }
        long dt = tick - tracked.lastTick;
        if (dt <= 0) {
            return tracked.emaVel;
        }
        Vec3 delta = pos.subtract(tracked.lastPos).scale(1.0 / dt);
        if (dt > 20 || delta.lengthSqr() > TELEPORT_SPEED_SQ) {
            // Reset EMA on teleport or long tracking gap
            tracked.emaVel = Vec3.ZERO;
        } else {
            double a = alpha;
            double b = 1.0 - a;
            tracked.emaVel = new Vec3(
                    a * delta.x + b * tracked.emaVel.x,
                    a * delta.y + b * tracked.emaVel.y,
                    a * delta.z + b * tracked.emaVel.z
            );
        }
        tracked.lastPos = pos;
        tracked.lastTick = tick;
        return tracked.emaVel;
    }

    public Vec3 getVelocity(int entityId) {
        Tracked tracked = tracks.get(entityId);
        return tracked != null ? tracked.emaVel : Vec3.ZERO;
    }

    public void pruneStale(long currentTick, long maxAgeTicks) {
        tracks.values().removeIf(t -> currentTick - t.lastTick > maxAgeTicks);
    }

    /**
     * Extrapolates the entity's future position {@code leadTicks} ahead along its horizontal EMA
     * velocity, clamped to {@code maxLeadBlocks}.
     */
    public Vec3 predictPosition(int entityId, Vec3 currentPos, double leadTicks, double maxLeadBlocks) {
        if (leadTicks <= 0.0 || maxLeadBlocks <= 0.0) {
            return currentPos;
        }
        Vec3 vel = getVelocity(entityId);
        double dx = vel.x * leadTicks;
        double dz = vel.z * leadTicks;
        double horizLen = Math.hypot(dx, dz);
        if (horizLen < 1e-4) {
            return currentPos;
        }
        if (horizLen > maxLeadBlocks) {
            double scale = maxLeadBlocks / horizLen;
            dx *= scale;
            dz *= scale;
        }
        return new Vec3(currentPos.x + dx, currentPos.y, currentPos.z + dz);
    }

    /**
     * Computes the desired world target position applying optional compass/heading-relative offset
     * and optional hostile standoff/kiting retreat vector.
     */
    public static Vec3 computeTargetPosition(
            Vec3 basePos,
            float targetYawDeg,
            Vec3 playerPos,
            double offsetDistance,
            float offsetDirectionDeg,
            boolean relativeToHeading,
            double standoffDistance
    ) {
        // Standoff / kiting mode overrides close pursuit when target is inside standoff ring
        if (standoffDistance > 0.0 && playerPos != null) {
            double dx = playerPos.x - basePos.x;
            double dz = playerPos.z - basePos.z;
            double dist = Math.hypot(dx, dz);
            if (dist < standoffDistance) {
                double ux;
                double uz;
                if (dist > 1e-4) {
                    ux = dx / dist;
                    uz = dz / dist;
                } else {
                    double rad = Math.toRadians(targetYawDeg);
                    ux = Math.sin(rad);
                    uz = -Math.cos(rad);
                }
                return new Vec3(
                        basePos.x + ux * (standoffDistance + 1.0),
                        playerPos.y,
                        basePos.z + uz * (standoffDistance + 1.0)
                );
            }
        }

        if (offsetDistance == 0.0) {
            return basePos;
        }
        float effectiveYaw = relativeToHeading ? (targetYawDeg + offsetDirectionDeg) : offsetDirectionDeg;
        double rad = Math.toRadians(effectiveYaw);
        double ox = -Math.sin(rad) * offsetDistance;
        double oz = Math.cos(rad) * offsetDistance;
        return new Vec3(basePos.x + ox, basePos.y, basePos.z + oz);
    }
}
