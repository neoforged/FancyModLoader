/*
 * Copyright (c) NeoForged and contributors
 * SPDX-License-Identifier: LGPL-2.1-only
 */

package net.neoforged.fml.jarcontents;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CentralDirectoryIndexTest {
    @TempDir
    Path tempDir;

    private static final List<String> TRICKY_NAMES = List.of(
            "a-b/x",
            "a.b/c",
            "a/b",
            "a/b/c",
            "a/bc/d",
            "a/b.c",
            "ab/c",
            "zeta/z",
            "data/mod/tags/block/b.json",
            "data/mod/tags/blocks/c.json",
            "data/mod/tags/block/a.json",
            "assets/café/x.json",
            "assets/cafe/x.json",
            "assets/😀/x.json",
            "assets/�/x.json",
            "root");

    @Test
    void testIndexMatchesScan() throws IOException {
        var jar = writeZip(tempDir.resolve("tricky.jar"), withDirectories(TRICKY_NAMES), null, null);
        assertIndexed(jar);
        assertSameVisits(jar);
    }

    @Test
    void testIndexWithCommentAndPrependedData() throws IOException {
        var prefix = "#!/bin/sh\nexit 0\n".getBytes(StandardCharsets.UTF_8);
        var jar = writeZip(tempDir.resolve("comment.jar"), TRICKY_NAMES, "a comment", prefix);
        assertIndexed(jar);
        assertSameVisits(jar);
    }

    @Test
    void testIndexWithZip64() throws IOException {
        var names = new ArrayList<>(TRICKY_NAMES);
        for (int i = 0; i < 70_000; i++) {
            names.add("data/mod/recipe/r" + i + ".json");
        }
        var jar = writeZip(tempDir.resolve("zip64.jar"), names, null, null);
        assertIndexed(jar);
        assertSameVisits(jar);
    }

    @Test
    void testNotIndexedWithDuplicateNames() throws IOException {
        // ZipOutputStream refuses duplicates, so rename the second entry in place.
        var jar = writeZip(tempDir.resolve("duplicates.jar"), List.of("a/xx", "a/yy"), null, null);
        var bytes = Files.readAllBytes(jar);
        replaceAll(bytes, "a/yy".getBytes(StandardCharsets.UTF_8), "a/xx".getBytes(StandardCharsets.UTF_8));
        Files.write(jar, bytes);

        assertNotIndexed(jar);
        assertSameVisits(jar);
    }

    @Test
    void testNotIndexedWithUnnormalizedNames() throws IOException {
        for (var name : List.of("/abs/x", "a//x", "a\\x", "./x", "a/./x", "a/../x")) {
            var jar = writeZip(tempDir.resolve("unnormalized" + name.hashCode() + ".jar"), List.of("ok/x", name), null, null);
            assertNotIndexed(jar);
        }
    }

    @Test
    void testMultiReleaseJarVisitsBaseEntries() throws IOException {
        var manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().put(Attributes.Name.MULTI_RELEASE, "true");
        var jar = tempDir.resolve("multirelease.jar");
        try (var out = new JarOutputStream(Files.newOutputStream(jar), manifest)) {
            for (var file : List.of("folder/file", "META-INF/versions/9/folder/file")) {
                out.putNextEntry(new ZipEntry(file));
                out.write(file.getBytes(StandardCharsets.UTF_8));
                out.closeEntry();
            }
        }

        try (var contents = new JarFileContents(jar); var zip = new ZipFile(jar.toFile())) {
            for (var folder : List.of("folder", "META-INF/versions/9")) {
                var expected = expectedContents(zip, folder);
                assertThat(expected).hasSize(1);
                assertThat(visitContents(contents, folder)).as("visiting '%s'", folder).isEqualTo(expected);
            }
        }
    }

    /**
     * Collects each visited path with the content of its retained resource.
     */
    private static List<String> visitContents(JarFileContents contents, String folder) throws IOException {
        var retained = new LinkedHashMap<String, JarResource>();
        contents.visitContent(folder, (path, resource) -> retained.put(path, resource.retain()));
        var result = new ArrayList<String>();
        for (var entry : retained.entrySet()) {
            result.add(entry.getKey() + "=" + new String(entry.getValue().readAllBytes(), StandardCharsets.UTF_8));
        }
        return result;
    }

    /**
     * Like {@link #visitContents}, but read directly with {@link ZipFile}, which never resolves versioned entries.
     */
    private static List<String> expectedContents(ZipFile zip, String folder) throws IOException {
        var result = new ArrayList<String>();
        for (var entry : expectedEntries(zip, folder)) {
            try (var in = zip.getInputStream(entry)) {
                result.add(entry.getName() + "=" + new String(in.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        return result;
    }

    @Test
    void testCloseTwiceAfterIndexing() throws IOException {
        var jar = writeZip(tempDir.resolve("close.jar"), TRICKY_NAMES, null, null);
        var contents = new JarFileContents(jar);
        assertThat(visit(contents, "a")).isNotEmpty();
        contents.close();
        contents.close();
    }

    /**
     * Adds an entry for every parent folder before the files in it, as jar tools do.
     */
    private static List<String> withDirectories(List<String> files) {
        var names = new LinkedHashSet<String>();
        for (var name : files) {
            for (int i = name.indexOf('/'); i > 0; i = name.indexOf('/', i + 1)) {
                names.add(name.substring(0, i + 1));
            }
            names.add(name);
        }
        return new ArrayList<>(names);
    }

    private static void assertIndexed(Path jar) throws IOException {
        try (var index = CentralDirectoryIndex.build(jar)) {
            assertThat(index).isNotNull();
        }
    }

    private static void assertNotIndexed(Path jar) throws IOException {
        assertThat(CentralDirectoryIndex.build(jar)).isNull();
    }

    /**
     * Compares the paths visited, in order, with the files under each folder as listed by {@link ZipFile},
     * for every folder in the jar and some that are not.
     */
    private static void assertSameVisits(Path jar) throws IOException {
        try (var contents = new JarFileContents(jar); var zip = new ZipFile(jar.toFile())) {
            Set<String> folders = new LinkedHashSet<>(List.of("", "a", "a/b", "a-b", "missing", "data/mod/tags/bloc", "zeta/z", "root", "\uFFFF"));
            for (var entry : Collections.list(zip.entries())) {
                var name = entry.getName();
                for (int i = name.indexOf('/'); i > 0; i = name.indexOf('/', i + 1)) {
                    folders.add(name.substring(0, i));
                }
            }
            for (var folder : folders) {
                var expected = expectedEntries(zip, folder).stream().map(ZipEntry::getName).toList();
                assertThat(visit(contents, folder)).as("visiting '%s'", folder).isEqualTo(expected);
            }
        }
    }

    /**
     * The files under the folder in archive order.
     */
    private static List<ZipEntry> expectedEntries(ZipFile zip, String folder) {
        var prefix = folder.isEmpty() ? "" : folder + "/";
        return Collections.list(zip.entries()).stream()
                .filter(e -> !e.isDirectory() && e.getName().startsWith(prefix))
                .map(e -> (ZipEntry) e)
                .toList();
    }

    private static List<String> visit(JarFileContents contents, String folder) {
        var result = new ArrayList<String>();
        contents.visitContent(folder, (path, resource) -> result.add(path));
        return result;
    }

    /**
     * Writes each file with its own name as content.
     */
    private static Path writeZip(Path path, List<String> names, String comment, byte[] prefix) throws IOException {
        var buffer = new ByteArrayOutputStream();
        try (var out = new ZipOutputStream(buffer)) {
            if (comment != null) {
                out.setComment(comment);
            }
            for (var name : names) {
                out.putNextEntry(new ZipEntry(name));
                if (!name.endsWith("/")) {
                    out.write(name.getBytes(StandardCharsets.UTF_8));
                }
                out.closeEntry();
            }
        }
        try (var out = Files.newOutputStream(path)) {
            if (prefix != null) {
                out.write(prefix);
            }
            buffer.writeTo(out);
        }
        return path;
    }

    private static void replaceAll(byte[] haystack, byte[] needle, byte[] replacement) {
        outer:
        for (int i = 0; i + needle.length <= haystack.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) {
                    continue outer;
                }
            }
            System.arraycopy(replacement, 0, haystack, i, replacement.length);
        }
    }
}
