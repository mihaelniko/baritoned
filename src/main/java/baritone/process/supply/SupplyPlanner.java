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

package baritone.process.supply;

import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.ItemContainerContents;
import net.minecraft.world.level.block.ShulkerBoxBlock;

import java.util.*;

/**
 * Pure, headless-testable logistics planner for {@link baritone.process.SupplyProcess}.
 * <p>
 * Inspects carried shulker boxes via MC {@code 26.3} {@link DataComponents#CONTAINER}, caches
 * observed world container inventories, chooses the lowest-cost source for restock requests, and
 * selects non-protected surplus slots for offloading.
 */
public final class SupplyPlanner {

    public enum SourceKind {
        INVENTORY_SHULKER,
        KNOWN_CONTAINER,
        ENDER_CHEST,
        UNEXPLORED_CONTAINER
    }

    public static final class RestockPlan {
        public final SourceKind kind;
        public final int shulkerSlot;
        public final BlockPos containerPos;
        public final int expectedMatchCount;

        public RestockPlan(SourceKind kind, int shulkerSlot, BlockPos containerPos, int expectedMatchCount) {
            this.kind = kind;
            this.shulkerSlot = shulkerSlot;
            this.containerPos = containerPos;
            this.expectedMatchCount = expectedMatchCount;
        }
    }

    private final Map<BlockPos, Map<Item, Integer>> knownContainers = new HashMap<>();
    private final Set<BlockPos> exhaustedContainers = new HashSet<>();

    /**
     * Checks whether {@code stack} is any dyed or undyed shulker box item.
     */
    public static boolean isShulkerBox(ItemStack stack) {
        return stack != null && !stack.isEmpty()
                && stack.getItem() instanceof BlockItem bi
                && bi.getBlock() instanceof ShulkerBoxBlock;
    }

    /**
     * Extracts aggregated {@code Item -> count} contents of a carried shulker box using MC
     * {@code 26.3}'s {@link DataComponents#CONTAINER} component.
     */
    public static Map<Item, Integer> inspectShulkerContents(ItemStack shulkerStack) {
        if (!isShulkerBox(shulkerStack)) {
            return Collections.emptyMap();
        }
        ItemContainerContents contents = shulkerStack.get(DataComponents.CONTAINER);
        if (contents == null) {
            return Collections.emptyMap();
        }
        Map<Item, Integer> counts = new HashMap<>();
        contents.nonEmptyItemCopyStream().forEach(item -> {
            if (!item.isEmpty()) {
                counts.merge(item.getItem(), item.getCount(), Integer::sum);
            }
        });
        return counts;
    }

    /**
     * Counts free slots among main inventory + hotbar ({@code 0..35}).
     */
    public static int countFreeSlots(List<ItemStack> inventory) {
        int free = 0;
        int limit = Math.min(36, inventory.size());
        for (int i = 0; i < limit; i++) {
            ItemStack s = inventory.get(i);
            if (s == null || s.isEmpty()) {
                free++;
            }
        }
        return free;
    }

    /**
     * Records the observed contents of a world container at {@code pos}.
     */
    public void recordContainerContents(BlockPos pos, List<ItemStack> containerSlots) {
        Map<Item, Integer> counts = new HashMap<>();
        for (ItemStack s : containerSlots) {
            if (s != null && !s.isEmpty()) {
                counts.merge(s.getItem(), s.getCount(), Integer::sum);
            }
        }
        knownContainers.put(pos.immutable(), counts);
        exhaustedContainers.remove(pos);
    }

    public void markContainerExhausted(BlockPos pos) {
        exhaustedContainers.add(pos.immutable());
    }

    public boolean isExhausted(BlockPos pos) {
        return exhaustedContainers.contains(pos);
    }

    public void clearExhausted() {
        exhaustedContainers.clear();
    }

    public void clearAll() {
        knownContainers.clear();
        exhaustedContainers.clear();
    }

    public Map<Item, Integer> getKnownContents(BlockPos pos) {
        return knownContainers.getOrDefault(pos, Collections.emptyMap());
    }

    /**
     * Aggregates all known available storage stock across carried shulker boxes (when
     * {@code allowShulkers} is {@code true}) and non-exhausted cached world containers within
     * {@code maxContainerDistance} blocks of {@code playerPos}.
     */
    public Map<Item, Integer> aggregateAvailableStock(
            List<ItemStack> playerInventory,
            BlockPos playerPos,
            double maxContainerDistance,
            boolean allowShulkers
    ) {
        Map<Item, Integer> totals = new LinkedHashMap<>();
        if (allowShulkers && playerInventory != null) {
            int limit = Math.min(36, playerInventory.size());
            for (int i = 0; i < limit; i++) {
                ItemStack stack = playerInventory.get(i);
                if (!isShulkerBox(stack)) {
                    continue;
                }
                for (Map.Entry<Item, Integer> e : inspectShulkerContents(stack).entrySet()) {
                    if (e.getValue() > 0) {
                        totals.merge(e.getKey(), e.getValue(), Integer::sum);
                    }
                }
            }
        }
        double maxDistSq = maxContainerDistance > 0.0 ? maxContainerDistance * maxContainerDistance : Double.POSITIVE_INFINITY;
        for (Map.Entry<BlockPos, Map<Item, Integer>> entry : knownContainers.entrySet()) {
            BlockPos pos = entry.getKey();
            if (exhaustedContainers.contains(pos)) {
                continue;
            }
            if (playerPos != null && Double.isFinite(maxDistSq) && pos.distSqr(playerPos) > maxDistSq) {
                continue;
            }
            for (Map.Entry<Item, Integer> itemEntry : entry.getValue().entrySet()) {
                if (itemEntry.getValue() > 0) {
                    totals.merge(itemEntry.getKey(), itemEntry.getValue(), Integer::sum);
                }
            }
        }
        return totals;
    }

    /**
     * Selects the best restock source in priority order:
     * <ol>
     *     <li>Carried shulker box with highest matching item count (if {@code allowShulkers})</li>
     *     <li>Nearest known world chest/barrel containing needed items</li>
     *     <li>Nearest Ender Chest (if {@code allowEnderChest})</li>
     *     <li>Nearest unexplored world chest/barrel</li>
     * </ol>
     */
    public Optional<RestockPlan> planRestock(
            Map<Item, Integer> needed,
            List<ItemStack> playerInventory,
            BlockPos playerPos,
            Collection<BlockPos> worldContainers,
            Collection<BlockPos> enderChests,
            boolean allowShulkers,
            boolean allowEnderChest
    ) {
        if (needed == null || needed.isEmpty()) {
            return Optional.empty();
        }

        // 1. Check carried shulker boxes first (instant local unpack, zero long travel)
        if (allowShulkers && playerInventory != null) {
            int bestSlot = -1;
            int bestMatches = 0;
            for (int i = 0; i < Math.min(36, playerInventory.size()); i++) {
                ItemStack stack = playerInventory.get(i);
                if (!isShulkerBox(stack)) {
                    continue;
                }
                Map<Item, Integer> inside = inspectShulkerContents(stack);
                int matches = countMatches(inside, needed);
                if (matches > bestMatches) {
                    bestMatches = matches;
                    bestSlot = i;
                }
            }
            if (bestSlot >= 0) {
                return Optional.of(new RestockPlan(SourceKind.INVENTORY_SHULKER, bestSlot, null, bestMatches));
            }
        }

        // 2. Nearest known container with needed items
        BlockPos bestKnownPos = null;
        double bestKnownDist = Double.POSITIVE_INFINITY;
        int bestKnownMatch = 0;
        if (worldContainers != null) {
            for (BlockPos pos : worldContainers) {
                if (exhaustedContainers.contains(pos)) {
                    continue;
                }
                Map<Item, Integer> known = knownContainers.get(pos);
                if (known == null) {
                    continue;
                }
                int matches = countMatches(known, needed);
                if (matches <= 0) {
                    continue;
                }
                double distSq = pos.distSqr(playerPos);
                if (distSq < bestKnownDist) {
                    bestKnownDist = distSq;
                    bestKnownPos = pos;
                    bestKnownMatch = matches;
                }
            }
        }
        if (bestKnownPos != null) {
            return Optional.of(new RestockPlan(SourceKind.KNOWN_CONTAINER, -1, bestKnownPos, bestKnownMatch));
        }

        // 3. Nearest Ender Chest
        if (allowEnderChest && enderChests != null) {
            BlockPos bestEnder = null;
            double bestDist = Double.POSITIVE_INFINITY;
            for (BlockPos pos : enderChests) {
                if (exhaustedContainers.contains(pos)) {
                    continue;
                }
                double distSq = pos.distSqr(playerPos);
                if (distSq < bestDist) {
                    bestDist = distSq;
                    bestEnder = pos;
                }
            }
            if (bestEnder != null) {
                return Optional.of(new RestockPlan(SourceKind.ENDER_CHEST, -1, bestEnder, 1));
            }
        }

        // 4. Nearest unexplored container
        if (worldContainers != null) {
            BlockPos bestUnknown = null;
            double bestDist = Double.POSITIVE_INFINITY;
            for (BlockPos pos : worldContainers) {
                if (exhaustedContainers.contains(pos) || knownContainers.containsKey(pos)) {
                    continue;
                }
                double distSq = pos.distSqr(playerPos);
                if (distSq < bestDist) {
                    bestDist = distSq;
                    bestUnknown = pos;
                }
            }
            if (bestUnknown != null) {
                return Optional.of(new RestockPlan(SourceKind.UNEXPLORED_CONTAINER, -1, bestUnknown, 0));
            }
        }

        return Optional.empty();
    }

    /**
     * Selects player inventory slot indices ({@code 0..35}) that are safe to offload: skips empty
     * slots, {@code keepItems}, damageable tools/armor/weapons, food, and shulker boxes.
     */
    public static List<Integer> selectOffloadSlots(List<ItemStack> playerInventory, Set<Item> keepItems) {
        List<Integer> slots = new ArrayList<>();
        int limit = Math.min(36, playerInventory.size());
        for (int i = 0; i < limit; i++) {
            ItemStack stack = playerInventory.get(i);
            if (stack == null || stack.isEmpty()) {
                continue;
            }
            if (isShulkerBox(stack)) {
                continue;
            }
            if (stack.isDamageableItem()) {
                continue;
            }
            if (stack.get(DataComponents.FOOD) != null) {
                continue;
            }
            if (keepItems != null && keepItems.contains(stack.getItem())) {
                continue;
            }
            slots.add(i);
        }
        return slots;
    }

    /**
     * Picks the best carried shulker box slot with free capacity for offloading (empty or < 27
     * occupied slots).
     */
    public static int findOffloadShulkerSlot(List<ItemStack> playerInventory) {
        if (playerInventory == null) {
            return -1;
        }
        int bestSlot = -1;
        int fewestItems = Integer.MAX_VALUE;
        for (int i = 0; i < Math.min(36, playerInventory.size()); i++) {
            ItemStack stack = playerInventory.get(i);
            if (!isShulkerBox(stack)) {
                continue;
            }
            ItemContainerContents contents = stack.get(DataComponents.CONTAINER);
            int usedSlots = 0;
            if (contents != null) {
                usedSlots = (int) contents.nonEmptyItemCopyStream().count();
            }
            if (usedSlots < 27 && usedSlots < fewestItems) {
                fewestItems = usedSlots;
                bestSlot = i;
            }
        }
        return bestSlot;
    }

    private static int countMatches(Map<Item, Integer> available, Map<Item, Integer> needed) {
        int total = 0;
        for (Map.Entry<Item, Integer> e : needed.entrySet()) {
            int have = available.getOrDefault(e.getKey(), 0);
            if (have > 0) {
                total += Math.min(have, Math.max(1, e.getValue()));
            }
        }
        return total;
    }
}
