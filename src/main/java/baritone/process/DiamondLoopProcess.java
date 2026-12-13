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
import baritone.api.Settings;
import baritone.api.event.events.TickEvent;
import baritone.api.event.events.WorldEvent;
import baritone.api.event.listener.AbstractGameEventListener;
import baritone.api.pathing.goals.Goal;
import baritone.api.pathing.goals.GoalBlock;
import baritone.api.pathing.goals.GoalComposite;
import baritone.api.pathing.goals.GoalNear;
import baritone.api.pathing.goals.GoalTwoBlocks;
import baritone.api.process.IDiamondLoopProcess;
import baritone.api.process.PathingCommand;
import baritone.api.process.PathingCommandType;
import baritone.api.utils.BetterBlockPos;
import baritone.api.utils.Rotation;
import baritone.api.utils.RotationUtils;
import baritone.api.utils.input.Input;
import baritone.command.defaults.HumanCommand;
import baritone.pathing.movement.CalculationContext;
import baritone.pathing.movement.MovementHelper;
import baritone.process.combat.ArmorAndTotemEvaluator;
import baritone.process.combat.BallisticsSolver;
import baritone.process.combat.CombatExecutor;
import baritone.process.combat.WeaponSelector;
import baritone.process.craft.WorkstationSession;
import baritone.process.diamond.DiamondLoopPlanner;
import baritone.process.diamond.DiamondLoopPlanner.ActionType;
import baritone.process.diamond.DiamondLoopPlanner.Config;
import baritone.process.diamond.DiamondLoopPlanner.Directive;
import baritone.process.diamond.DiamondLoopPlanner.WorldContext;
import baritone.process.diamond.HumanResourceScanner;
import baritone.process.diamond.InventoryJunkManager;
import baritone.process.diamond.SafeBranchMineController;
import baritone.process.diamond.SurvivalInventorySnapshot;
import baritone.process.explorer.NaturalTerrainCalculationContext;
import baritone.process.explorer.SurfaceRoamStrategy;
import baritone.process.explorer.VisibleVeinMiner;
import baritone.utils.BaritoneProcessHelper;
import baritone.utils.BlockStateInterface;
import baritone.utils.PathingCommandContext;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.SweetBerryBushBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import java.util.*;

/**
 * Self-sustained, 100% {@code #human}-mode-compatible continuous diamond mining loop process
 * ({@code #diamondloop}, priority {@link #DEFAULT_PRIORITY} {@code -1.0}, {@code isTemporary = false}).
 * <p>
 * Composes Baritone's existing temporary survival and automation layers cleanly:
 * <ul>
 *     <li>{@code SafetyRetreatProcess} ({@code -0.1}) — Warden/Creaking/low-HP escape</li>
 *     <li>{@code CombatProcess} ({@code -0.15}) — non-disruptive PvE self-defense with shield &amp; kiting</li>
 *     <li>{@code AutoEatProcess} ({@code -0.2}) — safe food consumption &amp; healing</li>
 *     <li>{@code AutoTorchProcess} ({@code -0.3}) — automatic underground lighting</li>
 *     <li>{@code CraftProcess} ({@code -0.6} autonomous temporary mode, {@code allowGather = false}) —
 *     crafting, smelting, and portable workstation reclamation</li>
 *     <li>{@code SurvivalGearBehavior} (passive) — auto-armor &amp; offhand shield/totem prep</li>
 * </ul>
 * All resource discovery (trees, stone, passive food animals, crops, iron, coal, diamonds) uses
 * strict {@link baritone.behavior.human.HumanVision} (exposed faces, FOV, light, line-of-sight,
 * reaction delay) and kinematic slew-rate client camera movement.
 */
public final class DiamondLoopProcess extends BaritoneProcessHelper implements IDiamondLoopProcess, AbstractGameEventListener {

    private static final long CRAFT_FAILURE_COOLDOWN_TICKS = 140L;
    private static final int LOOK_SCAN_STEP_TICKS = 14;
    private static final int LOOK_SCAN_STEPS = 4;
    private static final int JUNK_DROP_INTERVAL_TICKS = 4;
    private static final int MAX_JUNK_DROPS_PER_SWEEP = 12;
    private static final int FOOD_SEARCH_TIMEOUT_TICKS = 3600;
    private static final long FOOD_EXHAUSTED_COOLDOWN_TICKS = 6000L;
    private static final int WOOD_SEARCH_TIMEOUT_TICKS = 3600;
    private static final long WOOD_EXHAUSTED_COOLDOWN_TICKS = 1200L;

    private static final Set<Item> VALUABLE_UNDERGROUND_DROPS = Set.of(
            Items.DIAMOND, Items.RAW_IRON, Items.COAL, Items.EMERALD, Items.RAW_GOLD
    );

    private static final Set<Item> FOOD_DROPS = Set.of(
            Items.BEEF, Items.COOKED_BEEF, Items.PORKCHOP, Items.COOKED_PORKCHOP,
            Items.MUTTON, Items.COOKED_MUTTON, Items.CHICKEN, Items.COOKED_CHICKEN,
            Items.RABBIT, Items.COOKED_RABBIT, Items.COD, Items.SALMON,
            Items.APPLE, Items.SWEET_BERRIES, Items.MELON_SLICE, Items.BREAD,
            Items.CARROT, Items.POTATO, Items.BAKED_POTATO, Items.WHEAT, Items.HAY_BLOCK
    );

    private final HumanResourceScanner scanner = new HumanResourceScanner();
    private final VisibleVeinMiner veinMiner = new VisibleVeinMiner();
    private final SurfaceRoamStrategy surfaceRoam = new SurfaceRoamStrategy();
    private final SafeBranchMineController branchController = new SafeBranchMineController();

    private final Map<Item, Long> craftCooldownUntil = new HashMap<>();
    private final Set<Integer> unreachableDropIds = new HashSet<>();

    private boolean active;
    private Phase phase = Phase.IDLE;
    private String statusText = "Diamond Loop: Idle";

    // Session metrics
    private long runtimeTicks;
    private int diamondsCollected;
    private int lastObservedDiamonds = -1;

    // Active sub-task state
    private BlockPos activeBlockTarget;
    private int activeBlockTargetTicks;
    private int activeDirectMissTicks;
    private int activeAnimalId = -1;
    private int activeAnimalTicks;
    private int activeDropId = -1;
    private int activeDropTicks;
    private BlockPos lastWorkstationNudgeGoal;
    private BlockPos workstationNudgeStart;
    private int workstationNudgeTicks;
    private Item pendingCraftItem;
    private int consecutiveWorkstationPlaceFails;

    // Human 360 look-around scan state (used when searching surface for trees/food)
    private boolean lookScanning;
    private float lookScanBaseYaw;
    private int lookScanStepIndex;
    private int lookScanStepTicks;

    // Junk discarding state
    private float discardYaw;
    private boolean discardYawChosen;
    private int discardCooldown;
    private int discardCountThisSweep;

    // Search exhaustion & stuck watchdog
    private int woodSearchTicks;
    private long woodExhaustedUntil;
    private int foodSearchTicks;
    private long foodExhaustedUntil;
    private BlockPos watchdogPos;
    private int watchdogTicks;
    private int toolSwapCooldown;

    public DiamondLoopProcess(Baritone baritone) {
        super(baritone);
        if (baritone != null) {
            baritone.getGameEventHandler().registerEventListener(this);
        }
    }

    // -------------------------------------------------------------------------
    // Public IDiamondLoopProcess API
    // -------------------------------------------------------------------------

    @Override
    public void start() {
        start(null);
    }

    @Override
    public void start(String humanPreset) {
        configureHumanSurvivalSettings(humanPreset);
        resetTransientState();
        this.active = true;
        this.phase = Phase.GATHER_WOOD;
        this.runtimeTicks = 0L;
        this.diamondsCollected = 0;
        this.lastObservedDiamonds = countCurrentDiamonds();
        this.statusText = "Diamond Loop: Starting";
        if (ctx != null && ctx.player() != null && ctx.world() != null && ctx.world().canSeeSky(ctx.playerFeet())) {
            this.branchController.updateSurfaceEntry(ctx.playerFeet());
        }
    }

    @Override
    public void cancel() {
        onLostControl();
    }

    @Override
    public boolean isActive() {
        return active;
    }

    @Override
    public Phase getPhase() {
        return active ? phase : Phase.IDLE;
    }

    @Override
    public int getDiamondsCollected() {
        return diamondsCollected;
    }

    @Override
    public long getRuntimeTicks() {
        return runtimeTicks;
    }

    @Override
    public String statusSummary() {
        if (!active) {
            return "Idle";
        }
        if (ctx == null || ctx.player() == null) {
            return statusText;
        }
        SurvivalInventorySnapshot snap = captureSnapshot(ctx.player());
        return String.format(
                "%s | Y=%d | diamonds=%d (+%d) | pick=%s(%d) | food=%d | torches=%d | wood=%dp | iron=%d(+%d raw) | free=%d | time=%ds",
                statusText,
                ctx.playerFeet().y,
                snap.diamondCount,
                diamondsCollected,
                snap.bestPickaxeTier.name().toLowerCase(Locale.ROOT),
                snap.bestPickaxeDurability,
                snap.safeFoodNutrition,
                snap.torchCount,
                snap.woodPlankEquivalent,
                snap.ironIngotCount,
                snap.rawIronCount,
                snap.freeSlots,
                runtimeTicks / 20L
        );
    }

    @Override
    public String displayName0() {
        return statusText;
    }

    @Override
    public void onLostControl() {
        this.active = false;
        this.phase = Phase.IDLE;
        this.statusText = "Diamond Loop: Idle";
        resetTransientState();
        if (baritone != null && baritone.getInputOverrideHandler() != null) {
            baritone.getInputOverrideHandler().clearAllKeys();
        }
    }

    // -------------------------------------------------------------------------
    // Event listeners (metrics & world unload cleanup)
    // -------------------------------------------------------------------------

    @Override
    public void onTick(TickEvent event) {
        if (event.getType() != TickEvent.Type.IN || !active || ctx == null || ctx.player() == null) {
            return;
        }
        runtimeTicks++;
        if (toolSwapCooldown > 0) {
            toolSwapCooldown--;
        }
        int curDiamonds = countCurrentDiamonds();
        if (lastObservedDiamonds >= 0 && curDiamonds > lastObservedDiamonds) {
            diamondsCollected += (curDiamonds - lastObservedDiamonds);
        }
        lastObservedDiamonds = curDiamonds;
    }

    @Override
    public void onWorldEvent(WorldEvent event) {
        if (active) {
            onLostControl();
        }
    }

    // -------------------------------------------------------------------------
    // Main tick loop
    // -------------------------------------------------------------------------

    @Override
    public PathingCommand onTick(boolean calcFailed, boolean isSafeToCancel) {
        if (!active || ctx == null || ctx.player() == null || ctx.world() == null) {
            return new PathingCommand(null, PathingCommandType.DEFER);
        }
        LocalPlayer player = ctx.player();
        if (player.isDeadOrDying()) {
            baritone.getInputOverrideHandler().clearAllKeys();
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        long now = ctx.world().getGameTime();
        BetterBlockPos feet = ctx.playerFeet();
        BlockStateInterface bsi = baritone.bsi != null ? baritone.bsi : new BlockStateInterface(ctx);

        // Enforce unified human camera settings in case user toggled something externally
        ensureCoreSettingsHealthy();

        // If an autonomous CraftProcess task is in flight, let it keep control cleanly
        CraftProcess craftProc = baritone.getCraftProcess();
        if (craftProc != null && craftProc.isCrafting()) {
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        // Detect asynchronous CraftProcess failures (e.g., cramped staircase blocking workstation placement)
        if (pendingCraftItem != null) {
            Item finishedItem = pendingCraftItem;
            pendingCraftItem = null;
            String failMsg = craftProc != null ? craftProc.lastFailureMessage() : null;
            if (failMsg != null && !failMsg.isEmpty()) {
                logDebug("DiamondLoop async craft/smelt failed for " + itemPath(finishedItem) + ": " + failMsg);
                if (failMsg.contains("Could not place") || failMsg.contains("Could not open")) {
                    consecutiveWorkstationPlaceFails++;
                    BlockPos roomy = findSpaciousWorkstationSpot(bsi, feet);
                    if (roomy != null && !roomy.equals(feet)) {
                        lastWorkstationNudgeGoal = roomy;
                        workstationNudgeStart = feet;
                        workstationNudgeTicks = 0;
                    }
                    if (consecutiveWorkstationPlaceFails >= 4) {
                        craftCooldownUntil.put(finishedItem, now + CRAFT_FAILURE_COOLDOWN_TICKS);
                        consecutiveWorkstationPlaceFails = 0;
                    }
                } else {
                    craftCooldownUntil.put(finishedItem, now + CRAFT_FAILURE_COOLDOWN_TICKS);
                }
            } else {
                consecutiveWorkstationPlaceFails = 0;
            }
        }

        // If a non-inventory GUI was somehow left open, close it safely first
        if (!(player.containerMenu instanceof InventoryMenu)) {
            WorkstationSession.safeCloseMenu(ctx, ctx.playerController());
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        // Update stuck watchdog (ignores stationary intentional pauses like junk drop / look scan)
        updateWatchdog(feet);

        // Record surface anchor whenever safely standing on dry surface
        boolean onSurface = isOnSurface(feet);
        if (onSurface && !player.isInWater()) {
            branchController.recordSurfaceEntryIfUnset(feet);
        }

        // Prune expired craft cooldowns & collect active cooldown set
        craftCooldownUntil.entrySet().removeIf(e -> e.getValue() <= now);
        SurvivalInventorySnapshot snap = captureSnapshot(player);
        Config cfg = buildConfigFromSettings();
        WorldContext worldCtx = new WorldContext(
                feet.y,
                onSurface,
                now < woodExhaustedUntil,
                now < foodExhaustedUntil,
                craftCooldownUntil.keySet()
        );

        Directive directive = DiamondLoopPlanner.decide(snap, worldCtx, cfg);
        // Hysteresis for junk discard sweep: once we already turned around to discard clutter,
        // continue until we have healthy headroom (>= 10 free slots) or no junk remains.
        if (discardYawChosen
                && cfg.autoDiscardJunk()
                && snap.freeSlots < 10
                && !snap.discardableJunkSlots.isEmpty()
                && discardCountThisSweep < MAX_JUNK_DROPS_PER_SWEEP) {
            directive = Directive.of(ActionType.DISCARD_JUNK, Phase.DISCARD_JUNK, "finishing clutter discard sweep");
        }
        Phase prevPhase = this.phase;
        this.phase = directive.phase();
        if (prevPhase != this.phase) {
            onPhaseChanged(prevPhase, this.phase);
        }

        // Active workstation nudge (relocating out of cramped stairs/tunnels before placing table/furnace)
        if (lastWorkstationNudgeGoal != null) {
            workstationNudgeTicks++;
            boolean arrived = feet.equals(lastWorkstationNudgeGoal)
                    || (feet.distSqr(lastWorkstationNudgeGoal) <= 2
                    && workstationNudgeStart != null && feet.distSqr(workstationNudgeStart) >= 4);
            if (arrived || workstationNudgeTicks > 100 || calcFailed) {
                lastWorkstationNudgeGoal = null;
                workstationNudgeStart = null;
                workstationNudgeTicks = 0;
            } else {
                statusText = "Diamond Loop: Clearing space for workstation";
                return new PathingCommand(new GoalBlock(lastWorkstationNudgeGoal), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
            }
        }

        switch (directive.action()) {
            case DISCARD_JUNK:
                return tickDiscardJunk(player, bsi, feet, isSafeToCancel);
            case CRAFT:
                return tickCraftOrSmelt(player, bsi, feet, directive, false, isSafeToCancel, now);
            case SMELT:
                return tickCraftOrSmelt(player, bsi, feet, directive, true, isSafeToCancel, now);
            case GATHER_WOOD:
                return tickGatherWood(player, bsi, feet, calcFailed, isSafeToCancel, now);
            case GATHER_STONE:
                return tickGatherStone(player, bsi, feet, calcFailed, isSafeToCancel, now);
            case GATHER_FOOD:
                return tickGatherFood(player, bsi, feet, calcFailed, isSafeToCancel, now);
            case MINE_IRON:
                return tickUndergroundMining(player, bsi, feet, snap, cfg.ironTargetY(), true, calcFailed, isSafeToCancel, now);
            case DESCEND_TO_DIAMOND:
                return tickUndergroundMining(player, bsi, feet, snap, clampTargetY(cfg.diamondTargetY()), false, calcFailed, isSafeToCancel, now);
            case MINE_DIAMONDS:
                return tickUndergroundMining(player, bsi, feet, snap, clampTargetY(cfg.diamondTargetY()), false, calcFailed, isSafeToCancel, now);
            case RETURN_TO_SURFACE:
                return tickReturnToSurface(player, bsi, feet, calcFailed, now);
            default:
                return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
    }

    // -------------------------------------------------------------------------
    // Phase 0: Junk Discarding (human camera turn behind corridor + Ctrl+Q toss)
    // -------------------------------------------------------------------------

    private PathingCommand tickDiscardJunk(
            LocalPlayer player,
            BlockStateInterface bsi,
            BetterBlockPos feet,
            boolean isSafeToCancel
    ) {
        statusText = "Diamond Loop: Discarding mining clutter";
        if (!isSafeToCancel || !player.onGround()) {
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        List<ItemStack> inv = player.getInventory().getNonEquipmentItems();
        List<Integer> junkSlots = InventoryJunkManager.selectDiscardSlots(
                inv, InventoryJunkManager.DEFAULT_KEEP_COBBLE_RESERVE);
        if (junkSlots.isEmpty() || discardCountThisSweep >= MAX_JUNK_DROPS_PER_SWEEP) {
            discardYawChosen = false;
            discardCountThisSweep = 0;
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        if (!discardYawChosen) {
            discardYaw = chooseSafeDiscardYaw(bsi, feet, player.getYRot());
            discardYawChosen = true;
            discardCooldown = 0;
        }

        baritone.getInputOverrideHandler().clearAllKeys();
        Rotation targetRot = new Rotation(discardYaw, -6.0f);
        baritone.getLookBehavior().updateTarget(targetRot, true);

        boolean aimReady = !Baritone.settings().slewRateAiming.value
                || baritone.getLookBehavior().isAimSettled(Baritone.settings().humanAimSettleToleranceDeg.value);
        if (!aimReady) {
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        if (discardCooldown > 0) {
            discardCooldown--;
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        int invSlot = junkSlots.get(0);
        int menuSlot = ArmorAndTotemEvaluator.toInventoryMenuSlot(invSlot);
        if (menuSlot >= 0) {
            ctx.playerController().windowClick(
                    player.inventoryMenu.containerId,
                    menuSlot,
                    1, // Ctrl+Q: toss whole stack cleanly
                    ContainerInput.THROW,
                    player
            );
            discardCountThisSweep++;
            discardCooldown = JUNK_DROP_INTERVAL_TICKS;
        }
        return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
    }

    private float chooseSafeDiscardYaw(BlockStateInterface bsi, BetterBlockPos feet, float currentYaw) {
        // Prefer tossing opposite our active tunnel heading (down the already-dug open corridor behind us)
        int backX = -branchController.activeHeadingDirX(feet);
        int backZ = -branchController.activeHeadingDirZ(feet);
        int[][] candidates = {
                {backX, backZ},
                {-backZ, backX},
                {backZ, -backX},
                {-backX, -backZ}
        };
        for (int[] dir : candidates) {
            if (dir[0] == 0 && dir[1] == 0) {
                continue;
            }
            boolean clear1 = bsi.get0(feet.x + dir[0], feet.y + 1, feet.z + dir[1]).isAir();
            boolean clear2 = bsi.get0(feet.x + dir[0] * 2, feet.y + 1, feet.z + dir[1] * 2).isAir();
            if (clear1 && clear2) {
                return (float) Math.toDegrees(Math.atan2(-dir[0], dir[1]));
            }
        }
        return Rotation.normalizeYaw(currentYaw + 180.0f);
    }

    // -------------------------------------------------------------------------
    // Phase: Craft / Smelt handoff to temporary CraftProcess (-0.6, no x-ray)
    // -------------------------------------------------------------------------

    private PathingCommand tickCraftOrSmelt(
            LocalPlayer player,
            BlockStateInterface bsi,
            BetterBlockPos feet,
            Directive directive,
            boolean smelt,
            boolean isSafeToCancel,
            long now
    ) {
        String itemName = itemPath(directive.item());
        statusText = "Diamond Loop: " + (smelt ? "Smelting " : "Crafting ") + directive.count() + "x " + itemName;
        if (!isSafeToCancel) {
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        CraftProcess craft = baritone.getCraftProcess();
        if (craft == null) {
            craftCooldownUntil.put(directive.item(), now + CRAFT_FAILURE_COOLDOWN_TICKS);
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        // Before requesting a 3x3 craft or smelt, verify dry solid footing & workstation placement room
        boolean needsWorkstation = smelt
                || (directive.item() != Items.CRAFTING_TABLE && directive.item() != Items.TORCH);
        if (needsWorkstation && (!player.onGround() || player.isInWater()
                || (craft.workstationSession().findPlacementSpot(ctx, ctx.playerController().getBlockReachDistance()).isEmpty()
                && craft.workstationSession().scanNearbyWorkstationKinds(ctx, Baritone.settings().craftWorkstationSearchRadius.value).isEmpty()))) {
            BlockPos drySpot = findSpaciousWorkstationSpot(bsi, feet);
            if (drySpot != null && !drySpot.equals(feet)) {
                lastWorkstationNudgeGoal = drySpot;
                workstationNudgeStart = feet;
                workstationNudgeTicks = 0;
                return new PathingCommand(new GoalBlock(drySpot), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
            }
        }

        boolean started = smelt
                ? craft.requestAutonomousSmelt(directive.item(), directive.count(), false)
                : craft.requestAutonomousCraft(directive.item(), directive.count(), false);

        if (started) {
            pendingCraftItem = directive.item();
        } else {
            logDebug("DiamondLoop craft/smelt failed for " + itemName + ": " + craft.lastFailureMessage());
            craftCooldownUntil.put(directive.item(), now + CRAFT_FAILURE_COOLDOWN_TICKS);
            BlockPos nudge = findSpaciousWorkstationSpot(bsi, feet);
            if (nudge != null && !nudge.equals(feet)) {
                lastWorkstationNudgeGoal = nudge;
                workstationNudgeStart = feet;
                workstationNudgeTicks = 0;
            }
        }
        return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
    }

    // -------------------------------------------------------------------------
    // Phase: Human-Vision Surface Wood Gathering
    // -------------------------------------------------------------------------

    private PathingCommand tickGatherWood(
            LocalPlayer player,
            BlockStateInterface bsi,
            BetterBlockPos feet,
            boolean calcFailed,
            boolean isSafeToCancel,
            long now
    ) {
        statusText = "Diamond Loop: Gathering wood";
        woodSearchTicks++;

        // 1. Pick up nearby dropped logs or apples
        PathingCommand dropCmd = tryCollectMatchingDrop(
                feet, calcFailed, 10.0,
                item -> SurvivalInventorySnapshot.isAnyLog(item) || item == Items.APPLE
        );
        if (dropCmd != null) {
            woodSearchTicks = 0;
            return dropCmd;
        }

        // 2. Validate or continue chopping current tree trunk vertically up to reach
        if (activeBlockTarget != null) {
            if (calcFailed || ++activeBlockTargetTicks > 200) {
                scanner.blacklistBlock(activeBlockTarget);
                clearActiveBlockTarget();
            } else if (!HumanResourceScanner.ALL_LOG_BLOCKS.contains(bsi.get0(activeBlockTarget).getBlock())) {
                // Check if another trunk log sits directly above the chopped block (natural tree felling!)
                BlockPos above = activeBlockTarget.above();
                if (above.getY() <= feet.y + 4
                        && HumanResourceScanner.ALL_LOG_BLOCKS.contains(bsi.get0(above).getBlock())) {
                    activeBlockTarget = above;
                    activeBlockTargetTicks = 0;
                    activeDirectMissTicks = 0;
                } else {
                    clearActiveBlockTarget();
                }
            }
        }

        // 3. Scan for visible logs via strict HumanVision
        if (activeBlockTarget == null) {
            Optional<BlockPos> found = scanner.findVisibleLog(
                    bsi,
                    feet,
                    ctx.playerRotations(),
                    now,
                    18,
                    Baritone.settings().humanVisionFovDeg.value,
                    Baritone.settings().humanReactionDelayTicks.value
            );
            if (found.isPresent()) {
                activeBlockTarget = found.get();
                activeBlockTargetTicks = 0;
                activeDirectMissTicks = 0;
                stopLookScan();
                woodSearchTicks = 0;
            }
        }

        if (activeBlockTarget != null) {
            woodSearchTicks = 0;
            return executeWoodHarvest(bsi, feet, activeBlockTarget, isSafeToCancel);
        }

        // 4. Exhaustion guard (only after 3 full minutes of roaming with zero trees)
        if (woodSearchTicks > WOOD_SEARCH_TIMEOUT_TICKS) {
            woodExhaustedUntil = now + WOOD_EXHAUSTED_COOLDOWN_TICKS;
            woodSearchTicks = 0;
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        // 5. Look around smoothly in 360° before roaming overland
        PathingCommand scanCmd = tickHumanLookScan(player);
        if (scanCmd != null) {
            return scanCmd;
        }
        return tickSurfaceRoam(bsi, feet, calcFailed, "Searching for visible trees");
    }

    // -------------------------------------------------------------------------
    // Phase: Human-Compatible Stone / Cobblestone Gathering
    // -------------------------------------------------------------------------

    private PathingCommand tickGatherStone(
            LocalPlayer player,
            BlockStateInterface bsi,
            BetterBlockPos feet,
            boolean calcFailed,
            boolean isSafeToCancel,
            long now
    ) {
        statusText = "Diamond Loop: Gathering cobblestone";

        // 1. Pick up nearby dropped cobblestone / cobbled deepslate
        PathingCommand dropCmd = tryCollectMatchingDrop(
                feet, calcFailed, 8.0, SurvivalInventorySnapshot::isCobbleForToolOrFurnace);
        if (dropCmd != null) {
            return dropCmd;
        }

        // 2. Validate active stone block
        if (activeBlockTarget != null) {
            if (calcFailed || ++activeBlockTargetTicks > 160
                    || !HumanResourceScanner.STONE_SOURCE_BLOCKS.contains(bsi.get0(activeBlockTarget).getBlock())) {
                if (calcFailed || activeBlockTargetTicks > 160) {
                    scanner.blacklistBlock(activeBlockTarget);
                }
                clearActiveBlockTarget();
            }
        }

        // 3. Spot visibly exposed stone/deepslate via HumanVision
        if (activeBlockTarget == null) {
            Optional<BlockPos> exposed = scanner.findVisibleExposedStone(
                    bsi,
                    feet,
                    ctx.playerRotations(),
                    now,
                    12,
                    Baritone.settings().humanVisionFovDeg.value,
                    Baritone.settings().humanReactionDelayTicks.value
            );
            if (exposed.isPresent()) {
                activeBlockTarget = exposed.get();
                activeBlockTargetTicks = 0;
                activeDirectMissTicks = 0;
            }
        }

        if (activeBlockTarget != null) {
            return executeBlockHarvest(bsi, feet, activeBlockTarget, HumanResourceScanner.STONE_SOURCE_BLOCKS, true, isSafeToCancel);
        }

        // 4. No exposed cliff/stone visible on grassy surface -> dig a short shallow diagonal step-down to hit stone
        boolean lavaAhead = HumanResourceScanner.hasLavaAhead(bsi, feet, branchController.stairDirX(), branchController.stairDirZ(), 4);
        BlockPos stepDown = branchController.nextStairWaypoint(feet, feet.y - 6, calcFailed, lavaAhead);
        statusText = "Diamond Loop: Digging shallowly to stone";
        return new PathingCommandContext(
                new GoalNear(stepDown, 1),
                PathingCommandType.REVALIDATE_GOAL_AND_PATH,
                CalculationContext.withoutThrowaway(baritone, true)
        );
    }

    // -------------------------------------------------------------------------
    // Phase: Human-Vision Surface Food Gathering (Animals & Crops)
    // -------------------------------------------------------------------------

    private PathingCommand tickGatherFood(
            LocalPlayer player,
            BlockStateInterface bsi,
            BetterBlockPos feet,
            boolean calcFailed,
            boolean isSafeToCancel,
            long now
    ) {
        statusText = "Diamond Loop: Gathering food";
        foodSearchTicks++;

        // 1. Pick up nearby dropped meat / crops first
        PathingCommand dropCmd = tryCollectMatchingDrop(feet, calcFailed, 12.0, FOOD_DROPS::contains);
        if (dropCmd != null) {
            foodSearchTicks = Math.max(0, foodSearchTicks - 40);
            return dropCmd;
        }

        // 2. Continue hunting tracked visible animal
        LivingEntity animal = resolveActiveAnimal();
        if (animal != null) {
            if (calcFailed || ++activeAnimalTicks > 200 || animal.distanceToSqr(player) > 36.0 * 36.0) {
                scanner.blacklistEntity(animal.getId());
                activeAnimalId = -1;
                activeAnimalTicks = 0;
                animal = null;
            }
        }
        if (animal == null) {
            Optional<LivingEntity> spotted = scanner.findVisibleFoodAnimal(
                    ctx.entities(),
                    player,
                    ctx.world(),
                    ctx.playerHead(),
                    ctx.playerRotations(),
                    now,
                    26.0,
                    Baritone.settings().humanVisionFovDeg.value,
                    Baritone.settings().humanReactionDelayTicks.value
            );
            if (spotted.isPresent()) {
                animal = spotted.get();
                activeAnimalId = animal.getId();
                activeAnimalTicks = 0;
                stopLookScan();
            }
        }

        if (animal != null) {
            foodSearchTicks = 0;
            return tickHuntFoodAnimal(player, animal, isSafeToCancel);
        }

        // 3. Otherwise harvest visible surface food blocks (berries, melons, mature crops, hay blocks)
        if (activeBlockTarget != null) {
            if (calcFailed || ++activeBlockTargetTicks > 160
                    || !HumanResourceScanner.isHarvestableFoodBlock(bsi.get0(activeBlockTarget))) {
                if (calcFailed || activeBlockTargetTicks > 160) {
                    scanner.blacklistBlock(activeBlockTarget);
                }
                clearActiveBlockTarget();
            }
        }
        if (activeBlockTarget == null) {
            Optional<BlockPos> foodBlock = scanner.findVisibleFoodBlock(
                    bsi,
                    feet,
                    ctx.playerRotations(),
                    now,
                    16,
                    Baritone.settings().humanVisionFovDeg.value,
                    Baritone.settings().humanReactionDelayTicks.value
            );
            if (foodBlock.isPresent()) {
                activeBlockTarget = foodBlock.get();
                activeBlockTargetTicks = 0;
                activeDirectMissTicks = 0;
                stopLookScan();
            }
        }
        if (activeBlockTarget != null) {
            foodSearchTicks = 0;
            BlockState foodState = bsi.get0(activeBlockTarget);
            if (foodState.getBlock() instanceof SweetBerryBushBlock) {
                return executeRightClickHarvest(feet, activeBlockTarget, isSafeToCancel);
            }
            return executeBlockHarvest(bsi, feet, activeBlockTarget, Collections.singleton(foodState.getBlock()), false, isSafeToCancel);
        }

        // 4. Exhaustion guard so barren deserts never stall progression forever
        if (foodSearchTicks > FOOD_SEARCH_TIMEOUT_TICKS) {
            foodExhaustedUntil = now + FOOD_EXHAUSTED_COOLDOWN_TICKS;
            foodSearchTicks = 0;
            logDirect("No surface food found nearby; continuing and will re-check on next surface visit.");
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        // 5. Smooth 360° human look scan, then roam surface
        PathingCommand scanCmd = tickHumanLookScan(player);
        if (scanCmd != null) {
            return scanCmd;
        }
        return tickSurfaceRoam(bsi, feet, calcFailed, "Searching for animals/crops");
    }

    private PathingCommand tickHuntFoodAnimal(LocalPlayer player, LivingEntity animal, boolean isSafeToCancel) {
        statusText = "Diamond Loop: Hunting " + animal.getType().getDescription().getString();
        Vec3 aimPoint = animal.getBoundingBox().getCenter();
        double reach = ctx.playerController().getEntityReachDistance();
        double hitboxDist = CombatExecutor.distanceToHitbox(ctx.playerHead(), animal);

        // Select best melee weapon from inventory
        WeaponSelector.WeaponChoice weapon = WeaponSelector.selectBestMelee(
                player.getInventory().getNonEquipmentItems(),
                Collections.emptySet(),
                1,
                0.0f,
                false,
                Baritone.settings().itemSaver.value,
                Baritone.settings().itemSaverThreshold.value
        );
        if (weapon.slot >= 0) {
            if (weapon.slot < 9) {
                player.getInventory().setSelectedSlot(weapon.slot);
            } else {
                baritone.getInventoryBehavior().attemptToPutOnHotbar(weapon.slot, s -> false);
            }
        }

        if (hitboxDist <= reach) {
            Rotation aim = BallisticsSolver.calcDirectAim(ctx.playerHead(), aimPoint);
            baritone.getLookBehavior().updateTarget(aim, true, false);
            double tol = Math.max(16.0, Baritone.settings().humanAimSettleToleranceDeg.value);
            boolean aimReady = !Baritone.settings().slewRateAiming.value
                    || baritone.getLookBehavior().isAimSettled(tol);
            float cooldown = player.getAttackStrengthScale(0.5f);
            if (aimReady && cooldown >= 0.9f) {
                ctx.playerController().attackEntity(player, animal);
            }
            if (isSafeToCancel && hitboxDist <= Math.max(1.5, reach - 0.6)) {
                baritone.getInputOverrideHandler().clearAllKeys();
                return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
            }
        }

        return new PathingCommandContext(
                new GoalNear(animal.blockPosition(), 1),
                PathingCommandType.REVALIDATE_GOAL_AND_PATH,
                new NaturalTerrainCalculationContext(baritone, false, Collections.emptySet())
        );
    }

    // -------------------------------------------------------------------------
    // Phase: Underground Iron Mining, Safe Descent & Continuous Diamond Mining
    // -------------------------------------------------------------------------

    private PathingCommand tickUndergroundMining(
            LocalPlayer player,
            BlockStateInterface bsi,
            BetterBlockPos feet,
            SurvivalInventorySnapshot snap,
            int targetY,
            boolean focusIron,
            boolean calcFailed,
            boolean isSafeToCancel,
            long now
    ) {
        // 1. Collect any valuable ore drops nearby (never leave diamonds behind!)
        PathingCommand dropCmd = tryCollectMatchingDrop(feet, calcFailed, 7.0, VALUABLE_UNDERGROUND_DROPS::contains);
        if (dropCmd != null) {
            statusText = "Diamond Loop: Collecting ore drops";
            return dropCmd;
        }

        // 2. Visible ore vein spotting & extraction (100% HumanVision, tier-safe, lava-safe!)
        boolean wantIron = focusIron || (snap.ironIngotCount + snap.rawIronCount) < 24;
        boolean wantCoal = snap.coalAndCharcoalCount < 24 && snap.torchCount < 48;
        Set<Block> allowedOres = HumanResourceScanner.allowedOresForTier(snap.bestPickaxeTier, wantIron, wantCoal);
        Map<Block, Integer> priorities = HumanResourceScanner.orePriorities(focusIron);

        if (calcFailed && veinMiner.hasActiveVein()) {
            veinMiner.blacklistActiveVein();
        }

        boolean hasNv = player.hasEffect(MobEffects.NIGHT_VISION);
        List<BlockPos> vein = veinMiner.updateSpottedVein(
                bsi,
                feet,
                ctx.playerRotations(),
                now,
                10,
                Baritone.settings().humanVisionFovDeg.value,
                Baritone.settings().humanVisionMinLight.value,
                hasNv,
                Baritone.settings().humanReactionDelayTicks.value,
                pos -> Math.max(
                        ctx.world().getBrightness(LightLayer.BLOCK, pos),
                        ctx.world().getBrightness(LightLayer.SKY, pos)
                ),
                allowedOres,
                priorities,
                true
        );

        if (!vein.isEmpty()) {
            statusText = "Diamond Loop: Mining visible " + itemPath(bsi.get0(vein.get(0)).getBlock().asItem())
                    + " vein (" + vein.size() + ")";
            if (isSafeToCancel) {
                BlockPos nearestReachable = null;
                Rotation nearestRot = null;
                double bestDist = Double.POSITIVE_INFINITY;
                double reach = ctx.playerController().getBlockReachDistance();
                for (BlockPos orePos : vein) {
                    double d = feet.distSqr(orePos);
                    if (d > (reach + 1.0) * (reach + 1.0) || d >= bestDist) {
                        continue;
                    }
                    BlockState st = bsi.get0(orePos);
                    if (MovementHelper.avoidBreaking(bsi, orePos.getX(), orePos.getY(), orePos.getZ(), st)) {
                        continue;
                    }
                    Optional<Rotation> rot = RotationUtils.reachable(ctx, orePos, reach);
                    if (rot.isPresent()) {
                        bestDist = d;
                        nearestReachable = orePos;
                        nearestRot = rot.get();
                    }
                }
                if (nearestReachable != null) {
                    BlockState oreState = bsi.get0(nearestReachable);
                    if (ensureBestToolOnHotbar(player, oreState)) {
                        return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
                    }
                    baritone.getInputOverrideHandler().clearAllKeys();
                    baritone.getLookBehavior().updateTarget(nearestRot, true);
                    MovementHelper.switchToBestToolFor(ctx, oreState);
                    boolean aimReady = !Baritone.settings().slewRateAiming.value
                            || baritone.getLookBehavior().isAimSettled(Baritone.settings().humanAimSettleToleranceDeg.value);
                    if (aimReady && ctx.isLookingAt(nearestReachable)) {
                        baritone.getInputOverrideHandler().setInputForceState(Input.CLICK_LEFT, true);
                    }
                    return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
                }
            }
            Goal[] oreGoals = vein.stream().map(GoalTwoBlocks::new).toArray(Goal[]::new);
            Goal goal = oreGoals.length == 1 ? oreGoals[0] : new GoalComposite(oreGoals);
            return new PathingCommandContext(
                    goal,
                    PathingCommandType.FORCE_REVALIDATE_GOAL_AND_PATH,
                    new NaturalTerrainCalculationContext(baritone, false, allowedOres)
            );
        }

        // 3. Deep Dark avoidance: detect Sculk Shriekers/Sensors/Catalysts and steer gallery away!
        Optional<BlockPos> sculkHazard = HumanResourceScanner.detectNearbyDeepDarkHazard(bsi, feet, 10);
        if (sculkHazard.isPresent()) {
            BlockPos escapeWp = branchController.steerAwayFromHazard(
                    feet,
                    sculkHazard.get(),
                    targetY,
                    Baritone.settings().diamondLoopBranchSpacing.value,
                    Baritone.settings().diamondLoopBranchLength.value
            );
            statusText = "Diamond Loop: Avoiding Deep Dark sculk";
            return new PathingCommandContext(
                    new GoalNear(escapeWp, 2),
                    PathingCommandType.REVALIDATE_GOAL_AND_PATH,
                    new NaturalTerrainCalculationContext(baritone, true, allowedOres)
            );
        }

        // 4. Safe diagonal staircase descent/ascent until within 4 blocks of targetY
        if (Math.abs(feet.y - targetY) > 4) {
            boolean lavaAhead = HumanResourceScanner.hasLavaAhead(
                    bsi, feet, branchController.stairDirX(), branchController.stairDirZ(), 4);
            BlockPos stairWp = branchController.nextStairWaypoint(feet, targetY, calcFailed, lavaAhead);
            statusText = (focusIron ? "Diamond Loop: Staircasing to iron Y=" : "Diamond Loop: Staircasing to diamond Y=")
                    + targetY + " (now Y=" + feet.y + ")";
            return new PathingCommandContext(
                    new GoalNear(stairWp, 2),
                    PathingCommandType.REVALIDATE_GOAL_AND_PATH,
                    new NaturalTerrainCalculationContext(baritone, true, allowedOres)
            );
        }

        // 5. Continuous hazard-aware branch mining at target Y!
        boolean lavaAhead = HumanResourceScanner.hasLavaAhead(
                bsi, feet, branchController.activeHeadingDirX(feet), branchController.activeHeadingDirZ(feet), 4);
        BlockPos wp = branchController.nextBranchWaypoint(
                feet,
                targetY,
                Baritone.settings().diamondLoopBranchSpacing.value,
                Baritone.settings().diamondLoopBranchLength.value,
                calcFailed,
                lavaAhead
        );
        statusText = (focusIron ? "Diamond Loop: Branch mining iron -> " : "Diamond Loop: Branch mining diamonds -> ")
                + wp.toShortString();
        return new PathingCommandContext(
                new GoalNear(wp, 1),
                PathingCommandType.REVALIDATE_GOAL_AND_PATH,
                new NaturalTerrainCalculationContext(baritone, true, allowedOres)
        );
    }

    // -------------------------------------------------------------------------
    // Phase: Safe Human Surface Return (for Wood / Food Resupply)
    // -------------------------------------------------------------------------

    private PathingCommand tickReturnToSurface(
            LocalPlayer player,
            BlockStateInterface bsi,
            BetterBlockPos feet,
            boolean calcFailed,
            long now
    ) {
        statusText = "Diamond Loop: Returning to surface for resupply (Y=" + feet.y + ")";
        BlockPos entry = branchController.surfaceEntryPos();
        if (entry != null && !calcFailed) {
            long dx = entry.getX() - feet.x;
            long dz = entry.getZ() - feet.z;
            if (dx * dx + dz * dz <= 140L * 140L) {
                return new PathingCommandContext(
                        new GoalNear(entry, 3),
                        PathingCommandType.REVALIDATE_GOAL_AND_PATH,
                        new NaturalTerrainCalculationContext(baritone, true, Collections.emptySet())
                );
            }
        }
        int targetSurfaceY = Math.max(70, feet.y + 14);
        boolean lavaAhead = HumanResourceScanner.hasLavaAhead(
                bsi, feet, branchController.stairDirX(), branchController.stairDirZ(), 4);
        BlockPos upWp = branchController.nextStairWaypoint(feet, targetSurfaceY, calcFailed, lavaAhead);
        return new PathingCommandContext(
                new GoalNear(upWp, 2),
                PathingCommandType.REVALIDATE_GOAL_AND_PATH,
                new NaturalTerrainCalculationContext(baritone, true, Collections.emptySet())
        );
    }

    // -------------------------------------------------------------------------
    // Shared human-compatible action helpers
    // -------------------------------------------------------------------------

    /**
     * Human-style tree trunk harvesting: stands near the base of the trunk and reaches upward to
     * chop logs cleanly instead of trying to pillar up into tree canopies.
     */
    private PathingCommand executeWoodHarvest(
            BlockStateInterface bsi,
            BetterBlockPos feet,
            BlockPos targetPos,
            boolean isSafeToCancel
    ) {
        BlockState state = bsi.get0(targetPos);
        if (isSafeToCancel && !MovementHelper.avoidBreaking(bsi, targetPos.getX(), targetPos.getY(), targetPos.getZ(), state)) {
            double reach = ctx.playerController().getBlockReachDistance();
            if (feet.distSqr(targetPos) <= (reach + 1.5) * (reach + 1.5)) {
                Optional<Rotation> rot = RotationUtils.reachable(ctx, targetPos, reach);
                if (rot.isPresent()) {
                    if (ensureBestToolOnHotbar(ctx.player(), state)) {
                        return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
                    }
                    baritone.getInputOverrideHandler().clearAllKeys();
                    baritone.getLookBehavior().updateTarget(rot.get(), true);
                    MovementHelper.switchToBestToolFor(ctx, state);
                    boolean aimReady = !Baritone.settings().slewRateAiming.value
                            || baritone.getLookBehavior().isAimSettled(Baritone.settings().humanAimSettleToleranceDeg.value);
                    if (aimReady && ctx.isLookingAt(targetPos)) {
                        activeDirectMissTicks = 0;
                        baritone.getInputOverrideHandler().setInputForceState(Input.CLICK_LEFT, true);
                        return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
                    }
                    if (++activeDirectMissTicks < 24) {
                        return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
                    }
                }
            }
        }
        // Walk directly adjacent to the ground base of the tree trunk (not mid-air high trunk blocks!)
        int standY = targetPos.getY();
        while (standY > feet.y - 3 && (HumanResourceScanner.ALL_LOG_BLOCKS.contains(bsi.get0(targetPos.getX(), standY - 1, targetPos.getZ()).getBlock())
                || bsi.get0(targetPos.getX(), standY - 1, targetPos.getZ()).isAir())) {
            standY--;
        }
        BlockPos trunkBase = new BlockPos(targetPos.getX(), standY, targetPos.getZ());
        boolean alreadyAtBase = Math.abs(feet.x - trunkBase.getX()) <= 1
                && Math.abs(feet.z - trunkBase.getZ()) <= 1
                && Math.abs(feet.y - trunkBase.getY()) <= 2;
        if (alreadyAtBase) {
            // Already standing right next to the trunk but targetPos is blocked (e.g. overhanging leaves)
            // or above reach: clear obstructing leaves or blacklist quickly instead of waiting 10s!
            if (ctx.objectMouseOver() instanceof net.minecraft.world.phys.BlockHitResult bhr) {
                BlockPos hitPos = bhr.getBlockPos();
                if (bsi.get0(hitPos).getBlock() instanceof net.minecraft.world.level.block.LeavesBlock) {
                    baritone.getInputOverrideHandler().setInputForceState(Input.CLICK_LEFT, true);
                    return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
                }
            }
            if (++activeDirectMissTicks >= 30) {
                scanner.blacklistBlock(targetPos);
                clearActiveBlockTarget();
                return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
            }
        }
        Goal goal = (targetPos.getY() - standY >= 2) ? new GoalNear(trunkBase, 1) : new GoalTwoBlocks(targetPos);
        return new PathingCommandContext(
                goal,
                PathingCommandType.REVALIDATE_GOAL_AND_PATH,
                new NaturalTerrainCalculationContext(baritone, false, HumanResourceScanner.ALL_LOG_BLOCKS)
        );
    }

    private PathingCommand executeBlockHarvest(
            BlockStateInterface bsi,
            BetterBlockPos feet,
            BlockPos targetPos,
            Set<Block> preferredBreakBlocks,
            boolean withoutThrowaway,
            boolean isSafeToCancel
    ) {
        BlockState state = bsi.get0(targetPos);
        if (isSafeToCancel && !MovementHelper.avoidBreaking(bsi, targetPos.getX(), targetPos.getY(), targetPos.getZ(), state)) {
            double reach = ctx.playerController().getBlockReachDistance();
            if (feet.distSqr(targetPos) <= (reach + 1.5) * (reach + 1.5)) {
                Optional<Rotation> rot = RotationUtils.reachable(ctx, targetPos, reach);
                if (rot.isPresent()) {
                    if (ensureBestToolOnHotbar(ctx.player(), state)) {
                        return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
                    }
                    baritone.getInputOverrideHandler().clearAllKeys();
                    baritone.getLookBehavior().updateTarget(rot.get(), true);
                    MovementHelper.switchToBestToolFor(ctx, state);
                    boolean aimReady = !Baritone.settings().slewRateAiming.value
                            || baritone.getLookBehavior().isAimSettled(Baritone.settings().humanAimSettleToleranceDeg.value);
                    if (aimReady && ctx.isLookingAt(targetPos)) {
                        activeDirectMissTicks = 0;
                        baritone.getInputOverrideHandler().setInputForceState(Input.CLICK_LEFT, true);
                        return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
                    }
                    if (++activeDirectMissTicks < 24) {
                        return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
                    }
                }
            }
        }
        CalculationContext calcCtx = withoutThrowaway
                ? CalculationContext.withoutThrowaway(baritone, true)
                : new NaturalTerrainCalculationContext(baritone, false, preferredBreakBlocks);
        return new PathingCommandContext(
                new GoalTwoBlocks(targetPos),
                PathingCommandType.REVALIDATE_GOAL_AND_PATH,
                calcCtx
        );
    }

    private PathingCommand executeRightClickHarvest(BetterBlockPos feet, BlockPos targetPos, boolean isSafeToCancel) {
        if (isSafeToCancel) {
            double reach = ctx.playerController().getBlockReachDistance();
            Optional<Rotation> rot = RotationUtils.reachable(ctx, targetPos, reach);
            if (rot.isPresent()) {
                baritone.getInputOverrideHandler().clearAllKeys();
                baritone.getLookBehavior().updateTarget(rot.get(), true);
                boolean aimReady = !Baritone.settings().slewRateAiming.value
                        || baritone.getLookBehavior().isAimSettled(Baritone.settings().humanAimSettleToleranceDeg.value);
                if (aimReady && ctx.isLookingAt(targetPos)) {
                    baritone.getInputOverrideHandler().setInputForceState(Input.CLICK_RIGHT, true);
                    clearActiveBlockTarget();
                }
                return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
            }
        }
        return new PathingCommandContext(
                new GoalNear(targetPos, 2),
                PathingCommandType.REVALIDATE_GOAL_AND_PATH,
                new NaturalTerrainCalculationContext(baritone, false, Collections.emptySet())
        );
    }

    private PathingCommand tryCollectMatchingDrop(
            BetterBlockPos feet,
            boolean calcFailed,
            double maxRadius,
            java.util.function.Predicate<Item> matcher
    ) {
        if (calcFailed && activeDropId >= 0) {
            unreachableDropIds.add(activeDropId);
            activeDropId = -1;
            activeDropTicks = 0;
        }
        if (activeDropId >= 0 && ++activeDropTicks > 90) {
            unreachableDropIds.add(activeDropId);
            activeDropId = -1;
            activeDropTicks = 0;
        }
        double maxSq = maxRadius * maxRadius;
        ItemEntity best = null;
        double bestSq = maxSq;
        for (Entity e : ctx.entities()) {
            if (!(e instanceof ItemEntity ie) || !ie.isAlive() || ie.getItem().isEmpty()) {
                continue;
            }
            if (unreachableDropIds.contains(ie.getId()) || !matcher.test(ie.getItem().getItem())) {
                continue;
            }
            BlockPos pos = ie.blockPosition();
            if (pos.getY() > feet.y + 2) {
                continue; // Skip items perched high on tree canopies / inaccessible ledges
            }
            if (ctx.world().getBlockState(pos).is(Blocks.LAVA) || ctx.world().getBlockState(pos.below()).is(Blocks.LAVA)) {
                continue;
            }
            double dSq = pos.distSqr(feet);
            if (dSq <= bestSq) {
                bestSq = dSq;
                best = ie;
            }
        }
        if (best == null) {
            activeDropId = -1;
            activeDropTicks = 0;
            return null;
        }
        if (best.getId() != activeDropId) {
            activeDropId = best.getId();
            activeDropTicks = 0;
        }
        return new PathingCommandContext(
                new GoalNear(best.blockPosition(), 1),
                PathingCommandType.REVALIDATE_GOAL_AND_PATH,
                new NaturalTerrainCalculationContext(baritone, false, Collections.emptySet())
        );
    }

    /**
     * Smoothly sweeps the player's camera around 360° in 90° steps using kinematic slew aiming so
     * {@link baritone.behavior.human.HumanVision} can spot nearby trees or animals naturally
     * without robotic instant spins or x-ray scanning.
     */
    private PathingCommand tickHumanLookScan(LocalPlayer player) {
        if (!lookScanning) {
            lookScanning = true;
            lookScanBaseYaw = player.getYRot();
            lookScanStepIndex = 0;
            lookScanStepTicks = 0;
        }
        if (lookScanStepIndex >= LOOK_SCAN_STEPS) {
            return null; // Finished full 360° look scan -> proceed to surface roaming
        }
        baritone.getInputOverrideHandler().clearAllKeys();
        float targetYaw = lookScanBaseYaw + (lookScanStepIndex + 1) * 90.0f;
        baritone.getLookBehavior().updateTarget(new Rotation(targetYaw, 4.0f), true);
        if (++lookScanStepTicks >= LOOK_SCAN_STEP_TICKS) {
            lookScanStepIndex++;
            lookScanStepTicks = 0;
        }
        return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
    }

    private void stopLookScan() {
        lookScanning = false;
        lookScanStepIndex = 0;
        lookScanStepTicks = 0;
    }

    private PathingCommand tickSurfaceRoam(BlockStateInterface bsi, BetterBlockPos feet, boolean calcFailed, String label) {
        if (calcFailed) {
            surfaceRoam.chooseNextWaypoint(bsi, feet);
        }
        BlockPos prev = surfaceRoam.currentWaypoint();
        BlockPos wp = surfaceRoam.advanceIfReached(bsi, feet);
        if (prev != null && !prev.equals(wp)) {
            // Reached a roaming waypoint -> perform another smooth human look-around scan
            stopLookScan();
        }
        statusText = "Diamond Loop: " + label + " -> " + wp.toShortString();
        return new PathingCommandContext(
                new GoalNear(wp, 3),
                PathingCommandType.REVALIDATE_GOAL_AND_PATH,
                new NaturalTerrainCalculationContext(baritone, false, Collections.emptySet())
        );
    }

    private boolean ensureBestToolOnHotbar(LocalPlayer player, BlockState targetState) {
        if (player == null || targetState == null || toolSwapCooldown > 0) {
            return false;
        }
        if (!(player.containerMenu instanceof InventoryMenu invMenu) || !invMenu.getCarried().isEmpty()) {
            return false;
        }
        List<ItemStack> inv = player.getInventory().getNonEquipmentItems();
        int limit = Math.min(36, inv.size());
        boolean itemSaver = Baritone.settings().itemSaver.value;
        int saverThreshold = Baritone.settings().itemSaverThreshold.value;

        float bestHotbarSpeed = 0.0f;
        boolean hotbarCorrect = false;
        int emptyHotbar = -1;
        for (int i = 0; i < Math.min(9, limit); i++) {
            ItemStack s = inv.get(i);
            if (s == null || s.isEmpty()) {
                if (emptyHotbar < 0) {
                    emptyHotbar = i;
                }
                continue;
            }
            if (itemSaver && s.isDamageableItem() && (s.getMaxDamage() - s.getDamageValue()) <= saverThreshold) {
                continue;
            }
            boolean correct = !targetState.requiresCorrectToolForDrops() || s.isCorrectToolForDrops(targetState);
            float speed = s.getDestroySpeed(targetState);
            if (correct && (!hotbarCorrect || speed > bestHotbarSpeed)) {
                hotbarCorrect = true;
                bestHotbarSpeed = speed;
            }
        }
        int bestMainSlot = -1;
        float bestMainSpeed = bestHotbarSpeed;
        for (int i = 9; i < limit; i++) {
            ItemStack s = inv.get(i);
            if (s == null || s.isEmpty()) {
                continue;
            }
            if (itemSaver && s.isDamageableItem() && (s.getMaxDamage() - s.getDamageValue()) <= saverThreshold) {
                continue;
            }
            boolean correct = !targetState.requiresCorrectToolForDrops() || s.isCorrectToolForDrops(targetState);
            float speed = s.getDestroySpeed(targetState);
            if (correct && (!hotbarCorrect || speed > bestMainSpeed + 0.5f)) {
                hotbarCorrect = true;
                bestMainSpeed = speed;
                bestMainSlot = i;
            }
        }
        if (bestMainSlot >= 9) {
            int dest = emptyHotbar >= 0 ? emptyHotbar : 0;
            ctx.playerController().windowClick(invMenu.containerId, bestMainSlot, dest, ContainerInput.SWAP, player);
            player.getInventory().setSelectedSlot(dest);
            toolSwapCooldown = 4;
            return true;
        }
        return false;
    }

    private BlockPos findSpaciousWorkstationSpot(BlockStateInterface bsi, BetterBlockPos feet) {
        BlockPos best = null;
        double bestScore = Double.NEGATIVE_INFINITY;
        int[][] cardinals = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
        for (int dy = -2; dy <= 4; dy++) {
            for (int dx = -7; dx <= 7; dx++) {
                for (int dz = -7; dz <= 7; dz++) {
                    int distSq = dx * dx + dy * dy + dz * dz;
                    if (distSq < 4 || distSq > 64) {
                        continue;
                    }
                    BlockPos cand = feet.offset(dx, dy, dz);
                    BlockState at = bsi.get0(cand);
                    BlockState above = bsi.get0(cand.above());
                    BlockState below = bsi.get0(cand.below());
                    if (!at.isAir() || !above.isAir() || !at.getFluidState().isEmpty()
                            || !below.isSolidRender() || below.is(Blocks.LAVA)) {
                        continue;
                    }
                    // Count adjacent open floor tiles where a crafting table / furnace can sit cleanly
                    int openNeighbors = 0;
                    for (int[] d : cardinals) {
                        BlockPos adj = cand.offset(d[0], 0, d[1]);
                        BlockState adjAt = bsi.get0(adj);
                        BlockState adjBelow = bsi.get0(adj.below());
                        if (adjAt.canBeReplaced() && adjAt.getFluidState().isEmpty()
                                && adjBelow.isSolidRender() && !adjBelow.is(Blocks.LAVA)) {
                            openNeighbors++;
                        }
                    }
                    if (openNeighbors == 0) {
                        continue;
                    }
                    double score = openNeighbors * 10.0 - Math.sqrt(distSq) + (dy > 0 ? 1.5 : 0.0);
                    if (score > bestScore) {
                        bestScore = score;
                        best = cand;
                    }
                }
            }
        }
        if (best != null) {
            return best;
        }
        // Fallback in a sealed 1x2 shaft: step 4 blocks back along the corridor (or up if near surface)
        int backX = -branchController.activeHeadingDirX(feet);
        int backZ = -branchController.activeHeadingDirZ(feet);
        if (backX == 0 && backZ == 0) {
            backX = -1;
        }
        return feet.offset(backX * 4, feet.y >= 55 ? 2 : 0, backZ * 4);
    }

    private LivingEntity resolveActiveAnimal() {
        if (activeAnimalId < 0 || ctx == null || ctx.world() == null) {
            return null;
        }
        Entity e = ctx.world().getEntity(activeAnimalId);
        if (e instanceof LivingEntity living && HumanResourceScanner.isHuntableFoodAnimal(living)) {
            return living;
        }
        activeAnimalId = -1;
        activeAnimalTicks = 0;
        return null;
    }

    private void updateWatchdog(BetterBlockPos feet) {
        if (phase == Phase.DISCARD_JUNK || phase == Phase.CRAFT_OR_SMELT || lookScanning) {
            watchdogPos = feet;
            watchdogTicks = 0;
            return;
        }
        if (watchdogPos == null || feet.distSqr(watchdogPos) > 2) {
            watchdogPos = feet;
            watchdogTicks = 0;
            return;
        }
        if (++watchdogTicks > 260) {
            // Break out of any unexpected stall cleanly
            if (activeBlockTarget != null) {
                scanner.blacklistBlock(activeBlockTarget);
                clearActiveBlockTarget();
            }
            if (activeAnimalId >= 0) {
                scanner.blacklistEntity(activeAnimalId);
                activeAnimalId = -1;
                activeAnimalTicks = 0;
            }
            if (veinMiner.hasActiveVein()) {
                veinMiner.blacklistActiveVein();
            }
            branchController.nextBranchWaypoint(
                    feet,
                    clampTargetY(Baritone.settings().diamondLoopTargetY.value),
                    Baritone.settings().diamondLoopBranchSpacing.value,
                    Baritone.settings().diamondLoopBranchLength.value,
                    true,
                    false
            );
            surfaceRoam.reset();
            stopLookScan();
            watchdogTicks = 0;
        }
    }

    private boolean isOnSurface(BetterBlockPos feet) {
        if (ctx == null || ctx.world() == null || feet == null) {
            return false;
        }
        if (ctx.world().canSeeSky(feet)) {
            return true;
        }
        // Under a dense forest canopy, canSeeSky(feet) can be false due to leaves while still on surface!
        int sky = ctx.world().getBrightness(LightLayer.SKY, feet);
        return sky >= 8 && feet.y >= 52;
    }

    private int clampTargetY(int requested) {
        if (ctx == null || ctx.world() == null) {
            return requested;
        }
        int minSafe = ctx.world().getMinY() + 6;
        int maxSafe = ctx.world().getMaxY() - 10;
        return Math.max(minSafe, Math.min(maxSafe, requested));
    }

    private SurvivalInventorySnapshot captureSnapshot(LocalPlayer player) {
        Map<EquipmentSlot, ItemStack> worn = new EnumMap<>(EquipmentSlot.class);
        for (EquipmentSlot slot : ArmorAndTotemEvaluator.ARMOR_SLOTS) {
            worn.put(slot, player.getItemBySlot(slot));
        }
        int saverFloor = Baritone.settings().itemSaver.value
                ? Math.max(0, Baritone.settings().itemSaverThreshold.value)
                : 0;
        int minBootstrap = Math.max(SurvivalInventorySnapshot.BOOTSTRAP_PICKAXE_DURABILITY, saverFloor + 4);
        int minHealthy = Math.max(SurvivalInventorySnapshot.PICKAXE_HEALTHY_DURABILITY, saverFloor + 10);
        return SurvivalInventorySnapshot.from(
                player.getInventory().getNonEquipmentItems(),
                player.getOffhandItem(),
                worn,
                minBootstrap,
                minHealthy
        );
    }

    private int countCurrentDiamonds() {
        if (ctx == null || ctx.player() == null) {
            return 0;
        }
        int total = 0;
        for (ItemStack s : ctx.player().getInventory().getNonEquipmentItems()) {
            if (s != null && !s.isEmpty() && s.is(Items.DIAMOND)) {
                total += s.getCount();
            }
        }
        return total;
    }

    private static Config buildConfigFromSettings() {
        Settings s = Baritone.settings();
        Config d = Config.defaults();
        return new Config(
                s.diamondLoopTargetY.value,
                s.diamondLoopIronTargetY.value,
                s.diamondLoopCraftDiamondPickaxe.value,
                Math.max(3, s.diamondLoopDiamondPickaxeReserve.value),
                s.diamondLoopCraftArmor.value,
                s.diamondLoopCraftShield.value,
                s.diamondLoopAutoDiscardJunk.value,
                d.surfaceTargetWoodPlanks(),
                d.undergroundMinWoodPlanks(),
                d.surfaceTargetFoodNutrition(),
                d.undergroundMinFoodNutrition(),
                d.surfaceMinTorches(),
                d.undergroundMinTorches()
        );
    }

    private static void configureHumanSurvivalSettings(String requestedPreset) {
        Settings s = Baritone.settings();
        if (requestedPreset != null && !requestedPreset.isBlank()) {
            if (!HumanCommand.applyPreset(s, requestedPreset.trim().toLowerCase(Locale.US))) {
                HumanCommand.applyPreset(s, "cautious");
            }
        } else if (!s.humanMode.value) {
            String preset = s.diamondLoopHumanPreset.value;
            if (preset == null || !HumanCommand.applyPreset(s, preset.trim().toLowerCase(Locale.US))) {
                HumanCommand.applyPreset(s, "cautious");
            }
        }
        ensureCoreSettingsHealthy();
    }

    private static void ensureCoreSettingsHealthy() {
        Settings s = Baritone.settings();
        // Unified human camera + survival reflexes + autonomous crafting/combat safety
        s.humanMode.value = true;
        s.freeLook.value = false;
        s.blockFreeLook.value = false;
        s.slewRateAiming.value = true;
        s.humanAutoRetreat.value = true;
        s.humanAutoEat.value = true;
        s.humanAutoTorch.value = true;
        s.avoidance.value = true;
        s.autoCombat.value = true;
        s.combatAutoArmor.value = true;
        s.combatAutoTotem.value = true;
        s.combatUseShield.value = true;
        s.combatAutoEat.value = true;
        // Let CombatProcess handle shielded tactical retreat + combat eating at 10 HP before
        // SafetyRetreatProcess (which has no shield/eat) steps in at 8 HP or for Wardens/Creepers.
        if (s.combatRetreatHealth.value < 10.0f) {
            s.combatRetreatHealth.value = 10.0f;
        }
        if (s.humanRetreatHealthThreshold.value > 8.0f) {
            s.humanRetreatHealthThreshold.value = 8.0f;
        }
        s.allowInventory.value = true;
        s.allowBreak.value = true;
        s.allowPlace.value = true;
        s.itemSaver.value = true;
        if (s.itemSaverThreshold.value < 8) {
            s.itemSaverThreshold.value = 10;
        }
        s.craftAllowPlaceWorkstations.value = true;
        s.craftPickupPlacedWorkstations.value = true;
        s.pauseMiningForFallingBlocks.value = true;
    }

    private void onPhaseChanged(Phase from, Phase to) {
        clearActiveBlockTarget();
        activeAnimalId = -1;
        activeAnimalTicks = 0;
        activeDropId = -1;
        activeDropTicks = 0;
        stopLookScan();
        discardYawChosen = false;
        discardCountThisSweep = 0;
        if (to == Phase.MINE_DIAMONDS || to == Phase.MINE_IRON) {
            branchController.resetStair();
        }
        if (to == Phase.RETURN_TO_SURFACE) {
            branchController.resetStair();
            branchController.resetBranch();
        }
    }

    private void clearActiveBlockTarget() {
        activeBlockTarget = null;
        activeBlockTargetTicks = 0;
        activeDirectMissTicks = 0;
    }

    private void resetTransientState() {
        scanner.clear();
        veinMiner.clear();
        surfaceRoam.reset();
        branchController.resetAll();
        craftCooldownUntil.clear();
        unreachableDropIds.clear();
        clearActiveBlockTarget();
        activeAnimalId = -1;
        activeAnimalTicks = 0;
        activeDropId = -1;
        activeDropTicks = 0;
        lastWorkstationNudgeGoal = null;
        workstationNudgeStart = null;
        workstationNudgeTicks = 0;
        pendingCraftItem = null;
        consecutiveWorkstationPlaceFails = 0;
        stopLookScan();
        discardYawChosen = false;
        discardCountThisSweep = 0;
        woodSearchTicks = 0;
        woodExhaustedUntil = 0L;
        foodSearchTicks = 0;
        foodExhaustedUntil = 0L;
        watchdogPos = null;
        watchdogTicks = 0;
        toolSwapCooldown = 0;
    }

    private static String itemPath(Item item) {
        return item == null ? "unknown" : BuiltInRegistries.ITEM.getKey(item).getPath();
    }
}
