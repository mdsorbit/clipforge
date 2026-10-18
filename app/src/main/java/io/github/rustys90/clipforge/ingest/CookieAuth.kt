package io.github.rustys90.clipforge.ingest

import android.content.Context
import android.util.Log
import android.webkit.CookieManager
import java.io.File

/**
 * YouTube sign-in via cookies (Seal's pattern).
 *
 * The user logs in to youtube.com in an in-app WebView with a throwaway
 * Google account. The app NEVER sees the password — it only harvests the
 * cookies afterwards and writes them as a Netscape cookies.txt that yt-dlp
 * consumes via `--cookies`. Authenticated requests dodge far more of
 * YouTube's bot checks than anonymous ones.
 *
 * Cookies last weeks; the UI offers re-login and sign-out.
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

    /**
     * Converts a WebView "name=value; name2=value2" header into a Netscape
     * cookie file for youtube.com. Returns false when nothing usable was found.
     */
    fun saveCookies(context: Context, cookieHeader: String): Boolean {
        val pairs = cookieHeader.split(";")
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("__Host-", ignoreCase = true) }
            .mapNotNull { part ->
                val eq = part.indexOf('=')
                if (eq <= 0) null
                else part.substring(0, eq).trim() to part.substring(eq + 1).trim()
            }
            .filter { (name, value) -> name.isNotBlank() && value.isNotBlank() }
            .distinctBy { it.first }
        if (pairs.isEmpty()) {
            Log.w(TAG, "No usable cookies in header")
            return false
        }
        val expiry = System.currentTimeMillis() / 1000 + COOKIE_TTL_SEC
        val dir = File(context.filesDir, COOKIE_DIR).apply { mkdirs() }
        val content = buildString {
            appendLine("# Netscape HTTP Cookie File")
            appendLine("# Harvested by ClipForge from an in-app YouTube sign-in")
            for ((name, value) in pairs) {
                appendLine(".youtube.com\tTRUE\t/\tTRUE\t$expiry\t$name\t$value")
            }
        }
        return try {
            File(dir, COOKIE_FILE).writeText(content)
            Log.i(TAG, "Saved ${pairs.size} YouTube cookies")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to write cookies file", e)
            false
        }
    }

    /** Deletes saved cookies and clears the WebView cookie jar. */
    fun signOut(context: Context) {
        try {
            cookiesFile(context).delete()
        } catch (_: Exception) { }
        try {
            val cm = CookieManager.getInstance()
            cm.removeAllCookies(null)
            cm.flush()
        } catch (e: Exception) {
            Log.w(TAG, "Could not clear WebView cookies", e)
        }
    }
}
