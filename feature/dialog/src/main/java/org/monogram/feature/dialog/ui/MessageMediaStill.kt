package org.monogram.feature.dialog.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import coil.request.CachePolicy
import coil.request.ImageRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.withContext
import org.monogram.core.ui.peekCachedFileRenderMeta
import org.monogram.core.ui.resolveFileRenderMeta
import org.monogram.core.ui.components.MonogramPlaceholder
import org.monogram.core.ui.components.PreviewBlurTransformation
import org.monogram.core.ui.loading.MonogramMediaLoadingOverlay
import org.monogram.feature.dialog.R
import java.io.File

@Composable
internal fun MediaProgressOverlay(
    visible: Boolean,
    modifier: Modifier = Modifier,
    downloadProgress: Flow<Long> = flowOf(0L),
    total: Long? = null,
    uploading: Boolean = false,
) {
    val bytes by downloadProgress.collectAsStateWithLifecycle(initialValue = 0L)
    val fraction = downloadProgressFraction(bytes, total)
    MonogramMediaLoadingOverlay(
        visible = visible,
        modifier = modifier,
        progress = fraction?.let { { fraction } },
        size = 36.dp,
        scrim = Color.Black.copy(alpha = 0.28f),
        color = Color.White,
        trackColor = Color.White.copy(alpha = 0.25f),
        status = if (uploading) stringResource(R.string.dialog_media_uploading) else null,
    )
}

@Composable
private fun rememberStillFile(file: File?): File? {
    val resolved by produceState<File?>(
        initialValue = peekCachedFileRenderMeta(file)?.takeIf { !it.isVideo && !it.isGzip }?.file,
        key1 = file,
    ) {
        value = if (file == null) {
            null
        } else {
            withContext(Dispatchers.IO) {
                resolveFileRenderMeta(file)?.takeIf { !it.isVideo && !it.isGzip }?.file
            }
        }
    }
    return resolved
}

@Composable
internal fun ProgressiveStill(
    thumb: File?,
    image: File?,
    contentDescription: String?,
    contentScale: ContentScale,
    failed: Boolean,
    failedText: String,
    modifier: Modifier = Modifier,
    loading: Boolean = false,
    stripped: ByteArray? = null,
) {
    val context = LocalContext.current
    val sharp = rememberStillFile(image)
    val base = rememberStillFile(thumb)
    val strippedJpeg = stripped?.takeIf { it.isNotEmpty() }
    val hasFile = base != null || sharp != null || strippedJpeg != null
    val blurBase = base != null && base != sharp
    var baseLoaded by remember(base, blurBase) { mutableStateOf(false) }
    var sharpLoaded by remember(sharp) { mutableStateOf(false) }
    var sharpVisible by remember(sharp) { mutableStateOf(false) }
    LaunchedEffect(sharpLoaded, sharp) {
        if (sharpLoaded) {
            if (base != null && base != sharp) delay(220)
            sharpVisible = true
        }
    }
    val previewRequest = remember(strippedJpeg, context) {
        strippedJpeg?.let { localStrippedRequest(context, it) }
    }
    val baseRequest = remember(base, blurBase, context) {
        base?.let { localStillRequest(context, it, crossfade = 0, blur = blurBase) }
    }
    val sharpRequest = remember(sharp, context) {
        sharp?.let {
            localStillRequest(
                context,
                it,
                crossfade = if (base != null && base != sharp) 220 else 0,
            )
        }
    }
    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        if (!hasFile && !failed) {
            MonogramPlaceholder(
                modifier = Modifier.fillMaxSize(),
                shape = RoundedCornerShape(12.dp),
            )
        }
        if (previewRequest != null && !baseLoaded && !sharpVisible) {
            AsyncImage(
                model = previewRequest,
                contentDescription = contentDescription.takeIf { baseRequest == null && sharpRequest == null },
                contentScale = contentScale,
                modifier = Modifier.fillMaxSize(),
            )
        }
        if (baseRequest != null && base != sharp && !sharpVisible) {
            AsyncImage(
                model = baseRequest,
                contentDescription = contentDescription.takeIf { sharpRequest == null },
                contentScale = contentScale,
                modifier = Modifier.fillMaxSize(),
                onSuccess = { baseLoaded = true },
            )
        }
        if (sharpRequest != null) {
            AsyncImage(
                model = sharpRequest,
                contentDescription = contentDescription,
                contentScale = contentScale,
                modifier = Modifier.fillMaxSize(),
                onSuccess = { sharpLoaded = true },
            )
        }
        MediaProgressOverlay(visible = loading && sharp == null && hasFile)
        if (failed && !hasFile) {
            Text(
                text = failedText,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}

@Composable
internal fun MediaTapModifier(
    onTap: () -> Unit,
    onLongPress: (() -> Unit)?,
    role: Role? = null,
): Modifier = if (onLongPress == null) {
    Modifier.clickable(role = role, onClick = onTap)
} else {
    Modifier.combinedClickable(
        role = role,
        onClick = onTap,
        onLongClick = onLongPress,
    )
}

private fun localStillRequest(
    context: android.content.Context,
    file: File,
    crossfade: Int,
    blur: Boolean = false,
): ImageRequest {
    val builder = ImageRequest.Builder(context).data(file)
        .memoryCacheKey(if (blur) "${file.absolutePath}:preview-blur" else file.absolutePath)
        .diskCachePolicy(CachePolicy.DISABLED).crossfade(crossfade)
    if (blur) {
        builder.size(128).transformations(PreviewBlurTransformation())
    }
    return builder.build()
}

private fun localStrippedRequest(
    context: android.content.Context,
    jpeg: ByteArray,
): ImageRequest = ImageRequest.Builder(context).data(jpeg)
    .memoryCacheKey("stripped:${jpeg.size}:${jpeg.contentHashCode()}")
    .diskCachePolicy(CachePolicy.DISABLED).crossfade(0).size(128)
    .transformations(PreviewBlurTransformation()).build()
