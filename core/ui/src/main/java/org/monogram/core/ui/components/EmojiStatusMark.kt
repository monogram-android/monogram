package org.monogram.core.ui.components

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.monogram.core.ui.FileRenderMeta
import org.monogram.core.ui.peekCachedFileRenderMeta
import org.monogram.core.ui.resolveFileRenderMeta
import java.io.File
import java.util.Collections

private data class EmojiStatusAsset(
    val meta: FileRenderMeta,
    val tgsBytes: ByteArray?,
)

private val tgsCache = Collections.synchronizedMap(
    object : LinkedHashMap<String, ByteArray>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ByteArray>?): Boolean =
            size > 64
    },
)

private fun peekCachedEmojiStatusAsset(file: File?): EmojiStatusAsset? {
    val meta = peekCachedFileRenderMeta(file) ?: return null
    return if (meta.isGzip) {
        val bytes = tgsCache["${meta.path}:${meta.length}:${meta.lastModified}"] ?: return null
        EmojiStatusAsset(meta, bytes)
    } else {
        EmojiStatusAsset(meta, null)
    }
}

/** Custom-emoji status glyph. Missing or non-image files draw nothing. */
@Composable
fun EmojiStatusMark(
    file: File?,
    modifier: Modifier = Modifier,
    size: Dp = 18.dp,
) {
    val asset by produceState<EmojiStatusAsset?>(
        initialValue = peekCachedEmojiStatusAsset(file),
        key1 = file,
    ) {
        value = if (file == null) {
            null
        } else {
            withContext(Dispatchers.IO) {
                val meta = resolveFileRenderMeta(file) ?: return@withContext null
                val bytes = if (meta.isGzip) {
                    val key = "${meta.path}:${meta.length}:${meta.lastModified}"
                    tgsCache[key] ?: runCatching { meta.file.readBytes() }.getOrNull()?.takeIf { it.isNotEmpty() }?.also {
                        if (it.size <= 65_536) tgsCache[key] = it
                    }
                } else {
                    null
                }
                EmojiStatusAsset(meta, bytes)
            }
        }
    }
    val resolved = asset ?: return
    val meta = resolved.meta
    when {
        meta.isGzip -> {
            val bytes = resolved.tgsBytes
            if (bytes != null && bytes.isNotEmpty()) {
                LottieLoop(bytes = bytes, size = size, modifier = modifier)
            }
        }
        meta.isVideo -> {
            LoopingVideo(
                file = meta.file,
                modifier = modifier.size(size),
                crop = false,
            )
        }
        else -> {
            val context = LocalContext.current
            val request = remember(context, meta.path, meta.length, meta.lastModified) {
                val key = "${meta.path}:${meta.length}:${meta.lastModified}"
                ImageRequest.Builder(context)
                    .data(meta.file)
                    .memoryCacheKey(key)
                    .diskCacheKey(key)
                    .crossfade(false)
                    .build()
            }
            AsyncImage(
                model = request,
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = modifier.size(size),
            )
        }
    }
}
