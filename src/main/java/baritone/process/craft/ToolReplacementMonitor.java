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

package baritone.process.craft;

import baritone.api.process.ICraftProcess.ToolKind;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

import java.util.*;

/**
 * Pure, headless-testable autonomous tool durability monitor for {@code autoCraftTools}.
 * <p>
 * Consulted periodically (throttled to every {@value #CHECK_INTERVAL_TICKS} ticks) by active
 * worker processes ({@code MineProcess}, {@code BuilderProcess}, {@code FarmProcess},
 * {@code RealisticExplorerProcess}). Skips replacement whenever a healthy spare tool of the
 * requested {@link ToolKind} exists, selects the highest craftable tier at or below
 * {@code autoCraftMaxToolTier}, and enforces a {@value #FAILURE_COOLDOWN_TICKS}-tick per-kind
 * failure cooldown to prevent repeat planning spam.
 */
public final class ToolReplacementMonitor {

    public static final int CHECK_INTERVAL_TICKS = 20;
    public static final int FAILURE_COOLDOWN_TICKS = 600;

    public record PlannedTool(Item toolItem, ToolTier tier, CraftPlan plan) {
    }

    private final EnumMap<ToolKind, Long> failureCooldownUntil = new EnumMap<>(ToolKind.class);
    private final EnumMap<ToolKind, Long> lastPollTick = new EnumMap<>(ToolKind.class);

    /**
     * Classifies an {@link Item} into its {@link ToolKind}, or {@code null} if not a supported tool.
     */
    public static ToolKind toolKindOf(Item item) {
        if (item == null || item == Items.AIR) {
            return null;
        }
        if (item == Items.WOODEN_PICKAXE || item == Items.STONE_PICKAXE || item == Items.COPPER_PICKAXE
                || item == Items.GOLDEN_PICKAXE || item == Items.IRON_PICKAXE
                || item == Items.DIAMOND_PICKAXE || item == Items.NETHERITE_PICKAXE) {
            return ToolKind.PICKAXE;
        }
        if (item == Items.WOODEN_SHOVEL || item == Items.STONE_SHOVEL || item == Items.COPPER_SHOVEL
                || item == Items.GOLDEN_SHOVEL || item == Items.IRON_SHOVEL
                || item == Items.DIAMOND_SHOVEL || item == Items.NETHERITE_SHOVEL) {
            return ToolKind.SHOVEL;
        }
        if (item == Items.WOODEN_AXE || item == Items.STONE_AXE || item == Items.COPPER_AXE
                || item == Items.GOLDEN_AXE || item == Items.IRON_AXE
                || item == Items.DIAMOND_AXE || item == Items.NETHERITE_AXE) {
            return ToolKind.AXE;
        }
        if (item == Items.WOODEN_HOE || item == Items.STONE_HOE || item == Items.COPPER_HOE
                || item == Items.GOLDEN_HOE || item == Items.IRON_HOE
                || item == Items.DIAMOND_HOE || item == Items.NETHERITE_HOE) {
            return ToolKind.HOE;
        }
        return null;
    }

    /**
     * Returns {@code true} for tools, weapons, and equippable armor/elytra that should never be
     * consumed as raw smelting/crafting fodder unless explicitly targeted by the user.
     */
    public static boolean isProtectedEquipment(ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return false;
        }
        Item item = stack.getItem();
        if (toolKindOf(item) != null) {
            return true;
        }
        if (stack.has(DataComponents.EQUIPPABLE)) {
            return true;
        }
        String path = BuiltInRegistries.ITEM.getKey(item).getPath();
        return path.endsWith("_sword");
    }

    /**
     * Computes remaining durability uses for a stack ({@link Integer#MAX_VALUE} if unbreakable or
     * non-damageable, {@code 0} if empty).
     */
    public static int remainingDurability(ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return 0;
        }
        if (!stack.isDamageableItem() || stack.has(DataComponents.UNBREAKABLE)) {
            return Integer.MAX_VALUE;
        }
        return Math.max(0, stack.getMaxDamage() - stack.getDamageValue());
    }

    /**
     * Returns {@code true} if the inventory already holds at least one tool of {@code kind} whose
     * remaining durability is strictly greater than {@code durabilityThreshold}.
     */
    public static boolean hasHealthyTool(List<ItemStack> inventory, ToolKind kind, int durabilityThreshold) {
        if (inventory == null || kind == null) {
            return false;
        }
        int threshold = Math.max(0, durabilityThreshold);
        int limit = Math.min(36, inventory.size());
        for (int i = 0; i < limit; i++) {
            ItemStack stack = inventory.get(i);
            if (stack == null || stack.isEmpty()) {
                continue;
            }
            if (toolKindOf(stack.getItem()) == kind && remainingDurability(stack) > threshold) {
                return true;
            }
        }
        return false;
    }

    /**
     * Inspects inventory for {@code BuilderProcess}: returns the first carried building tool
     * ({@link ToolKind#PICKAXE}, {@link ToolKind#SHOVEL}, {@link ToolKind#AXE}) that is at or below
     * {@code durabilityThreshold} with no healthy spare of that kind.
     */
    public static Optional<ToolKind> detectLowToolForBuilder(List<ItemStack> inventory, int durabilityThreshold) {
        if (inventory == null) {
            return Optional.empty();
        }
        ToolKind[] builderKinds = {ToolKind.PICKAXE, ToolKind.SHOVEL, ToolKind.AXE};
        int limit = Math.min(36, inventory.size());
        for (ToolKind kind : builderKinds) {
            boolean carriesKind = false;
            for (int i = 0; i < limit; i++) {
                ItemStack stack = inventory.get(i);
                if (stack != null && !stack.isEmpty() && toolKindOf(stack.getItem()) == kind) {
                    carriesKind = true;
                    break;
                }
            }
            if (carriesKind && !hasHealthyTool(inventory, kind, durabilityThreshold)) {
                return Optional.of(kind);
            }
        }
        return Optional.empty();
    }

    /**
     * Returns the ordered list of craftable tiers to attempt for a replacement tool, capped at
     * {@code maxTier} (highest tier first: {@code diamond -> iron -> stone -> (copper) -> wood}).
     */
    public static List<ToolTier> candidateTiersUpTo(ToolTier maxTier) {
        ToolTier cap = maxTier == null ? ToolTier.IRON : maxTier;
        switch (cap) {
            case WOOD:
            case GOLD:
            case NONE:
                return List.of(ToolTier.WOOD);
            case STONE:
                return List.of(ToolTier.STONE, ToolTier.WOOD);
            case COPPER:
                return List.of(ToolTier.COPPER, ToolTier.STONE, ToolTier.WOOD);
            case IRON:
                return List.of(ToolTier.IRON, ToolTier.STONE, ToolTier.COPPER, ToolTier.WOOD);
            case DIAMOND:
            case NETHERITE:
            default:
                return List.of(ToolTier.DIAMOND, ToolTier.IRON, ToolTier.STONE, ToolTier.COPPER, ToolTier.WOOD);
        }
    }

    /**
     * Resolves the vanilla tool {@link Item} for the given {@link ToolKind} and {@link ToolTier}.
     */
    public static Item toolItemFor(ToolKind kind, ToolTier tier) {
        if (kind == null || tier == null) {
            return null;
        }
        switch (kind) {
            case PICKAXE:
                switch (tier) {
                    case WOOD: return Items.WOODEN_PICKAXE;
                    case STONE: return Items.STONE_PICKAXE;
                    case COPPER: return Items.COPPER_PICKAXE;
                    case IRON: return Items.IRON_PICKAXE;
                    case DIAMOND: return Items.DIAMOND_PICKAXE;
                    default: return null;
                }
            case SHOVEL:
                switch (tier) {
                    case WOOD: return Items.WOODEN_SHOVEL;
                    case STONE: return Items.STONE_SHOVEL;
                    case COPPER: return Items.COPPER_SHOVEL;
                    case IRON: return Items.IRON_SHOVEL;
                    case DIAMOND: return Items.DIAMOND_SHOVEL;
                    default: return null;
                }
            case AXE:
                switch (tier) {
                    case WOOD: return Items.WOODEN_AXE;
                    case STONE: return Items.STONE_AXE;
                    case COPPER: return Items.COPPER_AXE;
                    case IRON: return Items.IRON_AXE;
                    case DIAMOND: return Items.DIAMOND_AXE;
                    default: return null;
                }
            case HOE:
                switch (tier) {
                    case WOOD: return Items.WOODEN_HOE;
                    case STONE: return Items.STONE_HOE;
                    case COPPER: return Items.COPPER_HOE;
                    case IRON: return Items.IRON_HOE;
                    case DIAMOND: return Items.DIAMOND_HOE;
                    default: return null;
                }
            default:
                return null;
        }
    }

    /**
     * Periodic throttle check (every {@value #CHECK_INTERVAL_TICKS} ticks) respecting per-kind
     * failure cooldowns.
     */
    public boolean shouldPollNow(ToolKind kind, long currentGameTick) {
        if (kind == null || isOnCooldown(kind, currentGameTick)) {
            return false;
        }
        Long last = lastPollTick.get(kind);
        if (last != null && currentGameTick >= last && (currentGameTick - last) < CHECK_INTERVAL_TICKS) {
            return false;
        }
        lastPollTick.put(kind, currentGameTick);
        return true;
    }

    public boolean isOnCooldown(ToolKind kind, long currentGameTick) {
        if (kind == null) {
            return false;
        }
        Long until = failureCooldownUntil.get(kind);
        return until != null && currentGameTick < until;
    }

    public void recordFailure(ToolKind kind, long currentGameTick) {
        if (kind != null) {
            failureCooldownUntil.put(kind, currentGameTick + FAILURE_COOLDOWN_TICKS);
        }
    }

    public void clearCooldown(ToolKind kind) {
        if (kind != null) {
            failureCooldownUntil.remove(kind);
        }
    }

    public void reset() {
        failureCooldownUntil.clear();
        lastPollTick.clear();
    }

    /**
     * Pure, headless-testable evaluation: returns a planned replacement tool if and only if
     * {@code kind} is not on failure cooldown, no healthy tool of {@code kind} exists in
     * {@code inventory}, and at least one tier at or below {@code maxToolTierSetting} is
     * craftable under {@code baseContext}. Otherwise records a {@value #FAILURE_COOLDOWN_TICKS}-tick
     * failure cooldown (when replacement was needed but uncraftable) and returns empty.
     */
    public Optional<PlannedTool> evaluateReplacement(
            ToolKind kind,
            List<ItemStack> inventory,
            RecipePlanner planner,
            RecipePlanner.PlanContext baseContext,
            int durabilityThreshold,
            String maxToolTierSetting,
            long currentGameTick
    ) {
        if (kind == null || inventory == null || planner == null || baseContext == null) {
            return Optional.empty();
        }
        if (isOnCooldown(kind, currentGameTick)) {
            return Optional.empty();
        }
        if (hasHealthyTool(inventory, kind, durabilityThreshold)) {
            return Optional.empty();
        }

        ToolTier maxTier = ToolTier.parseMaxCraftTier(maxToolTierSetting);
        for (ToolTier tier : candidateTiersUpTo(maxTier)) {
            Item candidate = toolItemFor(kind, tier);
            if (candidate == null) {
                continue;
            }
            RecipePlanner.PlanResult res = planner.planProduction(candidate, 1, baseContext);
            if (res.isSuccess()) {
                clearCooldown(kind);
                return Optional.of(new PlannedTool(candidate, tier, res.plan()));
            }
        }

        recordFailure(kind, currentGameTick);
        return Optional.empty();
    }
}
