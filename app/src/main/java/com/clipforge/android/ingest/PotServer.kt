package com.clipforge.android.ingest

import android.util.Log
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/**
 * Localhost HTTP server that feeds PO tokens to yt-dlp's `ClipforgePTP`
 * provider plugin (see `clipforge_pot.py` in the plugin zip).
 *
 * The plugin calls `GET /pot?context=...&client=...&video_id=...&visitor_data=...`
 * on 127.0.0.1; we mint a token and answer with
 * `{"po_token":"...","expires_in":3600}`.
 *
 * Raw [ServerSocket] on purpose — no new dependencies. Never logs token values.
 */
object PotServer {

    private const val TAG = "PotServer"
    private const val TOKEN_TTL_SECONDS = 3600L
    private const val MINT_TIMEOUT_MS = 30_000L
    private const val SOCKET_READ_TIMEOUT_MS = 10_000

    @Volatile
    private var server: ServerSocket? = null

    @Volatile
    private var boundPort: Int? = null

    /**
     * Binds 127.0.0.1 on an ephemeral port and starts the accept loop on a
     * daemon thread. Returns the port, or null on failure. Idempotent: calling
     * again while running returns the existing port.
     */
    @Synchronized
    fun start(): Int? {
        boundPort?.let { return it }
        return try {
            val sock = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
            server = sock
            boundPort = sock.localPort
            Thread(::acceptLoop, "pot-server").apply {
                isDaemon = true
                start()
            }
            Log.i(TAG, "listening on 127.0.0.1:${sock.localPort}")
            sock.localPort
        } catch (e: Exception) {
            Log.w(TAG, "start failed: ${e.message}")
            stop()
            null
        }
    }

    /** Stops the server and frees the port. Safe to call when not running. */
    @Synchronized
    fun stop() {
        try {
            server?.close()
        } catch (e: Exception) {
            Log.w(TAG, "stop: ${e.message}")
        } finally {
            server = null
            boundPort = null
        }
    }

    /** e.g. "http://127.0.0.1:43210", or null when not running. */
    fun baseUrl(): String? = boundPort?.let { "http://127.0.0.1:$it" }

    // ------------------------------------------------------------------ internals

    private fun acceptLoop() {
        val sock = server ?: return
        while (!sock.isClosed) {
            try {
                val conn = sock.accept()
                Thread({ handleConnection(conn) }, "pot-conn").apply {
                    isDaemon = true
                    start()
                }
            } catch (e: Exception) {
                if (!sock.isClosed) Log.w(TAG, "accept failed: ${e.message}")
            }
        }
    }

    private fun handleConnection(conn: Socket) {
        conn.use { socket ->
            try {
                socket.soTimeout = SOCKET_READ_TIMEOUT_MS
                val reader = BufferedReader(
                    InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8)
                )
                val requestLine = reader.readLine() ?: return
                // Drain headers.
                while (true) {
                    val line = reader.readLine() ?: return
                    if (line.isEmpty()) break
                }
                val parts = requestLine.split(' ')
                if (parts.size < 2 || parts[0] != "GET") {
                    writeResponse(socket, 405, "Method Not Allowed", "text/plain", "method not allowed")
                    return
                }
                val target = parts[1]
                val path = target.substringBefore('?')
                val params = parseQuery(target.substringAfter('?', ""))
                when (path) {
                    "/ping" -> writeResponse(socket, 200, "OK", "text/plain", "ok")
                    "/pot" -> handlePot(socket, params)
                    else -> writeResponse(socket, 404, "Not Found", "text/plain", "not found")
                }
            } catch (e: Exception) {
                Log.w(TAG, "connection handling failed: ${e.message}")
                try {
                    writeResponse(socket, 500, "Internal Server Error",
                        "application/json", """{"error":"internal error"}""")
                } catch (_: Exception) { /* socket already dead */ }
            }
        }
    }

    private fun handlePot(socket: Socket, params: Map<String, String>) {
        // Token-type discipline (Tier 0.3 audit): the minter distinguishes
        // gvs (streaming, session-bound to visitorData) from player
        // (video-ID-bound). Minting one type under the other's identifier —
        // or with no identifier at all — is exactly the wrong-token-type
        // failure behind the ~45s stream death, so it is a hard 400 here,
        // never a best-effort mint. yt-dlp treats a 4xx/5xx as "no token
        // from this provider" and falls back to its other token sources.
        val kind = params["context"]?.lowercase()
        if (kind != "gvs" && kind != "player") {
            Log.w(TAG, "/pot: missing or unknown context=${params["context"]}")
            writeResponse(socket, 400, "Bad Request",
                "application/json", """{"error":"unknown po token context"}""")
            return
        }
        val client = params["client"].orEmpty()
        val videoId = params["video_id"]?.ifBlank { null }
        val visitorData = params["visitor_data"]?.ifBlank { null }
        val identifier = if (kind == "player") videoId else visitorData
        if (identifier == null) {
            Log.w(TAG, "/pot kind=$kind client=$client: missing identifier")
            writeResponse(socket, 400, "Bad Request",
                "application/json", """{"error":"missing token identifier"}""")
            return
        }

        val token: String? = try {
            runBlocking {
                withTimeoutOrNull(MINT_TIMEOUT_MS) {
                    mintToken(videoId, identifier, kind)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "mint threw for kind=$kind: ${e.message}")
            null
        }

        if (token.isNullOrBlank()) {
            Log.w(TAG, "/pot kind=$kind client=$client: no token (minter empty or timed out)")
            writeResponse(socket, 500, "Internal Server Error",
                "application/json", """{"error":"po token unavailable"}""")
            return
        }
        // Deliberately no token in logs — only that one was minted.
        Log.d(TAG, "/pot kind=$kind client=$client: minted token (${token.length} chars)")
        writeResponse(
            socket, 200, "OK", "application/json",
            """{"po_token":"${jsonEscape(token)}","expires_in":$TOKEN_TTL_SECONDS}"""
        )
    }

    /**
     * Mints via the on-device [PoTokenMinter]. [kind] is "gvs" or "player".
     * Null when the minter is not ready or minting failed — /pot then
     * answers 500 and yt-dlp falls back to its other token sources.
     */
    private suspend fun mintToken(videoId: String?, identifier: String, kind: String): String? {
        return try {
            PoTokenMinter.mintTokenFor(videoId, identifier, kind)
        } catch (e: Exception) {
            Log.w(TAG, "PoTokenMinter.mintTokenFor failed: ${e.message}")
            null
        }
    }

    private fun parseQuery(query: String): Map<String, String> {
        if (query.isBlank()) return emptyMap()
        return query.split('&').mapNotNull { pair ->
            val eq = pair.indexOf('=')
            if (eq < 0) return@mapNotNull null
            val key = URLDecoder.decode(pair.substring(0, eq), "UTF-8")
            val value = URLDecoder.decode(pair.substring(eq + 1), "UTF-8")
            key to value
        }.toMap()
    }

    private fun jsonEscape(s: String): String = buildString {
        for (c in s) {
            when (c) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (c < ' ') append("\\u%04x".format(c.code)) else append(c)
            }
        }
    }

    private fun writeResponse(
        socket: Socket,
        code: Int,
        reason: String,
        contentType: String,
        body: String,
    ) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        val header = "HTTP/1.0 $code $reason\r\n" +
                "Content-Type: $contentType\r\n" +
                "Content-Length: ${bytes.size}\r\n" +
                "Connection: close\r\n" +
                "\r\n"
        val out = socket.getOutputStream()
        out.write(header.toByteArray(StandardCharsets.US_ASCII))
        out.write(bytes)
        out.flush()
    }
}
