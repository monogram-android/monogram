package org.monogram.push

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.monogram.core.common.push.NotificationLedger
import org.monogram.core.models.Chat
import org.monogram.core.models.PeerId

class NotificationDropFastPathTest {
    @Test
    fun untrackedReadPersistsCursorWithoutRepainting() {
        var writes = 0
        var saved: NotificationLedger? = null
        val result =
            planDropMessages(
                hasActivePost = false,
                activeMessageIds = emptySet(),
                dropIds = emptySet(),
                upTo = 500,
                topicId = null,
                readLedger = { NotificationLedger(clearedThrough = 100) },
                saveLedger = { writes++; saved = it },
            )

        assertFalse(result.mutate)
        assertFalse(result.hasRemainingState)
        assertEquals(1, writes)
        val restored = NotificationLedger.decode(saved?.encode())
        assertFalse(restored.accepts(500))
        assertTrue(restored.accepts(501))
    }

    @Test
    fun deletionBeforeDeliveryPersistsTombstoneWithoutRepainting() {
        var writes = 0
        var saved: NotificationLedger? = null
        val existing = NotificationLedger(pending = mapOf(10 to null))
        val result =
            planDropMessages(
                hasActivePost = false,
                activeMessageIds = emptySet(),
                dropIds = setOf(5),
                upTo = null,
                topicId = null,
                readLedger = { existing },
                saveLedger = { writes++; saved = it },
            )

        assertFalse(result.mutate)
        assertTrue(result.hasRemainingState)
        assertEquals(1, writes)
        val restored = NotificationLedger.decode(saved?.encode())
        assertFalse(restored.accepts(5))
        assertTrue(restored.accepts(6))
        assertEquals(existing.pending, restored.pending)
    }

    @Test
    fun repeatedTombstonesDoNotCommitAgain() {
        val existing = NotificationLedger(clearedThrough = 100, deleted = setOf(200))
        val result = planDropMessages(
            hasActivePost = false,
            activeMessageIds = emptySet(),
            dropIds = setOf(200),
            upTo = 100,
            topicId = null,
            readLedger = { existing },
            saveLedger = { error("unchanged tombstones should not be written") },
        )
        assertFalse(result.mutate)
        assertEquals(existing, result.ledger)
    }

    @Test
    fun trackedPendingOrActiveNotificationPersistsRetainedLedgerForProcessDeath() {
        var saved: NotificationLedger? = null
        val initial = NotificationLedger().append(1, null).append(2, null)
        val result =
            planDropMessages(
                hasActivePost = true,
                activeMessageIds = setOf(1, 2),
                dropIds = emptySet(),
                upTo = 1,
                topicId = null,
                readLedger = { initial },
                saveLedger = { saved = it },
            )

        assertTrue(result.mutate)
        assertTrue(result.hasRemainingState)
        assertEquals(setOf(2), saved?.pending?.keys)
        assertEquals(1, saved?.clearedThrough)
    }

    @Test
    fun visibleChatCancellationPrecheckRequiresTrackedOrPendingNotification() {
        assertFalse(shouldDispatchNotificationDrop(emptySet(), chatId = 42L, hasPendingPost = false))
        assertFalse(shouldDispatchNotificationDrop(emptySet(), chatId = null, hasPendingPost = false))
        assertTrue(shouldDispatchNotificationDrop(setOf(42L), chatId = 42L, hasPendingPost = false))
        assertTrue(shouldDispatchNotificationDrop(emptySet(), chatId = 42L, hasPendingPost = true))
        assertTrue(shouldDispatchNotificationDrop(setOf(42L), chatId = null, hasPendingPost = false))
    }

    @Test
    fun knownChatCacheEvictsLeastRecentlyUsedEntriesAtCapacity() {
        val cache = KnownChatCache(maxEntries = 3)
        val photos =
            cache.putAllAndPhotoKeys(
                listOf(
                    Chat(PeerId(1L), "One", photoCacheKey = "k1"),
                    Chat(PeerId(2L), "Two", photoCacheKey = "k2"),
                    Chat(PeerId(3L), "Three", photoCacheKey = "k3"),
                ),
            )
        assertEquals(3, cache.size())
        assertEquals(setOf(1L, 2L, 3L), photos.keys)

        // Touch chat 1 so chat 2 becomes least-recently-used.
        assertEquals("One", cache.get(1L)?.title)
        val afterEviction = cache.putAllAndPhotoKeys(listOf(Chat(PeerId(4L), "Four", photoCacheKey = "k4")))

        assertEquals(3, cache.size())
        assertNull(cache.get(2L))
        assertEquals(setOf(1L, 3L, 4L), afterEviction.keys)
    }
}
