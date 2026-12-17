package org.monogram.root

import android.os.SystemClock
import android.util.Log
import androidx.room.Room
import androidx.room.RoomDatabase.JournalMode
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.monogram.core.common.PerfLog
import org.monogram.core.database.MonogramDatabase
import org.monogram.core.database.OfflineWarmup
import org.monogram.core.models.Chat
import org.monogram.core.models.Message
import org.monogram.core.models.MessageId
import org.monogram.core.models.PeerId
import org.monogram.network.bridge.DurableUpdateBatch
import org.monogram.network.bridge.DurableUpdateCommit
import org.monogram.network.bridge.MtprotoUpdate
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class DurableBatchPerfTest {
    @Test
    fun measureFreshMixedAndReplayedRoomCommits() = runBlocking<Unit> {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(arguments.getString("durableBatchPerf") == "true")
        val onDisk = arguments.getString("durableBatchPerfOnDisk") == "true"
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val scope = if (onDisk) "synthetic_on_disk_room_wal_reopen" else "synthetic_in_memory_room"
        val chat = PeerId(91_001)
        val messageIds = 1..100
        val messages = messageIds.map { id ->
            MtprotoUpdate.NewMessage(Message(MessageId(chat, id), senderId = chat, text = "Fixture", date = id.toLong(), outgoing = false))
        }

        repeat(6) { pair ->
            val warmup = pair == 0
            val order = if (pair % 2 == 0) listOf(false, true) else listOf(true, false)
            for (mixed in order) {
                val name = if (onDisk) "durable-batch-perf-${UUID.randomUUID()}.db" else null
                var openedDatabase: MonogramDatabase? = null
                fun openDatabase(): MonogramDatabase {
                    val builder = if (name == null) {
                        Room.inMemoryDatabaseBuilder(context, MonogramDatabase::class.java)
                    } else {
                        // DatabaseProvider owns account databases and identity backups. Use fixture-only WAL
                        // with Room's default executors and the platform's synchronous setting.
                        Room.databaseBuilder(context, MonogramDatabase::class.java, name)
                            .setJournalMode(JournalMode.WRITE_AHEAD_LOGGING)
                    }
                    return builder.build().also { openedDatabase = it }
                }

                try {
                    var database = openDatabase()
                    var cache = OfflineWarmup(database)
                    cache.upsertChats(listOf(Chat(chat, "Fixture")))
                    if (onDisk) {
                        database.openHelper.writableDatabase.query("PRAGMA journal_mode").use { cursor ->
                            assertTrue(cursor.moveToFirst())
                            assertEquals("wal", cursor.getString(0))
                        }
                    }
                    var sink = AccountDurableUpdateSink(cache)
                    val updates = if (mixed) {
                        messages + MtprotoUpdate.ReadInbox(chat, maxId = messageIds.last, stillUnread = 0)
                    } else {
                        messages
                    }
                    val batch = DurableUpdateBatch(1, 1, updates, cursor = null, channelCursors = emptyMap())
                    suspend fun commit() = if (mixed) DurableUpdateCommit(sink.commit(batch)) else sink.commitWithChatRows(batch)
                    suspend fun assertStoredState() {
                        assertTrue(database.updateCursorDao().isBatchApplied(batch.accountGeneration, batch.batchId))
                        val storedIds = database.messageDao().latestForChat(chat.value, messages.size).map { it.id }
                        assertEquals(messageIds.reversed().toList(), storedIds)
                        val storedChat = cache.chats().single()
                        assertEquals(chat, storedChat.id)
                        assertEquals(messageIds.last, storedChat.lastMessageId)
                        assertEquals(if (mixed) messageIds.last else 0, storedChat.readInboxMaxId)
                        assertEquals(if (mixed) 0 else messages.size, storedChat.unreadCount)
                    }

                    val started = SystemClock.elapsedRealtimeNanos()
                    val fresh = commit()
                    val freshUs = (SystemClock.elapsedRealtimeNanos() - started) / 1_000
                    assertTrue(fresh.committed)
                    assertEquals(if (mixed) 0 else 1, fresh.chatRows.size)

                    if (onDisk) {
                        database.close()
                        openedDatabase = null
                        database = openDatabase()
                        cache = OfflineWarmup(database)
                        sink = AccountDurableUpdateSink(cache)
                        assertStoredState()
                    }

                    val replayStarted = SystemClock.elapsedRealtimeNanos()
                    val replay = commit()
                    val replayUs = (SystemClock.elapsedRealtimeNanos() - replayStarted) / 1_000
                    assertTrue(replay.committed)
                    assertTrue(replay.chatRows.isEmpty())
                    assertStoredState()
                    Log.i(
                        PerfLog.TAG,
                        "HARNESS durable_batch_room scope=$scope pair=$pair warmup=$warmup " +
                            "kind=${if (mixed) "mixed" else "messages"} updates=${updates.size} " +
                            "first_commit_us=$freshUs replay_commit_us=$replayUs projected_rows=${fresh.chatRows.size}",
                    )
                } finally {
                    try {
                        openedDatabase?.close()
                    } finally {
                        if (name != null) context.deleteDatabase(name)
                    }
                }
            }
        }
    }
}
