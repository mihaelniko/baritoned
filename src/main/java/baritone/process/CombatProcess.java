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
import baritone.api.pathing.goals.Goal;
import baritone.api.pathing.goals.GoalBlock;
import baritone.api.pathing.goals.GoalNear;
import baritone.api.pathing.goals.GoalRunAway;
import baritone.api.process.ICombatProcess;
import baritone.api.process.PathingCommand;
import baritone.api.process.PathingCommandType;
import baritone.api.utils.Rotation;
import baritone.api.utils.input.Input;
import baritone.behavior.human.HumanVision;
import baritone.process.combat.*;
import baritone.process.combat.CombatTactics.Tactic;
import baritone.process.craft.WorkstationSession;
import baritone.process.follow.VelocityPredictor;
import baritone.process.human.AutoEatProcess;
import baritone.process.supply.SupplyPlanner;
import baritone.utils.BaritoneProcessHelper;
import it.unimi.dsi.fastutil.ints.Int2LongOpenHashMap;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.Vec3;

import java.util.*;
import java.util.function.Predicate;

/**
 * MC {@code 26.3}-native PvE combat and self-defense process engineered to work seamlessly
 * alongside any larger running goal ({@code #mine}, {@code #build}, {@code #farm}, {@code #explore},
 * {@code #rexplore}, {@code #craft}, {@code #goto}) without stopping or resetting that goal.
 * <p>
 * Dual priority contract:
 * <ul>
 *     <li><b>Non-disruptive self-defense ({@link CombatMode#DEFEND}) &amp; area sentry
 *     ({@link CombatMode#GUARD}):</b> priority {@link #DEFENSE_PRIORITY} ({@code -0.15}),
 *     {@code isTemporary() == true}. Preempts lower-priority workers without calling
 *     {@code onLostControl()}, enforces a tethered engagement leash, prefers in-place
 *     {@link PathingCommandType#REQUEST_PAUSE} when threats are already within reach, restores
 *     the player's previous hotbar slot, and emits at most one temporary
 *     {@link PathingCommandType#CANCEL_AND_SET_GOAL} cleanup tick when combat movement was used.</li>
 *     <li><b>Explicit active hunting ({@link CombatMode#HUNT}):</b> priority {@link #HUNT_PRIORITY}
 *     ({@code -1.0}), {@code isTemporary() == false} — primary worker process invoked explicitly via
 *     {@code #combat hunt} / {@code #fight}.</li>
 * </ul>
 */
public final class CombatProcess extends BaritoneProcessHelper implements ICombatProcess, AbstractGameEventListener {

    public static final double DEFENSE_PRIORITY = -0.15;
    public static final double HUNT_PRIORITY = DEFAULT_PRIORITY;

    private static final long RETALIATION_MEMORY_TICKS = 200L;
    private static final long ENTITY_BLACKLIST_TICKS = 160L;
    private static final long LOOT_MEMORY_TICKS = 100L;
    private static final long POST_CANCEL_GRACE_TICKS = 20L;
    private static final double DEFENSE_LOOT_RADIUS = 3.0;
    private static final double HUNT_LOOT_RADIUS = 6.5;

    private final CombatExecutor executor = new CombatExecutor();
    private final HumanVision humanVision = new HumanVision();
    private final VelocityPredictor velocityPredictor = new VelocityPredictor(0.4);
    private final Int2LongOpenHashMap retaliationUntil = new Int2LongOpenHashMap();
    private final Int2LongOpenHashMap blacklistedUntil = new Int2LongOpenHashMap();
    private final Map<BlockPos, Long> recentKillLocations = new HashMap<>();

    // Mode configuration
    private CombatMode explicitMode = CombatMode.OFF;
    private BlockPos guardAnchor;
    private double guardRadius = 12.0;
    private Predicate<Entity> huntFilter;

    // Active engagement state
    private boolean engaged;
    private BlockPos engagementAnchor;
    private int savedHotbarSlot = -1;
    private boolean usedMovementGoal;
    private boolean needsSegmentCleanup;
    private boolean lastWasTemporary;
    private boolean retreating;
    private boolean combatEating;
    private boolean holdingEatKey;
    private int eatingTicks;
    private int lastHurtTime;
    private long suppressDefenseUntilTick;

    // Current target progress tracking (prevents soft-locking workers on unreachable mobs)
    private int currentTargetId = -1;
    private float currentTargetLastHealth = -1.0f;
    private double currentTargetBestDist = Double.POSITIVE_INFINITY;
    private int noProgressTicks;
    private int noApproachTicks;
    private int calcFailedTicks;
    private int lastStalledTargetId = -1;
    private int lastStalledNoProgressTicks;
    private long lastStalledTick = Long.MIN_VALUE;
    private Tactic currentTactic = Tactic.IDLE;
    private String currentTargetName = "";

    public CombatProcess(Baritone baritone) {
        super(baritone);
        retaliationUntil.defaultReturnValue(Long.MIN_VALUE);
        blacklistedUntil.defaultReturnValue(Long.MIN_VALUE);
        if (baritone != null) {
            baritone.getGameEventHandler().registerEventListener(this);
        }
    }

    // -------------------------------------------------------------------------
    // Public ICombatProcess API
    // -------------------------------------------------------------------------

    @Override
    public void setDefenseEnabled(boolean enabled) {
        Baritone.settings().autoCombat.value = enabled;
        if (enabled) {
            suppressDefenseUntilTick = 0L;
            if (explicitMode == CombatMode.OFF) {
                // Keep explicitMode OFF; getMode() resolves to DEFEND via autoCombat setting
                // without cancelling any running primary worker!
            }
        } else if (explicitMode == CombatMode.OFF) {
            disengageCleanly(true);
        }
    }

    @Override
    public boolean isSelfDefenseActive() {
        CombatMode m = getMode();
        return m == CombatMode.DEFEND || m == CombatMode.GUARD;
    }

    @Override
    public void guard(BlockPos anchor, double radius) {
        this.guardAnchor = anchor;
        this.guardRadius = Math.max(3.0, radius);
        this.huntFilter = null;
        this.explicitMode = CombatMode.GUARD;
        this.suppressDefenseUntilTick = 0L;
    }

    @Override
    public void hunt(Predicate<Entity> filter) {
        this.huntFilter = filter != null ? filter : e -> ThreatAssessor.isHostilePvEThreat(e, ctx != null ? ctx.player() : null, false);
        this.guardAnchor = null;
        this.explicitMode = CombatMode.HUNT;
        this.suppressDefenseUntilTick = 0L;
        this.blacklistedUntil.clear();
        this.noProgressTicks = 0;
        this.calcFailedTicks = 0;
    }

    @Override
    public void huntHostiles() {
        hunt(e -> ThreatAssessor.isHostilePvEThreat(e, ctx != null ? ctx.player() : null, false));
    }

    @Override
    public CombatMode getMode() {
        if (explicitMode == CombatMode.HUNT || explicitMode == CombatMode.GUARD) {
            return explicitMode;
        }
        if (Baritone.settings().autoCombat.value) {
            return CombatMode.DEFEND;
        }
        return CombatMode.OFF;
    }

    @Override
    public boolean isEngaged() {
        return engaged;
    }

    public Tactic getCurrentTactic() {
        return currentTactic;
    }

    public BlockPos getEngagementAnchor() {
        return engagementAnchor;
    }

    public boolean usedMovementGoal() {
        return usedMovementGoal;
    }

    @Override
    public String statusSummary() {
        CombatMode m = getMode();
        if (m == CombatMode.OFF && !needsSegmentCleanup) {
            return "Off";
        }
        StringBuilder sb = new StringBuilder(m.name().toLowerCase(Locale.ROOT));
        if (m == CombatMode.GUARD && guardAnchor != null) {
            sb.append(" @(").append(guardAnchor.getX()).append(",")
                    .append(guardAnchor.getY()).append(",")
                    .append(guardAnchor.getZ()).append(" r=").append((int) Math.round(guardRadius)).append(")");
        }
        if (engaged && currentTactic != Tactic.IDLE) {
            sb.append(" [").append(currentTactic.name().toLowerCase(Locale.ROOT));
            if (currentTargetName != null && !currentTargetName.isEmpty()) {
                sb.append(": ").append(currentTargetName);
            }
            sb.append("]");
        } else if (m == CombatMode.DEFEND || m == CombatMode.GUARD) {
            sb.append(" (watching)");
        }
        return sb.toString();
    }

    @Override
    public void cancel() {
        boolean wasTemp = isTemporaryModeActive();
        explicitMode = CombatMode.OFF;
        guardAnchor = null;
        huntFilter = null;
        if (ctx != null && ctx.world() != null) {
            suppressDefenseUntilTick = ctx.world().getGameTime() + POST_CANCEL_GRACE_TICKS;
        }
        disengageCleanly(wasTemp);
    }

    // -------------------------------------------------------------------------
    // IBaritoneProcess priority & lifecycle contract
    // -------------------------------------------------------------------------

    private boolean isTemporaryModeActive() {
        CombatMode m = getMode();
        return m == CombatMode.DEFEND || m == CombatMode.GUARD;
    }

    @Override
    public double priority() {
        if (explicitMode == CombatMode.HUNT) {
            return HUNT_PRIORITY;
        }
        if (isTemporaryModeActive() || (needsSegmentCleanup && lastWasTemporary)) {
            return DEFENSE_PRIORITY;
        }
        return DEFAULT_PRIORITY;
    }

    @Override
    public boolean isTemporary() {
        if (explicitMode == CombatMode.HUNT) {
            return false;
        }
        return isTemporaryModeActive() || (getMode() == CombatMode.OFF && lastWasTemporary);
    }

    @Override
    public boolean isActive() {
        if (needsSegmentCleanup) {
            return true;
        }
        CombatMode m = getMode();
        if (m == CombatMode.OFF) {
            return false;
        }
        if (m == CombatMode.HUNT) {
            return true;
        }
        // In DEFEND / GUARD mode: only claim control when actually needed!
        // When idle/safe, return false so #mine / #build / #farm / #craft / #goto run uninterrupted.
        if (engaged) {
            return true;
        }
        if (ctx == null || ctx.player() == null || ctx.world() == null) {
            return false;
        }
        if (ctx.player().isCreative() || ctx.player().isSpectator()) {
            return false;
        }
        long now = ctx.world().getGameTime();
        if (now < suppressDefenseUntilTick) {
            return false;
        }
        return hasImmediateDefenseWork(now);
    }

    @Override
    public void onLostControl() {
        // Called on #cancel or when a non-temporary primary process takes over from HUNT.
        // Never leave keys held or throw from isActive() in cancelEverything().
        explicitMode = CombatMode.OFF;
        guardAnchor = null;
        huntFilter = null;
        if (ctx != null && ctx.world() != null) {
            suppressDefenseUntilTick = ctx.world().getGameTime() + POST_CANCEL_GRACE_TICKS;
        }
        hardResetState();
    }

    @Override
    public String displayName0() {
        if (needsSegmentCleanup && !engaged) {
            return "Combat (cleanup)";
        }
        return "Combat (" + statusSummary() + ")";
    }

    // -------------------------------------------------------------------------
    // Passive event listeners (retaliation tracking + world unload cleanup)
    // -------------------------------------------------------------------------

    @Override
    public void onTick(TickEvent event) {
        if (event.getType() != TickEvent.Type.IN || ctx == null || ctx.player() == null || ctx.world() == null) {
            return;
        }
        LocalPlayer player = ctx.player();
        long now = ctx.world().getGameTime();
        executor.tickCounters();

        // Detect damage taken to attribute retaliation even if attacker is neutral or sniping from afar
        int hurtNow = player.hurtTime;
        if (hurtNow > lastHurtTime) {
            recordDamageRetaliation(player, now);
        }
        lastHurtTime = hurtNow;

        // Periodic pruning of transient maps
        if ((now & 31L) == 0L) {
            pruneMaps(now);
        }

        // If we got preempted by a higher-priority process (#pause, SafetyRetreat, Elytra), release held keys!
        if (engaged && baritone != null) {
            var inControl = baritone.getPathingControlManager().mostRecentInControl().orElse(null);
            if (inControl != null && inControl != this) {
                executor.releaseAllUseKeys(ctx);
                stopCombatEating();
            }
        }
    }

    @Override
    public void onWorldEvent(WorldEvent event) {
        explicitMode = CombatMode.OFF;
        guardAnchor = null;
        huntFilter = null;
        suppressDefenseUntilTick = 0L;
        hardResetState();
    }

    // -------------------------------------------------------------------------
    // Main tick loop
    // -------------------------------------------------------------------------

    @Override
    public PathingCommand onTick(boolean calcFailed, boolean isSafeToCancel) {
        // 1. Single-tick temporary segment cleanup after combat movement so resumed workers never inherit combat goals
        if (needsSegmentCleanup) {
            needsSegmentCleanup = false;
            // Preserve lastWasTemporary so PathingControlManager.executeProcesses() (checked AFTER onTick)
            // and next tick's preTick() still see isTemporary() == true!
            if (lastWasTemporary) {
                return new PathingCommand(null, PathingCommandType.CANCEL_AND_SET_GOAL);
            }
            return new PathingCommand(null, PathingCommandType.DEFER);
        }

        CombatMode mode = getMode();
        if (mode == CombatMode.OFF || ctx == null || ctx.player() == null || ctx.world() == null || ctx.player().isDeadOrDying()) {
            disengageCleanly(isTemporaryModeActive());
            return new PathingCommand(null, PathingCommandType.DEFER);
        }

        LocalPlayer player = ctx.player();
        long now = ctx.world().getGameTime();
        boolean defenseOrGuard = (mode == CombatMode.DEFEND || mode == CombatMode.GUARD);

        // 2. Scan threats & incoming projectiles
        double reach = ctx.playerController().getEntityReachDistance();
        ProjectileThreat.Assessment projThreat = findUrgentProjectile(player, reach);

        List<TargetSnapshot> threats = new ArrayList<>();
        Map<Integer, LivingEntity> entityById = new HashMap<>();
        collectCandidates(mode, now, threats, entityById);

        Optional<TargetSnapshot> primaryOpt = ThreatAssessor.selectPrimaryTarget(threats, defenseOrGuard);
        TargetSnapshot primary = primaryOpt.orElse(null);
        LivingEntity primaryEntity = primary != null ? entityById.get(primary.entityId) : null;

        // Track target damage/kill progress & handle unreachable targets cleanly
        if (primary != null) {
            if (primary.entityId != currentTargetId) {
                // Previous target vanished -> record potential loot drop spot
                recordPreviousTargetDefeated(entityById, now);
                currentTargetId = primary.entityId;
                currentTargetLastHealth = primary.health;
                currentTargetBestDist = primary.distance;
                // Preserve stall progress if the exact same mob flickered briefly out of FOV/LOS
                if (primary.entityId == lastStalledTargetId && (now - lastStalledTick) <= 40L) {
                    noProgressTicks = lastStalledNoProgressTicks;
                } else {
                    noProgressTicks = 0;
                }
                noApproachTicks = 0;
                calcFailedTicks = 0;
            } else {
                if (primary.health < currentTargetLastHealth - 0.1f) {
                    currentTargetLastHealth = primary.health;
                    noProgressTicks = 0;
                    noApproachTicks = 0;
                    currentTargetBestDist = primary.distance;
                } else {
                    noProgressTicks++;
                    if (primary.distance < currentTargetBestDist - 1.25) {
                        currentTargetBestDist = primary.distance;
                        noApproachTicks = 0;
                    } else if (primary.distance > reach + 0.5) {
                        noApproachTicks++;
                    } else {
                        noApproachTicks = 0;
                    }
                }
            }
            lastStalledTargetId = primary.entityId;
            lastStalledNoProgressTicks = noProgressTicks;
            lastStalledTick = now;

            if (calcFailed) {
                calcFailedTicks++;
            } else {
                calcFailedTicks = 0;
            }

            // Anti-softlock: in DEFEND/GUARD mode, blacklist unreachable or stalled targets so worker resumes!
            int timeout = Math.max(40, Baritone.settings().combatTargetTimeoutTicks.value);
            boolean approachStalled = primary.distance > reach + 0.5 && noApproachTicks >= Math.min(100, timeout);
            if (defenseOrGuard && (calcFailedTicks >= 6 || noProgressTicks >= timeout || approachStalled)) {
                blacklistedUntil.put(primary.entityId, now + ENTITY_BLACKLIST_TICKS);
                currentTargetId = -1;
                currentTargetBestDist = Double.POSITIVE_INFINITY;
                noProgressTicks = 0;
                noApproachTicks = 0;
                calcFailedTicks = 0;
                lastStalledTargetId = -1;
                lastStalledNoProgressTicks = 0;
                primary = null;
                primaryEntity = null;
            }
        } else {
            recordPreviousTargetDefeated(entityById, now);
            currentTargetId = -1;
            currentTargetBestDist = Double.POSITIVE_INFINITY;
            noProgressTicks = 0;
            noApproachTicks = 0;
            calcFailedTicks = 0;
        }

        // 3. Determine food & ranged & loot availability
        List<ItemStack> inv = player.getInventory().getNonEquipmentItems();
        boolean hasSafeFood = AutoEatProcess.selectBestFoodSlot(
                inv, player.getOffhandItem(), player.getFoodData().getFoodLevel()) != -1;
        WeaponSelector.WeaponChoice rangedChoice = WeaponSelector.selectBestRanged(
                inv, player.getOffhandItem(),
                Baritone.settings().itemSaver.value,
                Baritone.settings().itemSaverThreshold.value);
        boolean hasUsableRanged = rangedChoice.slot >= 0;

        ItemEntity lootTarget = findNearbyLoot(mode, player, now);
        boolean hasLoot = lootTarget != null;

        // 4. Choose tactic via pure CombatTactics engine
        Tactic tactic = CombatTactics.chooseTactic(
                projThreat,
                primary,
                threats,
                player.getHealth(),
                player.getMaxHealth(),
                player.getFoodData().getFoodLevel(),
                Baritone.settings().combatRetreatHealth.value,
                retreating,
                combatEating,
                Baritone.settings().combatAutoEat.value,
                hasSafeFood,
                Baritone.settings().combatUseRanged.value,
                hasUsableRanged,
                reach,
                defenseOrGuard,
                hasLoot
        );
        currentTactic = tactic;
        currentTargetName = primaryEntity != null ? primaryEntity.getType().getDescription().getString() : "";

        // 5. Handle IDLE transition cleanly
        if (tactic == Tactic.IDLE) {
            if (defenseOrGuard) {
                disengageCleanly(true);
                return needsSegmentCleanup
                        ? new PathingCommand(null, PathingCommandType.REQUEST_PAUSE)
                        : new PathingCommand(null, PathingCommandType.DEFER);
            }
            // HUNT mode with no visible matching entities yet: release combat inputs and wait cleanly
            executor.releaseAllUseKeys(ctx);
            stopCombatEating();
            retreating = false;
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        // 6. Enter engagement cleanly (save hotbar + anchor, close stray container, stop block breaking)
        if (!engaged) {
            enterEngagement(player, mode);
        }

        // Clear transient combat movement inputs before issuing this tick's actions
        if (baritone != null && baritone.getInputOverrideHandler() != null) {
            baritone.getInputOverrideHandler().setInputForceState(Input.JUMP, false);
            baritone.getInputOverrideHandler().setInputForceState(Input.SPRINT, false);
            baritone.getInputOverrideHandler().setInputForceState(Input.MOVE_BACK, false);
        }

        // 7. Mid-action safety: if not safe to cancel (e.g. mid-jump over a gap), still defend/hit in place
        //    without issuing a brand-new movement goal until landed!
        boolean canIssueMovementGoal = isSafeToCancel || usedMovementGoal;

        // 8. Execute chosen tactic
        switch (tactic) {
            case DEFLECT_PROJECTILE:
                return tickDeflectProjectile(projThreat);
            case COMBAT_EAT:
                return tickCombatEat(player, inv);
            case TACTICAL_RETREAT:
                return tickTacticalRetreat(player, threats, projThreat, primary, canIssueMovementGoal);
            case KITE_CREEPER:
                return tickKiteCreeper(player, primary, primaryEntity, projThreat, canIssueMovementGoal);
            case ENGAGE_RANGED:
                return tickEngageRanged(player, primary, projThreat, canIssueMovementGoal);
            case ENGAGE_MELEE:
                return tickEngageMelee(player, primary, primaryEntity, threats.size(), projThreat, reach, mode, canIssueMovementGoal);
            case COLLECT_LOOT:
                return tickCollectLoot(lootTarget, canIssueMovementGoal);
            default:
                return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
    }

    // -------------------------------------------------------------------------
    // Per-tactic execution helpers
    // -------------------------------------------------------------------------

    private PathingCommand tickDeflectProjectile(ProjectileThreat.Assessment projThreat) {
        stopCombatEating();
        if (projThreat != null && ctx.world() != null) {
            Entity projEntity = ctx.world().getEntity(projThreat.entityId);
            if (projEntity != null) {
                executor.executeDeflect(baritone, ctx, projEntity);
            }
        }
        return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
    }

    private PathingCommand tickCombatEat(LocalPlayer player, List<ItemStack> inv) {
        executor.releaseAllUseKeys(ctx);
        int slot = AutoEatProcess.selectBestFoodSlot(inv, player.getOffhandItem(), player.getFoodData().getFoodLevel());
        if (slot == -1 || eatingTicks > 90) {
            stopCombatEating();
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        if (slot >= 9) {
            if (baritone != null && baritone.getInventoryBehavior() != null) {
                baritone.getInventoryBehavior().attemptToPutOnHotbar(slot, s -> false);
            }
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        InteractionHand hand = (slot == AutoEatProcess.OFFHAND_SLOT)
                ? InteractionHand.OFF_HAND
                : InteractionHand.MAIN_HAND;
        if (hand == InteractionHand.MAIN_HAND) {
            player.getInventory().setSelectedSlot(slot);
        }
        combatEating = true;
        eatingTicks++;
        Minecraft mc = ctx.minecraft();
        if (mc != null && mc.options != null) {
            mc.options.keyUse.setDown(true);
            holdingEatKey = true;
        }
        if (!player.isUsingItem()) {
            ctx.playerController().processRightClick(player, ctx.world(), hand);
        }
        return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
    }

    private PathingCommand tickTacticalRetreat(
            LocalPlayer player,
            List<TargetSnapshot> threats,
            ProjectileThreat.Assessment projThreat,
            TargetSnapshot primary,
            boolean canIssueMovementGoal
    ) {
        stopCombatEating();
        retreating = true;

        // Hold shield facing the nearest/projectile threat while retreating if available
        if (Baritone.settings().combatUseShield.value && hasUsableShield(player)) {
            Vec3 facePoint = projThreat != null ? projThreat.projectilePos
                    : (primary != null ? primary.aimPoint : null);
            if (facePoint != null) {
                executor.raiseShieldFacing(baritone, ctx, facePoint, true);
            }
        }

        if (!canIssueMovementGoal) {
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        BlockPos[] avoid = buildAvoidArray(threats, projThreat);
        if (avoid.length == 0) {
            retreating = false;
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        usedMovementGoal = true;
        return new PathingCommand(new GoalRunAway(14.0, avoid), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
    }

    private PathingCommand tickKiteCreeper(
            LocalPlayer player,
            TargetSnapshot creeper,
            LivingEntity creeperEntity,
            ProjectileThreat.Assessment projThreat,
            boolean canIssueMovementGoal
    ) {
        stopCombatEating();
        if (creeper == null) {
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        // Sprint away at full speed on early/mid swell so the Creeper defuses instead of exploding;
        // only raise shield (which slows movement to 20%!) when detonation is imminent within blast range.
        boolean shieldRaised = false;
        if (creeper.distance <= 4.5 && creeper.creeperSwell >= 0.72f
                && hasUsableShield(player) && Baritone.settings().combatUseShield.value) {
            shieldRaised = executor.raiseShieldFacing(baritone, ctx, creeper.aimPoint, true);
        } else {
            executor.releaseShield(ctx);
            if (creeper.creeperSwell < 0.25f && creeperEntity != null) {
                // Very early swell: knock it back with a sprint hit if in reach!
                executor.executeMeleeTick(baritone, ctx, creeperEntity, creeper, 1);
            }
        }

        if (!canIssueMovementGoal) {
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        BlockPos creeperPos = BlockPos.containing(creeper.position);
        usedMovementGoal = true;
        if (!shieldRaised && baritone != null && baritone.getInputOverrideHandler() != null) {
            baritone.getInputOverrideHandler().setInputForceState(Input.SPRINT, true);
        }
        return new PathingCommand(
                new GoalRunAway(Math.max(7.5, CombatTactics.CREEPER_KITE_RADIUS), creeperPos),
                PathingCommandType.REVALIDATE_GOAL_AND_PATH
        );
    }

    private PathingCommand tickEngageRanged(
            LocalPlayer player,
            TargetSnapshot target,
            ProjectileThreat.Assessment projThreat,
            boolean canIssueMovementGoal
    ) {
        stopCombatEating();
        retreating = false;
        if (target == null) {
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        // Block incoming counter-fire with shield before drawing bow if arrow is imminent
        if (projThreat != null && projThreat.action == ProjectileThreat.Action.SHIELD
                && Baritone.settings().combatUseShield.value && hasUsableShield(player)) {
            executor.raiseShieldFacing(baritone, ctx, projThreat.projectilePos, true);
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        Vec3 smoothedVel = velocityPredictor.getVelocity(target.entityId);
        executor.executeRangedTick(baritone, ctx, target, smoothedVel);
        // Stay steady (REQUEST_PAUSE) while aiming/firing — never disrupts underlying worker's path!
        return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
    }

    private PathingCommand tickEngageMelee(
            LocalPlayer player,
            TargetSnapshot target,
            LivingEntity targetEntity,
            int nearbyHostiles,
            ProjectileThreat.Assessment projThreat,
            double reach,
            CombatMode mode,
            boolean canIssueMovementGoal
    ) {
        stopCombatEating();
        retreating = false;
        if (target == null || targetEntity == null) {
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        boolean maceSmashWindow = Baritone.settings().combatAllowMaceSmash.value
                && !player.onGround()
                && player.getDeltaMovement().y < -0.05
                && player.fallDistance >= 1.5
                && !target.isSwellingCreeper()
                && projThreat == null
                && WeaponSelector.selectBestMelee(
                        player.getInventory().getNonEquipmentItems(),
                        target.traits,
                        nearbyHostiles,
                        (float) player.fallDistance,
                        true,
                        Baritone.settings().itemSaver.value,
                        Baritone.settings().itemSaverThreshold.value
                ).isMaceSmash;

        boolean shieldReady = hasUsableShield(player) && !isShieldOnCooldown(player);
        float cooldown = player.getAttackStrengthScale(0.5f);
        boolean wantShield = !maceSmashWindow && CombatExecutor.shouldRaiseShield(
                Baritone.settings().combatUseShield.value,
                shieldReady,
                isShieldOnCooldown(player),
                projThreat,
                target,
                cooldown,
                player.getHealth(),
                Baritone.settings().combatRetreatHealth.value
        );

        if (wantShield) {
            Vec3 face = projThreat != null ? projThreat.projectilePos : target.aimPoint;
            executor.raiseShieldFacing(baritone, ctx, face, projThreat != null || target.isSwellingCreeper());
        } else {
            if (executor.isShielding() || player.isBlocking()) {
                executor.releaseShield(ctx);
            }
            executor.executeMeleeTick(baritone, ctx, targetEntity, target, nearbyHostiles);
        }

        // If target hitbox is comfortably inside actual melee swing reach with LOS: use REQUEST_PAUSE
        // so we don't discard a paused worker's existing path segment, while guaranteeing we never
        // stop just outside swing reach due to feet-vs-eye-to-hitbox mismatch.
        double hitboxDist = CombatExecutor.distanceToHitbox(ctx.playerHead(), targetEntity);
        if (hitboxDist <= Math.max(1.5, reach - 0.25) && target.hasLineOfSight) {
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        if (!canIssueMovementGoal) {
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        // Close distance via Baritone's A*/ARA* pathfinder, clamped to leash in DEFEND/GUARD mode
        BlockPos dest = BlockPos.containing(target.position);
        if (mode == CombatMode.DEFEND) {
            dest = CombatTactics.clampDestinationToLeash(
                    engagementAnchor, dest, Baritone.settings().combatLeashRadius.value);
        } else if (mode == CombatMode.GUARD && guardAnchor != null) {
            dest = CombatTactics.clampDestinationToLeash(guardAnchor, dest, guardRadius);
        }
        usedMovementGoal = true;
        Goal approach = new GoalNear(dest, 1);
        return new PathingCommand(approach, PathingCommandType.REVALIDATE_GOAL_AND_PATH);
    }

    private PathingCommand tickCollectLoot(ItemEntity loot, boolean canIssueMovementGoal) {
        stopCombatEating();
        executor.releaseAllUseKeys(ctx);
        if (loot == null || !loot.isAlive() || !canIssueMovementGoal) {
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        usedMovementGoal = true;
        return new PathingCommand(new GoalBlock(loot.blockPosition()), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
    }

    // -------------------------------------------------------------------------
    // Scanning, retaliation & engagement lifecycle helpers
    // -------------------------------------------------------------------------

    private boolean hasImmediateDefenseWork(long now) {
        LocalPlayer player = ctx.player();
        double reach = ctx.playerController().getEntityReachDistance();
        if (findUrgentProjectile(player, reach) != null) {
            return true;
        }
        CombatMode mode = getMode();
        List<TargetSnapshot> threats = new ArrayList<>();
        collectCandidates(mode, now, threats, null);
        if (!threats.isEmpty()) {
            return true;
        }
        // Check if we're in GUARD mode and drifted outside guard radius? No — stay passive unless threat present.
        return false;
    }

    private void collectCandidates(
            CombatMode mode,
            long now,
            List<TargetSnapshot> outSnapshots,
            Map<Integer, LivingEntity> outEntities
    ) {
        if (ctx == null || ctx.player() == null || ctx.world() == null) {
            return;
        }
        LocalPlayer player = ctx.player();
        Vec3 playerPos = player.position();
        boolean isHunt = (mode == CombatMode.HUNT);
        boolean isGuard = (mode == CombatMode.GUARD);
        double maxRadius = isHunt
                ? Baritone.settings().combatHuntSearchRadius.value
                : (isGuard ? guardRadius : Math.max(Baritone.settings().combatSelfDefenseRadius.value, CombatTactics.RETALIATION_ENGAGE_RADIUS));
        double maxRadiusSq = maxRadius * maxRadius;
        BlockPos anchor = isGuard ? guardAnchor : engagementAnchor;
        double defenseRadius = isGuard ? guardRadius : Baritone.settings().combatSelfDefenseRadius.value;
        double leashRadius = isGuard ? guardRadius : Baritone.settings().combatLeashRadius.value;

        for (Entity entity : ctx.entities()) {
            if (!(entity instanceof LivingEntity living) || !living.isAlive() || living.isRemoved()) {
                continue;
            }
            if (living.getId() == player.getId()) {
                continue;
            }
            double distSq = living.distanceToSqr(player);
            if (distSq > maxRadiusSq) {
                continue;
            }

            boolean recentAttacker = ThreatAssessor.isInRetaliationWindow(retaliationUntil, living.getId(), now);

            // Skip blacklisted targets unless they just hit us or walked right into melee range
            long blUntil = blacklistedUntil.get(living.getId());
            if (blUntil >= now && !recentAttacker && distSq > 3.2 * 3.2) {
                continue;
            }

            if (isHunt) {
                if (huntFilter != null && !huntFilter.test(living)) {
                    continue;
                }
            } else {
                if (!ThreatAssessor.isHostilePvEThreat(living, player, recentAttacker)) {
                    continue;
                }
            }

            // Update velocity EMA for smooth ranged lead
            velocityPredictor.update(living.getId(), living.position(), now);

            Optional<TargetSnapshot> snapOpt = ThreatAssessor.buildSnapshot(
                    living, player, ctx.world(), recentAttacker,
                    isHunt ? null : humanVision, now);
            if (snapOpt.isEmpty()) {
                continue;
            }
            TargetSnapshot snap = snapOpt.get();

            if (!isHunt && !CombatTactics.isTargetWithinDefenseBounds(
                    anchor, playerPos, snap, defenseRadius, leashRadius, isGuard)) {
                continue;
            }
            outSnapshots.add(snap);
            if (outEntities != null) {
                outEntities.put(living.getId(), living);
            }
        }
    }

    private ProjectileThreat.Assessment findUrgentProjectile(LocalPlayer player, double reach) {
        if (ctx == null || ctx.world() == null || player == null) {
            return null;
        }
        boolean canDeflect = Baritone.settings().combatDeflectProjectiles.value;
        boolean canShield = Baritone.settings().combatUseShield.value
                && hasUsableShield(player) && !isShieldOnCooldown(player);
        if (!canDeflect && !canShield) {
            return null;
        }
        List<ProjectileThreat.ProjectileSnapshot> snaps = new ArrayList<>();
        for (Entity e : ctx.entities()) {
            if (e.distanceToSqr(player) > 24.0 * 24.0) {
                continue;
            }
            ProjectileThreat.fromEntity(e, player).ifPresent(snaps::add);
        }
        Vec3 torso = player.position().add(0.0, player.getBbHeight() * 0.55, 0.0);
        return ProjectileThreat.findMostUrgent(snaps, torso, reach, canDeflect, canShield).orElse(null);
    }

    private void recordDamageRetaliation(LocalPlayer player, long now) {
        // 1. MC 26.3 clients populate lastDamageSource via ClientboundDamageEventPacket (even for neutral mobs & ranged snipers!)
        DamageSource lastSource = player.getLastDamageSource();
        if (lastSource != null) {
            Entity attackerEntity = lastSource.getEntity();
            if (attackerEntity instanceof LivingEntity living && living.isAlive() && living.getId() != player.getId()) {
                retaliationUntil.put(living.getId(), now + RETALIATION_MEMORY_TICKS);
                blacklistedUntil.remove(living.getId());
                return;
            }
        }
        // 2. Fallback to getLastHurtByMob() (server-side / headless test hooks)
        LivingEntity attacker = player.getLastHurtByMob();
        if (attacker != null && attacker.isAlive() && attacker.getId() != player.getId()) {
            retaliationUntil.put(attacker.getId(), now + RETALIATION_MEMORY_TICKS);
            blacklistedUntil.remove(attacker.getId());
            return;
        }
        // 3. Fallback: attribute to nearest hostile OR melee-range retaliatable neutral mob (never villagers/tamed pets)
        Entity nearest = null;
        double bestSq = 20.0 * 20.0;
        for (Entity e : ctx.entities()) {
            if (e instanceof LivingEntity living && living.isAlive() && living.getId() != player.getId()) {
                double dSq = living.distanceToSqr(player);
                boolean eligible = ThreatAssessor.isHostilePvEThreat(living, player, false)
                        || (dSq <= 5.5 * 5.5 && ThreatAssessor.isHostilePvEThreat(living, player, true));
                if (eligible && dSq < bestSq) {
                    bestSq = dSq;
                    nearest = living;
                }
            }
        }
        if (nearest != null) {
            retaliationUntil.put(nearest.getId(), now + RETALIATION_MEMORY_TICKS);
            blacklistedUntil.remove(nearest.getId());
        }
    }

    private void recordPreviousTargetDefeated(Map<Integer, LivingEntity> activeEntities, long now) {
        if (currentTargetId < 0 || ctx == null || ctx.world() == null) {
            return;
        }
        Entity prev = ctx.world().getEntity(currentTargetId);
        if (prev == null || !prev.isAlive()) {
            if (prev != null) {
                recentKillLocations.put(prev.blockPosition(), now + LOOT_MEMORY_TICKS);
            } else if (ctx.player() != null) {
                recentKillLocations.put(ctx.playerFeet(), now + LOOT_MEMORY_TICKS);
            }
        }
    }

    private ItemEntity findNearbyLoot(CombatMode mode, LocalPlayer player, long now) {
        if (!Baritone.settings().combatCollectLoot.value || recentKillLocations.isEmpty() || ctx == null) {
            return null;
        }
        if (SupplyPlanner.countFreeSlots(player.getInventory().getNonEquipmentItems()) <= 0) {
            return null;
        }
        double maxDist = (mode == CombatMode.HUNT) ? HUNT_LOOT_RADIUS : DEFENSE_LOOT_RADIUS;
        double maxDistSq = maxDist * maxDist;

        ItemEntity best = null;
        double bestSq = maxDistSq;
        for (Entity e : ctx.entities()) {
            if (!(e instanceof ItemEntity item) || !item.isAlive() || item.getItem().isEmpty()) {
                continue;
            }
            double dSq = item.distanceToSqr(player);
            if (dSq > bestSq) {
                continue;
            }
            for (Map.Entry<BlockPos, Long> kill : recentKillLocations.entrySet()) {
                if (kill.getValue() >= now && item.blockPosition().distSqr(kill.getKey()) <= 25.0) {
                    bestSq = dSq;
                    best = item;
                    break;
                }
            }
        }
        return best;
    }

    private void enterEngagement(LocalPlayer player, CombatMode mode) {
        engaged = true;
        usedMovementGoal = false;
        retreating = false;
        if (mode == CombatMode.DEFEND) {
            engagementAnchor = ctx != null ? ctx.playerFeet() : player.blockPosition();
        } else if (mode == CombatMode.GUARD) {
            engagementAnchor = guardAnchor != null ? guardAnchor : player.blockPosition();
        } else {
            engagementAnchor = null;
        }
        if (savedHotbarSlot < 0 && player != null) {
            savedHotbarSlot = player.getInventory().getSelectedSlot();
        }
        // Safely close any open workstation/container screen & cancel block breaking before fighting
        if (ctx != null && player != null) {
            WorkstationSession.safeCloseMenu(ctx, ctx.playerController());
            if (ctx.playerController() != null) {
                ctx.playerController().resetBlockRemoving();
            }
        }
        if (baritone != null && baritone.getInputOverrideHandler() != null) {
            baritone.getInputOverrideHandler().clearAllKeys();
        }
    }

    private void disengageCleanly(boolean wasTemporary) {
        boolean needCleanup = wasTemporary && usedMovementGoal;
        executor.reset(ctx);
        stopCombatEating();
        if (baritone != null && baritone.getInputOverrideHandler() != null) {
            baritone.getInputOverrideHandler().clearAllKeys();
        }
        if (savedHotbarSlot >= 0 && savedHotbarSlot < 9 && ctx != null && ctx.player() != null) {
            ctx.player().getInventory().setSelectedSlot(savedHotbarSlot);
        }
        engaged = false;
        engagementAnchor = null;
        savedHotbarSlot = -1;
        usedMovementGoal = false;
        retreating = false;
        currentTargetId = -1;
        currentTargetLastHealth = -1.0f;
        currentTargetBestDist = Double.POSITIVE_INFINITY;
        currentTargetName = "";
        currentTactic = Tactic.IDLE;
        noProgressTicks = 0;
        noApproachTicks = 0;
        calcFailedTicks = 0;
        if (needCleanup) {
            needsSegmentCleanup = true;
            lastWasTemporary = true;
        }
    }

    private void hardResetState() {
        executor.reset(ctx);
        stopCombatEating();
        if (baritone != null && baritone.getInputOverrideHandler() != null) {
            baritone.getInputOverrideHandler().clearAllKeys();
        }
        if (savedHotbarSlot >= 0 && savedHotbarSlot < 9 && ctx != null && ctx.player() != null) {
            ctx.player().getInventory().setSelectedSlot(savedHotbarSlot);
        }
        engaged = false;
        engagementAnchor = null;
        savedHotbarSlot = -1;
        usedMovementGoal = false;
        needsSegmentCleanup = false;
        lastWasTemporary = false;
        retreating = false;
        currentTargetId = -1;
        currentTargetLastHealth = -1.0f;
        currentTargetBestDist = Double.POSITIVE_INFINITY;
        currentTargetName = "";
        currentTactic = Tactic.IDLE;
        noProgressTicks = 0;
        noApproachTicks = 0;
        calcFailedTicks = 0;
        lastStalledTargetId = -1;
        lastStalledNoProgressTicks = 0;
        lastStalledTick = Long.MIN_VALUE;
        retaliationUntil.clear();
        blacklistedUntil.clear();
        recentKillLocations.clear();
        humanVision.clear();
        velocityPredictor.clear();
    }

    private void stopCombatEating() {
        if (holdingEatKey && ctx != null && ctx.minecraft() != null && ctx.minecraft().options != null) {
            ctx.minecraft().options.keyUse.setDown(false);
        }
        if (combatEating && ctx != null && ctx.player() != null && ctx.player().isUsingItem()) {
            ctx.playerController().releaseUsingItem(ctx.player());
        }
        holdingEatKey = false;
        combatEating = false;
        eatingTicks = 0;
    }

    private static boolean hasUsableShield(LocalPlayer player) {
        if (player == null) {
            return false;
        }
        if (WeaponSelector.isShield(player.getOffhandItem()) || WeaponSelector.isShield(player.getMainHandItem())) {
            return true;
        }
        int slot = WeaponSelector.findShieldSlot(
                player.getInventory().getNonEquipmentItems(),
                Baritone.settings().itemSaver.value,
                Baritone.settings().itemSaverThreshold.value
        );
        return slot >= 0 && slot < 9;
    }

    private static boolean isShieldOnCooldown(LocalPlayer player) {
        if (player == null) {
            return false;
        }
        ItemStack off = player.getOffhandItem();
        if (WeaponSelector.isShield(off)) {
            return player.getCooldowns().isOnCooldown(off);
        }
        ItemStack main = player.getMainHandItem();
        if (WeaponSelector.isShield(main)) {
            return player.getCooldowns().isOnCooldown(main);
        }
        return false;
    }

    private static BlockPos[] buildAvoidArray(List<TargetSnapshot> threats, ProjectileThreat.Assessment projThreat) {
        List<BlockPos> positions = new ArrayList<>();
        if (threats != null) {
            for (TargetSnapshot t : threats) {
                positions.add(BlockPos.containing(t.position));
            }
        }
        if (projThreat != null && projThreat.projectilePos != null) {
            positions.add(BlockPos.containing(projThreat.projectilePos));
        }
        return positions.toArray(new BlockPos[0]);
    }

    private void pruneMaps(long now) {
        retaliationUntil.int2LongEntrySet().removeIf(e -> e.getLongValue() < now);
        blacklistedUntil.int2LongEntrySet().removeIf(e -> e.getLongValue() < now);
        recentKillLocations.entrySet().removeIf(e -> e.getValue() < now);
        humanVision.pruneStale(now, 80L);
        velocityPredictor.pruneStale(now, 100L);
    }

    // -------------------------------------------------------------------------
    // Package-private test seams for headless verification
    // -------------------------------------------------------------------------

    void simulateEngagementForTest(CombatMode mode, BlockPos anchor, boolean moved) {
        if (mode == CombatMode.GUARD) {
            this.explicitMode = CombatMode.GUARD;
            this.guardAnchor = anchor;
        } else if (mode == CombatMode.HUNT) {
            this.explicitMode = CombatMode.HUNT;
        } else if (mode == CombatMode.DEFEND) {
            this.explicitMode = CombatMode.OFF;
            Baritone.settings().autoCombat.value = true;
        } else {
            this.explicitMode = CombatMode.OFF;
            Baritone.settings().autoCombat.value = false;
        }
        this.engaged = (mode != CombatMode.OFF);
        this.engagementAnchor = anchor;
        this.usedMovementGoal = moved;
        this.needsSegmentCleanup = false;
        this.lastWasTemporary = (mode == CombatMode.DEFEND || mode == CombatMode.GUARD);
    }

    void completeEngagementForTest() {
        disengageCleanly(isTemporaryModeActive());
    }
}
