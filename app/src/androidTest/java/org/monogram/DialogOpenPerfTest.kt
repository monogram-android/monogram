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
import org.monogram.feature.dialog.HISTORY_PAGE_LIMIT
import org.monogram.network.bridge.MtprotoClient
import org.monogram.network.bridge.MtprotoUpdate
import org.monogram.network.bridge.message.HistoryPage
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap

class DialogOpenPerfTest {
    private val peer = PeerId(500_001L)
    private val title = "Synthetic dialog"
    private val operations = linkedMapOf(
        "getOlderHistoryPage" to "history",
        "getScheduledHistory" to "scheduled",
        "getPinnedMessages" to "pinned",
        "getProfileInBackground" to "profile",
        "getNotifySettings" to "notify",
        "getRecentReactions" to "reactions",
    )

    @Test
    fun measureCoveredAndUncoveredDialogOpen() = runBlocking<Unit> {
        assumeTrue(
            "requires an explicit controlled dialog-open run",
            InstrumentationRegistry.getArguments().getString("dialogOpenPerf") == "true",
        )
        val newestDate = System.currentTimeMillis() / 1000L
        val messages = (24 downTo 1).map { id ->
            Message(
                id = MessageId(peer, id),
                senderId = peer,
                text = "Synthetic text",
                outgoing = false,
                date = newestDate - (24 - id),
            )
        }

        sample(messages, covered = false)
        sample(messages, covered = true)
        for (pair in 1..6) {
            val order = if (pair % 2 == 1) listOf(true, false) else listOf(false, true)
            for (covered in order) {
                val result = sample(messages, covered)
                val arm = if (covered) "covered" else "uncovered"
                Log.i(PerfLog.TAG, "DIALOG_OPEN_PERF pair=$pair arm=$arm $result")
            }
        }
    }

    @Test
    fun measureSyntheticOlderRawServerPagination() = runBlocking<Unit> {
        assumeTrue(
            "requires an explicit synthetic older pagination run",
            InstrumentationRegistry.getArguments().getString("dialogOlderRawPaginationPerf") == "true",
        )
        val newestDate = System.currentTimeMillis() / 1_000L
        fun rows(vararg ids: Int) = ids.map { id ->
            Message(
                id = MessageId(peer, id),
                senderId = peer,
                text = "Synthetic text",
                outgoing = false,
                date = newestDate - (239 - id),
            )
        }

        val initialRows = rows(239, 238)
        val pages = listOf(
            0 to HistoryPage(initialRows, rawCount = HISTORY_FIRST_LIMIT, nextOffsetId = 160),
            160 to HistoryPage(rows(159, 158), rawCount = HISTORY_PAGE_LIMIT, nextOffsetId = 80),
            80 to HistoryPage(rows(79, 79, 78), rawCount = 3, nextOffsetId = 78),
        )
        val expectedOlderWindows = listOf(listOf(239, 238, 159, 158), listOf(239, 238, 159, 158, 79, 78))
        val counts = ConcurrentHashMap<String, Int>()
        val client = olderPaginationClient(pages, counts)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(context, MonogramDatabase::class.java).build()
        try {
            val warmup = OfflineWarmup(database)
            val latest = initialRows.first()
            warmup.upsertChats(
                listOf(
                    Chat(
                        id = peer,
                        title = title,
                        lastMessageId = latest.id.id,
                        lastMessageDate = latest.date,
                        readInboxMaxId = latest.id.id,
                    ),
                ),
            )
            withContext(Dispatchers.Main) {
                val lifecycle = LifecycleRegistry()
                lifecycle.create()
                try {
                    val dialog = DialogComponent(
                        componentContext = DefaultComponentContext(lifecycle),
                        storeFactory = DefaultStoreFactory(),
                        client = client,
                        warmup = warmup,
                        sessionStore = null,
                        mediaRepository = null,
                        chatId = peer,
                        isForum = false,
                        onBack = {},
                    )
                    withTimeout(15_000L) {
                        val opened = dialog.state.first { !it.loading && it.messages.isNotEmpty() }
                        assertTrue(
                            "opening did not settle with a continuation",
                            opened.hasOlder && !opened.loadingOlder && opened.error == null && !opened.fromCache,
                        )
                        assertTrue("opening rows differ", opened.messages.map { it.id } == initialRows.map { it.id })
                        assertEquals("opening history reads", 1, counts["history"] ?: 0)

                        val timings = expectedOlderWindows.mapIndexed { index, ids ->
                            val previous = dialog.state.value.messages
                            val started = SystemClock.elapsedRealtimeNanos()
                            dialog.onLoadOlder()
                            val settled = dialog.state.first { !it.loadingOlder && (it.messages != previous || it.error != null) }
                            val elapsedUs = (SystemClock.elapsedRealtimeNanos() - started) / 1_000L
                            assertTrue("older load failed", settled.error == null)
                            assertTrue(
                                "older rows differ after load ${index + 1}",
                                settled.messages.map { it.id } == ids.map { MessageId(peer, it) },
                            )
                            assertEquals("older continuation availability", index < expectedOlderWindows.lastIndex, settled.hasOlder)
                            assertEquals("history reads after older load ${index + 1}", index + 2, counts["history"] ?: 0)
                            "older_${index + 1}_us=$elapsedUs"
                        }
                        delay(500L)
                        val observed = counts.toMap()
                        val historyReads = observed["history"] ?: 0
                        assertEquals("opening and continuation history reads", pages.size, historyReads)
                        val rpcCounts = operations.values.joinToString(" ") { "rpc_${it}=${observed[it] ?: 0}" }
                        Log.i(
                            PerfLog.TAG,
                            "DIALOG_OLDER_RAW_PAGINATION_PERF synthetic=true ${timings.joinToString(" ")} " +
                                "continuation_reads=${historyReads - 1} rpc_total=${observed.values.sum()} $rpcCounts",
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

    private fun olderPaginationClient(
        pages: List<Pair<Int, HistoryPage>>,
        counts: ConcurrentHashMap<String, Int>,
    ): MtprotoClient =
        Proxy.newProxyInstance(MtprotoClient::class.java.classLoader, arrayOf(MtprotoClient::class.java)) { proxy, method, args ->
            val call = operations[method.name]?.let { counts.merge(it, 1, Int::plus) }
            when (method.name) {
                "equals" -> proxy === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "DialogOlderRawPaginationPerfClient"
                "updates" -> emptyFlow<MtprotoUpdate>()
                "clearVisibleDialog" -> Unit
                "getOlderHistoryPage" -> {
                    val index = requireNotNull(call) - 1
                    val (expectedOffset, page) = pages.getOrNull(index)
                        ?: throw AssertionError("unexpected extra history read")
                    val (requestedPeer, limit, offset) = requireNotNull(args)
                    val expectedLimit = if (index == 0) HISTORY_FIRST_LIMIT else HISTORY_PAGE_LIMIT
                    assertTrue(
                        "history request differs at read ${index + 1}",
                        requestedPeer == peer && limit == expectedLimit && offset == expectedOffset,
                    )
                    Outcome.Ok(page)
                }
                "getScheduledHistory", "getPinnedMessages", "getRecentReactions" -> Outcome.Ok(emptyList<Nothing>())
                "getProfileInBackground" -> Outcome.Ok(Profile(peer, kind = "user", title = title))
                "getNotifySettings" -> Outcome.Ok(NotifySettings())
                else -> throw AssertionError("unexpected operation in the synthetic pagination fixture: ${method.name}")
            }
        } as MtprotoClient

    private suspend fun sample(messages: List<Message>, covered: Boolean): String {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val counts = ConcurrentHashMap<String, Int>()
        val client = fixtureClient(messages, counts)
        val expectedIds = messages.map { it.id }.toSet()
        val database = Room.inMemoryDatabaseBuilder(context, MonogramDatabase::class.java).build()
        return try {
            val warmup = OfflineWarmup(database)
            val latest = messages.first()
            warmup.upsertChats(
                listOf(
                    Chat(
                        id = peer,
                        title = title,
                        lastMessageId = latest.id.id,
                        lastMessageDate = latest.date,
                        readInboxMaxId = latest.id.id,
                    ),
                ),
            )
            if (covered) {
                warmup.cacheHistoryPage(peer, messages, reachesNewest = true, reachesOldest = true)
            } else {
                warmup.upsertMessages(messages)
            }
            val (cached, slice) = warmup.initialHistory(peer, HISTORY_CACHE_LIMIT, HISTORY_FIRST_LIMIT)
            assertTrue("fixture rows differ", cached.size == messages.size && cached.map { it.id }.toSet() == expectedIds)
            assertEquals("fixture history coverage", covered, slice.covered)
            assertEquals("fixture latest edge", covered, slice.confirmedEnd)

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
                        dialog.state.first { it.messages.isNotEmpty() }
                        val firstRowsUs = (SystemClock.elapsedRealtimeNanos() - started) / 1_000L
                        val settled = dialog.state.first { it.messages.isNotEmpty() && !it.loading && !it.hasOlder }
                        val settledUs = (SystemClock.elapsedRealtimeNanos() - started) / 1_000L
                        assertTrue(
                            "dialog rows differ",
                            settled.messages.size == messages.size && settled.messages.map { it.id }.toSet() == expectedIds,
                        )
                        delay(500L)
                        val observed = counts.toMap()
                        assertEquals("initial history requests", if (covered) 0 else 1, observed["history"] ?: 0)
                        val rpcCounts = operations.values.joinToString(" ") { "rpc_${it}=${observed[it] ?: 0}" }
                        "first_rows_us=$firstRowsUs history_settled_us=$settledUs rpc_total=${observed.values.sum()} $rpcCounts"
                    }
                } finally {
                    lifecycle.destroy()
                }
            }
        } finally {
            database.close()
        }
    }

    private fun fixtureClient(messages: List<Message>, counts: ConcurrentHashMap<String, Int>): MtprotoClient =
        Proxy.newProxyInstance(MtprotoClient::class.java.classLoader, arrayOf(MtprotoClient::class.java)) { proxy, method, args ->
            operations[method.name]?.let { counts.merge(it, 1, Int::plus) }
            when (method.name) {
                "equals" -> proxy === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "DialogOpenPerfClient"
                "updates" -> emptyFlow<MtprotoUpdate>()
                "clearVisibleDialog" -> Unit
                "getOlderHistoryPage" -> {
                    val (requestedPeer, limit, offset) = requireNotNull(args)
                    check(requestedPeer == peer && offset == 0 && (limit as Int) in messages.size..100) {
                        "unexpected initial history request"
                    }
                    Outcome.Ok(HistoryPage(messages, rawCount = messages.size, nextOffsetId = null))
                }
                "getScheduledHistory", "getPinnedMessages", "getRecentReactions" -> Outcome.Ok(emptyList<Nothing>())
                "getProfileInBackground" -> Outcome.Ok(Profile(peer, kind = "user", title = title))
                "getNotifySettings" -> Outcome.Ok(NotifySettings())
                else -> error("unexpected operation in the read-only dialog fixture: ${method.name}")
            }
        } as MtprotoClient
}
