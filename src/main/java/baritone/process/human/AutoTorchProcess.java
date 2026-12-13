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
import net.minecraft.world.level.block.BaseTorchBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Temporary {@code #human} survival reflex process (priority {@code -0.3}, {@code isTemporary = true})
 * that pauses briefly to place torches ({@code TORCH}, {@code SOUL_TORCH}, or MC {@code 26.3}
 * {@code COPPER_TORCH}) on dark underground floors or side walls while spacing them naturally.
 */
public final class AutoTorchProcess extends BaritoneProcessHelper {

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
    private BlockPos pendingTorchPos;
    private int previousHotbarSlot = -1;
    private int ticksAttempting;

    public AutoTorchProcess(Baritone baritone) {
        super(baritone);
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
        if (lastTorchPos != null && minSpacing > 0) {
            double minSq = (double) minSpacing * minSpacing;
            if (feet.distSqr(lastTorchPos) < minSq) {
                return false;
            }
        }
        return true;
    }

    /**
     * Pure placement finder: prefers a solid floor block at/next to {@code feet}, then falls back
     * to a sturdy horizontal wall face at head/eye height.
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
            if (atState.isAir() && !belowState.isAir() && belowState.isSolidRender()) {
                return Optional.of(new TorchPlacement(placeAt, below, Direction.UP));
            }
        }
        // 2. Side-wall candidates at eye level (feet.above())
        BlockPos head = feet.above();
        if (bsi.get0(head).isAir()) {
            for (Direction dir : Direction.Plane.HORIZONTAL) {
                BlockPos wall = head.relative(dir);
                BlockState wallState = bsi.get0(wall);
                if (!wallState.isAir() && wallState.isSolidRender()) {
                    return Optional.of(new TorchPlacement(head, wall, dir.getOpposite()));
                }
            }
        }
        return Optional.empty();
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
        if (ctx.player() == null || ctx.world() == null || !ctx.player().onGround()) {
            return false;
        }
        if (!(ctx.player().containerMenu instanceof InventoryMenu)) {
            return false;
        }
        if (pendingTorchPos != null) {
            BlockState pendingState = ctx.world().getBlockState(pendingTorchPos);
            if (pendingState.getBlock() instanceof BaseTorchBlock) {
                lastPlacedTorchPos = pendingTorchPos;
                resetAttempt(true);
                return false;
            }
        }
        BetterBlockPos feet = ctx.playerFeet();
        int blockLight = ctx.world().getBrightness(LightLayer.BLOCK, feet);
        int skyLight = ctx.world().getBrightness(LightLayer.SKY, feet);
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
        return findTorchSlot(ctx.player().getInventory().getNonEquipmentItems()) >= 0
                && findPlacementSpot(baritone.bsi != null ? baritone.bsi : new BlockStateInterface(ctx), feet).isPresent();
    }

    @Override
    public PathingCommand onTick(boolean calcFailed, boolean isSafeToCancel) {
        if (!isSafeToCancel) {
            return new PathingCommand(null, PathingCommandType.DEFER);
        }
        if (pendingTorchPos != null && ctx.world().getBlockState(pendingTorchPos).getBlock() instanceof BaseTorchBlock) {
            lastPlacedTorchPos = pendingTorchPos;
            resetAttempt(true);
            return new PathingCommand(null, PathingCommandType.DEFER);
        }
        if (++ticksAttempting > 30) {
            // Avoid stalling if server denies placement
            lastPlacedTorchPos = ctx.playerFeet();
            resetAttempt(true);
            return new PathingCommand(null, PathingCommandType.DEFER);
        }
        int slot = findTorchSlot(ctx.player().getInventory().getNonEquipmentItems());
        if (slot < 0) {
            resetAttempt(true);
            return new PathingCommand(null, PathingCommandType.DEFER);
        }
        if (slot >= 9) {
            baritone.getInventoryBehavior().attemptToPutOnHotbar(slot, s -> false);
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        BlockStateInterface bsi = baritone.bsi != null ? baritone.bsi : new BlockStateInterface(ctx);
        Optional<TorchPlacement> placementOpt = findPlacementSpot(bsi, ctx.playerFeet());
        if (placementOpt.isEmpty()) {
            resetAttempt(true);
            return new PathingCommand(null, PathingCommandType.DEFER);
        }
        TorchPlacement p = placementOpt.get();
        Vec3 faceCenter = Vec3.atCenterOf(p.supportBlock)
                .add(p.againstFace.getStepX() * 0.5, p.againstFace.getStepY() * 0.5, p.againstFace.getStepZ() * 0.5);
        Optional<Rotation> rot = RotationUtils.reachableOffset(
                ctx,
                p.supportBlock,
                faceCenter,
                ctx.playerController().getBlockReachDistance(),
                false
        );
        if (rot.isEmpty()) {
            lastPlacedTorchPos = ctx.playerFeet();
            resetAttempt(true);
            return new PathingCommand(null, PathingCommandType.DEFER);
        }

        baritone.getInputOverrideHandler().clearAllKeys();
        if (previousHotbarSlot < 0) {
            previousHotbarSlot = ctx.player().getInventory().getSelectedSlot();
        }
        ctx.player().getInventory().setSelectedSlot(slot);
        baritone.getLookBehavior().updateTarget(rot.get(), true);
        boolean aimReady = !Baritone.settings().slewRateAiming.value
                || baritone.getLookBehavior().isAimSettled(Baritone.settings().humanAimSettleToleranceDeg.value);
        if (aimReady && ctx.isLookingAt(p.supportBlock)) {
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
        pendingTorchPos = null;
        ticksAttempting = 0;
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
