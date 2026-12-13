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

package baritone.process.combat;

import baritone.Baritone;
import baritone.api.utils.IPlayerContext;
import baritone.api.utils.Rotation;
import baritone.api.utils.input.Input;
import baritone.behavior.LookBehavior;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.BowItem;
import net.minecraft.world.item.CrossbowItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import java.util.List;

/**
 * Pure tactical execution helpers + live MC {@code 26.3} melee, critical-hit, Mace-smash,
 * Creeper-knockback, shield-blocking, bow/crossbow ranged, and fireball-deflection controller.
 * <p>
 * Guarantees safe cleanup of {@code minecraft.options.keyUse} and item usage whenever combat
 * disengages, switches actions, or gets preempted.
 */
public final class CombatExecutor {

    private boolean holdingUseKey;
    private boolean shielding;
    private boolean drawingRanged;
    private int bowDrawTicks;
    private int shieldDropCooldownTicks;
    private int ticksSinceLastAttack;

    public boolean isShielding() {
        return shielding;
    }

    public boolean isDrawingRanged() {
        return drawingRanged;
    }

    public int getTicksSinceLastAttack() {
        return ticksSinceLastAttack;
    }

    public void tickCounters() {
        ticksSinceLastAttack++;
        if (shieldDropCooldownTicks > 0) {
            shieldDropCooldownTicks--;
        }
    }

    // -------------------------------------------------------------------------
    // Pure headless-testable combat decisions
    // -------------------------------------------------------------------------

    /**
     * Pure melee strike gate: ensures attack cooldown is ready, aim is converged,
     * target is inside reach, and (if a jump-crit is mid-air rising) waits until the
     * downward arc for a guaranteed 1.5x critical hit.
     */
    public static boolean shouldStrikeMelee(
            double distance,
            double reach,
            float attackStrengthScale,
            float cooldownThreshold,
            boolean aimSettled,
            boolean expectingJumpCrit,
            boolean onGround,
            double verticalVelocity,
            boolean isMaceSmash
    ) {
        if (distance > reach || !aimSettled) {
            return false;
        }
        if (isMaceSmash) {
            // Switching from sword to Mace mid-fall resets attackStrengthTicker to 0 on MC clients,
            // and MaceItem.getAttackDamageBonus() applies full smash damage regardless of attack cooldown.
            // Strike immediately during descent before ground impact!
            return verticalVelocity < -0.05;
        }
        if (attackStrengthScale < cooldownThreshold) {
            return false;
        }
        if (expectingJumpCrit && !onGround && verticalVelocity >= -0.05) {
            // Still rising on our crit jump — wait 1-3 ticks until falling!
            return false;
        }
        return true;
    }

    /**
     * Pure safe jump-critical gate: only jumps for a critical strike when grounded,
     * overhead headroom is clear, not in liquid/climbable, target is not an exploding Creeper
     * or high-knockback danger, and attack cooldown is almost ready.
     */
    public static boolean shouldJumpForCrit(
            boolean allowCrits,
            boolean onGround,
            boolean inWaterOrLava,
            boolean onClimbable,
            boolean ceilingClear,
            boolean safeFooting,
            double distance,
            double reach,
            float attackStrengthScale,
            TargetSnapshot target
    ) {
        if (!allowCrits || !onGround || inWaterOrLava || onClimbable || !ceilingClear || !safeFooting) {
            return false;
        }
        if (target == null || target.isSwellingCreeper() || target.hasTrait(ThreatTrait.EXPLOSIVE)) {
            return false;
        }
        // Jump slightly before cooldown hits 1.0 so apex -> fall aligns right when cooldown is 1.0
        return distance <= reach + 0.35 && attackStrengthScale >= 0.72f;
    }

    /**
     * Pure shield decision: raises shield for imminent projectiles, swelling creepers within
     * blast radius, aimed ranged mobs, or close-range melee recovery — while avoiding getting
     * shield-disabled by axe-wielding mobs ({@link ThreatTrait#AXE_SHIELD_BREAKER}) unless
     * player health is critical.
     */
    public static boolean shouldRaiseShield(
            boolean shieldEnabled,
            boolean hasUsableShield,
            boolean shieldOnCooldown,
            ProjectileThreat.Assessment projectile,
            TargetSnapshot target,
            float attackStrengthScale,
            float playerHealth,
            float retreatHealth
    ) {
        if (!shieldEnabled || !hasUsableShield || shieldOnCooldown) {
            return false;
        }
        if (projectile != null && projectile.action == ProjectileThreat.Action.SHIELD) {
            return true;
        }
        if (target == null) {
            return false;
        }
        if (target.isSwellingCreeper() && target.distance <= 5.5) {
            return true;
        }
        if (target.hasTrait(ThreatTrait.AXE_SHIELD_BREAKER) && playerHealth > retreatHealth) {
            // Vindicators / Piglin Brutes disable shields for 5s — kite/strike instead of blocking unless critical
            return false;
        }
        if (target.aimingRangedAttack && target.hasLineOfSight && target.distance <= 18.0) {
            // If we're already inside melee reach with a fully charged weapon and no arrow/bolt
            // currently in flight, drop shield briefly to land the melee hit instead of deadlocking
            // forever against mobs that hold an aiming state (Blaze on-fire, Pillager crossbow).
            if (target.distance <= 3.2 && attackStrengthScale >= 0.90f) {
                return false;
            }
            return true;
        }
        // Close-range melee recovery shield while weapon recharges
        return target.distance <= 3.6
                && target.hasLineOfSight
                && attackStrengthScale < 0.72f
                && !target.hasTrait(ThreatTrait.EXPLOSIVE);
    }

    // -------------------------------------------------------------------------
    // Live MC 26.3 execution actions
    // -------------------------------------------------------------------------

    /**
     * Executes a 1-tick deflection strike on an incoming Ghast fireball or Breeze wind charge.
     */
    public boolean executeDeflect(Baritone baritone, IPlayerContext ctx, Entity projectileEntity) {
        if (ctx == null || ctx.player() == null || projectileEntity == null || !projectileEntity.isAlive()) {
            return false;
        }
        releaseAllUseKeys(ctx);
        Rotation aim = BallisticsSolver.calcDirectAim(ctx.playerHead(), projectileEntity.getBoundingBox().getCenter());
        baritone.getLookBehavior().updateTarget(aim, true, true); // urgent reflex turn for incoming fireball
        boolean aimReady = !Baritone.settings().humanMode.value
                || !Baritone.settings().slewRateAiming.value
                || baritone.getLookBehavior().isAimSettled(25.0);
        double reach = ctx.playerController().getEntityReachDistance() + 0.8;
        if (aimReady && projectileEntity.distanceTo(ctx.player()) <= reach) {
            ctx.playerController().attackEntity(ctx.player(), projectileEntity);
            ticksSinceLastAttack = 0;
            return true;
        }
        return false;
    }

    /**
     * Raises the carried shield (offhand preferred; falls back to mainhand hotbar slot) while
     * aiming toward {@code facePoint}.
     */
    public boolean raiseShieldFacing(Baritone baritone, IPlayerContext ctx, Vec3 facePoint, boolean urgent) {
        if (ctx == null || ctx.player() == null || ctx.world() == null) {
            return false;
        }
        LocalPlayer player = ctx.player();
        InteractionHand shieldHand = resolveShieldHand(baritone, ctx);
        if (shieldHand == null) {
            releaseShield(ctx);
            return false;
        }
        ItemStack shieldStack = shieldHand == InteractionHand.OFF_HAND
                ? player.getOffhandItem()
                : player.getMainHandItem();
        if (player.getCooldowns().isOnCooldown(shieldStack)) {
            releaseShield(ctx);
            return false;
        }

        if (facePoint != null) {
            Rotation faceRot = BallisticsSolver.calcDirectAim(ctx.playerHead(), facePoint);
            baritone.getLookBehavior().updateTarget(faceRot, true, urgent);
        }

        // Stop any conflicting bow draw first
        if (drawingRanged) {
            releaseRanged(ctx);
        }

        Minecraft mc = ctx.minecraft();
        if (mc != null && mc.options != null) {
            mc.options.keyUse.setDown(true);
            holdingUseKey = true;
        }
        if (!player.isUsingItem()) {
            ctx.playerController().processRightClick(player, ctx.world(), shieldHand);
        }
        shielding = true;
        return true;
    }

    /**
     * Executes melee attack logic (weapon swap, aim, crit jump, sprint-knockback vs creepers,
     * cooldown-timed strike).
     *
     * @return {@code true} if an attack hit was sent on this tick
     */
    public boolean executeMeleeTick(
            Baritone baritone,
            IPlayerContext ctx,
            Entity targetEntity,
            TargetSnapshot target,
            int nearbyHostiles
    ) {
        if (ctx == null || ctx.player() == null || ctx.world() == null || targetEntity == null || target == null) {
            return false;
        }
        LocalPlayer player = ctx.player();
        if (drawingRanged) {
            releaseRanged(ctx);
        }

        // 1. Select best melee weapon (including Mace smash override while falling)
        List<ItemStack> inv = player.getInventory().getNonEquipmentItems();
        WeaponSelector.WeaponChoice choice = WeaponSelector.selectBestMelee(
                inv,
                target.traits,
                nearbyHostiles,
                (float) player.fallDistance,
                Baritone.settings().combatAllowMaceSmash.value,
                Baritone.settings().itemSaver.value,
                Baritone.settings().itemSaverThreshold.value
        );
        if (choice.slot >= 0) {
            if (!equipInventorySlotToMainHand(baritone, ctx, choice.slot)) {
                return false;
            }
        }

        // 2. Aim smoothly (urgent for swelling creepers and mid-fall Mace smashes)
        Rotation aim = BallisticsSolver.calcDirectAim(ctx.playerHead(), target.aimPoint);
        boolean urgent = target.isSwellingCreeper() || choice.isMaceSmash;
        baritone.getLookBehavior().updateTarget(aim, true, urgent);

        double reach = ctx.playerController().getEntityReachDistance();
        double dist = distanceToHitbox(ctx.playerHead(), targetEntity);
        float cooldown = player.getAttackStrengthScale(0.5f);
        float threshold = Baritone.settings().combatAttackCooldownThreshold.value;

        // Respect #human aim convergence when active (in #human mode even urgent targets must converge before striking).
        // Melee targets span 20-45 deg at 1-3 blocks, so 16 deg prevents mid-fall/moving-target whiff loops
        // while still requiring the camera to smoothly track onto the mob before swinging.
        double tol = Baritone.settings().humanMode.value
                ? Math.max(16.0, Baritone.settings().humanAimSettleToleranceDeg.value)
                : 12.0;
        boolean aimSettled = (!Baritone.settings().humanMode.value && urgent)
                || !Baritone.settings().slewRateAiming.value
                || baritone.getLookBehavior().isAimSettled(tol);

        // 3. Optional safe jump-critical timing (never jump-loop if aim isn't settled, starving, or recent swings missed)
        boolean ceilingClear = isCeilingClearForCrit(ctx);
        boolean safeFooting = !player.isInLava() && !player.isInWater() && !player.onClimbable();
        boolean allowCritNow = Baritone.settings().combatAllowCrits.value
                && aimSettled
                && !shielding
                && !player.isBlocking()
                && ticksSinceLastAttack < 30
                && player.getFoodData().getFoodLevel() > 6;
        boolean wantCrit = shouldJumpForCrit(
                allowCritNow,
                player.onGround(),
                player.isInWater() || player.isInLava(),
                player.onClimbable(),
                ceilingClear,
                safeFooting,
                dist,
                reach,
                cooldown,
                target
        );
        if (wantCrit) {
            baritone.getInputOverrideHandler().setInputForceState(Input.JUMP, true);
        }

        // 4. Drop shield cleanly 1 tick before attacking so the server accepts the melee hit
        boolean strikeReady = shouldStrikeMelee(
                dist,
                reach,
                cooldown,
                threshold,
                aimSettled,
                Baritone.settings().combatAllowCrits.value && !player.onGround() && !target.hasTrait(ThreatTrait.EXPLOSIVE),
                player.onGround(),
                player.getDeltaMovement().y,
                choice.isMaceSmash
        );

        if (strikeReady) {
            if (shielding || player.isBlocking()) {
                releaseShield(ctx);
                shieldDropCooldownTicks = 1;
                return false; // strike on the very next tick once shield is lowered
            }
            if (shieldDropCooldownTicks > 0) {
                return false;
            }
            // Sprint-knockback against Creepers to push them out of blast range
            if (target.hasTrait(ThreatTrait.EXPLOSIVE) && player.onGround()) {
                baritone.getInputOverrideHandler().setInputForceState(Input.SPRINT, true);
            }
            ctx.playerController().attackEntity(player, targetEntity);
            ticksSinceLastAttack = 0;
            return true;
        }
        return false;
    }

    /**
     * Executes Bow / Crossbow ranged engagement with ballistic lead trajectory calculation.
     *
     * @return {@code true} if a shot was released on this tick
     */
    public boolean executeRangedTick(
            Baritone baritone,
            IPlayerContext ctx,
            TargetSnapshot target,
            Vec3 smoothedVelocity
    ) {
        if (ctx == null || ctx.player() == null || ctx.world() == null || target == null) {
            return false;
        }
        LocalPlayer player = ctx.player();
        List<ItemStack> inv = player.getInventory().getNonEquipmentItems();
        WeaponSelector.WeaponChoice choice = WeaponSelector.selectBestRanged(
                inv,
                player.getOffhandItem(),
                Baritone.settings().itemSaver.value,
                Baritone.settings().itemSaverThreshold.value
        );
        if (choice.slot < 0 || choice.rangedKind == WeaponSelector.RangedKind.NONE) {
            releaseRanged(ctx);
            return false;
        }
        if (shielding) {
            releaseShield(ctx);
        }
        if (!equipInventorySlotToMainHand(baritone, ctx, choice.slot)) {
            return false;
        }

        ItemStack mainHand = player.getMainHandItem();
        if (choice.rangedKind == WeaponSelector.RangedKind.CROSSBOW && mainHand.getItem() instanceof CrossbowItem) {
            boolean charged = CrossbowItem.isCharged(mainHand);
            Rotation aim = BallisticsSolver.solveArrowAim(
                    ctx.playerHead(), target.aimPoint, smoothedVelocity, BallisticsSolver.CROSSBOW_SPEED);
            baritone.getLookBehavior().updateTarget(aim, true, false);

            if (charged) {
                releaseRanged(ctx);
                double tol = Baritone.settings().humanMode.value
                        ? Baritone.settings().humanAimSettleToleranceDeg.value
                        : 8.0;
                if (!Baritone.settings().slewRateAiming.value || baritone.getLookBehavior().isAimSettled(tol)) {
                    ctx.playerController().processRightClick(player, ctx.world(), InteractionHand.MAIN_HAND);
                    ticksSinceLastAttack = 0;
                    return true;
                }
                return false;
            } else {
                // Charge crossbow
                Minecraft mc = ctx.minecraft();
                if (mc != null && mc.options != null) {
                    mc.options.keyUse.setDown(true);
                    holdingUseKey = true;
                }
                if (!player.isUsingItem()) {
                    ctx.playerController().processRightClick(player, ctx.world(), InteractionHand.MAIN_HAND);
                }
                drawingRanged = true;
                return false;
            }
        }

        if (choice.rangedKind == WeaponSelector.RangedKind.BOW && mainHand.getItem() instanceof BowItem) {
            int desiredDraw = BallisticsSolver.recommendedBowDrawTicks(target.distance);
            double launchSpeed = BallisticsSolver.bowLaunchSpeed(Math.max(bowDrawTicks, desiredDraw));
            Rotation aim = BallisticsSolver.solveArrowAim(
                    ctx.playerHead(), target.aimPoint, smoothedVelocity, launchSpeed);
            baritone.getLookBehavior().updateTarget(aim, true, false);

            Minecraft mc = ctx.minecraft();
            if (!drawingRanged || !player.isUsingItem()) {
                bowDrawTicks = 0;
                if (mc != null && mc.options != null) {
                    mc.options.keyUse.setDown(true);
                    holdingUseKey = true;
                }
                ctx.playerController().processRightClick(player, ctx.world(), InteractionHand.MAIN_HAND);
                drawingRanged = true;
                return false;
            }

            bowDrawTicks++;
            double tol = Baritone.settings().humanMode.value
                    ? Baritone.settings().humanAimSettleToleranceDeg.value
                    : 8.0;
            boolean aimReady = !Baritone.settings().slewRateAiming.value
                    || baritone.getLookBehavior().isAimSettled(tol);
            if (bowDrawTicks >= desiredDraw && aimReady) {
                releaseRanged(ctx);
                ticksSinceLastAttack = 0;
                return true;
            }
            if (bowDrawTicks > 45) {
                // Safety cap so we never stay stuck holding a bow indefinitely
                releaseRanged(ctx);
            }
            return false;
        }
        return false;
    }

    /**
     * Releases any held shield, bow draw, or use key cleanly.
     */
    public void releaseAllUseKeys(IPlayerContext ctx) {
        releaseShield(ctx);
        releaseRanged(ctx);
        if (holdingUseKey && ctx != null && ctx.minecraft() != null && ctx.minecraft().options != null) {
            ctx.minecraft().options.keyUse.setDown(false);
        }
        holdingUseKey = false;
    }

    public void releaseShield(IPlayerContext ctx) {
        boolean wasBlocking = shielding || (ctx != null && ctx.player() != null && ctx.player().isBlocking());
        if (wasBlocking) {
            if (ctx != null && ctx.minecraft() != null && ctx.minecraft().options != null) {
                ctx.minecraft().options.keyUse.setDown(false);
            }
            if (ctx != null && ctx.player() != null && ctx.player().isUsingItem()) {
                ctx.playerController().releaseUsingItem(ctx.player());
            }
            shieldDropCooldownTicks = Math.max(shieldDropCooldownTicks, 1);
        }
        shielding = false;
        if (!drawingRanged) {
            holdingUseKey = false;
        }
    }

    public void releaseRanged(IPlayerContext ctx) {
        if (drawingRanged) {
            if (ctx != null && ctx.minecraft() != null && ctx.minecraft().options != null) {
                ctx.minecraft().options.keyUse.setDown(false);
            }
            if (ctx != null && ctx.player() != null && ctx.player().isUsingItem()) {
                ctx.playerController().releaseUsingItem(ctx.player());
            }
        }
        drawingRanged = false;
        bowDrawTicks = 0;
        if (!shielding) {
            holdingUseKey = false;
        }
    }

    public void reset(IPlayerContext ctx) {
        releaseAllUseKeys(ctx);
        shieldDropCooldownTicks = 0;
        ticksSinceLastAttack = 0;
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private InteractionHand resolveShieldHand(Baritone baritone, IPlayerContext ctx) {
        LocalPlayer player = ctx.player();
        if (WeaponSelector.isShield(player.getOffhandItem())) {
            return InteractionHand.OFF_HAND;
        }
        if (WeaponSelector.isShield(player.getMainHandItem())) {
            return InteractionHand.MAIN_HAND;
        }
        int slot = WeaponSelector.findShieldSlot(
                player.getInventory().getNonEquipmentItems(),
                Baritone.settings().itemSaver.value,
                Baritone.settings().itemSaverThreshold.value
        );
        if (slot >= 0 && slot < 9) {
            player.getInventory().setSelectedSlot(slot);
            return InteractionHand.MAIN_HAND;
        }
        return null;
    }

    private boolean equipInventorySlotToMainHand(Baritone baritone, IPlayerContext ctx, int slot) {
        if (slot < 0 || slot >= 36) {
            return false;
        }
        if (slot < 9) {
            ctx.player().getInventory().setSelectedSlot(slot);
            return true;
        }
        if (baritone != null && baritone.getInventoryBehavior() != null) {
            baritone.getInventoryBehavior().attemptToPutOnHotbar(slot, s -> false);
        }
        return false;
    }

    public static double distanceToHitbox(Vec3 eye, Entity entity) {
        if (eye == null || entity == null) {
            return Double.POSITIVE_INFINITY;
        }
        var box = entity.getBoundingBox();
        double cx = Math.max(box.minX, Math.min(eye.x, box.maxX));
        double cy = Math.max(box.minY, Math.min(eye.y, box.maxY));
        double cz = Math.max(box.minZ, Math.min(eye.z, box.maxZ));
        return eye.distanceTo(new Vec3(cx, cy, cz));
    }

    private static boolean isCeilingClearForCrit(IPlayerContext ctx) {
        if (ctx.world() == null || ctx.player() == null) {
            return false;
        }
        BlockPos aboveHead = ctx.playerFeet().above(2);
        BlockState state = ctx.world().getBlockState(aboveHead);
        return state.getCollisionShape(ctx.world(), aboveHead).isEmpty();
    }
}
