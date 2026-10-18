package io.github.rustys90.clipforge.ui

/**
 * Turns a real 0f..1f progress signal into a human ETA string.
 *
 * Rate is measured with an exponential moving average so early noise
 * doesn't swing the estimate; the ETA only appears once enough genuine
 * movement has been observed. Call [reset] when a new stage begins.
 */
class EtaEstimator {
    private var startNs = 0L
    private var lastNs = 0L
    private var lastProgress = 0f
    private var smoothedRate = 0f // progress fraction per second

    fun reset() {
        val now = System.nanoTime()
        startNs = now
        lastNs = now
        lastProgress = 0f
        smoothedRate = 0f
    }

    /**
     * Feed the latest real progress; returns a human ETA like
     * "About 2 min left", or null when the estimate isn't trustworthy yet.
     */
    fun update(progress: Float): String? {
        val now = System.nanoTime()
        if (startNs == 0L) reset()
        val p = progress.coerceIn(0f, 1f)
        if (p >= 0.999f) return "Almost done…"
        val dtSec = (now - lastNs) / 1e9
        // Only learn from genuine forward movement, sampled ≥250ms apart.
        if (dtSec >= 0.25 && p > lastProgress + 0.0005f) {
            val instant = ((p - lastProgress) / dtSec).toFloat()
            smoothedRate = if (smoothedRate <= 0f) instant
            else smoothedRate * 0.7f + instant * 0.3f
            lastProgress = p
            lastNs = now
        }
        if (p < 0.03f || smoothedRate <= 0f) return null
        val remainSec = (1f - p) / smoothedRate
        return formatEta(remainSec)
    }

    private fun formatEta(remainSec: Float): String = when {
        remainSec < 8 -> "Almost done…"
        remainSec < 50 -> "About ${remainSec.toInt()} sec left"
        remainSec < 95 -> "About a minute left"
        else -> "About ${(remainSec / 60).toInt()} min left"
    }
}
