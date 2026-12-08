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

package baritone.api.process;

/**
 * Human-like exploration process ({@code #rexplore}) that naturally roams the surface, explores
 * visible cave frontiers, conducts realistic branch mining, and mines visibly spotted ore veins
 * without robotic x-ray digging.
 */
public interface IRealisticExplorerProcess extends IBaritoneProcess {

    enum Mode {
        AUTO,
        CAVE,
        BRANCH,
        SURFACE
    }

    /**
     * Start realistic exploration in the requested {@link Mode}.
     */
    void explore(Mode mode);

    /**
     * @return The active {@link Mode}, or {@code null} when inactive
     */
    Mode getMode();

    /**
     * Stop realistic exploration cleanly.
     */
    void cancel();
}
