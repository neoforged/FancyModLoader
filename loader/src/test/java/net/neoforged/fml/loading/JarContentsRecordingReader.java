/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.fml.loading;

import cpw.mods.jarhandling.JarContents;
import java.net.URI;
import java.nio.file.Path;
import java.util.List;
import net.neoforged.neoforgespi.locating.IModFile;
import net.neoforged.neoforgespi.locating.IModFileReader;
import net.neoforged.neoforgespi.locating.ModFileDiscoveryAttributes;
import org.jetbrains.annotations.Nullable;

public class JarContentsRecordingReader implements IModFileReader {
    record RecordedJar(Path primaryPath, ModFileDiscoveryAttributes attributes, @Nullable URI manifestUri) {}

    private static volatile @Nullable List<RecordedJar> activeSink;

    static AutoCloseable recordTo(List<RecordedJar> sink) {
        activeSink = sink;
        return () -> activeSink = null;
    }

    @Override
    public int getPriority() {
        return Integer.MAX_VALUE;
    }

    @Override
    public @Nullable IModFile read(JarContents jar, ModFileDiscoveryAttributes attributes) {
        var sink = activeSink;
        if (sink != null) {
            sink.add(new RecordedJar(
                    jar.getPrimaryPath(),
                    attributes,
                    jar.findFile("META-INF/neoforge.mods.toml").orElse(null)));
        }
        return null;
    }
}
