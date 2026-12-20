package org.monogram.feature.dialog.ui

import android.app.ActivityManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.Movie
import android.media.MediaExtractor
import android.media.MediaFormat
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.monogram.core.ui.cachedFileHeader
import org.monogram.core.ui.rememberFileLease
import org.monogram.feature.dialog.posterRequestKey
import org.monogram.feature.dialog.scaledSize
import org.monogram.mtproto.PickerH264
import org.monogram.network.http.GifMediaSource
import org.monogram.network.http.GifPosterCache

@Composable
internal fun PickerVideo(
    mediaKey: String,
    file: File?,
    play: Boolean,
    extractPoster: Boolean,
    modifier: Modifier = Modifier,
    posterCache: GifPosterCache? = null,
    stream: (() -> GifMediaSource?)? = null,
    onStreamUnavailable: () -> Unit = {},
    chat: Boolean = false,
    onFramePresented: ((Long) -> Unit)? = null,
) {
    rememberFileLease(file)
    val profile = gifPlaybackProfile()
    val side = if (chat) profile.chatSide else profile.gridSide
    val intervalNs = 1_000_000_000L / (if (chat) profile.chatFps else profile.gridFps)
    val player = remember(mediaKey, side) { mutableStateOf<GifFrame?>(null) }
    val unavailable = rememberUpdatedState(onStreamUnavailable)
    val framePresented = rememberUpdatedState(onFramePresented)
    val generation = posterCache?.generation?.collectAsStateWithLifecycle()?.value ?: 0L
    val source = remember(file, stream, play, extractPoster, generation) {
        if (file == null && (play || extractPoster)) stream?.invoke() else null
    }
    DisposableEffect(source) {
        onDispose { source?.cancel() }
    }
    Canvas(modifier) {
        player.value?.let { drawPickerFrame(it.image, it.rotation) }
    }
    LaunchedEffect(mediaKey, file, source, intervalNs, play, extractPoster, generation) {
        val key = posterRequestKey("$mediaKey:gif-frame-v1", side)
        player.value = posterCache?.read(key, generation)?.let { GifFrame(it.asImageBitmap(), 0) }
        if (file == null && source == null) {
            if (stream != null && (play || extractPoster)) unavailable.value()
            return@LaunchedEffect
        }
        var produced = false
        suspend fun savePoster(bitmap: Bitmap, rotation: Int) {
            if (posterCache == null || posterCache.cached(key) != null) return
            val upright = withContext(PanelDecodeDispatcher) {
                if (rotation == 0) bitmap.copy(bitmap.config ?: Bitmap.Config.ARGB_8888, false)
                else Bitmap.createBitmap(
                    bitmap, 0, 0, bitmap.width, bitmap.height,
                    Matrix().apply { postRotate(rotation.toFloat()) }, true,
                )
            }
            if (upright != null) posterCache.write(key, generation, upright)
        }
        try {
            if (play && acquireGifDecoder(profile.limit)) {
                try {
                    playGif(file, source, side, intervalNs, posterOnly = false) { bitmap, image, timestampMs ->
                        player.value = image
                        framePresented.value?.invoke(timestampMs)
                        if (!produced) savePoster(bitmap, image.rotation)
                        produced = true
                    }
                } finally {
                    activeGifDecoders.decrementAndGet()
                }
            } else if (extractPoster && player.value == null) {
                player.value = gifPosterLoads.load(key) {
                    var first: GifFrame? = null
                    playGif(file, source, side, intervalNs, posterOnly = true) { bitmap, image, _ ->
                        first = image
                        savePoster(bitmap, image.rotation)
                    }
                    first
                }
                produced = player.value != null
            } else {
                produced = true
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Unsupported or incomplete videos keep the poster.
        } catch (_: UnsatisfiedLinkError) {
            // The poster is also available with the native stub.
        }
        if (!produced && source != null) unavailable.value()
    }
}

internal fun DrawScope.drawPickerFrame(frame: ImageBitmap, rotation: Int = 0) {
    val sideways = rotation % 180 != 0
    val scale = if (sideways) minOf(size.width / frame.height, size.height / frame.width)
    else minOf(size.width / frame.width, size.height / frame.height)
    val width = (frame.width * scale).roundToInt().coerceAtLeast(1)
    val height = (frame.height * scale).roundToInt().coerceAtLeast(1)
    rotate(rotation.toFloat()) {
        drawImage(
            image = frame,
            dstOffset = IntOffset(((size.width - width) / 2).roundToInt(), ((size.height - height) / 2).roundToInt()),
            dstSize = IntSize(width, height),
        )
    }
}

internal enum class GifPlaybackProfile(
    val gridSide: Int, val chatSide: Int, val gridFps: Int, val chatFps: Int, val limit: Int,
) {
    Low(192, 360, 20, 24, 8),
    Average(256, 480, 24, 30, 12),
    High(320, 540, 30, 60, 16),
}

@Composable
internal fun gifPlaybackProfile(): GifPlaybackProfile {
    val context = LocalContext.current
    val refreshRate = LocalView.current.display?.refreshRate ?: 60f
    return remember(context, refreshRate) {
        when {
            context.getSystemService(ActivityManager::class.java)?.isLowRamDevice == true -> GifPlaybackProfile.Low
            refreshRate >= 90f -> GifPlaybackProfile.High
            else -> GifPlaybackProfile.Average
        }
    }
}

private data class GifFrame(val image: ImageBitmap, val rotation: Int)
private val gifPosterLoads = org.monogram.feature.dialog.PosterLoadGate<GifFrame>(0)
private val activeGifDecoders = AtomicInteger()
private val gifReadDispatcher = Dispatchers.IO.limitedParallelism(6)

private fun acquireGifDecoder(limit: Int): Boolean {
    while (true) {
        val current = activeGifDecoders.get()
        if (current >= limit) return false
        if (activeGifDecoders.compareAndSet(current, current + 1)) return true
    }
}

private suspend fun playGif(
    file: File?,
    source: GifMediaSource?,
    side: Int,
    intervalNs: Long,
    posterOnly: Boolean,
    show: suspend (Bitmap, GifFrame, Long) -> Unit,
) {
    if (file != null && withContext(PanelDecodeDispatcher) { gifImageFile(file) }) {
        playLegacyGif(file, side, intervalNs, posterOnly, show)
    } else {
        playPickerVideo(file, source, side, intervalNs, posterOnly, show)
    }
}

@Suppress("DEPRECATION")
private suspend fun playLegacyGif(
    file: File,
    side: Int,
    intervalNs: Long,
    posterOnly: Boolean,
    show: suspend (Bitmap, GifFrame, Long) -> Unit,
) {
    val resources = withContext(PanelDecodeDispatcher) {
        if (file.length() !in 1..(8L * 1024 * 1024)) return@withContext null
        val header = cachedFileHeader(file, 10)?.takeIf { it.size == 10 } ?: return@withContext null
        val width = (header[6].toInt() and 255) or ((header[7].toInt() and 255) shl 8)
        val height = (header[8].toInt() and 255) or ((header[9].toInt() and 255) shl 8)
        if (width !in 1..2048 || height !in 1..2048 || width * height > 1920 * 1080) return@withContext null
        val movie = Movie.decodeFile(file.absolutePath) ?: return@withContext null
        if (movie.width() <= 0 || movie.height() <= 0) return@withContext null
        val (w, h) = scaledSize(width, height, side)
        movie to Array(if (posterOnly) 1 else 2) {
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        }
    } ?: return
    val (movie, bitmaps) = resources
    val frames = bitmaps.map { GifFrame(it.asImageBitmap(), 0) }
    val canvases = withContext(PanelDecodeDispatcher) {
        bitmaps.map { bitmap ->
            android.graphics.Canvas(bitmap).apply {
                scale(bitmap.width.toFloat() / movie.width(), bitmap.height.toFloat() / movie.height())
            }
        }
    }
    val duration = movie.duration().coerceAtLeast(1)
    val start = if (posterOnly) 0L else withFrameNanos { it }
    var next = start
    var back = 0
    while (true) {
        val now = if (posterOnly) start else withFrameNanos { it }
        if (now < next) continue
        next = now - (now - next) % intervalNs + intervalNs
        val bitmap = bitmaps[back]
        val timestampMs = (now - start) / 1_000_000L % duration
        withContext(PanelDecodeDispatcher) {
            movie.setTime(timestampMs.toInt())
            bitmap.eraseColor(android.graphics.Color.TRANSPARENT)
            movie.draw(canvases[back], 0f, 0f)
        }
        show(bitmap, frames[back], timestampMs)
        if (posterOnly || duration <= 1) return
        back = 1 - back
    }
}

private suspend fun playPickerVideo(
    file: File?,
    source: GifMediaSource?,
    side: Int,
    intervalNs: Long,
    posterOnly: Boolean,
    show: suspend (Bitmap, GifFrame, Long) -> Unit,
) {
    var openedExtractor: MediaExtractor? = null
    var handle = 0L
    val readDispatcher = if (source == null) PanelDecodeDispatcher else gifReadDispatcher
    val config = ArrayList<ByteBuffer>(2)
    fun resetDecoder(packet: ByteBuffer, target: Bitmap): Boolean {
        if (handle != 0L) PickerH264.destroy(handle)
        handle = PickerH264.open()
        if (handle == 0L) return false
        for (header in config) {
            if (header.remaining() > packet.capacity()) return false
            packet.clear()
            packet.put(header.duplicate())
            if (PickerH264.decode(handle, packet, packet.position(), target) < 0) return false
        }
        return true
    }
    try {
        val input = withContext(readDispatcher) {
            val extractor = MediaExtractor().also { openedExtractor = it }
            if (file == null) extractor.setDataSource(checkNotNull(source))
            else extractor.setDataSource(file.absolutePath)
            val track = (0 until extractor.trackCount).firstOrNull { index ->
                extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_VIDEO_AVC
            } ?: return@withContext null
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            val width = format.getInteger(MediaFormat.KEY_WIDTH)
            val height = format.getInteger(MediaFormat.KEY_HEIGHT)
            if (width !in 1..3840 || height !in 1..3840 || width * height > 3840 * 2160) return@withContext null
            val rotation = if (format.containsKey(MediaFormat.KEY_ROTATION)) format.getInteger(MediaFormat.KEY_ROTATION) else 0
            val (outWidth, outHeight) = scaledSize(width, height, side)
            val packetSize = if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE).coerceIn(32 * 1024, 4 * 1024 * 1024)
            } else {
                1024 * 1024
            }
            for (key in listOf("csd-0", "csd-1")) {
                format.getByteBuffer(key)?.let { config.add(it) }
            }
            withContext(PanelDecodeDispatcher) {
                val packet = ByteBuffer.allocateDirect(packetSize)
                val bitmaps = Array(if (posterOnly) 1 else 2) {
                    Bitmap.createBitmap(outWidth, outHeight, Bitmap.Config.RGB_565)
                }
                if (resetDecoder(packet, bitmaps[0])) Triple(packet, bitmaps, rotation) else null
            }
        } ?: return
        val extractor = checkNotNull(openedExtractor)
        val (packet, bitmaps, rotation) = input
        val images = bitmaps.map { GifFrame(it.asImageBitmap(), rotation) }
        var back = 0
        var sampleUs = withContext(readDispatcher) { extractor.sampleTime }
        val originUs = sampleUs
        var startedNs = if (posterOnly) 0L else withFrameNanos { it }
        var lastPresentedNs = Long.MIN_VALUE / 2
        var presented = false
        var rejected = 0
        while (true) {
            if (sampleUs == -1L) {
                if (!presented) return
                sampleUs = withContext(readDispatcher) {
                    extractor.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                    extractor.sampleTime
                }
                val restarted = withContext(PanelDecodeDispatcher) {
                    resetDecoder(packet, bitmaps[back])
                }
                if (!restarted) return
                startedNs = withFrameNanos { it }
                presented = false
                continue
            }
            val timestampUs = (sampleUs - originUs).coerceAtLeast(0L)
            val count = withContext(readDispatcher) {
                ensureActive()
                packet.clear()
                val bytes = extractor.readSampleData(packet, 0)
                if (bytes > 0) {
                    extractor.advance()
                    sampleUs = extractor.sampleTime
                }
                bytes
            }
            if (count <= 0) return
            val targetNs = startedNs + timestampUs.coerceAtMost(60_000_000L) * 1_000
            val nowNs = System.nanoTime()
            val skip = presented && (nowNs - targetNs > 80_000_000L ||
                targetNs + intervalNs / 2 < lastPresentedNs + intervalNs)
            val result = withContext(PanelDecodeDispatcher) {
                if (count <= packet.capacity()) {
                    PickerH264.decode(handle, packet, count, if (skip) null else bitmaps[back])
                } else {
                    -1
                }
            }
            if (result < 0) {
                if (++rejected >= 12) return
                continue
            }
            rejected = 0
            if (result == 0 || skip) continue
            if (posterOnly) {
                show(bitmaps[back], images[back], timestampUs / 1_000L)
                return
            }
            val earliest = maxOf(targetNs, lastPresentedNs + intervalNs)
            var now = withFrameNanos { it }
            while (now < earliest) now = withFrameNanos { it }
            show(bitmaps[back], images[back], timestampUs / 1_000L)
            back = 1 - back
            lastPresentedNs = now
            presented = true
        }
    } finally {
        withContext(NonCancellable + PanelDecodeDispatcher) {
            if (handle != 0L) PickerH264.destroy(handle)
        }
        source?.cancel()
        withContext(NonCancellable + readDispatcher) {
            try {
                openedExtractor?.release()
            } finally {
                source?.close()
            }
        }
    }
}
