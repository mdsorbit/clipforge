package io.github.rustys90.clipforge.voice

import org.json.JSONArray
import org.json.JSONObject

/** A voice from the ElevenLabs library (premade, cloned, or community). */
data class Voice(
    val voiceId: String,
    val name: String,
    val category: String,
    val description: String = "",
    val gender: String = "",
    val accent: String = "",
    val age: String = "",
    val useCase: String = "",
    val previewUrl: String = "",
) {
    val displayLabel: String
        get() = buildString {
            append(name)
            val tags = listOf(gender, accent, age).filter { it.isNotBlank() }
            if (tags.isNotEmpty()) append(" · " + tags.joinToString(", "))
        }

    companion object {
        fun fromJson(o: JSONObject): Voice {
            val labels = o.optJSONObject("labels")
            return Voice(
                voiceId = o.optString("voice_id"),
                name = o.optString("name"),
                category = o.optString("category"),
                description = o.optString("description"),
                gender = labels?.optString("gender") ?: "",
                accent = labels?.optString("accent") ?: "",
                age = labels?.optString("age") ?: "",
                useCase = labels?.optString("use_case") ?: "",
                previewUrl = o.optString("preview_url"),
            )
        }
    }
}

/** Fine-tuning knobs for a TTS generation. */
data class VoiceSettings(
    val stability: Double = 0.5,
    val similarityBoost: Double = 0.75,
    val style: Double = 0.0,
    val useSpeakerBoost: Boolean = true,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("stability", stability)
        .put("similarity_boost", similarityBoost)
        .put("style", style)
        .put("use_speaker_boost", useSpeakerBoost)
}

/** One item from the server-side generation history. */
data class HistoryItem(
    val historyItemId: String,
    val voiceId: String,
    val voiceName: String,
    val text: String,
    val dateUnix: Long,
) {
    companion object {
        fun fromJson(o: JSONObject): HistoryItem = HistoryItem(
            historyItemId = o.optString("history_item_id"),
            voiceId = o.optString("voice_id"),
            voiceName = o.optString("voice_name"),
            text = o.optString("text"),
            dateUnix = o.optLong("date_unix"),
        )
    }
}

/** Dubbing job status. */
data class DubStatus(
    val dubId: String,
    val status: String, // dubbing | dubbed | failed
    val targetLangs: List<String>,
    val error: String = "",
) {
    val isDone: Boolean get() = status == "dubbed"
    val isFailed: Boolean get() = status == "failed"

    companion object {
        fun fromJson(o: JSONObject): DubStatus {
            val langs = mutableListOf<String>()
            val arr: JSONArray? = o.optJSONArray("target_langs")
            if (arr != null) for (i in 0 until arr.length()) langs.add(arr.optString(i))
            return DubStatus(
                dubId = o.optString("dubbing_id"),
                status = o.optString("status"),
                targetLangs = langs,
                error = o.optString("error"),
            )
        }
    }
}

/** Subscription / quota snapshot for the API-key banner. */
data class QuotaInfo(
    val characterCount: Long,
    val characterLimit: Long,
    val tier: String = "",
) {
    val remaining: Long get() = (characterLimit - characterCount).coerceAtLeast(0)
    val usedFraction: Float
        get() = if (characterLimit > 0) (characterCount.toFloat() / characterLimit).coerceIn(0f, 1f) else 0f
}
