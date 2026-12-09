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
import baritone.api.utils.BetterBlockPos;
import baritone.pathing.movement.CalculationContext;
import baritone.pathing.movement.MlgStrategy;
import baritone.pathing.movement.PlayerAttributesSnapshot;
import baritone.utils.BlockStateInterface;
import baritone.utils.ToolSet;
import baritone.utils.pathing.BetterWorldBorder;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.border.WorldBorder;

/**
 * Lightweight in-memory world and CalculationContext for headless pathfinding unit tests.
 */
public final class InMemoryTestWorld {

    public static final int MIN_Y = -64;
    public static final int HEIGHT = 384;

    private final Long2ObjectOpenHashMap<BlockState> blocks = new Long2ObjectOpenHashMap<>();
    private final BlockState defaultState;
    private int minPopulatedY = MIN_Y + HEIGHT;
    private int maxPopulatedY = MIN_Y;

    public InMemoryTestWorld() {
        this(Blocks.AIR.defaultBlockState());
    }

    public InMemoryTestWorld(BlockState defaultState) {
        this.defaultState = defaultState;
        this.blocks.defaultReturnValue(defaultState);
    }

    public void set(int x, int y, int z, BlockState state) {
        blocks.put(BetterBlockPos.serializeToLong(x, y, z), state);
        if (!state.isAir()) {
            if (y > maxPopulatedY) {
                maxPopulatedY = y;
            }
            if (y < minPopulatedY) {
                minPopulatedY = y;
            }
        }
    }

    int getMinPopulatedY() {
        return minPopulatedY;
    }

    int getMaxPopulatedY() {
        return maxPopulatedY;
    }

    public void fillFloor(int x0, int x1, int y, int z0, int z1, BlockState state) {
        for (int x = x0; x <= x1; x++) {
            for (int z = z0; z <= z1; z++) {
                set(x, y, z, state);
            }
        }
    }

    public void fillBox(int x0, int y0, int z0, int x1, int y1, int z1, BlockState state) {
        for (int x = x0; x <= x1; x++) {
            for (int y = y0; y <= y1; y++) {
                for (int z = z0; z <= z1; z++) {
                    set(x, y, z, state);
                }
            }
        }
    }

    public BlockStateInterface toBsi() {
        return toBsi(new BetterWorldBorder(new WorldBorder()));
    }

    public BlockStateInterface toBsi(BetterWorldBorder border) {
        return new BlockStateInterface(border, MIN_Y, HEIGHT) {
            @Override
            protected BlockState getUncached(int x, int yShifted, int z) {
                return blocks.get(BetterBlockPos.serializeToLong(x, yShifted + MIN_Y, z));
            }

            @Override
            public boolean isLoaded(int x, int z) {
                return true;
            }

            @Override
            public boolean worldContainsLoadedChunk(int blockX, int blockZ) {
                return true;
            }
        };
    }

    public static ToolSet fakeToolSet() {
        boolean prevPotions = Baritone.settings().considerPotionEffects.value;
        Baritone.settings().considerPotionEffects.value = false;
        try {
            return new ToolSet(null) {
                @Override
                public double getStrVsBlock(BlockState state) {
                    float hardness;
                    try {
                        hardness = state.getDestroySpeed(null, null);
                    } catch (NullPointerException npe) {
                        return -1;
                    }
                    if (hardness < 0) {
                        return -1;
                    }
                    if (hardness == 0) {
                        return Double.POSITIVE_INFINITY;
                    }
                    // Simulate an iron/diamond pickaxe speed (8.0) on pickaxeable blocks, 1.0 otherwise
                    double speed = state.requiresCorrectToolForDrops() ? 8.0 : 4.0;
                    return (speed / hardness) / 30.0;
                }
            };
        } finally {
            Baritone.settings().considerPotionEffects.value = prevPotions;
        }
    }

    TestCalculationContext createContext(boolean hasThrowaway, boolean hasWaterBucket, boolean canSprint, int frostWalker, float waterSpeed) {
        return new TestCalculationContext(toBsi(), fakeToolSet(),
                hasThrowaway, hasWaterBucket, canSprint, frostWalker, waterSpeed);
    }

    TestCalculationContext createContext(PlayerAttributesSnapshot attributes) {
        return new TestCalculationContext(toBsi(), fakeToolSet(),
                true, true, true, 0, attributes.waterMovementEfficiency, attributes);
    }

    TestCalculationContext createContext(PlayerAttributesSnapshot attributes, MlgStrategy mlgStrategy) {
        return new TestCalculationContext(toBsi(), fakeToolSet(),
                true, mlgStrategy == MlgStrategy.WATER_BUCKET, true, 0, attributes.waterMovementEfficiency, attributes, mlgStrategy);
    }

    public TestCalculationContext createWindChargeContext(boolean hasThrowaway, boolean hasWindCharge) {
        return new TestCalculationContext(toBsi(), fakeToolSet(),
                hasThrowaway, false, true, 0, 0.0f, PlayerAttributesSnapshot.DEFAULT, null, hasWindCharge);
    }

    public TestCalculationContext createContext() {
        return createContext(true, true, true, 0, 0.0f);
    }

    public static class TestCalculationContext extends CalculationContext {
        TestCalculationContext(BlockStateInterface bsi, ToolSet toolSet, boolean hasThrowaway, boolean hasWaterBucket, boolean canSprint, int frostWalker, float waterSpeed) {
            super(null, true, null, null, bsi, toolSet, hasThrowaway, hasWaterBucket, canSprint, frostWalker, waterSpeed);
        }

        TestCalculationContext(BlockStateInterface bsi, ToolSet toolSet, boolean hasThrowaway, boolean hasWaterBucket, boolean canSprint, int frostWalker, float waterSpeed, PlayerAttributesSnapshot attributes) {
            super(null, true, null, null, bsi, toolSet, hasThrowaway, hasWaterBucket, canSprint, frostWalker, waterSpeed, attributes);
        }

        TestCalculationContext(BlockStateInterface bsi, ToolSet toolSet, boolean hasThrowaway, boolean hasWaterBucket, boolean canSprint, int frostWalker, float waterSpeed, PlayerAttributesSnapshot attributes, MlgStrategy mlgStrategy) {
            super(null, true, null, null, bsi, toolSet, hasThrowaway, hasWaterBucket, canSprint, frostWalker, waterSpeed, attributes, mlgStrategy);
        }

        TestCalculationContext(BlockStateInterface bsi, ToolSet toolSet, boolean hasThrowaway, boolean hasWaterBucket, boolean canSprint, int frostWalker, float waterSpeed, PlayerAttributesSnapshot attributes, MlgStrategy mlgStrategy, boolean hasUsableWindCharge) {
            super(null, true, null, null, bsi, toolSet, hasThrowaway, hasWaterBucket, canSprint, frostWalker, waterSpeed, attributes, mlgStrategy, hasUsableWindCharge);
        }
    }
}
