/*
 * Copyright (c) Forge Development LLC and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.fml;

import java.util.Map;
import java.util.function.Function;
import net.neoforged.bus.api.IEventBus;
import org.jetbrains.annotations.ApiStatus;

@ApiStatus.Internal
public interface IBindingsProvider {
    IEventBus getGameBus();

    /// {@return a map of additional constructor-injectable arguments for mod containers} Mod containers may use this
    /// to provide additional arguments that may be injected into mod class constructors. 
    /// 
    /// Duplicates of any built-in constructor-injectable argument types are ignored. 
    default Map<Class<?>, Function<ModContainer, ?>> getModConstructorInjectables() {
        return Map.of();
    }
}
