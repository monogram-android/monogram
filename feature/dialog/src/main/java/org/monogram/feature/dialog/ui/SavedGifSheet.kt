package org.monogram.feature.dialog.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.monogram.core.common.Outcome
import org.monogram.core.models.PeerId
import org.monogram.core.models.SavedGif
import org.monogram.core.ui.components.LocalMediaAnimationEnabled
import org.monogram.core.ui.gzipFile
import org.monogram.core.ui.loading.MonogramLoading
import org.monogram.core.ui.loading.MonogramLoadingInlineSize
import org.monogram.core.ui.mp4File
import org.monogram.core.ui.webmFile
import org.monogram.feature.dialog.PanelBucket
import org.monogram.feature.dialog.R
import org.monogram.network.http.GifMediaSource
import org.monogram.network.http.MediaPriority
import org.monogram.network.http.MediaRepository
import org.monogram.network.http.mediaThumbCacheKey
import java.io.File

@Composable
internal fun SavedGifCell(
    gif: SavedGif,
    mediaRepository: MediaRepository?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier.size(PickerMetrics.GifCell.dp),
    panelLoop: Boolean? = null,
    posterReady: Boolean? = null,
    animationsEnabled: Boolean? = null,
) {
    val animationEnabled = animationsEnabled ?: LocalMediaAnimationEnabled.current
    val (viewportVisible, visibilityModifier) = if (posterReady == null) {
        rememberViewportVisible(gif.cacheKey)
    } else {
        posterReady to Modifier
    }
    val admitPoster = posterReady ?: viewportVisible
    val play = animationEnabled && (panelLoop ?: viewportVisible)
    val key = gif.cacheKey
    val thumbKey = gif.thumbCacheKey ?: mediaThumbCacheKey(key)
    val cacheChanges = remember(mediaRepository, key, thumbKey) {
        mediaRepository?.cacheGeneration(listOf(key, thumbKey))
    }
    val generation = cacheChanges?.collectAsStateWithLifecycle(initialValue = 0L)?.value ?: 0L
    var full by remember(mediaRepository, key) { mutableStateOf<File?>(null) }
    var poster by remember(mediaRepository, thumbKey) { mutableStateOf<File?>(null) }
    var failed by remember(mediaRepository, key) { mutableStateOf(false) }
    var streamFailed by remember(mediaRepository, key, gif.size) { mutableStateOf(false) }
    var retry by remember(mediaRepository, key) { mutableIntStateOf(0) }
    val priority = if (play) MediaPriority.GIF_GRID_CENTER else MediaPriority.GIF_GRID_EDGE
    val stream: (() -> GifMediaSource?)? = remember(mediaRepository, gif, streamFailed, priority) {
        if (gif.size == null || streamFailed || mediaRepository == null) null
        else ({ mediaRepository.openGifSource(gif, priority) })
    }
    val format by produceState<GifFileKind?>(null, full) {
        val file = full
        value = withContext(Dispatchers.IO) {
            when {
                file == null -> null
                mp4File(file) || gifImageFile(file) -> GifFileKind.Software
                webmFile(file) -> GifFileKind.Webm
                gzipFile(file) -> GifFileKind.Tgs
                stillImageFile(file) -> GifFileKind.Image
                else -> null
            }
        }
    }

    LaunchedEffect(mediaRepository, key, thumbKey, generation) {
        val repo = mediaRepository ?: return@LaunchedEffect
        val files = withContext(Dispatchers.IO) { repo.cachedFile(key) to repo.cachedFile(thumbKey) }
        full = files.first
        poster = withContext(Dispatchers.IO) { files.second?.takeIf(::stillImageFile) }
    }
    LaunchedEffect(mediaRepository, thumbKey, viewportVisible, retry) {
        if (posterReady != null || !viewportVisible || poster != null) return@LaunchedEffect
        val repo = mediaRepository ?: return@LaunchedEffect
        val thumb = repo.ensureIndexedMedia(
            PeerId(gif.documentId), 0, thumbKey,
            thumb = gif.thumbCacheKey != key, priority = MediaPriority.THUMB, mediaKind = "gif",
        )
        if (thumb is Outcome.Ok) {
            if (key == thumbKey) full = thumb.value
            else poster = withContext(Dispatchers.IO) { thumb.value.takeIf(::stillImageFile) }
        }
    }
    LaunchedEffect(mediaRepository, key, admitPoster, stream, retry) {
        if (!admitPoster || full != null || stream != null || key == thumbKey) return@LaunchedEffect
        val repo = mediaRepository ?: return@LaunchedEffect
        failed = false
        when (val result = repo.ensureIndexedMedia(
            PeerId(gif.documentId), 0, key,
            thumb = false, priority = priority, mediaKind = "gif",
        )) {
            is Outcome.Ok -> full = result.value
            is Outcome.Err -> failed = poster == null
        }
    }

    Box(
        modifier = modifier
            .clip(MaterialTheme.shapes.small)
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .then(visibilityModifier)
            .clickable {
                if (failed) {
                    streamFailed = false
                    retry++
                } else onClick()
            },
        contentAlignment = Alignment.Center,
    ) {
        val local = full
        val image = local?.takeIf { format == GifFileKind.Image } ?: poster
        if (image != null) {
            AsyncImage(
                model = image,
                contentDescription = stringResource(R.string.dialog_saved_gifs),
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize(),
            )
        } else if (failed) {
            Text(
                text = stringResource(R.string.dialog_retry_thumb),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.labelSmall,
            )
        } else if (local == null) {
            MonogramLoading(size = MonogramLoadingInlineSize)
        }

        when {
            format == GifFileKind.Software || (local == null && stream != null) -> PickerVideo(
                mediaKey = key,
                file = local,
                play = play,
                extractPoster = admitPoster,
                modifier = Modifier.fillMaxSize(),
                posterCache = mediaRepository?.gifPosters,
                stream = stream,
                onStreamUnavailable = { streamFailed = true },
            )

            local != null && (format == GifFileKind.Webm || format == GifFileKind.Tgs) -> {
                val webm = format == GifFileKind.Webm
                if (LocalPanelPool.current != null) {
                    PanelPooledGlyph(
                        documentId = gif.documentId,
                        file = local,
                        playback = PanelCellPlayback(webm && play, !webm && play, PanelBucket.KeyboardSticker, admitPoster),
                        modifier = Modifier.fillMaxSize(),
                    )
                } else if (webm && play) {
                    VpxStickerPlayer(local, active = true, modifier = Modifier.fillMaxSize(), extractFallback = false)
                }
            }
        }
    }
}

private enum class GifFileKind { Software, Webm, Tgs, Image }
