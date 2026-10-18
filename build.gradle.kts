// Top-level build file — uses buildscript (not the plugins block) because the
// Gradle Plugin Portal (plugins.gradle.org) is unreachable from this network;
// all artifacts resolve from Google's Maven and Maven Central instead.
buildscript {
    repositories {
        // Explicit local mirror (NOT mavenLocal(): JVM user.home is /root here,
        // so mavenLocal() points at a nonexistent /root/.m2).
        // Sandbox egress proxy is unreliable for Gradle's HTTP client, so all
        // previously-fetched artifacts are mirrored into
        // /home/hatch/.m2/repository (rebuilt from the Gradle cache 2026-10-17).
        maven { url = uri("file:///home/hatch/.m2/repository") }
        google()
        mavenCentral()
    }
    dependencies {
        classpath("com.android.tools.build:gradle:8.5.2")
        classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.0.20")
        classpath("org.jetbrains.kotlin:compose-compiler-gradle-plugin:2.0.20")
    }
}
