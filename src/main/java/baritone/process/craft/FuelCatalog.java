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

import baritone.process.supply.SupplyPlanner;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.BannerBlock;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.ShulkerBoxBlock;

import java.util.*;

/**
 * Client-safe MC {@code 26.3} furnace fuel catalog and minimal-waste fuel selector.
 * <p>
 * Uses {@link DataComponents#COOKING_FUEL} for authoritative fuel validity without invoking
 * server-only {@code ResolvableInt} loot-context resolution on the client, backed by a vanilla
 * burn-time table with a conservative {@code 200}-tick fallback for unknown fuel items.
 */
public final class FuelCatalog {

    public static final int TICKS_PER_SMELTED_ITEM = 200;
    public static final int UNKNOWN_FUEL_FALLBACK_TICKS = 200;
    private static final int EXCLUDED_RANK = Integer.MAX_VALUE;
    private static final int LAST_RESORT_RANK = 1000;

    private static final Map<Item, Integer> BURN_TICKS = new HashMap<>();
    private static final Map<Item, Integer> PREFERENCE_RANK = new HashMap<>();
    private static final Set<Item> PROTECTED_ITEMS = new HashSet<>();

    static {
        // High-energy fuels
        registerFuel(Items.LAVA_BUCKET, 20000, 90);
        registerFuel(Items.COAL_BLOCK, 16000, 80);
        registerFuel(Items.DRIED_KELP_BLOCK, 4000, 20);
        registerFuel(Items.BLAZE_ROD, 2400, 70);
        registerFuel(Items.CHARCOAL, 1600, 5);
        registerFuel(Items.COAL, 1600, 10);

        // Non-plankable natural wood debris (cannot craft into planks -> burn BEFORE planks & logs!)
        registerFuel(Items.MANGROVE_ROOTS, 300, 25);

        // Burnable overworld planks (rank 30)
        Item[] burnablePlanks = {
                Items.OAK_PLANKS, Items.SPRUCE_PLANKS, Items.BIRCH_PLANKS, Items.JUNGLE_PLANKS,
                Items.ACACIA_PLANKS, Items.DARK_OAK_PLANKS, Items.MANGROVE_PLANKS, Items.CHERRY_PLANKS,
                Items.PALE_OAK_PLANKS, Items.POPLAR_PLANKS, Items.BAMBOO_PLANKS, Items.BAMBOO_MOSAIC
        };
        for (Item item : burnablePlanks) {
            registerFuel(item, 300, 30);
        }

        // Burnable overworld logs & wood blocks (rank 120 - strongly prefer planks/coal/sticks first; 1 log = 4 planks = 4x burn ticks!)
        Item[] burnableLogs = {
                Items.OAK_LOG, Items.SPRUCE_LOG, Items.BIRCH_LOG, Items.JUNGLE_LOG,
                Items.ACACIA_LOG, Items.DARK_OAK_LOG, Items.MANGROVE_LOG, Items.CHERRY_LOG,
                Items.PALE_OAK_LOG, Items.POPLAR_LOG,
                Items.STRIPPED_OAK_LOG, Items.STRIPPED_SPRUCE_LOG, Items.STRIPPED_BIRCH_LOG,
                Items.STRIPPED_JUNGLE_LOG, Items.STRIPPED_ACACIA_LOG, Items.STRIPPED_DARK_OAK_LOG,
                Items.STRIPPED_MANGROVE_LOG, Items.STRIPPED_CHERRY_LOG, Items.STRIPPED_PALE_OAK_LOG,
                Items.STRIPPED_POPLAR_LOG,
                Items.OAK_WOOD, Items.SPRUCE_WOOD, Items.BIRCH_WOOD, Items.JUNGLE_WOOD,
                Items.ACACIA_WOOD, Items.DARK_OAK_WOOD, Items.MANGROVE_WOOD, Items.CHERRY_WOOD,
                Items.PALE_OAK_WOOD, Items.POPLAR_WOOD,
                Items.STRIPPED_OAK_WOOD, Items.STRIPPED_SPRUCE_WOOD, Items.STRIPPED_BIRCH_WOOD,
                Items.STRIPPED_JUNGLE_WOOD, Items.STRIPPED_ACACIA_WOOD, Items.STRIPPED_DARK_OAK_WOOD,
                Items.STRIPPED_MANGROVE_WOOD, Items.STRIPPED_CHERRY_WOOD, Items.STRIPPED_PALE_OAK_WOOD,
                Items.STRIPPED_POPLAR_WOOD,
                Items.BAMBOO_BLOCK, Items.STRIPPED_BAMBOO_BLOCK
        };
        for (Item item : burnableLogs) {
            registerFuel(item, 300, 120);
        }

        // Burnable wooden slabs (150 ticks, rank 45)
        Item[] burnableSlabs = {
                Items.OAK_SLAB, Items.SPRUCE_SLAB, Items.BIRCH_SLAB, Items.JUNGLE_SLAB,
                Items.ACACIA_SLAB, Items.DARK_OAK_SLAB, Items.MANGROVE_SLAB, Items.CHERRY_SLAB,
                Items.PALE_OAK_SLAB, Items.POPLAR_SLAB, Items.BAMBOO_SLAB, Items.BAMBOO_MOSAIC_SLAB
        };
        for (Item item : burnableSlabs) {
            registerFuel(item, 150, 45);
        }

        // Low-burn everyday fuels: bamboo (50), sticks (100), saplings (100), bowls (100), leaf litter (100)
        registerFuel(Items.BAMBOO, 50, 35);
        registerFuel(Items.STICK, 100, 40);
        registerFuel(Items.BOWL, 100, 50);
        registerFuel(Items.DEAD_BUSH, 100, 50);
        registerFuel(Items.LEAF_LITTER, 100, 45);
        Item[] saplings = {
                Items.OAK_SAPLING, Items.SPRUCE_SAPLING, Items.BIRCH_SAPLING, Items.JUNGLE_SAPLING,
                Items.ACACIA_SAPLING, Items.DARK_OAK_SAPLING, Items.MANGROVE_PROPAGULE,
                Items.CHERRY_SAPLING, Items.PALE_OAK_SAPLING, Items.POPLAR_SAPLING,
                Items.AZALEA, Items.FLOWERING_AZALEA
        };
        for (Item item : saplings) {
            registerFuel(item, 100, 55);
        }

        // Scaffolding: valid fuel (50 ticks), but only selected automatically as an absolute last resort
        registerFuel(Items.SCAFFOLDING, 50, LAST_RESORT_RANK);

        // Explicitly protected workstations / storage / utility blocks (even though vanilla permits burning them)
        Collections.addAll(PROTECTED_ITEMS,
                Items.CRAFTING_TABLE,
                Items.CHEST,
                Items.TRAPPED_CHEST,
                Items.BARREL,
                Items.JUKEBOX,
                Items.BOOKSHELF,
                Items.CHISELED_BOOKSHELF,
                Items.NOTE_BLOCK,
                Items.LECTERN,
                Items.LOOM,
                Items.CARTOGRAPHY_TABLE,
                Items.FLETCHING_TABLE,
                Items.SMITHING_TABLE,
                Items.COMPOSTER,
                Items.BEEHIVE,
                Items.BEE_NEST,
                Items.DAYLIGHT_DETECTOR,
                Items.SHULKER_BOX,
                Items.LADDER
        );

        // Also register burn times for protected wooden blocks so burnTicks() still reports accurately
        // if queried explicitly, while fuelPreferenceRank() excludes them from automatic fuel choice.
        BURN_TICKS.put(Items.CRAFTING_TABLE, 300);
        BURN_TICKS.put(Items.CHEST, 300);
        BURN_TICKS.put(Items.TRAPPED_CHEST, 300);
        BURN_TICKS.put(Items.BARREL, 300);
        BURN_TICKS.put(Items.JUKEBOX, 300);
        BURN_TICKS.put(Items.BOOKSHELF, 300);
        BURN_TICKS.put(Items.CHISELED_BOOKSHELF, 300);
        BURN_TICKS.put(Items.NOTE_BLOCK, 300);
        BURN_TICKS.put(Items.LECTERN, 300);
        BURN_TICKS.put(Items.LOOM, 300);
        BURN_TICKS.put(Items.CARTOGRAPHY_TABLE, 300);
        BURN_TICKS.put(Items.FLETCHING_TABLE, 300);
        BURN_TICKS.put(Items.SMITHING_TABLE, 300);
        BURN_TICKS.put(Items.COMPOSTER, 300);
        BURN_TICKS.put(Items.BEEHIVE, 300);
        BURN_TICKS.put(Items.BEE_NEST, 300);
        BURN_TICKS.put(Items.DAYLIGHT_DETECTOR, 300);
        BURN_TICKS.put(Items.LADDER, 300);
        BURN_TICKS.put(Items.WOODEN_PICKAXE, 200);
        BURN_TICKS.put(Items.WOODEN_AXE, 200);
        BURN_TICKS.put(Items.WOODEN_SHOVEL, 200);
        BURN_TICKS.put(Items.WOODEN_HOE, 200);
        BURN_TICKS.put(Items.WOODEN_SWORD, 200);
        BURN_TICKS.put(Items.BOW, 300);
        BURN_TICKS.put(Items.CROSSBOW, 300);
        BURN_TICKS.put(Items.FISHING_ROD, 300);
    }

    private FuelCatalog() {
    }

    private static void registerFuel(Item item, int ticks, int rank) {
        BURN_TICKS.put(item, ticks);
        PREFERENCE_RANK.put(item, rank);
    }

    /**
     * Authoritative client-safe check for whether {@code stack} can be placed in a furnace fuel slot.
     */
    public static boolean isFuel(ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return false;
        }
        if (stack.has(DataComponents.COOKING_FUEL)) {
            return true;
        }
        return BURN_TICKS.containsKey(stack.getItem());
    }

    public static boolean isFuel(Item item) {
        if (item == null || item == Items.AIR) {
            return false;
        }
        return isFuel(new ItemStack(item));
    }

    /**
     * Client-safe burn time in ticks for a single unit of {@code item}, or {@code 0} if not fuel.
     */
    public static int burnTicks(Item item) {
        if (item == null || item == Items.AIR) {
            return 0;
        }
        Integer known = BURN_TICKS.get(item);
        if (known != null) {
            return known;
        }
        ItemStack probe = new ItemStack(item);
        if (probe.has(DataComponents.COOKING_FUEL)) {
            return UNKNOWN_FUEL_FALLBACK_TICKS;
        }
        return 0;
    }

    /**
     * Returns {@code true} if {@code item} is protected or non-fuel-intent (shulker boxes,
     * damageable tools/weapons/armor, workstations, chests, barrels, jukeboxes, bookshelves,
     * note blocks, banners, beds) and must never be auto-selected as furnace fuel.
     */
    public static boolean isProtectedFromAutoFuel(Item item) {
        if (item == null || item == Items.AIR) {
            return true;
        }
        if (PROTECTED_ITEMS.contains(item)) {
            return true;
        }
        ItemStack probe = new ItemStack(item);
        if (SupplyPlanner.isShulkerBox(probe)) {
            return true;
        }
        if (probe.isDamageableItem()) {
            return true;
        }
        if (item instanceof BlockItem bi) {
            if (bi.getBlock() instanceof ShulkerBoxBlock
                    || bi.getBlock() instanceof BannerBlock
                    || bi.getBlock() instanceof BedBlock) {
                return true;
            }
        }
        return false;
    }

    /**
     * Preference rank for automatic fuel selection (lower is preferred; {@link Integer#MAX_VALUE}
     * means excluded from automatic selection).
     */
    public static int fuelPreferenceRank(Item item) {
        if (item == null || isProtectedFromAutoFuel(item)) {
            return EXCLUDED_RANK;
        }
        Integer rank = PREFERENCE_RANK.get(item);
        if (rank != null) {
            return rank;
        }
        // Only allow explicitly ranked safe everyday fuels + unknown COOKING_FUEL items (conservative rank 200),
        // never random wooden furniture/decorative blocks not listed unless nothing else has COOKING_FUEL.
        return EXCLUDED_RANK;
    }

    public static boolean isAutoSelectableFuel(Item item) {
        return fuelPreferenceRank(item) < EXCLUDED_RANK && burnTicks(item) > 0;
    }

    /**
     * Computes total burn ticks available from auto-selectable fuels in {@code stock}.
     */
    public static long totalAvailableBurnTicks(Map<Item, Integer> stock) {
        if (stock == null || stock.isEmpty()) {
            return 0L;
        }
        long total = 0L;
        for (Map.Entry<Item, Integer> e : stock.entrySet()) {
            int count = e.getValue() != null ? e.getValue() : 0;
            if (count > 0 && isAutoSelectableFuel(e.getKey())) {
                total += (long) count * burnTicks(e.getKey());
            }
        }
        return total;
    }

    /**
     * Returns {@code true} if {@code stock} contains at least one regular (non-last-resort)
     * auto-selectable fuel item whose single-slot stack (up to 64 items) covers {@code requiredTicks}.
     */
    public static boolean hasSingleSlotFuelCovering(Map<Item, Integer> stock, long requiredTicks) {
        if (requiredTicks <= 0L) {
            return true;
        }
        if (stock == null || stock.isEmpty()) {
            return false;
        }
        for (Map.Entry<Item, Integer> e : stock.entrySet()) {
            Item item = e.getKey();
            int count = e.getValue() != null ? e.getValue() : 0;
            if (count <= 0) {
                continue;
            }
            int rank = fuelPreferenceRank(item);
            int perItem = burnTicks(item);
            if (rank >= LAST_RESORT_RANK || perItem <= 0) {
                continue;
            }
            long maxTicks = (long) Math.min(64, count) * perItem;
            if (maxTicks >= requiredTicks) {
                return true;
            }
        }
        return false;
    }

    /**
     * Selects a fuel combination from {@code availableFuel} that covers
     * {@code totalItemsToSmelt * 200} burn ticks with minimum wasted burn ticks, preferring safe
     * everyday fuels and excluding protected items. Returns an empty map if {@code totalItemsToSmelt <= 0}
     * or if {@code availableFuel} cannot cover the required burn ticks.
     */
    public static Map<Item, Integer> selectMinimalFuel(Map<Item, Integer> availableFuel, int totalItemsToSmelt) {
        if (totalItemsToSmelt <= 0 || availableFuel == null || availableFuel.isEmpty()) {
            return Collections.emptyMap();
        }
        long requiredTicks = (long) totalItemsToSmelt * TICKS_PER_SMELTED_ITEM;
        return selectMinimalFuelForTicks(availableFuel, requiredTicks);
    }

    /**
     * Selects a fuel combination covering at least {@code requiredTicks} burn ticks with minimum waste.
     */
    public static Map<Item, Integer> selectMinimalFuelForTicks(Map<Item, Integer> availableFuel, long requiredTicks) {
        if (requiredTicks <= 0L || availableFuel == null || availableFuel.isEmpty()) {
            return Collections.emptyMap();
        }

        List<FuelCandidate> regular = new ArrayList<>();
        List<FuelCandidate> lastResort = new ArrayList<>();
        for (Map.Entry<Item, Integer> e : availableFuel.entrySet()) {
            Item item = e.getKey();
            int count = e.getValue() != null ? e.getValue() : 0;
            if (count <= 0) {
                continue;
            }
            int rank = fuelPreferenceRank(item);
            int ticks = burnTicks(item);
            if (rank >= EXCLUDED_RANK || ticks <= 0) {
                continue;
            }
            FuelCandidate c = new FuelCandidate(item, count, ticks, rank);
            if (rank >= LAST_RESORT_RANK) {
                lastResort.add(c);
            } else {
                regular.add(c);
            }
        }

        // First try strictly safe everyday fuels (excluding scaffolding)
        Map<Item, Integer> result = solveMinimalWaste(regular, requiredTicks);
        if (!result.isEmpty()) {
            return result;
        }
        // Only if everyday fuels cannot cover the requirement, include last-resort fuels (e.g. scaffolding)
        if (!lastResort.isEmpty()) {
            List<FuelCandidate> combined = new ArrayList<>(regular.size() + lastResort.size());
            combined.addAll(regular);
            combined.addAll(lastResort);
            return solveMinimalWaste(combined, requiredTicks);
        }
        return Collections.emptyMap();
    }

    /**
     * Single-slot furnace-aware fuel selector: because a Minecraft furnace has only ONE fuel slot
     * (holding up to 64 of a single item type), prefers ONE fuel type that covers at least
     * {@code requiredTicks} in a single deposit with minimal waste, avoiding splitting small
     * batches across incompatible 100-tick fuels (like 1 leaf litter + 1 stick) that stall or burn
     * for zero smelting progress.
     */
    public static Map<Item, Integer> selectSingleSlotFuelForTicks(
            Map<Item, Integer> availableFuel,
            long requiredTicks,
            Item preferredExistingFuel
    ) {
        if (requiredTicks <= 0L || availableFuel == null || availableFuel.isEmpty()) {
            return Collections.emptyMap();
        }
        // 1. If the furnace fuel slot already holds a valid fuel type, top up that exact item first
        if (preferredExistingFuel != null && isAutoSelectableFuel(preferredExistingFuel)) {
            int have = availableFuel.getOrDefault(preferredExistingFuel, 0);
            int perItem = burnTicks(preferredExistingFuel);
            if (have > 0 && perItem > 0) {
                int need = (int) Math.min(64L, Math.min(have, (requiredTicks + perItem - 1L) / perItem));
                if (need > 0) {
                    return Collections.singletonMap(preferredExistingFuel, need);
                }
            }
        }

        // 2. Search for the best SINGLE regular fuel item type covering requiredTicks in one slot
        Item bestCovering = null;
        int bestCoveringQty = 0;
        long bestCoveringScore = Long.MAX_VALUE;
        int bestCoveringRank = Integer.MAX_VALUE;

        Item bestPartial = null;
        int bestPartialQty = 0;
        long bestPartialTicks = 0L;
        int bestPartialRank = Integer.MAX_VALUE;

        for (Map.Entry<Item, Integer> e : availableFuel.entrySet()) {
            Item item = e.getKey();
            int have = e.getValue() != null ? e.getValue() : 0;
            if (have <= 0) {
                continue;
            }
            int rank = fuelPreferenceRank(item);
            int perItem = burnTicks(item);
            if (rank >= LAST_RESORT_RANK || perItem <= 0) {
                continue;
            }
            int maxStack = Math.min(64, have);
            long maxTicks = (long) maxStack * perItem;
            if (maxTicks >= requiredTicks) {
                int qty = (int) ((requiredTicks + perItem - 1L) / perItem);
                long waste = (long) qty * perItem - requiredTicks;
                // Balance waste against fuel preference rank so abundant Coal/Charcoal (rank 10-15) beats
                // precious underground wood planks/logs (rank 50-60) for >= 3-item batches without wasting
                // a full coal on a 1-item batch when sticks/planks are available.
                long score = waste + (long) rank * 55L;
                boolean better = bestCovering == null
                        || score < bestCoveringScore
                        || (score == bestCoveringScore && (rank < bestCoveringRank || (rank == bestCoveringRank && qty < bestCoveringQty)));
                if (better) {
                    bestCovering = item;
                    bestCoveringQty = qty;
                    bestCoveringScore = score;
                    bestCoveringRank = rank;
                }
            } else if (maxTicks > bestPartialTicks || (maxTicks == bestPartialTicks && rank < bestPartialRank)) {
                bestPartial = item;
                bestPartialQty = maxStack;
                bestPartialTicks = maxTicks;
                bestPartialRank = rank;
            }
        }

        if (bestCovering != null) {
            return Collections.singletonMap(bestCovering, bestCoveringQty);
        }
        // 3. No single regular fuel covers all requiredTicks -> pick the single largest regular fuel stack
        //    (guaranteed >= 200 ticks when any single fuel has >=200 ticks, so it always completes >=1 item!)
        if (bestPartial != null && bestPartialTicks >= TICKS_PER_SMELTED_ITEM) {
            return Collections.singletonMap(bestPartial, bestPartialQty);
        }
        // 4. Fallback to full multi-fuel solver (handles last-resort fuels or chained 100-tick stacks)
        return selectMinimalFuelForTicks(availableFuel, requiredTicks);
    }

    private static Map<Item, Integer> solveMinimalWaste(List<FuelCandidate> candidates, long requiredTicks) {
        if (candidates.isEmpty()) {
            return Collections.emptyMap();
        }
        long totalCap = 0L;
        for (FuelCandidate c : candidates) {
            totalCap += (long) c.count * c.burnTicks;
        }
        if (totalCap < requiredTicks) {
            return Collections.emptyMap();
        }

        // Sort deterministically: best preference rank first, then higher burn ticks
        candidates.sort(Comparator.comparingInt((FuelCandidate c) -> c.rank)
                .thenComparingInt(c -> -c.burnTicks)
                .thenComparing(c -> c.item.toString()));

        Map<Item, Integer> selected = new LinkedHashMap<>();
        int[] remainingCounts = new int[candidates.size()];
        for (int i = 0; i < candidates.size(); i++) {
            remainingCounts[i] = candidates.get(i).count;
        }

        // Phase 1: For very large smelting batches (> 40,000 ticks = 200 items), greedily consume
        // bulk full multiples of preferred fuels down to <= 20,000 ticks so DP stays tiny and instant.
        long remainingTicks = requiredTicks;
        final long DP_THRESHOLD = 40_000L;
        if (remainingTicks > DP_THRESHOLD) {
            for (int i = 0; i < candidates.size() && remainingTicks > 20_000L; i++) {
                FuelCandidate c = candidates.get(i);
                long excessAboveBuffer = remainingTicks - 20_000L;
                int canUse = (int) Math.min(remainingCounts[i], excessAboveBuffer / c.burnTicks);
                if (canUse > 0) {
                    selected.merge(c.item, canUse, Integer::sum);
                    remainingCounts[i] -= canUse;
                    remainingTicks -= (long) canUse * c.burnTicks;
                }
            }
        }

        if (remainingTicks <= 0L) {
            return selected;
        }

        // Phase 2: Exact bounded knapsack DP in 50-tick units over remainingTicks.
        // All auto-selectable vanilla fuels are exact multiples of 50 ticks (50, 100, 150, 200, 300,
        // 1600, 2400, 4000, 16000, 20000); using ceil(ticks/50) also handles custom fuels safely.
        final int UNIT = 50;
        int targetUnits = (int) ((remainingTicks + UNIT - 1) / UNIT);
        int maxFuelUnits = 0;
        for (int i = 0; i < candidates.size(); i++) {
            if (remainingCounts[i] > 0) {
                maxFuelUnits = Math.max(maxFuelUnits, (candidates.get(i).burnTicks + UNIT - 1) / UNIT);
            }
        }
        int limit = targetUnits + maxFuelUnits;

        // Cost combines preference rank + slight item-count tie-breaker so 1 coal (1600) beats 16 sticks (1600)
        long[] bestScore = new long[limit + 1];
        Arrays.fill(bestScore, Long.MAX_VALUE);
        bestScore[0] = 0L;

        // Track parent transitions for reconstructing exact item counts
        List<int[]> bundles = new ArrayList<>(); // {candidateIdx, bundleQty, bundleUnits, bundleScore}
        for (int i = 0; i < candidates.size(); i++) {
            int rem = remainingCounts[i];
            if (rem <= 0) {
                continue;
            }
            FuelCandidate c = candidates.get(i);
            int unitSize = Math.max(1, c.burnTicks / UNIT);
            int maxUseful = Math.min(rem, (targetUnits + unitSize - 1) / unitSize);
            int k = 1;
            while (maxUseful > 0) {
                int take = Math.min(k, maxUseful);
                int units = take * unitSize;
                int score = take * (c.rank * 10 + 1);
                bundles.add(new int[]{i, take, units, score});
                maxUseful -= take;
                k <<= 1;
            }
        }

        int[][] prevState = new int[bundles.size()][limit + 1];
        for (int b = 0; b < bundles.size(); b++) {
            Arrays.fill(prevState[b], -1);
            int units = bundles.get(b)[2];
            int score = bundles.get(b)[3];
            for (int u = targetUnits - 1; u >= 0; u--) {
                if (bestScore[u] == Long.MAX_VALUE) {
                    continue;
                }
                int nextU = u + units;
                if (nextU > limit) {
                    continue;
                }
                long candScore = bestScore[u] + score;
                if (candScore < bestScore[nextU]) {
                    bestScore[nextU] = candScore;
                    prevState[b][nextU] = u;
                }
            }
        }

        // Find reachable state u >= targetUnits minimizing primary: waste (u - targetUnits), secondary: bestScore[u]
        int bestU = -1;
        for (int u = targetUnits; u <= limit; u++) {
            if (bestScore[u] != Long.MAX_VALUE) {
                bestU = u;
                break; // first reachable u >= targetUnits strictly minimizes waste!
            }
        }
        if (bestU < 0) {
            return Collections.emptyMap();
        }

        // Backtrack chosen bundles
        int curU = bestU;
        for (int b = bundles.size() - 1; b >= 0 && curU > 0; b--) {
            int prev = prevState[b][curU];
            if (prev >= 0) {
                int candIdx = bundles.get(b)[0];
                int qty = bundles.get(b)[1];
                selected.merge(candidates.get(candIdx).item, qty, Integer::sum);
                curU = prev;
            }
        }
        return selected;
    }

    private record FuelCandidate(Item item, int count, int burnTicks, int rank) {
    }
}
