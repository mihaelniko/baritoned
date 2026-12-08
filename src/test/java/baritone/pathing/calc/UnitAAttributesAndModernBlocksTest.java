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

package baritone.pathing.calc;

import baritone.Baritone;
import baritone.api.pathing.calc.IPath;
import baritone.api.pathing.goals.GoalBlock;
import baritone.api.pathing.movement.ActionCosts;
import baritone.api.utils.BetterBlockPos;
import baritone.api.utils.PathCalculationResult;
import baritone.pathing.movement.CalculationContext;
import baritone.pathing.movement.MovementHelper;
import baritone.pathing.movement.PlayerAttributesSnapshot;
import baritone.pathing.movement.movements.MovementAscend;
import baritone.pathing.movement.movements.MovementDownward;
import baritone.pathing.movement.movements.MovementPillar;
import baritone.pathing.precompute.PrecomputedData;
import baritone.utils.ToolSet;
import baritone.utils.pathing.Favoring;
import net.minecraft.SharedConstants;
import net.minecraft.core.Direction;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.BubbleColumnBlock;
import net.minecraft.world.level.block.LadderBlock;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.Half;
import net.minecraft.world.level.block.state.properties.SlabType;
import org.junit.BeforeClass;
import org.junit.Test;

import static org.junit.Assert.*;

public class UnitAAttributesAndModernBlocksTest {

    @BeforeClass
    public static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static PathCalculationResult plan(BetterBlockPos start, GoalBlock goal, CalculationContext ctx) {
        return new AStarPathFinder(start, start.x, start.y, start.z, goal, new Favoring(null, ctx), ctx).calculate(2000, 3000);
    }

    @Test
    public void stepHeightAttributeWaivesJumpPenaltyAndAllowsBottomSlabAscend() {
        InMemoryTestWorld world = new InMemoryTestWorld();
        BlockState stone = Blocks.STONE.defaultBlockState();
        BlockState bottomSlab = Blocks.STONE_SLAB.defaultBlockState().setValue(SlabBlock.TYPE, SlabType.BOTTOM);
        world.fillFloor(-2, 4, 63, -2, 2, stone);
        world.set(1, 64, 0, stone);

        CalculationContext defaultCtx = world.createContext(PlayerAttributesSnapshot.DEFAULT);
        CalculationContext stepCtx = world.createContext(PlayerAttributesSnapshot.builder().stepHeight(1.2).build());

        double defaultAscend = MovementAscend.cost(defaultCtx, 0, 64, 0, 1, 0);
        double stepAscend = MovementAscend.cost(stepCtx, 0, 64, 0, 1, 0);
        assertTrue("STEP_HEIGHT >= 1.0 should waive jumpPenalty: default=" + defaultAscend + ", step=" + stepAscend,
                stepAscend < defaultAscend - 1.5);

        // Standing on bottom slab stepping onto full block is blocked at default stepHeight=0.6, allowed at stepHeight=1.2
        world.set(0, 63, 0, bottomSlab);
        assertEquals(ActionCosts.COST_INF, MovementAscend.cost(defaultCtx, 0, 64, 0, 1, 0), 1e-6);
        assertTrue(MovementAscend.cost(stepCtx, 0, 64, 0, 1, 0) < ActionCosts.COST_INF);
    }

    @Test
    public void slowFallingAndCustomGravityAndSafeFallAttributesUpdateFallPhysics() {
        PlayerAttributesSnapshot slowFall = PlayerAttributesSnapshot.builder()
                .hasSlowFalling(true)
                .build();
        PlayerAttributesSnapshot highSafeFall = PlayerAttributesSnapshot.builder()
                .safeFallDistance(10.0)
                .build();

        InMemoryTestWorld world = new InMemoryTestWorld();
        world.set(0, 63, 0, Blocks.STONE.defaultBlockState());
        world.set(1, 55, 0, Blocks.STONE.defaultBlockState()); // 8-block fall onto (1,55,0) -> dest y=56

        CalculationContext defaultCtx = world.createContext(false, false, true, 0, 0f);
        CalculationContext safeFallCtx = new InMemoryTestWorld.TestCalculationContext(
                world.toBsi(), InMemoryTestWorld.fakeToolSet(), false, false, true, 0, 0f, highSafeFall);
        CalculationContext slowFallCtx = new InMemoryTestWorld.TestCalculationContext(
                world.toBsi(), InMemoryTestWorld.fakeToolSet(), false, false, true, 0, 0f, slowFall);

        assertEquals(3, defaultCtx.maxFallHeightNoWater);
        assertEquals(10, safeFallCtx.maxFallHeightNoWater);
        assertTrue(slowFallCtx.maxFallHeightNoWater >= 64);

        // Slow falling should take significantly more ticks per block fallen than vanilla gravity
        assertTrue("Slow falling fall cost should exceed vanilla fall cost",
                slowFallCtx.fallCost(5) > defaultCtx.fallCost(5) * 1.5);
        // Default snapshot reuses exact vanilla ActionCosts table
        assertEquals(ActionCosts.FALL_N_BLOCKS_COST[5], defaultCtx.fallCost(5), 1e-12);

        // With highSafeFall, A* safely drops 8 blocks without a water bucket
        GoalBlock goal = new GoalBlock(1, 56, 0);
        PathCalculationResult res = plan(new BetterBlockPos(0, 64, 0), goal, safeFallCtx);
        assertEquals(PathCalculationResult.Type.SUCCESS_TO_GOAL, res.getType());
        assertFalse(((Path) res.getPath().orElseThrow()).usedRunBackwards());
    }

    @Test
    public void movementEfficiencyAndToolSetAttributesScaleCosts() {
        InMemoryTestWorld world = new InMemoryTestWorld();
        PlayerAttributesSnapshot soulSpeed = PlayerAttributesSnapshot.builder()
                .movementEfficiency(1.0)
                .build();
        CalculationContext defaultCtx = world.createContext(PlayerAttributesSnapshot.DEFAULT);
        CalculationContext soulCtx = world.createContext(soulSpeed);

        assertEquals(ActionCosts.WALK_ONE_OVER_SOUL_SAND_COST, defaultCtx.soulSandWalkCost, 1e-9);
        assertEquals(defaultCtx.walkOneBlockCost, soulCtx.soulSandWalkCost, 1e-9);

        // ToolSet attribute scaling (blockBreakSpeed + submergedMiningSpeed + potionAmplifier)
        ToolSet vanillaTools = new ToolSet(null, 0, 1.0, 0.0, 0.2, 1.0) {
            @Override
            protected double getBestDestructionTime(net.minecraft.world.level.block.Block b) {
                return 0.25;
            }
        };
        ToolSet aquaFastTools = new ToolSet(null, 0, 2.0, 0.0, 1.0, 1.2) {
            @Override
            protected double getBestDestructionTime(net.minecraft.world.level.block.Block b) {
                return 0.25;
            }
        };

        BlockState stone = Blocks.STONE.defaultBlockState();
        double baseSpeed = vanillaTools.getStrVsBlock(stone);
        double fastSpeed = aquaFastTools.getStrVsBlock(stone);
        assertEquals(0.25, baseSpeed, 1e-9);
        assertEquals(0.25 * 2.0 * 1.2, fastSpeed, 1e-9);
        assertEquals(baseSpeed * 0.2, vanillaTools.getStrVsBlock(stone, true), 1e-9);
        assertEquals(fastSpeed, aquaFastTools.getStrVsBlock(stone, true), 1e-9);
    }

    @Test
    public void waterloggedBottomSlabAndTwistingVinesFlagsFixed() {
        BlockState wlBottomSlab = Blocks.STONE_SLAB.defaultBlockState()
                .setValue(SlabBlock.TYPE, SlabType.BOTTOM)
                .setValue(BlockStateProperties.WATERLOGGED, true);
        PrecomputedData pre = PrecomputedData.forCurrentSettings();
        int fSlab = pre.flags(wlBottomSlab);
        assertNotEquals("Waterlogged bottom slab should be walkable when allowWalkOnBottomSlab=true",
                0, fSlab & PrecomputedData.CAN_WALK_ON_MASK);

        int fVines = pre.flags(Blocks.TWISTING_VINES.defaultBlockState());
        assertEquals("Twisting vines must not be fullyPassable", 0, fVines & PrecomputedData.FULLY_PASSABLE_MASK);
    }

    @Test
    public void trapdoorBridgeAndLadderHatchPathfindingWorksWithoutBreaking() {
        boolean prevBreak = Baritone.settings().allowBreak.value;
        boolean prevTrap = Baritone.settings().allowTrapdoors.value;
        try {
            Baritone.settings().allowBreak.value = false; // proves we toggle, never break!
            Baritone.settings().allowTrapdoors.value = true;

            InMemoryTestWorld world = new InMemoryTestWorld();
            BlockState stone = Blocks.STONE.defaultBlockState();
            BlockState closedTopTrap = Blocks.OAK_TRAPDOOR.defaultBlockState()
                    .setValue(TrapDoorBlock.HALF, Half.TOP)
                    .setValue(TrapDoorBlock.OPEN, false)
                    .setValue(TrapDoorBlock.FACING, Direction.NORTH);
            BlockState ladder = Blocks.LADDER.defaultBlockState().setValue(LadderBlock.FACING, Direction.NORTH);

            // Closed top-half trapdoor bridge across a pit: (0,64,0) -> (4,64,0)
            world.set(0, 63, 0, stone);
            world.set(1, 63, 0, closedTopTrap);
            world.set(2, 63, 0, closedTopTrap);
            world.set(3, 63, 0, closedTopTrap);
            world.set(4, 63, 0, stone);

            CalculationContext ctx = world.createContext(false, false, true, 0, 0f);
            PathCalculationResult bridgeRes = plan(new BetterBlockPos(0, 64, 0), new GoalBlock(4, 64, 0), ctx);
            assertEquals(PathCalculationResult.Type.SUCCESS_TO_GOAL, bridgeRes.getType());
            IPath bridgePath = bridgeRes.getPath().orElseThrow();
            assertFalse(((Path) bridgePath).usedRunBackwards());

            // Ladder shaft capped by a closed wooden trapdoor hatch: climb from (4,64,0) to (4,68,0)
            world.set(4, 64, 0, ladder);
            world.set(4, 65, 0, ladder);
            world.set(4, 66, 0, ladder);
            world.set(4, 67, 0, closedTopTrap); // closed wooden hatch above ladder (matching facing NORTH!)
            world.set(5, 67, 0, stone); // exit ledge at top (5,68,0)

            CalculationContext shaftCtx = world.createContext(false, false, true, 0, 0f);
            // Going up through the closed hatch
            assertTrue("Should ascend ladder through closed wooden trapdoor without breaking",
                    MovementPillar.cost(shaftCtx, 4, 65, 0) < ActionCosts.COST_INF);
            PathCalculationResult upRes = plan(new BetterBlockPos(4, 64, 0), new GoalBlock(5, 68, 0), shaftCtx);
            assertEquals(PathCalculationResult.Type.SUCCESS_TO_GOAL, upRes.getType());
            assertFalse(((Path) upRes.getPath().orElseThrow()).usedRunBackwards());

            // Going down from top of closed hatch into the ladder shaft
            assertTrue("Should descend through closed wooden trapdoor onto ladder without breaking",
                    MovementDownward.cost(shaftCtx, 4, 68, 0) < ActionCosts.COST_INF);
            PathCalculationResult downRes = plan(new BetterBlockPos(5, 68, 0), new GoalBlock(4, 64, 0), shaftCtx);
            assertEquals(PathCalculationResult.Type.SUCCESS_TO_GOAL, downRes.getType());
            assertFalse(((Path) downRes.getPath().orElseThrow()).usedRunBackwards());
        } finally {
            Baritone.settings().allowBreak.value = prevBreak;
            Baritone.settings().allowTrapdoors.value = prevTrap;
            PrecomputedData.forCurrentSettings();
        }
    }

    @Test
    public void scaffoldingTowerAscendAndSneakDescendWorkWithoutBreaking() {
        boolean prevBreak = Baritone.settings().allowBreak.value;
        boolean prevScaff = Baritone.settings().allowScaffolding.value;
        try {
            Baritone.settings().allowBreak.value = false;
            Baritone.settings().allowScaffolding.value = true;

            InMemoryTestWorld world = new InMemoryTestWorld();
            BlockState stone = Blocks.STONE.defaultBlockState();
            BlockState scaff = Blocks.SCAFFOLDING.defaultBlockState();

            world.fillFloor(-1, 3, 63, -1, 1, stone);
            for (int y = 64; y <= 69; y++) {
                world.set(1, y, 0, scaff);
            }
            world.set(2, 69, 0, stone); // upper platform at (2,70,0)

            CalculationContext ctx = world.createContext(false, false, true, 0, 0f);
            PathCalculationResult upRes = plan(new BetterBlockPos(0, 64, 0), new GoalBlock(2, 70, 0), ctx);
            assertEquals(PathCalculationResult.Type.SUCCESS_TO_GOAL, upRes.getType());
            assertFalse(((Path) upRes.getPath().orElseThrow()).usedRunBackwards());

            PathCalculationResult downRes = plan(new BetterBlockPos(2, 70, 0), new GoalBlock(0, 64, 0), ctx);
            assertEquals(PathCalculationResult.Type.SUCCESS_TO_GOAL, downRes.getType());
            assertFalse(((Path) downRes.getPath().orElseThrow()).usedRunBackwards());
        } finally {
            Baritone.settings().allowBreak.value = prevBreak;
            Baritone.settings().allowScaffolding.value = prevScaff;
            PrecomputedData.forCurrentSettings();
        }
    }

    @Test
    public void bubbleColumnsAscendDescendAndSafeFallWork() {
        boolean prevBreak = Baritone.settings().allowBreak.value;
        boolean prevBubble = Baritone.settings().allowBubbleColumns.value;
        boolean prevMagma = Baritone.settings().allowWalkOnMagmaBlocks.value;
        try {
            Baritone.settings().allowBreak.value = false;
            Baritone.settings().allowBubbleColumns.value = true;
            Baritone.settings().allowWalkOnMagmaBlocks.value = true;

            InMemoryTestWorld world = new InMemoryTestWorld();
            BlockState stone = Blocks.STONE.defaultBlockState();
            BlockState bubbleUp = Blocks.BUBBLE_COLUMN.defaultBlockState().setValue(BubbleColumnBlock.DRAG_DOWN, false);
            BlockState bubbleDown = Blocks.BUBBLE_COLUMN.defaultBlockState().setValue(BubbleColumnBlock.DRAG_DOWN, true);

            // Soul sand upward bubble elevator from y=64 to y=74
            world.set(0, 63, 0, stone);
            world.set(1, 63, 0, Blocks.SOUL_SAND.defaultBlockState());
            for (int y = 64; y <= 73; y++) {
                world.set(1, y, 0, bubbleUp);
            }
            world.set(2, 73, 0, stone); // top exit platform at (2,74,0)

            CalculationContext ctx = world.createContext(false, false, true, 0, 0f);
            PathCalculationResult upRes = plan(new BetterBlockPos(0, 64, 0), new GoalBlock(2, 74, 0), ctx);
            assertEquals(PathCalculationResult.Type.SUCCESS_TO_GOAL, upRes.getType());
            assertFalse(((Path) upRes.getPath().orElseThrow()).usedRunBackwards());

            // Safe fall into upward bubble column from 10 blocks up (no water bucket!)
            world.set(0, 73, 0, stone);
            PathCalculationResult fallRes = plan(new BetterBlockPos(0, 74, 0), new GoalBlock(1, 64, 0), ctx);
            assertEquals(PathCalculationResult.Type.SUCCESS_TO_GOAL, fallRes.getType());

            // Downward magma bubble column from y=70 to y=64
            world.set(5, 63, 0, Blocks.MAGMA_BLOCK.defaultBlockState());
            for (int y = 64; y <= 69; y++) {
                world.set(5, y, 0, bubbleDown);
            }
            world.set(6, 63, 0, stone);
            CalculationContext downCtx = world.createContext(false, false, true, 0, 0f);
            assertEquals(ActionCosts.BUBBLE_COLUMN_DOWN_COST, MovementDownward.cost(downCtx, 5, 70, 0), 1e-9);
            PathCalculationResult downRes = plan(new BetterBlockPos(5, 70, 0), new GoalBlock(6, 64, 0), downCtx);
            assertEquals(PathCalculationResult.Type.SUCCESS_TO_GOAL, downRes.getType());
            assertFalse(((Path) downRes.getPath().orElseThrow()).usedRunBackwards());
        } finally {
            Baritone.settings().allowBreak.value = prevBreak;
            Baritone.settings().allowBubbleColumns.value = prevBubble;
            Baritone.settings().allowWalkOnMagmaBlocks.value = prevMagma;
            PrecomputedData.forCurrentSettings();
        }
    }
}
