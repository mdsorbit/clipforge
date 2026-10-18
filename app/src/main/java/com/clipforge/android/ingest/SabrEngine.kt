package com.clipforge.android.ingest

import android.content.Context
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.TimeZone
import java.util.TreeMap

/**
 * SABR / ustreamer direct-playback engine for the download chain.
 *
 * When YouTube serves SABR-only sessions (or regular format URLs 403 without
 * session tokens), the official app's actual playback path is:
 *
 *   /player response -> streamingData.serverAbrStreamingUrl
 *                     + streamingData.videoPlaybackUstreamerConfig
 *   -> POST protobuf UMP requests to the ustreamer endpoint
 *   -> reassemble media segments from the UMP response.
 *
 * This engine speaks that path directly, which kills the whole "format URL
 * 403s without session tokens" failure class.
 *
 * Protocol summary (researched from public sources; clean-room implementation,
 * no code copied):
 * - Request: HTTP POST to `serverAbrStreamingUrl` with a serialized SABR
 *   request protobuf. The body carries a timing block (startTimeMs selects the
 *   media window), the base64-decoded `videoPlaybackUstreamerConfig` bytes, the
 *   chosen playable video/audio itags, and an ANDROID client block.
 * - Response: UMP (Universal Media Protocol) framing — varint (type, size)
 *   part headers. Type 20 = media header (itag, init-segment flag, segment
 *   number, byte ranges), type 21 = media fragment (first byte = header id),
 *   type 22 = media end, 43 = redirect, 44 = server error. A body starting
 *   with "https" is a redirect: re-POST to the new URL.
 * - One request returns roughly a 5-second window per stream; the engine pages
 *   startTimeMs forward until the full duration is covered, then concatenates
 *   init segment + ordered media segments per track.
 *
 * Output contract:
 * - Best effort is a muxed file: video + audio tracks are assembled
 *   separately and stream-copy muxed with FFmpegKit (same pattern as
 *   InvidiousEngine) into [dest].
 * - If the mux fails or no audio track was available, [dest] gets the
 *   video-only track instead, and the miss is logged. Audio merging beyond
 *   that is the caller's job.
 * - Detection gate: if the /player response has no `serverAbrStreamingUrl` or
 *   no `videoPlaybackUstreamerConfig`, this is not a SABR session and the
 *   engine returns false immediately so the chain falls through.
 *
 * Graceful fall-through is the prime directive: any exception, unexpected
 * response shape, or protocol drift is logged and returns false. Media is
 * assembled into temp files and [dest] is only written on success, so a
 * failed run can never corrupt [dest]. [CancellationException] propagates.
 *
 * [context] is currently unused (network goes through the shared client); it
 * is part of the chain's uniform engine signature.
 */
object SabrEngine {

    private const val TAG = "SabrEngine"

    /** Engine label for DownloadChain / EngineHealth bookkeeping. */
    const val LABEL = "sabr"

    /**
     * InnerTube client identity, from [PlayerConfigProvider] (Tier 0.3).
     * The old hardcoded CLIENT_VERSION / SABR_UA constants live on as the
     * bundled defaults inside [PlayerConfigDefaults.android] — the config
     * can never be worse than what shipped before.
     */

    /** Media window requested per UMP round, in ms (attested behavior). */
    private const val WINDOW_MS = 5_000L

    /** Hard cap on UMP rounds: ~2h of media. Bounds a runaway loop. */
    private const val MAX_ROUNDS = 1_500

    /** Consecutive empty rounds before giving up on the tail. */
    private const val MAX_EMPTY_ROUNDS = 2

    /** Minimum assembled video bytes to call a download real. */
    private const val MIN_VIDEO_BYTES = 32L * 1024L

    /** Fraction of the timeline that must be requested for a success. */
    private const val MIN_TIMELINE_COVERAGE = 0.9f

    // UMP part types (wire constants).
    private const val PART_MEDIA_HEADER = 20
    private const val PART_MEDIA = 21
    private const val PART_MEDIA_END = 22
    private const val PART_REDIRECT = 43
    private const val PART_ERROR = 44

    suspend fun tryDownload(
        context: Context,
        videoId: String,
        dest: File,
        onProgress: (Float) -> Unit = {},
    ): Boolean = withContext(Dispatchers.IO) {
        try {
            val id = videoId.trim()
            if (id.isEmpty()) {
                Log.i(TAG, "miss: empty video id")
                return@withContext false
            }

            // ---- 1. /player response: detect a SABR session ----
            // Client identity comes from the self-healing player config
            // (Tier 0.3); the cheap network-free accessor keeps this off
            // the hot path.
            val client = PlayerConfigProvider.get(context).client("ANDROID")
            val player = fetchPlayer(id, client) ?: return@withContext false
            val streaming = player.optJSONObject("streamingData")
            val sabrUrl = streaming?.optString("serverAbrStreamingUrl").orEmpty()
            val ustreamerB64 = streaming?.optString("videoPlaybackUstreamerConfig").orEmpty()
            if (sabrUrl.isBlank() || ustreamerB64.isBlank()) {
                Log.i(TAG, "miss [$id]: not a SABR session " +
                    "(serverAbrStreamingUrl=${sabrUrl.isNotBlank()}, " +
                    "ustreamerConfig=${ustreamerB64.isNotBlank()})")
                return@withContext false
            }
            if (!sabrUrl.startsWith("https://")) {
                Log.i(TAG, "miss [$id]: unexpected ustreamer URL scheme")
                return@withContext false
            }
            val durationMs = player.optJSONObject("videoDetails")
                ?.optString("lengthSeconds")?.toLongOrNull()?.times(1_000L)
            if (durationMs == null || durationMs <= 0) {
                Log.i(TAG, "miss [$id]: no usable duration")
                return@withContext false
            }
            val ustreamerConfig = decodeBase64(ustreamerB64) ?: run {
                Log.i(TAG, "miss [$id]: ustreamerConfig not base64")
                return@withContext false
            }

            // ---- 2. Pick the best adaptive video + audio itags ----
            val (videoFmt, audioFmt) =
                pickFormats(streaming?.optJSONArray("adaptiveFormats")) ?: run {
                    Log.i(TAG, "miss [$id]: no playable adaptive formats")
                    return@withContext false
                }
            Log.i(TAG, "session [$id]: video itag ${videoFmt.itag} " +
                "(${videoFmt.height}p ${videoFmt.mimeType.substringBefore(';')}), " +
                "audio itag ${audioFmt?.itag ?: "none"}, ${durationMs / 1000}s")

            // ---- 3. Page the ustreamer until the timeline is covered ----
            val videoAsm = TrackAssembler(videoFmt.itag)
            val audioAsm = audioFmt?.let { TrackAssembler(it.itag) }
            var url = sabrUrl
            var offsetMs = 0L
            var round = 0
            var emptyRounds = 0
            val maxRounds = ((durationMs + WINDOW_MS - 1) / WINDOW_MS + 12)
                .toInt().coerceAtMost(MAX_ROUNDS)

            while (offsetMs < durationMs && round < maxRounds) {
                ensureActive()
                round++
                val reqBody = buildSabrRequest(videoFmt, audioFmt, ustreamerConfig, offsetMs, client)
                var outcome = postRound(url, reqBody, videoAsm, audioAsm, videoFmt.itag, audioFmt?.itag, client)
                if (outcome == null) {
                    // One retry for transient transport failures; a second
                    // failure fails the engine (fall-through, never a hang).
                    Log.w(TAG, "round $round: transport failure, retrying once")
                    outcome = postRound(url, reqBody, videoAsm, audioAsm, videoFmt.itag, audioFmt?.itag, client)
                }
                if (outcome == null) {
                    Log.w(TAG, "round $round: transport failed twice, giving up")
                    return@withContext false
                }
                when (outcome) {
                    is RoundOutcome.Fatal -> {
                        Log.w(TAG, "round $round: SABR_ERROR from server")
                        return@withContext false
                    }
                    is RoundOutcome.Redirect -> {
                        Log.i(TAG, "round $round: following ustreamer redirect")
                        url = outcome.url
                        continue // retry the same window at the new URL
                    }
                    is RoundOutcome.Media -> {
                        if (outcome.newBytes == 0L) emptyRounds++ else emptyRounds = 0
                        offsetMs += WINDOW_MS
                        onProgress(
                            (offsetMs.coerceAtMost(durationMs).toFloat() / durationMs)
                                .coerceIn(0f, 0.95f)
                        )
                        if (emptyRounds >= MAX_EMPTY_ROUNDS) {
                            Log.i(TAG, "round $round: server went quiet, stopping")
                            break
                        }
                    }
                }
            }

            // ---- 4. Validate, assemble, mux ----
            val timelineCovered = offsetMs >= (durationMs * MIN_TIMELINE_COVERAGE).toLong()
            if (!videoAsm.hasInit() || videoAsm.totalBytes() < MIN_VIDEO_BYTES || !timelineCovered) {
                Log.i(TAG, "miss [$id]: incomplete SABR media " +
                    "(init=${videoAsm.hasInit()}, bytes=${videoAsm.totalBytes()}, " +
                    "timeline=${offsetMs}ms of ${durationMs}ms)")
                return@withContext false
            }

            val parent = dest.parentFile ?: context.cacheDir
            parent.mkdirs()
            val tmpVideo = File.createTempFile("sabr_v_", extFor(videoFmt.mimeType, isAudio = false), parent)
            val tmpAudio = audioFmt?.let {
                File.createTempFile("sabr_a_", extFor(it.mimeType, isAudio = true), parent)
            }
            try {
                // Stream to disk (not via ByteArray) — avoids OOM on large videos
                tmpVideo.outputStream().use { videoAsm.assembleTo(it) }
                val audioReady = audioFmt != null && audioAsm != null && tmpAudio != null &&
                    audioAsm.hasInit() && audioAsm.totalBytes() > 0
                if (audioReady) {
                    val asm = audioAsm
                    val tmp = tmpAudio
                    if (asm != null && tmp != null) {
                        tmp.outputStream().use { asm.assembleTo(it) }
                    }
                }

                onProgress(0.96f)
                val muxed = if (audioReady && tmpAudio != null) muxAv(tmpVideo, tmpAudio, dest) else false
                if (!muxed) {
                    // Video-only fallback: still a playable file, audio merge
                    // left to the caller.
                    if (dest.exists()) dest.delete()
                    if (!tmpVideo.renameTo(dest)) tmpVideo.copyTo(dest, overwrite = true)
                    if (audioReady) Log.w(TAG, "mux failed [$id]: wrote video-only file")
                }
                if (!dest.exists() || dest.length() == 0L) {
                    Log.w(TAG, "no output file produced [$id]")
                    return@withContext false
                }
                onProgress(1f)
                Log.i(TAG, "downloaded [$id]: ${dest.length()} bytes " +
                    "(${if (muxed) "muxed A/V" else "video-only"})")
                true
            } finally {
                tmpVideo.delete()
                tmpAudio?.delete()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "SABR engine failed (falling through): ${e.message?.take(160)}")
            false
        }
    }

    // ------------------------------------------------------------------
    // /player fetch + format selection
    // ------------------------------------------------------------------

    private data class SabrFormat(
        val itag: Int,
        val mimeType: String,
        val lastModified: Long?,
        val drcString: String,
        val height: Int,
        val bitrate: Long,
    )

    private fun fetchPlayer(videoId: String, client: PlayerClientConfig): JSONObject? {
        // The InnerTube key from the self-healing player config (Tier 0.3).
        // Never logged: it travels in the URL query string.
        val key = client.apiKey
        val body = JSONObject()
            .put("videoId", videoId)
            .put("context", JSONObject().put("client", JSONObject()
                .put("clientName", client.clientName)
                .put("clientVersion", client.clientVersion)
                .put("androidSdkVersion", client.extras["androidSdkVersion"]?.toIntOrNull() ?: 30)
                .put("osName", client.extras["osName"] ?: "Android")
                .put("osVersion", client.extras["osVersion"] ?: "14")
                .put("hl", client.extras["hl"] ?: "en")
                .put("gl", client.extras["gl"] ?: "US")))
        val req = Request.Builder()
            .url("https://www.youtube.com/youtubei/v1/player?key=$key")
            .post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaTypeOrNull()))
            .build()
        sharedHttpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                Log.w(TAG, "player: HTTP ${resp.code}")
                return null
            }
            val json = try {
                JSONObject(resp.body?.string().orEmpty())
            } catch (e: Exception) {
                Log.w(TAG, "player: bad JSON")
                return null
            }
            val status = json.optJSONObject("playabilityStatus")?.optString("status")
            if (status != "OK") {
                Log.i(TAG, "player: playabilityStatus=$status")
                return null
            }
            return json
        }
    }

    private fun pickFormats(adaptive: JSONArray?): Pair<SabrFormat, SabrFormat?>? {
        if (adaptive == null) return null
        val videos = mutableListOf<SabrFormat>()
        val audios = mutableListOf<SabrFormat>()
        for (i in 0 until adaptive.length()) {
            val o = adaptive.optJSONObject(i) ?: continue
            val itag = o.optInt("itag", -1)
            if (itag < 0) continue
            val mime = o.optString("mimeType").orEmpty()
            if (mime.isBlank()) continue
            if ((o.optJSONArray("drmFamilies")?.length() ?: 0) > 0) continue // DRM: not playable
            val lastMod = o.optString("lastModified")
                .ifBlank { o.optString("lastChanged") }
                .toLongOrNull()
            val fmt = SabrFormat(
                itag = itag,
                mimeType = mime,
                lastModified = lastMod,
                drcString = o.optString("xtags", ""),
                height = o.optInt("height", 0),
                bitrate = o.optLong("bitrate", 0),
            )
            when {
                mime.startsWith("video/") -> videos.add(fmt)
                mime.startsWith("audio/") -> audios.add(fmt)
            }
        }
        val video = videos.maxWithOrNull(compareBy({ it.height }, { it.bitrate }))
            ?: return null
        val audio = audios
            .sortedWith(
                compareByDescending<SabrFormat> {
                    when (it.itag) { 140 -> 2; 139 -> 1; else -> 0 }
                }.thenByDescending { it.bitrate }
            )
            .firstOrNull()
        return video to audio
    }

    private fun decodeBase64(s: String): ByteArray? {
        for (flags in intArrayOf(Base64.DEFAULT, Base64.URL_SAFE)) {
            try {
                val out = Base64.decode(s, flags)
                if (out.isNotEmpty()) return out
            } catch (e: IllegalArgumentException) {
                // try the next alphabet
            }
        }
        return null
    }

    private fun extFor(mimeType: String, isAudio: Boolean): String = when {
        mimeType.contains("webm") -> ".webm"
        mimeType.contains("mp4") -> if (isAudio) ".m4a" else ".mp4"
        else -> ".bin"
    }

    // ------------------------------------------------------------------
    // SABR request (protobuf, clean-room writer)
    // ------------------------------------------------------------------

    /**
     * Minimal protobuf writer: varint + length-delimited fields only, which
     * is all the SABR request/response path needs.
     */
    private class ProtoWriter {
        private val out = ByteArrayOutputStream()
        fun varintField(field: Int, value: Long) {
            writeTag(field, 0)
            writeVarint(value)
        }
        fun bytesField(field: Int, bytes: ByteArray) {
            writeTag(field, 2)
            writeVarint(bytes.size.toLong())
            out.write(bytes)
        }
        fun stringField(field: Int, value: String) =
            bytesField(field, value.toByteArray(Charsets.UTF_8))
        fun messageField(field: Int, build: ProtoWriter.() -> Unit) {
            val nested = ProtoWriter()
            nested.build()
            bytesField(field, nested.bytes())
        }
        fun bytes(): ByteArray = out.toByteArray()
        private fun writeTag(field: Int, wireType: Int) =
            writeVarint(((field shl 3) or wireType).toLong())
        private fun writeVarint(value: Long) {
            var v = value
            while (true) {
                if (v and 0x7FL.inv() == 0L) {
                    out.write(v.toInt())
                    return
                }
                out.write(((v and 0x7F) or 0x80).toInt())
                v = v ushr 7
            }
        }
    }

    /**
     * Builds the UMP POST body: timing window + ustreamer config + playable
     * itags + ANDROID client block. Field numbers follow the public SABR
     * request schema (root: timing=1, config=5, playableAudioItag=16,
     * playableVideoItag=17, playerReq=19; itagData: itag=1, lastModified=2,
     * drcString=3; timingData: playerWidth=18, playerHeight=19, fiveInt=27,
     * startTime=28, reqInitTime=29, fiveInt2=34, relInitTime=36; clientMsg:
     * clientNumber=16, clientVersion=17, osName=18, osVersion=19, hl=21,
     * gl=22, utcOffsetMinutes=67, timeZone=80).
     */
    private fun buildSabrRequest(
        video: SabrFormat,
        audio: SabrFormat?,
        ustreamerConfig: ByteArray,
        offsetMs: Long,
        client: PlayerClientConfig,
    ): ByteArray {
        val root = ProtoWriter()
        root.messageField(1) { // timingData
            varintField(18, 1920) // playerWidth
            varintField(19, 1080) // playerHeight
            varintField(27, 5) // fiveInt (attested constant)
            varintField(28, offsetMs) // startTimeMs: media window start
            varintField(29, 0) // reqInitTime
            varintField(34, 5) // fiveInt2 (attested constant)
            varintField(36, 0) // relInitTime
        }
        root.bytesField(5, ustreamerConfig) // mediaCommonConfig from /player
        fun itagBytes(f: SabrFormat): ByteArray = ProtoWriter().apply {
            varintField(1, f.itag.toLong())
            f.lastModified?.let { varintField(2, it) }
            stringField(3, f.drcString)
        }.bytes()
        root.bytesField(17, itagBytes(video)) // playableVideoItag
        if (audio != null) root.bytesField(16, itagBytes(audio)) // playableAudioItag
        root.messageField(19) { // sourcePlayer
            messageField(1) { // clientMsg
                varintField(16, 3) // clientNumber: ANDROID
                stringField(17, client.clientVersion)
                stringField(18, client.extras["osName"] ?: "Android")
                stringField(19, client.extras["osVersion"] ?: "14")
                stringField(21, client.extras["hl"] ?: "en")
                stringField(22, client.extras["gl"] ?: "US")
                varintField(67, (TimeZone.getDefault().rawOffset / 60_000).toLong())
                stringField(80, TimeZone.getDefault().id)
            }
            // serviceIntegrityDimensions (POT): the field is expected present
            // by the server; prior implementations send single-byte
            // placeholders when no real proof-of-origin token is minted, and
            // the server does not validate the content. Kept for shape parity.
            messageField(2) {
                messageField(1) {
                    bytesField(1, byteArrayOf(1))
                    bytesField(2, byteArrayOf(1))
                }
            }
        }
        return root.bytes()
    }

    // ------------------------------------------------------------------
    // UMP response parsing (clean-room reader)
    // ------------------------------------------------------------------

    private data class UmpPart(val type: Int, val data: ByteArray)

    private data class MediaHeader(
        val headerId: Int,
        val itag: Int,
        val isInit: Boolean,
        val segmentNum: Int, // -1 when absent
    )

    private sealed interface RoundOutcome {
        data class Media(val newBytes: Long) : RoundOutcome
        data class Redirect(val url: String) : RoundOutcome
        data object Fatal : RoundOutcome
    }

    /**
     * UMP's varint: 1-5 byte length picked from the high bits of the first
     * byte (<128 -> 1, <192 -> 2, <224 -> 3, <240 -> 4, else 5 with a
     * little-endian uint32 payload).
     */
    private fun readUmpVarint(buf: ByteArray, pos: Int): Pair<Long, Int>? {
        if (pos >= buf.size) return null
        val b0 = buf[pos].toInt() and 0xFF
        val len = when {
            b0 < 128 -> 1
            b0 < 192 -> 2
            b0 < 224 -> 3
            b0 < 240 -> 4
            else -> 5
        }
        if (pos + len > buf.size) return null
        fun u8(i: Int) = (buf[pos + i].toInt() and 0xFF).toLong()
        val v: Long = when (len) {
            1 -> b0.toLong()
            2 -> (b0 and 0x3F).toLong() or (u8(1) shl 6)
            3 -> (b0 and 0x1F).toLong() or (u8(1) shl 5) or (u8(2) shl 13)
            4 -> (b0 and 0x0F).toLong() or (u8(1) shl 4) or (u8(2) shl 12) or (u8(3) shl 20)
            else -> u8(1) or (u8(2) shl 8) or (u8(3) shl 16) or (u8(4) shl 24)
        }
        return v to pos + len
    }

    private fun parseUmp(buf: ByteArray): List<UmpPart> {
        val parts = mutableListOf<UmpPart>()
        var pos = 0
        while (pos < buf.size) {
            val (type, p1) = readUmpVarint(buf, pos) ?: break
            val (size, p2) = readUmpVarint(buf, p1) ?: break
            if (type < 0 || size < 0 || size > buf.size) break
            if (p2 + size > buf.size) break // truncated tail: stop, don't guess
            parts.add(UmpPart(type.toInt(), buf.copyOfRange(p2, (p2 + size).toInt())))
            pos = (p2 + size).toInt()
        }
        return parts
    }

    /** Minimal protobuf field scanner: collects varint fields by number. */
    private class ProtoScanner(private val buf: ByteArray) {
        val varints = mutableMapOf<Int, Long>()
        var ok = true

        fun scan() {
            var pos = 0
            while (pos < buf.size && ok) {
                val tag = readVarint(pos) ?: run { ok = false; return }
                pos = tag.second
                val field = (tag.first shr 3).toInt()
                when ((tag.first and 7).toInt()) {
                    0 -> {
                        val v = readVarint(pos) ?: run { ok = false; return }
                        varints[field] = v.first
                        pos = v.second
                    }
                    1 -> pos += 8
                    2 -> {
                        val v = readVarint(pos) ?: run { ok = false; return }
                        val len = v.first
                        pos = v.second
                        if (len < 0 || len > buf.size || pos + len > buf.size) {
                            ok = false
                            return
                        }
                        pos += len.toInt()
                    }
                    5 -> pos += 4
                    else -> {
                        ok = false
                        return
                    }
                }
            }
        }

        private fun readVarint(pos: Int): Pair<Long, Int>? {
            var result = 0L
            var shift = 0
            var p = pos
            while (p < buf.size && shift < 64) {
                val b = buf[p++].toInt() and 0xFF
                result = result or ((b and 0x7F).toLong() shl shift)
                if (b and 0x80 == 0) return result to p
                shift += 7
            }
            return null
        }
    }

    /** MediaHeader fields: header_id=1, itag=3, is_initialization_segment=8, segment_num=9. */
    private fun decodeMediaHeader(data: ByteArray): MediaHeader? {
        val s = ProtoScanner(data)
        s.scan()
        if (!s.ok) return null
        val headerId = s.varints[1]?.toInt() ?: return null
        val itag = s.varints[3]?.toInt() ?: return null
        return MediaHeader(
            headerId = headerId,
            itag = itag,
            isInit = (s.varints[8] ?: 0L) != 0L,
            segmentNum = s.varints[9]?.toInt() ?: -1,
        )
    }

    /** Pulls an https:// URL out of a redirect payload, or null. */
    private fun extractRedirectUrl(data: ByteArray): String? {
        val text = String(data, Charsets.ISO_8859_1)
        val start = text.indexOf("https://")
        if (start < 0) return null
        var end = start
        while (end < text.length) {
            val c = text[end]
            if (c.code < 0x21 || c.code > 0x7E || c == '"' || c == '\'' || c == '\\') break
            end++
        }
        val url = text.substring(start, end)
        if (url.length < 12) return null
        val host = try {
            url.toHttpUrlOrNull()?.host
        } catch (e: Exception) {
            null
        } ?: return null
        // Only follow redirects back into Google's video infrastructure.
        if (!host.endsWith("googlevideo.com") && !host.endsWith("youtube.com") &&
            !host.endsWith("googleapis.com")
        ) {
            return null
        }
        return url
    }

    private fun postOnce(url: String, body: ByteArray, client: PlayerClientConfig): ByteArray? {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", client.userAgent)
            // No Content-Type: matches the attested working request shape
            // (raw protobuf body, app UA header only).
            .post(body.toRequestBody(null))
            .build()
        sharedHttpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                Log.w(TAG, "ustreamer: HTTP ${resp.code}")
                return null
            }
            val bytes = try {
                resp.body?.bytes()
            } catch (e: Exception) {
                Log.w(TAG, "ustreamer: body read failed: ${e.message?.take(80)}")
                return null
            } ?: run {
                Log.w(TAG, "ustreamer: empty body")
                return null
            }
            if (bytes.size < 64) Log.i(TAG, "ustreamer: small response (${bytes.size}b)")
            return bytes
        }
    }

    /**
     * POSTs one UMP round, following redirect-only bodies (ASCII "https...")
     * and type-43 SABR_REDIRECT parts. Returns the round outcome; any
     * transport failure is Fatal-with-null (caller treats null as miss).
     */
    private fun postRound(
        url: String,
        body: ByteArray,
        videoAsm: TrackAssembler,
        audioAsm: TrackAssembler?,
        videoItag: Int,
        audioItag: Int?,
        client: PlayerClientConfig,
    ): RoundOutcome? {
        var current = url
        repeat(3) {
            val bytes = postOnce(current, body, client) ?: return null
            val outcome = ingestRound(bytes, videoAsm, audioAsm, videoItag, audioItag)
                ?: return null
            when (outcome) {
                is RoundOutcome.Redirect -> {
                    Log.i(TAG, "ustreamer: redirecting request")
                    current = outcome.url
                }
                else -> return outcome
            }
        }
        Log.w(TAG, "ustreamer: too many redirects")
        return null
    }

    /**
     * Parses one UMP response body into the track assemblers.
     * Two passes: headers first, then fragments (matched by header id).
     */
    private fun ingestRound(
        bytes: ByteArray,
        videoAsm: TrackAssembler,
        audioAsm: TrackAssembler?,
        videoItag: Int,
        audioItag: Int?,
    ): RoundOutcome? {
        // Redirect-only body: raw ASCII URL, not UMP.
        if (bytes.size >= 8 &&
            bytes[0] == 'h'.code.toByte() && bytes[1] == 't'.code.toByte() &&
            bytes[2] == 't'.code.toByte() && bytes[3] == 'p'.code.toByte() &&
            bytes[4] == 's'.code.toByte()
        ) {
            val url = extractRedirectUrl(bytes) ?: return null
            return RoundOutcome.Redirect(url)
        }

        val parts = parseUmp(bytes)
        if (parts.isEmpty()) {
            Log.i(TAG, "ustreamer: no UMP parts in ${bytes.size}b response")
            return RoundOutcome.Media(0)
        }

        val headers = mutableMapOf<Int, MediaHeader>()
        for (p in parts) {
            when (p.type) {
                PART_ERROR -> return RoundOutcome.Fatal
                PART_REDIRECT -> {
                    val url = extractRedirectUrl(p.data)
                    if (url != null) return RoundOutcome.Redirect(url)
                }
                PART_MEDIA_HEADER -> {
                    decodeMediaHeader(p.data)?.let { headers[it.headerId] = it }
                }
            }
        }

        var newBytes = 0L
        for (p in parts) {
            if (p.type != PART_MEDIA || p.data.size < 2) continue
            val headerId = p.data[0].toInt() and 0xFF
            val header = headers[headerId] ?: continue
            val asm = when (header.itag) {
                videoItag -> videoAsm
                audioItag -> audioAsm
                else -> null
            } ?: continue
            val payload = p.data.copyOfRange(1, p.data.size)
            if (asm.addFragment(header, payload)) newBytes += payload.size
        }
        return RoundOutcome.Media(newBytes)
    }

    // ------------------------------------------------------------------
    // Track assembly + mux
    // ------------------------------------------------------------------

    /**
     * Accumulates one track across UMP rounds: init segment + ordered media
     * segments keyed by segment number (deduplicated, so overlapping windows
     * from adjacent rounds can't double-write frames).
     */
    private class TrackAssembler(val itag: Int) {
        private var init: ByteArray? = null
        private val segments = TreeMap<Int, ByteArray>()
        private var arrivalSeq = 0
        private var segBytes = 0L

        /** @return true when the fragment contributed new data. */
        fun addFragment(header: MediaHeader, payload: ByteArray): Boolean {
            if (payload.isEmpty()) return false
            if (header.isInit) {
                init = payload
                return true
            }
            val key = if (header.segmentNum >= 0) header.segmentNum else Int.MAX_VALUE - arrivalSeq++
            if (segments.containsKey(key)) return false
            segments[key] = payload
            segBytes += payload.size
            return true
        }

        fun hasInit(): Boolean = init != null
        fun totalBytes(): Long = segBytes + (init?.size ?: 0)

        fun assemble(): ByteArray {
            val out = ByteArrayOutputStream()
            init?.let { out.write(it) }
            for ((_, seg) in segments) out.write(seg)
            return out.toByteArray()
        }

        /** Stream assembly directly to disk — avoids OOM on large videos
         * by never holding the full file in heap memory. */
        fun assembleTo(out: java.io.OutputStream) {
            init?.let { out.write(it) }
            for ((_, seg) in segments) out.write(seg)
            out.flush()
        }
    }

    /** Stream-copy mux of the assembled tracks into [dest] (MKV). */
    private fun muxAv(video: File, audio: File, dest: File): Boolean {
        return try {
            dest.parentFile?.mkdirs()
            if (dest.exists()) dest.delete()
            val session = com.arthenica.ffmpegkit.FFmpegKit.execute(
                "-y -i \"${video.absolutePath}\" -i \"${audio.absolutePath}\" " +
                    "-c copy -map 0:v:0 -map 1:a:0 -shortest \"${dest.absolutePath}\""
            )
            if (!com.arthenica.ffmpegkit.ReturnCode.isSuccess(session.returnCode)) {
                Log.w(TAG, "FFmpeg mux failed: ${session.failStackTrace?.take(160)}")
                return false
            }
            dest.exists() && dest.length() > 0
        } catch (e: Exception) {
            Log.w(TAG, "FFmpeg mux exception: ${e.message?.take(120)}")
            false
        }
    }
}
