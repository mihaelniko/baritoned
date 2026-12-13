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
import baritone.api.pathing.goals.GoalRunAway;
import baritone.api.process.PathingCommand;
import baritone.api.process.PathingCommandType;
import baritone.api.utils.BetterBlockPos;
import baritone.api.utils.Rotation;
import baritone.behavior.human.HumanVision;
import baritone.process.combat.BallisticsSolver;
import baritone.process.combat.ProjectileThreat;
import baritone.process.combat.WeaponSelector;
import baritone.utils.BaritoneProcessHelper;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.Enderman;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.monster.creaking.Creaking;
import net.minecraft.world.entity.monster.spider.Spider;
import net.minecraft.world.entity.monster.warden.Warden;
import net.minecraft.world.entity.monster.zombie.ZombifiedPiglin;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Temporary {@code #human} survival reflex process (priority {@code -0.1}, {@code isTemporary = true})
 * that retreats cleanly from dangerous hostile mobs when threatened or low on health, and cancels
 * its own temporary path segment before yielding back to lower-priority worker processes.
 */
public final class SafetyRetreatProcess extends BaritoneProcessHelper {

    public static final double PRIORITY = -0.1;
    private static final double IMMEDIATE_AWARENESS_DIST = 4.5;
    private static final double SAFE_RECOVERY_DIST = 14.0;
    private static final long THREAT_MEMORY_TICKS = 160L;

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

    public SafetyRetreatProcess(Baritone baritone) {
        super(baritone);
        rememberedThreats.defaultReturnValue(Long.MIN_VALUE);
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
                Baritone.settings().humanRetreatHealthThreshold.value,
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

    @Override
    public PathingCommand onTick(boolean calcFailed, boolean isSafeToCancel) {
        if (needsSegmentCleanup) {
            needsSegmentCleanup = false;
            releaseRetreatShield();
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
                Baritone.settings().humanRetreatHealthThreshold.value,
                retreating
        );
        if (avoid.isEmpty() || (calcFailed && retreatTicks > 40)) {
            retreating = false;
            retreatTicks = 0;
            releaseRetreatShield();
            baritone.getPathingBehavior().cancelSegmentIfSafe();
            return new PathingCommand(null, PathingCommandType.DEFER);
        }
        retreating = true;
        retreatTicks++;
        tickRetreatProjectileShield();
        return new PathingCommand(
                new GoalRunAway(SAFE_RECOVERY_DIST, avoid.get()),
                PathingCommandType.REVALIDATE_GOAL_AND_PATH
        );
    }

    private List<ThreatSample> collectPerceivedThreats() {
        List<ThreatSample> result = new ArrayList<>();
        long now = ctx.world().getGameTime();
        Vec3 eye = ctx.playerHead();
        BetterBlockPos feet = ctx.playerFeet();
        boolean recentlyHurt = ctx.player().hurtTime > 0;
        boolean hasNightVision = ctx.player().hasEffect(MobEffects.NIGHT_VISION);
        double fov = Baritone.settings().humanVisionFovDeg.value;
        int minLight = Baritone.settings().humanVisionMinLight.value;
        int reactionDelay = Baritone.settings().humanReactionDelayTicks.value;

        for (Entity entity : ctx.entities()) {
            if (!isHostileThreat(entity)) {
                continue;
            }
            double distSq = entity.distanceToSqr(ctx.player());
            if (distSq > 16.0 * 16.0) {
                continue;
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
        boolean holdingShield = WeaponSelector.isShield(ctx.player().getOffhandItem())
                || WeaponSelector.isShield(ctx.player().getMainHandItem());
        for (Entity e : ctx.entities()) {
            if (!e.isAlive()) {
                continue;
            }
            double distSq = e.distanceToSqr(ctx.player());
            if ((e instanceof Warden || e instanceof Creaking) && distSq <= 16.0 * 16.0) {
                hasUnkillable = true;
            } else if (e instanceof Creeper c && distSq <= 4.0 * 4.0
                    && (c.getSwellDir() > 0 || c.getSwelling(0.0f) > 0.25f)
                    && !holdingShield) {
                hasUnshieldedCreeper = true;
            }
        }
        return shouldYieldToCombatDefense(
                true,
                ctx.player().getHealth(),
                Baritone.settings().humanRetreatHealthThreshold.value,
                hasUnkillable,
                hasUnshieldedCreeper
        );
    }

    private void pruneRememberedThreats(long now) {
        if (rememberedThreats.isEmpty()) {
            return;
        }
        rememberedThreats.long2LongEntrySet().removeIf(e -> (now - e.getLongValue()) > THREAT_MEMORY_TICKS);
    }

    private static boolean isHostileThreat(Entity entity) {
        if (!(entity instanceof Enemy) || !entity.isAlive()) {
            return false;
        }
        if (entity instanceof Spider && entity.getLightLevelDependentMagicValue() >= 0.5f) {
            return false;
        }
        if (entity instanceof ZombifiedPiglin zp && zp.getLastHurtByMob() == null) {
            return false;
        }
        if (entity instanceof Enderman em && !em.isCreepy()) {
            return false;
        }
        return true;
    }

    private void tickRetreatProjectileShield() {
        if (ctx == null || ctx.player() == null || ctx.world() == null) {
            releaseRetreatShield();
            return;
        }
        ItemStack offhand = ctx.player().getOffhandItem();
        if (!WeaponSelector.isShield(offhand) || ctx.player().getCooldowns().isOnCooldown(offhand)) {
            releaseRetreatShield();
            return;
        }
        Vec3 torso = ctx.player().getBoundingBox().getCenter();
        ProjectileThreat.Assessment urgent = null;
        for (Entity e : ctx.entities()) {
            Optional<ProjectileThreat.ProjectileSnapshot> snap = ProjectileThreat.fromEntity(e, ctx.player());
            if (snap.isEmpty()) {
                continue;
            }
            ProjectileThreat.Assessment a = ProjectileThreat.evaluate(snap.get(), torso, 3.0, false, true);
            if (a.action == ProjectileThreat.Action.SHIELD && a.ticksToImpact <= 10.0) {
                if (urgent == null || a.ticksToImpact < urgent.ticksToImpact) {
                    urgent = a;
                }
            }
        }
        if (urgent != null) {
            Rotation face = BallisticsSolver.calcDirectAim(ctx.playerHead(), urgent.projectilePos);
            baritone.getLookBehavior().updateTarget(face, true, true);
            Minecraft mc = ctx.minecraft();
            if (mc != null && mc.options != null) {
                mc.options.keyUse.setDown(true);
                holdingShieldKey = true;
            }
            if (!ctx.player().isUsingItem()) {
                ctx.playerController().processRightClick(ctx.player(), ctx.world(), InteractionHand.OFF_HAND);
            }
        } else {
            releaseRetreatShield();
        }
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
    public void onLostControl() {
        retreating = false;
        retreatTicks = 0;
        needsSegmentCleanup = false;
        releaseRetreatShield();
        vision.clear();
        rememberedThreats.clear();
    }

    @Override
    public String displayName0() {
        return "Human: Safety Retreat";
    }
}
