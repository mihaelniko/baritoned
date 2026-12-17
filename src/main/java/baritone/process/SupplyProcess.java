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
import baritone.api.BaritoneAPI;
import baritone.api.event.events.TickEvent;
import baritone.api.event.events.WorldEvent;
import baritone.api.event.listener.AbstractGameEventListener;
import baritone.api.pathing.goals.Goal;
import baritone.api.pathing.goals.GoalBlock;
import baritone.api.pathing.goals.GoalGetToBlock;
import baritone.api.process.ISupplyProcess;
import baritone.api.process.PathingCommand;
import baritone.api.process.PathingCommandType;
import baritone.api.utils.*;
import baritone.api.utils.input.Input;
import baritone.pathing.movement.MovementHelper;
import baritone.process.supply.SupplyPlanner;
import baritone.utils.BaritoneProcessHelper;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.inventory.ShulkerBoxMenu;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ShulkerBoxBlock;
import net.minecraft.world.level.block.state.BlockState;

import java.util.*;

/**
 * Shared temporary logistics process (priority {@code -0.5}, {@code isTemporary = true}) for
 * closed-loop restocking and inventory offloading via carried shulker boxes, chests, barrels,
 * and ender chests.
 * <p>
 * Preempts {@code DEFAULT_PRIORITY (-1.0)} worker processes ({@link BuilderProcess},
 * {@link MineProcess}, {@link FarmProcess}) without calling {@code onLostControl()}, while
 * yielding cleanly to user {@code #pause (0.0)}, {@link ElytraProcess} ({@code 0.0}),
 * {@link BackfillProcess} ({@code 5.0}), and {@link InventoryPauserProcess} ({@code 5.1}).
 */
public final class SupplyProcess extends BaritoneProcessHelper implements ISupplyProcess, AbstractGameEventListener {

    public static final double PRIORITY = -0.5;

    private enum Mode {
        IDLE,
        RESTOCK,
        OFFLOAD
    }

    private enum State {
        IDLE,
        PLANNING,
        PLACING_SHULKER,
        MOVING_TO_CONTAINER,
        OPENING_CONTAINER,
        TRANSFERRING,
        BREAKING_SHULKER,
        COLLECTING_SHULKER
    }

    private static volatile BlockOptionalMetaLookup containerLookup;
    private static volatile BlockOptionalMetaLookup enderChestLookup;

    private static BlockOptionalMetaLookup getContainerLookup() {
        BlockOptionalMetaLookup lookup = containerLookup;
        if (lookup == null) {
            lookup = new BlockOptionalMetaLookup(Blocks.CHEST, Blocks.TRAPPED_CHEST, Blocks.BARREL);
            containerLookup = lookup;
        }
        return lookup;
    }

    private static BlockOptionalMetaLookup getEnderChestLookup() {
        BlockOptionalMetaLookup lookup = enderChestLookup;
        if (lookup == null) {
            lookup = new BlockOptionalMetaLookup(Blocks.ENDER_CHEST);
            enderChestLookup = lookup;
        }
        return lookup;
    }

    private final SupplyPlanner planner = new SupplyPlanner();

    private Mode mode = Mode.IDLE;
    private State state = State.IDLE;
    private Map<Item, Integer> neededItems = new HashMap<>();
    private Set<Item> keepItems = new HashSet<>();

    private int activeShulkerSlot = -1;
    private Item activeShulkerItem;
    private int shulkerCountBeforeBreak;
    private BlockPos activeContainerPos;
    private boolean placedTemporaryShulker;
    private int ticksInState;
    private int transferCooldown;
    private int openClickCooldown;
    private boolean needsSegmentCleanup;
    private long offloadCooldownUntilMs;

    public SupplyProcess(Baritone baritone) {
        super(baritone);
        baritone.getGameEventHandler().registerEventListener(this);
    }

    public SupplyPlanner getPlanner() {
        return planner;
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
        return mode != Mode.IDLE || needsSegmentCleanup;
    }

    @Override
    public boolean isSupplying() {
        return mode != Mode.IDLE;
    }

    @Override
    public boolean requestRestock(Map<Item, Integer> requestedItems) {
        if (requestedItems == null || requestedItems.isEmpty()) {
            return false;
        }
        if (mode != Mode.IDLE) {
            return true;
        }
        this.neededItems = new HashMap<>(requestedItems);
        this.keepItems = Collections.emptySet();
        this.mode = Mode.RESTOCK;
        this.state = State.PLANNING;
        this.activeShulkerSlot = -1;
        this.activeContainerPos = null;
        this.placedTemporaryShulker = false;
        this.ticksInState = 0;
        this.planner.clearExhausted();
        return true;
    }

    @Override
    public boolean requestOffload(Set<Item> keep) {
        if (mode != Mode.IDLE) {
            return true;
        }
        if (System.currentTimeMillis() < offloadCooldownUntilMs) {
            return false;
        }
        this.keepItems = keep == null ? new HashSet<>() : new HashSet<>(keep);
        this.neededItems = Collections.emptyMap();
        this.mode = Mode.OFFLOAD;
        this.state = State.PLANNING;
        this.activeShulkerSlot = -1;
        this.activeShulkerItem = null;
        this.activeContainerPos = null;
        this.placedTemporaryShulker = false;
        this.ticksInState = 0;
        this.planner.clearExhausted();
        return true;
    }

    @Override
    public void onWorldEvent(WorldEvent event) {
        planner.clearAll();
        offloadCooldownUntilMs = 0L;
        if (mode != Mode.IDLE) {
            finishAndCleanup(false);
        }
    }

    @Override
    public void cancel() {
        finishAndCleanup(false);
    }

    @Override
    public void onLostControl() {
        finishAndCleanup(false);
    }

    @Override
    public String displayName0() {
        return "Supply (" + mode.name().toLowerCase(Locale.ROOT) + ": " + state.name().toLowerCase(Locale.ROOT) + ")";
    }

    /**
     * Passively observes opened chest/barrel/shulker inventories so {@link SupplyPlanner} learns
     * where items are stored during normal gameplay as well.
     */
    @Override
    public void onTick(TickEvent event) {
        if (event.getType() != TickEvent.Type.IN || ctx.player() == null || ctx.world() == null) {
            return;
        }
        AbstractContainerMenu menu = ctx.player().containerMenu;
        if ((menu instanceof ChestMenu || menu instanceof ShulkerBoxMenu) && activeContainerPos != null) {
            int containerSlots = getContainerSlotCount(menu);
            List<ItemStack> stacks = new ArrayList<>(containerSlots);
            for (int i = 0; i < containerSlots && i < menu.slots.size(); i++) {
                stacks.add(menu.slots.get(i).getItem());
            }
            planner.recordContainerContents(activeContainerPos, stacks);
        }
    }

    @Override
    public PathingCommand onTick(boolean calcFailed, boolean isSafeToCancel) {
        if (needsSegmentCleanup) {
            if (!baritone.getPathingBehavior().cancelSegmentIfSafe()) {
                return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
            }
            needsSegmentCleanup = false;
            return new PathingCommand(null, PathingCommandType.DEFER);
        }
        if (mode == Mode.IDLE || ctx.player() == null || ctx.world() == null) {
            return new PathingCommand(null, PathingCommandType.DEFER);
        }

        ticksInState++;
        if (transferCooldown > 0) {
            transferCooldown--;
        }
        if (openClickCooldown > 0) {
            openClickCooldown--;
        }

        switch (state) {
            case PLANNING:
                baritone.getInputOverrideHandler().clearAllKeys();
                return tickPlanning();
            case PLACING_SHULKER:
                baritone.getInputOverrideHandler().clearAllKeys();
                return tickPlacingShulker(isSafeToCancel);
            case MOVING_TO_CONTAINER:
                return tickMovingToContainer(calcFailed);
            case OPENING_CONTAINER:
                baritone.getInputOverrideHandler().clearAllKeys();
                return tickOpeningContainer(isSafeToCancel);
            case TRANSFERRING:
                baritone.getInputOverrideHandler().clearAllKeys();
                return tickTransferring();
            case BREAKING_SHULKER:
                baritone.getInputOverrideHandler().clearAllKeys();
                return tickBreakingShulker(isSafeToCancel);
            case COLLECTING_SHULKER:
                return tickCollectingShulker();
            default:
                finishAndCleanup(true);
                return new PathingCommand(null, PathingCommandType.DEFER);
        }
    }

    private PathingCommand tickPlanning() {
        List<ItemStack> inv = ctx.player().getInventory().getNonEquipmentItems();
        BlockPos feet = ctx.playerFeet();
        boolean allowShulkers = Baritone.settings().supplyAllowShulkers.value;
        boolean allowEnder = Baritone.settings().supplyAllowEnderChest.value;
        int radiusChunks = Math.max(2, Math.min(8, (Baritone.settings().supplySearchRadius.value + 15) >> 4));

        List<BlockPos> worldContainers = scanContainers(getContainerLookup(), radiusChunks);
        List<BlockPos> enderChests = allowEnder ? scanContainers(getEnderChestLookup(), radiusChunks) : Collections.emptyList();

        if (mode == Mode.RESTOCK) {
            Optional<SupplyPlanner.RestockPlan> planOpt = planner.planRestock(
                    neededItems, inv, feet, worldContainers, enderChests, allowShulkers, allowEnder);
            if (planOpt.isEmpty()) {
                logDebug("SupplyProcess: no available source for requested materials");
                finishAndCleanup(true);
                return new PathingCommand(null, PathingCommandType.DEFER);
            }
            SupplyPlanner.RestockPlan plan = planOpt.get();
            if (plan.kind == SupplyPlanner.SourceKind.INVENTORY_SHULKER) {
                activeShulkerSlot = plan.shulkerSlot;
                activeShulkerItem = inv.get(activeShulkerSlot).getItem();
                activeContainerPos = findShulkerPlacementSpot(feet);
                if (activeContainerPos == null) {
                    logDebug("SupplyProcess: no clear adjacent block to place shulker box");
                    finishAndCleanup(true);
                    return new PathingCommand(null, PathingCommandType.DEFER);
                }
                placedTemporaryShulker = true;
                transition(State.PLACING_SHULKER);
                return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
            }
            activeContainerPos = plan.containerPos;
            placedTemporaryShulker = false;
            transition(State.MOVING_TO_CONTAINER);
            return new PathingCommand(new GoalGetToBlock(activeContainerPos), PathingCommandType.SET_GOAL_AND_PATH);
        } else {
            // OFFLOAD
            if (SupplyPlanner.selectOffloadSlots(inv, keepItems).isEmpty()) {
                finishAndCleanup(true);
                return new PathingCommand(null, PathingCommandType.DEFER);
            }
            if (allowShulkers) {
                int shulkerSlot = SupplyPlanner.findOffloadShulkerSlot(inv);
                if (shulkerSlot >= 0) {
                    BlockPos spot = findShulkerPlacementSpot(feet);
                    if (spot != null) {
                        activeShulkerSlot = shulkerSlot;
                        activeShulkerItem = inv.get(activeShulkerSlot).getItem();
                        activeContainerPos = spot;
                        placedTemporaryShulker = true;
                        transition(State.PLACING_SHULKER);
                        return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
                    }
                }
            }
            BlockPos nearest = nearestNonExhaustedPos(worldContainers, feet);
            if (nearest == null && allowEnder) {
                nearest = nearestNonExhaustedPos(enderChests, feet);
            }
            if (nearest == null) {
                logDebug("SupplyProcess: no available storage container found for offload (cooling down 10s)");
                offloadCooldownUntilMs = System.currentTimeMillis() + 10_000L;
                finishAndCleanup(true);
                return new PathingCommand(null, PathingCommandType.DEFER);
            }
            activeContainerPos = nearest;
            placedTemporaryShulker = false;
            transition(State.MOVING_TO_CONTAINER);
            return new PathingCommand(new GoalGetToBlock(activeContainerPos), PathingCommandType.SET_GOAL_AND_PATH);
        }
    }

    private PathingCommand tickPlacingShulker(boolean isSafeToCancel) {
        if (!isSafeToCancel) {
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        if (ticksInState > 80) {
            finishAndCleanup(true);
            return new PathingCommand(null, PathingCommandType.DEFER);
        }
        if (ctx.world().getBlockState(activeContainerPos).getBlock() instanceof ShulkerBoxBlock) {
            transition(State.OPENING_CONTAINER);
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        if (activeShulkerSlot >= 9) {
            if (!baritone.getInventoryBehavior().attemptToPutOnHotbar(activeShulkerSlot, s -> false)) {
                return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
            }
            // Re-locate the matching shulker on hotbar
            List<ItemStack> inv = ctx.player().getInventory().getNonEquipmentItems();
            int fallback = -1;
            for (int i = 0; i < 9; i++) {
                ItemStack st = inv.get(i);
                if (SupplyPlanner.isShulkerBox(st)) {
                    if (activeShulkerItem != null && st.getItem() == activeShulkerItem) {
                        activeShulkerSlot = i;
                        fallback = i;
                        break;
                    }
                    if (fallback < 0) {
                        fallback = i;
                    }
                }
            }
            if (fallback >= 0) {
                activeShulkerSlot = fallback;
            }
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        ctx.player().getInventory().setSelectedSlot(activeShulkerSlot);
        BlockPos support = activeContainerPos.below();
        Optional<Rotation> rot = RotationUtils.reachableOffset(ctx, support,
                new net.minecraft.world.phys.Vec3(support.getX() + 0.5, support.getY() + 1.0, support.getZ() + 0.5),
                ctx.playerController().getBlockReachDistance(), true);
        if (rot.isEmpty()) {
            return new PathingCommand(new GoalGetToBlock(activeContainerPos), PathingCommandType.SET_GOAL_AND_PATH);
        }
        baritone.getLookBehavior().updateTarget(rot.get(), true);
        baritone.getInputOverrideHandler().setInputForceState(Input.SNEAK, true);
        if (ctx.player().isCrouching()
                && ctx.isLookingAt(support)
                && ctx.objectMouseOver() instanceof net.minecraft.world.phys.BlockHitResult bhr
                && bhr.getDirection() == Direction.UP) {
            baritone.getInputOverrideHandler().setInputForceState(Input.CLICK_RIGHT, true);
        }
        return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
    }

    private PathingCommand tickMovingToContainer(boolean calcFailed) {
        if (calcFailed || ticksInState > 600) {
            if (activeContainerPos != null) {
                planner.markContainerExhausted(activeContainerPos);
            }
            transition(State.PLANNING);
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        Optional<Rotation> reach = RotationUtils.reachable(ctx, activeContainerPos, ctx.playerController().getBlockReachDistance());
        if (reach.isPresent()) {
            transition(State.OPENING_CONTAINER);
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        return new PathingCommand(new GoalGetToBlock(activeContainerPos), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
    }

    private PathingCommand tickOpeningContainer(boolean isSafeToCancel) {
        if (!(ctx.player().containerMenu instanceof InventoryMenu)) {
            transition(State.TRANSFERRING);
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        if (ticksInState > 60) {
            if (placedTemporaryShulker) {
                transition(State.BREAKING_SHULKER);
            } else {
                planner.markContainerExhausted(activeContainerPos);
                transition(State.PLANNING);
            }
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        if (!isSafeToCancel) {
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        Optional<Rotation> rot = RotationUtils.reachable(ctx, activeContainerPos, ctx.playerController().getBlockReachDistance());
        if (rot.isEmpty()) {
            transition(State.MOVING_TO_CONTAINER);
            return new PathingCommand(new GoalGetToBlock(activeContainerPos), PathingCommandType.SET_GOAL_AND_PATH);
        }
        baritone.getLookBehavior().updateTarget(rot.get(), true);
        if (ctx.isLookingAt(activeContainerPos) && openClickCooldown == 0) {
            baritone.getInputOverrideHandler().setInputForceState(Input.CLICK_RIGHT, true);
            openClickCooldown = 10;
        }
        return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
    }

    private PathingCommand tickTransferring() {
        AbstractContainerMenu menu = ctx.player().containerMenu;
        if (menu instanceof InventoryMenu) {
            // Container closed externally
            advancePostTransfer();
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        if (transferCooldown > 0) {
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        if (Baritone.settings().inventoryMoveOnlyIfStationary.value
                && !baritone.getInventoryPauserProcess().stationaryForInventoryMove()) {
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        int containerSlots = getContainerSlotCount(menu);
        boolean transferredOne = false;
        if (mode == Mode.RESTOCK) {
            List<ItemStack> inv = ctx.player().getInventory().getNonEquipmentItems();
            int freeSlots = SupplyPlanner.countFreeSlots(inv);
            // Reserve 1 free inventory slot when unpacking a temporary shulker so we can pick the shulker back up
            int minReserve = placedTemporaryShulker ? 1 : 0;
            for (int i = 0; i < containerSlots && i < menu.slots.size(); i++) {
                ItemStack stack = menu.slots.get(i).getItem();
                if (stack.isEmpty()) {
                    continue;
                }
                int want = neededItems.getOrDefault(stack.getItem(), 0);
                if (want > 0) {
                    boolean canMerge = hasPartialStackRoom(inv, stack);
                    if (freeSlots <= minReserve && !canMerge) {
                        continue;
                    }
                    int beforeCount = stack.getCount();
                    ctx.playerController().windowClick(menu.containerId, i, 0, ContainerInput.QUICK_MOVE, ctx.player());
                    int afterCount = menu.slots.get(i).getItem().getCount();
                    int moved = Math.max(0, beforeCount - afterCount);
                    if (moved > 0) {
                        int remain = want - moved;
                        if (remain <= 0) {
                            neededItems.remove(stack.getItem());
                        } else {
                            neededItems.put(stack.getItem(), remain);
                        }
                        transferredOne = true;
                        break;
                    }
                }
            }
        } else if (mode == Mode.OFFLOAD) {
            List<ItemStack> inv = ctx.player().getInventory().getNonEquipmentItems();
            List<Integer> offloadInvSlots = SupplyPlanner.selectOffloadSlots(inv, keepItems);
            boolean hasEmpty = hasEmptyContainerSlot(menu, containerSlots);
            for (int invIdx : offloadInvSlots) {
                int menuSlot = inventoryIndexToMenuSlot(invIdx, containerSlots);
                if (menuSlot >= containerSlots && menuSlot < menu.slots.size()) {
                    ItemStack st = menu.slots.get(menuSlot).getItem();
                    if (!st.isEmpty() && (hasEmpty || containerHasPartialRoom(menu, containerSlots, st))) {
                        ctx.playerController().windowClick(menu.containerId, menuSlot, 0, ContainerInput.QUICK_MOVE, ctx.player());
                        transferredOne = true;
                        break;
                    }
                }
            }
        }

        if (transferredOne) {
            transferCooldown = Math.max(1, Baritone.settings().ticksBetweenInventoryMoves.value);
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        if (ticksInState < 3) {
            // Wait for ClientboundContainerSetContentPacket to populate container slots
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        // Done transferring from this container
        ctx.player().closeContainer();
        if (activeContainerPos != null) {
            planner.markContainerExhausted(activeContainerPos);
        }
        advancePostTransfer();
        return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
    }

    private void advancePostTransfer() {
        if (placedTemporaryShulker) {
            shulkerCountBeforeBreak = countInventoryShulkers();
            transition(State.BREAKING_SHULKER);
            return;
        }
        if (mode == Mode.RESTOCK && !neededItems.isEmpty()) {
            transition(State.PLANNING);
        } else if (mode == Mode.OFFLOAD
                && ctx.player() != null
                && SupplyPlanner.countFreeSlots(ctx.player().getInventory().getNonEquipmentItems())
                        <= Baritone.settings().supplyOffloadFreeSlotThreshold.value
                && !SupplyPlanner.selectOffloadSlots(ctx.player().getInventory().getNonEquipmentItems(), keepItems).isEmpty()) {
            transition(State.PLANNING);
        } else {
            finishAndCleanup(true);
        }
    }

    private int countInventoryShulkers() {
        if (ctx.player() == null) {
            return 0;
        }
        int count = 0;
        for (ItemStack st : ctx.player().getInventory().getNonEquipmentItems()) {
            if (SupplyPlanner.isShulkerBox(st)) {
                count++;
            }
        }
        return count;
    }

    private PathingCommand tickBreakingShulker(boolean isSafeToCancel) {
        if (!isSafeToCancel) {
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        BlockState stateAt = ctx.world().getBlockState(activeContainerPos);
        if (!(stateAt.getBlock() instanceof ShulkerBoxBlock)) {
            transition(State.COLLECTING_SHULKER);
            return new PathingCommand(new GoalBlock(activeContainerPos), PathingCommandType.SET_GOAL_AND_PATH);
        }
        if (ticksInState > 160) {
            finishAndCleanup(true);
            return new PathingCommand(null, PathingCommandType.DEFER);
        }
        Optional<Rotation> rot = RotationUtils.reachable(ctx, activeContainerPos, ctx.playerController().getBlockReachDistance());
        if (rot.isEmpty()) {
            return new PathingCommand(new GoalGetToBlock(activeContainerPos), PathingCommandType.SET_GOAL_AND_PATH);
        }
        baritone.getLookBehavior().updateTarget(rot.get(), true);
        MovementHelper.switchToBestToolFor(ctx, stateAt);
        if (ctx.isLookingAt(activeContainerPos)) {
            baritone.getInputOverrideHandler().setInputForceState(Input.CLICK_LEFT, true);
        }
        return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
    }

    private PathingCommand tickCollectingShulker() {
        if (countInventoryShulkers() > shulkerCountBeforeBreak || ticksInState > 80) {
            placedTemporaryShulker = false;
            if (mode == Mode.RESTOCK && !neededItems.isEmpty()) {
                transition(State.PLANNING);
                return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
            }
            finishAndCleanup(true);
            return new PathingCommand(null, PathingCommandType.DEFER);
        }
        BlockPos dropPos = null;
        for (Entity e : ctx.entities()) {
            if (e instanceof ItemEntity ie && SupplyPlanner.isShulkerBox(ie.getItem())
                    && ie.blockPosition().distSqr(activeContainerPos) <= 36) {
                dropPos = ie.blockPosition();
                break;
            }
        }
        if (dropPos == null) {
            // Wait up to 15 ticks for the server's ItemEntity spawn packet before assuming it was picked up
            if (ticksInState < 15) {
                return new PathingCommand(new GoalBlock(activeContainerPos), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
            }
            placedTemporaryShulker = false;
            if (mode == Mode.RESTOCK && !neededItems.isEmpty()) {
                transition(State.PLANNING);
                return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
            }
            finishAndCleanup(true);
            return new PathingCommand(null, PathingCommandType.DEFER);
        }
        return new PathingCommand(new GoalBlock(dropPos), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
    }

    private void transition(State next) {
        this.state = next;
        this.ticksInState = 0;
        this.openClickCooldown = 0;
    }

    private void finishAndCleanup(boolean cancelTempSegment) {
        if (ctx.player() != null && !(ctx.player().containerMenu instanceof InventoryMenu)) {
            ctx.player().closeContainer();
        }
        baritone.getInputOverrideHandler().clearAllKeys();
        this.mode = Mode.IDLE;
        this.state = State.IDLE;
        this.activeShulkerSlot = -1;
        this.activeContainerPos = null;
        this.placedTemporaryShulker = false;
        this.ticksInState = 0;
        this.needsSegmentCleanup = cancelTempSegment;
    }

    private List<BlockPos> scanContainers(BlockOptionalMetaLookup lookup, int radiusChunks) {
        Set<BlockPos> found = new LinkedHashSet<>();
        List<BlockPos> loaded = BaritoneAPI.getProvider().getWorldScanner()
                .scanChunkRadius(ctx, lookup, 64, 10, radiusChunks);
        if (loaded != null) {
            found.addAll(loaded);
        }
        if (ctx.worldData() != null && ctx.worldData().getCachedWorld() != null) {
            BetterBlockPos feet = ctx.playerFeet();
            for (BlockOptionalMeta bom : lookup.blocks()) {
                List<BlockPos> cached = ctx.worldData().getCachedWorld()
                        .getLocationsOf(BlockUtils.blockToString(bom.getBlock()), 32, feet.x, feet.z, 2);
                if (cached != null) {
                    found.addAll(cached);
                }
            }
        }
        int maxDistSq = Baritone.settings().supplySearchRadius.value * Baritone.settings().supplySearchRadius.value;
        BetterBlockPos feet = ctx.playerFeet();
        found.removeIf(p -> p.distSqr(feet) > maxDistSq);
        return new ArrayList<>(found);
    }

    private BlockPos findShulkerPlacementSpot(BlockPos feet) {
        for (Direction dir : Direction.Plane.HORIZONTAL) {
            BlockPos candidate = feet.relative(dir);
            if (ctx.world().getBlockState(candidate).canBeReplaced()
                    && ctx.world().getBlockState(candidate.above()).isAir()
                    && ctx.world().getBlockState(candidate.below()).isSolid()) {
                return candidate;
            }
        }
        return null;
    }

    private BlockPos nearestNonExhaustedPos(List<BlockPos> positions, BlockPos from) {
        BlockPos best = null;
        double bestDist = Double.POSITIVE_INFINITY;
        for (BlockPos p : positions) {
            if (planner.isExhausted(p)) {
                continue;
            }
            double d = p.distSqr(from);
            if (d < bestDist) {
                bestDist = d;
                best = p;
            }
        }
        return best;
    }

    private static boolean hasPartialStackRoom(List<ItemStack> inv, ItemStack incoming) {
        int limit = Math.min(36, inv.size());
        for (int i = 0; i < limit; i++) {
            ItemStack st = inv.get(i);
            if (!st.isEmpty() && st.getCount() < st.getMaxStackSize() && ItemStack.isSameItemSameComponents(st, incoming)) {
                return true;
            }
        }
        return false;
    }

    private static boolean containerHasPartialRoom(AbstractContainerMenu menu, int containerSlots, ItemStack incoming) {
        for (int i = 0; i < containerSlots && i < menu.slots.size(); i++) {
            ItemStack st = menu.slots.get(i).getItem();
            if (!st.isEmpty() && st.getCount() < st.getMaxStackSize() && ItemStack.isSameItemSameComponents(st, incoming)) {
                return true;
            }
        }
        return false;
    }

    private static int getContainerSlotCount(AbstractContainerMenu menu) {
        if (menu instanceof ChestMenu chest) {
            return chest.getRowCount() * 9;
        }
        if (menu instanceof ShulkerBoxMenu) {
            return 27;
        }
        return Math.max(0, menu.slots.size() - 36);
    }

    private static boolean hasEmptyContainerSlot(AbstractContainerMenu menu, int containerSlots) {
        for (int i = 0; i < containerSlots && i < menu.slots.size(); i++) {
            if (menu.slots.get(i).getItem().isEmpty()) {
                return true;
            }
        }
        return false;
    }

    private static int inventoryIndexToMenuSlot(int invIndex, int containerSlots) {
        // Player inventory slots in container menus: 9..35 come first, then hotbar 0..8.
        if (invIndex >= 9) {
            return containerSlots + (invIndex - 9);
        }
        return containerSlots + 27 + invIndex;
    }
}
