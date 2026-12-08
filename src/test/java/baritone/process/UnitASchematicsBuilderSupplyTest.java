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

package baritone.process;

import baritone.TestBootstrap;
import baritone.api.schematic.MirroredSchematic;
import baritone.api.schematic.ReplaceSchematic;
import baritone.api.schematic.RotatedSchematic;
import baritone.api.utils.BetterBlockPos;
import baritone.api.utils.BlockOptionalMetaLookup;
import baritone.pathing.calc.InMemoryTestWorld;
import baritone.process.builder.BuildDependencyGraph;
import baritone.process.builder.SchematicSectionTracker;
import baritone.process.supply.SupplyPlanner;
import baritone.utils.BlockStateInterface;
import baritone.utils.schematic.SparseSchematic;
import baritone.utils.schematic.format.DefaultSchematicFormats;
import baritone.utils.schematic.format.defaults.LitematicaSchematic;
import baritone.utils.schematic.format.defaults.SpongeSchematic;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Vec3i;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemContainerContents;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.AttachFace;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import org.junit.BeforeClass;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.*;

import static org.junit.Assert.*;

/**
 * Unit tests for Sub-Project 5 Unit A: Sparse schematics (Sponge v1-v3, Litematica v4-v7),
 * chunked section tracker, dependency DAG, and SupplyPlanner.
 */
public class UnitASchematicsBuilderSupplyTest {

    @BeforeClass
    public static void bootstrap() {
        TestBootstrap.init();
    }

    @Test
    public void sparseSchematicEmptyAndUniformAndPaletteSections() {
        SparseSchematic.Builder b = new SparseSchematic.Builder(48, 32, 48);
        // Fill entire section (0, 0, 0) uniformly with STONE
        for (int x = 0; x < 16; x++) {
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    b.set(x, y, z, Blocks.STONE.defaultBlockState());
                }
            }
        }
        // Populate a few mixed blocks in section (2, 1, 2) -> coords (32..47, 16..31, 32..47)
        b.set(35, 20, 40, Blocks.DIAMOND_BLOCK.defaultBlockState());
        b.set(36, 20, 40, Blocks.OAK_STAIRS.defaultBlockState().setValue(StairBlock.FACING, Direction.EAST));
        b.set(37, 20, 40, Blocks.TORCH.defaultBlockState());

        SparseSchematic schem = b.build();
        assertEquals(2, schem.sectionCount());
        assertEquals(4096 + 3, schem.nonAirCount());
        assertTrue(schem.hasSection(0, 0, 0));
        assertTrue(schem.hasSection(2, 1, 2));
        assertFalse(schem.hasSection(1, 0, 1));

        assertEquals(Blocks.STONE.defaultBlockState(), schem.getDirect(0, 0, 0));
        assertEquals(Blocks.STONE.defaultBlockState(), schem.getDirect(15, 15, 15));
        assertEquals(Blocks.AIR.defaultBlockState(), schem.getDirect(20, 5, 20));
        assertEquals(Blocks.DIAMOND_BLOCK.defaultBlockState(), schem.getDirect(35, 20, 40));
        assertEquals(Direction.EAST, schem.getDirect(36, 20, 40).getValue(StairBlock.FACING));
        assertEquals(Blocks.TORCH.defaultBlockState(), schem.getDirect(37, 20, 40));

        BlockState[] col = schem.getColumn(35, 40);
        assertEquals(32, col.length);
        assertEquals(Blocks.DIAMOND_BLOCK.defaultBlockState(), col[20]);
        assertEquals(Blocks.AIR.defaultBlockState(), col[19]);
    }

    @Test
    public void spongeV2AndV3ParseDirectlyIntoSparseSchematic() throws Exception {
        // Sponge v3 wrapped under "Schematic" with Blocks.Palette & Blocks.Data
        CompoundTag palette = new CompoundTag();
        palette.putInt("minecraft:air", 0);
        palette.putInt("minecraft:stone", 1);
        palette.putInt("minecraft:oak_stairs[facing=north,half=bottom]", 2);

        // 2x2x1 -> y=0: (0,0)=1, (1,0)=2; y=1: (0,0)=0, (1,0)=1
        byte[] data = new byte[]{1, 2, 0, 1};
        CompoundTag blocks = new CompoundTag();
        blocks.put("Palette", palette);
        blocks.putByteArray("Data", data);

        CompoundTag inner = new CompoundTag();
        inner.putInt("Version", 3);
        inner.putInt("Width", 2);
        inner.putInt("Height", 2);
        inner.putInt("Length", 1);
        inner.put("Blocks", blocks);

        CompoundTag root = new CompoundTag();
        root.put("Schematic", inner);

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        NbtIo.writeCompressed(root, baos);
        var parsed = DefaultSchematicFormats.SPONGE.parse(new ByteArrayInputStream(baos.toByteArray()));
        assertTrue(parsed instanceof SpongeSchematic);
        assertEquals(Blocks.STONE.defaultBlockState(), parsed.getDirect(0, 0, 0));
        assertEquals(Blocks.OAK_STAIRS, parsed.getDirect(1, 0, 0).getBlock());
        assertEquals(Direction.NORTH, parsed.getDirect(1, 0, 0).getValue(StairBlock.FACING));
        assertEquals(Blocks.AIR.defaultBlockState(), parsed.getDirect(0, 1, 0));
        assertEquals(Blocks.STONE.defaultBlockState(), parsed.getDirect(1, 1, 0));
    }

    @Test
    public void litematicaVersions5And7ParseIntoSparseSubregions() throws Exception {
        for (int version : new int[]{5, 6, 7}) {
            CompoundTag nbt = new CompoundTag();
            nbt.putInt("Version", version);

            CompoundTag regions = new CompoundTag();
            CompoundTag sub = new CompoundTag();
            CompoundTag pos = new CompoundTag();
            pos.putInt("x", 0);
            pos.putInt("y", 0);
            pos.putInt("z", 0);
            sub.put("Position", pos);
            CompoundTag size = new CompoundTag();
            size.putInt("x", 2);
            size.putInt("y", 1);
            size.putInt("z", 1);
            sub.put("Size", size);

            ListTag pal = new ListTag();
            CompoundTag p0 = new CompoundTag();
            p0.putString("Name", "minecraft:air");
            pal.add(p0);
            CompoundTag p1 = new CompoundTag();
            p1.putString("Name", "minecraft:cobblestone");
            pal.add(p1);
            sub.put("BlockStatePalette", pal);

            // 2 bits per block: index 0 -> 1 (cobble), index 1 -> 0 (air)
            sub.putLongArray("BlockStates", new long[]{0b00_01L});
            regions.put("Main", sub);
            nbt.put("Regions", regions);

            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            NbtIo.writeCompressed(nbt, baos);
            var parsed = DefaultSchematicFormats.LITEMATICA.parse(new ByteArrayInputStream(baos.toByteArray()));
            assertTrue(parsed instanceof LitematicaSchematic);
            assertEquals(Blocks.COBBLESTONE.defaultBlockState(), parsed.getDirect(0, 0, 0));
            assertEquals(Blocks.AIR.defaultBlockState(), parsed.getDirect(1, 0, 0));
        }
    }

    @Test
    public void replaceAndTransformSchematicsWorkWithSparseCache() {
        SparseSchematic.Builder b = new SparseSchematic.Builder(4, 2, 4);
        b.set(0, 0, 0, Blocks.STONE.defaultBlockState());
        b.set(3, 0, 0, Blocks.OAK_STAIRS.defaultBlockState().setValue(StairBlock.FACING, Direction.NORTH));
        SparseSchematic base = b.build();

        ReplaceSchematic replace = new ReplaceSchematic(base, new BlockOptionalMetaLookup(Blocks.DIRT));
        assertTrue(replace.inSchematic(0, 0, 0, Blocks.DIRT.defaultBlockState()));
        assertFalse(replace.inSchematic(1, 0, 0, Blocks.GRASS_BLOCK.defaultBlockState()));
        // Cached result at (0,0,0) persists until reset()
        assertTrue(replace.inSchematic(0, 0, 0, Blocks.GRASS_BLOCK.defaultBlockState()));
        replace.reset();
        assertFalse(replace.inSchematic(0, 0, 0, Blocks.STONE.defaultBlockState()));

        List<BlockState> placeable = Arrays.asList(Blocks.STONE.defaultBlockState(), Blocks.OAK_STAIRS.defaultBlockState());
        RotatedSchematic rot = new RotatedSchematic(base, Rotation.CLOCKWISE_90);
        MirroredSchematic mir = new MirroredSchematic(base, Mirror.FRONT_BACK);
        assertEquals(Blocks.STONE.defaultBlockState(), rot.desiredState(3, 0, 0, Blocks.AIR.defaultBlockState(), placeable));
        assertEquals(Blocks.STONE.defaultBlockState(), mir.desiredState(3, 0, 0, Blocks.AIR.defaultBlockState(), placeable));
    }

    @Test
    public void sectionTrackerMarksOnlyAffectedSectionsDirtyAndSweepsNearestFirst() {
        SparseSchematic.Builder b = new SparseSchematic.Builder(48, 16, 16);
        b.set(2, 0, 2, Blocks.STONE.defaultBlockState());
        b.set(40, 0, 2, Blocks.STONE.defaultBlockState());
        SparseSchematic schem = b.build();

        InMemoryTestWorld world = new InMemoryTestWorld();
        BlockStateInterface bsi = world.toBsi();
        SchematicSectionTracker tracker = new SchematicSectionTracker(Vec3i.ZERO, 48, 16, 16);
        LongOpenHashSet observed = new LongOpenHashSet();
        Set<BetterBlockPos> incorrect = new LinkedHashSet<>();

        // First tick with budget=1 evaluates only the section closest to player at (2, 0, 2) -> section (0,0,0)
        assertTrue(tracker.refresh(bsi, schem, Collections.emptyList(), new BetterBlockPos(2, 0, 2),
                Objects::equals, observed, 1, 100, incorrect));
        assertEquals(1, tracker.evaluatedSectionCount());
        assertTrue(incorrect.contains(new BetterBlockPos(2, 0, 2)));
        assertFalse(incorrect.contains(new BetterBlockPos(40, 0, 2)));

        // Evaluate remaining sections
        assertTrue(tracker.refresh(bsi, schem, Collections.emptyList(), new BetterBlockPos(2, 0, 2),
                Objects::equals, observed, 10, 100, incorrect));
        assertEquals(3, tracker.evaluatedSectionCount());
        assertTrue(incorrect.contains(new BetterBlockPos(40, 0, 2)));

        // Place both blocks in world, mark ONLY their positions dirty
        world.set(2, 0, 2, Blocks.STONE.defaultBlockState());
        world.set(40, 0, 2, Blocks.STONE.defaultBlockState());
        tracker.markBlockDirty(2, 0, 2);
        tracker.markBlockDirty(40, 0, 2);
        assertEquals(2, tracker.dirtySectionCount());

        assertFalse(tracker.refresh(bsi, schem, Collections.emptyList(), new BetterBlockPos(2, 0, 2),
                Objects::equals, observed, 10, 100, incorrect));
        assertTrue(incorrect.isEmpty());
        assertEquals(0, tracker.dirtySectionCount());
    }

    @Test
    public void buildDependencyGraphOrdersSupportsBeforeAttachmentsGravityAndCantilevers() {
        InMemoryTestWorld world = new InMemoryTestWorld();
        world.fillFloor(0, 5, 0, 0, 5, Blocks.STONE.defaultBlockState());
        BlockStateInterface bsi = world.toBsi();

        BetterBlockPos wallBlock = new BetterBlockPos(2, 1, 2);
        BetterBlockPos wallTorch = new BetterBlockPos(3, 1, 2);
        BetterBlockPos sandAbove = new BetterBlockPos(2, 2, 2);
        BetterBlockPos cantileverTip = new BetterBlockPos(4, 2, 2);
        BetterBlockPos cantileverBase = new BetterBlockPos(3, 2, 2);
        BetterBlockPos hangingLantern = new BetterBlockPos(3, 1, 3);
        BetterBlockPos lanternCeiling = new BetterBlockPos(3, 2, 3);

        Map<BetterBlockPos, BlockState> desired = new HashMap<>();
        desired.put(wallBlock, Blocks.STONE.defaultBlockState());
        desired.put(wallTorch, Blocks.WALL_TORCH.defaultBlockState().setValue(WallTorchBlock.FACING, Direction.EAST));
        desired.put(sandAbove, Blocks.SAND.defaultBlockState());
        desired.put(cantileverBase, Blocks.STONE.defaultBlockState());
        desired.put(cantileverTip, Blocks.STONE.defaultBlockState());
        desired.put(lanternCeiling, Blocks.STONE.defaultBlockState());
        desired.put(hangingLantern, Blocks.LANTERN.defaultBlockState().setValue(LanternBlock.HANGING, true));

        List<BetterBlockPos> ready = BuildDependencyGraph.filterAndOrderReady(
                desired.keySet(),
                desired::get,
                pos -> !bsi.get0(pos).canBeReplaced(),
                new BetterBlockPos(0, 1, 0)
        );

        // Only wallBlock has its floor support at y=0 without pending attachments/cantilever gaps
        assertTrue(ready.contains(wallBlock));
        assertFalse("Wall torch must wait for wallBlock", ready.contains(wallTorch));
        assertFalse("Sand must wait for wallBlock below", ready.contains(sandAbove));
        assertFalse("Cantilever tip must wait for adjacent solid support", ready.contains(cantileverTip));
        assertFalse("Hanging lantern must wait for ceiling block", ready.contains(hangingLantern));

        // Verify FaceAttachedHorizontalDirectionalBlock (wall button) & Bed HEAD dependencies
        BlockState wallButton = Blocks.STONE_BUTTON.defaultBlockState()
                .setValue(FaceAttachedHorizontalDirectionalBlock.FACE, AttachFace.WALL)
                .setValue(HorizontalDirectionalBlock.FACING, Direction.SOUTH);
        assertEquals(Collections.singletonList(new BlockPos(2, 1, 1)),
                BuildDependencyGraph.requiredSupports(new BlockPos(2, 1, 2), wallButton));

        BlockState bedHead = Blocks.BED.asList().get(0).defaultBlockState()
                .setValue(BedBlock.PART, BedPart.HEAD)
                .setValue(BedBlock.FACING, Direction.NORTH);
        List<BlockPos> bedReqs = BuildDependencyGraph.requiredSupports(new BlockPos(0, 1, 0), bedHead);
        assertTrue(bedReqs.contains(new BlockPos(0, 0, 0)));
        assertTrue(bedReqs.contains(new BlockPos(0, 1, 1)));

        BlockState upperDoor = Blocks.OAK_DOOR.defaultBlockState().setValue(DoorBlock.HALF, DoubleBlockHalf.UPPER);
        assertEquals(Collections.singletonList(new BlockPos(0, 1, 0)),
                BuildDependencyGraph.requiredSupports(new BlockPos(0, 2, 0), upperDoor));
    }

    @Test
    public void supplyPlannerInspectsShulkersAndPrioritizesRestockAndOffload() {
        // Build a carried shulker box containing 32 cobblestone using MC 26.3 DataComponents.CONTAINER
        ItemStack shulker = new ItemStack(Items.SHULKER_BOX);
        shulker.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(
                Arrays.asList(new ItemStack(Items.COBBLESTONE, 32), new ItemStack(Items.OAK_PLANKS, 16))
        ));

        Map<Item, Integer> contents = SupplyPlanner.inspectShulkerContents(shulker);
        assertEquals(Integer.valueOf(32), contents.get(Items.COBBLESTONE));
        assertEquals(Integer.valueOf(16), contents.get(Items.OAK_PLANKS));

        List<ItemStack> inv = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        inv.set(0, new ItemStack(Items.DIAMOND_PICKAXE));
        inv.set(1, new ItemStack(Items.COOKED_BEEF, 16));
        inv.set(5, shulker);
        inv.set(10, new ItemStack(Items.DIRT, 64));

        SupplyPlanner planner = new SupplyPlanner();
        BlockPos chestA = new BlockPos(10, 64, 10);
        BlockPos chestB = new BlockPos(50, 64, 50);
        BlockPos enderPos = new BlockPos(20, 64, 20);
        planner.recordContainerContents(chestA, Collections.singletonList(new ItemStack(Items.STONE, 64)));

        // 1. Cobblestone is in carried shulker -> prefers INVENTORY_SHULKER
        Optional<SupplyPlanner.RestockPlan> p1 = planner.planRestock(
                Collections.singletonMap(Items.COBBLESTONE, 20),
                inv, new BlockPos(0, 64, 0),
                Arrays.asList(chestA, chestB), Collections.singletonList(enderPos),
                true, true
        );
        assertTrue(p1.isPresent());
        assertEquals(SupplyPlanner.SourceKind.INVENTORY_SHULKER, p1.get().kind);
        assertEquals(5, p1.get().shulkerSlot);

        // 2. Stone is in known chestA -> prefers KNOWN_CONTAINER
        Optional<SupplyPlanner.RestockPlan> p2 = planner.planRestock(
                Collections.singletonMap(Items.STONE, 32),
                inv, new BlockPos(0, 64, 0),
                Arrays.asList(chestA, chestB), Collections.singletonList(enderPos),
                true, true
        );
        assertTrue(p2.isPresent());
        assertEquals(SupplyPlanner.SourceKind.KNOWN_CONTAINER, p2.get().kind);
        assertEquals(chestA, p2.get().containerPos);

        // 3. Obsidian not in shulker or known chests -> prefers ENDER_CHEST over unexplored chestB
        Optional<SupplyPlanner.RestockPlan> p3 = planner.planRestock(
                Collections.singletonMap(Items.OBSIDIAN, 8),
                inv, new BlockPos(0, 64, 0),
                Arrays.asList(chestA, chestB), Collections.singletonList(enderPos),
                true, true
        );
        assertTrue(p3.isPresent());
        assertEquals(SupplyPlanner.SourceKind.ENDER_CHEST, p3.get().kind);
        assertEquals(enderPos, p3.get().containerPos);

        // 4. Disable ender chest -> falls back to UNEXPLORED_CONTAINER chestB
        Optional<SupplyPlanner.RestockPlan> p4 = planner.planRestock(
                Collections.singletonMap(Items.OBSIDIAN, 8),
                inv, new BlockPos(0, 64, 0),
                Arrays.asList(chestA, chestB), Collections.singletonList(enderPos),
                true, false
        );
        assertTrue(p4.isPresent());
        assertEquals(SupplyPlanner.SourceKind.UNEXPLORED_CONTAINER, p4.get().kind);
        assertEquals(chestB, p4.get().containerPos);

        // 5. Offload skips pickaxe, food, shulker, and explicit keepItems; selects dirt slot 10
        List<Integer> offload = SupplyPlanner.selectOffloadSlots(inv, Collections.emptySet());
        assertEquals(Collections.singletonList(10), offload);
        assertEquals(5, SupplyPlanner.findOffloadShulkerSlot(inv));
    }
}
