package org.monogram.feature.dialog

import org.monogram.core.database.SessionMetadataStore
import org.monogram.core.models.ForumTopic
import org.monogram.core.models.Message
import org.monogram.core.models.PeerId
import org.monogram.core.models.Profile
import org.monogram.core.models.findMatchingPendingOutgoing
import org.monogram.core.models.isConfirmedOutgoing
import org.monogram.core.models.isLocalPendingOrUnsent
import org.monogram.core.ui.components.AppSyncStatus

/** https://core.telegram.org/api/offsets — `add_offset = unreadCount - 1` for the next unread mention/reaction. */
fun unreadJumpAddOffset(count: Int): Int = (count - 1).coerceAtLeast(0)

fun visibleUnreadBadgeCount(
    messages: List<Message>,
    unreadCount: Int,
    readInboxMaxId: Int,
    hasNewer: Boolean = false,
): Int =
    if (unreadDividerIndex(messages, unreadCount, readInboxMaxId, hasNewer) != null) {
        unreadCount
    } else {
        0
    }

/** Index of the oldest unread row in a newest-first list, adjusted to keep albums together. */
fun unreadDividerIndex(
    messages: List<Message>,
    unreadCount: Int,
    readInboxMaxId: Int,
    hasNewer: Boolean = false,
): Int? {
    if (unreadCount <= 0) return null
    val raw =
        if (readInboxMaxId > 0) {
            messages.indexOfLast { !it.outgoing && it.id.id > readInboxMaxId }.takeIf { it >= 0 }
        } else {
            oldestUnreadIndex(messages, unreadCount, hasNewer)
        } ?: return null
    return albumHeadIndex(messages, raw)
}

/** Newest-first: the oldest of the [unreadCount] newest incoming rows. */
private fun oldestUnreadIndex(
    messages: List<Message>,
    unreadCount: Int,
    hasNewer: Boolean,
): Int? {
    if (hasNewer || unreadCount <= 0) return null
    var remaining = unreadCount
    var index = -1
    for (i in messages.indices) {
        if (messages[i].outgoing) continue
        remaining--
        index = i
        if (remaining == 0) break
    }
    return index.takeIf { remaining == 0 }
}

/** Don't split an album: the divider sits on the newest member. */
private fun albumHeadIndex(
    messages: List<Message>,
    index: Int,
): Int {
    val group = messages.getOrNull(index)?.groupedId ?: return index
    var head = index
    while (head > 0 && messages[head - 1].groupedId == group) head--
    return head
}

/**
 * Oldest unread message id, or null while older history still has to be fetched.
 *
 * With a known read boundary the answer is exact once any message at or below the boundary is
 * loaded. Without one (`readInboxMaxId == 0`) the unread count is the only pointer and it is
 * trusted only while the whole unread cluster sits inside the loaded window.
 */
fun unreadAnchorId(
    messages: List<Message>,
    unreadCount: Int,
    readInboxMaxId: Int,
    hasOlder: Boolean,
    hasNewer: Boolean,
): Int? {
    if (unreadCount <= 0 || messages.isEmpty()) return null
    if (readInboxMaxId > 0) {
        val index = messages.indexOfLast { !it.outgoing && it.id.id > readInboxMaxId }
        if (index < 0) return null
        val boundaryLoaded = messages.any { it.id.id <= readInboxMaxId }
        if (!boundaryLoaded && hasOlder) return null
        return messages[index].id.id
    }
    val index = oldestUnreadIndex(messages, unreadCount, hasNewer) ?: return null
    return messages[index].id.id
}

/**
 * Next scroll position that lifts [anchorIndex] to the top edge of a reversed list.
 *
 * A reversed list aligns a scrolled row to the bottom edge, while Telegram opens a history with
 * the first unread row at the top edge and the unread messages below it. Returns null once the
 * anchor has no rows above it, or when the list is already clamped at the newest row.
 */
fun liftAnchorTarget(
    visibleIndices: List<Int>,
    anchorIndex: Int,
): Int? {
    if (visibleIndices.isEmpty()) return null
    if (visibleIndices.max() <= anchorIndex) return null
    val bottom = visibleIndices.min()
    val target = (anchorIndex - (visibleIndices.size - 1)).coerceAtLeast(0)
    return target.takeIf { it != bottom }
}

/** How long a read receipt waits before it is sent, unless the live edge is on screen. */
const val READ_RECEIPT_DEBOUNCE_MS = 500L

/**
 * Read receipt target for the window the user is looking at.
 *
 * Telegram acknowledges only messages the user actually saw: the newest visible message is the
 * receipt, and the whole page is acknowledged only when its newest message is itself visible (the
 * live edge). A stale window (jumped into history) or an active search never sends a receipt, and
 * a target that is already acknowledged sends nothing.
 */
fun readReceiptTarget(
    newestVisibleId: Int,
    newestLoadedId: Int,
    readInboxMaxId: Int,
    hasNewer: Boolean,
    searching: Boolean,
): Int? {
    if (hasNewer || searching) return null
    if (newestVisibleId <= 0 || newestLoadedId <= 0) return null
    val target = minOf(newestVisibleId, newestLoadedId)
    return target.takeIf { it > readInboxMaxId }
}

fun suppressLiveEdgeRead(
    anchoringUnread: Boolean,
    pendingUnreadAnchorId: Int?,
    newestLoadedId: Int,
    atLiveEdge: Boolean,
): Boolean {
    if (anchoringUnread) return true
    if (!atLiveEdge) return false
    val pending = pendingUnreadAnchorId ?: return false
    return newestLoadedId > pending
}

fun nextPinnedIndex(
    current: Int,
    size: Int,
): Int = if (size <= 0) 0 else (current + 1).mod(size)

fun pinnedIndexAfterReload(
    previousMessageId: Int?,
    messages: List<Message>,
): Int {
    if (messages.isEmpty()) return 0
    if (previousMessageId == null) return 0
    val idx = messages.indexOfFirst { it.id.id == previousMessageId }
    return if (idx >= 0) idx else 0
}

internal data class PinnedBarSnapshot(
    val messages: List<Message>,
    val index: Int,
)

fun mergeSenderTags(
    admin: Map<PeerId, String>,
    senders: Map<PeerId, Profile>,
): Map<PeerId, String> {
    val merged = admin.toMutableMap()
    senders.forEach { (id, profile) ->
        if (id !in merged && profile.isBot) {
            merged[id] = "role:bot"
        }
    }
    return merged
}

internal object SenderTagMemory : SenderTagCache()

internal open class SenderTagCache {
    private val byChat = dialogChatMemory<Map<PeerId, String>>()

    fun get(chatId: Long): Map<PeerId, String> = synchronized(byChat) { byChat[chatId].orEmpty() }

    fun put(
        chatId: Long,
        tags: Map<PeerId, String>,
    ): Long? =
        synchronized(byChat) {
            if (tags.isEmpty()) {
                byChat.remove(chatId)
                return@synchronized null
            }
            val eldest = byChat.entries.firstOrNull()?.key
            byChat[chatId] = tags
            if (eldest != null && eldest != chatId && !byChat.containsKey(eldest)) eldest else null
        }

    fun clear() = synchronized(byChat) { byChat.clear() }
}

internal object TopicListMemory : TopicListCache()

internal open class TopicListCache {
    private val byChat = dialogChatMemory<List<ForumTopic>>()

    fun get(chatId: Long): List<ForumTopic> = synchronized(byChat) { byChat[chatId].orEmpty() }

    fun put(
        chatId: Long,
        topics: List<ForumTopic>,
    ): Long? =
        synchronized(byChat) {
            if (topics.isEmpty()) {
                byChat.remove(chatId)
                return@synchronized null
            }
            val eldest = byChat.entries.firstOrNull()?.key
            byChat[chatId] = topics
            if (eldest != null && eldest != chatId && !byChat.containsKey(eldest)) eldest else null
        }

    fun clear() = synchronized(byChat) { byChat.clear() }
}

internal object PinnedBarMemory : PinnedBarCache()

internal open class PinnedBarCache {
    private val byChat = dialogChatMemory<PinnedBarSnapshot>()

    fun get(chatId: Long): PinnedBarSnapshot? = synchronized(byChat) { byChat[chatId] }

    fun put(
        chatId: Long,
        messages: List<Message>,
        index: Int,
    ): Long? =
        synchronized(byChat) {
            if (messages.isEmpty()) {
                byChat.remove(chatId)
                return@synchronized null
            }
            val eldest = byChat.entries.firstOrNull()?.key
            byChat[chatId] =
                PinnedBarSnapshot(
                    messages = messages,
                    index = index.coerceIn(0, messages.lastIndex),
                )
            if (eldest != null && eldest != chatId && !byChat.containsKey(eldest)) eldest else null
        }

    fun clear() = synchronized(byChat) { byChat.clear() }
}

private const val DIALOG_MEMORY_CHATS = 32

private fun <T> dialogChatMemory(): java.util.LinkedHashMap<Long, T> =
    object : java.util.LinkedHashMap<Long, T>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, T>?) = size > DIALOG_MEMORY_CHATS
    }

fun pinnedMetaKey(chatId: Long): String = "pinned.$chatId"

fun tagsMetaKey(chatId: Long): String = "tags.$chatId"

fun topicsMetaKey(chatId: Long): String = "topics.$chatId"

internal suspend fun forgetEvictedDialogMeta(
    store: SessionMetadataStore?,
    evicted: Long?,
    key: (Long) -> String,
) {
    if (evicted != null) store?.deleteMeta(key(evicted))
}

fun parsePinnedIds(raw: String?): List<Int> = raw?.split(',')?.mapNotNull { it.trim().toIntOrNull() }.orEmpty()

fun shouldAutoscrollToNewest(
    firstVisibleIndex: Int,
    firstVisibleOffset: Int,
): Boolean = firstVisibleIndex == 0 && firstVisibleOffset < 80

/**
 * reverseLayout prepends the newest row at index 0. That shifts the previously
 * visible newest to index 1 before we can scroll, so do not re-check the current
 * index here; [followBottom] already captured that the user was on the latest.
 */
fun shouldFollowIncomingNewest(
    followBottom: Boolean,
    scrolling: Boolean,
    newestArrived: Boolean,
    olderPageGrew: Boolean,
    cacheToNetwork: Boolean = false,
): Boolean = followBottom && !scrolling && newestArrived && !olderPageGrew && !cacheToNetwork

/** Content inserts can bump [firstVisibleIndex] without a user gesture. Only drop
 * follow-bottom while a scroll is in progress; restore it when the latest row is
 * settled on screen. */
fun followBottomFromScroll(
    currentlyFollowing: Boolean,
    scrolling: Boolean,
    firstVisibleIndex: Int,
    firstVisibleOffset: Int,
): Boolean {
    if (scrolling) return shouldAutoscrollToNewest(firstVisibleIndex, firstVisibleOffset)
    if (shouldAutoscrollToNewest(firstVisibleIndex, firstVisibleOffset)) return true
    return currentlyFollowing
}

const val HISTORY_PAGE_LIMIT = 80
const val HISTORY_FIRST_LIMIT = 80
const val HISTORY_CACHE_LIMIT = 100
const val HISTORY_PAINT_LIMIT = 40
private const val HISTORY_ID_SLACK_MIN = 8
private const val DATE_JUMP_CACHE_MAX_SKEW_SEC = 2 * 86_400L

fun historyHasMore(
    pageSize: Int,
    limit: Int = HISTORY_PAGE_LIMIT,
): Boolean = pageSize >= limit

fun paintHistoryWindow(
    messages: List<Message>,
    limit: Int = HISTORY_PAINT_LIMIT,
): Pair<List<Message>, List<Message>> {
    val ordered = historyOrder(messages)
    if (ordered.size <= limit) return ordered to emptyList()
    var end = limit
    val group = ordered.getOrNull(end - 1)?.groupedId
    if (group != null) {
        while (end < ordered.size && ordered[end].groupedId == group) {
            end += 1
        }
    }
    return ordered.take(end) to ordered.drop(end)
}

fun atHistoryOldest(oldestMessageId: Int): Boolean = oldestMessageId <= 1

fun shouldPageOlder(
    lastVisibleIndex: Int,
    size: Int,
    hasOlder: Boolean,
    loadingOlder: Boolean,
    firstVisibleIndex: Int = 0,
): Boolean {
    if (!hasOlder || loadingOlder || size <= 0) return false
    if (lastVisibleIndex < size - 10) return false
    // reverseLayout: firstVisibleItemIndex 0 means the newest row is on screen
    // (visual bottom). Never page older from the latest edge / FAB.
    if (firstVisibleIndex == 0) return false
    return true
}

fun isHistoryLiveEdge(
    firstVisibleIndex: Int,
    canScrollBackward: Boolean,
): Boolean = firstVisibleIndex == 0 || !canScrollBackward

fun shouldPageNewer(
    firstVisibleIndex: Int,
    hasNewer: Boolean,
    loadingNewer: Boolean,
): Boolean = hasNewer && !loadingNewer && firstVisibleIndex <= 10

fun applyMessageEdit(
    messages: List<Message>,
    edited: Message,
): List<Message> =
    messages.map { current ->
        if (current.id != edited.id) {
            current
        } else {
            val reactionOnly =
                current.text == edited.text && current.mediaKind == edited.mediaKind && current.mediaCacheKey == edited.mediaCacheKey &&
                    current.reactionsJson != edited.reactionsJson &&
                    current.editDate == null
            edited.copy(
                pending = current.pending,
                read = current.read,
                failed = current.failed,
                editDate = if (reactionOnly) null else (edited.editDate ?: current.editDate),
            )
        }
    }

fun removeDeletedMessages(
    messages: List<Message>,
    ids: Set<Int>,
): List<Message> = messages.filterNot { it.id.id in ids }

/** True when the target is outside the loaded window and needs a history fetch. */
fun jumpNeedsFetch(
    messages: List<Message>,
    targetId: Int,
): Boolean = messages.none { it.id.id == targetId }

fun historyPagingAllowed(searchQuery: String): Boolean = searchQuery.isBlank()

/**
 * Header sync state for an open history.
 *
 * Older/newer paging stays off the peer subtitle so scroll-triggered pages do not flash
 * "Loading more". Connecting/Syncing still cover the empty first fetch and in-chat search.
 */
fun dialogSyncStatus(
    loading: Boolean,
    searching: Boolean,
    messagesEmpty: Boolean,
    @Suppress("UNUSED_PARAMETER") loadingOlder: Boolean,
    @Suppress("UNUSED_PARAMETER") loadingNewer: Boolean,
    @Suppress("UNUSED_PARAMETER") prefetchingOlder: Boolean,
): AppSyncStatus =
    when {
        loading && messagesEmpty -> AppSyncStatus.Connecting
        loading || searching -> AppSyncStatus.Syncing
        else -> AppSyncStatus.Hidden
    }

const val SEARCH_DEBOUNCE_MS = 300L

private data class LocalReconciliation(
    val keptLocal: List<Message>,
    val reconciledIncoming: List<Message>,
    val matchedLocalIds: Set<Int>,
)

private fun reconcileLocalAgainstIncoming(
    localCandidates: List<Message>,
    incoming: List<Message>,
): LocalReconciliation {
    if (localCandidates.isEmpty() || incoming.isEmpty()) {
        return LocalReconciliation(localCandidates, incoming, emptySet())
    }
    val incomingIds = incoming.mapTo(HashSet()) { it.id.id }
    val updatedIncoming = incoming.toMutableList()
    val remainingConfirmedIndices = incoming.indices.filterTo(mutableListOf()) { idx ->
        incoming[idx].isConfirmedOutgoing()
    }
    val keptLocal = mutableListOf<Message>()
    val matchedLocalIds = HashSet<Int>()
    for (local in localCandidates) {
        if (local.id.id in incomingIds) {
            matchedLocalIds += local.id.id
            continue
        }
        val localRandomId = local.randomId?.takeIf { it != 0L }
        var matchedPos = -1
        if (localRandomId != null) {
            matchedPos = remainingConfirmedIndices.indexOfFirst { idx ->
                updatedIncoming[idx].randomId == localRandomId
            }
        }
        if (matchedPos < 0) {
            matchedPos = remainingConfirmedIndices.indexOfFirst { idx ->
                val candidate = updatedIncoming[idx]
                (candidate.randomId == null || candidate.randomId == 0L) &&
                    findMatchingPendingOutgoing(
                        candidates = listOf(local),
                        confirmed = candidate,
                        maxDateDeltaSeconds = 600L,
                    ) != null
            }
        }
        if (matchedPos >= 0) {
            val matchedIndex = remainingConfirmedIndices.removeAt(matchedPos)
            val matched = updatedIncoming[matchedIndex]
            if ((matched.randomId == null || matched.randomId == 0L) && localRandomId != null) {
                updatedIncoming[matchedIndex] = matched.copy(randomId = localRandomId)
            }
            matchedLocalIds += local.id.id
        } else {
            keptLocal += local
        }
    }
    return LocalReconciliation(keptLocal, updatedIncoming, matchedLocalIds)
}

fun mergeOrReplaceMessages(
    current: List<Message>,
    incoming: List<Message>,
    replace: Boolean,
): List<Message> {
    val localCandidates = current.filter { it.isLocalPendingOrUnsent() }
    val (local, reconciledIncoming, matchedLocalIds) =
        reconcileLocalAgainstIncoming(localCandidates, incoming)
    val base =
        if (replace || current.isEmpty()) {
            reconciledIncoming
        } else {
            val remainingCurrent =
                if (matchedLocalIds.isEmpty()) current else current.filterNot { it.id.id in matchedLocalIds }
            reconciledIncoming + remainingCurrent
        }
    return if (local.isEmpty()) base else local + base
}

fun mergeLiveEdgeMessages(
    current: List<Message>,
    incoming: List<Message>,
): List<Message> {
    if (incoming.isEmpty()) return current
    if (current.isEmpty()) return incoming
    val minIncoming = incoming.minOf { it.id.id }
    val maxIncoming = incoming.maxOf { it.id.id }
    val incomingIds = incoming.mapTo(HashSet()) { it.id.id }
    val localCandidates =
        current.filter { message ->
            message.isLocalPendingOrUnsent() && message.id.id !in incomingIds
        }
    val (keptLocal, reconciledIncoming, _) = reconcileLocalAgainstIncoming(localCandidates, incoming)
    val keptLocalIds = keptLocal.mapTo(HashSet()) { it.id.id }
    val keep =
        current.filter { message ->
            if (message.isLocalPendingOrUnsent()) {
                message.id.id in keptLocalIds
            } else {
                message.id.id < minIncoming || message.id.id > maxIncoming
            }
        }
    return reconciledIncoming + keep
}

/** Median adjacent-ID gap among the newest rows, padded so a sparse cache island is not next. */
fun typicalOlderIdSlack(window: List<Message>): Int {
    val ids =
        window
            .map { it.id.id }
            .filter { it > 0 }
            .sortedDescending()
            .take(16)
    if (ids.size < 2) return HISTORY_ID_SLACK_MIN
    val gaps = ids.zipWithNext { a, b -> a - b }.filter { it > 0 }
    if (gaps.isEmpty()) return HISTORY_ID_SLACK_MIN
    val median = gaps.sorted()[gaps.size / 2]
    return (median * 8).coerceIn(HISTORY_ID_SLACK_MIN, 50_000)
}

private fun cacheRunBreaks(
    prev: Message,
    next: Message,
    slack: Int,
    newer: Boolean,
): Boolean {
    val idGap = if (newer) next.id.id - prev.id.id else prev.id.id - next.id.id
    val dateGap = if (newer) next.date - prev.date else prev.date - next.date
    return idGap > slack || dateGap > DATE_JUMP_CACHE_MAX_SKEW_SEC
}

/**
 * Cached rows older than [oldestVisible] that form a continuous run with the painted window.
 * A 15-day island with a large ID or date hole is not the next page.
 */
fun contiguousOlderCache(
    oldestVisible: Message,
    cachedOlder: List<Message>,
    window: List<Message>,
): List<Message> {
    val slack = typicalOlderIdSlack(window)
    val ordered =
        historyOrder(
            cachedOlder.filter { it.id.id in 1 until oldestVisible.id.id },
        )
    if (ordered.isEmpty()) return emptyList()
    val run = ArrayList<Message>(ordered.size)
    var prev = oldestVisible
    for (message in ordered) {
        if (cacheRunBreaks(prev, message, slack, newer = false)) break
        run += message
        prev = message
    }
    return run
}

fun contiguousNewerCache(
    newestVisible: Message,
    cachedNewer: List<Message>,
    window: List<Message>,
): List<Message> {
    val slack = typicalOlderIdSlack(window)
    val ordered = cachedNewer.filter { it.id.id > newestVisible.id.id }.sortedBy { it.id.id }
    if (ordered.isEmpty()) return emptyList()
    val run = ArrayList<Message>(ordered.size)
    var prev = newestVisible
    for (message in ordered) {
        if (cacheRunBreaks(prev, message, slack, newer = true)) break
        run += message
        prev = message
    }
    return run
}

/** Newest contiguous server run, plus local pending/failed rows. */
fun contiguousHistoryFromNewest(messages: List<Message>): List<Message> {
    val pending = messages.filter { it.pending || it.failed || it.id.id <= 0 }
    val server = messages.filter { it.id.id > 0 }
    val newest = historyOrder(server).firstOrNull() ?: return pending
    return pending + newest + contiguousOlderCache(newest, server, server)
}

/** Cache around a date jump only when it actually sits on that day, not an older island. */
fun dateJumpCacheWindow(
    cached: List<Message>,
    epochSeconds: Int,
    limit: Int = HISTORY_PAGE_LIMIT,
): List<Message> {
    val target = epochSeconds.toLong().coerceAtLeast(0L)
    val before = historyOrder(cached.filter { it.id.id > 0 && it.date <= target })
    val newest = before.firstOrNull() ?: return emptyList()
    if (target - newest.date > DATE_JUMP_CACHE_MAX_SKEW_SEC) return emptyList()
    val older =
        contiguousOlderCache(
            oldestVisible = newest,
            cachedOlder = before.drop(1),
            window = before.take(16),
        )
    return (listOf(newest) + older).take(limit)
}

fun historyOrder(messages: List<Message>): List<Message> =
    messages.sortedWith(
        compareByDescending<Message> { it.pending || it.id.id <= 0 }.thenByDescending { it.id.id },
    )

/** Newest-first: first row of an album is the newest member. */
fun isAlbumHead(
    messages: List<Message>,
    index: Int,
): Boolean {
    val group = messages.getOrNull(index)?.groupedId ?: return true
    return messages.getOrNull(index - 1)?.groupedId != group
}

fun albumSlice(
    messages: List<Message>,
    start: Int,
): List<Message> {
    val head = messages.getOrNull(start) ?: return emptyList()
    val group = head.groupedId ?: return listOf(head)
    val out = ArrayList<Message>()
    var i = start
    while (i < messages.size && messages[i].groupedId == group) {
        out += messages[i]
        i += 1
    }
    return out
}

/** A grouped message shares its rendered row with the album head. */
fun messageRowIndex(
    messages: List<Message>,
    messageId: Int,
): Int {
    val index = messages.indexOfFirst { it.id.id == messageId }
    if (index < 0) return -1
    return (0..index).count { isAlbumHead(messages, it) } - 1
}

internal fun historyRowKey(message: Message, useRandomId: Boolean = true): String {
    val identity =
        message.randomId?.takeIf { useRandomId && it != 0L }?.let { "random:$it" } ?: "message:${message.id.id}"
    return "${message.id.chatId.value}:$identity"
}

internal fun historyRowKeys(rows: List<Pair<Int, Message>>): List<String> {
    val keys = rows.map { (_, message) -> historyRowKey(message) }
    val seen = HashSet<String>()
    val duplicates = keys.filterNotTo(HashSet()) { seen.add(it) }
    if (duplicates.isEmpty()) return keys
    return keys.mapIndexed { index, key ->
        if (key in duplicates) historyRowKey(rows[index].second, useRandomId = false) else key
    }
}

internal fun visibleAlbumMessageIds(
    messages: List<Message>,
    visibleRowKeys: Set<Any>,
    rowMessageIndicesByKey: Map<Any, Int>,
): Set<Int> =
    buildSet {
        visibleRowKeys.forEach { key ->
            val index = rowMessageIndicesByKey[key] ?: return@forEach
            albumSlice(messages, index).forEach { add(it.id.id) }
        }
    }

private val ALBUM_VISUAL_KINDS = setOf("photo", "video", "gif")

fun isVisualAlbum(album: List<Message>): Boolean = album.size > 1 && album.any { it.mediaKind in ALBUM_VISUAL_KINDS }

fun isNonVisualAlbum(album: List<Message>): Boolean = album.size > 1 && !isVisualAlbum(album)

/** Newest-first slice -> send order (oldest first) for Telegram mosaic cells. */
fun albumVisualItems(album: List<Message>): List<Message> {
    val visual =
        album.asReversed().filter { message ->
            message.mediaKind in ALBUM_VISUAL_KINDS && !message.mediaCacheKey.isNullOrBlank()
        }
    return visual.ifEmpty { album.asReversed() }
}
