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

import net.minecraft.world.item.Item;

import java.util.Map;

/**
 * Automated crafting, smelting, and stonecutting process supporting both explicit user commands
 * ({@code #craft}, {@code #smelt} at {@link IBaritoneProcess#DEFAULT_PRIORITY}) and temporary
 * autonomous hooks ({@code autoCraftMissing}, {@code autoCraftTools} at priority {@code -0.6}).
 */
public interface ICraftProcess extends IBaritoneProcess {

    /**
     * Durable tool families supported by autonomous tool replacement ({@code autoCraftTools}).
     */
    enum ToolKind {
        /**
         * Pickaxe tool family (wooden, stone, copper, iron, golden, diamond, netherite).
         */
        PICKAXE,
        /**
         * Shovel tool family (wooden, stone, copper, iron, golden, diamond, netherite).
         */
        SHOVEL,
        /**
         * Axe tool family (wooden, stone, copper, iron, golden, diamond, netherite).
         */
        AXE,
        /**
         * Hoe tool family (wooden, stone, copper, iron, golden, diamond, netherite).
         */
        HOE
    }

    /**
     * Start an explicit primary-mode ({@code -1.0}) crafting/stonecutting/smelting plan to produce
     * {@code count} fresh units of {@code item}.
     *
     * @param item           The desired output item
     * @param count          The positive quantity to produce
     * @param gatherOverride Optional override for {@code craftAutoGather} ({@code null} uses the setting)
     * @return {@code true} if a valid plan was scheduled; {@code false} if planning failed
     */
    boolean craft(Item item, int count, Boolean gatherOverride);

    /**
     * Start an explicit primary-mode ({@code -1.0}) smelting plan for {@code count} units. Accepts
     * either a smeltable input item (e.g. {@code raw_iron}) or a smelting output item (e.g. {@code iron_ingot}).
     *
     * @param itemOrInput    The smeltable input item or smelting output item
     * @param count          The positive quantity to smelt
     * @param gatherOverride Optional override for {@code craftAutoGather} ({@code null} uses the setting)
     * @return {@code true} if a valid smelting plan was scheduled; {@code false} if planning failed
     */
    boolean smelt(Item itemOrInput, int count, Boolean gatherOverride);

    /**
     * Request autonomous temporary-mode ({@code -0.6}) crafting of missing schematic materials for
     * {@link IBuilderProcess} when {@code autoCraftMissing} is enabled.
     *
     * @param missingItems Map of missing {@link Item}s to required counts
     * @return {@code true} if at least one missing item could be planned and scheduled
     */
    boolean requestCraftMissing(Map<Item, Integer> missingItems);

    /**
     * Request autonomous temporary-mode ({@code -0.6}) replacement of a low-durability or missing
     * durable tool when {@code autoCraftTools} is enabled.
     *
     * @param kind The {@link ToolKind} family to check and replace if needed
     * @return {@code true} if a replacement tool plan was scheduled
     */
    boolean requestToolReplacement(ToolKind kind);

    /**
     * Request autonomous temporary-mode ({@code -0.6}) production of {@code count} fresh units of
     * {@code item} without cancelling an active primary worker process (such as {@code #diamondloop}).
     *
     * @param item        The desired output item
     * @param count       The positive quantity to produce
     * @param allowGather Whether raw world gathering is permitted (pass {@code false} for strict {@code #human} mode)
     * @return {@code true} if a valid plan was scheduled; {@code false} if busy or planning failed
     */
    default boolean requestAutonomousCraft(Item item, int count, boolean allowGather) {
        return false;
    }

    /**
     * Request autonomous temporary-mode ({@code -0.6}) smelting of {@code count} units without
     * cancelling an active primary worker process. Accepts either a smeltable input item or output item.
     *
     * @param itemOrInput The smeltable input item or smelting output item
     * @param count       The positive quantity to smelt
     * @param allowGather Whether raw world gathering is permitted (pass {@code false} for strict {@code #human} mode)
     * @return {@code true} if a valid smelting plan was scheduled; {@code false} if busy or planning failed
     */
    default boolean requestAutonomousSmelt(Item itemOrInput, int count, boolean allowGather) {
        return false;
    }

    /**
     * Returns whether this process is currently executing a crafting, smelting, gathering, or
     * workstation-reclamation task.
     *
     * @return {@code true} while an active craft or smelt job is running
     */
    boolean isCrafting();

    /**
     * Returns a concise human-readable summary of the active step, in-flight furnaces, idle status,
     * or most recent planning failure report.
     *
     * @return Non-null status summary text
     */
    String statusSummary();

    /**
     * Safely closes any open workstation screen, reclaims placed portable workstations when enabled,
     * and cancels the active crafting/smelting operation.
     */
    void cancel();
}
