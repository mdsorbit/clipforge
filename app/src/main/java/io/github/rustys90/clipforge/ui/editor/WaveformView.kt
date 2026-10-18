package io.github.rustys90.clipforge.ui.editor

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.unit.dp

/**
 * Audio waveform strip. [peaks] holds one 0..1 amplitude per bucket.
 * The selected clip range is tinted; the playhead is drawn on top.
 */
@Composable
fun WaveformView(
    peaks: FloatArray,
    playheadMs: Long,
    durationMs: Long,
    modifier: Modifier = Modifier,
    selectedStartMs: Long? = null,
    selectedEndMs: Long? = null,
    barColor: Color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f),
    selectedBarColor: Color = MaterialTheme.colorScheme.primary,
    playheadColor: Color = MaterialTheme.colorScheme.tertiary
) {
    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(72.dp)
    ) {
        if (peaks.isEmpty() || durationMs <= 0L) {
            drawPlaceholder()
            return@Canvas
        }
        val n = peaks.size
        val barSlot = size.width / n
        val barW = (barSlot * 0.62f).coerceAtLeast(1f)
        val centerY = size.height / 2f
        val maxBarH = size.height * 0.92f

        for (i in peaks.indices) {
            val peak = peaks[i].coerceIn(0f, 1f)
            val barH = (peak * maxBarH).coerceAtLeast(2f)
            val x = i * barSlot + barSlot / 2f
            // bucket's time = center of its slot
            val bucketMs = ((i + 0.5f) / n * durationMs).toLong()
            val inSelection = selectedStartMs != null && selectedEndMs != null &&
                    bucketMs in selectedStartMs..selectedEndMs
            drawLine(
                color = if (inSelection) selectedBarColor else barColor,
                start = Offset(x, centerY - barH / 2f),
                end = Offset(x, centerY + barH / 2f),
                strokeWidth = barW
            )
        }

        // playhead
        val frac = (playheadMs.toFloat() / durationMs).coerceIn(0f, 1f)
        val px = frac * size.width
        drawLine(
            color = playheadColor,
            start = Offset(px, 0f),
            end = Offset(px, size.height),
            strokeWidth = 3f
        )
    }
}

private fun DrawScope.drawPlaceholder() {
    val centerY = size.height / 2f
    drawLine(
        color = Color.Gray.copy(alpha = 0.35f),
        start = Offset(0f, centerY),
        end = Offset(size.width, centerY),
        strokeWidth = 2f
    )
}
