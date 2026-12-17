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

package baritone.process.human;

import baritone.Baritone;
import baritone.api.event.events.TickEvent;
import baritone.api.event.events.WorldEvent;
import baritone.api.event.listener.AbstractGameEventListener;
import baritone.api.pathing.calc.IPath;
import baritone.api.pathing.goals.GoalRunAway;
import baritone.api.process.PathingCommand;
import baritone.api.process.PathingCommandType;
import baritone.api.utils.BetterBlockPos;
import baritone.api.utils.IPlayerContext;
import baritone.api.utils.Rotation;
import baritone.api.utils.RotationUtils;
import baritone.api.utils.input.Input;
import baritone.behavior.LookBehavior;
import baritone.behavior.human.HumanVision;
import baritone.pathing.movement.CalculationContext;
import baritone.pathing.movement.MovementHelper;
import baritone.process.DiamondLoopProcess;
import baritone.process.CombatProcess;
import baritone.process.combat.BallisticsSolver;
import baritone.process.combat.CombatExecutor;
import baritone.process.combat.CombatTactics;
import baritone.process.combat.ProjectileThreat;
import baritone.process.combat.ThreatAssessor;
import baritone.process.combat.WeaponSelector;
import baritone.process.craft.WorkstationSession;
import baritone.process.explorer.NaturalTerrainCalculationContext;
import baritone.utils.BaritoneProcessHelper;
import baritone.utils.BlockStateInterface;
import baritone.utils.PathingCommandContext;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.Difficulty;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.Enderman;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.monster.creaking.Creaking;
import net.minecraft.world.entity.monster.cubemob.MagmaCube;
import net.minecraft.world.entity.monster.cubemob.Slime;
import net.minecraft.world.entity.monster.piglin.Piglin;
import net.minecraft.world.entity.monster.spider.CaveSpider;
import net.minecraft.world.entity.monster.spider.Spider;
import net.minecraft.world.entity.monster.warden.Warden;
import net.minecraft.world.entity.monster.zombie.ZombifiedPiglin;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.BaseFireBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CampfireBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Temporary {@code #human} survival reflex process (priority {@code -0.1}, {@code isTemporary = true})
 * that retreats cleanly from dangerous hostile mobs when threatened or low on health, and cancels
 * its own temporary path segment before yielding back to lower-priority worker processes.
 */
public final class SafetyRetreatProcess extends BaritoneProcessHelper implements AbstractGameEventListener {

    public static final double PRIORITY = -0.1;
    private static final double IMMEDIATE_AWARENESS_DIST = 4.5;
    private static final double SAFE_RECOVERY_DIST = 14.0;
    private static final double RETREAT_GOAL_DIST = 24.0;
    private static final double CREEPER_URGENT_RETREAT_DIST = 9.5;
    private static final long THREAT_MEMORY_TICKS = 160L;
    private static final int GOAL_REFRESH_MIN_TICKS = 16;

    public static final class ThreatSample {
        public final BlockPos pos;
        public final double distSq;
        public final double weight;

        public ThreatSample(BlockPos pos, double distSq, double weight) {
            this.pos = pos;
            this.distSq = distSq;
            this.weight = weight;
        }
    }

    private final HumanVision vision = new HumanVision();
    private final Long2LongOpenHashMap rememberedThreats = new Long2LongOpenHashMap();
    private boolean retreating;
    private int retreatTicks;
    private boolean needsSegmentCleanup;
    private boolean holdingShieldKey;
    private BlockPos shieldPinnedPos;
    private int shieldPinnedTicks;
    private boolean forcingBackpedal;
    private boolean forcingRangedDodge;
    private int dodgeSideSign = 1;
    private long dodgeSideFlipTick = Long.MIN_VALUE;
    private boolean diggingSuffocation;
    private boolean escapingLava;
    private boolean escapingDrowning;
    private boolean escapingHazardBlock;
    private long lastLavaEscapeTick = Long.MIN_VALUE;
    private long calcFailedCooldownUntilTick;

    public boolean isHoldingUseInput() {
        return holdingShieldKey;
    }

    public long getLastLavaEscapeTick() {
        return lastLavaEscapeTick;
    }
    private long cachedThreatTick = Long.MIN_VALUE;
    private List<ThreatSample> cachedThreats = List.of();
    private GoalRunAway cachedRetreatGoal;
    private int cachedRetreatGoalAge;

    public SafetyRetreatProcess(Baritone baritone) {
        super(baritone);
        rememberedThreats.defaultReturnValue(Long.MIN_VALUE);
        if (baritone != null) {
            baritone.getGameEventHandler().registerEventListener(this);
        }
    }

    /**
     * Pure threat evaluator: returns {@code Optional.of(threatPositions)} when the player should
     * retreat (either low health with nearby hostiles, or acute close-range danger such as an
     * approaching Creeper or pack of hostiles).
     */
    public static Optional<BlockPos[]> evaluateRetreatThreats(
            List<ThreatSample> threats,
            float health,
            float maxHealth,
            float retreatHealthThreshold,
            boolean currentlyRetreating
    ) {
        if (threats == null || threats.isEmpty()) {
            return Optional.empty();
        }
        double totalScore = 0.0;
        double minDistSq = Double.POSITIVE_INFINITY;
        for (ThreatSample t : threats) {
            double dist = Math.max(1.0, Math.sqrt(t.distSq));
            totalScore += t.weight / dist;
            if (t.distSq < minDistSq) {
                minDistSq = t.distSq;
            }
        }
        boolean lowHealth = health <= retreatHealthThreshold;
        double enterScore = lowHealth ? 0.12 : 0.45;
        double exitScore = lowHealth ? 0.06 : 0.15;
        boolean trigger = currentlyRetreating
                ? (totalScore >= exitScore || (lowHealth && minDistSq < SAFE_RECOVERY_DIST * SAFE_RECOVERY_DIST))
                : (totalScore >= enterScore || (lowHealth && minDistSq < 10.0 * 10.0));
        if (!trigger) {
            return Optional.empty();
        }
        BlockPos[] avoid = new BlockPos[threats.size()];
        for (int i = 0; i < threats.size(); i++) {
            avoid[i] = threats.get(i).pos;
        }
        return Optional.of(avoid);
    }

    /**
     * Pure coordination rule between {@link SafetyRetreatProcess} ({@code -0.1}) and
     * {@link baritone.process.CombatProcess} ({@code -0.15}): when active PvE self-defense is
     * enabled and the player is healthy with no unkillable threat or unshielded point-blank
     * exploding Creeper, yield to {@code CombatProcess} so the two reflexes never fight each other.
     */
    public static boolean shouldYieldToCombatDefense(
            boolean combatDefenseActive,
            float health,
            float retreatHealthThreshold,
            boolean hasUnkillableThreat,
            boolean hasUnshieldedCloseCreeper
    ) {
        if (!combatDefenseActive) {
            return false;
        }
        if (health <= retreatHealthThreshold) {
            return false;
        }
        return !hasUnkillableThreat && !hasUnshieldedCloseCreeper;
    }

    @Override
    public double priority() {
        return PRIORITY;
    }

    @Override
    public boolean isTemporary() {
        return true;
    }

    @Override
    public boolean isActive() {
        if (needsSegmentCleanup) {
            return true;
        }
        if (!Baritone.settings().humanMode.value || !Baritone.settings().humanAutoRetreat.value) {
            if (retreating) {
                retreating = false;
                needsSegmentCleanup = true;
                return true;
            }
            return false;
        }
        if (ctx.player() == null || ctx.world() == null || ctx.player().isDeadOrDying()) {
            releaseRetreatShield();
            releaseSuffocationDig();
            releaseLavaEscape();
            releaseDrowningEscape();
            releaseHazardBlockEscape();
            return false;
        }
        // Top-priority universal environmental survival reflexes (PRIORITY -0.1): ALWAYS preempt
        // CombatProcess (-0.15), AutoEat, AutoTorch, and every worker when suffocating in gravel/sand,
        // submerged in lava, drowning underwater (aquifer/Drowned), freezing in powder snow,
        // trapped in cobwebs, or standing inside fire/lit campfire!
        BlockStateInterface bsi = baritone.bsi != null ? baritone.bsi : new BlockStateInterface(ctx);
        boolean inWallNow = ctx.player().isInWall();
        boolean inLavaNow = ctx.player().isInLava();
        int airNow = ctx.player().getAirSupply();
        int maxAir = Math.max(1, ctx.player().getMaxAirSupply());
        boolean drowningNow = ctx.player().isUnderWater()
                && (escapingDrowning ? airNow < Math.min(maxAir - 20, 260) : airNow <= 160);
        boolean inPowderSnowNow = ctx.player().isInPowderSnow || ctx.player().getTicksFrozen() > 40;
        BlockPos cobwebOrFirePos = findImmediateHazardBlock(ctx, bsi, inPowderSnowNow);
        if (shouldPreemptForEnvironmentalEmergency(
                inWallNow, inLavaNow, drowningNow, inPowderSnowNow, cobwebOrFirePos != null)) {
            if (inLavaNow || drowningNow || cobwebOrFirePos != null) {
                return true;
            }
            if (inWallNow && findSuffocatingBlock(
                    ctx.player().getEyePosition(),
                    BlockPos.containing(ctx.player().getEyePosition()),
                    ctx.playerFeet(),
                    bsi) != null) {
                return true;
            }
        }
        if (!inWallNow && diggingSuffocation) {
            releaseSuffocationDig();
        }
        if (!inLavaNow && escapingLava) {
            releaseLavaEscape();
        }
        if (!drowningNow && escapingDrowning) {
            releaseDrowningEscape();
        }
        if (cobwebOrFirePos == null && escapingHazardBlock) {
            releaseHazardBlockEscape();
        }
        if (ctx.world().getGameTime() < calcFailedCooldownUntilTick) {
            return false;
        }
        if (shouldDeferToActiveCombatDefense()) {
            if (retreating) {
                retreating = false;
                retreatTicks = 0;
                needsSegmentCleanup = true;
                return true;
            }
            return false;
        }
        List<ThreatSample> threats = collectPerceivedThreats();
        Optional<BlockPos[]> decision = evaluateRetreatThreats(
                threats,
                ctx.player().getHealth(),
                ctx.player().getMaxHealth(),
                computeEffectiveRetreatThreshold(),
                retreating
        );
        if (decision.isPresent()) {
            return true;
        }
        if (retreating) {
            retreating = false;
            retreatTicks = 0;
            needsSegmentCleanup = true;
            return true;
        }
        return false;
    }

    /**
     * Urgent swelling-Creeper retreats only need to clear the Creeper's 7-block defuse/blast radius
     * ({@code 9.5} blocks); demanding {@code 24.0} blocks in a short cave tunnel forces A* to reject
     * the safe dead-end behind us and route straight THROUGH the exploding Creeper instead!
     */
    public static double resolveRetreatGoalDistance(boolean hasCloseSwellingCreeper) {
        return hasCloseSwellingCreeper ? CREEPER_URGENT_RETREAT_DIST : RETREAT_GOAL_DIST;
    }

    /**
     * Returns true when an upcoming path step moves horizontally CLOSER to an acute nearby threat
     * (such as a swelling Creeper within 6.5 blocks) instead of moving away from it.
     */
    public static boolean pathStepsCloserToThreat(Vec3 playerPos, Vec3 threatPos, BlockPos nextStep) {
        if (playerPos == null || threatPos == null || nextStep == null) {
            return false;
        }
        double curDist = Math.hypot(playerPos.x - threatPos.x, playerPos.z - threatPos.z);
        if (curDist > 6.5) {
            return false;
        }
        double nextDist = Math.hypot((nextStep.getX() + 0.5) - threatPos.x, (nextStep.getZ() + 0.5) - threatPos.z);
        return nextDist < curDist - 0.15;
    }

    /**
     * Finds the best feet-level block position directly between the player and an exploding Creeper
     * where a single solid block absorbs ~90% of Creeper explosion damage (speedrunner blast-block trick).
     * Returns a position that is either already a full solid cube (already shielded!) or replaceable with
     * a valid solid support face to place against; returns {@code null} if no valid slot exists.
     */
    public static BlockPos findBlastShieldBlockPos(
            BlockPos playerFeet,
            Vec3 playerPos,
            Vec3 creeperPos,
            BlockStateInterface bsi
    ) {
        if (playerFeet == null || playerPos == null || creeperPos == null || bsi == null) {
            return null;
        }
        double dx = creeperPos.x - playerPos.x;
        double dz = creeperPos.z - playerPos.z;
        if (Math.hypot(dx, dz) < 1.1) {
            return null;
        }
        int px;
        int pz;
        int sx;
        int sz;
        if (Math.abs(dx) >= Math.abs(dz)) {
            px = dx >= 0.0 ? 1 : -1;
            pz = 0;
            sx = 0;
            sz = dz >= 0.0 ? 1 : -1;
        } else {
            px = 0;
            pz = dz >= 0.0 ? 1 : -1;
            sx = dx >= 0.0 ? 1 : -1;
            sz = 0;
        }
        BlockPos primary = playerFeet.offset(px, 0, pz);
        boolean creeperElevated = creeperPos.y >= playerPos.y + 0.4;
        if (creeperElevated) {
            // When a Creeper stands on a higher step/ledge (e.g. player Y=18, Creeper Y=19), a solid
            // stone floor step at primary (Y=18) leaves the blast ray wide open straight over the step
            // into our torso and head! Only primary.above() (Y=19) shields an elevated Creeper.
            BlockPos elevatedPrimary = primary.above();
            if (MovementHelper.isBlockNormalCube(bsi.get0(elevatedPrimary))) {
                return elevatedPrimary;
            }
        } else if (MovementHelper.isBlockNormalCube(bsi.get0(primary))) {
            // Already have a solid block right between our feet and the Creeper!
            return primary;
        }
        List<BlockPos> candidates = new ArrayList<>(8);
        if (creeperElevated) {
            candidates.add(primary.above());
            if (Math.abs(dx) > 0.5 && Math.abs(dz) > 0.5) {
                candidates.add(playerFeet.offset(px, 1, pz).offset(sx, 0, sz));
                candidates.add(playerFeet.offset(sx, 1, sz));
            }
        }
        candidates.add(primary);
        if (Math.abs(dx) > 0.5 && Math.abs(dz) > 0.5) {
            candidates.add(playerFeet.offset(px, 0, pz).offset(sx, 0, sz));
            candidates.add(playerFeet.offset(sx, 0, sz));
        }
        // When standing on a cave ledge above a lower-elevation Creeper, primary at feet.y often
        // hangs over empty air with no support block; primary.below() sits right against our floor
        // block and intercepts the exact upward explosion ray from the Creeper to our feet!
        if (creeperPos.y < playerPos.y - 0.5) {
            candidates.add(primary.below());
            if (Math.abs(dx) > 0.5 && Math.abs(dz) > 0.5) {
                candidates.add(playerFeet.offset(sx, -1, sz));
            }
        }
        for (BlockPos cand : candidates) {
            if (cand.equals(playerFeet)) {
                continue;
            }
            // For an elevated Creeper, never accept a low Y=feet.y solid floor step as "already shielded"!
            if (creeperElevated && cand.getY() <= playerFeet.getY() && MovementHelper.isBlockNormalCube(bsi.get0(cand))) {
                continue;
            }
            double distToCreeper = Math.hypot((cand.getX() + 0.5) - creeperPos.x, (cand.getZ() + 0.5) - creeperPos.z);
            if (distToCreeper <= 0.85) {
                continue;
            }
            BlockState cur = bsi.get0(cand);
            if (MovementHelper.isBlockNormalCube(cur)) {
                return cand;
            }
            if (!MovementHelper.isReplaceable(cand.getX(), cand.getY(), cand.getZ(), cur, bsi)) {
                continue;
            }
            if (findBlastShieldSupport(cand, bsi) != null) {
                return cand;
            }
        }
        return null;
    }

    private static Direction findBlastShieldSupport(BlockPos target, BlockStateInterface bsi) {
        if (MovementHelper.canPlaceAgainst(bsi, target.getX(), target.getY() - 1, target.getZ())) {
            return Direction.DOWN;
        }
        for (Direction dir : new Direction[]{Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST}) {
            BlockPos adj = target.relative(dir);
            if (MovementHelper.canPlaceAgainst(bsi, adj.getX(), adj.getY(), adj.getZ())) {
                return dir;
            }
        }
        return null;
    }

    /**
     * Pure rule: triggers an unshielded throwaway-block blast shield earlier and at wider radius
     * when the player is at critical HP (&lt;= 10.0) so a 4.5-6.0m unarmored Creeper blast cannot
     * one-shot them before they finish fleeing a cave ledge.
     */
    public static boolean shouldTriggerUnshieldedCreeperBlastShield(
            boolean hasShield,
            float health,
            double creeperDist,
            float swell,
            boolean pathStepsIntoCreeper
    ) {
        if (hasShield) {
            return false;
        }
        double maxDist = health <= 10.0f ? 6.0 : 5.0;
        float minSwell = health <= 10.0f ? 0.25f : 0.42f;
        return creeperDist <= maxDist && (swell >= minSwell || pathStepsIntoCreeper);
    }

    /**
     * Emergency unshielded swelling-Creeper blast shield: places one throwaway solid block at feet
     * level between the player and the Creeper (cutting point-blank blast damage from ~49 HP down
     * to ~2-4 HP) and holds backpedaling behind it. Shared by {@link SafetyRetreatProcess} and
     * {@link baritone.process.CombatProcess}.
     *
     * @return {@code true} if a blast shield block is in place or actively being placed this tick.
     */
    public static boolean tryPlaceCreeperBlastShield(Baritone baritone, IPlayerContext ctx, Creeper creeper) {
        if (baritone == null || ctx == null || ctx.player() == null || ctx.world() == null || creeper == null) {
            return false;
        }
        BlockStateInterface bsi = baritone.bsi != null ? baritone.bsi : new BlockStateInterface(ctx);
        BlockPos shieldPos = findBlastShieldBlockPos(ctx.playerFeet(), ctx.player().position(), creeper.position(), bsi);
        if (shieldPos == null) {
            return false;
        }
        BlockState current = bsi.get0(shieldPos);
        boolean safeToBackpedal = isSafeBackpedalPos(ctx, bsi);
        if (MovementHelper.isBlockNormalCube(current)) {
            // Blast shield is already in place! Face it and back up slightly so we never step around it.
            Rotation face = RotationUtils.calcRotationFromVec3d(
                    ctx.playerHead(),
                    Vec3.atCenterOf(shieldPos),
                    ctx.playerRotations()
            );
            baritone.getLookBehavior().updateTarget(face, true, true);
            baritone.getInputOverrideHandler().setInputForceState(Input.MOVE_FORWARD, false);
            baritone.getInputOverrideHandler().setInputForceState(Input.SPRINT, false);
            baritone.getInputOverrideHandler().setInputForceState(Input.MOVE_BACK, safeToBackpedal);
            return true;
        }
        // Never freeze in REQUEST_PAUSE trying to place a blast shield inside an entity's hitbox;
        // if another mob (e.g. Spider) overlaps shieldPos, try the fallback cardinal/diagonal spots!
        if (!ctx.world().getEntities(null, new AABB(shieldPos)).isEmpty()) {
            BlockPos alt = null;
            int[][] cardinals = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
            for (int[] d : cardinals) {
                BlockPos cand = ctx.playerFeet().offset(d[0], 0, d[1]);
                if (cand.equals(shieldPos)) {
                    continue;
                }
                double dCand = Math.hypot((cand.getX() + 0.5) - creeper.getX(), (cand.getZ() + 0.5) - creeper.getZ());
                double dPlayer = Math.hypot(ctx.player().getX() - creeper.getX(), ctx.player().getZ() - creeper.getZ());
                if (dCand <= 0.85 || dCand > dPlayer + 0.4) {
                    continue;
                }
                BlockState cs = bsi.get0(cand);
                if (MovementHelper.isReplaceable(cand.getX(), cand.getY(), cand.getZ(), cs, bsi)
                        && findBlastShieldSupport(cand, bsi) != null
                        && ctx.world().getEntities(null, new AABB(cand)).isEmpty()) {
                    alt = cand;
                    break;
                }
            }
            if (alt == null) {
                return false;
            }
            shieldPos = alt;
        }
        Direction supportDir = findBlastShieldSupport(shieldPos, bsi);
        if (supportDir == null) {
            return false;
        }
        if (!baritone.getInventoryBehavior().selectThrowawayForLocation(true, shieldPos.getX(), shieldPos.getY(), shieldPos.getZ())) {
            return false;
        }
        BlockPos againstPos = shieldPos.relative(supportDir);
        Direction clickFace = supportDir.getOpposite();
        Vec3 hitPos = new Vec3(
                (shieldPos.getX() + againstPos.getX() + 1.0) * 0.5,
                (shieldPos.getY() + againstPos.getY() + 1.0) * 0.5,
                (shieldPos.getZ() + againstPos.getZ() + 1.0) * 0.5
        );
        Rotation rot = RotationUtils.calcRotationFromVec3d(ctx.playerHead(), hitPos, ctx.playerRotations());
        baritone.getLookBehavior().updateTarget(rot, true, true);
        baritone.getInputOverrideHandler().setInputForceState(Input.MOVE_FORWARD, false);
        baritone.getInputOverrideHandler().setInputForceState(Input.SPRINT, false);
        baritone.getInputOverrideHandler().setInputForceState(Input.MOVE_BACK, safeToBackpedal);
        if (LookBehavior.isWithinTolerance(ctx.playerRotations(), rot, 24.0f)
                || ctx.isLookingAt(againstPos)) {
            BlockHitResult hit = new BlockHitResult(hitPos, clickFace, againstPos, false);
            InteractionResult res = ctx.playerController().processRightClickBlock(
                    ctx.player(), ctx.world(), InteractionHand.MAIN_HAND, hit);
            return res != null && res.consumesAction();
        }
        return true;
    }

    private static Direction findRangedCoverSupport(BlockPos target, BlockStateInterface bsi) {
        Direction base = findBlastShieldSupport(target, bsi);
        if (base != null) {
            return base;
        }
        if (MovementHelper.canPlaceAgainst(bsi, target.getX(), target.getY() + 1, target.getZ())) {
            return Direction.UP;
        }
        return null;
    }

    /**
     * Pure tunnel-enclosure check: returns {@code true} ONLY when the block 1 step toward the
     * shooter is flanked on BOTH perpendicular sides at eye height by solid blocks (an actual
     * 1-wide tunnel/choke point where 1-2 blocks truly seal Skeleton LOS!). Returns {@code false}
     * in open caverns so we NEVER freeze {@code GoalRunAway} placing random blocks in empty air
     * while Skeletons circle around us (exact h1 16:47-18:08 open-cave cover-plug bug fix!).
     */
    public static boolean isInEnclosedTunnel(
            BlockPos playerFeet,
            Vec3 playerPos,
            Vec3 shooterPos,
            BlockStateInterface bsi
    ) {
        if (playerFeet == null || playerPos == null || shooterPos == null || bsi == null) {
            return false;
        }
        double dx = shooterPos.x - playerPos.x;
        double dz = shooterPos.z - playerPos.z;
        if (Math.hypot(dx, dz) < 1.35) {
            return false;
        }
        int px;
        int pz;
        int perpX;
        int perpZ;
        if (Math.abs(dx) >= Math.abs(dz)) {
            px = dx >= 0 ? 1 : -1;
            pz = 0;
            perpX = 0;
            perpZ = 1;
        } else {
            px = 0;
            pz = dz >= 0 ? 1 : -1;
            perpX = 1;
            perpZ = 0;
        }
        BlockPos step = playerFeet.offset(px, 0, pz);
        boolean leftEye = MovementHelper.isBlockNormalCube(bsi.get0(step.offset(perpX, 1, perpZ)));
        boolean rightEye = MovementHelper.isBlockNormalCube(bsi.get0(step.offset(-perpX, 1, -perpZ)));
        if (leftEye && rightEye) {
            return true;
        }
        // Also accept 1-wide choke at our own feet column (flanked on both sides right where we stand)
        boolean selfLeftEye = MovementHelper.isBlockNormalCube(bsi.get0(playerFeet.offset(perpX, 1, perpZ)));
        boolean selfRightEye = MovementHelper.isBlockNormalCube(bsi.get0(playerFeet.offset(-perpX, 1, -perpZ)));
        return selfLeftEye && selfRightEye;
    }

    public static BlockPos findRangedCoverBlockPos(
            BlockPos playerFeet,
            Vec3 playerPos,
            Vec3 shooterPos,
            BlockStateInterface bsi
    ) {
        return findRangedCoverBlockPos(playerFeet, playerPos, shooterPos, bsi, false);
    }

    /**
     * Pure underground tunnel/cave cover-block locator against close ranged attackers (Skeletons):
     * normally triggers ONLY inside an enclosed 1-wide tunnel/choke point ({@link #isInEnclosedTunnel})
     * where 1-2 blocks genuinely cut Skeleton LOS — preferring eye-level {@code y+1} first so a 1x2
     * tunnel seals on tick 1. When {@code allowOpenWallPillar} is {@code true} (ONLY when shieldless
     * and physically cornered/tunneling against a cave wall under active arrow fire!), also allows
     * placing a quick 2-high pillar 1 block toward the shooter (feet-level first for bottom support,
     * then eye-level) to instantly sever Skeleton LOS in 2 ticks (exact h2 12:14-12:18 death fix!).
     */
    public static BlockPos findRangedCoverBlockPos(
            BlockPos playerFeet,
            Vec3 playerPos,
            Vec3 shooterPos,
            BlockStateInterface bsi,
            boolean allowOpenWallPillar
    ) {
        if (playerFeet == null || playerPos == null || shooterPos == null || bsi == null) {
            return null;
        }
        boolean enclosed = isInEnclosedTunnel(playerFeet, playerPos, shooterPos, bsi);
        if (!enclosed && !allowOpenWallPillar) {
            return null;
        }
        double dx = shooterPos.x - playerPos.x;
        double dz = shooterPos.z - playerPos.z;
        double horiz = Math.hypot(dx, dz);
        if (horiz < 1.35) {
            return null;
        }
        int px;
        int pz;
        int sx;
        int sz;
        if (Math.abs(dx) >= Math.abs(dz)) {
            px = dx >= 0 ? 1 : -1;
            pz = 0;
            sx = 0;
            sz = dz >= 0 ? 1 : -1;
        } else {
            px = 0;
            pz = dz >= 0 ? 1 : -1;
            sx = dx >= 0 ? 1 : -1;
            sz = 0;
        }
        if (!enclosed) {
            // Shieldless & cornered against a cave wall: place a single 2-high pillar right between
            // player and shooter (feet-level first so eye-level gains solid bottom support on tick 2!).
            BlockPos col = playerFeet.offset(px, 0, pz);
            BlockPos eyeBlock = col.above();
            BlockState feetState = bsi.get0(col);
            BlockState eyeState = bsi.get0(eyeBlock);
            boolean feetSolid = MovementHelper.isBlockNormalCube(feetState);
            boolean eyeSolid = MovementHelper.isBlockNormalCube(eyeState);
            if (feetSolid && eyeSolid) {
                return null;
            }
            if (!feetSolid
                    && MovementHelper.isReplaceable(col.getX(), col.getY(), col.getZ(), feetState, bsi)
                    && findBlastShieldSupport(col, bsi) != null) {
                return col;
            }
            if (!eyeSolid
                    && MovementHelper.isReplaceable(eyeBlock.getX(), eyeBlock.getY(), eyeBlock.getZ(), eyeState, bsi)
                    && findRangedCoverSupport(eyeBlock, bsi) != null) {
                return eyeBlock;
            }
            return null;
        }
        List<BlockPos> columns = new ArrayList<>(3);
        columns.add(playerFeet.offset(px, 0, pz));
        if (Math.abs(dx) > 0.5 && Math.abs(dz) > 0.5) {
            columns.add(playerFeet.offset(px + sx, 0, pz + sz));
            columns.add(playerFeet.offset(sx, 0, sz));
        }
        for (BlockPos col : columns) {
            if (col.equals(playerFeet)) {
                continue;
            }
            double distToShooter = Math.hypot((col.getX() + 0.5) - shooterPos.x, (col.getZ() + 0.5) - shooterPos.z);
            if (distToShooter <= 0.75) {
                continue;
            }
            BlockPos eyeBlock = col.above();
            BlockState eyeState = bsi.get0(eyeBlock);
            BlockState feetState = bsi.get0(col);
            boolean eyeSolid = MovementHelper.isBlockNormalCube(eyeState);
            boolean feetSolid = MovementHelper.isBlockNormalCube(feetState);
            if (eyeSolid && feetSolid) {
                return null; // Full 2-high cover wall already blocks this direction!
            }
            // Prefer eye-level first if supported (instant 1-tick LOS cut in a 1x2 tunnel!), else feet-level
            if (!eyeSolid
                    && MovementHelper.isReplaceable(eyeBlock.getX(), eyeBlock.getY(), eyeBlock.getZ(), eyeState, bsi)
                    && findRangedCoverSupport(eyeBlock, bsi) != null) {
                return eyeBlock;
            }
            if (!feetSolid
                    && MovementHelper.isReplaceable(col.getX(), col.getY(), col.getZ(), feetState, bsi)
                    && findBlastShieldSupport(col, bsi) != null) {
                return col;
            }
        }
        return null;
    }

    /**
     * Emergency underground Skeleton cover-wall plug: places a throwaway solid block at eye/feet
     * level between the player and a close tunnel Skeleton in 1-2 ticks (instead of turning our
     * back for 7+ seconds to dig 4 blocks of solid deepslate under arrow fire!).
     *
     * @return {@code true} if actively placing a cover block this tick.
     */
    public static boolean tryPlaceRangedCoverWall(Baritone baritone, IPlayerContext ctx, Vec3 shooterPos) {
        return tryPlaceRangedCoverWall(baritone, ctx, shooterPos, false);
    }

    public static boolean tryPlaceRangedCoverWall(
            Baritone baritone,
            IPlayerContext ctx,
            Vec3 shooterPos,
            boolean allowOpenWallPillar
    ) {
        if (baritone == null || ctx == null || ctx.player() == null || ctx.world() == null || shooterPos == null) {
            return false;
        }
        BlockStateInterface bsi = baritone.bsi != null ? baritone.bsi : new BlockStateInterface(ctx);
        BlockPos coverPos = findRangedCoverBlockPos(
                ctx.playerFeet(), ctx.player().position(), shooterPos, bsi, allowOpenWallPillar);
        if (coverPos == null) {
            return false;
        }
        if (!ctx.world().getEntities(null, new AABB(coverPos)).isEmpty()) {
            return false;
        }
        Direction supportDir = findRangedCoverSupport(coverPos, bsi);
        if (supportDir == null) {
            return false;
        }
        if (!baritone.getInventoryBehavior().selectThrowawayForLocation(true, coverPos.getX(), coverPos.getY(), coverPos.getZ())) {
            return false;
        }
        BlockPos againstPos = coverPos.relative(supportDir);
        Direction clickFace = supportDir.getOpposite();
        Vec3 hitPos = new Vec3(
                (coverPos.getX() + againstPos.getX() + 1.0) * 0.5,
                (coverPos.getY() + againstPos.getY() + 1.0) * 0.5,
                (coverPos.getZ() + againstPos.getZ() + 1.0) * 0.5
        );
        Rotation rot = RotationUtils.calcRotationFromVec3d(ctx.playerHead(), hitPos, ctx.playerRotations());
        baritone.getLookBehavior().updateTarget(rot, true, true);
        if (baritone.getInputOverrideHandler() != null) {
            baritone.getInputOverrideHandler().setInputForceState(Input.MOVE_FORWARD, false);
            baritone.getInputOverrideHandler().setInputForceState(Input.SPRINT, false);
        }
        if (LookBehavior.isWithinTolerance(ctx.playerRotations(), rot, 26.0f)
                || ctx.isLookingAt(againstPos)) {
            BlockHitResult hit = new BlockHitResult(hitPos, clickFace, againstPos, false);
            InteractionResult res = ctx.playerController().processRightClickBlock(
                    ctx.player(), ctx.world(), InteractionHand.MAIN_HAND, hit);
            return res != null && res.consumesAction();
        }
        return true;
    }

    /**
     * Returns true when the currently executing Baritone path's immediate next step moves closer to
     * {@code threatPos}.
     */
    public static boolean activePathStepsCloserTo(Baritone baritone, IPlayerContext ctx, Vec3 threatPos) {
        if (baritone == null || ctx == null || ctx.player() == null || threatPos == null) {
            return false;
        }
        var exec = baritone.getPathingBehavior().getCurrent();
        if (exec == null) {
            return false;
        }
        IPath path = exec.getPath();
        if (path == null || path.positions().isEmpty()) {
            return false;
        }
        int idx = exec.getPosition();
        Vec3 pPos = ctx.player().position();
        for (int i = Math.max(0, idx); i < Math.min(path.positions().size(), idx + 2); i++) {
            if (pathStepsCloserToThreat(pPos, threatPos, path.positions().get(i))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Finds the breakable solid block currently suffocating the player (checking eye block first,
     * then {@code feet.above()}, then {@code feet}), or {@code null} if not trapped in a breakable block.
     */
    public static BlockPos findSuffocatingBlock(BlockPos eyeBlockPos, BlockPos feetPos, BlockStateInterface bsi) {
        return findSuffocatingBlock(null, eyeBlockPos, feetPos, bsi);
    }

    /**
     * Locates the solid block causing {@link net.minecraft.world.entity.Entity#isInWall()} suffocation.
     * Checks the player's center column first AND then every block intersecting Minecraft's eye
     * suffocation AABB ({@code eyePos +/- 0.35} horizontally, {@code +/- 0.15} vertically) so edge-clipped
     * falling sand/gravel in an adjacent column (exact h3 05:28 -15 HP suffocation bug!) is caught on tick 1!
     */
    public static BlockPos findSuffocatingBlock(Vec3 eyePos, BlockPos eyeBlockPos, BlockPos feetPos, BlockStateInterface bsi) {
        if (bsi == null) {
            return null;
        }
        BlockPos[] candidates = {
                eyeBlockPos,
                feetPos != null ? feetPos.above() : null,
                feetPos
        };
        for (BlockPos pos : candidates) {
            if (pos == null) {
                continue;
            }
            BlockState st = bsi.get0(pos);
            net.minecraft.world.level.block.Block b = st.getBlock();
            if (MovementHelper.isBlockNormalCube(st)
                    && b != net.minecraft.world.level.block.Blocks.BEDROCK
                    && b != net.minecraft.world.level.block.Blocks.BARRIER) {
                return pos.immutable();
            }
        }
        if (eyePos == null) {
            return null;
        }
        int minX = (int) Math.floor(eyePos.x - 0.35);
        int maxX = (int) Math.floor(eyePos.x + 0.35);
        int minY = (int) Math.floor(eyePos.y - 0.15);
        int maxY = (int) Math.floor(eyePos.y + 0.15);
        int minZ = (int) Math.floor(eyePos.z - 0.35);
        int maxZ = (int) Math.floor(eyePos.z + 0.35);
        BlockPos best = null;
        double bestDistSq = Double.POSITIVE_INFINITY;
        for (int x = minX; x <= maxX; x++) {
            for (int y = minY; y <= maxY; y++) {
                for (int z = minZ; z <= maxZ; z++) {
                    BlockState st = bsi.get0(x, y, z);
                    net.minecraft.world.level.block.Block b = st.getBlock();
                    if (MovementHelper.isBlockNormalCube(st)
                            && b != net.minecraft.world.level.block.Blocks.BEDROCK
                            && b != net.minecraft.world.level.block.Blocks.BARRIER) {
                        double dx = (x + 0.5) - eyePos.x;
                        double dy = (y + 0.5) - eyePos.y;
                        double dz = (z + 0.5) - eyePos.z;
                        double dSq = dx * dx + dy * dy + dz * dz;
                        if (dSq < bestDistSq) {
                            bestDistSq = dSq;
                            best = new BlockPos(x, y, z);
                        }
                    }
                }
            }
        }
        return best;
    }

    /**
     * Pure rule: while safely enclosed inside an emergency 2-deep night foxhole, ignore surface mobs
     * outside line of sight or beyond 3.5m so {@link SafetyRetreatProcess} / {@link CombatProcess}
     * never pull the player out of safe cover into Skeleton arrows (exact h3 34:10 death fix!).
     */
    public static boolean shouldIgnoreThreatWhileShelteredInFoxhole(
            boolean shelteredInFoxhole,
            boolean hasLineOfSight,
            double dist
    ) {
        return shelteredInFoxhole && (!hasLineOfSight || dist > 3.5);
    }

    /**
     * Checks whether pressing {@code Input.MOVE_BACK} from the player's current position and facing
     * is safe (no deep drop, AND no floor-level lava, fire, magma, cobweb, cactus, or berry bush
     * directly behind our feet!).
     */
    public static boolean isSafeBackpedalPos(IPlayerContext ctx, BlockStateInterface bsi) {
        if (ctx == null || ctx.player() == null) {
            return false;
        }
        BlockPos feet = ctx.playerFeet();
        if (MovementHelper.hasDeepDropNeighbor(ctx, feet, 4)) {
            return false;
        }
        if (bsi == null) {
            return true;
        }
        double yawRad = Math.toRadians(ctx.player().getYRot());
        // Back direction vector in Minecraft yaw coordinates: forward is (-sin(yaw), cos(yaw)), back is (+sin, -cos)
        double backX = Math.sin(yawRad);
        double backZ = -Math.cos(yawRad);
        Vec3 p = ctx.player().position();
        for (double dist : new double[]{0.65, 1.15}) {
            BlockPos check = BlockPos.containing(p.x + backX * dist, p.y, p.z + backZ * dist);
            BlockState atFeet = bsi.get0(check);
            BlockState atFloor = bsi.get0(check.below());
            if (!atFeet.getFluidState().isEmpty() && MovementHelper.isLava(atFeet)) {
                return false;
            }
            if (!atFloor.getFluidState().isEmpty() && MovementHelper.isLava(atFloor)) {
                return false;
            }
            Block bf = atFeet.getBlock();
            Block bfl = atFloor.getBlock();
            if (NaturalTerrainCalculationContext.isContactHazardBlock(bf)
                    || bfl == Blocks.MAGMA_BLOCK
                    || bfl == Blocks.POINTED_DRIPSTONE) {
                return false;
            }
        }
        return true;
    }

    /**
     * Finds a trapping or burning block currently intersecting the player's AABB/feet
     * ({@code POWDER_SNOW}, {@code COBWEB}, {@code BaseFireBlock}, lit {@code CampfireBlock})
     * so {@link SafetyRetreatProcess} breaks out immediately at priority {@code -0.1}.
     */
    public static BlockPos findImmediateHazardBlock(IPlayerContext ctx, BlockStateInterface bsi, boolean inPowderSnow) {
        if (ctx == null || ctx.player() == null || bsi == null) {
            return null;
        }
        AABB box = ctx.player().getBoundingBox();
        int minX = (int) Math.floor(box.minX);
        int maxX = (int) Math.floor(box.maxX);
        int minY = (int) Math.floor(box.minY);
        int maxY = (int) Math.floor(box.maxY);
        int minZ = (int) Math.floor(box.minZ);
        int maxZ = (int) Math.floor(box.maxZ);
        // Check eye/head height first, then feet height
        BlockPos cobwebFound = null;
        BlockPos powderFound = null;
        BlockPos fireFound = null;
        for (int y = maxY; y >= minY; y--) {
            for (int x = minX; x <= maxX; x++) {
                for (int z = minZ; z <= maxZ; z++) {
                    BlockState st = bsi.get0(x, y, z);
                    Block b = st.getBlock();
                    if (b == Blocks.POWDER_SNOW && inPowderSnow && powderFound == null) {
                        powderFound = new BlockPos(x, y, z);
                    } else if (b == Blocks.COBWEB && cobwebFound == null) {
                        cobwebFound = new BlockPos(x, y, z);
                    } else if ((b instanceof BaseFireBlock
                            || (b instanceof CampfireBlock && st.getValue(CampfireBlock.LIT)))
                            && fireFound == null) {
                        fireFound = new BlockPos(x, y, z);
                    }
                }
            }
        }
        if (fireFound != null) {
            return fireFound;
        }
        if (powderFound != null) {
            return powderFound;
        }
        return cobwebFound;
    }

    /**
     * Pure rule: environmental survival emergencies (gravel/sand suffocation or lava immersion)
     * ALWAYS preempt CombatProcess (-0.15) and every other Baritone worker at PRIORITY -0.1.
     */
    public static boolean shouldPreemptForEnvironmentalEmergency(boolean inWall, boolean inLava) {
        return inWall || inLava;
    }

    /**
     * Full environmental emergency rule covering lava, suffocation, underwater drowning,
     * powder-snow freezing, and cobweb/fire traps at PRIORITY -0.1 above CombatProcess.
     */
    public static boolean shouldPreemptForEnvironmentalEmergency(
            boolean inWall,
            boolean inLava,
            boolean drowning,
            boolean inPowderSnowOrFreezing,
            boolean trappedInCobwebOrFire
    ) {
        return inWall || inLava || drowning || inPowderSnowOrFreezing || trappedInCobwebOrFire;
    }

    private float computeEffectiveRetreatThreshold() {
        float base = Baritone.settings().humanRetreatHealthThreshold.value;
        if (ctx == null || ctx.player() == null) {
            return base;
        }
        boolean hard = ctx.world() != null && ctx.world().getDifficulty() == Difficulty.HARD;
        boolean hasDot = ctx.player().hasEffect(MobEffects.POISON) || ctx.player().hasEffect(MobEffects.WITHER);
        return CombatTactics.computeEffectiveRetreatHealth(
                base, hard, ctx.player().getArmorValue(), hasDot, ctx.player().getMaxHealth());
    }

    private void releaseSuffocationDig() {
        if (diggingSuffocation && baritone != null && baritone.getInputOverrideHandler() != null) {
            baritone.getInputOverrideHandler().setInputForceState(Input.CLICK_LEFT, false);
        }
        diggingSuffocation = false;
    }

    private void releaseLavaEscape() {
        if (escapingLava && baritone != null && baritone.getInputOverrideHandler() != null) {
            baritone.getInputOverrideHandler().clearAllKeys();
        }
        escapingLava = false;
    }

    /**
     * If carrying a Water Bucket while immersed in Overworld/End lava, places water against a nearby
     * solid block adjacent to the lava pool to instantly extinguish fire and solidify lava into obsidian/cobblestone.
     */
    private boolean tryDouseLavaWithWaterBucket(BlockStateInterface bsi, BetterBlockPos feet) {
        if (ctx == null || ctx.player() == null || ctx.world() == null || bsi == null || feet == null) {
            return false;
        }
        if (ctx.world().dimension() == net.minecraft.world.level.Level.NETHER) {
            return false;
        }
        int bucketSlot = -1;
        var inv = ctx.player().getInventory().getNonEquipmentItems();
        for (int i = 0; i < Math.min(9, inv.size()); i++) {
            if (inv.get(i).is(Items.WATER_BUCKET)) {
                bucketSlot = i;
                break;
            }
        }
        if (bucketSlot < 0) {
            return false;
        }
        int[][] offsets = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
        BlockPos against = null;
        Direction clickFace = Direction.UP;
        for (int[] d : offsets) {
            BlockPos wall = feet.offset(d[0], 0, d[1]);
            if (MovementHelper.isBlockNormalCube(bsi.get0(wall)) && bsi.get0(wall.above()).canBeReplaced()) {
                against = wall;
                clickFace = Direction.UP;
                break;
            }
        }
        if (against == null) {
            return false;
        }
        ctx.player().getInventory().setSelectedSlot(bucketSlot);
        Vec3 hitPos = new Vec3(against.getX() + 0.5, against.getY() + 1.0, against.getZ() + 0.5);
        Rotation rot = RotationUtils.calcRotationFromVec3d(ctx.playerHead(), hitPos, ctx.playerRotations());
        baritone.getLookBehavior().updateTarget(rot, true, true);
        if (LookBehavior.isWithinTolerance(ctx.playerRotations(), rot, 28.0f) || ctx.isLookingAt(against)) {
            ctx.playerController().processRightClickBlock(
                    ctx.player(), ctx.world(), InteractionHand.MAIN_HAND,
                    new BlockHitResult(hitPos, clickFace, against, false));
            return true;
        }
        return true;
    }

    private void releaseDrowningEscape() {
        if (escapingDrowning && baritone != null && baritone.getInputOverrideHandler() != null) {
            baritone.getInputOverrideHandler().clearAllKeys();
        }
        escapingDrowning = false;
    }

    private void releaseHazardBlockEscape() {
        if (escapingHazardBlock && baritone != null && baritone.getInputOverrideHandler() != null) {
            baritone.getInputOverrideHandler().setInputForceState(Input.CLICK_LEFT, false);
            baritone.getInputOverrideHandler().setInputForceState(Input.JUMP, false);
        }
        escapingHazardBlock = false;
    }

    /**
     * Computes a unit horizontal diagonal-perpendicular dodge direction to evade incoming Skeleton/Parched/
     * Pillager arrows when retreating without a Shield: blends {@code 45%} away-vector with {@code 90%}
     * perpendicular vector so lateral angular velocity defeats arrow aim while still opening distance.
     */
    public static double[] computeRangedDodgeVector(double awayX, double awayZ, int sideSign) {
        double len = Math.hypot(awayX, awayZ);
        if (len < 1e-6) {
            return new double[]{sideSign >= 0 ? 1.0 : -1.0, 0.0};
        }
        double ax = awayX / len;
        double az = awayZ / len;
        double s = sideSign >= 0 ? 1.0 : -1.0;
        double px = -az * s;
        double pz = ax * s;
        double dx = ax * 0.50 + px * 0.8660254;
        double dz = az * 0.50 + pz * 0.8660254;
        double dLen = Math.hypot(dx, dz);
        return new double[]{dx / dLen, dz / dLen};
    }

    /**
     * Pure 90-degree perpendicular lateral strafe vector with ZERO away-into-wall component:
     * used as a wall-hug fallback whenever both diagonal-away dodge vectors hit a solid cave wall
     * behind the player (exact h2 12:14-12:18 wall-pinned Power-II Skeleton death fix!).
     */
    public static double[] computePurePerpDodgeVector(double awayX, double awayZ, int sideSign) {
        double len = Math.hypot(awayX, awayZ);
        if (len < 1e-6) {
            return new double[]{0.0, sideSign >= 0 ? 1.0 : -1.0};
        }
        double ax = awayX / len;
        double az = awayZ / len;
        double s = sideSign >= 0 ? 1.0 : -1.0;
        return new double[]{-az * s, ax * s};
    }

    public static boolean isSafeHorizontalStep(IPlayerContext ctx, BlockStateInterface bsi, double dirX, double dirZ) {
        if (ctx == null || ctx.player() == null || bsi == null) {
            return false;
        }
        Vec3 p = ctx.player().position();
        for (double dist : new double[]{0.85, 1.55}) {
            BlockPos check = BlockPos.containing(p.x + dirX * dist, p.y, p.z + dirZ * dist);
            BlockState atFeet = bsi.get0(check);
            BlockState atHead = bsi.get0(check.above());
            BlockState atFloor = bsi.get0(check.below());
            if ((!atFeet.getFluidState().isEmpty() && MovementHelper.isLava(atFeet))
                    || (!atFloor.getFluidState().isEmpty() && MovementHelper.isLava(atFloor))) {
                return false;
            }
            if (NaturalTerrainCalculationContext.isContactHazardBlock(atFeet.getBlock())
                    || NaturalTerrainCalculationContext.isContactHazardBlock(atHead.getBlock())
                    || atFloor.getBlock() == Blocks.MAGMA_BLOCK
                    || atFloor.getBlock() == Blocks.POINTED_DRIPSTONE) {
                return false;
            }
            // Reject blocked 2-high walls
            if (!atFeet.canBeReplaced() && !atHead.canBeReplaced()) {
                return false;
            }
            // Reject cliffs >= 3 blocks deep
            boolean hasFloor = false;
            for (int dy = 1; dy <= 3; dy++) {
                BlockState f = bsi.get0(check.below(dy));
                if (MovementHelper.isBlockNormalCube(f) || !f.canBeReplaced()) {
                    hasFloor = true;
                    break;
                }
            }
            if (!hasFloor) {
                return false;
            }
        }
        return true;
    }

    private void releaseRangedDodge() {
        if (forcingRangedDodge && baritone != null && baritone.getInputOverrideHandler() != null) {
            baritone.getInputOverrideHandler().setInputForceState(Input.MOVE_FORWARD, false);
            baritone.getInputOverrideHandler().setInputForceState(Input.SPRINT, false);
            baritone.getInputOverrideHandler().setInputForceState(Input.JUMP, false);
        }
        forcingRangedDodge = false;
    }

    @Override
    public PathingCommand onTick(boolean calcFailed, boolean isSafeToCancel) {
        if (forcingBackpedal && baritone != null && baritone.getInputOverrideHandler() != null) {
            baritone.getInputOverrideHandler().setInputForceState(Input.MOVE_BACK, false);
            forcingBackpedal = false;
        }
        releaseRangedDodge();
        // Universal top-priority direct-control lava escape: bypasses A* (openSet=0 in lava) and
        // preempts CombatProcess so fighting a Witch/Skeleton never traps us burning in lava!
        if (ctx != null && ctx.player() != null && ctx.world() != null && ctx.player().isInLava()) {
            WorkstationSession.safeCloseMenu(ctx, ctx.playerController());
            releaseRetreatShield();
            releaseSuffocationDig();
            releaseDrowningEscape();
            releaseHazardBlockEscape();
            lastLavaEscapeTick = ctx.world().getGameTime();
            if (baritone.getPathingBehavior().getCurrent() != null) {
                baritone.getPathingBehavior().secretInternalSegmentCancel();
            }
            BlockStateInterface bsi = baritone.bsi != null ? baritone.bsi : new BlockStateInterface(ctx);
            BetterBlockPos feet = ctx.playerFeet();
            if (baritone.getInputOverrideHandler() != null) {
                baritone.getInputOverrideHandler().clearAllKeys();
                baritone.getInputOverrideHandler().setInputForceState(Input.JUMP, true);
            }
            BlockPos target = DiamondLoopProcess.findNearestLavaEscapeTarget(bsi, feet, 6);
            // If standing inside lava with a solid bank/wall nearby and carrying a water bucket,
            // douse the adjacent rim immediately to turn lava into solid obsidian/cobble + extinguish fire!
            boolean dousedWithWater = tryDouseLavaWithWaterBucket(bsi, feet);
            if (!dousedWithWater && target != null) {
                Vec3 dest = new Vec3(target.getX() + 0.5, target.getY() + 0.5, target.getZ() + 0.5);
                Rotation aim = RotationUtils.calcRotationFromVec3d(ctx.playerHead(), dest, ctx.playerRotations());
                baritone.getLookBehavior().updateTarget(aim, true, true);
                if (baritone.getInputOverrideHandler() != null) {
                    baritone.getInputOverrideHandler().setInputForceState(Input.MOVE_FORWARD, true);
                    baritone.getInputOverrideHandler().setInputForceState(Input.SPRINT, true);
                }
                int stepX = Integer.compare(target.getX(), feet.x);
                int stepZ = Integer.compare(target.getZ(), feet.z);
                BlockPos aheadLava = new BlockPos(feet.x + stepX, feet.y, feet.z + stepZ);
                BlockPos wallBlock = new BlockPos(feet.x + stepX, feet.y + 1, feet.z + stepZ);
                BlockState wallState = bsi.get0(wallBlock);
                if (!wallState.canBeReplaced() && wallState.getFluidState().isEmpty()
                        && wallState.getBlock() != Blocks.BEDROCK
                        && !bsi.get0(wallBlock.above()).is(Blocks.LAVA)
                        && !bsi.get0(wallBlock.offset(stepX, 0, stepZ)).is(Blocks.LAVA)) {
                    MovementHelper.switchToBestToolFor(ctx, wallState);
                    Optional<Rotation> wallRot = RotationUtils.reachable(ctx, wallBlock, ctx.playerController().getBlockReachDistance());
                    if (wallRot.isPresent()) {
                        baritone.getLookBehavior().updateTarget(wallRot.get(), true, true);
                        if (ctx.isLookingAt(wallBlock) && baritone.getInputOverrideHandler() != null) {
                            if (ctx.player().onGround()) {
                                baritone.getInputOverrideHandler().setInputForceState(Input.JUMP, false);
                            }
                            baritone.getInputOverrideHandler().setInputForceState(Input.CLICK_LEFT, true);
                        }
                    }
                } else if (bsi.get0(aheadLava).is(Blocks.LAVA)
                        && ctx.world().getEntities(null, new AABB(aheadLava)).isEmpty()) {
                    // Replace the lava block directly ahead with a solid stepping-stone block so we
                    // climb out onto dry land in 1 tick instead of slogging 0.8 m/s through lava!
                    Direction sup = findBlastShieldSupport(aheadLava, bsi);
                    if (sup != null
                            && baritone.getInventoryBehavior().selectThrowawayForLocation(
                                    true, aheadLava.getX(), aheadLava.getY(), aheadLava.getZ())) {
                        BlockPos against = aheadLava.relative(sup);
                        Vec3 hitPos = new Vec3(
                                (aheadLava.getX() + against.getX() + 1.0) * 0.5,
                                (aheadLava.getY() + against.getY() + 1.0) * 0.5,
                                (aheadLava.getZ() + against.getZ() + 1.0) * 0.5
                        );
                        Rotation placeRot = RotationUtils.calcRotationFromVec3d(ctx.playerHead(), hitPos, ctx.playerRotations());
                        baritone.getLookBehavior().updateTarget(placeRot, true, true);
                        if (LookBehavior.isWithinTolerance(ctx.playerRotations(), placeRot, 28.0f)
                                || ctx.isLookingAt(against)) {
                            ctx.playerController().processRightClickBlock(
                                    ctx.player(), ctx.world(), InteractionHand.MAIN_HAND,
                                    new BlockHitResult(hitPos, sup.getOpposite(), against, false));
                        }
                    }
                }
            } else if (!dousedWithWater) {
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
                            baritone.getLookBehavior().updateTarget(wallRot.get(), true, true);
                            if (baritone.getInputOverrideHandler() != null) {
                                baritone.getInputOverrideHandler().setInputForceState(Input.MOVE_FORWARD, true);
                                if (ctx.isLookingAt(wall)) {
                                    if (ctx.player().onGround()) {
                                        baritone.getInputOverrideHandler().setInputForceState(Input.JUMP, false);
                                    }
                                    baritone.getInputOverrideHandler().setInputForceState(Input.CLICK_LEFT, true);
                                }
                            }
                        }
                        break;
                    }
                }
            }
            escapingLava = true;
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        releaseLavaEscape();
        // Universal gravel/sand suffocation escape: dig straight out of the block burying our head
        // before suffocation can kill us or trigger false CombatProcess COMBAT_EAT freezes!
        if (ctx != null && ctx.player() != null && ctx.world() != null && ctx.player().isInWall()) {
            BlockStateInterface bsi = baritone.bsi != null ? baritone.bsi : new BlockStateInterface(ctx);
            Vec3 eyePos = ctx.player().getEyePosition();
            BlockPos eyeBlockPos = BlockPos.containing(eyePos);
            BlockPos suffocatingPos = findSuffocatingBlock(eyePos, eyeBlockPos, ctx.playerFeet(), bsi);
            if (suffocatingPos != null) {
                WorkstationSession.safeCloseMenu(ctx, ctx.playerController());
                releaseRetreatShield();
                releaseDrowningEscape();
                releaseHazardBlockEscape();
                if (baritone.getPathingBehavior().getCurrent() != null) {
                    baritone.getPathingBehavior().secretInternalSegmentCancel();
                }
                if (baritone.getInputOverrideHandler() != null) {
                    baritone.getInputOverrideHandler().clearAllKeys();
                }
                BlockState st = bsi.get0(suffocatingPos);
                MovementHelper.switchToBestToolFor(ctx, st);
                boolean adjacentClip = !suffocatingPos.equals(eyeBlockPos);
                // Aim slightly upward inside the suffocating block when centered, or straight at the
                // adjacent edge-clipped wall block while backing away to clear inWall on tick 1!
                Vec3 aimTarget = new Vec3(
                        suffocatingPos.getX() + 0.5,
                        suffocatingPos.getY() + (adjacentClip ? 0.5 : 0.85),
                        suffocatingPos.getZ() + 0.5
                );
                baritone.getLookBehavior().updateTarget(
                        RotationUtils.calcRotationFromVec3d(ctx.playerHead(), aimTarget, ctx.playerRotations()),
                        true,
                        true
                );
                if (baritone.getInputOverrideHandler() != null) {
                    baritone.getInputOverrideHandler().setInputForceState(Input.CLICK_LEFT, true);
                    if (adjacentClip && isSafeBackpedalPos(ctx, bsi)) {
                        baritone.getInputOverrideHandler().setInputForceState(Input.MOVE_BACK, true);
                    }
                }
                diggingSuffocation = true;
                return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
            }
        }
        releaseSuffocationDig();
        // Universal top-priority underwater drowning escape (PRIORITY -0.1): preempts CombatProcess so
        // fighting a Drowned/Skeleton underwater or getting dragged into a magma bubble column can NEVER drown us!
        if (ctx != null && ctx.player() != null && ctx.world() != null && ctx.player().isUnderWater()) {
            int air = ctx.player().getAirSupply();
            int maxAir = Math.max(1, ctx.player().getMaxAirSupply());
            if (escapingDrowning ? air < Math.min(maxAir - 20, 260) : air <= 160) {
                WorkstationSession.safeCloseMenu(ctx, ctx.playerController());
                releaseRetreatShield();
                releaseHazardBlockEscape();
                if (baritone.getPathingBehavior().getCurrent() != null) {
                    baritone.getPathingBehavior().secretInternalSegmentCancel();
                }
                BlockStateInterface bsi = baritone.bsi != null ? baritone.bsi : new BlockStateInterface(ctx);
                BetterBlockPos feet = ctx.playerFeet();
                BlockState feetState = bsi.get0(feet);
                BlockState headState = bsi.get0(feet.above());
                BlockState ceilState = bsi.get0(feet.above(2));
                boolean inWhirlpool = MovementHelper.isDownwardBubbleColumn(feetState)
                        || MovementHelper.isDownwardBubbleColumn(headState)
                        || bsi.get0(feet.below()).is(Blocks.MAGMA_BLOCK);
                if (baritone.getInputOverrideHandler() != null) {
                    baritone.getInputOverrideHandler().clearAllKeys();
                }
                if (inWhirlpool) {
                    // Swim horizontally OUT of a downward magma bubble column (holding JUMP alone loses to -0.9 drag!)
                    // and hold SNEAK if touching a Magma Block floor to negate magma damage.
                    BlockPos escapeSide = null;
                    int[][] dirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
                    for (int[] d : dirs) {
                        BlockPos cand = feet.offset(d[0], 0, d[1]);
                        BlockState cf = bsi.get0(cand);
                        BlockState ch = bsi.get0(cand.above());
                        if (!MovementHelper.isDownwardBubbleColumn(cf)
                                && !MovementHelper.isDownwardBubbleColumn(ch)
                                && (cf.canBeReplaced() || MovementHelper.isWater(cf))
                                && (ch.canBeReplaced() || MovementHelper.isWater(ch))) {
                            escapeSide = cand;
                            break;
                        }
                    }
                    if (escapeSide != null) {
                        Rotation aim = RotationUtils.calcRotationFromVec3d(
                                ctx.playerHead(), Vec3.atCenterOf(escapeSide.above()), ctx.playerRotations());
                        baritone.getLookBehavior().updateTarget(aim, true, true);
                        if (baritone.getInputOverrideHandler() != null) {
                            baritone.getInputOverrideHandler().setInputForceState(Input.MOVE_FORWARD, true);
                            baritone.getInputOverrideHandler().setInputForceState(Input.SPRINT, true);
                            if (bsi.get0(feet.below()).is(Blocks.MAGMA_BLOCK)) {
                                baritone.getInputOverrideHandler().setInputForceState(Input.SNEAK, true);
                            }
                        }
                    } else if (baritone.getInputOverrideHandler() != null) {
                        baritone.getInputOverrideHandler().setInputForceState(Input.MOVE_FORWARD, true);
                        baritone.getInputOverrideHandler().setInputForceState(Input.JUMP, true);
                    }
                } else if (ceilState.canBeReplaced() || MovementHelper.isWater(ceilState)) {
                    // Open water or air above head -> swim straight up to breathe!
                    if (baritone.getInputOverrideHandler() != null) {
                        baritone.getInputOverrideHandler().setInputForceState(Input.JUMP, true);
                    }
                } else {
                    // Trapped under a solid aquifer/ice ceiling: look for a nearby horizontal air pocket first,
                    // otherwise mine the ceiling block while grounded (avoiding 25x off-ground submerged penalty!).
                    BlockPos airPocket = null;
                    for (int r = 1; r <= 3 && airPocket == null; r++) {
                        int[][] dirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
                        for (int[] d : dirs) {
                            BlockPos cand = feet.offset(d[0] * r, 1, d[1] * r);
                            if (bsi.get0(cand).isAir() && bsi.get0(cand.below()).getFluidState().isEmpty()
                                    || (bsi.get0(cand).isAir() && MovementHelper.isWater(bsi.get0(cand.below())))) {
                                airPocket = cand;
                                break;
                            }
                        }
                    }
                    if (airPocket != null) {
                        Rotation aim = RotationUtils.calcRotationFromVec3d(
                                ctx.playerHead(), Vec3.atCenterOf(airPocket), ctx.playerRotations());
                        baritone.getLookBehavior().updateTarget(aim, true, true);
                        if (baritone.getInputOverrideHandler() != null) {
                            baritone.getInputOverrideHandler().setInputForceState(Input.MOVE_FORWARD, true);
                            baritone.getInputOverrideHandler().setInputForceState(Input.JUMP, true);
                        }
                    } else {
                        BlockPos ceilPos = feet.above(2);
                        boolean safeCeil = ceilState.getBlock() != Blocks.BEDROCK
                                && !bsi.get0(ceilPos.above()).is(Blocks.LAVA)
                                && !MovementHelper.isWater(bsi.get0(ceilPos.above()));
                        if (safeCeil) {
                            MovementHelper.switchToBestToolFor(ctx, ceilState);
                            Rotation aim = RotationUtils.calcRotationFromVec3d(
                                    ctx.playerHead(), Vec3.atCenterOf(ceilPos), ctx.playerRotations());
                            baritone.getLookBehavior().updateTarget(aim, true, true);
                            if (baritone.getInputOverrideHandler() != null) {
                                // Only jump if floating; standing on solid floor avoids 5x off-ground break penalty!
                                baritone.getInputOverrideHandler().setInputForceState(Input.JUMP, !ctx.player().onGround());
                                if (ctx.isLookingAt(ceilPos) || LookBehavior.isWithinTolerance(ctx.playerRotations(), aim, 16.0f)) {
                                    baritone.getInputOverrideHandler().setInputForceState(Input.CLICK_LEFT, true);
                                }
                            }
                        } else if (baritone.getInputOverrideHandler() != null) {
                            // 1-block ceiling under deeper water: swim sideways searching for open ceiling
                            baritone.getInputOverrideHandler().setInputForceState(Input.MOVE_FORWARD, true);
                            baritone.getInputOverrideHandler().setInputForceState(Input.JUMP, true);
                        }
                    }
                }
                escapingDrowning = true;
                return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
            }
        }
        releaseDrowningEscape();
        // Universal escape from powder snow (freezing), mineshaft cobwebs, and standing inside fire/lit campfire!
        if (ctx != null && ctx.player() != null && ctx.world() != null) {
            BlockStateInterface bsi = baritone.bsi != null ? baritone.bsi : new BlockStateInterface(ctx);
            boolean inPowder = ctx.player().isInPowderSnow || ctx.player().getTicksFrozen() > 40;
            BlockPos hazardPos = findImmediateHazardBlock(ctx, bsi, inPowder);
            if (hazardPos != null) {
                WorkstationSession.safeCloseMenu(ctx, ctx.playerController());
                releaseRetreatShield();
                if (baritone.getPathingBehavior().getCurrent() != null) {
                    baritone.getPathingBehavior().secretInternalSegmentCancel();
                }
                if (baritone.getInputOverrideHandler() != null) {
                    baritone.getInputOverrideHandler().clearAllKeys();
                }
                BlockState hState = bsi.get0(hazardPos);
                MovementHelper.switchToBestToolFor(ctx, hState);
                Rotation aim = RotationUtils.calcRotationFromVec3d(
                        ctx.playerHead(), Vec3.atCenterOf(hazardPos), ctx.playerRotations());
                baritone.getLookBehavior().updateTarget(aim, true, true);
                if (baritone.getInputOverrideHandler() != null) {
                    if (ctx.isLookingAt(hazardPos) || LookBehavior.isWithinTolerance(ctx.playerRotations(), aim, 18.0f)) {
                        baritone.getInputOverrideHandler().setInputForceState(Input.CLICK_LEFT, true);
                    }
                    if (hState.getBlock() == Blocks.POWDER_SNOW) {
                        baritone.getInputOverrideHandler().setInputForceState(Input.JUMP, true);
                    }
                }
                escapingHazardBlock = true;
                return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
            }
        }
        releaseHazardBlockEscape();
        if (needsSegmentCleanup) {
            releaseRetreatShield();
            if (!isSafeToCancel) {
                return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
            }
            needsSegmentCleanup = false;
            baritone.getPathingBehavior().cancelSegmentIfSafe();
            return new PathingCommand(null, PathingCommandType.DEFER);
        }
        if (!Baritone.settings().humanMode.value || !Baritone.settings().humanAutoRetreat.value) {
            retreating = false;
            releaseRetreatShield();
            needsSegmentCleanup = true;
            return new PathingCommand(null, PathingCommandType.DEFER);
        }
        List<ThreatSample> threats = collectPerceivedThreats();
        Optional<BlockPos[]> avoid = evaluateRetreatThreats(
                threats,
                ctx.player().getHealth(),
                ctx.player().getMaxHealth(),
                computeEffectiveRetreatThreshold(),
                retreating
        );
        if (avoid.isEmpty() || (calcFailed && retreatTicks > 40)) {
            if (calcFailed && retreatTicks > 40 && ctx.world() != null) {
                calcFailedCooldownUntilTick = ctx.world().getGameTime() + 100L;
            }
            retreating = false;
            retreatTicks = 0;
            releaseRetreatShield();
            baritone.getPathingBehavior().cancelSegmentIfSafe();
            return new PathingCommand(null, PathingCommandType.DEFER);
        }
        if (!retreating) {
            WorkstationSession.safeCloseMenu(ctx, ctx.playerController());
        }
        retreating = true;
        retreatTicks++;
        // Never drown while fleeing a mob in water: always swim upward when air gets low
        if (ctx.player().isUnderWater() && ctx.player().getAirSupply() < ctx.player().getMaxAirSupply() * 0.65) {
            baritone.getInputOverrideHandler().setInputForceState(Input.JUMP, true);
        }
        // Check for an acute close-range swelling Creeper FIRST (sorted by detonation urgency, powered-aware!)
        // so an exploding Creeper right next to us ALWAYS takes priority over a distant Skeleton aiming!
        Creeper closeSwellingCreeper = findClosestSwellingCreeper(12.5);
        if (closeSwellingCreeper != null) {
            boolean hard = ctx.world() != null && ctx.world().getDifficulty() == Difficulty.HARD;
            double cDist = Math.sqrt(closeSwellingCreeper.distanceToSqr(ctx.player()));
            boolean powered = closeSwellingCreeper.isPowered();
            double maxBlastCheck = powered ? 12.0 : (hard ? 6.5 : 6.0);
            if (cDist <= maxBlastCheck) {
                float swell = closeSwellingCreeper.getSwelling(0.0f);
                // Falling Creepers get instant fuse bonus on the server without syncing swell to clients!
                boolean fallingDrop = closeSwellingCreeper.getDeltaMovement().y < -0.25
                        && closeSwellingCreeper.getY() > ctx.player().getY() + 1.0;
                float effectiveSwell = fallingDrop ? Math.max(swell, 0.85f) : swell;
                boolean hasShield = WeaponSelector.isShield(ctx.player().getOffhandItem())
                        && !ctx.player().getCooldowns().isOnCooldown(ctx.player().getOffhandItem());
                double shieldDist = powered ? 11.5 : (hard ? 6.0 : 5.2);
                float shieldSwell = hard ? 0.35f : 0.42f;
                if (hasShield && cDist <= shieldDist && effectiveSwell >= shieldSwell) {
                    Rotation face = BallisticsSolver.calcDirectAim(ctx.playerHead(), closeSwellingCreeper.getBoundingBox().getCenter());
                    baritone.getLookBehavior().updateTarget(face, true, true);
                    CombatExecutor.selectNonConflictingMainHandForOffhandShield(ctx.player());
                    if (baritone != null && baritone.getInputOverrideHandler() != null) {
                        baritone.getInputOverrideHandler().setInputForceState(Input.CLICK_LEFT, false);
                        baritone.getInputOverrideHandler().getBlockBreakHelper().stopBreakingBlock();
                    }
                    ctx.playerController().resetBlockRemoving();
                    if (ctx.player().isUsingItem() && !WeaponSelector.isShield(ctx.player().getUseItem())) {
                        ctx.playerController().releaseUsingItem(ctx.player());
                    }
                    if (!ctx.player().isUsingItem()) {
                        ctx.playerController().processRightClick(ctx.player(), ctx.world(), InteractionHand.OFF_HAND);
                    }
                    Minecraft mc = ctx.minecraft();
                    if (mc != null && mc.options != null) {
                        mc.options.keyUse.setDown(true);
                        holdingShieldKey = true;
                    }
                    return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
                }
                boolean pathStepsIntoCreeper = activePathStepsCloserTo(baritone, ctx, closeSwellingCreeper.position());
                if (shouldTriggerUnshieldedCreeperBlastShield(
                        hasShield, ctx.player().getHealth(), cDist, effectiveSwell, pathStepsIntoCreeper)) {
                    if (tryPlaceCreeperBlastShield(baritone, ctx, closeSwellingCreeper)) {
                        forcingBackpedal = true;
                        return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
                    }
                    if (pathStepsIntoCreeper) {
                        // Never walk closer to an exploding Creeper even if out of throwaway blocks!
                        Rotation face = BallisticsSolver.calcDirectAim(ctx.playerHead(), closeSwellingCreeper.getBoundingBox().getCenter());
                        baritone.getLookBehavior().updateTarget(face, true, true);
                        baritone.getInputOverrideHandler().setInputForceState(Input.MOVE_FORWARD, false);
                        baritone.getInputOverrideHandler().setInputForceState(Input.SPRINT, false);
                        BlockStateInterface bsiCheck = baritone.bsi != null ? baritone.bsi : new BlockStateInterface(ctx);
                        if (isSafeBackpedalPos(ctx, bsiCheck)) {
                            baritone.getInputOverrideHandler().setInputForceState(Input.MOVE_BACK, true);
                            forcingBackpedal = true;
                        }
                        return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
                    }
                }
            }
        }
        if (closeSwellingCreeper == null && tickRetreatProjectileShield()) {
            // Hold shield facing incoming arrow/shooter, or perpendicular-dodge when shieldless!
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        // Underground ranged cover-wall plug when SafetyRetreat runs directly (e.g. autoCombat=false):
        // drop 1-2 solid blocks between us and a close exposed Skeleton between shots!
        boolean undergroundNow = ctx.world() != null && !ctx.world().canSeeSky(ctx.playerFeet());
        if (undergroundNow && closeSwellingCreeper == null && ctx.player().getHealth() <= Math.max(10.0f, computeEffectiveRetreatThreshold())) {
            Vec3 nearestShooter = null;
            double bestShooterDist = 16.0;
            double nearestMelee = Double.POSITIVE_INFINITY;
            Vec3 eyeNow = ctx.playerHead();
            for (Entity e : ctx.entities()) {
                if (!(e instanceof net.minecraft.world.entity.LivingEntity liv) || !isHostileThreat(liv)) {
                    continue;
                }
                double d = Math.sqrt(liv.distanceToSqr(ctx.player()));
                if (liv instanceof net.minecraft.world.entity.monster.skeleton.AbstractSkeleton
                        || liv instanceof net.minecraft.world.entity.monster.illager.Pillager) {
                    if (d >= 1.6 && d < bestShooterDist
                            && HumanVision.hasLineOfSight(ctx.world(), ctx.player(), eyeNow, liv.getEyePosition(), null)) {
                        bestShooterDist = d;
                        nearestShooter = liv.position();
                    }
                } else if (!(liv instanceof Creeper) && d < nearestMelee) {
                    nearestMelee = d;
                }
            }
            if (nearestShooter != null
                    && CombatProcess.shouldPlaceUndergroundRangedCover(
                            true, false, Math.min(10.0f, ctx.player().getHealth()), bestShooterDist, nearestMelee)
                    && tryPlaceRangedCoverWall(baritone, ctx, nearestShooter)) {
                return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
            }
        }
        // Prefer dry land escape routes over diving into deep rivers/oceans where the player slows down & drowns.
        // Keep EXACT coordinates for close / high-weight threats (Creepers, Wardens) so 4x4 grid rounding never
        // shifts an exploding Creeper 3-4 blocks away; quantize only distant ordinary mobs to reduce repath churn.
        BlockPos[] avoidPositions = resolveRetreatPositions(threats);
        boolean urgentClose = closeSwellingCreeper != null;
        if (!urgentClose) {
            for (ThreatSample t : threats) {
                if (t.distSq < 36.0) {
                    urgentClose = true;
                    break;
                }
            }
        }
        double goalDist = resolveRetreatGoalDistance(closeSwellingCreeper != null);
        boolean atCachedRetreat = cachedRetreatGoal != null && cachedRetreatGoal.isInGoal(ctx.playerFeet());
        int refreshTicks = closeSwellingCreeper != null ? 10 : 36;
        if (cachedRetreatGoal == null || calcFailed || atCachedRetreat || ++cachedRetreatGoalAge >= refreshTicks) {
            cachedRetreatGoal = new GoalRunAway(goalDist, avoidPositions);
            cachedRetreatGoalAge = 0;
        }
        boolean allowTunnelEscape = closeSwellingCreeper != null && calcFailed;
        final boolean undergroundRetreat = ctx.world() != null && !ctx.world().canSeeSky(ctx.playerFeet());
        return new PathingCommandContext(
                cachedRetreatGoal,
                PathingCommandType.REVALIDATE_GOAL_AND_PATH,
                () -> {
                    NaturalTerrainCalculationContext cc = new NaturalTerrainCalculationContext(baritone, allowTunnelEscape, java.util.Collections.emptySet());
                    cc.maxFallHeightNoWater = CombatProcess.computeRetreatMaxFallHeight(undergroundRetreat, cc.maxFallHeightNoWater);
                    cc.walkOnWaterOnePenalty = Math.max(cc.walkOnWaterOnePenalty, 40.0);
                    cc.waterWalkSpeed = Math.max(cc.waterWalkSpeed, 30.0);
                    return cc;
                }
        );
    }

    private Creeper findClosestSwellingCreeper(double maxRange) {
        if (ctx == null || ctx.player() == null) {
            return null;
        }
        Creeper best = null;
        double bestUrgency = Double.NEGATIVE_INFINITY;
        for (Entity e : ctx.entities()) {
            if (e instanceof Creeper c && c.isAlive()
                    && (c.getSwellDir() > 0 || c.isIgnited() || c.getSwelling(0.0f) >= 0.15f)) {
                double dist = Math.sqrt(c.distanceToSqr(ctx.player()));
                double effectiveMax = c.isPowered() ? Math.max(maxRange, 12.5) : Math.min(maxRange, 7.0);
                if (dist <= effectiveMax) {
                    double urgency = c.getSwelling(0.0f) * 2.0 + (c.isPowered() ? 1.0 : 0.0) - dist * 0.15;
                    if (urgency > bestUrgency) {
                        bestUrgency = urgency;
                        best = c;
                    }
                }
            }
        }
        return best;
    }

    public static BlockPos[] resolveRetreatPositions(List<ThreatSample> threats) {
        BlockPos[] out = new BlockPos[threats.size()];
        for (int i = 0; i < threats.size(); i++) {
            ThreatSample t = threats.get(i);
            BlockPos p = t.pos;
            if (t.distSq <= 64.0 || t.weight >= 2.0) {
                out[i] = p;
            } else {
                out[i] = new BlockPos((p.getX() >> 2) << 2, (p.getY() >> 2) << 2, (p.getZ() >> 2) << 2);
            }
        }
        return out;
    }

    private List<ThreatSample> collectPerceivedThreats() {
        long now = ctx.world().getGameTime();
        if (cachedThreatTick == now) {
            return cachedThreats;
        }
        List<ThreatSample> result = new ArrayList<>();
        Vec3 eye = ctx.playerHead();
        BetterBlockPos feet = ctx.playerFeet();
        boolean recentlyHurt = ctx.player().hurtTime > 0;
        boolean hasNightVision = ctx.player().hasEffect(MobEffects.NIGHT_VISION);
        double fov = Baritone.settings().humanVisionFovDeg.value;
        int minLight = Baritone.settings().humanVisionMinLight.value;
        int reactionDelay = Baritone.settings().humanReactionDelayTicks.value;

        boolean shelteredInFoxhole = baritone.getDiamondLoopProcess() != null
                && baritone.getDiamondLoopProcess().isShelteredInNightFoxhole();
        double scanRadius = computeThreatScanRadius(retreating);
        double scanRadiusSq = scanRadius * scanRadius;
        for (Entity entity : ctx.entities()) {
            if (!isHostileThreat(entity)) {
                continue;
            }
            double distSq = entity.distanceToSqr(ctx.player());
            if (distSq > scanRadiusSq) {
                continue;
            }
            if (shelteredInFoxhole) {
                Vec3 center = entity.getBoundingBox().getCenter();
                boolean losNow = HumanVision.hasLineOfSight(ctx.world(), ctx.player(), eye, center, null);
                if (shouldIgnoreThreatWhileShelteredInFoxhole(true, losNow, Math.sqrt(distSq))) {
                    continue;
                }
            }
            boolean unkillable = entity instanceof Warden || entity instanceof Creaking;
            boolean immediate = distSq <= IMMEDIATE_AWARENESS_DIST * IMMEDIATE_AWARENESS_DIST
                    || recentlyHurt
                    || unkillable;
            long rememberedAt = rememberedThreats.get(entity.getId());
            boolean remembered = rememberedAt != Long.MIN_VALUE && (now - rememberedAt) <= THREAT_MEMORY_TICKS;
            if (!immediate) {
                boolean seenNow = false;
                BlockPos ePos = entity.blockPosition();
                int blockLight = ctx.world().getBrightness(LightLayer.BLOCK, ePos);
                int skyLight = ctx.world().getBrightness(LightLayer.SKY, ePos);
                if (HumanVision.isLightSufficient(blockLight, skyLight, hasNightVision, false, minLight)) {
                    Vec3 center = entity.getBoundingBox().getCenter();
                    if (HumanVision.isWithinFov(ctx.playerRotations(), eye, center, fov, 75.0)
                            && HumanVision.hasLineOfSight(ctx.world(), ctx.player(), eye, center, null)
                            && vision.observeAndCheckReacted(entity.getId(), now, reactionDelay)) {
                        seenNow = true;
                    }
                }
                if (seenNow) {
                    rememberedThreats.put(entity.getId(), now);
                } else if (!remembered) {
                    continue;
                }
            } else {
                rememberedThreats.put(entity.getId(), now);
            }
            double weight = unkillable ? 10.0 : ((entity instanceof Creeper) ? 2.5 : 1.0);
            result.add(new ThreatSample(entity.blockPosition(), distSq, weight));
        }
        vision.pruneStale(now, 80L);
        pruneRememberedThreats(now);
        cachedThreatTick = now;
        cachedThreats = result;
        return result;
    }

    private boolean shouldDeferToActiveCombatDefense() {
        boolean combatDefense = baritone != null
                && baritone.getCombatProcess() != null
                && baritone.getCombatProcess().isSelfDefenseActive();
        if (!combatDefense) {
            return false;
        }
        boolean hasUnkillable = false;
        boolean hasUnshieldedCreeper = false;
        boolean hasCloseFastOrMeleeChaser = false;
        ItemStack offhandItem = ctx.player().getOffhandItem();
        ItemStack mainHandItem = ctx.player().getMainHandItem();
        boolean shieldOnCooldown = ctx.player().getCooldowns().isOnCooldown(new ItemStack(Items.SHIELD))
                || (WeaponSelector.isShield(offhandItem) && ctx.player().getCooldowns().isOnCooldown(offhandItem))
                || (WeaponSelector.isShield(mainHandItem) && ctx.player().getCooldowns().isOnCooldown(mainHandItem));
        boolean holdingShield = !shieldOnCooldown
                && (WeaponSelector.isShield(offhandItem) || WeaponSelector.isShield(mainHandItem));
        boolean cannotSprint = ctx.player().getFoodData().getFoodLevel() <= 6;
        for (Entity e : ctx.entities()) {
            if (!e.isAlive()) {
                continue;
            }
            double distSq = e.distanceToSqr(ctx.player());
            double creeperRadius = (e instanceof Creeper c && c.isPowered()) ? 12.0 : (retreating ? 7.5 : 4.5);
            double creeperRadiusSq = creeperRadius * creeperRadius;
            if ((e instanceof Warden || e instanceof Creaking) && distSq <= 16.0 * 16.0) {
                hasUnkillable = true;
            } else if (e instanceof Creeper c && distSq <= creeperRadiusSq
                    && (c.getSwellDir() > 0 || c.isIgnited() || c.getSwelling(0.0f) > 0.25f)
                    && !holdingShield) {
                hasUnshieldedCreeper = true;
            } else if (isHostileThreat(e) && !(e instanceof Creeper)) {
                boolean isRangedMob = e instanceof net.minecraft.world.entity.monster.skeleton.AbstractSkeleton
                        || e instanceof net.minecraft.world.entity.monster.illager.Pillager
                        || e instanceof net.minecraft.world.entity.monster.Witch;
                if (!isRangedMob) {
                    // When sprint is disabled (food <= 6), you CANNOT outrun Husks/Zombies/Spiders —
                    // always defer to CombatProcess within 5.5m so Sword knockback defends us instead
                    // of turning our back and slow-walking into lethal hits!
                    double deferDistSq = cannotSprint ? (5.5 * 5.5) : (3.6 * 3.6);
                    if (distSq <= deferDistSq
                            || (((e instanceof Mob m && m.isBaby()) || e instanceof Spider) && distSq <= 4.5 * 4.5)) {
                        hasCloseFastOrMeleeChaser = true;
                    }
                }
            }
        }
        if (shouldYieldToCombatDefense(
                true,
                ctx.player().getHealth(),
                computeEffectiveRetreatThreshold(),
                hasUnkillable,
                hasUnshieldedCreeper
        )) {
            return true;
        }
        // Even at low health, NEVER starve CombatProcess when facing a close fast chaser (baby zombie / spider)
        // that cannot be outrun, when underground (where CombatProcess owns tunnel cover plugging, cave cover
        // holding, and Spear/Skeleton shield coordination without shield-dropping handoffs!), OR when
        // CombatProcess has combatAutoEat + safe food to retreat and heal!
        boolean underground = ctx.world() != null && !ctx.world().canSeeSky(ctx.playerFeet());
        if (!hasUnkillable && !hasUnshieldedCreeper) {
            if (hasCloseFastOrMeleeChaser || underground) {
                return true;
            }
            if (Baritone.settings().combatAutoEat.value
                    && AutoEatProcess.selectBestFoodSlot(
                            ctx.player().getInventory().getNonEquipmentItems(),
                            ctx.player().getOffhandItem(),
                            ctx.player().getFoodData().getFoodLevel(),
                            ctx.player().getHealth()) != -1) {
                return true;
            }
        }
        return false;
    }

    private void pruneRememberedThreats(long now) {
        if (rememberedThreats.isEmpty()) {
            return;
        }
        rememberedThreats.long2LongEntrySet().removeIf(e -> (now - e.getLongValue()) > THREAT_MEMORY_TICKS);
    }

    private boolean isHostileThreat(Entity entity) {
        if (!(entity instanceof Enemy) || !entity.isAlive()) {
            return false;
        }
        if (entity instanceof Slime slime && !(entity instanceof MagmaCube) && slime.isTiny()) {
            return false;
        }
        if (entity instanceof Spider && !(entity instanceof CaveSpider)
                && entity.getLightLevelDependentMagicValue() >= 0.5f
                && (!(entity instanceof Mob mob) || !mob.isAggressive())) {
            return false;
        }
        if (entity instanceof Piglin piglin) {
            if (piglin.isBaby()) {
                return false;
            }
            if (ctx != null && ThreatAssessor.isWearingPiglinSafeArmor(ctx.player())
                    && (piglin.getTarget() == null || ctx.player() == null || piglin.getTarget().getId() != ctx.player().getId())) {
                return false;
            }
        }
        if (entity instanceof ZombifiedPiglin zp) {
            if (ctx == null || ctx.player() == null) {
                return false;
            }
            boolean targetingPlayer = (zp.getTarget() != null && zp.getTarget().getId() == ctx.player().getId())
                    || (zp.getLastHurtByMob() != null && zp.getLastHurtByMob().getId() == ctx.player().getId());
            if (!targetingPlayer) {
                return false;
            }
        }
        if (entity instanceof Enderman em && !em.isCreepy()) {
            return false;
        }
        return true;
    }

    /**
     * Returns the minimum Skeleton bow-draw ticks required to pause &amp; raise Shield during
     * SafetyRetreat: normally 6 (14t margin for 180-deg turn + 5t warm-up), tightening to 14
     * once pinned on the same tile for &gt;= 25 ticks so alternating Hard-mode Skeletons can
     * NEVER freeze us on one block for 70s until our entire 336-durability Shield shatters!
     */
    /**
     * Pure threat-scan hysteresis radius: enters retreat at 16m, tracks threats out to 20m while
     * actively retreating so stepping across 16.0m never 1-tick oscillates with the primary worker!
     */
    public static double computeThreatScanRadius(boolean retreating) {
        return retreating ? 20.0 : 16.0;
    }

    public static int computeRetreatShieldMinDrawTicks(int pinnedShieldTicks) {
        return computeRetreatShieldMinDrawTicks(pinnedShieldTicks, 1, Integer.MAX_VALUE);
    }

    /**
     * Pure shield-pin escalation threshold during tactical/safety retreat:
     * <ul>
     *     <li>Normally shields Skeletons early at 6 draw ticks (14t before release).</li>
     *     <li>Under staggered multi-Skeleton crossfire ({@code aimingRangedCount >= 2}) or once pinned
     *         within a 6-block radius for {@code >= 25t}, tightens to late-draw {@code 14t} (6t before
     *         release) so 70%+ of ticks sprint cleanly away at 5.6 m/s.</li>
     *     <li>If STILL pinned for {@code >= 45t} or Shield durability is critical ({@code <= 40}),
     *         returns {@link Integer#MAX_VALUE} to disable pre-aim shielding completely (shielding ONLY
     *         actual airborne arrows via {@code projThreat}) so a firing squad can NEVER freeze the
     *         player in place until a 336-durability Shield shatters to 0!</li>
     * </ul>
     */
    public static int computeRetreatShieldMinDrawTicks(
            int pinnedShieldTicks,
            int aimingRangedCount,
            int shieldRemainingDurability
    ) {
        if (pinnedShieldTicks >= 45
                || (shieldRemainingDurability > 0 && shieldRemainingDurability <= 40)) {
            return Integer.MAX_VALUE;
        }
        if (pinnedShieldTicks >= 25 || aimingRangedCount >= 2) {
            return 14;
        }
        return 6;
    }

    private boolean tickRetreatProjectileShield() {
        if (ctx == null || ctx.player() == null || ctx.world() == null) {
            releaseRetreatShield();
            return false;
        }
        BlockPos feetNow = ctx.playerFeet();
        if (shieldPinnedPos == null || feetNow.distSqr(shieldPinnedPos) > 36) {
            shieldPinnedPos = feetNow;
            shieldPinnedTicks = 0;
        }
        ItemStack offhand = ctx.player().getOffhandItem();
        boolean usableOffhandShield = WeaponSelector.isShield(offhand)
                && !ctx.player().getCooldowns().isOnCooldown(offhand);
        int shieldRemDur = usableOffhandShield && offhand.isDamageableItem()
                ? Math.max(1, offhand.getMaxDamage() - offhand.getDamageValue())
                : Integer.MAX_VALUE;
        Vec3 torso = ctx.player().getBoundingBox().getCenter();
        Vec3 eye = ctx.playerHead();
        int aimingRangedCount = 0;
        for (Entity e : ctx.entities()) {
            if (e instanceof net.minecraft.world.entity.LivingEntity living
                    && isHostileThreat(living)
                    && ThreatAssessor.isAimingRangedAttack(living)
                    && living.distanceToSqr(ctx.player()) <= 22.0 * 22.0) {
                aimingRangedCount++;
            }
        }
        int minSkeletonDraw = computeRetreatShieldMinDrawTicks(shieldPinnedTicks, aimingRangedCount, shieldRemDur);

        ProjectileThreat.Assessment urgentProj = null;
        for (Entity e : ctx.entities()) {
            Optional<ProjectileThreat.ProjectileSnapshot> snap = ProjectileThreat.fromEntity(e, ctx.player());
            if (snap.isEmpty()) {
                continue;
            }
            ProjectileThreat.Assessment a = ProjectileThreat.evaluate(snap.get(), torso, 3.0, false, usableOffhandShield);
            boolean relevant = usableOffhandShield
                    ? (a.action == ProjectileThreat.Action.SHIELD && a.ticksToImpact <= 14.0)
                    : (a.action == ProjectileThreat.Action.SIDESTEP && a.ticksToImpact <= 14.0);
            if (relevant && (urgentProj == null || a.ticksToImpact < urgentProj.ticksToImpact)) {
                urgentProj = a;
            }
        }

        // Also check aiming Skeletons / Parched / Strays / Bogged / Pillagers / Trident Drowned
        net.minecraft.world.entity.LivingEntity aimingShooter = null;
        double bestShooterDistSq = 20.0 * 20.0;
        for (Entity e : ctx.entities()) {
            if (e instanceof net.minecraft.world.entity.LivingEntity living
                    && isHostileThreat(living)
                    && ThreatAssessor.isAimingRangedAttack(living)) {
                double dSq = living.distanceToSqr(ctx.player());
                if (dSq >= bestShooterDistSq) {
                    continue;
                }
                boolean isSkel = living instanceof net.minecraft.world.entity.monster.skeleton.AbstractSkeleton;
                int drawTicks = isSkel && living.isUsingItem() ? living.getTicksUsingItem() : 0;
                if (usableOffhandShield) {
                    boolean contPose = CombatProcess.isContinuousPoseRangedMob(living);
                    if (!CombatProcess.shouldPreAimRetreatShield(
                            isSkel, contPose, drawTicks, minSkeletonDraw, Math.sqrt(dSq),
                            shieldPinnedTicks, shieldRemDur, ctx.player().getHealth())) {
                        continue;
                    }
                } else if (!CombatProcess.shouldPreAimShieldlessDodge(isSkel, drawTicks)) {
                    continue;
                }
                if (HumanVision.hasLineOfSight(ctx.world(), ctx.player(), eye, living.getEyePosition(), null)) {
                    bestShooterDistSq = dSq;
                    aimingShooter = living;
                }
            }
        }

        if (usableOffhandShield) {
            Vec3 shieldFaceTarget = urgentProj != null
                    ? urgentProj.projectilePos
                    : (aimingShooter != null ? aimingShooter.getBoundingBox().getCenter() : null);
            if (shieldFaceTarget != null) {
                shieldPinnedTicks++;
                Rotation face = BallisticsSolver.calcDirectAim(eye, shieldFaceTarget);
                baritone.getLookBehavior().updateTarget(face, true, true);
                CombatExecutor.selectNonConflictingMainHandForOffhandShield(ctx.player());
                if (baritone != null && baritone.getInputOverrideHandler() != null) {
                    baritone.getInputOverrideHandler().setInputForceState(Input.CLICK_LEFT, false);
                    baritone.getInputOverrideHandler().getBlockBreakHelper().stopBreakingBlock();
                }
                ctx.playerController().resetBlockRemoving();
                if (ctx.player().isUsingItem() && !WeaponSelector.isShield(ctx.player().getUseItem())) {
                    ctx.playerController().releaseUsingItem(ctx.player());
                }
                if (!ctx.player().isUsingItem()) {
                    ctx.playerController().processRightClick(ctx.player(), ctx.world(), InteractionHand.OFF_HAND);
                }
                Minecraft mc = ctx.minecraft();
                if (mc != null && mc.options != null) {
                    mc.options.keyUse.setDown(true);
                    holdingShieldKey = true;
                }
                // Actively backpedal AWAY at 1.3 m/s while holding Shield UP facing the shooter
                // (never stand rooted on one single tile taking 50 arrows until the Shield shatters!).
                BlockStateInterface bsiBack = baritone.bsi != null ? baritone.bsi : new BlockStateInterface(ctx);
                if (baritone != null && baritone.getInputOverrideHandler() != null && isSafeBackpedalPos(ctx, bsiBack)) {
                    baritone.getInputOverrideHandler().setInputForceState(Input.MOVE_BACK, true);
                    forcingBackpedal = true;
                }
                return true;
            }
            releaseRetreatShield();
            return false;
        }

        releaseRetreatShield();
        // Shieldless ranged evasion: ONLY burst diagonally perpendicular during the actual shot-release
        // window (airborne arrow OR Skeleton bow draw >= 13t) so the other 27+ ticks per shot cycle let
        // GoalRunAway climb dunes & escape 100% straight away instead of oscillating in place at food <= 6!
        Vec3 threatOrigin = null;
        if (urgentProj != null) {
            threatOrigin = urgentProj.projectilePos;
        } else if (aimingShooter != null) {
            boolean isSkel = aimingShooter instanceof net.minecraft.world.entity.monster.skeleton.AbstractSkeleton;
            int drawTicks = isSkel && aimingShooter.isUsingItem() ? aimingShooter.getTicksUsingItem() : 0;
            if (CombatProcess.shouldPreAimShieldlessDodge(isSkel, drawTicks)) {
                threatOrigin = aimingShooter.position();
            }
        }
        if (threatOrigin == null || ctx.player().isInWater() || ctx.player().isInLava()) {
            return false;
        }
        BlockStateInterface bsi = baritone.bsi != null ? baritone.bsi : new BlockStateInterface(ctx);
        double awayX = ctx.player().getX() - threatOrigin.x;
        double awayZ = ctx.player().getZ() - threatOrigin.z;
        long now = ctx.world().getGameTime();
        if (now - dodgeSideFlipTick >= 75L) {
            dodgeSideSign = -dodgeSideSign;
            dodgeSideFlipTick = now;
        }
        double[] dodge = computeRangedDodgeVector(awayX, awayZ, dodgeSideSign);
        if (!isSafeHorizontalStep(ctx, bsi, dodge[0], dodge[1])) {
            dodgeSideSign = -dodgeSideSign;
            dodgeSideFlipTick = now;
            dodge = computeRangedDodgeVector(awayX, awayZ, dodgeSideSign);
            if (!isSafeHorizontalStep(ctx, bsi, dodge[0], dodge[1])) {
                // Backed against a cave wall where diagonal-away hits stone: fall back to pure 90-deg lateral strafe!
                dodge = computePurePerpDodgeVector(awayX, awayZ, dodgeSideSign);
                if (!isSafeHorizontalStep(ctx, bsi, dodge[0], dodge[1])) {
                    dodgeSideSign = -dodgeSideSign;
                    dodgeSideFlipTick = now;
                    dodge = computePurePerpDodgeVector(awayX, awayZ, dodgeSideSign);
                    if (!isSafeHorizontalStep(ctx, bsi, dodge[0], dodge[1])) {
                        return false;
                    }
                }
            }
        }
        Vec3 lookDest = ctx.playerHead().add(dodge[0] * 6.0, 0.0, dodge[1] * 6.0);
        Rotation dodgeRot = RotationUtils.calcRotationFromVec3d(eye, lookDest, ctx.playerRotations());
        baritone.getLookBehavior().updateTarget(dodgeRot, true, true);
        if (baritone.getInputOverrideHandler() != null) {
            baritone.getInputOverrideHandler().clearAllKeys();
            baritone.getInputOverrideHandler().setInputForceState(Input.MOVE_FORWARD, true);
            if (ctx.player().getFoodData().getFoodLevel() > 6) {
                baritone.getInputOverrideHandler().setInputForceState(Input.SPRINT, true);
            }
            BlockPos stepAhead = BlockPos.containing(
                    ctx.player().getX() + dodge[0] * 0.9,
                    ctx.player().getY(),
                    ctx.player().getZ() + dodge[1] * 0.9
            );
            if (!bsi.get0(stepAhead).canBeReplaced()
                    && bsi.get0(stepAhead.above()).canBeReplaced()
                    && bsi.get0(stepAhead.above(2)).canBeReplaced()) {
                baritone.getInputOverrideHandler().setInputForceState(Input.JUMP, true);
            }
        }
        forcingRangedDodge = true;
        return true;
    }

    private void releaseRetreatShield() {
        if (!holdingShieldKey) {
            return;
        }
        holdingShieldKey = false;
        if (ctx != null) {
            Minecraft mc = ctx.minecraft();
            if (mc != null && mc.options != null) {
                mc.options.keyUse.setDown(false);
            }
            if (ctx.player() != null && ctx.player().isUsingItem() && ctx.playerController() != null) {
                ctx.playerController().releaseUsingItem(ctx.player());
            }
        }
    }

    @Override
    public void onTick(TickEvent event) {
        if (event.getType() != TickEvent.Type.IN || !holdingShieldKey) {
            return;
        }
        if (ctx == null || ctx.player() == null || ctx.world() == null || ctx.player().isDeadOrDying()) {
            releaseRetreatShield();
            return;
        }
        if (baritone != null) {
            var inControl = baritone.getPathingControlManager().mostRecentInControl().orElse(null);
            if (inControl != null && inControl != this) {
                boolean combatOwnsUse = inControl == baritone.getCombatProcess()
                        && baritone.getCombatProcess().isHoldingUseInput();
                if (combatOwnsUse) {
                    holdingShieldKey = false;
                } else {
                    releaseRetreatShield();
                }
            }
        }
    }

    @Override
    public void onWorldEvent(WorldEvent event) {
        calcFailedCooldownUntilTick = 0L;
        lastLavaEscapeTick = Long.MIN_VALUE;
        cachedThreatTick = Long.MIN_VALUE;
        cachedThreats = List.of();
        onLostControl();
    }

    @Override
    public void onLostControl() {
        retreating = false;
        retreatTicks = 0;
        needsSegmentCleanup = false;
        if (forcingBackpedal && baritone != null && baritone.getInputOverrideHandler() != null) {
            baritone.getInputOverrideHandler().setInputForceState(Input.MOVE_BACK, false);
        }
        forcingBackpedal = false;
        shieldPinnedPos = null;
        shieldPinnedTicks = 0;
        releaseRangedDodge();
        releaseSuffocationDig();
        releaseLavaEscape();
        releaseDrowningEscape();
        releaseHazardBlockEscape();
        releaseRetreatShield();
        vision.clear();
        rememberedThreats.clear();
        cachedThreatTick = Long.MIN_VALUE;
        cachedThreats = List.of();
        cachedRetreatGoal = null;
        cachedRetreatGoalAge = 0;
    }

    @Override
    public String displayName0() {
        if (escapingLava) {
            return "Human: Escaping Lava";
        }
        if (escapingDrowning) {
            return "Human: Escaping Drowning";
        }
        if (escapingHazardBlock) {
            return "Human: Escaping Hazard";
        }
        return diggingSuffocation ? "Human: Escaping Suffocation" : "Human: Safety Retreat";
    }
}
