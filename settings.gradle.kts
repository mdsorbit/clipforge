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
        // If your network can't reach Maven Central directly, uncomment and
        // point this at a local artifact mirror:
        // maven { url = uri("file:///path/to/local/repository") }
        google()
        mavenCentral()
        // NewPipeExtractor is distributed via JitPack
        maven { url = uri("https://jitpack.io") }
        // 16KB page-size compatible ffmpeg-kit (original Maven Central artifacts removed)
        maven { url = uri("https://homeless-pets-foundation.github.io/ffmpeg-kit-maven") }
    }
}
rootProject.name = "ClipForge"
include(":app")
