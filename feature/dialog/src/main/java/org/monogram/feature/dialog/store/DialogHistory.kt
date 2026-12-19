package org.monogram.feature.dialog.store

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.monogram.core.common.AppLog
import org.monogram.core.common.Outcome
import org.monogram.core.common.PerfLog
import org.monogram.core.common.telegram.TelegramError
import org.monogram.core.models.ForumIo
import org.monogram.core.models.Message
import org.monogram.feature.dialog.HISTORY_CACHE_LIMIT
import org.monogram.feature.dialog.HISTORY_PAGE_LIMIT
import org.monogram.feature.dialog.SEARCH_DEBOUNCE_MS
import org.monogram.feature.dialog.atHistoryOldest
import org.monogram.feature.dialog.contiguousOlderCache
import org.monogram.feature.dialog.dateJumpCacheWindow
import org.monogram.feature.dialog.historyHasMore
import org.monogram.feature.dialog.jumpNeedsFetch
import org.monogram.feature.dialog.mergeLiveEdgeMessages
import org.monogram.feature.dialog.nextPinnedIndex
import org.monogram.feature.dialog.paintHistoryWindow
import org.monogram.feature.dialog.parsePinnedIds
import org.monogram.feature.dialog.pinnedMetaKey
import org.monogram.feature.dialog.unreadAnchorId
import org.monogram.network.bridge.getInitialDialogHistoryPage
import org.monogram.network.bridge.message.HistoryPage
import kotlin.time.Duration.Companion.milliseconds

private const val MAX_NEWER_HISTORY_SCANS = 3

internal suspend fun DialogExecutor.hydrateSenderTags(generation: Int = historyGen) {
    if (generation != historyGen || snapshot().senderTags.isNotEmpty()) return
    val ram = memory.tags.get(chatId.value)
    if (ram.isNotEmpty()) {
        emit(Msg.SenderTags(ram))
        return
    }
    val parsed =
        org.monogram.feature.dialog.parseSenderTags(
            sessionStore?.readMeta(
                org.monogram.feature.dialog
                    .tagsMetaKey(chatId.value),
            ),
        )
    if (generation != historyGen || snapshot().senderTags.isNotEmpty() || parsed.isEmpty()) return
    memory.tags.put(chatId.value, parsed)
    emit(Msg.SenderTags(parsed))
}

internal suspend fun DialogExecutor.hydratePinned(generation: Int = historyGen) {
    if (generation != historyGen || pinnedRequested || snapshot().pinnedMessages.isNotEmpty()) return
    val ids = parsePinnedIds(sessionStore?.readMeta(pinnedMetaKey(chatId.value)))
    if (ids.isEmpty()) return
    val messages =
        warmup
            ?.let { cache ->
                if (cache.usesIoDispatcher) {
                    withContext(Dispatchers.IO) { cache.messagesByIds(chatId, ids) }
                } else {
                    cache.messagesByIds(chatId, ids)
                }
            }.orEmpty()
    if (generation != historyGen || pinnedRequested || snapshot().pinnedMessages.isNotEmpty() || messages.isEmpty()) return
    emit(Msg.Pinned(messages))
    rememberPinned()
}

internal fun DialogExecutor.loadPinned(force: Boolean = false) {
    if (!force && pinnedRequested) return
    if (!force && snapshot().pinnedMessages.isNotEmpty()) {
        pinnedRequested = true
        rememberPinned()
        return
    }
    pinnedRequested = true
    pinnedLoadJob?.cancel()
    pinnedLoadJob =
        work.launch {
            when (val result = client.getPinnedMessages(chatId)) {
                is Outcome.Ok -> {
                    emit(Msg.Pinned(result.value))
                    rememberPinned()
                }

                is Outcome.Err -> {
                    Unit
                }
            }
        }
}

internal fun DialogExecutor.nextPinned() {
    val current = snapshot()
    if (current.pinnedMessages.isEmpty()) {
        loadPinned()
        return
    }
    var index = current.pinnedIndex.coerceIn(0, current.pinnedMessages.lastIndex)
    if (current.anchorMessageId == current.pinnedMessages[index].id.id && current.pinnedMessages.size > 1) {
        index = nextPinnedIndex(index, current.pinnedMessages.size)
        emit(Msg.PinnedIndex(index))
        rememberPinned()
    }
    jumpToPinned(current.pinnedMessages[index].id.id)
}

internal fun DialogExecutor.jumpToPinned(messageId: Int) {
    val current = snapshot()
    val index = current.pinnedMessages.indexOfFirst { it.id.id == messageId }
    if (index >= 0) {
        emit(Msg.PinnedIndex(index))
        rememberPinned()
    }
    emit(Msg.PinnedListOpen(false))
    jumpToMessageId(messageId)
}

internal fun DialogExecutor.jumpToMessage(
    messageId: Int,
    atTop: Boolean = false,
) {
    if (messageId <= 0) return
    jumpToMessageId(messageId, atTop = atTop)
}

internal fun DialogExecutor.jumpToMessageId(
    messageId: Int,
    atTop: Boolean = false,
) {
    if (!jumpNeedsFetch(snapshot().messages, messageId)) {
        // Even an in-window jump supersedes an older network jump/pagination request.
        historyGen += 1
        historyJob?.cancel()
        emit(Msg.HistoryRetrying(false))
        emit(Msg.HistoryError(null))
        olderRequestId++
        activeOlderRequestId = null
        newerRequestId++
        activeNewerRequestId = null
        emit(Msg.Loading(false))
        emit(Msg.LoadingOlder(false))
        emit(Msg.LoadingNewer(false))
        emit(Msg.Anchor(messageId, atTop = atTop))
        return
    }
    historyGen += 1
    emit(Msg.HistoryRetrying(false))
    emit(Msg.HistoryError(null))
    val gen = historyGen
    cachedOlderTail = emptyList()
    olderRequestId++
    activeOlderRequestId = null
    newerRequestId++
    activeNewerRequestId = null
    emit(Msg.LoadingOlder(false))
    emit(Msg.LoadingNewer(false))
    emit(Msg.Loading(true))
    historyJob?.cancel()
    historyJob =
        work.launch(PerfLog.OpTrace()) {
            if (ForumIo.historyThreadId(threadTopMsgId) <= 0) {
                val around =
                    warmup?.historySlice(
                        chatId,
                        beforeId = messageId + 1,
                        limit = HISTORY_PAGE_LIMIT,
                    )
                if (gen == historyGen && around != null && around.rows.isNotEmpty()) {
                    serverHistoryBoundaryId = around.rows.minOf { it.id.id }
                    emit(Msg.Messages(around.rows, fromCache = true, replace = true))
                    emit(Msg.Anchor(messageId, atTop = atTop))
                    emit(Msg.HasOlder(!around.confirmedStart))
                    if (around.covered) {
                        emit(Msg.Loading(false))
                        return@launch
                    }
                }
            }
            when (
                val result =
                    topicOrHistoryPage(
                        offsetId = messageId,
                        addOffset = -20,
                    )
            ) {
                is Outcome.Ok -> {
                    if (gen != historyGen) return@launch
                    // A jump replaces the visible window with a server page, so its
                    // continuation must replace the prior window's network cursor too.
                    val minId = result.value.minOfOrNull { it.id.id }
                    serverHistoryBoundaryId = minId
                    emit(
                        Msg.Messages(result.value, fromCache = false, replace = true),
                    )
                    // A centered jump page is not a newest-edge fetch: a short page still
                    // has older history unless the server returned the true first message.
                    emit(Msg.HasOlder(minId != null && !atHistoryOldest(minId)))
                    // Anchor belongs to the committed jump window; publish it before any
                    // suspending enrichment so an obsolete jump cannot overwrite a newer one.
                    emit(Msg.Anchor(messageId, atTop = atTop))
                    resolveSendersLater(result.value)
                    warmup?.upsertMessages(result.value)
                    sessionStore?.upsertPeerMins(result.value)
                }

                is Outcome.Err -> {
                    if (gen == historyGen) {
                        handleError(result.telegramError, false)
                    }
                }
            }
            if (gen == historyGen) emit(Msg.Loading(false))
        }
}

internal fun DialogExecutor.inCommentThread(message: Message): Boolean =
    messageBelongsToThread(
        message = message,
        threadTopMsgId = threadTopMsgId,
        knownMessages = snapshot().messages + message,
        isForum = snapshot().isForum,
    )

internal suspend fun DialogExecutor.olderHistoryPage(
    limit: Int,
    offsetId: Int,
    reusePrepared: Boolean = false,
): Outcome<HistoryPage> {
    val generation = historyGen
    var cursor = offsetId
    while (true) {
        val result = if (reusePrepared && cursor == 0) {
            client.getInitialDialogHistoryPage(chatId, limit)
        } else {
            client.getOlderHistoryPage(chatId, limit, cursor)
        }
        if (result !is Outcome.Ok) return result
        val page = result.value
        val next = page.nextOffsetId?.takeIf { it > 0 && (cursor == 0 || it < cursor) }
        if (next == null) return Outcome.Ok(page.copy(nextOffsetId = null))
        if (generation != historyGen || page.messages.isNotEmpty() ||
            !historyHasMore(
                page.rawCount,
                limit,
            ) || atHistoryOldest(next)
        ) {
            return result
        }
        cursor = next
    }
}

internal suspend fun DialogExecutor.topicOrHistoryPage(
    limit: Int = HISTORY_PAGE_LIMIT,
    offsetId: Int = 0,
    offsetDate: Int = 0,
    addOffset: Int = 0,
): Outcome<List<Message>> {
    val historyTop = ForumIo.historyThreadId(threadTopMsgId)
    return if (historyTop > 0) {
        client.getReplies(chatId, historyTop, limit, offsetId, addOffset)
    } else {
        client.getHistoryPage(
            chatId = chatId,
            limit = limit,
            offsetId = offsetId,
            offsetDate = offsetDate,
            addOffset = addOffset,
        )
    }
}

internal suspend fun DialogExecutor.publishPaintedHistory(
    incoming: List<Message>,
    fromCache: Boolean,
    liveEdge: Boolean,
    generation: Int? = null,
) {
    val current = snapshot().messages
    val held = cachedOlderTail
    val paintWindow = {
        val source =
            if (liveEdge && (current.isNotEmpty() || held.isNotEmpty())) {
                mergeLiveEdgeMessages(current + held, incoming)
            } else {
                incoming
            }
        paintHistoryWindow(source)
    }
    val (paint, tail) =
        if (current.size + held.size + incoming.size <= 64) {
            paintWindow()
        } else {
            withContext(markupContext) { paintWindow() }
        }
    if (generation != null && generation != historyGen) return
    cachedOlderTail = tail
    if (current != paint) {
        emit(
            Msg.Messages(
                paint,
                fromCache = fromCache,
                replace = !fromCache,
                liveEdge = liveEdge,
            ),
        )
    }
    if (tail.isNotEmpty()) emit(Msg.HasOlder(true))
}

internal class HistoryPageAdmission {
    private var nearEdge = false
    private var pausedPage: Pair<Int, Int>? = null

    fun sample(
        nearEdge: Boolean,
        generation: Int,
        cursor: Int?,
    ): Boolean {
        this.nearEdge = nearEdge
        val page = cursor?.let { generation to it }
        if (!nearEdge || pausedPage != page) pausedPage = null
        return nearEdge && pausedPage == null
    }

    fun pause(
        generation: Int,
        cursor: Int,
    ) {
        pausedPage = generation to cursor
    }

    fun failed(generation: Int, cursor: Int) {
        if (nearEdge) pause(generation, cursor)
    }
}

internal fun DialogExecutor.loadOlder(prefetch: Boolean = false) {
    if (snapshot().loadingOlder) return
    if (snapshot().messages.isEmpty() && cachedOlderTail.isEmpty()) return
    if (snapshot().error?.requiresReauth == true) return
    emit(Msg.LoadingOlder(true, prefetch))
    if (cachedOlderTail.isNotEmpty()) {
        // The cache tail is leftover from the same paint source, but still apply the
        // continuity filter so a sparse first-page island cannot skip 15 days on scroll.
        val oldestVisible = snapshot().messages.minByOrNull { it.id.id }
        val cached =
            if (oldestVisible == null) {
                emptyList()
            } else {
                contiguousOlderCache(
                    oldestVisible = oldestVisible,
                    cachedOlder = cachedOlderTail,
                    window = snapshot().messages + cachedOlderTail,
                )
            }
        cachedOlderTail = emptyList()
        if (cached.isNotEmpty()) {
            emit(Msg.AppendOlder(cached))
            emit(Msg.HasOlder(true))
        }
        if (prefetch && anchorToUnread && anchorUnreadIfNeeded()) {
            emit(Msg.LoadingOlder(false))
            return
        }
    }
    val oldest =
        snapshot().messages.minByOrNull { it.id.id } ?: run {
            emit(Msg.LoadingOlder(false))
            return
        }
    if (!snapshot().hasOlder) {
        emit(Msg.LoadingOlder(false))
        continueUnreadPaging()
        return
    }
    if (snapshot().error?.requiresReauth == true) {
        emit(Msg.LoadingOlder(false))
        return
    }
    // A local cache can contain ID 1 while missing the IDs between it and the
    // server page. Only a server-derived cursor may establish the true endpoint.
    if (serverHistoryBoundaryId?.let(::atHistoryOldest) == true) {
        emit(Msg.HasOlder(false))
        emit(Msg.LoadingOlder(false))
        continueUnreadPaging()
        return
    }
    val gen = historyGen
    val requestId = ++olderRequestId
    activeOlderRequestId = requestId
    olderJob?.cancel()
    olderJob =
        work.launch(PerfLog.OpTrace()) {
            fun ownsRequest() = gen == historyGen && activeOlderRequestId == requestId
            if (!ownsRequest()) return@launch
            val historyTop = ForumIo.historyThreadId(threadTopMsgId)
            val boundaryId =
                serverHistoryBoundaryId ?: run {
                    emit(Msg.LoadingOlder(false))
                    return@launch
                }
            if (!ownsRequest()) return@launch
            val slice =
                warmup?.historySlice(chatId, beforeId = boundaryId, limit = HISTORY_PAGE_LIMIT)
            if (!ownsRequest()) return@launch
            var visibleSliceRows = emptyList<Message>()
            if (slice != null && slice.rows.isNotEmpty()) {
                val nearestHoleEnd = slice.holes.maxOfOrNull { it.last }
                val connectedRows =
                    when {
                        slice.covered -> slice.rows
                        nearestHoleEnd != null -> slice.rows.filter { it.id.id > nearestHoleEnd }
                        else -> emptyList()
                    }
                visibleSliceRows =
                    if (historyTop > 0) {
                        filterThreadMessages(connectedRows, threadTopMsgId, snapshot().isForum)
                    } else {
                        connectedRows
                    }
                if (visibleSliceRows.isNotEmpty()) {
                    emit(Msg.AppendOlder(visibleSliceRows))
                    resolveSendersLater(visibleSliceRows)
                }
            }
            if (slice != null && slice.covered &&
                (
                    if (historyTop > 0) {
                        visibleSliceRows.size == HISTORY_PAGE_LIMIT || slice.confirmedStart
                    } else {
                        slice.rows.size == HISTORY_PAGE_LIMIT || slice.confirmedStart
                    }
                    )
            ) {
                slice.rows.minOfOrNull { it.id.id }?.let { serverHistoryBoundaryId = it }
                emit(Msg.HasOlder(!slice.confirmedStart))
                emit(Msg.LoadingOlder(false))
                activeOlderRequestId = null
                continueUnreadPaging()
                return@launch
            }
            when (
                val result =
                    if (historyTop > 0) {
                        when (
                            val replies =
                                client.getReplies(
                                    chatId,
                                    historyTop,
                                    HISTORY_PAGE_LIMIT,
                                    offsetId = boundaryId,
                                )
                        ) {
                            is Outcome.Err -> {
                                replies
                            }

                            is Outcome.Ok -> {
                                Outcome.Ok(
                                    HistoryPage(
                                        replies.value,
                                        replies.value.size,
                                        replies.value.minOfOrNull { it.id.id },
                                    ),
                                )
                            }
                        }
                    } else {
                        olderHistoryPage(HISTORY_PAGE_LIMIT, boundaryId)
                    }
            ) {
                is Outcome.Ok -> {
                    if (!ownsRequest()) return@launch
                    val (messages, rawCount, next) = result.value
                    if (!ownsRequest()) return@launch
                    emit(Msg.AppendOlder(messages))
                    serverHistoryBoundaryId = next?.takeIf { it < boundaryId } ?: boundaryId
                    if (gen != historyGen) {
                        emit(Msg.LoadingOlder(false))
                        return@launch
                    }
                    emit(Msg.HasOlder(next != null && next < boundaryId && historyHasMore(rawCount)))
                    emit(Msg.LoadingOlder(false))
                    activeOlderRequestId = null
                    if (warmup?.usesIoDispatcher == true || sessionStore != null) {
                        withContext(Dispatchers.IO) {
                            if (historyTop <= 0) {
                                warmup?.cacheHistoryPage(
                                    chatId,
                                    messages,
                                    olderBoundary = boundaryId,
                                    reachesOldest = !historyHasMore(rawCount),
                                )
                            } else {
                                warmup?.upsertMessages(messages)
                            }
                            sessionStore?.upsertPeerMins(messages)
                        }
                    } else {
                        if (historyTop <= 0) {
                            warmup?.cacheHistoryPage(
                                chatId,
                                messages,
                                olderBoundary = boundaryId,
                                reachesOldest = !historyHasMore(rawCount),
                            )
                        } else {
                            warmup?.upsertMessages(messages)
                        }
                        sessionStore?.upsertPeerMins(messages)
                    }
                    continueUnreadPaging()
                    resolveSendersLater(messages)
                }

                is Outcome.Err -> {
                    if (ownsRequest()) {
                        // A failed page is not an end-of-history signal. Preserve the cursor and
                        // keep the retry path available for transient network/offline failures.
                        olderPageAdmission.failed(gen, boundaryId)
                        handleError(result.telegramError, false)
                        emit(Msg.HasOlder(true))
                        emit(Msg.LoadingOlder(false))
                        activeOlderRequestId = null
                    }
                }
            }
        }
}

/**
 * Anchor a freshly opened history at the first unread message. [unreadAnchorId]
 * only answers once the boundary is provably inside the loaded window, so the caller can
 * keep paging older history until it is.
 */

internal fun DialogExecutor.anchorUnreadIfNeeded(): Boolean {
    if (!anchorToUnread || snapshot().anchorMessageId != null) return true
    if (snapshot().unreadCount <= 0) {
        anchorToUnread = false
        return true
    }
    val id =
        unreadAnchorId(
            messages = snapshot().messages,
            unreadCount = snapshot().unreadCount,
            readInboxMaxId = snapshot().readInboxMaxId,
            hasOlder = snapshot().hasOlder,
            hasNewer = snapshot().hasNewer,
        ) ?: return false
    rememberUnreadAnchor(id)
    emit(Msg.Anchor(id, atTop = true))
    return true
}

internal fun DialogExecutor.rememberUnreadAnchor(id: Int) {
    anchorToUnread = false
    val messages = snapshot().messages
    val group = messages.firstOrNull { it.id.id == id }?.groupedId
    pendingUnreadAnchorId =
        if (group != null) {
            messages.firstOrNull { it.groupedId == group }?.id?.id ?: id
        } else {
            id
        }
}

/** Pull older pages until the unread boundary is loaded, then anchor there. */

internal fun DialogExecutor.continueUnreadPaging() {
    if (!anchorToUnread || snapshot().anchorMessageId != null) return
    if (anchorUnreadIfNeeded()) return
    if (!snapshot().hasOlder) {
        // History ended before the boundary: anchor at the oldest message we have.
        snapshot().messages.minByOrNull { it.id.id }?.let { oldest ->
            rememberUnreadAnchor(oldest.id.id)
            emit(Msg.Anchor(oldest.id.id, atTop = true))
        } ?: run { anchorToUnread = false }
        return
    }
    val generation = historyGen
    work.launch {
        delay(32)
        if (generation != historyGen || !anchorToUnread || snapshot().anchorMessageId != null) return@launch
        if (snapshot().loadingOlder) return@launch
        val boundary = snapshot().readInboxMaxId
        val tailReachesBoundary = cachedOlderTail.any { it.id.id.toLong() <= boundary.toLong() + 1 }
        if (boundary > 0 && !tailReachesBoundary && unreadAroundGeneration != generation) {
            unreadAroundGeneration = generation
            val page = topicOrHistoryPage(offsetId = boundary, addOffset = -20)
            if (generation != historyGen || !anchorToUnread || snapshot().anchorMessageId != null || snapshot().loadingOlder) {
                return@launch
            }
            val rows = (page as? Outcome.Ok)?.value.orEmpty()
            val visible = filterThreadMessages(visibleMessages(rows), threadTopMsgId, snapshot().isForum)
            val anchor =
                unreadAnchorId(
                    messages = visible.sortedByDescending { it.id.id },
                    unreadCount = snapshot().unreadCount,
                    readInboxMaxId = boundary,
                    hasOlder = true,
                    hasNewer = true,
                )
            if (anchor != null && snapshot().unreadCount > 0 && snapshot().readInboxMaxId == boundary) {
                cachedOlderTail = emptyList()
                val oldest = rows.minOf { it.id.id }
                serverHistoryBoundaryId = oldest
                newerHistoryCursor = null
                activeNewerRequestId = null
                emit(Msg.Messages(rows, fromCache = false, replace = true))
                emit(Msg.LoadingNewer(false))
                emit(Msg.HasOlder(!atHistoryOldest(oldest)))
                rememberUnreadAnchor(anchor)
                emit(Msg.Anchor(anchor, atTop = true))
                resolveSendersLater(rows)
                warmup?.upsertMessages(rows)
                return@launch
            }
        }
        // The anchor is required for opening; prefetch only changes the paging UI.
        loadOlder(prefetch = true)
    }
}

internal fun DialogExecutor.handleError(
    error: TelegramError,
    showIfEmpty: Boolean,
) {
    AppLog.warn("dialog", error.logLine())
    if (error.kind == TelegramError.Kind.FileReference) {
        emit(Msg.Error(error))
        refresh()
        return
    }
    if (showIfEmpty || snapshot().messages.isNotEmpty()) {
        emit(Msg.Error(error))
    }
}

internal fun DialogExecutor.newerHistoryOffset(): Int? =
    newerHistoryCursor?.takeIf { it.first == historyGen }?.second
        ?: snapshot().messages.maxOfOrNull { it.id.id }

internal fun DialogExecutor.loadNewer() {
    val offsetId = newerHistoryOffset() ?: return
    val state = snapshot()
    if (state.loading || state.loadingNewer || !state.hasNewer) return
    if (state.searchQuery.isNotBlank() || state.error?.requiresReauth == true || state.historyError?.requiresReauth == true) return
    val gen = historyGen
    val requestId = ++newerRequestId
    activeNewerRequestId = requestId
    emit(Msg.LoadingNewer(true))
    newerJob?.cancel()
    newerJob =
        work.launch(PerfLog.OpTrace()) {
            fun ownsRequest() =
                gen == historyGen && activeNewerRequestId == requestId && snapshot().hasNewer
            var rowsToPersist = emptyList<Message>()
            try {
                if (!ownsRequest()) return@launch
                val historyTop = ForumIo.historyThreadId(threadTopMsgId)
                val newerSlice =
                    warmup?.historySlice(
                        chatId,
                        afterId = offsetId,
                        limit = HISTORY_PAGE_LIMIT,
                    )
                if (!ownsRequest()) return@launch
                // An uncovered cache slice may paint beyond the range the server has scanned.
                newerHistoryCursor = gen to offsetId
                val newerRows =
                    if (newerSlice != null && newerSlice.rows.isNotEmpty()) {
                        if (historyTop > 0) {
                            filterThreadMessages(newerSlice.rows, threadTopMsgId, snapshot().isForum)
                        } else {
                            newerSlice.rows
                        }
                    } else {
                        emptyList()
                    }
                if (newerRows.isNotEmpty()) {
                    emit(Msg.Prepend(newerRows))
                }
                if (newerSlice != null && newerSlice.covered &&
                    (
                        if (historyTop > 0) {
                            newerRows.size == HISTORY_PAGE_LIMIT || newerSlice.confirmedEnd
                        } else {
                            newerSlice.rows.size == HISTORY_PAGE_LIMIT || newerSlice.confirmedEnd
                        }
                        )
                ) {
                    newerSlice.rows.maxOfOrNull { it.id.id }?.let { newerHistoryCursor = gen to it }
                    emit(Msg.HasNewer(!newerSlice.confirmedEnd))
                    return@launch
                }
                var cursor = offsetId
                for (scan in 1..MAX_NEWER_HISTORY_SCANS) {
                    val result =
                        if (historyTop > 0) {
                            client.getNewerRepliesPage(chatId, historyTop, HISTORY_PAGE_LIMIT, cursor)
                        } else {
                            client.getNewerHistoryPage(chatId, HISTORY_PAGE_LIMIT, cursor)
                        }
                    if (!ownsRequest()) return@launch
                    when (result) {
                        is Outcome.Err -> {
                            newerPageAdmission.failed(gen, cursor)
                            handleError(result.telegramError, false)
                            return@launch
                        }

                        is Outcome.Ok -> {
                            val (messages, rawCount, next) = result.value
                            rowsToPersist = messages.filter { it.id.id > cursor }
                            if (rowsToPersist.isNotEmpty()) emit(Msg.Prepend(rowsToPersist))
                            if (!historyHasMore(rawCount)) {
                                emit(Msg.HasNewer(false))
                                break
                            }
                            if (next == null || next <= cursor) {
                                newerPageAdmission.pause(gen, cursor)
                                break
                            }
                            cursor = next
                            newerHistoryCursor = gen to cursor
                            if (rowsToPersist.isNotEmpty()) break
                            if (scan == MAX_NEWER_HISTORY_SCANS) newerPageAdmission.pause(gen, cursor)
                        }
                    }
                }
            } finally {
                if (activeNewerRequestId == requestId) {
                    activeNewerRequestId = null
                    if (gen == historyGen) emit(Msg.LoadingNewer(false))
                }
            }
            if (rowsToPersist.isNotEmpty()) {
                warmup?.upsertMessages(rowsToPersist)
                sessionStore?.upsertPeerMins(rowsToPersist)
                resolveSendersLater(rowsToPersist)
            }
        }
}

internal fun DialogExecutor.jump(epochSeconds: Int) {
    // A date jump replaces the visible history window. Invalidate the old request and
    // continuation state before starting it so an in-flight older page cannot merge into
    // the new window and its cursor cannot be reused for the wrong date range.
    historyGen += 1
    emit(Msg.HistoryRetrying(false))
    emit(Msg.HistoryError(null))
    val gen = historyGen
    serverHistoryBoundaryId = null
    cachedOlderTail = emptyList()
    olderRequestId++
    activeOlderRequestId = null
    newerRequestId++
    activeNewerRequestId = null
    emit(Msg.LoadingOlder(false))
    emit(Msg.LoadingNewer(false))
    emit(Msg.Loading(true))
    historyJob?.cancel()
    historyJob =
        work.launch(PerfLog.OpTrace()) {
            val historyTop = ForumIo.historyThreadId(threadTopMsgId)
            if (historyTop <= 0) {
                val cached =
                    warmup
                        ?.let { cache ->
                            if (cache.usesIoDispatcher) {
                                withContext(Dispatchers.IO) {
                                    cache.messagesBeforeDate(
                                        chatId,
                                        epochSeconds,
                                        HISTORY_PAGE_LIMIT,
                                    )
                                }
                            } else {
                                cache.messagesBeforeDate(chatId, epochSeconds, HISTORY_PAGE_LIMIT)
                            }
                        }.orEmpty()
                val paint = dateJumpCacheWindow(cached, epochSeconds)
                if (paint.isNotEmpty() && gen == historyGen) {
                    emit(Msg.Messages(paint, fromCache = true, replace = true))
                    val slice =
                        warmup?.historySlice(
                            chatId,
                            beforeId = paint.maxOf { it.id.id } + 1,
                            limit = HISTORY_PAGE_LIMIT,
                        )
                    if (slice?.covered == true) {
                        serverHistoryBoundaryId = paint.minOf { it.id.id }
                        emit(Msg.HasOlder(!slice.confirmedStart))
                        emit(Msg.Loading(false))
                        return@launch
                    }
                    emit(Msg.HasOlder(true))
                }
            }
            when (val result = topicOrHistoryPage(offsetDate = epochSeconds)) {
                is Outcome.Ok -> {
                    if (gen == historyGen) {
                        val minId = result.value.minOfOrNull { it.id.id }
                        serverHistoryBoundaryId = minId
                        emit(
                            Msg.Messages(result.value, fromCache = false, replace = true),
                        )
                        emit(Msg.HasOlder(minId != null && !atHistoryOldest(minId)))
                        warmup?.upsertMessages(result.value)
                        sessionStore?.upsertPeerMins(result.value)
                        resolveSendersLater(result.value)
                    }
                }

                is Outcome.Err -> {
                    if (gen == historyGen) handleError(result.telegramError, false)
                }
            }
            if (gen == historyGen) emit(Msg.Loading(false))
        }
}

internal fun DialogExecutor.search(query: String) {
    emit(Msg.SearchQuery(query))
    searchJob?.cancel()
    if (query.isBlank()) {
        emit(Msg.Searching(false))
        searchJob =
            work.launch {
                delay(SEARCH_DEBOUNCE_MS.milliseconds)
                refresh()
            }
        return
    }
    // Search replaces the history window; invalidate every in-flight history operation
    // before the request starts so old pages cannot merge into search results.
    historyJob?.cancel()
    historyGen += 1
    emit(Msg.HistoryRetrying(false))
    emit(Msg.HistoryError(null))
    val gen = historyGen
    olderRequestId++
    activeOlderRequestId = null
    newerRequestId++
    activeNewerRequestId = null
    emit(Msg.LoadingOlder(false))
    emit(Msg.LoadingNewer(false))
    emit(Msg.Loading(false))
    emit(Msg.Searching(true))
    searchJob =
        work.launch {
            try {
                delay(SEARCH_DEBOUNCE_MS.milliseconds)
                if (gen != historyGen || snapshot().searchQuery != query) return@launch
                val historyTop = ForumIo.historyThreadId(threadTopMsgId)
                var seededCache = false
                if (historyTop > 0) {
                    val cachedRows =
                        warmup?.let { cache ->
                            if (cache.usesIoDispatcher) {
                                withContext(Dispatchers.IO) {
                                    cache.messages(chatId, HISTORY_CACHE_LIMIT)
                                }
                            } else {
                                cache.messages(chatId, HISTORY_CACHE_LIMIT)
                            }
                        }.orEmpty()
                    val cachedMatches =
                        filterThreadMessages(
                            cachedRows,
                            threadTopMsgId,
                            snapshot().isForum,
                        ).filter {
                            it.text.orEmpty().contains(query, ignoreCase = true)
                        }
                    if (cachedMatches.isNotEmpty() && gen == historyGen && snapshot().searchQuery == query) {
                        seededCache = true
                        emit(
                            Msg.Messages(
                                cachedMatches,
                                fromCache = true,
                                replace = true,
                                searchHit = true,
                            ),
                        )
                        resolveSendersLater(cachedMatches)
                    }
                }
                val result =
                    if (historyTop > 0) {
                        when (val replies = client.getReplies(chatId, historyTop, 100)) {
                            is Outcome.Ok -> {
                                if (warmup?.usesIoDispatcher == true) {
                                    withContext(Dispatchers.IO) {
                                        warmup?.upsertMessages(replies.value)
                                    }
                                } else {
                                    warmup?.upsertMessages(replies.value)
                                }
                                Outcome.Ok(
                                    replies.value.filter {
                                        it.text.orEmpty().contains(query, ignoreCase = true)
                                    },
                                )
                            }

                            is Outcome.Err -> {
                                replies
                            }
                        }
                    } else {
                        client.searchMessages(chatId, query)
                    }
                when (result) {
                    is Outcome.Ok -> {
                        if (gen != historyGen || snapshot().searchQuery != query) return@launch
                        emit(
                            Msg.Messages(
                                result.value,
                                fromCache = false,
                                replace = true,
                                searchHit = true,
                            ),
                        )
                        resolveSendersLater(result.value)
                    }

                    is Outcome.Err -> {
                        handleError(result.telegramError, !seededCache)
                    }
                }
            } finally {
                // Cancellation must not strand the active query in the busy state. A
                // newer query owns the flag, so only the still-current request clears it.
                // A cancelled search coroutine is still in a cancelled context; use a
                // non-cancellable child so the terminal state cannot be dropped. Recheck
                // ownership inside the child so a replacement query keeps its busy state.
                withContext(NonCancellable) {
                    if (gen == historyGen && snapshot().searchQuery == query) {
                        emit(Msg.Searching(false))
                    }
                }
            }
        }
}
