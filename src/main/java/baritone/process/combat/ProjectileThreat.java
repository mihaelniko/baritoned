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

package baritone.process.combat;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.entity.projectile.ShulkerBullet;
import net.minecraft.world.entity.projectile.arrow.AbstractArrow;
import net.minecraft.world.entity.projectile.hurtingprojectile.DragonFireball;
import net.minecraft.world.entity.projectile.hurtingprojectile.LargeFireball;
import net.minecraft.world.entity.projectile.hurtingprojectile.SmallFireball;
import net.minecraft.world.entity.projectile.hurtingprojectile.WitherSkull;
import net.minecraft.world.entity.projectile.hurtingprojectile.windcharge.AbstractWindCharge;
import net.minecraft.world.entity.projectile.hurtingprojectile.windcharge.BreezeWindCharge;
import net.minecraft.world.entity.projectile.throwableitemprojectile.AbstractThrownPotion;
import net.minecraft.world.phys.Vec3;

import java.util.List;
import java.util.Optional;

/**
 * Pure geometric evaluator for incoming hostile projectiles in MC {@code 26.3}.
 * Detects imminent impacts and recommends {@link Action#DEFLECT} (for Ghast fireballs
 * and Breeze wind charges), {@link Action#SHIELD} (for arrows, tridents, small fireballs,
 * shulker bullets), or {@link Action#SIDESTEP} (for unblockable/splash projectiles or
 * when no shield is ready).
 */
public final class ProjectileThreat {

    public enum Action {
        NONE,
        DEFLECT,
        SHIELD,
        SIDESTEP
    }

    public static final class ProjectileSnapshot {
        public final int entityId;
        public final Vec3 position;
        public final Vec3 velocity;
        public final boolean deflectable;
        public final boolean blockableByShield;
        public final boolean ownedByPlayer;

        public ProjectileSnapshot(
                int entityId,
                Vec3 position,
                Vec3 velocity,
                boolean deflectable,
                boolean blockableByShield,
                boolean ownedByPlayer
        ) {
            this.entityId = entityId;
            this.position = position;
            this.velocity = velocity;
            this.deflectable = deflectable;
            this.blockableByShield = blockableByShield;
            this.ownedByPlayer = ownedByPlayer;
        }
    }

    public static final class Assessment {
        public final int entityId;
        public final Action action;
        public final Vec3 projectilePos;
        public final Vec3 sourceDirection;
        public final double ticksToImpact;
        public final double distance;

        public Assessment(
                int entityId,
                Action action,
                Vec3 projectilePos,
                Vec3 sourceDirection,
                double ticksToImpact,
                double distance
        ) {
            this.entityId = entityId;
            this.action = action;
            this.projectilePos = projectilePos;
            this.sourceDirection = sourceDirection;
            this.ticksToImpact = ticksToImpact;
            this.distance = distance;
        }
    }

    /** Minimum projectile speed (blocks/tick) to be treated as in-flight (filters grounded arrows). */
    public static final double MIN_FLIGHT_SPEED_SQ = 0.0225; // 0.15 blocks/tick
    /** Maximum lookahead horizon in ticks for projectile threat alerts. */
    public static final double MAX_IMPACT_HORIZON_TICKS = 16.0;
    /** Lateral clearance threshold (blocks from player torso center) considered a hit threat. */
    public static final double HIT_CORRIDOR_RADIUS = 1.65;

    private ProjectileThreat() {
    }

    /**
     * Extracts a {@link ProjectileSnapshot} from a live MC {@code 26.3} entity if it is a
     * dangerous in-flight projectile not owned by {@code player}.
     */
    public static Optional<ProjectileSnapshot> fromEntity(Entity entity, Player player) {
        if (entity == null || !entity.isAlive() || entity.isRemoved() || player == null) {
            return Optional.empty();
        }
        if (!(entity instanceof Projectile proj)) {
            return Optional.empty();
        }
        Entity owner = proj.getOwner();
        boolean ownedByPlayer = owner != null && owner.getId() == player.getId();
        if (ownedByPlayer) {
            return Optional.empty();
        }

        boolean deflectable = false;
        boolean blockable = false;
        if (entity instanceof LargeFireball) {
            deflectable = true;
            blockable = true;
        } else if (entity instanceof BreezeWindCharge || entity instanceof AbstractWindCharge) {
            deflectable = true;
            blockable = true;
        } else if (entity instanceof AbstractArrow) {
            blockable = true;
        } else if (entity instanceof SmallFireball || entity instanceof ShulkerBullet) {
            blockable = true;
        } else if (entity instanceof WitherSkull || entity instanceof DragonFireball || entity instanceof AbstractThrownPotion) {
            blockable = false;
        } else {
            return Optional.empty();
        }

        Vec3 vel = entity.getDeltaMovement();
        // Shulker bullets move slowly (~0.18 b/t) and home in; keep lower speed floor for them
        double minSq = (entity instanceof ShulkerBullet) ? 0.0025 : MIN_FLIGHT_SPEED_SQ;
        if (vel.lengthSqr() < minSq) {
            return Optional.empty();
        }
        return Optional.of(new ProjectileSnapshot(
                entity.getId(),
                entity.position(),
                vel,
                deflectable,
                blockable,
                false
        ));
    }

    /**
     * Evaluates a single projectile against a player's torso center using closest-approach ray math.
     */
    public static Assessment evaluate(
            ProjectileSnapshot proj,
            Vec3 playerTorsoCenter,
            double attackReach,
            boolean canDeflect,
            boolean canShield
    ) {
        if (proj == null || proj.ownedByPlayer || playerTorsoCenter == null) {
            return new Assessment(-1, Action.NONE, Vec3.ZERO, Vec3.ZERO, Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY);
        }
        double speedSq = proj.velocity.lengthSqr();
        if (speedSq < 0.0025) {
            return new Assessment(proj.entityId, Action.NONE, proj.position, Vec3.ZERO, Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY);
        }

        Vec3 toPlayer = playerTorsoCenter.subtract(proj.position);
        double dist = toPlayer.length();
        double dot = toPlayer.dot(proj.velocity);
        if (dot <= 0.0 && dist > 2.2) {
            // Projectile is moving away from the player
            return new Assessment(proj.entityId, Action.NONE, proj.position, Vec3.ZERO, Double.POSITIVE_INFINITY, dist);
        }

        double tClosest = Math.max(0.0, dot / speedSq);
        if (tClosest > MAX_IMPACT_HORIZON_TICKS) {
            return new Assessment(proj.entityId, Action.NONE, proj.position, Vec3.ZERO, tClosest, dist);
        }

        Vec3 closestPoint = proj.position.add(proj.velocity.scale(tClosest));
        double missDistSq = closestPoint.distanceToSqr(playerTorsoCenter);
        double corridorRadius = proj.deflectable ? HIT_CORRIDOR_RADIUS + 0.85 : HIT_CORRIDOR_RADIUS;
        if (missDistSq > corridorRadius * corridorRadius) {
            return new Assessment(proj.entityId, Action.NONE, proj.position, Vec3.ZERO, tClosest, dist);
        }

        Vec3 sourceDir = proj.position.subtract(playerTorsoCenter);
        if (sourceDir.lengthSqr() > 1e-6) {
            sourceDir = sourceDir.normalize();
        }

        // 1. Deflectable projectiles within punch reach take top priority!
        if (canDeflect && proj.deflectable && dist <= Math.max(3.0, attackReach + 0.8)) {
            return new Assessment(proj.entityId, Action.DEFLECT, proj.position, sourceDir, tClosest, dist);
        }
        // 2. Blockable incoming projectiles -> raise shield facing the projectile
        if (canShield && proj.blockableByShield && tClosest <= 14.0) {
            return new Assessment(proj.entityId, Action.SHIELD, proj.position, sourceDir, tClosest, dist);
        }
        // 3. Otherwise sidestep perpendicular to trajectory
        if (tClosest <= 12.0) {
            return new Assessment(proj.entityId, Action.SIDESTEP, proj.position, sourceDir, tClosest, dist);
        }
        return new Assessment(proj.entityId, Action.NONE, proj.position, sourceDir, tClosest, dist);
    }

    /**
     * Picks the single most urgent projectile threat across all active snapshots.
     * Priority order: {@code DEFLECT} > {@code SHIELD} > {@code SIDESTEP}, breaking ties by earliest impact.
     */
    public static Optional<Assessment> findMostUrgent(
            List<ProjectileSnapshot> snapshots,
            Vec3 playerTorsoCenter,
            double attackReach,
            boolean canDeflect,
            boolean canShield
    ) {
        if (snapshots == null || snapshots.isEmpty()) {
            return Optional.empty();
        }
        Assessment best = null;
        for (ProjectileSnapshot snap : snapshots) {
            Assessment a = evaluate(snap, playerTorsoCenter, attackReach, canDeflect, canShield);
            if (a.action == Action.NONE) {
                continue;
            }
            if (best == null || isMoreUrgent(a, best)) {
                best = a;
            }
        }
        return Optional.ofNullable(best);
    }

    private static boolean isMoreUrgent(Assessment a, Assessment b) {
        int rankA = actionRank(a.action);
        int rankB = actionRank(b.action);
        if (rankA != rankB) {
            return rankA > rankB;
        }
        return a.ticksToImpact < b.ticksToImpact;
    }

    private static int actionRank(Action action) {
        return switch (action) {
            case DEFLECT -> 3;
            case SHIELD -> 2;
            case SIDESTEP -> 1;
            case NONE -> 0;
        };
    }
}
