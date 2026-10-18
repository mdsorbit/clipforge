package io.github.rustys90.clipforge.ingest

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException

/**
 * YouTube downloads via the Piped API — the last-resort engine.
 *
 * `GET {instance}/streams/{videoId}` returns `videoStreams` (muxed
 * progressive entries have `videoOnly=false`) and `audioStreams`.
 * Public instances are flaky (verified 2026-10-17: only 360p, zero
 * audio streams on the live instance), so this engine sits at the end
 * of the chain and fails gracefully.
 *
 * No API key.
 */
object PipedEngine {
    private const val TAG = "PipedEngine"

    private val INSTANCES = listOf(
        "https://api.piped.private.coffee",
        "https://pipedapi.kavin.rocks",
        "https://pipedapi.adminforge.de",
    )

    suspend fun download(
        videoId: String,
        dest: File,
        onProgress: (Float) -> Unit = {},
    ): String = withContext(Dispatchers.IO) {
        var lastError: Exception? = null
        for (instance in INSTANCES) {
            try {
                return@withContext downloadFromInstance(instance, videoId, dest, onProgress)
            } catch (e: Exception) {
                Log.w(TAG, "Instance $instance failed: ${e.message}")
                lastError = e
            }
        }
        throw IOException(
            "Piped: all ${INSTANCES.size} instances failed" +
                (lastError?.message?.let { " (last: $it)" } ?: "")
        )
    }

    private fun downloadFromInstance(
        instance: String,
        videoId: String,
        dest: File,
        onProgress: (Float) -> Unit,
    ): String {
        val req = Request.Builder()
            .url("$instance/streams/$videoId")
            .header("User-Agent", "ClipForge/1.8")
            .build()
        val json = sharedHttpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("streams API: HTTP ${resp.code}")
            JSONObject(resp.body?.string() ?: throw IOException("streams API: empty body"))
        }

        // Prefer a muxed (progressive, has audio) stream at the best quality.
        val muxed = parseVideoStreams(json.optJSONArray("videoStreams"))
            .filter { !it.videoOnly }
            .maxByOrNull { it.height }
        if (muxed != null) {
            Log.i(TAG, "Using muxed ${muxed.height}p from $instance")
            downloadUrl(muxed.url, dest, onProgress)
            return dest.absolutePath
        }

        // Else best video-only + best audio, muxed with FFmpeg.
        val videos = parseVideoStreams(json.optJSONArray("videoStreams"))
        val video = videos.maxByOrNull { it.height }
            ?: throw IOException("no video streams in API response")
        val audio = parseAudioStreams(json.optJSONArray("audioStreams"))
            .maxByOrNull { it.bitrate }
            ?: throw IOException("no audio streams in API response")
        Log.i(TAG, "Muxing adaptive ${video.height}p + audio from $instance")
        val tmpVideo = File(dest.parentFile, "pip_v_${System.currentTimeMillis()}.tmp")
        val tmpAudio = File(dest.parentFile, "pip_a_${System.currentTimeMillis()}.tmp")
        try {
            downloadUrl(video.url, tmpVideo) { p -> onProgress(p * 0.85f) }
            downloadUrl(audio.url, tmpAudio) { p -> onProgress(0.85f + p * 0.10f) }
            val session = com.arthenica.ffmpegkit.FFmpegKit.execute(
                "-y -i \"${tmpVideo.absolutePath}\" -i \"${tmpAudio.absolutePath}\" " +
                    "-c copy -map 0:v:0 -map 1:a:0 -shortest \"${dest.absolutePath}\""
            )
            if (!com.arthenica.ffmpegkit.ReturnCode.isSuccess(session.returnCode)) {
                throw IOException("FFmpeg mux failed")
            }
            onProgress(1f)
        } finally {
            tmpVideo.delete()
            tmpAudio.delete()
        }
        return dest.absolutePath
    }

    private data class VStream(val url: String, val height: Int, val videoOnly: Boolean)
    private data class AStream(val url: String, val bitrate: Int)

    private fun parseVideoStreams(arr: JSONArray?): List<VStream> {
        if (arr == null) return emptyList()
        val out = mutableListOf<VStream>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val url = o.optString("url").takeIf { it.isNotBlank() } ?: continue
            val height = Regex("(\\d+)p").find(o.optString("quality"))
                ?.groupValues?.get(1)?.toIntOrNull() ?: 0
            out.add(VStream(url, height, o.optBoolean("videoOnly", true)))
        }
        return out
    }

    private fun parseAudioStreams(arr: JSONArray?): List<AStream> {
        if (arr == null) return emptyList()
        val out = mutableListOf<AStream>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val url = o.optString("url").takeIf { it.isNotBlank() } ?: continue
            out.add(AStream(url, o.optInt("bitrate", 0)))
        }
        return out
    }

    private fun downloadUrl(url: String, dest: File, onProgress: (Float) -> Unit) {
        dest.parentFile?.mkdirs()
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "ClipForge/1.8")
            .build()
        sharedHttpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("media: HTTP ${resp.code}")
            val body = resp.body ?: throw IOException("media: empty body")
            val total = body.contentLength().takeIf { it > 0 }
            body.byteStream().use { input ->
                dest.outputStream().use { output ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
                        done += n
                        if (total != null) onProgress((done.toFloat() / total).coerceIn(0f, 1f))
                    }
                }
            }
        }
        if (!dest.exists() || dest.length() == 0L) throw IOException("media: empty file")
    }
}
