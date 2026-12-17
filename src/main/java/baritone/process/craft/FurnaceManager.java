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

import baritone.Baritone;
import baritone.api.process.PathingCommand;
import baritone.api.process.PathingCommandType;
import baritone.api.utils.IPlayerContext;
import baritone.api.utils.IPlayerController;
import net.minecraft.core.BlockPos;
import net.minecraft.world.inventory.AbstractFurnaceMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.AbstractFurnaceBlock;
import net.minecraft.world.level.block.state.BlockState;

import java.util.*;

/**
 * Parallel multi-furnace smelting orchestrator ({@code LOADING -> POLLING -> HARVESTING}).
 * <p>
 * Splits batches across up to {@code maxParallelFurnaces} compatible furnaces with {@code 2x}
 * weight for {@link WorkstationKind#BLAST_FURNACE} / {@link WorkstationKind#SMOKER} vs {@code 1x}
 * weight for regular {@link WorkstationKind#FURNACE}, loads minimal-waste fuel per furnace, closes
 * the GUI during cooking so {@code #human} reflexes and user {@code #pause} stay non-blocking, and
 * tracks active furnaces across temporary preemptions.
 */
public final class FurnaceManager {

    public static final int INGREDIENT_SLOT = AbstractFurnaceMenu.INGREDIENT_SLOT;
    public static final int FUEL_SLOT = AbstractFurnaceMenu.FUEL_SLOT;
    public static final int RESULT_SLOT = AbstractFurnaceMenu.RESULT_SLOT;
    public static final int PLAYER_INV_START = 3;
    public static final int PLAYER_INV_END = 39;
    public static final int SMALL_BATCH_POLL_INTERVAL_TICKS = 40;

    public enum Status {
        IN_PROGRESS,
        DONE,
        FAILED
    }

    public enum Phase {
        IDLE,
        DISCOVERING,
        PLACING_FURNACE,
        LOADING,
        POLLING,
        HARVESTING
    }

    public record FurnaceSlotInfo(BlockPos pos, WorkstationKind kind) {
        public int speedWeight() {
            return (kind == WorkstationKind.BLAST_FURNACE || kind == WorkstationKind.SMOKER) ? 2 : 1;
        }

        public int effectiveCookTicks() {
            return (kind == WorkstationKind.BLAST_FURNACE || kind == WorkstationKind.SMOKER) ? 100 : 200;
        }
    }

    public record FurnaceAssignment(
            BlockPos pos,
            WorkstationKind kind,
            int inputCount,
            int effectiveCookTicksPerItem,
            Map<Item, Integer> fuelToLoad
    ) {
    }

    public static final class TrackedFurnace {
        public final BlockPos pos;
        public final WorkstationKind kind;
        public final int effectiveCookTicks;
        public int assignedInputCount;
        public int loadedInputCount;
        public Map<Item, Integer> plannedFuel;
        public long depositedFuelTicks;
        public long estimatedReadyTick;
        public boolean loaded;
        public boolean holdsItems;
        public int unlitExtractAttempts;
        public int openFailures;
        public int extractFailures;
        public int unlitPollTicks;
        public int loadingTicks;

        public TrackedFurnace(FurnaceAssignment assignment) {
            this.pos = assignment.pos().immutable();
            this.kind = assignment.kind();
            this.effectiveCookTicks = assignment.effectiveCookTicksPerItem();
            this.assignedInputCount = assignment.inputCount();
            this.plannedFuel = new LinkedHashMap<>(assignment.fuelToLoad());
            this.depositedFuelTicks = 0L;
            this.estimatedReadyTick = 0L;
            this.loaded = false;
            this.holdsItems = false;
        }
    }

    public record TickResult(Status status, PathingCommand command) {
        public static TickResult inProgress(PathingCommand cmd) {
            return new TickResult(Status.IN_PROGRESS, cmd);
        }

        public static TickResult done() {
            return new TickResult(Status.DONE, new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
        }

        public static TickResult failed() {
            return new TickResult(Status.FAILED, new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
        }
    }

    private final Map<BlockPos, TrackedFurnace> activeFurnaces = new LinkedHashMap<>();
    private final Set<BlockPos> busyFurnaces = new HashSet<>();

    private RecipeEntry activeRecipe;
    private int totalRequestedOutputs;
    private int remainingToSchedule;
    private int harvestedOutputs;
    private Phase phase = Phase.IDLE;
    private BlockPos currentTargetPos;
    private int clickCooldown;
    private long nextPollTick;
    private int placedFurnacesForBatch;
    private boolean extraParallelPlacementBlocked;
    private WorkstationKind placingFurnaceKind;
    private int pendingDepositSlot = -1;
    private int pendingDepositRemaining = 0;
    private boolean abortedDueToNoFuel = false;

    public void start(RecipeEntry recipe, int totalCount) {
        this.activeRecipe = Objects.requireNonNull(recipe, "recipe");
        this.totalRequestedOutputs = Math.max(1, totalCount);
        this.remainingToSchedule = this.totalRequestedOutputs;
        this.harvestedOutputs = 0;
        this.phase = Phase.DISCOVERING;
        this.currentTargetPos = null;
        this.clickCooldown = 0;
        this.nextPollTick = 0L;
        this.placedFurnacesForBatch = 0;
        this.extraParallelPlacementBlocked = false;
        this.placingFurnaceKind = null;
        this.pendingDepositSlot = -1;
        this.pendingDepositRemaining = 0;
        this.abortedDueToNoFuel = false;
        this.busyFurnaces.clear();
    }

    public void reset() {
        this.activeFurnaces.clear();
        this.busyFurnaces.clear();
        this.activeRecipe = null;
        this.totalRequestedOutputs = 0;
        this.remainingToSchedule = 0;
        this.harvestedOutputs = 0;
        this.phase = Phase.IDLE;
        this.currentTargetPos = null;
        this.clickCooldown = 0;
        this.nextPollTick = 0L;
        this.placedFurnacesForBatch = 0;
        this.extraParallelPlacementBlocked = false;
        this.placingFurnaceKind = null;
        this.pendingDepositSlot = -1;
        this.pendingDepositRemaining = 0;
        this.abortedDueToNoFuel = false;
    }

    public boolean hasActiveFurnaces() {
        return !activeFurnaces.isEmpty();
    }

    public int activeFurnaceCount() {
        return activeFurnaces.size();
    }

    public Phase phase() {
        return phase;
    }

    /**
     * Returns positions of all tracked furnaces that still hold uncollected inputs or outputs
     * (used by {@link WorkstationSession#canReclaimWorkstation} to prevent breaking loaded furnaces).
     */
    public Set<BlockPos> furnacesHoldingItems() {
        Set<BlockPos> held = new HashSet<>();
        for (TrackedFurnace tf : activeFurnaces.values()) {
            if (tf.holdsItems || tf.loaded) {
                held.add(tf.pos);
            }
        }
        return Collections.unmodifiableSet(held);
    }

    // -------------------------------------------------------------------------
    // Pure, headless-testable parallel splitting, fuel budgeting & polling math
    // -------------------------------------------------------------------------

    /**
     * Splits {@code totalInputCount} across up to {@code maxParallel} compatible furnaces using
     * {@code 2x} weight for {@link WorkstationKind#BLAST_FURNACE} / {@link WorkstationKind#SMOKER}
     * and {@code 1x} weight for regular {@link WorkstationKind#FURNACE}, then budgets minimal-waste
     * fuel per assigned furnace.
     */
    public static List<FurnaceAssignment> splitBatchAcrossFurnaces(
            List<FurnaceSlotInfo> furnaces,
            RecipeKind recipeKind,
            int totalInputCount,
            Map<Item, Integer> availableFuel,
            int maxParallel
    ) {
        if (furnaces == null || furnaces.isEmpty() || recipeKind == null || totalInputCount <= 0 || maxParallel <= 0) {
            return Collections.emptyList();
        }

        List<FurnaceSlotInfo> compatible = new ArrayList<>();
        for (FurnaceSlotInfo f : furnaces) {
            if (f == null || !isCompatible(f.kind(), recipeKind)) {
                continue;
            }
            compatible.add(f);
        }
        if (compatible.isEmpty()) {
            return Collections.emptyList();
        }

        // Prioritize 2x specialized furnaces (BlastFurnace / Smoker) before regular Furnaces
        compatible.sort((a, b) -> Integer.compare(b.speedWeight(), a.speedWeight()));

        int countToUse = Math.min(Math.min(maxParallel, compatible.size()), totalInputCount);
        if (availableFuel != null && !availableFuel.isEmpty()) {
            int fuelableCap = countFuelableFurnaces(availableFuel);
            if (fuelableCap > 0) {
                countToUse = Math.min(countToUse, fuelableCap);
            }
        }
        List<FurnaceSlotInfo> selected = compatible.subList(0, countToUse);

        int totalWeight = 0;
        for (FurnaceSlotInfo f : selected) {
            totalWeight += f.speedWeight();
        }

        int[] shares = new int[selected.size()];
        int assigned = 0;
        for (int i = 0; i < selected.size(); i++) {
            int rawShare = (totalInputCount * selected.get(i).speedWeight()) / totalWeight;
            int clamped = Math.min(64, Math.max(1, rawShare));
            shares[i] = clamped;
            assigned += clamped;
        }

        // Adjust remainder or overshoot deterministically (fast furnaces absorb remainders first)
        while (assigned < totalInputCount) {
            boolean progressed = false;
            for (int i = 0; i < selected.size() && assigned < totalInputCount; i++) {
                if (shares[i] < 64) {
                    shares[i]++;
                    assigned++;
                    progressed = true;
                }
            }
            if (!progressed) {
                break; // all selected furnaces capped at 64 for this round
            }
        }
        while (assigned > totalInputCount) {
            for (int i = selected.size() - 1; i >= 0 && assigned > totalInputCount; i--) {
                if (shares[i] > 1) {
                    shares[i]--;
                    assigned--;
                }
            }
        }

        // Budget minimal-waste fuel per furnace from shared available fuel pool
        Map<Item, Integer> remainingFuel = new LinkedHashMap<>();
        if (availableFuel != null) {
            for (Map.Entry<Item, Integer> e : availableFuel.entrySet()) {
                if (e.getKey() != null && e.getValue() != null && e.getValue() > 0) {
                    remainingFuel.put(e.getKey(), e.getValue());
                }
            }
        }

        List<FurnaceAssignment> result = new ArrayList<>(selected.size());
        for (int i = 0; i < selected.size(); i++) {
            FurnaceSlotInfo f = selected.get(i);
            int share = shares[i];
            if (share <= 0) {
                continue;
            }
            Map<Item, Integer> furnaceFuel = FuelCatalog.selectMinimalFuel(remainingFuel, share);
            if (!furnaceFuel.isEmpty()) {
                deductFuel(remainingFuel, furnaceFuel);
            } else {
                // Fallback: allocate at least 1 unit of the best remaining auto-selectable fuel if any exists
                furnaceFuel = takeFallbackFuelUnit(remainingFuel);
            }
            result.add(new FurnaceAssignment(f.pos(), f.kind(), share, f.effectiveCookTicks(), furnaceFuel));
        }
        return result;
    }

    public static boolean isCompatible(WorkstationKind furnaceKind, RecipeKind recipeKind) {
        if (furnaceKind == null || recipeKind == null || !furnaceKind.isFurnaceLike() || !recipeKind.isSmelting()) {
            return false;
        }
        if (furnaceKind == WorkstationKind.FURNACE) {
            return true;
        }
        if (furnaceKind == WorkstationKind.BLAST_FURNACE) {
            return recipeKind == RecipeKind.BLAST;
        }
        if (furnaceKind == WorkstationKind.SMOKER) {
            return recipeKind == RecipeKind.SMOKE;
        }
        return false;
    }

    public static long estimateReadyTick(long currentTick, int loadedCount, int effectiveCookTicksPerItem) {
        return currentTick + (long) Math.max(0, loadedCount) * Math.max(1, effectiveCookTicksPerItem);
    }

    public static long computeNextPollTick(long currentTick, Collection<TrackedFurnace> furnaces) {
        long earliest = Long.MAX_VALUE;
        if (furnaces != null) {
            for (TrackedFurnace tf : furnaces) {
                if (tf != null && tf.loaded && tf.estimatedReadyTick < earliest) {
                    earliest = tf.estimatedReadyTick;
                }
            }
        }
        if (earliest == Long.MAX_VALUE) {
            return currentTick + SMALL_BATCH_POLL_INTERVAL_TICKS;
        }
        if (earliest <= currentTick) {
            return currentTick;
        }
        return earliest;
    }

    // -------------------------------------------------------------------------
    // Per-tick non-blocking state machine
    // -------------------------------------------------------------------------

    public TickResult tick(
            Baritone baritone,
            IPlayerContext ctx,
            WorkstationSession session,
            int searchRadius,
            int maxParallelFurnaces,
            boolean allowPlaceWorkstations,
            int clickDelayTicks,
            boolean isSafeToCancel
    ) {
        if (activeRecipe == null || ctx == null || ctx.player() == null || ctx.world() == null) {
            return TickResult.failed();
        }
        if (clickCooldown > 0) {
            clickCooldown--;
            return TickResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
        }

        switch (phase) {
            case DISCOVERING:
                return tickDiscovering(ctx, session, searchRadius, maxParallelFurnaces, allowPlaceWorkstations);
            case PLACING_FURNACE:
                return tickPlacingFurnace(baritone, ctx, session, searchRadius, isSafeToCancel);
            case LOADING:
                return tickLoading(baritone, ctx, session, clickDelayTicks, isSafeToCancel);
            case POLLING:
                return tickPolling(ctx);
            case HARVESTING:
                return tickHarvesting(baritone, ctx, session, clickDelayTicks, isSafeToCancel);
            case IDLE:
            default:
                return TickResult.done();
        }
    }

    private TickResult tickDiscovering(
            IPlayerContext ctx,
            WorkstationSession session,
            int searchRadius,
            int maxParallelFurnaces,
            boolean allowPlaceWorkstations
    ) {
        if (remainingToSchedule <= 0 && activeFurnaces.isEmpty()) {
            phase = Phase.IDLE;
            return TickResult.done();
        }

        List<FurnaceSlotInfo> found = discoverCompatibleFurnaces(ctx, session, searchRadius, activeRecipe.kind());
        if (!found.isEmpty()
                && allowPlaceWorkstations
                && !extraParallelPlacementBlocked
                && hasAnyPortableFurnace(ctx, activeRecipe.kind())) {
            BlockPos feet = ctx.playerFeet();
            List<FurnaceSlotInfo> localFound = new ArrayList<>();
            for (FurnaceSlotInfo info : found) {
                if (!WorkstationSession.shouldPreferPlacingPortableWorkstation(true, true, feet, info.pos())) {
                    localFound.add(info);
                }
            }
            if (!localFound.isEmpty()) {
                found = localFound;
            } else {
                placingFurnaceKind = pickPortableFurnaceKind(ctx, activeRecipe.kind());
                phase = Phase.PLACING_FURNACE;
                return TickResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
            }
        }
        if (found.isEmpty()) {
            if (allowPlaceWorkstations && hasAnyPortableFurnace(ctx, activeRecipe.kind())) {
                placingFurnaceKind = pickPortableFurnaceKind(ctx, activeRecipe.kind());
                phase = Phase.PLACING_FURNACE;
                return TickResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
            }
            if (!activeFurnaces.isEmpty()) {
                phase = Phase.POLLING;
                nextPollTick = computeNextPollTick(ctx.world().getGameTime(), activeFurnaces.values());
                return TickResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
            }
            return TickResult.failed();
        }

        Map<Item, Integer> invStock = snapshotInventoryCounts(ctx);
        Map<Item, Integer> usableFuelStock = excludeReservedRecipeInputs(invStock, activeRecipe.gridSlots().get(0), remainingToSchedule);
        int fuelableFurnaces = countFuelableFurnaces(usableFuelStock);

        // If carrying extra portable furnaces and batch >= 4 and fuel supports another parallel furnace, place one more
        if (allowPlaceWorkstations
                && !extraParallelPlacementBlocked
                && remainingToSchedule >= 4
                && found.size() < maxParallelFurnaces
                && found.size() < fuelableFurnaces
                && placedFurnacesForBatch < maxParallelFurnaces
                && countInventoryItem(ctx, WorkstationKind.FURNACE.item()) > 0) {
            placingFurnaceKind = WorkstationKind.FURNACE;
            phase = Phase.PLACING_FURNACE;
            return TickResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
        }

        List<FurnaceAssignment> assignments = splitBatchAcrossFurnaces(
                found, activeRecipe.kind(), remainingToSchedule, usableFuelStock, maxParallelFurnaces);
        if (assignments.isEmpty()) {
            return TickResult.failed();
        }

        for (FurnaceAssignment a : assignments) {
            activeFurnaces.put(a.pos().immutable(), new TrackedFurnace(a));
            remainingToSchedule = Math.max(0, remainingToSchedule - a.inputCount());
        }
        currentTargetPos = null;
        phase = Phase.LOADING;
        return TickResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
    }

    private TickResult tickPlacingFurnace(
            Baritone baritone,
            IPlayerContext ctx,
            WorkstationSession session,
            int searchRadius,
            boolean isSafeToCancel
    ) {
        // Keep the chosen placingFurnaceKind across the placement tick so that after the last carried
        // furnace item leaves the inventory on right-click, tickPlaceWorkstation still runs on the next
        // tick to detect the placed block and record it for reclamation!
        if (placingFurnaceKind == null) {
            placingFurnaceKind = pickPortableFurnaceKind(ctx, activeRecipe.kind());
        }
        if (placingFurnaceKind == null) {
            phase = Phase.DISCOVERING;
            return TickResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
        }
        WorkstationSession.StepResult res = session.tickPlaceWorkstation(baritone, ctx, placingFurnaceKind, isSafeToCancel);
        if (res.status() == WorkstationSession.Status.READY) {
            placingFurnaceKind = null;
            placedFurnacesForBatch++;
            phase = Phase.DISCOVERING;
            return TickResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
        }
        if (res.status() == WorkstationSession.Status.FAILED) {
            placingFurnaceKind = null;
            if (!discoverCompatibleFurnaces(ctx, session, searchRadius, activeRecipe.kind()).isEmpty()) {
                // Cramped tunnel blocked placing an extra parallel furnace — gracefully proceed with the existing furnace(s)!
                extraParallelPlacementBlocked = true;
                phase = Phase.DISCOVERING;
                return TickResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
            }
            return TickResult.failed();
        }
        return TickResult.inProgress(res.command());
    }

    private TickResult tickLoading(
            Baritone baritone,
            IPlayerContext ctx,
            WorkstationSession session,
            int clickDelayTicks,
            boolean isSafeToCancel
    ) {
        TrackedFurnace target = pickNextUnloadedFurnace();
        if (target == null) {
            WorkstationSession.safeCloseMenu(ctx, ctx.playerController());
            if (activeFurnaces.isEmpty()) {
                phase = remainingToSchedule > 0 ? Phase.DISCOVERING : Phase.IDLE;
                return phase == Phase.IDLE
                        ? TickResult.done()
                        : TickResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
            }
            nextPollTick = computeNextPollTick(ctx.world().getGameTime(), activeFurnaces.values());
            phase = Phase.POLLING;
            return TickResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
        }

        if (!ctx.world().getBlockState(target.pos).is(target.kind.block())) {
            activeFurnaces.remove(target.pos);
            remainingToSchedule += target.assignedInputCount;
            busyFurnaces.add(target.pos);
            phase = Phase.DISCOVERING;
            return TickResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
        }
        int maxLoadingTicks = target.holdsItems ? 480 : 240;
        if (++target.loadingTicks > maxLoadingTicks) {
            WorkstationSession.safeCloseMenu(ctx, ctx.playerController());
            if (target.holdsItems) {
                // NEVER abandon a furnace we already deposited raw iron/food into — switch to harvesting it!
                target.loaded = true;
                target.loadingTicks = 0;
                target.estimatedReadyTick = ctx.world().getGameTime();
                phase = Phase.HARVESTING;
                return TickResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
            }
            // Safety cap: never hang in LOADING forever on an unreachable/occluded empty furnace;
            // blacklist this furnace, re-queue its share, and proceed cleanly with remaining furnaces!
            session.blacklist(target.pos);
            activeFurnaces.remove(target.pos);
            busyFurnaces.add(target.pos);
            remainingToSchedule += target.assignedInputCount;
            if (activeFurnaces.isEmpty()) {
                phase = Phase.DISCOVERING;
            }
            return TickResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
        }

        WorkstationSession.StepResult openRes = session.tickEnsureOpen(
                baritone, ctx, target.pos, AbstractFurnaceMenu.class, isSafeToCancel);
        if (openRes.status() == WorkstationSession.Status.FAILED) {
            if (target.holdsItems) {
                target.loaded = true;
                target.estimatedReadyTick = ctx.world().getGameTime();
                phase = Phase.HARVESTING;
                return TickResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
            }
            // Re-queue its share and move on
            activeFurnaces.remove(target.pos);
            remainingToSchedule += target.assignedInputCount;
            busyFurnaces.add(target.pos);
            return TickResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
        }
        if (openRes.status() != WorkstationSession.Status.READY) {
            return TickResult.inProgress(openRes.command());
        }

        AbstractFurnaceMenu menu = (AbstractFurnaceMenu) ctx.player().containerMenu;
        IPlayerController controller = ctx.playerController();
        int delay = Math.max(1, clickDelayTicks);
        IngredientSpec inputSpec = activeRecipe.gridSlots().get(0);

        // Step 0: Handle any carried cursor stack (one throttled click per tick)
        ItemStack carried = menu.getCarried();
        if (!carried.isEmpty()) {
            if (pendingDepositSlot == INGREDIENT_SLOT || pendingDepositSlot == FUEL_SLOT) {
                ItemStack inTarget = menu.getSlot(pendingDepositSlot).getItem();
                int cur = inTarget.isEmpty() ? 0 : inTarget.getCount();
                int space = inTarget.isEmpty()
                        ? carried.getMaxStackSize()
                        : (inTarget.is(carried.getItem()) ? Math.max(0, inTarget.getMaxStackSize() - cur) : 0);
                int need = Math.min(pendingDepositRemaining, space);
                if (need > 0) {
                    int btn = carried.getCount() <= need ? 0 : 1;
                    int placedCount = btn == 0 ? carried.getCount() : 1;
                    Item carriedItem = carried.getItem();
                    controller.windowClick(menu.containerId, pendingDepositSlot, btn, ContainerInput.PICKUP, ctx.player());
                    pendingDepositRemaining = Math.max(0, pendingDepositRemaining - placedCount);
                    if (pendingDepositSlot == FUEL_SLOT) {
                        target.depositedFuelTicks += (long) placedCount * FuelCatalog.burnTicks(carriedItem);
                    }
                    clickCooldown = delay;
                    target.holdsItems = true;
                    return TickResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
                }
            }
            pendingDepositSlot = -1;
            pendingDepositRemaining = 0;
            int returnSlot = findReturnSlotForStack(menu, carried);
            if (returnSlot >= 0) {
                controller.windowClick(menu.containerId, returnSlot, 0, ContainerInput.PICKUP, ctx.player());
                clickCooldown = delay;
                return TickResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
            }
            WorkstationSession.safeCloseMenu(ctx, controller);
            return TickResult.failed();
        }
        pendingDepositSlot = -1;
        pendingDepositRemaining = 0;

        // 1. Check slot 2 (result) & slot 0 (ingredient) for interference
        ItemStack existingResult = menu.getSlot(RESULT_SLOT).getItem();
        if (!existingResult.isEmpty()) {
            if (existingResult.is(activeRecipe.output())) {
                target.extractFailures++;
                if (target.extractFailures > 10) {
                    WorkstationSession.safeCloseMenu(ctx, controller);
                    return TickResult.failed();
                }
                controller.windowClick(menu.containerId, RESULT_SLOT, 0, ContainerInput.QUICK_MOVE, ctx.player());
                clickCooldown = delay;
                return TickResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
            } else {
                // Busy furnace holding an unrelated output -> skip and re-assign
                WorkstationSession.safeCloseMenu(ctx, controller);
                activeFurnaces.remove(target.pos);
                busyFurnaces.add(target.pos);
                remainingToSchedule += target.assignedInputCount;
                phase = Phase.DISCOVERING;
                return TickResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
            }
        }

        ItemStack existingInput = menu.getSlot(INGREDIENT_SLOT).getItem();
        if (!existingInput.isEmpty() && !inputSpec.accepts(existingInput.getItem())) {
            WorkstationSession.safeCloseMenu(ctx, controller);
            activeFurnaces.remove(target.pos);
            busyFurnaces.add(target.pos);
            remainingToSchedule += target.assignedInputCount;
            phase = Phase.DISCOVERING;
            return TickResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
        }

        // 2. Load assigned inputs into INGREDIENT_SLOT (0), strictly 1 click per clickDelayTicks
        int curIn = existingInput.isEmpty() ? 0 : existingInput.getCount();
        int desiredIn = Math.min(64, target.assignedInputCount);
        int needIn = desiredIn - curIn;
        if (needIn > 0) {
            int invSlot = findMatchingInvSlot(menu, inputSpec, existingInput.isEmpty() ? null : existingInput.getItem());
            if (invSlot >= 0) {
                beginThrottledTransfer(ctx, controller, menu, invSlot, INGREDIENT_SLOT, needIn);
                clickCooldown = delay;
                target.holdsItems = true;
                return TickResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
            }
        }

        // 3. Load single-slot-compatible fuel into FUEL_SLOT (1), accounting for already-deposited fuel
        // (which immediately ignites out of slot 1 as soon as input is present!) plus pre-existing fuel/lit state.
        long neededFuelTicks = (long) Math.max(curIn, target.assignedInputCount) * FuelCatalog.TICKS_PER_SMELTED_ITEM;
        long existingFuelTicks = Math.max(target.depositedFuelTicks, estimateExistingFurnaceFuelTicks(menu));
        if (existingFuelTicks < neededFuelTicks) {
            ItemStack inFuelSlot = menu.getSlot(FUEL_SLOT).getItem();
            Item preferredSlotFuel = inFuelSlot.isEmpty() ? null : inFuelSlot.getItem();
            int reservedForOtherInputs = countPendingInputForOtherFurnaces(target);
            Map<Item, Integer> playerFuel = excludeReservedRecipeInputs(
                    snapshotMenuPlayerFuel(menu), inputSpec, reservedForOtherInputs);
            Map<Item, Integer> neededMore = FuelCatalog.selectSingleSlotFuelForTicks(
                    playerFuel, neededFuelTicks - existingFuelTicks, preferredSlotFuel);
            for (Map.Entry<Item, Integer> fe : neededMore.entrySet()) {
                if (!inFuelSlot.isEmpty() && !inFuelSlot.is(fe.getKey())) {
                    continue;
                }
                int invSlot = findExactItemInvSlot(menu, fe.getKey());
                if (invSlot >= 0) {
                    // Always use explicit PICKUP -> FUEL_SLOT click (never QUICK_MOVE, because vanilla
                    // AbstractFurnaceMenu.quickMoveStack routes dual input+fuel items like logs to slot 0!).
                    beginThrottledTransfer(ctx, controller, menu, invSlot, FUEL_SLOT, fe.getValue());
                    clickCooldown = delay;
                    target.holdsItems = true;
                    return TickResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
                }
            }
        }

        // Done loading this furnace -> guard against leaving an unlit, zero-fuel furnace polling forever
        int finalLoaded = menu.getSlot(INGREDIENT_SLOT).getItem().getCount();
        long confirmedFuel = Math.max(target.depositedFuelTicks, estimateExistingFurnaceFuelTicks(menu));
        if (finalLoaded > 0 && confirmedFuel <= 0L) {
            if (target.unlitExtractAttempts < 2) {
                target.unlitExtractAttempts++;
                controller.windowClick(menu.containerId, INGREDIENT_SLOT, 0, ContainerInput.QUICK_MOVE, ctx.player());
                clickCooldown = delay;
                return TickResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
            }
            WorkstationSession.safeCloseMenu(ctx, controller);
            target.holdsItems = false;
            target.loaded = false;
            activeFurnaces.remove(target.pos);
            abortedDueToNoFuel = true;
            return TickResult.failed();
        }
        target.loadedInputCount = finalLoaded;
        target.loaded = finalLoaded > 0;
        target.holdsItems = finalLoaded > 0 || !menu.getSlot(RESULT_SLOT).getItem().isEmpty();
        target.estimatedReadyTick = estimateReadyTick(ctx.world().getGameTime(), finalLoaded, target.effectiveCookTicks);
        if (!target.loaded && !target.holdsItems) {
            activeFurnaces.remove(target.pos);
            if (target.unlitExtractAttempts > 0) {
                WorkstationSession.safeCloseMenu(ctx, controller);
                abortedDueToNoFuel = true;
                return TickResult.failed();
            }
        }
        WorkstationSession.safeCloseMenu(ctx, controller);
        return TickResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
    }

    private TickResult tickPolling(IPlayerContext ctx) {
        if (activeFurnaces.isEmpty()) {
            phase = remainingToSchedule > 0 ? Phase.DISCOVERING : Phase.IDLE;
            return phase == Phase.IDLE
                    ? TickResult.done()
                    : TickResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
        }
        long now = ctx.world().getGameTime();
        // Wake up immediately if any active furnace goes UNLIT in the world (finished early or ran out of fuel!)
        // instead of standing idle staring at a cold furnace for 15-40 seconds.
        for (TrackedFurnace tf : activeFurnaces.values()) {
            if (!tf.loaded) {
                continue;
            }
            BlockState st = ctx.world().getBlockState(tf.pos);
            if (!st.is(tf.kind.block())) {
                tf.estimatedReadyTick = now;
                nextPollTick = now;
                break;
            }
            if (st.hasProperty(AbstractFurnaceBlock.LIT) && !st.getValue(AbstractFurnaceBlock.LIT)) {
                if (++tf.unlitPollTicks >= 8) {
                    tf.estimatedReadyTick = now;
                    nextPollTick = now;
                    break;
                }
            } else {
                tf.unlitPollTicks = 0;
            }
        }
        if (now >= nextPollTick) {
            currentTargetPos = null;
            phase = Phase.HARVESTING;
            return TickResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
        }
        // Non-blocking pause while furnaces cook (allows #human reflexes, eating, and #pause!)
        return TickResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
    }

    private TickResult tickHarvesting(
            Baritone baritone,
            IPlayerContext ctx,
            WorkstationSession session,
            int clickDelayTicks,
            boolean isSafeToCancel
    ) {
        long now = ctx.world().getGameTime();
        TrackedFurnace target = pickReadyFurnace(now);
        if (target == null) {
            WorkstationSession.safeCloseMenu(ctx, ctx.playerController());
            if (activeFurnaces.isEmpty()) {
                if (abortedDueToNoFuel) {
                    phase = Phase.IDLE;
                    return TickResult.failed();
                }
                phase = remainingToSchedule > 0 ? Phase.DISCOVERING : Phase.IDLE;
                return phase == Phase.IDLE
                        ? TickResult.done()
                        : TickResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
            }
            nextPollTick = computeNextPollTick(now, activeFurnaces.values());
            phase = Phase.POLLING;
            return TickResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
        }

        if (!ctx.world().getBlockState(target.pos).is(target.kind.block())) {
            // Furnace was broken or replaced externally -> drop immediately instead of polling forever
            activeFurnaces.remove(target.pos);
            if (target.pos.equals(currentTargetPos)) {
                currentTargetPos = null;
            }
            if (activeFurnaces.isEmpty() && remainingToSchedule <= 0 && harvestedOutputs < totalRequestedOutputs) {
                phase = Phase.IDLE;
                return TickResult.failed();
            }
            return TickResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
        }

        WorkstationSession.StepResult openRes = session.tickEnsureOpen(
                baritone, ctx, target.pos, AbstractFurnaceMenu.class, isSafeToCancel);
        if (openRes.status() == WorkstationSession.Status.FAILED) {
            target.openFailures++;
            int maxOpenRetries = target.holdsItems ? 8 : 4;
            if (target.openFailures >= maxOpenRetries) {
                activeFurnaces.remove(target.pos);
                if (target.pos.equals(currentTargetPos)) {
                    currentTargetPos = null;
                }
                if (activeFurnaces.isEmpty() && remainingToSchedule <= 0 && harvestedOutputs < totalRequestedOutputs) {
                    phase = Phase.IDLE;
                    return TickResult.failed();
                }
                return TickResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
            }
            target.estimatedReadyTick = now + SMALL_BATCH_POLL_INTERVAL_TICKS;
            return TickResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
        }
        if (openRes.status() != WorkstationSession.Status.READY) {
            return TickResult.inProgress(openRes.command());
        }
        target.openFailures = 0;

        AbstractFurnaceMenu menu = (AbstractFurnaceMenu) ctx.player().containerMenu;
        IPlayerController controller = ctx.playerController();
        int delay = Math.max(1, clickDelayTicks);

        // 1. Finish any pending fuel top-up cursor transfer (strictly 1 click per tick)
        ItemStack carried = menu.getCarried();
        if (!carried.isEmpty()) {
            if (pendingDepositSlot == FUEL_SLOT) {
                ItemStack inFuel = menu.getSlot(FUEL_SLOT).getItem();
                int cur = inFuel.isEmpty() ? 0 : inFuel.getCount();
                int space = inFuel.isEmpty()
                        ? carried.getMaxStackSize()
                        : (inFuel.is(carried.getItem()) ? Math.max(0, inFuel.getMaxStackSize() - cur) : 0);
                int need = Math.min(pendingDepositRemaining, space);
                if (need > 0) {
                    int btn = carried.getCount() <= need ? 0 : 1;
                    int placedCount = btn == 0 ? carried.getCount() : 1;
                    Item carriedItem = carried.getItem();
                    controller.windowClick(menu.containerId, FUEL_SLOT, btn, ContainerInput.PICKUP, ctx.player());
                    pendingDepositRemaining = Math.max(0, pendingDepositRemaining - placedCount);
                    target.depositedFuelTicks += (long) placedCount * FuelCatalog.burnTicks(carriedItem);
                    clickCooldown = delay;
                    return TickResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
                }
            }
            pendingDepositSlot = -1;
            pendingDepositRemaining = 0;
            int returnSlot = findReturnSlotForStack(menu, carried);
            if (returnSlot >= 0) {
                controller.windowClick(menu.containerId, returnSlot, 0, ContainerInput.PICKUP, ctx.player());
                clickCooldown = delay;
                return TickResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
            }
            WorkstationSession.safeCloseMenu(ctx, controller);
            return TickResult.failed();
        }
        pendingDepositSlot = -1;
        pendingDepositRemaining = 0;

        // 2. Harvest result slot (2) — only count outputs on the FIRST click per result batch so
        //    failed full-inventory QUICK_MOVE retries never falsely inflate harvestedOutputs!
        ItemStack result = menu.getSlot(RESULT_SLOT).getItem();
        if (!result.isEmpty()) {
            target.extractFailures++;
            if (target.extractFailures > 10) {
                // Inventory likely full -> abort cleanly instead of infinitely clicking QUICK_MOVE
                WorkstationSession.safeCloseMenu(ctx, controller);
                return TickResult.failed();
            }
            if (target.extractFailures == 1) {
                harvestedOutputs += result.getCount();
            }
            controller.windowClick(menu.containerId, RESULT_SLOT, 0, ContainerInput.QUICK_MOVE, ctx.player());
            clickCooldown = delay;
            return TickResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
        }
        target.extractFailures = 0;

        // 3. Check remaining input in slot (0) and top up fuel if furnace went dark OR lacks fuel to finish
        ItemStack remIn = menu.getSlot(INGREDIENT_SLOT).getItem();
        if (!remIn.isEmpty()) {
            ItemStack inFuelSlot = menu.getSlot(FUEL_SLOT).getItem();
            long remainingNeededFuel = (long) remIn.getCount() * FuelCatalog.TICKS_PER_SMELTED_ITEM;
            long existingFuel = estimateExistingFurnaceFuelTicks(menu);
            boolean needsFuelTopUp = (!menu.isLit() && inFuelSlot.isEmpty())
                    || (inFuelSlot.isEmpty() && existingFuel < remainingNeededFuel);
            if (needsFuelTopUp) {
                Map<Item, Integer> playerFuel = snapshotMenuPlayerFuel(menu);
                long deficit = Math.max(FuelCatalog.TICKS_PER_SMELTED_ITEM, remainingNeededFuel - existingFuel);
                Map<Item, Integer> topUp = FuelCatalog.selectSingleSlotFuelForTicks(
                        playerFuel, deficit, inFuelSlot.isEmpty() ? null : inFuelSlot.getItem());
                if (topUp.isEmpty() && FuelCatalog.totalAvailableBurnTicks(playerFuel) >= FuelCatalog.TICKS_PER_SMELTED_ITEM) {
                    topUp = takeFallbackFuelUnit(playerFuel);
                }
                for (Map.Entry<Item, Integer> fe : topUp.entrySet()) {
                    if (!inFuelSlot.isEmpty() && !inFuelSlot.is(fe.getKey())) {
                        continue;
                    }
                    int invSlot = findExactItemInvSlot(menu, fe.getKey());
                    if (invSlot >= 0) {
                        beginThrottledTransfer(ctx, controller, menu, invSlot, FUEL_SLOT, fe.getValue());
                        clickCooldown = delay;
                        return TickResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
                    }
                }
                if (!menu.isLit() && inFuelSlot.isEmpty()) {
                    // No fuel remains to finish smelting -> retrieve unsmelted input and abort cleanly instead of polling forever!
                    abortedDueToNoFuel = true;
                    if (target.unlitExtractAttempts < 2) {
                        target.unlitExtractAttempts++;
                        controller.windowClick(menu.containerId, INGREDIENT_SLOT, 0, ContainerInput.QUICK_MOVE, ctx.player());
                        clickCooldown = delay;
                        return TickResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
                    }
                    target.holdsItems = false;
                    target.loaded = false;
                    activeFurnaces.remove(target.pos);
                    WorkstationSession.safeCloseMenu(ctx, controller);
                    return TickResult.failed();
                }
            }
            target.unlitExtractAttempts = 0;
            target.unlitPollTicks = 0;
            target.loadedInputCount = remIn.getCount();
            target.holdsItems = true;
            float burnFrac = Math.max(0.0f, Math.min(1.0f, menu.getBurnProgress()));
            int remainingTicksForCurrent = (int) Math.ceil((1.0f - burnFrac) * target.effectiveCookTicks);
            long totalRemainingTicks = remainingTicksForCurrent + (long) Math.max(0, remIn.getCount() - 1) * target.effectiveCookTicks;
            target.estimatedReadyTick = now + Math.max(10L, totalRemainingTicks);
            WorkstationSession.safeCloseMenu(ctx, controller);
            return TickResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
        }

        // Both slot 0 and slot 2 are empty -> furnace finished!
        target.holdsItems = false;
        target.loaded = false;
        activeFurnaces.remove(target.pos);
        WorkstationSession.safeCloseMenu(ctx, controller);
        if (abortedDueToNoFuel && activeFurnaces.isEmpty()) {
            phase = Phase.IDLE;
            return TickResult.failed();
        }
        return TickResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private List<FurnaceSlotInfo> discoverCompatibleFurnaces(
            IPlayerContext ctx,
            WorkstationSession session,
            int searchRadius,
            RecipeKind kind
    ) {
        List<FurnaceSlotInfo> result = new ArrayList<>();
        Set<BlockPos> seen = new HashSet<>();

        if (kind == RecipeKind.BLAST) {
            addFurnacePositions(ctx, session, WorkstationKind.BLAST_FURNACE, searchRadius, seen, result);
        } else if (kind == RecipeKind.SMOKE) {
            addFurnacePositions(ctx, session, WorkstationKind.SMOKER, searchRadius, seen, result);
        }
        addFurnacePositions(ctx, session, WorkstationKind.FURNACE, searchRadius, seen, result);
        return result;
    }

    private void addFurnacePositions(
            IPlayerContext ctx,
            WorkstationSession session,
            WorkstationKind wsKind,
            int searchRadius,
            Set<BlockPos> seen,
            List<FurnaceSlotInfo> out
    ) {
        for (BlockPos pos : session.findNearbyWorkstations(ctx, wsKind, searchRadius)) {
            if (!busyFurnaces.contains(pos) && !activeFurnaces.containsKey(pos) && seen.add(pos)) {
                out.add(new FurnaceSlotInfo(pos, wsKind));
            }
        }
    }

    private TrackedFurnace pickNextUnloadedFurnace() {
        for (TrackedFurnace tf : activeFurnaces.values()) {
            if (!tf.loaded) {
                return tf;
            }
        }
        return null;
    }

    private TrackedFurnace pickReadyFurnace(long now) {
        if (currentTargetPos != null) {
            TrackedFurnace cur = activeFurnaces.get(currentTargetPos);
            if (cur != null && cur.estimatedReadyTick <= now) {
                return cur;
            }
        }
        for (TrackedFurnace tf : activeFurnaces.values()) {
            if (tf.estimatedReadyTick <= now) {
                currentTargetPos = tf.pos;
                return tf;
            }
        }
        return null;
    }

    private static boolean hasAnyPortableFurnace(IPlayerContext ctx, RecipeKind kind) {
        return pickPortableFurnaceKind(ctx, kind) != null;
    }

    private static WorkstationKind pickPortableFurnaceKind(IPlayerContext ctx, RecipeKind kind) {
        if (kind == RecipeKind.BLAST && countInventoryItem(ctx, WorkstationKind.BLAST_FURNACE.item()) > 0) {
            return WorkstationKind.BLAST_FURNACE;
        }
        if (kind == RecipeKind.SMOKE && countInventoryItem(ctx, WorkstationKind.SMOKER.item()) > 0) {
            return WorkstationKind.SMOKER;
        }
        if (countInventoryItem(ctx, WorkstationKind.FURNACE.item()) > 0) {
            return WorkstationKind.FURNACE;
        }
        return null;
    }

    static boolean canUseQuickMoveForSlot(int toFurnaceSlot) {
        // Vanilla AbstractFurnaceMenu.quickMoveStack checks canSmelt() BEFORE isFuel(), so shift-clicking
        // dual input+fuel items (e.g., logs when smelting charcoal!) dumps them into INGREDIENT_SLOT (0)
        // instead of FUEL_SLOT (1). Never use QUICK_MOVE for FUEL_SLOT.
        return toFurnaceSlot == INGREDIENT_SLOT;
    }

    private void beginThrottledTransfer(
            IPlayerContext ctx,
            IPlayerController controller,
            AbstractFurnaceMenu menu,
            int fromInvSlot,
            int toFurnaceSlot,
            int countNeeded
    ) {
        ItemStack stack = menu.getSlot(fromInvSlot).getItem();
        if (stack.isEmpty() || countNeeded <= 0) {
            return;
        }
        int stackCountBefore = stack.getCount();
        if (canUseQuickMoveForSlot(toFurnaceSlot) && stackCountBefore <= countNeeded) {
            // Entire stack fits within needed share for INGREDIENT_SLOT -> single shift-click
            controller.windowClick(menu.containerId, fromInvSlot, 0, ContainerInput.QUICK_MOVE, ctx.player());
            pendingDepositSlot = -1;
            pendingDepositRemaining = 0;
            return;
        }
        // Snapshot stackCountBefore BEFORE windowClick, because PICKUP mutates the slot's ItemStack in place!
        controller.windowClick(menu.containerId, fromInvSlot, 0, ContainerInput.PICKUP, ctx.player());
        pendingDepositSlot = toFurnaceSlot;
        pendingDepositRemaining = Math.min(countNeeded, stackCountBefore);
    }

    private static int findReturnSlotForStack(AbstractFurnaceMenu menu, ItemStack stack) {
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

    private static long estimateExistingFurnaceFuelTicks(AbstractFurnaceMenu menu) {
        long ticks = 0L;
        ItemStack fuelStack = menu.getSlot(FUEL_SLOT).getItem();
        if (!fuelStack.isEmpty()) {
            ticks += (long) fuelStack.getCount() * FuelCatalog.burnTicks(fuelStack.getItem());
        }
        if (menu.isLit()) {
            // Conservative estimate for active flame: at least one partial item's worth scaled by lit progress
            ticks += Math.round(menu.getLitProgress() * FuelCatalog.TICKS_PER_SMELTED_ITEM);
        }
        return ticks;
    }

    private static int findMatchingInvSlot(AbstractFurnaceMenu menu, IngredientSpec spec, Item requiredSame) {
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

    private static int findExactItemInvSlot(AbstractFurnaceMenu menu, Item item) {
        int end = Math.min(PLAYER_INV_END, menu.slots.size());
        for (int i = PLAYER_INV_START; i < end; i++) {
            ItemStack s = menu.getSlot(i).getItem();
            if (!s.isEmpty() && s.is(item)) {
                return i;
            }
        }
        return -1;
    }

    private static Map<Item, Integer> snapshotMenuPlayerFuel(AbstractFurnaceMenu menu) {
        Map<Item, Integer> stock = new LinkedHashMap<>();
        int end = Math.min(PLAYER_INV_END, menu.slots.size());
        for (int i = PLAYER_INV_START; i < end; i++) {
            ItemStack s = menu.getSlot(i).getItem();
            if (!s.isEmpty() && FuelCatalog.isAutoSelectableFuel(s.getItem())) {
                stock.merge(s.getItem(), s.getCount(), Integer::sum);
            }
        }
        return stock;
    }

    private static Map<Item, Integer> snapshotInventoryCounts(IPlayerContext ctx) {
        Map<Item, Integer> counts = new LinkedHashMap<>();
        List<ItemStack> inv = ctx.player().getInventory().getNonEquipmentItems();
        for (int i = 0; i < Math.min(36, inv.size()); i++) {
            ItemStack s = inv.get(i);
            if (s != null && !s.isEmpty()) {
                counts.merge(s.getItem(), s.getCount(), Integer::sum);
            }
        }
        return counts;
    }

    private static int countInventoryItem(IPlayerContext ctx, Item item) {
        int total = 0;
        List<ItemStack> inv = ctx.player().getInventory().getNonEquipmentItems();
        for (int i = 0; i < Math.min(36, inv.size()); i++) {
            ItemStack s = inv.get(i);
            if (s != null && !s.isEmpty() && s.is(item)) {
                total += s.getCount();
            }
        }
        return total;
    }

    private static void deductFuel(Map<Item, Integer> pool, Map<Item, Integer> used) {
        for (Map.Entry<Item, Integer> e : used.entrySet()) {
            int cur = pool.getOrDefault(e.getKey(), 0);
            int next = cur - e.getValue();
            if (next <= 0) {
                pool.remove(e.getKey());
            } else {
                pool.put(e.getKey(), next);
            }
        }
    }

    private int countPendingInputForOtherFurnaces(TrackedFurnace current) {
        int pending = Math.max(0, remainingToSchedule);
        for (TrackedFurnace tf : activeFurnaces.values()) {
            if (tf != current && !tf.loaded) {
                pending += Math.max(0, tf.assignedInputCount);
            }
        }
        return pending;
    }

    private static Map<Item, Integer> excludeReservedRecipeInputs(
            Map<Item, Integer> stock,
            IngredientSpec inputSpec,
            int reserveCount
    ) {
        if (stock == null || stock.isEmpty() || inputSpec == null || reserveCount <= 0) {
            return stock == null ? Collections.emptyMap() : stock;
        }
        Map<Item, Integer> out = new LinkedHashMap<>();
        int remainingReserve = reserveCount;
        for (Map.Entry<Item, Integer> e : stock.entrySet()) {
            int count = e.getValue() != null ? e.getValue() : 0;
            if (count <= 0) {
                continue;
            }
            if (remainingReserve > 0 && inputSpec.accepts(e.getKey())) {
                int take = Math.min(count, remainingReserve);
                remainingReserve -= take;
                count -= take;
            }
            if (count > 0) {
                out.put(e.getKey(), count);
            }
        }
        return out;
    }

    private static int countFuelableFurnaces(Map<Item, Integer> availableFuel) {
        if (availableFuel == null || availableFuel.isEmpty()) {
            return 0;
        }
        int nonLogDiscrete = 0;
        long nonLogTicks = 0L;
        int allDiscrete = 0;
        long allTicks = 0L;
        for (Map.Entry<Item, Integer> e : availableFuel.entrySet()) {
            Item item = e.getKey();
            int count = e.getValue() != null ? e.getValue() : 0;
            if (count <= 0 || !FuelCatalog.isAutoSelectableFuel(item)) {
                continue;
            }
            int ticks = FuelCatalog.burnTicks(item);
            if (ticks <= 0) {
                continue;
            }
            int rank = FuelCatalog.fuelPreferenceRank(item);
            long contribution = (long) count * ticks;
            int units = ticks >= FuelCatalog.TICKS_PER_SMELTED_ITEM
                    ? count
                    : (int) (contribution / FuelCatalog.TICKS_PER_SMELTED_ITEM);
            allTicks += contribution;
            allDiscrete += units;
            if (rank < 100) { // exclude raw logs (rank 120) so a 2nd parallel furnace never burns raw logs at 4x waste!
                nonLogTicks += contribution;
                nonLogDiscrete += units;
            }
        }
        if (nonLogTicks >= FuelCatalog.TICKS_PER_SMELTED_ITEM) {
            return Math.min(nonLogDiscrete, (int) (nonLogTicks / FuelCatalog.TICKS_PER_SMELTED_ITEM));
        }
        return Math.min(allDiscrete, (int) (allTicks / FuelCatalog.TICKS_PER_SMELTED_ITEM));
    }

    private static Map<Item, Integer> takeFallbackFuelUnit(Map<Item, Integer> pool) {
        Item best = null;
        int bestRank = Integer.MAX_VALUE;
        for (Map.Entry<Item, Integer> e : pool.entrySet()) {
            if (e.getValue() <= 0) {
                continue;
            }
            int rank = FuelCatalog.fuelPreferenceRank(e.getKey());
            if (rank < bestRank) {
                bestRank = rank;
                best = e.getKey();
            }
        }
        if (best == null) {
            return Collections.emptyMap();
        }
        Map<Item, Integer> single = Collections.singletonMap(best, 1);
        deductFuel(pool, single);
        return single;
    }
}
