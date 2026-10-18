package com.clipforge.android.ingest

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException

/**
 * Self-healing YouTube player client configs (Tier 0.3).
 *
 * YouTube rotates InnerTube client versions, user agents, and API keys.
 * When a hardcoded client goes stale, whole engines die at once (wrong
 * client version → 403s, throttled streams, or the ~45s stream-death when
 * the wrong PO-token type is served). These configs move every client
 * parameter the engines use out of hard-coded constants and into a
 * versioned JSON document that can be refreshed without an APK release:
 *
 *   remote fetch → disk cache → bundled asset → hardcoded defaults.
 *
 * Clean-room implementation inspired by the *idea* behind
 * ZemerTeam/zemer-cipher's config-driven player requests; every line is
 * original. No zemer-cipher code is used or reproduced here.
 *
 * Resolution order in [PlayerConfigProvider.load]: fresh remote fetch →
 * fresh cached remote → stale cached remote → bundled asset → hardcoded
 * defaults. Every stage is defensive: any fetch, parse, or version failure
 * falls through to the next stage, and [PlayerConfigProvider.load] never
 * throws. A config whose [PlayerConfig.minAppVersion] is newer than the
 * running app is treated as invalid for that app: the app keeps its
 * bundled defaults and logs a warning (never upgrades itself into
 * incompatibility).
 */

/** One InnerTube client identity: name, version, UA, key, extras. */
data class PlayerClientConfig(
    val clientName: String,
    val clientVersion: String,
    val userAgent: String,
    /** Falls back to the app's InnerTube key when absent or redacted. */
    val apiKey: String = PlayerConfigDefaults.INNERTUBE_API_KEY,
    /** Free-form context extras (androidSdkVersion, osName, deviceMake, …). */
    val extras: Map<String, String> = emptyMap(),
)

/**
 * The versioned player-config document.
 *
 * `clients` is keyed by client type: ANDROID, WEB, TVHTML5, TV_SAMSUNG,
 * VISIONOS (more can be added remotely without an APK release).
 */
data class PlayerConfig(
    val schemaVersion: Int = 1,
    val minAppVersion: String = "1.0.0",
    val clients: Map<String, PlayerClientConfig> = PlayerConfigDefaults.clients(),
) {
    /**
     * Returns the config for [type] (case-insensitive), falling back to
     * the hardcoded default for that type, and finally to the ANDROID
     * default. Never null — engines can always build a request.
     */
    fun client(type: String): PlayerClientConfig {
        val key = type.uppercase()
        return clients[key]
            ?: PlayerConfigDefaults.clients()[key]
            ?: PlayerConfigDefaults.clients().getValue("ANDROID")
    }
}

/**
 * Hardcoded defaults: the exact client parameters the app ships and has
 * been validated against. These are the last-resort tier — the values
 * every engine used before player configs existed — so "defaults" can
 * never be worse than the pre-0.3 behavior.
 */
object PlayerConfigDefaults {

    const val INNERTUBE_API_KEY = "AIzaSyDyT5W0Jh49F30Pqqtyfdf7pDLFKLJoAnw"

    private const val DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    /** ANDROID: the values SabrEngine was built and validated against. */
    val android = PlayerClientConfig(
        clientName = "ANDROID",
        clientVersion = "20.10.38",
        userAgent = "com.google.android.youtube/20.10.38 (Linux; U; Android 14) gzip",
        apiKey = INNERTUBE_API_KEY,
        extras = mapOf(
            "androidSdkVersion" to "30",
            "osName" to "Android",
            "osVersion" to "14",
            "hl" to "en",
            "gl" to "US",
        ),
    )

    /** WEB: the values PoTokenMinter's visitor_id flow was validated against. */
    val web = PlayerClientConfig(
        clientName = "WEB",
        clientVersion = "2.20261017",
        userAgent = DESKTOP_UA,
        apiKey = INNERTUBE_API_KEY,
    )

    /**
     * TVHTML5: InnerTube clientName "TVHTML5", version/UA taken from
     * yt-dlp's published client table (public constants, verified
     * 2026-10-18 against yt-dlp master `_base.py`).
     */
    val tvHtml5 = PlayerClientConfig(
        clientName = "TVHTML5",
        clientVersion = "7.20260707.07.00",
        userAgent = "Mozilla/5.0 (ChromiumStylePlatform) Cobalt/25.lts.30.1034943-gold " +
            "(unlike Gecko), Unknown_TV_Unknown_0/Unknown (Unknown, Unknown)",
        apiKey = INNERTUBE_API_KEY,
    )

    /** TV_SAMSUNG: the TVHTML5 variant the tv_samsung yt-dlp lane assumes. */
    val tvSamsung = PlayerClientConfig(
        clientName = "TVHTML5",
        clientVersion = "5.20260707",
        userAgent = "Mozilla/5.0 (SMART-TV; Linux; Tizen 2.4.0) AppleWebKit/538.1 " +
            "(KHTML, like Gecko) Version/2.4.0 TV Safari/538.1",
        apiKey = INNERTUBE_API_KEY,
        extras = mapOf(
            "deviceMake" to "Samsung",
            "deviceModel" to "UKS9800",
            "osName" to "Tizen",
            "osVersion" to "2.4.0",
        ),
    )

    /**
     * VISIONOS: InnerTube clientName "VISIONOS", version/UA from yt-dlp's
     * published client table. The visionos yt-dlp lane delegates version
     * management to yt-dlp (`player_client=visionos`); this entry exists so
     * a future native engine can read the same document.
     */
    val visionOs = PlayerClientConfig(
        clientName = "VISIONOS",
        clientVersion = "1.02",
        userAgent = "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) " +
            "AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Safari/605.1.15",
        apiKey = INNERTUBE_API_KEY,
        extras = mapOf(
            "deviceMake" to "Apple",
            "deviceModel" to "RealityDevice17,1",
            "osName" to "visionOS",
            "osVersion" to "26.5.23O471",
        ),
    )

    fun clients(): Map<String, PlayerClientConfig> = mapOf(
        "ANDROID" to android,
        "WEB" to web,
        "TVHTML5" to tvHtml5,
        "TV_SAMSUNG" to tvSamsung,
        "VISIONOS" to visionOs,
    )
}

/**
 * Loads [PlayerConfig] from the network, disk cache, or bundled asset.
 *
 * Remote source: `player_configs.json` published at [DEFAULT_REMOTE_URL]
 * (the user publishes it in the clipforge-config repo to push client
 * updates without an APK release). Until that file exists, every fetch
 * 404s and the loader silently falls back — remote updates are opt-in.
 *
 * Contract:
 * - [load] is the full pipeline: in-memory (fresh) → remote (when stale)
 *   → cached → bundled → defaults. Never throws.
 * - [get] is the cheap, network-free accessor for engines: in-memory →
 *   bundled → defaults. Use it inside hot paths (e.g. per-engine).
 * - Call [refreshIfStale] once on app start so the first download of the
 *   session already runs on fresh configs.
 */
object PlayerConfigProvider {

    private const val TAG = "PlayerConfig"
    private const val PREFS = "player_configs"
    private const val KEY_URL = "url"
    private const val KEY_FETCHED_AT = "fetched_at"
    private const val KEY_BODY = "body"
    private const val KEY_APP_VERSION = "app_version"
    private const val KEY_OVERRIDE_URL = "override_url"
    private const val CACHE_TTL_MS = 24L * 60 * 60 * 1000
    private const val ASSET_NAME = "player_configs.json"
    private const val SUPPORTED_SCHEMA_VERSION = 1

    private const val DEFAULT_REMOTE_URL =
        "https://raw.githubusercontent.com/Rustys90/clipforge-config/main/player_configs.json"

    @Volatile private var memory: PlayerConfig? = null
    @Volatile private var memoryFetchedAt: Long = 0L

    /** Full pipeline. Never throws. */
    suspend fun load(context: Context): PlayerConfig = withContext(Dispatchers.IO) {
        try {
            loadInternal(context)
        } catch (t: Throwable) {
            Log.w(TAG, "load failed unexpectedly; using hardcoded defaults", t)
            PlayerConfig()
        }
    }

    /**
     * Network-free accessor: in-memory snapshot → bundled asset →
     * hardcoded defaults. Never throws, never touches the network.
     */
    suspend fun get(context: Context): PlayerConfig = withContext(Dispatchers.IO) {
        try {
            memory ?: readBundled(context) ?: PlayerConfig()
        } catch (t: Throwable) {
            Log.w(TAG, "get failed; using hardcoded defaults", t)
            PlayerConfig()
        }
    }

    /** App-start warming: one [load] so the session starts on fresh config. */
    suspend fun refreshIfStale(context: Context): PlayerConfig = load(context)

    fun setOverrideUrl(context: Context, url: String?) {
        val clean = url?.trim().orEmpty()
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().apply {
            if (clean.isEmpty()) remove(KEY_OVERRIDE_URL) else putString(KEY_OVERRIDE_URL, clean)
        }.apply()
    }

    fun getOverrideUrl(context: Context): String? {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_OVERRIDE_URL, null)?.trim()?.ifEmpty { null }
    }

    private fun loadInternal(context: Context): PlayerConfig {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val bundled = readBundled(context)
        val appVersion = appVersionName(context)

        val mem = memory
        if (mem != null && System.currentTimeMillis() - memoryFetchedAt < CACHE_TTL_MS) {
            return mem
        }

        val override = getOverrideUrl(context)
        val effectiveUrl =
            if (override != null && override.startsWith("http")) override
            else DEFAULT_REMOTE_URL

        val cachedUrl = prefs.getString(KEY_URL, null)
        val cachedAt = prefs.getLong(KEY_FETCHED_AT, 0L)
        val cachedBody = prefs.getString(KEY_BODY, null)
        val cachedAppVersion = prefs.getString(KEY_APP_VERSION, null)
        // A cache written by a different app version is suspect (its
        // minAppVersion gate was evaluated against that version) — ignore it.
        val cacheMatches = cachedBody != null && cachedUrl == effectiveUrl &&
            (cachedAppVersion == null || cachedAppVersion == appVersion)
        val cacheFresh = cacheMatches &&
            System.currentTimeMillis() - cachedAt < CACHE_TTL_MS

        if (cacheFresh) {
            parse(cachedBody, appVersion)?.let {
                memory = it
                memoryFetchedAt = cachedAt
                return it
            }
            Log.w(TAG, "Cached config unparseable; refetching")
        }

        fetchBody(effectiveUrl)?.let { body ->
            parse(body, appVersion)?.let { parsed ->
                prefs.edit()
                    .putString(KEY_URL, effectiveUrl)
                    .putLong(KEY_FETCHED_AT, System.currentTimeMillis())
                    .putString(KEY_BODY, body)
                    .putString(KEY_APP_VERSION, appVersion)
                    .apply()
                memory = parsed
                memoryFetchedAt = System.currentTimeMillis()
                return parsed
            }
            Log.w(TAG, "Remote config fetched but unusable; keeping previous")
        }

        if (!cacheFresh && cacheMatches) {
            parse(cachedBody, appVersion)?.let {
                memory = it
                memoryFetchedAt = cachedAt
                return it
            }
        }
        val fallback = bundled ?: PlayerConfig()
        memory = fallback
        memoryFetchedAt = System.currentTimeMillis()
        return fallback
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

    private fun readBundled(context: Context): PlayerConfig? {
        return try {
            val body = context.assets.open(ASSET_NAME).use { stream ->
                stream.readBytes().toString(Charsets.UTF_8)
            }
            // The bundled asset ships with this APK, so its minAppVersion
            // always matches by construction — no version gate needed.
            parseUnversioned(body)
        } catch (e: IOException) {
            Log.w(TAG, "Bundled $ASSET_NAME missing: ${e.message}")
            null
        }
    }

    /**
     * Parses and version-gates a remote/cached document. Null when the
     * document is structurally invalid OR its [PlayerConfig.minAppVersion]
     * is newer than the running app (fail-closed: the app never runs a
     * config it is too old to understand).
     */
    private fun parse(body: String, appVersion: String?): PlayerConfig? {
        val parsed = parseUnversioned(body) ?: return null
        if (appVersion != null &&
            compareVersions(appVersion, parsed.minAppVersion) < 0
        ) {
            Log.w(
                TAG, "Remote config needs app >= ${parsed.minAppVersion} " +
                    "(running $appVersion); using bundled defaults"
            )
            return null
        }
        return parsed
    }

    /**
     * Defensive org.json parse. Unknown fields ignored; missing clients fall
     * back to the hardcoded defaults; "<redacted>" API keys are treated as
     * missing (the bundled asset redacts keys so the repo never leaks one).
     * Anything structurally wrong (bad schema version, no usable clients)
     * returns null and the caller keeps the previous config.
     */
    private fun parseUnversioned(body: String): PlayerConfig? {
        return try {
            val root = JSONObject(body)
            val schemaVersion = root.optInt("schemaVersion", 1)
            if (schemaVersion > SUPPORTED_SCHEMA_VERSION) {
                Log.w(TAG, "Unsupported schemaVersion=$schemaVersion; ignoring")
                return null
            }
            val minAppVersion = root.optString("minAppVersion", "1.0.0").trim()
                .ifEmpty { "1.0.0" }
            val clientsJson = root.optJSONObject("clients") ?: return null
            val defaults = PlayerConfigDefaults.clients()
            val clients = LinkedHashMap<String, PlayerClientConfig>()
            val keys = clientsJson.keys()
            while (keys.hasNext()) {
                val rawKey = keys.next()
                val key = rawKey.uppercase()
                val obj = clientsJson.optJSONObject(rawKey) ?: continue
                parseClient(key, obj, defaults[key])?.let { clients[key] = it }
            }
            if (clients.isEmpty()) {
                Log.w(TAG, "Config has no usable clients; ignoring")
                return null
            }
            PlayerConfig(
                schemaVersion = schemaVersion,
                minAppVersion = minAppVersion,
                clients = clients,
            )
        } catch (e: Exception) {
            Log.w(TAG, "Player config parse failed: ${e.message}")
            null
        }
    }

    private fun parseClient(
        key: String,
        obj: JSONObject,
        default: PlayerClientConfig?,
    ): PlayerClientConfig? {
        val fallback = default ?: return null
        val apiKey = obj.optString("apiKey", "").trim()
        return PlayerClientConfig(
            clientName = obj.optString("clientName", fallback.clientName)
                .trim().ifEmpty { fallback.clientName },
            clientVersion = obj.optString("clientVersion", fallback.clientVersion)
                .trim().ifEmpty { fallback.clientVersion },
            userAgent = obj.optString("userAgent", fallback.userAgent)
                .trim().ifEmpty { fallback.userAgent },
            apiKey = if (apiKey.isEmpty() || apiKey.equals("<redacted>", ignoreCase = true)) {
                fallback.apiKey
            } else {
                apiKey
            },
            extras = parseExtras(obj.optJSONObject("extras"), fallback.extras),
        )
    }

    private fun parseExtras(
        obj: JSONObject?,
        fallback: Map<String, String>,
    ): Map<String, String> {
        if (obj == null) return fallback
        val out = LinkedHashMap<String, String>(fallback)
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = obj.optString(k, null)?.trim()
            if (!v.isNullOrEmpty()) out[k] = v
        }
        return out
    }

    private fun appVersionName(context: Context): String? {
        return try {
            context.packageManager
                .getPackageInfo(context.packageName, 0)
                .versionName
        } catch (e: Exception) {
            Log.w(TAG, "Could not read app version: ${e.message}")
            null
        }
    }

    /**
     * Dotted version compare ("1.9.11" vs "1.10.0"). Non-numeric segments
     * compare as 0; missing segments are 0. Returns negative / 0 / positive.
     */
    internal fun compareVersions(a: String, b: String): Int {
        val pa = a.split('.')
        val pb = b.split('.')
        val n = maxOf(pa.size, pb.size)
        for (i in 0 until n) {
            val x = pa.getOrNull(i)?.toIntOrNull() ?: 0
            val y = pb.getOrNull(i)?.toIntOrNull() ?: 0
            if (x != y) return x.compareTo(y)
        }
        return 0
    }
}
