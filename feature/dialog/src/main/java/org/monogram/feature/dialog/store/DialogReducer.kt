package org.monogram.feature.dialog.store

import com.arkivanov.mvikotlin.core.store.Reducer
import org.monogram.core.models.ChatActionKind
import org.monogram.core.models.ForumIo
import org.monogram.core.models.MessageId
import org.monogram.core.models.PeerId
import org.monogram.core.models.Presence
import org.monogram.core.models.TextEntities
import org.monogram.core.models.TypingPresence
import org.monogram.feature.dialog.DialogStore
import org.monogram.feature.dialog.DraftMention
import org.monogram.feature.dialog.applyMessageEdit
import org.monogram.feature.dialog.mergeLiveEdgeMessages
import org.monogram.feature.dialog.mergeOrReplaceMessages
import org.monogram.feature.dialog.pinnedIndexAfterReload
import org.monogram.feature.dialog.removeDeletedMessages

internal object DialogReducer : Reducer<DialogStore.State, Msg> {
    override fun DialogStore.State.reduce(msg: Msg): DialogStore.State = when (msg) {
        is Msg.TextTools -> copy(textTools = msg.value)
        is Msg.Loading -> copy(loading = msg.value)
        is Msg.LoadingOlder -> copy(
            loadingOlder = msg.value,
            prefetchingOlder = msg.value && msg.prefetch,
        )

        is Msg.LoadingNewer -> copy(loadingNewer = msg.value)
        is Msg.ServerHistoryBoundary -> copy(serverHistoryBoundaryId = msg.value)
        is Msg.ChecklistMutating -> copy(checklistMutations = if (msg.value) checklistMutations + msg.messageId else checklistMutations - msg.messageId)
        is Msg.PollVoting -> copy(pollVotesInFlight = if (msg.value) pollVotesInFlight + msg.messageId else pollVotesInFlight - msg.messageId)
        is Msg.ContactImportState -> copy(
            contactImportAttempt = msg.attempt,
            contactImportBusy = msg.busy,
            contactImportError = msg.error
        )

        is Msg.ContactAdmitted -> copy(contactAdmissionId = msg.randomId)
        is Msg.ChecklistAdmitted -> copy(checklistAdmissionId = msg.randomId)
        is Msg.PollAdmitted -> copy(pollAdmissionId = msg.randomId)
        is Msg.Sending -> copy(sending = msg.value)
        is Msg.Title -> copy(title = msg.value)
        is Msg.IsSelf -> copy(isSelf = msg.value)
        is Msg.IsGroup -> copy(isGroup = msg.value)
        is Msg.IsChannel -> copy(isChannel = msg.value)
        is Msg.IsBot -> copy(isBot = msg.value)
        is Msg.IsForum -> copy(isForum = msg.value)
        is Msg.CachedChatMeta -> {
            val nextRights = msg.rights
            copy(
                title = msg.title ?: title,
                isSelf = msg.isSelf,
                isGroup = msg.isGroup,
                isChannel = msg.isChannel,
                isBot = msg.isBot ?: isBot,
                isForum = msg.isForum,
                accessKnown = if (nextRights != null) true else accessKnown,
                left = nextRights?.left ?: left,
                canView = nextRights?.canView ?: canView,
                canSendPlain = nextRights?.canSendPlain ?: canSendPlain,
                canSendPhotos = nextRights?.canSendPhotos ?: canSendPhotos,
                canSendPolls = nextRights?.canSendPolls ?: canSendPolls,
                canForward = nextRights?.canForward ?: canForward,
                canDeleteOthers = nextRights?.canDeleteOthers ?: canDeleteOthers,
                canManageTopics = nextRights?.canManageTopics ?: canManageTopics,
                muted = msg.muted ?: muted,
                unreadCount = msg.unreadCount ?: unreadCount,
                readInboxMaxId = msg.readInboxMaxId ?: readInboxMaxId,
                readOutboxMaxId = msg.readOutboxMaxId ?: readOutboxMaxId,
                peerStatus = msg.peerStatus,
                peerStatusAt = msg.peerStatusAt,
                emojiStatusDocumentId = msg.emojiStatusDocumentId,
                photoCacheKey = msg.photoCacheKey,
                anchorMessageId = msg.anchorMessageId ?: anchorMessageId,
            )
        }
        is Msg.Senders -> copy(senders = senders + msg.value)
        is Msg.SenderTags -> copy(senderTags = msg.value)
        is Msg.CloudDraftRestored -> {
            val entities = TextEntities.parse(msg.value.entitiesJson)
            val mentions = entities.filter { it.kind == "mention_name" }.mapNotNull { entity ->
                entity.url?.toLongOrNull()?.let {
                    DraftMention(
                        PeerId(it), entity.offset, entity.length
                    )
                }
            }
            copy(
                composerRevision = composerRevision + 1,
                draft = msg.value.text,
                draftEntities = entities.filterNot { it.kind == "mention_name" && it.url?.toLongOrNull() != null },
                draftMentions = mentions,
                draftReplyId = msg.value.replyToMessageId,
                replyTo = (messages + pinnedMessages + listOfNotNull(replyTo)).firstOrNull {
                    it.id.id == msg.value.replyToMessageId
                },
                draftUnsupported = msg.value.hasUnsupportedContent,
                linkPreviewHidden = msg.value.noWebpage,
                draftFormatting = msg.markdown,
                draftHasMarkdown = draftHasMarkdown && draft == msg.value.text,
                draftPreview = null,
            )
        }

        is Msg.OutgoingMediaSends -> copy(outgoingMediaSends = msg.value)
        is Msg.OutgoingTextSends -> copy(outgoingTextSends = msg.value)
        is Msg.OutgoingSendSync -> copy(outgoingSendSync = msg.value)
        is Msg.DraftSync -> copy(draftSync = msg.value)
        is Msg.Draft -> if (draft == msg.value) copy(composerRevision = composerRevision + 1) else copy(
            composerRevision = composerRevision + 1,
            draft = msg.value,
            draftFormatting = draftFormatting && msg.value.isNotEmpty(),
            draftEntities = if (msg.value.isEmpty()) emptyList() else draftEntities,
            draftPreview = null,
            draftHasMarkdown = draftHasMarkdown && msg.value.isNotEmpty(),
        )

        is Msg.DraftFormatting -> copy(
            composerRevision = composerRevision + 1,
            draftFormatting = msg.value && draft.isNotEmpty(),
            draftPreview = null
        )

        is Msg.DraftEntities -> copy(
            draftEntities = msg.value, draftPreview = null, composerRevision = composerRevision + 1
        )

        is Msg.DraftPreview -> copy(draftPreview = msg.value, draftHasMarkdown = msg.hasMarkdown)
        is Msg.PendingAttach -> copy(
            pendingAttach = msg.items,
            composerRevision = composerRevision + 1,
            attachmentRevision = attachmentRevision + 1
        )

        is Msg.LinkPreview -> copy(
            linkPreview = msg.preview,
            linkPreviewUrl = msg.url,
            linkPreviewFixed = msg.fixed,
            linkPreviewLoading = msg.loading,
            linkPreviewHidden = msg.hidden,
            linkPreviewChoice = msg.choice,
            linkPreviewUrls = msg.urls,
        )

        is Msg.ReplyTo -> copy(
            composerRevision = composerRevision + 1,
            replyTo = msg.value,
            draftReplyId = msg.value?.id?.id ?: 0,
            composerFocusSeq = if (msg.focusComposer) composerFocusSeq + 1 else composerFocusSeq,
        )

        is Msg.Editing -> copy(editing = msg.value, editingChecklistItemId = msg.itemId)
        is Msg.ForwardMessage -> copy(forwardMessage = msg.value)
        is Msg.ForwardTargets -> copy(forwardTargets = msg.value)
        is Msg.ForwardQuery -> copy(forwardQuery = msg.value)
        is Msg.Forwarding -> copy(forwarding = msg.value)
        is Msg.ForwardHint -> copy(forwardHint = msg.value)
        is Msg.Membership -> copy(
            left = msg.left ?: left,
            muted = msg.muted ?: muted,
            blockedByMe = msg.blockedByMe ?: blockedByMe,
            canSendPlain = msg.canSendPlain ?: canSendPlain,
            canSendPhotos = msg.canSendPhotos ?: canSendPhotos,
            canSendPolls = msg.canSendPolls ?: canSendPolls,
        )

        is Msg.Rights -> copy(
            accessKnown = true,
            left = msg.access.left,
            canView = msg.access.canView,
            canSendPlain = msg.access.canSendPlain,
            canSendPhotos = msg.access.canSendPhotos,
            canSendPolls = msg.access.canSendPolls,
            canForward = msg.access.canForward,
            canDeleteOthers = msg.access.canDeleteOthers,
            canManageTopics = msg.access.canManageTopics,
        )

        is Msg.SearchQuery -> copy(searchQuery = msg.value)
        is Msg.Searching -> copy(searching = msg.value)
        is Msg.Messages -> copy(
            messages = Presence.withReadState(
                filterThreadMessages(
                    visibleMessages(
                        mergeById(
                            if (msg.liveEdge && messages.isNotEmpty()) {
                                mergeLiveEdgeMessages(messages, msg.value)
                            } else {
                                mergeOrReplaceMessages(
                                    current = messages,
                                    incoming = msg.value,
                                    replace = msg.replace || msg.fromCache || messages.isEmpty(),
                                )
                            },
                        ),
                    ),
                    threadTopId,
                    isForum,
                ),
                readOutboxMaxId,
            ),
            fromCache = msg.fromCache,
            error = if (msg.fromCache) error else null,
            hasOlder = when {
                msg.searchHit -> false
                msg.replace -> true
                else -> hasOlder
            },
            hasNewer = when {
                msg.liveEdge || msg.searchHit -> false
                msg.replace -> true
                msg.fromCache -> hasNewer
                else -> false
            },
        )

        is Msg.Prepend -> copy(
            messages = filterThreadMessages(mergeById(msg.value + messages), threadTopId, isForum),
        )

        is Msg.AppendOlder -> copy(
            messages = filterThreadMessages(mergeById(messages + msg.value), threadTopId, isForum),
        )

        is Msg.ReplacePending -> {
            val targetRandomId = msg.sent.randomId?.takeIf { it != 0L }
            val matchedByPendingId = messages.any { it.id.id == msg.pendingId }
            val matchedByTargetId = messages.any { it.id.id == msg.sent.id.id }
            val preservedRandomId =
                targetRandomId
                    ?: messages.firstOrNull {
                        it.id.id == msg.pendingId || it.id.id == msg.sent.id.id
                    }?.randomId
            val replacement = msg.sent.copy(randomId = preservedRandomId)
            val updated =
                if (matchedByPendingId || matchedByTargetId || targetRandomId != null) {
                    messages.mapNotNull {
                        when {
                            it.id.id == msg.pendingId -> replacement
                            it.id.id == msg.sent.id.id -> replacement
                            targetRandomId != null &&
                                it.randomId == targetRandomId &&
                                (it.pending || it.failed || it.id.id <= 0) -> null
                            else -> it
                        }
                    }
                } else {
                    messages
                }
            copy(messages = mergeById(updated))
        }

        is Msg.BindPending -> copy(
            messages = mergeById(
                messages.map { message ->
                    if (message.randomId == msg.randomId && (message.pending || message.failed || message.id.id < 0)) {
                        message.copy(
                            id = MessageId(message.id.chatId, msg.messageId),
                            pending = false,
                            failed = false,
                        )
                    } else {
                        message
                    }
                },
            ),
        )

        is Msg.MessageEdited -> copy(
            messages = applyMessageEdit(messages, msg.value),
            pinnedMessages = applyMessageEdit(pinnedMessages, msg.value),
        )

        is Msg.MessagesDeleted -> copy(
            messages = removeDeletedMessages(messages, msg.ids),
            pinnedMessages = removeDeletedMessages(pinnedMessages, msg.ids),
            pinnedIndex = pinnedIndex.coerceAtMost(
                (pinnedMessages.count { it.id.id !in msg.ids } - 1).coerceAtLeast(0),
            ),
        )

        is Msg.Append -> copy(
            messages = Presence.withReadState(
                filterThreadMessages(upsertMessage(messages, msg.value), threadTopId, isForum),
                readOutboxMaxId,
            ),
        )

        is Msg.HasOlder -> copy(hasOlder = msg.value)
        is Msg.HasNewer -> copy(hasNewer = msg.value)
        is Msg.PinnedListOpen -> copy(pinnedListOpen = msg.value)
        is Msg.UnreadCount -> copy(unreadCount = msg.value)
        is Msg.UnreadMentionsCount -> copy(unreadMentionsCount = msg.value.coerceAtLeast(0))
        is Msg.UnreadReactionsCount -> copy(unreadReactionsCount = msg.value.coerceAtLeast(0))
        is Msg.ReadInbox -> copy(readInboxMaxId = msg.value)
        is Msg.Pinned -> copy(
            pinnedMessages = msg.value,
            pinnedIndex = pinnedIndexAfterReload(
                pinnedMessages.getOrNull(pinnedIndex)?.id?.id,
                msg.value,
            ),
        )

        is Msg.PinnedIndex -> copy(pinnedIndex = msg.value)
        is Msg.Error -> copy(error = msg.value)
        is Msg.HistoryError -> copy(historyError = msg.value)
        is Msg.HistoryRetrying -> copy(historyRetrying = msg.value)
        is Msg.Typing -> {
            val next = if (msg.active) {
                val name =
                    msg.name?.takeIf { it.isNotBlank() } ?: typingUsers[msg.userId]?.name.orEmpty()
                val action = msg.action.ifBlank {
                    typingUsers[msg.userId]?.action ?: ChatActionKind.Typing.wire
                }
                (typingUsers - msg.userId) + (msg.userId to TypingPresence(name, action))
            } else {
                typingUsers - msg.userId
            }
            copy(typingUsers = next, typing = next.isNotEmpty())
        }

        is Msg.PeerStatus -> copy(peerStatus = msg.status, peerStatusAt = msg.at)
        is Msg.EmojiStatus -> copy(emojiStatusDocumentId = msg.documentId)
        is Msg.ChatProfile -> copy(
            membersCount = msg.members ?: membersCount,
            onlineCount = if (msg.authoritative) msg.online else (msg.online ?: onlineCount),
        )

        is Msg.ReadOutbox -> copy(
            readOutboxMaxId = msg.value,
            messages = Presence.withReadState(messages, msg.value),
        )

        is Msg.ReadReceiptConfig -> copy(readReceiptConfig = msg.value)
        is Msg.Viewers -> copy(messageViewers = messageViewers + (msg.messageId to msg.value))
        is Msg.ViewerPage -> if (msg.poll) copy(pollVoterPages = pollVoterPages + (msg.messageId to msg.value))
        else copy(reactionPages = reactionPages + (msg.messageId to msg.value))

        is Msg.ReactionUsers -> copy(reactionUsers = reactionUsers + (msg.messageId to msg.value))
        is Msg.PollVoters -> copy(pollVoters = pollVoters + (msg.messageId to msg.value))
        is Msg.OutboxRead -> copy(outboxReadStates = outboxReadStates + (msg.messageId to msg.value))
        is Msg.MarkFailed -> copy(
            messages = messages.map {
                if (it.id.id == msg.pendingId) it.copy(pending = false, failed = true) else it
            },
        )

        is Msg.Drop -> copy(messages = messages.filterNot { it.id.id == msg.messageId })
        is Msg.PhotoCacheKey -> copy(photoCacheKey = msg.value)
        is Msg.Anchor -> copy(
            anchorMessageId = msg.value,
            anchorAtTop = msg.atTop,
            anchorRequestId = msg.requestId,
        )

        is Msg.SavedGifs -> copy(
            savedGifs = msg.value,
            savedGifsLoaded = true,
            savedGifsError = msg.error,
        )

        is Msg.SavedGifsLoaded -> copy(savedGifsLoaded = msg.value)
        is Msg.GifPicker -> copy(gifPickerOpen = msg.open)
        is Msg.ComposerPanel -> copy(composerPanel = msg.value)
        is Msg.EmojiTab -> copy(emojiTab = msg.value)
        is Msg.StickerSets -> copy(
            stickerSets = msg.value,
            stickerSetsLoaded = true,
            stickerSetsError = msg.error,
        )

        is Msg.EmojiSets -> copy(
            emojiSets = msg.value,
            emojiSetsLoaded = true,
            emojiSetsError = msg.error,
        )

        is Msg.StickerPackLoading -> copy(
            loadingStickerPackIds = loadingStickerPackIds + msg.setId,
            failedStickerPackIds = failedStickerPackIds - msg.setId,
        )

        is Msg.StickerPackLoaded -> copy(
            openStickerPack = msg.value,
            loadedStickerPacks = loadedStickerPacks + (msg.value.id to msg.value),
            loadingStickerPackIds = loadingStickerPackIds - msg.value.id,
            failedStickerPackIds = failedStickerPackIds - msg.value.id,
        )

        is Msg.StickerPackFailed -> copy(
            loadingStickerPackIds = loadingStickerPackIds - msg.setId,
            failedStickerPackIds = failedStickerPackIds + msg.setId,
        )

        is Msg.Reactions -> copy(
            messages = messages.map {
                if (it.id.id == msg.messageId) it.copy(reactionsJson = msg.json) else it
            },
        )

        is Msg.PendingChat -> copy(pendingChatId = msg.chatId, pendingChatMessageId = msg.messageId)
        is Msg.DiscussionUnread -> copy(discussionUnread = msg.value)
        is Msg.RecentReactions -> copy(recentReactions = msg.value)
        is Msg.Topics -> {
            val merged = if (msg.append) {
                val seen = topics.map { it.id }.toMutableSet()
                topics + msg.value.filter { seen.add(it.id) }
            } else {
                msg.value
            }
            copy(topics = ForumIo.sortForumTopics(merged), topicsCount = msg.count)
        }

        is Msg.LoadingTopics -> copy(loadingTopics = msg.value)
        is Msg.HasMoreTopics -> copy(hasMoreTopics = msg.value)
        is Msg.TopicClosed -> copy(
            topicClosed = msg.value,
            canSendPlain = canSendPlain && !msg.value,
            canSendPolls = canSendPolls && !msg.value,
        )

        is Msg.TopicHeader -> copy(
            title = msg.title.ifBlank { title },
            topicIconColor = msg.iconColor,
            topicIconEmojiId = msg.iconEmojiId,
        )

        is Msg.BotNotice -> copy(botNotice = msg.text, botAlert = msg.alert && msg.text != null)
        is Msg.BotUrl -> copy(botUrl = msg.value)
        is Msg.CopyText -> copy(copyText = msg.value)
        is Msg.KeyboardDismissedKey -> copy(keyboardDismissedKey = msg.value)
        is Msg.InlineQuery -> copy(inlineQuery = msg.value)
        is Msg.InlinePage -> copy(
            inlineResults = msg.results,
            inlineLoading = msg.loading,
            inlineError = msg.error,
        )

        is Msg.MentionQuery -> copy(mentionToken = msg.value)
        is Msg.MentionPage -> copy(
            mentionCandidates = msg.candidates,
            mentionLoading = msg.loading,
            mentionHasMore = msg.hasMore,
        )

        is Msg.DraftMentions -> copy(
            draftMentions = msg.value, composerRevision = composerRevision + 1
        )
    }
}
