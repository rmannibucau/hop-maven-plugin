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

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.yupiik.hop.maven.resolve.Coordinates;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.apache.maven.model.Build;
import org.apache.maven.model.Model;
import org.apache.maven.project.MavenProject;
import org.apache.maven.repository.internal.MavenRepositorySystemUtils;
import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.connector.basic.BasicRepositoryConnectorFactory;
import org.eclipse.aether.repository.LocalRepository;
import org.eclipse.aether.spi.connector.RepositoryConnectorFactory;
import org.eclipse.aether.spi.connector.transport.TransporterFactory;
import org.eclipse.aether.transport.file.FileTransporterFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BuildMojoLocalDistributionTest {

    @TempDir
    Path tmp;

    @Test
    void buildUnpacksLocalZipFromVersionUrl() throws Exception {
        final var zip = tmp.resolve("Apache Hop.zip");
        try (final var out = new ZipOutputStream(Files.newOutputStream(zip))) {
            out.putNextEntry(new ZipEntry("hop/config/hop-config.json"));
            out.write("{}".getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }

        final var mojo = new BuildMojo();
        mojo.versionUrl = zip.toUri().toString();
        mojo.workdir = tmp.resolve("work").toFile();
        mojo.skipRootFolderOnUnzip = true;
        mojo.cacheDistribution = true;
        configureResolver(mojo);

        mojo.execute();

        assertEquals("{}", Files.readString(tmp.resolve("work/hop/config/hop-config.json")));
    }

    @Test
    void runUsesLocalVersionUrlOnlyWithoutExplicitCoordinateOrBuiltProjectZip() throws Exception {
        final var localZip = Files.createFile(tmp.resolve("local.zip"));
        final var buildDir = Files.createDirectory(tmp.resolve("target"));
        final var build = new Build();
        build.setDirectory(buildDir.toString());
        build.setFinalName("built");
        final var model = new Model();
        model.setBuild(build);

        final var mojo = new RunMojo();
        mojo.project = new MavenProject(model);
        mojo.versionUrl = localZip.toUri().toString();
        assertEquals(localZip, mojo.resolveDistributionZip(buildDir));

        final var projectZip = Files.createFile(buildDir.resolve("built.zip"));
        assertEquals(projectZip, mojo.resolveDistributionZip(buildDir));

        configureResolver(mojo);
        final var explicit = Coordinates.of("test:explicit:zip:1.0.0");
        final var resolver = mojo.newResolver();
        resolver.install(explicit, Files.createFile(tmp.resolve("explicit.zip")));
        mojo.distribution = explicit.coordinates();
        assertEquals(resolver.resolveLocalOnly(explicit), mojo.resolveDistributionZip(buildDir));
    }

    private void configureResolver(final BuildMojo mojo) {
        final var locator = MavenRepositorySystemUtils.newServiceLocator();
        locator.addService(RepositoryConnectorFactory.class, BasicRepositoryConnectorFactory.class);
        locator.addService(TransporterFactory.class, FileTransporterFactory.class);
        final var system = locator.getService(RepositorySystem.class);
        final var session = MavenRepositorySystemUtils.newSession();
        session.setLocalRepositoryManager(system.newLocalRepositoryManager(
                session, new LocalRepository(tmp.resolve("repo").toFile())));
        mojo.repositorySystem = system;
        mojo.repositorySystemSession = session;
    }
}
