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

import io.yupiik.hop.maven.resolve.ArtifactResolver;
import java.io.File;
import java.nio.file.Path;
import javax.inject.Inject;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.project.MavenProject;
import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.RepositorySystemSession;

/** Maven project and artifact resolution shared by Hop goals. */
public abstract class BaseHopConfigurationMojo extends AbstractMojo {
    /**
     * The current Maven project (used to resolve defaults and provide the build output directory).
     */
    @Parameter(defaultValue = "${project}", readonly = true, required = true)
    protected MavenProject project;

    /**
     * The repository system session configured by Maven.
     */
    @Parameter(defaultValue = "${repositorySystemSession}", readonly = true)
    protected RepositorySystemSession repositorySystemSession;

    /**
     * The resolver entry point, injected by Maven.
     */
    @Inject
    protected RepositorySystem repositorySystem;

    protected ArtifactResolver newResolver() {
        return new ArtifactResolver(
                repositorySystem,
                repositorySystemSession,
                project == null ? null : project.getRemoteProjectRepositories());
    }

    protected Path toPath(final File file, final String name) throws MojoExecutionException {
        if (file == null) {
            throw new MojoExecutionException("Parameter '" + name + "' must be set");
        }
        return file.toPath().toAbsolutePath().normalize();
    }
}
