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

import io.yupiik.hop.maven.plugin.HopPluginArtifactMapper;
import io.yupiik.hop.maven.resolve.ArtifactResolver;
import io.yupiik.hop.maven.resolve.Coordinates;
import io.yupiik.hop.maven.run.RunPluginResolver.Plugin;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import org.eclipse.aether.artifact.Artifact;

/** Assembles a runner without starting Hop or using the Maven plugin's classpath as runtime input. */
public class RunBuilder {
    private static final String HOP = "org.apache.hop";
    private static final Path CORE = Path.of("lib", "core");
    private static final Path PLUGINS = Path.of("lib", "plugins");
    private static final Path JDBC = Path.of("lib", "jdbc");

    private final ArtifactResolver resolver;
    private final RunArtifacts artifacts;
    private final RunPluginResolver pluginResolver;
    private final DependencyExclusions dependencyExclusions;
    private final RunPluginArchive archives;
    private final RunLauncher launcher;
    private final RunOutput publisher;
    private final Consumer<String> debug;
    private final Consumer<String> warning;

    public RunBuilder(
            final ArtifactResolver resolver,
            final RunPluginArchive archives,
            final RunLauncher launcher,
            final RunOutput publisher,
            final Consumer<String> debug) {
        this(resolver, archives, launcher, publisher, debug, debug);
    }

    public RunBuilder(
            final ArtifactResolver resolver,
            final RunPluginArchive archives,
            final RunLauncher launcher,
            final RunOutput publisher,
            final Consumer<String> debug,
            final Consumer<String> warning) {
        this.resolver = resolver;
        this.artifacts = new RunArtifacts();
        this.pluginResolver = new RunPluginResolver(resolver, artifacts);
        this.dependencyExclusions = new DependencyExclusions();
        this.archives = archives;
        this.launcher = launcher;
        this.publisher = publisher;
        this.debug = debug;
        this.warning = warning;
    }

    public record Request(
            Path outputDirectory,
            String hopVersion,
            Path configDirectory,
            List<Coordinates> plugins,
            List<Coordinates> libraries,
            List<Coordinates> jdbcDrivers,
            List<Path> hopFiles,
            Map<String, String> transformMappings,
            Map<String, String> actionMappings,
            Path projectHome,
            List<String> coreExclusions) {
        public Request(
                final Path outputDirectory,
                final String hopVersion,
                final Path configDirectory,
                final List<Coordinates> plugins,
                final List<Coordinates> libraries,
                final List<Coordinates> jdbcDrivers,
                final List<Path> hopFiles,
                final Map<String, String> transformMappings,
                final Map<String, String> actionMappings) {
            this(
                    outputDirectory,
                    hopVersion,
                    configDirectory,
                    plugins,
                    libraries,
                    jdbcDrivers,
                    hopFiles,
                    transformMappings,
                    actionMappings,
                    null,
                    null);
        }
    }

    public void build(final Request request) throws IOException {
        final var version = request.hopVersion();
        artifacts.requireConcreteVersion(version);
        final var output = request.outputDirectory().toAbsolutePath().normalize();
        final var parent = output.getParent();
        if (parent == null) {
            throw new IllegalArgumentException("Cannot use a filesystem root as the Hop runtime output");
        }
        Files.createDirectories(parent);
        try (var staging = new Staging(Files.createTempDirectory(parent, ".hop-build-run-"))) {
            assemble(request, staging.path());
            publisher.publish(staging.path(), output);
        }
    }

    private void assemble(final Request request, final Path stage) throws IOException {
        final var version = request.hopVersion();
        final var diagrams = new HopDiagramScanner(request.projectHome(), warning).scan(request.hopFiles());
        final var mapper = new HopPluginArtifactMapper(request.transformMappings(), request.actionMappings(), debug);
        final var plugins = pluginResolver.resolve(request.plugins(), version, diagrams, mapper);
        final var sharedRoots = new ArrayList<>(List.of(hop("hop-core", version), hop("hop-engine", version)));
        sharedRoots.addAll(request.libraries());
        final var dependencies = dependencyExclusions.plan(
                resolver,
                request.coreExclusions(),
                sharedRoots,
                plugins.stream().map(Plugin::coordinates).toList(),
                diagrams);

        final var shared = new LinkedHashMap<ArtifactKey, Artifact>();
        final var classpath = new LinkedHashSet<Path>();
        Files.createDirectories(stage.resolve(CORE));
        Files.createDirectories(stage.resolve(PLUGINS));
        Files.createDirectories(stage.resolve(JDBC));
        for (final var artifact : runtime(dependencies.roots(), version, dependencies.exclusions())) {
            shared.put(ArtifactKey.of(artifact), artifact);
            classpath.add(artifacts.copy(stage, CORE, artifact));
        }
        for (final var artifact : runtime(request.jdbcDrivers(), version)) {
            if (!alreadyShared(shared, artifact)) {
                artifacts.copy(stage, JDBC, artifact);
            }
        }
        for (final var plugin : plugins) {
            if (plugin.archive() != null) {
                archives.install(plugin.archive(), stage, plugin.coordinates());
            } else {
                stageJarPlugin(plugin.coordinates(), stage, shared, version);
            }
        }
        // Keep Maven's classpath order; append the assembly-provided libraries deterministically.
        artifacts.verifyStagedJars(stage, CORE, version);
        try (var jars = Files.list(stage.resolve(CORE))) {
            jars.filter(path -> path.toString().endsWith(".jar"))
                    .sorted()
                    .map(stage::relativize)
                    .forEach(classpath::add);
        }
        launcher.configuration(stage, request.configDirectory());
        launcher.write(stage, List.copyOf(classpath));
    }

    private void stageJarPlugin(
            final Coordinates plugin, final Path stage, final Map<ArtifactKey, Artifact> shared, final String version)
            throws IOException {
        final var category = HOP.equals(plugin.groupId()) && plugin.artifactId().startsWith("hop-transform-")
                ? "transforms"
                : HOP.equals(plugin.groupId()) && plugin.artifactId().startsWith("hop-action-") ? "actions" : "other";
        final var home = PLUGINS.resolve(category).resolve(artifacts.safeName(plugin.artifactId()));
        boolean found = false;
        for (final var artifact : runtime(List.of(plugin), version)) {
            if (ArtifactKey.of(artifact).equals(ArtifactKey.of(plugin))) {
                if (alreadyShared(shared, artifact)) {
                    throw new IllegalArgumentException("Configure " + plugin + " as a plugin, not as a shared library");
                }
                artifacts.copy(stage, home, artifact);
                found = true;
            } else if (!alreadyShared(shared, artifact)) {
                artifacts.copy(stage, home.resolve("lib"), artifact);
            }
        }
        if (!found) {
            throw new IOException("No plugin JAR resolved for " + plugin);
        }
    }

    private List<Artifact> runtime(final List<Coordinates> roots, final String version) {
        return runtime(roots, version, Map.of());
    }

    private List<Artifact> runtime(
            final List<Coordinates> roots, final String version, final Map<Coordinates, Set<String>> exclusions) {
        for (final var root : roots) {
            artifacts.requireJar(root);
            artifacts.requireVersion(root, version);
        }
        final var resolution = resolver.resolveRuntimeWithDiagnostics(roots, exclusions);
        for (final var conflict : resolution.hopVersionConflicts()) {
            throw new IllegalArgumentException("Hop version mismatch: " + conflict.omitted() + " conflicts with "
                    + conflict.selected() + " (hopVersion=" + version + ')');
        }
        final var resolved = resolution.artifacts();
        for (final var artifact : resolved) {
            artifacts.requireVersion(
                    new Coordinates(
                            artifact.getGroupId(),
                            artifact.getArtifactId(),
                            artifact.getBaseVersion(),
                            artifact.getExtension(),
                            artifact.getClassifier()),
                    version);
            if (!"jar".equals(artifact.getExtension())) {
                throw new IllegalArgumentException("Expected a runtime JAR, got " + artifact);
            }
        }
        return resolved;
    }

    private static Coordinates hop(final String artifact, final String version) {
        return new Coordinates(HOP, artifact, version, "jar", null);
    }

    private static boolean alreadyShared(final Map<ArtifactKey, Artifact> shared, final Artifact artifact) {
        final var existing = shared.get(ArtifactKey.of(artifact));
        if (existing == null) {
            return false;
        }
        if (!existing.getVersion().equals(artifact.getVersion())) {
            throw new IllegalArgumentException(
                    "Dependency " + artifact + " conflicts with the shared runtime's " + existing);
        }
        return true;
    }

    private record ArtifactKey(String groupId, String artifactId, String type, String classifier) {
        private static ArtifactKey of(final Coordinates coordinates) {
            return of(coordinates.toArtifact("jar", ""));
        }

        private static ArtifactKey of(final Artifact artifact) {
            return new ArtifactKey(
                    artifact.getGroupId(), artifact.getArtifactId(), artifact.getExtension(), artifact.getClassifier());
        }
    }

    private record Staging(Path path) implements AutoCloseable {
        @Override
        public void close() throws IOException {
            final List<Path> files;
            try (var tree = Files.walk(path)) {
                files = tree.sorted(Comparator.reverseOrder()).toList();
            }
            for (final var file : files) {
                Files.delete(file);
            }
        }
    }
}
