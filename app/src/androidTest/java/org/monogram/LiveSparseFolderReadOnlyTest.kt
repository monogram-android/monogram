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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.monogram.core.common.Outcome
import org.monogram.core.common.PerfLog
import org.monogram.core.database.MonogramDatabase
import org.monogram.core.database.OfflineWarmup
import org.monogram.core.models.ARCHIVE_FOLDER_ID
import org.monogram.core.models.PeerId
import org.monogram.feature.chats.ChatsComponent
import org.monogram.feature.chats.ChatsStore
import org.monogram.feature.chats.visibleChats
import org.monogram.network.bridge.MtprotoClient
import org.monogram.network.bridge.MtprotoUpdate
import java.util.concurrent.atomic.AtomicInteger

class LiveSparseFolderReadOnlyTest {
    @Test
    fun measureSparseFolderActivation() = runBlocking<Unit> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue("requires an explicit live folder run", arguments.getString("liveSparseFolder") == "true")
        val requestedFolder = arguments.getString("sparseFolderId")?.let { it.toInt() }
        require(requestedFolder == null || requestedFolder > 0 && requestedFolder != ARCHIVE_FOLDER_ID)
        check(PerfLog.isEnabled()) { "Set log.tag.monogram.perf to DEBUG before starting instrumentation" }

        val app = instrumentation.targetContext.applicationContext as MonogramApp
        check(app.awaitPushReadyBlocking()) { "Startup services unavailable" }
        val live = app.client
        val self = withTimeout(30_000) { (live.getProfile(PeerId(0L)) as? Outcome.Ok)?.value }
        check(self != null && self.isSelf && self.id.value == app.accountRegistry.activeUserId) { "No active test session" }
        val folders = withTimeout(30_000) { (live.getFolders() as? Outcome.Ok)?.value }
            ?: error("Reading custom folders failed")
        val candidates = folders.filter { folder ->
            folder.id > 0 && folder.id != ARCHIVE_FOLDER_ID && (requestedFolder == null || folder.id == requestedFolder) &&
                (folder.includeContacts || folder.includeNonContacts || folder.includeGroups || folder.includeChannels || folder.includeBots)
        }.associateWith { folder -> (folder.chatIds + folder.pinnedChatIds).toSet() - folder.excludeChatIds.toSet() }
        assumeTrue("the test account needs a custom folder with explicit members and membership rules", candidates.values.any { it.isNotEmpty() })

        val client = FolderReads(live)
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
                    val initial = withTimeout(60_000) { component.state.first { !it.loading && !it.syncing && it.chats.isNotEmpty() } }
                    val initialPeers = initial.chats.mapTo(HashSet()) { it.id }
                    val selection = candidates.entries.firstOrNull { (folder, explicit) ->
                        explicit.any { it !in initialPeers } && visibleChats(initial.chats, listOf(folder), folder.id).size < 12
                    }
                    assumeTrue("the test account needs a sparse folder with an explicit member outside the initial list", selection != null)
                    val (folder, explicit) = checkNotNull(selection)
                    val folderId = folder.id
                    fun visible(state: ChatsStore.State) = visibleChats(
                        (state.chats + state.folderActivation?.cachedMembers.orEmpty()).distinctBy { it.id },
                        listOf(folder), folderId,
                    )
                    suspend fun open(arm: String): ChatsStore.State {
                        val before = client.explicitReads.get()
                        val beforePages = client.pageReads.get()
                        val start = SystemClock.elapsedRealtimeNanos()
                        component.onFolderSelected(folderId, folder)
                        val ready = withTimeout(60_000) {
                            component.state.first { state ->
                                val activation = state.folderActivation
                                activation?.folderId == folderId && activation.remainingPages > 0 && !state.loadingMore
                            }
                        }
                        val rows = visible(ready)
                        val resolved = checkNotNull(ready.folderActivation).cachedMembers.count { it.id in explicit }
                        val calls = client.explicitReads.get() - before
                        if (arm == "cold") {
                            assumeTrue("catalog populated the designated members before cold activation", calls > 0)
                        } else {
                            check(calls == 0) { "Warm reopen repeated an explicit membership read" }
                        }
                        check(resolved == explicit.size) { "Folder activation left explicit members unresolved" }
                        check(app.client === live && app.accountRegistry.activeUserId == self.id.value) { "Active account changed" }
                        Log.i(PerfLog.TAG, "STEP0_SPARSE_FOLDER_LIVE arm=$arm activation_us=${(SystemClock.elapsedRealtimeNanos() - start) / 1_000} " +
                            "visible_rows=${rows.size} resolved_explicit=$resolved explicit_bridge_calls=$calls " +
                            "window_page_bridge_calls=${client.pageReads.get() - beforePages}")
                        return ready
                    }

                    val cold = open("cold")
                    val beforeDiscovery = client.pageReads.get()
                    val beforeVisible = visible(cold).size
                    val discoverStarted = SystemClock.elapsedRealtimeNanos()
                    val attempts = checkNotNull(cold.folderActivation).remainingPages
                    if (cold.hasMore) {
                        component.onFolderUnderfilled(folderId, attempts)
                        val discovered = withTimeout(60_000) {
                            component.state.first { it.folderActivation?.remainingPages == attempts - 1 && !it.loadingMore }
                        }
                        Log.i(PerfLog.TAG, "STEP0_SPARSE_FOLDER_LIVE arm=discovery elapsed_us=${(SystemClock.elapsedRealtimeNanos() - discoverStarted) / 1_000} " +
                            "visible_before=$beforeVisible visible_after=${visible(discovered).size} window_page_bridge_calls=${client.pageReads.get() - beforeDiscovery}")
                    }
                    component.onFolderSelected(null, null)
                    open("warm")
                } finally {
                    lifecycle.destroy()
                    instanceKeeper.destroy()
                }
            }
        } finally {
            database.close()
        }
    }

    private class FolderReads(private val live: MtprotoClient) : MtprotoClient by live {
        val explicitReads = AtomicInteger()
        val pageReads = AtomicInteger()

        override fun updates() = emptyFlow<MtprotoUpdate>()

        override suspend fun getFolderDialogs(ids: List<PeerId>) = traced("explicit_peers", explicitReads) {
            live.getFolderDialogs(ids)
        }

        override suspend fun loadDialogCatalogPage(folderId: Int, offsetDate: Int, offsetId: Int, offsetPeerId: Long) =
            traced("background_page", pageReads) { live.loadDialogCatalogPage(folderId, offsetDate, offsetId, offsetPeerId) }

        override suspend fun loadMoreFolderChatsPage(folderId: Int, offsetDate: Int, offsetId: Int, offsetPeerId: Long) =
            traced("foreground_page", pageReads) { live.loadMoreFolderChatsPage(folderId, offsetDate, offsetId, offsetPeerId) }

        private suspend fun <T> traced(operation: String, count: AtomicInteger, block: suspend () -> Outcome<T>): Outcome<T> {
            val trace = PerfLog.OpTrace()
            count.incrementAndGet()
            val start = SystemClock.elapsedRealtimeNanos()
            val result = withContext(trace) { block() }
            Log.i(PerfLog.TAG, "STEP0_SPARSE_FOLDER_LIVE request=$operation op_id=${trace.opId} " +
                "elapsed_us=${(SystemClock.elapsedRealtimeNanos() - start) / 1_000} result=${if (result is Outcome.Ok) "ok" else "err"}")
            return result
        }
    }
}
