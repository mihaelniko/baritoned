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

import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;

import java.util.List;

/**
 * Pure, headless-testable tactical decision engine and leash/anchor boundary solver for
 * {@link baritone.process.CombatProcess}.
 */
public final class CombatTactics {

    public enum Tactic {
        IDLE,
        DEFLECT_PROJECTILE,
        TACTICAL_RETREAT,
        COMBAT_EAT,
        KITE_CREEPER,
        ENGAGE_RANGED,
        ENGAGE_MELEE,
        COLLECT_LOOT
    }

    /** Retaliation radius (blocks) for mobs that directly damaged the player in self-defense mode. */
    public static final double RETALIATION_ENGAGE_RADIUS = 20.0;
    /** Creeper kite backoff radius (blocks). */
    public static final double CREEPER_KITE_RADIUS = 7.5;
    /** Minimum distance to nearest threat required before pausing to eat during combat. */
    public static final double SAFE_EAT_DISTANCE = 5.0;
    /** Distance below which an approaching threat interrupts combat eating immediately. */
    public static final double INTERRUPT_EAT_DISTANCE = 3.8;

    private CombatTactics() {
    }

    /**
     * Checks whether a candidate target is eligible for engagement in tethered self-defense or
     * guard mode without dragging the player away from their active worker goal.
     */
    public static boolean isTargetWithinDefenseBounds(
            BlockPos anchor,
            Vec3 playerPos,
            TargetSnapshot target,
            double defenseRadius,
            double leashRadius,
            boolean guardMode
    ) {
        if (playerPos == null || target == null) {
            return false;
        }
        if (guardMode && anchor != null) {
            double targetDistFromAnchor = target.position.distanceTo(Vec3.atCenterOf(anchor));
            return targetDistFromAnchor <= defenseRadius;
        }

        double engageRange = target.recentlyDamagedPlayer
                ? Math.max(defenseRadius, RETALIATION_ENGAGE_RADIUS)
                : defenseRadius;
        if (target.distance > engageRange) {
            return false;
        }
        if (anchor != null && leashRadius > 0.0) {
            Vec3 anchorCenter = Vec3.atCenterOf(anchor);
            double playerDistFromAnchor = playerPos.distanceTo(anchorCenter);
            double targetDistFromAnchor = target.position.distanceTo(anchorCenter);
            // If we're already at/past leash and the mob is even farther from anchor, disengage!
            if (playerDistFromAnchor >= leashRadius && targetDistFromAnchor > leashRadius) {
                return false;
            }
            // Do not start chasing targets sitting well beyond the leash ring (unless within immediate melee/retaliation reach)
            if (targetDistFromAnchor > leashRadius + 3.0 && target.distance > 4.0) {
                return false;
            }
        }
        return true;
    }

    /**
     * Clamps a pursuit destination {@link BlockPos} so self-defense never paths beyond
     * {@code leashRadius} blocks of {@code anchor}.
     */
    public static BlockPos clampDestinationToLeash(BlockPos anchor, BlockPos destination, double leashRadius) {
        if (anchor == null || destination == null || leashRadius <= 0.0) {
            return destination;
        }
        double dx = destination.getX() - anchor.getX();
        double dy = destination.getY() - anchor.getY();
        double dz = destination.getZ() - anchor.getZ();
        double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (dist <= leashRadius || dist < 1e-4) {
            return destination;
        }
        double scale = leashRadius / dist;
        return new BlockPos(
                anchor.getX() + (int) Math.round(dx * scale),
                anchor.getY() + (int) Math.round(dy * scale),
                anchor.getZ() + (int) Math.round(dz * scale)
        );
    }

    /**
     * Pure tactical state selector combining projectile threats, unkillable threat avoidance,
     * retreat hysteresis, combat healing, Creeper kiting, ranged vs melee engagement, and loot pickup.
     */
    public static Tactic chooseTactic(
            ProjectileThreat.Assessment projectile,
            TargetSnapshot primaryTarget,
            List<TargetSnapshot> allThreats,
            float playerHealth,
            float maxHealth,
            int foodLevel,
            float retreatHealthThreshold,
            boolean currentlyRetreating,
            boolean currentlyEating,
            boolean combatAutoEat,
            boolean hasSafeFood,
            boolean useRanged,
            boolean hasUsableRanged,
            double meleeReach,
            boolean defenseMode,
            boolean hasCollectableLoot
    ) {
        // 1. Deflecting an incoming Ghast fireball or Breeze wind charge is an immediate 1-tick reflex
        if (projectile != null && projectile.action == ProjectileThreat.Action.DEFLECT) {
            return Tactic.DEFLECT_PROJECTILE;
        }

        // 2. Unkillable threats (Warden, Creaking) in self-defense -> retreat immediately!
        if (defenseMode && ThreatAssessor.hasUnkillableThreatWithin(allThreats, 16.0)) {
            return Tactic.TACTICAL_RETREAT;
        }

        double nearestThreatDist = nearestDistance(allThreats);
        boolean hasThreats = allThreats != null && !allThreats.isEmpty();

        // 3. Health-based tactical retreat with hysteresis
        float exitRetreatHp = Math.min(maxHealth - 2.0f, retreatHealthThreshold + 4.0f);
        boolean lowHealth = currentlyRetreating
                ? (playerHealth < exitRetreatHp && (hasThreats || foodLevel < 18))
                : (playerHealth <= retreatHealthThreshold && hasThreats);

        boolean needsEatForHeal = combatAutoEat && hasSafeFood && foodLevel < 20
                && (lowHealth || (playerHealth < maxHealth - 4.0f && foodLevel < 18) || foodLevel <= 10);

        if (currentlyEating) {
            // Keep eating unless a threat rushes dangerously close or hunger/HP is satisfied
            if (nearestThreatDist < INTERRUPT_EAT_DISTANCE) {
                // Fall through to fight/retreat immediately
            } else if (needsEatForHeal && foodLevel < 18) {
                return Tactic.COMBAT_EAT;
            }
        }

        if (lowHealth) {
            // If we've created safe spacing and can eat to recover, pause and eat!
            if (needsEatForHeal && nearestThreatDist >= SAFE_EAT_DISTANCE) {
                return Tactic.COMBAT_EAT;
            }
            if (hasThreats && nearestThreatDist < 14.0) {
                return Tactic.TACTICAL_RETREAT;
            }
            if (needsEatForHeal) {
                return Tactic.COMBAT_EAT;
            }
        }

        // 3b. Active starvation during combat (food <= 4 disables sprinting and deals damage):
        //     eat immediately whenever threat spacing is safe.
        if (combatAutoEat && hasSafeFood && foodLevel <= 4 && nearestThreatDist >= SAFE_EAT_DISTANCE) {
            return Tactic.COMBAT_EAT;
        }

        // 4. Primary target tactics
        if (primaryTarget != null) {
            // Swelling Creeper within blast danger -> kite away immediately!
            if (primaryTarget.isSwellingCreeper() && primaryTarget.distance < CREEPER_KITE_RADIUS) {
                return Tactic.KITE_CREEPER;
            }

            // Ranged engagement for aerial threats, distant LOS threats, or unreachable high-ground mobs
            if (useRanged && hasUsableRanged && primaryTarget.hasLineOfSight) {
                if (primaryTarget.hasTrait(ThreatTrait.AERIAL) && primaryTarget.distance > meleeReach + 0.5) {
                    return Tactic.ENGAGE_RANGED;
                }
                if (primaryTarget.distance >= 7.5) {
                    return Tactic.ENGAGE_RANGED;
                }
                if (primaryTarget.hasTrait(ThreatTrait.EXPLOSIVE) && primaryTarget.distance >= 5.0) {
                    return Tactic.ENGAGE_RANGED;
                }
            }

            return Tactic.ENGAGE_MELEE;
        }

        // 5. Projectile-only defense (e.g., sniper arrow from outside engage radius)
        if (projectile != null && projectile.action != ProjectileThreat.Action.NONE) {
            return Tactic.TACTICAL_RETREAT;
        }

        // 6. Post-fight safe lull eating before handing control back if injured/hungry
        if (needsEatForHeal && !hasThreats && (playerHealth <= retreatHealthThreshold + 2.0f || foodLevel <= 10)) {
            return Tactic.COMBAT_EAT;
        }

        // 7. Quick loot pickup after kills
        if (hasCollectableLoot) {
            return Tactic.COLLECT_LOOT;
        }

        return Tactic.IDLE;
    }

    private static double nearestDistance(List<TargetSnapshot> threats) {
        if (threats == null || threats.isEmpty()) {
            return Double.POSITIVE_INFINITY;
        }
        double min = Double.POSITIVE_INFINITY;
        for (TargetSnapshot t : threats) {
            if (t.distance < min) {
                min = t.distance;
            }
        }
        return min;
    }
}
