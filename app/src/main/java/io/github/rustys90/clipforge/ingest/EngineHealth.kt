package io.github.rustys90.clipforge.ingest

import android.content.Context
import android.util.Log

/**
 * Per-engine health tracking and token-layer kill-signal instrumentation.
 *
 * Two jobs:
 *  1. Circuit breaker — an engine that fails [MAX_FAILURES] times in a row is
 *     skipped for [SKIP_WINDOW_MS]; [DownloadChain] consults [shouldSkip]
 *     before each attempt and reports outcomes via [recordSuccess]/[recordFailure].
 *  2. Distress detection — [scanOutput] sniffs yt-dlp/engine output for the
 *     substrings that mean the token layer (not the video, not the network)
 *     is what's broken, and logs them in a grep-friendly structured form.
 *
 * Log-safety rule: engine output can contain session tokens, PO tokens, and
 * cookies. Everything logged here passes through [sanitizeForLog], which
 * redacts opaque runs longer than 40 characters and collapses whitespace to a
 * single line. Never log raw output.
 */
object EngineHealth {

    private const val TAG = "EngineHealth"
    private const val PREFS = "engine_health"

    /** Consecutive failures before the engine is skipped. */
    private const val MAX_FAILURES = 3

    /** How long a tripped engine stays skipped. */
    private const val SKIP_WINDOW_MS = 30L * 60 * 1000

    /**
     * Built-in kill-signal substrings, matched case-insensitively against
     * engine output. These are token-layer distress markers: when one hits,
     * retrying the same engine (or its close siblings) is futile until the
     * solver constants / client configuration change.
     */
    private val BUILT_IN_SIGNALS = listOf(
        "missing_pot",
        "po_token",
        "sabr",
        "drmfamilies",
        "sign in to confirm you're not a bot",
        "http 403",
        "unable to extract player",
        "js challenge",
    )

    /** Opaque token-like runs (>40 chars) are never allowed into logcat. */
    private val TOKEN_RUN = Regex("[A-Za-z0-9_\\-+/=]{41,}")

    /**
     * True when [label] tripped the breaker and is still inside its skip
     * window. Once the window expires the failure counter resets, giving the
     * engine a fresh set of chances.
     */
    fun shouldSkip(context: Context, label: String): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getInt(keyFails(label), 0) < MAX_FAILURES) return false
        val elapsed = System.currentTimeMillis() - prefs.getLong(keyLastFail(label), 0L)
        if (elapsed < SKIP_WINDOW_MS) return true
        // Cooldown expired: fresh chances.
        prefs.edit().putInt(keyFails(label), 0).apply()
        return false
    }

    /** Clears the consecutive-failure counter for [label]. */
    fun recordSuccess(context: Context, label: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putInt(keyFails(label), 0)
            .apply()
    }

    /** Bumps the consecutive-failure counter for [label] and logs it. */
    fun recordFailure(context: Context, label: String, detail: String?) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val fails = prefs.getInt(keyFails(label), 0) + 1
        prefs.edit()
            .putInt(keyFails(label), fails)
            .putLong(keyLastFail(label), System.currentTimeMillis())
            .apply()
        val clean = detail?.let { sanitizeForLog(it).take(140) }?.ifEmpty { null }
            ?: "no detail"
        Log.w(TAG, "engine [$label] failure #$fails: $clean")
    }

    /**
     * Scans yt-dlp/engine [output] for token-layer distress signals.
     *
     * @param extraSignals additional case-insensitive substrings, e.g. from
     *   `RemoteConfigLoader.load(context).killSignals` (kept as a parameter
     *   because [RemoteConfigLoader.load] is suspend and this is not).
     * @return true when at least one kill-signal hit.
     */
    fun scanOutput(
        label: String,
        output: String,
        extraSignals: List<String> = emptyList(),
    ): Boolean {
        if (output.isEmpty()) return false
        val haystack = output.lowercase()
        val signals = (BUILT_IN_SIGNALS + extraSignals)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        var hit = false
        for (signal in signals) {
            val idx = haystack.indexOf(signal.lowercase())
            if (idx >= 0) {
                hit = true
                Log.w(
                    TAG,
                    "KILL-SIGNAL [$label]: $signal — " +
                        contextAround(output, idx, signal.length),
                )
            }
        }
        return hit
    }

    /** ~120 chars of single-line, token-redacted context around a match. */
    private fun contextAround(output: String, matchIdx: Int, matchLen: Int): String {
        val start = (matchIdx - 60).coerceAtLeast(0)
        val end = (matchIdx + matchLen + 60).coerceAtMost(output.length)
        return sanitizeForLog(output.substring(start, end)).take(120)
    }

    /**
     * Makes engine text safe for logcat: redacts opaque runs longer than 40
     * characters (tokens, session ids, base64 blobs) and collapses all
     * whitespace to single spaces.
     */
    private fun sanitizeForLog(raw: String): String {
        return TOKEN_RUN.replace(raw, "<redacted>")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun keyFails(label: String) = "fails:$label"
    private fun keyLastFail(label: String) = "last_fail_ms:$label"
}
