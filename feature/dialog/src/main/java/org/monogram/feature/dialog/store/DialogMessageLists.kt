package org.monogram.feature.dialog.store

import org.monogram.core.models.ForumIo
import org.monogram.core.models.Message
import org.monogram.core.models.findMatchingPendingOutgoing
import org.monogram.core.models.isConfirmedOutgoing
import org.monogram.core.models.isLocalPendingOrUnsent
import org.monogram.feature.dialog.historyOrder
import kotlin.random.Random

internal fun pendingRandomId(): Long {
    var id = 0L
    while (id == 0L) {
        id = Random.nextLong()
    }
    return id
}

internal fun pendingMessageId(): Int {
    var id = 0
    while (id >= 0) {
        id = Random.nextInt()
    }
    return id
}

internal fun matchingPending(messages: List<Message>, incoming: Message): Message? =
    findMatchingPendingOutgoing(
        candidates = messages,
        confirmed = incoming,
        maxDateDeltaSeconds = null,
        preferLast = true,
    )

internal fun visibleMessages(messages: List<Message>): List<Message> = messages.filter {
    !it.text.isNullOrBlank() || !it.mediaKind.isNullOrBlank() || !it.fwdFrom.isNullOrBlank() || !it.viaBot.isNullOrBlank() || !it.replyMarkup?.rows.isNullOrEmpty() || it.pending || it.failed
}

internal fun filterThreadMessages(
    messages: List<Message>,
    threadTopMsgId: Int,
    isForum: Boolean = false,
): List<Message> {
    if (isForum && threadTopMsgId == org.monogram.core.models.GENERAL_FORUM_TOPIC_ID) {
        return messages.filter { ForumIo.belongsToOpenTopic(it, threadTopMsgId, true) }
    }
    if (ForumIo.historyThreadId(threadTopMsgId) <= 0) return messages
    val known = messages.associateBy { it.id.id }
    return messages.filter { messageBelongsToThread(it, threadTopMsgId, isForum) { known } }
}

internal fun messageBelongsToThread(
    message: Message,
    threadTopMsgId: Int,
    knownMessages: List<Message>,
    isForum: Boolean = false,
): Boolean = messageBelongsToThread(
    message, threadTopMsgId, isForum
) { knownMessages.associateBy { it.id.id } }

private fun messageBelongsToThread(
    message: Message,
    threadTopMsgId: Int,
    isForum: Boolean,
    parentIndex: () -> Map<Int, Message>,
): Boolean {
    if (isForum && threadTopMsgId == org.monogram.core.models.GENERAL_FORUM_TOPIC_ID) {
        return ForumIo.belongsToOpenTopic(message, threadTopMsgId, true)
    }
    val top = ForumIo.historyThreadId(threadTopMsgId)
    if (top <= 0) return true
    if (message.pending || message.failed) return true
    if (message.id.id == top || message.replyToTopId == top || message.replyToMsgId == top) return true
    val parentId = message.replyToMsgId ?: return false
    val knownMessages = parentIndex()
    val visited = HashSet<Int>()
    fun reachesTop(id: Int): Boolean {
        if (!visited.add(id)) return false
        if (id == top) return true
        val parent = knownMessages[id] ?: return false
        if (parent.replyToTopId == top || parent.replyToMsgId == top) return true
        return parent.replyToMsgId?.let(::reachesTop) == true
    }
    return reachesTop(parentId)
}

internal fun mergeById(messages: List<Message>): List<Message> {
    val confirmedRandomIds = messages.mapNotNullTo(HashSet()) { message ->
        message.randomId?.takeIf { it != 0L && message.isConfirmedOutgoing() }
    }
    val seen = LinkedHashSet<Int>()
    return historyOrder(
        visibleMessages(
            messages.filter { message ->
                val suppressedPending =
                    message.isLocalPendingOrUnsent() &&
                        message.randomId != null &&
                        message.randomId in confirmedRandomIds
                !suppressedPending && seen.add(message.id.id)
            },
        ),
    )
}

/** A message newer than the loaded window must not be spliced into older history. */
internal fun incomingFitsOpenWindow(
    hasNewer: Boolean, newestLoadedId: Int, incomingId: Int
): Boolean = !hasNewer || incomingId <= newestLoadedId

internal fun upsertMessage(messages: List<Message>, incoming: Message): List<Message> {
    val index = messages.indexOfFirst { it.id.id == incoming.id.id }
    if (index < 0) {
        return mergeById(listOf(incoming) + messages)
    }
    val existing = messages[index]
    val merged = if (incoming.entities.isEmpty() && existing.entities.isNotEmpty()) {
        incoming.copy(entities = existing.entities)
    } else {
        incoming
    }
    return messages.toMutableList().also { it[index] = merged }
}
