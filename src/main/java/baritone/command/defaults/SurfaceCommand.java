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

import baritone.api.IBaritone;
import baritone.api.command.Command;
import baritone.api.command.argument.IArgConsumer;
import baritone.api.command.exception.CommandException;
import baritone.api.pathing.goals.Goal;
import baritone.api.pathing.goals.GoalBlock;
import baritone.api.utils.BetterBlockPos;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;
import net.minecraft.world.level.Level;

public class SurfaceCommand extends Command {

    protected SurfaceCommand(IBaritone baritone) {
        super(baritone, "surface", "top");
    }

    @Override
    public void execute(String label, IArgConsumer args) throws CommandException {
        args.requireMax(0);
        final BetterBlockPos playerPos = ctx.playerFeet();
        final Level world = ctx.world();
        final int surfaceLevel = world.getSeaLevel();
        final int worldMaxY = world.getMaxY();

        // Ensure this command will not run if you are already on the open surface at or above sea level
        if (playerPos.getY() >= surfaceLevel && world.canSeeSky(playerPos.above())) {
            logDirect("Already at surface");
            return;
        }

        final int startingYPos = Math.max(playerPos.getY(), surfaceLevel);
        BetterBlockPos skyCandidate = null;
        BetterBlockPos highestOpenCandidate = null;

        for (int currentIteratedY = startingYPos; currentIteratedY <= worldMaxY; currentIteratedY++) {
            final BetterBlockPos newPos = new BetterBlockPos(playerPos.getX(), currentIteratedY, playerPos.getZ());
            if (newPos.getY() <= playerPos.getY()) {
                continue;
            }
            if (!world.getBlockState(newPos).isAir()
                    && world.getBlockState(newPos.above()).isAir()
                    && world.getBlockState(newPos.above(2)).isAir()) {
                if (world.canSeeSky(newPos.above())) {
                    skyCandidate = newPos;
                    break;
                }
                highestOpenCandidate = newPos;
            }
        }
        BetterBlockPos chosen = skyCandidate != null ? skyCandidate : highestOpenCandidate;
        if (chosen != null) {
            Goal goal = new GoalBlock(chosen.above());
            logDirect(String.format("Going to: %s", goal.toString()));
            baritone.getCustomGoalProcess().setGoalAndPath(goal);
            return;
        }
        logDirect("No higher location found");
    }

    @Override
    public Stream<String> tabComplete(String label, IArgConsumer args) {
        return Stream.empty();
    }

    @Override
    public String getShortDesc() {
        return "Used to get out of caves, mines, ...";
    }

    @Override
    public List<String> getLongDesc() {
        return Arrays.asList(
                "The surface/top command tells Baritone to head towards the closest surface-like area.",
                "",
                "This can be the surface or the highest available air space, depending on circumstances.",
                "",
                "Usage:",
                "> surface - Used to get out of caves, mines, ...",
                "> top - Used to get out of caves, mines, ..."
        );
    }
}
