package org.monogram.network.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.monogram.network.bridge.session.DcTxtBootstrap
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class DcTxtBootstrapTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun failedRefreshSkipsBothResolversUntilRetryDeadline() {
        val sessionPath = temp.root.resolve("session").path
        var now = 0L
        val attempts = AtomicInteger(0)

        fun refresh() =
            DcTxtBootstrap.refreshSidecar(sessionPath, clock = { now }) {
                attempts.incrementAndGet()
                throw java.io.IOException("offline")
            }
        refresh()
        assertEquals(2, attempts.get())
        now = DcTxtBootstrap.DOH_FAILURE_TTL_MS - 1
        refresh()
        assertEquals(2, attempts.get())
        now++
        refresh()
        assertEquals(4, attempts.get())
    }

    @Test
    fun failedRefreshBacksOffEachAccountIndependently() {
        val sessions = (1..3).map { temp.newFolder("account-$it").resolve("session").path }
        val attempts = ConcurrentHashMap<String, AtomicInteger>()
        var now = 0L

        fun refresh(sessionPath: String) {
            DcTxtBootstrap.refreshSidecar(sessionPath, clock = { now }) {
                attempts.computeIfAbsent(sessionPath) { AtomicInteger(0) }.incrementAndGet()
                throw java.io.IOException("offline")
            }
        }

        refresh(sessions[0])
        now += 1_000L
        sessions.drop(1).forEach(::refresh)
        sessions.forEach(::refresh)
        assertEquals(listOf(2, 2, 2), sessions.map { attempts[it]?.get() })

        now = DcTxtBootstrap.DOH_FAILURE_TTL_MS
        sessions.forEach(::refresh)
        assertEquals(listOf(4, 2, 2), sessions.map { attempts[it]?.get() })
    }

    @Test
    fun parallelResolutionDoesNotBlockOnHangingProvider() {
        val sessionDir = temp.newFolder("parallel-fast")
        val sessionPath = sessionDir.resolve("session").path
        val slowStarted = CountDownLatch(1)
        val slowReleased = CountDownLatch(1)
        val payload =
            """{"Status":0,"Answer":[{"data":"partA"},{"data":"partB"}]}"""

        val startedAt = System.nanoTime()
        DcTxtBootstrap.refreshSidecar(sessionPath, deadlineMs = 5_000L) { url ->
            if (url.contains("dns.google")) {
                object : FakeHttpConnection(url) {
                    override fun getResponseCode(): Int {
                        slowStarted.countDown()
                        slowReleased.await(5, TimeUnit.SECONDS)
                        throw java.io.IOException("aborted")
                    }

                    override fun disconnect() {
                        slowReleased.countDown()
                    }
                }
            } else {
                object : FakeHttpConnection(url) {
                    override fun getResponseCode(): Int {
                        check(slowStarted.await(5, TimeUnit.SECONDS))
                        return 200
                    }

                    override fun getInputStream(): InputStream =
                        ByteArrayInputStream(payload.toByteArray())
                }
            }
        }
        val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000L
        assertTrue("expected fast parallel fallback, took ${elapsedMs}ms", elapsedMs < 2_000L)
        assertTrue(slowReleased.await(5, TimeUnit.SECONDS))
        assertEquals("partA\npartB", sessionDir.resolve("dc_txt.parts").readText())
    }

    @Test
    fun deadlineBoundsHangingProvidersAndArmsFailureBackoff() {
        val sessionDir = temp.newFolder("parallel-timeout")
        val sessionPath = sessionDir.resolve("session").path
        var now = 0L
        val calls = AtomicInteger(0)
        val disconnected = CountDownLatch(2)

        DcTxtBootstrap.refreshSidecar(sessionPath, clock = { now }, deadlineMs = 500L) { url ->
            calls.incrementAndGet()
            val latch = CountDownLatch(1)
            val disconnectedOnce = AtomicBoolean(false)
            object : FakeHttpConnection(url) {
                override fun getResponseCode(): Int {
                    latch.await(5, TimeUnit.SECONDS)
                    throw java.io.IOException("timeout")
                }

                override fun disconnect() {
                    if (disconnectedOnce.compareAndSet(false, true)) disconnected.countDown()
                    latch.countDown()
                }
            }
        }
        assertEquals(2, calls.get())
        assertTrue(disconnected.await(5, TimeUnit.SECONDS))
        assertFalse(sessionDir.resolve("dc_txt.parts").exists())

        now = DcTxtBootstrap.DOH_FAILURE_TTL_MS - 1
        DcTxtBootstrap.refreshSidecar(sessionPath, clock = { now }, deadlineMs = 500L) { url ->
            calls.incrementAndGet()
            FakeHttpConnection(url)
        }
        assertEquals(2, calls.get())
    }

    @Test
    fun concurrentRefreshForSameSessionSingleflights() {
        val sessionDir = temp.newFolder("singleflight")
        val sessionPath = sessionDir.resolve("session").path
        val calls = AtomicInteger(0)
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val payload =
            """{"Status":0,"Answer":[{"data":"singleA"},{"data":"singleB"}]}"""

        val pool = Executors.newFixedThreadPool(2)
        try {
            val f1 =
                pool.submit {
                    DcTxtBootstrap.refreshSidecar(sessionPath, deadlineMs = 5_000L) { url ->
                        calls.incrementAndGet()
                        object : FakeHttpConnection(url) {
                            override fun getResponseCode(): Int {
                                if (url.contains("dns.google")) {
                                    firstStarted.countDown()
                                    releaseFirst.await(5, TimeUnit.SECONDS)
                                    return 200
                                }
                                releaseFirst.await(5, TimeUnit.SECONDS)
                                throw java.io.IOException("slower")
                            }

                            override fun getInputStream(): InputStream =
                                ByteArrayInputStream(payload.toByteArray())
                        }
                    }
                }
            assertTrue(firstStarted.await(5, TimeUnit.SECONDS))
            val f2 =
                pool.submit {
                    DcTxtBootstrap.refreshSidecar(sessionPath, deadlineMs = 5_000L) { url ->
                        calls.incrementAndGet()
                        FakeHttpConnection(url)
                    }
                }
            Thread.sleep(50)
            releaseFirst.countDown()
            f1.get(5, TimeUnit.SECONDS)
            f2.get(5, TimeUnit.SECONDS)
        } finally {
            pool.shutdownNow()
        }

        assertTrue("expected singleflight <= 2 provider attempts, got ${calls.get()}", calls.get() <= 2)
        assertEquals("singleA\nsingleB", sessionDir.resolve("dc_txt.parts").readText())
    }

    @Test
    fun parseAnswerExtractsTwoTxtParts() {
        val json =
            """
            {"Status":0,"Answer":[
              {"name":"apv3.stel.com.","type":16,"data":"short"},
              {"name":"apv3.stel.com.","type":16,"data":"longerpart"}
            ]}
            """.trimIndent()
        val parts = DcTxtBootstrap.parseAnswerParts(json)
        assertEquals(listOf("short", "longerpart"), parts)
    }

    @Test
    fun sidecarFreshWithinHour() {
        val now = 1_700_000_000_000L
        assertEquals(true, DcTxtBootstrap.sidecarFresh(now - 1_000L, now, DcTxtBootstrap.DOH_TTL_MS))
        assertEquals(false, DcTxtBootstrap.sidecarFresh(now - DcTxtBootstrap.DOH_TTL_MS, now, DcTxtBootstrap.DOH_TTL_MS))
        assertEquals(false, DcTxtBootstrap.sidecarFresh(0L, now, DcTxtBootstrap.DOH_TTL_MS))
    }

    @Test
    fun persistedNegativeCacheSurvivesProcessRestartAndClearsOnSuccess() {
        val sessionDir = temp.newFolder("persisted-backoff")
        val sessionPath = sessionDir.resolve("session").path
        var monoNow = 0L
        var wallNow = 1_700_000_000_000L
        val attempts = AtomicInteger(0)
        var succeed = false
        val payload = """{"Status":0,"Answer":[{"data":"okA"},{"data":"okB"}]}"""

        fun refresh() =
            DcTxtBootstrap.refreshSidecar(
                sessionPath,
                clock = { monoNow },
                wallClock = { wallNow },
            ) { url ->
                attempts.incrementAndGet()
                if (!succeed) throw java.io.IOException("offline")
                object : FakeHttpConnection(url) {
                    override fun getResponseCode(): Int = 200

                    override fun getInputStream(): InputStream = ByteArrayInputStream(payload.toByteArray())
                }
            }

        refresh()
        assertEquals(2, attempts.get())
        assertTrue(sessionDir.resolve("dc_txt.backoff").isFile)

        // Simulate a cold restart with fresh in-memory state before the backoff expires.
        DcTxtBootstrap.clearInMemoryBackoffForTest()
        monoNow = 1_000L
        wallNow += DcTxtBootstrap.DOH_FAILURE_TTL_MS - 1L
        refresh()
        assertEquals(2, attempts.get())

        // Once the persisted TTL elapses, a retry runs and clears dc_txt.backoff on success.
        wallNow += 1L
        succeed = true
        refresh()
        assertTrue(attempts.get() in 3..4)
        assertFalse(sessionDir.resolve("dc_txt.backoff").exists())
        assertEquals("okA\nokB", sessionDir.resolve("dc_txt.parts").readText())
    }

    private open class FakeHttpConnection(
        url: String,
    ) : HttpURLConnection(URL(url)) {
        override fun connect() = Unit

        override fun disconnect() = Unit

        override fun usingProxy(): Boolean = false

        override fun getResponseCode(): Int = 500
    }
}
