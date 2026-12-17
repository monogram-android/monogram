package org.monogram.core.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.ImageLoader
import coil.compose.AsyncImage
import coil.compose.rememberAsyncImagePainter
import coil.decode.Decoder
import coil.decode.VideoFrameDecoder
import coil.fetch.SourceResult
import coil.request.CachePolicy
import coil.request.ImageRequest
import coil.request.Options
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.monogram.core.ui.FileRenderMeta
import org.monogram.core.ui.mp4File
import org.monogram.core.ui.peekCachedFileRenderMeta
import org.monogram.core.ui.resolveFileRenderMeta
import org.monogram.core.ui.webmFile
import java.io.File

/**
 * Up to two initials for a letter avatar: the first letter of the first two words.
 * Titles whose words carry no letters or digits (emoji-only names) fall back to `?`.
 */
fun peerInitials(title: String): String {
    val letters = title.trim().split(' ', '\t', '\n', '_', '-', ',', '.')
        .mapNotNull { word -> word.firstOrNull { it.isLetterOrDigit() } }
    return when {
        letters.size >= 2 -> "${letters[0].uppercaseChar()}${letters[1].uppercaseChar()}"
        letters.size == 1 -> letters[0].uppercaseChar().toString()
        else -> "?"
    }
}

/** Circular placeholder for service chats (Saved Messages, archive) instead of initials. */
@Composable
fun ServiceAvatar(
    icon: ImageVector,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    size: Dp = 52.dp,
) {
    Box(
        modifier = modifier
            .size(size)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.primary),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = MaterialTheme.colorScheme.onPrimary,
            modifier = Modifier.size(size * 0.5f),
        )
    }
}

private val DefaultPreviewBlur = PreviewBlurTransformation()

private object AvatarVideoDecoder : Decoder.Factory {
    override fun create(
        result: SourceResult,
        options: Options,
        imageLoader: ImageLoader,
    ): Decoder = VideoFrameDecoder(result.source, options)
}

@Composable
fun rememberAvatarVideoPoster(
    file: File?,
    generation: Long,
): Painter? {
    val context = LocalContext.current
    val video = file?.takeIf { webmFile(it) || mp4File(it) }
    val modified = video?.lastModified()
    val request = remember(context, video, generation, modified) {
        video?.let {
            ImageRequest.Builder(context).data(it)
                .memoryCacheKey("avatar-poster:${it.absolutePath}:${it.length()}:$modified:$generation")
                .decoderFactory(AvatarVideoDecoder).diskCachePolicy(CachePolicy.DISABLED).size(192)
                .crossfade(false).build()
        }
    }
    val painter = rememberAsyncImagePainter(request)
    return painter.takeIf { request != null }
}

@Composable
fun PeerAvatar(
    title: String,
    modifier: Modifier = Modifier,
    size: Dp = 52.dp,
    imageFile: File? = null,
    previewBytes: ByteArray? = null,
    placeholder: Painter? = null,
) {
    val initial = remember(title) { peerInitials(title) }
    val avatarBg = remember(title) {
        org.monogram.core.ui.ColorUtils.generateColorFromHash(title)
    }
    val fileMeta by produceState<FileRenderMeta?>(
        initialValue = peekCachedFileRenderMeta(imageFile),
        key1 = imageFile,
    ) {
        value = if (imageFile == null) null else withContext(Dispatchers.IO) { resolveFileRenderMeta(imageFile) }
    }
    val context = LocalContext.current
    val sizePx = with(LocalDensity.current) { size.roundToPx().coerceAtLeast(1) }
    val resolvedMeta = fileMeta
    val avatarRequest = remember(context, resolvedMeta?.path, resolvedMeta?.length, resolvedMeta?.lastModified, sizePx) {
        resolvedMeta?.takeIf { !it.isVideo }?.let { meta ->
            val key = "${meta.path}:${meta.length}:${meta.lastModified}:$sizePx"
            ImageRequest.Builder(context)
                .data(meta.file)
                .memoryCacheKey(key)
                .diskCacheKey(key)
                .size(sizePx)
                .crossfade(false)
                .build()
        }
    }
    val preview = previewBytes?.takeIf { resolvedMeta == null && it.isNotEmpty() }
    val previewRequest = remember(context, preview) {
        preview?.let { bytes ->
            ImageRequest.Builder(context)
                .data(bytes)
                .memoryCacheKey("peer-stripped:${bytes.size}:${bytes.contentHashCode()}")
                .diskCachePolicy(CachePolicy.DISABLED)
                .crossfade(false)
                .size(128)
                .transformations(DefaultPreviewBlur)
                .build()
        }
    }
    Box(
        modifier = modifier
            .size(size)
            .clip(CircleShape)
            .background(avatarBg.copy(alpha = 0.22f)),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = initial,
            style = MaterialTheme.typography.titleMedium.copy(
                fontSize = if (size >= 80.dp) 34.sp else (size.value * 0.36f).sp,
                fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
            ),
            color = avatarBg,
        )
        if (placeholder != null) {
            Image(
                painter = placeholder,
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
            )
        }
        if (resolvedMeta != null) {
            if (resolvedMeta.isVideo) {
                LoopingVideo(
                    file = resolvedMeta.file,
                    modifier = Modifier
                        .fillMaxSize()
                        .clip(CircleShape),
                    crop = true,
                )
            } else if (avatarRequest != null) {
                AsyncImage(
                    model = avatarRequest,
                    contentDescription = null,
                    modifier = Modifier
                        .fillMaxSize()
                        .clip(CircleShape),
                    contentScale = ContentScale.Crop,
                )
            }
        } else if (previewRequest != null) {
            AsyncImage(
                model = previewRequest,
                contentDescription = null,
                modifier = Modifier
                    .fillMaxSize()
                    .clip(CircleShape),
                contentScale = ContentScale.Crop,
            )
        }
    }
}
