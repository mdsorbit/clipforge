# MDS Moment AI

**Android-first AI video clipping studio** — paste a supported video URL, download it to the device, transcribe speech locally with Whisper, rank candidate moments, edit karaoke-style captions and export vertical clips.

This repository is based on the GPL-3.0 ClipForge project by Rustys90. MDS-specific Android build and Whisper JNI integration are maintained on the `mds-moment-ai/android-build-repair` branch while the build is validated.

## Current capabilities in the inherited source

- URL-based video ingest and downloader fallback chain.
- On-device Whisper transcription with timestamped words.
- Offline heuristic clip ranking, with optional Gemini scoring if a user supplies a key.
- Caption editor and 9:16 export pipeline.
- Android app UI built with Kotlin and Jetpack Compose.

## Build

The GitHub Actions workflow builds a debug APK on pushes to the MDS Moment AI branch and on pull requests.

The workflow uses JDK 17, Gradle 8.13, Android SDK 36, NDK 28.2.13676358 and CMake 3.22.1. Whisper.cpp v1.7.4 is fetched at a pinned tag and compiled for `arm64-v8a`.

To build locally, install those toolchains and run:

```bash
gradle --no-daemon :app:assembleDebug
```

The debug APK is uploaded by the workflow as `mds-moment-ai-debug-apk`. A successful workflow is required before treating an APK as ready to install.

## Device requirements

- Android 10 (API 29) or newer.
- 64-bit ARM (`arm64-v8a`).
- A Whisper model download is required for first-time transcription. Model size depends on the selected model.

## Licensing and attribution

The inherited project and several dependencies are GPL-3.0. Preserve the original license and third-party notices when modifying or redistributing this application. This repository does not claim ownership of the upstream ClipForge code.
