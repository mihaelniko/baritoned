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

package baritone.pathing.movement.movements;

import baritone.Baritone;
import baritone.api.IBaritone;
import baritone.api.pathing.movement.MovementStatus;
import baritone.api.utils.BetterBlockPos;
import baritone.api.utils.Rotation;
import baritone.api.utils.RotationUtils;
import baritone.api.utils.VecUtils;
import baritone.api.utils.input.Input;
import baritone.pathing.movement.CalculationContext;
import baritone.pathing.movement.Movement;
import baritone.pathing.movement.MovementHelper;
import baritone.pathing.movement.MovementState;
import baritone.pathing.movement.MovementState.MovementTarget;
import baritone.pathing.movement.WindChargePhysics;
import baritone.pathing.precompute.PrecomputedData;
import baritone.utils.BlockStateInterface;
import baritone.utils.pathing.MutableMoveResult;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import java.util.HashSet;
import java.util.Set;

import static baritone.pathing.precompute.PrecomputedData.*;

/**
 * Minecraft {@code 26.3} Wind Charge traversal movement supporting:
 * <ul>
 *     <li><b>Vertical Ledge Climbs:</b> Ascends {@code 2..windChargeMaxClimbHeight} blocks onto an adjacent
 *     cardinal ledge via grounded jump + downward wind-charge burst.</li>
 *     <li><b>Long-Gap Wind-Charge Parkour:</b> Crosses {@code 5..windChargeMaxGap} block chasms (flat or
 *     {@code ±1} Y) via sprint-jump + rear-downward wind-charge burst.</li>
 * </ul>
 */
public class MovementWindCharge extends Movement {

    private static final BetterBlockPos[] EMPTY_BREAKS = new BetterBlockPos[0];
    private static final int[] PARKOUR_DY_CANDIDATES = {0, 1, -1};

    private final boolean isVerticalClimb;
    private boolean launched;
    private boolean gapJumped;
    private int aimPrepTicks;
    private int airTicks;
    private int cooldownWaitTicks;
    private int savedHotbarSlot = -1;

    public MovementWindCharge(IBaritone baritone, BetterBlockPos src, BetterBlockPos dest) {
        super(baritone, src, dest, EMPTY_BREAKS);
        int horiz = Math.abs(dest.x - src.x) + Math.abs(dest.z - src.z);
        this.isVerticalClimb = horiz == 1 && dest.y >= src.y + WindChargePhysics.MIN_CLIMB_HEIGHT;
    }

    @Override
    public void reset() {
        super.reset();
        restoreHotbarSlot();
        launched = false;
        gapJumped = false;
        aimPrepTicks = 0;
        airTicks = 0;
        cooldownWaitTicks = 0;
    }

    @Override
    public double calculateCost(CalculationContext context) {
        MutableMoveResult res = new MutableMoveResult();
        int dx = Integer.compare(dest.x, src.x);
        int dz = Integer.compare(dest.z, src.z);
        if (isVerticalClimb) {
            costAscend(context, src.x, src.y, src.z, dx, dz, res);
        } else {
            costParkour(context, src.x, src.y, src.z, dx, dz, res);
        }
        if (res.x != dest.x || res.y != dest.y || res.z != dest.z) {
            return COST_INF;
        }
        return res.cost;
    }

    @Override
    protected Set<BetterBlockPos> calculateValidPositions() {
        Set<BetterBlockPos> set = new HashSet<>();
        set.add(src);
        set.add(dest);
        if (isVerticalClimb) {
            for (int y = src.y; y <= dest.y + 1; y++) {
                set.add(new BetterBlockPos(src.x, y, src.z));
                set.add(new BetterBlockPos(dest.x, y, dest.z));
            }
        } else {
            int dx = Integer.compare(dest.x, src.x);
            int dz = Integer.compare(dest.z, src.z);
            int dist = Math.abs(dest.x - src.x) + Math.abs(dest.z - src.z);
            int minY = Math.min(src.y, dest.y) - 1;
            int maxY = Math.max(src.y, dest.y) + 3;
            for (int i = 0; i <= dist; i++) {
                for (int y = minY; y <= maxY; y++) {
                    set.add(new BetterBlockPos(src.x + dx * i, y, src.z + dz * i));
                }
            }
        }
        return set;
    }

    /**
     * Computes exact A* cost and destination for a cardinal wind-charge vertical ledge climb
     * ({@code 2..windChargeMaxClimbHeight} blocks high). Called identically by {@code Moves} and {@code MoveExpander}.
     */
    public static void costAscend(
            CalculationContext context,
            int x, int y, int z,
            int xDiff, int zDiff,
            MutableMoveResult res
    ) {
        if (!context.canUseWindCharge) {
            return;
        }
        int destX = x + xDiff;
        int destZ = z + zDiff;
        if (!context.worldBorder.entirelyContains(destX, destZ) || !context.isLoaded(destX, destZ)) {
            return;
        }
        BlockStateInterface bsi = context.bsi;
        PrecomputedData pre = context.precomputedData;

        // Source footing must be solid dry ground (no liquids, ladders, vines, soul sand, or hazards)
        BlockState srcDown = bsi.get0(x, y - 1, z);
        int fSrcDown = pre.flags(srcDown);
        if ((fSrcDown & (IS_LIQUID_MASK | IS_CLIMBABLE_MASK | AVOID_WALKING_INTO_MASK)) != 0
                || srcDown.getBlock() == Blocks.SOUL_SAND
                || srcDown.getBlock() == Blocks.HONEY_BLOCK
                || !pre.canWalkOn(bsi, x, y - 1, z, srcDown, fSrcDown, false)) {
            return;
        }
        BlockState srcFeet = bsi.get0(x, y, z);
        BlockState srcHead = bsi.get0(x, y + 1, z);
        int fSrcFeet = pre.flags(srcFeet);
        int fSrcHead = pre.flags(srcHead);
        if (((fSrcFeet | fSrcHead) & (IS_LIQUID_MASK | IS_CLIMBABLE_MASK | AVOID_WALKING_INTO_MASK)) != 0) {
            return;
        }

        int maxClimb = context.windChargeMaxClimbHeight;
        // Require uninterrupted vertical headroom in the launch column up to climb + 1
        for (int climb = WindChargePhysics.MIN_CLIMB_HEIGHT; climb <= maxClimb; climb++) {
            int destY = y + climb;
            if (destY + 1 > context.maxY) {
                break;
            }
            // Verify launch column ceiling clearance at y + climb and y + climb + 1
            BlockState colLow = bsi.get0(x, destY, z);
            BlockState colHigh = bsi.get0(x, destY + 1, z);
            if (!pre.fullyPassable(bsi, x, destY, z, colLow, pre.flags(colLow))
                    || !pre.fullyPassable(bsi, x, destY + 1, z, colHigh, pre.flags(colHigh))) {
                break;
            }

            BlockState ledgeFloor = bsi.get0(destX, destY - 1, destZ);
            int fLedgeFloor = pre.flags(ledgeFloor);
            if ((fLedgeFloor & (IS_LIQUID_MASK | AVOID_WALKING_INTO_MASK)) != 0
                    || ledgeFloor.getBlock() == Blocks.FARMLAND
                    || !pre.canWalkOn(bsi, destX, destY - 1, destZ, ledgeFloor, fLedgeFloor, false)) {
                continue;
            }
            BlockState ledgeFeet = bsi.get0(destX, destY, destZ);
            BlockState ledgeHead = bsi.get0(destX, destY + 1, destZ);
            int fLedgeFeet = pre.flags(ledgeFeet);
            int fLedgeHead = pre.flags(ledgeHead);
            if (((fLedgeFeet | fLedgeHead) & (IS_LIQUID_MASK | AVOID_WALKING_INTO_MASK)) != 0) {
                continue;
            }
            if (!pre.canWalkThrough(bsi, destX, destY, destZ, ledgeFeet, fLedgeFeet, false)
                    || !pre.canWalkThrough(bsi, destX, destY + 1, destZ, ledgeHead, fLedgeHead, false)) {
                continue;
            }

            // Lowest reachable ledge height wins (safest & fastest climb)
            res.x = destX;
            res.y = destY;
            res.z = destZ;
            res.cost = WindChargePhysics.verticalClimbCost(climb, context.windChargeActionPenalty);
            return;
        }
    }

    /**
     * Computes exact A* cost and destination for a cardinal wind-charge long-gap parkour boost
     * ({@code 5..windChargeMaxGap} blocks horizontally, {@code dy in {0, +1, -1}}).
     * Called identically by {@code Moves} and {@code MoveExpander}.
     */
    public static void costParkour(
            CalculationContext context,
            int x, int y, int z,
            int xDiff, int zDiff,
            MutableMoveResult res
    ) {
        if (!context.canUseWindCharge || !context.allowParkour || !context.canSprint) {
            return;
        }
        if (y + 3 > context.maxY || y - 2 < context.minY) {
            return;
        }
        BlockStateInterface bsi = context.bsi;
        PrecomputedData pre = context.precomputedData;

        BlockState srcDown = bsi.get0(x, y - 1, z);
        int fSrcDown = pre.flags(srcDown);
        if ((fSrcDown & (IS_LIQUID_MASK | IS_CLIMBABLE_MASK | AVOID_WALKING_INTO_MASK)) != 0
                || srcDown.getBlock() == Blocks.SOUL_SAND
                || srcDown.getBlock() == Blocks.HONEY_BLOCK
                || !pre.canWalkOn(bsi, x, y - 1, z, srcDown, fSrcDown, false)) {
            return;
        }
        BlockState srcFeet = bsi.get0(x, y, z);
        BlockState srcHead = bsi.get0(x, y + 1, z);
        BlockState srcUp2 = bsi.get0(x, y + 2, z);
        BlockState srcUp3 = bsi.get0(x, y + 3, z);
        if (((pre.flags(srcFeet) | pre.flags(srcHead)) & (IS_LIQUID_MASK | IS_CLIMBABLE_MASK | AVOID_WALKING_INTO_MASK)) != 0) {
            return;
        }
        if (!pre.fullyPassable(bsi, x, y + 2, z, srcUp2, pre.flags(srcUp2))
                || !pre.fullyPassable(bsi, x, y + 3, z, srcUp3, pre.flags(srcUp3))) {
            return;
        }

        int maxGap = context.windChargeMaxGap;
        boolean sawAirGap = false;
        for (int dist = 1; dist <= maxGap; dist++) {
            int tx = x + xDiff * dist;
            int tz = z + zDiff * dist;
            if (!context.isLoaded(tx, tz) || !context.worldBorder.entirelyContains(tx, tz)) {
                return;
            }

            if (dist < WindChargePhysics.MIN_PARKOUR_GAP) {
                // Intermediate chasm airspace must remain unobstructed and contain an actual gap
                if (!isAirColumnClear(bsi, pre, tx, y, tz, 4)) {
                    return;
                }
                BlockState floor = bsi.get0(tx, y - 1, tz);
                if (!pre.canWalkOn(bsi, tx, y - 1, tz, floor, pre.flags(floor), false)) {
                    sawAirGap = true;
                }
                continue;
            }

            if (!sawAirGap) {
                // Never burn wind charges leaping across continuous walkable ground
                return;
            }

            // Try landing levels dy = 0, +1, -1 at this gap distance
            for (int dy : PARKOUR_DY_CANDIDATES) {
                int destY = y + dy;
                if (destY < context.minY + 1 || destY + 1 > context.maxY) {
                    continue;
                }
                BlockState landOn = bsi.get0(tx, destY - 1, tz);
                int fLandOn = pre.flags(landOn);
                if ((fLandOn & (IS_LIQUID_MASK | AVOID_WALKING_INTO_MASK)) != 0
                        || landOn.getBlock() == Blocks.FARMLAND
                        || !pre.canWalkOn(bsi, tx, destY - 1, tz, landOn, fLandOn, false)) {
                    continue;
                }
                BlockState landFeet = bsi.get0(tx, destY, tz);
                BlockState landHead = bsi.get0(tx, destY + 1, tz);
                int fLandFeet = pre.flags(landFeet);
                int fLandHead = pre.flags(landHead);
                if (((fLandFeet | fLandHead) & (IS_LIQUID_MASK | AVOID_WALKING_INTO_MASK)) != 0) {
                    continue;
                }
                if (!pre.canWalkThrough(bsi, tx, destY, tz, landFeet, fLandFeet, false)
                        || !pre.canWalkThrough(bsi, tx, destY + 1, tz, landHead, fLandHead, false)) {
                    continue;
                }
                // Overshoot safety check on the cell past landing
                int overX = tx + xDiff;
                int overZ = tz + zDiff;
                if ((pre.flags(bsi.get0(overX, destY, overZ)) & AVOID_WALKING_INTO_MASK) != 0
                        || (pre.flags(bsi.get0(overX, destY + 1, overZ)) & AVOID_WALKING_INTO_MASK) != 0) {
                    continue;
                }

                res.x = tx;
                res.y = destY;
                res.z = tz;
                res.cost = WindChargePhysics.gapParkourCost(dist, dy, context.windChargeActionPenalty);
                return;
            }

            // No landing at this distance: ensure airspace stays clear before scanning dist + 1
            if (!isAirColumnClear(bsi, pre, tx, y, tz, 4)) {
                return;
            }
        }
    }

    private static boolean isAirColumnClear(BlockStateInterface bsi, PrecomputedData pre, int x, int baseY, int z, int height) {
        for (int dy = 0; dy < height; dy++) {
            BlockState s = bsi.get0(x, baseY + dy, z);
            int f = pre.flags(s);
            if ((f & (IS_LIQUID_MASK | AVOID_WALKING_INTO_MASK)) != 0) {
                return false;
            }
            if (!pre.fullyPassable(bsi, x, baseY + dy, z, s, f)) {
                return false;
            }
        }
        return true;
    }

    @Override
    public MovementState updateState(MovementState state) {
        super.updateState(state);
        if (state.getStatus() != MovementStatus.RUNNING) {
            return state;
        }

        BetterBlockPos feet = ctx.playerFeet();
        if ((feet.equals(dest) || (feet.y == dest.y && Math.abs(feet.x - dest.x) + Math.abs(feet.z - dest.z) <= 1 && launched))
                && ctx.player().onGround()) {
            restoreHotbarSlot();
            return state.setStatus(MovementStatus.SUCCESS);
        }

        Vec3 destCenter = VecUtils.getBlockPosCenter(dest);
        Rotation toDest = RotationUtils.calcRotationFromVec3d(ctx.playerHead(), destCenter, ctx.playerRotations());

        if (!launched) {
            WindChargePhysics.WindChargeSlot slot = ensureWindChargeOnHotbar();
            if (slot == null) {
                restoreHotbarSlot();
                return state.setStatus(MovementStatus.UNREACHABLE);
            }

            boolean onCooldown = ctx.player().getCooldowns().isOnCooldown(slot.stack());
            if (onCooldown) {
                cooldownWaitTicks++;
                if (cooldownWaitTicks > WindChargePhysics.COOLDOWN_TICKS + 6) {
                    restoreHotbarSlot();
                    return state.setStatus(MovementStatus.UNREACHABLE);
                }
                state.setTarget(new MovementTarget(toDest, false));
                return state;
            }

            if (isVerticalClimb) {
                return updateVerticalLaunch(state, slot, toDest, destCenter);
            } else {
                return updateGapLaunch(state, slot, toDest);
            }
        }

        // In-flight steering onto dest
        airTicks++;
        state.setTarget(new MovementTarget(toDest, true));
        // Hold forward toward the ledge once rising near ledge height (or immediately on horizontal gap jumps)
        if (!isVerticalClimb || ctx.player().position().y >= dest.y - 1.2 || airTicks >= 4) {
            state.setInput(Input.MOVE_FORWARD, true);
        }
        if (!isVerticalClimb) {
            state.setInput(Input.SPRINT, true);
        }

        double minSafeY = Math.min(src.y, dest.y) - 2.0;
        if (ctx.player().position().y < minSafeY || airTicks > 40) {
            restoreHotbarSlot();
            return state.setStatus(MovementStatus.UNREACHABLE);
        }
        if (ctx.player().onGround() && !feet.equals(dest) && airTicks > 6) {
            restoreHotbarSlot();
            return state.setStatus(MovementStatus.UNREACHABLE);
        }
        return state;
    }

    private MovementState updateVerticalLaunch(
            MovementState state,
            WindChargePhysics.WindChargeSlot slot,
            Rotation toDest,
            Vec3 destCenter
    ) {
        double horizDist = Math.hypot(destCenter.x - ctx.player().position().x, destCenter.z - ctx.player().position().z);
        if (horizDist > 1.15) {
            // Walk close to cliff wall first so burst lifts straight up onto the ledge
            aimPrepTicks = 0;
            state.setTarget(new MovementTarget(toDest, true));
            state.setInput(Input.MOVE_FORWARD, true);
            return state;
        }
        if (!ctx.player().onGround()) {
            state.setTarget(new MovementTarget(toDest, false));
            return state;
        }

        selectWindChargeSlot(slot);
        Rotation burstRot = WindChargePhysics.computeVerticalClimbRotation(toDest.getYaw(), horizDist);
        state.setTarget(new MovementTarget(burstRot, true, true));

        // Wait 1 tick for LookBehavior to apply downward pitch before throwing so WindCharge never fires skyward!
        boolean pitchAligned = Math.abs(ctx.player().getXRot() - burstRot.getPitch()) <= 8.0f;
        if (aimPrepTicks < 1 && !pitchAligned) {
            aimPrepTicks++;
            return state;
        }

        state.setInput(Input.JUMP, true);
        fireWindChargeWithExactRotation(slot, burstRot);
        launched = true;
        airTicks = 0;
        return state;
    }

    private MovementState updateGapLaunch(
            MovementState state,
            WindChargePhysics.WindChargeSlot slot,
            Rotation toDest
    ) {
        Vec3 srcCenter = VecUtils.getBlockPosCenter(src);
        double dx = Integer.compare(dest.x, src.x);
        double dz = Integer.compare(dest.z, src.z);
        double progressAlongSrc = (ctx.player().position().x - srcCenter.x) * dx
                + (ctx.player().position().z - srcCenter.z) * dz;

        if (!gapJumped) {
            // Sprint forward toward the takeoff edge of src and jump with full forward sprint velocity first!
            state.setTarget(new MovementTarget(toDest, true));
            state.setInput(Input.MOVE_FORWARD, true);
            state.setInput(Input.SPRINT, true);
            if (progressAlongSrc >= 0.15 && ctx.player().onGround()) {
                selectWindChargeSlot(slot);
                state.setInput(Input.JUMP, true);
                gapJumped = true;
                aimPrepTicks = 0;
            }
            return state;
        }

        // 1 tick after sprint-jumping off the edge: snap rear-downward and fire Wind Charge behind feet!
        selectWindChargeSlot(slot);
        int gapBlocks = Math.abs(dest.x - src.x) + Math.abs(dest.z - src.z);
        Rotation burstRot = WindChargePhysics.computeGapBoostRotation(toDest.getYaw(), gapBlocks, dest.y - src.y);
        state.setTarget(new MovementTarget(burstRot, true, true));
        // Hold MOVE_BACK while momentarily facing backward so air-control pushes FORWARD toward dest
        state.setInput(Input.MOVE_BACK, true);
        fireWindChargeWithExactRotation(slot, burstRot);
        launched = true;
        airTicks = 0;
        return state;
    }

    /**
     * Fires {@code processRightClick} with exact {@code burstRot} applied to the player's rotation
     * (preserving/restoring camera rotation under {@code freeLook}) so {@code ServerboundUseItemPacket}
     * always launches the Wind Charge along {@code burstRot} instead of the previous tick's look angle.
     */
    private void fireWindChargeWithExactRotation(WindChargePhysics.WindChargeSlot slot, Rotation burstRot) {
        float prevYaw = ctx.player().getYRot();
        float prevPitch = ctx.player().getXRot();
        ctx.player().setYRot(burstRot.getYaw());
        ctx.player().setXRot(burstRot.getPitch());
        try {
            ctx.playerController().processRightClick(ctx.player(), ctx.world(), slot.hand());
        } finally {
            if (Baritone.settings().freeLook.value) {
                ctx.player().setYRot(prevYaw);
                ctx.player().setXRot(prevPitch);
            }
        }
    }

    private WindChargePhysics.WindChargeSlot ensureWindChargeOnHotbar() {
        WindChargePhysics.WindChargeSlot slot = WindChargePhysics.findHotbarOrOffhandSlot(ctx.player());
        if (slot != null) {
            return slot;
        }
        if (!Baritone.settings().allowInventory.value || !(baritone instanceof Baritone b)) {
            return null;
        }
        Inventory inv = ctx.player().getInventory();
        for (int i = 9; i < 36; i++) {
            ItemStack s = inv.getItem(i);
            if (s.is(Items.WIND_CHARGE)) {
                b.getInventoryBehavior().attemptToPutOnHotbar(i, h -> h == 0 || h == 8);
                return WindChargePhysics.findHotbarOrOffhandSlot(ctx.player());
            }
        }
        return null;
    }

    private void selectWindChargeSlot(WindChargePhysics.WindChargeSlot slot) {
        if (slot.hand() == InteractionHand.MAIN_HAND && slot.hotbarSlot() >= 0) {
            if (savedHotbarSlot < 0) {
                savedHotbarSlot = ctx.player().getInventory().getSelectedSlot();
            }
            ctx.player().getInventory().setSelectedSlot(slot.hotbarSlot());
        }
    }

    private void restoreHotbarSlot() {
        if (savedHotbarSlot >= 0 && savedHotbarSlot < 9 && ctx != null && ctx.player() != null) {
            ctx.player().getInventory().setSelectedSlot(savedHotbarSlot);
        }
        savedHotbarSlot = -1;
    }

    @Override
    public boolean safeToCancel(MovementState state) {
        return !launched || ctx.player().onGround();
    }
}
