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

package baritone.process.elytra;

import baritone.api.utils.BetterBlockPos;
import baritone.api.utils.Pair;
import baritone.process.elytra.pathfinder.Chunk;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

public class ElytraSubproject1Test {

    @BeforeClass
    public static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    public void generatingPathFindUsesReadLockConcurrently() throws Exception {
        NetherPathfinderContext ctx = new NetherPathfinderContext(12345L, null, Level.NETHER, 0, 128, false);
        try {
            // Pre-populate air chunks via putChunk so pathFind finishes rapidly while generate=true
            ctx.context.putChunk(0, 0, new Chunk());
            ctx.context.putChunk(1, 0, new Chunk());
            ctx.context.putChunk(0, 1, new Chunk());
            ctx.context.putChunk(1, 1, new Chunk());

            // Hold readLock on this thread; generating pathFindAsync must acquire readLock (not writeLock)
            // and therefore complete without deadlocking against our held readLock.
            ctx.acquireReadLock();
            try {
                UnpackedSegment segment = ctx.pathFindAsync(new BlockPos(4, 64, 4), new BlockPos(20, 64, 20), true, false)
                        .get(5, TimeUnit.SECONDS);
                assertNotNull(segment);
                assertFalse(segment.collect().isEmpty());
            } finally {
                ctx.releaseReadLock();
            }
        } finally {
            ctx.destroy();
        }
    }

    @Test
    public void solvePitchFallsBackToSecondBestWhenTopDotFailsLOS() {
        List<ElytraBehavior.PitchResult> candidates = new ArrayList<>();
        // First candidate has the highest dot product (like goodPitch evaluated first),
        // which used to discard all subsequent candidates in the monotonic stack bug.
        candidates.add(new ElytraBehavior.PitchResult(0.0f, 0.99, List.of(Vec3.ZERO, new Vec3(1, 0, 0))));
        candidates.add(new ElytraBehavior.PitchResult(-10.0f, 0.85, List.of(Vec3.ZERO, new Vec3(1, 0.2, 0))));
        candidates.add(new ElytraBehavior.PitchResult(-20.0f, 0.92, List.of(Vec3.ZERO, new Vec3(1, 0.4, 0))));
        candidates.add(new ElytraBehavior.PitchResult(15.0f, 0.60, List.of(Vec3.ZERO, new Vec3(1, -0.3, 0))));

        // Top dot (0.99, pitch 0.0f) fails LOS; second-best (0.92, pitch -20.0f) passes LOS.
        ElytraBehavior.PitchResult selected = ElytraBehavior.selectBestVisiblePitch(
                candidates,
                r -> r.pitch != 0.0f
        );
        assertNotNull(selected);
        assertEquals(-20.0f, selected.pitch, 1e-5f);
        assertEquals(0.92, selected.dot, 1e-5);
    }

    @Test
    public void buildLimitTransitionUpHandlesZeroHorizontalDistanceAndSquaredThreshold() {
        BuildLimitPathFinder finder = new BuildLimitPathFinder(-64, 319, 384) {
            @Override
            public boolean isSkyClear(ChunkPos pos, int y) {
                return true;
            }
        };

        BetterBlockPos start = new BetterBlockPos(100, 70, 200);
        BetterBlockPos sameXZ = new BetterBlockPos(100, 350, 200);
        Pair<List<BetterBlockPos>, Boolean> transition = finder.generateTransitionUp(start, sameXZ);
        assertTrue(transition.second());
        assertEquals(1, transition.first().size());
        BetterBlockPos target = transition.first().get(0);
        // Should stay at start chunk's middle (104, y, 200), NOT collapse to (0, y, 0) from NaN cast
        ChunkPos startChunk = new ChunkPos(start.x >> 4, start.z >> 4);
        BlockPos expectedMiddle = startChunk.getMiddleBlockPosition(0);
        assertEquals(expectedMiddle.getX(), target.x);
        assertEquals(expectedMiddle.getZ(), target.z);

        // Verify failed transition down uses 32*32 (1024) squared distance threshold
        BlockPos dst = new BlockPos(20, 70, 20);
        // distance = 20 -> distSq = 400 <= 1024 -> clamp Y to worldMaxY (319)
        assertEquals(new BetterBlockPos(20, 319, 20), BuildLimitPathFinder.resolveFailedTransitionDownDest(dst, 20 * 20, 319));
        // distance = 32 -> distSq = 1024 <= 1024 -> clamp Y to worldMaxY (319)
        assertEquals(new BetterBlockPos(20, 319, 20), BuildLimitPathFinder.resolveFailedTransitionDownDest(dst, 32 * 32, 319));
        // distance = 33 -> distSq = 1089 > 1024 -> keep dst directly
        assertEquals(new BetterBlockPos(20, 70, 20), BuildLimitPathFinder.resolveFailedTransitionDownDest(dst, 33 * 33, 319));
    }
}
