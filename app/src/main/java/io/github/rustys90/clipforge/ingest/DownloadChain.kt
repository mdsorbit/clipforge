package io.github.rustys90.clipforge.ingest

import android.content.Context
import android.util.Log
import com.arthenica.ffmpegkit.FFprobeKit
import com.arthenica.ffmpegkit.ReturnCode
import kotlinx.coroutines.CoroutineScope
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
 * Order (token-free lanes first — no PO token is needed for 1080p today):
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
 *  8. SABR / ustreamer direct playback (fixed position, not reorderable):
 *     the official app's path — serverAbrStreamingUrl + protobuf UMP —
 *     for SABR-only sessions or 403ing format URLs. Clean miss → falls through.
 *  9. NewPipeExtractor over OkHttp with DNS-over-HTTPS fallback
 *     (fully independent on-device stack; survives broken system DNS).
 * 10. Invidious API, rotating instances (independent server engine).
 * 11. Piped API, rotating instances (last resort; instances are flaky).
 *
 * Cross-cutting, attached to lanes 1–7 when available:
 *  - PO tokens from the on-device PoTokenMinter (config args; the hedge —
 *    not needed today, load-bearing if YouTube PO-gates visionos-class
 *    clients later).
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

    private data class YtDlpLane(
        val label: String,
        val base: YtDlpEngine.DownloadStrategy,
        val enabled: (Context) -> Boolean = { true },
        /** Attach on-device PO tokens (android/web-family clients need them). */
        val wantsPoTokens: Boolean = false,
    )

    private val YTDLP_LANES = listOf(
        YtDlpLane(
            "visionos",
            YtDlpEngine.DownloadStrategy(playerClients = "visionos", useAria2c = true),
            wantsPoTokens = false, // token-free by policy
        ),
        YtDlpLane(
            "tv_samsung",
            YtDlpEngine.DownloadStrategy(playerClients = "tv_samsung", useAria2c = true),
            wantsPoTokens = false, // token-free by policy
        ),
        YtDlpLane(
            "web_safari+cookies",
            YtDlpEngine.DownloadStrategy(
                playerClients = "web_safari",
                useAria2c = true,
                useCookies = true,
            ),
            enabled = { ctx -> CookieAuth.hasCookies(ctx) },
            wantsPoTokens = true,
        ),
        YtDlpLane(
            "cookies+aria2c",
            YtDlpEngine.DownloadStrategy(
                playerClients = "tv,web",
                useAria2c = true,
                useCookies = true,
            ),
            enabled = { ctx -> CookieAuth.hasCookies(ctx) },
            wantsPoTokens = true,
        ),
        YtDlpLane(
            "android-family+aria2c",
            YtDlpEngine.DownloadStrategy(
                playerClients = "android,android_vr,tv,web",
                useAria2c = true,
            ),
            wantsPoTokens = true,
        ),
        YtDlpLane(
            "web-family+aria2c",
            YtDlpEngine.DownloadStrategy(
                playerClients = "web,android,tv",
                useAria2c = true,
            ),
            wantsPoTokens = true,
        ),
        YtDlpLane(
            "android-family+native",
            YtDlpEngine.DownloadStrategy(
                playerClients = "android,android_vr,tv,web",
                useAria2c = false,
            ),
            wantsPoTokens = true,
        ),
    )

    private data class TokenSetup(
        val visitorData: String?,
        val potPort: Int?,
        val pluginDir: File?,
    )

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
        try {
        return@withContext coroutineScope {
        // MKV intermediate: max-quality downloads are VP9/AV1 + Opus,
        // which are unsafe in MP4. The pipeline probes with FFmpeg.
        val videoId = YoutubeIngest.extractVideoId(url)
            ?: throw IllegalArgumentException(
                "Unsupported link. Paste a YouTube video, Shorts, youtu.be, or embed URL."
            )
        val dest = File(context.cacheDir, "youtube_${System.currentTimeMillis()}.mkv")
        fun prepareFreshAttempt() {
            if (dest.exists() && !dest.delete()) throw IllegalStateException("Could not clear previous partial download.")
        }
        suspend fun requireValidOutput(engine: String) {
            if (!DownloadedMediaValidator.isValid(dest)) {
                dest.delete()
                throw IllegalStateException(engine + " returned an incomplete or invalid media file.")
            }
            // A container signature alone can also belong to a truncated/stale
            // file. Probe the complete stream before exposing it to the editor.
            val probe = FFprobeKit.getMediaInformation(dest.absolutePath)
            val info = probe.mediaInformation
            val duration = info?.duration?.toDoubleOrNull() ?: 0.0
            val hasVideo = info?.streams?.any { it.type == "video" } == true
            if (!ReturnCode.isSuccess(probe.returnCode) || duration <= 0.0 || !hasVideo) {
                dest.delete()
                throw IllegalStateException(engine + " returned media that FFprobe could not validate.")
            }
        }
        val failures = mutableListOf<String>()

        val remoteConfig = RemoteConfigLoader.load(context)
        val orderedLanes = orderLanes(remoteConfig.engineOrder)

        // Plugin dir: cheap, cached. POT provider port: needs the minter.
        val pluginDir = PluginManager.ensurePlugins(context)

        // Warm the PO-token minter in parallel with the early lanes — never
        // blocks Engine 0. Graceful-null: a dead minter costs nothing.
        val tokenSetupJob = async(Dispatchers.IO) {
            try {
                val ready = PoTokenMinter.ensureReady(
                    context.applicationContext, remoteConfig.poToken
                )
                if (!ready) return@async TokenSetup(null, null, pluginDir)
                val vd = PoTokenMinter.fetchVisitorData(remoteConfig.poToken)
                val port = PotServer.start()
                Log.i(TAG, "Token setup: minter ready, visitorData=${vd != null}, potPort=$port")
                TokenSetup(vd, port, pluginDir)
            } catch (e: Exception) {
                Log.w(TAG, "Token setup failed (chain unaffected)", e)
                TokenSetup(null, null, pluginDir)
            }
        }

        var attemptNo = 0
        val totalEngines = 1 + orderedLanes.size + 4 // watchpage + yt-dlp lanes + sabr/newpipe/invidious/piped
        var dnsDead = false

        suspend fun nextStage(label: String) {
            attemptNo++
            onStage(
                if (attemptNo == 1) "Downloading video…"
                else "Trying another download engine ($attemptNo/$totalEngines)…"
            )
        }

        // ---- Engine 0: watch-page scrape (never waits for tokens) ----
        nextStage("watchpage")
        if (!EngineHealth.shouldSkip(context, "watchpage")) {
            try {
                prepareFreshAttempt()
                val downloaded = videoId != null &&
                    WatchPageEngine.tryDownload(context, videoId, dest, onProgress)
                if (downloaded) {
                    requireValidOutput("watchpage")
                    EngineHealth.recordSuccess(context, "watchpage")
                    Log.i(TAG, "Downloaded via watch-page scrape")
                    tokenSetupJob.cancel()
                    return@coroutineScope dest.absolutePath
                }
                EngineHealth.recordFailure(context, "watchpage", "no playable progressive stream")
                failures.add("watchpage: no playable progressive stream")
            } catch (e: Exception) {
                val msg = e.message?.take(140) ?: e.javaClass.simpleName
                Log.w(TAG, "watchpage failed: $msg")
                EngineHealth.recordFailure(context, "watchpage", msg)
                failures.add("watchpage: $msg")
            }
        } else {
            failures.add("watchpage: skipped (cooling down)")
        }

        // ---- Token + provider setup before the first yt-dlp lane ----
        // (Engine 0 already ran; this wait only gates lanes that use tokens.)
        var tokens: TokenSetup? = null
        val needsTokens = orderedLanes.any { it.wantsPoTokens }
        if (needsTokens) {
            if (!tokenSetupJob.isCompleted) onStage("Minting security token…")
            tokens = withTimeoutOrNull(75_000) { tokenSetupJob.await() }
            if (tokens == null) Log.w(TAG, "Token setup timed out — yt-dlp lanes run tokenless")
        } else {
            tokenSetupJob.cancel()
        }
        val potArg = tokens?.potPort?.let { PluginManager.providerExtractorArg(it) }

        // ---- Engines 1–7: yt-dlp lanes ----
        for (lane in orderedLanes) {
            if (dnsDead) break
            if (!lane.enabled(context)) {
                Log.i(TAG, "Skipping ${lane.label} (not applicable)")
                continue
            }
            if (EngineHealth.shouldSkip(context, lane.label)) {
                Log.i(TAG, "Skipping ${lane.label} (cooling down)")
                failures.add("${lane.label}: skipped (cooling down after repeated failures)")
                continue
            }
            nextStage(lane.label)
            try {
                prepareFreshAttempt()
                val poArgs = if (lane.wantsPoTokens && videoId != null && tokens?.visitorData != null) {
                    val clients = lane.base.playerClients
                        ?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }
                        .orEmpty()
                    PoTokenMinter.buildPoTokenArg(clients, videoId, tokens.visitorData)
                } else null
                YtDlpEngine.download(
                    context, url, dest,
                    lane.base.copy(
                        poTokenArgs = poArgs,
                        pluginDir = tokens?.pluginDir,
                        potProviderArg = potArg,
                    ),
                    onProgress,
                    onYtDlpOutput = { out ->
                        EngineHealth.scanOutput(
                            lane.label, out,
                            remoteConfig.killSignals,
                        )
                    },
                )
                requireValidOutput(lane.label)
                EngineHealth.recordSuccess(context, lane.label)
                Log.i(TAG, "Downloaded via ${lane.label}")
                tokenSetupJob.cancel()
                return@coroutineScope dest.absolutePath
            } catch (e: DrmProtectedException) {
                Log.w(TAG, "${lane.label}: DRM-gated formats — falling through")
                EngineHealth.recordFailure(context, lane.label, "drmFamilies")
                failures.add("${lane.label}: DRM-gated formats (falling through)")
            } catch (e: Exception) {
                val msg = e.message?.take(140) ?: e.javaClass.simpleName
                Log.w(TAG, "${lane.label} failed: $msg")
                EngineHealth.recordFailure(context, lane.label, msg)
                failures.add("${lane.label}: $msg")
                if (ResilientDns.looksLikeDnsFailure(e.message)) {
                    Log.w(TAG, "DNS-like failure — skipping remaining yt-dlp lanes")
                    dnsDead = true
                }
            }
        }

        // ---- Engine 8: SABR / ustreamer direct playback (fixed position) ----
        // YouTube's official-app playback path: serverAbrStreamingUrl + UMP.
        // Succeeds exactly where format URLs 403 without session tokens.
        // NOT governed by remote-config engineOrder (that only reorders the
        // yt-dlp lanes). SabrEngine returns false on any miss, so the chain
        // falls through to NewPipe.
        nextStage("sabr")
        if (!EngineHealth.shouldSkip(context, SabrEngine.LABEL)) {
            try {
                prepareFreshAttempt()
                val vid = videoId ?: throw IllegalStateException("Invalid YouTube URL")
                if (SabrEngine.tryDownload(context, vid, dest, onProgress)) {
                    requireValidOutput("SABR")
                    EngineHealth.recordSuccess(context, SabrEngine.LABEL)
                    Log.i(TAG, "Downloaded via SABR/ustreamer")
                    tokenSetupJob.cancel()
                    return@coroutineScope dest.absolutePath
                }
                EngineHealth.recordFailure(
                    context, SabrEngine.LABEL, "not a SABR session or incomplete media"
                )
                failures.add("sabr: not a SABR session or incomplete media")
            } catch (e: Exception) {
                val msg = e.message?.take(140) ?: e.javaClass.simpleName
                Log.w(TAG, "sabr failed: $msg")
                EngineHealth.recordFailure(context, SabrEngine.LABEL, msg)
                failures.add("sabr: $msg")
            }
        } else {
            failures.add("sabr: skipped (cooling down)")
        }

        // ---- Engine 9: NewPipeExtractor + DoH ----
        nextStage("newpipe")
        if (!EngineHealth.shouldSkip(context, "newpipe")) {
            try {
                prepareFreshAttempt()
                val vid = videoId ?: throw IllegalStateException("Invalid YouTube URL")
                val info = YoutubeIngest.fetchStreams(vid)
                val bestStream = info.bestMuxed ?: info.best
                    ?: throw IllegalStateException("No downloadable streams found")
                YoutubeIngest.downloadStream(context, bestStream.url, dest, onProgress)
                requireValidOutput("NewPipe")
                EngineHealth.recordSuccess(context, "newpipe")
                Log.i(TAG, "Downloaded via NewPipeExtractor")
                tokenSetupJob.cancel()
                return@coroutineScope dest.absolutePath
            } catch (e: Exception) {
                val msg = e.message?.take(140) ?: e.javaClass.simpleName
                Log.w(TAG, "NewPipeExtractor failed: $msg")
                EngineHealth.recordFailure(context, "newpipe", msg)
                failures.add("NewPipeExtractor: $msg")
            }
        } else {
            failures.add("NewPipeExtractor: skipped (cooling down)")
        }

        // ---- Engine 10: Invidious ----
        nextStage("invidious")
        if (!EngineHealth.shouldSkip(context, "invidious")) {
            try {
                prepareFreshAttempt()
                val vid = videoId ?: throw IllegalStateException("Invalid YouTube URL")
                InvidiousEngine.download(context, vid, dest, onProgress)
                requireValidOutput("Invidious")
                EngineHealth.recordSuccess(context, "invidious")
                Log.i(TAG, "Downloaded via Invidious")
                tokenSetupJob.cancel()
                return@coroutineScope dest.absolutePath
            } catch (e: Exception) {
                val msg = e.message?.take(140) ?: e.javaClass.simpleName
                Log.w(TAG, "Invidious failed: $msg")
                EngineHealth.recordFailure(context, "invidious", msg)
                failures.add("Invidious: $msg")
            }
        } else {
            failures.add("Invidious: skipped (cooling down)")
        }

        // ---- Engine 11: Piped (last resort) ----
        nextStage("piped")
        if (!EngineHealth.shouldSkip(context, "piped")) {
            try {
                prepareFreshAttempt()
                val vid = videoId ?: throw IllegalStateException("Invalid YouTube URL")
                PipedEngine.download(vid, dest, onProgress)
                requireValidOutput("Piped")
                EngineHealth.recordSuccess(context, "piped")
                Log.i(TAG, "Downloaded via Piped")
                tokenSetupJob.cancel()
                return@coroutineScope dest.absolutePath
            } catch (e: Exception) {
                val msg = e.message?.take(140) ?: e.javaClass.simpleName
                Log.w(TAG, "Piped failed: $msg")
                EngineHealth.recordFailure(context, "piped", msg)
                failures.add("Piped: $msg")
            }
        } else {
            failures.add("Piped: skipped (cooling down)")
        }

        val combined = "Download failed — every engine failed:\n" +
            failures.joinToString("\n") { "• $it" }
        val dnsHint =
            "Your phone couldn't resolve YouTube's server addresses (tried normal " +
                "DNS and secure DNS). Usually a VPN, the Private DNS setting, or a " +
                "firewall/ad-block app (RethinkDNS, NetGuard…) blocking ClipForge. " +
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
        }
    }

    /**
     * Applies the remote engine order to the yt-dlp lanes. Unknown labels in
     * the config are ignored; lanes missing from the config keep their
     * relative order at the end.
     */
    private fun orderLanes(order: List<String>): List<YtDlpLane> {
        if (order.isEmpty()) return YTDLP_LANES
        val rank = order.withIndex().associate { it.value to it.index }
        return YTDLP_LANES.sortedWith(
            compareBy(
                { rank[it.label] ?: Int.MAX_VALUE },
                { YTDLP_LANES.indexOf(it) },
            )
        )
    }

    /** Exposed for diagnostics: the canonical lane order. */
    fun laneLabels(): List<String> = YTDLP_LANES.map { it.label }
}
