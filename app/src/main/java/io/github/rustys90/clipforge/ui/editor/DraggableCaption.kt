package io.github.rustys90.clipforge.ui.editor

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt

/**
 * Caption overlay the user drags with a finger inside the 9:16 preview.
 *
 * [position] is the normalized (0..1) top-left corner of the caption box;
 * [onPositionChange] reports the same normalized coordinate while dragging.
 * The active caption chunk (words grouped by >900ms gaps) at [playheadMs]
 * is rendered in the selected [style].
 */
@Composable
fun DraggableCaption(
    words: List<CaptionWord>,
    playheadMs: Long,
    style: CaptionStyle,
    position: Pair<Float, Float>,
    onPositionChange: (x: Float, y: Float) -> Unit,
    modifier: Modifier = Modifier
) {
    BoxWithConstraints(modifier = modifier) {
        val maxW = constraints.maxWidth.toFloat().coerceAtLeast(1f)
        val maxH = constraints.maxHeight.toFloat().coerceAtLeast(1f)

        var dragPx by remember {
            mutableStateOf(Offset(position.first * maxW, position.second * maxH))
        }
        // keep in sync when the ViewModel moves it (e.g. style change recenters)
        LaunchedEffect(position, maxW, maxH) {
            dragPx = Offset(position.first * maxW, position.second * maxH)
        }

        val chunk = activeChunk(words, playheadMs)

        Box(
            modifier = Modifier
                .offset { IntOffset(dragPx.x.roundToInt(), dragPx.y.roundToInt()) }
                .pointerInput(maxW, maxH) {
                    detectDragGestures { change, dragAmount ->
                        change.consume()
                        val nx = ((dragPx.x + dragAmount.x) / maxW).coerceIn(0f, 1f)
                        val ny = ((dragPx.y + dragAmount.y) / maxH).coerceIn(0f, 1f)
                        dragPx = Offset(nx * maxW, ny * maxH)
                        onPositionChange(nx, ny)
                    }
                }
        ) {
            if (chunk.isNotEmpty()) {
                when (style) {
                    CaptionStyle.SUBTITLE_BAR,
                    CaptionStyle.PODCAST_CLEAN -> SubtitleBar(chunk)
                    CaptionStyle.CAPCUT_BOX,
                    CaptionStyle.HORMOZI_RED,
                    CaptionStyle.MRBEAST_GREEN -> CapCutBox(chunk, playheadMs)
                }
            }
        }
    }
}

/** Groups words into chunks split by pauses longer than [gapMs]. */
internal fun chunkWords(
    words: List<CaptionWord>,
    gapMs: Long = 900L
): List<List<CaptionWord>> {
    if (words.isEmpty()) return emptyList()
    val chunks = mutableListOf<MutableList<CaptionWord>>()
    var current = mutableListOf(words.first())
    for (w in words.drop(1)) {
        if (w.startMs - current.last().endMs > gapMs) {
            chunks.add(current)
            current = mutableListOf()
        }
        current.add(w)
    }
    chunks.add(current)
    return chunks
}

/** Chunk containing the playhead, or the nearest upcoming one. */
private fun activeChunk(words: List<CaptionWord>, playheadMs: Long): List<CaptionWord> {
    val chunks = chunkWords(words)
    return chunks.firstOrNull { chunk ->
        chunk.any { w -> playheadMs in w.startMs..w.endMs }
    } ?: chunks.firstOrNull { chunk ->
        (chunk.lastOrNull()?.endMs ?: 0L) >= playheadMs
    }.orEmpty()
}

@Composable
private fun SubtitleBar(chunk: List<CaptionWord>) {
    Text(
        text = chunk.joinToString(" ") { it.text },
        color = Color.White,
        fontSize = 17.sp,
        fontWeight = FontWeight.Medium,
        textAlign = TextAlign.Center,
        lineHeight = 22.sp,
        modifier = Modifier
            .background(Color.Black.copy(alpha = 0.62f), RoundedCornerShape(8.dp))
            .padding(horizontal = 14.dp, vertical = 8.dp)
    )
}

@Composable
private fun CapCutBox(chunk: List<CaptionWord>, playheadMs: Long) {
    val annotated = buildAnnotatedString {
        chunk.forEachIndexed { i, w ->
            val active = playheadMs in w.startMs..w.endMs
            if (active) {
                withStyle(
                    SpanStyle(
                        background = Color(0xFFFFE14D),
                        color = Color.Black,
                        fontWeight = FontWeight.ExtraBold
                    )
                ) { append(w.text) }
            } else {
                withStyle(
                    SpanStyle(
                        color = Color.White,
                        fontWeight = FontWeight.Bold,
                        shadow = androidx.compose.ui.graphics.Shadow(
                            color = Color.Black.copy(alpha = 0.9f),
                            offset = Offset(2f, 2f),
                            blurRadius = 3f
                        )
                    )
                ) { append(w.text) }
            }
            if (i < chunk.lastIndex) append(" ")
        }
    }
    Text(
        text = annotated,
        fontSize = 24.sp,
        textAlign = TextAlign.Center,
        lineHeight = 30.sp,
        modifier = Modifier.padding(horizontal = 12.dp)
    )
}
