package org.monogram

import android.view.View
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.media3.common.Player
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.monogram.core.common.DebugLog
import org.monogram.core.ui.media.MediaAlbumState
import org.monogram.core.ui.media.MediaPlaybackSession
import org.monogram.core.ui.media.MediaSource
import org.monogram.core.ui.media.MediaSurface
import org.monogram.core.ui.media.MediaViewerItem
import org.monogram.core.ui.media.MediaViewerKind
import org.monogram.core.ui.media.MediaViewerShell
import org.monogram.core.ui.media.MediaViewerTheme
import org.monogram.core.ui.theme.MonogramTheme
import java.io.File

class MediaViewerFirstFrameTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test
    fun idlePrepareSamplesFirstFrameButWarmReentryDoesNot() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val file = File.createTempFile("viewer-first-frame-", ".mp4", context.cacheDir)
        val session = MediaPlaybackSession(context.applicationContext)
        val debugLogWasEnabled = DebugLog.enabled
        val operation = "media_viewer_first_frame"
        fun marks() = DebugLog.query(kind = null, text = operation)
            .filter { it.summary.startsWith("$operation ") }

        try {
            instrumentation.context.assets.open("media/video_short.mp4").use { input ->
                file.outputStream().use { input.copyTo(it) }
            }
            DebugLog.install(enabled = true)
            val baseline = marks().firstOrNull()?.id ?: 0L
            fun newMarks() = marks().filter { it.id > baseline }

            val item = MediaViewerItem("first-frame-fixture", MediaViewerKind.VIDEO, MediaSource.Local(file))
            val album = MediaAlbumState(listOf(item))
            var viewerOpen by mutableStateOf(true)
            val ready = hasTestTag("media-video-ready")
            fun awaitRenderedFrame(scenario: ActivityScenario<UiStateTestActivity>, phase: String) {
                try {
                    compose.waitUntil(15_000) {
                        compose.onAllNodes(ready).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
                    }
                } catch (timeout: ComposeTimeoutException) {
                    val roots = compose.onAllNodes(isRoot())
                        .fetchSemanticsNodes(atLeastOneRootRequired = false).size
                    val loading = compose.onAllNodes(hasTestTag("media-video-loading"))
                        .fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
                    var playback = ""
                    instrumentation.runOnMainSync {
                        playback = "player=${session.player.playbackState} " +
                            "playWhenReady=${session.player.playWhenReady} " +
                            "errorCode=${session.player.playerError?.errorCode} surface=${session.surface}"
                    }
                    val activity = scenario.state
                    var window = "unavailable"
                    if (activity.isAtLeast(androidx.lifecycle.Lifecycle.State.CREATED)) {
                        scenario.onActivity { host ->
                            val decor = host.window.decorView
                            window = "visible=${decor.windowVisibility == View.VISIBLE} focus=${decor.hasWindowFocus()}"
                        }
                    }
                    throw AssertionError(
                        "$phase first frame missing: activity=$activity window=[$window] " +
                            "roots=$roots loading=$loading $playback",
                        timeout,
                    )
                }
            }

            instrumentation.runOnMainSync {
                assertEquals(Player.STATE_IDLE, session.player.playbackState)
                assertEquals(0, session.player.mediaItemCount)
            }
            UiStateTestActivity.content = {
                MonogramTheme {
                    MediaViewerTheme {
                        if (viewerOpen) {
                            MediaViewerShell(
                                album = album,
                                onDismiss = { viewerOpen = false },
                                session = session,
                                startMutedOverride = true,
                            )
                        }
                    }
                }
            }
            ActivityScenario.launch(UiStateTestActivity::class.java).use { scenario ->
                awaitRenderedFrame(scenario, "cold")
                val firstMarks = newMarks()
                assertEquals("Fresh viewer render should emit one timing", 1, firstMarks.size)
                assertTrue(
                    "Expected a positive duration and success status",
                    Regex("$operation [1-9][0-9]*ms result=ok").matches(firstMarks.single().summary),
                )

                compose.runOnIdle {
                    session.pause()
                    viewerOpen = false
                }
                compose.onNode(ready).assertDoesNotExist()
                compose.runOnIdle {
                    assertEquals(MediaSurface.MINI_PLAYER, session.surface)
                    assertEquals(Player.STATE_READY, session.player.playbackState)
                    assertEquals(item.id, session.player.currentMediaItem?.mediaId)
                    viewerOpen = true
                }
                compose.runOnIdle {
                    assertEquals(MediaSurface.VIEWER, session.surface)
                    assertEquals(Player.STATE_READY, session.player.playbackState)
                    session.play()
                }

                awaitRenderedFrame(scenario, "warm reentry")
                assertEquals("The new surface should render without another timing", firstMarks, newMarks())
            }
        } finally {
            UiStateTestActivity.content = {}
            instrumentation.runOnMainSync { session.release() }
            DebugLog.install(enabled = debugLogWasEnabled)
            file.delete()
        }
    }
}
