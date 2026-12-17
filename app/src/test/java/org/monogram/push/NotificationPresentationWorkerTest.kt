package org.monogram.push

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class NotificationPresentationWorkerTest {
    @Test
    fun queuedMutationIsSkippedWhenCallerCancelsBeforeStart() =
        runBlocking {
            val key = 101
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            val events = mutableListOf<String>()
            NotificationPresenter.enqueueForId(key) {
                started.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                events.add("first")
            }
            assertTrue(withContext(Dispatchers.IO) { started.await(5, TimeUnit.SECONDS) })
            val second =
                async(start = CoroutineStart.UNDISPATCHED) {
                    NotificationPresenter.orderedForId(key) { events.add("second") }
                }
            try {
                withTimeout(2_000) { second.cancelAndJoin() }
            } finally {
                release.countDown()
            }
            NotificationPresenter.orderedForId(key) { events.add("third") }
            assertEquals(listOf("first", "third"), events)
        }

    @Test
    fun stalledKeyDoesNotBlockUnrelatedKeyOrUntaggedWork() =
        runBlocking {
            val stalledKey = 201
            val otherKey = 202
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            val sameKeyRan = CountDownLatch(1)
            NotificationPresenter.enqueueForId(stalledKey) {
                started.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
            assertTrue(withContext(Dispatchers.IO) { started.await(5, TimeUnit.SECONDS) })
            NotificationPresenter.enqueueForId(stalledKey) { sameKeyRan.countDown() }
            try {
                val otherResult =
                    withTimeout(2_000) {
                        NotificationPresenter.orderedForId(otherKey) { "other-ok" }
                    }
                val untaggedResult =
                    withTimeout(2_000) {
                        NotificationPresenter.ordered { "untagged-ok" }
                    }
                assertEquals("other-ok", otherResult)
                assertEquals("untagged-ok", untaggedResult)
                assertFalse("same-key follow-up must stay ordered behind stalled task", sameKeyRan.await(150, TimeUnit.MILLISECONDS))
            } finally {
                release.countDown()
            }
            assertTrue(withContext(Dispatchers.IO) { sameKeyRan.await(5, TimeUnit.SECONDS) })
        }

    @Test
    fun laneRecoversAfterTaskFailureAndPreservesFifoOrder() =
        runBlocking {
            val key = 303
            val observed = java.util.Collections.synchronizedList(mutableListOf<Int>())
            try {
                NotificationPresenter.orderedForId(key) { throw IllegalStateException("boom") }
                error("expected failure")
            } catch (_: IllegalStateException) {
                // Expected failure to verify the lane recovers for subsequent tasks.
            }
            for (i in 1..10) {
                NotificationPresenter.enqueueForId(key) { observed.add(i) }
            }
            NotificationPresenter.orderedForId(key) { Unit }
            assertEquals((1..10).toList(), observed)
        }

    @Test
    fun enqueueQuotaWindowAtomicallyReservesSlotsAndComputesWait() {
        val window = EnqueueQuotaWindow(limit = 4, windowMs = 1_000L)
        assertEquals(0L, window.tryReserve(nowMs = 100L, slots = 1))
        assertEquals(0L, window.tryReserve(nowMs = 200L, slots = 2))
        assertEquals(3, window.currentCount(nowMs = 200L))
        // Requesting 2 slots when only 1 remains returns wait until the oldest (100ms) expires.
        assertEquals(900L, window.tryReserve(nowMs = 200L, slots = 2))
        assertEquals(3, window.currentCount(nowMs = 200L))
        // A single slot still fits immediately.
        assertEquals(0L, window.tryReserve(nowMs = 250L, slots = 1))
        assertEquals(4, window.currentCount(nowMs = 250L))
        // Fifth concurrent request must wait until 100 + 1000 = 1100.
        assertEquals(850L, window.tryReserve(nowMs = 250L, slots = 1))
        // At 1100ms, the 100ms slot has expired and one slot opens.
        assertEquals(0L, window.tryReserve(nowMs = 1_100L, slots = 1))
        assertEquals(4, window.currentCount(nowMs = 1_100L))
    }

    @Test
    fun startedMutationFinishesBeforeCancelledCallerReleasesGuard() =
        runBlocking {
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            val callerFinishing = CompletableDeferred<Unit>()
            val events = mutableListOf<String>()
            val mutation =
                async(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        NotificationPresenter.ordered {
                            started.countDown()
                            check(release.await(5, TimeUnit.SECONDS))
                            events.add("mutation")
                        }
                    } finally {
                        events.add("guard released")
                        callerFinishing.complete(Unit)
                    }
                }
            try {
                assertTrue(withContext(Dispatchers.IO) { started.await(5, TimeUnit.SECONDS) })
                mutation.cancel()
                kotlinx.coroutines.yield()
                assertFalse(callerFinishing.isCompleted)
            } finally {
                release.countDown()
            }
            mutation.cancelAndJoin()
            assertEquals(listOf("mutation", "guard released"), events)
        }

    @Test
    fun failureIsReturnedAndDoesNotStopLaterMutations() =
        runBlocking {
            val failure = IllegalStateException("post failed")
            try {
                NotificationPresenter.ordered { throw failure }
                error("expected failure")
            } catch (caught: IllegalStateException) {
                assertTrue(caught === failure)
            }
            assertEquals(42, NotificationPresenter.ordered { 42 })
        }

    @Test
    fun accountBarrierWaitsForQueuedKeyedShowAndHoldsLaterShowsUntilComplete() =
        runBlocking {
            val keyA = 401
            val keyB = 402
            val keyC = 403
            val stallAStarted = CountDownLatch(1)
            val stallARelease = CountDownLatch(1)
            val barrierStarted = CountDownLatch(1)
            val barrierRelease = CountDownLatch(1)
            val postRan = CountDownLatch(1)
            val events = java.util.Collections.synchronizedList(mutableListOf<String>())

            NotificationPresenter.enqueueForId(keyA) {
                stallAStarted.countDown()
                check(stallARelease.await(5, TimeUnit.SECONDS))
            }
            assertTrue(withContext(Dispatchers.IO) { stallAStarted.await(5, TimeUnit.SECONDS) })

            NotificationPresenter.enqueueForId(keyA) { events.add("pre-A") }
            NotificationPresenter.enqueueForId(keyB) { events.add("pre-B") }

            val barrier =
                async(start = CoroutineStart.UNDISPATCHED) {
                    NotificationPresenter.orderedForAccount(1L) {
                        barrierStarted.countDown()
                        check(barrierRelease.await(5, TimeUnit.SECONDS))
                        events.add("barrier")
                    }
                }
            try {
                assertFalse("account barrier must wait for stalled/queued keyed shows", barrierStarted.await(150, TimeUnit.MILLISECONDS))
                NotificationPresenter.enqueueForId(keyA) {
                    events.add("post-A")
                    postRan.countDown()
                }
                NotificationPresenter.enqueueForId(keyC) {
                    events.add("post-C")
                    postRan.countDown()
                }
            } finally {
                stallARelease.countDown()
            }

            try {
                assertTrue(withContext(Dispatchers.IO) { barrierStarted.await(5, TimeUnit.SECONDS) })
                assertTrue("pre-barrier follow-up must finish before barrier starts", events.contains("pre-A"))
                assertFalse("post-barrier keyed shows must wait until barrier finishes", postRan.await(150, TimeUnit.MILLISECONDS))
            } finally {
                barrierRelease.countDown()
            }

            withTimeout(5_000) { barrier.await() }
            NotificationPresenter.orderedForId(keyA) { Unit }
            NotificationPresenter.orderedForId(keyB) { Unit }
            NotificationPresenter.orderedForId(keyC) { Unit }

            val snapshot = events.toList()
            val barrierIdx = snapshot.indexOf("barrier")
            assertTrue("expected barrier after pre-A and pre-B in $snapshot", snapshot.indexOf("pre-A") in 0 until barrierIdx)
            assertTrue("expected barrier after pre-B in $snapshot", snapshot.indexOf("pre-B") in 0 until barrierIdx)
            assertTrue("expected post-A after barrier in $snapshot", snapshot.indexOf("post-A") > barrierIdx)
            assertTrue("expected post-C after barrier in $snapshot", snapshot.indexOf("post-C") > barrierIdx)
        }

    @Test
    fun accountBarrierRecoversAfterFailureAndUnblocksDeferredKeyedWork() =
        runBlocking {
            val key = 501
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            val postRan = CountDownLatch(1)

            NotificationPresenter.enqueueForId(key) {
                started.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
            assertTrue(withContext(Dispatchers.IO) { started.await(5, TimeUnit.SECONDS) })

            val failingBarrier =
                async(start = CoroutineStart.UNDISPATCHED) {
                    runCatching {
                        NotificationPresenter.orderedForAccount(1L) { throw IllegalStateException("barrier boom") }
                    }
                }
            NotificationPresenter.enqueueForId(key) { postRan.countDown() }
            release.countDown()

            val result = withTimeout(5_000) { failingBarrier.await() }
            assertTrue(result.exceptionOrNull() is IllegalStateException)
            assertTrue(withContext(Dispatchers.IO) { postRan.await(5, TimeUnit.SECONDS) })
            assertEquals(7, withTimeout(5_000) { NotificationPresenter.orderedForAccount(1L) { 7 } })
        }

    @Test
    fun cancelledAccountBarrierDoesNotBlockQueuedOrSubsequentKeyedWork() =
        runBlocking {
            val keyA = 601
            val keyB = 602
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            val observed = java.util.Collections.synchronizedList(mutableListOf<String>())

            NotificationPresenter.enqueueForId(keyA) {
                started.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
            assertTrue(withContext(Dispatchers.IO) { started.await(5, TimeUnit.SECONDS) })
            NotificationPresenter.enqueueForId(keyA) { observed.add("pre") }

            val cancelledBarrier =
                async(start = CoroutineStart.UNDISPATCHED) {
                    NotificationPresenter.orderedForAccount(1L) { observed.add("barrier") }
                }
            cancelledBarrier.cancel()
            NotificationPresenter.enqueueForId(keyB) { observed.add("post") }
            release.countDown()

            withTimeout(5_000) { cancelledBarrier.join() }
            NotificationPresenter.orderedForId(keyA) { Unit }
            NotificationPresenter.orderedForId(keyB) { Unit }
            assertEquals(setOf("pre", "post"), observed.toSet())
        }

    @Test
    fun deferredMaterializationWaitDistinguishesInFlightFromDismissed() {
        assertTrue(
            NotificationPresenter.shouldAwaitActiveMaterialization(
                activePresent = false,
                instanceObserved = false,
                lastPostAtMs = 1_000L,
                nowMs = 2_000L,
            ),
        )
        assertFalse(
            NotificationPresenter.shouldAwaitActiveMaterialization(
                activePresent = true,
                instanceObserved = false,
                lastPostAtMs = 1_000L,
                nowMs = 2_000L,
            ),
        )
        assertFalse(
            NotificationPresenter.shouldAwaitActiveMaterialization(
                activePresent = false,
                instanceObserved = true,
                lastPostAtMs = 1_000L,
                nowMs = 2_000L,
            ),
        )
        assertFalse(
            NotificationPresenter.shouldAwaitActiveMaterialization(
                activePresent = false,
                instanceObserved = false,
                lastPostAtMs = 1_000L,
                nowMs = 1_000L + NotificationPresenter.ACTIVE_MATERIALIZATION_WAIT_MS,
            ),
        )
    }

    @Test
    fun enqueueQuotaWindowEnforcesMinimumSpacingBetweenReservations() {
        val window = EnqueueQuotaWindow(limit = 4, windowMs = 1_300L, minIntervalMs = 250L)
        assertEquals(0L, window.tryReserve(nowMs = 100L, slots = 1))
        assertEquals(200L, window.tryReserve(nowMs = 150L, slots = 1))
        assertEquals(0L, window.tryReserve(nowMs = 350L, slots = 1))
        assertEquals(0L, window.tryReserve(nowMs = 600L, slots = 1))
        assertEquals(0L, window.tryReserve(nowMs = 850L, slots = 1))
        // Window limit of 4 is full until 100 + 1300 = 1400ms (even though minIntervalMs would pass at 1100ms).
        assertEquals(300L, window.tryReserve(nowMs = 1_100L, slots = 1))
        assertEquals(0L, window.tryReserve(nowMs = 1_400L, slots = 1))
    }
}
