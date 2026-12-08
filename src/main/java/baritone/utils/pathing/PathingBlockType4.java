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

package baritone.utils.pathing;

import baritone.pathing.movement.MovementHelper;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.level.dimension.DimensionType;

/**
 * 4-bit block taxonomy (16 nibble codes, {@code 0..15}) stored in sparse {@code .bcr2} chunk sections.
 * Preserves critical terrain distinctions (slabs, stairs, climbables, doors, fences, falling blocks,
 * unbreakable blocks, hard solids, non-fluid hazards, waterlogged tops) that were collapsed into 2 bits in {@code .bcr}.
 */
public enum PathingBlockType4 {

    AIR(0),
    WATER(1),
    LAVA_OR_FLOWING(2),
    SOLID(3),
    UNBREAKABLE(4),
    HARD_SOLID(5),
    FALLING(6),
    BOTTOM_SLAB(7),
    STAIR_OR_STEP(8),
    CLIMBABLE(9),
    DOOR_OR_GATE(10),
    FENCE_OR_WALL(11),
    SOUL_SAND(12),
    MAGMA(13),
    HAZARD(14),
    WATERLOGGED_SOLID(15);

    private static final PathingBlockType4[] BY_CODE = new PathingBlockType4[16];
    private static volatile BlockState WATERLOGGED_SOLID_STATE;

    static {
        for (PathingBlockType4 type : values()) {
            BY_CODE[type.code] = type;
        }
    }

    public final int code;

    PathingBlockType4(int code) {
        this.code = code;
    }

    public static PathingBlockType4 fromCode(int code) {
        return BY_CODE[code & 0xF];
    }

    /**
     * Converts a legacy 2-bit {@code .bcr} value ({@code 0=AIR, 1=WATER, 2=AVOID, 3=SOLID}) to its 4-bit equivalent.
     */
    public static int fromLegacy2BitCode(int legacy2Bit) {
        switch (legacy2Bit & 0b11) {
            case 0:
                return AIR.code;
            case 1:
                return WATER.code;
            case 2:
                return LAVA_OR_FLOWING.code;
            case 3:
            default:
                return SOLID.code;
        }
    }

    /**
     * Converts a 4-bit code back to legacy 2-bit {@link PathingBlockType} for backward-compatible {@code .bcr} export.
     */
    public static PathingBlockType toLegacy2Bit(int code) {
        switch (code & 0xF) {
            case 0:
                return PathingBlockType.AIR;
            case 1:
                return PathingBlockType.WATER;
            case 2:
            case 7:
            case 13:
            case 14:
                return PathingBlockType.AVOID;
            default:
                return PathingBlockType.SOLID;
        }
    }

    /**
     * Classifies a {@link BlockState} into its static 4-bit nibble code without neighbor lookups.
     * Note: still water sources are returned as {@link #WATER}; callers with chunk context should
     * promote water adjacent to flowing water to {@link #LAVA_OR_FLOWING}.
     */
    public static int classifyStatic(BlockState state) {
        Block block = state.getBlock();
        if (block instanceof AirBlock) {
            return AIR.code;
        }
        if (MovementHelper.isWaterloggedSolidTop(state)) {
            return WATERLOGGED_SOLID.code;
        }
        if (MovementHelper.isWater(state)) {
            return MovementHelper.possiblyFlowing(state) ? LAVA_OR_FLOWING.code : WATER.code;
        }
        if (MovementHelper.isLava(state) || !state.getFluidState().isEmpty()) {
            return LAVA_OR_FLOWING.code;
        }
        if (block == Blocks.MAGMA_BLOCK) {
            return MAGMA.code;
        }
        if (block == Blocks.SOUL_SAND) {
            return SOUL_SAND.code;
        }
        if (block == Blocks.CACTUS
                || block == Blocks.SWEET_BERRY_BUSH
                || block == Blocks.POWDER_SNOW
                || block == Blocks.WITHER_ROSE
                || block == Blocks.POINTED_DRIPSTONE
                || block == Blocks.CAVE_VINES
                || block == Blocks.CAVE_VINES_PLANT
                || (block instanceof CampfireBlock && state.getValue(CampfireBlock.LIT))
                || block instanceof BaseFireBlock
                || block == Blocks.END_PORTAL
                || block == Blocks.COBWEB
                || block == Blocks.BUBBLE_COLUMN) {
            return HAZARD.code;
        }
        if (MovementHelper.isBottomSlab(state)) {
            return BOTTOM_SLAB.code;
        }
        if (block instanceof StairBlock) {
            return STAIR_OR_STEP.code;
        }
        if (MovementHelper.isClimbable(block) || block == Blocks.SCAFFOLDING) {
            return CLIMBABLE.code;
        }
        if (block instanceof DoorBlock || block instanceof FenceGateBlock) {
            return DOOR_OR_GATE.code;
        }
        if (block instanceof FenceBlock || block instanceof WallBlock) {
            return FENCE_OR_WALL.code;
        }
        if (block == Blocks.BEDROCK
                || block == Blocks.BARRIER
                || block == Blocks.END_PORTAL_FRAME
                || block == Blocks.COMMAND_BLOCK
                || block == Blocks.CHAIN_COMMAND_BLOCK
                || block == Blocks.REPEATING_COMMAND_BLOCK
                || block == Blocks.JIGSAW
                || block == Blocks.STRUCTURE_BLOCK
                || block == Blocks.END_GATEWAY) {
            return UNBREAKABLE.code;
        }
        if (block == Blocks.OBSIDIAN
                || block == Blocks.CRYING_OBSIDIAN
                || block == Blocks.ANCIENT_DEBRIS
                || block == Blocks.REINFORCED_DEEPSLATE
                || block == Blocks.RESPAWN_ANCHOR) {
            return HARD_SOLID.code;
        }
        if (block instanceof FallingBlock) {
            return FALLING.code;
        }
        if (block instanceof TallGrassBlock || block instanceof DoublePlantBlock || block instanceof FlowerBlock) {
            return AIR.code;
        }
        return SOLID.code;
    }

    /**
     * Converts a 4-bit code to a representative {@link BlockState} for cached-world pathing queries.
     */
    public static BlockState toBlockState(int code, int shiftedY, DimensionType dimension, ResourceKey<Level> dimensionId) {
        switch (code & 0xF) {
            case 0:
                return Blocks.AIR.defaultBlockState();
            case 1:
                return Blocks.WATER.defaultBlockState();
            case 2:
                return Blocks.LAVA.defaultBlockState();
            case 3:
                if (shiftedY == dimension.logicalHeight() - 1 && dimension.hasCeiling()) {
                    return Blocks.BEDROCK.defaultBlockState();
                }
                if ((dimensionId == Level.OVERWORLD || dimensionId == Level.NETHER) && shiftedY < 5) {
                    return Blocks.OBSIDIAN.defaultBlockState();
                }
                if (dimensionId == Level.NETHER) {
                    return Blocks.NETHERRACK.defaultBlockState();
                } else if (dimensionId == Level.END) {
                    return Blocks.END_STONE.defaultBlockState();
                } else {
                    return Blocks.STONE.defaultBlockState();
                }
            case 4:
                return Blocks.BEDROCK.defaultBlockState();
            case 5:
                return Blocks.OBSIDIAN.defaultBlockState();
            case 6:
                return Blocks.GRAVEL.defaultBlockState();
            case 7:
                return Blocks.STONE_SLAB.defaultBlockState();
            case 8:
                return Blocks.COBBLESTONE_STAIRS.defaultBlockState();
            case 9:
                return Blocks.LADDER.defaultBlockState();
            case 10:
                return Blocks.OAK_DOOR.defaultBlockState();
            case 11:
                return Blocks.OAK_FENCE.defaultBlockState();
            case 12:
                return Blocks.SOUL_SAND.defaultBlockState();
            case 13:
                return Blocks.MAGMA_BLOCK.defaultBlockState();
            case 14:
                return Blocks.CACTUS.defaultBlockState();
            case 15:
                return waterloggedSolidState();
            default:
                return Blocks.AIR.defaultBlockState();
        }
    }

    private static BlockState waterloggedSolidState() {
        BlockState state = WATERLOGGED_SOLID_STATE;
        if (state == null) {
            state = Blocks.STONE_SLAB.defaultBlockState()
                    .setValue(SlabBlock.TYPE, SlabType.TOP)
                    .setValue(SlabBlock.WATERLOGGED, true);
            WATERLOGGED_SOLID_STATE = state;
        }
        return state;
    }

    /**
     * Whether a player can stand on top of a block of this 4-bit type for macro HPA* portal extraction.
     */
    public static boolean isMacroWalkableFloor(int code) {
        switch (code & 0xF) {
            case 3: // SOLID
            case 4: // UNBREAKABLE
            case 5: // HARD_SOLID
            case 6: // FALLING
            case 7: // BOTTOM_SLAB
            case 8: // STAIR_OR_STEP
            case 12: // SOUL_SAND
            case 15: // WATERLOGGED_SOLID
                return true;
            default:
                return false;
        }
    }

    /**
     * Whether a player can walk through a block of this 4-bit type without mining for macro HPA* portal extraction.
     */
    public static boolean isMacroPassable(int code) {
        switch (code & 0xF) {
            case 0: // AIR
            case 1: // WATER
            case 9: // CLIMBABLE
            case 10: // DOOR_OR_GATE
                return true;
            default:
                return false;
        }
    }
}
