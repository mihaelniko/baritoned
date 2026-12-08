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

package baritone.utils;

import baritone.Baritone;
import it.unimi.dsi.fastutil.objects.Object2DoubleOpenHashMap;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponents;
import net.minecraft.tags.ItemTags;
import net.minecraft.tags.TagKey;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.EnchantmentEffectComponents;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import net.minecraft.world.item.enchantment.Repairable;
import net.minecraft.world.item.enchantment.effects.EnchantmentAttributeEffect;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

import java.util.List;
import java.util.Optional;
import java.util.function.ToDoubleFunction;

/**
 * A cached list of the best tools on the hotbar for any block
 *
 * @author Avery, Brady, leijurv
 */
public class ToolSet {

    /**
     * A cache mapping a {@link Block} to how long it will take to break
     * with this toolset, given the optimum tool is used.
     */
    private final Object2DoubleOpenHashMap<Block> breakStrengthCache;

    /**
     * My buddy leijurv owned me so we have this to not create a new lambda instance.
     */
    private final ToDoubleFunction<Block> backendCalculation;

    private final LocalPlayer player;
    private final ItemStack[] hotbarSnapshot;
    private final int selectedSlotSnapshot;
    private final double blockBreakSpeed;
    private final double baseMiningEfficiency;
    private final double submergedMiningSpeed;

    /**
     * Used for evaluating the material cost of a tool.
     * see {@link #getMaterialCost(ItemStack)}
     * Prefer tools with lower material cost (lower index in this list).
     */
    private static final List<TagKey<Item>> materialTagsPriorityList = List.of(
        ItemTags.WOODEN_TOOL_MATERIALS,
        ItemTags.STONE_TOOL_MATERIALS,
        ItemTags.COPPER_TOOL_MATERIALS,
        ItemTags.IRON_TOOL_MATERIALS,
        ItemTags.GOLD_TOOL_MATERIALS,
        ItemTags.DIAMOND_TOOL_MATERIALS,
        ItemTags.NETHERITE_TOOL_MATERIALS
    );

    public ToolSet(LocalPlayer player) {
        breakStrengthCache = new Object2DoubleOpenHashMap<>();
        this.player = player;
        if (player != null) {
            ItemStack[] snap = new ItemStack[9];
            for (int i = 0; i < 9; i++) {
                snap[i] = player.getInventory().getItem(i).copy();
            }
            this.hotbarSnapshot = snap;
            this.selectedSlotSnapshot = player.getInventory().getSelectedSlot();
            if (Baritone.settings().useEntityAttributes.value) {
                this.blockBreakSpeed = Math.max(0.0, player.getAttributeValue(Attributes.BLOCK_BREAK_SPEED));
                double heldEff = getItemMiningEfficiency(player.getMainHandItem());
                this.baseMiningEfficiency = Math.max(0.0, player.getAttributeValue(Attributes.MINING_EFFICIENCY) - heldEff);
                this.submergedMiningSpeed = Math.max(0.0, player.getAttributeValue(Attributes.SUBMERGED_MINING_SPEED));
            } else {
                this.blockBreakSpeed = 1.0;
                this.baseMiningEfficiency = 0.0;
                this.submergedMiningSpeed = 0.2;
            }
        } else {
            this.hotbarSnapshot = null;
            this.selectedSlotSnapshot = 0;
            this.blockBreakSpeed = 1.0;
            this.baseMiningEfficiency = 0.0;
            this.submergedMiningSpeed = 0.2;
        }

        double multiplier = this.blockBreakSpeed;
        if (Baritone.settings().considerPotionEffects.value && player != null) {
            multiplier *= potionAmplifier();
        }
        if (multiplier != 1.0) {
            final double amp = multiplier;
            backendCalculation = b -> amp * this.getBestDestructionTime(b);
        } else {
            backendCalculation = this::getBestDestructionTime;
        }
    }

    /**
     * Headless constructor for unit testing attribute-scaled mining speeds without a live {@link LocalPlayer}.
     */
    protected ToolSet(ItemStack[] hotbar, int selectedSlot, double blockBreakSpeed, double baseMiningEfficiency, double submergedMiningSpeed, double potionAmplifier) {
        this.breakStrengthCache = new Object2DoubleOpenHashMap<>();
        this.player = null;
        this.hotbarSnapshot = hotbar != null ? hotbar.clone() : null;
        this.selectedSlotSnapshot = selectedSlot;
        this.blockBreakSpeed = Math.max(0.0, blockBreakSpeed);
        this.baseMiningEfficiency = Math.max(0.0, baseMiningEfficiency);
        this.submergedMiningSpeed = Math.max(0.0, submergedMiningSpeed);
        final double amp = this.blockBreakSpeed * potionAmplifier;
        if (amp != 1.0) {
            this.backendCalculation = b -> amp * this.getBestDestructionTime(b);
        } else {
            this.backendCalculation = this::getBestDestructionTime;
        }
    }

    /**
     * Using the best tool on the hotbar, how fast we can mine this block
     *
     * @param state the blockstate to be mined
     * @return the speed of how fast we'll mine it. 1/(time in ticks)
     */
    public double getStrVsBlock(BlockState state) {
        synchronized (breakStrengthCache) {
            return breakStrengthCache.computeIfAbsent(state.getBlock(), backendCalculation);
        }
    }

    /**
     * Underwater-aware variant applying MC 26.3 {@code Attributes.SUBMERGED_MINING_SPEED}
     * (default {@code 0.2}, or {@code 1.0} with Aqua Affinity) when mining while submerged.
     */
    public double getStrVsBlock(BlockState state, boolean submerged) {
        double base = getStrVsBlock(state);
        if (!submerged || base <= 0) {
            return base;
        }
        return base * Math.min(1.0, submergedMiningSpeed);
    }

    /**
     * Evaluate the material cost of a possible tool.
     * If all else is equal, we want to prefer the tool with the lowest material cost.
     * i.e. we want to prefer a wooden pickaxe over a stone pickaxe, if all else is equal.
     * @param itemStack a possibly empty ItemStack
     * @return -1 for empty/non-damageable items, or 0 up for damageable tools
     */
    static int getMaterialCost(ItemStack itemStack) {
        if (itemStack.isEmpty() || !itemStack.isDamageableItem()) {
            return -1;
        }
        Repairable repairable = itemStack.get(DataComponents.REPAIRABLE);
        if (repairable != null) {
            Optional<TagKey<Item>> tagKey = repairable.items().unwrapKey();
            if (tagKey.isPresent()) {
                int idx = materialTagsPriorityList.indexOf(tagKey.get());
                if (idx >= 0) {
                    return idx;
                }
            }
            if (repairable.items().isBound()) {
                for (int i = 0; i < materialTagsPriorityList.size(); i++) {
                    final TagKey<Item> tag = materialTagsPriorityList.get(i);
                    for (Holder<Item> holder : repairable.items()) {
                        if (holder.is(tag)) {
                            return i;
                        }
                    }
                }
            }
        }
        return materialTagsPriorityList.size();
    }

    public boolean hasSilkTouch(ItemStack stack) {
        ItemEnchantments enchantments = stack.getEnchantments();
        for (Holder<Enchantment> enchant : enchantments.keySet()) {
            // silk touch enchantment is still special cased as affecting block drops
            // not possible to add custom attribute via datapack
            if (enchant.is(Enchantments.SILK_TOUCH) && enchantments.getLevel(enchant) > 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * Calculate which tool on the hotbar is best for mining, depending on an override setting,
     * related to auto tool movement cost, it will either return current selected slot, or the best slot.
     *
     * @param b the blockstate to be mined
     * @return An int containing the index in the tools array that worked best
     */

    public int getBestSlot(Block b, boolean preferSilkTouch) {
        return getBestSlot(b, preferSilkTouch, false);
    }

    public int getBestSlot(Block b, boolean preferSilkTouch, boolean pathingCalculation) {

        /*
        If we actually want know what efficiency our held item has instead of the best one
        possible, this lets us make pathing depend on the actual tool to be used (if auto tool is disabled)
        */
        if (!Baritone.settings().autoTool.value && pathingCalculation) {
            return hotbarSnapshot != null ? selectedSlotSnapshot : player.getInventory().getSelectedSlot();
        }

        int best = 0;
        double highestSpeed = Double.NEGATIVE_INFINITY;
        int lowestCost = Integer.MIN_VALUE;
        boolean bestSilkTouch = false;
        BlockState blockState = b.defaultBlockState();
        for (int i = 0; i < 9; i++) {
            ItemStack itemStack = hotbarSnapshot != null ? hotbarSnapshot[i] : player.getInventory().getItem(i);
            if (!Baritone.settings().useSwordToMine.value && itemStack.is(ItemTags.SWORDS)) {
                continue;
            }

            if (Baritone.settings().itemSaver.value && (itemStack.getDamageValue() + Baritone.settings().itemSaverThreshold.value) >= itemStack.getMaxDamage() && itemStack.getMaxDamage() > 1) {
                continue;
            }
            double speed = calculateSpeedVsBlock(itemStack, blockState, baseMiningEfficiency);
            boolean silkTouch = hasSilkTouch(itemStack);
            if (speed > highestSpeed) {
                highestSpeed = speed;
                best = i;
                lowestCost = getMaterialCost(itemStack);
                bestSilkTouch = silkTouch;
            } else if (speed == highestSpeed) {
                int cost = getMaterialCost(itemStack);
                if ((cost < lowestCost && (silkTouch || !bestSilkTouch)) ||
                        (preferSilkTouch && !bestSilkTouch && silkTouch)) {
                    highestSpeed = speed;
                    best = i;
                    lowestCost = cost;
                    bestSilkTouch = silkTouch;
                }
            }
        }
        return best;
    }

    /**
     * Calculate how effectively a block can be destroyed
     *
     * @param b the blockstate to be mined
     * @return A double containing the destruction ticks with the best tool
     */
    protected double getBestDestructionTime(Block b) {
        int slot = getBestSlot(b, false, true);
        ItemStack stack = hotbarSnapshot != null ? hotbarSnapshot[slot] : player.getInventory().getItem(slot);
        return calculateSpeedVsBlock(stack, b.defaultBlockState(), baseMiningEfficiency) * avoidanceMultiplier(b);
    }

    private double avoidanceMultiplier(Block b) {
        return Baritone.settings().blocksToAvoidBreaking.value.contains(b) ? Baritone.settings().avoidBreakingMultiplier.value : 1;
    }

    private static float getItemMiningEfficiency(ItemStack item) {
        if (item == null || item.isEmpty()) {
            return 0.0f;
        }
        float bonus = 0.0f;
        final ItemEnchantments itemEnchantments = item.getEnchantments();
        for (Holder<Enchantment> enchant : itemEnchantments.keySet()) {
            List<EnchantmentAttributeEffect> effects = enchant.value().getEffects(EnchantmentEffectComponents.ATTRIBUTES);
            for (EnchantmentAttributeEffect e : effects) {
                if (e.attribute().is(Attributes.MINING_EFFICIENCY.unwrapKey().get())) {
                    bonus += e.amount().calculate(itemEnchantments.getLevel(enchant));
                }
            }
        }
        return bonus;
    }

    /**
     * Calculates how long would it take to mine the specified block given the best tool
     * in this toolset is used. A negative value is returned if the specified block is unbreakable.
     *
     * @param item  the item to mine it with
     * @param state the blockstate to be mined
     * @return how long it would take in ticks
     */
    public static double calculateSpeedVsBlock(ItemStack item, BlockState state) {
        return calculateSpeedVsBlock(item, state, 0.0);
    }

    public static double calculateSpeedVsBlock(ItemStack item, BlockState state, double extraMiningEfficiency) {
        float hardness;
        try {
            hardness = state.getDestroySpeed(null, null);
        } catch (NullPointerException npe) {
            // can't easily determine the hardness so treat it as unbreakable
            return -1;
        }
        if (hardness < 0) {
            return -1;
        }

        float speed = item.getDestroySpeed(state);
        if (speed > 1) {
            speed += getItemMiningEfficiency(item) + (float) extraMiningEfficiency;
        }

        speed /= hardness;
        if (!state.requiresCorrectToolForDrops() || (!item.isEmpty() && item.isCorrectToolForDrops(state))) {
            return speed / 30;
        } else {
            return speed / 100;
        }
    }

    /**
     * Calculates any modifier to breaking time based on status effects (including Conduit Power).
     *
     * @return a double to scale block breaking speed.
     */
    private double potionAmplifier() {
        double speed = 1;
        int digSpeedAmp = -1;
        if (player.hasEffect(MobEffects.HASTE)) {
            digSpeedAmp = Math.max(digSpeedAmp, player.getEffect(MobEffects.HASTE).getAmplifier());
        }
        if (player.hasEffect(MobEffects.CONDUIT_POWER)) {
            digSpeedAmp = Math.max(digSpeedAmp, player.getEffect(MobEffects.CONDUIT_POWER).getAmplifier());
        }
        if (digSpeedAmp >= 0) {
            speed *= 1 + (digSpeedAmp + 1) * 0.2;
        }
        if (player.hasEffect(MobEffects.MINING_FATIGUE)) {
            switch (player.getEffect(MobEffects.MINING_FATIGUE).getAmplifier()) {
                case 0:
                    speed *= 0.3;
                    break;
                case 1:
                    speed *= 0.09;
                    break;
                case 2:
                    speed *= 0.0027; // you might think that 0.09*0.3 = 0.027 so that should be next, that would make too much sense. it's 0.0027.
                    break;
                default:
                    speed *= 0.00081;
                    break;
            }
        }
        return speed;
    }
}
