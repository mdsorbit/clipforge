package com.clipforge.android.ingest

import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * gopeed-style adaptive ranged downloader (clean-room reimplementation of the IDEA).
 *
 * Slow-start: begins with 1 connection and doubles while aggregate throughput keeps
 * rising and workers stay saturated (cap 8). On HTTP 429/503 the pool halves and backs off.
 * Idle workers steal half the remaining range of any connection projected to finish
 * >3s later than the fastest (min steal 512KB).
 *
 * Falls back to a single stream when the total length is unknown, the server returns
 * 200 to a ranged GET, or a range is ignored mid-download. Writes to `dest.tmp` and
 * renames on success; partial file deleted on failure. Cancellation aborts all
 * connections.
 */
object AdaptiveDownloader {

    private const val TAG = "AdaptiveDownloader"
    private const val MAX_CONNECTIONS = 8
    private const val STEAL_THRESHOLD_SEC = 3.0
    private const val MIN_STEAL_BYTES = 512L * 1024L
    private const val BLOCK_BYTES = 1024L * 1024L        // queue block size
    private const val READ_CHUNK_BYTES = 256 * 1024      // per-read buffer
    private const val STALL_TIMEOUT_MS = 60_000L        // no bytes at all -> fail
    private const val CONNECT_TIMEOUT_S = 15L
    private const val READ_TIMEOUT_S = 30L
    private const val RAMP_CHECK_MS = 2_000L
    private const val STEAL_CHECK_MS = 1_000L

    /** Connection pool with the tighter timeouts this downloader needs. */
    private val rangedClient by lazy {
        sharedHttpClient.newBuilder()
            .connectTimeout(CONNECT_TIMEOUT_S, TimeUnit.SECONDS)
            .readTimeout(READ_TIMEOUT_S, TimeUnit.SECONDS)
            .writeTimeout(READ_TIMEOUT_S, TimeUnit.SECONDS)
            .build()
    }

    suspend fun download(
        url: String,
        dest: File,
        headers: Map<String, String> = emptyMap(),
        onProgress: (Float) -> Unit = {},
    ): Boolean = withContext(Dispatchers.IO) {
        val tmp = File(dest.parentFile, dest.name + ".tmp")
        var ok = false
        try {
            tmp.parentFile?.mkdirs()
            val total = probeLength(url, headers)
            ok = if (total == null) {
                Log.i(TAG, "Length unknown, single-stream fallback")
                singleStream(url, tmp, headers, onProgress) && rename(tmp, dest)
            } else {
                ranged(url, tmp, total, headers, onProgress) && rename(tmp, dest)
            }
            return@withContext ok
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Download failed: ${e.message}")
            false
        } finally {
            if (!ok) tmp.delete() // partial file removed on failure or cancellation
        }
    }

    /** HEAD, falling back to a 1-byte range GET, to learn the content length. */
    private suspend fun probeLength(url: String, headers: Map<String, String>): Long? {
        try {
            Request.Builder().url(url).head().applyHeaders(headers).build().let { req ->
                rangedClient.newCall(req).execute().use { r ->
                    if (r.isSuccessful) r.header("Content-Length")?.toLongOrNull()?.takeIf { it > 0 }?.let { return it }
                    if (!r.header("Accept-Ranges").isNullOrBlank()) { /* hint only */ }
                }
            }
        } catch (_: Exception) { /* fall through to range probe */ }
        return try {
            Request.Builder().url(url).header("Range", "bytes=0-0").applyHeaders(headers).build().let { req ->
                rangedClient.newCall(req).execute().use { r ->
                    if (r.code == 206) r.header("Content-Range")?.substringAfter('/')?.toLongOrNull()?.takeIf { it > 0 }
                    else r.header("Content-Length")?.toLongOrNull()?.takeIf { it > 0 }
                }
            }
        } catch (_: Exception) { null }
    }

    private fun Request.Builder.applyHeaders(h: Map<String, String>): Request.Builder {
        h.forEach { (k, v) -> header(k, v) }
        return this
    }

    /** Plain sequential download; used as fallback. Reports real progress 0f..1f. */
    private suspend fun singleStream(
        url: String, tmp: File, headers: Map<String, String>, onProgress: (Float) -> Unit,
    ): Boolean {
        val req = Request.Builder().url(url).applyHeaders(headers).build()
        val resp = rangedClient.newCall(req).execute()
        if (!resp.isSuccessful) { resp.close(); Log.w(TAG, "Single-stream HTTP ${resp.code}"); return false }
        val total = resp.header("Content-Length")?.toLongOrNull() ?: -1L
        val ctx = currentCoroutineContext() // for ensureActive() inside non-suspend use{} blocks
        var written = 0L
        var lastReport = 0L
        resp.use {
            tmp.outputStream().use { out ->
                val body = resp.body ?: throw java.io.IOException("empty response body")
                body.byteStream().use { inp ->
                    val buf = ByteArray(READ_CHUNK_BYTES)
                    while (true) {
                        ctx.ensureActive()
                        val n = inp.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        written += n
                        if (total > 0 && System.currentTimeMillis() - lastReport > 250) {
                            lastReport = System.currentTimeMillis()
                            onProgress((written.coerceAtMost(total).toFloat() / total).coerceIn(0f, 1f))
                        }
                    }
                }
            }
        }
        onProgress(1f)
        return true
    }

    /** Adaptive multi-connection download. False -> caller falls back or fails. */
    private suspend fun ranged(
        url: String, tmp: File, total: Long, headers: Map<String, String>, onProgress: (Float) -> Unit,
    ): Boolean = supervisorScope {
        val raf = RandomAccessFile(tmp, "rw").also { it.setLength(total) }
        val queue = ArrayDeque<Block>()
        var off = 0L
        while (off < total) { val e = minOf(off + BLOCK_BYTES, total); queue.add(Block(off, e)); off = e }

        val lock = Mutex()                       // guards queue, workers, stats
        val workers = mutableSetOf<Worker>()
        val written = AtomicLong(0)
        val lastByteAt = AtomicLong(System.currentTimeMillis())
        val rateLimitedAt = AtomicLong(0)
        val collapse = java.util.concurrent.atomic.AtomicBoolean(false)
        val errors = AtomicLong(0)
        var target = 1
        val jobs = mutableSetOf<Job>()

        fun activeJobs() = jobs.count { it.isActive }
        fun spawnWorker(): Job {
            val w = Worker(url, headers)
            return launch(Dispatchers.IO) {
                try { workerLoop(w, queue, lock, workers, raf, written, lastByteAt) }
                catch (_: RateLimited) { rateLimitedAt.set(System.currentTimeMillis()) }
                catch (_: CollapseSignal) { collapse.set(true) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { errors.incrementAndGet() }
                finally { lock.withLock { workers.remove(w) } }
            }.also { j -> jobs.add(j) }
        }

        jobs.add(spawnWorker())

        var lastTotal = 0L
        var lastRate = 0.0
        var lastCheck = System.currentTimeMillis()
        var lastReport = 0L
        try {
            // Loop until a non-local return or a throw decides the outcome.
            // (The explicit Boolean after the loop satisfies the type checker;
            // the loop itself never falls through.)
            while (currentCoroutineContext().isActive) {
                coroutineContext.ensureActive()
                delay(STEAL_CHECK_MS)
                lock.withLock {
                    // Stall detection: no bytes at all for 60s -> fail.
                    if (System.currentTimeMillis() - lastByteAt.get() > STALL_TIMEOUT_MS && written.get() < total) {
                        Log.w(TAG, "No bytes for 60s, failing")
                        throw IOException("Stalled download")
                    }
                    if (collapse.get()) throw CollapseException()
                    if (written.get() >= total) return@supervisorScope true
                    if (errors.get() > 20) throw IOException("Too many worker failures")
                    val qEmpty = queue.isEmpty()
                    if (qEmpty && workers.isEmpty()) return@supervisorScope true
                    if (!qEmpty && activeJobs() == 0) jobs.add(spawnWorker()) // keep at least one
                    // Prune completed jobs so the set doesn't grow unboundedly
                    // over a long download (activeJobs() filters, but the
                    // backing set would retain every spawned Job otherwise).
                    jobs.removeAll { it.isCompleted }
                    if (rateLimitedAt.get() > lastCheck) {
                        // 429/503 seen: halve the pool, back off.
                        target = maxOf(1, target / 2)
                        val surplus = jobs.filter { it.isActive }.take((activeJobs() - target).coerceAtLeast(0))
                        surplus.forEach { it.cancel() }
                        rateLimitedAt.set(0)
                        Log.i(TAG, "Rate limited, halving connections to $target")
                    }
                    maybeSteal(queue, workers.toList())
                }
                // Slow-start ramp: every 2s, double while throughput rises & queue stays busy.
                if (System.currentTimeMillis() - lastCheck >= RAMP_CHECK_MS) {
                    val now = System.currentTimeMillis()
                    val rate = (written.get() - lastTotal).toDouble() / maxOf(1, now - lastCheck) * 1000.0
                    lock.withLock {
                        if (rate > lastRate && queue.isNotEmpty() && target < MAX_CONNECTIONS
                            && System.currentTimeMillis() - rateLimitedAt.get() > 10_000
                        ) {
                            target = minOf(MAX_CONNECTIONS, target * 2)
                            repeat(target - activeJobs()) { jobs.add(spawnWorker()) }
                            Log.i(TAG, "Ramping to $target connections")
                        }
                        lastTotal = written.get(); lastRate = rate
                    }
                    lastCheck = now
                }
                if (System.currentTimeMillis() - lastReport > 250) {
                    lastReport = System.currentTimeMillis()
                    onProgress((written.get().toFloat() / total).coerceIn(0f, 1f))
                }
            }
            // Unreachable in practice (the loop only exits via return/throw),
            // but the try-block must evaluate to Boolean.
            return@supervisorScope false
        } catch (_: CollapseException) {
            Log.i(TAG, "Range ignored mid-download, collapsing to single stream")
            jobs.forEach { it.cancel() }
            jobs.joinAll()
            try { raf.close() } catch (_: Exception) { }
            tmp.delete()
            return@supervisorScope singleStream(url, tmp, headers, onProgress)
        } finally {
            try { raf.close() } catch (_: Exception) { }
        }
    }

    private data class Block(val start: Long, val end: Long)

    private class RateLimited : CancellationException("429/503")
    private class CollapseException : Exception()

    private class Worker(val url: String, val headers: Map<String, String>) {
        val cursor = AtomicLong(0)        // next byte to fetch within [blockStart, blockEnd)
        var blockStart: Long = 0
        var blockEnd: Long = 0
        var emaRate: Double = 0.0         // EMA bytes/sec
        var emaWindowT: Long = 0          // EMA scratch (written by the owning worker only)
        var emaWindowN: Long = 0
    }

    private suspend fun workerLoop(
        w: Worker, queue: ArrayDeque<Block>, lock: Mutex, workers: MutableSet<Worker>,
        raf: RandomAccessFile, written: AtomicLong, lastByteAt: AtomicLong,
    ) {
        lock.withLock { workers.add(w) }
        val buf = ByteArray(READ_CHUNK_BYTES)
        while (true) {
            val block = lock.withLock { queue.removeFirstOrNull() }
            if (block == null) return // idle: exit; coordinator respawns while work remains
            w.blockStart = block.start; w.blockEnd = block.end
            w.cursor.set(block.start)
            try {
                downloadBlock(w, raf, written, lastByteAt, buf)
            } catch (e: CollapseSignal) {
                // Server answered 200 to our ranged GET: requeue tail, coordinator collapses.
                val tail = w.cursor.get()
                lock.withLock { if (tail < w.blockEnd) queue.addFirst(Block(tail, w.blockEnd)) }
                throw e
            } catch (e: CancellationException) {
                // Requeue the unfetched tail for rate-limit backoff / collapse / cancel.
                val tail = w.cursor.get()
                lock.withLock { if (tail < w.blockEnd) queue.addFirst(Block(tail, w.blockEnd)) }
                throw e
            } catch (_: Exception) {
                val tail = w.cursor.get()
                lock.withLock { if (tail < w.blockEnd) queue.addFirst(Block(tail, w.blockEnd)) }
                return
            }
        }
    }

    private class CollapseSignal : Exception()

    /** Fetches [w.blockStart, w.blockEnd) into [raf]; shrinking blockEnd (a steal) ends it early. */
    private suspend fun downloadBlock(
        w: Worker, raf: RandomAccessFile, written: AtomicLong, lastByteAt: AtomicLong, buf: ByteArray,
    ) {
        val ctx = currentCoroutineContext() // for ensureActive() inside non-suspend use{} blocks
        while (true) {
            ctx.ensureActive()
            val from = w.cursor.get()
            val to = w.blockEnd
            if (from >= to) return
            val req = Request.Builder().url(w.url)
                .header("Range", "bytes=$from-${to - 1}")
                .applyHeaders(w.headers).build()
            val call = rangedClient.newCall(req)
            try {
                val resp = call.execute()
                when (resp.code) {
                    206 -> resp.use {
                        val body = resp.body ?: throw java.io.IOException("empty range body")
                        body.byteStream().use { inp ->
                            while (true) {
                                ctx.ensureActive()
                                if (w.cursor.get() >= w.blockEnd) break // range was stolen
                                val want = minOf(buf.size.toLong(), w.blockEnd - w.cursor.get()).toInt()
                                val n = inp.read(buf, 0, want)
                                if (n < 0) break
                                val pos = w.cursor.getAndAdd(n.toLong())
                                synchronized(raf) { raf.seek(pos); raf.write(buf, 0, n) }
                                written.addAndGet(n.toLong())
                                lastByteAt.set(System.currentTimeMillis())
                                // EMA bytes/sec over ~1s windows
                                val now = System.nanoTime()
                                if (w.emaWindowT == 0L) { w.emaWindowT = now; w.emaWindowN = 0 }
                                w.emaWindowN += n
                                val dt = (now - w.emaWindowT) / 1e9
                                if (dt >= 1.0) {
                                    val inst = w.emaWindowN / dt
                                    w.emaRate = if (w.emaRate == 0.0) inst else 0.7 * w.emaRate + 0.3 * inst
                                    w.emaWindowT = now; w.emaWindowN = 0
                                }
                            }
                        }
                    }
                    200 -> { resp.close(); throw CollapseSignal() } // range ignored -> collapse
                    429, 503 -> { resp.close(); throw RateLimited() }
                    416 -> { resp.close(); w.cursor.set(w.blockEnd); return } // already have it
                    else -> { resp.close(); throw IOException("HTTP ${resp.code}") }
                }
            } catch (e: CancellationException) { call.cancel(); throw e }
              catch (e: IOException) { if (!call.isCanceled()) { /* requeue handled by caller */ } ; throw e }
            finally { call.cancel() }
        }
    }

    /**
     * Work stealing: if a connection's projected finish is >3s later than the fastest,
     * hand half its remaining range (min 512KB) to the shared queue.
     */
    private fun maybeSteal(queue: ArrayDeque<Block>, workers: List<Worker>) {
        val active = workers.filter { it.emaRate > 0 && it.cursor.get() < it.blockEnd }
        val fastest = active.maxOfOrNull { it.emaRate } ?: return
        for (w in active) {
            val remaining = w.blockEnd - w.cursor.get()
            if (remaining < 2 * MIN_STEAL_BYTES) continue
            val projSlow = remaining / w.emaRate
            val projFast = remaining / fastest
            if (projSlow - projFast > STEAL_THRESHOLD_SEC) {
                val steal = maxOf(MIN_STEAL_BYTES, remaining / 2)
                val cut = w.blockEnd - steal
                if (cut <= w.cursor.get()) continue
                val oldEnd = w.blockEnd
                w.blockEnd = cut
                queue.addFirst(Block(cut, oldEnd))
                Log.d(TAG, "Stole ${steal / 1024}KB from slow connection")
            }
        }
    }

    private fun rename(tmp: File, dest: File): Boolean {
        return if (tmp.renameTo(dest)) true
        else { // cross-filesystem fallback
            try { tmp.copyTo(dest, overwrite = true); tmp.delete(); true }
            catch (_: Exception) { false }
        }
    }
}
