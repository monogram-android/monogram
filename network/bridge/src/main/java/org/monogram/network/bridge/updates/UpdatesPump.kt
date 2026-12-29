package org.monogram.network.bridge.updates

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import org.monogram.core.common.AppLog
import org.monogram.core.common.Outcome
import org.monogram.core.common.PerfLog
import org.monogram.core.common.telegram.TelegramError
import org.monogram.network.bridge.DurableUpdateBatch
import org.monogram.network.bridge.DurableUpdateCommit
import org.monogram.network.bridge.DurableUpdateSink
import org.monogram.network.bridge.MtprotoUpdate
import org.monogram.network.bridge.UpdatesCursor
import org.monogram.network.bridge.chat.ChatApi
import org.monogram.network.bridge.session.DispatchClass
import org.monogram.network.bridge.session.SessionCore
import org.monogram.network.bridge.session.dispatchClassName
import org.monogram.network.bridge.session.nativeRequest
import org.monogram.network.bridge.updates.UpdateWakeSignal.Trigger
import uniffi.monogram_mtproto.UpdateBatchDto
import uniffi.monogram_mtproto.UpdateDrainDto
import uniffi.monogram_mtproto.UpdateEventDto
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import org.monogram.network.bridge.chat.toModel as toFolderModel
import org.monogram.network.bridge.profile.toModel as toProfileModel

private const val EMITTED_WINDOW = 512
private const val REPLAY_WAIT_MS = 200L
private const val BACKGROUND_DRAIN_INTERVAL_MS = 60_000L
// Confirmed-push suspension follows the 15-minute silence contract.
// The native 60-second interval applies while the transport remains active.
private const val BACKGROUND_SAFETY_DIFFERENCE_MS = 15 * BACKGROUND_DRAIN_INTERVAL_MS
internal const val METADATA_STARVATION_BOUND_MS = 10_000L

internal class UpdatesPump(
    private val core: SessionCore,
) : UpdatesOps {
    @Volatile
    private var premiumRefreshPending = false
    private var completionHandle = 0L
    private var durablePendingHandle = 0L
    private var syncStartedAtMs = 0L

    private fun publishCompletionIfReady(handle: Long) {
        if (completionHandle == handle && (durablePendingHandle != handle || !core.replayPending.get())) {
            core.publishSyncState(handle, false)
            if (syncStartedAtMs != 0L) {
                PerfLog.mark(
                    "updates:sync",
                    PerfLog.nowMs() - syncStartedAtMs,
                    "phase=complete",
                )
                syncStartedAtMs = 0L
            }
            completionHandle = 0L
        }
    }

    private class RefreshInvalidation {
        private val generation = AtomicLong()
        private val acknowledged = AtomicLong()

        fun invalidate() {
            generation.incrementAndGet()
        }

        fun pendingGeneration(): Long? = generation.get().takeIf { it != acknowledged.get() }

        fun acknowledge(snapshotGeneration: Long) {
            acknowledged.set(snapshotGeneration)
        }
    }

    private val chatsInvalidation = RefreshInvalidation()
    private val foldersInvalidation = RefreshInvalidation()
    private val folderPublicationMutex = Mutex()

    init {
        core.scope.launch { drainUpdatesLoop() }
    }

    override suspend fun getUpdatesState(): Outcome<UpdatesCursor> =
        core.coalesce("getUpdatesState") {
            when (val connected = core.ensureConnected()) {
                is Outcome.Err -> {
                    connected
                }

                is Outcome.Ok -> {
                    core.rpc("getUpdatesState failed") { activeHandle ->
                        val state = core.native.getUpdatesState(activeHandle)
                        UpdatesCursor(
                            pts = state.pts,
                            qts = state.qts,
                            date = state.date,
                            seq = state.seq,
                        )
                    }
                }
            }
        }

    private suspend fun drainUpdatesLoop() {
        var drainDelayMs = 25L
        var reconnectHandle = 0L
        val lastMetadataRefreshMs = AtomicLong(-1L)
        val lastChatsRefreshMs = AtomicLong(-1L)
        val lastPremiumRefreshMs = AtomicLong(-1L)
        val foldersFirstPendingAtMs = AtomicLong(-1L)
        val chatsFirstPendingAtMs = AtomicLong(-1L)
        val premiumFirstPendingAtMs = AtomicLong(-1L)
        val foldersInFlight = AtomicBoolean(false)
        val chatsInFlight = AtomicBoolean(false)
        val premiumInFlight = AtomicBoolean(false)
        var cooldownHandle = 0L

        fun cooldownDue(
            last: AtomicLong,
            windowMs: Long,
            now: Long,
        ): Boolean {
            val value = last.get()
            return value < 0L || now - value >= windowMs
        }
        fun refreshFinished(firstPending: AtomicLong, inFlight: AtomicBoolean, forced: Boolean) {
            val firstAt = firstPending.get()
            val wake = forced || (firstAt >= 0L && core.clock.elapsedMs() - firstAt >= METADATA_STARVATION_BOUND_MS)
            if (wake) {
                firstPending.set(-1L)
            }
            inFlight.set(false)
            if (wake) {
                core.updatesWake.offer(Trigger.METADATA_REFRESH_FINISHED)
            }
        }
        while (true) {
            core.updatesWake.reportIfDue()
            val activeHandle = core.activeHandleOrZero()
            if (activeHandle == 0L || core.sessionDead || core.connectedHandle != activeHandle || core.updatesStartedHandle != activeHandle) {
                if (activeHandle != 0L && !core.sessionDead && core.connectedHandle == activeHandle && core.updatesStartRetryHandle == activeHandle) {
                    drainDelayMs = (drainDelayMs * 2).coerceIn(4_000L, 30_000L)
                    withTimeoutOrNull(drainDelayMs) {
                        while (core.isCurrentHandle(activeHandle) && !core.sessionDead && core.updatesStartedHandle != activeHandle) {
                            if (core.updatesWake.receiveCatching().isClosed) return@withTimeoutOrNull
                        }
                    }
                    if (core.isCurrentHandle(activeHandle) && core.connectedHandle == activeHandle) {
                        try {
                            core.maybeStartUpdates(activeHandle)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            if (core.isCurrentHandle(activeHandle)) {
                                core.fail(e, "retry startUpdates failed")
                            }
                        }
                    }
                    continue
                }
                if (activeHandle != 0L && !core.sessionDead && core.connectedHandle == 0L && core.updatesStartedHandle == activeHandle && reconnectHandle != activeHandle) {
                    reconnectHandle = activeHandle
                    if (withTimeoutOrNull(4_000L) { core.updatesWake.receiveCatching().isClosed } == true) return
                    continue
                }
                if (activeHandle != 0L && !core.sessionDead && reconnectHandle == activeHandle) {
                    if (core.connect() is Outcome.Err) {
                        drainDelayMs = (drainDelayMs * 2).coerceIn(4_000L, 30_000L)
                        if (withTimeoutOrNull(drainDelayMs) { core.updatesWake.receiveCatching().isClosed } == true) return
                    }
                    continue
                }
                reconnectHandle = 0L
                // `close()` shuts the wake channel down; a closed channel ends the loop
                // instead of failing this coroutine with an uncaught exception.
                try {
                    core.updatesWake.receive()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: ClosedReceiveChannelException) {
                    return
                }
                continue
            }
            if (activeHandle != cooldownHandle) {
                cooldownHandle = activeHandle
                lastMetadataRefreshMs.set(-1L)
                lastChatsRefreshMs.set(-1L)
                lastPremiumRefreshMs.set(-1L)
                foldersFirstPendingAtMs.set(-1L)
                chatsFirstPendingAtMs.set(-1L)
                premiumFirstPendingAtMs.set(-1L)
            }
            val drain = try {
                if (!replayPendingBatches(activeHandle)) {
                    drainDelayMs = (drainDelayMs * 2).coerceIn(REPLAY_WAIT_MS, 30_000L)
                    delay(drainDelayMs)
                    continue
                }
                publishCompletionIfReady(activeHandle)
                val drainAt = if (PerfLog.isEnabled()) System.nanoTime() else 0L
                val drained = nativeRequest(
                    core.native,
                    core.nativeDispatcher,
                    DispatchClass.BACKGROUND_READ,
                    updateDrain = true,
                ) {
                    if (core.updatesCatchUpRequested.getAndSet(false) && !core.native.requestBackgroundUpdateDifference(
                            activeHandle
                        )
                    ) {
                        core.updatesCatchUpRequested.set(true)
                    }
                    core.native.drainUpdateBatches(activeHandle)
                }
                val count = drained.batches.sumOf { it.events.size } + drained.liveEvents.size
                if (count > 0) {
                    PerfLog.noteUpdateDrain(count)
                }
                if (drainAt != 0L && count > 0) {
                    PerfLog.trace(
                        op = "updates",
                        phase = "drain",
                        elapsedMs = (System.nanoTime() - drainAt) / 1_000_000,
                        handle = activeHandle,
                        dispatchClass = DispatchClass.BACKGROUND_READ,
                        result = "ok",
                        detail = "count=$count batches=${drained.batches.size} lane=${
                            dispatchClassName(
                                DispatchClass.BACKGROUND_READ,
                            )
                        }",
                    )
                }
                drainDelayMs = 25L
                reconnectHandle = 0L
                if (drained.replayRequired) {
                    core.replayPending.set(true)
                    if (core.durableSink == null) drainDelayMs = REPLAY_WAIT_MS
                }
                if (core.isCurrentHandle(activeHandle)) {
                    // A difference can finish in the same drain that started it.
                    (drained.liveEvents.lastOrNull { it is UpdateEventDto.SyncState } as? UpdateEventDto.SyncState)?.let {
                        core.publishDifferenceRecovery(activeHandle, it.isSyncing)
                    }
                    drained
                } else {
                    UpdateDrainDto(
                        emptyList(),
                        emptyList(),
                        false,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (core.isCurrentHandle(activeHandle)) {
                    val failure = core.fail(e, "drain updates failed")
                    if (failure.telegramError.kind == TelegramError.Kind.Network || failure.telegramError.kind == TelegramError.Kind.Internal) {
                        reconnectHandle = activeHandle
                        if (failure.telegramError.kind == TelegramError.Kind.Network) {
                            core.publishUpdatesDisconnected(activeHandle)
                        }
                    }
                    drainDelayMs = (drainDelayMs * 2).coerceIn(4_000L, 30_000L)
                }
                UpdateDrainDto(emptyList(), emptyList(), false)
            }
            if (drain.batches.isNotEmpty() || drain.replayRequired) {
                durablePendingHandle = activeHandle
            }
            for (batch in drain.batches) {
                if (!commitDeliverAndAcknowledge(activeHandle, batch)) {
                    if (core.isCurrentHandle(activeHandle)) core.replayPending.set(true)
                    break
                }
            }
            deliverEvents(drain.liveEvents, 0L, 0L, activeHandle)
            publishCompletionIfReady(activeHandle)
            // Chat metadata events carry no self-user flags. Coalesce the fallback
            // lookup after delivering messages and bound it during busy updates.
            val now = core.clock.elapsedMs()
            val foldersGeneration =
                if (foldersInFlight.get()) null else foldersInvalidation.pendingGeneration()
            if (foldersGeneration == null && !foldersInFlight.get()) {
                foldersFirstPendingAtMs.set(-1L)
            }
            if (foldersGeneration != null && core.isCurrentHandle(activeHandle) && cooldownDue(
                    lastMetadataRefreshMs,
                    2_000L,
                    now,
                )
            ) {
                foldersFirstPendingAtMs.compareAndSet(-1L, now)
                val forceFolders =
                    foldersFirstPendingAtMs.get().let { it >= 0L && now - it >= METADATA_STARVATION_BOUND_MS }
                foldersInFlight.set(true)
                core.scope.launch {
                    try {
                        val snapshotGeneration = core.folderSnapshotGeneration.get()
                        val folders =
                            core.readFolders(idleHandle = if (forceFolders) null else activeHandle)
                                ?.map { it.toFolderModel() }
                        folderPublicationMutex.withLock {
                            if (folders != null && core.isCurrentHandle(activeHandle) && foldersGeneration == foldersInvalidation.pendingGeneration() && snapshotGeneration == core.folderSnapshotGeneration.get()) {
                                lastMetadataRefreshMs.set(core.clock.elapsedMs())
                                foldersFirstPendingAtMs.set(-1L)
                                foldersInvalidation.acknowledge(foldersGeneration)
                                core.updatesEvents.emit(MtprotoUpdate.FoldersChanged(folders))
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (core.isCurrentHandle(activeHandle) && TelegramError.parse(e).kind != TelegramError.Kind.Flood) {
                            core.fail(e, "refresh folders failed", degradeHome = false)
                            lastMetadataRefreshMs.set(core.clock.elapsedMs() + 13_000L)
                            foldersFirstPendingAtMs.set(-1L)
                        }
                    } finally {
                        refreshFinished(foldersFirstPendingAtMs, foldersInFlight, forceFolders)
                    }
                }
            }
            val chatsGeneration =
                if (chatsInFlight.get()) null else chatsInvalidation.pendingGeneration()
            if (chatsGeneration == null && !chatsInFlight.get()) {
                chatsFirstPendingAtMs.set(-1L)
            }
            if (chatsGeneration != null && core.isCurrentHandle(activeHandle) && cooldownDue(
                    lastChatsRefreshMs,
                    2_000L,
                    now,
                )
            ) {
                if (core.dialogRetryDelayMs() == 0L) {
                    chatsFirstPendingAtMs.compareAndSet(-1L, now)
                }
                val forceChats =
                    chatsFirstPendingAtMs.get().let { it >= 0L && now - it >= METADATA_STARVATION_BOUND_MS }
                chatsInFlight.set(true)
                core.scope.launch {
                    try {
                        val chats =
                            if (forceChats) {
                                ChatApi(core).getChatsInBackground()
                            } else {
                                ChatApi(core).getChatsIfIdle()
                            }
                        if (chats != null && core.isCurrentHandle(activeHandle)) {
                            lastChatsRefreshMs.set(core.clock.elapsedMs())
                            chatsFirstPendingAtMs.set(-1L)
                            chatsInvalidation.acknowledge(chatsGeneration)
                            core.updatesEvents.emit(MtprotoUpdate.ChatsChanged(chats))
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (core.isCurrentHandle(activeHandle)) {
                            core.fail(e, "refresh chats failed", degradeHome = false)
                            lastChatsRefreshMs.set(core.clock.elapsedMs() + 13_000L)
                            chatsFirstPendingAtMs.set(-1L)
                        }
                    } finally {
                        refreshFinished(chatsFirstPendingAtMs, chatsInFlight, forceChats)
                    }
                }
            }
            if (!premiumRefreshPending && !premiumInFlight.get()) {
                premiumFirstPendingAtMs.set(-1L)
            }
            if (premiumRefreshPending && core.isCurrentHandle(activeHandle) && cooldownDue(
                    lastPremiumRefreshMs,
                    60_000L,
                    now,
                )
            ) {
                premiumFirstPendingAtMs.compareAndSet(-1L, now)
                val forcePremium =
                    premiumFirstPendingAtMs.get().let { it >= 0L && now - it >= METADATA_STARVATION_BOUND_MS }
                if (premiumInFlight.compareAndSet(false, true)) {
                    core.scope.launch {
                        try {
                            val profile = if (forcePremium) {
                                core.onNativeClass(DispatchClass.BACKGROUND_READ) { handle ->
                                    core.native.getProfile(handle, 0L).toProfileModel()
                                }
                            } else {
                                core.onNativeIfFree { handle ->
                                    core.native.getProfile(handle, 0L).toProfileModel()
                                }
                            }
                            if (profile != null && core.isCurrentHandle(activeHandle)) {
                                lastPremiumRefreshMs.set(core.clock.elapsedMs())
                                premiumFirstPendingAtMs.set(-1L)
                                premiumRefreshPending = false
                                core.updatesEvents.emit(MtprotoUpdate.AccountPremium(profile.isPremium))
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            lastPremiumRefreshMs.set(core.clock.elapsedMs())
                            premiumFirstPendingAtMs.set(-1L)
                            core.fail(e, "refresh account failed", degradeHome = false)
                        } finally {
                            refreshFinished(premiumFirstPendingAtMs, premiumInFlight, forcePremium)
                        }
                    }
                }
            }
            if (core.isCurrentHandle(activeHandle)) {
                if (drain.batches.isNotEmpty() && !core.replayPending.get()) {
                    yield()
                } else if (core.updatesCatchUpRequested.get() && drainDelayMs == 25L && !core.replayPending.get()) {
                    if (withTimeoutOrNull(250L) { core.updatesWake.receiveCatching().isClosed } == true) return
                } else if (!core.updatesForeground && drainDelayMs == 25L && drain.liveEvents.isEmpty() && (!core.replayPending.get() || core.durableSink == null) && core.connectionStatus.value == org.monogram.network.bridge.ConnectionStatus.Connected) {
                    val pushValidity = core.remainingUpdatesPushRegistrationMs()
                    val pause = if (pushValidity > 0 && !core.syncState.value.isSyncing) {
                        val settledAge = core.native.suspendSettledBackgroundUpdates(activeHandle)
                        if (settledAge != null) {
                            val deadline =
                                (BACKGROUND_SAFETY_DIFFERENCE_MS - settledAge).coerceAtLeast(1L)
                            minOf(
                                deadline,
                                core.remainingUpdatesPushRegistrationMs().coerceAtLeast(1L)
                            )
                        } else {
                            BACKGROUND_DRAIN_INTERVAL_MS
                        }
                    } else {
                        BACKGROUND_DRAIN_INTERVAL_MS
                    }
                    val waitNow = core.clock.elapsedMs()
                    fun pendingDeadline(first: AtomicLong, inFlight: AtomicBoolean): Long? {
                        val firstAt = first.get()
                        // Overdue in-flight refreshes wake this loop on completion.
                        if (firstAt < 0L || (inFlight.get() && waitNow - firstAt >= METADATA_STARVATION_BOUND_MS)) return null
                        return ((firstAt + METADATA_STARVATION_BOUND_MS) - waitNow).coerceAtLeast(1L)
                    }
                    val pendingStarvationWaitMs =
                        listOf(
                            pendingDeadline(foldersFirstPendingAtMs, foldersInFlight),
                            pendingDeadline(chatsFirstPendingAtMs, chatsInFlight),
                            pendingDeadline(premiumFirstPendingAtMs, premiumInFlight),
                        ).filterNotNull().minOrNull()
                    val boundedPause =
                        if (pendingStarvationWaitMs != null) minOf(pause, pendingStarvationWaitMs) else pause
                    val wake = withTimeoutOrNull(boundedPause) {
                        core.updatesWake.receiveCatching()
                    }
                    if (wake?.isClosed == true) return
                } else if (reconnectHandle == activeHandle) {
                    if (withTimeoutOrNull(drainDelayMs) { core.updatesWake.receiveCatching().isClosed } == true) return
                } else {
                    delay(drainDelayMs)
                }
            }
        }
    }

    private suspend fun resolveEvent(
        event: UpdateEventDto,
        handle: Long,
    ): List<MtprotoUpdate> {
        if (event !is UpdateEventDto.MessageContentInvalidated) return event.toMtprotoUpdates()
        val message =
            nativeRequest(core.native, core.nativeDispatcher, DispatchClass.BACKGROUND_READ) {
                core.native.getMessage(handle, event.chatId, event.messageId)
            }
        if (!core.isCurrentHandle(handle)) return emptyList()
        return if (message == null) {
            UpdateEventDto.MessagesDeleted(event.chatId, listOf(event.messageId)).toMtprotoUpdates()
        } else {
            UpdateEventDto.MessageEdited(message).toMtprotoUpdates()
        }
    }

    private val emitted = LinkedHashSet<Pair<Long, Long>>()

    private fun rememberEmitted(batch: UpdateBatchDto) {
        emitted += batch.accountGeneration to batch.batchId
        while (emitted.size > EMITTED_WINDOW) emitted.remove(emitted.first())
    }

    /**
     * Commits one batch through the application sink, delivers its events, then
     * acknowledges it. Returns false when the batch must stay queued for replay.
     */
    private suspend fun commitDeliverAndAcknowledge(
        handle: Long,
        batch: UpdateBatchDto,
    ): Boolean {
        val sink = core.durableSink ?: return false
        if (!core.isCurrentHandle(handle)) return false
        if (batch.events.any { it.invalidatesPreparedHistory() }) core.invalidatePreparedHistory()
        val startedAt = if (PerfLog.isEnabled()) System.nanoTime() else null
        val mapped = try {
            batch.events.map {
                if (!core.isCurrentHandle(handle)) return false
                resolveEvent(it, handle)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.warn("updates", "durable mapping failed")
            return false
        }
        if (!core.isCurrentHandle(handle)) return false
        val commitAt = startedAt?.let { System.nanoTime() }
        val updates = mapped.flatten()
        val commit = try {
            val durableBatch = DurableUpdateBatch(
                accountGeneration = batch.accountGeneration,
                batchId = batch.batchId,
                updates = updates,
                cursor = batch.cursorAfter?.let {
                    UpdatesCursor(
                        it.pts,
                        it.qts,
                        it.date,
                        it.seq,
                    )
                },
                channelCursors = batch.channelPtsAfter.associate { it.chatId to it.pts },
            )
            val messageIds =
                updates.filterIsInstance<MtprotoUpdate.NewMessage>().map { it.message.id.chatId }
                    .toSet()
            val projectable = messageIds.isNotEmpty() && batch.events.indices.all { index ->
                val event = batch.events[index]
                val item = mapped[index].singleOrNull()
                (event is UpdateEventDto.NewMessage && item is MtprotoUpdate.NewMessage) || (event is UpdateEventDto.Ignored && event.kind.startsWith(
                    "unread_mentions_delta:"
                ) && item is MtprotoUpdate.UnreadMentionsDelta && item.chatId in messageIds)
            }
            if (projectable) {
                sink.commitWithChatRows(durableBatch)
            } else {
                DurableUpdateCommit(sink.commit(durableBatch))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.warn("updates", "durable commit failed")
            DurableUpdateCommit(false)
        }
        if (!commit.committed || !core.isCurrentHandle(handle)) return false
        val deliverAt = startedAt?.let { System.nanoTime() }
        if ((batch.accountGeneration to batch.batchId) !in emitted) {
            val projected = commit.chatRows.isNotEmpty() && commit.chatRows.map { it.id }
                .toSet() == updates.filterIsInstance<MtprotoUpdate.NewMessage>()
                .map { it.message.id.chatId }.toSet()
            if (projected) {
                core.updatesEvents.emit(
                    MtprotoUpdate.CommittedChatRows(
                        batch.accountGeneration, batch.batchId, commit.chatRows
                    )
                )
            }
            deliverEvents(
                batch.events, batch.accountGeneration, batch.batchId, handle, mapped, projected
            )
            if (!core.isCurrentHandle(handle)) return false
            rememberEmitted(batch)
        }
        val ackAt = startedAt?.let { System.nanoTime() }
        val acknowledged = try {
            nativeRequest(core.native, core.nativeDispatcher, DispatchClass.BACKGROUND_READ, updateDrain = true) {
                core.native.acknowledgeUpdateBatch(handle, batch.accountGeneration, batch.batchId)
            }
            core.isCurrentHandle(handle)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.warn("updates", "durable acknowledgement failed")
            false
        }
        if (startedAt != null && commitAt != null && deliverAt != null && ackAt != null) {
            val finishedAt = System.nanoTime()
            PerfLog.mark(
                "updates:durable_batch",
                (finishedAt - startedAt) / 1_000_000,
                "events=${batch.events.size} mapping_us=${(commitAt - startedAt) / 1_000} " + "commit_us=${(deliverAt - commitAt) / 1_000} deliver_us=${(ackAt - deliverAt) / 1_000} " + "ack_us=${(finishedAt - ackAt) / 1_000} acknowledged=$acknowledged",
            )
        }
        return acknowledged
    }

    /**
     * Applies batches saved by an earlier run (or a failed commit) before any new
     * update is drained. Returns false when a batch could not be committed.
     */
    private suspend fun replayPendingBatches(handle: Long): Boolean {
        if (core.durableSink == null || !core.replayPending.get()) return true
        val pending =
            nativeRequest(core.native, core.nativeDispatcher, DispatchClass.BACKGROUND_READ, updateDrain = true) {
                core.native.pendingUpdateBatches(handle)
            }
        if (!core.isCurrentHandle(handle)) return false
        for (batch in pending) {
            if (!commitDeliverAndAcknowledge(handle, batch)) return false
        }
        if (!core.isCurrentHandle(handle)) return false
        core.replayPending.set(false)
        return true
    }

    private suspend fun deliverEvents(
        events: List<UpdateEventDto>,
        accountGeneration: Long,
        acceptedOrder: Long,
        handle: Long,
        mapped: List<List<MtprotoUpdate>>? = null,
        projectedInChatList: Boolean = false,
    ) {
        for ((index, event) in events.withIndex()) {
            if (!core.isCurrentHandle(handle)) return
            if (event.invalidatesPreparedHistory()) core.invalidatePreparedHistory()
            when (event) {
                is UpdateEventDto.PeerDisplayNameChanged -> {
                    chatsInvalidation.invalidate()
                    core.dialogSnapshotGeneration.incrementAndGet()
                    core.invalidateProfiles()
                    premiumRefreshPending = true
                }

                is UpdateEventDto.PeerStatus -> {
                    core.invalidateProfile(event.userId)
                }

                is UpdateEventDto.PeerEmojiStatus -> {
                    core.invalidateProfile(event.userId)
                }

                is UpdateEventDto.ChatsChanged,
                is UpdateEventDto.ChannelHistoryLost,
                is UpdateEventDto.DialogPinsChanged,
                    -> {
                    chatsInvalidation.invalidate()
                    core.dialogSnapshotGeneration.incrementAndGet()
                    premiumRefreshPending = true
                }

                else -> {
                    Unit
                }
            }
            when (event) {
                is UpdateEventDto.SyncState -> {
                    if (event.isSyncing) {
                        folderPublicationMutex.withLock {
                            foldersInvalidation.invalidate()
                            core.invalidateFolders()
                        }
                        completionHandle = 0L
                        if (syncStartedAtMs == 0L) {
                            syncStartedAtMs = PerfLog.nowMs()
                            PerfLog.mark("updates:sync", 0L, "phase=start")
                        }
                        core.publishSyncState(handle, true)
                    } else {
                        completionHandle = handle
                    }
                }

                is UpdateEventDto.FolderChanged, is UpdateEventDto.FolderOrderChanged -> {
                    folderPublicationMutex.withLock {
                        foldersInvalidation.invalidate()
                        val folders = core.applyFolderUpdate(handle, event)
                        if (folders != null) {
                            foldersInvalidation.pendingGeneration()
                                ?.let { foldersInvalidation.acknowledge(it) }
                            core.updatesEvents.emit(MtprotoUpdate.FoldersChanged(folders.map { it.toFolderModel() }))
                        }
                    }
                }

                is UpdateEventDto.FoldersChanged -> {
                    folderPublicationMutex.withLock {
                        foldersInvalidation.invalidate()
                        core.invalidateFolders()
                    }
                }

                else -> {
                    (mapped?.get(index) ?: resolveEvent(event, handle)).forEach { update ->
                        val ordered = when (update) {
                            is MtprotoUpdate.NewMessage -> {
                                update.copy(
                                    accountGeneration = accountGeneration,
                                    acceptedOrder = acceptedOrder,
                                    projectedInChatList = projectedInChatList,
                                )
                            }

                            is MtprotoUpdate.MessagesDeleted -> {
                                update.copy(persisted = mapped != null)
                            }

                            is MtprotoUpdate.UnreadMentionsDelta -> {
                                update.copy(projectedInChatList = projectedInChatList)
                            }

                            else -> {
                                update
                            }
                        }
                        if (ordered is MtprotoUpdate.NotifySettingsChanged) {
                            core.notifyExceptionsGeneration.incrementAndGet()
                            if (ordered.chatId.value == 0L) {
                                core.notifySettingsGeneration.incrementAndGet()
                            }
                        }
                        core.updatesEvents.emit(ordered)
                    }
                }
            }
        }
    }

    private fun UpdateEventDto.invalidatesPreparedHistory(): Boolean = when (this) {
        is UpdateEventDto.NewMessage,
        is UpdateEventDto.MessageEdited,
        is UpdateEventDto.MessageContentInvalidated,
        is UpdateEventDto.MessagesDeleted,
        is UpdateEventDto.ChannelHistoryLost,
        is UpdateEventDto.OutgoingMessageAcknowledged,
        is UpdateEventDto.OutgoingMessageId,
        is UpdateEventDto.MessagePinsChanged,
        is UpdateEventDto.MessageReactions,
        is UpdateEventDto.PollChanged,
        is UpdateEventDto.ScheduledMessagesDeleted,
        is UpdateEventDto.ChatsChanged,
        is UpdateEventDto.DialogsPatched,
        is UpdateEventDto.SyncState,
            -> true

        else -> false
    }

    override fun installDurableUpdateSink(sink: DurableUpdateSink) {
        core.durableSink = sink
        core.replayPending.set(true)
        core.updatesWake.offer(Trigger.DURABLE_SINK_INSTALLED)
    }

    override fun updates(): Flow<MtprotoUpdate> =
        merge(core.updatesEvents, core.localUpdates, core.syncState)

    override fun sessionLost(): Flow<Unit> = core.sessionLostFlow.asSharedFlow()
}
