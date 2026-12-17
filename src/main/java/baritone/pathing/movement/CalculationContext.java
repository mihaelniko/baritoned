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

package baritone.pathing.movement;

import baritone.Baritone;
import baritone.api.IBaritone;
import baritone.api.pathing.movement.ActionCosts;
import baritone.cache.WorldData;
import baritone.pathing.calc.SearchCachePool;
import baritone.pathing.precompute.PrecomputedData;
import baritone.utils.BlockStateInterface;
import baritone.utils.ToolSet;
import baritone.utils.pathing.BetterWorldBorder;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.*;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static baritone.api.pathing.movement.ActionCosts.COST_INF;

/**
 * @author Brady
 * @since 8/7/2018
 */
public class CalculationContext {

    private static ItemStack stackBucketWater;

    private static ItemStack getStackBucketWater() {
        if (stackBucketWater == null) {
            stackBucketWater = new ItemStack(Items.WATER_BUCKET);
        }
        return stackBucketWater;
    }

    public final boolean safeForThreadedUse;
    public final IBaritone baritone;
    public final Level world;
    public final WorldData worldData;
    public final BlockStateInterface bsi;
    public final ToolSet toolSet;
    public final boolean hasWaterBucket;
    public final boolean hasThrowaway;
    public final boolean canSprint;
    protected final double placeBlockCost; // protected because you should call the function instead
    public final boolean allowBreak;
    public final List<Block> allowBreakAnyway;
    public final boolean allowParkour;
    public final boolean allowParkourPlace;
    public final boolean allowJumpAtBuildLimit;
    public final boolean allowParkourAscend;
    public final boolean assumeWalkOnWater;
    public boolean allowFallIntoLava;
    public final int frostWalker;
    public final boolean allowDiagonalDescend;
    public final boolean allowDiagonalAscend;
    public boolean allowDownward;
    public int minFallHeight;
    public int maxFallHeightNoWater;
    public final int maxFallHeightBucket;
    public double waterWalkSpeed;
    public final double breakBlockAdditionalCost;
    public double backtrackCostFavoringCoefficient;
    public double jumpPenalty;
    public double walkOnWaterOnePenalty;
    public final boolean allowWalkOnMagmaBlocks;
    public final BetterWorldBorder worldBorder;
    // world.dimensionType() goes through a Holder and we were calling it twice per block. per block!
    public final int minY;
    public final int maxY;

    // Unified MC 26.3 entity-attribute snapshot & modern traversal settings
    public final PlayerAttributesSnapshot attributes;
    public final boolean useEntityAttributes;
    public final boolean allowTrapdoors;
    public final boolean allowScaffolding;
    public final boolean allowBubbleColumns;
    public final boolean allowUnderwaterSwimming;
    public final boolean allowCrawling;
    public final boolean allowDiagonalParkour;
    public final boolean allowDescendingParkour;
    public final boolean allowMultiMlg;
    public final int maxFallHeightHayBale;
    public MlgStrategy bestMlgStrategy;
    public final boolean canUseWindCharge;
    public final int windChargeMaxClimbHeight;
    public final int windChargeMaxGap;
    public final double windChargeActionPenalty;
    public final double crawlOneBlockCost;
    public final double underwaterOxygenPenalty;
    public final boolean allowPlaceInFluidsSource;
    public final boolean allowPlaceInFluidsFlow;
    public final boolean avoidUpdatingFallingBlocks;
    public final boolean strictLiquidCheck;
    public final boolean assumeStep;
    public final double effectiveStepHeight;
    public final boolean canStepFullBlock;
    public final double blockReachDistance;
    public final double walkOneBlockCost;
    public final double sprintOneBlockCost;
    public final double sprintMultiplier;
    public final double sneakOneBlockCost;
    public final double soulSandWalkCost;
    public final double swimOneBlockCost;
    public final double walkOffBlockCost;
    public final double centerAfterFallCost;
    private final double[] fallCostTable;

    public final PrecomputedData precomputedData;

    // memo for getMiningDurationTicks by position
    // the block under you gets its break cost worked out by four descends, a downward, and then all your neighbours' descends
    // and every one of those reads five more blocks for avoidBreaking. the answer doesn't change mid search so just remember it
    // two of everything because includeFalling is part of the question
    // only exists while a search has claimed it, see claimSearchCaches
    public static final int MINING_CACHE_BITS = 16;
    long[] miningKeys;
    long[] miningKeysFalling;
    double[] miningVals;
    double[] miningValsFalling;
    Thread miningOwner;

    public CalculationContext(IBaritone baritone) {
        this(baritone, false);
    }

    public CalculationContext(IBaritone baritone, boolean forUseOnAnotherThread) {
        this(
                baritone,
                forUseOnAnotherThread,
                Baritone.settings().allowPlace.value && ((Baritone) baritone).getInventoryBehavior().hasGenericThrowaway()
        );
    }

    /**
     * Builds a {@link CalculationContext} with throwaway block placement explicitly disabled,
     * preventing temporary gathering phases from spending freshly gathered crafting blocks
     * (e.g. cobblestone, stone, dirt, netherrack) as pathing scaffolding.
     */
    public static CalculationContext withoutThrowaway(IBaritone baritone, boolean forUseOnAnotherThread) {
        return new CalculationContext(baritone, forUseOnAnotherThread, false);
    }

    private CalculationContext(IBaritone baritone, boolean forUseOnAnotherThread, boolean hasThrowaway) {
        this(
                baritone,
                forUseOnAnotherThread,
                baritone.getPlayerContext().world(),
                (WorldData) baritone.getPlayerContext().worldData(),
                new BlockStateInterface(baritone.getPlayerContext(), forUseOnAnotherThread),
                new ToolSet(baritone.getPlayerContext().player()),
                hasThrowaway,
                Baritone.settings().allowWaterBucketFall.value
                        && hasWaterBucketInHotbar(baritone.getPlayerContext().player())
                        && !PlayerAttributesSnapshot.doesWaterEvaporate(baritone.getPlayerContext().world()),
                Baritone.settings().allowSprint.value && baritone.getPlayerContext().player().getFoodData().getFoodLevel() > 6,
                frostWalkerLevel(baritone.getPlayerContext().player()),
                waterSpeedMultiplier(baritone.getPlayerContext().player()),
                PlayerAttributesSnapshot.fromPlayer(baritone.getPlayerContext().player(), baritone.getPlayerContext().world()),
                MlgHelper.findBestStrategy(
                        baritone.getPlayerContext().player(),
                        Baritone.settings().allowWaterBucketFall.value,
                        Baritone.settings().allowMultiMlg.value,
                        PlayerAttributesSnapshot.doesWaterEvaporate(baritone.getPlayerContext().world())
                ),
                Baritone.settings().allowWindCharge.value
                        && WindChargePhysics.hasUsableWindCharge(
                        baritone.getPlayerContext().player(),
                        Baritone.settings().windChargeMinReserve.value
                )
        );
    }

    private static boolean hasWaterBucketInHotbar(LocalPlayer player) {
        if (player == null) {
            return false;
        }
        Inventory inv = player.getInventory();
        for (int i = 0; i < 9; i++) {
            if (inv.getItem(i).is(Items.WATER_BUCKET)) {
                return true;
            }
        }
        return player.getOffhandItem().is(Items.WATER_BUCKET);
    }

    // everything that needs a player or a world comes in as a parameter so you can build one of these with no game running
    // all the settings get snapshotted in here so nobody can accidentally read them differently
    protected CalculationContext(IBaritone baritone, boolean forUseOnAnotherThread, Level world, WorldData worldData, BlockStateInterface bsi, ToolSet toolSet, boolean hasThrowaway, boolean hasWaterBucket, boolean canSprint, int frostWalker, float waterSpeedMultiplier) {
        this(
                baritone,
                forUseOnAnotherThread,
                world,
                worldData,
                bsi,
                toolSet,
                hasThrowaway,
                hasWaterBucket,
                canSprint,
                frostWalker,
                waterSpeedMultiplier,
                PlayerAttributesSnapshot.DEFAULT.toBuilder().waterMovementEfficiency(waterSpeedMultiplier).build(),
                hasWaterBucket ? MlgStrategy.WATER_BUCKET : null
        );
    }

    protected CalculationContext(IBaritone baritone, boolean forUseOnAnotherThread, Level world, WorldData worldData, BlockStateInterface bsi, ToolSet toolSet, boolean hasThrowaway, boolean hasWaterBucket, boolean canSprint, int frostWalker, float waterSpeedMultiplier, PlayerAttributesSnapshot attributesSnapshot) {
        this(
                baritone,
                forUseOnAnotherThread,
                world,
                worldData,
                bsi,
                toolSet,
                hasThrowaway,
                hasWaterBucket,
                canSprint,
                frostWalker,
                waterSpeedMultiplier,
                attributesSnapshot,
                hasWaterBucket && (attributesSnapshot == null || !attributesSnapshot.waterEvaporates) ? MlgStrategy.WATER_BUCKET : null
        );
    }

    protected CalculationContext(IBaritone baritone, boolean forUseOnAnotherThread, Level world, WorldData worldData, BlockStateInterface bsi, ToolSet toolSet, boolean hasThrowaway, boolean hasWaterBucket, boolean canSprint, int frostWalker, float waterSpeedMultiplier, PlayerAttributesSnapshot attributesSnapshot, MlgStrategy mlgStrategy) {
        this(
                baritone,
                forUseOnAnotherThread,
                world,
                worldData,
                bsi,
                toolSet,
                hasThrowaway,
                hasWaterBucket,
                canSprint,
                frostWalker,
                waterSpeedMultiplier,
                attributesSnapshot,
                mlgStrategy,
                Baritone.settings().allowWindCharge.value
        );
    }

    protected CalculationContext(IBaritone baritone, boolean forUseOnAnotherThread, Level world, WorldData worldData, BlockStateInterface bsi, ToolSet toolSet, boolean hasThrowaway, boolean hasWaterBucket, boolean canSprint, int frostWalker, float waterSpeedMultiplier, PlayerAttributesSnapshot attributesSnapshot, MlgStrategy mlgStrategy, boolean hasUsableWindCharge) {
        this.precomputedData = PrecomputedData.forCurrentSettings();
        this.safeForThreadedUse = forUseOnAnotherThread;
        this.baritone = baritone;
        this.world = world;
        this.worldData = worldData;
        this.bsi = bsi;
        this.toolSet = toolSet;
        this.hasThrowaway = hasThrowaway;
        this.hasWaterBucket = hasWaterBucket;
        this.canSprint = canSprint;
        this.minY = bsi.minY;
        this.maxY = bsi.maxY;
        this.placeBlockCost = Baritone.settings().blockPlacementPenalty.value;
        this.allowBreak = Baritone.settings().allowBreak.value;
        this.allowBreakAnyway = new ArrayList<>(Baritone.settings().allowBreakAnyway.value);
        this.allowParkour = Baritone.settings().allowParkour.value;
        this.allowParkourPlace = Baritone.settings().allowParkourPlace.value;
        this.allowJumpAtBuildLimit = Baritone.settings().allowJumpAtBuildLimit.value;
        this.allowParkourAscend = Baritone.settings().allowParkourAscend.value;
        this.assumeWalkOnWater = Baritone.settings().assumeWalkOnWater.value;
        this.allowFallIntoLava = false; // Super secret internal setting for ElytraBehavior
        this.frostWalker = frostWalker;
        this.allowDiagonalDescend = Baritone.settings().allowDiagonalDescend.value;
        this.allowDiagonalAscend = Baritone.settings().allowDiagonalAscend.value;
        this.allowDownward = Baritone.settings().allowDownward.value;
        this.minFallHeight = 3; // Minimum fall height used by MovementFall
        this.useEntityAttributes = Baritone.settings().useEntityAttributes.value;
        this.attributes = attributesSnapshot != null ? attributesSnapshot : PlayerAttributesSnapshot.DEFAULT;
        this.allowTrapdoors = Baritone.settings().allowTrapdoors.value;
        this.allowScaffolding = Baritone.settings().allowScaffolding.value;
        this.allowBubbleColumns = Baritone.settings().allowBubbleColumns.value;
        this.allowUnderwaterSwimming = Baritone.settings().allowUnderwaterSwimming.value;
        this.allowCrawling = Baritone.settings().allowCrawling.value;
        this.allowDiagonalParkour = Baritone.settings().allowDiagonalParkour.value;
        this.allowDescendingParkour = Baritone.settings().allowDescendingParkour.value;
        this.allowMultiMlg = Baritone.settings().allowMultiMlg.value;
        this.maxFallHeightHayBale = Baritone.settings().maxFallHeightHayBale.value;
        this.bestMlgStrategy = MlgHelper.isStrategyEnabled(
                mlgStrategy,
                Baritone.settings().allowWaterBucketFall.value || hasWaterBucket,
                this.allowMultiMlg,
                this.attributes.waterEvaporates
        ) ? mlgStrategy : null;
        this.canUseWindCharge = Baritone.settings().allowWindCharge.value && hasUsableWindCharge;
        this.windChargeMaxClimbHeight = WindChargePhysics.clampClimbCap(Baritone.settings().windChargeMaxClimbHeight.value);
        this.windChargeMaxGap = WindChargePhysics.clampGapCap(Baritone.settings().windChargeMaxGap.value);
        this.windChargeActionPenalty = Math.max(0.0, Baritone.settings().windChargeActionPenalty.value);
        this.allowPlaceInFluidsSource = Baritone.settings().allowPlaceInFluidsSource.value;
        this.allowPlaceInFluidsFlow = Baritone.settings().allowPlaceInFluidsFlow.value;
        this.avoidUpdatingFallingBlocks = Baritone.settings().avoidUpdatingFallingBlocks.value;
        this.strictLiquidCheck = Baritone.settings().strictLiquidCheck.value;
        this.assumeStep = Baritone.settings().assumeStep.value;

        int configuredMaxFallNoWater = Baritone.settings().maxFallHeightNoWater.value;
        this.maxFallHeightNoWater = this.useEntityAttributes
                ? this.attributes.computeEffectiveMaxFallHeightNoWater(configuredMaxFallNoWater)
                : configuredMaxFallNoWater;
        this.maxFallHeightBucket = Baritone.settings().maxFallHeightBucket.value;

        double stepAttr = this.useEntityAttributes ? this.attributes.stepHeight : PlayerAttributesSnapshot.DEFAULT_STEP_HEIGHT;
        this.effectiveStepHeight = this.assumeStep ? Math.max(1.0, stepAttr) : stepAttr;
        this.canStepFullBlock = this.effectiveStepHeight >= 1.0 - 1e-6;
        this.blockReachDistance = this.useEntityAttributes
                ? this.attributes.blockInteractionRange
                : Baritone.settings().blockReachDistance.value;

        double heuristicFloor = Math.max(0.5, Baritone.settings().costHeuristic.value);
        if (this.useEntityAttributes && Math.abs(this.attributes.movementSpeed - PlayerAttributesSnapshot.DEFAULT_MOVEMENT_SPEED) > 1e-6) {
            double speedRatio = Mth.clamp(this.attributes.movementSpeed / PlayerAttributesSnapshot.DEFAULT_MOVEMENT_SPEED, 0.2, 4.0);
            this.walkOneBlockCost = Math.max(heuristicFloor, ActionCosts.WALK_ONE_BLOCK_COST / speedRatio);
            this.sprintOneBlockCost = Math.max(heuristicFloor, ActionCosts.SPRINT_ONE_BLOCK_COST / speedRatio);
            this.sprintMultiplier = this.sprintOneBlockCost / this.walkOneBlockCost;
            this.walkOffBlockCost = this.walkOneBlockCost * 0.8;
            this.centerAfterFallCost = this.walkOneBlockCost - this.walkOffBlockCost;
        } else {
            this.walkOneBlockCost = ActionCosts.WALK_ONE_BLOCK_COST;
            this.sprintOneBlockCost = ActionCosts.SPRINT_ONE_BLOCK_COST;
            this.sprintMultiplier = ActionCosts.SPRINT_MULTIPLIER;
            this.walkOffBlockCost = ActionCosts.WALK_OFF_BLOCK_COST;
            this.centerAfterFallCost = ActionCosts.CENTER_AFTER_FALL_COST;
        }

        if (this.useEntityAttributes && Math.abs(this.attributes.sneakingSpeed - PlayerAttributesSnapshot.DEFAULT_SNEAKING_SPEED) > 1e-6) {
            double sneakRatio = Mth.clamp(this.attributes.sneakingSpeed / PlayerAttributesSnapshot.DEFAULT_SNEAKING_SPEED, 0.2, 3.0);
            this.sneakOneBlockCost = Math.max(this.walkOneBlockCost, ActionCosts.SNEAK_ONE_BLOCK_COST / sneakRatio);
        } else {
            this.sneakOneBlockCost = ActionCosts.SNEAK_ONE_BLOCK_COST;
        }
        this.crawlOneBlockCost = this.sneakOneBlockCost;
        this.underwaterOxygenPenalty = (this.useEntityAttributes && this.attributes.hasWaterBreathing)
                ? 0.0
                : 0.75 / (1.0 + (this.useEntityAttributes ? this.attributes.oxygenBonus : 0.0));

        if (this.useEntityAttributes && this.attributes.movementEfficiency > 1e-6) {
            // MC 26.3 LivingEntity.getBlockSpeedFactor(): Mth.lerp(MOVEMENT_EFFICIENCY, 0.4, 1.0)
            double soulFactor = 0.4 + 0.6 * Mth.clamp(this.attributes.movementEfficiency, 0.0, 1.0);
            double slowPenaltyRatio = (1.0 - soulFactor) / 0.6; // 1.0 at eff=0, 0.0 at eff=1
            this.soulSandWalkCost = this.walkOneBlockCost * (1.0 + slowPenaltyRatio);
        } else {
            this.soulSandWalkCost = this.walkOneBlockCost * 2.0; // exact match to WALK_ONE_OVER_SOUL_SAND_COST at default
        }

        float effWaterMult = this.useEntityAttributes
                ? Math.max(waterSpeedMultiplier, this.attributes.waterMovementEfficiency)
                : waterSpeedMultiplier;
        double baseSwimCost = ActionCosts.SWIM_ONE_BLOCK_COST;
        if (this.useEntityAttributes && this.attributes.hasDolphinsGrace) {
            baseSwimCost = Math.max(heuristicFloor, ActionCosts.SWIM_ONE_BLOCK_COST * 0.55);
        }
        this.swimOneBlockCost = baseSwimCost;

        double waterSpeed = ActionCosts.WALK_ONE_IN_WATER_COST * (1 - effWaterMult) + this.walkOneBlockCost * effWaterMult;
        if (Baritone.settings().allowSwimming.value && this.canSprint) {
            // sprint swimming beats wading on the bottom, unless depth strider is good enough to flip that
            waterSpeed = Math.min(waterSpeed, this.swimOneBlockCost);
        }
        if (this.useEntityAttributes && this.attributes.hasDolphinsGrace) {
            waterSpeed = Math.min(waterSpeed, this.swimOneBlockCost);
        }
        this.waterWalkSpeed = Math.max(heuristicFloor, waterSpeed);
        this.fallCostTable = this.useEntityAttributes
                ? this.attributes.computeFallCostTable(Math.max(256, (this.maxY - this.minY) + 16))
                : ActionCosts.FALL_N_BLOCKS_COST;
        this.breakBlockAdditionalCost = Baritone.settings().blockBreakAdditionalPenalty.value;
        this.backtrackCostFavoringCoefficient = Baritone.settings().backtrackCostFavoringCoefficient.value;
        this.jumpPenalty = Baritone.settings().jumpPenalty.value;
        this.walkOnWaterOnePenalty = Baritone.settings().walkOnWaterOnePenalty.value;
        this.allowWalkOnMagmaBlocks = Baritone.settings().allowWalkOnMagmaBlocks.value;
        // why cache these things here, why not let the movements just get directly from settings?
        // because if some movements are calculated one way and others are calculated another way,
        // then you get a wildly inconsistent path that isn't optimal for either scenario.
        this.worldBorder = bsi.worldBorder;
    }

    public double fallCost(int height) {
        if (height <= 0) {
            return 0.0;
        }
        if (height < fallCostTable.length) {
            return fallCostTable[height];
        }
        return fallCostTable[fallCostTable.length - 1] + (height - (fallCostTable.length - 1)) * 0.3;
    }

    private static int frostWalkerLevel(LocalPlayer player) {
        // todo: technically there can now be datapack enchants that replace blocks with any other at any range
        int frostWalkerLevel = 0;
        for (EquipmentSlot slot : EquipmentSlot.values()) {
            ItemEnchantments itemEnchantments = player.getItemBySlot(slot).getEnchantments();
            for (Holder<Enchantment> enchant : itemEnchantments.keySet()) {
                if (enchant.is(Enchantments.FROST_WALKER) && enchant.value().matchingSlot(slot)) {
                    frostWalkerLevel = Math.max(frostWalkerLevel, itemEnchantments.getLevel(enchant));
                }
            }
        }
        return frostWalkerLevel;
    }

    private static float waterSpeedMultiplier(LocalPlayer player) {
        return Mth.clamp((float) player.getAttributeValue(Attributes.WATER_MOVEMENT_EFFICIENCY), 0.0f, 1.0f);
    }

    // the memo and the bsi's block cache used to be allocated in the constructor. that's 2.8mb, and PathingBehavior
    // builds one of these every tick whether it paths or not, so it was 50mb/s of garbage for contexts that ask three
    // questions and die. now the search that actually wants them makes them, and drops them when it's done
    // it's also the only thread allowed to touch them. PathExecutor checks costs with this same context on the main thread,
    // and two threads scribbling on one open addressed table is how you get the key from one block and the value from another
    public synchronized void claimSearchCaches() {
        if (miningOwner != null) {
            return; // somebody else is searching with this context. they keep it, we go without
        }
        miningKeys = newMiningKeys();
        miningKeysFalling = newMiningKeys();
        miningVals = new double[1 << MINING_CACHE_BITS];
        miningValsFalling = new double[1 << MINING_CACHE_BITS];
        miningOwner = Thread.currentThread();
        bsi.claimCache();
    }

    public synchronized void claimSearchCaches(SearchCachePool.SearchBuffers buffers) {
        if (miningOwner != null) {
            return;
        }
        miningKeys = buffers.miningKeys;
        miningKeysFalling = buffers.miningKeysFalling;
        miningVals = buffers.miningVals;
        miningValsFalling = buffers.miningValsFalling;
        miningOwner = Thread.currentThread();
        bsi.claimCache(buffers.bsiKeys, buffers.bsiVals);
    }

    public synchronized void releaseSearchCaches() {
        if (miningOwner != Thread.currentThread()) {
            return;
        }
        miningOwner = null;
        miningKeys = null;
        miningKeysFalling = null;
        miningVals = null;
        miningValsFalling = null;
        bsi.releaseCache();
    }

    private static long[] newMiningKeys() {
        long[] keys = new long[1 << MINING_CACHE_BITS];
        // -1 is the "nothing here" key, see getMiningDurationTicks for why that's safe
        Arrays.fill(keys, -1L);
        return keys;
    }

    public final IBaritone getBaritone() {
        return baritone;
    }

    public BlockState get(int x, int y, int z) {
        return bsi.get0(x, y, z); // laughs maniacally
    }

    public boolean isLoaded(int x, int z) {
        return bsi.isLoaded(x, z);
    }

    public BlockState get(BlockPos pos) {
        return get(pos.getX(), pos.getY(), pos.getZ());
    }

    public Block getBlock(int x, int y, int z) {
        return get(x, y, z).getBlock();
    }

    public double costOfPlacingAt(int x, int y, int z, BlockState current) {
        if (!hasThrowaway) { // only true if allowPlace is true, see constructor
            return COST_INF;
        }
        if (isPossiblyProtected(x, y, z)) {
            return COST_INF;
        }
        if (!worldBorder.canPlaceAt(x, z)) {
            return COST_INF;
        }
        if (!allowPlaceInFluidsSource && current.getFluidState().isSource()) {
            return COST_INF;
        }
        if (!allowPlaceInFluidsFlow && !current.getFluidState().isEmpty() && !current.getFluidState().isSource()) {
            return COST_INF;
        }
        return placeBlockCost;
    }

    public double breakCostMultiplierAt(int x, int y, int z, BlockState current) {
        if (!allowBreak && !allowBreakAnyway.contains(current.getBlock())) {
            return COST_INF;
        }
        if (isPossiblyProtected(x, y, z)) {
            return COST_INF;
        }
        return 1;
    }

    /**
     * Optional per-floor extra movement cost hook for specialized calculation contexts (e.g.
     * discouraging walking across tree canopies or wading into water during surface roaming or
     * combat retreat). Returns {@code 0.0} by default for zero overhead on standard pathing.
     */
    public double additionalWalkOnCost(int x, int y, int z, BlockState floor) {
        return 0.0;
    }

    public double placeBucketCost() {
        return placeBlockCost; // shrug
    }

    public boolean isPossiblyProtected(int x, int y, int z) {
        // TODO more protection logic here; see #220
        return false;
    }
}
