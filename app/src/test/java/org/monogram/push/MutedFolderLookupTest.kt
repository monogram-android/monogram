package org.monogram.push

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.monogram.core.models.ARCHIVE_FOLDER_ID
import org.monogram.core.models.Folder
import org.monogram.core.models.PeerId

class MutedFolderLookupTest {
    @Test
    fun explicitMutedMembershipNeedsNoChatMetadata() {
        val peer = PeerId(7)
        val included = Folder(id = 1, title = "Muted", chatIds = listOf(peer))
        assertTrue(explicitlyMutedFolderMember(peer, listOf(included), setOf(1)))
        assertFalse(explicitlyMutedFolderMember(peer, listOf(included), emptySet()))
        assertFalse(explicitlyMutedFolderMember(peer, listOf(included.copy(excludeChatIds = listOf(peer))), setOf(1)))
        assertFalse(explicitlyMutedFolderMember(peer, listOf(included.copy(chatIds = emptyList(), includeGroups = true)), setOf(1)))
        assertFalse(explicitlyMutedFolderMember(peer, emptyList(), setOf(1)))
    }

    @Test
    fun folderDialogLookupSkipsExplicitAndExcludedFolders() {
        val peer = PeerId(7)
        val explicitOnly = Folder(id = 1, title = "Muted", chatIds = listOf(PeerId(99)))
        val ruleBased = Folder(id = 2, title = "Groups", includeGroups = true)
        val archive = Folder(id = ARCHIVE_FOLDER_ID, title = "Archive")

        assertFalse(requiresFolderDialogLookup(peer, listOf(explicitOnly), setOf(1)))
        assertFalse(requiresFolderDialogLookup(peer, listOf(ruleBased.copy(excludeChatIds = listOf(peer))), setOf(2)))
        assertTrue(requiresFolderDialogLookup(peer, listOf(ruleBased), setOf(2)))
        assertTrue(requiresFolderDialogLookup(peer, listOf(archive), setOf(ARCHIVE_FOLDER_ID)))
    }
}
