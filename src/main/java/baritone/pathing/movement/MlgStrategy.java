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

import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;

/**
 * Priority-ordered Multi-MLG fall-save strategies verified against MC 26.3 fall-damage semantics.
 */
public enum MlgStrategy {
    /** 100% fall negation, reusable pickup, fails where {@code EnvironmentAttributes.WATER_EVAPORATES} is true. */
    WATER_BUCKET(Items.WATER_BUCKET, Blocks.WATER, true, false, false, false, true, false, false, false),
    /** 100% fall negation, reusable pickup, Nether-safe (does not evaporate). */
    POWDER_SNOW_BUCKET(Items.POWDER_SNOW_BUCKET, Blocks.POWDER_SNOW, true, true, false, false, false, false, false, false),
    /** 100% fall negation when NOT sneaking ({@code !entity.isSuppressingBounce()}), Nether-safe. */
    SLIME_BLOCK(Items.SLIME_BLOCK, Blocks.SLIME_BLOCK, false, true, false, true, false, false, false, false),
    /** 100% fall negation via {@code makeStuckInBlock}, Nether-safe. */
    COBWEB(Items.COBWEB, Blocks.COBWEB, false, true, false, false, false, false, false, false),
    /** 100% fall negation as climbable, requires sturdy top landing face, Nether-safe. */
    TWISTING_VINES(Items.TWISTING_VINES, Blocks.TWISTING_VINES, false, true, false, false, false, true, false, false),
    /** 100% fall negation when sneaking on impact (enters climbable scaffolding), Nether-safe. */
    SCAFFOLDING(Items.SCAFFOLDING, Blocks.SCAFFOLDING, false, true, true, false, false, false, false, false),
    /** 100% fall negation via MC 26.3 Wind Charge impulse reset right before impact, Nether-safe. */
    WIND_CHARGE(Items.WIND_CHARGE, null, false, true, false, false, false, false, false, true),
    /** 80% fall-damage reduction ({@code 0.2f} multiplier), capped by {@code maxFallHeightHayBale}, Nether-safe. */
    HAY_BALE(Items.HAY_BLOCK, Blocks.HAY_BLOCK, false, true, false, false, false, false, true, false);

    public final Item item;
    public final Block placedBlock;
    public final boolean bucketPickup;
    public final boolean worksWhenWaterEvaporates;
    public final boolean requiresSneakOnLanding;
    public final boolean forbidsSneakOnLanding;
    public final boolean forbidsWaterloggableLanding;
    public final boolean requiresSturdyTop;
    public final boolean partialDamageReduction;
    public final boolean projectileBurst;

    MlgStrategy(
            Item item,
            Block placedBlock,
            boolean bucketPickup,
            boolean worksWhenWaterEvaporates,
            boolean requiresSneakOnLanding,
            boolean forbidsSneakOnLanding,
            boolean forbidsWaterloggableLanding,
            boolean requiresSturdyTop,
            boolean partialDamageReduction,
            boolean projectileBurst
    ) {
        this.item = item;
        this.placedBlock = placedBlock;
        this.bucketPickup = bucketPickup;
        this.worksWhenWaterEvaporates = worksWhenWaterEvaporates;
        this.requiresSneakOnLanding = requiresSneakOnLanding;
        this.forbidsSneakOnLanding = forbidsSneakOnLanding;
        this.forbidsWaterloggableLanding = forbidsWaterloggableLanding;
        this.requiresSturdyTop = requiresSturdyTop;
        this.partialDamageReduction = partialDamageReduction;
        this.projectileBurst = projectileBurst;
    }
}
