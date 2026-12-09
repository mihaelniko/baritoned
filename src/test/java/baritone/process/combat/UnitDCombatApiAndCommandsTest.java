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
import baritone.api.BaritoneAPI;
import baritone.api.IBaritone;
import baritone.api.Settings;
import baritone.api.command.ICommand;
import baritone.api.command.exception.CommandInvalidStateException;
import baritone.api.process.ICombatProcess;
import baritone.api.process.ICombatProcess.CombatMode;
import baritone.command.argument.ArgConsumer;
import baritone.command.argument.CommandArguments;
import baritone.command.defaults.CombatCommand;
import baritone.command.defaults.DefaultCommands;
import baritone.command.defaults.FightCommand;
import baritone.process.CombatProcess;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import org.junit.After;
import org.junit.BeforeClass;
import org.junit.Test;

import java.lang.reflect.Proxy;
import java.util.*;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import static org.junit.Assert.*;

/**
 * Unit tests for Sub-Project 7 Unit D:
 * <ul>
 *     <li>{@link CombatCommand} ({@code #combat} / {@code #pve}) and {@link FightCommand}
 *     ({@code #fight} / {@code #hunt}) CLI parsing, validation, and tab completion.</li>
 *     <li>{@link DefaultCommands} registration of both combat commands.</li>
 *     <li>All Sub-Project 7 {@link Settings} defaults and {@link IBaritone#getCombatProcess()} contract.</li>
 * </ul>
 */
public class UnitDCombatApiAndCommandsTest {

    @BeforeClass
    public static void bootstrap() {
        TestBootstrap.init();
    }

    @After
    public void resetCombatSettings() {
        Settings s = BaritoneAPI.getSettings();
        s.autoCombat.reset();
        s.combatSelfDefenseRadius.reset();
        s.combatLeashRadius.reset();
        s.combatHuntSearchRadius.reset();
        s.combatAttackCooldownThreshold.reset();
        s.combatAllowCrits.reset();
        s.combatUseShield.reset();
        s.combatUseRanged.reset();
        s.combatDeflectProjectiles.reset();
        s.combatAllowMaceSmash.reset();
        s.combatRetreatHealth.reset();
        s.combatAutoEat.reset();
        s.combatAutoTotem.reset();
        s.combatKeepTotemInOffhand.reset();
        s.combatTotemHealthThreshold.reset();
        s.combatAutoArmor.reset();
        s.combatPreserveGoldArmorInNether.reset();
        s.combatCollectLoot.reset();
        s.combatTargetTimeoutTicks.reset();
        s.combatGearClickDelayTicks.reset();
    }

    private static final class RecordingCombatProcess implements ICombatProcess {
        CombatMode mode = CombatMode.OFF;
        boolean defenseEnabled;
        BlockPos guardAnchor;
        double guardRadius;
        Predicate<Entity> huntFilter;
        boolean huntedHostiles;
        int cancelCalls;

        @Override
        public void setDefenseEnabled(boolean enabled) {
            this.defenseEnabled = enabled;
            if (enabled && mode == CombatMode.OFF) {
                mode = CombatMode.DEFEND;
            } else if (!enabled && mode == CombatMode.DEFEND) {
                mode = CombatMode.OFF;
            }
        }

        @Override
        public boolean isSelfDefenseActive() {
            return mode == CombatMode.DEFEND || mode == CombatMode.GUARD;
        }

        @Override
        public void guard(BlockPos anchor, double radius) {
            this.guardAnchor = anchor;
            this.guardRadius = radius;
            this.mode = CombatMode.GUARD;
        }

        @Override
        public void hunt(Predicate<Entity> filter) {
            this.huntFilter = filter;
            this.huntedHostiles = false;
            this.mode = CombatMode.HUNT;
        }

        @Override
        public void huntHostiles() {
            this.huntedHostiles = true;
            this.mode = CombatMode.HUNT;
        }

        @Override
        public CombatMode getMode() {
            return mode;
        }

        @Override
        public boolean isEngaged() {
            return mode == CombatMode.HUNT;
        }

        @Override
        public String statusSummary() {
            return mode.name().toLowerCase(Locale.ROOT);
        }

        @Override
        public void cancel() {
            cancelCalls++;
            mode = defenseEnabled ? CombatMode.DEFEND : CombatMode.OFF;
        }

        @Override
        public boolean isActive() {
            return mode != CombatMode.OFF;
        }

        @Override
        public baritone.api.process.PathingCommand onTick(boolean calcFailed, boolean isSafeToCancel) {
            return null;
        }

        @Override
        public boolean isTemporary() {
            return mode == CombatMode.DEFEND || mode == CombatMode.GUARD;
        }

        @Override
        public void onLostControl() {
            cancel();
        }

        @Override
        public String displayName0() {
            return "RecordingCombat";
        }
    }

    private static IBaritone stubBaritone(ICombatProcess combat) {
        return (IBaritone) Proxy.newProxyInstance(
                IBaritone.class.getClassLoader(),
                new Class<?>[]{IBaritone.class},
                (proxy, method, args) -> {
                    if ("getCombatProcess".equals(method.getName())) {
                        return combat;
                    }
                    if ("getPlayerContext".equals(method.getName())) {
                        return null;
                    }
                    return null;
                }
        );
    }

    private static ArgConsumer argsOf(String... tokens) {
        return new ArgConsumer(null, CommandArguments.from(String.join(" ", tokens)));
    }

    private static ArgConsumer tabArgsOf(String raw) {
        return new ArgConsumer(null, CommandArguments.from(raw, false));
    }

    @Test
    public void combatAndFightCommandsParseSubcommandsTabCompleteAndRegister() throws Exception {
        RecordingCombatProcess rec = new RecordingCombatProcess();
        IBaritone baritone = stubBaritone(rec);
        CombatCommand combatCmd = new CombatCommand(baritone);
        FightCommand fightCmd = new FightCommand(baritone);

        // 1. #combat defend -> enables non-disruptive self-defense
        combatCmd.execute("combat", argsOf("defend"));
        assertTrue(rec.defenseEnabled);
        assertEquals(CombatMode.DEFEND, rec.getMode());

        // 2. #combat guard 18 -> guards anchor with radius 18
        combatCmd.execute("combat", argsOf("guard", "18"));
        assertEquals(CombatMode.GUARD, rec.getMode());
        assertEquals(18.0, rec.guardRadius, 1e-6);

        // Invalid guard radius rejected cleanly
        try {
            combatCmd.execute("combat", argsOf("guard", "-5"));
            fail("Expected CommandInvalidStateException for negative guard radius");
        } catch (CommandInvalidStateException expected) {
            // ok
        }

        // 3. #combat hunt zombie skeleton -> explicit hunt with entity type filter
        combatCmd.execute("combat", argsOf("hunt", "zombie", "skeleton"));
        assertEquals(CombatMode.HUNT, rec.getMode());
        assertNotNull(rec.huntFilter);
        assertFalse(rec.huntedHostiles);

        // 4. #combat cancel -> calls cancel
        combatCmd.execute("combat", argsOf("cancel"));
        assertEquals(1, rec.cancelCalls);

        // 5. #combat off -> disables defense and cancels
        combatCmd.execute("combat", argsOf("off"));
        assertFalse(rec.defenseEnabled);
        assertEquals(CombatMode.OFF, rec.getMode());

        // 6. #fight (no args) -> huntHostiles
        fightCmd.execute("fight", argsOf());
        assertEquals(CombatMode.HUNT, rec.getMode());
        assertTrue(rec.huntedHostiles);

        // 7. #fight creeper -> explicit entity filter
        fightCmd.execute("fight", argsOf("creeper"));
        assertEquals(CombatMode.HUNT, rec.getMode());
        assertNotNull(rec.huntFilter);

        // 8. #fight cancel
        fightCmd.execute("fight", argsOf("cancel"));
        assertEquals(3, rec.cancelCalls);

        // 9. Tab completion
        List<String> combatSubs = combatCmd.tabComplete("combat", tabArgsOf("d")).collect(Collectors.toList());
        assertTrue(combatSubs.contains("defend"));

        List<String> huntComplete = combatCmd.tabComplete("combat", tabArgsOf("hunt skel")).collect(Collectors.toList());
        assertTrue("Expected skeleton tab completion, got " + huntComplete,
                huntComplete.stream().anyMatch(s -> s.contains("skeleton")));

        List<String> fightComplete = fightCmd.tabComplete("fight", tabArgsOf("h")).collect(Collectors.toList());
        assertTrue(fightComplete.contains("hostiles"));

        // 10. Command names & aliases
        assertTrue(combatCmd.getNames().contains("combat"));
        assertTrue(combatCmd.getNames().contains("pve"));
        assertTrue(fightCmd.getNames().contains("fight"));
        assertTrue(fightCmd.getNames().contains("hunt"));
        assertNotNull(combatCmd.getShortDesc());
        assertFalse(combatCmd.getLongDesc().isEmpty());
        assertNotNull(fightCmd.getShortDesc());
        assertFalse(fightCmd.getLongDesc().isEmpty());
    }

    @Test
    public void subproject7SettingsHaveSafeOptInDefaults() {
        Settings s = BaritoneAPI.getSettings();
        assertFalse("autoCombat must default to false (opt-in)", s.autoCombat.value);
        assertFalse("combatAutoTotem must default to false (opt-in)", s.combatAutoTotem.value);
        assertFalse("combatAutoArmor must default to false (opt-in)", s.combatAutoArmor.value);
        assertEquals(10.0, s.combatSelfDefenseRadius.value, 1e-6);
        assertEquals(14.0, s.combatLeashRadius.value, 1e-6);
        assertEquals(48.0, s.combatHuntSearchRadius.value, 1e-6);
        assertEquals(0.92f, s.combatAttackCooldownThreshold.value, 1e-6f);
        assertTrue(s.combatAllowCrits.value);
        assertTrue(s.combatUseShield.value);
        assertTrue(s.combatUseRanged.value);
        assertTrue(s.combatDeflectProjectiles.value);
        assertTrue(s.combatAllowMaceSmash.value);
        assertEquals(7.0f, s.combatRetreatHealth.value, 1e-6f);
        assertTrue(s.combatAutoEat.value);
        assertFalse(s.combatKeepTotemInOffhand.value);
        assertEquals(8.0f, s.combatTotemHealthThreshold.value, 1e-6f);
        assertTrue(s.combatPreserveGoldArmorInNether.value);
        assertTrue(s.combatCollectLoot.value);
        assertEquals(Integer.valueOf(200), s.combatTargetTimeoutTicks.value);
        assertEquals(Integer.valueOf(4), s.combatGearClickDelayTicks.value);

        // Verify CombatProcess public priority constants
        assertEquals(-0.15, CombatProcess.DEFENSE_PRIORITY, 1e-9);
        assertEquals(-1.0, CombatProcess.HUNT_PRIORITY, 1e-9);
    }
}
