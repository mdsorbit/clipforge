# ManiClips Desktop — RE First Pass (2026-10-16)

Source: `~/workspace/youtube-channel/installers/Mani-Clips-Setup.exe`
(433 MB NSIS installer, extracted to `~/workspace/youtube-channel/re/maniclips/`, 631 MB)

## App framework
- **Tauri** (Rust backend + webview frontend). Window title: "Local AI Video Studio".
  `src-tauri` paths baked in (`C:\xampp\htdocs\maniclips\maniclips-desktop\src-tauri`).
- Main binary: `maniclips-desktop.exe` (7.8 MB, PE32+ x86-64 GUI).

## Bundled components (`binaries/`)
| File | Size | Role |
|---|---|---|
| `ffmpeg-real.exe` + 278 KB `ffmpeg.exe` wrapper | 102 MB | proxy encode, caption burn, export |
| `ffprobe-real.exe` + wrapper | 102 MB | media probing |
| `yt-dlp-real.exe` + wrapper | 18 MB | YouTube download |
| `whisper/` | ~14 MB | whisper.cpp: `whisper-cli.exe`, `whisper.dll`, ggml CPU backends (haswell→icelake etc.), SDL2 |
| `models/` | 416 MB | ggml models: `ggml-tiny.en.bin` (78 MB), `ggml-base.bin` (148 MB), `ggml-small-q5_1.bin` (190 MB) |

## Pipeline (from binary strings)
1. **URL validate**: regexes for `youtube.com/watch?v=`, `youtu.be/`, `youtube.com/shorts/`, `youtube.com/embed/` → 11-char video id.
2. **Download**: yt-dlp, `--extractor-args youtube:player_client=android,web`, best quality up to 4K, progress events (`youtube-download-progress`).
3. **Proxy video** for smooth preview: `-c:v libx264 -preset fast -crf 28 -movflags +faststart -c:a aac -b:a 128k`.
4. **Waveform**: ffmpeg pcm extract of audio track → drawn timeline.
5. **Transcribe**: audio → `pcm_s16le`, 16000 Hz, mono → whisper.cpp with selected ggml model. Models download on demand ("Speech model download failed").
6. **Auto clips**: 30s / 45s / 60s cuts, shown as ready.
7. **Captions**: styles `subtitle-bar`, `capcut-box`; fonts Impact, Arial, Nirmala UI, Urdu Typesetting. Draggable on phone preview, re-render on move ("cannot re-render captions").
8. **Export**: vertical shorts, `exports.json` manifest, `clip-export-progress` events.

## Feature list for the Android port (1:1, no add/remove)
1. YouTube URL input + validation (4 URL forms)
2. Local video file picker
3. Best-quality download (up to 4K)
4. Proxy preview generation
5. Waveform timeline
6. Speech model choice (tiny.en / base / small) with on-demand download
7. Auto-cut 30/45/60s clips
8. Caption styles (subtitle-bar, capcut-box), draggable on preview
9. Vertical 9:16 export with progress
10. Fully on-device processing (no cloud upload)

## Android mapping
- UI: Kotlin + Compose (Tauri frontend was web; native mobile UI in the same spirit)
- YouTube: NewPipeExtractor (Java, maintained) instead of yt-dlp binary
- Transcription: whisper.cpp via JNI, same ggml model family
- Video: **ffmpeg-kit 16KB rebuild** (`com.moizhassan.ffmpeg:ffmpeg-kit-16kb`, full variant, Maven Central) as a plain Gradle dependency — community rebuild of arthenica/ffmpeg-kit with Android 15+ 16KB page-size support; same approach ships in F-Droid apps (Seal, YTDLnis). No custom FFmpeg JNI needed: use `FFmpegKit.executeAsync()` from Kotlin. Verify `subtitles`/`drawtext` filters present at integration time.
- Target: API 36 (Android 16), minSdk 29, arm64-v8a
