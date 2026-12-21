/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.fml.jarcontents;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.stream.Stream;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;
import org.openjdk.jmh.infra.Blackhole;

/**
 * Measures how {@link JarFileContents} scales with the number of entries in a jar.
 * File contents are empty since only the entry count matters for these operations.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 2, time = 500, timeUnit = TimeUnit.MILLISECONDS)
@Measurement(iterations = 3, time = 500, timeUnit = TimeUnit.MILLISECONDS)
@Fork(1)
public class JarFileContentsBenchmark {
    private static final String MOD_ID = "examplemod";
    // A typical nested pack root that most mod jars do not contain.
    private static final String ABSENT_PREFIX = "resourcepacks/builtin/data/othermod/tags/block";
    // Roughly 25% of the generated entries.
    private static final String LARGE_PREFIX = "data/" + MOD_ID;

    @Param({ "10", "1000", "100000" })
    public int entries;

    private Path tempDir;
    private Path jarPath;

    /**
     * Kept separate so the open* benchmarks don't share an open jar, which would let the JDK
     * reuse its cached central directory and hide the cost of opening.
     */
    @State(Scope.Benchmark)
    public static class OpenJar {
        private JarFileContents contents;

        @Setup
        public void open(JarFileContentsBenchmark benchmark) throws IOException {
            contents = new JarFileContents(benchmark.jarPath);
        }

        @TearDown
        public void close() {
            contents.close();
        }
    }

    @Setup
    public void setup() throws IOException {
        tempDir = Files.createTempDirectory("fml-jar-bench");
        jarPath = tempDir.resolve("bench-" + entries + ".jar");
        writeModLikeJar(jarPath, entries);
    }

    @TearDown
    public void tearDown() throws IOException {
        try (Stream<Path> files = Files.walk(tempDir)) {
            for (var p : files.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(p);
            }
        }
    }

    @Benchmark
    public void visitAbsentPrefix(OpenJar jar, Blackhole bh) {
        jar.contents.visitContent(ABSENT_PREFIX, (path, resource) -> bh.consume(path));
    }

    @Benchmark
    public void visitLargePrefix(OpenJar jar, Blackhole bh) {
        jar.contents.visitContent(LARGE_PREFIX, (path, resource) -> bh.consume(path));
    }

    /**
     * Mirrors mod discovery, which opens jars and only visits them whole, so it must not pay for indexing.
     */
    @Benchmark
    public void openAndVisitAll(Blackhole bh) throws IOException {
        try (var jar = new JarFileContents(jarPath)) {
            jar.visitContent((path, resource) -> bh.consume(path));
        }
    }

    /**
     * Writes a jar laid out like a typical mod: classes, assets and data, including directory entries.
     * Files are roughly 45% classes, 25% assets and 30% data, plus the directory entries.
     */
    static void writeModLikeJar(Path path, int entryCount) throws IOException {
        var manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        var writer = new EntryWriter(entryCount);
        try (var out = new JarOutputStream(Files.newOutputStream(path), manifest)) {
            writer.out = out;
            writer.written = 1;
            for (int i = 0; writer.hasRoom(); i++) {
                writer.file("com/example/" + MOD_ID + "/pkg" + (i % 50) + "/Class" + i + ".class");
                writer.file("com/example/" + MOD_ID + "/pkg" + (i % 50) + "/Class" + i + "$Inner.class");
                writer.file("assets/" + MOD_ID + "/textures/block/tex" + i + ".png");
                writer.file("data/" + MOD_ID + "/recipe/r" + i + ".json");
                writer.file("com/example/" + MOD_ID + "/api/pkg" + (i % 20) + "/Api" + i + ".class");
                writer.file("assets/" + MOD_ID + "/models/item/m" + i + ".json");
                writer.file("data/" + MOD_ID + "/loot_table/blocks/l" + i + ".json");
                writer.file("com/example/" + MOD_ID + "/impl/pkg" + (i % 30) + "/Impl" + i + ".class");
                writer.file("data/" + MOD_ID + "/tags/block/t" + i + ".json");
                writer.file("data/minecraft/tags/item/t" + i + ".json");
                writer.file("com/example/" + MOD_ID + "/client/pkg" + (i % 10) + "/Client" + i + ".class");
                writer.file("assets/" + MOD_ID + "/lang/l" + i + ".json");
                writer.file("data/" + MOD_ID + "/advancement/a" + i + ".json");
                writer.file("assets/" + MOD_ID + "/blockstates/b" + i + ".json");
                writer.file("com/example/" + MOD_ID + "/data/pkg" + (i % 10) + "/Data" + i + ".class");
                writer.file("com/example/" + MOD_ID + "/mixin/pkg" + (i % 5) + "/Mixin" + i + ".class");
                writer.file("assets/" + MOD_ID + "/sounds/s" + i + ".ogg");
                writer.file("com/example/" + MOD_ID + "/util/Util" + i + ".class");
                writer.file("com/example/" + MOD_ID + "/net/Packet" + i + ".class");
                writer.file("data/" + MOD_ID + "/worldgen/w" + i + ".json");
            }
        }
    }

    private static final class EntryWriter {
        private static final long FIXED_TIME = 1_700_000_000_000L;
        private static final long EMPTY_CRC = new CRC32().getValue();

        private final int limit;
        private final Set<String> directories = new HashSet<>();
        private JarOutputStream out;
        private int written;

        EntryWriter(int limit) {
            this.limit = limit;
        }

        boolean hasRoom() {
            return written < limit;
        }

        void file(String name) throws IOException {
            if (!hasRoom()) {
                return;
            }
            int slash = name.lastIndexOf('/');
            if (slash > 0) {
                directory(name.substring(0, slash + 1));
            }
            if (hasRoom()) {
                put(name);
            }
        }

        private void directory(String dir) throws IOException {
            if (directories.contains(dir)) {
                return;
            }
            int parent = dir.lastIndexOf('/', dir.length() - 2);
            if (parent > 0) {
                directory(dir.substring(0, parent + 1));
            }
            if (hasRoom()) {
                directories.add(dir);
                put(dir);
            }
        }

        private void put(String name) throws IOException {
            var entry = new ZipEntry(name);
            entry.setMethod(ZipEntry.STORED);
            entry.setSize(0);
            entry.setCompressedSize(0);
            entry.setCrc(EMPTY_CRC);
            entry.setTime(FIXED_TIME);
            out.putNextEntry(entry);
            out.closeEntry();
            written++;
        }
    }
}
