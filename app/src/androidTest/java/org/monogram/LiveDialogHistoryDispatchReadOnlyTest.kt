package org.monogram

import android.os.SystemClock
import android.util.Log
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.monogram.core.common.Outcome
import org.monogram.core.common.PerfLog
import org.monogram.core.database.MonogramDatabase
import org.monogram.core.database.OfflineWarmup
import org.monogram.core.models.Chat
import org.monogram.core.models.Message
import org.monogram.core.models.PeerId
import org.monogram.feature.dialog.HISTORY_CACHE_LIMIT
import org.monogram.feature.dialog.HISTORY_FIRST_LIMIT
import org.monogram.network.bridge.BridgedMtprotoClient
import org.monogram.network.bridge.getInitialDialogHistoryPage
import org.monogram.network.bridge.message.HistoryPage
import uniffi.monogram_mtproto.perfSetEnabled

class LiveDialogHistoryDispatchReadOnlyTest {
    @Test
    fun checkNewerHistoryPageAgainstSavedMessages() = runBlocking<Unit> {
        assumeTrue(
            "requires explicit opt-in on a dedicated signed-in test account",
            InstrumentationRegistry.getArguments().getString("liveDialogHistoryDispatchReadOnly") == "true",
        )
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as MonogramApp
        check(app.awaitPushReadyBlocking()) { "Startup services unavailable" }
        val client = app.client
        val userId = app.accountRegistry.activeUserId
        val self = withTimeout(30_000L) { (client.getProfile(PeerId(0L)) as? Outcome.Ok)?.value }
        check(self != null && self.isSelf && self.id.value == userId) { "Active session did not resolve to self" }
        val peer = self.id
        val original = readHistory(client, peer)
        val ids = original.messages.map { it.id.id }.distinct().sortedDescending()
        assumeTrue("Saved Messages needs at least 12 visible rows", ids.size >= 12)
        val limit = 4
        val first = withTimeout(30_000L) {
            (client.getNewerHistoryPage(peer, limit, ids[11]) as? Outcome.Ok)?.value
        } ?: error("First newer history read failed")
        val firstIds = first.messages.map { it.id.id }.sortedDescending()
        val next = checkNotNull(first.nextOffsetId)
        check(first.rawCount == limit && next == firstIds.firstOrNull() && next > ids[11]) { "Invalid raw newer page" }

        val second = withTimeout(30_000L) {
            (client.getNewerHistoryPage(peer, limit, next) as? Outcome.Ok)?.value
        } ?: error("Second newer history read failed")
        val secondIds = second.messages.map { it.id.id }.sortedDescending()
        check(second.rawCount == limit && second.nextOffsetId == secondIds.firstOrNull() && secondIds.first() > next) {
            "Invalid second raw newer page"
        }
        val merged = (secondIds + firstIds).filter { it > ids[11] }.distinct()
        check(merged.isNotEmpty() && merged == ids.filter { it > ids[11] && it <= merged.first() }) {
            "Newer pages did not cover a contiguous slice"
        }
        val terminal = withTimeout(30_000L) {
            (client.getNewerHistoryPage(peer, limit, ids.first()) as? Outcome.Ok)?.value
        } ?: error("Latest-edge newer history read failed")
        val latest = readHistory(client, peer).messages.maxOfOrNull { it.id.id }
        check(latest == ids.first()) { "Saved Messages changed during the fixture" }
        check(terminal.nextOffsetId?.let { it <= latest } != false && terminal.messages.none { it.id.id > latest }) {
            "Latest-edge request made unexpected forward progress"
        }
        check(app.client === client && app.accountRegistry.activeUserId == userId) { "The active test account changed" }
        Log.i(
            PerfLog.TAG,
            "STEP0_NEWER_HISTORY_LIVE pages=2 raw_rows=${first.rawCount + second.rawCount} " +
                "distinct_newer_rows=${merged.size} first_anchor_returned=${ids[11] in firstIds} " +
                "second_anchor_returned=${next in secondIds} latest_edge_raw_rows=${terminal.rawCount}",
        )
    }

    @Test
    fun measureCoveredAndUncoveredSavedMessagesHistory() = runBlocking<Unit> {
        assumeTrue(
            "requires explicit opt-in on a dedicated signed-in test account",
            InstrumentationRegistry.getArguments().getString("liveDialogHistoryDispatchReadOnly") == "true",
        )
        check(PerfLog.isEnabled()) { "Set log.tag.monogram.perf to DEBUG before starting instrumentation" }
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as MonogramApp
        check(app.awaitPushReadyBlocking()) { "Startup services unavailable" }
        val client = app.client
        val activeUserId = app.accountRegistry.activeUserId
        check(activeUserId != null) { "A registered test account must be active" }

        perfSetEnabled(true)
        try {
            val self = withTimeout(30_000L) {
                (client.getProfile(PeerId(0L)) as? Outcome.Ok)?.value
            }
            check(self != null && self.isSelf && self.id.value == activeUserId) { "Active session did not resolve to self" }
            val peer = self.id
            val firstPage = readHistory(client, peer)
            val newestDate = System.currentTimeMillis() / 1_000L
            val messages = sanitizedRows(peer, firstPage, newestDate)
            val reachesOldest = firstPage.rawCount < HISTORY_FIRST_LIMIT
            Log.i(PerfLog.TAG, "$MARKER phase=seed:complete rows=${messages.size} setup_profile_calls=1 setup_history_calls=1")
            val coveredSamples = mutableListOf<Sample>()
            val uncoveredSamples = mutableListOf<Sample>()
            for (pair in 0..6) {
                val order = if (pair % 2 == 1) listOf(true, false) else listOf(false, true)
                for (covered in order) {
                    check(app.client === client && app.accountRegistry.activeUserId == activeUserId) {
                        "The active test account changed"
                    }
                    val result = sample(app, client, peer, messages, reachesOldest, pair, covered)
                    if (pair > 0) {
                        if (covered) coveredSamples += result else uncoveredSamples += result
                    }
                }
            }
            summarize("covered", coveredSamples)
            summarize("uncovered", uncoveredSamples)
        } finally {
            perfSetEnabled(PerfLog.isEnabled())
        }
    }

    private suspend fun sample(
        app: MonogramApp,
        client: BridgedMtprotoClient,
        peer: PeerId,
        messages: List<Message>,
        reachesOldest: Boolean,
        pair: Int,
        covered: Boolean,
    ): Sample {
        val database = Room.inMemoryDatabaseBuilder(app, MonogramDatabase::class.java).build()
        val window = "pair=$pair arm=${if (covered) "covered" else "uncovered"} warmup=${pair == 0}"
        try {
            val warmup = OfflineWarmup(database)
            val newest = messages.first()
            val chat = Chat(
                id = peer,
                title = "Saved Messages",
                lastMessageId = newest.id.id,
                lastMessageDate = newest.date,
                readInboxMaxId = newest.id.id,
            )
            warmup.upsertChats(listOf(chat))
            if (covered) {
                warmup.cacheHistoryPage(peer, messages, reachesNewest = true, reachesOldest = reachesOldest)
            } else {
                warmup.upsertMessages(messages)
            }

            return withContext(Dispatchers.Main) {
                Log.i(PerfLog.TAG, "$MARKER $window phase=sample:begin")
                val result = try {
                    val started = SystemClock.elapsedRealtimeNanos()
                    val cachedChat = warmup.chat(peer)
                    val (cached, slice) = warmup.initialHistory(peer, HISTORY_CACHE_LIMIT, HISTORY_FIRST_LIMIT)
                    val firstRowsUs = elapsedUs(started)
                    check(cached == messages && cachedChat?.lastMessageId == chat.lastMessageId) {
                        "Seeded chat or history rows differ"
                    }
                    check(slice.covered == covered && slice.confirmedEnd == covered) {
                        "Unexpected seeded history coverage"
                    }
                    val skipHistory = slice.covered && slice.confirmedEnd &&
                        slice.rows.firstOrNull()?.id?.id == cachedChat.lastMessageId
                    check(skipHistory == covered) { "Unexpected initial history dispatch decision" }
                    val requestUs = if (skipHistory) null else {
                        val trace = PerfLog.OpTrace()
                        Log.i(PerfLog.TAG, "$MARKER $window phase=request:begin op_id=${trace.opId}")
                        val requestedAt = SystemClock.elapsedRealtimeNanos()
                        val page = withContext(trace) { readHistory(client, peer) }
                        val elapsed = elapsedUs(requestedAt)
                        Log.i(PerfLog.TAG, "$MARKER $window phase=request:complete op_id=${trace.opId} elapsed_us=$elapsed")
                        check(sanitizedRows(peer, page, messages.first().date) == messages) {
                            "Saved Messages changed during the fixture"
                        }
                        elapsed
                    }
                    Sample(firstRowsUs, elapsedUs(started), requestUs)
                } finally {
                    PerfLog.dump("step0:dialog_history_dispatch:tail")
                    Log.i(PerfLog.TAG, "$MARKER $window phase=sample:end")
                }
                Log.i(
                    PerfLog.TAG,
                    "$MARKER $window phase=sample:result first_rows_us=${result.firstRowsUs} " +
                        "history_ready_us=${result.historyReadyUs} bridge_history_calls=${result.historyCalls}",
                )
                result
            }
        } finally {
            database.close()
        }
    }

    private suspend fun readHistory(client: BridgedMtprotoClient, peer: PeerId): HistoryPage = withTimeout(30_000L) {
        (client.getInitialDialogHistoryPage(peer, HISTORY_FIRST_LIMIT) as? Outcome.Ok)?.value
            ?: error("Saved Messages history read failed")
    }

    private fun sanitizedRows(peer: PeerId, page: HistoryPage, newestDate: Long): List<Message> {
        check(page.rawCount in 1..HISTORY_FIRST_LIMIT && page.messages.size == page.rawCount) {
            "Use a test account with a nonempty Saved Messages history page"
        }
        check(page.messages.all { it.id.chatId == peer && it.id.id > 0 } &&
            page.messages.distinctBy { it.id }.size == page.rawCount) {
            "Unexpected Saved Messages row identity"
        }
        return page.messages.sortedByDescending { it.id.id }.mapIndexed { index, message ->
            Message(id = message.id, senderId = peer, text = null, date = newestDate - index, outgoing = true)
        }
    }

    private fun summarize(arm: String, samples: List<Sample>) {
        val firstRows = samples.map { it.firstRowsUs }
        val historyReady = samples.map { it.historyReadyUs }
        val requests = samples.mapNotNull { it.requestUs }
        Log.i(
            PerfLog.TAG,
            "$MARKER arm=$arm phase=summary pairs=${samples.size} bridge_history_calls=${samples.sumOf { it.historyCalls }} " +
                "first_rows_p50_us=${percentile(firstRows, 50)} first_rows_p95_us=${percentile(firstRows, 95)} " +
                "history_ready_p50_us=${percentile(historyReady, 50)} history_ready_p95_us=${percentile(historyReady, 95)} " +
                "bridge_history_p50_us=${percentile(requests, 50)} bridge_history_p95_us=${percentile(requests, 95)}",
        )
    }

    private fun percentile(values: List<Long>, percent: Int): String =
        if (values.isEmpty()) "na" else values.sorted()[(values.size * percent + 99) / 100 - 1].toString()

    private fun elapsedUs(started: Long): Long = (SystemClock.elapsedRealtimeNanos() - started) / 1_000L

    private data class Sample(val firstRowsUs: Long, val historyReadyUs: Long, val requestUs: Long?) {
        val historyCalls: Int get() = if (requestUs == null) 0 else 1
    }

    private companion object {
        const val MARKER = "STEP0_LIVE_DIALOG_HISTORY_DISPATCH"
    }
}
