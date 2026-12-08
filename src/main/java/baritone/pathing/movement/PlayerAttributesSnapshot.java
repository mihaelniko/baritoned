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

package baritone.pathing.movement;

import baritone.api.pathing.movement.ActionCosts;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.Holder;
import net.minecraft.util.Mth;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import net.minecraft.world.level.Level;

/**
 * Immutable snapshot of Minecraft 26.3 player movement, mining, reach, fall, and dimension attributes.
 * Captured once on the client thread when creating a {@link CalculationContext} so background A* threads
 * never race live entity state and headless unit tests can inject custom attribute profiles cleanly.
 */
public final class PlayerAttributesSnapshot {

    public static final double DEFAULT_MOVEMENT_SPEED = 0.1;
    public static final double DEFAULT_SNEAKING_SPEED = 0.3;
    public static final double DEFAULT_STEP_HEIGHT = 0.6;
    public static final double DEFAULT_JUMP_STRENGTH = 0.42;
    public static final double DEFAULT_GRAVITY = 0.08;
    public static final double DEFAULT_SAFE_FALL_DISTANCE = 3.0;
    public static final double DEFAULT_FALL_DAMAGE_MULTIPLIER = 1.0;
    public static final double DEFAULT_BLOCK_INTERACTION_RANGE = 4.5;
    public static final double DEFAULT_BLOCK_BREAK_SPEED = 1.0;
    public static final double DEFAULT_SUBMERGED_MINING_SPEED = 0.2;
    public static final double DEFAULT_SCALE = 1.0;

    public static final PlayerAttributesSnapshot DEFAULT = builder().build();

    public final double movementSpeed;
    public final double sneakingSpeed;
    public final float waterMovementEfficiency;
    public final double movementEfficiency;
    public final double stepHeight;
    public final double jumpStrength;
    public final int jumpBoostLevel;
    public final double gravity;
    public final boolean hasSlowFalling;
    public final double safeFallDistance;
    public final double fallDamageMultiplier;
    public final int featherFallingLevel;
    public final double blockInteractionRange;
    public final double blockBreakSpeed;
    public final double miningEfficiency;
    public final double submergedMiningSpeed;
    public final boolean hasConduitPower;
    public final double oxygenBonus;
    public final boolean hasWaterBreathing;
    public final double scale;
    public final boolean hasDolphinsGrace;
    public final boolean waterEvaporates;

    private PlayerAttributesSnapshot(Builder b) {
        this.movementSpeed = b.movementSpeed;
        this.sneakingSpeed = b.sneakingSpeed;
        this.waterMovementEfficiency = b.waterMovementEfficiency;
        this.movementEfficiency = b.movementEfficiency;
        this.stepHeight = b.stepHeight;
        this.jumpStrength = b.jumpStrength;
        this.jumpBoostLevel = b.jumpBoostLevel;
        this.gravity = b.gravity;
        this.hasSlowFalling = b.hasSlowFalling;
        this.safeFallDistance = b.safeFallDistance;
        this.fallDamageMultiplier = b.fallDamageMultiplier;
        this.featherFallingLevel = b.featherFallingLevel;
        this.blockInteractionRange = b.blockInteractionRange;
        this.blockBreakSpeed = b.blockBreakSpeed;
        this.miningEfficiency = b.miningEfficiency;
        this.submergedMiningSpeed = b.submergedMiningSpeed;
        this.hasConduitPower = b.hasConduitPower;
        this.oxygenBonus = b.oxygenBonus;
        this.hasWaterBreathing = b.hasWaterBreathing;
        this.scale = b.scale;
        this.hasDolphinsGrace = b.hasDolphinsGrace;
        this.waterEvaporates = b.waterEvaporates;
    }

    public static Builder builder() {
        return new Builder();
    }

    public Builder toBuilder() {
        return new Builder(this);
    }

    /**
     * Captures a live snapshot from the local player and level on the client thread.
     */
    public static PlayerAttributesSnapshot fromPlayer(LocalPlayer player, Level world) {
        if (player == null) {
            return DEFAULT;
        }
        Builder b = builder();
        b.movementSpeed(Math.max(1e-4, player.getAttributeValue(Attributes.MOVEMENT_SPEED)));
        b.sneakingSpeed(Math.max(1e-4, player.getAttributeValue(Attributes.SNEAKING_SPEED)));
        b.waterMovementEfficiency(Mth.clamp((float) player.getAttributeValue(Attributes.WATER_MOVEMENT_EFFICIENCY), 0.0f, 1.0f));
        b.movementEfficiency(Mth.clamp(player.getAttributeValue(Attributes.MOVEMENT_EFFICIENCY), 0.0, 1.0));
        b.stepHeight(Math.max(0.0, player.getAttributeValue(Attributes.STEP_HEIGHT)));
        b.jumpStrength(Math.max(0.0, player.getAttributeValue(Attributes.JUMP_STRENGTH)));
        MobEffectInstance jumpBoost = player.getEffect(MobEffects.JUMP_BOOST);
        b.jumpBoostLevel(jumpBoost != null ? jumpBoost.getAmplifier() + 1 : 0);
        b.gravity(Math.max(0.0, player.getAttributeValue(Attributes.GRAVITY)));
        b.hasSlowFalling(player.hasEffect(MobEffects.SLOW_FALLING));
        b.safeFallDistance(Math.max(0.0, player.getAttributeValue(Attributes.SAFE_FALL_DISTANCE)));
        b.fallDamageMultiplier(Math.max(0.0, player.getAttributeValue(Attributes.FALL_DAMAGE_MULTIPLIER)));
        b.featherFallingLevel(featherFallingLevel(player));
        b.blockInteractionRange(Math.max(0.0, player.getAttributeValue(Attributes.BLOCK_INTERACTION_RANGE)));
        b.blockBreakSpeed(Math.max(0.0, player.getAttributeValue(Attributes.BLOCK_BREAK_SPEED)));
        b.miningEfficiency(Math.max(0.0, player.getAttributeValue(Attributes.MINING_EFFICIENCY)));
        b.submergedMiningSpeed(Math.max(0.0, player.getAttributeValue(Attributes.SUBMERGED_MINING_SPEED)));
        boolean conduit = player.hasEffect(MobEffects.CONDUIT_POWER);
        b.hasConduitPower(conduit);
        b.oxygenBonus(Math.max(0.0, player.getAttributeValue(Attributes.OXYGEN_BONUS)));
        b.hasWaterBreathing(conduit || player.hasEffect(MobEffects.WATER_BREATHING));
        b.scale(Math.max(0.0625, player.getAttributeValue(Attributes.SCALE)));
        b.hasDolphinsGrace(player.hasEffect(MobEffects.DOLPHINS_GRACE));
        b.waterEvaporates(doesWaterEvaporate(world));
        return b.build();
    }

    public static boolean doesWaterEvaporate(Level world) {
        if (world == null) {
            return false;
        }
        try {
            if (world.environmentAttributes() != null) {
                Boolean evaporates = world.environmentAttributes().getDimensionValue(EnvironmentAttributes.WATER_EVAPORATES);
                if (evaporates != null) {
                    return evaporates;
                }
            }
        } catch (Exception ignored) {
            // fall through to dimension key fallback
        }
        return world.dimension() == Level.NETHER;
    }

    private static int featherFallingLevel(LocalPlayer player) {
        int maxLevel = 0;
        for (EquipmentSlot slot : EquipmentSlot.values()) {
            ItemEnchantments enchants = player.getItemBySlot(slot).getEnchantments();
            for (Holder<Enchantment> enchant : enchants.keySet()) {
                if (enchant.is(Enchantments.FEATHER_FALLING) && enchant.value().matchingSlot(slot)) {
                    maxLevel = Math.max(maxLevel, enchants.getLevel(enchant));
                }
            }
        }
        return maxLevel;
    }

    /**
     * Effective downward gravity per tick, mirroring {@code LivingEntity.getEffectiveGravity()} in MC 26.3.
     */
    public double effectiveGravity() {
        double g = Math.max(1e-4, gravity);
        return hasSlowFalling ? Math.min(g, 0.01) : g;
    }

    /**
     * Returns true when this snapshot matches vanilla default physics for falling.
     */
    public boolean isDefaultFallPhysics() {
        return !hasSlowFalling && Math.abs(gravity - DEFAULT_GRAVITY) < 1e-9;
    }

    /**
     * Computes a fall-cost lookup table (in ticks) for heights {@code 0..maxHeight} under this snapshot's
     * effective gravity. Reuses {@link ActionCosts#FALL_N_BLOCKS_COST} with zero allocation when gravity is vanilla.
     */
    public double[] computeFallCostTable(int maxHeight) {
        if (isDefaultFallPhysics()) {
            return ActionCosts.FALL_N_BLOCKS_COST;
        }
        double effG = effectiveGravity();
        double terminalTerm = -effG * 49.0; // effG * 0.98 / (1 - 0.98) == 49 * effG; equals -3.92 at g=0.08
        double[] costs = new double[maxHeight + 1];
        costs[0] = 0.0;
        for (int dist = 1; dist <= maxHeight; dist++) {
            double rem = dist;
            int tickCount = 1;
            while (true) {
                double vel = (Math.pow(0.98, tickCount) - 1.0) * terminalTerm;
                if (vel <= 1e-9) {
                    costs[dist] = ActionCosts.COST_INF;
                    break;
                }
                if (rem <= vel) {
                    costs[dist] = (tickCount - 1) + rem / vel;
                    break;
                }
                rem -= vel;
                tickCount++;
                if (tickCount > 20000) {
                    costs[dist] = tickCount;
                    break;
                }
            }
        }
        return costs;
    }

    /**
     * Effective safe fall distance (in whole blocks) considering {@code SAFE_FALL_DISTANCE},
     * {@code SLOW_FALLING}, and {@code FALL_DAMAGE_MULTIPLIER}.
     */
    public int computeEffectiveMaxFallHeightNoWater(int configuredMax) {
        if (hasSlowFalling || fallDamageMultiplier <= 0.0) {
            return Math.max(configuredMax, 64);
        }
        int attrSafe = (int) Math.floor(safeFallDistance);
        if (attrSafe > 3) {
            return Math.max(configuredMax, attrSafe);
        }
        if (safeFallDistance < 3.0) {
            return Math.min(configuredMax, Math.max(0, attrSafe));
        }
        return configuredMax;
    }

    public static final class Builder {
        private double movementSpeed = DEFAULT_MOVEMENT_SPEED;
        private double sneakingSpeed = DEFAULT_SNEAKING_SPEED;
        private float waterMovementEfficiency = 0.0f;
        private double movementEfficiency = 0.0;
        private double stepHeight = DEFAULT_STEP_HEIGHT;
        private double jumpStrength = DEFAULT_JUMP_STRENGTH;
        private int jumpBoostLevel = 0;
        private double gravity = DEFAULT_GRAVITY;
        private boolean hasSlowFalling = false;
        private double safeFallDistance = DEFAULT_SAFE_FALL_DISTANCE;
        private double fallDamageMultiplier = DEFAULT_FALL_DAMAGE_MULTIPLIER;
        private int featherFallingLevel = 0;
        private double blockInteractionRange = DEFAULT_BLOCK_INTERACTION_RANGE;
        private double blockBreakSpeed = DEFAULT_BLOCK_BREAK_SPEED;
        private double miningEfficiency = 0.0;
        private double submergedMiningSpeed = DEFAULT_SUBMERGED_MINING_SPEED;
        private boolean hasConduitPower = false;
        private double oxygenBonus = 0.0;
        private boolean hasWaterBreathing = false;
        private double scale = DEFAULT_SCALE;
        private boolean hasDolphinsGrace = false;
        private boolean waterEvaporates = false;

        private Builder() {
        }

        private Builder(PlayerAttributesSnapshot s) {
            this.movementSpeed = s.movementSpeed;
            this.sneakingSpeed = s.sneakingSpeed;
            this.waterMovementEfficiency = s.waterMovementEfficiency;
            this.movementEfficiency = s.movementEfficiency;
            this.stepHeight = s.stepHeight;
            this.jumpStrength = s.jumpStrength;
            this.jumpBoostLevel = s.jumpBoostLevel;
            this.gravity = s.gravity;
            this.hasSlowFalling = s.hasSlowFalling;
            this.safeFallDistance = s.safeFallDistance;
            this.fallDamageMultiplier = s.fallDamageMultiplier;
            this.featherFallingLevel = s.featherFallingLevel;
            this.blockInteractionRange = s.blockInteractionRange;
            this.blockBreakSpeed = s.blockBreakSpeed;
            this.miningEfficiency = s.miningEfficiency;
            this.submergedMiningSpeed = s.submergedMiningSpeed;
            this.hasConduitPower = s.hasConduitPower;
            this.oxygenBonus = s.oxygenBonus;
            this.hasWaterBreathing = s.hasWaterBreathing;
            this.scale = s.scale;
            this.hasDolphinsGrace = s.hasDolphinsGrace;
            this.waterEvaporates = s.waterEvaporates;
        }

        public Builder movementSpeed(double v) { this.movementSpeed = v; return this; }
        public Builder sneakingSpeed(double v) { this.sneakingSpeed = v; return this; }
        public Builder waterMovementEfficiency(float v) { this.waterMovementEfficiency = v; return this; }
        public Builder movementEfficiency(double v) { this.movementEfficiency = v; return this; }
        public Builder stepHeight(double v) { this.stepHeight = v; return this; }
        public Builder jumpStrength(double v) { this.jumpStrength = v; return this; }
        public Builder jumpBoostLevel(int v) { this.jumpBoostLevel = v; return this; }
        public Builder gravity(double v) { this.gravity = v; return this; }
        public Builder hasSlowFalling(boolean v) { this.hasSlowFalling = v; return this; }
        public Builder safeFallDistance(double v) { this.safeFallDistance = v; return this; }
        public Builder fallDamageMultiplier(double v) { this.fallDamageMultiplier = v; return this; }
        public Builder featherFallingLevel(int v) { this.featherFallingLevel = v; return this; }
        public Builder blockInteractionRange(double v) { this.blockInteractionRange = v; return this; }
        public Builder blockBreakSpeed(double v) { this.blockBreakSpeed = v; return this; }
        public Builder miningEfficiency(double v) { this.miningEfficiency = v; return this; }
        public Builder submergedMiningSpeed(double v) { this.submergedMiningSpeed = v; return this; }
        public Builder hasConduitPower(boolean v) { this.hasConduitPower = v; return this; }
        public Builder oxygenBonus(double v) { this.oxygenBonus = v; return this; }
        public Builder hasWaterBreathing(boolean v) { this.hasWaterBreathing = v; return this; }
        public Builder scale(double v) { this.scale = v; return this; }
        public Builder hasDolphinsGrace(boolean v) { this.hasDolphinsGrace = v; return this; }
        public Builder waterEvaporates(boolean v) { this.waterEvaporates = v; return this; }

        public PlayerAttributesSnapshot build() {
            return new PlayerAttributesSnapshot(this);
        }
    }
}
