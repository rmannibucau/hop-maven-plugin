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

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.COPY_ATTRIBUTES;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

public final class RunOutput {
    private static final String MANIFEST = ".hop-build-run.files";
    private static final String HEADER = "hop-build-run.files v1 sha256";
    private static final List<String> ROOTS = List.of("bin", "lib", "conf");

    /**
     * Publishes a complete staging tree without taking ownership of any output directories.
     * The caller must prevent concurrent changes to the trees and is responsible for staging cleanup.
     */
    public void publish(final Path staging, final Path output) throws IOException {
        final var source = staging.toAbsolutePath().normalize();
        final var target = output.toAbsolutePath().normalize();
        if (source.startsWith(target) || target.startsWith(source)) {
            throw new IOException("Staging and output must not overlap: " + source + " and " + target);
        }
        if (!directoryExists(source)) {
            throw new NoSuchFileException(source.toString());
        }
        directoryExists(target);

        final var manifest = target.resolve(MANIFEST);
        final var previous = readManifest(manifest);
        final var next = stagedFiles(source);
        final var existing = new HashSet<String>();
        for (final var entry : previous.entrySet()) {
            final var file = target.resolve(entry.getKey());
            if (directoryExists(file.getParent()) && regularFileExists(file)) {
                if (!entry.getValue().equals(sha256(file))) {
                    throw new IOException("Modified run output file: " + file);
                }
                existing.add(entry.getKey());
            }
        }
        for (final var name : next.keySet()) {
            final var file = target.resolve(name);
            if (directoryExists(file.getParent()) && regularFileExists(file) && !existing.contains(name)) {
                throw new IOException("Foreign file conflicts with run output: " + file);
            }
        }

        // Only mutate the target after all ownership and path checks have passed.
        Files.createDirectories(target);
        for (final var name : next.keySet()) {
            final var file = target.resolve(name);
            Files.createDirectories(file.getParent());
            if (existing.contains(name)) {
                Files.copy(source.resolve(name), file, NOFOLLOW_LINKS, COPY_ATTRIBUTES, REPLACE_EXISTING);
            } else {
                Files.copy(source.resolve(name), file, NOFOLLOW_LINKS, COPY_ATTRIBUTES);
            }
        }
        for (final var name : existing) {
            if (!next.containsKey(name)) {
                Files.delete(target.resolve(name));
            }
        }
        writeManifest(manifest, next);
    }

    private static Map<String, String> stagedFiles(final Path source) throws IOException {
        final var files = new TreeMap<String, String>();
        for (final var root : ROOTS) {
            final var directory = source.resolve(root);
            if (directoryExists(directory)) {
                Files.walkFileTree(directory, new SimpleFileVisitor<>() {
                    @Override
                    public FileVisitResult visitFile(final Path file, final BasicFileAttributes attrs)
                            throws IOException {
                        if (!attrs.isRegularFile()) {
                            throw new IOException("Expected a regular staging file: " + file);
                        }
                        final var name = portableName(source.relativize(file));
                        validateName(source, name);
                        files.put(name, sha256(file));
                        return FileVisitResult.CONTINUE;
                    }
                });
            }
        }
        return files;
    }

    private static Map<String, String> readManifest(final Path manifest) throws IOException {
        final var files = new TreeMap<String, String>();
        if (!regularFileExists(manifest)) {
            return files;
        }
        final var lines = Files.readAllLines(manifest);
        if (lines.isEmpty() || !HEADER.equals(lines.getFirst())) {
            throw new IOException("Unrecognized run output manifest: " + manifest);
        }
        for (final var line : lines.subList(1, lines.size())) {
            final int separator = line.indexOf('\t');
            if (separator != 64 || !line.substring(0, separator).matches("[0-9a-f]{64}")) {
                throw new IOException("Invalid entry in run output manifest: " + manifest);
            }
            final var name = line.substring(separator + 1);
            validateName(manifest.getParent(), name);
            if (files.putIfAbsent(name, line.substring(0, separator)) != null) {
                throw new IOException("Duplicate path in run output manifest: " + name);
            }
        }
        return files;
    }

    private static void writeManifest(final Path manifest, final Map<String, String> files) throws IOException {
        final var lines = new ArrayList<String>();
        lines.add(HEADER);
        files.forEach((name, hash) -> lines.add(hash + '\t' + name));
        final var temp = Files.createTempFile(manifest.getParent(), MANIFEST, ".tmp");
        try {
            Files.write(temp, lines);
            Files.move(temp, manifest, REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private static void validateName(final Path root, final String name) throws IOException {
        try {
            final var path = root.getFileSystem().getPath(name);
            if (!path.isAbsolute()
                    && path.getRoot() == null
                    && path.getNameCount() > 1
                    && ROOTS.contains(path.getName(0).toString())
                    && path.equals(path.normalize())
                    && name.equals(portableName(path))
                    && name.indexOf('\\') < 0
                    && name.indexOf('\t') < 0
                    && name.indexOf('\r') < 0
                    && name.indexOf('\n') < 0) {
                return;
            }
        } catch (final InvalidPathException e) {
            throw new IOException("Invalid run output path: " + name, e);
        }
        throw new IOException("Invalid run output path: " + name);
    }

    private static String portableName(final Path path) {
        return path.toString().replace(path.getFileSystem().getSeparator(), "/");
    }

    private static boolean directoryExists(final Path path) throws IOException {
        if (path.getParent() != null && !directoryExists(path.getParent())) {
            return false;
        }
        try {
            if (!Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW_LINKS)
                    .isDirectory()) {
                throw new IOException("Expected a directory (not a symlink or file): " + path);
            }
            return true;
        } catch (final NoSuchFileException e) {
            return false;
        }
    }

    private static boolean regularFileExists(final Path path) throws IOException {
        try {
            if (!Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW_LINKS)
                    .isRegularFile()) {
                throw new IOException("Expected a regular file (not a symlink or directory): " + path);
            }
            return true;
        } catch (final NoSuchFileException e) {
            return false;
        }
    }

    private static String sha256(final Path path) throws IOException {
        final MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (final NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        try (final var in = new DigestInputStream(Files.newInputStream(path, NOFOLLOW_LINKS), digest)) {
            in.transferTo(OutputStream.nullOutputStream());
        }
        return HexFormat.of().formatHex(digest.digest());
    }
}
