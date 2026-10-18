package io.github.rustys90.clipforge.stt

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import java.io.Closeable
import java.io.File

/**
 * On-device speech-to-text via whisper.cpp (JNI).
 *
 * Lifecycle: [create] loads the ggml model into native memory; [transcribe]
 * runs on a 16 kHz mono WAV produced by the app's audio pipeline; [close]
 * frees the native context. Calls are serialized with a Mutex because
 * whisper_full() is not thread-safe on one context.
 *
 * Transcription is CPU-bound and slow — always call from Dispatchers.Default/IO,
 * never the main thread.
 */
class WhisperEngine private constructor(
    private var ctx: Long,
) : Closeable {

    private val lock = Mutex()

    data class Segment(
        /** start time in seconds */
        val startSec: Double,
        /** end time in seconds */
        val endSec: Double,
        val text: String,
    )

    data class Word(
        /** start time in seconds (true whisper.cpp token timestamp) */
        val startSec: Double,
        /** end time in seconds (true whisper.cpp token timestamp) */
        val endSec: Double,
        val text: String,
    )

    /**
     * Receives whisper.cpp's real inference progress (0-100) on the thread
     * that called transcribe/transcribeWords (a background thread — never
     * touch UI state directly from here).
     */
    fun interface ProgressListener {
        fun onProgress(percent: Int)
    }

    /**
     * Transcribe a 16 kHz mono WAV file.
     * @param onProgress real 0f..1f inference progress (whisper.cpp callback)
     * @return segments in chronological order; empty when nothing was detected.
     * @throws IllegalStateException if the native layer reports an error.
     */
    suspend fun transcribe(
        wavFile: File,
        onProgress: (Float) -> Unit = {},
    ): List<Segment> = lock.withLock {
        check(ctx != 0L) { "WhisperEngine is closed" }
        val listener = ProgressListener { percent ->
            onProgress((percent / 100f).coerceIn(0f, 1f))
        }
        val json = nativeTranscribe(ctx, wavFile.absolutePath, listener)
        parseSegments(json)
    }

    /**
     * Transcribe a 16 kHz mono WAV file with true word-level timestamps.
     * Preferred over [transcribe] + proportional splitting whenever it
     * returns a non-empty list.
     * @param onProgress real 0f..1f inference progress (whisper.cpp callback)
     */
    suspend fun transcribeWords(
        wavFile: File,
        onProgress: (Float) -> Unit = {},
    ): List<Word> = lock.withLock {
        check(ctx != 0L) { "WhisperEngine is closed" }
        val listener = ProgressListener { percent ->
            onProgress((percent / 100f).coerceIn(0f, 1f))
        }
        val json = nativeTranscribeWords(ctx, wavFile.absolutePath, listener)
        parseWords(json)
    }

    override fun close() {
        if (ctx != 0L) {
            nativeFree(ctx)
            ctx = 0L
        }
    }

    private fun parseSegments(json: String): List<Segment> {
        val trimmed = json.trim()
        if (trimmed.startsWith("{\"error\"")) {
            val msg = try {
                org.json.JSONObject(trimmed).optString("error", "unknown native error")
            } catch (_: Exception) {
                trimmed
            }
            throw IllegalStateException("Transcription failed: $msg")
        }
        val arr = JSONArray(trimmed)
        return List(arr.length()) { i ->
            val o = arr.getJSONObject(i)
            Segment(
                startSec = o.getDouble("s"),
                endSec = o.getDouble("e"),
                text = o.getString("t").trim(),
            )
        }
    }

    private fun parseWords(json: String): List<Word> {
        val trimmed = json.trim()
        if (trimmed.startsWith("{\"error\"")) {
            val msg = try {
                org.json.JSONObject(trimmed).optString("error", "unknown native error")
            } catch (_: Exception) {
                trimmed
            }
            throw IllegalStateException("Word transcription failed: $msg")
        }
        val arr = JSONArray(trimmed)
        return List(arr.length()) { i ->
            val o = arr.getJSONObject(i)
            Word(
                startSec = o.getDouble("s"),
                endSec = o.getDouble("e"),
                text = o.getString("t").trim(),
            )
        }.filter { it.text.isNotEmpty() && it.endSec > it.startSec }
    }

    companion object {
        init {
            System.loadLibrary("clipforge_whisper")
        }

        /**
         * @throws IllegalStateException if the model file cannot be loaded.
         */
        fun create(modelFile: File): WhisperEngine {
            require(modelFile.isFile) { "Model file not found: ${modelFile.absolutePath}" }
            val ctx = nativeInit(modelFile.absolutePath)
            check(ctx != 0L) { "Failed to load whisper model: ${modelFile.name}" }
            return WhisperEngine(ctx)
        }

        @JvmStatic
        private external fun nativeInit(modelPath: String): Long

        @JvmStatic
        private external fun nativeFree(ctx: Long)

        @JvmStatic
        private external fun nativeTranscribe(ctx: Long, wavPath: String, listener: ProgressListener?): String

        @JvmStatic
        private external fun nativeTranscribeWords(ctx: Long, wavPath: String, listener: ProgressListener?): String
    }
}
