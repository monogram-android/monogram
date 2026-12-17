package org.monogram.push

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock.elapsedRealtime
import android.provider.Settings
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.RemoteInput
import androidx.core.content.ContextCompat
import com.arkivanov.mvikotlin.core.store.StoreFactory
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import org.monogram.BuildConfig
import org.monogram.core.common.AppLog
import org.monogram.core.common.Outcome
import org.monogram.core.common.push.IncomingPush
import org.monogram.core.common.push.NO_PUSH_STATUS
import org.monogram.core.common.push.NotificationDecision
import org.monogram.core.common.push.NotificationLocalStore
import org.monogram.core.common.push.PUSH_STATUS_CHOOSE_DISTRIBUTOR
import org.monogram.core.common.push.PUSH_STATUS_DISTRIBUTOR_GONE
import org.monogram.core.common.push.PUSH_STATUS_NO_DISTRIBUTOR
import org.monogram.core.common.push.PUSH_STATUS_UP_FAILED
import org.monogram.core.common.push.PushAction
import org.monogram.core.common.push.PushChannelKind
import org.monogram.core.common.push.PushPayload
import org.monogram.core.common.push.PushProviderMode
import org.monogram.core.common.push.PushRegistration
import org.monogram.core.common.push.PushTransport
import org.monogram.core.common.push.PushWakeGate
import org.monogram.core.common.push.acceptsFcmToken
import org.monogram.core.common.push.acceptsUnifiedPushEndpoint
import org.monogram.core.common.push.actionFor
import org.monogram.core.common.push.channelKindFor
import org.monogram.core.common.push.decideNotification
import org.monogram.core.common.push.formatLocKey
import org.monogram.core.common.push.historyReadUpTo
import org.monogram.core.common.push.liveMessagePayload
import org.monogram.core.common.push.normalizeDecrypted
import org.monogram.core.common.push.normalizeIncomingBody
import org.monogram.core.common.push.notificationPeerKind
import org.monogram.core.common.push.parsePushPayload
import org.monogram.core.common.push.planPushProvider
import org.monogram.core.common.push.pushRegistrationChange
import org.monogram.core.common.push.shouldRefreshDialogsOnWake
import org.monogram.core.common.push.shouldSyncOnWake
import org.monogram.core.common.push.simplePushEndpoint
import org.monogram.core.common.push.webPushRegistration
import org.monogram.core.database.OfflineWarmup
import org.monogram.core.database.SessionMetadataStore
import org.monogram.core.models.ARCHIVE_FOLDER_ID
import org.monogram.core.models.Chat
import org.monogram.core.models.Folder
import org.monogram.core.models.Message
import org.monogram.core.models.NotifyDefaults
import org.monogram.core.models.NotifyException
import org.monogram.core.models.NotifySettings
import org.monogram.core.models.PeerId
import org.monogram.core.models.PushDebugState
import org.monogram.core.models.PushTokenType
import org.monogram.core.models.chatListPreviewSource
import org.monogram.core.models.contains
import org.monogram.core.models.peerAvatarCacheKey
import org.monogram.network.bridge.MtprotoClient
import org.monogram.network.bridge.MtprotoUpdate
import org.monogram.network.http.MediaRepository
import org.unifiedpush.android.connector.UnifiedPush
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume

internal const val MAX_KNOWN_CHATS = 512
private const val NOTIFY_SETTINGS_WAIT_MS = 2_500L
private const val FOLDER_DIALOG_LOOKUP_TIMEOUT_MS = 1_000L
private const val ENRICHMENT_COALESCE_MS = 350L

private val VISUAL_MEDIA_KINDS =
    setOf(
        "photo",
        "video",
        "video_note",
        "gif",
        "sticker",
        "sticker_animated",
        "sticker_video",
        "document",
    )

private val nextNotificationTrace = AtomicLong()
private const val ROUTED_FCM_SOURCE = "fcm-routed"

class FcmIngressTiming internal constructor(
    internal val trace: Long,
    internal val receivedAtMs: Long,
) {
    internal fun mark(phase: String, detail: String = "") {
        logNotificationTiming(trace, ROUTED_FCM_SOURCE, receivedAtMs, phase, detail)
    }

    companion object {
        internal fun start(): FcmIngressTiming? {
            if (!BuildConfig.DEBUG) return null
            return FcmIngressTiming(nextNotificationTrace.incrementAndGet(), elapsedRealtime()).also {
                it.mark("received")
            }
        }
    }
}

private class NotificationTiming(
    private val source: String,
    private val ingress: FcmIngressTiming? = null,
) {
    private val started = ingress?.receivedAtMs ?: elapsedRealtime()
    private val trace = ingress?.trace ?: nextNotificationTrace.incrementAndGet()

    init {
        mark(if (ingress == null) "received" else "coordinator_received")
    }

    fun mark(
        phase: String,
        detail: String = "",
    ) {
        logNotificationTiming(trace, source, started, phase, detail)
    }

    fun markNotifyReturn() {
        mark(if (ingress == null) "posted" else "notify_return")
    }
}

private fun logNotificationTiming(trace: Long, source: String, started: Long, phase: String, detail: String) {
    if (!BuildConfig.DEBUG) return
    // Android clock and logging are unavailable in plain JVM routing tests.
    runCatching {
        android.util.Log.i(
            "MonogramNotifyTiming",
            "trace=$trace source=$source phase=$phase elapsedMs=${elapsedRealtime() - started} $detail",
        )
    }
}

class PushCoordinator(
    private val context: Context,
    private val client: MtprotoClient,
    private val store: NotificationLocalStore,
    private val mediaRepository: MediaRepository,
    @Suppress("unused") private val storeFactory: StoreFactory,
    private val sessionStore: SessionMetadataStore,
    private val otherAccountUserIds: () -> List<Long> = { emptyList() },
    private val sharedPushSecret: () -> ByteArray = store::secret,
    private val notificationCache: OfflineWarmup? = null,
) : PushRegistration,
    AccountPushHandler {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile
    var openChatId: Long? = null

    @Volatile
    private var openTopicId: Int? = null

    private val knownChats = KnownChatCache()
    private val trackedNotificationChats: MutableSet<Long> = ConcurrentHashMap.newKeySet()
    private val trackedChatsInitialized = AtomicBoolean(false)
    private val avatarLookups: MutableSet<Long> = Collections.synchronizedSet(HashSet())
    private val enrichedVisuals = ConcurrentHashMap<Long, Pair<Int, Pair<String?, String?>>>()

    @Volatile
    private var lastPayload: PushPayload? = null
    private val notifySettingsMutex = Mutex()

    @Volatile
    var appForeground: Boolean = false

    @Volatile
    var folders: List<Folder> = emptyList()

    @Volatile
    var exceptions: List<NotifyException> = emptyList()

    @Volatile
    var users: NotifySettings = NotifySettings()

    @Volatile
    var chats: NotifySettings = NotifySettings()

    @Volatile
    var broadcasts: NotifySettings = NotifySettings()

    @Volatile
    var chatPhotos: Map<Long, String> = emptyMap()
    private val restrictedMedia: MutableSet<Pair<Long, Int>> =
        Collections.synchronizedSet(HashSet())
    private val mediaLookups: MutableSet<Pair<Long, Int>> = Collections.synchronizedSet(HashSet())
    private val wakeGate = PushWakeGate()
    private val registrationMutex = Mutex()
    private val registrationConfirmation = PushRegistrationConfirmation(client::setUpdatesPushRegistration)
    private var wakeJob: Job? = null

    @Volatile
    private var notifySettingsLoaded = false
    private var notifySettingsJob: Job? = null
    private var repeatJob: Job? = null
    private var refreshJob: Job? = null
    private var updatesJob: Job? = null
    private var registrationSessionJob: Job? = null

    @Volatile
    private var accountUserId: Long = 0L

    private val recoveryRequests = Channel<Unit>(Channel.CONFLATED)
    private var runtimeDeferredPolicy: NotificationPresenter.DeferredPolicy? = null

    init {
        // A push can arrive before the settings RPC (or with no network at all): start from the copy
        // the chat list cached, so a muted chat is not notified just because nothing was loaded yet.
        // [notifySettingsLoaded] stays false on purpose: exceptions, folders and notification
        // channels still have to come from the server.
        store.notifyDefaults?.let { cached ->
            users = cached.users
            chats = cached.chats
            broadcasts = cached.broadcasts
        }
        store.notifyExceptions?.let { exceptions = it }
        scope.launch {
            for (request in recoveryRequests) {
                val account = accountUserId
                if (account <= 0L) continue
                try {
                    if (!sessionStore.isAuthorized() || sessionStore.readAuthorizedUserId()?.value != account) continue
                    NotificationPresenter.recoverDeferredPosts(
                        context,
                        account,
                        isAuthorized = { isCurrentNotificationAccount(account) },
                        prepareDecision = ::prepareRecoveryDecision,
                    )
                } catch (_: CancellationException) {
                    currentCoroutineContext().ensureActive()
                } catch (_: Exception) {
                    AppLog.warn("notify", "notification recovery failed")
                }
            }
        }
    }

    override fun stop() {
        registrationConfirmation.invalidate(stop = true)
        wakeJob?.cancel()
        notifySettingsJob?.cancel()
        repeatJob?.cancel()
        refreshJob?.cancel()
        updatesJob?.cancel()
        registrationSessionJob?.cancel()
        scope.cancel()
        runtimeDeferredPolicy?.let { NotificationPresenter.unbindDeferredPolicy(accountUserId, it) }
    }

    fun start() {
        ensureTrackedNotificationChats()
        registrationConfirmation.invalidate()
        registrationSessionJob?.cancel()
        registrationSessionJob = scope.launch {
            client.sessionLost().collect { registrationConfirmation.invalidate() }
        }
        NotificationChannels.ensure(context)
        NotificationChannels.applyPrefs(context, store)
        scheduleRepeat()
        updatesJob?.cancel()
        updatesJob =
            scope.launch {
                client.updates().collect { update ->
                    when (update) {
                        is MtprotoUpdate.NotifySettingsChanged -> {
                            notifySettingsMutex.withLock {
                                if (!update.muteSpecified) return@withLock
                                val current =
                                    if (update.peerKind == "peer") {
                                        store.notifyExceptions
                                            .orEmpty()
                                            .firstOrNull {
                                                it.chatId == update.chatId && it.topicId == update.topicId
                                            }?.settings
                                    } else {
                                        when (update.peerKind) {
                                            "users" -> store.notifyDefaults?.users
                                            "chats" -> store.notifyDefaults?.chats
                                            "broadcasts" -> store.notifyDefaults?.broadcasts
                                            else -> null
                                        }
                                    }
                                store.cacheNotifySettings(
                                    update.peerKind,
                                    update.chatId.value,
                                    (current ?: NotifySettings()).copy(muteUntil = update.muteUntil),
                                    update.topicId,
                                )
                            }
                        }

                        is MtprotoUpdate.FoldersChanged -> {
                            updateNotificationFolders(update.folders)
                            if (accountUserId > 0L) recoveryRequests.trySend(Unit)
                        }

                        is MtprotoUpdate.ChatsChanged -> {
                            rememberChatPhotos(update.chats)
                        }

                        is MtprotoUpdate.NewMessage -> {
                            presentLiveMessage(update.message)
                        }

                        is MtprotoUpdate.MessageEdited -> {
                            val key = update.message.id.chatId.value to update.message.id.id
                            if (update.message.mediaPreviewRestricted) {
                                restrictedMedia.add(key)
                            } else {
                                restrictedMedia.remove(
                                    key,
                                )
                            }
                            mediaLookups.remove(key)
                            NotificationPresenter.orderedForChat(update.message.id.chatId.value, accountUserId) { notificationAccount ->
                                NotificationPresenter.editMessage(
                                    context,
                                    update.message.id.chatId.value,
                                    update.message.id.id,
                                    notificationText(update.message),
                                    store.badgeSettings(),
                                    hideMedia = update.message.mediaPreviewRestricted,
                                    accountUserId = notificationAccount,
                                )
                            }
                        }

                        is MtprotoUpdate.ReadInbox -> {
                            val chatId = update.chatId.value
                            NotificationPresenter.orderedForChat(chatId, accountUserId) { notificationAccount ->
                                val remaining = NotificationPresenter.dropMessages(
                                    context,
                                    chatId,
                                    emptySet(),
                                    update.maxId,
                                    store.badgeSettings(),
                                    accountUserId = notificationAccount,
                                )
                                if (!remaining) clearTrackedNotification(chatId)
                            }
                        }

                        is MtprotoUpdate.ReadHistoryConfirmed -> {
                            val chatId = update.chatId.value
                            NotificationPresenter.orderedForChat(chatId, accountUserId) { notificationAccount ->
                                val remaining = NotificationPresenter.dropMessages(
                                    context,
                                    chatId,
                                    emptySet(),
                                    update.maxId,
                                    store.badgeSettings(),
                                    accountUserId = notificationAccount,
                                )
                                if (!remaining) clearTrackedNotification(chatId)
                            }
                        }

                        is MtprotoUpdate.MessagesDeleted -> {
                            val deletedChat = update.chatId
                            if (deletedChat == null) {
                                NotificationPresenter.orderedForAccount(accountUserId) { notificationAccount ->
                                    NotificationPresenter.dropUnscopedMessages(
                                        context,
                                        update.messageIds.toSet(),
                                        store.badgeSettings(),
                                        accountUserId = notificationAccount,
                                    )
                                }
                            } else {
                                NotificationPresenter.orderedForChat(deletedChat.value, accountUserId) { notificationAccount ->
                                    val remaining = NotificationPresenter.dropMessages(
                                        context,
                                        deletedChat.value,
                                        update.messageIds.toSet(),
                                        null,
                                        store.badgeSettings(),
                                        accountUserId = notificationAccount,
                                    )
                                    if (!remaining) clearTrackedNotification(deletedChat.value)
                                }
                            }
                        }

                        else -> {
                            Unit
                        }
                    }
                }
            }
        refreshJob?.cancel()
        refreshJob =
            scope.launch {
                while (true) {
                    delay(PushRegistrationConfirmation.RENEW_CHECK_INTERVAL_MS)
                    try {
                        reregister()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        AppLog.warn("push", "scheduled registration failed")
                    }
                }
            }
    }

    internal fun usesClient(candidate: MtprotoClient): Boolean = client === candidate

    override fun setAccountUserId(userId: Long) {
        if (accountUserId == userId) return
        registrationConfirmation.invalidate()
        val previousAccount = accountUserId
        accountUserId = userId
        runtimeDeferredPolicy?.let { NotificationPresenter.unbindDeferredPolicy(previousAccount, it) }
        runtimeDeferredPolicy = null
        if (userId > 0L) {
            val policy = NotificationPresenter.DeferredPolicy(
                isCurrent = { isCurrentNotificationAccount(userId) },
                decide = { decideDeferredNotification(it) },
                requestRecovery = { recoveryRequests.trySend(Unit) },
            )
            runtimeDeferredPolicy = policy
            NotificationPresenter.bindDeferredPolicy(userId, policy)
            NotificationPresenter.enqueue { NotificationPresenter.clearLegacyNotifications(context) }
            recoveryRequests.trySend(Unit)
        }
    }

    private suspend fun prepareRecoveryDecision(chatId: Long): (PushPayload) -> NotificationDecision? {
        val peer = PeerId(chatId)
        val mutedFolders = store.mutedFolders()
        val cachedFolders = if (mutedFolders.isNotEmpty() && folders.isEmpty() && !notifySettingsLoaded) {
            notificationCache?.folders().orEmpty()
        } else {
            emptyList()
        }
        val folderSnapshot = folders.ifEmpty { cachedFolders }
        if (!store.hasNotifySettingsCache || mutedFolders.any { id -> folderSnapshot.none { it.id == id } }) {
            ensureNotifySettings()
        }
        var cachedChat = knownChat(chatId) ?: notificationCache?.chat(peer)
        if (cachedChat == null && requiresFolderDialogLookup(peer, folderSnapshot, mutedFolders)) {
            val result = withTimeoutOrNull(FOLDER_DIALOG_LOOKUP_TIMEOUT_MS) { client.getFolderDialogs(listOf(peer)) }
            cachedChat = (result as? Outcome.Ok)?.value?.firstOrNull { it.id == peer }
        }
        return { payload -> decideDeferredNotification(payload, cachedChat, cachedFolders) }
    }

    private fun isCurrentNotificationAccount(account: Long): Boolean =
        account > 0L && accountUserId == account && scope.coroutineContext[Job]?.isActive == true && account in otherAccountUserIds()

    private fun decideDeferredNotification(
        payload: PushPayload,
        cachedChat: Chat? = null,
        cachedFolders: List<Folder> = emptyList(),
    ): NotificationDecision? {
        val chatId = payload.chatId ?: return null
        val peer = PeerId(chatId)
        val currentMuted = store.mutedFolders()
        val currentFolders = if (notifySettingsLoaded) folders else folders.ifEmpty { cachedFolders }
        val chat = knownChat(chatId) ?: cachedChat
        val muted = currentFolders.any { it.id in currentMuted && it.matchesPeer(peer, chat) }
        val needsMetadata = !store.hasNotifySettingsCache || currentMuted.any { id -> currentFolders.none { it.id == id } } ||
            (chat == null && requiresFolderDialogLookup(peer, currentFolders, currentMuted))
        if (!muted && needsMetadata) return null
        return decideNotification(
            payload,
            policy(if (muted) setOf(chatId) else emptySet(), chat, payload),
            (System.currentTimeMillis() / 1000L).toInt(),
            appForeground,
            openChatId,
            openTopicId,
        )
    }

    override fun distributors(): List<String> = unifiedPushDistributors()

    fun requestPermission(activity: Activity) {
        if (Build.VERSION.SDK_INT < 33) return
        if (ContextCompat.checkSelfPermission(
                activity,
                Manifest.permission.POST_NOTIFICATIONS,
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                activity,
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                2301,
            )
        }
    }

    override fun debugState(): PushDebugState = store.debugState(gmsAvailable(), distributor(), permissionGranted())

    override fun gmsAvailable(): Boolean =
        GoogleApiAvailability
            .getInstance()
            .isGooglePlayServicesAvailable(context) == ConnectionResult.SUCCESS

    override fun distributor(): String =
        runCatching {
            UnifiedPush.getAckDistributor(context).orEmpty()
        }.getOrDefault("")

    fun permissionGranted(): Boolean = NotificationManagerCompat.from(context).areNotificationsEnabled()

    override fun setForeground(value: Boolean) {
        appForeground = value
        if (value) {
            val account = accountUserId
            val clearAll = !store.notificationsEnabled || !permissionGranted()
            NotificationPresenter.enqueue {
                if (clearAll) NotificationPresenter.clear(context, account)
                NotificationPresenter.clearDisabled(context, account)
            }
            openChatId?.let { dismissVisibleChat(it) }
            // The app is open and the session is connected: load server mute/preview/folder state.
            ensureNotifySettings()
            if (account > 0L) recoveryRequests.trySend(Unit)
        }
    }

    /**
     * Loads notify settings, exceptions and folders once per process. The policy otherwise falls back
     * to defaults, which would notify muted chats and leave every chat on its category channel with
     * no folder channels at all.
     */
    @Synchronized
    fun ensureNotifySettings() {
        if (notifySettingsLoaded || notifySettingsJob?.isActive == true) return
        notifySettingsJob =
            scope.launch {
                // account.getNotifySettings needs a logged-in auth key. Before sign-in the
                // server answers 401 AUTH_KEY_UNREGISTERED and that used to kill login.
                if (sessionStore.readMeta(SessionMetadataStore.KEY_AUTHORIZED) == "0" || client.isLocallyAuthorized() !=
                    Outcome.Ok(
                        true,
                    )
                ) {
                    notifySettingsJob = null
                    return@launch
                }
                refreshNotifySettings()
            }
    }

    override fun onVisibleChat(
        chatId: Long?,
        topicId: Int?,
    ) {
        openChatId = chatId
        openTopicId = topicId
        if (chatId != null) dismissVisibleChat(chatId)
    }

    override fun onChatRead(chatId: Long) {
        if (!hasTrackedNotification(chatId)) return
        val account = accountUserId
        val bubbles = store.bubblesEnabled
        val badge = store.badgeSettings()
        NotificationPresenter.enqueueForChat(chatId, account) {
            if (!NotificationPresenter.suppressVisibleBubble(context, chatId, bubbles, account)) {
                NotificationPresenter.cancel(context, chatId, badge, account)
                clearTrackedNotification(chatId)
                if (store.lastShownChatId == chatId) store.lastShownChatId = 0L
            }
        }
    }

    override fun onLogout() {
        registrationConfirmation.invalidate()
        val loggedOutAccount = accountUserId.takeIf { it != 0L }
        notifySettingsLoaded = false
        notifySettingsJob?.cancel()
        notifySettingsJob = null
        setAccountUserId(0L)
        synchronized(knownChats) {
            knownChats.clear()
            chatPhotos = emptyMap()
        }
        trackedNotificationChats.clear()
        trackedChatsInitialized.set(false)
        avatarLookups.clear()
        enrichedVisuals.clear()
        restrictedMedia.clear()
        mediaLookups.clear()
        lastPayload = null
        exceptions = emptyList()
        users = NotifySettings()
        chats = NotifySettings()
        broadcasts = NotifySettings()
        store.notifyDefaults = null
        store.notifyExceptions = null
        NotificationPresenter.enqueue { NotificationPresenter.clear(context, loggedOutAccount) }
        store.lastShownChatId = 0L
        store.shareChatIds = emptyList()
        store.clearPushIdentity(clearSecret = true)
    }

    override suspend fun unregisterPush() {
        registrationConfirmation.invalidate()
        registrationMutex.withLock {
            try {
                val token = store.token()
                val type = PushTokenType.fromCode(store.tokenType())
                if (type != null && token.isNotBlank()) {
                    try {
                        client.unregisterDevice(tokenType = type, token = token)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        Unit
                    }
                }
                store.clearPushIdentity()
                unregisterUnifiedPushConnector()
            } finally {
                registrationConfirmation.invalidate()
            }
        }
    }

    private suspend fun dismissChat(chatId: Long) {
        val account = accountUserId
        val badge = store.badgeSettings()
        NotificationPresenter.orderedForChat(chatId, account) { NotificationPresenter.cancel(context, chatId, badge, it) }
        clearTrackedNotification(chatId)
        if (store.lastShownChatId == chatId) store.lastShownChatId = 0L
    }

    override fun requestPermission() {
        val intent =
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(
                    Settings.EXTRA_APP_PACKAGE,
                    context.packageName,
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
    }

    override fun applyChannels() {
        NotificationChannels.applyPrefs(context, store)
        scheduleRepeat()
    }

    fun requestReregister() {
        scope.launch {
            try {
                reregister()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                AppLog.warn("push", "account registration failed")
            }
        }
    }

    override suspend fun reregister() {
        NotificationChannels.ensure(context, folders)
        val plan =
            planPushProvider(
                requested = store.providerMode,
                playServices = gmsAvailable(),
                firebaseConfigured = firebaseConfigured(),
                unifiedPushAvailable = unifiedPushAvailable(),
            )
        val type = PushTokenType.fromCode(store.tokenType())
        val compatible = when (plan.register) {
            PushTransport.Fcm -> type == PushTokenType.Fcm
            PushTransport.UnifiedPush -> type == PushTokenType.Simple || type == PushTokenType.WebPush
            null -> false
        }
        val key = type?.takeIf { compatible && store.token().isNotBlank() }?.let { registrationKey(it, store.token()) }
        val generation = registrationConfirmation.prepare(key)
        when (plan.register) {
            PushTransport.Fcm -> {
                registerFcm(generation)
            }

            PushTransport.UnifiedPush -> {
                plan.status?.let { store.setLastRegister(it) }
                registerUnifiedPush(generation)
            }

            null -> {
                unregisterPush()
                store.setLastRegister(plan.status ?: NO_PUSH_STATUS)
            }
        }
    }

    private fun firebaseConfigured(): Boolean = runCatching { FirebaseApp.getApps(context).isNotEmpty() }.getOrDefault(false)

    private fun unifiedPushAvailable(): Boolean = runCatching { UnifiedPush.getDistributors(context).isNotEmpty() }.getOrDefault(false)

    private suspend fun registerFcm(generation: Long) {
        val token =
            try {
                suspendCancellableCoroutine<String?> { cont ->
                    FirebaseMessaging.getInstance().token.addOnCompleteListener { task ->
                        if (!cont.isActive) return@addOnCompleteListener
                        cont.resume(if (task.isSuccessful) task.result else null)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
        if (generation != registrationConfirmation.currentGeneration()) return
        if (token.isNullOrBlank()) {
            registrationConfirmation.providerFailed(generation) {
                store.setLastRegister("fcm token unavailable")
            }
            return
        }
        registerToken(PushTokenType.Fcm, token, generation)
    }

    private fun registerUnifiedPush(generation: Long) {
        val chosen = store.distributorPackage
        val available = unifiedPushDistributors()
        val explicit = store.providerMode == PushProviderMode.ForceUnifiedPush
        if (chosen.isBlank()) {
            if (explicit) {
                registrationConfirmation.providerFailed(generation) {
                    store.setLastRegister(
                        if (available.isEmpty()) PUSH_STATUS_NO_DISTRIBUTOR else PUSH_STATUS_CHOOSE_DISTRIBUTOR,
                    )
                }
                return
            }
        } else if (available.isNotEmpty() && chosen !in available) {
            registrationConfirmation.providerFailed(generation) { store.setLastRegister(PUSH_STATUS_DISTRIBUTOR_GONE) }
            return
        } else {
            runCatching { UnifiedPush.saveDistributor(context, chosen) }
        }
        val instance = pushInstance()
        val previous = store.pushInstance
        if (previous.isNotBlank() && previous != instance) {
            runCatching { UnifiedPush.unregister(context, previous) }
        }
        store.pushInstance = instance
        runCatching {
            val register = {
                if (generation == registrationConfirmation.currentGeneration()) {
                    UnifiedPush.register(
                        context,
                        instance = instance,
                        messageForDistributor = "Monogram",
                    )
                }
            }
            if (chosen.isNotBlank()) {
                register()
            } else {
                UnifiedPush.tryUseCurrentOrDefaultDistributor(context) { success ->
                    if (success) {
                        register()
                    } else {
                        registrationConfirmation.providerFailed(generation) { store.setLastRegister(PUSH_STATUS_NO_DISTRIBUTOR) }
                        AppLog.warn("push", "no UnifiedPush distributor")
                    }
                }
            }
        }.onFailure {
            registrationConfirmation.providerFailed(generation) { store.setLastRegister("unifiedpush unavailable") }
            AppLog.warn("push", "unifiedpush unavailable")
        }
    }

    private fun unifiedPushDistributors(): List<String> = runCatching { UnifiedPush.getDistributors(context) }.getOrDefault(emptyList())

    /**
     * Connector instances are supported. This install keeps one active account, so the instance
     * is that account's user id when it is known and the connector default otherwise.
     */
    private fun pushInstance(): String = accountUserId.takeIf { it != 0L }?.let { "account:$it" } ?: "default"

    private fun unregisterUnifiedPushConnector() {
        val instance = store.pushInstance
        runCatching {
            if (instance.isBlank()) {
                UnifiedPush.unregister(context)
            } else {
                UnifiedPush.unregister(
                    context,
                    instance,
                )
            }
        }
    }

    internal fun ownsUnifiedPushInstance(instance: String): Boolean =
        accountUserId != 0L && instance == "account:$accountUserId" && store.pushInstance == instance

    internal fun onUnifiedPushRegistrationFailed() {
        registrationConfirmation.invalidate()
        store.setLastRegister(PUSH_STATUS_UP_FAILED)
    }

    internal fun onUnifiedPushUnregistered() {
        registrationConfirmation.invalidate()
        val type = store.tokenType()
        if (type != PushTokenType.Simple.code && type != PushTokenType.WebPush.code) return
        val mode = store.providerMode
        store.clearPushIdentity()
        store.setLastRegister(
            if (mode == PushProviderMode.ForceUnifiedPush) PUSH_STATUS_DISTRIBUTOR_GONE else NO_PUSH_STATUS,
        )
    }

    fun onWebPushEndpoint(
        endpoint: String,
        p256dh: String?,
        auth: String?,
    ) {
        val generation = registrationConfirmation.currentGeneration()
        scope.launch {
            if (!acceptsUnifiedPushEndpoint()) return@launch
            val (type, token) = webPushRegistration(endpoint, p256dh, auth)
            if (type == PushTokenType.Simple) {
                val simple = simplePushEndpoint(token, store.simplePushGateway)
                simple.warning?.let { store.setLastRegister(it) }
                registerToken(type, simple.token, generation)
            } else {
                registerToken(type, token, generation)
            }
        }
    }

    private fun acceptsUnifiedPushEndpoint(): Boolean = acceptsUnifiedPushEndpoint(store.providerMode, currentPlan().register)

    private fun currentPlan() =
        planPushProvider(
            requested = store.providerMode,
            playServices = gmsAvailable(),
            firebaseConfigured = firebaseConfigured(),
            unifiedPushAvailable = unifiedPushAvailable(),
        )

    override fun onFcmToken(
        token: String,
        onComplete: (() -> Unit)?,
    ) {
        val generation = registrationConfirmation.currentGeneration()
        scope
            .launch {
                if (!acceptsFcmToken(currentPlan().register)) return@launch
                registerToken(PushTokenType.Fcm, token, generation)
            }.invokeOnCompletion { onComplete?.invoke() }
    }

    private fun registrationKey(type: PushTokenType, token: String): PushRegistrationKey =
        PushRegistrationKey(
            accountUserId = accountUserId,
            tokenType = type.code,
            token = token,
            secret = if (type == PushTokenType.Fcm) sharedPushSecret().toList() else emptyList(),
            noMuted = store.noMuted,
            appSandbox = store.appSandbox,
            otherUserIds = otherAccountUserIds().filter { it != accountUserId }.distinct().sorted(),
            providerConfiguration = listOf(store.providerMode.name, store.distributorPackage, store.simplePushGateway),
        )

    private suspend fun registerToken(type: PushTokenType, token: String, generation: Long) {
        val key = registrationKey(type, token)
        val attempt = registrationConfirmation.begin(key, generation) ?: return
        registrationMutex.withLock {
            if (!registrationConfirmation.isCurrent(attempt)) return
            if (key != registrationKey(type, token)) {
                registrationConfirmation.invalidate()
                return
            }
            if (client.isLocallyAuthorized() != Outcome.Ok(true)) {
                registrationConfirmation.invalidate()
                return
            }
            if (registrationConfirmation.isConfirmed(attempt, elapsedRealtime())) return
            try {
                val change =
                    pushRegistrationChange(
                        previousType = PushTokenType.fromCode(store.tokenType()),
                        previousToken = store.token(),
                        nextType = type,
                        nextToken = token,
                    )
                change.previous?.let { (previousType, previousToken) ->
                    try {
                        client.unregisterDevice(
                            tokenType = previousType,
                            token = previousToken,
                            otherUids = key.otherUserIds,
                        )
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        Unit
                    }
                }
                currentCoroutineContext().ensureActive()
                val current =
                    registrationConfirmation.ifCurrent(attempt) {
                        if (change.unregisterUnifiedPush) unregisterUnifiedPushConnector()
                        store.setToken(type, token)
                    }
                if (!current) return
                val result =
                    client.registerDevice(
                        tokenType = type,
                        token = token,
                        secret = key.secret.toByteArray(),
                        noMuted = key.noMuted,
                        appSandbox = key.appSandbox,
                        otherUids = key.otherUserIds,
                    )
                currentCoroutineContext().ensureActive()
                if (key != registrationKey(type, token)) {
                    if (registrationConfirmation.isCurrent(attempt)) registrationConfirmation.invalidate()
                    return
                }
                registrationConfirmation.finish(attempt, result is Outcome.Ok, elapsedRealtime()) {
                    store.setLastRegister(
                        when (result) {
                            is Outcome.Ok -> "${type.name.lowercase()} ok"
                            is Outcome.Err -> result.telegram?.type ?: "error"
                        },
                    )
                }
            } catch (error: Exception) {
                registrationConfirmation.finish(attempt, false, elapsedRealtime())
                throw error
            }
        }
    }

    override fun simulate(locKey: String) {
        scope.launch {
            handlePayload(simulatedPushPayload(locKey), wake = false, joinWake = false, timing = NotificationTiming("simulation"))
        }
    }

    override fun handleFcm(
        payload: String?,
        onComplete: (() -> Unit)?,
    ) {
        handleIncoming(fcm = true, body = payload?.encodeToByteArray(), onComplete = onComplete)
    }

    override fun decryptFcmPayload(cipher: String): Outcome<String> {
        val shared = client.decryptPushPayload(sharedPushSecret(), cipher)
        return if (shared is Outcome.Ok) {
            shared
        } else {
            client.decryptPushPayload(
                store.secret(),
                cipher,
            )
        }
    }

    override fun handleDecryptedFcmPayload(
        json: String,
        ingress: FcmIngressTiming?,
        onComplete: (() -> Unit)?,
    ) {
        val timing = NotificationTiming(ROUTED_FCM_SOURCE, ingress)
        scope
            .launch {
                handlePayload(parsePushPayload(json), wake = true, joinWake = true, timing = timing)
            }.invokeOnCompletion { onComplete?.invoke() }
    }

    fun handleIncoming(
        fcm: Boolean,
        body: ByteArray?,
        onComplete: (() -> Unit)? = null,
    ) {
        val timing = NotificationTiming(if (fcm) "fcm" else "unifiedpush")
        scope
            .launch {
                when (val incoming = normalizeIncomingBody(fcm, body)) {
                    IncomingPush.Wake -> {
                        if (!fcm) ensureNotifySettings()
                        wakeFetchAndJoin()
                    }

                    is IncomingPush.Decrypt -> {
                        when (
                            val decrypted =
                                decryptFcmPayload(incoming.cipher)
                        ) {
                            is Outcome.Ok -> {
                                when (val plain = normalizeDecrypted(decrypted.value)) {
                                    is IncomingPush.Present -> {
                                        handlePayload(
                                            plain.json,
                                            wake = true,
                                            joinWake = true,
                                            timing = timing,
                                        )
                                    }

                                    else -> {
                                        wakeFetchAndJoin()
                                    }
                                }
                            }

                            is Outcome.Err -> {
                                AppLog.warn("push", "decrypt failed")
                                wakeFetchAndJoin()
                            }
                        }
                    }

                    is IncomingPush.Present -> {
                        handlePayload(
                            incoming.json,
                            wake = true,
                            joinWake = true,
                            timing = timing,
                        )
                    }
                }
            }.invokeOnCompletion { onComplete?.invoke() }
    }

    fun handleWake() {
        ensureNotifySettings()
        wakeFetch()
    }

    private fun notificationText(message: Message): String =
        org.monogram.core.models
            .formatChatListPreview(
                isGroup = false,
                isChannel = false,
                outgoing = message.outgoing,
                senderName = null,
                mediaKind = message.mediaKind,
                text = message.chatListPreviewSource(),
                mediaLabel = { kind ->
                    val resource =
                        when (kind) {
                            "photo" -> org.monogram.feature.chats.R.string.chats_preview_photo
                            "video" -> org.monogram.feature.chats.R.string.chats_preview_video
                            "gif" -> org.monogram.feature.chats.R.string.chats_preview_gif
                            "sticker", "sticker_animated", "sticker_video" -> org.monogram.feature.chats.R.string.chats_preview_sticker
                            "document" -> org.monogram.feature.chats.R.string.chats_preview_document
                            "audio" -> org.monogram.feature.chats.R.string.chats_preview_audio
                            "voice" -> org.monogram.feature.chats.R.string.chats_preview_voice
                            "video_note" -> org.monogram.feature.chats.R.string.chats_preview_video_note
                            "webpage" -> org.monogram.feature.chats.R.string.chats_preview_link
                            "todo" -> org.monogram.feature.chats.R.string.chats_preview_checklist
                            else -> null
                        }
                    resource?.let(context::getString)
                },
            ).ifBlank { context.getString(org.monogram.R.string.push_hidden_body) }

    private fun presentLiveMessage(message: Message) {
        if (appForeground || message.outgoing || message.pending) return
        val key = message.id.chatId.value to message.id.id
        if (message.mediaKind != null && message.mediaPreviewRestricted) {
            restrictedMedia.add(key)
        } else {
            restrictedMedia.remove(key)
        }
        val chat = knownChat(message.id.chatId.value)
        val payload =
            liveMessagePayload(
                chatId = message.id.chatId.value,
                messageId = message.id.id,
                outgoing = false,
                text = notificationText(message),
                fileName = null,
                senderName = message.senderName,
                senderId = message.senderId?.value,
                title = chat?.title.orEmpty(),
                kind = chat?.let { notificationPeerKind(it) } ?: PushChannelKind.Private,
                topicId =
                    if (message.forumTopic) {
                        message.replyToTopId
                            ?: message.replyToMsgId
                    } else {
                        null
                    },
            ) ?: return
        val timing = NotificationTiming("mtproto")
        scope.launch { handlePayload(payload, wake = false, joinWake = false, timing = timing) }
    }

    private suspend fun handlePayload(
        json: String,
        wake: Boolean,
        joinWake: Boolean,
        timing: NotificationTiming,
    ) {
        handlePayload(parsePushPayload(json), wake, joinWake, timing)
    }

    private suspend fun handlePayload(
        payload: PushPayload,
        wake: Boolean,
        joinWake: Boolean,
        timing: NotificationTiming,
    ) {
        timing.mark("parsed")
        if (accountUserId == 0L) setAccountUserId(sessionStore.readAuthorizedUserId()?.value ?: 0L)
        if (payload.userId != null && (accountUserId == 0L || payload.userId != accountUserId)) return
        AppLog.api("notify", "parsed loc=${payload.locKey} action=${payload.action}")
        store.recordPayload(payload)

        suspend fun maybeWake() {
            if (!wake) return
            if (joinWake) wakeFetchAndJoin() else wakeFetch()
        }
        when (payload.action) {
            PushAction.SessionRevoke -> {
                unregisterPush()
                onLogout()
                client.logout()
            }

            PushAction.Delete -> {
                payload.chatId?.let { chatId ->
                    val ids =
                        payload.deletedIds.ifEmpty { listOfNotNull(payload.messageId?.takeIf { it > 0 }) }
                    if (ids.isEmpty()) {
                        dismissChat(chatId)
                    } else {
                        NotificationPresenter.orderedForChat(chatId, accountUserId) { notificationAccount ->
                            val remaining = NotificationPresenter.dropMessages(
                                context,
                                chatId,
                                ids.toSet(),
                                upTo = null,
                                badge = store.badgeSettings(),
                                accountUserId = notificationAccount,
                            )
                            if (!remaining) clearTrackedNotification(chatId)
                        }
                    }
                }
                maybeWake()
            }

            PushAction.ReadHistory, PushAction.ReadReaction -> {
                payload.chatId?.let { chatId ->
                    NotificationPresenter.orderedForChat(chatId, accountUserId) { notificationAccount ->
                        val remaining = NotificationPresenter.dropMessages(
                            context,
                            chatId,
                            dropIds = emptySet(),
                            upTo = historyReadUpTo(payload.messageId ?: 0, payload.maxId ?: 0),
                            badge = store.badgeSettings(),
                            accountUserId = notificationAccount,
                        )
                        if (!remaining) clearTrackedNotification(chatId)
                    }
                }
                maybeWake()
            }

            PushAction.Wake, PushAction.Ignore -> {
                maybeWake()
            }

            PushAction.Show -> {
                AppLog.api("notify", "loc=${payload.locKey} fg=$appForeground")
                ensureNotifySettings()
                val mutedFolders = store.mutedFolders()
                if (folders.isEmpty() && mutedFolders.isNotEmpty()) {
                    notificationCache?.folders()?.takeIf { it.isNotEmpty() }?.let { cachedFolders ->
                        updateNotificationFolders(cachedFolders)
                    }
                }
                if (!notifySettingsLoaded && (
                        !store.hasNotifySettingsCache ||
                            mutedFolders.any { id -> folders.none { it.id == id } }
                    )
                ) {
                    val settingsStarted = elapsedRealtime()
                    withTimeoutOrNull(NOTIFY_SETTINGS_WAIT_MS) { notifySettingsJob?.join() }
                    timing.mark("settings_wait", "durationMs=${elapsedRealtime() - settingsStarted} loaded=$notifySettingsLoaded")
                }
                val chatId = payload.chatId
                var chat =
                    chatId?.let { id ->
                        knownChat(id) ?: notificationCache?.chat(PeerId(id))
                    }
                val folderSnapshot = folders
                if (chatId != null && chat == null &&
                    requiresFolderDialogLookup(PeerId(chatId), folderSnapshot, mutedFolders)
                ) {
                    val lookupStarted = elapsedRealtime()
                    val dialogs = withTimeoutOrNull(FOLDER_DIALOG_LOOKUP_TIMEOUT_MS) { client.getFolderDialogs(listOf(PeerId(chatId))) }
                    timing.mark("folder_lookup", "durationMs=${elapsedRealtime() - lookupStarted} result=${if (dialogs is Outcome.Ok) "ok" else if (dialogs == null) "timeout" else "error"}")
                    if (dialogs is Outcome.Ok) {
                        chat = dialogs.value.firstOrNull { it.id.value == chatId }
                        chat?.let { rememberChatPhotos(listOf(it)) }
                    }
                }
                timing.mark("policy", "cached=${store.hasNotifySettingsCache}")
                val now = (System.currentTimeMillis() / 1000L).toInt()
                val matchingFolders =
                    if (chatId == null) {
                        emptyList()
                    } else {
                        val peerId = PeerId(chatId)
                        val availableFolders = if (chat == null) folderSnapshot else folders
                        availableFolders.filter { it.matchesPeer(peerId, chat) }
                    }
                val mutedFolderChats =
                    if (chatId != null && matchingFolders.any { it.id in mutedFolders }) {
                        setOf(chatId)
                    } else {
                        emptySet()
                    }
                val decision =
                    decideNotification(
                        payload,
                        policy(mutedFolderChats, chat, payload),
                        now,
                        appForeground,
                        openChatId,
                        openTopicId,
                    )
                val folderId = matchingFolders.firstOrNull()?.id
                val folderPopup = folderId?.let { store.categoryPopup("folder_$it") } ?: true
                val shown = if (folderPopup) decision else decision.copy(popup = false)
                if (!shown.show) {
                    AppLog.api("notify", "suppressed loc=${payload.locKey}")
                }
                val delivered =
                    withUnreadPayload(payload) { account ->
                        present(payload, shown, folderId, timing, account)
                    }
                if (decision.show && delivered) {
                    lastPayload = payload
                    payload.chatId?.let { store.lastShownChatId = it }
                    scheduleRepeat()
                }
                maybeWake()
            }
        }
    }

    override fun handleNotificationAction(
        intent: Intent,
        done: () -> Unit,
    ) {
        scope
            .launch {
                run {
                    val actionAccountId =
                        intent
                            .getLongExtra(
                                NotificationPresenter.EXTRA_ACCOUNT_USER_ID,
                                0L,
                            ).takeIf { it > 0L }
                    if (actionAccountId != null && actionAccountId != accountUserId) return@launch
                    if (!store.notificationsEnabled || !permissionGranted()) return@launch
                    if (intent.action == NotificationPresenter.ACTION_DISMISS) {
                        val dismissedChat = intent.getLongExtra(NotificationPresenter.EXTRA_CHAT_ID, 0L)
                        val through = intent.getIntExtra(NotificationPresenter.EXTRA_MESSAGE_ID, 0)
                        if (dismissedChat != 0L) {
                            NotificationPresenter.orderedForChat(dismissedChat, accountUserId) { notificationAccount ->
                                val remaining = NotificationPresenter.dropMessages(
                                    context,
                                    dismissedChat,
                                    emptySet(),
                                    through.takeIf { it > 0 } ?: Int.MAX_VALUE,
                                    store.badgeSettings(),
                                    accountUserId = notificationAccount,
                                    dismissed = true,
                                )
                                if (!remaining) clearTrackedNotification(dismissedChat)
                            }
                        }
                        NotificationPresenter.orderedForAccount(accountUserId) { notificationAccount ->
                            NotificationPresenter.refreshSummary(
                                context,
                                store.badgeSettings(),
                                accountUserId = notificationAccount,
                            )
                        }
                        return@launch
                    }
                    val chatId = intent.getLongExtra(NotificationPresenter.EXTRA_CHAT_ID, 0L)
                    val messageId = intent.getIntExtra(NotificationPresenter.EXTRA_MESSAGE_ID, 0)
                    if (!store.notificationsEnabled || !permissionGranted() || chatId == 0L ||
                        !NotificationPresenter.notificationActionsEnabled(
                            context,
                            chatId,
                            accountUserId,
                        )
                    ) {
                        return@launch
                    }
                    AppLog.api("notify", "action=${intent.action} chat=$chatId")
                    if (chatId == 0L) return@launch
                    when (intent.action) {
                        NotificationPresenter.ACTION_REPLY -> {
                            val text =
                                RemoteInput
                                    .getResultsFromIntent(intent)
                                    ?.getCharSequence(NotificationPresenter.KEY_TEXT_REPLY)
                                    ?.toString()
                                    ?.trim()
                                    .orEmpty()
                            if (text.isEmpty()) return@launch
                            val replyTo = messageId.takeIf { it > 0 } ?: 0
                            val sent =
                                client.connect() is Outcome.Ok &&
                                    client.sendText(
                                        PeerId(chatId),
                                        text,
                                        replyToMsgId = replyTo,
                                    ) is Outcome.Ok
                            if (sent) {
                                dismissChat(chatId)
                            } else {
                                NotificationPresenter.showNotSent(context, chatId, accountUserId)
                            }
                        }

                        NotificationPresenter.ACTION_MARK_READ -> {
                            val upTo =
                                historyReadUpTo(
                                    messageId,
                                    intent.getIntExtra(NotificationPresenter.EXTRA_MAX_ID, 0),
                                )
                            val read =
                                client.connect() is Outcome.Ok &&
                                    client.readHistory(
                                        PeerId(chatId),
                                        upTo,
                                    ) is Outcome.Ok
                            if (read) {
                                dismissChat(chatId)
                            } else {
                                NotificationPresenter.showNotSent(context, chatId, accountUserId)
                            }
                        }

                        NotificationPresenter.ACTION_MUTE -> {
                            notifySettingsMutex.withLock {
                                val until =
                                    (System.currentTimeMillis() / 1000L + 3_600)
                                        .coerceAtMost(Int.MAX_VALUE.toLong())
                                        .toInt()
                                val current =
                                    store.notifyExceptions
                                        .orEmpty()
                                        .firstOrNull {
                                            it.chatId.value == chatId && it.topicId == null
                                        }?.settings ?: NotifySettings()
                                val settings = current.copy(muteUntil = until)
                                val muted =
                                    client.connect() is Outcome.Ok &&
                                        client.updateNotifySettings(
                                            "peer",
                                            settings,
                                            PeerId(chatId),
                                        ) is Outcome.Ok
                                if (muted) {
                                    store.cacheNotifySettings("peer", chatId, settings)
                                    dismissChat(chatId)
                                }
                            }
                        }
                    }
                }
            }.invokeOnCompletion { done() }
    }

    internal fun knownChat(chatId: Long): Chat? = knownChats.get(chatId)

    internal fun knownChatCount(): Int = knownChats.size()

    internal fun seedTrackedNotificationsForTest(chatIds: Collection<Long>) {
        trackedChatsInitialized.set(true)
        trackedNotificationChats.clear()
        trackedNotificationChats.addAll(chatIds)
    }

    internal fun hasTrackedNotification(chatId: Long): Boolean {
        ensureTrackedNotificationChats()
        return shouldDispatchNotificationDrop(
            trackedChats = trackedNotificationChats,
            chatId = chatId,
            hasPendingPost = NotificationPresenter.hasPendingPost(chatId, accountUserId.takeIf { it != 0L }),
        )
    }

    private fun clearTrackedNotification(chatId: Long) {
        trackedNotificationChats.remove(chatId)
        enrichedVisuals.remove(chatId)
    }

    private fun ensureTrackedNotificationChats() {
        if (!trackedChatsInitialized.compareAndSet(false, true)) return
        store.notificationChatIds().forEach { chatId ->
            if (store.notificationLedger(chatId).pending.isNotEmpty()) {
                trackedNotificationChats.add(chatId)
            }
        }
        runCatching {
            NotificationManagerCompat.from(context).activeNotifications.forEach { active ->
                val owner = active.notification.extras
                    .getLong(NotificationPresenter.EXTRA_ACCOUNT_USER_ID, 0L)
                    .takeIf { it > 0L }
                if (owner == accountUserId || (owner == null && accountUserId == 0L)) {
                    active.notification.shortcutId
                        ?.substringAfter("chat:", missingDelimiterValue = "")
                        ?.toLongOrNull()
                        ?.let(trackedNotificationChats::add)
                }
            }
        }
    }

    internal fun rememberChatPhotos(chats: List<Chat>) {
        if (chats.isEmpty()) return
        synchronized(knownChats) {
            chatPhotos = knownChats.putAllAndPhotoKeys(chats)
        }
    }

    private fun avatarFile(chatId: Long): java.io.File? {
        chatPhotos[chatId]?.let { key -> mediaRepository.cachedFile(key)?.let { return it } }
        return mediaRepository.cachedAvatar(PeerId(chatId))
    }

    private suspend fun withUnreadPayload(
        payload: PushPayload,
        post: (Long) -> Unit,
    ): Boolean {
        val account = accountUserId
        val cache = notificationCache
        if (cache == null || !NotificationReadGuard.appliesTo(payload)) {
            return NotificationPresenter.orderedForPayload(payload, account) { notificationAccount ->
                if (accountUserId != notificationAccount) return@orderedForPayload false
                post(notificationAccount)
                true
            }
        }
        return NotificationReadGuard.withUnreadCheck(cache) {
            val alreadyRead =
                try {
                    NotificationReadGuard.isRead(
                        cache,
                        payload.chatId,
                        payload.messageId,
                        payload.topicId,
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    AppLog.warn("notify", "cached read state unavailable")
                    false
                }
            if (alreadyRead) {
                false
            } else {
                NotificationPresenter.orderedForPayload(payload, account) { notificationAccount ->
                    if (accountUserId != notificationAccount) return@orderedForPayload false
                    post(notificationAccount)
                    true
                }
            }
        }
    }

    private fun present(
        payload: PushPayload,
        decision: org.monogram.core.common.push.NotificationDecision,
        folderId: Int?,
        timing: NotificationTiming,
        account: Long,
    ) {
        val chatId = payload.chatId ?: 0L
        val cached = if (chatId != 0L) avatarFile(chatId) else null
        val mode = if (chatId != 0L) store.peerMode(chatId) else null
        val badge = store.badgeSettings()
        val showStarted = elapsedRealtime()
        NotificationPresenter.show(
            context,
            payload,
            decision,
            folderId,
            cached,
            mode,
            badge,
            accountUserId = account,
            onPosted = if (BuildConfig.DEBUG) timing::markNotifyReturn else null,
        )
        timing.mark("show_complete", "durationMs=${elapsedRealtime() - showStarted}")
        if (chatId == 0L || !decision.show) return
        trackedNotificationChats.add(chatId)
        enrichedVisuals.remove(chatId)
        val messageId = payload.messageId ?: 0
        val needThumb = decision.preview && messageId > 0
        val needAvatar = cached == null
        if (!needThumb && !needAvatar) return
        scope.launch {
            coroutineScope {
                val avatarJob =
                    if (needAvatar && rememberAvatarLookup(chatId)) {
                        async { resolveNotificationAvatar(chatId) }
                    } else {
                        null
                    }
                val thumbJob =
                    if (needThumb && rememberMediaLookup(chatId, messageId)) {
                        async { resolveNotificationThumb(chatId, messageId) }
                    } else {
                        null
                    }
                awaitNotificationVisuals(avatarJob, thumbJob) { resolvedAvatar, resolvedThumb ->
                    presentQuietEnrichment(
                        payload = payload,
                        decision = decision,
                        folderId = folderId,
                        timing = timing,
                        chatId = chatId,
                        messageId = messageId,
                        avatar = resolvedAvatar ?: avatarFile(chatId),
                        picture = resolvedThumb,
                        mode = mode,
                        badge = badge,
                        phase = if (resolvedThumb != null) "image_posted" else "avatar_posted",
                    )
                }
            }
        }
    }

    private fun rememberAvatarLookup(chatId: Long): Boolean {
        if (avatarLookups.size > 256) avatarLookups.clear()
        return avatarLookups.add(chatId)
    }

    private suspend fun resolveNotificationAvatar(chatId: Long): java.io.File? =
        try {
            if (chatPhotos[chatId] == null) {
                when (val result = client.getFolderDialogs(listOf(PeerId(chatId)))) {
                    is Outcome.Ok -> rememberChatPhotos(result.value)
                    is Outcome.Err -> Unit
                }
            }
            avatarFile(chatId) ?: run {
                val key = chatPhotos[chatId] ?: peerAvatarCacheKey(PeerId(chatId))
                when (val result = mediaRepository.ensureLocalAvatar(PeerId(chatId), key)) {
                    is Outcome.Ok -> result.value
                    is Outcome.Err -> null
                }
            }
        } finally {
            avatarLookups.remove(chatId)
        }

    private suspend fun resolveNotificationThumb(
        chatId: Long,
        messageId: Int,
    ): java.io.File? {
        var completed = false
        return try {
            withTimeoutOrNull(15_000L) {
                val message = notificationMediaMessage(chatId, messageId) ?: return@withTimeoutOrNull null
                if (message.mediaPreviewRestricted || message.mediaKind !in VISUAL_MEDIA_KINDS) {
                    completed = true
                    return@withTimeoutOrNull null
                }
                val file = mediaThumbFile(chatId, messageId, message.mediaKind) ?: return@withTimeoutOrNull null
                if ((chatId to messageId) in restrictedMedia) return@withTimeoutOrNull null
                completed = true
                file
            }
        } finally {
            if (!completed) mediaLookups.remove(chatId to messageId)
        }
    }

    private suspend fun presentQuietEnrichment(
        payload: PushPayload,
        decision: org.monogram.core.common.push.NotificationDecision,
        folderId: Int?,
        timing: NotificationTiming,
        chatId: Long,
        messageId: Int,
        avatar: java.io.File?,
        picture: java.io.File?,
        mode: org.monogram.core.common.push.PeerNotificationMode?,
        badge: org.monogram.core.common.push.BadgeSettings,
        phase: String,
    ) {
        val signature = messageId to (avatar?.absolutePath to picture?.absolutePath)
        if (enrichedVisuals.size > 256) enrichedVisuals.clear()
        if (enrichedVisuals.put(chatId, signature) == signature) return
        withUnreadPayload(payload) { account ->
            NotificationPresenter.show(
                context,
                payload,
                decision,
                folderId,
                avatar,
                mode,
                badge,
                quiet = true,
                pictureFile = picture,
                accountUserId = account,
                onPosted = if (BuildConfig.DEBUG) ({ timing.mark(phase) }) else null,
            )
        }
    }

    /** Fetch the authoritative media kind and privacy restriction, including for captioned pushes. */
    private suspend fun notificationMediaMessage(
        chatId: Long,
        messageId: Int,
    ): Message? =
        when (
            val result =
                client.getHistoryPage(PeerId(chatId), limit = 1, offsetId = messageId + 1)
        ) {
            is Outcome.Ok -> result.value.firstOrNull { it.id.id == messageId }
            is Outcome.Err -> null
        }

    /** One thumbnail lookup per message, bounded so a redelivered push cannot repeat the fetch. */
    private fun rememberMediaLookup(
        chatId: Long,
        messageId: Int,
    ): Boolean {
        if (mediaLookups.size > 256) mediaLookups.clear()
        return mediaLookups.add(chatId to messageId)
    }

    /**
     * Thumbnail for a media push, so the shade shows the picture instead of only "sent a photo".
     * Bounded by a 2 MiB file cap and cached per message in the app cache dir.
     */
    private suspend fun mediaThumbFile(
        chatId: Long,
        messageId: Int,
        mediaKind: String?,
    ): java.io.File? {
        if (chatId == 0L || messageId <= 0) return null
        val key = "notification:$chatId:$messageId:thumb"
        val peer = PeerId(chatId)
        // Notification previews must remain attributed to their chat, including GIFs.
        val cacheKind = mediaKind.takeUnless { it == "gif" }

        suspend fun download() =
            mediaRepository.ensureIndexedMedia(
                peerId = peer,
                messageId = messageId,
                cacheKey = key,
                thumb = true,
                mediaKind = cacheKind,
            )

        var result = download()
        if (result is Outcome.Err) {
            delay(750)
            result = download()
        }
        val file =
            when (result) {
                is Outcome.Ok -> {
                    result.value
                }

                is Outcome.Err -> {
                    val inline = client.peekMessageInlineThumb(peer, messageId)
                    if (inline == null || inline.isEmpty() || inline.size > 2 * 1024 * 1024) return null
                    mediaRepository.cacheThumbnail(key, inline, chatId, cacheKind) ?: return null
                }
            }
        if (!file.isFile || file.length() <= 0L || file.length() > 2L * 1024 * 1024) {
            mediaRepository.removeCachedFile(key)
            return null
        }
        return file
    }

    private fun Folder.matchesPeer(
        peer: PeerId,
        chat: Chat?,
    ): Boolean = (peer in chatIds && peer !in excludeChatIds) || (chat != null && contains(chat))

    private fun scheduleRepeat() {
        repeatJob?.cancel()
        val minutes = store.repeatMinutes
        if (minutes <= 0) return
        repeatJob =
            scope.launch {
                while (true) {
                    delay(minutes * 60_000L)
                    if (appForeground) continue
                    val chatId = store.lastShownChatId
                    if (chatId == 0L) continue
                    val payload = lastPayload?.takeIf { it.chatId == chatId } ?: continue
                    val peer = PeerId(chatId)
                    val chat = knownChat(chatId) ?: notificationCache?.chat(peer)
                    val mutedFolderIds = store.mutedFolders()
                    val mutedChats =
                        if (folders.any { it.id in mutedFolderIds && it.matchesPeer(peer, chat) }) {
                            setOf(chatId)
                        } else {
                            emptySet()
                        }
                    val decision =
                        decideNotification(
                            payload.copy(mention = false),
                            policy(mutedChats, chat, payload),
                            (System.currentTimeMillis() / 1000L).toInt(),
                            false,
                        )
                    if (!decision.show || !decision.sound) continue
                    // Re-alerts the collapsed chat batch; stops when it left the shade.
                    if (!NotificationPresenter.orderedForChat(chatId, accountUserId) { NotificationPresenter.realert(context, chatId, it) }) return@launch
                }
            }
    }

    private fun wakeFetch() {
        if (!shouldSyncOnWake(appForeground)) return
        val generation = wakeGate.tryStart(System.currentTimeMillis()) ?: return
        wakeJob?.cancel()
        wakeJob = scope.launch { runWake(generation) }
    }

    private suspend fun wakeFetchAndJoin() {
        if (!shouldSyncOnWake(appForeground)) return
        val generation = wakeGate.tryStart(System.currentTimeMillis()) ?: return
        wakeJob?.cancel()
        runWake(generation)
    }

    private suspend fun runWake(generation: Int) {
        if (!wakeGate.isCurrent(generation)) return
        when (val connected = client.connect()) {
            is Outcome.Err -> {
                AppLog.warn("push", "wake connect failed")
            }

            is Outcome.Ok -> {
                if (!wakeGate.isCurrent(generation)) return
                client.requestUpdatesCatchUp()
                if (!shouldRefreshDialogsOnWake(chatPhotos.size)) return
                when (val result = client.getChats()) {
                    is Outcome.Ok -> rememberChatPhotos(result.value)
                    is Outcome.Err -> Unit
                }
            }
        }
    }

    private fun policy(
        mutedFolderChats: Set<Long>,
        chat: Chat?,
        payload: PushPayload,
    ): org.monogram.core.common.push.NotificationPolicyState {
        val defaults = store.notifyDefaults ?: NotifyDefaults(users, chats, broadcasts)
        val rows = store.notifyExceptions ?: exceptions
        val peer = payload.chatId
        val topic = payload.topicId
        val peerSettings =
            peer
                ?.takeIf { it != 0L }
                ?.let { id ->
                    rows
                        .lastOrNull { it.chatId.value == id && it.topicId == null }
                        ?.settings
                        ?.let { mapOf(id to it) }
                }.orEmpty()
        val topicSettings =
            if (peer != null && topic != null) {
                rows
                    .lastOrNull { it.chatId.value == peer && it.topicId == topic }
                    ?.settings
                    ?.let { mapOf((peer to topic) to it) }
                    .orEmpty()
            } else {
                emptyMap()
            }
        return store
            .policy(
                defaults.users,
                defaults.chats,
                defaults.broadcasts,
                peerSettings,
                mutedFolderChats,
            ).copy(
                topicExceptions = topicSettings,
                peerKinds = chat?.let { mapOf(it.id.value to notificationPeerKind(it)) }.orEmpty(),
            )
    }

    private fun dismissVisibleChat(chatId: Long) {
        val topicId = openTopicId
        val account = accountUserId
        val badge = store.badgeSettings()
        val bubbles = store.bubblesEnabled
        if (topicId == null && knownChat(chatId)?.isForum == true) return
        NotificationPresenter.enqueueForChat(chatId, account) {
            if (topicId != null) {
                val remaining = NotificationPresenter.dropMessages(context, chatId, emptySet(), Int.MAX_VALUE, badge, topicId, accountUserId = account)
                if (!remaining) clearTrackedNotification(chatId)
            } else if (!NotificationPresenter.suppressVisibleBubble(context, chatId, bubbles, account)) {
                NotificationPresenter.cancel(context, chatId, badge, account)
                clearTrackedNotification(chatId)
                if (store.lastShownChatId == chatId) store.lastShownChatId = 0L
            }
        }
    }

    private fun updateNotificationFolders(updated: List<Folder>) {
        if (folders == updated) return
        NotificationChannels.ensure(context, updated)
        folders = updated
    }

    suspend fun refreshNotifySettings() {
        val account = accountUserId
        val loaded = notifySettingsMutex.withLock {
            val (userResult, chatResult, broadcastResult, exceptionResult, folderResult) = coroutineScope {
                val userCall = async { client.getNotifySettings("users") }
                val chatCall = async { client.getNotifySettings("chats") }
                val broadcastCall = async { client.getNotifySettings("broadcasts") }
                val exceptionCall = async { client.getNotifyExceptions() }
                val folderCall = async { client.getFolders() }
                NotifySettingsSnapshot(
                    userCall.await(),
                    chatCall.await(),
                    broadcastCall.await(),
                    exceptionCall.await(),
                    folderCall.await(),
                )
            }
            users = (userResult as? Outcome.Ok)?.value ?: users
            chats = (chatResult as? Outcome.Ok)?.value ?: chats
            broadcasts = (broadcastResult as? Outcome.Ok)?.value ?: broadcasts
            // Shared with the chat list so both agree offline; see NotificationLocalStore.
            if (userResult is Outcome.Ok && chatResult is Outcome.Ok && broadcastResult is Outcome.Ok) {
                store.notifyDefaults =
                    NotifyDefaults(users = users, chats = chats, broadcasts = broadcasts)
            }
            if (exceptionResult is Outcome.Ok) {
                exceptions = exceptionResult.value
                store.notifyExceptions = exceptions
            }
            if (folderResult is Outcome.Ok) updateNotificationFolders(folderResult.value)
            notifySettingsLoaded =
                userResult is Outcome.Ok && chatResult is Outcome.Ok && broadcastResult is Outcome.Ok && exceptionResult is Outcome.Ok &&
                folderResult is Outcome.Ok
            AppLog.api(
                "notify",
                "settings loaded folders=${folders.size} exceptions=${exceptions.size} mutedFolders=${store.mutedFolders().size}",
            )
            notifySettingsLoaded
        }
        if (loaded && account > 0L && account == accountUserId) recoveryRequests.trySend(Unit)
    }
}

internal suspend fun awaitNotificationVisuals(
    avatar: Deferred<java.io.File?>?,
    thumbnail: Deferred<java.io.File?>?,
    post: suspend (java.io.File?, java.io.File?) -> Unit,
) {
    if (avatar == null && thumbnail == null) return
    val (avatarFirst, first) = select<Pair<Boolean, java.io.File?>> {
        avatar?.onAwait { true to it }
        thumbnail?.onAwait { false to it }
    }
    val other = if (avatarFirst) thumbnail else avatar
    val second = if (first == null) other?.await() else withTimeoutOrNull(ENRICHMENT_COALESCE_MS) { other?.await() }
    if (first != null || second != null) {
        if (avatarFirst) post(first, second) else post(second, first)
    }
    if (other != null && second == null) {
        val late = other.await()
        if (late != null) {
            if (avatarFirst) post(first, late) else post(late, first)
        }
    }
}

private data class NotifySettingsSnapshot(
    val users: Outcome<NotifySettings>,
    val chats: Outcome<NotifySettings>,
    val broadcasts: Outcome<NotifySettings>,
    val exceptions: Outcome<List<NotifyException>>,
    val folders: Outcome<List<Folder>>,
)

internal class KnownChatCache(
    private val maxEntries: Int = MAX_KNOWN_CHATS,
) {
    private val entries = object : LinkedHashMap<Long, Chat>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Chat>): Boolean =
            size > maxEntries
    }

    @Synchronized
    fun get(chatId: Long): Chat? = entries[chatId]

    @Synchronized
    fun size(): Int = entries.size

    @Synchronized
    fun clear() = entries.clear()

    @Synchronized
    fun putAllAndPhotoKeys(chats: List<Chat>): Map<Long, String> {
        chats.forEach { chat -> entries[chat.id.value] = chat }
        return entries.values
            .mapNotNull { chat ->
                chat.photoCacheKey?.takeIf { it.isNotBlank() }?.let { chat.id.value to it }
            }.toMap()
    }
}

internal fun simulatedPushPayload(locKey: String): PushPayload {
    val key = locKey.ifBlank { "WAKE" }
    val args = listOf("Debug", "Test notification")
    val (title, body) = formatLocKey(key, args)
    return PushPayload(
        locKey = key,
        locArgs = args,
        title = title,
        body = body,
        chatId = 1L,
        messageId = 1,
        maxId = null,
        deletedIds = emptyList(),
        mention = false,
        silent = false,
        sound = null,
        attachB64 = null,
        userId = null,
        action = actionFor(key),
        channelKind = channelKindFor(key),
        senderId = 1L,
    )
}

internal fun shouldDispatchNotificationDrop(
    trackedChats: Set<Long>,
    chatId: Long?,
    hasPendingPost: Boolean,
): Boolean =
    if (chatId == null) {
        trackedChats.isNotEmpty()
    } else {
        chatId in trackedChats || hasPendingPost
    }

internal fun explicitlyMutedFolderMember(peer: PeerId, folders: List<Folder>, mutedFolders: Set<Int>): Boolean =
    folders.any { it.id in mutedFolders && peer in it.chatIds && peer !in it.excludeChatIds }

internal fun requiresFolderDialogLookup(
    peer: PeerId,
    folders: List<Folder>,
    mutedFolders: Set<Int>,
): Boolean =
    mutedFolders.isNotEmpty() &&
        !explicitlyMutedFolderMember(peer, folders, mutedFolders) &&
        folders.any { folder ->
            folder.id in mutedFolders &&
                peer !in folder.excludeChatIds &&
                (
                    folder.id == ARCHIVE_FOLDER_ID ||
                        folder.includeContacts ||
                        folder.includeNonContacts ||
                        folder.includeGroups ||
                        folder.includeChannels ||
                        folder.includeBots
                )
        }
