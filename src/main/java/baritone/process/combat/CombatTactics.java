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
    public static final double RETALIATION_ENGAGE_RADIUS = 22.0;
    /** Creeper kite backoff radius (blocks). */
    public static final double CREEPER_KITE_RADIUS = 7.5;
    /** Minimum distance to nearest threat required before pausing to eat during combat. */
    public static final double SAFE_EAT_DISTANCE = 5.0;
    /** Distance below which an approaching threat interrupts combat eating immediately. */
    public static final double INTERRUPT_EAT_DISTANCE = 3.8;

    private CombatTactics() {
    }

    /**
     * Pure armor + difficulty + DOT scaling for effective retreat HP threshold.
     * On Hard Mode, mob damage is 1.5x (Skeleton arrows 5-7, Iron-Sword Zombie 9-11, Enderman 10.5,
     * Trident Drowned 12, Creeper 64.5) so a flat 7-8 HP threshold is inside single-hit kill range
     * when lightly armored! Scales upward safely without exceeding {@code maxHealth - 3.0f}.
     */
    public static float computeEffectiveRetreatHealth(
            float baseRetreatHealth,
            boolean isHardDifficulty,
            int armorValue,
            boolean hasDotEffect,
            float maxHealth
    ) {
        float bonus = 0.0f;
        if (isHardDifficulty) {
            if (armorValue < 6) {
                bonus += 5.0f;
            } else if (armorValue < 12) {
                bonus += 3.0f;
            } else if (armorValue < 16) {
                bonus += 1.5f;
            }
        } else if (armorValue < 4) {
            bonus += 2.0f;
        }
        if (hasDotEffect) {
            bonus += 2.5f;
        }
        float ceiling = Math.max(baseRetreatHealth, Math.max(4.0f, maxHealth - 3.0f));
        return Math.min(ceiling, baseRetreatHealth + bonus);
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
        return isTargetWithinDefenseBounds(anchor, playerPos, target, defenseRadius, leashRadius, guardMode, false);
    }

    public static boolean isTargetWithinDefenseBounds(
            BlockPos anchor,
            Vec3 playerPos,
            TargetSnapshot target,
            double defenseRadius,
            double leashRadius,
            boolean guardMode,
            boolean retreating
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
            // NEVER blind self-defense to a threat right in our face (<= 5.5m) or an active attacker
            // within 12m (18m while retreating). While actively retreating past leashRadius, ALSO never
            // blind self-defense to exposed/active ranged mobs (<= 22m LOS or aiming/targeting <= 16m),
            // or GoalRunAway runs straight into them and CombatTactics drops Shield for COMBAT_EAT (exact h2 29:59 death!).
            if (target.distance <= 5.5
                    || (target.recentlyDamagedPlayer && target.distance <= (retreating ? 18.0 : 12.0))
                    || (retreating && target.hasTrait(ThreatTrait.RANGED)
                            && ((target.hasLineOfSight && target.distance <= 22.0)
                                    || ((target.aimingRangedAttack || target.activelyTargetingPlayer) && target.distance <= 16.0)))) {
                return true;
            }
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

        boolean exposedToRanged = (projectile != null && projectile.action != ProjectileThreat.Action.NONE)
                || hasExposedRangedThreat(allThreats, 20.0)
                || hasAnyRangedThreatWithin(allThreats, 8.5);

        if (currentlyEating) {
            // Keep eating unless a threat rushes dangerously close, a ranged mob has clear LOS, or hunger/HP is satisfied
            if (nearestThreatDist < INTERRUPT_EAT_DISTANCE || exposedToRanged) {
                // Fall through to fight/retreat/shield immediately
            } else if (needsEatForHeal) {
                return Tactic.COMBAT_EAT;
            }
        }

        if (lowHealth) {
            // Never lower shield and stand still to eat while arrows or a skeleton with clear LOS are aimed at us!
            if (needsEatForHeal && nearestThreatDist >= SAFE_EAT_DISTANCE && !exposedToRanged) {
                return Tactic.COMBAT_EAT;
            }
            // Never charge back into melee at critical HP while threats are still present — keep retreating to cover!
            if (hasThreats) {
                return Tactic.TACTICAL_RETREAT;
            }
            if (needsEatForHeal) {
                return Tactic.COMBAT_EAT;
            }
        }

        // 3b. Active starvation / sprint-cutoff during combat (food <= 6 disables sprinting,
        //     crippling Creeper kiting and retreat on Hard Mode): eat immediately when spacing is safe.
        if (combatAutoEat && hasSafeFood && foodLevel <= 6 && nearestThreatDist >= SAFE_EAT_DISTANCE && !exposedToRanged) {
            return Tactic.COMBAT_EAT;
        }

        // 3c. ANY swelling Creeper within blast danger (powered Creepers have 2x blast radius!) -> kite away!
        if (hasSwellingCreeperWithin(allThreats, CREEPER_KITE_RADIUS)) {
            return Tactic.KITE_CREEPER;
        }

        // 4. Primary target tactics
        if (primaryTarget != null) {
            // Swelling Creeper within blast danger -> kite away immediately!
            double kiteRadius = primaryTarget.creeperPowered ? 13.0 : CREEPER_KITE_RADIUS;
            if (primaryTarget.isSwellingCreeper() && primaryTarget.distance < kiteRadius) {
                return Tactic.KITE_CREEPER;
            }

            // Ranged engagement for aerial threats, distant LOS threats, or unreachable high-ground mobs:
            // NEVER draw a bow against projectile-immune mobs (Enderman, Breeze!) and NEVER stand still
            // drawing a bow while a melee mob is already within 4.8m mauling us!
            double nearestMeleeDist = nearestMeleeDistance(allThreats);
            if (useRanged && hasUsableRanged && primaryTarget.hasLineOfSight
                    && !primaryTarget.hasTrait(ThreatTrait.PROJECTILE_IMMUNE)
                    && nearestMeleeDist > 4.8) {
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

    private static boolean hasExposedRangedThreat(List<TargetSnapshot> threats, double maxRange) {
        if (threats == null || threats.isEmpty()) {
            return false;
        }
        for (TargetSnapshot t : threats) {
            if (t != null && t.hasLineOfSight && t.distance <= maxRange && t.hasTrait(ThreatTrait.RANGED)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasAnyRangedThreatWithin(List<TargetSnapshot> threats, double maxRange) {
        if (threats == null || threats.isEmpty()) {
            return false;
        }
        for (TargetSnapshot t : threats) {
            if (t != null && t.distance <= maxRange && t.hasTrait(ThreatTrait.RANGED)) {
                return true;
            }
        }
        return false;
    }

    /**
     * In self-defense / guard mode, charging head-first into a Creeper with no shield and low armor
     * (&lt; 6 armor points, where a single blast is an instant one-shot) is suicidal. Back away / kite
     * instead of issuing a melee pursuit goal whenever the Creeper is outside immediate knockback reach.
     */
    public static boolean shouldAvoidMeleeCreeper(
            boolean defenseMode,
            TargetSnapshot target,
            boolean hasUsableShield,
            int armorValue,
            double meleeReach
    ) {
        return shouldAvoidMeleeCreeper(defenseMode, target, hasUsableShield, armorValue, meleeReach, false);
    }

    /**
     * Difficulty-aware Creeper melee avoidance: on Hard Mode a point-blank Creeper deals up to 64.5 dmg
     * (28+ HP even through full Iron armor!), so NEVER melee-charge a Creeper without a ready shield!
     */
    public static boolean shouldAvoidMeleeCreeper(
            boolean defenseMode,
            TargetSnapshot target,
            boolean hasUsableShield,
            int armorValue,
            double meleeReach,
            boolean isHardDifficulty
    ) {
        if (!defenseMode || target == null || !target.hasTrait(ThreatTrait.EXPLOSIVE)) {
            return false;
        }
        if (hasUsableShield) {
            return false;
        }
        if (!isHardDifficulty && armorValue >= 6) {
            return false;
        }
        return target.distance > meleeReach + 0.25;
    }

    /**
     * In self-defense / guard mode, charging out onto a narrow cavern/ravine cliff edge (where arrow
     * or melee knockback causes a lethal fall), sprinting straight across an open cave into a ranged
     * Skeleton with &lt; 4 armor and no shield, or wading head-first into an outnumbering multi-mob
     * night pack (e.g. Parched + Spear-Husks) while lightly armored (&lt; 12 armor) is suicidal.
     * Pull back / sprint away instead!
     */
    /**
     * Pure survival guard: in defensive/guard mode, an unarmed player (fist/stick, {@code damage < 4.0})
     * with light/zero armor ({@code armorValue < 6}) MUST retreat rather than trying to punch a 20-HP
     * Hard-Mode Zombie/Husk/Spider to death in 20 hits while dying in 4 hits!
     */
    public static boolean shouldAvoidUnarmedMeleeFight(
            boolean defenseMode,
            boolean hasRealMeleeWeapon,
            int armorValue
    ) {
        return defenseMode && !hasRealMeleeWeapon && armorValue < 6;
    }

    public static boolean shouldAvoidUnsafeMeleeCharge(
            boolean defenseMode,
            TargetSnapshot target,
            boolean hasUsableShield,
            int armorValue,
            double meleeReach,
            boolean exposedCliff
    ) {
        return shouldAvoidUnsafeMeleeCharge(defenseMode, target, null, hasUsableShield, armorValue, meleeReach, exposedCliff);
    }

    public static boolean shouldAvoidUnsafeMeleeCharge(
            boolean defenseMode,
            TargetSnapshot target,
            List<TargetSnapshot> allThreats,
            boolean hasUsableShield,
            int armorValue,
            double meleeReach,
            boolean exposedCliff
    ) {
        return shouldAvoidUnsafeMeleeCharge(
                defenseMode, target, allThreats, hasUsableShield, armorValue, meleeReach, exposedCliff, 20);
    }

    public static boolean shouldAvoidUnsafeMeleeCharge(
            boolean defenseMode,
            TargetSnapshot target,
            List<TargetSnapshot> allThreats,
            boolean hasUsableShield,
            int armorValue,
            double meleeReach,
            boolean exposedCliff,
            int foodLevel
    ) {
        return shouldAvoidUnsafeMeleeCharge(
                defenseMode, target, allThreats, hasUsableShield, armorValue, meleeReach,
                exposedCliff, foodLevel, false);
    }

    /**
     * Difficulty-aware unsafe melee charge guard: in addition to cliff, pack, and high-burst
     * checks, on Hard Mode a completely unarmored and shieldless player ({@code armor == 0 && !shield})
     * MUST NOT charge out of a lit staircase/tunnel into a dark cave via {@code GoalNear} to chase a
     * mob outside immediate melee swing reach ({@code > meleeReach + 0.35}) — pull back cleanly and
     * fight only if the mob actually steps inside swing reach (exact h2 09:38 Spider->Creeper ambush fix!).
     */
    public static boolean shouldAvoidUnsafeMeleeCharge(
            boolean defenseMode,
            TargetSnapshot target,
            List<TargetSnapshot> allThreats,
            boolean hasUsableShield,
            int armorValue,
            double meleeReach,
            boolean exposedCliff,
            int foodLevel,
            boolean isHardDifficulty
    ) {
        if (!defenseMode || target == null) {
            return false;
        }
        // Mounted/Spear/High-Burst mob accompanied by a ranged attacker (e.g. MC 26.3 Camel Husk carrying
        // a 10-dmg Spear Husk + 6.8-dmg Weakness Parched archer!) is lethal even inside melee reach when
        // lightly armored (< 12 armor) — ALWAYS tactically retreat instead of trading blows!
        if (armorValue < 12 && target.hasTrait(ThreatTrait.HIGH_BURST_MELEE) && allThreats != null) {
            for (TargetSnapshot t : allThreats) {
                if (t != null && t.entityId != target.entityId
                        && t.hasTrait(ThreatTrait.RANGED) && t.distance <= 16.0) {
                    return true;
                }
            }
        }
        // On Hard Mode while completely unarmored and shieldless (armor == 0 && !shield), NEVER
        // abandon TACTICAL_RETREAT to charge GoalNear into a Zombie/Spider at 2.3..4.5m inside a
        // dark cave (exact h3 16:43 death: two -4.5 Zombie hits -> low-HP panic into Skeleton cave!).
        // Stay in TACTICAL_RETREAT and only swing defensively inside <= 2.2m to knock back!
        if (isHardDifficulty && armorValue == 0 && !hasUsableShield && target.distance > 2.2) {
            return true;
        }
        if (target.distance <= meleeReach + 0.25) {
            return false;
        }
        if (exposedCliff) {
            return true;
        }
        // Sprint-starved (food <= 6) cave crossfire guard: never slow-walk at 4.3 m/s across an open cave
        // toward a distant Skeleton while flanked by a Zombie/melee mob — pull back into solid tunnel cover!
        if (foodLevel <= 6 && target.hasTrait(ThreatTrait.RANGED)
                && target.distance > meleeReach + 1.5
                && allThreats != null && allThreats.size() >= 2) {
            return true;
        }
        if (target.hasTrait(ThreatTrait.RANGED)
                && !hasUsableShield
                && armorValue < 4
                && target.distance > meleeReach + 1.5) {
            return true;
        }
        // Solo high-burst lethal mob guard (Vindicator 19.5, Brute 19.5, Ravager 18, Enderman 10.5,
        // Trident Drowned 12, Vex 13.5, Sword/Axe Zombie 9-11): never melee-charge unshielded with low armor!
        if (target.hasTrait(ThreatTrait.HIGH_BURST_MELEE)
                && target.distance > meleeReach + 0.5
                && ((!hasUsableShield && armorValue < 12)
                        || (target.hasTrait(ThreatTrait.AXE_SHIELD_BREAKER) && armorValue < 10))) {
            return true;
        }
        // Multi-mob pack guard in DEFEND/GUARD mode when lightly armored (< 12 armor, e.g. 1 Iron Chestplate = 6):
        // never charge head-first into >= 3 close hostiles OR a ranged + high-burst/melee duo!
        if (armorValue < 12 && allThreats != null && allThreats.size() >= 2) {
            int closeThreats = 0;
            boolean hasCloseHighBurst = false;
            boolean hasCloseRanged = target.hasTrait(ThreatTrait.RANGED);
            for (TargetSnapshot t : allThreats) {
                if (t == null || t.distance > 11.0 || (!t.hasLineOfSight && t.distance > 6.0)) {
                    continue;
                }
                closeThreats++;
                if (t.hasTrait(ThreatTrait.HIGH_BURST_MELEE)) {
                    hasCloseHighBurst = true;
                }
                if (t.hasTrait(ThreatTrait.RANGED)) {
                    hasCloseRanged = true;
                }
            }
            if (closeThreats >= 3 || (closeThreats >= 2 && (hasCloseRanged || hasCloseHighBurst))) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasSwellingCreeperWithin(List<TargetSnapshot> threats, double maxDist) {
        if (threats == null) {
            return false;
        }
        for (TargetSnapshot t : threats) {
            double effectiveMax = t.creeperPowered ? Math.max(maxDist, 13.0) : maxDist;
            if (t.isSwellingCreeper() && t.distance < effectiveMax) {
                return true;
            }
        }
        return false;
    }

    private static double nearestMeleeDistance(List<TargetSnapshot> threats) {
        if (threats == null || threats.isEmpty()) {
            return Double.POSITIVE_INFINITY;
        }
        double min = Double.POSITIVE_INFINITY;
        for (TargetSnapshot t : threats) {
            if (t == null || t.hasTrait(ThreatTrait.AERIAL) || t.hasTrait(ThreatTrait.RANGED)) {
                continue;
            }
            if (t.distance < min) {
                min = t.distance;
            }
        }
        return min;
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
