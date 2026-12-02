package io.github.rustys90.clipforge.ingest

// ---------------------------------------------------------------------------
// API notes (verified 2026-10-16 against TeamNewPipe/NewPipeExtractor v0.26.5
// sources; the module has NOT been compiled — Android SDK is still downloading).
//
// CONFIRMED from source:
//  - VideoStream getters: getResolution(), isVideoOnly(), getItag(), getBitrate().
//    The class also declares `width`, `height`, `fps` ints and `quality`, `codec`
//    strings as private fields populated from the YouTube ItagItem, so the
//    getters getHeight()/getFps()/getQuality()/getCodec() follow the same pattern
//    (source view was truncated just after getWidth(); flagged if a name differs).
//  - Stream base class: getUrl(), getFormat() (MediaFormat, has getName()).
//  - StreamExtractor: fetchPage(), getName(), getLength() (seconds, long),
//    getThumbnailUrl(), getVideoStreams(), getVideoOnlyStreams().
//  - NewPipe.getServiceByUrl(String) -> StreamingService;
//    service.getStreamExtractor(url) -> StreamExtractor.
//  - No network happens inside NewPipe.init(downloader); extraction network I/O
//    only occurs in fetchPage()/getVideoStreams(), which we confine to Dispatchers.IO.
//
// The extractor does not expose stream content lengths, so StreamOption.sizeBytes
// is always null at listing time; the real total is discovered from the
// Content-Length header during downloadStream().
// ---------------------------------------------------------------------------

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.exceptions.AgeRestrictedContentException
import org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException
import org.schabi.newpipe.extractor.exceptions.ExtractionException
import org.schabi.newpipe.extractor.exceptions.GeographicRestrictionException
import org.schabi.newpipe.extractor.exceptions.PrivateContentException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/** One downloadable video rendition. */
data class StreamOption(
    /** Direct media URL (time-limited; fetch fresh before each download). */
    val url: String,
    /** Video height in px, 0 when unknown. */
    val height: Int,
    /** Frames per second, 0 when unknown. */
    val fps: Int,
    /** Codec string, e.g. "avc1.640028", or "unknown". */
    val codec: String,
    /** Size in bytes when known; null until a download reveals Content-Length. */
    val sizeBytes: Long?,
    /** True when the stream carries no audio (needs muxing before use). */
    val isVideoOnly: Boolean,
    /** Human label, e.g. "1080p". */
    val qualityLabel: String,
)

/** Metadata + renditions for one YouTube video. */
data class VideoStreamInfo(
    val videoId: String,
    val title: String,
    val durationSec: Long,
    val thumbnailUrl: String,
    /**
     * Progressive (muxed, has audio) streams first by height desc, then
     * video-only streams by height desc.
     */
    val streams: List<StreamOption>,
) {
    /** Best rendition that already contains audio — simplest for direct download. */
    val bestMuxed: StreamOption? get() = streams.firstOrNull { !it.isVideoOnly }

    /** Highest rendition of any kind. */
    val best: StreamOption? get() = streams.firstOrNull()
}

/** Typed failures for [YoutubeIngest.fetchStreams]. */
sealed class VideoUnavailableException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause) {
    class NotFound(videoId: String) :
        VideoUnavailableException("Video not found or removed: $videoId")

    class Private(videoId: String) :
        VideoUnavailableException("Video is private: $videoId")

    class AgeRestricted(videoId: String) :
        VideoUnavailableException("Video is age-restricted and cannot be fetched: $videoId")

    class RegionBlocked(videoId: String) :
        VideoUnavailableException("Video is not available in this region: $videoId")

    class ExtractionFailed(videoId: String, cause: Throwable) :
        VideoUnavailableException("Could not read video info for $videoId: ${cause.message}", cause)
}

/** Base for [YoutubeIngest.downloadStream] failures. */
open class DownloadException(
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

/** The media server answered with a non-2xx status. */
class HttpDownloadException(
    val code: Int,
    val url: String,
) : DownloadException("Download failed: HTTP $code for $url")

/**
 * YouTube ingest: id parsing, stream listing, and resumable media download.
 *
 * All work runs on [Dispatchers.IO]; no network happens at import time or in
 * property initializers — [NewPipe.init] is deferred to the first
 * [fetchStreams] call. Stream URLs are time-limited: call [fetchStreams] again
 * before each download rather than caching URLs across sessions.
 */
object YoutubeIngest {

    private const val TAG = "YoutubeIngest"

    private val VIDEO_ID_RE = Regex("[A-Za-z0-9_-]{11}")

    private val YOUTUBE_HOSTS = setOf(
        "youtube.com", "www.youtube.com", "m.youtube.com",
        "youtu.be", "www.youtu.be",
        "youtube-nocookie.com", "www.youtube-nocookie.com"
    )

    private val initGuard = Any()

    @Volatile
    private var extractorReady = false

    private val downloader = NewPipeDownloader()

    private fun ensureExtractor() {
        if (extractorReady) return
        synchronized(initGuard) {
            if (!extractorReady) {
                // Set India localization (user is in India) for correct YouTube responses
                val localization = org.schabi.newpipe.extractor.localization.Localization("en", "IN")
                val contentCountry = org.schabi.newpipe.extractor.localization.ContentCountry("IN")
                NewPipe.init(downloader, localization, contentCountry)
                extractorReady = true
            }
        }
    }

    /**
     * Extracts the 11-char video id from a YouTube URL.
     * Handles watch?v=, youtu.be/, /shorts/, /embed/ forms. Returns null when
     * the URL is not a recognizable YouTube video link.
     */
    fun extractVideoId(url: String): String? {
        val raw = url.trim()
        if (raw.isEmpty() || raw.any { it.isWhitespace() }) return null
        return try {
            val normalized = if (raw.startsWith("www.", true) ||
                raw.startsWith("youtube.com/", true) ||
                raw.startsWith("youtu.be/", true) ||
                raw.startsWith("m.youtube.com/", true)
            ) "https://$raw" else raw
            val uri = java.net.URI(normalized)
            val host = uri.host?.lowercase()?.removeSuffix(".") ?: return null
            if (uri.scheme !in setOf("http", "https") || host !in YOUTUBE_HOSTS) return null
            val candidate = when {
                host == "youtu.be" || host == "www.youtu.be" ->
                    uri.path.trim('/').substringBefore('/')
                uri.path == "/watch" ->
                    uri.rawQuery?.split('&')?.firstNotNullOfOrNull { part ->
                        val pair = part.split('=', limit = 2)
                        if (pair.size == 2 && pair[0] == "v") pair[1] else null
                    }?.let { java.net.URLDecoder.decode(it, "UTF-8") }
                uri.path.startsWith("/shorts/") ->
                    uri.path.removePrefix("/shorts/").substringBefore('/')
                uri.path.startsWith("/embed/") ->
                    uri.path.removePrefix("/embed/").substringBefore('/')
                else -> null
            }
            candidate?.takeIf { VIDEO_ID_RE.matches(it) }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Resolves a video id to its metadata and downloadable renditions.
     *
     * @throws VideoUnavailableException.NotFound / .Private / .AgeRestricted /
     *   .RegionBlocked / .ExtractionFailed with the cause preserved.
     */
    suspend fun fetchStreams(videoId: String): VideoStreamInfo =
        withContext(Dispatchers.IO) {
            ensureExtractor()
            val watchUrl = "https://www.youtube.com/watch?v=$videoId"

            // Retry fetchPage on transient network failures (not content errors).
            // NOTE: extractor is only usable when fetchPage() actually
            // succeeded — reading streams from an unfetched extractor throws
            // the misleading "Page is not fetched" error, so track it.
            var lastError: Exception? = null
            var extractor: org.schabi.newpipe.extractor.stream.StreamExtractor? = null
            var fetched = false
            for (attempt in 1..3) {
                try {
                    val service = NewPipe.getServiceByUrl(watchUrl)
                    extractor = service.getStreamExtractor(watchUrl)
                    extractor.fetchPage()
                    lastError = null
                    fetched = true
                    break
                } catch (e: java.io.IOException) {
                    lastError = e
                    android.util.Log.w("YoutubeIngest", "fetchPage attempt $attempt failed, retrying", e)
                    if (attempt < 3) kotlinx.coroutines.delay(1000L * attempt)
                }
            }
            val ext: org.schabi.newpipe.extractor.stream.StreamExtractor =
                if (fetched && extractor != null) extractor
                else throw VideoUnavailableException.ExtractionFailed(
                    videoId,
                    lastError ?: java.io.IOException("fetchPage failed 3 times")
                )

            try {
                val options = (ext.videoStreams + ext.videoOnlyStreams)
                    .map { vs ->
                        StreamOption(
                            url = vs.url ?: "",
                            height = vs.height.coerceAtLeast(0),
                            fps = vs.fps.coerceAtLeast(0),
                            codec = vs.codec?.takeIf { it.isNotBlank() }
                                ?: vs.format?.name
                                ?: "unknown",
                            sizeBytes = null,
                            isVideoOnly = vs.isVideoOnly,
                            qualityLabel = vs.resolution.ifBlank {
                                vs.height.takeIf { it > 0 }?.let { "${it}p" } ?: "unknown"
                            },
                        )
                    }
                    .filter { it.url.isNotBlank() } // Skip streams with no URL
                    .sortedWith(
                        compareBy<StreamOption> { it.isVideoOnly } // muxed first
                            .thenByDescending { it.height }
                            .thenByDescending { it.fps }
                    )

                VideoStreamInfo(
                    videoId = videoId,
                    title = ext.name,
                    durationSec = ext.length,
                    thumbnailUrl = ext.thumbnails.firstOrNull()?.url ?: "",
                    streams = options,
                )
            } catch (e: PrivateContentException) {
                throw VideoUnavailableException.Private(videoId)
            } catch (e: AgeRestrictedContentException) {
                throw VideoUnavailableException.AgeRestricted(videoId)
            } catch (e: GeographicRestrictionException) {
                throw VideoUnavailableException.RegionBlocked(videoId)
            } catch (e: ContentNotAvailableException) {
                throw VideoUnavailableException.NotFound(videoId)
            } catch (e: ExtractionException) {
                throw VideoUnavailableException.ExtractionFailed(videoId, e)
            } catch (e: IOException) {
                // Transport failure while reading the page (not a video-state issue).
                throw VideoUnavailableException.ExtractionFailed(videoId, e)
            }
        }

    /**
     * Downloads a stream URL to [dest], resuming a partial file when the server
     * honors the Range header.
     *
     * Transport ladder (first win returns; every miss falls through cleanly):
     *  1. [AdaptiveDownloader] — our own slow-start + work-stealing ranged
     *     fetcher (no NDK, no Play Services).
     *  2. Cronet/QUIC one-shot via [CronetClient] — reliability on lossy
     *     mobile; skipped when Play Services are absent.
     *  3. The proven OkHttp resume loop (baseline; handles 416/range-ignored).
     *
     * @param onProgress invoked on the IO thread with 0f..1f as bytes accumulate;
     *   receives -1f while the total size is unknown, and 1f on completion.
     *   Callers updating UI must post to the main thread themselves.
     * @throws HttpDownloadException on non-2xx responses.
     * @throws DownloadException on transport failures.
     */
    suspend fun downloadStream(
        context: Context,
        streamUrl: String,
        dest: File,
        onProgress: (Float) -> Unit,
    ) {
        withContext(Dispatchers.IO) {
            dest.parentFile?.mkdirs()

            // Transport 1: adaptive ranged downloader. False on any miss.
            try {
                if (AdaptiveDownloader.download(streamUrl, dest, emptyMap(), onProgress)) {
                    Log.i(TAG, "downloadStream: adaptive downloader won")
                    return@withContext
                }
            } catch (e: Exception) {
                Log.w(TAG, "downloadStream: adaptive failed, falling through", e)
            }

            // Transport 2: Cronet/QUIC one-shot. Null engine (no Play Services)
            // or any failure → the OkHttp loop below. Media-fetch path only.
            var startAt = if (dest.exists()) dest.length() else 0L
            var retriedFresh = false
            try {
                val eng = CronetClient.engine(context)
                if (eng != null) {
                    val status = CronetClient.downloadToFile(
                        eng, streamUrl, dest, startAt, emptyMap(), onProgress
                    )
                    if ((status == 206 && startAt > 0) ||
                        (status in 200..299 && startAt == 0L)
                    ) {
                        Log.i(TAG, "downloadStream: cronet won (HTTP $status)")
                        return@withContext
                    }
                    Log.i(TAG, "downloadStream: cronet HTTP $status, OkHttp fallback")
                }
            } catch (e: Exception) {
                Log.w(TAG, "downloadStream: cronet failed, OkHttp fallback", e)
            }

            // Transport 3: OkHttp resume loop (baseline).
            while (true) {
                ensureActive()
                val requestBuilder = okhttp3.Request.Builder().url(streamUrl)
                if (startAt > 0) requestBuilder.header("Range", "bytes=$startAt-")

                try {
                    sharedHttpClient.newCall(requestBuilder.build()).execute().use { resp ->
                        when {
                            resp.code == 206 && startAt > 0 -> {
                                // Server honored the resume: append the remainder.
                                writeBody(resp, dest, append = true, base = startAt, onProgress)
                                return@withContext
                            }
                            resp.code in 200..299 -> {
                                // Fresh body (or server ignored Range): restart the file.
                                if (startAt > 0) {
                                    dest.delete()
                                    startAt = 0
                                }
                                writeBody(resp, dest, append = false, base = 0, onProgress)
                                return@withContext
                            }
                            resp.code == 416 && startAt > 0 && !retriedFresh -> {
                                // Range unsatisfiable: drop the partial file and restart once.
                                dest.delete()
                                startAt = 0
                                retriedFresh = true
                                // fall through to loop again without Range
                            }
                            else -> throw HttpDownloadException(resp.code, streamUrl)
                        }
                    }
                } catch (e: HttpDownloadException) {
                    throw e
                } catch (e: IOException) {
                    throw DownloadException("Download failed for $streamUrl: ${e.message}", e)
                }
            }
        }
    }

    private suspend fun CoroutineScope.writeBody(
        resp: okhttp3.Response,
        dest: File,
        append: Boolean,
        base: Long,
        onProgress: (Float) -> Unit,
    ) {
        val body = resp.body ?: throw DownloadException("Empty response body")
        val remaining = body.contentLength() // -1 when the server omits it
        val total = if (remaining > 0) base + remaining else -1L

        fun fraction(written: Long): Float =
            if (total > 0) (written.toFloat() / total).coerceIn(0f, 1f) else -1f

        var written = base
        onProgress(fraction(written))
        FileOutputStream(dest, append).use { out ->
            body.byteStream().use { input ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    ensureActive()
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    written += n
                    onProgress(fraction(written))
                }
            }
            out.fd.sync()
        }
        onProgress(1f)
    }
}
