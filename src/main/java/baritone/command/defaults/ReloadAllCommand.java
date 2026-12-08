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

package baritone.command.defaults;

import baritone.Baritone;
import baritone.api.IBaritone;
import baritone.api.cache.IWorldData;
import baritone.api.command.Command;
import baritone.api.command.argument.IArgConsumer;
import baritone.api.command.exception.CommandException;
import baritone.api.command.exception.CommandInvalidStateException;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

public class ReloadAllCommand extends Command {

    private final AtomicBoolean inFlight = new AtomicBoolean(false);

    public ReloadAllCommand(IBaritone baritone) {
        super(baritone, "reloadall");
    }

    @Override
    public void execute(String label, IArgConsumer args) throws CommandException {
        args.requireMax(0);
        IWorldData worldData = ctx.worldData();
        if (worldData == null) {
            throw new CommandInvalidStateException("World data is not available");
        }
        if (!inFlight.compareAndSet(false, true)) {
            logDirect("Cache reload is already in progress...");
            return;
        }
        logDirect("Reloading world cache asynchronously...");
        Baritone.getExecutor().execute(() -> {
            try {
                worldData.getCachedWorld().reloadAllFromDisk();
                logDirect("Reloaded");
            } finally {
                inFlight.set(false);
            }
        });
    }

    @Override
    public Stream<String> tabComplete(String label, IArgConsumer args) {
        return Stream.empty();
    }

    @Override
    public String getShortDesc() {
        return "Reloads Baritone's cache for this world (async)";
    }

    @Override
    public List<String> getLongDesc() {
        return Arrays.asList(
                "The reloadall command reloads Baritone's world cache asynchronously.",
                "",
                "Usage:",
                "> reloadall"
        );
    }
}
