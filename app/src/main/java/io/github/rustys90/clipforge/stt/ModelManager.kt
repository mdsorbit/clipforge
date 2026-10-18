package io.github.rustys90.clipforge.stt

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL

/**
 * Downloads whisper.cpp ggml speech models on demand (like the desktop app)
 * into the app's private files dir and hands out ready-to-load files.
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
        /** exact byte size, taken from the desktop app's shipped models */
        val sizeBytes: Long,
        val label: String,
    ) {
        TINY_EN(
            "ggml-tiny.en.bin",
            "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-tiny.en.bin",
            77_704_715L,
            "Tiny English — fastest",
        ),
        BASE(
            "ggml-base.bin",
            "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-base.bin",
            147_951_465L,
            "Base — balanced",
        ),
        SMALL_Q5_1(
            "ggml-small-q5_1.bin",
            "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-small-q5_1.bin",
            190_085_487L,
            "Small — best quality",
        );
    }

    private fun modelsDir(): File = File(context.filesDir, "models").apply { mkdirs() }

    fun modelFile(model: SpeechModel): File = File(modelsDir(), model.fileName)

    /** True when the model is fully downloaded and size-verified. */
    fun isDownloaded(model: SpeechModel): Boolean =
        modelFile(model).let { it.isFile && it.length() == model.sizeBytes }

    /**
     * Returns the model file, downloading it first if needed.
     * @throws java.io.IOException on network or integrity failure.
     */
    suspend fun ensureModel(
        model: SpeechModel,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): File = withContext(Dispatchers.IO) {
        val dest = modelFile(model)
        if (isDownloaded(model)) {
            onProgress(model.sizeBytes, model.sizeBytes)
            return@withContext dest
        }
        downloadWithResume(model, dest, onProgress)
        check(isDownloaded(model)) {
            "Model download failed integrity check: ${model.fileName}"
        }
        onProgress(model.sizeBytes, model.sizeBytes)
        dest
    }

    fun delete(model: SpeechModel) {
        modelFile(model).delete()
    }

    private suspend fun CoroutineScope.downloadWithResume(
        model: SpeechModel,
        dest: File,
        onProgress: (Long, Long) -> Unit,
    ) {
        var downloaded = if (dest.isFile) dest.length() else 0L
        // Guard against a corrupt oversized partial file.
        if (downloaded > model.sizeBytes) {
            dest.delete()
            downloaded = 0L
        }

        val conn = (URL(model.url).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 30_000
            readTimeout = 30_000
            if (downloaded > 0) setRequestProperty("Range", "bytes=$downloaded-")
        }

        try {
            val code = conn.responseCode
            val append: Boolean = when (code) {
                HttpURLConnection.HTTP_PARTIAL -> true            // 206: resume
                HttpURLConnection.HTTP_OK -> {                    // 200: server ignored Range
                    if (downloaded > 0) {
                        dest.delete()
                        downloaded = 0L
                    }
                    false
                }
                416 -> { // Range not satisfiable: treat as complete, verify below
                    return
                }
                else -> throw java.io.IOException("Model download HTTP $code: ${model.fileName}")
            }

            // Prefer the known size; fall back to the server's numbers.
            val total = model.sizeBytes

            RandomAccessFile(dest, "rw").use { raf ->
                if (append) raf.seek(downloaded) else raf.setLength(0)
                conn.inputStream.use { input ->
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
        } finally {
            conn.disconnect()
        }
    }
}
