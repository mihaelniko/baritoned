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

/**
 * Tactical classification flags describing special MC {@code 26.3} hostile mob behaviors
 * and enchantment vulnerabilities used by {@link ThreatAssessor}, {@link WeaponSelector},
 * and {@link CombatTactics}.
 */
public enum ThreatTrait {
    /** Explosive mob (Creeper) requiring knockback-kite spacing and blast shielding. */
    EXPLOSIVE,
    /** Ranged attacker (Skeleton variants, Pillager, Blaze, Ghast, Breeze, Witch, Shulker, Guardian). */
    RANGED,
    /** High single-hit melee threat (Vindicator, Piglin Brute, Ravager, Warden, Hoglin). */
    HIGH_BURST_MELEE,
    /** Mob holding an axe that can disable a raised shield (Vindicator, Piglin Brute). */
    AXE_SHIELD_BREAKER,
    /** Flying or hovering mob best engaged with ranged weapons (Ghast, Blaze, Phantom, Vex, EnderDragon, Wither). */
    AERIAL,
    /** Unkillable or overwhelmingly lethal threat best avoided/retreated from in self-defense (Warden, Creaking). */
    UNKILLABLE_AVOID,
    /** Sensitive to Smite (undead mobs). */
    UNDEAD,
    /** Sensitive to Bane of Arthropods (spiders, silverfish, endermites, bees). */
    ARTHROPOD,
    /** Sensitive to Impaling (guardians, drowned/aquatic mobs). */
    AQUATIC,
    /** Immune to or deflects arrows/bolts (Enderman, Breeze) — never waste bow shots on them! */
    PROJECTILE_IMMUNE,
    /** Uses armor/shield-bypassing magic attacks (Witch splash potions, Evoker fangs). */
    MAGIC_UNBLOCKABLE
}
