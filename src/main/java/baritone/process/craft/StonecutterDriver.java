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

package baritone.process.craft;

import baritone.api.utils.IPlayerContext;
import baritone.api.utils.IPlayerController;
import baritone.process.supply.SupplyPlanner;
import net.minecraft.util.context.ContextMap;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.StonecutterMenu;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.SelectableRecipe;
import net.minecraft.world.item.crafting.StonecutterRecipe;
import net.minecraft.world.item.crafting.display.SlotDisplayContext;

import java.util.List;
import java.util.Objects;

/**
 * Deterministic slot & button driver for {@link StonecutterMenu}
 * ({@code INPUT_SLOT = 0}, {@code RESULT_SLOT = 1}, player inv {@code 2..28}, hotbar {@code 29..37}).
 */
public final class StonecutterDriver {

    public static final int INPUT_SLOT = StonecutterMenu.INPUT_SLOT;
    public static final int RESULT_SLOT = StonecutterMenu.RESULT_SLOT;
    public static final int PLAYER_INV_START = 2;
    public static final int PLAYER_INV_END = 38;
    public static final int RESULT_WAIT_TICKS = 5;

    public enum Status {
        IN_PROGRESS,
        DONE,
        FAILED
    }

    private enum Phase {
        CLEAR_INPUT,
        INSERT_INPUT,
        SELECT_RECIPE,
        WAIT_RESULT,
        EXTRACT_RESULT,
        WAIT_EXTRACT_SYNC,
        RETURN_LEFTOVER
    }

    private RecipeEntry activeRecipe;
    private int remainingBatches;
    private int targetTotalOutputs;
    private int initialOutputCount;
    private boolean initializedOutputCount;
    private int targetInsertCount;
    private int clickCooldown;
    private int phaseTicks;
    private int outputBeforeExtract;
    private int failedSelectRetries;
    private Phase phase = Phase.CLEAR_INPUT;

    public void start(RecipeEntry recipe, int batches) {
        this.activeRecipe = Objects.requireNonNull(recipe, "recipe");
        this.remainingBatches = Math.max(1, batches);
        this.targetTotalOutputs = this.remainingBatches * Math.max(1, recipe.outputCount());
        this.initialOutputCount = 0;
        this.initializedOutputCount = false;
        this.targetInsertCount = 0;
        this.clickCooldown = 0;
        this.phaseTicks = 0;
        this.outputBeforeExtract = 0;
        this.failedSelectRetries = 0;
        this.phase = Phase.CLEAR_INPUT;
    }

    public void reset() {
        this.activeRecipe = null;
        this.remainingBatches = 0;
        this.targetTotalOutputs = 0;
        this.initialOutputCount = 0;
        this.initializedOutputCount = false;
    }

    // -------------------------------------------------------------------------
    // Pure, headless-testable recipe index matching & safe batch sizing
    // -------------------------------------------------------------------------

    /**
     * Scans MC {@code 26.3}'s {@link SelectableRecipe.SingleInputSet} visible stonecutter recipes
     * to find the menu button index whose display output matches {@code desiredOutput}.
     */
    public static int findRecipeButtonIndex(
            SelectableRecipe.SingleInputSet<StonecutterRecipe> visibleRecipes,
            ContextMap context,
            Item desiredOutput
    ) {
        if (visibleRecipes == null || visibleRecipes.isEmpty() || context == null || desiredOutput == null) {
            return -1;
        }
        List<SelectableRecipe.SingleInputEntry<StonecutterRecipe>> entries = visibleRecipes.entries();
        for (int i = 0; i < entries.size(); i++) {
            ItemStack out = entries.get(i).recipe().optionDisplay().resolveForFirstStack(context);
            if (!out.isEmpty() && out.is(desiredOutput)) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Pure list-based overload matching resolved display outputs against {@code desiredOutput}.
     */
    public static int findRecipeButtonIndex(List<ItemStack> resolvedOutputs, Item desiredOutput) {
        if (resolvedOutputs == null || desiredOutput == null) {
            return -1;
        }
        for (int i = 0; i < resolvedOutputs.size(); i++) {
            ItemStack out = resolvedOutputs.get(i);
            if (out != null && !out.isEmpty() && out.is(desiredOutput)) {
                return i;
            }
        }
        return -1;
    }

    public static int computeSafeInputCount(RecipeEntry recipe, int remainingBatches, List<ItemStack> playerInventory) {
        if (recipe == null || remainingBatches <= 0 || playerInventory == null || recipe.gridSlots().isEmpty()) {
            return 0;
        }
        IngredientSpec inputSpec = recipe.gridSlots().get(0);
        if (inputSpec == null || inputSpec.isEmpty()) {
            return 0;
        }
        int outMaxStack = Math.max(1, new ItemStack(recipe.output()).getMaxStackSize());
        int outPerInput = Math.max(1, recipe.outputCount());
        int freeSlots = SupplyPlanner.countFreeSlots(playerInventory);
        int partialRoom = 0;
        int limit = Math.min(36, playerInventory.size());
        for (int i = 0; i < limit; i++) {
            ItemStack s = playerInventory.get(i);
            if (s != null && !s.isEmpty() && s.is(recipe.output()) && s.getCount() < outMaxStack) {
                partialRoom += outMaxStack - s.getCount();
            }
        }
        int totalRoom = freeSlots * outMaxStack + partialRoom;
        if (totalRoom < outPerInput) {
            return 0;
        }
        int maxInputsBySpace = Math.max(1, totalRoom / outPerInput);

        int availableInputs = 0;
        int maxInStack = 64;
        for (int i = 0; i < limit; i++) {
            ItemStack s = playerInventory.get(i);
            if (s != null && !s.isEmpty() && inputSpec.accepts(s.getItem())) {
                availableInputs += s.getCount();
                maxInStack = Math.min(maxInStack, s.getMaxStackSize());
            }
        }
        return Math.min(remainingBatches, Math.min(availableInputs, Math.min(maxInStack, maxInputsBySpace)));
    }

    // -------------------------------------------------------------------------
    // Per-tick interactive execution
    // -------------------------------------------------------------------------

    public Status tick(
            IPlayerContext ctx,
            IPlayerController controller,
            StonecutterMenu menu,
            int clickDelayTicks
    ) {
        if (activeRecipe == null || activeRecipe.gridSlots().isEmpty()
                || ctx == null || ctx.player() == null || ctx.world() == null
                || controller == null || menu == null) {
            return Status.FAILED;
        }

        if (!initializedOutputCount) {
            initialOutputCount = countItemInPlayerInv(ctx, activeRecipe.output());
            initializedOutputCount = true;
        }
        int totalProduced = Math.max(0, countItemInPlayerInv(ctx, activeRecipe.output()) - initialOutputCount);
        if (totalProduced >= targetTotalOutputs && phase != Phase.RETURN_LEFTOVER) {
            remainingBatches = 0;
            phase = Phase.RETURN_LEFTOVER;
            phaseTicks = 0;
        }

        int delay = Math.max(1, clickDelayTicks);
        if (clickCooldown > 0) {
            clickCooldown--;
            return Status.IN_PROGRESS;
        }
        phaseTicks++;

        IngredientSpec inputSpec = activeRecipe.gridSlots().get(0);

        switch (phase) {
            case CLEAR_INPUT:
                return tickClearInput(ctx, controller, menu, inputSpec, delay);
            case INSERT_INPUT:
                return tickInsertInput(ctx, controller, menu, inputSpec, delay);
            case SELECT_RECIPE:
                return tickSelectRecipe(ctx, controller, menu, delay);
            case WAIT_RESULT:
                return tickWaitResult(ctx, menu);
            case EXTRACT_RESULT:
                return tickExtractResult(ctx, controller, menu, delay);
            case WAIT_EXTRACT_SYNC:
                return tickWaitExtractSync(ctx, menu);
            case RETURN_LEFTOVER:
                return tickReturnLeftover(ctx, controller, menu, delay);
            default:
                return Status.FAILED;
        }
    }

    private Status tickClearInput(
            IPlayerContext ctx,
            IPlayerController controller,
            StonecutterMenu menu,
            IngredientSpec inputSpec,
            int delay
    ) {
        if (phaseTicks > 40) {
            return Status.FAILED;
        }
        if (!menu.getCarried().isEmpty()) {
            int returnSlot = findReturnSlotForStack(menu, menu.getCarried());
            if (returnSlot < 0) {
                return Status.FAILED;
            }
            controller.windowClick(menu.containerId, returnSlot, 0, ContainerInput.PICKUP, ctx.player());
            clickCooldown = delay;
            return Status.IN_PROGRESS;
        }
        ItemStack inSlot = menu.getSlot(INPUT_SLOT).getItem();
        if (!inSlot.isEmpty() && !inputSpec.accepts(inSlot.getItem())) {
            controller.windowClick(menu.containerId, INPUT_SLOT, 0, ContainerInput.QUICK_MOVE, ctx.player());
            clickCooldown = delay;
            return Status.IN_PROGRESS;
        }
        if (remainingBatches <= 0) {
            phase = Phase.RETURN_LEFTOVER;
            phaseTicks = 0;
            return Status.IN_PROGRESS;
        }
        int alreadyIn = inSlot.isEmpty() ? 0 : inSlot.getCount();
        int safeMore = computeSafeInputCount(activeRecipe, Math.max(0, remainingBatches - alreadyIn),
                ctx.player().getInventory().getNonEquipmentItems());
        targetInsertCount = Math.min(remainingBatches, Math.min(64, alreadyIn + safeMore));
        if (targetInsertCount <= 0) {
            return Status.FAILED;
        }
        phase = alreadyIn >= targetInsertCount ? Phase.SELECT_RECIPE : Phase.INSERT_INPUT;
        phaseTicks = 0;
        return Status.IN_PROGRESS;
    }

    private Status tickInsertInput(
            IPlayerContext ctx,
            IPlayerController controller,
            StonecutterMenu menu,
            IngredientSpec inputSpec,
            int delay
    ) {
        ItemStack inSlot = menu.getSlot(INPUT_SLOT).getItem();
        int currentCount = inSlot.isEmpty() ? 0 : inSlot.getCount();
        int need = targetInsertCount - currentCount;

        ItemStack carried = menu.getCarried();
        if (!carried.isEmpty()) {
            if (need > 0 && inputSpec.accepts(carried.getItem())
                    && (inSlot.isEmpty() || inSlot.is(carried.getItem()))) {
                if (carried.getCount() <= need) {
                    controller.windowClick(menu.containerId, INPUT_SLOT, 0, ContainerInput.PICKUP, ctx.player());
                } else {
                    controller.windowClick(menu.containerId, INPUT_SLOT, 1, ContainerInput.PICKUP, ctx.player());
                }
                clickCooldown = delay;
                return Status.IN_PROGRESS;
            }
            int returnSlot = findReturnSlotForStack(menu, carried);
            if (returnSlot < 0) {
                return Status.FAILED;
            }
            controller.windowClick(menu.containerId, returnSlot, 0, ContainerInput.PICKUP, ctx.player());
            clickCooldown = delay;
            return Status.IN_PROGRESS;
        }
        if (phaseTicks > 80) {
            return Status.FAILED;
        }

        if (need <= 0) {
            phase = Phase.SELECT_RECIPE;
            phaseTicks = 0;
            return Status.IN_PROGRESS;
        }

        int invSlot = findMatchingInputSlot(menu, inputSpec, inSlot.isEmpty() ? null : inSlot.getItem());
        if (invSlot < 0) {
            if (currentCount > 0) {
                phase = Phase.SELECT_RECIPE;
                phaseTicks = 0;
                return Status.IN_PROGRESS;
            }
            return Status.FAILED;
        }
        controller.windowClick(menu.containerId, invSlot, 0, ContainerInput.PICKUP, ctx.player());
        clickCooldown = delay;
        return Status.IN_PROGRESS;
    }

    private Status tickSelectRecipe(
            IPlayerContext ctx,
            IPlayerController controller,
            StonecutterMenu menu,
            int delay
    ) {
        if (!menu.hasInputItem()) {
            phase = Phase.CLEAR_INPUT;
            phaseTicks = 0;
            return Status.IN_PROGRESS;
        }
        ContextMap context = SlotDisplayContext.fromLevel(ctx.world());
        int buttonIndex = findRecipeButtonIndex(menu.getVisibleRecipes(), context, activeRecipe.output());
        if (buttonIndex < 0) {
            if (phaseTicks < 4) {
                return Status.IN_PROGRESS; // wait for server visible recipe list sync
            }
            return Status.FAILED;
        }
        controller.clickMenuButton(menu.containerId, buttonIndex);
        clickCooldown = delay;
        phase = Phase.WAIT_RESULT;
        phaseTicks = 0;
        return Status.IN_PROGRESS;
    }

    private Status tickWaitResult(IPlayerContext ctx, StonecutterMenu menu) {
        ItemStack result = menu.getSlot(RESULT_SLOT).getItem();
        if (!result.isEmpty() && result.is(activeRecipe.output())) {
            outputBeforeExtract = countItemInPlayerInv(ctx, activeRecipe.output());
            phase = Phase.EXTRACT_RESULT;
            phaseTicks = 0;
            return Status.IN_PROGRESS;
        }
        if (phaseTicks >= RESULT_WAIT_TICKS) {
            failedSelectRetries++;
            if (failedSelectRetries > 3) {
                return Status.FAILED;
            }
            phase = Phase.SELECT_RECIPE;
            phaseTicks = 0;
        }
        return Status.IN_PROGRESS;
    }

    private Status tickExtractResult(
            IPlayerContext ctx,
            IPlayerController controller,
            StonecutterMenu menu,
            int delay
    ) {
        ItemStack result = menu.getSlot(RESULT_SLOT).getItem();
        if (!result.isEmpty() && result.is(activeRecipe.output())) {
            outputBeforeExtract = countItemInPlayerInv(ctx, activeRecipe.output());
            controller.windowClick(menu.containerId, RESULT_SLOT, 0, ContainerInput.QUICK_MOVE, ctx.player());
            clickCooldown = delay;
            phase = Phase.WAIT_EXTRACT_SYNC;
            phaseTicks = 0;
            return Status.IN_PROGRESS;
        }

        int totalProduced = Math.max(0, countItemInPlayerInv(ctx, activeRecipe.output()) - initialOutputCount);
        int outPerBatch = Math.max(1, activeRecipe.outputCount());
        remainingBatches = Math.max(0, (targetTotalOutputs - totalProduced + outPerBatch - 1) / outPerBatch);
        if (remainingBatches <= 0) {
            phase = Phase.RETURN_LEFTOVER;
        } else {
            phase = Phase.CLEAR_INPUT;
        }
        phaseTicks = 0;
        return Status.IN_PROGRESS;
    }

    private Status tickWaitExtractSync(IPlayerContext ctx, StonecutterMenu menu) {
        int now = countItemInPlayerInv(ctx, activeRecipe.output());
        int totalProduced = Math.max(0, now - initialOutputCount);
        int outPerBatch = Math.max(1, activeRecipe.outputCount());
        if (totalProduced >= targetTotalOutputs) {
            remainingBatches = 0;
            phase = Phase.RETURN_LEFTOVER;
            phaseTicks = 0;
            return Status.IN_PROGRESS;
        }
        int gained = now - outputBeforeExtract;
        if (gained <= 0 && phaseTicks < 4) {
            // Wait for server SetSlot sync after QUICK_MOVE before deciding whether more input is needed
            return Status.IN_PROGRESS;
        }
        remainingBatches = Math.max(0, (targetTotalOutputs - totalProduced + outPerBatch - 1) / outPerBatch);
        if (remainingBatches <= 0) {
            phase = Phase.RETURN_LEFTOVER;
        } else if (!menu.hasInputItem()) {
            phase = Phase.CLEAR_INPUT;
        } else {
            phase = Phase.SELECT_RECIPE;
        }
        phaseTicks = 0;
        return Status.IN_PROGRESS;
    }

    private Status tickReturnLeftover(
            IPlayerContext ctx,
            IPlayerController controller,
            StonecutterMenu menu,
            int delay
    ) {
        if (phaseTicks > 40) {
            return Status.FAILED;
        }
        if (!menu.getCarried().isEmpty()) {
            int returnSlot = findReturnSlotForStack(menu, menu.getCarried());
            if (returnSlot < 0) {
                return Status.FAILED;
            }
            controller.windowClick(menu.containerId, returnSlot, 0, ContainerInput.PICKUP, ctx.player());
            clickCooldown = delay;
            return Status.IN_PROGRESS;
        }
        if (!menu.getSlot(INPUT_SLOT).getItem().isEmpty()) {
            controller.windowClick(menu.containerId, INPUT_SLOT, 0, ContainerInput.QUICK_MOVE, ctx.player());
            clickCooldown = delay;
            return Status.IN_PROGRESS;
        }
        return Status.DONE;
    }

    private static int findReturnSlotForStack(StonecutterMenu menu, ItemStack stack) {
        int end = Math.min(PLAYER_INV_END, menu.slots.size());
        for (int i = PLAYER_INV_START; i < end; i++) {
            ItemStack existing = menu.getSlot(i).getItem();
            if (!existing.isEmpty() && ItemStack.isSameItemSameComponents(existing, stack)
                    && existing.getCount() < existing.getMaxStackSize()) {
                return i;
            }
        }
        return WorkstationSession.findEmptyPlayerSlotInMenu(menu);
    }

    private static int findMatchingInputSlot(StonecutterMenu menu, IngredientSpec spec, Item requiredSame) {
        int end = Math.min(PLAYER_INV_END, menu.slots.size());
        for (int i = PLAYER_INV_START; i < end; i++) {
            ItemStack s = menu.getSlot(i).getItem();
            if (s.isEmpty()) {
                continue;
            }
            if (requiredSame != null) {
                if (s.is(requiredSame)) {
                    return i;
                }
            } else if (spec.accepts(s.getItem())) {
                return i;
            }
        }
        return -1;
    }

    private static int countItemInPlayerInv(IPlayerContext ctx, Item item) {
        int count = 0;
        List<ItemStack> inv = ctx.player().getInventory().getNonEquipmentItems();
        for (int i = 0; i < Math.min(36, inv.size()); i++) {
            ItemStack s = inv.get(i);
            if (s != null && !s.isEmpty() && s.is(item)) {
                count += s.getCount();
            }
        }
        return count;
    }
}
