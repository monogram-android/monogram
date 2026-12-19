package org.monogram.feature.dialog

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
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
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.monogram.core.common.Outcome
import org.monogram.core.database.OfflineWarmup
import org.monogram.core.models.Chat
import org.monogram.core.models.CloudDraft
import org.monogram.core.models.CloudDraftState
import org.monogram.core.models.Message
import org.monogram.core.models.MessageId
import org.monogram.core.models.PeerId
import org.monogram.core.models.TextEntities
import org.monogram.core.models.TextEntity
import org.monogram.core.models.UploadItem
import org.monogram.core.ui.theme.MonogramTheme
import org.monogram.feature.dialog.ui.DialogContent
import org.monogram.network.bridge.MtprotoClient
import org.monogram.network.bridge.MtprotoUpdate
import org.monogram.network.bridge.message.HistoryPage
import java.lang.reflect.Proxy
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resume

class HistoryLoadingDeviceTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()
    private val peer = PeerId(500001)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val events = MutableSharedFlow<MtprotoUpdate>(extraBufferCapacity = 32)
    private var offline = false
    private var historyCalls = 0
    private var historyResponses = 0

    @Volatile
    private var readHistoryCalls = 0
    private var olderCalls = 0
    private var newerCalls = 0
    private var openingAt = 0L

    private fun timing(
        operation: String,
        startedAt: Long,
    ) {
        android.util.Log.i(
            "LoadingUiTiming",
            "operation=$operation ms=${android.os.SystemClock.elapsedRealtime() - startedAt}",
        )
    }

    private fun message(id: Int) =
        Message(
            id = MessageId(peer, id),
            senderId = peer,
            text = "Fixture $id",
            outgoing = false,
            date = 1700000000L + id,
        )

    @Suppress("UNCHECKED_CAST")
    private fun client() =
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

                "toString", "libraryVersion" -> {
                    "SyntheticHistoryClient"
                }

                "updates" -> {
                    events
                }

                "sessionLost" -> {
                    emptyFlow<Unit>()
                }

                "getOlderHistoryPage", "getNewerHistoryPage", "getHistoryPage", "getHistoryPageBackground" -> {
                    val limit = args!![1] as Int
                    check(limit <= 100)
                    val offset = args[2] as Int
                    val olderPage = method.name == "getOlderHistoryPage"
                    val newerPage = method.name == "getNewerHistoryPage"
                    val addOffset = when {
                        olderPage -> 0
                        newerPage -> -limit
                        else -> args[4] as Int
                    }
                    val initial = olderPage && offset == 0
                    if (initial) {
                        historyCalls++
                    } else if (addOffset < 0) {
                        newerCalls++
                    } else {
                        olderCalls++
                    }
                    val rows =
                        if (offset == 0) {
                            (240 downTo 1).take(limit)
                        } else if (addOffset < 0) {
                            ((offset - addOffset - 1).coerceAtMost(240) downTo 1).take(
                                limit,
                            )
                        } else {
                            ((offset - 1) downTo 1).take(limit)
                        }
                    val continuation = args.last() as Continuation<Any?>
                    val failure = offline
                    scope.launch {
                        delay(180)
                        if (initial) historyResponses++
                        continuation.resume(
                            if (failure) {
                                Outcome.Err("RPC timeout")
                            } else {
                                val messages = rows.map(::message)
                                when {
                                    olderPage -> Outcome.Ok(HistoryPage(messages, rows.size, rows.minOrNull()))
                                    newerPage -> Outcome.Ok(HistoryPage(messages, rows.size, rows.maxOrNull()))
                                    else -> Outcome.Ok(messages)
                                }
                            },
                        )
                    }
                    COROUTINE_SUSPENDED
                }

                "readHistory" -> {
                    readHistoryCalls++
                    Outcome.Ok(Unit)
                }

                "getPinnedMessages", "getSavedGifs" -> {
                    Outcome.Ok(emptyList<Message>())
                }

                "getProfile", "getNotifySettings", "getForumTopics", "getForumTopicsById" -> {
                    Outcome.Err(
                        "unsupported fixture metadata",
                    )
                }

                "setDialogForeground", "close", "setForeground" -> {
                    Unit
                }

                else -> {
                    if (method.returnType == Void.TYPE) Unit else Outcome.Err("unsupported fixture method")
                }
            }
        } as MtprotoClient

    @Test
    fun attachmentOnlyComposerOffersSilentSendAndRetainsOutboxStatus() {
        val context =
            androidx.test.platform.app.InstrumentationRegistry
                .getInstrumentation()
                .targetContext
        val directory =
            java.io
                .File(
                    context.noBackupFilesDir,
                    "media-composer-fixture-${java.util.UUID.randomUUID()}",
                ).apply { mkdirs() }
        val photo = java.io.File(directory, "fixture-photo.png")
        android.graphics.Bitmap
            .createBitmap(2, 2, android.graphics.Bitmap.Config.ARGB_8888)
            .let { bitmap ->
                photo
                    .outputStream()
                    .use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
                bitmap.recycle()
            }
        val cache =
            OfflineWarmup(
                org.monogram.core.database.DatabaseProvider
                    .get(context),
                outgoingMediaFiles =
                    org.monogram.core.database.OutgoingMediaFiles(
                        java.io.File(
                            directory,
                            "owned",
                        ),
                    ),
            )
        try {
            scenario(cached = false, unread = false, draftCache = cache) { component ->
                compose.runOnUiThread {
                    component.onAttachMedia(
                        listOf(
                            UploadItem(
                                photo.absolutePath,
                                "photo",
                                fileName = photo.name,
                            ),
                        ),
                    )
                }
                compose.waitUntil(5_000) { component.state.value.pendingAttach.size == 1 }
                compose
                    .onNodeWithContentDescription(context.getString(R.string.dialog_send))
                    .performSemanticsAction(
                        androidx.compose.ui.semantics.SemanticsActions.OnLongClick,
                    ) { it() }
                compose
                    .onNodeWithText(context.getString(R.string.dialog_send_silent))
                    .assertIsDisplayed()
                    .performClick()
                compose.waitUntil(5_000) {
                    component.state.value.outgoingMediaSends.size == 1 &&
                            component.state.value.pendingAttach
                                .isEmpty()
                }
                compose.runOnIdle {
                    assertTrue(
                        component.state.value.outgoingMediaSends
                            .single()
                            .batch.silent,
                    )
                    assertFalse(
                        component.state.value.outgoingMediaSends
                            .single()
                            .batch.album,
                    )
                    assertTrue(
                        component.state.value.messages
                            .none { it.pending },
                    )
                }
                compose
                    .onNodeWithText(
                        context.getString(R.string.dialog_outbox_ready),
                        substring = true,
                    ).assertIsDisplayed()
                val proof =
                    java.io.File(
                        context.getExternalFilesDir(null),
                        "media-composer-silent-proof.png",
                    )
                proof.outputStream().use {
                    compose
                        .onRoot()
                        .captureToImage()
                        .asAndroidBitmap()
                        .compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
                }
                val output =
                    androidx.test.platform.app.InstrumentationRegistry
                        .getArguments()
                        .getString("additionalTestOutputDir")
                if (output != null) {
                    java.io.File(output).mkdirs()
                    proof.copyTo(java.io.File(output, proof.name), overwrite = true)
                }
            }
        } finally {
            runBlocking { cache.clearAccountCache() }
            directory.deleteRecursively()
        }
    }

    private fun scenario(
        cached: Boolean,
        unread: Boolean,
        draftCache: OfflineWarmup? = null,
        body: (DialogComponent) -> Unit,
    ) {
        val lifecycle = LifecycleRegistry()
        val frames = mutableListOf<Long>()
        val frameListener =
            android.view.Window.OnFrameMetricsAvailableListener { _, metrics, _ ->
                frames += metrics.getMetric(android.view.FrameMetrics.TOTAL_DURATION)
            }
        lateinit var component: DialogComponent
        val cache =
            draftCache ?: object : OfflineWarmup() {
                override suspend fun chat(chatId: PeerId) =
                    Chat(
                        peer,
                        "Synthetic conversation",
                        lastMessageId = 240,
                        unreadCount = if (unread) 20 else 0,
                        readInboxMaxId = if (unread) 220 else 240,
                    )

                override suspend fun messages(
                    chatId: PeerId,
                    limit: Int,
                ) = if (cached) (240 downTo 201).map(::message) else emptyList()
            }
        openingAt = android.os.SystemClock.elapsedRealtime()
        compose.runOnUiThread {
            compose.activity.window.addOnFrameMetricsAvailableListener(
                frameListener,
                android.os.Handler(android.os.Looper.getMainLooper()),
            )
            lifecycle.resume()
            component =
                DialogComponent(
                    DefaultComponentContext(lifecycle),
                    DefaultStoreFactory(),
                    client(),
                    cache,
                    sessionStore = null,
                    mediaRepository = null,
                    chatId = peer,
                    isForum = false,
                    onBack = {},
                )
        }
        compose.setContent {
            MonogramTheme(dynamicColor = false) {
                DialogContent(
                    component,
                    Modifier.fillMaxSize(),
                )
            }
        }
        try {
            body(component)
        } finally {
            compose.runOnUiThread {
                compose.activity.window.removeOnFrameMetricsAvailableListener(frameListener)
                val sorted = frames.sorted()
                val p95 = sorted.getOrNull(((sorted.size - 1) * 0.95).toInt()) ?: 0L
                android.util.Log.i(
                    "SyntheticHistoryFrames",
                    "cached=$cached unread=$unread frames=${sorted.size} p95Ms=${p95 / 1000000.0}",
                )
                android.util.Log.i(
                    "SyntheticHistoryTrace",
                    "cached=$cached unread=$unread history=$historyCalls older=$olderCalls newer=$newerCalls rows=${component.state.value.messages.size} loading=${component.state.value.loading} anchor=${component.state.value.anchorMessageId}",
                )
                lifecycle.destroy()
                scope.cancel()
            }
        }
    }

    @Test
    fun restoredDraftTypingReplyAndSilentSyncRecoveryRemainConsistent() {
        val drafts =
            MutableStateFlow(
                CloudDraftState(
                    CloudDraft(
                        peer,
                        text = "Draft fixture",
                        entitiesJson = TextEntities.serialize(listOf(TextEntity("bold", 0, 5))),
                        replyToMessageId = 17,
                        date = 100,
                        noWebpage = true,
                    ),
                ),
            )
        var writeGate: CompletableDeferred<Unit>? = null
        val recovered = CompletableDeferred<Unit>()
        val retried =
            java.util.concurrent.atomic
                .AtomicInteger()
        val cache =
            object : OfflineWarmup() {
                override suspend fun chat(chatId: PeerId) =
                    Chat(peer, "Synthetic draft", lastMessageId = 240, readInboxMaxId = 240)

                override fun observeCloudDraft(
                    chatId: PeerId,
                    threadId: Int,
                ) = drafts

                override suspend fun cloudDraftState(
                    chatId: PeerId,
                    threadId: Int,
                ) = drafts.value

                override suspend fun saveLocalCloudDraft(
                    draft: CloudDraft,
                    markdown: Boolean?,
                ): CloudDraftState {
                    writeGate?.await()
                    return drafts.value.localEdit(draft, markdown = markdown)
                        .also { drafts.value = it }
                }
            }
        try {
            scenario(false, false, cache) { component ->
                compose.waitUntil(15_000) { component.state.value.draft == "Draft fixture" && !component.state.value.loading }
                compose.onNode(hasSetTextAction() and hasText("Draft fixture")).assertIsDisplayed()
                assertEquals(listOf(TextEntity("bold", 0, 5)), component.state.value.draftEntities)
                assertEquals(17, component.state.value.draftReplyId)
                val pending = CompletableDeferred<Unit>()
                compose.runOnUiThread { writeGate = pending }
                compose.onNode(hasSetTextAction()).performTextReplacement("Edited fixture")
                compose.waitUntil { component.state.value.draft == "Edited fixture" }
                compose.runOnUiThread {
                    drafts.value =
                        drafts.value.mergeRemote(
                            CloudDraft(
                                peer,
                                text = "Concurrent remote",
                                date = 200,
                            ),
                        )
                }
                compose.onNode(hasSetTextAction() and hasText("Edited fixture")).assertIsDisplayed()
                pending.complete(Unit)
                compose.waitUntil { drafts.value.draft.text == "Edited fixture" }
                assertEquals(17, drafts.value.draft.replyToMessageId)
                assertTrue(drafts.value.draft.noWebpage)
                val cancel = compose.activity.getString(R.string.dialog_cancel)
                compose.onNodeWithContentDescription(cancel).performClick()
                compose.waitUntil { drafts.value.draft.replyToMessageId == 0 }
                compose.runOnUiThread {
                    scope.launch {
                        cache.draftSync.retries.collect {
                            retried.incrementAndGet()
                            val token = cache.draftSync.begin(peer to 0)
                            recovered.await()
                            drafts.value = drafts.value.acknowledge(drafts.value.revision)
                            cache.draftSync.finish(peer to 0, token)
                        }
                    }
                    val token = cache.draftSync.begin(peer to 0)
                    cache.draftSync.finish(
                        peer to 0,
                        token,
                        org.monogram.core.common.telegram.TelegramError
                            .parse("NETWORK_ERROR"),
                    )
                }
                val retry = compose.activity.getString(org.monogram.core.ui.R.string.status_retry)
                compose.waitUntil { component.state.value.draftSync.error != null }
                compose.onNodeWithTag("draft-sync").assertDoesNotExist()
                compose.onNodeWithText(retry).assertDoesNotExist()
                compose
                    .onNodeWithText(compose.activity.getString(org.monogram.core.ui.R.string.status_network))
                    .assertDoesNotExist()
                compose.runOnUiThread { cache.draftSync.requestRetry() }
                compose.waitUntil { retried.get() == 1 && component.state.value.draftSync.syncing }
                compose.onNodeWithTag("draft-sync").assertDoesNotExist()
                compose
                    .onNodeWithText(compose.activity.getString(org.monogram.core.ui.R.string.status_syncing))
                    .assertDoesNotExist()
                compose.onNodeWithText(retry).assertDoesNotExist()
                assertEquals("Edited fixture", component.state.value.draft)
                recovered.complete(Unit)
                compose.waitUntil { !component.state.value.draftSync.syncing && component.state.value.draftSync.error == null }
                compose.runOnUiThread {
                    drafts.value =
                        drafts.value.mergeRemote(
                            CloudDraft(
                                peer,
                                text = "Remote after retry",
                                date = 300,
                            ),
                        )
                }
                compose.waitUntil { component.state.value.draft == "Remote after retry" }
                compose
                    .onNode(hasSetTextAction() and hasText("Remote after retry"))
                    .assertIsDisplayed()
            }
        } finally {
            writeGate?.complete(Unit)
            recovered.complete(Unit)
        }
    }

    @Test
    fun uncachedOpeningPagingAndIncomingMessagesRender() =
        scenario(false, false) { component ->
            compose.waitUntil(15000) {
                !component.state.value.loading &&
                        component.state.value.messages
                            .isNotEmpty()
            }
            compose.onNodeWithText("Fixture 240", substring = true).assertIsDisplayed()
            timing("history_initial_render", openingAt)
            val updateAt = android.os.SystemClock.elapsedRealtime()
            compose.runOnUiThread { events.tryEmit(MtprotoUpdate.NewMessage(message(241))) }
            compose.waitUntil(10000) {
                component.state.value.messages
                    .any { it.id.id == 241 }
            }
            compose.onNodeWithText("Fixture 241", substring = true).assertIsDisplayed()
            timing("incoming_fixture_render", updateAt)
            val olderAt = android.os.SystemClock.elapsedRealtime()
            compose.runOnUiThread { component.onLoadOlder() }
            compose.waitUntil(10000) {
                olderCalls > 0 && !component.state.value.loadingOlder &&
                        component.state.value.messages
                            .any { it.id.id == 150 }
            }
            compose.onAllNodes(hasScrollAction()).onFirst().performTouchInput { swipeDown() }
            compose
                .onAllNodes(hasScrollAction())
                .onFirst()
                .performScrollToNode(hasText("Fixture 150", substring = true))
            compose.onNodeWithText("Fixture 150", substring = true).assertIsDisplayed()
            timing("older_fixture_render", olderAt)
            compose.runOnUiThread { events.tryEmit(MtprotoUpdate.NewMessage(message(242))) }
            compose.waitUntil(10000) {
                component.state.value.messages
                    .any { it.id.id == 242 }
            }
            compose.onNodeWithText("Fixture 150", substring = true).assertIsDisplayed()
            val ids =
                component.state.value.messages
                    .map { it.id.id }
                    .sorted()
            assertEquals((ids.first()..242).toList(), ids)
            assertEquals(
                component.state.value.messages.size,
                component.state.value.messages
                    .map { it.id }
                    .distinct()
                    .size,
            )
            compose.runOnUiThread { component.onJumpToMessage(50) }
            compose.waitUntil(10000) { component.state.value.anchorMessageId == 50 }
            compose.runOnUiThread { component.onLoadNewer() }
            compose.waitUntil(10000) { newerCalls >= 2 }
            compose.runOnUiThread { component.onLoadOlder() }
            compose.waitUntil(10000) { olderCalls > 0 }
            assertTrue(historyCalls >= 1)
        }

    @Test
    fun cachedUnreadOpeningSurvivesTimeoutAndRetriesAutomatically() =
        scenario(true, true) { component ->
            compose.waitUntil(15000) {
                component.state.value.messages
                    .isNotEmpty() && !component.state.value.loading
            }
            compose.waitUntil(10000) { component.state.value.anchorMessageId == 221 }
            compose.waitUntil(10000) {
                compose.onNodeWithText("Fixture 221", substring = true).isDisplayed()
            }
            compose.onNodeWithText("Fixture 221", substring = true).assertIsDisplayed()
            timing("history_cached_unread_render", openingAt)
            compose.waitUntil(10000) { readHistoryCalls > 0 }
            compose.waitForIdle()
            assertTrue(component.state.value.historyError == null)
            compose.onNodeWithText("Fixture 221", substring = true).assertIsDisplayed()
            compose.runOnUiThread {
                offline = true
                component.onRefresh()
            }
            compose.waitUntil(10000) {
                historyResponses >= 2 && component.state.value.historyRetrying
            }
            assertTrue(
                component.state.value.messages
                    .isNotEmpty(),
            )
            val refreshAt = android.os.SystemClock.elapsedRealtime()
            compose.runOnUiThread {
                offline = false
            }
            compose.waitUntil(10000) {
                historyResponses >= 3 && !component.state.value.loading &&
                    !component.state.value.historyRetrying && component.state.value.historyError == null
            }
            assertTrue(
                component.state.value.messages
                    .isNotEmpty(),
            )
            compose.onNodeWithText("Fixture 221", substring = true).assertIsDisplayed()
            timing("history_retry_render", refreshAt)
        }
}
