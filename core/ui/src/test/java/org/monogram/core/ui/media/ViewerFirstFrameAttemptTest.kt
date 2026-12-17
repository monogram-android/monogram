package org.monogram.core.ui.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ViewerFirstFrameAttemptTest {
    private val period = Any()
    private val attempt = ViewerFirstFrameAttempt(windowUid = Any(), startedAtMs = 100L)

    @Test
    fun recordsOneSampleFromPrepareToRendererTime() {
        attempt.decoderInitialized(period, 125L)

        assertEquals(45L, attempt.firstFrame(period, 145L, onViewerOutput = true))
        assertNull(attempt.firstFrame(period, 180L, onViewerOutput = true))
        assertFalse(attempt.awaitingFrame)
    }

    @Test
    fun ignoresQueuedDecoderAndFrameEventsFromBeforeTheAttempt() {
        attempt.decoderInitialized(period, 100L)
        assertNull(attempt.firstFrame(period, 103L, onViewerOutput = true))

        attempt.decoderInitialized(period, 120L)
        assertNull(attempt.firstFrame(period, 119L, onViewerOutput = true))
        assertTrue(attempt.awaitingFrame)
        assertEquals(50L, attempt.firstFrame(period, 150L, onViewerOutput = true))
    }

    @Test
    fun firstFrameOnAnotherOutputPrecludesSamplingTheHandoff() {
        attempt.decoderInitialized(period, 125L)

        assertNull(attempt.firstFrame(period, 145L, onViewerOutput = false))
        assertNull(attempt.firstFrame(period, 170L, onViewerOutput = true))
        assertFalse(attempt.awaitingFrame)
    }

    @Test
    fun firstFrameForAnUncertainPeriodPrecludesAttributingLaterFrames() {
        attempt.decoderInitialized(period, 125L)

        assertNull(attempt.firstFrame(Any(), 145L, onViewerOutput = true))
        assertNull(attempt.firstFrame(period, 170L, onViewerOutput = true))
    }
}
