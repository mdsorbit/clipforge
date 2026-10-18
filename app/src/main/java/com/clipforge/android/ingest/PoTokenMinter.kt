package com.clipforge.android.ingest

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.util.Base64
import android.util.Log
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

private const val TAG = "PoTokenMinter"

/** Total budget for ensureReady, per spec. */
private const val INIT_TIMEOUT_MS = 60_000L

/** Budget for the hidden runner page to finish loading. */
private const val PAGE_LOAD_TIMEOUT_MS = 15_000L

/** Budget for the BotGuard VM snapshot (JS-side watchdog fires at 20s). */
private const val SNAPSHOT_TIMEOUT_MS = 30_000L

/** Budget for the minter-factory handshake after GenerateIT. */
private const val MINTER_READY_TIMEOUT_MS = 30_000L

/** Per-mint budget, per spec. */
private const val MINT_TIMEOUT_MS = 25_000L

private const val JS_BRIDGE_NAME = "ClipforgePoToken"
private const val PO_TOKEN_HTML_ASSET = "po_token.html"
private const val RUNNER_BASE_URL = "https://www.youtube.com"

/** Used when GenerateIT omits ttlSecs, per spec. */
private const val FALLBACK_TTL_SECS = 43_200L

/** Safety margin subtracted from the integrity-token TTL. */
private const val TTL_SAFETY_MARGIN_SECS = 600L

/** Floor so a short server TTL never yields an instantly-dead minter. */
private const val MIN_TTL_SECS = 60L

private fun visitorIdBody(webClientVersion: String): String =
    """{"context":{"client":{"clientName":"WEB","clientVersion":"$webClientVersion"}}}"""

/**
 * On-device YouTube PO-token minter (download-chain engine #9, the hedge).
 *
 * Clean-room implementation of the protocol validated live against
 * youtube.com: Create challenge → Kotlin descramble → hidden-WebView
 * BotGuard snapshot → GenerateIT integrity token → JS minter factory →
 * per-identifier minting.
 *
 * Token *values* are never logged anywhere in this file — only kinds and
 * lengths. All state is in-memory; nothing is persisted to disk.
 *
 * Threading contract:
 * - ALL WebView work (construct, settings, interface, load, evaluate,
 *   destroy) runs on Dispatchers.Main.
 * - All HTTP runs on Dispatchers.IO via [sharedHttpClient].
 * - @JavascriptInterface callbacks arrive on a WebView binder thread and only
 *   complete thread-safe [CompletableDeferred]s.
 */
object PoTokenMinter {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Serializes full (re-)initializations. */
    private val initMutex = Mutex()

    /** Guards the in-memory token caches. */
    private val stateMutex = Mutex()

    @Volatile private var webViewRef: WebView? = null
    @Volatile private var webViewAlive: Boolean = false
    @Volatile private var minterReady: Boolean = false
    @Volatile private var fallbackToken: String? = null
    @Volatile private var expiryMs: Long = 0L
    @Volatile private var appContextRef: Context? = null
    @Volatile private var constantsRef: PoTokenConstants = PoTokenConstants()

    @Volatile private var pageDeferred: CompletableDeferred<Unit>? = null
    @Volatile private var snapshotDeferred: CompletableDeferred<Pair<String, String>>? = null
    @Volatile private var minterDeferred: CompletableDeferred<String>? = null
    private val pendingMints =
        ConcurrentHashMap<String, CompletableDeferred<Pair<String, String>>>()

    private data class TokenEntry(val token: String, val kind: String)

    // Live-minted caches, tied to the current integrity generation.
    // Guarded by stateMutex.
    private var streamingEntry: TokenEntry? = null
    private var streamingIdentifier: String? = null
    private val playerEntries = mutableMapOf<String, TokenEntry>()

    // ------------------------------------------------------------------
    // Public API
    // ------------------------------------------------------------------

    /**
     * Runs the full init flow (≤60s total): capability gate → hidden WebView →
     * runner page → Create → descramble → BotGuard snapshot → GenerateIT →
     * minter factory. Ready means the integrity token has not expired AND
     * (the JS minter is live OR a websafe fallback token is present).
     */
    suspend fun ensureReady(
        context: Context,
        constants: PoTokenConstants = PoTokenConstants(),
    ): Boolean {
        return try {
            withTimeout(INIT_TIMEOUT_MS) {
                initMutex.withLock { doEnsureReady(context, constants) }
            }
        } catch (e: TimeoutCancellationException) {
            Log.w(TAG, "ensureReady timed out after ${INIT_TIMEOUT_MS}ms")
            false
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "ensureReady failed: ${e.message}")
            false
        }
    }

    /** True when a mint can be served right now without re-initializing. */
    fun isReady(): Boolean {
        return webViewAlive &&
            expiryMs > System.currentTimeMillis() &&
            (minterReady || fallbackToken != null)
    }

    /**
     * Fetches the visitorData string for the WEB client. Null on any failure.
     *
     * [webClientVersion] is the self-healing player config's WEB client
     * version (Tier 0.3); null keeps the compiled-in default. YouTube
     * rotates these versions, so a stale one can start 403ing the
     * visitor_id call.
     */
    suspend fun fetchVisitorData(
        constants: PoTokenConstants = PoTokenConstants(),
        webClientVersion: String? = null,
    ): String? = withContext(Dispatchers.IO) {
        try {
            val body = visitorIdBody(
                webClientVersion?.trim()?.ifEmpty { null }
                    ?: PlayerConfigDefaults.web.clientVersion,
            ).toRequestBody("application/json".toMediaType())
            val request = Request.Builder()
                .url(constants.visitorIdUrl)
                .post(body)
                .header("Content-Type", "application/json")
                .build()
            sharedHttpClient.newCall(request).execute().use { resp ->
                if (resp.code != 200) {
                    Log.w(TAG, "visitor_id HTTP ${resp.code}")
                    return@withContext null
                }
                val text = resp.body?.string().orEmpty()
                if (text.isEmpty()) return@withContext null
                val visitorData = JSONObject(text)
                    .optJSONObject("responseContext")
                    ?.optString("visitorData", "")
                    .orEmpty()
                if (visitorData.isEmpty()) {
                    Log.w(TAG, "visitor_id response missing visitorData")
                    null
                } else {
                    Log.i(TAG, "visitorData fetched, len=${visitorData.length}")
                    visitorData
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "fetchVisitorData failed: ${e.message}")
            null
        }
    }

    /** Mints a streaming (gvs) token bound to [visitorData]. */
    suspend fun mintStreamingToken(visitorData: String): String? =
        mintTokenFor(videoId = null, identifier = visitorData, kind = "gvs")

    /** Mints a player token bound to [videoId]. */
    suspend fun mintPlayerToken(videoId: String): String? =
        mintTokenFor(videoId = videoId, identifier = videoId, kind = "player")

    /**
     * Mints a PO token for [identifier] ([kind] is "gvs" or "player").
     *
     * Resolution order: live-minted cache → live WebView mint (with one
     * guarded full re-init on failure) → GenerateIT websafe fallback →
     * locally built cold-start token. Never returns a token *value* in logs.
     */
    suspend fun mintTokenFor(videoId: String?, identifier: String, kind: String): String? {
        require(kind == "gvs" || kind == "player") { "kind must be gvs|player" }

        // 1. Live-minted cache (tied to the current integrity generation).
        stateMutex.withLock { cachedLiveToken(kind, videoId, identifier) }?.let { return it }

        // 2. Live mint via the hidden-WebView minter.
        val live = tryMintLive(identifier)
        if (live != null) {
            stateMutex.withLock { cacheLiveToken(kind, videoId, identifier, live) }
            Log.i(TAG, "minted $kind token, len=${live.length}, kind=integrity")
            return live
        }

        // 3. Websafe fallback from GenerateIT (needs no WebView).
        stateMutex.withLock { fallbackToken }?.let { fb ->
            Log.i(TAG, "minted $kind token, len=${fb.length}, kind=websafe-fallback")
            return fb
        }

        // 4. Cold-start: locally constructed token, no server round-trip.
        val cold = buildColdStartToken(identifier)
        Log.i(TAG, "minted $kind token, len=${cold.length}, kind=cold-start")
        return cold
    }

    /**
     * Builds the yt-dlp `--extractor-args` fragment:
     * `po_token=<client>.gvs+<streaming>,<client>.player+<player>,…`.
     *
     * NOTE: the client/token separator is `+` — yt-dlp silently ignores `=`
     * there, so `=` must never be used. Null when either token is missing.
     */
    suspend fun buildPoTokenArg(
        clientNames: List<String>,
        videoId: String,
        visitorData: String?,
    ): String? {
        if (visitorData.isNullOrEmpty()) {
            Log.w(TAG, "buildPoTokenArg: no visitorData")
            return null
        }
        val streaming = mintStreamingToken(visitorData) ?: run {
            Log.w(TAG, "buildPoTokenArg: streaming token unavailable")
            return null
        }
        val player = mintPlayerToken(videoId) ?: run {
            Log.w(TAG, "buildPoTokenArg: player token unavailable")
            return null
        }
        val parts = clientNames.flatMap { name ->
            val lc = name.lowercase()
            listOf("$lc.gvs+$streaming", "$lc.player+$player")
        }
        return "po_token=" + parts.joinToString(",")
    }

    /** Tears down the WebView, fails pending callbacks, and clears all state. */
    fun shutdown() {
        scope.launch {
            withContext(Dispatchers.Main) { destroyWebViewLocked() }
            failAllPending(CancellationException("shutdown"))
            stateMutex.withLock {
                minterReady = false
                fallbackToken = null
                expiryMs = 0L
                clearTokenCachesLocked()
                appContextRef = null
            }
            scope.cancel()
            Log.i(TAG, "shutdown complete")
        }
    }

    // ------------------------------------------------------------------
    // Init flow
    // ------------------------------------------------------------------

    private suspend fun doEnsureReady(context: Context, constants: PoTokenConstants): Boolean {
        // 0. Capability gate: no WebView → minter disabled.
        if (runCatching { CookieManager.getInstance() }.isFailure) {
            Log.w(TAG, "WebView unavailable (CookieManager init failed); minter disabled")
            return false
        }
        if (isReady()) {
            Log.i(TAG, "minter already ready")
            return true
        }

        val appCtx = context.applicationContext
        appContextRef = appCtx
        constantsRef = constants

        // Drop any stale generation before rebuilding.
        withContext(Dispatchers.Main) { destroyWebViewLocked() }
        stateMutex.withLock { clearTokenCachesLocked() }

        val webView = createWebView(appCtx, constants.desktopUa)
        webViewRef = webView
        webViewAlive = true

        // Load the local BotGuard runner page (no network: blockNetworkLoads).
        val pageLoaded = CompletableDeferred<Unit>()
        pageDeferred = pageLoaded
        val html = withContext(Dispatchers.IO) {
            appCtx.assets.open(PO_TOKEN_HTML_ASSET).readBytes().toString(Charsets.UTF_8)
        }
        withContext(Dispatchers.Main) {
            webView.loadDataWithBaseURL(RUNNER_BASE_URL, html, "text/html", "utf-8", null)
        }
        if (withTimeoutOrNull(PAGE_LOAD_TIMEOUT_MS) { pageLoaded.await() } == null) {
            Log.w(TAG, "runner page load timed out")
            withContext(Dispatchers.Main) { destroyWebViewLocked() }
            return false
        }

        // Step 1: Create challenge.
        val challenge = createChallenge(constants) ?: run {
            Log.w(TAG, "Create challenge failed")
            withContext(Dispatchers.Main) { destroyWebViewLocked() }
            return false
        }

        // Step 2: Descramble (pure Kotlin).
        val (interpreterJs, program, globalName) = descrambleChallenge(challenge) ?: run {
            Log.e(TAG, "challenge descramble failed")
            withContext(Dispatchers.Main) { destroyWebViewLocked() }
            return false
        }
        Log.i(
            TAG,
            "challenge descrambled: interpreterLen=${interpreterJs.length}, " +
                "programLen=${program.length}, globalNameLen=${globalName.length}",
        )

        // Step 3: Run the BotGuard VM snapshot in the hidden WebView.
        val botguardResponse = runBotGuardSnapshot(webView, interpreterJs, program, globalName) ?: run {
            Log.w(TAG, "BotGuard snapshot failed")
            withContext(Dispatchers.Main) { destroyWebViewLocked() }
            return false
        }
        Log.i(TAG, "snapshot ok: responseLen=${botguardResponse.length}")

        // Step 4: GenerateIT → integrity token (+ optional websafe fallback).
        val gen = generateIntegrityToken(constants, botguardResponse) ?: run {
            Log.w(TAG, "GenerateIT failed")
            withContext(Dispatchers.Main) { destroyWebViewLocked() }
            return false
        }
        stateMutex.withLock {
            fallbackToken = gen.fallbackToken
            expiryMs = gen.expiryMs
        }
        Log.i(
            TAG,
            "GenerateIT ok: hasIntegrity=${gen.integrityToken != null}, " +
                "hasFallback=${gen.fallbackToken != null}, ttlSecs=${gen.ttlSecs}",
        )

        // Step 5: Build the JS minter from the integrity token (when present).
        var minterOk = false
        if (gen.integrityToken != null) {
            minterOk = makeIntegrityMinter(webView, gen.integrityToken)
            Log.i(TAG, "integrity minter factory: ok=$minterOk")
        }
        minterReady = minterOk

        val ready = gen.expiryMs > System.currentTimeMillis() &&
            (minterOk || gen.fallbackToken != null)
        if (!ready) {
            Log.w(TAG, "init finished but unusable (no minter and no fallback)")
            withContext(Dispatchers.Main) { destroyWebViewLocked() }
            return false
        }
        Log.i(TAG, "ensureReady: ready (kind=${if (minterOk) "integrity" else "websafe-fallback"})")
        return true
    }

    // ------------------------------------------------------------------
    // WebView plumbing (all construction/settings/load/evaluate/destroy on Main)
    // ------------------------------------------------------------------

    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    private suspend fun createWebView(appCtx: Context, desktopUa: String): WebView =
        withContext(Dispatchers.Main) {
            val webView = WebView(appCtx)
            webView.settings.javaScriptEnabled = true
            webView.settings.blockNetworkLoads = true
            webView.settings.userAgentString = desktopUa
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                webView.settings.safeBrowsingEnabled = false
            }
            webView.addJavascriptInterface(bridge, JS_BRIDGE_NAME)
            webView.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String) {
                    pageDeferred?.complete(Unit)
                }

                override fun onRenderProcessGone(
                    view: WebView,
                    detail: RenderProcessGoneDetail,
                ): Boolean {
                    Log.e(TAG, "renderer process gone (crashed=${detail.didCrash()})")
                    onRendererGone()
                    return true
                }
            }
            webView.webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                    // Console text only — token values never reach the console.
                    Log.d(TAG, "js [${message.messageLevel()}]: ${message.message()?.take(240)}")
                    return true
                }
            }
            webView
        }

    /** Must run on Dispatchers.Main. */
    private fun destroyWebViewLocked() {
        webViewRef?.let { wv ->
            runCatching { wv.removeJavascriptInterface(JS_BRIDGE_NAME) }
            runCatching { wv.stopLoading() }
            runCatching { wv.loadUrl("about:blank") }
            runCatching { wv.destroy() }
        }
        webViewRef = null
        webViewAlive = false
    }

    /** Renderer died: mark dead, fail everything pending, destroy the view. */
    private fun onRendererGone() {
        webViewAlive = false
        minterReady = false
        failAllPending(CancellationException("renderer-gone"))
        scope.launch(Dispatchers.Main) { destroyWebViewLocked() }
    }

    private fun failAllPending(cause: Throwable) {
        pageDeferred?.completeExceptionally(cause)
        pageDeferred = null
        snapshotDeferred?.completeExceptionally(cause)
        snapshotDeferred = null
        minterDeferred?.completeExceptionally(cause)
        minterDeferred = null
        val it = pendingMints.entries.iterator()
        while (it.hasNext()) {
            it.next().value.completeExceptionally(cause)
            it.remove()
        }
    }

    // ------------------------------------------------------------------
    // JS bridge (binder thread: only completes thread-safe deferreds)
    // ------------------------------------------------------------------

    @Suppress("unused")
    private class PoBridge {
        @JavascriptInterface
        fun __mcOnSnapshotResult(response: String, status: String) {
            // Length only — the response value is never logged.
            Log.i(TAG, "snapshot callback: status=$status, responseLen=${response.length}")
            snapshotDeferred?.complete(response to status)
        }

        @JavascriptInterface
        fun __mcOnMinterReady(status: String) {
            Log.i(TAG, "minter callback: status=$status")
            minterDeferred?.complete(status)
        }

        @JavascriptInterface
        fun __mcOnMintResult(reqId: String, token: String, error: String) {
            if (error.isNotEmpty()) {
                Log.w(TAG, "mint callback error: $error")
            } else {
                Log.i(TAG, "mint callback ok: tokenLen=${token.length}")
            }
            pendingMints.remove(reqId)?.complete(token to error)
        }
    }

    private val bridge = PoBridge()

    // ------------------------------------------------------------------
    // Protocol steps
    // ------------------------------------------------------------------

    private fun botguardHeaders(constants: PoTokenConstants): Request.Builder =
        Request.Builder()
            .header("User-Agent", constants.desktopUa)
            .header("Accept", "application/json")
            .header("Content-Type", "application/json+protobuf")
            .header("x-goog-api-key", constants.apiKey)
            .header("x-user-agent", "grpc-web-javascript/0.1")

    /** Step 1: Create → challenge string (element [1] of the JSON array). */
    private suspend fun createChallenge(constants: PoTokenConstants): String? =
        withContext(Dispatchers.IO) {
            try {
                val body = JSONArray().put(constants.requestKey).toString()
                    .toRequestBody("application/json+protobuf".toMediaType())
                val request = botguardHeaders(constants)
                    .url(constants.createUrl)
                    .post(body)
                    .build()
                sharedHttpClient.newCall(request).execute().use { resp ->
                    if (resp.code != 200) {
                        Log.w(TAG, "Create HTTP ${resp.code}")
                        return@withContext null
                    }
                    val text = resp.body?.string().orEmpty()
                    if (text.isEmpty()) return@withContext null
                    JSONArray(text).getString(1)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Create failed: ${e.message}")
                null
            }
        }

    private val sourceMapLine = Regex("^//# sourceMappingURL=[^\\n]*\\n")

    /**
     * Step 2: Descramble the Create challenge (pure Kotlin).
     * base64url-decode → bytewise (b + 97) % 256 → JSON array of 8 →
     * (interpreterJs, program, globalName).
     */
    private fun descrambleChallenge(challenge: String): Triple<String, String, String>? {
        return try {
            var s = challenge.replace('-', '+').replace('_', '/').replace('.', '=')
            val pad = (4 - s.length % 4) % 4
            if (pad > 0) s += "=".repeat(pad)
            val raw = Base64.decode(s, Base64.DEFAULT)
            val shifted = ByteArray(raw.size) { i ->
                (((raw[i].toInt() and 0xFF) + 97) % 256).toByte()
            }
            val arr = JSONArray(String(shifted, Charsets.UTF_8))
            val wrappedScript = arr.getJSONArray(1)
            val interpreterJs =
                sourceMapLine.replaceFirst(wrappedScript.getString(0), "")
            val program = arr.getString(4)
            val globalName = arr.getString(5)
            Triple(interpreterJs, program, globalName)
        } catch (e: Exception) {
            Log.e(TAG, "descramble failed: ${e.message}")
            null
        }
    }

    /**
     * Step 3: Run the BotGuard VM snapshot in the hidden WebView.
     * Returns the botguardResponse string, or null on any failure/timeout.
     */
    private suspend fun runBotGuardSnapshot(
        webView: WebView,
        interpreterJs: String,
        program: String,
        globalName: String,
    ): String? {
        val deferred = CompletableDeferred<Pair<String, String>>()
        snapshotDeferred = deferred
        try {
            val iB64 = Base64.encodeToString(
                interpreterJs.toByteArray(Charsets.UTF_8), Base64.NO_WRAP
            )
            val pB64 = Base64.encodeToString(
                program.toByteArray(Charsets.UTF_8), Base64.NO_WRAP
            )
            val gEsc = globalName.replace("\\", "\\\\").replace("'", "\\'")
            withContext(Dispatchers.Main) {
                webView.evaluateJavascript("__mcRunBotGuard('$iB64','$pB64','$gEsc')", null)
            }
            val (response, status) = withTimeoutOrNull(SNAPSHOT_TIMEOUT_MS) {
                deferred.await()
            } ?: run {
                Log.w(TAG, "snapshot timed out after ${SNAPSHOT_TIMEOUT_MS}ms")
                return null
            }
            if (status != "ok" || response.isEmpty()) {
                Log.w(TAG, "snapshot failed: status=$status")
                return null
            }
            return response
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "snapshot error: ${e.message}")
            return null
        } finally {
            if (snapshotDeferred === deferred) snapshotDeferred = null
        }
    }

    private data class GenResult(
        val integrityToken: String?,
        val ttlSecs: Long,
        val fallbackToken: String?,
        val expiryMs: Long,
    )

    /**
     * Step 4: GenerateIT → [integrityToken, ttlSecs, _, websafeFallbackToken].
     * expiryMs = now + max(ttlSecs - 600, 60) * 1000 (600s safety margin, 60s
     * floor so a short server TTL never yields an instantly-dead minter).
     */
    private suspend fun generateIntegrityToken(
        constants: PoTokenConstants,
        botguardResponse: String,
    ): GenResult? = withContext(Dispatchers.IO) {
        try {
            val body = JSONArray().put(constants.requestKey).put(botguardResponse).toString()
                .toRequestBody("application/json+protobuf".toMediaType())
            val request = botguardHeaders(constants)
                .url(constants.generateItUrl)
                .post(body)
                .build()
            sharedHttpClient.newCall(request).execute().use { resp ->
                if (resp.code != 200) {
                    Log.w(TAG, "GenerateIT HTTP ${resp.code}")
                    return@withContext null
                }
                val text = resp.body?.string().orEmpty()
                if (text.isEmpty()) return@withContext null
                val arr = JSONArray(text)
                val integrity = arr.optString(0, "").ifEmpty { null }
                val ttlSecs = arr.optLong(1, FALLBACK_TTL_SECS)
                val fallback = arr.optString(3, "").ifEmpty { null }
                val effectiveTtl = maxOf(ttlSecs - TTL_SAFETY_MARGIN_SECS, MIN_TTL_SECS)
                GenResult(
                    integrityToken = integrity,
                    ttlSecs = ttlSecs,
                    fallbackToken = fallback,
                    expiryMs = System.currentTimeMillis() + effectiveTtl * 1000,
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "GenerateIT failed: ${e.message}")
            null
        }
    }

    /**
     * Step 5: hand the integrity token to the snapshot's minter factory.
     * The token is normalized from base64url to standard base64 first, since
     * the page's atob() does not accept the URL-safe alphabet.
     */
    private suspend fun makeIntegrityMinter(webView: WebView, integrityToken: String): Boolean {
        val deferred = CompletableDeferred<String>()
        minterDeferred = deferred
        try {
            var s = integrityToken.replace('-', '+').replace('_', '/')
            val pad = (4 - s.length % 4) % 4
            if (pad > 0) s += "=".repeat(pad)
            withContext(Dispatchers.Main) {
                webView.evaluateJavascript("__mcMakeMinter('$s')", null)
            }
            val status = withTimeoutOrNull(MINTER_READY_TIMEOUT_MS) { deferred.await() }
            if (status != "ok") {
                Log.w(TAG, "minter factory not ready: status=$status")
                return false
            }
            return true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "makeMinter error: ${e.message}")
            return false
        } finally {
            if (minterDeferred === deferred) minterDeferred = null
        }
    }

    // ------------------------------------------------------------------
    // Minting
    // ------------------------------------------------------------------

    /**
     * Step 6: live mint via the WebView minter, with one guarded full re-init
     * retry on failure (the [retried] flag prevents unbounded recursion).
     * Null when no live mint is possible (caller falls back further).
     */
    private suspend fun tryMintLive(identifier: String): String? {
        var retried = false
        while (true) {
            if (!isReady()) {
                val ctx = appContextRef
                if (ctx == null) {
                    Log.w(TAG, "minter never initialized; skipping live mint")
                    return null
                }
                if (!ensureReady(ctx, constantsRef)) return null
            }
            val token = mintViaWebView(identifier)
            if (token != null) return token
            if (retried) {
                Log.w(TAG, "live mint failed after re-init; giving up")
                return null
            }
            retried = true
            Log.i(TAG, "live mint failed; re-initializing once")
            stateMutex.withLock {
                minterReady = false
                clearTokenCachesLocked()
            }
        }
    }

    /** Step 6 (single attempt): __mcMint in the hidden WebView, ≤25s. */
    private suspend fun mintViaWebView(identifier: String): String? {
        val webView = webViewRef
        if (webView == null || !webViewAlive) {
            Log.w(TAG, "mint: no live WebView")
            return null
        }
        val reqId = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<Pair<String, String>>()
        pendingMints[reqId] = deferred
        try {
            val idB64 = Base64.encodeToString(
                identifier.toByteArray(Charsets.UTF_8), Base64.NO_WRAP
            )
            withContext(Dispatchers.Main) {
                webViewRef?.evaluateJavascript("__mcMint('$reqId','$idB64')", null)
            }
            val (token, error) = withTimeoutOrNull(MINT_TIMEOUT_MS) {
                deferred.await()
            } ?: run {
                Log.w(TAG, "mint timed out after ${MINT_TIMEOUT_MS}ms")
                return null
            }
            if (error.isNotEmpty() || token.isEmpty()) {
                Log.w(TAG, "mint failed: ${error.ifEmpty { "empty-token" }}")
                return null
            }
            return token
        } finally {
            pendingMints.remove(reqId)
        }
    }

    /**
     * Cold-start token (pure Kotlin, no server round-trip): last resort when
     * there is no integrity minter and no websafe fallback.
     *
     * packet = [34, header.size + id.size] + header + id, with
     * header = [r1, r2, 0, 1, ts>>24, ts>>16, ts>>8, ts&0xFF];
     * then packet[i] ^= packet[i % 2] for i ≥ 2; base64url, no padding.
     */
    private fun buildColdStartToken(identifier: String): String {
        val idBytes = identifier.toByteArray(Charsets.UTF_8)
        val ts = (System.currentTimeMillis() / 1000).toInt()
        val rand = ByteArray(2)
        SecureRandom().nextBytes(rand)
        val headerSize = 8
        val packet = ByteArray(2 + headerSize + idBytes.size)
        packet[0] = 34
        packet[1] = (headerSize + idBytes.size).toByte()
        packet[2] = rand[0]
        packet[3] = rand[1]
        packet[4] = 0
        packet[5] = 1
        packet[6] = (ts ushr 24).toByte()
        packet[7] = (ts ushr 16).toByte()
        packet[8] = (ts ushr 8).toByte()
        packet[9] = (ts and 0xFF).toByte()
        idBytes.copyInto(packet, 2 + headerSize)
        for (i in 2 until packet.size) {
            packet[i] = (packet[i].toInt() xor packet[i % 2].toInt()).toByte()
        }
        return Base64.encodeToString(packet, Base64.URL_SAFE or Base64.NO_WRAP)
    }

    // ------------------------------------------------------------------
    // In-memory caches (callers must hold stateMutex)
    // ------------------------------------------------------------------

    private fun cacheValidLocked(): Boolean =
        webViewAlive && minterReady && expiryMs > System.currentTimeMillis()

    private fun cachedLiveToken(kind: String, videoId: String?, identifier: String): String? {
        if (!cacheValidLocked()) return null
        return when (kind) {
            "gvs" -> if (streamingIdentifier == identifier) streamingEntry?.token else null
            else -> playerEntries[videoId ?: identifier]?.token
        }
    }

    private fun cacheLiveToken(
        kind: String,
        videoId: String?,
        identifier: String,
        token: String,
    ) {
        if (!cacheValidLocked()) return
        val entry = TokenEntry(token, "integrity")
        if (kind == "gvs") {
            streamingEntry = entry
            streamingIdentifier = identifier
        } else {
            playerEntries[videoId ?: identifier] = entry
        }
    }

    private fun clearTokenCachesLocked() {
        streamingEntry = null
        streamingIdentifier = null
        playerEntries.clear()
    }
}
