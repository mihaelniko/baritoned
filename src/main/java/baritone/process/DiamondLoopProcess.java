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
import baritone.api.utils.RayTraceUtils;
import baritone.api.utils.Rotation;
import baritone.api.utils.RotationUtils;
import baritone.api.utils.VecUtils;
import baritone.api.utils.input.Input;
import baritone.behavior.LookBehavior;
import baritone.command.defaults.HumanCommand;
import baritone.pathing.movement.CalculationContext;
import baritone.pathing.movement.MovementHelper;
import baritone.process.combat.ArmorAndTotemEvaluator;
import baritone.process.combat.BallisticsSolver;
import baritone.process.combat.CombatExecutor;
import baritone.process.combat.WeaponSelector;
import baritone.process.craft.ToolTier;
import baritone.process.craft.WorkstationKind;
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
import baritone.behavior.human.HumanVision;
import baritone.utils.BaritoneProcessHelper;
import baritone.utils.BlockStateInterface;
import baritone.utils.PathingCommandContext;
import baritone.utils.ToolSet;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.monster.skeleton.AbstractSkeleton;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LeavesBlock;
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
    private static final int LOOK_SCAN_STEP_TICKS = 10;
    private static final int LOOK_SCAN_STEPS = 2;
    private static final int JUNK_DROP_INTERVAL_TICKS = 4;
    private static final int MAX_JUNK_DROPS_PER_SWEEP = 12;
    private static final int FOOD_SEARCH_TIMEOUT_TICKS = 2200;
    private static final long FOOD_EXHAUSTED_COOLDOWN_TICKS = 30000L;
    private static final int WOOD_SEARCH_TIMEOUT_TICKS = 2400;
    private static final long WOOD_EXHAUSTED_COOLDOWN_TICKS = 6000L;

    public static final Set<Item> VALUABLE_UNDERGROUND_DROPS = Set.of(
            Items.DIAMOND, Items.RAW_IRON, Items.COAL, Items.EMERALD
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
    private final Map<Integer, Integer> dropAttemptTicks = new HashMap<>();

    private boolean surfaceState = true;
    private boolean undergroundBranchMode;
    private int undergroundBranchTargetY = Integer.MIN_VALUE;
    private boolean active;
    private Phase phase = Phase.IDLE;
    private String statusText = "Diamond Loop: Idle";

    // Session metrics
    private long runtimeTicks;
    private int diamondsCollected;
    private int lastObservedDiamonds = -1;

    // Active sub-task state
    private BlockPos activeBlockTarget;
    private final LongOpenHashSet activeTreeLogs = new LongOpenHashSet();
    private int activeBlockTargetTicks;
    private int activeDirectMissTicks;
    private int scanThrottleCounter;
    private Map<Settings.Setting<?>, Object> savedUserSettings;
    private int activeAnimalId = -1;
    private int activeAnimalTicks;
    private BlockPos recentKillDropPos;
    private long recentKillWaitUntilTick;
    private int activeDropId = -1;
    private int activeDropTicks;
    private BlockPos lastWorkstationNudgeGoal;
    private BlockPos workstationNudgeStart;
    private int workstationNudgeTicks;
    private boolean workstationNudgeAllowMine;
    private int consecutiveWorkstationNudges;
    private final LongOpenHashSet triedWorkstationSpots = new LongOpenHashSet();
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
    private BlockPos woodExhaustedPos;
    private int surfaceWoodExhaustionCount;
    private int foodSearchTicks;
    private long foodExhaustedUntil;
    private BlockPos foodExhaustedPos;
    private int surfaceFoodExhaustionCount;
    private boolean nightFoxholeActive;
    private int nightFoxholeSurfaceY;
    private BlockPos nightFoxholeExitTarget;
    private int nightFoxholeExitTicks;
    private BlockPos watchdogPos;
    private int watchdogTicks;
    private int toolSwapCooldown;
    private boolean drowningEscapeActive;
    private int underwaterStuckTicks;
    private int drowningEscapeDir;
    private int surfaceCalcFailStreak;
    private BlockPos surfaceFailAnchor;
    private int oceanEscapeDirIndex = -1;
    private int lastOceanEscapeDir = -1;
    private int lastOceanEscapeY = Integer.MIN_VALUE;
    private BlockPos oceanEscapeWaypoint;
    private BlockPos oceanEscapeStartPos;
    private int oceanEscapeMinY = Integer.MIN_VALUE;
    private BlockPos lastOceanEscapePivotPos;
    private int oceanEscapePivotsAtPos;
    private int oceanEscapeHazardPivots;
    private int oceanEscapeCooldownUntilY = Integer.MIN_VALUE;
    private int oceanEscapeBestProj = Integer.MIN_VALUE;
    private int oceanEscapeStallTicks;
    private int oceanEscapeTriedMask;
    private BlockPos dryDescentTarget;
    private int dryDescentTargetTicks;
    private BlockPos overheadDetourTarget;
    private int overheadDetourTicks;

    // 4-deep 1x1 eye-level side poke-hole state (at diamond depth along straight branch legs)
    // Bitmask per station: bit 1 = left side (-1) done, bit 2 = right side (+1) done so spotting an ore
    // in the Left poke-hole NEVER permanently skips the Right poke-hole!
    private final it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap pokedStationMask = new it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap();
    private long lastHandledLavaEscapeTick = Long.MIN_VALUE;
    private BlockPos pokeAnchorFeet;
    private int pokeAxisX;
    private int pokeAxisZ;
    private int pokeSide;
    private int pokeDepth;
    private int pokeCenterTicks;
    private int pokeBlockTicks;
    private int pokeScanTicks;

    private boolean hungerConserveActive;
    private boolean preemptedByThreat;
    private long postCombatRecoveryUntil;
    private long suppressExposedCaveOreUntil;
    private int postCombatHealHoldTicks;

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
        snapshotUserSettingsIfNeeded();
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
        if (hungerConserveActive) {
            Baritone.settings().allowSprint.value = true;
            hungerConserveActive = false;
        }
        resetTransientState();
        restoreUserSettings();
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
        if (baritone != null) {
            var inCtrl = baritone.getPathingControlManager().mostRecentInControl().orElse(null);
            if (inCtrl != null && inCtrl != this) {
                if (hungerConserveActive) {
                    Baritone.settings().allowSprint.value = true;
                    hungerConserveActive = false;
                }
                if (inCtrl == baritone.getCombatProcess() || inCtrl == baritone.getSafetyRetreatProcess()) {
                    preemptedByThreat = true;
                }
            }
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

        // Emergency lava escape reflex: NEVER delegate to A* inside lava (CalculationContext forbids
        // all lava movements -> openSet=0 and burns to death in place!). Directly steer + jump + sprint
        // straight onto the nearest dry solid ledge and pivot our mine away from the lava!
        if (player.isInLava()) {
            return tickEmergencyLavaEscape(player, bsi, feet);
        }

        // Emergency underwater / drowning escape reflex: never sit underwater in a flooded cave or aquifer
        // waiting for a path that returns openSet=0! Swim up, mine a safe ceiling air pocket if trapped under
        // rock, and climb out onto dry stone before pivoting the mine away from the aquifer.
        if (player.isInWater()) {
            if (player.isUnderWater() || calcFailed) {
                underwaterStuckTicks++;
            } else {
                underwaterStuckTicks = 0;
            }
            boolean lowAir = player.isUnderWater() && player.getAirSupply() < 200;
            boolean trappedInWater = (player.isInWater() && calcFailed) || (player.isUnderWater() && underwaterStuckTicks > 40);
            if (lowAir || trappedInWater) {
                drowningEscapeActive = true;
            } else if (drowningEscapeActive && !player.isUnderWater()
                    && player.getAirSupply() >= player.getMaxAirSupply() - 20 && !calcFailed) {
                drowningEscapeActive = false;
            }
            if (drowningEscapeActive) {
                return tickEmergencyUnderwaterEscape(player, bsi, feet, calcFailed);
            }
        } else {
            drowningEscapeActive = false;
            underwaterStuckTicks = 0;
        }

        // If SafetyRetreatProcess (-0.1) just rescued us from lava while preempting DiamondLoopProcess,
        // clear active vein/poke targets and pivot the staircase/branch away so we NEVER walk right back in!
        if (baritone != null && baritone.getSafetyRetreatProcess() != null) {
            long lavaTick = baritone.getSafetyRetreatProcess().getLastLavaEscapeTick();
            if (lavaTick > lastHandledLavaEscapeTick) {
                lastHandledLavaEscapeTick = lavaTick;
                clearActivePoke();
                veinMiner.clear();
                branchController.nextStairWaypoint(feet, clampTargetY(Baritone.settings().diamondLoopTargetY.value), false, true);
                branchController.nextBranchWaypoint(
                        feet, clampTargetY(Baritone.settings().diamondLoopTargetY.value),
                        Baritone.settings().diamondLoopBranchSpacing.value,
                        Baritone.settings().diamondLoopBranchLength.value, false, true);
            }
        }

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
                        workstationNudgeAllowMine = false;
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
                consecutiveWorkstationNudges = 0;
                triedWorkstationSpots.clear();
            }
        }

        // If a non-inventory GUI was somehow left open, close it safely first
        if (!(player.containerMenu instanceof InventoryMenu)) {
            WorkstationSession.safeCloseMenu(ctx, ctx.playerController());
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        // Update stuck watchdog (ignores stationary intentional pauses like junk drop / look scan)
        updateWatchdog(bsi, feet);

        // Record surface anchor whenever safely standing on dry surface;
        // reset surface search exhaustion cooldowns whenever returning from underground so
        // every surface visit actually restocks food & wood before descending again!
        boolean prevSurfaceState = surfaceState;
        boolean onSurface = isOnSurface(feet);
        if (preemptedByThreat) {
            preemptedByThreat = false;
            if (player.getHealth() <= 13.0f) {
                postCombatRecoveryUntil = now + 400L;
                postCombatHealHoldTicks = 0;
            }
            if (onSurface) {
                // Never walk 30 blocks straight back to a pre-combat roam waypoint OR a mob-guarded
                // tree/crop/animal occupied by the Camel Husk / Parched / Skeleton / Creeper we just
                // fled (exact h3 14:40-16:14 10x repeated march back into a mob-guarded tree!) —
                // blacklist the active surface target and keep roaming cleanly away!
                surfaceRoam.redirectAwayFromThreat(player.getYRot());
                if (shouldAbandonSurfaceTargetOnThreat(
                        player.getArmorValue(),
                        player.getHealth(),
                        player.getFoodData().getFoodLevel())) {
                    if (activeBlockTarget != null) {
                        scanner.blacklistBlock(activeBlockTarget);
                        clearActiveBlockTarget();
                    }
                    for (long packedLog : activeTreeLogs) {
                        scanner.blacklistBlock(BlockPos.of(packedLog));
                    }
                    activeTreeLogs.clear();
                    activeAnimalId = -1;
                    activeAnimalTicks = 0;
                    activeDropId = -1;
                    activeDropTicks = 0;
                }
            } else if (player.getHealth() <= 16.0f
                    || player.getFoodData().getFoodLevel() <= 6
                    || player.getArmorValue() < 12) {
                // Underground after retreating from a Skeleton/Creeper cavern while hurt, sprint-starved,
                // or lightly armored: clear/blacklist any exposed cavern ore vein we were chasing and
                // pivot BOTH staircase AND branch away so we NEVER march straight back into the Skeleton!
                clearActivePoke();
                if (player.getHealth() <= 13.0f) {
                    if (veinMiner.hasActiveVein()) {
                        veinMiner.blacklistActiveVein();
                    }
                    veinMiner.clear();
                    suppressExposedCaveOreUntil = now + 400L;
                }
                int targetY = phase == Phase.MINE_IRON
                        ? Baritone.settings().diamondLoopIronTargetY.value
                        : (phase == Phase.RETURN_TO_SURFACE
                        ? Math.max(70, feet.y + 14)
                        : clampTargetY(Baritone.settings().diamondLoopTargetY.value));
                if (!undergroundBranchMode) {
                    branchController.nextStairWaypoint(feet, targetY, false, true, true);
                } else {
                    branchController.nextBranchWaypoint(
                            feet, targetY,
                            Baritone.settings().diamondLoopBranchSpacing.value,
                            Baritone.settings().diamondLoopBranchLength.value, false, true);
                }
            }
        }
        // Post-combat safe-cover regeneration hold: if CombatProcess just retreated us to cover at low HP
        // with full food (food >= 18), pause for up to 10s to passively heal back to >= 15 HP instead of
        // walking straight back into a Skeleton cavern at 2-3 HP! (CombatProcess/SafetyRetreat/AutoEat still
        // preempt immediately if a threat approaches or food drops to 17.)
        if (player.getHealth() >= 15.0f) {
            postCombatRecoveryUntil = 0L;
            postCombatHealHoldTicks = 0;
        } else if (shouldHoldPostCombatCoverToHeal(
                now,
                postCombatRecoveryUntil,
                player.getHealth(),
                player.getMaxHealth(),
                player.getFoodData().getFoodLevel(),
                player.isInWater(),
                player.isInLava(),
                player.isOnFire(),
                postCombatHealHoldTicks)) {
            postCombatHealHoldTicks++;
            watchdogTicks = 0;
            watchdogPos = feet;
            statusText = "Diamond Loop: Recovering HP in safe cover";
            baritone.getInputOverrideHandler().clearAllKeys();
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        if (!prevSurfaceState && onSurface) {
            foodExhaustedUntil = 0L;
            foodExhaustedPos = null;
            foodSearchTicks = 0;
            surfaceFoodExhaustionCount = 0;
            woodExhaustedUntil = 0L;
            woodExhaustedPos = null;
            woodSearchTicks = 0;
            surfaceWoodExhaustionCount = 0;
        }
        if (onSurface && !player.isInWater()) {
            branchController.recordSurfaceEntryIfUnset(feet);
        }

        // Prune expired craft cooldowns & collect active cooldown set
        craftCooldownUntil.entrySet().removeIf(e -> e.getValue() <= now);
        SurvivalInventorySnapshot snap = captureSnapshot(player);
        // Biome-relocation reset: if wood or food search timed out in a barren Desert patch and the
        // player walked >= 120 blocks horizontally into a new biome, clear exhaustion ONLY when genuinely
        // short (wood < 32p / food < 12) and capped against barren-biome GATHER_WOOD <-> GATHER_FOOD
        // 120-block ping-pong loops (exact h3 23:00-29:50 & 45:30-50:00 12-minute desert wander fix!).
        if (now < woodExhaustedUntil && shouldResetSurfaceWoodExhaustion(
                onSurface, woodExhaustedPos, feet, snap.woodPlankEquivalent, surfaceWoodExhaustionCount)) {
            woodExhaustedUntil = 0L;
            woodExhaustedPos = null;
            woodSearchTicks = 0;
        }
        if (now < foodExhaustedUntil && shouldResetSurfaceFoodExhaustion(
                onSurface, foodExhaustedPos, feet,
                player.getFoodData().getFoodLevel(),
                snap.safeFoodNutrition, snap.totalRawFoodCookedNutrition,
                surfaceFoodExhaustionCount)) {
            foodExhaustedUntil = 0L;
            foodExhaustedPos = null;
            foodSearchTicks = 0;
        }
        // Protect our last Diamond Pickaxe from shattering at <= 20 durability when we already carry
        // a healthy backup Iron/Diamond Pickaxe so ToolSet switches cleanly to the backup instead of
        // wasting 3 diamonds and forcing a 120-block stick trip!
        boolean protectDiamondPick = shouldProtectLowDurabilityDiamondPick(snap);
        Baritone.settings().itemSaver.value = protectDiamondPick;
        if (protectDiamondPick) {
            Baritone.settings().itemSaverThreshold.value = 15;
        }
        boolean hardDifficulty = ctx.world() != null && ctx.world().getDifficulty() == net.minecraft.world.Difficulty.HARD;
        Config cfg = buildConfigFromSettings(hardDifficulty);
        boolean darkOutside = ctx.world() != null
                && isDarkOrDuskSurface(ctx.world().isDarkOutside(), ctx.world().getOverworldClockTime());
        boolean nightSurface = onSurface && darkOutside;
        boolean activelyStarving = player.getFoodData().getFoodLevel() <= 2
                && !(darkOutside && player.getArmorValue() < 6);
        WorldContext worldCtx = new WorldContext(
                feet.y,
                onSurface,
                now < woodExhaustedUntil,
                now < foodExhaustedUntil,
                craftCooldownUntil.keySet(),
                darkOutside,
                activelyStarving,
                player.getFoodData().getFoodLevel(),
                hardDifficulty
        );

        // Conserve sprint hunger during barren surface roaming (both day AND dusk/night — onTick restores
        // allowSprint=true the exact tick CombatProcess or SafetyRetreatProcess preempts us!) so Desert/
        // Badlands/Island spawns keep food >= 9-10 (full combat sprint!) instead of sprinting down to food=6!
        boolean wantHungerConserve = shouldConserveSurfaceHunger(
                onSurface,
                player.getFoodData().getFoodLevel(),
                snap.safeFoodNutrition,
                snap.totalRawFoodCookedNutrition
        );
        if (wantHungerConserve) {
            Baritone.settings().allowSprint.value = false;
            hungerConserveActive = true;
        } else if (hungerConserveActive) {
            Baritone.settings().allowSprint.value = true;
            hungerConserveActive = false;
        }

        Directive directive = DiamondLoopPlanner.decide(snap, worldCtx, cfg);
        // Conserve Iron Pickaxes (and low-durability <= 250 Diamond Pickaxes!) while breaking stone
        // at Y >= 0, AND conserve our LAST critically low Iron/Diamond Pickaxe (<= 35 dur, down to 14)
        // on plain deepslate at Y < 0 so a crafted Stone Pickaxe digs the tunnel while the last
        // Iron/Diamond Pickaxe is strictly reserved for diamond ore (exact h5 40:55 18-min climb fix!).
        Baritone.settings().conserveIronToolsOnStone.value =
                shouldConserveIronToolsOnStone(directive.action(), feet.y, snap);
        // Never abandon a half-chopped tree mid-felling on ANY phase transition; finish
        // chopping the remaining reachable logs of the committed tree first!
        if (!activeTreeLogs.isEmpty()
                && directive.action() != ActionType.DISCARD_JUNK
                && directive.action() != ActionType.RETURN_TO_SURFACE
                && onSurface) {
            pruneActiveTreeLogs(bsi);
            if (!activeTreeLogs.isEmpty()) {
                directive = Directive.of(ActionType.GATHER_WOOD, Phase.GATHER_WOOD, "finishing active tree before next step");
            }
        }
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
        // Dynamically tune underground torch spacing: use tight eyeLight>=5 / spacing=8 during
        // MINE_DIAMONDS branch mode so 4-deep diamond poke-holes stay illuminated, lean
        // eyeLight>=3 / spacing=10 during MINE_IRON & staircasing, and ultra-lean eyeLight>=2 / spacing=11
        // (feetLight>=3 = 100% mob-spawn-proof!) while punching straight through barren MC 26.3 SULFUR_CAVES!
        boolean inBarrenSulfurNow = !onSurface && isInBarrenSulfurArea(bsi, feet);
        int[] torchParams = resolveUndergroundTorchParams(this.phase, undergroundBranchMode, inBarrenSulfurNow);
        Baritone.settings().humanTorchLightThreshold.value = torchParams[0];
        Baritone.settings().humanTorchMinSpacing.value = torchParams[1];

        // If we finished a batched craft/smelt sequence and are transitioning to another action,
        // reclaim our portable crafting table / furnace cleanly ONCE before walking away!
        // CRITICAL: Never reclaim BEFORE DISCARD_JUNK (at freeSlots == 0, discard junk FIRST so
        // workstations are never skipped/abandoned due to a full backpack!).
        if (craftProc != null
                && directive.action() != ActionType.CRAFT
                && directive.action() != ActionType.SMELT
                && directive.action() != ActionType.DISCARD_JUNK
                && craftProc.workstationSession().hasPlacedWorkstations()) {
            // Never march 35 blocks back through a dark mob-infested midnight surface at <= 10 HP with
            // light armor just to reclaim a cheap surface furnace/table we retreated away from!
            if (nightSurface && player.getHealth() <= 10.0f && player.getArmorValue() < 6) {
                craftProc.workstationSession().abandonFarWorkstations(feet, 12.0);
            }
            if (craftProc.workstationSession().hasPlacedWorkstations()) {
                if (!isSafeToCancel) {
                    return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
                }
                if (craftProc.requestReclaimPlacedWorkstations()) {
                    statusText = "Diamond Loop: Packing up workstations";
                    return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
                }
            }
        }

        // Always sweep up any freshly dropped logs, meat/food, valuable ores, or early cobble
        // sitting right at our feet (<= 6.5 blocks) BEFORE transitioning to crafting or walking away!
        // Underground, allow tunneling for valuable ore drops (e.g. diamonds/raw iron dropped inside 1x1 poke-holes)
        // so this pre-dispatch sweep NEVER blacklists a reachable poke-hole drop with allowTunneling=false!
        if (activeTreeLogs.isEmpty()
                && directive.action() != ActionType.DISCARD_JUNK
                && lastWorkstationNudgeGoal == null
                && !player.isInWater()) {
            boolean wantEarlyCobble = snap.cobbleEquivalent < 20;
            boolean emergencyDropMode = phase == Phase.RETURN_TO_SURFACE || player.getHealth() <= 10.0f;
            int minDropY = emergencyDropMode ? (feet.y - 1) : (!onSurface ? (feet.y - 3) : Integer.MIN_VALUE);
            PathingCommand nearbyDrop = tryCollectMatchingDrop(
                    feet, calcFailed, 6.5,
                    item -> {
                        boolean essential = FOOD_DROPS.contains(item)
                                || item == Items.DIAMOND
                                || item == Items.CRAFTING_TABLE
                                || item == Items.FURNACE;
                        boolean normalMatch = essential
                                || SurvivalInventorySnapshot.isAnyLog(item)
                                || VALUABLE_UNDERGROUND_DROPS.contains(item)
                                || (wantEarlyCobble && SurvivalInventorySnapshot.isCobbleForToolOrFurnace(item));
                        return normalMatch && shouldAllowPreDispatchDrop(
                                phase, player.getHealth(), essential, feet.y, feet.y, onSurface);
                    },
                    !onSurface,
                    minDropY
            );
            if (nearbyDrop != null) {
                clearActivePoke();
                statusText = "Diamond Loop: Collecting nearby drops";
                return nearbyDrop;
            }
        }

        // Active workstation nudge (relocating out of cramped stairs/tunnels before placing table/furnace)
        if (lastWorkstationNudgeGoal != null) {
            workstationNudgeTicks++;
            boolean arrived = feet.equals(lastWorkstationNudgeGoal)
                    || (feet.distSqr(lastWorkstationNudgeGoal) <= 2
                    && workstationNudgeStart != null && feet.distSqr(workstationNudgeStart) >= 4);
            if (arrived || workstationNudgeTicks > 120 || calcFailed) {
                lastWorkstationNudgeGoal = null;
                workstationNudgeStart = null;
                workstationNudgeTicks = 0;
                workstationNudgeAllowMine = false;
            } else {
                statusText = workstationNudgeAllowMine
                        ? "Diamond Loop: Carving flat alcove for workstation"
                        : "Diamond Loop: Clearing space for workstation";
                boolean allowMine = workstationNudgeAllowMine;
                return new PathingCommandContext(
                        new GoalBlock(lastWorkstationNudgeGoal),
                        PathingCommandType.REVALIDATE_GOAL_AND_PATH,
                        () -> new NaturalTerrainCalculationContext(baritone, allowMine, Collections.emptySet())
                );
            }
        }

        // Finish harvesting an already-active nearby ore vein (<= 12 blocks right in front of us!)
        // BEFORE pausing to place furnaces/crafting tables for raw iron smelting or armor/tool upgrades
        // (prevents abandoning 3 remaining iron_ore blocks mid-vein at rawIron==3 and spending 6m hunting iron again!).
        if (!onSurface && (directive.action() == ActionType.CRAFT || directive.action() == ActionType.SMELT)
                && veinMiner.hasActiveVein()) {
            List<BlockPos> activeVein = veinMiner.getActiveVein();
            boolean veinStillNear = false;
            boolean veinNeedsIronPick = false;
            boolean veinIsIron = false;
            for (BlockPos vp : activeVein) {
                if (vp.distSqr(feet) <= 12 * 12) {
                    Block b = bsi.get0(vp).getBlock();
                    if (b == Blocks.DIAMOND_ORE || b == Blocks.DEEPSLATE_DIAMOND_ORE
                            || b == Blocks.GOLD_ORE || b == Blocks.DEEPSLATE_GOLD_ORE
                            || b == Blocks.REDSTONE_ORE || b == Blocks.DEEPSLATE_REDSTONE_ORE
                            || b == Blocks.EMERALD_ORE || b == Blocks.DEEPSLATE_EMERALD_ORE) {
                        veinStillNear = true;
                        veinNeedsIronPick = true;
                    } else if (b == Blocks.IRON_ORE || b == Blocks.DEEPSLATE_IRON_ORE
                            || b == Blocks.COAL_ORE || b == Blocks.DEEPSLATE_COAL_ORE) {
                        veinStillNear = true;
                        if (b == Blocks.IRON_ORE || b == Blocks.DEEPSLATE_IRON_ORE) {
                            veinIsIron = true;
                        }
                    }
                }
            }
            boolean pickReadyForVein = veinNeedsIronPick
                    ? (snap.bestPickaxeTier.meets(ToolTier.IRON) && snap.bestPickaxeDurability >= 14)
                    : snap.hasHealthyStoneOrBetterPickaxe();
            if (shouldFinishActiveVeinBeforeCraftOrSmelt(
                    veinStillNear, directive.action(), directive.item(), pickReadyForVein, snap.freeSlots)) {
                boolean focusIronForVein = veinIsIron && !veinNeedsIronPick && feet.y >= 0;
                int veinTargetY = focusIronForVein ? cfg.ironTargetY() : clampTargetY(cfg.diamondTargetY());
                return tickUndergroundMining(player, bsi, feet, snap, veinTargetY, focusIronForVein, calcFailed, isSafeToCancel, now);
            }
        }

        boolean monsterNight = ctx.world() != null
                && isMonsterSpawnNight(ctx.world().isDarkOutside(), ctx.world().getOverworldClockTime());
        if (nightFoxholeActive && !monsterNight) {
            nightFoxholeActive = false;
            if (feet.y < nightFoxholeSurfaceY) {
                nightFoxholeExitTarget = new BlockPos(feet.x, nightFoxholeSurfaceY, feet.z);
                nightFoxholeExitTicks = 0;
            }
        }
        if (nightFoxholeExitTarget != null) {
            if (feet.y >= nightFoxholeExitTarget.getY() || ++nightFoxholeExitTicks > 240) {
                nightFoxholeExitTarget = null;
                nightFoxholeExitTicks = 0;
            } else {
                statusText = "Diamond Loop: Exiting night foxhole at dawn";
                BlockPos exitTarget = nightFoxholeExitTarget;
                return new PathingCommandContext(
                        new GoalNear(exitTarget, 1),
                        PathingCommandType.REVALIDATE_GOAL_AND_PATH,
                        () -> new CalculationContext(baritone, true)
                );
            }
        }
        boolean hasLockedSurfaceTarget = activeBlockTarget != null || !activeTreeLogs.isEmpty() || activeAnimalId >= 0;
        if (shouldUseEmergencySurfaceNightFoxhole(
                monsterNight, activelyStarving, player.getArmorValue(),
                snap.hasHealthyShield, directive.action(), hasLockedSurfaceTarget)) {
            PathingCommand foxholeCmd = tickEmergencySurfaceNightFoxhole(player, bsi, feet, isSafeToCancel);
            if (foxholeCmd != null) {
                return foxholeCmd;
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
                return tickGatherWood(player, bsi, feet, snap, calcFailed, isSafeToCancel, now);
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
            case WAIT_FOR_DAWN:
                watchdogTicks = 0;
                watchdogPos = feet;
                statusText = "Diamond Loop: Sheltering underground until dawn";
                baritone.getInputOverrideHandler().clearAllKeys();
                return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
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
        // Fallback in tight dead-end: prefer any 1-block-clear direction over tossing straight into a wall
        for (int[] dir : candidates) {
            if (dir[0] == 0 && dir[1] == 0) {
                continue;
            }
            if (bsi.get0(feet.x + dir[0], feet.y + 1, feet.z + dir[1]).isAir()) {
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
            triedWorkstationSpots.add(feet.asLong());
            consecutiveWorkstationNudges++;
            craft.workstationSession().resetTransientState();

            if (consecutiveWorkstationNudges >= 5) {
                logDebug("DiamondLoop workstation nudge exhausted after 5 attempts at " + feet.toShortString() + " -> cooling down " + itemName);
                craftCooldownUntil.put(directive.item(), now + CRAFT_FAILURE_COOLDOWN_TICKS);
                consecutiveWorkstationNudges = 0;
                triedWorkstationSpots.clear();
                return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
            }

            // Underground on a cramped staircase: after 2 nudges fail to find an existing room, carve a
            // flat 6-block horizontal alcove at feet.y instead of bouncing up and down the same stairs!
            if (shouldCarveWorkstationAlcove(consecutiveWorkstationNudges, !isOnSurface(feet))) {
                int dirX = branchController.activeHeadingDirX(feet);
                int dirZ = branchController.activeHeadingDirZ(feet);
                if (dirX == 0 && dirZ == 0) {
                    dirX = 1;
                }
                // Rotate heading on attempt 4 in case attempt 3 hit lava/water
                if (consecutiveWorkstationNudges >= 4) {
                    int tmp = dirX;
                    dirX = -dirZ;
                    dirZ = tmp;
                }
                BlockPos alcove = feet.offset(dirX * 6, 0, dirZ * 6);
                lastWorkstationNudgeGoal = alcove;
                workstationNudgeStart = feet;
                workstationNudgeTicks = 0;
                workstationNudgeAllowMine = true;
                statusText = "Diamond Loop: Carving flat alcove for workstation";
                return new PathingCommandContext(
                        new GoalBlock(alcove),
                        PathingCommandType.REVALIDATE_GOAL_AND_PATH,
                        () -> new NaturalTerrainCalculationContext(baritone, true, Collections.emptySet())
                );
            }

            BlockPos drySpot = findSpaciousWorkstationSpot(bsi, feet);
            if (drySpot != null && !drySpot.equals(feet)) {
                lastWorkstationNudgeGoal = drySpot;
                workstationNudgeStart = feet;
                workstationNudgeTicks = 0;
                workstationNudgeAllowMine = false;
                return new PathingCommand(new GoalBlock(drySpot), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
            }
            if (player.isInWater()) {
                // In open ocean with no dry shore in 32 blocks: steer toward dry land via surfaceRoam instead of soft-locking!
                return tickSurfaceRoam(bsi, feet, false, "Swimming to dry land to craft");
            }
        }

        // Keep placed crafting table / furnace down across ALL back-to-back crafts/smelts (including
        // 2x2 TORCH crafts in the middle of a SMELT CHARCOAL -> CRAFT TORCH -> SMELT IRON batch!)
        // and reclaim ONCE cleanly when transitioning out of CRAFT/SMELT at line 538.
        boolean deferReclaim = Baritone.settings().craftPickupPlacedWorkstations.value;
        boolean started = smelt
                ? craft.requestAutonomousSmelt(directive.item(), directive.count(), false, deferReclaim)
                : craft.requestAutonomousCraft(directive.item(), directive.count(), false, deferReclaim);

        if (started) {
            pendingCraftItem = directive.item();
            consecutiveWorkstationNudges = 0;
            triedWorkstationSpots.clear();
        } else {
            logDebug("DiamondLoop craft/smelt failed for " + itemName + ": " + craft.lastFailureMessage());
            craftCooldownUntil.put(directive.item(), now + CRAFT_FAILURE_COOLDOWN_TICKS);
            BlockPos nudge = findSpaciousWorkstationSpot(bsi, feet);
            if (nudge != null && !nudge.equals(feet)) {
                lastWorkstationNudgeGoal = nudge;
                workstationNudgeStart = feet;
                workstationNudgeTicks = 0;
                workstationNudgeAllowMine = false;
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
            SurvivalInventorySnapshot snap,
            boolean calcFailed,
            boolean isSafeToCancel,
            long now
    ) {
        statusText = "Diamond Loop: Gathering wood";
        woodSearchTicks++;

        // 1. Validate & advance within the committed tree BEFORE chasing drops so we finish the
        //    entire tree cleanly (trunk + low branches, bottom-to-top) without leaving stumps or floating tops!
        pruneActiveTreeLogs(bsi);
        if (activeBlockTarget != null) {
            int dx = feet.x - activeBlockTarget.getX();
            int dz = feet.z - activeBlockTarget.getZ();
            boolean nearTreeHoriz = (dx * dx + dz * dz) <= 36;
            activeBlockTargetTicks++;
            if (calcFailed || (nearTreeHoriz && activeBlockTargetTicks > 140) || activeBlockTargetTicks > 240) {
                scanner.blacklistBlock(activeBlockTarget);
                activeTreeLogs.remove(activeBlockTarget.asLong());
                clearActiveBlockTarget();
            } else if (!HumanResourceScanner.ALL_LOG_BLOCKS.contains(bsi.get0(activeBlockTarget).getBlock())) {
                activeTreeLogs.remove(activeBlockTarget.asLong());
                clearActiveBlockTarget();
            }
        }

        if (activeBlockTarget == null && !activeTreeLogs.isEmpty()) {
            activeBlockTarget = selectNextActiveTreeLog(feet);
            activeBlockTargetTicks = 0;
            activeDirectMissTicks = 0;
        }

        if (activeBlockTarget != null) {
            woodSearchTicks = 0;
            return executeWoodHarvest(bsi, feet, activeBlockTarget, isSafeToCancel);
        }

        // 2. Active tree is completely felled: pick up all dropped logs / apples nearby!
        PathingCommand dropCmd = tryCollectMatchingDrop(
                feet, calcFailed, 10.0,
                item -> SurvivalInventorySnapshot.isAnyLog(item) || item == Items.APPLE
        );
        if (dropCmd != null) {
            woodSearchTicks = 0;
            surfaceWoodExhaustionCount = 0;
            return dropCmd;
        }

        // 3. Scan for next visible tree via strict HumanVision (throttled to every 3 ticks)
        if ((scanThrottleCounter++ % 3) == 0) {
            Optional<BlockPos> found = scanner.findVisibleLog(
                    bsi,
                    feet,
                    ctx.playerRotations(),
                    now,
                    26,
                    Baritone.settings().humanVisionFovDeg.value,
                    Baritone.settings().humanReactionDelayTicks.value
            );
            if (found.isPresent()) {
                commitConnectedTree(bsi, found.get(), feet);
                activeBlockTarget = selectNextActiveTreeLog(feet);
                if (activeBlockTarget == null) {
                    activeBlockTarget = found.get();
                }
                activeBlockTargetTicks = 0;
                activeDirectMissTicks = 0;
                woodSearchTicks = 0;
                surfaceWoodExhaustionCount = 0;
                return executeWoodHarvest(bsi, feet, activeBlockTarget, isSafeToCancel);
            }
        }

        // 4. Exhaustion guard: full 2-minute search when genuinely low on wood (< 48p), 60s when
        //    moderately stocked (48..95p), 20s quick top-up when carrying >= 96p (24+ logs!), AND
        //    20s cap at dusk/night while lightly armored & shieldless with a pickaxe so we never
        //    wander open Hard-Mode Deserts at night without a Shield!
        boolean shieldlessNightWithPick = ctx.world() != null
                && isDarkOrDuskSurface(ctx.world().isDarkOutside(), ctx.world().getOverworldClockTime())
                && player.getArmorValue() < 10
                && snap != null && !snap.hasHealthyShield && snap.hasHealthyStoneOrBetterPickaxe();
        int effectiveWoodTimeout = computeEffectiveWoodSearchTimeout(
                snap != null ? snap.woodPlankEquivalent : 0, shieldlessNightWithPick);
        if (woodSearchTicks > effectiveWoodTimeout) {
            woodExhaustedUntil = now + WOOD_EXHAUSTED_COOLDOWN_TICKS;
            woodExhaustedPos = feet.immutable();
            woodSearchTicks = 0;
            surfaceWoodExhaustionCount++;
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        // 5. At most one brief gentle forward glance on dry land before roaming (never 360°, never in water/underground)
        if (!player.isInWater() && isOnSurface(feet)) {
            PathingCommand scanCmd = tickHumanLookScan(player, isSafeToCancel);
            if (scanCmd != null) {
                return scanCmd;
            }
        }
        return tickSurfaceRoam(bsi, feet, calcFailed, "Searching for visible trees");
    }

    private void commitConnectedTree(BlockStateInterface bsi, BlockPos seed, BetterBlockPos feet) {
        activeTreeLogs.clear();
        int baseY = seed.getY();
        while (baseY > feet.y - 4 && HumanResourceScanner.ALL_LOG_BLOCKS.contains(bsi.get0(seed.getX(), baseY - 1, seed.getZ()).getBlock())) {
            baseY--;
        }
        // Commit all ground-reachable trunk logs (baseY..baseY+6, within 1 block horizontally
        // of trunk center) relative to trunk baseY (never feet.y, so trees spotted from downhill
        // are still fully chopped from bottom to top!)
        int capY = baseY + 6;
        ArrayDeque<BlockPos> queue = new ArrayDeque<>();
        LongOpenHashSet visited = new LongOpenHashSet();
        queue.add(seed.immutable());
        visited.add(seed.asLong());
        while (!queue.isEmpty() && activeTreeLogs.size() < 24) {
            BlockPos cur = queue.poll();
            if (cur.getY() <= capY) {
                activeTreeLogs.add(cur.asLong());
            }
            for (int dx = -1; dx <= 1; dx++) {
                for (int dy = -1; dy <= 1; dy++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        if (dx == 0 && dy == 0 && dz == 0) {
                            continue;
                        }
                        int nx = cur.getX() + dx;
                        int ny = cur.getY() + dy;
                        int nz = cur.getZ() + dz;
                        if (ny < baseY - 1 || ny > capY) {
                            continue;
                        }
                        if (Math.abs(nx - seed.getX()) > 1 || Math.abs(nz - seed.getZ()) > 1) {
                            continue;
                        }
                        long nk = BlockPos.asLong(nx, ny, nz);
                        if (visited.add(nk) && HumanResourceScanner.ALL_LOG_BLOCKS.contains(bsi.get0(nx, ny, nz).getBlock())) {
                            queue.add(new BlockPos(nx, ny, nz));
                        }
                    }
                }
            }
        }
    }

    private void pruneActiveTreeLogs(BlockStateInterface bsi) {
        if (activeTreeLogs.isEmpty()) {
            return;
        }
        activeTreeLogs.removeIf(k -> {
            BlockPos p = BlockPos.of(k);
            return !HumanResourceScanner.ALL_LOG_BLOCKS.contains(bsi.get0(p).getBlock());
        });
    }

    private BlockPos selectNextActiveTreeLog(BetterBlockPos feet) {
        BlockPos best = null;
        int bestY = Integer.MAX_VALUE;
        double bestDist = Double.POSITIVE_INFINITY;
        var it = activeTreeLogs.iterator();
        while (it.hasNext()) {
            BlockPos p = BlockPos.of(it.nextLong());
            int y = p.getY();
            double d = p.distSqr(feet);
            if (y < bestY || (y == bestY && d < bestDist)) {
                bestY = y;
                bestDist = d;
                best = p;
            }
        }
        return best;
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

        // 4. No exposed cliff/stone visible on grassy surface -> dig a clean diagonal 1:1 ramp (never straight down 1x1!)
        boolean seeSkyStone = ctx.world() != null && ctx.world().canSeeSky(feet);
        if (isWaterDescentBlocked(
                player.isInWater(),
                MovementHelper.isWater(bsi.get0(feet)),
                MovementHelper.isWater(bsi.get0(feet.below())),
                seeSkyStone,
                feet.y,
                feet.y - 6)) {
            return tickSwimToDryLandForDescent(player, bsi, feet, calcFailed);
        }
        boolean lavaAhead = HumanResourceScanner.hasLavaAhead(bsi, feet, branchController.stairDirX(), branchController.stairDirZ(), 4);
        boolean waterAhead = hasDescendingWaterAhead(bsi, feet, branchController.stairDirX(), branchController.stairDirZ(), 6);
        int stoneRampTargetY = Math.min(feet.y - 6, 48);
        BlockPos stepDown = branchController.nextStairWaypoint(feet, stoneRampTargetY, calcFailed, lavaAhead || waterAhead);
        statusText = "Diamond Loop: Digging shallowly to stone";
        return new PathingCommandContext(
                new GoalNear(stepDown, 1),
                PathingCommandType.REVALIDATE_GOAL_AND_PATH,
                () -> new NaturalTerrainCalculationContext(baritone, true, HumanResourceScanner.STONE_SOURCE_BLOCKS, true, false)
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
            recentKillDropPos = null;
            recentKillWaitUntilTick = 0L;
            foodSearchTicks = Math.max(0, foodSearchTicks - 40);
            return dropCmd;
        }

        // 1b. If we just killed an animal, wait ~1.3s (26 ticks) for Minecraft's 20-tick death animation
        //     to spawn its dropped meat ItemEntity instead of walking away before the porkchop appears!
        if (recentKillDropPos != null) {
            if (now < recentKillWaitUntilTick) {
                statusText = "Diamond Loop: Waiting for animal meat drop";
                if (feet.distSqr(recentKillDropPos) > 4) {
                    return new PathingCommandContext(
                            new GoalBlock(recentKillDropPos),
                            PathingCommandType.REVALIDATE_GOAL_AND_PATH,
                            () -> new NaturalTerrainCalculationContext(baritone, false, Collections.emptySet())
                    );
                }
                baritone.getInputOverrideHandler().clearAllKeys();
                return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
            }
            recentKillDropPos = null;
            recentKillWaitUntilTick = 0L;
        }

        // 2. Continue hunting tracked visible animal
        LivingEntity animal = resolveActiveAnimal(now);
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
            }
        }
        if (activeBlockTarget != null) {
            foodSearchTicks = 0;
            surfaceFoodExhaustionCount = 0;
            BlockState foodState = bsi.get0(activeBlockTarget);
            if (foodState.getBlock() instanceof SweetBerryBushBlock) {
                return executeRightClickHarvest(feet, activeBlockTarget, isSafeToCancel);
            }
            return executeBlockHarvest(bsi, feet, activeBlockTarget, Collections.singleton(foodState.getBlock()), false, isSafeToCancel);
        }

        // 4. Exhaustion guard so barren deserts never stall progression forever.
        //    At night on the surface with light armor (< 3 armor pieces), stop roaming dark deserts/badlands
        //    after 20s (400 ticks) of zero animals instead of exposing ourselves for 110s on Hard Mode,
        //    AND keep the full 12-minute cooldown so we stay safely underground through the entire night!
        boolean lightArmorNight = ctx.world() != null
                && isDarkOrDuskSurface(ctx.world().isDarkOutside(), ctx.world().getOverworldClockTime())
                && player.getArmorValue() < 10;
        boolean hardLowFoodDay = !lightArmorNight
                && ctx.world() != null
                && ctx.world().getDifficulty() == net.minecraft.world.Difficulty.HARD
                && player.getFoodData().getFoodLevel() <= 6;
        boolean starvingOnSurface = player.getFoodData().getFoodLevel() <= 2;
        int effectiveFoodTimeout = lightArmorNight ? 400 : (hardLowFoodDay ? 3200 : FOOD_SEARCH_TIMEOUT_TICKS);
        if (!starvingOnSurface && foodSearchTicks > effectiveFoodTimeout) {
            foodExhaustedUntil = now + FOOD_EXHAUSTED_COOLDOWN_TICKS;
            foodExhaustedPos = feet.immutable();
            foodSearchTicks = 0;
            surfaceFoodExhaustionCount++;
            logDirect("No surface food found nearby; continuing and will re-check on next surface visit.");
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        // 5. At most one brief gentle forward glance on dry land before roaming (never 360°, never in water)
        if (!player.isInWater() && isOnSurface(feet)) {
            PathingCommand scanCmd = tickHumanLookScan(player, isSafeToCancel);
            if (scanCmd != null) {
                return scanCmd;
            }
        }
        return tickSurfaceRoam(bsi, feet, calcFailed, "Searching for animals/crops", true);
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
                () -> new NaturalTerrainCalculationContext(baritone, false, Collections.emptySet())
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
        // 0. Deep Dark avoidance FIRST (before chasing drops or mining ores next to a Shrieker/Sensor!):
        //    stride-1 scan detects every Shrieker/Sensor and sneaks cleanly away within 8 blocks so we
        //    NEVER summon a Warden in Hard Mode!
        Optional<BlockPos> sculkHazard = HumanResourceScanner.detectNearbyDeepDarkHazard(bsi, feet, 10);
        if (sculkHazard.isPresent()) {
            clearActivePoke();
            veinMiner.clear();
            BlockPos escapeWp = branchController.steerAwayFromHazard(
                    feet,
                    sculkHazard.get(),
                    targetY,
                    Baritone.settings().diamondLoopBranchSpacing.value,
                    Baritone.settings().diamondLoopBranchLength.value
            );
            if (feet.distSqr(sculkHazard.get()) <= 64 && baritone != null && baritone.getInputOverrideHandler() != null) {
                baritone.getInputOverrideHandler().setInputForceState(Input.SNEAK, true);
                baritone.getInputOverrideHandler().setInputForceState(Input.SPRINT, false);
            }
            statusText = "Diamond Loop: Avoiding Deep Dark sculk";
            return new PathingCommandContext(
                    new GoalNear(escapeWp, 2),
                    PathingCommandType.REVALIDATE_GOAL_AND_PATH,
                    () -> new NaturalTerrainCalculationContext(baritone, true, Collections.emptySet())
            );
        }

        // 1. Collect any valuable ore drops nearby (never leave diamonds behind, including inside 1x1 poke-holes!)
        PathingCommand dropCmd = tryCollectMatchingDrop(feet, calcFailed, 7.5, VALUABLE_UNDERGROUND_DROPS::contains, true);
        if (dropCmd != null) {
            clearActivePoke();
            statusText = "Diamond Loop: Collecting ore drops";
            return dropCmd;
        }

        // 2. Visible ore vein spotting & extraction (100% HumanVision, tier-safe, lava-safe!)
        // Once equipped with Iron Pickaxes + healthy Shield, grab easy stone-layer iron (Y >= 0) up to Iron Chestplate,
        // then stay 100% laser-focused on Diamonds in deepslate (only touching deepslate iron if pickaxe/shield/armor needs replacement).
        boolean needMorePickIron = !snap.hasHealthyDiamondPickaxe()
                && snap.totalIronOrBetterPickaxeDurability < 320
                && (snap.ironIngotCount + snap.rawIronCount) < 3;
        boolean needShieldIron = Baritone.settings().diamondLoopCraftShield.value
                && !snap.hasHealthyShield
                && (snap.ironIngotCount + snap.rawIronCount) < 1;
        int targetIronArmorPieces = (ctx.world() != null && ctx.world().getDifficulty() == net.minecraft.world.Difficulty.HARD)
                ? Math.max(2, Baritone.settings().diamondLoopMinArmorPiecesBeforeDeep.value)
                : Math.max(1, Baritone.settings().diamondLoopMinArmorPiecesBeforeDeep.value);
        boolean wantChestplateIron = (feet.y >= 0 || snap.ironOrBetterArmorCount == 0)
                && snap.ironOrBetterArmorCount < targetIronArmorPieces
                && (snap.ironIngotCount + snap.rawIronCount) < 8;
        boolean wantIron = focusIron || needMorePickIron || needShieldIron || wantChestplateIron;
        boolean wantCoal = snap.coalAndCharcoalCount < 12 && snap.torchCount < 28;
        Set<Block> allowedOres = HumanResourceScanner.allowedOresForTier(snap.bestPickaxeTier, wantIron, wantCoal);
        // DiamondLoop does not use Emeralds (and InventoryJunkManager discards them as clutter) — skip mining detours!
        allowedOres.remove(Blocks.EMERALD_ORE);
        allowedOres.remove(Blocks.DEEPSLATE_EMERALD_ORE);
        Map<Block, Integer> priorities = HumanResourceScanner.orePriorities(focusIron);

        if (calcFailed && veinMiner.hasActiveVein()) {
            veinMiner.blacklistActiveVein();
        }

        boolean hasNv = player.hasEffect(MobEffects.NIGHT_VISION);
        double effectiveFov = Math.max(Baritone.settings().humanVisionFovDeg.value, 160.0);
        int effectiveDelay = Math.min(Baritone.settings().humanReactionDelayTicks.value, 1);
        // After fleeing a hostile cavern at low HP, restrict vein scan radius to immediate 3-block tunnel walls
        // so we NEVER sprint 11 blocks back into a Skeleton's cave room to grab 1 exposed diamond ore at 3 HP!
        int veinScanRadius = (now < suppressExposedCaveOreUntil || player.getHealth() <= 10.0f) ? 3 : 12;
        List<BlockPos> vein = veinMiner.updateSpottedVein(
                bsi,
                feet,
                ctx.playerRotations(),
                now,
                veinScanRadius,
                effectiveFov,
                Baritone.settings().humanVisionMinLight.value,
                hasNv,
                effectiveDelay,
                pos -> Math.max(
                        ctx.world().getBrightness(LightLayer.BLOCK, pos),
                        ctx.world().getBrightness(LightLayer.SKY, pos)
                ),
                allowedOres,
                priorities,
                true
        );

        if (!vein.isEmpty()) {
            clearActivePoke();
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
                    if (ctx.isLookingAt(nearestReachable)) {
                        baritone.getInputOverrideHandler().setInputForceState(Input.CLICK_LEFT, true);
                    }
                    return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
                }
            }
            Goal[] oreGoals = vein.stream().map(GoalTwoBlocks::new).toArray(Goal[]::new);
            Goal goal = oreGoals.length == 1 ? oreGoals[0] : new GoalComposite(oreGoals);
            // Allow normal tunneling when approaching a visibly spotted underground ore vein so
            // stepping 2-3 blocks into a 1x1 eye-level poke-hole never suffers an 8x break penalty!
            return new PathingCommandContext(
                    goal,
                    PathingCommandType.FORCE_REVALIDATE_GOAL_AND_PATH,
                    () -> new NaturalTerrainCalculationContext(baritone, true, allowedOres)
            );
        }

        // 3b. Ensure the optimal tunneling pickaxe is actually on the hotbar (slots 0..8) before A*
        //     movement runs ToolSet.getBestSlot: at Y >= 0 with conserveIronToolsOnStone=true this swaps
        //     a Stone Pickaxe out of main inventory onto the hotbar so brand-new Iron Pickaxes aren't
        //     burned on Y=16 stone; at Y < 0 it swaps our best Iron/Diamond Pickaxe right back on!
        if (isSafeToCancel && !player.isInLava() && !player.isUnderWater()) {
            BlockState tunnelRock = feet.y >= 0 ? Blocks.STONE.defaultBlockState() : Blocks.DEEPSLATE.defaultBlockState();
            if (ensureBestToolOnHotbar(player, tunnelRock)) {
                return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
            }
        }

        // 4. Safe diagonal staircase descent/ascent with Y-hysteresis:
        //    for deep diamond targets (targetY < 0), actually reach effectiveTargetY (e.g. Y=-54, not -53!)
        //    before entering horizontal branch mode; once in branch mode stay unless drifted > 6 blocks off target.
        //    If all 4 horizontal directions failed inside a 36-block cave/aquifer/lava pocket,
        //    effectiveTargetY shifts vertically (e.g. Y=16 -> Y=28, Y=-54 -> Y=-48) until we exit the pocket!
        branchController.clearExpiredPocketEscape(feet);
        int effectiveTargetY = branchController.effectiveTargetY(targetY);
        boolean atBranchBand = effectiveTargetY < 0
                ? (feet.y <= effectiveTargetY && feet.y >= effectiveTargetY - 2)
                : Math.abs(feet.y - effectiveTargetY) <= 1;
        if (undergroundBranchTargetY != effectiveTargetY) {
            undergroundBranchTargetY = effectiveTargetY;
            undergroundBranchMode = atBranchBand;
        } else if (!undergroundBranchMode && atBranchBand) {
            undergroundBranchMode = true;
        } else if (undergroundBranchMode && Math.abs(feet.y - effectiveTargetY) > 6) {
            undergroundBranchMode = false;
            // Pivot gallery 90° away from whatever open staircase/ravine dragged us off targetY so
            // climbing back to targetY never re-enters the exact same staircase in an infinite yo-yo loop!
            branchController.abortGalleryDirectionForDrift(
                    feet,
                    targetY,
                    Baritone.settings().diamondLoopBranchSpacing.value,
                    Baritone.settings().diamondLoopBranchLength.value
            );
            effectiveTargetY = branchController.effectiveTargetY(targetY);
            undergroundBranchTargetY = effectiveTargetY;
        }

        boolean lowGear = player.getArmorValue() < 12
                || player.getHealth() <= 16.0f
                || player.getFoodData().getFoodLevel() <= 6;
        if (!undergroundBranchMode) {
            boolean seeSkyDesc = ctx.world() != null && ctx.world().canSeeSky(feet);
            if (isWaterDescentBlocked(
                    player.isInWater(),
                    MovementHelper.isWater(bsi.get0(feet)),
                    MovementHelper.isWater(bsi.get0(feet.below())),
                    seeSkyDesc,
                    feet.y,
                    effectiveTargetY)) {
                return tickSwimToDryLandForDescent(player, bsi, feet, calcFailed);
            }
            dryDescentTarget = null;
            dryDescentTargetTicks = 0;
            boolean lavaAhead = HumanResourceScanner.hasLavaAhead(
                    bsi, feet, branchController.stairDirX(), branchController.stairDirZ(), 4);
            boolean waterAhead = hasDescendingWaterAhead(
                    bsi, feet, branchController.stairDirX(), branchController.stairDirZ(), 6)
                    || (feet.y < 52 && HumanResourceScanner.hasWaterAhead(
                    bsi, feet, branchController.stairDirX(), branchController.stairDirZ(), 4));
            boolean mobCaveAhead = hasHostileCaveAhead(
                    player, feet, branchController.stairDirX(), branchController.stairDirZ(), lowGear);
            BlockPos stairWp = branchController.nextStairWaypoint(
                    feet, effectiveTargetY, calcFailed, lavaAhead || waterAhead || mobCaveAhead, mobCaveAhead);
            statusText = (focusIron ? "Diamond Loop: Staircasing to iron Y=" : "Diamond Loop: Staircasing to diamond Y=")
                    + effectiveTargetY + " (now Y=" + feet.y + ")";
            Goal stairGoal = createStairGoal(stairWp, effectiveTargetY, branchController.isStairBypassing());
            return new PathingCommandContext(
                    stairGoal,
                    PathingCommandType.REVALIDATE_GOAL_AND_PATH,
                    () -> new NaturalTerrainCalculationContext(baritone, true, allowedOres)
            );
        }

        // 4b. High-efficiency human poke-hole strip mining:
        //     - At diamond depth (Y=-56): 4-deep side holes every 4 blocks (+34% diamond yield/block!).
        //     - At iron depth (Y=16): lean 3-deep side holes every 8 blocks (compatible with lean
        //       light=3, spacing=10 torches, +60% rock exposure per meter at 60% less stone-digging time!).
        if (shouldDigPokeHoles(undergroundBranchMode, focusIron)) {
            PathingCommand pokeCmd = tickDiamondPokeHole(player, bsi, feet, snap, focusIron, isSafeToCancel);
            if (pokeCmd != null) {
                return pokeCmd;
            }
        } else {
            clearActivePoke();
        }

        // 5. Continuous hazard-aware branch mining at target Y!
        int headX = branchController.activeHeadingDirX(feet);
        int headZ = branchController.activeHeadingDirZ(feet);
        boolean lavaAhead = HumanResourceScanner.hasLavaAheadHorizontal(bsi, feet, headX, headZ, 4);
        boolean waterAhead = feet.y < 52 && HumanResourceScanner.hasWaterAhead(bsi, feet, headX, headZ, 4);
        boolean mobCaveAhead = hasHostileCaveAhead(player, feet, headX, headZ, lowGear);
        // When inside a barren MC 26.3 SULFUR_CAVES biome (both iron AND diamond depth!), push straight
        // through (branchLength=128) instead of serpentine zig-zagging in barren non-ore sulfur/cinnabar rock!
        int effectiveBranchLength = isInBarrenSulfurArea(bsi, feet)
                ? Math.max(128, Baritone.settings().diamondLoopBranchLength.value)
                : Baritone.settings().diamondLoopBranchLength.value;
        BlockPos wp = branchController.nextBranchWaypoint(
                feet,
                targetY,
                Baritone.settings().diamondLoopBranchSpacing.value,
                effectiveBranchLength,
                calcFailed,
                lavaAhead || waterAhead || mobCaveAhead
        );
        int postEffectiveY = branchController.effectiveTargetY(targetY);
        if (postEffectiveY != effectiveTargetY) {
            // All 4 horizontal directions in this 36-block pocket aborted -> immediately switch to
            // staircasing to the new vertical escape elevation (e.g. Y=16 -> Y=28, Y=-54 -> Y=-48)!
            undergroundBranchTargetY = postEffectiveY;
            undergroundBranchMode = false;
            branchController.resetStair();
            BlockPos escapeStairWp = branchController.nextStairWaypoint(feet, postEffectiveY, false, false);
            statusText = (focusIron ? "Diamond Loop: Escaping cave pocket to Y=" : "Diamond Loop: Escaping hazard pocket to Y=")
                    + postEffectiveY + " (now Y=" + feet.y + ")";
            Goal escapeGoal = createStairGoal(escapeStairWp, postEffectiveY, false);
            return new PathingCommandContext(
                    escapeGoal,
                    PathingCommandType.REVALIDATE_GOAL_AND_PATH,
                    () -> new NaturalTerrainCalculationContext(baritone, true, allowedOres)
            );
        }
        statusText = (focusIron ? "Diamond Loop: Branch mining iron -> " : "Diamond Loop: Branch mining diamonds -> ")
                + wp.toShortString();
        // At diamond depth (effectiveTargetY < 0), lock strictly to wp (default Y=-56: peak diamond
        // density at Y=-55 poke-holes, ceiling Y=-54 above cave lava surface, floor Y=-57 above bedrock).
        Goal branchGoal = effectiveTargetY < 0
                ? new GoalBlock(wp)
                : new GoalComposite(new GoalBlock(wp), new GoalBlock(wp.below()), new GoalBlock(wp.above()));
        return new PathingCommandContext(
                branchGoal,
                PathingCommandType.REVALIDATE_GOAL_AND_PATH,
                () -> new NaturalTerrainCalculationContext(baritone, true, allowedOres)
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
        branchController.resetBranch();
        undergroundBranchMode = false;
        Optional<BlockPos> sculkReturn = HumanResourceScanner.detectNearbyDeepDarkHazard(bsi, feet, 8);
        if (sculkReturn.isPresent() && baritone != null && baritone.getInputOverrideHandler() != null) {
            baritone.getInputOverrideHandler().setInputForceState(Input.SNEAK, true);
            baritone.getInputOverrideHandler().setInputForceState(Input.SPRINT, false);
        }
        if (!player.isInLava() && !player.isUnderWater()) {
            BlockState climbRock = feet.y >= 0 ? Blocks.STONE.defaultBlockState() : Blocks.DEEPSLATE.defaultBlockState();
            if (ensureBestToolOnHotbar(player, climbRock)) {
                return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
            }
        }
        // Surface overhang / village house doorway exit: if above sea level (Y >= 62) with a roof
        // blocking sky (e.g. walked inside a Desert house or sandstone overhang), step straight out to
        // the nearest walkable sky-lit tile within 10 blocks instead of trying to bare-hand dig through
        // the sandstone roof up to Y=83!
        if (feet.y >= 62 && !calcFailed && ctx.world() != null) {
            BlockPos skyDoorExit = findNearbySkyWalkableExit(bsi, feet, 10);
            if (skyDoorExit != null) {
                statusText = "Diamond Loop: Stepping out from overhang/building -> " + skyDoorExit.toShortString();
                return new PathingCommandContext(
                        new GoalBlock(skyDoorExit),
                        PathingCommandType.REVALIDATE_GOAL_AND_PATH,
                        () -> new NaturalTerrainCalculationContext(baritone, false, Collections.emptySet())
                );
            }
        }
        BlockPos entry = branchController.surfaceEntryPos();
        // Overhead surface-exit ambush guard: BEFORE climbing up a staircase or toward surfaceEntryPos
        // into Dawn Desert Husks / Mounted Spear Camel Husks / Creepers camping directly over our hatch
        // (exact h3 20:00-20:11 Spear Camel Husk death fix!), tunnel 24 blocks horizontally underground
        // AWAY from the overhead hostile cluster and emerge safely into clear ground!
        boolean seeSkyReturn = ctx.world() != null && ctx.world().canSeeSky(feet);
        List<Vec3> overheadThreats = new ArrayList<>();
        int minOverheadThreatY = Integer.MAX_VALUE;
        if (feet.y >= 44 && ctx != null && ctx.world() != null) {
            for (Entity e : ctx.entities()) {
                if (!(e instanceof Enemy) || !(e instanceof LivingEntity le) || !le.isAlive()) {
                    continue;
                }
                boolean threatNearSurface = le.getY() >= 56.0 || ctx.world().canSeeSky(le.blockPosition());
                double dyFeet = le.getY() - feet.y;
                double horizFeet = Math.hypot(le.getX() - (feet.x + 0.5), le.getZ() - (feet.z + 0.5));
                boolean nearFeetOverhead = isOverheadSurfaceExitThreat(
                        !seeSkyReturn || dyFeet >= 3.0, feet.y, threatNearSurface, horizFeet, dyFeet);
                boolean nearEntryOverhead = false;
                if (entry != null && feet.distSqr(entry) <= 24 * 24) {
                    double horizEntry = Math.hypot(le.getX() - (entry.getX() + 0.5), le.getZ() - (entry.getZ() + 0.5));
                    nearEntryOverhead = isOverheadSurfaceExitThreat(
                            !seeSkyReturn || dyFeet >= 3.0, feet.y, threatNearSurface, horizEntry, dyFeet);
                }
                if (nearFeetOverhead || nearEntryOverhead) {
                    overheadThreats.add(le.position());
                    minOverheadThreatY = Math.min(minOverheadThreatY, (int) Math.floor(le.getY()));
                }
            }
        }
        if (!overheadThreats.isEmpty() && (!seeSkyReturn || feet.y <= minOverheadThreatY - 3)) {
            boolean keepCachedDetour = overheadDetourTarget != null
                    && !calcFailed
                    && ++overheadDetourTicks < 160
                    && feet.distSqr(overheadDetourTarget) > 9
                    && feet.distSqr(overheadDetourTarget) <= 36 * 36;
            if (!keepCachedDetour) {
                overheadDetourTarget = computeSafeUndergroundExitDetour(feet, overheadThreats, minOverheadThreatY - 5);
                overheadDetourTicks = 0;
            }
            if (overheadDetourTarget != null) {
                branchController.resetStair();
                statusText = "Diamond Loop: Detouring underground around surface hostiles -> " + overheadDetourTarget.toShortString();
                return new PathingCommandContext(
                        new GoalNear(overheadDetourTarget, 2),
                        PathingCommandType.REVALIDATE_GOAL_AND_PATH,
                        () -> new NaturalTerrainCalculationContext(baritone, true, Collections.emptySet())
                );
            }
        } else {
            overheadDetourTarget = null;
            overheadDetourTicks = 0;
        }
        if (entry != null && !calcFailed && shouldUseSurfaceEntryAnchor(feet, entry)) {
            return new PathingCommandContext(
                    new GoalNear(entry, 2),
                    PathingCommandType.REVALIDATE_GOAL_AND_PATH,
                    () -> new NaturalTerrainCalculationContext(baritone, true, Collections.emptySet())
            );
        }
        int targetSurfaceY = Math.max(70, feet.y + 14);
        // Ocean / flooded underground aquifer ceiling escape: when climbing back to the surface at ANY
        // underground Y < 60 under an ocean, deep river, or flooded underground aquifer (e.g. Y=-22!),
        // 90-degree stair-bypass rotations spin in a 10x10 box beneath the water ceiling forever!
        // Commit to ONE monotone dry-land escape heading (nearest dry loaded column or straight toward our
        // known-dry surfaceEntryPos) and tunnel horizontally at feet.y until clear of the water ceiling.
        if (feet.y >= 60 || (lastOceanEscapeY != Integer.MIN_VALUE && feet.y >= lastOceanEscapeY + 10)) {
            lastOceanEscapeDir = -1;
            lastOceanEscapeY = Integer.MIN_VALUE;
        }
        boolean lowGear = player.getArmorValue() < 12
                || player.getHealth() <= 16.0f
                || player.getFoodData().getFoodLevel() <= 6;
        if (oceanEscapeCooldownUntilY != Integer.MIN_VALUE && feet.y >= oceanEscapeCooldownUntilY) {
            oceanEscapeCooldownUntilY = Integer.MIN_VALUE;
        }
        boolean underWaterCeiling = feet.y < 60 && feet.y > -44
                && (oceanEscapeCooldownUntilY == Integer.MIN_VALUE || feet.y >= oceanEscapeCooldownUntilY)
                && isUnderDeepWaterCeiling(bsi, feet);
        boolean escapeActive = oceanEscapeDirIndex >= 0 && oceanEscapeWaypoint != null;
        if (shouldUseMonotoneWaterCeilingEscape(feet.y, underWaterCeiling, branchController.isStairBypassing(), escapeActive)) {
            int[] dx = {1, 0, -1, 0};
            int[] dz = {0, 1, 0, -1};
            if (lastOceanEscapePivotPos != null && feet.distSqr(lastOceanEscapePivotPos) >= 4) {
                lastOceanEscapePivotPos = null;
                oceanEscapePivotsAtPos = 0;
            }
            boolean escapeLavaAhead = oceanEscapeDirIndex >= 0
                    && HumanResourceScanner.hasLavaAheadHorizontal(bsi, feet, dx[oceanEscapeDirIndex], dz[oceanEscapeDirIndex], 4);
            boolean escapeMobAhead = oceanEscapeDirIndex >= 0
                    && (lowGear || player.getHealth() <= 10.0f)
                    && oceanEscapePivotsAtPos < 3
                    && hasHostileCaveAhead(player, feet, dx[oceanEscapeDirIndex], dz[oceanEscapeDirIndex], true);
            // Anti-oscillation monotone forward progress guard (exact h3 52:10..74:40 22-minute X=643<->649
            // ping-pong bug!): measure net projection along (dx, dz) from oceanEscapeStartPos so oscillating
            // 6 blocks back & forth across a cave floor still triggers a clean pivot / climb-out!
            boolean escapeStalled = false;
            if (oceanEscapeDirIndex >= 0 && oceanEscapeStartPos != null) {
                boolean bareHanded = ctx.player() != null
                        && !SurvivalInventorySnapshot.from(
                                ctx.player().getInventory().getNonEquipmentItems(),
                                ctx.player().getOffhandItem(),
                                Collections.emptyMap()
                        ).hasHealthyWoodOrBetterPickaxe();
                int minAdvance = computeOceanEscapeMinAdvance(bareHanded);
                int proj = computeOceanEscapeProjection(feet, oceanEscapeStartPos, dx[oceanEscapeDirIndex], dz[oceanEscapeDirIndex]);
                if (oceanEscapeBestProj == Integer.MIN_VALUE || proj >= oceanEscapeBestProj + minAdvance) {
                    oceanEscapeBestProj = proj;
                    oceanEscapeStallTicks = 0;
                } else {
                    oceanEscapeStallTicks++;
                    boolean activelyMining = ctx.minecraft() != null && ctx.minecraft().gameMode != null
                            && ctx.minecraft().gameMode.isDestroying();
                    if (!activelyMining && shouldPivotStalledOceanEscape(oceanEscapeStallTicks, bareHanded, feet.y)) {
                        escapeStalled = true;
                    }
                }
            }
            if (oceanEscapeDirIndex < 0 || calcFailed || escapeLavaAhead || escapeMobAhead || escapeStalled) {
                if ((calcFailed || escapeLavaAhead || escapeMobAhead || escapeStalled) && oceanEscapeDirIndex >= 0) {
                    oceanEscapeTriedMask |= (1 << oceanEscapeDirIndex);
                    if (oceanEscapeStartPos != null && feet.distSqr(oceanEscapeStartPos) >= 24 * 24) {
                        // Already dug 24+ blocks along oceanEscapeDirIndex: forbid 180° backtracking straight
                        // back across the exact same underwater tunnel we just excavated!
                        oceanEscapeTriedMask |= (1 << ((oceanEscapeDirIndex + 2) & 3));
                    }
                    if (calcFailed || escapeLavaAhead || escapeStalled) {
                        oceanEscapeHazardPivots++;
                    }
                    int nextDir = chooseNextUntriedOceanEscapeDir(oceanEscapeDirIndex, oceanEscapeTriedMask);
                    if (oceanEscapeHazardPivots >= 4 || nextDir < 0) {
                        // Boxed in horizontally by lava/hazards/walls at this elevation -> abort horizontal
                        // escape and climb +8 blocks up before re-evaluating instead of ping-ponging!
                        oceanEscapeDirIndex = -1;
                        oceanEscapeWaypoint = null;
                        oceanEscapeStartPos = null;
                        oceanEscapeMinY = Integer.MIN_VALUE;
                        oceanEscapeHazardPivots = 0;
                        oceanEscapeBestProj = Integer.MIN_VALUE;
                        oceanEscapeStallTicks = 0;
                        oceanEscapeTriedMask = 0;
                        oceanEscapeCooldownUntilY = feet.y + 8;
                        branchController.resetStair();
                    } else {
                        oceanEscapeDirIndex = nextDir;
                        if (escapeMobAhead && !calcFailed && !escapeLavaAhead && !escapeStalled) {
                            lastOceanEscapePivotPos = feet.immutable();
                            oceanEscapePivotsAtPos++;
                        }
                    }
                } else {
                    int forbiddenReverseDir = lastOceanEscapeDir >= 0 ? ((lastOceanEscapeDir + 2) & 3) : -1;
                    oceanEscapeDirIndex = chooseDryLandEscapeDirIndex(
                            bsi, feet, entry,
                            (cx, cz) -> ctx.world() != null && ctx.world().hasChunk(cx, cz),
                            forbiddenReverseDir);
                    oceanEscapeHazardPivots = 0;
                    oceanEscapeTriedMask = forbiddenReverseDir >= 0 ? (1 << forbiddenReverseDir) : 0;
                }
                if (oceanEscapeDirIndex >= 0) {
                    oceanEscapeTriedMask |= (1 << oceanEscapeDirIndex);
                    lastOceanEscapeDir = oceanEscapeDirIndex;
                    lastOceanEscapeY = feet.y;
                    oceanEscapeStartPos = feet.immutable();
                    oceanEscapeMinY = feet.y;
                    oceanEscapeWaypoint = null;
                    oceanEscapeBestProj = 0;
                    oceanEscapeStallTicks = 0;
                }
            }
            if (oceanEscapeWaypoint != null && feet.distSqr(oceanEscapeWaypoint) <= 9) {
                oceanEscapeWaypoint = null;
                boolean movedFarEnough = oceanEscapeStartPos == null || feet.distSqr(oceanEscapeStartPos) >= 16 * 16;
                if (!underWaterCeiling && movedFarEnough) {
                    lastOceanEscapeDir = oceanEscapeDirIndex;
                    lastOceanEscapeY = feet.y;
                    branchController.resetStair();
                    oceanEscapeDirIndex = -1;
                    oceanEscapeStartPos = null;
                    oceanEscapeMinY = Integer.MIN_VALUE;
                    oceanEscapeHazardPivots = 0;
                    oceanEscapeBestProj = Integer.MIN_VALUE;
                    oceanEscapeStallTicks = 0;
                    oceanEscapeTriedMask = 0;
                }
            }
            if (oceanEscapeDirIndex >= 0) {
                if (oceanEscapeWaypoint == null || feet.distSqr(oceanEscapeWaypoint) > 24 * 24) {
                    oceanEscapeMinY = oceanEscapeMinY == Integer.MIN_VALUE ? feet.y : Math.max(oceanEscapeMinY, feet.y);
                    oceanEscapeWaypoint = computeOceanEscapeStepWaypoint(
                            feet, dx[oceanEscapeDirIndex], dz[oceanEscapeDirIndex], oceanEscapeMinY);
                }
                statusText = "Diamond Loop: Escaping water/aquifer ceiling toward dry land -> " + oceanEscapeWaypoint.toShortString();
                return new PathingCommandContext(
                        new GoalNear(oceanEscapeWaypoint, 2),
                        PathingCommandType.REVALIDATE_GOAL_AND_PATH,
                        () -> new NaturalTerrainCalculationContext(baritone, true, Collections.emptySet())
                );
            }
        } else {
            if (oceanEscapeDirIndex >= 0) {
                // Exiting an active aquifer/ocean escape (e.g. dropped into a deep cave floor dip):
                // ALWAYS clear stale pre-escape stairWaypoint so we never walk backwards into the
                // exact same blocked pocket, and climb +8 blocks before re-triggering horizontal escape!
                branchController.resetStair();
                if (feet.y <= -44) {
                    oceanEscapeCooldownUntilY = computeAquiferDipClimbCooldownY(feet.y);
                }
            }
            oceanEscapeDirIndex = -1;
            oceanEscapeWaypoint = null;
            oceanEscapeStartPos = null;
            oceanEscapeMinY = Integer.MIN_VALUE;
            lastOceanEscapePivotPos = null;
            oceanEscapePivotsAtPos = 0;
            oceanEscapeHazardPivots = 0;
            oceanEscapeBestProj = Integer.MIN_VALUE;
            oceanEscapeStallTicks = 0;
            oceanEscapeTriedMask = 0;
        }
        boolean lavaAhead = HumanResourceScanner.hasLavaAhead(
                bsi, feet, branchController.stairDirX(), branchController.stairDirZ(), 4);
        boolean waterAhead = feet.y < 52 && HumanResourceScanner.hasWaterAhead(
                bsi, feet, branchController.stairDirX(), branchController.stairDirZ(), 4);
        boolean mobCaveAhead = hasHostileCaveAhead(
                player, feet, branchController.stairDirX(), branchController.stairDirZ(), lowGear);
        BlockPos upWp = branchController.nextStairWaypoint(
                feet, targetSurfaceY, calcFailed, lavaAhead || waterAhead || mobCaveAhead, mobCaveAhead);
        return new PathingCommandContext(
                new GoalNear(upWp, 2),
                PathingCommandType.REVALIDATE_GOAL_AND_PATH,
                () -> new NaturalTerrainCalculationContext(baritone, true, Collections.emptySet())
        );
    }

    private BlockPos findNearbySkyWalkableExit(BlockStateInterface bsi, BetterBlockPos feet, int radius) {
        if (bsi == null || ctx == null || ctx.world() == null || feet == null) {
            return null;
        }
        BlockPos best = null;
        int bestDistSq = Integer.MAX_VALUE;
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                int hSq = dx * dx + dz * dz;
                if (hSq < 4 || hSq >= bestDistSq) {
                    continue;
                }
                for (int dy = -2; dy <= 2; dy++) {
                    int x = feet.x + dx;
                    int y = feet.y + dy;
                    int z = feet.z + dz;
                    BlockPos cand = new BlockPos(x, y, z);
                    if (!ctx.world().canSeeSky(cand)) {
                        continue;
                    }
                    BlockState floor = bsi.get0(x, y - 1, z);
                    BlockState at = bsi.get0(x, y, z);
                    BlockState above = bsi.get0(x, y + 1, z);
                    if (floor.isSolidRender() && floor.getFluidState().isEmpty()
                            && MovementHelper.canWalkThrough(bsi, x, y, z, at)
                            && MovementHelper.canWalkThrough(bsi, x, y + 1, z, above)) {
                        bestDistSq = hSq + dy * dy;
                        best = cand;
                        break;
                    }
                }
            }
        }
        return best;
    }

    public static final int OCEAN_ESCAPE_STEP = 8;

    /**
     * Pure helper: computes an 8-block incremental horizontal escape step under a water/aquifer
     * ceiling so A* tunnels straight forward through stone instead of backtracking 24+ blocks out
     * into open dark caverns, and never drops below {@code minEscapeY}.
     */
    public static BlockPos computeOceanEscapeStepWaypoint(BlockPos feet, int dirX, int dirZ, int minEscapeY) {
        int y = minEscapeY != Integer.MIN_VALUE ? Math.max(feet.getY(), minEscapeY) : feet.getY();
        return new BlockPos(
                feet.getX() + dirX * OCEAN_ESCAPE_STEP,
                y,
                feet.getZ() + dirZ * OCEAN_ESCAPE_STEP
        );
    }

    /**
     * Signed forward projection along the active monotone aquifer-escape axis ({@code dirX, dirZ}).
     * Used to detect 2-state cave-floor oscillations (e.g. X=643 &lt;-&gt; X=649) that evade the
     * stationary watchdog because the player keeps walking 6 blocks back and forth.
     */
    public static int computeOceanEscapeProjection(BlockPos feet, BlockPos start, int dirX, int dirZ) {
        if (feet == null || start == null) {
            return 0;
        }
        return (feet.getX() - start.getX()) * dirX + (feet.getZ() - start.getZ()) * dirZ;
    }

    /**
     * Minimum net forward progress along the active aquifer-escape axis needed to reset the stall
     * timer: 1 block when bare-handed (since breaking 2 bare-hand stone blocks takes 300 ticks,
     * requiring +3 blocks = 900t caused 360t false-pivots every 2 blocks!) and 3 blocks with a pickaxe.
     */
    public static int computeOceanEscapeMinAdvance(boolean bareHanded) {
        return bareHanded ? 1 : 3;
    }

    public static boolean shouldPivotStalledOceanEscape(int stallTicks, boolean bareHanded) {
        return shouldPivotStalledOceanEscape(stallTicks, bareHanded, 0);
    }

    public static boolean shouldPivotStalledOceanEscape(int stallTicks, boolean bareHanded, int feetY) {
        if (!bareHanded) {
            return stallTicks >= 200;
        }
        return stallTicks >= (feetY < 0 ? 1100 : 750);
    }

    /**
     * Pure surface wood-search timeout scaling: search a full 3 minutes when genuinely low on wood
     * (&lt; 48p), 60s when moderately stocked (48..95p), and only 20s when already carrying &gt;= 96p
     * (24+ logs) so we never wander 1,000 blocks across Plains/Desert just to top up 121p -&gt; 160p!
     */
    public static int computeEffectiveWoodSearchTimeout(int woodPlankEquivalent) {
        return computeEffectiveWoodSearchTimeout(woodPlankEquivalent, false);
    }

    public static int computeEffectiveWoodSearchTimeout(int woodPlankEquivalent, boolean shieldlessNightWithPick) {
        if (shieldlessNightWithPick || woodPlankEquivalent >= 96) {
            return 400;
        }
        if (woodPlankEquivalent >= 48) {
            return 1200;
        }
        return WOOD_SEARCH_TIMEOUT_TICKS;
    }

    /**
     * Pure aquifer-escape pivot selector: picks the next untried cardinal direction from
     * {@code currentDir} skipping any bit already set in {@code triedMask} (including the 180°
     * reverse of a 24+ block tunnel we just dug), returning {@code -1} when all directions are
     * exhausted so {@link #tickReturnToSurface} climbs +8 blocks instead of backtracking!
     */
    public static int chooseNextUntriedOceanEscapeDir(int currentDir, int triedMask) {
        for (int step = 1; step <= 3; step++) {
            int cand = (currentDir + step) & 3;
            if ((triedMask & (1 << cand)) == 0) {
                return cand;
            }
        }
        return -1;
    }

    /**
     * Pure surface-search biome-relocation reset: once the player has walked &gt;= 120 blocks
     * horizontally on the surface away from the barren spot where wood or food search timed out,
     * reset the exhaustion cooldown so trees or animals in the new biome are harvested immediately.
     */
    public static boolean shouldResetSurfaceSearchExhaustion(
            boolean onSurface,
            BlockPos exhaustedPos,
            BlockPos currentFeet
    ) {
        if (!onSurface || exhaustedPos == null || currentFeet == null) {
            return false;
        }
        long dx = currentFeet.getX() - exhaustedPos.getX();
        long dz = currentFeet.getZ() - exhaustedPos.getZ();
        return dx * dx + dz * dz >= 120L * 120L;
    }

    /**
     * Pure rule: prevent barren-desert {@code GATHER_WOOD <-> GATHER_FOOD} 120-block ping-pong
     * loops by ONLY resetting wood-search exhaustion on surface relocation when genuinely short
     * ({@code woodPlankEquivalent < 32}) and capped after 2 timeouts on the same surface visit
     * unless still missing bootstrap wood ({@code < 16p}).
     */
    public static boolean shouldResetSurfaceWoodExhaustion(
            boolean onSurface,
            BlockPos exhaustedPos,
            BlockPos currentFeet,
            int woodPlankEquivalent,
            int exhaustionCount
    ) {
        if (!shouldResetSurfaceSearchExhaustion(onSurface, exhaustedPos, currentFeet)) {
            return false;
        }
        if (woodPlankEquivalent >= 32) {
            return false;
        }
        return exhaustionCount < 2 || woodPlankEquivalent < 16;
    }

    /**
     * Pure rule: prevent barren-desert {@code GATHER_FOOD <-> GATHER_WOOD} 120-block ping-pong
     * loops by ONLY resetting food-search exhaustion on surface relocation when carrying
     * {@code < 12} total food nutrition and capped after 2 timeouts on the same surface visit
     * unless critically hungry ({@code foodLevel <= 6}) with zero carried food.
     */
    public static boolean shouldResetSurfaceFoodExhaustion(
            boolean onSurface,
            BlockPos exhaustedPos,
            BlockPos currentFeet,
            int foodLevel,
            int safeFoodNutrition,
            int rawFoodCookedNutrition,
            int exhaustionCount
    ) {
        if (!shouldResetSurfaceSearchExhaustion(onSurface, exhaustedPos, currentFeet)) {
            return false;
        }
        if ((safeFoodNutrition + rawFoodCookedNutrition) >= 12) {
            return false;
        }
        return exhaustionCount < 2 || (foodLevel <= 6 && safeFoodNutrition == 0 && rawFoodCookedNutrition == 0);
    }

    /**
     * Pure rule: when an active ore vein is already mid-harvest right in front of the player (with
     * a healthy pickaxe for that ore tier and spare inventory slots), finish the remaining blocks of
     * the vein before pausing to smelt raw iron or craft armor/tool upgrades — while NEVER delaying
     * urgent torch/charcoal lighting, food cooking, or crafting a workstation/replacement pickaxe.
     */
    public static boolean shouldFinishActiveVeinBeforeCraftOrSmelt(
            boolean hasActiveNearbyVein,
            DiamondLoopPlanner.ActionType action,
            Item directiveItem,
            boolean hasHealthyPickaxeForVein,
            int freeSlots
    ) {
        if (!hasActiveNearbyVein || !hasHealthyPickaxeForVein || freeSlots <= 2) {
            return false;
        }
        if (action != ActionType.CRAFT && action != ActionType.SMELT) {
            return false;
        }
        if (directiveItem == null
                || directiveItem == Items.TORCH
                || directiveItem == Items.CHARCOAL
                || directiveItem == Items.CRAFTING_TABLE
                || directiveItem == Items.FURNACE
                || directiveItem == Items.STONE_PICKAXE
                || directiveItem == Items.WOODEN_PICKAXE
                || FOOD_DROPS.contains(directiveItem)) {
            return false;
        }
        return true;
    }

    /**
     * Pure guard for pre-dispatch drop sweeping: during emergency {@link Phase#RETURN_TO_SURFACE}
     * or critical HP (&lt;= 10.0), NEVER detour for non-essential drops (cobble/coal/iron/logs) and
     * NEVER chase a rolling drop more than 1 block down into a dark cave chasm; even at healthy HP
     * underground, refuse drops more than 3 blocks below feet.
     */
    public static boolean shouldAllowPreDispatchDrop(
            Phase phase,
            float health,
            boolean isEssentialEmergencyDrop,
            int dropY,
            int feetY,
            boolean onSurface
    ) {
        boolean emergency = phase == Phase.RETURN_TO_SURFACE || health <= 10.0f;
        if (emergency) {
            if (!isEssentialEmergencyDrop) {
                return false;
            }
            return dropY >= feetY - 1;
        }
        if (!onSurface && dropY < feetY - 3) {
            return false;
        }
        return true;
    }

    /**
     * Pure rule: triggers monotone horizontal escape during {@code RETURN_TO_SURFACE} at ANY
     * underground Y (&lt; 60) — including deep flooded aquifers at {@code Y=-22} as well as oceans at
     * {@code Y=43} — and holds hysteresis until the full 24-block escape leg finishes so 1-block
     * aquifer edges can NEVER ping-pong {@code x=343 <-> x=344} forever!
     */
    /**
     * Pure rule: when an active horizontal aquifer escape exits due to dropping into a deep cave
     * floor dip ({@code feetY <= -44}), require climbing to at least {@code max(-38, feetY + 8)}
     * before re-entering horizontal escape so the player climbs cleanly above the dip instead of
     * bouncing infinitely across {@code Y = -44 <-> -47} (exact h3 34:30-43:58 starvation loop fix!).
     */
    public static int computeAquiferDipClimbCooldownY(int feetY) {
        return Math.max(-38, feetY + 8);
    }

    public static boolean shouldUseMonotoneWaterCeilingEscape(
            int feetY, boolean underWaterCeiling, boolean stairBypassing, boolean escapeActive) {
        // NEVER start horizontal ocean/aquifer escape at bedrock lava-lake level (Y <= -44): climb
        // above the Y=-54 lava lake floor first. Once an escape leg is ALREADY active at Y >= -43,
        // keep downward hysteresis down to Y=-50 (still above Y=-54 lava lake floor!) so crossing a
        // 3-6 block cave floor dip at Y=-44..-50 never wipes escape state and loops forever!
        int minAllowedY = escapeActive ? -51 : -44;
        if (feetY <= minAllowedY) {
            return false;
        }
        return feetY < 60 && (underWaterCeiling || stairBypassing || escapeActive);
    }

    public static boolean shouldUseMonotoneWaterCeilingEscape(int feetY, boolean underWaterCeiling, boolean stairBypassing) {
        return shouldUseMonotoneWaterCeilingEscape(feetY, underWaterCeiling, stairBypassing, false);
    }

    /**
     * Returns true when a column directly above {@code feet} contains at least 4 water blocks
     * between {@code feet.y + 2} and sea level ({@code max(64, feet.y + 24)}, capped at 72),
     * detecting oceans, deep rivers, and flooded underground aquifers even from deep caves (Y=16).
     */
    public static boolean isUnderDeepWaterCeiling(BlockStateInterface bsi, BlockPos feet) {
        if (bsi == null || feet == null) {
            return false;
        }
        int waterBlocks = 0;
        int x = feet.getX();
        int z = feet.getZ();
        int maxY = Math.min(72, Math.max(64, feet.getY() + 24));
        for (int y = feet.getY() + 2; y <= maxY; y++) {
            if (MovementHelper.isWater(bsi.get0(x, y, z))) {
                if (++waterBlocks >= 4) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Picks one monotone cardinal direction ({@code 0=+X, 1=+Z, 2=-X, 3=-Z}) to escape beneath an
     * ocean/river ceiling: prefers the closest loaded cardinal column without a deep water ceiling
     * (breaking ties toward {@code surfaceEntry}), falling back to heading straight toward our
     * known-dry {@code surfaceEntry} position.
     */
    public static int chooseDryLandEscapeDirIndex(
            BlockStateInterface bsi,
            BlockPos feet,
            BlockPos surfaceEntry,
            java.util.function.BiPredicate<Integer, Integer> isChunkLoaded
    ) {
        return chooseDryLandEscapeDirIndex(bsi, feet, surfaceEntry, isChunkLoaded, -1);
    }

    /**
     * Anti-oscillation overload of {@link #chooseDryLandEscapeDirIndex}: never selects
     * {@code forbiddenDir} (the 180-degree reverse of the immediately preceding escape leg), so
     * repeated aquifer-ceiling escapes can NEVER ping-pong back and forth between two points!
     */
    public static int chooseDryLandEscapeDirIndex(
            BlockStateInterface bsi,
            BlockPos feet,
            BlockPos surfaceEntry,
            java.util.function.BiPredicate<Integer, Integer> isChunkLoaded,
            int forbiddenDir
    ) {
        int[] dx = {1, 0, -1, 0};
        int[] dz = {0, 1, 0, -1};
        int entryDir = 0;
        if (surfaceEntry != null && feet != null) {
            int ex = surfaceEntry.getX() - feet.getX();
            int ez = surfaceEntry.getZ() - feet.getZ();
            if (Math.abs(ex) >= Math.abs(ez)) {
                entryDir = ex >= 0 ? 0 : 2;
            } else {
                entryDir = ez >= 0 ? 1 : 3;
            }
        }
        if (bsi != null && feet != null) {
            int[] probeDists = {16, 32, 48};
            for (int dist : probeDists) {
                int bestDir = -1;
                for (int offset = 0; offset < 4; offset++) {
                    int dir = (entryDir + offset) & 3;
                    if (dir == forbiddenDir) {
                        continue;
                    }
                    int tx = feet.getX() + dx[dir] * dist;
                    int tz = feet.getZ() + dz[dir] * dist;
                    if (isChunkLoaded != null && !isChunkLoaded.test(tx >> 4, tz >> 4)) {
                        continue;
                    }
                    if (!isUnderDeepWaterCeiling(bsi, new BlockPos(tx, feet.getY(), tz))) {
                        bestDir = dir;
                        break;
                    }
                }
                if (bestDir >= 0) {
                    return bestDir;
                }
            }
        }
        return entryDir == forbiddenDir ? ((entryDir + 1) & 3) : entryDir;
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
        // Compute ground base of the tree trunk first so we know whether targetPos is reachable from ground
        int standY = targetPos.getY();
        while (standY > feet.y - 3 && (HumanResourceScanner.ALL_LOG_BLOCKS.contains(bsi.get0(targetPos.getX(), standY - 1, targetPos.getZ()).getBlock())
                || bsi.get0(targetPos.getX(), standY - 1, targetPos.getZ()).isAir()
                || bsi.get0(targetPos.getX(), standY - 1, targetPos.getZ()).getBlock() instanceof LeavesBlock)) {
            standY--;
        }
        BlockPos trunkBase = new BlockPos(targetPos.getX(), standY, targetPos.getZ());
        // Skip unreachable giant fancy-oak canopy branches (>6 blocks above ground trunk base)
        if (targetPos.getY() - standY > 6) {
            scanner.blacklistBlock(targetPos);
            activeTreeLogs.remove(targetPos.asLong());
            clearActiveBlockTarget();
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        boolean alreadyAtBase = Math.abs(feet.x - trunkBase.getX()) <= 1
                && Math.abs(feet.z - trunkBase.getZ()) <= 1
                && Math.abs(feet.y - trunkBase.getY()) <= 2;

        BlockState state = bsi.get0(targetPos);
        double reach = ctx.playerController().getBlockReachDistance();
        Vec3 eyes = ctx.playerHead();
        double cx = Math.max(targetPos.getX(), Math.min(eyes.x, targetPos.getX() + 1.0));
        double cy = Math.max(targetPos.getY(), Math.min(eyes.y, targetPos.getY() + 1.0));
        double cz = Math.max(targetPos.getZ(), Math.min(eyes.z, targetPos.getZ() + 1.0));
        double distSqToLog = eyes.distanceToSqr(cx, cy, cz);
        if (isSafeToCancel && !MovementHelper.avoidBreaking(bsi, targetPos.getX(), targetPos.getY(), targetPos.getZ(), state)) {
            if (distSqToLog <= reach * reach) {
                Optional<Rotation> rot = RotationUtils.reachable(ctx, targetPos, reach);
                if (rot.isPresent()) {
                    if (ensureBestToolOnHotbar(ctx.player(), state)) {
                        return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
                    }
                    baritone.getInputOverrideHandler().clearAllKeys();
                    baritone.getLookBehavior().updateTarget(rot.get(), true);
                    MovementHelper.switchToBestToolFor(ctx, state);
                    if (ctx.isLookingAt(targetPos)) {
                        activeDirectMissTicks = 0;
                        baritone.getInputOverrideHandler().setInputForceState(Input.CLICK_LEFT, true);
                        return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
                    }
                    if (++activeDirectMissTicks < 30) {
                        return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
                    }
                } else if (alreadyAtBase && activeDirectMissTicks < 28) {
                    // Only clear overhanging blocking leaves once we are ACTUALLY standing at the trunk base
                    // and the log is genuinely within reach (never interrupt walking to punch distant canopy leaves!)
                    activeDirectMissTicks++;
                    Rotation toLog = RotationUtils.calcRotationFromVec3d(eyes, VecUtils.getBlockPosCenter(targetPos), ctx.playerRotations());
                    net.minecraft.world.phys.HitResult hit = RayTraceUtils.rayTraceTowards(ctx.player(), toLog, reach);
                    if (hit instanceof net.minecraft.world.phys.BlockHitResult bhr) {
                        BlockPos blocker = bhr.getBlockPos();
                        BlockState blockerState = bsi.get0(blocker);
                        if (blockerState.getBlock() instanceof LeavesBlock
                                && !MovementHelper.avoidBreaking(bsi, blocker.getX(), blocker.getY(), blocker.getZ(), blockerState)) {
                            Optional<Rotation> leafRot = RotationUtils.reachable(ctx, blocker, reach);
                            if (leafRot.isPresent()) {
                                baritone.getInputOverrideHandler().clearAllKeys();
                                baritone.getLookBehavior().updateTarget(leafRot.get(), true);
                                MovementHelper.switchToBestToolFor(ctx, blockerState);
                                if (ctx.isLookingAt(blocker)) {
                                    baritone.getInputOverrideHandler().setInputForceState(Input.CLICK_LEFT, true);
                                }
                                return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
                            }
                        }
                    }
                }
            }
        }
        if (alreadyAtBase) {
            if (++activeDirectMissTicks >= 35) {
                scanner.blacklistBlock(targetPos);
                activeTreeLogs.remove(targetPos.asLong());
                clearActiveBlockTarget();
                return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
            }
        }
        Goal goal;
        if (targetPos.getY() - standY >= 2) {
            // Once the bottom 2 trunk logs are gone, step directly onto trunkBase so we look straight
            // up through the clear trunk shaft and cleanly reach upper logs up to baseY+6 without leaves in the way!
            boolean baseCleared = !HumanResourceScanner.ALL_LOG_BLOCKS.contains(bsi.get0(trunkBase).getBlock())
                    && !HumanResourceScanner.ALL_LOG_BLOCKS.contains(bsi.get0(trunkBase.above()).getBlock());
            goal = baseCleared ? new GoalBlock(trunkBase) : new GoalNear(trunkBase, 1);
        } else {
            goal = new GoalTwoBlocks(targetPos);
        }
        return new PathingCommandContext(
                goal,
                PathingCommandType.REVALIDATE_GOAL_AND_PATH,
                () -> new NaturalTerrainCalculationContext(baritone, false, HumanResourceScanner.ALL_LOG_BLOCKS)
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
                    if (ctx.isLookingAt(targetPos)) {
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
        return new PathingCommandContext(
                new GoalTwoBlocks(targetPos),
                PathingCommandType.REVALIDATE_GOAL_AND_PATH,
                () -> withoutThrowaway
                        ? new NaturalTerrainCalculationContext(baritone, true, preferredBreakBlocks, false, false)
                        : new NaturalTerrainCalculationContext(baritone, false, preferredBreakBlocks)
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
                () -> new NaturalTerrainCalculationContext(baritone, false, Collections.emptySet())
        );
    }

    public static boolean shouldTunnelForDrop(boolean onSurface, Item item) {
        return !onSurface && item != null && VALUABLE_UNDERGROUND_DROPS.contains(item);
    }

    private PathingCommand tryCollectMatchingDrop(
            BetterBlockPos feet,
            boolean calcFailed,
            double maxRadius,
            java.util.function.Predicate<Item> matcher
    ) {
        return tryCollectMatchingDrop(feet, calcFailed, maxRadius, matcher, false);
    }

    /**
     * Tracks cumulative attempt ticks per drop entity ID so transient Y/visibility oscillations
     * (such as stepping between Y=83 and Y=84 near a canopy drop at Y=86) never reset the drop
     * timeout counter back to zero. Once cumulative ticks exceed {@code tickLimit}, the entity ID
     * is permanently added to {@code unreachableIds}.
     */
    public static boolean recordDropAttemptAndCheckExpired(
            Map<Integer, Integer> attemptTicks,
            Set<Integer> unreachableIds,
            int entityId,
            int tickLimit
    ) {
        if (attemptTicks.size() >= 128 && !attemptTicks.containsKey(entityId)) {
            attemptTicks.clear();
        }
        int next = attemptTicks.getOrDefault(entityId, 0) + 1;
        if (next > tickLimit) {
            attemptTicks.remove(entityId);
            unreachableIds.add(entityId);
            return true;
        }
        attemptTicks.put(entityId, next);
        return false;
    }

    private PathingCommand tryCollectMatchingDrop(
            BetterBlockPos feet,
            boolean calcFailed,
            double maxRadius,
            java.util.function.Predicate<Item> matcher,
            boolean allowTunneling
    ) {
        return tryCollectMatchingDrop(feet, calcFailed, maxRadius, matcher, allowTunneling, Integer.MIN_VALUE);
    }

    private PathingCommand tryCollectMatchingDrop(
            BetterBlockPos feet,
            boolean calcFailed,
            double maxRadius,
            java.util.function.Predicate<Item> matcher,
            boolean allowTunneling,
            int minDropY
    ) {
        if (calcFailed && activeDropId >= 0) {
            unreachableDropIds.add(activeDropId);
            dropAttemptTicks.remove(activeDropId);
            activeDropId = -1;
            activeDropTicks = 0;
        }
        int dropTickLimit = allowTunneling ? 160 : 90;
        double maxSq = maxRadius * maxRadius;
        ItemEntity best = null;
        double bestSq = maxSq;
        for (Entity e : ctx.entities()) {
            if (!(e instanceof ItemEntity ie) || !ie.isAlive() || ie.getItem().isEmpty()) {
                continue;
            }
            if (unreachableDropIds.contains(ie.getId())
                    || InventoryJunkManager.isAlwaysJunk(ie.getItem().getItem())
                    || !matcher.test(ie.getItem().getItem())) {
                continue;
            }
            BlockPos pos = ie.blockPosition();
            if (pos.getY() > feet.y + 2 || pos.getY() < minDropY) {
                continue; // Skip items perched high on tree canopies or rolling down cave chasms
            }
            if (!allowTunneling && pos.getY() > feet.y
                    && ctx.world().getBlockState(pos.below()).is(BlockTags.LEAVES)) {
                continue; // Skip items resting on tree canopies above us on the surface
            }
            if (hasLavaIn3x3(pos)) {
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
        if (recordDropAttemptAndCheckExpired(dropAttemptTicks, unreachableDropIds, best.getId(), dropTickLimit)) {
            activeDropId = -1;
            activeDropTicks = 0;
            return null;
        }
        if (best.getId() != activeDropId) {
            activeDropId = best.getId();
            activeDropTicks = 0;
        } else {
            activeDropTicks++;
        }
        BlockPos dropPos = best.blockPosition();
        boolean tunnelForBest = shouldTunnelForDrop(!allowTunneling, best.getItem().getItem());
        // When tunneling underground for a valuable drop inside a 1x1 eye-level poke-hole (dropPos.y >= feet.y + 1),
        // also accept standing at dropPos.below() (horizontal magnet pickup radius 1.3m, vertical +/-1.5m vacuums it cleanly!).
        Goal dropGoal = (tunnelForBest && dropPos.getY() >= feet.y + 1)
                ? new GoalComposite(new GoalBlock(dropPos), new GoalBlock(dropPos.below()))
                : new GoalBlock(dropPos);
        return new PathingCommandContext(
                dropGoal,
                PathingCommandType.REVALIDATE_GOAL_AND_PATH,
                () -> new NaturalTerrainCalculationContext(baritone, tunnelForBest, Collections.emptySet())
        );
    }

    private boolean hasLavaIn3x3(BlockPos center) {
        if (ctx == null || ctx.world() == null || center == null) {
            return false;
        }
        BlockStateInterface bsi = baritone.bsi != null ? baritone.bsi : new BlockStateInterface(ctx);
        return hasLavaAroundOrBelow(bsi, center, 4);
    }

    /**
     * Pure lava-proximity filter for item drop collection: checks the 3x3 column around
     * {@code center} from {@code +1} down to {@code -downDepth} (4 blocks down) so drops resting
     * on thin/floating sand roofs over surface lava lakes or cave lava pockets are skipped cleanly!
     */
    public static boolean hasLavaAroundOrBelow(BlockStateInterface bsi, BlockPos center, int downDepth) {
        if (bsi == null || center == null) {
            return false;
        }
        int cx = center.getX();
        int cy = center.getY();
        int cz = center.getZ();
        int minDy = -Math.max(1, downDepth);
        for (int dx = -1; dx <= 1; dx++) {
            for (int dy = 1; dy >= minDy; dy--) {
                for (int dz = -1; dz <= 1; dz++) {
                    if (bsi.get0(cx + dx, cy + dy, cz + dz).is(Blocks.LAVA)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /**
     * Performs at most one gentle left/right forward glance ({@code -45°} then {@code +45°}) on
     * dry land when starting a fresh surface search with nothing in view. Never performs robotic
     * 360° spins and never interrupts walking when roaming waypoints advance.
     */
    private PathingCommand tickHumanLookScan(LocalPlayer player, boolean isSafeToCancel) {
        if (player == null || player.isInWater() || !isSafeToCancel || !player.onGround()) {
            return null;
        }
        if (!lookScanning) {
            lookScanning = true;
            lookScanBaseYaw = player.getYRot();
            lookScanStepIndex = 0;
            lookScanStepTicks = 0;
        }
        if (lookScanStepIndex >= LOOK_SCAN_STEPS) {
            return null; // Finished brief left/right glance -> roam continuously without re-spinning
        }
        baritone.getInputOverrideHandler().clearAllKeys();
        float offsetDeg = (lookScanStepIndex == 0) ? -58.0f : 58.0f;
        float targetYaw = lookScanBaseYaw + offsetDeg;
        baritone.getLookBehavior().updateTarget(new Rotation(targetYaw, 4.0f), true);
        int dynamicStepTicks = Math.max(
                LOOK_SCAN_STEP_TICKS + 4,
                (int) Math.ceil(65.0 / Math.max(10.0, Baritone.settings().slewMaxYawDegPerTick.value)) + 8
        );
        if (++lookScanStepTicks >= dynamicStepTicks) {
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
        return tickSurfaceRoam(bsi, feet, calcFailed, label, false);
    }

    private PathingCommand tickSurfaceRoam(
            BlockStateInterface bsi,
            BetterBlockPos feet,
            boolean calcFailed,
            String label,
            boolean seekingFood
    ) {
        if (surfaceFailAnchor != null && feet.distSqr(surfaceFailAnchor) >= 9) {
            surfaceCalcFailStreak = 0;
            surfaceFailAnchor = null;
        }
        if (calcFailed) {
            if (surfaceFailAnchor == null) {
                surfaceFailAnchor = feet.immutable();
            }
            surfaceCalcFailStreak++;
            surfaceRoam.chooseNextWaypoint(bsi, feet, seekingFood);
        }
        BlockPos wp = surfaceRoam.advanceIfReached(bsi, feet, seekingFood);
        statusText = "Diamond Loop: " + label + " -> " + wp.toShortString();

        Block under = bsi.get0(feet.below()).getBlock();
        Block atFeet = bsi.get0(feet).getBlock();
        boolean onCanopy = under instanceof LeavesBlock
                || HumanResourceScanner.ALL_LOG_BLOCKS.contains(under)
                || atFeet == Blocks.VINE
                || under == Blocks.VINE;
        if ((onCanopy && surfaceCalcFailStreak >= 1) || surfaceCalcFailStreak >= 2) {
            // Stranded on a tall tree canopy (e.g. taiga spruce spawn) or isolated cliff spire where
            // allowDownward=false returned openSet=0: permit safe downward digging through leaves/trunks
            // and normal surface step-downs until we get off the stranded perch!
            final int failLevel = surfaceCalcFailStreak;
            final boolean healthyForDrop = ctx != null && ctx.player() != null && ctx.player().getHealth() > 12.0f;
            return new PathingCommandContext(
                    new GoalNear(wp, 3),
                    PathingCommandType.REVALIDATE_GOAL_AND_PATH,
                    () -> {
                        CalculationContext ctxDown = new CalculationContext(baritone, true);
                        ctxDown.allowDownward = true;
                        if (failLevel >= 6 && healthyForDrop) {
                            ctxDown.maxFallHeightNoWater = Math.max(ctxDown.maxFallHeightNoWater, 5);
                        }
                        return ctxDown;
                    }
            );
        }
        final boolean waterCrossing = surfaceRoam.isCrossingWater();
        return new PathingCommandContext(
                new GoalNear(wp, 3),
                PathingCommandType.REVALIDATE_GOAL_AND_PATH,
                () -> new NaturalTerrainCalculationContext(baritone, false, Collections.emptySet())
                        .withWaterCrossing(waterCrossing)
        );
    }

    /**
     * Pure dusk/night surface detector: triggers 60 seconds before monster spawn (clock 11800,
     * sunset) and holds through dawn until undead catch fire (clock 23500), plus any storm/night
     * where {@code isDarkOutside} is true, so unarmored players duck underground BEFORE Skeletons
     * spawn instead of starting a 2-minute open-hilltop charcoal smelt right at sunset!
     */
    public static boolean isDarkOrDuskSurface(boolean isDarkOutside, long overworldClockTime) {
        if (isDarkOutside) {
            return true;
        }
        long mod = Math.floorMod(overworldClockTime, 24000L);
        return mod >= 11800L && mod <= 23500L;
    }

    /**
     * Pure monster-spawn night detector (clock 12300..23300 or storm/dark outside) when hostile
     * Desert Camel Husks, Parched, Skeletons, and Zombies actively spawn and roam the surface.
     */
    public static boolean isMonsterSpawnNight(boolean isDarkOutside, long overworldClockTime) {
        if (isDarkOutside) {
            return true;
        }
        long mod = Math.floorMod(overworldClockTime, 24000L);
        return mod >= 12300L && mod <= 23300L;
    }

    /**
     * Pure rule: when caught unarmored (armor == 0) and shieldless on an open surface during
     * monster-spawn night while trying to roam for wood/food with no locked target nearby, dig a
     * quick 3-block dry foxhole and wait safely out of LOS until dawn instead of roaming pitch-black
     * Deserts into Camel Husks and Parched (exact h3 29:50->31:48 fix!).
     */
    public static boolean shouldUseEmergencySurfaceNightFoxhole(
            boolean monsterNight,
            boolean activelyStarving,
            int armorValue,
            boolean hasHealthyShield,
            ActionType action,
            boolean hasLockedSurfaceTarget
    ) {
        return monsterNight
                && !activelyStarving
                && armorValue == 0
                && !hasHealthyShield
                && !hasLockedSurfaceTarget
                && (action == ActionType.GATHER_WOOD || action == ActionType.GATHER_FOOD);
    }

    public boolean isShelteredInNightFoxhole() {
        if (!active || !nightFoxholeActive || ctx == null || ctx.player() == null) {
            return false;
        }
        BlockStateInterface bsi = baritone.bsi != null ? baritone.bsi : new BlockStateInterface(ctx);
        BetterBlockPos feet = ctx.playerFeet();
        return isEnclosedInFoxhole(bsi, feet) || feet.y <= nightFoxholeSurfaceY - 2;
    }

    private PathingCommand tickEmergencySurfaceNightFoxhole(
            LocalPlayer player,
            BlockStateInterface bsi,
            BetterBlockPos feet,
            boolean isSafeToCancel
    ) {
        if (player.isInWater() || player.isInLava()) {
            return null;
        }
        boolean enclosed = isEnclosedInFoxhole(bsi, feet);
        if (enclosed || (nightFoxholeActive && feet.y <= nightFoxholeSurfaceY - 2)) {
            if (!nightFoxholeActive) {
                nightFoxholeActive = true;
                nightFoxholeSurfaceY = feet.y + 2;
            }
            if (isSafeToCancel && baritone.getPathingBehavior().getCurrent() != null) {
                baritone.getPathingBehavior().secretInternalSegmentCancel();
            }
            watchdogTicks = 0;
            watchdogPos = feet;
            baritone.getInputOverrideHandler().clearAllKeys();
            // Seal the 1x1 foxhole roof with a non-falling solid block (e.g. DIRT dug while making the
            // foxhole!) so roaming Husks/Zombies/Spiders can NEVER walk over the top and drop in on us
            // (exact h3 14:13 Husk-dropped-into-open-foxhole death fix!).
            if (tryPlaceFoxholeRoofCap(player, bsi, feet)) {
                statusText = "Diamond Loop: Sealing night foxhole roof";
                return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
            }
            statusText = "Diamond Loop: Sheltering in night foxhole until dawn";
            baritone.getInputOverrideHandler().setInputForceState(Input.SNEAK, true);
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        int dugSoFar = nightFoxholeActive ? Math.max(0, nightFoxholeSurfaceY - feet.y) : 0;
        if (!isSafeFoxholeColumn(bsi, feet, 2 - dugSoFar)) {
            return null;
        }
        if (!nightFoxholeActive) {
            nightFoxholeActive = true;
            nightFoxholeSurfaceY = feet.y;
        }
        if (isSafeToCancel && baritone.getPathingBehavior().getCurrent() != null) {
            baritone.getPathingBehavior().secretInternalSegmentCancel();
        }
        BlockPos digTarget = feet.below();
        BlockState digState = bsi.get0(digTarget);
        Vec3 aimTarget = new Vec3(digTarget.getX() + 0.5, digTarget.getY() + 0.9, digTarget.getZ() + 0.5);
        Rotation downRot = RotationUtils.calcRotationFromVec3d(ctx.playerHead(), aimTarget, ctx.playerRotations());
        watchdogTicks = 0;
        watchdogPos = feet;
        statusText = "Diamond Loop: Digging emergency night foxhole";
        baritone.getInputOverrideHandler().clearAllKeys();
        baritone.getLookBehavior().updateTarget(downRot, true, true);
        MovementHelper.switchToBestToolFor(ctx, digState);
        if (ctx.isLookingAt(digTarget) || player.getXRot() >= 70.0f) {
            baritone.getInputOverrideHandler().setInputForceState(Input.CLICK_LEFT, true);
        }
        return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
    }

    /**
     * Pure rule: returns {@code true} only for solid, non-falling building blocks suitable for
     * sealing a night foxhole roof overhead (e.g. DIRT, COBBLESTONE, PLANKS — NEVER SAND/GRAVEL
     * which would immediately fall onto our head and suffocate us!).
     */
    public static boolean isSafeFoxholeRoofBlock(Item item) {
        if (!(item instanceof net.minecraft.world.item.BlockItem bi)) {
            return false;
        }
        Block b = bi.getBlock();
        if (b instanceof net.minecraft.world.level.block.FallingBlock
                || b == Blocks.TNT
                || b == Blocks.CRAFTING_TABLE
                || b == Blocks.FURNACE) {
            return false;
        }
        return MovementHelper.isBlockNormalCube(b.defaultBlockState());
    }

    /**
     * Pure locator for sealing a 1x1 night foxhole roof at {@code feet.above(2)}:
     * returns {@code null} once {@code feet.above(2)} is already a solid roof cube; returns
     * {@code feet.above(2)} directly when it has a solid side wall to place against; otherwise
     * returns a rim block {@code feet.offset(dx, 2, dz)} above the solid wall so Tick 1 places a
     * side anchor and Tick 2 seals {@code feet.above(2)} overhead!
     */
    public static BlockPos findFoxholeRoofPlacement(BlockPos feet, BlockStateInterface bsi) {
        if (feet == null || bsi == null) {
            return null;
        }
        BlockPos roof = feet.above(2);
        BlockState roofState = bsi.get0(roof);
        if (MovementHelper.isBlockNormalCube(roofState)) {
            return null;
        }
        if (!roofState.canBeReplaced()) {
            return null;
        }
        Direction[] horiz = {Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST};
        for (Direction d : horiz) {
            BlockPos side = roof.relative(d);
            if (MovementHelper.canPlaceAgainst(bsi, side.getX(), side.getY(), side.getZ())) {
                return roof;
            }
        }
        for (Direction d : horiz) {
            BlockPos rim = roof.relative(d);
            BlockPos rimFloor = rim.below();
            if (bsi.get0(rim).canBeReplaced()
                    && MovementHelper.canPlaceAgainst(bsi, rimFloor.getX(), rimFloor.getY(), rimFloor.getZ())) {
                return rim;
            }
        }
        return null;
    }

    private boolean tryPlaceFoxholeRoofCap(LocalPlayer player, BlockStateInterface bsi, BetterBlockPos feet) {
        BlockPos placePos = findFoxholeRoofPlacement(feet, bsi);
        if (placePos == null || ctx == null || ctx.world() == null) {
            return false;
        }
        if (!ctx.world().getEntities(null, new net.minecraft.world.phys.AABB(placePos)).isEmpty()) {
            return false;
        }
        // Find a safe non-falling solid block on hotbar (or swap one onto hotbar from inventory)
        var inv = player.getInventory().getNonEquipmentItems();
        int hotbarSlot = -1;
        int invSlot = -1;
        for (int i = 0; i < Math.min(36, inv.size()); i++) {
            ItemStack st = inv.get(i);
            if (!st.isEmpty() && isSafeFoxholeRoofBlock(st.getItem())) {
                if (i < 9) {
                    hotbarSlot = i;
                    break;
                } else if (invSlot < 0) {
                    invSlot = i;
                }
            }
        }
        if (hotbarSlot < 0) {
            if (invSlot >= 0 && baritone.getInventoryBehavior() != null) {
                baritone.getInventoryBehavior().attemptToPutOnHotbar(invSlot, s -> false);
                return true;
            }
            return false;
        }
        BlockPos againstPos = null;
        Direction clickFace = null;
        if (placePos.equals(feet.above(2))) {
            for (Direction d : new Direction[]{Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST}) {
                BlockPos side = placePos.relative(d);
                if (MovementHelper.canPlaceAgainst(bsi, side.getX(), side.getY(), side.getZ())) {
                    againstPos = side;
                    clickFace = d.getOpposite();
                    break;
                }
            }
        } else {
            BlockPos rimFloor = placePos.below();
            if (MovementHelper.canPlaceAgainst(bsi, rimFloor.getX(), rimFloor.getY(), rimFloor.getZ())) {
                againstPos = rimFloor;
                clickFace = Direction.UP;
            }
        }
        if (againstPos == null || clickFace == null) {
            return false;
        }
        player.getInventory().setSelectedSlot(hotbarSlot);
        Vec3 hitPos = new Vec3(
                (placePos.getX() + againstPos.getX() + 1.0) * 0.5,
                (placePos.getY() + againstPos.getY() + 1.0) * 0.5,
                (placePos.getZ() + againstPos.getZ() + 1.0) * 0.5
        );
        Rotation rot = RotationUtils.calcRotationFromVec3d(ctx.playerHead(), hitPos, ctx.playerRotations());
        baritone.getLookBehavior().updateTarget(rot, true, true);
        if (LookBehavior.isWithinTolerance(ctx.playerRotations(), rot, 26.0f)
                || ctx.isLookingAt(againstPos)) {
            ctx.playerController().processRightClickBlock(
                    player, ctx.world(), net.minecraft.world.InteractionHand.MAIN_HAND,
                    new net.minecraft.world.phys.BlockHitResult(hitPos, clickFace, againstPos, false));
        }
        return true;
    }

    private static boolean isEnclosedInFoxhole(BlockStateInterface bsi, BlockPos feet) {
        int[][] dirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
        for (int[] d : dirs) {
            BlockState sFeet = bsi.get0(feet.getX() + d[0], feet.getY(), feet.getZ() + d[1]);
            BlockState sHead = bsi.get0(feet.getX() + d[0], feet.getY() + 1, feet.getZ() + d[1]);
            if (sFeet.isAir() || sFeet.canBeReplaced() || !sFeet.getFluidState().isEmpty()
                    || sHead.isAir() || sHead.canBeReplaced() || !sHead.getFluidState().isEmpty()) {
                return false;
            }
        }
        return true;
    }

    private static boolean isSafeFoxholeColumn(BlockStateInterface bsi, BlockPos feet, int remainingDepth) {
        int depth = Math.max(1, Math.min(2, remainingDepth));
        for (int dy = 1; dy <= depth; dy++) {
            BlockState st = bsi.get0(feet.getX(), feet.getY() - dy, feet.getZ());
            if (!isSoftFoxholeBlock(st.getBlock())) {
                return false;
            }
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    if (!bsi.get0(feet.getX() + dx, feet.getY() - dy, feet.getZ() + dz).getFluidState().isEmpty()) {
                        return false;
                    }
                }
            }
        }
        // Floor directly beneath the foxhole must be solid (never break into a cave or lava pocket!)
        BlockState floor = bsi.get0(feet.getX(), feet.getY() - depth - 1, feet.getZ());
        return !floor.isAir() && !floor.canBeReplaced() && floor.getFluidState().isEmpty();
    }

    private static boolean isSoftFoxholeBlock(Block b) {
        return b == Blocks.SAND || b == Blocks.RED_SAND || b == Blocks.DIRT
                || b == Blocks.GRASS_BLOCK || b == Blocks.COARSE_DIRT || b == Blocks.PODZOL
                || b == Blocks.ROOTED_DIRT || b == Blocks.GRAVEL || b == Blocks.CLAY
                || b == Blocks.MUD || b == Blocks.MYCELIUM || b == Blocks.SNOW_BLOCK;
    }

    /**
     * Pure rule: conserve sprint hunger during barren surface roaming whenever {@code foodLevel <= 10}
     * and the player carries zero edible/cookable food (regardless of day/night — combat/retreat preemption
     * restores {@code allowSprint=true} immediately in {@link #onTick(TickEvent)}!).
     */
    /**
     * Pure rule: after being preempted by CombatProcess or SafetyRetreatProcess on the surface while
     * lightly armored, hurt, or low on food, abandon and blacklist the active surface tree/crop/animal
     * target so we never march 10 times straight back into a Camel Husk / Skeleton guarding that tree!
     */
    public static boolean shouldAbandonSurfaceTargetOnThreat(int armorValue, float health, int foodLevel) {
        return armorValue < 12 || health <= 16.0f || foodLevel <= 8;
    }

    public static boolean shouldConserveSurfaceHunger(
            boolean onSurface,
            int foodLevel,
            int safeFoodNutrition,
            int rawFoodCookedNutrition
    ) {
        return onSurface && foodLevel <= 14 && (safeFoodNutrition + rawFoodCookedNutrition) < 8;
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
        boolean conserveIron = Baritone.settings().conserveIronToolsOnStone.value;
        boolean hasHealthyStonePickAnywhere = false;
        boolean hasBackupIronOrDiamondPickAnywhere = false;
        for (int i = 0; i < limit; i++) {
            ItemStack s = inv.get(i);
            if (s == null || s.isEmpty()) {
                continue;
            }
            if (conserveIron && !hasHealthyStonePickAnywhere && s.is(Items.STONE_PICKAXE)
                    && (!itemSaver || (s.getMaxDamage() - s.getDamageValue()) > saverThreshold)) {
                hasHealthyStonePickAnywhere = true;
            }
            if (!hasBackupIronOrDiamondPickAnywhere && ToolSet.isUsableBackupIronOrDiamondPick(s)) {
                hasBackupIronOrDiamondPickAnywhere = true;
            }
        }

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
            if (ToolSet.shouldConserveIronPickaxe(s, targetState, conserveIron, hasHealthyStonePickAnywhere)) {
                continue;
            }
            if (ToolSet.shouldSaveLowDiamondPickaxe(s, targetState, hasBackupIronOrDiamondPickAnywhere)) {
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
            if (ToolSet.shouldConserveIronPickaxe(s, targetState, conserveIron, hasHealthyStonePickAnywhere)) {
                continue;
            }
            if (ToolSet.shouldSaveLowDiamondPickaxe(s, targetState, hasBackupIronOrDiamondPickAnywhere)) {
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
            int dest = selectHotbarToolSwapSlot(inv, targetState, conserveIron, hasHealthyStonePickAnywhere);
            ctx.playerController().windowClick(invMenu.containerId, bestMainSlot, dest, ContainerInput.SWAP, player);
            player.getInventory().setSelectedSlot(dest);
            toolSwapCooldown = 4;
            return true;
        }
        return false;
    }

    /**
     * Picks the best hotbar slot (0..8) to receive a swapped-in tool from main inventory:
     * empty slot > replaced/conserved pickaxe slot > non-essential block slot > slot 0.
     * Avoids knocking swords, food, torches, or workstations off the hotbar during tool swaps.
     */
    public static int selectHotbarToolSwapSlot(
            List<ItemStack> inv,
            BlockState targetState,
            boolean conserveIron,
            boolean hasHealthyStonePickAnywhere
    ) {
        if (inv == null || inv.isEmpty()) {
            return 0;
        }
        int hotbarLimit = Math.min(9, inv.size());
        int conservedPickSlot = -1;
        int anyPickSlot = -1;
        int blockFallbackSlot = -1;
        for (int i = 0; i < hotbarLimit; i++) {
            ItemStack s = inv.get(i);
            if (s == null || s.isEmpty()) {
                return i;
            }
            if (conservedPickSlot < 0
                    && ToolSet.shouldConserveIronPickaxe(s, targetState, conserveIron, hasHealthyStonePickAnywhere)) {
                conservedPickSlot = i;
            }
            if (anyPickSlot < 0 && s.is(net.minecraft.tags.ItemTags.PICKAXES)) {
                anyPickSlot = i;
            }
            if (blockFallbackSlot < 0
                    && !s.is(net.minecraft.tags.ItemTags.SWORDS)
                    && !s.is(net.minecraft.tags.ItemTags.AXES)
                    && !s.is(Items.TORCH)
                    && !s.is(Items.SHIELD)
                    && !s.is(Items.CRAFTING_TABLE)
                    && !s.is(Items.FURNACE)
                    && !s.has(net.minecraft.core.component.DataComponents.FOOD)) {
                blockFallbackSlot = i;
            }
        }
        if (conservedPickSlot >= 0) {
            return conservedPickSlot;
        }
        if (anyPickSlot >= 0) {
            return anyPickSlot;
        }
        return blockFallbackSlot >= 0 ? blockFallbackSlot : 0;
    }

    private BlockPos findSpaciousWorkstationSpot(BlockStateInterface bsi, BetterBlockPos feet) {
        BlockPos best = searchDryWorkstationSpot(bsi, feet, 7, 1);
        if (best != null) {
            return best;
        }
        // If standing in water or on a narrow beach/cliff, expand search up to 32 blocks for real dry shore
        best = searchDryWorkstationSpot(bsi, feet, 32, 2);
        if (best != null) {
            return best;
        }
        // Never emit a floating mid-air block over open water/ocean!
        if (ctx != null && ctx.player() != null && ctx.player().isInWater()) {
            return null;
        }
        if (isOnSurface(feet)) {
            return null;
        }
        // Underground fallback in a tight 1x2 shaft: step 4 blocks back along the already-dug corridor
        int backX = -branchController.activeHeadingDirX(feet);
        int backZ = -branchController.activeHeadingDirZ(feet);
        if (backX == 0 && backZ == 0) {
            backX = -1;
        }
        return feet.offset(backX * 4, 0, backZ * 4);
    }

    /**
     * Pure helper: selects the staircase goal strictly from the stable waypoint {@code stairWp}
     * (NEVER from volatile {@code feet.y}!), so jumping from {@code Y=12} to {@code Y=13} mid-path
     * can never flip {@code GoalNear <-> GoalBlock} and cancel its own jump in an infinite stall loop.
     */
    public static Goal createStairGoal(BlockPos stairWp, int targetY, boolean stairBypassing) {
        return (!stairBypassing && targetY < 0 && stairWp.getY() == targetY)
                ? new GoalBlock(stairWp)
                : new GoalNear(stairWp, 1);
    }

    /**
     * Pure rule: dynamically enable {@code itemSaver} (threshold 15) when holding a Diamond Pickaxe
     * at {@code <= 20} durability alongside a healthy backup Iron/Diamond Pickaxe so Baritone switches
     * to the backup pickaxe instead of shattering the Diamond Pickaxe and losing 3 diamonds.
     */
    public static boolean shouldProtectLowDurabilityDiamondPick(SurvivalInventorySnapshot snap) {
        return snap != null
                && snap.bestPickaxeTier.meets(ToolTier.DIAMOND)
                && snap.bestPickaxeDurability <= 20
                && snap.healthyIronOrBetterPickaxes >= 1;
    }

    /**
     * Pure rule: enables {@code conserveIronToolsOnStone} both:
     * <ol>
     *     <li>above deepslate ({@code feetY >= 0}) during {@code MINE_IRON}, {@code DESCEND_TO_DIAMOND},
     *         and {@code RETURN_TO_SURFACE} whenever we don't hold a fresh Diamond Pickaxe (&gt; 250 dur), AND</li>
     *     <li>deep underground ({@code feetY < 0}, including {@code MINE_DIAMONDS}!) whenever we are down
     *         to our LAST Iron/Diamond Pickaxe at {@code <= 35} remaining durability (including preserved
     *         14..24 dur picks below the healthy floor), so {@link baritone.utils.ToolSet} uses our
     *         crafted Stone Pickaxe on plain deepslate/tuff/coal/iron and strictly reserves the last
     *         Iron/Diamond Pickaxe for diamond ore instead of shattering it and forcing an 18-minute
     *         climb back up to Y=16!</li>
     * </ol>
     */
    public static boolean shouldConserveIronToolsOnStone(
            ActionType action,
            int feetY,
            SurvivalInventorySnapshot snap
    ) {
        if (snap == null) {
            return false;
        }
        boolean miningOrTravelAction = action == ActionType.MINE_IRON
                || action == ActionType.DESCEND_TO_DIAMOND
                || action == ActionType.MINE_DIAMONDS
                || action == ActionType.RETURN_TO_SURFACE;
        if (!miningOrTravelAction) {
            return false;
        }
        if (feetY >= 0 && action != ActionType.MINE_DIAMONDS
                && (!snap.hasHealthyDiamondPickaxe() || snap.bestPickaxeDurability <= 250)) {
            return true;
        }
        return snap.healthyIronOrBetterPickaxes <= 1
                && snap.bestPickaxeTier.meets(ToolTier.IRON)
                && ((snap.hasHealthyIronOrBetterPickaxe() && snap.totalIronOrBetterPickaxeDurability <= 35)
                    || (!snap.hasHealthyIronOrBetterPickaxe() && snap.bestPickaxeDurability >= 14));
    }

    /**
     * Pure rule: after 2 unsuccessful underground workstation nudges (e.g. ping-ponging between two
     * narrow staircase steps), carve a fresh flat horizontal alcove instead of revisiting cramped steps.
     */
    public static boolean shouldCarveWorkstationAlcove(int consecutiveNudges, boolean underground) {
        return underground && consecutiveNudges >= 3;
    }

    /**
     * Pure helper: returns true if {@code cand} lies within 2 blocks of any already-tried workstation spot.
     */
    public static boolean isNearTriedWorkstationSpot(BlockPos cand, LongOpenHashSet triedSpots) {
        if (cand == null || triedSpots == null || triedSpots.isEmpty()) {
            return false;
        }
        for (long packed : triedSpots) {
            BlockPos p = BlockPos.of(packed);
            if (cand.distSqr(p) <= 4) {
                return true;
            }
        }
        return false;
    }

    private BlockPos searchDryWorkstationSpot(BlockStateInterface bsi, BetterBlockPos feet, int radius, int step) {
        BlockPos best = null;
        double bestScore = Double.NEGATIVE_INFINITY;
        int[][] cardinals = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
        int maxDistSq = radius * radius + 16;
        for (int dy = -2; dy <= 4; dy++) {
            for (int dx = -radius; dx <= radius; dx += step) {
                for (int dz = -radius; dz <= radius; dz += step) {
                    int distSq = dx * dx + dy * dy + dz * dz;
                    if (distSq < 4 || distSq > maxDistSq) {
                        continue;
                    }
                    BlockPos cand = feet.offset(dx, dy, dz);
                    if (isNearTriedWorkstationSpot(cand, triedWorkstationSpots)) {
                        continue;
                    }
                    BlockState at = bsi.get0(cand);
                    BlockState above = bsi.get0(cand.above());
                    BlockState below = bsi.get0(cand.below());
                    if (!at.isAir() || !above.isAir() || !at.getFluidState().isEmpty()
                            || !below.isSolidRender() || below.is(Blocks.LAVA)
                            || below.getBlock() instanceof LeavesBlock) {
                        continue;
                    }
                    // Count adjacent open floor tiles with full headroom where a crafting table / furnace can sit cleanly
                    int openNeighbors = 0;
                    for (int[] d : cardinals) {
                        BlockPos adj = cand.offset(d[0], 0, d[1]);
                        BlockState adjAt = bsi.get0(adj);
                        BlockState adjAbove = bsi.get0(adj.above());
                        BlockState adjBelow = bsi.get0(adj.below());
                        if (adjAt.canBeReplaced() && adjAt.getFluidState().isEmpty()
                                && adjAbove.canBeReplaced()
                                && adjBelow.isSolidRender() && !adjBelow.is(Blocks.LAVA)
                                && !(adjBelow.getBlock() instanceof LeavesBlock)) {
                            openNeighbors++;
                        }
                    }
                    if (openNeighbors == 0) {
                        continue;
                    }
                    double score = openNeighbors * 10.0 - Math.sqrt(distSq) * 1.5 + (dy > 0 ? 1.0 : 0.0);
                    if (score > bestScore) {
                        bestScore = score;
                        best = cand;
                    }
                }
            }
        }
        return best;
    }

    private LivingEntity resolveActiveAnimal(long now) {
        if (activeAnimalId < 0 || ctx == null || ctx.world() == null) {
            return null;
        }
        Entity e = ctx.world().getEntity(activeAnimalId);
        if (e instanceof LivingEntity living && HumanResourceScanner.isHuntableFoodAnimal(living)) {
            return living;
        }
        // Animal died (still in 20-tick MC death animation before spawning meat drop!) -> linger briefly to loot it!
        if (e instanceof LivingEntity dying && (!dying.isAlive() || dying.isDeadOrDying())) {
            recentKillDropPos = dying.blockPosition().immutable();
            recentKillWaitUntilTick = now + 26L;
        }
        activeAnimalId = -1;
        activeAnimalTicks = 0;
        return null;
    }

    /**
     * Pure watchdog movement check: during horizontal surface roaming ({@code GATHER_WOOD},
     * {@code GATHER_FOOD}, {@code GATHER_STONE}) or horizontal underground branch mining, require
     * genuine horizontal displacement ({@code dx^2 + dz^2 > 2}) or sustained vertical change
     * ({@code |dy| >= 4}) so bouncing ±2 blocks vertically on a vine/waterfall/ledge on the exact
     * same XZ tile can NEVER reset {@code watchdogTicks} indefinitely!
     */
    public static boolean hasMadeWatchdogProgress(
            Phase phase,
            boolean undergroundBranchMode,
            BlockPos anchor,
            BlockPos current
    ) {
        if (anchor == null || current == null) {
            return true;
        }
        int dx = current.getX() - anchor.getX();
        int dy = current.getY() - anchor.getY();
        int dz = current.getZ() - anchor.getZ();
        boolean horizontalPhase = phase == Phase.GATHER_WOOD
                || phase == Phase.GATHER_FOOD
                || phase == Phase.GATHER_STONE
                || ((phase == Phase.MINE_IRON || phase == Phase.MINE_DIAMONDS) && undergroundBranchMode);
        if (horizontalPhase) {
            return (dx * dx + dz * dz) > 2 || Math.abs(dy) >= 4;
        }
        return (dx * dx + dy * dy + dz * dz) > 2;
    }

    private void updateWatchdog(BlockStateInterface bsi, BetterBlockPos feet) {
        if (phase == Phase.DISCARD_JUNK || phase == Phase.CRAFT_OR_SMELT || lookScanning || pokeAnchorFeet != null) {
            watchdogPos = feet;
            watchdogTicks = 0;
            return;
        }
        if (watchdogPos == null || hasMadeWatchdogProgress(phase, undergroundBranchMode, watchdogPos, feet)) {
            watchdogPos = feet;
            watchdogTicks = 0;
            return;
        }
        int stallLimitTicks = computeWatchdogStallLimit(
                phase,
                feet.y,
                ctx != null && ctx.player() != null
                        && ToolTier.pickaxeTierOf(ctx.player().getMainHandItem().getItem()) == ToolTier.NONE
        );
        // Never abort an active bare-hand escape mid-block-break (a 3-block bare-hand stone step takes
        // 450 ticks and deepslate takes 900 ticks — rotating 90 deg at 420 ticks spins in place forever!)
        if (stallLimitTicks > 200 && ctx != null && ctx.minecraft() != null
                && ctx.minecraft().gameMode != null && ctx.minecraft().gameMode.isDestroying()
                && watchdogTicks < stallLimitTicks + 240) {
            return;
        }
        if (++watchdogTicks > stallLimitTicks) {
            // Break out of any unexpected stall cleanly (including all remaining unreachable logs of a stalled tree!)
            if (activeBlockTarget != null) {
                scanner.blacklistBlock(activeBlockTarget);
                clearActiveBlockTarget();
            }
            if (!activeTreeLogs.isEmpty()) {
                var it = activeTreeLogs.iterator();
                while (it.hasNext()) {
                    scanner.blacklistBlock(BlockPos.of(it.nextLong()));
                }
                activeTreeLogs.clear();
            }
            if (activeAnimalId >= 0) {
                scanner.blacklistEntity(activeAnimalId);
                activeAnimalId = -1;
                activeAnimalTicks = 0;
            }
            if (activeDropId >= 0) {
                unreachableDropIds.add(activeDropId);
                dropAttemptTicks.remove(activeDropId);
                activeDropId = -1;
                activeDropTicks = 0;
            }
            if (veinMiner.hasActiveVein()) {
                veinMiner.blacklistActiveVein();
            }
            int activeBaseTargetY = resolveWatchdogTargetY(
                    phase,
                    Integer.MIN_VALUE,
                    Baritone.settings().diamondLoopIronTargetY.value,
                    clampTargetY(Baritone.settings().diamondLoopTargetY.value)
            );
            if (activeBaseTargetY != Integer.MIN_VALUE) {
                if (undergroundBranchMode) {
                    // Pivot gallery 90° AT the active underground base targetY (Y=16 during MINE_IRON,
                    // Y=-54 during MINE_DIAMONDS), escalating vertically if all 4 horizontal dirs failed!
                    branchController.abortGalleryDirectionForDrift(
                            feet,
                            activeBaseTargetY,
                            Baritone.settings().diamondLoopBranchSpacing.value,
                            Baritone.settings().diamondLoopBranchLength.value
                    );
                } else {
                    branchController.nextStairWaypoint(
                            feet, branchController.effectiveTargetY(activeBaseTargetY), true, false);
                }
            } else if (phase == Phase.RETURN_TO_SURFACE) {
                if (oceanEscapeDirIndex >= 0) {
                    oceanEscapeDirIndex = (oceanEscapeDirIndex + 1) & 3;
                    lastOceanEscapeDir = oceanEscapeDirIndex;
                    oceanEscapeStartPos = feet.immutable();
                    oceanEscapeMinY = feet.y;
                    oceanEscapeWaypoint = null;
                } else {
                    branchController.nextStairWaypoint(feet, Math.max(70, feet.y + 14), true, false);
                }
            }
            if (phase == Phase.GATHER_WOOD || phase == Phase.GATHER_FOOD || phase == Phase.GATHER_STONE) {
                surfaceCalcFailStreak = Math.max(surfaceCalcFailStreak + 2, 2);
                surfaceFailAnchor = feet.immutable();
                surfaceRoam.chooseNextWaypoint(bsi, feet, phase == Phase.GATHER_FOOD);
            } else {
                surfaceRoam.reset();
            }
            // Cancel ONLY the stuck PathExecutor segment (NOT DiamondLoopProcess!) so floating-in-water
            // or ledge-hang movements where isSafeToCancel == false (e.g. h3 04:30-08:10 4-min bob at
            // (-89,62/63,-22)!) immediately yield to the newly rotated waypoint after 10s!
            if (baritone != null && baritone.getPathingBehavior() != null) {
                baritone.getPathingBehavior().secretInternalSegmentCancel();
            }
            stopLookScan();
            watchdogTicks = 0;
        }
    }

    /**
     * Pure helper: computes watchdog stall threshold so 3-block bare-hand stone/deepslate steps during
     * {@link Phase#RETURN_TO_SURFACE} (450t stone, 900t deepslate) are NEVER aborted mid-break!
     */
    public static int computeWatchdogStallLimit(Phase phase, int feetY, boolean bareHanded) {
        if (phase == Phase.RETURN_TO_SURFACE && bareHanded) {
            return feetY < 0 ? 1000 : 700;
        }
        return 200;
    }

    /**
     * Resolves the active underground mining target Y for {@link #updateWatchdog}, or
     * {@link Integer#MIN_VALUE} when not in an underground mining/descent phase. Prevents the
     * watchdog from clobbering {@code MINE_IRON}'s {@code Y=16} branch state with {@code Y=-54}.
     */
    public static int resolveWatchdogTargetY(Phase phase, int undergroundBranchTargetY, int ironTargetY, int diamondTargetY) {
        if (phase == Phase.MINE_IRON) {
            return undergroundBranchTargetY != Integer.MIN_VALUE ? undergroundBranchTargetY : ironTargetY;
        }
        if (phase == Phase.MINE_DIAMONDS || phase == Phase.DESCEND_TO_DIAMOND) {
            return undergroundBranchTargetY != Integer.MIN_VALUE ? undergroundBranchTargetY : diamondTargetY;
        }
        return Integer.MIN_VALUE;
    }

    private boolean hasHostileCaveAhead(LocalPlayer player, BetterBlockPos feet, int dirX, int dirZ, boolean lowGear) {
        if (ctx == null || ctx.world() == null || player == null || feet == null || isOnSurface(feet)) {
            return false;
        }
        int aheadCount = 0;
        int threshold = lowGear ? 2 : 4;
        for (Entity e : ctx.entities()) {
            if (!(e instanceof Enemy) || !(e instanceof LivingEntity living) || !living.isAlive()) {
                continue;
            }
            // Ignore surface mobs under open sky; only detect dark cave threats
            if (ctx.world().getBrightness(LightLayer.SKY, living.blockPosition()) >= 8) {
                continue;
            }
            double dx = living.getX() - (feet.x + 0.5);
            double dy = living.getY() - feet.y;
            double dz = living.getZ() - (feet.z + 0.5);
            if (dy < -9.0 || dy > 4.0) {
                continue;
            }
            double horizSq = dx * dx + dz * dz;
            if (horizSq > 12.0 * 12.0) {
                continue;
            }
            // Count mobs positioned ahead in our mining heading (or directly below our staircase shaft)
            double along = dx * dirX + dz * dirZ;
            if (along >= -1.0 || horizSq <= 25.0) {
                if (lowGear && (living instanceof Creeper || living instanceof AbstractSkeleton)) {
                    return true;
                }
                aheadCount++;
                if (aheadCount >= threshold) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean isOnSurface(BetterBlockPos feet) {
        if (ctx == null || ctx.world() == null || ctx.player() == null || feet == null) {
            return false;
        }
        int solidWallsAtEye = 0;
        boolean neighborSeesSky = false;
        for (Direction dir : Direction.Plane.HORIZONTAL) {
            BlockPos adj = feet.relative(dir);
            if (ctx.world().getBlockState(adj.above()).isSolidRender()) {
                solidWallsAtEye++;
            }
            if (ctx.world().canSeeSky(adj)) {
                neighborSeesSky = true;
            }
        }
        boolean canSeeSky = ctx.world().canSeeSky(feet);
        int sky = ctx.world().getBrightness(LightLayer.SKY, feet);
        // Pale Garden / Dark Forest dense overlapping canopies block canSeeSky and drop skyLight < 6;
        // never flip prevSurfaceState from true -> false when the roof overhead at Y >= 60 is leaves/logs!
        boolean underTreeCanopy = false;
        if (surfaceState && !canSeeSky && feet.y >= 60) {
            for (int dy = 2; dy <= 14; dy++) {
                BlockState above = ctx.world().getBlockState(feet.above(dy));
                if (!above.isAir()) {
                    Block b = above.getBlock();
                    underTreeCanopy = b instanceof LeavesBlock || HumanResourceScanner.ALL_LOG_BLOCKS.contains(b);
                    break;
                }
            }
        }
        surfaceState = underTreeCanopy || evaluateSurfaceState(
                surfaceState,
                feet.y,
                ctx.player().onGround(),
                canSeeSky,
                neighborSeesSky,
                sky,
                solidWallsAtEye
        );
        return surfaceState;
    }

    /**
     * Returns true when returning toward the recorded {@code surfaceEntryPos} is meaningful and safe:
     * shallow underground ({@code feet.y >= 10}), within 32 blocks horizontally of the entry shaft,
     * AND strictly more than 4 blocks away in 3D ({@code distSqr > 16}).
     * From deep deepslate ({@code feet.y < 10}) or far horizontally ({@code > 32} blocks), global A*
     * to a distant surface anchor routes through open dark monster-filled caves for hundreds of blocks
     * and takes seconds of pathfinding; staircasing straight up through solid rock is vastly safer!
     */
    public static boolean shouldUseSurfaceEntryAnchor(BetterBlockPos feet, BlockPos entry) {
        if (feet == null || entry == null) {
            return false;
        }
        if (feet.y < 10) {
            return false;
        }
        if (feet.distSqr(entry) <= 16) {
            return false;
        }
        long dx = entry.getX() - feet.x;
        long dz = entry.getZ() - feet.z;
        return dx * dx + dz * dz <= 32L * 32L;
    }

    /**
     * Pure surface-vs-underground state transition with hysteresis:
     * never flips from underground ({@code prevSurfaceState=false}) to surface while airborne
     * mid-jump/mid-pillar, and requires exiting enclosed 2+ walled pits/trenches below Y=63
     * before handing control to surface phases ({@code GATHER_WOOD} / {@code GATHER_FOOD}).
     */
    public static boolean evaluateSurfaceState(
            boolean prevSurfaceState,
            int feetY,
            boolean onGround,
            boolean canSeeSky,
            boolean neighborSeesSky,
            int skyLight,
            int solidWallsAtEye
    ) {
        if (feetY < 52) {
            return false;
        }
        if (solidWallsAtEye >= 3 && feetY < 63) {
            // Already on the surface stepping through a narrow 1-wide notch/step-up at Y=58..62
            // under open sky (or bright 1-block overhang beside open sky): stay on surface instead
            // of 1-block ping-ponging forever with RETURN_TO_SURFACE (exact h3 39:40-56:00 fix!).
            if (prevSurfaceState && feetY >= 58 && solidWallsAtEye == 3
                    && (canSeeSky || (neighborSeesSky && skyLight >= 10))) {
                return true;
            }
            return false;
        }
        if (prevSurfaceState) {
            if (canSeeSky) {
                return true;
            }
            return (skyLight >= 6 || neighborSeesSky) && feetY >= 56;
        }
        if (!onGround) {
            return false;
        }
        if (solidWallsAtEye >= 2 && feetY < 63) {
            return false;
        }
        if (canSeeSky) {
            return true;
        }
        return skyLight >= 12 && feetY >= 58 && solidWallsAtEye <= 1;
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
        // Account for temporarily placed portable workstations sitting nearby (radius 32 matches
        // craftWorkstationSearchRadius so combat dragging us 15-30m away never crafts duplicate
        // tables/furnaces, and ctx.world() prunes any workstation blown up by a Creeper!).
        boolean placedTable = false;
        int placedFurnaces = 0;
        CraftProcess craftProc = baritone != null ? baritone.getCraftProcess() : null;
        if (craftProc != null && craftProc.workstationSession().hasPlacedWorkstations()) {
            BetterBlockPos feet = ctx.playerFeet();
            double wsRadius = Math.max(16.0, Baritone.settings().craftWorkstationSearchRadius.value);
            placedTable = craftProc.workstationSession().hasPlacedWorkstationNear(WorkstationKind.CRAFTING_TABLE, feet, wsRadius, ctx.world());
            placedFurnaces = craftProc.workstationSession().countPlacedWorkstationsNear(WorkstationKind.FURNACE, feet, wsRadius, ctx.world());
        }
        return SurvivalInventorySnapshot.from(
                player.getInventory().getNonEquipmentItems(),
                player.getOffhandItem(),
                worn,
                minBootstrap,
                minHealthy,
                placedTable,
                placedFurnaces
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

    /**
     * Pure baseline iron-armor gate before deep descent: secures at least Iron Chestplate (6 armor)
     * plus Shield + 2 healthy Iron Pickaxes (15 iron total) before descending, while still crafting
     * opportunistic Iron Boots from any surplus iron without stalling 7-10 extra minutes at Y=16 on
     * iron-sparse chunks.
     */
    public static int resolveMinArmorPiecesBeforeDeep(int settingValue, boolean hardDifficulty) {
        int base = Math.max(0, Math.min(4, settingValue));
        return hardDifficulty ? Math.max(1, base) : base;
    }

    private static Config buildConfigFromSettings(boolean hardDifficulty) {
        Settings s = Baritone.settings();
        Config d = Config.defaults();
        int minArmorPieces = resolveMinArmorPiecesBeforeDeep(s.diamondLoopMinArmorPiecesBeforeDeep.value, hardDifficulty);
        return new Config(
                s.diamondLoopTargetY.value,
                s.diamondLoopIronTargetY.value,
                s.diamondLoopCraftDiamondPickaxe.value,
                Math.max(3, s.diamondLoopDiamondPickaxeReserve.value),
                s.diamondLoopCraftArmor.value,
                s.diamondLoopCraftShield.value,
                s.diamondLoopAutoDiscardJunk.value,
                160, // 40 logs (1 single inventory stack, ~20s extra on Day 1) -> ~85 min uninterrupted underground torch endurance without late surface climbs! (capped at 48-56p on dark nights and 28-48p on late restocks)
                d.undergroundMinWoodPlanks(),
                48, // ~6 cooked meats (~15s extra on Day 1) -> full-run underground food endurance without 55-minute surface food climbs! (still capped at 24 on dark nights and 16 on late restocks)
                d.undergroundMinFoodNutrition(),
                d.surfaceMinTorches(),
                d.undergroundMinTorches(),
                Math.max(1, s.diamondLoopMinIronPickaxesBeforeDeep.value),
                minArmorPieces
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
        // Baseline mob-proof torch spacing (dynamically tightened to light=5, spacing=8 in MINE_DIAMONDS branch mode!)
        if (s.humanTorchLightThreshold.value < 3 || s.humanTorchLightThreshold.value > 5) {
            s.humanTorchLightThreshold.value = 3;
        }
        if (s.humanTorchMinSpacing.value < 8 || s.humanTorchMinSpacing.value > 10) {
            s.humanTorchMinSpacing.value = 10;
        }
        s.avoidance.value = true;
        s.autoCombat.value = true;
        s.combatAutoArmor.value = true;
        s.combatAutoTotem.value = true;
        s.combatUseShield.value = true;
        s.combatAutoEat.value = true;
        // DiamondLoop crafts unenchanted replacement pickaxes proactively at <= 24 durability;
        // disabling itemSaver prevents dead 10-dur tools from clogging 7+ inventory slots or forcing
        // bare-fist stone mining / bare-hand furnace destruction during emergencies.
        s.itemSaver.value = false;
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
        s.craftAllowPlaceWorkstations.value = true;
        s.craftPickupPlacedWorkstations.value = true;
        s.pauseMiningForFallingBlocks.value = true;
    }

    private void snapshotUserSettingsIfNeeded() {
        if (savedUserSettings != null) {
            return;
        }
        Settings s = Baritone.settings();
        Map<Settings.Setting<?>, Object> snap = new LinkedHashMap<>();
        Settings.Setting<?>[] managed = {
                s.humanMode, s.freeLook, s.blockFreeLook, s.slewRateAiming,
                s.slewMaxYawDegPerTick, s.slewMaxPitchDegPerTick, s.slewMaxAccelDegPerTickSq,
                s.smoothLook, s.turnPenalty, s.randomLooking, s.randomLooking113,
                s.humanReactionDelayTicks, s.humanEatHungerThreshold, s.humanTorchLightThreshold,
                s.humanTorchMinSpacing, s.humanIdleGlances,
                s.humanAutoRetreat, s.humanAutoEat, s.humanAutoTorch, s.avoidance,
                s.autoCombat, s.combatAutoArmor, s.combatAutoTotem, s.combatUseShield,
                s.combatAutoEat, s.combatRetreatHealth, s.humanRetreatHealthThreshold,
                s.allowInventory, s.allowBreak, s.allowPlace, s.itemSaver,
                s.itemSaverThreshold, s.conserveIronToolsOnStone, s.craftAllowPlaceWorkstations,
                s.craftPickupPlacedWorkstations, s.pauseMiningForFallingBlocks
        };
        for (Settings.Setting<?> st : managed) {
            snap.put(st, st.value);
        }
        savedUserSettings = snap;
    }

    @SuppressWarnings("unchecked")
    private void restoreUserSettings() {
        if (savedUserSettings == null) {
            return;
        }
        for (Map.Entry<Settings.Setting<?>, Object> e : savedUserSettings.entrySet()) {
            ((Settings.Setting<Object>) e.getKey()).value = e.getValue();
        }
        savedUserSettings = null;
    }

    private void onPhaseChanged(Phase from, Phase to) {
        clearActiveBlockTarget();
        clearActivePoke();
        activeTreeLogs.clear();
        activeAnimalId = -1;
        activeAnimalTicks = 0;
        recentKillDropPos = null;
        recentKillWaitUntilTick = 0L;
        activeDropId = -1;
        activeDropTicks = 0;
        stopLookScan();
        discardYawChosen = false;
        discardCountThisSweep = 0;
        if (to == Phase.GATHER_FOOD || (from == Phase.RETURN_TO_SURFACE && to == Phase.GATHER_WOOD)) {
            surfaceRoam.clearActiveWaypoint();
        }
        if (to == Phase.MINE_DIAMONDS || to == Phase.MINE_IRON) {
            branchController.resetStair();
            if ((from == Phase.MINE_IRON && to == Phase.MINE_DIAMONDS)
                    || (from == Phase.MINE_DIAMONDS && to == Phase.MINE_IRON)) {
                branchController.resetBranch();
                veinMiner.clear();
            }
        }
        if (to == Phase.RETURN_TO_SURFACE) {
            branchController.resetStair();
            branchController.resetBranch();
            veinMiner.clear();
            oceanEscapeDirIndex = -1;
            lastOceanEscapeDir = -1;
            lastOceanEscapeY = Integer.MIN_VALUE;
            oceanEscapeWaypoint = null;
            oceanEscapeStartPos = null;
            oceanEscapeMinY = Integer.MIN_VALUE;
            lastOceanEscapePivotPos = null;
            oceanEscapePivotsAtPos = 0;
            oceanEscapeHazardPivots = 0;
            oceanEscapeCooldownUntilY = Integer.MIN_VALUE;
            oceanEscapeBestProj = Integer.MIN_VALUE;
            oceanEscapeStallTicks = 0;
            oceanEscapeTriedMask = 0;
            dryDescentTarget = null;
            dryDescentTargetTicks = 0;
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
        dropAttemptTicks.clear();
        clearActiveBlockTarget();
        activeTreeLogs.clear();
        scanThrottleCounter = 0;
        activeAnimalId = -1;
        activeAnimalTicks = 0;
        recentKillDropPos = null;
        recentKillWaitUntilTick = 0L;
        activeDropId = -1;
        activeDropTicks = 0;
        lastWorkstationNudgeGoal = null;
        workstationNudgeStart = null;
        workstationNudgeTicks = 0;
        workstationNudgeAllowMine = false;
        consecutiveWorkstationNudges = 0;
        triedWorkstationSpots.clear();
        pendingCraftItem = null;
        consecutiveWorkstationPlaceFails = 0;
        stopLookScan();
        discardYawChosen = false;
        discardCountThisSweep = 0;
        woodSearchTicks = 0;
        woodExhaustedUntil = 0L;
        woodExhaustedPos = null;
        surfaceWoodExhaustionCount = 0;
        foodSearchTicks = 0;
        foodExhaustedUntil = 0L;
        foodExhaustedPos = null;
        surfaceFoodExhaustionCount = 0;
        nightFoxholeActive = false;
        nightFoxholeSurfaceY = 0;
        nightFoxholeExitTarget = null;
        nightFoxholeExitTicks = 0;
        watchdogPos = null;
        watchdogTicks = 0;
        toolSwapCooldown = 0;
        drowningEscapeActive = false;
        underwaterStuckTicks = 0;
        drowningEscapeDir = 0;
        surfaceCalcFailStreak = 0;
        surfaceFailAnchor = null;
        oceanEscapeDirIndex = -1;
        lastOceanEscapeDir = -1;
        lastOceanEscapeY = Integer.MIN_VALUE;
        oceanEscapeWaypoint = null;
        oceanEscapeStartPos = null;
        oceanEscapeMinY = Integer.MIN_VALUE;
        lastOceanEscapePivotPos = null;
        oceanEscapePivotsAtPos = 0;
        oceanEscapeHazardPivots = 0;
        oceanEscapeCooldownUntilY = Integer.MIN_VALUE;
        oceanEscapeBestProj = Integer.MIN_VALUE;
        oceanEscapeStallTicks = 0;
        oceanEscapeTriedMask = 0;
        dryDescentTarget = null;
        dryDescentTargetTicks = 0;
        overheadDetourTarget = null;
        overheadDetourTicks = 0;
        pokedStationMask.clear();
        lastHandledLavaEscapeTick = Long.MIN_VALUE;
        clearActivePoke();
        postCombatRecoveryUntil = 0L;
        suppressExposedCaveOreUntil = 0L;
        postCombatHealHoldTicks = 0;
        surfaceState = true;
        undergroundBranchMode = false;
        undergroundBranchTargetY = Integer.MIN_VALUE;
    }

    /**
     * Pure rule: never try to staircase down into an open ocean or river! Whenever we need to
     * descend from surface/sea-level ({@code feetY >= 54 && feetY > targetY}) while floating in
     * water or standing over open surface water, swim to dry inland ground first instead of
     * burning 40+ seconds trying to dig a staircase through ocean water!
     */
    public static boolean isWaterDescentBlocked(
            boolean playerInWater,
            boolean feetInWater,
            boolean belowInWater,
            boolean seeSky,
            int feetY,
            int targetY
    ) {
        return feetY > targetY && feetY >= 54
                && (playerInWater || feetInWater || (belowInWater && seeSky));
    }

    private static boolean hasDescendingWaterAhead(
            BlockStateInterface bsi,
            BetterBlockPos feet,
            int dx,
            int dz,
            int steps
    ) {
        if (bsi == null || feet == null || (dx == 0 && dz == 0)) {
            return false;
        }
        for (int k = 1; k <= steps; k++) {
            int nx = feet.x + dx * k;
            int ny = feet.y - k;
            int nz = feet.z + dz * k;
            if (MovementHelper.isWater(bsi.get0(nx, ny, nz))
                    || MovementHelper.isWater(bsi.get0(nx, ny + 1, nz))) {
                return true;
            }
        }
        return false;
    }

    private static boolean isDryDescentColumn(BlockStateInterface bsi, int x, int z, int topSearchY) {
        if (!bsi.worldContainsLoadedChunk(x, z)) {
            return false;
        }
        int topSolid = Integer.MIN_VALUE;
        for (int y = Math.min(topSearchY, 128); y >= 62; y--) {
            BlockState st = bsi.get0(x, y, z);
            if (st.isAir() || st.canBeReplaced()) {
                continue;
            }
            Block b = st.getBlock();
            if (b instanceof net.minecraft.world.level.block.LeavesBlock
                    || b == Blocks.VINE
                    || b == Blocks.SNOW) {
                continue;
            }
            topSolid = y;
            break;
        }
        if (topSolid < 62) {
            return false;
        }
        BlockState floor = bsi.get0(x, topSolid, z);
        if (MovementHelper.isLiquid(floor)
                || floor.getBlock() == Blocks.ICE
                || floor.getBlock() == Blocks.PACKED_ICE
                || floor.getBlock() == Blocks.BLUE_ICE
                || NaturalTerrainCalculationContext.isContactHazardBlock(floor.getBlock())) {
            return false;
        }
        if (MovementHelper.isLiquid(bsi.get0(x, topSolid + 1, z))
                || !bsi.get0(x, topSolid + 1, z).canBeReplaced()
                || MovementHelper.isLiquid(bsi.get0(x, topSolid + 2, z))
                || !bsi.get0(x, topSolid + 2, z).canBeReplaced()) {
            return false;
        }
        if (MovementHelper.isLiquid(bsi.get0(x, topSolid - 1, z))
                || MovementHelper.isLiquid(bsi.get0(x, topSolid - 2, z))) {
            return false;
        }
        // Require a 3x3 dry collar around the landing spot so we never pick a 1-block ocean rock
        for (int ox = -1; ox <= 1; ox++) {
            for (int oz = -1; oz <= 1; oz++) {
                if (MovementHelper.isLiquid(bsi.get0(x + ox, topSolid, z + oz))
                        || MovementHelper.isLiquid(bsi.get0(x + ox, topSolid + 1, z + oz))) {
                    return false;
                }
            }
        }
        return true;
    }

    private static BlockPos findDryDescentSpotAt(BlockStateInterface bsi, int x, int z, int topSearchY) {
        if (!isDryDescentColumn(bsi, x, z, topSearchY)) {
            return null;
        }
        for (int y = Math.min(topSearchY, 128); y >= 62; y--) {
            BlockState st = bsi.get0(x, y, z);
            if (st.isAir() || st.canBeReplaced()) {
                continue;
            }
            Block b = st.getBlock();
            if (b instanceof net.minecraft.world.level.block.LeavesBlock
                    || b == Blocks.VINE
                    || b == Blocks.SNOW) {
                continue;
            }
            return new BlockPos(x, y + 1, z);
        }
        return null;
    }

    private BlockPos findNearestDryDescentSite(BlockStateInterface bsi, BetterBlockPos feet, int maxRadius) {
        int topSearchY = Math.min(128, Math.max(feet.y + 24, 96));
        for (int r = 4; r <= maxRadius; r += 4) {
            int samples = Math.max(16, r);
            BlockPos best = null;
            double bestDistSq = Double.POSITIVE_INFINITY;
            for (int i = 0; i < samples; i++) {
                double ang = (2.0 * Math.PI * i) / samples;
                int tx = feet.x + (int) Math.round(Math.cos(ang) * r);
                int tz = feet.z + (int) Math.round(Math.sin(ang) * r);
                BlockPos spot = findDryDescentSpotAt(bsi, tx, tz, topSearchY);
                if (spot != null) {
                    double dSq = feet.distSqr(spot);
                    if (dSq < bestDistSq) {
                        bestDistSq = dSq;
                        best = spot;
                    }
                }
            }
            if (best != null) {
                return best;
            }
        }
        return null;
    }

    private PathingCommand tickSwimToDryLandForDescent(
            LocalPlayer player,
            BlockStateInterface bsi,
            BetterBlockPos feet,
            boolean calcFailed
    ) {
        if (dryDescentTarget != null) {
            if (calcFailed || ++dryDescentTargetTicks > 240 || feet.distSqr(dryDescentTarget) <= 4) {
                dryDescentTarget = null;
                dryDescentTargetTicks = 0;
            }
        }
        if (dryDescentTarget == null) {
            dryDescentTarget = findNearestDryDescentSite(bsi, feet, 96);
            dryDescentTargetTicks = 0;
        }
        if (dryDescentTarget != null) {
            statusText = "Diamond Loop: Swimming to dry land before descending -> " + dryDescentTarget.toShortString();
            final BlockPos target = dryDescentTarget;
            return new PathingCommandContext(
                    new GoalNear(target, 2),
                    PathingCommandType.REVALIDATE_GOAL_AND_PATH,
                    () -> new NaturalTerrainCalculationContext(baritone, false, Collections.emptySet()).withWaterCrossing(true)
            );
        }
        // Vast open ocean with no dry shore loaded within 96 blocks -> swim steadily outward until shore loads!
        if (calcFailed) {
            surfaceRoam.chooseNextWaypoint(bsi, feet, false);
        }
        BlockPos roamSwim = surfaceRoam.advanceIfReached(bsi, feet, false);
        if (roamSwim == null) {
            roamSwim = new BlockPos(feet.x + 28, feet.y, feet.z);
        }
        statusText = "Diamond Loop: Crossing open water to find dry land -> " + roamSwim.toShortString();
        return new PathingCommandContext(
                new GoalNear(roamSwim, 3),
                PathingCommandType.REVALIDATE_GOAL_AND_PATH,
                () -> new NaturalTerrainCalculationContext(baritone, false, Collections.emptySet()).withWaterCrossing(true)
        );
    }

    /**
     * Pure post-combat safe-cover regeneration hold: pauses briefly (up to 10s) after retreating
     * from a threat at low HP while already at full food ({@code >= 18}) so natural health
     * regeneration restores combat-ready HP ({@code >= 15}) before resuming underground mining.
     */
    public static boolean shouldHoldPostCombatCoverToHeal(
            long now,
            long postCombatRecoveryUntil,
            float health,
            float maxHealth,
            int foodLevel,
            boolean inWater,
            boolean inLava,
            boolean onFire,
            int holdTicks
    ) {
        if (now >= postCombatRecoveryUntil || holdTicks >= 200) {
            return false;
        }
        if (inWater || inLava || onFire) {
            return false;
        }
        return health < Math.min(15.0f, maxHealth - 4.0f) && foodLevel >= 18;
    }

    private void clearActivePoke() {
        pokeAnchorFeet = null;
        pokeAxisX = 0;
        pokeAxisZ = 0;
        pokeSide = 0;
        pokeDepth = 1;
        pokeCenterTicks = 0;
        pokeBlockTicks = 0;
        pokeScanTicks = 0;
    }

    /**
     * Pure safety check for digging a 1x1 eye-level side poke-hole block: rejects bedrock/obsidian,
     * blocks with adjacent lava/water, and falling-block ceilings so poke-holes never flood or
     * collapse into the main tunnel.
     */
    /**
     * Returns true for barren MC 26.3 sulfur/cinnabar cave rock that does not host iron/diamond ore
     * veins (skip poke-hole durability waste and punch straight out of the biome during iron mining).
     */
    public static boolean isBarrenSulfurRock(Block b) {
        return b == Blocks.SULFUR
                || b == Blocks.POTENT_SULFUR
                || b == Blocks.CINNABAR
                || b == Blocks.SULFUR_SPIKE;
    }

    public static boolean isInBarrenSulfurBiome(BlockStateInterface bsi, BlockPos feet) {
        if (bsi == null || feet == null) {
            return false;
        }
        int hits = 0;
        if (isBarrenSulfurRock(bsi.get0(feet.below()).getBlock())) hits++;
        if (isBarrenSulfurRock(bsi.get0(feet.north()).getBlock())) hits++;
        if (isBarrenSulfurRock(bsi.get0(feet.south()).getBlock())) hits++;
        if (isBarrenSulfurRock(bsi.get0(feet.east()).getBlock())) hits++;
        if (isBarrenSulfurRock(bsi.get0(feet.west()).getBlock())) hits++;
        return hits >= 3;
    }

    private boolean isInBarrenSulfurArea(BlockStateInterface bsi, BlockPos feet) {
        if (isInBarrenSulfurBiome(bsi, feet)) {
            return true;
        }
        return ctx != null && ctx.world() != null && feet != null
                && ctx.world().getBiome(feet).is(net.minecraft.world.level.biome.Biomes.SULFUR_CAVES);
    }

    public static boolean isSafePokeBlock(BlockStateInterface bsi, BlockPos pos) {
        if (bsi == null || pos == null) {
            return false;
        }
        BlockState state = bsi.get0(pos);
        Block b = state.getBlock();
        if (b == Blocks.BEDROCK || b == Blocks.OBSIDIAN || b == Blocks.CRYING_OBSIDIAN
                || b == Blocks.REINFORCED_DEEPSLATE || b == Blocks.END_PORTAL_FRAME
                || b == Blocks.SCULK_SHRIEKER || b == Blocks.SCULK_SENSOR || b == Blocks.CALIBRATED_SCULK_SENSOR
                || isBarrenSulfurRock(b)) {
            return false;
        }
        if (MovementHelper.avoidBreaking(bsi, pos.getX(), pos.getY(), pos.getZ(), state)) {
            return false;
        }
        for (Direction d : Direction.values()) {
            BlockState adj = bsi.get0(pos.relative(d));
            if (!adj.getFluidState().isEmpty()) {
                return false;
            }
            Block ab = adj.getBlock();
            if (ab == Blocks.SCULK_SHRIEKER || ab == Blocks.SCULK_SENSOR || ab == Blocks.CALIBRATED_SCULK_SENSOR) {
                return false;
            }
            if (d == Direction.UP && (ab instanceof net.minecraft.world.level.block.FallingBlock
                    || ab == Blocks.POINTED_DRIPSTONE)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Maximum 1x1 eye-level poke-hole depth (0..4) whose newly exposed faces at the back stay
     * illuminated (>= block light 1) so {@link VisibleVeinMiner} never wastes durability breaking
     * pitch-black d=4 rock when standing at eyeBlockLight == 4 just before the next torch.
     */
    public static int computeIlluminatedPokeDepth(int eyeBlockLight) {
        return Math.max(0, Math.min(4, eyeBlockLight - 1));
    }

    /**
     * Pure underground torch tuning: tight ({@code light=5, spacing=8}) ONLY during diamond branch
     * mining so 4-deep diamond poke-holes stay illuminated, and lean ({@code light=3, spacing=10},
     * keeping every tunnel tile at {@code blockLight >= 4} = 100% mob-spawn-proof!) during iron
     * mining and staircasing to conserve ~25-30% wood/torches!
     */
    public static int[] resolveUndergroundTorchParams(Phase phase, boolean undergroundBranchMode) {
        return resolveUndergroundTorchParams(phase, undergroundBranchMode, false);
    }

    public static int[] resolveUndergroundTorchParams(
            Phase phase,
            boolean undergroundBranchMode,
            boolean inBarrenSulfur
    ) {
        if (inBarrenSulfur) {
            // Barren sulfur punch-through skips poke-holes: use ultra-lean mob-spawn-proof spacing
            // (feetLight >= 3 everywhere!) to save ~30% wood/torches while escaping the biome.
            return new int[]{2, 11};
        }
        if (phase == Phase.MINE_DIAMONDS && undergroundBranchMode) {
            return new int[]{5, 8};
        }
        return new int[]{3, 10};
    }

    /**
     * Pure helper: returns true when the player is too far off the poke-station block center
     * ({@code > 0.20} blocks on X or Z) so a 1-3 tick precision step centers the eye ray straight
     * down the 1x1 poke-hole tube without clipping the doorframe corner at {@code d = 3..4}!
     */
    public static boolean needsPokeStationCentering(double offsetX, double offsetZ) {
        return Math.abs(offsetX) > 0.20 || Math.abs(offsetZ) > 0.20;
    }

    /**
     * Pure helper: only pause poke-holes for hostiles that can actually reach/shoot us (direct LOS
     * within 14m, OR within 6.5m horizontally on the same cave elevation {@code |dy| <= 3.0}) —
     * NEVER shut down poke-holes for sealed-off cavern mobs 8-12 blocks above/below solid rock!
     */
    public static boolean isPokeThreateningHostile(
            boolean hasLineOfSight,
            double dist3D,
            double horizDist,
            double absDy
    ) {
        if (hasLineOfSight && dist3D <= 14.0) {
            return true;
        }
        return horizDist <= 6.5 && absDy <= 3.0;
    }

    /**
     * Pure poke-hole gate: active during both diamond branch mining (4-deep every 4 blocks) and
     * iron branch mining (lean 3-deep every 8 blocks, compatible with lean spacing=10 torches).
     */
    public static boolean shouldDigPokeHoles(boolean undergroundBranchMode, boolean focusIron) {
        return undergroundBranchMode;
    }

    /**
     * Pure poke-hole station stride: every 4 blocks at diamond depth, every 8 blocks at iron depth.
     */
    public static int resolvePokeStationStride(boolean focusIron) {
        return focusIron ? 8 : 4;
    }

    /**
     * Pure poke-hole depth cap: up to 4 blocks at diamond depth, capped at 3 blocks at iron depth
     * so lean {@code light=3, spacing=10} iron tunnels stay fully illuminated!
     */
    public static int resolveEffectivePokeDepth(int eyeBlockLight, boolean focusIron) {
        int litDepth = computeIlluminatedPokeDepth(eyeBlockLight);
        return focusIron ? Math.min(3, litDepth) : litDepth;
    }

    private PathingCommand tickDiamondPokeHole(
            LocalPlayer player,
            BlockStateInterface bsi,
            BetterBlockPos feet,
            SurvivalInventorySnapshot snap,
            boolean focusIron,
            boolean isSafeToCancel
    ) {
        int minPokeDur = focusIron ? 28 : 60;
        boolean conditionsOk = isSafeToCancel
                && player.onGround()
                && !player.isInWater()
                && snap.bestUsablePickaxeDurability >= minPokeDur
                && snap.freeSlots > 2
                && !hasNearbyPokeHostile(player);
        if (!conditionsOk) {
            clearActivePoke();
            return null;
        }

        if (pokeAnchorFeet != null && !feet.equals(pokeAnchorFeet)) {
            clearActivePoke();
        }

        int eyeLight = ctx.world().getBrightness(LightLayer.BLOCK, feet.above());
        int maxPokeDepth = resolveEffectivePokeDepth(eyeLight, focusIron);

        if (pokeAnchorFeet == null) {
            int doneMask = pokedStationMask.get(feet.asLong());
            if (!branchController.isAtPokeStation(feet, resolvePokeStationStride(focusIron)) || doneMask == 3) {
                return null;
            }
            // Need enough block light at eye level so d=1..maxPokeDepth inside the poke-hole stays >= minLight (1)
            if (maxPokeDepth < 3) {
                return null;
            }
            int ax = branchController.pokeAxisX();
            int az = branchController.pokeAxisZ();
            if (Math.abs(ax) + Math.abs(az) != 1) {
                return null;
            }
            if (pokedStationMask.size() >= 512) {
                pokedStationMask.clear();
            }
            pokeAnchorFeet = feet.immutable();
            pokeAxisX = ax;
            pokeAxisZ = az;
            // Resume at Right side (pokeSide=1) if Left side (bit 1) already finished before an ore-vein detour!
            pokeSide = (doneMask & 1) == 0 ? 0 : 1;
            pokeDepth = 1;
            pokeCenterTicks = 0;
            pokeBlockTicks = 0;
            pokeScanTicks = 0;
        }

        if (maxPokeDepth < 1) {
            clearActivePoke();
            return null;
        }

        // Precision-center on the poke-station block (1-3 ticks) BEFORE digging so d=3..4 eye rays
        // fire dead center down the 1x1 poke-hole tube instead of clipping the doorframe corner
        // when MovementTraverse arrives at the 0.99 edge of the block!
        double centerX = pokeAnchorFeet.getX() + 0.5;
        double centerZ = pokeAnchorFeet.getZ() + 0.5;
        if (pokeCenterTicks < 8 && needsPokeStationCentering(player.getX() - centerX, player.getZ() - centerZ)) {
            pokeCenterTicks++;
            Vec3 centerPt = new Vec3(centerX, player.getEyeY(), centerZ);
            Rotation centerRot = RotationUtils.calcRotationFromVec3d(ctx.playerHead(), centerPt, ctx.playerRotations());
            baritone.getInputOverrideHandler().clearAllKeys();
            baritone.getLookBehavior().updateTarget(new Rotation(centerRot.getYaw(), 0.0f), true);
            baritone.getInputOverrideHandler().setInputForceState(Input.SNEAK, true);
            baritone.getInputOverrideHandler().setInputForceState(Input.MOVE_FORWARD, true);
            statusText = "Diamond Loop: Poke-hole mining (centering)";
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        while (pokeSide <= 1) {
            int sideBit = (pokeSide == 0) ? 1 : 2;
            if ((pokedStationMask.get(pokeAnchorFeet.asLong()) & sideBit) != 0) {
                pokeSide++;
                pokeDepth = 1;
                pokeBlockTicks = 0;
                continue;
            }
            int sgn = (pokeSide == 0) ? -1 : 1;
            // Brief 3-tick human visual scan dwell down the finished poke-hole so VisibleVeinMiner reacts to deep ores
            if (pokeScanTicks > 0) {
                pokeScanTicks--;
                BlockPos endPos = new BlockPos(
                        pokeAnchorFeet.getX() + pokeAxisX * sgn * maxPokeDepth,
                        pokeAnchorFeet.getY() + 1,
                        pokeAnchorFeet.getZ() + pokeAxisZ * sgn * maxPokeDepth
                );
                baritone.getInputOverrideHandler().clearAllKeys();
                baritone.getLookBehavior().updateTarget(
                        RotationUtils.calcRotationFromVec3d(ctx.playerHead(), VecUtils.getBlockPosCenter(endPos), ctx.playerRotations()),
                        true
                );
                statusText = "Diamond Loop: Scanning poke-hole";
                if (pokeScanTicks == 0) {
                    pokedStationMask.put(pokeAnchorFeet.asLong(), pokedStationMask.get(pokeAnchorFeet.asLong()) | sideBit);
                    pokeSide++;
                    pokeDepth = 1;
                    pokeBlockTicks = 0;
                }
                return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
            }

            if (pokeDepth > maxPokeDepth) {
                pokeScanTicks = 3;
                continue;
            }

            BlockPos target = new BlockPos(
                    pokeAnchorFeet.getX() + pokeAxisX * sgn * pokeDepth,
                    pokeAnchorFeet.getY() + 1,
                    pokeAnchorFeet.getZ() + pokeAxisZ * sgn * pokeDepth
            );
            if (MovementHelper.canWalkThrough(bsi, target.getX(), target.getY(), target.getZ())) {
                pokeDepth++;
                pokeBlockTicks = 0;
                if (pokeDepth > maxPokeDepth) {
                    pokeScanTicks = 3;
                }
                continue;
            }

            // NOTE: Do NOT query LightLayer.BLOCK on the freshly-broken frontAir block! Minecraft's client
            // light engine updates asynchronously 1-2 ticks after a block breaks, so querying frontAir on
            // the same tick returns stale 0 and falsely aborts ~57% of poke-holes at d=1..2!
            // maxPokeDepth = resolveEffectivePokeDepth(eyeLight, focusIron) ALREADY strictly guarantees
            // light(d) = eyeLight - d >= 1 for every d in 1..maxPokeDepth by Manhattan light decay.
            if (!isSafePokeBlock(bsi, target)) {
                pokedStationMask.put(pokeAnchorFeet.asLong(), pokedStationMask.get(pokeAnchorFeet.asLong()) | sideBit);
                pokeSide++;
                pokeDepth = 1;
                pokeBlockTicks = 0;
                continue;
            }

            BlockState state = bsi.get0(target);
            if (ensureBestToolOnHotbar(player, state)) {
                return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
            }
            double reach = ctx.playerController().getBlockReachDistance();
            // Aim straight down the 1x1 poke-hole axis at the target's near-face center first (distance
            // 3.55 <= 4.5 at d=4 with 0.5m clearance on all 4 tube walls!), falling back to general reachable().
            Vec3 nearFaceCenter = new Vec3(
                    target.getX() + 0.5 - pokeAxisX * sgn * 0.45,
                    target.getY() + 0.5,
                    target.getZ() + 0.5 - pokeAxisZ * sgn * 0.45
            );
            Optional<Rotation> rot = RotationUtils.reachableOffset(ctx, target, nearFaceCenter, reach, false);
            if (rot.isEmpty()) {
                rot = RotationUtils.reachable(ctx, target, reach);
            }
            if (rot.isEmpty() || ++pokeBlockTicks > 55) {
                pokedStationMask.put(pokeAnchorFeet.asLong(), pokedStationMask.get(pokeAnchorFeet.asLong()) | sideBit);
                pokeSide++;
                pokeDepth = 1;
                pokeBlockTicks = 0;
                continue;
            }

            baritone.getInputOverrideHandler().clearAllKeys();
            baritone.getLookBehavior().updateTarget(rot.get(), true);
            MovementHelper.switchToBestToolFor(ctx, state);
            // Once crosshair is already directly on the target poke block, start digging immediately
            // (no artificial dwell waiting for sub-degree center-settle between consecutive d=1..maxPokeDepth blocks).
            if (ctx.isLookingAt(target)) {
                baritone.getInputOverrideHandler().setInputForceState(Input.CLICK_LEFT, true);
            }
            statusText = "Diamond Loop: Poke-hole mining (" + (pokeSide == 0 ? "L" : "R") + " " + pokeDepth + "/" + maxPokeDepth + ")";
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        clearActivePoke();
        return null;
    }

    public static boolean isOverheadSurfaceExitThreat(
            boolean belowSkyOrOverhead,
            double horizDist,
            double dyAbove
    ) {
        return isOverheadSurfaceExitThreat(belowSkyOrOverhead, 56, true, horizDist, dyAbove);
    }

    /**
     * Pure rule: detects hostile mobs (e.g. Dawn Desert Mounted Spear Camel Husks or Creepers)
     * camping on the surface above our underground return shaft ({@code feetY >= 44 && threatNearSurface})
     * before we pop out under their feet — NEVER triggering at deep cave elevations ({@code Y=-11, +3})
     * for sealed-off cavern mobs 60 blocks below the surface!
     */
    public static boolean isOverheadSurfaceExitThreat(
            boolean belowSkyOrOverhead,
            int feetY,
            boolean threatNearSurface,
            double horizDist,
            double dyAbove
    ) {
        return belowSkyOrOverhead
                && feetY >= 44
                && threatNearSurface
                && dyAbove >= 2.0
                && dyAbove <= 22.0
                && horizDist <= 18.0;
    }

    /**
     * Computes a safe horizontal underground exit detour 24 blocks away from the centroid of
     * camping overhead surface hostiles at {@code Math.min(feet.y, safeUndergroundY)}.
     */
    public static BlockPos computeSafeUndergroundExitDetour(
            BlockPos feet,
            List<Vec3> overheadThreats,
            int safeUndergroundY
    ) {
        if (feet == null || overheadThreats == null || overheadThreats.isEmpty()) {
            return null;
        }
        double sumX = 0.0;
        double sumZ = 0.0;
        for (Vec3 t : overheadThreats) {
            if (t != null) {
                sumX += t.x;
                sumZ += t.z;
            }
        }
        double cx = sumX / overheadThreats.size();
        double cz = sumZ / overheadThreats.size();
        double dx = (feet.getX() + 0.5) - cx;
        double dz = (feet.getZ() + 0.5) - cz;
        double len = Math.hypot(dx, dz);
        if (len < 0.25) {
            dx = 1.0;
            dz = 0.0;
            len = 1.0;
        }
        int targetX = feet.getX() + (int) Math.round((dx / len) * 24.0);
        int targetZ = feet.getZ() + (int) Math.round((dz / len) * 24.0);
        int targetY = Math.min(feet.getY(), safeUndergroundY);
        return new BlockPos(targetX, targetY, targetZ);
    }

    private boolean hasNearbyPokeHostile(LocalPlayer player) {
        if (ctx == null || player == null) {
            return false;
        }
        double maxSq = 14.0 * 14.0;
        for (Entity e : ctx.entities()) {
            if (e instanceof Enemy && e instanceof LivingEntity le && le.isAlive()) {
                double dSq = le.distanceToSqr(player);
                if (dSq > maxSq) {
                    continue;
                }
                double dist3D = Math.sqrt(dSq);
                double horiz = Math.hypot(le.getX() - player.getX(), le.getZ() - player.getZ());
                double absDy = Math.abs(le.getY() - player.getY());
                boolean los = ctx.world() != null && HumanVision.hasLineOfSight(
                        ctx.world(), player, ctx.playerHead(),
                        le.position().add(0.0, le.getBbHeight() * 0.65, 0.0), null);
                if (isPokeThreateningHostile(los, dist3D, horiz, absDy)) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean hasNearbyHostile(LocalPlayer player, double radius) {
        if (ctx == null || player == null) {
            return false;
        }
        double rSq = radius * radius;
        for (Entity e : ctx.entities()) {
            if (e instanceof Enemy && e instanceof LivingEntity le && le.isAlive() && le.distanceToSqr(player) <= rSq) {
                return true;
            }
        }
        return false;
    }

    /**
     * Emergency underwater / aquifer drowning escape: always floats upward with JUMP, digs a safe
     * ceiling air pocket if trapped under solid cave rock, then paths or digs sideways above water
     * onto dry ground (ignoring water-adjacency bans that cause openSet=0 underwater, while strictly
     * preserving lava and unbreakable-bedrock checks!).
     */
    /**
     * Pure helper: finds the closest safe dry solid floor block within {@code radius} blocks of
     * {@code feet} ({@code dy} in {@code -1..+2}) to swim straight onto when escaping lava.
     */
    public static BlockPos findNearestLavaEscapeTarget(BlockStateInterface bsi, BlockPos feet, int radius) {
        if (bsi == null || feet == null) {
            return null;
        }
        int r = Math.max(2, Math.min(8, radius));
        BlockPos best = null;
        double bestScore = Double.POSITIVE_INFINITY;
        int[][] cardinals = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
        for (int dy = -1; dy <= 1; dy++) {
            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz++) {
                    if (dx == 0 && dz == 0) {
                        continue;
                    }
                    BlockPos cand = feet.offset(dx, dy, dz);
                    BlockState at = bsi.get0(cand);
                    BlockState above = bsi.get0(cand.above());
                    BlockState below = bsi.get0(cand.below());
                    Block atB = at.getBlock();
                    if (!at.canBeReplaced() || !at.getFluidState().isEmpty()
                            || atB instanceof net.minecraft.world.level.block.BaseFireBlock
                            || atB instanceof net.minecraft.world.level.block.CampfireBlock
                            || atB == Blocks.POWDER_SNOW
                            || !above.canBeReplaced() || !above.getFluidState().isEmpty()
                            || !below.isSolidRender()
                            || below.is(Blocks.LAVA) || below.is(Blocks.MAGMA_BLOCK)) {
                        continue;
                    }
                    int lavaAdj = 0;
                    for (int[] d : cardinals) {
                        if (bsi.get0(cand.getX() + d[0], cand.getY(), cand.getZ() + d[1]).is(Blocks.LAVA)) {
                            lavaAdj++;
                        }
                    }
                    double score = Math.hypot(dx, dz) + Math.abs(dy) * 0.9 + lavaAdj * 0.6;
                    if (score < bestScore) {
                        bestScore = score;
                        best = cand;
                    }
                }
            }
        }
        return best;
    }

    /**
     * Direct-control emergency lava escape: aims straight at the nearest dry ledge and holds
     * JUMP + MOVE_FORWARD + SPRINT (bypassing A* which returns {@code openSet=0} inside lava!),
     * while clearing active vein/poke state and pivoting the staircase away from the lava shaft.
     */
    private PathingCommand tickEmergencyLavaEscape(LocalPlayer player, BlockStateInterface bsi, BetterBlockPos feet) {
        clearActivePoke();
        veinMiner.clear();
        branchController.nextStairWaypoint(feet, clampTargetY(Baritone.settings().diamondLoopTargetY.value), false, true);
        statusText = "Diamond Loop: Escaping lava!";
        baritone.getInputOverrideHandler().clearAllKeys();
        baritone.getInputOverrideHandler().setInputForceState(Input.JUMP, true);

        BlockPos target = findNearestLavaEscapeTarget(bsi, feet, 6);
        if (target != null) {
            Vec3 dest = new Vec3(target.getX() + 0.5, target.getY() + 0.5, target.getZ() + 0.5);
            Rotation aim = RotationUtils.calcRotationFromVec3d(ctx.playerHead(), dest, ctx.playerRotations());
            baritone.getLookBehavior().updateTarget(aim, true);
            baritone.getInputOverrideHandler().setInputForceState(Input.MOVE_FORWARD, true);
            baritone.getInputOverrideHandler().setInputForceState(Input.SPRINT, true);
            // If a solid wall block right in front at head level blocks climbing onto the rim, mine through it
            int stepX = Integer.compare(target.getX(), feet.x);
            int stepZ = Integer.compare(target.getZ(), feet.z);
            BlockPos wallBlock = new BlockPos(feet.x + stepX, feet.y + 1, feet.z + stepZ);
            BlockState wallState = bsi.get0(wallBlock);
            if (!wallState.canBeReplaced() && wallState.getFluidState().isEmpty()
                    && wallState.getBlock() != Blocks.BEDROCK
                    && !bsi.get0(wallBlock.above()).is(Blocks.LAVA)) {
                MovementHelper.switchToBestToolFor(ctx, wallState);
                Optional<Rotation> wallRot = RotationUtils.reachable(ctx, wallBlock, ctx.playerController().getBlockReachDistance());
                if (wallRot.isPresent()) {
                    baritone.getLookBehavior().updateTarget(wallRot.get(), true);
                    if (ctx.isLookingAt(wallBlock)) {
                        baritone.getInputOverrideHandler().setInputForceState(Input.CLICK_LEFT, true);
                    }
                }
            }
        } else {
            // Surrounded by walls inside a lava pit: pick any non-lava solid side wall and dig a step out
            int[][] cardinals = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
            for (int[] d : cardinals) {
                BlockPos wall = feet.offset(d[0], 1, d[1]);
                BlockState st = bsi.get0(wall);
                if (!st.canBeReplaced() && st.getFluidState().isEmpty()
                        && st.getBlock() != Blocks.BEDROCK
                        && !bsi.get0(wall.above()).is(Blocks.LAVA)
                        && !bsi.get0(wall.offset(d[0], 0, d[1])).is(Blocks.LAVA)) {
                    MovementHelper.switchToBestToolFor(ctx, st);
                    Optional<Rotation> wallRot = RotationUtils.reachable(ctx, wall, ctx.playerController().getBlockReachDistance());
                    if (wallRot.isPresent()) {
                        baritone.getLookBehavior().updateTarget(wallRot.get(), true);
                        baritone.getInputOverrideHandler().setInputForceState(Input.MOVE_FORWARD, true);
                        if (ctx.isLookingAt(wall)) {
                            baritone.getInputOverrideHandler().setInputForceState(Input.CLICK_LEFT, true);
                        }
                    }
                    break;
                }
            }
        }
        return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
    }

    private PathingCommand tickEmergencyUnderwaterEscape(
            LocalPlayer player,
            BlockStateInterface bsi,
            BetterBlockPos feet,
            boolean calcFailed
    ) {
        statusText = "Diamond Loop: Escaping underwater!";
        baritone.getInputOverrideHandler().clearAllKeys();

        // 0. Downward magma bubble-column whirlpool escape: holding JUMP alone loses to -0.9 drag!
        //    Swim horizontally out of the bubble column and hold SNEAK if standing on Magma Block.
        BlockState feetState = bsi.get0(feet);
        BlockState headState = bsi.get0(feet.above());
        if (MovementHelper.isDownwardBubbleColumn(feetState)
                || MovementHelper.isDownwardBubbleColumn(headState)
                || bsi.get0(feet.below()).is(Blocks.MAGMA_BLOCK)) {
            int[][] dirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
            for (int[] d : dirs) {
                BlockPos cand = feet.offset(d[0], 0, d[1]);
                BlockState cf = bsi.get0(cand);
                BlockState ch = bsi.get0(cand.above());
                if (!MovementHelper.isDownwardBubbleColumn(cf)
                        && !MovementHelper.isDownwardBubbleColumn(ch)
                        && (cf.canBeReplaced() || MovementHelper.isWater(cf))
                        && (ch.canBeReplaced() || MovementHelper.isWater(ch))) {
                    Rotation aim = RotationUtils.calcRotationFromVec3d(
                            ctx.playerHead(), VecUtils.getBlockPosCenter(cand.above()), ctx.playerRotations());
                    baritone.getLookBehavior().updateTarget(aim, true);
                    baritone.getInputOverrideHandler().setInputForceState(Input.MOVE_FORWARD, true);
                    baritone.getInputOverrideHandler().setInputForceState(Input.SPRINT, true);
                    if (bsi.get0(feet.below()).is(Blocks.MAGMA_BLOCK)) {
                        baritone.getInputOverrideHandler().setInputForceState(Input.SNEAK, true);
                    }
                    return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
                }
            }
        }
        baritone.getInputOverrideHandler().setInputForceState(Input.JUMP, true);

        // 1. If trapped under a solid ceiling underwater, break the block directly overhead to create
        //    an instant breathable air pocket (water cannot flow upward!). Stand on floor while mining
        //    so vanilla doesn't apply the 5x off-ground penalty on top of the 5x submerged penalty!
        BlockPos ceiling = feet.above(2);
        BlockState ceilingState = bsi.get0(ceiling);
        if (player.isUnderWater() && !ceilingState.isAir() && !MovementHelper.isWater(ceilingState)
                && !MovementHelper.isWater(bsi.get0(ceiling.above()))
                && isSafeEmergencyDigBlock(bsi, ceiling, ceilingState)) {
            if (ensureBestToolOnHotbar(player, ceilingState)) {
                return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
            }
            MovementHelper.switchToBestToolFor(ctx, ceilingState);
            Rotation upRot = RotationUtils.reachable(ctx, ceiling, ctx.playerController().getBlockReachDistance())
                    .orElseGet(() -> RotationUtils.calcRotationFromVec3d(
                            ctx.playerHead(), VecUtils.getBlockPosCenter(ceiling), ctx.playerRotations()));
            baritone.getLookBehavior().updateTarget(upRot, true);
            if (player.onGround()) {
                baritone.getInputOverrideHandler().setInputForceState(Input.JUMP, false);
            }
            if (ctx.isLookingAt(ceiling) || Math.abs(ctx.playerRotations().getPitch() - upRot.getPitch()) < 15.0f) {
                baritone.getInputOverrideHandler().setInputForceState(Input.CLICK_LEFT, true);
            }
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        // 2. If open water column continues upward, keep swimming straight up to reach air first!
        if (player.isUnderWater() && MovementHelper.isWater(ceilingState)) {
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        // 3. Head is in air (or near surface): try pathing cleanly to any nearby dry solid ledge without
        //    the +60 tunneling water penalty.
        if (!calcFailed) {
            BlockPos dry = searchDryWorkstationSpot(bsi, feet, 10, 4);
            if (dry != null) {
                return new PathingCommandContext(
                        new GoalBlock(dry),
                        PathingCommandType.REVALIDATE_GOAL_AND_PATH,
                        () -> new CalculationContext(baritone, true)
                );
            }
        }

        // 4. Boxed in by solid stone walls inside a flooded shaft (openSet=0): carve a 1x2 dry side
        //    alcove at feet.y+1..feet.y+2 (above the water surface) and swim/climb straight into it!
        Direction[] dirs = {Direction.NORTH, Direction.EAST, Direction.SOUTH, Direction.WEST};
        Direction chosen = null;
        for (int attempt = 0; attempt < 4; attempt++) {
            Direction d = dirs[(drowningEscapeDir + attempt) & 3];
            BlockPos low = feet.relative(d).above(1);
            BlockPos high = feet.relative(d).above(2);
            BlockPos floor = feet.relative(d);
            BlockState floorSt = bsi.get0(floor);
            BlockState lowSt = bsi.get0(low);
            BlockState highSt = bsi.get0(high);
            boolean solidFloor = floorSt.isSolidRender() && !MovementHelper.isLava(floorSt);
            boolean lowOk = lowSt.isAir() || (!MovementHelper.isWater(lowSt) && isSafeEmergencyDigBlock(bsi, low, lowSt));
            boolean highOk = highSt.isAir() || (!MovementHelper.isWater(highSt) && isSafeEmergencyDigBlock(bsi, high, highSt));
            if (solidFloor && lowOk && highOk) {
                chosen = d;
                drowningEscapeDir = (drowningEscapeDir + attempt) & 3;
                break;
            }
        }
        if (chosen != null) {
            BlockPos low = feet.relative(chosen).above(1);
            BlockPos high = feet.relative(chosen).above(2);
            BlockPos toDig = !bsi.get0(low).isAir() ? low : (!bsi.get0(high).isAir() ? high : null);
            if (toDig != null) {
                BlockState digSt = bsi.get0(toDig);
                if (ensureBestToolOnHotbar(player, digSt)) {
                    return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
                }
                MovementHelper.switchToBestToolFor(ctx, digSt);
                Rotation rot = RotationUtils.reachable(ctx, toDig, ctx.playerController().getBlockReachDistance())
                        .orElseGet(() -> RotationUtils.calcRotationFromVec3d(
                                ctx.playerHead(), VecUtils.getBlockPosCenter(toDig), ctx.playerRotations()));
                baritone.getLookBehavior().updateTarget(rot, true);
                if (ctx.isLookingAt(toDig)) {
                    baritone.getInputOverrideHandler().setInputForceState(Input.CLICK_LEFT, true);
                }
                return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
            }
            // Alcove is clear -> face into dry alcove and swim+move forward onto the dry stone floor!
            Rotation toward = RotationUtils.calcRotationFromVec3d(
                    ctx.playerHead(), VecUtils.getBlockPosCenter(low), ctx.playerRotations());
            baritone.getLookBehavior().updateTarget(toward, true);
            baritone.getInputOverrideHandler().setInputForceState(Input.MOVE_FORWARD, true);
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        // Last-resort: keep breaking straight up if safe
        if (!ceilingState.isAir() && isSafeEmergencyDigBlock(bsi, ceiling, ceilingState)) {
            MovementHelper.switchToBestToolFor(ctx, ceilingState);
            Rotation upRot = RotationUtils.calcRotationFromVec3d(
                    ctx.playerHead(), VecUtils.getBlockPosCenter(ceiling), ctx.playerRotations());
            baritone.getLookBehavior().updateTarget(upRot, true);
            baritone.getInputOverrideHandler().setInputForceState(Input.CLICK_LEFT, true);
        }
        return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
    }

    private boolean isSafeEmergencyDigBlock(BlockStateInterface bsi, BlockPos pos, BlockState state) {
        if (state == null || state.isAir() || MovementHelper.isLava(state)) {
            return false;
        }
        if (ctx != null && ctx.world() != null && state.getDestroySpeed(ctx.world(), pos) < 0.0f) {
            return false; // never try to mine bedrock/indestructible blocks
        }
        for (Direction dir : Direction.values()) {
            if (MovementHelper.isLava(bsi.get0(pos.relative(dir)))) {
                return false;
            }
        }
        return true;
    }

    private static String itemPath(Item item) {
        return item == null ? "unknown" : BuiltInRegistries.ITEM.getKey(item).getPath();
    }
}
