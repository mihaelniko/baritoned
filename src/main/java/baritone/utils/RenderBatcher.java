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

import java.util.ArrayList;
import java.util.List;

/**
 * Per-frame render batching state machine that merges depth-compatible line draws into shared
 * {@code StagedVertexBuffer.Draw} handles and submits all frame overlays in a single GPU upload
 * and single {@code RenderPass}. Falls back transparently to immediate submission when invoked
 * outside a {@link #beginFrame(boolean)} / {@link #flushFrame()} bracket.
 *
 * @param <D> Draw handle type (e.g. {@code StagedVertexBuffer.Draw})
 * @param <B> Vertex builder type (e.g. {@code BufferBuilder})
 * @param <R> RenderType pipeline descriptor
 */
public final class RenderBatcher<D, B, R> {

    public interface Backend<D, B, R> {
        D appendLinesDraw();

        D appendQuadsDraw();

        B getVertexBuilder(D draw);

        R linesRenderType(boolean ignoreDepth);

        void submitBatch(List<QueuedDraw<D, R>> draws);
    }

    public static final class QueuedDraw<D, R> {
        public final D draw;
        public final R renderType;

        public QueuedDraw(D draw, R renderType) {
            this.draw = draw;
            this.renderType = renderType;
        }
    }

    private final Backend<D, B, R> backend;
    private final List<QueuedDraw<D, R>> extraDraws = new ArrayList<>(16);
    private final List<QueuedDraw<D, R>> flushScratch = new ArrayList<>(18);

    private boolean frameActive;
    private D sharedLinesWithDepth;
    private D sharedLinesNoDepth;

    private D activeStandaloneDraw;
    private boolean activeIsShared;

    public RenderBatcher(Backend<D, B, R> backend) {
        this.backend = backend;
    }

    public boolean isFrameActive() {
        return frameActive;
    }

    public void beginFrame(boolean batchingEnabled) {
        this.sharedLinesWithDepth = null;
        this.sharedLinesNoDepth = null;
        this.activeStandaloneDraw = null;
        this.activeIsShared = false;
        this.extraDraws.clear();
        this.frameActive = batchingEnabled;
    }

    /**
     * Begins a line draw with known depth mode, reusing a single shared draw handle per depth bucket
     * while a batched frame is active.
     */
    public B startSharedLines(boolean ignoreDepth) {
        if (frameActive) {
            D draw;
            if (ignoreDepth) {
                if (sharedLinesNoDepth == null) {
                    sharedLinesNoDepth = backend.appendLinesDraw();
                }
                draw = sharedLinesNoDepth;
            } else {
                if (sharedLinesWithDepth == null) {
                    sharedLinesWithDepth = backend.appendLinesDraw();
                }
                draw = sharedLinesWithDepth;
            }
            activeIsShared = true;
            activeStandaloneDraw = null;
            return backend.getVertexBuilder(draw);
        }
        activeIsShared = false;
        activeStandaloneDraw = backend.appendLinesDraw();
        return backend.getVertexBuilder(activeStandaloneDraw);
    }

    /**
     * Begins a legacy line draw whose depth mode is only specified at {@link #endLines(boolean)}.
     */
    public B startStandaloneLines() {
        activeIsShared = false;
        activeStandaloneDraw = backend.appendLinesDraw();
        return backend.getVertexBuilder(activeStandaloneDraw);
    }

    /**
     * Begins a block-quad draw (e.g. beacon beams).
     */
    public B startBlockQuads() {
        activeIsShared = false;
        activeStandaloneDraw = backend.appendQuadsDraw();
        return backend.getVertexBuilder(activeStandaloneDraw);
    }

    public void endLines(boolean ignoreDepth) {
        if (activeIsShared) {
            activeIsShared = false;
            return;
        }
        endBuffer(backend.linesRenderType(ignoreDepth));
    }

    public void endBuffer(R renderType) {
        D draw = activeStandaloneDraw;
        activeStandaloneDraw = null;
        activeIsShared = false;
        if (draw == null) {
            return;
        }
        if (frameActive) {
            extraDraws.add(new QueuedDraw<>(draw, renderType));
        } else {
            flushScratch.clear();
            flushScratch.add(new QueuedDraw<>(draw, renderType));
            try {
                backend.submitBatch(flushScratch);
            } finally {
                flushScratch.clear();
            }
        }
    }

    /**
     * Flushes all accumulated draws for the current frame in a single batched submission
     * (depth-tested lines -> queued draws / beacons -> no-depth lines).
     * Performs zero backend calls if nothing was drawn during the frame.
     */
    public void flushFrame() {
        if (!frameActive) {
            return;
        }
        frameActive = false;
        activeIsShared = false;
        activeStandaloneDraw = null;

        flushScratch.clear();
        if (sharedLinesWithDepth != null) {
            flushScratch.add(new QueuedDraw<>(sharedLinesWithDepth, backend.linesRenderType(false)));
            sharedLinesWithDepth = null;
        }
        if (!extraDraws.isEmpty()) {
            flushScratch.addAll(extraDraws);
            extraDraws.clear();
        }
        if (sharedLinesNoDepth != null) {
            flushScratch.add(new QueuedDraw<>(sharedLinesNoDepth, backend.linesRenderType(true)));
            sharedLinesNoDepth = null;
        }

        if (flushScratch.isEmpty()) {
            return;
        }
        try {
            backend.submitBatch(flushScratch);
        } finally {
            flushScratch.clear();
        }
    }
}
