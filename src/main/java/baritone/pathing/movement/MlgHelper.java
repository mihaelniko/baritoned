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

package baritone.pathing.movement;

import baritone.Baritone;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.SimpleWaterloggedBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;

import java.util.Collection;

/**
 * Multi-MLG selection, landing validation, and hotbar/offhand item discovery helpers.
 * Matches items by {@link Item} identity rather than full component equality so renamed buckets and items work.
 */
public final class MlgHelper {

    public record MlgSlot(MlgStrategy strategy, int hotbarSlot, InteractionHand hand) {}

    private static final MlgStrategy[] STRATEGIES = MlgStrategy.values();

    private MlgHelper() {
    }

    /**
     * Finds the highest-priority MLG strategy available in a live player's hotbar or offhand.
     */
    public static MlgStrategy findBestStrategy(
            LocalPlayer player,
            boolean allowWaterBucket,
            boolean allowMultiMlg,
            boolean waterEvaporates
    ) {
        if (player == null) {
            return null;
        }
        for (MlgStrategy strategy : STRATEGIES) {
            if (!isStrategyEnabled(strategy, allowWaterBucket, allowMultiMlg, waterEvaporates)) {
                continue;
            }
            if (findSlot(player, strategy) != null) {
                return strategy;
            }
        }
        return null;
    }

    /**
     * Pure item-collection variant for headless unit tests and planning simulations.
     */
    public static MlgStrategy findBestStrategyForItems(
            Collection<Item> availableItems,
            boolean allowWaterBucket,
            boolean allowMultiMlg,
            boolean waterEvaporates
    ) {
        if (availableItems == null || availableItems.isEmpty()) {
            return null;
        }
        for (MlgStrategy strategy : STRATEGIES) {
            if (!isStrategyEnabled(strategy, allowWaterBucket, allowMultiMlg, waterEvaporates)) {
                continue;
            }
            if (availableItems.contains(strategy.item)) {
                return strategy;
            }
        }
        return null;
    }

    public static boolean isStrategyEnabled(
            MlgStrategy strategy,
            boolean allowWaterBucket,
            boolean allowMultiMlg,
            boolean waterEvaporates
    ) {
        if (strategy == null) {
            return false;
        }
        if (strategy == MlgStrategy.WATER_BUCKET) {
            return allowWaterBucket && !waterEvaporates;
        }
        if (strategy == MlgStrategy.WIND_CHARGE) {
            return allowMultiMlg && Baritone.settings().allowWindChargeMlg.value;
        }
        return allowMultiMlg && (strategy.worksWhenWaterEvaporates || !waterEvaporates);
    }

    /**
     * Validates whether {@code strategy} can safely save a fall of {@code unprotectedFallHeight} blocks
     * (measured from start Y down to {@code ontoBlock} Y, matching {@code MovementDescend.dynamicFallCost})
     * onto {@code ontoBlock}.
     */
    public static boolean canUseOnLanding(
            MlgStrategy strategy,
            BlockState ontoBlock,
            int unprotectedFallHeight,
            int maxFallHeightBucket,
            int maxFallHeightHayBale
    ) {
        if (strategy == null || ontoBlock == null) {
            return false;
        }
        int maxAllowed = strategy.partialDamageReduction
                ? Math.min(maxFallHeightBucket, maxFallHeightHayBale)
                : maxFallHeightBucket;
        if (unprotectedFallHeight > maxAllowed + 1) {
            return false;
        }
        if (strategy.forbidsWaterloggableLanding
                && (ontoBlock.hasProperty(BlockStateProperties.WATERLOGGED)
                || ontoBlock.getBlock() instanceof SimpleWaterloggedBlock)) {
            return false;
        }
        if (strategy.requiresSturdyTop
                && !ontoBlock.isFaceSturdy(EmptyBlockGetter.INSTANCE, BlockPos.ZERO, Direction.UP)) {
            return false;
        }
        return true;
    }

    /**
     * Finds the best usable MLG slot for a specific landing block and fall height at execution time.
     */
    public static MlgSlot findBestAvailableSlot(
            LocalPlayer player,
            BlockState ontoBlock,
            int unprotectedFallHeight,
            int maxFallHeightBucket,
            int maxFallHeightHayBale,
            boolean allowWaterBucket,
            boolean allowMultiMlg,
            boolean waterEvaporates
    ) {
        if (player == null) {
            return null;
        }
        for (MlgStrategy strategy : STRATEGIES) {
            if (!isStrategyEnabled(strategy, allowWaterBucket, allowMultiMlg, waterEvaporates)) {
                continue;
            }
            if (!canUseOnLanding(strategy, ontoBlock, unprotectedFallHeight, maxFallHeightBucket, maxFallHeightHayBale)) {
                continue;
            }
            MlgSlot slot = findSlot(player, strategy);
            if (slot != null) {
                return slot;
            }
        }
        return null;
    }

    /**
     * Locates an item matching {@code strategy.item} on the hotbar (0..8) or in the offhand.
     */
    public static MlgSlot findSlot(LocalPlayer player, MlgStrategy strategy) {
        if (player == null || strategy == null) {
            return null;
        }
        Inventory inv = player.getInventory();
        for (int i = 0; i < 9; i++) {
            if (inv.getItem(i).is(strategy.item)) {
                return new MlgSlot(strategy, i, InteractionHand.MAIN_HAND);
            }
        }
        if (player.getOffhandItem().is(strategy.item)) {
            return new MlgSlot(strategy, -1, InteractionHand.OFF_HAND);
        }
        return null;
    }

    /**
     * Finds an empty bucket on the hotbar (0..8) or offhand, matching by item identity (supports renamed buckets).
     * Returns hotbar slot {@code 0..8}, {@code -2} for offhand, or {@code -1} if absent.
     */
    public static int findEmptyBucketSlot(LocalPlayer player) {
        if (player == null) {
            return -1;
        }
        Inventory inv = player.getInventory();
        for (int i = 0; i < 9; i++) {
            if (inv.getItem(i).is(Items.BUCKET)) {
                return i;
            }
        }
        if (player.getOffhandItem().is(Items.BUCKET)) {
            return -2;
        }
        return -1;
    }

    /**
     * Returns true if {@code stack} is any supported MLG fall-save item (used to protect hotbar slots from eviction).
     */
    public static boolean isMlgItem(ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return false;
        }
        Item item = stack.getItem();
        for (MlgStrategy strategy : STRATEGIES) {
            if (item == strategy.item) {
                return true;
            }
        }
        return false;
    }
}
