package com.clipforge.android.ingest

import android.content.Context
import android.util.Log

/**
 * Abstracts PO-token acquisition (Tier 0.2).
 *
 * The chain's yt-dlp lanes used to reach straight into [PoTokenMinter].
 * That hard coupling is gone: lanes ask a [TokenProvider], so token-less
 * builds/tests can plug in [NullTokenProvider] and the real on-device
 * minter lives behind [WebViewTokenProvider].
 */
interface TokenProvider {

    /**
     * Warms the provider (spins up the minter, fetches visitor data…).
     * Safe to call repeatedly; returns true when tokens can be served.
     */
    suspend fun warmUp(context: Context): Boolean

    /** Mints a player PO token bound to [videoId], or null when unavailable. */
    suspend fun getToken(videoId: String): String?

    /**
     * Builds the yt-dlp `--extractor-args` `po_token=<redacted> fragment for
     * [clientNames] (e.g. `web.gvs+…;web.player+…`), or null when tokens
     * aren't available. Pairs use `+`, never `=` (yt-dlp silently ignores
     * the `=` form).
     */
    suspend fun buildPoTokenArgs(clientNames: List<String>, videoId: String): String?
}

/**
 * The real on-device provider: wraps the existing [PoTokenMinter]
 * (hidden-WebView BotGuard minting). Warmup is the minter's `ensureReady`
 * plus the visitor-data fetch the chain used to do inline.
 */
class WebViewTokenProvider(
    private val constants: PoTokenConstants = PoTokenConstants(),
) : TokenProvider {

    private companion object {
        const val TAG = "WebViewTokenProvider"
    }

    @Volatile
    private var ready = false

    @Volatile
    private var visitorData: String? = null

    override suspend fun warmUp(context: Context): Boolean {
        val app = context.applicationContext
        ready = PoTokenMinter.ensureReady(app, constants)
        visitorData = if (ready) {
            // Self-healing player config (Tier 0.3): the WEB client version
            // YouTube expects on the visitor_id call rotates; read it from
            // the config instead of a hardcoded constant. Cheap in-memory
            // read — no network on this path.
            val webClientVersion =
                PlayerConfigProvider.get(app).client("WEB").clientVersion
            PoTokenMinter.fetchVisitorData(constants, webClientVersion)
        } else {
            null
        }
        Log.i(
            TAG,
            "warmUp: ready=$ready, visitorData=${visitorData != null}",
        )
        return ready
    }

    override suspend fun getToken(videoId: String): String? {
        if (!ready) return null
        return PoTokenMinter.mintPlayerToken(videoId)
    }

    override suspend fun buildPoTokenArgs(
        clientNames: List<String>,
        videoId: String,
    ): String? {
        val vd = visitorData ?: return null
        return PoTokenMinter.buildPoTokenArg(clientNames, videoId, vd)
    }
}

/** Token-free provider: every call is a graceful null. */
class NullTokenProvider : TokenProvider {
    override suspend fun warmUp(context: Context): Boolean = true
    override suspend fun getToken(videoId: String): String? = null
    override suspend fun buildPoTokenArgs(
        clientNames: List<String>,
        videoId: String,
    ): String? = null
}
