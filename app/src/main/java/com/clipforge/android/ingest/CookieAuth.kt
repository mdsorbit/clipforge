package com.clipforge.android.ingest

import android.content.Context
import android.net.Uri
import android.util.Log
import java.io.File

/**
 * YouTube sign-in via imported cookies (Seal's pattern).
 *
 * WebView-based Google sign-in is dead — Google's bot detection defeats
 * embedded WebViews no matter how faithfully we proxy requests. Instead,
 * the user exports cookies.txt from a REAL browser (desktop extension or
 * Firefox Android) and imports it here. The app NEVER sees the password.
 *
 * Cookies last weeks; the UI offers re-import and sign-out.
 */
object CookieAuth {
    private const val TAG = "CookieAuth"
    private const val COOKIE_DIR = "cookies"
    private const val COOKIE_FILE = "youtube_cookies.txt"

    // 90 days — refreshed on every save.
    private const val COOKIE_TTL_SEC = 90L * 24 * 3600

    fun cookiesFile(context: Context): File =
        File(File(context.filesDir, COOKIE_DIR), COOKIE_FILE)

    fun hasCookies(context: Context): Boolean =
        cookiesFile(context).isFile && cookiesFile(context).length() > 0

    /** Clears the imported cookies — the equivalent of signing out. */
    fun signOut(context: Context) {
        if (cookiesFile(context).delete()) {
            Log.i(TAG, "Imported cookies cleared (sign-out)")
        }
    }

    /** Result of a cookie file import. */
    sealed interface ImportResult {
        data class Success(val count: Int) : ImportResult
        data class Failure(val reason: String) : ImportResult
    }

    /**
     * Imports a Netscape cookies.txt file (as exported by "Get cookies.txt
     * LOCALLY" or Cookie-Editor). Validates that the essential YouTube auth
     * cookies are present before saving.
     *
     * Required for .youtube.com: SID, HSID, LOGIN_INFO.
     * Never logs cookie values.
     */
    fun importCookiesFile(context: Context, uri: Uri): ImportResult {
        val lines = try {
            context.contentResolver.openInputStream(uri)?.bufferedReader()?.readLines()
                ?: return ImportResult.Failure("Could not read the selected file.")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to read cookie file", e)
            return ImportResult.Failure("Could not read the selected file.")
        }
        val pairs = mutableListOf<Pair<String, String>>()
        for (raw in lines) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            // Netscape format: domain \t flag \t path \t secure \t expiry \t name \t value
            // Some exporters use space-separated; handle both.
            val parts = line.split("\t", " ").filter { it.isNotEmpty() }
            if (parts.size < 7) continue
            val domain = parts[0].trim().lowercase().trimStart('.')
            if (domain != "youtube.com" && !domain.endsWith(".youtube.com")) continue
            val name = parts[5].trim()
            val value = parts[6].trim()
            if (name.isBlank() || value.isBlank()) continue
            if (name.startsWith("__Host-", ignoreCase = true)) continue
            pairs.add(name to value)
        }
        if (pairs.isEmpty()) {
            return ImportResult.Failure(
                "No youtube.com cookies found in this file. " +
                    "Make sure you exported cookies for youtube.com."
            )
        }
        val names = pairs.map { it.first }.toSet()
        val missing = listOf("SID", "HSID", "LOGIN_INFO").filter { it !in names }
        if (missing.isNotEmpty()) {
            return ImportResult.Failure(
                "Missing login cookies: ${missing.joinToString(", ")}. " +
                    "You need to be signed in to YouTube in the browser " +
                    "before exporting."
            )
        }
        val distinct = pairs.distinctBy { it.first }
        val expiry = System.currentTimeMillis() / 1000 + COOKIE_TTL_SEC
        val dir = File(context.filesDir, COOKIE_DIR).apply { mkdirs() }
        val content = buildString {
            appendLine("# Netscape HTTP Cookie File")
            appendLine("# Imported into Clipforge by the user")
            for ((name, value) in distinct) {
                appendLine(".youtube.com\tTRUE\t/\tTRUE\t$expiry\t$name\t$value")
            }
        }
        return try {
            File(dir, COOKIE_FILE).writeText(content)
            // Log count only — NEVER cookie values.
            Log.i(TAG, "Imported ${distinct.size} YouTube cookies (SID=***, HSID=***, LOGIN_INFO=***)")
            ImportResult.Success(distinct.size)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to write cookies file", e)
            ImportResult.Failure("Could not save cookies on this device.")
        }
    }
}
