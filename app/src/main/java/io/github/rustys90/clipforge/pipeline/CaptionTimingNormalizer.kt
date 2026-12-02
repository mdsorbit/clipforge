package io.github.rustys90.clipforge.pipeline

import io.github.rustys90.clipforge.ui.editor.CaptionWord

/**
 * Makes Whisper/VAD timestamps safe for word-by-word subtitle events.
 * Keeps source order by timestamp, removes empty tokens, and guarantees
 * positive, non-overlapping intervals (minimum 50 ms for very short tokens).
 */
internal object CaptionTimingNormalizer {
    fun normalize(words: List<CaptionWord>): List<CaptionWord> {
        var previousEnd = 0L
        return words
            .filter { it.text.isNotBlank() }
            .sortedWith(compareBy<CaptionWord> { it.startMs }.thenBy { it.endMs })
            .map { word ->
                val start = maxOf(0L, word.startMs, previousEnd)
                val end = maxOf(word.endMs, start + 50L)
                previousEnd = end
                word.copy(startMs = start, endMs = end)
            }
    }
}
