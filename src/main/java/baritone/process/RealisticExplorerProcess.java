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
import baritone.api.pathing.goals.Goal;
import baritone.api.pathing.goals.GoalComposite;
import baritone.api.pathing.goals.GoalNear;
import baritone.api.pathing.goals.GoalTwoBlocks;
import baritone.api.process.ICraftProcess;
import baritone.api.process.IRealisticExplorerProcess;
import baritone.api.process.PathingCommand;
import baritone.api.process.PathingCommandType;
import baritone.api.utils.BetterBlockPos;
import baritone.api.utils.Rotation;
import baritone.api.utils.RotationUtils;
import baritone.api.utils.input.Input;
import baritone.pathing.movement.MovementHelper;
import baritone.process.craft.ToolTier;
import baritone.process.diamond.HumanResourceScanner;
import baritone.process.diamond.SurvivalInventorySnapshot;
import baritone.process.explorer.BranchMinePlanner;
import baritone.process.explorer.CaveFrontierTracker;
import baritone.process.explorer.NaturalTerrainCalculationContext;
import baritone.process.explorer.SurfaceRoamStrategy;
import baritone.process.explorer.VisibleVeinMiner;
import baritone.utils.BaritoneProcessHelper;
import baritone.utils.BlockStateInterface;
import baritone.utils.PathingCommandContext;
import net.minecraft.core.BlockPos;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;

import java.util.*;

/**
 * Human-like exploration process ({@code #rexplore}, priority {@code DEFAULT_PRIORITY = -1.0},
 * {@code isTemporary = false}) composing {@link NaturalTerrainCalculationContext},
 * {@link CaveFrontierTracker}, {@link BranchMinePlanner}, {@link SurfaceRoamStrategy}, and
 * {@link VisibleVeinMiner}.
 */
public final class RealisticExplorerProcess extends BaritoneProcessHelper implements IRealisticExplorerProcess {

    private Mode mode;
    private Mode activeSubMode;
    private final CaveFrontierTracker caveTracker = new CaveFrontierTracker();
    private final SurfaceRoamStrategy surfaceStrategy = new SurfaceRoamStrategy();
    private final VisibleVeinMiner veinMiner = new VisibleVeinMiner();
    private BranchMinePlanner branchPlanner;

    private BlockPos activeTarget;
    private BlockPos lastPlayerPos;
    private int ticksOnTarget;
    private int scanTickCounter;
    private String statusText = "Realistic Explorer";

    public RealisticExplorerProcess(Baritone baritone) {
        super(baritone);
    }

    @Override
    public void explore(Mode requestedMode) {
        this.mode = requestedMode == null ? Mode.AUTO : requestedMode;
        this.activeSubMode = this.mode;
        this.caveTracker.clear();
        this.surfaceStrategy.reset();
        this.veinMiner.clear();
        this.branchPlanner = null;
        this.activeTarget = null;
        this.lastPlayerPos = null;
        this.ticksOnTarget = 0;
        this.scanTickCounter = 0;
        this.statusText = "Realistic Explorer (" + this.mode.name().toLowerCase(Locale.US) + ")";
    }

    @Override
    public Mode getMode() {
        return mode;
    }

    @Override
    public void cancel() {
        onLostControl();
    }

    @Override
    public boolean isActive() {
        return mode != null;
    }

    @Override
    public PathingCommand onTick(boolean calcFailed, boolean isSafeToCancel) {
        if (mode == null || ctx.player() == null || ctx.world() == null) {
            return new PathingCommand(null, PathingCommandType.DEFER);
        }

        if (Baritone.settings().autoCraftTools.value
                && baritone.getCraftProcess() != null
                && baritone.getCraftProcess().pollToolReplacement(ICraftProcess.ToolKind.PICKAXE)) {
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        BetterBlockPos feet = ctx.playerFeet();
        BlockStateInterface bsi = baritone.bsi != null ? baritone.bsi : new BlockStateInterface(ctx);
        double hx = lastPlayerPos != null ? feet.x - lastPlayerPos.getX() : 0.0;
        double hz = lastPlayerPos != null ? feet.z - lastPlayerPos.getZ() : 0.0;
        lastPlayerPos = feet;

        scanTickCounter++;
        // 1. Line-of-sight visible ore vein mining (zero x-ray, filtered to carried pickaxe harvest tier!)
        if (Baritone.settings().rexploreMineVisibleOres.value) {
            if (calcFailed && veinMiner.hasActiveVein()) {
                veinMiner.blacklistActiveVein();
            }
            ToolTier pickTier = SurvivalInventorySnapshot.from(
                    ctx.player().getInventory().getNonEquipmentItems(),
                    ctx.player().getOffhandItem(),
                    Collections.emptyMap()
            ).bestPickaxeTier;
            Set<Block> harvestableOres = pickTier != null
                    ? HumanResourceScanner.allowedOresForTier(pickTier, true, true)
                    : Collections.emptySet();
            boolean shouldScanOres = !harvestableOres.isEmpty() && (veinMiner.hasActiveVein() || (scanTickCounter % 3) == 0);
            List<BlockPos> vein = Collections.emptyList();
            if (shouldScanOres) {
                boolean hasNightVision = ctx.player().hasEffect(MobEffects.NIGHT_VISION);
                vein = veinMiner.updateSpottedVein(
                        bsi,
                        feet,
                        ctx.playerRotations(),
                        ctx.world().getGameTime(),
                        10,
                        Baritone.settings().humanVisionFovDeg.value,
                        Baritone.settings().humanVisionMinLight.value,
                        hasNightVision,
                        Baritone.settings().humanReactionDelayTicks.value,
                        pos -> Math.max(
                                ctx.world().getBrightness(LightLayer.BLOCK, pos),
                                ctx.world().getBrightness(LightLayer.SKY, pos)
                        ),
                        harvestableOres,
                        Collections.emptyMap(),
                        true
                );
            }
            if (!vein.isEmpty()) {
                // If any spotted ore block is directly reachable right now, mine it cleanly in place
                // without unnecessarily excavating adjacent wall/floor stone.
                if (isSafeToCancel) {
                    double reach = ctx.playerController().getBlockReachDistance();
                    BlockPos nearestReachable = null;
                    Rotation nearestRot = null;
                    double bestDist = Double.POSITIVE_INFINITY;
                    for (BlockPos orePos : vein) {
                        double d = feet.distSqr(orePos);
                        if (d > (reach + 1.0) * (reach + 1.0) || d >= bestDist) {
                            continue;
                        }
                        Optional<Rotation> rot = RotationUtils.reachable(ctx, orePos, reach);
                        if (rot.isPresent()) {
                            bestDist = d;
                            nearestReachable = orePos;
                            nearestRot = rot.get();
                        }
                    }
                    if (nearestReachable != null) {
                        baritone.getInputOverrideHandler().clearAllKeys();
                        baritone.getLookBehavior().updateTarget(nearestRot, true);
                        MovementHelper.switchToBestToolFor(ctx, ctx.world().getBlockState(nearestReachable));
                        boolean aimReady = !Baritone.settings().slewRateAiming.value
                                || baritone.getLookBehavior().isAimSettled(Baritone.settings().humanAimSettleToleranceDeg.value);
                        if (aimReady && ctx.isLookingAt(nearestReachable)) {
                            baritone.getInputOverrideHandler().setInputForceState(Input.CLICK_LEFT, true);
                        }
                        statusText = "Realistic Explorer (mining spotted vein: " + vein.size() + " blocks)";
                        return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
                    }
                }
                Goal[] oreGoals = vein.stream().map(GoalTwoBlocks::new).toArray(Goal[]::new);
                Goal goal = oreGoals.length == 1 ? oreGoals[0] : new GoalComposite(oreGoals);
                statusText = "Realistic Explorer (mining spotted vein: " + vein.size() + " blocks)";
                final Set<Block> allowedOres = harvestableOres;
                return new PathingCommandContext(
                        goal,
                        PathingCommandType.REVALIDATE_GOAL_AND_PATH,
                        () -> new NaturalTerrainCalculationContext(baritone, false, allowedOres)
                );
            }
        }

        // 2. Choose active strategy based on mode
        Mode effective = resolveEffectiveMode(bsi, feet);
        activeSubMode = effective;

        if (effective == Mode.BRANCH) {
            return tickBranch(feet, calcFailed);
        } else if (effective == Mode.CAVE) {
            return tickCave(bsi, feet, hx, hz, calcFailed);
        } else {
            return tickSurface(bsi, feet, calcFailed);
        }
    }

    private Mode resolveEffectiveMode(BlockStateInterface bsi, BetterBlockPos feet) {
        if (mode != Mode.AUTO) {
            return mode;
        }
        boolean canSeeSky = ctx.world().canSeeSky(feet);
        if (canSeeSky) {
            if (activeSubMode == Mode.CAVE && activeTarget != null
                    && !ctx.world().canSeeSky(activeTarget)
                    && !caveTracker.isVisited(activeTarget.getX(), activeTarget.getY(), activeTarget.getZ())
                    && !caveTracker.isBlacklisted(activeTarget.getX(), activeTarget.getY(), activeTarget.getZ())) {
                return Mode.CAVE;
            }
            if (activeSubMode == Mode.CAVE) {
                activeTarget = null;
            }
            // On the surface: roam naturally unless a genuine shaded cave entrance is spotted nearby
            if ((scanTickCounter % 10) == 0) {
                Optional<BlockPos> caveMouth = SurfaceRoamStrategy.detectVisibleCaveEntrance(bsi, feet, 16);
                if (caveMouth.isPresent()
                        && !ctx.world().canSeeSky(caveMouth.get())
                        && ctx.world().getBrightness(LightLayer.SKY, caveMouth.get()) <= 10
                        && !caveTracker.isVisited(caveMouth.get().getX(), caveMouth.get().getY(), caveMouth.get().getZ())
                        && !caveTracker.isBlacklisted(caveMouth.get().getX(), caveMouth.get().getY(), caveMouth.get().getZ())) {
                    activeTarget = caveMouth.get();
                    ticksOnTarget = 0;
                    return Mode.CAVE;
                }
            }
            return Mode.SURFACE;
        }
        // Underground: prefer natural cave exploration, falling back to branch mining if no frontiers remain
        if (activeSubMode == Mode.BRANCH) {
            return Mode.BRANCH;
        }
        return Mode.CAVE;
    }

    private PathingCommand tickCave(BlockStateInterface bsi, BetterBlockPos feet, double hx, double hz, boolean calcFailed) {
        ticksOnTarget++;
        if (calcFailed && activeTarget != null) {
            caveTracker.blacklist(activeTarget);
            activeTarget = null;
            ticksOnTarget = 0;
        }
        if (activeTarget != null && (feet.distSqr(activeTarget) <= 9 || ticksOnTarget > 240)) {
            caveTracker.markVisited(activeTarget);
            activeTarget = null;
            ticksOnTarget = 0;
        }
        if (activeTarget == null) {
            Optional<BlockPos> next = caveTracker.findNextFrontier(bsi, feet, hx, hz, 20);
            if (next.isPresent()) {
                activeTarget = next.get();
                ticksOnTarget = 0;
            } else if (mode == Mode.AUTO) {
                // No more visible cave frontiers underground -> transition smoothly into branch mining
                activeSubMode = Mode.BRANCH;
                return tickBranch(feet, calcFailed);
            } else {
                // Pure CAVE mode with no local frontier: roam outward to find adjacent chambers
                activeTarget = surfaceStrategy.chooseNextWaypoint(bsi, feet);
                ticksOnTarget = 0;
            }
        }
        statusText = "Realistic Explorer (caving -> " + activeTarget.toShortString() + ")";
        return new PathingCommandContext(
                new GoalNear(activeTarget, 2),
                PathingCommandType.REVALIDATE_GOAL_AND_PATH,
                () -> new NaturalTerrainCalculationContext(baritone, false, Collections.emptySet())
        );
    }

    private PathingCommand tickBranch(BetterBlockPos feet, boolean calcFailed) {
        if (branchPlanner == null) {
            int targetY = Math.max(ctx.world().getMinY() + 5, Math.min(feet.y, -59));
            if (feet.y > -20 && mode == Mode.BRANCH) {
                targetY = Math.max(ctx.world().getMinY() + 5, Baritone.settings().legitMineYLevel.value);
            }
            branchPlanner = new BranchMinePlanner(
                    feet,
                    targetY,
                    Baritone.settings().rexploreBranchSpacing.value,
                    16
            );
        }
        if (calcFailed) {
            branchPlanner.advanceWaypoint();
        }
        BlockPos wp = branchPlanner.advanceIfReached(feet);
        statusText = "Realistic Explorer (branch mining -> " + wp.toShortString() + ")";
        return new PathingCommandContext(
                new GoalNear(wp, 1),
                PathingCommandType.REVALIDATE_GOAL_AND_PATH,
                () -> new NaturalTerrainCalculationContext(baritone, true, VisibleVeinMiner.VALUABLE_ORES)
        );
    }

    private PathingCommand tickSurface(BlockStateInterface bsi, BetterBlockPos feet, boolean calcFailed) {
        if (calcFailed) {
            surfaceStrategy.chooseNextWaypoint(bsi, feet);
        }
        BlockPos wp = surfaceStrategy.advanceIfReached(bsi, feet);
        statusText = "Realistic Explorer (roaming -> " + wp.toShortString() + ")";
        return new PathingCommandContext(
                new GoalNear(wp, 3),
                PathingCommandType.REVALIDATE_GOAL_AND_PATH,
                () -> new NaturalTerrainCalculationContext(baritone, false, Collections.emptySet())
        );
    }

    @Override
    public void onLostControl() {
        mode = null;
        activeSubMode = null;
        branchPlanner = null;
        activeTarget = null;
        lastPlayerPos = null;
        ticksOnTarget = 0;
        caveTracker.clear();
        surfaceStrategy.reset();
        veinMiner.clear();
        statusText = "Realistic Explorer";
    }

    @Override
    public String displayName0() {
        return statusText;
    }
}
