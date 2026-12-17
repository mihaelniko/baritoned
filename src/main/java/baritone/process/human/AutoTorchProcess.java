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

package baritone.process.human;

import baritone.Baritone;
import baritone.api.event.events.TickEvent;
import baritone.api.event.events.WorldEvent;
import baritone.api.event.listener.AbstractGameEventListener;
import baritone.api.process.PathingCommand;
import baritone.api.process.PathingCommandType;
import baritone.api.utils.BetterBlockPos;
import baritone.api.utils.Rotation;
import baritone.api.utils.RotationUtils;
import baritone.api.utils.input.Input;
import baritone.behavior.LookBehavior;
import baritone.utils.BaritoneProcessHelper;
import baritone.utils.BlockStateInterface;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.AnvilBlock;
import net.minecraft.world.level.block.BaseTorchBlock;
import net.minecraft.world.level.block.ButtonBlock;
import net.minecraft.world.level.block.CartographyTableBlock;
import net.minecraft.world.level.block.CraftingTableBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.GrindstoneBlock;
import net.minecraft.world.level.block.LeverBlock;
import net.minecraft.world.level.block.LoomBlock;
import net.minecraft.world.level.block.NoteBlock;
import net.minecraft.world.level.block.SmithingTableBlock;
import net.minecraft.world.level.block.StonecutterBlock;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Temporary {@code #human} survival reflex process (priority {@code -0.3}, {@code isTemporary = true})
 * that pauses briefly to place torches ({@code TORCH}, {@code SOUL_TORCH}, or MC {@code 26.3}
 * {@code COPPER_TORCH}) on dark underground floors or side walls while spacing them naturally.
 */
public final class AutoTorchProcess extends BaritoneProcessHelper implements AbstractGameEventListener {

    public static final double PRIORITY = -0.3;

    private static final Set<Item> LIGHT_TORCHES = Set.of(
            Items.TORCH,
            Items.SOUL_TORCH,
            Items.COPPER_TORCH
    );

    public static final class TorchPlacement {
        public final BlockPos placeAt;
        public final BlockPos supportBlock;
        public final Direction againstFace;

        public TorchPlacement(BlockPos placeAt, BlockPos supportBlock, Direction againstFace) {
            this.placeAt = placeAt;
            this.supportBlock = supportBlock;
            this.againstFace = againstFace;
        }
    }

    private BlockPos lastPlacedTorchPos;
    private boolean lastTorchConfirmed;
    private long retryCooldownUntil;
    private final java.util.Set<BlockPos> recentlyBrokenPositions = new java.util.HashSet<>();
    private BlockPos brokenFilterAnchor;
    private TorchPlacement activePlacement;
    private BlockPos pendingTorchPos;
    private int previousHotbarSlot = -1;
    private int ticksAttempting;
    private int swapCooldown;

    public AutoTorchProcess(Baritone baritone) {
        super(baritone);
        if (baritone != null) {
            baritone.getGameEventHandler().registerEventListener(this);
        }
    }

    public static boolean isLightTorch(ItemStack stack) {
        return stack != null && !stack.isEmpty() && LIGHT_TORCHES.contains(stack.getItem());
    }

    /**
     * Pure light & spacing check for placing an automatic torch.
     */
    public static boolean shouldPlaceTorch(
            int blockLight,
            int skyLight,
            int lightThreshold,
            BlockPos feet,
            BlockPos lastTorchPos,
            int minSpacing
    ) {
        if (blockLight > lightThreshold || skyLight >= 10) {
            return false;
        }
        // Pitch-black tiles (<= 1, e.g. behind solid stone around a U-turn/switchback or with SOUL_TORCH)
        // MUST bypass Euclidean minSpacing so dark corridors never become blind or mob-spawnable!
        if (blockLight <= 1) {
            return true;
        }
        if (lastTorchPos != null && minSpacing > 0) {
            double minSq = (double) minSpacing * minSpacing;
            if (feet.distSqr(lastTorchPos) < minSq) {
                return false;
            }
        }
        return true;
    }

    private static boolean isValidTorchSupport(BlockState state) {
        if (state == null || state.isAir() || !state.isSolidRender() || state.hasBlockEntity()) {
            return false;
        }
        var b = state.getBlock();
        return !(b instanceof CraftingTableBlock
                || b instanceof DoorBlock
                || b instanceof TrapDoorBlock
                || b instanceof FenceGateBlock
                || b instanceof AnvilBlock
                || b instanceof StonecutterBlock
                || b instanceof GrindstoneBlock
                || b instanceof LoomBlock
                || b instanceof CartographyTableBlock
                || b instanceof SmithingTableBlock
                || b instanceof NoteBlock
                || b instanceof LeverBlock
                || b instanceof ButtonBlock);
    }

    /**
     * Pure placement finder: prefers a solid non-interactive floor block at/next to {@code feet},
     * then falls back to a sturdy horizontal wall face at head/eye height.
     */
    public static Optional<TorchPlacement> findPlacementSpot(BlockStateInterface bsi, BlockPos feet) {
        if (bsi == null || feet == null) {
            return Optional.empty();
        }
        // 1. Floor candidates: player feet first, then immediate horizontal neighbors
        BlockPos[] floorCandidates = new BlockPos[]{
                feet,
                feet.north(), feet.south(), feet.east(), feet.west()
        };
        for (BlockPos placeAt : floorCandidates) {
            BlockState atState = bsi.get0(placeAt);
            BlockPos below = placeAt.below();
            BlockState belowState = bsi.get0(below);
            if (atState.isAir() && isValidTorchSupport(belowState)) {
                return Optional.of(new TorchPlacement(placeAt, below, Direction.UP));
            }
        }
        // 2. Side-wall candidates at eye level (feet.above())
        BlockPos head = feet.above();
        if (bsi.get0(head).isAir()) {
            for (Direction dir : Direction.Plane.HORIZONTAL) {
                BlockPos wall = head.relative(dir);
                BlockState wallState = bsi.get0(wall);
                if (isValidTorchSupport(wallState)) {
                    return Optional.of(new TorchPlacement(head, wall, dir.getOpposite()));
                }
            }
        }
        return Optional.empty();
    }

    /**
     * Natural-camera ordered candidates used during live placement: prefers behind-player floor
     * and side walls ONE block behind the player's eyes (100% out of forward/ascend/descend
     * mining raycasts so a movement can NEVER insta-break a newly placed torch!), then safe
     * side/feet floor tiles, then eye-level side walls, leaving forward tiles as absolute last resort.
     */
    public static List<TorchPlacement> findNaturalPlacementCandidates(
            BlockStateInterface bsi,
            BlockPos feet,
            Direction facing
    ) {
        if (bsi == null || feet == null) {
            return Collections.emptyList();
        }
        Direction fwd = (facing != null && facing.getAxis().isHorizontal()) ? facing : Direction.NORTH;
        Direction right = fwd.getClockWise();
        Direction left = fwd.getCounterClockWise();
        Direction back = fwd.getOpposite();

        List<TorchPlacement> out = new ArrayList<>(10);
        BlockPos head = feet.above();
        boolean headAir = bsi.get0(head).isAir();
        BlockPos backFeet = feet.relative(back);
        BlockPos backHead = head.relative(back);

        // 1. Floor directly behind player (already traversed — zero intersection with any forward/up/down mining!)
        if (bsi.get0(backFeet).isAir() && isValidTorchSupport(bsi.get0(backFeet.below()))) {
            out.add(new TorchPlacement(backFeet, backFeet.below(), Direction.UP));
        }
        // 2. Side walls one block behind player's eyes (completely behind mining raycasts!)
        if (bsi.get0(backHead).isAir()) {
            for (Direction side : new Direction[]{right, left}) {
                BlockPos wall = backHead.relative(side);
                if (isValidTorchSupport(bsi.get0(wall))) {
                    out.add(new TorchPlacement(backHead, wall, side.getOpposite()));
                }
            }
        }
        // 3. Safe floor perpendicular to travel direction or directly under feet (hitbox stays below eye level)
        BlockPos[] safeFloor = new BlockPos[]{
                feet.relative(right), feet.relative(left), feet
        };
        for (BlockPos placeAt : safeFloor) {
            if (bsi.get0(placeAt).isAir() && isValidTorchSupport(bsi.get0(placeAt.below()))) {
                out.add(new TorchPlacement(placeAt, placeAt.below(), Direction.UP));
            }
        }
        // 4. Eye-level perpendicular side walls at head (only if behind/floor spots are unavailable)
        if (headAir) {
            for (Direction side : new Direction[]{right, left}) {
                BlockPos wall = head.relative(side);
                if (isValidTorchSupport(bsi.get0(wall))) {
                    out.add(new TorchPlacement(head, wall, side.getOpposite()));
                }
            }
        }
        // 5. Eye-level back wall (behind player)
        if (headAir && isValidTorchSupport(bsi.get0(head.relative(back)))) {
            out.add(new TorchPlacement(head, head.relative(back), fwd));
        }
        // 6. Forward floor / forward wall ONLY as last resort (e.g. 1-wide bridge with no side walls/floor)
        BlockPos fwdFloor = feet.relative(fwd);
        if (bsi.get0(fwdFloor).isAir() && isValidTorchSupport(bsi.get0(fwdFloor.below()))) {
            out.add(new TorchPlacement(fwdFloor, fwdFloor.below(), Direction.UP));
        }
        if (headAir && isValidTorchSupport(bsi.get0(head.relative(fwd)))) {
            out.add(new TorchPlacement(head, head.relative(fwd), back));
        }
        return out;
    }

    /**
     * Pure helper filtering out recently broken/popped torch positions so {@link AutoTorchProcess}
     * never enters a place-break-replace loop with {@code Movement.prepared()}.
     */
    public static List<TorchPlacement> filterBlockedPositions(
            List<TorchPlacement> candidates,
            java.util.Set<BlockPos> blockedPositions
    ) {
        if (candidates == null || candidates.isEmpty() || blockedPositions == null || blockedPositions.isEmpty()) {
            return candidates == null ? Collections.emptyList() : candidates;
        }
        List<TorchPlacement> filtered = new ArrayList<>(candidates.size());
        for (TorchPlacement cand : candidates) {
            if (!blockedPositions.contains(cand.placeAt)) {
                filtered.add(cand);
            }
        }
        return filtered;
    }

    public static int findTorchSlot(List<ItemStack> inventory) {
        if (inventory == null) {
            return -1;
        }
        int limit = Math.min(36, inventory.size());
        for (int i = 0; i < limit; i++) {
            if (isLightTorch(inventory.get(i))) {
                return i;
            }
        }
        return -1;
    }

    @Override
    public double priority() {
        return PRIORITY;
    }

    @Override
    public boolean isTemporary() {
        return true;
    }

    @Override
    public boolean isActive() {
        if (!Baritone.settings().humanMode.value || !Baritone.settings().humanAutoTorch.value) {
            resetAttempt(false);
            return false;
        }
        if (ctx.player() == null || ctx.world() == null || !ctx.player().onGround()
                || ctx.player().onClimbable()
                || ctx.player().isInLava() || ctx.player().isOnFire() || ctx.player().isUnderWater()
                || ctx.player().isInPowderSnow) {
            resetAttempt(true);
            return false;
        }
        if (!(ctx.player().containerMenu instanceof InventoryMenu)) {
            return false;
        }
        if (pendingTorchPos != null) {
            BlockState pendingState = ctx.world().getBlockState(pendingTorchPos);
            if (pendingState.getBlock() instanceof BaseTorchBlock) {
                lastPlacedTorchPos = pendingTorchPos;
                lastTorchConfirmed = true;
                resetAttempt(true);
                return false;
            }
        }
        long now = ctx.world().getGameTime();
        if (now < retryCooldownUntil) {
            resetAttempt(true);
            return false;
        }
        BetterBlockPos feet = ctx.playerFeet();
        if (brokenFilterAnchor != null && feet.distSqr(brokenFilterAnchor) > 16) {
            recentlyBrokenPositions.clear();
            brokenFilterAnchor = null;
        }
        int feetLight = ctx.world().getBrightness(LightLayer.BLOCK, feet);
        int eyeLight = ctx.world().getBrightness(LightLayer.BLOCK, feet.above());
        int blockLight = Math.min(feetLight, eyeLight);
        int skyLight = ctx.world().getBrightness(LightLayer.SKY, feet);
        if (lastPlacedTorchPos != null && lastTorchConfirmed && blockLight == 0
                && !(ctx.world().getBlockState(lastPlacedTorchPos).getBlock() instanceof BaseTorchBlock)) {
            // A previously confirmed torch was broken/popped (e.g. by Movement.prepared() raycast or gravel):
            // blacklist that exact tile and enforce a 4s cooldown so active block-breaking finishes cleanly
            // instead of entering an infinite place-break-replace loop!
            recentlyBrokenPositions.add(lastPlacedTorchPos.immutable());
            brokenFilterAnchor = feet.immutable();
            lastPlacedTorchPos = null;
            lastTorchConfirmed = false;
            retryCooldownUntil = now + 80L;
            resetAttempt(true);
            return false;
        }
        if (!shouldPlaceTorch(
                blockLight,
                skyLight,
                Baritone.settings().humanTorchLightThreshold.value,
                feet,
                lastPlacedTorchPos,
                Baritone.settings().humanTorchMinSpacing.value)) {
            resetAttempt(true);
            return false;
        }
        if (findTorchSlot(ctx.player().getInventory().getNonEquipmentItems()) < 0) {
            return false;
        }
        BlockStateInterface bsi = baritone.bsi != null ? baritone.bsi : new BlockStateInterface(ctx);
        Direction facing = Direction.fromYRot(ctx.player().getYRot());
        return !filterBlockedPositions(findNaturalPlacementCandidates(bsi, feet, facing), recentlyBrokenPositions).isEmpty();
    }

    @Override
    public PathingCommand onTick(boolean calcFailed, boolean isSafeToCancel) {
        if (!isSafeToCancel) {
            return new PathingCommand(null, PathingCommandType.DEFER);
        }
        if (pendingTorchPos != null && ctx.world().getBlockState(pendingTorchPos).getBlock() instanceof BaseTorchBlock) {
            lastPlacedTorchPos = pendingTorchPos;
            lastTorchConfirmed = true;
            resetAttempt(true);
            return new PathingCommand(null, PathingCommandType.DEFER);
        }
        if (++ticksAttempting > 30) {
            // Avoid stalling if server denies placement
            lastPlacedTorchPos = ctx.playerFeet();
            lastTorchConfirmed = false;
            retryCooldownUntil = ctx.world().getGameTime() + 60L;
            resetAttempt(true);
            return new PathingCommand(null, PathingCommandType.DEFER);
        }
        int slot = findTorchSlot(ctx.player().getInventory().getNonEquipmentItems());
        if (slot < 0) {
            resetAttempt(true);
            return new PathingCommand(null, PathingCommandType.DEFER);
        }
        if (slot >= 9) {
            if (swapCooldown > 0) {
                swapCooldown--;
            } else {
                baritone.getInventoryBehavior().attemptToPutOnHotbar(slot, s -> false);
                swapCooldown = 4;
            }
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        BlockStateInterface bsi = baritone.bsi != null ? baritone.bsi : new BlockStateInterface(ctx);
        double reach = ctx.playerController().getBlockReachDistance();
        TorchPlacement p = null;
        Rotation targetRot = null;

        // Keep our locked activePlacement across ticks so slewing the camera toward a side wall
        // does NOT shift Direction.fromYRot(yaw) into a 360-degree chasing loop!
        if (activePlacement != null
                && !recentlyBrokenPositions.contains(activePlacement.placeAt)
                && bsi.get0(activePlacement.placeAt).isAir()
                && isValidTorchSupport(bsi.get0(activePlacement.supportBlock))) {
            Vec3 faceCenter = Vec3.atCenterOf(activePlacement.supportBlock)
                    .add(activePlacement.againstFace.getStepX() * 0.5,
                            activePlacement.againstFace.getStepY() * 0.5,
                            activePlacement.againstFace.getStepZ() * 0.5);
            Optional<Rotation> rot = RotationUtils.reachableOffset(ctx, activePlacement.supportBlock, faceCenter, reach, false);
            if (rot.isPresent()) {
                p = activePlacement;
                targetRot = rot.get();
            } else {
                activePlacement = null;
            }
        } else {
            activePlacement = null;
        }

        if (p == null) {
            Direction facing = Direction.fromYRot(ctx.player().getYRot());
            List<TorchPlacement> candidates = filterBlockedPositions(
                    findNaturalPlacementCandidates(bsi, ctx.playerFeet(), facing),
                    recentlyBrokenPositions
            );
            for (TorchPlacement cand : candidates) {
                Vec3 faceCenter = Vec3.atCenterOf(cand.supportBlock)
                        .add(cand.againstFace.getStepX() * 0.5, cand.againstFace.getStepY() * 0.5, cand.againstFace.getStepZ() * 0.5);
                Optional<Rotation> rot = RotationUtils.reachableOffset(ctx, cand.supportBlock, faceCenter, reach, false);
                if (rot.isPresent()) {
                    p = cand;
                    activePlacement = cand;
                    targetRot = rot.get();
                    break;
                }
            }
        }
        if (p == null || targetRot == null) {
            lastPlacedTorchPos = ctx.playerFeet();
            lastTorchConfirmed = false;
            retryCooldownUntil = ctx.world().getGameTime() + 60L;
            resetAttempt(true);
            return new PathingCommand(null, PathingCommandType.DEFER);
        }

        baritone.getInputOverrideHandler().clearAllKeys();
        if (previousHotbarSlot < 0) {
            previousHotbarSlot = ctx.player().getInventory().getSelectedSlot();
        }
        ctx.player().getInventory().setSelectedSlot(slot);
        baritone.getLookBehavior().updateTarget(targetRot, true);
        boolean aimReady = !Baritone.settings().slewRateAiming.value
                || baritone.getLookBehavior().isAimSettled(Baritone.settings().humanAimSettleToleranceDeg.value);
        boolean exactFaceHit = ctx.objectMouseOver() instanceof BlockHitResult bhr
                && bhr.getBlockPos().equals(p.supportBlock)
                && bhr.getDirection() == p.againstFace;
        if (aimReady && exactFaceHit) {
            baritone.getInputOverrideHandler().setInputForceState(Input.CLICK_RIGHT, true);
            pendingTorchPos = p.placeAt.immutable();
        }
        return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
    }

    private void resetAttempt(boolean restoreSlot) {
        if (restoreSlot && previousHotbarSlot >= 0 && previousHotbarSlot < 9 && ctx != null && ctx.player() != null) {
            ctx.player().getInventory().setSelectedSlot(previousHotbarSlot);
        }
        previousHotbarSlot = -1;
        activePlacement = null;
        pendingTorchPos = null;
        ticksAttempting = 0;
        swapCooldown = 0;
    }

    @Override
    public void onTick(TickEvent event) {
        if (event.getType() != TickEvent.Type.IN) {
            return;
        }
        if (activePlacement == null && previousHotbarSlot < 0 && ticksAttempting == 0) {
            return;
        }
        if (baritone != null) {
            var inControl = baritone.getPathingControlManager().mostRecentInControl().orElse(null);
            if (inControl != null && inControl != this) {
                // Never overwrite CombatProcess / SafetyRetreatProcess hotbar selection on preemption!
                boolean higherEmergency = inControl == baritone.getCombatProcess()
                        || inControl == baritone.getSafetyRetreatProcess();
                resetAttempt(!higherEmergency);
            }
        }
    }

    @Override
    public void onWorldEvent(WorldEvent event) {
        lastPlacedTorchPos = null;
        lastTorchConfirmed = false;
        retryCooldownUntil = 0L;
        recentlyBrokenPositions.clear();
        brokenFilterAnchor = null;
        resetAttempt(false);
    }

    @Override
    public void onLostControl() {
        resetAttempt(true);
    }

    @Override
    public String displayName0() {
        return "Human: Auto Torch";
    }
}
