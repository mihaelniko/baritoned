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

import baritone.behavior.human.HumanVision;
import baritone.behavior.look.ForkableRandom;
import baritone.utils.BlockStateInterface;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import java.util.Optional;
import java.util.Set;

/**
 * Pure, deterministic overland roaming strategy and visible cave-entrance detector for
 * {@link baritone.process.RealisticExplorerProcess} and {@link baritone.process.DiamondLoopProcess}.
 */
public final class SurfaceRoamStrategy {

    private static final Set<Block> NATURAL_LAND_FLOORS = Set.of(
            Blocks.GRASS_BLOCK, Blocks.DIRT, Blocks.COARSE_DIRT, Blocks.PODZOL,
            Blocks.MYCELIUM, Blocks.ROOTED_DIRT, Blocks.MOSS_BLOCK
    );

    private static final Set<Block> BEACH_OR_SHORE_FLOORS = Set.of(
            Blocks.SAND, Blocks.RED_SAND, Blocks.GRAVEL, Blocks.CLAY
    );

    private static final Set<Block> LIVESTOCK_BARREN_FLOORS = Set.of(
            Blocks.MUD, Blocks.MUDDY_MANGROVE_ROOTS, Blocks.MANGROVE_ROOTS,
            Blocks.SAND, Blocks.RED_SAND, Blocks.TERRACOTTA,
            Blocks.GRAVEL, Blocks.CLAY, Blocks.SNOW_BLOCK, Blocks.PACKED_ICE, Blocks.BLUE_ICE
    );

    private static final Set<Block> CAVE_ROOF_ROCKS = Set.of(
            Blocks.STONE, Blocks.DEEPSLATE, Blocks.TUFF, Blocks.GRANITE,
            Blocks.DIORITE, Blocks.ANDESITE, Blocks.SANDSTONE, Blocks.RED_SANDSTONE,
            Blocks.TERRACOTTA, Blocks.DRIPSTONE_BLOCK, Blocks.CALCITE, Blocks.BASALT,
            Blocks.BLACKSTONE, Blocks.NETHERRACK, Blocks.COBBLESTONE, Blocks.MOSSY_COBBLESTONE,
            Blocks.COAL_ORE, Blocks.IRON_ORE, Blocks.COPPER_ORE, Blocks.GOLD_ORE
    );

    private final ForkableRandom rng;
    private final LongOpenHashSet visitedCells = new LongOpenHashSet();
    private final LongOpenHashSet visitedMacroCells = new LongOpenHashSet();
    private double headingRad;
    private double macroHeadingRad;
    private BlockPos activeWaypoint;
    private int consecutiveRevisitChoices;
    private int revisitHeat;
    private int oceanCrossingSteps;
    private boolean crossingWater;

    public SurfaceRoamStrategy() {
        this(0xCAFE_F00D_1234L);
    }

    public SurfaceRoamStrategy(long seed) {
        this.rng = new ForkableRandom(seed);
        this.headingRad = this.rng.nextDouble() * Math.PI * 2.0;
        this.macroHeadingRad = this.headingRad;
    }

    public void reset() {
        activeWaypoint = null;
        visitedCells.clear();
        visitedMacroCells.clear();
        consecutiveRevisitChoices = 0;
        revisitHeat = 0;
        oceanCrossingSteps = 0;
        crossingWater = false;
        macroHeadingRad = headingRad;
    }

    public boolean isCrossingWater() {
        return crossingWater;
    }

    /**
     * Redirects surface roaming away from a combat/retreat encounter: clears the stale pre-combat
     * waypoint (so we NEVER walk 30 blocks straight back into the Skeleton/Spider we just fled!)
     * and aligns both {@code headingRad} and {@code macroHeadingRad} with the player's escape yaw.
     */
    public void redirectAwayFromThreat(float playerYawDeg) {
        activeWaypoint = null;
        // Minecraft yaw: forward is (-sin(yaw), cos(yaw)) in (x, z) -> atan2(dz, dx)
        double yawRad = Math.toRadians(playerYawDeg);
        double fx = -Math.sin(yawRad);
        double fz = Math.cos(yawRad);
        double escapeRad = wrapRadians(Math.atan2(fz, fx));
        headingRad = escapeRad;
        macroHeadingRad = escapeRad;
    }

    private static long surfaceCellKey(int x, int z) {
        // 32x32 grid ensures backtracking parallel to an old desert trail still incurs the revisit penalty
        return (((long) Math.floorDiv(x, 32)) << 32) | (Math.floorDiv(z, 32) & 0xFFFFFFFFL);
    }

    private static long macroCellKey(int x, int z) {
        // 96x96 macro grid catches 40-80 block parallel U-turns back across a Desert we already traversed!
        return (((long) Math.floorDiv(x, 96)) << 32) | (Math.floorDiv(z, 96) & 0xFFFFFFFFL);
    }

    /**
     * Pure peninsula-dead-end revisit detector: returns {@code true} when a candidate dry-land
     * waypoint falls inside a previously visited 32x32 cell OR steps into a distinct previously
     * visited 96x96 macro cell (preventing 40-80 block parallel U-turns back across an already-
     * traversed barren Desert when hitting a coastal peninsula tip!).
     */
    public static boolean isRevisitedLandTarget(
            boolean inVisitedCell,
            boolean inVisitedMacroCell,
            boolean sameMacroCell
    ) {
        return inVisitedCell || (!sameMacroCell && inVisitedMacroCell);
    }

    /**
     * Pure revisit-heat increment: hitting a coastal dead end where the ONLY dry land leads back
     * into already-visited territory immediately reaches the ocean-crossing threshold (+4) without
     * flipping {@code macroHeadingRad} 180° back across the Desert!
     */
    public static int computeRevisitHeatGain(boolean bouncedOffCoast) {
        return bouncedOffCoast ? 4 : 2;
    }

    /**
     * Pure macro-heading reversal guard: when escaping a revisit loop ({@code revisitHeat >= 4}),
     * rotate {@code macroHeadingRad} 135° away from the revisited waypoint so the ocean/continent
     * crossing breaks OUT into fresh territory instead of marching straight back along the exact
     * heading that caused the revisit loop!
     */
    public static double computeRevisitEscapeHeading(double currentMacroRad, double revisitedStepRad) {
        double dot = Math.cos(currentMacroRad - revisitedStepRad);
        return dot > 0.25 ? wrapRadians(revisitedStepRad + Math.PI * 0.75) : currentMacroRad;
    }

    /**
     * Pure coastal macro-heading commit guard: allow a coastal bounce to steer {@code macroHeadingRad}
     * up to ~105° left/right along a coastline, but NEVER let a peninsula tip flip {@code macroHeadingRad}
     * > 105° back toward where we came from!
     */
    public static boolean shouldCommitCoastalMacroHeading(double oldMacroRad, double newHeadingRad) {
        return Math.cos(newHeadingRad - oldMacroRad) >= -0.25;
    }

    public BlockPos currentWaypoint() {
        return activeWaypoint;
    }

    public void clearActiveWaypoint() {
        activeWaypoint = null;
    }

    /**
     * Pure classifier for surface floors belonging to biomes that spawn zero passive livestock
     * (Mangrove Swamps, Deserts, Badlands, Beaches, Ice Spikes) so {@code GATHER_FOOD} actively
     * exits them toward grassy plains/forests instead of circling Mangrove trees or dunes.
     */
    public static boolean isLivestockBarrenFloor(Block block) {
        return block != null && LIVESTOCK_BARREN_FLOORS.contains(block);
    }

    /**
     * Pure horizon-beacon eligibility rule:
     * <ul>
     *   <li>When searching for wood/general roaming ({@code !seekingFood}), lock onto any visible
     *       tree canopy or green biome across barren terrain.</li>
     *   <li>When searching for food ({@code seekingFood}), NEVER lock onto Mangrove trees (which
     *       trap food roaming in a circle inside livestock-empty Mangrove Swamps) and only use
     *       the horizon beacon while standing on barren/water terrain to pull straight onto a
     *       visible grassy biome ({@code hasGreenBiome}).</li>
     * </ul>
     */
    public static boolean isSuitableHorizonBeacon(
            boolean seekingFood,
            boolean hasVisibleTree,
            boolean isMangroveTree,
            boolean hasGreenBiome,
            boolean onBarrenOrWater
    ) {
        if (seekingFood) {
            return onBarrenOrWater && hasGreenBiome && !isMangroveTree;
        }
        return hasVisibleTree || hasGreenBiome;
    }

    /**
     * Picks a scenic reachable dry-land surface waypoint {@code 16..42} blocks ahead along an
     * organically drifting heading. Strongly prefers inland grass/forest terrain over beaches and
     * water, searches a full 360° ring before ever considering water, and never emits a floating
     * mid-air waypoint above water.
     */
    public BlockPos chooseNextWaypoint(BlockStateInterface bsi, BlockPos playerFeet) {
        return chooseNextWaypoint(bsi, playerFeet, false);
    }

    public BlockPos chooseNextWaypoint(BlockStateInterface bsi, BlockPos playerFeet, boolean seekingFood) {
        if (visitedCells.size() > 2048) {
            visitedCells.clear();
        }
        if (visitedMacroCells.size() > 1024) {
            visitedMacroCells.clear();
        }
        visitedCells.add(surfaceCellKey(playerFeet.getX(), playerFeet.getZ()));
        visitedMacroCells.add(macroCellKey(playerFeet.getX(), playerFeet.getZ()));

        boolean inWaterNow = bsi != null
                && (!bsi.get0(playerFeet.getX(), playerFeet.getY(), playerFeet.getZ()).getFluidState().isEmpty()
                || !bsi.get0(playerFeet.getX(), playerFeet.getY() - 1, playerFeet.getZ()).getFluidState().isEmpty());

        // Horizon tree / green-biome beacon: like a real human scanning the horizon from a desert,
        // badlands, mangrove swamp, beach, or ocean crossing, immediately steer toward visible trees
        // (for wood) or lush grass biomes (for food/animals) up to 60 blocks away via legit LOS.
        Block curFloorBlock = bsi != null ? bsi.get0(playerFeet.getX(), playerFeet.getY() - 1, playerFeet.getZ()).getBlock() : Blocks.GRASS_BLOCK;
        boolean onBarrenOrWater = inWaterNow || !NATURAL_LAND_FLOORS.contains(curFloorBlock)
                || (seekingFood && isLivestockBarrenFloor(curFloorBlock));
        if (bsi != null && (onBarrenOrWater || (!seekingFood && visitedCells.size() >= 3))) {
            BlockPos horizonBeacon = probeHorizonTreeOrGreenBiome(bsi, playerFeet, onBarrenOrWater, seekingFood);
            if (horizonBeacon != null) {
                double dx = horizonBeacon.getX() - playerFeet.getX();
                double dz = horizonBeacon.getZ() - playerFeet.getZ();
                if (dx * dx + dz * dz >= 16.0) {
                    headingRad = Math.atan2(dz, dx);
                    macroHeadingRad = headingRad;
                }
                boolean beaconInWater = !bsi.get0(horizonBeacon.getX(), horizonBeacon.getY() - 1, horizonBeacon.getZ()).getFluidState().isEmpty()
                        || !bsi.get0(horizonBeacon.getX(), horizonBeacon.getY(), horizonBeacon.getZ()).getFluidState().isEmpty();
                crossingWater = beaconInWater;
                if (!inWaterNow && !beaconInWater) {
                    oceanCrossingSteps = 0;
                }
                consecutiveRevisitChoices = 0;
                revisitHeat = Math.max(0, revisitHeat - 1);
                activeWaypoint = horizonBeacon;
                return horizonBeacon;
            }
        }

        // Tighter heading drift when roaming long barren stretches so Deserts/Badlands/Islands exit linearly
        double driftDeg = visitedCells.size() >= 6 ? 12.0 : 25.0;
        headingRad = wrapRadians(headingRad + (rng.nextDouble() * 2.0 - 1.0) * Math.toRadians(driftDeg));

        // Pass 1: forward dry-land cone (±66°) at 22..40 blocks
        boolean bouncedOffCoast = false;
        BlockPos best = sampleDryLand(bsi, playerFeet, headingRad, 7, Math.toRadians(22.0), 22.0, 40.0, true, seekingFood);

        // Pass 2: if forward cone hit coast/ocean/cliff, scan full 360° ring at 16..44 blocks to turn inland!
        if (best == null) {
            bouncedOffCoast = true;
            best = sampleDryLand(bsi, playerFeet, headingRad, 16, (Math.PI * 2.0) / 16.0, 16.0, 44.0, false, seekingFood);
        }

        // Pass 3: still surrounded by deep ocean -> scan closer 10..20 blocks for any solid island/shore
        if (best == null) {
            bouncedOffCoast = true;
            best = sampleDryLand(bsi, playerFeet, headingRad, 16, (Math.PI * 2.0) / 16.0, 10.0, 20.0, false, seekingFood);
        }

        // Barren island / enclosed peninsula escape:
        // 1) ONLY dive into open water when we genuinely ran out of unvisited dry land and began looping
        //    over visited cells (revisitHeat >= 4 or consecutiveRevisitChoices >= 3) — NEVER abandon
        //    unexplored dry coastline just because a bay bends away from macroHeadingRad!
        // 2) Once swimming across water, NEVER turn 180° back onto an already-visited shore we just left.
        boolean alreadyVisited = false;
        if (best != null) {
            long curMacro = macroCellKey(playerFeet.getX(), playerFeet.getZ());
            long bestMacro = macroCellKey(best.getX(), best.getZ());
            alreadyVisited = isRevisitedLandTarget(
                    visitedCells.contains(surfaceCellKey(best.getX(), best.getZ())),
                    visitedMacroCells.contains(bestMacro),
                    bestMacro == curMacro
            );
            if (alreadyVisited) {
                consecutiveRevisitChoices++;
                revisitHeat = Math.min(12, revisitHeat + computeRevisitHeatGain(bouncedOffCoast));
            } else {
                consecutiveRevisitChoices = 0;
                revisitHeat = Math.max(0, revisitHeat - 1);
            }
            if (consecutiveRevisitChoices >= 3
                    || revisitHeat >= 4
                    || (inWaterNow && alreadyVisited)) {
                double revDx = best.getX() - playerFeet.getX();
                double revDz = best.getZ() - playerFeet.getZ();
                if (revDx * revDx + revDz * revDz >= 4.0) {
                    macroHeadingRad = computeRevisitEscapeHeading(macroHeadingRad, Math.atan2(revDz, revDx));
                }
                best = null;
                consecutiveRevisitChoices = 0;
                revisitHeat = 0;
            }
        }

        if (best != null) {
            // Smoothly commit heading toward the chosen dry-land waypoint so we keep moving inland;
            // when bouncing off an ocean coast onto UNVISITED coastline within +/-105° of macroHeadingRad
            // (or landing from an ocean crossing), align macroHeadingRad — NEVER let a peninsula tip
            // flip macroHeadingRad 180° back across an already-traversed barren Desert!
            double dx = best.getX() - playerFeet.getX();
            double dz = best.getZ() - playerFeet.getZ();
            if (dx * dx + dz * dz >= 16.0) {
                headingRad = Math.atan2(dz, dx);
                if ((bouncedOffCoast && !alreadyVisited && shouldCommitCoastalMacroHeading(macroHeadingRad, headingRad))
                        || (crossingWater && !inWaterNow)) {
                    macroHeadingRad = headingRad;
                }
            }
            if (!inWaterNow) {
                oceanCrossingSteps = 0;
                crossingWater = false;
            }
            activeWaypoint = best;
            return best;
        }

        // Ocean / river crossing to escape a barren island or enclosed peninsula: march linearly along
        // macroHeadingRad up to ~450 blocks (16 steps) to cross oceans to a new continent; only nudge
        // +45° if still in endless open ocean (NEVER +90° twice, which draws a 300x300 box right back
        // onto the exact barren Desert shore we just left!).
        if (++oceanCrossingSteps >= 16) {
            macroHeadingRad = wrapRadians(macroHeadingRad + computeOceanPivotRad());
            oceanCrossingSteps = 0;
        }
        headingRad = macroHeadingRad;
        crossingWater = true;
        int tx = playerFeet.getX() + (int) Math.round(Math.cos(macroHeadingRad) * 28.0);
        int tz = playerFeet.getZ() + (int) Math.round(Math.sin(macroHeadingRad) * 28.0);
        int surfaceY = findSurfaceY(bsi, tx, tz, playerFeet.getY());
        int safeY = surfaceY != Integer.MIN_VALUE ? surfaceY : Math.min(playerFeet.getY(), 62);
        // If landing on open water (water at safeY - 1), target the swim surface level (safeY - 1) so
        // GoalNear centers directly on player feet Y while swimming!
        if (bsi != null && !bsi.get0(tx, safeY - 1, tz).getFluidState().isEmpty()) {
            safeY = safeY - 1;
        }
        activeWaypoint = new BlockPos(tx, safeY, tz);
        return activeWaypoint;
    }

    /**
     * Pure horizon scan radii: when standing on barren terrain (Desert sand, Badlands, Beach, Ice,
     * Mangrove mud, or Ocean), extend legitimate LOS horizon scanning to 84m and 108m (within loaded
     * chunks) like a human player scanning from a dune/coast so nearby forests 70-110 blocks away
     * are spotted immediately instead of walking 1,400 blocks down a barren Desert axis!
     */
    public static double[] horizonScanRadii(boolean onBarrenOrWater) {
        return onBarrenOrWater
                ? new double[]{24.0, 42.0, 60.0, 84.0, 108.0}
                : new double[]{24.0, 42.0, 60.0};
    }

    /**
     * Scans a 24-ray x 3-to-5-radius (24..108 blocks) 360° horizon ring for visibly exposed trees
     * (canopy leaves/trunks above dry ground with clear line of sight) or lush grass/podzol biomes
     * when standing on barren terrain (Desert sand, Badlands terracotta, Ice, Beach, or Ocean).
     * Returns an intermediate walkable step (<= 34 blocks) toward the best visible horizon landmark.
     */
    private BlockPos probeHorizonTreeOrGreenBiome(
            BlockStateInterface bsi,
            BlockPos playerFeet,
            boolean onBarrenOrWater,
            boolean seekingFood
    ) {
        Vec3 eye = new Vec3(playerFeet.getX() + 0.5, playerFeet.getY() + 1.62, playerFeet.getZ() + 0.5);
        int topY = Math.min(bsi.maxY - 2, playerFeet.getY() + 32);
        int botY = Math.max(bsi.minY + 2, playerFeet.getY() - 20);
        double[] radii = horizonScanRadii(onBarrenOrWater);
        BlockPos bestTarget = null;
        double bestScore = Double.NEGATIVE_INFINITY;

        for (int i = 0; i < 24; i++) {
            double angle = (Math.PI * 2.0 * i) / 24.0;
            double cos = Math.cos(angle);
            double sin = Math.sin(angle);
            for (double dist : radii) {
                int tx = playerFeet.getX() + (int) Math.round(cos * dist);
                int tz = playerFeet.getZ() + (int) Math.round(sin * dist);
                if (!bsi.worldContainsLoadedChunk(tx, tz)) {
                    continue;
                }
                if (visitedCells.contains(surfaceCellKey(tx, tz))) {
                    continue;
                }
                int treeY = Integer.MIN_VALUE;
                boolean mangroveColumn = false;
                int groundY = Integer.MIN_VALUE;
                Block groundBlock = null;
                for (int y = topY; y >= botY; y--) {
                    BlockState st = bsi.get0(tx, y, tz);
                    if (st.isAir()) {
                        continue;
                    }
                    Block b = st.getBlock();
                    if (b instanceof LeavesBlock || baritone.process.diamond.HumanResourceScanner.ALL_LOG_BLOCKS.contains(b)) {
                        if (b == Blocks.MANGROVE_LEAVES || b == Blocks.MANGROVE_LOG || b == Blocks.MANGROVE_ROOTS) {
                            mangroveColumn = true;
                        }
                        if (treeY == Integer.MIN_VALUE) {
                            treeY = y;
                        }
                        continue;
                    }
                    if (!st.getFluidState().isEmpty()) {
                        break; // Ocean/river column (no dry ground below)
                    }
                    if (isDryWalkableSurface(st)) {
                        if (treeY != Integer.MIN_VALUE) {
                            // Tree trunk or canopy column directly over solid dry ground (above1 may be the trunk itself!)
                            groundY = y + 1;
                            groundBlock = b;
                        } else {
                            BlockState above1 = bsi.get0(tx, y + 1, tz);
                            BlockState above2 = bsi.get0(tx, y + 2, tz);
                            if ((above1.isAir() || above1.canBeReplaced()) && above1.getFluidState().isEmpty()
                                    && (above2.isAir() || above2.canBeReplaced()) && above2.getFluidState().isEmpty()) {
                                groundY = y + 1;
                                groundBlock = b;
                            }
                        }
                        break;
                    }
                }
                if (groundY == Integer.MIN_VALUE) {
                    continue;
                }
                boolean hasVisibleTree = treeY != Integer.MIN_VALUE
                        && HumanVision.hasLineOfSight(bsi, eye, new Vec3(tx + 0.5, treeY + 0.5, tz + 0.5), new BlockPos(tx, treeY, tz));
                boolean hasGreenBiome = onBarrenOrWater && NATURAL_LAND_FLOORS.contains(groundBlock)
                        && HumanVision.hasLineOfSight(bsi, eye, new Vec3(tx + 0.5, groundY + 0.5, tz + 0.5), new BlockPos(tx, groundY - 1, tz));
                if (!isSuitableHorizonBeacon(seekingFood, hasVisibleTree, mangroveColumn, hasGreenBiome, onBarrenOrWater)) {
                    continue;
                }
                int mx = (playerFeet.getX() + tx) >> 1;
                int mz = (playerFeet.getZ() + tz) >> 1;
                int midY = findSurfaceY(bsi, mx, mz, playerFeet.getY());
                boolean waterMid = midY != Integer.MIN_VALUE
                        && !bsi.get0(mx, midY - 1, mz).getFluidState().isEmpty();
                if (!seekingFood && !hasVisibleTree && waterMid) {
                    continue; // Only cross water for a genuinely visible tree/forest, not distant grass!
                }
                double base = seekingFood ? 75.0 : (hasVisibleTree ? 90.0 : 56.0);
                double score = base - dist * 0.40 + Math.cos(angle - macroHeadingRad) * 6.0 - (waterMid ? 12.0 : 0.0);
                if (score > bestScore) {
                    bestScore = score;
                    if (dist <= 38.0) {
                        bestTarget = new BlockPos(tx, groundY, tz);
                    } else {
                        int sx = playerFeet.getX() + (int) Math.round(cos * 32.0);
                        int sz = playerFeet.getZ() + (int) Math.round(sin * 32.0);
                        int sy = findDryGroundSurfaceY(bsi, sx, sz, playerFeet.getY());
                        if (sy == Integer.MIN_VALUE) {
                            sy = findSurfaceY(bsi, sx, sz, playerFeet.getY());
                            if (sy != Integer.MIN_VALUE && !bsi.get0(sx, sy - 1, sz).getFluidState().isEmpty()) {
                                sy = sy - 1;
                            }
                        }
                        bestTarget = new BlockPos(sx, sy != Integer.MIN_VALUE ? sy : groundY, sz);
                    }
                }
            }
        }
        return bestTarget;
    }

    private BlockPos sampleDryLand(
            BlockStateInterface bsi,
            BlockPos playerFeet,
            double baseHeading,
            int count,
            double stepRad,
            double minDist,
            double maxDist,
            boolean centeredArc,
            boolean seekingFood
    ) {
        BlockPos best = null;
        if (bsi == null) {
            return null;
        }
        double bestScore = Double.NEGATIVE_INFINITY;
        double span = Math.max(1.0, maxDist - minDist);

        for (int i = 0; i < count; i++) {
            double angle = centeredArc
                    ? baseHeading + (i - (count / 2)) * stepRad
                    : baseHeading + i * stepRad;
            // Probe two radii along each ray when scanning full 360° so nearby shores aren't missed
            int probes = centeredArc ? 1 : 2;
            for (int p = 0; p < probes; p++) {
                double dist = probes == 1
                        ? (minDist + rng.nextDouble() * span)
                        : (p == 0 ? minDist + rng.nextDouble() * (span * 0.45) : minDist + span * 0.5 + rng.nextDouble() * (span * 0.5));
                int tx = playerFeet.getX() + (int) Math.round(Math.cos(angle) * dist);
                int tz = playerFeet.getZ() + (int) Math.round(Math.sin(angle) * dist);
                int surfaceY = findDryGroundSurfaceY(bsi, tx, tz, playerFeet.getY());
                if (surfaceY == Integer.MIN_VALUE) {
                    continue;
                }
                BlockState floor = bsi.get0(tx, surfaceY - 1, tz);
                if (!isDryWalkableSurface(floor)) {
                    continue;
                }

                // Penalize paths whose midpoint crosses water so we stay inland instead of swimming across bays
                int mx = (playerFeet.getX() + tx) >> 1;
                int mz = (playerFeet.getZ() + tz) >> 1;
                int midY = findSurfaceY(bsi, mx, mz, playerFeet.getY());
                boolean waterMidpoint = midY != Integer.MIN_VALUE
                        && !bsi.get0(mx, midY - 1, mz).getFluidState().isEmpty();

                // Penalize waypoints near coastal cliffs / water drops so roaming stays safely inland
                int hazardNeighbors = 0;
                int[][] ringOffsets = {{3, 0}, {-3, 0}, {0, 3}, {0, -3}};
                for (int[] off : ringOffsets) {
                    int ny = findSurfaceY(bsi, tx + off[0], tz + off[1], surfaceY);
                    if (ny == Integer.MIN_VALUE
                            || surfaceY - ny >= 4
                            || !bsi.get0(tx + off[0], ny - 1, tz + off[1]).getFluidState().isEmpty()) {
                        hazardNeighbors++;
                    }
                }

                double align = Math.cos(angle - baseHeading);
                boolean longRoam = visitedCells.size() >= 6;
                double macroPull = longRoam ? Math.cos(angle - macroHeadingRad) * 8.0 : 0.0;
                double landBonus = NATURAL_LAND_FLOORS.contains(floor.getBlock())
                        ? (seekingFood ? 16.0 : (longRoam ? 7.0 : 14.0))
                        : (seekingFood && isLivestockBarrenFloor(floor.getBlock())
                                ? -10.0
                                : (BEACH_OR_SHORE_FLOORS.contains(floor.getBlock()) ? (longRoam ? -1.5 : -4.0) : 4.0));
                // Prefer lush plains/valley elevation (Y=64..82) over climbing barren Y=130+ mountain peaks
                double elevationBonus = -Math.abs(surfaceY - 72.0) * 0.22
                        + (playerFeet.getY() > 90 && surfaceY < playerFeet.getY() ? 6.0 : 0.0);
                double waterPenalty = waterMidpoint ? -18.0 : 0.0;
                double cliffCoastPenalty = hazardNeighbors * -4.5;
                double revisitPenalty = visitedCells.contains(surfaceCellKey(tx, tz)) ? -40.0 : 0.0;
                if (revisitPenalty == 0.0 && visitedCells.contains(surfaceCellKey(mx, mz))
                        && surfaceCellKey(mx, mz) != surfaceCellKey(playerFeet.getX(), playerFeet.getZ())) {
                    revisitPenalty = -18.0;
                }
                long targetMacro = macroCellKey(tx, tz);
                if (revisitPenalty == 0.0
                        && targetMacro != macroCellKey(playerFeet.getX(), playerFeet.getZ())
                        && visitedMacroCells.contains(targetMacro)) {
                    revisitPenalty = -28.0;
                }
                double coastalBacktrackPenalty = computeCoastalBacktrackPenalty(centeredArc, align);
                double score = align * 10.0 + macroPull + landBonus + elevationBonus + waterPenalty + cliffCoastPenalty + revisitPenalty + coastalBacktrackPenalty;
                if (score > bestScore) {
                    bestScore = score;
                    best = new BlockPos(tx, surfaceY, tz);
                }
            }
        }
        return best;
    }

    private static boolean isDryWalkableSurface(BlockState floor) {
        if (floor == null || floor.isAir() || !floor.getFluidState().isEmpty()) {
            return false;
        }
        Block b = floor.getBlock();
        if (b == Blocks.WATER || b == Blocks.LAVA || b == Blocks.MAGMA_BLOCK
                || b == Blocks.ICE || b == Blocks.FROSTED_ICE || b == Blocks.POWDER_SNOW
                || b instanceof LeavesBlock) {
            return false;
        }
        return floor.isSolidRender();
    }

    /**
     * Pure coastal bounce guard: when Pass 2/3 scans 360° after hitting an ocean shore, strongly
     * penalize 180° backtracking ({@code align < -0.45 -> -28.0}, {@code align < -0.15 -> -10.0})
     * so we turn 90° left/right along unvisited coastline (or cross a narrow coastal inlet) instead
     * of rebounding 180° straight back across the exact barren Desert we just traversed!
     */
    public static double computeCoastalBacktrackPenalty(boolean centeredArc, double align) {
        if (centeredArc) {
            return 0.0;
        }
        if (align < -0.45) {
            return -28.0;
        }
        return align < -0.15 ? -10.0 : 0.0;
    }

    /**
     * Pure open-ocean course nudge: gentle +45° shift after 16 steps (~450m) instead of +90°
     * squares that circle right back onto the starting peninsula.
     */
    public static double computeOceanPivotRad() {
        return Math.PI * 0.25;
    }

    private static double wrapRadians(double rad) {
        double twoPi = Math.PI * 2.0;
        double r = rad % twoPi;
        return r < 0 ? r + twoPi : r;
    }

    public BlockPos advanceIfReached(BlockStateInterface bsi, BlockPos playerFeet) {
        return advanceIfReached(bsi, playerFeet, false);
    }

    public BlockPos advanceIfReached(BlockStateInterface bsi, BlockPos playerFeet, boolean seekingFood) {
        if (activeWaypoint == null
                || (Math.abs(playerFeet.getX() - activeWaypoint.getX()) <= 4
                && Math.abs(playerFeet.getZ() - activeWaypoint.getZ()) <= 4)) {
            return chooseNextWaypoint(bsi, playerFeet, seekingFood);
        }
        return activeWaypoint;
    }

    /**
     * Scans for a visible cave entrance near the surface (walkable air spot under a genuine
     * mineral/stone cave ceiling with line of sight from the player) so {@code AUTO} mode can
     * naturally descend into discovered caves without mistaking tree canopies or shallow dirt
     * overhangs for caves.
     */
    public static Optional<BlockPos> detectVisibleCaveEntrance(
            BlockStateInterface bsi,
            BlockPos playerFeet,
            int radius
    ) {
        if (bsi == null || playerFeet == null) {
            return Optional.empty();
        }
        Vec3 eye = new Vec3(playerFeet.getX() + 0.5, playerFeet.getY() + 1.62, playerFeet.getZ() + 0.5);
        int r = Math.max(6, Math.min(20, radius));
        BlockPos best = null;
        double bestDistSq = Double.POSITIVE_INFINITY;

        for (int dx = -r; dx <= r; dx += 2) {
            for (int dz = -r; dz <= r; dz += 2) {
                int distSqXZ = dx * dx + dz * dz;
                if (distSqXZ < 16 || distSqXZ > r * r) {
                    continue;
                }
                int x = playerFeet.getX() + dx;
                int z = playerFeet.getZ() + dz;
                for (int dy = -6; dy <= 2; dy++) {
                    int y = playerFeet.getY() + dy;
                    if (!bsi.get0(x, y, z).isAir() || !bsi.get0(x, y + 1, z).isAir()) {
                        continue;
                    }
                    BlockState floor = bsi.get0(x, y - 1, z);
                    if (!floor.isSolidRender() || floor.is(Blocks.LAVA) || floor.getBlock() instanceof LeavesBlock) {
                        continue;
                    }
                    // Must have a genuine rock/mineral cave ceiling overhead (never tree logs/leaves or shallow ledges)
                    int rockRoofCount = 0;
                    for (int ry = 2; ry <= 6; ry++) {
                        Block roofBlock = bsi.get0(x, y + ry, z).getBlock();
                        if (CAVE_ROOF_ROCKS.contains(roofBlock)) {
                            rockRoofCount++;
                        }
                    }
                    if (rockRoofCount < 2) {
                        continue;
                    }
                    // Also require rock ceiling extending horizontally (>=2 adjacent columns) so thin surface ledges don't trigger CAVE mode
                    int adjRockCols = 0;
                    int[][] horiz = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
                    for (int[] h : horiz) {
                        for (int ry = 2; ry <= 6; ry++) {
                            if (CAVE_ROOF_ROCKS.contains(bsi.get0(x + h[0], y + ry, z + h[1]).getBlock())) {
                                adjRockCols++;
                                break;
                            }
                        }
                    }
                    if (adjRockCols < 2) {
                        continue;
                    }
                    double dSq = distSqXZ + dy * dy;
                    if (dSq < bestDistSq && HumanVision.hasLineOfSight(bsi, eye, new Vec3(x + 0.5, y + 1.0, z + 0.5), new BlockPos(x, y, z))) {
                        bestDistSq = dSq;
                        best = new BlockPos(x, y, z);
                    }
                }
            }
        }
        return Optional.ofNullable(best);
    }

    /**
     * Finds dry ground surface Y below tree canopies (skipping leaves/logs so waypoints land on
     * the forest floor instead of tree tops).
     */
    private static int findDryGroundSurfaceY(BlockStateInterface bsi, int x, int z, int refY) {
        if (bsi == null) {
            return refY;
        }
        int top = Math.min(bsi.maxY - 2, refY + 24);
        int bottom = Math.max(bsi.minY + 2, refY - 24);
        for (int y = top; y >= bottom; y--) {
            BlockState below = bsi.get0(x, y - 1, z);
            if (!isDryWalkableSurface(below)) {
                continue;
            }
            BlockState at = bsi.get0(x, y, z);
            BlockState above = bsi.get0(x, y + 1, z);
            if ((at.isAir() || at.canBeReplaced()) && at.getFluidState().isEmpty()
                    && (above.isAir() || above.canBeReplaced()) && above.getFluidState().isEmpty()) {
                return y;
            }
        }
        return Integer.MIN_VALUE;
    }

    private static int findSurfaceY(BlockStateInterface bsi, int x, int z, int refY) {
        if (bsi == null) {
            return refY;
        }
        int top = Math.min(bsi.maxY - 2, refY + 24);
        int bottom = Math.max(bsi.minY + 2, refY - 24);
        for (int y = top; y >= bottom; y--) {
            BlockState below = bsi.get0(x, y - 1, z);
            if (!below.isAir() && !(below.getBlock() instanceof LeavesBlock)
                    && bsi.get0(x, y, z).isAir() && bsi.get0(x, y + 1, z).isAir()) {
                return y;
            }
        }
        return Integer.MIN_VALUE;
    }
}
