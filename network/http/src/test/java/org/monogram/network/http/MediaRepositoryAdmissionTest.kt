package org.monogram.network.http

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.monogram.core.common.Outcome
import org.monogram.core.models.Message
import org.monogram.core.models.MessageId
import org.monogram.core.models.PeerId
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class MediaRepositoryAdmissionTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun prioritySelectsTheNativeDownloadProfile() {
        assertEquals(
            DownloadProfile.Thumb,
            MediaPriority.downloadProfile(MediaPriority.USER, MediaFetchKind.Thumb),
        )
        assertEquals(1, DownloadProfile.Thumb.requestsInFlight())
        assertEquals(
            DownloadProfile.User,
            MediaPriority.downloadProfile(MediaPriority.USER, MediaFetchKind.Full),
        )
        assertEquals(
            DownloadProfile.Visible,
            MediaPriority.downloadProfile(MediaPriority.VISIBLE, MediaFetchKind.Display),
        )
        assertEquals(
            DownloadProfile.Visible,
            MediaPriority.downloadProfile(MediaPriority.DISPLAY, MediaFetchKind.Full),
        )
        assertEquals(
            DownloadProfile.Background,
            MediaPriority.downloadProfile(MediaPriority.IDLE, MediaFetchKind.Full),
        )
        assertEquals(
            DownloadProfile.Ordinary,
            MediaPriority.downloadProfile(MediaPriority.DEFAULT, MediaFetchKind.Full),
        )
        assertEquals(8, DownloadProfile.User.requestsInFlight())
        assertEquals(4, DownloadProfile.Ordinary.requestsInFlight())
        assertFalse(isLargeDownload(null))
        assertFalse(isLargeDownload(19_999_999))
        assertTrue(isLargeDownload(20_000_000))
    }

    @Test
    fun cappedLargeDisplayDoesNotBlockThumbsOrSmallVisibleFiles() =
        runBlocking {
            val largeInFlight = AtomicInteger(0)
            val maxLarge = AtomicInteger(0)
            val thumbs = AtomicInteger(0)
            val release = CompletableDeferred<Unit>()
            val started = CompletableDeferred<Unit>()
            val repo =
                MediaRepository(
                    cacheRoot = tmp.newFolder("cache"),
                    httpClientFactory = { error("DC file parts must not use the HTTP queue") },
                    telegramFetcher =
                        TelegramMediaFetcher { _, messageId, destPath, kind, _ ->
                            if (messageId in 1..3 && kind != MediaFetchKind.Thumb) {
                                val now = largeInFlight.incrementAndGet()
                                maxLarge.updateAndGet { current -> maxOf(current, now) }
                                if (now == 2) started.complete(Unit)
                                release.await()
                                largeInFlight.decrementAndGet()
                            } else {
                                if (kind == MediaFetchKind.Thumb) thumbs.incrementAndGet()
                            }
                            File(destPath).writeBytes(byteArrayOf(1))
                            Outcome.Ok(destPath)
                        },
                )
            val chat = PeerId(4)
            try {
                withTimeout(5_000) {
                    val large =
                        (1..2).map { id ->
                            async {
                                repo.ensureLocalMessageMedia(
                                    photo(chat, id, "full-$id").copy(fileSize = 25_000_000),
                                    MediaPriority.IDLE,
                                )
                            }
                        }
                    started.await()
                    val queuedDisplay =
                        async(start = CoroutineStart.UNDISPATCHED) {
                            repo.ensureLocalMessageMedia(
                                photo(chat, 3, "full-3").copy(fileSize = 25_000_000),
                                MediaPriority.DISPLAY,
                            )
                        }
                    val thumbResults =
                        (4..5)
                            .map { id ->
                                async {
                                    repo.ensureLocalMessageThumb(
                                        photo(chat, id, "thumb-$id"),
                                        MediaPriority.THUMB
                                    )
                                }
                            }.awaitAll()
                    val small =
                        repo.ensureLocalMessageMedia(
                            photo(chat, 6, "small").copy(fileSize = 1_000),
                            MediaPriority.VISIBLE,
                        )
                    assertTrue(small is Outcome.Ok)
                    assertEquals(2, thumbs.get())
                    assertTrue(thumbResults.all { it is Outcome.Ok })
                    assertFalse(queuedDisplay.isCompleted)
                    release.complete(Unit)
                    assertTrue((large + queuedDisplay).awaitAll().all { it is Outcome.Ok })
                    assertTrue(maxLarge.get() <= MediaRepository.MAX_LARGE_PIPELINES)
                }
            } finally {
                release.complete(Unit)
                repo.shutdown()
            }
        }

    @Test
    fun premiumTierWakesFourLargeTransfersForOnlyItsOwnRepository() =
        runBlocking {
            val tiers = Channel<Pair<Boolean, CompletableDeferred<Unit>>>()
            val premium =
                flow {
                    for ((value, applied) in tiers) {
                        emit(value)
                        applied.complete(Unit)
                    }
                }
            val release = CompletableDeferred<Unit>()
            val freeStarts = Channel<Int>(Channel.UNLIMITED)
            val premiumStarts = Channel<Int>(Channel.UNLIMITED)

            fun fetcher(starts: Channel<Int>) =
                TelegramMediaFetcher { _, id, dest, _, _ ->
                    if (id <= 5) {
                        starts.send(id)
                        release.await()
                    }
                    File(dest).writeBytes(byteArrayOf(1))
                    Outcome.Ok(dest)
                }

            val freeRepo = MediaRepository(tmp.newFolder(), telegramFetcher = fetcher(freeStarts))
            val premiumRepo = MediaRepository(
                tmp.newFolder(),
                telegramFetcher = fetcher(premiumStarts),
                accountPremium = premium,
            )

            suspend fun applyTier(value: Boolean) {
                val applied = CompletableDeferred<Unit>()
                tiers.send(value to applied)
                applied.await()
            }

            try {
                withTimeout(5_000) {
                    val chat = PeerId(4)
                    val jobs =
                        listOf(freeRepo, premiumRepo).flatMap { repository ->
                            (1..5).map { id ->
                                async(start = CoroutineStart.UNDISPATCHED) {
                                    repository.ensureLocalMessageMedia(
                                        photo(chat, id, "large-$id").copy(fileSize = 25_000_000),
                                        MediaPriority.IDLE,
                                    )
                                }
                            }
                        }
                    repeat(2) {
                        freeStarts.receive()
                        premiumStarts.receive()
                    }
                    applyTier(true)
                    repeat(2) { premiumStarts.receive() }

                    // The full-worker pool still has room for small foreground work.
                    assertTrue(
                        premiumRepo.ensureLocalMessageMedia(
                            photo(chat, 6, "small").copy(fileSize = 1_000),
                            MediaPriority.VISIBLE,
                        ) is Outcome.Ok,
                    )
                    assertTrue(premiumStarts.tryReceive().isFailure)
                    assertTrue(freeStarts.tryReceive().isFailure)

                    applyTier(false)
                    release.complete(Unit)
                    assertTrue(jobs.awaitAll().all { it is Outcome.Ok })
                }
            } finally {
                release.complete(Unit)
                freeRepo.shutdown()
                premiumRepo.shutdown()
                tiers.close()
            }
        }

    private fun photo(
        chat: PeerId,
        id: Int,
        key: String,
    ) = Message(
        id = MessageId(chat, id),
        senderId = null,
        text = "",
        date = 0L,
        outgoing = false,
        mediaKind = "photo",
        mediaCacheKey = key,
    )
}
