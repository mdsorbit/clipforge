package io.github.rustys90.clipforge.video

import android.content.Context
import android.util.Log
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFmpegKitConfig
import com.arthenica.ffmpegkit.FFprobeKit
import com.arthenica.ffmpegkit.ReturnCode
import com.arthenica.ffmpegkit.Statistics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.resume

/**
 * VideoEngine wraps ffmpeg-kit for all video operations:
 * - Proxy generation (720p preview)
 * - Audio extraction (16kHz mono WAV for whisper)
 * - Waveform data generation
 * - Clip cutting (30/45/60s segments)
 * - Caption burn-in (ASS subtitles)
 * - Vertical export (1080x1920)
 *
 * Mirrors the desktop app's FFmpeg usage.
 */
class VideoEngine(private val context: Context) {

    companion object {
        private const val TAG = "VideoEngine"

        /** Broadcast-standard loudness for shorts (-14 LUFS, single pass). */
        const val AUDIO_FILTER = "loudnorm=I=-14:TP=-1:LRA=11"

        /**
         * Magic-bytes sanity check for media files. A native segfault inside
         * FFprobe/FFmpeg on a malformed file cannot be caught in Kotlin, so
         * callers must validate before probing.
         */
        fun looksLikeMedia(file: File): Boolean {
            if (!file.isFile || file.length() < 1024) return false
            return try {
                val head = ByteArray(12)
                java.io.FileInputStream(file).use { it.read(head) }
                fun c(i: Int): Byte = head[i]
                val ftyp = c(4) == 'f'.code.toByte() && c(5) == 't'.code.toByte() &&
                           c(6) == 'y'.code.toByte() && c(7) == 'p'.code.toByte()
                val ebml = c(0) == 0x1A.toByte() && c(1) == 0x45.toByte()
                val id3 = c(0) == 'I'.code.toByte() && c(1) == 'D'.code.toByte() &&
                          c(2) == '3'.code.toByte()
                val mp3sync = c(0) == 0xFF.toByte() && (c(1).toInt() and 0xE0) == 0xE0
                ftyp || ebml || id3 || mp3sync
            } catch (_: Exception) {
                false
            }
        }
    }

    data class VideoInfo(
        val durationMs: Long,
        val width: Int,
        val height: Int,
        val fps: Double,
        val hasAudio: Boolean
    )

    data class ExportProgress(
        val timeMs: Long,
        val sizeBytes: Long,
        val bitrateKbps: Double,
        val speed: Float
    )

    /**
     * Get video metadata via FFprobe.
     */
    suspend fun getVideoInfo(inputPath: String): VideoInfo? = withContext(Dispatchers.IO) {
        // Magic-bytes sanity check FIRST: a native segfault inside FFprobe on a
        // malformed file cannot be caught in Kotlin, so never hand it garbage.
        if (!looksLikeMedia(File(inputPath))) {
            Log.w(TAG, "getVideoInfo: not a media file, skipping probe: $inputPath")
            return@withContext null
        }
        try {
            val session = FFprobeKit.getMediaInformation(inputPath)
            val info = session.mediaInformation ?: return@withContext null

            val durationMs = ((info.duration?.toDoubleOrNull() ?: 0.0) * 1000).toLong()
            var width = 0
            var height = 0
            var fps = 0.0
            var hasAudio = false

            for (stream in info.streams) {
                when (stream.type) {
                    "video" -> {
                        width = stream.width.toInt()
                        height = stream.height.toInt()
                        fps = stream.averageFrameRate?.let {
                            val parts = it.split("/")
                            if (parts.size == 2) {
                                val num = parts[0].toDoubleOrNull() ?: 0.0
                                val den = parts[1].toDoubleOrNull() ?: 1.0
                                if (den > 0) num / den else 0.0
                            } else 0.0
                        } ?: 0.0
                    }
                    "audio" -> hasAudio = true
                }
            }

            VideoInfo(durationMs, width, height, fps, hasAudio)
        } catch (e: Exception) {
            Log.e(TAG, "getVideoInfo failed", e)
            null
        }
    }

    /**
     * Pick the best available H.264 video encoder once per process.
     * Prefers h264_mediacodec (hardware, 3-10x faster, no GPL taint —
     * included in every ffmpegkit-maintained variant), falls back to
     * libx264 (only in -gpl builds), then mpeg4 as a last resort.
     */
    @Volatile
    private var cachedVideoEncoder: String? = null

    private suspend fun videoEncoder(): String = withContext(Dispatchers.IO) {
        cachedVideoEncoder?.let { return@withContext it }
        val enc = try {
            val session = FFmpegKit.execute("-hide_banner -encoders")
            val logs = session.allLogsAsString ?: ""
            when {
                logs.contains("h264_mediacodec") -> "h264_mediacodec"
                logs.contains("libx264") -> "libx264"
                else -> "mpeg4"
            }
        } catch (e: Exception) {
            Log.w(TAG, "Encoder probe failed, using mpeg4", e)
            "mpeg4"
        }
        cachedVideoEncoder = enc
        Log.i(TAG, "Selected video encoder: $enc")
        enc
    }

    /** Codec args for the selected encoder at the given target bitrate. */
    private fun encoderArgs(encoder: String, bitrate: String): String = when (encoder) {
        "h264_mediacodec" -> "-c:v h264_mediacodec -b:v $bitrate"
        "libx264" -> "-c:v libx264 -preset medium -crf 23"
        else -> "-c:v mpeg4 -q:v 5"
    }

    /**
     * Generate a 720p proxy for fast preview (mirrors desktop's proxy step).
     */
    suspend fun generateProxy(
        inputPath: String,
        outputPath: String,
        onProgress: (Float) -> Unit = {}
    ): Boolean {
        val enc = videoEncoder()
        val cmd = "-y -i \"$inputPath\" -vf scale=1280:-2 ${encoderArgs(enc, "4M")} " +
                "-c:a aac -b:a 128k \"$outputPath\""
        return execute(cmd, onProgress)
    }

    /**
     * Extract 16kHz mono WAV for whisper transcription.
     */
    suspend fun extractAudioForTranscription(
        inputPath: String,
        outputPath: String,
        onProgress: (Float) -> Unit = {}
    ): Boolean {
        val cmd = "-y -i \"$inputPath\" -vn -ar 16000 -ac 1 -c:a pcm_s16le \"$outputPath\""
        return execute(cmd, onProgress)
    }

    /**
     * Generate waveform peaks for the UI (downsampled amplitude data).
     * Returns normalized peaks (0.0-1.0), one per ~100ms.
     */
    suspend fun generateWaveform(
        inputPath: String,
        peaksCount: Int = 500
    ): FloatArray = withContext(Dispatchers.IO) {
        try {
            // Extract raw audio stats via astats filter to a temp file
            val tmpFile = File(context.cacheDir, "waveform_${System.currentTimeMillis()}.txt")
            val cmd = "-y -i \"$inputPath\" -vn -af " +
                    "\"aresample=8000,astats=metadata=1:reset=1,ametadata=print:key=lavfi.astats.Overall.Peak_level:file='${tmpFile.absolutePath}'\" " +
                    "-f null -"
            execute(cmd)

            val peaks = mutableListOf<Float>()
            if (tmpFile.exists()) {
                tmpFile.forEachLine { line ->
                    // Parse peak levels from metadata output
                    val match = Regex("lavfi\\.astats\\.Overall\\.Peak_level=(-?[\\d.]+)").find(line)
                    match?.let {
                        val db = it.groupValues[1].toFloatOrNull() ?: -60f
                        // Convert dB to linear 0-1 (approx)
                        val linear = if (db <= -60) 0f else Math.pow(10.0, (db / 20.0)).toFloat().coerceIn(0f, 1f)
                        peaks.add(linear)
                    }
                }
                tmpFile.delete()
            }

            // Downsample to requested count
            if (peaks.isEmpty()) return@withContext FloatArray(peaksCount) { 0f }
            val result = FloatArray(peaksCount)
            for (i in 0 until peaksCount) {
                val srcIdx = (i.toFloat() / peaksCount * peaks.size).toInt().coerceIn(0, peaks.size - 1)
                result[i] = peaks[srcIdx]
            }
            result
        } catch (e: Exception) {
            Log.e(TAG, "generateWaveform failed", e)
            FloatArray(peaksCount) { 0f }
        }
    }

    /**
     * Detect scene-change timestamps (ms) via FFmpeg's scene filter.
     * Used to snap clip boundaries to real cuts instead of mid-scene.
     * Runs a fast decode-only pass on a 320p downscale; returns empty on failure.
     */
    suspend fun detectSceneChanges(inputPath: String): List<Long> = withContext(Dispatchers.IO) {
        try {
            val session = FFmpegKit.execute(
                "-y -i \"$inputPath\" -vf \"scale=320:-2,select='gt(scene,0.4)',showinfo\" -f null -"
            )
            if (!ReturnCode.isSuccess(session.returnCode)) return@withContext emptyList()
            val logs = session.allLogsAsString ?: return@withContext emptyList()
            Regex("pts_time:([0-9.]+)").findAll(logs)
                .mapNotNull { it.groupValues[1].toDoubleOrNull() }
                .map { (it * 1000).toLong() }
                .toSortedSet()
                .toList()
        } catch (e: Exception) {
            Log.e(TAG, "detectSceneChanges failed", e)
            emptyList()
        }
    }

    /**
     * Cut a clip segment from the source video.
     * @param startMs Start time in milliseconds
     * @param durationMs Duration in milliseconds
     */
    suspend fun cutClip(
        inputPath: String,
        outputPath: String,
        startMs: Long,
        durationMs: Long,
        onProgress: (Float) -> Unit = {}
    ): Boolean {
        val startSec = startMs / 1000.0
        val durSec = durationMs / 1000.0
        val enc = videoEncoder()
        val cmd = "-y -ss $startSec -i \"$inputPath\" -t $durSec " +
                "${encoderArgs(enc, "8M")} -c:a aac -b:a 128k \"$outputPath\""
        return execute(cmd, onProgress)
    }

    /**
     * Export a vertical (1080x1920) clip with burned-in captions.
     * @param assPath Path to ASS subtitle file (null for no captions)
     * @param captionX Normalized X position (0.0-1.0) for caption overlay
     * @param captionY Normalized Y position (0.0-1.0) for caption overlay
     */
    suspend fun exportVerticalClip(
        inputPath: String,
        outputPath: String,
        startMs: Long,
        durationMs: Long,
        assPath: String? = null,
        captionStyle: String = "subtitle-bar",
        cropCenterX: Float = 0.5f,
        useBlurFill: Boolean = false,
        punchIntervalsMs: List<Pair<Long, Long>> = emptyList(),
        onProgress: (ExportProgress) -> Unit = {}
    ): Boolean {
        val startSec = startMs / 1000.0
        val durSec = durationMs / 1000.0

        var vf = cropFilter(cropCenterX, useBlurFill, punchIntervalsMs.map {
            (it.first - startMs) / 1000.0 to (it.second - startMs) / 1000.0
        })

        // Add subtitle burn-in if provided
        if (assPath != null) {
            val escapedPath = assPath.replace(":", "\\:").replace("'", "\\'")
            vf += ",subtitles='$escapedPath':fontsdir='/system/fonts'"
        }

        val enc = videoEncoder()
        val cmd = "-y -ss $startSec -i \"$inputPath\" -t $durSec " +
                "-vf \"$vf\" -af \"${AUDIO_FILTER}\" ${encoderArgs(enc, "12M")} " +
                "-c:a aac -b:a 128k -movflags +faststart \"$outputPath\""

        return executeWithStats(cmd, onProgress)
    }

    /**
     * Export with filler removal: keep-intervals are cut from the full
     * timeline via select/aselect (absolute source seconds), everything is
     * re-timed onto a condensed 0-based timeline. ASS + punch intervals must
     * already be on the condensed timeline.
     */
    suspend fun exportTightened(
        inputPath: String,
        outputPath: String,
        keepIntervalsSec: List<Pair<Double, Double>>,
        assPath: String? = null,
        cropCenterX: Float = 0.5f,
        useBlurFill: Boolean = false,
        punchIntervalsSec: List<Pair<Double, Double>> = emptyList(),
        onProgress: (ExportProgress) -> Unit = {}
    ): Boolean {
        val sel = keepIntervalsSec.joinToString("+") { (a, b) ->
            "between(t,${fmtSec(a)},${fmtSec(b)})"
        }
        var vf = "select='$sel',setpts=N/FRAME_RATE/TB," +
                cropFilter(cropCenterX, useBlurFill, punchIntervalsSec)
        if (assPath != null) {
            val escapedPath = assPath.replace(":", "\\:").replace("'", "\\'")
            vf += ",subtitles='$escapedPath':fontsdir='/system/fonts'"
        }
        val af = "aselect='$sel',asetpts=N/SR/TB,$AUDIO_FILTER"

        val enc = videoEncoder()
        val cmd = "-y -i \"$inputPath\" " +
                "-vf \"$vf\" -af \"$af\" ${encoderArgs(enc, "12M")} " +
                "-c:a aac -b:a 128k -movflags +faststart \"$outputPath\""

        return executeWithStats(cmd, onProgress)
    }

    /**
     * Builds the scale+crop portion of the filtergraph.
     *
     * - Blur-fill mode: blurred background + fit foreground (no face slicing).
     * - Crop mode: scale-to-fill then crop around the speaker; punch intervals
     *   zoom 1.12x via a per-frame evaluated crop (laughter/energy peaks).
     */
    private fun cropFilter(
        cropCenterX: Float,
        useBlurFill: Boolean,
        punchIntervalsSec: List<Pair<Double, Double>>,
    ): String {
        if (useBlurFill) {
            return "split[a][b];" +
                    "[a]scale=1080:1920:force_original_aspect_ratio=increase," +
                    "crop=1080:1920,boxblur=20:5[bg];" +
                    "[b]scale=1080:-2[fg];" +
                    "[bg][fg]overlay=(W-w)/2:(H-h)/2"
        }
        val cx = cropCenterX.coerceIn(0f, 1f)
        // Zoom factor: 1 normally, 1.12 during punch intervals.
        // Commas inside the crop option must be escaped for the filtergraph.
        val zoom = if (punchIntervalsSec.isEmpty()) {
            "1"
        } else {
            val conds = punchIntervalsSec.joinToString("+") { (a, b) ->
                "between(t,${fmtSec(a)},${fmtSec(b)})"
            }
            "if($conds,1.12,1)".replace(",", "\\,")
        }
        return "scale=1080:1920:force_original_aspect_ratio=increase," +
                "crop=w='1080/$zoom':h='1920/$zoom':x='(in_w-out_w)*$cx':y='(in_h-out_h)/2'"
    }

    private fun fmtSec(v: Double): String =
        String.format(java.util.Locale.US, "%.2f", v)

    /**
     * Estimate the speaker's horizontal position (0..1, 0.5 = center) for a
     * clip using motion energy: the vertical third with the most
     * frame-to-frame change is where the action is. Zero new dependencies —
     * a tiny FFmpeg frame extract plus pixel math. Returns 0.5 when motion
     * is ambiguous or anything fails.
     */
    /** Crop decision: where to center, and whether motion was too ambiguous
     *  for a hard crop (blurred-fill letterbox is safer then). */
    data class CropPlan(val centerX: Float, val useBlurFill: Boolean)

    suspend fun detectSpeakerPlan(
        inputPath: String,
        startMs: Long,
        durationMs: Long,
    ): CropPlan = withContext(Dispatchers.IO) {
        detectSpeakerCenterXInternal(inputPath, startMs, durationMs)
    }

    private suspend fun detectSpeakerCenterXInternal(
        inputPath: String,
        startMs: Long,
        durationMs: Long,
    ): CropPlan {
        var dir: File? = null
        return try {
            dir = File(context.cacheDir, "motion_${System.currentTimeMillis()}")
            dir.mkdirs()
            val startSec = startMs / 1000.0
            val durSec = (durationMs / 1000.0).coerceAtLeast(1.0)

            // 8 frames spread across the clip, 120px wide (cheap)
            val session = FFmpegKit.execute(
                "-y -ss $startSec -t $durSec -i \"$inputPath\" " +
                        "-vf \"fps=8/$durSec,scale=120:-2\" \"${dir.absolutePath}/f%02d.png\""
            )
            if (!ReturnCode.isSuccess(session.returnCode)) return CropPlan(0.5f, true)

            val frames = dir.listFiles()
                ?.sortedBy { it.name }
                ?.mapNotNull { decodeGrayFrame(it) }
                .orEmpty()
            if (frames.size < 2) return CropPlan(0.5f, true)

            // Motion energy per horizontal third
            val thirds = DoubleArray(3)
            for (k in 1 until frames.size) {
                val p = frames[k - 1]; val c = frames[k]
                val width = p.first
                for (y in 0 until p.third) {
                    for (x in 0 until width) {
                        val d = kotlin.math.abs(c.second[y * width + x] - p.second[y * width + x])
                        thirds[(x * 3) / width] += d
                    }
                }
            }

            val ranked = thirds.indices.sortedByDescending { thirds[it] }
            val best = ranked[0]; val second = ranked[1]
            // Ambiguous motion -> blurred-fill letterbox (no face slicing)
            if (thirds[second] <= 0.0 || thirds[best] / thirds[second] < 1.25) {
                Log.i(TAG, "Motion ambiguous energy=${thirds.map { it.toLong() }} -> blur fill")
                return CropPlan(0.5f, true)
            }
            // Bias toward center so the crop never slams to the edge
            val target = when (best) {
                0 -> 0.32f
                2 -> 0.68f
                else -> 0.5f
            }
            Log.i(TAG, "Speaker third=$best energy=${thirds.map { it.toLong() }} -> cropX=$target")
            CropPlan(target, false)
        } catch (e: Exception) {
            Log.w(TAG, "detectSpeakerPlan failed, using blur fill", e)
            CropPlan(0.5f, true)
        } finally {
            try { dir?.deleteRecursively() } catch (_: Exception) { }
        }
    }

    /** Decode a PNG frame to (width, gray bytes, height). */
    private fun decodeGrayFrame(file: File): Triple<Int, IntArray, Int>? {
        return try {
            val bmp = android.graphics.BitmapFactory.decodeFile(file.absolutePath)
                ?: return null
            val w = bmp.width; val h = bmp.height
            val pixels = IntArray(w * h)
            bmp.getPixels(pixels, 0, w, 0, 0, w, h)
            bmp.recycle()
            val gray = IntArray(w * h)
            for (i in pixels.indices) {
                val p = pixels[i]
                gray[i] = (((p shr 16) and 0xFF) * 299 +
                        ((p shr 8) and 0xFF) * 587 +
                        (p and 0xFF) * 114) / 1000
            }
            Triple(w, gray, h)
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Mix an AI voiceover MP3 under an exported clip.
     *
     * The voiceover plays at [voiceVolume] (0..1.5) over the clip's original
     * audio; output keeps the clip's duration and video stream untouched.
     */
    suspend fun mixVoiceover(
        inputVideo: String,
        voiceoverMp3: String,
        voiceVolume: Float,
        output: String,
    ): Boolean = withContext(Dispatchers.IO) {
        val vol = voiceVolume.coerceIn(0f, 1.5f)
        val hasAudio = try {
            getVideoInfo(inputVideo)?.hasAudio == true
        } catch (_: Exception) {
            true
        }
        // Sanitize paths for the shell-free FFmpegKit command line.
        fun q(p: String) = "\"" + p.replace("\"", "") + "\""
        val cmd = if (hasAudio) {
            "-y -i ${q(inputVideo)} -i ${q(voiceoverMp3)} " +
                "-filter_complex \"[1:a]volume=$vol,apad[vo];" +
                "[0:a][vo]amix=inputs=2:duration=first:dropout_transition=0[a]\" " +
                "-map 0:v -map \"[a]\" -c:v copy -c:a aac -shortest ${q(output)}"
        } else {
            "-y -i ${q(inputVideo)} -i ${q(voiceoverMp3)} " +
                "-map 0:v -map 1:a -c:v copy -c:a aac -shortest ${q(output)}"
        }
        Log.i(TAG, "mixVoiceover: hasAudio=$hasAudio vol=$vol")
        execute(cmd)
    }

    /**
     * Execute an FFmpeg command with simple progress callback.
     */
    private suspend fun execute(
        command: String,
        onProgress: (Float) -> Unit = {}
    ): Boolean = withContext(Dispatchers.IO) {
        try {
            val session = FFmpegKit.execute(command)
            val returnCode = session.returnCode
            ReturnCode.isSuccess(returnCode)
        } catch (e: Exception) {
            Log.e(TAG, "FFmpeg execute failed: $command", e)
            false
        }
    }

    /**
     * Execute with detailed statistics callback.
     */
    private suspend fun executeWithStats(
        command: String,
        onProgress: (ExportProgress) -> Unit
    ): Boolean = suspendCancellableCoroutine { cont ->
        FFmpegKitConfig.enableStatisticsCallback { stats: Statistics ->
            onProgress(
                ExportProgress(
                    timeMs = stats.time.toLong(),
                    sizeBytes = stats.size,
                    bitrateKbps = stats.bitrate,
                    speed = stats.speed.toFloat()
                )
            )
        }

        // Cancel FFmpeg if the coroutine is cancelled
        cont.invokeOnCancellation {
            FFmpegKit.cancel()
        }

        try {
            val session = FFmpegKit.execute(command)
            cont.resume(ReturnCode.isSuccess(session.returnCode))
        } catch (e: Exception) {
            Log.e(TAG, "FFmpeg executeWithStats failed", e)
            cont.resume(false)
        } finally {
            // Clear the statistics callback to prevent leaks
            FFmpegKitConfig.enableStatisticsCallback(null)
        }
    }

    /**
     * Cancel any running FFmpeg session.
     */
    fun cancel() {
        FFmpegKit.cancel()
    }
}
