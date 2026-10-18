# 🎬 ClipForge

**The AI clipping studio + voice AI studio for Android, fully open-source.**
*Turn videos into viral shorts with AI captions — then give them a voice.*

ClipForge does two jobs in one app:

1. **📱 AI Clipping** — paste a YouTube link (or pick a local video) → 12-engine downloader → on-device Whisper transcription → AI-ranked viral clips → karaoke captions → vertical 9:16 export.
2. **🎙️ Voice AI Studio** — the full ElevenLabs experience on your phone: text-to-speech with 100+ voices, instant voice cloning, voice changer, AI sound effects, dubbing into 12 languages, and an on-device audio library. Mix any generated voice under your clips as a voiceover.

[![License: GPL v3](https://img.shields.io/badge/License-GPLv3-blue.svg)](LICENSE)
[![Release](https://img.shields.io/github/v/release/Rustys90/clipforge)](https://github.com/Rustys90/clipforge/releases)
[![Platform](https://img.shields.io/badge/Platform-Android%2029%2B-green)](https://github.com/Rustys90/clipforge)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.0-7f52ff)](https://kotlinlang.org/)

---

## Why ClipForge?

Short-form creators juggle four subscriptions: a downloader, a caption app, a voiceover tool, and a dubbing service. ClipForge replaces all of them with one free app:

| | ClipForge | The usual stack |
|---|---|---|
| Video downloading | ✅ 12-engine chain, free | Paid downloader apps |
| Captions | ✅ On-device Whisper, karaoke styles, free | $10–20/mo caption apps |
| Voiceovers | ✅ 100+ AI voices (ElevenLabs) | $5–22/mo TTS subs |
| Voice cloning | ✅ Instant, on-device recording | $22/mo+ plans |
| Dubbing | ✅ 12 languages | $20+/mo dubbing tools |
| Price | **Free forever** | **$50+/mo combined** |
| Open source | ✅ GPL-3.0 | ❌ |

## Features

### 📱 AI Clipping
- **12-engine download chain** — yt-dlp (multiple clients) → NewPipeExtractor → Invidious → Piped → on-device PO-token minter, with automatic fallback and per-engine health tracking
- **On-device Whisper** — whisper.cpp with true word timestamps, VAD silence-skip, speaker-aware crop
- **AI virality ranking** — Gemini-powered clip scoring (your own key, optional) or built-in heuristics
- **Karaoke captions** — word-pop animations, 6 fonts, face-safe positioning, punch-in zooms
- **Studio polish** — hardware encoding, -14 LUFS loudness normalization, blur-fill backgrounds
- **Real progress** — genuine download/transcription progress with measured ETA, never fake bars

### 🎙️ Voice AI Studio (ElevenLabs)
- **Speak** — text-to-speech in 100+ voices, 3 models (Turbo / Multilingual v2 / English v3), stability & style controls
- **Clone** — instant voice cloning from 1–3 recorded samples
- **Change** — voice changer: record or pick audio, convert it to any voice
- **SFX** — AI sound effects from a text prompt
- **Dub** — dub audio into 12 languages (Spanish, Hindi, French, German, Portuguese, Italian, Japanese, Korean, Chinese, Arabic, Russian, Turkish)
- **Library** — every generation saved on-device; play, keep, delete
- **Voiceover mixing** — pick any library voice in the clip editor and mix it under your export

## Quick start

1. Install the APK — [latest release](https://github.com/Rustys90/clipforge/releases) (or [build it yourself](#building)).
2. **Clipping**: paste a YouTube URL → download → pick a clip → style captions → export.
3. **Voice AI**: open the 🎙️ Voice AI Studio card → paste your [ElevenLabs API key](https://elevenlabs.io) (free tier: 10,000 chars/month) → generate.
4. **Voiceover**: in the clip editor, pick a voice from your library under "AI VOICEOVER" → export.

> Your ElevenLabs key stays on your device and is only sent to `api.elevenlabs.io` for your own generations. The optional Gemini key (clip ranking) likewise never leaves your phone except for your own scoring requests.

## Building

```bash
# Needs: JDK 17, Android SDK (API 36), NDK r28
./scripts/fetch-whisper.sh   # one-time: clones whisper.cpp v1.7.4 into native/
export GRADLE_USER_HOME=~/.gradle
export JAVA_HOME=/path/to/jdk17
./gradlew assembleDebug   # → app/build/outputs/apk/debug/
```

The NDK path goes in `local.properties` (`ndk.dir=…`) or `ANDROID_NDK_HOME`.
NDK r28+ is required (16KB page-size-ready). First build downloads ~1GB of
dependencies — that's normal.

## How it works

```
YouTube URL ─→ DownloadChain (12 engines, PO-token minter, health tracking)
                    │
                    ▼
              VideoEngine (FFmpeg) ─→ Whisper (on-device STT, word timestamps)
                    │                        │
                    ▼                        ▼
              ClipPicker (AI/heuristic)  Caption renderer (karaoke ASS)
                    │                        │
                    └────────┬───────────────┘
                             ▼
                    Editor (preview, styles, voiceover mix)
                             │
                             ▼
                    Vertical 9:16 MP4 export

Voice AI Studio ─→ ElevenLabs API (your key) ─→ Voice Library (on-device)
                                                        │
                                              Editor voiceover mix (FFmpeg amix)
```

**Key files:**
- `ingest/` — download engines, PO-token minter, plugin manager
- `video/VideoEngine.kt` — FFmpeg operations, voiceover mixing, media probing
- `pipeline/` — transcription → clip picking → export pipeline
- `stt/` — whisper.cpp JNI, VAD, model manager
- `voice/` — the full ElevenLabs client + Voice AI Studio UI
- `ui/editor/` — clip editor with caption styling and voiceover picker

## Privacy

- **Clipping is fully on-device** after download: transcription, ranking, captions, export.
- **Voice AI** calls `api.elevenlabs.io` with *your* key, for *your* generations only. No proxy, no logging, no middleman.
- Generated voice audio is stored in the app's private files — never uploaded anywhere.
- No analytics, no crash reporters phoning home, no ads. The in-app crash reporter saves stack traces to your device for *you* to read.

## FAQ

**Is it really free?**
Yes — GPL-3.0, free forever. The only thing that can cost money is ElevenLabs usage beyond their free 10,000 chars/month, and that's between you and ElevenLabs.

**Why GPL-3.0 and not MIT?**
ClipForge links NewPipeExtractor (GPL-3.0) and ships aria2c (GPL-2.0+). The GPL requires the combined work to stay GPL — which is good for you: no one can take this closed-source.

**Does downloading YouTube videos violate ToS?**
Downloading is for videos you have the rights to (your own content, Creative Commons, or with permission). The app asks you to confirm rights before processing.

**Why does it need so many download engines?**
YouTube actively fights downloaders. Twelve engines with automatic fallback means when one breaks, the next one just works — no update required.

**Can I use it without an ElevenLabs key?**
Yes — all clipping features work without any key. The key only unlocks the Voice AI Studio.

## Roadmap

- [ ] Voice-over timeline editor (position narration at exact timestamps)
- [ ] Batch clip export
- [ ] Custom caption templates
- [ ] Desktop companion

## License

[GPL-3.0-or-later](LICENSE) — free as in freedom. Required by the GPL-licensed components inside (NewPipeExtractor, aria2c); it also guarantees ClipForge itself can never be taken closed-source.

---

*Built with [whisper.cpp](https://github.com/ggerganov/whisper.cpp) (MIT) · [yt-dlp](https://github.com/yt-dlp/yt-dlp) (Unlicense) · [NewPipeExtractor](https://github.com/TeamNewPipe/NewPipeExtractor) (GPL-3.0) · [FFmpegKit](https://github.com/arthenica/ffmpeg-kit) (LGPL-3.0) · Voice AI by [ElevenLabs](https://elevenlabs.io) (your API key)*
