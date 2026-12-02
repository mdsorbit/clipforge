# MDS Moment AI

Android AI clip maker based on the GPL-3.0 ClipForge source.

## Build in GitHub Actions

Pushes and pull requests run the Android debug build. The workflow installs JDK 17, Gradle 8.13, Android SDK 36, NDK 28.2.13676358 and CMake 3.22.1. The debug APK is uploaded as the `mds-moment-ai-debug-apk` workflow artifact.

## Local build

Install JDK 17, Android SDK 36, NDK 28.2.13676358, CMake 3.22.1 and Gradle 8.13, then run:

```bash
gradle :app:assembleDebug
```

Whisper.cpp v1.7.4 is fetched and built by CMake. Speech recognition runs on-device; model files are downloaded on demand by the app.

## Device requirements

- Android 10 (API 29) or newer.
- 64-bit ARM device (arm64-v8a).
- First transcription requires downloading a Whisper model; choose the model in the app settings.

## Licensing

This project inherits GPL-3.0 obligations from ClipForge and its dependencies. Keep third-party notices and source availability with redistributed builds.
