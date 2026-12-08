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

import java.util.Arrays;
import java.util.List;

/**
 * Retained world-space collinear-merged line mesh cache for rendered paths.
 * Avoids recomputing collinear run merging and {@code Math.sqrt} normal vectors at 60-240 FPS
 * whenever path positions and render parameters are unchanged across frames.
 */
public final class RetainedPathGeometry {

    public static final double RIBBON_EXTRA_HEIGHT = 0.03D;
    private static final int CACHE_SLOTS = 8;

    private final Entry[] cache = new Entry[CACHE_SLOTS];
    private int clockHand = 0;

    public static final class Mesh {
        public final int segmentCount;
        public final double[] x1;
        public final double[] y1;
        public final double[] z1;
        public final double[] x2;
        public final double[] y2;
        public final double[] z2;
        public final float[] nx;
        public final float[] ny;
        public final float[] nz;
        /** Per-segment alpha when {@code fadeOut} is enabled, or {@code -1f} when uniform alpha is used. */
        public final float[] alpha;

        Mesh(int segmentCount, double[] x1, double[] y1, double[] z1, double[] x2, double[] y2, double[] z2,
             float[] nx, float[] ny, float[] nz, float[] alpha) {
            this.segmentCount = segmentCount;
            this.x1 = x1;
            this.y1 = y1;
            this.z1 = z1;
            this.x2 = x2;
            this.y2 = y2;
            this.z2 = z2;
            this.nx = nx;
            this.ny = ny;
            this.nz = nz;
            this.alpha = alpha;
        }
    }

    private static final class Entry {
        List<BetterBlockPos> positions;
        int size;
        BetterBlockPos firstPos;
        BetterBlockPos lastPos;
        int startIndex;
        double offset;
        boolean renderAsLine;
        boolean fadeOut;
        int fadeStart0;
        int fadeEnd0;
        Mesh mesh;
    }

    public Mesh getOrBuild(
            List<BetterBlockPos> positions,
            int startIndex,
            double offset,
            boolean renderAsLine,
            boolean fadeOut,
            int fadeStart0,
            int fadeEnd0
    ) {
        int size = positions.size();
        if (size < 2 || startIndex >= size - 1) {
            return EMPTY_MESH;
        }
        BetterBlockPos first = positions.get(startIndex);
        BetterBlockPos last = positions.get(size - 1);

        for (int i = 0; i < CACHE_SLOTS; i++) {
            Entry e = cache[i];
            if (e != null
                    && e.positions == positions
                    && e.size == size
                    && e.startIndex == startIndex
                    && e.firstPos == first
                    && e.lastPos == last
                    && Double.doubleToRawLongBits(e.offset) == Double.doubleToRawLongBits(offset)
                    && e.renderAsLine == renderAsLine
                    && e.fadeOut == fadeOut
                    && (!fadeOut || (e.fadeStart0 == fadeStart0 && e.fadeEnd0 == fadeEnd0))) {
                return e.mesh;
            }
        }

        Mesh built = buildMesh(positions, startIndex, offset, renderAsLine, fadeOut, fadeStart0, fadeEnd0);
        Entry slot = cache[clockHand];
        if (slot == null) {
            slot = new Entry();
            cache[clockHand] = slot;
        }
        slot.positions = positions;
        slot.size = size;
        slot.firstPos = first;
        slot.lastPos = last;
        slot.startIndex = startIndex;
        slot.offset = offset;
        slot.renderAsLine = renderAsLine;
        slot.fadeOut = fadeOut;
        slot.fadeStart0 = fadeStart0;
        slot.fadeEnd0 = fadeEnd0;
        slot.mesh = built;
        clockHand = (clockHand + 1) & (CACHE_SLOTS - 1);
        return built;
    }

    public void clear() {
        Arrays.fill(cache, null);
        clockHand = 0;
    }

    private static final Mesh EMPTY_MESH = new Mesh(0,
            new double[0], new double[0], new double[0],
            new double[0], new double[0], new double[0],
            new float[0], new float[0], new float[0],
            new float[0]);

    public static Mesh buildMesh(
            List<BetterBlockPos> positions,
            int startIndex,
            double offset,
            boolean renderAsLine,
            boolean fadeOut,
            int fadeStart0,
            int fadeEnd0
    ) {
        int size = positions.size();
        if (size < 2 || startIndex >= size - 1) {
            return EMPTY_MESH;
        }
        int fadeStart = fadeStart0 + startIndex;
        int fadeEnd = fadeEnd0 + startIndex;
        double extraOffset = offset + RIBBON_EXTRA_HEIGHT;
        int segsPerRun = renderAsLine ? 1 : 4;
        int initCap = Math.max(16, Math.min(256, (size - startIndex) * segsPerRun));

        double[] x1 = new double[initCap];
        double[] y1 = new double[initCap];
        double[] z1 = new double[initCap];
        double[] x2 = new double[initCap];
        double[] y2 = new double[initCap];
        double[] z2 = new double[initCap];
        float[] nx = new float[initCap];
        float[] ny = new float[initCap];
        float[] nz = new float[initCap];
        float[] alpha = fadeOut ? new float[initCap] : null;
        int count = 0;

        for (int i = startIndex, next; i < size - 1; i = next) {
            BetterBlockPos start = positions.get(i);
            BetterBlockPos end = positions.get(next = i + 1);

            int dirX = end.x - start.x;
            int dirY = end.y - start.y;
            int dirZ = end.z - start.z;

            while (next + 1 < size && (!fadeOut || next + 1 < fadeStart)) {
                BetterBlockPos peek = positions.get(next + 1);
                if (dirX == peek.x - end.x && dirY == peek.y - end.y && dirZ == peek.z - end.z) {
                    end = peek;
                    next++;
                } else {
                    break;
                }
            }

            float segAlpha = -1.0F;
            if (fadeOut) {
                if (i <= fadeStart) {
                    segAlpha = 0.4F;
                } else {
                    if (i > fadeEnd) {
                        break;
                    }
                    segAlpha = 0.4F * (1.0F - (float) (i - fadeStart) / (float) (fadeEnd - fadeStart));
                }
            }

            if (count + segsPerRun > x1.length) {
                int newCap = Math.max(x1.length * 2, count + segsPerRun);
                x1 = Arrays.copyOf(x1, newCap);
                y1 = Arrays.copyOf(y1, newCap);
                z1 = Arrays.copyOf(z1, newCap);
                x2 = Arrays.copyOf(x2, newCap);
                y2 = Arrays.copyOf(y2, newCap);
                z2 = Arrays.copyOf(z2, newCap);
                nx = Arrays.copyOf(nx, newCap);
                ny = Arrays.copyOf(ny, newCap);
                nz = Arrays.copyOf(nz, newCap);
                if (alpha != null) {
                    alpha = Arrays.copyOf(alpha, newCap);
                }
            }

            double ax = start.x + offset;
            double ay = start.y + offset;
            double az = start.z + offset;
            double bx = end.x + offset;
            double by = end.y + offset;
            double bz = end.z + offset;

            double dx = bx - ax;
            double dy = by - ay;
            double dz = bz - az;
            double invMag = 1.0 / Math.sqrt(dx * dx + dy * dy + dz * dz);
            float fnx = (float) (dx * invMag);
            float fny = (float) (dy * invMag);
            float fnz = (float) (dz * invMag);

            // Primary segment: start -> end
            x1[count] = ax; y1[count] = ay; z1[count] = az;
            x2[count] = bx; y2[count] = by; z2[count] = bz;
            nx[count] = fnx; ny[count] = fny; nz[count] = fnz;
            if (alpha != null) alpha[count] = segAlpha;
            count++;

            if (!renderAsLine) {
                double ayTop = start.y + extraOffset;
                double byTop = end.y + extraOffset;

                // End vertical post: end -> end+extraOffset
                x1[count] = bx; y1[count] = by; z1[count] = bz;
                x2[count] = bx; y2[count] = byTop; z2[count] = bz;
                nx[count] = 0.0F; ny[count] = 1.0F; nz[count] = 0.0F;
                if (alpha != null) alpha[count] = segAlpha;
                count++;

                // Top ribbon edge: end+extraOffset -> start+extraOffset
                x1[count] = bx; y1[count] = byTop; z1[count] = bz;
                x2[count] = ax; y2[count] = ayTop; z2[count] = az;
                nx[count] = -fnx; ny[count] = -fny; nz[count] = -fnz;
                if (alpha != null) alpha[count] = segAlpha;
                count++;

                // Start vertical post: start+extraOffset -> start
                x1[count] = ax; y1[count] = ayTop; z1[count] = az;
                x2[count] = ax; y2[count] = ay; z2[count] = az;
                nx[count] = 0.0F; ny[count] = -1.0F; nz[count] = 0.0F;
                if (alpha != null) alpha[count] = segAlpha;
                count++;
            }
        }

        if (count == 0) {
            return EMPTY_MESH;
        }
        return new Mesh(count, x1, y1, z1, x2, y2, z2, nx, ny, nz, alpha);
    }
}
