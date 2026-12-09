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

import baritone.Baritone;
import baritone.api.pathing.goals.Goal;
import baritone.api.pathing.goals.GoalComposite;
import baritone.api.pathing.goals.GoalNear;
import baritone.api.pathing.goals.GoalTwoBlocks;
import baritone.api.process.PathingCommand;
import baritone.api.process.PathingCommandType;
import baritone.api.utils.*;
import baritone.api.utils.input.Input;
import baritone.cache.FasterWorldScanner;
import baritone.pathing.movement.CalculationContext;
import baritone.pathing.movement.MovementHelper;
import baritone.process.mine.OreVeinClusterer;
import baritone.utils.PathingCommandContext;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

import java.util.*;

/**
 * Self-contained bounded raw-material gathering phase executed inside {@code CraftProcess}
 * when {@code craftAutoGather} (or {@code --gather}) is enabled.
 * <p>
 * Deliberately never delegates to {@link baritone.process.MineProcess#mine}, preserving 100% of
 * any paused underlying {@link baritone.process.MineProcess} targets, blacklist, and strip-mine
 * lattice state when preempted by autonomous tool crafting.
 */
public final class GatherPhase {

    public static final int SEARCH_RADIUS_BLOCKS = 64;
    public static final int SEARCH_RADIUS_CHUNKS = 4;
    public static final int RESCAN_INTERVAL_TICKS = 20;
    public static final int DROP_PICKUP_RADIUS_SQ = 16 * 16;

    public enum Status {
        IN_PROGRESS,
        DONE,
        FAILED
    }

    public record TickResult(Status status, PathingCommand command) {
        public static TickResult inProgress(PathingCommand cmd) {
            return new TickResult(Status.IN_PROGRESS, cmd);
        }

        public static TickResult done() {
            return new TickResult(Status.DONE, new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
        }

        public static TickResult failed() {
            return new TickResult(Status.FAILED, new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
        }
    }

    private Item targetItem;
    private int targetTotalInInventory;
    private List<Block> sourceBlocks = Collections.emptyList();
    private BlockOptionalMetaLookup sourceLookup;
    private boolean preferVeinClustering;
    private long startTick;
    private int ticksSinceScan;

    private final List<BlockPos> knownTargets = new ArrayList<>();
    private final LongOpenHashSet blacklist = new LongOpenHashSet();
    private final LongOpenHashSet directMineSkip = new LongOpenHashSet();
    private final Set<Integer> unreachableDropIds = new HashSet<>();
    private int currentDropEntityId = -1;
    private BlockPos currentDirectTarget;
    private int directTargetTicks;
    private int directLookMissTicks;
    private int toolSwapCooldown;

    /**
     * Resolves effective auto-gather gating: an explicit command flag ({@code --gather} /
     * {@code --no-gather}) overrides the global {@code craftAutoGather} setting.
     */
    public static boolean isEffectiveGatherEnabled(Boolean gatherOverride, boolean settingCraftAutoGather) {
        return gatherOverride != null ? gatherOverride : settingCraftAutoGather;
    }

    public void start(CraftStep gatherStep, int baselineInventoryCount, long currentGameTick) {
        Objects.requireNonNull(gatherStep, "gatherStep");
        this.targetItem = gatherStep.gatherTargetItem();
        this.targetTotalInInventory = Math.max(0, baselineInventoryCount) + Math.max(1, gatherStep.gatherTargetCount());
        this.sourceBlocks = gatherStep.gatherSourceBlocks();
        this.sourceLookup = this.sourceBlocks.isEmpty()
                ? null
                : new BlockOptionalMetaLookup(this.sourceBlocks.toArray(new Block[0]));
        this.preferVeinClustering = gatherStep.gatherPreferVeinClustering();
        this.startTick = currentGameTick;
        this.ticksSinceScan = RESCAN_INTERVAL_TICKS;
        this.knownTargets.clear();
        this.blacklist.clear();
        this.directMineSkip.clear();
        this.unreachableDropIds.clear();
        this.currentDropEntityId = -1;
        this.currentDirectTarget = null;
        this.directTargetTicks = 0;
        this.directLookMissTicks = 0;
        this.toolSwapCooldown = 0;
    }

    public void reset() {
        this.targetItem = null;
        this.targetTotalInInventory = 0;
        this.sourceBlocks = Collections.emptyList();
        this.sourceLookup = null;
        this.knownTargets.clear();
        this.blacklist.clear();
        this.directMineSkip.clear();
        this.unreachableDropIds.clear();
        this.currentDropEntityId = -1;
        this.currentDirectTarget = null;
        this.directTargetTicks = 0;
        this.directLookMissTicks = 0;
        this.toolSwapCooldown = 0;
    }

    public Item targetItem() {
        return targetItem;
    }

    public int targetTotalInInventory() {
        return targetTotalInInventory;
    }

    public TickResult tick(
            Baritone baritone,
            IPlayerContext ctx,
            boolean calcFailed,
            boolean isSafeToCancel,
            int timeoutSeconds
    ) {
        if (targetItem == null || sourceLookup == null || ctx == null || ctx.player() == null || ctx.world() == null) {
            return TickResult.failed();
        }
        if (!(ctx.player().containerMenu instanceof InventoryMenu)) {
            WorkstationSession.safeCloseMenu(ctx, ctx.playerController());
            return TickResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
        }

        if (toolSwapCooldown > 0) {
            toolSwapCooldown--;
        }
        // 1. Stop immediately once inventory holds required count and any active movement has settled
        if (countInventoryItem(ctx, targetItem) >= targetTotalInInventory) {
            baritone.getInputOverrideHandler().clearAllKeys();
            if (!isSafeToCancel) {
                return TickResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
            }
            return TickResult.done();
        }

        // 2. Hard per-target timeout
        long elapsedTicks = ctx.world().getGameTime() - startTick;
        long maxTicks = Math.max(20L, (long) timeoutSeconds * 20L);
        if (elapsedTicks > maxTicks) {
            baritone.getInputOverrideHandler().clearAllKeys();
            return TickResult.failed();
        }

        // 3. Blacklist unreachable drop or closest target (or connected vein) on calcFailed
        if (calcFailed) {
            if (currentDropEntityId >= 0) {
                unreachableDropIds.add(currentDropEntityId);
                currentDropEntityId = -1;
            } else if (!knownTargets.isEmpty()) {
                BetterBlockPos feet = ctx.playerFeet();
                BlockPos closest = knownTargets.stream()
                        .min(Comparator.comparingDouble(p -> p.distSqr(feet)))
                        .orElse(null);
                if (closest != null) {
                    List<BlockPos> toBlacklist = preferVeinClustering
                            ? OreVeinClusterer.extractConnectedVein(closest, knownTargets)
                            : Collections.singletonList(closest);
                    for (BlockPos p : toBlacklist) {
                        blacklist.add(p.asLong());
                    }
                    knownTargets.removeIf(p -> blacklist.contains(p.asLong()));
                }
            }
        }

        // 4. Pick up nearby matching ItemEntity drops first (using GoalNear r=1 so drops atop 1-block ledges don't require pillaring)
        ItemEntity dropEntity = findNearestMatchingDrop(ctx, targetItem, unreachableDropIds);
        if (dropEntity != null) {
            currentDropEntityId = dropEntity.getId();
            baritone.getInputOverrideHandler().clearAllKeys();
            return TickResult.inProgress(new PathingCommandContext(
                    new GoalNear(dropEntity.blockPosition(), 1),
                    PathingCommandType.REVALIDATE_GOAL_AND_PATH,
                    buildCalculationContext(baritone)
            ));
        }
        currentDropEntityId = -1;

        // 5. Prune already-broken blocks & rescan periodically via FasterWorldScanner
        knownTargets.removeIf(p -> blacklist.contains(p.asLong()) || !matchesSourceBlock(ctx.world().getBlockState(p)));
        ticksSinceScan++;
        if (knownTargets.isEmpty() || ticksSinceScan >= RESCAN_INTERVAL_TICKS) {
            ticksSinceScan = 0;
            rescan(ctx);
        }

        if (knownTargets.isEmpty()) {
            baritone.getInputOverrideHandler().clearAllKeys();
            return TickResult.failed();
        }

        // 6. Mine directly in place if a target block is within reach right now
        if (isSafeToCancel) {
            double reach = ctx.playerController().getBlockReachDistance();
            BetterBlockPos feet = ctx.playerFeet();
            BlockPos nearestReachable = null;
            Rotation nearestRot = null;
            double bestDistSq = Double.POSITIVE_INFINITY;

            for (BlockPos pos : knownTargets) {
                if (directMineSkip.contains(pos.asLong())) {
                    continue;
                }
                double d = pos.distSqr(feet);
                if (d > (reach + 1.5) * (reach + 1.5) || d >= bestDistSq) {
                    continue;
                }
                BlockState state = ctx.world().getBlockState(pos);
                if (!matchesSourceBlock(state)) {
                    continue;
                }
                Optional<Rotation> rot = RotationUtils.reachable(ctx, pos, reach);
                if (rot.isPresent()) {
                    bestDistSq = d;
                    nearestReachable = pos;
                    nearestRot = rot.get();
                }
            }
            if (nearestReachable != null) {
                if (!nearestReachable.equals(currentDirectTarget)) {
                    currentDirectTarget = nearestReachable.immutable();
                    directTargetTicks = 0;
                    directLookMissTicks = 0;
                }
                directTargetTicks++;

                BlockState targetState = ctx.world().getBlockState(nearestReachable);
                // Ensure the best tool (even if freshly crafted into main inventory 9..35) is on the hotbar
                if (pullBetterToolToHotbarIfNeeded(baritone, ctx, targetState)) {
                    return TickResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
                }

                baritone.getInputOverrideHandler().clearAllKeys();
                baritone.getLookBehavior().updateTarget(nearestRot, true);
                MovementHelper.switchToBestToolFor(ctx, targetState);
                boolean aimReady = !Baritone.settings().slewRateAiming.value
                        || baritone.getLookBehavior().isAimSettled(6.0);
                if (aimReady && ctx.isLookingAt(nearestReachable)) {
                    directLookMissTicks = 0;
                    baritone.getInputOverrideHandler().setInputForceState(Input.CLICK_LEFT, true);
                } else {
                    directLookMissTicks++;
                }
                if (directLookMissTicks >= 16 || directTargetTicks >= 160) {
                    // Direct raycast obstructed or stuck -> fall back to pathing closer via GoalTwoBlocks
                    directMineSkip.add(nearestReachable.asLong());
                    currentDirectTarget = null;
                    directTargetTicks = 0;
                    directLookMissTicks = 0;
                } else {
                    return TickResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
                }
            } else {
                currentDirectTarget = null;
                directTargetTicks = 0;
                directLookMissTicks = 0;
            }
        }

        // 7. Path toward best targets via GoalComposite (GoalTwoBlocks / GoalBlock) with breaking enabled
        baritone.getInputOverrideHandler().clearAllKeys();
        List<BlockPos> selectedTargets = preferVeinClustering
                ? OreVeinClusterer.selectGoalTargets(knownTargets, ctx.playerFeet(), 24)
                : selectNearestTargets(knownTargets, ctx.playerFeet(), 24);

        Goal[] goals = new Goal[selectedTargets.size()];
        for (int i = 0; i < selectedTargets.size(); i++) {
            BlockPos p = selectedTargets.get(i);
            goals[i] = new GoalTwoBlocks(p);
        }
        Goal composite = goals.length == 1 ? goals[0] : new GoalComposite(goals);
        return TickResult.inProgress(new PathingCommandContext(
                composite,
                PathingCommandType.REVALIDATE_GOAL_AND_PATH,
                buildCalculationContext(baritone)
        ));
    }

    private void rescan(IPlayerContext ctx) {
        knownTargets.clear();
        List<BlockPos> scanned = FasterWorldScanner.INSTANCE.scanChunkRadius(
                ctx, sourceLookup, 64, 10, SEARCH_RADIUS_CHUNKS);
        if (scanned == null || scanned.isEmpty()) {
            return;
        }
        BetterBlockPos feet = ctx.playerFeet();
        long maxDistSq = (long) SEARCH_RADIUS_BLOCKS * SEARCH_RADIUS_BLOCKS;
        for (BlockPos pos : scanned) {
            if (blacklist.contains(pos.asLong())) {
                continue;
            }
            if (pos.distSqr(feet) > maxDistSq) {
                continue;
            }
            if (matchesSourceBlock(ctx.world().getBlockState(pos))) {
                knownTargets.add(pos.immutable());
            }
        }
    }

    private boolean matchesSourceBlock(BlockState state) {
        if (state == null || state.isAir()) {
            return false;
        }
        Block block = state.getBlock();
        for (Block b : sourceBlocks) {
            if (b == block) {
                return true;
            }
        }
        return false;
    }

    private static List<BlockPos> selectNearestTargets(List<BlockPos> all, BetterBlockPos feet, int max) {
        List<BlockPos> sorted = new ArrayList<>(all);
        sorted.sort(Comparator.comparingDouble(p -> p.distSqr(feet)));
        return sorted.size() <= max ? sorted : sorted.subList(0, max);
    }

    private CalculationContext buildCalculationContext(Baritone baritone) {
        // Never allow Baritone's pathfinder to spend the gathered material itself (e.g. cobblestone,
        // dirt, stone, netherrack) as throwaway scaffolding blocks while gathering it!
        if (targetItem instanceof BlockItem blockItem
                && Baritone.settings().acceptableThrowawayItems.value.contains(blockItem.getBlock())) {
            return CalculationContext.withoutThrowaway(baritone, true);
        }
        return new CalculationContext(baritone, true);
    }

    private static ItemEntity findNearestMatchingDrop(IPlayerContext ctx, Item targetItem, Set<Integer> unreachableIds) {
        BetterBlockPos feet = ctx.playerFeet();
        ItemEntity best = null;
        double bestDistSq = DROP_PICKUP_RADIUS_SQ;
        for (Entity e : ctx.entities()) {
            if (e instanceof ItemEntity ie && ie.isAlive()
                    && !unreachableIds.contains(ie.getId())
                    && !ie.getItem().isEmpty() && ie.getItem().is(targetItem)) {
                double d = ie.blockPosition().distSqr(feet);
                if (d <= bestDistSq) {
                    bestDistSq = d;
                    best = ie;
                }
            }
        }
        return best;
    }

    private boolean pullBetterToolToHotbarIfNeeded(Baritone baritone, IPlayerContext ctx, BlockState targetState) {
        if (baritone == null || ctx == null || ctx.player() == null || targetState == null || toolSwapCooldown > 0) {
            return false;
        }
        if (!(ctx.player().containerMenu instanceof InventoryMenu invMenu) || !invMenu.getCarried().isEmpty()) {
            return false;
        }
        List<ItemStack> inv = ctx.player().getInventory().getNonEquipmentItems();
        int limit = Math.min(36, inv.size());
        float bestHotbarSpeed = 0.0f;
        boolean hotbarHasCorrect = false;
        int emptyHotbarSlot = -1;
        for (int i = 0; i < Math.min(9, limit); i++) {
            ItemStack s = inv.get(i);
            if (s == null || s.isEmpty()) {
                if (emptyHotbarSlot < 0) {
                    emptyHotbarSlot = i;
                }
                continue;
            }
            boolean correct = !targetState.requiresCorrectToolForDrops() || s.isCorrectToolForDrops(targetState);
            float speed = s.getDestroySpeed(targetState);
            if (correct && (!hotbarHasCorrect || speed > bestHotbarSpeed)) {
                hotbarHasCorrect = true;
                bestHotbarSpeed = speed;
            }
        }
        int bestMainSlot = -1;
        float bestMainSpeed = bestHotbarSpeed;
        for (int i = 9; i < limit; i++) {
            ItemStack s = inv.get(i);
            if (s == null || s.isEmpty()) {
                continue;
            }
            boolean correct = !targetState.requiresCorrectToolForDrops() || s.isCorrectToolForDrops(targetState);
            float speed = s.getDestroySpeed(targetState);
            if (correct && (!hotbarHasCorrect || speed > bestMainSpeed + 0.5f)) {
                hotbarHasCorrect = true;
                bestMainSpeed = speed;
                bestMainSlot = i;
            }
        }
        if (bestMainSlot >= 9) {
            int destHotbar = emptyHotbarSlot >= 0 ? emptyHotbarSlot : 0;
            // Atomic single-packet SWAP directly on InventoryMenu (works even when allowInventory == false!)
            ctx.playerController().windowClick(
                    invMenu.containerId,
                    bestMainSlot,
                    destHotbar,
                    net.minecraft.world.inventory.ContainerInput.SWAP,
                    ctx.player()
            );
            ctx.player().getInventory().setSelectedSlot(destHotbar);
            toolSwapCooldown = 4;
            return true;
        }
        return false;
    }

    public static int countInventoryItem(IPlayerContext ctx, Item item) {
        if (ctx == null || ctx.player() == null || item == null) {
            return 0;
        }
        int total = 0;
        List<ItemStack> inv = ctx.player().getInventory().getNonEquipmentItems();
        for (int i = 0; i < Math.min(36, inv.size()); i++) {
            ItemStack s = inv.get(i);
            if (s != null && !s.isEmpty() && s.is(item)) {
                total += s.getCount();
            }
        }
        return total;
    }
}
