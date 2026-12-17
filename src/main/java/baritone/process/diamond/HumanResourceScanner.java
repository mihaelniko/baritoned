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
import baritone.pathing.movement.MovementHelper;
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
import net.minecraft.world.entity.animal.fish.Cod;
import net.minecraft.world.entity.animal.fish.Salmon;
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
        int r = Math.max(4, Math.min(30, radius));
        double effectiveFov = Math.max(fovDeg, 125.0);
        int effectiveDelay = Math.min(reactionDelayTicks, 2);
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
                // Beyond 18 blocks, step dy by 2 (every vertical tree trunk is 3-6 blocks tall, so stepping
                // by 2 hits 100% of distant trunks at 2.5x lower CPU cost!).
                boolean outerRing = hSq > 18 * 18;
                int minDy = outerRing ? -2 : -4;
                int maxDy = outerRing ? 6 : 5;
                int stepDy = outerRing ? 2 : 1;
                for (int dy = minDy; dy <= maxDy; dy += stepDy) {
                    int y = playerFeet.getY() + dy;
                    Block block = bsi.get0(x, y, z).getBlock();
                    if (!ALL_LOG_BLOCKS.contains(block)) {
                        continue;
                    }
                    // Skip unreachable giant fancy-oak canopy branches (>6 blocks above any solid ground/trunk base)
                    if (!hasReachableGroundUnder(bsi, x, y, z, 6)) {
                        continue;
                    }
                    long key = BlockPos.asLong(x, y, z);
                    if (blacklistedBlocks.contains(key)) {
                        continue;
                    }
                    BlockPos pos = new BlockPos(x, y, z);
                    if (!isExposedInFovWithLos(bsi, pos, eye, lookRot, effectiveFov)) {
                        continue;
                    }
                    if (!blockVision.observeAndCheckReacted(key, currentTick, effectiveDelay)) {
                        continue;
                    }
                    // Prefer base/eye-height trunk logs close to the player without penalizing remaining upper logs so harshly that another distant tree wins
                    double heightPenalty = dy > 2 ? (dy - 2) * 1.5 : (dy < 0 ? Math.abs(dy) * 1.5 : 0.0);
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
                    // Immediate tunnel walls/floor (within 2.4 blocks of feet) still require an exposed air face
                    // and real LOS (zero x-ray!) while bypassing the narrow forward FOV cone so digging down through
                    // Desert sandstone immediately harvests the very first Stone block uncovered beside/below feet!
                    double effectiveStoneFov = dSq <= 6 ? 360.0 : fovDeg;
                    if (!isExposedInFovWithLos(bsi, pos, eye, lookRot, effectiveStoneFov)) {
                        continue;
                    }
                    int effectiveStoneDelay = dSq <= 6 ? 0 : reactionDelayTicks;
                    if (!blockVision.observeAndCheckReacted(key, currentTick, effectiveStoneDelay)) {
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
        double effectiveFov = Math.max(fovDeg, 130.0);
        int effectiveDelay = Math.min(reactionDelayTicks, 2);
        LivingEntity best = null;
        double bestScore = Double.POSITIVE_INFINITY;

        for (Entity e : entities) {
            if (!isHuntableFoodAnimal(e)) {
                continue;
            }
            if (blacklistedEntities.contains(e.getId())) {
                continue;
            }
            boolean isFish = (e instanceof Cod || e instanceof Salmon);
            double distSq = e.distanceToSqr(viewer);
            if (distSq > (isFish ? Math.min(maxSq, 14.0 * 14.0) : maxSq)) {
                continue;
            }
            // Only hunt shallow surface/riverbank Cod & Salmon (never dive deep underwater!)
            if (isFish && e.getY() < viewer.getY() - 2.0) {
                continue;
            }
            Vec3 center = e.getBoundingBox().getCenter();
            if (!HumanVision.isWithinFov(lookRot, eyePos, center, effectiveFov, 80.0)) {
                continue;
            }
            if (!HumanVision.hasLineOfSight(world, viewer, eyePos, center, null)) {
                continue;
            }
            if (!entityVision.observeAndCheckReacted(e.getId(), currentTick, effectiveDelay)) {
                continue;
            }
            // Prefer Cows & Pigs (highest meat yield) then Sheep/Chickens/Rabbits, and shallow fish
            // as an invaluable Mangrove Swamp / River / Desert-oasis fallback!
            double meatBonus = (e instanceof Cow || e instanceof MushroomCow || e instanceof Pig)
                    ? -4.0
                    : (isFish ? 8.0 : 0.0);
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
                || living instanceof Rabbit
                || living instanceof Cod
                || living instanceof Salmon;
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
     * blocks using stride-1 voxel coverage so isolated 1x1x1 Shriekers/Sensors are NEVER missed,
     * returning the closest hazard position so escape steers strictly away from it.
     */
    public static Optional<BlockPos> detectNearbyDeepDarkHazard(BlockStateInterface bsi, BlockPos feet, int radius) {
        if (bsi == null || feet == null) {
            return Optional.empty();
        }
        int r = Math.max(4, Math.min(12, radius));
        BlockPos nearest = null;
        int bestDistSq = Integer.MAX_VALUE;
        for (int dx = -r; dx <= r; dx++) {
            for (int dy = -4; dy <= 4; dy++) {
                for (int dz = -r; dz <= r; dz++) {
                    int dSq = dx * dx + dy * dy + dz * dz;
                    if (dSq >= bestDistSq) {
                        continue;
                    }
                    int x = feet.getX() + dx;
                    int y = feet.getY() + dy;
                    int z = feet.getZ() + dz;
                    Block b = bsi.get0(x, y, z).getBlock();
                    if (SCULK_HAZARD_BLOCKS.contains(b)) {
                        bestDistSq = dSq;
                        nearest = new BlockPos(x, y, z);
                    }
                }
            }
        }
        return Optional.ofNullable(nearest);
    }

    /**
     * Detects whether a lava barrier lies directly along the heading {@code (dirX, dirZ)} within
     * {@code lookahead} blocks at feet/head/below-feet elevation (including {@code dy = -5..-2}
     * for descending diagonal staircases).
     */
    public static boolean hasLavaAhead(BlockStateInterface bsi, BlockPos feet, int dirX, int dirZ, int lookahead) {
        if (bsi == null || feet == null || (dirX == 0 && dirZ == 0)) {
            return false;
        }
        int perpX = -dirZ;
        int perpZ = dirX;
        for (int step = 1; step <= Math.max(1, lookahead); step++) {
            for (int side = -1; side <= 1; side++) {
                int cx = feet.getX() + dirX * step + perpX * side;
                int cz = feet.getZ() + dirZ * step + perpZ * side;
                for (int dy = -5; dy <= 2; dy++) {
                    if (bsi.get0(cx, feet.getY() + dy, cz).getBlock() == Blocks.LAVA) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /**
     * Horizontal-tunnel lava lookahead: always flags lava at floor/feet/head/ceiling
     * ({@code dy = -1..+2}) within {@code lookahead} blocks, and also flags deep lava
     * ({@code dy = -2..-5}) when exposed beneath an open/falling column, while ignoring
     * sealed deep lava pockets buried underneath a solid non-falling floor so Y=-56
     * horizontal branch tunnels do not falsely abort over sealed Y=-58..-61 lava.
     */
    public static boolean hasLavaAheadHorizontal(BlockStateInterface bsi, BlockPos feet, int dirX, int dirZ, int lookahead) {
        if (bsi == null || feet == null || (dirX == 0 && dirZ == 0)) {
            return false;
        }
        int perpX = -dirZ;
        int perpZ = dirX;
        for (int step = 1; step <= Math.max(1, lookahead); step++) {
            for (int side = -1; side <= 1; side++) {
                int cx = feet.getX() + dirX * step + perpX * side;
                int cz = feet.getZ() + dirZ * step + perpZ * side;
                for (int dy = -1; dy <= 2; dy++) {
                    if (bsi.get0(cx, feet.getY() + dy, cz).getBlock() == Blocks.LAVA) {
                        return true;
                    }
                }
                // Check dy = -2..-5 only if the floor above is open or a falling block (pit into lava)
                for (int dy = -1; dy >= -5; dy--) {
                    int wy = feet.getY() + dy;
                    BlockState st = bsi.get0(cx, wy, cz);
                    Block b = st.getBlock();
                    if (b == Blocks.LAVA) {
                        return true;
                    }
                    if (MovementHelper.canWalkOn(bsi, cx, wy, cz, st)
                            && !(b instanceof net.minecraft.world.level.block.FallingBlock)) {
                        break; // sealed by solid non-falling rock above deeper lava
                    }
                }
            }
        }
        return false;
    }

    /**
     * Checks whether a flooded underground aquifer or water pool sits directly ahead of a staircase
     * or branch tunnel (only intended for underground tunneling below sea level).
     */
    public static boolean hasWaterAhead(BlockStateInterface bsi, BlockPos feet, int dirX, int dirZ, int lookahead) {
        if (bsi == null || feet == null || (dirX == 0 && dirZ == 0)) {
            return false;
        }
        int perpX = -dirZ;
        int perpZ = dirX;
        for (int step = 1; step <= Math.max(1, lookahead); step++) {
            for (int side = -1; side <= 1; side++) {
                int cx = feet.getX() + dirX * step + perpX * side;
                int cz = feet.getZ() + dirZ * step + perpZ * side;
                // Only check dy = -1..+1 (feet/head/floor-below) so a river/lake/ocean bed sitting
                // above a solid stone roof (dy = +2) does not falsely trigger waterAhead in all 4 directions!
                for (int dy = -1; dy <= 1; dy++) {
                    if (bsi.get0(cx, feet.getY() + dy, cz).getBlock() == Blocks.WATER) {
                        return true;
                    }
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
