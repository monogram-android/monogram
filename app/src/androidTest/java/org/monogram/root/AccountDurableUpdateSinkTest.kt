package org.monogram.root

import android.content.Context
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.monogram.core.database.MonogramDatabase
import org.monogram.core.database.OfflineWarmup
import org.monogram.core.database.entity.MessageEntity
import org.monogram.core.database.entity.MessageHoleEntity
import org.monogram.core.database.entity.MetaEntity
import org.monogram.core.models.Chat
import org.monogram.core.models.Message
import org.monogram.core.models.MessageId
import org.monogram.core.models.PeerId
import org.monogram.network.bridge.DurableUpdateBatch
import org.monogram.network.bridge.MtprotoUpdate
import org.monogram.network.bridge.UpdatesCursor
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class AccountDurableUpdateSinkTest {
    private lateinit var context: Context
    private lateinit var name: String
    private lateinit var database: MonogramDatabase

    @Before
    fun open() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        name = "account-sink-${UUID.randomUUID()}.db"
        database = Room.databaseBuilder(context, MonogramDatabase::class.java, name).build()
    }

    @After
    fun close() {
        database.close()
        context.deleteDatabase(name)
    }

    @Test
    fun freshMessageBatchReturnsFinalChatRowsAndOlderReceiptReplayReturnsNone() = runBlocking {
        val first = Chat(PeerId(91_001), "First", unreadCount = 2, readInboxMaxId = 10, muted = true)
        val second = Chat(PeerId(91_002), "Second", readInboxMaxId = 20)
        val untouched = Chat(PeerId(91_003), "Untouched")
        val cache = OfflineWarmup(database)
        cache.upsertChats(listOf(first, second, untouched))
        val sink = AccountDurableUpdateSink(cache)
        val batch = DurableUpdateBatch(
            accountGeneration = 4,
            batchId = 12,
            updates = listOf(
                incoming(first.id, 11, "first message"),
                incoming(second.id, 21, "other chat"),
                incoming(first.id, 12, "final message"),
            ),
            cursor = null,
            channelCursors = emptyMap(),
        )

        val fresh = sink.commitWithChatRows(batch)

        assertTrue(fresh.committed)
        assertEquals(listOf(first.id, second.id), fresh.chatRows.map { it.id }.sortedBy { it.value })
        val firstRow = fresh.chatRows.single { it.id == first.id }
        assertEquals(12, firstRow.lastMessageId)
        assertEquals("final message", firstRow.lastMessagePreview)
        assertEquals(4, firstRow.unreadCount)
        val secondRow = fresh.chatRows.single { it.id == second.id }
        assertEquals(21, secondRow.lastMessageId)
        assertEquals("other chat", secondRow.lastMessagePreview)
        assertEquals(1, secondRow.unreadCount)
        val stored = cache.chats().associateBy { it.id }
        assertEquals(stored.getValue(first.id), firstRow)
        assertEquals(stored.getValue(second.id), secondRow)

        val later = batch.copy(batchId = 13, updates = listOf(incoming(first.id, 13, "later message")))
        assertTrue(sink.commit(later))
        val replay = sink.commitWithChatRows(batch)

        assertTrue(replay.committed)
        assertTrue(replay.chatRows.isEmpty())
        val current = cache.chats().single { it.id == first.id }
        assertEquals(13, current.lastMessageId)
        assertEquals("later message", current.lastMessagePreview)
        assertEquals(5, current.unreadCount)
    }

    @Test
    fun mixedMessageAndReadBatchCommitsWithoutReturningChatRows() = runBlocking {
        val chat = Chat(PeerId(91_004), "Mixed", unreadCount = 1, readInboxMaxId = 10)
        val cache = OfflineWarmup(database)
        cache.upsertChats(listOf(chat))
        val batch = DurableUpdateBatch(
            accountGeneration = 4,
            batchId = 14,
            updates = listOf(
                incoming(chat.id, 11, "message before read"),
                MtprotoUpdate.ReadInbox(chat.id, maxId = 11, stillUnread = 0),
            ),
            cursor = null,
            channelCursors = emptyMap(),
        )

        val result = AccountDurableUpdateSink(cache).commitWithChatRows(batch)

        assertTrue(result.committed)
        assertTrue(result.chatRows.isEmpty())
        assertTrue(database.updateCursorDao().isBatchApplied(batch.accountGeneration, batch.batchId))
        assertEquals(listOf(11), database.messageDao().latestForChat(chat.id.value, 10).map { it.id })
        val stored = cache.chats().single()
        assertEquals(11, stored.lastMessageId)
        assertEquals(11, stored.readInboxMaxId)
        assertEquals(0, stored.unreadCount)
    }

    @Test
    fun messageAndMentionDeltaProjectionContainsCommittedAbsoluteCount() = runBlocking {
        val chat = Chat(PeerId(91_005), "Mention", unreadMentionsCount = 2)
        val cache = OfflineWarmup(database)
        cache.upsertChats(listOf(chat))
        val batch = DurableUpdateBatch(4, 15, listOf(incoming(chat.id, 1, "message"), MtprotoUpdate.UnreadMentionsDelta(chat.id, 1)), null, emptyMap())
        val result = AccountDurableUpdateSink(cache).commitWithChatRows(batch)
        assertTrue(result.committed)
        assertEquals(3, result.chatRows.single().unreadMentionsCount)
        assertEquals(3, cache.chats().single().unreadMentionsCount)
        assertTrue(AccountDurableUpdateSink(cache).commitWithChatRows(batch).chatRows.isEmpty())
    }

    @Test
    fun channelTooLongInvalidatesOnlyItsChatAndCommitsChannelCursor() = runBlocking {
        database.messageDao().upsertAll(
            listOf(
                MessageEntity(
                    -10042,
                    41,
                    null,
                    "stale",
                    100,
                    outgoing = false,
                    mediaCacheKey = null,
                    mediaKind = null
                ),
                MessageEntity(
                    -10043,
                    42,
                    null,
                    "fresh",
                    100,
                    outgoing = false,
                    mediaCacheKey = null,
                    mediaKind = null
                ),
            ),
        )
        database.metaDao().upsert(MetaEntity("history_coverage:-10042", "1"))
        database.metaDao().upsert(MetaEntity("history_coverage:-10043", "1"))
        val batch = DurableUpdateBatch(
            accountGeneration = 4,
            batchId = 10,
            updates = listOf(MtprotoUpdate.Ignored("channel_difference_too_long:-10042")),
            cursor = null,
            channelCursors = mapOf(-10042L to 40),
        )

        assertTrue(AccountDurableUpdateSink(OfflineWarmup(database)).commit(batch))

        assertEquals(
            emptyList<Int>(),
            database.messageDao().latestForChat(-10042, 10).map { it.id })
        assertEquals(listOf(42), database.messageDao().latestForChat(-10043, 10).map { it.id })
        assertEquals(null, database.metaDao().get("history_coverage:-10042"))
        assertEquals("1", database.metaDao().get("history_coverage:-10043")?.value)
        assertEquals(40, database.updateCursorDao().get("updates.channel:-10042")?.channelPts)
    }

    @Test
    fun malformedChannelRecoveryMarkerRollsBackBatch() = runBlocking {
        database.messageDao().upsertAll(
            listOf(
                MessageEntity(
                    -10042,
                    41,
                    null,
                    "cached",
                    100,
                    outgoing = false,
                    mediaCacheKey = null,
                    mediaKind = null
                )
            ),
        )
        val batch = DurableUpdateBatch(
            accountGeneration = 4,
            batchId = 11,
            updates = listOf(
                MtprotoUpdate.Ignored("channel_difference_too_long:-10042"),
                MtprotoUpdate.Ignored("channel_difference_too_long:invalid"),
            ),
            cursor = null,
            channelCursors = mapOf(-10042L to 40),
        )

        val failure =
            runCatching { AccountDurableUpdateSink(OfflineWarmup(database)).commit(batch) }.exceptionOrNull()

        assertTrue(failure is IllegalArgumentException)
        assertEquals(listOf(41), database.messageDao().latestForChat(-10042, 10).map { it.id })
        assertEquals(null, database.updateCursorDao().get("updates.channel:-10042"))
        assertTrue(!database.updateCursorDao().isBatchApplied(4, 11))
    }

    @Test
    fun differenceTooLongCommitsCursorAndInvalidatesHistoryIdempotently() = runBlocking {
        database.messageDao().upsertAll(
            listOf(
                MessageEntity(
                    7,
                    41,
                    null,
                    "cached",
                    100,
                    outgoing = false,
                    mediaCacheKey = null,
                    mediaKind = null
                ),
                MessageEntity(
                    7,
                    -9,
                    7,
                    "pending",
                    101,
                    outgoing = true,
                    mediaCacheKey = null,
                    mediaKind = null,
                    pending = true,
                    randomId = 90
                ),
            ),
        )
        database.messageHoleDao().insert(MessageHoleEntity(7, 1, 20))
        database.metaDao().upsert(MetaEntity("history_coverage:7", "1"))
        val batch = DurableUpdateBatch(
            accountGeneration = 4,
            batchId = 9,
            updates = listOf(MtprotoUpdate.Ignored("difference_too_long")),
            cursor = UpdatesCursor(pts = 12, qts = 3, date = 100, seq = 8),
            channelCursors = emptyMap(),
        )

        val sink = AccountDurableUpdateSink(OfflineWarmup(database))
        assertTrue(sink.commit(batch))
        assertTrue(sink.commit(batch))

        assertEquals(listOf(-9), database.messageDao().pendingForChat(7).map { it.id })
        assertEquals(emptyList<Int>(), database.messageDao().latestForChat(7, 10).map { it.id })
        assertEquals(
            emptyList<MessageHoleEntity>(),
            database.messageHoleDao().forChat(7, MessageHoleEntity.SOURCE_HISTORY)
        )
        assertEquals(null, database.metaDao().get("history_coverage:7"))
        val cursor = database.updateCursorDao().get("updates.primary")
        assertEquals(12, cursor?.pts)
        assertEquals(3, cursor?.qts)
        assertEquals(100, cursor?.date)
        assertEquals(8, cursor?.seq)
    }

    private fun incoming(chat: PeerId, id: Int, text: String): MtprotoUpdate.NewMessage =
        MtprotoUpdate.NewMessage(
            Message(MessageId(chat, id), senderId = chat, text = text, date = id.toLong(), outgoing = false),
        )
}
