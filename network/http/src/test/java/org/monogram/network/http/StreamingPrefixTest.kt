package org.monogram.network.http

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.monogram.core.common.Outcome
import org.monogram.core.models.Message
import org.monogram.core.models.MessageId
import org.monogram.core.models.PeerId
import java.io.File

class StreamingPrefixTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun video() =
        Message(
            MessageId(PeerId(3), 9),
            null,
            null,
            1,
            outgoing = false,
            mediaKind = "video",
            mediaCacheKey = "video:9",
            supportsStreaming = true,
            fileSize = 20L * 1024 * 1024,
        )

    @Test
    fun lookaheadRefillsUpToFourPartsWithinTheRequestedRange() {
        val part = MediaRepository.STREAM_PART
        assertEquals(listOf(part, 2 * part, 3 * part, 4 * part), streamLookaheadOffsets(0, 9 * part))
        assertEquals(listOf(2 * part, 3 * part, 4 * part, 5 * part), streamLookaheadOffsets(part, 9 * part))
        assertEquals(emptyList<Long>(), streamLookaheadOffsets(part, 2 * part))
        assertEquals(listOf(2 * part), streamLookaheadOffsets(part, 2 * part + 1))
        val finalAligned = Long.MAX_VALUE / part * part
        assertEquals(listOf(finalAligned), streamLookaheadOffsets(finalAligned - part, Long.MAX_VALUE))
    }

    @Test
    fun largeLookaheadLeavesAdmissionForForegroundAndCancelsQueuedParts() =
        runBlocking {
            val root = tmp.newFolder()
            val part = MediaRepository.STREAM_PART
            val firstStarted = CompletableDeferred<Unit>()
            val foregroundStarted = CompletableDeferred<Unit>()
            val releaseForeground = CompletableDeferred<Unit>()
            val offsets = java.util.concurrent.ConcurrentLinkedQueue<Long>()
            val repository = MediaRepository(
                root,
                maxConcurrentTelegram = 2,
                telegramFetcher = TelegramMediaFetcher { _, _, dest, _, _ ->
                    foregroundStarted.complete(Unit)
                    releaseForeground.await()
                    File(dest).writeBytes(byteArrayOf(1))
                    Outcome.Ok(dest)
                },
                telegramChunkFetcher = TelegramChunkFetcher { _, _, dest, offset ->
                    offsets.add(offset)
                    java.io.RandomAccessFile(dest, "rw").use { it.setLength(part) }
                    if (offset == part) {
                        firstStarted.complete(Unit)
                        awaitCancellation()
                    }
                    Outcome.Ok(dest)
                },
            )
            val message = video()
            try {
                withTimeout(5_000) {
                    val first = async(start = CoroutineStart.UNDISPATCHED) { repository.prefetchPlaybackPart(message, part) }
                    firstStarted.await()
                    val queued = (2L..4L).map { index ->
                        async(start = CoroutineStart.UNDISPATCHED) { repository.prefetchPlaybackPart(message, index * part) }
                    }
                    val foreground = async {
                        repository.ensureLocalMessageMedia(message.copy(mediaCacheKey = "visible"), MediaPriority.VISIBLE)
                    }
                    foregroundStarted.await()
                    assertEquals(listOf(part), offsets.toList())
                    queued.forEach { it.cancelAndJoin() }
                    first.cancelAndJoin()
                    assertTrue(repository.prefetchPlaybackPart(message, 5 * part) is Outcome.Ok)
                    assertEquals(listOf(part, 5 * part), offsets.toList())
                    assertTrue(!streamPrefixPart(root, checkNotNull(streamMediaKey(message)), part).exists())
                    assertTrue(root.listFiles().orEmpty().none { it.name.startsWith("stream-") && it.extension == "part" })
                    releaseForeground.complete(Unit)
                    assertTrue(foreground.await() is Outcome.Ok)
                }
            } finally {
                repository.shutdown()
            }
        }

    @Test
    fun speculativePrefixWaitsForAdmissionAndYieldsToVisibleFullMedia() =
        runBlocking {
            val blockerStarted = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val order = java.util.concurrent.ConcurrentLinkedQueue<String>()
            val repository =
                MediaRepository(
                    tmp.newFolder(),
                    maxConcurrentTelegram = 1,
                    telegramFetcher =
                        TelegramMediaFetcher { _, id, dest, _, _ ->
                            if (id == 1) {
                                blockerStarted.complete(Unit)
                                release.await()
                            } else {
                                order.add("visible")
                            }
                            File(dest).writeBytes(byteArrayOf(1))
                            Outcome.Ok(dest)
                        },
                    telegramChunkFetcher =
                        TelegramChunkFetcher { _, _, dest, _ ->
                            order.add("prefix")
                            File(dest).writeBytes(byteArrayOf(1))
                            Outcome.Ok(dest)
                        },
                )
            val prefix = video().copy(fileSize = 1L)
            val blocker = prefix.copy(id = MessageId(PeerId(3), 1), mediaCacheKey = "video:1")
            val visible = prefix.copy(id = MessageId(PeerId(3), 2), mediaCacheKey = "video:2")
            try {
                withTimeout(5_000) {
                    val active =
                        async { repository.ensureLocalMessageMedia(blocker, MediaPriority.DEFAULT) }
                    blockerStarted.await()
                    val speculative =
                        async(start = CoroutineStart.UNDISPATCHED) {
                            repository.ensureStreamingPrefix(prefix, MediaPriority.VISIBLE)
                        }
                    val duplicate =
                        async(start = CoroutineStart.UNDISPATCHED) {
                            repository.ensureStreamingPrefix(prefix, MediaPriority.DEFAULT)
                        }
                    val foreground =
                        async(start = CoroutineStart.UNDISPATCHED) {
                            repository.ensureLocalMessageMedia(visible, MediaPriority.VISIBLE)
                        }
                    assertTrue(order.isEmpty())
                    release.complete(Unit)
                    assertTrue(active.await() is Outcome.Ok)
                    assertTrue(foreground.await() is Outcome.Ok)
                    val result = speculative.await()
                    assertTrue(result is Outcome.Ok)
                    assertEquals(result, duplicate.await())
                    assertEquals(listOf("visible", "prefix"), order.toList())
                }
            } finally {
                release.complete(Unit)
                repository.shutdown()
            }
        }

    @Test
    fun metadataOutsidePrefixUsesRangesWithinTheAdditionalBudget() =
        runBlocking {
            val part = MediaRepository.STREAM_PART
            val metadataOffset = 16L + 4L * 1024 * 1024
            val headers =
                mapOf(
                    0L to
                            java.nio.ByteBuffer
                                .allocate(16)
                                .putInt(16)
                                .putInt(0x66747970)
                                .array(),
                    16L to
                            java.nio.ByteBuffer
                                .allocate(8)
                                .putInt(4 * 1024 * 1024)
                                .putInt(0x6d646174)
                                .array(),
                    metadataOffset to
                            java.nio.ByteBuffer
                                .allocate(8)
                                .putInt(64)
                                .putInt(0x6d6f6f76)
                                .array(),
                )
            val offsets = java.util.concurrent.ConcurrentLinkedQueue<Long>()
            val root = tmp.newFolder()
            val repository =
                MediaRepository(
                    root,
                    telegramChunkFetcher =
                        TelegramChunkFetcher { _, _, dest, offset ->
                            offsets += offset
                            val bytes = ByteArray(part.toInt())
                            headers.forEach { (position, header) ->
                                if (position >= offset && position + header.size <= offset + part) {
                                    header.copyInto(bytes, (position - offset).toInt())
                                }
                            }
                            File(dest).writeBytes(bytes)
                            Outcome.Ok(dest)
                        },
                )
            try {
                val message = video()
                assertTrue(repository.ensureStreamingPrefix(message) is Outcome.Ok)
                val recorded = offsets.toList()
                assertEquals(5, recorded.size)
                assertEquals(setOf(0L, part, part * 2, part * 3), recorded.take(4).toSet())
                assertEquals(part * 8, recorded.last())
                val additional = offsets.count { it >= MediaRepository.STREAM_PREFIX_BYTES } * part
                assertTrue(additional <= 2L * 1024 * 1024)
                val metadata =
                    streamPrefixPart(root, checkNotNull(streamMediaKey(message)), part * 8)
                assertTrue(metadata.isFile)
                val calls = offsets.size
                assertTrue(repository.ensureStreamingPrefix(message) is Outcome.Ok)
                assertEquals(calls, offsets.size)
            } finally {
                repository.shutdown()
            }
        }

    @Test
    fun metadataSearchCannotFetchBeyondTwoMiBExtra() =
        runBlocking {
            val part = MediaRepository.STREAM_PART
            val offsets = java.util.concurrent.ConcurrentLinkedQueue<Long>()
            val repository =
                MediaRepository(
                    tmp.newFolder(),
                    telegramChunkFetcher =
                        TelegramChunkFetcher { _, _, dest, offset ->
                            offsets += offset
                            val bytes = ByteArray(part.toInt())
                            java.nio.ByteBuffer
                                .wrap(bytes)
                                .putInt(part.toInt())
                                .putInt(if (offset == 0L) 0x66747970 else 0x66726565)
                            File(dest).writeBytes(bytes)
                            Outcome.Ok(dest)
                        },
                )
            try {
                assertTrue(repository.ensureStreamingPrefix(video()) is Outcome.Ok)
                val recorded = offsets.toList()
                assertEquals(8, recorded.size)
                assertEquals(setOf(0L, part, part * 2, part * 3), recorded.take(4).toSet())
                assertEquals((4L..7L).map { it * part }, recorded.drop(4))
                assertEquals(
                    2L * 1024 * 1024,
                    offsets.count { it >= MediaRepository.STREAM_PREFIX_BYTES } * part,
                )
            } finally {
                repository.shutdown()
            }
        }

    @Test
    fun incompletePartIsNotPublished() =
        runBlocking {
            val root = tmp.newFolder()
            val repository =
                MediaRepository(
                    root,
                    telegramChunkFetcher =
                        TelegramChunkFetcher { _, _, dest, _ ->
                            File(dest).writeBytes(byteArrayOf(1, 2, 3))
                            Outcome.Ok(dest)
                        },
                )
            try {
                assertTrue(repository.ensureStreamingPrefix(video()) is Outcome.Err)
                assertTrue(
                    !streamPrefixPart(
                        root,
                        checkNotNull(streamMediaKey(video())),
                        0
                    ).exists()
                )
                assertTrue(root.listFiles().orEmpty().none { it.extension == "part" })
            } finally {
                repository.shutdown()
            }
        }

    @Test
    fun cancellationRemovesTemporaryPart() =
        runBlocking {
            val root = tmp.newFolder()
            val repository =
                MediaRepository(
                    root,
                    telegramChunkFetcher =
                        TelegramChunkFetcher { _, _, dest, _ ->
                            File(dest).writeBytes(byteArrayOf(1))
                            throw CancellationException("cancelled")
                        },
                )
            try {
                var cancelled = false
                try {
                    repository.ensureStreamingPrefix(video())
                } catch (_: CancellationException) {
                    cancelled = true
                }
                assertTrue(cancelled)
                assertTrue(root.listFiles().orEmpty().none { it.extension == "part" })
            } finally {
                repository.shutdown()
            }
        }

    @Test
    fun compactPartMustContainTheWholeRequestedRange() {
        val offset = MediaRepository.STREAM_PART
        val file = tmp.newFile()
        java.io.RandomAccessFile(file, "rw").use { it.setLength(7) }
        assertEquals(null, reusableStreamPrefix(file, offset, offset + MediaRepository.STREAM_PART))
        assertEquals(file, reusableStreamPrefix(file, offset, offset + 7))
    }

    @Test
    fun collidingStringHashesHaveDifferentPartFiles() {
        assertEquals("Aa".hashCode(), "BB".hashCode())
        assertTrue(streamPrefixPart(tmp.root, "Aa", 0) != streamPrefixPart(tmp.root, "BB", 0))
    }

    @Test
    fun prefixChunksFetchInParallelWithinPipelineBound() =
        runBlocking {
            val part = MediaRepository.STREAM_PART
            val active = java.util.concurrent.atomic.AtomicInteger(0)
            val maxActive = java.util.concurrent.atomic.AtomicInteger(0)
            val twoConcurrent = CompletableDeferred<Unit>()
            val releaseFirstBatch = CompletableDeferred<Unit>()
            val repository =
                MediaRepository(
                    tmp.newFolder(),
                    maxConcurrentTelegram = 4,
                    telegramChunkFetcher =
                        TelegramChunkFetcher { _, _, dest, _ ->
                            val nowActive = active.incrementAndGet()
                            maxActive.accumulateAndGet(nowActive) { a, b -> maxOf(a, b) }
                            if (nowActive >= 2) twoConcurrent.complete(Unit)
                            try {
                                releaseFirstBatch.await()
                                File(dest).writeBytes(ByteArray(part.toInt()))
                                Outcome.Ok(dest)
                            } finally {
                                active.decrementAndGet()
                            }
                        },
                )
            try {
                withTimeout(5_000) {
                    val result = async { repository.ensureStreamingPrefix(video()) }
                    twoConcurrent.await()
                    assertEquals(MediaRepository.MAX_LARGE_PIPELINES, maxActive.get())
                    releaseFirstBatch.complete(Unit)
                    assertTrue(result.await() is Outcome.Ok)
                }
            } finally {
                releaseFirstBatch.complete(Unit)
                repository.shutdown()
            }
        }

    @Test
    fun prefixFetchesPartsInsteadOfTheWholeFile() =
        runBlocking {
            val offsets = java.util.concurrent.ConcurrentLinkedQueue<Long>()
            val cacheRoot = tmp.newFolder()
            var fullCalls = 0
            val repository =
                MediaRepository(
                    cacheRoot = cacheRoot,
                    telegramFetcher =
                        TelegramMediaFetcher { _, _, _, _, _ ->
                            fullCalls += 1
                            Outcome.Err("full file")
                        },
                    telegramChunkFetcher =
                        TelegramChunkFetcher { _, _, dest, offset ->
                            offsets += offset
                            val file = File(dest)
                            java.io.RandomAccessFile(file, "rw").use { part ->
                                part.setLength(0)
                                part.write(ByteArray(MediaRepository.STREAM_PART.toInt()))
                            }
                            Outcome.Ok(dest)
                        },
                )
            val message =
                Message(
                    MessageId(PeerId(3), 9),
                    null,
                    null,
                    1,
                    outgoing = false,
                    mediaKind = "video",
                    mediaCacheKey = "video:9",
                    supportsStreaming = true,
                    fileSize = 20L * 1024 * 1024,
                )
            try {
                val result = repository.ensureStreamingPrefix(message, MediaPriority.VISIBLE)
                assertTrue(result is Outcome.Ok)
                val recorded = offsets.toList()
                assertEquals(4, recorded.size)
                assertEquals(
                    setOf(
                        0L,
                        MediaRepository.STREAM_PART,
                        MediaRepository.STREAM_PART * 2,
                        MediaRepository.STREAM_PART * 3,
                    ),
                    recorded.toSet(),
                )
                assertTrue(offsets.all { it < MediaRepository.STREAM_PREFIX_BYTES })
                assertEquals(0, fullCalls)
                val prefix = streamPrefixPart(cacheRoot, checkNotNull(streamMediaKey(message)), 0L)
                assertTrue(prefix.isFile)
                assertEquals(prefix, reusableStreamPrefix(prefix))
                assertEquals(null, reusableStreamPrefix(File(prefix.parentFile, "missing.prefix")))
                assertTrue(repository.clearChatCache(message.id.chatId.value) > 0)
                assertTrue(!prefix.exists())
            } finally {
                repository.shutdown()
            }
        }
}
