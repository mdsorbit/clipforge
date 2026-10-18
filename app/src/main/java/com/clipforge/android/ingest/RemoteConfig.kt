package com.clipforge.android.ingest

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/**
 * Solver constants for the on-device PO-token minter (clean-room values).
 *
 * These are YouTube's public web-client API surface (the same constants the
 * desktop web player ships); they rotate rarely, which is exactly why they
 * live in [RemoteConfig] instead of being hard-coded at call sites.
 */
data class PoTokenConstants(
    val requestKey: String = "O43z0dpjhgX20SCx4KAo",
    val apiKey: String = "AIzaSyDyT5W0Jh49F30Pqqtyfdf7pDLFKLJoAnw",
    val createUrl: String = "https://www.youtube.com/api/jnn/v1/Create",
    val generateItUrl: String = "https://www.youtube.com/api/jnn/v1/GenerateIT",
    val visitorIdUrl: String = "https://www.youtube.com/youtubei/v1/visitor_id",
    val desktopUa: String = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36",
)

/**
 * Out-of-band configuration: solver constants, engine try-order, and extra
 * kill-signals, all updatable without an APK release.
 *
 * Resolution order in [RemoteConfigLoader.load]: fresh remote fetch → fresh
 * cached remote → stale cached remote → bundled asset → these defaults.
 * Every stage is defensive: any fetch or parse failure falls through to the
 * next stage, and [RemoteConfigLoader.load] never throws.
 */
data class RemoteConfig(
    val poToken: PoTokenConstants = PoTokenConstants(),
    /** Engine labels in preferred try-order; unknown labels ignored. */
    val engineOrder: List<String> = emptyList(),
    /** Extra kill-signal substrings (case-insensitive) beyond the built-ins. */
    val killSignals: List<String> = emptyList(),
)

/**
 * Loads [RemoteConfig] from the network, disk cache, or bundled asset.
 *
 * Remote source: a JSON file the user publishes themselves (see
 * [DEFAULT_REMOTE_URL] below). Until that file exists, every fetch 404s and
 * the loader silently falls back to the bundled asset — remote updates are
 * opt-in by publishing the file, no APK change needed.
 *
 * Callers should hold on to the returned value (e.g. in a ViewModel or a
 * lazy singleton) rather than calling [load] per download: each call with a
 * stale cache performs a network fetch.
 */
object RemoteConfigLoader {

    private const val TAG = "RemoteConfig"
    private const val PREFS = "remote_config"
    private const val KEY_URL = "url"
    private const val KEY_FETCHED_AT = "fetched_at"
    private const val KEY_BODY = "body"
    private const val KEY_OVERRIDE_URL = "override_url"
    private const val CACHE_TTL_MS = 24L * 60 * 60 * 1000
    private const val ASSET_NAME = "remote_config.json"

    // The user creates this repo/file to activate remote updates;
    // 404 → falls back silently to the bundled asset.
    private const val DEFAULT_REMOTE_URL =
        "https://raw.githubusercontent.com/Rustys90/clipforge-config/main/v1.json"

    /** Never throws. Fresh remote → fresh cache → stale cache → bundled → defaults. */
    suspend fun load(context: Context): RemoteConfig = withContext(Dispatchers.IO) {
        try {
            loadInternal(context)
        } catch (t: Throwable) {
            // Absolute last resort: even SharedPreferences/asset access failed.
            Log.w(TAG, "load failed unexpectedly; using hardcoded defaults", t)
            RemoteConfig()
        }
    }

    /**
     * Lets the user point at their own config file (e.g. a private gist raw
     * URL). Null or blank clears the override and restores the default URL.
     */
    fun setOverrideUrl(context: Context, url: String?) {
        val clean = url?.trim().orEmpty()
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().apply {
            if (clean.isEmpty()) remove(KEY_OVERRIDE_URL) else putString(KEY_OVERRIDE_URL, clean)
        }.apply()
    }

    /** The user-set override URL, or null when none is set. */
    fun getOverrideUrl(context: Context): String? {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_OVERRIDE_URL, null)?.trim()?.ifEmpty { null }
    }

    private fun loadInternal(context: Context): RemoteConfig {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val bundled = readBundled(context)

        val override = getOverrideUrl(context)
        val effectiveUrl =
            if (override != null && override.startsWith("http")) override
            else DEFAULT_REMOTE_URL

        val cachedUrl = prefs.getString(KEY_URL, null)
        val cachedAt = prefs.getLong(KEY_FETCHED_AT, 0L)
        val cachedBody = prefs.getString(KEY_BODY, null)
        val cacheMatches = cachedBody != null && cachedUrl == effectiveUrl
        val cacheFresh = cacheMatches &&
            System.currentTimeMillis() - cachedAt < CACHE_TTL_MS

        if (cacheFresh) {
            // Corrupt-but-fresh cache: fall through and refetch rather than
            // serving garbage for up to 24h.
            parse(cachedBody)?.let { return it }
            Log.w(TAG, "Cached config unparseable; refetching")
        }

        fetchBody(effectiveUrl)?.let { body ->
            parse(body)?.let { parsed ->
                prefs.edit()
                    .putString(KEY_URL, effectiveUrl)
                    .putLong(KEY_FETCHED_AT, System.currentTimeMillis())
                    .putString(KEY_BODY, body)
                    .apply()
                return parsed
            }
            Log.w(TAG, "Remote config fetched but unparseable; keeping previous")
        }

        // Fetch failed (offline, 404, …): stale cache, then bundled, then defaults.
        if (!cacheFresh && cacheMatches) {
            parse(cachedBody)?.let { return it }
        }
        return bundled ?: RemoteConfig()
    }

    /** GETs the config file. Null on any HTTP or transport failure — never throws. */
    private fun fetchBody(url: String): String? {
        return try {
            val request = Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .get()
                .build()
            sharedHttpClient.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) {
                    // 404 (user hasn't published the file yet) is the expected
                    // steady state — info level, no alarm.
                    Log.i(TAG, "Remote config fetch HTTP ${resp.code}; falling back")
                    return null
                }
                resp.body?.string()?.trim()?.ifEmpty { null }
            }
        } catch (e: IOException) {
            Log.i(TAG, "Remote config fetch failed (${e.message}); falling back")
            null
        }
    }

    private fun readBundled(context: Context): RemoteConfig? {
        return try {
            val body = context.assets.open(ASSET_NAME).use { stream ->
                stream.readBytes().toString(Charsets.UTF_8)
            }
            parse(body)
        } catch (e: IOException) {
            Log.w(TAG, "Bundled $ASSET_NAME missing: ${e.message}")
            null
        }
    }

    /**
     * Defensive org.json parse. Unknown fields ignored; missing fields fall
     * back to the data-class defaults; wrong types are coerced where cheap
     * (optString/optJSONArray) — anything structurally wrong returns null and
     * the caller keeps the previous config.
     */
    private fun parse(body: String): RemoteConfig? {
        return try {
            val root = JSONObject(body)
            val po = root.optJSONObject("poToken")
            val d = PoTokenConstants()
            RemoteConfig(
                poToken = PoTokenConstants(
                    requestKey = po.str("requestKey", d.requestKey),
                    apiKey = po.str("apiKey", d.apiKey),
                    createUrl = po.str("createUrl", d.createUrl),
                    generateItUrl = po.str("generateItUrl", d.generateItUrl),
                    visitorIdUrl = po.str("visitorIdUrl", d.visitorIdUrl),
                    desktopUa = po.str("desktopUa", d.desktopUa),
                ),
                engineOrder = root.stringList("engineOrder"),
                killSignals = root.stringList("killSignals"),
            )
        } catch (e: Exception) {
            Log.w(TAG, "Remote config parse failed: ${e.message}")
            null
        }
    }

    private fun JSONObject?.str(key: String, fallback: String): String {
        val v = this?.optString(key, null)?.trim()
        // "<redacted>" is what the bundled asset ships so the repo never
        // leaks a key — treat it as missing so the compiled-in default is
        // used instead of poisoning the minter with a literal placeholder.
        return if (v.isNullOrEmpty() || v.equals("<redacted>", ignoreCase = true)) fallback else v
    }

    private fun JSONObject?.stringList(key: String): List<String> {
        val arr: JSONArray = this?.optJSONArray(key) ?: return emptyList()
        val out = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            arr.optString(i, null)?.trim()?.takeIf { it.isNotEmpty() }?.let { out.add(it) }
        }
        return out
    }
}
