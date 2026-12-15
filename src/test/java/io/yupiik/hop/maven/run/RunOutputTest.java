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

import static java.nio.file.StandardOpenOption.APPEND;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RunOutputTest {
    private final RunOutput publisher = new RunOutput();
    private static final String MANIFEST = ".hop-build-run.files";

    @TempDir
    Path tmp;

    private Path staging;
    private Path output;

    @BeforeEach
    void setUp() throws IOException {
        final var root = tmp.toRealPath();
        staging = Files.createDirectory(root.resolve("stage"));
        output = root.resolve("target");
    }

    @Test
    void replacesOwnedFilesAndRemovesOnlyStaleOwnedFiles() throws IOException {
        write(output, "classes/Example.class", "compiled");
        write(output, "lib/user.jar", "user");
        write(staging, "bin/run.sh", "old launcher");
        write(staging, "lib/nested/old.jar", "old jar");
        write(staging, "lib/removed.jar", "already removed");
        write(staging, "ignored.txt", "not part of the output");

        publisher.publish(staging, output.resolve("unused/.."));

        assertEquals("old jar", Files.readString(output.resolve("lib/nested/old.jar")));
        assertFalse(Files.exists(output.resolve("ignored.txt")));
        assertFalse(Files.exists(output.resolve("unused")));
        assertEquals("old launcher", Files.readString(staging.resolve("bin/run.sh")));
        Files.delete(output.resolve("lib/removed.jar"));

        final var next = Files.createDirectory(staging.resolveSibling("next"));
        write(next, "bin/run.sh", "new launcher");
        write(next, "conf/hop config.json", "new config");
        publisher.publish(next, output);

        assertEquals("new launcher", Files.readString(output.resolve("bin/run.sh")));
        assertEquals("new config", Files.readString(output.resolve("conf/hop config.json")));
        assertEquals("compiled", Files.readString(output.resolve("classes/Example.class")));
        assertEquals("user", Files.readString(output.resolve("lib/user.jar")));
        assertFalse(Files.exists(output.resolve("lib/nested/old.jar")));
        assertTrue(Files.isDirectory(output.resolve("lib/nested")));
        final var manifest = Files.readString(output.resolve(MANIFEST));
        assertTrue(manifest.contains("bin/run.sh"));
        assertTrue(manifest.contains("conf/hop config.json"));
        assertFalse(manifest.contains("old.jar"));
    }

    @Test
    void preservesExecutablePermissions() throws IOException {
        final var script = write(staging, "bin/run.sh", "#!/bin/sh\n");
        assumeTrue(Files.getFileStore(script).supportsFileAttributeView("posix"));
        final var permissions = PosixFilePermissions.fromString("rwxr-x---");
        Files.setPosixFilePermissions(script, permissions);

        publisher.publish(staging, output);

        assertEquals(permissions, Files.getPosixFilePermissions(output.resolve("bin/run.sh")));
    }

    @Test
    void preflightsForeignConflictsBeforeChangingExistingOutput() throws IOException {
        write(staging, "bin/run.sh", "old launcher");
        write(staging, "conf/old.json", "stale");
        publisher.publish(staging, output);
        final var manifest = Files.readString(output.resolve(MANIFEST));
        write(output, "lib/user.jar", "same content");

        final var next = Files.createDirectory(staging.resolveSibling("next"));
        write(next, "bin/run.sh", "new launcher");
        write(next, "lib/user.jar", "same content");
        assertThrows(IOException.class, () -> publisher.publish(next, output));

        assertEquals("old launcher", Files.readString(output.resolve("bin/run.sh")));
        assertEquals("stale", Files.readString(output.resolve("conf/old.json")));
        assertEquals(manifest, Files.readString(output.resolve(MANIFEST)));
    }

    @Test
    void refusesToRemoveOrOverwriteModifiedGeneratedFiles() throws IOException {
        write(staging, "conf/config.json", "generated");
        publisher.publish(staging, output);
        write(output, "conf/config.json", "user changes");
        final var manifest = Files.readString(output.resolve(MANIFEST));

        assertThrows(IOException.class, () -> publisher.publish(staging, output));
        Files.delete(staging.resolve("conf/config.json"));
        assertThrows(IOException.class, () -> publisher.publish(staging, output));

        assertEquals("user changes", Files.readString(output.resolve("conf/config.json")));
        assertEquals(manifest, Files.readString(output.resolve(MANIFEST)));
    }

    @Test
    void rejectsDirectoriesAtFileDestinationsAndFilesAtParentPaths() throws IOException {
        write(staging, "bin/run.sh", "launcher");
        write(staging, "lib/nested/file.jar", "jar");
        final var child = write(output, "lib/nested/file.jar/user.txt", "user");
        assertThrows(IOException.class, () -> publisher.publish(staging, output));
        assertEquals("user", Files.readString(child));
        assertFalse(Files.exists(output.resolve("bin")));

        Files.delete(staging.resolve("lib/nested/file.jar"));
        write(staging, "conf/nested/file.json", "config");
        final var parent = write(output, "conf/nested", "user");
        assertThrows(IOException.class, () -> publisher.publish(staging, output));
        assertEquals("user", Files.readString(parent));
        assertFalse(Files.exists(output.resolve("bin")));
    }

    @Test
    void rejectsOutputSymlinksBeforePublishing() throws IOException {
        write(staging, "bin/run.sh", "launcher");
        write(staging, "lib/application.jar", "jar");
        final var external = Files.createDirectory(staging.resolveSibling("external"));
        Files.createDirectory(output);
        symlink(output.resolve("lib"), external);
        assertThrows(IOException.class, () -> publisher.publish(staging, output));
        assertFalse(Files.exists(output.resolve("bin")));
        assertFalse(Files.exists(external.resolve("application.jar")));

        Files.delete(output.resolve("lib"));
        Files.createDirectory(output.resolve("lib"));
        symlink(output.resolve("lib/application.jar"), external.resolve("missing.jar"));
        assertThrows(IOException.class, () -> publisher.publish(staging, output));
        assertTrue(Files.isSymbolicLink(output.resolve("lib/application.jar")));
        assertFalse(Files.exists(output.resolve("bin")));
    }

    @Test
    void rejectsStagingAndManifestSymlinks() throws IOException {
        final var external = write(staging.getParent(), "external.txt", "outside");
        Files.createDirectory(staging.resolve("bin"));
        symlink(staging.resolve("bin/run.sh"), external);
        assertThrows(IOException.class, () -> publisher.publish(staging, output));
        assertFalse(Files.exists(output));

        Files.delete(staging.resolve("bin/run.sh"));
        write(staging, "bin/run.sh", "launcher");
        Files.createDirectory(output);
        symlink(output.resolve(MANIFEST), external);
        assertThrows(IOException.class, () -> publisher.publish(staging, output));
        assertFalse(Files.exists(output.resolve("bin")));
        assertEquals("outside", Files.readString(external));
    }

    @Test
    void rejectsManifestEntriesThatEscapeOwnedRoots() throws IOException {
        write(staging, "bin/run.sh", "launcher");
        publisher.publish(staging, output);
        final var foreign = write(output, "user.txt", "launcher");
        final var manifest = output.resolve(MANIFEST);
        final var entry = Files.readAllLines(manifest).get(1);
        Files.writeString(manifest, entry.replace("bin/run.sh", "bin/../user.txt") + "\n", APPEND);
        Files.delete(staging.resolve("bin/run.sh"));

        assertThrows(IOException.class, () -> publisher.publish(staging, output));
        assertEquals("launcher", Files.readString(foreign));
        assertEquals("launcher", Files.readString(output.resolve("bin/run.sh")));
    }

    private static Path write(final Path directory, final String name, final String content) throws IOException {
        final var path = directory.resolve(name);
        Files.createDirectories(path.getParent());
        return Files.writeString(path, content);
    }

    private static void symlink(final Path link, final Path target) throws IOException {
        try {
            Files.createSymbolicLink(link, target);
        } catch (final UnsupportedOperationException | IOException e) {
            assumeTrue(false, () -> "Symbolic links unavailable: " + e);
        }
    }
}
