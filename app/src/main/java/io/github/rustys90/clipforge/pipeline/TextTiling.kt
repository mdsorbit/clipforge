package io.github.rustys90.clipforge.pipeline

import io.github.rustys90.clipforge.ui.editor.CaptionWord
import kotlin.math.sqrt

/**
 * Hearst TextTiling topic segmentation (simplified, fully offline).
 *
 * Splits a word-timed transcript into topically coherent blocks by comparing
 * term-frequency vectors of adjacent token blocks; deep "valleys" in the
 * similarity curve mark topic shifts. Returns boundary timestamps (ms).
 *
 * Pure math, zero dependencies — a Kotlin port of the algorithm used by
 * ClipsAI-style pipelines and clippyme's MIT implementation (paraphrased,
 * not copied).
 */
object TextTiling {

    private const val SEQ_TOKENS = 20   // tokens per sequence
    private const val BLOCK_SEQS = 6    // sequences per comparison block

    private val STOPWORDS = setOf(
        "the", "a", "an", "and", "or", "but", "in", "on", "at", "to", "for",
        "of", "with", "by", "is", "it", "its", "this", "that", "these", "those",
        "i", "you", "he", "she", "we", "they", "me", "him", "her", "us", "them",
        "my", "your", "his", "our", "their", "was", "were", "are", "be", "been",
        "have", "has", "had", "do", "does", "did", "will", "would", "could",
        "should", "can", "not", "no", "yes", "so", "as", "if", "then", "than",
        "too", "very", "just", "like", "get", "got", "go", "going", "went",
        "one", "two", "also", "well", "now", "here", "there", "what", "when",
        "where", "who", "how", "why", "which", "all", "any", "some", "more",
        "most", "other", "into", "out", "up", "down", "about", "um", "uh"
    )

    private data class Seq(val startMs: Long, val endMs: Long, val counts: Map<String, Int>)

    /**
     * Compute topic boundary timestamps (ms) for a word-timed transcript.
     * Returns empty when the transcript is too short for segmentation.
     */
    fun computeBoundaries(words: List<CaptionWord>): List<Long> {
        val tokens = words.mapNotNull { w ->
            val t = w.text.lowercase().trim('.', ',', '!', '?', '"', '\'', ':', ';')
            if (t.isBlank() || t in STOPWORDS) null else w to t
        }
        if (tokens.size < SEQ_TOKENS * 4) return emptyList()

        // Group into token sequences
        val seqs = tokens.chunked(SEQ_TOKENS).map { chunk ->
            val counts = mutableMapOf<String, Int>()
            for ((_, t) in chunk) counts[t] = (counts[t] ?: 0) + 1
            Seq(chunk.first().first.startMs, chunk.last().first.endMs, counts)
        }
        if (seqs.size < BLOCK_SEQS * 2 + 1) return emptyList()

        // Similarity between adjacent blocks at each gap
        val sims = DoubleArray(seqs.size - 1) { g ->
            val left = seqs.subList(maxOf(0, g - BLOCK_SEQS + 1), g + 1)
            val right = seqs.subList(g + 1, minOf(seqs.size, g + 1 + BLOCK_SEQS))
            cosine(mergeCounts(left), mergeCounts(right))
        }

        // Depth score per gap: how deep a valley it sits in
        val depths = DoubleArray(sims.size) { g ->
            val s = sims[g]
            var leftPeak = s
            var i = g - 1
            while (i >= 0 && sims[i] >= leftPeak) { leftPeak = sims[i]; i-- }
            if (i >= 0) leftPeak = maxOf(leftPeak, sims[i])
            var rightPeak = s
            var j = g + 1
            while (j < sims.size && sims[j] >= rightPeak) { rightPeak = sims[j]; j++ }
            if (j < sims.size) rightPeak = maxOf(rightPeak, sims[j])
            (leftPeak - s) + (rightPeak - s)
        }

        val mean = depths.average()
        val std = sqrt(depths.map { (it - mean) * (it - mean) }.average())
        val threshold = mean + std
        if (threshold <= 0.01) return emptyList()

        // Boundaries at deep valleys, with non-maximum suppression
        val bounds = mutableListOf<Long>()
        var lastGap = -10
        for (g in depths.indices) {
            if (depths[g] > threshold && g - lastGap >= 3) {
                // timestamp = middle of the gap between sequences
                bounds.add((seqs[g].endMs + seqs[g + 1].startMs) / 2)
                lastGap = g
            }
        }
        return bounds
    }

    private fun mergeCounts(seqs: List<Seq>): Map<String, Int> {
        val m = mutableMapOf<String, Int>()
        for (s in seqs) for ((k, v) in s.counts) m[k] = (m[k] ?: 0) + v
        return m
    }

    private fun cosine(a: Map<String, Int>, b: Map<String, Int>): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        var dot = 0.0
        for ((k, v) in a) dot += v * (b[k] ?: 0)
        val na = sqrt(a.values.sumOf { (it * it).toDouble() })
        val nb = sqrt(b.values.sumOf { (it * it).toDouble() })
        return if (na == 0.0 || nb == 0.0) 0.0 else dot / (na * nb)
    }
}
