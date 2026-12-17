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

import baritone.api.pathing.goals.Goal;
import baritone.api.process.PathingCommand;
import baritone.api.process.PathingCommandType;
import baritone.pathing.movement.CalculationContext;

import java.util.function.Supplier;

public class PathingCommandContext extends PathingCommand {

    public final CalculationContext desiredCalcContext;
    private final Supplier<CalculationContext> contextSupplier;

    public PathingCommandContext(Goal goal, PathingCommandType commandType, CalculationContext context) {
        super(goal, commandType);
        this.desiredCalcContext = context;
        this.contextSupplier = null;
    }

    /**
     * Lazy variant that defers allocating a thread-safe {@link CalculationContext} (and its
     * {@code ClientChunkCache} snapshot) until {@link baritone.behavior.PathingBehavior} actually
     * starts a new path calculation or plan-ahead segment.
     */
    public PathingCommandContext(Goal goal, PathingCommandType commandType, Supplier<CalculationContext> contextSupplier) {
        super(goal, commandType);
        this.desiredCalcContext = null;
        this.contextSupplier = contextSupplier;
    }

    public boolean isLazy() {
        return contextSupplier != null;
    }

    public Supplier<CalculationContext> getContextSupplier() {
        return contextSupplier;
    }

    public CalculationContext resolveCalcContext() {
        if (desiredCalcContext != null) {
            return desiredCalcContext;
        }
        return contextSupplier != null ? contextSupplier.get() : null;
    }
}
