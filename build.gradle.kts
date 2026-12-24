
/*
 *  Copyright (c) 2022 Microsoft Corporation
 *
 *  This program and the accompanying materials are made available under the
 *  terms of the Apache License, Version 2.0 which is available at
 *  https://www.apache.org/licenses/LICENSE-2.0
 *
 *  SPDX-License-Identifier: Apache-2.0
 *
 *  Contributors:
 *       Microsoft Corporation - initial implementation
 *
 */

// MODIFIED from upstream eclipse-edc (Apache-2.0) in this fork: the version is
// derived from the git tag and the autodoc/signing setup is adapted for a frozen
// copy. See the commit on branch freeze/v1.0.0-1. Upstream LICENSE and
// NOTICE.md apply unchanged.

plugins {
    `java-library`
    alias(libs.plugins.edc.build)
    alias(libs.plugins.autodoc) apply false
}

// The version comes from the git tag, never from a file. See gradle.properties.
// --match "v*" on purpose: only RELEASE tags yield a version; a descriptive
// tag must not become the version of an artifact.
val gitTag: String = providers.exec {
    commandLine("git", "describe", "--tags", "--exact-match", "--match", "v*")
    isIgnoreExitValue = true
}.standardOutput.asText.get().trim()

// From the tag to the Maven coordinate only the `v` is dropped. The tag is
// `v<upstream>-<n>` -- the upstream tag verbatim plus the revision of this fork --
// so the name says which upstream release this copy came from:
//
//   v1.0.0-RC1-1  ->  1.0.0-RC1-1        v1.0.0-RC1  ->  no version (upstream tag)
//
// THIS BLOCK IS DUPLICATED in Connector/build.gradle.kts; both must derive the
// same thing. Change one, change the other.
val grammar = Regex("""^v(.+-\d+)$""")
val releaseVersion: String = grammar.find(gitTag)?.groupValues?.get(1) ?: ""

// autodoc is released upstream on its own cycle: it does not follow the
// version of this frozen copy.
val autodocVersion: String by project

allprojects {
    apply(plugin = rootProject.libs.plugins.edc.build.get().pluginId)
    version = releaseVersion.ifEmpty { "0.0.0-UNTAGGED" }

    // In a release, the Connector artifacts we consume go to the release
    // version. The catalog declares its org.eclipse.edc entries with the `edc`
    // ref, and a TOML cannot carry a dynamic version.
    //
    // The filter is `requested.version == the catalog's`, not the group alone.
    // That leaves inter-subproject dependencies out by construction: they ask
    // for the project's own version, and forcing them sent Gradle looking for
    // them as published artifacts and broke the build.
    //
    // autodoc and the Runtime-Metamodel modules (runtime-metamodel, and since
    // 1.0.0 also boot, runtime-spi and junit-base, upstreamed in Connector
    // #6283) are excluded apart: they live in OTHER upstream repositories with
    // their own cycles, are not part of this frozen
    // copy, and do not exist under its version. Rewriting them makes the build
    // look for `runtime-metamodel:<our version>` and die before compiling.
    if (releaseVersion.isNotEmpty()) {
        val upstreamEdc = rootProject.libs.versions.edc.get()
        configurations.all {
            resolutionStrategy.eachDependency {
                if (requested.group == "org.eclipse.edc" &&
                    requested.version == upstreamEdc &&
                    !requested.name.startsWith("autodoc") &&
                    requested.name !in setOf("runtime-metamodel", "boot", "runtime-spi", "junit-base")) {
                    useVersion(releaseVersion)
                }
            }
        }
    }

    // The resolutionStrategy above only acts when RESOLVING. The published
    // metadata (.pom and .module) would still say the version the catalog
    // declares -- the upstream one -- so a consumer resolving only from the
    // frozen registry would look for core-spi:<upstream> and not find it.
    // versionMapping publishes what was actually resolved: our version.
    plugins.withId("maven-publish") {
        extensions.configure<PublishingExtension> {
            publications.withType<MavenPublication>().configureEach {
                versionMapping {
                    allVariants { fromResolutionResult() }
                }
            }
        }
    }

    // edc-build applies the vanniktech publisher, which calls
    // signAllPublications() regardless of -Pskip.signing. This copy never goes
    // to Maven Central: without a GPG key the build died in
    // signMavenPublication.
    tasks.withType<org.gradle.plugins.signing.Sign>().configureEach {
        enabled = false
    }
    apply(plugin = rootProject.libs.plugins.autodoc.get().pluginId)

    // Excluding it from the resolutionStrategy is not enough: the version does
    // not come from a declared dependency, the plugin sets it. It has to be
    // told.
    configure<org.eclipse.edc.plugins.autodoc.AutodocExtension> {
        processorVersion.set(autodocVersion)
    }

    configure<org.eclipse.edc.plugins.edcbuild.extensions.BuildExtension> {
        pom {
            scmConnection.set(rootProject.property("edcScmConnection") as String)
            scmUrl.set(rootProject.property("edcScmUrl") as String)
        }
    }

    configure<CheckstyleExtension> {
        configFile = rootProject.file("resources/checkstyle-config.xml")
        configDirectory.set(rootProject.file("resources"))
    }

    tasks.withType<Test>().configureEach {
        // tests use Docker containers and other resources that are not task inputs, so they always run instead of being
        // taken from the build cache
        outputs.doNotCacheIf("tests depend on resources that are not task inputs") { true }
        if (project.path.startsWith(":e2e-tests")) {
            // these tests start runtimes through nested Gradle builds in this checkout (e.g. EDC's ClasspathReader), which
            // compile the modules they need. Running the tests after this build has compiled everything keeps the two
            // builds from compiling the same modules at the same time when tasks run in parallel.
            mustRunAfter(rootProject.allprojects.map { it.tasks.withType<JavaCompile>() })
        }
    }

    configurations.all {
        // io.nats:jnats, pulled in transitively via EDC's core-lib, ships the BouncyCastle LTS provider. It contains the
        // same org.bouncycastle packages as bcprov-jdk18on, so having both on the classpath makes provider
        // initialization fail with NoSuchFieldError on algorithm identifiers that only one of them declares.
        exclude(group = "org.bouncycastle", module = "bcprov-lts8on")

        resolutionStrategy {
            // BouncyCastle releases patch versions of the provider without the accompanying bcutil/bcpkix, so picking the
            // highest requested bcprov (the DCP TCK asks for one) splits the family and fails the same way. Keeping the
            // provider on the version that bcutil and bcpkix are published for is what keeps the classpath coherent.
            force("org.bouncycastle:bcprov-jdk18on:${rootProject.libs.versions.bouncyCastle.jdk18on.get()}")
        }
    }

}
