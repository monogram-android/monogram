package org.monogram.network.http

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

class MediaRepositoryThumbTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun publishedThumbnailIsAccountedAndClearedByChat() =
        runBlocking {
            val repo = MediaRepository(cacheRoot = tmp.newFolder("notification-thumb"))
            val key = "notification:12:7:thumb"
            val file = repo.cacheThumbnail(key, byteArrayOf(1, 2, 3), 12L, "photo")

            assertTrue(file?.isFile == true)
            assertEquals(3L, repo.cacheByChat()[12L])
            assertEquals(3L, repo.cacheByKind()[FileCache.KIND_PHOTOS])
            assertEquals(3L, repo.clearChatCache(12L))
            assertNull(repo.cachedFile(key))
        }

    @Test
    fun ensureLocalMessageThumbAlwaysRequestsThumb() =
        runBlocking {
            var lastThumb: Boolean? = null
            val repo =
                MediaRepository(
                    cacheRoot = tmp.newFolder("cache"),
                    telegramFetcher =
                        TelegramMediaFetcher { _, _, destPath, kind, _ ->
                            lastThumb = kind == MediaFetchKind.Thumb
                            File(destPath).writeBytes(byteArrayOf(7, 7, 7))
                            Outcome.Ok(destPath)
                        },
                )
            val message =
                Message(
                    id = MessageId(PeerId(1), 9),
                    senderId = null,
                    text = null,
                    date = 0L,
                    outgoing = false,
                    mediaCacheKey = "doc:1:thumb",
                    thumbCacheKey = "doc:1:thumb",
                )
            val result = repo.ensureLocalMessageThumb(message)
            assertTrue(result is Outcome.Ok)
            assertEquals(true, lastThumb)
        }

    @Test
    fun documentWithoutDistinctThumbDoesNotHitNetwork() =
        runBlocking {
            var fetches = 0
            val repo =
                MediaRepository(
                    cacheRoot = tmp.newFolder("doc-thumb"),
                    telegramFetcher =
                        TelegramMediaFetcher { _, _, destPath, _, _ ->
                            fetches += 1
                            File(destPath).writeBytes(byteArrayOf(1))
                            Outcome.Ok(destPath)
                        },
                )
            val message =
                Message(
                    id = MessageId(PeerId(1), 9),
                    senderId = null,
                    text = "file.pdf",
                    date = 0L,
                    outgoing = false,
                    mediaKind = "document",
                    mediaCacheKey = "doc:5285428961101259905",
                )
            val result = repo.ensureLocalMessageThumb(message)
            assertTrue(result is Outcome.Err)
            assertEquals("no downloadable thumb", (result as Outcome.Err).message)
            assertEquals(0, fetches)
        }

    @Test
    fun ensureLocalMessageDisplayRequestsDisplayKind() =
        runBlocking {
            var lastKind: MediaFetchKind? = null
            var lastPriority: Int? = null
            val repo =
                MediaRepository(
                    cacheRoot = tmp.newFolder("cache-display"),
                    telegramFetcher =
                        TelegramMediaFetcher { _, _, destPath, kind, priority ->
                            lastKind = kind
                            lastPriority = priority
                            File(destPath).writeBytes(byteArrayOf(8, 8, 8))
                            Outcome.Ok(destPath)
                        },
                )
            val message =
                Message(
                    id = MessageId(PeerId(1), 9),
                    senderId = null,
                    text = null,
                    date = 0L,
                    outgoing = false,
                    mediaKind = "photo",
                    mediaCacheKey = "photo:9",
                    thumbCacheKey = "photo:9:thumb",
                )
            val result = repo.ensureLocalMessageDisplay(message)
            assertTrue(result is Outcome.Ok)
            assertEquals(MediaFetchKind.Display, lastKind)
            assertEquals(MediaPriority.DISPLAY, lastPriority)
            assertEquals("photo:9:display", legacyPhotoDisplayCacheKey("photo:9"))
            assertEquals("photo:9:display:v2", photoDisplayCacheKey("photo:9"))
            assertEquals(result, repo.ensureLocalMessageDisplay(message))
            assertEquals(
                (result as Outcome.Ok).value,
                repo.cachedFile(photoDisplayCacheKey("photo:9")),
            )
            assertNull(repo.cachedFile(legacyPhotoDisplayCacheKey("photo:9")))
            repo.shutdown()
        }

    @Test
    fun cachedMediaDoesNotFetchAdditionalData() =
        runBlocking {
            val root = tmp.newFolder("consolidated-cache-hit")
            val primed =
                MediaRepository(
                    cacheRoot = root,
                    telegramFetcher =
                        TelegramMediaFetcher { _, _, destPath, _, _ ->
                            File(destPath).writeBytes(byteArrayOf(1, 2, 3, 4))
                            Outcome.Ok(destPath)
                        },
                )
            var networkFetches = 0
            val failingRepo =
                MediaRepository(
                    cacheRoot = root,
                    telegramFetcher =
                        TelegramMediaFetcher { _, _, _, _, _ ->
                            networkFetches++
                            Outcome.Err("network")
                        },
                )

            val thumbMessage =
                Message(
                    id = MessageId(PeerId(4), 2),
                    senderId = null,
                    text = null,
                    date = 0L,
                    outgoing = false,
                    mediaCacheKey = "doc:4:thumb",
                    thumbCacheKey = "doc:4:thumb",
                )
            val fullMediaMessage =
                Message(
                    id = MessageId(PeerId(6), 3),
                    senderId = null,
                    text = "notes.pdf",
                    date = 0L,
                    outgoing = false,
                    mediaKind = "document",
                    mediaCacheKey = "doc:6",
                    fileSize = 4L,
                )
            val avatarPeer = PeerId(11)
            val avatarKey = "avatar:11"

            assertTrue(primed.ensureLocalMessageThumb(thumbMessage) is Outcome.Ok)
            assertTrue(primed.ensureLocalMessageMedia(fullMediaMessage) is Outcome.Ok)
            assertTrue(primed.ensureLocalAvatar(avatarPeer, avatarKey) is Outcome.Ok)
            withTimeout(1_000) {
                while (primed.cachedFile(avatarKey) == null) delay(10)
            }

            assertTrue(failingRepo.ensureLocalMessageThumb(thumbMessage) is Outcome.Ok)
            assertTrue(failingRepo.ensureLocalMessageMedia(fullMediaMessage) is Outcome.Ok)
            assertTrue(failingRepo.ensureLocalAvatar(avatarPeer, avatarKey) is Outcome.Ok)

            assertEquals(0, networkFetches)
            assertEquals(4L, failingRepo.cachedFile("doc:6")!!.length())
            assertTrue(
                failingRepo.cachedFile("avatar:11:small") != null ||
                    failingRepo.cachedAvatar(avatarPeer) != null,
            )
        }

    @Test
    fun listAvatarFetchesOnlyTheSmallRendition() =
        runBlocking {
            val requests = mutableListOf<MediaFetchKind>()
            val key = "avatar:42:2"
            val repo =
                MediaRepository(
                    cacheRoot = tmp.newFolder("list-avatar"),
                    telegramFetcher =
                        TelegramMediaFetcher { _, _, destPath, kind, _ ->
                            requests += kind
                            File(destPath).writeBytes(byteArrayOf(1))
                            Outcome.Ok(destPath)
                        },
                )
            try {
                assertTrue(repo.ensureSmallAvatar(PeerId(42), key) is Outcome.Ok)
                assertTrue(repo.cachedSmallAvatar(key)?.isFile == true)
                assertTrue(repo.ensureSmallAvatar(PeerId(42), key) is Outcome.Ok)
                assertEquals(listOf(MediaFetchKind.Display), requests)
                assertNull(repo.cachedFile(key))
            } finally {
                repo.shutdown()
            }
        }

    @Test
    fun listAvatarCachesMissingRenditionsButNotTransportFailures() =
        runBlocking {
            var calls = 0
            val repo =
                MediaRepository(
                    cacheRoot = tmp.newFolder("missing-list-avatar"),
                    telegramFetcher =
                        TelegramMediaFetcher { _, _, _, _, _ ->
                            calls++
                            if (calls == 1) Outcome.Err("connection closed") else Outcome.Err("no avatar")
                        },
                )
            try {
                val peer = PeerId(42)
                val key = "avatar:42:2"
                assertEquals("connection closed", (repo.ensureSmallAvatar(peer, key) as Outcome.Err).message)
                assertEquals("no avatar", (repo.ensureSmallAvatar(peer, key) as Outcome.Err).message)
                assertEquals("no avatar", (repo.ensureSmallAvatar(peer, key) as Outcome.Err).message)
                assertEquals(2, calls)
                assertEquals("no avatar", (repo.ensureSmallAvatar(peer, "avatar:42:3") as Outcome.Err).message)
                assertEquals(3, calls)
            } finally {
                repo.shutdown()
            }
        }

    @Test
    fun customEmojiNegativeCachesPermanentFailuresOnlyAndUserPriorityRetries() =
        runBlocking {
            var calls = 0
            var succeedOnNext = false
            val repo =
                MediaRepository(
                    cacheRoot = tmp.newFolder("emoji-negative-cache"),
                    customEmojiFetcher = { id, destPath, _ ->
                        calls++
                        when {
                            succeedOnNext -> {
                                File(destPath).writeBytes(byteArrayOf(1, 2, 3))
                                Outcome.Ok(destPath)
                            }
                            id == 10L && calls == 1 -> Outcome.Err("connection closed")
                            id == 10L -> Outcome.Err("requested custom emoji document missing")
                            else -> Outcome.Err("RPC 400: DOCUMENT_INVALID")
                        }
                    },
                )
            try {
                // Transient transport failure is not negative-cached.
                assertEquals("connection closed", (repo.ensureCustomEmoji(10L) as Outcome.Err).message)
                assertEquals(
                    "requested custom emoji document missing",
                    (repo.ensureCustomEmoji(10L) as Outcome.Err).message,
                )
                // Permanent failure is negative-cached for repeated default/scroll lookups.
                assertEquals(
                    "requested custom emoji document missing",
                    (repo.ensureCustomEmoji(10L) as Outcome.Err).message,
                )
                assertEquals(2, calls)

                // Separate document also negative-caches RPC DOCUMENT_INVALID.
                assertTrue(repo.ensureCustomEmoji(11L) is Outcome.Err)
                assertTrue(repo.ensureCustomEmoji(11L) is Outcome.Err)
                assertEquals(3, calls)

                // Explicit USER priority bypasses negative cache and clears it on success.
                succeedOnNext = true
                assertTrue(repo.ensureCustomEmoji(10L, MediaPriority.USER) is Outcome.Ok)
                assertEquals(4, calls)
                assertTrue(repo.ensureCustomEmoji(10L) is Outcome.Ok)
                assertEquals(4, calls)
            } finally {
                repo.shutdown()
            }
        }

    @Test
    fun visibleAvatarWithStaleCacheFetchesCurrentSmallBeforeIdleFull() =
        runBlocking {
            val peer = PeerId(42)
            val key = "avatar:42:2"
            val requests = Channel<Pair<MediaFetchKind, Int>>(Channel.UNLIMITED)
            val releaseFull = CompletableDeferred<Unit>()
            val root = tmp.newFolder("visible-avatar-refresh")
            val priming = MediaRepository(cacheRoot = root)
            priming.cacheThumbnail("avatar:42", byteArrayOf(1), peer.value, "photo")
            priming.shutdown()
            val offline = MediaRepository(cacheRoot = root)
            try {
                val cached =
                    offline.ensureLocalAvatar(peer, key, MediaPriority.VISIBLE) as Outcome.Ok
                assertTrue(cached.value.readBytes().contentEquals(byteArrayOf(1)))
            } finally {
                offline.shutdown()
            }

            val repo =
                MediaRepository(
                    cacheRoot = root,
                    telegramFetcher =
                        TelegramMediaFetcher { _, _, destPath, kind, priority ->
                            requests.send(kind to priority)
                            if (kind == MediaFetchKind.Full) releaseFull.await()
                            File(destPath).writeBytes(byteArrayOf(2))
                            Outcome.Ok(destPath)
                        },
                )
            try {
                val initial = repo.ensureLocalAvatar(peer, key, MediaPriority.VISIBLE) as Outcome.Ok
                assertTrue(initial.value.readBytes().contentEquals(byteArrayOf(1)))
                assertEquals(
                    MediaFetchKind.Display to MediaPriority.VISIBLE,
                    withTimeout(5_000) { requests.receive() },
                )
                assertEquals(
                    MediaFetchKind.Full to MediaPriority.IDLE,
                    withTimeout(5_000) { requests.receive() },
                )
                val current = repo.ensureLocalAvatar(peer, key, MediaPriority.VISIBLE) as Outcome.Ok
                assertEquals(repo.cachedFile(peerPhotoSmallCacheKey(key)), current.value)
            } finally {
                repo.shutdown()
                releaseFull.complete(Unit)
            }
        }

    @Test
    fun newAvatarKeyDownloadsWhileOldAliasIsLeased() =
        runBlocking {
            val peer = PeerId(42)
            val newBytes = byteArrayOf(9, 8, 7)
            val repo =
                MediaRepository(
                    cacheRoot = tmp.newFolder("leased-avatar-refresh"),
                    telegramFetcher =
                        TelegramMediaFetcher { _, _, destPath, _, _ ->
                            File(destPath).writeBytes(newBytes)
                            Outcome.Ok(destPath)
                        },
                )
            val oldBytes = byteArrayOf(1, 2, 3)
            repo.cacheThumbnail("avatar:42", oldBytes, peer.value, "photo")
            val lease = checkNotNull(repo.acquireCachedFile("avatar:42"))
            try {
                assertTrue(repo.ensureLocalAvatar(peer, "photo:new") is Outcome.Ok)
                withTimeout(5_000) {
                    while (repo.cachedFile("photo:new") == null) delay(10)
                }
                assertEquals(
                    newBytes.toList(),
                    checkNotNull(repo.cachedFile("photo:new")).readBytes().toList(),
                )
                assertEquals(oldBytes.toList(), lease.file.readBytes().toList())
            } finally {
                lease.close()
                repo.shutdown()
            }
        }

    @Test
    fun videoAvatarKeyDoesNotReuseStillJpeg() =
        runBlocking {
            val root = tmp.newFolder("avatar-video")
            val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0x00)
            val mp4 = byteArrayOf(0, 0, 0, 24, 0x66, 0x74, 0x79, 0x70, 1, 2, 3, 4)
            val primed =
                MediaRepository(
                    cacheRoot = root,
                    telegramFetcher =
                        TelegramMediaFetcher { _, _, destPath, _, _ ->
                            File(destPath).writeBytes(jpeg)
                            Outcome.Ok(destPath)
                        },
                )
            assertTrue(primed.ensureLocalAvatar(PeerId(11), "avatar:11") is Outcome.Ok)
            var fetches = 0
            val repo =
                MediaRepository(
                    cacheRoot = root,
                    telegramFetcher =
                        TelegramMediaFetcher { _, _, destPath, _, _ ->
                            fetches++
                            File(destPath).writeBytes(mp4)
                            Outcome.Ok(destPath)
                        },
                )
            val video = repo.ensureLocalAvatar(PeerId(11), "avatar:11:video")
            assertTrue(video is Outcome.Ok)
            assertEquals(1, fetches)
            assertEquals(mp4.toList(), (video as Outcome.Ok).value.readBytes().toList())
        }

    @Test
    fun avatarDownloadBumpsCacheGeneration() =
        runBlocking {
            val repo =
                MediaRepository(
                    cacheRoot = tmp.newFolder("gen"),
                    telegramFetcher =
                        TelegramMediaFetcher { _, _, destPath, _, _ ->
                            File(destPath).writeBytes(byteArrayOf(3, 3, 3))
                            Outcome.Ok(destPath)
                        },
                )
            assertEquals(0L, repo.cacheGeneration.value)
            assertTrue(repo.ensureLocalAvatar(PeerId(5), "avatar:5") is Outcome.Ok)
            assertTrue(repo.cacheGeneration.value > 0L)
        }

    @Test
    fun keyedCacheGenerationOnlyEmitsForObservedKey() =
        runBlocking {
            val repo =
                MediaRepository(
                    cacheRoot = tmp.newFolder("keyed-gen"),
                    telegramFetcher =
                        TelegramMediaFetcher { _, _, destPath, _, _ ->
                            File(destPath).writeBytes(byteArrayOf(3, 3, 3))
                            Outcome.Ok(destPath)
                        },
                )
            val observed = CompletableDeferred<Long>()
            val observer =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    repo.cacheGeneration("avatar:5").drop(1).collect { observed.complete(it) }
                }

            assertTrue(repo.ensureLocalAvatar(PeerId(6), "avatar:6") is Outcome.Ok)
            assertFalse(observed.isCompleted)

            assertTrue(repo.ensureLocalAvatar(PeerId(5), "avatar:5") is Outcome.Ok)
            assertTrue(withTimeout(1_000) { observed.await() } > 0L)
            observer.cancelAndJoin()
            repo.shutdown()
        }

    @Test
    fun keyedCacheGenerationObservesChangeBeforeInitialCollectorReturns() =
        runBlocking {
            val repo = MediaRepository(cacheRoot = tmp.newFolder("keyed-registration"))
            val initial = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val changed = CompletableDeferred<Long>()
            val observer =
                launch {
                    var first = true
                    repo.cacheGeneration("photo:observed").collect { version ->
                        if (first) {
                            first = false
                            initial.complete(Unit)
                            release.await()
                        } else {
                            changed.complete(version)
                        }
                    }
                }
            withTimeout(1_000) { initial.await() }
            assertTrue(repo.cacheThumbnail("photo:observed", byteArrayOf(1), 1L, "photo") != null)
            release.complete(Unit)
            assertTrue(withTimeout(1_000) { changed.await() } > 0L)
            observer.cancelAndJoin()
            repo.shutdown()
        }

    @Test
    fun keyedCacheGenerationTracksMultipleKeysAndClearForRemainingCollectors() =
        runBlocking {
            val repo = MediaRepository(cacheRoot = tmp.newFolder("keyed-multiple"))
            val first = Channel<Long>(Channel.UNLIMITED)
            val second = Channel<Long>(Channel.UNLIMITED)
            val observer1 =
                launch {
                    repo.cacheGeneration(listOf("first", "second")).collect { first.send(it) }
                }
            val observer2 = launch { repo.cacheGeneration("second").collect { second.send(it) } }
            withTimeout(1_000) {
                first.receive()
                second.receive()
            }
            observer1.cancelAndJoin()
            assertTrue(repo.cacheThumbnail("second", byteArrayOf(1), 1L, "photo") != null)
            assertTrue(withTimeout(1_000) { second.receive() } > 0L)
            repo.clearCache()
            assertTrue(withTimeout(1_000) { second.receive() } > 0L)
            observer2.cancelAndJoin()
            repo.shutdown()
        }

    @Test
    fun replacingAvatarAliasInvalidatesObservers() =
        runBlocking {
            val repo = MediaRepository(cacheRoot = tmp.newFolder("avatar-alias-update"))
            val peer = PeerId(8)
            assertTrue(repo.cacheThumbnail("photo:old", byteArrayOf(1), 8L, "photo") != null)
            assertTrue(repo.ensureLocalAvatar(peer, "photo:old") is Outcome.Ok)
            val versions = Channel<Long>(Channel.UNLIMITED)
            val observer = launch { repo.cacheGeneration("avatar:8").collect { versions.send(it) } }
            withTimeout(1_000) { versions.receive() }
            assertTrue(repo.cacheThumbnail("photo:new", byteArrayOf(2), 8L, "photo") != null)
            assertTrue(repo.ensureLocalAvatar(peer, "photo:new") is Outcome.Ok)
            assertTrue(withTimeout(1_000) { versions.receive() } > 0L)
            assertEquals(
                2,
                repo
                    .cachedAvatar(peer)
                    ?.readBytes()
                    ?.single()
                    ?.toInt(),
            )
            observer.cancelAndJoin()
            repo.shutdown()
        }

    @Test
    fun inlineThumbJpegSkipsFetcher() {
        var peeks = 0
        var fetches = 0
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())
        val repo =
            MediaRepository(
                cacheRoot = tmp.newFolder("inline-thumb"),
                telegramFetcher =
                    TelegramMediaFetcher { _, _, destPath, _, _ ->
                        fetches += 1
                        File(destPath).writeBytes(byteArrayOf(1))
                        Outcome.Ok(destPath)
                    },
                inlineThumbPeek =
                    TelegramInlineThumbPeek { _, _ ->
                        peeks += 1
                        jpeg
                    },
            )
        val message =
            Message(
                id = MessageId(PeerId(1), 9),
                senderId = null,
                text = null,
                date = 0L,
                outgoing = false,
                mediaKind = "photo",
                mediaCacheKey = "photo:1",
                thumbCacheKey = "photo:1:thumb",
            )
        assertTrue(repo.inlineThumbJpeg(message).contentEquals(jpeg))
        assertEquals(1, peeks)
        assertEquals(0, fetches)
        assertTrue(repo.inlineThumbJpeg(message).contentEquals(jpeg))
        assertEquals(1, peeks)
        repo.shutdown()
    }

    @Test
    fun clearCacheDropsInlineThumbnailMemory() {
        var backing: ByteArray? = byteArrayOf(1, 2, 3)
        val repo =
            MediaRepository(
                cacheRoot = tmp.newFolder("clear-inline-thumb"),
                inlineThumbPeek = TelegramInlineThumbPeek { _, _ -> backing },
            )
        val message =
            Message(
                id = MessageId(PeerId(1), 9),
                senderId = null,
                text = null,
                date = 0L,
                outgoing = false,
                mediaKind = "photo",
                mediaCacheKey = "photo:clear",
                thumbCacheKey = "photo:clear:thumb",
            )

        assertTrue(repo.inlineThumbJpeg(message)!!.contentEquals(byteArrayOf(1, 2, 3)))
        backing = null
        repo.clearCache()
        assertNull(repo.inlineThumbJpeg(message))
        repo.shutdown()
    }
}
