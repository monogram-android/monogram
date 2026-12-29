package org.monogram.feature.chats

import org.monogram.core.database.dao.ChatReadState
import org.monogram.core.models.Chat
import org.monogram.core.models.Message
import org.monogram.core.models.PeerId
import org.monogram.core.models.chatListPreviewSource
import org.monogram.core.models.isMigratedServicePlaceholder
import org.monogram.core.models.mergeIncomingMessage
import org.monogram.core.models.mergeLocalCache
import org.monogram.core.models.preferredPeerTitle

internal fun applyReadStates(
    chats: List<Chat>,
    rows: Map<Long, ChatReadState>,
): List<Chat> {
    // Room invalidates the whole table; apply its snapshot once, copying only on change.
    // A dialog can clear mentions/reactions while its normal read cursor stays unchanged.
    var updated: MutableList<Chat>? = null
    chats.forEachIndexed { index, chat ->
        val row = rows[chat.id.value] ?: return@forEachIndexed
        val next = chat.withReadState(row)
        if (next === chat) return@forEachIndexed
        val target = updated ?: chats.toMutableList().also { updated = it }
        target[index] = next
    }
    return updated ?: chats
}

internal fun Chat.withReadState(row: ChatReadState): Chat {
    val acceptsReadState = row.readInboxMaxId >= readInboxMaxId
    val readMax = if (acceptsReadState) row.readInboxMaxId else readInboxMaxId
    val unread = if (acceptsReadState) row.unreadCount.coerceAtLeast(0) else unreadCount
    val mentions = row.unreadMentionsCount?.coerceAtLeast(0) ?: unreadMentionsCount
    val reactions = row.unreadReactionsCount?.coerceAtLeast(0) ?: unreadReactionsCount
    if (readMax == readInboxMaxId && unread == unreadCount && mentions == unreadMentionsCount && reactions == unreadReactionsCount) {
        return this
    }
    return copy(
        readInboxMaxId = readMax,
        unreadCount = unread,
        unreadMentionsCount = mentions,
        unreadReactionsCount = reactions,
    )
}

internal fun Chat.isShownInChatList(): Boolean = !left && !isMigratedServicePlaceholder()

internal fun Chat.isMainListRow(): Boolean = isShownInChatList() && !archived

internal fun Chat.isArchiveListRow(): Boolean = isShownInChatList() && archived

internal fun Chat.withCommittedSummary(committed: Chat): Chat {
    if (committed.lastMessageId < lastMessageId) return this
    return copy(
        lastMessageId = committed.lastMessageId,
        lastMessageDate = committed.lastMessageDate,
        lastMessagePreview = committed.lastMessagePreview,
        lastMessageOutgoing = committed.lastMessageOutgoing,
        lastMessageSenderName = committed.lastMessageSenderName ?: lastMessageSenderName.takeIf { lastMessageId == committed.lastMessageId },
        lastMessageMediaKind = committed.lastMessageMediaKind,
        lastMediaThumbCacheKey = committed.lastMediaThumbCacheKey,
    )
}

internal fun sortChats(chats: Collection<Chat>): List<Chat> =
    chats.filter { it.isShownInChatList() }.sortedWith(chatListOrder)

// pinnedOrder ranks pinned rows only; a stale rank on an unpinned row
// must not lift it above newer chats.
private val chatListOrder = compareByDescending<Chat> { it.pinned }
    .thenBy { if (it.pinned) it.pinnedOrder else Int.MAX_VALUE }
    .thenByDescending { it.lastMessageDate ?: Long.MIN_VALUE }.thenByDescending { it.id.value }

/** Last row in dialog-list order. The next Room page starts strictly after it. */
internal fun listTail(
    chats: List<Chat>,
    archived: Boolean,
): Chat? = chats.filter { if (archived) it.isArchiveListRow() else it.isMainListRow() }
    .maxWithOrNull(chatListOrder)

internal fun mergeChats(
    current: List<Chat>,
    extra: List<Chat>,
): List<Chat> {
    val typing = current.filter { it.typing }.associateBy { it.id.value }
    val byId = LinkedHashMap<Long, Chat>()
    current.forEach { byId[it.id.value] = it }
    extra.forEach { incoming ->
        if (!incoming.isShownInChatList()) {
            byId.remove(incoming.id.value)
            return@forEach
        }
        val prev = byId[incoming.id.value]
        val pinnedOrder = when {
            incoming.pinned && incoming.pinnedOrder != Int.MAX_VALUE -> incoming.pinnedOrder
            incoming.pinned -> prev?.pinnedOrder ?: incoming.pinnedOrder
            else -> Int.MAX_VALUE
        }
        val live = typing[incoming.id.value]
        val stale =
            prev != null && incoming.lastMessageId > 0 && prev.lastMessageId > incoming.lastMessageId
        val merged = incoming.mergeLocalCache(prev)
        byId[incoming.id.value] = merged.copy(
            title = preferredPeerTitle(incoming.title, prev?.title, incoming.id.value),
            typing = live != null,
            typingName = live?.typingName,
            typingAction = live?.typingAction,
            pinned = if (stale) prev.pinned else incoming.pinned,
            pinnedOrder = if (stale) prev.pinnedOrder else pinnedOrder,
            dialogScrollMessageId = incoming.dialogScrollMessageId ?: prev?.dialogScrollMessageId,
        )
    }
    return sortChats(byId.values)
}

/** Network `getDialogs` pin++ wins over a Room row that only had date order. */
internal fun withNetworkPinOrder(
    merged: List<Chat>,
    network: List<Chat>,
): List<Chat> {
    if (network.isEmpty() || merged.isEmpty()) return merged
    val pins = HashMap<Long, Triple<Boolean, Int, Int>>(network.size)
    network.forEach { pins[it.id.value] = Triple(it.pinned, it.pinnedOrder, it.lastMessageId) }
    var changed: MutableList<Chat>? = null
    merged.forEachIndexed { index, chat ->
        val pin = pins[chat.id.value] ?: return@forEachIndexed
        if (chat.lastMessageId > pin.third && pin.third > 0) return@forEachIndexed
        if (chat.pinned == pin.first && chat.pinnedOrder == pin.second) return@forEachIndexed
        val target = changed ?: merged.toMutableList().also { changed = it }
        target[index] = chat.copy(pinned = pin.first, pinnedOrder = pin.second)
    }
    return changed ?: merged
}

internal fun applyEditedMessage(
    chats: List<Chat>,
    message: Message,
): List<Chat> = chats.map { chat ->
    if (chat.id == message.id.chatId && chat.lastMessageId == message.id.id) {
        chat.copy(
            lastMessagePreview = message.chatListPreviewSource(),
            lastMessageOutgoing = message.outgoing,
            lastMessageSenderName = message.senderName,
            lastMessageMediaKind = message.mediaKind,
            lastMessageDate = message.date,
            lastMediaThumbCacheKey = message.thumbCacheKey,
        )
    } else {
        chat
    }
}

internal fun applyLatestReplacement(
    chats: List<Chat>,
    chatId: PeerId,
    next: Message?,
): List<Chat> = chats.map { chat ->
    if (chat.id != chatId) {
        chat
    } else {
        chat.copy(
            lastMessagePreview = next?.chatListPreviewSource(),
            lastMessageOutgoing = next?.outgoing ?: false,
            lastMessageSenderName = next?.senderName,
            lastMessageMediaKind = next?.mediaKind,
            lastMessageDate = next?.date,
            lastMessageId = next?.id?.id ?: 0,
            lastMediaThumbCacheKey = next?.thumbCacheKey,
        )
    }
}

internal fun applyUnreadMentions(
    chats: List<Chat>,
    chatId: PeerId,
    stillUnread: Int,
): List<Chat> {
    val still = stillUnread.coerceAtLeast(0)
    return chats.map { chat ->
        if (chat.id == chatId && chat.unreadMentionsCount != still) {
            chat.copy(unreadMentionsCount = still)
        } else {
            chat
        }
    }
}

internal fun applyUnreadReactions(
    chats: List<Chat>,
    chatId: PeerId,
    stillUnread: Int,
): List<Chat> {
    val still = stillUnread.coerceAtLeast(0)
    return chats.map { chat ->
        if (chat.id == chatId && chat.unreadReactionsCount != still) {
            chat.copy(unreadReactionsCount = still)
        } else {
            chat
        }
    }
}

internal fun applyUnreadMentionsDelta(
    chats: List<Chat>,
    chatId: PeerId,
    delta: Int,
): List<Chat> {
    if (delta == 0) return chats
    return chats.map { chat ->
        if (chat.id == chatId) {
            chat.copy(unreadMentionsCount = (chat.unreadMentionsCount + delta).coerceAtLeast(0))
        } else {
            chat
        }
    }
}

internal fun applyUnreadReactionsDelta(
    chats: List<Chat>,
    chatId: PeerId,
    delta: Int,
): List<Chat> {
    if (delta == 0) return chats
    return chats.map { chat ->
        if (chat.id == chatId) {
            chat.copy(unreadReactionsCount = (chat.unreadReactionsCount + delta).coerceAtLeast(0))
        } else {
            chat
        }
    }
}

internal fun Chat.withIncomingMessage(
    message: Message,
    accountGeneration: Long = 0,
    acceptedOrder: Long = 0,
): Chat = mergeIncomingMessage(
    message,
    accountGeneration = accountGeneration,
    acceptedOrder = acceptedOrder,
)

internal fun applyIncomingMessage(
    chats: List<Chat>,
    message: Message,
    accountGeneration: Long = 0,
    acceptedOrder: Long = 0,
): List<Chat> {
    val existing = chats.firstOrNull { it.id == message.id.chatId } ?: return chats
    return mergeChats(
        chats,
        listOf(existing.withIncomingMessage(message, accountGeneration, acceptedOrder)),
    )
}
