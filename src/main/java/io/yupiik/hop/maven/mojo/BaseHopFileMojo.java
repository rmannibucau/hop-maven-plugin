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
package io.yupiik.hop.maven.mojo;

import io.yupiik.hop.maven.distribution.AntGlob;
import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugins.annotations.Parameter;

/** File discovery and plugin ID mappings for goals that inspect Hop pipelines or workflows. */
public abstract class BaseHopFileMojo extends BaseHopConfigurationMojo {
    /**
     * Root folder where HOP diagram files ({@code .hpl}, {@code .hwf}) are searched. The default is goal-specific.
     */
    @Parameter(property = "hop.sourceFolder")
    protected java.io.File sourceFolder;

    /**
     * Ant-style glob patterns selecting files to process (applied to the source-relative path).
     */
    @Parameter(property = "hop.includes")
    protected List<String> includes = List.of();

    /**
     * Ant-style glob patterns excluding files from processing.
     */
    @Parameter(property = "hop.excludes")
    protected List<String> excludes = List.of();

    /**
     * Recurse into sub-folders of {@link #sourceFolder}.
     */
    @Parameter(property = "hop.recursive", defaultValue = "true")
    protected boolean recursive;

    /**
     * Override mappings from transform plugin id to the artifact (artifactId or full
     * {@code groupId:artifactId:version} coordinates) shipping it. Entries take precedence over the
     * built-in table; the default rule is {@code org.apache.hop:hop-transform-<id>}.
     */
    @Parameter
    protected Map<String, String> transform2ArtifactMapping;

    /**
     * Override mappings from action plugin id to the artifact (artifactId or full
     * {@code groupId:artifactId:version} coordinates) shipping it. Entries take precedence over the
     * built-in table; the default rule is {@code org.apache.hop:hop-action-<id>}.
     */
    @Parameter
    protected Map<String, String> action2ArtifactMapping;

    /**
     * Collect the {@code .hpl}/{@code .hwf} files under {@code source} honoring {@link #recursive},
     * {@link #includes} and {@link #excludes}.
     */
    protected List<Path> collectDiagramFiles(final Path source) throws MojoExecutionException {
        final var files = new ArrayList<Path>();
        final var includesPatterns = AntGlob.compile(includes);
        final var excludesPatterns = AntGlob.compile(excludes);
        try {
            Files.walkFileTree(source, new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult preVisitDirectory(final Path dir, final BasicFileAttributes attrs) {
                    return !recursive && !dir.equals(source) ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(final Path file, final BasicFileAttributes attrs) {
                    if (isSupported(file)
                            && matchesIncludesExcludes(source, file, includesPatterns, excludesPatterns)) {
                        files.add(file);
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (final IOException e) {
            throw new MojoExecutionException("Error scanning " + source, e);
        }
        return files;
    }

    protected boolean isSupported(final Path file) {
        final var lower = file.getFileName().toString().toLowerCase(Locale.ROOT);
        return lower.endsWith(".hpl") || lower.endsWith(".hwf");
    }

    private boolean matchesIncludesExcludes(
            final Path root,
            final Path file,
            final AntGlob.Compiled includesPatterns,
            final AntGlob.Compiled excludesPatterns) {
        final var rel = root.relativize(file).toString().replace('\\', '/');
        if (includesPatterns.isEmpty()) {
            return excludesPatterns.isEmpty() || !excludesPatterns.matches(rel);
        }
        if (!includesPatterns.matches(rel)) {
            return false;
        }
        return excludesPatterns.isEmpty() || !excludesPatterns.matches(rel);
    }
}
