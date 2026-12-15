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

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.hop.maven.resolve.Coordinates;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RunPluginArchiveTest {
    private final RunPluginArchive archives = new RunPluginArchive();
    private static final Coordinates COORDINATES = Coordinates.of("com.acme:demo:zip:1.0");
    private static final String PLUGIN = "plugins/transforms/demo/";
    private static final String JAR = PLUGIN + "demo.jar";
    private static final String MANIFEST = PLUGIN + "plugin-manifest.json";
    private static final String SAMPLE = "config/projects/samples/example.hpl";
    private static final String SHARED = "lib/core/shared.jar";
    private static final String JDBC = "lib/jdbc/driver.jar";

    @TempDir
    Path work;

    @Test
    void stagesOnlyRuntimeFilesFromUpstreamAssembly() throws IOException {
        var source = zip(Map.of(
                JAR,
                "plugin",
                PLUGIN + "lib/private.jar",
                "private",
                PLUGIN + "version.xml",
                "version",
                SHARED,
                "shared",
                JDBC,
                "driver",
                SAMPLE,
                "sample",
                "README.txt",
                "readme",
                "lib/core/README.txt",
                "not a library",
                "lib/unrelated.jar",
                "not a dependency"));
        var root = work.resolve("run");

        archives.install(source, root, COORDINATES);

        assertEquals("plugin", Files.readString(root.resolve("lib/" + JAR)));
        assertEquals("private", Files.readString(root.resolve("lib/" + PLUGIN + "lib/private.jar")));
        assertEquals("version", Files.readString(root.resolve("lib/" + PLUGIN + "version.xml")));
        assertEquals("shared", Files.readString(root.resolve(SHARED)));
        assertEquals("driver", Files.readString(root.resolve(JDBC)));
        assertFalse(Files.exists(root.resolve("plugins")));
        assertFalse(Files.exists(root.resolve("config")));
        assertFalse(Files.exists(root.resolve("README.txt")));
        assertFalse(Files.exists(root.resolve("lib/core/README.txt")));
        assertFalse(Files.exists(root.resolve("lib/unrelated.jar")));
    }

    @Test
    void stagesManifestArchiveAfterValidatingOriginalPaths() throws Exception {
        var source = zip(Map.of(JAR, "plugin", SAMPLE, "sample", MANIFEST, manifest("sample")));
        var root = work.resolve("run");

        archives.install(source, root, COORDINATES);

        assertEquals("plugin", Files.readString(root.resolve("lib/" + JAR)));
        assertFalse(Files.exists(root.resolve(SAMPLE)));
    }

    @Test
    void rejectsManifestIdentityMismatchRatherThanFallingBackToAssembly() throws Exception {
        var source = zip(Map.of(JAR, "plugin", SAMPLE, "sample", MANIFEST, manifest("sample")));
        var root = work.resolve("run");

        var error = assertThrows(
                IOException.class, () -> archives.install(source, root, Coordinates.of("com.acme:other:zip:1.0")));

        assertTrue(error.getMessage().contains("identity mismatch"));
        assertFalse(Files.exists(root));
    }

    @Test
    void verifiesChecksumsEvenForDroppedFiles() throws Exception {
        var source = zip(Map.of(JAR, "plugin", SAMPLE, "sample", MANIFEST, manifest("forged")));
        var root = work.resolve("run");

        var error = assertThrows(IOException.class, () -> archives.install(source, root, COORDINATES));

        assertTrue(error.getMessage().contains("Size or SHA-256 mismatch for " + Path.of(SAMPLE)));
        assertFalse(Files.exists(root));
    }

    @Test
    void rejectsUnsafePathEvenInDroppedEntries() throws IOException {
        var source = zip(Map.of(JAR, "plugin", "config/../../escaped", "unsafe"));
        var root = work.resolve("run");

        assertThrows(IOException.class, () -> archives.install(source, root, COORDINATES));
        assertFalse(Files.exists(root));
    }

    @Test
    void rejectsDuplicateNormalizedPaths() throws IOException {
        var source = zip(Map.of(JAR, "plugin", "./" + JAR, "duplicate"));
        var root = work.resolve("run");

        assertThrows(IOException.class, () -> archives.install(source, root, COORDINATES));
        assertFalse(Files.exists(root));
    }

    @Test
    void acceptsIdenticalFilesButRejectsConflictingInstallWithoutCopyingOtherFiles() throws IOException {
        var root = work.resolve("run");
        archives.install(zip(Map.of(SHARED, "shared")), root, COORDINATES);
        archives.install(zip(Map.of(SHARED, "shared", JAR, "plugin")), root, COORDINATES);

        var source = zip(Map.of(SHARED, "different", JDBC, "driver"));
        assertThrows(IOException.class, () -> archives.install(source, root, COORDINATES));
        assertEquals("shared", Files.readString(root.resolve(SHARED)));
        assertEquals("plugin", Files.readString(root.resolve("lib/" + JAR)));
        assertFalse(Files.exists(root.resolve(JDBC)));
    }

    private Path zip(Map<String, String> entries) throws IOException {
        var source = Files.createTempFile(work, "plugin-", ".zip");
        try (var zip = new ZipOutputStream(Files.newOutputStream(source))) {
            for (var entry : entries.entrySet()) {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                zip.write(entry.getValue().getBytes(UTF_8));
                zip.closeEntry();
            }
        }
        return source;
    }

    private String manifest(String expectedSample) throws Exception {
        var digest = MessageDigest.getInstance("SHA-256");
        return """
                {"schema":"hop-plugin-manifest/1", "kind":"PLUGIN",
                 "groupId":"com.acme", "artifactId":"demo", "version":"1.0",
                 "folder":"plugins/transforms/demo", "manifestPath":"%s", "files":[
                   {"path":"%s", "size":6, "sha256":"%s"},
                   {"path":"%s", "size":6, "sha256":"%s"}
                 ]}
                """.formatted(
                        MANIFEST,
                        JAR,
                        HexFormat.of().formatHex(digest.digest("plugin".getBytes(UTF_8))),
                        SAMPLE,
                        HexFormat.of().formatHex(digest.digest(expectedSample.getBytes(UTF_8))));
    }
}
