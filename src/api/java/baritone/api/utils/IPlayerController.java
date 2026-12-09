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

package baritone.api.utils;

import baritone.api.BaritoneAPI;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.crafting.display.RecipeDisplayId;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.BlockHitResult;

/**
 * @author Brady
 * @since 12/14/2018
 */
public interface IPlayerController {

    void syncHeldItem();

    boolean hasBrokenBlock();

    boolean onPlayerDamageBlock(BlockPos pos, Direction side);

    void resetBlockRemoving();

    void windowClick(int windowId, int slotId, int mouseButton, ContainerInput type, Player player);

    /**
     * Clicks a server-side menu button in an open container screen (for example, selecting a
     * stonecutter recipe entry in {@code StonecutterMenu}).
     *
     * @param windowId The open container window ID
     * @param buttonId The button index to click
     */
    default void clickMenuButton(int windowId, int buttonId) {
    }

    /**
     * Requests server-side recipe-book auto-placement for an unlocked recipe in the open crafting
     * or furnace container.
     *
     * @param windowId  The open container window ID
     * @param recipeId  The live {@link RecipeDisplayId} from the client recipe book
     * @param shiftDown {@code true} to place as many batches as possible (shift-click semantics)
     */
    default void placeRecipe(int windowId, RecipeDisplayId recipeId, boolean shiftDown) {
    }

    GameType getGameType();

    InteractionResult processRightClickBlock(LocalPlayer player, Level world, InteractionHand hand, BlockHitResult result);

    InteractionResult processRightClick(LocalPlayer player, Level world, InteractionHand hand);

    boolean clickBlock(BlockPos loc, Direction face);

    void setHittingBlock(boolean hittingBlock);

    default double getBlockReachDistance() {
        return this.getGameType().isCreative() ? 5.0F : BaritoneAPI.getSettings().blockReachDistance.value;
    }

    /**
     * Attacks the specified target entity on behalf of {@code player} and swings the main hand.
     *
     * @param player The attacking player
     * @param target The target entity to strike
     */
    default void attackEntity(Player player, Entity target) {
    }

    /**
     * Releases the currently used item (for example, firing a drawn bow or lowering a raised shield).
     *
     * @param player The player currently using an item
     */
    default void releaseUsingItem(Player player) {
    }

    /**
     * Returns the player's entity interaction/melee reach distance in blocks.
     *
     * @return Entity interaction reach distance in blocks
     */
    default double getEntityReachDistance() {
        return 3.0;
    }

    /**
     * Right-clicks / interacts with an entity (for example, boarding a boat/mount or equipping a saddle/harness).
     *
     * @param player The interacting player
     * @param target The target entity
     * @param hand   The interaction hand
     * @return The resulting {@link InteractionResult}
     */
    default InteractionResult interactEntity(Player player, Entity target, InteractionHand hand) {
        return InteractionResult.PASS;
    }
}
