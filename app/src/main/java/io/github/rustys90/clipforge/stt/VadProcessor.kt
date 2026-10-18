package io.github.rustys90.clipforge.stt

import android.util.Log
import com.konovalov.vad.webrtc.VadWebRTC
import com.konovalov.vad.webrtc.config.FrameSize
import com.konovalov.vad.webrtc.config.Mode
import com.konovalov.vad.webrtc.config.SampleRate
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

private const val TAG = "VadProcessor"

/**
 * WebRTC voice-activity silence skipping for the transcription pipeline.
 *
 * Long silences (intros, pauses, dead air) are removed from the 16 kHz mono
 * WAV before whisper.cpp sees it — transcription runs only on speech, which
 * is faster and gives cleaner word timings. Word timestamps are mapped back
 * onto the original timeline so captions stay in sync.
 *
 * Zero-copy when it doesn't help: returns null and the caller uses the
 * original file when VAD is unavailable, finds no speech, or speech already
 * covers ~everything.
 */
object VadProcessor {

    /** One speech region: where it sits in the condensed file vs the original. */
    data class SpeechSpan(
        val condensedStartMs: Long,
        val originalStartMs: Long,
        val durationMs: Long,
    )

    data class CondenseResult(
        /** Speech-only WAV (16 kHz mono PCM16), caller deletes when done. */
        val file: File,
        val spans: List<SpeechSpan>,
    ) {
        /** Map word timings from condensed-file time back to original time. */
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

    private const val FRAME_SAMPLES = 320 // 20 ms @ 16 kHz
    private const val PAD_MS = 250L // keep a breath of context around speech
    private const val SKIP_THRESHOLD = 0.97 // skip condensing when >=97% is speech

    fun condenseSpeech(wavFile: File): CondenseResult? {
        return try {
            condenseInternal(wavFile)
        } catch (e: Exception) {
            Log.w(TAG, "VAD condense failed, using original audio", e)
            null
        }
    }

    private fun condenseInternal(wavFile: File): CondenseResult? {
        val pcm = readPcm16Mono(wavFile) ?: return null
        if (pcm.isEmpty()) return null
        val totalMs = pcm.size * 1000L / 16000L

        // Run WebRTC VAD frame by frame (VERY_AGGRESSIVE: few false positives)
        val speechFrames = BooleanArray((pcm.size + FRAME_SAMPLES - 1) / FRAME_SAMPLES)
        try {
            VadWebRTC(
                SampleRate.SAMPLE_RATE_16K,
                FrameSize.FRAME_SIZE_320,
                Mode.VERY_AGGRESSIVE,
                300, // silenceDurationMs
                50,  // speechDurationMs
            ).use { vad ->
                val frameBytes = ByteArray(FRAME_SAMPLES * 2)
                for (f in speechFrames.indices) {
                    val off = f * FRAME_SAMPLES
                    val len = minOf(FRAME_SAMPLES, pcm.size - off)
                    for (i in 0 until FRAME_SAMPLES) {
                        val s = if (i < len) pcm[off + i] else 0.toShort()
                        frameBytes[i * 2] = (s.toInt() and 0xFF).toByte()
                        frameBytes[i * 2 + 1] = ((s.toInt() ushr 8) and 0xFF).toByte()
                    }
                    speechFrames[f] = vad.isSpeech(frameBytes)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "WebRTC VAD unavailable", e)
            return null
        }

        // Build speech regions with padding, merge overlaps
        val padFrames = (PAD_MS * 16000 / 1000 / FRAME_SAMPLES).toInt() // 20ms frames
        val regions = mutableListOf<Pair<Int, Int>>() // sample ranges
        var i = 0
        while (i < speechFrames.size) {
            if (!speechFrames[i]) { i++; continue }
            var j = i
            while (j < speechFrames.size && speechFrames[j]) j++
            val startSample = maxOf(0, (i - padFrames) * FRAME_SAMPLES)
            val endSample = minOf(pcm.size, (j + padFrames) * FRAME_SAMPLES)
            val last = regions.lastOrNull()
            if (last != null && startSample <= last.second) {
                regions[regions.lastIndex] = last.first to maxOf(last.second, endSample)
            } else {
                regions.add(startSample to endSample)
            }
            i = j
        }
        if (regions.isEmpty()) {
            Log.i(TAG, "VAD found no speech")
            return null
        }

        val speechMs = regions.sumOf { (it.second - it.first) * 1000L / 16000L }
        if (speechMs >= totalMs * SKIP_THRESHOLD) {
            Log.i(TAG, "VAD: ${speechMs}ms/${totalMs}ms speech, condensing not worth it")
            return null
        }

        // Write condensed WAV + span map
        val outFile = File(wavFile.parent, wavFile.nameWithoutExtension + "_speech.wav")
        val spans = mutableListOf<SpeechSpan>()
        var condensedSamples = 0
        val pcmOut = java.io.ByteArrayOutputStream()
        for ((rs, re) in regions) {
            val durMs = (re - rs) * 1000L / 16000L
            spans.add(
                SpeechSpan(
                    condensedStartMs = condensedSamples * 1000L / 16000L,
                    originalStartMs = rs * 1000L / 16000L,
                    durationMs = durMs,
                )
            )
            val buf = ByteBuffer.allocate((re - rs) * 2).order(ByteOrder.LITTLE_ENDIAN)
            for (k in rs until re) buf.putShort(pcm[k])
            pcmOut.write(buf.array())
            condensedSamples += (re - rs)
        }
        writeWav16Mono(outFile, pcmOut.toByteArray())
        Log.i(TAG, "VAD condensed ${totalMs}ms -> ${condensedSamples * 1000L / 16000L}ms " +
                "(${regions.size} spans)")
        return CondenseResult(outFile, spans)
    }

    /** Minimal WAV reader: 16 kHz mono PCM16 -> ShortArray. Null on any mismatch. */
    private fun readPcm16Mono(wavFile: File): ShortArray? {
        val bytes = wavFile.readBytes()
        if (bytes.size < 44) return null
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        if (buf.get(0) != 'R'.code.toByte() || buf.get(8) != 'W'.code.toByte()) return null
        // Find the data chunk
        var pos = 12
        var dataOff = -1
        var dataLen = 0
        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4, Charsets.US_ASCII)
            val sz = buf.getInt(pos + 4)
            if (id == "data") { dataOff = pos + 8; dataLen = sz; break }
            pos += 8 + sz + (sz and 1)
        }
        if (dataOff < 0) return null
        val n = minOf(dataLen, bytes.size - dataOff) / 2
        val pcm = ShortArray(n)
        ByteBuffer.wrap(bytes, dataOff, n * 2).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(pcm)
        return pcm
    }

    private fun writeWav16Mono(file: File, pcmBytes: ByteArray) {
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray(Charsets.US_ASCII))
        header.putInt(36 + pcmBytes.size)
        header.put("WAVE".toByteArray(Charsets.US_ASCII))
        header.put("fmt ".toByteArray(Charsets.US_ASCII))
        header.putInt(16)
        header.putShort(1) // PCM
        header.putShort(1) // mono
        header.putInt(16000)
        header.putInt(16000 * 2)
        header.putShort(2)
        header.putShort(16)
        header.put("data".toByteArray(Charsets.US_ASCII))
        header.putInt(pcmBytes.size)
        file.outputStream().use {
            it.write(header.array())
            it.write(pcmBytes)
        }
    }
}
