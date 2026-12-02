package io.github.rustys90.clipforge.ingest

import java.io.File
import java.io.RandomAccessFile

/**
 * Fast container-signature guard for downloader outputs. This is not a full
 * decode; FFmpeg remains responsible for probing and decoding the media.
 */
internal object DownloadedMediaValidator {
    private const val MIN_MEDIA_BYTES = 1024L

    fun isValid(file: File): Boolean {
        if (!file.isFile || file.length() < MIN_MEDIA_BYTES) return false
        return try {
            RandomAccessFile(file, "r").use { input ->
                val head = ByteArray(minOf(12L, file.length()).toInt())
                input.readFully(head)
                val mp4 = head.size >= 8 &&
                    head.copyOfRange(4, 8).toString(Charsets.US_ASCII) == "ftyp"
                val webmOrMkv = head.size >= 4 &&
                    head[0] == 0x1A.toByte() && head[1] == 0x45.toByte() &&
                    head[2] == 0xDF.toByte() && head[3] == 0xA3.toByte()
                val transportStream = if (file.length() >= 377L) {
                    input.seek(0)
                    val first = input.read()
                    input.seek(188)
                    val second = input.read()
                    input.seek(376)
                    val third = input.read()
                    first == 0x47 && second == 0x47 && third == 0x47
                } else false
                mp4 || webmOrMkv || transportStream
            }
        } catch (_: Exception) {
            false
        }
    }
}
