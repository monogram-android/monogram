package org.monogram.core.ui.media

internal class ViewerFirstFrameAttempt(val windowUid: Any, private val startedAtMs: Long) {
    private var decoderPeriod: Any? = null
    private var decoderInitializedAtMs = 0L
    var awaitingFrame = true
        private set

    fun decoderInitialized(period: Any, initializedAtMs: Long) {
        // A queued decoder event can arrive after prepare. Require a newer renderer timestamp.
        if (!awaitingFrame || initializedAtMs <= startedAtMs) return
        decoderPeriod = period
        decoderInitializedAtMs = initializedAtMs
    }

    fun firstFrame(period: Any?, renderedAtMs: Long, onViewerOutput: Boolean): Long? {
        val expectedPeriod = decoderPeriod ?: return null
        if (!awaitingFrame || renderedAtMs < decoderInitializedAtMs) return null
        // A later viewer handoff must not turn a frame already rendered elsewhere into startup.
        awaitingFrame = false
        return (renderedAtMs - startedAtMs).takeIf { period == expectedPeriod && onViewerOutput }
    }
}
