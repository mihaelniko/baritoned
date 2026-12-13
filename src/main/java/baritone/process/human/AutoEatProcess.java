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
import baritone.api.event.events.WorldEvent;
import baritone.api.event.listener.AbstractGameEventListener;
import baritone.api.process.PathingCommand;
import baritone.api.process.PathingCommandType;
import baritone.process.craft.WorkstationSession;
import baritone.utils.BaritoneProcessHelper;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.effect.MobEffectCategory;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.food.FoodProperties;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.Consumable;
import net.minecraft.world.item.consume_effects.ApplyStatusEffectsConsumeEffect;
import net.minecraft.world.item.consume_effects.ConsumeEffect;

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

    private boolean eating;
    private boolean holdingUseKey;
    private int previousHotbarSlot = -1;
    private int eatingTicks;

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
        boolean starving = currentFoodLevel <= 4;
        int missingHunger = Math.max(1, 20 - currentFoodLevel);

        int bestSlot = -1;
        double bestScore = Double.NEGATIVE_INFINITY;

        if (isAcceptableFood(offhand, starving)) {
            bestScore = scoreFood(offhand, missingHunger) + 2.0; // slight preference for offhand (no hotbar switch)
            bestSlot = OFFHAND_SLOT;
        }

        if (inventory != null) {
            int limit = Math.min(36, inventory.size());
            for (int i = 0; i < limit; i++) {
                ItemStack stack = inventory.get(i);
                if (!isAcceptableFood(stack, starving)) {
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
        return usefulNutrition + food.saturation() * 1.2 - wastePenalty;
    }

    private boolean needsFoodNow() {
        if (ctx.player() == null || ctx.player().isCreative() || ctx.player().isSpectator()) {
            return false;
        }
        int food = ctx.player().getFoodData().getFoodLevel();
        if (food >= 20) {
            return false;
        }
        int threshold = Baritone.settings().humanEatHungerThreshold.value;
        if (eating) {
            // Hysteresis: keep eating until satisfied (>= min(18, threshold + 4))
            return food < Math.min(18, threshold + 4);
        }
        boolean injuredNeedsHeal = ctx.player().getHealth() < ctx.player().getMaxHealth() - 4.0f && food < 18;
        return food <= threshold || injuredNeedsHeal;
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
        if (ctx.player() == null || ctx.world() == null) {
            stopEating();
            return false;
        }
        if (!needsFoodNow()) {
            if (eating || holdingUseKey) {
                stopEating();
            }
            return false;
        }
        int slot = selectBestFoodSlot(
                ctx.player().getInventory().getNonEquipmentItems(),
                ctx.player().getOffhandItem(),
                ctx.player().getFoodData().getFoodLevel()
        );
        if (slot == -1) {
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
        if (!needsFoodNow()) {
            stopEating();
            return new PathingCommand(null, PathingCommandType.DEFER);
        }
        if (!(ctx.player().containerMenu instanceof InventoryMenu)) {
            WorkstationSession.safeCloseMenu(ctx, ctx.playerController());
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        int slot = selectBestFoodSlot(
                ctx.player().getInventory().getNonEquipmentItems(),
                ctx.player().getOffhandItem(),
                ctx.player().getFoodData().getFoodLevel()
        );
        if (slot == -1 || eatingTicks > 100) {
            stopEating();
            return new PathingCommand(null, PathingCommandType.DEFER);
        }

        if (slot >= 9) {
            if (!baritone.getInventoryBehavior().attemptToPutOnHotbar(slot, s -> false)) {
                return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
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
        if (ctx.minecraft() != null && ctx.minecraft().options != null) {
            ctx.minecraft().options.keyUse.setDown(true);
            holdingUseKey = true;
        }
        if (!ctx.player().isUsingItem()) {
            ctx.playerController().processRightClick(ctx.player(), ctx.world(), hand);
        }
        return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
    }

    private void stopEating() {
        if (holdingUseKey && ctx != null && ctx.minecraft() != null && ctx.minecraft().options != null) {
            ctx.minecraft().options.keyUse.setDown(false);
        }
        if (eating && ctx != null && ctx.player() != null && ctx.player().isUsingItem() && ctx.playerController() != null) {
            ctx.playerController().releaseUsingItem(ctx.player());
        }
        if (previousHotbarSlot >= 0 && previousHotbarSlot < 9 && ctx != null && ctx.player() != null) {
            ctx.player().getInventory().setSelectedSlot(previousHotbarSlot);
        }
        holdingUseKey = false;
        eating = false;
        eatingTicks = 0;
        previousHotbarSlot = -1;
    }

    @Override
    public void onWorldEvent(WorldEvent event) {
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
