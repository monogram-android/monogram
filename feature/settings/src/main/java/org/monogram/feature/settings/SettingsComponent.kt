package org.monogram.feature.settings

import com.arkivanov.decompose.ComponentContext
import com.arkivanov.decompose.router.stack.ChildStack
import com.arkivanov.decompose.router.stack.StackNavigation
import com.arkivanov.decompose.router.stack.childStack
import com.arkivanov.decompose.router.stack.pop
import com.arkivanov.decompose.router.stack.pushNew
import com.arkivanov.decompose.value.Value
import com.arkivanov.essenty.lifecycle.doOnDestroy
import com.arkivanov.mvikotlin.core.instancekeeper.getStore
import com.arkivanov.mvikotlin.core.store.StoreFactory
import com.arkivanov.mvikotlin.extensions.coroutines.labels
import com.arkivanov.mvikotlin.extensions.coroutines.stateFlow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.monogram.core.common.MediaCacheLimit
import org.monogram.core.common.MediaCacheLimitStore
import org.monogram.core.common.Outcome
import org.monogram.core.common.push.NotificationLocalStore
import org.monogram.core.common.push.PushRegistration
import org.monogram.core.database.OfflineWarmup
import org.monogram.core.database.SessionMetadataStore
import org.monogram.core.models.AppUpdateState
import org.monogram.core.models.PeerId
import org.monogram.feature.settings.ui.ProxySession
import org.monogram.network.bridge.MtprotoClient
import org.monogram.network.bridge.MtprotoTransportMode
import org.monogram.network.bridge.ProxyConfig
import org.monogram.network.http.MediaRepository

data class SettingsAccountDetails(
    val title: String?,
    val avatarCacheKey: String?,
    val mediaRepository: MediaRepository?,
    val username: String? = null,
    val phone: String? = null,
)

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsComponent(
    componentContext: ComponentContext,
    private val storeFactory: StoreFactory,
    private val client: MtprotoClient,
    sessionStore: SessionMetadataStore?,
    warmup: OfflineWarmup?,
    val mediaRepository: MediaRepository?,
    appVersion: String,
    buildStamp: String,
    private val onBack: () -> Unit,
    private val onOpenProfile: (PeerId) -> Unit,
    private val onLoggedOut: () -> Unit,
    val pushRegistration: PushRegistration? = null,
    val debugNotifications: Boolean = false,
    notificationLocal: NotificationLocalStore? = null,
    openFolders: Boolean = false,
    openProxy: Boolean = false,
    openNotifications: Boolean = false,
    val appUpdate: AppUpdateController? = null,
    val updatesEnabled: Boolean = true,
    onBeforeLogout: suspend () -> Unit = {},
    val accountUserIds: List<Long> = emptyList(),
    private val loadAccountDetails: suspend (Long, suspend (SettingsAccountDetails) -> Unit) -> Unit = { _, _ -> },
    val activeAccountUserId: Long? = null,
    val accountNeedsSignInIds: Set<Long> = emptySet(),
    private val onSwitchAccount: suspend (Long) -> Unit = {},
    private val onRemoveAccount: suspend (Long) -> Unit = {},
    private val onAddAccount: () -> Unit = {},
) : ComponentContext by componentContext, ProxySession {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val store = instanceKeeper.getStore {
        SettingsStoreFactory(
            storeFactory = storeFactory,
            client = client,
            sessionStore = sessionStore,
            warmup = warmup,
            mediaRepository = mediaRepository,
            appVersion = appVersion,
            buildStamp = buildStamp,
            pushRegistration = pushRegistration,
            beforeLogout = onBeforeLogout,
        ).create()
    }

    val state: StateFlow<SettingsStore.State> = store.stateFlow
    private val mutableAccountDetails =
        MutableStateFlow<Map<Long, SettingsAccountDetails>>(emptyMap())
    val accountDetails: StateFlow<Map<Long, SettingsAccountDetails>> =
        mutableAccountDetails.asStateFlow()
    val passkeysEnabled = MutableStateFlow(false)
    fun refreshPasskeysEnabled() {
        scope.launch {
            val result = client.passkeysEnabled()
            passkeysEnabled.value = (result as? Outcome.Ok)?.value == true
        }
    }

    private val passkeysStore by lazy {
        instanceKeeper.getStore("passkeys") { PasskeysStoreFactory(storeFactory, client).create() }
    }
    val passkeys: StateFlow<PasskeysStore.State> by lazy { passkeysStore.stateFlow }
    fun onPasskeys(intent: PasskeysStore.Intent) = passkeysStore.accept(intent)

    private val devicesStore by lazy {
        instanceKeeper.getStore("devices") { DevicesStoreFactory(storeFactory, client).create() }
    }
    val devices: StateFlow<DevicesStore.State> by lazy { devicesStore.stateFlow }
    fun onDevices(intent: DevicesStore.Intent) = devicesStore.accept(intent)
    fun onDeviceScanned(link: String) {
        if (pages.value.active.configuration != SettingsPage.DeviceScanner) return
        pageNavigation.pop()
        onDevices(DevicesStore.Intent.Accept(link))
    }

    val updateState: StateFlow<AppUpdateState> =
        appUpdate?.state ?: MutableStateFlow(AppUpdateState.Idle)
    private val notificationsStore by lazy {
        instanceKeeper.getStore("notifications") {
            NotificationsStoreFactory(
                storeFactory,
                client,
                notificationLocal,
                pushRegistration,
                warmup,
            ).create()
        }
    }
    val notifications: StateFlow<NotificationsStore.State> by lazy { notificationsStore.stateFlow }
    private val wallpaperStore by lazy {
        instanceKeeper.getStore("wallpapers") {
            WallpaperStoreFactory(storeFactory) { WallpaperRepository(it, client) }.create()
        }
    }
    val wallpapers: StateFlow<WallpaperStore.State> by lazy { wallpaperStore.stateFlow }

    private val pageNavigation = StackNavigation<SettingsPage>()

    val pages: Value<ChildStack<SettingsPage, SettingsPage>> = childStack(
        source = pageNavigation,
        serializer = SettingsPage.serializer(),
        initialConfiguration = when {
            openProxy -> SettingsPage.Proxy
            openFolders -> SettingsPage.Folders
            openNotifications -> SettingsPage.Notifications
            else -> SettingsPage.Home
        },
        childFactory = { page, _ -> page },
    )

    /**
     * Back inside the currently visible page. The folders page installs a handler while an
     * editor is open so the first back press closes the editor instead of leaving Settings.
     */
    private var pageBackHandler: (() -> Boolean)? = null

    fun setPageBackHandler(handler: (() -> Boolean)?) {
        pageBackHandler = handler
    }

    init {
        accountUserIds.distinct().filter { it != activeAccountUserId }.forEach { userId ->
            scope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        loadAccountDetails(userId) { details ->
                            mutableAccountDetails.update { it + (userId to details) }
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Keep the cached details if the refresh fails.
                }
            }
        }
        scope.launch {
            store.labels.collect { label ->
                when (label) {
                    SettingsStore.Label.LoggedOut -> onLoggedOut()
                }
            }
        }
        lifecycle.doOnDestroy { scope.cancel() }
    }

    override fun configureProxy(config: ProxyConfig) = client.configureProxy(config)
    override fun clearProxy() = client.clearProxy()
    override fun setTransportMode(mode: MtprotoTransportMode) = client.setTransportMode(mode)
    override suspend fun testProxyConnection() = client.connect()
    override suspend fun pingProxy(config: ProxyConfig) = client.pingProxy(config)

    fun onRefresh() = store.accept(SettingsStore.Intent.Refresh)
    fun onRefreshCache() = store.accept(SettingsStore.Intent.RefreshCache)
    fun onOpenWallpapers(cacheDirectory: java.io.File) = wallpaperStore.accept(
        WallpaperStore.Intent.Open(
            java.io.File(cacheDirectory, "wallpapers/${state.value.profile?.id?.value ?: 0L}"),
        )
    )

    fun onRetryWallpapers() = wallpaperStore.accept(WallpaperStore.Intent.Retry)
    fun onPreviewWallpaper(wallpaper: org.monogram.core.models.Wallpaper) =
        wallpaperStore.accept(WallpaperStore.Intent.Preview(wallpaper))

    fun onCloseWallpapers() = wallpaperStore.accept(WallpaperStore.Intent.Close)
    fun onClearCache() = store.accept(SettingsStore.Intent.ClearCache)
    fun onClearChatCache(chatId: Long) = store.accept(SettingsStore.Intent.ClearChatCache(chatId))
    fun onClearKinds(kinds: Set<String>) = store.accept(SettingsStore.Intent.ClearKinds(kinds))
    fun onCacheLimit(directory: java.io.File, limit: MediaCacheLimit) {
        scope.launch(Dispatchers.IO) { MediaCacheLimitStore.write(directory, limit) }
        mediaRepository?.setCacheLimit(limit.bytes)
    }

    fun onLogout() = store.accept(SettingsStore.Intent.Logout)
    fun onCheckForUpdates() = appUpdate?.checkForUpdates()
    fun onDownloadUpdate() = appUpdate?.downloadUpdate()
    fun onCancelUpdateDownload() = appUpdate?.cancelDownload()
    fun onInstallUpdate() = appUpdate?.installUpdate()
    fun onExportDebugStats() = store.accept(SettingsStore.Intent.ExportDebugStats)
    fun onClearDebugStats() = store.accept(SettingsStore.Intent.ClearDebugStats)
    fun openPage(page: SettingsPage) {
        if (page == SettingsPage.Data) onRefreshCache()
        pageNavigation.pushNew(page)
    }
    fun popPage() {
        if (pageBackHandler?.invoke() == true) return
        if (pages.value.backStack.isEmpty()) onBack() else pageNavigation.pop()
    }

    fun onBack() = onBack.invoke()
    fun onOpenProfile() = onOpenProfile(PeerId(0L))
    fun onNotification(intent: NotificationsStore.Intent) = notificationsStore.accept(intent)
    fun switchAccount(userId: Long) {
        if (userId == activeAccountUserId) return
        scope.launch { onSwitchAccount(userId) }
    }

    fun removeAccount(userId: Long) = scope.launch { onRemoveAccount(userId) }
    fun addAccount() = onAddAccount()
}
