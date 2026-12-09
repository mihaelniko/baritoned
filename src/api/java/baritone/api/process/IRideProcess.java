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

import baritone.api.pathing.goals.Goal;

/**
 * Public API for Baritone's MC {@code 26.3} Vehicle, Mount &amp; Boat Navigation Process
 * (Boats/Rafts on water and ice highways, Horses/Equines, Camels, Happy Ghasts, Nautiluses,
 * Striders, Pigs, and Minecarts).
 * <p>
 * Supports both explicit travel ({@link RideMode#TRAVEL} / {@link RideMode#MOUNT_ONLY} at primary-worker
 * priority {@code -1.0}) and opt-in non-disruptive boat crossing assist ({@link RideMode#AUTO_BOAT_ASSIST}
 * at temporary priority {@code -0.7}, preserving lower-priority active goals).
 */
public interface IRideProcess extends IBaritoneProcess {

    /** Operational mode of {@link IRideProcess}. */
    enum RideMode {
        /** Idle / disabled. */
        OFF,
        /** Explicit mounted or boat travel toward a user-requested goal ({@code -1.0}, non-temporary). */
        TRAVEL,
        /** Find, optionally equip saddle/harness, and board a matching vehicle without traveling ({@code -1.0}). */
        MOUNT_ONLY,
        /** Non-disruptive temporary water-crossing boat assist ({@code -0.7}, temporary). */
        AUTO_BOAT_ASSIST
    }

    /** Execution phase inside the vehicle lifecycle state machine. */
    enum RidePhase {
        IDLE,
        FIND_OR_PLACE_VEHICLE,
        EQUIP_GEAR,
        MOUNTING,
        ROUTING,
        DISMOUNTING,
        RECLAIM_BOAT
    }

    /**
     * Travels to {@code goal} using the currently ridden vehicle/mount, the best nearby steerable mount,
     * or a carried boat when crossing water/ice.
     *
     * @param goal Destination goal
     */
    void rideTo(Goal goal);

    /**
     * Travels to {@code goal} restricting selection to a specific vehicle kind token
     * (for example {@code "boat"}, {@code "horse"}, {@code "camel"}, {@code "ghast"}, {@code "nautilus"},
     * {@code "strider"}, {@code "pig"}, or {@code "minecart"}), or {@code null} for any suitable rideable.
     *
     * @param goal          Destination goal
     * @param vehicleFilter Optional vehicle kind token, or {@code null}
     */
    void rideTo(Goal goal, String vehicleFilter);

    /**
     * Travels to {@code goal} specifically using a boat or raft (placing a carried boat if needed).
     *
     * @param goal Destination goal
     */
    void boatTo(Goal goal);

    /**
     * Finds, walks to, optionally saddles/harnesses, and mounts the nearest matching rideable entity.
     *
     * @param vehicleFilter Optional vehicle kind token, or {@code null} for any suitable mount
     */
    void mountNearest(String vehicleFilter);

    /**
     * Places a carried boat on the nearest safe water or ice cell and boards it.
     */
    void placeBoatNearby();

    /**
     * Safely dismounts the current vehicle (descending an airborne Happy Ghast to ground first)
     * and optionally breaks and collects a placed boat.
     *
     * @param pickupBoat {@code true} to break and collect the boat after dismounting when safe
     */
    void dismount(boolean pickupBoat);

    /**
     * Breaks and collects the nearest empty nearby boat.
     */
    void pickupNearbyBoat();

    /**
     * Cancels active riding/boating cleanly, releases all vehicle inputs, and returns to {@link RideMode#OFF}.
     */
    void cancel();

    /**
     * @return Current {@link RideMode}
     */
    RideMode getMode();

    /**
     * @return Current {@link RidePhase}
     */
    RidePhase getPhase();

    /**
     * @return Canonical name of the active/targeted vehicle kind (e.g. {@code "boat"}, {@code "ghast"}), or {@code "none"}
     */
    String getActiveVehicleKind();

    /**
     * @return Current travel goal, or {@code null} if none
     */
    Goal getGoal();

    /**
     * @return Human-readable one-line status summary for {@code #ride status} / {@code #boat status}
     */
    String statusSummary();
}
