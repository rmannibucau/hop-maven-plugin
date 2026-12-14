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

import io.yupiik.hop.maven.resolve.Coordinates;
import java.io.IOException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipFile;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.YAMLException;

/** Checks exclusive groups from the target distribution, without loading its plugin classes. */
final class MarketplaceCatalog {
    private static final String RESOURCE = "org/apache/hop/marketplace/optional-plugins.yaml";

    private MarketplaceCatalog() {}

    static void check(final Path root, final List<Coordinates> requested) throws IOException {
        if (requested == null || requested.isEmpty()) {
            return;
        }

        final var catalog = readCatalog(root);
        final var selected = new ArrayList<Variant>();
        for (final var coordinates : requested) {
            for (final var variant : catalog) {
                if (!variant.groupId().equals(coordinates.groupId())
                        || !variant.artifactId().equals(coordinates.artifactId())) {
                    continue;
                }
                for (final var other : selected) {
                    if (variant.conflictsWith(other)) {
                        throw conflict(variant, "selected plugin " + other.ga());
                    }
                }
                selected.add(variant);
            }
        }

        for (final var variant : selected) {
            for (final var other : catalog) {
                if (variant.conflictsWith(other)
                        && other.installPath() != null
                        && Files.isDirectory(root.resolve(other.installPath()))) {
                    throw conflict(variant, "installed plugin " + other.ga() + " at " + other.installPath());
                }
            }
        }
    }

    private static List<Variant> readCatalog(final Path root) throws IOException {
        List<Variant> catalog = null;
        Path source = null;
        try (var jars =
                Files.newDirectoryStream(root.resolve("plugins/misc/marketplace"), "hop-misc-marketplace-*.jar")) {
            for (final var jar : jars) {
                try (var zip = new ZipFile(jar.toFile())) {
                    final var entry = zip.getEntry(RESOURCE);
                    if (entry == null) {
                        continue;
                    }
                    if (catalog != null) {
                        throw new IOException("Multiple bundled Marketplace catalogs: " + source + " and " + jar);
                    }
                    source = jar;
                    try (var in = zip.getInputStream(entry)) {
                        final var options = new LoaderOptions();
                        options.setAllowDuplicateKeys(false);
                        catalog = parse(root, new Yaml(new SafeConstructor(options)).load(in));
                    } catch (final IllegalArgumentException | YAMLException e) {
                        throw new IOException("Invalid Marketplace catalog " + RESOURCE + " in " + jar, e);
                    }
                }
            }
        } catch (final NoSuchFileException e) {
            // Older Hop distributions may not ship Marketplace at all.
            if (!Files.notExists(root.resolve("plugins/misc/marketplace"))) {
                throw e;
            }
        } catch (final DirectoryIteratorException e) {
            throw e.getCause();
        }
        return catalog == null ? List.of() : catalog;
    }

    private static List<Variant> parse(final Path root, final Object yaml) {
        if (!(yaml instanceof Map<?, ?> document) || !(document.get("plugins") instanceof List<?> entries)) {
            throw new IllegalArgumentException("Expected a Marketplace catalog with a plugins list");
        }
        final var defaultGroup = text(document, "groupId");
        final var variants = new ArrayList<Variant>();
        for (final var entry : entries) {
            if (!(entry instanceof Map<?, ?> plugin)) {
                throw new IllegalArgumentException("Expected a Marketplace plugin mapping");
            }
            final var exclusiveGroup = text(plugin, "exclusiveGroup");
            if (exclusiveGroup == null) {
                continue;
            }
            final var group = text(plugin, "groupId");
            final var groupId = group == null ? defaultGroup : group;
            final var artifactId = text(plugin, "artifactId");
            if (groupId == null || artifactId == null) {
                throw new IllegalArgumentException(
                        "Missing groupId or artifactId for exclusive group " + exclusiveGroup);
            }
            final var installPath = text(plugin, "installPath");
            variants.add(new Variant(
                    groupId, artifactId, exclusiveGroup, installPath == null ? null : relativePath(root, installPath)));
        }
        return variants;
    }

    private static String text(final Map<?, ?> map, final String key) {
        final var value = map.get(key);
        if (value == null || value instanceof String text && text.isBlank()) {
            return null;
        }
        if (value instanceof String text) {
            return text.strip();
        }
        throw new IllegalArgumentException("Expected a string for " + key);
    }

    private static Path relativePath(final Path root, final String installPath) {
        final var path = root.getFileSystem().getPath(installPath).normalize();
        if (path.getRoot() != null || path.startsWith("..") || path.toString().isEmpty()) {
            throw new InvalidPathException(installPath, "Expected a path below the Hop distribution root");
        }
        return path;
    }

    private static IOException conflict(final Variant variant, final String other) {
        return new IOException("Marketplace plugin " + variant.ga() + " is mutually exclusive with " + other
                + " (exclusive group " + variant.exclusiveGroup() + ")");
    }

    private record Variant(String groupId, String artifactId, String exclusiveGroup, Path installPath) {
        private String ga() {
            return groupId + ':' + artifactId;
        }

        private boolean conflictsWith(final Variant other) {
            return exclusiveGroup.equalsIgnoreCase(other.exclusiveGroup)
                    && !(groupId.equals(other.groupId) && artifactId.equals(other.artifactId));
        }
    }
}
