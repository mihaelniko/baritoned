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

package baritone.process;

import baritone.Baritone;
import baritone.api.cache.ICachedWorld;
import baritone.api.pathing.goals.Goal;
import baritone.api.pathing.goals.GoalComposite;
import baritone.api.pathing.goals.GoalXZ;
import baritone.api.pathing.goals.GoalYLevel;
import baritone.api.process.IExploreProcess;
import baritone.api.process.PathingCommand;
import baritone.api.process.PathingCommandType;
import baritone.api.utils.MyChunkPos;
import baritone.cache.CachedWorld;
import baritone.process.explore.SwathFrontierPlanner;
import baritone.utils.BaritoneProcessHelper;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;

public final class ExploreProcess extends BaritoneProcessHelper implements IExploreProcess {

    private BlockPos explorationOrigin;

    private IChunkFilter filter;

    private int distanceCompleted;

    private SwathFrontierPlanner swathPlanner;
    private List<BlockPos> lastSwathTargets;
    private Goal[] cachedSwathGoals;
    private BlockPos lastPlayerPos;
    private double smoothHx;
    private double smoothHz;
    private int lastSwathChunkX = Integer.MIN_VALUE;
    private int lastSwathChunkZ = Integer.MIN_VALUE;
    private int swathRefreshTicker;
    private int consecutiveSwathFailures;
    private int lastFailureChunkX = Integer.MIN_VALUE;
    private int lastFailureChunkZ = Integer.MIN_VALUE;

    private String cachedDisplayName = "Exploring";

    public ExploreProcess(Baritone baritone) {
        super(baritone);
    }

    @Override
    public boolean isActive() {
        return explorationOrigin != null;
    }

    @Override
    public void explore(int centerX, int centerZ) {
        explorationOrigin = new BlockPos(centerX, 0, centerZ);
        distanceCompleted = 0;
        int rd = (ctx.minecraft() != null && ctx.minecraft().options != null)
                ? ctx.minecraft().options.renderDistance().get()
                : 8;
        rd = Math.max(2, Math.min(16, rd));
        swathPlanner = new SwathFrontierPlanner(centerX >> 4, centerZ >> 4, rd);
        lastSwathTargets = null;
        cachedSwathGoals = null;
        lastPlayerPos = null;
        smoothHx = 0.0;
        smoothHz = 0.0;
        lastSwathChunkX = Integer.MIN_VALUE;
        lastSwathChunkZ = Integer.MIN_VALUE;
        swathRefreshTicker = 0;
        consecutiveSwathFailures = 0;
        lastFailureChunkX = Integer.MIN_VALUE;
        lastFailureChunkZ = Integer.MIN_VALUE;
        cachedDisplayName = "Exploring around " + explorationOrigin;
    }

    @Override
    public void applyJsonFilter(Path path, boolean invert) throws Exception {
        filter = new JsonChunkFilter(path, invert);
    }

    public IChunkFilter calcFilter() {
        IChunkFilter filter;
        if (this.filter != null) {
            filter = new EitherChunk(this.filter, new BaritoneChunkCache());
        } else {
            filter = new BaritoneChunkCache();
        }
        return filter;
    }

    @Override
    public PathingCommand onTick(boolean calcFailed, boolean isSafeToCancel) {
        BlockPos feet = ctx.playerFeet();
        int curCx = feet.getX() >> 4;
        int curCz = feet.getZ() >> 4;
        if (calcFailed) {
            if (Baritone.settings().exploreSwathMode.value
                    && swathPlanner != null
                    && lastSwathTargets != null
                    && !lastSwathTargets.isEmpty()
                    && ++consecutiveSwathFailures < 32) {
                lastFailureChunkX = curCx;
                lastFailureChunkZ = curCz;
                BlockPos failed = lastSwathTargets.stream()
                        .min(java.util.Comparator.comparingDouble(feet::distSqr))
                        .orElse(lastSwathTargets.get(0));
                swathPlanner.blacklistChunk(failed.getX() >> 4, failed.getZ() >> 4);
                cachedSwathGoals = null;
                logDebug("ExploreProcess: blacklisting unreachable sector " + (failed.getX() >> 4) + "," + (failed.getZ() >> 4));
            } else {
                logDirect("Failed");
                if (Baritone.settings().notificationOnExploreFinished.value) {
                    logNotification("Exploration failed", true);
                }
                onLostControl();
                return null;
            }
        } else if (curCx != lastFailureChunkX || curCz != lastFailureChunkZ) {
            // Only reset consecutive failure counter when the player actually progressed to a new chunk
            consecutiveSwathFailures = 0;
        }
        IChunkFilter filter = calcFilter();
        if (!Baritone.settings().disableCompletionCheck.value && filter.countRemain() == 0) {
            logDirect("Explored all chunks");
            if (Baritone.settings().notificationOnExploreFinished.value) {
                logNotification("Explored all chunks", false);
            }
            onLostControl();
            return null;
        }
        Goal[] closestUncached;
        boolean swathActive = Baritone.settings().exploreSwathMode.value && this.filter == null && swathPlanner != null;
        if (swathActive) {
            closestUncached = nextSwathFrontiers(filter, calcFailed);
            if (closestUncached != null && closestUncached.length == 0) {
                // Fall back to radial uncached search if 24-ring swath window had no local frontier
                closestUncached = closestUncachedChunks(explorationOrigin, filter);
            }
        } else {
            closestUncached = closestUncachedChunks(explorationOrigin, filter);
        }
        if (closestUncached == null) {
            logDebug("awaiting region load from disk");
            cachedDisplayName = "Exploring around " + explorationOrigin + ", distance completed " + distanceCompleted + ", awaiting region load";
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        if (closestUncached.length == 0) {
            logDirect("Explored all reachable chunks");
            onLostControl();
            return null;
        }
        GoalComposite target = new GoalComposite(closestUncached);
        cachedDisplayName = "Exploring around " + explorationOrigin + ", distance completed " + distanceCompleted + ", currently going to " + target;
        return new PathingCommand(target, calcFailed ? PathingCommandType.FORCE_REVALIDATE_GOAL_AND_PATH : PathingCommandType.REVALIDATE_GOAL_AND_PATH);
    }

    private Goal[] nextSwathFrontiers(IChunkFilter filter, boolean forceRefresh) {
        BlockPos feet = ctx.playerFeet();
        if (lastPlayerPos != null) {
            double dx = feet.getX() - lastPlayerPos.getX();
            double dz = feet.getZ() - lastPlayerPos.getZ();
            if (dx != 0.0 || dz != 0.0) {
                smoothHx = smoothHx * 0.85 + dx * 0.15;
                smoothHz = smoothHz * 0.85 + dz * 0.15;
            }
        }
        lastPlayerPos = feet;
        int curCx = feet.getX() >> 4;
        int curCz = feet.getZ() >> 4;
        boolean chunkChanged = (curCx != lastSwathChunkX || curCz != lastSwathChunkZ);
        if (!forceRefresh && cachedSwathGoals != null && !chunkChanged && (++swathRefreshTicker % 20 != 0)) {
            return cachedSwathGoals;
        }
        lastSwathChunkX = curCx;
        lastSwathChunkZ = curCz;
        int desired = Math.max(1, Baritone.settings().exploreChunkSetMinimumSize.value);
        List<BlockPos> centers = swathPlanner.nextFrontierTargets(
                curCx,
                curCz,
                smoothHx,
                smoothHz,
                desired,
                24,
                (cx, cz) -> {
                    switch (filter.isAlreadyExplored(cx, cz)) {
                        case EXPLORED:
                            return SwathFrontierPlanner.ChunkStatus.EXPLORED;
                        case NOT_EXPLORED:
                            return SwathFrontierPlanner.ChunkStatus.NOT_EXPLORED;
                        default:
                            return SwathFrontierPlanner.ChunkStatus.UNKNOWN;
                    }
                }
        );
        if (centers == null) {
            return null;
        }
        distanceCompleted = swathPlanner.completedRing() * swathPlanner.swathStepChunks();
        // Deterministic ordering so GoalComposite.equals stays stable across ticks
        List<BlockPos> sorted = new ArrayList<>(centers);
        sorted.sort(java.util.Comparator.comparingInt((BlockPos p) -> p.getX()).thenComparingInt(p -> p.getZ()));
        lastSwathTargets = sorted;
        cachedSwathGoals = sorted.stream().map(pos -> createGoal(pos.getX(), pos.getZ())).toArray(Goal[]::new);
        return cachedSwathGoals;
    }

    private Goal[] closestUncachedChunks(BlockPos center, IChunkFilter filter) {
        int chunkX = center.getX() >> 4;
        int chunkZ = center.getZ() >> 4;
        int count = Math.min(filter.countRemain(), Baritone.settings().exploreChunkSetMinimumSize.value);
        List<BlockPos> centers = new ArrayList<>();
        int renderDistance = Baritone.settings().worldExploringChunkOffset.value;
        for (int dist = distanceCompleted; ; dist++) {
            for (int dx = -dist; dx <= dist; dx++) {
                int zval = dist - Math.abs(dx);
                for (int mult = 0; mult < 2; mult++) {
                    if (zval == 0 && mult == 1) {
                        continue;
                    }
                    int dz = (mult * 2 - 1) * zval; // dz can be either -zval or zval
                    int trueDist = Math.abs(dx) + Math.abs(dz);
                    if (trueDist != dist) {
                        throw new IllegalStateException(String.format(
                                "Offset %s %s has distance %s, expected %s",
                                dx, dz, trueDist, dist));
                    }
                    switch (filter.isAlreadyExplored(chunkX + dx, chunkZ + dz)) {
                        case UNKNOWN:
                            return null; // awaiting load
                        case NOT_EXPLORED:
                            break; // note: this breaks the switch not the for
                        case EXPLORED:
                            continue; // note: this continues the for
                        default:
                    }
                    int centerX = ((chunkX + dx) << 4) + 8;
                    int centerZ = ((chunkZ + dz) << 4) + 8;
                    int offset = renderDistance << 4;
                    if (dx < 0) {
                        centerX -= offset;
                    } else {
                        centerX += offset;
                    }
                    if (dz < 0) {
                        centerZ -= offset;
                    } else {
                        centerZ += offset;
                    }
                    centers.add(new BlockPos(centerX, 0, centerZ));
                }
            }
            if (dist % 10 == 0) {
                count = Math.min(filter.countRemain(), Baritone.settings().exploreChunkSetMinimumSize.value);
            }
            if (centers.size() >= count) {
                return centers.stream().map(pos -> createGoal(pos.getX(), pos.getZ())).toArray(Goal[]::new);
            }
            if (centers.isEmpty()) {
                // we have explored everything from 0 to dist inclusive
                // next time we should start our check at dist+1
                distanceCompleted = dist + 1;
            }
        }
    }

    private static Goal createGoal(int x, int z) {
        if (Baritone.settings().exploreMaintainY.value == -1) {
            return new GoalXZ(x, z);
        }
        // don't use a goalblock because we still want isInGoal to return true if X and Z are correct
        // we just want to try and maintain Y on the way there, not necessarily end at that specific Y
        return new GoalXZ(x, z) {
            @Override
            public double heuristic(int x, int y, int z) {
                return super.heuristic(x, y, z) + GoalYLevel.calculate(Baritone.settings().exploreMaintainY.value, y);
            }
        };
    }

    private enum Status {
        EXPLORED, NOT_EXPLORED, UNKNOWN;
    }

    private interface IChunkFilter {

        Status isAlreadyExplored(int chunkX, int chunkZ);

        int countRemain();
    }

    private class BaritoneChunkCache implements IChunkFilter {

        private final ICachedWorld cache = baritone.getWorldProvider().getCurrentWorld().getCachedWorld();

        @Override
        public Status isAlreadyExplored(int chunkX, int chunkZ) {
            int centerX = chunkX << 4;
            int centerZ = chunkZ << 4;
            if (cache.isCached(centerX, centerZ)) {
                return Status.EXPLORED;
            }
            if (!((CachedWorld) cache).regionLoaded(centerX, centerZ)) {
                ((CachedWorld) cache).tryLoadFromDiskAsync(centerX >> 9, centerZ >> 9);
                return Status.UNKNOWN; // we still need to load regions from disk in order to decide properly
            }
            return Status.NOT_EXPLORED;
        }

        @Override
        public int countRemain() {
            return Integer.MAX_VALUE;
        }
    }

    private class JsonChunkFilter implements IChunkFilter {

        private final boolean invert; // if true, the list is interpreted as a list of chunks that are NOT explored, if false, the list is interpreted as a list of chunks that ARE explored
        private final LongOpenHashSet inFilter;
        private final MyChunkPos[] positions;

        private JsonChunkFilter(Path path, boolean invert) throws Exception { // ioexception, json exception, etc
            this.invert = invert;
            Gson gson = new GsonBuilder().create();
            // close the file once it's read, an open handle keeps it locked on windows
            try (InputStreamReader reader = new InputStreamReader(Files.newInputStream(path))) {
                positions = gson.fromJson(reader, MyChunkPos[].class);
            }
            logDirect("Loaded " + positions.length + " positions");
            inFilter = new LongOpenHashSet();
            for (MyChunkPos mcp : positions) {
                inFilter.add(ChunkPos.pack(mcp.x, mcp.z));
            }
        }

        @Override
        public Status isAlreadyExplored(int chunkX, int chunkZ) {
            if (inFilter.contains(ChunkPos.pack(chunkX, chunkZ)) ^ invert) {
                // either it's on the list of explored chunks, or it's not on the list of unexplored chunks
                // either way, we have it
                return Status.EXPLORED;
            } else {
                // either it's not on the list of explored chunks, or it's on the list of unexplored chunks
                // either way, it depends on if baritone has cached it so defer to that
                return Status.UNKNOWN;
            }
        }

        @Override
        public int countRemain() {
            if (!invert) {
                // if invert is false, anything not on the list is uncached
                return Integer.MAX_VALUE;
            }
            // but if invert is true, anything not on the list IS assumed cached
            // so we are done if everything on our list is cached!
            int countRemain = 0;
            BaritoneChunkCache bcc = new BaritoneChunkCache();
            for (MyChunkPos pos : positions) {
                if (bcc.isAlreadyExplored(pos.x, pos.z) != Status.EXPLORED) {
                    // either waiting for it or dont have it at all
                    countRemain++;
                    if (countRemain >= Baritone.settings().exploreChunkSetMinimumSize.value) {
                        return countRemain;
                    }
                }
            }
            return countRemain;
        }
    }

    private class EitherChunk implements IChunkFilter {

        private final IChunkFilter a;
        private final IChunkFilter b;

        private EitherChunk(IChunkFilter a, IChunkFilter b) {
            this.a = a;
            this.b = b;
        }

        @Override
        public Status isAlreadyExplored(int chunkX, int chunkZ) {
            if (a.isAlreadyExplored(chunkX, chunkZ) == Status.EXPLORED) {
                return Status.EXPLORED;
            }
            return b.isAlreadyExplored(chunkX, chunkZ);
        }

        @Override
        public int countRemain() {
            return Math.min(a.countRemain(), b.countRemain());
        }
    }

    @Override
    public void onLostControl() {
        explorationOrigin = null;
        swathPlanner = null;
        lastSwathTargets = null;
        cachedSwathGoals = null;
        lastPlayerPos = null;
        smoothHx = 0.0;
        smoothHz = 0.0;
        lastSwathChunkX = Integer.MIN_VALUE;
        lastSwathChunkZ = Integer.MIN_VALUE;
        consecutiveSwathFailures = 0;
        lastFailureChunkX = Integer.MIN_VALUE;
        lastFailureChunkZ = Integer.MIN_VALUE;
        cachedDisplayName = "Exploring";
    }

    @Override
    public String displayName0() {
        return cachedDisplayName;
    }
}
