package org.monogram.push

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test

class NotificationPresentationWorkerTest {
    @Test
    fun queuedMutationIsSkippedWhenCallerCancelsBeforeStart() = runBlocking {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val events = mutableListOf<String>()
        NotificationPresenter.enqueue {
            started.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            events.add("first")
        }
        assertTrue(withContext(Dispatchers.IO) { started.await(5, TimeUnit.SECONDS) })
        val second = async(start = CoroutineStart.UNDISPATCHED) {
            NotificationPresenter.ordered { events.add("second") }
        }
        try {
            withTimeout(2_000) { second.cancelAndJoin() }
        } finally {
            release.countDown()
        }
        NotificationPresenter.ordered { events.add("third") }
        assertEquals(listOf("first", "third"), events)
    }

    @Test
    fun startedMutationFinishesBeforeCancelledCallerReleasesGuard() = runBlocking {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val callerFinishing = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        val mutation = async(start = CoroutineStart.UNDISPATCHED) {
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
    fun failureIsReturnedAndDoesNotStopLaterMutations() = runBlocking {
        val failure = IllegalStateException("post failed")
        try {
            NotificationPresenter.ordered { throw failure }
            error("expected failure")
        } catch (caught: IllegalStateException) {
            assertTrue(caught === failure)
        }
        assertEquals(42, NotificationPresenter.ordered { 42 })
    }
}
