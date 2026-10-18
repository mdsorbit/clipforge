package com.clipforge.android.ingest

import android.content.Context
import android.util.Log

/**
 * Decides the engine attempt order for a download (Tier 0.2).
 *
 * Replaces the hardcoded if/else chain: engines are ordered dynamically by
 * [ClientHealthMonitor] score — healthy first — with recently-failed
 * engines demoted to the back. Ordering is stable within [DownloadEngine]
 * position groups (SABR stays pinned after the yt-dlp lanes), and
 * inapplicable engines (e.g. cookie lanes without sign-in) are filtered out.
 */
interface ClientFallbackStrategy {

    /**
     * The engines to attempt, in order, for [videoId].
     * Never empty in practice — callers fall back to the canonical order
     * when it is.
     */
    fun orderedEngines(videoId: String?): List<DownloadEngine>
}

/**
 * Health-ordered strategy: cooldown-demoted engines last, then healthiest
 * first, then the remote-config lane order as tiebreak, then the canonical
 * order as final tiebreak.
 */
class HealthOrderedFallbackStrategy(
    context: Context,
    private val monitor: ClientHealthMonitor,
    private val engines: List<DownloadEngine>,
    /** Remote-config `engineOrder` — tiebreak only, unknown ids ignored. */
    private val baseOrder: List<String> = emptyList(),
) : ClientFallbackStrategy {

    private companion object {
        const val TAG = "HealthOrderedFallbackStrategy"
    }

    private val appContext = context.applicationContext

    override fun orderedEngines(videoId: String?): List<DownloadEngine> {
        val rank = baseOrder.withIndex().associate { it.value to it.index }
        val canonicalIndex = engines.withIndex().associate { it.value.id to it.index }

        fun sortGroup(group: List<DownloadEngine>): List<DownloadEngine> =
            group
                .filter { it.isApplicable(appContext) }
                .sortedWith(
                    compareBy(
                        // Recently-failed engines go last.
                        { monitor.inCooldown(it.id) },
                        // Healthiest first.
                        { -monitor.healthScore(it.id) },
                        // Remote-config order breaks ties.
                        { rank[it.id] ?: Int.MAX_VALUE },
                        // Canonical order is the final tiebreak.
                        { canonicalIndex[it.id] ?: Int.MAX_VALUE },
                    )
                )

        val ordered = buildList {
            val byGroup = engines.groupBy { it.orderGroup }
            val maxGroup = (byGroup.keys.maxOrNull() ?: 0)
            for (g in 0..maxGroup) {
                val group = byGroup[g].orEmpty()
                if (g == 1) {
                    // Pinned group (SABR): applicability-filtered, never reordered.
                    addAll(group.filter { it.isApplicable(appContext) })
                } else {
                    addAll(sortGroup(group))
                }
            }
        }

        Log.i(
            TAG,
            "order for videoId=${videoId ?: "?"}: " +
                ordered.joinToString(",") {
                    "${it.id}@${"%.2f".format(monitor.healthScore(it.id))}"
                },
        )
        return ordered.ifEmpty { engines.filter { it.isApplicable(appContext) } }
    }
}
