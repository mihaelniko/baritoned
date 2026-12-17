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
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.CraftingMenu;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;

import java.util.*;

/**
 * Deterministic slot driver for both 2x2 ({@link InventoryMenu}, slots {@code 1..4}, result {@code 0})
 * and 3x3 ({@link CraftingMenu}, slots {@code 1..9}, result {@code 0}) crafting.
 * <p>
 * Optionally attempts server recipe-book fast placement ({@link IPlayerController#placeRecipe})
 * when an unlocked {@link net.minecraft.world.item.crafting.display.RecipeDisplayId} is present,
 * falling back seamlessly to deterministic manual grid clicking if the result slot does not
 * populate within 3 ticks.
 */
public final class CraftingDriver {

    public static final int RESULT_SLOT = 0;
    public static final int GRID_SLOT_START = 1;
    public static final int FAST_PATH_WAIT_TICKS = 3;
    public static final int RESULT_WAIT_TICKS = 5;

    public enum Status {
        IN_PROGRESS,
        DONE,
        FAILED
    }

    private enum Phase {
        CLEAR_GRID,
        TRY_FAST_PATH,
        WAIT_FAST_PATH,
        MANUAL_PLACE,
        WAIT_RESULT,
        EXTRACT_RESULT,
        VERIFY_EXTRACTED,
        CLEAR_LEFTOVERS
    }

    private RecipeEntry activeRecipe;
    private int remainingBatches;
    private int currentBatchSize;
    private boolean fastPathTriedForRecipe;
    private Phase phase = Phase.CLEAR_GRID;
    private int clickCooldown;
    private int phaseTicks;
    private int outputCountBeforeExtract;
    private int manualPlacementRetries;
    private Map<Integer, IngredientSpec> activeGridMap = Collections.emptyMap();
    private String lastFailureReason = "";

    public void start(RecipeEntry recipe, int batches) {
        this.activeRecipe = Objects.requireNonNull(recipe, "recipe");
        this.remainingBatches = Math.max(1, batches);
        this.currentBatchSize = 1;
        this.fastPathTriedForRecipe = false;
        this.phase = Phase.CLEAR_GRID;
        this.clickCooldown = 0;
        this.phaseTicks = 0;
        this.outputCountBeforeExtract = 0;
        this.manualPlacementRetries = 0;
        this.activeGridMap = Collections.emptyMap();
        this.lastFailureReason = "";
    }

    public String lastFailureReason() {
        return lastFailureReason;
    }

    private Status fail(String reason) {
        this.lastFailureReason = reason == null ? "" : reason;
        return Status.FAILED;
    }

    public void reset() {
        this.activeRecipe = null;
        this.remainingBatches = 0;
        this.activeGridMap = Collections.emptyMap();
    }

    public int remainingBatches() {
        return remainingBatches;
    }

    // -------------------------------------------------------------------------
    // Pure, headless-testable grid mapping & safe batch sizing
    // -------------------------------------------------------------------------

    /**
     * Maps each non-empty recipe ingredient onto its target container slot ID:
     * <ul>
     *     <li>2x2 ({@link InventoryMenu}): slots {@code 1..4} ({@code 1 + row * 2 + col})</li>
     *     <li>3x3 ({@link CraftingMenu}): slots {@code 1..9} ({@code 1 + row * 3 + col})</li>
     * </ul>
     */
    public static Map<Integer, IngredientSpec> mapGridSlots(RecipeEntry recipe, boolean is3x3Grid) {
        if (recipe == null || !recipe.kind().isCrafting()) {
            return Collections.emptyMap();
        }
        int gridWidth = is3x3Grid ? 3 : 2;
        int gridCapacity = gridWidth * gridWidth;
        Map<Integer, IngredientSpec> mapping = new LinkedHashMap<>();

        if (recipe.isShaped()) {
            if (recipe.width() > gridWidth || recipe.height() > gridWidth) {
                return Collections.emptyMap();
            }
            for (int r = 0; r < recipe.height(); r++) {
                for (int c = 0; c < recipe.width(); c++) {
                    IngredientSpec spec = recipe.gridSlots().get(r * recipe.width() + c);
                    if (spec != null && !spec.isEmpty()) {
                        int slotId = GRID_SLOT_START + r * gridWidth + c;
                        mapping.put(slotId, spec);
                    }
                }
            }
        } else {
            int offset = 0;
            for (IngredientSpec spec : recipe.gridSlots()) {
                if (spec == null || spec.isEmpty()) {
                    continue;
                }
                if (offset >= gridCapacity) {
                    return Collections.emptyMap();
                }
                mapping.put(GRID_SLOT_START + offset, spec);
                offset++;
            }
        }
        return Collections.unmodifiableMap(mapping);
    }

    /**
     * Computes the maximum safe batch size for a single craft pass, bounded by:
     * <ol>
     *     <li>{@code remainingBatches}</li>
     *     <li>Ingredient stack-size limits and available matching inventory counts</li>
     *     <li>{@code outputMaxStackSize / recipe.outputCount()} (e.g. {@code 1} for non-stackable tools/boats)</li>
     *     <li>Free inventory slot capacity (returns {@code 0} if output cannot fit)</li>
     * </ol>
     */
    public static int computeSafeBatchSize(RecipeEntry recipe, int remainingBatches, List<ItemStack> playerInventory) {
        if (recipe == null || remainingBatches <= 0 || playerInventory == null) {
            return 0;
        }
        int batchCap = remainingBatches;

        // 1. Output max stack size cap (non-stackables like tools/boats/beds clamp strictly to 1!)
        ItemStack outProbe = new ItemStack(recipe.output());
        int outMaxStack = Math.max(1, outProbe.getMaxStackSize());
        int outputPerBatch = Math.max(1, recipe.outputCount());
        int outStackBatchCap = Math.max(1, outMaxStack / outputPerBatch);
        batchCap = Math.min(batchCap, outStackBatchCap);

        // 2. Inventory free space cap
        int freeSlots = SupplyPlanner.countFreeSlots(playerInventory);
        int partialRoom = 0;
        int limit = Math.min(36, playerInventory.size());
        if (outMaxStack > 1) {
            for (int i = 0; i < limit; i++) {
                ItemStack s = playerInventory.get(i);
                if (s != null && !s.isEmpty() && s.is(recipe.output()) && s.getCount() < outMaxStack) {
                    partialRoom += outMaxStack - s.getCount();
                }
            }
        }
        int totalOutputRoom = freeSlots * outMaxStack + partialRoom;
        if (totalOutputRoom < outputPerBatch) {
            return 0;
        }
        batchCap = Math.min(batchCap, totalOutputRoom / outputPerBatch);

        // 3. Ingredient stack-limit and stock availability cap across required cells
        Map<IngredientSpec, Integer> cellsPerSpec = new LinkedHashMap<>();
        for (IngredientSpec spec : recipe.nonEmptyIngredients()) {
            cellsPerSpec.merge(spec, 1, Integer::sum);
        }

        // Track remaining inventory counts per item across specs
        Map<Item, Integer> invCounts = new HashMap<>();
        for (int i = 0; i < limit; i++) {
            ItemStack s = playerInventory.get(i);
            if (s != null && !s.isEmpty()) {
                invCounts.merge(s.getItem(), s.getCount(), Integer::sum);
            }
        }

        for (Map.Entry<IngredientSpec, Integer> e : cellsPerSpec.entrySet()) {
            IngredientSpec spec = e.getKey();
            int cells = e.getValue();
            int maxSingleItemStack = 1;
            int totalMatching = 0;
            for (Item accepted : spec.acceptedItems()) {
                int have = invCounts.getOrDefault(accepted, 0);
                if (have > 0) {
                    totalMatching += have;
                    maxSingleItemStack = Math.max(maxSingleItemStack, new ItemStack(accepted).getMaxStackSize());
                }
            }
            if (totalMatching < cells) {
                return 0;
            }
            int specCap = Math.min(batchCap, Math.min(maxSingleItemStack, totalMatching / cells));
            // Each crafting grid cell can hold only ONE concrete Item type (e.g. birch_planks cannot stack on oak_planks).
            // Ensure concrete stacks actually support filling all `cells` slots to `specCap` items each!
            while (specCap > 1) {
                int fillableCells = 0;
                for (Item accepted : spec.acceptedItems()) {
                    int have = invCounts.getOrDefault(accepted, 0);
                    if (have >= specCap) {
                        fillableCells += have / specCap;
                    }
                }
                if (fillableCells >= cells) {
                    break;
                }
                specCap--;
            }
            batchCap = Math.min(batchCap, specCap);
        }

        return Math.max(0, batchCap);
    }

    public static int playerInvSlotStart(AbstractContainerMenu menu) {
        if (menu instanceof InventoryMenu) {
            return 9;
        }
        if (menu instanceof CraftingMenu) {
            return 10;
        }
        return Math.max(0, menu.slots.size() - 36);
    }

    public static int playerInvSlotEndExclusive(AbstractContainerMenu menu) {
        if (menu instanceof InventoryMenu) {
            return Math.min(45, menu.slots.size());
        }
        if (menu instanceof CraftingMenu) {
            return Math.min(46, menu.slots.size());
        }
        return menu.slots.size();
    }

    // -------------------------------------------------------------------------
    // Per-tick interactive execution
    // -------------------------------------------------------------------------

    public Status tick(
            IPlayerContext ctx,
            IPlayerController controller,
            AbstractContainerMenu menu,
            int clickDelayTicks,
            boolean useRecipeBookFastPath
    ) {
        if (activeRecipe == null || ctx == null || ctx.player() == null || controller == null || menu == null) {
            return Status.FAILED;
        }
        boolean is3x3;
        if (menu instanceof CraftingMenu) {
            is3x3 = true;
        } else if (menu instanceof InventoryMenu) {
            is3x3 = false;
        } else {
            return Status.FAILED;
        }

        if (activeGridMap.isEmpty()) {
            activeGridMap = mapGridSlots(activeRecipe, is3x3);
            if (activeGridMap.isEmpty()) {
                return Status.FAILED;
            }
        }

        int gridEnd = is3x3 ? 9 : 4;
        int delay = Math.max(1, clickDelayTicks);
        if (clickCooldown > 0) {
            clickCooldown--;
            return Status.IN_PROGRESS;
        }
        phaseTicks++;

        switch (phase) {
            case CLEAR_GRID:
                return tickClearGrid(ctx, controller, menu, gridEnd, delay, useRecipeBookFastPath);
            case TRY_FAST_PATH:
                return tickTryFastPath(controller, menu, delay);
            case WAIT_FAST_PATH:
                return tickWaitFastPath(menu);
            case MANUAL_PLACE:
                return tickManualPlace(ctx, controller, menu, gridEnd, delay);
            case WAIT_RESULT:
                return tickWaitResult(ctx, menu);
            case EXTRACT_RESULT:
                return tickExtractResult(ctx, controller, menu, delay);
            case VERIFY_EXTRACTED:
                return tickVerifyExtracted(ctx, menu);
            case CLEAR_LEFTOVERS:
                return tickClearLeftovers(ctx, controller, menu, gridEnd, delay);
            default:
                return Status.FAILED;
        }
    }

    private Status tickClearGrid(
            IPlayerContext ctx,
            IPlayerController controller,
            AbstractContainerMenu menu,
            int gridEnd,
            int delay,
            boolean useRecipeBookFastPath
    ) {
        if (phaseTicks > 40) {
            return fail("clear_grid timeout");
        }
        if (!menu.getCarried().isEmpty()) {
            int empty = WorkstationSession.findEmptyPlayerSlotInMenu(menu);
            if (empty < 0) {
                return fail("no empty slot for carried item during clear_grid");
            }
            controller.windowClick(menu.containerId, empty, 0, ContainerInput.PICKUP, ctx.player());
            clickCooldown = delay;
            return Status.IN_PROGRESS;
        }
        for (int slot = GRID_SLOT_START; slot <= gridEnd; slot++) {
            if (!menu.getSlot(slot).getItem().isEmpty()) {
                controller.windowClick(menu.containerId, slot, 0, ContainerInput.QUICK_MOVE, ctx.player());
                clickCooldown = delay;
                return Status.IN_PROGRESS;
            }
        }
        if (remainingBatches <= 0) {
            return Status.DONE;
        }
        List<ItemStack> inv = ctx.player().getInventory().getNonEquipmentItems();
        currentBatchSize = computeSafeBatchSize(activeRecipe, remainingBatches, inv);
        if (currentBatchSize <= 0) {
            return fail("computeSafeBatchSize=0");
        }

        // Only use recipe-book fast placement for single-batch crafts; useMaxItems=true would dump
        // entire ingredient stacks into the grid and over-craft beyond the requested batch count.
        if (useRecipeBookFastPath && currentBatchSize == 1 && !fastPathTriedForRecipe && activeRecipe.liveDisplayId() != null) {
            phase = Phase.TRY_FAST_PATH;
            phaseTicks = 0;
        } else {
            phase = Phase.MANUAL_PLACE;
            phaseTicks = 0;
        }
        return Status.IN_PROGRESS;
    }

    private Status tickTryFastPath(IPlayerController controller, AbstractContainerMenu menu, int delay) {
        fastPathTriedForRecipe = true;
        controller.placeRecipe(menu.containerId, activeRecipe.liveDisplayId(), false);
        clickCooldown = delay;
        phase = Phase.WAIT_FAST_PATH;
        phaseTicks = 0;
        return Status.IN_PROGRESS;
    }

    private Status tickWaitFastPath(AbstractContainerMenu menu) {
        ItemStack result = menu.getSlot(RESULT_SLOT).getItem();
        if (!result.isEmpty() && result.is(activeRecipe.output())) {
            phase = Phase.EXTRACT_RESULT;
            phaseTicks = 0;
            return Status.IN_PROGRESS;
        }
        if (phaseTicks >= FAST_PATH_WAIT_TICKS) {
            // Fall back cleanly to manual deterministic clicking
            phase = Phase.CLEAR_GRID;
            phaseTicks = 0;
        }
        return Status.IN_PROGRESS;
    }

    private Status tickManualPlace(
            IPlayerContext ctx,
            IPlayerController controller,
            AbstractContainerMenu menu,
            int gridEnd,
            int delay
    ) {
        ItemStack carried = menu.getCarried();

        // If cursor carries an item, place it into a pending compatible grid slot (or return remainder)
        if (!carried.isEmpty()) {
            int targetSlot = findPendingGridSlotAccepting(menu, carried.getItem());
            if (targetSlot >= 0) {
                int currentInSlot = menu.getSlot(targetSlot).getItem().getCount();
                int need = currentBatchSize - currentInSlot;
                if (carried.getCount() <= need) {
                    // Left-click deposits entire cursor stack
                    controller.windowClick(menu.containerId, targetSlot, 0, ContainerInput.PICKUP, ctx.player());
                } else {
                    // Right-click places 1 item and keeps cursor stack active for sibling cells
                    controller.windowClick(menu.containerId, targetSlot, 1, ContainerInput.PICKUP, ctx.player());
                }
                clickCooldown = delay;
                return Status.IN_PROGRESS;
            }
            // No more pending cells need the carried item -> return remainder to player inventory
            int returnSlot = findReturnSlotForStack(menu, carried);
            if (returnSlot < 0) {
                return fail("no return slot for remainder");
            }
            controller.windowClick(menu.containerId, returnSlot, 0, ContainerInput.PICKUP, ctx.player());
            clickCooldown = delay;
            return Status.IN_PROGRESS;
        }

        // Cursor is empty -> find next grid cell still below currentBatchSize
        int nextCell = -1;
        IngredientSpec nextSpec = null;
        Item requiredSameItem = null;
        for (Map.Entry<Integer, IngredientSpec> e : activeGridMap.entrySet()) {
            ItemStack inCell = menu.getSlot(e.getKey()).getItem();
            if (inCell.getCount() < currentBatchSize) {
                nextCell = e.getKey();
                nextSpec = e.getValue();
                requiredSameItem = inCell.isEmpty() ? null : inCell.getItem();
                break;
            }
        }

        if (nextCell < 0) {
            // All cells populated! Wait for result slot to appear
            phase = Phase.WAIT_RESULT;
            phaseTicks = 0;
            return Status.IN_PROGRESS;
        }

        // Find matching stack in player inventory (preferring concrete items that can cover currentBatchSize!)
        int invSlot = findMatchingPlayerSlot(menu, nextSpec, requiredSameItem, currentBatchSize);
        if (invSlot < 0) {
            // If cell had partial count of one variant (e.g. 1 birch plank) and no more of that variant remain,
            // clamp currentBatchSize to this cell's count and continue filling any remaining empty cells!
            int cellCount = menu.getSlot(nextCell).getItem().getCount();
            if (requiredSameItem != null && cellCount > 0 && cellCount < currentBatchSize) {
                currentBatchSize = cellCount;
                return Status.IN_PROGRESS;
            }
            int minFilled = minFilledGridCount(menu);
            if (minFilled > 0) {
                currentBatchSize = minFilled;
                phase = Phase.WAIT_RESULT;
                phaseTicks = 0;
                return Status.IN_PROGRESS;
            }
            return fail("missing ingredient for cell " + nextCell + " req=" + requiredSameItem + " batch=" + currentBatchSize);
        }
        controller.windowClick(menu.containerId, invSlot, 0, ContainerInput.PICKUP, ctx.player());
        clickCooldown = delay;
        return Status.IN_PROGRESS;
    }

    private Status tickWaitResult(IPlayerContext ctx, AbstractContainerMenu menu) {
        ItemStack result = menu.getSlot(RESULT_SLOT).getItem();
        if (!result.isEmpty() && result.is(activeRecipe.output())) {
            outputCountBeforeExtract = countItemInPlayerInv(ctx, activeRecipe.output());
            phase = Phase.EXTRACT_RESULT;
            phaseTicks = 0;
            return Status.IN_PROGRESS;
        }
        if (phaseTicks >= RESULT_WAIT_TICKS) {
            manualPlacementRetries++;
            if (manualPlacementRetries > 2) {
                return fail("result slot empty after manual placement");
            }
            phase = Phase.CLEAR_GRID;
            phaseTicks = 0;
        }
        return Status.IN_PROGRESS;
    }

    private Status tickExtractResult(
            IPlayerContext ctx,
            IPlayerController controller,
            AbstractContainerMenu menu,
            int delay
    ) {
        ItemStack carried = menu.getCarried();
        if (!carried.isEmpty()) {
            // Completing a single non-stackable PICKUP extraction into an empty inventory slot
            int empty = WorkstationSession.findEmptyPlayerSlotInMenu(menu);
            if (empty < 0) {
                return Status.FAILED;
            }
            controller.windowClick(menu.containerId, empty, 0, ContainerInput.PICKUP, ctx.player());
            clickCooldown = delay;
            phase = Phase.VERIFY_EXTRACTED;
            phaseTicks = 0;
            return Status.IN_PROGRESS;
        }

        ItemStack result = menu.getSlot(RESULT_SLOT).getItem();
        if (result.isEmpty() || !result.is(activeRecipe.output())) {
            phase = Phase.VERIFY_EXTRACTED;
            phaseTicks = 0;
            return Status.IN_PROGRESS;
        }

        outputCountBeforeExtract = countItemInPlayerInv(ctx, activeRecipe.output());
        boolean singleNonStackable = currentBatchSize == 1 && result.getMaxStackSize() == 1;
        if (singleNonStackable) {
            controller.windowClick(menu.containerId, RESULT_SLOT, 0, ContainerInput.PICKUP, ctx.player());
            clickCooldown = delay;
            return Status.IN_PROGRESS; // next tick deposits carried output into empty slot
        }

        controller.windowClick(menu.containerId, RESULT_SLOT, 0, ContainerInput.QUICK_MOVE, ctx.player());
        clickCooldown = delay;
        phase = Phase.VERIFY_EXTRACTED;
        phaseTicks = 0;
        return Status.IN_PROGRESS;
    }

    private Status tickVerifyExtracted(IPlayerContext ctx, AbstractContainerMenu menu) {
        int after = countItemInPlayerInv(ctx, activeRecipe.output());
        int gained = after - outputCountBeforeExtract;
        if (gained > 0) {
            int craftedBatches = Math.max(1, gained / Math.max(1, activeRecipe.outputCount()));
            remainingBatches = Math.max(0, remainingBatches - craftedBatches);
            manualPlacementRetries = 0;
            phase = Phase.CLEAR_LEFTOVERS;
            phaseTicks = 0;
            return Status.IN_PROGRESS;
        }
        if (phaseTicks >= 3) {
            // Wait up to 3 ticks for server inventory sync; if still no gain, clear & retry once
            manualPlacementRetries++;
            if (manualPlacementRetries > 2) {
                return fail("output count did not increase after extract");
            }
            phase = Phase.CLEAR_GRID;
            phaseTicks = 0;
        }
        return Status.IN_PROGRESS;
    }

    private Status tickClearLeftovers(
            IPlayerContext ctx,
            IPlayerController controller,
            AbstractContainerMenu menu,
            int gridEnd,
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
        // Clear container leftovers (e.g. empty buckets after crafting cake) or unused inputs
        for (int slot = GRID_SLOT_START; slot <= gridEnd; slot++) {
            if (!menu.getSlot(slot).getItem().isEmpty()) {
                controller.windowClick(menu.containerId, slot, 0, ContainerInput.QUICK_MOVE, ctx.player());
                clickCooldown = delay;
                return Status.IN_PROGRESS;
            }
        }
        if (remainingBatches <= 0) {
            return Status.DONE;
        }
        phase = Phase.CLEAR_GRID;
        phaseTicks = 0;
        return Status.IN_PROGRESS;
    }

    private int findPendingGridSlotAccepting(AbstractContainerMenu menu, Item carriedItem) {
        for (Map.Entry<Integer, IngredientSpec> e : activeGridMap.entrySet()) {
            if (!e.getValue().accepts(carriedItem)) {
                continue;
            }
            ItemStack inCell = menu.getSlot(e.getKey()).getItem();
            if (inCell.isEmpty() || (inCell.is(carriedItem) && inCell.getCount() < currentBatchSize)) {
                return e.getKey();
            }
        }
        return -1;
    }

    private int findMatchingPlayerSlot(AbstractContainerMenu menu, IngredientSpec spec, Item requiredSameItem, int desiredCount) {
        int start = playerInvSlotStart(menu);
        int end = playerInvSlotEndExclusive(menu);
        if (requiredSameItem != null) {
            for (int i = start; i < end; i++) {
                ItemStack stack = menu.getSlot(i).getItem();
                if (!stack.isEmpty() && stack.is(requiredSameItem)) {
                    return i;
                }
            }
            return -1;
        }
        // When starting an empty grid cell for a tag-based ingredient (e.g. #minecraft:planks),
        // aggregate counts per concrete Item so we pick a wood type with >= desiredCount available
        // (e.g. 5x oak_planks instead of a lone 1x birch_planks in an earlier slot!).
        Map<Item, Integer> totalByItem = new HashMap<>();
        for (int i = start; i < end; i++) {
            ItemStack stack = menu.getSlot(i).getItem();
            if (!stack.isEmpty() && spec.accepts(stack.getItem())) {
                totalByItem.merge(stack.getItem(), stack.getCount(), Integer::sum);
            }
        }
        int bestSlot = -1;
        int bestItemTotal = -1;
        int bestStackCount = -1;
        for (int i = start; i < end; i++) {
            ItemStack stack = menu.getSlot(i).getItem();
            if (stack.isEmpty() || !spec.accepts(stack.getItem())) {
                continue;
            }
            int itemTotal = totalByItem.getOrDefault(stack.getItem(), 0);
            boolean meetsDesired = itemTotal >= desiredCount;
            boolean bestMeetsDesired = bestItemTotal >= desiredCount;
            if (bestSlot < 0
                    || (meetsDesired && !bestMeetsDesired)
                    || (meetsDesired == bestMeetsDesired
                    && (itemTotal > bestItemTotal
                    || (itemTotal == bestItemTotal && stack.getCount() > bestStackCount)))) {
                bestSlot = i;
                bestItemTotal = itemTotal;
                bestStackCount = stack.getCount();
            }
        }
        return bestSlot;
    }

    private int findReturnSlotForStack(AbstractContainerMenu menu, ItemStack stack) {
        int start = playerInvSlotStart(menu);
        int end = playerInvSlotEndExclusive(menu);
        // Prefer merging into an existing partial stack of the same item first
        for (int i = start; i < end; i++) {
            ItemStack existing = menu.getSlot(i).getItem();
            if (!existing.isEmpty() && ItemStack.isSameItemSameComponents(existing, stack)
                    && existing.getCount() < existing.getMaxStackSize()) {
                return i;
            }
        }
        return WorkstationSession.findEmptyPlayerSlotInMenu(menu);
    }

    private int minFilledGridCount(AbstractContainerMenu menu) {
        int min = Integer.MAX_VALUE;
        for (int slot : activeGridMap.keySet()) {
            min = Math.min(min, menu.getSlot(slot).getItem().getCount());
        }
        return min == Integer.MAX_VALUE ? 0 : min;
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
