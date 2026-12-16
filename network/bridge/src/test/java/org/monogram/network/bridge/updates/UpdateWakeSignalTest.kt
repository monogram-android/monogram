package org.monogram.network.bridge.updates

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.monogram.network.bridge.updates.UpdateWakeSignal.Trigger

class UpdateWakeSignalTest {
    @Test
    fun successfulOffersAreCountedByTriggerAndOnlyOneBufferedSignalIsConsumed() = runTest {
        val wake = UpdateWakeSignal { true }
        wake.offer(Trigger.EXPLICIT_WAKE)
        wake.offer(Trigger.CATCH_UP_REQUESTED)

        assertTrue(wake.receiveCatching().isSuccess)
        assertNull(withTimeoutOrNull(1) { wake.receiveCatching() })

        val snapshot = checkNotNull(wake.snapshot())
        assertEquals(2L, snapshot.accepted)
        assertEquals(1L, snapshot.acceptedByTrigger[Trigger.EXPLICIT_WAKE.ordinal])
        assertEquals(1L, snapshot.acceptedByTrigger[Trigger.CATCH_UP_REQUESTED.ordinal])
        assertEquals(1L, snapshot.consumed)
        assertEquals(1L, snapshot.undeliveredCallbacks)
    }

    @Test
    fun cancellationAfterHandoffCountsAsUndelivered() = runTest {
        val wake = UpdateWakeSignal { true }
        val receiver = launch(start = CoroutineStart.UNDISPATCHED) { wake.receiveCatching() }

        wake.offer(Trigger.EXPLICIT_WAKE)
        assertFalse(receiver.isCompleted)
        receiver.cancelAndJoin()

        val cancelled = checkNotNull(wake.snapshot())
        assertEquals(1L, cancelled.accepted)
        assertEquals(0L, cancelled.consumed)
        assertEquals(1L, cancelled.undeliveredCallbacks)

        wake.offer(Trigger.EXPLICIT_WAKE)
        wake.receive()
        val recovered = checkNotNull(wake.snapshot())
        assertEquals(2L, recovered.accepted)
        assertEquals(1L, recovered.consumed)
        assertEquals(1L, recovered.undeliveredCallbacks)
    }

    @Test
    fun closePreservesTheBufferedSignalAndRejectsSubsequentOffers() = runTest {
        val wake = UpdateWakeSignal { true }
        wake.offer(Trigger.CLIENT_RESET)
        wake.close()
        wake.offer(Trigger.EXPLICIT_WAKE)

        val closed = checkNotNull(wake.snapshot())
        assertEquals(1L, closed.accepted)
        assertEquals(0L, closed.consumed)
        assertEquals(0L, closed.undeliveredCallbacks)

        wake.receive()
        assertTrue(wake.receiveCatching().isClosed)
        assertTrue(runCatching { wake.receive() }.exceptionOrNull() is ClosedReceiveChannelException)
        assertEquals(closed.copy(consumed = 1L), wake.snapshot())
    }

    @Test
    fun accountingFollowsOptInAtOfferTime() = runTest {
        var enabled = false
        val wake = UpdateWakeSignal { enabled }
        wake.offer(Trigger.EXPLICIT_WAKE)
        wake.offer(Trigger.EXPLICIT_WAKE)
        assertNull(wake.snapshot())

        enabled = true
        assertTrue(wake.receiveCatching().isSuccess)
        assertNull(wake.snapshot())
        wake.offer(Trigger.CATCH_UP_REQUESTED)

        enabled = false
        wake.receive()
        wake.offer(Trigger.EXPLICIT_WAKE)
        wake.receive()
        val snapshot = checkNotNull(wake.snapshot())
        assertEquals(1L, snapshot.accepted)
        assertEquals(1L, snapshot.acceptedByTrigger[Trigger.CATCH_UP_REQUESTED.ordinal])
        assertEquals(1L, snapshot.consumed)
        assertEquals(0L, snapshot.undeliveredCallbacks)
    }

    @Test
    fun concurrentOffersKeepTheirTotalsWithinOneRuntime() = runTest {
        val first = UpdateWakeSignal { true }
        val second = UpdateWakeSignal { true }
        val explicit = async(Dispatchers.Default) { repeat(128) { first.offer(Trigger.EXPLICIT_WAKE) } }
        val catchUp = async(Dispatchers.Default) { repeat(128) { first.offer(Trigger.CATCH_UP_REQUESTED) } }
        second.offer(Trigger.EXPLICIT_WAKE)
        second.receive()
        explicit.await()
        catchUp.await()
        first.receive()

        val firstSnapshot = checkNotNull(first.snapshot())
        val secondSnapshot = checkNotNull(second.snapshot())
        assertNotEquals(firstSnapshot.runtimeOrdinal, secondSnapshot.runtimeOrdinal)
        assertEquals(256L, firstSnapshot.accepted)
        assertEquals(128L, firstSnapshot.acceptedByTrigger[Trigger.EXPLICIT_WAKE.ordinal])
        assertEquals(128L, firstSnapshot.acceptedByTrigger[Trigger.CATCH_UP_REQUESTED.ordinal])
        assertEquals(1L, firstSnapshot.consumed)
        assertEquals(255L, firstSnapshot.undeliveredCallbacks)
        assertEquals(1L, secondSnapshot.accepted)
        assertEquals(1L, secondSnapshot.consumed)
        assertEquals(0L, secondSnapshot.undeliveredCallbacks)
    }
}
