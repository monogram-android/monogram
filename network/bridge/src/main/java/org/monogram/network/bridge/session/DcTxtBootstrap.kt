package org.monogram.network.bridge.session

import org.monogram.core.common.AppLog
import org.monogram.core.models.CompactJson
import org.monogram.core.models.jsonList
import org.monogram.core.models.jsonString
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock

internal object DcTxtBootstrap {
    private const val GOOGLE =
        "https://dns.google/resolve?name=apv3.stel.com&type=TXT"
    private const val MOZILLA =
        "https://mozilla.cloudflare-dns.com/dns-query?name=apv3.stel.com&type=TXT"
    private val PROVIDERS = listOf(GOOGLE, MOZILLA)

    internal const val DOH_TTL_MS = 60L * 60L * 1000L
    internal const val DOH_FAILURE_TTL_MS = 10L * 60L * 1000L
    internal const val DOH_DEADLINE_MS = 5_000L
    private const val DOH_IO_TIMEOUT_MS = 4_000L

    private val retryAfterMs = mutableMapOf<File, Long>()
    private val fileLocks = ConcurrentHashMap<File, ReentrantLock>()
    private val dohExecutor =
        Executors.newCachedThreadPool { runnable ->
            Thread(runnable, "monogram-doh").apply { isDaemon = true }
        }

    internal fun clearInMemoryBackoffForTest() {
        synchronized(retryAfterMs) { retryAfterMs.clear() }
    }

    fun refreshSidecar(sessionPath: String) =
        refreshSidecar(sessionPath) {
            URL(it).openConnection() as HttpURLConnection
        }

    internal fun refreshSidecar(
        sessionPath: String,
        clock: MonotonicClock = NanoTimeClock,
        deadlineMs: Long = DOH_DEADLINE_MS,
        wallClock: () -> Long = System::currentTimeMillis,
        openConnection: (String) -> HttpURLConnection,
    ) {
        val dir = File(sessionPath).parent ?: "."
        val file = File(dir, "dc_txt.parts")
        val backoffFile = File(dir, "dc_txt.backoff")
        val key = file.absoluteFile
        val lock = fileLocks.computeIfAbsent(key) { ReentrantLock() }
        lock.lockInterruptibly()
        try {
            val wallNow = wallClock()
            if (sidecarFresh(file.lastModified(), wallNow, DOH_TTL_MS) && file.isFile) {
                AppLog.api("dns txt", "parts=cached sidecar=${file.name}")
                return
            }
            val nowMs = clock.elapsedMs()
            val knownInMemory = synchronized(retryAfterMs) {
                retryAfterMs.entries.removeAll { (entryKey, deadline) -> entryKey != key && nowMs >= deadline }
                val existing = retryAfterMs[key]
                if (existing != null) {
                    if (nowMs < existing) return
                    retryAfterMs.remove(key)
                    true
                } else {
                    false
                }
            }
            if (!knownInMemory) {
                val persistedUntil = runCatching { backoffFile.readText().trim().toLongOrNull() }.getOrNull()
                if (persistedUntil != null && persistedUntil > wallNow && persistedUntil - wallNow <= DOH_FAILURE_TTL_MS) {
                    return
                }
            }
            val parts = resolveParts(deadlineMs, openConnection)
            if (parts == null) {
                val retryAtMs = clock.elapsedMs() + DOH_FAILURE_TTL_MS
                val retryUntilWallMs = wallClock() + DOH_FAILURE_TTL_MS
                if (Thread.interrupted()) throw InterruptedException()
                synchronized(retryAfterMs) {
                    retryAfterMs[key] = retryAtMs
                }
                runCatching {
                    backoffFile.parentFile?.mkdirs()
                    backoffFile.writeText(retryUntilWallMs.toString())
                }
                return
            }
            if (Thread.interrupted()) throw InterruptedException()
            synchronized(retryAfterMs) { retryAfterMs.remove(key) }
            runCatching { backoffFile.delete() }
            runCatching {
                file.parentFile?.mkdirs()
                file.writeText(parts.take(2).joinToString("\n"))
                AppLog.api("dns txt", "parts=${parts.size} sidecar=${file.name}")
            }
        } finally {
            lock.unlock()
        }
    }

    fun logNativeStatus(sessionPath: String) {
        val file = File(File(sessionPath).parent ?: ".", "dc_txt.status")
        val line = runCatching { file.readText().trim() }.getOrNull().orEmpty()
        if (line.isNotEmpty()) {
            AppLog.api("dns txt", line)
        }
    }

    internal fun sidecarFresh(
        lastModifiedMs: Long,
        nowMs: Long,
        ttlMs: Long,
    ): Boolean {
        if (lastModifiedMs <= 0L || nowMs < lastModifiedMs) return false
        return nowMs - lastModifiedMs < ttlMs
    }

    internal fun parseAnswerParts(json: String): List<String> {
        // CompactJson keeps this JVM-testable (org.json is stubbed empty on this module).
        val answer =
            (CompactJson.parse(json) as? Map<*, *>)?.jsonList("Answer") ?: return emptyList()
        return answer.mapNotNull { row ->
            (row as? Map<*, *>)?.jsonString("data")?.takeIf { it.isNotEmpty() }
        }
    }

    private fun resolveParts(
        deadlineMs: Long,
        openConnection: (String) -> HttpURLConnection,
    ): List<String>? {
        val boundedDeadlineMs = deadlineMs.coerceAtLeast(1L)
        val ioTimeoutMs = minOf(DOH_IO_TIMEOUT_MS, boundedDeadlineMs).toInt().coerceAtLeast(1)
        val winner = AtomicReference<List<String>?>(null)
        val remaining = AtomicInteger(PROVIDERS.size)
        val done = CountDownLatch(1)
        val cancelled = AtomicBoolean(false)
        val activeConnections = ConcurrentHashMap.newKeySet<HttpURLConnection>()

        val futures =
            PROVIDERS.map { url ->
                dohExecutor.submit {
                    try {
                        if (!cancelled.get()) {
                            val parts =
                                fetchParts(url, ioTimeoutMs, cancelled, activeConnections, openConnection)
                            if (parts != null && winner.compareAndSet(null, parts)) {
                                cancelled.set(true)
                                done.countDown()
                            }
                        }
                    } finally {
                        if (remaining.decrementAndGet() == 0) {
                            done.countDown()
                        }
                    }
                }
            }

        try {
            return if (done.await(boundedDeadlineMs, TimeUnit.MILLISECONDS)) winner.get() else null
        } finally {
            cancelled.set(true)
            futures.forEach { it.cancel(true) }
            // A provider's disconnect can also block while its request is in progress.
            activeConnections.forEach { conn -> dohExecutor.execute { runCatching { conn.disconnect() } } }
        }
    }

    private fun fetchParts(
        url: String,
        ioTimeoutMs: Int,
        cancelled: AtomicBoolean,
        activeConnections: MutableSet<HttpURLConnection>,
        openConnection: (String) -> HttpURLConnection,
    ): List<String>? =
        runCatching {
            if (cancelled.get()) return@runCatching null
            val conn =
                openConnection(url).apply {
                    connectTimeout = ioTimeoutMs
                    readTimeout = ioTimeoutMs
                    setRequestProperty("Accept", "application/dns-json")
                    setRequestProperty("User-Agent", "Mozilla/5.0")
                }
            activeConnections.add(conn)
            try {
                if (cancelled.get()) return@runCatching null
                if (conn.responseCode !in 200..299) return@runCatching null
                if (cancelled.get()) return@runCatching null
                parseAnswerParts(conn.inputStream.bufferedReader().readText())
            } finally {
                activeConnections.remove(conn)
                conn.disconnect()
            }
        }.getOrNull()?.takeIf { it.size >= 2 }
}
