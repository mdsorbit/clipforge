# Changelog — ClipForge

All notable changes to ClipForge are documented here. Version numbering follows the ManiClips lineage (ClipForge began as the ManiClips rebrand at v1.9.5).

---

## v1.9.11 — 2026-10-18

### Removed
- **WebView-based YouTube sign-in deleted entirely** (~270 lines). Three interceptor iterations (v1.9.3 MIME handling → v1.9.5 GET-only → v1.9.10 UA+CookieJar) all failed against Google's server-side embedded-WebView bot detection. The approach was unwinnable; the code was removed rather than patched a fourth time.

### Added
- **Manual cookie import (Seal-style).** Settings → Import Cookies → pick a `cookies.txt` (Netscape format) exported from a desktop or mobile browser → app parses, validates (requires `SID` + `HSID` + `LOGIN_INFO` for `.youtube.com`), stores encrypted, and verifies with a test player call.
- In-app import guide: Route A (desktop — "Get cookies.txt LOCALLY" extension → export → transfer → import), Route B (phone-only — Firefox Android + Cookie-Editor add-on).
- Security warning in-app: use a secondary Google account; cookies grant full account access; never share the file.
- `CookieAuth.importCookiesFile()`, `CookieProvider.authHeader()` — single choke point for the `Cookie` header across all engines (OkHttp, Cronet, aria2c, yt-dlp).
- Session management: sign-out clears the store; `LOGIN_REQUIRED`/401 responses mark the session stale and prompt re-import; "last verified" date shown in settings.

### Improved
- Cookie values never appear in logs or crash reports (redacted to `SID=***`).

---

## v1.9.10 — 2026-10-18

### Fixed
- Sign-in interceptor: set an explicit desktop Chrome User-Agent on re-issued requests (`WebResourceRequest.getRequestHeaders()` never includes UA; OkHttp's default `okhttp/4.x` UA caused Google's **400 "malformed request"** rejection).
- Sign-in interceptor: added a `CookieJar` that syncs every cookie — including from intermediate redirect hops, which OkHttp otherwise silently discards — into WebView's `CookieManager` (the missing redirect cookies caused the **"Something went wrong"** failure).
- **Note:** this fix did not resolve sign-in on-device; v1.9.11 replaced the approach (see above).

---

## v1.9.9 — 2026-10-18

### Fixed
- **Instant crash on launch.** `res/font/special_elite_400.ttf` was not a font — it was an HTML 404 error page saved with a `.ttf` extension after a silent download failure during the v1.9.6 UI redo. Android threw `RuntimeException` parsing it when the ransom-note logo loaded. Replaced with the genuine Special Elite TTF from Google Fonts; audited all 19 fonts + 8 images for corruption.
- `ZineEntrance`: `Animatable` instances are now wrapped in `remember{}` (were recreated on every recomposition, causing animation restarts).

### Added
- Permanent `validateResources` Gradle task, wired into `preBuild`: fails the build if any font isn't valid TrueType/OpenType or any image isn't valid JPEG/PNG/WebP. This bug class can never ship again.

---

## v1.9.8 — 2026-10-18

### Fixed
- Version ordering: v1.9.6 (antiform UI) was built after v1.9.7 (audit fixes), leaving the numbering backwards. Rebuilt the combined codebase (UI + all audit fixes) as v1.9.8 (versionCode 18) so the sequence is correct going forward.

---

## v1.9.7 — 2026-10-18

Deep adversarial audit of all 39 source files (~10.7K lines). Seven issues found and fixed; final pass clean.

### Fixed
- **WebView leak in sign-in dialog** — no `onRelease` handler; every dialog open leaked a renderer (~50–100 MB). Added `onRelease` that stops loading, clears, and destroys.
- **PO-token warmup job leak** (`DownloadChain`) — if the 75s warmup timed out and all engines then failed, the minter task ran forever. `tokenSetupJob` is now cancelled in the `finally` block.
- **O(n²) in clip trimming** (`Pipeline`) — `words.indexOf(w)` inside a word loop; replaced with a pre-built index map. Matters for long videos (thousands of words).
- **OkHttp response leak in sign-in interceptor** — the re-issued response was never closed on the exception path. Wrapped so failures close the response (success path hands the stream to WebView, which owns it).

### Improved
- `AdaptiveDownloader`: completed jobs are now removed from the tracking set each coordinator tick (was growing unboundedly).
- `VideoPlayer`: replaced the bare 100 ms `while(true)` poll with `Player.Listener` callbacks (`onPositionDiscontinuity`, `onIsPlayingChanged`) + 250 ms fallback poll; listener removed in `finally`.
- `ModelManager`: switched from raw `HttpURLConnection` to the shared OkHttp client so model downloads survive broken system DNS (DoH fallback).

### Verified clean
- Zero `!!` assertions across the codebase; no `runBlocking` on the main thread; no network on the main thread; bitmaps recycled; `PoTokenMinter` WebView lifecycle intact; `SabrEngine` disk-streaming (OOM-safe); `CronetClient` streams closed; `PotServer` binds 127.0.0.1 only.

---

## v1.9.6 — 2026-10-18 — "Antiform" UI redo

Full punk-zine reskin per the `antiform-design` spec. Zero functionality changed — pure reskin.

### Added
- **Ransom-note logotype**: "CLIPFORGE", every letter a different typeface, each rotated 1–3°, some in knockout chips (ink/paper, red/paper, chart/ink).
- **Eight bundled typefaces** (Google Fonts, `res/font`): Anton, Archivo Black, DM Serif Display (+italic), Space Mono (400/700), Special Elite, Caveat, Oswald — plus system serif body fallback.
- **Torn-edge photo collage**: three jagged `clip-path` variants as Compose `Shape`s, white mounts, offset drop shadows, translucent tape strips (80×26 dp) on photo corners, xerox grayscale filter.
- **Eight social-media stock photos** (Unsplash, free license — downloaded, not AI-generated): YouTube/TikTok/Instagram themed.
- **Grain overlay**: procedural canvas noise at 0.18 alpha, multiply blend, drawn over everything.
- **Stamps & seals**: 3 px red-bordered rotated stamps ("OPEN SOURCE", "NO SUBSCRIPTIONS"); circular red seals with micro-caps text.
- **Chaotic entrance motion**: elements shuffle in from random offsets/rotations with spring overshoot — tossed, not eased. No Material transitions.
- New component library: `ui/antiform/Antiform.kt` (~560 lines) — `TornShapeA/B/C`, `TapeStrip`, `GrainOverlay`, `Stamp`, `Seal`, `Knockout`, `TornPhoto`, `ZineSection` (4 px ink borders), `ZineButton`, `ZineEntrance`, `Scrawl`.

### Design rules enforced
- Newsprint paper `#D9D6CE`; agitprop red `#C42B22` + acid chart `#C7D436` as the only accents; ink `#16150F`.
- Zero rounded corners except circular seals. Zero gradients. Zero box-shadows on sections. Nothing centered.

---

## v1.9.5 — 2026-10-18 — ManiClips → ClipForge rename

### Changed
- **Full rebrand**: package `com.maniclips.android` → `com.clipforge.android`; `ManiClipsApp` → `ClipforgeApp`; display name, manifest label, theme → "Clipforge". All 142 case-insensitive `maniclips` references → 0 (verified by grep).
- `maniclips_pot.zip` → `clipforge_pot.zip`; extractor arg → `youtubepot-clipforge`.
- **Note:** the package change means Android treats this as a new app — the old ManiClips must be uninstalled before installing ClipForge.

### Fixed
- Sign-in interceptor was re-issuing POST requests with an **empty body**, silently breaking Google credential submission. The interceptor is now GET-only; POSTs fall through to WebView's native handling (`WebResourceRequest` doesn't expose the POST body, so re-issuing is impossible).

### Improved
- Charset regex in the interceptor hoisted to a static `val` (was recompiled per request on a hot path).

---

## v1.9.4 — 2026-10-17

### Fixed
- **MIME-type bug in sign-in interceptor**: the full `Content-Type` header value (e.g. `text/html; charset=utf-8`) was passed as the MIME type, so WebView rendered raw HTML as text instead of parsing it. Now splits MIME type and charset correctly.

---

## v1.9.3 — 2026-10-17

### Fixed
- **YouTube sign-in**: WebView `shouldInterceptRequest` now re-issues auth-domain requests via OkHttp with the `X-Requested-With` header stripped. Google's "this browser may not be secure" rejection was triggered by that header identifying the embedded WebView, not just the user agent. Cookies sync both ways between OkHttp and WebView.

---

## v1.9.2 — 2026-10-17

### Fixed
- **Crash at 100% download**: `SabrEngine` now disk-streams the final assemble instead of buffering in heap (OOM on large files).
- `tokenSetupJob` cancelled before early returns in the download chain.
- OOM catch → user-facing error instead of a crash.
- `PotServer` WebView leak fixed.
- `CronetClient` rejects truncated downloads (server-advertised total vs received bytes).
- `AdaptiveDownloader` null-safety pass.

### Added
- Cookie-signed YouTube sign-in via WebViewClient with desktop user agent.
- Global crash handler + in-app crash-report card (user can copy the stack trace).

---

## v1.9.1 — 2026-10-17

### Added
- **SabrEngine**: new download engine using YouTube's SABR (Server-side Adaptive Bitrate) streaming protocol.
- **AdaptiveDownloader**: work-stealing ranged downloader — splits files into chunks downloaded in parallel, re-balances stalled workers.
- **CronetClient**: opt-in QUIC/HTTP-2 transport via Play Services Cronet, with automatic OkHttp fallback. Wired as first-attempt transport on the direct media path.

---

## v1.9 — 2026-10-16

Initial public lineage. 12-engine download chain:

`watchpage` → `visionos` → `tv_samsung` → `web_safari+cookies` → `cookies+aria2c` → `android+aria2c` → `web+aria2c` → `android+native` → `newpipe` → `invidious` → `piped` → `pot-minter`

- PO tokens must be **video-ID-bound** (unbound tokens die ~45 s into streams).
- On-device Whisper (whisper.cpp) transcription with word timestamps for karaoke captions.
- AI-ranked viral clip detection; vertical 9:16 export.
- Per-engine health instrumentation; out-of-band remote config.

---

## Notes for contributors

- The `main` branch tracks the latest release. Debug APKs are built per release; release signing requires maintainer approval.
- The `validateResources` Gradle task runs on every build — do not commit binary resources without verifying them (`file <path>` should report the real type).
- Cookie files and API keys must never be committed. The `.gitignore` covers them; keep it that way.
