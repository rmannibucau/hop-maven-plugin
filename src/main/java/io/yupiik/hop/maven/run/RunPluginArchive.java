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

import io.yupiik.hop.maven.distribution.PluginArchive;
import io.yupiik.hop.maven.resolve.Coordinates;
import java.io.IOException;
import java.nio.file.Path;

/** Stages plugin ZIPs for the run layout without loading their classes. */
public final class RunPluginArchive {
    private static final Path CORE = Path.of("lib", "core");
    private static final Path JDBC = Path.of("lib", "jdbc");

    /** Stages plugin files and dependencies; callers can scan {@code lib/core} for shared JARs. */
    public void install(Path source, Path stagingRoot, Coordinates coordinates) throws IOException {
        PluginArchive.installMapped(source, stagingRoot, coordinates, RunPluginArchive::runtimePath);
    }

    private static Path runtimePath(Path path) {
        if (path.getNameCount() > 1 && path.startsWith("plugins")) {
            return Path.of("lib").resolve(path);
        }
        if (path.getNameCount() > 2
                && (path.startsWith(CORE) || path.startsWith(JDBC))
                && path.getFileName().toString().endsWith(".jar")) {
            return path;
        }
        return null;
    }
}
