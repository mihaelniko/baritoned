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
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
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

                    // Must have at least one exposed face (adjacent air or non-occluding block)
                    // that is illuminated, inside the player's FOV, and has clear line-of-sight.
                    if (!isAnyExposedFaceVisible(bsi, pos, eye, lookRot, fovDeg, minLight, hasNightVision, lightSampler)) {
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

    private static boolean isAnyExposedFaceVisible(
            BlockStateInterface bsi,
            BlockPos pos,
            Vec3 eye,
            Rotation lookRot,
            double fovDeg,
            int minLight,
            boolean hasNightVision,
            LightSampler lightSampler
    ) {
        int x = pos.getX();
        int y = pos.getY();
        int z = pos.getZ();
        int selfLight = lightSampler != null ? lightSampler.maxLightAt(pos) : 15;
        for (Direction dir : Direction.values()) {
            int nx = x + dir.getStepX();
            int ny = y + dir.getStepY();
            int nz = z + dir.getStepZ();
            BlockState adjState = bsi.get0(nx, ny, nz);
            if (!adjState.isAir() && adjState.canOcclude()) {
                continue;
            }
            // In Minecraft, opaque full blocks report brightness 0 at their own BlockPos,
            // so evaluate light at the exposed adjacent air/non-occluding block too.
            int light = lightSampler != null
                    ? Math.max(selfLight, lightSampler.maxLightAt(new BlockPos(nx, ny, nz)))
                    : 15;
            if (!HumanVision.isLightSufficient(light, 0, hasNightVision, false, minLight)) {
                continue;
            }
            // Test FOV and line-of-sight against the exposed face (just inside pos) so flush
            // wall ores in 1-wide tunnels are not falsely occluded by neighboring wall stone.
            Vec3 facePoint = new Vec3(
                    x + 0.5 + dir.getStepX() * 0.49,
                    y + 0.5 + dir.getStepY() * 0.49,
                    z + 0.5 + dir.getStepZ() * 0.49
            );
            if (!HumanVision.isWithinFov(lookRot, eye, facePoint, fovDeg, 80.0)) {
                continue;
            }
            if (HumanVision.hasLineOfSight(bsi, eye, facePoint, pos)) {
                return true;
            }
        }
        return false;
    }
}
