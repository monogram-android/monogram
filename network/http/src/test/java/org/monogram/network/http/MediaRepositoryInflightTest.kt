package org.monogram.network.http

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.monogram.core.common.Outcome
import org.monogram.core.models.Message
import org.monogram.core.models.MessageId
import org.monogram.core.models.PeerId
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicInteger

class MediaRepositoryInflightTest {
    @Test
    fun shutdownCancelsActiveMediaAndThumbnailAndQueuedDownload() = runBlocking {
        val mediaStarted = CompletableDeferred<Unit>()
        val thumbStarted = CompletableDeferred<Unit>()
        val cancellations = AtomicInteger(0)
        val fetches = AtomicInteger(0)
        val repo = MediaRepository(
            tmp.newFolder("shutdown"),
            telegramFetcher = TelegramMediaFetcher { _, _, _, kind, _ ->
                fetches.incrementAndGet()
                try {
                    if (kind == MediaFetchKind.Thumb) thumbStarted.complete(Unit) else mediaStarted.complete(Unit)
                    awaitCancellation()
                } finally {
                    cancellations.incrementAndGet()
                }
            },
            maxConcurrentTelegram = 1,
        )
        try {
            val media = async { repo.ensureIndexedMedia(PeerId(42), 1, "photo:active") }
            val thumb = async { repo.ensureIndexedMedia(PeerId(42), 1, "photo:thumb", thumb = true) }
            withTimeout(2_000) {
                mediaStarted.await()
                thumbStarted.await()
            }
            val queued = async(start = CoroutineStart.UNDISPATCHED) {
                repo.ensureIndexedMedia(PeerId(42), 2, "photo:queued")
            }

            repo.shutdown()
            repo.shutdown()

            withTimeout(2_000) { joinAll(media, thumb, queued) }
            assertTrue(media.isCancelled)
            assertTrue(thumb.isCancelled)
            assertTrue(queued.isCancelled)
            withTimeout(2_000) {
                while (cancellations.get() < 2) delay(10)
            }
            assertEquals(2, fetches.get())
            val late = async { repo.ensureIndexedMedia(PeerId(42), 3, "photo:late") }
            withTimeout(2_000) { late.join() }
            assertTrue(late.isCancelled)
            assertEquals(2, fetches.get())
        } finally {
            repo.shutdown()
        }
    }

    @Test
    fun finalConsumerReleaseCancelsTransferAndRejoinDownloadsAgain() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val fetches = AtomicInteger(0)
        val repo = MediaRepository(
            tmp.newFolder("last-consumer"),
            telegramFetcher = TelegramMediaFetcher { _, _, path, _, _ ->
                if (fetches.incrementAndGet() == 1) {
                    File(path).writeBytes(byteArrayOf(1))
                    started.complete(Unit)
                    try {
                        awaitCancellation()
                    } finally {
                        cancelled.complete(Unit)
                    }
                }
                File(path).writeBytes(byteArrayOf(2, 3))
                Outcome.Ok(path)
            })
        try {
            val first = async { repo.ensureIndexedMedia(PeerId(42), 1, "photo:released") }
            withTimeout(2_000) { started.await() }
            first.cancelAndJoin()
            withTimeout(2_000) { cancelled.await() }
            assertNull(repo.cachedFile("photo:released"))
            val rejoined =
                withTimeout(2_000) { repo.ensureIndexedMedia(PeerId(42), 1, "photo:released") }
            assertTrue(rejoined is Outcome.Ok)
            assertEquals(listOf<Byte>(2, 3), (rejoined as Outcome.Ok).value.readBytes().toList())
            assertEquals(2, fetches.get())
        } finally {
            repo.shutdown()
        }
    }

    @Test
    fun cancellingOneConsumerPreservesTheSharedProducer() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val fetches = AtomicInteger(0)
        val repo = MediaRepository(
            tmp.newFolder("shared-consumers"),
            telegramFetcher = TelegramMediaFetcher { _, _, path, _, _ ->
                fetches.incrementAndGet()
                started.complete(Unit)
                finish.await()
                File(path).writeBytes(byteArrayOf(1, 2, 3))
                Outcome.Ok(path)
            })
        try {
            val first = async { repo.ensureIndexedMedia(PeerId(42), 1, "photo:shared") }
            started.await()
            val second = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                repo.ensureIndexedMedia(
                    PeerId(42),
                    1,
                    "photo:shared",
                    priority = MediaPriority.VISIBLE
                )
            }
            first.cancel()
            first.join()
            finish.complete(Unit)
            assertTrue(withTimeout(2_000) { second.await() } is Outcome.Ok)
            assertEquals(1, fetches.get())
        } finally {
            repo.shutdown()
        }
    }

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun concurrentAvatarFetchSharesOneDownload() = runBlocking {
        val fetches = AtomicInteger(0)
        val repo = MediaRepository(
            cacheRoot = tmp.newFolder("cache"),
            telegramFetcher = TelegramMediaFetcher { _, _, destPath, kind, _ ->
                if (kind == MediaFetchKind.Display) fetches.incrementAndGet()
                delay(80)
                File(destPath).writeBytes(byteArrayOf(1, 2, 3, 4))
                Outcome.Ok(destPath)
            },
        )
        val first = async { repo.ensureLocalAvatar(PeerId(11), "photo:11") }
        val second = async { repo.ensureLocalAvatar(PeerId(11), "photo:11") }
        val a = first.await()
        val b = second.await()
        assertTrue(a is Outcome.Ok)
        assertTrue(b is Outcome.Ok)
        assertEquals(1, fetches.get())
        repo.shutdown()
    }

    @Test
    fun telegramDownloadPublishesGrowingProgressWithoutCachingPartial() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        lateinit var repo: MediaRepository
        repo = MediaRepository(
            cacheRoot = tmp.newFolder("cache"),
            telegramFetcher = TelegramMediaFetcher { _, _, destPath, _, _ ->
                File(destPath).writeBytes(ByteArray(1000))
                repo.onNativeProgress(destPath, 1000L)
                started.complete(Unit)
                proceed.await()
                FileOutputStream(destPath, true).use { it.write(ByteArray(1000)) }
                Outcome.Ok(destPath)
            },
        )
        val message = Message(
            id = MessageId(PeerId(7), 3),
            senderId = null,
            text = "notes.pdf",
            date = 0L,
            outgoing = false,
            mediaKind = "document",
            mediaCacheKey = "doc:progress",
            fileSize = 2000L,
        )
        val job = async { repo.ensureLocalMessageMedia(message) }
        started.await()
        withTimeout(1_000) {
            while (repo.progressBytes("doc:progress") < 1000L) delay(10)
        }
        assertNull(repo.cachedFile("doc:progress"))
        proceed.complete(Unit)
        val result = job.await()
        assertTrue(result is Outcome.Ok)
        assertEquals(2000L, (result as Outcome.Ok).value.length())
        assertEquals(0L, repo.progressBytes("doc:progress"))
        assertEquals(2000L, repo.cachedFile("doc:progress")!!.length())
    }

    @Test
    fun cancelStopsInflightTelegramDownload() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val repo = MediaRepository(
            cacheRoot = tmp.newFolder("cache-cancel"),
            telegramFetcher = TelegramMediaFetcher { _, _, destPath, _, _ ->
                File(destPath).writeBytes(ByteArray(500))
                started.complete(Unit)
                delay(10_000)
                File(destPath).writeBytes(ByteArray(2000))
                Outcome.Ok(destPath)
            },
        )
        val message = Message(
            id = MessageId(PeerId(8), 4),
            senderId = null,
            text = "notes.pdf",
            date = 0L,
            outgoing = false,
            mediaKind = "document",
            mediaCacheKey = "doc:cancel",
            fileSize = 2000L,
        )
        val job = async { repo.ensureLocalMessageMedia(message) }
        started.await()
        repo.cancel("doc:cancel")
        val result = withTimeout(1_000) { job.await() }
        assertTrue(result is Outcome.Err)
        assertEquals("cancelled", (result as Outcome.Err).message)
        assertNull(repo.cachedFile("doc:cancel"))
        repo.shutdown()
    }

    @Test
    fun twoKeysDownloadConcurrently() = runBlocking {
        val active = AtomicInteger(0)
        val peak = AtomicInteger(0)
        val release = CompletableDeferred<Unit>()
        val repo = MediaRepository(
            cacheRoot = tmp.newFolder("cache-parallel"),
            telegramFetcher = TelegramMediaFetcher { _, _, destPath, _, _ ->
                val now = active.incrementAndGet()
                peak.updateAndGet { maxOf(it, now) }
                release.await()
                active.decrementAndGet()
                File(destPath).writeBytes(byteArrayOf(1))
                Outcome.Ok(destPath)
            },
        )
        val a = async {
            repo.ensureIndexedMedia(PeerId(1), 0, "photo:1")
        }
        val b = async {
            repo.ensureIndexedMedia(PeerId(2), 0, "photo:2")
        }
        withTimeout(1_000) {
            while (peak.get() < 2) delay(10)
        }
        release.complete(Unit)
        assertTrue(a.await() is Outcome.Ok)
        assertTrue(b.await() is Outcome.Ok)
        assertEquals(2, peak.get())
        repo.shutdown()
    }

    @Test
    fun manyDownloadsCompleteWithoutExceedingWorkers(): Unit = runBlocking {
        val active = AtomicInteger(0)
        val peak = AtomicInteger(0)
        val repo = MediaRepository(
            cacheRoot = tmp.newFolder("cache"),
            telegramFetcher = TelegramMediaFetcher { _, _, destPath, _, _ ->
                val now = active.incrementAndGet()
                peak.updateAndGet { maxOf(it, now) }
                delay(20)
                active.decrementAndGet()
                File(destPath).writeBytes(byteArrayOf(1))
                Outcome.Ok(destPath)
            },
            maxConcurrentTelegram = 5,
        )
        val jobs = (1L..24L).map { id ->
            async {
                repo.ensureIndexedMedia(PeerId(id), 0, "photo:$id", priority = MediaPriority.IDLE)
            }
        }
        val results = withTimeout(5_000) { jobs.map { it.await() } }
        assertTrue(results.all { it is Outcome.Ok })
        assertTrue("peak=${peak.get()}", peak.get() in 1..5)
        repo.shutdown()
    }
}
