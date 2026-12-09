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

package baritone.api.process;

import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;

import java.util.function.Predicate;

/**
 * Automated MC {@code 26.3} PvE combat and self-defense process supporting both non-disruptive
 * temporary self-defense / area guard ({@link CombatMode#DEFEND} and {@link CombatMode#GUARD} at
 * priority {@code -0.15}, {@code isTemporary() == true}) that preserves any running worker process
 * ({@code #mine}, {@code #build}, {@code #farm}, {@code #explore}, {@code #craft}, {@code #goto})
 * and explicit offensive hunting ({@link CombatMode#HUNT} at {@link IBaritoneProcess#DEFAULT_PRIORITY}).
 */
public interface ICombatProcess extends IBaritoneProcess {

    /**
     * Operating mode of {@link ICombatProcess}.
     */
    enum CombatMode {
        /**
         * Combat process is inactive (self-defense disabled and no active guard or hunt).
         */
        OFF,
        /**
         * Non-disruptive temporary PvE self-defense alongside larger running goals.
         */
        DEFEND,
        /**
         * Tethered temporary area sentry around a fixed anchor block and radius.
         */
        GUARD,
        /**
         * Explicit primary-worker hunting mode actively pursuing matching entities.
         */
        HUNT
    }

    /**
     * Enables or disables non-disruptive PvE self-defense ({@link CombatMode#DEFEND}) without
     * cancelling any active primary worker process.
     *
     * @param enabled {@code true} to enable background self-defense, {@code false} to disable it
     */
    void setDefenseEnabled(boolean enabled);

    /**
     * Returns whether non-disruptive PvE self-defense or area guard is currently enabled.
     *
     * @return {@code true} if self-defense ({@code autoCombat}) or guard mode is active
     */
    boolean isSelfDefenseActive();

    /**
     * Starts tethered temporary area guard mode around {@code anchor} within {@code radius} blocks.
     *
     * @param anchor The anchor block position to defend around
     * @param radius The positive guard radius in blocks
     */
    void guard(BlockPos anchor, double radius);

    /**
     * Starts explicit primary-worker hunting ({@link CombatMode#HUNT}) targeting entities matching
     * {@code filter}.
     *
     * @param filter Predicate selecting entities to hunt
     */
    void hunt(Predicate<Entity> filter);

    /**
     * Starts explicit primary-worker hunting ({@link CombatMode#HUNT}) targeting all hostile PvE mobs.
     */
    void huntHostiles();

    /**
     * Returns the current {@link CombatMode}.
     *
     * @return The active combat mode
     */
    CombatMode getMode();

    /**
     * Returns whether the combat process is currently actively engaged with a threat, projectile,
     * tactical retreat, or combat healing right now.
     *
     * @return {@code true} while actively fighting, shielding, deflecting, retreating, or healing
     */
    boolean isEngaged();

    /**
     * Returns a concise human-readable summary of the current combat mode, tactic, and target state.
     *
     * @return Non-null status summary text
     */
    String statusSummary();

    /**
     * Disengages any active combat action, releases held keys cleanly, and stops active guard or hunt mode.
     */
    void cancel();
}
