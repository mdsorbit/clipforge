package com.clipforge.android.ingest

import android.content.Context
import android.util.Log

/**
 * Per-engine health tracking with disk persistence (Tier 0.2).
 *
 * Records every engine attempt — success/failure, latency, last-failure
 * time — in SharedPreferences so the signal survives restarts. The
 * [ClientFallbackStrategy] reads [healthScore] to order engines healthiest
 * first, and [inCooldown] to demote recently-failed engines.
 *
 * This sits *alongside* [EngineHealth]'s circuit breaker: every result is
 * also forwarded to it, so the existing skip-on-repeated-failures behavior
 * is unchanged.
 */
class ClientHealthMonitor(context: Context) {

    private companion object {
        const val TAG = "ClientHealthMonitor"
        const val PREFS = "client_health_monitor"

        /** Unknown engines score neutral, between proven-good and proven-bad. */
        const val NEUTRAL_SCORE = 0.5f

        /** A fresh failure halves the score while inside this window. */
        const val RECENT_FAILURE_MS = 10L * 60 * 1000

        /** Recently-failed engines sort last while inside this window. */
        const val COOLDOWN_MS = 5L * 60 * 1000
    }

    private val appContext = context.applicationContext

    /** Records one attempt. [latencyMs] is wall-clock attempt duration. */
    fun recordResult(engineId: String, success: Boolean, latencyMs: Long) {
        val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val editor = prefs.edit()
        if (success) {
            editor.putInt(keyOk(engineId), prefs.getInt(keyOk(engineId), 0) + 1)
            EngineHealth.recordSuccess(appContext, engineId)
        } else {
            editor.putInt(keyFail(engineId), prefs.getInt(keyFail(engineId), 0) + 1)
            editor.putLong(keyLastFail(engineId), System.currentTimeMillis())
            EngineHealth.recordFailure(
                appContext, engineId, "attempt failed after ${latencyMs}ms"
            )
        }
        editor.putLong(
            keyLatency(engineId),
            prefs.getLong(keyLatency(engineId), 0L) + latencyMs.coerceAtLeast(0L),
        )
        editor.apply()
        Log.d(TAG, "recordResult [$engineId] success=$success latencyMs=$latencyMs")
    }

    /**
     * 0f..1f health score: the engine's historical success rate, dragged
     * down while a failure is fresh. Unknown engines score [NEUTRAL_SCORE].
     */
    fun healthScore(engineId: String): Float {
        val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val ok = prefs.getInt(keyOk(engineId), 0)
        val fail = prefs.getInt(keyFail(engineId), 0)
        if (ok + fail == 0) return NEUTRAL_SCORE
        var score = ok.toFloat() / (ok + fail)
        val lastFail = prefs.getLong(keyLastFail(engineId), 0L)
        if (lastFail > 0 && System.currentTimeMillis() - lastFail < RECENT_FAILURE_MS) {
            score *= 0.5f
        }
        return score.coerceIn(0f, 1f)
    }

    /** Wall-clock millis of the last recorded failure, 0 when never failed. */
    fun lastFailureAtMs(engineId: String): Long =
        appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getLong(keyLastFail(engineId), 0L)

    /** True when the engine failed within [COOLDOWN_MS] — demote it. */
    fun inCooldown(engineId: String): Boolean {
        val last = lastFailureAtMs(engineId)
        return last > 0 && System.currentTimeMillis() - last < COOLDOWN_MS
    }

    /** Mean attempt latency in ms, or null when nothing was recorded. */
    fun meanLatencyMs(engineId: String): Long? {
        val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val attempts = prefs.getInt(keyOk(engineId), 0) + prefs.getInt(keyFail(engineId), 0)
        if (attempts == 0) return null
        return prefs.getLong(keyLatency(engineId), 0L) / attempts
    }

    /** Clears all recorded health (diagnostics / "reset engines"). */
    fun clear() {
        appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().clear().apply()
    }

    private fun keyOk(id: String) = "ok:$id"
    private fun keyFail(id: String) = "fail:$id"
    private fun keyLastFail(id: String) = "last_fail_ms:$id"
    private fun keyLatency(id: String) = "latency_ms:$id"
}
