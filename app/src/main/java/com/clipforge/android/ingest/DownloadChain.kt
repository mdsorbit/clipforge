package com.clipforge.android.ingest

import android.content.Context
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

/**
 * The download chain: 12 genuinely different YouTube download strategies,
 * tried in order until one works. (v1.9.1: SABR engine added; extended from 11.)
 *
 * Tier 0.2: the hardcoded if/else chain is gone. Every engine is a
 * [DownloadEngine] (see EngineAdapters.kt); a [ClientFallbackStrategy]
 * orders them dynamically by [ClientHealthMonitor] score — healthy first,
 * recently-failed demoted — while SABR keeps its pinned position between
 * the yt-dlp lanes and the third-party APIs. PO-token acquisition goes
 * through a [TokenProvider] ([WebViewTokenProvider] wraps the existing
 * on-device minter; [NullTokenProvider] for token-less runs).
 *
 * Canonical order (token-free lanes first — no PO token is needed for 1080p
 * today):
 *
 *  0. Watch-page scrape: ytInitialPlayerResponse → streamingData straight
 *     from the watch HTML (~2 GETs, zero tokens/cookies). Prize: itag 22
 *     (720p MP4 progressive, no muxing). Throttle-probed; falls through slow.
 *  1. yt-dlp, client visionos (1080p avc1/VP9/AV1 https + 1440p VP9 HLS;
 *     token-free, JS-free). New primary.
 *  2. yt-dlp, client tv_samsung + QuickJS (TVHTML5 token-free by policy;
 *     cipher solved on-device). Falls through on drmFamilies.
 *  3. yt-dlp + login cookies, web_safari HLS (pre-merged ≤1080p, no GVS
 *     token for trusted sessions; skipped when not signed in).
 *  4. yt-dlp + login cookies + aria2c (tv,web) — Seal's pattern, strongest
 *     anti-bot bypass; skipped when not signed in.
 *  5. yt-dlp + aria2c (android,android_vr,tv,web) + PO tokens.
 *  6. yt-dlp + aria2c (web,android,tv) + PO tokens.
 *  7. yt-dlp native downloader (android,android_vr,tv,web) + PO tokens.
 *  8. SABR / ustreamer direct playback (pinned position, not reorderable):
 *     the official app's path — serverAbrStreamingUrl + protobuf UMP —
 *     for SABR-only sessions or 403ing format URLs. Clean miss → falls through.
 *  9. NewPipeExtractor over OkHttp with DNS-over-HTTPS fallback
 *     (fully independent on-device stack; survives broken system DNS).
 * 10. Invidious API, rotating instances (independent server engine).
 * 11. Piped API, rotating instances (last resort; instances are flaky).
 *
 * Cross-cutting, attached to lanes 1–7 when available:
 *  - PO tokens from the on-device minter via [TokenProvider] (config args;
 *    the hedge — not needed today, load-bearing if YouTube PO-gates
 *    visionos-class clients later).
 *  - youtubepot provider plugin: the minter behind the POT Provider
 *    Framework as a localhost backend (--plugin-dirs + youtubepot-clipforge).
 *  - EngineHealth: repeatedly failing lanes cool down automatically;
 *    token-layer kill-signals are logged, never the tokens.
 *
 * A DNS-like failure short-circuits the yt-dlp lanes — no yt-dlp variant
 * can fix name resolution (native binaries use system DNS) — and jumps
 * straight to (8), whose OkHttp stack retries over secure DNS.
 */
object DownloadChain {

    private const val TAG = "DownloadChain"

    /**
     * Downloads [url] to a fresh cache file, trying each engine in order.
     *
     * @param onProgress real 0f..1f progress of the attempt currently running.
     * @param onStage human-readable status — callers should show it next to
     *   the progress bar.
     * @return absolute path of the downloaded file.
     * @throws IllegalStateException when every engine failed; the message
     *   names each failure, with a phone-side checklist when it smells like DNS.
     */
    suspend fun download(
        context: Context,
        url: String,
        onProgress: (Float) -> Unit = {},
        onStage: (String) -> Unit = {},
    ): String = withContext(Dispatchers.IO) {
        // Hoisted so the finally block can cancel the minter warmup even if
        // it times out and all engines then fail (without this the minter
        // task leaks in the background).
        var tokenSetupJob: Deferred<TokenSetup>? = null
        try {
        return@withContext coroutineScope {
        // MKV intermediate: max-quality downloads are VP9/AV1 + Opus,
        // which are unsafe in MP4. The pipeline probes with FFmpeg.
        val dest = File(context.cacheDir, "youtube_${System.currentTimeMillis()}.mkv")
        val failures = mutableListOf<String>()
        val videoId = YoutubeIngest.extractVideoId(url)

        val remoteConfig = RemoteConfigLoader.load(context)
        val tokenProvider: TokenProvider = WebViewTokenProvider(remoteConfig.poToken)
        val monitor = ClientHealthMonitor(context.applicationContext)
        val tokenBox = TokenBox()
        val engines = buildEngineRoster(tokenBox, tokenProvider)

        // Plugin dir: cheap, cached. Token warmup: the minter.
        val pluginDir = PluginManager.ensurePlugins(context)

        // Warm the token provider in parallel with the early engines — never
        // blocks engine 0. Graceful-null: a dead minter costs nothing.
        tokenSetupJob = async(Dispatchers.IO) {
            try {
                val ready = tokenProvider.warmUp(context.applicationContext)
                val port = if (ready) PotServer.start() else null
                Log.i(TAG, "Token setup: provider ready=$ready, potPort=$port")
                TokenSetup(port, pluginDir, remoteConfig.killSignals)
            } catch (e: Exception) {
                Log.w(TAG, "Token setup failed (chain unaffected)", e)
                TokenSetup(null, pluginDir, remoteConfig.killSignals)
            }
        }

        val setupJob = tokenSetupJob!!
        // Whether any applicable engine wants tokens at all. When false the
        // warmup is cancelled before the first attempt (it only exists to
        // serve the token lanes).
        val needsTokens = engines.any { it.needsTokens && it.isApplicable(context) }
        if (!needsTokens) setupJob.cancel()

        var tokensResolved = false
        suspend fun ensureTokens() {
            if (tokensResolved || !needsTokens) return
            tokensResolved = true
            if (!setupJob.isCompleted) onStage("Minting security token…")
            tokenBox.setup = withTimeoutOrNull(75_000) { setupJob.await() }
            if (tokenBox.setup == null) {
                Log.w(TAG, "Token setup timed out — yt-dlp lanes run tokenless")
            }
        }

        val strategy = HealthOrderedFallbackStrategy(
            context, monitor, engines, remoteConfig.engineOrder
        )
        val ordered = strategy.orderedEngines(videoId)

        var attemptNo = 0
        val totalEngines = ordered.size
        var dnsDead = false

        suspend fun nextStage() {
            attemptNo++
            onStage(
                if (attemptNo == 1) "Downloading video…"
                else "Trying another download engine ($attemptNo/$totalEngines)…"
            )
        }

        for (engine in ordered) {
            if (dnsDead && engine is YtDlpLaneEngine) {
                Log.i(TAG, "Skipping ${engine.id} (DNS short-circuit)")
                continue
            }
            if (EngineHealth.shouldSkip(context, engine.id)) {
                Log.i(TAG, "Skipping ${engine.id} (cooling down)")
                failures.add("${engine.id}: skipped (cooling down after repeated failures)")
                continue
            }
            // Token lanes wait for the warmup; token-free lanes (and the
            // SABR/API lanes) never do.
            if (engine.needsTokens) ensureTokens()
            nextStage()
            val t0 = SystemClock.elapsedRealtime()
            try {
                when (val outcome = engine.download(context, url, videoId, dest, onProgress)) {
                    is DownloadOutcome.Success -> {
                        monitor.recordResult(engine.id, true, SystemClock.elapsedRealtime() - t0)
                        Log.i(TAG, "Downloaded via ${engine.id}")
                        setupJob.cancel()
                        return@coroutineScope dest.absolutePath
                    }
                    is DownloadOutcome.Miss -> {
                        monitor.recordResult(engine.id, false, SystemClock.elapsedRealtime() - t0)
                        failures.add("${engine.id}: ${outcome.reason}")
                    }
                }
            } catch (e: DrmProtectedException) {
                monitor.recordResult(engine.id, false, SystemClock.elapsedRealtime() - t0)
                Log.w(TAG, "${engine.id}: DRM-gated formats — falling through")
                failures.add("${engine.id}: DRM-gated formats (falling through)")
            } catch (e: Exception) {
                val msg = e.message?.take(140) ?: e.javaClass.simpleName
                Log.w(TAG, "${engine.id} failed: $msg")
                monitor.recordResult(engine.id, false, SystemClock.elapsedRealtime() - t0)
                failures.add("${engine.id}: $msg")
                if (engine is YtDlpLaneEngine && ResilientDns.looksLikeDnsFailure(e.message)) {
                    Log.w(TAG, "DNS-like failure — skipping remaining yt-dlp lanes")
                    dnsDead = true
                }
            }
        }

        val combined = "Download failed — every engine failed:\n" +
            failures.joinToString("\n") { "• $it" }
        val dnsHint =
            "Your phone couldn't resolve YouTube's server addresses (tried normal " +
                "DNS and secure DNS). Usually a VPN, the Private DNS setting, or a " +
                "firewall/ad-block app (RethinkDNS, NetGuard…) blocking Clipforge. " +
                "Check those, then retry."
        throw IllegalStateException(
            if (failures.any { ResilientDns.looksLikeDnsFailure(it) }) {
                "$dnsHint\n\n$combined"
            } else {
                combined
            }
        )
        } // coroutineScope
        } catch (e: OutOfMemoryError) {
            // OOM is an Error, not Exception — without this it kills the process
            // silently. Convert to a user-facing failure so the chain can fall through.
            android.util.Log.e("DownloadChain", "OOM during download (video too large for heap)", e)
            throw IllegalStateException(
                "Download ran out of memory (video too large). Try a lower quality."
            )
        } finally {
            // Always stop the POT provider server — it holds a WebView
            // renderer (~50-100MB) that would leak otherwise.
            try { PotServer.stop() } catch (_: Exception) {}
            // Cancel the token-minter warmup if it's still running (e.g. it
            // timed out via withTimeoutOrNull and all engines then failed —
            // without this the minter task leaks in the background).
            try { tokenSetupJob?.cancel() } catch (_: Exception) {}
        }
    }

    /** Exposed for diagnostics: the canonical lane order. */
    fun laneLabels(): List<String> = YTDLP_LANES.map { it.label }
}
