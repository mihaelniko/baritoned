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

package baritone.launch.mixins;

import baritone.api.BaritoneAPI;
import baritone.api.IBaritone;
import baritone.api.event.events.RotationMoveEvent;
import baritone.api.pathing.calc.IPath;
import baritone.api.pathing.movement.IMovement;
import baritone.api.pathing.path.IPathExecutor;
import baritone.pathing.movement.movements.MovementCrawl;
import baritone.pathing.movement.movements.MovementSwim;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Group;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

@Mixin(Entity.class)
public class MixinEntity {

    @Unique
    private static final MethodHandle CAN_START_SWIMMING = resolveCanStartSwimming();

    @Unique
    private static MethodHandle resolveCanStartSwimming() {
        MethodHandles.Lookup lookup = MethodHandles.publicLookup();
        MethodType type = MethodType.methodType(boolean.class);
        try {
            return lookup.findVirtual(Entity.class, "canStartSwimming", type);
        } catch (NoSuchMethodException e) {
            return null; // no NeoForge or LexForge
        } catch (IllegalAccessException e) {
            throw new RuntimeException(e);
        }
    }

    @Shadow
    private float yRot;

    @Shadow
    private float xRot;

    @Unique
    private RotationMoveEvent motionUpdateRotationEvent;

    @Inject(
            method = "moveRelative",
            at = @At("HEAD")
    )
    private void moveRelativeHead(CallbackInfo info) {
        // noinspection ConstantConditions
        if (!LocalPlayer.class.isInstance(this) || BaritoneAPI.getProvider().getBaritoneForPlayer((LocalPlayer) (Object) this) == null) {
            return;
        }
        this.motionUpdateRotationEvent = new RotationMoveEvent(RotationMoveEvent.Type.MOTION_UPDATE, this.yRot, this.xRot);
        BaritoneAPI.getProvider().getBaritoneForPlayer((LocalPlayer) (Object) this).getGameEventHandler().onPlayerRotationMove(motionUpdateRotationEvent);
        this.yRot = this.motionUpdateRotationEvent.getYaw();
        this.xRot = this.motionUpdateRotationEvent.getPitch();
    }

    @Inject(
            method = "moveRelative",
            at = @At("RETURN")
    )
    private void moveRelativeReturn(CallbackInfo info) {
        if (this.motionUpdateRotationEvent != null) {
            this.yRot = this.motionUpdateRotationEvent.getOriginal().getYaw();
            this.xRot = this.motionUpdateRotationEvent.getOriginal().getPitch();
            this.motionUpdateRotationEvent = null;
        }
    }

    @Redirect(
            method = "updateSwimming",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/entity/Entity;isUnderWater()Z"
            )
    )
    // With LexForge both redirectors will fire. The results of both calls are or-ed and
    // we do the same in both redirects, so this is correct, albeit a bit silly.
    @Group(name="allowSwimStart", min=1, max=2)
    private boolean allowSwimStart(Entity self) {
        return overrideAllowSimming(self) || self.isUnderWater();
    }

    @Redirect(
            method = "updateSwimming",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/entity/Entity;canStartSwimming()Z"
            )
    )
    @Group(name="allowSwimStart")
    private boolean allowSwimStartNeo(Entity self) throws Throwable {
        return overrideAllowSimming(self) || (boolean) CAN_START_SWIMMING.invokeExact(self);
    }

    @Unique
    private boolean overrideAllowSimming(Entity self) {
        // vanilla only latches the swim state once the eye is underwater, which at the surface means
        // bobbing around waiting for gravity (water sink speed is 0.005/tick, it takes forever).
        // only override when actively executing a 3D swim or crawl move (never during normal wading)
        // and respect antiCheatCompatibility.
        if (LocalPlayer.class.isInstance(self)) {
            IBaritone baritone = BaritoneAPI.getProvider().getBaritoneForPlayer((LocalPlayer) self);
            if (baritone != null
                    && BaritoneAPI.getSettings().allowSwimming.value
                    && !BaritoneAPI.getSettings().antiCheatCompatibility.value
                    && baritone.getPathingBehavior().isPathing()
                    && self.isInWater() && self.isSprinting()) {
                IPathExecutor current = baritone.getPathingBehavior().getCurrent();
                if (current != null) {
                    IPath path = current.getPath();
                    int pos = current.getPosition();
                    if (path != null && pos >= 0 && pos < path.movements().size()) {
                        IMovement move = path.movements().get(pos);
                        if (move instanceof MovementSwim || move instanceof MovementCrawl) {
                            return true;
                        }
                    }
                }
            }
        }
        return false;
    }
}
