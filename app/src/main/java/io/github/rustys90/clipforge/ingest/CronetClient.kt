package io.github.rustys90.clipforge.ingest

import android.content.Context
import android.util.Log
import com.google.android.gms.net.CronetProviderInstaller
import com.google.android.gms.tasks.Tasks
import kotlinx.coroutines.suspendCancellableCoroutine
import org.chromium.net.CronetEngine
import org.chromium.net.CronetException
import org.chromium.net.UploadDataProviders
import org.chromium.net.UrlRequest
import org.chromium.net.UrlResponseInfo
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Opt-in QUIC/HTTP-2 media transport via the Play Services Cronet provider.
 *
 * Hypothesis (field research): Cronet buys reliability on lossy mobile
 * networks (connection migration across Wi-Fi→cellular), NOT speed — YouTube
 * throttling is per-URL, QUIC doesn't bypass it. So Cronet is wired ONLY as
 * a first-attempt transport on the direct media-fetch path, with automatic
 * fallback to the existing OkHttp stack on ANY failure.
 *
 * Graceful-null contract: [engine] returns null when Play Services is absent
 * (de-Googled devices, no GMS Core) or the provider fails to install. Callers
 * MUST treat null as "use OkHttp" — the app works fully without Cronet.
 *
 * Deliberately NOT used for: the InnerTube API / extraction path
 * ([NewPipeDownloader] stays on OkHttp — API traffic is small, reliable, and
 * doesn't benefit), yt-dlp lanes, or the PO-token minter.
 */
object CronetClient {

    private const val TAG = "CronetClient"

    /** One shared engine; null is never cached as "engine", only as "unavailable". */
    @Volatile private var cachedEngine: CronetEngine? = null

    /** Once true, the provider is known-dead on this device — don't retry installs. */
    @Volatile private var providerUnavailable = false

    /** Executor for Cronet callbacks; kept off the IO pool to avoid starvation. */
    private val callbackExecutor: Executor by lazy {
        Executors.newCachedThreadPool { r -> Thread(r, "cronet-cb") }
    }

    /**
     * Returns a ready [CronetEngine], or null when Play Services Cronet is
     * unavailable on this device. The provider install is awaited
     * synchronously (bounded); call from a background thread.
     */
    @Synchronized
    fun engine(context: Context): CronetEngine? {
        cachedEngine?.let { return it }
        if (providerUnavailable) return null
        return try {
            // Loads the Cronet dynamite module from Play Services. Throws
            // (ApiException SERVICE_MISSING etc.) when GMS is absent — that's
            // the de-Googled / no-Play-Services path, not a bug.
            Tasks.await(
                CronetProviderInstaller.installProvider(context.applicationContext),
                15, TimeUnit.SECONDS,
            )
            val eng = CronetEngine.Builder(context.applicationContext)
                .enableQuic(true)
                .enableHttp2(true)
                .enableBrotli(true)
                .build()
            Log.i(TAG, "Cronet engine ready (QUIC enabled)")
            cachedEngine = eng
            eng
        } catch (e: Exception) {
            Log.w(TAG, "Cronet unavailable — media stays on OkHttp: ${e.message}")
            providerUnavailable = true
            null
        }
    }

    /** Result of a HEAD request. */
    data class HeadResult(
        val statusCode: Int,
        val headers: Map<String, List<String>>,
    )

    /**
     * HEAD request through [engine]'s Cronet; null [engine] → null (caller falls back).
     */
    suspend fun head(engine: CronetEngine?, url: String, headers: Map<String, String>): HeadResult? {
        if (engine == null) return null
        return suspendCancellableCoroutine { cont ->
            val req = engine.newUrlRequestBuilder(url,
                object : UrlRequest.Callback() {
                    override fun onRedirectReceived(
                        request: UrlRequest, info: UrlResponseInfo, newLocationUrl: String,
                    ) { request.followRedirect() }
                    override fun onResponseStarted(request: UrlRequest, info: UrlResponseInfo) {
                        cont.resume(HeadResult(info.httpStatusCode, info.allHeaders))
                        request.cancel()
                    }
                    override fun onReadCompleted(
                        request: UrlRequest, info: UrlResponseInfo, byteBuffer: ByteBuffer,
                    ) { /* HEAD: no body */ }
                    override fun onSucceeded(request: UrlRequest, info: UrlResponseInfo) {}
                    override fun onFailed(
                        request: UrlRequest, info: UrlResponseInfo?, error: CronetException,
                    ) { if (!cont.isCompleted) cont.resumeWithException(error) }
                    override fun onCanceled(request: UrlRequest, info: UrlResponseInfo?) {}
                }, callbackExecutor)
                .setHttpMethod("HEAD")
                .apply { headers.forEach { (k, v) -> addHeader(k, v) } }
                .build()
            cont.invokeOnCancellation { req.cancel() }
            req.start()
        }
    }

    /**
     * Streaming GET to [dest] with optional Range resume. Returns the HTTP
     * status of the final response (200 / 206 / 416…). Throws on transport
     * failure. [onProgress] receives 0f..1f (or -1f when total is unknown).
     *
     * Null [engine] → throws [CronetUnavailableException] immediately so the
     * caller falls back to OkHttp without special-casing.
     */
    suspend fun downloadToFile(
        engine: CronetEngine?,
        url: String,
        dest: File,
        startAt: Long,
        headers: Map<String, String>,
        onProgress: (Float) -> Unit,
    ): Int {
        val eng = engine ?: throw CronetUnavailableException()
        return suspendCancellableCoroutine { cont ->
            dest.parentFile?.mkdirs()
            val out = try {
                FileOutputStream(dest, startAt > 0)
            } catch (e: Exception) {
                cont.resumeWithException(e); return@suspendCancellableCoroutine
            }
            val req = eng.newUrlRequestBuilder(url,
                object : UrlRequest.Callback() {
                    val buf: ByteBuffer = ByteBuffer.allocateDirect(64 * 1024)
                    var received = 0L
                    var total = -1L
                    var status = -1

                    fun fraction(): Float =
                        if (total > 0) ((startAt + received).toFloat() / total).coerceIn(0f, 1f)
                        else -1f

                    override fun onRedirectReceived(
                        request: UrlRequest, info: UrlResponseInfo, newLocationUrl: String,
                    ) { request.followRedirect() }

                    override fun onResponseStarted(request: UrlRequest, info: UrlResponseInfo) {
                        status = info.httpStatusCode
                        total = info.allHeaders["content-length"]?.firstOrNull()
                            ?.toLongOrNull()?.let { if (it > 0) startAt + it else -1L } ?: -1L
                        onProgress(fraction())
                        request.read(buf)
                    }

                    override fun onReadCompleted(
                        request: UrlRequest, info: UrlResponseInfo, byteBuffer: ByteBuffer,
                    ) {
                        try {
                            byteBuffer.flip()
                            val chunk = ByteArray(byteBuffer.remaining())
                            byteBuffer.get(chunk)
                            out.write(chunk)
                            byteBuffer.clear()
                            received += chunk.size
                            onProgress(fraction())
                            request.read(byteBuffer)
                        } catch (e: Exception) {
                            request.cancel()
                            if (!cont.isCompleted) cont.resumeWithException(e)
                        }
                    }

                    override fun onSucceeded(request: UrlRequest, info: UrlResponseInfo) {
                        try { out.fd.sync(); out.close() } catch (_: Exception) {}
                        // Reject truncated downloads: if server advertised a total
                        // and we received fewer bytes, treat as failure for retry.
                        if (total > 0 && startAt + received < total) {
                            if (!cont.isCompleted) cont.resumeWithException(
                                java.io.IOException("truncated: ${startAt + received}/$total bytes")
                            )
                            return
                        }
                        onProgress(1f)
                        cont.resume(status)
                    }

                    override fun onFailed(
                        request: UrlRequest, info: UrlResponseInfo?, error: CronetException,
                    ) {
                        try { out.close() } catch (_: Exception) {}
                        if (!cont.isCompleted) cont.resumeWithException(error)
                    }

                    override fun onCanceled(request: UrlRequest, info: UrlResponseInfo?) {
                        try { out.close() } catch (_: Exception) {}
                        if (!cont.isCompleted) cont.resumeWithException(CronetUnavailableException())
                    }
                }, callbackExecutor)
                .apply {
                    if (startAt > 0) addHeader("Range", "bytes=$startAt-")
                    headers.forEach { (k, v) -> addHeader(k, v) }
                }
                .build()
            cont.invokeOnCancellation { req.cancel() }
            req.start()
        }
    }

    /** POST with a byte body; returns (status, body bytes). Null engine → null (fall back). */
    suspend fun post(
        engine: CronetEngine?,
        url: String,
        body: ByteArray,
        headers: Map<String, String>,
    ): Pair<Int, ByteArray>? {
        if (engine == null) return null
        return suspendCancellableCoroutine { cont ->
            val chunks = mutableListOf<ByteArray>()
            val req = engine.newUrlRequestBuilder(url,
                object : UrlRequest.Callback() {
                    val buf: ByteBuffer = ByteBuffer.allocateDirect(64 * 1024)
                    var status = -1
                    override fun onRedirectReceived(
                        request: UrlRequest, info: UrlResponseInfo, newLocationUrl: String,
                    ) { request.followRedirect() }
                    override fun onResponseStarted(request: UrlRequest, info: UrlResponseInfo) {
                        status = info.httpStatusCode
                        request.read(buf)
                    }
                    override fun onReadCompleted(
                        request: UrlRequest, info: UrlResponseInfo, byteBuffer: ByteBuffer,
                    ) {
                        byteBuffer.flip()
                        val chunk = ByteArray(byteBuffer.remaining())
                        byteBuffer.get(chunk)
                        chunks.add(chunk)
                        byteBuffer.clear()
                        request.read(byteBuffer)
                    }
                    override fun onSucceeded(request: UrlRequest, info: UrlResponseInfo) {
                        val total = chunks.sumOf { it.size }
                        val merged = ByteArray(total)
                        var off = 0
                        for (c in chunks) { c.copyInto(merged, off); off += c.size }
                        cont.resume(status to merged)
                    }
                    override fun onFailed(
                        request: UrlRequest, info: UrlResponseInfo?, error: CronetException,
                    ) { if (!cont.isCompleted) cont.resumeWithException(error) }
                    override fun onCanceled(request: UrlRequest, info: UrlResponseInfo?) {
                        if (!cont.isCompleted) cont.resumeWithException(CronetUnavailableException())
                    }
                }, callbackExecutor)
                .setHttpMethod("POST")
                .apply { headers.forEach { (k, v) -> addHeader(k, v) } }
                .setUploadDataProvider(UploadDataProviders.create(body), callbackExecutor)
                .build()
            cont.invokeOnCancellation { req.cancel() }
            req.start()
        }
    }

    class CronetUnavailableException : Exception("Cronet unavailable — use OkHttp fallback")
}
