package io.github.rustys90.clipforge.ingest

import java.io.File
import java.io.RandomAccessFile

/**
 * Rejects empty, tiny, stale, or non-media downloader output before the
 * pipeline attempts to probe/transcode it. Accepts common YouTube containers.
 */
internal object DownloadedMediaValidator {
    private const val MIN_MEDIA_BYTES = 1024L

    fun isValid(file: File): Boolean {
        if (!file.isFile || file.length() < MIN_MEDIA_BYTES) return false
        return try {
            RandomAccessFile(file, "r").use { input ->
                val head = ByteArray(minOf(64L, file.length()).toInt())
                input.readFully(head)
                val mp4 = head.size >= 8 &&
                    head.copyOfRange(4, 8).toString(Charsets.US_ASCII) == "ftyp"
                val webmOrMkv = head.size >= 4 &&
                    head[0] == 0x1A.toByte() && head[1] == 0x45.toByte() &&
                    head[2] == 0xDF.toByte() && head[3] == 0xA3.toByte()
                val transportStream = head.size >= 376 &&
                    head[0] == 0x47.toByte() && head[188] == 0x47.toByte() &&
                    head[376 - 1] == 0x47.toByte()
                mp4 || webmOrMkv || transportStream
            }
        } catch (_: Exception) {
            false
        }
    }
}
