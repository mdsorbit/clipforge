package io.github.rustys90.clipforge.voice

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Thin suspend client over the ElevenLabs REST API.
 *
 * Every call takes the user's own API key (stored in [SettingsStore]-style
 * prefs, never bundled). All network work runs on Dispatchers.IO.
 *
 * API docs: https://elevenlabs.io/docs/api-reference
 */
class ElevenLabsApi(private val apiKey: String) {

    companion object {
        private const val TAG = "ElevenLabsApi"
        private const val BASE = "https://api.elevenlabs.io"

        /** Fast + cheap, great for voiceovers. */
        const val MODEL_TURBO = "eleven_turbo_v2_5"

        /** Best quality, 32 languages. */
        const val MODEL_MULTILINGUAL = "eleven_multilingual_v2"

        /** Most expressive English model. */
        const val MODEL_ENGLISH_V3 = "eleven_v3"
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS)
        .build()

    private fun baseRequest(url: String): Request.Builder =
        Request.Builder()
            .url(url)
            .addHeader("xi-api-key", apiKey)

    private suspend fun getJson(path: String): JSONObject = withContext(Dispatchers.IO) {
        val req = baseRequest("$BASE$path").get().build()
        client.newCall(req).execute().use { resp ->
            val body = resp.body?.string() ?: ""
            if (!resp.isSuccessful) throw ElevenLabsException(resp.code, body)
            JSONObject(body)
        }
    }

    private suspend fun postJson(path: String, json: JSONObject): ByteArray =
        withContext(Dispatchers.IO) {
            val req = baseRequest("$BASE$path")
                .post(json.toString().toRequestBody("application/json".toMediaType()))
                .addHeader("Accept", "audio/mpeg")
                .build()
            client.newCall(req).execute().use { resp ->
                val bytes = resp.body?.bytes() ?: ByteArray(0)
                if (!resp.isSuccessful) throw ElevenLabsException(resp.code, bytes.toString(Charsets.UTF_8))
                bytes
            }
        }

    // ---------------------------------------------------------------
    // Voices
    // ---------------------------------------------------------------

    /** All voices available to this key: premade + cloned + generated. */
    suspend fun listVoices(): List<Voice> {
        val arr = getJson("/v1/voices").optJSONArray("voices") ?: JSONArray()
        return (0 until arr.length()).map { Voice.fromJson(arr.getJSONObject(it)) }
    }

    /** Community voice library (paginated). */
    suspend fun sharedVoices(page: Int = 0, pageSize: Int = 30): List<Voice> {
        val url = "$BASE/v1/shared-voices?page=$page&page_size=$pageSize" +
            "&sort=trending&show_verified=true&show_legacy=false"
        return withContext(Dispatchers.IO) {
            val req = baseRequest(url).get().build()
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string() ?: ""
                if (!resp.isSuccessful) throw ElevenLabsException(resp.code, body)
                val arr = JSONObject(body).optJSONArray("voices") ?: JSONArray()
                (0 until arr.length()).map { Voice.fromJson(arr.getJSONObject(it)) }
            }
        }
    }

    // ---------------------------------------------------------------
    // Text to speech
    // ---------------------------------------------------------------

    /**
     * Generate speech. Returns raw MP3 bytes.
     * @param outputFormat e.g. "mp3_44100_128" (default), "mp3_22050_32" (smaller).
     */
    suspend fun textToSpeech(
        voiceId: String,
        text: String,
        modelId: String = MODEL_TURBO,
        settings: VoiceSettings = VoiceSettings(),
        outputFormat: String = "mp3_44100_128",
    ): ByteArray {
        val json = JSONObject()
            .put("text", text)
            .put("model_id", modelId)
            .put("voice_settings", settings.toJson())
        return postJson("/v1/text-to-speech/$voiceId?output_format=$outputFormat", json)
    }

    // ---------------------------------------------------------------
    // Instant voice cloning
    // ---------------------------------------------------------------

    /**
     * Clone a voice from 1+ audio samples (each a few seconds to minutes).
     * Returns the new voice_id.
     */
    suspend fun addVoice(name: String, samples: List<File>): String =
        withContext(Dispatchers.IO) {
            val mp3 = "audio/mpeg".toMediaType()
            val body = MultipartBody.Builder().setType(MultipartBody.FORM)
                .addFormDataPart("name", name)
            for (f in samples) {
                body.addFormDataPart("files", f.name, f.asRequestBody(mp3))
            }
            val req = baseRequest("$BASE/v1/voices/add").post(body.build()).build()
            client.newCall(req).execute().use { resp ->
                val str = resp.body?.string() ?: ""
                if (!resp.isSuccessful) throw ElevenLabsException(resp.code, str)
                JSONObject(str).optString("voice_id")
            }
        }

    /** Delete a cloned/generated voice. */
    suspend fun deleteVoice(voiceId: String) = withContext(Dispatchers.IO) {
        val req = baseRequest("$BASE/v1/voices/$voiceId").delete().build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw ElevenLabsException(resp.code, resp.body?.string() ?: "")
        }
    }

    // ---------------------------------------------------------------
    // Speech to speech (voice changer)
    // ---------------------------------------------------------------

    /** Convert [audioFile] into [voiceId]'s voice. Returns MP3 bytes. */
    suspend fun speechToSpeech(
        voiceId: String,
        audioFile: File,
        modelId: String = "eleven_english_sts_v2",
    ): ByteArray = withContext(Dispatchers.IO) {
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("model_id", modelId)
            .addFormDataPart(
                "audio", audioFile.name,
                audioFile.asRequestBody("audio/mpeg".toMediaType())
            )
            .build()
        val req = baseRequest("$BASE/v1/speech-to-speech/$voiceId").post(body).build()
        client.newCall(req).execute().use { resp ->
            val bytes = resp.body?.bytes() ?: ByteArray(0)
            if (!resp.isSuccessful) throw ElevenLabsException(resp.code, bytes.toString(Charsets.UTF_8))
            bytes
        }
    }

    // ---------------------------------------------------------------
    // Sound effects
    // ---------------------------------------------------------------

    /** Generate a sound effect from a text prompt. Returns MP3 bytes. */
    suspend fun generateSoundEffect(
        prompt: String,
        durationSeconds: Double = 5.0,
        promptInfluence: Double = 0.3,
    ): ByteArray {
        val json = JSONObject()
            .put("text", prompt)
            .put("duration_seconds", durationSeconds)
            .put("prompt_influence", promptInfluence)
        return postJson("/v1/sound-generation", json)
    }

    // ---------------------------------------------------------------
    // Dubbing
    // ---------------------------------------------------------------

    /**
     * Start a dubbing job from a local file. Returns the dubbing_id.
     * @param targetLang e.g. "es", "hi", "fr" (ISO-639-1).
     */
    suspend fun startDubbing(
        audioFile: File,
        targetLang: String,
        sourceLang: String = "en",
        numSpeakers: Int = 1,
    ): String = withContext(Dispatchers.IO) {
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("target_lang", targetLang)
            .addFormDataPart("source_lang", sourceLang)
            .addFormDataPart("num_speakers", numSpeakers.toString())
            .addFormDataPart(
                "file", audioFile.name,
                audioFile.asRequestBody("audio/mpeg".toMediaType())
            )
            .build()
        val req = baseRequest("$BASE/v1/dubbing").post(body).build()
        client.newCall(req).execute().use { resp ->
            val str = resp.body?.string() ?: ""
            if (!resp.isSuccessful) throw ElevenLabsException(resp.code, str)
            JSONObject(str).optString("dubbing_id")
        }
    }

    /** Poll a dubbing job. */
    suspend fun dubbingStatus(dubId: String): DubStatus =
        DubStatus.fromJson(getJson("/v1/dubbing/$dubId"))

    /** Download the dubbed audio for [lang] (MP3 bytes). */
    suspend fun dubbingAudio(dubId: String, lang: String): ByteArray =
        withContext(Dispatchers.IO) {
            val req = baseRequest("$BASE/v1/dubbing/$dubId/audio/$lang").get().build()
            client.newCall(req).execute().use { resp ->
                val bytes = resp.body?.bytes() ?: ByteArray(0)
                if (!resp.isSuccessful) throw ElevenLabsException(resp.code, bytes.toString(Charsets.UTF_8))
                bytes
            }
        }

    // ---------------------------------------------------------------
    // History + quota
    // ---------------------------------------------------------------

    /** Recent server-side generations (for the in-app library). */
    suspend fun history(pageSize: Int = 30): List<HistoryItem> {
        val arr = getJson("/v1/history?page_size=$pageSize").optJSONArray("history") ?: JSONArray()
        return (0 until arr.length()).map { HistoryItem.fromJson(arr.getJSONObject(it)) }
    }

    /** Download one history item's audio. */
    suspend fun historyAudio(historyItemId: String): ByteArray =
        withContext(Dispatchers.IO) {
            val req = baseRequest("$BASE/v1/history/$historyItemId/audio").get().build()
            client.newCall(req).execute().use { resp ->
                val bytes = resp.body?.bytes() ?: ByteArray(0)
                if (!resp.isSuccessful) throw ElevenLabsException(resp.code, bytes.toString(Charsets.UTF_8))
                bytes
            }
        }

    /** Subscription + character quota for the banner. */
    suspend fun quota(): QuotaInfo {
        val o = getJson("/v1/user")
        val sub = o.optJSONObject("subscription") ?: JSONObject()
        return QuotaInfo(
            characterCount = sub.optLong("character_count"),
            characterLimit = sub.optLong("character_limit"),
            tier = sub.optString("tier"),
        )
    }

    /** Lightweight key check: throws on 401. */
    suspend fun validateKey() {
        getJson("/v1/user")
    }
}

/** API error with HTTP status + server message. */
class ElevenLabsException(val httpCode: Int, message: String) : Exception(
    when (httpCode) {
        401 -> "Invalid ElevenLabs API key — check it in Settings."
        402 -> "ElevenLabs quota exhausted — the free tier ran out of characters."
        422 -> "ElevenLabs rejected the request: ${message.take(160)}"
        429 -> "ElevenLabs rate limit — wait a moment and retry."
        else -> "ElevenLabs error ($httpCode): ${message.take(160)}"
    }
) {
    init {
        Log.w("ElevenLabsApi", "HTTP $httpCode: ${message.take(300)}")
    }
}
