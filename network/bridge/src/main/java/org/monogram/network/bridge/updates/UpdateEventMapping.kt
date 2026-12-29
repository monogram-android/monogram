package org.monogram.network.bridge.updates

import org.monogram.core.common.AppLog
import org.monogram.core.models.PeerId
import org.monogram.core.models.parseUpdateMessageIdMarker
import org.monogram.network.bridge.MtprotoUpdate
import org.monogram.network.bridge.chat.toChatModels
import uniffi.monogram_mtproto.UpdateEventDto
import org.monogram.network.bridge.message.toModel as toDraftModel
import org.monogram.network.bridge.message.toModel as toMessageModel

/**
 * Domain updates for one native event. `ChatsChanged` and `FoldersChanged` only
 * request a refresh, so they map to nothing and the caller schedules the fetch.
 */
internal fun UpdateEventDto.toMtprotoUpdates(): List<MtprotoUpdate> = when (val event = this) {
    is UpdateEventDto.ChatsChanged,
    is UpdateEventDto.FoldersChanged,
    is UpdateEventDto.FolderChanged,
    is UpdateEventDto.FolderOrderChanged,
    is UpdateEventDto.DialogPinsChanged,
    is UpdateEventDto.PeerDisplayNameChanged -> {
        emptyList()
    }

    is UpdateEventDto.ChannelHistoryLost -> {
        listOf(MtprotoUpdate.Ignored("channel_difference_too_long:${event.chatId}"))
    }

    is UpdateEventDto.MessagePinsChanged -> {
        listOf(MtprotoUpdate.MessagePinsChanged(PeerId(event.chatId)))
    }

    is UpdateEventDto.OutgoingMessageAcknowledged -> {
        listOf(
            MtprotoUpdate.OutgoingMessageAcknowledged(
                event.randomId,
                event.result.toMessageModel(),
            ),
        )
    }

    is UpdateEventDto.OutgoingMessageId -> {
        if (event.randomId == 0L || event.messageId <= 0) {
            emptyList()
        } else {
            listOf(MtprotoUpdate.OutgoingMessageId(event.randomId, event.messageId))
        }
    }

    is UpdateEventDto.ScheduledMessageChanged -> {
        listOf(MtprotoUpdate.ScheduledMessageChanged(event.message.toMessageModel()))
    }

    is UpdateEventDto.ScheduledMessagesDeleted -> {
        listOf(
            MtprotoUpdate.ScheduledMessagesDeleted(
                PeerId(event.chatId),
                event.messageIds,
                event.sentMessageIds,
            ),
        )
    }

    is UpdateEventDto.PollChanged -> {
        listOf(MtprotoUpdate.PollChanged(event.pollId))
    }

    is UpdateEventDto.DraftChanged -> {
        listOf(MtprotoUpdate.DraftChanged(event.draft.toDraftModel()))
    }

    is UpdateEventDto.NewMessage -> {
        AppLog.api("updates", "newMessage chat=${event.message.chatId} id=${event.message.id}")
        listOf(MtprotoUpdate.NewMessage(event.message.toMessageModel()))
    }

    is UpdateEventDto.MessageContentInvalidated -> {
        error("Message content must be resolved before delivery")
    }

    is UpdateEventDto.MessageEdited -> {
        AppLog.api(
            "updates", "messageEdited chat=${event.message.chatId} id=${event.message.id}"
        )
        listOf(MtprotoUpdate.MessageEdited(event.message.toMessageModel()))
    }

    is UpdateEventDto.MessagesDeleted -> {
        listOf(
            MtprotoUpdate.MessagesDeleted(
                chatId = event.chatId?.let(::PeerId),
                messageIds = event.messageIds,
            ),
        )
    }

    is UpdateEventDto.PeerTyping -> {
        listOf(
            MtprotoUpdate.PeerTyping(
                chatId = PeerId(event.chatId),
                userId = PeerId(event.userId),
                typing = event.typing,
                action = event.action.ifBlank { if (event.typing) "typing" else "" },
                threadId = event.threadId,
            ),
        )
    }

    is UpdateEventDto.PeerEmojiStatus -> {
        listOf(
            MtprotoUpdate.PeerEmojiStatus(
                userId = PeerId(event.userId), documentId = event.documentId
            ),
        )
    }

    is UpdateEventDto.PeerStatus -> {
        listOf(
            MtprotoUpdate.PeerStatus(
                userId = PeerId(event.userId),
                status = event.status,
                statusAt = event.statusAt,
            ),
        )
    }

    is UpdateEventDto.ReadInbox -> {
        AppLog.api(
            "read-state",
            "server chat=${event.chatId} max=${event.maxId} unread=${event.stillUnread}",
        )
        listOf(
            MtprotoUpdate.ReadInbox(
                chatId = PeerId(event.chatId),
                maxId = event.maxId,
                stillUnread = event.stillUnread,
            ),
        )
    }

    is UpdateEventDto.ReadOutbox -> {
        listOf(
            MtprotoUpdate.ReadOutbox(chatId = PeerId(event.chatId), maxId = event.maxId),
        )
    }

    is UpdateEventDto.Ignored -> {
        ignoredUpdates(event.kind)
    }

    is UpdateEventDto.SavedGifsChanged -> {
        listOf(MtprotoUpdate.SavedGifsChanged)
    }

    is UpdateEventDto.MessageReactions -> {
        listOf(
            MtprotoUpdate.MessageReactions(
                chatId = PeerId(event.chatId),
                messageId = event.messageId,
                reactionsJson = event.reactionsJson,
            ),
        )
    }

    is UpdateEventDto.DiscussionInbox -> {
        listOf(
            MtprotoUpdate.DiscussionInbox(
                channelId = PeerId(event.channelId),
                topMessageId = event.topMessageId,
                readMaxId = event.readMaxId,
            ),
        )
    }

    is UpdateEventDto.DialogsPatched -> {
        if (event.chats.isEmpty()) {
            emptyList()
        } else {
            listOf(MtprotoUpdate.ChatsChanged(event.chats.toChatModels(assignPinOrder = false)))
        }
    }

    is UpdateEventDto.SyncState -> {
        listOf(MtprotoUpdate.SyncState(event.isSyncing))
    }
}

private fun ignoredUpdates(kind: String): List<MtprotoUpdate> {
    val parts = kind.split(':')
    return when {
        kind.startsWith("dialog_unread_mark:") -> {
            val chatId = parts.getOrNull(1)?.toLongOrNull()
            val unread = parts.getOrNull(2) == "1"
            listOfNotNull(chatId?.let { MtprotoUpdate.DialogUnreadMark(PeerId(it), unread) })
        }

        kind.startsWith("notify_settings:") -> {
            val peerKind = parts.getOrNull(1).orEmpty()
            val chatId = parts.getOrNull(2)?.toLongOrNull() ?: 0L
            val muteUntil = parts.getOrNull(3)?.toIntOrNull() ?: 0
            if (peerKind.isEmpty()) {
                emptyList()
            } else {
                listOf(
                    MtprotoUpdate.NotifySettingsChanged(
                        peerKind = peerKind,
                        chatId = PeerId(chatId),
                        muteUntil = muteUntil,
                        topicId = parts.getOrNull(4)?.toIntOrNull()?.takeIf { it > 0 },
                        muteSpecified = parts.getOrNull(5)?.let { it == "1" } ?: true,
                    ),
                )
            }
        }

        kind.startsWith("UpdateMessageId:") -> {
            listOfNotNull(parseUpdateMessageIdMarker(kind)?.let { (randomId, messageId) ->
                MtprotoUpdate.OutgoingMessageId(randomId, messageId)
            })
        }

        kind.startsWith("unread_mentions_delta:") -> {
            val chatId = parts.getOrNull(1)?.toLongOrNull()
            val delta = parts.getOrNull(2)?.toIntOrNull() ?: 1
            listOfNotNull(chatId?.let { MtprotoUpdate.UnreadMentionsDelta(PeerId(it), delta) })
        }

        kind.startsWith("unread_reactions_delta:") -> {
            val chatId = parts.getOrNull(1)?.toLongOrNull()
            val delta = parts.getOrNull(2)?.toIntOrNull() ?: 1
            listOfNotNull(chatId?.let { MtprotoUpdate.UnreadReactionsDelta(PeerId(it), delta) })
        }

        else -> {
            AppLog.api("updates", "ignored $kind")
            listOf(MtprotoUpdate.Ignored(kind))
        }
    }
}
