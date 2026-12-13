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

package baritone.process.combat;

import baritone.Baritone;
import baritone.behavior.human.HumanVision;
import it.unimi.dsi.fastutil.ints.Int2LongMap;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.level.Level;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.EntityTypeTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.NeutralMob;
import net.minecraft.world.entity.TamableAnimal;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.boss.wither.WitherBoss;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.monster.Blaze;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.ElderGuardian;
import net.minecraft.world.entity.monster.Enderman;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.monster.Ghast;
import net.minecraft.world.entity.monster.Guardian;
import net.minecraft.world.entity.monster.Phantom;
import net.minecraft.world.entity.monster.Ravager;
import net.minecraft.world.entity.monster.Shulker;
import net.minecraft.world.entity.monster.Vex;
import net.minecraft.world.entity.monster.Witch;
import net.minecraft.world.entity.monster.breeze.Breeze;
import net.minecraft.world.entity.monster.creaking.Creaking;
import net.minecraft.world.entity.monster.cubemob.MagmaCube;
import net.minecraft.world.entity.monster.hoglin.Hoglin;
import net.minecraft.world.entity.monster.illager.AbstractIllager;
import net.minecraft.world.entity.monster.illager.Pillager;
import net.minecraft.world.entity.monster.illager.Vindicator;
import net.minecraft.world.entity.monster.piglin.Piglin;
import net.minecraft.world.entity.monster.piglin.PiglinBrute;
import net.minecraft.world.entity.monster.skeleton.AbstractSkeleton;
import net.minecraft.world.entity.monster.spider.CaveSpider;
import net.minecraft.world.entity.monster.spider.Spider;
import net.minecraft.world.entity.monster.warden.Warden;
import net.minecraft.world.entity.monster.zombie.Drowned;
import net.minecraft.world.entity.monster.zombie.ZombifiedPiglin;
import net.minecraft.world.entity.npc.villager.AbstractVillager;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.phys.Vec3;

import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * MC {@code 26.3}-native hostile entity classifier, neutrality guard, trait extractor,
 * and priority target scorer.
 */
public final class ThreatAssessor {

    /** Immediate proximity distance (blocks) bypassing FOV/light checks under {@code #human}. */
    public static final double IMMEDIATE_AWARENESS_DIST = 4.5;

    private ThreatAssessor() {
    }

    /**
     * Returns whether the player is currently wearing at least one piece of Piglin-safe
     * (golden) armor in MC {@code 26.3}.
     */
    public static boolean isWearingPiglinSafeArmor(Player player) {
        if (player == null) {
            return false;
        }
        return ArmorAndTotemEvaluator.isPiglinSafeArmor(player.getItemBySlot(EquipmentSlot.HEAD))
                || ArmorAndTotemEvaluator.isPiglinSafeArmor(player.getItemBySlot(EquipmentSlot.CHEST))
                || ArmorAndTotemEvaluator.isPiglinSafeArmor(player.getItemBySlot(EquipmentSlot.LEGS))
                || ArmorAndTotemEvaluator.isPiglinSafeArmor(player.getItemBySlot(EquipmentSlot.FEET));
    }

    /**
     * Pure neutrality & hostility check: determines whether {@code entity} should be treated as
     * an active PvE hostile threat in self-defense / guard / default hostile-hunt modes.
     * <p>
     * Guarantees we never provoke passive mobs, tamed pets, villagers, calm Endermen,
     * calm Zombified Piglins, daytime Spiders, or Piglins when wearing gold armor — unless
     * {@code recentlyDamagedPlayer} is {@code true}.
     */
    public static boolean isHostilePvEThreat(Entity entity, Player player, boolean recentlyDamagedPlayer) {
        if (entity == null || !entity.isAlive() || entity.isRemoved() || entity.isSpectator()) {
            return false;
        }
        if (player != null && entity.getId() == player.getId()) {
            return false;
        }
        if (entity instanceof Player || entity instanceof ArmorStand || entity instanceof AbstractVillager) {
            return false;
        }
        if (!(entity instanceof LivingEntity living)) {
            return false;
        }
        if (entity instanceof TamableAnimal tamable && tamable.isTame()) {
            return false;
        }

        // If a neutral mob directly attacked us recently, retaliate cleanly
        if (recentlyDamagedPlayer) {
            return true;
        }

        // NeutralMob check (Wolf, Bee, IronGolem, PolarBear, ZombifiedPiglin, Enderman, etc.)
        if (entity instanceof Enderman enderman) {
            return enderman.isCreepy();
        }
        if (entity instanceof ZombifiedPiglin zp) {
            return zp.isAggressive() || zp.getLastHurtByMob() != null;
        }
        if (entity instanceof Spider && !(entity instanceof CaveSpider)) {
            if (entity.getLightLevelDependentMagicValue() >= 0.5f
                    && (!(entity instanceof Mob mob) || !mob.isAggressive())) {
                return false;
            }
            return true;
        }
        if (entity instanceof Piglin piglin) {
            if (piglin.isBaby()) {
                return false;
            }
            if (isWearingPiglinSafeArmor(player) && !piglin.isAggressive()) {
                return false;
            }
            return true;
        }
        if (entity instanceof NeutralMob neutral) {
            // Non-Enemy NeutralMobs (Wolf, Bee, IronGolem, PolarBear) only if genuinely angry/aggressive
            if (!(entity instanceof Enemy)) {
                return neutral.isAngry() || (entity instanceof Mob mob && mob.isAggressive());
            }
        }
        return entity instanceof Enemy;
    }

    /**
     * Extracts MC {@code 26.3} tactical traits and enchantment vulnerabilities from a living entity.
     */
    public static Set<ThreatTrait> classifyTraits(LivingEntity entity) {
        EnumSet<ThreatTrait> traits = EnumSet.noneOf(ThreatTrait.class);
        if (entity == null) {
            return traits;
        }
        if (entity instanceof Creeper) {
            traits.add(ThreatTrait.EXPLOSIVE);
        }
        if (entity instanceof AbstractSkeleton
                || entity instanceof Pillager
                || entity instanceof Blaze
                || entity instanceof Ghast
                || entity instanceof Breeze
                || entity instanceof Witch
                || entity instanceof Shulker
                || entity instanceof Guardian
                || (entity instanceof Drowned && entity.getMainHandItem().is(Items.TRIDENT))) {
            traits.add(ThreatTrait.RANGED);
        }
        if (entity instanceof Vindicator
                || entity instanceof PiglinBrute
                || entity instanceof Ravager
                || entity instanceof Warden
                || entity instanceof Hoglin) {
            traits.add(ThreatTrait.HIGH_BURST_MELEE);
        }
        if (WeaponSelector.isAxe(entity.getMainHandItem())) {
            traits.add(ThreatTrait.AXE_SHIELD_BREAKER);
        }
        if (entity instanceof Ghast
                || entity instanceof Blaze
                || entity instanceof Phantom
                || entity instanceof Vex
                || entity instanceof EnderDragon
                || entity instanceof WitherBoss) {
            traits.add(ThreatTrait.AERIAL);
        }
        if (entity instanceof Warden || entity instanceof Creaking) {
            traits.add(ThreatTrait.UNKILLABLE_AVOID);
        }
        if (entity.getType().builtInRegistryHolder().is(EntityTypeTags.SENSITIVE_TO_SMITE)
                || entity.getType().builtInRegistryHolder().is(EntityTypeTags.UNDEAD)) {
            traits.add(ThreatTrait.UNDEAD);
        }
        if (entity.getType().builtInRegistryHolder().is(EntityTypeTags.SENSITIVE_TO_BANE_OF_ARTHROPODS)
                || entity.getType().builtInRegistryHolder().is(EntityTypeTags.ARTHROPOD)) {
            traits.add(ThreatTrait.ARTHROPOD);
        }
        if (entity.getType().builtInRegistryHolder().is(EntityTypeTags.SENSITIVE_TO_IMPALING)
                || entity.getType().builtInRegistryHolder().is(EntityTypeTags.AQUATIC)
                || entity instanceof Guardian
                || entity instanceof ElderGuardian) {
            traits.add(ThreatTrait.AQUATIC);
        }
        return traits;
    }

    /**
     * Checks whether a ranged hostile mob is currently winding up or charging a shot.
     */
    public static boolean isAimingRangedAttack(LivingEntity entity) {
        if (entity instanceof AbstractSkeleton skel) {
            // Skeletons release their arrow at 20 ticks of bow draw and then wait 20-40 ticks
            // before drawing again. Only raise the shield when a shot is actually imminent
            // (ticksUsingItem >= 12) so we close distance at full speed and melee during reloads.
            return skel.isUsingItem() && skel.getTicksUsingItem() >= 12;
        }
        if (entity instanceof Pillager pillager) {
            return pillager.isChargingCrossbow()
                    || pillager.getArmPose() == AbstractIllager.IllagerArmPose.CROSSBOW_HOLD;
        }
        if (entity instanceof Guardian guardian) {
            return guardian.hasActiveAttackTarget() && guardian.getAttackAnimationScale(0.0f) > 0.35f;
        }
        if (entity instanceof Blaze blaze) {
            return blaze.isOnFire();
        }
        return false;
    }

    /**
     * Builds a {@link TargetSnapshot} from a live MC {@code 26.3} entity, respecting {@code #human}
     * FOV/light/LOS perception gating when enabled.
     */
    public static Optional<TargetSnapshot> buildSnapshot(
            LivingEntity entity,
            LocalPlayer player,
            Level level,
            boolean recentlyDamagedPlayer,
            HumanVision humanVision,
            long gameTime
    ) {
        if (entity == null || player == null || level == null || !entity.isAlive() || entity.isRemoved()) {
            return Optional.empty();
        }
        Vec3 eye = player.getEyePosition();
        Vec3 pos = entity.position();
        Vec3 aim = new Vec3(pos.x, pos.y + Math.max(0.3, entity.getBbHeight() * 0.65), pos.z);
        double dist = Math.sqrt(entity.distanceToSqr(player));
        boolean hasLos = HumanVision.hasLineOfSight(level, player, eye, aim, null);

        // Optional #human perception gating (bypassed if within immediate proximity or recently hit)
        if (Baritone.settings().humanMode.value && humanVision != null) {
            boolean immediate = dist <= IMMEDIATE_AWARENESS_DIST
                    || recentlyDamagedPlayer
                    || player.hurtTime > 0;
            if (!immediate) {
                if (!hasLos) {
                    return Optional.empty();
                }
                BlockPos ePos = entity.blockPosition();
                int blockLight = level.getBrightness(LightLayer.BLOCK, ePos);
                int skyLight = level.getBrightness(LightLayer.SKY, ePos);
                boolean hasNv = player.hasEffect(MobEffects.NIGHT_VISION);
                boolean emissive = entity.isOnFire() || entity instanceof Blaze || entity instanceof MagmaCube;
                if (!HumanVision.isLightSufficient(blockLight, skyLight, hasNv, emissive,
                        Baritone.settings().humanVisionMinLight.value)) {
                    return Optional.empty();
                }
                if (!HumanVision.isWithinFov(
                        new baritone.api.utils.Rotation(player.getYRot(), player.getXRot()),
                        eye,
                        aim,
                        Baritone.settings().humanVisionFovDeg.value,
                        75.0)) {
                    return Optional.empty();
                }
                if (!humanVision.observeAndCheckReacted(
                        entity.getId(),
                        gameTime,
                        Baritone.settings().humanReactionDelayTicks.value)) {
                    return Optional.empty();
                }
            }
        }

        float swell = 0.0f;
        boolean swelling = false;
        boolean powered = false;
        if (entity instanceof Creeper creeper) {
            swell = creeper.getSwelling(0.0f);
            swelling = creeper.getSwellDir() > 0 || creeper.isIgnited() || swell > 0.1f;
            powered = creeper.isPowered();
        }

        boolean targeting = recentlyDamagedPlayer;
        if (entity instanceof Mob mob) {
            LivingEntity target = mob.getTarget();
            if (target != null && target.getId() == player.getId()) {
                targeting = true;
            } else if (mob.isAggressive() && dist <= 12.0 && hasLos) {
                targeting = true;
            }
        }

        Set<ThreatTrait> traits = classifyTraits(entity);
        boolean aimingRanged = isAimingRangedAttack(entity);
        return Optional.of(new TargetSnapshot(
                entity.getId(),
                pos,
                aim,
                entity.getDeltaMovement(),
                dist,
                entity.getBbHeight(),
                entity.getHealth(),
                entity.getMaxHealth(),
                hasLos,
                swell,
                swelling,
                powered,
                targeting,
                recentlyDamagedPlayer,
                aimingRanged,
                traits
        ));
    }

    /**
     * Pure deterministic priority score for choosing which combat target to handle first.
     * Higher score = higher urgency.
     */
    public static double scoreThreat(TargetSnapshot target, boolean defenseMode) {
        if (target == null) {
            return Double.NEGATIVE_INFINITY;
        }
        double dist = Math.max(0.75, target.distance);
        double score = 30.0 / dist;

        // Swelling creeper within blast range is the single highest tactical priority!
        if (target.isSwellingCreeper() && dist <= 7.0) {
            score += 90.0 + target.creeperSwell * 45.0 + (target.creeperPowered ? 25.0 : 0.0);
        } else if (target.hasTrait(ThreatTrait.EXPLOSIVE) && dist <= 8.0) {
            score += 28.0 / dist * 3.0;
        }

        if (target.recentlyDamagedPlayer) {
            score += 24.0;
        }
        if (target.activelyTargetingPlayer) {
            score += 10.0;
        }
        if (target.hasTrait(ThreatTrait.HIGH_BURST_MELEE) && dist <= 8.0) {
            score += 18.0;
        }
        if (target.hasTrait(ThreatTrait.RANGED)) {
            score += target.hasLineOfSight ? 12.0 : 2.0;
            if (target.aimingRangedAttack) {
                score += 6.0;
            }
        }
        if (target.hasLineOfSight) {
            score += 8.0;
        } else {
            // Deprioritize mobs behind walls so we kill immediate open threats first
            score *= defenseMode ? 0.35 : 0.65;
        }

        // Finish low-HP mobs quickly to cut incoming DPS
        double hpRatio = Math.max(0.0, Math.min(1.0, target.health / target.maxHealth));
        score += (1.0 - hpRatio) * 6.0;

        // Unkillable threats (Warden / Creaking) get heavily penalized as attack targets in defense mode
        if (target.hasTrait(ThreatTrait.UNKILLABLE_AVOID) && defenseMode) {
            score -= 200.0;
        }
        return score;
    }

    /**
     * Selects the highest-priority engageable target from snapshots (ignoring {@link ThreatTrait#UNKILLABLE_AVOID}
     * in self-defense mode so {@link CombatTactics} retreats from them instead of face-tanking).
     */
    public static Optional<TargetSnapshot> selectPrimaryTarget(List<TargetSnapshot> candidates, boolean defenseMode) {
        if (candidates == null || candidates.isEmpty()) {
            return Optional.empty();
        }
        return candidates.stream()
                .filter(t -> !(defenseMode && t.hasTrait(ThreatTrait.UNKILLABLE_AVOID)))
                .max(Comparator.comparingDouble(t -> scoreThreat(t, defenseMode)));
    }

    /**
     * Checks whether any candidate snapshot is an unkillable avoidance threat within {@code radius}.
     */
    public static boolean hasUnkillableThreatWithin(List<TargetSnapshot> candidates, double radius) {
        if (candidates == null || candidates.isEmpty()) {
            return false;
        }
        for (TargetSnapshot t : candidates) {
            if (t.hasTrait(ThreatTrait.UNKILLABLE_AVOID) && t.distance <= radius) {
                return true;
            }
        }
        return false;
    }

    /**
     * Helper checking whether an entity ID is currently in the retaliation map at {@code gameTime}.
     */
    public static boolean isInRetaliationWindow(Int2LongMap retaliationUntil, int entityId, long gameTime) {
        if (retaliationUntil == null || !retaliationUntil.containsKey(entityId)) {
            return false;
        }
        return retaliationUntil.get(entityId) >= gameTime;
    }
}
