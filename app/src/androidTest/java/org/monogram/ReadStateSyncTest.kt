package org.monogram

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.arkivanov.decompose.DefaultComponentContext
import com.arkivanov.essenty.lifecycle.LifecycleRegistry
import com.arkivanov.essenty.lifecycle.destroy
import com.arkivanov.essenty.lifecycle.resume
import com.arkivanov.mvikotlin.main.store.DefaultStoreFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test
import org.monogram.core.common.Outcome
import org.monogram.core.database.MonogramDatabase
import org.monogram.core.database.OfflineWarmup
import org.monogram.core.models.Chat
import org.monogram.core.models.Message
import org.monogram.core.models.MessageId
import org.monogram.core.models.NotifyException
import org.monogram.core.models.NotifySettings
import org.monogram.core.models.PeerId
import org.monogram.core.models.Profile
import org.monogram.feature.chats.ChatsComponent
import org.monogram.network.bridge.DialogPage
import org.monogram.network.bridge.DurableUpdateBatch
import org.monogram.network.bridge.MtprotoClient
import org.monogram.network.bridge.MtprotoUpdate
import org.monogram.root.AccountDurableUpdateSink
import org.monogram.root.RootComponent
import java.lang.reflect.Proxy

class ReadStateSyncTest {
    @Test
    fun remoteReadUpdatesListCacheAndSurvivesReopen() =
        runBlocking {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val name = "read-state-regression.db"
            context.deleteDatabase(name)
            var database = Room.databaseBuilder(context, MonogramDatabase::class.java, name).build()
            var lifecycle = LifecycleRegistry()
            val events = MutableSharedFlow<MtprotoUpdate>(extraBufferCapacity = 8)
            val chat = Chat(PeerId(42), "Test", unreadCount = 5, readInboxMaxId = 10, lastMessageId = 20)
            val client =
                Proxy.newProxyInstance(MtprotoClient::class.java.classLoader, arrayOf(MtprotoClient::class.java)) { _, method, _ ->
                    when (method.name) {
                        "updates" -> events
                        "sessionLost" -> emptyFlow<Unit>()
                        "getChatsPage", "loadDialogCatalogPage", "loadMoreFolderChatsPage" -> Outcome.Ok(DialogPage(emptyList(), null))
                        "getChats", "loadMoreChats", "getFolders" -> Outcome.Ok(emptyList<Chat>())
                        "getNotifySettings" -> Outcome.Ok(NotifySettings())
                        "getNotifyExceptions" -> Outcome.Ok(emptyList<NotifyException>())
                        "getProfile" -> Outcome.Ok(Profile(PeerId(0), "user", "Test"))
                        else -> Outcome.Ok(Unit)
                    }
                } as MtprotoClient

            suspend fun open(warmup: OfflineWarmup): RootComponent =
                withContext(Dispatchers.Main) {
                    lifecycle.resume()
                    RootComponent(
                        DefaultComponentContext(lifecycle),
                        DefaultStoreFactory(),
                        client,
                        warmup,
                        null,
                        null,
                        startOnHome = true,
                    )
                }

            suspend fun chats(root: RootComponent) =
                withContext(Dispatchers.Main) {
                    (root.stack.value.active.instance as RootComponent.Child.Home).component.chats
                }
            try {
                var warmup = OfflineWarmup(database)
                var batchId = 0L

                suspend fun deliver(vararg updates: MtprotoUpdate) {
                    val batch = DurableUpdateBatch(1, ++batchId, updates.toList(), null, emptyMap())
                    check(AccountDurableUpdateSink(warmup).commit(batch))
                    updates.forEach { events.emit(it) }
                }
                warmup.upsertChats(listOf(chat))
                var root = open(warmup)
                var list = chats(root)
                withTimeout(5_000) { list.state.first { it.chats.singleOrNull()?.unreadCount == 5 } }
                withTimeout(5_000) { events.subscriptionCount.first { it >= 2 } }
                deliver(MtprotoUpdate.ReadInbox(chat.id, 18, 2))
                withTimeout(5_000) { list.state.first { it.chats.singleOrNull()?.readInboxMaxId == 18 } }
                withTimeout(5_000) { warmup.observeReadStates().first { it.singleOrNull()?.readInboxMaxId == 18 } }
                assertEquals(2, warmup.chats().single().unreadCount)
                warmup.upsertChats(listOf(chat))
                events.emit(MtprotoUpdate.ChatsChanged(listOf(chat)))
                deliver(MtprotoUpdate.ReadInbox(chat.id, 20, 0))
                withTimeout(5_000) { list.state.first { it.chats.singleOrNull()?.readInboxMaxId == 20 } }
                withTimeout(5_000) { warmup.observeReadStates().first { it.singleOrNull()?.readInboxMaxId == 20 } }
                withContext(Dispatchers.Main) { lifecycle.destroy() }
                database.close()
                database = Room.databaseBuilder(context, MonogramDatabase::class.java, name).build()
                warmup = OfflineWarmup(database)
                lifecycle = LifecycleRegistry()
                root = open(warmup)
                list = chats(root)
                val restored = withTimeout(5_000) { list.state.first { it.chats.isNotEmpty() } }.chats.single()
                assertEquals(20, restored.readInboxMaxId)
                assertEquals(0, restored.unreadCount)
                withTimeout(5_000) { events.subscriptionCount.first { it >= 2 } }
                val message = Message(MessageId(chat.id, 21), senderId = null, text = "original", date = 2, outgoing = true)
                deliver(
                    MtprotoUpdate.NewMessage(message),
                    MtprotoUpdate.MessageEdited(message.copy(text = "edited", editDate = 3)),
                    MtprotoUpdate.MessageReactions(chat.id, 21, "[]"),
                    MtprotoUpdate.ReadOutbox(chat.id, 21),
                    MtprotoUpdate.DiscussionInbox(chat.id, 100, 25),
                )
                events.emit(MtprotoUpdate.FoldersChanged(emptyList()))
                withTimeout(5_000) {
                    while (warmup.discussionReadMax(chat.id, 100) != 25) delay(10)
                }
                assertEquals("edited", warmup.chats().single().lastMessagePreview)
                assertEquals("[]", warmup.messages(chat.id).single().reactionsJson)
                assertEquals(21, warmup.chats().single().readOutboxMaxId)
                deliver(MtprotoUpdate.MessagesDeleted(chat.id, listOf(21), persisted = true))
                withTimeout(5_000) { while (warmup.messages(chat.id).isNotEmpty()) delay(10) }
                assertEquals(null, warmup.chats().single().lastMessagePreview)
            } finally {
                withContext(Dispatchers.Main) { lifecycle.destroy() }
                database.close()
                context.deleteDatabase(name)
            }
        }

    @Test
    fun committedBurstUpdatesPreviewAndKeepsTheNewerRoomRead() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(context, MonogramDatabase::class.java).build()
        val lifecycle = LifecycleRegistry()
        val events = MutableSharedFlow<MtprotoUpdate>(extraBufferCapacity = 128)
        val id = PeerId(92_001)
        val chat = Chat(id, "Burst", lastMessageId = 10, readInboxMaxId = 10)
        val client = Proxy.newProxyInstance(MtprotoClient::class.java.classLoader, arrayOf(MtprotoClient::class.java)) { _, method, _ ->
            when (method.name) {
                "updates" -> events
                "sessionLost" -> emptyFlow<Unit>()
                "getChatsPage", "loadDialogCatalogPage", "loadMoreFolderChatsPage" -> Outcome.Ok(DialogPage(emptyList(), null))
                "getChats", "getFolders", "getNotifyExceptions" -> Outcome.Ok(emptyList<Any>())
                "getNotifySettings" -> Outcome.Ok(NotifySettings())
                "getProfile" -> Outcome.Ok(Profile(PeerId(0), "user", "Test"))
                else -> Outcome.Ok(Unit)
            }
        } as MtprotoClient
        try {
            val cache = OfflineWarmup(database)
            cache.upsertChats(listOf(chat))
            val component = withContext(Dispatchers.Main) {
                lifecycle.resume()
                ChatsComponent(
                    DefaultComponentContext(lifecycle),
                    DefaultStoreFactory(),
                    client,
                    cache,
                    null,
                    onOpenChat = { _, _, _ -> },
                )
            }
            withTimeout(5_000) { component.state.first { state -> state.chats.any { it.id == id } } }
            withTimeout(5_000) { events.subscriptionCount.first { it > 0 } }
            val sink = AccountDurableUpdateSink(cache)
            val generation = 93_001L
            val batches = (11..110).chunked(50).mapIndexed { index, ids ->
                val messages = ids.map { number ->
                    MtprotoUpdate.NewMessage(
                        Message(MessageId(id, number), senderId = null, text = "message $number", date = number.toLong(), outgoing = false),
                    )
                }
                DurableUpdateBatch(generation, index + 1L, messages, null, emptyMap()) to messages
            }
            val committed = batches.map { (batch, messages) ->
                val receipt = sink.commitWithChatRows(batch)
                check(receipt.committed && receipt.chatRows.size == 1)
                MtprotoUpdate.CommittedChatRows(generation, batch.batchId, receipt.chatRows) to messages.map {
                    it.copy(accountGeneration = generation, acceptedOrder = batch.batchId, projectedInChatList = true)
                }
            }
            val read = MtprotoUpdate.ReadInbox(id, maxId = 100, stillUnread = 10)
            check(sink.commit(DurableUpdateBatch(generation, 3, listOf(read), null, emptyMap())))
            withTimeout(5_000) {
                component.state.first { state -> state.chats.any { it.id == id && it.readInboxMaxId == 100 && it.unreadCount == 10 } }
            }
            committed.forEach { (projection, original) ->
                events.emit(projection)
                original.forEach { events.emit(it) }
            }
            events.emit(read)
            val final = withTimeout(5_000) {
                component.state.first { state -> state.chats.any { it.id == id && it.lastMessageId == 110 } }
            }.chats.single { it.id == id }
            assertEquals(100, final.readInboxMaxId)
            assertEquals(10, final.unreadCount)
            assertEquals(100, cache.messages(id, 100).size)
            assertEquals("message 110", final.lastMessagePreview)
        } finally {
            withContext(Dispatchers.Main) { lifecycle.destroy() }
            database.close()
        }
    }

    @Test
    fun partialLocalReadPreservesNewerIncomingAndRejectsStaleSnapshots() =
        runBlocking {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val database = Room.inMemoryDatabaseBuilder(context, MonogramDatabase::class.java).build()
            try {
                val cache = OfflineWarmup(database)
                val id = PeerId(42)
                cache.upsertChats(listOf(Chat(id, "Test", unreadCount = 3, readInboxMaxId = 10, lastMessageId = 13)))
                cache.upsertMessages((11..13).map { Message(MessageId(id, it), senderId = null, text = null, date = 1, outgoing = false) })
                cache.markChatRead(id, 12)
                assertEquals(1, cache.chats().single().unreadCount)
                assertEquals(12, cache.chats().single().readInboxMaxId)
                cache.applyInboxRead(id, 11, 2)
                cache.upsertChats(listOf(Chat(id, "Updated title", unreadCount = 3, readInboxMaxId = 10)))
                assertEquals(1, cache.chats().single().unreadCount)
                assertEquals("Updated title", cache.chats().single().title)
                cache.applyInboxRead(id, 13, 0)
                val next = Message(MessageId(id, 14), senderId = null, text = null, date = 2, outgoing = false)
                cache.applyIncomingMessage(next)
                cache.applyIncomingMessage(next)
                assertEquals(1, cache.chats().single().unreadCount)
                assertEquals(13, cache.chats().single().readInboxMaxId)
                cache.applyInboxRead(PeerId(99), 30, 2)
                cache.upsertChats(listOf(Chat(PeerId(99), "Late row", unreadCount = 5, readInboxMaxId = 25)))
                assertEquals(2, cache.chats().first { it.id.value == 99L }.unreadCount)
            } finally {
                database.close()
            }
        }
}
