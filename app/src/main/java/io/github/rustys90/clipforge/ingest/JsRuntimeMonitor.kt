package io.github.rustys90.clipforge.ingest

import android.content.Context
import android.util.Log
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Observability for yt-dlp's JavaScript runtime (EJS/QuickJS) layer.
 *
 * Two hard-won facts drive this monitor:
 *  1. youtubedl-android 0.18.1 already passes
 *     `--js-runtimes quickjs:<nativeLibraryDir>/libqjs.so` on EVERY request
 *     (verified in the wrapper's decompiled executeImpl) — we must not add it
 *     again, but we must confirm it is actually honored.
 *  2. yt-dlp degrades SILENTLY without a JS runtime: it falls back to
 *     JS-less clients and prints only a warning ("No supported JavaScript
 *     runtime could be found") or a verbose-only
 *     "[jsc] JS Challenge Providers: ... quickjs (unavailable)" line.
 *     Without this monitor, a dead solver looks like "YouTube is broken".
 */
object JsRuntimeMonitor {

    private const val TAG = "JsRuntimeMonitor"

    /** Parsed from `yt-dlp --version` (format YYYY.MM.DD). Null until checked. */
    @Volatile
    var executingVersion: String? = null
        private set

    @Volatile
    var quickJsPresent: Boolean = false
        private set

    @Volatile
    var solverIgnored: Boolean = false
        private set

    /**
     * One-time check at init (IO thread). Never throws: every failure is
     * logged and leaves the state fields at their safe defaults.
     */
    suspend fun check(context: Context) = withContext(Dispatchers.IO) {
        // 1. Is the QuickJS binary where the wrapper expects it?
        val qjs = File(context.applicationInfo.nativeLibraryDir, "libqjs.so")
        quickJsPresent = qjs.exists()
        Log.i(TAG, "QuickJS at ${qjs.absolutePath}: present=$quickJsPresent " +
            "(wrapper passes --js-runtimes automatically)")

        // 2. What yt-dlp actually executes (bundled 2025.11.12, or whatever
        //    the 24h auto-update pulled).
        try {
            val resp = YoutubeDL.getInstance().execute(
                YoutubeDLRequest("--version"), null, { _, _, _ -> }
            )
            val v = Regex("""(\d{4}\.\d{2}\.\d{2})""")
                .find(resp.out ?: "")?.groupValues?.get(1)
            executingVersion = v
            if (v == null) {
                Log.w(TAG, "Could not parse yt-dlp version from: ${(resp.out ?: "").take(80)}")
            } else {
                val ejsCapable = v >= "2025.11.12" // string compare works on YYYY.MM.DD
                val tokenFreeClients = v >= "2026.10.10" // visionos/tv_samsung era
                Log.i(TAG, "yt-dlp executing version=$v EJS-capable=$ejsCapable " +
                    "tokenFreeClientsExpected=$tokenFreeClients")
                if (!ejsCapable) {
                    Log.e(TAG, "yt-dlp $v predates --js-runtimes: YouTube extraction WILL be degraded")
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "yt-dlp --version check failed", e)
        }
    }

    /**
     * Scans one yt-dlp invocation's output for the "solver silently ignored"
     * state. Call with out+err of every YouTube request. Never throws.
     */
    fun scanOutput(output: String) {
        try {
            if ("No supported JavaScript runtime could be found" in output) {
                if (!solverIgnored) {
                    Log.e(TAG, "SOLVER IGNORED: yt-dlp reports no usable JS runtime. " +
                        "YouTube formats will be limited. Check QuickJS presence + yt-dlp version.")
                }
                solverIgnored = true
            }
            // Verbose-only line; harmless to scan always.
            val jscLine = Regex("""JS Challenge Providers:([^\n]*)""").find(output)?.groupValues?.get(1)
            if (jscLine != null && "quickjs (unavailable)" in jscLine && "quickjs:" !in output) {
                if (!solverIgnored) {
                    Log.e(TAG, "SOLVER IGNORED: quickjs provider unavailable [$jscLine]. " +
                        "The --js-runtimes flag is not being honored.")
                }
                solverIgnored = true
            }
            // EJS solver-script provenance: the python package (yt-dlp-ejs) is
            // preferred; a failure here falls back to vendored/cached/web
            // scripts, which is a silent downgrade worth surfacing.
            if ("Failed to load challenge solver" in output) {
                Log.w(TAG, "EJS solver script failed to load from yt-dlp-ejs " +
                    "(falling back to vendored/cached/web sources)")
            }
        } catch (e: Exception) {
            Log.w(TAG, "scanOutput failed", e)
        }
    }

    /** Distinctive DRM-experiment marker (Oct 2026: logged-in tv sessions). */
    fun looksDrmProtected(output: String): Boolean =
        "drmfamilies" in output.lowercase()
}
