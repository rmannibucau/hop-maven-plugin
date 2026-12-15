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
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.yupiik.hop.maven.resolve.ArtifactResolver;
import io.yupiik.hop.maven.resolve.Coordinates;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import javax.xml.xpath.XPathFactory;
import org.apache.hop.core.Const;
import org.apache.maven.repository.internal.MavenRepositorySystemUtils;
import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.RepositorySystemSession;
import org.eclipse.aether.connector.basic.BasicRepositoryConnectorFactory;
import org.eclipse.aether.repository.LocalRepository;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.aether.spi.connector.RepositoryConnectorFactory;
import org.eclipse.aether.spi.connector.transport.AbstractTransporter;
import org.eclipse.aether.spi.connector.transport.GetTask;
import org.eclipse.aether.spi.connector.transport.PeekTask;
import org.eclipse.aether.spi.connector.transport.PutTask;
import org.eclipse.aether.spi.connector.transport.Transporter;
import org.eclipse.aether.spi.connector.transport.TransporterFactory;
import org.eclipse.aether.transfer.NoTransporterException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.xml.sax.InputSource;

@EnabledIfSystemProperty(named = "hop.build-run.smoke", matches = "true")
@EnabledOnOs({OS.LINUX, OS.MAC})
class RunBuilderTest {
    private static final String CENTRAL = "https://repo.maven.apache.org/maven2/";
    private static final String PIPELINE = "flow files/generate rows.hpl";
    private static final String WORKFLOW = "flow files/mark success.hwf";

    @TempDir
    Path tmp;

    @Test
    void runsTheBundledHopVersion() throws Exception {
        // Same default as BuildRunMojo; RunBuilder.Request itself always takes a concrete version.
        smoke(Const.getHopVersion());
    }

    @Test
    void runsAnOlderHopVersion() throws Exception {
        smoke("2.17.0");
    }

    @Test
    void keepsUiAndSwtWithoutDesktopDependencies() throws Exception {
        final var version = "2.20.0";
        final var output = tmp.resolve("ui-compatibility-bundle");
        try (var client =
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build()) {
            new RunBuilder(resolver(client), new RunPluginArchive(), new RunLauncher(), new RunOutput(), ignored -> {})
                    .build(new RunBuilder.Request(
                            output,
                            version,
                            null,
                            List.of(),
                            List.of(Coordinates.of("org.apache.hop:hop-ui:" + version)),
                            List.of(),
                            List.of(),
                            Map.of(),
                            Map.of(),
                            null,
                            defaultCoreExclusions()));
        }
        final var classpath = Files.readAllLines(output.resolve("bin/classpath"));
        assertTrue(classpath.contains("lib/core/hop-ui-" + version + ".jar"), classpath::toString);
        for (final var kept : List.of("org.eclipse.swt.", "jetty-util-")) {
            assertTrue(classpath.stream().anyMatch(entry -> entry.startsWith("lib/core/" + kept)), classpath::toString);
        }
        for (final var removed : List.of("jediterm-", "pty4j-", "kotlin-stdlib-", "jna-", "xmlgraphics-commons-")) {
            assertFalse(
                    classpath.stream().anyMatch(entry -> entry.startsWith("lib/core/" + removed)), classpath::toString);
        }
    }

    private List<String> defaultCoreExclusions() throws Exception {
        try (var descriptor = getClass().getResourceAsStream("/META-INF/maven/plugin.xml")) {
            final var selectors = XPathFactory.newInstance()
                    .newXPath()
                    .evaluate(
                            "/plugin/mojos/mojo[goal='build-run']/configuration/coreExclusions/@default-value",
                            new InputSource(descriptor));
            assertFalse(selectors.isBlank(), "Missing build-run coreExclusions default in the Maven descriptor");
            return List.of(selectors.split(","));
        }
    }

    private void smoke(final String version) throws Exception {
        final var caller = Files.createDirectory(tmp.resolve("caller directory"));
        Files.createDirectory(caller.resolve("flow files"));
        final var pipeline = Files.writeString(caller.resolve(PIPELINE), """
                <pipeline>
                  <info><name>Smoke pipeline</name><pipeline_type>Normal</pipeline_type></info>
                  <order>
                    <hop><from>Generate rows</from><to>Consume rows</to><enabled>Y</enabled></hop>
                  </order>
                  <transform>
                    <name>Generate rows</name><type>RowGenerator</type><copies>1</copies>
                    <fields/><limit>3</limit><never_ending>N</never_ending>
                  </transform>
                  <transform><name>Consume rows</name><type>Dummy</type><copies>1</copies></transform>
                </pipeline>
                """);
        final var workflow = Files.writeString(caller.resolve(WORKFLOW), """
                <workflow>
                  <name>Smoke workflow</name>
                  <actions>
                    <action><name>Start</name><type>SPECIAL</type></action>
                    <action><name>Mark success</name><type>SUCCESS</type></action>
                  </actions>
                  <hops>
                    <hop>
                      <from>Start</from><to>Mark success</to>
                      <enabled>Y</enabled><evaluation>Y</evaluation><unconditional>Y</unconditional>
                    </hop>
                  </hops>
                </workflow>
                """);

        final var output = tmp.resolve("build-output");
        try (var client =
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build()) {
            new RunBuilder(resolver(client), new RunPluginArchive(), new RunLauncher(), new RunOutput(), ignored -> {})
                    .build(new RunBuilder.Request(
                            output,
                            version,
                            null,
                            List.of(),
                            List.of(),
                            List.of(),
                            List.of(pipeline, workflow),
                            Map.of(),
                            Map.of(),
                            null,
                            defaultCoreExclusions()));
        }
        final var relocated = Files.move(output, tmp.resolve("relocated Hop " + version));
        final var launcher = relocated.resolve("bin/launch.sh");
        assertTrue(Files.isExecutable(launcher), launcher::toString);
        assertTrue(Files.isRegularFile(relocated.resolve("conf/hop-config.json")));
        assertBundle(relocated, version);

        final var path = launcherTools();
        // The input and log paths are relative to the caller, not to the relocated bundle.
        final var pipelineOutput =
                launch(launcher, caller, path, 0, "-f", PIPELINE, "-r", "local", "-lf", "rows run.log");
        final var pipelineLog = caller.resolve("rows run.log");
        assertTrue(Files.isRegularFile(pipelineLog), pipelineOutput);
        assertTrue(
                Files.readString(pipelineLog)
                        .lines()
                        .anyMatch(line ->
                                line.contains("Generate rows.0") && line.contains("W=3") && line.contains("E=0")),
                pipelineOutput);
        assertFalse(Files.exists(relocated.resolve("rows run.log")));

        final var workflowOutput = launch(launcher, caller, path, 0, "-f", WORKFLOW, "-r", "local");
        assertTrue(workflowOutput.contains("Starting action [Mark success]"), workflowOutput);
        assertTrue(workflowOutput.contains("Workflow execution finished"), workflowOutput);

        final var failureOutput = launch(launcher, caller, path, 1, "-f", "missing pipeline.hpl", "-r", "local");
        assertTrue(failureOutput.contains("missing pipeline.hpl"), failureOutput);
    }

    private static void assertBundle(final Path bundle, final String version) throws IOException {
        final var classpath = Files.readAllLines(bundle.resolve("bin/classpath"));
        assertTrue(classpath.contains("lib/core/hop-core-" + version + ".jar"), classpath::toString);
        assertTrue(classpath.contains("lib/core/hop-engine-" + version + ".jar"), classpath::toString);
        if ("2.20.0".equals(version)) {
            assertTrue(classpath.stream().anyMatch(entry -> entry.startsWith("lib/core/jetty-util-")));
            assertFalse(
                    classpath.stream()
                            .anyMatch(entry -> entry.matches("lib/core/(grpc-|jersey-|hk2-|jetty-(?!util-)).*")),
                    classpath::toString);
            assertFalse(
                    classpath.stream()
                            .anyMatch(
                                    entry -> entry.matches(
                                            "lib/core/(batik-|xml-apis-ext-|commonmark-|commons-vfs2-jackrabbit|jackrabbit-|maven-|picocli-codegen-|rhino-|jakarta\\.xml\\.ws-api-).*")),
                    classpath::toString);
            for (final var kept : List.of(
                    "picocli",
                    "commons-compress",
                    "snappy-java",
                    "httpclient5",
                    "webservices-api",
                    "jakarta.xml.soap-api")) {
                assertTrue(
                        classpath.stream().anyMatch(entry -> entry.startsWith("lib/core/" + kept + "-")),
                        classpath::toString);
            }
        }
        for (final var entry : classpath) {
            assertTrue(entry.startsWith("lib/core/") && Files.isRegularFile(bundle.resolve(entry)), entry);
        }
        try (var tree = Files.walk(bundle.resolve("lib/plugins"))) {
            final var plugins = tree.filter(Files::isRegularFile)
                    .map(path -> path.getFileName().toString())
                    .toList();
            assertTrue(plugins.contains("hop-transform-rowgenerator-" + version + ".jar"), plugins::toString);
            assertTrue(plugins.contains("hop-action-success-" + version + ".jar"), plugins::toString);
        }
        try (var tree = Files.walk(bundle)) {
            final var unexpected = tree.filter(Files::isRegularFile)
                    .map(path -> path.getFileName().toString())
                    .filter(name -> name.endsWith(".zip")
                            || name.startsWith("hop-ui")
                            || name.startsWith("hop-gui")
                            || name.contains("swt")
                            || name.equals("mvn")
                            || name.equals("mvn.cmd"))
                    .toList();
            assertTrue(unexpected.isEmpty(), unexpected::toString);
        }
    }

    private Path launcherTools() throws IOException {
        // Only expose the utilities needed by launch.sh, not Maven or zip/unzip.
        final var tools = Files.createDirectory(tmp.resolve("launcher tools"));
        for (final var tool : List.of("bash", "dirname", "uname")) {
            final var executable = Arrays.stream(System.getenv("PATH").split(Pattern.quote(File.pathSeparator)))
                    .map(dir -> Path.of(dir, tool).toAbsolutePath())
                    .filter(path -> Files.isRegularFile(path) && Files.isExecutable(path))
                    .findFirst()
                    .orElseThrow(() -> new IOException("Required launcher tool not found: " + tool));
            Files.createSymbolicLink(tools.resolve(tool), executable);
        }
        return tools;
    }

    private static String launch(
            final Path launcher, final Path caller, final Path path, final int expectedExit, final String... args)
            throws Exception {
        final var command = new String[args.length + 1];
        command[0] = launcher.toString();
        System.arraycopy(args, 0, command, 1, args.length);
        final var log = caller.resolve("launcher.log");
        final var builder = new ProcessBuilder(command)
                .directory(caller.toFile())
                .redirectErrorStream(true)
                .redirectOutput(log.toFile());
        final var env = builder.environment();
        env.keySet()
                .removeIf(key -> key.startsWith("HOP_")
                        || List.of(
                                        "DISPLAY",
                                        "WAYLAND_DISPLAY",
                                        "CLASSPATH",
                                        "JAVA_TOOL_OPTIONS",
                                        "_JAVA_OPTIONS",
                                        "JDK_JAVA_OPTIONS",
                                        "BASH_ENV")
                                .contains(key));
        env.put("PATH", path.toString());
        env.put("HOP_JAVA_HOME", System.getProperty("java.home"));
        env.put("HOP_OPTIONS", "-Duser.language=en -Duser.country=US");
        final var process = builder.start();
        try {
            assertTrue(process.waitFor(60, TimeUnit.SECONDS), () -> "HopRun timed out: " + List.of(command));
            final var output = Files.readString(log);
            assertEquals(expectedExit, process.exitValue(), output);
            return output;
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
            }
        }
    }

    private ArtifactResolver resolver(final HttpClient client) {
        final var locator = MavenRepositorySystemUtils.newServiceLocator();
        locator.addService(RepositoryConnectorFactory.class, BasicRepositoryConnectorFactory.class);
        locator.setServices(TransporterFactory.class, new CentralTransporterFactory(client));
        final var system = locator.getService(RepositorySystem.class);
        final var session = MavenRepositorySystemUtils.newSession().setIgnoreArtifactDescriptorRepositories(true);
        session.setSystemProperty("java.version", System.getProperty("java.version"));
        session.setSystemProperty("java.home", System.getProperty("java.home"));
        session.setLocalRepositoryManager(system.newLocalRepositoryManager(
                session, new LocalRepository(tmp.resolve("local").toFile())));
        return new ArtifactResolver(
                system, session, List.of(new RemoteRepository.Builder("central", "default", CENTRAL).build()));
    }

    // The test POM supplies only Resolver's file transport. Use the JDK for read-only Central access.
    private static final class CentralTransporterFactory implements TransporterFactory {
        private final HttpClient client;

        private CentralTransporterFactory(final HttpClient client) {
            this.client = client;
        }

        @Override
        public Transporter newInstance(final RepositorySystemSession session, final RemoteRepository repository)
                throws NoTransporterException {
            if (!CENTRAL.equals(repository.getUrl())) {
                throw new NoTransporterException(repository);
            }
            return new AbstractTransporter() {
                @Override
                public int classify(final Throwable error) {
                    return error instanceof FileNotFoundException ? ERROR_NOT_FOUND : ERROR_OTHER;
                }

                @Override
                protected void implPeek(final PeekTask task) throws Exception {
                    final var response =
                            client.send(request(task.getLocation(), "HEAD"), HttpResponse.BodyHandlers.discarding());
                    checkStatus(response);
                }

                @Override
                protected void implGet(final GetTask task) throws Exception {
                    final var response =
                            client.send(request(task.getLocation(), "GET"), HttpResponse.BodyHandlers.ofInputStream());
                    try (var body = response.body()) {
                        checkStatus(response);
                        utilGet(
                                task,
                                body,
                                false,
                                response.headers()
                                        .firstValueAsLong("Content-Length")
                                        .orElse(-1),
                                false);
                    }
                }

                @Override
                protected void implPut(final PutTask task) {
                    throw new UnsupportedOperationException("Maven Central is read-only");
                }

                @Override
                protected void implClose() {
                    // The client is shared across transports and closed by the test.
                }
            };
        }

        @Override
        public float getPriority() {
            return 0;
        }

        private static HttpRequest request(final URI location, final String method) throws IOException {
            final var uri = URI.create(CENTRAL).resolve(location).normalize();
            if (!uri.toString().startsWith(CENTRAL)) {
                throw new IOException("Not a Maven Central URL: " + uri);
            }
            return HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(30))
                    .method(method, HttpRequest.BodyPublishers.noBody())
                    .build();
        }

        private static void checkStatus(final HttpResponse<?> response) throws IOException {
            switch (response.statusCode()) {
                case 200 -> {}
                case 404 -> throw new FileNotFoundException(response.uri().toString());
                default -> throw new IOException("HTTP " + response.statusCode() + " for " + response.uri());
            }
        }
    }
}
