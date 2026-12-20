package org.monogram.feature.dialog

import com.arkivanov.mvikotlin.main.store.DefaultStoreFactory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.monogram.core.common.Outcome
import org.monogram.core.database.OfflineWarmup
import org.monogram.core.database.SessionMetadataStore
import org.monogram.core.database.draftMetaKey
import org.monogram.core.markup.FakeMarkupParser
import org.monogram.core.models.AuthState
import org.monogram.core.models.Chat
import org.monogram.core.models.ChatAccess
import org.monogram.core.models.CloudDraft
import org.monogram.core.models.CloudDraftState
import org.monogram.core.models.ContactsSearch
import org.monogram.core.models.Folder
import org.monogram.core.models.ForumTopic
import org.monogram.core.models.ForumTopicsPage
import org.monogram.core.models.GENERAL_FORUM_TOPIC_ID
import org.monogram.core.models.Message
import org.monogram.core.models.MessageId
import org.monogram.core.models.NotifySettings
import org.monogram.core.models.PeerId
import org.monogram.core.models.Profile
import org.monogram.core.models.ProfileMember
import org.monogram.core.models.ProfileMemberPage
import org.monogram.core.models.SearchPeer
import org.monogram.core.models.StickerCatalog
import org.monogram.core.models.StickerPack
import org.monogram.core.models.TextEntity
import org.monogram.feature.dialog.store.contactTypingNeeded
import org.monogram.network.bridge.MtprotoClient
import org.monogram.network.bridge.MtprotoUpdate
import org.monogram.network.bridge.UpdatesCursor
import org.monogram.network.bridge.chat.JoinMembership
import org.monogram.network.bridge.message.HistoryPage

@OptIn(ExperimentalCoroutinesApi::class)
class DialogForumStoreTest {
    @Before
    fun resetBefore() = resetMemory()

    @After
    fun reset() {
        Dispatchers.resetMain()
        resetMemory()
    }

    private fun resetMemory() {
        SenderTagMemory.clear()
        TopicListMemory.clear()
        PinnedBarMemory.clear()
        SavedGifMemory.clear()
        StickerCatalogMemory.clear()
        StickerPackMemory.clear()
    }

    @Test
    fun structuredCloudDraftRestoresMentionsReplyAndPreviewSuppression() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val peer = PeerId(5)
            val cache = FakeWarmup()
            val entities =
                org.monogram.core.models.TextEntities.serialize(
                    listOf(
                        TextEntity("mention_name", 0, 5, "42"),
                        TextEntity("bold", 6, 4),
                    ),
                )
            cache.cloudDrafts[draftMetaKey(peer.value)] =
                CloudDraftState(
                    CloudDraft(
                        peer,
                        text = "Alice text",
                        entitiesJson = entities,
                        replyToMessageId = 123,
                        noWebpage = true,
                    ),
                )
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    FakeClient(),
                    cache,
                    chatId = peer,
                    sessionStore = null,
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                runCurrent()
                assertEquals("Alice text", store.state.draft)
                assertEquals(
                    42L,
                    store.state.draftMentions
                        .single()
                        .peerId.value,
                )
                assertEquals(123, store.state.draftReplyId)
                assertTrue(store.state.linkPreviewHidden)
                store.accept(DialogStore.Intent.ClearReply)
                runCurrent()
                assertEquals(0, cache.cloudDraftState(peer).draft.replyToMessageId)
                assertEquals(
                    2,
                    org.monogram.core.models.TextEntities
                        .parse(cache.cloudDraftState(peer).draft.entitiesJson)
                        .size,
                )
            } finally {
                store.dispose()
            }
        }

    @Test
    fun remoteDraftDoesNotReplaceTypingWhileLocalStorageIsSuspended() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val peer = PeerId(5)
            val cache = FakeWarmup()
            val gate = CompletableDeferred<Unit>()
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    FakeClient(),
                    cache,
                    chatId = peer,
                    sessionStore = null,
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                runCurrent()
                cache.draftSaveGate = gate
                store.accept(DialogStore.Intent.DraftChanged("local typing"))
                runCurrent()
                cache.applyCloudDraft(
                    CloudDraft(
                        peer,
                        text = "remote update",
                        date = 20,
                        hasUnsupportedContent = true,
                    ),
                )
                runCurrent()
                assertEquals("local typing", store.state.draft)
                gate.complete(Unit)
                runCurrent()
                assertEquals("local typing", cache.cloudDraftState(peer).draft.text)
                assertEquals("local typing", store.state.draft)
                assertTrue(cache.cloudDraftState(peer).draft.hasUnsupportedContent)
                assertTrue(store.state.draftUnsupported)
            } finally {
                gate.complete(Unit)
                store.dispose()
                runCurrent()
            }
        }

    @Test
    fun cancellingMessageEditingRestoresTheComposerWithoutSavingTemporaryText() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val peer = PeerId(5)
            val cache = FakeWarmup()
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    FakeClient(),
                    cache,
                    chatId = peer,
                    sessionStore = null,
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                runCurrent()
                store.accept(DialogStore.Intent.DraftChanged("unsent draft"))
                runCurrent()
                store.accept(
                    DialogStore.Intent.Edit(
                        Message(
                            id = MessageId(peer, 99),
                            senderId = null,
                            text = "existing message",
                            date = 1L,
                            outgoing = true,
                        ),
                    ),
                )
                store.accept(DialogStore.Intent.DraftChanged("temporary edit"))
                runCurrent()
                assertEquals("unsent draft", cache.cloudDraftState(peer).draft.text)
                store.accept(DialogStore.Intent.CancelEdit)
                runCurrent()
                assertEquals("unsent draft", store.state.draft)
                assertEquals("unsent draft", cache.cloudDraftState(peer).draft.text)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun unsupportedCloudDraftRequiresExplicitDiscardBeforeSending() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val peer = PeerId(5)
            val cache = FakeWarmup()
            cache.cloudDrafts[draftMetaKey(peer.value)] =
                CloudDraftState(
                    CloudDraft(
                        peer,
                        text = "unsupported draft",
                        date = 20,
                        hasUnsupportedContent = true,
                    ),
                )
            val client = FakeClient()
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    cache,
                    chatId = peer,
                    sessionStore = null,
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                runCurrent()
                assertTrue(store.state.draftUnsupported)
                store.accept(DialogStore.Intent.Send())
                runCurrent()
                assertTrue(client.sentTexts.isEmpty())
                store.accept(DialogStore.Intent.DiscardDraft)
                runCurrent()
                assertFalse(store.state.draftUnsupported)
                assertEquals("", store.state.draft)
                assertTrue(cache.cloudDraftState(peer).discardingUnsupported)
                store.accept(DialogStore.Intent.DraftChanged("new draft"))
                runCurrent()
                assertFalse(cache.cloudDraftState(peer).draft.hasUnsupportedContent)
                assertEquals("new draft", cache.cloudDraftState(peer).draft.text)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun draftSyncStatusAndRetryAreScopedToTheEditor() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val peer = PeerId(5)
            val cache = FakeWarmup()
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    FakeClient(),
                    cache,
                    chatId = peer,
                    sessionStore = null,
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            val retry =
                async(start = CoroutineStart.UNDISPATCHED) { cache.draftSync.retries.first() }
            try {
                runCurrent()
                val unrelated = cache.draftSync.begin(PeerId(6) to 0)
                cache.draftSync.finish(
                    PeerId(6) to 0,
                    unrelated,
                    org.monogram.core.common.telegram.TelegramError
                        .parse("CHAT_WRITE_FORBIDDEN"),
                )
                runCurrent()
                assertNull(store.state.draftSync.error)
                val current = cache.draftSync.begin(peer to 0)
                runCurrent()
                assertTrue(store.state.draftSync.syncing)
                cache.draftSync.finish(
                    peer to 0,
                    current,
                    org.monogram.core.common.telegram.TelegramError
                        .parse("CHAT_WRITE_FORBIDDEN"),
                )
                runCurrent()
                assertFalse(store.state.draftSync.syncing)
                assertNotNull(store.state.draftSync.error)
                store.accept(DialogStore.Intent.RetryDraftSync)
                runCurrent()
                assertTrue(retry.isCompleted)
            } finally {
                retry.cancel()
                store.dispose()
            }
        }

    @Test
    fun slowPinnedCacheDoesNotDelayFirstHistoryPublication() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val gate = CompletableDeferred<Unit>()
            val chatId = PeerId(5)
            val meta =
                object : SessionMetadataStore() {
                    override suspend fun readMeta(key: String): String? {
                        if (key == pinnedMetaKey(chatId.value)) gate.await()
                        return null
                    }

                    override suspend fun writeMeta(
                        key: String,
                        value: String,
                    ) = Unit
                }
            val message =
                Message(
                    id = MessageId(chatId, 7),
                    senderId = null,
                    text = "Synthetic",
                    date = 1L,
                    outgoing = false,
                )
            val client = FakeClient().apply { history = listOf(message) }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    FakeWarmup(),
                    meta,
                    chatId = chatId,
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                runCurrent()
                assertFalse(gate.isCompleted)
                assertEquals(
                    "History must publish while unrelated pinned metadata is suspended",
                    listOf(7),
                    store.state.messages.map { it.id.id },
                )
                assertFalse(store.state.loading)
            } finally {
                gate.complete(Unit)
                store.dispose()
            }
        }

    @Test
    fun delayedPinnedCacheCannotReplaceNewerNetworkPins() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val gate = CompletableDeferred<Unit>()
            val chatId = PeerId(5)
            val oldPin =
                Message(
                    id = MessageId(chatId, 7),
                    senderId = null,
                    text = "Old synthetic pin",
                    date = 1L,
                    outgoing = false,
                )
            val newPin = oldPin.copy(id = MessageId(chatId, 8), text = "New synthetic pin")
            val meta =
                object : SessionMetadataStore() {
                    override suspend fun readMeta(key: String): String? {
                        if (key != pinnedMetaKey(chatId.value)) return null
                        gate.await()
                        return "7"
                    }

                    override suspend fun writeMeta(
                        key: String,
                        value: String,
                    ) = Unit
                }
            val warmup = FakeWarmup().apply { storedMessages[chatId.value] = listOf(oldPin) }
            val client =
                FakeClient().apply {
                    history = listOf(newPin)
                    pinned = listOf(newPin)
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup,
                    meta,
                    chatId = chatId,
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                runCurrent()
                assertEquals(listOf(8), store.state.pinnedMessages.map { it.id.id })
                gate.complete(Unit)
                advanceUntilIdle()
                assertEquals(listOf(8), store.state.pinnedMessages.map { it.id.id })
            } finally {
                gate.complete(Unit)
                store.dispose()
            }
        }

    @Test
    fun messagePinsChangedReloadsPreviouslyLoadedPins() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val chatId = PeerId(5)
            val pin =
                Message(
                    id = MessageId(chatId, 7),
                    senderId = null,
                    text = "Pinned",
                    date = 1L,
                    outgoing = false,
                )
            val client =
                FakeClient().apply {
                    history = listOf(pin)
                    pinned = listOf(pin)
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    FakeWarmup(),
                    sessionStore = null,
                    chatId = chatId,
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                runCurrent()
                assertEquals(listOf(pin.id), store.state.pinnedMessages.map { it.id })
                client.pinned = emptyList()
                client.events.emit(MtprotoUpdate.MessagePinsChanged(chatId))
                runCurrent()
                assertTrue(store.state.pinnedMessages.isEmpty())
            } finally {
                store.dispose()
            }
        }

    @Test
    fun rememberedHistoryPaintsBeforeRpc() =
        runBlocking {
            val gate = CompletableDeferred<Unit>()
            val chatId = PeerId(5)
            val warmup = FakeWarmup()
            warmup.recentHistory.remember(
                chatId.value,
                listOf(
                    Message(
                        id = MessageId(chatId, 7),
                        senderId = null,
                        text = "cached",
                        date = 1L,
                        outgoing = false,
                        thumbCacheKey = "thumb-7",
                    ),
                ),
            )
            val client = FakeClient().apply { historyGate = gate }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup,
                    sessionStore = null,
                    chatId = chatId,
                    seedIsForum = false,
                    mainContext = Dispatchers.Unconfined,
                    markupContext = Dispatchers.Unconfined,
                ).create()
            try {
                assertEquals(listOf(7), store.state.messages.map { it.id.id })
                assertTrue(store.state.fromCache)
                assertFalse(gate.isCompleted)
                assertEquals(listOf("thumb-7"), warmup.recentHistory.thumbKeys(chatId.value))
            } finally {
                gate.complete(Unit)
                store.dispose()
            }
        }

    @Test
    fun leaveDropsInFlightHistory() =
        runBlocking {
            val gate = CompletableDeferred<Unit>()
            val client =
                FakeClient().apply {
                    historyGate = gate
                    history =
                        listOf(
                            Message(
                                id = MessageId(PeerId(5), 3),
                                senderId = null,
                                text = "net",
                                date = 2L,
                                outgoing = false,
                            ),
                        )
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = Dispatchers.Unconfined,
                    markupContext = Dispatchers.Unconfined,
                ).create()
            try {
                store.accept(DialogStore.Intent.Leave)
                gate.complete(Unit)
                assertTrue(store.state.messages.isEmpty())
                assertFalse(store.state.loading)
                val calls = client.historyCalls
                store.accept(DialogStore.Intent.Resume)
                assertEquals(calls + 1, client.historyCalls)
                assertEquals(listOf(3), store.state.messages.map { it.id.id })
            } finally {
                store.dispose()
            }
        }

    @Test
    fun refreshForumLoadsTopicList() =
        runBlocking {
            val client = FakeClient()
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = true,
                    mainContext = Dispatchers.Unconfined,
                    markupContext = Dispatchers.Unconfined,
                ).create()
            assertEquals(1, client.forumCalls)
            assertEquals(0, client.historyCalls)
            assertTrue(store.state.showTopicList)
            assertEquals(
                "General",
                store.state.topics
                    .single()
                    .title,
            )
            assertEquals(
                3,
                store.state.topics
                    .single()
                    .unreadCount,
            )
            store.dispose()
        }

    @Test
    fun generalHistoryOmitsOtherTopicMessagesFromServerPage() =
        runBlocking {
            val client = FakeClient()
            client.history =
                listOf(
                    Message(
                        MessageId(PeerId(5), 10),
                        PeerId(1),
                        "general",
                        1,
                        outgoing = false,
                    ),
                    Message(
                        MessageId(PeerId(5), 11),
                        null,
                        "там вроде не бета",
                        2,
                        outgoing = true,
                        replyToMsgId = 9,
                        replyToTopId = 42,
                        forumTopic = true,
                    ),
                )
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    threadTopMsgId = GENERAL_FORUM_TOPIC_ID,
                    seedIsForum = true,
                    mainContext = Dispatchers.Unconfined,
                    markupContext = Dispatchers.Unconfined,
                ).create()
            yield()
            assertEquals(listOf(10), store.state.messages.map { it.id.id })
            store.dispose()
        }

    @Test
    fun rejectedHideDoesNotPersistHiddenGeneral() =
        runBlocking {
            val warmup = FakeWarmup()
            warmup.storedChats[5] =
                Chat(
                    id = PeerId(5),
                    title = "Forum",
                    isGroup = true,
                    isForum = true,
                    accessKnown = true,
                    canManageTopics = true,
                )
            val client = FakeClient().apply { profileAccess = null }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = warmup,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = true,
                    mainContext = Dispatchers.Unconfined,
                    markupContext = Dispatchers.Unconfined,
                ).create()
            yield()
            assertTrue(store.state.canManageTopics)
            store.accept(DialogStore.Intent.ToggleTopicHidden(1, true))
            yield()
            assertEquals(1, client.hideCalls)
            assertEquals(
                false,
                store.state.topics
                    .single { it.id == 1 }
                    .hidden,
            )
            assertEquals(false, TopicListMemory.get(5).single { it.id == 1 }.hidden)
            store.dispose()
        }

    @Test
    fun ordinaryMegagroupLoadsHistoryWithoutProbingTopics() =
        runBlocking {
            val client = FakeClient()
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(-(1_000_000_000_000L + 5)),
                    seedIsForum = false,
                    mainContext = Dispatchers.Unconfined,
                    markupContext = Dispatchers.Unconfined,
                ).create()
            assertEquals(0, client.forumCalls)
            assertEquals(1, client.historyCalls)
            assertFalse(store.state.isForum)
            assertFalse(store.state.showTopicList)
            store.dispose()
        }

    @Test
    fun liveEdgeHistoryKeepsCachedOlderMessages() =
        runBlocking {
            Dispatchers.setMain(UnconfinedTestDispatcher())
            val warmup = FakeWarmup()
            val chatId = PeerId(5)
            warmup.storedChats[5] = Chat(chatId, "Saved", lastMessageId = 20)
            warmup.storedMessages[5] =
                (1..20).map { id ->
                    Message(
                        id = MessageId(chatId, id),
                        senderId = PeerId(1),
                        text = "m$id",
                        date = id.toLong(),
                        outgoing = false,
                    )
                }
            val client =
                FakeClient().apply {
                    history =
                        (11..20).map { id ->
                            Message(
                                id = MessageId(chatId, id),
                                senderId = PeerId(1),
                                text = "m$id",
                                date = id.toLong(),
                                outgoing = false,
                            )
                        }
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = warmup,
                    sessionStore = null,
                    chatId = chatId,
                    seedIsForum = false,
                    mainContext = Dispatchers.Unconfined,
                    markupContext = Dispatchers.Unconfined,
                ).create()
            try {
                kotlinx.coroutines.withTimeout(2000) {
                    while (store.state.messages.none { it.id.id == 20 }) {
                        delay(10)
                    }
                }
                assertTrue(store.state.messages.any { it.id.id == 20 })
                assertTrue(store.state.messages.any { it.id.id == 1 })
                assertEquals(
                    20,
                    store.state.messages
                        .map { it.id.id }
                        .toSet()
                        .size,
                )
                assertTrue(store.state.hasOlder)
                store.accept(DialogStore.Intent.LoadOlder)
                kotlinx.coroutines.withTimeout(2000) {
                    while (store.state.messages.none { it.id.id == 1 }) {
                        delay(10)
                    }
                }
                assertEquals(
                    20,
                    store.state.messages
                        .map { it.id.id }
                        .toSet()
                        .size,
                )
            } finally {
                store.dispose()
            }
        }

    @Test
    fun dialogShowsCachedMessagesNewerThanChatLastId() =
        runBlocking {
            val warmup = FakeWarmup()
            val chatId = PeerId(5)
            warmup.storedChats[5] = Chat(chatId, "Saved", lastMessageId = 10)
            warmup.storedMessages[5] =
                (8..12).map { id ->
                    Message(
                        id = MessageId(chatId, id),
                        senderId = PeerId(1),
                        text = "m$id",
                        date = id.toLong(),
                        outgoing = false,
                    )
                }
            val client =
                FakeClient().apply {
                    history =
                        (9..12).map { id ->
                            Message(
                                id = MessageId(chatId, id),
                                senderId = PeerId(1),
                                text = "m$id",
                                date = id.toLong(),
                                outgoing = false,
                            )
                        }
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = warmup,
                    sessionStore = null,
                    chatId = chatId,
                    seedIsForum = false,
                    mainContext = Dispatchers.Unconfined,
                    markupContext = Dispatchers.Unconfined,
                ).create()
            try {
                assertTrue(
                    "cache newer than lastMessageId must stay visible",
                    store.state.messages.any { it.id.id == 12 },
                )
                assertEquals(emptyList<Int>(), warmup.deletedIds)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun pinnedBarHydratesFromMetaBeforeNetwork() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val warmup = FakeWarmup()
            val chatId = PeerId(5)
            val pin =
                Message(
                    id = MessageId(chatId, 9),
                    senderId = PeerId(1),
                    text = "pin",
                    date = 9L,
                    outgoing = false,
                )
            warmup.storedChats[5] = Chat(chatId, "Saved", lastMessageId = 9)
            warmup.storedMessages[5] = listOf(pin)
            val meta = FakeMeta().apply { values[pinnedMetaKey(5)] = "9" }
            val client = FakeClient().apply { pinned = listOf(pin) }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = warmup,
                    sessionStore = meta,
                    chatId = chatId,
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                assertEquals(
                    "pin",
                    store.state.pinnedMessages
                        .single()
                        .text,
                )
                assertEquals(0, client.pinnedCalls)
                assertEquals(
                    "pin",
                    PinnedBarMemory
                        .get(5)
                        ?.messages
                        ?.single()
                        ?.text,
                )
            } finally {
                store.dispose()
            }
        }

    @Test
    fun staleForumFlagRecoversToHistoryAndDoesNotProbeAgain() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val client = FakeClient().apply { forumError = "RPC 400: CHANNEL_FORUM_MISSING" }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(-1_000_000_000_005),
                    seedIsForum = true,
                    mainContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                assertEquals(1, client.forumCalls)
                assertEquals(1, client.historyCalls)
                assertFalse(store.state.isForum)
                assertFalse(store.state.loadingTopics)
                store.accept(DialogStore.Intent.Refresh)
                advanceUntilIdle()
                assertEquals(1, client.forumCalls)
                assertEquals(2, client.historyCalls)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun cancelledForumResetReleasesOwnerForPresenceRetry() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val gate = CompletableDeferred<Unit>()
            val client = FakeClient().apply { forumGate = gate }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(-1_000_000_000_123),
                    seedIsForum = true,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                store.accept(DialogStore.Intent.RefreshPresence)
                advanceUntilIdle()
                assertEquals(1, client.forumCalls)
                gate.cancel()
                advanceUntilIdle()
                assertFalse(store.state.loadingTopics)
                assertFalse(store.state.loading)

                client.forumGate = null
                store.accept(DialogStore.Intent.RefreshPresence)
                advanceUntilIdle()
                assertEquals(2, client.forumCalls)
                assertEquals(
                    "General",
                    store.state.topics
                        .single()
                        .title,
                )
            } finally {
                store.dispose()
            }
        }

    @Test
    fun senderProfileResultDoesNotOverwriteEmojiStatusReceivedWhileLoading() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val chatId = PeerId(5)
            val senderId = PeerId(1)
            val gate = CompletableDeferred<Unit>()
            val warmup =
                FakeWarmup().apply {
                    storedChats[chatId.value] =
                        Chat(chatId, "Group", isGroup = true, lastMessageId = 9)
                }
            val client =
                FakeClient().apply {
                    history = listOf(topicMessage(9).copy(senderName = "Sender"))
                    senderProfileGate = gate
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup,
                    sessionStore = null,
                    chatId = chatId,
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                assertEquals("Sender", store.state.senders[senderId]?.title)
                client.events.emit(MtprotoUpdate.PeerEmojiStatus(senderId, 77L))
                advanceUntilIdle()
                assertEquals(77L, store.state.senders[senderId]?.emojiStatusDocumentId)
                gate.complete(Unit)
                advanceUntilIdle()
                assertEquals(77L, store.state.senders[senderId]?.emojiStatusDocumentId)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun channelOpenedWithoutForumFlagProbesTopicsAndShowsTheList() =
        runBlocking {
            val client = FakeClient()
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(-(1_000_000_000_000L + 5)),
                    seedIsForum = null,
                    mainContext = Dispatchers.Unconfined,
                    markupContext = Dispatchers.Unconfined,
                ).create()
            assertEquals(1, client.forumCalls)
            assertEquals(0, client.historyCalls)
            assertTrue(store.state.isForum)
            assertTrue(store.state.showTopicList)
            assertEquals(
                "General",
                store.state.topics
                    .single()
                    .title,
            )
            store.dispose()
        }

    @Test
    fun channelOpenedWithoutForumFlagFallsBackToHistoryWhenNotAForum() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val client = FakeClient().apply { forumError = "RPC 400: CHANNEL_FORUM_MISSING" }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(-1_000_000_000_005),
                    seedIsForum = null,
                    mainContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                assertEquals(1, client.forumCalls)
                assertEquals(1, client.historyCalls)
                assertFalse(store.state.isForum)
                assertFalse(store.state.showTopicList)
                assertFalse(store.state.loadingTopics)
                store.accept(DialogStore.Intent.Refresh)
                advanceUntilIdle()
                assertEquals(1, client.forumCalls)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun probedNonForumChannelDoesNotInventACachedDialog() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val warmup = FakeWarmup()
            val client = FakeClient().apply { forumError = "RPC 400: CHANNEL_FORUM_MISSING" }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup,
                    sessionStore = null,
                    chatId = PeerId(-1_000_000_000_005),
                    seedIsForum = null,
                    mainContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                assertFalse(store.state.isForum)
                assertTrue(warmup.upsertedChats.isEmpty())
            } finally {
                store.dispose()
            }
        }

    @Test
    fun cachedNonForumRowSkipsTheTopicProbe() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val chatId = PeerId(-1_000_000_000_005)
            val warmup =
                FakeWarmup().apply {
                    storedChats[chatId.value] = Chat(id = chatId, title = "News", isChannel = true)
                }
            val client = FakeClient()
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup,
                    sessionStore = null,
                    chatId = chatId,
                    seedIsForum = null,
                    mainContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                assertEquals(0, client.forumCalls)
                assertEquals(1, client.historyCalls)
                assertFalse(store.state.showTopicList)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun topicRefreshUsesRepliesAndHeader() =
        runBlocking {
            val client = FakeClient()
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    threadTopMsgId = 42,
                    seedIsForum = true,
                    mainContext = Dispatchers.Unconfined,
                    markupContext = Dispatchers.Unconfined,
                ).create()
            assertEquals(1, client.repliesCalls)
            assertEquals(42, client.lastRepliesTop)
            assertEquals(0, client.historyCalls)
            assertEquals(listOf(42), client.topicsById)
            assertEquals("Bugs", store.state.title)
            assertEquals(0x6FB9F0, store.state.topicIconColor)
            assertFalse(store.state.showTopicList)
            store.dispose()
        }

    @Test
    fun commentThreadUsesRepliesWithoutForumHeader() =
        runBlocking {
            val client = FakeClient()
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    threadTopMsgId = 42,
                    seedIsForum = false,
                    mainContext = Dispatchers.Unconfined,
                    markupContext = Dispatchers.Unconfined,
                ).create()
            assertEquals(1, client.repliesCalls)
            assertEquals(42, client.lastRepliesTop)
            assertEquals(0, client.historyCalls)
            assertEquals(0, client.forumCalls)
            assertEquals(0, client.topicsByIdCalls)
            assertTrue(store.state.isCommentThread)
            assertFalse(store.state.isForum)
            assertEquals(null, store.state.error)
            store.dispose()
        }

    @Test
    fun topicHeaderForumMissingDoesNotSurfaceError() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val client = FakeClient().apply { topicsByIdError = "RPC 400: CHANNEL_FORUM_MISSING" }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    threadTopMsgId = 42,
                    seedIsForum = true,
                    mainContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                assertEquals(1, client.repliesCalls)
                assertEquals(1, client.topicsByIdCalls)
                assertEquals(null, store.state.error)
                assertTrue(store.state.messages.isNotEmpty())
            } finally {
                store.dispose()
            }
        }

    @Test
    fun sendInTopicPassesTopMsgIdOnReply() =
        runBlocking {
            val client = FakeClient()
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    threadTopMsgId = 42,
                    seedIsForum = true,
                    mainContext = Dispatchers.Unconfined,
                    markupContext = Dispatchers.Unconfined,
                ).create()
            store.accept(DialogStore.Intent.ReplyTo(client.topicMessage(9)))
            store.accept(DialogStore.Intent.DraftChanged("hi"))
            store.accept(DialogStore.Intent.Send())
            assertEquals(9, client.lastSendReply)
            assertEquals(42, client.lastSendTop)
            store.dispose()
        }

    @Test
    fun sendDropsUnsendableHeadingEntity() =
        runBlocking {
            val client = FakeClient()
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    mainContext = Dispatchers.Unconfined,
                    markupContext = Dispatchers.Unconfined,
                ).create()
            store.accept(DialogStore.Intent.DraftChanged("Title"))
            store.accept(
                DialogStore.Intent.SetDraftEntities(
                    listOf(
                        TextEntity("heading", 0, 5, "1"),
                        TextEntity("bold", 0, 5),
                    ),
                ),
            )
            store.accept(DialogStore.Intent.Send())
            val json = client.lastSendEntities
            assertTrue(json != null && json.contains("bold"))
            assertFalse(json!!.contains("heading"))
            assertEquals(0, client.emojiConfigCalls)
            assertTrue(client.emojiFreeCalls.isEmpty())
            store.dispose()
        }

    @Test
    fun customEmojiChecksDeduplicateDocumentsAndSkipFreeChecksForPremium() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            for (premium in listOf(false, true)) {
                val client = FakeClient()
                val store =
                    DialogStoreFactory(
                        DefaultStoreFactory(),
                        client,
                        warmup = null,
                        sessionStore = null,
                        chatId = PeerId(5),
                        mainContext = dispatcher,
                        markupContext = dispatcher,
                        isPremium = { premium },
                    ).create()
                try {
                    store.accept(DialogStore.Intent.DraftChanged("xx"))
                    store.accept(
                        DialogStore.Intent.SetDraftEntities(
                            listOf(
                                TextEntity("custom_emoji", 0, 1, "42"),
                                TextEntity("custom_emoji", 1, 1, "42"),
                            ),
                        ),
                    )
                    store.accept(DialogStore.Intent.Send())
                    assertEquals(1, client.emojiConfigCalls)
                    assertEquals(
                        if (premium) emptyList<Long>() else listOf(42L),
                        client.emojiFreeCalls,
                    )
                    assertEquals(
                        2,
                        org.monogram.core.models.TextEntities
                            .parse(client.lastSendEntities)
                            .size,
                    )
                } finally {
                    store.dispose()
                }
            }
        }

    @Test
    fun markReadUsesDiscussion() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val client = FakeClient()
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    threadTopMsgId = 42,
                    seedIsForum = true,
                    mainContext = dispatcher,
                ).create()
            store.accept(DialogStore.Intent.Refresh)
            advanceUntilIdle()
            store.accept(DialogStore.Intent.MarkRead)
            advanceTimeBy(3_000)
            advanceUntilIdle()
            assertEquals(42 to 9, client.lastDiscussionRead)
            assertEquals(0, client.readHistoryCalls)
            store.dispose()
        }

    @Test
    fun loadMoreTopicsPagesOffsets() =
        runBlocking {
            val client = FakeClient(topicCount = 3)
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = true,
                    mainContext = Dispatchers.Unconfined,
                    markupContext = Dispatchers.Unconfined,
                ).create()
            assertTrue(store.state.hasMoreTopics)
            store.accept(DialogStore.Intent.LoadMoreTopics)
            assertEquals(2, client.forumCalls)
            assertTrue(client.lastForumOffsetTopic > 0)
            store.dispose()
        }

    @Test
    fun deletedMessagesLeaveStateWithoutRepeatingCommittedDeletesAndPersistLiveDeletes() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            for (persisted in listOf(true, false)) {
                val chatId = PeerId(5)
                val client =
                    FakeClient().apply { history = listOf(topicMessage(10), topicMessage(9)) }
                val warmup = FakeWarmup()
                val store =
                    DialogStoreFactory(
                        DefaultStoreFactory(),
                        client,
                        warmup,
                        sessionStore = null,
                        chatId = chatId,
                        seedIsForum = false,
                        mainContext = dispatcher,
                        markupContext = dispatcher,
                    ).create()
                try {
                    advanceUntilIdle()
                    assertEquals(
                        setOf(9, 10),
                        store.state.messages
                            .map { it.id.id }
                            .toSet(),
                    )
                    assertTrue(warmup.bulkDeletes.isEmpty())
                    if (persisted) {
                        warmup.storedMessages[chatId.value] = listOf(client.topicMessage(9))
                    }
                    val deletion = MtprotoUpdate.MessagesDeleted(chatId, listOf(10))
                    assertFalse(deletion.persisted)
                    client.events.emit(deletion.copy(persisted = persisted))
                    advanceUntilIdle()
                    assertEquals(listOf(9), store.state.messages.map { it.id.id })
                    assertEquals(
                        if (persisted) emptyList() else listOf(chatId to listOf(10)),
                        warmup.bulkDeletes,
                    )
                    assertEquals(
                        listOf(9),
                        warmup.storedMessages[chatId.value].orEmpty().map { it.id.id },
                    )
                } finally {
                    store.dispose()
                }
            }
        }

    @Test
    fun incomingMessagesAreReadWithZeroUnreadCountAndDeduplicated() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val client = FakeClient()
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                client.events.emit(MtprotoUpdate.NewMessage(client.topicMessage(10)))
                yield()
                advanceUntilIdle()
                assertEquals(0, store.state.unreadCount)
                store.accept(DialogStore.Intent.MarkRead)
                advanceUntilIdle()
                assertEquals(listOf(10), client.readIds)
                assertEquals(10, store.state.readInboxMaxId)
                store.accept(DialogStore.Intent.MarkRead)
                advanceUntilIdle()
                repeat(3) {
                    client.events.emit(MtprotoUpdate.NewMessage(client.topicMessage(11)))
                    yield()
                    advanceUntilIdle()
                    store.accept(DialogStore.Intent.MarkRead)
                    advanceUntilIdle()
                }
                assertEquals(listOf(10, 11), client.readIds)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun failedReceiptRollsBackOptimisticReadAndCanBeRetried() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val client = FakeClient().apply { failRead = true }
            val persisted = mutableListOf<Int>()
            val cache =
                object : OfflineWarmup() {
                    override suspend fun markChatRead(
                        chatId: PeerId,
                        maxId: Int,
                    ) {
                        persisted += maxId
                    }
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = cache,
                    sessionStore = null,
                    chatId = PeerId(5),
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                client.events.emit(MtprotoUpdate.NewMessage(client.topicMessage(10)))
                store.accept(DialogStore.Intent.MarkRead)
                advanceUntilIdle()
                assertEquals(listOf(10), client.readIds)
                assertEquals(0, store.state.readInboxMaxId)
                assertTrue(persisted.isEmpty())
                client.failRead = false
                store.accept(DialogStore.Intent.MarkRead)
                advanceUntilIdle()
                assertEquals(listOf(10, 10), client.readIds)
                assertEquals(listOf(10), persisted)
                assertEquals(10, store.state.readInboxMaxId)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun newReceiptWaitsForInFlightRequestWithoutCancellingIt() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val gate = CompletableDeferred<Unit>()
            val client =
                FakeClient().apply {
                    readGate = gate
                    history = listOf(topicMessage(10))
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                store.accept(DialogStore.Intent.MarkRead)
                client.events.emit(MtprotoUpdate.NewMessage(client.topicMessage(11)))
                advanceUntilIdle()
                store.accept(DialogStore.Intent.MarkRead)
                // The first receipt is in flight and already applied optimistically (badge cleared).
                assertEquals(listOf(10), client.readIds)
                assertEquals(10, store.state.readInboxMaxId)
                gate.complete(Unit)
                advanceUntilIdle()
                assertEquals(listOf(10, 11), client.readIds)
                assertEquals(11, store.state.readInboxMaxId)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun visibleReadAtOlderEndAcknowledgesOnlyMessagesOnScreen() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val client =
                FakeClient().apply {
                    history = listOf(topicMessage(12), topicMessage(11), topicMessage(10))
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                // 12 is loaded but off screen at the older end: only 11 may be acknowledged.
                store.accept(
                    DialogStore.Intent.VisibleRead(
                        11,
                        atLiveEdge =
                            isHistoryLiveEdge(
                                firstVisibleIndex = 1,
                                canScrollBackward = true,
                            ),
                    ),
                )
                advanceUntilIdle()
                assertEquals(
                    "reads=${client.readIds} messages=${store.state.messages.map { it.id.id }}",
                    listOf(11),
                    client.readIds,
                )
                assertEquals(11, store.state.readInboxMaxId)
                assertEquals(1, store.state.unreadCount)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun visibleReadAtLiveEdgeAcknowledgesTheWholePageEvenWhenClipped() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val client = FakeClient()
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                client.events.emit(
                    MtprotoUpdate.NewMessage(
                        client.topicMessage(10).copy(senderId = null),
                    ),
                )
                client.events.emit(
                    MtprotoUpdate.NewMessage(
                        client.topicMessage(11).copy(senderId = null),
                    ),
                )
                client.events.emit(
                    MtprotoUpdate.NewMessage(
                        client.topicMessage(12).copy(senderId = null),
                    ),
                )
                store.accept(DialogStore.Intent.VisibleRead(11, atLiveEdge = true))
                advanceUntilIdle()
                assertEquals(
                    "reads=${client.readIds} messages=${store.state.messages.map { it.id.id }}",
                    listOf(12),
                    client.readIds,
                )
                assertEquals(12, store.state.readInboxMaxId)
                assertEquals(0, store.state.unreadCount)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun visibleReadAtLiveEdgeAcknowledgesNewestAndSkipsDebounce() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val client = FakeClient()
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                client.events.emit(MtprotoUpdate.NewMessage(client.topicMessage(10)))
                client.events.emit(MtprotoUpdate.NewMessage(client.topicMessage(11)))
                yield()
                advanceUntilIdle()
                // Partial receipt first, then the user reaches the bottom before it is sent.
                store.accept(DialogStore.Intent.VisibleRead(10))
                assertTrue(client.readIds.isEmpty())
                store.accept(DialogStore.Intent.VisibleRead(11))
                advanceUntilIdle()
                assertEquals(listOf(11), client.readIds)
                assertEquals(11, store.state.readInboxMaxId)
                assertEquals(0, store.state.unreadCount)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun visibleReadDebouncesWhileScrolling() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val client =
                FakeClient().apply {
                    history = listOf(topicMessage(11), topicMessage(10))
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                store.accept(DialogStore.Intent.VisibleRead(10))
                advanceTimeBy(200)
                assertTrue(client.readIds.isEmpty())
                // A later message extends the pending receipt instead of sending a stale one.
                store.accept(DialogStore.Intent.VisibleRead(11))
                advanceUntilIdle()
                assertEquals(
                    "reads=${client.readIds} messages=${store.state.messages.map { it.id.id }}",
                    listOf(11),
                    client.readIds,
                )
            } finally {
                store.dispose()
            }
        }

    @Test
    fun draftChangedSkipsIdenticalStateAndSendsTypingOnce() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val client = FakeClient()
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                store.accept(DialogStore.Intent.DraftChanged("a"))
                store.accept(DialogStore.Intent.DraftChanged("ab"))
                assertEquals("ab", store.state.draft)
                val after = store.state
                store.accept(DialogStore.Intent.DraftChanged("ab"))
                assertTrue(store.state === after)
                assertTrue(client.typingSent.isEmpty())
                advanceTimeBy(400)
                advanceUntilIdle()
                assertEquals(listOf(true), client.typingSent)
                store.accept(DialogStore.Intent.DraftChanged(""))
                advanceUntilIdle()
                assertEquals(listOf(true, false), client.typingSent)
                assertEquals("", store.state.draft)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun contactTypingSkipsOfflineUsersButNotGroupsOrRecent() {
        assertFalse(contactTypingNeeded(false, false, "last_week", null, 1_000_000L))
        assertFalse(contactTypingNeeded(false, false, "offline", 1L, 1_000_000_000L))
        assertTrue(contactTypingNeeded(false, false, "recently", null, 1_000_000L))
        assertTrue(contactTypingNeeded(false, false, null, null, 1_000_000L))
        assertTrue(contactTypingNeeded(true, false, "last_week", null, 1_000_000L))
        val now = 1_700_000_000_000L
        assertTrue(contactTypingNeeded(false, false, "online", now / 1000L, now))
        assertFalse(contactTypingNeeded(false, false, "online", now / 1000L - 31, now))
    }

    @Test
    fun offlineContactDoesNotSendTyping() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val client = FakeClient().apply { profileUsername = "ada" }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                client.events.emit(MtprotoUpdate.PeerStatus(PeerId(5), "last_week", null))
                advanceUntilIdle()
                assertEquals("last_week", store.state.peerStatus)
                store.accept(DialogStore.Intent.DraftChanged("a"))
                advanceTimeBy(400)
                advanceUntilIdle()
                assertEquals(emptyList<Boolean>(), client.typingSent)

                client.events.emit(MtprotoUpdate.PeerStatus(PeerId(5), "recently", null))
                advanceUntilIdle()
                store.accept(DialogStore.Intent.DraftChanged("ab"))
                advanceTimeBy(400)
                advanceUntilIdle()
                assertEquals(listOf(true), client.typingSent)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun replyKeyboardTextSendsAndCallbackStoresAnswer() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val keyboard =
                org.monogram.core.models.ReplyMarkup(
                    kind = org.monogram.core.models.ReplyMarkupKind.Keyboard,
                    rows =
                        listOf(
                            listOf(
                                org.monogram.core.models.ReplyButton(
                                    org.monogram.core.models.ReplyButtonType.Text,
                                    "Yes",
                                ),
                            ),
                        ),
                    singleUse = true,
                )
            val client =
                FakeClient().apply {
                    history =
                        listOf(
                            topicMessage(4).copy(replyMarkup = keyboard),
                        )
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                assertEquals(
                    "Yes",
                    org.monogram.core.models.ReplyMarkups
                        .latestBotKeyboard(store.state.messages)
                        ?.rows
                        ?.single()
                        ?.single()
                        ?.text,
                )
                store.accept(
                    DialogStore.Intent.BotButton(
                        messageId = 0,
                        button = keyboard.rows.single().single(),
                        fromKeyboard = true,
                    ),
                )
                advanceUntilIdle()
                assertEquals("Yes", client.lastSendText)
                assertEquals(
                    org.monogram.core.models.ReplyMarkups
                        .serialize(keyboard),
                    store.state.keyboardDismissedKey,
                )
                store.accept(
                    DialogStore.Intent.BotButton(
                        messageId = 4,
                        button =
                            org.monogram.core.models.ReplyButton(
                                org.monogram.core.models.ReplyButtonType.Callback,
                                "Go",
                                dataHex = "6162",
                            ),
                        fromKeyboard = false,
                    ),
                )
                advanceUntilIdle()
                assertEquals(4 to "6162", client.lastCallback)
                assertEquals("pong", store.state.botNotice)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun reactionViewerPagesLoadBeyondFiftyPreserveRowsOnFailureAndRetrySameCursor() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val client = FakeClient().apply { history = listOf(topicMessage(8)) }

            fun rows(range: IntRange) =
                range.map {
                    org.monogram.core.models.MessageViewer(
                        PeerId(it.toLong()),
                        100,
                        title = "Fixture $it",
                        emoticon = "👍",
                    )
                }
            client.viewerPageResult =
                Outcome.Ok(
                    org.monogram.core.models.MessageViewerPage(
                        rows(1..50),
                        60,
                        "opaque+/=second",
                    ),
                )
            val gate = CompletableDeferred<Unit>()
            client.viewerPageGate = gate
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    null,
                    null,
                    PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                store.accept(DialogStore.Intent.LoadReactionUsers(8))
                store.accept(
                    DialogStore.Intent.LoadReactionUsers(
                        8,
                    ),
                )
                assertEquals(listOf(null), client.viewerPageOffsets)
                gate.complete(Unit)
                advanceUntilIdle()
                assertEquals(50, store.state.reactionUsers[8]?.size)
                client.viewerPageResult = Outcome.Err("RPC 500: INTERNAL")
                store.accept(DialogStore.Intent.LoadReactionUsers(8))
                advanceUntilIdle()
                assertEquals(50, store.state.reactionUsers[8]?.size)
                assertTrue(store.state.reactionPages[8]!!.failed)
                client.viewerPageResult =
                    Outcome.Ok(
                        org.monogram.core.models
                            .MessageViewerPage(rows(50..60), 60, null),
                    )
                store.accept(DialogStore.Intent.LoadReactionUsers(8))
                advanceUntilIdle()
                assertEquals(60, store.state.reactionUsers[8]?.size)
                assertEquals(
                    listOf(null, "opaque+/=second", "opaque+/=second"),
                    client.viewerPageOffsets,
                )
                assertFalse(store.state.reactionPages[8]!!.failed)
                store.accept(DialogStore.Intent.LoadReactionUsers(8))
                advanceUntilIdle()
                assertEquals(3, client.viewerPageOffsets.size)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun pollViewerPagesRequirePublicPollAndRejectRepeatedCursorWithoutLosingRows() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val client =
                FakeClient().apply {
                    history =
                        listOf(
                            topicMessage(8).copy(
                                mediaKind = "poll",
                                fileName = """{"q":"Public","o":1,"a":[]}""",
                            ),
                            topicMessage(9).copy(
                                mediaKind = "poll",
                                fileName = """{"q":"Private","a":[]}""",
                            ),
                        )
                }
            val viewer =
                org.monogram.core.models
                    .MessageViewer(PeerId(7), 100, pollOptionHex = listOf("00ff"))
            client.viewerPageResult =
                Outcome.Ok(
                    org.monogram.core.models
                        .MessageViewerPage(listOf(viewer), 2, "next"),
                )
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    null,
                    null,
                    PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                store.accept(DialogStore.Intent.LoadPollVoters(9))
                advanceUntilIdle()
                assertTrue(client.viewerPageOffsets.isEmpty())
                store.accept(DialogStore.Intent.LoadPollVoters(8))
                advanceUntilIdle()
                assertEquals(
                    listOf("00ff"),
                    store.state.pollVoters[8]!!
                        .single()
                        .pollOptionHex,
                )
                store.accept(DialogStore.Intent.LoadPollVoters(8))
                advanceUntilIdle()
                assertTrue(store.state.pollVoterPages[8]!!.failed)
                assertEquals(1, store.state.pollVoters[8]!!.size)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun pollPushCoalescesReadsAndPreservesExactLongIdentity() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val client = FakeClient()
            val before =
                client.topicMessage(8).copy(
                    mediaKind = "poll",
                    fileName = """{"q":"Fixture","id":"9223372036854775807","n":0,"a":[]}""",
                )
            val after =
                before.copy(fileName = """{"q":"Fixture","id":"9223372036854775807","n":12,"a":[]}""")
            val gate = CompletableDeferred<Unit>()
            client.history = listOf(before)
            client.pollRead = Outcome.Ok(after)
            client.pollReadGate =
                gate
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                client.events.emit(MtprotoUpdate.PollChanged(123))
                assertEquals(0, client.pollReadCalls)
                client.events.emit(MtprotoUpdate.PollChanged(Long.MAX_VALUE))
                client.events.emit(MtprotoUpdate.PollChanged(Long.MAX_VALUE))
                client.events.emit(MtprotoUpdate.PollChanged(Long.MAX_VALUE))
                assertEquals(1, client.pollReadCalls)
                gate.complete(Unit)
                advanceUntilIdle()
                assertEquals(2, client.pollReadCalls)
                assertEquals(
                    after.fileName,
                    store.state.messages
                        .single { it.id.id == 8 }
                        .fileName,
                )
                assertEquals(0, client.pollVoteCalls)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun latePollPushReadCannotReplaceNewerMessageEdit() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val client = FakeClient()
            val before =
                client
                    .topicMessage(8)
                    .copy(
                        mediaKind = "poll",
                        fileName = """{"q":"Fixture","id":"123","n":0,"a":[]}""",
                    )
            val newer = before.copy(fileName = """{"q":"Fixture","id":"123","n":20,"a":[]}""")
            val gate = CompletableDeferred<Unit>()
            client.history = listOf(before)
            client.pollRead = Outcome.Ok(before)
            client.pollReadGate =
                gate
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                client.events.emit(MtprotoUpdate.PollChanged(123))
                client.events.emit(MtprotoUpdate.MessageEdited(newer))
                gate.complete(Unit)
                advanceUntilIdle()
                assertEquals(
                    newer.fileName,
                    store.state.messages
                        .single { it.id.id == 8 }
                        .fileName,
                )
            } finally {
                store.dispose()
            }
        }

    @Test
    fun closePollRequiresCreatorAndReconcilesUncertainEditWithoutReplay() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val client = FakeClient()
            val before =
                client.topicMessage(8).copy(
                    mediaKind = "poll",
                    fileName = """{"q":"Fixture","creator":1,"a":[{"t":"A","o":"00"}]}""",
                )
            val after =
                before.copy(fileName = """{"q":"Fixture","creator":1,"x":1,"a":[{"t":"A","o":"00"}]}""")
            val gate = CompletableDeferred<Unit>()
            client.history = listOf(before)
            client.pollRead = Outcome.Ok(after)
            client.pollCloseGate = gate
            client.pollCloseResult = Outcome.Err("RPC 500: INTERNAL")
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                store.accept(DialogStore.Intent.ClosePoll(8))
                store.accept(DialogStore.Intent.ClosePoll(8))
                store.accept(DialogStore.Intent.VotePoll(8, listOf(byteArrayOf(0))))
                assertEquals(1, client.pollCloseCalls)
                assertEquals(0, client.pollVoteCalls)
                assertEquals(
                    before.fileName,
                    store.state.messages
                        .single { it.id.id == 8 }
                        .fileName,
                )
                gate.complete(Unit)
                advanceUntilIdle()
                assertEquals(
                    after.fileName,
                    store.state.messages
                        .single { it.id.id == 8 }
                        .fileName,
                )
                assertNotNull(store.state.error)
                store.accept(DialogStore.Intent.ClosePoll(8))
                advanceUntilIdle()
                assertEquals(1, client.pollCloseCalls)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun closePollRejectsNonCreatorWithoutNetwork() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val client =
                FakeClient().apply {
                    history =
                        listOf(
                            topicMessage(8).copy(
                                mediaKind = "poll",
                                outgoing = true,
                                fileName = """{"q":"Fixture","a":[{"t":"A","o":"00"}]}""",
                            ),
                        )
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                store.accept(DialogStore.Intent.ClosePoll(8))
                advanceUntilIdle()
                assertEquals(0, client.pollCloseCalls)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun answeredPollWithRevotingDisabledNeverCallsVoteRpc() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val client =
                FakeClient().apply {
                    history =
                        listOf(
                            topicMessage(8).copy(
                                mediaKind = "poll",
                                fileName = """{"q":"Fixture","r":1,"a":[{"t":"A","o":"00","c":true},{"t":"B","o":"01"}]}""",
                            ),
                        )
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                store.accept(DialogStore.Intent.VotePoll(8, emptyList()))
                store.accept(DialogStore.Intent.VotePoll(8, listOf(byteArrayOf(1))))
                advanceUntilIdle()
                assertEquals(0, client.pollVoteCalls)
                assertTrue(store.state.pollVotesInFlight.isEmpty())
            } finally {
                store.dispose()
            }
        }

    @Test
    fun pollVoteWaitsForAuthoritativeReadAndSuppressesConcurrentSubmission() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val before =
                FakeClient().topicMessage(8).copy(
                    mediaKind = "poll",
                    fileName = """{"q":"Fixture","m":true,"a":[{"t":"A","o":"00ff","c":false}]}""",
                )
            val after =
                before.copy(fileName = """{"q":"Fixture","m":true,"n":12,"a":[{"t":"A","o":"00ff","c":true,"v":12}]}""")
            val gate = CompletableDeferred<Unit>()
            val client =
                FakeClient().apply {
                    history = listOf(before)
                    pollRead = Outcome.Ok(after)
                    pollVoteGate = gate
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                val bytes = byteArrayOf(0, -1)
                store.accept(DialogStore.Intent.VotePoll(8, listOf(bytes)))
                bytes[0] = 12
                assertTrue(8 in store.state.pollVotesInFlight)
                assertEquals(
                    before.fileName,
                    store.state.messages
                        .single { it.id.id == 8 }
                        .fileName,
                )
                store.accept(DialogStore.Intent.VotePoll(8, listOf(byteArrayOf(0, -1))))
                assertEquals(1, client.pollVoteCalls)
                gate.complete(Unit)
                advanceUntilIdle()
                assertEquals(listOf<Byte>(0, -1), client.pollOptions.single().toList())
                assertEquals(
                    after.fileName,
                    store.state.messages
                        .single { it.id.id == 8 }
                        .fileName,
                )
                assertTrue(store.state.pollVotesInFlight.isEmpty())
            } finally {
                store.dispose()
            }
        }

    @Test
    fun failedPollVoteReconcilesByReadingWithoutReplayingMutation() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val before =
                FakeClient().topicMessage(8).copy(
                    mediaKind = "poll",
                    fileName = """{"q":"Fixture","a":[{"t":"A","o":"00","c":true}]}""",
                )
            val after =
                before.copy(fileName = """{"q":"Fixture","a":[{"t":"A","o":"00","c":false}]}""")
            val client =
                FakeClient().apply {
                    history = listOf(before)
                    pollRead = Outcome.Ok(after)
                    pollVoteResult =
                        Outcome.Err("RPC 500: INTERNAL")
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                store.accept(DialogStore.Intent.VotePoll(8, emptyList()))
                advanceUntilIdle()
                assertEquals(1, client.pollVoteCalls)
                assertTrue(client.pollOptions.isEmpty())
                assertEquals(
                    after.fileName,
                    store.state.messages
                        .single { it.id.id == 8 }
                        .fileName,
                )
                assertNotNull(store.state.error)
                assertTrue(store.state.pollVotesInFlight.isEmpty())
            } finally {
                store.dispose()
            }
        }

    @Test
    fun deletedPollReadRemovesMessageAfterVote() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val client =
                FakeClient().apply {
                    history =
                        listOf(
                            topicMessage(8).copy(
                                mediaKind = "poll",
                                fileName = """{"q":"Fixture","a":[{"t":"A","o":"00"}]}""",
                            ),
                        )
                    pollRead = Outcome.Ok(null)
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                store.accept(DialogStore.Intent.VotePoll(8, listOf(byteArrayOf(0))))
                advanceUntilIdle()
                assertEquals(1, client.pollVoteCalls)
                assertFalse(store.state.messages.any { it.id.id == 8 })
                assertTrue(store.state.pollVotesInFlight.isEmpty())
            } finally {
                store.dispose()
            }
        }

    @Test
    fun checklistFailurePreservesAuthoritativeStateAndSerializesAppendWithToggle() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val gate = CompletableDeferred<Unit>()
            val list =
                org.monogram.core.models.Checklist(
                    "Fixture",
                    othersCanComplete = true,
                    othersCanAppend = true,
                    items =
                        listOf(
                            org.monogram.core.models
                                .ChecklistItem(1, "Item"),
                        ),
                )
            val client =
                FakeClient().apply {
                    history = listOf(topicMessage(8).copy(mediaKind = "todo", checklist = list))
                    todoGate = gate
                    todoResult = Outcome.Err("RPC 500: INTERNAL")
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    null,
                    null,
                    PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                store.accept(DialogStore.Intent.ToggleChecklist(8, 1))
                assertTrue(8 in store.state.checklistMutations)
                assertFalse(
                    store.state.messages
                        .single { it.id.id == 8 }
                        .checklist!!
                        .items
                        .single()
                        .done,
                )
                store.accept(DialogStore.Intent.ToggleChecklist(8, 1))
                store.accept(DialogStore.Intent.AppendChecklistItems(8, 2, listOf("New")))
                assertEquals(1, client.todoCalls)
                gate.complete(Unit)
                advanceUntilIdle()
                assertFalse(
                    store.state.messages
                        .single { it.id.id == 8 }
                        .checklist!!
                        .items
                        .single()
                        .done,
                )
                assertTrue(store.state.checklistMutations.isEmpty())
                assertNotNull(store.state.error)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun checklistAppendChecksAccessAndFreshItemIdsAndRefreshesServerList() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val list =
                org.monogram.core.models.Checklist(
                    "Fixture",
                    othersCanAppend = true,
                    items =
                        listOf(
                            org.monogram.core.models
                                .ChecklistItem(1, "Item"),
                        ),
                )
            val client =
                FakeClient().apply {
                    history =
                        listOf(
                            topicMessage(8).copy(mediaKind = "todo", checklist = list),
                            topicMessage(9).copy(
                                mediaKind = "todo",
                                checklist = list.copy(othersCanAppend = false),
                            ),
                        )
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    null,
                    null,
                    PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                store.accept(DialogStore.Intent.AppendChecklistItems(9, 2, listOf("Denied")))
                store.accept(DialogStore.Intent.AppendChecklistItems(8, 1, listOf("Stale")))
                store.accept(
                    DialogStore.Intent.AppendChecklistItems(
                        8,
                        Int.MAX_VALUE,
                        listOf("Overflow", "Overflow"),
                    ),
                )
                advanceUntilIdle()
                assertEquals(0, client.todoCalls)
                store.accept(DialogStore.Intent.AppendChecklistItems(8, 2, listOf(" New ", " ")))
                advanceUntilIdle()
                assertEquals(Triple(8, 2, listOf("New")), client.lastTodoAppend)
                assertEquals(
                    listOf("Item", "New"),
                    store.state.messages
                        .first { it.id.id == 8 }
                        .checklist!!
                        .items
                        .map { it.text },
                )
                store.accept(DialogStore.Intent.AppendChecklistItems(8, 2, listOf("Stale again")))
                advanceUntilIdle()
                assertEquals(1, client.todoCalls)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun toggleChecklistCompletesItem() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val checklist =
                org.monogram.core.models.Checklist(
                    title = "Shop",
                    othersCanComplete = true,
                    items =
                        listOf(
                            org.monogram.core.models
                                .ChecklistItem(1, "Milk", done = false),
                            org.monogram.core.models
                                .ChecklistItem(2, "Eggs", done = true),
                        ),
                )
            val client =
                FakeClient().apply {
                    history =
                        listOf(topicMessage(8).copy(mediaKind = "todo", checklist = checklist))
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                store.accept(DialogStore.Intent.ToggleChecklist(8, 1))
                advanceUntilIdle()
                assertEquals(8, client.lastTodoToggle?.first)
                assertEquals(listOf(1), client.lastTodoToggle?.second)
                assertEquals(emptyList<Int>(), client.lastTodoToggle?.third)
                val updated =
                    store.state.messages
                        .single { it.id.id == 8 }
                        .checklist
                requireNotNull(updated)
                assertTrue(updated.items[0].done)
                store.accept(DialogStore.Intent.ToggleChecklist(8, 2))
                advanceUntilIdle()
                assertEquals(8, client.lastTodoToggle?.first)
                assertEquals(emptyList<Int>(), client.lastTodoToggle?.second)
                assertEquals(listOf(2), client.lastTodoToggle?.third)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun attachAndEmojiPanelIntentsSwitchTabsAndInsertEmoji() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val client = FakeClient()
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                store.accept(DialogStore.Intent.ToggleAttachSheet)
                assertEquals(ComposerPanels.ATTACH, store.state.composerPanel)
                // Closing is idempotent: a second close must not re-open the panel behind a scrim.
                store.accept(DialogStore.Intent.CloseAttachSheet)
                assertEquals(null, store.state.composerPanel)
                store.accept(DialogStore.Intent.CloseAttachSheet)
                assertEquals(null, store.state.composerPanel)
                store.accept(DialogStore.Intent.ToggleAttachSheet)
                assertEquals(ComposerPanels.ATTACH, store.state.composerPanel)
                store.accept(DialogStore.Intent.CloseAttachSheet)
                assertEquals(null, store.state.composerPanel)
                store.accept(DialogStore.Intent.SetEmojiTab(ComposerPanels.TAB_GIFS))
                advanceUntilIdle()
                assertEquals(ComposerPanels.EMOJI, store.state.composerPanel)
                assertEquals(ComposerPanels.TAB_GIFS, store.state.emojiTab)
                assertTrue(store.state.gifPickerOpen)
                store.accept(DialogStore.Intent.SetEmojiTab(ComposerPanels.TAB_STICKERS))
                advanceUntilIdle()
                assertEquals(ComposerPanels.TAB_STICKERS, store.state.emojiTab)
                store.accept(DialogStore.Intent.InsertEmoji("😀"))
                assertTrue(store.state.draft.endsWith("😀"))
                val clip =
                    kotlin.io.path.createTempFile(suffix = ".mp4").toFile().apply {
                        writeBytes(byteArrayOf(1, 2, 3, 4))
                    }
                store.accept(DialogStore.Intent.SendUpload(clip.absolutePath, "video"))
                advanceUntilIdle()
                assertEquals(clip.absolutePath, client.lastUpload?.path)
                assertEquals("video", client.lastUpload?.kind)
                assertEquals(null, store.state.composerPanel)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun savedGifsUseProcessCacheOnSecondOpen() =
        runTest {
            SavedGifMemory.clear()
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val client = FakeClient()
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                store.accept(DialogStore.Intent.SetEmojiTab(ComposerPanels.TAB_GIFS))
                advanceUntilIdle()
                assertEquals(1, client.savedGifCalls)
                assertEquals(
                    11L,
                    store.state.savedGifs
                        .single()
                        .documentId,
                )
                assertEquals(false, store.state.savedGifsError)
                store.accept(DialogStore.Intent.SetEmojiTab(ComposerPanels.TAB_STICKERS))
                store.accept(DialogStore.Intent.SetEmojiTab(ComposerPanels.TAB_GIFS))
                advanceUntilIdle()
                assertEquals(1, client.savedGifCalls)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun pickerCatalogsAreOnInitialStateBeforeAnySchedulerWork() =
        runTest {
            StickerCatalogMemory.clear()
            SavedGifMemory.clear()
            val dispatcher = StandardTestDispatcher(testScheduler)
            val client = FakeClient()
            val meta = FakeMeta()
            val diskGif =
                org.monogram.core.models.SavedGif(
                    documentId = 5L,
                    cacheKey = "gif:5",
                    thumbCacheKey = "gif:5:thumb",
                )
            val pack =
                StickerPack(
                    id = 9L,
                    title = "Cats",
                    shortName = "cats",
                    count = 1,
                    isEmoji = false,
                    previewDocumentIds = listOf(42L),
                    accessHash = 11L,
                )
            meta.values["picker.stickers"] =
                PickerDisk.encodeCatalog(
                    StickerCatalogSnapshot(7L, listOf(pack)),
                )
            meta.values["picker.gifs"] = PickerDisk.encodeGifs(listOf(diskGif))
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = meta,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                assertEquals(listOf(9L), store.state.stickerSets.map { it.id })
                assertEquals(true, store.state.stickerSetsLoaded)
                assertEquals(
                    5L,
                    store.state.savedGifs
                        .single()
                        .documentId,
                )
                assertEquals(true, store.state.savedGifsLoaded)
                assertEquals(0, client.stickerCatalogCalls)
                assertEquals(0, client.savedGifCalls)
            } finally {
                store.dispose()
                StickerCatalogMemory.clear()
                SavedGifMemory.clear()
            }
        }

    @Test
    fun pickerCatalogsHydrateFromDiskOnStoreStart() =
        runTest {
            StickerCatalogMemory.clear()
            SavedGifMemory.clear()
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val client = FakeClient()
            val meta = FakeMeta()
            val diskGif =
                org.monogram.core.models.SavedGif(
                    documentId = 5L,
                    cacheKey = "gif:5",
                    thumbCacheKey = "gif:5:thumb",
                )
            client.savedGifs = listOf(diskGif)
            val pack =
                StickerPack(
                    id = 9L,
                    title = "Cats",
                    shortName = "cats",
                    count = 1,
                    isEmoji = false,
                    previewDocumentIds = listOf(42L),
                    accessHash = 11L,
                )
            meta.values["picker.stickers"] =
                PickerDisk.encodeCatalog(
                    StickerCatalogSnapshot(7L, listOf(pack)),
                )
            meta.values["picker.gifs"] = PickerDisk.encodeGifs(listOf(diskGif))
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = meta,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                assertEquals(listOf(9L), store.state.stickerSets.map { it.id })
                assertEquals(true, store.state.stickerSetsLoaded)
                assertEquals(
                    5L,
                    store.state.savedGifs
                        .single()
                        .documentId,
                )
                assertEquals(true, store.state.savedGifsLoaded)
                advanceUntilIdle()
                assertEquals(1, client.stickerCatalogCalls)
                assertEquals(7L, client.lastStickerHash)
                assertEquals(1, client.savedGifCalls)
                store.accept(DialogStore.Intent.SetEmojiTab(ComposerPanels.TAB_STICKERS))
                store.accept(DialogStore.Intent.SetEmojiTab(ComposerPanels.TAB_GIFS))
                advanceUntilIdle()
                assertEquals(1, client.stickerCatalogCalls)
                assertEquals(1, client.savedGifCalls)
            } finally {
                store.dispose()
                StickerCatalogMemory.clear()
                SavedGifMemory.clear()
            }
        }

    @Test
    fun stickerCatalogUsesProcessCacheOnSecondOpen() =
        runTest {
            StickerCatalogMemory.clear()
            StickerPackMemory.clear()
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val client = FakeClient()
            val first =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                first.accept(DialogStore.Intent.SetEmojiTab(ComposerPanels.TAB_STICKERS))
                advanceUntilIdle()
                assertEquals(1, client.stickerCatalogCalls)
                assertEquals(0L, client.lastStickerHash)
                assertEquals(listOf(9L), first.state.stickerSets.map { it.id })
                first.accept(DialogStore.Intent.OpenStickerPack(9L, 11L))
                advanceUntilIdle()
                assertEquals(1, client.stickerSetCalls)
                assertEquals(listOf(42L), first.state.loadedStickerPacks[9L]?.previewDocumentIds)
            } finally {
                first.dispose()
            }
            val second =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(6),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                assertEquals(listOf(9L), second.state.stickerSets.map { it.id })
                assertEquals(listOf(42L), second.state.loadedStickerPacks[9L]?.previewDocumentIds)
                second.accept(DialogStore.Intent.SetEmojiTab(ComposerPanels.TAB_STICKERS))
                second.accept(DialogStore.Intent.OpenStickerPack(9L, 11L))
                advanceUntilIdle()
                assertEquals(1, client.stickerCatalogCalls)
                assertEquals(1, client.stickerSetCalls)
            } finally {
                second.dispose()
            }
        }

    @Test
    fun diskStickerPackStillFetchesNativeLocationsOnce() =
        runTest {
            StickerCatalogMemory.clear()
            StickerPackMemory.clear()
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val client = FakeClient()
            val meta = FakeMeta()
            val catalog =
                PickerDisk.encodeCatalog(
                    StickerCatalogSnapshot(0L, listOf(client.loadedPack)),
                )
            meta.values["picker.pack.9"] =
                catalog.substringAfter("\"sets\":[").substringBeforeLast("]")
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = meta,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                store.accept(DialogStore.Intent.OpenStickerPack(9L, 11L))
                advanceUntilIdle()
                assertEquals(listOf(42L), store.state.loadedStickerPacks[9L]?.previewDocumentIds)
                assertEquals(1, client.stickerSetCalls)
                store.accept(DialogStore.Intent.OpenStickerPack(9L, 11L))
                advanceUntilIdle()
                assertEquals(1, client.stickerSetCalls)
            } finally {
                store.dispose()
                StickerPackMemory.clear()
            }
        }

    @Test
    fun openedStickerPackTracksLoadingAndLoadsEmojiOrStickers() =
        runTest {
            StickerCatalogMemory.clear()
            StickerPackMemory.clear()
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val gate = CompletableDeferred<Unit>()
            val client = FakeClient().apply { stickerSetGate = gate }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                store.accept(DialogStore.Intent.OpenStickerPack(9L, 11L))
                advanceUntilIdle()
                // While the pack is in flight the menu has to show a placeholder, not an empty grid.
                assertTrue(9L in store.state.loadingStickerPackIds)
                assertTrue(store.state.failedStickerPackIds.isEmpty())

                gate.complete(Unit)
                advanceUntilIdle()
                assertFalse(9L in store.state.loadingStickerPackIds)
                assertTrue(store.state.failedStickerPackIds.isEmpty())
                assertEquals(listOf(42L), store.state.loadedStickerPacks[9L]?.previewDocumentIds)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun failedStickerPackLeavesThePlaceholderAndOffersRetry() =
        runTest {
            StickerCatalogMemory.clear()
            StickerPackMemory.clear()
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val client = FakeClient().apply { stickerSetError = "STICKER_SET_INVALID" }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                store.accept(DialogStore.Intent.OpenStickerPack(9L, 11L))
                advanceUntilIdle()
                assertFalse(9L in store.state.loadingStickerPackIds)
                // A failed pack must stop shimmering forever and become retryable.
                assertTrue(9L in store.state.failedStickerPackIds)
                assertFalse(store.state.loadedStickerPacks.containsKey(9L))

                // Retrying the same pack clears the failure and loads it.
                client.stickerSetError = null
                store.accept(DialogStore.Intent.OpenStickerPack(9L, 11L))
                advanceUntilIdle()
                assertTrue(store.state.failedStickerPackIds.isEmpty())
                assertEquals(listOf(42L), store.state.loadedStickerPacks[9L]?.previewDocumentIds)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun inlineGifQueryResolvesDebouncesAndSends() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val client = FakeClient()
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                store.accept(DialogStore.Intent.DraftChanged("@gif cats"))
                testScheduler.runCurrent()
                assertEquals(null, client.lastInlineQuery)
                assertEquals(null, store.state.inlineQuery)
                assertEquals(false, store.state.inlineLoading)
                advanceTimeBy(300)
                advanceUntilIdle()
                assertEquals("gif", client.lastResolve)
                assertEquals("cats", client.lastInlineQuery)
                assertEquals(true, store.state.inlineResults?.gallery)
                assertEquals(
                    "gif-1",
                    store.state.inlineResults
                        ?.results
                        ?.single()
                        ?.id,
                )
                store.accept(DialogStore.Intent.SendInlineResult("gif-1"))
                advanceUntilIdle()
                assertEquals("gif-1", client.lastInlineSend)
                assertEquals("", store.state.draft)
                assertEquals(null, store.state.inlineQuery)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun inlinePicGallerySendsWithoutDocumentId() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val client = FakeClient().apply { inlineGalleryKind = "photo" }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                store.accept(DialogStore.Intent.DraftChanged("@pic hi"))
                advanceTimeBy(300)
                advanceUntilIdle()
                assertEquals("pic", client.lastResolve)
                assertEquals(
                    "photo",
                    store.state.inlineResults
                        ?.results
                        ?.single()
                        ?.kind,
                )
                assertEquals(
                    "photo:88",
                    store.state.inlineResults
                        ?.results
                        ?.single()
                        ?.thumbCacheKey,
                )
                store.accept(DialogStore.Intent.SendInlineResult("p1"))
                advanceUntilIdle()
                assertEquals("p1", client.lastInlineSend)
                assertEquals("", store.state.draft)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun inlineResultsLoadNextPageAndDeduplicateResults() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val client = FakeClient().apply { inlinePaging = true }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                store.accept(DialogStore.Intent.DraftChanged("@gif cats"))
                advanceTimeBy(300)
                advanceUntilIdle()
                assertEquals(listOf(""), client.inlineOffsets)
                assertEquals(
                    listOf("gif-1"),
                    store.state.inlineResults
                        ?.results
                        ?.map { it.id },
                )
                assertEquals("more", store.state.inlineResults?.nextOffset)

                store.accept(DialogStore.Intent.LoadMoreInlineResults)
                advanceUntilIdle()
                assertEquals(listOf("", "more"), client.inlineOffsets)
                assertEquals(
                    listOf("gif-1", "gif-2"),
                    store.state.inlineResults
                        ?.results
                        ?.map { it.id },
                )
                assertEquals(null, store.state.inlineResults?.nextOffset)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun inlineEmptyPageWithOffsetStopsAfterOneRetry() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val client = FakeClient().apply { inlineEmptyPage = true }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                store.accept(DialogStore.Intent.DraftChanged("@gif cats"))
                advanceTimeBy(300)
                advanceUntilIdle()
                assertEquals(listOf(""), client.inlineOffsets)
                assertEquals(
                    true,
                    store.state.inlineResults
                        ?.results
                        ?.isEmpty(),
                )
                assertEquals("more", store.state.inlineResults?.nextOffset)

                store.accept(DialogStore.Intent.LoadMoreInlineResults)
                advanceUntilIdle()
                assertEquals(listOf("", "more"), client.inlineOffsets)
                assertEquals(null, store.state.inlineResults?.nextOffset)

                store.accept(DialogStore.Intent.LoadMoreInlineResults)
                advanceUntilIdle()
                assertEquals(listOf("", "more"), client.inlineOffsets)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun atBotWithoutSpaceOpensInlineAfterConfirm() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val client = FakeClient()
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                store.accept(DialogStore.Intent.DraftChanged("@pic"))
                testScheduler.runCurrent()
                assertEquals(null, store.state.inlineQuery)
                assertEquals(null, store.state.mentionToken)
                advanceTimeBy(300)
                advanceUntilIdle()
                assertEquals("pic", client.lastResolve)
                assertEquals("", client.lastInlineQuery)
                assertEquals("pic", store.state.inlineQuery?.username)
                assertEquals(null, store.state.mentionToken)
                assertEquals(false, store.state.inlineError)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun nonBotAtQueryNeverOpensInlineOverlay() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val client = FakeClient().apply { resolveIsBot = false }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                store.accept(DialogStore.Intent.DraftChanged("@user query"))
                advanceTimeBy(300)
                advanceUntilIdle()
                assertEquals("user", client.lastResolve)
                assertEquals(null, client.lastInlineQuery)
                assertEquals(null, store.state.inlineQuery)
                assertEquals(false, store.state.inlineLoading)
                assertEquals(false, store.state.inlineError)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun mentionMenuLoadsMembersAndGlobalHandle() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val client = FakeClient().apply { resolveIsBot = false }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                assertTrue(store.state.isGroup)
                store.accept(DialogStore.Intent.DraftChanged("@ada"))
                advanceTimeBy(300)
                advanceUntilIdle()
                assertEquals("ada", client.lastMembersQuery)
                assertEquals("ada", client.lastContactsQuery)
                assertEquals("ada", client.lastResolve)
                assertEquals(
                    listOf(7L, 11L, 99L),
                    store.state.mentionCandidates.map { it.peerId.value },
                )
                assertEquals(null, store.state.inlineQuery)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun selectingUsernameMentionInsertsHandle() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val client = FakeClient().apply { resolveIsBot = false }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                store.accept(DialogStore.Intent.DraftChanged("@ad"))
                advanceTimeBy(300)
                advanceUntilIdle()
                val ada = store.state.mentionCandidates.first { it.username == "ada" }
                store.accept(DialogStore.Intent.SelectMention(ada))
                assertEquals("@ada ", store.state.draft)
                assertTrue(store.state.draftMentions.isEmpty())
            } finally {
                store.dispose()
            }
        }

    @Test
    fun selectingNamelessMentionSendsMentionNameEntity() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val client = FakeClient().apply { resolveIsBot = false }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                store.accept(DialogStore.Intent.DraftChanged("@No"))
                advanceTimeBy(300)
                advanceUntilIdle()
                val member = store.state.mentionCandidates.first { it.username == null }
                store.accept(DialogStore.Intent.SelectMention(member))
                assertEquals("No Handle ", store.state.draft)
                store.accept(DialogStore.Intent.Send())
                advanceUntilIdle()
                val entities =
                    org.monogram.core.models.TextEntities
                        .parse(client.lastSendEntities)
                assertEquals("mention_name", entities.single().kind)
                assertEquals("8", entities.single().url)
                assertEquals(0, entities.single().offset)
                assertEquals(9, entities.single().length)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun inlineQueryClearsWhenDraftLeavesAtMention() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val client = FakeClient()
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                store.accept(DialogStore.Intent.DraftChanged("@gif cats"))
                advanceTimeBy(300)
                advanceUntilIdle()
                assertEquals(
                    "gif-1",
                    store.state.inlineResults
                        ?.results
                        ?.single()
                        ?.id,
                )
                store.accept(DialogStore.Intent.DraftChanged("hello"))
                testScheduler.runCurrent()
                assertEquals(null, store.state.inlineQuery)
                assertEquals(null, store.state.inlineResults)
                assertEquals(false, store.state.inlineLoading)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun switchInlineSamePeerBuildsBotMentionDraft() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val client =
                FakeClient().apply {
                    profileUsername = "samplebot"
                    history = listOf(topicMessage(4).copy(senderId = PeerId(99)))
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                store.accept(
                    DialogStore.Intent.BotButton(
                        messageId = 4,
                        button =
                            org.monogram.core.models.ReplyButton(
                                org.monogram.core.models.ReplyButtonType.SwitchInline,
                                "Search",
                                query = "cats",
                                samePeer = true,
                            ),
                        fromKeyboard = false,
                    ),
                )
                advanceUntilIdle()
                assertEquals("@samplebot cats", store.state.draft)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun failedOlderPageKeepsPaginationRetryable() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val client =
                FakeClient().apply {
                    history = (10..109).reversed().map { topicMessage(it) }
                    historyPage = (1..9).reversed().map { topicMessage(it) }
                    historyPageError = "offline"
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                assertTrue(store.state.hasOlder)
                val callsBeforePaging = client.historyCalls
                val gate = CompletableDeferred<Unit>()
                client.historyPageGate = gate
                store.accept(DialogStore.Intent.OlderViewport(nearEdge = true))
                advanceUntilIdle()
                assertTrue(store.state.loadingOlder)
                assertEquals(callsBeforePaging + 1, client.historyCalls)
                gate.complete(Unit)
                advanceUntilIdle()
                assertTrue("a transient page failure must remain retryable", store.state.hasOlder)

                // The effect resamples the same viewport when loading clears.
                store.accept(DialogStore.Intent.OlderViewport(nearEdge = true))
                advanceUntilIdle()
                assertEquals(callsBeforePaging + 1, client.historyCalls)

                client.historyPageError = null
                store.accept(DialogStore.Intent.OlderViewport(nearEdge = false))
                store.accept(DialogStore.Intent.OlderViewport(nearEdge = true))
                advanceUntilIdle()
                assertEquals(callsBeforePaging + 2, client.historyCalls)
                assertTrue(store.state.messages.any { it.id.id == 1 })
                assertEquals(0, client.backgroundHistoryCalls)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun failedNewerPageKeepsPaginationRetryable() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val client =
                FakeClient().apply {
                    history = (1..80).reversed().map { topicMessage(it) }
                    historyPage = (81..120).reversed().map { topicMessage(it) }
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                store.accept(DialogStore.Intent.JumpToDate(42))
                advanceUntilIdle()
                assertTrue(store.state.hasNewer)
                val callsBeforePaging = client.historyCalls
                val gate = CompletableDeferred<Unit>()
                client.historyPageGate = gate
                client.historyPageError = "offline"
                store.accept(DialogStore.Intent.NewerViewport(nearEdge = true))
                advanceUntilIdle()
                assertTrue(store.state.loadingNewer)
                assertEquals(callsBeforePaging + 1, client.historyCalls)
                gate.complete(Unit)
                advanceUntilIdle()
                assertTrue("a transient page failure must remain retryable", store.state.hasNewer)

                store.accept(DialogStore.Intent.NewerViewport(nearEdge = true))
                advanceUntilIdle()
                assertEquals(callsBeforePaging + 1, client.historyCalls)

                client.historyPageError = null
                client.historyPage = (121..200).reversed().map { client.topicMessage(it) }
                store.accept(DialogStore.Intent.LoadNewer)
                advanceUntilIdle()
                assertEquals(callsBeforePaging + 2, client.historyCalls)
                assertTrue(store.state.messages.any { it.id.id == 200 })

                client.historyPage = (201..210).reversed().map { client.topicMessage(it) }
                store.accept(DialogStore.Intent.NewerViewport(nearEdge = true))
                advanceUntilIdle()
                assertEquals(callsBeforePaging + 3, client.historyCalls)
                assertEquals(200, client.lastHistoryOffsetId)
                assertTrue(store.state.messages.any { it.id.id == 210 })
            } finally {
                store.dispose()
            }
        }

    @Test
    fun inWindowJumpCancelsObsoleteJumpLoading() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val obsoleteGate = CompletableDeferred<Unit>()
            val client =
                FakeClient().apply {
                    history = (161..240).reversed().map { topicMessage(it) }
                    historyPage = (1..40).reversed().map { topicMessage(it) }
                    historyPageGate = obsoleteGate
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                store.accept(DialogStore.Intent.JumpToMessage(999))
                advanceUntilIdle()
                assertTrue(store.state.loading)
                val visibleId =
                    store.state.messages
                        .last()
                        .id.id
                store.accept(DialogStore.Intent.JumpToMessage(visibleId))
                advanceUntilIdle()
                assertEquals(visibleId, store.state.anchorMessageId)
                assertFalse(store.state.loading)
                assertFalse(store.state.loadingOlder)
                assertFalse(store.state.loadingNewer)
                obsoleteGate.complete(Unit)
                advanceUntilIdle()
                assertFalse(store.state.loading)
                assertTrue(store.state.messages.all { it.id.id in 161..240 })
            } finally {
                store.dispose()
            }
        }

    @Test
    fun networkRefreshPublishesFormattingAndAlbumChangesWithUnchangedText() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val gate = CompletableDeferred<Unit>()
            val client = FakeClient()
            val cached = client.topicMessage(44).copy(text = "same text")
            val updated =
                cached.copy(
                    groupedId = 9L,
                    entities = listOf(TextEntity("bold", 0, 4)),
                )
            client.history = listOf(updated)
            client.historyGate = gate
            val warmup = FakeWarmup().apply { storedMessages[5L] = listOf(cached) }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = warmup,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                assertEquals(
                    cached.entities,
                    store.state.messages
                        .single()
                        .entities,
                )
                gate.complete(Unit)
                advanceUntilIdle()
                assertEquals(
                    updated.entities,
                    store.state.messages
                        .single()
                        .entities,
                )
                assertEquals(
                    updated.groupedId,
                    store.state.messages
                        .single()
                        .groupedId,
                )
            } finally {
                store.dispose()
            }
        }

    @Test
    fun recreatedStoreDoesNotReuseThePreviousScrollRequestToken() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val client = FakeClient().apply { history = listOf(topicMessage(40), topicMessage(39)) }
            val factory =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                )
            val first = factory.create()
            val previousToken =
                try {
                    advanceUntilIdle()
                    first.accept(DialogStore.Intent.JumpToMessage(40))
                    first.state.anchorRequestId.also { assertTrue(it != null) }
                } finally {
                    first.dispose()
                }
            val recreated = factory.create()
            try {
                advanceUntilIdle()
                recreated.accept(DialogStore.Intent.JumpToMessage(40))
                assertEquals(40, recreated.state.anchorMessageId)
                assertTrue(recreated.state.anchorRequestId != null)
                assertFalse(previousToken == recreated.state.anchorRequestId)
            } finally {
                recreated.dispose()
            }
        }

    @Test
    fun repeatedJumpToSameMessagePublishesAnotherScrollRequest() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val client = FakeClient().apply { history = listOf(topicMessage(40), topicMessage(39)) }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                val id =
                    store.state.messages
                        .first()
                        .id.id
                store.accept(DialogStore.Intent.JumpToMessage(id))
                advanceUntilIdle()
                val previous = store.state
                store.accept(DialogStore.Intent.JumpToMessage(id))
                advanceUntilIdle()
                assertEquals(id, store.state.anchorMessageId)
                assertEquals(previous.messages, store.state.messages)
                assertFalse(
                    "repeated navigation must survive StateFlow equality",
                    previous == store.state,
                )
            } finally {
                store.dispose()
            }
        }

    @Test
    fun dateJumpRejectsLateNewerCacheRowsAndEndMarker() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val gate = CompletableDeferred<Unit>()
            val client =
                FakeClient().apply {
                    history = (1..80).reversed().map { topicMessage(it) }
                    jumpPage = (101..140).reversed().map { topicMessage(it) }
                }
            val warmup =
                FakeWarmup().apply {
                    newerSliceGate = gate
                    newerSliceRows = (141..180).reversed().map(client::topicMessage)
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = warmup,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                store.accept(DialogStore.Intent.JumpToDate(42))
                advanceUntilIdle()
                store.accept(DialogStore.Intent.LoadNewer)
                advanceUntilIdle()
                assertTrue(store.state.loadingNewer)
                client.jumpPage = (401..440).reversed().map(client::topicMessage)
                store.accept(DialogStore.Intent.JumpToDate(43))
                advanceUntilIdle()
                gate.complete(Unit)
                advanceUntilIdle()
                assertTrue(store.state.messages.all { it.id.id in 401..440 })
                assertTrue(store.state.hasNewer)
                assertFalse(store.state.loadingNewer)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun centeredAndDateJumpsInvalidateInFlightNewerRequests() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val centeredJumpGate = CompletableDeferred<Unit>()
            val dateJumpGate = CompletableDeferred<Unit>()
            val client =
                object : FakeClient() {
                    override suspend fun getNewerHistoryPage(
                        chatId: PeerId,
                        limit: Int,
                        offsetId: Int,
                    ): Outcome<HistoryPage> {
                        val gate =
                            when (offsetId) {
                                100 -> centeredJumpGate
                                300 -> dateJumpGate
                                else -> error("unexpected newer offset $offsetId")
                            }
                        gate.await()
                        return Outcome.Ok(HistoryPage(listOf(topicMessage(offsetId + 1)), 1, offsetId + 1))
                    }
                }.apply {
                    history = (1..80).reversed().map { topicMessage(it) }
                    jumpPage = listOf(topicMessage(100))
                    historyPagesByOffset = mapOf(300 to listOf(topicMessage(300)))
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                store.accept(DialogStore.Intent.JumpToDate(42))
                advanceUntilIdle()
                store.accept(DialogStore.Intent.LoadNewer)
                advanceUntilIdle()
                assertTrue(store.state.loadingNewer)
                store.accept(DialogStore.Intent.JumpToMessage(300))
                advanceUntilIdle()
                centeredJumpGate.complete(Unit)
                advanceUntilIdle()
                assertFalse(store.state.loadingNewer)
                assertTrue(store.state.hasNewer)
                assertEquals(listOf(300), store.state.messages.map { it.id.id })

                store.accept(DialogStore.Intent.LoadNewer)
                advanceUntilIdle()
                assertTrue(store.state.loadingNewer)
                client.jumpPage = listOf(client.topicMessage(600))
                store.accept(DialogStore.Intent.JumpToDate(43))
                advanceUntilIdle()
                dateJumpGate.complete(Unit)
                advanceUntilIdle()
                assertFalse(store.state.loadingNewer)
                assertTrue(store.state.hasNewer)
                assertEquals(listOf(600), store.state.messages.map { it.id.id })
            } finally {
                store.dispose()
            }
        }

    @Test
    fun dateJumpInvalidatesOlderRequestAndContinuationCursor() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val olderGate = CompletableDeferred<Unit>()
            val client =
                FakeClient().apply {
                    history = (101..180).reversed().map { topicMessage(it) }
                    historyPage = (61..100).reversed().map { topicMessage(it) }
                    historyPageGate = olderGate
                    jumpPage = (401..440).reversed().map { topicMessage(it) }
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                store.accept(DialogStore.Intent.LoadOlder)
                advanceUntilIdle()
                store.accept(DialogStore.Intent.JumpToDate(42))
                advanceUntilIdle()
                assertEquals(401, store.state.messages.minOf { it.id.id })
                olderGate.complete(Unit)
                advanceUntilIdle()
                assertEquals(401, store.state.messages.minOf { it.id.id })
                store.accept(DialogStore.Intent.LoadOlder)
                advanceUntilIdle()
                assertEquals(401, client.lastHistoryOffsetId)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun refreshInvalidatesInFlightPaginationOwners() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val olderGate = CompletableDeferred<Unit>()
            val client =
                FakeClient().apply {
                    history = (101..180).reversed().map { topicMessage(it) }
                    historyPage = (61..100).reversed().map { topicMessage(it) }
                    historyPageGate = olderGate
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                store.accept(DialogStore.Intent.LoadOlder)
                advanceUntilIdle()
                assertTrue(store.state.loadingOlder)
                store.accept(DialogStore.Intent.Refresh)
                advanceUntilIdle()
                assertFalse(store.state.loadingOlder)
                olderGate.complete(Unit)
                advanceUntilIdle()
                assertFalse(store.state.loadingOlder)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun searchInvalidatesInFlightHistoryPagination() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val olderGate = CompletableDeferred<Unit>()
            val client =
                FakeClient().apply {
                    history = (101..180).reversed().map { topicMessage(it) }
                    historyPage = (61..100).reversed().map { topicMessage(it) }
                    historyPageGate = olderGate
                    searchResults = listOf(topicMessage(999))
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                store.accept(DialogStore.Intent.LoadOlder)
                advanceUntilIdle()
                store.accept(DialogStore.Intent.Search("needle"))
                advanceTimeBy(500)
                advanceUntilIdle()
                assertEquals(listOf(999), store.state.messages.map { it.id.id })
                olderGate.complete(Unit)
                advanceUntilIdle()
                assertEquals(listOf(999), store.state.messages.map { it.id.id })
            } finally {
                store.dispose()
            }
        }

    @Test
    fun clearingSearchCancelsBusyState() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val searchGate = CompletableDeferred<Unit>()
            val client =
                FakeClient().apply {
                    history = (101..180).reversed().map { topicMessage(it) }
                    this.searchGate = searchGate
                    searchResults = listOf(topicMessage(999))
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                store.accept(DialogStore.Intent.Search("needle"))
                advanceTimeBy(500)
                advanceUntilIdle()
                assertTrue(store.state.searching)
                store.accept(DialogStore.Intent.Search(""))
                advanceUntilIdle()
                assertFalse(store.state.searching)
                searchGate.complete(Unit)
                advanceUntilIdle()
                assertFalse(store.state.searching)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun jumpLatestCancelsSearchBusyState() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val searchGate = CompletableDeferred<Unit>()
            val client = FakeClient().apply { this.searchGate = searchGate }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                store.accept(DialogStore.Intent.Search("needle"))
                advanceTimeBy(500)
                advanceUntilIdle()
                assertTrue(store.state.searching)
                store.accept(DialogStore.Intent.JumpLatest)
                advanceUntilIdle()
                assertFalse(store.state.searching)
                searchGate.complete(Unit)
                advanceUntilIdle()
                assertFalse(store.state.searching)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun slowCachedPeerProfileDoesNotBlockCachedUnreadHistory() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val chatId = PeerId(5)
            val profileRequested = CompletableDeferred<Unit>()
            val profileGate = CompletableDeferred<Profile>()
            val meta =
                object : SessionMetadataStore() {
                    override suspend fun readProfile(peerId: Long): Profile? =
                        if (peerId == chatId.value) {
                            profileRequested.complete(Unit)
                            profileGate.await()
                        } else {
                            null
                        }
                }
            val client = FakeClient()
            val rows = listOf(client.topicMessage(2), client.topicMessage(1))
            val warmup =
                FakeWarmup().apply {
                    storedChats[chatId.value] =
                        Chat(
                            chatId,
                            "Dialog",
                            lastMessageId = 2,
                            unreadCount = 1,
                            readInboxMaxId = 1,
                        )
                    storedMessages[chatId.value] = rows
                    latestSlice =
                        org.monogram.core.database
                            .HistorySlice(rows, true, emptyList(), true, true, true)
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup,
                    meta,
                    chatId = chatId,
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                runCurrent()
                assertTrue(profileRequested.isCompleted)
                assertFalse(profileGate.isCompleted)
                assertEquals(listOf(2, 1), store.state.messages.map { it.id.id })
                assertTrue(store.state.fromCache)
                assertFalse(store.state.loading)
                assertEquals(2, store.state.anchorMessageId)
                assertTrue(store.state.anchorAtTop)
                assertEquals(0, client.historyCalls)

                profileGate.complete(
                    Profile(
                        id = chatId,
                        kind = "user",
                        title = "Stale",
                        isBot = true,
                    ),
                )
                runCurrent()
                assertFalse(store.state.isBot)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun cachedHistoryPaintsBeforeNetwork() =
        runBlocking {
            Dispatchers.setMain(Dispatchers.Unconfined)
            val cached =
                Message(
                    id = MessageId(PeerId(5), 4),
                    senderId = PeerId(1),
                    text = "cached",
                    date = 1L,
                    outgoing = false,
                )
            val warmup = FakeWarmup().apply { storedMessages[5L] = listOf(cached) }
            val gate = CompletableDeferred<Unit>()
            val client =
                FakeClient().apply {
                    historyGate = gate
                    history = listOf(cached.copy(text = "network"))
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = Dispatchers.Unconfined,
                    markupContext = Dispatchers.Unconfined,
                ).create()
            try {
                assertEquals(
                    "cached",
                    store.state.messages
                        .single()
                        .text,
                )
                assertTrue(store.state.fromCache)
                assertFalse(store.state.loading)
            } finally {
                gate.complete(Unit)
                store.dispose()
                Dispatchers.resetMain()
            }
        }

    @Test
    fun cachedHistoryStaysWhenNetworkFails() =
        runBlocking {
            Dispatchers.setMain(Dispatchers.Unconfined)
            val cached =
                Message(
                    id = MessageId(PeerId(5), 4),
                    senderId = PeerId(1),
                    text = "cached",
                    date = 1L,
                    outgoing = false,
                )
            val warmup = FakeWarmup().apply { storedMessages[5L] = listOf(cached) }
            val client = FakeClient().apply { historyError = "offline" }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = Dispatchers.Unconfined,
                    markupContext = Dispatchers.Unconfined,
                ).create()
            try {
                assertEquals(
                    "cached",
                    store.state.messages
                        .single()
                        .text,
                )
                assertTrue(store.state.fromCache)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun draftSurvivesStoreRecreate() =
        runBlocking {
            Dispatchers.setMain(Dispatchers.Unconfined)
            val warmup = FakeWarmup()
            val first =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    FakeClient(),
                    warmup,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = Dispatchers.Unconfined,
                    markupContext = Dispatchers.Unconfined,
                ).create()
            try {
                first.accept(DialogStore.Intent.DraftChanged("hello"))
                assertEquals("hello", warmup.draft(PeerId(5)))
            } finally {
                first.dispose()
            }
            val second =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    FakeClient(),
                    warmup,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = Dispatchers.Unconfined,
                    markupContext = Dispatchers.Unconfined,
                ).create()
            try {
                assertEquals("hello", second.state.draft)
            } finally {
                second.dispose()
            }
        }

    @Test
    fun sendUsesComposerTextEvenIfDraftStale() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val client = FakeClient()
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                store.accept(DialogStore.Intent.DraftChanged("old"))
                store.accept(DialogStore.Intent.Send("hello"))
                advanceUntilIdle()
                assertEquals("hello", client.lastSendText)
                assertEquals("", store.state.draft)
                assertFalse(store.state.sending)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun overlappingTextSendsStayPendingUntilEachRpcFinishes() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val gate = CompletableDeferred<Unit>()
            val client = FakeClient().apply { sendGate = gate }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                store.accept(DialogStore.Intent.Send("one"))
                store.accept(DialogStore.Intent.Send("two"))
                assertEquals(listOf("one", "two"), client.sentTexts)
                assertEquals(2, store.state.messages.count { it.outgoing && it.pending })
                assertFalse(store.state.sending)
                assertEquals("", store.state.draft)
                gate.complete(Unit)
                advanceUntilIdle()
                assertEquals(
                    setOf("one", "two"),
                    store.state.messages
                        .filter { it.outgoing }
                        .map { it.text }
                        .toSet(),
                )
                assertTrue(store.state.messages.none { it.pending })
            } finally {
                store.dispose()
            }
        }

    @Test
    fun mediaOptionsPreserveNewerComposerSelectionWhileAdmittingOriginalAlbum() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val gate = CompletableDeferred<Unit>()
            val cache =
                FakeWarmup(
                    org.monogram.core.database.OutgoingMediaFiles(
                        java.io.File(
                            System.getProperty("java.io.tmpdir"),
                            "monogram-media-fixture-unused",
                        ),
                    ),
                ).apply { enqueueGate = gate }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    FakeClient(),
                    warmup = cache,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            val first =
                org.monogram.core.models
                    .UploadItem("synthetic-one", "photo")
            val second =
                org.monogram.core.models
                    .UploadItem("synthetic-two", "video")
            try {
                store.accept(DialogStore.Intent.DraftChanged("original caption"))
                store.accept(DialogStore.Intent.AttachMedia(listOf(first, second)))
                val scheduleDate = (System.currentTimeMillis() / 1000 + 3600).toInt()
                store.accept(
                    DialogStore.Intent.SendWithOptions(
                        null,
                        org.monogram.core.models.MessageSendOptions(
                            silent = true,
                            scheduleDate = scheduleDate,
                        ),
                    ),
                )
                assertTrue(cache.queuedMedia.value.isEmpty())
                assertEquals(2, store.state.pendingAttach.size)
                store.accept(DialogStore.Intent.AttachMedia(listOf(second)))
                store.accept(DialogStore.Intent.DraftChanged("new typing"))
                gate.complete(Unit)
                advanceUntilIdle()
                val send = cache.queuedMedia.value.single()
                assertTrue(send.batch.silent && send.batch.album)
                assertEquals(scheduleDate, send.batch.scheduleDate)
                assertEquals(2, send.items.size)
                assertEquals(
                    "original caption",
                    send.items
                        .first()
                        .message.text,
                )
                assertEquals(
                    2,
                    send.items
                        .map { it.randomId }
                        .toSet()
                        .size,
                )
                assertEquals(listOf(second), store.state.pendingAttach)
                assertEquals("new typing", store.state.draft)
                assertTrue(store.state.messages.none { it.pending })
            } finally {
                gate.complete(Unit)
                store.dispose()
            }
        }

    @Test
    fun identicalReselectionDuringMediaAdmissionIsNotConsumed() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val gate = CompletableDeferred<Unit>()
            val cache =
                FakeWarmup(
                    org.monogram.core.database.OutgoingMediaFiles(
                        java.io.File(
                            System.getProperty("java.io.tmpdir"),
                            "monogram-media-fixture-unused",
                        ),
                    ),
                ).apply { enqueueGate = gate }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    FakeClient(),
                    warmup = cache,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            val item =
                org.monogram.core.models
                    .UploadItem("synthetic-photo", "photo")
            try {
                store.accept(DialogStore.Intent.AttachMedia(listOf(item)))
                store.accept(
                    DialogStore.Intent.SendWithOptions(
                        null,
                        org.monogram.core.models
                            .MessageSendOptions(silent = true),
                    ),
                )
                store.accept(DialogStore.Intent.AttachMedia(listOf(item)))
                gate.complete(Unit)
                advanceUntilIdle()
                assertEquals(1, cache.queuedMedia.value.size)
                assertEquals(listOf(item), store.state.pendingAttach)
            } finally {
                gate.complete(Unit)
                store.dispose()
            }
        }

    @Test
    fun mediaOptionsConsumeOnlyAfterCommitAndStorageFailureKeepsTheSelection() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val cache =
                FakeWarmup(
                    org.monogram.core.database.OutgoingMediaFiles(
                        java.io.File(
                            System.getProperty("java.io.tmpdir"),
                            "monogram-media-fixture-unused",
                        ),
                    ),
                )
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    FakeClient(),
                    warmup = cache,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            val item =
                org.monogram.core.models
                    .UploadItem("synthetic-document", "document")
            try {
                store.accept(DialogStore.Intent.AttachMedia(listOf(item)))
                store.accept(
                    DialogStore.Intent.SendWithOptions(
                        null,
                        org.monogram.core.models
                            .MessageSendOptions(silent = true),
                    ),
                )
                advanceUntilIdle()
                assertTrue(store.state.pendingAttach.isEmpty())
                assertFalse(
                    cache.queuedMedia.value
                        .single()
                        .batch.album,
                )
                cache.enqueueFails = true
                store.accept(DialogStore.Intent.AttachMedia(listOf(item)))
                store.accept(
                    DialogStore.Intent.SendWithOptions(
                        null,
                        org.monogram.core.models
                            .MessageSendOptions(silent = true),
                    ),
                )
                advanceUntilIdle()
                assertEquals(listOf(item), store.state.pendingAttach)
                assertEquals(1, cache.queuedMedia.value.size)
                assertFalse(store.state.sending)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun authoritativeTextReceiptDoesNotConsumeAnotherIdenticalLegacyPendingMessage() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val gate = CompletableDeferred<Unit>()
            val client =
                FakeClient().apply {
                    sendGate = gate
                    profileAccess = null
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                client.events.emit(
                    MtprotoUpdate.ChatsChanged(
                        listOf(
                            Chat(
                                id = PeerId(5),
                                title = "Group",
                                accessKnown = true,
                            ),
                        ),
                    ),
                )
                advanceUntilIdle()
                store.accept(DialogStore.Intent.Send("same text"))
                advanceUntilIdle()
                val pending = store.state.messages.single { it.pending }
                val receipt =
                    Message(
                        MessageId(PeerId(5), 400),
                        senderId = null,
                        text = "same text",
                        date = 123,
                        outgoing = true,
                    )
                client.events.emit(
                    MtprotoUpdate.OutgoingMessageAcknowledged(
                        99L,
                        org.monogram.core.models.OutgoingMessageResult
                            .Sent(receipt),
                    ),
                )
                advanceUntilIdle()
                assertTrue(store.state.messages.any { it.id == pending.id && it.pending })
                assertEquals(
                    99L,
                    store.state.messages
                        .single { it.id == receipt.id }
                        .randomId,
                )
                client.events.emit(
                    MtprotoUpdate.OutgoingMessageAcknowledged(
                        100L,
                        org.monogram.core.models.OutgoingMessageResult.Scheduled(
                            org.monogram.core.models.ScheduledMessage(
                                receipt.copy(text = "queue only"),
                            ),
                        ),
                    ),
                )
                advanceUntilIdle()
                assertEquals(
                    "same text",
                    store.state.messages
                        .single { it.id == receipt.id }
                        .text,
                )
            } finally {
                gate.complete(Unit)
                advanceUntilIdle()
                store.dispose()
            }
        }

    @Test
    fun scheduledTextPersistsBeforeDraftClearAndNeverEntersNormalPendingHistory() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val gate = CompletableDeferred<Unit>()
            val cache = FakeWarmup().apply { enqueueGate = gate }
            val client = FakeClient()
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = cache,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                store.accept(DialogStore.Intent.DraftChanged("first"))
                val date = (System.currentTimeMillis() / 1000 + 3600).toInt()
                store.accept(
                    DialogStore.Intent.SendWithOptions(
                        null,
                        org.monogram.core.models
                            .MessageSendOptions(scheduleDate = date),
                    ),
                )
                assertEquals("first", store.state.draft)
                assertTrue(cache.queuedText.value.isEmpty())
                assertTrue(store.state.messages.none { it.pending })
                store.accept(DialogStore.Intent.DraftChanged("new typing"))
                gate.complete(Unit)
                advanceUntilIdle()
                val row = cache.queuedText.value.single()
                assertEquals("first", row.message.text)
                assertEquals(date, row.scheduleDate)
                assertTrue(row.randomId != 0L)
                assertEquals(row.randomId, row.message.randomId)
                assertEquals("new typing", store.state.draft)
                assertEquals(null, client.lastSendText)
                assertTrue(store.state.messages.none { it.pending })
            } finally {
                gate.complete(Unit)
                store.dispose()
            }
        }

    @Test
    fun diceUsesDurableAdmissionWhileScheduledEmojiRemainsText() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val cache = FakeWarmup()
            val client = FakeClient()
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = cache,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                store.accept(DialogStore.Intent.DraftChanged("⚽\uFE0F"))
                store.accept(DialogStore.Intent.Send())
                advanceUntilIdle()
                val first = cache.queuedText.value.single()
                assertEquals("dice", first.message.mediaKind)
                assertEquals(
                    "⚽",
                    org.monogram.core.models.ServiceMedia
                        .dice(first.message.fileName)
                        ?.emoticon,
                )
                assertEquals(
                    0,
                    org.monogram.core.models.ServiceMedia
                        .dice(first.message.fileName)
                        ?.value,
                )
                assertTrue(first.randomId != 0L)
                assertEquals(first.randomId, first.message.randomId)
                assertEquals(null, client.lastSendText)
                assertEquals("", store.state.draft)
                store.accept(DialogStore.Intent.DraftChanged("🎲"))
                store.accept(
                    DialogStore.Intent.SendWithOptions(
                        null,
                        org.monogram.core.models
                            .MessageSendOptions(silent = true),
                    ),
                )
                advanceUntilIdle()
                assertTrue(
                    cache.queuedText.value
                        .last()
                        .silent,
                )
                assertEquals(
                    "dice",
                    cache.queuedText.value
                        .last()
                        .message.mediaKind,
                )
                store.accept(DialogStore.Intent.DraftChanged("🎲"))
                store.accept(
                    DialogStore.Intent.SendWithOptions(
                        null,
                        org.monogram.core.models.MessageSendOptions(
                            scheduleDate = (System.currentTimeMillis() / 1000 + 120).toInt(),
                        ),
                    ),
                )
                advanceUntilIdle()
                assertEquals(3, cache.queuedText.value.size)
                assertEquals(
                    null,
                    cache.queuedText.value
                        .last()
                        .message.mediaKind,
                )
                assertEquals(
                    "🎲",
                    cache.queuedText.value
                        .last()
                        .message.text,
                )
            } finally {
                store.dispose()
            }
        }

    @Test
    fun attachmentReplacementKeepsKindAlbumAndNewerCaptionWithoutImplicitRetry() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            for (kind in listOf("photo", "video", "document")) {
                val client =
                    FakeClient().apply {
                        profileKindOverride = "user"
                        history =
                            listOf(
                                topicMessage(8).copy(
                                    outgoing = true,
                                    text = "Server caption",
                                    mediaKind = kind,
                                    mediaCacheKey = "old",
                                    groupedId = 12,
                                ),
                            )
                    }
                val store =
                    DialogStoreFactory(
                        DefaultStoreFactory(),
                        client,
                        warmup = null,
                        sessionStore = null,
                        chatId = PeerId(5),
                        seedIsForum = false,
                        mainContext = dispatcher,
                        markupContext = dispatcher,
                    ).create()
                try {
                    advanceUntilIdle()
                    store.accept(DialogStore.Intent.Edit(store.state.messages.single()))
                    val upload =
                        org.monogram.core.models
                            .UploadItem("synthetic-unused", kind)
                    store.accept(DialogStore.Intent.ReplaceAttachment(8, "wrong", upload))
                    store.accept(
                        DialogStore.Intent.ReplaceAttachment(
                            8,
                            "old",
                            upload.copy(kind = if (kind == "photo") "video" else "photo"),
                        ),
                    )
                    advanceUntilIdle()
                    assertEquals(0, client.replacementCalls)
                    val gate = CompletableDeferred<Unit>()
                    client.replacementGate = gate
                    store.accept(DialogStore.Intent.ReplaceAttachment(8, "old", upload))
                    runCurrent()
                    assertFalse(store.state.sending)
                    assertEquals(0, client.replacementCalls)
                    assertEquals(listOf(upload), store.state.pendingAttach)
                    store.accept(DialogStore.Intent.CancelEdit)
                    assertTrue(store.state.pendingAttach.isEmpty())
                    assertEquals(0, client.replacementCalls)
                    store.accept(DialogStore.Intent.Edit(store.state.messages.single()))
                    store.accept(DialogStore.Intent.ReplaceAttachment(8, "old", upload))
                    store.accept(DialogStore.Intent.Send())
                    runCurrent()
                    assertTrue(store.state.sending)
                    store.accept(DialogStore.Intent.DraftChanged("Newer caption"))
                    store.accept(DialogStore.Intent.ReplaceAttachment(8, "old", upload))
                    gate.complete(Unit)
                    advanceUntilIdle()
                    assertEquals(1, client.replacementCalls)
                    assertEquals("Newer caption", store.state.draft)
                    assertEquals("new", store.state.editing?.mediaCacheKey)
                    assertEquals(
                        "Server caption",
                        store.state.messages
                            .single()
                            .text,
                    )
                    assertEquals(
                        12L,
                        store.state.messages
                            .single()
                            .groupedId,
                    )
                    assertEquals(
                        kind,
                        store.state.messages
                            .single()
                            .mediaKind,
                    )
                    client.replacementGate = null
                    client.replacementFailure = true
                    store.accept(DialogStore.Intent.ReplaceAttachment(8, "new", upload))
                    store.accept(DialogStore.Intent.Send())
                    advanceUntilIdle()
                    assertEquals(2, client.replacementCalls)
                    assertEquals("Newer caption", store.state.draft)
                    assertEquals("new", store.state.editing?.mediaCacheKey)
                    assertFalse(store.state.sending)
                    assertNotNull(store.state.error)
                    advanceUntilIdle()
                    assertEquals(2, client.replacementCalls)
                    client.replacementFailure = false
                    client.replacementGate = CompletableDeferred()
                    store.accept(DialogStore.Intent.ReplaceAttachment(8, "new", upload))
                    store.accept(DialogStore.Intent.Send())
                    runCurrent()
                    store.accept(DialogStore.Intent.CancelEdit)
                    client.replacementGate!!.complete(Unit)
                    advanceUntilIdle()
                    assertNull(store.state.editing)
                } finally {
                    store.dispose()
                }
            }
        }

    @Test
    fun replacementWithEmptyCaptionWaitsForSendAndFinishesEditing() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val client =
                FakeClient().apply {
                    profileKindOverride = "user"
                    history =
                        listOf(
                            topicMessage(8).copy(
                                outgoing = true,
                                text = "",
                                mediaKind = "photo",
                                mediaCacheKey = "old",
                            ),
                        )
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                store.accept(DialogStore.Intent.Edit(store.state.messages.single()))
                store.accept(
                    DialogStore.Intent.ReplaceAttachment(
                        8,
                        "old",
                        org.monogram.core.models
                            .UploadItem("synthetic-unused", "photo"),
                    ),
                )
                advanceUntilIdle()
                assertEquals(0, client.replacementCalls)
                assertFalse(store.state.sending)
                store.accept(DialogStore.Intent.Send())
                advanceUntilIdle()
                assertEquals(1, client.replacementCalls)
                assertEquals(
                    "new",
                    store.state.messages
                        .single()
                        .mediaCacheKey,
                )
                assertNull(store.state.editing)
                assertTrue(store.state.pendingAttach.isEmpty())
            } finally {
                store.dispose()
            }
        }

    @Test
    fun checklistEditStatePreservesLegacyPayload() {
        val legacy =
            """{"v":1,"chat":-1000000000005,"thread":4,"id":8,"date":1700000000000,"list":"{\"title\":\"Shop\"}","item":7,"text":"New \"title\"\n\\done\t","entities":"[{\"t\":\"bold\",\"o\":0,\"l\":3}]","markdown":true}"""
        val state = ChecklistEditState(
            chatId = -1000000000005L,
            threadId = 4,
            messageId = 8,
            date = 1700000000000L,
            checklistJson = """{"title":"Shop"}""",
            itemId = 7,
            draft = "New \"title\"\n\\done\t",
            entitiesJson = """[{"t":"bold","o":0,"l":3}]""",
            markdown = true,
        )
        assertEquals(state, ChecklistEditState.decode(legacy))
        assertEquals(legacy, state.encode())
        assertEquals(state, ChecklistEditState.decode(state.encode()))

        val optional = state.copy(itemId = null, entitiesJson = null, markdown = false)
        val encoded = optional.encode()
        assertTrue(encoded.contains("\"item\":null"))
        assertTrue(encoded.contains("\"entities\":null"))
        assertTrue(encoded.contains("\"markdown\":false"))
        assertEquals(optional, ChecklistEditState.decode(encoded))
        assertEquals(
            optional,
            ChecklistEditState.decode(
                encoded.replace("\"item\":null,", "")
                    .replace("\"entities\":null,", "")
                    .replace(",\"markdown\":false", ""),
            ),
        )
        assertEquals(
            optional,
            ChecklistEditState.decode(
                encoded.replace("\"item\":null", "\"item\":\"invalid\"")
                    .replace("\"entities\":null", "\"entities\":false")
                    .replace("\"markdown\":false", "\"markdown\":\"true\",\"future\":{}"),
            ),
        )
        assertNull(ChecklistEditState.decode(legacy.replace("\"v\":1", "\"v\":2")))
    }

    @Test
    fun checklistTitleEditWaitsForAuthorityAndPreservesEditorAfterFailure() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val list =
                org.monogram.core.models.Checklist(
                    "Shop",
                    items =
                        listOf(
                            org.monogram.core.models
                                .ChecklistItem(7, "Milk"),
                        ),
                )
            val client =
                FakeClient().apply {
                    profileKindOverride = "user"
                    history =
                        listOf(
                            topicMessage(8).copy(
                                outgoing = true,
                                mediaKind = "todo",
                                text = null,
                                checklist = list,
                            ),
                        )
                }

            fun create(saved: ChecklistEditState? = null) =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                    initialChecklistEdit = saved,
                ).create()

            var store = create()

            fun restoreEditor() {
                val snapshot = ChecklistEditState.from(store.state)!!
                val saved = ChecklistEditState.decode(snapshot.encode())!!
                assertNull(saved.message(PeerId(6), 0))
                assertNull(saved.message(PeerId(5), 1))
                assertNull(saved.copy(itemId = Int.MAX_VALUE).message(PeerId(5), 0))
                store.dispose()
                store = create(saved)
            }
            try {
                advanceUntilIdle()
                store.accept(DialogStore.Intent.Edit(store.state.messages.single()))
                assertEquals("Shop", store.state.draft)
                store.accept(DialogStore.Intent.DraftChanged("New title"))
                client.todoResult = Outcome.Err("RPC 500: INTERNAL")
                store.accept(DialogStore.Intent.Send())
                advanceUntilIdle()
                assertEquals(
                    "Shop",
                    store.state.messages
                        .single()
                        .checklist
                        ?.title,
                )
                assertEquals("New title", store.state.draft)
                assertNotNull(store.state.editing)
                restoreEditor()
                advanceUntilIdle()
                assertEquals("New title", store.state.draft)
                assertEquals(
                    "Shop",
                    store.state.editing!!
                        .checklist!!
                        .title,
                )
                assertEquals(1, client.todoCalls)
                client.todoResult = Outcome.Ok(Unit)
                store.accept(DialogStore.Intent.Send())
                advanceUntilIdle()
                assertEquals(
                    "New title",
                    store.state.messages
                        .single()
                        .checklist
                        ?.title,
                )
                assertEquals(
                    list.items,
                    store.state.messages
                        .single()
                        .checklist
                        ?.items,
                )
                assertNull(store.state.editing)
                assertEquals(2, client.todoCalls)
                store.accept(DialogStore.Intent.Edit(store.state.messages.single(), 7))
                assertEquals("Milk", store.state.draft)
                store.accept(DialogStore.Intent.DraftChanged("Milk edited"))
                val gate = CompletableDeferred<Unit>()
                client.todoGate = gate
                store.accept(DialogStore.Intent.Send())
                runCurrent()
                store.accept(DialogStore.Intent.DraftChanged("Milk newer"))
                gate.complete(Unit)
                advanceUntilIdle()
                assertEquals(
                    "Milk edited",
                    store.state.messages
                        .single()
                        .checklist!!
                        .items
                        .single()
                        .text,
                )
                assertEquals("Milk newer", store.state.draft)
                assertEquals(
                    "Milk edited",
                    store.state.editing!!
                        .checklist!!
                        .items
                        .single()
                        .text,
                )
                assertEquals(7, store.state.editingChecklistItemId)
                restoreEditor()
                advanceUntilIdle()
                assertEquals("Milk newer", store.state.draft)
                assertEquals(7, store.state.editingChecklistItemId)
                assertEquals(
                    "Milk edited",
                    store.state.editing!!
                        .checklist!!
                        .items
                        .single()
                        .text,
                )
                assertEquals(3, client.todoCalls)
                client.todoGate = null
                store.accept(DialogStore.Intent.Send())
                advanceUntilIdle()
                assertEquals(
                    "Milk newer",
                    store.state.messages
                        .single()
                        .checklist!!
                        .items
                        .single()
                        .text,
                )
                assertNull(store.state.editing)
                assertEquals(4, client.todoCalls)
                val mention = TextEntity("mention_name", 0, 12, "42")
                store.accept(DialogStore.Intent.Edit(store.state.messages.single()))
                store.accept(DialogStore.Intent.DraftChanged("@fi"))
                store.accept(
                    DialogStore.Intent.SelectMention(
                        MentionCandidate(
                            PeerId(42),
                            "Fixture User",
                        ),
                    ),
                )
                assertEquals("Fixture User ", store.state.draft)
                assertEquals(1, store.state.draftMentions.size)
                restoreEditor()
                advanceUntilIdle()
                assertEquals(listOf(mention), store.state.draftEntities)
                assertEquals(4, client.todoCalls)
                store.accept(DialogStore.Intent.Send())
                advanceUntilIdle()
                assertEquals(
                    listOf(mention),
                    store.state.messages
                        .single()
                        .checklist!!
                        .entities,
                )
                assertEquals(
                    "Fixture User ",
                    store.state.messages
                        .single()
                        .checklist!!
                        .title,
                )
                store.accept(DialogStore.Intent.Edit(store.state.messages.single(), 7))
                store.accept(DialogStore.Intent.DraftChanged("@fi"))
                store.accept(
                    DialogStore.Intent.SelectMention(
                        MentionCandidate(
                            PeerId(42),
                            "Fixture User",
                        ),
                    ),
                )
                assertEquals(1, store.state.draftMentions.size)
                store.accept(DialogStore.Intent.Send())
                advanceUntilIdle()
                assertEquals(
                    listOf(mention),
                    store.state.messages
                        .single()
                        .checklist!!
                        .items
                        .single()
                        .entities,
                )
                assertEquals(6, client.todoCalls)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun silentTextClearsOnlyAfterPersistenceAndStorageFailurePreservesDraft() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val cache = FakeWarmup()
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    FakeClient(),
                    warmup = cache,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                store.accept(DialogStore.Intent.DraftChanged("silent"))
                store.accept(
                    DialogStore.Intent.SendWithOptions(
                        null,
                        org.monogram.core.models
                            .MessageSendOptions(silent = true, noWebpage = true),
                    ),
                )
                advanceUntilIdle()
                assertTrue(
                    cache.queuedText.value
                        .single()
                        .silent,
                )
                assertTrue(
                    cache.queuedText.value
                        .single()
                        .noWebpage,
                )
                assertEquals("", store.state.draft)
                cache.enqueueFails = true
                store.accept(DialogStore.Intent.DraftChanged("keep me"))
                store.accept(
                    DialogStore.Intent.SendWithOptions(
                        null,
                        org.monogram.core.models
                            .MessageSendOptions(silent = true),
                    ),
                )
                advanceUntilIdle()
                assertEquals("keep me", store.state.draft)
                assertEquals(1, cache.queuedText.value.size)
                assertFalse(store.state.sending)
                store.accept(
                    DialogStore.Intent.ReplyTo(
                        Message(
                            MessageId(
                                PeerId(5),
                                42,
                            ),
                            null,
                            "Reply",
                            1,
                            outgoing = false,
                        ),
                    ),
                )
                store.accept(DialogStore.Intent.SendLocation(1.0, 2.0, 0))
                advanceUntilIdle()
                assertEquals(1, cache.queuedText.value.size)
                assertEquals(
                    42,
                    store.state.replyTo
                        ?.id
                        ?.id,
                )
                cache.enqueueFails = false
                store.accept(DialogStore.Intent.SendLocation(Double.NaN, 2.0, 0))
                advanceUntilIdle()
                assertEquals(1, cache.queuedText.value.size)
                store.accept(DialogStore.Intent.SendLocation(1.0, 2.0, 900))
                advanceUntilIdle()
                val location = cache.queuedText.value.last()
                assertEquals(2, cache.queuedText.value.size)
                assertEquals("geo", location.message.mediaKind)
                assertEquals(
                    org.monogram.core.models
                        .GeoPlace(1.0, 2.0, true, 900),
                    org.monogram.core.database
                        .decodeLocationSend(location.message.fileName),
                )
                assertEquals(42, location.message.replyToMsgId)
                assertEquals("keep me", store.state.draft)
                assertNull(store.state.replyTo)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun sendAppendsPreparedPendingBeforeRpc() =
        runTest {
            val main = UnconfinedTestDispatcher(testScheduler)
            val markupDispatcher = StandardTestDispatcher(testScheduler)
            val gate = CompletableDeferred<Unit>()
            val client = FakeClient().apply { sendGate = gate }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = main,
                    markup = FakeMarkupParser(),
                    markupContext = markupDispatcher,
                ).create()
            try {
                store.accept(DialogStore.Intent.Send("hello"))
                assertTrue(store.state.sending)
                assertTrue(store.state.messages.none { it.outgoing && it.pending })
                assertEquals(null, client.lastSendText)
                advanceUntilIdle()
                assertEquals("hello", client.lastSendText)
                assertTrue(store.state.messages.any { it.outgoing && it.pending })
                gate.complete(Unit)
                advanceUntilIdle()
                assertTrue(store.state.messages.none { it.pending })
            } finally {
                store.dispose()
            }
        }

    @Test
    fun sendClearsDraftAndResetsSending() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val client = FakeClient()
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                store.accept(DialogStore.Intent.DraftChanged("hello"))
                store.accept(DialogStore.Intent.Send())
                advanceUntilIdle()
                assertEquals("hello", client.lastSendText)
                assertEquals("", store.state.draft)
                assertFalse(store.state.sending)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun literalSendDoesNotInvokeMarkdownParser() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val client = FakeClient()
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                    markup = FakeMarkupParser(parse = { error("parse") }),
                ).create()
            try {
                store.accept(DialogStore.Intent.DraftChanged("hello"))
                store.accept(DialogStore.Intent.Send())
                advanceUntilIdle()
                assertFalse(store.state.sending)
                assertEquals("", store.state.draft)
                assertEquals("hello", client.lastSendText)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun pendingSendIsWrittenToCache() =
        runBlocking {
            Dispatchers.setMain(Dispatchers.Unconfined)
            val warmup = FakeWarmup()
            val client = FakeClient()
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = Dispatchers.Unconfined,
                    markupContext = Dispatchers.Unconfined,
                ).create()
            try {
                store.accept(DialogStore.Intent.DraftChanged("ping"))
                store.accept(DialogStore.Intent.Send())
                val pending = warmup.upserted.filter { it.pending && it.text == "ping" }
                assertEquals(1, pending.size)
                assertTrue(pending.single().randomId != null && pending.single().randomId != 0L)
                assertTrue(warmup.deletedIds.contains(pending.single().id.id))
                assertTrue(warmup.upserted.any { !it.pending && it.text == "ping" })
            } finally {
                store.dispose()
            }
        }

    @Test
    fun pendingSurvivesStoreRecreateAndHistoryReplace() =
        runBlocking {
            Dispatchers.setMain(Dispatchers.Unconfined)
            val pending =
                Message(
                    id = MessageId(PeerId(5), -7),
                    senderId = null,
                    text = "unsent",
                    date = 2L,
                    outgoing = true,
                    pending = true,
                    randomId = 99L,
                )
            val warmup = FakeWarmup().apply { storedMessages[5L] = listOf(pending) }
            val client =
                FakeClient().apply {
                    history =
                        listOf(
                            Message(
                                id = MessageId(PeerId(5), 4),
                                senderId = PeerId(1),
                                text = "server",
                                date = 1L,
                                outgoing = false,
                            ),
                        )
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = Dispatchers.Unconfined,
                    markupContext = Dispatchers.Unconfined,
                ).create()
            try {
                assertTrue(store.state.messages.any { it.pending && it.text == "unsent" })
                assertTrue(store.state.messages.any { it.text == "server" })
            } finally {
                store.dispose()
            }
        }

    @Test
    fun filteredHistoryPagesAdvanceUsingRawCursor() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val client =
                FakeClient().apply {
                    rawPages =
                        mapOf(
                            0 to HistoryPage(emptyList(), HISTORY_FIRST_LIMIT, 240),
                            240 to HistoryPage(listOf(topicMessage(239)), HISTORY_FIRST_LIMIT, 160),
                            160 to HistoryPage(emptyList(), HISTORY_PAGE_LIMIT, 80),
                            80 to HistoryPage(listOf(topicMessage(79)), 1, 79),
                        )
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                assertEquals(listOf(239), store.state.messages.map { it.id.id })
                assertEquals(160, store.state.serverHistoryBoundaryId)
                assertTrue(store.state.hasOlder)
                store.accept(DialogStore.Intent.LoadOlder)
                advanceUntilIdle()
                assertEquals(
                    setOf(239, 79),
                    store.state.messages
                        .map { it.id.id }
                        .toSet(),
                )
                assertFalse(store.state.hasOlder)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun newerPagingPaintsMappedRowsAndResumesFromBoundedRawProgress() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val offsets = mutableListOf<Int>()
            val client =
                object : FakeClient() {
                    var acceptShortPage = false

                    override suspend fun getNewerHistoryPage(
                        chatId: PeerId,
                        limit: Int,
                        offsetId: Int,
                    ): Outcome<HistoryPage> {
                        offsets += offsetId
                        return Outcome.Ok(
                            when (offsetId) {
                                100 -> HistoryPage(
                                    listOf(topicMessage(140), topicMessage(100).copy(text = "duplicate")),
                                    limit,
                                    180,
                                )
                                180, 260, 340 -> HistoryPage(emptyList(), limit, offsetId + limit)
                                420 -> if (acceptShortPage) {
                                    HistoryPage(listOf(topicMessage(421)), 1, 421)
                                } else {
                                    HistoryPage(listOf(topicMessage(420)), limit, 420)
                                }
                                else -> error("unexpected newer offset $offsetId")
                            },
                        )
                    }
                }.apply {
                    history = listOf(topicMessage(500))
                    jumpPage = listOf(topicMessage(100))
                }
            val warmup =
                FakeWarmup().apply {
                    newerSliceGate = CompletableDeferred(Unit)
                    newerSliceRows = listOf(client.topicMessage(400))
                    newerSliceCovered = false
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = warmup,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                store.accept(DialogStore.Intent.JumpToDate(42))
                advanceUntilIdle()

                store.accept(DialogStore.Intent.NewerViewport(nearEdge = true))
                advanceUntilIdle()
                assertEquals(listOf(100), offsets)
                assertEquals(listOf(400, 140, 100), store.state.messages.map { it.id.id })
                assertEquals("msg100", store.state.messages.last().text)
                assertTrue(warmup.upserted.any { it.id.id == 140 })
                assertFalse(warmup.upserted.any { it.text == "duplicate" })
                assertTrue(store.state.hasNewer)

                store.accept(DialogStore.Intent.NewerViewport(nearEdge = true))
                advanceUntilIdle()
                assertEquals(listOf(100, 180, 260, 340), offsets)
                assertTrue(store.state.hasNewer)
                assertFalse(store.state.loadingNewer)
                store.accept(DialogStore.Intent.NewerViewport(nearEdge = true))
                advanceUntilIdle()
                assertEquals(4, offsets.size)

                store.accept(DialogStore.Intent.LoadNewer)
                advanceUntilIdle()
                assertEquals(listOf(100, 180, 260, 340, 420), offsets)
                assertEquals(listOf(400, 140, 100), store.state.messages.map { it.id.id })
                assertTrue(store.state.hasNewer)
                assertFalse(store.state.loadingNewer)
                store.accept(DialogStore.Intent.NewerViewport(nearEdge = true))
                advanceUntilIdle()
                assertEquals(5, offsets.size)

                client.acceptShortPage = true
                store.accept(DialogStore.Intent.LoadNewer)
                advanceUntilIdle()
                assertEquals(listOf(100, 180, 260, 340, 420, 420), offsets)
                assertEquals(listOf(421, 400, 140, 100), store.state.messages.map { it.id.id })
                assertFalse(store.state.hasNewer)

                store.accept(DialogStore.Intent.JumpToDate(43))
                advanceUntilIdle()
                store.accept(DialogStore.Intent.LoadNewer)
                advanceUntilIdle()
                assertEquals(100, offsets.last())
            } finally {
                store.dispose()
            }
        }

    @Test
    fun cachedOlderPageDoesNotMakeMatchingNetworkPageLookExhausted() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val client =
                FakeClient().apply {
                    history = (161..240).reversed().map { topicMessage(it) }
                    historyPage = (81..160).reversed().map { topicMessage(it) }
                }
            val warmup = FakeWarmup().apply { olderPage = client.historyPage!! }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = warmup,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                assertEquals(201, store.state.messages.minOf { it.id.id })
                assertTrue(store.state.hasOlder)
                // The first older request merges the cached 81..160 page with the matching
                // network page and must retain a continuation cursor for the next request.
                store.accept(DialogStore.Intent.LoadOlder)
                advanceUntilIdle()
                assertEquals(81, store.state.messages.minOf { it.id.id })
                assertTrue(store.state.hasOlder)
                client.historyPage = (1..80).reversed().map { client.topicMessage(it) }
                warmup.olderPage = emptyList()
                store.accept(DialogStore.Intent.LoadOlder)
                advanceUntilIdle()
                assertEquals(1, store.state.messages.minOf { it.id.id })
            } finally {
                store.dispose()
            }
        }

    @Test
    fun jumpReplacesTheServerHistoryCursorBeforePagingOlder() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val client =
                FakeClient().apply {
                    history = (161..240).reversed().map { topicMessage(it) }
                    historyPage = (61..100).reversed().map { topicMessage(it) }
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                store.accept(DialogStore.Intent.JumpToMessage(80))
                advanceUntilIdle()
                assertEquals(61, store.state.messages.minOf { it.id.id })
                store.accept(DialogStore.Intent.LoadOlder)
                advanceUntilIdle()
                assertEquals(61, client.lastHistoryOffsetId)
                assertTrue(store.state.messages.none { it.id.id in 161..240 })
            } finally {
                store.dispose()
            }
        }

    @Test
    fun cachedIdOneDoesNotStopGapRecoveryBeforeTheServerCursor() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val client =
                FakeClient().apply {
                    history = (101..180).reversed().map { topicMessage(it) }
                    historyPage = (61..100).reversed().map { topicMessage(it) }
                }
            val warmup =
                FakeWarmup().apply {
                    olderPage = listOf(client.topicMessage(1))
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = warmup,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                store.accept(DialogStore.Intent.LoadOlder)
                advanceUntilIdle()
                assertEquals(101, client.lastHistoryOffsetId)
                assertTrue(store.state.messages.any { it.id.id == 61 })
                assertFalse(store.state.loadingOlder)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun failedOlderPageRetriesBeforeUncoveredCachedRows() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val client =
                FakeClient().apply {
                    history = (101..180).reversed().map { topicMessage(it) }
                    historyPagesByOffset =
                        mapOf(
                            101 to (61..100).reversed().map { topicMessage(it) },
                            50 to emptyList(),
                        )
                    pinned = listOf(topicMessage(50))
                    historyPageError = "offline"
                }
            val warmup =
                FakeWarmup().apply {
                    olderSlice =
                        org.monogram.core.database.HistorySlice(
                            listOf(client.topicMessage(100), client.pinned.single()),
                            false,
                            listOf(51L..99L),
                            false,
                            false,
                            true,
                        )
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = warmup,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                val callsBeforePaging = client.historyCalls
                store.accept(DialogStore.Intent.OlderViewport(nearEdge = true))
                advanceUntilIdle()
                assertEquals(101, client.lastHistoryOffsetId)
                assertTrue(store.state.hasOlder)
                assertFalse(store.state.loadingOlder)
                assertEquals(100, store.state.messages.minOf { it.id.id })
                store.accept(DialogStore.Intent.OlderViewport(nearEdge = true))
                advanceUntilIdle()
                assertEquals(callsBeforePaging + 1, client.historyCalls)
                client.historyPageError = null
                store.accept(DialogStore.Intent.LoadOlder)
                advanceUntilIdle()
                assertEquals(101, client.lastHistoryOffsetId)
                assertTrue(store.state.messages.any { it.id.id == 61 })
                assertTrue(store.state.messages.any { it.id.id == 100 })
            } finally {
                store.dispose()
            }
        }

    @Test
    fun coveredOlderPageAdvancesTheNextNetworkBoundary() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val client =
                FakeClient().apply {
                    history = (101..180).reversed().map { topicMessage(it) }
                    historyPage = (1..20).reversed().map { topicMessage(it) }
                }
            val warmup =
                FakeWarmup().apply {
                    olderSlice =
                        org.monogram.core.database.HistorySlice(
                            (21..100).reversed().map { client.topicMessage(it) },
                            true,
                            emptyList(),
                            false,
                            false,
                            false,
                        )
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = warmup,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                val previousOffset = client.lastHistoryOffsetId
                store.accept(DialogStore.Intent.OlderViewport(nearEdge = true))
                advanceUntilIdle()
                assertEquals(previousOffset, client.lastHistoryOffsetId)
                assertEquals(21, store.state.messages.minOf { it.id.id })
                assertEquals(21, store.state.serverHistoryBoundaryId)
                assertTrue(store.state.hasOlder)
                warmup.olderSlice = null
                store.accept(DialogStore.Intent.OlderViewport(nearEdge = true))
                advanceUntilIdle()
                assertEquals(21, client.lastHistoryOffsetId)
                val ids = store.state.messages.map { it.id.id }
                assertEquals((1..180).toList(), ids.sorted())
                assertEquals(ids.size, ids.distinct().size)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun sparseCachedOlderRowsDoNotAdvanceTheNetworkCursor() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val client =
                FakeClient().apply {
                    history = (101..180).reversed().map { topicMessage(it) }
                    historyPage = (61..100).reversed().map { topicMessage(it) }
                }
            val warmup =
                FakeWarmup().apply {
                    olderPage = (50..60).reversed().map { client.topicMessage(it) }
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = warmup,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                store.accept(DialogStore.Intent.LoadOlder)
                advanceUntilIdle()
                // 50..60 is a sparse cache hit; the server must still start below its
                // previous page at 101 so it fills the uncached 61..100 interval.
                assertEquals(101, client.lastHistoryOffsetId)
                assertTrue(store.state.messages.any { it.id.id == 61 })
                assertTrue(store.state.messages.any { it.id.id == 100 })
                assertTrue(
                    "sparse 50..60 must not skip the uncached 61..100 page",
                    store.state.messages.none { it.id.id in 50..60 },
                )
            } finally {
                store.dispose()
            }
        }

    @Test
    fun sparseCachedOlderRowsStayHiddenUntilTheServerFillsTheHole() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val olderGate = CompletableDeferred<Unit>()
            val client =
                FakeClient().apply {
                    history = (101..180).reversed().map { topicMessage(it) }
                    historyPage = (61..100).reversed().map { topicMessage(it) }
                    historyPageGate = olderGate
                }
            val warmup =
                FakeWarmup().apply {
                    olderPage = (50..60).reversed().map { client.topicMessage(it) }
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = warmup,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                store.accept(DialogStore.Intent.LoadOlder)
                advanceUntilIdle()
                assertTrue(store.state.messages.none { it.id.id in 50..60 })
                assertEquals(101, client.lastHistoryOffsetId)
                olderGate.complete(Unit)
                advanceUntilIdle()
                assertTrue(store.state.messages.any { it.id.id == 61 })
                assertTrue(store.state.messages.none { it.id.id in 50..60 })
            } finally {
                store.dispose()
            }
        }

    @Test
    fun dateJumpDoesNotPaintASparseOlderIsland() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val jumpGate = CompletableDeferred<Unit>()
            val yesterday = 1_800_000
            val client =
                FakeClient().apply {
                    history = (161..240).reversed().map { topicMessage(it).copy(date = 2_000_000) }
                    jumpPage =
                        (121..160)
                            .reversed()
                            .map { topicMessage(it).copy(date = yesterday.toLong()) }
                    jumpPageGate = jumpGate
                }
            val warmup =
                FakeWarmup().apply {
                    beforeDatePage =
                        (1..40).map {
                            client.topicMessage(it).copy(date = yesterday - 15L * 86_400L)
                        }
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = warmup,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                store.accept(DialogStore.Intent.JumpToDate(yesterday))
                advanceUntilIdle()
                assertTrue(store.state.messages.none { it.id.id in 1..40 })
                jumpGate.complete(Unit)
                advanceUntilIdle()
                assertEquals(121, store.state.messages.minOf { it.id.id })
                assertTrue(store.state.messages.none { it.id.id in 1..40 })
            } finally {
                store.dispose()
            }
        }

    @Test
    fun dateJumpDoesNotPageOlderUntilServerCursorCommits() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val jumpGate = CompletableDeferred<Unit>()
            val yesterday = 1_800_000
            val client =
                FakeClient().apply {
                    history = (161..240).reversed().map { topicMessage(it).copy(date = 2_000_000) }
                    jumpPage =
                        (121..160)
                            .reversed()
                            .map { topicMessage(it).copy(date = yesterday.toLong()) }
                    jumpPageGate = jumpGate
                }
            val warmup =
                FakeWarmup().apply {
                    beforeDatePage =
                        (121..160).map {
                            client.topicMessage(it).copy(date = yesterday.toLong())
                        }
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = warmup,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                store.accept(DialogStore.Intent.JumpToDate(yesterday))
                advanceUntilIdle()
                assertTrue(store.state.hasNewer)
                val offsetBefore = client.lastHistoryOffsetId
                assertEquals(null, store.state.serverHistoryBoundaryId)
                store.accept(DialogStore.Intent.OlderViewport(nearEdge = true))
                advanceUntilIdle()
                assertEquals(
                    "older paging must wait for the jump server cursor",
                    offsetBefore,
                    client.lastHistoryOffsetId,
                )
                assertFalse(store.state.loadingOlder)
                jumpGate.complete(Unit)
                advanceUntilIdle()
                assertEquals(121, store.state.serverHistoryBoundaryId)
                store.accept(DialogStore.Intent.OlderViewport(nearEdge = true))
                advanceUntilIdle()
                assertEquals(121, client.lastHistoryOffsetId)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun firstPaintDropsSparseOlderCacheIslands() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val gate = CompletableDeferred<Unit>()
            val client =
                FakeClient().apply {
                    history = (161..240).reversed().map { topicMessage(it) }
                    historyGate = gate
                }
            val warmup =
                FakeWarmup().apply {
                    storedMessages[5L] =
                        (161..240).map { client.topicMessage(it) } +
                        (1..40).map { client.topicMessage(it) }
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = warmup,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                assertTrue(store.state.messages.any { it.id.id == 240 })
                assertTrue(store.state.messages.none { it.id.id in 1..40 })
                gate.complete(Unit)
                advanceUntilIdle()
                assertTrue(store.state.messages.none { it.id.id in 1..40 })
            } finally {
                store.dispose()
            }
        }

    @Test
    fun dateJumpPersistsTheServerPage() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val yesterday = 1_800_000
            val client =
                FakeClient().apply {
                    history = (161..240).reversed().map { topicMessage(it).copy(date = 2_000_000) }
                    jumpPage =
                        (121..160)
                            .reversed()
                            .map { topicMessage(it).copy(date = yesterday.toLong()) }
                }
            val warmup = FakeWarmup()
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = warmup,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                store.accept(DialogStore.Intent.JumpToDate(yesterday))
                advanceUntilIdle()
                assertEquals(121, store.state.messages.minOf { it.id.id })
                assertTrue(store.state.messages.any { it.id.id == 160 })
                assertTrue(
                    warmup.storedMessages[5L].orEmpty().any { it.id.id == 160 },
                )
            } finally {
                store.dispose()
            }
            val jumpGate = CompletableDeferred<Unit>()
            val secondClient =
                FakeClient().apply {
                    history = (161..240).reversed().map { topicMessage(it).copy(date = 2_000_000) }
                    jumpPage =
                        (121..160)
                            .reversed()
                            .map { topicMessage(it).copy(date = yesterday.toLong()) }
                    jumpPageGate = jumpGate
                }
            val second =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    secondClient,
                    warmup = warmup,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                second.accept(DialogStore.Intent.JumpToDate(yesterday))
                advanceUntilIdle()
                assertEquals(121, second.state.messages.minOf { it.id.id })
                assertTrue(second.state.messages.any { it.id.id == 160 })
                jumpGate.complete(Unit)
                advanceUntilIdle()
            } finally {
                second.dispose()
            }
        }

    @Test
    fun reopenedChatHydratesPersistedHistoryPages() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val client =
                FakeClient().apply {
                    history = (161..240).reversed().map { topicMessage(it) }
                    historyPage = (81..160).reversed().map { topicMessage(it) }
                }
            val warmup = FakeWarmup()
            val first =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = warmup,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                first.accept(DialogStore.Intent.LoadOlder)
                advanceUntilIdle()
                assertTrue(warmup.storedMessages[5L].orEmpty().any { it.id.id == 240 })
                assertTrue(warmup.storedMessages[5L].orEmpty().any { it.id.id == 81 })
                assertTrue(warmup.storedMessages[5L].orEmpty().size > 40)
            } finally {
                first.dispose()
            }
            val gate = CompletableDeferred<Unit>()
            val secondClient =
                FakeClient().apply {
                    history = (161..240).reversed().map { topicMessage(it) }
                    historyGate = gate
                }
            val second =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    secondClient,
                    warmup = warmup,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                assertEquals(240, second.state.messages.maxOf { it.id.id })
                assertEquals(201, second.state.messages.minOf { it.id.id })
                assertTrue(second.state.hasOlder)
                val offsetBefore = secondClient.lastHistoryOffsetId
                second.accept(DialogStore.Intent.LoadOlder)
                advanceUntilIdle()
                assertEquals(
                    "rehydrated tail must not use a network older cursor",
                    offsetBefore,
                    secondClient.lastHistoryOffsetId,
                )
                assertEquals(141, second.state.messages.minOf { it.id.id })
                assertTrue(second.state.messages.any { it.id.id == 200 })
                gate.complete(Unit)
                advanceUntilIdle()
            } finally {
                second.dispose()
            }
        }

    @Test
    fun roomOlderCacheIsNotShownBeforeTheServerPage() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val olderGate = CompletableDeferred<Unit>()
            val client =
                FakeClient().apply {
                    history = (101..180).reversed().map { topicMessage(it) }
                    historyPage = (61..100).reversed().map { topicMessage(it) }
                    historyPageGate = olderGate
                }
            val warmup =
                FakeWarmup().apply {
                    olderPage = (90..100).reversed().map { client.topicMessage(it) }
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = warmup,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                store.accept(DialogStore.Intent.LoadOlder)
                advanceUntilIdle()
                assertEquals(101, client.lastHistoryOffsetId)
                assertTrue(store.state.messages.none { it.id.id in 90..100 })
                olderGate.complete(Unit)
                advanceUntilIdle()
                assertTrue(store.state.messages.any { it.id.id == 61 })
                assertTrue(store.state.messages.any { it.id.id == 100 })
            } finally {
                store.dispose()
            }
        }

    @Test
    fun liveMessageDuringFirstFetchStaysAfterNetworkPage() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val gate = CompletableDeferred<Unit>()
            val client =
                FakeClient().apply {
                    history = (1..80).reversed().map { topicMessage(it) }
                    historyGate = gate
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                client.events.emit(
                    MtprotoUpdate.NewMessage(client.topicMessage(90).copy(text = "live")),
                )
                advanceUntilIdle()
                assertTrue(store.state.messages.any { it.id.id == 90 && it.text == "live" })
                gate.complete(Unit)
                advanceUntilIdle()
                assertTrue(store.state.messages.any { it.id.id == 90 && it.text == "live" })
            } finally {
                store.dispose()
            }
        }

    @Test
    fun channelRecoveryRefreshesOnlyTheMatchingDialog() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val client = FakeClient()
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                val calls = client.historyCalls
                client.events.emit(MtprotoUpdate.Ignored("channel_difference_too_long:6"))
                advanceUntilIdle()
                assertEquals(calls, client.historyCalls)
                client.events.emit(MtprotoUpdate.Ignored("channel_difference_too_long:5"))
                advanceUntilIdle()
                assertEquals(calls + 1, client.historyCalls)
                store.accept(DialogStore.Intent.Search("needle"))
                advanceUntilIdle()
                val searchCalls = client.historyCalls
                client.events.emit(MtprotoUpdate.Ignored("channel_difference_too_long:5"))
                advanceUntilIdle()
                assertEquals(searchCalls, client.historyCalls)
                store.accept(DialogStore.Intent.Search(""))
                advanceUntilIdle()
                assertEquals(searchCalls + 1, client.historyCalls)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun unmatchedUpdateMessageIdLeavesBothPendingSends() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val gate = CompletableDeferred<Unit>()
            val client = FakeClient().apply { sendGate = gate }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                store.accept(DialogStore.Intent.Send("one"))
                store.accept(DialogStore.Intent.Send("two"))
                advanceUntilIdle()
                assertEquals(2, store.state.messages.count { it.outgoing && it.pending })
                client.events.emit(MtprotoUpdate.Ignored("UpdateMessageId:999:44"))
                advanceUntilIdle()
                assertEquals(
                    "two in-flight sends must not guess which UpdateMessageId belongs to which",
                    2,
                    store.state.messages.count { it.outgoing && it.pending },
                )
                gate.complete(Unit)
                advanceUntilIdle()
            } finally {
                store.dispose()
            }
        }

    @Test
    fun unmatchedUpdateMessageIdDoesNotClaimTheOnlyPendingSend() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val gate = CompletableDeferred<Unit>()
            val client = FakeClient().apply { sendGate = gate }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                store.accept(DialogStore.Intent.Send("solo"))
                advanceUntilIdle()
                val pending = store.state.messages.single { it.pending && it.text == "solo" }
                val randomId = checkNotNull(pending.randomId)
                val sentId = client.nextSendId
                val unrelatedRandomId = if (randomId == 999L) 1000L else 999L
                client.events.emit(MtprotoUpdate.Ignored("UpdateMessageId:$unrelatedRandomId:44"))
                advanceUntilIdle()
                assertEquals(pending, store.state.messages.single { it.text == "solo" })
                client.events.emit(MtprotoUpdate.Ignored("UpdateMessageId:$randomId:$sentId"))
                gate.complete(Unit)
                advanceUntilIdle()
                val sent = store.state.messages.single { it.randomId == randomId }
                assertFalse(sent.pending)
                assertEquals(sentId, sent.id.id)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun matchingNewMessageClearsThePendingClock() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val gate = CompletableDeferred<Unit>()
            val client = FakeClient().apply { sendGate = gate }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                store.accept(DialogStore.Intent.Send("hello"))
                advanceUntilIdle()
                client.events.emit(
                    MtprotoUpdate.NewMessage(
                        client.topicMessage(44).copy(text = "hello", outgoing = true),
                    ),
                )
                advanceUntilIdle()
                val sent = store.state.messages.single { it.text == "hello" }
                assertFalse(sent.pending)
                assertEquals(44, sent.id.id)
                gate.complete(Unit)
                advanceUntilIdle()
            } finally {
                store.dispose()
            }
        }

    @Test
    fun readOutboxMarksOutgoingAsRead() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val client = FakeClient()
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                store.accept(DialogStore.Intent.Send("seen"))
                advanceUntilIdle()
                val sentId =
                    store.state.messages
                        .single { it.text == "seen" }
                        .id.id
                assertTrue(sentId > 0)
                assertFalse(
                    store.state.messages
                        .single { it.text == "seen" }
                        .read,
                )
                client.events.emit(MtprotoUpdate.ReadOutbox(PeerId(5), sentId))
                advanceUntilIdle()
                assertTrue(
                    store.state.messages
                        .single { it.text == "seen" }
                        .read,
                )
            } finally {
                store.dispose()
            }
        }

    @Test
    fun sendUploadShowsPendingLocalBubbleThenReplaces() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val client = FakeClient()
            val file =
                kotlin.io.path.createTempFile(suffix = ".jpg").toFile().apply {
                    writeBytes(byteArrayOf(1, 2, 3, 4))
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                store.accept(DialogStore.Intent.SendUpload(file.absolutePath, "photo"))
                advanceUntilIdle()
                assertEquals(file.absolutePath, client.lastUpload?.path)
                assertTrue(client.lastUpload?.randomId != 0L)
                assertTrue(store.state.messages.any { it.outgoing && it.mediaKind == "photo" && !it.pending })
                assertFalse(store.state.sending)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun sendUploadTimeoutKeepsPendingUntilMessageIdMaps() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val client = FakeClient().apply { uploadError = "rpc timeout" }
            val file =
                kotlin.io.path.createTempFile(suffix = ".jpg").toFile().apply {
                    writeBytes(byteArrayOf(1, 2, 3, 4))
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                store.accept(DialogStore.Intent.SendUpload(file.absolutePath, "photo"))
                advanceUntilIdle()
                val pending = store.state.messages.single { it.pending && it.mediaKind == "photo" }
                assertEquals(localMediaCacheKey(file.absolutePath), pending.mediaCacheKey)
                assertFalse(pending.failed)
                val randomId = pending.randomId!!
                client.events.emit(MtprotoUpdate.Ignored("UpdateMessageId:$randomId:44"))
                advanceUntilIdle()
                val bound = store.state.messages.single { it.id.id == 44 }
                assertFalse(bound.pending)
                assertFalse(bound.failed)
                assertEquals(localMediaCacheKey(file.absolutePath), bound.mediaCacheKey)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun sendAlbumCreatesGroupedPendingThenReplaces() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val client = FakeClient()
            val first =
                kotlin.io.path.createTempFile(suffix = ".jpg").toFile().apply {
                    writeBytes(byteArrayOf(1, 2, 3))
                }
            val second =
                kotlin.io.path.createTempFile(suffix = ".jpg").toFile().apply {
                    writeBytes(byteArrayOf(4, 5, 6))
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                store.accept(
                    DialogStore.Intent.SendAlbum(
                        listOf(
                            org.monogram.core.models.UploadItem(
                                path = first.absolutePath,
                                kind = "photo",
                                fileName = "a.jpg",
                            ),
                            org.monogram.core.models.UploadItem(
                                path = second.absolutePath,
                                kind = "photo",
                                fileName = "b.jpg",
                            ),
                        ),
                    ),
                )
                advanceUntilIdle()
                assertEquals(2, client.lastAlbum?.size)
                assertEquals(
                    2,
                    store.state.messages.count { it.outgoing && it.mediaKind == "photo" && it.groupedId == 5L },
                )
                assertTrue(store.state.messages.none { it.pending })
            } finally {
                store.dispose()
            }
        }

    @Test
    fun sendAlbumAcceptsMixedPhotoAndVideo() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val client = FakeClient()
            val photo =
                kotlin.io.path.createTempFile(suffix = ".jpg").toFile().apply {
                    writeBytes(byteArrayOf(1, 2, 3))
                }
            val video =
                kotlin.io.path.createTempFile(suffix = ".mp4").toFile().apply {
                    writeBytes(byteArrayOf(4, 5, 6, 7))
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                store.accept(
                    DialogStore.Intent.SendAlbum(
                        listOf(
                            org.monogram.core.models.UploadItem(
                                path = photo.absolutePath,
                                kind = "photo",
                                fileName = "a.jpg",
                            ),
                            org.monogram.core.models.UploadItem(
                                path = video.absolutePath,
                                kind = "video",
                                fileName = "b.mp4",
                                duration = 3,
                                width = 1280,
                                height = 720,
                            ),
                        ),
                    ),
                )
                advanceUntilIdle()
                assertEquals(listOf("photo", "video"), client.lastAlbum?.map { it.kind })
                assertEquals(2, store.state.messages.count { it.outgoing && it.groupedId == 5L })
            } finally {
                store.dispose()
            }
        }

    @Test
    fun attachPhotoSendUsesUploadedMediaAndLocalPreview() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val client = FakeClient()
            val file =
                kotlin.io.path.createTempFile(suffix = ".jpg").toFile().apply {
                    writeBytes(byteArrayOf(9, 8, 7, 6))
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                store.accept(DialogStore.Intent.AttachPhoto(file.absolutePath))
                store.accept(DialogStore.Intent.DraftChanged("hi"))
                store.accept(DialogStore.Intent.Send())
                advanceUntilIdle()
                assertEquals(file.absolutePath, client.lastUpload?.path)
                assertEquals("photo", client.lastUpload?.kind)
                assertEquals("hi", client.lastUpload?.caption)
                assertTrue(client.lastUpload?.randomId != 0L)
                assertTrue(store.state.messages.any { it.outgoing && it.mediaKind == "photo" && !it.pending })
            } finally {
                store.dispose()
            }
        }

    @Test
    fun jumpMentionLoadsNextAndReadsWhenCaughtUp() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val client = FakeClient()
            client.unreadMentions = listOf(client.topicMessage(44))
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                client.events.emit(
                    MtprotoUpdate.ChatsChanged(
                        listOf(Chat(id = PeerId(5), title = "Group", unreadMentionsCount = 1)),
                    ),
                )
                advanceUntilIdle()
                assertEquals(1, store.state.unreadMentionsCount)
                store.accept(DialogStore.Intent.JumpMention)
                advanceUntilIdle()
                assertEquals(0, client.lastMentionAddOffset)
                assertEquals(44, store.state.anchorMessageId)
                assertEquals(1, store.state.unreadMentionsCount)
                assertEquals(0, client.readMentionsCalls)
                store.accept(DialogStore.Intent.VisibleWindow(setOf(44)))
                advanceUntilIdle()
                assertEquals(0, store.state.unreadMentionsCount)
                assertEquals(0, client.readMentionsCalls)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun jumpMentionEmptyPathReconcilesWithoutReadingUnseenMessages() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val client = FakeClient()
            client.unreadMentions = emptyList()
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                client.events.emit(
                    MtprotoUpdate.ChatsChanged(
                        listOf(Chat(id = PeerId(5), title = "Group", unreadMentionsCount = 2)),
                    ),
                )
                advanceUntilIdle()
                store.accept(DialogStore.Intent.JumpMention)
                advanceUntilIdle()
                assertEquals(0, client.lastMentionAddOffset)
                assertEquals(0, client.readMentionsCalls)
                assertEquals(0, store.state.unreadMentionsCount)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun jumpUnreadReactionLoadsNextAndReadsWhenCaughtUp() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val client = FakeClient()
            client.unreadReactions = listOf(client.topicMessage(21))
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                client.events.emit(
                    MtprotoUpdate.ChatsChanged(
                        listOf(Chat(id = PeerId(5), title = "Group", unreadReactionsCount = 1)),
                    ),
                )
                advanceUntilIdle()
                assertEquals(1, store.state.unreadReactionsCount)
                store.accept(DialogStore.Intent.JumpUnreadReaction)
                advanceUntilIdle()
                assertEquals(21, store.state.anchorMessageId)
                assertEquals(1, store.state.unreadReactionsCount)
                assertEquals(0, client.readReactionsCalls)
                store.accept(DialogStore.Intent.VisibleWindow(setOf(21)))
                advanceUntilIdle()
                assertEquals(0, store.state.unreadReactionsCount)
                assertEquals(0, client.readReactionsCalls)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun jumpMentionErrorDoesNotMarkRead() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val client = FakeClient()
            client.unreadMentionsError = "offline"
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                client.events.emit(
                    MtprotoUpdate.ChatsChanged(
                        listOf(Chat(id = PeerId(5), title = "Group", unreadMentionsCount = 3)),
                    ),
                )
                advanceUntilIdle()
                store.accept(DialogStore.Intent.JumpMention)
                advanceUntilIdle()
                assertEquals(0, client.readMentionsCalls)
                assertEquals(3, store.state.unreadMentionsCount)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun seeingUnreadMentionMarksItRead() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val client = FakeClient()
            client.unreadMentions = listOf(client.topicMessage(44))
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                client.events.emit(
                    MtprotoUpdate.ChatsChanged(
                        listOf(Chat(id = PeerId(5), title = "Group", unreadMentionsCount = 1)),
                    ),
                )
                advanceUntilIdle()
                store.accept(DialogStore.Intent.VisibleWindow(setOf(44)))
                advanceUntilIdle()
                assertEquals(0, store.state.unreadMentionsCount)
                assertEquals(0, client.readMentionsCalls)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun jumpUnreadReactionErrorDoesNotMarkRead() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val client = FakeClient()
            client.unreadReactionsError = "offline"
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                client.events.emit(
                    MtprotoUpdate.ChatsChanged(
                        listOf(Chat(id = PeerId(5), title = "Group", unreadReactionsCount = 4)),
                    ),
                )
                advanceUntilIdle()
                store.accept(DialogStore.Intent.JumpUnreadReaction)
                advanceUntilIdle()
                assertEquals(0, client.readReactionsCalls)
                assertEquals(4, store.state.unreadReactionsCount)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun readingOneOfManyMentionsKeepsOthersAndJumpAdvances() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val client =
                FakeClient().apply {
                    unreadMentions = (1..150).map { topicMessage(it) }
                    unreadReactions = listOf(topicMessage(1), topicMessage(150))
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                client.events.emit(
                    MtprotoUpdate.ChatsChanged(
                        listOf(
                            Chat(
                                id = PeerId(5),
                                title = "Group",
                                unreadMentionsCount = 150,
                                unreadReactionsCount = 2,
                            ),
                        ),
                    ),
                )
                store.accept(DialogStore.Intent.JumpMention)
                advanceUntilIdle()
                assertEquals(1, store.state.anchorMessageId)
                store.accept(DialogStore.Intent.VisibleWindow(setOf(1)))
                advanceUntilIdle()
                assertEquals(listOf(listOf(1)), client.readContentIds)
                assertEquals(149, store.state.unreadMentionsCount)
                assertEquals(1, store.state.unreadReactionsCount)
                assertEquals(0, client.readMentionsCalls)
                assertEquals(0, client.readReactionsCalls)
                store.accept(DialogStore.Intent.JumpMention)
                advanceUntilIdle()
                assertEquals(2, store.state.anchorMessageId)
                // A normal scroll to the newest message must work independently of the jump page.
                store.accept(DialogStore.Intent.VisibleWindow(setOf(150)))
                advanceUntilIdle()
                assertEquals(148, store.state.unreadMentionsCount)
                assertEquals(0, store.state.unreadReactionsCount)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun failedContentReadKeepsBadgesAndCanBeRetried() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val client =
                FakeClient().apply {
                    unreadMentions = listOf(topicMessage(44))
                    failReadContents = true
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                client.events.emit(MtprotoUpdate.UnreadMentions(PeerId(5), 1))
                store.accept(DialogStore.Intent.VisibleWindow(setOf(44)))
                advanceUntilIdle()
                assertEquals(1, store.state.unreadMentionsCount)
                client.failReadContents = false
                store.accept(DialogStore.Intent.VisibleWindow(setOf(44)))
                advanceUntilIdle()
                assertEquals(0, store.state.unreadMentionsCount)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun overlappingVisibleWindowsReadEachMessageOnce() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val gate = CompletableDeferred<Unit>()
            val client =
                FakeClient().apply {
                    unreadMentions = listOf(topicMessage(44), topicMessage(45))
                    readContentsGate = gate
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                client.events.emit(MtprotoUpdate.UnreadMentions(PeerId(5), 2))
                store.accept(DialogStore.Intent.VisibleWindow(setOf(44)))
                store.accept(DialogStore.Intent.VisibleWindow(setOf(44, 45)))
                assertEquals(listOf(listOf(44)), client.readContentIds)
                gate.complete(Unit)
                advanceUntilIdle()
                assertEquals(listOf(listOf(44), listOf(45)), client.readContentIds)
                assertEquals(0, store.state.unreadMentionsCount)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun counterUpdateConsumesReactionAlreadyOnScreen() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val client = FakeClient()
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                store.accept(DialogStore.Intent.VisibleWindow(setOf(44)))
                advanceUntilIdle()
                client.unreadReactions = listOf(client.topicMessage(44))
                client.events.emit(MtprotoUpdate.UnreadReactionsDelta(PeerId(5), 1))
                advanceUntilIdle()
                assertEquals(listOf(listOf(44)), client.readContentIds)
                assertEquals(0, store.state.unreadReactionsCount)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun topicUsesItsOwnCountersAndRefreshesAfterRemoteRead() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val client =
                FakeClient().apply {
                    topicUnreadMentions = 2
                    topicUnreadReactions = 3
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    threadTopMsgId = 42,
                    seedIsForum = true,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                assertEquals(2, store.state.unreadMentionsCount)
                assertEquals(3, store.state.unreadReactionsCount)
                client.topicUnreadMentions = 0
                client.topicUnreadReactions = 1
                client.events.emit(
                    MtprotoUpdate.ChatsChanged(
                        listOf(
                            Chat(
                                id = PeerId(5),
                                title = "Group",
                                unreadMentionsCount = 20,
                                unreadReactionsCount = 30,
                            ),
                        ),
                    ),
                )
                advanceUntilIdle()
                assertEquals(0, store.state.unreadMentionsCount)
                assertEquals(1, store.state.unreadReactionsCount)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun coveredLatestHistoryCompletesInitialNavigation() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val chatId = PeerId(5)
            listOf(0, 90, 10).forEach { jump ->
                val rows = (21..100).reversed().map(FakeClient()::topicMessage)
                val warmup =
                    FakeWarmup().apply {
                        storedChats[5] = Chat(chatId, "Dialog", lastMessageId = 100)
                        storedMessages[5] = rows
                        latestSlice =
                            org.monogram.core.database.HistorySlice(
                                rows,
                                true,
                                emptyList(),
                                false,
                                true,
                                true,
                            )
                    }
                val client =
                    FakeClient().apply {
                        historyPage = (1..40).reversed().map(::topicMessage)
                    }
                val store =
                    DialogStoreFactory(
                        DefaultStoreFactory(),
                        client,
                        warmup,
                        sessionStore = null,
                        chatId = chatId,
                        jumpToMessageId = jump,
                        seedIsForum = false,
                        mainContext = dispatcher,
                        markupContext = dispatcher,
                    ).create()
                try {
                    advanceUntilIdle()
                    if (jump > 0) {
                        assertEquals(jump, store.state.anchorMessageId)
                        assertFalse(store.state.anchorAtTop)
                    }
                    assertEquals(if (jump == 10) 1 else 0, client.historyCalls)
                    assertFalse(store.state.loading)
                } finally {
                    store.dispose()
                }
            }
        }

    @Test
    fun coveredLatestHistoryContinuesToUnreadOutsideThePaintedWindow() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val chatId = PeerId(5)
            val rows = (21..100).reversed().map(FakeClient()::topicMessage)
            val warmup =
                FakeWarmup().apply {
                    storedChats[5] =
                        Chat(
                            chatId,
                            "Dialog",
                            lastMessageId = 100,
                            unreadCount = 80,
                            readInboxMaxId = 20,
                        )
                    storedMessages[5] = rows
                    latestSlice =
                        org.monogram.core.database.HistorySlice(
                            rows,
                            true,
                            emptyList(),
                            false,
                            true,
                            true,
                        )
                }
            val client = FakeClient()
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup,
                    sessionStore = null,
                    chatId = chatId,
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                assertEquals(21, store.state.anchorMessageId)
                assertTrue(store.state.anchorAtTop)
                assertEquals(1, client.historyCalls)
                assertEquals(21, client.lastHistoryOffsetId)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun openingUnreadDialogAnchorsAtFirstUnreadWithKnownReadBoundary() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            listOf(1, 20, 100).forEach { unread ->
                val lastId = if (unread == 100) 120 else 100
                val chatId = PeerId(5)
                val warmup =
                    FakeWarmup().apply {
                        storedChats[chatId.value] =
                            Chat(
                                id = chatId,
                                title = "Dialog",
                                lastMessageId = lastId,
                                unreadCount = unread,
                                readInboxMaxId = lastId - unread,
                            )
                    }
                val client =
                    FakeClient().apply {
                        configureUnreadHistory()
                        if (unread == 100) {
                            history = (41..120).reversed().map(::topicMessage)
                            historyPagesByOffset = historyPagesByOffset + (20 to (1..40).reversed().map(::topicMessage))
                        }
                    }
                val store =
                    DialogStoreFactory(
                        DefaultStoreFactory(),
                        client,
                        warmup,
                        sessionStore = null,
                        chatId = chatId,
                        seedIsForum = false,
                        mainContext = dispatcher,
                        markupContext = dispatcher,
                    ).create()
                try {
                    advanceUntilIdle()
                    assertEquals(lastId + 1 - unread, store.state.anchorMessageId)
                    assertTrue(store.state.anchorAtTop)
                    assertEquals(1, client.historyCalls)
                    if (unread == 100) {
                        assertEquals(20, client.lastHistoryOffsetId)
                        assertTrue(store.state.hasNewer)
                    }
                    assertEquals(0, client.backgroundHistoryCalls)
                } finally {
                    store.dispose()
                }
            }
        }

    @Test
    fun openingUnreadDialogAnchorsAtFirstUnreadWithoutReadBoundary() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            listOf(1, 20, 80).forEach { unread ->
                val chatId = PeerId(5)
                val warmup =
                    FakeWarmup().apply {
                        storedChats[chatId.value] =
                            Chat(
                                id = chatId,
                                title = "Dialog",
                                lastMessageId = 100,
                                unreadCount = unread,
                            )
                    }
                val client = FakeClient().apply { configureUnreadHistory() }
                val store =
                    DialogStoreFactory(
                        DefaultStoreFactory(),
                        client,
                        warmup,
                        sessionStore = null,
                        chatId = chatId,
                        seedIsForum = false,
                        mainContext = dispatcher,
                        markupContext = dispatcher,
                    ).create()
                try {
                    advanceUntilIdle()
                    assertEquals(101 - unread, store.state.anchorMessageId)
                    assertTrue(store.state.anchorAtTop)
                    assertEquals(1, client.historyCalls)
                } finally {
                    store.dispose()
                }
            }
        }

    @Test
    fun explicitInitialJumpOutranksUnreadAnchor() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val chatId = PeerId(5)
            val warmup =
                FakeWarmup().apply {
                    storedChats[chatId.value] =
                        Chat(
                            id = chatId,
                            title = "Dialog",
                            lastMessageId = 100,
                            unreadCount = 20,
                        )
                }
            val client = FakeClient().apply { configureUnreadHistory() }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup,
                    sessionStore = null,
                    chatId = chatId,
                    jumpToMessageId = 90,
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                assertEquals(90, store.state.anchorMessageId)
                assertFalse(store.state.anchorAtTop)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun openingReadDialogKeepsSavedScrollAnchor() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val chatId = PeerId(5)
            val warmup =
                FakeWarmup().apply {
                    storedChats[chatId.value] =
                        Chat(
                            id = chatId,
                            title = "Dialog",
                            lastMessageId = 100,
                            dialogScrollMessageId = 90,
                            unreadCount = 0,
                            readInboxMaxId = 100,
                        )
                }
            val client = FakeClient().apply { configureUnreadHistory() }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup,
                    sessionStore = null,
                    chatId = chatId,
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                assertEquals(90, store.state.anchorMessageId)
                assertFalse(store.state.anchorAtTop)
                assertEquals(1, client.historyCalls)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun unreadAlbumCanBeAcknowledgedWhenItsHeadIsVisible() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val chatId = PeerId(5)
            val warmup =
                FakeWarmup().apply {
                    storedChats[chatId.value] =
                        Chat(
                            id = chatId,
                            title = "Channel",
                            lastMessageId = 100,
                            unreadCount = 2,
                            readInboxMaxId = 98,
                        )
                }
            val client =
                FakeClient().apply {
                    history =
                        listOf(
                            topicMessage(100).copy(groupedId = 7),
                            topicMessage(99).copy(groupedId = 7),
                            topicMessage(98),
                        )
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup,
                    sessionStore = null,
                    chatId = chatId,
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                assertEquals(99, store.state.anchorMessageId)
                assertTrue(store.state.anchorAtTop)
                store.accept(DialogStore.Intent.VisibleRead(100, atLiveEdge = true))
                advanceUntilIdle()
                assertEquals(100, store.state.readInboxMaxId)
                assertEquals(0, store.state.unreadCount)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun commentThreadSeedsFromRoomCacheWhileRefreshingReplies() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val chatId = PeerId(5)
            val gate = CompletableDeferred<Unit>()
            val client =
                object : FakeClient() {
                    override suspend fun getReplies(
                        chatId: PeerId,
                        msgId: Int,
                        limit: Int,
                        offsetId: Int,
                        addOffset: Int,
                    ): Outcome<List<Message>> {
                        repliesCalls++
                        lastRepliesTop = msgId
                        gate.await()
                        return Outcome.Ok(
                            listOf(
                                topicMessage(12).copy(replyToMsgId = 42, replyToTopId = 42),
                                topicMessage(9).copy(replyToMsgId = 42, replyToTopId = 42),
                            ),
                        )
                    }
                }
            val warmup =
                FakeWarmup().apply {
                    storedMessages[chatId.value] =
                        listOf(
                            client.topicMessage(10).copy(replyToMsgId = 42, replyToTopId = 42),
                            client.topicMessage(99).copy(replyToMsgId = 77, replyToTopId = 77),
                        )
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup,
                    sessionStore = null,
                    chatId = chatId,
                    threadTopMsgId = 42,
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                runCurrent()
                assertEquals(listOf(10), store.state.messages.map { it.id.id })
                assertTrue(store.state.fromCache)
                assertFalse(store.state.loading)
                gate.complete(Unit)
                advanceUntilIdle()
                assertEquals(listOf(12, 9), store.state.messages.map { it.id.id })
                assertFalse(store.state.fromCache)
                assertEquals(1, client.repliesCalls)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun avatarLessSenderProfilesResolveConcurrentlyWithSemaphoreBound() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val chatId = PeerId(5)
            val inFlight = java.util.concurrent.atomic.AtomicInteger(0)
            val maxInFlight = java.util.concurrent.atomic.AtomicInteger(0)
            val gate = CompletableDeferred<Unit>()
            val client =
                object : FakeClient() {
                    override suspend fun getProfileInBackground(peerId: PeerId): Outcome<Profile> {
                        if (peerId != chatId) {
                            val active = inFlight.incrementAndGet()
                            maxInFlight.updateAndGet { prev -> maxOf(prev, active) }
                            gate.await()
                            inFlight.decrementAndGet()
                        }
                        return Outcome.Ok(
                            Profile(
                                id = peerId,
                                kind = if (peerId == chatId) "group" else "user",
                                title = "User ${peerId.value}",
                                avatarCacheKey = "avatar:${peerId.value}",
                            ),
                        )
                    }
                }.apply {
                    history =
                        (1..6).reversed().map { idx ->
                            topicMessage(idx).copy(
                                outgoing = false,
                                senderId = PeerId(100L + idx),
                                senderName = "Sender $idx",
                                senderPhotoCacheKey = null,
                            )
                        }
                }
            val warmup =
                FakeWarmup().apply {
                    storedChats[chatId.value] = Chat(chatId, "Group", isGroup = true)
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup,
                    sessionStore = null,
                    chatId = chatId,
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                runCurrent()
                assertEquals(4, maxInFlight.get())
                gate.complete(Unit)
                advanceUntilIdle()
                (1..6).forEach { idx ->
                    assertEquals(
                        "avatar:${100L + idx}",
                        store.state.senders[PeerId(100L + idx)]?.avatarCacheKey,
                    )
                }
            } finally {
                store.dispose()
            }
        }

    @Test
    fun serverCountersDuringContentReceiptAreNotDecrementedTwice() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val gate = CompletableDeferred<Unit>()
            val client =
                FakeClient().apply {
                    unreadMentions = listOf(topicMessage(44), topicMessage(45))
                    readContentsGate = gate
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                client.events.emit(MtprotoUpdate.UnreadMentions(PeerId(5), 2))
                store.accept(DialogStore.Intent.VisibleWindow(setOf(44)))
                client.events.emit(MtprotoUpdate.UnreadMentions(PeerId(5), 1))
                gate.complete(Unit)
                advanceUntilIdle()
                assertEquals(1, store.state.unreadMentionsCount)
                assertEquals(listOf(listOf(44)), client.readContentIds)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun inheritedMutedChannelShowsUnmuteAndMuteWritesTheCache() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val chatId = PeerId(-100)
            val warmup = FakeWarmup()
            warmup.storedChats[chatId.value] =
                Chat(
                    id = chatId,
                    title = "News",
                    isChannel = true,
                    muted = false,
                    muteOverride = false,
                )
            val client =
                FakeClient().apply {
                    notifyByKind =
                        mapOf(
                            "users" to NotifySettings(),
                            "chats" to NotifySettings(),
                            "broadcasts" to NotifySettings(muteUntil = Int.MAX_VALUE),
                        )
                    notifyOk = true
                    profileKindOverride = "channel"
                    profileAccess = null
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup,
                    sessionStore = null,
                    chatId = chatId,
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                assertTrue(store.state.muted)
                assertEquals(
                    ReadOnlyBarAction.Unmute,
                    readOnlyBarAction(
                        isChannel = true,
                        isGroup = false,
                        left = false,
                        muted = store.state.muted,
                        blockedByMe = false,
                    ),
                )
                store.accept(DialogStore.Intent.ReadOnlyBar)
                advanceUntilIdle()
                assertFalse(store.state.muted)
                val saved = warmup.upsertedChats.last()
                assertEquals(chatId, saved.id)
                assertFalse(saved.muted)
                assertTrue(saved.muteOverride)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun joinPublishesTheChatListRow() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val chatId = PeerId(-100)
            val warmup = FakeWarmup()
            warmup.storedChats[chatId.value] =
                Chat(
                    id = chatId,
                    title = "News",
                    isChannel = true,
                    left = true,
                    accessKnown = true,
                    canSendPlain = false,
                    canSendPhotos = false,
                )
            val client =
                FakeClient().apply {
                    joinOk = true
                    profileKindOverride = "channel"
                    profileAccess = null
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup,
                    sessionStore = null,
                    chatId = chatId,
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                store.accept(DialogStore.Intent.ReadOnlyBar)
                advanceUntilIdle()
                assertFalse(store.state.left)
                val noted = client.notedChats.last()
                assertEquals(chatId, noted.id)
                assertFalse(noted.left)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun explicitUnmuteStaysUnmutedWhenBroadcastsAreMuted() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val chatId = PeerId(-100)
            val warmup = FakeWarmup()
            warmup.storedChats[chatId.value] =
                Chat(
                    id = chatId,
                    title = "News",
                    isChannel = true,
                    muted = false,
                    muteOverride = true,
                )
            val client =
                FakeClient().apply {
                    notifyByKind =
                        mapOf(
                            "broadcasts" to NotifySettings(muteUntil = Int.MAX_VALUE),
                            "users" to NotifySettings(),
                            "chats" to NotifySettings(),
                        )
                    profileKindOverride = "channel"
                    profileAccess = null
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup,
                    sessionStore = null,
                    chatId = chatId,
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                assertFalse(store.state.muted)
                assertEquals(
                    ReadOnlyBarAction.Mute,
                    readOnlyBarAction(
                        isChannel = true,
                        isGroup = false,
                        left = false,
                        muted = store.state.muted,
                        blockedByMe = false,
                    ),
                )
            } finally {
                store.dispose()
            }
        }

    @Test
    fun unspecifiedNotifyUpdateDoesNotUnmuteAnExplicitMute() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val chatId = PeerId(-100)
            val warmup = FakeWarmup()
            warmup.storedChats[chatId.value] =
                Chat(
                    id = chatId,
                    title = "News",
                    isChannel = true,
                    muted = true,
                    muteOverride = true,
                )
            val client = FakeClient()
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup,
                    sessionStore = null,
                    chatId = chatId,
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                advanceUntilIdle()
                assertTrue(store.state.muted)
                client.events.emit(
                    MtprotoUpdate.NotifySettingsChanged(
                        peerKind = "peer",
                        chatId = chatId,
                        muteUntil = 0,
                        muteSpecified = false,
                    ),
                )
                advanceUntilIdle()
                assertTrue(store.state.muted)
                assertTrue(warmup.upsertedChats.isEmpty() || warmup.upsertedChats.last().muted)
            } finally {
                store.dispose()
            }
        }

    private class FakeMeta : SessionMetadataStore() {
        val values = mutableMapOf<String, String>()

        override suspend fun readMeta(key: String): String? = values[key]

        override suspend fun writeMeta(
            key: String,
            value: String,
        ) {
            values[key] = value
        }
    }

    private class FakeWarmup(
        mediaFiles: org.monogram.core.database.OutgoingMediaFiles? = null,
    ) : OfflineWarmup(outgoingMediaFiles = mediaFiles) {
        val queuedMedia =
            MutableStateFlow<List<org.monogram.core.database.entity.OutgoingMediaSend>>(emptyList())

        override fun observeOutgoingMediaSends() = queuedMedia

        override suspend fun retainAndEnqueueOutgoingMedia(
            batch: org.monogram.core.database.entity.OutgoingMediaBatchEntity,
            uploads: List<org.monogram.core.database.OutgoingMediaUpload>,
            maxTotalBytes: Long,
            expectedEpoch: Long,
            draftSnapshot: CloudDraftState?,
            consumeDraft: Boolean,
        ): org.monogram.core.database.OutgoingMediaAdmission {
            enqueueGate?.await()
            check(!enqueueFails)
            val send =
                org.monogram.core.database.entity.OutgoingMediaSend(
                    batch,
                    uploads.mapIndexed { index, upload ->
                        org.monogram.core.database.entity.OutgoingMediaItemEntity(
                            checkNotNull(upload.message.randomId),
                            batch.batchId,
                            index,
                            upload.mimeType,
                            org.monogram.core.database.RetainedMediaSource(
                                java.util.UUID
                                    .randomUUID()
                                    .toString() + ".bin",
                                3,
                                "0".repeat(64),
                            ),
                            upload.message,
                        )
                    },
                )
            queuedMedia.value += send
            return org.monogram.core.database.OutgoingMediaAdmission(
                send,
                draftSnapshot != null && consumeDraft,
            )
        }

        val queuedText =
            MutableStateFlow<List<org.monogram.core.database.entity.OutgoingTextSendEntity>>(
                emptyList(),
            )
        var enqueueGate: CompletableDeferred<Unit>? = null
        var enqueueFails = false

        override fun observeOutgoingTextSends() = queuedText

        override suspend fun enqueueOutgoingTextSend(
            row: org.monogram.core.database.entity.OutgoingTextSendEntity,
            expectedEpoch: Long,
            draftSnapshot: CloudDraftState?,
            consumeDraft: Boolean,
        ): Boolean {
            enqueueGate?.await()
            check(!enqueueFails)
            queuedText.value += row
            return draftSnapshot != null && consumeDraft
        }

        var newerSliceGate: CompletableDeferred<Unit>? = null
        var newerSliceRows: List<Message> = emptyList()
        var newerSliceCovered = true
        var olderSlice: org.monogram.core.database.HistorySlice? = null
        var latestSlice: org.monogram.core.database.HistorySlice? = null

        override suspend fun historySlice(
            chatId: PeerId,
            beforeId: Int?,
            afterId: Int?,
            limit: Int,
        ): org.monogram.core.database.HistorySlice {
            if (beforeId != null) olderSlice?.let { return it }
            if (beforeId == null && afterId == null) latestSlice?.let { return it }
            if (afterId == null || newerSliceGate == null) {
                return super.historySlice(
                    chatId,
                    beforeId,
                    afterId,
                    limit,
                )
            }
            newerSliceGate?.await()
            return org.monogram.core.database.HistorySlice(
                newerSliceRows.filter { it.id.id > afterId },
                newerSliceCovered,
                emptyList(),
                false,
                newerSliceCovered,
                true,
            )
        }

        var olderPage: List<Message> = emptyList()
        var beforeDatePage: List<Message> = emptyList()

        override suspend fun olderMessages(
            chatId: PeerId,
            beforeId: Int,
            limit: Int,
        ): List<Message> {
            val fromPage = olderPage.filter { it.id.id < beforeId }.take(limit)
            if (fromPage.isNotEmpty()) return fromPage
            return storedMessages[chatId.value]
                .orEmpty()
                .filter { it.id.id < beforeId }
                .sortedByDescending { it.id.id }
                .take(limit)
        }

        override suspend fun newerMessages(
            chatId: PeerId,
            afterId: Int,
            limit: Int,
        ) = storedMessages[chatId.value]
            .orEmpty()
            .filter { it.id.id > afterId }
            .sortedBy { it.id.id }
            .take(limit)

        override suspend fun messagesBeforeDate(
            chatId: PeerId,
            beforeDate: Int,
            limit: Int,
        ): List<Message> {
            if (beforeDatePage.isNotEmpty()) {
                return beforeDatePage.filter { it.date <= beforeDate.toLong() }.take(limit)
            }
            return storedMessages[chatId.value]
                .orEmpty()
                .filter { it.date <= beforeDate.toLong() && it.id.id > 0 }
                .sortedByDescending { it.id.id }
                .take(limit)
        }

        val storedMessages = mutableMapOf<Long, List<Message>>()
        val storedChats = mutableMapOf<Long, Chat>()
        val upsertedChats = mutableListOf<Chat>()

        override suspend fun chats(): List<Chat> = storedChats.values.toList()

        override suspend fun upsertChats(chats: List<Chat>) {
            upsertedChats += chats
            chats.forEach { storedChats[it.id.value] = it }
        }

        val drafts = mutableMapOf<String, String>()
        val cloudDrafts = mutableMapOf<String, CloudDraftState>()
        val draftChanges = MutableStateFlow(0L)
        var draftSaveGate: CompletableDeferred<Unit>? = null

        override suspend fun cloudDraftState(
            chatId: PeerId,
            threadId: Int,
        ): CloudDraftState {
            val key = draftMetaKey(chatId.value, threadId)
            return cloudDrafts[key] ?: CloudDraftState(
                CloudDraft(
                    chatId,
                    threadId,
                    text = drafts[key].orEmpty(),
                ),
            )
        }

        override fun observeCloudDraft(
            chatId: PeerId,
            threadId: Int,
        ) = draftChanges.map { cloudDraftState(chatId, threadId) }

        private fun putDraft(state: CloudDraftState): CloudDraftState {
            val key = draftMetaKey(state.draft.chatId.value, state.draft.threadId)
            cloudDrafts[key] = state
            if (state.draft.text.isEmpty()) drafts.remove(key) else drafts[key] = state.draft.text
            draftChanges.value++
            return state
        }

        override suspend fun saveLocalCloudDraft(
            draft: CloudDraft,
            markdown: Boolean?,
        ): CloudDraftState {
            draftSaveGate?.await()
            return putDraft(
                cloudDraftState(draft.chatId, draft.threadId).localEdit(
                    draft,
                    markdown = markdown,
                ),
            )
        }

        override suspend fun discardLocalCloudDraft(
            chatId: PeerId,
            threadId: Int,
        ): CloudDraftState =
            putDraft(
                cloudDraftState(chatId, threadId).localEdit(
                    CloudDraft(chatId, threadId),
                    discardUnsupported = true,
                ),
            )

        override suspend fun applyCloudDraft(
            draft: CloudDraft,
            expectedRevision: Long?,
        ) {
            val current = cloudDraftState(draft.chatId, draft.threadId)
            if (expectedRevision != null && current.revision != expectedRevision) return
            putDraft(current.mergeRemote(draft))
        }

        val upserted = mutableListOf<Message>()
        val deletedIds = mutableListOf<Int>()

        override suspend fun messages(
            chatId: PeerId,
            limit: Int,
        ) = storedMessages[chatId.value]
            .orEmpty()
            .sortedByDescending { it.id.id }
            .take(limit)

        override suspend fun messagesByIds(
            chatId: PeerId,
            ids: List<Int>,
        ): List<Message> {
            val byId = storedMessages[chatId.value].orEmpty().associateBy { it.id.id }
            return ids.mapNotNull { byId[it] }
        }

        override suspend fun draft(
            chatId: PeerId,
            threadId: Int,
        ) = drafts[draftMetaKey(chatId.value, threadId)].orEmpty()

        override suspend fun setDraft(
            chatId: PeerId,
            threadId: Int,
            text: String,
        ) {
            saveLocalCloudDraft(
                cloudDraftState(chatId, threadId).draft.copy(
                    text = text,
                    entitiesJson = null,
                ),
            )
        }

        override suspend fun upsertMessages(messages: List<Message>) {
            upserted += messages
            messages.forEach { message ->
                val rows =
                    storedMessages[message.id.chatId.value]
                        .orEmpty()
                        .filter { it.id.id != message.id.id }
                storedMessages[message.id.chatId.value] = rows + message
            }
        }

        override suspend fun deleteMessage(
            chatId: PeerId,
            messageId: Int,
        ) {
            deletedIds += messageId
            storedMessages[chatId.value] =
                storedMessages[chatId.value].orEmpty().filter { it.id.id != messageId }
        }

        val bulkDeletes = mutableListOf<Pair<PeerId?, List<Int>>>()
        val reconciled = mutableListOf<Triple<Int, Message, Long?>>()

        override suspend fun reconcileOutgoing(
            pendingId: Int,
            message: Message,
            randomId: Long?,
        ) {
            reconciled += Triple(pendingId, message, randomId)
            super.reconcileOutgoing(pendingId, message, randomId)
        }

        override suspend fun deleteMessages(
            chatId: PeerId?,
            messageIds: Collection<Int>,
        ) {
            bulkDeletes += chatId to messageIds.toList()
            storedMessages.keys
                .toList()
                .filter { chatId == null || it == chatId.value }
                .forEach { id ->
                    storedMessages[id] =
                        storedMessages[id].orEmpty().filterNot { it.id.id in messageIds }
                }
        }
    }

    @Test
    fun htmlAndHeadingsSharePreviewPendingAndRpcPayload() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val client = FakeClient().apply { sendGate = CompletableDeferred() }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                    isPremium = { true },
                ).create()
            try {
                val raw = "## Title\n<b>👋</b> <a href=\"https://example.com\">link</a>"
                store.accept(DialogStore.Intent.DraftChanged(raw))
                advanceTimeBy(151)
                runCurrent()
                assertTrue(store.state.draftHasMarkdown)
                assertEquals(raw, store.state.draftPreview?.text)
                assertFalse(store.state.draftFormatting)
                store.accept(DialogStore.Intent.SetDraftFormatting(true))
                advanceTimeBy(151)
                runCurrent()
                val preview = store.state.draftPreview!!
                assertEquals("Title\n👋 link", preview.text)
                store.accept(DialogStore.Intent.Send())
                assertEquals(preview.text, client.lastSendText)
                assertEquals(
                    preview.entities,
                    org.monogram.core.models.TextEntities
                        .parse(client.lastSendEntities),
                )
                val pending = store.state.messages.single { it.pending }
                assertEquals(preview.text, pending.text)
                assertEquals(preview.entities, pending.entities)
                client.sendGate!!.complete(Unit)
                advanceUntilIdle()
            } finally {
                store.dispose()
            }
        }

    @Test
    fun updateMessageIdBeforeRpcReturnStillReconcilesRoomWithRandomId() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val gate = CompletableDeferred<Unit>()
            val client = FakeClient().apply { sendGate = gate }
            val cache = FakeWarmup()
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = cache,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                store.accept(DialogStore.Intent.Send("race"))
                advanceUntilIdle()
                val pending = store.state.messages.single { it.pending && it.text == "race" }
                val randomId = pending.randomId!!
                val nextId = client.nextSendId
                client.events.emit(MtprotoUpdate.Ignored("UpdateMessageId:$randomId:$nextId"))
                advanceUntilIdle()
                assertEquals(1, store.state.messages.count { it.text == "race" })
                gate.complete(Unit)
                advanceUntilIdle()
                assertEquals(1, store.state.messages.count { it.text == "race" })
                val sent = store.state.messages.single { it.text == "race" }
                assertEquals(nextId, sent.id.id)
                assertEquals(randomId, sent.randomId)
                assertTrue(cache.reconciled.any { it.second.id.id == nextId && it.third == randomId })
                assertEquals(listOf(nextId), cache.messages(PeerId(5)).map { it.id.id })
            } finally {
                store.dispose()
            }
        }

    @Test
    fun rapidDoubleSendWhileDraftFormattingIsInFlightSendsOnce() =
        runTest {
            val main = StandardTestDispatcher(testScheduler)
            val markup = StandardTestDispatcher(testScheduler)
            val client = FakeClient()
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    seedIsForum = false,
                    mainContext = main,
                    markupContext = markup,
                ).create()
            try {
                runCurrent()
                store.accept(DialogStore.Intent.Send("double-tap"))
                assertTrue(store.state.sending)
                store.accept(DialogStore.Intent.Send("double-tap"))
                advanceUntilIdle()
                assertEquals(listOf("double-tap"), client.sentTexts)
                assertEquals(1, store.state.messages.count { it.text == "double-tap" })
            } finally {
                store.dispose()
            }
        }

    @Test
    fun markdownDetectionWaitsForTypingPauseWithoutHidingKnownFormatting() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    FakeClient(),
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                    isPremium = { true },
                ).create()
            try {
                store.accept(DialogStore.Intent.DraftChanged("**bold**"))
                assertFalse(store.state.draftHasMarkdown)
                advanceTimeBy(151)
                runCurrent()
                assertTrue(store.state.draftHasMarkdown)
                store.accept(DialogStore.Intent.DraftChanged("**bold** a"))
                assertTrue(store.state.draftHasMarkdown)
                assertEquals(null, store.state.draftPreview)
                advanceTimeBy(100)
                store.accept(DialogStore.Intent.DraftChanged("plain"))
                advanceTimeBy(100)
                assertTrue(store.state.draftHasMarkdown)
                assertEquals(null, store.state.draftPreview)
                advanceTimeBy(51)
                runCurrent()
                assertFalse(store.state.draftHasMarkdown)
                assertEquals("plain", store.state.draftPreview?.text)
                store.accept(DialogStore.Intent.DraftChanged(""))
                assertFalse(store.state.draftHasMarkdown)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun literalAndFormattedPayloadsMatchPendingAndPreview() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val client = FakeClient().apply { sendGate = CompletableDeferred() }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                    isPremium = { true },
                ).create()
            try {
                store.accept(DialogStore.Intent.DraftChanged("mediatek,gpio_usage_mapping"))
                store.accept(DialogStore.Intent.Send())
                assertEquals("mediatek,gpio_usage_mapping", client.lastSendText)
                assertTrue(
                    org.monogram.core.models.TextEntities
                        .parse(client.lastSendEntities)
                        .isEmpty(),
                )
                val literal = store.state.messages.single { it.pending }
                assertEquals(client.lastSendText, literal.text)
                assertTrue(literal.entities.isEmpty())
                client.sendGate!!.complete(Unit)
                advanceUntilIdle()
                client.sendGate = CompletableDeferred()
                store.accept(DialogStore.Intent.DraftChanged("👋 **bold** and __italic__"))
                advanceTimeBy(151)
                runCurrent()
                assertTrue(store.state.draftHasMarkdown)
                assertFalse(store.state.draftFormatting)
                store.accept(DialogStore.Intent.SetDraftFormatting(true))
                advanceTimeBy(151)
                runCurrent()
                val preview = store.state.draftPreview!!
                store.accept(DialogStore.Intent.Send())
                assertEquals(preview.text, client.lastSendText)
                assertEquals(
                    preview.entities,
                    org.monogram.core.models.TextEntities
                        .parse(client.lastSendEntities),
                )
                val pending = store.state.messages.single { it.pending }
                assertEquals(preview.text, pending.text)
                assertEquals(preview.entities, pending.entities)
                assertFalse(store.state.draftFormatting)
                client.sendGate!!.complete(Unit)
                advanceUntilIdle()
            } finally {
                store.dispose()
            }
        }

    @Test
    fun formattedAlbumCaptionAndRetryKeepEntities() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val client = FakeClient().apply { uploadError = "MEDIA_INVALID" }
            val files =
                List(2) {
                    kotlin.io.path
                        .createTempFile(suffix = ".jpg")
                        .toFile()
                        .apply { writeBytes(byteArrayOf(1, 2)) }
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                    isPremium = { true },
                ).create()
            try {
                store.accept(DialogStore.Intent.DraftChanged("**caption**"))
                store.accept(DialogStore.Intent.SetDraftFormatting(true))
                store.accept(
                    DialogStore.Intent.SendAlbum(
                        files.map {
                            org.monogram.core.models.UploadItem(
                                it.absolutePath,
                                "photo",
                            )
                        },
                    ),
                )
                advanceUntilIdle()
                val item = client.lastAlbum!!.first()
                assertEquals("caption", item.caption)
                assertEquals(listOf(TextEntity("bold", 0, 7)), item.captionEntities)
                assertTrue(store.state.messages.any { it.failed && it.entities == item.captionEntities })
                client.uploadError = null
                store.accept(DialogStore.Intent.RetryFailed)
                advanceUntilIdle()
                val retried = client.lastAlbum!!.single { it.path == item.path }
                assertEquals(item.caption, retried.caption)
                assertEquals(item.captionEntities, retried.captionEntities)
            } finally {
                store.dispose()
                files.forEach { it.delete() }
            }
        }

    @Test
    fun singleMediaAndIndependentAlbumCaptionsKeepTheirPayloads() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val files =
                List(2) {
                    kotlin.io.path
                        .createTempFile(suffix = ".jpg")
                        .toFile()
                        .apply { writeBytes(byteArrayOf(1)) }
                }
            val client = FakeClient()
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                    isPremium = { true },
                ).create()
            try {
                store.accept(DialogStore.Intent.DraftChanged("mediatek,gpio_usage_mapping"))
                store.accept(DialogStore.Intent.SendUpload(files[0].absolutePath, "photo"))
                advanceUntilIdle()
                assertEquals("mediatek,gpio_usage_mapping", client.lastUpload!!.caption)
                assertTrue(client.lastUpload!!.captionEntities.isEmpty())
                store.accept(DialogStore.Intent.DraftChanged("__caption__"))
                store.accept(DialogStore.Intent.SetDraftFormatting(true))
                store.accept(DialogStore.Intent.SendUpload(files[0].absolutePath, "photo"))
                advanceUntilIdle()
                assertEquals("caption", client.lastUpload!!.caption)
                assertEquals(
                    listOf(TextEntity("italic", 0, 7)),
                    client.lastUpload!!.captionEntities,
                )
                store.accept(
                    DialogStore.Intent.AttachMedia(
                        listOf(
                            org.monogram.core.models.UploadItem(
                                files[0].absolutePath,
                                "photo",
                                caption = "**literal**",
                            ),
                        ),
                    ),
                )
                store.accept(DialogStore.Intent.Send())
                advanceUntilIdle()
                assertEquals("**literal**", client.lastUpload!!.caption)
                assertTrue(client.lastUpload!!.captionEntities.isEmpty())
                val items =
                    files.mapIndexed { i, file ->
                        org.monogram.core.models.UploadItem(
                            file.absolutePath,
                            "photo",
                            caption = "**literal$i**",
                        )
                    }
                store.accept(DialogStore.Intent.SendAlbum(items))
                advanceUntilIdle()
                assertEquals(items.map { it.caption }, client.lastAlbum!!.map { it.caption })
                assertTrue(client.lastAlbum!!.all { it.captionEntities.isEmpty() })
            } finally {
                store.dispose()
                files.forEach { it.delete() }
            }
        }

    @Test
    fun restoredRetryKeepsPayloadAndCurrentDraft() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val entities = listOf(TextEntity("underline", 0, 4))
            val saved =
                Message(
                    MessageId(PeerId(5), -9),
                    null,
                    "**literal**",
                    1L,
                    outgoing = true,
                    failed = true,
                    entities = entities,
                )
            val warmup = FakeWarmup().apply { storedMessages[5L] = listOf(saved) }
            val client = FakeClient()
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup,
                    sessionStore = null,
                    chatId = PeerId(5),
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                    isPremium = { true },
                ).create()
            try {
                store.accept(DialogStore.Intent.DraftChanged("__new draft__"))
                store.accept(DialogStore.Intent.SetDraftFormatting(true))
                store.accept(DialogStore.Intent.RetryFailed)
                advanceUntilIdle()
                assertEquals(saved.text, client.lastSendText)
                assertEquals(
                    entities,
                    org.monogram.core.models.TextEntities
                        .parse(client.lastSendEntities),
                )
                assertEquals("__new draft__", store.state.draft)
                assertTrue(store.state.draftFormatting)
            } finally {
                store.dispose()
            }
        }

    @Test
    fun editingKeepsServerEntitiesAndLiteralMarkers() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val entities = listOf(TextEntity("underline", 0, 4), TextEntity("bold", 5, 4))
            val message =
                Message(
                    MessageId(PeerId(5), 77),
                    null,
                    "keep bold **literal**",
                    1L,
                    outgoing = true,
                    entities = entities,
                )
            val client = FakeClient()
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                store.accept(DialogStore.Intent.Edit(message))
                assertFalse(store.state.draftFormatting)
                assertEquals(entities, store.state.draftEntities)
                store.accept(DialogStore.Intent.Send())
                advanceUntilIdle()
                assertEquals(message.text, client.lastEditText)
                assertEquals(
                    entities,
                    org.monogram.core.models.TextEntities
                        .parse(client.lastEditEntities),
                )
            } finally {
                store.dispose()
            }
        }

    @Test
    fun nonPremiumMarkdownIntentKeepsLiteralSourceAndExplicitEntities() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val client = FakeClient()
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                    isPremium = { false },
                ).create()
            try {
                store.accept(DialogStore.Intent.DraftChanged("**literal**"))
                store.accept(DialogStore.Intent.SetDraftFormatting(true))
                assertFalse(store.state.draftFormatting)
                store.accept(
                    DialogStore.Intent.SetDraftEntities(
                        listOf(
                            TextEntity(
                                "underline",
                                2,
                                7,
                            ),
                        ),
                    ),
                )
                store.accept(DialogStore.Intent.Send())
                advanceUntilIdle()
                assertEquals("**literal**", client.lastSendText)
                assertEquals(
                    listOf(TextEntity("underline", 2, 7)),
                    org.monogram.core.models.TextEntities
                        .parse(client.lastSendEntities),
                )
            } finally {
                store.dispose()
            }
        }

    @Test
    fun notifyDefaultsAreFetchedConcurrentlyOnDialogOpen() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val requestedKinds = mutableListOf<String>()
            val releaseSettings = CompletableDeferred<Unit>()
            val client =
                object : FakeClient() {
                    override suspend fun getNotifySettings(
                        peerKind: String,
                        chatId: PeerId,
                    ): Outcome<NotifySettings> {
                        requestedKinds += peerKind
                        releaseSettings.await()
                        return Outcome.Ok(
                            if (peerKind == "chats") NotifySettings(muteUntil = Int.MAX_VALUE) else NotifySettings(),
                        )
                    }
                }
            val store =
                DialogStoreFactory(
                    DefaultStoreFactory(),
                    client,
                    warmup = null,
                    sessionStore = null,
                    chatId = PeerId(5),
                    mainContext = dispatcher,
                    markupContext = dispatcher,
                ).create()
            try {
                runCurrent()
                assertEquals(listOf("users", "chats", "broadcasts"), requestedKinds)
                assertFalse(store.state.muted)

                releaseSettings.complete(Unit)
                advanceUntilIdle()
                assertTrue(store.state.muted)
            } finally {
                store.dispose()
            }
        }

    private open class FakeClient(
        private val topicCount: Int = 1,
    ) : MtprotoClient {
        var viewerPageResult: Outcome<org.monogram.core.models.MessageViewerPage> =
            Outcome.Ok(
                org.monogram.core.models
                    .MessageViewerPage(emptyList(), 0, null),
            )
        var viewerPageGate: CompletableDeferred<Unit>? = null
        val viewerPageOffsets = mutableListOf<String?>()

        override suspend fun getReactionUsersPage(
            chatId: PeerId,
            messageId: Int,
            offset: String?,
        ): Outcome<org.monogram.core.models.MessageViewerPage> {
            viewerPageOffsets += offset
            val response = viewerPageResult
            viewerPageGate?.await()
            return response
        }

        override suspend fun getPollVotersPage(
            chatId: PeerId,
            messageId: Int,
            offset: String?,
        ) = getReactionUsersPage(chatId, messageId, offset)

        var pollCloseCalls = 0
        var pollCloseResult: Outcome<Unit> = Outcome.Ok(Unit)
        var pollCloseGate: CompletableDeferred<Unit>? = null

        override suspend fun closePoll(
            chatId: PeerId,
            messageId: Int,
        ): Outcome<Unit> {
            pollCloseCalls++
            pollCloseGate?.await()
            return pollCloseResult
        }

        var pollVoteCalls = 0
        var pollOptions: List<ByteArray> = emptyList()
        var pollVoteGate: CompletableDeferred<Unit>? = null
        var pollVoteResult: Outcome<Unit> = Outcome.Ok(Unit)
        var pollRead: Outcome<Message?> = Outcome.Err("fixture message unavailable")

        override suspend fun sendPollVote(
            chatId: PeerId,
            messageId: Int,
            options: List<ByteArray>,
        ): Outcome<Unit> {
            pollVoteCalls++
            pollOptions = options
            pollVoteGate?.await()
            return pollVoteResult
        }

        var pollReadCalls = 0
        var pollReadGate: CompletableDeferred<Unit>? = null

        override suspend fun getMessage(
            chatId: PeerId,
            messageId: Int,
        ): Outcome<Message?> {
            pollReadCalls++
            val response = pollRead
            pollReadGate?.await()
            return response
        }

        var forumCalls = 0
        var emojiConfigCalls = 0
        val emojiFreeCalls = mutableListOf<Long>()

        override suspend fun animatedEmojiMax(): Outcome<Int> {
            emojiConfigCalls++
            return Outcome.Ok(10)
        }

        override suspend fun customEmojiIsFree(documentId: Long): Outcome<Boolean> {
            emojiFreeCalls += documentId
            return Outcome.Ok(true)
        }

        var forumError: String? = null
        var historyCalls = 0
        var repliesCalls = 0
        var readHistoryCalls = 0
        var unreadMentions: List<Message> = emptyList()
        var unreadReactions: List<Message> = emptyList()
        var lastMentionAddOffset = 0
        var lastReactionAddOffset = 0
        val readContentIds = mutableListOf<List<Int>>()
        var failReadContents = false
        var readContentsGate: CompletableDeferred<Unit>? = null
        var topicUnreadMentions = 0
        var topicUnreadReactions = 0
        var readMentionsCalls = 0
        var readReactionsCalls = 0
        var unreadMentionsError: String? = null
        var unreadReactionsError: String? = null
        val events = MutableSharedFlow<MtprotoUpdate>(replay = 64, extraBufferCapacity = 64)
        val readIds = mutableListOf<Int>()
        val typingSent = mutableListOf<Boolean>()
        var failRead = false
        var readGate: CompletableDeferred<Unit>? = null
        var lastRepliesTop = 0
        var lastSendReply = 0
        var lastSendTop = 0
        var lastSendEntities: String? = null
        var lastSendText: String? = null
        var lastEditText: String? = null
        var lastEditEntities: String? = null
        val sentTexts = mutableListOf<String>()
        var nextSendId = 200
        var sendGate: CompletableDeferred<Unit>? = null
        var lastCallback: Pair<Int, String>? = null
        var lastTodoToggle: Triple<Int, List<Int>, List<Int>>? = null
        var history: List<Message> = emptyList()
        var lastUpload: org.monogram.core.models.UploadItem? = null
        var lastAlbum: List<org.monogram.core.models.UploadItem>? = null
        var uploadGate: CompletableDeferred<Unit>? = null
        var uploadError: String? = null
        var lastResolve: String? = null
        var resolveIsBot: Boolean = true
        var lastMembersQuery: String? = null
        var lastContactsQuery: String? = null
        var members: List<ProfileMember> =
            listOf(
                ProfileMember(id = PeerId(7), title = "Ada", username = "ada"),
                ProfileMember(id = PeerId(8), title = "No Handle", username = null),
            )
        var contactsPeople: List<SearchPeer> =
            listOf(
                SearchPeer(
                    id = PeerId(11),
                    title = "Ada Global",
                    username = "ada_global",
                    kind = "user",
                ),
            )
        var lastInlineQuery: String? = null
        var lastInlineSend: String? = null
        val inlineOffsets = mutableListOf<String>()
        var inlinePaging = false
        var inlineEmptyPage = false
        var inlineGalleryKind: String = "gif"
        var savedGifCalls = 0
        var savedGifs: List<org.monogram.core.models.SavedGif> =
            listOf(
                org.monogram.core.models
                    .SavedGif(documentId = 11L, cacheKey = "gif:11"),
            )
        var stickerCatalogCalls = 0
        var stickerSetCalls = 0
        var stickerSetError: String? = null
        var stickerSetGate: CompletableDeferred<Unit>? = null
        var lastStickerHash = -1L
        var stickerSets =
            listOf(
                StickerPack(
                    id = 9L,
                    title = "Cats",
                    shortName = "cats",
                    count = 1,
                    isEmoji = false,
                    previewDocumentIds = emptyList(),
                    accessHash = 11L,
                ),
            )
        var loadedPack =
            StickerPack(
                id = 9L,
                title = "Cats",
                shortName = "cats",
                count = 1,
                isEmoji = false,
                previewDocumentIds = listOf(42L),
                accessHash = 11L,
            )
        var profileUsername: String? = null
        var lastDiscussionRead: Pair<Int, Int>? = null
        var lastForumOffsetTopic = 0
        var topicsById: List<Int> = emptyList()
        var topicsByIdCalls = 0
        var topicsByIdError: String? = null

        fun topicMessage(id: Int) =
            Message(
                id = MessageId(PeerId(5), id),
                senderId = PeerId(1),
                text = "msg$id",
                date = 1L,
                outgoing = false,
            )

        override suspend fun connect(): Outcome<Unit> = Outcome.Ok(Unit)

        override suspend fun sendAuthCode(phone: String) = unused<AuthState.AwaitingCode>()

        override suspend fun signIn(
            phone: String,
            phoneCodeHash: String,
            code: String,
        ) = unused<AuthState>()

        override suspend fun checkPassword(password: String) = unused<AuthState.Authorized>()

        override suspend fun getChats(): Outcome<List<Chat>> = Outcome.Ok(emptyList())

        override suspend fun loadMoreChats(
            offsetDate: Int,
            offsetId: Int,
            offsetPeerId: Long,
        ) = Outcome.Ok(emptyList<Chat>())

        override suspend fun getFolders(): Outcome<List<Folder>> = Outcome.Ok(emptyList())

        var historyError: String? = null
        var historyPage: List<Message>? = null
        var historyPagesByOffset: Map<Int, List<Message>> = emptyMap()
        var historyPageError: String? = null
        var historyPageGate: CompletableDeferred<Unit>? = null
        var searchGate: CompletableDeferred<Unit>? = null
        var searchResults: List<Message> = emptyList()
        var jumpPage: List<Message>? = null
        var jumpPageGate: CompletableDeferred<Unit>? = null
        var lastHistoryOffsetId = 0
        var lastHistoryOffsetDate = 0
        var historyGate: CompletableDeferred<Unit>? = null

        override suspend fun getHistory(
            chatId: PeerId,
            limit: Int,
        ): Outcome<List<Message>> {
            historyCalls++
            historyGate?.await()
            historyError?.let { return Outcome.Err(it) }
            return Outcome.Ok(history)
        }

        override suspend fun getHistoryPage(
            chatId: PeerId,
            limit: Int,
            offsetId: Int,
            offsetDate: Int,
            addOffset: Int,
        ): Outcome<List<Message>> {
            historyCalls++
            lastHistoryOffsetId = offsetId
            lastHistoryOffsetDate = offsetDate
            if (offsetDate != 0) {
                jumpPageGate?.await()
                return Outcome.Ok(jumpPage ?: historyPage ?: history)
            }
            if (offsetId != 0) historyPageGate?.await()
            historyPageError?.let { return Outcome.Err(it) }
            historyError?.let { return Outcome.Err(it) }
            return Outcome.Ok(historyPagesByOffset[offsetId] ?: historyPage ?: history)
        }

        var rawPages: Map<Int, HistoryPage> = emptyMap()

        override suspend fun getOlderHistoryPage(
            chatId: PeerId,
            limit: Int,
            offsetId: Int,
        ): Outcome<HistoryPage> {
            rawPages[offsetId]?.let { return Outcome.Ok(it) }
            val rows =
                if (offsetId == 0) {
                    getHistory(chatId, limit)
                } else {
                    getHistoryPage(
                        chatId,
                        limit,
                        offsetId,
                        0,
                        0,
                    )
                }
            return when (rows) {
                is Outcome.Err -> {
                    rows
                }

                is Outcome.Ok -> {
                    Outcome.Ok(
                        HistoryPage(
                            rows.value,
                            rows.value.size,
                            rows.value.minOfOrNull { it.id.id },
                        ),
                    )
                }
            }
        }

        var backgroundHistoryCalls = 0

        override suspend fun getHistoryPageBackground(
            chatId: PeerId,
            limit: Int,
            offsetId: Int,
            offsetDate: Int,
            addOffset: Int,
        ): Outcome<List<Message>> {
            backgroundHistoryCalls++
            return getHistoryPage(chatId, limit, offsetId, offsetDate, addOffset)
        }

        fun configureUnreadHistory() {
            history = (21..100).reversed().map(::topicMessage)
            historyPagesByOffset =
                mapOf(
                    21 to (1..20).reversed().map(::topicMessage),
                )
        }

        override suspend fun searchMessages(
            chatId: PeerId,
            query: String,
            limit: Int,
        ): Outcome<List<Message>> {
            searchGate?.await()
            return Outcome.Ok(searchResults)
        }

        var pinned: List<Message> = emptyList()
        var pinnedCalls = 0

        override suspend fun getPinnedMessages(
            chatId: PeerId,
            limit: Int,
        ): Outcome<List<Message>> {
            pinnedCalls++
            return Outcome.Ok(pinned)
        }

        override suspend fun sendText(
            chatId: PeerId,
            text: String,
            replyToMsgId: Int,
            entitiesJson: String?,
            topMsgId: Int,
            webpageUrl: String?,
            randomId: Long,
        ): Outcome<Message> {
            lastSendReply = replyToMsgId
            lastSendTop = topMsgId
            lastSendEntities = entitiesJson
            lastSendText = text
            sentTexts += text
            sendGate?.await()
            return Outcome.Ok(topicMessage(nextSendId++).copy(text = text, outgoing = true))
        }

        override suspend fun getProfileMembers(
            peerId: PeerId,
            filter: String,
            query: String,
            offset: Int,
            limit: Int,
        ): Outcome<ProfileMemberPage> {
            lastMembersQuery = query
            return Outcome.Ok(ProfileMemberPage(count = members.size, members = members))
        }

        override suspend fun contactsSearch(
            query: String,
            limit: Int,
        ): Outcome<ContactsSearch> {
            lastContactsQuery = query
            val people =
                contactsPeople.filter { peer ->
                    peer.title.contains(query, ignoreCase = true) ||
                        peer.username.orEmpty().contains(query, ignoreCase = true)
                }
            return Outcome.Ok(ContactsSearch(people = people))
        }

        override suspend fun resolveUsername(username: String): Outcome<org.monogram.core.models.ResolvedPeer> {
            lastResolve = username
            return Outcome.Ok(
                org.monogram.core.models.ResolvedPeer(
                    peerId = PeerId(99),
                    username = username,
                    title = username,
                    isBot = resolveIsBot,
                ),
            )
        }

        override suspend fun getInlineBotResults(
            chatId: PeerId,
            botId: PeerId,
            query: String,
            offset: String,
        ): Outcome<org.monogram.core.models.InlineBotResults> {
            lastInlineQuery = query
            inlineOffsets += offset
            if (inlineEmptyPage) {
                return Outcome.Ok(
                    org.monogram.core.models.InlineBotResults(
                        queryId = 7L,
                        gallery = true,
                        nextOffset = "more",
                        cacheTime = 30,
                        results = emptyList(),
                    ),
                )
            }
            if (inlinePaging && offset == "more") {
                return Outcome.Ok(
                    org.monogram.core.models.InlineBotResults(
                        queryId = 7L,
                        gallery = true,
                        cacheTime = 30,
                        results =
                            listOf(
                                org.monogram.core.models
                                    .InlineBotResult(id = "gif-1", kind = "gif"),
                                org.monogram.core.models
                                    .InlineBotResult(id = "gif-2", kind = "gif"),
                            ),
                    ),
                )
            }
            val result =
                if (inlineGalleryKind == "photo") {
                    org.monogram.core.models.InlineBotResult(
                        id = "p1",
                        kind = "photo",
                        thumbCacheKey = "photo:88",
                    )
                } else {
                    org.monogram.core.models
                        .InlineBotResult(id = "gif-1", kind = "gif")
                }
            return Outcome.Ok(
                org.monogram.core.models.InlineBotResults(
                    queryId = 7L,
                    gallery = true,
                    nextOffset = if (inlinePaging) "more" else null,
                    cacheTime = 30,
                    results = listOf(result),
                ),
            )
        }

        override suspend fun sendInlineBotResult(
            chatId: PeerId,
            queryId: Long,
            resultId: String,
            replyToMsgId: Int,
            topMsgId: Int,
        ): Outcome<Message> {
            lastInlineSend = resultId
            return Outcome.Ok(topicMessage(70).copy(outgoing = true, mediaKind = "gif"))
        }

        override suspend fun sendUploadedMedia(
            chatId: PeerId,
            item: org.monogram.core.models.UploadItem,
            replyToMsgId: Int,
            topMsgId: Int,
            entitiesJson: String?,
        ): Outcome<Message> {
            lastUpload = item
            uploadGate?.await()
            uploadError?.let { return Outcome.Err(it) }
            return Outcome.Ok(
                topicMessage(80).copy(
                    outgoing = true,
                    mediaKind = item.kind,
                    text = item.caption.ifBlank { null },
                ),
            )
        }

        override suspend fun sendUploadedAlbum(
            chatId: PeerId,
            items: List<org.monogram.core.models.UploadItem>,
            replyToMsgId: Int,
            topMsgId: Int,
        ): Outcome<List<Message>> {
            lastAlbum = items
            uploadGate?.await()
            uploadError?.let { return Outcome.Err(it) }
            return Outcome.Ok(
                items.mapIndexed { index, item ->
                    topicMessage(90 + index).copy(
                        outgoing = true,
                        mediaKind = item.kind,
                        groupedId = 5L,
                        text = item.caption.ifBlank { null },
                    )
                },
            )
        }

        override suspend fun getBotCallbackAnswer(
            chatId: PeerId,
            messageId: Int,
            dataHex: String,
        ): Outcome<org.monogram.core.models.BotCallbackAnswer> {
            lastCallback = messageId to dataHex
            return Outcome.Ok(
                org.monogram.core.models
                    .BotCallbackAnswer(message = "pong"),
            )
        }

        var todoCalls = 0
        var todoGate: CompletableDeferred<Unit>? = null
        var todoResult: Outcome<Unit> = Outcome.Ok(Unit)
        var lastTodoAppend: Triple<Int, Int, List<String>>? = null

        override suspend fun editChecklistText(
            chatId: PeerId,
            messageId: Int,
            edit: org.monogram.core.models.ChecklistTextEdit,
        ): Outcome<Unit> {
            todoCalls++
            todoGate?.await()
            if (todoResult is Outcome.Ok) {
                history =
                    history.map { message ->
                        if (message.id.id != messageId) {
                            message
                        } else {
                            message.copy(
                                checklist =
                                    message.checklist?.let { list ->
                                        if (edit.itemId == null) {
                                            list.copy(title = edit.text, entities = edit.entities)
                                        } else {
                                            list.copy(
                                                items =
                                                    list.items.map {
                                                        if (it.id == edit.itemId) {
                                                            it.copy(
                                                                text = edit.text,
                                                                entities = edit.entities,
                                                            )
                                                        } else {
                                                            it
                                                        }
                                                    },
                                            )
                                        }
                                    },
                            )
                        }
                    }
            }
            pollRead = Outcome.Ok(history.firstOrNull { it.id.id == messageId })
            return todoResult
        }

        override suspend fun appendChecklistItems(
            chatId: PeerId,
            messageId: Int,
            firstId: Int,
            titles: List<String>,
        ): Outcome<Unit> {
            todoCalls++
            lastTodoAppend = Triple(messageId, firstId, titles)
            todoGate?.await()
            if (todoResult is Outcome.Ok) {
                history =
                    history.map { message ->
                        if (message.id.id != messageId) {
                            message
                        } else {
                            message.copy(
                                checklist =
                                    message.checklist?.let { list ->
                                        list.copy(
                                            items =
                                                list.items +
                                                    titles.mapIndexed { index, title ->
                                                        org.monogram.core.models.ChecklistItem(
                                                            firstId + index,
                                                            title,
                                                        )
                                                    },
                                        )
                                    },
                            )
                        }
                    }
            }
            pollRead = Outcome.Ok(history.firstOrNull { it.id.id == messageId })
            return todoResult
        }

        override suspend fun toggleTodoCompleted(
            chatId: PeerId,
            messageId: Int,
            completed: List<Int>,
            incompleted: List<Int>,
        ): Outcome<Unit> {
            todoCalls++
            lastTodoToggle = Triple(messageId, completed, incompleted)
            todoGate?.await()
            if (todoResult is Outcome.Ok) {
                history =
                    history.map { message ->
                        if (message.id.id != messageId) {
                            message
                        } else {
                            message.copy(
                                checklist =
                                    message.checklist?.let { list ->
                                        list.copy(
                                            items =
                                                list.items.map { item ->
                                                    when (item.id) {
                                                        in completed -> item.copy(done = true)
                                                        in incompleted -> item.copy(done = false)
                                                        else -> item
                                                    }
                                                },
                                        )
                                    },
                            )
                        }
                    }
            }
            pollRead = Outcome.Ok(history.firstOrNull { it.id.id == messageId })
            return todoResult
        }

        override suspend fun sendPhoto(
            chatId: PeerId,
            path: String,
            caption: String,
            replyToMsgId: Int,
            topMsgId: Int,
            entitiesJson: String?,
        ) = unused<Message>()

        var replacementCalls = 0
        var replacementGate: CompletableDeferred<Unit>? = null
        var replacementFailure = false

        override suspend fun replaceUploadedMedia(
            chatId: PeerId,
            messageId: Int,
            expectedKey: String,
            item: org.monogram.core.models.UploadItem,
        ): Outcome<Message> {
            replacementCalls++
            assertEquals("", item.caption)
            assertTrue(item.captionEntities.isEmpty())
            replacementGate?.await()
            if (replacementFailure) return Outcome.Err("RPC 500: INTERNAL")
            val row = history.single { it.id.id == messageId }
            assertEquals(row.mediaCacheKey, expectedKey)
            assertEquals(row.mediaKind, item.kind)
            val edited = row.copy(mediaCacheKey = "new")
            history = listOf(edited)
            return Outcome.Ok(edited)
        }

        override suspend fun editText(
            chatId: PeerId,
            messageId: Int,
            text: String,
            entitiesJson: String?,
        ): Outcome<Message> {
            lastEditText = text
            lastEditEntities = entitiesJson
            return Outcome.Ok(
                Message(
                    MessageId(chatId, messageId),
                    null,
                    text,
                    1L,
                    outgoing = true,
                    entities =
                        org.monogram.core.models.TextEntities
                            .parse(entitiesJson),
                ),
            )
        }

        override suspend fun deleteMessage(
            chatId: PeerId,
            messageId: Int,
            revoke: Boolean,
        ) = Outcome.Ok(Unit)

        override suspend fun forwardMessage(
            fromChatId: PeerId,
            messageId: Int,
            toChatId: PeerId,
        ) = Outcome.Ok(emptyList<Message>())

        override suspend fun getUnreadMentions(
            chatId: PeerId,
            offsetId: Int,
            addOffset: Int,
            limit: Int,
            topMsgId: Int,
        ): Outcome<List<Message>> {
            lastMentionAddOffset = addOffset
            unreadMentionsError?.let { return Outcome.Err(it) }
            return Outcome.Ok(
                unreadMentions
                    .filter {
                        offsetId == 0 || it.id.id < offsetId
                    }.sortedByDescending { it.id.id }
                    .drop(addOffset)
                    .take(limit),
            )
        }

        override suspend fun readMessageContents(
            chatId: PeerId,
            messageIds: List<Int>,
        ): Outcome<Unit> {
            readContentIds += messageIds
            readContentsGate?.await()
            if (failReadContents) return Outcome.Err("offline")
            unreadMentions = unreadMentions.filterNot { it.id.id in messageIds }
            unreadReactions = unreadReactions.filterNot { it.id.id in messageIds }
            return Outcome.Ok(Unit)
        }

        override suspend fun readMentions(
            chatId: PeerId,
            topMsgId: Int,
        ): Outcome<Unit> {
            readMentionsCalls++
            return Outcome.Ok(Unit)
        }

        override suspend fun getUnreadReactions(
            chatId: PeerId,
            offsetId: Int,
            addOffset: Int,
            limit: Int,
            topMsgId: Int,
        ): Outcome<List<Message>> {
            lastReactionAddOffset = addOffset
            unreadReactionsError?.let { return Outcome.Err(it) }
            return Outcome.Ok(
                unreadReactions
                    .filter {
                        offsetId == 0 || it.id.id < offsetId
                    }.sortedByDescending { it.id.id }
                    .drop(addOffset)
                    .take(limit),
            )
        }

        override suspend fun readReactions(
            chatId: PeerId,
            topMsgId: Int,
        ): Outcome<Unit> {
            readReactionsCalls++
            return Outcome.Ok(Unit)
        }

        override suspend fun readHistory(
            chatId: PeerId,
            maxId: Int,
        ): Outcome<Unit> {
            readHistoryCalls++
            readIds += maxId
            readGate?.await()
            if (failRead) return Outcome.Err("offline")
            return Outcome.Ok(Unit)
        }

        override suspend fun readDiscussion(
            chatId: PeerId,
            msgId: Int,
            readMaxId: Int,
        ): Outcome<Unit> {
            lastDiscussionRead = msgId to readMaxId
            return Outcome.Ok(Unit)
        }

        override suspend fun setTyping(
            chatId: PeerId,
            typing: Boolean,
        ): Outcome<Unit> {
            typingSent += typing
            return Outcome.Ok(Unit)
        }

        override suspend fun getSavedGifs(): Outcome<List<org.monogram.core.models.SavedGif>> {
            savedGifCalls++
            return Outcome.Ok(savedGifs)
        }

        override suspend fun getAllStickers(hash: Long): Outcome<StickerCatalog> {
            stickerCatalogCalls++
            lastStickerHash = hash
            return Outcome.Ok(StickerCatalog(hash = 99L, notModified = false, sets = stickerSets))
        }

        override suspend fun getStickerSet(
            setId: Long,
            accessHash: Long,
        ): Outcome<StickerPack> {
            stickerSetCalls++
            stickerSetGate?.await()
            stickerSetError?.let { return Outcome.Err(it) }
            return Outcome.Ok(loadedPack)
        }

        var notifyByKind: Map<String, NotifySettings> = emptyMap()
        var notifyOk = false
        var joinOk = false
        val notedChats = mutableListOf<Chat>()

        override suspend fun noteLocalChat(chat: Chat) {
            notedChats += chat
        }

        override suspend fun joinChat(chatId: PeerId): Outcome<JoinMembership> =
            if (joinOk) {
                Outcome.Ok(
                    JoinMembership(
                        joined = true,
                        canSendPlain = false,
                        canSendPhotos = false,
                    ),
                )
            } else {
                Outcome.Err("unsupported")
            }

        var profileKindOverride: String? = null
        var profileAccess: ChatAccess? =
            ChatAccess(
                left = false,
                canView = true,
                canSendPlain = true,
                canSendPhotos = true,
                canSendPolls = false,
                canForward = true,
                canDeleteOthers = false,
                canManageTopics = false,
            )

        override suspend fun getNotifySettings(
            peerKind: String,
            chatId: PeerId,
        ): Outcome<NotifySettings> {
            val settings = notifyByKind[peerKind] ?: return Outcome.Err("unsupported")
            return Outcome.Ok(settings)
        }

        override suspend fun updateNotifySettings(
            peerKind: String,
            settings: NotifySettings,
            chatId: PeerId,
        ): Outcome<Unit> = if (notifyOk) Outcome.Ok(Unit) else Outcome.Err("unsupported")

        var senderProfileGate: CompletableDeferred<Unit>? = null

        override suspend fun getProfile(peerId: PeerId): Outcome<Profile> {
            if (peerId == PeerId(1)) senderProfileGate?.await()
            return Outcome.Ok(
                Profile(
                    id = peerId,
                    kind = profileKindOverride ?: if (profileUsername == null) "group" else "bot",
                    title = profileUsername ?: "Group Name",
                    username = profileUsername,
                    isBot = profileUsername != null,
                    chatAccess = profileAccess,
                ),
            )
        }

        override suspend fun downloadMessageMedia(
            chatId: PeerId,
            messageId: Int,
            destPath: String,
        ) = unused<String>()

        override suspend fun downloadMessageThumb(
            chatId: PeerId,
            messageId: Int,
            destPath: String,
        ) = unused<String>()

        override suspend fun getReplies(
            chatId: PeerId,
            msgId: Int,
            limit: Int,
            offsetId: Int,
            addOffset: Int,
        ): Outcome<List<Message>> {
            repliesCalls++
            lastRepliesTop = msgId
            return Outcome.Ok(listOf(topicMessage(9).copy(replyToMsgId = 42, replyToTopId = 42)))
        }

        var forumGate: CompletableDeferred<Unit>? = null

        override suspend fun getForumTopics(
            chatId: PeerId,
            offsetDate: Int,
            offsetId: Int,
            offsetTopic: Int,
            limit: Int,
        ): Outcome<ForumTopicsPage> {
            forumCalls++
            forumGate?.await()
            forumError?.let { return Outcome.Err(it) }
            lastForumOffsetTopic = offsetTopic
            val topics =
                if (offsetTopic == 0) {
                    listOf(
                        ForumTopic(
                            id = 1,
                            title = "General",
                            unreadCount = 3,
                            date = 10,
                            topMessageId = 8,
                        ),
                    )
                } else {
                    listOf(ForumTopic(id = 8, title = "Bugs", date = 9, topMessageId = 7))
                }
            return Outcome.Ok(ForumTopicsPage(count = topicCount, topics = topics))
        }

        var hideError: String? = "denied"
        var hideCalls = 0
        var lastHide: Pair<Int, Boolean>? = null

        override suspend fun editForumTopicHidden(
            chatId: PeerId,
            topicId: Int,
            hidden: Boolean,
        ): Outcome<Unit> {
            hideCalls++
            lastHide = topicId to hidden
            hideError?.let { return Outcome.Err(it) }
            return Outcome.Ok(Unit)
        }

        override suspend fun getForumTopicsById(
            chatId: PeerId,
            topicIds: List<Int>,
        ): Outcome<ForumTopicsPage> {
            topicsByIdCalls++
            topicsById = topicIds
            topicsByIdError?.let { return Outcome.Err(it) }
            return Outcome.Ok(
                ForumTopicsPage(
                    count = 1,
                    topics =
                        listOf(
                            ForumTopic(
                                id = 42,
                                title = "Bugs",
                                iconColor = 0x6FB9F0,
                                unreadCount = 2,
                                unreadMentionsCount = topicUnreadMentions,
                                unreadReactionsCount = topicUnreadReactions,
                                readInboxMaxId = 8,
                            ),
                        ),
                ),
            )
        }

        override suspend fun getUpdatesState(): Outcome<UpdatesCursor> = Outcome.Ok(UpdatesCursor(0, 0, 0, 0))

        override fun updates(): Flow<MtprotoUpdate> = events

        override fun sessionLost(): Flow<Unit> = emptyFlow()

        override fun libraryVersion(): String = "test"

        override suspend fun logout(): Outcome<Unit> = Outcome.Ok(Unit)

        override fun close() = Unit

        private fun <T> unused(): Outcome<T> = Outcome.Err("unused")
    }
}
