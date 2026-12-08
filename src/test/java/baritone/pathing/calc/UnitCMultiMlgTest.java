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
import baritone.api.pathing.goals.GoalBlock;
import baritone.api.utils.BetterBlockPos;
import baritone.api.utils.PathCalculationResult;
import baritone.pathing.movement.CalculationContext;
import baritone.pathing.movement.MlgHelper;
import baritone.pathing.movement.MlgStrategy;
import baritone.pathing.movement.PlayerAttributesSnapshot;
import baritone.pathing.movement.movements.MovementDescend;
import baritone.utils.pathing.Favoring;
import baritone.utils.pathing.MutableMoveResult;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.SlabType;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.*;

public class UnitCMultiMlgTest {

    @BeforeClass
    public static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    public void priorityOrderAndNetherWaterEvaporationFallback() {
        // Overworld prefers WATER_BUCKET over POWDER_SNOW_BUCKET over SLIME_BLOCK
        assertEquals(MlgStrategy.WATER_BUCKET, MlgHelper.findBestStrategyForItems(
                List.of(Items.HAY_BLOCK, Items.SLIME_BLOCK, Items.POWDER_SNOW_BUCKET, Items.WATER_BUCKET),
                true, true, false));

        // In Nether (waterEvaporates=true), WATER_BUCKET is skipped and POWDER_SNOW_BUCKET wins!
        assertEquals(MlgStrategy.POWDER_SNOW_BUCKET, MlgHelper.findBestStrategyForItems(
                List.of(Items.WATER_BUCKET, Items.HAY_BLOCK, Items.SLIME_BLOCK, Items.POWDER_SNOW_BUCKET),
                true, true, true));

        // Without powder snow in Nether, SLIME_BLOCK -> COBWEB -> TWISTING_VINES -> SCAFFOLDING -> HAY_BALE
        assertEquals(MlgStrategy.SLIME_BLOCK, MlgHelper.findBestStrategyForItems(
                List.of(Items.WATER_BUCKET, Items.SLIME_BLOCK, Items.COBWEB), true, true, true));
        assertEquals(MlgStrategy.COBWEB, MlgHelper.findBestStrategyForItems(
                List.of(Items.COBWEB, Items.TWISTING_VINES), true, true, true));
        assertEquals(MlgStrategy.TWISTING_VINES, MlgHelper.findBestStrategyForItems(
                List.of(Items.TWISTING_VINES, Items.SCAFFOLDING), true, true, true));
        assertEquals(MlgStrategy.SCAFFOLDING, MlgHelper.findBestStrategyForItems(
                List.of(Items.SCAFFOLDING, Items.HAY_BLOCK), true, true, true));
        assertEquals(MlgStrategy.HAY_BALE, MlgHelper.findBestStrategyForItems(
                List.of(Items.HAY_BLOCK), true, true, true));

        // Disabling allowMultiMlg disables non-water strategies
        assertNull(MlgHelper.findBestStrategyForItems(
                List.of(Items.POWDER_SNOW_BUCKET, Items.SLIME_BLOCK), true, false, true));
    }

    @Test
    public void landingBlockAndHeightValidationMatchesPhysics() {
        BlockState stone = Blocks.STONE.defaultBlockState();
        BlockState topSlab = Blocks.STONE_SLAB.defaultBlockState().setValue(SlabBlock.TYPE, SlabType.TOP);

        // Water bucket rejects waterloggable top slab, Powder Snow & Slime accept it!
        assertFalse(MlgHelper.canUseOnLanding(MlgStrategy.WATER_BUCKET, topSlab, 12, 20, 15));
        assertTrue(MlgHelper.canUseOnLanding(MlgStrategy.POWDER_SNOW_BUCKET, topSlab, 12, 20, 15));
        assertTrue(MlgHelper.canUseOnLanding(MlgStrategy.SLIME_BLOCK, topSlab, 12, 20, 15));

        // Hay Bale capped by maxFallHeightHayBale (15), whereas Powder Snow supports full maxFallHeightBucket (20)
        assertTrue(MlgHelper.canUseOnLanding(MlgStrategy.HAY_BALE, stone, 16, 20, 15)); // fallHeight 16 -> 15 block drop
        assertFalse(MlgHelper.canUseOnLanding(MlgStrategy.HAY_BALE, stone, 17, 20, 15)); // 16 block drop > 15
        assertTrue(MlgHelper.canUseOnLanding(MlgStrategy.POWDER_SNOW_BUCKET, stone, 21, 20, 15));

        // Sneak rules metadata
        assertTrue(MlgStrategy.SLIME_BLOCK.forbidsSneakOnLanding);
        assertTrue(MlgStrategy.SCAFFOLDING.requiresSneakOnLanding);
        assertTrue(MlgStrategy.POWDER_SNOW_BUCKET.bucketPickup);
        assertFalse(MlgStrategy.SLIME_BLOCK.bucketPickup);
    }

    @Test
    public void netherPowderSnowMlgPathfindsAndNonReplaceableDestIsRejected() {
        boolean prevMulti = Baritone.settings().allowMultiMlg.value;
        try {
            Baritone.settings().allowMultiMlg.value = true;

            InMemoryTestWorld world = new InMemoryTestWorld();
            BlockState stone = Blocks.STONE.defaultBlockState();
            world.set(0, 63, 0, stone);
            world.set(1, 49, 0, stone); // 14-block fall onto (1,49,0) -> dest (1,50,0)

            PlayerAttributesSnapshot nether = PlayerAttributesSnapshot.builder()
                    .waterEvaporates(true)
                    .build();

            // Water bucket cannot save a 14-block fall in the Nether
            CalculationContext netherWater = world.createContext(nether, MlgStrategy.WATER_BUCKET);
            assertNull(netherWater.bestMlgStrategy);
            MutableMoveResult resWater = new MutableMoveResult();
            MovementDescend.cost(netherWater, 0, 64, 0, 1, 0, resWater);
            assertTrue(resWater.cost >= 1_000_000);

            // Powder snow bucket saves the 14-block fall cleanly in the Nether!
            CalculationContext netherSnow = world.createContext(nether, MlgStrategy.POWDER_SNOW_BUCKET);
            assertEquals(MlgStrategy.POWDER_SNOW_BUCKET, netherSnow.bestMlgStrategy);
            PathCalculationResult pathRes = new AStarPathFinder(
                    new BetterBlockPos(0, 64, 0), 0, 64, 0,
                    new GoalBlock(1, 50, 0), new Favoring(null, netherSnow), netherSnow
            ).calculate(2000, 3000);
            assertEquals(PathCalculationResult.Type.SUCCESS_TO_GOAL, pathRes.getType());
            assertFalse(((Path) pathRes.getPath().orElseThrow()).usedRunBackwards());

            // Non-replaceable block at dest (1, 50, 0) like a torch blocks MLG placement!
            world.set(1, 50, 0, Blocks.TORCH.defaultBlockState());
            CalculationContext blockedDest = world.createContext(nether, MlgStrategy.POWDER_SNOW_BUCKET);
            MutableMoveResult resTorch = new MutableMoveResult();
            MovementDescend.cost(blockedDest, 0, 64, 0, 1, 0, resTorch);
            assertTrue("Non-replaceable block at dest must reject MLG placement", resTorch.cost >= 1_000_000);
        } finally {
            Baritone.settings().allowMultiMlg.value = prevMulti;
        }
    }
}
