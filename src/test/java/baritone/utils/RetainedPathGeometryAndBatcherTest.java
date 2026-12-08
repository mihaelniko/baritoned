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

package baritone.utils;

import baritone.api.utils.BetterBlockPos;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

public class RetainedPathGeometryAndBatcherTest {

    @Test
    public void retainedGeometryMergesCollinearRunsAndMatchesRibbonMath() {
        // 5 blocks east (0..5), then 3 blocks north (0..-3)
        List<BetterBlockPos> path = new ArrayList<>();
        for (int x = 0; x <= 5; x++) {
            path.add(new BetterBlockPos(x, 64, 0));
        }
        for (int z = -1; z >= -3; z--) {
            path.add(new BetterBlockPos(5, 64, z));
        }

        RetainedPathGeometry cache = new RetainedPathGeometry();

        // 1. Line mode, no fade -> exactly 2 merged segments
        RetainedPathGeometry.Mesh lineMesh = cache.getOrBuild(path, 0, 0.5D, true, false, 10, 20);
        assertEquals(2, lineMesh.segmentCount);
        assertNull(lineMesh.alpha);

        // Segment 0: (0.5, 64.5, 0.5) -> (5.5, 64.5, 0.5), normal (+1, 0, 0)
        assertEquals(0.5, lineMesh.x1[0], 1e-9);
        assertEquals(64.5, lineMesh.y1[0], 1e-9);
        assertEquals(0.5, lineMesh.z1[0], 1e-9);
        assertEquals(5.5, lineMesh.x2[0], 1e-9);
        assertEquals(64.5, lineMesh.y2[0], 1e-9);
        assertEquals(0.5, lineMesh.z2[0], 1e-9);
        assertEquals(1.0F, lineMesh.nx[0], 1e-6F);
        assertEquals(0.0F, lineMesh.ny[0], 1e-6F);
        assertEquals(0.0F, lineMesh.nz[0], 1e-6F);

        // Segment 1: (5.5, 64.5, 0.5) -> (5.5, 64.5, -2.5), normal (0, 0, -1)
        assertEquals(5.5, lineMesh.x1[1], 1e-9);
        assertEquals(0.5, lineMesh.z1[1], 1e-9);
        assertEquals(5.5, lineMesh.x2[1], 1e-9);
        assertEquals(-2.5, lineMesh.z2[1], 1e-9);
        assertEquals(0.0F, lineMesh.nx[1], 1e-6F);
        assertEquals(-1.0F, lineMesh.nz[1], 1e-6F);

        // Repeated call with identical inputs hits cache (same instance)
        assertSame(lineMesh, cache.getOrBuild(path, 0, 0.5D, true, false, 10, 20));

        // 2. Ribbon mode (renderAsLine = false) emits 4 segments per merged run (8 total)
        RetainedPathGeometry.Mesh ribbon = cache.getOrBuild(path, 0, 0.5D, false, false, 10, 20);
        assertEquals(8, ribbon.segmentCount);
        assertEquals(64.5, ribbon.y1[0], 1e-9);
        assertEquals(64.5 + RetainedPathGeometry.RIBBON_EXTRA_HEIGHT, ribbon.y2[1], 1e-9);
        assertEquals(-1.0F, ribbon.nx[2], 1e-6F); // top ribbon runs end -> start
        assertEquals(-1.0F, ribbon.ny[3], 1e-6F); // start vertical post runs top -> bottom

        // 3. Advancing startIndex invalidates and produces trimmed mesh
        RetainedPathGeometry.Mesh advanced = cache.getOrBuild(path, 5, 0.5D, true, false, 10, 20);
        assertNotSame(lineMesh, advanced);
        assertEquals(1, advanced.segmentCount);
        assertEquals(5.5, advanced.x1[0], 1e-9);
        assertEquals(-2.5, advanced.z2[0], 1e-9);
    }

    @Test
    public void retainedGeometryComputesExactFadeOutAlphasAndCutoff() {
        List<BetterBlockPos> straight = new ArrayList<>();
        for (int x = 0; x <= 30; x++) {
            straight.add(new BetterBlockPos(x, 64, 0));
        }
        RetainedPathGeometry cache = new RetainedPathGeometry();
        RetainedPathGeometry.Mesh faded = cache.getOrBuild(straight, 0, 0.5D, true, true, 10, 20);
        assertNotNull(faded.alpha);
        // Collinear merges 0..9 (since next+1 < fadeStart=10), then 1-step segments for i=9..20, stopping at i > 20
        assertEquals(0.4F, faded.alpha[0], 1e-6F);
        // Last emitted segment is at i = 20 with alpha = 0.4 * (1 - 10/10) = 0.0
        assertEquals(0.0F, faded.alpha[faded.segmentCount - 1], 1e-6F);
        // Must not emit segments past fadeEnd (x = 21)
        assertEquals(21.5, faded.x2[faded.segmentCount - 1], 1e-9);
    }

    @Test
    public void renderBatcherMergesSharedDrawsAndSubmitsOncePerFrame() {
        List<String> createdDraws = new ArrayList<>();
        List<List<String>> submittedBatches = new ArrayList<>();

        RenderBatcher.Backend<String, String, String> backend = new RenderBatcher.Backend<>() {
            int seq = 0;

            @Override
            public String appendLinesDraw() {
                String d = "lines#" + (++seq);
                createdDraws.add(d);
                return d;
            }

            @Override
            public String appendQuadsDraw() {
                String d = "quads#" + (++seq);
                createdDraws.add(d);
                return d;
            }

            @Override
            public String getVertexBuilder(String draw) {
                return "builder(" + draw + ")";
            }

            @Override
            public String linesRenderType(boolean ignoreDepth) {
                return ignoreDepth ? "RT_LINES_NO_DEPTH" : "RT_LINES_DEPTH";
            }

            @Override
            public void submitBatch(List<RenderBatcher.QueuedDraw<String, String>> draws) {
                List<String> batch = new ArrayList<>();
                for (RenderBatcher.QueuedDraw<String, String> q : draws) {
                    batch.add(q.draw + ":" + q.renderType);
                }
                submittedBatches.add(batch);
            }
        };

        RenderBatcher<String, String, String> batcher = new RenderBatcher<>(backend);

        // 1. Empty batched frame issues zero GPU calls
        batcher.beginFrame(true);
        batcher.flushFrame();
        assertTrue(createdDraws.isEmpty());
        assertTrue(submittedBatches.isEmpty());

        // 2. Active batched frame merges multiple shared draws by depth and submits beacons in 1 batch
        batcher.beginFrame(true);
        String b1 = batcher.startSharedLines(true);
        batcher.endLines(true);
        String b2 = batcher.startSharedLines(true);
        batcher.endLines(true);
        assertEquals("Same no-depth shared draw must be reused across callers", b1, b2);

        String b3 = batcher.startSharedLines(false);
        batcher.endLines(false);
        String b4 = batcher.startSharedLines(false);
        batcher.endLines(false);
        assertEquals("Same depth-tested shared draw must be reused across callers", b3, b4);

        batcher.startBlockQuads();
        batcher.endBuffer("RT_BEACON");

        // Legacy standalone draw inside a batched frame still defers until flushFrame
        batcher.startStandaloneLines();
        batcher.endLines(true);

        assertTrue("Nothing should be submitted before flushFrame()", submittedBatches.isEmpty());

        batcher.flushFrame();
        assertEquals("Entire frame must submit in a single batch", 1, submittedBatches.size());
        assertEquals(
                List.of(
                        "lines#2:RT_LINES_DEPTH",
                        "quads#3:RT_BEACON",
                        "lines#4:RT_LINES_NO_DEPTH",
                        "lines#1:RT_LINES_NO_DEPTH"
                ),
                submittedBatches.get(0)
        );

        // 3. Unbatched / outside-frame fallback submits immediately
        submittedBatches.clear();
        batcher.beginFrame(false);
        batcher.startSharedLines(true);
        batcher.endLines(true);
        assertEquals(1, submittedBatches.size());
        batcher.flushFrame();
        assertEquals(1, submittedBatches.size());
    }
}
