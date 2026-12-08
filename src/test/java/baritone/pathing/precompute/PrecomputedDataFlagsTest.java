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
import baritone.utils.pathing.BetterWorldBorder;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.level.border.WorldBorder;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.List;

import static baritone.pathing.precompute.PrecomputedData.*;
import static org.junit.Assert.*;

public class PrecomputedDataFlagsTest {

    @BeforeClass
    public static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static BlockStateInterface stubBsi(boolean loaded) {
        return new BlockStateInterface(new BetterWorldBorder(new WorldBorder()), -64, 384) {
            @Override
            protected BlockState getUncached(int x, int y, int z) {
                return Blocks.AIR.defaultBlockState();
            }

            @Override
            public boolean isLoaded(int x, int z) {
                return loaded;
            }

            @Override
            public boolean worldContainsLoadedChunk(int blockX, int blockZ) {
                return loaded;
            }
        };
    }

    @Test
    public void all21FlagBitsMatchMovementHelperAcrossRepresentativeStates() {
        boolean prevMagma = Baritone.settings().allowWalkOnMagmaBlocks.value;
        boolean prevBottomSlab = Baritone.settings().allowWalkOnBottomSlab.value;
        boolean prevVines = Baritone.settings().allowVines.value;
        boolean prevLava = Baritone.settings().assumeWalkOnLava.value;
        try {
            Baritone.settings().allowWalkOnMagmaBlocks.value = false;
            Baritone.settings().allowWalkOnBottomSlab.value = true;
            Baritone.settings().allowVines.value = true;
            Baritone.settings().assumeWalkOnLava.value = false;

            PrecomputedData pre = PrecomputedData.forCurrentSettings();
            BlockStateInterface loadedBsi = stubBsi(true);
            BlockStateInterface unloadedBsi = stubBsi(false);

            List<BlockState> states = List.of(
                    Blocks.AIR.defaultBlockState(),
                    Blocks.STONE.defaultBlockState(),
                    Blocks.WATER.defaultBlockState(), // source water (also FrostWalker target)
                    Blocks.WATER.defaultBlockState().setValue(LiquidBlock.LEVEL, 4), // flowing water
                    Blocks.LAVA.defaultBlockState(),
                    Blocks.LAVA.defaultBlockState().setValue(LiquidBlock.LEVEL, 2),
                    Blocks.QUARTZ_SLAB.defaultBlockState().setValue(SlabBlock.TYPE, SlabType.TOP).setValue(BlockStateProperties.WATERLOGGED, false),
                    Blocks.QUARTZ_SLAB.defaultBlockState().setValue(SlabBlock.TYPE, SlabType.BOTTOM).setValue(BlockStateProperties.WATERLOGGED, false),
                    Blocks.QUARTZ_SLAB.defaultBlockState().setValue(SlabBlock.TYPE, SlabType.DOUBLE).setValue(BlockStateProperties.WATERLOGGED, false),
                    Blocks.QUARTZ_SLAB.defaultBlockState().setValue(SlabBlock.TYPE, SlabType.TOP).setValue(BlockStateProperties.WATERLOGGED, true),
                    Blocks.QUARTZ_SLAB.defaultBlockState().setValue(SlabBlock.TYPE, SlabType.BOTTOM).setValue(BlockStateProperties.WATERLOGGED, true),
                    Blocks.LADDER.defaultBlockState(),
                    Blocks.VINE.defaultBlockState(),
                    Blocks.GRAVEL.defaultBlockState(),
                    Blocks.SAND.defaultBlockState(),
                    Blocks.OAK_DOOR.defaultBlockState(),
                    Blocks.IRON_DOOR.defaultBlockState(),
                    Blocks.SNOW.defaultBlockState().setValue(SnowLayerBlock.LAYERS, 1),
                    Blocks.SNOW.defaultBlockState().setValue(SnowLayerBlock.LAYERS, 4),
                    Blocks.SOUL_SAND.defaultBlockState(),
                    Blocks.MAGMA_BLOCK.defaultBlockState(),
                    Blocks.SWEET_BERRY_BUSH.defaultBlockState(),
                    Blocks.POWDER_SNOW.defaultBlockState(),
                    Blocks.TALL_GRASS.defaultBlockState(),
                    Blocks.LARGE_FERN.defaultBlockState(),
                    Blocks.ICE.defaultBlockState(),
                    Blocks.INFESTED_STONE.defaultBlockState(),
                    Blocks.GLASS.defaultBlockState(),
                    Blocks.OAK_TRAPDOOR.defaultBlockState(),
                    Blocks.OAK_TRAPDOOR.defaultBlockState().setValue(TrapDoorBlock.OPEN, true),
                    Blocks.OAK_TRAPDOOR.defaultBlockState().setValue(TrapDoorBlock.HALF, net.minecraft.world.level.block.state.properties.Half.TOP),
                    Blocks.COPPER_TRAPDOOR.asList().get(0).defaultBlockState(),
                    Blocks.IRON_TRAPDOOR.defaultBlockState(),
                    Blocks.SCAFFOLDING.defaultBlockState(),
                    Blocks.BUBBLE_COLUMN.defaultBlockState().setValue(BubbleColumnBlock.DRAG_DOWN, false),
                    Blocks.BUBBLE_COLUMN.defaultBlockState().setValue(BubbleColumnBlock.DRAG_DOWN, true),
                    Blocks.OAK_FENCE_GATE.defaultBlockState(),
                    Blocks.TWISTING_VINES.defaultBlockState(),
                    Blocks.WEEPING_VINES.defaultBlockState()
            );

            for (BlockState state : states) {
                int f = pre.flags(state);
                Block block = state.getBlock();
                String label = state.toString();

                assertNotEquals("COMPLETED_MASK for " + label, 0, f & COMPLETED_MASK);

                // Original 9 bits
                Ternary fp = MovementHelper.fullyPassableBlockState(state);
                assertEquals("FULLY_PASSABLE for " + label, fp == Ternary.YES, (f & FULLY_PASSABLE_MASK) != 0);
                assertEquals("FULLY_PASSABLE_MAYBE for " + label, fp == Ternary.MAYBE, (f & FULLY_PASSABLE_MAYBE_MASK) != 0);

                Ternary cwt = MovementHelper.canWalkThroughBlockState(state);
                assertEquals("CAN_WALK_THROUGH for " + label, cwt == Ternary.YES, (f & CAN_WALK_THROUGH_MASK) != 0);
                assertEquals("CAN_WALK_THROUGH_MAYBE for " + label, cwt == Ternary.MAYBE, (f & CAN_WALK_THROUGH_MAYBE_MASK) != 0);

                Ternary cwo = MovementHelper.canWalkOnBlockState(state);
                assertEquals("CAN_WALK_ON for " + label, cwo == Ternary.YES, (f & CAN_WALK_ON_MASK) != 0);
                assertEquals("CAN_WALK_ON_MAYBE for " + label, cwo == Ternary.MAYBE, (f & CAN_WALK_ON_MAYBE_MASK) != 0);

                assertEquals("CAN_PLACE_AGAINST for " + label,
                        MovementHelper.isBlockNormalCube(state) || block == Blocks.GLASS || block instanceof StainedGlassBlock,
                        (f & CAN_PLACE_AGAINST_MASK) != 0);
                assertEquals("NEVER_BREAK for " + label,
                        Baritone.settings().blocksToDisallowBreaking.value.contains(block) || block == Blocks.ICE || block instanceof InfestedBlock,
                        (f & NEVER_BREAK_MASK) != 0);

                // New 12 bits (9..20)
                assertEquals("IS_WATER for " + label, MovementHelper.isWater(state), (f & IS_WATER_MASK) != 0);
                assertEquals("IS_LAVA for " + label, MovementHelper.isLava(state), (f & IS_LAVA_MASK) != 0);
                assertEquals("IS_LIQUID for " + label, !state.getFluidState().isEmpty(), (f & IS_LIQUID_MASK) != 0);
                assertEquals("AVOID_WALKING_INTO for " + label, MovementHelper.avoidWalkingInto(state), (f & AVOID_WALKING_INTO_MASK) != 0);
                assertEquals("IS_CLIMBABLE for " + label, MovementHelper.isClimbable(block), (f & IS_CLIMBABLE_MASK) != 0);
                assertEquals("IS_FALLING for " + label, block instanceof FallingBlock, (f & IS_FALLING_MASK) != 0);
                assertEquals("IS_BOTTOM_SLAB for " + label, MovementHelper.isBottomSlab(state), (f & IS_BOTTOM_SLAB_MASK) != 0);
                assertEquals("IS_WATERLOGGED_SOLID_TOP for " + label, MovementHelper.isWaterloggedSolidTop(state), (f & IS_WATERLOGGED_SOLID_TOP_MASK) != 0);
                assertEquals("IS_REPLACEABLE_MAYBE for " + label, block instanceof SnowLayerBlock, (f & IS_REPLACEABLE_MAYBE_MASK) != 0);
                assertEquals("isReplaceable(loaded) for " + label,
                        MovementHelper.isReplaceable(0, 64, 0, state, loadedBsi),
                        pre.isReplaceable(loadedBsi, 0, 64, 0, state, f));
                assertEquals("isReplaceable(unloaded) for " + label,
                        MovementHelper.isReplaceable(0, 64, 0, state, unloadedBsi),
                        pre.isReplaceable(unloadedBsi, 0, 64, 0, state, f));
                boolean expectedFrostTarget = state == FrostedIceBlock.meltsInto() && state.getValue(LiquidBlock.LEVEL) == 0;
                assertEquals("IS_FROST_WALKER_TARGET for " + label, expectedFrostTarget, (f & IS_FROST_WALKER_TARGET_MASK) != 0);
                assertEquals("IS_DOOR for " + label, block instanceof DoorBlock, (f & IS_DOOR_MASK) != 0);
                assertEquals("IS_TRAPDOOR for " + label, block instanceof TrapDoorBlock, (f & IS_TRAPDOOR_MASK) != 0);
                assertEquals("IS_HAND_OPENABLE_TRAPDOOR for " + label, MovementHelper.isHandOpenableTrapdoor(block), (f & IS_HAND_OPENABLE_TRAPDOOR_MASK) != 0);
                assertEquals("IS_TRAPDOOR_OPEN for " + label, block instanceof TrapDoorBlock && state.getValue(TrapDoorBlock.OPEN), (f & IS_TRAPDOOR_OPEN_MASK) != 0);
                assertEquals("IS_TRAPDOOR_TOP for " + label, block instanceof TrapDoorBlock && state.getValue(TrapDoorBlock.HALF) == net.minecraft.world.level.block.state.properties.Half.TOP, (f & IS_TRAPDOOR_TOP_MASK) != 0);
                assertEquals("IS_SCAFFOLDING for " + label, block == Blocks.SCAFFOLDING, (f & IS_SCAFFOLDING_MASK) != 0);
                assertEquals("IS_BUBBLE_COLUMN_UP for " + label, MovementHelper.isUpwardBubbleColumn(state), (f & IS_BUBBLE_COLUMN_UP_MASK) != 0);
                assertEquals("IS_BUBBLE_COLUMN_DOWN for " + label, MovementHelper.isDownwardBubbleColumn(state), (f & IS_BUBBLE_COLUMN_DOWN_MASK) != 0);
                assertEquals("IS_FENCE_GATE for " + label, block instanceof FenceGateBlock, (f & IS_FENCE_GATE_MASK) != 0);
                assertEquals("IS_WATER_SOURCE for " + label,
                        state.getFluidState().getType() instanceof net.minecraft.world.level.material.WaterFluid && state.getFluidState().isSource(),
                        (f & IS_WATER_SOURCE_MASK) != 0);
            }
        } finally {
            Baritone.settings().allowWalkOnMagmaBlocks.value = prevMagma;
            Baritone.settings().allowWalkOnBottomSlab.value = prevBottomSlab;
            Baritone.settings().allowVines.value = prevVines;
            Baritone.settings().assumeWalkOnLava.value = prevLava;
        }
    }

    @Test
    public void invalidatesCleanlyWhenSettingsChange() {
        boolean prevMagma = Baritone.settings().allowWalkOnMagmaBlocks.value;
        try {
            Baritone.settings().allowWalkOnMagmaBlocks.value = false;
            PrecomputedData pre1 = PrecomputedData.forCurrentSettings();
            BlockState magma = Blocks.MAGMA_BLOCK.defaultBlockState();
            assertNotEquals(0, pre1.flags(magma) & AVOID_WALKING_INTO_MASK);
            assertEquals(0, pre1.flags(magma) & CAN_WALK_ON_MASK);

            Baritone.settings().allowWalkOnMagmaBlocks.value = true;
            PrecomputedData pre2 = PrecomputedData.forCurrentSettings();
            assertNotSame(pre1, pre2);
            assertEquals(0, pre2.flags(magma) & AVOID_WALKING_INTO_MASK);
            assertNotEquals(0, pre2.flags(magma) & CAN_WALK_ON_MASK);
        } finally {
            Baritone.settings().allowWalkOnMagmaBlocks.value = prevMagma;
            PrecomputedData.forCurrentSettings();
        }
    }
}
