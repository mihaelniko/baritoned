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

package baritone.behavior;

import baritone.Baritone;
import baritone.api.event.events.TickEvent;
import baritone.api.event.events.WorldEvent;
import baritone.process.combat.ArmorAndTotemEvaluator;
import baritone.process.combat.ArmorAndTotemEvaluator.ArmorUpgrade;
import baritone.process.combat.ArmorAndTotemEvaluator.OffhandDecision;
import baritone.process.combat.ArmorAndTotemEvaluator.OffhandGoal;
import baritone.process.combat.WeaponSelector;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Passive, zero-disruption survival gear behavior running alongside ALL Baritone processes
 * ({@code #mine}, {@code #build}, {@code #farm}, {@code #explore}, {@code #craft}, {@code #elytra})
 * without ever claiming pathing control or cancelling active goals.
 * <p>
 * Manages:
 * <ul>
 *     <li><b>Auto-Totem ({@code combatAutoTotem}):</b> Instant offhand Totem swap on critical HP,
 *     predicted lethal fall, or acute swelling Creeper danger (plus optional always-on offhand totem).</li>
 *     <li><b>Auto-Armor ({@code combatAutoArmor}):</b> Throttled upgrades via MC {@code 26.3}
 *     {@code DataComponents.EQUIPPABLE} &amp; {@code ATTRIBUTE_MODIFIERS}, preserving worn Elytra,
 *     Nether Piglin-safe Gold armor, and respecting Curse of Binding.</li>
 *     <li><b>Auto-Shield offhand preparation:</b> Places a carried shield into an empty offhand
 *     when {@code autoCombat && combatUseShield} is active and no Totem emergency is present.</li>
 * </ul>
 */
public final class SurvivalGearBehavior extends Behavior {

    private int ticksSinceLastGearClick;

    public SurvivalGearBehavior(Baritone baritone) {
        super(baritone);
    }

    @Override
    public void onTick(TickEvent event) {
        if (event.getType() != TickEvent.Type.IN) {
            return;
        }
        ticksSinceLastGearClick++;

        boolean autoTotem = Baritone.settings().combatAutoTotem.value;
        boolean autoArmor = Baritone.settings().combatAutoArmor.value;
        boolean autoShieldPrep = Baritone.settings().autoCombat.value && Baritone.settings().combatUseShield.value;
        if (!autoTotem && !autoArmor && !autoShieldPrep) {
            return;
        }
        if (ctx == null || ctx.player() == null || ctx.world() == null) {
            return;
        }
        LocalPlayer player = ctx.player();
        if (player.isCreative() || player.isSpectator()) {
            return;
        }
        // Never touch inventory clicks while any external container (chest, furnace, crafting table, shulker) is open
        if (player.containerMenu != player.inventoryMenu) {
            return;
        }
        if (!player.inventoryMenu.getCarried().isEmpty()) {
            return;
        }

        int clickDelay = Math.max(1, Baritone.settings().combatGearClickDelayTicks.value);
        List<ItemStack> inv = player.getInventory().getNonEquipmentItems();

        // 1. Evaluate offhand Totem / Shield priority (urgent Totem bypasses normal click delay!)
        if (autoTotem || autoShieldPrep) {
            boolean fatalDanger = isImminentFatalDanger(player);
            OffhandDecision offhand = ArmorAndTotemEvaluator.evaluateOffhand(
                    player.getOffhandItem(),
                    inv,
                    player.getHealth(),
                    Baritone.settings().combatTotemHealthThreshold.value,
                    autoTotem,
                    Baritone.settings().combatKeepTotemInOffhand.value,
                    fatalDanger,
                    autoShieldPrep,
                    Baritone.settings().itemSaver.value,
                    Baritone.settings().itemSaverThreshold.value
            );
            if (offhand.goal != OffhandGoal.KEEP_CURRENT && offhand.sourceInventorySlot >= 0) {
                if (offhand.urgent || ticksSinceLastGearClick >= clickDelay) {
                    if (swapInventorySlotWithMenuSlot(player, offhand.sourceInventorySlot, InventoryMenu.SHIELD_SLOT)) {
                        ticksSinceLastGearClick = 0;
                        return;
                    }
                }
            }
        }

        // 2. Evaluate passive Auto-Armor upgrade (strictly throttled)
        if (autoArmor && ticksSinceLastGearClick >= clickDelay) {
            boolean preserveElytra = player.isFallFlying()
                    || (baritone.getElytraProcess() != null && baritone.getElytraProcess().isActive())
                    || Baritone.settings().elytraAutoEquip.value;
            boolean inNether = ctx.world().dimension() == Level.NETHER;
            boolean preserveGold = Baritone.settings().combatPreserveGoldArmorInNether.value;

            Map<EquipmentSlot, ItemStack> worn = new EnumMap<>(EquipmentSlot.class);
            for (EquipmentSlot slot : ArmorAndTotemEvaluator.ARMOR_SLOTS) {
                worn.put(slot, player.getItemBySlot(slot));
            }
            Optional<ArmorUpgrade> upgrade = ArmorAndTotemEvaluator.findBestArmorUpgrade(
                    worn, inv, preserveElytra, inNether, preserveGold);
            if (upgrade.isPresent()) {
                ArmorUpgrade u = upgrade.get();
                if (swapInventorySlotWithMenuSlot(player, u.inventorySlot, u.armorMenuSlot)) {
                    ticksSinceLastGearClick = 0;
                }
            }
        }
    }

    /**
     * Pure fatal-danger estimator for urgent Auto-Totem swapping: checks high unmitigated fall
     * distance or a swelling Creeper within lethal blast radius.
     */
    public static boolean isImminentFatalFall(
            double fallDistance,
            float health,
            boolean isFallFlying,
            boolean inWater
    ) {
        if (isFallFlying || inWater) {
            return false;
        }
        // Conservative estimate: fall damage ~ (fallDistance - 3); trigger totem before landing if potentially lethal
        double estimatedDamage = Math.max(0.0, fallDistance - 3.0);
        return fallDistance >= 8.0 && estimatedDamage >= (health - 2.0);
    }

    private boolean isImminentFatalDanger(LocalPlayer player) {
        if (isImminentFatalFall(player.fallDistance, player.getHealth(), player.isFallFlying(), player.isInWater())) {
            return true;
        }
        // Check for a swelling Creeper within 5.5 blocks (point-blank blast can one-shot unarmored players)
        for (Entity entity : ctx.entities()) {
            if (entity instanceof Creeper creeper && creeper.isAlive()) {
                double distSq = creeper.distanceToSqr(player);
                if (distSq <= 5.5 * 5.5 && (creeper.getSwellDir() > 0 || creeper.getSwelling(0.0f) > 0.35f)) {
                    if (!WeaponSelector.isShield(player.getOffhandItem()) || creeper.isPowered() || player.getHealth() <= 12.0f) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /**
     * Moves item at player inventory index {@code playerInvIndex} ({@code 0..35}) into target
     * {@link InventoryMenu} slot {@code targetMenuSlot} (armor {@code 5..8} or offhand {@code 45})
     * cleanly via standard {@link ContainerInput#PICKUP} clicks (or {@link ContainerInput#SWAP}
     * for offhand/hotbar slots).
     */
    private boolean swapInventorySlotWithMenuSlot(LocalPlayer player, int playerInvIndex, int targetMenuSlot) {
        int sourceMenuSlot = ArmorAndTotemEvaluator.toInventoryMenuSlot(playerInvIndex);
        if (sourceMenuSlot < 0 || targetMenuSlot < 0) {
            return false;
        }
        int windowId = player.inventoryMenu.containerId;
        if (targetMenuSlot == InventoryMenu.SHIELD_SLOT) {
            // ContainerInput.SWAP with mouseButton 40 swaps any inventory slot directly with offhand in a single packet!
            ctx.playerController().windowClick(windowId, sourceMenuSlot, 40, ContainerInput.SWAP, player);
            return true;
        }
        // Armor slot swap: if source is on hotbar (0..8), single SWAP click with hotbar index works atomically!
        if (playerInvIndex < 9) {
            ctx.playerController().windowClick(windowId, targetMenuSlot, playerInvIndex, ContainerInput.SWAP, player);
            return true;
        }
        // Main inventory armor swap: PICKUP source -> PICKUP armorSlot -> if old piece picked up, return to source
        boolean armorWasOccupied = !player.inventoryMenu.getSlot(targetMenuSlot).getItem().isEmpty();
        ctx.playerController().windowClick(windowId, sourceMenuSlot, 0, ContainerInput.PICKUP, player);
        ctx.playerController().windowClick(windowId, targetMenuSlot, 0, ContainerInput.PICKUP, player);
        if (armorWasOccupied) {
            ctx.playerController().windowClick(windowId, sourceMenuSlot, 0, ContainerInput.PICKUP, player);
        }
        return true;
    }

    @Override
    public void onWorldEvent(WorldEvent event) {
        ticksSinceLastGearClick = 0;
    }
}
