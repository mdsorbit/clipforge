package io.github.rustys90.clipforge.stt

import android.util.Log
import com.konovalov.vad.webrtc.VadWebRTC
import com.konovalov.vad.webrtc.config.FrameSize
import com.konovalov.vad.webrtc.config.Mode
import com.konovalov.vad.webrtc.config.SampleRate
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

private const val TAG = "VadProcessor"

/**
 * WebRTC VAD silence skipping for 16 kHz mono PCM16 WAV files.
 *
 * Audio is scanned and copied in small buffers. Never load the complete WAV
 * or condensed speech into heap memory; this is important on Android devices
 * with a 256 MB app heap.
 */
object VadProcessor {
    data class SpeechSpan(
        val condensedStartMs: Long,
        val originalStartMs: Long,
        val durationMs: Long,
    )

    data class CondenseResult(
        val file: File,
        val spans: List<SpeechSpan>,
    ) {
        fun mapToOriginal(words: List<WhisperEngine.Word>): List<WhisperEngine.Word> =
            words.mapNotNull { w ->
                val tMs = (w.startSec * 1000).toLong()
                val span = spans.find {
                    tMs >= it.condensedStartMs && tMs < it.condensedStartMs + it.durationMs
                } ?: return@mapNotNull null
                val shiftMs = span.originalStartMs - span.condensedStartMs
                w.copy(
                    startSec = w.startSec + shiftMs / 1000.0,
                    endSec = w.endSec + shiftMs / 1000.0,
                )
            }
    }

    private const val FRAME_SAMPLES = 320
    private const val FRAME_BYTES = FRAME_SAMPLES * 2
    private const val PAD_MS = 250L
    private const val SKIP_THRESHOLD = 0.97
    private const val COPY_BUFFER_SIZE = 64 * 1024

    private data class WavData(val offset: Long, val length: Long)

    fun condenseSpeech(wavFile: File): CondenseResult? {
        return try {
            condenseInternal(wavFile)
        } catch (e: Exception) {
            Log.w(TAG, "VAD condense failed, using original audio", e)
            null
        }
    }

    private fun condenseInternal(wavFile: File): CondenseResult? {
        val wav = findPcmData(wavFile) ?: return null
        val totalSamples = wav.length / 2L
        if (totalSamples <= 0L) return null
        val totalMs = totalSamples * 1000L / 16000L
        val frameCount = ((totalSamples + FRAME_SAMPLES - 1) / FRAME_SAMPLES).toInt()
        val speechFrames = BooleanArray(frameCount)
        val frameBytes = ByteArray(FRAME_BYTES)

        try {
            VadWebRTC(
                SampleRate.SAMPLE_RATE_16K,
                FrameSize.FRAME_SIZE_320,
                Mode.VERY_AGGRESSIVE,
                300,
                50,
            ).use { vad ->
                RandomAccessFile(wavFile, "r").use { input ->
                    for (f in speechFrames.indices) {
                        java.util.Arrays.fill(frameBytes, 0.toByte())
                        val sampleOffset = f.toLong() * FRAME_SAMPLES
                        val bytesAvailable = minOf(FRAME_BYTES.toLong(), wav.length - sampleOffset * 2L)
                        if (bytesAvailable > 0) {
                            input.seek(wav.offset + sampleOffset * 2L)
                            input.readFully(frameBytes, 0, bytesAvailable.toInt())
                        }
                        speechFrames[f] = vad.isSpeech(frameBytes)
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "WebRTC VAD unavailable", e)
            return null
        }

        val padFrames = (PAD_MS * 16000 / 1000 / FRAME_SAMPLES).toInt()
        val regions = mutableListOf<Pair<Long, Long>>()
        var i = 0
        while (i < speechFrames.size) {
            if (!speechFrames[i]) { i++; continue }
            var j = i
            while (j < speechFrames.size && speechFrames[j]) j++
            val start = maxOf(0L, (i - padFrames).toLong() * FRAME_SAMPLES)
            val end = minOf(totalSamples, (j + padFrames).toLong() * FRAME_SAMPLES)
            val last = regions.lastOrNull()
            if (last != null && start <= last.second) {
                regions[regions.lastIndex] = last.first to maxOf(last.second, end)
            } else {
                regions.add(start to end)
            }
            i = j
        }

        if (regions.isEmpty()) {
            Log.i(TAG, "VAD found no speech")
            return null
        }

        val speechSamples = regions.sumOf { it.second - it.first }
        val speechMs = speechSamples * 1000L / 16000L
        if (speechMs >= totalMs * SKIP_THRESHOLD) {
            Log.i(TAG, "VAD: ${speechMs}ms/${totalMs}ms speech, condensing not worth it")
            return null
        }

        // Standard RIFF/WAV uses 32-bit chunk sizes. Fall back for oversized WAVs.
        val outputBytes = speechSamples * 2L
        if (outputBytes > Int.MAX_VALUE - 36L) {
            Log.w(TAG, "Condensed WAV exceeds classic WAV size limit; using original")
            return null
        }

        val outFile = File(wavFile.parent, wavFile.nameWithoutExtension + "_speech.wav")
        val spans = mutableListOf<SpeechSpan>()
        var condensedSamples = 0L
        val copyBuffer = ByteArray(COPY_BUFFER_SIZE)

        RandomAccessFile(wavFile, "r").use { input ->
            RandomAccessFile(outFile, "rw").use { output ->
                output.setLength(0)
                output.write(ByteArray(44)) // reserve WAV header
                for ((start, end) in regions) {
                    val durationSamples = end - start
                    spans.add(
                        SpeechSpan(
                            condensedStartMs = condensedSamples * 1000L / 16000L,
                            originalStartMs = start * 1000L / 16000L,
                            durationMs = durationSamples * 1000L / 16000L,
                        )
                    )
                    var remaining = durationSamples * 2L
                    input.seek(wav.offset + start * 2L)
                    while (remaining > 0L) {
                        val count = minOf(copyBuffer.size.toLong(), remaining).toInt()
                        input.readFully(copyBuffer, 0, count)
                        output.write(copyBuffer, 0, count)
                        remaining -= count
                    }
                    condensedSamples += durationSamples
                }
                output.seek(0)
                output.write(wavHeader(outputBytes.toInt()))
            }
        }

        Log.i(TAG, "VAD condensed ${totalMs}ms -> ${condensedSamples * 1000L / 16000L}ms (${regions.size} spans)")
        return CondenseResult(outFile, spans)
    }

    /** Locate the PCM data chunk without reading audio into memory. */
    private fun findPcmData(file: File): WavData? {
        RandomAccessFile(file, "r").use { input ->
            if (input.length() < 44) return null
            val header = ByteArray(12)
            input.readFully(header)
            if (String(header, 0, 4, Charsets.US_ASCII) != "RIFF" ||
                String(header, 8, 4, Charsets.US_ASCII) != "WAVE") return null

            var pos = 12L
            while (pos + 8L <= input.length()) {
                input.seek(pos)
                val idBytes = ByteArray(4)
                input.readFully(idBytes)
                val id = String(idBytes, Charsets.US_ASCII)
                val sizeBytes = ByteArray(4)
                input.readFully(sizeBytes)
                val size = ByteBuffer.wrap(sizeBytes).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xffffffffL
                val dataOffset = pos + 8L
                if (dataOffset + size > input.length()) return null

                if (id == "fmt ") {
                    if (size < 16) return null
                    val fmt = ByteArray(16)
                    input.readFully(fmt)
                    val b = ByteBuffer.wrap(fmt).order(ByteOrder.LITTLE_ENDIAN)
                    val format = b.short.toInt() and 0xffff
                    val channels = b.short.toInt() and 0xffff
                    val sampleRate = b.int
                    val bits = b.short // skip byte rate and block align below instead
                    if (format != 1 || channels != 1 || sampleRate != 16000) return null
                    // bitsPerSample is at offset 14 in fmt chunk
                    val bitsPerSample = ByteBuffer.wrap(fmt).order(ByteOrder.LITTLE_ENDIAN).getShort(14).toInt() and 0xffff
                    if (bitsPerSample != 16) return null
                } else if (id == "data") {
                    return WavData(dataOffset, size - (size % 2L))
                }
                pos = dataOffset + size + (size and 1L)
            }
        }
        return null
    }

    private fun wavHeader(dataSize: Int): ByteArray {
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray(Charsets.US_ASCII))
        header.putInt(36 + dataSize)
        header.put("WAVE".toByteArray(Charsets.US_ASCII))
        header.put("fmt ".toByteArray(Charsets.US_ASCII))
        header.putInt(16)
        header.putShort(1)
        header.putShort(1)
        header.putInt(16000)
        header.putInt(32000)
        header.putShort(2)
        header.putShort(16)
        header.put("data".toByteArray(Charsets.US_ASCII))
        header.putInt(dataSize)
        return header.array()
    }
}
