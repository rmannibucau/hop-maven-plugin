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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.hop.maven.resolve.Coordinates;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DependencyExclusionsTest {
    private static final List<String> SELECTORS = List.of(
            "grpc",
            "jetty",
            "jersey",
            "batik-",
            "xml-apis-ext",
            "commonmark",
            "commons-vfs2-jackrabbit",
            "maven-",
            "rhino",
            "jediterm-",
            "pty4j",
            "xmlgraphics-commons");
    private final DependencyExclusions exclusions = new DependencyExclusions();
    private final Coordinates core = Coordinates.of("org.apache.hop:hop-core:2.20.0");
    private final Coordinates engine = Coordinates.of("org.apache.hop:hop-engine:2.20.0");
    private final Coordinates ui = Coordinates.of("org.apache.hop:hop-ui:2.20.0");

    @Test
    void exclusionsOnlyApplyToHopBaseRootsRegardlessOfVersion() {
        final var future = Coordinates.of("org.apache.hop:hop-core:3.0.0");
        final var explicit = Coordinates.of("io.grpc:grpc-netty:1");
        final var roots = List.of(core, engine, future, explicit);
        final var result = exclusions.byRoot(SELECTORS, roots, List.of(), List.of());
        assertEquals(Map.of(), exclusions.byRoot(null, roots, List.of(), List.of()));
        assertEquals(Set.of(core, engine, future), result.keySet());
        assertEquals(result.get(core), result.get(engine));
        assertEquals(result.get(core), result.get(future));
        assertTrue(result.get(core)
                .containsAll(Set.of("io.grpc:*", "org.eclipse.jetty:jetty-server", "org.glassfish.jersey.inject:*")));
        assertFalse(result.get(core).contains("org.eclipse.jetty:jetty-util"));
        assertTrue(result.get(core)
                .containsAll(
                        Set.of("batik-", "xml-apis-ext", "commonmark", "commons-vfs2-jackrabbit", "maven-", "rhino")));
        assertEquals(Map.of(), exclusions.byRoot(List.of("none"), roots, List.of(), List.of()));
        assertEquals(
                Map.of(future, Set.of("io.grpc:*", "foo")),
                exclusions.byRoot(List.of("grpc", "foo"), List.of(future), List.of(), List.of()));
    }

    @Test
    void prunesOnlyUiBranchesWhenUiIsAnExplicitRoot() {
        final var selectors = List.of("jediterm-", "pty4j", "xmlgraphics-commons");
        final var roots = List.of(core, engine, ui, Coordinates.of("custom:hop-ui:1"));
        assertEquals(Map.of(ui, Set.copyOf(selectors)), exclusions.byRoot(selectors, roots, List.of(), List.of()));
        assertEquals(Map.of(), exclusions.byRoot(List.of("none"), roots, List.of(), List.of()));
    }

    @Test
    void validatesExclusionSelectors() {
        final var selectors = List.of("  batik-custom-  ", "my.group:my_artifact", "my.group:*");
        assertEquals(
                Map.of(core, Set.of("batik-custom-", "my.group:my_artifact", "my.group:*")),
                exclusions.byRoot(selectors, List.of(core), List.of(), List.of()));
        for (final var invalid : List.of("", "my.group:", "my.group:my*", "my.group:my-artifact:1", "*")) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> exclusions.byRoot(List.of(invalid), List.of(core), List.of(), List.of()));
        }
    }

    @Test
    void preservesBaseLibrariesForKnownConsumers() {
        final var roots = List.of(core, engine);
        final var google = Coordinates.of("org.apache.hop:hop-tech-google:zip:2.20.0");
        final var googleCuts =
                exclusions.byRoot(SELECTORS, roots, List.of(google), List.of()).get(core);
        assertFalse(googleCuts.contains("io.grpc:*"));
        assertFalse(googleCuts.contains("org.eclipse.jetty:jetty-server"));
        assertFalse(googleCuts.contains("org.glassfish.jersey.inject:*"));
        assertTrue(googleCuts.contains("maven-"));
        final var arrow = Coordinates.of("org.apache.hop:hop-tech-arrow:2.20.0");
        final var result = exclusions.byRoot(SELECTORS, roots, List.of(arrow), List.of());
        assertFalse(result.get(core).contains("io.grpc:*"));
        assertTrue(result.get(core).contains("org.glassfish.jersey.inject:*"));
    }

    @Test
    void retainsLibrariesForNestedDiagrams(@TempDir final Path project) throws IOException {
        final var root = Files.writeString(project.resolve("root.hwf"), """
                <workflow><actions><action><type>WORKFLOW</type><filename>child.hwf</filename></action></actions></workflow>
                """);
        final var child = Files.writeString(project.resolve("child.hwf"), """
                <workflow><actions>
                  <action><type>documentation</type></action>
                  <action><type>PIPELINE</type><filename>leaf.hpl</filename></action>
                </actions></workflow>
                """);
        Files.writeString(project.resolve("leaf.hpl"), """
                <pipeline><transform><type>ScriptValueMod</type></transform></pipeline>
                """);
        final var scanner = new HopDiagramScanner(project, warning -> {
            throw new AssertionError(warning);
        });
        final var byRoot = exclusions.byRoot(SELECTORS, List.of(engine, ui), List.of(), scanner.scan(List.of(root)));
        final var cuts = byRoot.get(engine);
        assertEquals(Set.of("jediterm-", "pty4j"), byRoot.get(ui));
        assertFalse(cuts.contains("batik-"));
        assertFalse(cuts.contains("xml-apis-ext"));
        assertFalse(cuts.contains("commonmark"));
        assertFalse(cuts.contains("rhino"));
        assertTrue(cuts.contains("maven-"));

        Files.writeString(child, "<workflow><actions><action><type>eVaL</type></action></actions></workflow>");
        final var evalCuts = exclusions
                .byRoot(SELECTORS, List.of(engine), List.of(), scanner.scan(List.of(root)))
                .get(engine);
        assertFalse(evalCuts.contains("rhino"));
        assertTrue(evalCuts.contains("batik-"));
        assertTrue(exclusions
                .byRoot(SELECTORS, List.of(engine), List.of(), List.of())
                .get(engine)
                .contains("rhino"));
    }

    @Test
    void preservesProvidedDependenciesForExplicitPlugins() {
        final var plugins = List.of(
                Coordinates.of("org.apache.hop:hop-tech-webdav:2.20.0"),
                Coordinates.of("org.apache.hop:hop-misc-documentation:zip:2.20.0"),
                Coordinates.of("org.apache.hop:hop-action-eval:2.20.0"));
        final var byRoot = exclusions.byRoot(SELECTORS, List.of(core, ui), plugins, List.of());
        final var cuts = byRoot.get(core);
        assertEquals(Set.of("jediterm-", "pty4j"), byRoot.get(ui));
        assertFalse(cuts.contains("commons-vfs2-jackrabbit"));
        assertFalse(cuts.contains("batik-"));
        assertFalse(cuts.contains("commonmark"));
        assertFalse(cuts.contains("rhino"));
    }

    @Test
    void retainsCommonMarkWithoutBatikForTextFilePlugin() {
        final var plugin = Coordinates.of("org.apache.hop:hop-transform-textfile:2.20.0");
        final var cuts = exclusions
                .byRoot(SELECTORS, List.of(engine), List.of(plugin), List.of())
                .get(engine);
        assertFalse(cuts.contains("commonmark"));
        assertTrue(cuts.contains("batik-"));
    }

    @Test
    void addsProvidedLibrariesOnlyForKnownHopPluginJars() {
        assertEquals(
                Set.of("com.jayway.jsonpath:json-path", "net.minidev:json-smart"),
                exclusions.providedArtifacts(Coordinates.of("org.apache.hop:hop-transform-json:2.20.0")));
        assertTrue(exclusions
                .providedArtifacts(Coordinates.of("org.apache.hop:hop-tech-arrow:2.20.0"))
                .contains("io.grpc:grpc-api"));
        assertTrue(exclusions
                .providedArtifacts(Coordinates.of("org.apache.hop:hop-tech-arrow:zip:2.20.0"))
                .isEmpty());
        assertTrue(exclusions
                .providedArtifacts(Coordinates.of("custom:hop-transform-json:1"))
                .isEmpty());
    }
}
