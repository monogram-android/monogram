package org.monogram.core.models

import kotlin.math.abs

fun parseUpdateMessageIdMarker(kind: String): Pair<Long, Int>? {
    val prefix = "UpdateMessageId:"
    if (!kind.startsWith(prefix)) return null
    val parts = kind.removePrefix(prefix).split(':')
    if (parts.size != 2) return null
    val randomId = parts[0].toLongOrNull() ?: return null
    val messageId = parts[1].toIntOrNull() ?: return null
    if (randomId == 0L || messageId <= 0) return null
    return randomId to messageId
}

fun normalizeOutgoingText(text: String?): String =
    text?.replace("\r\n", "\n")?.trim().orEmpty()

fun Message.isLocalPendingOrUnsent(): Boolean = pending || failed || id.id <= 0

fun Message.isConfirmedOutgoing(): Boolean = outgoing && id.id > 0 && !pending && !failed

fun findMatchingPendingOutgoing(
    candidates: List<Message>,
    confirmed: Message,
    maxDateDeltaSeconds: Long? = null,
    preferLast: Boolean = true,
    strictRandomId: Boolean = false,
): Message? {
    if (candidates.any { it.id.id == confirmed.id.id }) return null
    if (confirmed.mediaKind == "geo" && !confirmed.outgoing) return null
    if (confirmed.randomId != null && confirmed.randomId != 0L) {
        val byRandomId = candidates.firstOrNull {
            it.id.chatId == confirmed.id.chatId &&
                it.randomId == confirmed.randomId &&
                it.isLocalPendingOrUnsent()
        }
        if (byRandomId != null) return byRandomId
        if (strictRandomId || confirmed.mediaKind == "geo") return null
    }
    if (confirmed.mediaKind == "geo" || !confirmed.outgoing) return null
    val sameKind = candidates.filter {
        it.id.chatId == confirmed.id.chatId &&
            it.outgoing &&
            it.isLocalPendingOrUnsent() &&
            it.mediaKind == confirmed.mediaKind &&
            (
                maxDateDeltaSeconds == null ||
                    it.date <= 0L ||
                    confirmed.date <= 0L ||
                    abs(confirmed.date - it.date) <= maxDateDeltaSeconds
            )
    }
    if (sameKind.isEmpty()) return null
    val incomingNorm = normalizeOutgoingText(confirmed.text)
    confirmed.groupedId?.let { group ->
        return sameKind.firstOrNull {
            it.groupedId == group && normalizeOutgoingText(it.text) == incomingNorm
        }
            ?: sameKind.firstOrNull { it.groupedId == group }
            ?: sameKind.firstOrNull {
                it.groupedId != null && normalizeOutgoingText(it.text) == incomingNorm
            }
            ?: sameKind.firstOrNull { it.groupedId != null }
    }
    val textMatched = sameKind.filter { normalizeOutgoingText(it.text) == incomingNorm }
    return if (preferLast) textMatched.lastOrNull() else textMatched.firstOrNull()
}
