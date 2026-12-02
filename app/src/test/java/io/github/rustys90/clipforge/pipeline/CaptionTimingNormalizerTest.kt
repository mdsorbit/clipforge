package io.github.rustys90.clipforge.pipeline

import io.github.rustys90.clipforge.ui.editor.CaptionWord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptionTimingNormalizerTest {
    @Test fun sortsWordsAndRemovesBlankTokens() {
        val result = CaptionTimingNormalizer.normalize(
            listOf(
                CaptionWord("दूसरा", 200, 300),
                CaptionWord(" ", 100, 150),
                CaptionWord("पहला", 0, 100)
            )
        )
        assertEquals(listOf("पहला", "दूसरा"), result.map { it.text })
    }

    @Test fun clampsNegativeAndOverlappingTimes() {
        val result = CaptionTimingNormalizer.normalize(
            listOf(
                CaptionWord("एक", -20, 100),
                CaptionWord("दो", 60, 90),
                CaptionWord("तीन", 180, 180)
            )
        )
        assertEquals(0L, result[0].startMs)
        assertTrue(result.all { it.endMs > it.startMs })
        assertTrue(result.zipWithNext().all { (a, b) -> b.startMs >= a.endMs })
        assertEquals(100L, result[1].startMs)
    }
}
