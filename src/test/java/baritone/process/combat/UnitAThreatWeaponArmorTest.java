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

import baritone.TestBootstrap;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ItemStackTemplate;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ChargedProjectiles;
import net.minecraft.world.phys.Vec3;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.*;

import static org.junit.Assert.*;

/**
 * Unit tests for Sub-Project 7 Unit A:
 * <ul>
 *     <li>{@link ThreatAssessor} priority scoring & unkillable threat separation.</li>
 *     <li>{@link ProjectileThreat} ray-corridor evaluation (deflect Ghast fireballs/wind charges,
 *     shield incoming arrows, sidestep unblockable potions, ignore receding/player-owned shots).</li>
 *     <li>{@link WeaponSelector} MC {@code 26.3} attribute-based melee DPS, Mace fall-smash override,
 *     charged Crossbow / Bow + ammo selection, shield detection, and {@code itemSaver} protection.</li>
 *     <li>{@link ArmorAndTotemEvaluator} MC {@code 26.3} armor upgrades, Elytra preservation,
 *     Nether Piglin-safe Gold armor preservation, and Totem vs Shield offhand priority.</li>
 * </ul>
 */
public class UnitAThreatWeaponArmorTest {

    @BeforeClass
    public static void bootstrap() {
        TestBootstrap.init();
    }

    @Test
    public void threatScoringPrioritizesSwellingCreeperAndExcludesUnkillablesInDefense() {
        TargetSnapshot zombie = new TargetSnapshot(
                1, new Vec3(4, 64, 0), new Vec3(4, 65.2, 0), Vec3.ZERO,
                4.0, 1.95, 20.0f, 20.0f, true,
                0.0f, false, false, true, false, false,
                EnumSet.of(ThreatTrait.UNDEAD)
        );
        TargetSnapshot swellingCreeper = new TargetSnapshot(
                2, new Vec3(3.5, 64, 0), new Vec3(3.5, 65.0, 0), Vec3.ZERO,
                3.5, 1.7, 20.0f, 20.0f, true,
                0.55f, true, false, true, false, false,
                EnumSet.of(ThreatTrait.EXPLOSIVE)
        );
        TargetSnapshot warden = new TargetSnapshot(
                3, new Vec3(5.0, 64, 0), new Vec3(5.0, 66.0, 0), Vec3.ZERO,
                5.0, 2.9, 500.0f, 500.0f, true,
                0.0f, false, false, true, true, false,
                EnumSet.of(ThreatTrait.UNKILLABLE_AVOID, ThreatTrait.HIGH_BURST_MELEE)
        );

        assertTrue("Swelling creeper must outscore nearby zombie",
                ThreatAssessor.scoreThreat(swellingCreeper, true) > ThreatAssessor.scoreThreat(zombie, true));

        List<TargetSnapshot> all = List.of(zombie, swellingCreeper, warden);
        Optional<TargetSnapshot> primaryDefense = ThreatAssessor.selectPrimaryTarget(all, true);
        assertTrue(primaryDefense.isPresent());
        assertEquals(2, primaryDefense.get().entityId);

        assertTrue(ThreatAssessor.hasUnkillableThreatWithin(all, 10.0));
        assertFalse(ThreatAssessor.hasUnkillableThreatWithin(List.of(zombie, swellingCreeper), 10.0));

        // Defense mode never selects Warden as attack target
        assertTrue(ThreatAssessor.selectPrimaryTarget(List.of(warden), true).isEmpty());
        // Explicit Hunt mode can still target Warden if user explicitly requested it
        assertTrue(ThreatAssessor.selectPrimaryTarget(List.of(warden), false).isPresent());
    }

    @Test
    public void projectileThreatDetectsDeflectShieldSidestepAndIgnoresSafeShots() {
        Vec3 playerTorso = new Vec3(0.0, 65.0, 0.0);

        // 1. Incoming Ghast fireball within punch reach -> DEFLECT
        ProjectileThreat.ProjectileSnapshot fireballClose = new ProjectileThreat.ProjectileSnapshot(
                10, new Vec3(3.0, 65.0, 0.0), new Vec3(-0.6, 0.0, 0.0), true, true, false
        );
        ProjectileThreat.Assessment a1 = ProjectileThreat.evaluate(fireballClose, playerTorso, 3.0, true, true);
        assertEquals(ProjectileThreat.Action.DEFLECT, a1.action);

        // 2. Incoming arrow 10 blocks away heading directly at player -> SHIELD
        ProjectileThreat.ProjectileSnapshot arrow = new ProjectileThreat.ProjectileSnapshot(
                11, new Vec3(10.0, 65.0, 0.0), new Vec3(-1.8, 0.0, 0.0), false, true, false
        );
        ProjectileThreat.Assessment a2 = ProjectileThreat.evaluate(arrow, playerTorso, 3.0, true, true);
        assertEquals(ProjectileThreat.Action.SHIELD, a2.action);
        assertTrue(a2.ticksToImpact > 0 && a2.ticksToImpact < 10.0);

        // 3. Same arrow without shield -> SIDESTEP
        ProjectileThreat.Assessment a2NoShield = ProjectileThreat.evaluate(arrow, playerTorso, 3.0, true, false);
        assertEquals(ProjectileThreat.Action.SIDESTEP, a2NoShield.action);

        // 4. Receding arrow moving away -> NONE
        ProjectileThreat.ProjectileSnapshot receding = new ProjectileThreat.ProjectileSnapshot(
                12, new Vec3(6.0, 65.0, 0.0), new Vec3(1.5, 0.0, 0.0), false, true, false
        );
        assertEquals(ProjectileThreat.Action.NONE,
                ProjectileThreat.evaluate(receding, playerTorso, 3.0, true, true).action);

        // 5. Player-owned arrow -> NONE
        ProjectileThreat.ProjectileSnapshot owned = new ProjectileThreat.ProjectileSnapshot(
                13, new Vec3(3.0, 65.0, 0.0), new Vec3(-1.5, 0.0, 0.0), false, true, true
        );
        assertEquals(ProjectileThreat.Action.NONE,
                ProjectileThreat.evaluate(owned, playerTorso, 3.0, true, true).action);

        // 6. Priority: DEFLECT beats SHIELD
        Optional<ProjectileThreat.Assessment> urgent = ProjectileThreat.findMostUrgent(
                List.of(arrow, fireballClose), playerTorso, 3.0, true, true);
        assertTrue(urgent.isPresent());
        assertEquals(ProjectileThreat.Action.DEFLECT, urgent.get().action);
        assertEquals(10, urgent.get().entityId);
    }

    @Test
    public void weaponSelectorScoresAttributesMaceSmashRangedAmmoAndItemSaver() {
        List<ItemStack> inv = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        inv.set(0, new ItemStack(Items.WOODEN_SWORD));
        inv.set(1, new ItemStack(Items.DIAMOND_PICKAXE));
        inv.set(2, new ItemStack(Items.IRON_SWORD));
        inv.set(3, new ItemStack(Items.MACE));
        inv.set(4, new ItemStack(Items.NETHERITE_SWORD));
        inv.set(5, new ItemStack(Items.SHIELD));

        // Grounded: Netherite sword beats iron/wood/pickaxe/mace
        WeaponSelector.WeaponChoice grounded = WeaponSelector.selectBestMelee(
                inv, EnumSet.of(ThreatTrait.UNDEAD), 1, 0.0f, true, false, 5);
        assertEquals(4, grounded.slot);
        assertFalse(grounded.isMaceSmash);

        // Falling >= 1.5 blocks with allowMaceSmash -> Mace smash wins!
        WeaponSelector.WeaponChoice falling = WeaponSelector.selectBestMelee(
                inv, EnumSet.of(ThreatTrait.UNDEAD), 1, 4.0f, true, false, 5);
        assertEquals(3, falling.slot);
        assertTrue(falling.isMaceSmash);

        // itemSaver protects a nearly-broken Netherite sword and falls back to Iron sword
        ItemStack almostBrokenNetherite = new ItemStack(Items.NETHERITE_SWORD);
        almostBrokenNetherite.setDamageValue(almostBrokenNetherite.getMaxDamage() - 2);
        inv.set(4, almostBrokenNetherite);
        WeaponSelector.WeaponChoice saved = WeaponSelector.selectBestMelee(
                inv, EnumSet.noneOf(ThreatTrait.class), 1, 0.0f, true, true, 5);
        assertEquals(2, saved.slot);

        // Shield detection via DataComponents.BLOCKS_ATTACKS
        assertTrue(WeaponSelector.isShield(inv.get(5)));
        assertEquals(5, WeaponSelector.findShieldSlot(inv, false, 5));

        // Ranged weapon requires ammo unless crossbow is already charged
        List<ItemStack> rangedInv = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        rangedInv.set(0, new ItemStack(Items.BOW));
        assertEquals(-1, WeaponSelector.selectBestRanged(rangedInv, ItemStack.EMPTY, false, 5).slot);

        rangedInv.set(9, new ItemStack(Items.ARROW, 16));
        WeaponSelector.WeaponChoice bowChoice = WeaponSelector.selectBestRanged(rangedInv, ItemStack.EMPTY, false, 5);
        assertEquals(0, bowChoice.slot);
        assertEquals(WeaponSelector.RangedKind.BOW, bowChoice.rangedKind);

        // Pre-charged crossbow wins over uncharged bow for instant fire
        ItemStack chargedCrossbow = new ItemStack(Items.CROSSBOW);
        chargedCrossbow.set(DataComponents.CHARGED_PROJECTILES, ChargedProjectiles.of(new ItemStackTemplate(Items.ARROW)));
        rangedInv.set(1, chargedCrossbow);
        WeaponSelector.WeaponChoice crossbowChoice = WeaponSelector.selectBestRanged(rangedInv, ItemStack.EMPTY, false, 5);
        assertEquals(1, crossbowChoice.slot);
        assertEquals(WeaponSelector.RangedKind.CROSSBOW, crossbowChoice.rangedKind);
    }

    @Test
    public void armorAndTotemEvaluatorPreservesElytraAndNetherGoldAndPrioritizesTotem() {
        List<ItemStack> inv = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        inv.set(10, new ItemStack(Items.DIAMOND_CHESTPLATE));
        inv.set(11, new ItemStack(Items.IRON_HELMET));
        inv.set(12, new ItemStack(Items.NETHERITE_BOOTS));

        // 1. Elytra preservation: never replace worn Elytra when preserveElytra == true
        Map<EquipmentSlot, ItemStack> wornWithElytra = new EnumMap<>(EquipmentSlot.class);
        wornWithElytra.put(EquipmentSlot.CHEST, new ItemStack(Items.ELYTRA));
        wornWithElytra.put(EquipmentSlot.HEAD, new ItemStack(Items.GOLDEN_HELMET));
        wornWithElytra.put(EquipmentSlot.LEGS, new ItemStack(Items.DIAMOND_LEGGINGS));
        wornWithElytra.put(EquipmentSlot.FEET, new ItemStack(Items.LEATHER_BOOTS));

        Optional<ArmorAndTotemEvaluator.ArmorUpgrade> upgrade = ArmorAndTotemEvaluator.findBestArmorUpgrade(
                wornWithElytra, inv, true, true, true);
        assertTrue(upgrade.isPresent());
        // Must upgrade boots (not Elytra chest, and not Nether-only Golden Helmet!)
        assertEquals(EquipmentSlot.FEET, upgrade.get().slot);
        assertEquals(12, upgrade.get().inventorySlot);
        assertEquals(InventoryMenu.ARMOR_SLOT_START + 3, upgrade.get().armorMenuSlot);

        // 2. Verify Nether gold helmet is NOT replaced by diamond helmet when it's the only gold piece
        Map<EquipmentSlot, ItemStack> netherWorn = new EnumMap<>(EquipmentSlot.class);
        netherWorn.put(EquipmentSlot.HEAD, new ItemStack(Items.GOLDEN_HELMET));
        netherWorn.put(EquipmentSlot.CHEST, new ItemStack(Items.NETHERITE_CHESTPLATE));
        netherWorn.put(EquipmentSlot.LEGS, new ItemStack(Items.NETHERITE_LEGGINGS));
        netherWorn.put(EquipmentSlot.FEET, new ItemStack(Items.NETHERITE_BOOTS));
        List<ItemStack> helmetOnly = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        helmetOnly.set(5, new ItemStack(Items.DIAMOND_HELMET));
        assertTrue("Must preserve last gold armor piece in Nether",
                ArmorAndTotemEvaluator.findBestArmorUpgrade(netherWorn, helmetOnly, true, true, true).isEmpty());
        // In Overworld (inNether == false), diamond helmet upgrades gold helmet normally!
        assertTrue("Overworld should upgrade gold helmet to diamond helmet",
                ArmorAndTotemEvaluator.findBestArmorUpgrade(netherWorn, helmetOnly, true, false, true).isPresent());

        // 3. Totem vs Shield offhand evaluation
        List<ItemStack> offInv = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        offInv.set(14, new ItemStack(Items.TOTEM_OF_UNDYING));
        offInv.set(15, new ItemStack(Items.SHIELD));

        // Healthy with shield already in offhand -> keep shield when keepTotemInOffhand = false
        ArmorAndTotemEvaluator.OffhandDecision healthyShield = ArmorAndTotemEvaluator.evaluateOffhand(
                new ItemStack(Items.SHIELD), offInv, 20.0f, 8.0f, true, false, false, true, false, 5);
        assertEquals(ArmorAndTotemEvaluator.OffhandGoal.KEEP_CURRENT, healthyShield.goal);

        // Low HP (6.0 <= 8.0) -> urgently swap Totem into offhand even if holding Shield!
        ArmorAndTotemEvaluator.OffhandDecision lowHpTotem = ArmorAndTotemEvaluator.evaluateOffhand(
                new ItemStack(Items.SHIELD), offInv, 6.0f, 8.0f, true, false, false, true, false, 5);
        assertEquals(ArmorAndTotemEvaluator.OffhandGoal.EQUIP_TOTEM, lowHpTotem.goal);
        assertEquals(14, lowHpTotem.sourceInventorySlot);
        assertTrue(lowHpTotem.urgent);

        // Healthy with empty offhand + preferShieldWhenHealthy -> equips Shield
        ArmorAndTotemEvaluator.OffhandDecision emptyOffhand = ArmorAndTotemEvaluator.evaluateOffhand(
                ItemStack.EMPTY, offInv, 20.0f, 8.0f, true, false, false, true, false, 5);
        assertEquals(ArmorAndTotemEvaluator.OffhandGoal.EQUIP_SHIELD, emptyOffhand.goal);
        assertEquals(15, emptyOffhand.sourceInventorySlot);
    }
}
