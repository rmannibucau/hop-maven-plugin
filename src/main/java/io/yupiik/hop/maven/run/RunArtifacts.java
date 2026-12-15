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

import io.yupiik.hop.maven.resolve.Coordinates;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Properties;
import java.util.jar.JarFile;
import java.util.regex.Pattern;
import org.eclipse.aether.artifact.Artifact;

/** Validates artifact coordinates and stages and verifies runtime JARs. */
final class RunArtifacts {
    private static final String HOP = "org.apache.hop";
    private static final Pattern VERSION_PATTERN = Pattern.compile("[0-9][A-Za-z0-9._-]*");
    private static final Pattern SAFE_NAME_PATTERN = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_.+-]*");

    void requireConcreteVersion(final String version) {
        if (version == null || !VERSION_PATTERN.matcher(version).matches()) {
            throw new IllegalArgumentException("Set hopVersion to a concrete Apache Hop version: " + version);
        }
    }

    void requireJar(final Coordinates coordinates) {
        if (coordinates.type() != null && !"jar".equals(coordinates.type())) {
            throw new IllegalArgumentException("Expected a JAR coordinate, got " + coordinates);
        }
    }

    void requireVersion(final Coordinates coordinates, final String version) {
        if (HOP.equals(coordinates.groupId()) && !version.equals(coordinates.version())) {
            throw new IllegalArgumentException(
                    "Hop version mismatch: expected " + version + " but found " + coordinates);
        }
    }

    void verifyStagedJars(final Path stage, final Path core, final String version) throws IOException {
        final var sharedVersions = new LinkedHashMap<Module, String>();
        try (var tree = Files.walk(stage.resolve("lib"))) {
            for (final var file : tree.filter(path -> Files.isRegularFile(path)
                            && path.getFileName().toString().endsWith(".jar"))
                    .sorted()
                    .toList()) {
                try (var jar = new JarFile(file.toFile())) {
                    final var metadata = jar.stream()
                            .filter(entry -> entry.getName().startsWith("META-INF/maven/")
                                    && entry.getName().endsWith("/pom.properties"))
                            .toList();
                    for (final var entry : metadata) {
                        final var properties = new Properties();
                        try (var in = jar.getInputStream(entry)) {
                            properties.load(in);
                        }
                        final var group = properties.getProperty("groupId");
                        final var artifact = properties.getProperty("artifactId");
                        final var actual = properties.getProperty("version");
                        if (group == null || artifact == null || actual == null) {
                            continue;
                        }
                        // Ignore the descriptors of dependencies embedded inside a shaded JAR.
                        final var stem = artifact + '-' + actual;
                        final var filename = file.getFileName().toString();
                        if (!filename.equals(stem + ".jar") && !filename.startsWith(stem + '-')) {
                            continue;
                        }
                        requireVersion(new Coordinates(group, artifact, actual, "jar", null), version);
                        if (stage.relativize(file).startsWith(core)) {
                            final var previous = sharedVersions.putIfAbsent(new Module(group, artifact), actual);
                            if (previous != null && !previous.equals(actual)) {
                                throw new IOException("Conflicting shared runtime versions for " + group + ':'
                                        + artifact + ": " + previous + " and " + actual);
                            }
                        }
                    }
                }
            }
        }
    }

    String safeName(final String name) {
        if (!SAFE_NAME_PATTERN.matcher(name).matches()) {
            throw new IllegalArgumentException("Unsafe runtime artifact name: " + name);
        }
        return name;
    }

    Path copy(final Path stage, final Path folder, final Artifact artifact) throws IOException {
        final var path = folder.resolve(safeName(artifact.getFile().getName()));
        final var target = stage.resolve(path);
        final var source = artifact.getFile().toPath();
        Files.createDirectories(target.getParent());
        if (!Files.exists(target)) {
            Files.copy(source, target);
        } else if (Files.mismatch(source, target) != -1) {
            throw new IOException("Conflicting runtime artifacts for " + path + ": " + artifact);
        }
        return path;
    }

    private record Module(String groupId, String artifactId) {}
}
