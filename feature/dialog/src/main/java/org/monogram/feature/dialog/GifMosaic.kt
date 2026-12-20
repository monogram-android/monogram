package org.monogram.feature.dialog

import androidx.compose.runtime.Immutable
import kotlin.math.abs
import org.monogram.core.models.SavedGif

@Immutable
internal data class GifMosaicRow(
    val start: Int,
    val id: Long,
    val gifs: List<SavedGif>,
    val widths: List<Float>,
    val height: Float,
)

internal fun gifMosaic(
    gifs: List<SavedGif>,
    width: Float,
    targetHeight: Float,
    spacing: Float,
    maxItems: Int,
): List<GifMosaicRow> = buildList {
    if (width <= 0f || maxItems <= 0) return@buildList
    val aspects = gifs.map { gif ->
        val w = gif.width ?: 0
        val h = gif.height ?: 0
        if (w > 0 && h > 0) (w.toFloat() / h).coerceIn(0.5f, 2.5f) else 1f
    }
    var start = 0
    while (start < gifs.size) {
        var end = start + 1
        var sum = aspects[start]
        while (end < gifs.size && end - start < maxItems) {
            val currentWidth = sum * targetHeight + (end - start - 1) * spacing
            val nextWidth = currentWidth + spacing + aspects[end] * targetHeight
            if (nextWidth >= width && abs(currentWidth - width) < abs(nextWidth - width)) break
            sum += aspects[end++]
            if (nextWidth >= width) break
        }
        val fit = ((width - (end - start - 1) * spacing) / sum).coerceAtLeast(1f)
        val height = if (end == gifs.size) minOf(targetHeight, fit) else fit
        add(
            GifMosaicRow(
                start = start,
                id = gifs[start].documentId,
                gifs = gifs.subList(start, end).toList(),
                widths = (start until end).map { aspects[it] * height },
                height = height,
            ),
        )
        start = end
    }
}
