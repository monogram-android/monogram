package org.monogram.core.models

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class FolderPeerSetTest {
    @Test
    fun peerSetLookupsMatchSmallAndLargeLists() {
        val included = (1L..12L).map(::PeerId)
        val pinned = listOf(PeerId(2L), PeerId(4L))
        val excluded = (100L..110L).map(::PeerId)
        val folder =
            Folder(
                id = 5,
                title = "Work",
                chatIds = included,
                pinnedChatIds = pinned,
                excludeChatIds = excluded,
            )

        assertTrue(folder.includesChatId(PeerId(12L)))
        assertFalse(folder.includesChatId(PeerId(99L)))
        assertTrue(folder.isPinnedChatId(PeerId(4L)))
        assertFalse(folder.isPinnedChatId(PeerId(3L)))
        assertTrue(folder.excludesChatId(PeerId(105L)))
        assertFalse(folder.excludesChatId(PeerId(12L)))
        assertSame(folder.chatIdSet, folder.chatIdSet)
        assertEquals(included.toSet(), folder.chatIdSet)
        assertEquals(pinned.toSet(), folder.pinnedChatIdSet)
        assertEquals(excluded.toSet(), folder.excludeChatIdSet)
        assertTrue(folder.contains(Chat(PeerId(12L), "Peer 12")))
        assertFalse(folder.contains(Chat(PeerId(105L), "Peer 105")))
    }

    @Test
    fun dataClassEqualityIgnoresLazyPeerSets() {
        val first = Folder(id = 1, title = "Team", chatIds = listOf(PeerId(1), PeerId(2), PeerId(3), PeerId(4), PeerId(5)))
        val second = Folder(id = 1, title = "Team", chatIds = listOf(PeerId(1), PeerId(2), PeerId(3), PeerId(4), PeerId(5)))
        first.includesChatId(PeerId(5))
        assertEquals(first, second)
        assertEquals(first.hashCode(), second.hashCode())
    }
}
