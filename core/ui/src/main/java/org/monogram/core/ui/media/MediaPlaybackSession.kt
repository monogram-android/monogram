package org.monogram.core.ui.media

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.MediaSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.monogram.core.common.DebugLog
import org.monogram.core.common.DebugStats
import org.monogram.core.common.PerfLog
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import androidx.media3.exoplayer.source.MediaSource as PlaybackMediaSource

/**
 * The single playback session shared by every surface: the viewer stage, the mini
 * player, picture-in-picture, the media notification and the audio-only
 * "listen in background" mode.
 *
 * Exactly one [ExoPlayer] exists per process. A surface only decides whether the video
 * output is attached - never whether a decoder exists. Every mutation is marshalled to
 * the main looper because ExoPlayer is main-thread affine and callers include media
 * keys, headset buttons, the media session service and tests.
 */
@Stable
class MediaPlaybackSession(
    private val context: Context,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var ticker: Job? = null
    private var released = false
    private var firstFrameAttempt: ViewerFirstFrameAttempt? = null
    private var pendingViewerFrameMs: Long? = null
    private var viewerView: SurfaceView? = null
    private var viewerItem: MediaViewerItem? = null
    private var viewerItemBoundAtMs = 0L
    private var viewerSurfaceCreatedAtMs: Long? = null
    private val frameWindow = Timeline.Window()

    /** Current album, photo and video items in display order. */
    var queue by mutableStateOf<List<MediaViewerItem>>(emptyList())
        private set
    var index by mutableIntStateOf(0)
        private set

    var playing by mutableStateOf(false)
        private set
    var buffering by mutableStateOf(false)
        private set
    var durationMs by mutableLongStateOf(0L)
        private set
    var positionMs by mutableLongStateOf(0L)
        private set
    var bufferedMs by mutableLongStateOf(0L)
        private set
    var aspectRatio by mutableFloatStateOf(0f)
        private set
    var failed by mutableStateOf(false)
        private set
    var videoHdr by mutableStateOf<MediaHdr>(MediaHdr.None)
        private set

    var muted by mutableStateOf(true)
        private set
    var speed by mutableFloatStateOf(1f)
        private set
    var audioOnly by mutableStateOf(false)
        private set
    var floatingNote by mutableStateOf(false)
        private set

    private var explicitNoteFloat = false
    private var messageSpeed = 1f
    private var videoSpeed = 1f
    private val loopOverrides = mutableMapOf<String, Boolean>()

    /** Which surface currently draws the video output. */
    var surface by mutableStateOf(MediaSurface.STOPPED)
        private set

    /** Wall-clock position per media id so closing and reopening resumes instead of restarting. */
    private val resumePositions = CopyOnWriteArrayList<Pair<String, Long>>()

    private val audioOnlyListeners = CopyOnWriteArrayList<(Boolean) -> Unit>()

    val current: MediaViewerItem? get() = queue.getOrNull(index)
    val albumSize: Int get() = queue.size
    val hasAlbum: Boolean get() = queue.size > 1
    val isAlbumVideoOnly: Boolean
        get() = queue.isNotEmpty() && queue.all { it.kind == MediaViewerKind.VIDEO }
    val isMessagePlayback: Boolean get() = current?.isMessageMedia == true

    /** MediaSession next/prev may only walk playable items, never land on a photo. */
    private val videoIndices: List<Int> get() = queue.indices.filter { queue[it].isPlayable && queue[it].source != null }
    val hasNextVideo: Boolean get() = videoIndices.any { it > index }

    /** True while a mixed album is held at the end of a video instead of advancing. */
    val pausesAtEndOfMixedVideo: Boolean get() = !isAlbumVideoOnly && !isMessagePlayback
    val hasPreviousVideo: Boolean get() = videoIndices.any { it < index }

    /** Raised when media keys walk the video queue, so the pager can follow. */
    var onVideoQueueStep: ((Int) -> Unit)? = null

    private val listener = object : Player.Listener {
        override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
            val format = tracks.groups.firstNotNullOfOrNull { group ->
                if (group.type != C.TRACK_TYPE_VIDEO) {
                    null
                } else {
                    (0 until group.length).firstOrNull(group::isTrackSelected)
                        ?.let(group::getTrackFormat)
                }
            }
            videoHdr = hdrForVideoFormat(format)
            android.util.Log.d(
                "MediaViewerHDR",
                "video ColorInfo=${format?.colorInfo}, hdr=$videoHdr",
            )
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            playing = isPlaying
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            buffering = current?.isPlayable == true && playbackState == Player.STATE_BUFFERING
            if (playbackState == Player.STATE_IDLE || playbackState == Player.STATE_ENDED) {
                cancelViewerFirstFrame()
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            cancelViewerFirstFrame()
            failed = true
            buffering = false
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            if (current?.isVideo == true && player.currentMediaItem?.mediaId == current?.id && videoSize.width > 0 && videoSize.height > 0) {
                aspectRatio = videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height
            }
        }

        override fun onPlaybackParametersChanged(playbackParameters: androidx.media3.common.PlaybackParameters) {
            speed = validSpeed(playbackParameters.speed)
            if (isMessagePlayback) messageSpeed = speed else videoSpeed = speed
        }

        override fun onMediaItemTransition(
            mediaItem: MediaItem?,
            reason: Int,
        ) {
            cancelViewerFirstFrame()
            // The notification, lockscreen and headset keys drive the player's own queue.
            // Only settle those transitions here: playlist changes are our own resync.
            if (reason != Player.MEDIA_ITEM_TRANSITION_REASON_AUTO && reason != Player.MEDIA_ITEM_TRANSITION_REASON_SEEK) {
                return
            }
            val targetId = mediaItem?.mediaId ?: return
            if (queue.getOrNull(index)?.id == targetId) return
            val albumIndex = queue.indexOfFirst { it.id == targetId }
            if (albumIndex < 0) return
            current?.let { rememberPosition(it.id, positionMs) }
            index = albumIndex
            resetCurrentState()
            applyPlaybackSettings()
            sample()
            onVideoQueueStep?.invoke(albumIndex)
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            if (reason == Player.DISCONTINUITY_REASON_SEEK) cancelViewerFirstFrame()
        }
    }

    private val frameAnalytics = object : AnalyticsListener {
        override fun onVideoDecoderInitialized(
            eventTime: AnalyticsListener.EventTime,
            decoderName: String,
            initializedTimestampMs: Long,
            initializationDurationMs: Long,
        ) {
            val attempt = firstFrameAttempt ?: return
            val period = eventTime.mediaPeriodId ?: return
            if (eventTime.matchesFrameWindow(attempt)) {
                attempt.decoderInitialized(period, initializedTimestampMs)
            }
        }

        override fun onRenderedFirstFrame(
            eventTime: AnalyticsListener.EventTime,
            output: Any,
            renderTimeMs: Long,
        ) {
            pendingViewerFrameMs = null
            val attempt = firstFrameAttempt ?: return
            val viewerOutput = viewerView?.holder?.surface
            val surfaceCreatedAtMs = viewerSurfaceCreatedAtMs
            pendingViewerFrameMs = attempt.firstFrame(
                eventTime.mediaPeriodId.takeIf { eventTime.matchesFrameWindow(attempt) },
                renderTimeMs,
                surface == MediaSurface.VIEWER && viewerOutput != null && viewerOutput === output &&
                    viewerOutput.isValid && surfaceCreatedAtMs != null && renderTimeMs >= surfaceCreatedAtMs &&
                    renderTimeMs >= viewerItemBoundAtMs && viewerItem?.matchesVideo(current) == true,
            )
            if (!attempt.awaitingFrame) firstFrameAttempt = null
        }
    }

    private fun AnalyticsListener.EventTime.matchesFrameWindow(attempt: ViewerFirstFrameAttempt): Boolean =
        mediaPeriodId != null && mediaPeriodId == currentMediaPeriodId &&
            windowIndex in 0 until timeline.windowCount &&
            timeline.getWindow(windowIndex, frameWindow).uid == attempt.windowUid

    private val viewerSurfaceCallbacks = object : SurfaceHolder.Callback {
        override fun surfaceCreated(holder: SurfaceHolder) {
            if (viewerView?.holder === holder) viewerSurfaceCreatedAtMs = SystemClock.elapsedRealtime()
        }

        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

        override fun surfaceDestroyed(holder: SurfaceHolder) {
            if (viewerView?.holder !== holder) return
            viewerSurfaceCreatedAtMs = null
            cancelViewerFirstFrame()
        }
    }

    internal fun setViewerVideoSurface(view: SurfaceView) {
        player.setVideoSurfaceView(view)
        if (viewerView === view) return
        forgetViewerVideoSurface()
        viewerView = view
        viewerSurfaceCreatedAtMs = SystemClock.elapsedRealtime().takeIf { view.holder.surface.isValid }
        view.holder.addCallback(viewerSurfaceCallbacks)
    }

    internal fun clearViewerVideoSurface(view: SurfaceView) {
        if (viewerView === view) forgetViewerVideoSurface()
        player.clearVideoSurfaceView(view)
    }

    internal fun bindViewerVideoSurface(view: SurfaceView, item: MediaViewerItem) {
        if (viewerView !== view || item.matchesVideo(viewerItem)) return
        viewerItem = item
        viewerItemBoundAtMs = SystemClock.elapsedRealtime()
    }

    private fun MediaViewerItem.matchesVideo(other: MediaViewerItem?): Boolean =
        other != null && id == other.id && source == other.source && contentRevision == other.contentRevision

    private fun forgetViewerVideoSurface() {
        val view = viewerView ?: return
        view.holder.removeCallback(viewerSurfaceCallbacks)
        viewerView = null
        viewerItem = null
        viewerSurfaceCreatedAtMs = null
        cancelViewerFirstFrame()
    }

    internal fun reportViewerFirstFrame() {
        // Media3 dispatches this Player callback immediately after analytics only for its current output.
        val elapsedMs = pendingViewerFrameMs ?: return
        pendingViewerFrameMs = null
        PerfLog.mark("media_viewer_first_frame", elapsedMs, "result=ok")
    }

    private fun cancelViewerFirstFrame() {
        firstFrameAttempt = null
        pendingViewerFrameMs = null
    }

    private val playerDelegate = lazy {
        check(Looper.myLooper() == Looper.getMainLooper() && !released)
        ExoPlayer.Builder(context).setMediaSourceFactory(DefaultMediaSourceFactory(context))
            .setLoadControl(ViewerLoadControl())
            .setAudioAttributes(AudioAttributes.DEFAULT, /* handleAudioFocus = */ true)
            .setHandleAudioBecomingNoisy(true).build().also { player ->
                player.addListener(listener)
                player.addAnalyticsListener(frameAnalytics)
                player.repeatMode = Player.REPEAT_MODE_OFF
                ticker = scope.launch {
                    while (isActive) {
                        delay(200)
                        sample()
                    }
                }
            }
    }
    val player: ExoPlayer by playerDelegate

    private val mediaSessionDelegate = lazy {
        check(Looper.myLooper() == Looper.getMainLooper() && !released)
        MediaSession.Builder(context, player).build()
    }
    val mediaSession: MediaSession by mediaSessionDelegate

    private fun sample() {
        val id = current?.id ?: return
        if (player.currentMediaItem?.mediaId != id) return
        playing = player.isPlaying
        buffering = player.playbackState == Player.STATE_BUFFERING
        positionMs = player.currentPosition.coerceAtLeast(0L)
        val reported = player.duration
        if (reported != C.TIME_UNSET && reported > 0L) durationMs = reported
        bufferedMs = player.bufferedPosition.coerceAtLeast(0L)
        rememberPosition(id, positionMs)
    }

    /**
     * Installs a new album and starts at [startIndex]. Re-entering the very same media
     * (rotation, activity recreation) never overrides a pause the user asked for, but a
     * fresh item always follows [autoplay].
     */
    fun setQueue(
        items: List<MediaViewerItem>,
        startIndex: Int,
        autoplay: Boolean,
        startMuted: Boolean,
        preserveUserMute: Boolean = false,
    ) = onMain {
        val target = startIndex.coerceIn(0, (items.size - 1).coerceAtLeast(0))
        val sameMedia = current?.id != null && current?.id == items.getOrNull(target)?.id
        val keepPlaying = player.playWhenReady
        holdPosition()
        queue = items
        index = target
        if (!sameMedia) {
            resetCurrentState()
        }
        if (!preserveUserMute && (!sameMedia || !isMessagePlayback)) muted = startMuted
        prepareCurrent(if (sameMedia) keepPlaying else autoplay)
    }

    fun togglePlayPause() = onMain {
        if (failed || player.playbackState == Player.STATE_ENDED || !player.playWhenReady) {
            play()
        } else {
            pause()
        }
    }

    fun play() = onMain {
        if (current?.isPlayable != true) return@onMain
        if (player.playbackState == Player.STATE_ENDED || (durationMs > 0L && player.currentPosition >= durationMs)) {
            player.seekTo(0L)
            positionMs = 0L
            current?.let { rememberPosition(it.id, 0L) }
        }
        if (failed || player.playbackState == Player.STATE_IDLE) {
            prepareCurrent(true, retry = true)
        } else {
            player.playWhenReady = true
        }
    }

    fun pause() = onMain { player.playWhenReady = false }

    fun seekTo(milliseconds: Long) = onMain {
        val target = milliseconds.coerceIn(0L, durationMs.coerceAtLeast(0L))
        player.seekTo(target)
        positionMs = target
        current?.let { rememberPosition(it.id, target) }
    }

    fun seekBy(deltaMs: Long) = seekTo(positionMs + deltaMs)

    fun mute(value: Boolean) = onMain {
        muted = value
        player.volume = if (muted) 0f else 1f
    }

    fun toggleMuted() = mute(!muted)

    fun changeSpeed(value: Float) = onMain {
        speed = validSpeed(value)
        if (isMessagePlayback) messageSpeed = speed else videoSpeed = speed
        player.setPlaybackSpeed(speed)
    }

    fun setLoopingCurrent(value: Boolean) = onMain {
        val item = current ?: return@onMain
        if (item.kind != MediaViewerKind.VIDEO) return@onMain
        if (!item.forceLoop) loopOverrides[item.id] = value
        applyPlaybackSettings()
    }

    fun selectNextVideo(): Boolean = onMainChecked {
        val target = videoIndices.firstOrNull { it > index } ?: return@onMainChecked false
        holdPosition()
        index = target
        resetCurrentState()
        prepareCurrent(true)
        onVideoQueueStep?.invoke(target)
        true
    }

    fun selectPreviousVideo(): Boolean = onMainChecked {
        val target = videoIndices.lastOrNull { it < index } ?: return@onMainChecked false
        holdPosition()
        index = target
        resetCurrentState()
        prepareCurrent(true)
        onVideoQueueStep?.invoke(target)
        true
    }

    /** Kills the video surface but keeps decoding audio; used by "Listen in background". */
    fun listenInBackground() = onMain {
        cancelViewerFirstFrame()
        audioOnly = true
        surface = MediaSurface.AUDIO_ONLY
        audioOnlyListeners.forEach { it(true) }
    }

    fun attachSurface(target: MediaSurface) = onMain {
        if (target != MediaSurface.VIEWER) cancelViewerFirstFrame()
        surface = target
    }

    fun floatNote(explicit: Boolean = true) = onMain {
        if (current?.kind != MediaViewerKind.VIDEO_NOTE) return@onMain
        cancelViewerFirstFrame()
        explicitNoteFloat = explicitNoteFloat || explicit
        floatingNote = true
        surface = MediaSurface.MINI_PLAYER
    }

    fun returnNoteInline(id: String) = onMain {
        if (!isCurrentNote(id)) return@onMain
        cancelViewerFirstFrame()
        explicitNoteFloat = false
        floatingNote = false
        surface = MediaSurface.CHAT
    }

    fun detachNote(id: String) = onMain {
        if (!isCurrentNote(id)) return@onMain
        floatNote(explicit = false)
    }

    fun registerNoteVisibility(
        id: String,
        visible: Boolean,
    ) = onMain {
        if (!isCurrentNote(id)) return@onMain
        if (visible && !explicitNoteFloat) {
            returnNoteInline(id)
        } else if (!visible) {
            floatNote(explicit = false)
        }
    }

    private fun isCurrentNote(id: String): Boolean =
        current?.let { it.id == id && it.kind == MediaViewerKind.VIDEO_NOTE } == true

    /** Called when the notification's play/pause is used while no UI is on screen. */
    fun notificationToggle() = togglePlayPause()

    fun rememberPosition(
        id: String,
        position: Long,
    ) = onMain {
        resumePositions.removeAll { it.first == id }
        resumePositions.add(id to position)
    }

    fun positionFor(id: String): Long = resumePositions.lastOrNull { it.first == id }?.second ?: 0L

    fun holdPosition() = onMain {
        val id = current?.id ?: return@onMain
        if (player.currentMediaItem?.mediaId == id) {
            sample()
        } else {
            rememberPosition(id, positionMs)
        }
    }

    /** Stops the session completely: the mini player disappears and no media stays loaded. */
    fun stop() = onMain {
        cancelViewerFirstFrame()
        holdPosition()
        if (playerDelegate.isInitialized()) {
            player.stop()
            player.clearMediaItems()
        }
        queue = emptyList()
        index = 0
        playing = false
        buffering = false
        durationMs = 0L
        positionMs = 0L
        bufferedMs = 0L
        audioOnly = false
        floatingNote = false
        explicitNoteFloat = false
        failed = false
        aspectRatio = 0f
        surface = MediaSurface.STOPPED
        audioOnlyListeners.forEach { it(false) }
    }

    fun release() = onMain {
        if (released) return@onMain
        released = true
        cancelViewerFirstFrame()
        forgetViewerVideoSurface()
        ticker?.cancel()
        if (playerDelegate.isInitialized()) {
            player.removeListener(listener)
            player.removeAnalyticsListener(frameAnalytics)
        }
        if (mediaSessionDelegate.isInitialized()) mediaSession.release()
        if (playerDelegate.isInitialized()) player.release()
    }

    fun onAudioOnlyChanged(listener: (Boolean) -> Unit) {
        audioOnlyListeners.add(listener)
    }

    private fun resetCurrentState() {
        videoHdr = MediaHdr.None
        playing = false
        buffering = false
        durationMs = (current?.durationSeconds?.toLong() ?: 0L).coerceAtLeast(0L) * 1000L
        positionMs = current?.let { positionFor(it.id) } ?: 0L
        bufferedMs = 0L
        aspectRatio = current?.aspectRatio ?: 0f
        failed = false
        if (audioOnly) audioOnlyListeners.forEach { it(false) }
        audioOnly = false
        floatingNote = false
        explicitNoteFloat = false
        if (current?.kind == MediaViewerKind.VIDEO_NOTE) {
            surface = MediaSurface.CHAT
        } else if (surface == MediaSurface.CHAT) {
            surface = MediaSurface.STOPPED
        }
    }

    private fun validSpeed(value: Float): Float =
        if (value.isFinite()) value.coerceIn(0.5f, 2.5f) else 1f

    private fun applyPlaybackSettings() {
        speed = if (isMessagePlayback) messageSpeed else videoSpeed
        player.setPlaybackSpeed(speed)
        val looping = current?.let { item ->
            item.kind == MediaViewerKind.VIDEO && (item.forceLoop || (loopOverrides[item.id]
                ?: item.loops))
        } == true
        player.repeatMode = if (looping) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
        player.pauseAtEndOfMediaItems = !looping && !isAlbumVideoOnly && !isMessagePlayback
        player.volume = if (muted) 0f else 1f
    }

    private fun prepareCurrent(
        autoplay: Boolean,
        retry: Boolean = false,
    ) {
        val item = current
        if (item == null || !item.isPlayable || item.source == null) {
            cancelViewerFirstFrame()
            player.pause()
            player.clearMediaItems()
            playing = false
            buffering = false
            if (item?.source == null) {
                durationMs = (item?.durationSeconds?.toLong() ?: 0L).coerceAtLeast(0L) * 1000L
                positionMs = 0L
                bufferedMs = 0L
            }
            return
        }
        val playable = queue.filter { it.isPlayable && it.source != null }
        val playableIndex = playable.indexOfFirst { it.id == item.id }
        if (playableIndex < 0) return
        val sameSet = player.mediaItemCount == playable.size && playable.indices.all {
            val loaded = player.getMediaItemAt(it)
            val requested = mediaItemFor(playable[it]) ?: return@all false
            loaded.mediaId == requested.mediaId && loaded.localConfiguration?.uri == requested.localConfiguration?.uri && loaded.localConfiguration?.tag == requested.localConfiguration?.tag
        }
        applyPlaybackSettings()
        if (sameSet && player.currentMediaItem?.mediaId == item.id) {
            if (retry) {
                val afterError = failed
                failed = false
                preparePlayer(item, observe = afterError)
            }
            player.playWhenReady = autoplay
            return
        }
        val sources = playable.mapNotNull(::mediaSourceFor)
        if (sources.isEmpty()) return
        cancelViewerFirstFrame()
        failed = false
        val revisionChanged = player.currentMediaItem?.let {
            it.mediaId == item.id && it.localConfiguration?.tag != item.contentRevision
        } == true
        player.setMediaSources(
            sources,
            playableIndex,
            if (revisionChanged) 0L else positionFor(item.id),
        )
        preparePlayer(item, observe = true)
        player.playWhenReady = autoplay
    }

    private fun preparePlayer(item: MediaViewerItem, observe: Boolean) {
        // With a live playlist, setMediaSources can start buffering and prepare is a no-op.
        if (observe && player.playbackState == Player.STATE_IDLE && item.isVideo && !item.spoiler &&
            (PerfLog.isEnabled() || DebugStats.enabled || DebugLog.enabled)
        ) {
            val timeline = player.currentTimeline
            val windowIndex = player.currentMediaItemIndex
            if (windowIndex in 0 until timeline.windowCount) {
                val windowUid = timeline.getWindow(windowIndex, frameWindow).uid
                firstFrameAttempt = ViewerFirstFrameAttempt(windowUid, SystemClock.elapsedRealtime())
            }
        }
        var completed = false
        try {
            player.prepare()
            completed = true
        } finally {
            if (!completed) cancelViewerFirstFrame()
        }
    }

    /** One media item, wrapped in the item's own data source factory when it streams. */
    private fun mediaSourceFor(item: MediaViewerItem): PlaybackMediaSource? {
        val mediaItem = mediaItemFor(item) ?: return null
        val factory = when (val source = item.source) {
            is MediaSource.Stream -> source.factory
            is MediaSource.Local -> source.factory
            null -> null
        }
        return if (factory != null) {
            DefaultMediaSourceFactory(context).setDataSourceFactory(factory)
                .createMediaSource(mediaItem)
        } else {
            DefaultMediaSourceFactory(context).createMediaSource(mediaItem)
        }
    }

    private fun mediaItemFor(item: MediaViewerItem): MediaItem? {
        val source = item.source ?: return null
        val uri = when (source) {
            is MediaSource.Local -> android.net.Uri.fromFile(source.file)
            is MediaSource.Stream -> source.uri
        }
        val metadata = MediaMetadata.Builder().setTitle(item.fileName ?: item.caption)
            .setArtist(item.senderName)
            .apply {
                if (item.forceLoop && item.kind == MediaViewerKind.VIDEO) {
                    setExtras(android.os.Bundle().apply { putBoolean("monogram.gif", true) })
                }
            }.build()
        return MediaItem.Builder().setUri(uri).setMediaId(item.id).setTag(item.contentRevision)
            .setMediaMetadata(metadata).build()
    }

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else mainHandler.post(block)
    }

    /** Same marshalling for the few calls that report a result back to the caller. */
    private fun <T> onMainChecked(block: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        var result: T? = null
        val latch = CountDownLatch(1)
        mainHandler.post {
            result = block()
            latch.countDown()
        }
        latch.await(2, TimeUnit.SECONDS)
        @Suppress("UNCHECKED_CAST") return result as T
    }
}

private class ViewerLoadControl : DefaultLoadControl() {
    private val period = Timeline.Period()
    private val window = Timeline.Window()
    private var gifPeriod: Any? = null
    private var loadingGif = false

    private fun isGif(parameters: LoadControl.Parameters): Boolean {
        val timeline = parameters.timeline
        val index = timeline.getIndexOfPeriod(parameters.mediaPeriodId.periodUid)
        if (index == C.INDEX_UNSET) return false
        val windowIndex = timeline.getPeriod(index, period).windowIndex
        return timeline.getWindow(windowIndex, window).mediaItem.mediaMetadata
            .extras?.getBoolean("monogram.gif") == true
    }

    override fun shouldContinueLoading(parameters: LoadControl.Parameters): Boolean {
        if (!isGif(parameters)) {
            gifPeriod = null
            return super.shouldContinueLoading(parameters)
        }
        val id = parameters.mediaPeriodId
        if (gifPeriod != id) {
            gifPeriod = id
            loadingGif = true
        }
        val bufferedUs = parameters.bufferedDurationUs / parameters.playbackSpeed
        if (bufferedUs < 2_000_000) loadingGif = true
        if (bufferedUs >= 10_000_000) loadingGif = false
        return loadingGif
    }

    override fun shouldStartPlayback(parameters: LoadControl.Parameters): Boolean =
        if (isGif(parameters)) parameters.bufferedDurationUs / parameters.playbackSpeed >=
            (if (parameters.rebuffering) 1_000_000 else 500_000)
        else super.shouldStartPlayback(parameters)
}

/**
 * Process-wide holder so the viewer, the mini player and the media session service all
 * talk to the same player instance.
 */
internal fun hdrForVideoFormat(format: androidx.media3.common.Format?): MediaHdr {
    val transfer = format?.colorInfo?.colorTransfer
    val label = when {
        format?.sampleMimeType == androidx.media3.common.MimeTypes.VIDEO_DOLBY_VISION -> "Dolby Vision"
        transfer == C.COLOR_TRANSFER_ST2084 -> "HDR10"
        transfer == C.COLOR_TRANSFER_HLG -> "HLG"
        else -> return MediaHdr.None
    }
    return MediaHdr.Video(label)
}

object MediaPlaybackHolder {
    @Volatile
    private var instance: MediaPlaybackSession? = null

    fun session(context: Context): MediaPlaybackSession {
        instance?.let { return it }
        return synchronized(this) {
            instance ?: MediaPlaybackSession(context.applicationContext).also { instance = it }
        }
    }

    fun peek(): MediaPlaybackSession? = instance
}
