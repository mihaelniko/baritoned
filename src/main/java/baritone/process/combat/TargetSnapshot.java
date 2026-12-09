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

import net.minecraft.world.phys.Vec3;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;

/**
 * Immutable, headless-testable tactical snapshot of a candidate combat target.
 */
public final class TargetSnapshot {

    public final int entityId;
    public final Vec3 position;
    public final Vec3 aimPoint;
    public final Vec3 velocity;
    public final double distance;
    public final double bbHeight;
    public final float health;
    public final float maxHealth;
    public final boolean hasLineOfSight;
    public final float creeperSwell;
    public final boolean creeperSwelling;
    public final boolean creeperPowered;
    public final boolean activelyTargetingPlayer;
    public final boolean recentlyDamagedPlayer;
    public final boolean aimingRangedAttack;
    public final Set<ThreatTrait> traits;

    public TargetSnapshot(
            int entityId,
            Vec3 position,
            Vec3 aimPoint,
            Vec3 velocity,
            double distance,
            double bbHeight,
            float health,
            float maxHealth,
            boolean hasLineOfSight,
            float creeperSwell,
            boolean creeperSwelling,
            boolean creeperPowered,
            boolean activelyTargetingPlayer,
            boolean recentlyDamagedPlayer,
            boolean aimingRangedAttack,
            Set<ThreatTrait> traits
    ) {
        this.entityId = entityId;
        this.position = position;
        this.aimPoint = aimPoint;
        this.velocity = velocity;
        this.distance = distance;
        this.bbHeight = bbHeight;
        this.health = health;
        this.maxHealth = Math.max(1.0f, maxHealth);
        this.hasLineOfSight = hasLineOfSight;
        this.creeperSwell = Math.max(0.0f, creeperSwell);
        this.creeperSwelling = creeperSwelling;
        this.creeperPowered = creeperPowered;
        this.activelyTargetingPlayer = activelyTargetingPlayer;
        this.recentlyDamagedPlayer = recentlyDamagedPlayer;
        this.aimingRangedAttack = aimingRangedAttack;
        this.traits = (traits == null || traits.isEmpty())
                ? Collections.emptySet()
                : Collections.unmodifiableSet(EnumSet.copyOf(traits));
    }

    public boolean hasTrait(ThreatTrait trait) {
        return traits.contains(trait);
    }

    public boolean isSwellingCreeper() {
        return hasTrait(ThreatTrait.EXPLOSIVE) && (creeperSwelling || creeperSwell > 0.15f);
    }
}
