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

/**
 * Self-sustained, {@code #human}-mode-compatible continuous diamond mining loop process
 * ({@code #diamondloop}).
 * <p>
 * Progresses autonomously from completely empty hands through wood, stone, food, torches, iron
 * tools/armor/shield, safe staircase descent, and continuous human-vision (zero-x-ray) deep
 * diamond branch mining — automatically recrafting tools/gear, smelting ores/charcoal/food,
 * managing inventory junk, avoiding lava/Deep Dark/hostiles, and resupplying on the surface
 * whenever wood or food reserves run low.
 */
public interface IDiamondLoopProcess extends IBaritoneProcess {

    /**
     * High-level lifecycle phases of the continuous self-sustained diamond loop.
     */
    enum Phase {
        /** Process is not running. */
        IDLE,
        /** Discarding excess low-value mining clutter to keep inventory space free. */
        DISCARD_JUNK,
        /** Gathering surface logs via human-vision tree spotting. */
        GATHER_WOOD,
        /** Gathering exposed or shallow cobblestone / cobbled deepslate. */
        GATHER_STONE,
        /** Hunting visible surface passive animals or harvesting surface crops for food. */
        GATHER_FOOD,
        /** Waiting on autonomous {@link ICraftProcess} to craft or smelt required items. */
        CRAFT_OR_SMELT,
        /** Descending safely to iron elevation and mining visible iron/coal veins. */
        MINE_IRON,
        /** Safely descending via staircase/corridors toward target diamond Y-level. */
        DESCEND_TO_DIAMOND,
        /** Continuously branch-mining and extracting visibly exposed diamond/iron/coal veins. */
        MINE_DIAMONDS,
        /** Ascending safely back to the surface when wood or food reserves run low. */
        RETURN_TO_SURFACE
    }

    /**
     * Starts the continuous diamond mining loop using the configured {@code diamondLoopHumanPreset}
     * (preserving the active {@code #human} configuration if human mode is already enabled).
     */
    void start();

    /**
     * Starts the continuous diamond mining loop and applies the specified {@code #human} preset
     * ({@code "stealth"}, {@code "casual"}, or {@code "cautious"}) when non-null.
     *
     * @param humanPreset Optional human-mode preset name, or {@code null} to use default/current
     */
    void start(String humanPreset);

    /**
     * Cleanly stops the continuous diamond mining loop and resets transient state.
     */
    void cancel();

    /**
     * Returns the current high-level {@link Phase} of the loop.
     *
     * @return Current phase (or {@link Phase#IDLE} when inactive)
     */
    Phase getPhase();

    /**
     * Returns net diamonds collected since the loop was started.
     *
     * @return Non-negative net diamond gain in the current session
     */
    int getDiamondsCollected();

    /**
     * Returns total game ticks elapsed since the loop was started.
     *
     * @return Elapsed ticks while active
     */
    long getRuntimeTicks();

    /**
     * Returns a concise human-readable status summary including phase, gear, supplies, and diamonds.
     *
     * @return Non-null status summary string
     */
    String statusSummary();
}
