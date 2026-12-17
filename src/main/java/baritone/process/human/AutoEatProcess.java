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
import baritone.api.process.PathingCommand;
import baritone.api.process.PathingCommandType;
import baritone.behavior.human.HumanVision;
import baritone.process.combat.ThreatAssessor;
import baritone.process.combat.ThreatTrait;
import baritone.process.craft.WorkstationKind;
import baritone.process.craft.WorkstationSession;
import baritone.utils.BaritoneProcessHelper;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.effect.MobEffectCategory;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.food.FoodProperties;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.Consumable;
import net.minecraft.world.item.consume_effects.ApplyStatusEffectsConsumeEffect;
import net.minecraft.world.item.consume_effects.ConsumeEffect;
import net.minecraft.world.level.block.BaseFireBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CampfireBlock;
import net.minecraft.world.level.block.state.BlockState;

import java.util.List;
import java.util.Set;

/**
 * Temporary {@code #human} survival reflex process (priority {@code -0.2}, {@code isTemporary = true})
 * that pauses safely to eat healthy carried food when hungry or injured.
 * <p>
 * Holds {@code minecraft.options.keyUse.setDown(true)} while consuming so MC {@code 26.3}'s
 * {@code Minecraft.handleKeybinds()} does not immediately release item usage, and guarantees
 * clean release on completion, cancellation, {@link #onLostControl()}, and {@link #onWorldEvent}.
 */
public final class AutoEatProcess extends BaritoneProcessHelper implements AbstractGameEventListener {

    public static final double PRIORITY = -0.2;
    public static final int OFFHAND_SLOT = -2;

    private static final Set<Item> NEVER_EAT_FOODS = Set.of(
            Items.CHORUS_FRUIT,
            Items.SUSPICIOUS_STEW,
            Items.SPIDER_EYE,
            Items.PUFFERFISH,
            Items.POISONOUS_POTATO
    );

    private static final Set<Item> EMERGENCY_ONLY_FOODS = Set.of(
            Items.ROTTEN_FLESH,
            Items.CHICKEN
    );

    private static final Set<Item> RAW_COOKABLE_MEATS = Set.of(
            Items.BEEF,
            Items.PORKCHOP,
            Items.MUTTON,
            Items.RABBIT,
            Items.COD,
            Items.SALMON
    );

    private boolean eating;
    private boolean holdingUseKey;
    private int previousHotbarSlot = -1;
    private int eatingTicks;
    private int swapCooldown;
    private long eatCooldownUntilTick;

    public AutoEatProcess(Baritone baritone) {
        super(baritone);
        baritone.getGameEventHandler().registerEventListener(this);
    }

    /**
     * Pure MC {@code 26.3} food selector: inspects {@link DataComponents#FOOD} and
     * {@link DataComponents#CONSUMABLE}, rejects harmful/poisonous items unless starving
     * ({@code currentFoodLevel <= 4}), and chooses the highest-value food slot.
     *
     * @return {@link #OFFHAND_SLOT} for offhand, {@code 0..35} for inventory slot, or {@code -1} if none
     */
    public static int selectBestFoodSlot(List<ItemStack> inventory, ItemStack offhand, int currentFoodLevel) {
        return selectBestFoodSlot(inventory, offhand, currentFoodLevel, 20.0f);
    }

    /**
     * Health-aware food selector for Hard Mode survival: when zero non-harmful food is available,
     * allows emergency foods (Rotten Flesh, raw Chicken) whenever sprint-starving ({@code food <= 6})
     * OR injured and unable to regenerate ({@code health <= 14.0 && food < 18}) so a Hard-Mode player
     * with only Rotten Flesh can eat up to {@code food >= 18} and heal instead of oscillating at 4..8 hunger!
     */
    public static int selectBestFoodSlot(
            List<ItemStack> inventory,
            ItemStack offhand,
            int currentFoodLevel,
            float playerHealth
    ) {
        int missingHunger = Math.max(1, 20 - currentFoodLevel);

        // Pass 1: always prefer non-harmful foods (cooked food, bread, golden apples, berries, raw cookable meat)
        int safeSlot = selectBestFoodSlotPass(inventory, offhand, missingHunger, false);
        if (safeSlot != -1) {
            return safeSlot;
        }

        // Pass 2: emergency-only fallback (Rotten Flesh / raw Chicken) when starving or injured with no safe food
        boolean allowEmergency = currentFoodLevel <= 4
                || (playerHealth <= 14.0f && currentFoodLevel < 18)
                || (currentFoodLevel <= 6 && playerHealth < 18.0f);
        if (!allowEmergency) {
            return -1;
        }
        return selectBestFoodSlotPass(inventory, offhand, missingHunger, true);
    }

    private static int selectBestFoodSlotPass(
            List<ItemStack> inventory,
            ItemStack offhand,
            int missingHunger,
            boolean allowHarmfulEmergency
    ) {
        int bestSlot = -1;
        double bestScore = Double.NEGATIVE_INFINITY;

        if (isAcceptableFood(offhand, allowHarmfulEmergency)) {
            bestScore = scoreFood(offhand, missingHunger) + 2.0; // slight preference for offhand (no hotbar switch)
            bestSlot = OFFHAND_SLOT;
        }

        if (inventory != null) {
            int limit = Math.min(36, inventory.size());
            for (int i = 0; i < limit; i++) {
                ItemStack stack = inventory.get(i);
                if (!isAcceptableFood(stack, allowHarmfulEmergency)) {
                    continue;
                }
                double score = scoreFood(stack, missingHunger) + (i < 9 ? 1.0 : 0.0);
                if (score > bestScore) {
                    bestScore = score;
                    bestSlot = i;
                }
            }
        }
        return bestSlot;
    }

    public static boolean isAcceptableFood(ItemStack stack, boolean allowHarmfulEmergency) {
        if (stack == null || stack.isEmpty()) {
            return false;
        }
        FoodProperties food = stack.get(DataComponents.FOOD);
        if (food == null || food.nutrition() <= 0) {
            return false;
        }
        if (NEVER_EAT_FOODS.contains(stack.getItem())) {
            return false;
        }
        boolean harmful = EMERGENCY_ONLY_FOODS.contains(stack.getItem()) || hasHarmfulConsumeEffect(stack);
        return !harmful || allowHarmfulEmergency;
    }

    private static boolean hasHarmfulConsumeEffect(ItemStack stack) {
        Consumable consumable = stack.get(DataComponents.CONSUMABLE);
        if (consumable == null) {
            return false;
        }
        for (ConsumeEffect effect : consumable.onConsumeEffects()) {
            if (effect instanceof ApplyStatusEffectsConsumeEffect statusEffect) {
                for (MobEffectInstance inst : statusEffect.effects()) {
                    if (inst.getEffect().value().getCategory() == MobEffectCategory.HARMFUL) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static double scoreFood(ItemStack stack, int missingHunger) {
        FoodProperties food = stack.get(DataComponents.FOOD);
        if (food == null) {
            return -1.0;
        }
        int usefulNutrition = Math.min(food.nutrition(), missingHunger);
        double wastePenalty = Math.max(0, food.nutrition() - missingHunger) * 0.25;
        // Strongly prefer cooked/ready food over raw cookable meat so raw meat is saved for smelting
        double rawMeatPenalty = RAW_COOKABLE_MEATS.contains(stack.getItem()) ? 6.0 : 0.0;
        double emergencyPenalty = EMERGENCY_ONLY_FOODS.contains(stack.getItem()) ? 12.0 : 0.0;
        return usefulNutrition + food.saturation() * 1.2 - wastePenalty - rawMeatPenalty - emergencyPenalty;
    }

    /**
     * Returns true when standing directly inside a damaging block hazard (fire, lit campfire,
     * powder snow, magma) where freezing in place for 32 ticks to eat is lethal.
     */
    public static boolean isStandingInDamagingBlockHazard(BlockState feetState, BlockState belowState, boolean inPowderSnow) {
        if (inPowderSnow) {
            return true;
        }
        if (feetState != null) {
            Block b = feetState.getBlock();
            if (b instanceof BaseFireBlock
                    || b == Blocks.POWDER_SNOW
                    || (b instanceof CampfireBlock && feetState.getValue(CampfireBlock.LIT))) {
                return true;
            }
        }
        return belowState != null && belowState.getBlock() == Blocks.MAGMA_BLOCK;
    }

    private boolean isInBlockHazardNow() {
        if (ctx == null || ctx.player() == null || ctx.world() == null) {
            return false;
        }
        BlockPos feet = ctx.playerFeet();
        return isStandingInDamagingBlockHazard(
                ctx.world().getBlockState(feet),
                ctx.world().getBlockState(feet.below()),
                ctx.player().isInPowderSnow
        );
    }

    private boolean shouldDeferRawMeatForFurnace(int slot) {
        if (ctx == null || ctx.player() == null) {
            return false;
        }
        int food = ctx.player().getFoodData().getFoodLevel();
        // Always eat if genuinely hungry/unable to sprint (<=6) or critically injured (<12 HP)
        if (food <= 6 || ctx.player().getHealth() < 12.0f) {
            return false;
        }
        List<ItemStack> inv = ctx.player().getInventory().getNonEquipmentItems();
        ItemStack candidate = (slot == OFFHAND_SLOT)
                ? ctx.player().getOffhandItem()
                : (slot >= 0 && slot < inv.size() ? inv.get(slot) : ItemStack.EMPTY);
        if (candidate == null || candidate.isEmpty() || !RAW_COOKABLE_MEATS.contains(candidate.getItem())) {
            return false;
        }
        // Defer raw meat whenever DiamondLoop is active, crafting/smelting is underway, a furnace is
        // already placed nearby in the world, OR carrying a furnace/smoker in inventory!
        if (baritone != null) {
            if (baritone.getCraftProcess() != null) {
                if (baritone.getCraftProcess().isCrafting()) {
                    return true;
                }
                if (baritone.getCraftProcess().workstationSession().hasPlacedWorkstationNear(
                        WorkstationKind.FURNACE, ctx.playerFeet(), 12.0)
                        || baritone.getCraftProcess().workstationSession().hasPlacedWorkstationNear(
                        WorkstationKind.SMOKER, ctx.playerFeet(), 12.0)) {
                    return true;
                }
            }
            if (baritone.getDiamondLoopProcess() != null && baritone.getDiamondLoopProcess().isActive()) {
                return true;
            }
        }
        int limit = Math.min(36, inv.size());
        for (int i = 0; i < limit; i++) {
            ItemStack s = inv.get(i);
            if (s != null && !s.isEmpty() && (s.is(Items.FURNACE) || s.is(Items.SMOKER))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Pure hunger/healing decision: triggers eating immediately even at {@code food == 19} when
     * on fire with low saturation or at critical health ({@code <= 12 HP}) so cooked food restores
     * {@code food = 20} + high saturation for instant 2 HP/s fast regeneration (out-healing lava afterburn!).
     */
    public static boolean shouldEatNow(
            int foodLevel,
            float health,
            float maxHealth,
            float saturation,
            boolean onFire,
            int threshold,
            boolean alreadyEating
    ) {
        if (foodLevel >= 20) {
            return false;
        }
        boolean urgentHeal = saturation <= 1.0f
                && ((onFire && health < maxHealth - 2.0f) || health <= 12.0f);
        if (urgentHeal) {
            return true;
        }
        if (alreadyEating) {
            return foodLevel < Math.min(18, threshold + 4);
        }
        boolean injuredNeedsHeal = health < maxHealth - 4.0f && foodLevel < 18;
        return foodLevel <= threshold || injuredNeedsHeal;
    }

    /**
     * Pure hostile-proximity guard: never let AutoEat freeze the player without a Shield right in
     * front of an active ranged mob (e.g. Skeleton at 11-18m with LOS or <= 10.5m peek range) or
     * a close melee attacker! Behind solid cover > 10.5m from a ranged mob, eating stays allowed.
     */
    public static boolean isUnsafeToEatNearHostile(
            boolean isRanged,
            boolean hasLineOfSight,
            double distance,
            int foodLevel
    ) {
        if (isRanged) {
            return (hasLineOfSight && distance <= 18.0) || distance <= 10.5;
        }
        if (hasLineOfSight && distance <= 7.0) {
            return true;
        }
        return distance <= 4.5 && foodLevel > 2;
    }

    private boolean hasUnsafeNearbyHostile() {
        if (ctx == null || ctx.player() == null || ctx.world() == null) {
            return false;
        }
        if (baritone != null && baritone.getCombatProcess() != null && baritone.getCombatProcess().isEngaged()) {
            return true;
        }
        var player = ctx.player();
        int food = player.getFoodData().getFoodLevel();
        Vec3 eye = player.getEyePosition();
        for (Entity e : ctx.entities()) {
            if (!(e instanceof LivingEntity living) || !living.isAlive() || living.isRemoved() || living.getId() == player.getId()) {
                continue;
            }
            double distSq = living.distanceToSqr(player);
            if (distSq > 18.5 * 18.5) {
                continue;
            }
            if (!ThreatAssessor.isHostilePvEThreat(living, player, false)) {
                continue;
            }
            boolean isRanged = ThreatAssessor.classifyTraits(living).contains(ThreatTrait.RANGED);
            double maxCheck = isRanged ? 18.0 : 7.0;
            if (distSq > maxCheck * maxCheck) {
                continue;
            }
            double dist = Math.sqrt(distSq);
            Vec3 aim = living.position().add(0.0, Math.max(0.3, living.getBbHeight() * 0.65), 0.0);
            boolean hasLos = HumanVision.hasLineOfSight(ctx.world(), player, eye, aim, null);
            if (isUnsafeToEatNearHostile(isRanged, hasLos, dist, food)) {
                return true;
            }
        }
        return false;
    }

    private boolean needsFoodNow() {
        if (ctx.player() == null || ctx.player().isCreative() || ctx.player().isSpectator()) {
            return false;
        }
        // Never freeze in place to eat while burning in lava, drowning underwater, or standing in fire/powder snow!
        if (ctx.player().isInLava() || ctx.player().isUnderWater() || isInBlockHazardNow()) {
            return false;
        }
        return shouldEatNow(
                ctx.player().getFoodData().getFoodLevel(),
                ctx.player().getHealth(),
                ctx.player().getMaxHealth(),
                ctx.player().getFoodData().getSaturationLevel(),
                ctx.player().isOnFire(),
                Baritone.settings().humanEatHungerThreshold.value,
                eating
        );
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
        if (!Baritone.settings().humanMode.value || !Baritone.settings().humanAutoEat.value) {
            if (eating || holdingUseKey) {
                stopEating();
            }
            return false;
        }
        if (ctx.player() == null || ctx.world() == null || ctx.player().isDeadOrDying()
                || ctx.player().isInLava() || ctx.player().isUnderWater() || isInBlockHazardNow()) {
            stopEating();
            return false;
        }
        if (ctx.world().getGameTime() < eatCooldownUntilTick) {
            if (eating || holdingUseKey) {
                stopEating();
            }
            return false;
        }
        if (!needsFoodNow() || hasUnsafeNearbyHostile()) {
            if (eating || holdingUseKey) {
                stopEating();
            }
            return false;
        }
        // Never interrupt an active crafting/smelting workstation session (e.g. just placed a furnace!)
        // unless genuinely starving or critically low health.
        if (baritone != null && baritone.getCraftProcess() != null && baritone.getCraftProcess().isCrafting()
                && ctx.player().getFoodData().getFoodLevel() > 6 && ctx.player().getHealth() > 10.0f) {
            if (eating || holdingUseKey) {
                stopEating();
            }
            return false;
        }
        int slot = selectBestFoodSlot(
                ctx.player().getInventory().getNonEquipmentItems(),
                ctx.player().getOffhandItem(),
                ctx.player().getFoodData().getFoodLevel(),
                ctx.player().getHealth()
        );
        if (slot == -1 || shouldDeferRawMeatForFurnace(slot)) {
            if (eating || holdingUseKey) {
                stopEating();
            }
            return false;
        }
        return true;
    }

    @Override
    public PathingCommand onTick(boolean calcFailed, boolean isSafeToCancel) {
        if (!isSafeToCancel && !eating) {
            return new PathingCommand(null, PathingCommandType.DEFER);
        }
        if (!needsFoodNow() || hasUnsafeNearbyHostile()) {
            stopEating();
            return new PathingCommand(null, PathingCommandType.DEFER);
        }
        if (ctx.player().hurtTime > 0) {
            DamageSource ds = ctx.player().getLastDamageSource();
            if (ds != null && ds.getEntity() != null) {
                if (ctx.world() != null) {
                    eatCooldownUntilTick = ctx.world().getGameTime() + 30L;
                }
                stopEating();
                return new PathingCommand(null, PathingCommandType.DEFER);
            }
        }
        if (!(ctx.player().containerMenu instanceof InventoryMenu)) {
            WorkstationSession.safeCloseMenu(ctx, ctx.playerController());
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        int slot = selectBestFoodSlot(
                ctx.player().getInventory().getNonEquipmentItems(),
                ctx.player().getOffhandItem(),
                ctx.player().getFoodData().getFoodLevel(),
                ctx.player().getHealth()
        );
        if (slot == -1 || eatingTicks > 100) {
            if (eatingTicks > 100 && ctx.world() != null) {
                eatCooldownUntilTick = ctx.world().getGameTime() + 80L;
            }
            stopEating();
            return new PathingCommand(null, PathingCommandType.DEFER);
        }

        if (slot >= 9) {
            if (swapCooldown > 0) {
                swapCooldown--;
            } else {
                baritone.getInventoryBehavior().attemptToPutOnHotbar(slot, s -> false);
                swapCooldown = 4;
            }
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        InteractionHand hand;
        if (slot == OFFHAND_SLOT) {
            hand = InteractionHand.OFF_HAND;
        } else {
            hand = InteractionHand.MAIN_HAND;
            if (previousHotbarSlot < 0) {
                previousHotbarSlot = ctx.player().getInventory().getSelectedSlot();
            }
            ctx.player().getInventory().setSelectedSlot(slot);
        }

        eating = true;
        eatingTicks++;
        baritone.getInputOverrideHandler().clearAllKeys();
        // Start item use BEFORE setting keyUse down so offhand eating is not intercepted by a usable mainhand item
        if (!ctx.player().isUsingItem()) {
            ctx.playerController().processRightClick(ctx.player(), ctx.world(), hand);
        }
        if (ctx.minecraft() != null && ctx.minecraft().options != null) {
            ctx.minecraft().options.keyUse.setDown(true);
            holdingUseKey = true;
        }
        return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
    }

    private void stopEating() {
        stopEating(true, true);
    }

    private void stopEating(boolean releaseUseInput, boolean restoreHotbarSlot) {
        if (releaseUseInput) {
            if (holdingUseKey && ctx != null && ctx.minecraft() != null && ctx.minecraft().options != null) {
                ctx.minecraft().options.keyUse.setDown(false);
            }
            if (eating && ctx != null && ctx.player() != null && ctx.player().isUsingItem() && ctx.playerController() != null) {
                ctx.playerController().releaseUsingItem(ctx.player());
            }
        }
        if (restoreHotbarSlot && previousHotbarSlot >= 0 && previousHotbarSlot < 9 && ctx != null && ctx.player() != null) {
            ctx.player().getInventory().setSelectedSlot(previousHotbarSlot);
        }
        holdingUseKey = false;
        eating = false;
        eatingTicks = 0;
        swapCooldown = 0;
        previousHotbarSlot = -1;
    }

    @Override
    public void onTick(TickEvent event) {
        if (event.getType() != TickEvent.Type.IN) {
            return;
        }
        if (!eating && !holdingUseKey) {
            return;
        }
        if (ctx == null || ctx.player() == null || ctx.world() == null || ctx.player().isDeadOrDying()) {
            stopEating();
            return;
        }
        if (baritone != null) {
            var inControl = baritone.getPathingControlManager().mostRecentInControl().orElse(null);
            if (inControl != null && inControl != this) {
                // CRITICAL: PathingBehavior.preTick() already executed the preempting higher-priority process
                // earlier in THIS tick! If CombatProcess or SafetyRetreatProcess just raised a Shield or swapped
                // to a Sword/Block, DO NOT release its keyUse or overwrite its selected hotbar slot!
                boolean combatPreempt = inControl == baritone.getCombatProcess();
                boolean retreatPreempt = inControl == baritone.getSafetyRetreatProcess();
                boolean winningOwnsUse = (combatPreempt && baritone.getCombatProcess().isHoldingUseInput())
                        || (retreatPreempt && baritone.getSafetyRetreatProcess().isHoldingUseInput());
                stopEating(!winningOwnsUse, !(combatPreempt || retreatPreempt));
            }
        }
    }

    @Override
    public void onWorldEvent(WorldEvent event) {
        eatCooldownUntilTick = 0L;
        stopEating();
    }

    @Override
    public void onLostControl() {
        stopEating();
    }

    @Override
    public String displayName0() {
        return "Human: Auto Eat";
    }
}
