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

package baritone.pathing.precompute;

import baritone.Baritone;
import baritone.pathing.movement.MovementHelper;
import baritone.utils.BlockStateInterface;
import baritone.utils.accessor.IBlockStateFlags;
import net.minecraft.world.level.block.AirBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.BubbleColumnBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.FrostedIceBlock;
import net.minecraft.world.level.block.InfestedBlock;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.SnowLayerBlock;
import net.minecraft.world.level.block.StainedGlassBlock;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Half;
import net.minecraft.world.level.material.WaterFluid;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

public class PrecomputedData {

    private final int[] data = new int[Block.BLOCK_STATE_REGISTRY.size()];

    /**
     * bit layout (low to high, 31 bits used, bit 31 reserved):
     * <p>
     * 0 completed, 1 fullyPassable maybe, 2 fullyPassable, 3 canWalkThrough maybe, 4 canWalkThrough,
     * 5 canWalkOn maybe, 6 canWalkOn, 7 canPlaceAgainst, 8 never break this (position-independent half of avoidBreaking),
     * 9 isWater, 10 isLava, 11 isLiquid, 12 avoidWalkingInto, 13 isClimbable, 14 isFalling,
     * 15 isBottomSlab, 16 isWaterloggedSolidTop, 17 isReplaceable, 18 isReplaceableMaybe (SnowLayerBlock),
     * 19 isFrostWalkerTarget, 20 isDoor, 21 isTrapdoor, 22 isHandOpenableTrapdoor, 23 isTrapdoorOpen,
     * 24 isTrapdoorTop, 25 isScaffolding, 26 isBubbleColumnUp, 27 isBubbleColumnDown, 28 isFenceGate,
     * 29 isWaterSource, 30 isSubmersibleWater
     */
    public static final int COMPLETED_MASK = 1;
    public static final int FULLY_PASSABLE_MAYBE_MASK = 1 << 1;
    public static final int FULLY_PASSABLE_MASK = 1 << 2;
    public static final int CAN_WALK_THROUGH_MAYBE_MASK = 1 << 3;
    public static final int CAN_WALK_THROUGH_MASK = 1 << 4;
    public static final int CAN_WALK_ON_MAYBE_MASK = 1 << 5;
    public static final int CAN_WALK_ON_MASK = 1 << 6;
    public static final int CAN_PLACE_AGAINST_MASK = 1 << 7;
    public static final int NEVER_BREAK_MASK = 1 << 8;
    public static final int IS_WATER_MASK = 1 << 9;
    public static final int IS_LAVA_MASK = 1 << 10;
    public static final int IS_LIQUID_MASK = 1 << 11;
    public static final int AVOID_WALKING_INTO_MASK = 1 << 12;
    public static final int IS_CLIMBABLE_MASK = 1 << 13;
    public static final int IS_FALLING_MASK = 1 << 14;
    public static final int IS_BOTTOM_SLAB_MASK = 1 << 15;
    public static final int IS_WATERLOGGED_SOLID_TOP_MASK = 1 << 16;
    public static final int IS_REPLACEABLE_MASK = 1 << 17;
    public static final int IS_REPLACEABLE_MAYBE_MASK = 1 << 18;
    public static final int IS_FROST_WALKER_TARGET_MASK = 1 << 19;
    public static final int IS_DOOR_MASK = 1 << 20;
    public static final int IS_TRAPDOOR_MASK = 1 << 21;
    public static final int IS_HAND_OPENABLE_TRAPDOOR_MASK = 1 << 22;
    public static final int IS_TRAPDOOR_OPEN_MASK = 1 << 23;
    public static final int IS_TRAPDOOR_TOP_MASK = 1 << 24;
    public static final int IS_SCAFFOLDING_MASK = 1 << 25;
    public static final int IS_BUBBLE_COLUMN_UP_MASK = 1 << 26;
    public static final int IS_BUBBLE_COLUMN_DOWN_MASK = 1 << 27;
    public static final int IS_FENCE_GATE_MASK = 1 << 28;
    public static final int IS_WATER_SOURCE_MASK = 1 << 29;
    public static final int IS_SUBMERSIBLE_WATER_MASK = 1 << 30;

    private static final AtomicInteger GENERATION = new AtomicInteger();
    // is the mixin there? ask once. a failing instanceof on an interface that nobody implements
    // makes the jvm scan the whole supertype list every time and we do this a lot
    private static final boolean STAMPED_STATES = Blocks.AIR.defaultBlockState() instanceof IBlockStateFlags;
    // high 32 bits of the long word on a BlockState are the generation (never 0 so a blank 0L state never matches),
    // low 32 bits are the precomputed flags
    private final int generation = nextNonZeroGeneration();
    private final long generationShift = ((long) generation) << 32;

    private static int nextNonZeroGeneration() {
        int g;
        do {
            g = GENERATION.incrementAndGet();
        } while (g == 0);
        return g;
    }

    // if any of these change the table is garbage, so remember what it was built with
    private final boolean allowWalkOnMagmaBlocks;
    private final boolean allowVines;
    private final boolean assumeWalkOnLava;
    private final boolean allowWalkOnBottomSlab;
    private final boolean allowTrapdoors;
    private final boolean allowScaffolding;
    private final boolean allowBubbleColumns;
    private final List<Block> blocksToAvoid;
    private final List<Block> blocksToDisallowBreaking;

    private static volatile PrecomputedData shared;

    public PrecomputedData() {
        this.allowWalkOnMagmaBlocks = Baritone.settings().allowWalkOnMagmaBlocks.value;
        this.allowVines = Baritone.settings().allowVines.value;
        this.assumeWalkOnLava = Baritone.settings().assumeWalkOnLava.value;
        this.allowWalkOnBottomSlab = Baritone.settings().allowWalkOnBottomSlab.value;
        this.allowTrapdoors = Baritone.settings().allowTrapdoors.value;
        this.allowScaffolding = Baritone.settings().allowScaffolding.value;
        this.allowBubbleColumns = Baritone.settings().allowBubbleColumns.value;
        this.blocksToAvoid = new ArrayList<>(Baritone.settings().blocksToAvoid.value);
        this.blocksToDisallowBreaking = new ArrayList<>(Baritone.settings().blocksToDisallowBreaking.value);
    }

    // stone is still stone next search. we used to throw the whole table away every tick and
    // redo all the instanceof chains from scratch, plus allocate 25kb for the privilege
    public static PrecomputedData forCurrentSettings() {
        PrecomputedData s = shared;
        if (s == null || !s.matchesCurrentSettings()) {
            s = new PrecomputedData();
            shared = s;
        }
        return s;
    }

    private boolean matchesCurrentSettings() {
        return allowWalkOnMagmaBlocks == Baritone.settings().allowWalkOnMagmaBlocks.value
                && allowVines == Baritone.settings().allowVines.value
                && assumeWalkOnLava == Baritone.settings().assumeWalkOnLava.value
                && allowWalkOnBottomSlab == Baritone.settings().allowWalkOnBottomSlab.value
                && allowTrapdoors == Baritone.settings().allowTrapdoors.value
                && allowScaffolding == Baritone.settings().allowScaffolding.value
                && allowBubbleColumns == Baritone.settings().allowBubbleColumns.value
                && blocksToAvoid.equals(Baritone.settings().blocksToAvoid.value)
                && blocksToDisallowBreaking.equals(Baritone.settings().blocksToDisallowBreaking.value);
    }

    private int fillData(int id, BlockState state) {
        int blockData = 0;

        Ternary canWalkOnState = MovementHelper.canWalkOnBlockState(state);
        switch (canWalkOnState) {
            case YES -> blockData |= CAN_WALK_ON_MASK;
            case MAYBE -> blockData |= CAN_WALK_ON_MAYBE_MASK;
        }

        Ternary canWalkThroughState = MovementHelper.canWalkThroughBlockState(state);
        switch (canWalkThroughState) {
            case YES -> blockData |= CAN_WALK_THROUGH_MASK;
            case MAYBE -> blockData |= CAN_WALK_THROUGH_MAYBE_MASK;
        }

        Ternary fullyPassableState = MovementHelper.fullyPassableBlockState(state);
        switch (fullyPassableState) {
            case YES -> blockData |= FULLY_PASSABLE_MASK;
            case MAYBE -> blockData |= FULLY_PASSABLE_MAYBE_MASK;
        }

        // isBlockNormalCube goes through a guava cache that allocates on every single hit
        // 8% of the whole search was spent asking if air is a cube. it is not. get rekt guava
        Block block = state.getBlock();
        if (MovementHelper.isBlockNormalCube(state) || block == Blocks.GLASS || block instanceof StainedGlassBlock) {
            blockData |= CAN_PLACE_AGAINST_MASK;
        }

        if (blocksToDisallowBreaking.contains(block)
                || block == Blocks.ICE // ice becomes water, and water can mess up the path
                || block instanceof InfestedBlock) { // obvious reasons
            blockData |= NEVER_BREAK_MASK;
        }

        if (!state.getFluidState().isEmpty()) {
            blockData |= IS_LIQUID_MASK;
            if (MovementHelper.isWater(state)) {
                blockData |= IS_WATER_MASK;
                if (state.getFluidState().getType() instanceof WaterFluid && state.getFluidState().isSource()) {
                    blockData |= IS_WATER_SOURCE_MASK;
                    if (block instanceof LiquidBlock || block == Blocks.KELP || block == Blocks.KELP_PLANT
                            || block == Blocks.SEAGRASS || block == Blocks.TALL_SEAGRASS) {
                        blockData |= IS_SUBMERSIBLE_WATER_MASK;
                    }
                }
            } else if (MovementHelper.isLava(state)) {
                blockData |= IS_LAVA_MASK;
            }
            if (MovementHelper.isWaterloggedSolidTop(state)) {
                blockData |= IS_WATERLOGGED_SOLID_TOP_MASK;
            }
            if (state == FrostedIceBlock.meltsInto() && state.getValue(LiquidBlock.LEVEL) == 0) {
                blockData |= IS_FROST_WALKER_TARGET_MASK;
            }
        }

        if (MovementHelper.avoidWalkingInto(state)) {
            blockData |= AVOID_WALKING_INTO_MASK;
        }

        if (MovementHelper.isClimbable(block)) {
            blockData |= IS_CLIMBABLE_MASK;
        }

        if (block instanceof FallingBlock) {
            blockData |= IS_FALLING_MASK;
        }

        if (MovementHelper.isBottomSlab(state)) {
            blockData |= IS_BOTTOM_SLAB_MASK;
        }

        if (block instanceof SnowLayerBlock) {
            blockData |= IS_REPLACEABLE_MAYBE_MASK;
        } else if (block instanceof AirBlock
                || block == Blocks.LARGE_FERN
                || block == Blocks.TALL_GRASS
                || state.canBeReplaced()) {
            blockData |= IS_REPLACEABLE_MASK;
        }

        if (block instanceof DoorBlock) {
            blockData |= IS_DOOR_MASK;
        }
        if (block instanceof TrapDoorBlock) {
            blockData |= IS_TRAPDOOR_MASK;
            if (MovementHelper.isHandOpenableTrapdoor(block)) {
                blockData |= IS_HAND_OPENABLE_TRAPDOOR_MASK;
            }
            if (state.getValue(TrapDoorBlock.OPEN)) {
                blockData |= IS_TRAPDOOR_OPEN_MASK;
            }
            if (state.getValue(TrapDoorBlock.HALF) == Half.TOP) {
                blockData |= IS_TRAPDOOR_TOP_MASK;
            }
        }
        if (block == Blocks.SCAFFOLDING) {
            blockData |= IS_SCAFFOLDING_MASK;
        }
        if (block == Blocks.BUBBLE_COLUMN) {
            if (state.getValue(BubbleColumnBlock.DRAG_DOWN)) {
                blockData |= IS_BUBBLE_COLUMN_DOWN_MASK;
            } else {
                blockData |= IS_BUBBLE_COLUMN_UP_MASK;
                blockData |= IS_SUBMERSIBLE_WATER_MASK;
            }
        }
        if (block instanceof FenceGateBlock) {
            blockData |= IS_FENCE_GATE_MASK;
        }

        blockData |= COMPLETED_MASK;

        data[id] = blockData; // in theory, this is thread "safe" because every thread should compute the exact same int to write?
        return blockData;
    }

    // the flags live on the blockstate itself (mixin), stamped with our generation so an old table's answer gets ignored
    // the registry array is what fills that in, and is the whole story when there's no mixin (i.e. running the
    // pathfinder outside the game, which is a thing you can do now)
    public int flags(BlockState state) {
        if (STAMPED_STATES) {
            IBlockStateFlags stamped = (IBlockStateFlags) state;
            long word = stamped.baritone$getPathingFlags();
            if ((int) (word >>> 32) == generation) {
                return (int) word;
            }
            int blockData = flagsFromRegistry(state);
            stamped.baritone$setPathingFlags(generationShift | (blockData & 0xFFFFFFFFL));
            return blockData;
        }
        return flagsFromRegistry(state);
    }

    private int flagsFromRegistry(BlockState state) {
        int id = Block.BLOCK_STATE_REGISTRY.getId(state);
        int blockData = data[id];
        if ((blockData & COMPLETED_MASK) == 0) { // we need to fill in the data
            blockData = fillData(id, state);
        }
        return blockData;
    }

    public boolean canWalkOn(BlockStateInterface bsi, int x, int y, int z, BlockState state) {
        return canWalkOn(bsi, x, y, z, state, flags(state));
    }

    public boolean canWalkOn(BlockStateInterface bsi, int x, int y, int z, BlockState state, int blockData) {
        return canWalkOn(bsi, x, y, z, state, blockData, Baritone.settings().assumeWalkOnWater.value);
    }

    public boolean canWalkOn(BlockStateInterface bsi, int x, int y, int z, BlockState state, int blockData, boolean assumeWalkOnWater) {
        if ((blockData & CAN_WALK_ON_MAYBE_MASK) != 0) {
            return MovementHelper.canWalkOnPosition(bsi, x, y, z, state, assumeWalkOnWater);
        } else {
            return (blockData & CAN_WALK_ON_MASK) != 0;
        }
    }

    public boolean canWalkThrough(BlockStateInterface bsi, int x, int y, int z, BlockState state) {
        return canWalkThrough(bsi, x, y, z, state, flags(state));
    }

    public boolean canWalkThrough(BlockStateInterface bsi, int x, int y, int z, BlockState state, int blockData) {
        return canWalkThrough(bsi, x, y, z, state, blockData, Baritone.settings().assumeWalkOnWater.value);
    }

    public boolean canWalkThrough(BlockStateInterface bsi, int x, int y, int z, BlockState state, int blockData, boolean assumeWalkOnWater) {
        if ((blockData & CAN_WALK_THROUGH_MAYBE_MASK) != 0) {
            return MovementHelper.canWalkThroughPosition(bsi, x, y, z, state, assumeWalkOnWater);
        } else {
            return (blockData & CAN_WALK_THROUGH_MASK) != 0;
        }
    }

    public boolean fullyPassable(BlockStateInterface bsi, int x, int y, int z, BlockState state) {
        return fullyPassable(bsi, x, y, z, state, flags(state));
    }

    public boolean fullyPassable(BlockStateInterface bsi, int x, int y, int z, BlockState state, int blockData) {
        if ((blockData & FULLY_PASSABLE_MAYBE_MASK) != 0) {
            return MovementHelper.fullyPassablePosition(bsi, x, y, z, state);
        } else {
            return (blockData & FULLY_PASSABLE_MASK) != 0;
        }
    }

    public boolean isReplaceable(BlockStateInterface bsi, int x, int y, int z, BlockState state) {
        return isReplaceable(bsi, x, y, z, state, flags(state));
    }

    public boolean isReplaceable(BlockStateInterface bsi, int x, int y, int z, BlockState state, int blockData) {
        if ((blockData & IS_REPLACEABLE_MAYBE_MASK) != 0) {
            if (!bsi.worldContainsLoadedChunk(x, z)) {
                return true;
            }
            return state.getValue(SnowLayerBlock.LAYERS) == 1;
        }
        return (blockData & IS_REPLACEABLE_MASK) != 0;
    }

    // the block half of MovementHelper.canPlaceAgainst, the world border half is your problem
    public boolean canPlaceAgainst(BlockStateInterface bsi, BlockState state) {
        return (flags(state) & CAN_PLACE_AGAINST_MASK) != 0;
    }

    // the block half of MovementHelper.avoidBreaking, go look at the neighbours yourself
    public boolean neverBreak(BlockStateInterface bsi, BlockState state) {
        return (flags(state) & NEVER_BREAK_MASK) != 0;
    }
}
