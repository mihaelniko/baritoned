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

package baritone.process.craft;

import baritone.TestBootstrap;
import baritone.api.BaritoneAPI;
import baritone.api.IBaritone;
import baritone.api.Settings;
import baritone.api.process.IBaritoneProcess;
import baritone.api.process.ICraftProcess;
import baritone.api.process.ICraftProcess.ToolKind;
import baritone.api.process.PathingCommand;
import baritone.api.process.PathingCommandType;
import baritone.command.argument.ArgConsumer;
import baritone.command.argument.CommandArguments;
import baritone.command.defaults.CraftCommand;
import baritone.command.defaults.SmeltCommand;
import baritone.process.CraftProcess;
import baritone.process.SupplyProcess;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import org.junit.BeforeClass;
import org.junit.Test;

import java.lang.reflect.Proxy;
import java.util.*;
import java.util.stream.Collectors;

import static org.junit.Assert.*;

/**
 * Unit tests for Sub-Project 6 Unit D:
 * <ul>
 *     <li>{@link CraftProcess} priority & temporary-mode contract ({@code -1.0} explicit vs
 *     {@code -0.6} autonomous, strictly below {@link SupplyProcess} {@code -0.5} and above
 *     primary workers {@code -1.0}, plus temporary segment-cleanup tick and protected equipment
 *     inventory snapshotting).</li>
 *     <li>{@link ToolReplacementMonitor}: durability threshold gating, spare-tool skipping,
 *     {@code autoCraftMaxToolTier} cap, Builder tool detection, and 600-tick failure cooldown.</li>
 *     <li>{@link CraftCommand} & {@link SmeltCommand} CLI parsing ({@code --gather}/{@code --no-gather},
 *     default count {@code 1}, {@code #smelt raw_iron 16} vs {@code #smelt iron_ingot 16} equivalence,
 *     {@code status}/{@code cancel}), tab completion, {@link DefaultCommands} registration, and
 *     Sub-Project 6 {@link Settings} defaults.</li>
 * </ul>
 */
public class UnitDAutonomousHooksAndCommandsTest {

    private static RecipeCatalog catalog;
    private static RecipePlanner planner;

    @BeforeClass
    public static void bootstrap() {
        TestBootstrap.init();
        catalog = RecipeCatalog.getInstance();
        planner = new RecipePlanner(catalog);
    }

    @Test
    public void craftProcessEnforcesPriorityTemporaryModeCleanupAndEquipmentProtection() {
        CraftProcess process = new CraftProcess(null);

        // Idle defaults
        assertFalse(process.isActive());
        assertFalse(process.isCrafting());
        assertEquals(IBaritoneProcess.DEFAULT_PRIORITY, process.priority(), 1e-9);
        assertFalse(process.isTemporary());
        assertEquals("Idle", process.statusSummary());

        // Plan a trivial craft for mode checks
        RecipePlanner.PlanContext ctx = RecipePlanner.PlanContext.builder()
                .addInventory(Items.OAK_LOG, 2)
                .build();
        CraftPlan plan = planner.planProduction(Items.OAK_PLANKS, 4, ctx).plan();
        assertNotNull(plan);

        // 1. Explicit #craft mode -> priority -1.0, isTemporary() == false
        process.activatePlanForTest(CraftProcess.Mode.EXPLICIT_CRAFT, plan);
        assertTrue(process.isActive());
        assertTrue(process.isCrafting());
        assertEquals(-1.0, process.priority(), 1e-9);
        assertEquals(IBaritoneProcess.DEFAULT_PRIORITY, process.priority(), 1e-9);
        assertFalse(process.isTemporary());
        assertTrue(process.statusSummary().contains("step 1/"));

        // Explicit completion does NOT require temporary segment cleanup
        process.completeForTest();
        assertFalse(process.isActive());
        assertFalse(process.isCrafting());

        // 2. Autonomous mode -> priority -0.6, isTemporary() == true, strictly between Supply (-0.5) and workers (-1.0)
        process.activatePlanForTest(CraftProcess.Mode.AUTONOMOUS_MISSING, plan);
        assertTrue(process.isActive());
        assertTrue(process.isCrafting());
        assertEquals(-0.6, process.priority(), 1e-9);
        assertTrue(process.isTemporary());
        assertTrue("Autonomous craft (-0.6) must be strictly below SupplyProcess (-0.5)",
                process.priority() < SupplyProcess.PRIORITY);
        assertTrue("Autonomous craft (-0.6) must be strictly above primary workers (-1.0)",
                process.priority() > IBaritoneProcess.DEFAULT_PRIORITY);

        // Autonomous completion emits exactly one temporary CANCEL_AND_SET_GOAL cleanup tick at -0.6
        process.completeForTest();
        assertFalse("isCrafting() must be false during segment cleanup", process.isCrafting());
        assertTrue("isActive() must remain true for the single cleanup tick", process.isActive());
        assertTrue("Cleanup tick must remain temporary so resumed worker keeps state", process.isTemporary());
        assertEquals(-0.6, process.priority(), 1e-9);

        PathingCommand cleanupCmd = process.onTick(false, true);
        assertNotNull(cleanupCmd);
        assertEquals(PathingCommandType.CANCEL_AND_SET_GOAL, cleanupCmd.commandType);
        assertNull(cleanupCmd.goal);
        assertTrue("isTemporary() MUST remain true AFTER cleanup onTick() because PathingControlManager checks it post-onTick()",
                process.isTemporary());
        assertFalse("After cleanup tick, CraftProcess must be completely inactive", process.isActive());

        // 3. onLostControl() cancels immediately even from autonomous mode
        process.activatePlanForTest(CraftProcess.Mode.AUTONOMOUS_TOOL, plan);
        assertTrue(process.isActive());
        process.onLostControl();
        assertFalse(process.isActive());
        assertFalse(process.isCrafting());

        // 4. Equipment protection in snapshotInventoryStock: never melt carried pickaxes/armor unless explicit smelt input
        List<ItemStack> inv = Arrays.asList(
                new ItemStack(Items.IRON_PICKAXE, 1),
                new ItemStack(Items.DIAMOND_CHESTPLATE, 1),
                new ItemStack(Items.IRON_SWORD, 1),
                new ItemStack(Items.IRON_INGOT, 3)
        );
        Map<Item, Integer> safeStock = CraftProcess.snapshotInventoryStock(inv, null);
        assertEquals(Integer.valueOf(3), safeStock.get(Items.IRON_INGOT));
        assertFalse(safeStock.containsKey(Items.IRON_PICKAXE));
        assertFalse(safeStock.containsKey(Items.DIAMOND_CHESTPLATE));
        assertFalse(safeStock.containsKey(Items.IRON_SWORD));

        // Explicit #smelt iron_pickaxe allows the explicitly named input
        Map<Item, Integer> explicitStock = CraftProcess.snapshotInventoryStock(inv, Items.IRON_PICKAXE);
        assertEquals(Integer.valueOf(1), explicitStock.get(Items.IRON_PICKAXE));
    }

    @Test
    public void toolReplacementMonitorChecksDurabilitySparesTierCapAndCooldown() {
        ToolReplacementMonitor monitor = new ToolReplacementMonitor();

        // Low-durability iron pickaxe (3 uses left <= threshold 5) with diamonds + iron + cobble + sticks available
        ItemStack almostBrokenIron = new ItemStack(Items.IRON_PICKAXE);
        almostBrokenIron.setDamageValue(almostBrokenIron.getMaxDamage() - 3);
        assertEquals(3, ToolReplacementMonitor.remainingDurability(almostBrokenIron));

        List<ItemStack> lowToolInv = Arrays.asList(
                almostBrokenIron,
                new ItemStack(Items.DIAMOND, 4),
                new ItemStack(Items.IRON_INGOT, 4),
                new ItemStack(Items.COBBLESTONE, 8),
                new ItemStack(Items.STICK, 8)
        );
        RecipePlanner.PlanContext richCtx = RecipePlanner.PlanContext.builder()
                .addInventory(Items.DIAMOND, 4)
                .addInventory(Items.IRON_INGOT, 4)
                .addInventory(Items.COBBLESTONE, 8)
                .addInventory(Items.STICK, 8)
                .addNearbyWorkstation(WorkstationKind.CRAFTING_TABLE)
                .build();

        // 1. Capped at "iron" -> must NOT spend diamonds, crafts IRON_PICKAXE instead
        Optional<ToolReplacementMonitor.PlannedTool> ironPick = monitor.evaluateReplacement(
                ToolKind.PICKAXE, lowToolInv, planner, richCtx, 5, "iron", 100L);
        assertTrue(ironPick.isPresent());
        assertEquals(Items.IRON_PICKAXE, ironPick.get().toolItem());
        assertEquals(ToolTier.IRON, ironPick.get().tier());

        // 2. Capped at "stone" -> crafts STONE_PICKAXE even when iron & diamonds are available
        Optional<ToolReplacementMonitor.PlannedTool> stonePick = monitor.evaluateReplacement(
                ToolKind.PICKAXE, lowToolInv, planner, richCtx, 5, "stone", 120L);
        assertTrue(stonePick.isPresent());
        assertEquals(Items.STONE_PICKAXE, stonePick.get().toolItem());
        assertEquals(ToolTier.STONE, stonePick.get().tier());

        // 3. Capped at "diamond" -> crafts DIAMOND_PICKAXE
        Optional<ToolReplacementMonitor.PlannedTool> diamondPick = monitor.evaluateReplacement(
                ToolKind.PICKAXE, lowToolInv, planner, richCtx, 5, "diamond", 140L);
        assertTrue(diamondPick.isPresent());
        assertEquals(Items.DIAMOND_PICKAXE, diamondPick.get().toolItem());
        assertEquals(ToolTier.DIAMOND, diamondPick.get().tier());

        // 4. Healthy spare pickaxe in inventory -> no-op (never wastes materials!)
        ItemStack sparePickaxe = new ItemStack(Items.STONE_PICKAXE);
        List<ItemStack> invWithSpare = Arrays.asList(almostBrokenIron, sparePickaxe);
        Optional<ToolReplacementMonitor.PlannedTool> skipped = monitor.evaluateReplacement(
                ToolKind.PICKAXE, invWithSpare, planner, richCtx, 5, "iron", 160L);
        assertFalse("Must skip tool crafting when a healthy spare exists", skipped.isPresent());

        // 5. Builder low-tool detector finds low shovel when no spare exists, skips when spare exists
        ItemStack lowShovel = new ItemStack(Items.IRON_SHOVEL);
        lowShovel.setDamageValue(lowShovel.getMaxDamage() - 2);
        assertEquals(Optional.of(ToolKind.SHOVEL),
                ToolReplacementMonitor.detectLowToolForBuilder(List.of(sparePickaxe, lowShovel), 5));
        assertEquals(Optional.empty(),
                ToolReplacementMonitor.detectLowToolForBuilder(List.of(sparePickaxe, lowShovel, new ItemStack(Items.STONE_SHOVEL)), 5));

        // 6. Failure cooldown: uncraftable tool enters 600-tick cooldown and skips re-planning until expiry
        RecipePlanner.PlanContext emptyCtx = RecipePlanner.PlanContext.builder()
                .allowGather(false)
                .build();
        Optional<ToolReplacementMonitor.PlannedTool> failed = monitor.evaluateReplacement(
                ToolKind.HOE, Collections.emptyList(), planner, emptyCtx, 5, "iron", 1000L);
        assertFalse(failed.isPresent());
        assertTrue(monitor.isOnCooldown(ToolKind.HOE, 1000L));
        assertTrue(monitor.isOnCooldown(ToolKind.HOE, 1599L));
        assertFalse(monitor.isOnCooldown(ToolKind.HOE, 1600L));

        // Even with materials present during cooldown (tick 1200), cooldown suppresses repeat attempt
        Optional<ToolReplacementMonitor.PlannedTool> suppressed = monitor.evaluateReplacement(
                ToolKind.HOE, Collections.emptyList(), planner, richCtx, 5, "iron", 1200L);
        assertFalse("Cooldown must block re-planning before 600 ticks elapse", suppressed.isPresent());

        // After cooldown expires (tick 1600), replacement succeeds
        Optional<ToolReplacementMonitor.PlannedTool> afterCooldown = monitor.evaluateReplacement(
                ToolKind.HOE, Collections.emptyList(), planner, richCtx, 5, "iron", 1600L);
        assertTrue(afterCooldown.isPresent());
        assertEquals(Items.IRON_HOE, afterCooldown.get().toolItem());
    }

    @Test
    public void craftAndSmeltCommandsParseFlagsCountsSubcommandsAndTabComplete() throws Exception {
        RecordingCraftProcess recorder = new RecordingCraftProcess();
        IBaritone fakeBaritone = createFakeBaritone(recorder);

        CraftCommand craftCmd = new CraftCommand(fakeBaritone);
        SmeltCommand smeltCmd = new SmeltCommand(fakeBaritone);
        assertTrue(craftCmd.getNames().contains("craft"));
        assertTrue(smeltCmd.getNames().contains("smelt"));
        assertTrue(smeltCmd.getNames().contains("cook"));

        // 1. #craft default count = 1, gatherOverride = null
        craftCmd.execute("craft", new ArgConsumer(null, CommandArguments.from("iron_pickaxe")));
        assertEquals("craft", recorder.lastAction);
        assertEquals(Items.IRON_PICKAXE, recorder.lastItem);
        assertEquals(1, recorder.lastCount);
        assertNull(recorder.lastGatherOverride);

        // 2. #craft --gather stone_pickaxe 3
        craftCmd.execute("craft", new ArgConsumer(null, CommandArguments.from("--gather stone_pickaxe 3")));
        assertEquals("craft", recorder.lastAction);
        assertEquals(Items.STONE_PICKAXE, recorder.lastItem);
        assertEquals(3, recorder.lastCount);
        assertEquals(Boolean.TRUE, recorder.lastGatherOverride);

        // 3. #craft --no-gather chest 2
        craftCmd.execute("craft", new ArgConsumer(null, CommandArguments.from("--no-gather chest 2")));
        assertEquals("craft", recorder.lastAction);
        assertEquals(Items.CHEST, recorder.lastItem);
        assertEquals(2, recorder.lastCount);
        assertEquals(Boolean.FALSE, recorder.lastGatherOverride);

        // 4. #craft status & #craft cancel / stop
        craftCmd.execute("craft", new ArgConsumer(null, CommandArguments.from("status")));
        assertTrue(recorder.statusQueried);
        craftCmd.execute("craft", new ArgConsumer(null, CommandArguments.from("cancel")));
        assertEquals(1, recorder.cancelCalls);
        craftCmd.execute("craft", new ArgConsumer(null, CommandArguments.from("stop")));
        assertEquals(2, recorder.cancelCalls);

        // 5. #smelt raw_iron 16 vs #smelt iron_ingot 16 equivalence
        smeltCmd.execute("smelt", new ArgConsumer(null, CommandArguments.from("raw_iron 16")));
        assertEquals("smelt", recorder.lastAction);
        assertEquals(Items.RAW_IRON, recorder.lastItem);
        assertEquals(16, recorder.lastCount);
        assertNull(recorder.lastGatherOverride);

        smeltCmd.execute("cook", new ArgConsumer(null, CommandArguments.from("--gather iron_ingot 16")));
        assertEquals("smelt", recorder.lastAction);
        assertEquals(Items.IRON_INGOT, recorder.lastItem);
        assertEquals(16, recorder.lastCount);
        assertEquals(Boolean.TRUE, recorder.lastGatherOverride);

        // Verify RecipePlanner resolves both raw_iron and iron_ingot to identical smelting output (iron_ingot)
        assertEquals(Items.IRON_INGOT, planner.resolveSmeltOutput(Items.RAW_IRON));
        assertEquals(Items.IRON_INGOT, planner.resolveSmeltOutput(Items.IRON_INGOT));

        RecipePlanner.PlanContext smeltCtx = RecipePlanner.PlanContext.builder()
                .addInventory(Items.RAW_IRON, 16)
                .addInventory(Items.COAL, 2)
                .addNearbyWorkstation(WorkstationKind.FURNACE)
                .build();
        RecipePlanner.PlanResult fromInput = planner.planSmelt(Items.RAW_IRON, 16, smeltCtx);
        RecipePlanner.PlanResult fromOutput = planner.planSmelt(Items.IRON_INGOT, 16, smeltCtx);
        assertTrue(fromInput.isSuccess());
        assertTrue(fromOutput.isSuccess());
        assertEquals(Items.IRON_INGOT, fromInput.plan().targetItem());
        assertEquals(Items.IRON_INGOT, fromOutput.plan().targetItem());
        assertEquals(16, fromInput.plan().targetCount());
        assertEquals(16, fromOutput.plan().targetCount());

        // #smelt status & cancel
        smeltCmd.execute("smelt", new ArgConsumer(null, CommandArguments.from("status")));
        smeltCmd.execute("smelt", new ArgConsumer(null, CommandArguments.from("cancel")));
        assertEquals(3, recorder.cancelCalls);

        // 6. Tab completion checks
        List<String> craftFlagCompletions = craftCmd.tabComplete("craft",
                new ArgConsumer(null, CommandArguments.from("--", false))).collect(Collectors.toList());
        assertTrue(craftFlagCompletions.contains("--gather"));
        assertTrue(craftFlagCompletions.contains("--no-gather"));

        List<String> craftItemAfterFlag = craftCmd.tabComplete("craft",
                new ArgConsumer(null, CommandArguments.from("--gather iron_pick", false))).collect(Collectors.toList());
        assertTrue(craftItemAfterFlag.contains("minecraft:iron_pickaxe"));

        List<String> smeltCompletions = smeltCmd.tabComplete("smelt",
                new ArgConsumer(null, CommandArguments.from("raw_ir", false))).collect(Collectors.toList());
        assertTrue(smeltCompletions.contains("minecraft:raw_iron"));

        List<String> smeltOutputCompletions = smeltCmd.tabComplete("smelt",
                new ArgConsumer(null, CommandArguments.from("--no-gather iron_ing", false))).collect(Collectors.toList());
        assertTrue(smeltOutputCompletions.contains("minecraft:iron_ingot"));

        // 7. Verify all 12 Sub-Project 6 settings exist with exact spec defaults
        Settings s = BaritoneAPI.getSettings();
        assertEquals(Boolean.FALSE, s.craftAutoGather.defaultValue);
        assertEquals(Boolean.TRUE, s.craftAllowPlaceWorkstations.defaultValue);
        assertEquals(Boolean.TRUE, s.craftPickupPlacedWorkstations.defaultValue);
        assertEquals(Integer.valueOf(32), s.craftWorkstationSearchRadius.defaultValue);
        assertEquals(Integer.valueOf(4), s.craftMaxParallelFurnaces.defaultValue);
        assertEquals(Integer.valueOf(1), s.craftClickDelayTicks.defaultValue);
        assertEquals(Boolean.TRUE, s.craftUseRecipeBookFastPath.defaultValue);
        assertEquals(Integer.valueOf(120), s.craftGatherTimeoutSeconds.defaultValue);
        assertEquals(Boolean.FALSE, s.autoCraftMissing.defaultValue);
        assertEquals(Boolean.FALSE, s.autoCraftTools.defaultValue);
        assertEquals(Integer.valueOf(5), s.autoCraftToolDurabilityThreshold.defaultValue);
        assertEquals("iron", s.autoCraftMaxToolTier.defaultValue);
    }

    private static IBaritone createFakeBaritone(ICraftProcess craftProcess) {
        return (IBaritone) Proxy.newProxyInstance(
                IBaritone.class.getClassLoader(),
                new Class<?>[]{IBaritone.class},
                (proxy, method, args) -> {
                    if ("getCraftProcess".equals(method.getName())) {
                        return craftProcess;
                    }
                    return null;
                }
        );
    }

    private static final class RecordingCraftProcess implements ICraftProcess {
        String lastAction;
        Item lastItem;
        int lastCount;
        Boolean lastGatherOverride;
        boolean statusQueried;
        int cancelCalls;
        boolean active;

        @Override
        public boolean craft(Item item, int count, Boolean gatherOverride) {
            this.lastAction = "craft";
            this.lastItem = item;
            this.lastCount = count;
            this.lastGatherOverride = gatherOverride;
            this.active = true;
            return true;
        }

        @Override
        public boolean smelt(Item itemOrInput, int count, Boolean gatherOverride) {
            this.lastAction = "smelt";
            this.lastItem = itemOrInput;
            this.lastCount = count;
            this.lastGatherOverride = gatherOverride;
            this.active = true;
            return true;
        }

        @Override
        public boolean requestCraftMissing(Map<Item, Integer> missingItems) {
            return false;
        }

        @Override
        public boolean requestToolReplacement(ToolKind kind) {
            return false;
        }

        @Override
        public boolean isCrafting() {
            return active;
        }

        @Override
        public String statusSummary() {
            statusQueried = true;
            return active ? "step 1/1: " + lastAction : "Idle";
        }

        @Override
        public void cancel() {
            cancelCalls++;
            active = false;
        }

        @Override
        public boolean isActive() {
            return active;
        }

        @Override
        public PathingCommand onTick(boolean calcFailed, boolean isSafeToCancel) {
            return new PathingCommand(null, PathingCommandType.DEFER);
        }

        @Override
        public boolean isTemporary() {
            return false;
        }

        @Override
        public void onLostControl() {
            active = false;
        }

        @Override
        public String displayName0() {
            return "RecordingCraft";
        }
    }
}
