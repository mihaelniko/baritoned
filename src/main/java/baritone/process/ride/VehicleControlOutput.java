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

package baritone.process.ride;

import baritone.api.behavior.ILookBehavior;
import baritone.api.utils.IInputOverrideHandler;
import baritone.api.utils.Rotation;
import baritone.api.utils.input.Input;

/**
 * Pure per-tick steering output produced by vehicle/mount kinematics controllers and applied
 * cleanly to {@link IInputOverrideHandler} and {@link ILookBehavior}.
 */
public record VehicleControlOutput(
        Rotation lookTarget,
        boolean urgentLook,
        boolean forward,
        boolean back,
        boolean left,
        boolean right,
        boolean jump,
        boolean sneak,
        boolean rightClickBoost
) {
    public static final VehicleControlOutput IDLE = new VehicleControlOutput(
            null, false, false, false, false, false, false, false, false
    );

    public static VehicleControlOutput dismount() {
        return new VehicleControlOutput(null, false, false, false, false, false, false, true, false);
    }

    /**
     * Applies steering inputs and target look rotation for the current tick.
     */
    public void applyTo(IInputOverrideHandler inputs, ILookBehavior look) {
        if (inputs != null) {
            inputs.setInputForceState(Input.MOVE_FORWARD, forward);
            inputs.setInputForceState(Input.MOVE_BACK, back);
            inputs.setInputForceState(Input.MOVE_LEFT, left);
            inputs.setInputForceState(Input.MOVE_RIGHT, right);
            inputs.setInputForceState(Input.JUMP, jump);
            inputs.setInputForceState(Input.SNEAK, sneak);
        }
        if (look != null && lookTarget != null) {
            look.updateTarget(lookTarget, false, urgentLook);
        }
    }

    /**
     * Releases all vehicle-related forced inputs safely on cancel, preemption, or dismount.
     */
    public static void clearInputs(IInputOverrideHandler inputs) {
        if (inputs == null) {
            return;
        }
        inputs.setInputForceState(Input.MOVE_FORWARD, false);
        inputs.setInputForceState(Input.MOVE_BACK, false);
        inputs.setInputForceState(Input.MOVE_LEFT, false);
        inputs.setInputForceState(Input.MOVE_RIGHT, false);
        inputs.setInputForceState(Input.JUMP, false);
        inputs.setInputForceState(Input.SNEAK, false);
        inputs.setInputForceState(Input.CLICK_RIGHT, false);
    }
}
