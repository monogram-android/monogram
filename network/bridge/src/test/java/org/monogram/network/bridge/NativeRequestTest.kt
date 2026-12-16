package org.monogram.network.bridge

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.monogram.mtproto.MtprotoNative
import org.monogram.network.bridge.session.DispatchClass
import org.monogram.network.bridge.session.HistoryReadPriority
import org.monogram.network.bridge.session.dispatchClassName
import org.monogram.network.bridge.session.nativeRequest

@OptIn(ExperimentalCoroutinesApi::class)
class NativeRequestTest {
    private class Controls : MtprotoNative by MtprotoNative.Stub {
        var next = 0L
        var current = 0L
        val cancelled = mutableSetOf<Long>()
        val released = mutableSetOf<Long>()
        val dispatchClasses = mutableListOf<Int>()
        val bound = mutableSetOf<Long>()
        val promotions = mutableListOf<Pair<Long, Int>>()

        override fun setDispatchClass(classId: Int) {
            dispatchClasses += classId
        }

        override fun createRequestControl(): Long = ++next

        override fun bindRequestControl(id: Long): Long =
            current.also {
                current = id
                if (id != 0L) bound.add(id)
            }

        override fun promoteRequestControl(
            id: Long,
            dispatchClass: Int,
        ) {
            promotions += id to dispatchClass
        }

        override fun cancelRequestControl(id: Long) {
            cancelled.add(id)
        }

        override fun releaseRequestControl(id: Long) {
            released.add(id)
        }
    }

    @Test
    fun cancellationBeforeDispatchReleasesControlWithoutRunningBody() =
        runTest {
            val native = Controls()
            var ran = false
            val request =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    nativeRequest(native, StandardTestDispatcher(testScheduler), DispatchClass.INTERACTIVE_READ) { ran = true }
                }
            request.cancel()
            runCurrent()
            assertTrue(!ran)
            assertEquals(setOf(1L), native.cancelled)
            assertEquals(setOf(1L), native.released)
        }

    @Test
    fun cancellingOneRequestPreservesAnotherAndRestoresThreadBinding() =
        runTest {
            val native = Controls()
            val dispatcher = StandardTestDispatcher(testScheduler)
            val finish = CompletableDeferred<Int>()
            var firstId = 0L
            var secondId = 0L
            val first =
                launch {
                    nativeRequest(native, dispatcher, DispatchClass.INTERACTIVE_READ) {
                        firstId = native.current
                        awaitCancellation()
                    }
                }
            val second =
                async {
                    nativeRequest(native, dispatcher, DispatchClass.INTERACTIVE_READ) {
                        secondId = native.current
                        val result = finish.await()
                        assertEquals(secondId, native.current)
                        result
                    }
                }
            runCurrent()
            first.cancel()
            runCurrent()
            assertEquals(setOf(firstId), native.cancelled)
            assertEquals(setOf(firstId), native.released)
            assertTrue(second.isActive)
            finish.complete(42)
            assertEquals(42, second.await())
            runCurrent()
            assertEquals(setOf(firstId, secondId), native.released)
            assertEquals(0L, native.current)
        }

    @Test
    fun backgroundSaturationLeavesRoomForAnInteractiveRequest() =
        runTest {
            val native = Controls()
            val dispatcher = StandardTestDispatcher(testScheduler)
            val finish = CompletableDeferred<Unit>()
            var started = 0
            val background =
                List(24) {
                    launch {
                        nativeRequest(native, dispatcher, DispatchClass.BACKGROUND_READ) {
                            started++
                            finish.await()
                        }
                    }
                }
            runCurrent()
            assertEquals(16, started)
            assertEquals(16, native.bound.size)
            val interactive = async { nativeRequest(native, dispatcher, DispatchClass.INTERACTIVE_WRITE) { 42 } }
            runCurrent()
            assertTrue(interactive.isCompleted)
            assertEquals(42, interactive.await())
            background.last().cancel()
            finish.complete(Unit)
            runCurrent()
            assertEquals(23, started)
            assertEquals(25, native.released.size)
        }

    @Test
    fun drainAndAcknowledgementDoNotWaitForSixteenBackgroundRequests() =
        runTest {
            val native = Controls()
            val dispatcher = StandardTestDispatcher(testScheduler)
            val background =
                List(16) {
                    launch {
                        nativeRequest(native, dispatcher, DispatchClass.BACKGROUND_READ) { delay(1_000) }
                    }
                }
            runCurrent()
            assertEquals(16, native.bound.size)
            val interactive =
                async {
                    nativeRequest(native, dispatcher, DispatchClass.INTERACTIVE_READ) { testScheduler.currentTime }
                }
            val durable =
                async {
                    val drain =
                        nativeRequest(native, dispatcher, DispatchClass.BACKGROUND_READ, updateDrain = true) {
                            testScheduler.currentTime
                        }
                    val ack =
                        nativeRequest(native, dispatcher, DispatchClass.BACKGROUND_READ, updateDrain = true) {
                            testScheduler.currentTime
                        }
                    drain to ack
                }
            assertEquals(0L, interactive.await())
            val (drain, ack) = durable.await()
            assertEquals("drain admission wait in virtual ms", 0L, drain)
            assertEquals("ack admission wait in virtual ms", 0L, ack - drain)
            assertTrue(background.all { it.isActive })
        }

    @Test
    fun aReservedDrainSlotAndQueuedPrioritySurviveOverallSaturation() =
        runTest {
            val native = Controls()
            val dispatcher = StandardTestDispatcher(testScheduler)
            val holders =
                List(23) {
                    launch {
                        nativeRequest(native, dispatcher, DispatchClass.INTERACTIVE_READ) { awaitCancellation() }
                    }
                }
            val order = mutableListOf<String>()
            val queuedBackground =
                launch {
                    nativeRequest(native, dispatcher, DispatchClass.BACKGROUND_READ) { order += "background" }
                }
            runCurrent()
            assertTrue(order.isEmpty())
            val firstDrain =
                launch {
                    nativeRequest(native, dispatcher, DispatchClass.BACKGROUND_READ, updateDrain = true) {
                        order += "reserved drain"
                        awaitCancellation()
                    }
                }
            runCurrent()
            assertEquals(listOf("reserved drain"), order)
            val queuedDrain =
                launch {
                    nativeRequest(native, dispatcher, DispatchClass.BACKGROUND_READ, updateDrain = true) { order += "drain" }
                }
            val queuedInteractive =
                launch {
                    nativeRequest(native, dispatcher, DispatchClass.INTERACTIVE_READ) { order += "interactive" }
                }
            runCurrent()
            assertTrue(queuedBackground.isActive && queuedDrain.isActive && queuedInteractive.isActive)
            holders.first().cancel()
            runCurrent()
            assertEquals(listOf("reserved drain", "interactive", "drain", "background"), order)
            firstDrain.cancel()
            holders.forEach { it.cancel() }
        }

    @Test
    fun queuedHistoryDoesNotWaitForBackgroundSlotAfterPromotion() =
        runTest {
            val native = Controls()
            val dispatcher = StandardTestDispatcher(testScheduler)
            val finish = CompletableDeferred<Unit>()
            val holders =
                List(16) {
                    launch { nativeRequest(native, dispatcher, DispatchClass.BACKGROUND_READ) { finish.await() } }
                }
            runCurrent()

            val priority = HistoryReadPriority()
            val read =
                async(priority) {
                    nativeRequest(native, dispatcher, DispatchClass.BACKGROUND_READ) { native.dispatchClasses.last() }
                }
            runCurrent()
            assertTrue(!read.isCompleted)

            val cancelledPriority = HistoryReadPriority()
            val cancelledRead =
                launch(cancelledPriority) {
                    nativeRequest(native, dispatcher, DispatchClass.BACKGROUND_READ) {
                        error("Cancelled history read must not start")
                    }
                }
            runCurrent()
            val cancelledId = native.next
            assertTrue(cancelledId !in native.bound)
            cancelledRead.cancel()
            cancelledPriority.promote(native)
            runCurrent()
            assertTrue(cancelledId in native.cancelled)
            assertTrue(cancelledId in native.released)
            assertTrue(cancelledId !in native.bound)

            priority.promote(native)
            runCurrent()
            assertTrue(read.isCompleted)
            assertEquals(DispatchClass.INTERACTIVE_READ, read.await())
            assertTrue(holders.all { it.isActive })
            finish.complete(Unit)
        }

    @Test
    fun admittedHistoryCanBePromotedAndCancellationSignalsNativeBeforeJoiningWorker() =
        runTest {
            val native = Controls()
            val dispatcher = StandardTestDispatcher(testScheduler)
            val priority = HistoryReadPriority()
            val finish = CompletableDeferred<Unit>()
            val read =
                launch(priority) {
                    nativeRequest(native, dispatcher, DispatchClass.BACKGROUND_READ, awaitWorkerOnCancellation = true) {
                        assertEquals(DispatchClass.BACKGROUND_READ, native.dispatchClasses.last())
                        try {
                            awaitCancellation()
                        } finally {
                            withContext(NonCancellable) { finish.await() }
                        }
                    }
                }
            runCurrent()
            val id = native.bound.single()
            priority.promote(native)
            assertEquals(listOf(id to DispatchClass.INTERACTIVE_READ), native.promotions)

            read.cancel()
            assertEquals(setOf(id), native.cancelled)
            runCurrent()
            assertTrue(!read.isCompleted)
            assertTrue(native.released.isEmpty())

            finish.complete(Unit)
            runCurrent()
            assertTrue(read.isCompleted)
            assertEquals(setOf(id), native.released)
        }

    @Test
    fun dispatchClassNameLabelsKnownClasses() {
        assertEquals("interactive_read", dispatchClassName(DispatchClass.INTERACTIVE_READ))
        assertEquals("background_read", dispatchClassName(DispatchClass.BACKGROUND_READ))
        assertEquals("interactive_media", dispatchClassName(DispatchClass.INTERACTIVE_MEDIA))
        assertEquals("background_media", dispatchClassName(DispatchClass.BACKGROUND_MEDIA))
    }

    @Test
    fun dispatchClassTravelsWithTheRequestAndRestoresTheInteractiveDefault() =
        runTest {
            val native = Controls()
            val seen = mutableListOf<Int>()
            nativeRequest(native, StandardTestDispatcher(testScheduler), DispatchClass.BACKGROUND_MEDIA) {
                seen += native.dispatchClasses.last()
            }
            assertEquals(listOf(DispatchClass.BACKGROUND_MEDIA), seen)
            // Restored to the interactive read default after the worker finishes.
            assertEquals(DispatchClass.INTERACTIVE_READ, native.dispatchClasses.last())
        }

    @Test
    fun thrownFailureReleasesControlAndPreservesException() =
        runTest {
            val native = Controls()
            val failure = IllegalArgumentException("fixture")
            try {
                nativeRequest(native, StandardTestDispatcher(testScheduler), DispatchClass.INTERACTIVE_READ) { throw failure }
                error("Expected failure")
            } catch (error: IllegalArgumentException) {
                assertEquals(failure.message, error.message)
                assertTrue(error === failure || error.cause === failure)
            }
            assertEquals(setOf(1L), native.released)
            assertEquals(0L, native.current)
        }
}
