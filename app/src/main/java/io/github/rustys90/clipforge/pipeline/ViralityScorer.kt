package io.github.rustys90.clipforge.pipeline

import android.util.Log
import io.github.rustys90.clipforge.ui.editor.CaptionWord
import io.github.rustys90.clipforge.ui.editor.Clip
import io.github.rustys90.clipforge.ui.editor.ScoreItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

private const val TAG = "ViralityScorer"

/** Checklist labels for the Gemini judge (must stay in prompt order). */
private val GEMINI_LABELS = listOf("Hook", "Quotable", "Energy", "Complete", "Pacing", "Takeaway")

/** Current stable Flash model listed in Google's Gemini API model catalogue. */
private const val GEMINI_MODEL = "gemini-3.8-flash"

/** A clip with its score and the auditable breakdown behind it. */
data class RankedClip(
    val clip: Clip,
    val score: Double,
    val breakdown: List<ScoreItem>
)

/**
 * Ranks clips by viral potential.
 *
 * Two lanes:
 * 1. Heuristic (always on, offline): hook density, questions, exclamations,
 *    second-person address, numbers/stats, emphatic caps.
 * 2. Gemini (optional, user-supplied API key): an Opus-style virality judge
 *    prompt over the transcript. Blended 70/30 with the heuristic when it
 *    succeeds; any failure silently falls back to heuristics.
 */
object ViralityScorer {

    /**
     * Rank clips best-first, each with an auditable score breakdown.
     * Never throws — worst case is heuristic-only ordering.
     */
    suspend fun rank(
        words: List<CaptionWord>,
        clips: List<Clip>,
        geminiKey: String?,
    ): List<RankedClip> {
        if (clips.isEmpty()) return emptyList()
        val heuristic = clips.associate { it.id to scoreHeuristic(words, it) }
        val heuristicBreakdowns = clips.associate { it.id to heuristicBreakdown(words, it) }
        val gemini: Map<String, List<Boolean>>? =
            if (!geminiKey.isNullOrBlank()) scoreChecklistWithGemini(words, clips, geminiKey) else null

        return clips.map { clip ->
            val h = heuristic[clip.id] ?: 0.0
            val checklist = gemini?.get(clip.id)
            if (checklist != null) {
                val g = checklist.count { it } / 6.0
                val combined = (0.7 * g + 0.3 * h).coerceIn(0.0, 1.0)
                val items = GEMINI_LABELS.zip(checklist) { label, passed ->
                    ScoreItem(label, passed)
                }
                RankedClip(clip, combined, items)
            } else {
                RankedClip(
                    clip,
                    h.coerceIn(0.0, 1.0),
                    heuristicBreakdowns[clip.id] ?: emptyList()
                )
            }
        }.sortedByDescending { it.score }
    }

    /** Heuristic virality score 0..1 — offline, no key needed. */
    fun scoreHeuristic(words: List<CaptionWord>, clip: Clip): Double {
        val inClip = words.filter { it.startMs >= clip.startMs && it.endMs <= clip.endMs }
        if (inClip.isEmpty()) return 0.0
        val text = inClip.joinToString(" ") { it.text }
        var score = 0.0

        // Hook: dense opening 3 seconds
        val hookWords = inClip.count { it.startMs < clip.startMs + 3000 }
        score += (hookWords / 8.0).coerceIn(0.0, 1.0) * 0.30

        // Curiosity: questions and exclamations
        val marks = text.count { it == '?' } + text.count { it == '!' }
        score += (marks / 3.0).coerceIn(0.0, 1.0) * 0.20

        // Direct address in English and Hindi (the app's primary audience).
        val directAddress = Regex(
            "(?i)(\\\\b(?:you|your|aap|aapka|aapki|aapko|tum|tumhara|tumhari|tumhe|tera|teri|tu)\\\\b|आप|आपका|आपकी|आपको|तुम|तुम्हारा|तुम्हारी|तुम्हें|तुमको|तू|तेरा|तेरी)"
        ).findAll(text).count()
        score += (directAddress / 4.0).coerceIn(0.0, 1.0) * 0.20

        // Concrete numbers/stats read as authoritative
        val nums = "\\d".toRegex().findAll(text).count()
        score += (nums / 3.0).coerceIn(0.0, 1.0) * 0.15

        // Emphatic ALL-CAPS words
        val caps = inClip.count { w ->
            w.text.length > 2 && w.text.all { c -> !c.isLetter() || c.isUpperCase() }
        }
        score += (caps / 3.0).coerceIn(0.0, 1.0) * 0.15

        return score.coerceIn(0.0, 1.0)
    }

    /**
     * Auditable version of the heuristic: which of the 5 signals fired.
     * A signal passes when it contributed more than half its max weight.
     */
    fun heuristicBreakdown(words: List<CaptionWord>, clip: Clip): List<ScoreItem> {
        val inClip = words.filter { it.startMs >= clip.startMs && it.endMs <= clip.endMs }
        if (inClip.isEmpty()) return emptyList()
        val text = inClip.joinToString(" ") { it.text }

        val hookWords = inClip.count { it.startMs < clip.startMs + 3000 }
        val marks = text.count { it == '?' } + text.count { it == '!' }
        val directAddress = Regex(
            "(?i)(\\\\b(?:you|your|aap|aapka|aapki|aapko|tum|tumhara|tumhari|tumhe|tera|teri|tu)\\\\b|आप|आपका|आपकी|आपको|तुम|तुम्हारा|तुम्हारी|तुम्हें|तुमको|तू|तेरा|तेरी)"
        ).findAll(text).count()
        val nums = "\\d".toRegex().findAll(text).count()
        val caps = inClip.count { w ->
            w.text.length > 2 && w.text.all { c -> !c.isLetter() || c.isUpperCase() }
        }

        return listOf(
            ScoreItem("Hook", hookWords >= 4),
            ScoreItem("Curiosity", marks >= 2),
            ScoreItem("Direct", directAddress >= 2),
            ScoreItem("Numbers", nums >= 2),
            ScoreItem("Emphasis", caps >= 2),
        )
    }

    /**
     * Ask Gemini to judge clips with a binary checklist (more reliable than
     * 0-100 scores). Audio signals — laughter tokens, shouting, emphasis —
     * are tagged inline in the transcript so the judge can "hear" energy.
     * Returns id -> 6 checklist booleans, or null on any failure. Never throws.
     */
    suspend fun scoreChecklistWithGemini(
        words: List<CaptionWord>,
        clips: List<Clip>,
        apiKey: String,
    ): Map<String, List<Boolean>>? = withContext(Dispatchers.IO) {
        try {
            val transcript = buildString {
                for (c in clips) {
                    val t = words
                        .filter { it.startMs >= c.startMs && it.endMs <= c.endMs }
                        .joinToString(" ") { tagWord(it) }
                    appendLine("CLIP ${c.id} [${c.startMs / 1000}s-${c.endMs / 1000}s]: $t")
                }
            }
            val prompt = """
                You are a multilingual judge for viral short-form video, especially Hindi and Hinglish content.
                Understand Hindi, Hinglish, and English naturally; do not penalize a clip for not being in English.
                For each clip, answer YES or NO to each checklist item:
                1. HOOK: does the clip open with a strong hook in the first 3 seconds?
                2. QUOTABLE: does it contain a memorable line, surprising claim, or useful insight?
                3. ENERGY: is there an emotional peak, laughter, or emphatic moment? (marked [LAUGHTER], [LOUD], [EMPHASIS])
                4. COMPLETE: does the clip express one complete thought, not trailing off mid-sentence?
                5. PACING: is the pacing tight, with no slow start or filler?
                6. TAKEAWAY: does the viewer leave with a clear takeaway, punchline, or curiosity?

                Reply with ONLY a JSON object mapping each CLIP id to an array of 6 booleans, e.g. {"abc-123": [true, false, true, true, true, false]}.

                $transcript
            """.trimIndent()

            val body = JSONObject()
                .put("contents", org.json.JSONArray().put(
                    JSONObject().put("parts", org.json.JSONArray().put(
                        JSONObject().put("text", prompt)
                    ))
                ))
                .put("generationConfig", JSONObject()
                    .put("responseMimeType", "application/json")
                    .put("maxOutputTokens", 512))
                .toString()

            val conn = URL(
                "https://generativelanguage.googleapis.com/v1beta/models/$GEMINI_MODEL:generateContent"
            ).openConnection() as HttpURLConnection
            try {
                conn.requestMethod = "POST"
                conn.setRequestProperty("Content-Type", "application/json")
                conn.setRequestProperty("x-goog-api-key", apiKey)
                conn.connectTimeout = 15000
                conn.readTimeout = 30000
                conn.doOutput = true
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }

                val code = conn.responseCode
                val resp = if (code in 200..299) {
                    conn.inputStream.bufferedReader().readText()
                } else {
                    Log.w(TAG, "Gemini HTTP $code: ${conn.errorStream?.bufferedReader()?.readText()?.take(200)}")
                    return@withContext null
                }
                val text = JSONObject(resp)
                    .getJSONArray("candidates")
                    .getJSONObject(0)
                    .getJSONObject("content")
                    .getJSONArray("parts")
                    .getJSONObject(0)
                    .getString("text")
                val scores = JSONObject(text)
                val out = mutableMapOf<String, List<Boolean>>()
                for (c in clips) {
                    if (scores.has(c.id)) {
                        val arr = scores.optJSONArray(c.id) ?: continue
                        val votes = (0 until minOf(arr.length(), 6)).map { i ->
                            arr.optBoolean(i, false)
                        }
                        if (votes.size == 6) out[c.id] = votes
                    }
                }
                Log.i(TAG, "Gemini checklist-scored ${out.size}/${clips.size} clips")
                out.ifEmpty { null }
            } finally {
                conn.disconnect()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Gemini scoring failed, using heuristics", e)
            null
        }
    }

    /**
     * Tag a word with audio signals the transcript alone can't show:
     * laughter/applause tokens from Whisper, shouting (ALL CAPS), and
     * emphatic words ending in "!". Lets the LLM judge "hear" energy.
     */
    private fun tagWord(w: CaptionWord): String {
        val t = w.text
        val lower = t.lowercase().trim('[', ']', '(', ')')
        return when {
            lower in setOf("laughter", "laughs", "laughing", "haha", "applause", "cheering") ->
                "[${lower.uppercase()}] $t"
            t.length > 3 && t.all { c -> !c.isLetter() || c.isUpperCase() } ->
                "[LOUD] $t"
            t.endsWith("!") -> "$t [EMPHASIS]"
            else -> t
        }
    }
}

