package org.monogram.root

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.monogram.core.database.OfflineWarmup
import org.monogram.core.database.entity.UpdateCursorEntity
import org.monogram.network.bridge.DurableUpdateBatch
import org.monogram.network.bridge.MtprotoUpdate
import org.monogram.network.bridge.UpdatesCursor

class AccountDurableUpdateSinkTest {
    @Test
    fun updateMessageIdMarkerBindsPendingRowInWarmup() = runBlocking {
        val recorded = mutableListOf<Pair<Long, Int>>()
        val warmup = object : OfflineWarmup(db = null) {
            override suspend fun applyDurableBatch(
                accountGeneration: Long,
                batchId: Long,
                cursor: UpdateCursorEntity?,
                channelCursors: Map<Long, Int>,
                apply: suspend () -> Unit,
            ): Boolean {
                apply()
                return true
            }

            override suspend fun bindPendingMessageId(randomId: Long, messageId: Int) {
                recorded += randomId to messageId
            }
        }
        val sink = AccountDurableUpdateSink(warmup)
        val committed = sink.commit(
            DurableUpdateBatch(
                accountGeneration = 1L,
                batchId = 10L,
                cursor = UpdatesCursor(1, 0, 1, 1),
                channelCursors = emptyMap(),
                updates = listOf(MtprotoUpdate.Ignored("UpdateMessageId:999:44")),
            ),
        )
        assertTrue(committed)
        assertEquals(listOf(999L to 44), recorded)
    }
}
