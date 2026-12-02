package io.github.rustys90.clipforge.pipeline

import android.content.Context
import android.util.Log
import io.github.rustys90.clipforge.stt.ModelManager
import io.github.rustys90.clipforge.stt.VadProcessor
import io.github.rustys90.clipforge.stt.WhisperEngine
import io.github.rustys90.clipforge.ui.editor.CaptionStyle
import io.github.rustys90.clipforge.ui.editor.CaptionWord
import io.github.rustys90.clipforge.ui.editor.Clip
import io.github.rustys90.clipforge.ui.editor.ClipExporter
import io.github.rustys90.clipforge.ui.editor.ClipPicker
import kotlin.math.abs
import io.github.rustys90.clipforge.ui.editor.Transcriber
import io.github.rustys90.clipforge.video.VideoEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/**
 * Production pipeline wiring the real engines:
 * - Transcriber: VideoEngine (audio extract) + WhisperEngine (on-device STT)
 * - ClipPicker: speech-density based auto-cut for 30/45/60s targets
 * - ClipExporter: VideoEngine (FFmpeg) with ASS subtitle burn-in
 */
class Pipeline(
    private val context: Context,
    private val speechModel: ModelManager.SpeechModel = ModelManager.SpeechModel.BASE
) {

    private val videoEngine = VideoEngine(context)
    private val modelManager = ModelManager(context)

    companion object {
        private const val TAG = "Pipeline"
    }

    fun createTranscriber(): Transcriber = WhisperTranscriber()

    fun createClipPicker(): ClipPicker = AutoClipPicker()

    fun createClipExporter(): ClipExporter = FFmpegClipExporter()

    fun getVideoEngine(): VideoEngine = videoEngine

    // -----------------------------------------------------------------------

    private inner class WhisperTranscriber : Transcriber {
        override suspend fun transcribe(
            videoPath: String,
            onProgress: (fraction: Float) -> Unit
        ): List<CaptionWord> = withContext(Dispatchers.IO) {
            // 1. Extract 16kHz mono WAV
            val wavFile = File(context.cacheDir, "transcribe_${System.currentTimeMillis()}.wav")
            onProgress(0.05f)
            val audioOk = videoEngine.extractAudioForTranscription(videoPath, wavFile.absolutePath) {
                onProgress(0.05f + it * 0.15f)
            }
            if (!audioOk || !wavFile.exists()) {
                throw IllegalStateException("Audio extraction failed")
            }

            // 2. Ensure the selected speech model is downloaded
            onProgress(0.2f)
            val modelFile = modelManager.ensureModel(speechModel) { downloaded, total ->
                val fraction = if (total > 0) downloaded.toFloat() / total else 0f
                onProgress(0.2f + fraction * 0.1f)
            }

            // 3. VAD silence-skip: transcribe speech only (faster, cleaner timings)
            onProgress(0.3f)
            val vadResult = VadProcessor.condenseSpeech(wavFile)
            val activeWav = vadResult?.file ?: wavFile

            // 4. Transcribe with whisper.cpp — true word timestamps first,
            //    proportional-split fallback if the word pass comes back empty.
            //    Whisper inference is the long pole; its real progress
            //    (whisper.cpp progress callback via JNI) fills 0.35 -> 1.0.
            onProgress(0.35f)
            val engine = WhisperEngine.create(modelFile)
            try {
                val rawWords = engine.transcribeWords(activeWav) { p ->
                    onProgress(0.35f + p * 0.65f)
                }
                val words: List<CaptionWord> = if (rawWords.isNotEmpty()) {
                    val mapped = vadResult?.mapToOriginal(rawWords) ?: rawWords
                    Log.i(TAG, "Using true whisper word timestamps (${mapped.size} words)")
                    mapped.map { w ->
                        CaptionWord(
                            w.text,
                            (w.startSec * 1000).toLong(),
                            (w.endSec * 1000).toLong(),
                        )
                    }
                } else {
                    Log.w(TAG, "Word timestamps empty, falling back to proportional split")
                    val segments = engine.transcribe(activeWav) { p ->
                        onProgress(0.35f + p * 0.65f)
                    }
                    val fallback = mutableListOf<CaptionWord>()
                    for (seg in segments) {
                        val segWords = seg.text.trim().split("\\s+".toRegex())
                            .filter { it.isNotEmpty() }
                        if (segWords.isEmpty()) continue

                        val segDurationMs = ((seg.endSec - seg.startSec) * 1000).toLong()
                        val segStartMs = (seg.startSec * 1000).toLong()

                        // Distribute time proportionally by word length
                        val totalChars = segWords.sumOf { it.length }
                        var offsetMs = 0L
                        for ((i, w) in segWords.withIndex()) {
                            val wordDurationMs = if (totalChars > 0) {
                                (segDurationMs * w.length / totalChars)
                            } else {
                                segDurationMs / segWords.size
                            }
                            val startMs = segStartMs + offsetMs
                            val endMs = if (i == segWords.size - 1) {
                                segStartMs + segDurationMs
                            } else {
                                startMs + wordDurationMs
                            }
                            fallback.add(CaptionWord(w, startMs, endMs))
                            offsetMs += wordDurationMs
                        }
                    }
                    // Map fallback words back to the original timeline too
                    if (vadResult != null) {
                        val asEngineWords = fallback.map {
                            WhisperEngine.Word(
                                it.startMs / 1000.0,
                                it.endMs / 1000.0,
                                it.text,
                            )
                        }
                        vadResult.mapToOriginal(asEngineWords).map {
                            CaptionWord(
                                it.text,
                                (it.startSec * 1000).toLong(),
                                (it.endSec * 1000).toLong(),
                            )
                        }
                    } else fallback
                }
                onProgress(1.0f)
                CaptionTimingNormalizer.normalize(words)
            } finally {
                engine.close()
                wavFile.delete()
                vadResult?.file?.delete()
            }
        }
    }

    // -----------------------------------------------------------------------

    private inner class AutoClipPicker : ClipPicker {
        override suspend fun pickClips(
            videoPath: String,
            words: List<CaptionWord>,
            durationMs: Long,
            targetSeconds: Int
        ): List<Clip> {
            if (words.isEmpty() || durationMs <= 0) return emptyList()

            // Scene cuts: snap clip edges to real cuts (Opus-style, never mid-scene).
            // Empty list = detection failed; picker works without it.
            val sceneCuts = try {
                withContext(Dispatchers.IO) { videoEngine.detectSceneChanges(videoPath) }
            } catch (e: Exception) {
                Log.w(TAG, "Scene detection failed, continuing without", e)
                emptyList()
            }

            val targetMs = targetSeconds * 1000L
            val clips = mutableListOf<Clip>()

            // Score windows by speech density (words per second),
            // penalizing mid-word cuts and boosting strong hooks.
            // Slide a window of targetMs across the timeline
            val stepMs = 5000L // 5 second steps
            val candidates = mutableListOf<Triple<Long, Long, Double>>() // start, end, score

            var windowStart = 0L
            while (windowStart + targetMs <= durationMs) {
                val windowEnd = windowStart + targetMs
                val wordsInWindow = words.count { it.startMs >= windowStart && it.startMs < windowEnd }
                val density = wordsInWindow.toDouble() / targetSeconds

                // Density is useful, but should not dominate: reward a fast hook,
                // curiosity and direct address using the same Hindi/Hinglish-aware
                // offline signals used by the final ranking pass.
                val densityScore = when {
                    density < 0.5 -> 0.0
                    density > 6.0 -> 0.55
                    else -> (density / 4.0).coerceIn(0.0, 1.0)
                }
                val candidateClip = Clip(
                    id = "candidate",
                    startMs = windowStart,
                    endMs = windowEnd,
                    label = "Candidate"
                )
                val languageAwareScore = ViralityScorer.scoreHeuristic(words, candidateClip)
                var score = (densityScore * 0.42 + languageAwareScore * 0.58)

                // Penalize cuts through spoken words and clips with a weak opening.
                val startsMidWord = words.any { it.startMs < windowStart && it.endMs > windowStart }
                if (startsMidWord) score *= 0.78
                val hookWords = words.count {
                    it.startMs >= windowStart && it.startMs < windowStart + 3000
                }
                if (hookWords < 2) score *= 0.72
                if (score > 0.12) candidates.add(Triple(windowStart, windowEnd, score))

                windowStart += stepMs
            }

            // Topic boundaries (TextTiling): prefer clip ends at topic shifts
            val topicBounds = try {
                TextTiling.computeBoundaries(words)
            } catch (e: Exception) {
                Log.w(TAG, "TextTiling failed", e)
                emptyList()
            }

            // Greedy diversity selection: reject overlapping windows and clips
            // that repeat almost the same transcript, even if their timestamps differ.
            val sorted = candidates.sortedByDescending { it.third }
            val picked = mutableListOf<Pair<Long, Long>>()
            val pickedTerms = mutableListOf<Set<String>>()
            fun terms(start: Long, end: Long): Set<String> = words.asSequence()
                .filter { it.startMs >= start && it.startMs < end }
                .map { it.text.lowercase().trim().trimEnd('.', ',', '!', '?', '؟') }
                .filter { it.length > 2 && it !in setOf("और", "लेकिन", "क्योंकि", "this", "that", "with", "from", "और", "है", "था", "the", "you") }
                .toSet()

            for ((start, end, _) in sorted) {
                if (picked.size >= 3) break
                val s = snapToScene(start, sceneCuts, durationMs)
                var e = snapToScene(end, sceneCuts, durationMs)
                if (e <= s + 5000) e = end
                var (ts, te) = trimToCompleteThought(s, e, words, durationMs)
                val tb = topicBounds.minByOrNull { abs(it - te) }
                if (tb != null && tb >= te - 1000 && tb <= te + 2500 &&
                    tb > ts + 8000 && abs(tb - te) > 200
                ) te = tb

                val overlapMs = picked.maxOfOrNull { (ps, pe) ->
                    (minOf(te, pe) - maxOf(ts, ps)).coerceAtLeast(0L)
                } ?: 0L
                val shorter = minOf(te - ts, picked.minOfOrNull { it.second - it.first } ?: Long.MAX_VALUE)
                val overlapsTooMuch = shorter > 0 && overlapMs.toDouble() / shorter >= 0.35
                val candidateTerms = terms(ts, te)
                val repeatsTopic = pickedTerms.any { existing ->
                    val union = candidateTerms union existing
                    union.isNotEmpty() && (candidateTerms intersect existing).size.toDouble() / union.size >= 0.68
                }
                if (!overlapsTooMuch && !repeatsTopic && te > ts + 5000) {
                    picked.add(ts to te)
                    pickedTerms.add(candidateTerms)
                }
            }

            // Create clips
            for ((i, se) in picked.withIndex()) {
                val (start, end) = se
                clips.add(
                    Clip(
                        id = UUID.randomUUID().toString(),
                        startMs = start,
                        endMs = end,
                        label = "Clip ${i + 1} (${targetSeconds}s)"
                    )
                )
            }

            // Fallback: if no clips found (silent video, transcription failed, etc.),
            // create a single default clip from the start so the user can always export
            if (clips.isEmpty() && durationMs > 0) {
                val end = targetMs.coerceAtMost(durationMs)
                clips.add(
                    Clip(
                        id = UUID.randomUUID().toString(),
                        startMs = 0L,
                        endMs = end,
                        label = "Full video (${end / 1000}s)"
                    )
                )
            }

            return clips.sortedBy { it.startMs }
        }

        /**
         * Snap a timestamp to the nearest scene cut within 2.5s.
         * Returns the original timestamp when no cut is near.
         */
        private fun snapToScene(t: Long, cuts: List<Long>, maxMs: Long): Long {
            if (cuts.isEmpty()) return t.coerceIn(0, maxMs)
            val near = cuts.minByOrNull { kotlin.math.abs(it - t) } ?: return t.coerceIn(0, maxMs)
            return if (kotlin.math.abs(near - t) <= 2500) near.coerceIn(0, maxMs)
            else t.coerceIn(0, maxMs)
        }

        /**
         * Complete-thought trimming: pull the clip start back to the nearest
         * sentence start (within 4s) and push the end forward to the nearest
         * sentence end (within 4s), so clips never begin/end mid-thought.
         * Terminal punctuation (. ! ?) marks sentence ends.
         */
        private fun trimToCompleteThought(
            startMs: Long,
            endMs: Long,
            words: List<CaptionWord>,
            maxMs: Long,
        ): Pair<Long, Long> {
            if (words.isEmpty()) return startMs to endMs
            var s = startMs
            var e = endMs

            // Start: walk back to the first word of the current sentence
            // (the word after the nearest preceding terminal punctuation)
            val wordsBefore = words.filter { it.endMs <= startMs + 200 }
            var sentenceStart: Long? = null
            for (w in wordsBefore.asReversed()) {
                if (startMs - w.startMs > 4000) break
                if (w.text.lastOrNull() in listOf('.', '!', '?')) {
                    // sentence starts at the next word
                    val next = words.getOrNull(words.indexOf(w) + 1)
                    if (next != null && next.startMs < startMs + 1000) {
                        sentenceStart = next.startMs
                    }
                    break
                }
                sentenceStart = w.startMs // no punctuation found yet; keep walking
            }
            if (sentenceStart != null && sentenceStart < s && s - sentenceStart <= 4000) {
                s = sentenceStart.coerceAtLeast(0)
            }

            // End: walk forward to the nearest terminal punctuation
            val wordsAfter = words.filter { it.startMs >= endMs - 200 }
            for (w in wordsAfter) {
                if (w.startMs - endMs > 4000) break
                if (w.text.lastOrNull() in listOf('.', '!', '?')) {
                    e = (w.endMs + 150).coerceAtMost(maxMs)
                    break
                }
            }

            if (e <= s + 5000) return startMs to endMs // trim collapsed; keep original
            return s to e
        }
    }

    // -----------------------------------------------------------------------

    /** Filler words that are almost always safe to cut (conservative set). */
    private val FILLER_RE =
        "^(um+|uh+|uhm+|umm+|ah+|er+|erm+|hmm+)$".toRegex(RegexOption.IGNORE_CASE)

    /** Result of cutting filler words out of a clip and re-timing everything. */
    private data class TightenedClip(
        /** Words on the condensed 0-based timeline (fillers dropped). */
        val words: List<CaptionWord>,
        /** Keep intervals in absolute source seconds, for select/aselect. */
        val keepIntervalsSec: List<Pair<Double, Double>>,
        val condensedDurationMs: Long,
    )

    /**
     * Remove filler words (um/uh/...) from audio+video via keep-intervals and
     * re-time the remaining words onto a condensed timeline. Returns null
     * when there's nothing worth cutting (< 400ms of filler).
     */
    private fun tightenFillers(
        clipWords: List<CaptionWord>,
        clip: Clip,
    ): TightenedClip? {
        val fillers = clipWords.filter {
            FILLER_RE.matches(it.text.trim().trimEnd('.', ',', '!', '?'))
        }
        if (fillers.isEmpty()) return null

        // Cut intervals: filler span ± 60ms, merged, clamped to the clip
        val padMs = 60L
        val cuts = mutableListOf<Pair<Long, Long>>()
        for (f in fillers.sortedBy { it.startMs }) {
            val cs = (f.startMs - padMs).coerceAtLeast(clip.startMs)
            val ce = (f.endMs + padMs).coerceAtMost(clip.endMs)
            val last = cuts.lastOrNull()
            if (last != null && cs <= last.second) {
                cuts[cuts.lastIndex] = last.first to maxOf(last.second, ce)
            } else {
                cuts.add(cs to ce)
            }
        }
        val removedMs = cuts.sumOf { it.second - it.first }
        if (removedMs < 400) return null

        // Keep intervals (absolute ms)
        val keeps = mutableListOf<Pair<Long, Long>>()
        var cursor = clip.startMs
        for ((cs, ce) in cuts) {
            if (cs > cursor) keeps.add(cursor to cs)
            cursor = maxOf(cursor, ce)
        }
        if (cursor < clip.endMs) keeps.add(cursor to clip.endMs)
        if (keeps.isEmpty()) return null

        // How much cut time precedes timestamp t (handles partial overlaps)
        fun removedBefore(t: Long): Long {
            var r = 0L
            for ((cs, ce) in cuts) {
                if (t <= cs) break
                r += minOf(t, ce) - cs
            }
            return r
        }

        val fillerSet = fillers.toSet()
        val remapped = clipWords
            .filter { it !in fillerSet }
            .mapNotNull { w ->
                val ns = w.startMs - removedBefore(w.startMs) - clip.startMs
                val ne = w.endMs - removedBefore(w.endMs) - clip.startMs
                if (ne <= ns + 40) null else CaptionWord(w.text, ns, ne)
            }
        if (remapped.isEmpty()) return null

        return TightenedClip(
            words = remapped,
            keepIntervalsSec = keeps.map { (a, b) ->
                a / 1000.0 to b / 1000.0
            },
            condensedDurationMs = (clip.endMs - clip.startMs) - removedMs,
        )
    }

    /**
     * Laughter/energy punch-in intervals: [laughter]/[laughs] tokens and
     * shouted ALL-CAPS words get a 0.8s zoom punch. Times on the given
     * word timeline (caller remaps for tightened clips).
     */
    private fun findPunchIntervals(
        words: List<CaptionWord>,
        clipStartMs: Long,
        clipEndMs: Long,
    ): List<Pair<Long, Long>> {
        val triggers = words.filter { w ->
            val t = w.text.lowercase().trim('[', ']', '(', ')')
            t in setOf("laughter", "laughs", "laughing", "haha") ||
                    (w.text.length > 3 && w.text.all { c -> !c.isLetter() || c.isUpperCase() } &&
                            w.text.any { it == '!' })
        }.filter { it.startMs >= clipStartMs && it.endMs <= clipEndMs }
        if (triggers.isEmpty()) return emptyList()

        val intervals = mutableListOf<Pair<Long, Long>>()
        for (w in triggers.sortedBy { it.startMs }.take(4)) {
            val s = (w.startMs - 250).coerceAtLeast(clipStartMs)
            val e = (w.endMs + 550).coerceAtMost(clipEndMs)
            val last = intervals.lastOrNull()
            if (last != null && s <= last.second) {
                intervals[intervals.lastIndex] = last.first to maxOf(last.second, e)
            } else {
                intervals.add(s to e)
            }
        }
        return intervals
    }

    /**
     * Hook line for the overlay: the clip's first sentence, capped at
     * ~70 chars. Null when the clip has no words.
     */
    private fun buildHookText(words: List<CaptionWord>): String? {
        if (words.isEmpty()) return null
        val sb = StringBuilder()
        for (w in words) {
            if (sb.length > 70) break
            if (sb.isNotEmpty()) sb.append(' ')
            sb.append(w.text.trim())
            if (w.text.trim().lastOrNull() in listOf('.', '!', '?')) break
        }
        val text = sb.toString().trim().trimEnd('.', ',', ';', ':')
        return text.ifEmpty { null }?.take(70)
    }

    private inner class FFmpegClipExporter : ClipExporter {
        override suspend fun export(
            videoPath: String,
            clip: Clip,
            words: List<CaptionWord>,
            style: CaptionStyle,
            captionPosition: Pair<Float, Float>,
            outputPath: String,
            onProgress: (fraction: Float) -> Unit
        ): String = withContext(Dispatchers.IO) {
            val clipWords =
                words.filter { it.startMs >= clip.startMs && it.endMs <= clip.endMs }

            // 0. Filler removal: cut um/uh/... from A/V and re-time captions.
            //    When there's nothing worth cutting this returns null and we
            //    take the regular path below.
            val tightened = tightenFillers(clipWords, clip)

            // Words + timeline the ASS file and punch detection will use
            val assWords: List<CaptionWord>
            val assOffsetMs: Long
            if (tightened != null) {
                assWords = tightened.words
                assOffsetMs = 0L
            } else {
                assWords = clipWords
                assOffsetMs = clip.startMs
            }

            // 1. Locate the speaker (motion energy) so the vertical crop
            //    follows the action instead of blindly centering.
            //    Ambiguous motion -> blurred-fill letterbox fallback.
            //    Computed before ASS so captions can dodge the face region.
            val cropPlan = try {
                videoEngine.detectSpeakerPlan(
                    videoPath,
                    clip.startMs,
                    clip.durationMs,
                )
            } catch (e: Exception) {
                Log.w(TAG, "Speaker tracking failed, using blur fill", e)
                VideoEngine.CropPlan(0.5f, true)
            }

            // 2. Hook line: first sentence of the clip, burned in up top
            val hookText = buildHookText(assWords)

            // 3. Generate ASS subtitle file for the clip's words
            val assFile = File(context.cacheDir, "captions_${System.currentTimeMillis()}.ass")
            try {
                generateAssFile(
                    assFile,
                    assWords,
                    assOffsetMs,
                    style,
                    captionPosition,
                    speakerX = cropPlan.centerX,
                    hookText = hookText,
                )

                // 4. Laughter/energy punch-in intervals (zoom 1.12x)
                val punchMs = findPunchIntervals(
                    assWords,
                    assOffsetMs,
                    assOffsetMs + (tightened?.condensedDurationMs ?: clip.durationMs),
                )

                // 5. Export vertical clip with burned-in captions
                val progressTotalMs =
                    (tightened?.condensedDurationMs ?: clip.durationMs).toFloat()
                val success = if (tightened != null) {
                    videoEngine.exportTightened(
                        inputPath = videoPath,
                        outputPath = outputPath,
                        keepIntervalsSec = tightened.keepIntervalsSec,
                        assPath = assFile.absolutePath,
                        cropCenterX = cropPlan.centerX,
                        useBlurFill = cropPlan.useBlurFill,
                        punchIntervalsSec = punchMs.map {
                            it.first / 1000.0 to it.second / 1000.0
                        },
                        onProgress = { stats ->
                            val fraction = (stats.timeMs.toFloat() / progressTotalMs)
                                .coerceIn(0f, 1f)
                            onProgress(fraction)
                        }
                    )
                } else {
                    videoEngine.exportVerticalClip(
                        inputPath = videoPath,
                        outputPath = outputPath,
                        startMs = clip.startMs,
                        durationMs = clip.durationMs,
                        assPath = assFile.absolutePath,
                        captionStyle = style.name.lowercase(),
                        cropCenterX = cropPlan.centerX,
                        useBlurFill = cropPlan.useBlurFill,
                        // punchMs is on the absolute source timeline; the
                        // engine converts to clip-relative internally
                        punchIntervalsMs = punchMs,
                        onProgress = { stats ->
                            // Convert time-based progress to fraction
                            val fraction = (stats.timeMs.toFloat() / clip.durationMs)
                                .coerceIn(0f, 1f)
                            onProgress(fraction)
                        }
                    )
                }

                if (!success) {
                    throw IllegalStateException("FFmpeg export failed")
                }

                outputPath
            } finally {
                assFile.delete()
            }
        }

        /**
         * Generate an ASS subtitle file with the specified style.
         * Times are relative to clip start.
         *
         * @param speakerX speaker's horizontal position (0..1); captions are
         * nudged away from the face region (face-safe positioning).
         * @param hookText optional hook line burned in for the first 2.5s.
         */
        private fun generateAssFile(
            file: File,
            words: List<CaptionWord>,
            clipStartMs: Long,
            style: CaptionStyle,
            position: Pair<Float, Float>,
            speakerX: Float = 0.5f,
            hookText: String? = null,
        ) {
            val sb = StringBuilder()

            // ASS header
            sb.appendLine("[Script Info]")
            sb.appendLine("ScriptType: v4.00+")
            sb.appendLine("PlayResX: 1080")
            sb.appendLine("PlayResY: 1920")
            sb.appendLine("WrapStyle: 2")
            sb.appendLine()
            sb.appendLine("[V4+ Styles]")

            // Face-safe positioning: nudge captions away from the speaker's
            // horizontal third so text never sits on the face. Top-left
            // alignment (an7) so \pos matches the preview's top-left semantics.
            val safeShift = when {
                speakerX < 0.4f -> 0.07f
                speakerX > 0.6f -> -0.07f
                else -> 0f
            }
            val posX = ((position.first + safeShift) * 1080).toInt().coerceIn(0, 1080)
            val posY = (position.second * 1920).toInt().coerceIn(0, 1920)

            // Active-word highlight color per style (ASS BBGGRR)
            val activeColor = when (style) {
                CaptionStyle.SUBTITLE_BAR -> "&H000080FF&" // orange
                CaptionStyle.CAPCUT_BOX -> "&H0000FFFF&" // yellow
                CaptionStyle.HORMOZI_RED -> "&H000000FF&" // red
                CaptionStyle.MRBEAST_GREEN -> "&H0000FF00&" // green
                CaptionStyle.PODCAST_CLEAN -> "&H000080FF&" // orange
            }

            when (style) {
                CaptionStyle.SUBTITLE_BAR -> {
                    sb.appendLine(
                        "Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, " +
                                "OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, " +
                                "ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, " +
                                "Alignment, MarginL, MarginR, MarginV, Encoding"
                    )
                    // White text on semi-transparent black bar, top-left aligned
                    sb.appendLine(
                        "Style: Default,Noto Sans Devanagari,64,&H00FFFFFF,&H000019FF,&H00000000,&H80000000," +
                                "1,0,0,0,100,100,0,0,1,2,0,7,10,10,10,1"
                    )
                }
                CaptionStyle.CAPCUT_BOX -> {
                    sb.appendLine(
                        "Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, " +
                                "OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, " +
                                "ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, " +
                                "Alignment, MarginL, MarginR, MarginV, Encoding"
                    )
                    // Bold white with black outline, top-left aligned
                    sb.appendLine(
                        "Style: Default,Noto Sans Devanagari,72,&H00FFFFFF,&H0000FFFF,&H00000000,&H80000000," +
                                "1,0,0,0,100,100,1,0,1,3,0,7,10,10,10,1"
                    )
                }
                CaptionStyle.HORMOZI_RED -> {
                    sb.appendLine(
                        "Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, " +
                                "OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, " +
                                "ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, " +
                                "Alignment, MarginL, MarginR, MarginV, Encoding"
                    )
                    // Hormozi-style: extra-bold white, active word red
                    sb.appendLine(
                        "Style: Default,Noto Sans Devanagari,76,&H00FFFFFF,&H000000FF,&H00000000,&H80000000," +
                                "1,0,0,0,100,100,1,0,1,4,0,7,10,10,10,1"
                    )
                }
                CaptionStyle.MRBEAST_GREEN -> {
                    sb.appendLine(
                        "Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, " +
                                "OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, " +
                                "ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, " +
                                "Alignment, MarginL, MarginR, MarginV, Encoding"
                    )
                    // MrBeast-style: extra-bold white, active word green
                    sb.appendLine(
                        "Style: Default,Noto Sans Devanagari,76,&H00FFFFFF,&H0000FF00,&H00000000,&H80000000," +
                                "1,0,0,0,100,100,1,0,1,4,0,7,10,10,10,1"
                    )
                }
                CaptionStyle.PODCAST_CLEAN -> {
                    sb.appendLine(
                        "Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, " +
                                "OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, " +
                                "ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, " +
                                "Alignment, MarginL, MarginR, MarginV, Encoding"
                    )
                    // Minimal: smaller white text, thin outline
                    sb.appendLine(
                        "Style: Default,Noto Sans Devanagari,54,&H00FFFFFF,&H000019FF,&H00000000,&H80000000," +
                                "0,0,0,0,100,100,0,0,1,1,1,7,10,10,10,1"
                    )
                }
            }
            // Hook overlay style: big yellow hook line near the top
            sb.appendLine(
                "Style: Hook,Noto Sans Devanagari,84,&H0000FFFF,&H000019FF,&H00000000,&H80000000," +
                        "1,0,0,0,100,100,0,0,1,3,0,7,10,10,10,1"
            )

            sb.appendLine()
            sb.appendLine("[Events]")
            sb.appendLine("Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text")

            // Group words into subtitle lines (max ~8 words per line for readability)
            val lines = mutableListOf<List<CaptionWord>>()
            var currentLine = mutableListOf<CaptionWord>()
            for (word in words) {
                currentLine.add(word)
                if (currentLine.size >= 8) {
                    lines.add(currentLine)
                    currentLine = mutableListOf()
                }
            }
            if (currentLine.isNotEmpty()) lines.add(currentLine)

            // Write dialogue events — karaoke style (Opus/CapCut-style):
            // one event per word, with the currently-spoken word highlighted
            // and a subtle pop animation (\fscx\fscy settle). Gaps under
            // 150ms are snapped shut; every event fades 80ms in/out.
            // Word timings are contiguous, so the line reads seamlessly.
            val highlightOn =
                "{\\1c$activeColor\\fscx122\\fscy122\\t(0,130,\\fscx100\\fscy100)}"
            val highlightOff = "{\\1c&H00FFFFFF&\\fscx100\\fscy100}"
            // Hook overlay: first 2.5s get the hook line near the top
            if (hookText != null) {
                val hookEsc = hookText
                    .replace("\\", "\\\\")
                    .replace("{", "\\{")
                    .replace("}", "\\}")
                val hookEnd = words.firstOrNull()
                    ?.let { ((it.endMs - clipStartMs) + 2500).coerceAtMost(2500) }
                    ?: 2500L
                sb.appendLine(
                    "Dialogue: 0,${formatAssTime(0)},${formatAssTime(hookEnd)}," +
                            "Hook,,0,0,0,,{\\pos(540,300)\\fad(120,120)}$hookEsc"
                )
            }
            for (line in lines) {
                if (line.isEmpty()) continue
                for ((i, w) in line.withIndex()) {
                    val startMs = (w.startMs - clipStartMs).coerceAtLeast(0)
                    // Gap-snapping: absorb tiny gaps into the word event
                    val nextStart = line.getOrNull(i + 1)?.startMs
                    var endMs = (w.endMs - clipStartMs).coerceAtLeast(0)
                    if (nextStart != null && nextStart - w.endMs in 1..150) {
                        endMs = (nextStart - clipStartMs).coerceAtLeast(0)
                    }
                    if (endMs <= startMs) continue
                    val text = line.mapIndexed { j, word ->
                        val esc = word.text
                            .replace("\\", "\\\\")
                            .replace("{", "\\{")
                            .replace("}", "\\}")
                        if (j == i) "$highlightOn$esc$highlightOff" else esc
                    }.joinToString(" ")

                    sb.appendLine(
                        "Dialogue: 0,${formatAssTime(startMs)},${formatAssTime(endMs)}," +
                                "Default,,0,0,0,,{\\pos($posX,$posY)\\fad(80,80)}$text"
                    )
                }
            }

            file.writeText(sb.toString())
            Log.d(TAG, "ASS file written: ${file.absolutePath} (${words.size} words, ${lines.size} lines)")
        }

        private fun formatAssTime(ms: Long): String {
            val totalSec = ms / 1000
            val hours = totalSec / 3600
            val minutes = (totalSec % 3600) / 60
            val seconds = totalSec % 60
            val centis = (ms % 1000) / 10
            return String.format("%d:%02d:%02d.%02d", hours, minutes, seconds, centis)
        }
    }
}
