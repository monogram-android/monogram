package org.monogram

import android.net.Uri
import android.os.SystemClock
import android.util.Log
import android.view.View
import androidx.annotation.OptIn
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.monogram.core.common.DebugLog
import org.monogram.core.common.Outcome
import org.monogram.core.common.PerfLog
import org.monogram.core.models.MessageId
import org.monogram.core.models.PeerId
import org.monogram.core.ui.media.MediaAlbumState
import org.monogram.core.ui.media.MediaPlaybackSession
import org.monogram.core.ui.media.MediaSource
import org.monogram.core.ui.media.MediaSurface
import org.monogram.core.ui.media.MediaViewerItem
import org.monogram.core.ui.media.MediaViewerKind
import org.monogram.core.ui.media.MediaViewerShell
import org.monogram.core.ui.media.MediaViewerTheme
import org.monogram.core.ui.theme.MonogramTheme
import org.monogram.network.http.MediaFetchKind
import org.monogram.network.http.MediaPriority
import org.monogram.network.http.MediaRepository
import org.monogram.network.http.TelegramChunkFetcher
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlin.coroutines.coroutineContext
import kotlin.math.abs

/**
 * One isolated trial from STREAMING.md. Attest the installed APK arm and common probe against the
 * private build manifest. Supply source video bitrate, size and duration from the approved upload.
 * Only share the HARNESS lines. Production debugging may include fixture identifiers and offsets.
 */
@OptIn(UnstableApi::class)
class LiveStreamingPlaybackPerfTest {
    @Test
    fun measureSavedMessagesStreaming() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("explicit read-only streaming approval required", args.getString("liveStreamingPlayback") == "true")
        val arm = when (args.getString("liveStreamingArm")) {
            "lookahead-1" -> 1
            "lookahead-4" -> 4
            else -> error("Specify liveStreamingArm as lookahead-1 or lookahead-4")
        }
        check(args.getString("liveStreamingArtifactVerified") == "true") {
            "Verify the installed arm and evidence probe before running"
        }
        fun positive(name: String): Long = checkNotNull(args.getString(name)?.toLongOrNull()?.takeIf { it > 0L }) {
            "Provide a positive $name"
        }
        val peer = PeerId(positive("liveStreamingAccountId"))
        val messageId = positive("liveStreamingMessageId").also { check(it <= Int.MAX_VALUE) }.toInt()
        val nominalMbit = positive("liveStreamingEncodedMbit")
        check(nominalMbit == 10L || nominalMbit == 25L) { "Use an approved 10 or 25 Mbit/s encoded fixture" }
        val videoBps = positive("liveStreamingVideoBps")
        check(videoBps in nominalMbit * 900_000..nominalMbit * 1_100_000) { "Encoded video bitrate is outside the trial band" }
        val bytes = positive("liveStreamingBytes")
        val durationMs = positive("liveStreamingDurationMs")
        check(durationMs > MediaViewerItem.LOOP_MAX_SECONDS * 1_000L) { "Source video must exceed 30 seconds" }
        val containerBps = (bytes.toDouble() * 8_000 / durationMs).toLong()
        check(PerfLog.isEnabled()) { "Enable DEBUG for the monogram.perf tag before running" }

        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as MonogramApp
        check(app.awaitReadyBlocking()) { "Startup services not ready" }
        val client = app.client
        val registry = app.accountRegistry
        val account = checkNotNull(registry.get(peer.value)) { "Approved account is unregistered" }
        val generation = app.accountRuntimeManager.activeGeneration()
        fun accountMatches(): Boolean = app.client === client && registry.activeUserId == peer.value &&
            registry.get(peer.value) == account && app.accountRuntimeManager.activeUserId() == peer.value &&
            app.accountRuntimeManager.activeGeneration() == generation

        suspend fun requireSelf() {
            check(accountMatches()) { "Approved account is not active" }
            val profile = (withTimeout(60_000) { client.getProfile(PeerId(0L)) } as? Outcome.Ok)?.value
            check(profile?.isSelf == true && profile.id == peer && accountMatches()) {
                "Self profile or active registry entry did not match the approved account"
            }
        }
        requireSelf()
        val message = checkNotNull((withTimeout(60_000) { client.getMessage(peer, messageId) } as? Outcome.Ok)?.value) {
            "Approved Saved Messages fixture unavailable"
        }
        check(message.id == MessageId(peer, messageId)) { "Unexpected Saved Messages fixture identity" }
        val mediaKey = checkNotNull(message.mediaCacheKey?.takeIf { it.isNotBlank() }) { "Fixture has no media identity" }
        val telegramDurationSeconds = message.mediaDuration ?: 0
        check(message.mediaKind == "video" && message.supportsStreaming && !message.pending && !message.failed &&
            message.fileSize == bytes && bytes > 4 * MediaRepository.STREAM_PART &&
            telegramDurationSeconds > MediaViewerItem.LOOP_MAX_SECONDS &&
            abs(telegramDurationSeconds * 1_000L - durationMs) <= 1_000L
        ) { "Expected a streamable Saved Messages video matching the source size and duration" }
        requireSelf()

        val root = File(app.cacheDir, "perf-live-stream-${UUID.randomUUID()}")
        check(root.mkdir()) { "Unable to create private trial root" }
        val cache = root.resolve("cache")
        val staging = root.resolve("native")
        val fetcher = FixtureChunks(cache, staging, message.id, mediaKey, bytes, ::accountMatches) { path, offset ->
            client.downloadMessageMediaChecked(
                peer, messageId, path, mediaKey, MediaFetchKind.Full, MediaPriority.VISIBLE, offset,
            )
        }
        val session = MediaPlaybackSession(app)
        val logWasEnabled = DebugLog.enabled
        var repository: MediaRepository? = null
        var stage = "setup"
        try {
            check(cache.mkdir() && staging.mkdir() && cache.list()?.isEmpty() == true) { "Expected an empty trial cache" }
            // The constructor installs a legacy global sink. The app's client keeps its own listener.
            val previousSink = MediaRepository.progressSink
            val fixtureRepository = try {
                MediaRepository(cacheRoot = cache, telegramChunkFetcher = fetcher)
            } finally {
                MediaRepository.progressSink = previousSink
            }
            repository = fixtureRepository
            val item = MediaViewerItem(
                id = "live-stream-fixture",
                kind = MediaViewerKind.VIDEO,
                source = MediaSource.Stream(
                    Uri.parse("telegram://fixture/video.mp4"),
                    fixtureRepository.createMessageDataSourceFactory(message),
                ),
                durationSeconds = telegramDurationSeconds,
            )
            val album = MediaAlbumState(listOf(item))
            val playback = PlaybackEvents()
            instrumentation.runOnMainSync {
                session.player.addListener(playback)
                session.player.addAnalyticsListener(playback)
            }
            check(accountMatches()) { "Approved account changed before playback" }
            DebugLog.install(enabled = true)
            val baseline = DebugLog.query(null, "").firstOrNull()?.id ?: 0L
            UiStateTestActivity.content = {
                MonogramTheme {
                    MediaViewerTheme {
                        MediaViewerShell(album = album, onDismiss = {}, session = session, startMutedOverride = true)
                    }
                }
            }
            stage = "first_frame"
            val result = ActivityScenario.launch(UiStateTestActivity::class.java).use { scenario ->
                try {
                    fun readPlayer(): PlaybackSample {
                        lateinit var sample: PlaybackSample
                        scenario.onActivity { activity ->
                            val player = session.player
                            val decor = activity.window.decorView
                            sample = PlaybackSample(
                                activity, SystemClock.elapsedRealtime(), player.currentPosition, player.duration,
                                player.playbackState, player.isPlaying, playback.bufferingEntries, playback.frameAtEpochMs,
                                decor.hasWindowFocus() && decor.windowVisibility == View.VISIBLE,
                                session.surface == MediaSurface.VIEWER && player.currentMediaItem?.mediaId == item.id,
                                player.playerError != null || playback.interrupted ||
                                    (player.currentMediaItem != null && !player.playWhenReady) ||
                                    player.playbackParameters.speed != 1f || player.repeatMode != Player.REPEAT_MODE_OFF,
                            )
                        }
                        check(accountMatches()) { "Approved account changed during playback" }
                        check(!sample.interrupted && sample.state != Player.STATE_ENDED) { "Playback interrupted or ended" }
                        return sample
                    }

                    val first = withTimeoutOrNull(FIRST_FRAME_WAIT_MS) {
                        var sample = readPlayer()
                        while (!sample.visible || !sample.fixtureOnViewer || DebugLog.query(null, FIRST_FRAME).none { row ->
                                val frameAt = sample.frameAtEpochMs
                                frameAt != null && row.id > baseline && FRAME.matches(row.summary) &&
                                    abs(row.atEpochMs - frameAt) <= POLL_MS
                            }
                        ) {
                            delay(POLL_MS)
                            sample = readPlayer()
                        }
                        sample
                    } ?: run {
                        stage = "reported"
                        Log.i(
                            PerfLog.TAG,
                            "HARNESS live_streaming arm=lookahead-$arm encoded_mbit=$nominalMbit " +
                                "result=censored stage=first_frame first_frame_wait_limit_ms=$FIRST_FRAME_WAIT_MS",
                        )
                        error("Matched viewer first frame was unavailable at the startup deadline")
                    }
                    val firstChunks = fetcher.snapshot()
                    stage = "advancement"
                    check(first.durationMs > OBSERVATION_MS && first.durationMs - first.positionMs > OBSERVATION_MS) {
                        "Insufficient playable duration"
                    }
                    var end = first
                    while (end.atMs - first.atMs < OBSERVATION_MS) {
                        delay(minOf(POLL_MS, OBSERVATION_MS - (end.atMs - first.atMs)))
                        val next = readPlayer()
                        check(next.activity === first.activity && next.visible && next.fixtureOnViewer &&
                            next.positionMs >= end.positionMs && next.state != Player.STATE_IDLE
                        ) { "Viewer was interrupted during the observation window" }
                        end = next
                    }
                    stage = "evidence"
                    val chunks = fetcher.snapshot()
                    val events = DebugLog.query(null, "")
                    val rows = events.takeWhile { it.id > baseline }
                    check(rows.lastOrNull()?.id == baseline + 1) { "Trial evidence rotated out of the debug log" }
                    check(PerfLog.isEnabled() && accountMatches()) { "Trial logging or account changed" }
                    val frames = rows.filter { it.summary.startsWith("$FIRST_FRAME ") }
                    val firstFrameMs = frames.singleOrNull()?.summary?.let { FRAME.matchEntire(it)?.groupValues?.get(1) }
                    val windows = rows.mapNotNull { REFILL.matchEntire(it.summary) }.map { match ->
                        val (_, eligible, window, jobs) = match.groupValues
                        Refill(eligible.toLong(), window.toInt(), jobs.toInt())
                    }
                    val fullWindows = windows.count { it.eligible >= 4L && it.window == arm && it.jobs == arm }
                    val unexpectedWindows = windows.count { it.window > arm || (it.eligible >= 4L && it.window != arm) }
                    val elapsed = end.atMs - first.atMs
                    val advanced = end.positionMs - first.positionMs
                    val completeWindow = elapsed <= OBSERVATION_MS + 500 && advanced <= elapsed + 500
                    val reached = completeWindow && advanced >= 8_000L && end.playing
                    val verified = firstFrameMs != null && fullWindows > 0 && unexpectedWindows == 0 && completeWindow &&
                        firstChunks.successes > 0 && chunks.failures == 0
                    "arm=lookahead-$arm encoded_mbit=$nominalMbit video_bps=$videoBps container_bps=$containerBps " +
                        "source_duration_ms=$durationMs cache=isolated_empty prefix_warmup=false " +
                        "first_frame_ms=${firstFrameMs ?: "unavailable"} full_windows=$fullWindows unexpected_windows=$unexpectedWindows " +
                        "chunk_successes_at_window_start=${firstChunks.successes} chunk_successes=${chunks.successes} " +
                        "distinct_chunks=${chunks.distinct} chunk_bytes=${chunks.bytes} " +
                        "chunk_failures=${chunks.failures} observation_ms=$elapsed advanced_ms=$advanced " +
                        "rebuffer_entries=${end.bufferingEntries - first.bufferingEntries} " +
                        "started_buffering=${first.state == Player.STATE_BUFFERING} advancement_reached=$reached " +
                        "result=${if (verified) "verified" else "incomplete"}" to verified
                } finally {
                    fetcher.stop()
                }
            }
            Log.i(PerfLog.TAG, "HARNESS live_streaming ${result.first}")
            stage = "reported"
            check(result.second) { "Streaming trial evidence incomplete" }
        } catch (failure: CancellationException) {
            Log.w(PerfLog.TAG, "HARNESS live_streaming arm=lookahead-$arm result=cancelled_or_timeout stage=$stage")
            throw failure
        } catch (failure: Exception) {
            if (stage != "reported") Log.w(PerfLog.TAG, "HARNESS live_streaming arm=lookahead-$arm result=incomplete stage=$stage")
            throw failure
        } finally {
            fetcher.stop()
            UiStateTestActivity.content = {}
            var playerReleased = false
            try {
                instrumentation.runOnMainSync { session.release() }
                playerReleased = true
            } finally {
                var repositoryStopped = false
                try {
                    repository?.shutdown()
                    repositoryStopped = true
                } finally {
                    DebugLog.install(enabled = logWasEnabled)
                    val retainedReason = when {
                        !fetcher.nativeQuiescenceConfirmed() -> "native_worker_unconfirmed"
                        !playerReleased || !repositoryStopped -> "shutdown_unconfirmed"
                        !root.deleteRecursively() -> "delete_failed"
                        else -> null
                    }
                    if (retainedReason != null) {
                        Log.w(PerfLog.TAG, "HARNESS live_streaming_cleanup staging=retained reason=$retainedReason")
                    }
                }
            }
        }
    }

    private class FixtureChunks(
        private val cache: File,
        private val staging: File,
        private val id: MessageId,
        private val mediaKey: String,
        private val size: Long,
        private val accountMatches: () -> Boolean,
        private val download: suspend (String, Long) -> Outcome<String>,
    ) : TelegramChunkFetcher {
        private val lock = Any()
        private var stopped = false
        private var active = 0
        private var unconfirmed = false
        private var successes = 0
        private var bytes = 0L
        private var failures = 0
        private val offsets = mutableSetOf<Long>()

        override suspend fun fetch(chatId: PeerId, messageId: Int, destPath: String, offset: Long): Outcome<String> =
            Outcome.Err("Fixture requires the identity-checked chunk path")

        override suspend fun fetchExpected(
            chatId: PeerId,
            messageId: Int,
            destPath: String,
            offset: Long,
            expectedCacheKey: String,
        ): Outcome<String> {
            val destination = File(destPath)
            if (chatId != id.chatId || messageId != id.id || expectedCacheKey != mediaKey ||
                offset !in 0L until size || offset % MediaRepository.STREAM_PART != 0L ||
                destination.canonicalFile.parentFile != cache.canonicalFile || !accountMatches()
            ) return failed()

            coroutineContext.ensureActive()
            synchronized(lock) {
                if (stopped) throw CancellationException("Streaming trial stopped")
                active++
            }
            // The bridge can resume a cancelled caller before its native waiter exits. Keep the
            // native path outside the repository, which removes its own temporary path on cancel.
            var inNativeCall = false
            try {
                val staged = staging.resolve("chunk-${UUID.randomUUID()}")
                val expectedBytes = minOf(MediaRepository.STREAM_PART, size - offset)
                if (!accountMatches()) return failed()
                coroutineContext.ensureActive()
                inNativeCall = true
                val result = download(staged.absolutePath, offset)
                inNativeCall = false
                coroutineContext.ensureActive()
                if (result !is Outcome.Ok || File(result.value).canonicalFile != staged.canonicalFile ||
                    !staged.isFile || staged.length() != expectedBytes || !accountMatches()
                ) return failed()
                synchronized(lock) {
                    if (stopped) throw CancellationException("Streaming trial stopped")
                    if (!staged.renameTo(destination)) return failed()
                    successes++
                    bytes += expectedBytes
                    offsets.add(offset)
                }
                return Outcome.Ok(destPath)
            } catch (failure: CancellationException) {
                synchronized(lock) { if (!stopped) failures++ }
                throw failure
            } catch (_: Exception) {
                return failed()
            } finally {
                synchronized(lock) {
                    if (inNativeCall) unconfirmed = true
                    active--
                }
            }
        }

        private fun failed(): Outcome<String> = synchronized(lock) {
            failures++
            Outcome.Err("Approved fixture chunk failed validation or download")
        }

        fun snapshot(): ChunkTotals = synchronized(lock) { ChunkTotals(successes, offsets.size, bytes, failures) }

        fun stop() = synchronized(lock) { stopped = true }

        fun nativeQuiescenceConfirmed(): Boolean = synchronized(lock) { stopped && active == 0 && !unconfirmed }
    }

    private class PlaybackEvents : Player.Listener, AnalyticsListener {
        var interrupted = false
            private set
        var bufferingEntries = 0
            private set
        var frameAtEpochMs: Long? = null
            private set

        override fun onRenderedFirstFrame() {
            if (frameAtEpochMs != null) interrupted = true
            frameAtEpochMs = System.currentTimeMillis()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_BUFFERING) bufferingEntries++
        }

        override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
            if (reason == Player.DISCONTINUITY_REASON_SEEK || reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT) {
                interrupted = true
            }
        }

        override fun onLoadError(
            eventTime: AnalyticsListener.EventTime,
            loadEventInfo: LoadEventInfo,
            mediaLoadData: MediaLoadData,
            error: IOException,
            wasCanceled: Boolean,
        ) {
            interrupted = true
        }
    }

    private data class PlaybackSample(
        val activity: UiStateTestActivity,
        val atMs: Long,
        val positionMs: Long,
        val durationMs: Long,
        val state: Int,
        val playing: Boolean,
        val bufferingEntries: Int,
        val frameAtEpochMs: Long?,
        val visible: Boolean,
        val fixtureOnViewer: Boolean,
        val interrupted: Boolean,
    )

    private data class ChunkTotals(val successes: Int, val distinct: Int, val bytes: Long, val failures: Int)
    private data class Refill(val eligible: Long, val window: Int, val jobs: Int)

    private companion object {
        const val FIRST_FRAME_WAIT_MS = 45_000L
        const val OBSERVATION_MS = 10_000L
        const val POLL_MS = 100L
        const val FIRST_FRAME = "media_viewer_first_frame"
        val FRAME = Regex("$FIRST_FRAME ([1-9][0-9]*)ms result=ok")
        val REFILL = Regex("stream:lookahead_refill eligible_parts=([0-9]+) window_offsets=([0-9]+) new_jobs=([0-9]+)")
    }
}
