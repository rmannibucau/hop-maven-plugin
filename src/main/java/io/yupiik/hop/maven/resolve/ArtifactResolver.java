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
package io.yupiik.hop.maven.resolve;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.eclipse.aether.AbstractForwardingRepositorySystemSession;
import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.RepositorySystemSession;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.artifact.DefaultArtifact;
import org.eclipse.aether.collection.CollectRequest;
import org.eclipse.aether.collection.DependencyCollectionContext;
import org.eclipse.aether.collection.DependencySelector;
import org.eclipse.aether.graph.Dependency;
import org.eclipse.aether.graph.DependencyNode;
import org.eclipse.aether.graph.Exclusion;
import org.eclipse.aether.installation.InstallRequest;
import org.eclipse.aether.installation.InstallationException;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.aether.resolution.ArtifactDescriptorException;
import org.eclipse.aether.resolution.ArtifactDescriptorPolicy;
import org.eclipse.aether.resolution.ArtifactDescriptorRequest;
import org.eclipse.aether.resolution.ArtifactRequest;
import org.eclipse.aether.resolution.ArtifactResolutionException;
import org.eclipse.aether.resolution.ArtifactResult;
import org.eclipse.aether.resolution.DependencyRequest;
import org.eclipse.aether.resolution.DependencyResolutionException;
import org.eclipse.aether.resolution.DependencyResult;
import org.eclipse.aether.transfer.ArtifactNotFoundException;
import org.eclipse.aether.transfer.RepositoryOfflineException;
import org.eclipse.aether.util.graph.selector.AndDependencySelector;
import org.eclipse.aether.util.graph.selector.ScopeDependencySelector;
import org.eclipse.aether.util.graph.transformer.ConflictResolver;

/**
 * Thin Maven-free wrapper over the aether {@link RepositorySystem} resolving artifacts and,
 * optionally, their transitive dependency graphs.
 * <p>
 * The {@link RepositorySystem}/{@link RepositorySystemSession}/{@link RemoteRepository}s are injected
 * by Maven in the mojo and passed in here; this class keeps all Maven API out of the lower-level
 * distribution code so it stays unit-testable with a {@code file://} repository (see the tests).
 */
public class ArtifactResolver {
    private static final Set<String> RUNTIME_SCOPES = Set.of("compile", "runtime");

    private final RepositorySystem system;
    private final RepositorySystemSession session;
    private final List<RemoteRepository> repositories;

    public ArtifactResolver(
            final RepositorySystem system,
            final RepositorySystemSession session,
            final List<RemoteRepository> repositories) {
        if (system == null) {
            throw new IllegalStateException("The Maven resolver (RepositorySystem) is not available; "
                    + "make sure this mojo runs inside Maven");
        }
        this.system = system;
        this.session = session;
        this.repositories = repositories == null ? List.of() : repositories;
    }

    /**
     * Resolve a single artifact (no transitive dependencies).
     *
     * @param coordinates the {@code groupId:artifactId:version[:type[:classifier]]} coordinates.
     * @return the resolved local file.
     */
    public Path resolve(final Coordinates coordinates) {
        return resolve(coordinates.toArtifact("jar", ""));
    }

    private Path resolve(final Artifact artifact) {
        try {
            final var request = new ArtifactRequest(artifact, repositories, null);
            final var result = system.resolveArtifact(session, request);
            if (!result.isResolved() || result.getArtifact().getFile() == null) {
                throw new IllegalStateException("Unable to resolve " + artifact);
            }
            return result.getArtifact().getFile().toPath();
        } catch (final ArtifactResolutionException e) {
            throw new IllegalStateException("Unable to resolve " + artifact + ": " + e.getMessage(), e);
        }
    }

    /**
     * Resolve an artifact from the local repository only (no remote requests). Used to check whether a
     * locally-cached distribution archive is already installed without paying a remote round-trip on a
     * cache miss.
     *
     * @param coordinates the {@code groupId:artifactId:extension[:classifier]:version} coordinates.
     * @return the resolved local file.
     * @throws IllegalStateException when the artifact is not present in the local repository.
     */
    public Path resolveLocalOnly(final Coordinates coordinates) {
        final var artifact = coordinates.toArtifact("jar", "");
        final var localManager = session.getLocalRepositoryManager();
        final var base = localManager.getRepository().getBasedir().toPath();
        final var localFile = base.resolve(localManager.getPathForLocalArtifact(artifact));
        if (Files.isRegularFile(localFile)) {
            return localFile;
        }
        throw new IllegalStateException("Unable to resolve " + artifact + " from the local repository");
    }

    /**
     * Install an archive into the local repository under the given coordinates, alongside a minimal
     * generated POM so the artifact is registered and resolvable in the local repository.
     *
     * @param coordinates the {@code groupId:artifactId:extension[:classifier]:version} coordinates.
     * @param file        the archive to install.
     */
    public void install(final Coordinates coordinates, final Path file) {
        final var artifact = coordinates.toArtifact("jar", "").setFile(file.toFile());
        final var request = new InstallRequest().addArtifact(artifact);
        final var pom =
                new DefaultArtifact(coordinates.groupId(), coordinates.artifactId(), "pom", coordinates.version());
        final var pomFile = generatePom(coordinates, pom);
        request.addArtifact(pom.setFile(pomFile.toFile()));
        try {
            system.install(session, request);
        } catch (final InstallationException e) {
            throw new IllegalStateException("Unable to install " + artifact + ": " + e.getMessage(), e);
        }
    }

    private static Path generatePom(final Coordinates coordinates, final DefaultArtifact pom) {
        try {
            final var file = Files.createTempFile("hop-cache-", ".pom");
            final var pomXml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                    + "<project xmlns=\"http://maven.apache.org/POM/4.0.0\" "
                    + "xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\" "
                    + "xsi:schemaLocation=\"http://maven.apache.org/POM/4.0.0 "
                    + "http://maven.apache.org/xsd/maven-4.0.0.xsd\">\n"
                    + "  <modelVersion>4.0.0</modelVersion>\n"
                    + "  <groupId>" + coordinates.groupId() + "</groupId>\n"
                    + "  <artifactId>" + coordinates.artifactId() + "</artifactId>\n"
                    + "  <version>" + coordinates.version() + "</version>\n"
                    + "  <packaging>" + (coordinates.type() == null ? "jar" : coordinates.type()) + "</packaging>\n"
                    + "</project>\n";
            Files.writeString(file, pomXml, java.nio.charset.StandardCharsets.UTF_8);
            return file;
        } catch (final IOException e) {
            throw new IllegalStateException("Unable to generate the cache POM " + pom + ": " + e.getMessage(), e);
        }
    }

    /**
     * Resolve the artifact and its transitive dependencies and copy/return them as a list of local
     * files (the resolved artifact first, then the dependencies in dependency order).
     *
     * @param coordinates the root {@code groupId:artifactId:version[:type[:classifier]]} coordinates.
     */
    public List<Path> resolveWithDependencies(final Coordinates coordinates) {
        final var root = coordinates.toArtifact("jar", "");
        final var dependency = new Dependency(root, "compile");
        try {
            final var collect = new CollectRequest(dependency, repositories);
            final var request = new DependencyRequest(collect, null);
            final var result = system.resolveDependencies(session, request);
            return result.getArtifactResults().stream()
                    .filter(ArtifactResult::isResolved)
                    .map(resultItem -> resultItem.getArtifact().getFile())
                    .filter(file -> file != null)
                    .map(java.io.File::toPath)
                    .toList();
        } catch (final DependencyResolutionException e) {
            throw new IllegalStateException(
                    "Unable to resolve dependencies of " + coordinates + ": " + e.getMessage(), e);
        }
    }

    /**
     * Resolve a single artifact, allowing a missing ZIP to be used as a fallback signal.
     * The extension and classifier are taken from the coordinates, as in {@link #resolve(Coordinates)}.
     *
     * @return the local file, or empty only if Resolver reports that the requested ZIP is missing.
     * @throws IllegalStateException on other resolution failures, including offline repository access.
     */
    public Optional<Path> find(final Coordinates coordinates) {
        final var artifact = coordinates.toArtifact("jar", "");
        try {
            final var result = system.resolveArtifact(session, new ArtifactRequest(artifact, repositories, null));
            if (!result.isResolved()) {
                throw new IllegalStateException("Unable to resolve " + artifact);
            }
            return Optional.of(result.getArtifact().getFile().toPath());
        } catch (final ArtifactResolutionException e) {
            final var result = e.getResult();
            // isMissing() alone also accepts the not-found exceptions Resolver uses for offline repositories.
            if ("zip".equals(artifact.getExtension())
                    && result != null
                    && !result.isResolved()
                    && !result.getExceptions().isEmpty()
                    && result.getExceptions().stream()
                            .allMatch(failure -> failure instanceof ArtifactNotFoundException
                                    && !(failure.getCause() instanceof RepositoryOfflineException))) {
                return Optional.empty();
            }
            throw new IllegalStateException("Unable to resolve " + artifact + ": " + e.getMessage(), e);
        }
    }

    /**
     * Resolve all explicit roots as direct dependencies of a single synthetic root. Returns the resolved
     * compile and runtime artifacts in Maven Resolver's classpath order, with conflict mediation across roots.
     */
    public List<Artifact> resolveRuntime(final List<Coordinates> roots) {
        return roots.isEmpty() ? List.of() : runtimeArtifacts(resolveRuntimeGraph(roots, false, Map.of()));
    }

    /** Reads explicitly selected provided dependencies from the effective artifact descriptor. */
    public List<Coordinates> providedDependencies(final Coordinates root, final Set<String> modules) {
        try {
            return system
                    .readArtifactDescriptor(
                            session, new ArtifactDescriptorRequest(root.toArtifact("jar", ""), repositories, null))
                    .getDependencies()
                    .stream()
                    .filter(dependency -> "provided".equals(dependency.getScope()))
                    .map(Dependency::getArtifact)
                    .filter(artifact -> modules.contains(artifact.getGroupId() + ':' + artifact.getArtifactId()))
                    .map(artifact -> new Coordinates(
                            artifact.getGroupId(),
                            artifact.getArtifactId(),
                            artifact.getVersion(),
                            artifact.getExtension(),
                            artifact.getClassifier()))
                    .toList();
        } catch (final ArtifactDescriptorException e) {
            throw new IllegalStateException("Unable to read provided dependencies of " + root, e);
        }
    }

    /** Resolve the same classpath as {@link #resolveRuntime(List)}, retaining Hop version conflicts for inspection. */
    public RuntimeResolution resolveRuntimeWithDiagnostics(final List<Coordinates> roots) {
        return resolveRuntimeWithDiagnostics(roots, Map.of());
    }

    /**
     * Exclude artifact ID prefixes or group:artifact pairs from individual roots' dependency paths before mediation.
     * An excluded artifact can still be resolved through another root's dependency path.
     */
    public RuntimeResolution resolveRuntimeWithDiagnostics(
            final List<Coordinates> roots, final Map<Coordinates, Set<String>> exclusionsByRoot) {
        if (roots.isEmpty()) {
            return new RuntimeResolution(List.of(), List.of());
        }
        final var result = resolveRuntimeGraph(roots, true, exclusionsByRoot);
        final var conflicts = new LinkedHashSet<HopVersionConflict>();
        collectHopVersionConflicts(result.getRoot(), conflicts);
        return new RuntimeResolution(runtimeArtifacts(result), List.copyOf(conflicts));
    }

    public record RuntimeResolution(List<Artifact> artifacts, List<HopVersionConflict> hopVersionConflicts) {}

    /** The omitted artifact (not downloaded for diagnostics) and the version that won mediation. */
    public record HopVersionConflict(Artifact omitted, Artifact selected) {}

    private DependencyResult resolveRuntimeGraph(
            final List<Coordinates> roots,
            final boolean diagnostics,
            final Map<Coordinates, Set<String>> exclusionsByRoot) {
        // Prune other scopes before conflict mediation; keep the session's Maven selectors and POM management.
        final var prefixesByRoot = new HashMap<String, Set<String>>();
        exclusionsByRoot.forEach((root, exclusions) -> {
            final var prefixes = new LinkedHashSet<String>();
            exclusions.stream().filter(it -> !it.contains(":")).forEach(prefixes::add);
            if (!prefixes.isEmpty()) {
                prefixesByRoot.put(root.toArtifact("jar", "").toString(), Set.copyOf(prefixes));
            }
        });
        final var selector = AndDependencySelector.newInstance(
                AndDependencySelector.newInstance(
                        session.getDependencySelector(), new ScopeDependencySelector(RUNTIME_SCOPES, null)),
                prefixesByRoot.isEmpty() ? null : new RootPrefixSelector(Map.copyOf(prefixesByRoot)));
        final var properties = new HashMap<>(session.getConfigProperties());
        if (diagnostics) {
            properties.put(ConflictResolver.CONFIG_PROP_VERBOSE, ConflictResolver.Verbosity.FULL);
        }
        final var runtimeProperties = Map.copyOf(properties);
        final var runtimeSession = new AbstractForwardingRepositorySystemSession() {
            @Override
            protected RepositorySystemSession getSession() {
                return session;
            }

            @Override
            public DependencySelector getDependencySelector() {
                return selector;
            }

            @Override
            public ArtifactDescriptorPolicy getArtifactDescriptorPolicy() {
                // An invalid descriptor cannot supply a complete runtime closure.
                return (session, request) -> ArtifactDescriptorPolicy.IGNORE_MISSING;
            }

            @Override
            public Map<String, Object> getConfigProperties() {
                return runtimeProperties;
            }
        };
        final var collect = new CollectRequest()
                .setDependencies(roots.stream()
                        .map(root -> new Dependency(
                                root.toArtifact("jar", ""),
                                "compile",
                                false,
                                exclusionsByRoot.getOrDefault(root, Set.of()).stream()
                                        .filter(it -> it.contains(":"))
                                        .map(ArtifactResolver::runtimeExclusion)
                                        .toList()))
                        .toList())
                .setRepositories(repositories);
        final var request = new DependencyRequest(
                collect,
                (node, parents) -> isRuntimeNode(node) && parents.stream().allMatch(ArtifactResolver::isRuntimeNode));
        try {
            return system.resolveDependencies(runtimeSession, request);
        } catch (final DependencyResolutionException e) {
            throw new IllegalStateException(
                    "Unable to resolve runtime dependencies of " + roots + ": " + e.getMessage(), e);
        }
    }

    private static Exclusion runtimeExclusion(final String selector) {
        final var parts = selector.split(":", -1);
        return new Exclusion(parts[0], parts[1], "*", "*");
    }

    private record RootPrefixSelector(Map<String, Set<String>> byRoot) implements DependencySelector {
        @Override
        public boolean selectDependency(final Dependency dependency) {
            return true; // An explicit root must never be filtered.
        }

        @Override
        public DependencySelector deriveChildSelector(final DependencyCollectionContext context) {
            final var root = context.getDependency();
            return root == null
                    ? this // Synthetic root of the collection request.
                    : new BranchPrefixSelector(
                            byRoot.getOrDefault(root.getArtifact().toString(), Set.of()));
        }
    }

    private record BranchPrefixSelector(Set<String> prefixes) implements DependencySelector {
        @Override
        public boolean selectDependency(final Dependency dependency) {
            final var artifactId = dependency.getArtifact().getArtifactId();
            return prefixes.stream().noneMatch(artifactId::startsWith);
        }

        @Override
        public DependencySelector deriveChildSelector(final DependencyCollectionContext context) {
            return this;
        }
    }

    private static boolean isRuntimeNode(final DependencyNode node) {
        return !node.getData().containsKey(ConflictResolver.NODE_DATA_WINNER)
                && (node.getDependency() == null
                        || RUNTIME_SCOPES.contains(node.getDependency().getScope()));
    }

    private static List<Artifact> runtimeArtifacts(final DependencyResult result) {
        return result.getArtifactResults().stream()
                .map(ArtifactResult::getArtifact)
                .toList();
    }

    private static void collectHopVersionConflicts(final DependencyNode node, final Set<HopVersionConflict> conflicts) {
        if (node.getData().get(ConflictResolver.NODE_DATA_WINNER) instanceof DependencyNode winner) {
            final var omitted = node.getArtifact();
            final var selected = winner.getArtifact();
            if ("org.apache.hop".equals(omitted.getGroupId())
                    && !omitted.getVersion().equals(selected.getVersion())) {
                conflicts.add(new HopVersionConflict(omitted, selected));
            }
            return;
        }
        for (final var child : node.getChildren()) {
            collectHopVersionConflicts(child, conflicts);
        }
    }
}
