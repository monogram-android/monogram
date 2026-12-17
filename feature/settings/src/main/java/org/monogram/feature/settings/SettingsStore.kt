package org.monogram.feature.settings

import com.arkivanov.mvikotlin.core.store.Reducer
import com.arkivanov.mvikotlin.core.store.SimpleBootstrapper
import com.arkivanov.mvikotlin.core.store.Store
import com.arkivanov.mvikotlin.core.store.StoreFactory
import com.arkivanov.mvikotlin.extensions.coroutines.CoroutineExecutor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.monogram.core.common.Outcome
import org.monogram.core.common.push.PushRegistration
import org.monogram.core.common.telegram.TelegramError
import org.monogram.core.database.OfflineWarmup
import org.monogram.core.database.SessionMetadataStore
import org.monogram.core.models.Chat
import org.monogram.core.models.PeerId
import org.monogram.core.models.Profile
import org.monogram.core.ui.ImageCache
import org.monogram.network.bridge.MtprotoClient
import org.monogram.network.http.MediaRepository

interface SettingsStore : Store<SettingsStore.Intent, SettingsStore.State, SettingsStore.Label> {
    sealed interface Intent {
        data object Refresh : Intent
        data object RefreshCache : Intent
        data object ClearCache : Intent
        data class ClearChatCache(val chatId: Long) : Intent
        data class ClearKinds(val kinds: Set<String>) : Intent
        data object Logout : Intent
        data object ExportDebugStats : Intent
        data object ClearDebugStats : Intent
    }

    data class CacheChatRow(
        val chatId: Long,
        val title: String,
        val bytes: Long,
        val photoCacheKey: String? = null,
    )

    data class State(
        val profile: Profile? = null,
        val appVersion: String,
        val buildStamp: String,
        val nativeVersion: String,
        val apiLayer: Int = 0,
        val cacheBytes: Long = 0L,
        val cacheByKind: Map<String, Long> = emptyMap(),
        val cacheChats: List<CacheChatRow> = emptyList(),
        val cacheMessage: String? = null,
        val loading: Boolean = false,
        val loggingOut: Boolean = false,
        val error: TelegramError? = null,
        val debugExportMessage: String? = null,
    )

    sealed interface Label {
        data object LoggedOut : Label
    }
}

internal class SettingsStoreFactory(
    private val storeFactory: StoreFactory,
    private val client: MtprotoClient,
    private val sessionStore: SessionMetadataStore?,
    private val warmup: OfflineWarmup?,
    private val mediaRepository: MediaRepository?,
    private val appVersion: String,
    private val buildStamp: String,
    private val pushRegistration: PushRegistration?,
    private val beforeLogout: suspend () -> Unit = {},
    private val clearKindCache: (String) -> Long = { kind ->
        mediaRepository?.clearKindCache(kind) ?: 0L
    },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    fun create(): SettingsStore = object : SettingsStore,
        Store<SettingsStore.Intent, SettingsStore.State, SettingsStore.Label> by storeFactory.create(
            name = "SettingsStore",
            initialState = SettingsStore.State(
                appVersion = appVersion,
                buildStamp = buildStamp,
                nativeVersion = client.libraryVersion(),
                apiLayer = client.apiLayer(),
            ),
            bootstrapper = SimpleBootstrapper(Unit),
            executorFactory = ::ExecutorImpl,
            reducer = ReducerImpl,
        ) {}

    private sealed interface Msg {
        data class Loading(val value: Boolean) : Msg
        data class LoggingOut(val value: Boolean) : Msg
        data class ProfileLoaded(val profile: Profile?) : Msg
        data class CacheBytes(val value: Long) : Msg
        data class CacheByKind(val value: Map<String, Long>) : Msg
        data class CacheChats(val value: List<SettingsStore.CacheChatRow>) : Msg
        data class CacheMessage(val value: String?) : Msg
        data class Error(val value: TelegramError?) : Msg
        data class NativeVersion(val value: String) : Msg
        data class ApiLayer(val value: Int) : Msg
        data class DebugExportMessage(val value: String?) : Msg
    }

    private inner class ExecutorImpl :
        CoroutineExecutor<SettingsStore.Intent, Unit, SettingsStore.State, Msg, SettingsStore.Label>() {
        override fun executeAction(action: Unit) {
            refresh()
        }

        override fun executeIntent(intent: SettingsStore.Intent) {
            when (intent) {
                SettingsStore.Intent.Refresh -> refresh()
                SettingsStore.Intent.RefreshCache -> refreshCache()
                SettingsStore.Intent.ClearCache -> clearCache()
                is SettingsStore.Intent.ClearChatCache -> {
                    scope.launch {
                        withContext(ioDispatcher) { mediaRepository?.clearChatCache(intent.chatId) }
                        refreshCache()
                    }
                }

                is SettingsStore.Intent.ClearKinds -> {
                    scope.launch {
                        withContext(ioDispatcher) {
                            kindsToClear(intent.kinds, confirmed = true).forEach { kind ->
                                clearKindCache(kind)
                            }
                        }
                        refreshCache()
                    }
                }

                SettingsStore.Intent.Logout -> logout()
                SettingsStore.Intent.ExportDebugStats -> exportDebugStats()
                SettingsStore.Intent.ClearDebugStats -> {
                    org.monogram.core.common.DebugStats.clear()
                    dispatch(Msg.DebugExportMessage(null))
                }
            }
        }

        private fun refresh() {
            dispatch(Msg.Error(null))
            dispatch(Msg.NativeVersion(client.libraryVersion()))
            dispatch(Msg.ApiLayer(client.apiLayer()))
            scope.launch {
                val cachedId = sessionStore?.readAuthorizedUserId()?.value
                if (cachedId != null) {
                    sessionStore.readProfile(cachedId)?.let { dispatch(Msg.ProfileLoaded(it)) }
                }
                if (state().profile == null) dispatch(Msg.Loading(true))
                when (val result = client.getProfile(PeerId(0L))) {
                    is Outcome.Ok -> {
                        dispatch(Msg.ProfileLoaded(result.value))
                        withContext(ioDispatcher) { sessionStore?.upsertProfile(result.value) }
                    }

                    is Outcome.Err -> {
                        if (state().profile == null) {
                            dispatch(Msg.Error(result.telegramError))
                        }
                    }
                }
                dispatch(Msg.Loading(false))
            }
        }

        private fun refreshCache() {
            scope.launch {
                val (usage, chats) = withContext(ioDispatcher) {
                    mediaRepository?.cacheUsageSnapshot() to warmup?.chats().orEmpty()
                }
                val bytes = usage?.totalBytes ?: 0L
                val byKind = usage?.byKind.orEmpty()
                val byChat = usage?.byChat.orEmpty()
                dispatch(Msg.CacheBytes(bytes))
                dispatch(Msg.CacheByKind(byKind))
                dispatch(Msg.CacheChats(cacheChatRows(byChat, chats)))
            }
        }

        private fun clearCache() {
            scope.launch {
                val freed = withContext(ioDispatcher) {
                    val bytes = mediaRepository?.clearCache() ?: 0L
                    ImageCache.clear(mediaRepository?.cacheRoot)
                    bytes
                }
                refreshCache()
                dispatch(Msg.CacheMessage("cleared:$freed"))
            }
        }

        private fun logout() {
            if (state().loggingOut) return
            dispatch(Msg.LoggingOut(true))
            dispatch(Msg.Loading(true))
            scope.launch {
                try {
                    beforeLogout()
                    pushRegistration?.unregisterPush()
                    when (val result = client.logout()) {
                        is Outcome.Err -> dispatch(Msg.Error(result.telegramError))
                        is Outcome.Ok -> Unit
                    }
                    pushRegistration?.onLogout()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    dispatch(Msg.Error(TelegramError.parse(e.message ?: "logout failed")))
                    pushRegistration?.onLogout()
                }
                warmup?.clearAccountCache()
                sessionStore?.clearSession()
                withContext(ioDispatcher) {
                    mediaRepository?.clearCache()
                    ImageCache.clear(mediaRepository?.cacheRoot)
                }
                publish(SettingsStore.Label.LoggedOut)
                dispatch(Msg.Loading(false))
                dispatch(Msg.LoggingOut(false))
            }
        }

        private fun exportDebugStats() {
            val self = state().profile?.id ?: return
            scope.launch {
                val file = withContext(ioDispatcher) {
                    val report = org.monogram.core.common.DebugStats.reportText()
                    java.io.File.createTempFile("monogram-stats", ".txt").apply {
                        writeText(report)
                    }
                }
                val item = org.monogram.core.models.UploadItem(
                    path = file.absolutePath,
                    kind = "document",
                    mimeType = "text/plain",
                    fileName = "monogram-debug-stats.txt",
                    caption = "Monogram debug stats",
                )
                val result = try {
                    client.sendUploadedMedia(self, item)
                } finally {
                    withContext(ioDispatcher) { file.delete() }
                }
                dispatch(
                    Msg.DebugExportMessage(
                        when (result) {
                            is Outcome.Ok -> "ok"
                            is Outcome.Err -> "err"
                        },
                    ),
                )
            }
        }
    }

    private object ReducerImpl : Reducer<SettingsStore.State, Msg> {
        override fun SettingsStore.State.reduce(msg: Msg): SettingsStore.State = when (msg) {
            is Msg.Loading -> copy(loading = msg.value)
            is Msg.LoggingOut -> copy(loggingOut = msg.value)
            is Msg.ProfileLoaded -> copy(profile = msg.profile)
            is Msg.CacheBytes -> copy(cacheBytes = msg.value)
            is Msg.CacheByKind -> copy(cacheByKind = msg.value)
            is Msg.CacheChats -> copy(cacheChats = msg.value)
            is Msg.CacheMessage -> copy(cacheMessage = msg.value)
            is Msg.Error -> copy(error = msg.value)
            is Msg.NativeVersion -> copy(nativeVersion = msg.value)
            is Msg.ApiLayer -> copy(apiLayer = msg.value)
            is Msg.DebugExportMessage -> copy(debugExportMessage = msg.value)
        }
    }
}

internal fun cacheChatRows(
    usageByChat: Map<Long, Long>,
    chats: List<Chat>,
): List<SettingsStore.CacheChatRow> {
    val byId = chats.associateBy { it.id.value }
    return usageByChat.mapNotNull { (id, bytes) ->
        val chat = byId[id] ?: return@mapNotNull null
        SettingsStore.CacheChatRow(
            chatId = id,
            title = chat.title,
            bytes = bytes,
            photoCacheKey = chat.photoCacheKey,
        )
    }.sortedByDescending { it.bytes }
}
