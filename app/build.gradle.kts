import com.android.build.api.dsl.ApplicationExtension
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

// Plugins applied via buildscript classpaths (see root build.gradle.kts).
apply(plugin = "com.android.application")
apply(plugin = "org.jetbrains.kotlin.android")
apply(plugin = "org.jetbrains.kotlin.plugin.compose")

// ---------------------------------------------------------------------------
// Strictest reasonable Compose compiler observability (Tier 1.2).
// Every build emits per-module composition metrics + reports, so
// recomposition regressions (unstable params, non-skippable restartable
// composables) are visible instead of silent. Key files to watch:
//   build/compose-reports/app_release-composables.txt  (skippable/restartable)
//   build/compose-reports/app_release-classes.txt      (stability inference)
// ---------------------------------------------------------------------------
composeCompiler {
    metricsDestination.set(layout.buildDirectory.dir("compose-metrics"))
    reportsDestination.set(layout.buildDirectory.dir("compose-reports"))
}

configure<ApplicationExtension> {
    namespace = "com.clipforge.android"
    compileSdk = 36
    ndkVersion = "28.2.13676358"
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "com.clipforge.android"
        minSdk = 29
        targetSdk = 36
        versionCode = 21
        versionName = "1.9.11"

        ndk {
            // arm64 only: every Android 16 device worth targeting is 64-bit
            abiFilters += "arm64-v8a"
        }

        externalNativeBuild {
            cmake {
                // NDK r28+ required (16KB page-size-ready toolchain).
                arguments += "-DANDROID_STL=c++_shared"
                cppFlags += "-std=c++17"
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("../native/whisper.cpp/android-jni/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
    }
    packaging {
        jniLibs {
            // keep native libs uncompressed for 16KB page-size compliance checks
            useLegacyPackaging = false
        }
    }
}

tasks.withType<KotlinCompile>().configureEach {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        // android-vad's classes carry Kotlin 2.2.0 metadata (our compiler is 2.0.20).
        // The lib is a thin JNI wrapper using only stable stdlib APIs, so reading
        // it is safe; this only skips the metadata *version* check, nothing else.
        freeCompilerArgs.add("-Xskip-metadata-version-check")
    }
}

// Exclude appcompat globally (youtubedl-android depends on it, but we use Compose)
configurations.all {
    exclude(group = "androidx.appcompat", module = "appcompat")
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.09.00")
    "implementation"(composeBom)
    "androidTestImplementation"(composeBom)

    "implementation"("androidx.core:core-ktx:1.15.0")
    "implementation"("androidx.activity:activity-compose:1.9.2")
    "implementation"("androidx.compose.ui:ui")
    "implementation"("androidx.compose.ui:ui-graphics")
    "implementation"("androidx.compose.ui:ui-tooling-preview")
    "implementation"("androidx.compose.material3:material3")
    "implementation"("androidx.lifecycle:lifecycle-runtime-compose:2.8.5")
    "implementation"("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.5")
    // FFmpeg (maintained fork — arthenica/ffmpeg-kit is archived/dead)
    // 16KB page-size aligned, LGPL-3.0, MediaCodec HW encoders included
    "implementation"("dev.ffmpegkit-maintained:ffmpeg-kit-min:6.0.3")
    // aria2c: multi-connection external downloader for yt-dlp (same repo as youtubedl-android)
    "implementation"("io.github.junkfood02.youtubedl-android:aria2c:0.18.1")
    // WebRTC VAD: silence-skip before transcription (158KB, MIT, no model file)
    // (excludes its kotlin-bom: we compile with Kotlin 2.0.20)
    "implementation"("com.github.gkonovalov.android-vad:webrtc:2.0.10") {
        exclude(group = "org.jetbrains.kotlin")
    }
    // yt-dlp (native Android build - same tool as desktop app)
    // Used by Seal, OmniDownloader, and other production apps
    // From local Maven repo (downloaded via curl due to proxy TLS issues)
    "implementation"("io.github.junkfood02.youtubedl-android:library:0.18.1")
    "implementation"("androidx.media3:media3-exoplayer:1.5.0")
    "implementation"("androidx.media3:media3-ui:1.5.0")
    "implementation"("androidx.media3:media3-transformer:1.5.0")
    "implementation"("com.github.TeamNewPipe:NewPipeExtractor:v0.26.5")
    "implementation"("com.squareup.okhttp3:okhttp:4.12.0")
    "implementation"("com.squareup.okhttp3:okhttp-dnsoverhttps:4.12.0")
    // Cronet via Play Services (EVAL 2026-10-17): QUIC/opt-in media transport.
    // Native binary loads from Play Services on-device; only the thin
    // provider API ships in the APK. Graceful on de-Googled devices (CronetClient returns null).
    "implementation"("com.google.android.gms:play-services-cronet:18.1.1")
    "implementation"("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    "debugImplementation"("androidx.compose.ui:ui-tooling")
    "debugImplementation"("androidx.compose.ui:ui-test-manifest")
}

// ---------------------------------------------------------------------------
// Resource integrity gate: fail the build if any font/image is corrupt.
// Added 2026-10-18 after special_elite_400.ttf shipped as an HTML error page,
// causing an instant crash on launch (Android cannot parse HTML as a font).
// ---------------------------------------------------------------------------
tasks.register("validateResources") {
    doLast {
        val resDir = file("src/main/res")
        var failures = mutableListOf<String>()
        // Fonts must be real TrueType/OpenType, not HTML error pages.
        fileTree(mapOf("dir" to "$resDir/font", "include" to listOf("*.ttf", "*.otf"))).forEach { f ->
            val header = f.inputStream().use { it.readNBytes(8) }
            val isTtf = header.size >= 4 && (
                (header[0] == 0x00.toByte() && header[1] == 0x01.toByte() && header[2] == 0x00.toByte() && header[3] == 0x00.toByte()) ||
                header.take(4).toByteArray().decodeToString() == "OTTO" ||
                header.take(4).toByteArray().decodeToString() == "true" ||
                header.take(4).toByteArray().decodeToString() == "typ1"
            )
            if (!isTtf) failures.add("${f.name}: not a valid font file (first bytes: ${header.take(4).joinToString(" ") { "%02x".format(it) }})")
        }
        // Images must be real JPEG/PNG, not HTML error pages.
        fileTree(mapOf("dir" to "$resDir/drawable", "include" to listOf("*.jpg", "*.jpeg", "*.png", "*.webp"))).forEach { f ->
            val header = f.inputStream().use { it.readNBytes(8) }
            val isJpeg = header.size >= 2 && header[0] == 0xFF.toByte() && header[1] == 0xD8.toByte()
            val isPng = header.size >= 8 && header[0] == 0x89.toByte() && header[1] == 0x50.toByte()
            val isWebp = header.size >= 4 && header.take(4).toByteArray().decodeToString() == "RIFF"
            if (!isJpeg && !isPng && !isWebp) failures.add("${f.name}: not a valid image file")
        }
        if (failures.isNotEmpty()) {
            throw GradleException("Resource validation FAILED:\n" + failures.joinToString("\n"))
        } else {
            println("Resource validation passed.")
        }
    }
}

tasks.named("preBuild") {
    dependsOn("validateResources")
}

// ---------------------------------------------------------------------------
// detekt + mrmans0n/compose-rules (Tier 1.2): static analysis of @Composable
// functions to catch recomposition regressions (unstable params, modifier
// misuse, remember mistakes, ViewModel forwarding, ...).
//
// Run:  ./gradlew :app:detektCheck
// Reports: app/build/reports/detekt/ (txt + html)
//
// Deliberately NOT wired into `check`: detekt 1.23.x parses with an older
// Kotlin compiler than the 2.0.20 sources, so it runs on demand as a review
// aid rather than a build gate. Artifacts resolve from the local file mirror
// (see settings.gradle.kts) — no network needed.
// ---------------------------------------------------------------------------
val detektCli by configurations.creating

dependencies {
    "detektCli"("io.gitlab.arturbosch.detekt:detekt-cli:1.23.8")
    "detektCli"("io.nlopez.compose.rules:detekt:0.4.18")
}

tasks.register<JavaExec>("detektCheck") {
    group = "verification"
    description = "Run detekt with mrmans0n/compose-rules on app sources."
    classpath = detektCli
    // Main-Class per detekt-cli-1.23.8.jar contents (io/.../cli/Main.class).
    mainClass.set("io.gitlab.arturbosch.detekt.cli.Main")
    val reportDir = layout.buildDirectory.dir("reports/detekt").get().asFile
    doFirst { reportDir.mkdirs() }
    args = listOf(
        "--input", file("src/main/java").absolutePath,
        "--config", rootProject.file("config/detekt/detekt.yml").absolutePath,
        "--report", "txt:${File(reportDir, "detekt.txt").absolutePath}",
        "--report", "html:${File(reportDir, "detekt.html").absolutePath}",
    )
}
