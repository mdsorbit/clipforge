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
     * Ask Gemini to find complete, high-interest moments directly from the
     * word-timed transcript. Returns null on API/JSON failure so offline
     * candidate detection remains available.
     */
    suspend fun detectMomentsWithGemini(
        words: List<CaptionWord>,
        durationMs: Long,
        targetSeconds: Int,
        apiKey: String,
    ): List<Clip>? = withContext(Dispatchers.IO) {
        if (words.isEmpty() || durationMs <= 0 || apiKey.isBlank()) return@withContext null
        var conn: HttpURLConnection? = null
        try {
            val transcript = words.joinToString("\\n") { w ->
                "${w.startMs / 1000.0}-${w.endMs / 1000.0}s: ${w.text}"
            }.take(24000)
            val prompt = """
                Find up to 3 excellent standalone short-video moments in this transcript.
                Prefer surprising, emotional, useful, suspenseful or funny moments with a strong opening
                and a complete thought. Hindi and Hinglish are equally important.
                Each moment should be 10 to ${targetSeconds.coerceIn(10, 90)} seconds long,
                fit inside the source duration (${durationMs / 1000} seconds), and start/end near
                word boundaries. Do not invent content or timestamps.
                Return ONLY JSON: {"moments":[{"start_sec":12.3,"end_sec":42.1,"reason":"short reason"}]}
                Transcript (timestamps are seconds):
                $transcript
            """.trimIndent()
            val body = JSONObject()
                .put("contents", org.json.JSONArray().put(JSONObject().put(
                    "parts", org.json.JSONArray().put(JSONObject().put("text", prompt))
                )))
                .put("generationConfig", JSONObject()
                    .put("responseMimeType", "application/json")
                    .put("maxOutputTokens", 512))
                .toString()
            conn = URL("https://generativelanguage.googleapis.com/v1beta/models/gemini-2.0-flash:generateContent")
                .openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("x-goog-api-key", apiKey)
            conn.connectTimeout = 15000
            conn.readTimeout = 45000
            conn.doOutput = true
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            if (conn.responseCode !in 200..299) {
                Log.w(TAG, "Gemini moment detection HTTP ${conn.responseCode}")
                return@withContext null
            }
            val response = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            val text = response.getJSONArray("candidates").getJSONObject(0)
                .getJSONObject("content").getJSONArray("parts").getJSONObject(0)
                .getString("text")
            val moments = JSONObject(text).optJSONArray("moments") ?: return@withContext null
            val found = mutableListOf<Clip>()
            for (i in 0 until moments.length()) {
                val item = moments.optJSONObject(i) ?: continue
                val start = (item.optDouble("start_sec", -1.0) * 1000).toLong()
                val end = (item.optDouble("end_sec", -1.0) * 1000).toLong()
                val s = start.coerceIn(0L, durationMs)
                val e = end.coerceIn(0L, durationMs)
                if (s < e && e - s >= 10000L && e - s <= targetSeconds.coerceIn(10, 90) * 1000L + 5000L) {
                    found.add(Clip(
                        id = java.util.UUID.randomUUID().toString(),
                        startMs = s,
                        endMs = e,
                        label = item.optString("reason").take(60).ifBlank { "Gemini moment" }
                    ))
                }
            }
            found.distinctBy { it.startMs / 3000L }.take(3).takeIf { it.isNotEmpty() }
        } catch (e: Exception) {
            Log.w(TAG, "Gemini moment detection failed; using offline picker", e)
            null
        } finally {
            conn?.disconnect()
        }
    }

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

    /** Offline multilingual signals shared by the score and its explanation. */
    private val hookPhraseRegex = Regex(
        """(?<![\p{L}\p{N}])(?:क्या|क्यों|कैसे|कब|कहाँ|कौन|किसने|किसका|किसलिए|सोचिए|मान\s+लो|अगर|लेकिन|सच|अचानक|रुको|ध्यान|देखो|सुनो|राज|खुलासा|यकीन|गलती|खतरा|आखिर|why|how|what|imagine|suppose|secret|truth|wait|stop|never|mistake|shocking|suddenly|however|but)(?![\p{L}\p{N}])""",
        RegexOption.IGNORE_CASE
    )
    private val directAddressRegex = Regex(
        """(?<![\p{L}\p{N}])(?:you|your|आप|आपको|आपका|आपकी|तुम|तुम्हें|तुम्हारा|तुम्हारी|हम|हमारा|हमारी|मुझे|मेरे)(?![\p{L}\p{N}])""",
        RegexOption.IGNORE_CASE
    )
    private val numberRegex = Regex("""\d+""")

    /** Heuristic virality score 0..1 — multilingual, offline, no key needed. */
    fun scoreHeuristic(words: List<CaptionWord>, clip: Clip): Double {
        val inClip = words.filter { it.startMs >= clip.startMs && it.endMs <= clip.endMs }
        if (inClip.isEmpty()) return 0.0
        val text = inClip.joinToString(" ") { it.text }
        val hookWords = inClip.count { it.startMs < clip.startMs + 3000 }
        val marks = text.count { it == '?' || it == '!' || it == '؟' }
        val direct = directAddressRegex.findAll(text).count()
        val numbers = numberRegex.findAll(text).count()
        val hookPhrases = hookPhraseRegex.findAll(text).count()
        val caps = inClip.count { w ->
            w.text.length > 2 && w.text.any { it.isLetter() } &&
                w.text.all { c -> !c.isLetter() || c.isUpperCase() }
        }

        // A short-form hook should start quickly; Hindi/Hinglish trigger phrases
        // count alongside English phrases instead of rewarding English only.
        var score = 0.0
        score += (hookWords / 8.0).coerceIn(0.0, 1.0) * 0.25
        score += (marks / 3.0).coerceIn(0.0, 1.0) * 0.15
        score += (direct / 4.0).coerceIn(0.0, 1.0) * 0.20
        score += (numbers / 3.0).coerceIn(0.0, 1.0) * 0.10
        score += (hookPhrases / 3.0).coerceIn(0.0, 1.0) * 0.20
        score += (caps / 3.0).coerceIn(0.0, 1.0) * 0.10
        return score.coerceIn(0.0, 1.0)
    }

    /**
     * Auditable version of the offline heuristic. Hindi/Hinglish hook phrases
     * contribute to Hook and Curiosity; direct address works in both scripts.
     */
    fun heuristicBreakdown(words: List<CaptionWord>, clip: Clip): List<ScoreItem> {
        val inClip = words.filter { it.startMs >= clip.startMs && it.endMs <= clip.endMs }
        if (inClip.isEmpty()) return emptyList()
        val text = inClip.joinToString(" ") { it.text }
        val hookWords = inClip.count { it.startMs < clip.startMs + 3000 }
        val marks = text.count { it == '?' || it == '!' || it == '؟' }
        val direct = directAddressRegex.findAll(text).count()
        val numbers = numberRegex.findAll(text).count()
        val hookPhrases = hookPhraseRegex.findAll(text).count()
        val caps = inClip.count { w ->
            w.text.length > 2 && w.text.any { it.isLetter() } &&
                w.text.all { c -> !c.isLetter() || c.isUpperCase() }
        }

        return listOf(
            ScoreItem("Hook", hookWords >= 4 || hookPhrases >= 1),
            ScoreItem("Curiosity", marks >= 2 || hookPhrases >= 2),
            ScoreItem("Direct", direct >= 2),
            ScoreItem("Numbers", numbers >= 2),
            ScoreItem("Emphasis", caps >= 2 || text.contains("वाह") || text.contains("OMG", true)),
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
                You are a judge for viral short-form video. For each clip, answer YES or NO to each checklist item:
                1. HOOK: does the clip open with a strong hook in the first 3 seconds?
                2. QUOTABLE: does it contain a quotable one-liner or a surprising/contrarian claim?
                3. ENERGY: is there an emotional peak, laughter, or emphatic moment? (marked [LAUGHTER], [LOUD], [EMPHASIS])
                4. COMPLETE: does the clip express one complete thought, not trailing off mid-sentence?
                5. PACING: is the pacing tight, with no slow start or filler?
                6. TAKEAWAY: does the viewer leave with a clear takeaway or punchline?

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
                "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.0-flash:generateContent"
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

