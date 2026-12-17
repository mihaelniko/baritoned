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

package baritone.process.builder;

import baritone.api.utils.BetterBlockPos;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.AttachFace;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Pure structural and attachment dependency DAG analyzer for {@link baritone.process.BuilderProcess}.
 * <p>
 * Determines exact prerequisite support blocks for gravity blocks, floor/ceiling/wall attachments,
 * double-block structures (doors, beds, tall plants), and structural cantilevers, filtering and
 * ordering ready-to-place voxels bottom-up with local proximity sweeps.
 */
public final class BuildDependencyGraph {

    private static final Direction[] ALL_DIRECTIONS = Direction.values();

    private BuildDependencyGraph() {
    }

    /**
     * Returns all explicit support prerequisite positions that must exist in the world before
     * placing {@code desired} at {@code pos}.
     */
    public static List<BlockPos> requiredSupports(BlockPos pos, BlockState desired) {
        if (desired == null) {
            return Collections.emptyList();
        }
        Block block = desired.getBlock();

        // Gravity blocks (sand, gravel, concrete powder, anvil, dragon egg)
        if (block instanceof FallingBlock) {
            return Collections.singletonList(pos.below());
        }

        // Doors: upper half depends on lower half; lower half depends on floor below
        if (block instanceof DoorBlock) {
            return Collections.singletonList(pos.below());
        }

        // Tall double plants
        if (block instanceof DoublePlantBlock) {
            return Collections.singletonList(pos.below());
        }

        // Beds: head depends on foot + floor; foot depends on floor
        if (block instanceof BedBlock) {
            List<BlockPos> req = new ArrayList<>(2);
            req.add(pos.below());
            if (desired.hasProperty(BedBlock.PART) && desired.getValue(BedBlock.PART) == BedPart.HEAD
                    && desired.hasProperty(BedBlock.FACING)) {
                req.add(pos.relative(desired.getValue(BedBlock.FACING).getOpposite()));
            }
            return req;
        }

        // Lanterns: hanging -> above, standing -> below
        if (block instanceof LanternBlock) {
            boolean hanging = desired.hasProperty(LanternBlock.HANGING) && desired.getValue(LanternBlock.HANGING);
            return Collections.singletonList(hanging ? pos.above() : pos.below());
        }

        // Buttons, levers, grindstones (AttachFace: FLOOR / CEILING / WALL)
        if (block instanceof FaceAttachedHorizontalDirectionalBlock
                && desired.hasProperty(FaceAttachedHorizontalDirectionalBlock.FACE)) {
            AttachFace face = desired.getValue(FaceAttachedHorizontalDirectionalBlock.FACE);
            if (face == AttachFace.FLOOR) {
                return Collections.singletonList(pos.below());
            } else if (face == AttachFace.CEILING) {
                return Collections.singletonList(pos.above());
            } else if (desired.hasProperty(HorizontalDirectionalBlock.FACING)) {
                return Collections.singletonList(pos.relative(desired.getValue(HorizontalDirectionalBlock.FACING).getOpposite()));
            }
        }

        // Wall-mounted blocks (must be checked BEFORE TorchBlock since WallTorchBlock extends TorchBlock)
        if (block instanceof WallTorchBlock
                || block instanceof RedstoneWallTorchBlock
                || block instanceof WallSignBlock
                || block instanceof WallHangingSignBlock
                || block instanceof WallBannerBlock
                || block instanceof LadderBlock
                || block instanceof TripWireHookBlock
                || block instanceof CocoaBlock) {
            if (desired.hasProperty(HorizontalDirectionalBlock.FACING)) {
                return Collections.singletonList(pos.relative(desired.getValue(HorizontalDirectionalBlock.FACING).getOpposite()));
            }
        }

        // Floor-mounted blocks
        if (block instanceof BaseTorchBlock
                || block instanceof BaseRailBlock
                || block == Blocks.REDSTONE_WIRE
                || block instanceof DiodeBlock
                || block instanceof BasePressurePlateBlock
                || block instanceof CarpetBlock
                || block instanceof SnowLayerBlock
                || block instanceof StandingSignBlock
                || block instanceof BannerBlock
                || block instanceof VegetationBlock
                || block instanceof ScaffoldingBlock
                || block instanceof FlowerPotBlock
                || block instanceof CakeBlock
                || block instanceof CandleBlock) {
            return Collections.singletonList(pos.below());
        }

        return Collections.emptyList();
    }

    /**
     * Checks whether placing {@code desired} at {@code pos} has all explicit structural/attachment
     * prerequisites satisfied AND (when {@code requireCantileverSupport} is true) at least one
     * 6-adjacent solid support block already present in the world.
     */
    public static boolean isReadyToPlace(
            BetterBlockPos pos,
            BlockState desired,
            Set<BetterBlockPos> pendingPlacements,
            Predicate<BlockPos> isWorldSupport,
            boolean requireCantileverSupport
    ) {
        // Avoid building directly above pending blocks in the same column so we don't block lower work.
        if (pendingPlacements.contains(pos.below()) || pendingPlacements.contains(pos.below(2))) {
            return false;
        }

        // Upper halves of doors / tall plants are placed automatically by placing the lower half.
        if (desired != null && desired.hasProperty(DoorBlock.HALF)
                && desired.getValue(DoorBlock.HALF) == DoubleBlockHalf.UPPER
                && pendingPlacements.contains(pos.below())) {
            return false;
        }

        List<BlockPos> reqs = requiredSupports(pos, desired);
        if (!reqs.isEmpty()) {
            for (BlockPos req : reqs) {
                BetterBlockPos reqPos = BetterBlockPos.from(req);
                if (pendingPlacements.contains(reqPos) || !isWorldSupport.test(req)) {
                    return false;
                }
            }
            return true;
        }

        if (!requireCantileverSupport) {
            return true;
        }

        for (Direction dir : ALL_DIRECTIONS) {
            if (isWorldSupport.test(pos.relative(dir))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Filters candidate placement positions using the dependency DAG and orders ready blocks
     * bottom-up with local proximity sweeps around {@code playerPos}.
     * <p>
     * Falls back gracefully if a schematic is completely detached in mid-air (so building never
     * deadlocks when no candidate yet touches an existing world block).
     */
    public static List<BetterBlockPos> filterAndOrderReady(
            Collection<BetterBlockPos> candidates,
            Function<BetterBlockPos, BlockState> desiredLookup,
            Predicate<BlockPos> isWorldSupport,
            BetterBlockPos playerPos
    ) {
        if (candidates.isEmpty()) {
            return Collections.emptyList();
        }
        Set<BetterBlockPos> pendingSet = new HashSet<>(candidates);
        List<BetterBlockPos> ready = new ArrayList<>(candidates.size());

        // Pass 1: strict explicit dependencies + 6-adjacent cantilever support
        for (BetterBlockPos pos : candidates) {
            BlockState desired = desiredLookup.apply(pos);
            if (isReadyToPlace(pos, desired, pendingSet, isWorldSupport, true)) {
                ready.add(pos);
            }
        }

        // Pass 2: if structure is floating in mid-air, relax cantilever requirement while keeping
        // explicit support/gravity/attachment prerequisites.
        if (ready.isEmpty()) {
            for (BetterBlockPos pos : candidates) {
                BlockState desired = desiredLookup.apply(pos);
                if (isReadyToPlace(pos, desired, pendingSet, isWorldSupport, false)) {
                    ready.add(pos);
                }
            }
        }

        // Pass 3: last-resort fallback to lowest pending voxels (avoiding circular/missing support deadlocks)
        if (ready.isEmpty()) {
            for (BetterBlockPos pos : candidates) {
                if (!pendingSet.contains(pos.below())) {
                    ready.add(pos);
                }
            }
        }

        // Order bottom-up by Y layer, breaking ties by horizontal/3D distance to player for clean local sweeps.
        ready.sort(Comparator
                .comparingInt((BetterBlockPos p) -> p.y)
                .thenComparingDouble(p -> p.distSqr(playerPos)));
        return ready;
    }
}
