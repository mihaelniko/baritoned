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
import baritone.api.pathing.goals.Goal;
import baritone.api.pathing.goals.GoalBlock;
import baritone.api.pathing.goals.GoalComposite;
import baritone.api.pathing.goals.GoalGetToBlock;
import baritone.api.pathing.movement.ActionCosts;
import baritone.api.process.ICraftProcess;
import baritone.api.process.IFarmProcess;
import baritone.api.process.PathingCommand;
import baritone.api.process.PathingCommandType;
import baritone.api.selection.ISelection;
import baritone.api.utils.BetterBlockPos;
import baritone.api.utils.RayTraceUtils;
import baritone.api.utils.Rotation;
import baritone.api.utils.RotationUtils;
import baritone.api.utils.input.Input;
import baritone.pathing.movement.CalculationContext;
import baritone.pathing.movement.MovementHelper;
import baritone.process.craft.ToolReplacementMonitor;
import baritone.process.farm.FarmCropHelper;
import baritone.process.supply.SupplyPlanner;
import baritone.utils.BaritoneProcessHelper;
import baritone.utils.PathingCommandContext;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Modern MC {@code 26.3} crop & bounded forestry automaton with per-tile crop memory, auto-hoe
 * trample repair, serpentine row sweeps, unreachable-target blacklisting, and optional
 * {@link SupplyProcess} offload.
 */
public final class FarmProcess extends BaritoneProcessHelper implements IFarmProcess {

    private boolean active;

    private volatile List<BlockPos> locations;
    private final AtomicBoolean scanInFlight = new AtomicBoolean(false);
    private int tickCount;

    private int range;
    private BlockPos center;

    private final Long2ObjectOpenHashMap<Item> cropMemory = new Long2ObjectOpenHashMap<>();
    private final LongOpenHashSet knownFarmland = new LongOpenHashSet();
    private final Long2ObjectOpenHashMap<Item> saplingReplantMemory = new Long2ObjectOpenHashMap<>();
    private final LongOpenHashSet unreachableBlacklist = new LongOpenHashSet();
    private List<BlockPos> lastTargetedPositions = Collections.emptyList();
    private long inReachTargetKey = Long.MIN_VALUE;
    private int inReachStuckTicks;

    private static final List<Item> FARMLAND_PLANTABLE = Arrays.asList(
            Items.BEETROOT_SEEDS,
            Items.MELON_SEEDS,
            Items.WHEAT_SEEDS,
            Items.PUMPKIN_SEEDS,
            Items.POTATO,
            Items.CARROT,
            Items.TORCHFLOWER_SEEDS,
            Items.PITCHER_POD
    );

    private static final Set<Item> PICKUP_DROPPED = new HashSet<>(Arrays.asList(
            Items.BEETROOT_SEEDS,
            Items.BEETROOT,
            Items.MELON_SEEDS,
            Items.MELON_SLICE,
            Blocks.MELON.asItem(),
            Items.WHEAT_SEEDS,
            Items.WHEAT,
            Items.PUMPKIN_SEEDS,
            Blocks.PUMPKIN.asItem(),
            Items.POTATO,
            Items.CARROT,
            Items.NETHER_WART,
            Items.COCOA_BEANS,
            Blocks.SUGAR_CANE.asItem(),
            Blocks.BAMBOO.asItem(),
            Blocks.CACTUS.asItem(),
            Items.SWEET_BERRIES,
            Items.GLOW_BERRIES,
            Items.TORCHFLOWER,
            Items.TORCHFLOWER_SEEDS,
            Items.PITCHER_PLANT,
            Items.PITCHER_POD,
            Items.KELP,
            Items.CHORUS_FRUIT,
            Items.CHORUS_FLOWER,
            Blocks.RED_MUSHROOM.asItem(),
            Blocks.BROWN_MUSHROOM.asItem(),
            Items.OAK_LOG,
            Items.SPRUCE_LOG,
            Items.BIRCH_LOG,
            Items.JUNGLE_LOG,
            Items.ACACIA_LOG,
            Items.DARK_OAK_LOG,
            Items.MANGROVE_LOG,
            Items.CHERRY_LOG,
            Items.PALE_OAK_LOG,
            Items.OAK_SAPLING,
            Items.SPRUCE_SAPLING,
            Items.BIRCH_SAPLING,
            Items.JUNGLE_SAPLING,
            Items.ACACIA_SAPLING,
            Items.DARK_OAK_SAPLING,
            Items.MANGROVE_PROPAGULE,
            Items.CHERRY_SAPLING,
            Items.PALE_OAK_SAPLING
    ));

    private static final List<Block> CLASSIC_HARVEST_BLOCKS = Arrays.asList(
            Blocks.WHEAT,
            Blocks.CARROTS,
            Blocks.POTATOES,
            Blocks.BEETROOTS,
            Blocks.PUMPKIN,
            Blocks.MELON,
            Blocks.NETHER_WART,
            Blocks.COCOA,
            Blocks.SUGAR_CANE,
            Blocks.BAMBOO,
            Blocks.CACTUS
    );

    private static final List<Block> MODERN_HARVEST_BLOCKS = Arrays.asList(
            Blocks.SWEET_BERRY_BUSH,
            Blocks.CAVE_VINES,
            Blocks.CAVE_VINES_PLANT,
            Blocks.TORCHFLOWER,
            Blocks.TORCHFLOWER_CROP,
            Blocks.PITCHER_CROP,
            Blocks.KELP,
            Blocks.KELP_PLANT,
            Blocks.CHORUS_FLOWER,
            Blocks.CHORUS_PLANT,
            Blocks.RED_MUSHROOM,
            Blocks.BROWN_MUSHROOM
    );

    public FarmProcess(Baritone baritone) {
        super(baritone);
    }

    @Override
    public boolean isActive() {
        return active;
    }

    @Override
    public void farm(int range, BlockPos pos) {
        if (pos == null) {
            center = baritone.getPlayerContext().playerFeet();
        } else {
            center = pos;
        }
        this.range = range;
        this.active = true;
        this.locations = null;
        this.unreachableBlacklist.clear();
        this.lastTargetedPositions = Collections.emptyList();
        this.inReachTargetKey = Long.MIN_VALUE;
        this.inReachStuckTicks = 0;
    }

    private boolean tickInReachStuck(BlockPos target) {
        long k = target.asLong();
        if (k == inReachTargetKey) {
            inReachStuckTicks++;
            if (inReachStuckTicks > 40) {
                unreachableBlacklist.add(k);
                inReachTargetKey = Long.MIN_VALUE;
                inReachStuckTicks = 0;
                logDebug("In-reach farm action stalled at " + target + ", blacklisting");
                return true;
            }
        } else {
            inReachTargetKey = k;
            inReachStuckTicks = 1;
        }
        return false;
    }

    private void selectSafeHarvestSlot() {
        // Avoid holding placeable blocks, buckets, bonemeal, or tools with right-click side effects when picking berries
        var inv = ctx.player().getInventory();
        ItemStack held = inv.getSelectedItem();
        if (held.isEmpty() || (!(held.getItem() instanceof net.minecraft.world.item.BlockItem)
                && held.getItem() != Items.BONE_MEAL
                && !(held.getItem() instanceof net.minecraft.world.item.BucketItem))) {
            return;
        }
        for (int i = 0; i < 9; i++) {
            ItemStack st = inv.getItem(i);
            if (st.isEmpty() || (!(st.getItem() instanceof net.minecraft.world.item.BlockItem)
                    && st.getItem() != Items.BONE_MEAL
                    && !(st.getItem() instanceof net.minecraft.world.item.BucketItem))) {
                inv.setSelectedSlot(i);
                return;
            }
        }
    }

    private boolean isPlantable(ItemStack stack) {
        return !stack.isEmpty() && FARMLAND_PLANTABLE.contains(stack.getItem());
    }

    private boolean isBoneMeal(ItemStack stack) {
        return !stack.isEmpty() && stack.getItem().equals(Items.BONE_MEAL);
    }

    private boolean isNetherWart(ItemStack stack) {
        return !stack.isEmpty() && stack.getItem().equals(Items.NETHER_WART);
    }

    private boolean isCocoa(ItemStack stack) {
        return !stack.isEmpty() && stack.getItem().equals(Items.COCOA_BEANS);
    }

    private boolean inBounds(BlockPos pos, ISelection selection) {
        if (range != 0 && pos.distSqr(center) > (long) range * range) {
            return false;
        }
        if (selection != null && !selection.aabb().contains(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5)) {
            return false;
        }
        return true;
    }

    @Override
    public PathingCommand onTick(boolean calcFailed, boolean isSafeToCancel) {
        boolean modernCrops = Baritone.settings().farmModernCrops.value;
        boolean replantCrops = Baritone.settings().replantCrops.value;
        boolean farmTrees = Baritone.settings().farmTrees.value;
        boolean hasExplicitBounds = range > 0 || Baritone.settings().farmUsingSelection.value;
        ISelection selection = Baritone.settings().farmUsingSelection.value
                ? baritone.getSelectionManager().getLastSelection()
                : null;

        if (Baritone.settings().autoSupply.value
                && baritone.getSupplyProcess() != null
                && !baritone.getSupplyProcess().isSupplying()
                && SupplyPlanner.countFreeSlots(ctx.player().getInventory().getNonEquipmentItems())
                        <= Baritone.settings().supplyOffloadFreeSlotThreshold.value) {
            Set<Item> keep = new HashSet<>(FARMLAND_PLANTABLE);
            keep.add(Items.NETHER_WART);
            keep.add(Items.COCOA_BEANS);
            keep.add(Items.BONE_MEAL);
            baritone.getSupplyProcess().requestOffload(keep);
        }

        if (Baritone.settings().autoCraftTools.value && baritone.getCraftProcess() != null) {
            if (baritone.getCraftProcess().pollToolReplacement(ICraftProcess.ToolKind.HOE)) {
                return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
            }
            if (farmTrees
                    && !ToolReplacementMonitor.hasHealthyTool(
                            ctx.player().getInventory().getNonEquipmentItems(),
                            ICraftProcess.ToolKind.AXE,
                            Baritone.settings().autoCraftToolDurabilityThreshold.value)
                    && baritone.getCraftProcess().pollToolReplacement(ICraftProcess.ToolKind.AXE)) {
                return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
            }
        }

        int scanInterval = Baritone.settings().mineGoalUpdateInterval.value;
        boolean needScan = (locations == null) || (scanInterval != 0 && tickCount++ % scanInterval == 0);
        if (needScan && scanInFlight.compareAndSet(false, true)) {
            ArrayList<Block> scan = new ArrayList<>(CLASSIC_HARVEST_BLOCKS);
            if (modernCrops) {
                scan.addAll(MODERN_HARVEST_BLOCKS);
            }
            if (replantCrops) {
                scan.add(Blocks.FARMLAND);
                if (hasExplicitBounds) {
                    scan.add(Blocks.JUNGLE_LOG);
                }
                if (Baritone.settings().replantNetherWart.value) {
                    scan.add(Blocks.SOUL_SAND);
                }
            }
            if (farmTrees && hasExplicitBounds) {
                scan.addAll(FarmCropHelper.farmableLogBlocks());
            }

            Baritone.getExecutor().execute(() -> {
                try {
                    List<BlockPos> found = BaritoneAPI.getProvider().getWorldScanner()
                            .scanChunkRadius(ctx, scan, Baritone.settings().farmMaxScanSize.value, 10, 10);
                    locations = found == null ? Collections.emptyList() : found;
                } finally {
                    scanInFlight.set(false);
                }
            });
        }

        List<BlockPos> snapshot = locations;
        if (snapshot == null) {
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        List<BlockPos> toBreak = new ArrayList<>();
        List<BlockPos> toRightClickHarvest = new ArrayList<>();
        List<BlockPos> openFarmland = new ArrayList<>();
        List<BlockPos> toHoe = new ArrayList<>();
        List<BlockPos> bonemealable = new ArrayList<>();
        List<BlockPos> openSoulsand = new ArrayList<>();
        List<BlockPos> openLog = new ArrayList<>();
        List<BlockPos> openSaplingSoil = new ArrayList<>();
        boolean hasImmatureCrop = false;

        for (BlockPos pos : snapshot) {
            if (!inBounds(pos, selection) || unreachableBlacklist.contains(pos.asLong())) {
                continue;
            }
            BlockState state = ctx.world().getBlockState(pos);
            Block block = state.getBlock();
            BlockState aboveState = ctx.world().getBlockState(pos.above());
            boolean airAbove = aboveState.getBlock() instanceof AirBlock;

            if (block == Blocks.FARMLAND) {
                knownFarmland.add(pos.asLong());
                if (airAbove) {
                    openFarmland.add(pos);
                }
                // Detect pre-existing trampled dirt strictly inside an existing farmland plot
                // (never convert walkways like DIRT_PATH or outer lawn GRASS_BLOCK into farmland).
                if (Baritone.settings().farmAutoHoe.value && replantCrops) {
                    for (Direction dir : Direction.Plane.HORIZONTAL) {
                        BlockPos adj = pos.relative(dir);
                        long adjKey = adj.asLong();
                        if (knownFarmland.contains(adjKey) || !inBounds(adj, selection) || unreachableBlacklist.contains(adjKey)) {
                            continue;
                        }
                        Block adjBlock = ctx.world().getBlockState(adj).getBlock();
                        if (adjBlock != Blocks.DIRT
                                || !(ctx.world().getBlockState(adj.above()).getBlock() instanceof AirBlock)) {
                            continue;
                        }
                        int farmlandNeighbors = 0;
                        for (Direction d2 : Direction.Plane.HORIZONTAL) {
                            if (ctx.world().getBlockState(adj.relative(d2)).getBlock() == Blocks.FARMLAND) {
                                farmlandNeighbors++;
                            }
                        }
                        if (farmlandNeighbors >= 3) {
                            knownFarmland.add(adjKey);
                        }
                    }
                }
                continue;
            }
            if (block == Blocks.SOUL_SAND) {
                if (airAbove) {
                    openSoulsand.add(pos);
                }
                continue;
            }
            if (block == Blocks.JUNGLE_LOG && !farmTrees) {
                for (Direction direction : Direction.Plane.HORIZONTAL) {
                    if (ctx.world().getBlockState(pos.relative(direction)).getBlock() instanceof AirBlock) {
                        openLog.add(pos);
                        break;
                    }
                }
                continue;
            }
            if (farmTrees && hasExplicitBounds && FarmCropHelper.isFarmableLog(block)) {
                BlockState below = ctx.world().getBlockState(pos.below());
                if (FarmCropHelper.isSaplingSoil(below.getBlock())) {
                    Item sapling = FarmCropHelper.saplingForLog(block);
                    if (sapling != null) {
                        saplingReplantMemory.put(pos.below().asLong(), sapling);
                    }
                }
                toBreak.add(pos);
                continue;
            }

            BlockState belowState = ctx.world().getBlockState(pos.below());
            FarmCropHelper.ActionKind action = FarmCropHelper.classifyHarvest(state, belowState, modernCrops, replantCrops);
            if (action == FarmCropHelper.ActionKind.BREAK) {
                Item rememberedSeed = FarmCropHelper.seedForCrop(block);
                if (rememberedSeed != null && belowState.getBlock() == Blocks.FARMLAND) {
                    long floorKey = pos.below().asLong();
                    cropMemory.put(floorKey, rememberedSeed);
                    knownFarmland.add(floorKey);
                }
                toBreak.add(pos);
                continue;
            }
            if (action == FarmCropHelper.ActionKind.RIGHT_CLICK_HARVEST) {
                toRightClickHarvest.add(pos);
                continue;
            }

            if (FarmCropHelper.isImmatureCrop(state, modernCrops)) {
                hasImmatureCrop = true;
            }
            if (Baritone.settings().farmUseBonemeal.value
                    && block instanceof BonemealableBlock ig
                    && block != Blocks.SWEET_BERRY_BUSH
                    && block != Blocks.BAMBOO
                    && block != Blocks.CAVE_VINES
                    && block != Blocks.CAVE_VINES_PLANT) {
                if (ig.isValidBonemealTarget(ctx.world(), pos, state, BonemealSource.INTERACTION)
                        && ig.isBonemealSuccess(ctx.world(), ctx.world().getRandom(), pos, state, BonemealSource.INTERACTION)) {
                    bonemealable.add(pos);
                }
            }
        }

        // Auto-hoe trample repair ONLY on remembered farmland spots turned back to plain DIRT (never DIRT_PATH walkways)
        if (Baritone.settings().farmAutoHoe.value && replantCrops) {
            for (long packed : knownFarmland) {
                BlockPos pos = BlockPos.of(packed);
                if (!inBounds(pos, selection) || unreachableBlacklist.contains(packed)) {
                    continue;
                }
                Block b = ctx.world().getBlockState(pos).getBlock();
                if (b == Blocks.DIRT
                        && ctx.world().getBlockState(pos.above()).getBlock() instanceof AirBlock) {
                    toHoe.add(pos);
                }
            }
        }

        // Bounded forestry sapling replant spots
        if (farmTrees && replantCrops) {
            for (long packed : saplingReplantMemory.keySet()) {
                BlockPos soil = BlockPos.of(packed);
                if (!inBounds(soil, selection) || unreachableBlacklist.contains(packed)) {
                    continue;
                }
                if (FarmCropHelper.isSaplingSoil(ctx.world().getBlockState(soil).getBlock())
                        && ctx.world().getBlockState(soil.above()).getBlock() instanceof AirBlock) {
                    openSaplingSoil.add(soil);
                }
            }
        }

        BetterBlockPos playerPos = ctx.playerFeet();
        BlockPos sweepOrigin = center != null ? center : playerPos;
        if (Baritone.settings().farmSerpentineSweep.value) {
            toBreak = FarmCropHelper.orderSerpentine(toBreak, sweepOrigin, 2);
            toRightClickHarvest = FarmCropHelper.orderSerpentine(toRightClickHarvest, sweepOrigin, 2);
            openFarmland = FarmCropHelper.orderSerpentine(openFarmland, sweepOrigin, 2);
            toHoe = FarmCropHelper.orderSerpentine(toHoe, sweepOrigin, 2);
        }
        // Always harvest Chorus Flowers before Chorus Plant stems so flowers aren't lost
        if (toBreak.size() > 1) {
            boolean hasChorusFlower = false;
            for (BlockPos p : toBreak) {
                if (ctx.world().getBlockState(p).getBlock() == Blocks.CHORUS_FLOWER) {
                    hasChorusFlower = true;
                    break;
                }
            }
            if (hasChorusFlower) {
                toBreak.sort(Comparator.comparingInt(p -> ctx.world().getBlockState(p).getBlock() == Blocks.CHORUS_FLOWER ? 0 : 1));
            }
        }

        baritone.getInputOverrideHandler().clearAllKeys();
        double blockReachDistance = ctx.playerController().getBlockReachDistance();

        // 1. In-reach break harvest
        for (BlockPos pos : toBreak) {
            if (playerPos.distSqr(pos) > blockReachDistance * blockReachDistance) {
                continue;
            }
            Optional<Rotation> rot = RotationUtils.reachable(ctx, pos);
            if (rot.isPresent() && isSafeToCancel) {
                if (tickInReachStuck(pos)) {
                    continue;
                }
                baritone.getLookBehavior().updateTarget(rot.get(), true);
                MovementHelper.switchToBestToolFor(ctx, ctx.world().getBlockState(pos));
                if (ctx.isLookingAt(pos)) {
                    baritone.getInputOverrideHandler().setInputForceState(Input.CLICK_LEFT, true);
                }
                return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
            }
        }

        // 2. In-reach right-click harvest (sweet berries, glow berries)
        for (BlockPos pos : toRightClickHarvest) {
            if (playerPos.distSqr(pos) > blockReachDistance * blockReachDistance) {
                continue;
            }
            Optional<Rotation> rot = RotationUtils.reachable(ctx, pos);
            if (rot.isPresent() && isSafeToCancel) {
                if (tickInReachStuck(pos)) {
                    continue;
                }
                selectSafeHarvestSlot();
                baritone.getLookBehavior().updateTarget(rot.get(), true);
                if (ctx.isLookingAt(pos)) {
                    baritone.getInputOverrideHandler().setInputForceState(Input.CLICK_RIGHT, true);
                }
                return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
            }
        }

        // 3. In-reach auto-hoe trample repair
        for (BlockPos pos : toHoe) {
            if (playerPos.distSqr(pos) > blockReachDistance * blockReachDistance) {
                continue;
            }
            Optional<Rotation> rot = RotationUtils.reachableOffset(ctx, pos,
                    new Vec3(pos.getX() + 0.5, pos.getY() + 1, pos.getZ() + 0.5), blockReachDistance, false);
            if (rot.isPresent() && isSafeToCancel && baritone.getInventoryBehavior().throwaway(true, FarmCropHelper::isHoe)) {
                HitResult result = RayTraceUtils.rayTraceTowards(ctx.player(), rot.get(), blockReachDistance);
                if (result instanceof BlockHitResult bhr && bhr.getDirection() == Direction.UP) {
                    if (tickInReachStuck(pos)) {
                        continue;
                    }
                    baritone.getLookBehavior().updateTarget(rot.get(), true);
                    if (ctx.isLookingAt(pos)) {
                        baritone.getInputOverrideHandler().setInputForceState(Input.CLICK_RIGHT, true);
                    }
                    return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
                }
            }
        }

        // 4. In-reach replanting (layout-preserving per-tile crop memory on farmland, plus soul sand)
        ArrayList<BlockPos> both = new ArrayList<>(openFarmland);
        both.addAll(openSoulsand);
        for (BlockPos pos : both) {
            if (playerPos.distSqr(pos) > blockReachDistance * blockReachDistance) {
                continue;
            }
            boolean soulsand = openSoulsand.contains(pos);
            Optional<Rotation> rot = RotationUtils.reachableOffset(ctx, pos,
                    new Vec3(pos.getX() + 0.5, pos.getY() + 1, pos.getZ() + 0.5), blockReachDistance, false);
            if (rot.isEmpty() || !isSafeToCancel) {
                continue;
            }
            boolean selected;
            if (soulsand) {
                selected = baritone.getInventoryBehavior().throwaway(true, this::isNetherWart);
            } else {
                Item preferred = cropMemory.get(pos.asLong());
                selected = (preferred != null && baritone.getInventoryBehavior().throwaway(true, s -> !s.isEmpty() && s.getItem() == preferred))
                        || baritone.getInventoryBehavior().throwaway(true, this::isPlantable);
            }
            if (selected) {
                HitResult result = RayTraceUtils.rayTraceTowards(ctx.player(), rot.get(), blockReachDistance);
                if (result instanceof BlockHitResult bhr && bhr.getDirection() == Direction.UP) {
                    if (tickInReachStuck(pos)) {
                        continue;
                    }
                    baritone.getLookBehavior().updateTarget(rot.get(), true);
                    if (ctx.isLookingAt(pos)) {
                        baritone.getInputOverrideHandler().setInputForceState(Input.CLICK_RIGHT, true);
                    }
                    return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
                }
            }
        }

        // 5. In-reach sapling replanting
        for (BlockPos soil : openSaplingSoil) {
            if (playerPos.distSqr(soil) > blockReachDistance * blockReachDistance) {
                continue;
            }
            Item sapling = saplingReplantMemory.get(soil.asLong());
            if (sapling == null) {
                continue;
            }
            Optional<Rotation> rot = RotationUtils.reachableOffset(ctx, soil,
                    new Vec3(soil.getX() + 0.5, soil.getY() + 1, soil.getZ() + 0.5), blockReachDistance, false);
            if (rot.isPresent() && isSafeToCancel
                    && baritone.getInventoryBehavior().throwaway(true, s -> !s.isEmpty() && s.getItem() == sapling)) {
                HitResult result = RayTraceUtils.rayTraceTowards(ctx.player(), rot.get(), blockReachDistance);
                if (result instanceof BlockHitResult bhr && bhr.getDirection() == Direction.UP) {
                    if (tickInReachStuck(soil)) {
                        continue;
                    }
                    baritone.getLookBehavior().updateTarget(rot.get(), true);
                    if (ctx.isLookingAt(soil)) {
                        baritone.getInputOverrideHandler().setInputForceState(Input.CLICK_RIGHT, true);
                    }
                    return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
                }
            }
        }

        // 6. In-reach cocoa replanting
        for (BlockPos pos : openLog) {
            if (playerPos.distSqr(pos) > blockReachDistance * blockReachDistance) {
                continue;
            }
            for (Direction dir : Direction.Plane.HORIZONTAL) {
                if (!(ctx.world().getBlockState(pos.relative(dir)).getBlock() instanceof AirBlock)) {
                    continue;
                }
                Vec3 faceCenter = Vec3.atCenterOf(pos).add(Vec3.atLowerCornerOf(dir.getUnitVec3i()).scale(0.5));
                Optional<Rotation> rot = RotationUtils.reachableOffset(ctx, pos, faceCenter, blockReachDistance, false);
                if (rot.isPresent() && isSafeToCancel && baritone.getInventoryBehavior().throwaway(true, this::isCocoa)) {
                    HitResult result = RayTraceUtils.rayTraceTowards(ctx.player(), rot.get(), blockReachDistance);
                    if (result instanceof BlockHitResult bhr && bhr.getDirection() == dir) {
                        baritone.getLookBehavior().updateTarget(rot.get(), true);
                        if (ctx.isLookingAt(pos)) {
                            baritone.getInputOverrideHandler().setInputForceState(Input.CLICK_RIGHT, true);
                        }
                        return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
                    }
                }
            }
        }

        // 7. In-reach bonemeal
        for (BlockPos pos : bonemealable) {
            if (playerPos.distSqr(pos) > blockReachDistance * blockReachDistance) {
                continue;
            }
            Optional<Rotation> rot = RotationUtils.reachable(ctx, pos);
            if (rot.isPresent() && isSafeToCancel && baritone.getInventoryBehavior().throwaway(true, this::isBoneMeal)) {
                baritone.getLookBehavior().updateTarget(rot.get(), true);
                if (ctx.isLookingAt(pos)) {
                    baritone.getInputOverrideHandler().setInputForceState(Input.CLICK_RIGHT, true);
                }
                return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
            }
        }

        inReachTargetKey = Long.MIN_VALUE;
        inReachStuckTicks = 0;

        if (calcFailed) {
            if (!lastTargetedPositions.isEmpty()) {
                BlockPos closest = lastTargetedPositions.stream()
                        .min(Comparator.comparingDouble(playerPos::distSqr))
                        .orElse(null);
                if (closest != null && unreachableBlacklist.add(closest.asLong())) {
                    logDebug("Blacklisting unreachable farm block at " + closest);
                    return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
                }
            }
            logDirect("Farm failed");
            if (Baritone.settings().notificationOnFarmFail.value) {
                logNotification("Farm failed", true);
            }
            onLostControl();
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        List<Goal> goalz = new ArrayList<>();
        List<BlockPos> trackedTargets = new ArrayList<>();
        for (BlockPos pos : toBreak) {
            goalz.add(new BuilderProcess.GoalBreak(pos));
            trackedTargets.add(pos);
        }
        for (BlockPos pos : toRightClickHarvest) {
            goalz.add(new GoalGetToBlock(pos));
            trackedTargets.add(pos);
        }
        if (baritone.getInventoryBehavior().throwaway(false, FarmCropHelper::isHoe)) {
            for (BlockPos pos : toHoe) {
                goalz.add(new GoalGetToBlock(pos));
                trackedTargets.add(pos);
            }
        }
        if (baritone.getInventoryBehavior().throwaway(false, this::isPlantable)) {
            for (BlockPos pos : openFarmland) {
                goalz.add(new GoalBlock(pos.above()));
                trackedTargets.add(pos);
            }
        }
        if (baritone.getInventoryBehavior().throwaway(false, this::isNetherWart)) {
            for (BlockPos pos : openSoulsand) {
                goalz.add(new GoalBlock(pos.above()));
                trackedTargets.add(pos);
            }
        }
        for (BlockPos soil : openSaplingSoil) {
            Item sapling = saplingReplantMemory.get(soil.asLong());
            if (sapling != null && baritone.getInventoryBehavior().throwaway(false, s -> !s.isEmpty() && s.getItem() == sapling)) {
                goalz.add(new GoalBlock(soil.above()));
                trackedTargets.add(soil);
            }
        }
        if (baritone.getInventoryBehavior().throwaway(false, this::isCocoa)) {
            for (BlockPos pos : openLog) {
                for (Direction direction : Direction.Plane.HORIZONTAL) {
                    if (ctx.world().getBlockState(pos.relative(direction)).getBlock() instanceof AirBlock) {
                        goalz.add(new GoalGetToBlock(pos.relative(direction)));
                        trackedTargets.add(pos);
                    }
                }
            }
        }
        if (baritone.getInventoryBehavior().throwaway(false, this::isBoneMeal)) {
            for (BlockPos pos : bonemealable) {
                goalz.add(new GoalGetToBlock(pos));
                trackedTargets.add(pos);
            }
        }
        for (Entity entity : ctx.entities()) {
            if (entity instanceof ItemEntity ei && entity.onGround()
                    && PICKUP_DROPPED.contains(ei.getItem().getItem())) {
                BetterBlockPos dropPos = new BetterBlockPos(entity.position().x, entity.position().y + 0.1, entity.position().z);
                if (inBounds(dropPos, selection) && !unreachableBlacklist.contains(dropPos.asLong())) {
                    goalz.add(new GoalBlock(dropPos));
                    trackedTargets.add(dropPos);
                }
            }
        }
        lastTargetedPositions = trackedTargets;
        if (goalz.isEmpty()) {
            if (hasImmatureCrop && Baritone.settings().farmWaitForGrowth.value) {
                return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
            }
            logDirect("Farm failed");
            if (Baritone.settings().notificationOnFarmFail.value) {
                logNotification("Farm failed", true);
            }
            onLostControl();
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        return new PathingCommandContext(
                new GoalComposite(goalz.toArray(new Goal[0])),
                PathingCommandType.SET_GOAL_AND_PATH,
                () -> new FarmCalculationContext(baritone)
        );
    }

    /**
     * CalculationContext that forbids pathfinding from breaking perennial right-click-harvest
     * crops (sweet berry bushes, glow berry cave vines) while navigating a farm.
     */
    private static final class FarmCalculationContext extends CalculationContext {
        FarmCalculationContext(Baritone baritone) {
            super(baritone, true);
        }

        @Override
        public double breakCostMultiplierAt(int x, int y, int z, BlockState current) {
            Block b = current.getBlock();
            if (b == Blocks.SWEET_BERRY_BUSH || b == Blocks.CAVE_VINES || b == Blocks.CAVE_VINES_PLANT) {
                return ActionCosts.COST_INF;
            }
            return super.breakCostMultiplierAt(x, y, z, current);
        }
    }

    @Override
    public void onLostControl() {
        active = false;
        locations = null;
        cropMemory.clear();
        knownFarmland.clear();
        saplingReplantMemory.clear();
        unreachableBlacklist.clear();
        lastTargetedPositions = Collections.emptyList();
        inReachTargetKey = Long.MIN_VALUE;
        inReachStuckTicks = 0;
    }

    @Override
    public String displayName0() {
        return "Farming";
    }
}
