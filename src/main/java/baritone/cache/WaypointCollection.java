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

package baritone.cache;

import baritone.api.cache.IWaypoint;
import baritone.api.cache.IWaypointCollection;
import baritone.api.cache.Waypoint;
import baritone.api.utils.BetterBlockPos;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;

import java.io.*;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Thread-safe waypoints store for a world with backward-compatible binary {@code .mp4} persistence,
 * rename/move helpers, and JSON export/import.
 *
 * @author leijurv
 */
public class WaypointCollection implements IWaypointCollection {

    /**
     * Magic value to detect invalid waypoint files
     */
    private static final long WAYPOINT_MAGIC_VALUE = 121977993584L; // good value

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Type JSON_LIST_TYPE = new TypeToken<List<JsonWaypoint>>() {}.getType();

    private final Path directory;
    private final Map<IWaypoint.Tag, Set<IWaypoint>> waypoints;
    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
    private final Object ioLock = new Object();
    private volatile Set<IWaypoint> cachedAllWaypoints = Collections.emptySet();

    public WaypointCollection(Path directory) {
        this.directory = directory;
        if (!Files.exists(directory)) {
            try {
                Files.createDirectories(directory);
            } catch (IOException ignored) {}
        }
        System.out.println("Would save waypoints to " + directory);
        this.waypoints = new EnumMap<>(IWaypoint.Tag.class);
        load();
    }

    private void rebuildAllSnapshotLocked() {
        int total = 0;
        for (Set<IWaypoint> set : this.waypoints.values()) {
            total += set.size();
        }
        if (total == 0) {
            this.cachedAllWaypoints = Collections.emptySet();
            return;
        }
        Set<IWaypoint> copy = new HashSet<>(total * 2);
        for (Set<IWaypoint> set : this.waypoints.values()) {
            copy.addAll(set);
        }
        this.cachedAllWaypoints = Collections.unmodifiableSet(copy);
    }

    private void load() {
        lock.writeLock().lock();
        try {
            for (Waypoint.Tag tag : Waypoint.Tag.values()) {
                loadLocked(tag);
            }
            rebuildAllSnapshotLocked();
        } finally {
            lock.writeLock().unlock();
        }
    }

    private void loadLocked(Waypoint.Tag tag) {
        Set<IWaypoint> set = new HashSet<>();
        this.waypoints.put(tag, set);

        Path fileName = this.directory.resolve(tag.name().toLowerCase(Locale.ROOT) + ".mp4");
        if (!Files.exists(fileName)) {
            return;
        }

        try (
                FileInputStream fileIn = new FileInputStream(fileName.toFile());
                BufferedInputStream bufIn = new BufferedInputStream(fileIn);
                DataInputStream in = new DataInputStream(bufIn)
        ) {
            long magic = in.readLong();
            if (magic != WAYPOINT_MAGIC_VALUE) {
                throw new IOException("Bad magic value " + magic);
            }

            long length = in.readLong();
            while (length-- > 0) {
                String name = in.readUTF();
                long creationTimestamp = in.readLong();
                int x = in.readInt();
                int y = in.readInt();
                int z = in.readInt();
                set.add(new Waypoint(name, tag, new BetterBlockPos(x, y, z), creationTimestamp));
            }
        } catch (IOException ignored) {}
    }

    private void saveSnapshot(IWaypoint.Tag tag, List<IWaypoint> snapshot) {
        synchronized (ioLock) {
            Path fileName = this.directory.resolve(tag.name().toLowerCase(Locale.ROOT) + ".mp4");
            Path tempFile = fileName.resolveSibling(fileName.getFileName() + ".tmp");
            try (
                    FileOutputStream fileOut = new FileOutputStream(tempFile.toFile());
                    BufferedOutputStream bufOut = new BufferedOutputStream(fileOut);
                    DataOutputStream out = new DataOutputStream(bufOut)
            ) {
                out.writeLong(WAYPOINT_MAGIC_VALUE);
                out.writeLong(snapshot.size());
                for (IWaypoint waypoint : snapshot) {
                    out.writeUTF(waypoint.getName());
                    out.writeLong(waypoint.getCreationTimestamp());
                    out.writeInt(waypoint.getLocation().getX());
                    out.writeInt(waypoint.getLocation().getY());
                    out.writeInt(waypoint.getLocation().getZ());
                }
            } catch (IOException ex) {
                ex.printStackTrace();
                return;
            }
            try {
                CacheFiles.moveIntoPlace(tempFile, fileName);
            } catch (IOException ex) {
                ex.printStackTrace();
            }
        }
    }

    @Override
    public void addWaypoint(IWaypoint waypoint) {
        List<IWaypoint> snapshot = null;
        lock.writeLock().lock();
        try {
            Set<IWaypoint> set = waypoints.get(waypoint.getTag());
            if (set.add(waypoint)) {
                snapshot = new ArrayList<>(set);
                rebuildAllSnapshotLocked();
            }
        } finally {
            lock.writeLock().unlock();
        }
        if (snapshot != null) {
            saveSnapshot(waypoint.getTag(), snapshot);
        }
    }

    @Override
    public void removeWaypoint(IWaypoint waypoint) {
        List<IWaypoint> snapshot = null;
        lock.writeLock().lock();
        try {
            Set<IWaypoint> set = waypoints.get(waypoint.getTag());
            if (set.remove(waypoint)) {
                snapshot = new ArrayList<>(set);
                rebuildAllSnapshotLocked();
            }
        } finally {
            lock.writeLock().unlock();
        }
        if (snapshot != null) {
            saveSnapshot(waypoint.getTag(), snapshot);
        }
    }

    /**
     * Atomically renames an existing waypoint while preserving its tag, location, and timestamp.
     */
    public IWaypoint renameWaypoint(IWaypoint existing, String newName) {
        IWaypoint updated = new Waypoint(newName == null ? "" : newName, existing.getTag(), existing.getLocation(), existing.getCreationTimestamp());
        List<IWaypoint> snapshot = null;
        lock.writeLock().lock();
        try {
            Set<IWaypoint> set = waypoints.get(existing.getTag());
            if (set.remove(existing)) {
                set.add(updated);
                snapshot = new ArrayList<>(set);
                rebuildAllSnapshotLocked();
            }
        } finally {
            lock.writeLock().unlock();
        }
        if (snapshot != null) {
            saveSnapshot(existing.getTag(), snapshot);
            return updated;
        }
        return null;
    }

    /**
     * Atomically moves an existing waypoint to {@code newLocation} while preserving its tag, name,
     * and timestamp.
     */
    public IWaypoint moveWaypoint(IWaypoint existing, BetterBlockPos newLocation) {
        IWaypoint updated = new Waypoint(existing.getName(), existing.getTag(), newLocation, existing.getCreationTimestamp());
        List<IWaypoint> snapshot = null;
        lock.writeLock().lock();
        try {
            Set<IWaypoint> set = waypoints.get(existing.getTag());
            if (set.remove(existing)) {
                set.add(updated);
                snapshot = new ArrayList<>(set);
                rebuildAllSnapshotLocked();
            }
        } finally {
            lock.writeLock().unlock();
        }
        if (snapshot != null) {
            saveSnapshot(existing.getTag(), snapshot);
            return updated;
        }
        return null;
    }

    /**
     * Exports all waypoints to a pretty-printed JSON file atomically.
     */
    public int exportJson(Path destination) throws IOException {
        Set<IWaypoint> all = getAllWaypoints();
        List<JsonWaypoint> records = new ArrayList<>(all.size());
        for (IWaypoint wp : all) {
            records.add(new JsonWaypoint(
                    wp.getName(),
                    wp.getTag().name(),
                    wp.getLocation().x,
                    wp.getLocation().y,
                    wp.getLocation().z,
                    wp.getCreationTimestamp()
            ));
        }
        records.sort(Comparator.comparing((JsonWaypoint j) -> j.tag).thenComparingLong(j -> j.timestamp));
        Path parent = destination.getParent();
        if (parent != null && !Files.exists(parent)) {
            Files.createDirectories(parent);
        }
        Path tmp = destination.resolveSibling(destination.getFileName() + ".tmp");
        try (Writer writer = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
            GSON.toJson(records, JSON_LIST_TYPE, writer);
        }
        CacheFiles.moveIntoPlace(tmp, destination);
        return records.size();
    }

    /**
     * Imports waypoints from a JSON file and persists modified tags atomically.
     *
     * @return number of newly added waypoints
     */
    public int importJson(Path source) throws IOException {
        List<JsonWaypoint> records;
        try (Reader reader = Files.newBufferedReader(source, StandardCharsets.UTF_8)) {
            records = GSON.fromJson(reader, JSON_LIST_TYPE);
        }
        if (records == null || records.isEmpty()) {
            return 0;
        }
        int added = 0;
        EnumMap<IWaypoint.Tag, List<IWaypoint>> dirtySnapshots = new EnumMap<>(IWaypoint.Tag.class);
        lock.writeLock().lock();
        try {
            for (JsonWaypoint r : records) {
                if (r == null) {
                    continue;
                }
                IWaypoint.Tag tag = IWaypoint.Tag.getByName(r.tag);
                if (tag == null) {
                    try {
                        tag = IWaypoint.Tag.valueOf(r.tag.toUpperCase(Locale.ROOT));
                    } catch (Exception ignored) {
                        tag = IWaypoint.Tag.USER;
                    }
                }
                long ts = r.timestamp > 0 ? r.timestamp : System.currentTimeMillis();
                IWaypoint wp = new Waypoint(r.name == null ? "" : r.name, tag, new BetterBlockPos(r.x, r.y, r.z), ts);
                Set<IWaypoint> set = waypoints.get(tag);
                if (set.add(wp)) {
                    added++;
                    dirtySnapshots.put(tag, new ArrayList<>(set));
                }
            }
            if (added > 0) {
                rebuildAllSnapshotLocked();
            }
        } finally {
            lock.writeLock().unlock();
        }
        for (Map.Entry<IWaypoint.Tag, List<IWaypoint>> e : dirtySnapshots.entrySet()) {
            saveSnapshot(e.getKey(), e.getValue());
        }
        return added;
    }

    @Override
    public IWaypoint getMostRecentByTag(IWaypoint.Tag tag) {
        lock.readLock().lock();
        try {
            return this.waypoints.get(tag).stream()
                    .min(Comparator.comparingLong(w -> -w.getCreationTimestamp()))
                    .orElse(null);
        } finally {
            lock.readLock().unlock();
        }
    }

    @Override
    public Set<IWaypoint> getByTag(IWaypoint.Tag tag) {
        lock.readLock().lock();
        try {
            return Collections.unmodifiableSet(new HashSet<>(this.waypoints.get(tag)));
        } finally {
            lock.readLock().unlock();
        }
    }

    @Override
    public Set<IWaypoint> getAllWaypoints() {
        return cachedAllWaypoints;
    }

    private static final class JsonWaypoint {
        String name;
        String tag;
        int x;
        int y;
        int z;
        long timestamp;

        JsonWaypoint(String name, String tag, int x, int y, int z, long timestamp) {
            this.name = name;
            this.tag = tag;
            this.x = x;
            this.y = y;
            this.z = z;
            this.timestamp = timestamp;
        }
    }
}
