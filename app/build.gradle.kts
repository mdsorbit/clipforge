import com.android.build.api.dsl.ApplicationExtension
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

// Plugins applied via buildscript classpaths (see root build.gradle.kts).
apply(plugin = "com.android.application")
apply(plugin = "org.jetbrains.kotlin.android")
apply(plugin = "org.jetbrains.kotlin.plugin.compose")

configure<ApplicationExtension> {
    namespace = "io.github.rustys90.clipforge"
    compileSdk = 36
    ndkVersion = "28.2.13676358"
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "io.github.rustys90.clipforge"
        minSdk = 29
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"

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
            path = file("../native/app-jni/CMakeLists.txt")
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
    "testImplementation"("junit:junit:4.13.2")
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
    // FFmpegKit calls this class during FFprobe/FFmpeg initialization. Keep it explicit
    // because the maintained AAR does not package the Java helper into its classes.
    "implementation"("com.arthenica:smart-exception-java:0.2.1")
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
