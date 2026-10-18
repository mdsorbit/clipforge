package io.github.rustys90.clipforge.ingest

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Engine 0 of the v1.9 download chain: scrape the watch page's embedded
 * `ytInitialPlayerResponse` JSON and download a progressive (muxed MP4) stream
 * directly.
 *
 * Clean-room implementation: no yt-dlp, no NewPipeExtractor, no deciphering.
 * It only uses plain-`url` progressive formats; ciphered entries and
 * DASH-only videos are misses left for later engines.
 *
 * The throttle probe is load-bearing: watch-page URLs carry an undeciphered
 * `n` parameter, and YouTube throttles those to ~70 KB/s. A throttled
 * "success" would stall the whole chain, so any URL probing below 150 KB/s
 * is treated as a miss.
 *
 * Never throws on a miss — returns false; [CancellationException] is the only
 * exception that propagates. [context] is currently unused (network goes
 * through the shared client); it is part of the chain's uniform engine
 * signature.
 */
object WatchPageEngine {
    private const val TAG = "WatchPageEngine"

    private const val PLAYER_RESPONSE_MARKER = "ytInitialPlayerResponse"
    private const val PLAYER_RESPONSE_MARKER_ALT = "window[\"ytInitialPlayerResponse\"]"

    /** Probe chunk: 256 KiB. */
    private const val PROBE_BYTES = 262_144L
    /** Probe floor: anything slower is considered throttled. */
    private const val MIN_PROBE_RATE_BYTES_PER_SEC = 150L * 1024L

    suspend fun tryDownload(
        context: Context,
        videoId: String,
        dest: File,
        onProgress: (Float) -> Unit = {},
    ): Boolean = withContext(Dispatchers.IO) {
        try {
            val cleanId = videoId.trim()
            if (cleanId.isEmpty()) {
                Log.i(TAG, "miss: empty video id")
                return@withContext false
            }

            val html = fetchWatchPage(cleanId) ?: return@withContext false
            val playerResponse = extractPlayerResponse(html)
            if (playerResponse == null) {
                Log.i(TAG, "miss [$cleanId]: ytInitialPlayerResponse not found")
                return@withContext false
            }

            val playability = playerResponse.optJSONObject("playabilityStatus")
                ?.optString("status").orEmpty()
            if (playability != "OK") {
                Log.i(TAG, "miss [$cleanId]: playabilityStatus=$playability")
                return@withContext false
            }

            val formats = playerResponse.optJSONObject("streamingData")
                ?.optJSONArray("formats")
            if (formats == null || formats.length() == 0) {
                Log.i(TAG, "miss [$cleanId]: no progressive formats (DASH-only)")
                return@withContext false
            }
            val chosen = pickFormat(formats)
            if (chosen == null) {
                Log.i(TAG, "miss [$cleanId]: no plain-URL video/mp4 format")
                return@withContext false
            }
            Log.i(TAG, "[$cleanId] picked itag=${chosen.itag} height=${chosen.height}p")

            val probeRate = throttleProbe(chosen.url)
            if (probeRate == null) {
                Log.i(TAG, "miss [$cleanId]: throttle probe failed")
                return@withContext false
            }
            Log.i(TAG, "[$cleanId] probe rate=${(probeRate / 1024).toLong()} KB/s")
            if (probeRate < MIN_PROBE_RATE_BYTES_PER_SEC) {
                Log.i(TAG, "miss [$cleanId]: URL throttled (<150 KB/s)")
                return@withContext false
            }

            YoutubeIngest.downloadStream(context, chosen.url, dest, onProgress)
            if (dest.exists() && dest.length() > 0) {
                Log.i(TAG, "[$cleanId] downloaded ${dest.length()} bytes")
                return@withContext true
            }
            Log.i(TAG, "miss [$cleanId]: dest missing or empty after download")
            false
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.i(TAG, "miss [$videoId]: ${e.javaClass.simpleName}: ${e.message}")
            false
        }
    }

    private fun fetchWatchPage(videoId: String): String? {
        val req = Request.Builder()
            .url("https://www.youtube.com/watch?v=$videoId")
            .build()
        sharedHttpClient.newCall(req).execute().use { resp ->
            if (resp.code != 200) {
                Log.i(TAG, "miss [$videoId]: watch page HTTP ${resp.code}")
                return null
            }
            val body = resp.body?.string()
            if (body.isNullOrEmpty()) {
                Log.i(TAG, "miss [$videoId]: watch page empty body")
                return null
            }
            return body
        }
    }

    /** One progressive MP4 format with a directly usable URL. */
    private data class FormatChoice(val url: String, val itag: Int, val height: Int)

    /** itag 22 (720p muxed) when present, else the tallest plain-URL MP4. */
    private fun pickFormat(formats: JSONArray): FormatChoice? {
        var tallest: FormatChoice? = null
        var itag22: FormatChoice? = null
        for (i in 0 until formats.length()) {
            val f = formats.optJSONObject(i) ?: continue
            // No deciphering here: entries without a plain `url` carry a
            // signatureCipher and are skipped.
            val url = f.optString("url").takeIf { it.isNotEmpty() } ?: continue
            if (!f.optString("mimeType").contains("video/mp4")) continue
            val choice = FormatChoice(url, f.optInt("itag", -1), f.optInt("height", 0))
            if (choice.itag == 22) itag22 = choice
            if (tallest == null || choice.height > tallest.height) tallest = choice
        }
        return itag22 ?: tallest
    }

    private fun extractPlayerResponse(html: String): JSONObject? {
        for (marker in listOf(PLAYER_RESPONSE_MARKER, PLAYER_RESPONSE_MARKER_ALT)) {
            val markerIdx = html.indexOf(marker)
            if (markerIdx < 0) continue
            val openIdx = html.indexOf('{', markerIdx + marker.length)
            if (openIdx < 0) continue
            val json = braceMatch(html, openIdx) ?: continue
            try {
                return JSONObject(json)
            } catch (e: Exception) {
                Log.i(TAG, "unparseable player response after marker \"$marker\"")
            }
        }
        return null
    }

    /**
     * Returns the balanced-brace substring starting at [openIdx], respecting
     * JSON string literals and backslash escapes; null when unbalanced.
     */
    private fun braceMatch(html: String, openIdx: Int): String? {
        var depth = 0
        var inString = false
        var escaped = false
        var i = openIdx
        while (i < html.length) {
            val c = html[i]
            if (inString) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
            } else {
                when (c) {
                    '"' -> inString = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) return html.substring(openIdx, i + 1)
                    }
                }
            }
            i++
        }
        return null
    }

    /**
     * Ranged GET of the first [PROBE_BYTES]; returns bytes/sec, or null on any
     * failure. Reads are capped at the probe chunk so a server that ignores
     * Range and returns the full body does not balloon the probe.
     */
    private fun throttleProbe(url: String): Double? {
        val req = Request.Builder()
            .url(url)
            .header("Range", "bytes=0-${PROBE_BYTES - 1}")
            .build()
        sharedHttpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val body = resp.body ?: return null
            var read = 0L
            val startNanos = System.nanoTime()
            body.byteStream().use { input ->
                val buf = ByteArray(32 * 1024)
                while (read < PROBE_BYTES) {
                    val want = minOf(buf.size.toLong(), PROBE_BYTES - read).toInt()
                    val n = input.read(buf, 0, want)
                    if (n < 0) break
                    read += n
                }
            }
            val elapsedSec = (System.nanoTime() - startNanos) / 1e9
            if (elapsedSec <= 0.0 || read <= 0) return null
            return read / elapsedSec
        }
    }
}
