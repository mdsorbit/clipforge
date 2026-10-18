package io.github.rustys90.clipforge.ingest

import android.content.Context
import android.util.Log
import com.yausername.aria2c.Aria2c
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLException
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * YouTube downloader using yt-dlp (via youtubedl-android).
 * This is the same tool the desktop ClipForge app uses.
 *
 * More robust than NewPipeExtractor against YouTube's anti-bot measures.
 * Used by production apps: Seal, OmniDownloader, Grabbit.
 */
object YtDlpEngine {

    /**
     * One download strategy: which YouTube player clients yt-dlp should try
     * (different clients get different responses from YouTube's bot checks),
     * whether to use the aria2c external downloader, and whether to send
     * the user's saved login cookies.
     */
    data class DownloadStrategy(
        /** e.g. "android,android_vr,tv,web"; null = yt-dlp's default selection. */
        val playerClients: String? = null,
        val useAria2c: Boolean = true,
        /** Use the WebView-harvested YouTube login cookies (if present). */
        val useCookies: Boolean = false,
        /**
         * Full `po_token=<client>.<context>+<token>,...` fragment from
         * [PoTokenMinter.buildPoTokenArg]. Appended to --extractor-args when
         * non-null. NOTE: pairs use `+`, never `=` (yt-dlp silently ignores
         * the `=` form).
         */
        val poTokenArgs: String? = null,
        /** Directory of yt-dlp plugin files (our POT provider); --plugin-dirs. */
        val pluginDir: File? = null,
        /**
         * `youtubepot-clipforge:base_url=http://127.0.0.1:PORT` fragment for
         * --extractor-args; selects our localhost POT provider.
         */
        val potProviderArg: String? = null,
    )

    private const val TAG = "YtDlpEngine"

    // yt-dlp self-update throttle (Seal's #1 maintenance habit: anti-bot
    // fixes land in yt-dlp fastest, so track the stable channel).
    private const val PREFS_UPDATE = "ytdlp_update"
    private const val KEY_LAST_UPDATE = "last_update_ms"
    private const val UPDATE_INTERVAL_MS = 24L * 3600 * 1000

    @Volatile
    private var initialized = false
    @Volatile
    private var aria2cReady = false
    private val initLock = Any()

    /**
     * Initialize yt-dlp. Must be called before downloading.
     * Safe to call multiple times.
     */
    fun init(context: Context) {
        if (initialized) {
            maybeAutoUpdate(context.applicationContext)
            return
        }
        synchronized(initLock) {
            if (initialized) {
                maybeAutoUpdate(context.applicationContext)
                return
            }
            try {
                YoutubeDL.getInstance().init(context.applicationContext)
                // aria2c: multi-connection external downloader for yt-dlp
                // (segmented parallel fetches — the fastest download path)
                try {
                    Aria2c.getInstance().init(context.applicationContext)
                    aria2cReady = true
                    Log.i(TAG, "aria2c initialized")
                } catch (e: Exception) {
                    Log.w(TAG, "aria2c init failed, continuing without", e)
                }
                initialized = true
                Log.i(TAG, "yt-dlp initialized successfully")
                // Observe what actually executes: version, QuickJS presence,
                // and whether the JS solver is silently ignored. Fire-and-
                // forget; never blocks downloads.
                kotlin.concurrent.thread(name = "ytdlp-env-check", isDaemon = true) {
                    kotlinx.coroutines.runBlocking {
                        try {
                            JsRuntimeMonitor.check(context.applicationContext)
                        } catch (e: Exception) {
                            Log.w(TAG, "JsRuntimeMonitor check failed", e)
                        }
                    }
                }
                maybeAutoUpdate(context.applicationContext)
            } catch (e: YoutubeDLException) {
                Log.e(TAG, "Failed to initialize yt-dlp", e)
                throw IllegalStateException("Failed to initialize yt-dlp: ${e.message}", e)
            }
        }
    }

    /**
     * Fire-and-forget yt-dlp update to the stable channel, at most once
     * per 24h. Never blocks downloads; failures are logged, not thrown.
     */
    private fun maybeAutoUpdate(appContext: Context) {
        val prefs = appContext.getSharedPreferences(PREFS_UPDATE, Context.MODE_PRIVATE)
        val last = prefs.getLong(KEY_LAST_UPDATE, 0)
        if (System.currentTimeMillis() - last < UPDATE_INTERVAL_MS) return
        prefs.edit().putLong(KEY_LAST_UPDATE, System.currentTimeMillis()).apply()
        kotlin.concurrent.thread(name = "ytdlp-update", isDaemon = true) {
            try {
                val status = YoutubeDL.getInstance().updateYoutubeDL(
                    appContext,
                    com.yausername.youtubedl_android.YoutubeDL.UpdateChannel.STABLE,
                )
                Log.i(TAG, "yt-dlp auto-update: $status")
            } catch (e: Exception) {
                Log.w(TAG, "yt-dlp auto-update failed (continuing with bundled)", e)
            }
        }
    }

    /**
     * Get video info (title, duration, etc.) without downloading.
     */
    suspend fun getVideoInfo(context: Context, url: String): VideoMetadata =
        withContext(Dispatchers.IO) {
            init(context)
            try {
                val info = YoutubeDL.getInstance().getInfo(url)
                VideoMetadata(
                    title = info.title ?: "YouTube video",
                    durationSec = info.duration.toLong(),
                    thumbnailUrl = info.thumbnail ?: ""
                )
            } catch (e: Exception) {
                Log.e(TAG, "Failed to get video info", e)
                throw IllegalStateException("Could not read video info: ${e.message}", e)
            }
        }

    /**
     * Download a YouTube video.
     * @param url YouTube URL
     * @param dest Destination file (parent dirs will be created)
     * @param strategy which player clients to try and whether to use aria2c
     * @param onProgress Called with 0.0-1.0 progress
     * @param onYtDlpOutput Receives the combined stdout+stderr of the yt-dlp
     *   invocation (for kill-signal instrumentation by the caller)
     * @return The downloaded file
     * @throws DrmProtectedException when YouTube served DRM-gated formats
     */
    suspend fun download(
        context: Context,
        url: String,
        dest: File,
        strategy: DownloadStrategy = DownloadStrategy(),
        onProgress: (Float) -> Unit = {},
        onYtDlpOutput: (String) -> Unit = {},
    ): File = withContext(Dispatchers.IO) {
        init(context)
        dest.parentFile?.mkdirs()

        // Remove existing file if present
        if (dest.exists()) dest.delete()

        val request = YoutubeDLRequest(url).apply {
            // Output template - use the exact dest path
            addOption("-o", dest.absolutePath)
            // MAX QUALITY: best video + best audio merged, uncapped resolution
            // (`res` = min(h, w), so vertical 1080x1920 sources are kept),
            // codec preference AV1 -> VP9 -> H.264. Uncapped on purpose:
            // YouTube withholds top formats without PO tokens, so this
            // auto-upgrades to 4K when possible and degrades gracefully.
            addOption("-f", "bv*+ba/b")
            addOption("-S", "res,vcodec:av01")
            // Merge to MKV: VP9/AV1 + Opus are unsafe in MP4. The pipeline
            // probes with FFmpeg, so the intermediate container is free.
            addOption("--merge-output-format", "mkv")
            // No playlist
            addOption("--no-playlist")
            // Quiet but show progress
            addOption("--no-warnings")
            // Fetch DASH/HLS fragments concurrently (8 parallel connections,
            // Seal's default) instead of one sequential stream.
            addOption("--concurrent-fragments", "8")
            // Network resilience bundle (challenger sweep #5): the native
            // downloader is single-connection sequential, so a silently
            // throttled URL crawls forever. --throttled-rate turns silent
            // throttling into automatic re-extraction (fresh URLs) instead of
            // a crawl; --http-chunk-size enables chunked fetching that can
            // bypass per-connection throttling. Both are ignored when an
            // external downloader (aria2c) handles the transfer, so they are
            // safe to pass on every engine.
            addOption("--throttled-rate", "100K")
            addOption("--http-chunk-size", "10M")
            // Extractor tuning (single --extractor-args, ';'-separated):
            //  - player_client: which YouTube clients to try, in order
            //  - po_token: Proof-of-Origin tokens minted on-device by
            //    PoTokenMinter (config tokens beat provider-generated ones;
            //    pairs use '+', never '=' — the '=' form is silently ignored)
            //  - player_skip=webpage,configs: skip the slow webpage/config
            //    round-trips (innertube only — faster, fewer failure points)
            //  - skip=translated_subs: don't fetch auto-translated subtitles
            //  - fetch_pot=always: have yt-dlp mint PO tokens where it can
            //    (needs a 2025+ yt-dlp; the bundled one is Nov 2025+, and
            //    auto-update keeps it current — see init())
            buildString {
                strategy.playerClients?.let { append("player_client=$it;") }
                strategy.poTokenArgs?.let { append("$it;") }
                append("player_skip=webpage,configs;")
                append("skip=translated_subs;")
                append("fetch_pot=always")
            }.let { args -> addOption("--extractor-args", "youtube:$args") }
            // POT provider plumbing (§8): our on-device minter behind the
            // provider framework as the localhost backend. Inert until yt-dlp
            // asks for a token; config tokens above take precedence.
            strategy.potProviderArg?.let { addOption("--extractor-args", it) }
            // Plugin dir carrying our POT provider (pure-Python, stdlib only).
            strategy.pluginDir?.takeIf { it.isDirectory }?.let {
                addOption("--plugin-dirs", it.absolutePath)
            }
            // Authenticated requests dodge far more bot checks (Seal's
            // pattern: WebView-harvested cookies). Only when the user signed
            // in; never paired with the ios client (it ignores cookie files).
            if (strategy.useCookies && CookieAuth.hasCookies(context)) {
                addOption("--cookies", CookieAuth.cookiesFile(context).absolutePath)
            }
            // aria2c as external downloader: segmented multi-connection fetches.
            // Use exactly the documented pattern (--downloader libaria2c.so);
            // youtubedl-android injects the aria2c args itself
            // (--summary-interval, --ca-certificate). Custom downloader-args
            // risk breaking yt-dlp's arg parsing, so they stay out.
            if (strategy.useAria2c && aria2cReady) {
                addOption("--downloader", "libaria2c.so")
            }
        }

        try {
            // Execute is blocking; runs on IO dispatcher
            // Callback: (progress: Float 0-100, eta: Long, line: String) -> Unit
            val response = YoutubeDL.getInstance().execute(
                request,
                null, // processId (null = auto)
                { progress, _, _ ->
                    onProgress((progress / 100f).coerceIn(0f, 1f))
                    Unit
                }
            )

            // Observe the token/solver layer honestly: a silently-ignored JS
            // runtime or DRM-gated formats must surface, never pass quiet.
            val combinedOutput = buildString {
                append(response.out.orEmpty())
                append('\n')
                append(response.err.orEmpty())
            }
            JsRuntimeMonitor.scanOutput(combinedOutput)
            onYtDlpOutput(combinedOutput)
            if (JsRuntimeMonitor.looksDrmProtected(combinedOutput)) {
                Log.w(TAG, "DRM-gated formats detected (drmFamilies) — falling through")
                throw DrmProtectedException()
            }

            // Verify the download
            if (!dest.exists() || dest.length() == 0L) {
                throw IllegalStateException("Download completed but no file was created")
            }

            onProgress(1.0f)
            Log.i(TAG, "Download complete: ${dest.absolutePath} (${dest.length()} bytes)")
            dest
        } catch (e: Exception) {
            Log.e(TAG, "Download failed", e)
            // Clean up partial file
            if (dest.exists() && dest.length() == 0L) {
                dest.delete()
            }
            throw IllegalStateException("Download failed: ${e.message}", e)
        }
    }
}

/**
 * Basic video metadata from yt-dlp.
 */
data class VideoMetadata(
    val title: String,
    val durationSec: Long,
    val thumbnailUrl: String
)

/**
 * YouTube served DRM-gated formats for this request (Oct 2026 experiment:
 * `drmFamilies` in the player response, seen on logged-in tv-family
 * sessions). The formats are unplayable — the chain must fall through to
 * the next engine rather than fail the download.
 */
class DrmProtectedException : IllegalStateException("DRM-gated formats (drmFamilies)")
