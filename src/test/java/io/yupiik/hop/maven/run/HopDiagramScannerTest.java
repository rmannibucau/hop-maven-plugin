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

import static io.yupiik.hop.maven.run.HopDiagramScanner.Kind.PIPELINE;
import static io.yupiik.hop.maven.run.HopDiagramScanner.Kind.WORKFLOW;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class HopDiagramScannerTest {
    @TempDir
    Path tmp;

    @Test
    void followsOnlyRecognizedReferencesAcrossNestedDiagrams() throws IOException {
        final var root = write("project location/flows/root.hwf", """
                <workflow><actions>
                  <action><type>SPECIAL</type></action>
                  <action><type>WORKFLOW</type><filename>${PROJECT_HOME}/jobs/child.hwf</filename></action>
                  <action><type>PIPELINE</type><filename>${Internal.Entry.Current.Folder}/../jobs/main.hpl</filename></action>
                  <action><type>PIPELINE</type><filename>../jobs/./main.hpl</filename></action>
                  <action><type>SQL</type><filename>unrelated.hpl</filename></action>
                  <action><type>PIPELINE</type><filename>../jobs/main.hpl</filename></action>
                </actions><attributes>
                  <action><type>IGNORED</type><filename>unrelated.hpl</filename></action>
                </attributes></workflow>
                """);
        final var child = write("project location/jobs/child.hwf", """
                <workflow><actions>
                  <action><type>PIPELINE</type><filename>${Internal.Workflow.Filename.Folder}/main.hpl</filename></action>
                </actions></workflow>
                """);
        final var leaf = write("project location/jobs/sub/leaf pipeline.HPL", """
                <pipeline><transform><type>TableInput</type></transform></pipeline>
                """);
        final var main = write("project location/jobs/main.hpl", """
                <pipeline>
                  <transform><type>WorkflowExecutor</type><filename>%%PROJECT_HOME%%/flows/root.hwf</filename></transform>
                  <transform><type>PipelineExecutor</type><filename>${Internal.Pipeline.Filename.Directory}/sub/leaf pipeline.HPL</filename></transform>
                  <transform><type>SimpleMapping</type><filename>LEAF_URI</filename></transform>
                  <transform><type>MultiMapping</type><filename>sub/leaf pipeline.HPL</filename></transform>
                  <transform><type>TableOutput</type></transform>
                </pipeline>
                """.replace(
                        "LEAF_URI", leaf.toUri().toString()));
        write(
                "project location/flows/unrelated.hpl",
                "<pipeline><transform><type>Unused</type></transform></pipeline>");

        final var warnings = new ArrayList<String>();
        final var scanner = new HopDiagramScanner(tmp.resolve("project location"), warnings::add);
        assertEquals(
                List.of(
                        new HopDiagramScanner.Diagram(
                                root, WORKFLOW, List.of("SPECIAL", "WORKFLOW", "PIPELINE", "SQL")),
                        new HopDiagramScanner.Diagram(child, WORKFLOW, List.of("PIPELINE")),
                        new HopDiagramScanner.Diagram(
                                main,
                                PIPELINE,
                                List.of(
                                        "WorkflowExecutor",
                                        "PipelineExecutor",
                                        "SimpleMapping",
                                        "MultiMapping",
                                        "TableOutput")),
                        new HopDiagramScanner.Diagram(leaf, PIPELINE, List.of("TableInput"))),
                scanner.scan(List.of(root, root)));
        assertTrue(warnings.isEmpty(), warnings::toString);
    }

    @Test
    void reportsUnresolvedReferencesAndStillScansStaticOnes() throws IOException {
        final var root = write("root.hpl", """
                <pipeline>
                  <transform><name>field override</name><type>PipelineExecutor</type>
                    <filenameInField>Y</filenameInField><filenameField>flow_field</filenameField><filename>stale.hpl</filename>
                  </transform>
                  <transform><name>variable</name><type>PipelineExecutor</type><filename>${RUNTIME_DIR}/run.hpl</filename></transform>
                  <transform><name>project</name><type>PipelineExecutor</type><filename>${PROJECT_HOME}/run.hpl</filename></transform>
                  <transform><name>remote</name><type>PipelineExecutor</type><filename>https://example.invalid/run.hpl</filename></transform>
                  <transform><name>wrong kind</name><type>WorkflowExecutor</type><filename>valid.hpl</filename></transform>
                  <transform><name>unset</name><type>WorkflowExecutor</type><filename/></transform>
                  <transform><name>missing</name><type>WorkflowExecutor</type><filename>absent.hwf</filename></transform>
                  <transform><name>invalid</name><type>WorkflowExecutor</type><filename>not-workflow.hwf</filename></transform>
                  <transform><name>valid</name><type>PipelineExecutor</type><filename>valid.hpl</filename></transform>
                </pipeline>
                """);
        write("stale.hpl", "<pipeline><transform><type>StalePlugin</type></transform></pipeline>");
        write("not-workflow.hwf", "<pipeline/>");
        final var valid = write("valid.hpl", "<pipeline><transform><type>ValidPlugin</type></transform></pipeline>");
        final var warnings = new ArrayList<String>();
        final var result = new HopDiagramScanner(null, warnings::add).scan(List.of(root));

        assertEquals(
                List.of(root, valid),
                result.stream().map(HopDiagramScanner.Diagram::path).toList());
        assertEquals(
                List.of("PipelineExecutor", "WorkflowExecutor"),
                result.getFirst().pluginIds());
        assertEquals(8, warnings.size(), warnings::toString);
        assertTrue(warnings.stream().allMatch(it -> it.contains(root.toString()) && it.contains("hopFiles")));
        assertWarning(warnings, "field override", "dynamic filename from input field: flow_field");
        assertWarning(warnings, "variable", "dynamic filename variable: RUNTIME_DIR");
        assertWarning(warnings, "project", "PROJECT_HOME is not set");
        assertWarning(warnings, "remote", "not a local diagram path");
        assertWarning(warnings, "wrong kind", "expected a .hwf reference");
        assertWarning(warnings, "unset", "no static filename configured");
        assertWarning(warnings, "missing", "file not found:");
        assertWarning(warnings, "invalid", "Expected a workflow document");
    }

    @Test
    void treatsUnavailableExplicitRootsAsErrors() throws IOException {
        final var scanner = new HopDiagramScanner(null, warning -> {
            throw new AssertionError(warning);
        });
        final var invalid = write("invalid.hpl", "<workflow/>");
        assertThrows(IllegalArgumentException.class, () -> scanner.scan(List.of(invalid)));
        assertThrows(NoSuchFileException.class, () -> scanner.scan(List.of(tmp.resolve("missing.hwf"))));
        assertThrows(IllegalArgumentException.class, () -> scanner.scan(List.of(tmp.resolve("not-a-diagram.xml"))));
    }

    private Path write(final String name, final String xml) throws IOException {
        final var path = tmp.resolve(name);
        Files.createDirectories(path.getParent());
        return Files.writeString(path, xml);
    }

    private static void assertWarning(final List<String> warnings, final String name, final String reason) {
        assertTrue(
                warnings.stream().anyMatch(it -> it.contains(" " + name + ")") && it.contains(reason)),
                warnings::toString);
    }
}
