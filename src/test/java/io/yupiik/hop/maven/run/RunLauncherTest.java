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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

class RunLauncherTest {
    private final RunLauncher launcher = new RunLauncher();

    @TempDir
    Path tmp;

    @Test
    void writesOrderedStageRelativeManifests() throws IOException {
        final var stage = tmp.resolve("stage");
        launcher.write(stage, List.of(Path.of("lib", "z driver.jar"), Path.of("lib", "a.jar")));

        assertEquals("lib/z driver.jar\nlib/a.jar\n", Files.readString(stage.resolve("bin/classpath")));
        assertEquals("org.apache.hop.run.HopRun\n", Files.readString(stage.resolve("bin/main-class")));
        assertThrows(IOException.class, () -> launcher.write(stage, List.of(tmp.resolve("absolute.jar"))));
        assertThrows(IOException.class, () -> launcher.write(stage, List.of(Path.of("..", "outside.jar"))));
    }

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void executesJavaInTheCallerDirectory() throws Exception {
        final var stage = tmp.resolve("staged runtime");
        final var caller = Files.createDirectory(tmp.resolve("caller")).toRealPath();
        final var javaHome = tmp.resolve("fake Java home");
        final var java = Files.createDirectories(javaHome.resolve("bin")).resolve("java");
        Files.writeString(java, """
                #!/usr/bin/env bash
                printf '%s\\n' "$$" "$PWD" "$@"
                exit 23
                """);
        assertTrue(java.toFile().setExecutable(true));
        launcher.write(stage, List.of(Path.of("lib", "z driver.jar"), Path.of("lib", "a.jar")));

        final var output = tmp.resolve("launch-output");
        final var command = new ProcessBuilder(stage.resolve("bin/launch.sh").toString(), "-f", "flow files/a.hpl")
                .directory(caller.toFile())
                .redirectErrorStream(true)
                .redirectOutput(output.toFile());
        final var env = command.environment();
        env.keySet().removeIf(key -> key.startsWith("HOP_"));
        env.put("HOP_JAVA_HOME", javaHome.toString());
        env.put("HOP_OPTIONS", "-Xmx512m -Dpattern=*");
        final var process = command.start();
        try {
            assertTrue(process.waitFor(10, TimeUnit.SECONDS));
            final var arguments = Files.readAllLines(output);
            assertEquals(23, process.exitValue(), arguments.toString());
            assertEquals(Long.toString(process.pid()), arguments.get(0), "Java must replace the launcher");
            assertEquals(caller.toString(), arguments.get(1));
            final var root = stage.toRealPath();
            assertTrue(arguments.contains("-Djava.awt.headless=true"));
            assertTrue(arguments.contains("-DHOP_PLATFORM_RUNTIME=Run"));
            assertTrue(arguments.contains("-DHOP_CONFIG_FOLDER=" + root.resolve("conf")));
            assertTrue(arguments.contains("-Dlog4j2.configurationFile=" + root.resolve("conf/log4j2.xml")));
            assertTrue(arguments.contains("-DHOP_SHARED_JDBC_FOLDERS=" + root.resolve("lib/jdbc")));
            assertTrue(arguments.contains("-DHOP_PLUGIN_BASE_FOLDERS=" + root.resolve("lib/plugins")));
            assertTrue(arguments.contains("--add-opens=java.base/java.lang=ALL-UNNAMED"));
            assertTrue(arguments.contains("-Xmx512m"));
            assertTrue(arguments.contains("-Dpattern=*"));
            assertEquals(
                    List.of(
                            "-classpath",
                            root.resolve("lib/z driver.jar") + ":" + root.resolve("lib/a.jar"),
                            "org.apache.hop.run.HopRun",
                            "-f",
                            "flow files/a.hpl"),
                    arguments.subList(arguments.size() - 5, arguments.size()));
        } finally {
            process.destroyForcibly();
        }
    }

    @Test
    void overlaysOnlyConfigAndKeepsUnchangedDefaults() throws IOException {
        final var stage = tmp.resolve("stage");
        final var config = stage.resolve("conf");
        launcher.configuration(stage, null);
        assertEquals("{}", Files.readString(config.resolve("hop-config.json")).trim());
        assertTrue(Files.readString(config.resolve("log4j2.xml")).contains("<Configuration>"));
        final var pipeline = "metadata/pipeline-run-configuration/local.json";
        final var workflow = "metadata/workflow-run-configuration/local.json";
        assertTrue(Files.readString(config.resolve(pipeline)).contains("\"Local\""));
        final var defaultWorkflow = Files.readString(config.resolve(workflow));
        assertTrue(defaultWorkflow.contains("\"Local\""));

        final var overlay = tmp.resolve("overlay");
        Files.createDirectories(overlay.resolve(pipeline).getParent());
        Files.createDirectories(overlay.resolve("empty"));
        Files.writeString(overlay.resolve(pipeline), "custom pipeline");
        Files.writeString(overlay.resolve("hop-config.json"), "{\"custom\": true}");
        launcher.configuration(stage, overlay);

        assertEquals("custom pipeline", Files.readString(config.resolve(pipeline)));
        assertEquals("{\"custom\": true}", Files.readString(config.resolve("hop-config.json")));
        assertEquals(defaultWorkflow, Files.readString(config.resolve(workflow)));
        assertTrue(Files.isDirectory(config.resolve("empty")));
        assertFalse(Files.exists(stage.resolve("empty")));
    }

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void rejectsOverlaySymlinks() throws IOException {
        final var stage = tmp.resolve("stage");
        final var overlay = Files.createDirectory(tmp.resolve("overlay"));
        final var outside = Files.writeString(tmp.resolve("outside"), "outside");
        final var link = Files.createSymbolicLink(overlay.resolve("linked-file"), outside);
        assertThrows(IOException.class, () -> launcher.configuration(stage, overlay));
        assertFalse(Files.exists(stage.resolve("conf/linked-file")));
        Files.delete(link);

        Files.createSymbolicLink(overlay.resolve("linked-folder"), stage);
        assertThrows(IOException.class, () -> launcher.configuration(stage, overlay));
        final var overlayLink = Files.createSymbolicLink(tmp.resolve("overlay-link"), overlay);
        assertThrows(IOException.class, () -> launcher.configuration(stage, overlayLink));
    }

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void rejectsSymlinksInTheDestination() throws IOException {
        final var stage = tmp.resolve("stage");
        final var config = Files.createDirectories(stage.resolve("conf"));
        final var outside = Files.createDirectory(tmp.resolve("outside"));
        final var file = Files.writeString(outside.resolve("hop-config.json"), "outside");
        final var link = Files.createSymbolicLink(config.resolve("hop-config.json"), file);
        assertThrows(IOException.class, () -> launcher.configuration(stage, null));
        assertEquals("outside", Files.readString(file));
        Files.delete(link);

        final var overlay = Files.createDirectories(tmp.resolve("overlay/extra"));
        Files.writeString(overlay.resolve("new"), "new");
        Files.createSymbolicLink(config.resolve("extra"), outside);
        assertThrows(IOException.class, () -> launcher.configuration(stage, overlay.getParent()));
        assertFalse(Files.exists(outside.resolve("new")));
    }
}
