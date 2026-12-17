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

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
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
    private static final int BRANCH_STEP_LEG = 8;

    private enum BranchPhase {
        MAIN_GALLERY,
        SIDE_BRANCH_OUT,
        SIDE_BRANCH_SHIFT,
        SIDE_BRANCH_RETURN
    }

    // Recorded surface anchor for convenient return / re-descent
    private BlockPos surfaceEntryPos;

    // Staircase descent / ascent state
    private int stairDirIndex = 0;
    private BlockPos stairWaypoint;
    private int stairConsecutiveFails = 0;
    private boolean stairBypassMode = false;
    private int stairBypassRounds = 0;
    private int stairBypassDirIndex = -1;
    private BlockPos lastStairHazardPivotPos;
    private int stairHazardPivotsAtPos = 0;
    private int stairProgressTargetY = Integer.MIN_VALUE;
    private int stairBestDistToTargetY = Integer.MAX_VALUE;
    private int stairNoProgressCount = 0;

    // Continuous branch-mine state
    private BlockPos branchOrigin;
    private int branchTargetY;
    private int branchSpacing = 4;
    private int branchLength = 32;
    private int galleryDirIndex = 0;
    private int branchNumber = 0;
    private int branchLegDistance = 0;
    private BranchPhase branchPhase = BranchPhase.MAIN_GALLERY;
    private BlockPos branchWaypoint;
    private int consecutiveBranchAborts = 0;
    private BlockPos lastBranchHazardPivotPos;
    private int branchHazardPivotsAtPos = 0;
    private BlockPos lastBranchCalcFailPos;
    private int branchCalcFailsAtPos = 0;
    private BlockPos abortedGalleryAnchor;
    private int abortedGalleryDirsMask = 0;
    private int branchYOffset = 0;
    private int allDirsBlockedCount = 0;
    private final LongOpenHashSet visitedBranchCells = new LongOpenHashSet();

    public void resetAll() {
        surfaceEntryPos = null;
        visitedBranchCells.clear();
        resetStair();
        resetBranch();
    }

    public void resetStair() {
        stairWaypoint = null;
        stairConsecutiveFails = 0;
        stairBypassMode = false;
        stairBypassRounds = 0;
        stairBypassDirIndex = -1;
        lastStairHazardPivotPos = null;
        stairHazardPivotsAtPos = 0;
        stairProgressTargetY = Integer.MIN_VALUE;
        stairBestDistToTargetY = Integer.MAX_VALUE;
        stairNoProgressCount = 0;
    }

    public boolean isStairBypassing() {
        return stairBypassMode;
    }

    public void resetBranch() {
        branchOrigin = null;
        branchWaypoint = null;
        branchNumber = 0;
        branchLegDistance = 0;
        branchPhase = BranchPhase.MAIN_GALLERY;
        consecutiveBranchAborts = 0;
        lastBranchHazardPivotPos = null;
        branchHazardPivotsAtPos = 0;
        lastBranchCalcFailPos = null;
        branchCalcFailsAtPos = 0;
        abortedGalleryAnchor = null;
        abortedGalleryDirsMask = 0;
        branchYOffset = 0;
        allDirsBlockedCount = 0;
    }

    /**
     * Returns the effective mining Y level after applying any active vertical pocket-escape offset
     * (used when all 4 horizontal cardinal directions at {@code baseTargetY} are blocked by a flooded
     * cavern, aquifer, or lava sea inside the same 36-block pocket).
     */
    public int effectiveTargetY(int baseTargetY) {
        return baseTargetY + branchYOffset;
    }

    /**
     * Clears any active vertical pocket-escape offset once the player has moved more than 36 blocks
     * horizontally away from the blocked cave/lava pocket.
     */
    public void clearExpiredPocketEscape(BlockPos feet) {
        if (feet != null && abortedGalleryAnchor != null && horizontalDistSq(feet, abortedGalleryAnchor) > 36L * 36L) {
            abortedGalleryAnchor = null;
            abortedGalleryDirsMask = 0;
            branchYOffset = 0;
            allDirsBlockedCount = 0;
        }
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
        return nextStairWaypoint(feet, targetY, calcFailed, hazardAhead, false);
    }

    public BlockPos nextStairWaypoint(
            BlockPos feet, int targetY, boolean calcFailed, boolean hazardAhead, boolean forcePivotDuringBypass) {
        if (feet == null) {
            return null;
        }
        if (stairProgressTargetY != targetY) {
            stairProgressTargetY = targetY;
            stairBestDistToTargetY = Math.abs(targetY - feet.getY());
            stairNoProgressCount = 0;
            stairBypassRounds = 0;
            stairBypassDirIndex = -1;
        }
        int curDistYNow = Math.abs(targetY - feet.getY());
        if (curDistYNow <= stairBestDistToTargetY - 2) {
            stairBestDistToTargetY = curDistYNow;
            stairNoProgressCount = 0;
            stairConsecutiveFails = 0;
            stairBypassRounds = 0;
            stairBypassDirIndex = -1;
        }
        if (lastStairHazardPivotPos != null && feet.distSqr(lastStairHazardPivotPos) >= 4) {
            lastStairHazardPivotPos = null;
            stairHazardPivotsAtPos = 0;
        }
        // Prevent infinite 4-direction spinning when water/lava/mob hazards surround all 4 cardinal
        // headings at the exact same spot: after trying all 4 directions, commit to the waypoint and
        // let A* safely route around hazards (only rotating again on actual calcFailed!).
        // Acute mob-cave threats (e.g. Skeleton/Creeper ahead while unarmored) may force a pivot even
        // during horizontal stairBypassMode so we never ping-pong back into the exact same Skeleton!
        boolean effectiveHazard = hazardAhead && (!stairBypassMode || forcePivotDuringBypass) && stairHazardPivotsAtPos < 4;
        if (calcFailed || effectiveHazard) {
            stairConsecutiveFails++;
            if (effectiveHazard && !calcFailed) {
                lastStairHazardPivotPos = feet.immutable();
                stairHazardPivotsAtPos++;
            }
            if (stairBypassMode && (calcFailed || (effectiveHazard && forcePivotDuringBypass)) && stairBypassDirIndex >= 0) {
                stairBypassDirIndex = (stairBypassDirIndex + 1) & 3;
            }
            stairDirIndex = (stairDirIndex + 1) & 3;
            // After a horizontal bypass around a wide aquifer/cavern ceiling, NEVER try descending
            // straight backwards along the exact reverse heading we just escaped from (prevents
            // exact h2 12:00..75:00 8-block (121,38,161)<->(121,37,169) bounce loop!).
            if (!stairBypassMode && stairBypassRounds > 0 && stairBypassDirIndex >= 0
                    && stairDirIndex == ((stairBypassDirIndex + 2) & 3)) {
                stairDirIndex = (stairDirIndex + 1) & 3;
                stairConsecutiveFails++;
            }
            stairWaypoint = null;
        }
        if (stairWaypoint != null) {
            int dyLeft = Math.abs(targetY - feet.getY());
            boolean reached = stairBypassMode
                    ? isNearWaypoint(feet, stairWaypoint, 2)
                    : (dyLeft <= 3
                            ? (feet.getY() == stairWaypoint.getY()
                                    && Math.abs(feet.getX() - stairWaypoint.getX()) <= 1
                                    && Math.abs(feet.getZ() - stairWaypoint.getZ()) <= 1)
                            : isNearWaypoint(feet, stairWaypoint, 2));
            boolean passedY = !stairBypassMode
                    && ((targetY > feet.getY() && feet.getY() >= stairWaypoint.getY())
                            || (targetY < feet.getY() && feet.getY() <= stairWaypoint.getY()));
            int maxDist = stairBypassMode ? 48 : 18;
            boolean tooFar = feet.distSqr(stairWaypoint) > maxDist * maxDist;
            if (tooFar) {
                // Drifting 18+ blocks away from stairWaypoint (e.g. A* climbing back UP a shaft to
                // detour around a cavern/water/lava wall!) means this heading is blocked — rotate
                // 90° and increment stairConsecutiveFails instead of resetting to the exact same
                // blocked heading in an infinite Y=43 <-> Y=50 staircase yo-yo!
                stairConsecutiveFails++;
                stairNoProgressCount++;
                stairDirIndex = (stairDirIndex + 1) & 3;
                stairBypassMode = false;
                stairWaypoint = null;
            } else if (reached || passedY) {
                if (stairBypassMode) {
                    stairConsecutiveFails = 0;
                    stairBypassMode = false;
                    // Resume descending FORWARD along the bypass heading (never reversing!)
                    if (stairBypassDirIndex >= 0) {
                        stairDirIndex = stairBypassDirIndex;
                    }
                    stairWaypoint = null;
                } else {
                    int curDistY = Math.abs(targetY - feet.getY());
                    if (curDistY <= stairBestDistToTargetY - 2) {
                        stairBestDistToTargetY = curDistY;
                        stairNoProgressCount = 0;
                        stairConsecutiveFails = 0;
                        stairBypassRounds = 0;
                        stairBypassDirIndex = -1;
                    } else {
                        // Reached/passed a step without beating our best depth toward targetY ->
                        // rotate away and escalate to horizontal bypass if repeating in the same shaft!
                        stairNoProgressCount++;
                        stairDirIndex = (stairDirIndex + 1) & 3;
                        if (stairBypassRounds > 0 && stairBypassDirIndex >= 0
                                && stairDirIndex == ((stairBypassDirIndex + 2) & 3)) {
                            stairDirIndex = (stairDirIndex + 1) & 3;
                        }
                        if (stairNoProgressCount >= 2) {
                            stairConsecutiveFails = Math.max(stairConsecutiveFails + 2, 4);
                        } else {
                            stairConsecutiveFails++;
                        }
                    }
                    stairBypassMode = false;
                    stairWaypoint = null;
                }
            }
        }
        if (stairWaypoint == null) {
            if (stairConsecutiveFails >= 4) {
                // All cardinal diagonal steps around this spot failed (e.g. wide flooded aquifer, lava lake,
                // or deep cavern directly beneath feet). Bypass monotonically forward at feet.y with
                // escalating step lengths (10 -> 16 -> 22 -> 28 -> 34 blocks) without reversing!
                stairBypassMode = true;
                stairBypassRounds++;
                if (stairBypassDirIndex < 0) {
                    stairBypassDirIndex = stairDirIndex;
                } else {
                    stairDirIndex = stairBypassDirIndex;
                }
                int tier = Math.min(4, Math.max(stairBypassRounds, stairConsecutiveFails / 4));
                int bypassStep = 4 + tier * 6; // 10, 16, 22, 28, 34
                stairWaypoint = new BlockPos(
                        feet.getX() + DIR_X[stairBypassDirIndex] * bypassStep,
                        feet.getY(),
                        feet.getZ() + DIR_Z[stairBypassDirIndex] * bypassStep
                );
            } else {
                stairBypassMode = false;
                int dyTotal = targetY - feet.getY();
                if (Math.abs(dyTotal) <= 2) {
                    int step = Math.max(2, Math.abs(dyTotal));
                    stairWaypoint = new BlockPos(
                            feet.getX() + DIR_X[stairDirIndex] * step,
                            targetY,
                            feet.getZ() + DIR_Z[stairDirIndex] * step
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
        recordVisitedCell(feet.getX(), feet.getZ());
        clearExpiredPocketEscape(feet);
        int effectiveY = effectiveTargetY(targetY);
        int clampedSpacing = Math.max(3, spacing);
        int clampedLength = Math.max(12, length);
        int maxWpDist = Math.max(24, clampedSpacing * 3);
        if (branchOrigin == null || branchTargetY != effectiveY
                || Math.abs(feet.getY() - effectiveY) > 10
                || branchWaypoint == null
                || feet.distSqr(branchWaypoint) > maxWpDist * maxWpDist) {
            // Pick the freshest cardinal heading (minimum overlap with already-mined 8x8 cells,
            // preferring stairDirIndex on ties) so re-anchoring after a mid-run iron/surface detour
            // ALWAYS drives into virgin rock instead of cross-hatching back over old tunnels!
            this.galleryDirIndex = chooseFreshestGalleryDirection(feet, this.stairDirIndex, clampedSpacing, clampedLength);
            initBranchAt(feet, effectiveY, clampedSpacing, clampedLength);
        } else {
            // Dynamically apply barren-biome branch length extension (e.g. 48 -> 128 when entering
            // MC 26.3 SULFUR_CAVES mid-branch!) so we punch straight out instead of U-turning inside sulfur!
            this.branchLength = clampedLength;
        }

        if (lastBranchHazardPivotPos != null && feet.distSqr(lastBranchHazardPivotPos) >= 4) {
            lastBranchHazardPivotPos = null;
            branchHazardPivotsAtPos = 0;
        }
        if (lastBranchCalcFailPos != null && feet.distSqr(lastBranchCalcFailPos) >= 4) {
            lastBranchCalcFailPos = null;
            branchCalcFailsAtPos = 0;
        }
        boolean effectiveHazard = hazardAhead && branchHazardPivotsAtPos < 4;
        if (calcFailed || effectiveHazard) {
            consecutiveBranchAborts++;
            if (calcFailed) {
                if (lastBranchCalcFailPos == null || feet.distSqr(lastBranchCalcFailPos) >= 4) {
                    lastBranchCalcFailPos = feet.immutable();
                    branchCalcFailsAtPos = 1;
                } else {
                    branchCalcFailsAtPos++;
                }
            } else {
                lastBranchHazardPivotPos = feet.immutable();
                branchHazardPivotsAtPos++;
            }
            if (consecutiveBranchAborts >= 3 || branchCalcFailsAtPos >= 2) {
                // Repeated path failures at the same spot or repeated lava/Deep Dark along this heading -> pivot main gallery 90°!
                pivotGallery90(feet, targetY, clampedSpacing, clampedLength);
            } else {
                advanceBranchPhase(true);
            }
            return branchWaypoint;
        }

        boolean arrived = branchWaypoint != null
                && feet.getX() == branchWaypoint.getX()
                && feet.getZ() == branchWaypoint.getZ()
                && Math.abs(feet.getY() - branchWaypoint.getY()) <= 1;
        if (arrived) {
            consecutiveBranchAborts = 0;
            lastBranchCalcFailPos = null;
            branchCalcFailsAtPos = 0;
            advanceBranchPhase(false);
        }
        return branchWaypoint;
    }

    /**
     * Marks the current gallery direction as aborted and pivots 90° into fresh rock when branch mining
     * drifted far off {@code targetY} (e.g., following an existing downward staircase into a yo-yo loop).
     */
    public BlockPos abortGalleryDirectionForDrift(BlockPos feet, int targetY, int spacing, int length) {
        if (feet == null) {
            return branchWaypoint;
        }
        pivotGallery90(feet, targetY, Math.max(3, spacing), Math.max(12, length));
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
        initBranchAt(feet, effectiveTargetY(targetY), Math.max(3, spacing), Math.max(12, length));
        return branchWaypoint;
    }

    public BlockPos currentBranchWaypoint() {
        return branchWaypoint;
    }

    public boolean isShiftingLane() {
        return branchPhase == BranchPhase.SIDE_BRANCH_SHIFT;
    }

    /**
     * Returns {@code true} when {@code feet} is positioned cleanly on a straight side-branch leg
     * at a 4-block poke-hole interval ({@code 4, 8, ..., branchLength - 4}), clear of both the
     * main gallery and the serpentine U-turn shift corridor.
     */
    public boolean isAtPokeStation(BlockPos feet) {
        return isAtPokeStation(feet, 4);
    }

    public boolean isAtPokeStation(BlockPos feet, int stride) {
        if (feet == null || branchOrigin == null) {
            return false;
        }
        if (branchPhase != BranchPhase.SIDE_BRANCH_OUT && branchPhase != BranchPhase.SIDE_BRANCH_RETURN) {
            return false;
        }
        int step = Math.max(4, stride);
        int gx = DIR_X[galleryDirIndex];
        int gz = DIR_Z[galleryDirIndex];
        int px = -gz;
        int pz = gx;
        BlockPos hub = galleryPoint(branchNumber + 1);
        int offGallery = (feet.getX() - hub.getX()) * gx + (feet.getZ() - hub.getZ()) * gz;
        if (offGallery != 0) {
            return false;
        }
        int dist = (feet.getX() - hub.getX()) * px + (feet.getZ() - hub.getZ()) * pz;
        return dist >= step && dist <= branchLength - 4 && (dist % step == 0);
    }

    /**
     * Returns the perpendicular horizontal poke-hole axis X component for the active side-branch leg
     * (aligned with the main gallery axis so 4-deep left/right poke-holes cover fresh rock between lanes).
     */
    public int pokeAxisX() {
        return DIR_X[galleryDirIndex];
    }

    /**
     * Returns the perpendicular horizontal poke-hole axis Z component for the active side-branch leg.
     */
    public int pokeAxisZ() {
        return DIR_Z[galleryDirIndex];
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
        this.branchLegDistance = 0;
        this.branchPhase = BranchPhase.MAIN_GALLERY;
        this.consecutiveBranchAborts = 0;
        this.lastBranchCalcFailPos = null;
        this.branchCalcFailsAtPos = 0;
        this.branchWaypoint = galleryPoint(1);
    }

    private int chooseFreshestGalleryDirection(BlockPos feet, int preferredDir, int spacing, int length) {
        boolean hasAbortedMask = abortedGalleryAnchor != null
                && abortedGalleryDirsMask != 0
                && horizontalDistSq(feet, abortedGalleryAnchor) <= 36L * 36L;
        if (visitedBranchCells.isEmpty() && !hasAbortedMask) {
            return preferredDir & 3;
        }
        int p = preferredDir & 3;
        int[] candidateDirs = {
                p,
                (p + 1) & 3,
                (p + 3) & 3,
                (p + 2) & 3
        };
        int bestDir = candidateDirs[0];
        int bestScore = Integer.MAX_VALUE;
        for (int dir : candidateDirs) {
            int overlap = countSwathOverlap(feet, dir, spacing, length);
            int score = overlap + (hasAbortedMask && ((abortedGalleryDirsMask & (1 << dir)) != 0) ? 1000 : 0);
            if (score < bestScore) {
                bestScore = score;
                bestDir = dir;
            }
        }
        return bestDir;
    }

    private void pivotGallery90(BlockPos feet, int baseTargetY, int spacing, int length) {
        // Remember which gallery headings already aborted inside this 36-block pocket (strictly larger
        // than the 20-block escape leg!) so two opposite hazard walls (e.g. X=650 WEST and X=669 EAST)
        // can NEVER wipe the mask on every bounce and ping-pong back and forth forever!
        if (abortedGalleryAnchor == null || horizontalDistSq(feet, abortedGalleryAnchor) > 36L * 36L) {
            abortedGalleryAnchor = feet.immutable();
            abortedGalleryDirsMask = 0;
            branchYOffset = 0;
            allDirsBlockedCount = 0;
        }
        abortedGalleryDirsMask |= (1 << galleryDirIndex);
        boolean escalatedVertically = false;
        if ((abortedGalleryDirsMask & 0b1111) == 0b1111) {
            // All 4 horizontal directions inside this 36-block pocket failed (flooded cavern / aquifer /
            // lava lake surrounding us on all sides at current Y) -> shift elevation vertically into
            // solid rock overhead (e.g. Y=16 -> Y=28, or Y=-54 -> Y=-48) so we climb OUT of the trap!
            allDirsBlockedCount++;
            branchYOffset = nextVerticalEscapeOffset(baseTargetY, allDirsBlockedCount);
            abortedGalleryDirsMask = 0;
            escalatedVertically = true;
        }
        int effectiveY = effectiveTargetY(baseTargetY);
        int reverseDir = (galleryDirIndex + 2) & 3;
        int[] candidateDirs = {
                (galleryDirIndex + 1) & 3,
                (galleryDirIndex + 3) & 3,
                reverseDir
        };
        int bestDir = candidateDirs[0];
        int bestScore = Integer.MAX_VALUE;
        int bestRawOverlap = 0;
        for (int dir : candidateDirs) {
            int overlap = countSwathOverlap(feet, dir, spacing, length);
            int score = overlap
                    + (((abortedGalleryDirsMask & (1 << dir)) != 0) ? 1000 : 0)
                    + (dir == reverseDir ? 40 : 0);
            if (score < bestScore) {
                bestScore = score;
                bestDir = dir;
                bestRawOverlap = overlap;
            }
        }
        galleryDirIndex = bestDir;
        initBranchAt(feet, effectiveY, spacing, length);
        // When escaping a multi-sided hazard corner or retreating down an already-mined heading,
        // push the initial gallery leg >= 18 blocks out so we fully clear the 16-block lava pocket
        // before starting new perpendicular side branches!
        if (escalatedVertically || bestRawOverlap > 0 || Integer.bitCount(abortedGalleryDirsMask) >= 2) {
            int escapeSteps = Math.min(4, Math.max(2, (18 + branchSpacing - 1) / branchSpacing));
            this.branchNumber = escapeSteps - 1;
            this.branchWaypoint = galleryPoint(escapeSteps);
        }
    }

    private static int nextVerticalEscapeOffset(int baseTargetY, int escalation) {
        int[] offsets = baseTargetY >= 0
                ? new int[]{12, 24, -12, 32}
                : new int[]{6, 12, 18, 24};
        return offsets[Math.max(0, escalation - 1) % offsets.length];
    }

    private static long horizontalDistSq(BlockPos a, BlockPos b) {
        long dx = a.getX() - b.getX();
        long dz = a.getZ() - b.getZ();
        return dx * dx + dz * dz;
    }

    private void recordVisitedCell(int x, int z) {
        if (visitedBranchCells.size() >= 2048) {
            visitedBranchCells.clear();
        }
        visitedBranchCells.add(cellKey(x, z));
    }

    private int countSwathOverlap(BlockPos feet, int dirIndex, int spacing, int length) {
        int gx = DIR_X[dirIndex];
        int gz = DIR_Z[dirIndex];
        int px = -gz;
        int pz = gx;
        long feetCell = cellKey(feet.getX(), feet.getZ());
        int overlap = 0;
        int maxDist = Math.max(16, Math.min(48, length));
        for (int lane = 1; lane <= 3; lane++) {
            int hubX = feet.getX() + gx * lane * spacing;
            int hubZ = feet.getZ() + gz * lane * spacing;
            for (int d = 0; d <= maxDist; d += 8) {
                int sx = hubX + px * d;
                int sz = hubZ + pz * d;
                long key = cellKey(sx, sz);
                if (key != feetCell && visitedBranchCells.contains(key)) {
                    overlap++;
                }
            }
        }
        return overlap;
    }

    private static long cellKey(int x, int z) {
        return (((long) Math.floorDiv(x, 8)) << 32) | (Math.floorDiv(z, 8) & 0xFFFFFFFFL);
    }

    private void advanceBranchPhase(boolean aborted) {
        int gx = DIR_X[galleryDirIndex];
        int gz = DIR_Z[galleryDirIndex];
        // Perpendicular left/right vector
        int px = -gz;
        int pz = gx;
        BlockPos hub = galleryPoint(branchNumber + 1);
        int side = 1; // Serpentine comb: always mine out +perp, shift +gallery by branchSpacing, mine back -perp (100% fresh rock!)
        // Keep each sub-leg strictly shorter than branchSpacing so A* NEVER detours back into the adjacent empty tunnel,
        // while using up to 8-block legs on spacing=10 (cutting dead-stop A* recalculations in half!).
        int stepLeg = Math.min(BRANCH_STEP_LEG, Math.max(2, branchSpacing - 2));

        switch (branchPhase) {
            case MAIN_GALLERY: {
                branchPhase = BranchPhase.SIDE_BRANCH_OUT;
                branchLegDistance = Math.min(stepLeg, branchLength);
                branchWaypoint = new BlockPos(
                        hub.getX() + px * side * branchLegDistance,
                        branchTargetY,
                        hub.getZ() + pz * side * branchLegDistance
                );
                break;
            }
            case SIDE_BRANCH_OUT: {
                if (!aborted && branchLegDistance < branchLength) {
                    branchLegDistance = Math.min(branchLength, branchLegDistance + stepLeg);
                    branchWaypoint = new BlockPos(
                            hub.getX() + px * side * branchLegDistance,
                            branchTargetY,
                            hub.getZ() + pz * side * branchLegDistance
                    );
                } else {
                    // Serpentine U-turn: sidestep along gallery by branchSpacing into fresh rock instead of walking back through empty tunnel!
                    branchNumber++;
                    branchPhase = BranchPhase.SIDE_BRANCH_SHIFT;
                    BlockPos nextHub = galleryPoint(branchNumber + 1);
                    branchWaypoint = new BlockPos(
                            nextHub.getX() + px * side * branchLegDistance,
                            branchTargetY,
                            nextHub.getZ() + pz * side * branchLegDistance
                    );
                }
                break;
            }
            case SIDE_BRANCH_SHIFT: {
                branchPhase = BranchPhase.SIDE_BRANCH_RETURN;
                branchLegDistance = Math.max(0, branchLegDistance - stepLeg);
                branchWaypoint = new BlockPos(
                        hub.getX() + px * side * branchLegDistance,
                        branchTargetY,
                        hub.getZ() + pz * side * branchLegDistance
                );
                break;
            }
            case SIDE_BRANCH_RETURN:
            default: {
                if (!aborted && branchLegDistance > 0) {
                    branchLegDistance = Math.max(0, branchLegDistance - stepLeg);
                    branchWaypoint = new BlockPos(
                            hub.getX() + px * side * branchLegDistance,
                            branchTargetY,
                            hub.getZ() + pz * side * branchLegDistance
                    );
                } else {
                    branchNumber++;
                    branchLegDistance = 0;
                    branchPhase = BranchPhase.MAIN_GALLERY;
                    branchWaypoint = galleryPoint(branchNumber + 1);
                }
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
