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
package io.yupiik.hop.maven.distribution;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.hop.maven.resolve.ArtifactResolver;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.apache.maven.repository.internal.MavenRepositorySystemUtils;
import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.connector.basic.BasicRepositoryConnectorFactory;
import org.eclipse.aether.repository.LocalRepository;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.aether.spi.connector.RepositoryConnectorFactory;
import org.eclipse.aether.spi.connector.transport.TransporterFactory;
import org.eclipse.aether.transport.file.FileTransporterFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DistributionBuilderTest {

    private static final String GROUP = "org.apache.hop";
    private static final String VERSION = "1.0.0";

    @TempDir
    Path tmp;

    private Path repoDir;
    private ArtifactResolver resolver;
    private Path hopRoot;

    @BeforeEach
    void setUp() throws Exception {
        repoDir = tmp.resolve("repo");
        buildPluginJar("hop-transform-fake");
        buildPluginJar("hop-driver-fake");
        buildPluginJar("hop-lib-fake");

        final var system = newSystem();
        final var session = MavenRepositorySystemUtils.newSession();
        session.setLocalRepositoryManager(
                system.newLocalRepositoryManager(session, new LocalRepository(repoDir.toFile())));
        final var remote =
                new RemoteRepository.Builder("local", "default", repoDir.toUri().toString()).build();
        resolver = new ArtifactResolver(system, session, List.of(remote));

        hopRoot = tmp.resolve("hop");
        Files.createDirectories(hopRoot.resolve("lib").resolve("core"));
        Files.writeString(hopRoot.resolve("lib/core/existing.jar"), "old");
        Files.writeString(
                hopRoot.resolve("hop-run.sh"),
                "#! /usr/bin/env bash\n\"${_HOP_JAVA}\" ${HOP_OPTIONS} org.apache.hop.run $@");
    }

    @Test
    void copiesJarWithNonstandardNameAndSupportsOutputOverride() throws Exception {
        buildPluginJar("acme");
        plugins(GROUP + ":acme:" + VERSION);
        assertTrue(Files.isRegularFile(hopRoot.resolve("plugins/misc/acme/acme-" + VERSION + ".jar")));
        plugins(GROUP + ":acme:" + VERSION + "?output=plugins/tech/acme.jar");
        assertTrue(Files.isRegularFile(hopRoot.resolve("plugins/tech/acme.jar")));
        assertThrows(IOException.class, () -> plugins(GROUP + ":acme:" + VERSION + "?output=../outside.jar"));
    }

    @Test
    void copiesOpaqueZipUnlessInlineExtractionIsRequested() throws Exception {
        final var artifact = "hop-tech-assets";
        pluginZip(artifact, Map.of("./config/sample.txt", "sample"));
        final var gav = zipCoordinate(artifact);
        plugins(gav, gav + "?output=lib/assets.zip");
        assertTrue(Files.isRegularFile(
                hopRoot.resolve("plugins/tech/" + artifact + "/" + artifact + "-" + VERSION + ".zip")));
        assertTrue(Files.isRegularFile(hopRoot.resolve("lib/assets.zip")));
        assertFalse(Files.exists(hopRoot.resolve("config/sample.txt")));
        plugins(gav + "?extract=inline", GROUP + ":hop-lib-fake:" + VERSION + "?extract=inline");
        assertEquals("sample", Files.readString(hopRoot.resolve("config/sample.txt")));
        assertEquals("content-hop-lib-fake", Files.readString(hopRoot.resolve("content.txt")));
    }

    @Test
    void validatesManifestBeforeInstallingOrReusingFiles() throws Exception {
        final var folder = "plugins/tech/opentelemetry/light";
        final var artifact = "hop-tech-opentelemetry-light";
        final var shared = "lib/core/existing.jar";
        final var jar = folder + "/light.jar";
        final var manifest = folder + "/plugin-manifest.json";
        final var spec =
                "// Plugin archive manifest\n" + manifest(artifact, folder, Map.of(jar, "light", shared, "old"));
        pluginZip(artifact, Map.of(jar, "light", shared, "old", manifest, spec));
        assertThrows(IOException.class, () -> plugins(zipCoordinate(artifact) + "?output=arbitrary.zip"));
        plugins(zipCoordinate(artifact));
        assertEquals("light", Files.readString(hopRoot.resolve(jar)));
        assertEquals(spec, Files.readString(hopRoot.resolve(manifest)));
        assertEquals("old", Files.readString(hopRoot.resolve(shared)));
    }

    @Test
    void rejectsTamperedManifestPayloadAndConflictingDestinations() throws Exception {
        final var folder = "plugins/tech/acme";
        final var jar = folder + "/acme.jar";
        final var manifest = folder + "/plugin-manifest.json";
        pluginZip("tampered", Map.of(jar, "wrong", manifest, manifest("tampered", folder, Map.of(jar, "right"))));
        assertTrue(assertThrows(IOException.class, () -> plugins(zipCoordinate("tampered")))
                .getMessage()
                .contains("SHA-256"));
        assertFalse(Files.exists(hopRoot.resolve(folder)));
        pluginZip("collision", Map.of(jar, "acme", "lib/core/existing.jar", "different"));
        assertThrows(IOException.class, () -> plugins(zipCoordinate("collision") + "?extract=inline"));
        assertFalse(Files.exists(hopRoot.resolve(folder)));
        assertEquals("old", Files.readString(hopRoot.resolve("lib/core/existing.jar")));
    }

    @Test
    void rejectsUnsafeInlineArchivePaths() throws Exception {
        pluginZip("unsafe", Map.of("../outside.txt", "outside", "valid.txt", "inside"));
        assertThrows(IOException.class, () -> plugins(zipCoordinate("unsafe") + "?extract=inline"));
        assertFalse(Files.exists(tmp.resolve("outside.txt")));
        assertFalse(Files.exists(hopRoot.resolve("valid.txt")));
    }

    @Test
    void checksCatalogConflictsBeforeResolvingArtifacts() throws Exception {
        final var marketplace = hopRoot.resolve("plugins/misc/marketplace");
        Files.createDirectories(marketplace);
        zip(
                marketplace.resolve("hop-misc-marketplace-1.jar"),
                Map.of("org/apache/hop/marketplace/optional-plugins.yaml", """
                groupId: org.apache.hop
                plugins:
                  - artifactId: hop-tech-opentelemetry-light
                    exclusiveGroup: org.apache.hop:opentelemetry
                    installPath: plugins/tech/opentelemetry/light
                  - artifactId: hop-tech-opentelemetry-full
                    exclusiveGroup: org.apache.hop:opentelemetry
                    installPath: plugins/tech/opentelemetry/full
                """));
        final var light = zipCoordinate("hop-tech-opentelemetry-light");
        final var full = zipCoordinate("hop-tech-opentelemetry-full");
        assertTrue(assertThrows(IOException.class, () -> plugins(light, full))
                .getMessage()
                .contains("selected plugin"));
        Files.createDirectories(hopRoot.resolve("plugins/tech/opentelemetry/full"));
        assertTrue(assertThrows(IOException.class, () -> plugins(light))
                .getMessage()
                .contains("installed plugin"));
    }

    private void plugins(final String... coordinates) throws IOException {
        new DistributionBuilder(resolver, hopRoot, ignored -> {})
                .enrich(new DistributionBuilder.EnrichmentSpec(
                        List.of(), List.of(), List.of(), List.of(), List.of(coordinates), List.of(), null, null));
    }

    private String zipCoordinate(final String artifact) {
        return GROUP + ":" + artifact + ":zip:" + VERSION;
    }

    private void pluginZip(final String artifact, final Map<String, String> entries) throws IOException {
        buildPluginJar(artifact);
        zip(
                repoDir.resolve(GROUP.replace('.', '/'))
                        .resolve(artifact)
                        .resolve(VERSION)
                        .resolve(artifact + "-" + VERSION + ".zip"),
                entries);
    }

    private void zip(final Path path, final Map<String, String> entries) throws IOException {
        try (final var out = new ZipOutputStream(Files.newOutputStream(path))) {
            for (final var entry : entries.entrySet()) {
                out.putNextEntry(new ZipEntry(entry.getKey()));
                out.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
                out.closeEntry();
            }
        }
    }

    private String manifest(final String artifact, final String folder, final Map<String, String> files)
            throws Exception {
        final var entries = new java.util.ArrayList<String>();
        for (final var file : files.entrySet()) {
            final var bytes = file.getValue().getBytes(StandardCharsets.UTF_8);
            final var sha = HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            entries.add("{\"path\":\"%s\",\"size\":%d,\"sha256\":\"%s\"}".formatted(file.getKey(), bytes.length, sha));
        }
        return """
                {"schema":"hop-plugin-manifest/1","kind":"PLUGIN","groupId":"%s","artifactId":"%s",
                "version":"%s","folder":"%s","files":[%s]}
                """.formatted(GROUP, artifact, VERSION, folder, String.join(",", entries));
    }

    @Test
    void deploysTransformsIntoPlugins() throws Exception {
        new DistributionBuilder(resolver, hopRoot, ignored -> {})
                .enrich(new DistributionBuilder.EnrichmentSpec(
                        List.of(),
                        List.of(),
                        List.of(),
                        List.of("org.apache.hop:hop-transform-fake:" + VERSION),
                        List.of(),
                        List.of(),
                        null,
                        null));

        assertTrue(
                Files.isRegularFile(hopRoot.resolve(
                        "plugins/transforms/hop-transform-fake/hop-transform-fake-" + VERSION + ".jar")),
                "transform must be installed in plugins/transforms");
    }

    @Test
    void deploysDriversAndLibs() throws Exception {
        new DistributionBuilder(resolver, hopRoot, ignored -> {})
                .enrich(new DistributionBuilder.EnrichmentSpec(
                        List.of("org.apache.hop:hop-driver-fake:" + VERSION),
                        List.of("org.apache.hop:hop-lib-fake:" + VERSION),
                        List.of(),
                        List.of(),
                        List.of(),
                        List.of(),
                        null,
                        null));

        assertTrue(
                Files.isRegularFile(hopRoot.resolve("lib/jdbc/hop-driver-fake-" + VERSION + ".jar")),
                "driver -> lib/jdbc");
        assertTrue(Files.isRegularFile(hopRoot.resolve("lib/hop-lib-fake-" + VERSION + ".jar")), "lib -> lib");
    }

    @Test
    void appliesOverrides() throws Exception {
        new DistributionBuilder(resolver, hopRoot, ignored -> {})
                .enrich(new DistributionBuilder.EnrichmentSpec(
                        List.of(),
                        List.of(),
                        List.of(),
                        List.of(),
                        List.of(),
                        List.of(new DistributionBuilder.OverrideEntry(
                                "lib/core/existing.jar",
                                io.yupiik.hop.maven.resolve.Coordinates.of("org.apache.hop:hop-lib-fake:" + VERSION),
                                Map.of())),
                        null,
                        null));

        // the override copies the resolved (zip) jar bytes over the target in place
        final var bytes = java.nio.file.Files.readAllBytes(hopRoot.resolve("lib/core/existing.jar"));
        assertTrue(bytes.length > 0, "override must replace the target file");
        assertTrue(bytes[0] == 'P' && bytes[1] == 'K', "replaced file must be the zipped dependency jar");
    }

    @Test
    void mergesBaseDirectoryOnTop() throws Exception {
        final var base = tmp.resolve("src/main/hop/distribution");
        Files.createDirectories(base.resolve("config"));
        Files.writeString(base.resolve("config/project-config.json"), "{\"name\":\"mine\"}");
        Files.writeString(base.resolve("hop-run.sh"), "#! /usr/bin/env bash\necho custom");

        new DistributionBuilder(resolver, hopRoot, ignored -> {})
                .enrich(new DistributionBuilder.EnrichmentSpec(
                        List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), base, null));

        assertTrue(Files.isRegularFile(hopRoot.resolve("config/project-config.json")), "config merged");
        assertTrue(
                Files.readString(hopRoot.resolve("hop-run.sh"), StandardCharsets.UTF_8)
                        .contains("echo custom"),
                "file content must win over the distribution");
        assertTrue(hopRoot.resolve("hop-run.sh").toFile().canExecute(), ".sh must be executable after merge");
    }

    @Test
    void injectsJavaagentIntoScript() throws Exception {
        new DistributionBuilder(resolver, hopRoot, ignored -> {})
                .enrich(new DistributionBuilder.EnrichmentSpec(
                        List.of(),
                        List.of(),
                        List.of("org.apache.hop:hop-lib-fake:" + VERSION),
                        List.of(),
                        List.of(),
                        List.of(),
                        null,
                        null));

        final var script = Files.readString(hopRoot.resolve("hop-run.sh"), StandardCharsets.UTF_8);
        assertTrue(
                script.contains("-javaagent:lib/hop-lib-fake-" + VERSION + ".jar"),
                "javaagent must be injected: " + script);
        assertTrue(Files.isRegularFile(hopRoot.resolve("lib/hop-lib-fake-" + VERSION + ".jar")));
    }

    @Test
    void deletionsRunAfterBaseDirectoryMerge() throws Exception {
        final var base = tmp.resolve("src/main/hop/distribution");
        Files.createDirectories(base.resolve("config"));
        Files.writeString(base.resolve("config/project-config.json"), "{\"name\":\"mine\"}");

        new DistributionBuilder(resolver, hopRoot, ignored -> {})
                .enrich(new DistributionBuilder.EnrichmentSpec(
                        List.of(),
                        List.of(),
                        List.of(),
                        List.of(),
                        List.of(),
                        List.of(),
                        base,
                        new DistributionBuilder.Customizations(List.of("config/*"), List.of())));

        assertTrue(
                Files.notExists(hopRoot.resolve("config/project-config.json")),
                "customization deletion must win over baseDirectory merge");
    }

    @Test
    void additionReplacesDeletedPath() throws Exception {
        new DistributionBuilder(resolver, hopRoot, ignored -> {})
                .enrich(new DistributionBuilder.EnrichmentSpec(
                        List.of(),
                        List.of(),
                        List.of(),
                        List.of(),
                        List.of(),
                        List.of(),
                        null,
                        new DistributionBuilder.Customizations(
                                List.of("lib/core/existing.jar"),
                                List.of(new DistributionBuilder.Addition(
                                        "org.apache.hop:hop-lib-fake:" + VERSION, "lib/core/existing.jar")))));

        final var bytes = Files.readAllBytes(hopRoot.resolve("lib/core/existing.jar"));
        assertTrue(bytes.length > 0, "addition must replace the deleted file");
        assertTrue(bytes[0] == 'P' && bytes[1] == 'K', "replaced file must be the zipped dependency jar");
    }

    @Test
    void deletionSupportsGlobsAndIgnoresNoMatch() throws Exception {
        new DistributionBuilder(resolver, hopRoot, ignored -> {})
                .enrich(new DistributionBuilder.EnrichmentSpec(
                        List.of(),
                        List.of(),
                        List.of(),
                        List.of(),
                        List.of(),
                        List.of(),
                        null,
                        new DistributionBuilder.Customizations(
                                List.of("lib/core/*.jar", "does-not-exist/**"), List.of())));

        assertTrue(Files.notExists(hopRoot.resolve("lib/core/existing.jar")), "glob must delete the matching jar");
        assertTrue(Files.isRegularFile(hopRoot.resolve("hop-run.sh")), "unmatched paths must be left untouched");
    }

    @Test
    void additionTargetHandlesExistingDirAndTrailingSlash() throws Exception {
        Files.createDirectories(hopRoot.resolve("lib/jdbc"));

        new DistributionBuilder(resolver, hopRoot, ignored -> {})
                .enrich(new DistributionBuilder.EnrichmentSpec(
                        List.of(),
                        List.of(),
                        List.of(),
                        List.of(),
                        List.of(),
                        List.of(),
                        null,
                        new DistributionBuilder.Customizations(
                                List.of(),
                                List.of(
                                        new DistributionBuilder.Addition(
                                                "org.apache.hop:hop-driver-fake:" + VERSION, "lib/jdbc/"),
                                        new DistributionBuilder.Addition(
                                                "org.apache.hop:hop-lib-fake:" + VERSION, "lib/core/")))));

        assertTrue(
                Files.isRegularFile(hopRoot.resolve("lib/jdbc/hop-driver-fake-" + VERSION + ".jar")),
                "trailing slash target must append the resolved file name");
        assertTrue(
                Files.isRegularFile(hopRoot.resolve("lib/core/hop-lib-fake-" + VERSION + ".jar")),
                "trailing slash target must append the resolved file name");
    }

    @Test
    void additionTargetWithoutSlashIsExactFileName() throws Exception {
        new DistributionBuilder(resolver, hopRoot, ignored -> {})
                .enrich(new DistributionBuilder.EnrichmentSpec(
                        List.of(),
                        List.of(),
                        List.of(),
                        List.of(),
                        List.of(),
                        List.of(),
                        null,
                        new DistributionBuilder.Customizations(
                                List.of(),
                                List.of(new DistributionBuilder.Addition(
                                        "org.apache.hop:hop-driver-fake:" + VERSION, "lib/jdbc/foo.jar")))));

        // a target without a trailing '/' is the exact file path: the dependency is written as
        // lib/jdbc/foo.jar, not lib/jdbc/foo.jar/<dep-name>.jar
        assertTrue(Files.isRegularFile(hopRoot.resolve("lib/jdbc/foo.jar")), "exact file target must be used as-is");
        assertFalse(
                Files.isRegularFile(hopRoot.resolve("lib/jdbc/foo.jar/hop-driver-fake-" + VERSION + ".jar")),
                "no extra dir must be created under the exact file target");
    }

    @Test
    void additionTargetEscapesRootThrows() {
        final var builder = new DistributionBuilder(resolver, hopRoot, ignored -> {});
        assertThrows(
                IOException.class,
                () -> builder.enrich(new DistributionBuilder.EnrichmentSpec(
                        List.of(),
                        List.of(),
                        List.of(),
                        List.of(),
                        List.of(),
                        List.of(),
                        null,
                        new DistributionBuilder.Customizations(
                                List.of(),
                                List.of(new DistributionBuilder.Addition(
                                        "org.apache.hop:hop-lib-fake:" + VERSION, "../escape.jar"))))),
                "target escaping the distribution root must fail");
    }

    private void buildPluginJar(final String artifactId) throws IOException {
        final var versionedDir =
                repoDir.resolve(GROUP.replace('.', '/')).resolve(artifactId).resolve(VERSION);
        Files.createDirectories(versionedDir);
        final var jarFile = versionedDir.resolve(artifactId + "-" + VERSION + ".jar");
        Files.writeString(
                versionedDir.resolve(artifactId + "-" + VERSION + ".pom"),
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>%s</groupId>
                  <artifactId>%s</artifactId>
                  <version>%s</version>
                </project>
                """.formatted(GROUP, artifactId, VERSION),
                StandardCharsets.UTF_8);
        try (final var out = new java.util.zip.ZipOutputStream(Files.newOutputStream(jarFile))) {
            out.putNextEntry(new java.util.zip.ZipEntry("META-INF/MANIFEST.MF"));
            out.write(("Manifest-Version: 1.0\n").getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
            out.putNextEntry(new java.util.zip.ZipEntry("content.txt"));
            out.write(("content-" + artifactId).getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
    }

    private RepositorySystem newSystem() {
        final var locator = MavenRepositorySystemUtils.newServiceLocator();
        locator.addService(RepositoryConnectorFactory.class, BasicRepositoryConnectorFactory.class);
        locator.addService(TransporterFactory.class, FileTransporterFactory.class);
        return locator.getService(RepositorySystem.class);
    }
}
