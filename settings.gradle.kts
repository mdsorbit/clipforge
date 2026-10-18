pluginManagement {
    repositories {
        google()
        mavenCentral()
        // NOTE: gradlePluginPortal() omitted — plugins.gradle.org is unreachable
        // from this network; plugins are applied via buildscript classpaths.
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        // NOTE: mavenLocal() resolves to /root/.m2 here (JVM user.home=/root),
        // not the real mirror — use the explicit path instead.
        // Local mirror of all fetched artifacts (proxy TLS issues with Maven
        // Central for Gradle's HTTP client); rebuilt from the Gradle cache
        // 2026-10-17. Keep first: fully offline-capable.
        maven { url = uri("file:///home/hatch/.m2/repository") }
        google()
        mavenCentral()
        // NewPipeExtractor is distributed via JitPack
        maven { url = uri("https://jitpack.io") }
        // 16KB page-size compatible ffmpeg-kit (original Maven Central artifacts removed)
        maven { url = uri("https://homeless-pets-foundation.github.io/ffmpeg-kit-maven") }
    }
}
rootProject.name = "Clipforge"
include(":app")
include(":benchmark")
