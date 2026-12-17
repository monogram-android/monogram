package org.monogram.network.bridge.session

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ThreadContextElement
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.monogram.core.common.PerfLog
import org.monogram.mtproto.MtprotoNative
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/** Dispatch classes understood by `set_dispatch_class` in native; keep in sync. */
internal object DispatchClass {
    const val INTERACTIVE_READ = 0
    const val BACKGROUND_READ = 1
    const val INTERACTIVE_MEDIA = 2
    const val BACKGROUND_MEDIA = 3
    const val INTERACTIVE_WRITE = 4
    const val ORDINARY_MEDIA = 5
    const val VISIBLE_MEDIA = 6
    const val USER_MEDIA = 7
}

internal class NativeRequestTag(
    val tag: String,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<NativeRequestTag>
}

private val taggedRequests = ConcurrentHashMap<String, Long>()
private val nativeSlots = NativeAdmission()
private val backgroundNativeSlots = Semaphore(16)

private enum class AdmissionPriority { INTERACTIVE, DRAIN, BACKGROUND }

private class NativeAdmission {
    private class Ticket(
        val priority: AdmissionPriority,
        val historyPriority: HistoryReadPriority?,
    ) {
        val ready = CompletableDeferred<Unit>()
        var granted = false
    }

    private val lock = Any()
    private val queues = Array(AdmissionPriority.entries.size) { ArrayDeque<Ticket>() }
    private var inUse = 0
    private var ordinaryInUse = 0

    suspend fun <T> withPermit(
        priority: AdmissionPriority,
        historyPriority: HistoryReadPriority?,
        block: suspend () -> T,
    ): T {
        val ticket = Ticket(priority, historyPriority)
        synchronized(lock) {
            queues[priority.ordinal].addLast(ticket)
            grantNext()
        }?.ready?.complete(Unit)
        try {
            ticket.ready.await()
            return block()
        } finally {
            synchronized(lock) {
                if (ticket.granted) {
                    inUse--
                    if (priority != AdmissionPriority.DRAIN) ordinaryInUse--
                } else {
                    queues[priority.ordinal].remove(ticket)
                }
                grantNext()
            }?.ready?.complete(Unit)
        }
    }

    private fun grantNext(): Ticket? {
        if (inUse >= MAX_REQUESTS) return null
        for (priority in AdmissionPriority.entries) {
            // Keep one slot available to the update pump even if interactive and background work fill the others.
            if (priority != AdmissionPriority.DRAIN && ordinaryInUse >= MAX_REQUESTS - 1) continue
            val queue = queues[priority.ordinal]
            val ticket =
                queue.removeFirstOrNull()
                    ?: (if (priority == AdmissionPriority.INTERACTIVE) removePromotedHistory() else null)
                    ?: continue
            ticket.granted = true
            inUse++
            if (priority != AdmissionPriority.DRAIN) ordinaryInUse++
            return ticket
        }
        return null
    }

    private fun removePromotedHistory(): Ticket? {
        val queued = queues[AdmissionPriority.BACKGROUND.ordinal]
        val index = queued.indexOfFirst { it.historyPriority?.dispatchClass == DispatchClass.INTERACTIVE_READ }
        return if (index >= 0) queued.removeAt(index) else null
    }

    private companion object {
        const val MAX_REQUESTS = 24
    }
}

internal fun promoteTaggedRequest(
    native: MtprotoNative,
    tag: String,
    dispatchClass: Int,
) {
    taggedRequests[tag]?.let { native.promoteRequestControl(it, dispatchClass) }
}

internal class HistoryReadPriority : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<HistoryReadPriority>

    private var requestId: Long? = null
    private val promoted = CompletableDeferred<Unit>()

    @Volatile
    var dispatchClass: Int = DispatchClass.BACKGROUND_READ
        private set

    @Synchronized
    fun attach(id: Long) {
        requestId = id
    }

    @Synchronized
    fun promote(native: MtprotoNative) {
        if (dispatchClass == DispatchClass.INTERACTIVE_READ) return
        dispatchClass = DispatchClass.INTERACTIVE_READ
        // A worker already inside native can still be waiting at a lane gate.
        requestId?.let { native.promoteRequestControl(it, dispatchClass) }
        promoted.complete(Unit)
    }

    suspend fun withAdmission(execute: suspend () -> Unit) =
        coroutineScope {
            if (backgroundNativeSlots.tryAcquire()) {
                try {
                    execute()
                } finally {
                    backgroundNativeSlots.release()
                }
                return@coroutineScope
            }

            val acquired = CompletableDeferred<Unit>()
            val waiter =
                launch {
                    backgroundNativeSlots.withPermit {
                        acquired.complete(Unit)
                        awaitCancellation()
                    }
                }
            try {
                select<Unit> {
                    promoted.onAwait { waiter.cancelAndJoin() }
                    acquired.onAwait { }
                }
                execute()
            } finally {
                waiter.cancel()
            }
        }

    @Synchronized
    fun detach(id: Long) {
        if (requestId == id) requestId = null
    }
}

private class NativeRequestContext(
    private val native: MtprotoNative,
    private val id: Long,
    private val dispatchClass: Int,
    private val historyPriority: HistoryReadPriority?,
) : AbstractCoroutineContextElement(Key),
    ThreadContextElement<Long> {
    companion object Key : CoroutineContext.Key<NativeRequestContext>

    override fun updateThreadContext(context: CoroutineContext): Long {
        native.setDispatchClass(historyPriority?.dispatchClass ?: dispatchClass)
        return native.bindRequestControl(id)
    }

    override fun restoreThreadContext(
        context: CoroutineContext,
        oldState: Long,
    ) {
        native.bindRequestControl(oldState)
        native.setDispatchClass(DispatchClass.INTERACTIVE_READ)
    }
}

internal fun dispatchClassName(dispatchClass: Int): String =
    when (dispatchClass) {
        DispatchClass.INTERACTIVE_READ -> "interactive_read"
        DispatchClass.BACKGROUND_READ -> "background_read"
        DispatchClass.INTERACTIVE_MEDIA -> "interactive_media"
        DispatchClass.BACKGROUND_MEDIA -> "background_media"
        DispatchClass.INTERACTIVE_WRITE -> "interactive_write"
        DispatchClass.ORDINARY_MEDIA -> "ordinary_media"
        DispatchClass.VISIBLE_MEDIA -> "visible_media"
        DispatchClass.USER_MEDIA -> "user_media"
        else -> "class$dispatchClass"
    }

/** Cancellation wakes native I/O without waiting for the blocking worker to return. */
internal suspend fun <T> nativeRequest(
    native: MtprotoNative,
    dispatcher: CoroutineDispatcher,
    dispatchClass: Int,
    awaitWorkerOnCancellation: Boolean = false,
    updateDrain: Boolean = false,
    block: suspend () -> T,
): T {
    val startedAt = if (PerfLog.isEnabled()) System.nanoTime() else 0L
    val opId = PerfLog.currentOpId()
    val context = currentCoroutineContext()
    val tag = context[NativeRequestTag]?.tag
    val historyPriority = context[HistoryReadPriority]
    val admittedAt = AtomicLong(0L)
    val serviceStartedAt = AtomicLong(0L)
    var resultLabel = "ok"
    var workerToJoin: Job? = null
    try {
        return suspendCancellableCoroutine { continuation ->
            val id = native.createRequestControl()
            if (tag != null) taggedRequests[tag] = id
            historyPriority?.attach(id)
            val result = AtomicReference<Result<T>?>(null)
            val backgroundDispatch =
                when (historyPriority?.dispatchClass ?: dispatchClass) {
                    DispatchClass.BACKGROUND_READ, DispatchClass.BACKGROUND_MEDIA, DispatchClass.ORDINARY_MEDIA -> true
                    else -> false
                }
            val waitsForBackgroundSlot = backgroundDispatch && !updateDrain

            fun priority() =
                when {
                    updateDrain -> {
                        AdmissionPriority.DRAIN
                    }

                    waitsForBackgroundSlot && historyPriority?.dispatchClass != DispatchClass.INTERACTIVE_READ -> {
                        AdmissionPriority.BACKGROUND
                    }

                    else -> {
                        AdmissionPriority.INTERACTIVE
                    }
                }
            val admissionDispatcher =
                if (backgroundDispatch) context[ContinuationInterceptor] ?: EmptyCoroutineContext else dispatcher
            val worker =
                CoroutineScope(
                    admissionDispatcher + PerfLog.OpTrace(opId),
                ).launch(start = CoroutineStart.LAZY) {
                    suspend fun execute() =
                        nativeSlots.withPermit(priority(), historyPriority) {
                            if (startedAt != 0L) admittedAt.set(System.nanoTime())
                            withContext(dispatcher + NativeRequestContext(native, id, dispatchClass, historyPriority)) {
                                if (startedAt != 0L) serviceStartedAt.set(System.nanoTime())
                                result.set(runCatching { block() })
                            }
                        }
                    when {
                        !waitsForBackgroundSlot || historyPriority?.dispatchClass == DispatchClass.INTERACTIVE_READ -> execute()
                        historyPriority != null -> historyPriority.withAdmission { execute() }
                        else -> backgroundNativeSlots.withPermit { execute() }
                    }
                }
            if (awaitWorkerOnCancellation) workerToJoin = worker
            worker.invokeOnCompletion { failure ->
                if (tag != null) taggedRequests.remove(tag, id)
                historyPriority?.detach(id)
                native.releaseRequestControl(id)
                continuation.resumeWith(
                    result.get() ?: Result.failure(
                        failure ?: IllegalStateException("Native request ended without a result"),
                    ),
                )
            }
            continuation.invokeOnCancellation {
                native.cancelRequestControl(id)
                worker.cancel()
            }
            worker.start()
        }
    } catch (e: kotlinx.coroutines.CancellationException) {
        resultLabel = "cancel"
        workerToJoin?.let { worker -> withContext(NonCancellable) { worker.join() } }
        throw e
    } catch (e: Exception) {
        resultLabel = "err"
        throw e
    } finally {
        if (startedAt != 0L) {
            val finishedAt = System.nanoTime()
            val admissionAt = admittedAt.get().takeIf { it != 0L && it <= finishedAt } ?: finishedAt
            val serviceAt = serviceStartedAt.get().takeIf { it != 0L && it <= finishedAt } ?: finishedAt
            PerfLog.withOpId(opId) {
                PerfLog.trace(
                    op = "nativeRequest",
                    phase = "dispatch",
                    elapsedMs = (System.nanoTime() - startedAt) / 1_000_000,
                    dispatchClass = dispatchClass,
                    result = resultLabel,
                    detail =
                        "lane=${dispatchClassName(dispatchClass)} queue_wait_ms=${(serviceAt - startedAt) / 1_000_000} " +
                            "worker_wait_ms=${(serviceAt - admissionAt) / 1_000_000} " +
                            "admission_wait_ms=${(admissionAt - startedAt) / 1_000_000} " +
                            "service_ms=${(finishedAt - serviceAt) / 1_000_000}",
                )
            }
        }
    }
}
