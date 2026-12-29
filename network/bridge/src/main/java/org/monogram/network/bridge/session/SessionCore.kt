package org.monogram.network.bridge.session

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.monogram.core.common.AppLog
import org.monogram.core.common.DebugStatKind
import org.monogram.core.common.DebugStats
import org.monogram.core.common.Outcome
import org.monogram.core.common.PerfLog
import org.monogram.core.common.TelegramCredentials
import org.monogram.core.common.perfOp
import org.monogram.core.common.telegram.TelegramError
import org.monogram.core.common.telegram.retryShortFlood
import org.monogram.core.models.AuthSession
import org.monogram.core.models.AuthState
import org.monogram.core.models.DeviceSession
import org.monogram.core.models.PasskeyCredential
import org.monogram.core.models.PasskeyLoginOptions
import org.monogram.core.models.PeerId
import org.monogram.core.models.QrLogin
import org.monogram.mtproto.MtprotoNative
import org.monogram.network.bridge.ClientInitInfo
import org.monogram.network.bridge.ConnectionStatus
import org.monogram.network.bridge.DurableUpdateSink
import org.monogram.network.bridge.MtprotoTransportMode
import org.monogram.network.bridge.MtprotoUpdate
import org.monogram.network.bridge.ProxyConfig
import org.monogram.network.bridge.updates.UpdateWakeSignal
import org.monogram.network.bridge.updates.UpdateWakeSignal.Trigger
import uniffi.monogram_mtproto.FolderDto
import uniffi.monogram_mtproto.MtprotoException
import uniffi.monogram_mtproto.QrLoginDto
import uniffi.monogram_mtproto.UpdateEventDto
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.io.encoding.Base64

internal class SessionCore(
    internal val credentials: TelegramCredentials,
    internal val sessionPath: String,
    internal val native: MtprotoNative,
    internal val historyTimeoutMs: Long,
    internal val nativeDispatcher: CoroutineDispatcher,
    internal val refreshDcSidecar: (String) -> Unit,
    internal val clock: MonotonicClock = NanoTimeClock,
    internal val initConnection: ClientInitInfo? = null,
    internal val providerAccountId: Long? = null,
) : SessionOps {
    override suspend fun passkeysEnabled(): Outcome<Boolean> {
        when (val result = ensureConnected()) {
            is Outcome.Err -> return result
            is Outcome.Ok -> Unit
        }
        return rpc("passkeysEnabled failed") { native.passkeysEnabled(it) }
    }

    override suspend fun initPasskeyLogin(): Outcome<PasskeyLoginOptions> {
        sessionDead = false
        when (val result = connect()) {
            is Outcome.Err -> return result
            is Outcome.Ok -> Unit
        }
        return rpc("initPasskeyLogin failed") { handle ->
            native.initPasskeyLogin(handle).let {
                PasskeyLoginOptions(it.options, it.dcId, it.authKeyId)
            }
        }
    }

    override suspend fun finishPasskeyLogin(
        options: PasskeyLoginOptions,
        credential: PasskeyCredential,
    ): Outcome<AuthState> = try {
        Outcome.Ok(
            onNative { handle ->
                val result = native.finishPasskeyLogin(
                    handle,
                    credential.toNative(),
                    options.dcId,
                    options.authKeyId,
                )
                maybeStartUpdates(handle)
                AuthState.Authorized(AuthSession(PeerId(result.userId), result.dcId))
            },
        )
    } catch (_: MtprotoException.PasswordRequired) {
        Outcome.Ok(AuthState.AwaitingPassword)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        fail(e, "finishPasskeyLogin failed", degradeHome = false)
    }

    override suspend fun initPasskeyRegistration(): Outcome<String> {
        when (val result = ensureConnected()) {
            is Outcome.Err -> return result
            is Outcome.Ok -> Unit
        }
        return rpc("initPasskeyRegistration failed") { native.initPasskeyRegistration(it) }
    }

    override suspend fun registerPasskey(credential: PasskeyCredential): Outcome<org.monogram.core.models.Passkey> {
        when (val result = ensureConnected()) {
            is Outcome.Err -> return result
            is Outcome.Ok -> Unit
        }
        return rpcWrite("registerPasskey failed") {
            native.registerPasskey(
                it,
                credential.toNative(),
            ).toModel()
        }
    }

    override suspend fun getPasskeys(): Outcome<List<org.monogram.core.models.Passkey>> {
        when (val result = ensureConnected()) {
            is Outcome.Err -> return result
            is Outcome.Ok -> Unit
        }
        return rpc("getPasskeys failed") { native.getPasskeys(it).map { key -> key.toModel() } }
    }

    override suspend fun deletePasskey(id: String): Outcome<Boolean> {
        when (val result = ensureConnected()) {
            is Outcome.Err -> return result
            is Outcome.Ok -> Unit
        }
        return rpcWrite("deletePasskey failed") { native.deletePasskey(it, id) }
    }

    override suspend fun exportLoginToken(): Outcome<QrLogin> {
        sessionDead = false
        when (val connected = connect()) {
            is Outcome.Err -> return if (
                connected.telegramError.type == "SESSION_PASSWORD_NEEDED"
            ) {
                Outcome.Ok(QrLogin.AwaitingPassword)
            } else {
                connected
            }
            is Outcome.Ok -> Unit
        }
        return try {
            Outcome.Ok(
                onNative { handle ->
                    when (val result = native.exportLoginToken(handle)) {
                        is QrLoginDto.Token -> {
                            QrLogin.Code(
                                "tg://login?token=" + Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)
                                    .encode(result.token),
                                result.expires,
                            )
                        }

                        is QrLoginDto.Authorized -> {
                            maybeStartUpdates(handle)
                            QrLogin.Authorized(
                                AuthSession(PeerId(result.session.userId), result.session.dcId),
                            )
                        }
                    }
                },
            )
        } catch (_: MtprotoException.PasswordRequired) {
            Outcome.Ok(QrLogin.AwaitingPassword)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (TelegramError.parse(failureText(e)).type == "SESSION_PASSWORD_NEEDED") {
                Outcome.Ok(QrLogin.AwaitingPassword)
            } else {
                // Pending QR authorization belongs to AuthStore, not the signed-in account.
                fail(e, "auth.exportLoginToken failed", degradeHome = false)
            }
        }
    }

    override suspend fun pollLoginToken(): Outcome<Boolean> = try {
        Outcome.Ok(onNative { handle -> native.pollLoginToken(handle) })
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // Pending QR authorization belongs to AuthStore, not the signed-in account.
        fail(e, "auth.pollLoginToken failed", degradeHome = false)
    }

    override suspend fun getDeviceSessions(): Outcome<List<DeviceSession>> {
        when (val connected = ensureConnected()) {
            is Outcome.Err -> return connected
            is Outcome.Ok -> Unit
        }
        return rpc("getDeviceSessions failed") { handle ->
            native.getDeviceSessions(handle).map { it.toModel() }
        }
    }

    override suspend fun acceptLoginToken(link: String): Outcome<DeviceSession> {
        val token = decodeLoginToken(link) ?: return Outcome.Err("AUTH_TOKEN_INVALID")
        when (val connected = ensureConnected()) {
            is Outcome.Err -> return connected
            is Outcome.Ok -> Unit
        }
        return rpcWrite("acceptLoginToken failed") { handle ->
            native.acceptLoginToken(handle, token).toModel()
        }
    }

    override suspend fun revokeDeviceSession(hash: Long): Outcome<Unit> {
        when (val connected = ensureConnected()) {
            is Outcome.Err -> return connected
            is Outcome.Ok -> Unit
        }
        return rpcWrite("revokeDeviceSession failed") { handle ->
            native.revokeDeviceSession(
                handle,
                hash,
            )
        }
    }

    @Volatile
    internal var handle: Long = 0L

    /** Native bootstrap (including TXT config) is valid for this handle. */
    @Volatile
    internal var connectedHandle: Long = 0L

    @Volatile
    private var proxyState: ProxyConnectionStatus = ProxyConnectionStatus.Disabled

    @Volatile
    internal var updatesStartedHandle: Long = 0L
        private set

    @Volatile
    internal var updatesStartRetryHandle: Long = 0L
        private set
    private val updatesStartMutex = Mutex()
    internal val connectMutex = Mutex()

    private data class BindRejection(
        val handle: Long,
        val atMs: Long,
        val error: Outcome.Err,
    )

    @Volatile
    private var bindRejection: BindRejection? = null

    private val dialogRetryAtMs = AtomicLong(Long.MIN_VALUE)
    private val folderRetryAtMs = AtomicLong(Long.MIN_VALUE)
    private val historyRetryAtMs = AtomicLong(Long.MIN_VALUE)
    private val dialogReadMutex = Mutex()
    private val folderReadMutex = Mutex()

    private data class FolderSnapshot(
        val handle: Long,
        val generation: Long,
        val expiresAt: Long,
        val folders: List<FolderDto>,
    )

    private val folderSnapshotLock = Any()
    private var folderSnapshot: FolderSnapshot? = null

    /** Bumped when an update invalidates the corresponding cached snapshot. */
    internal val dialogSnapshotGeneration = AtomicLong()
    internal val folderSnapshotGeneration = AtomicLong()
    internal val notifySettingsGeneration = AtomicLong()
    internal val notifyExceptionsGeneration = AtomicLong()

    internal data class ProfileVersion(
        val global: Long,
        val peer: Long,
    )

    private val globalProfileGeneration = AtomicLong()
    internal val profileInvalidationGeneration = AtomicLong()
    private val peerProfileGenerations = ConcurrentHashMap<Long, AtomicLong>()

    internal fun peerProfileGeneration(peerId: Long): Long =
        peerProfileGenerations[peerId]?.get() ?: 0L

    internal fun profileVersion(peerId: Long): ProfileVersion =
        ProfileVersion(globalProfileGeneration.get(), peerProfileGeneration(peerId))

    internal fun invalidateProfile(peerId: Long) {
        peerProfileGenerations.computeIfAbsent(peerId) { AtomicLong() }.incrementAndGet()
        profileInvalidationGeneration.incrementAndGet()
    }

    internal fun invalidateProfiles() {
        globalProfileGeneration.incrementAndGet()
    }

    private val inflightMutex = Mutex()

    private class SharedRead(
        val deferred: Deferred<*>,
        val historyPriority: HistoryReadPriority?,
        var consumers: Int = 0,
    )

    private data class ReadKey(
        val generation: Long,
        val operation: String,
        val historyRevision: Long? = null,
    )

    private data class PreparedHistory(
        val key: ReadKey,
        val read: SharedRead,
        val gestureRevision: Long,
        var readyAtMs: Long? = null,
    )

    private var handleGeneration = 0L
    private var historyRevision = 0L
    private var historyGestureRevision = 0L
    private val inflight = HashMap<ReadKey, SharedRead>()
    private var preparedHistory: PreparedHistory? = null

    internal fun invalidatePreparedHistory() {
        synchronized(handleLock) { historyRevision++ }
    }

    internal fun discardPreparedDialogHistory() {
        synchronized(handleLock) { historyGestureRevision++ }
    }

    @Volatile
    internal var sessionDead: Boolean = false

    @Volatile
    internal var closed: Boolean = false

    internal fun isAuthFallback(fallback: String): Boolean = fallback.startsWith("auth.")

    internal fun deadSessionError(): Outcome.Err {
        val telegram = TelegramError.sessionInvalidated()
        return Outcome.Err(telegram.message, telegram = telegram)
    }

    /** Covers handle create/destroy only. Never held across a native RPC. */
    internal val handleLock = Any()
    internal val userRpcs = AtomicInteger(0)
    internal val idleWorkSkipped = AtomicBoolean(false)

    /** Set by [hibernate] while requests are in flight; applied on the last completion. */
    @Volatile
    internal var hibernatePending = false

    @Volatile
    internal var dialogForeground: Boolean = false
    private var visibleDialogId: Long? = null
    private var visibleDialogRevision = 0L
    internal val scope = CoroutineScope(SupervisorJob() + nativeDispatcher)
    internal val sessionLostFlow = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    internal val localUpdates = MutableSharedFlow<MtprotoUpdate>(extraBufferCapacity = 8)

    @Volatile
    internal var durableSink: DurableUpdateSink? = null

    internal val replayPending = AtomicBoolean(true)
    internal val syncState = MutableStateFlow(MtprotoUpdate.SyncState(false))
    internal val connectionStatus = MutableStateFlow(ConnectionStatus.Idle)
    private var recoveringDifference = false

    internal fun publishDifferenceRecovery(
        expectedHandle: Long,
        recovering: Boolean,
    ) {
        synchronized(handleLock) {
            if (isCurrentHandle(expectedHandle) && !sessionDead) {
                recoveringDifference = recovering
                if (connectionStatus.value == ConnectionStatus.Connected || connectionStatus.value == ConnectionStatus.Updating) {
                    connectionStatus.value = connectedStatus()
                }
            }
        }
    }

    internal fun publishUpdatesDisconnected(expectedHandle: Long) {
        synchronized(handleLock) {
            if (isCurrentHandle(expectedHandle) && !sessionDead && connectedHandle == 0L) {
                connectionStatus.value = connectingStatus()
            }
        }
    }

    private fun connectedStatus() =
        if (recoveringDifference) ConnectionStatus.Updating else ConnectionStatus.Connected

    private fun connectingStatus() =
        if (nativeProxyConfigured()) ConnectionStatus.ConnectingToProxy else ConnectionStatus.Connecting

    internal fun publishSyncState(
        expectedHandle: Long,
        syncing: Boolean,
    ) {
        synchronized(handleLock) {
            if (!closed && !sessionDead && handle == expectedHandle) {
                syncState.value = MtprotoUpdate.SyncState(syncing)
            }
        }
    }

    @Volatile
    internal var updatesForeground = true
        private set

    @Volatile
    private var updatesPushExpiresAtMs: Long? = null
    internal val updatesCatchUpRequested = AtomicBoolean()

    override fun setUpdatesForeground(foreground: Boolean) {
        if (updatesForeground == foreground) return
        updatesForeground = foreground
        if (foreground && remainingUpdatesPushRegistrationMs() > 0L) updatesCatchUpRequested.set(
            true
        )
        updatesWake.offer(Trigger.FOREGROUND_CHANGED)
    }

    override fun wakeUpdates() {
        updatesWake.offer(Trigger.EXPLICIT_WAKE)
    }

    override fun requestUpdatesCatchUp() {
        updatesCatchUpRequested.set(true)
        updatesWake.offer(Trigger.CATCH_UP_REQUESTED)
    }

    override fun setUpdatesPushRegistration(validForMs: Long) {
        updatesPushExpiresAtMs = validForMs.takeIf { it > 0 }?.let { clock.elapsedMs() + it }
        updatesWake.offer(Trigger.PUSH_REGISTRATION_SET)
    }

    internal fun remainingUpdatesPushRegistrationMs(): Long =
        updatesPushExpiresAtMs?.let { (it - clock.elapsedMs()).coerceAtLeast(0L) } ?: 0L

    internal val updatesWake = UpdateWakeSignal()
    internal val updatesEvents = MutableSharedFlow<MtprotoUpdate>(
        extraBufferCapacity = 64,
    )

    init {
        PerfLog.installNative(
            setEnabled = { enabled -> runCatching { native.perfSetEnabled(enabled) } },
            snapshot = { runCatching { native.perfSnapshot(true) }.getOrDefault("{}") },
        )
    }

    internal fun activeHandleOrZero(): Long = synchronized(handleLock) {
        if (closed) 0L else handle
    }

    internal fun isCurrentHandle(activeHandle: Long): Boolean = synchronized(handleLock) {
        !closed && activeHandle != 0L && handle == activeHandle
    }

    /** Captures the client generation before the blocking native request starts. */
    internal suspend fun <T> onNative(block: suspend (Long) -> T): T =
        onNativeClass(DispatchClass.INTERACTIVE_READ, block = block)

    /** Media/file work: interactive priority on the media lanes. */
    internal suspend fun <T> onNativeMedia(block: suspend (Long) -> T): T =
        onNativeClass(DispatchClass.INTERACTIVE_MEDIA, block = block)

    internal suspend fun <T> onNativeClass(
        dispatchClass: Int,
        awaitWorkerOnCancellation: Boolean = false,
        block: suspend (Long) -> T,
    ): T = nativeRequest(native, nativeDispatcher, dispatchClass, awaitWorkerOnCancellation) {
        val activeHandle = synchronized(handleLock) {
            ensureHandleLocked()
            handle
        }
        userRpcs.incrementAndGet()
        try {
            block(activeHandle)
        } finally {
            if (userRpcs.decrementAndGet() == 0) {
                if (hibernatePending) {
                    hibernatePending = false
                    resetHandle()
                }
                if (idleWorkSkipped.compareAndSet(true, false)) {
                    updatesWake.offer(Trigger.IDLE_WORK_UNBLOCKED)
                }
            }
        }
    }

    /** Skip idle work (media/folders) while a user-facing RPC is in flight. */
    internal suspend fun <T> onNativeIfFree(block: (Long) -> T): T? =
        onNativeIfFreeClass(DispatchClass.BACKGROUND_READ, block)

    internal suspend fun <T> onNativeIfFreeClass(
        dispatchClass: Int,
        block: (Long) -> T,
    ): T? = nativeRequest(native, nativeDispatcher, dispatchClass) {
        val activeHandle = synchronized(handleLock) {
            check(!closed) { "MTProto client is closed" }
            handle
        }
        if (activeHandle == 0L) return@nativeRequest null
        if (userRpcs.get() > 0) {
            idleWorkSkipped.set(true)
            if (userRpcs.get() == 0 && idleWorkSkipped.compareAndSet(true, false)) {
                updatesWake.offer(Trigger.IDLE_WORK_UNBLOCKED)
            }
            return@nativeRequest null
        }
        block(activeHandle)
    }

    internal suspend fun readFolders(idleHandle: Long? = null): List<FolderDto>? {
        val generation = folderSnapshotGeneration.get()
        return coalesce("getFolders:$generation") {
            while (true) {
                val remaining = folderRetryDelayMs()
                if (remaining == 0L) break
                delay(remaining)
            }
            if (idleHandle == null) {
                onNativeClass(DispatchClass.BACKGROUND_READ) { handle ->
                    folderReadMutex.withLock { fetchFolders(handle, generation) }
                }
            } else {
                onNativeIfFree { handle ->
                    if (handle != idleHandle || connectedHandle != handle || sessionDead || !folderReadMutex.tryLock()) {
                        return@onNativeIfFree null
                    }
                    try {
                        fetchFolders(handle, generation)
                    } finally {
                        folderReadMutex.unlock()
                    }
                }
            }
        }
    }

    private fun folderRetryDelayMs(): Long {
        val now = clock.elapsedMs()
        val deadline = folderRetryAtMs.get()
        return if (deadline > now) deadline - now else 0L
    }

    // Keep admission on the worker: a cancelled coroutine can finish before native I/O returns.
    private fun fetchFolders(
        handle: Long,
        generation: Long,
    ): List<FolderDto>? {
        if (generation != folderSnapshotGeneration.get() || folderRetryDelayMs() > 0L) return null
        synchronized(folderSnapshotLock) {
            folderSnapshot?.let { cached ->
                if (cached.handle == handle && cached.generation == generation && clock.elapsedMs() < cached.expiresAt) {
                    return cached.folders
                }
            }
        }
        return try {
            val folders = native.getFolders(handle)
            synchronized(folderSnapshotLock) {
                if (generation == folderSnapshotGeneration.get() && isCurrentHandle(handle)) {
                    folderSnapshot =
                        FolderSnapshot(handle, generation, clock.elapsedMs() + 30_000L, folders)
                    folders
                } else {
                    null
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val error = TelegramError.parse(failureText(e))
            if (error.kind == TelegramError.Kind.Flood) {
                val seconds = error.retryAfterSeconds ?: 3
                folderRetryAtMs.set(clock.elapsedMs() + seconds * 1_000L)
            }
            throw e
        }
    }

    internal fun invalidateFolders() = synchronized(folderSnapshotLock) {
        folderSnapshotGeneration.incrementAndGet()
        folderSnapshot = null
    }

    internal fun applyFolderUpdate(
        handle: Long,
        event: UpdateEventDto,
    ): List<FolderDto>? = synchronized(folderSnapshotLock) {
        val previousGeneration = folderSnapshotGeneration.getAndIncrement()
        val cached = folderSnapshot
        folderSnapshot = null
        if (!isCurrentHandle(handle) || cached == null || cached.handle != handle || cached.generation != previousGeneration || clock.elapsedMs() >= cached.expiresAt) {
            return@synchronized null
        }
        val folders = when (event) {
            is UpdateEventDto.FolderChanged -> {
                val folder = event.folder
                if (event.id <= 0 || (folder != null && folder.id != event.id)) return@synchronized null
                val result = cached.folders.toMutableList()
                val index = result.indexOfFirst { it.id == event.id }
                if (folder == null) {
                    result.removeAll { it.id == event.id }
                } else if (index < 0) {
                    result.add(folder)
                } else {
                    result[index] = folder
                }
                result
            }

            is UpdateEventDto.FolderOrderChanged -> {
                val byId = cached.folders.associateBy { it.id }
                if (event.order.size != byId.size || event.order.toSet() != byId.keys) return@synchronized null
                event.order.map { byId.getValue(it) }
            }

            else -> {
                return@synchronized null
            }
        }
        folderSnapshot = cached.copy(generation = previousGeneration + 1, folders = folders)
        folders
    }

    internal suspend fun <T> readDialogs(
        idle: Boolean = false,
        background: Boolean = false,
        block: (Long) -> T,
    ): T? {
        // The worker must hold admission until native returns, even if its waiter cancels.
        fun fetch(handle: Long): T? =
            if (dialogRetryDelayMs() > 0L) null else trackFlood(dialogRetryAtMs) { block(handle) }

        return if (idle) {
            // Foreground joiners must not inherit background queue priority.
            onNativeIfFreeClass(DispatchClass.INTERACTIVE_READ) { handle ->
                if (!dialogReadMutex.tryLock()) return@onNativeIfFreeClass null
                try {
                    fetch(handle)
                } finally {
                    dialogReadMutex.unlock()
                }
            }
        } else {
            val dispatch =
                if (background) DispatchClass.BACKGROUND_READ else DispatchClass.INTERACTIVE_READ
            onNativeClass(dispatch) { handle -> dialogReadMutex.withLock { fetch(handle) } }
        }
    }

    internal fun dialogRetryDelayMs(): Long = retryDelayMs(dialogRetryAtMs)

    private fun retryDelayMs(retryAtMs: AtomicLong): Long {
        val now = clock.elapsedMs()
        return retryAtMs.get().let { if (it > now) it - now else 0L }
    }

    // Record on the native worker: cancellation can discard its result before it reaches the waiter.
    private fun <T> trackFlood(
        retryAtMs: AtomicLong,
        block: () -> T,
    ): T = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        TelegramError.parse(failureText(e)).retryAfterSeconds?.let { seconds ->
            val deadline = clock.elapsedMs() + seconds * 1_000L
            retryAtMs.accumulateAndGet(deadline, ::maxOf)
        }
        throw e
    }

    private fun failureText(e: Exception): String = when (e) {
        is MtprotoException.Message -> e.v1
        is MtprotoException.RegistrationRequired -> "PHONE_NUMBER_UNOCCUPIED"
        is MtprotoException.PasswordRequired -> "SESSION_PASSWORD_NEEDED"
        else -> e.message
    }?.removePrefix("v1=")?.trim().orEmpty()

    internal fun fail(
        e: Exception,
        fallback: String,
        degradeHome: Boolean = true,
    ): Outcome.Err {
        val nativeText = failureText(e)
        val raw = connectErrorText(nativeText)
        val bindingRejected = fallback == "connect failed" && raw == TEMP_BIND_REJECTION
        val errorText = if (bindingRejected) raw.removePrefix("temp bind ") else raw
        val parsed = TelegramError.parse(errorText.ifBlank { fallback }, fallback)
        val diagnostic = TelegramError.Diagnostic(
            stage = when {
                fallback == "connect failed" -> TelegramError.Stage.Connection
                parsed.isRpcError -> TelegramError.Stage.Rpc
                parsed.kind == TelegramError.Kind.Network -> TelegramError.Stage.Transport
                else -> TelegramError.Stage.Local
            },
            operation = if (bindingRejected) "auth.bindTempAuthKey" else diagnosticOperation(fallback),
            occurredAtMillis = System.currentTimeMillis(),
            nativeStage = nativeConnectStage(nativeText),
        )
        val telegram = parsed.copy(diagnostic = diagnostic)
        if (telegram.type == "FOLDER_ID_INVALID") {
            AppLog.api(fallback, nativeFailureLogLine(telegram, raw))
        } else {
            AppLog.warn(fallback, nativeFailureLogLine(telegram, raw))
        }
        DebugStats.record(
            kind = DebugStatKind.ERROR,
            op = fallback.removeSuffix(" failed"),
            durationMs = 0L,
            result = "err",
            errorKind = telegram.kind.name,
        )
        if (degradeHome) {
            if (telegram.kind == TelegramError.Kind.Network ||
                (telegram.kind == TelegramError.Kind.Internal && (!telegram.isRpcError || telegram.requiresAuthRestart))
            ) {
                connectedHandle = 0L
            }
            if (telegram.requiresReauth) {
                markSessionDegraded(telegram, raw)
            }
        }
        return Outcome.Err(telegram.message, e, telegram)
    }

    internal fun markSessionDegraded(
        telegram: TelegramError,
        raw: String = "",
    ) {
        synchronized(handleLock) {
            if (sessionDead) return
            sessionDead = true
            recoveringDifference = false
            syncState.value = MtprotoUpdate.SyncState(false)
            connectionStatus.value = ConnectionStatus.Idle
        }
        AppLog.warn("session", "degraded ${nativeFailureLogLine(telegram, raw)}")
        updatesWake.offer(Trigger.SESSION_DEGRADED)
        sessionLostFlow.tryEmit(Unit)
    }

    internal suspend fun <T> rpc(
        fallback: String,
        awaitWorkerOnCancellation: Boolean = false,
        block: suspend (Long) -> T,
    ): Outcome<T> = rpc(
        fallback,
        DispatchClass.INTERACTIVE_READ,
        degradeHome = true,
        awaitWorkerOnCancellation,
        block
    )

    internal suspend fun <T> rpcSoft(
        fallback: String,
        block: suspend (Long) -> T,
    ): Outcome<T> =
        rpc(fallback, DispatchClass.INTERACTIVE_READ, degradeHome = false, block = block)

    internal suspend fun <T> rpcBackground(
        fallback: String,
        block: suspend (Long) -> T,
    ): Outcome<T> = rpc(fallback, DispatchClass.BACKGROUND_READ, degradeHome = true, block = block)

    internal suspend fun <T> coalesceHistory(
        key: String,
        fallback: String,
        background: Boolean = false,
        initialCursor: Boolean = false,
        consumeInitial: Boolean = false,
        block: (Long) -> T,
    ): Outcome<T> = coalesce(
        key,
        historyBackground = background,
        initialCursor = initialCursor,
        consumeInitial = consumeInitial
    ) {
        val dispatchClass =
            if (background) DispatchClass.BACKGROUND_READ else DispatchClass.INTERACTIVE_READ
        val result = rpc(fallback, dispatchClass, degradeHome = true) { handle ->
            val remainingMs = retryDelayMs(historyRetryAtMs)
            if (remainingMs > 0L) {
                val seconds = (remainingMs + 999L) / 1_000L
                val error = TelegramError.parse("FLOOD_WAIT_$seconds")
                // A local denial must not enter the short server flood retry loop.
                Outcome.Err(error.message, telegram = error)
            } else {
                Outcome.Ok(trackFlood(historyRetryAtMs) { block(handle) })
            }
        }
        when (result) {
            is Outcome.Ok -> result.value
            is Outcome.Err -> result
        }
    }

    internal suspend fun <T> rpcWrite(
        fallback: String,
        block: suspend (Long) -> T,
    ): Outcome<T> =
        rpc(fallback, DispatchClass.INTERACTIVE_WRITE, degradeHome = true, block = block)

    internal suspend fun <T> coalesce(
        key: String,
        block: suspend () -> T,
    ): T = coalesce(key, historyBackground = null, block = block)

    internal suspend fun <T> coalesce(
        key: String,
        background: Boolean,
        block: suspend () -> T,
    ): T = coalesce(key, historyBackground = background, block = block)

    /** One shared operation per key while identical reads overlap. */
    private suspend fun <T> coalesce(
        key: String,
        historyBackground: Boolean?,
        initialCursor: Boolean = false,
        consumeInitial: Boolean = false,
        block: suspend () -> T,
    ): T {
        val caller = currentCoroutineContext()
        val prepareInitial = initialCursor && historyBackground == true
        lateinit var readKey: ReadKey
        var reusePrepared = false
        val shared = inflightMutex.withLock {
            caller.ensureActive()
            val (currentKey, gestureRevision) = synchronized(handleLock) {
                ReadKey(
                    handleGeneration,
                    key,
                    historyRevision.takeIf { initialCursor }) to historyGestureRevision
            }
            readKey = currentKey
            val prepared = preparedHistory
            val cancelledPreparation =
                prepared != null && prepared.gestureRevision != gestureRevision
            if (consumeInitial && prepared?.key == readKey) {
                preparedHistory = null
                val readyAt = prepared.readyAtMs
                if (!cancelledPreparation && readyAt != null && clock.elapsedMs() - readyAt in 0 until 750L) {
                    reusePrepared = true
                    prepared.read.consumers++
                    return@withLock prepared.read
                }
            }
            val current =
                inflight[readKey]?.takeUnless { cancelledPreparation && prepared.read === it }
            val completedPreparation =
                consumeInitial && prepared?.key == readKey && prepared.read === current && prepared.readyAtMs == null
            val entry =
                current?.takeIf { !it.deferred.isCompleted || completedPreparation } ?: run {
                    val priority = if (historyBackground == true) HistoryReadPriority() else null
                    val trace = caller[PerfLog.OpTrace] ?: EmptyCoroutineContext
                    SharedRead(
                        scope.async(
                            context = trace + (priority ?: EmptyCoroutineContext),
                            start = CoroutineStart.LAZY,
                        ) { block() },
                        priority,
                    ).also { inflight[readKey] = it }
                }
            reusePrepared = consumeInitial && entry.historyPriority != null
            if (prepareInitial && entry.historyPriority != null && prepared?.read !== entry) {
                preparedHistory = PreparedHistory(readKey, entry, gestureRevision)
            }
            entry.consumers++
            entry
        }
        try {
            if (historyBackground == false) shared.historyPriority?.promote(native)
            @Suppress("UNCHECKED_CAST") val result = (shared.deferred as Deferred<T>).await()
            if (reusePrepared && synchronized(handleLock) {
                    handleGeneration != readKey.generation || historyRevision != readKey.historyRevision
                }) {
                return coalesce(
                    key, historyBackground, initialCursor = initialCursor, block = block
                )
            }
            if (prepareInitial && result is Outcome.Ok<*>) {
                inflightMutex.withLock {
                    caller.ensureActive()
                    preparedHistory?.takeIf { it.read === shared }?.readyAtMs = clock.elapsedMs()
                }
            }
            return result
        } finally {
            withContext(NonCancellable) {
                inflightMutex.withLock {
                    shared.consumers--
                    if (shared.consumers == 0) {
                        if (preparedHistory?.let { it.read === shared && it.readyAtMs == null } == true) {
                            preparedHistory = null
                        }
                        if (inflight[readKey] === shared) inflight.remove(readKey)
                        if (!shared.deferred.isCompleted) shared.deferred.cancel()
                    }
                }
            }
        }
    }

    internal suspend fun <T> rpc(
        fallback: String,
        dispatchClass: Int,
        degradeHome: Boolean,
        awaitWorkerOnCancellation: Boolean = false,
        block: suspend (Long) -> T,
    ): Outcome<T> = rpcResult(fallback, degradeHome) {
        onNativeClass(dispatchClass, awaitWorkerOnCancellation, block)
    }

    internal suspend fun <T> rpcResult(
        fallback: String,
        degradeHome: Boolean = true,
        block: suspend () -> T,
    ): Outcome<T> = retryShortFlood {
        val requestGeneration = synchronized(handleLock) { handleGeneration }
        try {
            perfOp("bridge:${fallback.removeSuffix(" failed")}") {
                Outcome.Ok(block())
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (isStaleHandleFailure(e)) {
                AppLog.api("mtproto", "stale handle; recreating")
                resetHandle(requestGeneration)
                try {
                    perfOp("bridge:${fallback.removeSuffix(" failed")}") {
                        Outcome.Ok(block())
                    }
                } catch (retry: CancellationException) {
                    throw retry
                } catch (retry: Exception) {
                    fail(retry, fallback, degradeHome)
                }
            } else {
                fail(e, fallback, degradeHome)
            }
        }
    }

    /** Skip native.connect (main lock) after a successful connect on this handle. */
    internal suspend fun ensureConnected(): Outcome<Unit> {
        if (sessionDead) {
            AppLog.api("media", "ensureConnected dead")
            return deadSessionError()
        }
        val active = if (closed) 0L else handle
        if (active != 0L && connectedHandle == active) {
            maybeStartUpdates(active)
            return Outcome.Ok(Unit)
        }
        AppLog.api("media", "ensureConnected connect handle=$active connected=$connectedHandle")
        return connect()
    }

    internal fun ensureHandleLocked() {
        check(!closed) { "MTProto client is closed" }
        if (handle == 0L) {
            initConnection?.let { info ->
                native.setInitConnectionInfo(
                    deviceModel = info.deviceModel,
                    systemVersion = info.systemVersion,
                    appVersion = info.appVersion,
                    systemLangCode = info.systemLangCode,
                    langPack = info.langPack,
                    langCode = info.langCode,
                )
            }
            handle = native.createClient(
                apiId = credentials.apiId,
                apiHash = credentials.apiHash,
                sessionPath = sessionPath,
            )
            native.setVisibleUpdateDialog(handle, visibleDialogId)
            updatesWake.offer(Trigger.CLIENT_CREATED)
        }
    }

    internal suspend fun maybeStartUpdates(activeHandle: Long) {
        if (sessionDead || activeHandle == 0L) return
        if (updatesStartedHandle == activeHandle) {
            updatesWake.offer(Trigger.UPDATES_ALREADY_STARTED)
            return
        }
        withContext(nativeDispatcher) {
            updatesStartMutex.withLock {
                if (sessionDead || !isCurrentHandle(activeHandle)) return@withLock
                if (updatesStartedHandle == activeHandle) {
                    updatesWake.offer(Trigger.UPDATES_ALREADY_STARTED)
                    return@withLock
                }
                try {
                    if (native.isAuthorized(activeHandle)) {
                        native.startUpdates(activeHandle)
                        native.updateLazySyncConfig(
                            activeHandle,
                            lazy = true,
                            exceptions = emptyList(),
                        )
                        synchronized(handleLock) {
                            if (isCurrentHandle(activeHandle)) {
                                publishSyncState(activeHandle, true)
                                updatesStartedHandle = activeHandle
                                updatesStartRetryHandle = 0L
                            }
                        }
                        PerfLog.trace("updates", "start", handle = activeHandle)
                        updatesWake.offer(Trigger.UPDATES_START_SUCCEEDED)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val err = fail(e, "startUpdates failed", degradeHome = false)
                    if (err.telegramError.requiresReauth) throw e
                    if (isCurrentHandle(activeHandle) && !sessionDead) {
                        updatesStartRetryHandle = activeHandle
                        updatesWake.offer(Trigger.UPDATES_START_RETRY)
                    }
                }
            }
        }
    }

    override suspend fun setTestDc(enabled: Boolean): Outcome<Unit> =
        rpc("setTestDc failed") { activeHandle ->
            native.setTestDc(activeHandle, enabled)
        }

    override suspend fun usesTestDc(): Outcome<Boolean> = rpc("usesTestDc failed") { activeHandle ->
        native.usesTestDc(activeHandle)
    }

    override suspend fun connect(): Outcome<Unit> {
        if (sessionDead) return deadSessionError()
        val already = if (closed) 0L else handle
        if (already != 0L && connectedHandle == already) {
            maybeStartUpdates(already)
            return Outcome.Ok(Unit)
        }
        connectMutex.withLock {
            if (sessionDead) return deadSessionError()
            val locked = if (closed) 0L else handle
            bindRejection?.takeIf {
                !closed && it.handle == locked && clock.elapsedMs() - it.atMs in 0 until 2_000L
            }?.let { return it.error }
            if (locked != 0L && connectedHandle == locked) {
                maybeStartUpdates(locked)
                return Outcome.Ok(Unit)
            }
            AppLog.api("connect", "start handle=$locked")
            var rejectedBindingHandle = 0L
            val connected =
                rpc("connect failed", awaitWorkerOnCancellation = true) { activeHandle ->
                    val previousStatus = synchronized(handleLock) {
                        connectionStatus.value.also {
                            if (isCurrentHandle(activeHandle) && !sessionDead) {
                                if (nativeProxyConfigured()) {
                                    proxyState = ProxyConnectionStatus.Connecting
                                }
                                connectionStatus.value = connectingStatus()
                            }
                        }
                    }
                    try {
                        if (updatesStartedHandle == activeHandle) {
                            publishSyncState(
                                activeHandle,
                                true,
                            )
                        }
                        connectWithSidecarFallback(activeHandle)
                        synchronized(handleLock) {
                            if (isCurrentHandle(activeHandle) && !sessionDead) {
                                connectedHandle = activeHandle
                                if (nativeProxyConfigured()) {
                                    proxyState = ProxyConnectionStatus.Connected
                                }
                                connectionStatus.value = connectedStatus()
                            }
                        }
                    } catch (e: CancellationException) {
                        synchronized(handleLock) {
                            if (isCurrentHandle(activeHandle) && !sessionDead) {
                                if (nativeProxyConfigured()) {
                                    proxyState = ProxyConnectionStatus.Disconnected
                                }
                                connectionStatus.value = previousStatus
                            }
                        }
                        throw e
                    } catch (e: Exception) {
                        if (connectErrorText(failureText(e)) == TEMP_BIND_REJECTION) {
                            rejectedBindingHandle = activeHandle
                        }
                        synchronized(handleLock) {
                            if (isCurrentHandle(activeHandle)) {
                                connectedHandle = 0L
                                if (nativeProxyConfigured()) proxyState =
                                    ProxyConnectionStatus.Failed
                            }
                        }
                        throw e
                    } finally {
                        DcTxtBootstrap.logNativeStatus(sessionPath)
                    }
                    activeHandle
                }
            if (connected is Outcome.Err && rejectedBindingHandle != 0L && isCurrentHandle(
                    rejectedBindingHandle,
                )
            ) {
                bindRejection = BindRejection(rejectedBindingHandle, clock.elapsedMs(), connected)
            } else if (connected is Outcome.Ok) {
                bindRejection = null
            }
            if (connected is Outcome.Ok) {
                maybeStartUpdates(connected.value)
            }
            return when (connected) {
                is Outcome.Ok -> Outcome.Ok(Unit)
                is Outcome.Err -> connected
            }
        }
    }

    private suspend fun connectWithSidecarFallback(activeHandle: Long) {
        try {
            native.connect(activeHandle)
            scope.launch {
                runCatching { runInterruptible { refreshDcSidecar(sessionPath) } }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val raw = connectErrorText(failureText(e))
            val kind = TelegramError.parse(raw.ifBlank { "connect failed" }, "connect failed").kind
            val shouldFallback =
                raw != TEMP_BIND_REJECTION && (kind == TelegramError.Kind.Network || kind == TelegramError.Kind.Internal)
            if (!shouldFallback) throw e
            val sidecarFile = java.io.File(java.io.File(sessionPath).parent ?: ".", "dc_txt.parts")
            val hadSidecar = sidecarFile.isFile
            val beforeModified = if (hadSidecar) sidecarFile.lastModified() else 0L
            val beforeBytes =
                if (hadSidecar) runCatching { sidecarFile.readBytes() }.getOrNull() else null
            try {
                runInterruptible { refreshDcSidecar(sessionPath) }
            } catch (refreshError: CancellationException) {
                throw refreshError
            } catch (_: Exception) {
                throw e
            }
            currentCoroutineContext().ensureActive()
            val sidecarUpdated =
                sidecarFile.isFile && (!hadSidecar || sidecarFile.lastModified() != beforeModified || runCatching {
                    !sidecarFile.readBytes().contentEquals(beforeBytes)
                }.getOrDefault(false))
            if (!sidecarUpdated) throw e
            native.connect(activeHandle)
        }
    }

    /** Reads the restored native session without waiting for a network connection. */
    override suspend fun isLocallyAuthorized(): Outcome<Boolean> =
        rpc("isLocallyAuthorized failed") { activeHandle -> native.isAuthorized(activeHandle) }

    override suspend fun isAuthorized(): Outcome<Boolean> {
        when (val connected = ensureConnected()) {
            is Outcome.Err -> return connected
            is Outcome.Ok -> Unit
        }
        return rpc("isAuthorized failed") { activeHandle -> native.isAuthorized(activeHandle) }
    }

    override suspend fun sendAuthCode(phone: String): Outcome<AuthState.AwaitingCode> {
        sessionDead = false
        AppLog.api("auth.sendCode", "start")
        // Do not probe a revoked persisted session before sendCode. The native
        // auth entry point detects session_dead and creates a fresh auth key;
        // calling connect() first would return AUTH_KEY_UNREGISTERED and make
        // the login form appear permanently stuck.
        val result = rpc("auth.sendCode failed") { activeHandle ->
            val sent = native.sendAuthCode(activeHandle, phone)
            AuthState.AwaitingCode(
                phone = sent.phone,
                phoneCodeHash = sent.phoneCodeHash,
                codeType = sent.codeType,
                codeLength = if (sent.codeLength > 0) sent.codeLength else 5,
            )
        }
        if (result is Outcome.Ok) {
            AppLog.api(
                "auth.sendCode",
                "ok type=${result.value.codeType} length=${result.value.codeLength}",
            )
        }
        return result
    }

    override suspend fun resendAuthCode(
        phone: String,
        phoneCodeHash: String,
    ): Outcome<AuthState.AwaitingCode> {
        AppLog.api("auth.resendCode", "start")
        val result = rpc("auth.resendCode failed") { activeHandle ->
            val sent = native.resendAuthCode(activeHandle, phone, phoneCodeHash)
            AuthState.AwaitingCode(
                phone = sent.phone,
                phoneCodeHash = sent.phoneCodeHash,
                codeType = sent.codeType,
                codeLength = if (sent.codeLength > 0) sent.codeLength else 5,
            )
        }
        if (result is Outcome.Ok) {
            AppLog.api(
                "auth.resendCode",
                "ok type=${result.value.codeType} length=${result.value.codeLength}",
            )
        }
        return result
    }

    override suspend fun signIn(
        phone: String,
        phoneCodeHash: String,
        code: String,
    ): Outcome<AuthState> {
        sessionDead = false
        AppLog.api("auth.signIn", "start")
        when (val connected = connect()) {
            is Outcome.Err -> return connected
            is Outcome.Ok -> Unit
        }
        return try {
            val signedIn = onNative { activeHandle ->
                val result = native.signIn(activeHandle, phone, phoneCodeHash, code)
                maybeStartUpdates(activeHandle)
                result
            }
            AppLog.api("auth.signIn", "ok")
            Outcome.Ok(
                AuthState.Authorized(
                    AuthSession(
                        userId = PeerId(signedIn.userId),
                        dcId = signedIn.dcId,
                    ),
                ),
            )
        } catch (e: MtprotoException.RegistrationRequired) {
            fail(e, "auth.signIn failed")
        } catch (e: MtprotoException.PasswordRequired) {
            Outcome.Ok(AuthState.AwaitingPassword)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            fail(e, "auth.signIn failed")
        }
    }

    override suspend fun checkPassword(password: String): Outcome<AuthState.Authorized> {
        sessionDead = false
        when (val connected = connect()) {
            is Outcome.Err -> return connected
            is Outcome.Ok -> Unit
        }
        return rpc("auth.checkPassword failed") { activeHandle ->
            val signedIn = native.checkPassword(activeHandle, password)
            maybeStartUpdates(activeHandle)
            AuthState.Authorized(
                AuthSession(
                    userId = PeerId(signedIn.userId),
                    dcId = signedIn.dcId,
                ),
            )
        }
    }

    override fun libraryVersion(): String = native.libraryVersion()

    override fun apiLayer(): Int = runCatching { native.apiLayer() }.getOrDefault(0)

    override fun applyDownloadConcurrency(
        lanes: Int,
        parts: Int,
    ) {
        runCatching {
            native.setDownloadConcurrency(
                lanes,
                parts,
            )
        }.onSuccess { AppLog.api("download concurrency", "lanes=$lanes parts=$parts") }
            .onFailure { AppLog.warn("download concurrency", "apply failed: ${it.message}") }
    }

    override fun setFilePartKib(kib: Int) {
        runCatching { native.setFilePartKib(kib) }.onSuccess {
            AppLog.api(
                "upload part",
                "kib=$kib",
            )
        }.onFailure { AppLog.warn("upload part", "apply failed: ${it.message}") }
    }

    override fun setDownloadChunkKib(kib: Int) {
        runCatching { native.setDownloadChunkKib(kib) }.onSuccess {
            AppLog.api(
                "download chunk",
                "kib=$kib",
            )
        }.onFailure { AppLog.warn("download chunk", "apply failed: ${it.message}") }
    }

    override fun downloadChunkKib(): Int = runCatching { native.downloadChunkKib() }.getOrDefault(0)

    override fun setDownloadProgressListener(listener: ((String, Long, Long) -> Unit)?) {
        runCatching { native.setDownloadProgressListener(listener) }.onFailure {
            AppLog.warn(
                "download progress",
                "listener failed: ${it.message}",
            )
        }
    }

    override fun downloadConcurrency(): List<Int> =
        runCatching { native.downloadConcurrency() }.getOrDefault(listOf(0, 0))

    override fun setDialogForeground(active: Boolean) {
        dialogForeground = active
        if (active) return
        synchronized(handleLock) {
            visibleDialogId = null
            visibleDialogRevision++
        }
        val activeHandle = synchronized(handleLock) {
            if (closed || handle == 0L) 0L else handle
        }
        if (activeHandle == 0L) return
        scope.launch {
            try {
                nativeRequest(native, nativeDispatcher, DispatchClass.BACKGROUND_READ) {
                    if (!dialogForeground && handle == activeHandle) {
                        native.clearActiveDialog(activeHandle)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // This is a best-effort priority hint; the next update drain
                // still performs authoritative channel recovery.
            }
        }
    }

    override fun setVisibleDialog(chatId: org.monogram.core.models.PeerId?) {
        val (activeHandle, revision) = synchronized(handleLock) {
            visibleDialogId = chatId?.value
            dialogForeground = chatId != null
            val revision = ++visibleDialogRevision
            (if (closed) 0L else handle) to revision
        }
        if (activeHandle == 0L) return
        scope.launch {
            try {
                nativeRequest(native, nativeDispatcher, DispatchClass.BACKGROUND_READ) {
                    synchronized(handleLock) {
                        if (!closed && handle == activeHandle && visibleDialogRevision == revision) {
                            native.setVisibleUpdateDialog(activeHandle, chatId?.value)
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
    }

    override fun clearVisibleDialog(chatId: org.monogram.core.models.PeerId) {
        synchronized(handleLock) {
            if (visibleDialogId != chatId.value) return
            setVisibleDialog(null)
        }
    }

    override suspend fun logout(): Outcome<Unit> {
        sessionDead = false
        val activeHandle = activeHandleOrZero()
        val remote = if (activeHandle == 0L) {
            Outcome.Ok(Unit)
        } else {
            try {
                Outcome.Ok(
                    nativeRequest(native, nativeDispatcher, DispatchClass.INTERACTIVE_READ) {
                        native.logout(activeHandle)
                    },
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fail(e, "auth.logOut failed")
            }
        }
        // Local teardown is mandatory even when the server already revoked the
        // key or the network is unavailable. The caller clears Room only after
        // this method returns.
        resetHandle()
        runCatching {
            val file = java.io.File(sessionPath)
            if (file.exists()) file.delete()
            val tmp = java.io.File("$sessionPath.tmp")
            if (tmp.exists()) tmp.delete()
            // A path with no extension, or one ending in a bare dot, is left unchanged.
            val lastDot = sessionPath.lastIndexOf('.')
            val altTmpPath = if (lastDot in 0 until sessionPath.length - 1) {
                sessionPath.substring(0, lastDot) + ".tmp"
            } else {
                sessionPath
            }
            val altTmp = java.io.File(altTmpPath)
            if (altTmp.exists() && altTmp.absolutePath != tmp.absolutePath) altTmp.delete()
        }
        return remote
    }

    override fun hibernate() {
        if (closed) return
        if (userRpcs.get() > 0) {
            // Dropping the handle mid-request kills it; hibernate on last completion.
            hibernatePending = true
            AppLog.api("mtproto", "idle deferred")
            return
        }
        AppLog.api("mtproto", "idle")
        resetHandle()
    }

    override fun configureProxy(config: ProxyConfig): Outcome<Unit> {
        when (val valid = config.validate()) {
            is Outcome.Err -> return valid
            is Outcome.Ok -> Unit
        }
        return try {
            if (config.type == org.monogram.network.bridge.ProxyType.NONE) {
                native.clearProxy()
                proxyState = ProxyConnectionStatus.Disabled
            } else {
                native.setProxy(
                    config.type.name.lowercase(),
                    config.host,
                    config.port,
                    config.username,
                    config.password,
                    config.secret.copyOf(),
                )
                proxyState = ProxyConnectionStatus.Disconnected
            }
            resetHandle()
            Outcome.Ok(Unit)
        } catch (error: Throwable) {
            Outcome.Err(error.message ?: "proxy configuration failed", error)
        }
    }

    override fun setTransportMode(mode: MtprotoTransportMode): Outcome<Unit> = try {
        native.setTransportMode(
            when (mode) {
                MtprotoTransportMode.PADDED_INTERMEDIATE -> "padded_intermediate"
                MtprotoTransportMode.HTTP -> "http"
            },
        )
        resetHandle()
        Outcome.Ok(Unit)
    } catch (error: Throwable) {
        Outcome.Err(error.message ?: "transport mode configuration failed", error)
    }

    override suspend fun pingProxy(config: ProxyConfig): Outcome<Long> {
        when (val valid = config.validate()) {
            is Outcome.Err -> return valid
            is Outcome.Ok -> Unit
        }
        if (config.type == org.monogram.network.bridge.ProxyType.NONE) {
            return Outcome.Err("proxy is disabled")
        }
        return withContext(nativeDispatcher) {
            try {
                Outcome.Ok(
                    native.pingProxy(
                        config.type.name.lowercase(),
                        config.host,
                        config.port,
                        config.username,
                        config.password,
                        config.secret.copyOf(),
                    ),
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                Outcome.Err(error.message ?: "proxy ping failed", error)
            }
        }
    }

    override fun clearProxy(): Outcome<Unit> = try {
        native.clearProxy()
        proxyState = ProxyConnectionStatus.Disabled
        resetHandle()
        Outcome.Ok(Unit)
    } catch (error: Throwable) {
        Outcome.Err(error.message ?: "proxy configuration failed", error)
    }

    override fun close() {
        synchronized(handleLock) {
            if (closed) return
            closed = true
        }
        scope.cancel()
        resetHandle()
        updatesWake.close()
    }

    internal fun resetHandle(expectedGeneration: Long? = null) {
        val oldHandle = synchronized(handleLock) {
            if (expectedGeneration != null && handleGeneration != expectedGeneration) return
            handle.also {
                handleGeneration++
                handle = 0L
                connectedHandle = 0L
                recoveringDifference = false
                syncState.value = MtprotoUpdate.SyncState(false)
                connectionStatus.value = ConnectionStatus.Idle
                if (proxyState == ProxyConnectionStatus.Connected || proxyState == ProxyConnectionStatus.Connecting) {
                    proxyState = ProxyConnectionStatus.Disconnected
                }
            }
        }
        if (updatesStartedHandle == oldHandle) updatesStartedHandle = 0L
        if (updatesStartRetryHandle == oldHandle) updatesStartRetryHandle = 0L
        if (oldHandle != 0L) native.destroyClient(oldHandle)
        updatesWake.offer(Trigger.CLIENT_RESET)
    }

    override fun proxyConnectionStatus(): ProxyConnectionStatus = proxyState

    private fun nativeProxyConfigured(): Boolean = proxyState != ProxyConnectionStatus.Disabled
}
