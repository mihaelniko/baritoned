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

package baritone.process.craft;

import net.minecraft.world.level.block.Block;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Specification of how a raw material item can be gathered from world blocks, including the
 * minimum pickaxe harvest tier required and whether ore-vein clustering should be preferred.
 */
public final class GatherSourceSpec {

    private final List<Block> sourceBlocks;
    private final ToolTier minPickaxeTier;
    private final boolean preferVeinClustering;

    public GatherSourceSpec(List<Block> sourceBlocks, ToolTier minPickaxeTier, boolean preferVeinClustering) {
        this.sourceBlocks = sourceBlocks == null
                ? Collections.emptyList()
                : Collections.unmodifiableList(new ArrayList<>(sourceBlocks));
        this.minPickaxeTier = minPickaxeTier == null ? ToolTier.NONE : minPickaxeTier;
        this.preferVeinClustering = preferVeinClustering;
    }

    public List<Block> sourceBlocks() {
        return sourceBlocks;
    }

    public ToolTier minPickaxeTier() {
        return minPickaxeTier;
    }

    public boolean preferVeinClustering() {
        return preferVeinClustering;
    }
}
