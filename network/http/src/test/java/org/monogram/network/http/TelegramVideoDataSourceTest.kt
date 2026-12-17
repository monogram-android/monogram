package org.monogram.network.http

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.monogram.core.common.Outcome
import org.monogram.core.common.WorkOwnership
import org.monogram.core.models.Message
import org.monogram.core.models.MessageId
import org.monogram.core.models.PeerId
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class TelegramVideoDataSourceTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val part = TelegramVideoDataSource.PART_SIZE

    private fun video() = Message(
        MessageId(PeerId(3), 9),
        null,
        null,
        1,
        outgoing = false,
        mediaKind = "video",
        mediaCacheKey = "video:9",
        fileSize = 2 * part,
    )

    @Test
    fun playbackReadDispatchesTheExpectedFullLookaheadWindow() {
        val requested = mutableListOf<Long>()
        val speculative = mutableListOf<Long>()
        val source = TelegramVideoDataSource.Factory(
            video().copy(fileSize = 9 * part),
            tmp.newFolder(),
            TelegramChunkFetcher { _, _, path, offset ->
                requested += offset
                java.io.RandomAccessFile(path, "rw").use { it.setLength(part) }
                Outcome.Ok(path)
            },
            prefetchPart = { speculative += it },
        ).createDataSource() as TelegramVideoDataSource
        try {
            assertEquals(9 * part, source.openRange(0, 9 * part))
            // The real refill path enters each callback undispatched before read returns.
            assertEquals(1, source.read(ByteArray(1), 0, 1))
            assertEquals(listOf(0L), requested)
            assertEquals(listOf(part, 2 * part, 3 * part, 4 * part), speculative)
        } finally {
            source.close()
        }
    }

    @Test
    fun demandPromotesQueuedLookaheadPastTheSpeculativeAdmissionLimit() = runBlocking {
        val root = tmp.newFolder()
        val blockerStarted = CompletableDeferred<Unit>()
        val offsets = CopyOnWriteArrayList<Long>()
        val message = video().copy(fileSize = 20L * 1024 * 1024)
        val blockerMessage = message.copy(id = MessageId(PeerId(3), 10), mediaCacheKey = "video:10")
        val repository = MediaRepository(
            root,
            maxConcurrentTelegram = 2,
            telegramChunkFetcher = TelegramChunkFetcher { _, id, path, offset ->
                if (id == 10) {
                    blockerStarted.complete(Unit)
                    awaitCancellation()
                }
                offsets += offset
                File(path).writeBytes(ByteArray(part.toInt()) { (offset / part + 1).toByte() })
                Outcome.Ok(path)
            },
        )
        val source = repository.createMessageDataSourceFactory(message).createDataSource() as TelegramVideoDataSource
        val blocker = async(start = CoroutineStart.UNDISPATCHED) { repository.prefetchPlaybackPart(blockerMessage, part) }
        val pool = Executors.newSingleThreadExecutor()
        try {
            withTimeout(5_000) { blockerStarted.await() }
            source.openRange(0, 2 * part)
            val first = ByteArray(part.toInt())
            assertEquals(first.size, source.read(first, 0, first.size))
            assertEquals(listOf(0L), offsets.toList())
            val second = ByteArray(1)
            val read = pool.submit<Int> { source.read(second, 0, 1) }
            assertEquals(1, read.get(5, TimeUnit.SECONDS).toInt())
            assertEquals(2.toByte(), second[0])
            assertEquals(listOf(0L, part), offsets.toList())
            assertTrue(blocker.isActive)
        } finally {
            source.close()
            blocker.cancelAndJoin()
            pool.shutdownNow()
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS))
            repository.shutdown()
        }
        assertTrue(root.listFiles().orEmpty().none { it.name.endsWith(".part") })
    }

    @Test
    fun demandJoinsAnActiveLookaheadWithoutFetchingThePartTwice() = runBlocking {
        val root = tmp.newFolder()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val offsets = CopyOnWriteArrayList<Long>()
        val message = video()
        val repository = MediaRepository(root, telegramChunkFetcher = TelegramChunkFetcher { _, _, path, offset ->
            offsets += offset
            if (offset == part) {
                started.complete(Unit)
                release.await()
            }
            File(path).writeBytes(ByteArray(part.toInt()) { (offset / part + 1).toByte() })
            Outcome.Ok(path)
        })
        val source = repository.createMessageDataSourceFactory(message).createDataSource() as TelegramVideoDataSource
        val pool = Executors.newSingleThreadExecutor()
        try {
            source.openRange(0, 2 * part)
            val first = ByteArray(part.toInt())
            assertEquals(first.size, source.read(first, 0, first.size))
            withTimeout(5_000) { started.await() }
            val second = ByteArray(1)
            val read = pool.submit<Int> { source.read(second, 0, 1) }
            awaitForegroundConsumer(message)
            assertEquals(listOf(0L, part), offsets.toList())
            release.complete(Unit)
            assertEquals(1, read.get(5, TimeUnit.SECONDS).toInt())
            assertEquals(2.toByte(), second[0])
            assertEquals(listOf(0L, part), offsets.toList())
        } finally {
            release.complete(Unit)
            source.close()
            pool.shutdownNow()
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS))
            repository.shutdown()
        }
    }

    @Test
    fun closeCancelsForegroundAndLookaheadConsumersOfTheSamePart() = runBlocking {
        val root = tmp.newFolder()
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val offsets = CopyOnWriteArrayList<Long>()
        val message = video()
        val repository = MediaRepository(root, telegramChunkFetcher = TelegramChunkFetcher { _, _, path, offset ->
            offsets += offset
            if (offset == part) {
                started.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    cancelled.complete(Unit)
                }
            }
            File(path).writeBytes(ByteArray(part.toInt()))
            Outcome.Ok(path)
        })
        val source = repository.createMessageDataSourceFactory(message).createDataSource() as TelegramVideoDataSource
        val pool = Executors.newSingleThreadExecutor()
        try {
            source.openRange(0, 2 * part)
            val first = ByteArray(part.toInt())
            assertEquals(first.size, source.read(first, 0, first.size))
            withTimeout(5_000) { started.await() }
            val read = pool.submit<Int> { source.read(ByteArray(1), 0, 1) }
            awaitForegroundConsumer(message)
            source.close()
            withTimeout(5_000) { cancelled.await() }
            val error = org.junit.Assert.assertThrows(java.util.concurrent.ExecutionException::class.java) {
                read.get(5, TimeUnit.SECONDS)
            }
            assertTrue(error.cause is kotlinx.coroutines.CancellationException)
            assertEquals(listOf(0L, part), offsets.toList())
        } finally {
            source.close()
            pool.shutdownNow()
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS))
            repository.shutdown()
        }
        assertTrue(root.listFiles().orEmpty().none { it.name.endsWith(".part") })
    }

    private suspend fun awaitForegroundConsumer(message: Message) {
        val key = "media:${streamPartKey(checkNotNull(streamMediaKey(message)), part)}"
        withTimeout(5_000) {
            while (WorkOwnership.state(key)?.let { it.consumers == 2 && it.priority == MediaPriority.DISPLAY } != true) {
                delay(10)
            }
        }
    }

    @Test
    fun demandReadDoesNotWaitForSpeculativeWorkOrItsCancellationCleanup() = runBlocking {
        val root = tmp.newFolder()
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val finishCleanup = CompletableDeferred<Unit>()
        val cleaned = CompletableDeferred<Unit>()
        val offsets = CopyOnWriteArrayList<Long>()
        val source = TelegramVideoDataSource.Factory(
            video(),
            root,
            TelegramChunkFetcher { _, _, path, offset ->
                offsets += offset
                File(path).writeBytes(ByteArray(part.toInt()) { (offset / part + 1).toByte() })
                Outcome.Ok(path)
            },
            prefetchPart = { offset ->
                assertEquals(part, offset)
                started.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    cancelled.complete(Unit)
                    withContext(NonCancellable) { finishCleanup.await() }
                    cleaned.complete(Unit)
                }
            },
        ).createDataSource() as TelegramVideoDataSource
        val pool = Executors.newSingleThreadExecutor()
        try {
            assertEquals(2 * part, source.openRange(0, 2 * part))
            val first = ByteArray(part.toInt())
            assertEquals(first.size, source.read(first, 0, first.size))
            withTimeout(5_000) { started.await() }
            val second = ByteArray(1)
            val read = pool.submit<Int> { source.read(second, 0, 1) }
            assertEquals(1, read.get(5, TimeUnit.SECONDS).toInt())
            assertEquals(2.toByte(), second[0])
            assertEquals(listOf(0L, part), offsets.toList())
            withTimeout(5_000) { cancelled.await() }
            assertTrue(!cleaned.isCompleted)
        } finally {
            finishCleanup.complete(Unit)
            source.close()
            pool.shutdownNow()
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS))
            withTimeout(5_000) { cleaned.await() }
        }
        assertTrue(root.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun demandReadReusesACompletedLookaheadPart() {
        val root = tmp.newFolder()
        val cache = FileCache(root)
        val message = video()
        val offsets = mutableListOf<Long>()
        val source = TelegramVideoDataSource.Factory(
            message,
            root,
            TelegramChunkFetcher { _, _, path, offset ->
                offsets += offset
                File(path).writeBytes(ByteArray(part.toInt()) { 1 })
                Outcome.Ok(path)
            },
            cache,
            prefetchPart = { offset ->
                cache.put(
                    streamPartKey(checkNotNull(streamMediaKey(message)), offset),
                    ByteArray(part.toInt()) { 2 },
                )
            },
        ).createDataSource() as TelegramVideoDataSource
        try {
            source.openRange(0, 2 * part)
            val first = ByteArray(part.toInt())
            assertEquals(first.size, source.read(first, 0, first.size))
            val second = ByteArray(1)
            assertEquals(1, source.read(second, 0, 1))
            assertEquals(2.toByte(), second[0])
            assertEquals(listOf(0L), offsets)
        } finally {
            source.close()
        }
        assertEquals(0L, cache.accounting().protectedBytes)
        assertTrue(root.listFiles().orEmpty().none { it.name.endsWith(".part") })
    }
}
