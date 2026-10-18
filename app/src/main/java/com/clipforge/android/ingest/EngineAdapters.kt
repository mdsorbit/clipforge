package com.clipforge.android.ingest

import android.content.Context
import android.util.Log
import java.io.File

/**
 * [DownloadEngine] adapters for the existing 12-engine chain (Tier 0.2).
 *
 * No engine logic was rewritten here — each adapter is a thin wrapper that
 * translates the engine's native contract (Boolean/Exception/File) into
 * [DownloadOutcome]. The yt-dlp lane definitions moved here from
 * [DownloadChain] unchanged.
 */

/** One yt-dlp download strategy: which player clients, downloader, cookies. */
data class YtDlpLane(
    val label: String,
    val base: YtDlpEngine.DownloadStrategy,
    val enabled: (Context) -> Boolean = { true },
    /** Attach on-device PO tokens (android/web-family clients need them). */
    val wantsPoTokens: Boolean = false,
)

/** The canonical lane list: token-free lanes first, cookies last. */
val YTDLP_LANES = listOf(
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

/** Token-layer plumbing shared by the yt-dlp lanes. */
data class TokenSetup(
    val potPort: Int?,
    val pluginDir: File?,
    val killSignals: List<String> = emptyList(),
)

/** Mutable holder: the chain resolves [TokenSetup] lazily, lanes read it. */
class TokenBox {
    @Volatile
    var setup: TokenSetup? = null
}

private fun requireVideoId(videoId: String?): String? =
    videoId?.trim()?.takeIf { it.isNotEmpty() }

/** Engine 0: watch-page scrape → ytInitialPlayerResponse streamingData. */
class WatchPageEngineAdapter : DownloadEngine {
    override val id = "watchpage"
    override val orderGroup = 0

    override suspend fun download(
        context: Context,
        url: String,
        videoId: String?,
        dest: File,
        onProgress: (Float) -> Unit,
    ): DownloadOutcome {
        val vid = requireVideoId(videoId)
            ?: return DownloadOutcome.Miss("Invalid YouTube URL")
        return if (WatchPageEngine.tryDownload(context, vid, dest, onProgress)) {
            DownloadOutcome.Success
        } else {
            DownloadOutcome.Miss("no playable progressive stream")
        }
    }
}

/** Engines 1–7: one yt-dlp lane = one engine. */
class YtDlpLaneEngine(
    val lane: YtDlpLane,
    private val tokenBox: TokenBox,
    private val tokenProvider: TokenProvider,
) : DownloadEngine {

    override val id: String get() = lane.label
    override val orderGroup = 0
    override val needsTokens: Boolean get() = lane.wantsPoTokens

    override fun isApplicable(context: Context): Boolean = lane.enabled(context)

    override suspend fun download(
        context: Context,
        url: String,
        videoId: String?,
        dest: File,
        onProgress: (Float) -> Unit,
    ): DownloadOutcome {
        val tokens = tokenBox.setup
        val poArgs = if (lane.wantsPoTokens && videoId != null && tokens != null) {
            val clients = lane.base.playerClients
                ?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }
                .orEmpty()
            tokenProvider.buildPoTokenArgs(clients, videoId)
        } else {
            null
        }
        val potArg = tokens?.potPort?.let { PluginManager.providerExtractorArg(it) }
        // Throws on failure (DrmProtectedException for DRM-gated formats);
        // returns the file on success.
        YtDlpEngine.download(
            context, url, dest,
            lane.base.copy(
                poTokenArgs = poArgs,
                pluginDir = tokens?.pluginDir,
                potProviderArg = potArg,
            ),
            onProgress,
            onYtDlpOutput = { out ->
                EngineHealth.scanOutput(lane.label, out, tokens?.killSignals.orEmpty())
            },
        )
        return DownloadOutcome.Success
    }
}

/** Engine 8: SABR / ustreamer direct playback. Pinned position (group 1). */
class SabrEngineAdapter : DownloadEngine {
    override val id = SabrEngine.LABEL
    override val orderGroup = 1

    override suspend fun download(
        context: Context,
        url: String,
        videoId: String?,
        dest: File,
        onProgress: (Float) -> Unit,
    ): DownloadOutcome {
        val vid = requireVideoId(videoId)
            ?: return DownloadOutcome.Miss("Invalid YouTube URL")
        return if (SabrEngine.tryDownload(context, vid, dest, onProgress)) {
            DownloadOutcome.Success
        } else {
            DownloadOutcome.Miss("not a SABR session or incomplete media")
        }
    }
}

/** Engine 9: NewPipeExtractor + DoH. */
class NewPipeEngineAdapter : DownloadEngine {
    override val id = "newpipe"
    override val orderGroup = 2

    override suspend fun download(
        context: Context,
        url: String,
        videoId: String?,
        dest: File,
        onProgress: (Float) -> Unit,
    ): DownloadOutcome {
        val vid = requireVideoId(videoId)
            ?: return DownloadOutcome.Miss("Invalid YouTube URL")
        val info = YoutubeIngest.fetchStreams(vid)
        val bestStream = info.bestMuxed ?: info.best
            ?: return DownloadOutcome.Miss("No downloadable streams found")
        YoutubeIngest.downloadStream(context, bestStream.url, dest, onProgress)
        return DownloadOutcome.Success
    }
}

/** Engine 10: Invidious API, rotating instances. */
class InvidiousEngineAdapter : DownloadEngine {
    override val id = "invidious"
    override val orderGroup = 2

    override suspend fun download(
        context: Context,
        url: String,
        videoId: String?,
        dest: File,
        onProgress: (Float) -> Unit,
    ): DownloadOutcome {
        val vid = requireVideoId(videoId)
            ?: return DownloadOutcome.Miss("Invalid YouTube URL")
        InvidiousEngine.download(context, vid, dest, onProgress)
        return DownloadOutcome.Success
    }
}

/** Engine 11: Piped API, rotating instances (last resort). */
class PipedEngineAdapter : DownloadEngine {
    override val id = "piped"
    override val orderGroup = 2

    override suspend fun download(
        context: Context,
        url: String,
        videoId: String?,
        dest: File,
        onProgress: (Float) -> Unit,
    ): DownloadOutcome {
        val vid = requireVideoId(videoId)
            ?: return DownloadOutcome.Miss("Invalid YouTube URL")
        PipedEngine.download(vid, dest, onProgress)
        return DownloadOutcome.Success
    }
}

/**
 * Builds the full 12-engine roster in canonical order. The
 * [ClientFallbackStrategy] reorders (and filters) this list per attempt.
 */
fun buildEngineRoster(tokenBox: TokenBox, tokenProvider: TokenProvider): List<DownloadEngine> =
    buildList {
        add(WatchPageEngineAdapter())
        YTDLP_LANES.mapTo(this) { lane -> YtDlpLaneEngine(lane, tokenBox, tokenProvider) }
        add(SabrEngineAdapter())
        add(NewPipeEngineAdapter())
        add(InvidiousEngineAdapter())
        add(PipedEngineAdapter())
    }
