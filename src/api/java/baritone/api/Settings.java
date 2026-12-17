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

package baritone.api;

import baritone.api.utils.Helper;
import baritone.api.utils.NotificationHelper;
import baritone.api.utils.SettingsUtil;
import baritone.api.utils.TypeUtils;
import baritone.api.utils.gui.BaritoneToast;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.chat.GuiMessageTag;
import net.minecraft.core.Vec3i;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.awt.*;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.lang.reflect.Field;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.List;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Baritone's settings. Settings apply to all Baritone instances.
 *
 * @author leijurv
 */
public final class Settings {
    private static final Logger LOGGER = LoggerFactory.getLogger("Baritone");

    /**
     * Allow Baritone to break blocks
     */
    public final Setting<Boolean> allowBreak = new Setting<>(true);

    /**
     * Blocks that baritone will be allowed to break even with allowBreak set to false
     */
    public final Setting<List<Block>> allowBreakAnyway = new Setting<>(new ArrayList<>());

    /**
     * Allow Baritone to sprint
     */
    public final Setting<Boolean> allowSprint = new Setting<>(true);

    /**
     * Allow Baritone to place blocks
     */
    public final Setting<Boolean> allowPlace = new Setting<>(true);

    /**
     * Allow Baritone to place blocks in fluid source blocks
     */
    public final Setting<Boolean> allowPlaceInFluidsSource = new Setting<>(true);

    /**
     * Allow Baritone to place blocks in flowing fluid
     */
    public final Setting<Boolean> allowPlaceInFluidsFlow = new Setting<>(true);

    /**
     * Allow Baritone to move items in your inventory to your hotbar
     */
    public final Setting<Boolean> allowInventory = new Setting<>(false);

    /**
     * Wait this many ticks between InventoryBehavior moving inventory items
     */
    public final Setting<Integer> ticksBetweenInventoryMoves = new Setting<>(1);

    /**
     * Come to a halt before doing any inventory moves. Intended for anticheat such as 2b2t
     */
    public final Setting<Boolean> inventoryMoveOnlyIfStationary = new Setting<>(false);

    /**
     * Disable baritone's auto-tool at runtime, but still assume that another mod will provide auto tool functionality
     * <p>
     * Specifically, path calculation will still assume that an auto tool will run at execution time, even though
     * Baritone itself will not do that.
     */
    public final Setting<Boolean> assumeExternalAutoTool = new Setting<>(false);

    /**
     * Automatically select the best available tool
     */
    public final Setting<Boolean> autoTool = new Setting<>(true);

    /**
     * It doesn't actually take twenty ticks to place a block, this cost is so high
     * because we want to generally conserve blocks which might be limited.
     * <p>
     * Decrease to make Baritone more often consider paths that would require placing blocks
     */
    public final Setting<Double> blockPlacementPenalty = new Setting<>(20D);

    /**
     * This is just a tiebreaker to make it less likely to break blocks if it can avoid it.
     * For example, fire has a break cost of 0, this makes it nonzero, so all else being equal
     * it will take an otherwise equivalent route that doesn't require it to put out fire.
     */
    public final Setting<Double> blockBreakAdditionalPenalty = new Setting<>(2D);

    /**
     * Additional penalty for hitting the space bar (ascend, diagonal ascend, pillar, or parkour) because it uses hunger
     */
    public final Setting<Double> jumpPenalty = new Setting<>(2D);

    /**
     * Walking on water uses up hunger really quick, so penalize it
     */
    public final Setting<Double> walkOnWaterOnePenalty = new Setting<>(3D);

    /**
     * Don't allow breaking blocks next to liquids.
     * <p>
     * Enable if you have mods adding custom fluid physics.
     */
    public final Setting<Boolean> strictLiquidCheck = new Setting<>(false);

    /**
     * Allow Baritone to fall arbitrary distances and place a water bucket beneath it.
     * Reliability: questionable.
     */
    public final Setting<Boolean> allowWaterBucketFall = new Setting<>(true);

    /**
     * Allow Baritone to assume it can walk on still water just like any other block.
     * This functionality is assumed to be provided by a separate library that might have imported Baritone.
     * <p>
     * Note: This will prevent some usage of the frostwalker enchantment, like pillaring up from water.
     */
    public final Setting<Boolean> assumeWalkOnWater = new Setting<>(false);

    /**
     * If you have Fire Resistance and Jesus then I guess you could turn this on lol
     */
    public final Setting<Boolean> assumeWalkOnLava = new Setting<>(false);

    /**
     * Assume step functionality; don't jump on an Ascend.
     */
    public final Setting<Boolean> assumeStep = new Setting<>(false);

    /**
     * Assume safe walk functionality; don't sneak on a backplace traverse.
     * <p>
     * Warning: if you do something janky like sneak-backplace from an ender chest, if this is true
     * it won't sneak right click, it'll just right click, which means it'll open the chest instead of placing
     * against it. That's why this defaults to off.
     */
    public final Setting<Boolean> assumeSafeWalk = new Setting<>(false);

    /**
     * If true, parkour is allowed to make jumps when standing on blocks at the maximum height, so player feet is y=256
     * <p>
     * Defaults to false because this fails on constantiam. Please let me know if this is ever disabled. Please.
     */
    public final Setting<Boolean> allowJumpAtBuildLimit = new Setting<>(false);

    /**
     * Just here so mods that use the API don't break. Does nothing.
     */
    @Deprecated
    @JavaOnly
    public final Setting<Boolean> allowJumpAt256 = new Setting<>(false);

    /**
     * This should be monetized it's so good
     * <p>
     * Defaults to true, but only actually takes effect if allowParkour is also true
     */
    public final Setting<Boolean> allowParkourAscend = new Setting<>(true);

    /**
     * Allow descending diagonally
     * <p>
     * Safer than allowParkour yet still slightly unsafe, can make contact with unchecked adjacent blocks, so it's unsafe in the nether.
     * <p>
     * For a generic "take some risks" mode I'd turn on this one, parkour, and parkour place.
     */
    public final Setting<Boolean> allowDiagonalDescend = new Setting<>(false);

    /**
     * Allow diagonal ascending
     * <p>
     * Actually pretty safe, much safer than diagonal descend tbh
     */
    public final Setting<Boolean> allowDiagonalAscend = new Setting<>(false);

    /**
     * Allow mining the block directly beneath its feet
     * <p>
     * Turn this off to force it to make more staircases and less shafts
     */
    public final Setting<Boolean> allowDownward = new Setting<>(true);

    /**
     * Blocks that Baritone is allowed to place (as throwaway, for sneak bridging, pillaring, etc.)
     */
    public final Setting<List<Item>> acceptableThrowawayItems = new Setting<>(new ArrayList<>(Arrays.asList(
            Blocks.DIRT.asItem(),
            Blocks.COBBLESTONE.asItem(),
            Blocks.NETHERRACK.asItem(),
            Blocks.STONE.asItem()
    )));

    /**
     * Blocks that Baritone will attempt to avoid (Used in avoidance)
     */
    public final Setting<List<Block>> blocksToAvoid = new Setting<>(new ArrayList<>(List.of(
            Blocks.TRIPWIRE
    )));

    /**
     * Blocks that Baritone is not allowed to break
     */
    public final Setting<List<Block>> blocksToDisallowBreaking = new Setting<>(new ArrayList<>(
            // Leave Empty by Default
    ));

    /**
     * blocks that baritone shouldn't break, but can if it needs to.
     */
    public final Setting<List<Block>> blocksToAvoidBreaking = new Setting<>(new ArrayList<>(Arrays.asList( // TODO can this be a HashSet or ImmutableSet?
            Blocks.CRAFTING_TABLE,
            Blocks.FURNACE,
            Blocks.CHEST,
            Blocks.TRAPPED_CHEST
    )));

    /**
     * this multiplies the break speed, if set above 1 it's "encourage breaking" instead
     */
    public final Setting<Double> avoidBreakingMultiplier = new Setting<>(.1);

    /**
     * A list of blocks to be treated as if they're air.
     * <p>
     * If a schematic asks for air at a certain position, and that position currently contains a block on this list, it will be treated as correct.
     */
    public final Setting<List<Block>> buildIgnoreBlocks = new Setting<>(new ArrayList<>(Arrays.asList(

    )));

    /**
     * A list of blocks to be treated as correct.
     * <p>
     * If a schematic asks for any block on this list at a certain position, it will be treated as correct, regardless of what it currently is.
     */
    public final Setting<List<Block>> buildSkipBlocks = new Setting<>(new ArrayList<>(Arrays.asList(

    )));

    /**
     * A mapping of blocks to blocks treated as correct in their position
     * <p>
     * If a schematic asks for a block on this mapping, all blocks on the mapped list will be accepted at that location as well
     * <p>
     * Syntax same as {@link #buildSubstitutes}
     */
    public final Setting<Map<Block, List<Block>>> buildValidSubstitutes = new Setting<>(new HashMap<>());

    /**
     * A mapping of blocks to blocks to be built instead
     * <p>
     * If a schematic asks for a block on this mapping, Baritone will place the first placeable block in the mapped list
     * <p>
     * Usage Syntax:
     * <pre>
     *      sourceblockA->blockToSubstituteA1,blockToSubstituteA2,...blockToSubstituteAN,sourceBlockB->blockToSubstituteB1,blockToSubstituteB2,...blockToSubstituteBN,...sourceBlockX->blockToSubstituteX1,blockToSubstituteX2...blockToSubstituteXN
     * </pre>
     * Example:
     * <pre>
     *     stone->cobblestone,andesite,oak_planks->birch_planks,acacia_planks,glass
     * </pre>
     */
    public final Setting<Map<Block, List<Block>>> buildSubstitutes = new Setting<>(new HashMap<>());

    /**
     * A list of blocks to become air
     * <p>
     * If a schematic asks for a block on this list, only air will be accepted at that location (and nothing on buildIgnoreBlocks)
     */
    public final Setting<List<Block>> okIfAir = new Setting<>(new ArrayList<>(Arrays.asList(

    )));

    /**
     * If this is true, the builder will treat all non-air blocks as correct. It will only place new blocks.
     */
    public final Setting<Boolean> buildIgnoreExisting = new Setting<>(false);

    /**
     * If this is true, the builder will ignore directionality of certain blocks like glazed terracotta.
     */
    public final Setting<Boolean> buildIgnoreDirection = new Setting<>(false);

    /**
     * A list of names of block properties the builder will ignore.
     */
    public final Setting<List<String>> buildIgnoreProperties = new Setting<>(new ArrayList<>(Arrays.asList(
    )));

    /**
     * If this setting is true, Baritone will never break a block that is adjacent to an unsupported falling block.
     * <p>
     * I.E. it will never trigger cascading sand / gravel falls
     */
    public final Setting<Boolean> avoidUpdatingFallingBlocks = new Setting<>(true);

    /**
     * Enables some more advanced vine features. They're honestly just gimmicks and won't ever be needed in real
     * pathing scenarios. And they can cause Baritone to get trapped indefinitely in a strange scenario.
     * <p>
     * Almost never turn this on lol
     */
    public final Setting<Boolean> allowVines = new Setting<>(false);

    /**
     * Slab behavior is complicated, disable this for higher path reliability. Leave enabled if you have bottom slabs
     * everywhere in your base.
     */
    public final Setting<Boolean> allowWalkOnBottomSlab = new Setting<>(true);

    /**
     * You know what it is
     * <p>
     * But it's very unreliable and falls off when cornering like all the time so.
     * <p>
     * It also overshoots the landing pretty much always (making contact with the next block over), so be careful
     */
    public final Setting<Boolean> allowParkour = new Setting<>(false);

    /**
     * Actually pretty reliable.
     * <p>
     * Doesn't make it any more dangerous compared to just normal allowParkour th
     */
    public final Setting<Boolean> allowParkourPlace = new Setting<>(false);

    /**
     * For example, if you have Mining Fatigue or Haste, adjust the costs of breaking blocks accordingly.
     */
    public final Setting<Boolean> considerPotionEffects = new Setting<>(true);

    /**
     * Sprint and jump a block early on ascends wherever possible
     */
    public final Setting<Boolean> sprintAscends = new Setting<>(true);

    /**
     * Sprint jump in 1x2 corridors and whenever walking under a low ceiling, bonking our head on it.
     * <p>
     * The sprint jump speed boost applies before we hit the ceiling, making this faster than just sprinting.
     */
    public final Setting<Boolean> headHitters = new Setting<>(false);

    /**
     * Also sprint jump under low ceilings on flat diagonal movements when {@link #headHitters} is enabled.
     * Enabled by default. Disable this to limit head hitters to straight movements.
     */
    public final Setting<Boolean> headHittersDiagonal = new Setting<>(true);

    /**
     * Sprint jump along straight stretches of path, up single block steps and down small hills. Every jump is simulated
     * first and only happens if it lands back on the path without fall damage.
     */
    public final Setting<Boolean> sprintJumping = new Setting<>(false);

    /**
     * Also sprint jump along flat diagonal stretches of path when {@link #sprintJumping} is enabled.
     */
    public final Setting<Boolean> sprintJumpingDiagonals = new Setting<>(true);

    /**
     * If we overshoot a traverse and end up one block beyond the destination, mark it as successful anyway.
     * <p>
     * This helps with speed exceeding 20m/s
     */
    public final Setting<Boolean> overshootTraverse = new Setting<>(true);

    /**
     * When breaking blocks for a movement, wait until all falling blocks have settled before continuing
     */
    public final Setting<Boolean> pauseMiningForFallingBlocks = new Setting<>(true);

    /**
     * How many ticks between right clicks are allowed. Default in game is 4
     */
    public final Setting<Integer> rightClickSpeed = new Setting<>(4);

    /**
     * How many degrees to randomize the yaw every tick. Set to 0 to disable
     */
    public final Setting<Double> randomLooking113 = new Setting<>(2d);

    /**
     * Block reach distance
     */
    public final Setting<Float> blockReachDistance = new Setting<>(4.5f);

    /**
     * How many ticks between breaking a block and starting to break the next block. Default in game is 6 ticks.
     * Values under 1 will be clamped. The delay only applies to non-instant (1-tick) breaks.
     */
    public final Setting<Integer> blockBreakSpeed = new Setting<>(6);

    /**
     * How many degrees to randomize the pitch and yaw every tick. Set to 0 to disable
     */
    public final Setting<Double> randomLooking = new Setting<>(0.01d);

    /**
     * This is the big A* setting.
     * As long as your cost heuristic is an *underestimate*, it's guaranteed to find you the best path.
     * 3.5 is always an underestimate, even if you are sprinting.
     * If you're walking only (with allowSprint off) 4.6 is safe.
     * Any value below 3.5 is never worth it. It's just more computation to find the same path, guaranteed.
     * (specifically, it needs to be strictly slightly less than ActionCosts.WALK_ONE_BLOCK_COST, which is about 3.56)
     * <p>
     * Setting it at 3.57 or above with sprinting, or to 4.64 or above without sprinting, will result in
     * faster computation, at the cost of a suboptimal path. Any value above the walk / sprint cost will result
     * in it going straight at its goal, and not investigating alternatives, because the combined cost / heuristic
     * metric gets better and better with each block, instead of slightly worse.
     * <p>
     * Finding the optimal path is worth it, so it's the default.
     */
    public final Setting<Double> costHeuristic = new Setting<>(3.563);

    // a bunch of obscure internal A* settings that you probably don't want to change
    /**
     * The maximum number of times it will fetch outside loaded or cached chunks before assuming that
     * pathing has reached the end of the known area, and should therefore stop.
     */
    public final Setting<Integer> pathingMaxChunkBorderFetch = new Setting<>(50);

    /**
     * Set to 1.0 to effectively disable this feature
     *
     * @see <a href="https://github.com/cabaletta/baritone/issues/18">Issue #18</a>
     */
    public final Setting<Double> backtrackCostFavoringCoefficient = new Setting<>(0.5);

    /**
     * Toggle the following 4 settings
     * <p>
     * They have a noticeable performance impact, so they default off
     * <p>
     * Specifically, building up the avoidance map on the main thread before pathing starts actually takes a noticeable
     * amount of time, especially when there are a lot of mobs around, and your game jitters for like 200ms while doing so
     */
    public final Setting<Boolean> avoidance = new Setting<>(false);

    /**
     * Set to 1.0 to effectively disable this feature
     * <p>
     * Set below 1.0 to go out of your way to walk near mob spawners
     */
    public final Setting<Double> mobSpawnerAvoidanceCoefficient = new Setting<>(2.0);

    /**
     * Distance to avoid mob spawners.
     */
    public final Setting<Integer> mobSpawnerAvoidanceRadius = new Setting<>(16);

    /**
     * Set to 1.0 to effectively disable this feature
     * <p>
     * Set below 1.0 to go out of your way to walk near mobs
     */
    public final Setting<Double> mobAvoidanceCoefficient = new Setting<>(1.5);

    /**
     * Distance to avoid mobs.
     */
    public final Setting<Integer> mobAvoidanceRadius = new Setting<>(8);

    /**
     * When running a goto towards a container block (chest, ender chest, furnace, etc),
     * right click and open it once you arrive.
     */
    public final Setting<Boolean> rightClickContainerOnArrival = new Setting<>(true);

    /**
     * When running a goto towards a nether portal block, walk all the way into the portal
     * instead of stopping one block before.
     */
    public final Setting<Boolean> enterPortal = new Setting<>(true);

    /**
     * Don't repropagate cost improvements below 0.01 ticks. They're all just floating point inaccuracies,
     * and there's no point.
     */
    public final Setting<Boolean> minimumImprovementRepropagation = new Setting<>(true);

    /**
     * After calculating a path (potentially through cached chunks), artificially cut it off to just the part that is
     * entirely within currently loaded chunks. Improves path safety because cached chunks are heavily simplified.
     * <p>
     * This is much safer to leave off now, and makes pathing more efficient. More explanation in the issue.
     *
     * @see <a href="https://github.com/cabaletta/baritone/issues/114">Issue #114</a>
     */
    public final Setting<Boolean> cutoffAtLoadBoundary = new Setting<>(false);

    /**
     * If a movement's cost increases by more than this amount between calculation and execution (due to changes
     * in the environment / world), cancel and recalculate
     */
    public final Setting<Double> maxCostIncrease = new Setting<>(10D);

    /**
     * Stop 5 movements before anything that made the path COST_INF.
     * For example, if lava has spread across the path, don't walk right up to it then recalculate, it might
     * still be spreading lol
     */
    public final Setting<Integer> costVerificationLookahead = new Setting<>(5);

    /**
     * Static cutoff factor. 0.9 means cut off the last 10% of all paths, regardless of chunk load state
     */
    public final Setting<Double> pathCutoffFactor = new Setting<>(0.9);

    /**
     * Only apply static cutoff for paths of at least this length (in terms of number of movements)
     */
    public final Setting<Integer> pathCutoffMinimumLength = new Setting<>(30);

    /**
     * Start planning the next path once the remaining movements tick estimates sum up to less than this value
     */
    public final Setting<Integer> planningTickLookahead = new Setting<>(150);

    /**
     * Default size of the Long2ObjectOpenHashMap used in pathing
     */
    public final Setting<Integer> pathingMapDefaultSize = new Setting<>(1024);

    /**
     * Load factor coefficient for the Long2ObjectOpenHashMap used in pathing
     * <p>
     * Decrease for faster map operations, but higher memory usage
     */
    public final Setting<Float> pathingMapLoadFactor = new Setting<>(0.75f);

    /**
     * How far are you allowed to fall onto solid ground (without a water bucket)?
     * 3 won't deal any damage. But if you just want to get down the mountain quickly and you have
     * Feather Falling IV, you might set it a bit higher, like 4 or 5.
     */
    public final Setting<Integer> maxFallHeightNoWater = new Setting<>(3);

    /**
     * How far are you allowed to fall onto solid ground (with a water bucket)?
     * It's not that reliable, so I've set it below what would kill an unarmored player (23)
     */
    public final Setting<Integer> maxFallHeightBucket = new Setting<>(20);

    /**
     * Is it okay to sprint through a descend followed by a diagonal?
     * The player overshoots the landing, but not enough to fall off. And the diagonal ensures that there isn't
     * lava or anything that's !canWalkInto in that space, so it's technically safe, just a little sketchy.
     * <p>
     * Note: this is *not* related to the allowDiagonalDescend setting, that is a completely different thing.
     */
    public final Setting<Boolean> allowOvershootDiagonalDescend = new Setting<>(true);

    /**
     * If your goal is a GoalBlock in an unloaded chunk, assume it's far enough away that the Y coord
     * doesn't matter yet, and replace it with a GoalXZ to the same place before calculating a path.
     * Once a segment ends within chunk load range of the GoalBlock, it will go back to normal behavior
     * of considering the Y coord. The reasoning is that if your X and Z are 10,000 blocks away,
     * your Y coordinate's accuracy doesn't matter at all until you get much much closer.
     */
    public final Setting<Boolean> simplifyUnloadedYCoord = new Setting<>(true);

    /**
     * Whenever a block changes, repack the whole chunk that it's in
     */
    public final Setting<Boolean> repackOnAnyBlockChange = new Setting<>(true);

    /**
     * If a movement takes this many ticks more than its initial cost estimate, cancel it
     */
    public final Setting<Integer> movementTimeoutTicks = new Setting<>(100);

    /**
     * Pathing ends after this amount of time, but only if a path has been found
     * <p>
     * If no valid path (length above the minimum) has been found, pathing continues up until the failure timeout
     */
    public final Setting<Long> primaryTimeoutMS = new Setting<>(500L);

    /**
     * Pathing can never take longer than this, even if that means failing to find any path at all
     */
    public final Setting<Long> failureTimeoutMS = new Setting<>(2000L);

    /**
     * Planning ahead while executing a segment ends after this amount of time, but only if a path has been found
     * <p>
     * If no valid path (length above the minimum) has been found, pathing continues up until the failure timeout
     */
    public final Setting<Long> planAheadPrimaryTimeoutMS = new Setting<>(4000L);

    /**
     * Planning ahead while executing a segment can never take longer than this, even if that means failing to find any path at all
     */
    public final Setting<Long> planAheadFailureTimeoutMS = new Setting<>(5000L);

    /**
     * For debugging, consider nodes much much slower
     */
    public final Setting<Boolean> slowPath = new Setting<>(false);

    /**
     * Milliseconds between each node
     */
    public final Setting<Long> slowPathTimeDelayMS = new Setting<>(100L);

    /**
     * The alternative timeout number when slowPath is on
     */
    public final Setting<Long> slowPathTimeoutMS = new Setting<>(40000L);


    /**
     * allows baritone to save bed waypoints when interacting with beds
     */
    public final Setting<Boolean> doBedWaypoints = new Setting<>(true);

    /**
     * allows baritone to save death waypoints
     */
    public final Setting<Boolean> doDeathWaypoints = new Setting<>(true);

    /**
     * The big one. Download all chunks in simplified 2-bit format and save them for better very-long-distance pathing.
     */
    public final Setting<Boolean> chunkCaching = new Setting<>(true);

    /**
     * On save, delete from RAM any cached regions that are more than 1024 blocks away from the player
     * <p>
     * Temporarily disabled
     * <p>
     * Temporarily reenabled
     *
     * @see <a href="https://github.com/cabaletta/baritone/issues/248">Issue #248</a>
     */
    public final Setting<Boolean> pruneRegionsFromRAM = new Setting<>(true);

    /**
     * The chunk packer queue can never grow to larger than this, if it does, the oldest chunks are discarded
     * <p>
     * The newest chunks are kept, so that if you're moving in a straight line quickly then stop, your immediate render distance is still included
     */
    public final Setting<Integer> chunkPackerQueueMaxSize = new Setting<>(2000);

    /**
     * Fill in blocks behind you
     */
    public final Setting<Boolean> backfill = new Setting<>(false);

    /**
     * Shows popup message in the upper right corner, similarly to when you make an advancement
     */
    public final Setting<Boolean> logAsToast = new Setting<>(false);

    /**
     * Print all the debug messages to chat
     */
    public final Setting<Boolean> chatDebug = new Setting<>(false);

    /**
     * Allow chat based control of Baritone. Most likely should be disabled when Baritone is imported for use in
     * something else
     */
    public final Setting<Boolean> chatControl = new Setting<>(true);

    /**
     * Some clients like Impact try to force chatControl to off, so here's a second setting to do it anyway
     */
    public final Setting<Boolean> chatControlAnyway = new Setting<>(false);

    /**
     * Render the path
     */
    public final Setting<Boolean> renderPath = new Setting<>(true);

    /**
     * Render the path as a line instead of a frickin thingy
     */
    public final Setting<Boolean> renderPathAsLine = new Setting<>(false);

    /**
     * Render the goal
     */
    public final Setting<Boolean> renderGoal = new Setting<>(true);

    /**
     * Render the goal as a sick animated thingy instead of just a box
     * (also controls animation of GoalXZ if {@link #renderGoalXZBeacon} is enabled)
     */
    public final Setting<Boolean> renderGoalAnimated = new Setting<>(true);

    /**
     * Render selection boxes
     */
    public final Setting<Boolean> renderSelectionBoxes = new Setting<>(true);

    /**
     * Ignore depth when rendering the goal
     */
    public final Setting<Boolean> renderGoalIgnoreDepth = new Setting<>(true);

    /**
     * Renders X/Z type Goals as a no-depth beacon beam instead of the full-height goal box.
     */
    public final Setting<Boolean> renderGoalXZBeacon = new Setting<>(false);

    /**
     * Ignore depth when rendering the selection boxes (to break, to place, to walk into)
     */
    public final Setting<Boolean> renderSelectionBoxesIgnoreDepth = new Setting<>(true);

    /**
     * Ignore depth when rendering the path
     */
    public final Setting<Boolean> renderPathIgnoreDepth = new Setting<>(true);

    /**
     * Line width of the path when rendered, in pixels
     */
    public final Setting<Float> pathRenderLineWidthPixels = new Setting<>(5F);

    /**
     * Line width of the goal when rendered, in pixels
     */
    public final Setting<Float> goalRenderLineWidthPixels = new Setting<>(3F);

    /**
     * Start fading out the path at 20 movements ahead, and stop rendering it entirely 30 movements ahead.
     * Improves FPS.
     */
    public final Setting<Boolean> fadePath = new Setting<>(false);

    /**
     * Move without having to force the client-sided rotations
     */
    public final Setting<Boolean> freeLook = new Setting<>(true);

    /**
     * Break and place blocks without having to force the client-sided rotations. Requires {@link #freeLook}.
     */
    public final Setting<Boolean> blockFreeLook = new Setting<>(false);

    /**
     * Automatically elytra fly without having to force the client-sided rotations.
     */
    public final Setting<Boolean> elytraFreeLook = new Setting<>(true);

    /**
     * Forces the client-sided yaw rotation to an average of the last {@link #smoothLookTicks} of server-sided rotations.
     */
    public final Setting<Boolean> smoothLook = new Setting<>(false);

    /**
     * Same as {@link #smoothLook} but for elytra flying.
     */
    public final Setting<Boolean> elytraSmoothLook = new Setting<>(false);

    /**
     * The number of ticks to average across for {@link #smoothLook};
     */
    public final Setting<Integer> smoothLookTicks = new Setting<>(5);

    /**
     * When true, the player will remain with its existing look direction as often as possible.
     * Although, in some cases this can get it stuck, hence this setting to disable that behavior.
     */
    public final Setting<Boolean> remainWithExistingLookDirection = new Setting<>(true);

    /**
     * Will cause some minor behavioral differences to ensure that Baritone works on anticheats.
     * <p>
     * At the moment this will silently set the player's rotations when using freeLook so you're not sprinting in
     * directions other than forward, which is picken up by more "advanced" anticheats like AAC, but not NCP.
     */
    public final Setting<Boolean> antiCheatCompatibility = new Setting<>(true);

    /**
     * Exclusively use cached chunks for pathing
     * <p>
     * Never turn this on
     */
    public final Setting<Boolean> pathThroughCachedOnly = new Setting<>(false);

    /**
     * Continue sprinting while in water
     */
    public final Setting<Boolean> sprintInWater = new Setting<>(true);

    /**
     * Actually swim through water instead of bobbing along the bottom of it
     * <p>
     * Swimming works the same way it does for a player: hold sprint (ctrl) while in water to enter the swim
     * state, then steer with yaw and pitch towards the goal. Since sprinting is what keeps the swim state
     * alive, this requires {@link #allowSprint} and enough hunger to sprint; without it, baritone falls back
     * to the normal walk-on-the-bottom behavior.
     * <p>
     * Water traversal is also costed at swim speed when this is on, unless depth strider makes walking the
     * bottom the faster option.
     */
    public final Setting<Boolean> allowSwimming = new Setting<>(false);

    /**
     * When GetToBlockProcess or MineProcess fails to calculate a path, instead of just giving up, mark the closest instance
     * of that block as "unreachable" and go towards the next closest. GetToBlock expands this search to the whole "vein"; MineProcess does not.
     * This is because MineProcess finds individual impossible blocks (like one block in a vein that has gravel on top then lava, so it can't break)
     * Whereas GetToBlock should blacklist the whole "vein" if it can't get to any of them.
     */
    public final Setting<Boolean> blacklistClosestOnFailure = new Setting<>(true);

    /**
     * 😎 Render cached chunks as semitransparent. Doesn't work with OptiFine 😭 Rarely randomly crashes, see <a href="https://github.com/cabaletta/baritone/issues/327">this issue</a>.
     * <p>
     * Can be very useful on servers with low render distance. After enabling, you may need to reload the world in order for it to have an effect
     * (e.g. disconnect and reconnect, enter then exit the nether, die and respawn, etc). This may literally kill your FPS and CPU because
     * every chunk gets recompiled twice as much as normal, since the cached version comes into range, then the normal one comes from the server for real.
     * <p>
     * Note that flowing water is cached as AVOID, which is rendered as lava. As you get closer, you may therefore see lava falls being replaced with water falls.
     * <p>
     * SOLID is rendered as stone in the overworld, netherrack in the nether, and end stone in the end
     */
    public final Setting<Boolean> renderCachedChunks = new Setting<>(false);

    /**
     * 0.0f = not visible, fully transparent (instead of setting this to 0, turn off renderCachedChunks)
     * 1.0f = fully opaque
     */
    public final Setting<Float> cachedChunksOpacity = new Setting<>(0.5f);

    /**
     * Whether or not to allow you to run Baritone commands with the prefix
     */
    public final Setting<Boolean> prefixControl = new Setting<>(true);

    /**
     * The command prefix for chat control
     */
    public final Setting<String> prefix = new Setting<>("#");

    /**
     * Use a short Baritone prefix [B] instead of [Baritone] when logging to chat
     */
    public final Setting<Boolean> shortBaritonePrefix = new Setting<>(false);

    /**
     * Use a modern message tag instead of a prefix when logging to chat
     */
    public final Setting<Boolean> useMessageTag = new Setting<>(false);

    /**
     * Echo commands to chat when they are run
     */
    public final Setting<Boolean> echoCommands = new Setting<>(true);

    /**
     * Censor coordinates in goals and block positions
     */
    public final Setting<Boolean> censorCoordinates = new Setting<>(false);

    /**
     * Censor arguments to ran commands, to hide, for example, coordinates to #goal
     */
    public final Setting<Boolean> censorRanCommands = new Setting<>(false);

    /**
     * Stop using tools just before they are going to break.
     */
    public final Setting<Boolean> itemSaver = new Setting<>(false);

    /**
     * Durability to leave on the tool when using itemSaver
     */
    public final Setting<Integer> itemSaverThreshold = new Setting<>(10);

    /**
     * When enabled alongside a healthy Stone Pickaxe on the hotbar, prefer Stone Pickaxe over
     * Iron Pickaxe for ordinary stone-layer blocks (stone, cobblestone, coal ore, iron ore) so
     * iron pickaxe durability is conserved for deepslate and diamond-tier ores.
     */
    public final Setting<Boolean> conserveIronToolsOnStone = new Setting<>(false);

    /**
     * Always prefer silk touch tools over regular tools. This will not sacrifice speed, but it will always prefer silk
     * touch tools over other tools of the same speed. This includes always choosing ANY silk touch tool over your hand.
     */
    public final Setting<Boolean> preferSilkTouch = new Setting<>(false);

    /**
     * Don't stop walking forward when you need to break blocks in your way
     */
    public final Setting<Boolean> walkWhileBreaking = new Setting<>(true);

    /**
     * When a new segment is calculated that doesn't overlap with the current one, but simply begins where the current segment ends,
     * splice it on and make a longer combined path. If this setting is off, any planned segment will not be spliced and will instead
     * be the "next path" in PathingBehavior, and will only start after this one ends. Turning this off hurts planning ahead,
     * because the next segment will exist even if it's very short.
     *
     * @see #planningTickLookahead
     */
    public final Setting<Boolean> splicePath = new Setting<>(true);

    /**
     * If we are more than 300 movements into the current path, discard the oldest segments, as they are no longer useful
     */
    public final Setting<Integer> maxPathHistoryLength = new Setting<>(300);

    /**
     * If the current path is too long, cut off this many movements from the beginning.
     */
    public final Setting<Integer> pathHistoryCutoffAmount = new Setting<>(50);

    /**
     * Rescan for the goal once every 5 ticks.
     * Set to 0 to disable.
     */
    public final Setting<Integer> mineGoalUpdateInterval = new Setting<>(5);

    /**
     * After finding this many instances of the target block in the cache, it will stop expanding outward the chunk search.
     */
    public final Setting<Integer> maxCachedWorldScanCount = new Setting<>(10);

    /**
     * Mine will not scan for or remember more than this many target locations.
     * Note that the number of locations retrieved from cache is additionaly
     * limited by {@link #maxCachedWorldScanCount}.
     */
    public final Setting<Integer> mineMaxOreLocationsCount = new Setting<>(64);

    /**
     * Sets the minimum y level whilst mining - set to 0 to turn off.
     * if world has negative y values, subtract the min world height to get the value to put here
     */
    public final Setting<Integer> minYLevelWhileMining = new Setting<>(0);

    /**
     * Sets the maximum y level to mine ores at.
     */
    public final Setting<Integer> maxYLevelWhileMining = new Setting<>(2031);

    /**
     * This will only allow baritone to mine exposed ores, can be used to stop ore obfuscators on servers that use them.
     */
    public final Setting<Boolean> allowOnlyExposedOres = new Setting<>(false);

    /**
     * When allowOnlyExposedOres is enabled this is the distance around to search.
     * <p>
     * It is recommended to keep this value low, as it dramatically increases calculation times.
     */
    public final Setting<Integer> allowOnlyExposedOresDistance = new Setting<>(1);

    /**
     * When GetToBlock or non-legit Mine doesn't know any locations for the desired block, explore randomly instead of giving up.
     */
    public final Setting<Boolean> exploreForBlocks = new Setting<>(true);

    /**
     * While exploring the world, offset the closest unloaded chunk by this much in both axes.
     * <p>
     * This can result in more efficient loading, if you set this to the render distance.
     */
    public final Setting<Integer> worldExploringChunkOffset = new Setting<>(0);

    /**
     * Take the 10 closest chunks, even if they aren't strictly tied for distance metric from origin.
     */
    public final Setting<Integer> exploreChunkSetMinimumSize = new Setting<>(10);

    /**
     * Attempt to maintain Y coordinate while exploring
     * <p>
     * -1 to disable
     */
    public final Setting<Integer> exploreMaintainY = new Setting<>(64);

    /**
     * Replant normal Crops while farming and leave cactus and sugarcane to regrow
     */
    public final Setting<Boolean> replantCrops = new Setting<>(true);

    /**
     * Replant nether wart while farming. This setting only has an effect when replantCrops is also enabled
     */
    public final Setting<Boolean> replantNetherWart = new Setting<>(false);

    /**
     * When enabled, farming will be restricted to the current selection.
     */
    public final Setting<Boolean> farmUsingSelection = new Setting<>(false);

    /**
     * Farming will scan for at most this many blocks.
     */
    public final Setting<Integer> farmMaxScanSize = new Setting<>(256);

    /**
     * Keep the farm process active when crops are present but none are mature
     * enough to harvest yet. Disabled by default to preserve legacy behavior.
     */
    public final Setting<Boolean> farmWaitForGrowth = new Setting<>(false);

    /**
     * When the cache scan gives less blocks than the maximum threshold (but still above zero), scan the main world too.
     * <p>
     * Only if you have a beefy CPU and automatically mine blocks that are in cache
     */
    public final Setting<Boolean> extendCacheOnThreshold = new Setting<>(false);

    /**
     * Don't consider the next layer in builder until the current one is done
     */
    public final Setting<Boolean> buildInLayers = new Setting<>(false);

    /**
     * false = build from bottom to top
     * <p>
     * true = build from top to bottom
     */
    public final Setting<Boolean> layerOrder = new Setting<>(false);

    /**
     * How high should the individual layers be?
     */
    public final Setting<Integer> layerHeight = new Setting<>(1);

    /**
     * Start building the schematic at a specific layer.
     * Can help on larger builds when schematic wants to break things its already built
     */
    public final Setting<Integer> startAtLayer = new Setting<>(0);

    /**
     * If a layer is unable to be constructed, just skip it.
     */
    public final Setting<Boolean> skipFailedLayers = new Setting<>(false);

    /**
     * Only build the selected part of schematics
     */
    public final Setting<Boolean> buildOnlySelection = new Setting<>(false);

    /**
     * How far to move before repeating the build. 0 to disable repeating on a certain axis, 0,0,0 to disable entirely
     */
    public final Setting<Vec3i> buildRepeat = new Setting<>(new Vec3i(0, 0, 0));

    /**
     * How many times to buildrepeat. -1 for infinite.
     */
    public final Setting<Integer> buildRepeatCount = new Setting<>(-1);

    /**
     * Don't notify schematics that they are moved.
     * e.g. replacing will replace the same spots for every repetition
     * Mainly for backward compatibility.
     */
    public final Setting<Boolean> buildRepeatSneaky = new Setting<>(true);

    /**
     * Allow standing above a block while mining it, in BuilderProcess
     * <p>
     * Experimental
     */
    public final Setting<Boolean> breakFromAbove = new Setting<>(false);

    /**
     * As well as breaking from above, set a goal to up and to the side of all blocks to break.
     * <p>
     * Never turn this on without also turning on breakFromAbove.
     */
    public final Setting<Boolean> goalBreakFromAbove = new Setting<>(false);

    /**
     * Build in map art mode, which makes baritone only care about the top block in each column
     */
    public final Setting<Boolean> mapArtMode = new Setting<>(false);

    /**
     * Override builder's behavior to not attempt to correct blocks that are currently water
     */
    public final Setting<Boolean> okIfWater = new Setting<>(false);

    /**
     * The set of incorrect blocks can never grow beyond this size
     */
    public final Setting<Integer> incorrectSize = new Setting<>(100);

    /**
     * Multiply the cost of breaking a block that's correct in the builder's schematic by this coefficient
     */
    public final Setting<Double> breakCorrectBlockPenaltyMultiplier = new Setting<>(10d);

    /**
     * Multiply the cost of placing a block that's incorrect in the builder's schematic by this coefficient
     */
    public final Setting<Double> placeIncorrectBlockPenaltyMultiplier = new Setting<>(2d);

    /**
     * When this setting is true, build a schematic with the highest X coordinate being the origin, instead of the lowest
     */
    public final Setting<Boolean> schematicOrientationX = new Setting<>(false);

    /**
     * When this setting is true, build a schematic with the highest Y coordinate being the origin, instead of the lowest
     */
    public final Setting<Boolean> schematicOrientationY = new Setting<>(false);

    /**
     * When this setting is true, build a schematic with the highest Z coordinate being the origin, instead of the lowest
     */
    public final Setting<Boolean> schematicOrientationZ = new Setting<>(false);

    /**
     * Rotates the schematic before building it.
     * Possible values are
     * <ul>
     *  <li> NONE - No rotation </li>
     *  <li> CLOCKWISE_90 - Rotate 90° clockwise </li>
     *  <li> CLOCKWISE_180 - Rotate 180° clockwise </li>
     *  <li> COUNTERCLOCKWISE_90 - Rotate 270° clockwise </li>
     * </ul>
     */
    public final Setting<Rotation> buildSchematicRotation = new Setting<>(Rotation.NONE);

    /**
     * Mirrors the schematic before building it.
     * Possible values are
     * <ul>
     *  <li> FRONT_BACK - mirror the schematic along its local x axis </li>
     *  <li> LEFT_RIGHT - mirror the schematic along its local z axis </li>
     * </ul>
     */
    public final Setting<Mirror> buildSchematicMirror = new Setting<>(Mirror.NONE);

    /**
     * The fallback used by the build command when no extension is specified. This may be useful if schematics of a
     * particular format are used often, and the user does not wish to have to specify the extension with every usage.
     */
    public final Setting<String> schematicFallbackExtension = new Setting<>("schematic");

    /**
     * Distance to scan every tick for updates. Expanding this beyond player reach distance (i.e. setting it to 6 or above)
     * is only necessary in very large schematics where rescanning the whole thing is costly.
     */
    public final Setting<Integer> builderTickScanRadius = new Setting<>(5);

    /**
     * While mining, should it also consider dropped items of the correct type as a pathing destination.
     */
    public final Setting<Boolean> mineScanDroppedItems = new Setting<>(true);

    /**
     * While mining, should it also consider dropped items of the correct type as if they were broken with silk touch as a pathing destination.
     */
    public final Setting<Boolean> mineDropsConsiderSilkTouch = new Setting<>(true);

    /**
     * While mining, wait this number of milliseconds after mining an ore to see if it will drop an item
     * instead of immediately going onto the next one
     * <p>
     * Thanks Louca
     */
    public final Setting<Long> mineDropLoiterDurationMSThanksLouca = new Setting<>(250L);

    /**
     * Trim incorrect positions too far away, helps performance but hurts reliability in very large schematics
     */
    public final Setting<Boolean> distanceTrim = new Setting<>(true);

    /**
     * Cancel the current path if the goal has changed, and the path originally ended in the goal but doesn't anymore.
     * <p>
     * Currently only runs when either MineBehavior or FollowBehavior is active.
     * <p>
     * For example, if Baritone is doing "mine iron_ore", the instant it breaks the ore (and it becomes air), that location
     * is no longer a goal. This means that if this setting is true, it will stop there. If this setting were off, it would
     * continue with its path, and walk into that location. The tradeoff is if this setting is true, it mines ores much faster
     * since it doesn't waste any time getting into locations that no longer contain ores, but on the other hand, it misses
     * some drops, and continues on without ever picking them up.
     * <p>
     * Also on cosmic prisons this should be set to true since you don't actually mine the ore it just gets replaced with stone.
     */
    public final Setting<Boolean> cancelOnGoalInvalidation = new Setting<>(true);

    /**
     * The "axis" command (aka GoalAxis) will go to a axis, or diagonal axis, at this Y level.
     */
    public final Setting<Integer> axisHeight = new Setting<>(120);

    /**
     * Disconnect from the server upon arriving at your goal
     */
    public final Setting<Boolean> disconnectOnArrival = new Setting<>(false);

    /**
     * Disallow MineBehavior from using X-Ray to see where the ores are. Turn this option on to force it to mine "legit"
     * where it will only mine an ore once it can actually see it, so it won't do or know anything that a normal player
     * couldn't. If you don't want it to look like you're X-Raying, turn this on
     * This will always explore, regardless of exploreForBlocks
     */
    public final Setting<Boolean> legitMine = new Setting<>(false);

    /**
     * What Y level to go to for legit strip mining
     */
    public final Setting<Integer> legitMineYLevel = new Setting<>(-59);

    /**
     * Magically see ores that are separated diagonally from existing ores. Basically like mining around the ores that it finds
     * in case there's one there touching it diagonally, except it checks it un-legit-ly without having the mine blocks to see it.
     * You can decide whether this looks plausible or not.
     * <p>
     * This is disabled because it results in some weird behavior. For example, it can """see""" the top block of a vein of iron_ore
     * through a lava lake. This isn't an issue normally since it won't consider anything touching lava, so it just ignores it.
     * However, this setting expands that and allows it to see the entire vein so it'll mine under the lava lake to get the iron that
     * it can reach without mining blocks adjacent to lava. This really defeats the purpose of legitMine since a player could never
     * do that lol, so thats one reason why its disabled
     */
    public final Setting<Boolean> legitMineIncludeDiagonals = new Setting<>(false);

    /**
     * When mining block of a certain type, try to mine two at once instead of one.
     * If the block above is also a goal block, set GoalBlock instead of GoalTwoBlocks
     * If the block below is also a goal block, set GoalBlock to the position one down instead of GoalTwoBlocks
     */
    public final Setting<Boolean> forceInternalMining = new Setting<>(true);

    /**
     * Modification to the previous setting, only has effect if forceInternalMining is true
     * If true, only apply the previous setting if the block adjacent to the goal isn't air.
     */
    public final Setting<Boolean> internalMiningAirException = new Setting<>(true);

    /**
     * The actual GoalNear is set this distance away from the entity you're following
     * <p>
     * For example, set followOffsetDistance to 5 and followRadius to 0 to always stay precisely 5 blocks north of your follow target.
     */
    public final Setting<Double> followOffsetDistance = new Setting<>(0D);

    /**
     * The actual GoalNear is set in this direction from the entity you're following. This value is in degrees.
     */
    public final Setting<Float> followOffsetDirection = new Setting<>(0F);

    /**
     * The radius (for the GoalNear) of how close to your target position you actually have to be
     */
    public final Setting<Integer> followRadius = new Setting<>(3);

    /**
     * The maximum distance to the entity you're following
     */
    public final Setting<Integer> followTargetMaxDistance = new Setting<>(0);

    /**
     * Turn this on if your exploration filter is enormous, you don't want it to check if it's done,
     * and you are just fine with it just hanging on completion
     */
    public final Setting<Boolean> disableCompletionCheck = new Setting<>(false);

    /**
     * Cached chunks (regardless of if they're in RAM or saved to disk) expire and are deleted after this number of seconds
     * -1 to disable
     * <p>
     * I would highly suggest leaving this setting disabled (-1).
     * <p>
     * The only valid reason I can think of enable this setting is if you are extremely low on disk space and you play on multiplayer,
     * and can't take (average) 300kb saved for every 512x512 area. (note that more complicated terrain is less compressible and will take more space)
     * <p>
     * However, simply discarding old chunks because they are old is inadvisable. Baritone is extremely good at correcting
     * itself and its paths as it learns new information, as new chunks load. There is no scenario in which having an
     * incorrect cache can cause Baritone to get stuck, take damage, or perform any action it wouldn't otherwise, everything
     * is rechecked once the real chunk is in range.
     * <p>
     * Having a robust cache greatly improves long distance pathfinding, as it's able to go around large scale obstacles
     * before they're in render distance. In fact, when the chunkCaching setting is disabled and Baritone starts anew
     * every time, or when you enter a completely new and very complicated area, it backtracks far more often because it
     * has to build up that cache from scratch. But after it's gone through an area just once, the next time will have zero
     * backtracking, since the entire area is now known and cached.
     */
    public final Setting<Long> cachedChunksExpirySeconds = new Setting<>(-1L);

    /**
     * The function that is called when Baritone will log to chat. This function can be added to
     * via {@link Consumer#andThen(Consumer)} or it can completely be overriden via setting
     * {@link Setting#value};
     */
    @JavaOnly
    public final Setting<Consumer<Component>> logger = new Setting<>((msg) -> {
        try {
            final GuiMessageTag tag = useMessageTag.value ? Helper.MESSAGE_TAG : null;
            Minecraft.getInstance().gui.hud.getChat().addPlayerMessage(msg, null, tag);
        } catch (Throwable t) {
            LOGGER.warn("Failed to log message to chat: " + msg.getString(), t);
        }
    });

    /**
     * The function that is called when Baritone will send a desktop notification. This function can be added to
     * via {@link Consumer#andThen(Consumer)} or it can completely be overriden via setting
     * {@link Setting#value};
     */
    @JavaOnly
    public final Setting<BiConsumer<String, Boolean>> notifier = new Setting<>(NotificationHelper::notify);

    /**
     * The function that is called when Baritone will show a toast. This function can be added to
     * via {@link Consumer#andThen(Consumer)} or it can completely be overriden via setting
     * {@link Setting#value};
     */
    @JavaOnly
    public final Setting<BiConsumer<Component, Component>> toaster = new Setting<>(BaritoneToast::addOrUpdate);

    /**
     * Print out ALL command exceptions as a stack trace to stdout, even simple syntax errors
     */
    public final Setting<Boolean> verboseCommandExceptions = new Setting<>(false);

    /**
     * The size of the box that is rendered when the current goal is a GoalYLevel
     */
    public final Setting<Double> yLevelBoxSize = new Setting<>(15D);

    /**
     * The color of the current path
     */
    public final Setting<Color> colorCurrentPath = new Setting<>(Color.RED);

    /**
     * The color of the next path
     */
    public final Setting<Color> colorNextPath = new Setting<>(Color.MAGENTA);

    /**
     * The color of the blocks to break
     */
    public final Setting<Color> colorBlocksToBreak = new Setting<>(Color.RED);

    /**
     * The color of the blocks to place
     */
    public final Setting<Color> colorBlocksToPlace = new Setting<>(Color.GREEN);

    /**
     * The color of the blocks to walk into
     */
    public final Setting<Color> colorBlocksToWalkInto = new Setting<>(Color.MAGENTA);

    /**
     * The color of the best path so far
     */
    public final Setting<Color> colorBestPathSoFar = new Setting<>(Color.BLUE);

    /**
     * The color of the path to the most recent considered node
     */
    public final Setting<Color> colorMostRecentConsidered = new Setting<>(Color.CYAN);

    /**
     * The color of the goal box
     */
    public final Setting<Color> colorGoalBox = new Setting<>(Color.GREEN);

    /**
     * The color of the goal box when it's inverted
     */
    public final Setting<Color> colorInvertedGoalBox = new Setting<>(Color.RED);

    /**
     * The color of all selections
     */
    public final Setting<Color> colorSelection = new Setting<>(Color.CYAN);

    /**
     * The color of the selection pos 1
     */
    public final Setting<Color> colorSelectionPos1 = new Setting<>(Color.BLACK);

    /**
     * The color of the selection pos 2
     */
    public final Setting<Color> colorSelectionPos2 = new Setting<>(Color.ORANGE);

    /**
     * The opacity of the selection. 0 is completely transparent, 1 is completely opaque
     */
    public final Setting<Float> selectionOpacity = new Setting<>(.5f);

    /**
     * Line width of the goal when rendered, in pixels
     */
    public final Setting<Float> selectionLineWidth = new Setting<>(2F);

    /**
     * Render selections
     */
    public final Setting<Boolean> renderSelection = new Setting<>(true);

    /**
     * Ignore depth when rendering selections
     */
    public final Setting<Boolean> renderSelectionIgnoreDepth = new Setting<>(true);

    /**
     * Render selection corners
     */
    public final Setting<Boolean> renderSelectionCorners = new Setting<>(true);

    /**
     * Use sword to mine.
     */
    public final Setting<Boolean> useSwordToMine = new Setting<>(true);

    /**
     * Desktop notifications
     */
    public final Setting<Boolean> desktopNotifications = new Setting<>(false);

    /**
     * Desktop notification on path complete
     */
    public final Setting<Boolean> notificationOnPathComplete = new Setting<>(true);

    /**
     * Desktop notification on farm fail
     */
    public final Setting<Boolean> notificationOnFarmFail = new Setting<>(true);

    /**
     * Desktop notification on build finished
     */
    public final Setting<Boolean> notificationOnBuildFinished = new Setting<>(true);

    /**
     * Desktop notification on explore finished
     */
    public final Setting<Boolean> notificationOnExploreFinished = new Setting<>(true);

    /**
     * Desktop notification on mine fail
     */
    public final Setting<Boolean> notificationOnMineFail = new Setting<>(true);

    /**
     * The number of ticks of elytra movement to simulate while firework boost is not active. Higher values are
     * computationally more expensive.
     */
    public final Setting<Integer> elytraSimulationTicks = new Setting<>(20);

    /**
     * The maximum allowed deviation in pitch from a direct line-of-sight to the flight target. Higher values are
     * computationally more expensive.
     */
    public final Setting<Integer> elytraPitchRange = new Setting<>(25);

    /**
     * The minimum speed that the player can drop to (in blocks/tick) before a firework is automatically deployed.
     */
    public final Setting<Double> elytraFireworkSpeed = new Setting<>(1.2);

    /**
     * The delay after the player's position is set-back by the server that a firework may be automatically deployed.
     * Value is in ticks.
     */
    public final Setting<Integer> elytraFireworkSetbackUseDelay = new Setting<>(15);

    /**
     * The minimum padding value that is added to the player's hitbox when considering which point to fly to on the
     * path. High values can result in points not being considered which are otherwise safe to fly to. Low values can
     * result in flight paths which are extremely tight, and there's the possibility of crashing due to getting too low
     * to the ground.
     */
    public final Setting<Double> elytraMinimumAvoidance = new Setting<>(0.2);

    /**
     * If enabled, avoids using fireworks when descending along the flight path.
     */
    public final Setting<Boolean> elytraConserveFireworks = new Setting<>(false);

    /**
     * Renders the raytraces that are performed by the elytra fly calculation.
     */
    public final Setting<Boolean> elytraRenderRaytraces = new Setting<>(false);

    /**
     * Renders the raytraces that are used in the hitbox part of the elytra fly calculation.
     * Requires {@link #elytraRenderRaytraces}.
     */
    public final Setting<Boolean> elytraRenderHitboxRaytraces = new Setting<>(false);

    /**
     * Renders the best elytra flight path that was simulated each tick.
     */
    public final Setting<Boolean> elytraRenderSimulation = new Setting<>(true);

    /**
     * Automatically path to and jump off of ledges to initiate elytra flight when grounded.
     */
    public final Setting<Boolean> elytraAutoJump = new Setting<>(false);

    /**
     * The seed used to generate chunks for long distance elytra path-finding in the nether.
     * Defaults to 2b2t's nether seed.
     */
    public final Setting<Long> elytraNetherSeed = new Setting<>(146008555100680L);

    /**
     * Whether nether-pathfinder should generate terrain based on {@link #elytraNetherSeed}.
     * If false all chunks that haven't been loaded are assumed to be air.
     */
    public final Setting<Boolean> elytraPredictTerrain = new Setting<>(false);

    /**
     * Automatically swap the current elytra with a new one when the durability gets too low
     */
    public final Setting<Boolean> elytraAutoSwap = new Setting<>(true);

    /**
     * The minimum durability an elytra can have before being swapped
     */
    public final Setting<Integer> elytraMinimumDurability = new Setting<>(5);

    /**
     * The minimum fireworks before landing early for safety
     */
    public final Setting<Integer> elytraMinFireworksBeforeLanding = new Setting<>(5);

    /**
     * Automatically land when elytra is almost out of durability, or almost out of fireworks
     */
    public final Setting<Boolean> elytraAllowEmergencyLand = new Setting<>(true);

    /**
     * Time between culling far away chunks from the nether pathfinder chunk cache
     */
    public final Setting<Long> elytraTimeBetweenCacheCullSecs = new Setting<>(TimeUnit.MINUTES.toSeconds(3));

    /**
     * Maximum distance chunks can be before being culled from the nether pathfinder chunk cache
     */
    public final Setting<Integer> elytraCacheCullDistance = new Setting<>(5000);

    /**
     * Should elytra consider nether brick a valid landing block
     */
    public final Setting<Boolean> elytraAllowLandOnNetherFortress = new Setting<>(false);

    /**
     * Has the user read and understood the elytra terms and conditions
     */
    public final Setting<Boolean> elytraTermsAccepted = new Setting<>(false);

    /**
     * Verbose chat logging in elytra mode
     */
    public final Setting<Boolean> elytraChatSpam = new Setting<>(false);


    /**
     * Allow the pathfinder to attempt flight in tighter spaces, useful in caves but can be dangerous.
     */
    public final Setting<Boolean> elytraAllowTightSpaces = new Setting<>(false);

    /**
     * Allow the pathfinder to fly above y 128 in the nether.
     */
    public final Setting<Boolean> elytraAllowAboveRoof = new Setting<>(false);

    /**
     * Allow the pathfinder to access the baritone cache to improve pathing
     */
    public final Setting<Boolean> elytraUseCache = new Setting<>(true);

    /**
     * Allow the pathfinder to fly above the build limit in the overworld and end.
     */
    public final Setting<Boolean> elytraAllowAboveBuildLimit = new Setting<>(true);

    /**
     * Minimum distance in blocks of an elytra trip before the pathfinder will try to fly above build limit. (Minimum: 32). Requires {@link #elytraAllowAboveBuildLimit} to be enabled.
     */
    public final Setting<Integer> elytraLongDistanceThreshold = new Setting<>(500);

    /**
     * Attempt flat-ground rocket-boosted elytra takeoff (jump, glide, firework) before falling back to ledge walk-off.
     */
    public final Setting<Boolean> elytraFlatTakeoff = new Setting<>(true);

    /**
     * Conserve fireworks when gliding downhill on a favorable glide slope toward the current flight target.
     */
    public final Setting<Boolean> elytraGlideCruise = new Setting<>(true);

    /**
     * Throttle firework boosts ahead of sharp turns (&gt; 45 degrees) so the player can bank cleanly without crashing.
     */
    public final Setting<Boolean> elytraCornerSlowdown = new Setting<>(true);

    /**
     * Allow elytra landing logic to pick safe deep still water (&gt;= 2 blocks deep) as a landing zone.
     */
    public final Setting<Boolean> elytraAllowWaterLanding = new Setting<>(true);

    /**
     * After safely touching down from elytra flight, hand off to ground pathing to walk the remaining distance to the original goal.
     */
    public final Setting<Boolean> elytraGroundHandoff = new Setting<>(true);

    /**
     * Automatically swap a worn chestplate for an elytra from inventory before takeoff and restore the chestplate after a safe landing.
     */
    public final Setting<Boolean> elytraAutoEquip = new Setting<>(true);

    /**
     * Smooth octree elytra paths using line-of-sight raytrace refinement.
     */
    public final Setting<Boolean> elytraRefinePath = new Setting<>(true);

    /**
     * Vertical clearance margin in blocks above local terrain height used by adaptive cruise altitude in the Overworld and End.
     */
    public final Setting<Integer> elytraCruiseAltitudeMargin = new Setting<>(48);

    /**
     * Sneak when magma blocks are under feet
     */
    public final Setting<Boolean> allowWalkOnMagmaBlocks = new Setting<>(false);

    /**
     * Use Anytime Repairing A* (ARA*) for ground pathfinding: start with an inflated heuristic weight
     * for low first-path latency and refine toward optimal (w = 1.0) within the adaptive refinement budget.
     */
    public final Setting<Boolean> useAraStar = new Setting<>(true);

    /**
     * Initial heuristic inflation weight used by ARA* when {@link #useAraStar} is enabled.
     */
    public final Setting<Double> araInitialWeight = new Setting<>(1.75);

    /**
     * Penalty in ticks for changing horizontal movement heading (0.5x for 45 degree turns, 1.0x for >= 90 degree turns).
     * Set to 0.0 to disable.
     */
    public final Setting<Double> turnPenalty = new Setting<>(0.2);

    /**
     * Attempt a fast asynchronous bounded local detour when an obstacle blocks or spikes the cost of a path
     * instead of immediately discarding the entire path and running a full replan.
     */
    public final Setting<Boolean> localRepairEnabled = new Setting<>(true);

    /**
     * Maximum number of nodes expanded during a bounded local obstacle repair search.
     */
    public final Setting<Integer> localRepairMaxNodes = new Setting<>(6000);

    /**
     * Timeout in milliseconds for a bounded local obstacle repair search before falling back to a full replan.
     */
    public final Setting<Long> localRepairTimeoutMS = new Setting<>(40L);

    /**
     * Maximum consecutive ticks in RUNNING state without meaningful movement or progress toward the movement destination
     * before triggering local repair / cancellation. Set to 0 to disable.
     */
    public final Setting<Integer> stuckWatchdogTicks = new Setting<>(25);

    /**
     * Save cached chunk regions in the sparse 4-bit .bcr2 format with region string tables.
     * Both .bcr2 and legacy .bcr files are always readable regardless of this setting.
     */
    public final Setting<Boolean> useBcr2Format = new Setting<>(true);

    /**
     * Use the Hierarchical Pathfinding A* (HPA*) chunk-portal graph to guide long-distance pathfinding
     * across cached and loaded terrain around large barriers (oceans, walls, canyons).
     */
    public final Setting<Boolean> useHpaStar = new Setting<>(true);

    /**
     * Minimum horizontal distance in blocks before invoking HPA* macro chunk-portal guidance.
     */
    public final Setting<Integer> hpaMinDistance = new Setting<>(64);

    /**
     * Maintain a per-section inverted block index for loaded chunks so world scans (#mine, #farm, #goto)
     * skip non-matching chunk sections in O(1).
     */
    public final Setting<Boolean> useSectionBlockIndex = new Setting<>(true);

    /**
     * Batch Baritone overlay draw calls into a single GPU upload and RenderPass per frame.
     */
    public final Setting<Boolean> batchOverlayRendering = new Setting<>(true);

    /**
     * Read Minecraft 26.3 entity attributes (step height, gravity, safe fall distance, movement speed,
     * reach, block break speed, submerged mining speed, oxygen bonus) into CalculationContext and ToolSet.
     */
    public final Setting<Boolean> useEntityAttributes = new Setting<>(true);

    /**
     * Allow walking across closed top-half trapdoors, passing through open trapdoors, and toggling
     * hand-openable (wood/copper) trapdoor hatches on ladder shafts and vertical transitions.
     */
    public final Setting<Boolean> allowTrapdoors = new Setting<>(true);

    /**
     * Allow walking across, climbing up, and sneak-descending through Scaffolding blocks.
     */
    public final Setting<Boolean> allowScaffolding = new Setting<>(true);

    /**
     * Allow riding upward soul-sand bubble columns, falling safely into upward bubble columns,
     * and descending downward magma bubble columns.
     */
    public final Setting<Boolean> allowBubbleColumns = new Setting<>(true);

    /**
     * Allow full 3D underwater swimming (diving down, ascending, surfacing, and traversing 1-block-tall
     * submerged passages) using MC 26.3 sprint-swimming kinematics and oxygen-aware costing.
     */
    public final Setting<Boolean> allowUnderwaterSwimming = new Setting<>(false);

    /**
     * Minimum remaining air supply ticks (out of 300) before 3D underwater swimming aborts diving
     * and biases toward surfacing / air pockets.
     */
    public final Setting<Integer> swimBreathMargin = new Setting<>(60);

    /**
     * Allow 1-block-tall land crawling (Pose.SWIMMING) through 1-block tunnels when already crawling,
     * exiting water into a 1-block gap, or toggling a hand-openable trapdoor onto the player's head.
     */
    public final Setting<Boolean> allowCrawling = new Setting<>(false);

    /**
     * Allow diagonal parkour jumps across gaps when {@link #allowParkour} is enabled.
     */
    public final Setting<Boolean> allowDiagonalParkour = new Setting<>(false);

    /**
     * Allow descending parkour jumps (landing 1-3 blocks lower across 2-5 block gaps) when {@link #allowParkour} is enabled.
     */
    public final Setting<Boolean> allowDescendingParkour = new Setting<>(false);

    /**
     * Allow Multi-MLG fall saves beyond water buckets (powder snow bucket, slime block, cobweb,
     * twisting vines, scaffolding, and hay bale), including Nether-safe saves when water evaporates.
     */
    public final Setting<Boolean> allowMultiMlg = new Setting<>(true);

    /**
     * Maximum fall height (in blocks) for Hay Bale MLG saves (80% fall-damage reduction).
     */
    public final Setting<Integer> maxFallHeightHayBale = new Setting<>(15);

    /**
     * Enable kinematic slew-rate aiming: bounds per-tick angular velocity and acceleration with
     * critically damped arrival instead of instant single-tick snaps.
     */
    public final Setting<Boolean> slewRateAiming = new Setting<>(false);

    /**
     * Maximum yaw angular speed in degrees per tick when {@link #slewRateAiming} is enabled.
     */
    public final Setting<Double> slewMaxYawDegPerTick = new Setting<>(35.0);

    /**
     * Maximum pitch angular speed in degrees per tick when {@link #slewRateAiming} is enabled.
     */
    public final Setting<Double> slewMaxPitchDegPerTick = new Setting<>(25.0);

    /**
     * Maximum angular acceleration in degrees per tick^2 when {@link #slewRateAiming} is enabled (0 disables acceleration clamping).
     */
    public final Setting<Double> slewMaxAccelDegPerTickSq = new Setting<>(18.0);

    /**
     * Bypass slew-rate damping on urgent safety snaps (such as MLG fall saves and Elytra collision flares).
     */
    public final Setting<Boolean> slewUrgentBypass = new Setting<>(true);

    /**
     * Use the structural and attachment dependency DAG in BuilderProcess (placing supports before
     * gravity blocks, torches, rails, ladders, doors, beds, and cantilevers).
     */
    public final Setting<Boolean> builderUseDependencyDag = new Setting<>(true);

    /**
     * Emit REQUEST_PAUSE instead of CANCEL_AND_SET_GOAL during in-reach block break/place ticks
     * in BuilderProcess so active paths are not discarded after every single block action.
     */
    public final Setting<Boolean> builderPauseInsteadOfCancel = new Setting<>(true);

    /**
     * Allow SupplyProcess to automatically restock missing materials (for BuilderProcess) and
     * offload full inventories (for MineProcess / FarmProcess) via shulker boxes and chests.
     */
    public final Setting<Boolean> autoSupply = new Setting<>(false);

    /**
     * Allow SupplyProcess to unpack and repack shulker boxes carried in inventory.
     */
    public final Setting<Boolean> supplyAllowShulkers = new Setting<>(true);

    /**
     * Allow SupplyProcess to use Ender Chests for restocking and offloading.
     */
    public final Setting<Boolean> supplyAllowEnderChest = new Setting<>(true);

    /**
     * Maximum search radius (in blocks) for SupplyProcess to locate chests and barrels.
     */
    public final Setting<Integer> supplySearchRadius = new Setting<>(64);

    /**
     * Trigger automatic inventory offload in MineProcess / FarmProcess when free inventory slots
     * drop to or below this threshold (requires {@link #autoSupply}).
     */
    public final Setting<Integer> supplyOffloadFreeSlotThreshold = new Setting<>(2);

    /**
     * Cluster ores into 26-connected veins in MineProcess, order veins via nearest-neighbor + 2-opt,
     * and blacklist entire unreachable veins on path failure.
     */
    public final Setting<Boolean> mineVeinClustering = new Setting<>(true);

    /**
     * Use deterministic parallel strip tunnels with periodic poke-holes when MineProcess explores
     * without known ores (replacing aimless GoalRunAway).
     */
    public final Setting<Boolean> mineStripLattice = new Setting<>(true);

    /**
     * Automatically choose the optimal Minecraft 26.3 Y level for the requested target ores when
     * strip-mining in MineProcess.
     */
    public final Setting<Boolean> mineAutoTargetY = new Setting<>(true);

    /**
     * Spacing in blocks between parallel strip-mine tunnels in MineProcess (default 3).
     */
    public final Setting<Integer> mineStripSpacing = new Setting<>(3);

    /**
     * Enable modern 26.3 crop harvesting in FarmProcess (sweet berries, glow berries, torchflower,
     * pitcher crop, kelp, chorus, and mushrooms).
     */
    public final Setting<Boolean> farmModernCrops = new Setting<>(true);

    /**
     * Enable bounded tree farming (felling trunks and replanting matching saplings inside farm bounds)
     * in FarmProcess.
     */
    public final Setting<Boolean> farmTrees = new Setting<>(false);

    /**
     * Automatically till trampled dirt back into farmland using any carried hoe in FarmProcess.
     */
    public final Setting<Boolean> farmAutoHoe = new Setting<>(true);

    /**
     * Order FarmProcess harvest and planting targets in serpentine row sweeps to minimize backtracking.
     */
    public final Setting<Boolean> farmSerpentineSweep = new Setting<>(true);

    /**
     * Allow FarmProcess to apply bone meal to immature crops when carried.
     */
    public final Setting<Boolean> farmUseBonemeal = new Setting<>(true);

    /**
     * Use player-anchored swath-spaced frontier waypoints (spaced by ~2*renderDistance - 2 chunks)
     * and unreachable-sector blacklisting in ExploreProcess.
     */
    public final Setting<Boolean> exploreSwathMode = new Setting<>(true);

    /**
     * Extrapolate moving target positions with an exponential moving average velocity predictor
     * in FollowProcess.
     */
    public final Setting<Boolean> followVelocityPrediction = new Setting<>(true);

    /**
     * Maximum lookahead distance in blocks for velocity-predicted pursuit in FollowProcess.
     */
    public final Setting<Double> followLeadMaxBlocks = new Setting<>(4.0);

    /**
     * Number of ticks FollowProcess continues pursuing a target's last known position after it leaves range.
     */
    public final Setting<Integer> followLostTargetTicks = new Setting<>(100);

    /**
     * Interpret {@link #followOffsetDirection} relative to the target entity's facing yaw instead of world compass angle.
     */
    public final Setting<Boolean> followRelativeToTargetHeading = new Setting<>(false);

    /**
     * Minimum standoff/kiting distance in blocks for FollowProcess (0 disables kiting).
     */
    public final Setting<Double> followStandoffDistance = new Setting<>(0.0);

    /**
     * Maximum number of nearest targets included in FollowProcess's GoalComposite.
     */
    public final Setting<Integer> followMaxTargets = new Setting<>(8);

    /**
     * Render 3D in-world markers for saved waypoints in the current dimension.
     */
    public final Setting<Boolean> renderWaypoints = new Setting<>(true);

    /**
     * Render 3D waypoint markers through walls (ignoring depth).
     */
    public final Setting<Boolean> renderWaypointsIgnoreDepth = new Setting<>(true);

    /**
     * Maximum distance in blocks from the player at which 3D waypoint markers are rendered (0 = unlimited).
     */
    public final Setting<Integer> renderWaypointsMaxDistance = new Setting<>(256);

    /**
     * Color of HOME waypoint 3D markers.
     */
    public final Setting<Color> colorWaypointHome = new Setting<>(Color.CYAN);

    /**
     * Color of DEATH waypoint 3D markers.
     */
    public final Setting<Color> colorWaypointDeath = new Setting<>(Color.RED);

    /**
     * Color of BED waypoint 3D markers.
     */
    public final Setting<Color> colorWaypointBed = new Setting<>(Color.YELLOW);

    /**
     * Color of USER waypoint 3D markers.
     */
    public final Setting<Color> colorWaypointUser = new Setting<>(Color.MAGENTA);

    /**
     * Global realistic human-behavior mode: enables FOV/light/LOS perception gating, aim-convergence
     * click gating, subtle idle head glances, and temporary survival reflexes (retreat, eat, torch).
     */
    public final Setting<Boolean> humanMode = new Setting<>(false);

    /**
     * Horizontal field-of-view cone (in degrees) for {@link #humanMode} visual perception.
     */
    public final Setting<Double> humanVisionFovDeg = new Setting<>(110.0);

    /**
     * Minimum light level (0-15) required for {@link #humanMode} to visually spot non-emissive targets
     * without Night Vision.
     */
    public final Setting<Integer> humanVisionMinLight = new Setting<>(1);

    /**
     * Reaction delay in ticks after first seeing a target before {@link #humanMode} reacts to it.
     */
    public final Setting<Integer> humanReactionDelayTicks = new Setting<>(5);

    /**
     * Maximum angular error (in degrees) allowed before non-urgent clicks fire when {@link #humanMode} is active.
     */
    public final Setting<Double> humanAimSettleToleranceDeg = new Setting<>(6.0);

    /**
     * Emit occasional subtle slew-bounded idle curiosity glances during straight travel when {@link #humanMode}
     * and {@link #slewRateAiming} are enabled.
     */
    public final Setting<Boolean> humanIdleGlances = new Setting<>(true);

    /**
     * Automatically retreat from dangerous hostile mobs when {@link #humanMode} is enabled.
     */
    public final Setting<Boolean> humanAutoRetreat = new Setting<>(true);

    /**
     * Health threshold (in HP, max 20) below which nearby threats trigger {@link #humanAutoRetreat}.
     */
    public final Setting<Float> humanRetreatHealthThreshold = new Setting<>(8.0f);

    /**
     * Automatically pause and eat safe carried food when hungry or healing under {@link #humanMode}.
     */
    public final Setting<Boolean> humanAutoEat = new Setting<>(true);

    /**
     * Food level (0-20) at or below which {@link #humanAutoEat} triggers.
     */
    public final Setting<Integer> humanEatHungerThreshold = new Setting<>(14);

    /**
     * Automatically place carried torches in dark underground areas under {@link #humanMode}.
     */
    public final Setting<Boolean> humanAutoTorch = new Setting<>(true);

    /**
     * Maximum block light level (0-15) that triggers {@link #humanAutoTorch}.
     */
    public final Setting<Integer> humanTorchLightThreshold = new Setting<>(4);

    /**
     * Minimum block distance between consecutive automatic torches placed by {@link #humanAutoTorch}.
     */
    public final Setting<Integer> humanTorchMinSpacing = new Setting<>(8);

    /**
     * Spacing in blocks between side branches in RealisticExplorerProcess branch-mining mode.
     */
    public final Setting<Integer> rexploreBranchSpacing = new Setting<>(4);

    /**
     * Allow RealisticExplorerProcess to pause and mine visibly exposed ore veins spotted through HumanVision.
     */
    public final Setting<Boolean> rexploreMineVisibleOres = new Setting<>(true);

    /**
     * When true, #craft, #smelt, and autonomous crafting hooks automatically gather missing raw blocks
     * from the world if inventory and storage lack them. When false, fail fast and report missing materials.
     */
    public final Setting<Boolean> craftAutoGather = new Setting<>(false);

    /**
     * Allow placing a carried or freshly crafted Crafting Table, Furnace, or Stonecutter if none is found nearby.
     */
    public final Setting<Boolean> craftAllowPlaceWorkstations = new Setting<>(true);

    /**
     * Break and collect temporary workstations placed by CraftProcess once the plan completes or is cancelled
     * (skipped if a furnace still contains items or inventory has no free slot).
     */
    public final Setting<Boolean> craftPickupPlacedWorkstations = new Setting<>(true);

    /**
     * Horizontal block radius to search for existing workstations via FasterWorldScanner.
     */
    public final Setting<Integer> craftWorkstationSearchRadius = new Setting<>(32);

    /**
     * Maximum number of furnaces to load and poll in parallel during smelting.
     */
    public final Setting<Integer> craftMaxParallelFurnaces = new Setting<>(4);

    /**
     * Minimum game ticks between container windowClick operations during crafting, stonecutting, and smelting.
     */
    public final Setting<Integer> craftClickDelayTicks = new Setting<>(1);

    /**
     * Attempt IPlayerController.placeRecipe when a matching unlocked RecipeDisplayId exists in ClientRecipeBook,
     * falling back to deterministic manual grid clicking if the result slot does not populate within 3 ticks.
     */
    public final Setting<Boolean> craftUseRecipeBookFastPath = new Setting<>(true);

    /**
     * Hard timeout in seconds per gather target when {@link #craftAutoGather} is active.
     */
    public final Setting<Integer> craftGatherTimeoutSeconds = new Setting<>(120);

    /**
     * Opt-in hook allowing BuilderProcess to automatically craft, smelt, or stonecut missing schematic materials
     * when inventory (and SupplyProcess, if enabled) cannot supply them.
     */
    public final Setting<Boolean> autoCraftMissing = new Setting<>(false);

    /**
     * Opt-in hook allowing active MineProcess, BuilderProcess, FarmProcess, and RealisticExplorerProcess runs
     * to craft replacement tools when a required tool is missing or nearly broken.
     */
    public final Setting<Boolean> autoCraftTools = new Setting<>(false);

    /**
     * Remaining uses at or below which {@link #autoCraftTools} triggers replacement (ignored when a healthy spare
     * tool of that kind is already in inventory).
     */
    public final Setting<Integer> autoCraftToolDurabilityThreshold = new Setting<>(5);

    /**
     * Maximum tool material tier ("wood", "stone", "copper", "iron", "diamond") that {@link #autoCraftTools}
     * may spend from inventory or storage without explicit user request.
     */
    public final Setting<String> autoCraftMaxToolTier = new Setting<>("iron");

    /**
     * Enable non-disruptive PvE self-defense alongside running goals (#mine, #build, #farm, #explore, #craft, #goto).
     * Runs as a temporary process that preserves the underlying worker's state and resumes it once threats clear.
     */
    public final Setting<Boolean> autoCombat = new Setting<>(false);

    /**
     * Maximum distance in blocks to engage nearby hostile mobs in self-defense mode.
     */
    public final Setting<Double> combatSelfDefenseRadius = new Setting<>(10.0);

    /**
     * Maximum distance in blocks self-defense may move from where combat began before disengaging back
     * to the paused worker goal.
     */
    public final Setting<Double> combatLeashRadius = new Setting<>(14.0);

    /**
     * Search radius in blocks for explicit #combat hunt / #fight mode.
     */
    public final Setting<Double> combatHuntSearchRadius = new Setting<>(48.0);

    /**
     * Minimum Minecraft attack strength scale (0.0 to 1.0) required before executing a melee strike.
     */
    public final Setting<Float> combatAttackCooldownThreshold = new Setting<>(0.92f);

    /**
     * Allow safe jump-critical melee strikes when grounded with overhead clearance and no nearby hazards.
     */
    public final Setting<Boolean> combatAllowCrits = new Setting<>(true);

    /**
     * Raise a carried shield against incoming projectiles, swelling creepers, and melee windups during combat.
     */
    public final Setting<Boolean> combatUseShield = new Setting<>(true);

    /**
     * Use a carried bow or crossbow with ballistic lead prediction against aerial, distant, or unreachable hostiles.
     */
    public final Setting<Boolean> combatUseRanged = new Setting<>(true);

    /**
     * Deflect incoming Ghast fireballs and Breeze wind charges back toward their sender when within reach.
     */
    public final Setting<Boolean> combatDeflectProjectiles = new Setting<>(true);

    /**
     * Automatically swap to a carried Mace during falls (&gt;= 1.5 blocks) for smash attacks.
     */
    public final Setting<Boolean> combatAllowMaceSmash = new Setting<>(true);

    /**
     * Health threshold (in HP, max 20) below which CombatProcess executes tactical retreat and healing
     * before re-engaging.
     */
    public final Setting<Float> combatRetreatHealth = new Setting<>(7.0f);

    /**
     * Eat safe carried food during combat retreat or safe lulls when health or hunger is low
     * (works even when {@link #humanMode} is disabled).
     */
    public final Setting<Boolean> combatAutoEat = new Setting<>(true);

    /**
     * Passively swap a carried Totem of Undying into the offhand on critical health, predicted fatal falls,
     * or imminent Creeper blasts without interrupting active pathing.
     */
    public final Setting<Boolean> combatAutoTotem = new Setting<>(false);

    /**
     * Keep a carried Totem of Undying in the offhand permanently while {@link #combatAutoTotem} is enabled.
     */
    public final Setting<Boolean> combatKeepTotemInOffhand = new Setting<>(false);

    /**
     * Health threshold (in HP, max 20) at or below which {@link #combatAutoTotem} immediately equips a Totem.
     */
    public final Setting<Float> combatTotemHealthThreshold = new Setting<>(8.0f);

    /**
     * Passively equip strictly superior armor upgrades from inventory without interrupting pathing,
     * preserving worn Elytra, Nether Piglin-safe gold armor, and respecting Curse of Binding.
     */
    public final Setting<Boolean> combatAutoArmor = new Setting<>(false);

    /**
     * Preserve at least one Piglin-safe golden armor piece in the Nether when {@link #combatAutoArmor} is active.
     */
    public final Setting<Boolean> combatPreserveGoldArmorInNether = new Setting<>(true);

    /**
     * Collect nearby loot drops from defeated targets in hunt mode (and within 3 blocks in self-defense
     * when inventory has free slots).
     */
    public final Setting<Boolean> combatCollectLoot = new Setting<>(true);

    /**
     * Maximum ticks without damage progress against a self-defense target before temporarily blacklisting it
     * and returning control to the paused worker process.
     */
    public final Setting<Integer> combatTargetTimeoutTicks = new Setting<>(200);

    /**
     * Minimum game ticks between passive SurvivalGearBehavior armor or non-urgent offhand inventory swaps.
     */
    public final Setting<Integer> combatGearClickDelayTicks = new Setting<>(4);

    // ---- Sub-Project 8: Vehicles, Mounts & Wind-Charge Mobility ----

    /**
     * Enable Wind Charge vertical ledge climbs (2..windChargeMaxClimbHeight blocks) and long-gap
     * parkour boosts (5..windChargeMaxGap blocks) in A* pathfinding when carrying wind charges.
     */
    public final Setting<Boolean> allowWindCharge = new Setting<>(false);

    /**
     * Allow Nether-safe Wind Charge fall-damage saves in MovementFall when no higher-priority
     * reusable bucket or block MLG item is available.
     */
    public final Setting<Boolean> allowWindChargeMlg = new Setting<>(true);

    /**
     * Maximum vertical ledge height in blocks (clamped to 2..6) planned for Wind Charge climbs.
     */
    public final Setting<Integer> windChargeMaxClimbHeight = new Setting<>(5);

    /**
     * Maximum horizontal gap distance in blocks (clamped to 5..7) planned for Wind Charge parkour jumps.
     */
    public final Setting<Integer> windChargeMaxGap = new Setting<>(6);

    /**
     * Minimum number of wind charges kept in inventory reserve before A* stops planning wind-charge jumps.
     */
    public final Setting<Integer> windChargeMinReserve = new Setting<>(1);

    /**
     * Additional tick-cost penalty per Wind Charge jump so A* prefers normal walking or standard parkour when comparable.
     */
    public final Setting<Double> windChargeActionPenalty = new Setting<>(10.0);

    /**
     * Opt-in non-disruptive boat crossing assist (-0.7): automatically places and rides a carried boat
     * across wide water corridors during active walking goals, then dismounts and reclaims the boat on the far shore.
     */
    public final Setting<Boolean> autoBoatOnWater = new Setting<>(false);

    /**
     * Minimum continuous water distance in blocks toward the active goal before {@link #autoBoatOnWater} launches a boat.
     */
    public final Setting<Integer> rideAutoBoatMinWaterRun = new Setting<>(12);

    /**
     * Automatically break and collect a boat placed by RideProcess after dismounting at shore
     * (skipped for non-empty chest boats or when inventory has no free slot).
     */
    public final Setting<Boolean> ridePickupPlacedBoat = new Setting<>(true);

    /**
     * Automatically equip a carried Saddle or Harness onto a ready mount before boarding.
     */
    public final Setting<Boolean> rideAutoEquipSaddle = new Setting<>(true);

    /**
     * Search radius in blocks when #ride looks for a nearby mount or boat.
     */
    public final Setting<Double> rideMountSearchRadius = new Setting<>(32.0);

    /**
     * Allow Camels to use horizontal dashes across gaps and open straightaways while ridden.
     */
    public final Setting<Boolean> rideUseCamelDash = new Setting<>(true);

    /**
     * Allow Nautiluses to use underwater dash boosts along straight submerged corridors.
     */
    public final Setting<Boolean> rideUseNautilusDash = new Setting<>(true);

    /**
     * Right-click Carrot or Warped Fungus on a Stick to boost Pigs and Striders (respecting itemSaver).
     */
    public final Setting<Boolean> rideUseItemSteerBoost = new Setting<>(true);

    /**
     * Automatically dismount when an explicit #ride goto trip reaches its destination
     * (autonomous {@link #autoBoatOnWater} always dismounts on shore).
     */
    public final Setting<Boolean> rideDismountOnArrival = new Setting<>(false);

    /**
     * Decelerate boats ahead of sharp corners on Ice, Packed Ice, and Blue Ice highways.
     */
    public final Setting<Boolean> rideIceCornerSlowdown = new Setting<>(true);

    /**
     * Periodic mounted route refresh interval in game ticks while traveling to a distant goal.
     */
    public final Setting<Integer> rideReplanIntervalTicks = new Setting<>(20);

    // ---- Continuous Human-Mode Diamond Mining Loop (#diamondloop) ----

    /**
     * Target underground Y-level for continuous diamond branch mining in {@code #diamondloop}
     * (default {@code -56}: feet at Y=-56, head/eye-level poke-holes at Y=-55 peak density,
     * floor at Y=-57 well above bedrock Y=-60, and ceiling at Y=-54 strictly above the MC 26.3
     * Y=-55 cave lava surface).
     */
    public final Setting<Integer> diamondLoopTargetY = new Setting<>(-56);

    /**
     * Target underground Y-level for iron gathering phases in {@code #diamondloop} (MC 26.3 peak iron elevation is Y=16).
     */
    public final Setting<Integer> diamondLoopIronTargetY = new Setting<>(16);

    /**
     * Spacing in blocks between alternating side branches in {@code #diamondloop}.
     */
    public final Setting<Integer> diamondLoopBranchSpacing = new Setting<>(10);

    /**
     * Length in blocks of each alternating side branch in {@code #diamondloop}.
     */
    public final Setting<Integer> diamondLoopBranchLength = new Setting<>(48);

    /**
     * Allow {@code #diamondloop} to craft a Diamond Pickaxe once carried diamonds meet
     * {@link #diamondLoopDiamondPickaxeReserve} for faster deepslate mining and longer self-sustainment.
     */
    public final Setting<Boolean> diamondLoopCraftDiamondPickaxe = new Setting<>(true);

    /**
     * Minimum diamonds required in inventory before {@code #diamondloop} spends 3 diamonds on a Diamond Pickaxe.
     */
    public final Setting<Integer> diamondLoopDiamondPickaxeReserve = new Setting<>(3);

    /**
     * Allow {@code #diamondloop} to craft Iron Armor progressively from surplus iron for cave survival.
     */
    public final Setting<Boolean> diamondLoopCraftArmor = new Setting<>(true);

    /**
     * Minimum iron-or-better armor pieces (0..4) crafted at Y=16 before descending to deep deepslate Y=-54.
     * Default {@code 1} crafts an Iron Chestplate (+6 armor) alongside Iron Pickaxes + Shield before deep descent.
     */
    public final Setting<Integer> diamondLoopMinArmorPiecesBeforeDeep = new Setting<>(1);

    /**
     * Minimum healthy iron-or-better pickaxes crafted at Y=16 before descending to Y=-56. Two iron
     * pickaxes (~500 durability) paired with last-iron-pickaxe deepslate conservation (&lt;= 35 dur
     * falls back to free stone pickaxes on plain deepslate) reliably reach a Diamond Pickaxe on the
     * first descent without spending 6-10 extra minutes over-mining unused iron at Y=16.
     */
    public final Setting<Integer> diamondLoopMinIronPickaxesBeforeDeep = new Setting<>(2);

    /**
     * Allow {@code #diamondloop} to craft a Shield as soon as iron and wood are available.
     */
    public final Setting<Boolean> diamondLoopCraftShield = new Setting<>(true);

    /**
     * Automatically toss excess low-value mining clutter (extra cobbled deepslate, cobblestone, tuff,
     * gravel, granite, diorite, andesite, dirt, rotten flesh) when inventory slots run low during {@code #diamondloop}.
     */
    public final Setting<Boolean> diamondLoopAutoDiscardJunk = new Setting<>(true);

    /**
     * Default {@code #human} preset ({@code "stealth"}, {@code "casual"}, or {@code "cautious"})
     * automatically applied by {@code #diamondloop} when {@link #humanMode} is not yet enabled.
     */
    public final Setting<String> diamondLoopHumanPreset = new Setting<>("casual");

    /**
     * A map of lowercase setting field names to their respective setting
     */
    public final Map<String, Setting<?>> byLowerName;

    /**
     * A list of all settings
     */
    public final List<Setting<?>> allSettings;

    public final Map<Setting<?>, Type> settingTypes;

    public final class Setting<T> {

        public T value;
        public final T defaultValue;
        private String name;
        private boolean javaOnly;

        @SuppressWarnings("unchecked")
        private Setting(T value) {
            if (value == null) {
                throw new IllegalArgumentException("Cannot determine value type class from null");
            }
            this.value = value;
            this.defaultValue = value;
            this.javaOnly = false;
        }

        /**
         * Deprecated! Please use .value directly instead
         *
         * @return the current setting value
         */
        @Deprecated
        public final T get() {
            return value;
        }

        public final String getName() {
            return name;
        }

        public Class<T> getValueClass() {
            // noinspection unchecked
            return (Class<T>) TypeUtils.resolveBaseClass(getType());
        }

        @Override
        public String toString() {
            return SettingsUtil.settingToString(this);
        }

        /**
         * Reset this setting to its default value
         */
        public void reset() {
            value = defaultValue;
        }

        public final Type getType() {
            return settingTypes.get(this);
        }

        /**
         * This should always be the same as whether the setting can be parsed from or serialized to a string; in other
         * words, the only way to modify it is by writing to {@link #value} programatically.
         *
         * @return {@code true} if the setting can not be set or read by the user
         */
        public boolean isJavaOnly() {
            return javaOnly;
        }
    }

    /**
     * Marks a {@link Setting} field as being {@link Setting#isJavaOnly() Java-only}
     */
    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.FIELD)
    private @interface JavaOnly {}

    // here be dragons

    Settings() {
        Field[] temp = getClass().getFields();

        Map<String, Setting<?>> tmpByName = new HashMap<>();
        List<Setting<?>> tmpAll = new ArrayList<>();
        Map<Setting<?>, Type> tmpSettingTypes = new HashMap<>();

        try {
            for (Field field : temp) {
                if (field.getType().equals(Setting.class)) {
                    Setting<?> setting = (Setting<?>) field.get(this);
                    String name = field.getName();
                    setting.name = name;
                    setting.javaOnly = field.isAnnotationPresent(JavaOnly.class);
                    name = name.toLowerCase();
                    if (tmpByName.containsKey(name)) {
                        throw new IllegalStateException("Duplicate setting name");
                    }
                    tmpByName.put(name, setting);
                    tmpAll.add(setting);
                    tmpSettingTypes.put(setting, ((ParameterizedType) field.getGenericType()).getActualTypeArguments()[0]);
                }
            }
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
        byLowerName = Collections.unmodifiableMap(tmpByName);
        allSettings = Collections.unmodifiableList(tmpAll);
        settingTypes = Collections.unmodifiableMap(tmpSettingTypes);
    }

    @SuppressWarnings("unchecked")
    public <T> List<Setting<T>> getAllValuesByType(Class<T> cla$$) {
        List<Setting<T>> result = new ArrayList<>();
        for (Setting<?> setting : allSettings) {
            if (setting.getValueClass().equals(cla$$)) {
                result.add((Setting<T>) setting);
            }
        }
        return result;
    }
}
