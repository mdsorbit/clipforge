package com.clipforge.android

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.util.Log
import com.clipforge.android.ingest.PlayerConfigProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Catches every uncaught exception, persists the stack trace, then lets the
 * process die as usual. On the next launch the home screen offers the report
 * for viewing/copying, so a crash on the user's phone becomes diagnosable
 * instead of a mystery.
 */
class ClipforgeApp : Application() {

    /** App-lifetime scope for fire-and-forget background warming. */
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                CrashReporter.save(this, thread, throwable)
            } catch (_: Exception) {
                // Never interfere with the dying process.
            } finally {
                previous?.uncaughtException(thread, throwable)
            }
        }

        // Tier 0.3: warm the self-healing player configs on app start so the
        // first download of the session already runs on fresh client params.
        // Fail-closed: refresh never throws, and a stale offline device just
        // keeps the bundled/cached config.
        appScope.launch {
            runCatching { PlayerConfigProvider.refreshIfStale(this@ClipforgeApp) }
                .onFailure { Log.w("ClipforgeApp", "player config warm failed", it) }
        }
    }
}

object CrashReporter {
    private const val TAG = "CrashReporter"
    private const val DIR = "crashes"
    private const val MAX_FILES = 5

    fun save(context: Context, thread: Thread, throwable: Throwable) {
        try {
            val dir = File(context.filesDir, DIR).apply { mkdirs() }
            val stamp = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date())
            // Version via PackageManager (BuildConfig not generated in this build).
            val (vName, vCode) = try {
                val pi = context.packageManager.getPackageInfo(context.packageName, 0)
                val code = if (android.os.Build.VERSION.SDK_INT >= 28)
                    pi.longVersionCode.toString() else pi.versionCode.toString()
                pi.versionName.orEmpty() to code
            } catch (_: Exception) { "" to "" }
            val header = buildString {
                appendLine("Clipforge crash report — $stamp")
                appendLine("Thread: ${thread.name}")
                appendLine("App: $vName ($vCode)")
                appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE}, SDK ${Build.VERSION.SDK_INT})")
                appendLine("---")
            }
            val trace = header + Log.getStackTraceString(throwable)
            File(dir, "crash_$stamp.txt").writeText(trace)
            // Keep only the newest few.
            dir.listFiles()
                ?.sortedBy { it.name }
                ?.dropLast(MAX_FILES)
                ?.forEach { runCatching { it.delete() } }
            Log.e(TAG, "Crash report saved")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save crash report", e)
        }
    }

    fun pendingReports(context: Context): List<File> {
        val dir = File(context.filesDir, DIR)
        if (!dir.isDirectory) return emptyList()
        return dir.listFiles { f -> f.isFile && f.name.startsWith("crash_") }
            ?.sortedByDescending { it.name } ?: emptyList()
    }

    fun clear(context: Context) {
        File(context.filesDir, DIR).listFiles()?.forEach { runCatching { it.delete() } }
    }

    fun copyToClipboard(context: Context, text: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("Clipforge crash report", text))
    }
}
