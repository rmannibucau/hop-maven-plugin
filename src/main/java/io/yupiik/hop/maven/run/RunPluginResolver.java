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
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;

/** Resolves explicit and inferred plugins. */
final class RunPluginResolver {
    private static final String HOP = "org.apache.hop";
    private static final Set<String> BUILTIN_TRANSFORMS = Set.of("Dummy", "Injector");
    private static final Set<String> BUILTIN_ACTIONS = Set.of("SPECIAL", "DUMMY");

    private final ArtifactResolver resolver;
    private final RunArtifacts artifacts;

    RunPluginResolver(final ArtifactResolver resolver, final RunArtifacts artifacts) {
        this.resolver = resolver;
        this.artifacts = artifacts;
    }

    List<Plugin> resolve(
            final List<Coordinates> explicitPlugins,
            final String version,
            final List<HopDiagramScanner.Diagram> diagrams,
            final HopPluginArtifactMapper mapper) {
        final var candidates = new LinkedHashMap<Module, Plugin>();
        for (final var coordinates : explicitPlugins) {
            artifacts.requireVersion(coordinates, version);
            final var zip = "zip".equals(coordinates.type());
            if (!zip) {
                artifacts.requireJar(coordinates);
            }
            final var key = Module.of(coordinates);
            final var previous = candidates.get(key);
            if (previous != null && !previous.coordinates().equals(coordinates)) {
                throw new IllegalArgumentException("Multiple plugin coordinates for " + key + ": "
                        + previous.coordinates() + " and " + coordinates);
            }
            if (previous == null) {
                candidates.put(key, new Plugin(coordinates, zip ? resolver.resolve(coordinates) : null));
            }
        }

        for (final var diagram : diagrams) {
            final List<String> inferred;
            if (diagram.kind() == HopDiagramScanner.Kind.PIPELINE) {
                inferred = diagram.pluginIds().stream()
                        .filter(id -> !BUILTIN_TRANSFORMS.contains(id))
                        .map(mapper::transformArtifactId)
                        .toList();
            } else {
                inferred = diagram.pluginIds().stream()
                        .filter(id -> !BUILTIN_ACTIONS.contains(id))
                        .map(mapper::actionArtifactId)
                        .toList();
            }
            for (final var nameOrCoordinate : inferred) {
                final var coordinates = inferredCoordinates(nameOrCoordinate, version);
                artifacts.requireVersion(coordinates, version);
                candidates.computeIfAbsent(Module.of(coordinates), key -> inferPlugin(coordinates));
            }
        }
        return List.copyOf(candidates.values());
    }

    private Plugin inferPlugin(final Coordinates coordinates) {
        if ("zip".equals(coordinates.type())) {
            return new Plugin(coordinates, resolver.resolve(coordinates));
        }
        artifacts.requireJar(coordinates);
        if (HOP.equals(coordinates.groupId()) && coordinates.classifier() == null) {
            final var zip = new Coordinates(HOP, coordinates.artifactId(), coordinates.version(), "zip", null);
            final var archive = resolver.find(zip);
            if (archive.isPresent()) {
                return new Plugin(zip, archive.get());
            }
        }
        return new Plugin(coordinates, null);
    }

    private static Coordinates inferredCoordinates(final String value, final String version) {
        return switch ((int) value.chars().filter(c -> c == ':').count()) {
            case 0 -> new Coordinates(HOP, value, version, "jar", null);
            case 1 -> Coordinates.of(value + ':' + version);
            default -> Coordinates.of(value);
        };
    }

    record Plugin(Coordinates coordinates, Path archive) {}

    private record Module(String groupId, String artifactId) {
        private static Module of(final Coordinates artifact) {
            return new Module(artifact.groupId(), artifact.artifactId());
        }
    }
}
