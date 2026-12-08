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

package baritone.utils.schematic.format.defaults;

import baritone.utils.schematic.SparseSchematic;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Supports Sponge Schematic Specification v1, v2, and v3, streaming directly into a
 * {@link SparseSchematic} without allocating dense intermediate block arrays.
 *
 * @author Brady
 * @since 12/27/2019
 */
public final class SpongeSchematic extends SparseSchematic {

    public SpongeSchematic(CompoundTag nbt) {
        super();
        CompoundTag root = nbt.getCompound("Schematic").orElse(nbt);
        int version = root.getInt("Version").orElse(2);
        int width = root.getInt("Width").orElse(0);
        int height = root.getInt("Height").orElse(0);
        int length = root.getInt("Length").orElse(0);

        CompoundTag paletteTag;
        byte[] rawBlockData;
        if (version >= 3 && root.contains("Blocks")) {
            CompoundTag blocksTag = root.getCompound("Blocks").orElseThrow(
                    () -> new IllegalArgumentException("Sponge v3 schematic missing Blocks compound"));
            paletteTag = blocksTag.getCompound("Palette").orElse(new CompoundTag());
            rawBlockData = blocksTag.getByteArray("Data").orElseThrow(
                    () -> new IllegalArgumentException("Sponge v3 schematic missing Blocks.Data"));
        } else {
            paletteTag = root.getCompound("Palette").orElse(new CompoundTag());
            rawBlockData = root.getByteArray("BlockData").orElseThrow(
                    () -> new IllegalArgumentException("Sponge schematic missing BlockData"));
        }

        Int2ObjectOpenHashMap<BlockState> palette = new Int2ObjectOpenHashMap<>(paletteTag.size());
        for (String tag : paletteTag.keySet()) {
            int index = paletteTag.getInt(tag).orElse(0);

            SerializedBlockState serializedState = SerializedBlockState.getFromString(tag);
            if (serializedState == null) {
                throw new IllegalArgumentException("Unable to parse palette tag: " + tag);
            }

            BlockState state = serializedState.deserialize();
            if (state == null) {
                throw new IllegalArgumentException("Unable to deserialize palette tag: " + tag);
            }

            palette.put(index, state);
        }

        SparseSchematic.Builder builder = new SparseSchematic.Builder(width, height, length);
        // Zero-allocation VarInt streaming directly into sparse 16x16x16 sections.
        int offset = 0;
        for (int y = 0; y < height; y++) {
            for (int z = 0; z < length; z++) {
                for (int x = 0; x < width; x++) {
                    if (offset >= rawBlockData.length) {
                        throw new IllegalArgumentException("No remaining bytes in BlockData for complete schematic");
                    }
                    int value = 0;
                    int shift = 0;
                    while (true) {
                        if (offset >= rawBlockData.length) {
                            throw new IllegalArgumentException("Truncated VarInt in BlockData");
                        }
                        byte b = rawBlockData[offset++];
                        value |= (b & 0x7F) << shift;
                        if ((b & 0x80) == 0) {
                            break;
                        }
                        shift += 7;
                        if (shift > 35) {
                            throw new IllegalArgumentException("VarInt too big in BlockData");
                        }
                    }
                    BlockState state = palette.get(value);
                    if (state == null) {
                        throw new IllegalArgumentException("Invalid Palette Index " + value);
                    }
                    builder.set(x, y, z, state);
                }
            }
        }
        adopt(builder);
    }

    private static final class SerializedBlockState {

        private static final Pattern REGEX = Pattern.compile(
                "(?<location>([a-z0-9_.-]+:)?[a-z0-9_./-]+)(\\[(?<properties>[^\\]]+)])?");

        private final Identifier identifier;
        private final Map<String, String> properties;
        private BlockState blockState;

        private SerializedBlockState(Identifier identifier, Map<String, String> properties) {
            this.identifier = identifier;
            this.properties = properties;
        }

        private BlockState deserialize() {
            if (this.blockState == null) {
                Block block = BuiltInRegistries.BLOCK.get(this.identifier)
                        .map(Holder.Reference::value)
                        .orElse(Blocks.AIR);
                this.blockState = block.defaultBlockState();

                this.properties.keySet().stream().sorted(String::compareTo).forEachOrdered(key -> {
                    Property<?> property = block.getStateDefinition().getProperty(key);
                    if (property != null) {
                        this.blockState = setPropertyValue(this.blockState, property, this.properties.get(key));
                    }
                });
            }
            return this.blockState;
        }

        private static SerializedBlockState getFromString(String s) {
            Matcher m = REGEX.matcher(s);
            if (!m.matches()) {
                return null;
            }

            try {
                String location = m.group("location");
                String properties = m.group("properties");

                Identifier identifier = Identifier.parse(location);
                Map<String, String> propertiesMap = new HashMap<>();
                if (properties != null) {
                    for (String property : properties.split(",")) {
                        int eq = property.indexOf('=');
                        if (eq > 0 && eq < property.length() - 1) {
                            propertiesMap.put(property.substring(0, eq).trim(), property.substring(eq + 1).trim());
                        }
                    }
                }

                return new SerializedBlockState(identifier, propertiesMap);
            } catch (Exception e) {
                return null;
            }
        }

        private static <T extends Comparable<T>> BlockState setPropertyValue(BlockState state, Property<T> property, String value) {
            Optional<T> parsed = property.getValue(value);
            if (parsed.isPresent()) {
                return state.setValue(property, parsed.get());
            } else {
                throw new IllegalArgumentException("Invalid value for property " + property);
            }
        }
    }
}
