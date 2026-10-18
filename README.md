# ClipForge

**The AI clipping studio for Android — fully open source.** Paste a YouTube link → download → on-device AI transcription → viral clip detection → karaoke captions → vertical 9:16 export. No subscriptions, no accounts, no tracking.

## Features

- **12-engine downloader** — watchpage, visionOS, Samsung TV, Safari/Android web clients, NewPipeExtractor, Invidious, Piped, and more, with automatic fallback and per-engine health tracking
- **PO-token minter** — video-ID-bound proof-of-origin tokens (unbound tokens die ~45 s into streams)
- **On-device Whisper** — whisper.cpp transcription with word-level timestamps; no audio ever leaves your phone
- **AI clip ranking** — virality scorer finds the moments worth clipping
- **Karaoke captions** — word-by-word highlighted subtitles, draggable in the editor
- **Video editor** — trim, captions, waveform view, 9:16 export via Media3 Transformer
- **Cookie import** — import your YouTube `cookies.txt` for age-restricted / private content (Seal-style; the in-app WebView login was removed after Google's bot detection proved unwinnable)
- **Adaptive downloading** — work-stealing ranged downloader; 8-way parallel chunks; QUIC via Cronet with OkHttp fallback
- **Remote config** — player configs and engine toggles update out-of-band, no APK update needed

## Punk-zine UI

v1.9.6+ ships the **antiform** redesign: newsprint paper, ransom-note logotype (every letter a different typeface), torn-edge photo collage, agitprop red + acid chart — nothing centered, nothing polished.

## Build

```bash
# Requires Android SDK (compileSdk 36), JDK 17, Android NDK (for whisper.cpp)
./gradlew :app:assembleDebug
```

The native Whisper library (`libclipforge_whisper.so`) is built from whisper.cpp 1.7.4 — see `native/` for the build script. PO-token minter ships as `clipforge_pot.zip` (QuickJS bundle).

## Changelog

See [CHANGELOG.md](CHANGELOG.md) for the full version history — every release from v1.9 through the current version, with added/removed/improved/fixed sections.

## License

GPL-3.0 — see [LICENSE](LICENSE). Required by the NewPipeExtractor and aria2c dependencies.
