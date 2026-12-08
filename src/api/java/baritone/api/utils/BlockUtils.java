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

package baritone.api.utils;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.block.Block;

import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

public class BlockUtils {

    private static final ConcurrentHashMap<String, Optional<Block>> resourceCache = new ConcurrentHashMap<>();

    public static String blockToString(Block block) {
        Identifier loc = BuiltInRegistries.BLOCK.getKey(block);
        String name = loc.getPath(); // normally, only write the part after the minecraft:
        if (!loc.getNamespace().equals("minecraft")) {
            // Baritone is running on top of forge with mods installed, perhaps?
            name = loc.toString(); // include the namespace with the colon
        }
        return name;
    }

    public static Block stringToBlockRequired(String name) {
        Block block = stringToBlockNullable(name);

        if (block == null) {
            throw new IllegalArgumentException(String.format("Invalid block name %s", name));
        }

        return block;
    }

    public static Block stringToBlockNullable(String name) {
        if (name == null) {
            return null;
        }
        Optional<Block> cached = resourceCache.get(name);
        if (cached != null) {
            return cached.orElse(null);
        }
        Optional<Block> resolved = resourceCache.computeIfAbsent(name, key -> {
            Identifier id = Identifier.tryParse(key.contains(":") ? key : "minecraft:" + key);
            return id == null ? Optional.empty() : BuiltInRegistries.BLOCK.getOptional(id);
        });
        return resolved.orElse(null);
    }

    private BlockUtils() {}
}
