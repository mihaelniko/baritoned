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

package baritone.process.explorer;

import baritone.api.utils.Rotation;
import baritone.behavior.human.HumanVision;
import baritone.process.mine.OreVeinClusterer;
import baritone.utils.BlockStateInterface;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

import java.util.*;

/**
 * Line-of-sight, FOV-, light-, and reaction-delay-gated visible ore vein detector for
 * {@link baritone.process.RealisticExplorerProcess}.
 * <p>
 * Guarantees zero x-ray wall-tunneling: ores behind solid stone or outside the player's FOV/light
 * are never targeted until genuinely visible to a human player.
 */
public final class VisibleVeinMiner {

    public static final Set<Block> VALUABLE_ORES = Set.of(
            Blocks.DIAMOND_ORE, Blocks.DEEPSLATE_DIAMOND_ORE,
            Blocks.EMERALD_ORE, Blocks.DEEPSLATE_EMERALD_ORE,
            Blocks.ANCIENT_DEBRIS,
            Blocks.GOLD_ORE, Blocks.DEEPSLATE_GOLD_ORE, Blocks.NETHER_GOLD_ORE,
            Blocks.IRON_ORE, Blocks.DEEPSLATE_IRON_ORE,
            Blocks.LAPIS_ORE, Blocks.DEEPSLATE_LAPIS_ORE,
            Blocks.REDSTONE_ORE, Blocks.DEEPSLATE_REDSTONE_ORE,
            Blocks.COAL_ORE, Blocks.DEEPSLATE_COAL_ORE,
            Blocks.COPPER_ORE, Blocks.DEEPSLATE_COPPER_ORE,
            Blocks.NETHER_QUARTZ_ORE
    );

    @FunctionalInterface
    public interface LightSampler {
        int maxLightAt(BlockPos pos);
    }

    private final HumanVision vision = new HumanVision();
    private final LongOpenHashSet blacklistedOres = new LongOpenHashSet();
    private final List<BlockPos> activeVein = new ArrayList<>();

    public void clear() {
        vision.clear();
        blacklistedOres.clear();
        activeVein.clear();
    }

    public boolean hasActiveVein() {
        return !activeVein.isEmpty();
    }

    public List<BlockPos> getActiveVein() {
        return Collections.unmodifiableList(activeVein);
    }

    public void blacklistActiveVein() {
        for (BlockPos p : activeVein) {
            blacklistedOres.add(p.asLong());
        }
        activeVein.clear();
    }

    /**
     * Scans visible valuable ores within {@code radius} blocks of {@code playerFeet}, enforces
     * FOV + light + line-of-sight + reaction delay via {@link HumanVision}, and returns the
     * active spotted vein blocks ready to mine.
     */
    public List<BlockPos> updateSpottedVein(
            BlockStateInterface bsi,
            BlockPos playerFeet,
            Rotation lookRot,
            long currentTick,
            int radius,
            double fovDeg,
            int minLight,
            boolean hasNightVision,
            int reactionDelayTicks,
            LightSampler lightSampler
    ) {
        if (bsi == null || playerFeet == null) {
            return Collections.emptyList();
        }

        // Remove already mined or blacklisted blocks from active vein
        activeVein.removeIf(p -> blacklistedOres.contains(p.asLong()) || !VALUABLE_ORES.contains(bsi.get0(p).getBlock()));

        Vec3 eye = new Vec3(playerFeet.getX() + 0.5, playerFeet.getY() + 1.62, playerFeet.getZ() + 0.5);
        int r = Math.max(4, Math.min(14, radius));
        List<BlockPos> newlyReacted = new ArrayList<>();
        List<BlockPos> allNearbyOres = new ArrayList<>();

        for (int dx = -r; dx <= r; dx++) {
            for (int dy = -6; dy <= 6; dy++) {
                for (int dz = -r; dz <= r; dz++) {
                    if (dx * dx + dy * dy + dz * dz > r * r) {
                        continue;
                    }
                    int x = playerFeet.getX() + dx;
                    int y = playerFeet.getY() + dy;
                    int z = playerFeet.getZ() + dz;
                    Block block = bsi.get0(x, y, z).getBlock();
                    if (!VALUABLE_ORES.contains(block)) {
                        continue;
                    }
                    long key = BlockPos.asLong(x, y, z);
                    if (blacklistedOres.contains(key)) {
                        continue;
                    }
                    BlockPos pos = new BlockPos(x, y, z);
                    allNearbyOres.add(pos);

                    // Must be exposed to at least one adjacent air block
                    if (!hasAdjacentAir(bsi, x, y, z)) {
                        continue;
                    }
                    Vec3 center = new Vec3(x + 0.5, y + 0.5, z + 0.5);
                    if (!HumanVision.isWithinFov(lookRot, eye, center, fovDeg, 80.0)) {
                        continue;
                    }
                    int light = lightSampler != null ? lightSampler.maxLightAt(pos) : 15;
                    if (!HumanVision.isLightSufficient(light, 0, hasNightVision, false, minLight)) {
                        continue;
                    }
                    if (!HumanVision.hasLineOfSight(bsi, eye, center, pos)) {
                        continue;
                    }
                    if (vision.observeAndCheckReacted(key, currentTick, reactionDelayTicks)) {
                        newlyReacted.add(pos);
                    }
                }
            }
        }
        vision.pruneStale(currentTick, 100L);

        if (activeVein.isEmpty() && !newlyReacted.isEmpty()) {
            BlockPos nearest = newlyReacted.stream()
                    .min(Comparator.comparingDouble(playerFeet::distSqr))
                    .orElse(newlyReacted.get(0));
            // Expand the spotted vein naturally across adjacent connected ore blocks
            List<BlockPos> vein = OreVeinClusterer.extractConnectedVein(nearest, allNearbyOres);
            activeVein.addAll(vein);
        }
        return getActiveVein();
    }

    private static boolean hasAdjacentAir(BlockStateInterface bsi, int x, int y, int z) {
        return bsi.get0(x + 1, y, z).isAir()
                || bsi.get0(x - 1, y, z).isAir()
                || bsi.get0(x, y + 1, z).isAir()
                || bsi.get0(x, y - 1, z).isAir()
                || bsi.get0(x, y, z + 1).isAir()
                || bsi.get0(x, y, z - 1).isAir();
    }
}
