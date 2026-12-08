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
import baritone.api.BaritoneAPI;
import baritone.api.IBaritone;
import baritone.api.cache.IWorldData;
import baritone.api.command.Command;
import baritone.api.command.argument.IArgConsumer;
import baritone.api.command.datatypes.BlockById;
import baritone.api.command.exception.CommandException;
import baritone.api.command.exception.CommandInvalidStateException;
import baritone.api.command.helpers.TabCompleteHelper;
import baritone.api.utils.BetterBlockPos;
import baritone.api.utils.BlockOptionalMetaLookup;
import baritone.cache.CachedChunk;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.world.level.block.Block;

import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import static baritone.api.command.IBaritoneChatControl.FORCE_COMMAND_PREFIX;

/**
 * Asynchronous block finder querying both loaded chunks (via {@code WorldSectionIndex} /
 * {@code FasterWorldScanner}) and {@code CachedWorld}, deduplicated and sorted nearest-first.
 */
public class FindCommand extends Command {

    private static final int MAX_DISPLAY_RESULTS = 25;
    private final AtomicBoolean inFlight = new AtomicBoolean(false);

    public FindCommand(IBaritone baritone) {
        super(baritone, "find");
    }

    @Override
    public void execute(String label, IArgConsumer args) throws CommandException {
        args.requireMin(1);
        List<Block> toFind = new ArrayList<>();
        while (args.hasAny()) {
            toFind.add(args.getDatatypeFor(BlockById.INSTANCE));
        }
        IWorldData worldData = ctx.worldData();
        if (worldData == null || ctx.player() == null) {
            throw new CommandInvalidStateException("World data is not available");
        }
        if (!inFlight.compareAndSet(false, true)) {
            logDirect("A #find scan is already running...");
            return;
        }
        BetterBlockPos origin = ctx.playerFeet();
        BlockOptionalMetaLookup lookup = new BlockOptionalMetaLookup(toFind.toArray(new Block[0]));
        logDirect("Searching loaded and cached chunks...");
        Baritone.getExecutor().execute(() -> {
            try {
                Set<BetterBlockPos> found = new LinkedHashSet<>();
                List<BlockPos> loaded = BaritoneAPI.getProvider().getWorldScanner()
                        .scanChunkRadius(ctx, lookup, 128, 10, 32);
                if (loaded != null) {
                    for (BlockPos p : loaded) {
                        found.add(BetterBlockPos.from(p));
                    }
                }
                for (Block block : toFind) {
                    List<BlockPos> cached = worldData.getCachedWorld().getLocationsOf(
                            BuiltInRegistries.BLOCK.getKey(block).getPath(),
                            128,
                            origin.x,
                            origin.z,
                            4
                    );
                    if (cached != null) {
                        for (BlockPos p : cached) {
                            found.add(BetterBlockPos.from(p));
                        }
                    }
                }
                if (found.isEmpty()) {
                    logDirect("No positions found in loaded or cached chunks.");
                    return;
                }
                List<BetterBlockPos> sorted = new ArrayList<>(found);
                sorted.sort(Comparator.comparingDouble(origin::distSqr));
                int shown = Math.min(MAX_DISPLAY_RESULTS, sorted.size());
                logDirect(String.format("Found %d match(es) (showing nearest %d):", sorted.size(), shown));
                for (int i = 0; i < shown; i++) {
                    logDirect(positionToComponent(sorted.get(i), origin));
                }
            } finally {
                inFlight.set(false);
            }
        });
    }

    private Component positionToComponent(BetterBlockPos pos, BetterBlockPos origin) {
        String positionText = String.format("%s %s %s", pos.x, pos.y, pos.z);
        String command = String.format("%sgoal %s", FORCE_COMMAND_PREFIX, positionText);
        int dist = (int) Math.round(Math.sqrt(origin.distSqr(pos)));
        MutableComponent baseComponent = Component.literal(String.format("%s (%dm)", pos, dist));
        MutableComponent hoverComponent = Component.literal("Click to set goal to this position");
        baseComponent.setStyle(baseComponent.getStyle()
                .withColor(ChatFormatting.GRAY)
                .withInsertion(positionText)
                .withClickEvent(new ClickEvent.RunCommand(command))
                .withHoverEvent(new HoverEvent.ShowText(hoverComponent)));
        return baseComponent;
    }

    @Override
    public Stream<String> tabComplete(String label, IArgConsumer args) throws CommandException {
        return new TabCompleteHelper()
                .append(
                        CachedChunk.BLOCKS_TO_KEEP_TRACK_OF.stream()
                                .map(BuiltInRegistries.BLOCK::getKey)
                                .map(Object::toString)
                )
                .filterPrefixNamespaced(args.getString())
                .sortAlphabetically()
                .stream();
    }

    @Override
    public String getShortDesc() {
        return "Find positions of a certain block (loaded + cached, async)";
    }

    @Override
    public List<String> getLongDesc() {
        return Arrays.asList(
                "Asynchronously searches both loaded chunks (via WorldSectionIndex) and Baritone's disk cache for matching blocks, sorted nearest-first.",
                "",
                "Usage:",
                "> find <block> [...] - Find the listed blocks"
        );
    }
}
