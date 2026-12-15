/*
 * Copyright (c) 2026 - present - Yupiik SAS - https://www.yupiik.com
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *  https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package io.yupiik.hop.maven.run;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;
import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.TRUNCATE_EXISTING;
import static java.nio.file.StandardOpenOption.WRITE;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;

/** Writes the launcher and stand-alone configuration of a staged headless Hop runtime. */
public final class RunLauncher {
    private static final String MAIN_CLASS = "org.apache.hop.run.HopRun";
    private static final String SCRIPT = "launch.sh";
    private static final List<String> DEFAULT_CONFIG = List.of(
            "log4j2.xml",
            "hop-config.json",
            "metadata/pipeline-run-configuration/local.json",
            "metadata/workflow-run-configuration/local.json");

    /** Writes {@code bin/launch.sh} and its manifests, preserving the classpath order. */
    public void write(final Path stage, final List<Path> classpath) throws IOException {
        final var entries = new ArrayList<String>(classpath.size());
        for (final var entry : classpath) {
            final var path = entry.normalize();
            final var line = path.toString().replace(path.getFileSystem().getSeparator(), "/");
            if (path.isAbsolute()
                    || path.startsWith("..")
                    || line.isEmpty()
                    || line.indexOf(':') >= 0
                    || line.indexOf('\n') >= 0
                    || line.indexOf('\r') >= 0) {
                throw new IOException("Invalid stage-relative classpath entry: " + entry);
            }
            entries.add(line);
        }

        ensureDirectory(stage);
        final var bin = stage.resolve("bin");
        ensureDirectory(bin);
        Files.writeString(
                bin.resolve("classpath"),
                entries.isEmpty() ? "" : String.join("\n", entries) + "\n",
                NOFOLLOW_LINKS,
                CREATE,
                TRUNCATE_EXISTING,
                WRITE);
        Files.writeString(
                bin.resolve("main-class"), MAIN_CLASS + "\n", NOFOLLOW_LINKS, CREATE, TRUNCATE_EXISTING, WRITE);
        final var script = bin.resolve(SCRIPT);
        copyResource(SCRIPT, script);
        if (!script.toFile().setExecutable(true, false)
                && Files.getFileStore(script).supportsFileAttributeView("posix")) {
            throw new IOException("Could not make launcher executable: " + script);
        }
    }

    /** Seeds {@code stage/conf} and merges the contents of the optional config directory over it. */
    public void configuration(final Path stage, final Path overlay) throws IOException {
        ensureDirectory(stage);
        final var config = stage.resolve("conf");
        if (overlay != null) {
            if (!Files.isDirectory(overlay, NOFOLLOW_LINKS)) {
                throw new IOException("Configuration overlay is not a real directory: " + overlay);
            }
            // Resolve any aliases in the paths before comparing the two trees.
            final var source = overlay.toRealPath();
            final var destination = stage.toRealPath().resolve("conf");
            if (destination.startsWith(source) || source.startsWith(destination)) {
                throw new IOException("Configuration overlay overlaps the staged config: " + overlay);
            }
        }

        ensureDirectory(config);
        for (final var file : DEFAULT_CONFIG) {
            final var target = config.resolve(file);
            var directory = config;
            for (final var segment : config.relativize(target.getParent())) {
                directory = directory.resolve(segment);
                ensureDirectory(directory);
            }
            copyResource("config/" + file, target);
        }
        if (overlay != null) {
            applyOverlay(overlay, config);
        }
    }

    private static void applyOverlay(final Path overlay, final Path config) throws IOException {
        Files.walkFileTree(overlay, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(final Path dir, final BasicFileAttributes attrs)
                    throws IOException {
                ensureDirectory(config.resolve(overlay.relativize(dir).toString()));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(final Path file, final BasicFileAttributes attrs) throws IOException {
                if (!attrs.isRegularFile()) {
                    throw new IOException("Configuration overlay entry is not a regular file: " + file);
                }
                final var target = config.resolve(overlay.relativize(file).toString());
                checkFileTarget(target);
                try (final var in = Files.newInputStream(file, NOFOLLOW_LINKS)) {
                    Files.copy(in, target, REPLACE_EXISTING);
                }
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static void ensureDirectory(final Path path) throws IOException {
        Files.createDirectories(path);
        if (!Files.isDirectory(path, NOFOLLOW_LINKS)) {
            throw new IOException("Not a real directory: " + path);
        }
    }

    private static void checkFileTarget(final Path path) throws IOException {
        if (Files.exists(path, NOFOLLOW_LINKS) && !Files.isRegularFile(path, NOFOLLOW_LINKS)) {
            throw new IOException("Not a regular file: " + path);
        }
    }

    private static void copyResource(final String resource, final Path target) throws IOException {
        checkFileTarget(target);
        try (final var in = RunLauncher.class.getResourceAsStream(resource)) {
            if (in == null) {
                throw new IOException("Missing launcher resource: " + resource);
            }
            Files.copy(in, target, REPLACE_EXISTING);
        }
    }
}
