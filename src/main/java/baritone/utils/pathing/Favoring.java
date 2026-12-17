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

package baritone.utils.pathing;

import baritone.api.pathing.calc.IPath;
import baritone.api.utils.BetterBlockPos;
import baritone.api.utils.Helper;
import baritone.api.utils.IPlayerContext;
import baritone.pathing.movement.CalculationContext;
import it.unimi.dsi.fastutil.longs.Long2DoubleOpenHashMap;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public final class Favoring {

    private static final Avoidance[] EMPTY_AVOIDANCES = new Avoidance[0];

    private final Long2DoubleOpenHashMap favorings;
    private final Avoidance[] avoidances;
    private final int minX;
    private final int maxX;
    private final int minY;
    private final int maxY;
    private final int minZ;
    private final int maxZ;

    public Favoring(IPlayerContext ctx, IPath previous, CalculationContext context) {
        this(ctx, previous, context, Collections.emptyList());
    }

    public Favoring(IPlayerContext ctx, IPath previous, CalculationContext context, List<Avoidance> extraAvoidances) {
        this(previous, context, mergeAvoidances(Avoidance.create(ctx), extraAvoidances));
        Helper.HELPER.logDebug("Favoring size: " + favorings.size() + ", avoidances: " + avoidances.length);
    }

    private static List<Avoidance> mergeAvoidances(List<Avoidance> base, List<Avoidance> extra) {
        if (extra == null || extra.isEmpty()) {
            return base;
        }
        if (base == null || base.isEmpty()) {
            return extra;
        }
        List<Avoidance> merged = new ArrayList<>(base.size() + extra.size());
        merged.addAll(base);
        merged.addAll(extra);
        return merged;
    }

    public Favoring(IPath previous, CalculationContext context) { // create one just from previous path, no mob avoidances
        this(previous, context, Collections.emptyList());
    }

    Favoring(IPath previous, CalculationContext context, List<Avoidance> avoidanceList) {
        this(previous == null ? Collections.emptyList() : previous.positions(),
                context == null ? 1.0D : context.backtrackCostFavoringCoefficient,
                avoidanceList);
    }

    Favoring(List<BetterBlockPos> previousPositions, double backtrackCoeff, List<Avoidance> avoidanceList) {
        this.favorings = new Long2DoubleOpenHashMap();
        this.favorings.defaultReturnValue(1.0D);
        if (backtrackCoeff != 1.0D && previousPositions != null) {
            for (BetterBlockPos pos : previousPositions) {
                this.favorings.put(BetterBlockPos.longHash(pos), backtrackCoeff);
            }
        }
        if (avoidanceList == null || avoidanceList.isEmpty()) {
            this.avoidances = EMPTY_AVOIDANCES;
            this.minX = 0;
            this.maxX = -1;
            this.minY = 0;
            this.maxY = -1;
            this.minZ = 0;
            this.maxZ = -1;
        } else {
            this.avoidances = avoidanceList.toArray(new Avoidance[0]);
            int minX = Integer.MAX_VALUE;
            int maxX = Integer.MIN_VALUE;
            int minY = Integer.MAX_VALUE;
            int maxY = Integer.MIN_VALUE;
            int minZ = Integer.MAX_VALUE;
            int maxZ = Integer.MIN_VALUE;
            for (Avoidance avoid : this.avoidances) {
                int r = Math.max(0, avoid.radius);
                minX = Math.min(minX, avoid.centerX - r);
                maxX = Math.max(maxX, avoid.centerX + r);
                minY = Math.min(minY, avoid.centerY - r);
                maxY = Math.max(maxY, avoid.centerY + r);
                minZ = Math.min(minZ, avoid.centerZ - r);
                maxZ = Math.max(maxZ, avoid.centerZ + r);
            }
            this.minX = minX;
            this.maxX = maxX;
            this.minY = minY;
            this.maxY = maxY;
            this.minZ = minZ;
            this.maxZ = maxZ;
        }
    }

    public boolean isEmpty() {
        return favorings.isEmpty() && avoidances.length == 0;
    }

    public double calculate(long hash) {
        return favorings.get(hash);
    }

    public double calculate(int x, int y, int z) {
        double value = favorings.isEmpty() ? 1.0D : favorings.get(BetterBlockPos.longHash(x, y, z));
        if (avoidances.length != 0
                && x >= minX && x <= maxX
                && y >= minY && y <= maxY
                && z >= minZ && z <= maxZ) {
            for (Avoidance avoid : avoidances) {
                value *= avoid.coefficient(x, y, z);
            }
        }
        return value;
    }
}
