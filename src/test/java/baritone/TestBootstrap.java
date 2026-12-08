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

package baritone;

import net.minecraft.SharedConstants;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.HolderSet;
import net.minecraft.core.Registry;
import net.minecraft.core.component.DataComponentInitializers;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.tags.TagKey;
import net.minecraft.world.item.Items;

import java.util.Optional;
import java.util.stream.Stream;

/**
 * Shared headless MC 26.3 test bootstrap that initializes registries and binds item data components
 * so {@link net.minecraft.world.item.ItemStack} creation works identically to in-game runtime.
 */
public final class TestBootstrap {

    private static volatile boolean initialized;

    private TestBootstrap() {
    }

    public static synchronized void init() {
        if (initialized) {
            return;
        }
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        if (!Items.STONE.builtInRegistryHolder().areComponentsBound()) {
            HolderLookup.Provider base = VanillaRegistries.createWorldLookup();
            HolderLookup.Provider lenient = new HolderLookup.Provider() {
                @Override
                public Stream<ResourceKey<? extends Registry<?>>> listRegistryKeys() {
                    return base.listRegistryKeys();
                }

                @Override
                public <T> Optional<? extends HolderLookup.RegistryLookup<T>> lookup(ResourceKey<? extends Registry<? extends T>> key) {
                    return base.lookup(key).map(parent -> new HolderLookup.RegistryLookup.Delegate<T>() {
                        @Override
                        public HolderLookup.RegistryLookup<T> parent() {
                            return parent;
                        }

                        @Override
                        public Optional<HolderSet.Named<T>> get(TagKey<T> tagKey) {
                            Optional<HolderSet.Named<T>> existing = parent.get(tagKey);
                            return existing.isPresent() ? existing : Optional.of(HolderSet.emptyNamed(parent, tagKey));
                        }
                    });
                }
            };
            BuiltInRegistries.DATA_COMPONENT_INITIALIZERS
                    .build(lenient)
                    .forEach(DataComponentInitializers.PendingComponents::apply);
        }
        initialized = true;
    }
}
