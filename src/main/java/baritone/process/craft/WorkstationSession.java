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

package baritone.process.craft;

import baritone.Baritone;
import baritone.api.pathing.goals.Goal;
import baritone.api.pathing.goals.GoalBlock;
import baritone.api.pathing.goals.GoalComposite;
import baritone.api.pathing.goals.GoalGetToBlock;
import baritone.api.pathing.goals.GoalNear;
import baritone.api.process.PathingCommand;
import baritone.api.process.PathingCommandType;
import baritone.api.utils.*;
import baritone.api.utils.input.Input;
import baritone.cache.FasterWorldScanner;
import baritone.pathing.movement.MovementHelper;
import baritone.process.supply.SupplyPlanner;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.BaseFireBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.*;
import java.util.function.Consumer;

/**
 * Encapsulates locating, placing, opening (with throttled click cooldown and content-sync wait),
 * safely closing, and reclaiming world workstations ({@link WorkstationKind}).
 */
public final class WorkstationSession {

    public static final int OPEN_CLICK_COOLDOWN_TICKS = 10;
    public static final int OPEN_TIMEOUT_TICKS = 60;
    public static final int OPEN_APPROACH_TIMEOUT_TICKS = 180;
    public static final int MENU_SYNC_SETTLE_TICKS = 4;
    public static final int PLACE_TIMEOUT_TICKS = 80;
    public static final int RECLAIM_BREAK_TIMEOUT_TICKS = 160;
    public static final int RECLAIM_COLLECT_TIMEOUT_TICKS = 60;
    private static final double AIM_SETTLE_TOLERANCE_DEG = 6.0;

    public record PlacedWorkstation(BlockPos pos, WorkstationKind kind, Item item) {
    }

    public enum Status {
        IN_PROGRESS,
        READY,
        FAILED,
        DONE
    }

    public record StepResult(Status status, PathingCommand command, BlockPos pos) {
        public static StepResult inProgress(PathingCommand cmd) {
            return new StepResult(Status.IN_PROGRESS, cmd, null);
        }

        public static StepResult ready(BlockPos pos) {
            return new StepResult(Status.READY, new PathingCommand(null, PathingCommandType.REQUEST_PAUSE), pos);
        }

        public static StepResult failed() {
            return new StepResult(Status.FAILED, new PathingCommand(null, PathingCommandType.REQUEST_PAUSE), null);
        }

        public static StepResult done() {
            return new StepResult(Status.DONE, new PathingCommand(null, PathingCommandType.REQUEST_PAUSE), null);
        }
    }

    private final EnumMap<WorkstationKind, BlockOptionalMetaLookup> lookups = new EnumMap<>(WorkstationKind.class);
    private final List<PlacedWorkstation> placedWorkstations = new ArrayList<>();
    private final Set<BlockPos> blacklistedPositions = new HashSet<>();
    private final Set<BlockPos> failedPlacementSpots = new HashSet<>();

    // Transient open handshake state
    private BlockPos openingPos;
    private int ticksOpening;
    private int ticksApproachingOpen;
    private int openClickCooldown;
    private int ticksSinceMenuOpened;

    private record PlacementTarget(BlockPos placePos, BlockPos supportPos, Direction face, Vec3 hitVec) {
    }

    // Transient placement state
    private BlockPos placingPos;
    private PlacementTarget placingTarget;
    private WorkstationKind placingKind;
    private int ticksPlacing;
    private int placeClickCooldown;

    // Transient reclamation state
    private PlacedWorkstation reclaimingCurrent;
    private boolean reclaimingCollecting;
    private int ticksReclaiming;
    private int ticksReclaimingApproach;
    private int reclaimingItemCountBefore;

    public List<PlacedWorkstation> placedWorkstations() {
        return Collections.unmodifiableList(placedWorkstations);
    }

    public boolean hasPlacedWorkstations() {
        return !placedWorkstations.isEmpty();
    }

    /**
     * Abandons tracked cheap surface workstations farther than {@code maxDist} blocks away when
     * combat dragged a critically injured, unarmored player across a dark midnight surface so we
     * never march 35 blocks back through mobs at 4 HP just to reclaim an 8-cobble furnace!
     */
    public void abandonFarWorkstations(BlockPos feet, double maxDist) {
        if (feet == null || placedWorkstations.isEmpty()) {
            return;
        }
        double maxSq = maxDist * maxDist;
        placedWorkstations.removeIf(ws -> ws.pos().distSqr(feet) > maxSq);
        if (reclaimingCurrent != null && reclaimingCurrent.pos().distSqr(feet) > maxSq) {
            reclaimingCurrent = null;
            reclaimingCollecting = false;
            ticksReclaiming = 0;
            ticksReclaimingApproach = 0;
        }
    }

    public boolean hasPlacedWorkstationNear(WorkstationKind kind, BlockPos feet, double maxDist) {
        return countPlacedWorkstationsNear(kind, feet, maxDist, null) > 0;
    }

    public boolean hasPlacedWorkstationNear(WorkstationKind kind, BlockPos feet, double maxDist, net.minecraft.world.level.Level world) {
        return countPlacedWorkstationsNear(kind, feet, maxDist, world) > 0;
    }

    public int countPlacedWorkstationsNear(WorkstationKind kind, BlockPos feet, double maxDist) {
        return countPlacedWorkstationsNear(kind, feet, maxDist, null);
    }

    public int countPlacedWorkstationsNear(
            WorkstationKind kind,
            BlockPos feet,
            double maxDist,
            net.minecraft.world.level.Level world
    ) {
        if (kind == null || feet == null || placedWorkstations.isEmpty()) {
            return 0;
        }
        if (world != null) {
            // Prune any placed workstation whose loaded block was destroyed (e.g. by a Creeper blast!)
            placedWorkstations.removeIf(ws -> world.isLoaded(ws.pos()) && !world.getBlockState(ws.pos()).is(ws.kind().block()));
        }
        int count = 0;
        double maxSq = maxDist * maxDist;
        for (PlacedWorkstation ws : placedWorkstations) {
            if (ws.kind() == kind && ws.pos().distSqr(feet) <= maxSq) {
                count++;
            }
        }
        return count;
    }

    public void recordPlacedWorkstation(BlockPos pos, WorkstationKind kind) {
        if (pos == null || kind == null) {
            return;
        }
        BlockPos immutable = pos.immutable();
        for (PlacedWorkstation existing : placedWorkstations) {
            if (existing.pos().equals(immutable)) {
                return;
            }
        }
        placedWorkstations.add(new PlacedWorkstation(immutable, kind, kind.item()));
    }

    public void blacklist(BlockPos pos) {
        if (pos != null) {
            blacklistedPositions.add(pos.immutable());
        }
    }

    public boolean isBlacklisted(BlockPos pos) {
        return pos != null && blacklistedPositions.contains(pos);
    }

    public void clearBlacklist() {
        blacklistedPositions.clear();
    }

    /**
     * Resets transient per-interaction timers (e.g. when preempted by a higher-priority process)
     * while preserving tracked {@link #placedWorkstations} and blacklisted positions.
     */
    public void resetTransientState() {
        this.openingPos = null;
        this.ticksOpening = 0;
        this.ticksApproachingOpen = 0;
        this.openClickCooldown = 0;
        this.ticksSinceMenuOpened = 0;
        this.placingPos = null;
        this.placingTarget = null;
        this.placingKind = null;
        this.ticksPlacing = 0;
        this.placeClickCooldown = 0;
        this.failedPlacementSpots.clear();
        this.reclaimingCurrent = null;
        this.reclaimingCollecting = false;
        this.ticksReclaiming = 0;
    }

    /**
     * Full reset used on world disconnect or explicit abandonment.
     */
    public void resetAll() {
        resetTransientState();
        placedWorkstations.clear();
        blacklistedPositions.clear();
    }

    // -------------------------------------------------------------------------
    // Workstation discovery via indexed FasterWorldScanner
    // -------------------------------------------------------------------------

    /**
     * Maximum vertical search distance for workstation discovery, bounded so underground crafting
     * or smelting at deep Y levels never targets surface workstations 100+ blocks vertically away
     * (since {@link FasterWorldScanner} scans full-height chunks across all Y levels).
     */
    public static int defaultMaxVerticalSearchDist(int clampedHorizRadius) {
        return Math.min(12, Math.max(6, clampedHorizRadius / 3));
    }

    /**
     * Returns true if {@code wsPos} lies within both the horizontal search radius and the vertical
     * reach envelope from {@code feet}.
     */
    public static boolean isWorkstationWithinReachEnvelope(
            BlockPos feet,
            BlockPos wsPos,
            int maxHorizRadius,
            int maxVertDist
    ) {
        if (feet == null || wsPos == null) {
            return false;
        }
        int clampedHoriz = Math.max(0, maxHorizRadius);
        int clampedVert = Math.max(0, maxVertDist);
        long dx = (long) wsPos.getX() - feet.getX();
        long dz = (long) wsPos.getZ() - feet.getZ();
        int dy = Math.abs(wsPos.getY() - feet.getY());
        return dx * dx + dz * dz <= (long) clampedHoriz * clampedHoriz && dy <= clampedVert;
    }

    /**
     * When the player carries a portable workstation and placement is allowed, prefer placing it
     * locally in 1 second rather than trekking through caves or tunnels to an existing workstation
     * more than 12 blocks away (or more than 4 blocks vertically).
     */
    public static boolean shouldPreferPlacingPortableWorkstation(
            boolean allowPlace,
            boolean hasItemInInventory,
            BlockPos feet,
            BlockPos nearestExisting
    ) {
        if (!allowPlace || !hasItemInInventory) {
            return false;
        }
        if (nearestExisting == null || feet == null) {
            return true;
        }
        int dy = Math.abs(nearestExisting.getY() - feet.getY());
        return dy > 4 || nearestExisting.distSqr(feet) > 12.0 * 12.0;
    }

    public List<BlockPos> findNearbyWorkstations(IPlayerContext ctx, WorkstationKind kind, int searchRadius) {
        if (ctx == null || ctx.world() == null || ctx.player() == null || kind == null) {
            return Collections.emptyList();
        }
        int clampedRadius = Math.max(4, searchRadius);
        int maxVertDist = defaultMaxVerticalSearchDist(clampedRadius);
        int radiusChunks = Math.max(1, (clampedRadius + 15) >> 4);
        BlockOptionalMetaLookup lookup = lookupFor(kind);
        List<BlockPos> scanned = FasterWorldScanner.INSTANCE.scanChunkRadius(ctx, lookup, 64, 10, radiusChunks);

        BetterBlockPos feet = ctx.playerFeet();
        Level world = ctx.world();
        List<BlockPos> valid = new ArrayList<>();

        // Include any placed workstations of this kind even before chunk index refresh
        for (PlacedWorkstation placed : placedWorkstations) {
            if (placed.kind() == kind && !blacklistedPositions.contains(placed.pos())
                    && world.getBlockState(placed.pos()).is(kind.block())
                    && isWorkstationWithinReachEnvelope(feet, placed.pos(), clampedRadius, maxVertDist)) {
                valid.add(placed.pos());
            }
        }

        if (scanned != null) {
            for (BlockPos pos : scanned) {
                if (blacklistedPositions.contains(pos) || valid.contains(pos)) {
                    continue;
                }
                if (!isWorkstationWithinReachEnvelope(feet, pos, clampedRadius, maxVertDist)) {
                    continue;
                }
                if (world.getBlockState(pos).is(kind.block())) {
                    valid.add(pos.immutable());
                }
            }
        }

        valid.sort(Comparator.comparingDouble(p -> p.distSqr(feet)));
        return valid;
    }

    public EnumSet<WorkstationKind> scanNearbyWorkstationKinds(IPlayerContext ctx, int searchRadius) {
        EnumSet<WorkstationKind> found = EnumSet.noneOf(WorkstationKind.class);
        for (WorkstationKind kind : WorkstationKind.values()) {
            if (!findNearbyWorkstations(ctx, kind, searchRadius).isEmpty()) {
                found.add(kind);
            }
        }
        return found;
    }

    // -------------------------------------------------------------------------
    // Portable workstation placement
    // -------------------------------------------------------------------------

    public Optional<BlockPos> findPlacementSpot(IPlayerContext ctx, double reach) {
        return findPlacementTarget(ctx, reach).map(PlacementTarget::placePos);
    }

    private Optional<PlacementTarget> findPlacementTarget(IPlayerContext ctx, double reach) {
        if (ctx == null || ctx.world() == null || ctx.player() == null) {
            return Optional.empty();
        }
        BetterBlockPos feet = ctx.playerFeet();
        BlockPos head = feet.above();
        Level world = ctx.world();
        double eyeY = ctx.playerHead().y;

        List<BlockPos> candidates = new ArrayList<>();
        int[] dyOrder = {0, 1, -1};
        for (int dy : dyOrder) {
            for (int dx = -3; dx <= 3; dx++) {
                for (int dz = -3; dz <= 3; dz++) {
                    int manhattan = Math.abs(dx) + Math.abs(dy) + Math.abs(dz);
                    if (manhattan < 1 || manhattan > 3) {
                        continue;
                    }
                    BlockPos cand = feet.offset(dx, dy, dz);
                    if (cand.equals(feet) || cand.equals(head)) {
                        continue;
                    }
                    candidates.add(cand);
                }
            }
        }
        candidates.sort(Comparator.comparingInt(p -> Math.abs(p.getX() - feet.x) + Math.abs(p.getZ() - feet.z)
                + Math.abs(p.getY() - feet.y) * 2));

        // Pass 1: prefer clean top-face placement on a non-interactive walkable floor block whose top face is below eye level
        for (BlockPos cand : candidates) {
            if (!isCandidateAirSafe(ctx, world, cand)) {
                continue;
            }
            BlockPos below = cand.below();
            BlockState belowState = world.getBlockState(below);
            if (!MovementHelper.canWalkOn(ctx, below) || !isNonInteractiveSupport(belowState) || below.getY() + 1.0 > eyeY - 0.12) {
                continue;
            }
            Vec3 topFace = new Vec3(below.getX() + 0.5, below.getY() + 1.0, below.getZ() + 0.5);
            if (RotationUtils.reachableOffset(ctx, below, topFace, reach, false).isPresent()) {
                return Optional.of(new PlacementTarget(cand.immutable(), below.immutable(), Direction.UP, topFace));
            }
        }

        // Pass 2: fallback for narrow 1x2 staircases/corridors — place against any solid non-interactive cardinal wall face
        // (allows stacking Furnace #2 cleanly on top of Furnace #1 against the stone/deepslate tunnel wall!)
        Direction[] wallDirs = {Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST};
        for (BlockPos cand : candidates) {
            if (!isCandidateAirSafe(ctx, world, cand)) {
                continue;
            }
            if (world.getBlockState(cand.below()).getFluidState().is(FluidTags.LAVA)) {
                continue;
            }
            for (Direction dir : wallDirs) {
                BlockPos support = cand.relative(dir);
                BlockState supState = world.getBlockState(support);
                if (!supState.isSolidRender() || !isNonInteractiveSupport(supState)) {
                    continue;
                }
                Direction placeFace = dir.getOpposite();
                Vec3 faceVec = new Vec3(
                        support.getX() + 0.5 + placeFace.getStepX() * 0.5,
                        support.getY() + 0.5,
                        support.getZ() + 0.5 + placeFace.getStepZ() * 0.5
                );
                if (RotationUtils.reachableOffset(ctx, support, faceVec, reach, false).isPresent()) {
                    return Optional.of(new PlacementTarget(cand.immutable(), support.immutable(), placeFace, faceVec));
                }
            }
        }
        return Optional.empty();
    }

    /**
     * Rejects interactive blocks (furnaces, crafting tables, doors, chests, etc.) as right-click
     * placement supports because right-clicking them without sneaking opens their GUI instead of
     * placing the held workstation.
     */
    public static boolean isNonInteractiveSupport(BlockState state) {
        if (state == null || state.isAir() || state.canBeReplaced() || state.hasBlockEntity()) {
            return false;
        }
        var b = state.getBlock();
        return !(b instanceof net.minecraft.world.level.block.CraftingTableBlock
                || b instanceof net.minecraft.world.level.block.DoorBlock
                || b instanceof net.minecraft.world.level.block.TrapDoorBlock
                || b instanceof net.minecraft.world.level.block.FenceGateBlock
                || b instanceof net.minecraft.world.level.block.AnvilBlock
                || b instanceof net.minecraft.world.level.block.StonecutterBlock
                || b instanceof net.minecraft.world.level.block.GrindstoneBlock
                || b instanceof net.minecraft.world.level.block.LoomBlock
                || b instanceof net.minecraft.world.level.block.CartographyTableBlock
                || b instanceof net.minecraft.world.level.block.SmithingTableBlock
                || b instanceof net.minecraft.world.level.block.NoteBlock
                || b instanceof net.minecraft.world.level.block.LeverBlock
                || b instanceof net.minecraft.world.level.block.ButtonBlock);
    }

    private boolean isCandidateAirSafe(IPlayerContext ctx, Level world, BlockPos cand) {
        if (failedPlacementSpots.contains(cand)) {
            return false;
        }
        if (ctx.player().getBoundingBox().inflate(0.08).intersects(new net.minecraft.world.phys.AABB(cand))) {
            return false;
        }
        BlockState at = world.getBlockState(cand);
        return at.canBeReplaced() && at.getFluidState().isEmpty() && !(at.getBlock() instanceof BaseFireBlock);
    }

    public StepResult tickPlaceWorkstation(
            Baritone baritone,
            IPlayerContext ctx,
            WorkstationKind kind,
            boolean isSafeToCancel
    ) {
        if (ctx == null || ctx.player() == null || ctx.world() == null || kind == null) {
            return StepResult.failed();
        }
        if (!(ctx.player().containerMenu instanceof InventoryMenu)) {
            safeCloseMenu(ctx, ctx.playerController());
            return StepResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
        }

        if (placingKind != kind || placingPos == null || placingTarget == null) {
            Optional<PlacementTarget> target = findPlacementTarget(ctx, ctx.playerController().getBlockReachDistance());
            if (target.isEmpty()) {
                return StepResult.failed();
            }
            placingKind = kind;
            placingTarget = target.get();
            placingPos = placingTarget.placePos();
            ticksPlacing = 0;
            placeClickCooldown = 0;
        }

        if (ctx.world().getBlockState(placingPos).is(kind.block())) {
            BlockPos placed = placingPos;
            recordPlacedWorkstation(placed, kind);
            placingPos = null;
            placingTarget = null;
            placingKind = null;
            ticksPlacing = 0;
            baritone.getInputOverrideHandler().clearAllKeys();
            return StepResult.ready(placed);
        }

        if (!isSafeToCancel) {
            return StepResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
        }

        int slot = findItemSlot(ctx.player().getInventory().getNonEquipmentItems(), kind.item());
        if (slot < 0) {
            // Item may have JUST been consumed by our right-click onto an adjacent tile or while the
            // server block-update packet is still in flight — scan 3x3x3 around placingPos/feet first
            // and wait out placeClickCooldown before ever abandoning a newly placed workstation!
            BlockPos nearbyPlaced = findPlacedBlockNear(ctx.world(), placingPos, kind.block(), 2);
            if (nearbyPlaced == null) {
                nearbyPlaced = findPlacedBlockNear(ctx.world(), ctx.playerFeet(), kind.block(), 3);
            }
            if (nearbyPlaced != null) {
                recordPlacedWorkstation(nearbyPlaced, kind);
                placingPos = null;
                placingTarget = null;
                placingKind = null;
                ticksPlacing = 0;
                baritone.getInputOverrideHandler().clearAllKeys();
                return StepResult.ready(nearbyPlaced);
            }
            if (placeClickCooldown > 0) {
                placeClickCooldown--;
                return StepResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
            }
            placingPos = null;
            placingTarget = null;
            placingKind = null;
            return StepResult.failed();
        }
        if (slot >= 9) {
            // Pull workstation to hotbar with bounded timeout so a hotbar-swap failure can never hang forever
            ticksPlacing++;
            if (ticksPlacing > PLACE_TIMEOUT_TICKS) {
                placingPos = null;
                placingTarget = null;
                placingKind = null;
                baritone.getInputOverrideHandler().clearAllKeys();
                return StepResult.failed();
            }
            baritone.getInventoryBehavior().attemptToPutOnHotbar(slot, s -> false);
            return StepResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
        }
        ctx.player().getInventory().setSelectedSlot(slot);

        ticksPlacing++;
        if (placeClickCooldown > 0) {
            placeClickCooldown--;
        }
        if (ticksPlacing > 18 && failedPlacementSpots.size() < 6) {
            failedPlacementSpots.add(placingPos.immutable());
            Optional<PlacementTarget> alt = findPlacementTarget(ctx, ctx.playerController().getBlockReachDistance());
            if (alt.isPresent()) {
                placingTarget = alt.get();
                placingPos = placingTarget.placePos();
                ticksPlacing = 0;
                placeClickCooldown = 0;
                baritone.getInputOverrideHandler().clearAllKeys();
                return StepResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
            }
        }
        if (ticksPlacing > PLACE_TIMEOUT_TICKS) {
            failedPlacementSpots.add(placingPos.immutable());
            placingPos = null;
            placingTarget = null;
            placingKind = null;
            baritone.getInputOverrideHandler().clearAllKeys();
            return StepResult.failed();
        }

        BlockPos support = placingTarget.supportPos();
        Vec3 hitVec = placingTarget.hitVec();
        Optional<Rotation> rot = RotationUtils.reachableOffset(
                ctx, support, hitVec, ctx.playerController().getBlockReachDistance(), false);
        if (rot.isEmpty()) {
            return StepResult.inProgress(new PathingCommand(new GoalGetToBlock(placingPos), PathingCommandType.SET_GOAL_AND_PATH));
        }

        boolean needsSneak = isInteractiveSupport(ctx.world().getBlockState(support));
        if (needsSneak) {
            baritone.getInputOverrideHandler().setInputForceState(Input.SNEAK, true);
        }
        baritone.getLookBehavior().updateTarget(rot.get(), true);
        boolean aimReady = !Baritone.settings().slewRateAiming.value
                || baritone.getLookBehavior().isAimSettled(Math.min(AIM_SETTLE_TOLERANCE_DEG, 4.5));
        boolean exactFaceHit = ctx.objectMouseOver() instanceof BlockHitResult bhr
                && bhr.getBlockPos().equals(support)
                && bhr.getBlockPos().relative(bhr.getDirection()).equals(placingPos);
        if (aimReady && exactFaceHit && (!needsSneak || ctx.player().isCrouching()) && placeClickCooldown == 0) {
            baritone.getInputOverrideHandler().setInputForceState(Input.CLICK_RIGHT, true);
            placeClickCooldown = 6;
        }
        return StepResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
    }

    private static boolean isInteractiveSupport(BlockState state) {
        if (state == null || state.isAir()) {
            return false;
        }
        if (state.hasBlockEntity()) {
            return true;
        }
        net.minecraft.world.level.block.Block b = state.getBlock();
        return b instanceof net.minecraft.world.level.block.CraftingTableBlock
                || b instanceof net.minecraft.world.level.block.DoorBlock
                || b instanceof net.minecraft.world.level.block.TrapDoorBlock
                || b instanceof net.minecraft.world.level.block.FenceGateBlock
                || b instanceof net.minecraft.world.level.block.AnvilBlock
                || b instanceof net.minecraft.world.level.block.StonecutterBlock
                || b instanceof net.minecraft.world.level.block.GrindstoneBlock
                || b instanceof net.minecraft.world.level.block.LoomBlock
                || b instanceof net.minecraft.world.level.block.CartographyTableBlock
                || b instanceof net.minecraft.world.level.block.SmithingTableBlock
                || b instanceof net.minecraft.world.level.block.NoteBlock
                || b instanceof net.minecraft.world.level.block.LeverBlock
                || b instanceof net.minecraft.world.level.block.ButtonBlock;
    }

    // -------------------------------------------------------------------------
    // Throttled open & content-sync handshake
    // -------------------------------------------------------------------------

    public StepResult tickEnsureOpen(
            Baritone baritone,
            IPlayerContext ctx,
            BlockPos pos,
            Class<? extends AbstractContainerMenu> expectedMenuClass,
            boolean isSafeToCancel
    ) {
        if (ctx == null || ctx.player() == null || ctx.world() == null || pos == null || expectedMenuClass == null) {
            return StepResult.failed();
        }
        AbstractContainerMenu menu = ctx.player().containerMenu;

        // Already open on expected menu -> verify content sync
        if (expectedMenuClass.isInstance(menu)) {
            baritone.getInputOverrideHandler().clearAllKeys();
            ticksSinceMenuOpened++;
            if (menu.getStateId() > 0 || ticksSinceMenuOpened >= MENU_SYNC_SETTLE_TICKS) {
                openingPos = null;
                ticksOpening = 0;
                ticksApproachingOpen = 0;
                openClickCooldown = 0;
                return StepResult.ready(pos);
            }
            return StepResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
        }

        // Wrong non-inventory menu is open -> close cleanly first
        if (!(menu instanceof InventoryMenu)) {
            safeCloseMenu(ctx, ctx.playerController());
            ticksSinceMenuOpened = 0;
            return StepResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
        }

        if (!pos.equals(openingPos)) {
            openingPos = pos.immutable();
            ticksOpening = 0;
            ticksApproachingOpen = 0;
            openClickCooldown = 0;
            ticksSinceMenuOpened = 0;
        }

        if (openClickCooldown > 0) {
            openClickCooldown--;
        }

        double reach = ctx.playerController().getBlockReachDistance();
        Optional<Rotation> rot = RotationUtils.reachable(ctx, pos, reach);
        if (rot.isEmpty()) {
            // Scale approach timeout with walk-back distance so combat/retreat dragging the player
            // 25-40 blocks away NEVER prematurely blacklists our loaded furnaces!
            double distSq = ctx.playerFeet().distSqr(pos);
            boolean closeButOccluded = distSq <= 9.0;
            int maxApproachTicks = Math.max(OPEN_APPROACH_TIMEOUT_TICKS, (int) (Math.sqrt(distSq) * 18.0) + 120);
            ticksApproachingOpen += closeButOccluded ? 2 : 1;
            if (ticksApproachingOpen > maxApproachTicks) {
                blacklist(pos);
                openingPos = null;
                ticksOpening = 0;
                ticksApproachingOpen = 0;
                baritone.getInputOverrideHandler().clearAllKeys();
                return StepResult.failed();
            }
            Goal goal = chooseOpenApproachGoal(ctx.playerFeet(), pos);
            return StepResult.inProgress(new PathingCommand(goal, PathingCommandType.REVALIDATE_GOAL_AND_PATH));
        }

        ticksApproachingOpen = 0;
        ticksOpening++;
        if (ticksOpening > OPEN_TIMEOUT_TICKS) {
            blacklist(pos);
            openingPos = null;
            ticksOpening = 0;
            ticksApproachingOpen = 0;
            baritone.getInputOverrideHandler().clearAllKeys();
            return StepResult.failed();
        }
        if (!isSafeToCancel) {
            return StepResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
        }

        baritone.getInputOverrideHandler().setInputForceState(Input.SNEAK, false);
        baritone.getLookBehavior().updateTarget(rot.get(), true);
        boolean aimReady = !Baritone.settings().slewRateAiming.value
                || baritone.getLookBehavior().isAimSettled(AIM_SETTLE_TOLERANCE_DEG);
        if (aimReady && !ctx.player().isCrouching() && ctx.isLookingAt(pos) && openClickCooldown == 0) {
            baritone.getInputOverrideHandler().setInputForceState(Input.CLICK_RIGHT, true);
            openClickCooldown = OPEN_CLICK_COOLDOWN_TICKS;
        }
        return StepResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
    }

    // -------------------------------------------------------------------------
    // Safe container close & cursor return
    // -------------------------------------------------------------------------

    /**
     * Safely returns any stack held on the cursor to an empty player-inventory slot and closes any
     * non-inventory container screen.
     */
    public static void safeCloseMenu(IPlayerContext ctx, IPlayerController controller) {
        if (ctx == null || ctx.player() == null) {
            return;
        }
        AbstractContainerMenu menu = ctx.player().containerMenu;
        if (menu == null) {
            return;
        }
        if (!menu.getCarried().isEmpty() && controller != null) {
            int emptySlot = findEmptyPlayerSlotInMenu(menu);
            if (emptySlot >= 0) {
                controller.windowClick(menu.containerId, emptySlot, 0, ContainerInput.PICKUP, ctx.player());
            }
        }
        if (menu instanceof InventoryMenu && controller != null) {
            // Return any items left inside the 2x2 inventory crafting grid (slots 1..4) so failed or
            // cancelled 2x2 crafts never strand planks/ingredients out of main inventory!
            for (int gridSlot = 1; gridSlot <= 4 && gridSlot < menu.slots.size(); gridSlot++) {
                if (!menu.getSlot(gridSlot).getItem().isEmpty()) {
                    controller.windowClick(menu.containerId, gridSlot, 0, ContainerInput.QUICK_MOVE, ctx.player());
                }
            }
        }
        if (!(menu instanceof InventoryMenu)) {
            ctx.player().closeContainer();
        }
    }

    public static int findEmptyPlayerSlotInMenu(AbstractContainerMenu menu) {
        if (menu == null) {
            return -1;
        }
        int start;
        int endExclusive;
        if (menu instanceof InventoryMenu) {
            start = 9;
            endExclusive = Math.min(45, menu.slots.size());
        } else {
            endExclusive = menu.slots.size();
            start = Math.max(0, endExclusive - 36);
        }
        for (int i = start; i < endExclusive; i++) {
            if (menu.getSlot(i).getItem().isEmpty()) {
                return i;
            }
        }
        return -1;
    }

    // -------------------------------------------------------------------------
    // Portable workstation reclamation guard & execution
    // -------------------------------------------------------------------------

    /**
     * Pure reclamation safety guard: refuses to break a placed furnace tracked as still holding
     * items or any workstation when player inventory has zero free slots.
     */
    public static boolean canReclaimWorkstation(
            PlacedWorkstation ws,
            Set<BlockPos> nonEmptyFurnaces,
            List<ItemStack> playerInventory
    ) {
        if (ws == null) {
            return false;
        }
        if (ws.kind().isFurnaceLike() && nonEmptyFurnaces != null && nonEmptyFurnaces.contains(ws.pos())) {
            return false;
        }
        if (playerInventory == null || SupplyPlanner.countFreeSlots(playerInventory) <= 0) {
            return false;
        }
        return true;
    }

    public StepResult tickReclaimPlaced(
            Baritone baritone,
            IPlayerContext ctx,
            Set<BlockPos> nonEmptyFurnaces,
            boolean isSafeToCancel,
            Consumer<String> warningSink
    ) {
        if (ctx == null || ctx.player() == null || ctx.world() == null) {
            return StepResult.done();
        }
        if (!(ctx.player().containerMenu instanceof InventoryMenu)) {
            safeCloseMenu(ctx, ctx.playerController());
            return StepResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
        }

        if (reclaimingCurrent == null) {
            List<ItemStack> inv = ctx.player().getInventory().getNonEquipmentItems();
            // Pick the last reclaimable workstation WITHOUT permanently deleting skipped loaded furnaces
            // or full-inventory workstations (so DISCARD_JUNK or FurnaceManager can still recover them!).
            for (int i = placedWorkstations.size() - 1; i >= 0; i--) {
                PlacedWorkstation next = placedWorkstations.get(i);
                if (!canReclaimWorkstation(next, nonEmptyFurnaces, inv)) {
                    if (warningSink != null) {
                        if (next.kind().isFurnaceLike() && nonEmptyFurnaces != null && nonEmptyFurnaces.contains(next.pos())) {
                            warningSink.accept("Deferring reclaim of furnace at " + next.pos().toShortString()
                                    + " because it still contains items.");
                        } else {
                            warningSink.accept("Deferring reclaim of " + next.kind().name().toLowerCase(Locale.ROOT)
                                    + " at " + next.pos().toShortString() + " because inventory is full.");
                        }
                    }
                    continue;
                }
                reclaimingCurrent = next;
                reclaimingCollecting = false;
                ticksReclaiming = 0;
                ticksReclaimingApproach = 0;
                reclaimingItemCountBefore = countItemInInventory(ctx, next.item());
                break;
            }
            if (reclaimingCurrent == null) {
                baritone.getInputOverrideHandler().clearAllKeys();
                return StepResult.done();
            }
        }

        BlockPos pos = reclaimingCurrent.pos();

        if (!reclaimingCollecting) {
            BlockState state = ctx.world().getBlockState(pos);
            if (!state.is(reclaimingCurrent.kind().block())) {
                reclaimingCollecting = true;
                ticksReclaiming = 0;
                ticksReclaimingApproach = 0;
                baritone.getInputOverrideHandler().clearAllKeys();
                return StepResult.inProgress(new PathingCommand(new GoalBlock(pos), PathingCommandType.SET_GOAL_AND_PATH));
            }
            if (!isSafeToCancel) {
                return StepResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
            }
            Optional<Rotation> rot = RotationUtils.reachable(ctx, pos, ctx.playerController().getBlockReachDistance());
            if (rot.isEmpty()) {
                double distSq = ctx.playerFeet().distSqr(pos);
                int maxWalkTicks = Math.max(240, (int) (Math.sqrt(distSq) * 18.0) + 120);
                if (++ticksReclaimingApproach > maxWalkTicks) {
                    placedWorkstations.remove(reclaimingCurrent);
                    reclaimingCurrent = null;
                    ticksReclaimingApproach = 0;
                    baritone.getInputOverrideHandler().clearAllKeys();
                    return StepResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
                }
                return StepResult.inProgress(new PathingCommand(new GoalGetToBlock(pos), PathingCommandType.REVALIDATE_GOAL_AND_PATH));
            }
            ticksReclaimingApproach = 0;
            ticksReclaiming++;
            if (ticksReclaiming > RECLAIM_BREAK_TIMEOUT_TICKS) {
                placedWorkstations.remove(reclaimingCurrent);
                reclaimingCurrent = null;
                baritone.getInputOverrideHandler().clearAllKeys();
                return StepResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
            }
            if (pullBestToolToHotbarIfNeeded(ctx, state)) {
                return StepResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
            }
            baritone.getLookBehavior().updateTarget(rot.get(), true);
            MovementHelper.switchToBestToolFor(ctx, state);
            if (ctx.isLookingAt(pos)) {
                baritone.getInputOverrideHandler().setInputForceState(Input.CLICK_LEFT, true);
            }
            return StepResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
        }
        ticksReclaiming++;

        // Collecting dropped workstation item entity (wait up to 10 ticks for server ItemEntity spawn/pickup sync)
        if (countItemInInventory(ctx, reclaimingCurrent.item()) > reclaimingItemCountBefore) {
            placedWorkstations.remove(reclaimingCurrent);
            reclaimingCurrent = null;
            reclaimingCollecting = false;
            return StepResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
        }
        if (ticksReclaiming > RECLAIM_COLLECT_TIMEOUT_TICKS) {
            placedWorkstations.remove(reclaimingCurrent);
            reclaimingCurrent = null;
            reclaimingCollecting = false;
            return StepResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
        }
        BlockPos dropPos = null;
        for (Entity e : ctx.entities()) {
            if (e instanceof ItemEntity ie
                    && ie.getItem().is(reclaimingCurrent.item())
                    && ie.blockPosition().distSqr(pos) <= 36) {
                dropPos = ie.blockPosition();
                break;
            }
        }
        if (dropPos == null) {
            if (ticksReclaiming < 10) {
                return StepResult.inProgress(new PathingCommand(new GoalBlock(pos), PathingCommandType.REVALIDATE_GOAL_AND_PATH));
            }
            placedWorkstations.remove(reclaimingCurrent);
            reclaimingCurrent = null;
            reclaimingCollecting = false;
            return StepResult.inProgress(new PathingCommand(null, PathingCommandType.REQUEST_PAUSE));
        }
        return StepResult.inProgress(new PathingCommand(new GoalBlock(dropPos), PathingCommandType.REVALIDATE_GOAL_AND_PATH));
    }

    private BlockOptionalMetaLookup lookupFor(WorkstationKind kind) {
        return lookups.computeIfAbsent(kind, k -> new BlockOptionalMetaLookup(k.block()));
    }

    /**
     * Chooses an approach goal toward an occluded workstation that is NOT already satisfied at the
     * player's current feet position (unlike {@code GoalNear(pos, 2)}, which immediately reports
     * "All done" when standing 1-2 blocks away behind a stair corner!).
     */
    public static Goal chooseOpenApproachGoal(BetterBlockPos feet, BlockPos pos) {
        if (feet != null && pos != null && feet.distSqr(pos) <= 4) {
            List<Goal> neighbors = new ArrayList<>(5);
            BlockPos[] candidates = new BlockPos[]{
                    pos.north(),
                    pos.south(),
                    pos.east(),
                    pos.west(),
                    pos.above()
            };
            for (BlockPos candidate : candidates) {
                if (!candidate.equals(feet)) {
                    neighbors.add(new GoalBlock(candidate));
                }
            }
            if (!neighbors.isEmpty()) {
                return new GoalComposite(neighbors.toArray(new Goal[0]));
            }
            return new GoalBlock(pos.above());
        }
        return new GoalNear(pos, 1);
    }

    public static boolean isToolBlockedByItemSaver(ItemStack stack, boolean itemSaver, int threshold) {
        if (!itemSaver || stack == null || stack.isEmpty() || stack.getMaxDamage() <= 1) {
            return false;
        }
        return (stack.getDamageValue() + threshold) >= stack.getMaxDamage();
    }

    private static BlockPos findPlacedBlockNear(Level world, BlockPos center, net.minecraft.world.level.block.Block block, int radius) {
        if (world == null || center == null || block == null) {
            return null;
        }
        BlockPos best = null;
        double bestDistSq = Double.POSITIVE_INFINITY;
        for (int dy = -radius; dy <= radius; dy++) {
            for (int dx = -radius; dx <= radius; dx++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    BlockPos p = center.offset(dx, dy, dz);
                    if (world.getBlockState(p).is(block)) {
                        double dSq = p.distSqr(center);
                        if (dSq < bestDistSq) {
                            bestDistSq = dSq;
                            best = p.immutable();
                        }
                    }
                }
            }
        }
        return best;
    }

    private static boolean pullBestToolToHotbarIfNeeded(IPlayerContext ctx, BlockState targetState) {
        if (ctx == null || ctx.player() == null || targetState == null) {
            return false;
        }
        if (!(ctx.player().containerMenu instanceof InventoryMenu invMenu) || !invMenu.getCarried().isEmpty()) {
            return false;
        }
        List<ItemStack> inv = ctx.player().getInventory().getNonEquipmentItems();
        int limit = Math.min(36, inv.size());
        boolean requiresCorrect = targetState.requiresCorrectToolForDrops();
        boolean itemSaver = Baritone.settings().itemSaver.value;
        int saverThreshold = Baritone.settings().itemSaverThreshold.value;
        int emptyHotbar = -1;
        boolean hotbarHasCorrect = false;
        float bestHotbarSpeed = 1.0f;
        for (int i = 0; i < Math.min(9, limit); i++) {
            ItemStack s = inv.get(i);
            if (s == null || s.isEmpty()) {
                if (emptyHotbar < 0) {
                    emptyHotbar = i;
                }
                continue;
            }
            if (isToolBlockedByItemSaver(s, itemSaver, saverThreshold)) {
                continue;
            }
            boolean correct = !requiresCorrect || s.isCorrectToolForDrops(targetState);
            float speed = s.getDestroySpeed(targetState);
            if (correct && (!hotbarHasCorrect || speed > bestHotbarSpeed)) {
                hotbarHasCorrect = true;
                bestHotbarSpeed = speed;
            }
        }
        int bestMainSlot = -1;
        float bestMainSpeed = bestHotbarSpeed;
        for (int i = 9; i < limit; i++) {
            ItemStack s = inv.get(i);
            if (s == null || s.isEmpty() || isToolBlockedByItemSaver(s, itemSaver, saverThreshold)) {
                continue;
            }
            boolean correct = !requiresCorrect || s.isCorrectToolForDrops(targetState);
            if (!correct) {
                continue;
            }
            float speed = s.getDestroySpeed(targetState);
            if ((requiresCorrect && !hotbarHasCorrect) || speed > bestMainSpeed + 0.5f) {
                bestMainSpeed = speed;
                bestMainSlot = i;
                hotbarHasCorrect = true;
            }
        }
        if (bestMainSlot >= 9) {
            int destHotbar = emptyHotbar;
            if (destHotbar < 0) {
                // Avoid overwriting primary weapon/pickaxe/food/torches on hotbar slot 0 when full
                destHotbar = 8;
                for (int h = 8; h >= 0; h--) {
                    ItemStack hs = inv.get(h);
                    if (hs == null || hs.isEmpty()) {
                        destHotbar = h;
                        break;
                    }
                    String p = net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(hs.getItem()).getPath();
                    if (!p.endsWith("_sword") && !p.endsWith("_pickaxe")
                            && !hs.is(net.minecraft.world.item.Items.TORCH)
                            && !hs.is(net.minecraft.world.item.Items.SHIELD)) {
                        destHotbar = h;
                        break;
                    }
                }
            }
            ctx.playerController().windowClick(invMenu.containerId, bestMainSlot, destHotbar, ContainerInput.SWAP, ctx.player());
            ctx.player().getInventory().setSelectedSlot(destHotbar);
            return true;
        }
        return false;
    }

    private static int countItemInInventory(IPlayerContext ctx, Item item) {
        if (ctx == null || ctx.player() == null || item == null) {
            return 0;
        }
        int total = 0;
        List<ItemStack> inv = ctx.player().getInventory().getNonEquipmentItems();
        int limit = Math.min(36, inv.size());
        for (int i = 0; i < limit; i++) {
            ItemStack s = inv.get(i);
            if (s != null && !s.isEmpty() && s.is(item)) {
                total += s.getCount();
            }
        }
        return total;
    }

    private static int findItemSlot(List<ItemStack> inv, Item item) {
        if (inv == null || item == null) {
            return -1;
        }
        int limit = Math.min(36, inv.size());
        for (int i = 0; i < limit; i++) {
            ItemStack s = inv.get(i);
            if (s != null && !s.isEmpty() && s.is(item)) {
                return i;
            }
        }
        return -1;
    }
}
