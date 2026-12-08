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

package baritone.process.elytra;

import baritone.api.utils.BetterBlockPos;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.Mth;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CampfireBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;

/**
 * Semantic landing-pad evaluation, helical descent guidance, and touchdown flare helpers for Elytra 2.0.
 */
public final class LandingZoneEvaluator {

    private static final double HELICAL_ADVANCE_RAD = 0.45D;

    private LandingZoneEvaluator() {}

    /**
     * Evaluates whether a single surface {@link BlockState} is safe to land on.
     * <p>
     * Uses collision-shape semantics and explicit hazard rejection rather than a small hardcoded block allowlist,
     * covering all modern Overworld, Nether, and End terrain blocks (deepslate, basalt, blackstone, crimson/warped
     * nylium, purpur, mud, tuff, copper, leaves, etc.) and optional water landings.
     */
    public static boolean isSafeLandingState(BlockState state, boolean allowNetherFortress, boolean allowWaterLanding) {
        if (state == null || state.isAir()) {
            return false;
        }
        final Block block = state.getBlock();
        final FluidState fluid = state.getFluidState();

        if (!fluid.isEmpty()) {
            if (fluid.is(Fluids.WATER) && fluid.isSource() && block == Blocks.WATER) {
                return allowWaterLanding;
            }
            return false;
        }

        if (isHazardBlock(state, block)) {
            return false;
        }
        if (!allowNetherFortress && isNetherFortressBlock(block)) {
            return false;
        }

        // Shallow snow layers are acceptable landing cover, matching legacy behavior
        if (block == Blocks.SNOW) {
            return true;
        }

        final VoxelShape shape = state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
        if (shape.isEmpty()) {
            return false;
        }
        return shape.min(Direction.Axis.X) <= 0.0625D
                && shape.max(Direction.Axis.X) >= 0.9375D
                && shape.min(Direction.Axis.Z) <= 0.0625D
                && shape.max(Direction.Axis.Z) >= 0.9375D
                && shape.max(Direction.Axis.Y) >= 0.5D;
    }

    private static boolean isHazardBlock(BlockState state, Block block) {
        if (block == Blocks.LAVA
                || block == Blocks.FIRE
                || block == Blocks.SOUL_FIRE
                || block == Blocks.MAGMA_BLOCK
                || block == Blocks.CACTUS
                || block == Blocks.WITHER_ROSE
                || block == Blocks.SWEET_BERRY_BUSH
                || block == Blocks.POWDER_SNOW
                || block == Blocks.POINTED_DRIPSTONE
                || block == Blocks.COBWEB
                || block == Blocks.BUBBLE_COLUMN
                || block == Blocks.STONECUTTER
                || block == Blocks.SLIME_BLOCK) {
            return true;
        }
        return block instanceof CampfireBlock && state.getValue(CampfireBlock.LIT);
    }

    private static boolean isNetherFortressBlock(Block block) {
        return block == Blocks.NETHER_BRICKS
                || block == Blocks.RED_NETHER_BRICKS
                || block == Blocks.CRACKED_NETHER_BRICKS
                || block == Blocks.CHISELED_NETHER_BRICKS
                || block == Blocks.NETHER_BRICK_SLAB;
    }

    /**
     * Checks whether a square pad of radius {@code padRadius} around {@code center} is a safe landing zone.
     * For water landings, also requires at least 2 blocks of water depth at the center so the player does not
     * slam into the lakebed.
     */
    public static boolean isPadSafe(
            BlockGetter world,
            BlockPos center,
            int padRadius,
            boolean allowNetherFortress,
            boolean allowWaterLanding
    ) {
        final BlockState centerState = world.getBlockState(center);
        if (!isSafeLandingState(centerState, allowNetherFortress, allowWaterLanding)) {
            return false;
        }

        final boolean waterPad = centerState.getBlock() == Blocks.WATER;
        if (waterPad) {
            BlockState belowCenter = world.getBlockState(center.below());
            if (!belowCenter.getFluidState().is(Fluids.WATER)) {
                return false;
            }
        }

        BlockPos.MutableBlockPos mut = new BlockPos.MutableBlockPos();
        for (int dx = -padRadius; dx <= padRadius; dx++) {
            for (int dz = -padRadius; dz <= padRadius; dz++) {
                if (dx == 0 && dz == 0) {
                    continue;
                }
                mut.set(center.getX() + dx, center.getY(), center.getZ() + dz);
                BlockState neighbor = world.getBlockState(mut);
                if (!isSafeLandingState(neighbor, allowNetherFortress, allowWaterLanding)) {
                    return false;
                }
                if (waterPad && neighbor.getBlock() == Blocks.WATER) {
                    // Prevent shallow 1-block water edges on water pads from hurting on overshoot
                    BlockState belowNeighbor = world.getBlockState(mut.setY(center.getY() - 1));
                    if (!belowNeighbor.getFluidState().is(Fluids.WATER)
                            && !isSafeLandingState(belowNeighbor, allowNetherFortress, false)) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    /**
     * Computes a shrinking helical descent waypoint above {@code padSurface} so the player loses
     * altitude safely around the landing pad instead of stalling straight down or overshooting.
     */
    public static Vec3 computeHelicalApproachTarget(Vec3 playerPos, BetterBlockPos padSurface) {
        final double centerX = padSurface.x + 0.5D;
        final double centerZ = padSurface.z + 0.5D;
        final double surfaceTopY = padSurface.y + 1.0D;
        final double heightAbove = Math.max(0.0D, playerPos.y - surfaceTopY);

        if (heightAbove <= 5.0D) {
            return new Vec3(centerX, surfaceTopY + 1.2D, centerZ);
        }

        final double orbitRadius = Mth.clamp(heightAbove * 0.55D, 3.5D, 16.0D);
        final double relX = playerPos.x - centerX;
        final double relZ = playerPos.z - centerZ;
        final double currentAngle = (relX * relX + relZ * relZ) > 0.25D
                ? Math.atan2(relZ, relX)
                : 0.0D;
        final double targetAngle = currentAngle + HELICAL_ADVANCE_RAD;

        final double targetX = centerX + Math.cos(targetAngle) * orbitRadius;
        final double targetZ = centerZ + Math.sin(targetAngle) * orbitRadius;
        final double targetY = Math.max(surfaceTopY + 1.5D, playerPos.y - 3.0D);
        return new Vec3(targetX, targetY, targetZ);
    }

    /**
     * Returns {@code true} when the player is close enough to the landing surface with enough horizontal
     * velocity that a brief nose-up flare should be commanded to bleed impact speed before touchdown.
     */
    public static boolean shouldFlareForTouchdown(double heightAboveSurface, double horizSpeed) {
        return heightAboveSurface >= 0.0D && heightAboveSurface <= 5.5D && horizSpeed > 0.35D;
    }
}
