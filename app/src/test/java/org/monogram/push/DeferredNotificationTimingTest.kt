package org.monogram.push

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.monogram.core.common.push.NotificationBatch
import org.monogram.core.common.push.NotificationLedger
import org.monogram.core.common.push.NotificationMessage

class DeferredNotificationTimingTest {
    @Test
    fun coalescedArrivalsAndRepeatedIdsCompleteOncePerArrival() {
        val timing = DeferredNotificationTiming()
        val completed = mutableListOf<String>()
        val rows = setOf(1, 2, 3)
        timing.update(setOf(1, 2), 2) { completed.add("first") }
        timing.update(rows, 3) { completed.add("second") }
        timing.update(rows, 2) { completed.add("repeat") }

        assertTrue(completed.isEmpty())
        timing.onEnqueued(rows)
        timing.onEnqueued(rows)

        assertEquals(listOf("first", "second", "repeat"), completed)
    }

    @Test
    fun finalRowsExcludeDeletedAndMutedArrivalsButIncludeRedactedRows() {
        val timing = DeferredNotificationTiming()
        val completed = mutableListOf<Int>()
        val rows = (1..3).map { NotificationMessage(it, "message $it", it.toLong(), topicId = it) }
        val rowIds = rows.map { it.messageId }.toSet()
        val ledger = rows.fold(NotificationLedger()) { pending, row -> pending.append(row.messageId, row.topicId) }
            .retain(setOf(1), upTo = null)
        rowIds.forEach { id -> timing.update(rowIds, id) { completed.add(id) } }

        val redactedRows = rows.filter { it.messageId in ledger.pending && it.topicId != 2 }
            .map { it.copy(text = "hidden") }
        assertEquals(setOf(2, 3), ledger.pending.keys)
        timing.onEnqueued(redactedRows.map { it.messageId }.toSet())

        assertEquals(listOf(3), completed)
    }

    @Test
    fun previewHistoryEvictionDropsTimingEvenWhileTheLedgerStillCountsTheArrival() {
        val timing = DeferredNotificationTiming()
        val completed = mutableListOf<Int>()
        val last = NotificationBatch.MAX_MESSAGES + 2
        var ledger = NotificationLedger()
        var rows = emptyList<NotificationMessage>()
        for (id in 1..last) {
            ledger = ledger.append(id, null)
            rows = NotificationBatch.append(rows, NotificationMessage(id, "message $id", id.toLong()))
            timing.update(rows.map { it.messageId }.toSet(), id) { completed.add(id) }
        }

        assertEquals((1..last).toSet(), ledger.pending.keys)
        timing.onEnqueued(rows.map { it.messageId }.toSet())

        assertEquals((3..last).toList(), completed)
    }

    @Test
    fun repeatCallbacksAreBoundedAndOneFailureDoesNotSuppressTheOthers() {
        val timing = DeferredNotificationTiming()
        val rows = setOf(1)
        val completed = mutableListOf<Int>()
        for (arrival in 0..NotificationLedger.MAX_PENDING) {
            timing.update(rows, 1) {
                if (arrival == 1) error("synthetic callback failure")
                completed.add(arrival)
            }
        }

        timing.onEnqueued(rows)

        assertEquals((2..NotificationLedger.MAX_PENDING).toList(), completed)
    }
}
