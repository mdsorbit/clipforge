package io.github.rustys90.clipforge.ingest

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException

/**
 * YouTube downloads via the Invidious API — a fully independent,
 * server-side engine used as a late fallback in the download chain.
 *
 * Verified live 2026-10-17: `GET {instance}/api/v1/videos/{id}` returns
 * muxed `formatStreams` plus `adaptiveFormats` (up to 2160p) with direct
 * googlevideo URLs. Instance rotation is mandatory — public instances
 * come and go — so the API-enabled list is refreshed from
 * api.invidious.io/instances.json weekly and cached in SharedPreferences.
 *
 * No API key. AGPL-3.0 applies to the Invidious server software, not to
 * this client usage.
 */
object InvidiousEngine {
    private const val TAG = "InvidiousEngine"
    private const val PREFS = "invidious_engine"
    private const val KEY_INSTANCES = "instances_json"
    private const val KEY_INSTANCES_TS = "instances_ts"
    private const val INSTANCES_TTL_MS = 7L * 24 * 3600 * 1000

    /** Hard fallback when the instance list can't be refreshed. */
    private val FALLBACK_INSTANCES = listOf("https://invidious.f5.si")

    private data class StreamRef(
        val url: String,
        val height: Int,
        val isVideo: Boolean,
        /** Higher = better audio. */
        val audioRank: Int = 0,
    )

    /**
     * @return absolute path of the downloaded file.
     * @throws IOException when every instance failed.
     */
    suspend fun download(
        context: Context,
        videoId: String,
        dest: File,
        onProgress: (Float) -> Unit = {},
    ): String = withContext(Dispatchers.IO) {
        val instances = apiInstances(context)
        var lastError: Exception? = null
        for (instance in instances) {
            try {
                return@withContext downloadFromInstance(instance, videoId, dest, onProgress)
            } catch (e: Exception) {
                Log.w(TAG, "Instance $instance failed: ${e.message}")
                lastError = e
            }
        }
        throw IOException(
            "Invidious: all ${instances.size} instances failed" +
                (lastError?.message?.let { " (last: $it)" } ?: "")
        )
    }

    // ------------------------------------------------------------------

    private fun apiInstances(context: Context): List<String> {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val cached = prefs.getString(KEY_INSTANCES, null)
        val ts = prefs.getLong(KEY_INSTANCES_TS, 0)
        if (cached != null && System.currentTimeMillis() - ts < INSTANCES_TTL_MS) {
            val list = cached.split(",").filter { it.isNotBlank() }
            if (list.isNotEmpty()) return list
        }
        val fresh = try {
            fetchInstanceList()
        } catch (e: Exception) {
            Log.w(TAG, "Instance list refresh failed, using fallback", e)
            emptyList()
        }
        val result = (fresh + FALLBACK_INSTANCES).distinct()
        prefs.edit()
            .putString(KEY_INSTANCES, result.joinToString(","))
            .putLong(KEY_INSTANCES_TS, System.currentTimeMillis())
            .apply()
        return result
    }

    /** api.invidious.io/instances.json → hosts with api:true. */
    private fun fetchInstanceList(): List<String> {
        val req = Request.Builder()
            .url("https://api.invidious.io/instances.json")
            .header("User-Agent", "ClipForge/1.8")
            .build()
        sharedHttpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("instances.json: HTTP ${resp.code}")
            val body = resp.body?.string() ?: throw IOException("instances.json: empty body")
            val out = mutableListOf<String>()
            val arr = JSONArray(body)
            for (i in 0 until arr.length()) {
                val entry = arr.getJSONArray(i)
                val host = entry.getString(0)
                val info = entry.optJSONObject(1) ?: continue
                if (info.optBoolean("api", false)) {
                    out.add("https://$host")
                }
            }
            return out
        }
    }

    private fun downloadFromInstance(
        instance: String,
        videoId: String,
        dest: File,
        onProgress: (Float) -> Unit,
    ): String {
        val req = Request.Builder()
            .url("$instance/api/v1/videos/$videoId")
            .header("User-Agent", "ClipForge/1.8")
            .build()
        val json = sharedHttpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("video API: HTTP ${resp.code}")
            JSONObject(resp.body?.string() ?: throw IOException("video API: empty body"))
        }
        if (json.optString("type") == "error" || json.has("error")) {
            throw IOException("video API error: ${json.optString("error", "unknown")}")
        }

        // 1) Best muxed stream (simplest: single file, has audio).
        val muxed = parseMuxed(json.optJSONArray("formatStreams"))
            .maxByOrNull { it.height }
        if (muxed != null) {
            Log.i(TAG, "Using muxed ${muxed.height}p from $instance")
            downloadUrl(muxed.url, dest, onProgress)
            return dest.absolutePath
        }

        // 2) Best adaptive video + best adaptive audio, muxed with FFmpeg.
        val adaptive = parseAdaptive(json.optJSONArray("adaptiveFormats"))
        val video = adaptive.filter { it.isVideo }.maxByOrNull { it.height }
            ?: throw IOException("no playable streams in API response")
        val audio = adaptive.filter { !it.isVideo }.maxByOrNull { it.audioRank }
            ?: throw IOException("no audio stream in API response")
        Log.i(TAG, "Muxing adaptive ${video.height}p + audio from $instance")
        val tmpVideo = File(dest.parentFile, "inv_v_${System.currentTimeMillis()}.tmp")
        val tmpAudio = File(dest.parentFile, "inv_a_${System.currentTimeMillis()}.tmp")
        try {
            downloadUrl(video.url, tmpVideo) { p -> onProgress(p * 0.85f) }
            downloadUrl(audio.url, tmpAudio) { p -> onProgress(0.85f + p * 0.10f) }
            muxTo(tmpVideo, tmpAudio, dest)
            onProgress(1f)
        } finally {
            tmpVideo.delete()
            tmpAudio.delete()
        }
        return dest.absolutePath
    }

    private fun parseMuxed(arr: JSONArray?): List<StreamRef> {
        if (arr == null) return emptyList()
        val out = mutableListOf<StreamRef>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val url = o.optString("url").takeIf { it.isNotBlank() } ?: continue
            out.add(StreamRef(url, heightOf(o.optString("qualityLabel")), isVideo = true))
        }
        return out
    }

    private fun parseAdaptive(arr: JSONArray?): List<StreamRef> {
        if (arr == null) return emptyList()
        val out = mutableListOf<StreamRef>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val url = o.optString("url").takeIf { it.isNotBlank() } ?: continue
            val type = o.optString("type")
            when {
                type.startsWith("video") -> out.add(
                    StreamRef(url, heightOf(o.optString("qualityLabel")), isVideo = true)
                )
                type.startsWith("audio") -> out.add(
                    StreamRef(url, 0, isVideo = false, audioRank = audioRankOf(o))
                )
            }
        }
        return out
    }

    private fun heightOf(qualityLabel: String): Int =
        Regex("(\\d+)p").find(qualityLabel)?.groupValues?.get(1)?.toIntOrNull() ?: 0

    private fun audioRankOf(o: JSONObject): Int = when (o.optString("audioQuality")) {
        "HIGH" -> 3
        "MEDIUM" -> 2
        else -> if (o.optString("type").contains("opus")) 2 else 1
    }

    /** Downloads a URL to [dest] with real 0f..1f progress. */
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

    /** Stream-copy mux of separate video/audio into [dest]. */
    private fun muxTo(video: File, audio: File, dest: File) {
        dest.parentFile?.mkdirs()
        if (dest.exists()) dest.delete()
        val session = com.arthenica.ffmpegkit.FFmpegKit.execute(
            "-y -i \"${video.absolutePath}\" -i \"${audio.absolutePath}\" " +
                "-c copy -map 0:v:0 -map 1:a:0 -shortest \"${dest.absolutePath}\""
        )
        if (!com.arthenica.ffmpegkit.ReturnCode.isSuccess(session.returnCode)) {
            throw IOException("FFmpeg mux failed: ${session.failStackTrace?.take(200)}")
        }
        if (!dest.exists() || dest.length() == 0L) throw IOException("mux produced no file")
    }
}
