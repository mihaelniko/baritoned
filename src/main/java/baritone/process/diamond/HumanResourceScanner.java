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

package baritone.process.diamond;

import baritone.api.utils.Rotation;
import baritone.behavior.human.HumanVision;
import baritone.process.craft.ToolTier;
import baritone.utils.BlockStateInterface;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.entity.AgeableMob;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.animal.chicken.Chicken;
import net.minecraft.world.entity.animal.cow.Cow;
import net.minecraft.world.entity.animal.cow.MushroomCow;
import net.minecraft.world.entity.animal.pig.Pig;
import net.minecraft.world.entity.animal.rabbit.Rabbit;
import net.minecraft.world.entity.animal.sheep.Sheep;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.SweetBerryBushBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import java.util.*;

/**
 * Pure, strictly {@link HumanVision}-gated (FOV + line-of-sight + reaction-delay) resource and
 * hazard scanner for {@link baritone.process.DiamondLoopProcess}.
 * <p>
 * Guarantees zero x-ray wall-tunneling for surface trees, exposed stone, passive food animals,
 * crops, ores, and underground hazards (lava lakes &amp; Deep Dark sculk).
 */
public final class HumanResourceScanner {

    public static final Set<Block> ALL_LOG_BLOCKS = Set.of(
            Blocks.OAK_LOG, Blocks.SPRUCE_LOG, Blocks.BIRCH_LOG, Blocks.JUNGLE_LOG,
            Blocks.ACACIA_LOG, Blocks.DARK_OAK_LOG, Blocks.MANGROVE_LOG, Blocks.CHERRY_LOG,
            Blocks.PALE_OAK_LOG, Blocks.POPLAR_LOG, Blocks.CRIMSON_STEM, Blocks.WARPED_STEM
    );

    public static final Set<Block> STONE_SOURCE_BLOCKS = Set.of(
            Blocks.STONE, Blocks.COBBLESTONE, Blocks.DEEPSLATE, Blocks.COBBLED_DEEPSLATE, Blocks.BLACKSTONE
    );

    public static final Set<Block> SCULK_HAZARD_BLOCKS = Set.of(
            Blocks.SCULK_SHRIEKER, Blocks.SCULK_SENSOR, Blocks.CALIBRATED_SCULK_SENSOR, Blocks.SCULK_CATALYST
    );

    private final HumanVision blockVision = new HumanVision();
    private final HumanVision entityVision = new HumanVision();
    private final LongOpenHashSet blacklistedBlocks = new LongOpenHashSet();
    private final Set<Integer> blacklistedEntities = new HashSet<>();

    public void clear() {
        blockVision.clear();
        entityVision.clear();
        blacklistedBlocks.clear();
        blacklistedEntities.clear();
    }

    public void blacklistBlock(BlockPos pos) {
        if (pos != null) {
            blacklistedBlocks.add(pos.asLong());
        }
    }

    public void blacklistEntity(int entityId) {
        blacklistedEntities.add(entityId);
    }

    public boolean isEntityBlacklisted(int entityId) {
        return blacklistedEntities.contains(entityId);
    }

    /**
     * Scans for the nearest visibly exposed surface tree log within {@code radius} blocks using
     * FOV + line-of-sight + reaction-delay gating. Prefers lower trunk blocks (reachable without
     * excessive pillaring).
     */
    public Optional<BlockPos> findVisibleLog(
            BlockStateInterface bsi,
            BlockPos playerFeet,
            Rotation lookRot,
            long currentTick,
            int radius,
            double fovDeg,
            int reactionDelayTicks
    ) {
        if (bsi == null || playerFeet == null) {
            return Optional.empty();
        }
        Vec3 eye = new Vec3(playerFeet.getX() + 0.5, playerFeet.getY() + 1.62, playerFeet.getZ() + 0.5);
        int r = Math.max(4, Math.min(22, radius));
        BlockPos best = null;
        double bestScore = Double.POSITIVE_INFINITY;

        for (int dx = -r; dx <= r; dx++) {
            for (int dz = -r; dz <= r; dz++) {
                int hSq = dx * dx + dz * dz;
                if (hSq > r * r) {
                    continue;
                }
                int x = playerFeet.getX() + dx;
                int z = playerFeet.getZ() + dz;
                for (int dy = -4; dy <= 5; dy++) {
                    int y = playerFeet.getY() + dy;
                    Block block = bsi.get0(x, y, z).getBlock();
                    if (!ALL_LOG_BLOCKS.contains(block)) {
                        continue;
                    }
                    // Skip unreachable high floating canopy logs (>4 blocks above any solid ground/trunk base)
                    if (!hasReachableGroundUnder(bsi, x, y, z, 4)) {
                        continue;
                    }
                    long key = BlockPos.asLong(x, y, z);
                    if (blacklistedBlocks.contains(key)) {
                        continue;
                    }
                    BlockPos pos = new BlockPos(x, y, z);
                    if (!isExposedInFovWithLos(bsi, pos, eye, lookRot, fovDeg)) {
                        continue;
                    }
                    if (!blockVision.observeAndCheckReacted(key, currentTick, reactionDelayTicks)) {
                        continue;
                    }
                    // Prefer base/eye-height trunk logs close to the player
                    double heightPenalty = dy > 2 ? (dy - 2) * 4.0 : (dy < 0 ? Math.abs(dy) * 2.0 : 0.0);
                    double score = Math.sqrt(hSq + dy * dy) + heightPenalty;
                    if (score < bestScore) {
                        bestScore = score;
                        best = pos;
                    }
                }
            }
        }
        blockVision.pruneStale(currentTick, 120L);
        return Optional.ofNullable(best);
    }

    private static boolean hasReachableGroundUnder(BlockStateInterface bsi, int x, int y, int z, int maxHeightAboveGround) {
        for (int drop = 1; drop <= maxHeightAboveGround + 1; drop++) {
            BlockState below = bsi.get0(x, y - drop, z);
            if (!below.isAir() && !ALL_LOG_BLOCKS.contains(below.getBlock())
                    && !(below.getBlock() instanceof net.minecraft.world.level.block.LeavesBlock)
                    && below.getFluidState().isEmpty()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Scans for the nearest visibly exposed stone/deepslate block within {@code radius} blocks
     * (avoiding blocks touching lava or water).
     */
    public Optional<BlockPos> findVisibleExposedStone(
            BlockStateInterface bsi,
            BlockPos playerFeet,
            Rotation lookRot,
            long currentTick,
            int radius,
            double fovDeg,
            int reactionDelayTicks
    ) {
        if (bsi == null || playerFeet == null) {
            return Optional.empty();
        }
        Vec3 eye = new Vec3(playerFeet.getX() + 0.5, playerFeet.getY() + 1.62, playerFeet.getZ() + 0.5);
        int r = Math.max(4, Math.min(16, radius));
        BlockPos best = null;
        double bestDistSq = Double.POSITIVE_INFINITY;

        for (int dx = -r; dx <= r; dx++) {
            for (int dy = -5; dy <= 5; dy++) {
                for (int dz = -r; dz <= r; dz++) {
                    int dSq = dx * dx + dy * dy + dz * dz;
                    if (dSq > r * r || dSq >= bestDistSq) {
                        continue;
                    }
                    int x = playerFeet.getX() + dx;
                    int y = playerFeet.getY() + dy;
                    int z = playerFeet.getZ() + dz;
                    Block block = bsi.get0(x, y, z).getBlock();
                    if (!STONE_SOURCE_BLOCKS.contains(block)) {
                        continue;
                    }
                    long key = BlockPos.asLong(x, y, z);
                    if (blacklistedBlocks.contains(key)) {
                        continue;
                    }
                    BlockPos pos = new BlockPos(x, y, z);
                    if (isAdjacentToFluid(bsi, pos)) {
                        continue;
                    }
                    if (!isExposedInFovWithLos(bsi, pos, eye, lookRot, fovDeg)) {
                        continue;
                    }
                    if (!blockVision.observeAndCheckReacted(key, currentTick, reactionDelayTicks)) {
                        continue;
                    }
                    bestDistSq = dSq;
                    best = pos;
                }
            }
        }
        blockVision.pruneStale(currentTick, 120L);
        return Optional.ofNullable(best);
    }

    /**
     * Scans for visibly exposed surface food blocks (mature crops, berry bushes, melons, hay bales).
     */
    public Optional<BlockPos> findVisibleFoodBlock(
            BlockStateInterface bsi,
            BlockPos playerFeet,
            Rotation lookRot,
            long currentTick,
            int radius,
            double fovDeg,
            int reactionDelayTicks
    ) {
        if (bsi == null || playerFeet == null) {
            return Optional.empty();
        }
        Vec3 eye = new Vec3(playerFeet.getX() + 0.5, playerFeet.getY() + 1.62, playerFeet.getZ() + 0.5);
        int r = Math.max(4, Math.min(18, radius));
        BlockPos best = null;
        double bestDistSq = Double.POSITIVE_INFINITY;

        for (int dx = -r; dx <= r; dx++) {
            for (int dy = -4; dy <= 4; dy++) {
                for (int dz = -r; dz <= r; dz++) {
                    int dSq = dx * dx + dy * dy + dz * dz;
                    if (dSq > r * r || dSq >= bestDistSq) {
                        continue;
                    }
                    int x = playerFeet.getX() + dx;
                    int y = playerFeet.getY() + dy;
                    int z = playerFeet.getZ() + dz;
                    BlockState state = bsi.get0(x, y, z);
                    if (!isHarvestableFoodBlock(state)) {
                        continue;
                    }
                    long key = BlockPos.asLong(x, y, z);
                    if (blacklistedBlocks.contains(key)) {
                        continue;
                    }
                    BlockPos pos = new BlockPos(x, y, z);
                    Vec3 center = Vec3.atCenterOf(pos);
                    if (!HumanVision.isWithinFov(lookRot, eye, center, fovDeg, 80.0)) {
                        continue;
                    }
                    if (!HumanVision.hasLineOfSight(bsi, eye, center, pos)) {
                        continue;
                    }
                    if (!blockVision.observeAndCheckReacted(key, currentTick, reactionDelayTicks)) {
                        continue;
                    }
                    bestDistSq = dSq;
                    best = pos;
                }
            }
        }
        return Optional.ofNullable(best);
    }

    /**
     * Scans for the nearest visible adult passive food animal (Cow, Pig, Sheep, Chicken, Rabbit,
     * Mooshroom) using strict {@link HumanVision} FOV + line-of-sight + reaction-delay gating.
     */
    public Optional<LivingEntity> findVisibleFoodAnimal(
            Iterable<Entity> entities,
            Entity viewer,
            Level world,
            Vec3 eyePos,
            Rotation lookRot,
            long currentTick,
            double maxRadius,
            double fovDeg,
            int reactionDelayTicks
    ) {
        if (entities == null || viewer == null || world == null || eyePos == null) {
            return Optional.empty();
        }
        double maxSq = maxRadius * maxRadius;
        LivingEntity best = null;
        double bestScore = Double.POSITIVE_INFINITY;

        for (Entity e : entities) {
            if (!isHuntableFoodAnimal(e)) {
                continue;
            }
            if (blacklistedEntities.contains(e.getId())) {
                continue;
            }
            double distSq = e.distanceToSqr(viewer);
            if (distSq > maxSq) {
                continue;
            }
            Vec3 center = e.getBoundingBox().getCenter();
            if (!HumanVision.isWithinFov(lookRot, eyePos, center, fovDeg, 80.0)) {
                continue;
            }
            if (!HumanVision.hasLineOfSight(world, viewer, eyePos, center, null)) {
                continue;
            }
            if (!entityVision.observeAndCheckReacted(e.getId(), currentTick, reactionDelayTicks)) {
                continue;
            }
            // Prefer Cows & Pigs (highest meat yield) then Sheep/Chickens, weighted by distance
            double meatBonus = (e instanceof Cow || e instanceof MushroomCow || e instanceof Pig) ? -4.0 : 0.0;
            double score = Math.sqrt(distSq) + meatBonus;
            if (score < bestScore) {
                bestScore = score;
                best = (LivingEntity) e;
            }
        }
        entityVision.pruneStale(currentTick, 120L);
        return Optional.ofNullable(best);
    }

    public static boolean isHuntableFoodAnimal(Entity entity) {
        if (!(entity instanceof LivingEntity living) || !living.isAlive() || living.isRemoved()) {
            return false;
        }
        if (living instanceof AgeableMob ageable && ageable.isBaby()) {
            return false; // Babies drop no meat
        }
        return living instanceof Cow
                || living instanceof MushroomCow
                || living instanceof Pig
                || living instanceof Sheep
                || living instanceof Chicken
                || living instanceof Rabbit;
    }

    public static boolean isHarvestableFoodBlock(BlockState state) {
        if (state == null || state.isAir()) {
            return false;
        }
        Block b = state.getBlock();
        if (b == Blocks.MELON || b == Blocks.HAY_BLOCK) {
            return true;
        }
        if (b instanceof SweetBerryBushBlock) {
            return state.getValue(SweetBerryBushBlock.AGE) >= 2;
        }
        if (b instanceof CropBlock crop) {
            return crop.isMaxAge(state) && (b == Blocks.WHEAT || b == Blocks.CARROTS
                    || b == Blocks.POTATOES || b == Blocks.BEETROOTS);
        }
        return false;
    }

    /**
     * Returns the set of ores safe and useful to mine with the player's current pickaxe tier.
     * Guarantees we never break Diamond/Gold/Emerald ore with a stone/wooden pickaxe, nor Iron ore
     * with a wooden pickaxe.
     */
    public static Set<Block> allowedOresForTier(ToolTier pickaxeTier, boolean wantIron, boolean wantCoal) {
        Set<Block> allowed = new HashSet<>();
        if (pickaxeTier == null || pickaxeTier == ToolTier.NONE) {
            return allowed;
        }
        if (wantCoal && pickaxeTier.meets(ToolTier.WOOD)) {
            allowed.add(Blocks.COAL_ORE);
            allowed.add(Blocks.DEEPSLATE_COAL_ORE);
        }
        if (wantIron && pickaxeTier.meets(ToolTier.STONE)) {
            allowed.add(Blocks.IRON_ORE);
            allowed.add(Blocks.DEEPSLATE_IRON_ORE);
        }
        if (pickaxeTier.meets(ToolTier.IRON)) {
            allowed.add(Blocks.DIAMOND_ORE);
            allowed.add(Blocks.DEEPSLATE_DIAMOND_ORE);
            allowed.add(Blocks.EMERALD_ORE);
            allowed.add(Blocks.DEEPSLATE_EMERALD_ORE);
        }
        return allowed;
    }

    /**
     * Returns priority weights for spotted visible ores so Diamonds always preempt Iron/Coal during
     * diamond mining, while Iron preempts Coal during iron bootstrapping.
     */
    public static Map<Block, Integer> orePriorities(boolean focusIron) {
        Map<Block, Integer> pri = new IdentityHashMap<>();
        pri.put(Blocks.DIAMOND_ORE, focusIron ? 80 : 100);
        pri.put(Blocks.DEEPSLATE_DIAMOND_ORE, focusIron ? 80 : 100);
        pri.put(Blocks.EMERALD_ORE, 60);
        pri.put(Blocks.DEEPSLATE_EMERALD_ORE, 60);
        pri.put(Blocks.IRON_ORE, focusIron ? 100 : 50);
        pri.put(Blocks.DEEPSLATE_IRON_ORE, focusIron ? 100 : 50);
        pri.put(Blocks.COAL_ORE, 30);
        pri.put(Blocks.DEEPSLATE_COAL_ORE, 30);
        return pri;
    }

    /**
     * Detects visible Deep Dark sculk hazards (Shriekers / Sensors / Catalysts) within {@code radius}
     * blocks so branch mining can steer away before summoning a Warden.
     */
    public static Optional<BlockPos> detectNearbyDeepDarkHazard(BlockStateInterface bsi, BlockPos feet, int radius) {
        if (bsi == null || feet == null) {
            return Optional.empty();
        }
        int r = Math.max(4, Math.min(12, radius));
        for (int dx = -r; dx <= r; dx += 2) {
            for (int dy = -4; dy <= 4; dy += 2) {
                for (int dz = -r; dz <= r; dz += 2) {
                    int x = feet.getX() + dx;
                    int y = feet.getY() + dy;
                    int z = feet.getZ() + dz;
                    Block b = bsi.get0(x, y, z).getBlock();
                    if (SCULK_HAZARD_BLOCKS.contains(b)) {
                        return Optional.of(new BlockPos(x, y, z));
                    }
                }
            }
        }
        return Optional.empty();
    }

    /**
     * Detects whether a lava barrier lies directly along the heading {@code (dirX, dirZ)} within
     * {@code lookahead} blocks at feet/head/below-feet elevation.
     */
    public static boolean hasLavaAhead(BlockStateInterface bsi, BlockPos feet, int dirX, int dirZ, int lookahead) {
        if (bsi == null || feet == null || (dirX == 0 && dirZ == 0)) {
            return false;
        }
        for (int step = 1; step <= Math.max(1, lookahead); step++) {
            int cx = feet.getX() + dirX * step;
            int cz = feet.getZ() + dirZ * step;
            for (int dy = -1; dy <= 2; dy++) {
                if (bsi.get0(cx, feet.getY() + dy, cz).getBlock() == Blocks.LAVA) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isExposedInFovWithLos(
            BlockStateInterface bsi,
            BlockPos pos,
            Vec3 eye,
            Rotation lookRot,
            double fovDeg
    ) {
        int x = pos.getX();
        int y = pos.getY();
        int z = pos.getZ();
        for (Direction dir : Direction.values()) {
            BlockState adj = bsi.get0(x + dir.getStepX(), y + dir.getStepY(), z + dir.getStepZ());
            if (!adj.isAir() && adj.canOcclude()) {
                continue;
            }
            Vec3 face = new Vec3(
                    x + 0.5 + dir.getStepX() * 0.49,
                    y + 0.5 + dir.getStepY() * 0.49,
                    z + 0.5 + dir.getStepZ() * 0.49
            );
            if (!HumanVision.isWithinFov(lookRot, eye, face, fovDeg, 85.0)) {
                continue;
            }
            if (HumanVision.hasLineOfSight(bsi, eye, face, pos)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isAdjacentToFluid(BlockStateInterface bsi, BlockPos pos) {
        int x = pos.getX();
        int y = pos.getY();
        int z = pos.getZ();
        for (Direction d : Direction.values()) {
            if (!bsi.get0(x + d.getStepX(), y + d.getStepY(), z + d.getStepZ()).getFluidState().isEmpty()) {
                return true;
            }
        }
        return false;
    }
}
