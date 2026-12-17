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

package baritone.process;

import baritone.Baritone;
import baritone.api.BaritoneAPI;
import baritone.api.pathing.goals.*;
import baritone.api.process.ICraftProcess;
import baritone.api.process.IMineProcess;
import baritone.api.process.PathingCommand;
import baritone.api.process.PathingCommandType;
import baritone.api.utils.*;
import baritone.api.utils.input.Input;
import baritone.behavior.LookBehavior;
import baritone.cache.CachedChunk;
import baritone.pathing.movement.CalculationContext;
import baritone.pathing.movement.MovementHelper;
import baritone.process.mine.OreVeinClusterer;
import baritone.process.mine.StripMinePlanner;
import baritone.process.supply.SupplyPlanner;
import baritone.utils.BaritoneProcessHelper;
import baritone.utils.BlockStateInterface;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.AirBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongConsumer;
import java.util.stream.Collectors;

import static baritone.api.pathing.movement.ActionCosts.COST_INF;

/**
 * Mine blocks of a certain type
 *
 * @author leijurv
 */
public final class MineProcess extends BaritoneProcessHelper implements IMineProcess {

    private volatile BlockOptionalMetaLookup filter;
    private volatile List<BlockPos> knownOreLocations;
    private List<BlockPos> blacklist; // inaccessible
    private LongOpenHashSet blacklistSet = new LongOpenHashSet();
    private final Object blacklistLock = new Object();
    private final LongOpenHashSet activeVein = new LongOpenHashSet();
    private Map<BlockPos, Long> anticipatedDrops;
    private BlockPos branchPoint;
    private GoalRunAway branchPointRunaway;
    private StripMinePlanner stripMinePlanner;
    private int consecutiveStripFailures;
    private BlockPos lastLegitScanPos;
    private int desiredQuantity;
    private int tickCount;
    private final AtomicBoolean scanInFlight = new AtomicBoolean(false);
    private final AtomicInteger mineSessionGen = new AtomicInteger(0);

    public MineProcess(Baritone baritone) {
        super(baritone);
    }

    @Override
    public boolean isActive() {
        return filter != null;
    }

    @Override
    public PathingCommand onTick(boolean calcFailed, boolean isSafeToCancel) {
        if (desiredQuantity > 0) {
            int curr = ctx.player().getInventory().getNonEquipmentItems().stream()
                    .filter(stack -> filter.has(stack))
                    .mapToInt(ItemStack::getCount).sum();
            if (curr >= desiredQuantity) {
                logDirect("Have " + curr + " valid items");
                cancel();
                return null;
            }
        }
        if (calcFailed) {
            if (!knownOreLocations.isEmpty() && Baritone.settings().blacklistClosestOnFailure.value) {
                logDirect("Unable to find any path to " + filter + ", blacklisting presumably unreachable closest instance...");
                if (Baritone.settings().notificationOnMineFail.value) {
                    logNotification("Unable to find any path to " + filter + ", blacklisting presumably unreachable closest instance...", true);
                }
                List<BlockPos> toBlacklist = new ArrayList<>();
                if (Baritone.settings().mineVeinClustering.value && !activeVein.isEmpty()) {
                    // Blacklist only the active committed vein that actually failed, not an unrelated vein
                    var it = activeVein.iterator();
                    while (it.hasNext()) {
                        toBlacklist.add(BlockPos.of(it.nextLong()));
                    }
                    activeVein.clear();
                } else {
                    Optional<BlockPos> closest = knownOreLocations.stream().min(Comparator.comparingDouble(ctx.playerFeet()::distSqr));
                    if (closest.isPresent()) {
                        toBlacklist = Baritone.settings().mineVeinClustering.value
                                ? OreVeinClusterer.extractConnectedVein(closest.get(), knownOreLocations)
                                : Collections.singletonList(closest.get());
                    }
                }
                synchronized (blacklistLock) {
                    for (BlockPos p : toBlacklist) {
                        if (blacklistSet.add(p.asLong())) {
                            blacklist.add(p);
                        }
                    }
                    knownOreLocations.removeIf(p -> blacklistSet.contains(p.asLong()));
                }
            } else if (knownOreLocations.isEmpty() && stripMinePlanner != null && Baritone.settings().mineStripLattice.value) {
                consecutiveStripFailures++;
                if (consecutiveStripFailures >= 8) {
                    logDirect("Unable to reach strip mine waypoints after " + consecutiveStripFailures + " attempts, canceling mine");
                    cancel();
                    return null;
                }
                // Skip blocked strip waypoint and advance to the next parallel lane
                stripMinePlanner.advanceWaypoint();
            } else {
                logDirect("Unable to find any path to " + filter + ", canceling mine");
                if (Baritone.settings().notificationOnMineFail.value) {
                    logNotification("Unable to find any path to " + filter + ", canceling mine", true);
                }
                cancel();
                return null;
            }
        } else if (!knownOreLocations.isEmpty()) {
            consecutiveStripFailures = 0;
        }

        if (Baritone.settings().autoSupply.value
                && baritone.getSupplyProcess() != null
                && !baritone.getSupplyProcess().isSupplying()
                && SupplyPlanner.countFreeSlots(ctx.player().getInventory().getNonEquipmentItems())
                        <= Baritone.settings().supplyOffloadFreeSlotThreshold.value) {
            Set<Item> keep = new HashSet<>();
            keep.add(Items.TORCH);
            keep.add(Items.SOUL_TORCH);
            keep.add(Items.COPPER_TORCH);
            keep.add(Items.WATER_BUCKET);
            keep.add(Items.POWDER_SNOW_BUCKET);
            keep.add(Items.COBBLESTONE);
            baritone.getSupplyProcess().requestOffload(keep);
        }

        if (Baritone.settings().autoCraftTools.value
                && baritone.getCraftProcess() != null
                && baritone.getCraftProcess().pollToolReplacement(inferToolKind(filter))) {
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        updateLoucaSystem();
        int mineGoalUpdateInterval = Baritone.settings().mineGoalUpdateInterval.value;
        List<BlockPos> curr = new ArrayList<>(knownOreLocations);
        // rescan does nothing in legit mode, so don't copy the chunk provider and spin up a thread for it to do nothing
        if (mineGoalUpdateInterval != 0 && tickCount++ % mineGoalUpdateInterval == 0 && !Baritone.settings().legitMine.value) { // big brain
            if (scanInFlight.compareAndSet(false, true)) {
                final int gen = mineSessionGen.get();
                final List<BlockPos> scanSnapshot = curr;
                CalculationContext context = new CalculationContext(baritone, true);
                List<BlockPos> dropped = droppedItemsScan();
                List<BlockPos> blacklistSnapshot;
                synchronized (blacklistLock) {
                    blacklistSnapshot = new ArrayList<>(blacklist);
                }
                Baritone.getExecutor().execute(() -> {
                    try {
                        rescan(gen, scanSnapshot, dropped, blacklistSnapshot, context);
                    } finally {
                        scanInFlight.set(false);
                    }
                });
            }
        }
        if (Baritone.settings().legitMine.value) {
            if (!addNearby()) {
                cancel();
                return null;
            }
            curr = new ArrayList<>(knownOreLocations);
        }
        baritone.getInputOverrideHandler().clearAllKeys();
        // Direct in-reach harvester: when standing on the ground within reach of an active-vein block
        // (especially trunk/overhead tree logs), chop bottom-to-top from the ground without pillaring
        // or wandering off to other trees. Also clears obstructing leaves blocking sightline to logs.
        PathingCommand directMine = tryDirectInReachHarvest(curr, isSafeToCancel);
        if (directMine != null) {
            return directMine;
        }
        PathingCommand command = updateGoal();
        if (command == null) {
            // none in range
            // maybe say something in chat? (ahem impact)
            cancel();
            return null;
        }
        return command;
    }

    private PathingCommand tryDirectInReachHarvest(List<BlockPos> curr, boolean isSafeToCancel) {
        if (!isSafeToCancel || !ctx.player().onGround() || filter == null || curr.isEmpty()) {
            return null;
        }
        BlockStateInterface bsi = baritone.bsi != null ? baritone.bsi : new BlockStateInterface(ctx);
        BetterBlockPos feet = ctx.playerFeet();
        Vec3 eyes = ctx.playerHead();
        double reach = ctx.playerController().getBlockReachDistance();
        double maxSearchDistSq = (reach + 1.0) * (reach + 1.0);
        boolean veinClustering = Baritone.settings().mineVeinClustering.value;
        boolean treeMode = isTreeLogFilter(filter);

        // Gather live blocks from committed activeVein first (if any), else from curr
        List<BlockPos> candidates = new ArrayList<>();
        if (veinClustering && !activeVein.isEmpty()) {
            var it = activeVein.iterator();
            while (it.hasNext()) {
                BlockPos pos = BlockPos.of(it.nextLong());
                if (eyes.distanceToSqr(VecUtils.getBlockPosCenter(pos)) <= maxSearchDistSq) {
                    BlockState state = bsi.get0(pos);
                    if (filter.has(state) && !MovementHelper.avoidBreaking(bsi, pos.getX(), pos.getY(), pos.getZ(), state)) {
                        // Never dig straight beneath own feet via direct harvester; let MovementDownward check fall/lava safety
                        if (pos.getY() >= feet.y || pos.getX() != feet.x || pos.getZ() != feet.z) {
                            candidates.add(pos);
                        }
                    }
                }
            }
        }
        if (candidates.isEmpty()) {
            for (BlockPos pos : curr) {
                if (eyes.distanceToSqr(VecUtils.getBlockPosCenter(pos)) <= maxSearchDistSq) {
                    BlockState state = bsi.get0(pos);
                    if (filter.has(state) && !MovementHelper.avoidBreaking(bsi, pos.getX(), pos.getY(), pos.getZ(), state)) {
                        if (pos.getY() >= feet.y || pos.getX() != feet.x || pos.getZ() != feet.z) {
                            candidates.add(pos);
                        }
                    }
                }
            }
        }
        if (candidates.isEmpty()) {
            return null;
        }
        // Harvest bottom-to-top, then nearest to eyes, for smooth natural pitch motion and no floating trunks
        candidates.sort(Comparator.comparingInt((BlockPos p) -> p.getY())
                .thenComparingDouble(p -> eyes.distanceToSqr(VecUtils.getBlockPosCenter(p))));

        BlockPos leafBlockedLog = null;
        for (BlockPos pos : candidates) {
            Optional<Rotation> rot = RotationUtils.reachable(ctx, pos);
            if (rot.isPresent()) {
                // Commit to this block's vein if not yet committed so we finish the whole tree/vein
                if (veinClustering && activeVein.isEmpty()) {
                    for (BlockPos v : OreVeinClusterer.extractConnectedVein(pos, curr)) {
                        activeVein.add(v.asLong());
                    }
                }
                BlockState state = ctx.world().getBlockState(pos);
                baritone.getLookBehavior().updateTarget(rot.get(), true);
                MovementHelper.switchToBestToolFor(ctx, state);
                if (ctx.isLookingAt(pos) || (ctx.getSelectedBlock().isEmpty() && LookBehavior.isWithinTolerance(ctx.playerRotations(), rot.get(), 4.0f))) {
                    baritone.getInputOverrideHandler().setInputForceState(Input.CLICK_LEFT, true);
                }
                return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
            }
            if (treeMode && leafBlockedLog == null) {
                leafBlockedLog = pos;
            }
        }

        // If standing under/beside a tree and leaves obstruct the sightline to an in-reach log, clear the leaf first
        if (leafBlockedLog != null) {
            Rotation toLog = RotationUtils.calcRotationFromVec3d(eyes, VecUtils.getBlockPosCenter(leafBlockedLog), ctx.playerRotations());
            HitResult hit = RayTraceUtils.rayTraceTowards(ctx.player(), toLog, reach);
            if (hit != null && hit.getType() == HitResult.Type.BLOCK) {
                BlockPos blocker = ((BlockHitResult) hit).getBlockPos();
                BlockState blockerState = bsi.get0(blocker);
                if (blockerState.getBlock() instanceof LeavesBlock
                        && !MovementHelper.avoidBreaking(bsi, blocker.getX(), blocker.getY(), blocker.getZ(), blockerState)) {
                    Optional<Rotation> leafRot = RotationUtils.reachable(ctx, blocker);
                    if (leafRot.isPresent()) {
                        baritone.getLookBehavior().updateTarget(leafRot.get(), true);
                        MovementHelper.switchToBestToolFor(ctx, blockerState);
                        if (ctx.isLookingAt(blocker)) {
                            baritone.getInputOverrideHandler().setInputForceState(Input.CLICK_LEFT, true);
                        }
                        return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
                    }
                }
            }
        }
        return null;
    }

    private static boolean isTreeLogFilter(BlockOptionalMetaLookup lookup) {
        if (lookup == null) {
            return false;
        }
        for (BlockOptionalMeta bom : lookup.blocks()) {
            if (bom.getBlock().defaultBlockState().is(BlockTags.LOGS)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isSurfaceNonOreFilter(BlockOptionalMetaLookup lookup) {
        if (lookup == null) {
            return false;
        }
        for (BlockOptionalMeta bom : lookup.blocks()) {
            Block b = bom.getBlock();
            BlockState st = b.defaultBlockState();
            if (st.is(BlockTags.LOGS) || st.is(BlockTags.LEAVES) || st.is(BlockTags.SAND)
                    || st.is(BlockTags.DIRT) || b == Blocks.CLAY || b == Blocks.GRAVEL
                    || b == Blocks.SNOW_BLOCK || b == Blocks.ICE || b == Blocks.PACKED_ICE) {
                return true;
            }
        }
        return false;
    }

    private static ICraftProcess.ToolKind inferToolKind(BlockOptionalMetaLookup lookup) {
        if (lookup != null) {
            int axe = 0;
            int shovel = 0;
            int total = 0;
            for (BlockOptionalMeta bom : lookup.blocks()) {
                BlockState st = bom.getBlock().defaultBlockState();
                total++;
                if (st.is(BlockTags.MINEABLE_WITH_AXE) || st.is(BlockTags.LOGS)) {
                    axe++;
                } else if (st.is(BlockTags.MINEABLE_WITH_SHOVEL)) {
                    shovel++;
                }
            }
            if (total > 0 && axe == total) {
                return ICraftProcess.ToolKind.AXE;
            }
            if (total > 0 && shovel == total) {
                return ICraftProcess.ToolKind.SHOVEL;
            }
        }
        return ICraftProcess.ToolKind.PICKAXE;
    }


    private void updateLoucaSystem() {
        Map<BlockPos, Long> copy = new HashMap<>(anticipatedDrops);
        ctx.getSelectedBlock().ifPresent(pos -> {
            if (knownOreLocations.contains(pos)) {
                copy.put(pos, System.currentTimeMillis() + Baritone.settings().mineDropLoiterDurationMSThanksLouca.value);
            }
        });
        // elaborate dance to avoid concurrentmodificationexcepption since rescan thread reads this
        // don't want to slow everything down with a gross lock do we now
        for (BlockPos pos : anticipatedDrops.keySet()) {
            if (copy.get(pos) < System.currentTimeMillis()) {
                copy.remove(pos);
            }
        }
        anticipatedDrops = copy;
    }

    @Override
    public void onLostControl() {
        mine(0, (BlockOptionalMetaLookup) null);
    }

    @Override
    public String displayName0() {
        return "Mine " + filter;
    }

    private PathingCommand updateGoal() {
        BlockOptionalMetaLookup filter = filterFilter();
        if (filter == null) {
            return null;
        }

        boolean legit = Baritone.settings().legitMine.value;
        List<BlockPos> locs = knownOreLocations;
        if (!locs.isEmpty()) {
            CalculationContext context = new CalculationContext(baritone);
            List<BlockPos> droppedNow = droppedItemsScan();
            List<BlockPos> locs2 = prune(context, new ArrayList<>(locs), filter, Baritone.settings().mineMaxOreLocationsCount.value, blacklist, droppedNow, activeVein);
            knownOreLocations = locs2;
            if (!locs2.isEmpty()) {
                List<BlockPos> goalTargets;
                if (Baritone.settings().mineVeinClustering.value) {
                    // Separate real target blocks from dropped items so drops don't fracture vein clustering
                    // or pull the player off a half-chopped tree before it's completely felled.
                    List<BlockPos> realBlocks = new ArrayList<>(locs2.size());
                    List<BlockPos> dropOnly = new ArrayList<>();
                    for (BlockPos p : locs2) {
                        if (!context.bsi.worldContainsLoadedChunk(p.getX(), p.getZ())
                                || filter.has(context.get(p.getX(), p.getY(), p.getZ()))) {
                            realBlocks.add(p);
                        } else {
                            dropOnly.add(p);
                        }
                    }
                    // Pick up drops right at our feet or once the active tree/vein is finished
                    if (!realBlocks.isEmpty()) {
                        boolean hadActiveVein = !activeVein.isEmpty();
                        // Prune broken blocks from activeVein first so finished trees immediately collect nearby drops
                        if (hadActiveVein) {
                            LongOpenHashSet liveSet = new LongOpenHashSet(realBlocks.size());
                            for (BlockPos p : realBlocks) {
                                liveSet.add(p.asLong());
                            }
                            activeVein.removeIf(k -> !liveSet.contains(k));
                        }
                        if (hadActiveVein && activeVein.isEmpty() && !dropOnly.isEmpty()) {
                            // Just finished chopping a tree/vein: sweep nearby dropped items first
                            goalTargets = dropOnly;
                        } else {
                            goalTargets = OreVeinClusterer.selectCommittedVein(realBlocks, activeVein, ctx.playerFeet());
                        }
                    } else {
                        activeVein.clear();
                        goalTargets = dropOnly;
                    }
                } else {
                    goalTargets = locs2;
                }
                Goal goal = new GoalComposite(goalTargets.stream().map(loc -> coalesce(loc, locs2, context)).toArray(Goal[]::new));
                return new PathingCommand(goal, legit ? PathingCommandType.FORCE_REVALIDATE_GOAL_AND_PATH : PathingCommandType.REVALIDATE_GOAL_AND_PATH);
            }
        }
        activeVein.clear();
        // we don't know any ore locations at the moment
        if (!legit && !Baritone.settings().exploreForBlocks.value) {
            return null;
        }
        // only when we should explore for blocks or are in legit mode we do this
        int fallbackY = isSurfaceNonOreFilter(filter) ? ctx.playerFeet().y : Baritone.settings().legitMineYLevel.value;
        int y = Baritone.settings().mineAutoTargetY.value
                ? StripMinePlanner.optimalTargetY(
                        filter.blocks().stream().map(BlockOptionalMeta::getBlock).collect(Collectors.toList()),
                        fallbackY)
                : fallbackY;
        if (ctx.world() != null) {
            int minSafeY = ctx.world().getMinY() + 5;
            int maxSafeY = ctx.world().getMaxY() - 5;
            y = Math.max(minSafeY, Math.min(maxSafeY, y));
        }
        if (branchPoint == null) {
            branchPoint = ctx.playerFeet();
        }
        if (Baritone.settings().mineStripLattice.value) {
            if (stripMinePlanner == null) {
                stripMinePlanner = new StripMinePlanner(
                        branchPoint,
                        y,
                        Baritone.settings().mineStripSpacing.value,
                        48
                );
            }
            BlockPos waypoint = stripMinePlanner.advanceIfReached(ctx.playerFeet());
            return new PathingCommand(new GoalNear(waypoint, 1), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
        }
        if (branchPointRunaway == null) {
            branchPointRunaway = new GoalRunAway(1, y, branchPoint) {
                @Override
                public boolean isInGoal(int x, int y, int z) {
                    return false;
                }

                @Override
                public double heuristic() {
                    return Double.NEGATIVE_INFINITY;
                }
            };
        }
        return new PathingCommand(branchPointRunaway, PathingCommandType.REVALIDATE_GOAL_AND_PATH);
    }

    private void rescan(int sessionGen, List<BlockPos> already, List<BlockPos> droppedSnapshot, List<BlockPos> blacklistSnapshot, CalculationContext context) {
        if (sessionGen != mineSessionGen.get()) {
            return;
        }
        BlockOptionalMetaLookup filter = filterFilter();
        if (filter == null) {
            return;
        }
        if (Baritone.settings().legitMine.value) {
            return;
        }
        List<BlockPos> dropped = new ArrayList<>(droppedSnapshot);
        List<BlockPos> locs = searchWorld(context, filter, Baritone.settings().mineMaxOreLocationsCount.value, already, blacklistSnapshot, dropped);
        locs.addAll(dropped);
        if (sessionGen != mineSessionGen.get()) {
            return;
        }
        synchronized (blacklistLock) {
            if (!blacklistSet.isEmpty()) {
                locs.removeIf(p -> blacklistSet.contains(p.asLong()));
            }
        }
        if (locs.isEmpty() && !Baritone.settings().exploreForBlocks.value) {
            logDirect("No locations for " + filter + " known, cancelling");
            if (Baritone.settings().notificationOnMineFail.value) {
                logNotification("No locations for " + filter + " known, cancelling", true);
            }
            cancel();
            return;
        }
        knownOreLocations = locs;
    }

    private boolean internalMiningGoal(BlockPos pos, CalculationContext context, List<BlockPos> locs) {
        // Here, BlockStateInterface is used because the position may be in a cached chunk (the targeted block is one that is kept track of)
        if (locs.contains(pos)) {
            return true;
        }
        BlockState state = context.bsi.get0(pos);
        if (Baritone.settings().internalMiningAirException.value
                && (state.getBlock() instanceof AirBlock || state.getBlock() instanceof LeavesBlock)) {
            return true;
        }
        return filter.has(state) && plausibleToBreak(context, pos);
    }

    private Goal coalesce(BlockPos loc, List<BlockPos> locs, CalculationContext context) {
        BlockState locState = context.bsi.get0(loc);
        // For tree logs reachable from ground level (<= 4 blocks above a walkable floor directly under
        // or adjacent), stand near the trunk so the direct harvester chops bottom-to-top without pillaring.
        if (locState.is(BlockTags.LOGS)) {
            BlockPos standBase = findGroundStandBelowLog(loc, context);
            if (standBase != null) {
                Goal standGoal = new GoalNear(standBase, 1);
                // If we're already standing at the base and direct harvest still couldn't reach (e.g. solid wall),
                // fall through to exact block coalescing so Baritone can dig/climb to it.
                if (!standGoal.isInGoal(ctx.playerFeet())) {
                    return standGoal;
                }
            }
        }
        boolean assumeVerticalShaftMine = !(context.bsi.get0(loc.above()).getBlock() instanceof FallingBlock);
        if (!Baritone.settings().forceInternalMining.value) {
            if (assumeVerticalShaftMine) {
                // we can get directly below the block
                return new GoalThreeBlocks(loc);
            } else {
                // we need to get feet or head into the block
                return new GoalTwoBlocks(loc);
            }
        }
        boolean upwardGoal = internalMiningGoal(loc.above(), context, locs);
        boolean downwardGoal = internalMiningGoal(loc.below(), context, locs);
        boolean doubleDownwardGoal = internalMiningGoal(loc.below(2), context, locs);
        if (upwardGoal == downwardGoal) { // symmetric
            if (doubleDownwardGoal && assumeVerticalShaftMine) {
                // we have a checkerboard like pattern
                // this one, and the one two below it
                // therefore it's fine to path to immediately below this one, since your feet will be in the doubleDownwardGoal
                // but only if assumeVerticalShaftMine
                return new GoalThreeBlocks(loc);
            } else {
                // this block has nothing interesting two below, but is symmetric vertically so we can get either feet or head into it
                return new GoalTwoBlocks(loc);
            }
        }
        if (upwardGoal) {
            // downwardGoal known to be false
            // ignore the gap then potential doubleDownward, because we want to path feet into this one and head into upwardGoal
            return new GoalBlock(loc);
        }
        // upwardGoal known to be false, downwardGoal known to be true
        if (doubleDownwardGoal && assumeVerticalShaftMine) {
            // this block and two below it are goals
            // path into the center of the one below, because that includes directly below this one
            return new GoalTwoBlocks(loc.below());
        }
        // upwardGoal false, downwardGoal true, doubleDownwardGoal false
        // just this block and the one immediately below, no others
        return new GoalBlock(loc.below());
    }

    private static BlockPos findGroundStandBelowLog(BlockPos logPos, CalculationContext context) {
        int lx = logPos.getX();
        int ly = logPos.getY();
        int lz = logPos.getZ();
        for (int dy = 0; dy <= 5; dy++) {
            int gy = ly - dy;
            BlockState floor = context.bsi.get0(lx, gy - 1, lz);
            if (!floor.is(BlockTags.LOGS) && MovementHelper.canWalkOn(context, lx, gy - 1, lz, floor)) {
                return new BlockPos(lx, gy, lz);
            }
        }
        return null;
    }

    public static class GoalThreeBlocks extends GoalTwoBlocks {

        public GoalThreeBlocks(BlockPos pos) {
            super(pos);
        }

        @Override
        public boolean isInGoal(int x, int y, int z) {
            return x == this.x && (y == this.y || y == this.y - 1 || y == this.y - 2) && z == this.z;
        }

        @Override
        public double heuristic(int x, int y, int z) {
            int xDiff = x - this.x;
            int yDiff = y - this.y;
            int zDiff = z - this.z;
            return GoalBlock.calculate(xDiff, yDiff < -1 ? yDiff + 2 : yDiff == -1 ? 0 : yDiff, zDiff);
        }

        @Override
        public int spatialMinY() {
            return this.y - 2;
        }

        @Override
        public int exactGoalPointEstimate() {
            return 3;
        }

        @Override
        public void forEachExactGoalPoint(LongConsumer serializedPosConsumer) {
            serializedPosConsumer.accept(BetterBlockPos.serializeToLong(x, y, z));
            serializedPosConsumer.accept(BetterBlockPos.serializeToLong(x, y - 1, z));
            serializedPosConsumer.accept(BetterBlockPos.serializeToLong(x, y - 2, z));
        }

        @Override
        public boolean isSpatialIndexable() {
            return getClass() == GoalThreeBlocks.class;
        }

        @Override
        public boolean equals(Object o) {
            return super.equals(o);
        }

        @Override
        public int hashCode() {
            return super.hashCode() * 393857768;
        }

        @Override
        public String toString() {
            return String.format(
                    "GoalThreeBlocks{x=%s,y=%s,z=%s}",
                    SettingsUtil.maybeCensor(x),
                    SettingsUtil.maybeCensor(y),
                    SettingsUtil.maybeCensor(z)
            );
        }
    }

    public List<BlockPos> droppedItemsScan() {
        if (!Baritone.settings().mineScanDroppedItems.value || this.filter == null) {
            return Collections.emptyList();
        }
        List<BlockPos> ret = new ArrayList<>();
        for (Entity entity : ((ClientLevel) ctx.world()).entitiesForRendering()) {
            if (entity instanceof ItemEntity) {
                ItemEntity ei = (ItemEntity) entity;
                if (filter.has(ei.getItem())) {
                    ret.add(entity.blockPosition());
                }
            }
        }
        ret.addAll(anticipatedDrops.keySet());
        return ret;
    }

    public static List<BlockPos> searchWorld(CalculationContext ctx, BlockOptionalMetaLookup filter, int max, List<BlockPos> alreadyKnown, List<BlockPos> blacklist, List<BlockPos> dropped) {
        return searchWorld(ctx, filter, max, alreadyKnown, blacklist, dropped, true);
    }

    public static List<BlockPos> searchWorld(CalculationContext ctx, BlockOptionalMetaLookup filter, int max, List<BlockPos> alreadyKnown, List<BlockPos> blacklist, List<BlockPos> dropped, boolean requireBreakable) {
        List<BlockPos> locs = new ArrayList<>();
        List<Block> untracked = new ArrayList<>();
        for (BlockOptionalMeta bom : filter.blocks()) {
            Block block = bom.getBlock();
            if (CachedChunk.BLOCKS_TO_KEEP_TRACK_OF.contains(block)) {
                BetterBlockPos pf = ctx.baritone.getPlayerContext().playerFeet();

                // maxRegionDistanceSq 2 means adjacent directly or adjacent diagonally; nothing further than that
                locs.addAll(ctx.worldData.getCachedWorld().getLocationsOf(
                        BlockUtils.blockToString(block),
                        Baritone.settings().maxCachedWorldScanCount.value,
                        pf.x,
                        pf.z,
                        2
                ));
            } else {
                untracked.add(block);
            }
        }

        locs = prune(ctx, locs, filter, max, blacklist, dropped, null, requireBreakable);

        if (!untracked.isEmpty() || (Baritone.settings().extendCacheOnThreshold.value && locs.size() < max)) {
            locs.addAll(BaritoneAPI.getProvider().getWorldScanner().scanChunkRadius(
                    ctx.getBaritone().getPlayerContext(),
                    filter,
                    max,
                    10,
                    32
            )); // maxSearchRadius is NOT sq
        }

        locs.addAll(alreadyKnown);

        return prune(ctx, locs, filter, max, blacklist, dropped, null, requireBreakable);
    }

    private boolean addNearby() {
        List<BlockPos> dropped = droppedItemsScan();
        knownOreLocations.addAll(dropped);
        BlockPos playerFeet = ctx.playerFeet();
        BlockStateInterface bsi = baritone.bsi != null ? baritone.bsi : new BlockStateInterface(ctx);


        BlockOptionalMetaLookup filter = filterFilter();
        if (filter == null) {
            return false;
        }

        int searchDist = 10;
        double fakedBlockReachDistance = 20; // at least 10 * sqrt(3) with some extra space to account for positioning within the block
        // ores we already know about were getting raytraced again every tick (up to 7 rays each) just to be added a
        // second time and deduplicated by prune. longs because BetterBlockPos and BlockPos don't agree on hashCode
        LongOpenHashSet alreadyKnown = new LongOpenHashSet();
        for (BlockPos known : knownOreLocations) {
            alreadyKnown.add(known.asLong());
        }
        StripMinePlanner.visitBoundaryShell(lastLegitScanPos, playerFeet, searchDist, pos -> {
            long key = pos.asLong();
            if (filter.has(bsi.get0(pos.getX(), pos.getY(), pos.getZ())) && !alreadyKnown.contains(key)) {
                if ((Baritone.settings().legitMineIncludeDiagonals.value && knownOreLocations.stream().anyMatch(ore -> ore.distSqr(pos) <= 2))
                        || RotationUtils.reachable(ctx, pos, fakedBlockReachDistance).isPresent()) {
                    knownOreLocations.add(pos);
                    alreadyKnown.add(key);
                }
            }
        });
        // Also scan inner [-4,+4]^3 near the player so newly exposed blocks revealed by mining are never missed
        int px = playerFeet.getX();
        int py = playerFeet.getY();
        int pz = playerFeet.getZ();
        for (int dx = -4; dx <= 4; dx++) {
            for (int dy = -3; dy <= 5; dy++) {
                for (int dz = -4; dz <= 4; dz++) {
                    int bx = px + dx;
                    int by = py + dy;
                    int bz = pz + dz;
                    long key = BlockPos.asLong(bx, by, bz);
                    if (!alreadyKnown.contains(key) && filter.has(bsi.get0(bx, by, bz))) {
                        BlockPos pos = new BlockPos(bx, by, bz);
                        if ((Baritone.settings().legitMineIncludeDiagonals.value && knownOreLocations.stream().anyMatch(ore -> ore.distSqr(pos) <= 2))
                                || RotationUtils.reachable(ctx, pos, fakedBlockReachDistance).isPresent()) {
                            knownOreLocations.add(pos);
                            alreadyKnown.add(key);
                        }
                    }
                }
            }
        }
        lastLegitScanPos = playerFeet.immutable();
        knownOreLocations = prune(new CalculationContext(baritone), knownOreLocations, filter, Baritone.settings().mineMaxOreLocationsCount.value, blacklist, dropped, activeVein);
        return true;
    }

    private static List<BlockPos> prune(CalculationContext ctx, List<BlockPos> locs2, BlockOptionalMetaLookup filter, int max, List<BlockPos> blacklist, List<BlockPos> dropped) {
        return prune(ctx, locs2, filter, max, blacklist, dropped, null);
    }

    private static List<BlockPos> prune(CalculationContext ctx, List<BlockPos> locs2, BlockOptionalMetaLookup filter, int max, List<BlockPos> blacklist, List<BlockPos> dropped, LongOpenHashSet pinnedVein) {
        return prune(ctx, locs2, filter, max, blacklist, dropped, pinnedVein, true);
    }

    private static List<BlockPos> prune(CalculationContext ctx, List<BlockPos> locs2, BlockOptionalMetaLookup filter, int max, List<BlockPos> blacklist, List<BlockPos> dropped, LongOpenHashSet pinnedVein, boolean requireBreakable) {
        dropped.removeIf(drop -> {
            for (BlockPos pos : locs2) {
                if (pos.distSqr(drop) <= 9 && filter.has(ctx.get(pos.getX(), pos.getY(), pos.getZ())) && (!requireBreakable || MineProcess.plausibleToBreak(ctx, pos))) {
                    return true;
                }
            }
            return false;
        });
        LongOpenHashSet blacklistLookup = new LongOpenHashSet(blacklist.size());
        for (BlockPos bp : blacklist) {
            blacklistLookup.add(bp.asLong());
        }
        List<BlockPos> locs = locs2
                .stream()
                .distinct()

                // remove any that are within loaded chunks that aren't actually what we want
                .filter(pos -> !ctx.bsi.worldContainsLoadedChunk(pos.getX(), pos.getZ()) || filter.has(ctx.get(pos.getX(), pos.getY(), pos.getZ())) || dropped.contains(pos))

                // remove any that are implausible to mine (encased in bedrock, or touching lava); skipped for GetToBlock
                .filter(pos -> !requireBreakable || MineProcess.plausibleToBreak(ctx, pos))

                .filter(pos -> {
                    if (Baritone.settings().allowOnlyExposedOres.value) {
                        return isNextToAir(ctx, pos);
                    } else {
                        return true;
                    }
                })

                .filter(pos -> pos.getY() >= Baritone.settings().minYLevelWhileMining.value + ctx.world.dimensionType().minY())

                .filter(pos -> pos.getY() <= Baritone.settings().maxYLevelWhileMining.value)

                .filter(pos -> !blacklistLookup.contains(pos.asLong()))

                .sorted(Comparator.comparingDouble(ctx.getBaritone().getPlayerContext().player().blockPosition()::distSqr))
                .collect(Collectors.toList());

        if (locs.size() > max) {
            List<BlockPos> capped = new ArrayList<>(locs.subList(0, max));
            // Never evict blocks belonging to the currently committed vein/tree
            if (pinnedVein != null && !pinnedVein.isEmpty()) {
                LongOpenHashSet present = new LongOpenHashSet(capped.size());
                for (BlockPos p : capped) {
                    present.add(p.asLong());
                }
                for (int i = max; i < locs.size(); i++) {
                    BlockPos p = locs.get(i);
                    long k = p.asLong();
                    if (pinnedVein.contains(k) && present.add(k)) {
                        capped.add(p);
                    }
                }
            }
            return capped;
        }
        return locs;
    }

    public static boolean isNextToAir(CalculationContext ctx, BlockPos pos) {
        int radius = Baritone.settings().allowOnlyExposedOresDistance.value;
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dy = -radius; dy <= radius; dy++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    if (Math.abs(dx) + Math.abs(dy) + Math.abs(dz) <= radius
                            && MovementHelper.isTransparent(ctx.getBlock(pos.getX() + dx, pos.getY() + dy, pos.getZ() + dz))) {
                        return true;
                    }
                }
            }
        }
        return false;
    }


    public static boolean plausibleToBreak(CalculationContext ctx, BlockPos pos) {
        BlockState state = ctx.bsi.get0(pos);
        if (MovementHelper.getMiningDurationTicks(ctx, pos.getX(), pos.getY(), pos.getZ(), state, true) >= COST_INF) {
            return false;
        }
        if (MovementHelper.avoidBreaking(ctx.bsi, pos.getX(), pos.getY(), pos.getZ(), state)) {
            return false;
        }

        // bedrock above and below makes it implausible, otherwise we're good
        return !(ctx.bsi.get0(pos.above()).getBlock() == Blocks.BEDROCK && ctx.bsi.get0(pos.below()).getBlock() == Blocks.BEDROCK);
    }

    @Override
    public void mineByName(int quantity, String... blocks) {
        mine(quantity, new BlockOptionalMetaLookup(blocks));
    }

    @Override
    public void mine(int quantity, BlockOptionalMetaLookup filter) {
        int gen = mineSessionGen.incrementAndGet();
        this.filter = filter;
        if (this.filterFilter() == null) {
            this.filter = null;
        }
        this.desiredQuantity = quantity;
        this.knownOreLocations = new ArrayList<>();
        synchronized (blacklistLock) {
            this.blacklist = new ArrayList<>();
            this.blacklistSet = new LongOpenHashSet();
        }
        this.activeVein.clear();
        this.branchPoint = null;
        this.branchPointRunaway = null;
        this.stripMinePlanner = null;
        this.consecutiveStripFailures = 0;
        this.lastLegitScanPos = null;
        this.anticipatedDrops = new HashMap<>();
        if (this.filter != null) {
            rescan(gen, new ArrayList<>(), droppedItemsScan(), new ArrayList<>(), new CalculationContext(baritone));
        }
    }

    private BlockOptionalMetaLookup filterFilter() {
        if (this.filter == null) {
            return null;
        }
        if (!Baritone.settings().allowBreak.value) {
            BlockOptionalMetaLookup f = new BlockOptionalMetaLookup(this.filter.blocks()
                    .stream()
                    .filter(e -> Baritone.settings().allowBreakAnyway.value.contains(e.getBlock()))
                    .toArray(BlockOptionalMeta[]::new));
            if (f.blocks().isEmpty()) {
                logDirect("Unable to mine when allowBreak is false and target block is not in allowBreakAnyway!");
                return null;
            }
            return f;
        }
        return filter;
    }
}
