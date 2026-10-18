package com.clipforge.android.stt

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile

private const val TAG = "ModelManager"

/**
 * Downloads whisper.cpp speech models on demand (like the desktop app)
 * into the app's private files dir and hands out ready-to-load files.
 *
 * Since whisper.cpp 1.9.x the models ship as quantized ggml files
 * (Q8_0/Q5_1): same architecture, ~40% smaller downloads than the old
 * full-precision files (tiny.en: 43.6 MB vs 77.7 MB, base: 81.8 MB vs 148 MB).
 * The Silero VAD model (~0.9 MB) powers the neural VAD in [VadProcessor].
 *
 * - Resume: interrupted downloads continue via HTTP Range on the next call.
 * - Integrity: the finished file must match the known byte size.
 * - [onProgress] is invoked on the calling thread at most every 250 ms and
 *   once more at completion; all network I/O runs on Dispatchers.IO.
 */
class ModelManager(private val context: Context) {

    enum class SpeechModel(
        val fileName: String,
        val url: String,
        /** exact byte size, from the HuggingFace file listing */
        val sizeBytes: Long,
        val label: String,
    ) {
        TINY_EN(
            "ggml-tiny.en-q8_0.bin",
            "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-tiny.en-q8_0.bin",
            43_550_795L,
            "Tiny English Q8_0 — fastest",
        ),
        BASE(
            "ggml-base-q8_0.bin",
            "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-base-q8_0.bin",
            81_768_585L,
            "Base Q8_0 — balanced",
        ),
        SMALL_Q5_1(
            "ggml-small-q5_1.bin",
            "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-small-q5_1.bin",
            190_085_487L,
            "Small Q5_1 — best quality",
        );
    }

    /** Silero VAD models for whisper.cpp 1.9.x's built-in whisper_vad_* API. */
    enum class VadModel(
        val fileName: String,
        val url: String,
        val sizeBytes: Long,
        val label: String,
    ) {
        SILERO_V5_1_2(
            "ggml-silero-v5.1.2.bin",
            "https://huggingface.co/ggml-org/whisper-vad/resolve/main/ggml-silero-v5.1.2.bin",
            885_098L,
            "Silero VAD v5.1.2",
        );
    }

    init {
        // One-time cleanup of the pre-GGUF full-precision models from 1.7.x:
        // their filenames no longer match the enum, so they'd sit orphaned.
        // Deleting is safe — ensureModel() re-downloads on demand.
        for (legacy in listOf("ggml-tiny.en.bin", "ggml-base.bin")) {
            val f = File(modelsDir(), legacy)
            if (f.isFile) {
                Log.i(TAG, "removing legacy model $legacy (${f.length()} bytes)")
                f.delete()
            }
        }
    }

    private fun modelsDir(): File = File(context.filesDir, "models").apply { mkdirs() }

    fun modelFile(model: SpeechModel): File = File(modelsDir(), model.fileName)

    fun vadModelFile(model: VadModel): File = File(modelsDir(), model.fileName)

    /** True when the model is fully downloaded and size-verified. */
    fun isDownloaded(model: SpeechModel): Boolean =
        modelFile(model).let { it.isFile && it.length() == model.sizeBytes }

    fun isVadDownloaded(model: VadModel): Boolean =
        vadModelFile(model).let { it.isFile && it.length() == model.sizeBytes }

    /**
     * Returns the model file, downloading it first if needed.
     * @throws java.io.IOException on network or integrity failure.
     */
    suspend fun ensureModel(
        model: SpeechModel,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): File {
        val dest = modelFile(model)
        if (isDownloaded(model)) {
            onProgress(model.sizeBytes, model.sizeBytes)
            return dest
        }
        return ensureFile(model.fileName, model.url, model.sizeBytes, onProgress)
    }

    /**
     * Returns the Silero VAD model file, downloading it first if needed.
     * The VAD is optional — callers should catch IOException and fall back
     * to the WebRTC VAD path in [VadProcessor].
     * @throws java.io.IOException on network or integrity failure.
     */
    suspend fun ensureVadModel(
        model: VadModel = VadModel.SILERO_V5_1_2,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): File {
        val dest = vadModelFile(model)
        if (isVadDownloaded(model)) {
            onProgress(model.sizeBytes, model.sizeBytes)
            return dest
        }
        return ensureFile(model.fileName, model.url, model.sizeBytes, onProgress)
    }

    fun delete(model: SpeechModel) {
        modelFile(model).delete()
    }

    private suspend fun ensureFile(
        fileName: String,
        url: String,
        sizeBytes: Long,
        onProgress: (Long, Long) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        val dest = File(modelsDir(), fileName)
        downloadWithResume(url, sizeBytes, dest, onProgress)
        check(dest.isFile && dest.length() == sizeBytes) {
            "Model download failed integrity check: $fileName"
        }
        onProgress(sizeBytes, sizeBytes)
        dest
    }

    private suspend fun CoroutineScope.downloadWithResume(
        url: String,
        sizeBytes: Long,
        dest: File,
        onProgress: (Long, Long) -> Unit,
    ) {
        var downloaded = if (dest.isFile) dest.length() else 0L
        // Guard against a corrupt oversized partial file.
        if (downloaded > sizeBytes) {
            dest.delete()
            downloaded = 0L
        }

        // Use the shared OkHttp client (with ResilientDns DoH fallback) instead
        // of HttpURLConnection — model downloads survive broken system DNS too.
        val request = okhttp3.Request.Builder()
            .url(url)
            .apply { if (downloaded > 0) header("Range", "bytes=$downloaded-") }
            .build()

        com.clipforge.android.ingest.sharedHttpClient.newCall(request).execute().use { resp ->
            val append: Boolean = when (resp.code) {
                206 -> true            // Partial: resume
                200 -> {               // OK: server ignored Range
                    if (downloaded > 0) {
                        dest.delete()
                        downloaded = 0L
                    }
                    false
                }
                416 -> return // Range not satisfiable: treat as complete, verify below
                else -> throw java.io.IOException("Model download HTTP ${resp.code}: ${dest.name}")
            }

            val total = sizeBytes
            val body = resp.body ?: throw java.io.IOException("Model download: empty body")

            RandomAccessFile(dest, "rw").use { raf ->
                if (append) raf.seek(downloaded) else raf.setLength(0)
                body.byteStream().use { input ->
                    val buf = ByteArray(64 * 1024)
                    var lastReport = 0L
                    while (true) {
                        ensureActive() // cooperative cancellation; partial file stays for resume
                        val n = input.read(buf)
                        if (n < 0) break
                        raf.write(buf, 0, n)
                        downloaded += n
                        val now = System.currentTimeMillis()
                        if (now - lastReport >= 250) {
                            lastReport = now
                            onProgress(downloaded, total)
                        }
                    }
                }
            }
        }
    }
}
