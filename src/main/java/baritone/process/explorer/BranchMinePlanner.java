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

package baritone.process.explorer;

import net.minecraft.core.BlockPos;

/**
 * Pure, deterministic human-style branch-mining planner for
 * {@link baritone.process.RealisticExplorerProcess}.
 * <p>
 * Digs a clean 2-high central main gallery along +X at {@code targetY}, branching alternatively
 * left (-Z) and right (+Z) every {@code branchSpacing} blocks and returning to the central gallery
 * before advancing to the next branch.
 */
public final class BranchMinePlanner {

    private enum Phase {
        MAIN_CORRIDOR,
        BRANCH_OUT,
        BRANCH_RETURN
    }

    private final BlockPos origin;
    private final int targetY;
    private final int branchSpacing;
    private final int branchLength;

    private int branchNumber = 0;
    private Phase phase = Phase.MAIN_CORRIDOR;
    private BlockPos currentWaypoint;

    public BranchMinePlanner(BlockPos origin, int targetY, int branchSpacing, int branchLength) {
        this.origin = origin.immutable();
        this.targetY = targetY;
        this.branchSpacing = Math.max(3, branchSpacing);
        this.branchLength = Math.max(6, branchLength);
        this.currentWaypoint = new BlockPos(origin.getX() + this.branchSpacing, this.targetY, origin.getZ());
    }

    public int getTargetY() {
        return targetY;
    }

    public BlockPos currentWaypoint() {
        return currentWaypoint;
    }

    public BlockPos advanceIfReached(BlockPos playerFeet) {
        if (Math.abs(playerFeet.getX() - currentWaypoint.getX()) <= 1
                && Math.abs(playerFeet.getZ() - currentWaypoint.getZ()) <= 1
                && Math.abs(playerFeet.getY() - currentWaypoint.getY()) <= 1) {
            advanceWaypoint();
        }
        return currentWaypoint;
    }

    public BlockPos advanceWaypoint() {
        int galleryX = origin.getX() + (branchNumber + 1) * branchSpacing;
        switch (phase) {
            case MAIN_CORRIDOR: {
                phase = Phase.BRANCH_OUT;
                int side = (branchNumber % 2 == 0) ? 1 : -1;
                currentWaypoint = new BlockPos(galleryX, targetY, origin.getZ() + side * branchLength);
                break;
            }
            case BRANCH_OUT: {
                phase = Phase.BRANCH_RETURN;
                currentWaypoint = new BlockPos(galleryX, targetY, origin.getZ());
                break;
            }
            case BRANCH_RETURN:
            default: {
                branchNumber++;
                phase = Phase.MAIN_CORRIDOR;
                int nextGalleryX = origin.getX() + (branchNumber + 1) * branchSpacing;
                currentWaypoint = new BlockPos(nextGalleryX, targetY, origin.getZ());
                break;
            }
        }
        return currentWaypoint;
    }
}
