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

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.Strictness;
import io.yupiik.hop.maven.resolve.Coordinates;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Installs archives without loading any of their classes. */
public final class PluginArchive {
    private static final String MANIFEST = "plugin-manifest.json";
    private static final Pattern FILE_SIZE = Pattern.compile("[0-9]+");
    private static final Pattern SHA_256 = Pattern.compile("[0-9a-fA-F]{64}");
    private static final Gson MANIFEST_JSON =
            new GsonBuilder().setStrictness(Strictness.LENIENT).create();

    private PluginArchive() {}

    /** @return false for an opaque ZIP that did not opt in to extraction. */
    static boolean install(Path source, Path root, Coordinates coordinates, String output, boolean inline)
            throws IOException {
        // Only a typed ZIP opts in automatically; JARs are opened only for explicit extraction.
        return install(
                source, root, coordinates, output, inline, "zip".equals(coordinates.type()), Function.identity());
    }

    /** Installs mapped ZIP files, validating any manifest even when the mapper returns null to omit a file. */
    public static void installMapped(Path source, Path root, Coordinates coordinates, Function<Path, Path> mapper)
            throws IOException {
        install(source, root, coordinates, null, true, true, mapper);
    }

    private static boolean install(
            Path source,
            Path root,
            Coordinates coordinates,
            String output,
            boolean inline,
            boolean detectManifest,
            Function<Path, Path> mapper)
            throws IOException {
        try (var zip = new ZipFile(source.toFile())) {
            var manifests = detectManifest
                    ? zip.stream()
                            .filter(e -> !e.isDirectory() && hasManifestName(e))
                            .toList()
                    : List.<ZipEntry>of();
            if (manifests.isEmpty() && !inline) {
                return false;
            }
            if (output != null) {
                throw new IOException("Cannot set ?output= for an extracted archive: " + coordinates);
            }
            if (manifests.size() > 1) {
                throw new IOException("Multiple " + MANIFEST + " entries in " + coordinates);
            }
            var entries = new LinkedHashMap<Path, ZipEntry>();
            var all = new HashSet<Path>();
            for (var entry : zip.stream().toList()) {
                var name = entry.getName().replace('\\', '/');
                while (name.startsWith("./")) {
                    name = name.substring(2);
                }

                if (name.isEmpty() && entry.isDirectory()) {
                    continue;
                }
                var path = relative(entry.isDirectory() ? name.substring(0, name.length() - 1) : name);
                if (!all.add(path)) {
                    throw new IOException("Duplicate archive entry: " + path);
                }
                if (!entry.isDirectory()) {
                    entries.put(path, entry);
                }
            }
            var checkedDirectories = new HashSet<Path>();
            for (var path : all) {
                for (var parent = path.getParent();
                        parent != null && checkedDirectories.add(parent);
                        parent = parent.getParent()) {
                    if (entries.containsKey(parent)) {
                        throw new IOException("Archive file is also a parent directory: " + parent);
                    }
                }
            }
            var checks = manifests.isEmpty()
                    ? Map.<Path, FileCheck>of()
                    : manifest(zip, manifests.getFirst(), coordinates, entries);
            extract(zip, root.toAbsolutePath().normalize(), entries, checks, mapper);
            return true;
        } catch (IOException e) {
            throw new IOException("Cannot install " + coordinates + ": " + e.getMessage(), e);
        }
    }

    private static boolean hasManifestName(ZipEntry entry) {
        var name = entry.getName().replace('\\', '/');
        return name.substring(name.lastIndexOf('/') + 1).equals(MANIFEST);
    }

    private static Map<Path, FileCheck> manifest(
            ZipFile zip, ZipEntry entry, Coordinates coordinates, Map<Path, ZipEntry> entries) throws IOException {
        try (var reader = new InputStreamReader(zip.getInputStream(entry), StandardCharsets.UTF_8)) {
            var json = MANIFEST_JSON.fromJson(reader, JsonObject.class);
            if (json == null
                    || !"hop-plugin-manifest/1".equals(string(json, "schema"))
                    || !"PLUGIN".equals(string(json, "kind"))
                    || !coordinates.groupId().equals(string(json, "groupId"))
                    || !coordinates.artifactId().equals(string(json, "artifactId"))
                    || !coordinates.version().equals(string(json, "version"))) {
                throw new IOException("Unsupported plugin manifest or artifact identity mismatch");
            }
            var folder = relative(string(json, "folder"));
            var manifestPath = folder.resolve(MANIFEST);
            var manifestEntry = entries.get(manifestPath);
            if (!folder.startsWith("plugins")
                    || folder.getNameCount() < 3
                    || manifestEntry == null
                    || !entry.getName().equals(manifestEntry.getName())) {
                throw new IOException("Plugin manifest is not at its declared plugin folder: " + manifestPath);
            }
            if (json.has("manifestPath") && !manifestPath.equals(relative(string(json, "manifestPath")))) {
                throw new IOException("Incorrect manifestPath in plugin manifest");
            }
            var checks = new LinkedHashMap<Path, FileCheck>();
            for (var element : json.getAsJsonArray("files")) {
                var file = element.getAsJsonObject();
                var path = relative(string(file, "path"));
                var size = file.getAsJsonPrimitive("size");
                if (!size.isNumber() || !FILE_SIZE.matcher(size.getAsString()).matches()) {
                    throw new IOException("Invalid manifest size for " + path);
                }
                var hash = string(file, "sha256");
                if (!SHA_256.matcher(hash).matches()
                        || path.equals(manifestPath)
                        || checks.putIfAbsent(path, new FileCheck(Long.parseLong(size.getAsString()), hash)) != null) {
                    throw new IOException("Invalid or duplicate manifest file: " + path);
                }
            }
            if (entries.size() != checks.size() + 1 || !entries.keySet().containsAll(checks.keySet())) {
                throw new IOException("Archive payload does not match the manifest file list");
            }
            return checks;
        } catch (RuntimeException e) {
            throw new IOException("Invalid " + MANIFEST, e);
        }
    }

    private static String string(JsonObject json, String key) throws IOException {
        var value = json.get(key);
        if (value == null
                || !value.isJsonPrimitive()
                || !value.getAsJsonPrimitive().isString()) {
            throw new IOException("Missing or invalid manifest field: " + key);
        }
        return value.getAsString();
    }

    private static void extract(
            ZipFile zip,
            Path root,
            Map<Path, ZipEntry> entries,
            Map<Path, FileCheck> checks,
            Function<Path, Path> mapper)
            throws IOException {
        // Stage outside the distro: a malformed archive must not leave a partial install behind.
        try (var stage = new Staging(root)) {
            var destinations = new LinkedHashSet<Path>();
            for (var item : entries.entrySet()) {
                var path = item.getKey();
                var target = mapper.apply(path);
                Path staged = null;
                if (target != null) {
                    target = relative(target.toString());
                    if (!destinations.add(target)) {
                        throw new IOException("Duplicate plugin output path: " + target);
                    }
                    staged = stage.path.resolve(target);
                    Files.createDirectories(staged.getParent());
                }
                stageEntry(zip, item.getValue(), path, checks.get(path), staged);
                if (target != null) {
                    checkDestination(root, target, staged);
                }
            }
            for (var path : destinations) {
                copy(root, path, stage.path.resolve(path));
                if (path.toString().endsWith(".sh")) {
                    root.resolve(path).toFile().setExecutable(true, false);
                }
            }
        }
    }

    static Path relative(String raw) throws IOException {
        var name = raw.replace('\\', '/');
        if (name.isBlank()
                || name.contains(":")
                || name.startsWith("/")
                || java.util.Arrays.stream(name.split("/", -1))
                        .anyMatch(p -> p.isEmpty() || p.equals(".") || p.equals(".."))) {
            throw new IOException("Unsafe distribution-relative path: " + raw);
        }
        try {
            return Path.of(name);
        } catch (InvalidPathException e) {
            throw new IOException("Invalid path: " + raw, e);
        }
    }

    private static void stageEntry(ZipFile zip, ZipEntry entry, Path path, FileCheck check, Path staged)
            throws IOException {
        if (check == null) {
            if (staged != null) {
                try (var in = zip.getInputStream(entry)) {
                    Files.copy(in, staged);
                }
            }
            return;
        }
        var digest = sha256();
        try (var in = new DigestInputStream(zip.getInputStream(entry), digest);
                var out = staged == null
                        ? OutputStream.nullOutputStream()
                        : Files.newOutputStream(staged, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            // Manifested files may not expand beyond their declared size.
            var remaining = check.size();
            var buffer = new byte[8192];
            while (remaining > 0) {
                var read = in.read(buffer, 0, (int) Math.min(remaining, buffer.length));
                if (read < 0) {
                    break;
                }
                out.write(buffer, 0, read);
                remaining -= read;
            }
            if (remaining != 0
                    || in.read() != -1
                    || !check.sha256().equalsIgnoreCase(HexFormat.of().formatHex(digest.digest()))) {
                throw new IOException("Size or SHA-256 mismatch for " + path);
            }
        }
    }

    static Path checkDestination(Path root, Path path, Path source) throws IOException {
        var dest = root.resolve(path);
        // Check the distro root, its existing ancestors, and every component below it.
        var absolute = dest.toAbsolutePath().normalize();
        checkDirectories(absolute.getParent());
        if (Files.isSymbolicLink(absolute)) {
            throw new IOException("Symbolic link in plugin output path: " + absolute);
        }
        if (Files.exists(dest, LinkOption.NOFOLLOW_LINKS)
                && (!Files.isRegularFile(dest) || Files.mismatch(source, dest) != -1)) {
            throw new IOException("Plugin file conflicts with existing distribution file: " + path);
        }
        return dest;
    }

    private static void checkDirectories(Path directory) throws IOException {
        for (var part = directory; part != null; part = part.getParent()) {
            if (Files.isSymbolicLink(part)) {
                throw new IOException("Symbolic link in plugin output path: " + part);
            }
            if (Files.exists(part) && !Files.isDirectory(part)) {
                throw new IOException("Not a directory in plugin output path: " + part);
            }
        }
    }

    static void copy(Path root, Path path, Path source) throws IOException {
        var dest = checkDestination(root, path, source);
        if (Files.notExists(dest)) {
            Files.createDirectories(dest.getParent());
            Files.copy(source, dest);
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private record FileCheck(long size, String sha256) {}

    private static final class Staging implements AutoCloseable {
        private final Path path;

        private Staging(Path root) throws IOException {
            var parent = root.getParent() == null ? root : root.getParent();
            checkDirectories(parent);
            Files.createDirectories(parent);
            path = Files.createTempDirectory(parent, "hop-plugin-");
        }

        @Override
        public void close() throws IOException {
            try (var paths = Files.walk(path)) {
                for (var file : paths.sorted(Comparator.reverseOrder()).toList()) {
                    Files.delete(file);
                }
            }
        }
    }
}
