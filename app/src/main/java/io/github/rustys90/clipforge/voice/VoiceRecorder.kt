package io.github.rustys90.clipforge.voice

import android.content.Context
import android.media.MediaRecorder
import android.os.Build
import android.util.Log
import java.io.File

/**
 * Simple voice recorder for cloning / voice-changer input.
 *
 * Records AAC-in-MP4 (universally accepted by the ElevenLabs API).
 * One-shot: [start] then [stop] returns the file, or null on failure.
 */
class VoiceRecorder(private val context: Context) {

    private var recorder: MediaRecorder? = null
    private var outFile: File? = null

    val isRecording: Boolean get() = recorder != null

    fun start(): Boolean {
        if (recorder != null) return true
        return try {
            val dir = File(context.filesDir, "voice_input").apply { mkdirs() }
            val f = File(dir, "rec_${System.currentTimeMillis()}.m4a")
            val r = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(context) else MediaRecorder()
            r.setAudioSource(MediaRecorder.AudioSource.MIC)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setAudioEncodingBitRate(128_000)
            r.setAudioSamplingRate(44_100)
            r.setOutputFile(f.absolutePath)
            r.prepare()
            r.start()
            recorder = r
            outFile = f
            true
        } catch (e: Exception) {
            Log.w("VoiceRecorder", "start failed", e)
            try { recorder?.release() } catch (_: Exception) { }
            recorder = null
            false
        }
    }

    /** @return the recorded file, or null when nothing was captured. */
    fun stop(): File? {
        val r = recorder ?: return null
        recorder = null
        return try {
            r.stop()
            r.release()
            val f = outFile
            outFile = null
            if (f != null && f.isFile && f.length() > 4_096) f else null
        } catch (e: Exception) {
            Log.w("VoiceRecorder", "stop failed", e)
            try { r.release() } catch (_: Exception) { }
            outFile = null
            null
        }
    }

    fun cancel() {
        try { recorder?.release() } catch (_: Exception) { }
        recorder = null
        try { outFile?.delete() } catch (_: Exception) { }
        outFile = null
    }
}
