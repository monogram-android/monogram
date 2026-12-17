package org.monogram.network.bridge.updates

import android.util.Log
import kotlinx.coroutines.channels.Channel
import org.monogram.core.common.DebugStats
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicLongArray

internal class UpdateWakeSignal(
    private val enabled: () -> Boolean = {
        DebugStats.enabled && runCatching { Log.isLoggable(LOG_TAG, Log.DEBUG) }.getOrDefault(false)
    },
) {
    enum class Trigger {
        FOREGROUND_CHANGED,
        EXPLICIT_WAKE,
        CATCH_UP_REQUESTED,
        PUSH_REGISTRATION_SET,
        IDLE_WORK_UNBLOCKED,
        SESSION_DEGRADED,
        CLIENT_CREATED,
        CLIENT_RESET,
        UPDATES_ALREADY_STARTED,
        UPDATES_START_SUCCEEDED,
        UPDATES_START_RETRY,
        METADATA_REFRESH_FINISHED,
        DURABLE_SINK_INSTALLED,
    }

    data class Snapshot(
        val runtimeOrdinal: Long,
        val acceptedByTrigger: List<Long>,
        val consumed: Long,
        val undeliveredCallbacks: Long,
    ) {
        val accepted: Long get() = acceptedByTrigger.sum()
    }

    private class Counts {
        val runtimeOrdinal = nextRuntimeOrdinal.incrementAndGet()
        val accepted = AtomicLongArray(Trigger.entries.size)
        val consumed = AtomicLong()
        val undeliveredCallbacks = AtomicLong()
    }

    private val counts = lazy { Counts() }

    // Unit marks an offer made while disabled, including one received after opting in.
    private val channel = Channel<Any>(Channel.CONFLATED) { signal ->
        if (signal is Trigger) counts.value.undeliveredCallbacks.incrementAndGet()
    }

    @Volatile
    private var nextReportAtMs = Long.MIN_VALUE
    private var lastReport: Snapshot? = null

    fun offer(trigger: Trigger) {
        val tracked = if (enabled()) counts.value else null
        if (channel.trySend(if (tracked == null) Unit else trigger).isSuccess) {
            tracked?.accepted?.incrementAndGet(trigger.ordinal)
        }
    }

    suspend fun receive() {
        recordConsumption(channel.receive())
    }

    suspend fun receiveCatching() = channel.receiveCatching().also { recordConsumption(it.getOrNull()) }

    private fun recordConsumption(signal: Any?) {
        if (signal is Trigger) counts.value.consumed.incrementAndGet()
    }

    fun close() {
        channel.close()
        reportIfDue(closing = true)
    }

    fun snapshot(): Snapshot? {
        if (!counts.isInitialized()) return null
        val tracked = counts.value
        // A receiver or undelivered callback can run before trySend returns to the producer.
        return Snapshot(
            tracked.runtimeOrdinal,
            Trigger.entries.map { tracked.accepted.get(it.ordinal) },
            tracked.consumed.get(),
            tracked.undeliveredCallbacks.get(),
        )
    }

    fun reportIfDue(closing: Boolean = false) {
        if (!counts.isInitialized()) return
        val now = System.nanoTime() / 1_000_000L
        if (!closing && now < nextReportAtMs) return
        if (enabled()) report(now, closing)
    }

    @Synchronized
    private fun report(now: Long, closing: Boolean) {
        if (!closing && now < nextReportAtMs) return
        nextReportAtMs = now + REPORT_INTERVAL_MS
        val snapshot = snapshot() ?: return
        if (snapshot.accepted == 0L || snapshot == lastReport) return
        lastReport = snapshot

        val detail = buildString {
            append("runtime_ordinal=${snapshot.runtimeOrdinal} accepted=${snapshot.accepted} ")
            append("consumed=${snapshot.consumed} undelivered_callbacks=${snapshot.undeliveredCallbacks}")
            for (trigger in Trigger.entries) {
                val accepted = snapshot.acceptedByTrigger[trigger.ordinal]
                if (accepted > 0) append(" ${trigger.name.lowercase()}=$accepted")
            }
        }
        runCatching { Log.i(LOG_TAG, "updates:wake_signals $detail") }
    }

    private companion object {
        const val LOG_TAG = "monogram.wake"
        const val REPORT_INTERVAL_MS = 30_000L
        val nextRuntimeOrdinal = AtomicLong()
    }
}
