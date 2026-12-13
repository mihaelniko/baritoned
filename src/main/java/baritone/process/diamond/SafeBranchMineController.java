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

package baritone.process.diamond;

import net.minecraft.core.BlockPos;

/**
 * Pure, headless-testable underground staircase descent/ascent and hazard-aware continuous
 * branch-mining navigator for {@link baritone.process.DiamondLoopProcess}.
 * <p>
 * Supports four cardinal gallery orientations so encountering a lava ocean or Deep Dark sculk
 * biome cleanly aborts the blocked branch or pivots the main gallery 90 degrees into fresh rock
 * without stalling over multi-hour sessions.
 */
public final class SafeBranchMineController {

    private static final int[] DIR_X = {1, 0, -1, 0};
    private static final int[] DIR_Z = {0, 1, 0, -1};
    private static final int STAIR_STEP_LEG = 8;

    private enum BranchPhase {
        MAIN_GALLERY,
        SIDE_BRANCH_OUT,
        SIDE_BRANCH_RETURN
    }

    // Recorded surface anchor for convenient return / re-descent
    private BlockPos surfaceEntryPos;

    // Staircase descent / ascent state
    private int stairDirIndex = 0;
    private BlockPos stairWaypoint;
    private int stairConsecutiveFails = 0;

    // Continuous branch-mine state
    private BlockPos branchOrigin;
    private int branchTargetY;
    private int branchSpacing = 4;
    private int branchLength = 32;
    private int galleryDirIndex = 0;
    private int branchNumber = 0;
    private BranchPhase branchPhase = BranchPhase.MAIN_GALLERY;
    private BlockPos branchWaypoint;
    private int consecutiveBranchAborts = 0;

    public void resetAll() {
        surfaceEntryPos = null;
        resetStair();
        resetBranch();
    }

    public void resetStair() {
        stairWaypoint = null;
        stairConsecutiveFails = 0;
    }

    public void resetBranch() {
        branchOrigin = null;
        branchWaypoint = null;
        branchNumber = 0;
        branchPhase = BranchPhase.MAIN_GALLERY;
        consecutiveBranchAborts = 0;
    }

    public void recordSurfaceEntryIfUnset(BlockPos pos) {
        if (surfaceEntryPos == null && pos != null) {
            surfaceEntryPos = pos.immutable();
        }
    }

    public void updateSurfaceEntry(BlockPos pos) {
        if (pos != null) {
            surfaceEntryPos = pos.immutable();
        }
    }

    public BlockPos surfaceEntryPos() {
        return surfaceEntryPos;
    }

    public int galleryDirX() {
        return DIR_X[galleryDirIndex];
    }

    public int galleryDirZ() {
        return DIR_Z[galleryDirIndex];
    }

    public int stairDirX() {
        return DIR_X[stairDirIndex];
    }

    public int stairDirZ() {
        return DIR_Z[stairDirIndex];
    }

    // -------------------------------------------------------------------------
    // Safe diagonal staircase descent & ascent (never digs straight down!)
    // -------------------------------------------------------------------------

    /**
     * Computes or advances a safe 1:1 diagonal staircase waypoint heading toward {@code targetY}.
     * Always moves horizontally along {@link #stairDirIndex} while descending or ascending so
     * Baritone builds a clean human-walkable staircase rather than a vertical 1x1 drop shaft.
     */
    public BlockPos nextStairWaypoint(BlockPos feet, int targetY, boolean calcFailed, boolean hazardAhead) {
        if (feet == null) {
            return null;
        }
        if (calcFailed || hazardAhead) {
            stairConsecutiveFails++;
            stairDirIndex = (stairDirIndex + 1) & 3;
            stairWaypoint = null;
        }
        if (stairWaypoint != null) {
            boolean reached = isNearWaypoint(feet, stairWaypoint, 2);
            boolean passedY = (targetY > feet.getY() && feet.getY() >= stairWaypoint.getY())
                    || (targetY < feet.getY() && feet.getY() <= stairWaypoint.getY());
            boolean tooFar = feet.distSqr(stairWaypoint) > 18 * 18;
            if (reached || passedY || tooFar) {
                stairConsecutiveFails = 0;
                stairWaypoint = null;
            }
        }
        if (stairWaypoint == null) {
            int dyTotal = targetY - feet.getY();
            if (Math.abs(dyTotal) <= 2) {
                stairWaypoint = new BlockPos(
                        feet.getX() + DIR_X[stairDirIndex] * 4,
                        targetY,
                        feet.getZ() + DIR_Z[stairDirIndex] * 4
                );
            } else {
                int step = Math.min(STAIR_STEP_LEG, Math.abs(dyTotal));
                int dy = dyTotal < 0 ? -step : step;
                stairWaypoint = new BlockPos(
                        feet.getX() + DIR_X[stairDirIndex] * step,
                        feet.getY() + dy,
                        feet.getZ() + DIR_Z[stairDirIndex] * step
                );
            }
        }
        return stairWaypoint;
    }

    // -------------------------------------------------------------------------
    // Continuous hazard-aware branch mining
    // -------------------------------------------------------------------------

    /**
     * Initializes or advances the continuous branch-mine pattern at {@code targetY}.
     */
    public BlockPos nextBranchWaypoint(
            BlockPos feet,
            int targetY,
            int spacing,
            int length,
            boolean calcFailed,
            boolean hazardAhead
    ) {
        if (feet == null) {
            return null;
        }
        int clampedSpacing = Math.max(3, spacing);
        int clampedLength = Math.max(12, length);
        if (branchOrigin == null || branchTargetY != targetY || Math.abs(feet.getY() - targetY) > 10) {
            initBranchAt(feet, targetY, clampedSpacing, clampedLength);
        }

        if (calcFailed || hazardAhead) {
            consecutiveBranchAborts++;
            if (consecutiveBranchAborts >= 3) {
                // Repeated lava ocean or Deep Dark along this heading -> pivot main gallery 90°!
                pivotGallery90(feet, targetY, clampedSpacing, clampedLength);
            } else {
                advanceBranchPhase();
            }
            return branchWaypoint;
        }

        if (branchWaypoint != null && isNearWaypoint(feet, branchWaypoint, 2)) {
            consecutiveBranchAborts = 0;
            advanceBranchPhase();
        }
        return branchWaypoint;
    }

    /**
     * Immediately pivots the main gallery away from a detected Deep Dark hazard position.
     */
    public BlockPos steerAwayFromHazard(BlockPos feet, BlockPos hazardPos, int targetY, int spacing, int length) {
        if (feet == null) {
            return branchWaypoint;
        }
        if (hazardPos != null) {
            int awayX = feet.getX() - hazardPos.getX();
            int awayZ = feet.getZ() - hazardPos.getZ();
            int bestDir = galleryDirIndex;
            int bestDot = Integer.MIN_VALUE;
            for (int i = 0; i < 4; i++) {
                int dot = DIR_X[i] * awayX + DIR_Z[i] * awayZ;
                if (dot > bestDot) {
                    bestDot = dot;
                    bestDir = i;
                }
            }
            galleryDirIndex = bestDir;
        } else {
            galleryDirIndex = (galleryDirIndex + 1) & 3;
        }
        initBranchAt(feet, targetY, Math.max(3, spacing), Math.max(12, length));
        return branchWaypoint;
    }

    public BlockPos currentBranchWaypoint() {
        return branchWaypoint;
    }

    public int activeHeadingDirX(BlockPos feet) {
        BlockPos wp = branchWaypoint != null ? branchWaypoint : stairWaypoint;
        if (wp == null || feet == null) {
            return DIR_X[galleryDirIndex];
        }
        int dx = wp.getX() - feet.getX();
        int dz = wp.getZ() - feet.getZ();
        if (Math.abs(dx) >= Math.abs(dz)) {
            return Integer.compare(dx, 0);
        }
        return 0;
    }

    public int activeHeadingDirZ(BlockPos feet) {
        BlockPos wp = branchWaypoint != null ? branchWaypoint : stairWaypoint;
        if (wp == null || feet == null) {
            return DIR_Z[galleryDirIndex];
        }
        int dx = wp.getX() - feet.getX();
        int dz = wp.getZ() - feet.getZ();
        if (Math.abs(dz) > Math.abs(dx)) {
            return Integer.compare(dz, 0);
        }
        return 0;
    }

    private void initBranchAt(BlockPos feet, int targetY, int spacing, int length) {
        this.branchOrigin = new BlockPos(feet.getX(), targetY, feet.getZ());
        this.branchTargetY = targetY;
        this.branchSpacing = spacing;
        this.branchLength = length;
        this.branchNumber = 0;
        this.branchPhase = BranchPhase.MAIN_GALLERY;
        this.consecutiveBranchAborts = 0;
        this.branchWaypoint = galleryPoint(1);
    }

    private void pivotGallery90(BlockPos feet, int targetY, int spacing, int length) {
        galleryDirIndex = (galleryDirIndex + 1) & 3;
        initBranchAt(feet, targetY, spacing, length);
    }

    private void advanceBranchPhase() {
        int gx = DIR_X[galleryDirIndex];
        int gz = DIR_Z[galleryDirIndex];
        // Perpendicular left/right vector
        int px = -gz;
        int pz = gx;
        BlockPos hub = galleryPoint(branchNumber + 1);

        switch (branchPhase) {
            case MAIN_GALLERY: {
                branchPhase = BranchPhase.SIDE_BRANCH_OUT;
                int side = (branchNumber % 2 == 0) ? 1 : -1;
                branchWaypoint = new BlockPos(
                        hub.getX() + px * side * branchLength,
                        branchTargetY,
                        hub.getZ() + pz * side * branchLength
                );
                break;
            }
            case SIDE_BRANCH_OUT: {
                branchPhase = BranchPhase.SIDE_BRANCH_RETURN;
                branchWaypoint = hub;
                break;
            }
            case SIDE_BRANCH_RETURN:
            default: {
                branchNumber++;
                branchPhase = BranchPhase.MAIN_GALLERY;
                branchWaypoint = galleryPoint(branchNumber + 1);
                break;
            }
        }
    }

    private BlockPos galleryPoint(int stepIndex) {
        return new BlockPos(
                branchOrigin.getX() + DIR_X[galleryDirIndex] * stepIndex * branchSpacing,
                branchTargetY,
                branchOrigin.getZ() + DIR_Z[galleryDirIndex] * stepIndex * branchSpacing
        );
    }

    private static boolean isNearWaypoint(BlockPos feet, BlockPos wp, int tol) {
        return Math.abs(feet.getX() - wp.getX()) <= tol
                && Math.abs(feet.getZ() - wp.getZ()) <= tol
                && Math.abs(feet.getY() - wp.getY()) <= tol;
    }
}
