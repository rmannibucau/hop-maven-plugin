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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.maven.repository.internal.MavenRepositorySystemUtils;
import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.connector.basic.BasicRepositoryConnectorFactory;
import org.eclipse.aether.repository.LocalRepository;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.aether.repository.RepositoryPolicy;
import org.eclipse.aether.spi.connector.RepositoryConnectorFactory;
import org.eclipse.aether.spi.connector.transport.TransporterFactory;
import org.eclipse.aether.transport.file.FileTransporterFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ArtifactResolverTest {
    @TempDir
    Path tmp;

    @Test
    void resolvesOneMediatedRuntimeClasspathAndReportsHopLosers() throws IOException {
        final var first = Coordinates.of("test:first:1");
        final var second = Coordinates.of("test:second:1");
        final var hop1 = Coordinates.of("org.apache.hop:hop-example:1");
        final var hop2 = Coordinates.of("org.apache.hop:hop-example:2");
        final var managed = Coordinates.of("test:managed:3");
        final var bom = Coordinates.of("test:bom:pom:1");
        final var managedDeclaration = dependency(managed, "");
        pom(
                bom,
                "<packaging>pom</packaging><dependencyManagement><dependencies>" + managedDeclaration
                        + "</dependencies></dependencyManagement>");
        pom(
                first,
                "<dependencyManagement><dependencies>" + dependency(bom, "<type>pom</type><scope>import</scope>")
                        + "</dependencies></dependencyManagement><dependencies>"
                        + dependency(
                                hop1,
                                "<exclusions><exclusion><groupId>test</groupId><artifactId>excluded</artifactId>"
                                        + "</exclusion></exclusions>")
                        + managedDeclaration
                                .replace("<version>3</version>", "")
                                .replace("</dependency>", "<scope>runtime</scope></dependency>")
                        + dependency(Coordinates.of("test:provided:1"), "<scope>provided</scope>")
                        + dependency(Coordinates.of("test:testing:1"), "<scope>test</scope>")
                        + dependency(Coordinates.of("test:optional:1"), "<optional>true</optional>")
                        + "</dependencies>");
        pom(second, "<dependencies>" + dependency(hop2, "") + "</dependencies>");
        pom(hop1, "<dependencies>" + dependency(Coordinates.of("test:excluded:1"), "") + "</dependencies>");
        pom(hop2, ""); // No JAR: diagnostics must not try to download the loser.
        pom(managed, "");
        for (final var coordinates : List.of(first, second, hop1, managed)) {
            publish(coordinates, "jar contents");
        }

        final var resolver = resolver(
                false, repository("fixture", tmp.resolve("remote").toUri().toString()));
        final var roots = List.of(first, second);
        final var result = resolver.resolveRuntimeWithDiagnostics(roots);
        assertEquals(
                List.of(first, hop1, managed, second).stream()
                        .map(Coordinates::coordinates)
                        .toList(),
                result.artifacts().stream().map(Artifact::toString).toList());
        assertTrue(result.artifacts().stream()
                .allMatch(artifact -> artifact.getFile().isFile()));
        assertEquals(result.artifacts(), resolver.resolveRuntime(roots));
        assertEquals(1, result.hopVersionConflicts().size());
        final var conflict = result.hopVersionConflicts().getFirst();
        assertEquals(hop2.coordinates(), conflict.omitted().toString());
        assertEquals(hop1.coordinates(), conflict.selected().toString());
        assertNull(conflict.omitted().getFile());
    }

    @Test
    void excludesOnlyTheSpecifiedRootPathBeforeMediatingOrDownloading() throws IOException {
        final var base = Coordinates.of("org.apache.hop:hop-core:2.20.0");
        final var plugin = Coordinates.of("test:selected-plugin:1");
        final var client = Coordinates.of("test:client:1");
        final var baseClient = Coordinates.of("test:base-client:1");
        final var baseGrpc = Coordinates.of("io.grpc:grpc-api:1");
        final var pluginGrpc = Coordinates.of("io.grpc:grpc-api:2");
        final var grpcSupport = Coordinates.of("test:grpc-support:1");
        pom(base, "<dependencies>" + dependency(baseClient, "") + "</dependencies>");
        pom(baseClient, "<dependencies>" + dependency(baseGrpc, "") + "</dependencies>");
        pom(plugin, "<dependencies>" + dependency(client, "") + "</dependencies>");
        pom(client, "<dependencies>" + dependency(pluginGrpc, "") + "</dependencies>");
        pom(baseGrpc, "<dependencies>" + dependency(grpcSupport, "") + "</dependencies>");
        pom(pluginGrpc, "<dependencies>" + dependency(grpcSupport, "") + "</dependencies>");
        pom(grpcSupport, "");
        for (final var coordinates : List.of(base, baseClient, plugin, client, pluginGrpc, grpcSupport)) {
            publish(coordinates, "jar contents");
        }

        final var resolver = resolver(
                false, repository("fixture", tmp.resolve("remote").toUri().toString()));
        final var exclusions = Map.of(base, Set.of("io.grpc:grpc-api"));
        for (final var cut : List.of(exclusions, Map.of(base, Set.of("grpc-")))) {
            assertEquals(
                    List.of(base.coordinates(), baseClient.coordinates()),
                    runtimeCoordinates(resolver, List.of(base), cut));
            assertEquals(
                    List.of(base, baseClient, plugin, client, pluginGrpc, grpcSupport).stream()
                            .map(Coordinates::coordinates)
                            .toList(),
                    runtimeCoordinates(resolver, List.of(base, plugin), cut));
            assertEquals(
                    List.of(base, baseClient, pluginGrpc, grpcSupport).stream()
                            .map(Coordinates::coordinates)
                            .toList(),
                    runtimeCoordinates(resolver, List.of(base, pluginGrpc), cut));
        }
        publish(baseGrpc, "jar contents");
        assertEquals(
                List.of(base, baseClient, baseGrpc, grpcSupport).stream()
                        .map(Coordinates::coordinates)
                        .toList(),
                runtimeCoordinates(resolver, List.of(base), Map.of()));
    }

    private static List<String> runtimeCoordinates(
            final ArtifactResolver resolver,
            final List<Coordinates> roots,
            final Map<Coordinates, Set<String>> exclusions) {
        return resolver.resolveRuntimeWithDiagnostics(roots, exclusions).artifacts().stream()
                .map(Artifact::toString)
                .toList();
    }

    @Test
    void onlyTreatsMissingZipsAsAbsent() throws IOException {
        final var remote = repository("fixture", tmp.resolve("remote").toUri().toString());
        final var existing = Coordinates.of("test:distribution:zip:client:1");
        final var missing = Coordinates.of("test:distribution:zip:client:2");
        publish(existing, "zip contents");

        final var resolver = resolver(false, remote);
        assertEquals("zip contents", Files.readString(resolver.find(existing).orElseThrow()));
        assertTrue(resolver.find(missing).isEmpty());
        assertThrows(IllegalStateException.class, () -> resolver.find(Coordinates.of("test:distribution:2")));

        final var broken = repository("broken", "unsupported://does-not-exist");
        assertThrows(
                IllegalStateException.class,
                () -> resolver(false, remote, broken).find(missing));
        assertThrows(IllegalStateException.class, () -> resolver(true, remote).find(missing));
    }

    private ArtifactResolver resolver(final boolean offline, final RemoteRepository... repositories) {
        final var locator = MavenRepositorySystemUtils.newServiceLocator();
        locator.addService(RepositoryConnectorFactory.class, BasicRepositoryConnectorFactory.class);
        locator.addService(TransporterFactory.class, FileTransporterFactory.class);
        final var system = locator.getService(RepositorySystem.class);
        final var session = MavenRepositorySystemUtils.newSession().setOffline(offline);
        session.setLocalRepositoryManager(system.newLocalRepositoryManager(
                session, new LocalRepository(tmp.resolve("local").toFile())));
        return new ArtifactResolver(system, session, List.of(repositories));
    }

    private static RemoteRepository repository(final String id, final String url) {
        return new RemoteRepository.Builder(id, "default", url)
                .setPolicy(new RepositoryPolicy(
                        true, RepositoryPolicy.UPDATE_POLICY_ALWAYS, RepositoryPolicy.CHECKSUM_POLICY_IGNORE))
                .build();
    }

    private static String dependency(final Coordinates coordinates, final String extra) {
        return "<dependency><groupId>" + coordinates.groupId() + "</groupId><artifactId>" + coordinates.artifactId()
                + "</artifactId><version>" + coordinates.version() + "</version>" + extra + "</dependency>";
    }

    private void pom(final Coordinates coordinates, final String extra) throws IOException {
        publish(
                new Coordinates(coordinates.groupId(), coordinates.artifactId(), coordinates.version(), "pom", null),
                "<project><modelVersion>4.0.0</modelVersion><groupId>" + coordinates.groupId() + "</groupId>"
                        + "<artifactId>" + coordinates.artifactId() + "</artifactId><version>" + coordinates.version()
                        + "</version>" + extra + "</project>");
    }

    private void publish(final Coordinates coordinates, final String contents) throws IOException {
        final var artifact = coordinates.toArtifact("jar", "");
        final var dir = tmp.resolve("remote")
                .resolve(artifact.getGroupId().replace('.', '/'))
                .resolve(artifact.getArtifactId())
                .resolve(artifact.getVersion());
        Files.createDirectories(dir);
        final var classifier = artifact.getClassifier().isEmpty() ? "" : "-" + artifact.getClassifier();
        Files.writeString(
                dir.resolve(artifact.getArtifactId() + "-" + artifact.getVersion() + classifier + "."
                        + artifact.getExtension()),
                contents);
    }
}
