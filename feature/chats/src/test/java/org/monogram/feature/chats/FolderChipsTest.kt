package org.monogram.feature.chats

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.monogram.core.models.Chat
import org.monogram.core.models.Folder
import org.monogram.core.models.PeerId
import org.monogram.core.ui.components.FolderChipItem
import org.monogram.core.ui.components.FolderChips

class FolderChipsTest {
    @Test
    fun incrementalBadgesDetectMutatedFolderPeerLists() {
        val included = mutableListOf(PeerId(1))
        val excluded = mutableListOf<PeerId>()
        val folder = Folder(7, "Work", chatIds = included, excludeChatIds = excluded)
        val rows = listOf(chat(1, unread = 1), chat(2, unread = 1))
        val counter = FolderBadgeCounter()
        assertEquals(FolderUnreadBadge(1, 0), counter.update(rows, listOf(folder))[7])
        included.add(PeerId(2))
        assertEquals(FolderUnreadBadge(2, 0), counter.update(rows, listOf(folder))[7])
        excluded.add(PeerId(1))
        assertEquals(FolderUnreadBadge(1, 0), counter.update(rows, listOf(folder))[7])
    }

    private fun chat(
        id: Long,
        unread: Int = 0,
        muted: Boolean = false,
        archived: Boolean = false,
        isGroup: Boolean = false,
    ) = Chat(
        id = PeerId(id),
        title = "c$id",
        unreadCount = unread,
        muted = muted,
        archived = archived,
        isGroup = isGroup,
        lastMessageDate = id,
    )

    @Test
    fun allChatsChipHasNoBadgeAndComesFirst() {
        val chips =
            folderChipItems(
                chats = listOf(chat(1, unread = 3), chat(2, unread = 1, muted = true)),
                folders = emptyList(),
                allChatsLabel = "All chats",
                showMutedCounter = true,
            )
        assertEquals(1, chips.size)
        assertTrue(chips.single().isAll)
        assertFalse(chips.single().showsBadge)
        assertEquals("All chats", chips.single().label)
    }

    @Test
    fun folderBadgesCountUnreadChatsNotMessages() {
        val work = Folder(id = 7, title = "Work", includeGroups = true)
        val chips =
            folderChipItems(
                chats =
                    listOf(
                        chat(1, unread = 12, isGroup = true),
                        chat(2, unread = 2, isGroup = true),
                        chat(3, unread = 0, isGroup = true),
                        chat(4, unread = 3, isGroup = true).copy(left = true),
                    ),
                folders = listOf(work),
                allChatsLabel = "All chats",
                showMutedCounter = true,
            )
        val chip = chips.last()
        assertEquals(7, chip.id)
        assertEquals(2, chip.unread)
        assertEquals(0, chip.mutedUnread)
        assertTrue(chip.showsBadge)
    }

    @Test
    fun mutedCounterRespectsTheAppearanceSetting() {
        val work = Folder(id = 7, title = "Work", includeGroups = true)
        val chats =
            listOf(
                chat(1, unread = 4, muted = true, isGroup = true),
                chat(2, unread = 1, isGroup = true),
            )
        val hidden = folderChipItems(chats, listOf(work), "All", showMutedCounter = false).last()
        assertEquals(1, hidden.unread)
        assertEquals(0, hidden.mutedUnread)
        val shown = folderChipItems(chats, listOf(work), "All", showMutedCounter = true).last()
        assertEquals(1, shown.unread)
        assertEquals(1, shown.mutedUnread)
    }

    @Test
    fun incrementalBadgesTrackArchivedOffscreenAndExplicitMembers() {
        val groups = Folder(id = 7, title = "Groups", includeGroups = true, excludeArchived = true)
        val included = Folder(id = 8, title = "Pinned", chatIds = listOf(PeerId(3)), pinnedChatIds = listOf(PeerId(3)))
        val counter = FolderBadgeCounter()
        val visible = chat(1, unread = 1, isGroup = true)
        val offscreen = chat(2, unread = 1, muted = true, isGroup = true)
        val archived = chat(3, archived = true, muted = true).copy(unreadMark = true)

        assertEquals(
            mapOf(7 to FolderUnreadBadge(1, 1), 8 to FolderUnreadBadge(0, 1)),
            counter.update(listOf(visible, offscreen, archived), listOf(groups, included)),
        )
        assertEquals(
            mapOf(7 to FolderUnreadBadge(1, 0), 8 to FolderUnreadBadge(1, 0)),
            counter.update(
                listOf(visible.copy(unreadCount = 0), offscreen.copy(unreadMentionsCount = 1), archived.copy(unreadReactionsCount = 1)),
                listOf(included, groups),
            ),
        )
        assertEquals(
            mapOf(7 to FolderUnreadBadge(0, 0), 8 to FolderUnreadBadge(0, 0)),
            counter.update(listOf(archived), listOf(groups, included.copy(excludeChatIds = listOf(archived.id)))),
        )
    }

    @Test
    fun largeCatalogCountsMatchKnownMembershipBeforeAndAfterOffscreenUpdates() {
        val batches = 1_000
        val rows = (0 until batches).flatMap { index ->
            val id = index * 7L + 1
            listOf(
                chat(id, unread = 3, isGroup = true),
                chat(id + 1, unread = 2, isGroup = true, muted = true),
                chat(id + 2, unread = 1, isGroup = true, archived = true),
                chat(id + 3, isGroup = true, muted = true).copy(unreadMentionsCount = 1),
                chat(id + 4, muted = true).copy(unreadMark = true),
                chat(id + 5, isGroup = true).copy(unreadReactionsCount = 1),
                chat(id + 6, unread = 2, isGroup = true).copy(left = true),
            )
        }
        val explicitlyIncluded = rows.last { it.unreadMark }.id
        val explicitlyExcluded = rows.last { it.unreadReactionsCount > 0 }.id
        val folders = listOf(
            Folder(7, "Main groups", includeGroups = true, excludeArchived = true),
            Folder(8, "All groups", includeGroups = true, excludeMuted = true),
            Folder(
                9,
                "Explicit override",
                chatIds = listOf(explicitlyIncluded),
                excludeChatIds = listOf(explicitlyExcluded),
                includeGroups = true,
            ),
        )
        val counter = FolderBadgeCounter()
        assertEquals(
            mapOf(
                7 to FolderUnreadBadge(3 * batches, batches),
                8 to FolderUnreadBadge(4 * batches, 0),
                9 to FolderUnreadBadge(4 * batches - 1, batches + 1),
            ),
            counter.update(rows, folders),
        )
        val changed = rows.toMutableList()
        changed[changed.lastIndex - 6] = changed[changed.lastIndex - 6].copy(unreadCount = 0)
        changed[changed.lastIndex - 4] = changed[changed.lastIndex - 4].copy(archived = false)
        changed[changed.lastIndex - 3] = changed[changed.lastIndex - 3].copy(unreadMentionsCount = 0)
        changed[changed.lastIndex - 2] = changed[changed.lastIndex - 2].copy(unreadMark = false)
        assertEquals(
            mapOf(
                7 to FolderUnreadBadge(3 * batches - 1, batches),
                8 to FolderUnreadBadge(4 * batches - 2, 0),
                9 to FolderUnreadBadge(4 * batches - 3, batches),
            ),
            counter.update(changed, folders.reversed()),
        )
    }

    @Test
    fun unreadOnlyFoldersAreMarkedAndHideTheirBadge() {
        val unreadFilter = Folder(id = 9, title = "Unread", excludeRead = true, includeGroups = true)
        val chip =
            folderChipItems(
                chats = listOf(chat(1, unread = 5, isGroup = true)),
                folders = listOf(unreadFilter),
                allChatsLabel = "All",
                showMutedCounter = true,
            ).last()
        assertTrue(chip.isUnreadFilter)
        assertFalse(chip.showsBadge)
    }

    @Test
    fun archiveFolderIsNotAChatListChip() {
        val chips =
            folderChipItems(
                chats = emptyList(),
                folders = listOf(archiveFolder("Archive"), Folder(id = 0, title = "All")),
                allChatsLabel = "All chats",
                showMutedCounter = false,
            )
        assertEquals(listOf("All chats"), chips.map { it.label })
    }

    @Test
    fun rebuiltChipListComparesEqualToAnEqualOne() {
        fun build(secondChatUnread: Boolean) =
            FolderChips(
                folderChipItems(
                    chats =
                        listOf(
                            chat(1, unread = 3, isGroup = true),
                            chat(2, unread = if (secondChatUnread) 2 else 0, isGroup = true),
                        ),
                    folders = listOf(Folder(id = 7, title = "Work", includeGroups = true)),
                    allChatsLabel = "All chats",
                    showMutedCounter = true,
                ),
            )

        assertEquals(build(secondChatUnread = true), build(secondChatUnread = true))
        assertNotEquals(build(secondChatUnread = true), build(secondChatUnread = false))
    }

    @Test
    fun tabRowHiddenWithoutCustomFolders() {
        val noFolders =
            folderChipItems(
                chats = emptyList(),
                folders = emptyList(),
                allChatsLabel = "All chats",
                showMutedCounter = false,
            )
        assertEquals(1, noFolders.size)
        assertTrue(noFolders.single().isAll)
        assertFalse(showsFolderChipRow(noFolders))
        assertFalse(showsFolderChipRow(emptyList()))
        val archiveOnly =
            folderChipItems(
                chats = emptyList(),
                folders = listOf(archiveFolder("Archive"), Folder(id = 0, title = "All")),
                allChatsLabel = "All chats",
                showMutedCounter = false,
            )
        assertFalse(showsFolderChipRow(archiveOnly))
        val withAll =
            folderChipItems(
                chats = emptyList(),
                folders = listOf(Folder(id = 7, title = "Work")),
                allChatsLabel = "All chats",
                showMutedCounter = false,
            )
        assertTrue(showsFolderChipRow(withAll))
        val withoutAll =
            folderChipItems(
                chats = emptyList(),
                folders = listOf(Folder(id = 7, title = "Work")),
                allChatsLabel = "All chats",
                showMutedCounter = false,
                showAllChats = false,
            )
        assertTrue(showsFolderChipRow(withoutAll))
    }

    @Test
    fun hidingAllChatsExcludesAllChip() {
        val chips =
            folderChipItems(
                chats = emptyList(),
                folders = listOf(Folder(id = 7, title = "Work")),
                allChatsLabel = "All chats",
                showMutedCounter = false,
                showAllChats = false,
            )
        assertEquals(listOf("Work"), chips.map { it.label })
        assertFalse(chips.any { it.isAll })
    }
}
