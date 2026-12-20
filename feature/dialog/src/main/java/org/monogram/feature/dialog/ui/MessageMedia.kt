package org.monogram.feature.dialog.ui

import android.net.ConnectivityManager
import android.net.Network
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.monogram.core.common.Outcome
import org.monogram.core.common.PerfLog
import org.monogram.core.common.telegram.TelegramError
import org.monogram.core.models.Message
import org.monogram.core.models.WebpagePreview
import org.monogram.core.ui.DownloadSettings
import org.monogram.core.ui.components.LocalMediaAnimationEnabled
import org.monogram.core.ui.components.MediaPlaceholder
import org.monogram.core.ui.mp4File
import org.monogram.core.ui.perf.RecompositionProbe
import org.monogram.core.ui.rememberStrippedPreview
import org.monogram.feature.dialog.R
import org.monogram.feature.dialog.localOutgoingFile
import org.monogram.network.http.GifMediaSource
import org.monogram.network.http.MediaFetchKind
import org.monogram.network.http.MediaPriority
import org.monogram.network.http.MediaRepository
import org.monogram.network.http.legacyPhotoDisplayCacheKey
import org.monogram.network.http.photoDisplayCacheKey
import java.io.File

private val announcementKinds = setOf(
    "giveaway",
    "giveaway_results",
    "paid_media",
    "game",
    "invoice",
    "story",
    "video_stream",
)

internal fun retainMediaFile(
    current: File?,
    fetched: File?,
): File? = fetched ?: current

internal fun messageMediaDisplayCacheKey(
    kind: String,
    fullKey: String,
): String? = when (kind) {
    "photo", "webpage", "video", "video_note", "gif" -> photoDisplayCacheKey(fullKey)
    else -> null
}

internal val LocalDisplayUpgradeOnline = staticCompositionLocalOf<Boolean?> { null }

private val SafeVideoNameRegex = Regex("[^A-Za-z0-9._-]")

@Composable
internal fun rememberDisplayUpgradeOnline(): Boolean {
    val manager =
        LocalContext.current.getSystemService(ConnectivityManager::class.java) ?: return true
    val initiallyOnline =
        remember(manager) { runCatching { manager.activeNetwork != null }.getOrDefault(true) }
    val online by produceState(initiallyOnline, manager) {
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                value = true
            }

            override fun onLost(network: Network) {
                value = false
            }
        }
        try {
            manager.registerDefaultNetworkCallback(callback)
        } catch (_: SecurityException) {
            return@produceState
        }
        value = manager.activeNetwork != null
        awaitDispose { manager.unregisterNetworkCallback(callback) }
    }
    return online
}

@Composable
private fun displayUpgradeOnline(): Boolean {
    LocalDisplayUpgradeOnline.current?.let { return it }
    return rememberDisplayUpgradeOnline()
}

@Composable
fun MessageMedia(
    message: Message,
    mediaRepository: MediaRepository?,
    modifier: Modifier = Modifier,
    fillBounds: Boolean = false,
    previewOnly: Boolean = false,
    edgeToEdge: Boolean = false,
    onStickerClick: (() -> Unit)? = null,
    onInstantView: ((WebpagePreview) -> Unit)? = null,
    onLongPress: (() -> Unit)? = null,
) {
    val kind = message.mediaKind ?: return
    RecompositionProbe("MessageMedia")
    val animationEnabled = LocalMediaAnimationEnabled.current
    if (kind == "unsupported" || kind in announcementKinds) return
    val localFile =
        localOutgoingFile(message.mediaCacheKey) ?: localOutgoingFile(message.thumbCacheKey)
    if (localFile != null) {
        OutgoingLocalMedia(
            message = message,
            file = localFile,
            modifier = modifier,
            fillBounds = fillBounds,
            edgeToEdge = edgeToEdge,
            onLongPress = onLongPress,
        )
        return
    }
    val downloadState by DownloadSettings.state.collectAsStateWithLifecycle()
    val preset = downloadState.presetFor(downloadState.activeNetwork)
    val fullKey = message.mediaCacheKey ?: return
    val thumbKey = message.thumbCacheKey ?: fullKey
    val displayKey = messageMediaDisplayCacheKey(kind, fullKey)
    val legacyDisplayKey = displayKey?.let { legacyPhotoDisplayCacheKey(fullKey) }
    val sticker = isStickerMedia(kind, message.text ?: message.fileName)
    val stickerSize = stickerDisplaySize(message.mediaWidth, message.mediaHeight)
    val stickerDp = maxOf(stickerSize.first, stickerSize.second)
    val stickerBox = Modifier.size(stickerSize.first.dp, stickerSize.second.dp)
    val photoSize = if (edgeToEdge) {
        bubbleEdgeMediaDisplaySize(kind, message.mediaWidth, message.mediaHeight)
    } else {
        visualMediaDisplaySize(kind, message.mediaWidth, message.mediaHeight)
    }
    val durationAtStart =
        edgeToEdge && !shouldShowMessageCaption(message.mediaKind, message.text, message.fileName)
    val frameW by animateDpAsState(photoSize.first.dp, tween(220), label = "mediaFrameW")
    val frameH by animateDpAsState(photoSize.second.dp, tween(220), label = "mediaFrameH")
    val stickerClick = if (sticker && onStickerClick != null) {
        MediaTapModifier(onTap = onStickerClick, onLongPress = onLongPress)
    } else {
        Modifier
    }
    val (mediaVisible, visibilityModifier) = rememberViewportVisible(fullKey)
    val mediaAnimationEnabled = animationEnabled && mediaVisible
    val mediaModifier = if (sticker) {
        modifier.padding(vertical = 2.dp).then(stickerClick).then(visibilityModifier)
    } else if (fillBounds) {
        modifier.then(visibilityModifier)
    } else {
        modifier.size(frameW, frameH).then(
            if (edgeToEdge) {
                Modifier
            } else {
                Modifier.padding(vertical = 2.dp).clip(RoundedCornerShape(12.dp))
            },
        ).then(visibilityModifier)
    }
    val strippedJpeg = rememberStrippedPreview(
        identity = mediaRepository to thumbKey,
        demand = mediaVisible,
    ) {
        mediaRepository?.inlineThumbJpeg(message)
    }
    var thumbFile by remember(mediaRepository, thumbKey) { mutableStateOf<File?>(null) }
    var currentDisplayFile by remember(mediaRepository, displayKey) { mutableStateOf<File?>(null) }
    var legacyDisplayFile by remember(mediaRepository, legacyDisplayKey) { mutableStateOf<File?>(null) }
    val displayFile = currentDisplayFile ?: legacyDisplayFile
    var fullFile by remember(mediaRepository, fullKey) { mutableStateOf<File?>(null) }
    val cacheGenerationFlow =
        remember(mediaRepository, thumbKey, displayKey, legacyDisplayKey, fullKey) {
            mediaRepository?.cacheGeneration(
                listOfNotNull(
                    thumbKey, displayKey, legacyDisplayKey, fullKey
                )
            )
        }
    var failed by remember(fullKey) { mutableStateOf(false) }
    var fullFailed by remember(fullKey) { mutableStateOf(false) }
    val openMedia = LocalOpenMessageMedia.current
    val albumMessages = LocalAlbumMessages.current
    var playing by remember(fullKey) {
        mutableStateOf(
            kind == "gif" && downloadState.autoplayGifs && preset.allowsFull(
                "gif",
                message.fileSize,
            ),
        )
    }
    val mediaScope = rememberCoroutineScope()
    var wantFull by remember(fullKey) { mutableStateOf(false) }
    var downloadAttempt by remember(fullKey) { mutableStateOf(0) }
    val userOwned by remember(mediaRepository, fullKey) {
        mediaRepository?.userDownloads?.map { fullKey in it }?.distinctUntilChanged() ?: flowOf(
            false,
        )
    }.collectAsStateWithLifecycle(
        initialValue = mediaRepository?.isUserDownload(fullKey) == true,
    )
    val pendingPlayback =
        LocalAudioMessagePlayback.current?.pendingId == "audio:" + message.id.chatId.value + ":" + message.id.id
    val requestFull = wantFull || userOwned || pendingPlayback
    var gifStreamFailed by remember(mediaRepository, fullKey) { mutableStateOf(false) }
    val gifStream: (() -> GifMediaSource?)? = remember(
        kind, mediaRepository, fullKey, message.id, message.fileSize, gifStreamFailed,
    ) {
        if (kind != "gif" || gifStreamFailed || mediaRepository == null || message.fileSize == null) null
        else ({ mediaRepository.openGifSource(message, MediaPriority.GIF_CHAT) })
    }
    var previewFetchDone by remember(fullKey) { mutableStateOf(false) }
    var cacheInvalidation by remember(mediaRepository, fullKey) { mutableStateOf(0) }
    LaunchedEffect(
        mediaRepository, thumbKey, displayKey, legacyDisplayKey, fullKey, cacheGenerationFlow
    ) {
        val repo = mediaRepository ?: return@LaunchedEffect

        suspend fun reconcileCache() {
            val (thumb, currentDisplay, legacyDisplay, full) = withContext(Dispatchers.IO) {
                arrayOf(
                    repo.cachedFile(thumbKey),
                    displayKey?.let(repo::cachedFile),
                    legacyDisplayKey?.let(repo::cachedFile),
                    repo.cachedFile(fullKey),
                )
            }
            val display = currentDisplay ?: legacyDisplay
            val lost =
                (thumbFile != null && thumb == null) || ((currentDisplayFile != null || legacyDisplayFile != null) && display == null) || (fullFile != null && full == null)
            thumbFile = thumb
            currentDisplayFile = currentDisplay
            legacyDisplayFile = legacyDisplay
            fullFile = full
            if (lost) {
                previewFetchDone = display != null || full != null
                cacheInvalidation += 1
            } else if (display != null || full != null) {
                previewFetchDone = true
            }
        }
        reconcileCache()
        cacheGenerationFlow?.collect { reconcileCache() }
    }
    // Other downloads must not invalidate this message's media.
    val progress = remember(mediaRepository, fullKey) {
        mediaRepository?.downloadProgress?.map { it[fullKey] ?: 0L }?.distinctUntilChanged()
            ?: flowOf(0L)
    }

    val upgradeOnline =
        if (mediaVisible && preset.allowsDisplay(kind) && legacyDisplayFile != null && currentDisplayFile == null && fullFile == null) {
            displayUpgradeOnline()
        } else {
            true
        }
    LaunchedEffect(
        thumbKey,
        displayKey,
        fullKey,
        mediaRepository,
        playing,
        requestFull,
        kind,
        downloadAttempt,
        cacheInvalidation,
        previewOnly,
        mediaVisible,
        upgradeOnline,
        preset,
        downloadState.autoplayVideos,
        downloadState.autoplayGifs,
        gifStream,
    ) {
        PerfLog.event("media_effect", "start kind=$kind visible=$mediaVisible")
        val repo = mediaRepository ?: run {
            previewFetchDone = true
            return@LaunchedEffect
        }
        if (shouldCancelOnViewportDetach(mediaVisible, requestFull, false) && !repo.isUserDownload(
                fullKey,
            )
        ) {
            PerfLog.event("media_effect", "detach_cancel kind=$kind")
            repo.cancelRunning(thumbKey)
            displayKey?.let { repo.cancelRunning(it) }
            repo.cancelRunning(fullKey)
            return@LaunchedEffect
        }
        val displayPriority = MediaPriority.VISIBLE
        var fullCancelled = false

        suspend fun fetch(kind: MediaFetchKind): File? = withContext(Dispatchers.IO) {
            var networkTries = 0
            repeat(16) {
                val result = when (kind) {
                    MediaFetchKind.Thumb -> {
                        repo.ensureLocalMessageThumb(
                            message,
                            priority = MediaPriority.THUMB,
                        )
                    }

                    MediaFetchKind.Display -> {
                        repo.ensureLocalMessageDisplay(message, priority = displayPriority)
                    }

                    MediaFetchKind.Full -> {
                        repo.ensureLocalMessageMedia(
                            message,
                            priority = mediaFullPriority(requestFull),
                            retain = wantFull || userOwned,
                        )
                    }
                }
                when (result) {
                    is Outcome.Ok -> {
                        return@withContext result.value
                    }

                    is Outcome.Err -> {
                        if (result.message == "cancelled") {
                            if (kind == MediaFetchKind.Full) fullCancelled = true
                            return@withContext null
                        }
                        if (kind == MediaFetchKind.Display && result.message == "no display size") {
                            return@withContext null
                        }
                        val deferred = result.message == "media deferred"
                        val network = result.telegramError.kind == TelegramError.Kind.Network
                        val floodWait =
                            result.telegramError.retryAfterSeconds?.takeIf { result.telegramError.kind == TelegramError.Kind.Flood }
                        if (deferred || floodWait != null || (network && networkTries < 2)) {
                            if (network) networkTries += 1
                            delay(
                                if (floodWait != null) {
                                    (floodWait.coerceAtLeast(1) + 1) * 1_000L
                                } else {
                                    400L
                                },
                            )
                        } else {
                            return@withContext null
                        }
                    }
                }
            }
            null
        }

        val userRequested = requestFull || (playing && kind != "gif")
        val needFull = (gifStream == null || requestFull) && shouldAutoFetchFullMedia(
            kind,
            userRequested,
            message.fileSize,
            preset,
            autoplayVideos = downloadState.autoplayVideos,
            autoplayGifs = downloadState.autoplayGifs,
        )
        val needDisplay = shouldFetchDisplayPreview(
            kind,
            userRequested,
            message.fileSize,
            preset,
            autoplayVideos = downloadState.autoplayVideos,
            autoplayGifs = downloadState.autoplayGifs,
        )
        val hasDisplay = currentDisplayFile != null || legacyDisplayFile != null
        val waitingForSharp = !hasDisplay && fullFile == null && (needDisplay || needFull)
        if (!waitingForSharp) previewFetchDone = true
        coroutineScope {
            if (shouldFetchMessageThumb(
                    kind,
                    thumbFile != null || (kind == "photo" && (hasDisplay || fullFile != null)),
                    strippedJpeg,
                    thumbKey,
                    fullKey,
                )
            ) {
                launch {
                    thumbFile = fetch(MediaFetchKind.Thumb) ?: thumbFile
                }
            }
            if (needDisplay && upgradeOnline && currentDisplayFile == null && fullFile == null) {
                currentDisplayFile =
                    retainMediaFile(currentDisplayFile, fetch(MediaFetchKind.Display))
            }
            if (needFull && fullFile == null) {
                fullFailed = false
                retainMediaFile(fullFile, fetch(MediaFetchKind.Full))?.let { fullFile = it }
                fullFailed = fullFile == null && !fullCancelled && (playing || requestFull)
                failed =
                    fullFile == null && thumbFile == null && !fullCancelled && (playing || requestFull)
            }
        }
        previewFetchDone = true
    }

    val preview = when (kind) {
        "video", "video_note" -> {
            listOfNotNull(thumbFile, displayFile, fullFile).firstOrNull { stillImageFile(it) }
                ?: thumbFile ?: displayFile ?: fullFile
        }

        "webpage" -> {
            displayFile ?: thumbFile ?: fullFile
        }

        else -> {
            fullFile ?: displayFile ?: thumbFile
        }
    }
    val mediaVisualState = when {
        fullFile != null -> "loaded"
        displayFile != null -> "display"
        thumbFile != null || strippedJpeg != null -> "thumb"
        !previewFetchDone -> "loading"
        else -> "stub"
    }
    var lastMediaVisualState by remember(fullKey) { mutableStateOf<String?>(null) }
    LaunchedEffect(mediaVisualState) {
        if (lastMediaVisualState == mediaVisualState) return@LaunchedEffect
        lastMediaVisualState = mediaVisualState
        PerfLog.event("media_state", "state=$mediaVisualState")
    }
    val stickerFile = fullFile ?: preview
    val webpage = remember(kind, message.fileName) {
        if (kind == "webpage") {
            org.monogram.core.models.WebpagePreviews.parse(message.fileName)
        } else {
            null
        }
    }
    val stickerBytes: ByteArray? = if (!sticker) {
        null
    } else {
        produceState<ByteArray?>(
            initialValue = null,
            mediaRepository,
            fullKey,
            fullFile,
            preview,
            kind,
        ) {
            value = null
            val file = fullFile ?: preview
            if (file != null) {
                value = withContext(Dispatchers.IO) {
                    if (kind == "sticker_animated" || gzipFile(file)) {
                        org.monogram.core.ui.FileLeases.hold(file) {
                            runCatching { file.readBytes() }.getOrNull()
                        }
                    } else {
                        null
                    }
                }
            }
        }.value
    }
    when {
        kind == "webpage" -> {
            val stillThumb = thumbFile?.takeIf { stillImageFile(it) }
            val sharpStill = (displayFile ?: fullFile)?.takeIf { stillImageFile(it) }
            val placeholder = shouldBlurMediaPreview(thumbKey, fullKey, sharpStill != null)
            WebpagePreviewCard(
                preview = webpage,
                thumb = stillThumb,
                image = sharpStill ?: stillThumb.takeIf { !placeholder },
                loading = !previewFetchDone && !failed,
                onInstantView = onInstantView,
                onLongPress = onLongPress,
                modifier = modifier.fillMaxWidth().padding(vertical = 4.dp)
                    .then(visibilityModifier),
            )
        }

        sticker && webmFile(stickerFile) && stickerFile != null -> {
            VpxStickerPlayer(
                file = stickerFile,
                active = mediaAnimationEnabled,
                modifier = mediaModifier.then(stickerBox).then(
                    if (onStickerClick != null) {
                        Modifier.clickable(onClick = onStickerClick)
                    } else {
                        Modifier
                    },
                ),
            )
        }

        sticker && stickerBytes != null && gzipFile(fullFile ?: preview) -> {
            StickerPlayer(
                lottieBytes = stickerBytes!!,
                modifier = mediaModifier.then(stickerBox),
                displaySize = stickerDp.dp,
                active = mediaAnimationEnabled,
            )
        }

        kind == "gif" && (fullFile != null || (playing && gifStream != null)) -> {
            val local = fullFile
            var inlinePositionMs by remember(fullKey) { mutableStateOf<Long?>(null) }
            Box(
                modifier = mediaModifier.then(
                    MediaTapModifier(
                        onTap = { openMedia(message, albumMessages, inlinePositionMs) },
                        onLongPress = onLongPress,
                    ),
                ),
            ) {
                ProgressiveStill(
                    thumb = thumbFile?.takeIf(::stillImageFile),
                    image = (displayFile ?: local)?.takeIf(::stillImageFile),
                    stripped = strippedJpeg,
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    failed = false,
                    failedText = "",
                    modifier = Modifier.fillMaxSize(),
                )
                if (local == null || mp4File(local) || gifImageFile(local)) {
                    PickerVideo(
                        mediaKey = fullKey,
                        file = local,
                        play = mediaAnimationEnabled && playing,
                        extractPoster = mediaVisible,
                        modifier = Modifier.fillMaxSize(),
                        posterCache = mediaRepository?.gifPosters,
                        stream = gifStream,
                        onStreamUnavailable = { gifStreamFailed = true },
                        chat = true,
                        onFramePresented = { inlinePositionMs = it },
                    )
                } else if (webmFile(local)) {
                    VpxStickerPlayer(
                        file = local,
                        active = mediaAnimationEnabled && playing,
                        decodeStill = mediaVisible,
                        extractFallback = false,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }

        kind == "audio" || kind == "voice" -> {
            AudioBubble(
                message = message,
                repository = mediaRepository,
                onLongPress = onLongPress,
                file = fullFile,
                title = message.fileName ?: stringResource(
                    if (kind == "voice") R.string.dialog_media_voice else R.string.dialog_media_audio,
                ),
                durationSeconds = message.mediaDuration,
                voice = kind == "voice",
                loading = requestFull && fullFile == null && !fullFailed,
                failed = fullFailed,
                downloadProgress = progress,
                fileSize = message.fileSize,
                onRequest = {
                    wantFull = true
                    playing = true
                },
                onCancel = {
                    wantFull = false
                    playing = false
                    fullFailed = false
                    failed = false
                    mediaRepository?.cancel(fullKey)
                },
                modifier = modifier.fillMaxWidth().padding(vertical = 2.dp)
                    .then(visibilityModifier),
            )
        }

        !sticker && kind == "document" -> {
            DocumentBubble(
                onLongPress = onLongPress,
                file = fullFile,
                thumb = preview?.takeIf { stillImageFile(it) },
                name = message.fileName ?: message.text
                ?: stringResource(R.string.dialog_media_document),
                size = message.fileSize,
                loading = requestFull && fullFile == null && !fullFailed,
                failed = fullFailed,
                downloadProgress = progress,
                onDownload = {
                    fullFailed = false
                    wantFull = true
                    downloadAttempt += 1
                },
                onRemoveCache = {
                    wantFull = false
                    mediaScope.launch {
                        if (mediaRepository?.removeCachedFile(fullKey) == true) {
                            fullFile = null
                            if (thumbKey == fullKey) thumbFile = null
                            fullFailed = false
                            failed = false
                        }
                    }
                },
                onCancel = {
                    wantFull = false
                    fullFailed = false
                    failed = false
                    mediaRepository?.cancel(fullKey)
                },
                modifier = modifier.fillMaxWidth().padding(vertical = 2.dp)
                    .then(visibilityModifier),
            )
        }

        kind == "video_note" -> {
            if (mediaRepository != null) {
                VideoNoteBubble(
                    message = message,
                    repository = mediaRepository,
                    visible = true,
                    poster = (displayFile ?: fullFile ?: thumbFile)?.takeIf { stillImageFile(it) }
                        ?: thumbFile,
                    onLongPress = onLongPress,
                    modifier = Modifier.padding(vertical = 2.dp).then(visibilityModifier),
                )
            }
        }

        kind == "video" || kind == "gif" -> {
            val loadingFull = playing && fullFile == null && !fullFailed
            val stillThumb = thumbFile?.takeIf { stillImageFile(it) }
            val sharpStill = (displayFile ?: fullFile)?.takeIf { stillImageFile(it) }
            val placeholder = shouldBlurMediaPreview(thumbKey, fullKey, sharpStill != null)
            val inlineVideo = shouldAutoplayChatVideo(
                kind = kind,
                supportsStreaming = message.supportsStreaming,
                sizeBytes = message.fileSize,
                visible = mediaAnimationEnabled,
                autoplayVideos = downloadState.autoplayVideos,
                preset = preset,
            )
            val autoplayVideo = inlineVideo && mediaVisible
            LaunchedEffect(message.id, message.supportsStreaming, autoplayVideo, mediaVisible) {
                if (kind != "video" || !PerfLog.isEnabled()) return@LaunchedEffect
                val name =
                    message.fileName?.replace(SafeVideoNameRegex, "_")?.take(40).orEmpty()
                PerfLog.mark(
                    "stream:autoplay:$name:streaming=${message.supportsStreaming}:start=$autoplayVideo",
                    0L,
                    "result=ok bytes=${message.fileSize ?: 0L}",
                )
            }
            if (kind == "video" && inlineVideo && mediaRepository != null) {
                ChatInlineVideo(
                    message = message,
                    repository = mediaRepository,
                    visible = true,
                    autoplay = true,
                    poster = sharpStill ?: stillThumb,
                    durationSeconds = message.mediaDuration,
                    onOpen = { openMedia(message, albumMessages, null) },
                    onLongPress = onLongPress,
                    compact = fillBounds,
                    durationAtStart = durationAtStart,
                    modifier = mediaModifier,
                )
            } else {
                VideoThumb(
                    thumb = stillThumb,
                    image = sharpStill,
                    stripped = strippedJpeg,
                    durationSeconds = if (kind == "video") message.mediaDuration else null,
                    failed = failed || (playing && fullFailed),
                    loading = loadingFull,
                    previewLoading = shouldShowMediaPreviewSpinner(
                        placeholder,
                        previewFetchDone,
                        failed || (playing && fullFailed),
                    ),
                    downloadProgress = progress,
                    fileSize = message.fileSize,
                    onPlay = {
                        if (kind == "video") {
                            openMedia(message, albumMessages, null)
                        } else if (loadingFull) {
                            playing = false
                            wantFull = false
                            mediaRepository?.cancel(fullKey)
                        } else if (gifStream != null) {
                            playing = true
                        } else {
                            fullFailed = false
                            wantFull = true
                            playing = true
                        }
                    },
                    compact = fillBounds,
                    durationAtStart = durationAtStart,
                    onLongPress = onLongPress,
                    modifier = mediaModifier,
                )
            }
        }

        sticker || kind == "photo" -> {
            val description = stringResource(
                when {
                    sticker -> R.string.dialog_media_sticker
                    else -> R.string.dialog_media_photo
                },
            )
            val loadingFull = kind == "photo" && requestFull && fullFile == null && !fullFailed
            val stillThumb = thumbFile?.takeIf { stillImageFile(it) }
            val sharpStill = (fullFile ?: displayFile)?.takeIf { stillImageFile(it) }
            val placeholder =
                !sticker && shouldBlurMediaPreview(thumbKey, fullKey, sharpStill != null)
            val stillImage = sharpStill ?: stillThumb.takeIf { !placeholder }
            Box(
                modifier = mediaModifier.then(
                    if (sticker) stickerBox else Modifier,
                ).then(
                    if (kind == "photo") {
                        MediaTapModifier(
                            onTap = { openMedia(message, albumMessages, null) },
                            onLongPress = onLongPress,
                        )
                    } else {
                        Modifier
                    },
                ),
                contentAlignment = Alignment.Center,
            ) {
                ProgressiveStill(
                    thumb = stillThumb,
                    image = stillImage,
                    stripped = strippedJpeg,
                    contentDescription = description,
                    contentScale = if (sticker) ContentScale.Fit else ContentScale.Crop,
                    failed = failed && stillThumb == null && stillImage == null,
                    failedText = stringResource(R.string.dialog_media_failed),
                    loading = !loadingFull && shouldShowMediaPreviewSpinner(
                        placeholder,
                        previewFetchDone,
                        failed,
                    ),
                    modifier = Modifier.fillMaxSize(),
                )
                MediaProgressOverlay(
                    visible = loadingFull,
                    downloadProgress = progress,
                    total = message.fileSize,
                )
            }
        }

        kind == "document" -> {
            if (fillBounds) {
                Box(
                    modifier = mediaModifier.background(
                        MaterialTheme.colorScheme.surfaceContainerHighest,
                    ),
                )
            } else {
                MediaPlaceholder(
                    failed = failed,
                    failedText = stringResource(R.string.dialog_media_failed),
                    modifier = modifier.padding(vertical = 4.dp),
                )
            }
        }

        else -> {
            Text(
                text = stringResource(R.string.dialog_media_document),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = modifier.padding(vertical = 4.dp),
            )
        }
    }
}
