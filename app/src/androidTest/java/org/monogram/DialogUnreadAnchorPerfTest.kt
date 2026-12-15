package org.monogram

import android.os.SystemClock
import android.util.Log
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.arkivanov.decompose.DefaultComponentContext
import com.arkivanov.essenty.lifecycle.LifecycleRegistry
import com.arkivanov.essenty.lifecycle.create
import com.arkivanov.essenty.lifecycle.destroy
import com.arkivanov.mvikotlin.main.store.DefaultStoreFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.monogram.core.common.Outcome
import org.monogram.core.common.PerfLog
import org.monogram.core.database.MonogramDatabase
import org.monogram.core.database.OfflineWarmup
import org.monogram.core.models.Chat
import org.monogram.core.models.Message
import org.monogram.core.models.MessageId
import org.monogram.core.models.NotifySettings
import org.monogram.core.models.PeerId
import org.monogram.core.models.Profile
import org.monogram.feature.dialog.DialogComponent
import org.monogram.feature.dialog.HISTORY_CACHE_LIMIT
import org.monogram.feature.dialog.HISTORY_FIRST_LIMIT
import org.monogram.network.bridge.MtprotoClient
import org.monogram.network.bridge.MtprotoUpdate
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentLinkedQueue

class DialogUnreadAnchorPerfTest {
    private val peer = PeerId(500_002L)
    private val title = "Synthetic unread dialog"
    private val unreadCount = 1_000
    private val readThrough = 100

    @Test
    fun measureCoveredDialogOpenAtLargeUnreadAnchor() = runBlocking<Unit> {
        assumeTrue(
            "requires an explicit unread-anchor measurement",
            InstrumentationRegistry.getArguments().getString("dialogUnreadAnchorPerf") == "true",
        )
        val latestId = readThrough + unreadCount
        val newestDate = System.currentTimeMillis() / 1_000L
        val history = (latestId downTo 1).map { id ->
            Message(
                id = MessageId(peer, id),
                senderId = peer,
                text = "Synthetic text",
                outgoing = false,
                date = newestDate - (latestId - id),
            )
        }
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val requests = ConcurrentLinkedQueue<String>()
        val client = fixtureClient(history, requests)
        val database = Room.inMemoryDatabaseBuilder(context, MonogramDatabase::class.java).build()
        try {
            val warmup = OfflineWarmup(database)
            warmup.upsertChats(
                listOf(
                    Chat(
                        id = peer,
                        title = title,
                        lastMessageId = latestId,
                        lastMessageDate = newestDate,
                        unreadCount = unreadCount,
                        readInboxMaxId = readThrough,
                    ),
                ),
            )
            val latest = history.take(HISTORY_FIRST_LIMIT)
            warmup.cacheHistoryPage(peer, latest, reachesNewest = true)
            val (cached, coverage) = warmup.initialHistory(peer, HISTORY_CACHE_LIMIT, HISTORY_FIRST_LIMIT)
            assertEquals(latest.map { it.id }, cached.map { it.id })
            assertTrue(
                "fixture must cover only the latest window",
                coverage.covered && coverage.confirmedEnd && !coverage.confirmedStart,
            )
            val firstUnread = readThrough + 1
            assertTrue("fixture must leave the unread anchor uncached", cached.all { it.id.id > firstUnread })

            withContext(Dispatchers.Main) {
                val lifecycle = LifecycleRegistry()
                lifecycle.create()
                try {
                    val componentContext = DefaultComponentContext(lifecycle)
                    val storeFactory = DefaultStoreFactory()
                    val started = SystemClock.elapsedRealtimeNanos()
                    val dialog = DialogComponent(
                        componentContext = componentContext,
                        storeFactory = storeFactory,
                        client = client,
                        warmup = warmup,
                        sessionStore = null,
                        mediaRepository = null,
                        chatId = peer,
                        isForum = false,
                        onBack = {},
                    )
                    withTimeout(15_000L) {
                        val anchored = dialog.state.first { it.anchorMessageId != null && !it.loading }
                        val anchorUs = (SystemClock.elapsedRealtimeNanos() - started) / 1_000L
                        assertEquals(firstUnread, anchored.anchorMessageId)
                        assertTrue(anchored.anchorAtTop && anchored.hasNewer)
                        assertTrue(anchored.messages.any { it.id.id == firstUnread })
                        delay(500L)
                        val observed = requests.toList()
                        val historyRequests = observed.filter { it == "getHistoryPage" || it == "getOlderHistoryPage" }
                        assertEquals("opening history requests", listOf("getHistoryPage"), historyRequests)
                        val breakdown = observed.groupingBy { it }.eachCount().toSortedMap()
                        Log.i(
                            PerfLog.TAG,
                            "DIALOG_UNREAD_ANCHOR_PERF unread=$unreadCount anchor_us=$anchorUs " +
                                "rpc_total=${observed.size} rpc_history=${historyRequests.size} $breakdown",
                        )
                    }
                } finally {
                    lifecycle.destroy()
                }
            }
        } finally {
            database.close()
        }
    }

    private fun fixtureClient(history: List<Message>, requests: ConcurrentLinkedQueue<String>): MtprotoClient =
        Proxy.newProxyInstance(MtprotoClient::class.java.classLoader, arrayOf(MtprotoClient::class.java)) { proxy, method, args ->
            when (val operation = method.name) {
                "equals" -> proxy === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "DialogUnreadAnchorPerfClient"
                "updates" -> emptyFlow<MtprotoUpdate>()
                "clearVisibleDialog" -> Unit
                else -> {
                    requests.add(operation)
                    when (operation) {
                        "getHistoryPage" -> {
                            val (requestedPeer, limit, offsetId, offsetDate, addOffset) = requireNotNull(args)
                            assertEquals(peer, requestedPeer)
                            assertEquals("around-history offset", readThrough, offsetId)
                            assertEquals("around-history date offset", 0, offsetDate)
                            assertTrue("around-history limit", (limit as Int) in 1..100)
                            assertTrue("around-history page must span the boundary", (addOffset as Int) in (1 - limit)..-2)
                            val newestInPage = readThrough - 1 - addOffset
                            Outcome.Ok(history.drop(history.first().id.id - newestInPage).take(limit))
                        }

                        "getOlderHistoryPage" -> Outcome.Err("unexpected sequential paging in the unread-anchor fixture")
                        "getScheduledHistory", "getPinnedMessages", "getRecentReactions" -> Outcome.Ok(emptyList<Nothing>())
                        "getProfileInBackground" -> Outcome.Ok(Profile(peer, kind = "user", title = title))
                        "getNotifySettings" -> Outcome.Ok(NotifySettings())
                        else -> throw AssertionError("unexpected operation in the read-only dialog fixture: $operation")
                    }
                }
            }
        } as MtprotoClient
}
