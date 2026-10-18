package com.clipforge.android.ingest

import android.content.Context
import java.io.File

/**
 * The unified contract every download engine satisfies (Tier 0.2).
 *
 * Engines used to be ad-hoc call sites inside [DownloadChain]'s hardcoded
 * if/else chain. Now each engine is a [DownloadEngine] and the chain just
 * asks a [ClientFallbackStrategy] for the attempt order.
 */
interface DownloadEngine {

    /** Stable id used for health tracking, cooldowns and failure reports. */
    val id: String

    /**
     * Position group in the attempt order. The strategy health-orders
     * engines *within* a group but never moves an engine across groups:
     *  - 0: early lanes (watch-page scrape + yt-dlp lanes)
     *  - 1: SABR (pinned — the official app's path is position-sensitive:
     *    it must run after the yt-dlp lanes, before the third-party APIs)
     *  - 2: late lanes (NewPipe, Invidious, Piped)
     */
    val orderGroup: Int

    /** True when this engine wants PO tokens attached before it runs. */
    val needsTokens: Boolean get() = false

    /** Whether this engine can run at all (e.g. cookie lanes need sign-in). */
    fun isApplicable(context: Context): Boolean = true

    /**
     * Attempts the download, writing the media to [dest].
     *
     * @param url the original video URL.
     * @param videoId the extracted YouTube video id, or null when the URL
     *   didn't parse (engines that need it should return a clean [Miss]).
     * @param onProgress real 0f..1f progress of this attempt.
     * @return [DownloadOutcome.Success] when [dest] holds the media,
     *   [DownloadOutcome.Miss] for a clean miss (fall through to the next
     *   engine). Hard failures are thrown, as before.
     */
    suspend fun download(
        context: Context,
        url: String,
        videoId: String?,
        dest: File,
        onProgress: (Float) -> Unit,
    ): DownloadOutcome
}

/** The result of one engine attempt. */
sealed interface DownloadOutcome {
    /** [dest] holds the downloaded media. */
    data object Success : DownloadOutcome

    /** Clean miss — fall through to the next engine. */
    data class Miss(val reason: String) : DownloadOutcome
}
