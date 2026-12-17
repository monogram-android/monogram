package org.monogram

import android.os.SystemClock
import android.util.Log
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.arkivanov.decompose.DefaultComponentContext
import com.arkivanov.essenty.instancekeeper.InstanceKeeperDispatcher
import com.arkivanov.essenty.lifecycle.LifecycleRegistry
import com.arkivanov.essenty.lifecycle.destroy
import com.arkivanov.essenty.lifecycle.resume
import com.arkivanov.mvikotlin.main.store.DefaultStoreFactory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assume.assumeTrue
import org.junit.AssumptionViolatedException
import org.junit.Test
import org.monogram.core.common.Outcome
import org.monogram.core.common.PerfLog
import org.monogram.core.common.getOrNull
import org.monogram.core.database.MonogramDatabase
import org.monogram.core.database.OfflineWarmup
import org.monogram.core.models.ARCHIVE_FOLDER_ID
import org.monogram.core.models.PeerId
import org.monogram.feature.chats.ARCHIVE_FOLDER_WIRE_ID
import org.monogram.feature.chats.ChatsComponent
import org.monogram.feature.chats.ChatsStore
import org.monogram.feature.chats.MAIN_FOLDER_WIRE_ID
import org.monogram.feature.chats.visibleChats
import org.monogram.network.bridge.DialogOffset
import org.monogram.network.bridge.DialogPage
import org.monogram.network.bridge.MtprotoClient
import org.monogram.network.bridge.MtprotoUpdate
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger

class LiveSparseFolderReadOnlyTest {
    @Test
    fun measureSparseFolderActivation() = runBlocking<Unit> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue("requires an explicit live folder run", arguments.getString("liveSparseFolder") == "true")
        val requestedFolder = arguments.getString("sparseFolderId")?.let {
            it.toIntOrNull()?.takeIf { id -> id > 0 && id != ARCHIVE_FOLDER_ID }
                ?: inconclusive("sparseFolderId must identify a custom folder")
        }
        if (!PerfLog.isEnabled()) inconclusive("Set log.tag.monogram.perf to DEBUG before starting instrumentation")

        val app = instrumentation.targetContext.applicationContext as MonogramApp
        if (!app.awaitPushReadyBlocking()) inconclusive("Startup services unavailable")
        val live = app.client
        val client = FolderReads(live)
        val self = withTimeoutOrNull(30_000) { client.getProfile(PeerId(0L)).getOrNull() }
        if (self == null || !self.isSelf || self.id.value != app.accountRegistry.activeUserId) {
            inconclusive("No active test session")
        }
        fun verifyAccount() {
            if (app.client !== live || app.accountRegistry.activeUserId != self.id.value) inconclusive("Active account changed")
        }
        val folders = withTimeoutOrNull(30_000) { client.getFolders().getOrNull() }
            ?: inconclusive("Reading custom folders failed")
        val candidates = folders.filter { folder ->
            folder.id > 0 && folder.id != ARCHIVE_FOLDER_ID && (requestedFolder == null || folder.id == requestedFolder) &&
                (folder.includeContacts || folder.includeNonContacts || folder.includeGroups || folder.includeChannels || folder.includeBots)
        }.associateWith { folder -> (folder.chatIds + folder.pinnedChatIds).toSet() - folder.excludeChatIds.toSet() }
        if (candidates.values.none { it.isNotEmpty() }) {
            inconclusive("The test account needs a custom folder with explicit members and membership rules")
        }

        val database = Room.inMemoryDatabaseBuilder(instrumentation.targetContext, MonogramDatabase::class.java).build()
        try {
            withContext(Dispatchers.Main) {
                val lifecycle = LifecycleRegistry()
                val instanceKeeper = InstanceKeeperDispatcher()
                lifecycle.resume()
                try {
                    val component = ChatsComponent(
                        DefaultComponentContext(lifecycle, instanceKeeper = instanceKeeper), DefaultStoreFactory(), client,
                        OfflineWarmup(database), null, onOpenChat = { _, _, _ -> },
                    )
                    val initial = withTimeoutOrNull(60_000) {
                        component.state.first { !it.loading && !it.syncing && !it.loadingMore && !it.fromCache && it.chats.isNotEmpty() }
                    } ?: inconclusive("The initial main list did not become ready")
                    val initialPeers = initial.chats.mapTo(HashSet()) { it.id }
                    val (folder, explicit) = candidates.entries.firstOrNull { (folder, explicit) ->
                        explicit.any { it !in initialPeers } && visibleChats(initial.chats, listOf(folder), folder.id).size < SPARSE_ROWS
                    } ?: inconclusive("The test account needs a sparse folder with an explicit member outside the initial list")
                    val folderId = folder.id
                    fun visible(state: ChatsStore.State) = visibleChats(
                        (state.chats + state.folderActivation?.cachedMembers.orEmpty()).distinctBy { it.id },
                        listOf(folder), folderId,
                    )
                    suspend fun open(cold: Boolean): ChatsStore.State {
                        val arm = if (cold) "cold" else "warm"
                        val before = client.explicitReads.get()
                        val beforePages = client.pageWindow().started
                        val start = SystemClock.elapsedRealtimeNanos()
                        component.onFolderSelected(folderId, folder)
                        val ready = withTimeoutOrNull(60_000) {
                            component.state.first { state ->
                                val activation = state.folderActivation
                                activation?.folderId == folderId && activation.remainingPages > 0 && !state.loadingMore
                            }
                        } ?: inconclusive("The $arm activation did not become ready")
                        val elapsed = (SystemClock.elapsedRealtimeNanos() - start) / 1_000
                        val rows = visible(ready)
                        val resolved = checkNotNull(ready.folderActivation).cachedMembers.count { it.id in explicit }
                        val calls = client.explicitReads.get() - before
                        verifyAccount()
                        if (cold) {
                            if (calls == 0) inconclusive("The designated members were already cached before cold activation")
                        } else {
                            check(calls == 0) { "Warm reopen repeated an explicit membership read" }
                        }
                        check(resolved == explicit.size) { "Folder activation left explicit members unresolved" }
                        report("arm=$arm activation_us=$elapsed visible_rows=${rows.size} resolved_explicit=$resolved " +
                            "explicit_bridge_calls=$calls window_page_bridge_calls=${client.pageWindow().started - beforePages}")
                        return ready
                    }

                    // Cold requires a point read after startup. Warm reopens the folder with the same component and Room.
                    val cold = open(cold = true)
                    if (!cold.hasMore) inconclusive("The cold activation has no further pages")
                    val sampled = withTimeoutOrNull(60_000) {
                        var current = cold
                        while (current.hasMore && current.error == null) {
                            val remaining = checkNotNull(current.folderActivation).remainingPages
                            val beforeVisible = visible(current).size
                            if (remaining == 0 || beforeVisible >= SPARSE_ROWS) break
                            val before = client.pageWindow()
                            val start = SystemClock.elapsedRealtimeNanos()
                            component.onFolderUnderfilled(folderId, remaining)
                            current = component.state.first { state ->
                                val activation = state.folderActivation
                                activation?.folderId == folderId && activation.remainingPages == remaining - 1 && !state.loadingMore
                            }
                            val elapsed = (SystemClock.elapsedRealtimeNanos() - start) / 1_000
                            val sample = client.isolatedContinuationSince(before) ?: continue
                            verifyAccount()
                            val wire = if (sample.wire == ARCHIVE_FOLDER_WIRE_ID) "archive" else "main"
                            report("arm=discovery op_id=${sample.opId} wire_scope=$wire elapsed_us=$elapsed " +
                                "visible_before=$beforeVisible visible_after=${visible(current).size} window_page_bridge_calls=1")
                            return@withTimeoutOrNull true
                        }
                        false
                    }
                    if (sampled != true) inconclusive("No isolated successful discovery continuation while the folder was underfilled")
                    component.onFolderSelected(null, null)
                    open(cold = false)
                } finally {
                    lifecycle.destroy()
                    instanceKeeper.destroy()
                }
            }
        } finally {
            database.close()
        }
        report("status=success coverage=single_custom_folder")
    }

    @Test
    fun requiresAnIsolatedDiscoveryWithAContinuationFromTheSameWireScope() = runBlocking<Unit> {
        val offset = DialogOffset(100, 200, 300L)
        val seed = Outcome.Ok(DialogPage(emptyList(), offset))
        val terminal = Outcome.Ok(DialogPage(emptyList(), null))
        val releaseBackground = CompletableDeferred<Unit>()
        var failPage = false
        var observedOpId: Long? = null
        val live = object : MtprotoClient by blockedClient() {
            override suspend fun getChatsPage(): Outcome<DialogPage> {
                yield()
                return seed
            }

            override suspend fun loadDialogCatalogPage(folderId: Int, offsetDate: Int, offsetId: Int, offsetPeerId: Long): Outcome<DialogPage> {
                if (offsetDate == 101) releaseBackground.await()
                yield()
                observedOpId = currentCoroutineContext()[PerfLog.OpTrace]?.opId
                return when {
                    failPage -> Outcome.Err("test error")
                    folderId == ARCHIVE_FOLDER_WIRE_ID && offsetDate == 0 -> seed
                    folderId == ARCHIVE_FOLDER_WIRE_ID -> Outcome.Ok(DialogPage(emptyList(), ZERO_OFFSET))
                    else -> terminal
                }
            }
        }
        val client = FolderReads(live, logRequests = false)
        val trace = PerfLog.OpTrace()
        suspend fun discover(wire: Int, cursor: DialogOffset) = withContext(trace) {
            client.loadDialogCatalogPage(wire, cursor.date, cursor.id, cursor.peerId)
        }

        assertEquals(seed, client.getChatsPage())
        val wrongWire = client.pageWindow()
        discover(ARCHIVE_FOLDER_WIRE_ID, offset)
        assertNull(client.isolatedContinuationSince(wrongWire))

        val zero = client.pageWindow()
        discover(ARCHIVE_FOLDER_WIRE_ID, ZERO_OFFSET)
        assertNull(client.isolatedContinuationSince(zero))

        val background = async(start = CoroutineStart.UNDISPATCHED) {
            client.loadDialogCatalogPage(MAIN_FOLDER_WIRE_ID, 101, 0, 0L)
        }
        val overlap = client.pageWindow()
        try {
            discover(MAIN_FOLDER_WIRE_ID, offset)
        } finally {
            releaseBackground.complete(Unit)
            background.await()
        }
        assertNull(client.isolatedContinuationSince(overlap))

        val backgroundOnly = client.pageWindow()
        client.loadDialogCatalogPage(MAIN_FOLDER_WIRE_ID, offset.date, offset.id, offset.peerId)
        assertNull(client.isolatedContinuationSince(backgroundOnly))

        val failed = client.pageWindow()
        failPage = true
        discover(MAIN_FOLDER_WIRE_ID, offset)
        assertNull(client.isolatedContinuationSince(failed))
        failPage = false

        val main = client.pageWindow()
        discover(MAIN_FOLDER_WIRE_ID, offset)
        assertEquals(trace.opId, observedOpId)
        assertEquals(trace.opId, client.isolatedContinuationSince(main)?.opId)
        assertNull(client.isolatedContinuationSince(client.pageWindow()))

        val archive = client.pageWindow()
        discover(ARCHIVE_FOLDER_WIRE_ID, offset)
        assertEquals(ARCHIVE_FOLDER_WIRE_ID, client.isolatedContinuationSince(archive)?.wire)
    }

    @Test
    fun componentClientBlocksMutations() {
        val live = object : MtprotoClient by blockedClient() {
            override suspend fun readHistory(chatId: PeerId, maxId: Int): Outcome<Unit> = Outcome.Ok(Unit)
            override suspend fun markDialogUnread(chatId: PeerId, unread: Boolean): Outcome<Unit> = Outcome.Ok(Unit)
        }
        val client = FolderReads(live, logRequests = false)
        assertThrows(AssertionError::class.java) { runBlocking { client.readHistory(PeerId(1L), 1) } }
        assertThrows(AssertionError::class.java) { runBlocking { client.markDialogUnread(PeerId(1L), true) } }
    }

    private class FolderReads(private val live: MtprotoClient, private val logRequests: Boolean = true) : MtprotoClient by blockedClient() {
        data class PageWindow(val started: Int, val inFlight: Int)
        data class Continuation(val sequence: Int, val wire: Int, val opId: Long)

        val explicitReads = AtomicInteger()
        private val pageLock = Any()
        private val returnedOffsets = mutableMapOf<Int, MutableSet<DialogOffset>>()
        private var startedPages = 0
        private var inFlightPages = 0
        private var lastContinuation: Continuation? = null

        fun pageWindow(): PageWindow = synchronized(pageLock) { PageWindow(startedPages, inFlightPages) }

        // The catalog path can coalesce with a discovery read at the same cursor.
        fun isolatedContinuationSince(before: PageWindow): Continuation? = synchronized(pageLock) {
            lastContinuation?.takeIf {
                before.inFlight == 0 && inFlightPages == 0 && startedPages == before.started + 1 && it.sequence == startedPages
            }
        }

        override fun updates() = emptyFlow<MtprotoUpdate>()

        override fun sessionLost() = emptyFlow<Unit>()

        override suspend fun getProfile(peerId: PeerId) = live.getProfile(peerId)

        override suspend fun getProfileInBackground(peerId: PeerId) = live.getProfileInBackground(peerId)

        override suspend fun getNotifySettings(peerKind: String, chatId: PeerId) = live.getNotifySettings(peerKind, chatId)

        override suspend fun getFolders() = live.getFolders()

        override suspend fun getFolderDialogs(ids: List<PeerId>) = traced("explicit_peers", PerfLog.OpTrace()) {
            explicitReads.incrementAndGet()
            live.getFolderDialogs(ids)
        }

        override suspend fun getChatsPage() = page("initial_main_page", MAIN_FOLDER_WIRE_ID, null) { live.getChatsPage() }

        override suspend fun loadDialogCatalogPage(folderId: Int, offsetDate: Int, offsetId: Int, offsetPeerId: Long) =
            page("background_page", folderId, DialogOffset(offsetDate, offsetId, offsetPeerId), currentCoroutineContext()[PerfLog.OpTrace]) {
                live.loadDialogCatalogPage(folderId, offsetDate, offsetId, offsetPeerId)
            }

        override suspend fun loadMoreFolderChatsPage(folderId: Int, offsetDate: Int, offsetId: Int, offsetPeerId: Long) =
            page("foreground_page", folderId, DialogOffset(offsetDate, offsetId, offsetPeerId)) {
                live.loadMoreFolderChatsPage(folderId, offsetDate, offsetId, offsetPeerId)
            }

        private suspend fun page(
            operation: String,
            wire: Int,
            requested: DialogOffset?,
            discoveryTrace: PerfLog.OpTrace? = null,
            read: suspend () -> Outcome<DialogPage>,
        ): Outcome<DialogPage> {
            val candidate = synchronized(pageLock) {
                val sequence = ++startedPages
                inFlightPages++
                discoveryTrace?.takeIf {
                    requested != null && requested != ZERO_OFFSET && returnedOffsets[wire]?.contains(requested) == true
                }?.let { Continuation(sequence, wire, it.opId) }
            }
            try {
                val request = if (discoveryTrace == null) operation else "discovery_page"
                val result = traced(request, discoveryTrace ?: PerfLog.OpTrace(), read)
                if (result is Outcome.Ok) {
                    synchronized(pageLock) {
                        result.value.nextOffset?.let { returnedOffsets.getOrPut(wire) { mutableSetOf() }.add(it) }
                        if (candidate != null) lastContinuation = candidate
                    }
                }
                return result
            } finally {
                synchronized(pageLock) { inFlightPages-- }
            }
        }

        private suspend fun <T> traced(operation: String, trace: PerfLog.OpTrace, block: suspend () -> Outcome<T>): Outcome<T> {
            val start = SystemClock.elapsedRealtimeNanos()
            val result = withContext(trace) { block() }
            if (logRequests) {
                report("request=$operation op_id=${trace.opId} " +
                    "elapsed_us=${(SystemClock.elapsedRealtimeNanos() - start) / 1_000} result=${if (result is Outcome.Ok) "ok" else "err"}")
            }
            return result
        }
    }

    private companion object {
        const val SPARSE_ROWS = 12
        val ZERO_OFFSET = DialogOffset(0, 0, 0L)

        fun blockedClient(): MtprotoClient = Proxy.newProxyInstance(
            MtprotoClient::class.java.classLoader,
            arrayOf(MtprotoClient::class.java),
        ) { _, method, _ -> throw AssertionError("Unsupported component client call: ${method.name}") } as MtprotoClient

        fun report(detail: String) = Log.i(PerfLog.TAG, "STEP0_SPARSE_FOLDER_LIVE $detail")

        fun inconclusive(reason: String): Nothing {
            report("status=inconclusive reason=$reason")
            throw AssumptionViolatedException(reason)
        }
    }
}
