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

package baritone.process;

import baritone.Baritone;
import baritone.api.event.events.TickEvent;
import baritone.api.event.events.WorldEvent;
import baritone.api.event.listener.AbstractGameEventListener;
import baritone.api.process.ICraftProcess;
import baritone.api.process.PathingCommand;
import baritone.api.process.PathingCommandType;
import baritone.api.utils.IPlayerContext;
import baritone.process.craft.*;
import baritone.utils.BaritoneProcessHelper;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.AbstractFurnaceMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.CraftingMenu;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.inventory.StonecutterMenu;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

import java.util.*;

/**
 * Automated MC {@code 26.3} crafting, smelting, and stonecutting process.
 * <p>
 * Operates in two priority modes:
 * <ul>
 *     <li><b>Explicit mode ({@code #craft} / {@code #smelt}):</b> priority {@link #EXPLICIT_PRIORITY}
 *     ({@code -1.0}), {@code isTemporary() == false} — primary worker process.</li>
 *     <li><b>Autonomous hook mode ({@code autoCraftMissing} / {@code autoCraftTools}):</b> priority
 *     {@link #AUTONOMOUS_PRIORITY} ({@code -0.6}), {@code isTemporary() == true} — strictly below
 *     {@link SupplyProcess} ({@code -0.5}) and above primary workers ({@code -1.0}), emitting a single
 *     {@link PathingCommandType#CANCEL_AND_SET_GOAL} cleanup tick when finishing so resumed workers
 *     never inherit stale path segments.</li>
 * </ul>
 */
public final class CraftProcess extends BaritoneProcessHelper implements ICraftProcess, AbstractGameEventListener {

    public static final double EXPLICIT_PRIORITY = DEFAULT_PRIORITY;
    public static final double AUTONOMOUS_PRIORITY = -0.6;
    public static final int ITEM_FAILURE_COOLDOWN_TICKS = 600;
    private static final int MAX_STEP_RETRIES = 3;

    public enum Mode {
        IDLE,
        EXPLICIT_CRAFT,
        EXPLICIT_SMELT,
        AUTONOMOUS_MISSING,
        AUTONOMOUS_TOOL
    }

    private enum State {
        IDLE,
        ADVANCING_STEP,
        AWAITING_SUPPLY,
        EXECUTING_GATHER,
        PLACING_WORKSTATION,
        OPENING_WORKSTATION,
        EXECUTING_CRAFT,
        EXECUTING_STONECUT,
        EXECUTING_SMELT,
        RECLAIMING_WORKSTATIONS
    }

    private record TargetRequest(Item item, int count, boolean smeltMode, Boolean gatherOverride) {
    }

    private final WorkstationSession workstationSession = new WorkstationSession();
    private final CraftingDriver craftingDriver = new CraftingDriver();
    private final StonecutterDriver stonecutterDriver = new StonecutterDriver();
    private final FurnaceManager furnaceManager = new FurnaceManager();
    private final SupplyHandoff supplyHandoff = new SupplyHandoff();
    private final GatherPhase gatherPhase = new GatherPhase();
    private final ToolReplacementMonitor toolMonitor = new ToolReplacementMonitor();

    private final Map<Item, Long> itemFailureCooldownUntil = new HashMap<>();
    private final Deque<TargetRequest> pendingTargets = new ArrayDeque<>();

    private Mode mode = Mode.IDLE;
    private State state = State.IDLE;
    private TargetRequest currentRequest;
    private CraftPlan activePlan;
    private int currentStepIndex;
    private WorkstationKind requiredWorkstationKind;
    private BlockPos activeWorkstationPos;
    private int stepRetries;
    private boolean triedPortablePlacementThisStep;
    private boolean replannedWithoutStorage;

    private boolean needsSegmentCleanup;
    private boolean lastWasTemporary;
    private boolean wasInControl;
    private boolean deferWorkstationReclaim;
    private String lastFailureMessage;

    public CraftProcess(Baritone baritone) {
        super(baritone);
        if (baritone != null) {
            baritone.getGameEventHandler().registerEventListener(this);
        }
    }

    // -------------------------------------------------------------------------
    // IBaritoneProcess priority & lifecycle contract
    // -------------------------------------------------------------------------

    @Override
    public double priority() {
        return isAutonomousActiveOrCleaning() ? AUTONOMOUS_PRIORITY : EXPLICIT_PRIORITY;
    }

    @Override
    public boolean isTemporary() {
        return isAutonomousMode() || (mode == Mode.IDLE && lastWasTemporary);
    }

    @Override
    public boolean isActive() {
        return mode != Mode.IDLE || needsSegmentCleanup;
    }

    @Override
    public boolean isCrafting() {
        return mode != Mode.IDLE;
    }

    public Mode getMode() {
        return mode;
    }

    public ToolReplacementMonitor getToolReplacementMonitor() {
        return toolMonitor;
    }

    private boolean isAutonomousMode() {
        return mode == Mode.AUTONOMOUS_MISSING || mode == Mode.AUTONOMOUS_TOOL;
    }

    private boolean isAutonomousActiveOrCleaning() {
        return isAutonomousMode() || (mode == Mode.IDLE && needsSegmentCleanup && lastWasTemporary);
    }

    // -------------------------------------------------------------------------
    // Public ICraftProcess API
    // -------------------------------------------------------------------------

    @Override
    public boolean craft(Item item, int count, Boolean gatherOverride) {
        if (item == null || item == Items.AIR || count <= 0) {
            lastFailureMessage = "Invalid craft request";
            return false;
        }
        return startExplicitRequest(item, count, false, gatherOverride);
    }

    @Override
    public boolean smelt(Item itemOrInput, int count, Boolean gatherOverride) {
        if (itemOrInput == null || itemOrInput == Items.AIR || count <= 0) {
            lastFailureMessage = "Invalid smelt request";
            return false;
        }
        return startExplicitRequest(itemOrInput, count, true, gatherOverride);
    }

    @Override
    public boolean requestCraftMissing(Map<Item, Integer> missingItems) {
        if (missingItems == null || missingItems.isEmpty() || isCrafting()) {
            return false;
        }
        if (ctx == null || ctx.player() == null || ctx.world() == null) {
            return false;
        }
        long now = ctx.world().getGameTime();
        boolean effectiveGather = Baritone.settings().craftAutoGather.value;
        RecipePlanner planner = createLivePlanner();
        RecipePlanner.PlanContext planCtx = buildLivePlanContext(effectiveGather, true, null);

        List<TargetRequest> accepted = new ArrayList<>();
        CraftPlan firstPlan = null;
        TargetRequest firstReq = null;

        for (Map.Entry<Item, Integer> entry : missingItems.entrySet()) {
            Item item = entry.getKey();
            int count = entry.getValue() != null ? entry.getValue() : 0;
            if (item == null || item == Items.AIR || count <= 0) {
                continue;
            }
            if (isItemOnCooldown(item, now)) {
                continue;
            }
            if (firstPlan == null) {
                RecipePlanner.PlanResult res = planBestCraftableCount(planner, item, count, planCtx);
                if (res != null && res.isSuccess()) {
                    firstPlan = res.plan();
                    firstReq = new TargetRequest(item, res.plan().targetCount(), false, null);
                } else {
                    itemFailureCooldownUntil.put(item, now + ITEM_FAILURE_COOLDOWN_TICKS);
                }
            } else {
                accepted.add(new TargetRequest(item, count, false, null));
            }
        }

        if (firstPlan == null) {
            return false;
        }

        beginPlanExecution(Mode.AUTONOMOUS_MISSING, firstReq, firstPlan);
        pendingTargets.addAll(accepted);
        return true;
    }

    @Override
    public boolean requestAutonomousCraft(Item item, int count, boolean allowGather) {
        return requestAutonomousCraft(item, count, allowGather, false);
    }

    public boolean requestAutonomousCraft(Item item, int count, boolean allowGather, boolean deferReclaim) {
        if (item == null || item == Items.AIR || count <= 0 || isCrafting()) {
            return false;
        }
        if (ctx == null || ctx.player() == null || ctx.world() == null) {
            return false;
        }
        RecipePlanner planner = createLivePlanner();
        RecipePlanner.PlanContext planCtx = buildLivePlanContext(
                allowGather, Baritone.settings().autoSupply.value, null);
        RecipePlanner.PlanResult res = planner.planProduction(item, count, planCtx);
        if (!res.isSuccess()) {
            lastFailureMessage = res.missing().formatHumanReadable(!allowGather);
            return false;
        }
        WorkstationSession.safeCloseMenu(ctx, ctx.playerController());
        craftingDriver.reset();
        stonecutterDriver.reset();
        gatherPhase.reset();
        supplyHandoff.reset();
        pendingTargets.clear();
        TargetRequest req = new TargetRequest(item, count, false, allowGather);
        beginPlanExecution(Mode.AUTONOMOUS_MISSING, req, res.plan());
        this.deferWorkstationReclaim = deferReclaim;
        return true;
    }

    @Override
    public boolean requestAutonomousSmelt(Item itemOrInput, int count, boolean allowGather) {
        return requestAutonomousSmelt(itemOrInput, count, allowGather, false);
    }

    public boolean requestAutonomousSmelt(Item itemOrInput, int count, boolean allowGather, boolean deferReclaim) {
        if (itemOrInput == null || itemOrInput == Items.AIR || count <= 0 || isCrafting()) {
            return false;
        }
        if (ctx == null || ctx.player() == null || ctx.world() == null) {
            return false;
        }
        RecipePlanner planner = createLivePlanner();
        RecipePlanner.PlanContext planCtx = buildLivePlanContext(
                allowGather, Baritone.settings().autoSupply.value, itemOrInput);
        RecipePlanner.PlanResult res = planner.planSmelt(itemOrInput, count, planCtx);
        if (!res.isSuccess()) {
            lastFailureMessage = res.missing().formatHumanReadable(!allowGather);
            return false;
        }
        WorkstationSession.safeCloseMenu(ctx, ctx.playerController());
        craftingDriver.reset();
        stonecutterDriver.reset();
        gatherPhase.reset();
        supplyHandoff.reset();
        pendingTargets.clear();
        TargetRequest req = new TargetRequest(itemOrInput, count, true, allowGather);
        beginPlanExecution(Mode.AUTONOMOUS_MISSING, req, res.plan());
        this.deferWorkstationReclaim = deferReclaim;
        return true;
    }

    /**
     * Triggers autonomous reclamation of any previously placed portable workstations (e.g. after a
     * batched sequence of crafts/smelts completes).
     */
    public boolean requestReclaimPlacedWorkstations() {
        if (isCrafting() || !workstationSession.hasPlacedWorkstations()
                || ctx == null || ctx.player() == null || ctx.world() == null) {
            return false;
        }
        WorkstationSession.safeCloseMenu(ctx, ctx.playerController());
        this.mode = Mode.AUTONOMOUS_MISSING;
        this.currentRequest = null;
        this.activePlan = null;
        this.currentStepIndex = 0;
        this.needsSegmentCleanup = false;
        this.lastWasTemporary = true;
        this.deferWorkstationReclaim = false;
        this.lastFailureMessage = null;
        this.state = State.RECLAIMING_WORKSTATIONS;
        return true;
    }

    public String lastFailureMessage() {
        return lastFailureMessage;
    }

    public WorkstationSession workstationSession() {
        return workstationSession;
    }

    private static int effectiveClickDelayTicks() {
        int base = Math.max(1, Baritone.settings().craftClickDelayTicks.value);
        return Baritone.settings().humanMode.value ? Math.max(3, base) : base;
    }

    @Override
    public boolean requestToolReplacement(ToolKind kind) {
        if (kind == null || isCrafting()) {
            return false;
        }
        if (ctx == null || ctx.player() == null || ctx.world() == null) {
            return false;
        }
        long now = ctx.world().getGameTime();
        List<ItemStack> inv = ctx.player().getInventory().getNonEquipmentItems();
        int threshold = Baritone.settings().autoCraftToolDurabilityThreshold.value;
        String maxTier = Baritone.settings().autoCraftMaxToolTier.value;

        RecipePlanner planner = createLivePlanner();
        RecipePlanner.PlanContext baseCtx = buildLivePlanContext(Baritone.settings().craftAutoGather.value, true, null);

        Optional<ToolReplacementMonitor.PlannedTool> planned = toolMonitor.evaluateReplacement(
                kind, inv, planner, baseCtx, threshold, maxTier, now);
        if (planned.isEmpty()) {
            return false;
        }

        ToolReplacementMonitor.PlannedTool tool = planned.get();
        TargetRequest req = new TargetRequest(tool.toolItem(), 1, false, null);
        beginPlanExecution(Mode.AUTONOMOUS_TOOL, req, tool.plan());
        logDirect("Auto-crafting replacement " + itemPath(tool.toolItem()));
        return true;
    }

    /**
     * Throttled helper called by {@code MineProcess}, {@code FarmProcess}, and
     * {@code RealisticExplorerProcess} when {@code autoCraftTools} is enabled.
     */
    public boolean pollToolReplacement(ToolKind kind) {
        if (!Baritone.settings().autoCraftTools.value || kind == null || isCrafting()) {
            return false;
        }
        if (ctx == null || ctx.player() == null || ctx.world() == null) {
            return false;
        }
        long now = ctx.world().getGameTime();
        if (!toolMonitor.shouldPollNow(kind, now)) {
            return false;
        }
        return requestToolReplacement(kind);
    }

    /**
     * Throttled helper called by {@code BuilderProcess} when {@code autoCraftTools} is enabled,
     * checking carried pickaxes, shovels, and axes for low durability without healthy spares.
     */
    public boolean pollBuilderToolReplacement() {
        if (!Baritone.settings().autoCraftTools.value || isCrafting()) {
            return false;
        }
        if (ctx == null || ctx.player() == null || ctx.world() == null) {
            return false;
        }
        List<ItemStack> inv = ctx.player().getInventory().getNonEquipmentItems();
        int threshold = Baritone.settings().autoCraftToolDurabilityThreshold.value;
        Optional<ToolKind> lowKind = ToolReplacementMonitor.detectLowToolForBuilder(inv, threshold);
        return lowKind.isPresent() && pollToolReplacement(lowKind.get());
    }

    @Override
    public String statusSummary() {
        if (mode == Mode.IDLE) {
            return lastFailureMessage != null ? lastFailureMessage : "Idle";
        }
        if (state == State.RECLAIMING_WORKSTATIONS) {
            return "Reclaiming " + workstationSession.placedWorkstations().size() + " placed workstation(s)";
        }
        if (activePlan == null) {
            return mode.name().toLowerCase(Locale.ROOT);
        }
        int totalSteps = Math.max(1, activePlan.steps().size());
        int stepNum = Math.min(currentStepIndex + 1, totalSteps);
        String stepDesc = currentStepIndex < activePlan.steps().size()
                ? activePlan.steps().get(currentStepIndex).describe()
                : "Finishing " + activePlan.targetCount() + "x " + itemPath(activePlan.targetItem());
        StringBuilder sb = new StringBuilder();
        sb.append("step ").append(stepNum).append("/").append(totalSteps).append(": ").append(stepDesc);
        if (state == State.EXECUTING_SMELT && furnaceManager.hasActiveFurnaces()) {
            sb.append(" (").append(furnaceManager.activeFurnaceCount()).append(" active furnace(s), ")
                    .append(furnaceManager.phase().name().toLowerCase(Locale.ROOT)).append(")");
        }
        return sb.toString();
    }

    @Override
    public void cancel() {
        if (mode == Mode.IDLE) {
            finishAndCleanup(false);
            return;
        }
        boolean wasAuto = isAutonomousMode();
        if (ctx != null && ctx.player() != null) {
            WorkstationSession.safeCloseMenu(ctx, ctx.playerController());
        }
        if (baritone != null) {
            baritone.getInputOverrideHandler().clearAllKeys();
        }
        craftingDriver.reset();
        stonecutterDriver.reset();
        gatherPhase.reset();
        supplyHandoff.reset();
        pendingTargets.clear();

        if (Baritone.settings().craftPickupPlacedWorkstations.value
                && workstationSession.hasPlacedWorkstations()
                && state != State.RECLAIMING_WORKSTATIONS
                && ctx != null && ctx.player() != null && ctx.world() != null) {
            state = State.RECLAIMING_WORKSTATIONS;
            return;
        }
        finishAndCleanup(wasAuto);
    }

    @Override
    public void onLostControl() {
        // Explicit cancellation / takeover by another non-temporary process -> stop immediately
        finishAndCleanup(false);
        this.workstationSession.resetAll();
    }

    @Override
    public String displayName0() {
        if (needsSegmentCleanup && mode == Mode.IDLE) {
            return "Craft (cleanup)";
        }
        return "Craft (" + statusSummary() + ")";
    }

    // -------------------------------------------------------------------------
    // Event listeners: preemption detection & world unload cleanup
    // -------------------------------------------------------------------------

    @Override
    public void onTick(TickEvent event) {
        if (event.getType() != TickEvent.Type.IN || baritone == null || ctx == null || ctx.player() == null) {
            return;
        }
        boolean inControlNow = baritone.getPathingControlManager().mostRecentInControl().orElse(null) == this;
        if (wasInControl && !inControlNow && mode != Mode.IDLE) {
            onPreemptedByHigherPriority();
        }
        wasInControl = inControlNow;
    }

    @Override
    public void onWorldEvent(WorldEvent event) {
        resetForWorldUnload();
    }

    /**
     * Preemption contract: returns carried cursor stack, closes any crafting/furnace/stonecutter
     * screen, clears forced inputs, and resets transient open/place timers while preserving
     * tracked {@link WorkstationSession#placedWorkstations()} and loaded
     * {@link FurnaceManager} state across temporary preemptions.
     */
    private void onPreemptedByHigherPriority() {
        AbstractContainerMenu menu = ctx.player().containerMenu;
        if (menu != null) {
            if (!menu.getCarried().isEmpty() && ctx.playerController() != null) {
                int empty = WorkstationSession.findEmptyPlayerSlotInMenu(menu);
                if (empty >= 0) {
                    ctx.playerController().windowClick(menu.containerId, empty, 0, ContainerInput.PICKUP, ctx.player());
                }
            }
            if (menu instanceof CraftingMenu || menu instanceof AbstractFurnaceMenu || menu instanceof StonecutterMenu) {
                ctx.player().closeContainer();
            }
        }
        if (baritone != null) {
            baritone.getInputOverrideHandler().clearAllKeys();
        }
        workstationSession.resetTransientState();
    }

    // -------------------------------------------------------------------------
    // Main tick state machine
    // -------------------------------------------------------------------------

    @Override
    public PathingCommand onTick(boolean calcFailed, boolean isSafeToCancel) {
        if (needsSegmentCleanup) {
            if (!isSafeToCancel) {
                return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
            }
            needsSegmentCleanup = false;
            // Preserve lastWasTemporary so PathingControlManager.executeProcesses() (checked AFTER onTick)
            // and next tick's preTick() still see isTemporary() == true and NEVER cancel the resumed worker!
            return new PathingCommand(null, PathingCommandType.CANCEL_AND_SET_GOAL);
        }
        if (mode == Mode.IDLE || ctx == null || ctx.player() == null || ctx.world() == null) {
            return new PathingCommand(null, PathingCommandType.DEFER);
        }
        if (ctx.player().isDeadOrDying()) {
            finishAndCleanup(isAutonomousMode());
            workstationSession.resetAll();
            return new PathingCommand(null, PathingCommandType.DEFER);
        }

        switch (state) {
            case ADVANCING_STEP:
                return tickAdvanceStep();
            case AWAITING_SUPPLY:
                return tickAwaitingSupply();
            case EXECUTING_GATHER:
                return tickExecutingGather(calcFailed, isSafeToCancel);
            case PLACING_WORKSTATION:
                return tickPlacingWorkstation(isSafeToCancel);
            case OPENING_WORKSTATION:
                return tickOpeningWorkstation(isSafeToCancel);
            case EXECUTING_CRAFT:
                return tickExecutingCraft();
            case EXECUTING_STONECUT:
                return tickExecutingStonecut();
            case EXECUTING_SMELT:
                return tickExecutingSmelt(isSafeToCancel);
            case RECLAIMING_WORKSTATIONS:
                return tickReclaimingWorkstations(isSafeToCancel);
            case IDLE:
            default:
                finishAndCleanup(isAutonomousMode());
                return new PathingCommand(null, PathingCommandType.DEFER);
        }
    }

    private PathingCommand tickAdvanceStep() {
        if (activePlan == null || currentStepIndex >= activePlan.steps().size()) {
            return handlePlanCompleted();
        }

        CraftStep step = activePlan.steps().get(currentStepIndex);
        stepRetries = 0;
        triedPortablePlacementThisStep = false;

        switch (step.type()) {
            case RESTOCK:
                WorkstationSession.safeCloseMenu(ctx, ctx.playerController());
                if (supplyHandoff.beginRestock(baritone, ctx, step.restockItems())) {
                    state = State.AWAITING_SUPPLY;
                    return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
                }
                return replanWithoutStorageOrAbort();

            case GATHER:
                WorkstationSession.safeCloseMenu(ctx, ctx.playerController());
                int baseline = GatherPhase.countInventoryItem(ctx, step.gatherTargetItem());
                gatherPhase.start(step, baseline, ctx.world().getGameTime());
                state = State.EXECUTING_GATHER;
                return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);

            case CRAFT_2X2:
                AbstractContainerMenu menu = ctx.player().containerMenu;
                if (!(menu instanceof InventoryMenu) && !(menu instanceof CraftingMenu)) {
                    WorkstationSession.safeCloseMenu(ctx, ctx.playerController());
                }
                craftingDriver.start(step.recipe(), step.batches());
                state = State.EXECUTING_CRAFT;
                return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);

            case CRAFT_3X3:
                requiredWorkstationKind = WorkstationKind.CRAFTING_TABLE;
                craftingDriver.start(step.recipe(), step.batches());
                if (ctx.player().containerMenu instanceof CraftingMenu) {
                    state = State.EXECUTING_CRAFT;
                    return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
                }
                return beginWorkstationAcquisition(WorkstationKind.CRAFTING_TABLE);

            case STONECUT:
                requiredWorkstationKind = WorkstationKind.STONECUTTER;
                stonecutterDriver.start(step.recipe(), step.batches());
                if (ctx.player().containerMenu instanceof StonecutterMenu) {
                    state = State.EXECUTING_STONECUT;
                    return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
                }
                return beginWorkstationAcquisition(WorkstationKind.STONECUTTER);

            case SMELT:
                WorkstationSession.safeCloseMenu(ctx, ctx.playerController());
                furnaceManager.start(step.recipe(), step.totalOutputCount());
                state = State.EXECUTING_SMELT;
                return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);

            default:
                return abortPlan("Unsupported craft step: " + step.type());
        }
    }

    private PathingCommand tickAwaitingSupply() {
        SupplyHandoff.Status status = supplyHandoff.pollCompletion(baritone, ctx);
        if (status == SupplyHandoff.Status.WAITING) {
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        if (status == SupplyHandoff.Status.SATISFIED) {
            currentStepIndex++;
            state = State.ADVANCING_STEP;
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        return replanWithoutStorageOrAbort();
    }

    private PathingCommand tickExecutingGather(boolean calcFailed, boolean isSafeToCancel) {
        GatherPhase.TickResult res = gatherPhase.tick(
                baritone,
                ctx,
                calcFailed,
                isSafeToCancel,
                Baritone.settings().craftGatherTimeoutSeconds.value
        );
        if (res.status() == GatherPhase.Status.DONE) {
            gatherPhase.reset();
            currentStepIndex++;
            state = State.ADVANCING_STEP;
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        if (res.status() == GatherPhase.Status.FAILED) {
            Item failedItem = gatherPhase.targetItem();
            gatherPhase.reset();
            return abortPlan("Failed to gather " + itemPath(failedItem));
        }
        return res.command();
    }

    private PathingCommand beginWorkstationAcquisition(WorkstationKind kind) {
        List<BlockPos> nearby = workstationSession.findNearbyWorkstations(
                ctx, kind, Baritone.settings().craftWorkstationSearchRadius.value);
        BlockPos nearest = nearby.isEmpty() ? null : nearby.get(0);
        boolean allowPlace = Baritone.settings().craftAllowPlaceWorkstations.value;
        boolean hasPortable = GatherPhase.countInventoryItem(ctx, kind.item()) > 0;
        if (!triedPortablePlacementThisStep
                && WorkstationSession.shouldPreferPlacingPortableWorkstation(
                        allowPlace, hasPortable, ctx.playerFeet(), nearest)) {
            triedPortablePlacementThisStep = true;
            activeWorkstationPos = null;
            state = State.PLACING_WORKSTATION;
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        if (nearest != null) {
            activeWorkstationPos = nearest;
            state = State.OPENING_WORKSTATION;
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        if (allowPlace && hasPortable && !triedPortablePlacementThisStep) {
            triedPortablePlacementThisStep = true;
            activeWorkstationPos = null;
            state = State.PLACING_WORKSTATION;
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        return abortPlan("No reachable " + itemPath(kind.item()) + " available");
    }

    private PathingCommand tickPlacingWorkstation(boolean isSafeToCancel) {
        WorkstationSession.StepResult res = workstationSession.tickPlaceWorkstation(
                baritone, ctx, requiredWorkstationKind, isSafeToCancel);
        if (res.status() == WorkstationSession.Status.READY) {
            activeWorkstationPos = res.pos();
            state = State.OPENING_WORKSTATION;
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        if (res.status() == WorkstationSession.Status.FAILED) {
            List<BlockPos> nearby = workstationSession.findNearbyWorkstations(
                    ctx, requiredWorkstationKind, Baritone.settings().craftWorkstationSearchRadius.value);
            if (!nearby.isEmpty()) {
                activeWorkstationPos = nearby.get(0);
                state = State.OPENING_WORKSTATION;
                return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
            }
            return abortPlan("Could not place " + itemPath(requiredWorkstationKind.item()));
        }
        return res.command();
    }

    private PathingCommand tickOpeningWorkstation(boolean isSafeToCancel) {
        if (requiredWorkstationKind == null) {
            return abortPlan("Lost required workstation kind");
        }
        if (activeWorkstationPos == null
                || workstationSession.isBlacklisted(activeWorkstationPos)
                || !ctx.world().getBlockState(activeWorkstationPos).is(requiredWorkstationKind.block())) {
            stepRetries++;
            if (stepRetries > MAX_STEP_RETRIES) {
                return abortPlan("Unable to open " + itemPath(requiredWorkstationKind.item()));
            }
            return beginWorkstationAcquisition(requiredWorkstationKind);
        }

        Class<? extends AbstractContainerMenu> expectedMenu = requiredWorkstationKind == WorkstationKind.STONECUTTER
                ? StonecutterMenu.class
                : CraftingMenu.class;
        WorkstationSession.StepResult res = workstationSession.tickEnsureOpen(
                baritone, ctx, activeWorkstationPos, expectedMenu, isSafeToCancel);
        if (res.status() == WorkstationSession.Status.READY) {
            state = requiredWorkstationKind == WorkstationKind.STONECUTTER
                    ? State.EXECUTING_STONECUT
                    : State.EXECUTING_CRAFT;
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        if (res.status() == WorkstationSession.Status.FAILED) {
            activeWorkstationPos = null;
            stepRetries++;
            if (stepRetries > MAX_STEP_RETRIES) {
                return abortPlan("Timed out opening " + itemPath(requiredWorkstationKind.item()));
            }
            return beginWorkstationAcquisition(requiredWorkstationKind);
        }
        return res.command();
    }

    private PathingCommand tickExecutingCraft() {
        if (activePlan == null || currentStepIndex >= activePlan.steps().size()) {
            state = State.ADVANCING_STEP;
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        CraftStep step = activePlan.steps().get(currentStepIndex);
        AbstractContainerMenu menu = ctx.player().containerMenu;

        if (step.type() == CraftStep.Type.CRAFT_3X3) {
            if (!(menu instanceof CraftingMenu)) {
                // Re-open cleanly if a temporary preemption (AutoEat/SafetyRetreat) closed the screen
                requiredWorkstationKind = WorkstationKind.CRAFTING_TABLE;
                state = State.OPENING_WORKSTATION;
                return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
            }
        } else if (!(menu instanceof InventoryMenu) && !(menu instanceof CraftingMenu)) {
            WorkstationSession.safeCloseMenu(ctx, ctx.playerController());
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        CraftingDriver.Status status = craftingDriver.tick(
                ctx,
                ctx.playerController(),
                menu,
                effectiveClickDelayTicks(),
                Baritone.settings().craftUseRecipeBookFastPath.value
        );
        if (status == CraftingDriver.Status.DONE) {
            craftingDriver.reset();
            currentStepIndex++;
            if (!nextStepReusesCraftingMenu()) {
                WorkstationSession.safeCloseMenu(ctx, ctx.playerController());
            }
            state = State.ADVANCING_STEP;
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        if (status == CraftingDriver.Status.FAILED) {
            String reason = craftingDriver.lastFailureReason();
            WorkstationSession.safeCloseMenu(ctx, ctx.playerController());
            craftingDriver.reset();
            String suffix = (reason != null && !reason.isEmpty()) ? (" (" + reason + ")") : "";
            return abortPlan("Crafting failed for " + itemPath(step.recipe().output()) + suffix);
        }
        return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
    }

    private PathingCommand tickExecutingStonecut() {
        AbstractContainerMenu menu = ctx.player().containerMenu;
        if (!(menu instanceof StonecutterMenu stonecutterMenu)) {
            requiredWorkstationKind = WorkstationKind.STONECUTTER;
            state = State.OPENING_WORKSTATION;
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        StonecutterDriver.Status status = stonecutterDriver.tick(
                ctx,
                ctx.playerController(),
                stonecutterMenu,
                effectiveClickDelayTicks()
        );
        if (status == StonecutterDriver.Status.DONE) {
            stonecutterDriver.reset();
            currentStepIndex++;
            if (!nextStepReusesStonecutterMenu()) {
                WorkstationSession.safeCloseMenu(ctx, ctx.playerController());
            }
            state = State.ADVANCING_STEP;
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        if (status == StonecutterDriver.Status.FAILED) {
            WorkstationSession.safeCloseMenu(ctx, ctx.playerController());
            stonecutterDriver.reset();
            return abortPlan("Stonecutting failed");
        }
        return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
    }

    private PathingCommand tickExecutingSmelt(boolean isSafeToCancel) {
        FurnaceManager.TickResult res = furnaceManager.tick(
                baritone,
                ctx,
                workstationSession,
                Baritone.settings().craftWorkstationSearchRadius.value,
                Baritone.settings().craftMaxParallelFurnaces.value,
                Baritone.settings().craftAllowPlaceWorkstations.value,
                effectiveClickDelayTicks(),
                isSafeToCancel
        );
        if (res.status() == FurnaceManager.Status.DONE) {
            furnaceManager.reset();
            currentStepIndex++;
            state = State.ADVANCING_STEP;
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        if (res.status() == FurnaceManager.Status.FAILED) {
            WorkstationSession.safeCloseMenu(ctx, ctx.playerController());
            return abortPlan("Smelting failed");
        }
        return res.command();
    }

    private PathingCommand tickReclaimingWorkstations(boolean isSafeToCancel) {
        WorkstationSession.StepResult res = workstationSession.tickReclaimPlaced(
                baritone,
                ctx,
                furnaceManager.furnacesHoldingItems(),
                isSafeToCancel,
                this::logDirect
        );
        if (res.status() == WorkstationSession.Status.DONE || res.status() == WorkstationSession.Status.FAILED) {
            boolean wasAuto = isAutonomousMode();
            finishAndCleanup(wasAuto);
            if (needsSegmentCleanup) {
                if (!isSafeToCancel) {
                    return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
                }
                needsSegmentCleanup = false;
                return new PathingCommand(null, PathingCommandType.CANCEL_AND_SET_GOAL);
            }
            return new PathingCommand(null, PathingCommandType.DEFER);
        }
        return res.command();
    }

    // -------------------------------------------------------------------------
    // Plan setup, completion, replanning & cleanup helpers
    // -------------------------------------------------------------------------

    private boolean startExplicitRequest(Item item, int count, boolean smeltMode, Boolean gatherOverride) {
        if (ctx == null || ctx.player() == null || ctx.world() == null) {
            lastFailureMessage = "Cannot plan while not in a world";
            return false;
        }
        boolean effectiveGather = GatherPhase.isEffectiveGatherEnabled(
                gatherOverride, Baritone.settings().craftAutoGather.value);
        RecipePlanner planner = createLivePlanner();
        RecipePlanner.PlanContext planCtx = buildLivePlanContext(
                effectiveGather, Baritone.settings().autoSupply.value, smeltMode ? item : null);

        RecipePlanner.PlanResult res = smeltMode
                ? planner.planSmelt(item, count, planCtx)
                : planner.planProduction(item, count, planCtx);

        if (!res.isSuccess()) {
            lastFailureMessage = res.missing().formatHumanReadable(!effectiveGather);
            return false;
        }

        // Clean up any previous in-flight task while preserving placed workstations for reuse
        WorkstationSession.safeCloseMenu(ctx, ctx.playerController());
        craftingDriver.reset();
        stonecutterDriver.reset();
        gatherPhase.reset();
        supplyHandoff.reset();
        pendingTargets.clear();

        TargetRequest req = new TargetRequest(item, count, smeltMode, gatherOverride);
        beginPlanExecution(smeltMode ? Mode.EXPLICIT_SMELT : Mode.EXPLICIT_CRAFT, req, res.plan());
        return true;
    }

    private void beginPlanExecution(Mode newMode, TargetRequest req, CraftPlan plan) {
        this.mode = newMode;
        this.currentRequest = req;
        this.activePlan = plan;
        this.currentStepIndex = 0;
        this.requiredWorkstationKind = null;
        this.activeWorkstationPos = null;
        this.stepRetries = 0;
        this.triedPortablePlacementThisStep = false;
        this.replannedWithoutStorage = false;
        this.needsSegmentCleanup = false;
        this.lastWasTemporary = isAutonomousMode();
        this.deferWorkstationReclaim = false;
        this.lastFailureMessage = null;
        this.state = State.ADVANCING_STEP;
    }

    private PathingCommand handlePlanCompleted() {
        WorkstationSession.safeCloseMenu(ctx, ctx.playerController());
        CraftPlan finished = activePlan;

        // If autonomous missing-material batch has additional queued items, attempt next one
        while (!pendingTargets.isEmpty()) {
            TargetRequest next = pendingTargets.pollFirst();
            long now = ctx.world().getGameTime();
            if (isItemOnCooldown(next.item(), now)) {
                continue;
            }
            RecipePlanner planner = createLivePlanner();
            RecipePlanner.PlanContext planCtx = buildLivePlanContext(
                    Baritone.settings().craftAutoGather.value, Baritone.settings().autoSupply.value, null);
            RecipePlanner.PlanResult res = planBestCraftableCount(planner, next.item(), next.count(), planCtx);
            if (res != null && res.isSuccess()) {
                this.currentRequest = new TargetRequest(next.item(), res.plan().targetCount(), false, null);
                this.activePlan = res.plan();
                this.currentStepIndex = 0;
                this.replannedWithoutStorage = false;
                this.state = State.ADVANCING_STEP;
                return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
            }
            itemFailureCooldownUntil.put(next.item(), now + ITEM_FAILURE_COOLDOWN_TICKS);
        }

        if (!isAutonomousMode() && finished != null) {
            logDirect("Finished " + finished.targetCount() + "x " + itemPath(finished.targetItem()));
        }

        if (!deferWorkstationReclaim
                && Baritone.settings().craftPickupPlacedWorkstations.value
                && workstationSession.hasPlacedWorkstations()) {
            state = State.RECLAIMING_WORKSTATIONS;
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        boolean wasAuto = isAutonomousMode();
        finishAndCleanup(wasAuto);
        if (needsSegmentCleanup) {
            // Defer segment cancellation to next onTick where isSafeToCancel is checked
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        return new PathingCommand(null, PathingCommandType.DEFER);
    }

    private PathingCommand replanWithoutStorageOrAbort() {
        if (replannedWithoutStorage || currentRequest == null) {
            return abortPlan("Storage restock came up short");
        }
        replannedWithoutStorage = true;
        boolean effectiveGather = GatherPhase.isEffectiveGatherEnabled(
                currentRequest.gatherOverride(), Baritone.settings().craftAutoGather.value);
        RecipePlanner planner = createLivePlanner();
        RecipePlanner.PlanContext retryCtx = buildLivePlanContext(
                effectiveGather, false, currentRequest.smeltMode() ? currentRequest.item() : null);

        RecipePlanner.PlanResult res = currentRequest.smeltMode()
                ? planner.planSmelt(currentRequest.item(), currentRequest.count(), retryCtx)
                : planner.planProduction(currentRequest.item(), currentRequest.count(), retryCtx);
        if (res.isSuccess()) {
            this.activePlan = res.plan();
            this.currentStepIndex = 0;
            this.state = State.ADVANCING_STEP;
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        lastFailureMessage = res.missing().formatHumanReadable(!effectiveGather);
        return abortPlan(lastFailureMessage);
    }

    private PathingCommand abortPlan(String message) {
        if (ctx != null && ctx.player() != null) {
            WorkstationSession.safeCloseMenu(ctx, ctx.playerController());
        }
        if (baritone != null) {
            baritone.getInputOverrideHandler().clearAllKeys();
        }
        lastFailureMessage = message;
        if (isAutonomousMode() && currentRequest != null && ctx != null && ctx.world() != null) {
            long now = ctx.world().getGameTime();
            itemFailureCooldownUntil.put(currentRequest.item(), now + ITEM_FAILURE_COOLDOWN_TICKS);
            if (mode == Mode.AUTONOMOUS_TOOL) {
                toolMonitor.recordFailure(ToolReplacementMonitor.toolKindOf(currentRequest.item()), now);
            }
        }
        if (!isAutonomousMode() && message != null && !message.isEmpty()) {
            logDirect(message);
        }
        craftingDriver.reset();
        stonecutterDriver.reset();
        gatherPhase.reset();
        supplyHandoff.reset();
        pendingTargets.clear();

        if (Baritone.settings().craftPickupPlacedWorkstations.value
                && workstationSession.hasPlacedWorkstations()
                && state != State.RECLAIMING_WORKSTATIONS
                && ctx != null && ctx.player() != null && ctx.world() != null) {
            state = State.RECLAIMING_WORKSTATIONS;
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        boolean wasAuto = isAutonomousMode();
        finishAndCleanup(wasAuto);
        if (needsSegmentCleanup) {
            // Defer segment cancellation to next onTick where isSafeToCancel is checked
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        return new PathingCommand(null, PathingCommandType.DEFER);
    }

    private void finishAndCleanup(boolean cancelTempSegment) {
        if (ctx != null && ctx.player() != null) {
            WorkstationSession.safeCloseMenu(ctx, ctx.playerController());
        }
        if (baritone != null) {
            baritone.getInputOverrideHandler().clearAllKeys();
        }
        boolean wasAuto = isAutonomousMode();
        this.mode = Mode.IDLE;
        this.state = State.IDLE;
        this.currentRequest = null;
        this.activePlan = null;
        this.currentStepIndex = 0;
        this.requiredWorkstationKind = null;
        this.activeWorkstationPos = null;
        this.stepRetries = 0;
        this.triedPortablePlacementThisStep = false;
        this.replannedWithoutStorage = false;
        this.pendingTargets.clear();
        this.craftingDriver.reset();
        this.stonecutterDriver.reset();
        this.furnaceManager.reset();
        this.gatherPhase.reset();
        this.supplyHandoff.reset();
        this.workstationSession.resetTransientState();
        this.wasInControl = false;
        this.deferWorkstationReclaim = false;
        this.lastWasTemporary = wasAuto && cancelTempSegment;
        this.needsSegmentCleanup = wasAuto && cancelTempSegment;
    }

    private void resetForWorldUnload() {
        finishAndCleanup(false);
        this.furnaceManager.reset();
        this.workstationSession.resetAll();
        this.toolMonitor.reset();
        this.itemFailureCooldownUntil.clear();
        this.lastFailureMessage = null;
    }

    private boolean nextStepReusesCraftingMenu() {
        if (activePlan == null || currentStepIndex >= activePlan.steps().size()) {
            return false;
        }
        CraftStep.Type next = activePlan.steps().get(currentStepIndex).type();
        return next == CraftStep.Type.CRAFT_3X3 || next == CraftStep.Type.CRAFT_2X2;
    }

    private boolean nextStepReusesStonecutterMenu() {
        if (activePlan == null || currentStepIndex >= activePlan.steps().size()) {
            return false;
        }
        return activePlan.steps().get(currentStepIndex).type() == CraftStep.Type.STONECUT;
    }

    private boolean isItemOnCooldown(Item item, long now) {
        Long until = itemFailureCooldownUntil.get(item);
        return until != null && now < until;
    }

    private RecipePlanner createLivePlanner() {
        RecipeCatalog base = RecipeCatalog.getInstance();
        RecipeCatalog catalog = ctx.world() instanceof ClientLevel clientLevel
                ? base.overlayLiveBook(ctx.player(), clientLevel)
                : base;
        return new RecipePlanner(catalog);
    }

    private RecipePlanner.PlanContext buildLivePlanContext(
            boolean allowGather,
            boolean allowStorage,
            Item explicitSmeltInput
    ) {
        List<ItemStack> inv = ctx.player().getInventory().getNonEquipmentItems();
        Map<Item, Integer> invStock = snapshotInventoryStock(inv, explicitSmeltInput);
        Map<Item, Integer> storageStock = allowStorage
                ? SupplyHandoff.queryStorageStock(baritone, ctx)
                : Collections.emptyMap();
        EnumSet<WorkstationKind> nearby = workstationSession.scanNearbyWorkstationKinds(
                ctx, Baritone.settings().craftWorkstationSearchRadius.value);
        ToolTier bestPickaxe = ToolTier.bestPickaxeTier(inv);

        return RecipePlanner.PlanContext.builder()
                .inventory(invStock)
                .storage(storageStock)
                .nearbyWorkstations(nearby)
                .allowPlaceWorkstations(Baritone.settings().craftAllowPlaceWorkstations.value)
                .allowGather(allowGather)
                .allowStorage(allowStorage && !storageStock.isEmpty())
                .bestAvailablePickaxeTier(bestPickaxe)
                .gatherSources(GatherSourceRegistry.INSTANCE)
                .build();
    }

    /**
     * Snapshots usable player inventory counts while protecting equipped-style tools, swords, and
     * armor from being melted down as crafting/smelting fodder (unless explicitly named as a
     * {@code #smelt} input).
     */
    public static Map<Item, Integer> snapshotInventoryStock(List<ItemStack> inventory, Item explicitSmeltInput) {
        Map<Item, Integer> stock = new LinkedHashMap<>();
        if (inventory == null) {
            return stock;
        }
        int limit = Math.min(36, inventory.size());
        for (int i = 0; i < limit; i++) {
            ItemStack s = inventory.get(i);
            if (s == null || s.isEmpty()) {
                continue;
            }
            Item item = s.getItem();
            if (item != explicitSmeltInput && ToolReplacementMonitor.isProtectedEquipment(s)) {
                continue;
            }
            stock.merge(item, s.getCount(), Integer::sum);
        }
        return stock;
    }

    private static RecipePlanner.PlanResult planBestCraftableCount(
            RecipePlanner planner,
            Item item,
            int desiredCount,
            RecipePlanner.PlanContext planCtx
    ) {
        RecipePlanner.PlanResult full = planner.planProduction(item, desiredCount, planCtx);
        if (full.isSuccess() || desiredCount <= 1) {
            return full;
        }
        RecipePlanner.PlanResult one = planner.planProduction(item, 1, planCtx);
        if (!one.isSuccess()) {
            return one;
        }
        // Binary search largest craftable partial count in [1, desiredCount - 1]
        int lo = 1;
        int hi = desiredCount - 1;
        RecipePlanner.PlanResult best = one;
        while (lo <= hi) {
            int mid = lo + ((hi - lo) >>> 1);
            RecipePlanner.PlanResult probe = planner.planProduction(item, mid, planCtx);
            if (probe.isSuccess()) {
                best = probe;
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }
        return best;
    }

    private static String itemPath(Item item) {
        return item == null ? "unknown" : BuiltInRegistries.ITEM.getKey(item).getPath();
    }

    // -------------------------------------------------------------------------
    // Package-private / test helpers for verifying priority & cleanup contracts
    // -------------------------------------------------------------------------

    /**
     * Activates a pre-built plan in the requested {@link Mode} for headless priority and cleanup
     * verification without requiring a live {@code LocalPlayer} or world.
     */
    public void activatePlanForTest(Mode testMode, CraftPlan plan) {
        Objects.requireNonNull(testMode, "testMode");
        Objects.requireNonNull(plan, "plan");
        beginPlanExecution(testMode, new TargetRequest(plan.targetItem(), plan.targetCount(),
                testMode == Mode.EXPLICIT_SMELT, null), plan);
    }

    /**
     * Completes the current test plan, triggering the temporary segment-cleanup contract when in
     * autonomous ({@code -0.6}) mode.
     */
    public void completeForTest() {
        finishAndCleanup(isAutonomousMode());
    }
}
