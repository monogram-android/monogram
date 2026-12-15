package org.monogram.feature.chats

import android.os.SystemClock
import android.util.Log
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.arkivanov.decompose.DefaultComponentContext
import com.arkivanov.essenty.lifecycle.LifecycleRegistry
import com.arkivanov.essenty.lifecycle.destroy
import com.arkivanov.essenty.lifecycle.resume
import com.arkivanov.mvikotlin.main.store.DefaultStoreFactory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.intrinsics.intercepted
import kotlin.coroutines.resume
import org.monogram.core.common.Outcome
import org.monogram.core.common.PerfLog
import org.monogram.core.database.ChatCacheCursor
import org.monogram.core.database.MonogramDatabase
import org.monogram.core.database.OfflineWarmup
import org.monogram.core.models.Chat
import org.monogram.core.models.Folder
import org.monogram.core.models.NotifySettings
import org.monogram.core.models.PeerId
import org.monogram.network.bridge.DialogOffset
import org.monogram.network.bridge.DialogPage
import org.monogram.network.bridge.MtprotoClient
import org.monogram.network.bridge.UpdatesCursor
import java.lang.reflect.Proxy

class ChatsFolderPagingDeviceTest {
    private fun dialogPage(page: List<Chat>) =
        DialogPage(
            page,
            page
                .lastOrNull()
                ?.takeIf { page.size >= DIALOGS_NETWORK_PAGE }
                ?.let(::dialogsPageOffset)
                ?.let { (date, id, peer) -> DialogOffset(date, id, peer) },
        )

    @Test
    fun customFolderPagesArchivedSecondPageOnDevice() =
        runBlocking {
            val lateArchived =
                Chat(
                    id = PeerId(199),
                    title = "Archived second page",
                    archived = true,
                    lastMessageDate = 199,
                    lastMessageId = 1,
                    unreadCount = 2,
                )
            val archivePages = ArrayDeque<List<Chat>>()
            archivePages.addLast(
                (100L..139L).map { id ->
                    Chat(
                        PeerId(id),
                        "Archive $id",
                        archived = true,
                        lastMessageDate = id,
                        lastMessageId = 1,
                    )
                },
            )
            archivePages.addLast(listOf(lateArchived))
            val folderCalls = mutableListOf<Int>()
            val client =
                Proxy.newProxyInstance(
                    MtprotoClient::class.java.classLoader,
                    arrayOf(MtprotoClient::class.java),
                ) { proxy, method, args ->
                    when (method.name) {
                        "equals" -> {
                            proxy === args?.firstOrNull()
                        }

                        "hashCode" -> {
                            System.identityHashCode(proxy)
                        }

                        "toString" -> {
                            "ChatsFolderPagingDeviceClient"
                        }

                        "libraryVersion" -> {
                            "test"
                        }

                        "updates", "sessionLost" -> {
                            emptyFlow<Nothing>()
                        }

                        "connect" -> {
                            Outcome.Ok(Unit)
                        }

                        "getChatsPage" -> {
                            Outcome.Ok(
                                dialogPage(
                                    listOf(
                                        Chat(
                                            PeerId(1),
                                            "Main",
                                            lastMessageDate = 1,
                                            lastMessageId = 1,
                                        ),
                                    ),
                                ),
                            )
                        }

                        "loadMoreChatsPage" -> {
                            Outcome.Ok(dialogPage(emptyList()))
                        }

                        "loadMoreFolderChatsPage" -> {
                            val folderId = args!![0] as Int
                            folderCalls += folderId
                            if (folderId != ARCHIVE_FOLDER_WIRE_ID) {
                                Outcome.Err(FOLDER_ID_INVALID)
                            } else {
                                Outcome.Ok(
                                    dialogPage(
                                        if (archivePages.isEmpty()) emptyList() else archivePages.removeFirst(),
                                    ),
                                )
                            }
                        }

                        "getNotifySettings" -> {
                            Outcome.Ok(NotifySettings())
                        }

                        "getFolders" -> {
                            Outcome.Ok(emptyList<Folder>())
                        }

                        "getProfile" -> {
                            Outcome.Err("unavailable")
                        }

                        "getUpdatesState" -> {
                            Outcome.Ok(UpdatesCursor(0, 0, 0, 0))
                        }

                        "close" -> {
                            Unit
                        }

                        else -> {
                            defaultOutcome(method.returnType)
                        }
                    }
                } as MtprotoClient

            lateinit var store: ChatsStore
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                store =
                    ChatsStoreFactory(
                        DefaultStoreFactory(),
                        client,
                        warmup = null,
                        sessionStore = null,
                    ).create()
                store.accept(ChatsStore.Intent.FolderSelected(7))
            }
            try {
                withTimeout(10_000) {
                    while (store.state.chats.none { it.id == lateArchived.id } || store.state.loadingMore) {
                        delay(
                            10,
                        )
                    }
                }
                val folder =
                    Folder(
                        id = 7,
                        title = "Work",
                        chatIds = listOf(lateArchived.id),
                        excludeArchived = true,
                    )
                val visible = visibleChats(store.state.chats, listOf(folder), 7)
                assertEquals(2, folderCalls.count { it == ARCHIVE_FOLDER_WIRE_ID })
                assertFalse(folderCalls.contains(7))
                assertEquals(listOf(lateArchived.id), visible.map { it.id })
                assertEquals(FolderUnreadBadge(unmuted = 1, muted = 0), folderUnreadBadge(visible))
                assertFalse(store.state.hasMore)
                val completedCalls = folderCalls.toList()
                InstrumentationRegistry.getInstrumentation().runOnMainSync {
                    store.accept(ChatsStore.Intent.FolderSelected(null))
                    store.accept(ChatsStore.Intent.FolderSelected(7))
                    repeat(3) { store.accept(ChatsStore.Intent.LoadMore) }
                }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                assertEquals(completedCalls, folderCalls.toList())
                assertFalse(store.state.hasMore)
            } finally {
                InstrumentationRegistry.getInstrumentation().runOnMainSync { store.dispose() }
            }
        }

    @Test
    fun roomCatalogTerminalPageDoesNotHideFolderMember() =
        runBlocking {
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val tail = Chat(PeerId(10), "Visible tail", lastMessageDate = 10, lastMessageId = 1)
            val member = Chat(PeerId(11), "Folder member", lastMessageDate = 10, lastMessageId = 1)
            val rawOffset = DialogOffset(10, 1, 10)
            val folder = Folder(7, "Work", chatIds = listOf(member.id))
            val catalogScanned = CompletableDeferred<Unit>()
            val calls = mutableListOf<Pair<Int, DialogOffset>>()
            val client =
                Proxy.newProxyInstance(
                    MtprotoClient::class.java.classLoader,
                    arrayOf(MtprotoClient::class.java),
                ) { _, method, args ->
                    when (method.name) {
                        "updates", "sessionLost" -> {
                            emptyFlow<Nothing>()
                        }

                        "getNotifySettings" -> {
                            Outcome.Ok(NotifySettings())
                        }

                        "getFolders" -> {
                            Outcome.Ok(listOf(folder))
                        }

                        "getProfile" -> {
                            Outcome.Err("unavailable")
                        }

                        "getChatsPage" -> {
                            Outcome.Ok(DialogPage(listOf(tail), rawOffset))
                        }

                        "loadDialogCatalogPage", "loadMoreFolderChatsPage" -> {
                            val wire = args!![0] as Int
                            val offset =
                                DialogOffset(args[1] as Int, args[2] as Int, args[3] as Long)
                            calls += wire to offset
                            when (wire) {
                                MAIN_FOLDER_WIRE_ID -> {
                                    Outcome.Ok(DialogPage(listOf(member), null))
                                }

                                ARCHIVE_FOLDER_WIRE_ID -> {
                                    // The archive scan starts only after the main catalog handles its terminal page.
                                    catalogScanned.complete(Unit)
                                    Outcome.Ok(DialogPage(emptyList(), null))
                                }

                                else -> {
                                    error("Unexpected folder stream: $wire")
                                }
                            }
                        }

                        else -> {
                            defaultOutcome(method.returnType)
                        }
                    }
                } as MtprotoClient

            withContext(Dispatchers.Main) {
                val db =
                    Room
                        .inMemoryDatabaseBuilder(
                            instrumentation.targetContext,
                            MonogramDatabase::class.java,
                        ).build()
                val warmup = OfflineWarmup(db)
                val store =
                    ChatsStoreFactory(
                        DefaultStoreFactory(),
                        client,
                        warmup,
                        sessionStore = null,
                    ).create()
                try {
                    withTimeout(10_000) { catalogScanned.await() }
                    assertEquals(member.id, warmup.chat(member.id)?.id)
                    assertEquals(
                        emptyList<Chat>(),
                        warmup.chatsAfter(ChatCacheCursor.from(tail), DIALOGS_NETWORK_PAGE),
                    )
                    val mainCall = MAIN_FOLDER_WIRE_ID to rawOffset
                    assertEquals(listOf(mainCall), calls.filter { it.first == MAIN_FOLDER_WIRE_ID })
                    assertEquals(listOf(tail.id), store.state.chats.map { it.id })

                    val catalogCalls = calls.toList()
                    store.accept(ChatsStore.Intent.FolderSelected(folder.id, folder))
                    withTimeout(10_000) {
                        while (store.state.folderActivation == null) delay(10)
                    }
                    val activation = checkNotNull(store.state.folderActivation)
                    assertEquals(listOf(member.id), activation.cachedMembers.map { it.id })
                    assertEquals(0, activation.remainingPages)
                    store.accept(
                        ChatsStore.Intent.FolderUnderfilled(
                            folder.id,
                            activation.remainingPages,
                        ),
                    )
                    assertEquals(catalogCalls, calls)
                    assertEquals(listOf(tail.id), store.state.chats.map { it.id })

                    store.accept(ChatsStore.Intent.FolderSelected(null))
                    store.accept(ChatsStore.Intent.LoadMore)
                    withTimeout(10_000) {
                        while (store.state.loadingMore) delay(10)
                    }
                    assertEquals(catalogCalls + mainCall, calls)
                    assertEquals(
                        listOf(member.id),
                        visibleChats(store.state.chats, listOf(folder), folder.id).map { it.id },
                    )
                    assertFalse(store.state.hasMore)
                } finally {
                    store.dispose()
                    db.close()
                }
            }
        }

    @Test
    fun coldSparseCustomFolderWithInMemoryRoomHydratesExplicitPeersAndContinuesRuleDiscovery(): Unit =
        runBlocking {
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val excludedInCatalog =
                Chat(PeerId(990), "Excluded group", isGroup = true, lastMessageDate = 990, lastMessageId = 1)
            val excludedExplicit =
                Chat(PeerId(703), "Excluded explicit", isGroup = true, lastMessageDate = 703, lastMessageId = 1)
            val explicitMain =
                Chat(PeerId(701), "Explicit main", unreadCount = 3, lastMessageDate = 701, lastMessageId = 1)
            val explicitArchived =
                Chat(PeerId(702), "Explicit archived", archived = true, lastMessageDate = 702, lastMessageId = 1)
            val ruleMatchPage3 =
                Chat(PeerId(900), "Rule match 1", isGroup = true, unreadCount = 2, lastMessageDate = 900, lastMessageId = 1)
            val ruleMatchPage5 =
                Chat(PeerId(810), "Rule match 2", isGroup = true, unreadCount = 1, lastMessageDate = 810, lastMessageId = 1)
            val unrelatedArchive =
                Chat(PeerId(500), "Unrelated archive", archived = true, isGroup = true, lastMessageDate = 500, lastMessageId = 1)

            fun mainBatch(range: LongProgression, special: Chat? = null): List<Chat> =
                range.map { id -> if (special != null && id == special.id.value) special else Chat(PeerId(id), "Main $id", lastMessageDate = id, lastMessageId = 1) }

            val page1 = mainBatch(1000L downTo 961L, excludedInCatalog)
            val page2 = mainBatch(960L downTo 921L)
            val page3 = mainBatch(920L downTo 881L, ruleMatchPage3)
            val page4 = mainBatch(880L downTo 841L)
            val page5 = mainBatch(840L downTo 801L, ruleMatchPage5)

            val folder =
                Folder(
                    id = 7,
                    title = "Sparse",
                    chatIds = listOf(explicitMain.id, explicitArchived.id, excludedExplicit.id),
                    pinnedChatIds = listOf(explicitArchived.id),
                    excludeChatIds = listOf(excludedInCatalog.id, excludedExplicit.id),
                    includeGroups = true,
                    excludeArchived = true,
                )

            fun mainPageForOffset(offsetDate: Int): DialogPage =
                when (offsetDate) {
                    961 -> DialogPage(page2, DialogOffset(921, 1, 921), terminal = false)
                    921 -> DialogPage(page3, DialogOffset(881, 1, 881), terminal = false)
                    881 -> DialogPage(page4, DialogOffset(841, 1, 841), terminal = false)
                    841 -> DialogPage(page5, null, terminal = true)
                    else -> DialogPage(emptyList(), null, terminal = true)
                }

            val proxyScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
            val getFolderDialogsGate = CompletableDeferred<Unit>()
            val catalogGate = CompletableDeferred<Unit>()
            val getFolderDialogsStarted = CompletableDeferred<Unit>()
            val firstCatalogStarted = CompletableDeferred<Unit>()
            val requestSequence = mutableListOf<String>()
            val folderDialogsRequests = mutableListOf<List<Long>>()
            val discoveryCalls = mutableListOf<Pair<Int, Int>>()

            @Suppress("UNCHECKED_CAST")
            val client =
                Proxy.newProxyInstance(
                    MtprotoClient::class.java.classLoader,
                    arrayOf(MtprotoClient::class.java),
                ) { proxy, method, args ->
                    when (method.name) {
                        "equals" -> proxy === args?.firstOrNull()
                        "hashCode" -> System.identityHashCode(proxy)
                        "toString", "libraryVersion" -> "SparseFolderDeviceClient"
                        "updates", "sessionLost" -> emptyFlow<Nothing>()
                        "connect" -> Outcome.Ok(Unit)
                        "getNotifySettings" -> {
                            synchronized(requestSequence) { requestSequence += "getNotifySettings:${args!![0]}" }
                            Outcome.Ok(NotifySettings())
                        }
                        "getProfile" -> {
                            synchronized(requestSequence) { requestSequence += "getProfile" }
                            Outcome.Err("unavailable")
                        }
                        "getFolders" -> Outcome.Ok(listOf(folder))
                        "getChatsPage" -> {
                            synchronized(requestSequence) { requestSequence += "getChatsPage" }
                            Outcome.Ok(DialogPage(page1, DialogOffset(961, 1, 961), terminal = false))
                        }
                        "getFolderDialogs" -> {
                            val ids = (args!![0] as List<PeerId>)
                            val raw = ids.map { it.value }.sorted()
                            synchronized(requestSequence) {
                                folderDialogsRequests += raw
                                requestSequence += "getFolderDialogs:$raw"
                            }
                            getFolderDialogsStarted.complete(Unit)
                            val continuation = (args.last() as Continuation<Any?>).intercepted()
                            proxyScope.launch {
                                getFolderDialogsGate.await()
                                val pool =
                                    mapOf(
                                        explicitMain.id to explicitMain,
                                        explicitArchived.id to explicitArchived,
                                        excludedExplicit.id to excludedExplicit,
                                    )
                                continuation.resume(Outcome.Ok(ids.mapNotNull { pool[it] }))
                            }
                            COROUTINE_SUSPENDED
                        }
                        "loadDialogCatalogPage" -> {
                            val wire = args!![0] as Int
                            val offsetDate = args[1] as Int
                            synchronized(requestSequence) {
                                discoveryCalls += wire to offsetDate
                                requestSequence += "loadDialogCatalogPage:$wire:$offsetDate"
                            }
                            if (wire == MAIN_FOLDER_WIRE_ID && offsetDate == 961) {
                                firstCatalogStarted.complete(Unit)
                                val continuation = (args.last() as Continuation<Any?>).intercepted()
                                proxyScope.launch {
                                    catalogGate.await()
                                    continuation.resume(Outcome.Ok(mainPageForOffset(offsetDate)))
                                }
                                COROUTINE_SUSPENDED
                            } else {
                                Outcome.Ok(
                                    if (wire == MAIN_FOLDER_WIRE_ID) {
                                        mainPageForOffset(offsetDate)
                                    } else {
                                        DialogPage(listOf(unrelatedArchive), null, terminal = true)
                                    },
                                )
                            }
                        }
                        "loadMoreFolderChatsPage" -> {
                            val wire = args!![0] as Int
                            val offsetDate = args[1] as Int
                            synchronized(requestSequence) {
                                discoveryCalls += wire to offsetDate
                                requestSequence += "loadMoreFolderChatsPage:$wire:$offsetDate"
                            }
                            Outcome.Ok(
                                if (wire == MAIN_FOLDER_WIRE_ID) {
                                    mainPageForOffset(offsetDate)
                                } else {
                                    DialogPage(listOf(unrelatedArchive), null, terminal = true)
                                },
                            )
                        }
                        "close" -> Unit
                        else -> defaultOutcome(method.returnType)
                    }
                } as MtprotoClient

            withContext(Dispatchers.Main) {
                val db =
                    Room
                        .inMemoryDatabaseBuilder(
                            instrumentation.targetContext,
                            MonogramDatabase::class.java,
                        ).build()
                val warmup = OfflineWarmup(db)
                val lifecycle = LifecycleRegistry()
                lifecycle.resume()
                val component =
                    ChatsComponent(
                        componentContext = DefaultComponentContext(lifecycle),
                        storeFactory = DefaultStoreFactory(),
                        client = client,
                        warmup = warmup,
                        sessionStore = null,
                        onOpenChat = { _, _, _ -> },
                    )

                fun visibleIds(): List<PeerId> {
                    val combined =
                        (
                            component.state.value.chats +
                                component.state.value.folderActivation
                                    ?.cachedMembers
                                    .orEmpty()
                        ).distinctBy { it.id }
                    return visibleChats(combined, listOf(folder), folder.id).map { it.id }
                }

                try {
                    withTimeout(10_000) {
                        while (component.state.value.syncing || component.state.value.chats.isEmpty()) delay(10)
                        firstCatalogStarted.await()
                    }

                    val callsAtSelection = synchronized(requestSequence) { requestSequence.size }
                    val selectionStarted = SystemClock.elapsedRealtimeNanos()
                    component.onFolderSelected(folder.id, folder)
                    withTimeout(10_000) {
                        getFolderDialogsStarted.await()
                        while (component.state.value.folderActivation == null) delay(10)
                    }
                    assertEquals(listOf(listOf(explicitMain.id.value, explicitArchived.id.value)), folderDialogsRequests)
                    assertEquals(0, checkNotNull(component.state.value.folderActivation).remainingPages)

                    // Bouncing selection while getFolderDialogs is in flight must not block All or duplicate RPCs.
                    component.onFolderSelected(folder.id, folder)
                    component.onFolderSelected(null, null)
                    assertNull(component.state.value.folderActivation)
                    component.onFolderSelected(folder.id, folder)
                    withTimeout(10_000) {
                        while (component.state.value.folderActivation == null) delay(10)
                    }
                    assertEquals(1, folderDialogsRequests.size)

                    val explicitReleaseStarted = SystemClock.elapsedRealtimeNanos()
                    getFolderDialogsGate.complete(Unit)
                    withTimeout(10_000) {
                        while (visibleIds() != listOf(explicitArchived.id, explicitMain.id)) delay(10)
                        while (checkNotNull(component.state.value.folderActivation).remainingPages == 0) delay(10)
                    }
                    val explicitReady = SystemClock.elapsedRealtimeNanos()
                    assertEquals(explicitMain.id, warmup.chat(explicitMain.id)?.id)
                    assertEquals(explicitArchived.id, warmup.chat(explicitArchived.id)?.id)
                    assertFalse(excludedInCatalog.id in visibleIds())
                    assertFalse(excludedExplicit.id in visibleIds())

                    val discoveryReleaseStarted = SystemClock.elapsedRealtimeNanos()
                    catalogGate.complete(Unit)
                    withTimeout(10_000) {
                        while (warmup.chat(ruleMatchPage3.id) == null || warmup.chat(unrelatedArchive.id) == null) {
                            delay(10)
                        }
                    }
                    val callsBeforeFolderDiscovery = synchronized(requestSequence) { discoveryCalls.size }
                    repeat(8) {
                        val activation = component.state.value.folderActivation ?: return@repeat
                        if (!component.state.value.hasMore || activation.remainingPages <= 0) return@repeat
                        component.onFolderUnderfilled(folder.id, activation.remainingPages)
                        withTimeout(10_000) {
                            while (component.state.value.loadingMore) delay(10)
                        }
                    }
                    while (component.state.value.hasMore) {
                        component.onLoadMore()
                        withTimeout(10_000) {
                            while (component.state.value.loadingMore) delay(10)
                        }
                    }

                    assertEquals(
                        listOf(explicitArchived.id, ruleMatchPage3.id, ruleMatchPage5.id, explicitMain.id),
                        visibleIds(),
                    )
                    val folderDiscoveryOnly = synchronized(requestSequence) { discoveryCalls.drop(callsBeforeFolderDiscovery) }
                    assertEquals(0, folderDiscoveryOnly.count { it.first == ARCHIVE_FOLDER_WIRE_ID })
                    assertTrue(folderDiscoveryOnly.any { it.first == MAIN_FOLDER_WIRE_ID && it.second == 841 })
                    assertFalse(component.state.value.hasMore)

                    val discoveryReady = SystemClock.elapsedRealtimeNanos()
                    val settledCount = synchronized(requestSequence) { requestSequence.size }
                    component.onFolderSelected(null, null)
                    val reopenStarted = SystemClock.elapsedRealtimeNanos()
                    component.onFolderSelected(folder.id, folder)
                    withTimeout(10_000) {
                        while (component.state.value.folderActivation == null || visibleIds().size < 4) delay(10)
                    }
                    val reopenReady = SystemClock.elapsedRealtimeNanos()
                    val callsAfterReopen = synchronized(requestSequence) { requestSequence.size }
                    assertEquals(settledCount, callsAfterReopen)
                    Log.i(
                        PerfLog.TAG,
                        "STEP0_SPARSE_FOLDER_SYNTHETIC selection_to_explicit_us=${(explicitReady - selectionStarted) / 1_000} " +
                            "explicit_after_release_us=${(explicitReady - explicitReleaseStarted) / 1_000} " +
                            "discovery_after_release_us=${(discoveryReady - discoveryReleaseStarted) / 1_000} " +
                            "warm_reopen_us=${(reopenReady - reopenStarted) / 1_000} " +
                            "tracked_calls_after_selection=${settledCount - callsAtSelection} " +
                            "folder_peer_calls=${folderDialogsRequests.size} discovery_page_calls=${folderDiscoveryOnly.size} " +
                            "tracked_calls_after_reopen=${callsAfterReopen - settledCount}",
                    )
                } finally {
                    lifecycle.destroy()
                    proxyScope.cancel()
                    db.close()
                }
            }
        }

    @Suppress("UNCHECKED_CAST")
    private fun defaultOutcome(returnType: Class<*>): Any? =
        when {
            returnType == java.lang.Boolean.TYPE -> false
            returnType == java.lang.Integer.TYPE -> 0
            returnType == java.lang.Long.TYPE -> 0L
            returnType == java.lang.Void.TYPE -> Unit
            Outcome::class.java.isAssignableFrom(returnType) -> Outcome.Err("unsupported")
            List::class.java.isAssignableFrom(returnType) -> emptyList<Any>()
            else -> null
        }
}
