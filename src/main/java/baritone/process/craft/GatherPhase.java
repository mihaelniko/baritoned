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
import baritone.api.pathing.goals.GoalBlock;
import baritone.api.pathing.goals.GoalComposite;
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
    }

    public void reset() {
        this.targetItem = null;
        this.targetTotalInInventory = 0;
        this.sourceBlocks = Collections.emptyList();
        this.sourceLookup = null;
        this.knownTargets.clear();
        this.blacklist.clear();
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

        // 1. Stop immediately once inventory holds required count
        if (countInventoryItem(ctx, targetItem) >= targetTotalInInventory) {
            baritone.getInputOverrideHandler().clearAllKeys();
            return TickResult.done();
        }

        // 2. Hard per-target timeout
        long elapsedTicks = ctx.world().getGameTime() - startTick;
        long maxTicks = Math.max(20L, (long) timeoutSeconds * 20L);
        if (elapsedTicks > maxTicks) {
            baritone.getInputOverrideHandler().clearAllKeys();
            return TickResult.failed();
        }

        // 3. Blacklist unreachable closest target (or connected vein) on calcFailed
        if (calcFailed && !knownTargets.isEmpty()) {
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

        // 4. Pick up nearby matching ItemEntity drops first
        BlockPos dropPos = findNearestMatchingDrop(ctx, targetItem);
        if (dropPos != null) {
            baritone.getInputOverrideHandler().clearAllKeys();
            return TickResult.inProgress(new PathingCommandContext(
                    new GoalBlock(dropPos),
                    PathingCommandType.REVALIDATE_GOAL_AND_PATH,
                    new CalculationContext(baritone, true)
            ));
        }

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
                baritone.getInputOverrideHandler().clearAllKeys();
                baritone.getLookBehavior().updateTarget(nearestRot, true);
                MovementHelper.switchToBestToolFor(ctx, ctx.world().getBlockState(nearestReachable));
                boolean aimReady = !Baritone.settings().slewRateAiming.value
                        || baritone.getLookBehavior().isAimSettled(6.0);
                if (aimReady && ctx.isLookingAt(nearestReachable)) {
                    baritone.getInputOverrideHandler().setInputForceState(Input.CLICK_LEFT, true);
                }
                return TickResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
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
                new CalculationContext(baritone, true)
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

    private static BlockPos findNearestMatchingDrop(IPlayerContext ctx, Item targetItem) {
        BetterBlockPos feet = ctx.playerFeet();
        BlockPos best = null;
        double bestDistSq = DROP_PICKUP_RADIUS_SQ;
        for (Entity e : ctx.entities()) {
            if (e instanceof ItemEntity ie && !ie.getItem().isEmpty() && ie.getItem().is(targetItem)) {
                double d = ie.blockPosition().distSqr(feet);
                if (d <= bestDistSq) {
                    bestDistSq = d;
                    best = ie.blockPosition();
                }
            }
        }
        return best;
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
