package io.github.rustys90.clipforge.ingest

// ---------------------------------------------------------------------------
// API notes (verified 2026-10-16 against TeamNewPipe/NewPipeExtractor v0.26.5
// sources; the module has NOT been compiled — Android SDK is still downloading).
//
// CONFIRMED from source:
//  - `Downloader` is an abstract class; the only method to implement is
//    `Response execute(Request): Response` (throws IOException, ReCaptchaException).
//  - `Request` accessors: httpMethod(), url(), headers(): Map<String, List<String>>,
//    dataToSend(): ByteArray?, localization(). Builder: Request.newBuilder()
//    .get(url)/.head(url)/.post(url, data)/.headers(map)/.setHeader(name, value)/.build().
//  - `Response` ctor: (responseCode: Int, responseMessage: String,
//    responseHeaders: Map<String, List<String>>?, responseBody: String?,
//    latestUrl: String?); accessors responseCode(), responseMessage(),
//    responseHeaders(), responseBody(), latestUrl(), getHeader(name).
//
// RESIDUAL UNCERTAINTY (noted, not blocking):
//  - `NewPipe.init(Downloader)` single-arg overload: present in all recent versions.
//  - `NewPipe.getServiceByUrl(String)`: present; throws ExtractionException when unmatched.
//  - Exception classes live in org.schabi.newpipe.extractor.exceptions:
//    PrivateContentException, AgeRestrictedContentException,
//    GeographicRestrictionException, ContentNotAvailableException. All long-stable.
//  - This implementation never throws ReCaptchaException (no captcha detection;
//    a captcha wall surfaces as an IOException/extraction failure instead).
// ---------------------------------------------------------------------------

import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import java.io.IOException
import java.util.concurrent.TimeUnit

private const val BROWSER_USER_AGENT =
    "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

/** Builds the shared HTTP client. The constructor performs no I/O. */
internal fun defaultOkHttpClient(): OkHttpClient {
    val userAgent = Interceptor { chain ->
        val original = chain.request()
        val builder = original.newBuilder()

        // Add User-Agent if not present
        if (original.header("User-Agent") == null) {
            builder.header("User-Agent", BROWSER_USER_AGENT)
        }

        // Add YouTube consent cookies to avoid bot checks
        // These are standard consent values that indicate the user accepted cookies
        if (original.url.host.contains("youtube.com") || original.url.host.contains("youtu.be")) {
            val existingCookies = original.header("Cookie") ?: ""
            val consentCookies = "CONSENT=YES+cb.20210328-17-p0.en+FX+667; " +
                    "SOCS=CAESEwgDEgk0ODE3Nzk3MjQaAmVuIAEaBgiA_LyaBg"
            val cookies = if (existingCookies.isEmpty()) {
                consentCookies
            } else {
                "$existingCookies; $consentCookies"
            }
            builder.header("Cookie", cookies)
        }

        chain.proceed(builder.build())
    }
    return OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        // Survive broken system DNS (VPN / Private DNS / firewall apps):
        // system resolver first, DNS-over-HTTPS fallback.
        .dns(ResilientDns)
        .addInterceptor(userAgent)
        .build()
}

/**
 * One shared client for both extraction traffic and media downloads.
 * Lazily created; no network activity happens at import/class-load time.
 */
internal val sharedHttpClient: OkHttpClient by lazy { defaultOkHttpClient() }

/**
 * NewPipeExtractor [Downloader] backed by OkHttp.
 *
 * Maps the extractor's [Request] (method / url / headers / body) onto an OkHttp
 * call and translates the OkHttp response back into the extractor's [Response].
 * Runs on whichever thread the extractor invokes it from — callers must ensure
 * that is a background thread (see [YoutubeIngest], which uses Dispatchers.IO).
 */
class NewPipeDownloader(
    private val client: OkHttpClient = sharedHttpClient,
) : Downloader() {

    @Throws(IOException::class)
    override fun execute(request: Request): Response {
        val builder = okhttp3.Request.Builder().url(request.url())

        // Extractor-supplied headers take precedence over client defaults.
        for ((name, values) in request.headers()) {
            builder.removeHeader(name)
            for (value in values) builder.addHeader(name, value)
        }

        when (request.httpMethod().uppercase()) {
            "GET" -> builder.get()
            "HEAD" -> builder.head()
            "POST" -> {
                // Use the Content-Type from extractor headers (YouTube InnerTube uses JSON)
                val contentType = request.headers()["Content-Type"]?.firstOrNull()
                    ?: request.headers()["content-type"]?.firstOrNull()
                    ?: "application/json"
                val body = request.dataToSend()?.toRequestBody(
                    contentType.toMediaTypeOrNull()
                ) ?: ByteArray(0).toRequestBody(null)
                builder.post(body)
            }
            else -> throw IOException(
                "Unsupported HTTP method for extraction: ${request.httpMethod()}"
            )
        }

        client.newCall(builder.build()).execute().use { resp ->
            val bodyString = resp.body?.string().orEmpty()
            return Response(
                resp.code,
                resp.message,
                resp.headers.toMultimap(),
                bodyString,
                resp.request.url.toString()
            )
        }
    }
}
