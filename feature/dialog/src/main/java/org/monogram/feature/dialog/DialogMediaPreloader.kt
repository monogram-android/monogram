package org.monogram.feature.dialog

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.monogram.core.common.PerfLog
import org.monogram.core.models.Message
import org.monogram.core.models.PeerId
import org.monogram.core.ui.DownloadSettings
import org.monogram.network.http.MediaPriority
import org.monogram.network.http.MediaRepository

class DialogMediaPreloader(
    private val chatId: PeerId,
    private val mediaRepository: MediaRepository?,
    private val prefetchInstantView: suspend (String, Int) -> Unit,
    private val scope: CoroutineScope,
) {
    private var planJob: Job? = null
    private var mediaJob: Job? = null
    private var ivJob: Job? = null
    private var lastSignature: String? = null
    private var lastMediaKeys: Set<String> = emptySet()
    private var previousVisibleId: Int? = null
    private var lastMessages: List<Message>? = null
    private var lastIndexById: Map<Int, Int> = emptyMap()

    fun onVisible(messages: List<Message>, visibleIds: Set<Int>) {
        if (visibleIds.isEmpty()) {
            planJob?.cancel()
            planJob = null
            previousVisibleId = null
            lastSignature = null
            lastMediaKeys = emptySet()
            mediaJob?.cancel()
            ivJob?.cancel()
            mediaJob = null
            ivJob = null
            mediaRepository?.protectCacheKeys("dialog:${chatId.value}", emptySet())
            mediaRepository?.cancelChat(chatId, belowPriority = MediaPriority.VISIBLE)
            return
        }
        val firstUpdate = lastSignature == null
        planJob?.cancel()
        planJob = scope.launch {
            if (!firstUpdate) delay(100)
            val settings = DownloadSettings.state.value
            val plan = withContext(Dispatchers.Default) {
                val indexById =
                    if (messages === lastMessages) {
                        lastIndexById
                    } else {
                        messages.withIndex().associate { (index, message) -> message.id.id to index }.also {
                            lastMessages = messages
                            lastIndexById = it
                        }
                    }
                val visibleIndex = visibleIds.minOfOrNull { indexById[it] ?: Int.MAX_VALUE }?.takeIf { it != Int.MAX_VALUE }
                val previousIndex = previousVisibleId?.let(indexById::get)
                val direction = if (visibleIndex != null && previousIndex != null) {
                    visibleIndex.compareTo(previousIndex)
                } else {
                    0
                }
                previousVisibleId = visibleIndex?.let { messages[it].id.id }
                DialogMediaPreload.plan(
                    messages,
                    visibleIds,
                    autoplayVideos = settings.autoplayVideos,
                    autoplayGifs = settings.autoplayGifs,
                    scrollDirection = direction,
                    indexById = indexById,
                )
            }
            mediaRepository?.protectCacheKeys("dialog:${chatId.value}", plan.mediaKeys)
            val signature = plan.signature()
            if (signature == lastSignature) return@launch
            lastSignature = signature
            val keysChanged = plan.mediaKeys != lastMediaKeys
            lastMediaKeys = plan.mediaKeys
            if (keysChanged || mediaJob?.isActive != true) {
                mediaJob?.cancel()
                val repository = mediaRepository
                mediaJob = scope.launch {
                    repository?.cancelChatAwait(
                        chatId = chatId,
                        belowPriority = MediaPriority.VISIBLE,
                        keepKeys = plan.mediaKeys,
                    )
                    val visible = plan.media.filter { it.priority >= MediaPriority.VISIBLE }
                    val nearby = plan.media.filter { it.priority < MediaPriority.VISIBLE }
                    coroutineScope {
                        visible.forEach { task -> launch { fetch(repository, task) } }
                    }
                    nearby.forEach { task -> launch { fetch(repository, task) } }
                }
            }
            ivJob?.cancel()
            ivJob = scope.launch {
                yield()
                for (page in plan.instantViews) {
                    ensureActive()
                    PerfLog.event("preload_iv")
                    prefetchInstantView(page.url, page.hash)
                }
            }
        }
    }

    fun close() {
        planJob?.cancel()
        planJob = null
        previousVisibleId = null
        lastSignature = null
        lastMediaKeys = emptySet()
        mediaJob?.cancel()
        ivJob?.cancel()
        mediaJob = null
        ivJob = null
        mediaRepository?.protectCacheKeys("dialog:${chatId.value}", emptySet())
        mediaRepository?.cancelChat(chatId, belowPriority = MediaPriority.USER)
    }

    private suspend fun fetch(repository: MediaRepository?, task: DialogMediaPreload.MediaTask) {
        when (task.fetch) {
            DialogMediaPreload.Fetch.Thumb -> {
                if (repository?.inlineThumbJpeg(task.message) != null) return
                repository?.ensureLocalMessageThumb(task.message, task.priority)
            }

            DialogMediaPreload.Fetch.Display ->
                repository?.ensureLocalMessageDisplay(task.message, task.priority)

            DialogMediaPreload.Fetch.Full ->
                repository?.ensureLocalMessageMedia(task.message, task.priority)

            DialogMediaPreload.Fetch.Prefix ->
                repository?.ensureStreamingPrefix(task.message, task.priority)
        }
    }

}
