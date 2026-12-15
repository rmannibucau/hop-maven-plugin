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

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.hop.core.Const;
import org.apache.hop.core.exception.HopXmlException;
import org.apache.hop.core.xml.XmlHandler;
import org.w3c.dom.Document;

/** Reads diagram XML only; never loads Hop plugins or evaluates runtime variables. */
final class HopDiagramScanner {
    private static final Pattern VARIABLE = Pattern.compile("\\$\\{([^{}]+)}|%%([^%]+)%%");
    private static final Pattern SCHEME = Pattern.compile("^[a-zA-Z][a-zA-Z0-9+.-]*:");

    private final Path projectHome;
    private final Consumer<String> warning;

    HopDiagramScanner(final Path projectHome, final Consumer<String> warning) {
        this.projectHome =
                projectHome == null ? null : projectHome.toAbsolutePath().normalize();
        this.warning = warning;
    }

    List<Diagram> scan(final List<Path> roots) throws IOException {
        final var pending = new ArrayDeque<Input>();
        for (final var root : roots) {
            final var path = root.toAbsolutePath().normalize();
            pending.addLast(new Input(path, rootKind(path), null));
        }
        final var seen = new HashSet<Path>();
        final var diagrams = new ArrayList<Diagram>();
        while (!pending.isEmpty()) {
            final var input = pending.removeFirst();
            try {
                final var realPath = input.path().toRealPath();
                if (!Files.isRegularFile(realPath)) {
                    throw new IOException("Not a regular file: " + input.path());
                }
                if (seen.add(realPath)) {
                    diagrams.add(read(input, pending));
                }
            } catch (final IOException | IllegalArgumentException e) {
                if (input.reference() == null) {
                    throw e;
                }
                report(
                        input.reference(),
                        e instanceof NoSuchFileException ? "file not found: " + input.path() : e.getMessage());
            }
        }
        return List.copyOf(diagrams);
    }

    private Diagram read(final Input input, final ArrayDeque<Input> pending) {
        final var path = input.path();
        final var kind = input.kind();
        final var document = parse(path);
        final var root = document.getDocumentElement();
        if (!kind.name().equalsIgnoreCase(root.getTagName())) {
            throw new IllegalArgumentException(
                    "Expected a " + kind.name().toLowerCase(Locale.ROOT) + " document in " + path);
        }

        final var ids = new LinkedHashSet<String>();
        final var nodes = kind == Kind.PIPELINE
                ? XmlHandler.getNodes(root, "transform")
                : XmlHandler.getNodes(XmlHandler.getSubNode(root, "actions"), "action");
        for (final var node : nodes) {
            final var id = XmlHandler.getTagValue(node, "type");
            if (id == null || id.isBlank()) {
                continue;
            }
            final var type = id.trim();
            ids.add(type);
            final var target = referencedKind(kind, type);
            if (target == null) {
                continue;
            }
            final var ref = new Reference(
                    path, type, XmlHandler.getTagValue(node, "name"), XmlHandler.getTagValue(node, "filename"));
            final var fromField = XmlHandler.getTagValue(node, "filenameInField");
            if (("PipelineExecutor".equals(type) || "WorkflowExecutor".equals(type))
                    && ("Y".equalsIgnoreCase(fromField) || "true".equalsIgnoreCase(fromField))) {
                report(ref, "dynamic filename from input field: " + XmlHandler.getTagValue(node, "filenameField"));
            } else {
                try {
                    pending.addLast(new Input(resolve(ref, target), target, ref));
                } catch (final IllegalArgumentException e) {
                    report(ref, e.getMessage());
                }
            }
        }
        return new Diagram(path, kind, List.copyOf(ids));
    }

    private static Document parse(final Path path) {
        try {
            return XmlHandler.loadXmlFile(path.toFile());
        } catch (final HopXmlException e) {
            throw new IllegalArgumentException("Unable to parse Hop diagram " + path, e);
        }
    }

    private Path resolve(final Reference ref, final Kind target) {
        if (ref.filename() == null || ref.filename().isBlank()) {
            throw new IllegalArgumentException("no static filename configured");
        }
        final var parent = ref.source().getParent();
        final var matcher = VARIABLE.matcher(ref.filename().trim());
        final var expanded = matcher.replaceAll(match -> {
            final var variable = match.group(1) != null ? match.group(1) : match.group(2);
            return Matcher.quoteReplacement(
                    switch (variable) {
                        case "PROJECT_HOME" -> {
                            if (projectHome == null) {
                                throw new IllegalArgumentException(
                                        "PROJECT_HOME is not set for inference (configure projectHome)");
                            }
                            yield projectHome.toString();
                        }
                        case Const.INTERNAL_VARIABLE_ENTRY_CURRENT_FOLDER,
                                Const.INTERNAL_VARIABLE_WORKFLOW_FILENAME_FOLDER,
                                Const.INTERNAL_VARIABLE_PIPELINE_FILENAME_DIRECTORY -> parent.toString();
                        default -> throw new IllegalArgumentException("dynamic filename variable: " + variable);
                    });
        });
        if (expanded.contains("${")
                || expanded.contains("%%")
                || expanded.contains("#{")
                || expanded.contains("$[")
                || expanded.contains("?{")) {
            throw new IllegalArgumentException("dynamic or unsupported filename expression");
        }

        final var local = expanded.replace('\\', '/');
        final Path path;
        if (local.regionMatches(true, 0, "file:", 0, 5)) {
            final var uri = URI.create(local);
            if (uri.getAuthority() != null
                    || (uri.getPath() != null && uri.getPath().startsWith("//"))) {
                throw new IllegalArgumentException("non-local file URI");
            }
            path = Path.of(uri);
        } else {
            path = Path.of(local);
            if (local.startsWith("//")
                    || (!path.isAbsolute() && SCHEME.matcher(local).find())) {
                throw new IllegalArgumentException("not a local diagram path");
            }
        }
        final var resolved = parent.resolve(path).normalize();
        if (!target.matches(resolved)) {
            throw new IllegalArgumentException("expected a " + target.extension + " reference");
        }
        return resolved;
    }

    private void report(final Reference ref, final String reason) {
        warning.accept("Cannot infer Hop plugins from reference in " + ref.source() + " (" + ref.type()
                + (ref.name() == null ? "" : " " + ref.name()) + ")"
                + (ref.filename() == null ? "" : " '" + ref.filename() + "'") + ": " + reason
                + ". List the target in hopFiles or declare its plugins explicitly.");
    }

    private static Kind rootKind(final Path path) {
        if (Kind.PIPELINE.matches(path)) {
            return Kind.PIPELINE;
        }
        if (Kind.WORKFLOW.matches(path)) {
            return Kind.WORKFLOW;
        }
        throw new IllegalArgumentException("Expected a .hpl pipeline or .hwf workflow: " + path);
    }

    private static Kind referencedKind(final Kind source, final String type) {
        return source == Kind.WORKFLOW
                ? switch (type) {
                    case "PIPELINE" -> Kind.PIPELINE;
                    case "WORKFLOW" -> Kind.WORKFLOW;
                    default -> null;
                }
                : switch (type) {
                    case "PipelineExecutor", "SimpleMapping", "MultiMapping" -> Kind.PIPELINE;
                    case "WorkflowExecutor" -> Kind.WORKFLOW;
                    default -> null;
                };
    }

    enum Kind {
        PIPELINE(".hpl"),
        WORKFLOW(".hwf");

        private final String extension;

        Kind(final String extension) {
            this.extension = extension;
        }

        private boolean matches(final Path path) {
            return path.getFileName() != null
                    && path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(extension);
        }
    }

    record Diagram(Path path, Kind kind, List<String> pluginIds) {}

    private record Reference(Path source, String type, String name, String filename) {}

    private record Input(Path path, Kind kind, Reference reference) {}
}
