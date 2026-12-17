package org.monogram.root

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.monogram.core.models.Chat
import org.monogram.core.models.PeerId

class PeerStatusDeduplicationTest {
    @Test
    fun skipsUnchangedAndActiveDialogOwnedStatusWrites() {
        val tracker = PeerStatusUpdateTracker(maxEntries = 4)

        assertTrue(tracker.recordPeerStatus(10L, "online", null, handledByActiveDialog = false))
        assertFalse(tracker.recordPeerStatus(10L, "online", null, handledByActiveDialog = false))

        // Active dialog handles persistence itself, while tracker remembers the latest value.
        assertFalse(tracker.recordPeerStatus(10L, "offline", 1_700L, handledByActiveDialog = true))
        assertFalse(tracker.recordPeerStatus(10L, "offline", 1_700L, handledByActiveDialog = false))

        assertTrue(tracker.recordPeerStatus(10L, "offline", 1_800L, handledByActiveDialog = false))
    }

    @Test
    fun seedsNonNullStatusesFromChatsChangedAndDeduplicatesEmojiStatus() {
        val tracker = PeerStatusUpdateTracker(maxEntries = 4)
        tracker.seedFromChats(
            listOf(
                Chat(
                    id = PeerId(20L),
                    title = "Ada",
                    peerStatus = "recently",
                    peerStatusAt = null,
                    emojiStatusDocumentId = 99L,
                ),
            ),
        )

        assertFalse(tracker.recordPeerStatus(20L, "recently", null, handledByActiveDialog = false))
        assertFalse(tracker.recordPeerEmojiStatus(20L, 99L, handledByActiveDialog = false))

        assertFalse(tracker.recordPeerEmojiStatus(20L, 100L, handledByActiveDialog = true))
        assertFalse(tracker.recordPeerEmojiStatus(20L, 100L, handledByActiveDialog = false))
        assertTrue(tracker.recordPeerEmojiStatus(20L, null, handledByActiveDialog = false))
    }
}
