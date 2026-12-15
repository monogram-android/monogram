package org.monogram.feature.dialog

import org.monogram.core.models.Message
import org.monogram.core.models.WebpagePreviews
import org.monogram.core.ui.AutoDownloadPreset
import org.monogram.core.ui.DownloadSettings
import org.monogram.feature.dialog.ui.shouldAutoFetchFullMedia
import org.monogram.network.http.MediaPriority
import org.monogram.network.http.photoDisplayCacheKey

object DialogMediaPreload {
    const val WINDOW_RADIUS = 6

    private val PRELOAD_KINDS = setOf(
        "photo",
        "webpage",
        "video",
        "gif",
        "sticker",
        "sticker_animated",
        "sticker_video",
        "document",
    )
    private val STICKER_KINDS = setOf("sticker", "sticker_animated", "sticker_video")

    enum class Fetch { Thumb, Display, Full, Prefix }

    data class MediaTask(
        val message: Message,
        val fetch: Fetch,
        val priority: Int,
        val cacheKey: String,
    )

    data class InstantViewTask(
        val url: String,
        val hash: Int,
        val visible: Boolean,
    )

    data class Plan(
        val visibleRange: IntRange,
        val window: IntRange,
        val media: List<MediaTask>,
        val instantViews: List<InstantViewTask>,
    ) {
        val mediaKeys: Set<String> get() = media.mapTo(LinkedHashSet()) { it.cacheKey }

        fun signature(): String = buildString {
            append(visibleRange.first)
            append(':')
            append(visibleRange.last)
            append('|')
            append(window.first)
            append(':')
            append(window.last)
            append('|')
            media.forEach { task ->
                append(task.cacheKey)
                append(':')
                append(task.fetch.name)
                append(':')
                append(task.priority)
                append(',')
            }
            instantViews.forEach { page ->
                append(page.url)
                append('#')
                append(page.hash)
                append(',')
            }
        }
    }

    fun plan(
        messages: List<Message>,
        visibleIds: Set<Int>,
        radius: Int = WINDOW_RADIUS,
        preset: AutoDownloadPreset = DownloadSettings.activePreset(),
        autoplayVideos: Boolean = true,
        autoplayGifs: Boolean = true,
        scrollDirection: Int = 0,
        indexById: Map<Int, Int>? = null,
    ): Plan {
        if (messages.isEmpty()) {
            return Plan(IntRange.EMPTY, IntRange.EMPTY, emptyList(), emptyList())
        }
        val viewportIds = visibleIds.ifEmpty { setOf(messages.first().id.id) }
        var minVisible = Int.MAX_VALUE
        var maxVisible = Int.MIN_VALUE
        if (indexById != null) {
            for (id in viewportIds) {
                val index = indexById[id] ?: continue
                if (index < minVisible) minVisible = index
                if (index > maxVisible) maxVisible = index
            }
        } else {
            for (index in messages.indices) {
                if (messages[index].id.id in viewportIds) {
                    if (index < minVisible) minVisible = index
                    if (index > maxVisible) maxVisible = index
                }
            }
        }
        if (minVisible > maxVisible) {
            return Plan(IntRange.EMPTY, IntRange.EMPTY, emptyList(), emptyList())
        }
        val visibleRange = minVisible..maxVisible
        val boundedRadius = radius.coerceAtLeast(0)
        val ahead = boundedRadius + boundedRadius / 2
        val behind = boundedRadius * 2 - ahead
        val before = when {
            scrollDirection < 0 -> ahead
            scrollDirection > 0 -> behind
            else -> boundedRadius
        }
        val after = when {
            scrollDirection > 0 -> ahead
            scrollDirection < 0 -> behind
            else -> boundedRadius
        }
        val window =
            (visibleRange.first - before).coerceAtLeast(0)..(visibleRange.last + after).coerceAtMost(
                messages.lastIndex
            )
        val media = ArrayList<MediaTask>()
        val instantViews = ArrayList<InstantViewTask>()
        val seenIv = HashSet<String>()
        for (index in window) {
            val message = messages[index]
            val kind = message.mediaKind
            val visible = index in visibleRange
            val priority = if (visible) MediaPriority.VISIBLE else MediaPriority.DEFAULT
            if (kind in PRELOAD_KINDS) {
                val distinctThumb =
                    message.thumbCacheKey?.takeUnless { it == message.mediaCacheKey }
                // Documents have no synthetic thumb. Prefetch only a real preview.
                val thumbKey = when {
                    kind == "document" -> distinctThumb
                    distinctThumb != null -> distinctThumb
                    else -> message.mediaCacheKey?.let { "$it:thumb" }
                }
                if (!thumbKey.isNullOrBlank()) {
                    val thumbPriority = if (visible) MediaPriority.THUMB else MediaPriority.IDLE
                    media += MediaTask(message, Fetch.Thumb, thumbPriority, thumbKey)
                }
                val fullKey = message.mediaCacheKey
                val sticker = kind in STICKER_KINDS
                val size = message.fileSize
                val wantFull = when {
                    sticker -> {
                        visible
                    }

                    else -> {
                        shouldAutoFetchFullMedia(
                            kind,
                            userRequested = false,
                            sizeBytes = size,
                            preset = preset,
                            autoplayVideos = autoplayVideos,
                            autoplayGifs = autoplayGifs,
                        )
                    }
                }
                val streamPrefix =
                    kind == "video" && message.supportsStreaming && (wantFull || preset.allowsStream(
                        kind,
                        size
                    ))
                if (!fullKey.isNullOrBlank() && streamPrefix) {
                    media += MediaTask(message, Fetch.Prefix, priority, "$fullKey:prefix")
                } else if (!fullKey.isNullOrBlank() && wantFull) {
                    media += MediaTask(message, Fetch.Full, priority, fullKey)
                } else if (visible && !fullKey.isNullOrBlank() && preset.allowsDisplay(
                        kind,
                        size,
                    )
                ) {
                    media += MediaTask(
                        message,
                        Fetch.Display,
                        MediaPriority.VISIBLE,
                        photoDisplayCacheKey(fullKey),
                    )
                }
            }
            if (kind == "webpage") {
                val preview = WebpagePreviews.parse(message.fileName)
                if (preview != null && preview.offersInstantView && seenIv.add(preview.url)) {
                    instantViews += InstantViewTask(preview.url, preview.hash, visible)
                }
            }
        }
        media.sortByDescending { it.priority }
        instantViews.sortByDescending { it.visible }
        return Plan(visibleRange, window, media, instantViews)
    }
}
