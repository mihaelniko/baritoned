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
import baritone.pathing.movement.MovementHelper;
import baritone.api.event.events.TickEvent;
import baritone.api.event.events.WorldEvent;
import baritone.api.event.listener.AbstractGameEventListener;
import baritone.api.pathing.goals.Goal;
import baritone.api.pathing.goals.GoalBlock;
import baritone.api.pathing.goals.GoalNear;
import baritone.api.pathing.goals.GoalRunAway;
import baritone.api.pathing.path.IPathExecutor;
import baritone.api.process.ICombatProcess;
import baritone.api.process.PathingCommand;
import baritone.api.process.PathingCommandType;
import baritone.api.utils.BetterBlockPos;
import baritone.api.utils.Rotation;
import baritone.api.utils.input.Input;
import baritone.behavior.human.HumanVision;
import baritone.pathing.movement.CalculationContext;
import baritone.process.combat.*;
import baritone.process.combat.CombatTactics.Tactic;
import baritone.process.craft.WorkstationSession;
import baritone.process.explorer.NaturalTerrainCalculationContext;
import baritone.process.follow.VelocityPredictor;
import baritone.process.human.AutoEatProcess;
import baritone.process.human.SafetyRetreatProcess;
import baritone.process.supply.SupplyPlanner;
import baritone.utils.BaritoneProcessHelper;
import baritone.utils.BlockStateInterface;
import baritone.utils.PathingCommandContext;
import it.unimi.dsi.fastutil.ints.Int2DoubleOpenHashMap;
import it.unimi.dsi.fastutil.ints.Int2LongOpenHashMap;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.Difficulty;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.spider.Spider;
import net.minecraft.world.entity.monster.warden.Warden;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.HitResult;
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

    private static final long RETALIATION_MEMORY_TICKS = 300L;
    private static final long RANGED_THREAT_MEMORY_TICKS = 80L;
    private static final long ENTITY_BLACKLIST_TICKS = 160L;
    private static final long LOOT_MEMORY_TICKS = 100L;
    private static final long POST_CANCEL_GRACE_TICKS = 20L;
    private static final double DEFENSE_LOOT_RADIUS = 3.0;
    private static final double HUNT_LOOT_RADIUS = 6.5;

    private final CombatExecutor executor = new CombatExecutor();
    private final HumanVision humanVision = new HumanVision();
    private final VelocityPredictor velocityPredictor = new VelocityPredictor(0.4);
    private final Int2LongOpenHashMap retaliationUntil = new Int2LongOpenHashMap();
    private final Int2LongOpenHashMap rangedThreatMemoryUntil = new Int2LongOpenHashMap();
    private final Int2LongOpenHashMap blacklistedUntil = new Int2LongOpenHashMap();
    private final Int2DoubleOpenHashMap creeperPeakY = new Int2DoubleOpenHashMap();
    private final Int2LongOpenHashMap creeperDropUntil = new Int2LongOpenHashMap();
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
    private int eatSwapCooldown;
    private long combatEatCooldownUntilTick;
    private int lastHurtTime;
    private long suppressDefenseUntilTick;
    private Goal cachedRetreatGoal;
    private int cachedRetreatGoalAge;
    private boolean cachedRetreatTunneling;
    private Goal cachedKiteGoal;
    private int cachedKiteGoalAge;
    private Goal cachedMeleeGoal;
    private BlockPos cachedMeleeDest;
    private boolean forcingRangedDodge;
    private int dodgeSideSign = 1;
    private long dodgeSideFlipTick = Long.MIN_VALUE;
    private int cachedMeleeGoalAge;
    private BlockPos retreatShieldPinPos;
    private int retreatShieldPinTicks;
    private int rangedCoverAttemptTicks;
    private long rangedCoverCooldownUntilTick = Long.MIN_VALUE;
    private long lastEntityHitTick = Long.MIN_VALUE;
    private BlockPos lastEntityHitPos;
    private long lastRangedHitTick = Long.MIN_VALUE;
    private BlockPos lastRangedHitPos;

    public boolean isHoldingUseInput() {
        return holdingEatKey || combatEating || executor.isHoldingUseInput();
    }

    // Per-tick threat/projectile scan cache shared between isActive() and onTick()
    private long cachedScanTick = Long.MIN_VALUE;
    private CombatMode cachedScanMode = CombatMode.OFF;
    private ProjectileThreat.Assessment cachedProjThreat;
    private final List<TargetSnapshot> cachedThreats = new ArrayList<>();
    private final Map<Integer, LivingEntity> cachedEntityById = new HashMap<>();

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
        rangedThreatMemoryUntil.defaultReturnValue(Long.MIN_VALUE);
        blacklistedUntil.defaultReturnValue(Long.MIN_VALUE);
        creeperPeakY.defaultReturnValue(Double.NEGATIVE_INFINITY);
        creeperDropUntil.defaultReturnValue(Long.MIN_VALUE);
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

        // If we got preempted by a higher-priority process (#pause, SafetyRetreat, Elytra), release held keys
        // ONLY when the winning process is NOT actively holding keyUse itself (e.g. SafetyRetreat Shield)!
        if (engaged && baritone != null) {
            var inControl = baritone.getPathingControlManager().mostRecentInControl().orElse(null);
            if (inControl != null && inControl != this) {
                if (inControl == baritone.getSafetyRetreatProcess()) {
                    // Never keep a stale solid-wall GoalBlock tunnel goal across SafetyRetreat preemption,
                    // or resuming CombatProcess 1 tick later ping-pongs GoalBlock <-> GoalRunAwayFrom!
                    cachedRetreatTunneling = false;
                    cachedRetreatGoal = null;
                    cachedRetreatGoalAge = 0;
                }
                boolean retreatOwnsUse = inControl == baritone.getSafetyRetreatProcess()
                        && baritone.getSafetyRetreatProcess().isHoldingUseInput();
                if (retreatOwnsUse) {
                    holdingEatKey = false;
                    combatEating = false;
                    eatingTicks = 0;
                } else {
                    executor.releaseAllUseKeys(ctx);
                    stopCombatEating();
                }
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
        releaseRangedDodge();
        // 1. Single-tick temporary segment cleanup after combat movement so resumed workers never inherit combat goals
        if (needsSegmentCleanup) {
            if (!isSafeToCancel) {
                return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
            }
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

        // 2. Scan threats & incoming projectiles (reuses same-tick isActive() scan when available)
        double reach = ctx.playerController().getEntityReachDistance();
        ensureThreatScanCurrent(mode, now, player, reach);
        ProjectileThreat.Assessment projThreat = cachedProjThreat;
        List<TargetSnapshot> threats = cachedThreats;
        Map<Integer, LivingEntity> entityById = cachedEntityById;

        Optional<TargetSnapshot> primaryOpt = ThreatAssessor.selectPrimaryTarget(threats, defenseOrGuard);
        TargetSnapshot primary = primaryOpt.orElse(null);
        LivingEntity primaryEntity = primary != null ? entityById.get(primary.entityId) : null;

        // Track offensive target damage/kill progress & handle unreachable targets cleanly.
        // CRITICAL: NEVER increment stall/blacklist counters during defensive tactics (TACTICAL_RETREAT,
        // KITE_CREEPER, COMBAT_EAT) or while injured below retreat HP! Retreating away from a Skeleton
        // increases distance and deals zero damage — blacklisting the Skeleton we are fleeing from
        // causes CombatProcess to disengage mid-retreat the exact tick retaliation memory expires!
        float preRetreatHp = computeEffectiveRetreatHealth(player);
        boolean trackOffensiveStall = shouldTrackOffensiveTargetStall(
                retreating, currentTactic, player.getHealth() <= preRetreatHp);
        if (primary != null) {
            if (!trackOffensiveStall) {
                currentTargetId = primary.entityId;
                currentTargetLastHealth = primary.health;
                currentTargetBestDist = primary.distance;
                noProgressTicks = 0;
                noApproachTicks = 0;
                calcFailedTicks = 0;
            } else {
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

                // Anti-softlock: blacklist unreachable or stalled targets in both DEFEND/GUARD and HUNT modes
                int timeout = Math.max(40, Baritone.settings().combatTargetTimeoutTicks.value);
                boolean approachStalled = primary.distance > reach + 0.5 && noApproachTicks >= Math.min(100, timeout);
                boolean shouldBlacklist = defenseOrGuard
                        ? (calcFailedTicks >= 6 || noProgressTicks >= timeout || approachStalled)
                        : (calcFailedTicks >= 10 || noProgressTicks >= Math.max(timeout * 2, 240));
                if (shouldBlacklist) {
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
        boolean liveUnsafeToEat = hasLiveUnsafeEatThreat(player, projThreat, now);
        boolean hasSafeFood = now >= combatEatCooldownUntilTick
                && !liveUnsafeToEat
                && !player.isUnderWater() && !player.isInLava() && !player.isInPowderSnow
                && AutoEatProcess.selectBestFoodSlot(inv, player.getOffhandItem(), player.getFoodData().getFoodLevel(), player.getHealth()) != -1;
        WeaponSelector.WeaponChoice rangedChoice = WeaponSelector.selectBestRanged(
                inv, player.getOffhandItem(),
                Baritone.settings().itemSaver.value,
                Baritone.settings().itemSaverThreshold.value);
        boolean hasUsableRanged = rangedChoice.slot >= 0;

        ItemEntity lootTarget = findNearbyLoot(mode, player, now);
        boolean hasLoot = lootTarget != null;

        boolean isHard = ctx.world() != null && ctx.world().getDifficulty() == Difficulty.HARD;
        boolean hasDot = player.hasEffect(MobEffects.POISON) || player.hasEffect(MobEffects.WITHER);
        float effectiveRetreatHp = computeEffectiveRetreatHealth(player);

        // 4. Choose tactic via pure CombatTactics engine
        Tactic tactic = CombatTactics.chooseTactic(
                projThreat,
                primary,
                threats,
                player.getHealth(),
                player.getMaxHealth(),
                player.getFoodData().getFoodLevel(),
                effectiveRetreatHp,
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
        // Never suicidally charge an unshielded Creeper (especially on Hard Mode where a blast does 64.5 dmg!),
        // and never charge out onto a >= 5-block cavern cliff, solo high-burst mob, or unshielded/unarmored into fire!
        if (tactic == Tactic.ENGAGE_MELEE) {
            boolean shield = hasUsableShield(player) && !isShieldOnCooldown(player);
            int armor = player.getArmorValue();
            WeaponSelector.WeaponChoice meleeChoice = WeaponSelector.selectBestMelee(
                    player.getInventory().getNonEquipmentItems(),
                    primary != null ? primary.traits : Collections.emptySet(),
                    threats.size(),
                    (float) player.fallDistance,
                    Baritone.settings().combatAllowMaceSmash.value,
                    Baritone.settings().itemSaver.value,
                    Baritone.settings().itemSaverThreshold.value
            );
            boolean hasRealMeleeWeapon = meleeChoice.slot >= 0 && meleeChoice.score >= 6.0;
            if (CombatTactics.shouldAvoidMeleeCreeper(defenseOrGuard, primary, shield, armor, reach, isHard)) {
                tactic = Tactic.KITE_CREEPER;
            } else if (CombatTactics.shouldAvoidUnarmedMeleeFight(defenseOrGuard, hasRealMeleeWeapon, armor)
                    || CombatTactics.shouldAvoidUnsafeMeleeCharge(
                    defenseOrGuard, primary, threats, shield, armor, reach,
                    isMeleePursuitOverLethalCliff(player, primary),
                    player.getFoodData().getFoodLevel(),
                    isHard)) {
                tactic = Tactic.TACTICAL_RETREAT;
            }
        }
        currentTactic = tactic;
        currentTargetName = primaryEntity != null ? primaryEntity.getType().getDescription().getString() : "";

        // 5. Handle IDLE transition cleanly
        if (tactic == Tactic.IDLE) {
            cachedRetreatGoal = null;
            cachedRetreatGoalAge = 0;
            cachedRetreatTunneling = false;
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
            baritone.getInputOverrideHandler().setInputForceState(Input.MOVE_LEFT, false);
            baritone.getInputOverrideHandler().setInputForceState(Input.MOVE_RIGHT, false);
            baritone.getInputOverrideHandler().setInputForceState(Input.SNEAK, false);
        }

        // 7. Mid-action safety: if not safe to cancel (e.g. mid-jump over a gap), still defend/hit in place
        //    without issuing a brand-new movement goal until landed!
        boolean canIssueMovementGoal = isSafeToCancel || usedMovementGoal;

        // 8. Execute chosen tactic
        switch (tactic) {
            case DEFLECT_PROJECTILE:
                return tickDeflectProjectile(projThreat);
            case COMBAT_EAT:
                return tickCombatEat(player, inv, threats, projThreat, now);
            case TACTICAL_RETREAT:
                return tickTacticalRetreat(player, threats, projThreat, primary, primaryEntity, reach, mode, canIssueMovementGoal);
            case KITE_CREEPER:
                return tickKiteCreeper(player, primary, primaryEntity, threats, entityById, projThreat, canIssueMovementGoal);
            case ENGAGE_RANGED:
                return tickEngageRanged(player, primary, primaryEntity, threats.size(), projThreat, reach, mode, canIssueMovementGoal);
            case ENGAGE_MELEE:
                return tickEngageMelee(player, primary, primaryEntity, threats.size(), projThreat, reach, mode, canIssueMovementGoal, false);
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

    /**
     * Pure rule: abort combat eating ONLY on direct entity-sourced attacks (e.g. mob swing or arrow),
     * NEVER on Poison II (ticks every 12t < 32t eat time!), Wither, or Fire DOT ticks — otherwise a
     * poisoned/burning Hard-Mode player can NEVER finish eating to out-heal the DOT!
     */
    public static boolean shouldAbortCombatEatOnHurt(boolean hasEntityDamageSource, double nearestThreatDist) {
        return hasEntityDamageSource || nearestThreatDist < CombatTactics.INTERRUPT_EAT_DISTANCE;
    }

    /**
     * Pure rule: a cave ledge where we literally just took an arrow or mob hit within the last
     * 7 seconds ({@code <= 140t}) and haven't moved at least 5 blocks away from is NOT safe cover!
     * Prevents {@code shouldHoldCoverDuringRetreat} and {@code COMBAT_EAT} from freezing on a ledge
     * while a lower Skeleton lobs parabolic arrows over the lip (exact h5 17:18-17:26 death fix!).
     */
    public static boolean isCoverInvalidatedByRecentHit(
            long nowTick,
            long lastHitTick,
            BlockPos feet,
            BlockPos lastHitPos
    ) {
        if (lastHitTick == Long.MIN_VALUE || nowTick - lastHitTick > 140L || nowTick < lastHitTick) {
            return false;
        }
        return lastHitPos == null || feet == null || feet.distSqr(lastHitPos) <= 25;
    }

    /**
     * Pure rule: NEVER drop Shield and stand still for 32 ticks to {@code COMBAT_EAT} while ANY
     * unfiltered live hostile is exposed to shoot us (ranged with LOS <= 22m or actively targeting
     * within 15m across a parabolic ledge), an arrow is already airborne, we were just hit on this
     * exact spot, a hostile is within close melee rush range (<= 4.5m), or a Creeper is swelling <= 8.5m!
     */
    public static boolean shouldBlockCombatEatForLiveThreat(
            boolean hasCloseHostile,
            boolean hasExposedRanged,
            boolean hasSwellingCreeper
    ) {
        return hasCloseHostile || hasExposedRanged || hasSwellingCreeper;
    }

    private boolean hasLiveUnsafeEatThreat(LocalPlayer player, ProjectileThreat.Assessment projThreat, long now) {
        if (ctx == null || player == null || ctx.world() == null) {
            return false;
        }
        if (projThreat != null && projThreat.action != ProjectileThreat.Action.NONE) {
            return true;
        }
        if (isCoverInvalidatedByRecentHit(now, lastEntityHitTick, ctx.playerFeet(), lastEntityHitPos)) {
            return true;
        }
        boolean hasCloseHostile = false;
        boolean hasExposedRanged = false;
        boolean hasSwellingCreeper = false;
        for (Entity entity : ctx.entities()) {
            if (!(entity instanceof LivingEntity living) || living == player || !living.isAlive()) {
                continue;
            }
            if (!ThreatAssessor.isHostilePvEThreat(living, player, false)) {
                continue;
            }
            double distSq = living.distanceToSqr(player);
            if (distSq > 22.0 * 22.0) {
                continue;
            }
            if (living instanceof Creeper creeper && creeper.getSwellDir() > 0 && distSq <= 8.5 * 8.5) {
                hasSwellingCreeper = true;
                break;
            }
            boolean los = player.hasLineOfSight(living);
            if (distSq <= 4.5 * 4.5 && (los || distSq <= 2.8 * 2.8)) {
                hasCloseHostile = true;
                break;
            }
            if (ThreatAssessor.classifyTraits(living).contains(ThreatTrait.RANGED)) {
                boolean targetingAcrossLedge = distSq <= 15.0 * 15.0
                        && ((living instanceof Mob m && m.getTarget() == player)
                                || ThreatAssessor.isAimingRangedAttack(living));
                if (los || targetingAcrossLedge) {
                    hasExposedRanged = true;
                    break;
                }
            }
        }
        return shouldBlockCombatEatForLiveThreat(hasCloseHostile, hasExposedRanged, hasSwellingCreeper);
    }

    private PathingCommand tickCombatEat(
            LocalPlayer player,
            List<ItemStack> inv,
            List<TargetSnapshot> threats,
            ProjectileThreat.Assessment projThreat,
            long now
    ) {
        executor.releaseAllUseKeys(ctx);
        if (player.isUnderWater() || player.isInLava() || player.isInPowderSnow
                || hasLiveUnsafeEatThreat(player, projThreat, now)) {
            stopCombatEating();
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        if (!(player.containerMenu instanceof InventoryMenu)) {
            WorkstationSession.safeCloseMenu(ctx, ctx.playerController());
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        // Only abort eating when hit by an actual mob/projectile — NOT on Poison II / Wither / Fire DOT ticks!
        if (player.hurtTime > 0) {
            DamageSource ds = player.getLastDamageSource();
            boolean entityHit = ds != null && ds.getEntity() != null;
            double nearestDist = Double.POSITIVE_INFINITY;
            if (threats != null) {
                for (TargetSnapshot t : threats) {
                    if (t != null && t.distance < nearestDist) {
                        nearestDist = t.distance;
                    }
                }
            }
            if (shouldAbortCombatEatOnHurt(entityHit, nearestDist)) {
                stopCombatEating();
                return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
            }
        }
        int slot = AutoEatProcess.selectBestFoodSlot(
                inv, player.getOffhandItem(), player.getFoodData().getFoodLevel(), player.getHealth());
        if (slot == -1 || eatingTicks > 90) {
            if (eatingTicks > 90 && ctx != null && ctx.world() != null) {
                combatEatCooldownUntilTick = ctx.world().getGameTime() + 80L;
            }
            stopCombatEating();
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        if (slot >= 9) {
            if (eatSwapCooldown > 0) {
                eatSwapCooldown--;
            } else if (baritone != null && baritone.getInventoryBehavior() != null) {
                baritone.getInventoryBehavior().attemptToPutOnHotbar(slot, s -> false);
                eatSwapCooldown = 4;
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
        // Call processRightClick BEFORE setting keyUse down so offhand eating starts cleanly
        // before Minecraft.handleKeybinds() can trigger a right-clickable mainhand item.
        if (!player.isUsingItem()) {
            ctx.playerController().processRightClick(player, ctx.world(), hand);
        }
        Minecraft mc = ctx.minecraft();
        if (mc != null && mc.options != null) {
            mc.options.keyUse.setDown(true);
            holdingEatKey = true;
        }
        return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
    }

    private PathingCommand tickTacticalRetreat(
            LocalPlayer player,
            List<TargetSnapshot> threats,
            ProjectileThreat.Assessment projThreat,
            TargetSnapshot primary,
            LivingEntity primaryEntity,
            double reach,
            CombatMode mode,
            boolean canIssueMovementGoal
    ) {
        stopCombatEating();
        retreating = true;

        // Never drown while tactically retreating in water: always surface when oxygen drops
        if (player.isUnderWater() && player.getAirSupply() < player.getMaxAirSupply() * 0.65) {
            baritone.getInputOverrideHandler().setInputForceState(Input.JUMP, true);
        }

        // TOP PRIORITY IN TACTICAL RETREAT: NEVER turn around to swing at a Zombie at 2.8m while a
        // swelling Creeper is about to detonate within blast range! Block the blast with our Shield
        // (or place an emergency blast-shield block when unshielded) BEFORE any melee counter-attack.
        boolean isHard = ctx.world() != null && ctx.world().getDifficulty() == Difficulty.HARD;
        TargetSnapshot imminentCreeper = findImminentSwellingCreeper(threats, 12.0);
        if (imminentCreeper != null) {
            double maxBlastCheck = imminentCreeper.creeperPowered ? 11.5 : (isHard ? 6.2 : 5.5);
            if (imminentCreeper.distance <= maxBlastCheck) {
                boolean shieldReady = Baritone.settings().combatUseShield.value
                        && hasUsableShield(player) && !isShieldOnCooldown(player);
                float minShieldSwell = isHard ? 0.35f : 0.45f;
                if (shieldReady && (imminentCreeper.creeperSwell >= minShieldSwell || imminentCreeper.distance <= 4.5)) {
                    if (executor.raiseShieldFacing(baritone, ctx, imminentCreeper.aimPoint, true)) {
                        return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
                    }
                } else if (!shieldReady) {
                    LivingEntity cEnt = cachedEntityById.get(imminentCreeper.entityId);
                    boolean pathStepsInto = cEnt != null
                            && SafetyRetreatProcess.activePathStepsCloserTo(baritone, ctx, cEnt.position());
                    if (cEnt instanceof Creeper cEntity
                            && SafetyRetreatProcess.shouldTriggerUnshieldedCreeperBlastShield(
                                    false, player.getHealth(), imminentCreeper.distance, imminentCreeper.creeperSwell, pathStepsInto)) {
                        cachedRetreatTunneling = false;
                        if (SafetyRetreatProcess.tryPlaceCreeperBlastShield(baritone, ctx, cEntity)) {
                            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
                        }
                        if (pathStepsInto) {
                            Rotation face = BallisticsSolver.calcDirectAim(ctx.playerHead(), cEntity.getBoundingBox().getCenter());
                            baritone.getLookBehavior().updateTarget(face, true, true);
                            if (baritone.getInputOverrideHandler() != null) {
                                baritone.getInputOverrideHandler().setInputForceState(Input.MOVE_FORWARD, false);
                                baritone.getInputOverrideHandler().setInputForceState(Input.SPRINT, false);
                                BlockStateInterface bsiBack = baritone.bsi != null ? baritone.bsi : new BlockStateInterface(ctx);
                                if (SafetyRetreatProcess.isSafeBackpedalPos(ctx, bsiBack)) {
                                    baritone.getInputOverrideHandler().setInputForceState(Input.MOVE_BACK, true);
                                }
                            }
                            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
                        }
                    }
                }
            }
        }

        // CRITICAL: Never turn your back to a fast un-outrunnable chaser (baby zombie, spider) biting
        // your ankles — or turn your back to slowly dig solid deepslate in a dead-end cave tunnel while
        // Zombies are 0.7m behind you! Check ALL threats, not just `primary`.
        // Always block/escape a swelling Creeper within 7.5m first!
        boolean underground = ctx.world() != null && !ctx.world().canSeeSky(ctx.playerFeet());
        boolean cannotSprint = player.getFoodData().getFoodLevel() <= 6;
        IPathExecutor curExec = baritone != null ? baritone.getPathingBehavior().getCurrent() : null;
        boolean pathCalcInProgress = baritone != null && baritone.getPathingBehavior().getInProgress().isPresent();
        boolean pathWalksInto = curExec != null && curExec.getPath() != null
                && doesRetreatPathWalkIntoThreat(curExec.getPath().positions(), curExec.getPosition(), player.position(), threats);
        boolean execNullOrStub = curExec == null || curExec.getPath() == null
                || curExec.getPath().positions().size() <= 2
                || curExec.getPosition() >= curExec.getPath().positions().size() - 1;
        boolean noEscapeStubPath = isNoEscapeRetreatStub(
                cachedRetreatGoal != null, cachedRetreatGoalAge, pathCalcInProgress, execNullOrStub);
        boolean beingHitByCloseMelee = player.hurtTime > 0 && hasCloseMeleeThreatWithin(threats, 3.0);
        boolean pathBlocked = pathWalksInto || noEscapeStubPath;
        boolean trappedBelowOverhead = false;
        if (pathWalksInto && threats != null) {
            for (TargetSnapshot ot : threats) {
                if (ot != null && ot.position != null && ot.position.y >= player.getY() + 2.5 && ot.distance <= 16.0) {
                    trappedBelowOverhead = true;
                    break;
                }
            }
        }
        boolean physicallyCornered = isPhysicallyCorneredInTunnel(
                underground, cachedRetreatTunneling, pathWalksInto, noEscapeStubPath, beingHitByCloseMelee,
                trappedBelowOverhead);
        boolean corneredInTunnel = physicallyCornered || cannotSprint;
        if (!ThreatAssessor.hasUnkillableThreatWithin(threats, 16.0)
                && !shouldBlockRetreatMeleeForCreeper(threats)) {
            boolean shieldReady = Baritone.settings().combatUseShield.value
                    && hasUsableShield(player) && !isShieldOnCooldown(player);
            int closeMeleeCount = 0;
            TargetSnapshot urgentFast = null;
            LivingEntity urgentFastEntity = null;
            double bestFastDist = Double.POSITIVE_INFINITY;
            TargetSnapshot urgentClose = null;
            LivingEntity urgentCloseEntity = null;
            double bestCloseDist = Double.POSITIVE_INFINITY;
            boolean exposedRangedNow = false;
            for (TargetSnapshot rt : threats) {
                if (rt != null && rt.hasTrait(ThreatTrait.RANGED) && rt.hasLineOfSight && rt.distance <= 22.0) {
                    exposedRangedNow = true;
                    break;
                }
            }
            for (TargetSnapshot t : threats) {
                if (t == null || t.isSwellingCreeper() || t.distance > 5.2 || (!t.hasLineOfSight && t.distance > 2.5)) {
                    continue;
                }
                LivingEntity ent = cachedEntityById.get(t.entityId);
                if (ent == null || !ent.isAlive()) {
                    continue;
                }
                boolean fastChaser = (ent instanceof Mob mob && mob.isBaby()) || ent instanceof Spider;
                boolean unarmoredNoShieldHard = isHard && player.getArmorValue() == 0 && !shieldReady;
                if (shouldCounterAttackFastChaserDuringRetreat(
                        fastChaser, t.distance, t.hasLineOfSight, player.getHealth(),
                        exposedRangedNow || unarmoredNoShieldHard)
                        && t.distance < bestFastDist) {
                    bestFastDist = t.distance;
                    urgentFast = t;
                    urgentFastEntity = ent;
                }
                if (!isEligibleForRetreatCornerCounterAttack(t, shieldReady, pathBlocked)) {
                    continue;
                }
                if (t.distance <= 4.0) {
                    closeMeleeCount++;
                }
                // When only sprint-starved (not physically trapped in a dead-end), only counter-attack
                // melee mobs actually touching/in swing reach at our elevation (allow up to 2.2 blocks
                // vertical delta for mounted Camel Husk riders!) — never climb up a ledge into crossfire!
                boolean isMountedRider = ent.isPassenger();
                boolean isSpearCharging = WeaponSelector.isSpear(ent.getMainHandItem()) && ent.isUsingItem();
                if (shouldSkipRetreatCounterAttackForShieldBlock(
                        shieldReady, isSpearCharging, isMountedRider && t.hasTrait(ThreatTrait.HIGH_BURST_MELEE))) {
                    // NEVER drop a ready Shield to swing a 3m sword into a 4.5m charging Camel Husk / Spear joust!
                    continue;
                }
                double maxCornerDist = physicallyCornered ? 3.8 : Math.min(3.4, reach + 0.4);
                boolean sameElevation = physicallyCornered || Math.abs(t.position.y - player.getY()) <= (isMountedRider ? 2.2 : 1.2);
                if (t.distance <= maxCornerDist && sameElevation && t.distance < bestCloseDist) {
                    bestCloseDist = t.distance;
                    urgentClose = t;
                    urgentCloseEntity = ent;
                }
            }
            if (urgentFast != null && urgentFastEntity != null) {
                return tickEngageMelee(player, urgentFast, urgentFastEntity, threats.size(), projThreat, reach, mode, canIssueMovementGoal, true);
            }
            if (urgentClose != null && urgentCloseEntity != null
                    && shouldStandAndFightCorneredMelee(closeMeleeCount, urgentClose.distance, shieldReady, corneredInTunnel)) {
                return tickEngageMelee(player, urgentClose, urgentCloseEntity, threats.size(), projThreat, reach, mode, canIssueMovementGoal, true);
            }
        }

        // Sidestep unblockable incoming Witch splash potions / Wither skulls instead of raising a useless shield!
        if (projThreat != null && projThreat.action == ProjectileThreat.Action.SIDESTEP) {
            executor.releaseShield(ctx);
            applySidestepStrafe(player, projThreat);
        }

        // Raise shield during tactical retreat for:
        //   1. an incoming blockable arrow/projectile already in flight (projThreat.action == SHIELD),
        //   2. an aiming ranged mob (e.g. Skeleton/Parched drawing bow with LOS within 22m — tightened to
        //      late draw >= 14t once pinned on the same tile for >= 25t, and skipped while wading in water
        //      so water slowness + Parched bow draw can NEVER pin us under a charging Spear/Camel Husk!),
        //   3. a swelling Creeper within blast radius!
        // Between shots (when aimingRangedAttack == false), drop shield immediately to sprint at full speed.
        BlockPos curFeet = ctx.playerFeet();
        if (retreatShieldPinPos == null || curFeet.distSqr(retreatShieldPinPos) > 36) {
            retreatShieldPinPos = curFeet;
            retreatShieldPinTicks = 0;
        }
        int aimingRangedCount = 0;
        if (threats != null) {
            for (TargetSnapshot rt : threats) {
                if (rt != null && rt.aimingRangedAttack && rt.hasLineOfSight && rt.distance <= 22.0) {
                    aimingRangedCount++;
                }
            }
        }
        int shieldRemDur = remainingShieldDurability(player);
        int minDrawTicks = SafetyRetreatProcess.computeRetreatShieldMinDrawTicks(
                retreatShieldPinTicks, aimingRangedCount, shieldRemDur);
        // Priority 1 (after swelling Creepers): block high-speed mounted Camel Husk / couched Spear charges
        // BEFORE checking ranged bows so we face the charging Spear Husk dead-on with full 5-tick warmup +
        // 180-deg slew margin (eliminating the 6.5m->5.8m Parched dead zone that left sh=336/336 unused!).
        Vec3 shieldFacePoint = null;
        boolean shieldingHighBurst = false;
        if (threats != null) {
            double bestBurstDist = Double.POSITIVE_INFINITY;
            for (TargetSnapshot bt : threats) {
                LivingEntity bEnt = bt != null ? cachedEntityById.get(bt.entityId) : null;
                boolean isMounted = bEnt != null && bEnt.isPassenger();
                boolean isSpearCharging = bEnt != null
                        && WeaponSelector.isSpear(bEnt.getMainHandItem()) && bEnt.isUsingItem();
                if (shouldShieldCloseHighBurstInRetreat(bt, cannotSprint, isMounted, isSpearCharging)
                        && bt.distance < bestBurstDist) {
                    bestBurstDist = bt.distance;
                    Vec3 aim = bt.aimPoint;
                    if (bEnt != null && bt.distance > 1.2) {
                        Entity root = isMounted ? bEnt.getRootVehicle() : bEnt;
                        Vec3 vel = root != null ? root.getDeltaMovement() : Vec3.ZERO;
                        double horizSpd = Math.hypot(vel.x, vel.z);
                        if (horizSpd > 0.05) {
                            double leadScale = Math.min(1.0, 0.75 / horizSpd);
                            aim = aim.add(vel.x * leadScale, 0.0, vel.z * leadScale);
                        }
                    }
                    shieldFacePoint = aim;
                    shieldingHighBurst = true;
                }
            }
        }
        long retreatNowTick = ctx.world() != null ? ctx.world().getGameTime() : 0L;
        boolean coverInvalidatedByRangedHit = isCoverInvalidatedByRecentHit(
                retreatNowTick, lastRangedHitTick, curFeet, lastRangedHitPos);
        if (shieldFacePoint == null) {
            shieldFacePoint = findImminentShieldTarget(
                    threats, projThreat, cachedEntityById, minDrawTicks, player.isInWater(),
                    retreatShieldPinTicks, shieldRemDur, player.getHealth(), coverInvalidatedByRangedHit);
        }
        boolean usableShield = Baritone.settings().combatUseShield.value
                && hasUsableShield(player) && !isShieldOnCooldown(player);
        if (shieldFacePoint != null && usableShield) {
            if (executor.raiseShieldFacing(baritone, ctx, shieldFacePoint, true)) {
                if (!shieldingHighBurst) {
                    retreatShieldPinTicks++;
                }
                BlockStateInterface bsiBack = baritone.bsi != null ? baritone.bsi : new BlockStateInterface(ctx);
                if (baritone != null && baritone.getInputOverrideHandler() != null) {
                    baritone.getInputOverrideHandler().setInputForceState(Input.MOVE_FORWARD, false);
                    baritone.getInputOverrideHandler().setInputForceState(Input.SPRINT, false);
                    if (SafetyRetreatProcess.isSafeBackpedalPos(ctx, bsiBack)) {
                        baritone.getInputOverrideHandler().setInputForceState(Input.MOVE_BACK, true);
                    }
                }
                return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
            }
        } else if (executor.isShielding() || player.isBlocking()) {
            executor.releaseShield(ctx);
        }

        // Underground tunnel Skeleton cover plug: between shots (when Shield is NOT raised this tick!),
        // if cornered/tunneling or <= 10 HP under close Skeleton fire (1.6..12m) with no close melee
        // crowding us, drop a 1-2 block solid cover wall in 1-2 ticks instead of turning our back for
        // 7+ seconds to dig 4 blocks of solid deepslate (exact h2 30:57-31:02 death fix!).
        long coverNowTick = ctx.world() != null ? ctx.world().getGameTime() : 0L;
        if (underground && coverNowTick >= rangedCoverCooldownUntilTick && threats != null && !player.isInLava()) {
            double nearestExposedRangedDist = Double.POSITIVE_INFINITY;
            Vec3 nearestExposedRangedPos = null;
            double nearestMeleeForCover = Double.POSITIVE_INFINITY;
            for (TargetSnapshot ct : threats) {
                if (ct == null || ct.position == null) {
                    continue;
                }
                if (ct.hasTrait(ThreatTrait.RANGED)) {
                    if (ct.hasLineOfSight && ct.distance < nearestExposedRangedDist) {
                        nearestExposedRangedDist = ct.distance;
                        nearestExposedRangedPos = ct.position;
                    }
                } else if (!ct.isSwellingCreeper() && (ct.hasLineOfSight || ct.distance <= 2.5)) {
                    if (ct.distance < nearestMeleeForCover) {
                        nearestMeleeForCover = ct.distance;
                    }
                }
            }
            if (nearestExposedRangedPos != null
                    && shouldPlaceUndergroundRangedCover(
                            true, physicallyCornered || cachedRetreatTunneling,
                            player.getHealth(), nearestExposedRangedDist, nearestMeleeForCover, usableShield)) {
                boolean allowOpenWallPillar = !usableShield && (physicallyCornered || cachedRetreatTunneling);
                if (SafetyRetreatProcess.tryPlaceRangedCoverWall(baritone, ctx, nearestExposedRangedPos, allowOpenWallPillar)) {
                    if (++rangedCoverAttemptTicks >= 12) {
                        rangedCoverCooldownUntilTick = coverNowTick + 40L;
                        rangedCoverAttemptTicks = 0;
                    }
                    return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
                }
                rangedCoverAttemptTicks = 0;
            } else {
                rangedCoverAttemptTicks = 0;
            }
        }

        // Shieldless ranged arrow/bow evasion during tactical_retreat: ONLY burst diagonally perpendicular
        // during the actual shot-release & flight window (airborne arrow OR Skeleton bow draw >= 13t) so the
        // other 27+ ticks per shot cycle let GoalRunAway sprint/walk 100% straight away out of bow range!
        if (!usableShield && !player.isInWater() && !player.isInLava()) {
            Vec3 rangedOrigin = findShieldlessRangedDodgeOriginLive(threats, projThreat);
            if (rangedOrigin != null) {
                BlockStateInterface bsiDodge = baritone.bsi != null ? baritone.bsi : new BlockStateInterface(ctx);
                double awayX = player.getX() - rangedOrigin.x;
                double awayZ = player.getZ() - rangedOrigin.z;
                long nowTick = ctx.world().getGameTime();
                if (nowTick - dodgeSideFlipTick >= 75L) {
                    dodgeSideSign = -dodgeSideSign;
                    dodgeSideFlipTick = nowTick;
                }
                double[] dodge = SafetyRetreatProcess.computeRangedDodgeVector(awayX, awayZ, dodgeSideSign);
                if (!SafetyRetreatProcess.isSafeHorizontalStep(ctx, bsiDodge, dodge[0], dodge[1])) {
                    dodgeSideSign = -dodgeSideSign;
                    dodgeSideFlipTick = nowTick;
                    dodge = SafetyRetreatProcess.computeRangedDodgeVector(awayX, awayZ, dodgeSideSign);
                }
                if (!SafetyRetreatProcess.isSafeHorizontalStep(ctx, bsiDodge, dodge[0], dodge[1])) {
                    // Wall-hug fallback: pure 90-deg perpendicular strafe when diagonal-away hits stone behind us!
                    dodge = SafetyRetreatProcess.computePurePerpDodgeVector(awayX, awayZ, dodgeSideSign);
                    if (!SafetyRetreatProcess.isSafeHorizontalStep(ctx, bsiDodge, dodge[0], dodge[1])) {
                        dodgeSideSign = -dodgeSideSign;
                        dodgeSideFlipTick = nowTick;
                        dodge = SafetyRetreatProcess.computePurePerpDodgeVector(awayX, awayZ, dodgeSideSign);
                    }
                }
                if (SafetyRetreatProcess.isSafeHorizontalStep(ctx, bsiDodge, dodge[0], dodge[1])) {
                    Vec3 lookDest = ctx.playerHead().add(dodge[0] * 6.0, 0.0, dodge[1] * 6.0);
                    Rotation dodgeRot = BallisticsSolver.calcDirectAim(ctx.playerHead(), lookDest);
                    baritone.getLookBehavior().updateTarget(dodgeRot, true, true);
                    if (baritone.getInputOverrideHandler() != null) {
                        baritone.getInputOverrideHandler().clearAllKeys();
                        baritone.getInputOverrideHandler().setInputForceState(Input.MOVE_FORWARD, true);
                        if (player.getFoodData().getFoodLevel() > 6) {
                            baritone.getInputOverrideHandler().setInputForceState(Input.SPRINT, true);
                        }
                        BlockPos stepAhead = BlockPos.containing(
                                player.getX() + dodge[0] * 0.9,
                                player.getY(),
                                player.getZ() + dodge[1] * 0.9
                        );
                        if (!bsiDodge.get0(stepAhead).canBeReplaced()
                                && bsiDodge.get0(stepAhead.above()).canBeReplaced()
                                && bsiDodge.get0(stepAhead.above(2)).canBeReplaced()) {
                            baritone.getInputOverrideHandler().setInputForceState(Input.JUMP, true);
                        }
                    }
                    forcingRangedDodge = true;
                    return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
                }
            }
        }

        boolean hasUnkillable = ThreatAssessor.hasUnkillableThreatWithin(threats, 20.0);
        // When already safely behind solid UNDERGROUND cave cover (>= 12m from every normal threat,
        // zero LOS, no incoming projectile), HOLD COVER instead of chasing an unreachable 24m GoalRunAway
        // back out of a cave alcove straight through a Skeleton/Creeper! On the open sky surface, NEVER
        // freeze on a cliff rim just because a Trident Drowned / Skeleton momentarily dipped behind a lip —
        // keep sprinting cleanly out of range via GoalRunAway!
        boolean coverInvalidatedByAnyHit = isCoverInvalidatedByRecentHit(
                retreatNowTick, lastEntityHitTick, curFeet, lastEntityHitPos);
        if (shouldHoldCoverDuringRetreat(
                underground, hasUnkillable, projThreat != null, threats, 12.0, coverInvalidatedByAnyHit)) {
            if (baritone != null && baritone.getInputOverrideHandler() != null) {
                baritone.getInputOverrideHandler().clearAllKeys();
            }
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        if (!canIssueMovementGoal) {
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        BlockPos[] avoid = buildAvoidArray(threats, projThreat);
        if (avoid.length == 0) {
            retreating = false;
            cachedRetreatTunneling = false;
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        usedMovementGoal = true;

        // Dead-end cave protection: if our current GoalRunAway path is U-turning straight back into
        // a nearby threat (< 7.5m) because the cave alcove dead-ended with allowTunneling=false,
        // dig 4 blocks into the wall away from ALL threats simultaneously to establish instant rock cover
        // (never start slow tunneling with our back turned when a melee chaser is already <= 5.5m away!).
        boolean closeMeleePressing = false;
        for (TargetSnapshot t : threats) {
            if (t != null && !t.isSwellingCreeper() && !t.hasTrait(ThreatTrait.RANGED)
                    && t.distance <= 5.5 && (t.hasLineOfSight || t.distance <= 2.5)) {
                closeMeleePressing = true;
                break;
            }
        }
        boolean closeCreeperPresent = hasCloseCreeperBlockingTunneling(threats);
        if (closeCreeperPresent && cachedRetreatTunneling) {
            // Abort slow solid-stone digging immediately when any Creeper closes within 8.5m so
            // GoalRunAway keeps full open-air separation instead of turning our back on a fuse!
            cachedRetreatTunneling = false;
            cachedRetreatGoal = null;
            cachedRetreatGoalAge = 0;
        }
        if (shouldTriggerRetreatTunneling(
                cachedRetreatTunneling, physicallyCornered, closeMeleePressing, player.isInLava(), closeCreeperPresent)) {
            BlockPos coverGoal = computeTunnelCoverTarget(ctx.playerFeet(), threats);
            if (coverGoal != null) {
                cachedRetreatGoal = new GoalBlock(coverGoal);
                cachedRetreatGoalAge = 0;
                cachedRetreatTunneling = true;
            }
        }

        if (cachedRetreatTunneling) {
            if (++cachedRetreatGoalAge >= 45 || (cachedRetreatGoal != null && cachedRetreatGoal.isInGoal(ctx.playerFeet()))) {
                cachedRetreatTunneling = false;
                cachedRetreatGoal = null;
                cachedRetreatGoalAge = 0;
            }
        }

        if (!cachedRetreatTunneling) {
            BlockPos[] quantized = quantizeRetreatAvoidPositions(avoid, ctx.playerFeet());
            double retreatDist = computeRetreatDistance(threats, hasUnkillable);
            boolean atCachedGoal = cachedRetreatGoal != null && cachedRetreatGoal.isInGoal(ctx.playerFeet());
            boolean pathThreatened = curExec != null && curExec.getPath() != null
                    && doesRetreatPathWalkIntoThreat(curExec.getPath().positions(), curExec.getPosition(), player.position(), threats);
            int refreshInterval = computeRetreatGoalRefreshInterval(pathThreatened);
            if (cachedRetreatGoal == null || atCachedGoal || ++cachedRetreatGoalAge >= refreshInterval) {
                cachedRetreatGoal = new GoalRunAway(retreatDist, quantized);
                cachedRetreatGoalAge = 0;
            }
        }
        final boolean allowTunnelNow = cachedRetreatTunneling;
        boolean nearWarden = false;
        if (hasUnkillable && threats != null) {
            for (TargetSnapshot t : threats) {
                if (t != null && t.hasTrait(ThreatTrait.UNKILLABLE_AVOID) && t.distance <= 14.0) {
                    LivingEntity ent = cachedEntityById.get(t.entityId);
                    if (ent instanceof Warden) {
                        nearWarden = true;
                        break;
                    }
                }
            }
        }
        if (!allowTunnelNow && baritone != null && baritone.getInputOverrideHandler() != null) {
            if (nearWarden) {
                // Sneak quietly away from Wardens instead of sprinting and generating Sonic Boom vibrations!
                baritone.getInputOverrideHandler().setInputForceState(Input.SPRINT, false);
                baritone.getInputOverrideHandler().setInputForceState(Input.SNEAK, true);
            } else {
                baritone.getInputOverrideHandler().setInputForceState(Input.SPRINT, true);
            }
        }
        final boolean undergroundRetreat = underground;
        return new PathingCommandContext(
                cachedRetreatGoal,
                PathingCommandType.REVALIDATE_GOAL_AND_PATH,
                () -> {
                    NaturalTerrainCalculationContext cc = new NaturalTerrainCalculationContext(baritone, allowTunnelNow, Collections.emptySet());
                    cc.maxFallHeightNoWater = computeRetreatMaxFallHeight(undergroundRetreat, cc.maxFallHeightNoWater);
                    cc.walkOnWaterOnePenalty = Math.max(cc.walkOnWaterOnePenalty, 40.0);
                    cc.waterWalkSpeed = Math.max(cc.waterWalkSpeed, 30.0);
                    return cc;
                }
        );
    }

    /**
     * Computes the horizontal retreat radius for {@link GoalRunAway}: ranged attackers (Skeletons,
     * Strays, Pillagers, Witches) require {@code 26.0m} so even after 4x4 quantization the player
     * clears their 16m bow range completely instead of stopping at "All done" 12.8m away under fire!
     */
    public static double computeRetreatDistance(List<TargetSnapshot> threats, boolean hasUnkillable) {
        if (threats != null) {
            for (TargetSnapshot t : threats) {
                if (t != null && t.hasTrait(ThreatTrait.RANGED)) {
                    return 26.0;
                }
            }
        }
        return hasUnkillable ? 24.0 : 18.0;
    }

    /**
     * Returns the most urgent actively swelling Creeper within {@code maxDist} blocks (ranked by
     * detonation urgency {@code swell * 2.0 + (powered ? 1.0 : 0.0) - dist * 0.15} rather than raw
     * distance so an about-to-detonate Creeper at 3.8m always beats a fresh Creeper at 3.0m!).
     */
    public static TargetSnapshot findImminentSwellingCreeper(List<TargetSnapshot> threats, double maxDist) {
        if (threats == null || threats.isEmpty()) {
            return null;
        }
        TargetSnapshot best = null;
        double bestUrgency = Double.NEGATIVE_INFINITY;
        for (TargetSnapshot t : threats) {
            if (t == null || !t.isSwellingCreeper()) {
                continue;
            }
            double effectiveMax = t.creeperPowered ? Math.max(maxDist, 12.0) : Math.min(maxDist, 7.5);
            if (t.distance <= effectiveMax) {
                double urgency = t.creeperSwell * 2.0 + (t.creeperPowered ? 1.0 : 0.0) - t.distance * 0.15;
                if (urgency > bestUrgency) {
                    bestUrgency = urgency;
                    best = t;
                }
            }
        }
        return best;
    }

    /**
     * Pure rule: during tactical retreat, NEVER drop our shield or stop fleeing to melee-trade with a
     * nearby Zombie/Spider when ANY swelling Creeper is within 7.5m!
     */
    public static boolean shouldBlockRetreatMeleeForCreeper(List<TargetSnapshot> threats) {
        return findImminentSwellingCreeper(threats, 7.5) != null;
    }

    /**
     * Pure rule: NEVER turn our back on a solo non-Creeper melee attacker within 3.0m during tactical
     * retreat — even at {@code <= 8 HP} without a shield — because a melee swing knocks the attacker
     * back cleanly whereas turning away lets it beat us to death inside a tunnel!
     */
    public static boolean shouldStandAndFightSoloMelee(int closeMeleeCount, double targetDistance) {
        return closeMeleeCount == 1 && targetDistance <= 3.0;
    }

    /**
     * Extended melee stand-and-fight rule for tactical retreat:
     * <ul>
     *   <li>Solo melee attacker within 3.0m (even unshielded), OR</li>
     *   <li>Cornered in a dead-end cave tunnel trying to dig rock while melee mobs are &lt;= 3.8m away
     *       (you can NEVER dig stone/deepslate faster than Zombies walk — hold the choke point!), OR</li>
     *   <li>Shield ready and a melee attacker is already touching us (&lt;= 2.4m) so turning our back
     *       would eat unblocked hits instead of blocking + Sword-sweeping the pack back!</li>
     * </ul>
     */
    /**
     * Pure dead-end cornered detector: underground, if {@code GoalRunAway} either U-turns into a threat,
     * collapses to a 0-2 block stub at a dead-end face (no open air behind us!), or we are actively taking
     * melee hits while pinned, we are physically cornered and MUST turn and fight instead of staring at a wall!
     */
    /**
     * Pure rule: returns {@code true} only when an actual non-ranged, non-swelling-Creeper melee
     * mob is within {@code maxDist} (with LOS or touching within 2.2m) so a ranged Skeleton arrow
     * hitting us from afar does NOT fake a dead-end corner while {@code GoalRunAway} has an open exit!
     */
    public static boolean hasCloseMeleeThreatWithin(List<TargetSnapshot> threats, double maxDist) {
        if (threats == null || threats.isEmpty()) {
            return false;
        }
        for (TargetSnapshot t : threats) {
            if (t != null && !t.isSwellingCreeper() && !t.hasTrait(ThreatTrait.RANGED)
                    && t.distance <= maxDist && (t.hasLineOfSight || t.distance <= 2.2)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Pure rule: filters candidates eligible for cornered melee counter-attacks during
     * {@code TACTICAL_RETREAT}. Never charge out to 3.6m via {@code GoalNear} into a ranged
     * Skeleton/Stray/Parched/Trident Drowned at low HP — only swing at a ranged mob if it is
     * literally blocking our exit inside 2.2m AND we either have a ready shield or are physically trapped!
     */
    public static boolean isEligibleForRetreatCornerCounterAttack(
            TargetSnapshot t,
            boolean shieldReady,
            boolean pathBlocked
    ) {
        if (t == null || t.isSwellingCreeper()) {
            return false;
        }
        if (t.hasTrait(ThreatTrait.RANGED)) {
            return t.distance <= 2.2 && (shieldReady || pathBlocked);
        }
        return true;
    }

    /**
     * Pure rule: while retreating underground (e.g. staircase breaking into the roof of a dark cave),
     * cap {@code maxFallHeightNoWater} to {@code 1} so {@code GoalRunAway} sprints cleanly BACK UP
     * our safe 1:1 staircase into solid rock cover instead of leaping 6-9 blocks down into a dark monster pit!
     */
    public static int computeRetreatMaxFallHeight(boolean underground, int baseMaxFall) {
        return underground ? Math.min(baseMaxFall, 1) : baseMaxFall;
    }

    /**
     * Pure rule: NEVER misdiagnose a freshly issued or actively calculating {@code GoalRunAway}
     * path ({@code curExec == null} on ticks 0-3 of A* search!) as a dead-end stub requiring
     * solid-wall tunneling (exact h2 12:14-12:18 bug where GoalBlock immediately hijacked every
     * 300-node open GoalRunAway path and froze the player digging stone with their back turned!).
     */
    public static boolean isNoEscapeRetreatStub(
            boolean hasActiveGoal,
            int cachedGoalAge,
            boolean pathCalcInProgress,
            boolean execNullOrStub
    ) {
        if (!hasActiveGoal || pathCalcInProgress || cachedGoalAge < 4) {
            return false;
        }
        return execNullOrStub;
    }

    /**
     * Pure rule: solid-wall retreat tunneling ({@code GoalBlock}) MUST ONLY trigger when
     * {@code physicallyCornered} (true dead-end stub or U-turn into a threat), NEVER merely because
     * {@code cannotSprint} ({@code food <= 6}) while an open 500-node {@code GoalRunAway} path
     * exists around a cave corner (exact h3 50:10-50:35 food=5 GoalBlock hijack death fix!).
     */
    public static boolean shouldTriggerRetreatTunneling(
            boolean alreadyTunneling,
            boolean physicallyCornered,
            boolean closeMeleePressing,
            boolean inLava
    ) {
        return !alreadyTunneling && physicallyCornered && !closeMeleePressing && !inLava;
    }

    /**
     * Pure rule: NEVER start or continue slow solid-wall retreat tunneling ({@code GoalBlock})
     * when ANY Creeper (swelling or approaching) is within 8.5 blocks — digging stone takes 0.4s+
     * per block and turns our back straight into a 1.5s detonation!
     */
    public static boolean hasCloseCreeperBlockingTunneling(List<TargetSnapshot> threats) {
        if (threats == null || threats.isEmpty()) {
            return false;
        }
        for (TargetSnapshot t : threats) {
            if (t != null && (t.isSwellingCreeper() || t.hasTrait(ThreatTrait.EXPLOSIVE))
                    && t.distance <= 8.5) {
                return true;
            }
        }
        return false;
    }

    public static boolean shouldTriggerRetreatTunneling(
            boolean alreadyTunneling,
            boolean physicallyCornered,
            boolean closeMeleePressing,
            boolean inLava,
            boolean closeCreeperPresent
    ) {
        return !closeCreeperPresent && shouldTriggerRetreatTunneling(
                alreadyTunneling, physicallyCornered, closeMeleePressing, inLava);
    }

    /**
     * Pure rule: filters out lower-elevation melee mobs stuck >= 1.8 blocks below us when idle in
     * DEFEND mode so we never leap off a safe staircase into a pit — EXCEPT never drop threats while
     * actively retreating (prevents 1-tick disengage flip-flops back into the cavern!) and never drop
     * wall-climbing Spiders that scale 2-block ledges in half a second!
     */
    public static boolean shouldIgnoreLowerElevationMeleeThreat(
            boolean isHunt,
            boolean isGuard,
            boolean recentAttacker,
            boolean retreating,
            boolean isRanged,
            boolean canClimbWalls,
            double threatY,
            double playerY,
            double distSq
    ) {
        if (isHunt || isGuard || recentAttacker || retreating || isRanged || canClimbWalls) {
            return false;
        }
        return threatY < playerY - 1.8 && distSq > 4.0 * 4.0;
    }

    public static boolean isPhysicallyCorneredInTunnel(
            boolean underground,
            boolean tunnelingForCover,
            boolean pathWalksIntoThreat,
            boolean noEscapeStubPath,
            boolean activelyBeingHit
    ) {
        return isPhysicallyCorneredInTunnel(
                underground, tunnelingForCover, pathWalksIntoThreat, noEscapeStubPath, activelyBeingHit, false);
    }

    /**
     * Extended cornered check: also treats an open-sky staircase/pit as physically cornered when
     * {@code GoalRunAway} with {@code allowTunneling=false} walks straight UP the only exit stairs
     * into an overhead threat (e.g. a Dawn Desert Mounted Spear Camel Husk camping over our hatch!),
     * triggering safe horizontal wall-tunneling instead of climbing into its 15-dmg Spear!
     */
    public static boolean isPhysicallyCorneredInTunnel(
            boolean underground,
            boolean tunnelingForCover,
            boolean pathWalksIntoThreat,
            boolean noEscapeStubPath,
            boolean activelyBeingHit,
            boolean trappedBelowOverheadThreat
    ) {
        if (tunnelingForCover) {
            return true;
        }
        if (trappedBelowOverheadThreat && pathWalksIntoThreat) {
            return true;
        }
        return underground && (pathWalksIntoThreat || noEscapeStubPath || activelyBeingHit);
    }

    public static boolean shouldStandAndFightCorneredMelee(
            int closeMeleeCount,
            double targetDistance,
            boolean hasUsableShield,
            boolean corneredInTunnel
    ) {
        if (closeMeleeCount <= 0) {
            return false;
        }
        if (shouldStandAndFightSoloMelee(closeMeleeCount, targetDistance)) {
            return true;
        }
        if (corneredInTunnel && targetDistance <= 3.8) {
            return true;
        }
        if (targetDistance <= 2.1) {
            // Mob is already inside biting reach hitting us — swing to knock the pack back instead of freezing!
            return true;
        }
        return hasUsableShield && targetDistance <= 2.4;
    }

    /**
     * Preserves exact threat coordinates when within 8 blocks of {@code playerFeet} so 4x4 grid
     * quantization can NEVER snap a close Zombie/Creeper onto the opposite side of the player and
     * send {@link GoalRunAway} sprinting straight into the mob! Distant threats (&gt; 8m) stay quantized
     * to 4x4 for retreat-goal cache stability.
     */
    public static BlockPos[] quantizeRetreatAvoidPositions(BlockPos[] avoid, BlockPos playerFeet) {
        if (avoid == null) {
            return new BlockPos[0];
        }
        BlockPos[] out = new BlockPos[avoid.length];
        for (int i = 0; i < avoid.length; i++) {
            BlockPos p = avoid[i];
            if (p == null) {
                continue;
            }
            if (playerFeet != null && p.distSqr(playerFeet) <= 64) {
                out[i] = p;
            } else {
                out[i] = new BlockPos((p.getX() >> 2) << 2, (p.getY() >> 2) << 2, (p.getZ() >> 2) << 2);
            }
        }
        return out;
    }

    /**
     * Picks the highest-priority point to face with a Shield during tactical retreat:
     * swelling Creeper &lt;= 5.5m &gt; incoming airborne projectile (when no melee mob is crowding &lt;= 4.5m)
     * &gt; aiming ranged mob with LOS &lt;= 16m (ONLY when no melee mob is within 7.0m — freezing dead in
     * place for 11+ ticks to wait for a Skeleton/Parched arrow while a Husk/Zombie closes in is lethal!).
     */
    private void releaseRangedDodge() {
        if (forcingRangedDodge && baritone != null && baritone.getInputOverrideHandler() != null) {
            baritone.getInputOverrideHandler().setInputForceState(Input.MOVE_FORWARD, false);
            baritone.getInputOverrideHandler().setInputForceState(Input.SPRINT, false);
            baritone.getInputOverrideHandler().setInputForceState(Input.JUMP, false);
        }
        forcingRangedDodge = false;
    }

    /**
     * Pure rule: only count offensive melee/ranged approach stall &amp; blacklisting during actual
     * offensive engagement — NEVER during defensive tactics ({@code TACTICAL_RETREAT}, {@code KITE_CREEPER},
     * {@code COMBAT_EAT}) or when injured below retreat HP!
     */
    public static boolean shouldTrackOffensiveTargetStall(
            boolean retreating,
            Tactic currentTactic,
            boolean belowRetreatHealth
    ) {
        if (retreating || belowRetreatHealth) {
            return false;
        }
        return currentTactic != Tactic.TACTICAL_RETREAT
                && currentTactic != Tactic.KITE_CREEPER
                && currentTactic != Tactic.COMBAT_EAT;
    }

    /**
     * Pure helper: keeps continuous 5.6 m/s sprint momentum during {@code GoalRunAway} retreats by
     * refreshing only every 36 ticks (1.8s) while the current path is cleanly escaping — preventing
     * 6-tick {@code softCancelIfSafe()} brake-checks that slowed retreat speed to 1.9 m/s!
     * Refreshes quickly (8 ticks) whenever a threat actually intercepts the active path ahead.
     */
    public static int computeRetreatGoalRefreshInterval(boolean pathWalksIntoThreat) {
        return pathWalksIntoThreat ? 8 : 36;
    }

    /**
     * Pure rule: continuous-pose ranged mobs ({@code Drowned} holding a trident where {@code startUsingItem()}
     * stays {@code true} 100% of every tick forever across {@code RangedAttackGoal}, {@code Blaze} staying
     * on fire across a volley, and {@code Pillager} holding/recharging a crossbow) NEVER release their
     * aiming pose between shots the way {@code AbstractSkeleton} resets its 20-tick bow draw!
     */
    public static boolean isContinuousPoseRangedMob(LivingEntity ent) {
        if (ent instanceof net.minecraft.world.entity.monster.zombie.Drowned drowned) {
            return drowned.getMainHandItem().is(Items.TRIDENT);
        }
        return ent instanceof net.minecraft.world.entity.monster.Blaze
                || ent instanceof net.minecraft.world.entity.monster.illager.Pillager;
    }

    /**
     * Pure rule: shieldless pre-fire perpendicular dodge ONLY triggers during an {@code AbstractSkeleton}'s
     * genuine 7-tick late bow-draw window ({@code bowDrawTicks >= 13}). Continuous-pose ranged mobs
     * (Trident Drowned / Blaze / Pillager) keep {@code aimingRangedAttack == true} 100% of every tick,
     * so pre-fire dodging them would freeze {@code GoalRunAway} forever; instead we sprint straight away
     * and dodge immediately when parabolic {@link ProjectileThreat} spots the launched projectile!
     */
    public static boolean shouldPreAimShieldlessDodge(boolean isSkeleton, int bowDrawTicks) {
        return isSkeleton && bowDrawTicks >= 13;
    }

    /**
     * Pure rule: pre-fire shield raising during {@code TACTICAL_RETREAT}. Skeletons follow their
     * dynamic draw threshold ({@code >= 6t}, tightening to {@code >= 14t} when pinned). Continuous-pose
     * mobs (Trident Drowned / Blaze / Pillager) ONLY pre-raise the shield at close range
     * ({@code distance <= 9.5m}, where projectile flight time is shorter than Minecraft's 5-tick shield
     * warmup) and cap pre-aim holding at {@code pinTicks < 18} so {@code GoalRunAway} always makes
     * continuous escape progress while airborne parabolic projectiles snap the shield up on demand!
     */
    /**
     * Pure rule: triggers an instant 1-2 tick underground throwaway-block cover plug between the
     * player and an exposed Skeleton ({@code 1.6..16m}) when cornered/tunneling or injured
     * ({@code <= 10 HP} or below retreat HP) and no close melee mob ({@code <= 3.2m}) is crowding us.
     */
    public static boolean shouldPlaceUndergroundRangedCover(
            boolean underground,
            boolean corneredOrTunneling,
            float playerHealth,
            double nearestExposedRangedDist,
            double nearestMeleeDist
    ) {
        return shouldPlaceUndergroundRangedCover(
                underground, corneredOrTunneling, playerHealth, nearestExposedRangedDist, nearestMeleeDist, true);
    }

    public static boolean shouldPlaceUndergroundRangedCover(
            boolean underground,
            boolean corneredOrTunneling,
            float playerHealth,
            double nearestExposedRangedDist,
            double nearestMeleeDist,
            boolean usableShield
    ) {
        double minMeleeClearance = (!usableShield && corneredOrTunneling) ? 2.2 : 3.2;
        return underground
                && nearestExposedRangedDist >= 1.6
                && nearestExposedRangedDist <= 16.0
                && nearestMeleeDist > minMeleeClearance
                && (corneredOrTunneling || playerHealth <= 10.0f);
    }

    public static boolean shouldPreAimRetreatShield(
            boolean isSkeleton,
            boolean continuousPoseRanged,
            int bowDrawTicks,
            int minBowDrawTicks,
            double distance,
            int pinTicks
    ) {
        return shouldPreAimRetreatShield(
                isSkeleton, continuousPoseRanged, bowDrawTicks, minBowDrawTicks, distance, pinTicks, 0, 20.0f);
    }

    public static boolean shouldPreAimRetreatShield(
            boolean isSkeleton,
            boolean continuousPoseRanged,
            int bowDrawTicks,
            int minBowDrawTicks,
            double distance,
            int pinTicks,
            int shieldRemainingDurability
    ) {
        return shouldPreAimRetreatShield(
                isSkeleton, continuousPoseRanged, bowDrawTicks, minBowDrawTicks, distance, pinTicks,
                shieldRemainingDurability, 20.0f);
    }

    /**
     * Full pre-aim retreat shield rule including point-blank &amp; critical-HP Skeleton protection:
     * <ul>
     *   <li>Within {@code 8.5m}, arrow flight time ({@code <= 5.3t}) is physically SHORTER than
     *       Minecraft's 5-tick Shield warmup + 180-deg turn, so healthy Shield ({@code > 40 dur})
     *       ALWAYS holds late-draw {@code >= 13t} (82.5% free ticks, 0 arrow damage).</li>
     *   <li>At critical HP ({@code <= 10.0}) within {@code 16.0m} with healthy Shield ({@code > 40 dur}),
     *       holds ultra-tight late-draw {@code >= 14t} (only 6t out of 40t = 85% free escape/plug time)
     *       instead of gambling on airborne-only reaction against a lethal 1-shot arrow!</li>
     * </ul>
     */
    public static boolean shouldPreAimRetreatShield(
            boolean isSkeleton,
            boolean continuousPoseRanged,
            int bowDrawTicks,
            int minBowDrawTicks,
            double distance,
            int pinTicks,
            int shieldRemainingDurability,
            float playerHealth
    ) {
        if (minBowDrawTicks == Integer.MAX_VALUE) {
            if (isSkeleton && shieldRemainingDurability > 40) {
                if (distance <= 8.5) {
                    return bowDrawTicks >= 11;
                }
                if (playerHealth <= 10.0f && distance <= 16.0) {
                    return bowDrawTicks >= 11;
                }
            }
            return false;
        }
        if (isSkeleton) {
            return bowDrawTicks >= minBowDrawTicks;
        }
        if (continuousPoseRanged) {
            return distance <= 9.5 && pinTicks < 18;
        }
        return pinTicks < 18;
    }

    /**
     * Pure rule: holding still behind cover during {@code TACTICAL_RETREAT} is ONLY safe when
     * genuinely underground (inside a cave alcove where {@code GoalRunAway(26)} might loop back
     * past the mob). On the open sky surface, keep sprinting over the ridge via {@code GoalRunAway}
     * instead of freezing on a cliff edge during a 2-tick LOS flicker!
     */
    public static boolean shouldHoldCoverDuringRetreat(
            boolean underground,
            boolean hasUnkillable,
            boolean hasIncomingProjectile,
            List<TargetSnapshot> threats,
            double minSafeDist
    ) {
        return shouldHoldCoverDuringRetreat(underground, hasUnkillable, hasIncomingProjectile, threats, minSafeDist, false);
    }

    public static boolean shouldHoldCoverDuringRetreat(
            boolean underground,
            boolean hasUnkillable,
            boolean hasIncomingProjectile,
            List<TargetSnapshot> threats,
            double minSafeDist,
            boolean coverInvalidatedByRecentHit
    ) {
        return underground
                && !hasUnkillable
                && !hasIncomingProjectile
                && !coverInvalidatedByRecentHit
                && isSafelyBehindCover(threats, minSafeDist);
    }

    /**
     * Pure rule: ranged threat continuity in {@code DEFEND} mode. Tracks active/visible ranged
     * attackers up to 26m 3D (or 30m 3D when within 22m horizontally, e.g. a Trident Drowned 19m
     * below a cliff!) and maintains continuity across momentary LOS flickers while retreating or
     * within the 80-tick ranged threat memory window so {@code GoalRunAway(26)} finishes cleanly
     * without oscillating back to the primary worker!
     */
    public static boolean isActiveRangedDefenseThreat(
            boolean isRanged,
            boolean hasLineOfSight,
            boolean aimingRangedAttack,
            boolean activelyTargetingPlayer,
            boolean recentlyDamagedPlayer,
            boolean retreating,
            boolean inRangedMemory,
            double distance3D,
            double horizontalDistance
    ) {
        if (!isRanged) {
            return false;
        }
        if (hasLineOfSight) {
            boolean active = aimingRangedAttack || activelyTargetingPlayer || recentlyDamagedPlayer || retreating;
            return active && (distance3D <= 26.0 || (horizontalDistance <= 22.0 && distance3D <= 30.0));
        }
        return (retreating || recentlyDamagedPlayer)
                && (inRangedMemory || distance3D <= 18.0)
                && horizontalDistance <= 25.0
                && distance3D <= 28.0;
    }

    /**
     * Live shieldless ranged dodge origin: triggers on airborne parabolic projectiles OR genuine
     * Skeleton/Parched late bow-draw windows ({@code getTicksUsingItem() >= 13}) so continuous-pose
     * mobs (Trident Drowned / Blaze / Pillager) never freeze {@code GoalRunAway} on 100% of ticks!
     */
    private Vec3 findShieldlessRangedDodgeOriginLive(
            List<TargetSnapshot> threats,
            ProjectileThreat.Assessment projThreat
    ) {
        if (projThreat != null && projThreat.action != ProjectileThreat.Action.NONE
                && projThreat.ticksToImpact <= 14.0 && projThreat.projectilePos != null) {
            return projThreat.projectilePos;
        }
        if (threats == null || threats.isEmpty()) {
            return null;
        }
        Vec3 best = null;
        double bestDist = Double.POSITIVE_INFINITY;
        for (TargetSnapshot t : threats) {
            if (t == null || !t.aimingRangedAttack || !t.hasLineOfSight
                    || t.distance > 20.0 || t.position == null || t.distance >= bestDist) {
                continue;
            }
            LivingEntity ent = cachedEntityById.get(t.entityId);
            boolean isSkel = ent instanceof net.minecraft.world.entity.monster.skeleton.AbstractSkeleton;
            int drawTicks = isSkel ? ((net.minecraft.world.entity.monster.skeleton.AbstractSkeleton) ent).getTicksUsingItem() : 0;
            if (!shouldPreAimShieldlessDodge(isSkel, drawTicks)) {
                continue;
            }
            bestDist = t.distance;
            best = t.position;
        }
        return best;
    }

    /**
     * Locates the threat origin for shieldless perpendicular arrow dodging during {@code TACTICAL_RETREAT}:
     * prefers an imminent airborne hostile projectile ({@code ticksToImpact <= 14}), otherwise the closest
     * aiming ranged mob (Skeleton/Parched/Stray/Bogged/Pillager/Trident Drowned) with clear LOS within 20m.
     */
    public static Vec3 findShieldlessRangedDodgeOrigin(
            List<TargetSnapshot> threats,
            ProjectileThreat.Assessment projThreat
    ) {
        if (projThreat != null && projThreat.action != ProjectileThreat.Action.NONE
                && projThreat.ticksToImpact <= 14.0 && projThreat.projectilePos != null) {
            return projThreat.projectilePos;
        }
        if (threats == null || threats.isEmpty()) {
            return null;
        }
        Vec3 best = null;
        double bestDist = Double.POSITIVE_INFINITY;
        for (TargetSnapshot t : threats) {
            if (t != null && t.aimingRangedAttack && t.hasLineOfSight
                    && t.distance <= 20.0 && t.position != null && t.distance < bestDist) {
                bestDist = t.distance;
                best = t.position;
            }
        }
        return best;
    }

    private float computeEffectiveRetreatHealth(LocalPlayer player) {
        float baseRetreatHp = Baritone.settings().combatRetreatHealth.value;
        if (Baritone.settings().humanMode.value && Baritone.settings().humanAutoRetreat.value) {
            baseRetreatHp = Math.max(baseRetreatHp, Baritone.settings().humanRetreatHealthThreshold.value);
        }
        boolean hard = ctx != null && ctx.world() != null && ctx.world().getDifficulty() == Difficulty.HARD;
        boolean dot = player != null && (player.hasEffect(MobEffects.POISON) || player.hasEffect(MobEffects.WITHER));
        return CombatTactics.computeEffectiveRetreatHealth(
                baseRetreatHp, hard, player != null ? player.getArmorValue() : 0, dot,
                player != null ? player.getMaxHealth() : 20.0f);
    }

    /**
     * Multi-threat melee shield helper: while engaging a melee target (e.g. Cave Spider or Zombie),
     * detects any SECONDARY imminent threat in {@code allThreats} that MUST be blocked with our
     * Shield immediately — either a secondary swelling Creeper within blast range, OR a secondary
     * aiming Skeleton/Parched/Pillager with clear LOS while our weapon is recharging or HP is low!
     */
    public static Vec3 findSecondaryShieldThreat(
            List<TargetSnapshot> allThreats,
            TargetSnapshot primaryTarget,
            float attackCooldown,
            float playerHealth,
            float retreatHealthThreshold
    ) {
        if (allThreats == null || allThreats.isEmpty()) {
            return null;
        }
        int primaryId = primaryTarget != null ? primaryTarget.entityId : Integer.MIN_VALUE;
        Vec3 bestRanged = null;
        double bestRangedDist = Double.POSITIVE_INFINITY;
        for (TargetSnapshot t : allThreats) {
            if (t == null || t.entityId == primaryId || t.aimPoint == null) {
                continue;
            }
            double creeperDist = t.creeperPowered ? 11.5 : 6.5;
            if (t.isSwellingCreeper() && t.distance <= creeperDist && t.creeperSwell >= 0.30f) {
                return t.aimPoint;
            }
            boolean primaryOutOfSwingReach = primaryTarget == null || primaryTarget.distance > 3.5;
            boolean primaryInPointBlankMelee = primaryTarget != null
                    && !primaryTarget.hasTrait(ThreatTrait.RANGED)
                    && !primaryTarget.isSwellingCreeper()
                    && primaryTarget.distance <= 3.5;
            boolean criticalArrowDanger = primaryInPointBlankMelee
                    ? (playerHealth <= Math.min(retreatHealthThreshold, 6.5f))
                    : (playerHealth <= retreatHealthThreshold);
            if (t.aimingRangedAttack
                    && t.hasLineOfSight
                    && !t.hasTrait(ThreatTrait.MAGIC_UNBLOCKABLE)
                    && t.distance <= 22.0
                    && (primaryOutOfSwingReach || attackCooldown < 0.85f || criticalArrowDanger)
                    && t.distance < bestRangedDist) {
                bestRangedDist = t.distance;
                bestRanged = t.aimPoint;
            }
        }
        return bestRanged;
    }

    /**
     * Pure rule: during tactical retreat, NEVER drop a ready Shield to melee-counter a charging
     * Spear mob (4.5m kinetic reach, 14-20+ dmg) or mounted high-burst Camel Husk rider! Keeping
     * the Shield up blocks 100% of the joust and triggers {@code SpearUseGoal}'s 9-11 block flee!
     */
    public static boolean shouldSkipRetreatCounterAttackForShieldBlock(
            boolean shieldReady,
            boolean isSpearCharging,
            boolean isMountedHighBurst
    ) {
        return shieldReady && (isSpearCharging || isMountedHighBurst);
    }

    /**
     * Pure rule: expands self-defense awareness radius to {@code 16.0m} for high-speed mounted
     * hostiles (MC {@code 26.3} Camel Husk at 4x charge speed) and Spear wielders so defense
     * engages well before their 4.5m kinetic strike reach!
     */
    public static double computeHighSpeedDefenseRadius(
            double baseDefenseRadius,
            boolean isMountedRider,
            boolean isSpearWielder
    ) {
        return (isMountedRider || isSpearWielder) ? Math.max(baseDefenseRadius, 16.0) : baseDefenseRadius;
    }

    /**
     * Pure rule: during tactical retreat, raise our Shield facing a non-axe {@code HIGH_BURST_MELEE}
     * or actively charging Spear attacker (e.g. MC 26.3 Spear Husk / Camel Husk joust!) early enough
     * for 180-deg slew turn + Minecraft's 5-tick Shield warmup BEFORE its 4.5m Spear hits!
     */
    public static boolean shouldShieldCloseHighBurstInRetreat(
            TargetSnapshot threat,
            boolean cannotSprint,
            boolean isMountedRider
    ) {
        return shouldShieldCloseHighBurstInRetreat(threat, cannotSprint, isMountedRider, false);
    }

    public static boolean shouldShieldCloseHighBurstInRetreat(
            TargetSnapshot threat,
            boolean cannotSprint,
            boolean isMountedRider,
            boolean isSpearCharging
    ) {
        if (threat == null || threat.hasTrait(ThreatTrait.AXE_SHIELD_BREAKER)) {
            return false;
        }
        if (!threat.hasLineOfSight && threat.distance > 4.8) {
            return false;
        }
        if (isMountedRider && threat.hasTrait(ThreatTrait.HIGH_BURST_MELEE)) {
            double maxMountedDist = isSpearCharging ? 11.5 : 9.5;
            return threat.distance <= maxMountedDist;
        }
        if (isSpearCharging) {
            return threat.distance <= 7.5;
        }
        if (!threat.hasTrait(ThreatTrait.HIGH_BURST_MELEE)) {
            return false;
        }
        return cannotSprint && threat.hasLineOfSight && threat.distance <= 4.5;
    }

    public static Vec3 findImminentShieldTarget(
            List<TargetSnapshot> threats,
            ProjectileThreat.Assessment projThreat
    ) {
        return findImminentShieldTarget(threats, projThreat, null, 6, false, 0);
    }

    public static Vec3 findImminentShieldTarget(
            List<TargetSnapshot> threats,
            ProjectileThreat.Assessment projThreat,
            Map<Integer, LivingEntity> entityById,
            int minBowDrawTicks,
            boolean inWater
    ) {
        return findImminentShieldTarget(threats, projThreat, entityById, minBowDrawTicks, inWater, 0);
    }

    public static Vec3 findImminentShieldTarget(
            List<TargetSnapshot> threats,
            ProjectileThreat.Assessment projThreat,
            Map<Integer, LivingEntity> entityById,
            int minBowDrawTicks,
            boolean inWater,
            int pinTicks
    ) {
        return findImminentShieldTarget(
                threats, projThreat, entityById, minBowDrawTicks, inWater, pinTicks, 0);
    }

    public static Vec3 findImminentShieldTarget(
            List<TargetSnapshot> threats,
            ProjectileThreat.Assessment projThreat,
            Map<Integer, LivingEntity> entityById,
            int minBowDrawTicks,
            boolean inWater,
            int pinTicks,
            int shieldRemainingDurability
    ) {
        return findImminentShieldTarget(
                threats, projThreat, entityById, minBowDrawTicks, inWater, pinTicks, shieldRemainingDurability, 20.0f);
    }

    public static Vec3 findImminentShieldTarget(
            List<TargetSnapshot> threats,
            ProjectileThreat.Assessment projThreat,
            Map<Integer, LivingEntity> entityById,
            int minBowDrawTicks,
            boolean inWater,
            int pinTicks,
            int shieldRemainingDurability,
            float playerHealth
    ) {
        return findImminentShieldTarget(
                threats, projThreat, entityById, minBowDrawTicks, inWater,
                pinTicks, shieldRemainingDurability, playerHealth, false);
    }

    public static Vec3 findImminentShieldTarget(
            List<TargetSnapshot> threats,
            ProjectileThreat.Assessment projThreat,
            Map<Integer, LivingEntity> entityById,
            int minBowDrawTicks,
            boolean inWater,
            int pinTicks,
            int shieldRemainingDurability,
            float playerHealth,
            boolean allowOccludedParabolicSkeleton
    ) {
        double nearestMeleeDist = Double.POSITIVE_INFINITY;
        double nearestHighBurstDist = Double.POSITIVE_INFINITY;
        Vec3 bestAiming = null;
        double bestAimingDist = Double.POSITIVE_INFINITY;
        if (threats != null) {
            TargetSnapshot urgentCreeper = findImminentSwellingCreeper(threats, 12.0);
            if (urgentCreeper != null && urgentCreeper.aimPoint != null
                    && urgentCreeper.distance <= (urgentCreeper.creeperPowered ? 11.5 : 6.0)) {
                return urgentCreeper.aimPoint;
            }
            for (TargetSnapshot t : threats) {
                if (t == null || t.aimPoint == null) {
                    continue;
                }
                // Only let melee mobs with ACTUAL line of sight (or physically touching <= 2.2m) suppress
                // ranged shielding — NEVER let a Zombie occluded behind a stone wall turn off our Shield
                // while a Skeleton shoots 4 consecutive arrows into our face!
                if (!t.hasTrait(ThreatTrait.RANGED) && !t.isSwellingCreeper()
                        && (t.hasLineOfSight || t.distance <= 2.2)) {
                    if (t.distance < nearestMeleeDist) {
                        nearestMeleeDist = t.distance;
                    }
                    if (t.hasTrait(ThreatTrait.HIGH_BURST_MELEE) && t.distance < nearestHighBurstDist) {
                        nearestHighBurstDist = t.distance;
                    }
                }
                boolean parabolicLedgeAim = allowOccludedParabolicSkeleton
                        && t.hasTrait(ThreatTrait.RANGED)
                        && !t.hasTrait(ThreatTrait.MAGIC_UNBLOCKABLE)
                        && t.aimingRangedAttack
                        && t.distance <= 18.0;
                if (t.aimingRangedAttack && (t.hasLineOfSight || parabolicLedgeAim)
                        && !t.hasTrait(ThreatTrait.MAGIC_UNBLOCKABLE)
                        && t.distance <= 22.0 && t.distance < bestAimingDist) {
                    boolean drawReady = true;
                    if (entityById != null) {
                        LivingEntity ent = entityById.get(t.entityId);
                        if (ent != null) {
                            boolean isSkel = ent instanceof net.minecraft.world.entity.monster.skeleton.AbstractSkeleton;
                            boolean contPose = isContinuousPoseRangedMob(ent);
                            int drawTicks = isSkel && ent.isUsingItem() ? ent.getTicksUsingItem() : 0;
                            if (!t.hasLineOfSight) {
                                // Only pre-aim through a 1-block parabolic ledge for an actively drawing Skeleton!
                                drawReady = isSkel && drawTicks >= 11 && shieldRemainingDurability > 25;
                            } else {
                                drawReady = shouldPreAimRetreatShield(
                                        isSkel, contPose, drawTicks, minBowDrawTicks, t.distance, pinTicks,
                                        shieldRemainingDurability, playerHealth);
                            }
                        }
                    } else if (!t.hasLineOfSight) {
                        drawReady = shieldRemainingDurability > 25;
                    }
                    if (drawReady) {
                        bestAimingDist = t.distance;
                        bestAiming = t.aimPoint;
                    }
                }
            }
        }
        if (projThreat != null && projThreat.action == ProjectileThreat.Action.SHIELD && projThreat.projectilePos != null) {
            return nearestMeleeDist > 2.2 ? projThreat.projectilePos : null;
        }
        if (bestAiming != null && !inWater && nearestMeleeDist > 4.0 && nearestHighBurstDist > 6.5) {
            return bestAiming;
        }
        return null;
    }

    /**
     * Detects a suicidal dead-end retreat U-turn where the upcoming path nodes move significantly
     * closer to an active threat (bringing the player within 7.5 blocks of a mob they were already
     * farther away from).
     */
    public static boolean doesRetreatPathWalkIntoThreat(
            List<BetterBlockPos> positions,
            int currentIdx,
            Vec3 playerPos,
            List<TargetSnapshot> threats
    ) {
        if (positions == null || positions.isEmpty() || playerPos == null || threats == null || threats.isEmpty()) {
            return false;
        }
        int start = Math.max(0, currentIdx);
        int end = Math.min(positions.size(), start + 14);
        for (TargetSnapshot t : threats) {
            if (t == null || t.position == null) {
                continue;
            }
            double curDist = playerPos.distanceTo(t.position);
            if (curDist < 0.8) {
                continue;
            }
            for (int i = start + 1; i < end; i++) {
                BetterBlockPos p = positions.get(i);
                double stepDist = Math.sqrt(t.position.distanceToSqr(p.x + 0.5, p.y + 0.5, p.z + 0.5));
                if ((curDist >= 6.0 && stepDist < 7.5 && stepDist < curDist - 2.0)
                        || (curDist < 6.0 && stepDist < Math.min(3.5, curDist - 1.2))) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Pure rule: Spiders (leap range ~4.5-5.0m, 4.2 m/s) and Baby Zombies cannot be outrun in
     * uneven caves — counter-attack them as soon as they enter 5.2m with LOS (or 2.5m occluded)
     * instead of turning our back to dig stone cover while they leap on us!
     */
    public static boolean shouldCounterAttackFastChaserDuringRetreat(
            boolean fastChaser,
            double distance,
            boolean hasLineOfSight
    ) {
        if (!fastChaser) {
            return false;
        }
        return (hasLineOfSight && distance <= 5.2) || distance <= 2.5;
    }

    /**
     * Context-aware fast-chaser counter-attack guard: at critical HP ({@code <= 6.0}) under active
     * ranged crossfire (Skeleton arrows), NEVER chase a Spider 5.0m away via {@code GoalNear} — only
     * swing if it is already inside immediate 3.0m reach while {@code GoalRunAway} breaks Skeleton LOS!
     */
    public static boolean shouldCounterAttackFastChaserDuringRetreat(
            boolean fastChaser,
            double distance,
            boolean hasLineOfSight,
            float playerHealth,
            boolean exposedRangedPresent
    ) {
        if (!fastChaser) {
            return false;
        }
        if ((playerHealth <= 6.0f && exposedRangedPresent) || (exposedRangedPresent && distance > 3.2)) {
            return distance <= 3.0;
        }
        return shouldCounterAttackFastChaserDuringRetreat(true, distance, hasLineOfSight);
    }

    /**
     * Multi-threat cave cover target selector: evaluates all 4 cardinal 4-block wall-cover steps
     * against EVERY active threat (weighting exposed RANGED mobs 3x and swelling Creepers 4x, and
     * heavily penalizing any step that moves closer to ANY threat) so fleeing a Spider to the south
     * never walks straight north into a Skeleton's line of fire!
     */
    public static BlockPos computeTunnelCoverTarget(BetterBlockPos feet, List<TargetSnapshot> threats) {
        if (feet == null || threats == null || threats.isEmpty()) {
            return null;
        }
        int[][] dirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
        double px = feet.x + 0.5;
        double pz = feet.z + 0.5;
        int bestDx = 0;
        int bestDz = 0;
        double bestScore = Double.NEGATIVE_INFINITY;
        boolean anyValidThreat = false;
        for (TargetSnapshot t : threats) {
            if (t != null && t.position != null) {
                anyValidThreat = true;
                break;
            }
        }
        if (!anyValidThreat) {
            return null;
        }
        for (int[] d : dirs) {
            double cx = px + d[0] * 4.0;
            double cz = pz + d[1] * 4.0;
            double score = 0.0;
            for (TargetSnapshot t : threats) {
                if (t == null || t.position == null) {
                    continue;
                }
                double dCur = Math.hypot(t.position.x - px, t.position.z - pz);
                double dCand = Math.hypot(t.position.x - cx, t.position.z - cz);
                double weight = t.isSwellingCreeper()
                        ? 4.0
                        : (t.hasTrait(ThreatTrait.RANGED) ? (t.hasLineOfSight ? 3.0 : 2.0) : 1.5);
                double delta = dCand - dCur;
                double denom = Math.max(2.0, dCur);
                score += (delta < 0.0 ? 2.5 : 1.0) * weight * (delta / denom);
                if (dCand < 3.5) {
                    score -= 50.0 * weight;
                }
            }
            if (score > bestScore) {
                bestScore = score;
                bestDx = d[0];
                bestDz = d[1];
            }
        }
        return new BlockPos(feet.x + bestDx * 4, feet.y, feet.z + bestDz * 4);
    }

    /**
     * Returns true when every active threat is at least {@code minSafeDist} blocks away, has no
     * clear line of sight, and is not a swelling Creeper — indicating the player is safely behind
     * cover and should hold cover/heal rather than running out of a cave dead-end past monsters.
     */
    public static boolean isSafelyBehindCover(List<TargetSnapshot> threats, double minSafeDist) {
        if (threats == null || threats.isEmpty()) {
            return false;
        }
        for (TargetSnapshot t : threats) {
            if (t == null) {
                continue;
            }
            if (t.hasLineOfSight || t.isSwellingCreeper() || t.distance < minSafeDist) {
                return false;
            }
        }
        return true;
    }

    private PathingCommand tickKiteCreeper(
            LocalPlayer player,
            TargetSnapshot primary,
            LivingEntity primaryEntity,
            List<TargetSnapshot> allThreats,
            Map<Integer, LivingEntity> entityById,
            ProjectileThreat.Assessment projThreat,
            boolean canIssueMovementGoal
    ) {
        stopCombatEating();
        // Pick the MOST URGENT swelling Creeper across ALL threats (detonation urgency, not just closest!)
        TargetSnapshot urgentCreeper = findImminentSwellingCreeper(allThreats, 14.0);
        TargetSnapshot creeper = urgentCreeper != null ? urgentCreeper : primary;
        LivingEntity creeperEntity = (creeper != null && entityById != null)
                ? entityById.getOrDefault(creeper.entityId, primaryEntity)
                : primaryEntity;
        if (creeper == null) {
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        // Sprint away at full speed on early swell so the Creeper defuses instead of exploding;
        // on Hard Mode raise shield earlier (0.35f) and wider (6.2m / 11.5m powered) for 64.5-dmg blasts!
        boolean isHard = ctx.world() != null && ctx.world().getDifficulty() == Difficulty.HARD;
        boolean shieldRaised = false;
        boolean usableShield = hasUsableShield(player)
                && !isShieldOnCooldown(player)
                && Baritone.settings().combatUseShield.value;
        double shieldMaxDist = creeper.creeperPowered ? 11.5 : (isHard ? 6.2 : 5.5);
        float shieldMinSwell = isHard ? 0.35f : 0.48f;
        if (creeper.distance <= shieldMaxDist && creeper.creeperSwell >= shieldMinSwell && usableShield) {
            shieldRaised = executor.raiseShieldFacing(baritone, ctx, creeper.aimPoint, true);
            if (shieldRaised) {
                // Hold facing the creeper to block blast damage instead of whipping 180 deg into GoalRunAway
                return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
            }
        } else {
            executor.releaseShield(ctx);
            boolean pathStepsIntoCreeper = creeperEntity != null
                    && SafetyRetreatProcess.activePathStepsCloserTo(baritone, ctx, creeperEntity.position());
            if (!usableShield && creeperEntity instanceof Creeper cEntity
                    && SafetyRetreatProcess.shouldTriggerUnshieldedCreeperBlastShield(
                            false, player.getHealth(), creeper.distance, creeper.creeperSwell, pathStepsIntoCreeper)) {
                if (SafetyRetreatProcess.tryPlaceCreeperBlastShield(baritone, ctx, cEntity)) {
                    return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
                }
            }
            float knockbackMaxSwell = usableShield ? 0.25f : (isHard ? 0.22f : 0.35f);
            if (creeper.creeperSwell < knockbackMaxSwell && creeperEntity != null && creeper.distance <= 3.2) {
                // Very early swell within immediate reach (never a dropped Creeper whose effectiveSwell >= 0.85):
                // knock it back with a sprint hit!
                executor.executeMeleeTick(baritone, ctx, creeperEntity, creeper, 1);
            }
            if (pathStepsIntoCreeper) {
                // Never walk CLOSER to an exploding Creeper while retreating!
                baritone.getInputOverrideHandler().setInputForceState(Input.MOVE_FORWARD, false);
                baritone.getInputOverrideHandler().setInputForceState(Input.SPRINT, false);
                BlockStateInterface bsiCheck = baritone.bsi != null ? baritone.bsi : new BlockStateInterface(ctx);
                if (SafetyRetreatProcess.isSafeBackpedalPos(ctx, bsiCheck)) {
                    baritone.getInputOverrideHandler().setInputForceState(Input.MOVE_BACK, true);
                }
                return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
            }
        }

        if (!canIssueMovementGoal) {
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        // Run away from ALL nearby threats (not just one Creeper!) so kiting away from Creeper #1
        // never flees straight into Creeper #2 or a Skeleton pack!
        BlockPos[] avoidPositions;
        if (allThreats != null && !allThreats.isEmpty()) {
            avoidPositions = new BlockPos[allThreats.size()];
            for (int i = 0; i < allThreats.size(); i++) {
                avoidPositions[i] = BlockPos.containing(allThreats.get(i).position);
            }
        } else {
            avoidPositions = new BlockPos[]{BlockPos.containing(creeper.position)};
        }
        double kiteDist = creeper.creeperPowered ? 14.5 : Math.max(isHard ? 9.5 : 8.5, CombatTactics.CREEPER_KITE_RADIUS);
        if (cachedKiteGoal == null || ++cachedKiteGoalAge >= 6 || cachedKiteGoal.isInGoal(ctx.playerFeet())) {
            cachedKiteGoal = new GoalRunAway(kiteDist, quantizeRetreatAvoidPositions(avoidPositions, ctx.playerFeet()));
            cachedKiteGoalAge = 0;
        }
        usedMovementGoal = true;
        if (!shieldRaised && baritone != null && baritone.getInputOverrideHandler() != null) {
            baritone.getInputOverrideHandler().setInputForceState(Input.SPRINT, true);
        }
        return new PathingCommandContext(
                cachedKiteGoal,
                PathingCommandType.REVALIDATE_GOAL_AND_PATH,
                () -> new NaturalTerrainCalculationContext(baritone, false, Collections.emptySet())
        );
    }

    private PathingCommand tickEngageRanged(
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
        cachedRetreatGoal = null;
        cachedRetreatGoalAge = 0;
        cachedRetreatTunneling = false;
        retreatShieldPinPos = null;
        retreatShieldPinTicks = 0;
        rangedCoverAttemptTicks = 0;
        if (target == null) {
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        // Block incoming counter-fire with shield before drawing bow if arrow is imminent
        if (projThreat != null && projThreat.action == ProjectileThreat.Action.SHIELD
                && Baritone.settings().combatUseShield.value
                && hasUsableShield(player) && !isShieldOnCooldown(player)) {
            if (executor.raiseShieldFacing(baritone, ctx, projThreat.projectilePos, true)) {
                return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
            }
        }
        if (projThreat != null && projThreat.action == ProjectileThreat.Action.SIDESTEP) {
            applySidestepStrafe(player, projThreat);
        }

        // Verify solid-collider projectile clearance (VISUAL clip sees through glass/iron bars/fences!)
        boolean clearShot = hasProjectileClearance(player, target.aimPoint);
        if (!clearShot) {
            executor.releaseRanged(ctx);
            if (targetEntity != null) {
                return tickEngageMelee(player, target, targetEntity, nearbyHostiles, projThreat, reach, mode, canIssueMovementGoal, false);
            }
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        Vec3 smoothedVel = velocityPredictor.getVelocity(target.entityId);
        executor.executeRangedTick(baritone, ctx, target, smoothedVel);
        // Stay steady (REQUEST_PAUSE) while aiming/firing — never disrupts underlying worker's path!
        return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
    }

    private boolean hasProjectileClearance(LocalPlayer player, Vec3 targetPoint) {
        if (ctx == null || ctx.world() == null || player == null || targetPoint == null) {
            return false;
        }
        HitResult hit = ctx.world().clip(new ClipContext(
                ctx.playerHead(),
                targetPoint,
                ClipContext.Block.COLLIDER,
                ClipContext.Fluid.NONE,
                player
        ));
        return hit.getType() == HitResult.Type.MISS;
    }

    private PathingCommand tickEngageMelee(
            LocalPlayer player,
            TargetSnapshot target,
            LivingEntity targetEntity,
            int nearbyHostiles,
            ProjectileThreat.Assessment projThreat,
            double reach,
            CombatMode mode,
            boolean canIssueMovementGoal,
            boolean preserveRetreatState
    ) {
        stopCombatEating();
        if (!preserveRetreatState) {
            retreating = false;
            cachedRetreatGoal = null;
            cachedRetreatGoalAge = 0;
            cachedRetreatTunneling = false;
        }
        if (target == null || targetEntity == null) {
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        // Never drown while fighting a Drowned/mob in water!
        if (player.isUnderWater() && player.getAirSupply() < player.getMaxAirSupply() * 0.65
                && baritone != null && baritone.getInputOverrideHandler() != null) {
            baritone.getInputOverrideHandler().setInputForceState(Input.JUMP, true);
        }

        // Sidestep unblockable Witch splash potions / Wither skulls instead of trying to shield them!
        if (projThreat != null && projThreat.action == ProjectileThreat.Action.SIDESTEP) {
            applySidestepStrafe(player, projThreat);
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

        boolean shieldInOffhand = WeaponSelector.isShield(player.getOffhandItem());
        boolean shieldOnCooldown = isShieldOnCooldown(player);
        boolean shieldReady = hasUsableShield(player) && !shieldOnCooldown;
        float cooldown = player.getAttackStrengthScale(0.5f);
        float effRetreatHp = computeEffectiveRetreatHealth(player);
        ProjectileThreat.Assessment blockableProj =
                (projThreat != null && projThreat.action == ProjectileThreat.Action.SHIELD) ? projThreat : null;
        Vec3 secondaryShieldAim = (shieldReady && Baritone.settings().combatUseShield.value && !maceSmashWindow)
                ? findSecondaryShieldThreat(cachedThreats, target, cooldown, player.getHealth(), effRetreatHp)
                : null;
        boolean targetSpearCharging = targetEntity != null
                && WeaponSelector.isSpear(targetEntity.getMainHandItem())
                && targetEntity.isUsingItem();
        boolean wantShield = secondaryShieldAim != null
                || (!maceSmashWindow && CombatExecutor.shouldRaiseShield(
                Baritone.settings().combatUseShield.value,
                shieldReady,
                shieldOnCooldown,
                blockableProj,
                target,
                cooldown,
                player.getHealth(),
                effRetreatHp,
                shieldInOffhand,
                targetSpearCharging
        ));

        BlockStateInterface bsiCheck = baritone.bsi != null ? baritone.bsi : new BlockStateInterface(ctx);
        double hitboxDist = CombatExecutor.distanceToHitbox(ctx.playerHead(), targetEntity);
        if (wantShield) {
            Vec3 face = blockableProj != null
                    ? blockableProj.projectilePos
                    : (secondaryShieldAim != null ? secondaryShieldAim : target.aimPoint);
            boolean raised = executor.raiseShieldFacing(baritone, ctx, face,
                    blockableProj != null || secondaryShieldAim != null || targetSpearCharging || target.isSwellingCreeper() || target.distance <= 4.5);
            if (raised && (blockableProj != null || secondaryShieldAim != null || targetSpearCharging || target.isSwellingCreeper() || target.distance <= 3.8
                    || (target.aimingRangedAttack && target.hasLineOfSight && target.distance <= 16.0))) {
                if (hitboxDist < 2.0 && SafetyRetreatProcess.isSafeBackpedalPos(ctx, bsiCheck)
                        && baritone != null && baritone.getInputOverrideHandler() != null) {
                    baritone.getInputOverrideHandler().setInputForceState(Input.MOVE_BACK, true);
                }
                return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
            }
        } else {
            if (executor.isShielding() || player.isBlocking()) {
                executor.releaseShield(ctx);
            }
            executor.executeMeleeTick(baritone, ctx, targetEntity, target, nearbyHostiles);
        }

        // If target hitbox is comfortably inside actual melee swing reach with LOS (or point-blank <= 2.2m
        // on a staircase): use REQUEST_PAUSE so we don't try to MovementAscend through a Zombie in our face!
        if (hitboxDist <= Math.max(1.5, reach - 0.25) && (target.hasLineOfSight || hitboxDist <= 2.2)) {
            if (hitboxDist < 1.8 && !target.isSwellingCreeper()
                    && SafetyRetreatProcess.isSafeBackpedalPos(ctx, bsiCheck)
                    && baritone != null && baritone.getInputOverrideHandler() != null) {
                baritone.getInputOverrideHandler().setInputForceState(Input.MOVE_BACK, true);
            }
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        // During defensive retreat counter-attacks (preserveRetreatState=true at low HP), NEVER march
        // uphill out of cover toward a melee mob beyond swing reach while a ranged Skeleton is shooting us!
        if (preserveRetreatState && player.getHealth() <= effRetreatHp) {
            boolean exposedRangedPresent = false;
            for (TargetSnapshot t : cachedThreats) {
                if (t != null && t.entityId != target.entityId && t.hasTrait(ThreatTrait.RANGED)
                        && t.hasLineOfSight && t.distance <= 18.0) {
                    exposedRangedPresent = true;
                    break;
                }
            }
            if (exposedRangedPresent && (target.position.y > player.getY() + 1.0 || hitboxDist > reach + 0.35)) {
                return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
            }
        }

        if (!canIssueMovementGoal) {
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        // In DEFEND / GUARD mode, NEVER jump off a safe staircase or ledge >= 2 blocks down into a dark
        // cave/pit just to chase a mob below us! If a RANGED mob below has LOS and is shooting up at us,
        // pull back into cover via tactical retreat instead of freezing at the ledge edge eating arrows!
        if (mode != CombatMode.HUNT && target.position.y < player.getY() - 1.5) {
            if (target.hasTrait(ThreatTrait.RANGED) && (target.hasLineOfSight || retreating) && !preserveRetreatState) {
                return tickTacticalRetreat(player, cachedThreats, projThreat, target, targetEntity, reach, mode, canIssueMovementGoal);
            }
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
        if (cachedMeleeGoal == null || cachedMeleeDest == null
                || cachedMeleeDest.distSqr(dest) >= 4
                || ++cachedMeleeGoalAge >= 8) {
            cachedMeleeDest = dest;
            cachedMeleeGoal = new GoalNear(dest, 1);
            cachedMeleeGoalAge = 0;
        }
        usedMovementGoal = true;
        // Use NaturalTerrainCalculationContext (allowTunneling=false) so melee pursuit inherits
        // lava-rim (+35), lava-wall (+120), and cliff-rim (+55) safety penalties!
        return new PathingCommandContext(
                cachedMeleeGoal,
                PathingCommandType.REVALIDATE_GOAL_AND_PATH,
                () -> new NaturalTerrainCalculationContext(baritone, false, Collections.emptySet())
        );
    }

    /**
     * Perpendicular dodge reflex for unblockable projectiles (Witch splash potions, Wither skulls).
     */
    private void applySidestepStrafe(LocalPlayer player, ProjectileThreat.Assessment projThreat) {
        if (baritone == null || baritone.getInputOverrideHandler() == null || player == null || projThreat == null) {
            return;
        }
        Vec3 dir = projThreat.projectilePos != null
                ? projThreat.projectilePos.subtract(player.position())
                : Vec3.ZERO;
        double yawRad = Math.toRadians(player.getYRot());
        double rightX = -Math.cos(yawRad);
        double rightZ = -Math.sin(yawRad);
        double sideDot = dir.x * rightX + dir.z * rightZ;
        // Dodge away from the side the projectile approaches from
        Input strafe = sideDot >= 0.0 ? Input.MOVE_LEFT : Input.MOVE_RIGHT;
        baritone.getInputOverrideHandler().setInputForceState(strafe, true);
        baritone.getInputOverrideHandler().setInputForceState(Input.SPRINT, true);
    }

    /**
     * Returns true when pursuing {@code target} in melee would step onto or across a >= 5-block
     * cavern/ravine drop (checking player feet, midpoint, and target position).
     */
    private boolean isMeleePursuitOverLethalCliff(LocalPlayer player, TargetSnapshot target) {
        if (ctx == null || player == null || target == null || target.position == null) {
            return false;
        }
        BlockPos feet = ctx.playerFeet();
        BlockPos targetPos = BlockPos.containing(target.position);
        BlockPos mid = new BlockPos(
                (feet.getX() + targetPos.getX()) >> 1,
                Math.min(feet.getY(), targetPos.getY()),
                (feet.getZ() + targetPos.getZ()) >> 1
        );
        return MovementHelper.hasDeepDropNeighbor(ctx, feet, 5)
                || MovementHelper.hasDeepDropNeighbor(ctx, mid, 5)
                || MovementHelper.hasDeepDropNeighbor(ctx, targetPos, 5);
    }

    private PathingCommand tickCollectLoot(ItemEntity loot, boolean canIssueMovementGoal) {
        stopCombatEating();
        executor.releaseAllUseKeys(ctx);
        if (loot == null || !loot.isAlive() || !canIssueMovementGoal) {
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        usedMovementGoal = true;
        return new PathingCommandContext(
                new GoalBlock(loot.blockPosition()),
                PathingCommandType.REVALIDATE_GOAL_AND_PATH,
                () -> new NaturalTerrainCalculationContext(baritone, false, Collections.emptySet())
        );
    }

    // -------------------------------------------------------------------------
    // Scanning, retaliation & engagement lifecycle helpers
    // -------------------------------------------------------------------------

    private void ensureThreatScanCurrent(CombatMode mode, long now, LocalPlayer player, double reach) {
        if (cachedScanTick == now && cachedScanMode == mode) {
            return;
        }
        cachedScanTick = now;
        cachedScanMode = mode;
        cachedThreats.clear();
        cachedEntityById.clear();
        cachedProjThreat = findUrgentProjectile(player, reach);
        collectCandidates(mode, now, cachedThreats, cachedEntityById);
    }

    private boolean hasImmediateDefenseWork(long now) {
        LocalPlayer player = ctx.player();
        double reach = ctx.playerController().getEntityReachDistance();
        CombatMode mode = getMode();
        ensureThreatScanCurrent(mode, now, player, reach);
        return cachedProjThreat != null || !cachedThreats.isEmpty();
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
                : (isGuard ? guardRadius : Math.max(Math.max(Baritone.settings().combatSelfDefenseRadius.value, CombatTactics.RETALIATION_ENGAGE_RADIUS), 30.0));
        double maxRadiusSq = maxRadius * maxRadius;
        BlockPos anchor = isGuard ? guardAnchor : engagementAnchor;
        double defenseRadius = isGuard ? guardRadius : Baritone.settings().combatSelfDefenseRadius.value;
        double leashRadius = isGuard ? guardRadius : Baritone.settings().combatLeashRadius.value;

        boolean shelteredInFoxhole = !isHunt
                && baritone.getDiamondLoopProcess() != null
                && baritone.getDiamondLoopProcess().isShelteredInNightFoxhole();
        Vec3 eyeForFoxhole = ctx.playerHead();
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
            if (shelteredInFoxhole) {
                boolean losNow = HumanVision.hasLineOfSight(
                        ctx.world(), player, eyeForFoxhole, living.getBoundingBox().getCenter(), null);
                if (SafetyRetreatProcess.shouldIgnoreThreatWhileShelteredInFoxhole(true, losNow, Math.sqrt(distSq))) {
                    continue;
                }
            }

            boolean recentAttacker = ThreatAssessor.isInRetaliationWindow(retaliationUntil, living.getId(), now);

            // Skip blacklisted targets unless they just damaged us, we are actively retreating from threats
            // (must still keep fleeing/shielding them!), or it's an actively swelling Creeper!
            long blUntil = blacklistedUntil.get(living.getId());
            boolean swellingCreeperBypass = living instanceof Creeper c && (c.getSwellDir() > 0 || c.isIgnited());
            if (blUntil >= now && !recentAttacker && !retreating && !swellingCreeperBypass) {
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

            // MC 26.3 Drop-Creeper fuse desync guard: falling adds (int)(fallDist * 1.5) to server swell
            // WITHOUT syncing swell to clients! Track each Creeper's recent peak Y so a cave-ledge drop
            // Creeper is immediately treated as effectiveSwell >= 0.85 (instant shield / blast-block, never melee!).
            if (living instanceof Creeper creeper) {
                int cid = creeper.getId();
                double cy = creeper.getY();
                double peak = creeperPeakY.get(cid);
                if (peak == Double.NEGATIVE_INFINITY || cy > peak) {
                    creeperPeakY.put(cid, cy);
                    peak = cy;
                }
                boolean droppedOntoUs = (peak - cy >= 2.5 && distSq <= 7.0 * 7.0)
                        || (creeper.getDeltaMovement().y < -0.25 && cy > playerPos.y + 1.2 && distSq <= 8.0 * 8.0);
                if (droppedOntoUs) {
                    creeperDropUntil.put(cid, now + 35L);
                }
                if (creeperDropUntil.get(cid) >= now && distSq <= 7.0 * 7.0) {
                    snap = new TargetSnapshot(
                            snap.entityId, snap.position, snap.aimPoint, snap.velocity,
                            snap.distance, snap.bbHeight, snap.health, snap.maxHealth,
                            snap.hasLineOfSight, Math.max(snap.creeperSwell, 0.85f), true,
                            snap.creeperPowered, snap.activelyTargetingPlayer,
                            snap.recentlyDamagedPlayer, snap.aimingRangedAttack, snap.traits
                    );
                }
            }

            BlockPos effectiveAnchor = (!isGuard && retreating) ? null : anchor;
            boolean isRanged = snap.hasTrait(ThreatTrait.RANGED);
            if (isRanged && ((snap.hasLineOfSight && snap.distance <= 28.0) || snap.recentlyDamagedPlayer)) {
                rangedThreatMemoryUntil.put(living.getId(), now + RANGED_THREAT_MEMORY_TICKS);
            }
            boolean inRangedMemory = rangedThreatMemoryUntil.get(living.getId()) >= now;
            double horizontalDist = Math.hypot(snap.position.x - playerPos.x, snap.position.z - playerPos.z);
            boolean activeRangedThreat = isActiveRangedDefenseThreat(
                    isRanged,
                    snap.hasLineOfSight,
                    snap.aimingRangedAttack,
                    snap.activelyTargetingPlayer,
                    snap.recentlyDamagedPlayer,
                    retreating,
                    inRangedMemory,
                    snap.distance,
                    horizontalDist
            );
            double effectiveDefenseRadius = activeRangedThreat
                    ? Math.max(defenseRadius, 30.0)
                    : ((snap.hasTrait(ThreatTrait.UNKILLABLE_AVOID) || snap.hasTrait(ThreatTrait.AERIAL))
                            ? Math.max(defenseRadius, 22.0)
                            : computeHighSpeedDefenseRadius(
                                    defenseRadius,
                                    living.isPassenger(),
                                    WeaponSelector.isSpear(living.getMainHandItem())));
            boolean defensiveRetreatState = retreating || player.getHealth() <= computeEffectiveRetreatHealth(player);
            if (!isHunt && !CombatTactics.isTargetWithinDefenseBounds(
                    effectiveAnchor, playerPos, snap, effectiveDefenseRadius, leashRadius, isGuard, defensiveRetreatState)) {
                continue;
            }
            // In DEFEND mode, never leap off a safe staircase/ledge down into a pit/cave after a melee mob
            // stuck >= 2 blocks below us that hasn't even hit us — but NEVER drop an actively chased retreat
            // threat or a wall-climbing Spider that scales 2-block ledges in 0.5s!
            if (shouldIgnoreLowerElevationMeleeThreat(
                    isHunt, isGuard, recentAttacker, retreating,
                    snap.traits.contains(ThreatTrait.RANGED),
                    living instanceof Spider,
                    living.getY(), playerPos.y, distSq)) {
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
        List<ProjectileThreat.ProjectileSnapshot> snaps = new ArrayList<>();
        for (Entity e : ctx.entities()) {
            if (e.distanceToSqr(player) > 32.0 * 32.0) {
                continue;
            }
            ProjectileThreat.fromEntity(e, player).ifPresent(snaps::add);
        }
        Vec3 torso = player.position().add(0.0, player.getBbHeight() * 0.55, 0.0);
        return ProjectileThreat.findMostUrgent(snaps, torso, reach, canDeflect, canShield).orElse(null);
    }

    /**
     * Pure rule: environmental damage (suffocation inside gravel/sand, lava, drowning, fall damage,
     * starvation, fire) MUST NEVER fall through to step-3 nearest-mob blame, or CombatProcess will
     * falsely blame a mob behind solid rock and preempt suffocation/lava escape with COMBAT_EAT!
     */
    public static boolean shouldSkipFallbackRetaliation(
            boolean inWall,
            boolean inLava,
            boolean hasNonEntityDamageSource
    ) {
        return inWall || inLava || hasNonEntityDamageSource;
    }

    private void recordDamageRetaliation(LocalPlayer player, long now) {
        // 1. MC 26.3 clients populate lastDamageSource via ClientboundDamageEventPacket (even for neutral mobs & ranged snipers!)
        DamageSource lastSource = player.getLastDamageSource();
        boolean nonEntitySource = false;
        if (lastSource != null) {
            Entity attackerEntity = lastSource.getEntity();
            if (attackerEntity instanceof LivingEntity living && living.isAlive() && living.getId() != player.getId()) {
                retaliationUntil.put(living.getId(), now + RETALIATION_MEMORY_TICKS);
                rangedThreatMemoryUntil.put(living.getId(), now + RANGED_THREAT_MEMORY_TICKS);
                blacklistedUntil.remove(living.getId());
                lastEntityHitTick = now;
                lastEntityHitPos = player.blockPosition();
                if (lastSource.getDirectEntity() instanceof net.minecraft.world.entity.projectile.Projectile
                        || ThreatAssessor.classifyTraits(living).contains(ThreatTrait.RANGED)) {
                    lastRangedHitTick = now;
                    lastRangedHitPos = player.blockPosition();
                }
                return;
            }
            if (attackerEntity == null) {
                nonEntitySource = true;
            }
        }
        // Never blame an innocent mob behind a wall when taking environmental suffocation/lava/fall/drown damage!
        if (shouldSkipFallbackRetaliation(player.isInWall(), player.isInLava(), nonEntitySource)) {
            return;
        }
        // 2. Fallback to getLastHurtByMob() (server-side / headless test hooks)
        LivingEntity attacker = player.getLastHurtByMob();
        if (attacker != null && attacker.isAlive() && attacker.getId() != player.getId()) {
            retaliationUntil.put(attacker.getId(), now + RETALIATION_MEMORY_TICKS);
            blacklistedUntil.remove(attacker.getId());
            lastEntityHitTick = now;
            lastEntityHitPos = player.blockPosition();
            if (ThreatAssessor.classifyTraits(attacker).contains(ThreatTrait.RANGED)) {
                rangedThreatMemoryUntil.put(attacker.getId(), now + RANGED_THREAT_MEMORY_TICKS);
                lastRangedHitTick = now;
                lastRangedHitPos = player.blockPosition();
            }
            return;
        }
        // 3. Fallback: attribute ONLY to genuinely hostile mobs with line of sight (or <= 4.5m) —
        //    NEVER blame neutral/passive mobs (Iron Golem, Wolf, Enderman, Cow) when lastDamageSource is stale!
        Entity nearest = null;
        double bestSq = 20.0 * 20.0;
        Vec3 eye = player.getEyePosition();
        for (Entity e : ctx.entities()) {
            if (e instanceof LivingEntity living && living.isAlive() && living.getId() != player.getId()) {
                double dSq = living.distanceToSqr(player);
                boolean eligible = ThreatAssessor.isHostilePvEThreat(living, player, false);
                if (eligible && dSq < bestSq) {
                    boolean closeOrVisible = dSq <= 4.5 * 4.5
                            || (ctx.world() != null && HumanVision.hasLineOfSight(ctx.world(), player, eye,
                                    living.position().add(0.0, living.getBbHeight() * 0.65, 0.0), null));
                    if (closeOrVisible) {
                        bestSq = dSq;
                        nearest = living;
                    }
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

    public static boolean shouldSkipDefendLootCollection(CombatMode mode, float playerHealth) {
        return mode == CombatMode.DEFEND && playerHealth <= 13.0f;
    }

    private ItemEntity findNearbyLoot(CombatMode mode, LocalPlayer player, long now) {
        if (!Baritone.settings().combatCollectLoot.value || recentKillLocations.isEmpty() || ctx == null) {
            return null;
        }
        if (shouldSkipDefendLootCollection(mode, player.getHealth())) {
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
            if (item.isInLava() || item.isOnFire() || item.isUnderWater()) {
                continue;
            }
            BlockPos itemPos = item.blockPosition();
            if (ctx.world() != null) {
                BlockState atItem = ctx.world().getBlockState(itemPos);
                if (MovementHelper.isLava(atItem) || NaturalTerrainCalculationContext.isContactHazardBlock(atItem.getBlock())
                        || MovementHelper.hasDeepDropNeighbor(ctx, itemPos, 4)) {
                    continue;
                }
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
        cachedRetreatGoal = null;
        cachedRetreatGoalAge = 0;
        cachedRetreatTunneling = false;
        retreatShieldPinPos = null;
        retreatShieldPinTicks = 0;
        rangedCoverAttemptTicks = 0;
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
        // Safely close any open workstation/container screen, stop preempted eating, & cancel block breaking before fighting
        if (ctx != null && player != null) {
            WorkstationSession.safeCloseMenu(ctx, ctx.playerController());
            if (ctx.playerController() != null) {
                if (player.isUsingItem() && !WeaponSelector.isShield(player.getUseItem())) {
                    ctx.playerController().releaseUsingItem(player);
                }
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
        releaseRangedDodge();
        if (baritone != null && baritone.getInputOverrideHandler() != null) {
            baritone.getInputOverrideHandler().clearAllKeys();
        }
        if (savedHotbarSlot >= 0 && savedHotbarSlot < 9 && ctx != null && ctx.player() != null) {
            ctx.player().getInventory().setSelectedSlot(savedHotbarSlot);
        }
        engaged = false;
        engagementAnchor = null;
        retreatShieldPinPos = null;
        retreatShieldPinTicks = 0;
        lastEntityHitTick = Long.MIN_VALUE;
        lastEntityHitPos = null;
        lastRangedHitTick = Long.MIN_VALUE;
        lastRangedHitPos = null;
        rangedCoverAttemptTicks = 0;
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
        retreatShieldPinPos = null;
        retreatShieldPinTicks = 0;
        lastEntityHitTick = Long.MIN_VALUE;
        lastEntityHitPos = null;
        lastRangedHitTick = Long.MIN_VALUE;
        lastRangedHitPos = null;
        rangedCoverAttemptTicks = 0;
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
        rangedThreatMemoryUntil.clear();
        blacklistedUntil.clear();
        creeperPeakY.clear();
        creeperDropUntil.clear();
        recentKillLocations.clear();
        cachedKiteGoal = null;
        cachedKiteGoalAge = 0;
        cachedMeleeGoal = null;
        cachedMeleeDest = null;
        cachedMeleeGoalAge = 0;
        humanVision.clear();
        velocityPredictor.clear();
        cachedScanTick = Long.MIN_VALUE;
        cachedThreats.clear();
        cachedEntityById.clear();
        cachedProjThreat = null;
        eatSwapCooldown = 0;
        combatEatCooldownUntilTick = 0L;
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

    private static int remainingShieldDurability(LocalPlayer player) {
        if (player == null) {
            return Integer.MAX_VALUE;
        }
        ItemStack off = player.getOffhandItem();
        if (WeaponSelector.isShield(off) && off.isDamageableItem()) {
            return Math.max(1, off.getMaxDamage() - off.getDamageValue());
        }
        ItemStack main = player.getMainHandItem();
        if (WeaponSelector.isShield(main) && main.isDamageableItem()) {
            return Math.max(1, main.getMaxDamage() - main.getDamageValue());
        }
        return Integer.MAX_VALUE;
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
        if (WeaponSelector.isShield(off) && player.getCooldowns().isOnCooldown(off)) {
            return true;
        }
        ItemStack main = player.getMainHandItem();
        if (WeaponSelector.isShield(main) && player.getCooldowns().isOnCooldown(main)) {
            return true;
        }
        // Also catches disabled shields currently sitting on a hotbar slot (0..8)
        return player.getCooldowns().isOnCooldown(new ItemStack(Items.SHIELD));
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
        rangedThreatMemoryUntil.int2LongEntrySet().removeIf(e -> e.getLongValue() < now);
        blacklistedUntil.int2LongEntrySet().removeIf(e -> e.getLongValue() < now);
        creeperDropUntil.int2LongEntrySet().removeIf(e -> e.getLongValue() < now);
        if (creeperPeakY.size() > 64) {
            creeperPeakY.clear();
        }
        recentKillLocations.entrySet().removeIf(e -> e.getValue() < now);
        humanVision.pruneStale(now, 140L);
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
