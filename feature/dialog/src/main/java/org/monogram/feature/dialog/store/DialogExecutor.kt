package org.monogram.feature.dialog.store

import com.arkivanov.mvikotlin.extensions.coroutines.CoroutineExecutor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.monogram.core.common.AppLog
import org.monogram.core.common.Outcome
import org.monogram.core.common.PerfLog
import org.monogram.core.common.telegram.TelegramError
import org.monogram.core.database.OfflineWarmup
import org.monogram.core.database.SessionMetadataStore
import org.monogram.core.markup.MarkupParser
import org.monogram.core.models.Chat
import org.monogram.core.models.CloudDraft
import org.monogram.core.models.ForumIo
import org.monogram.core.models.LastSeen
import org.monogram.core.models.MessageSendOptions
import org.monogram.core.models.Message
import org.monogram.core.models.NotifyDefaults
import org.monogram.core.models.NotifySettings
import org.monogram.core.models.OutgoingMessageResult
import org.monogram.core.models.PeerId
import org.monogram.core.models.Profile
import org.monogram.core.models.UploadItem
import org.monogram.core.models.confirmedAccess
import org.monogram.core.models.isPlaceholderPeerTitle
import org.monogram.core.models.preferredPeerTitle
import org.monogram.core.models.replaceComposedDialogSeed
import org.monogram.core.ui.components.PeerPresence
import org.monogram.feature.dialog.ComposerPanels
import org.monogram.feature.dialog.DialogMemory
import org.monogram.feature.dialog.DialogStore
import org.monogram.feature.dialog.HISTORY_CACHE_LIMIT
import org.monogram.feature.dialog.HISTORY_FIRST_LIMIT
import org.monogram.feature.dialog.ReadOnlyBarAction
import org.monogram.feature.dialog.applyMessageEdit
import org.monogram.feature.dialog.contiguousHistoryFromNewest
import org.monogram.feature.dialog.encodeSenderTags
import org.monogram.feature.dialog.forgetEvictedDialogMeta
import org.monogram.feature.dialog.historyHasMore
import org.monogram.feature.dialog.mergeSenderTags
import org.monogram.feature.dialog.parseUpdateMessageId
import org.monogram.feature.dialog.pinnedMetaKey
import org.monogram.feature.dialog.readOnlyBarAction
import org.monogram.feature.dialog.tagsMetaKey
import org.monogram.feature.dialog.unreadAnchorId
import org.monogram.feature.dialog.unreadDividerIndex
import org.monogram.network.bridge.MtprotoClient
import org.monogram.network.bridge.MtprotoUpdate
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext

private const val UNREAD_SEEK_NEWER = 20

private fun presenceLabelChanged(
    previousStatus: String?,
    previousAt: Long?,
    nextStatus: String?,
    nextAt: Long?,
): Boolean {
    val now = System.currentTimeMillis()
    return LastSeen.resolve(previousStatus, previousAt, now) !=
        LastSeen.resolve(
            nextStatus,
            nextAt,
            now,
        )
}

internal class DialogExecutor(
    internal val client: MtprotoClient,
    internal val memory: DialogMemory = DialogMemory.legacy,
    internal val warmup: OfflineWarmup?,
    internal val sessionStore: SessionMetadataStore?,
    internal val chatId: PeerId,
    jumpToMessageId: Int,
    internal val threadTopMsgId: Int,
    internal val seedIsForum: Boolean?,
    internal val markup: MarkupParser,
    internal val isPremium: () -> Boolean,
    internal val markupContext: CoroutineContext,
    mainContext: CoroutineContext,
) : CoroutineExecutor<DialogStore.Intent, Unit, DialogStore.State, Msg, Nothing>(mainContext) {
    internal val textTools = DialogTextTools(this)
    internal val pendingPollRefreshes = linkedSetOf<Long>()
    internal var pollRefreshJob: Job? = null
    internal var readReceiptJob: Job? = null
    internal var readReceiptSending = false
    internal var pendingReadMaxId = 0
    internal var searchJob: Job? = null
    internal var typingJob: Job? = null
    internal var inlineJob: Job? = null
    internal var mentionJob: Job? = null
    internal var mentionMemberOffset: Int = 0
    internal var mentionJumpBusy: Boolean = false
    internal var reactionJumpBusy: Boolean = false
    internal val unreadMentionIds = linkedSetOf<Int>()
    internal val unreadReactionIds = linkedSetOf<Int>()
    internal var unreadMentionsExhausted: Boolean = false
    internal var unreadReactionsExhausted: Boolean = false
    internal val unreadMutex = kotlinx.coroutines.sync.Mutex()
    internal var visibleUnreadIds: Set<Int> = emptySet()
    internal var unreadConsumeJob: Job? = null
    internal var unreadRevision: Int = 0
    internal var topicHeaderJob: Job? = null
    internal var topicsLoadingGen: Int = -1
    internal var confirmingInlineUser: String? = null
    internal var linkPreviewJob: Job? = null
    internal val loadingStickerPacks = mutableSetOf<Long>()
    internal val stickerPackRequests = Semaphore(2)
    internal val inlineBots = HashMap<String, PeerId>()
    internal var lastTypingSent: Boolean? = null
    internal var historyGen: Int = 0
    private var accessRevision = 0
    private var profileRequest = 0
    private var appliedProfileRequest = 0
    internal var historyJob: Job? = null
    internal var olderJob: Job? = null
    internal var newerJob: Job? = null
    private var resumeHistory = false
    internal var newerRequestId: Int = 0
    internal var activeNewerRequestId: Int? = null
    internal var newerHistoryCursor: Pair<Int, Int>? = null
    internal var olderRequestId: Int = 0

    internal var activeOlderRequestId: Int? = null
    internal var pinnedRequested = false
    internal var pinnedLoadJob: Job? = null
    internal var cachedOlderTail: List<Message> = emptyList()

    internal val olderPageAdmission = HistoryPageAdmission()
    internal val newerPageAdmission = HistoryPageAdmission()

    // Only network pages or covered cache slices may advance this cursor.
    internal var serverHistoryBoundaryId: Int?
        get() = state().serverHistoryBoundaryId
        set(value) = dispatch(Msg.ServerHistoryBoundary(value))
    internal var anchorToUnread = false
    internal var unreadAroundGeneration: Int? = null
    internal var readReceiptsEnabled = true
    internal var pendingUnreadAnchorId: Int? = null
    internal var confirmedNonForum: Boolean = false
    internal var forumUnknown: Boolean = seedIsForum == null
    internal var pendingJump = jumpToMessageId
    internal var inFlightSends = 0
    internal var composerCloudDraft = CloudDraft(chatId, threadTopMsgId)
    internal var composerMarkdown = false
    internal var draftWritesPending = 0
    internal var draftSavedRevision = 0L
    internal var draftPreviewJob: Job? = null
    private var notifyDefaults: NotifyDefaults? = if (memory.cacheAccountGlobals) memory.notifyDefaults else null
    private var rawMuted = false
    private var muteOverride = false
    private var sourceLastMessageId = 0
    private var peerIsChannel = false
    private var peerIsGroup = false
    internal val typingJobs = HashMap<Long, Job>()
    internal val viewersInFlight = mutableSetOf<Int>()
    internal val readDatesInFlight = mutableSetOf<Int>()
    internal val configInFlight = AtomicBoolean(false)
    internal val sendSeq = AtomicInteger(0)

    internal fun emit(msg: Msg) = dispatch(msg)

    internal fun snapshot(): DialogStore.State = state()

    internal val work get() = scope
    internal val isChannel get() = state().isChannel

    override fun executeAction(action: Unit) {
        observeComposerDraft()
        warmup
            ?.observeOutgoingTextSends()
            ?.onEach { rows ->
                emit(
                    Msg.OutgoingTextSends(
                        rows.filter {
                            it.message.chatId == chatId.value && (threadTopMsgId <= 0 || it.message.replyToTopId == threadTopMsgId)
                        },
                    ),
                )
            }?.launchIn(work)
        warmup
            ?.observeOutgoingMediaSends()
            ?.onEach { rows ->
                emit(
                    Msg.OutgoingMediaSends(
                        rows.filter {
                            it.batch.chatId == chatId.value &&
                                (threadTopMsgId <= 0 || it.items.any { item -> item.message.replyToTopId == threadTopMsgId })
                        },
                    ),
                )
            }?.launchIn(work)
        warmup
            ?.outgoingSendSync
            ?.state
            ?.onEach { emit(Msg.OutgoingSendSync(it)) }
            ?.launchIn(work)
        client
            .updates()
            .onEach { update ->
                when (update) {
                    is MtprotoUpdate.PollChanged -> {
                        refreshPoll(update.pollId)
                    }

                    is MtprotoUpdate.OutgoingMessageAcknowledged -> {
                        val result = update.result
                        if (result is OutgoingMessageResult.Sent && result.message.id.chatId == chatId && state().searchQuery.isBlank() &&
                            (
                                threadTopMsgId <= 0 ||
                                    inCommentThread(
                                        result.message,
                                    )
                            )
                        ) {
                            absorbIncoming(
                                result.message.copy(randomId = update.randomId),
                                matchPendingByRandomIdOnly = true,
                            )
                        }
                    }

                    is MtprotoUpdate.NewMessage -> {
                        if (update.message.id.chatId == chatId) {
                            if (state().searchQuery.isNotBlank()) return@onEach
                            if (threadTopMsgId > 0 && !inCommentThread(update.message)) return@onEach
                            absorbIncoming(update.message)
                        }
                    }

                    is MtprotoUpdate.MessageEdited -> {
                        if (update.message.id.chatId == chatId) {
                            val existing =
                                state().messages.firstOrNull { it.id.id == update.message.id.id }
                                    ?: state().pinnedMessages.firstOrNull { it.id.id == update.message.id.id }
                            val next =
                                applyMessageEdit(
                                    listOf(existing ?: update.message),
                                    update.message,
                                ).first()
                            if (existing != next) {
                                dispatch(Msg.MessageEdited(update.message))
                                textTools.messagesChanged(setOf(update.message.id.id))
                                rememberPinned()
                            }
                        }
                    }

                    is MtprotoUpdate.MessagesDeleted -> {
                        if (update.chatId == null || update.chatId == chatId) {
                            val deleted = update.messageIds.toSet()
                            if (deleted.isNotEmpty()) {
                                dispatch(Msg.MessagesDeleted(deleted))
                                textTools.messagesChanged(deleted)
                                rememberPinned()
                                if (!update.persisted) {
                                    scope.launch {
                                        warmup?.deleteMessages(chatId, deleted)
                                    }
                                }
                            }
                        }
                    }

                    is MtprotoUpdate.PeerTyping -> {
                        val threadId = update.threadId
                        if (update.chatId == chatId && (threadId == null || threadId == ForumIo.historyThreadId(threadTopMsgId))) {
                            applyTyping(update.userId, update.typing, update.action)
                        }
                    }

                    is MtprotoUpdate.MessagePinsChanged -> {
                        if (update.chatId == chatId) loadPinned(force = true)
                    }

                    is MtprotoUpdate.UnreadMentions, is MtprotoUpdate.UnreadReactions, is MtprotoUpdate.UnreadMentionsDelta, is MtprotoUpdate.UnreadReactionsDelta -> {
                        handleUnreadCounterUpdate(
                            update,
                        )
                    }

                    is MtprotoUpdate.ReadInbox -> {
                        if (update.chatId == chatId) {
                            val current = state()
                            if (threadTopMsgId > 0 || update.maxId < current.readInboxMaxId) return@onEach
                            if (current.readInboxMaxId != update.maxId) {
                                dispatch(Msg.ReadInbox(update.maxId))
                            }
                            val unread = update.stillUnread.coerceAtLeast(0)
                            if (current.unreadCount != unread) {
                                dispatch(Msg.UnreadCount(unread))
                            }
                        }
                    }

                    is MtprotoUpdate.ReadOutbox -> {
                        if (update.chatId == chatId) {
                            if (state().readOutboxMaxId != update.maxId) {
                                dispatch(Msg.ReadOutbox(update.maxId))
                            }
                        }
                    }

                    is MtprotoUpdate.PeerEmojiStatus -> {
                        if (update.userId == chatId && state().emojiStatusDocumentId != update.documentId) {
                            dispatch(Msg.EmojiStatus(update.documentId))
                        }
                        val sender = state().senders[update.userId]
                        if (sender != null && sender.emojiStatusDocumentId != update.documentId) {
                            dispatch(
                                Msg.Senders(
                                    mapOf(
                                        update.userId to
                                            sender.copy(
                                                emojiStatusDocumentId = update.documentId,
                                            ),
                                    ),
                                ),
                            )
                        }
                        scope.launch {
                            sessionStore?.updatePeerEmojiStatus(
                                update.userId.value,
                                update.documentId,
                            )
                        }
                    }

                    is MtprotoUpdate.PeerStatus -> {
                        if (update.userId == chatId) {
                            val current = state()
                            if (!LastSeen.affectsUi(
                                    current.peerStatus,
                                    current.peerStatusAt,
                                    update.status,
                                    update.statusAt,
                                )
                            ) {
                                return@onEach
                            }
                            PeerPresence.record(
                                update.userId.value,
                                update.status,
                                update.statusAt,
                            )
                            if (presenceLabelChanged(
                                    current.peerStatus,
                                    current.peerStatusAt,
                                    update.status,
                                    update.statusAt,
                                )
                            ) {
                                dispatch(Msg.PeerStatus(update.status, update.statusAt))
                            }
                            scope.launch {
                                sessionStore?.updatePeerStatus(
                                    update.userId.value,
                                    update.status,
                                    update.statusAt,
                                )
                            }
                        }
                    }

                    is MtprotoUpdate.NotifySettingsChanged -> {
                        if (update.topicId != null) return@onEach
                        if (update.peerKind == "peer" && update.chatId == chatId) {
                            applyPeerNotify(update.muteUntil, update.muteSpecified)
                        } else if (update.peerKind == "users" || update.peerKind == "chats" || update.peerKind == "broadcasts") {
                            loadDialogNotifyDefaults()
                        }
                    }

                    is MtprotoUpdate.ChatsChanged -> {
                        val chat = update.chats.firstOrNull { it.id == chatId } ?: return@onEach
                        val current = state()
                        val title = preferredPeerTitle(chat.title, current.title, chat.id.value)
                        if (current.title != title) dispatch(Msg.Title(title))
                        if (chat.readInboxMaxId >= current.readInboxMaxId && current.unreadCount != chat.unreadCount) {
                            dispatch(Msg.UnreadCount(chat.unreadCount))
                        }
                        applyUnreadCountersFromChat(
                            chat.unreadMentionsCount,
                            chat.unreadReactionsCount,
                        )
                        if (chat.readInboxMaxId > current.readInboxMaxId) {
                            dispatch(Msg.ReadInbox(chat.readInboxMaxId))
                        }
                        if (current.readOutboxMaxId != chat.readOutboxMaxId) {
                            dispatch(Msg.ReadOutbox(chat.readOutboxMaxId))
                        }
                        PeerPresence.record(
                            chat.id.value,
                            chat.peerStatus,
                            chat.peerStatusAt,
                        )
                        if (presenceLabelChanged(
                                current.peerStatus,
                                current.peerStatusAt,
                                chat.peerStatus,
                                chat.peerStatusAt,
                            )
                        ) {
                            dispatch(Msg.PeerStatus(chat.peerStatus, chat.peerStatusAt))
                        }
                        if (current.emojiStatusDocumentId != chat.emojiStatusDocumentId) {
                            dispatch(Msg.EmojiStatus(chat.emojiStatusDocumentId))
                        }
                        if (current.photoCacheKey != chat.photoCacheKey) {
                            dispatch(Msg.PhotoCacheKey(chat.photoCacheKey))
                        }
                        chat.confirmedAccess?.let { access ->
                            accessRevision++
                            dispatch(Msg.Rights(access))
                        }
                        val stale = chat.lastMessageId > 0 && sourceLastMessageId > chat.lastMessageId
                        if (!stale && !(muteOverride && !chat.muteOverride)) {
                            rawMuted = chat.muted
                            muteOverride = chat.muteOverride
                            sourceLastMessageId = chat.lastMessageId
                        }
                        val shown = shownMuted()
                        if (current.muted != shown) dispatch(Msg.Membership(muted = shown))
                    }

                    is MtprotoUpdate.SavedGifsChanged -> {
                        memory.gifs.clear()
                        dispatch(Msg.SavedGifsLoaded(false))
                        loadSavedGifs()
                    }

                    is MtprotoUpdate.MessageReactions -> {
                        if (update.chatId == chatId) {
                            val current = state().messages.firstOrNull { it.id.id == update.messageId }
                            if (current?.reactionsJson != update.reactionsJson) {
                                dispatch(Msg.Reactions(update.messageId, update.reactionsJson))
                            }
                        }
                    }

                    is MtprotoUpdate.DiscussionInbox -> {
                        if (update.channelId == chatId && update.topMessageId ==
                            ForumIo.historyThreadId(
                                threadTopMsgId,
                            )
                        ) {
                            val confirmed = maxOf(state().readInboxMaxId, update.readMaxId)
                            dispatch(Msg.ReadInbox(confirmed))
                            dispatch(Msg.UnreadCount(state().messages.count { !it.outgoing && it.id.id > confirmed }))
                        }
                    }

                    is MtprotoUpdate.Ignored -> {
                        parseUpdateMessageId(update.kind)?.let { (randomId, messageId) ->
                            bindPendingId(randomId, messageId)
                            return@onEach
                        }
                        if (state().searchQuery.isBlank() &&
                            (update.kind == "difference_too_long" || update.kind == "channel_difference_too_long:${chatId.value}")
                        ) {
                            refresh()
                        }
                    }

                    else -> {
                        Unit
                    }
                }
            }.launchIn(scope)
        refresh()
        loadRecentReactions()
        warmPickerCatalogs()
    }

    internal var contactImportRevision = 0L

    override fun executeIntent(intent: DialogStore.Intent) {
        when (intent) {
            is DialogStore.Intent.TextTools -> {
                textTools.accept(intent.action)
            }

            DialogStore.Intent.Refresh -> {
                refresh()
            }

            DialogStore.Intent.RefreshPresence -> {
                loadChatProfile()
                if (state().inForumTopic) {
                    loadTopicHeader()
                } else if (ForumIo.showTopicList(state().isForum, threadTopMsgId)) {
                    loadTopics(reset = true)
                }
            }

            DialogStore.Intent.Leave -> {
                textTools.leave()
                resumeHistory = historyJob?.isActive == true
                historyGen += 1
                historyJob?.cancel()
                dispatch(Msg.HistoryRetrying(false))
                olderJob?.cancel()
                newerJob?.cancel()
                searchJob?.cancel()
                dispatch(Msg.Loading(false))
                olderRequestId++
                activeOlderRequestId = null
                newerRequestId++
                activeNewerRequestId = null
                dispatch(Msg.LoadingOlder(false))
                dispatch(Msg.LoadingNewer(false))
            }

            DialogStore.Intent.Resume -> {
                textTools.accept(org.monogram.feature.dialog.TextToolsAction.Initialize)
                if (resumeHistory && state().searchQuery.isBlank()) {
                    refresh()
                } else if (state().searchQuery.isNotBlank()) {
                    search(state().searchQuery)
                }
                resumeHistory = false
            }

            DialogStore.Intent.LoadOlder -> {
                loadOlder()
            }

            DialogStore.Intent.LoadNewer -> {
                loadNewer()
            }

            is DialogStore.Intent.OlderViewport -> {
                if (olderPageAdmission.sample(
                        intent.nearEdge,
                        historyGen,
                        serverHistoryBoundaryId,
                    ) && state().hasOlder && state().searchQuery.isBlank()
                ) {
                    loadOlder()
                }
            }

            is DialogStore.Intent.NewerViewport -> {
                val cursor = if (intent.nearEdge) newerHistoryOffset() else null
                if (newerPageAdmission.sample(intent.nearEdge, historyGen, cursor)) loadNewer()
            }

            is DialogStore.Intent.SetDraftFormatting -> {
                dispatch(Msg.DraftFormatting(intent.enabled && isPremium()))
                textTools.draftChanged()
                scheduleDraftPreview()
                persistComposerDraft()
            }

            is DialogStore.Intent.SetDraftEntities -> {
                dispatch(Msg.DraftEntities(intent.entities))
                textTools.draftChanged()
                dispatch(Msg.DraftFormatting(state().draftFormatting))
                scheduleDraftPreview()
                persistComposerDraft()
            }

            is DialogStore.Intent.DraftChanged -> {
                if (!state().accessKnown) return
                if (state().draft != intent.value) {
                    applyDraft(intent.value)
                    textTools.draftChanged()
                }
                publishTyping(intent.value.isNotBlank())
                scheduleComposerAt(intent.value)
                scheduleLinkPreview(intent.value)
            }

            DialogStore.Intent.FixLinkPreview -> {
                fixLinkPreview()
            }

            DialogStore.Intent.DismissLinkPreview -> {
                dismissLinkPreview()
            }

            DialogStore.Intent.RestoreLinkPreview -> {
                restoreLinkPreview()
            }

            is DialogStore.Intent.SelectLinkPreview -> {
                selectLinkPreview(intent.url)
            }

            is DialogStore.Intent.AttachPhoto -> {
                dispatch(
                    Msg.PendingAttach(
                        listOf(
                            UploadItem(
                                path = intent.path,
                                kind = "photo",
                                fileName = java.io.File(intent.path).name,
                            ),
                        ),
                    ),
                )
            }

            is DialogStore.Intent.AttachMedia -> {
                dispatch(
                    Msg.PendingAttach(intent.items.take(10)),
                )
            }

            is DialogStore.Intent.AppendMedia -> {
                dispatch(
                    Msg.PendingAttach(
                        (state().pendingAttach + intent.items)
                            .distinctBy(UploadItem::path)
                            .take(10),
                    ),
                )
            }

            DialogStore.Intent.ClearAttach -> {
                dispatch(Msg.PendingAttach(emptyList()))
            }

            is DialogStore.Intent.ReplyTo -> {
                dispatch(Msg.Editing(null))
                dispatch(Msg.ReplyTo(intent.message, focusComposer = intent.focusComposer))
                persistComposerDraft()
            }

            DialogStore.Intent.ClearReply -> {
                setComposerReply(null)
            }

            DialogStore.Intent.DiscardDraft -> {
                discardComposerDraft()
            }

            DialogStore.Intent.RetryDraftSync -> {
                warmup?.draftSync?.requestRetry()
            }

            is DialogStore.Intent.Edit -> {
                val checklist = intent.message.checklist
                val item =
                    intent.itemId?.let { id -> checklist?.items?.singleOrNull { it.id == id } }
                if (intent.itemId != null && item == null) return
                if (checklist != null &&
                    (
                        !state().canCreateChecklist || !intent.message.outgoing || intent.message.pending || intent.message.id.id <= 0 ||
                            intent.message.id.chatId != chatId ||
                            intent.message.id.id in state().checklistMutations
                    )
                ) {
                    return
                }
                dispatch(Msg.ReplyTo(null))
                dispatch(Msg.PendingAttach(emptyList()))
                dispatch(Msg.Editing(intent.message, intent.itemId))
                applyDraft(item?.text ?: checklist?.title ?: intent.message.text.orEmpty())
                dispatch(Msg.DraftFormatting(false))
                dispatch(
                    Msg.DraftEntities(
                        item?.entities ?: checklist?.entities ?: intent.message.entities,
                    ),
                )
                scheduleDraftPreview()
            }

            is DialogStore.Intent.ReplaceAttachment -> {
                replaceAttachment(intent)
            }

            DialogStore.Intent.CancelEdit -> {
                finishComposerEdit()
            }

            is DialogStore.Intent.Delete -> {
                delete(intent.messageId, intent.revoke)
            }

            is DialogStore.Intent.ForwardPick -> {
                openForward(intent.message)
            }

            DialogStore.Intent.ClearForward -> {
                dispatch(Msg.ForwardMessage(null))
                dispatch(Msg.ForwardQuery(""))
            }

            is DialogStore.Intent.ForwardQuery -> {
                dispatch(Msg.ForwardQuery(intent.value))
            }

            is DialogStore.Intent.ForwardTo -> {
                forwardTo(intent.chatId)
            }

            DialogStore.Intent.ClearForwardHint -> {
                dispatch(Msg.ForwardHint(null))
            }

            is DialogStore.Intent.LoadContactImport -> {
                loadContactImport(intent.spec)
            }

            is DialogStore.Intent.ImportContact -> {
                importContact(intent.spec, intent.retry)
            }

            is DialogStore.Intent.SendContact -> {
                queueContactSend(intent.spec, intent.options)
            }

            is DialogStore.Intent.SendChecklist -> {
                queueChecklistSend(intent.spec, intent.options)
            }

            is DialogStore.Intent.SendPoll -> {
                queuePollSend(intent.spec, intent.options)
            }

            is DialogStore.Intent.SendWithOptions -> {
                if (snapshot().pendingAttach.isEmpty()) {
                    queueTextSend(
                        intent.text,
                        intent.options,
                    )
                } else {
                    queueMediaSend(intent.text, intent.options)
                }
            }

            is DialogStore.Intent.RetryMediaSend -> {
                work
                    .launch {
                        warmup?.retryOutgoingMediaSend(
                            intent.batchId,
                        )
                    }.let { Unit }
            }

            is DialogStore.Intent.RetryTextSend -> {
                work
                    .launch {
                        warmup?.retryOutgoingTextSend(
                            intent.randomId,
                        )
                    }.let { Unit }
            }

            is DialogStore.Intent.Send -> {
                // Plain media sends use the durable outbox too, so a transient
                // failure or process death cannot strand a pending bubble.
                if (snapshot().pendingAttach.isNotEmpty() && canQueueMediaSend()) {
                    queueMediaSend(intent.text, MessageSendOptions())
                } else {
                    send(intent.text)
                }
            }

            DialogStore.Intent.RetryFailed -> {
                retryFailed()
            }

            is DialogStore.Intent.Search -> {
                search(intent.query)
            }

            is DialogStore.Intent.JumpToDate -> {
                jump(intent.epochSeconds)
            }

            DialogStore.Intent.ClearSearch -> {
                dispatch(Msg.SearchQuery(""))
                refresh()
            }

            is DialogStore.Intent.SaveScroll -> {
                scope.launch {
                    warmup?.setDialogScroll(chatId, intent.messageId)
                }
            }

            DialogStore.Intent.NextPinned -> {
                nextPinned()
            }

            DialogStore.Intent.OpenPinnedList -> {
                dispatch(Msg.PinnedListOpen(true))
            }

            DialogStore.Intent.ClosePinnedList -> {
                dispatch(Msg.PinnedListOpen(false))
            }

            is DialogStore.Intent.JumpToPinned -> {
                jumpToPinned(intent.messageId)
            }

            is DialogStore.Intent.JumpToMessage -> {
                jumpToMessage(intent.messageId)
            }

            DialogStore.Intent.JumpMention -> {
                jumpMention()
            }

            DialogStore.Intent.JumpUnreadReaction -> {
                jumpUnreadReaction()
            }

            DialogStore.Intent.JumpUnread -> {
                val current = state()
                val index =
                    unreadDividerIndex(
                        current.messages,
                        current.unreadCount,
                        current.readInboxMaxId,
                        current.hasNewer,
                    )
                val id =
                    index?.let {
                        current.messages
                            .getOrNull(it)
                            ?.id
                            ?.id
                    }
                if (id != null) dispatch(Msg.Anchor(id, atTop = true))
            }

            DialogStore.Intent.JumpLatest -> {
                val searching = state().searchQuery.isNotBlank()
                if (searching) {
                    searchJob?.cancel()
                    dispatch(Msg.SearchQuery(""))
                    dispatch(Msg.Searching(false))
                }
                if (state().hasNewer || searching) {
                    refresh()
                } else {
                    val newest = state().messages.maxByOrNull { it.id.id } ?: return
                    dispatch(Msg.Anchor(newest.id.id))
                }
                markRead()
            }

            DialogStore.Intent.MarkRead -> {
                markRead()
            }

            is DialogStore.Intent.ReadReceipts -> {
                readReceiptsEnabled = intent.enabled
            }

            is DialogStore.Intent.VisibleRead -> {
                visibleRead(intent.messageId, intent.atLiveEdge)
            }

            is DialogStore.Intent.VisibleWindow -> {
                textTools.accept(
                    org.monogram.feature.dialog.TextToolsAction
                        .Visible(intent.messageIds),
                )
                consumeVisibleUnread(intent.messageIds)
            }

            DialogStore.Intent.ToggleGifPicker -> {
                openEmojiTab(ComposerPanels.TAB_GIFS)
            }

            DialogStore.Intent.ToggleAttachSheet -> {
                val open = state().composerPanel != ComposerPanels.ATTACH
                dispatch(Msg.ComposerPanel(if (open) ComposerPanels.ATTACH else null))
                dispatch(Msg.GifPicker(false))
            }

            DialogStore.Intent.CloseAttachSheet -> {
                if (state().composerPanel == ComposerPanels.ATTACH) {
                    dispatch(Msg.ComposerPanel(null))
                }
                dispatch(Msg.GifPicker(false))
            }

            DialogStore.Intent.ToggleEmojiPanel -> {
                if (state().composerPanel == ComposerPanels.EMOJI) {
                    dispatch(Msg.ComposerPanel(null))
                } else {
                    openEmojiTab(state().emojiTab.ifBlank { ComposerPanels.TAB_EMOJI })
                }
            }

            is DialogStore.Intent.SetEmojiTab -> {
                openEmojiTab(intent.tab)
            }

            DialogStore.Intent.ReloadPickerContent -> {
                loadSavedGifs()
                loadStickerCatalog(emoji = false)
            }

            is DialogStore.Intent.InsertEmoji -> {
                if (intent.glyph.isNotEmpty()) {
                    applyDraft(state().draft + intent.glyph)
                }
            }

            is DialogStore.Intent.SendUpload -> {
                sendUpload(
                    path = intent.path,
                    kind = intent.kind,
                    fileName = intent.fileName,
                    mimeType = intent.mimeType,
                    duration = intent.duration,
                    width = intent.width,
                    height = intent.height,
                )
            }

            is DialogStore.Intent.SendAlbum -> {
                sendAlbum(intent.items)
            }

            is DialogStore.Intent.OpenStickerPack -> {
                loadStickerPack(
                    intent.setId,
                    intent.accessHash,
                )
            }

            DialogStore.Intent.LoadSavedGifs -> {
                loadSavedGifs()
            }

            is DialogStore.Intent.LoadReadReceipts -> {
                loadReadReceipts(intent.messageId)
            }

            is DialogStore.Intent.LoadReactionUsers -> {
                loadReactionUsers(intent.messageId)
            }

            is DialogStore.Intent.LoadPollVoters -> {
                loadPollVoters(intent.messageId)
            }

            is DialogStore.Intent.SendSavedGif -> {
                sendSavedGif(intent.documentId)
            }

            is DialogStore.Intent.SendSticker -> {
                sendSticker(intent.pack, intent.documentId)
            }

            is DialogStore.Intent.React -> {
                scope.launch {
                    val current = state().messages.firstOrNull { it.id.id == intent.messageId }
                    val json =
                        org.monogram.core.models.toggleChosenReaction(
                            current?.reactionsJson,
                            intent.emoticon,
                            intent.documentId,
                        )
                    if (current?.reactionsJson != json) {
                        dispatch(Msg.Reactions(intent.messageId, json))
                    }
                    when (
                        val result =
                            client.sendReaction(
                                chatId,
                                intent.messageId,
                                intent.emoticon,
                                intent.documentId,
                            )
                    ) {
                        is Outcome.Ok -> {
                            Unit
                        }

                        is Outcome.Err -> {
                            current?.reactionsJson?.let {
                                dispatch(Msg.Reactions(intent.messageId, it))
                            }
                            handleError(result.telegramError, false)
                        }
                    }
                }
            }

            is DialogStore.Intent.OpenComments -> {
                scope.launch {
                    when (val result = client.getDiscussionMessage(chatId, intent.message.id.id)) {
                        is Outcome.Ok -> {
                            dispatch(
                                Msg.PendingChat(result.value.chatId, result.value.messageId),
                            )
                        }

                        is Outcome.Err -> {
                            handleError(result.telegramError, false)
                        }
                    }
                }
            }

            DialogStore.Intent.ClearPendingChat -> {
                dispatch(Msg.PendingChat(null, null))
            }

            DialogStore.Intent.LoadMoreTopics -> {
                loadMoreTopics()
            }

            is DialogStore.Intent.ToggleTopicHidden -> {
                toggleTopicHidden(
                    intent.topicId,
                    intent.hidden,
                )
            }

            is DialogStore.Intent.SendInlineResult -> {
                sendInlineResult(intent.resultId)
            }

            DialogStore.Intent.LoadMoreInlineResults -> {
                loadMoreInlineResults()
            }

            DialogStore.Intent.RetryInlineResults -> {
                retryInlineResults()
            }

            is DialogStore.Intent.SelectMention -> {
                selectMention(intent.candidate)
            }

            DialogStore.Intent.LoadMoreMentions -> {
                loadMoreMentions()
            }

            is DialogStore.Intent.RemoveChecklistItem -> {
                removeChecklistItem(
                    intent.message,
                    intent.itemId,
                )
            }

            is DialogStore.Intent.ToggleChecklist -> {
                toggleChecklist(
                    intent.messageId,
                    intent.itemId,
                )
            }

            is DialogStore.Intent.ClosePoll -> {
                closePoll(intent.messageId)
            }

            is DialogStore.Intent.VotePoll -> {
                votePoll(intent.messageId, intent.options)
            }

            is DialogStore.Intent.AppendChecklistItems -> {
                appendChecklistItems(
                    intent.messageId,
                    intent.firstId,
                    intent.titles,
                )
            }

            is DialogStore.Intent.SendLocation -> {
                sendLocation(
                    intent.latitude,
                    intent.longitude,
                    intent.livePeriodSeconds,
                )
            }

            is DialogStore.Intent.BotButton -> {
                pressBotButton(
                    intent.messageId,
                    intent.button,
                    intent.fromKeyboard,
                )
            }

            DialogStore.Intent.ClearBotNotice -> {
                dispatch(Msg.BotNotice(null))
            }

            DialogStore.Intent.DismissBotAlert -> {
                dispatch(Msg.BotNotice(null))
            }

            DialogStore.Intent.ClearBotUrl -> {
                dispatch(Msg.BotUrl(null))
            }

            DialogStore.Intent.ClearCopyText -> {
                dispatch(Msg.CopyText(null))
            }

            DialogStore.Intent.ReadOnlyBar -> {
                readOnlyBar()
            }
        }
    }

    private suspend fun <T> retryHistoryRead(gen: Int, request: suspend () -> Outcome<T>): Outcome<T> =
        retryDialogRead(
            onRetrying = { if (historyGen == gen) dispatch(Msg.HistoryRetrying(it)) },
            request = request,
        )

    private fun handleHistoryFailure(gen: Int, error: TelegramError) {
        if (historyGen == gen) dispatch(Msg.HistoryError(error))
    }

    internal fun refresh() {
        val opening = historyGen == 0
        historyGen += 1
        val gen = historyGen
        // Refresh invalidates in-flight pagination just like a jump. Clear both owner
        // tokens and gates so stale completions cannot strand the next page request.
        olderRequestId++
        activeOlderRequestId = null
        newerRequestId++
        activeNewerRequestId = null
        dispatch(Msg.LoadingOlder(false))
        dispatch(Msg.LoadingNewer(false))
        val hasMemory = state().messages.isNotEmpty()
        dispatch(Msg.Error(null))
        dispatch(Msg.HistoryError(null))
        dispatch(Msg.HistoryRetrying(false))
        historyJob?.cancel()
        historyJob =
            scope.launch {
                val cachedChat =
                    warmup?.let { cache ->
                        if (cache.usesIoDispatcher) {
                            withContext(Dispatchers.IO) { cache.chat(chatId) }
                        } else {
                            cache.chat(chatId)
                        }
                    }
                val isChannel = cachedChat?.isChannel == true || state().isChannel
                val isGroup = cachedChat?.isGroup == true || state().isGroup
                val forum = !confirmedNonForum && probesTopics(cachedChat)
                val chatTitle = cachedChat?.title
                val unread = cachedChat?.unreadCount ?: 0
                // Unread work outranks the remembered position: opening a dialog with unread
                // messages must land on the first unread one, like Telegram does.
                anchorToUnread =
                    unread > 0 && threadTopMsgId <= 0 && pendingJump <= 0 && state().anchorMessageId == null
                val isSelfPeer = sessionStore?.readAuthorizedUserId() == chatId
                peerIsGroup = isGroup
                peerIsChannel = isChannel
                if (notifyDefaults == null) loadDialogNotifyDefaults()
                val rights = if (accessRevision == 0) cachedChat?.confirmedAccess else null
                cachedChat?.let { chat ->
                    rawMuted = chat.muted
                    muteOverride = chat.muteOverride
                    sourceLastMessageId = chat.lastMessageId
                }
                val anchorId =
                    if (state().anchorMessageId == null && threadTopMsgId <= 0 && unread <= 0) {
                        cachedChat?.dialogScrollMessageId
                    } else {
                        null
                    }
                dispatch(
                    Msg.CachedChatMeta(
                        title = chatTitle?.takeIf { it.isNotBlank() && threadTopMsgId <= 0 },
                        isSelf = isSelfPeer,
                        isGroup = isGroup,
                        isChannel = isChannel,
                        isBot = cachedChat?.isBot,
                        isForum = forum,
                        rights = rights,
                        muted = if (cachedChat != null) shownMuted() else null,
                        unreadCount = cachedChat?.unreadCount,
                        readInboxMaxId = cachedChat?.readInboxMaxId,
                        readOutboxMaxId = cachedChat?.readOutboxMaxId,
                        peerStatus = cachedChat?.peerStatus,
                        peerStatusAt = cachedChat?.peerStatusAt,
                        emojiStatusDocumentId = cachedChat?.emojiStatusDocumentId,
                        photoCacheKey = cachedChat?.photoCacheKey,
                        anchorMessageId = anchorId,
                    ),
                )
                cachedChat?.let {
                    applyUnreadCountersFromChat(
                        it.unreadMentionsCount,
                        it.unreadReactionsCount,
                    )
                }
                val appliedProfile = appliedProfileRequest
                launch hydrateProfile@{
                    val cachedProfile =
                        try {
                            sessionStore?.readProfile(chatId.value)
                        } catch (error: CancellationException) {
                            throw error
                        } catch (_: Exception) {
                            AppLog.warn("dialog", "cached peer profile unavailable")
                            null
                        } ?: return@hydrateProfile
                    ensureActive()
                    if (gen != historyGen || appliedProfile != appliedProfileRequest) return@hydrateProfile
                    if (cachedProfile.isBot) dispatch(Msg.IsBot(true))
                    if (cachedProfile.blockedByMe) {
                        dispatch(Msg.Membership(blockedByMe = true))
                    }
                    if (cachedProfile.membersCount != null || cachedProfile.onlineCount != null) {
                        dispatch(
                            Msg.ChatProfile(
                                members = cachedProfile.membersCount,
                                online = cachedProfile.onlineCount,
                            ),
                        )
                    }
                }
                if (state().anchorMessageId == null && threadTopMsgId <= 0 && unread <= 0) {
                    // Handled above in Msg.CachedChatMeta.
                }
                if (ForumIo.showTopicList(forum, threadTopMsgId)) {
                    loadTopics(reset = true, gen = gen)
                    loadChatProfile()
                    return@launch
                }
                // Comment threads reuse getReplies, not forum topics.
                // https://core.telegram.org/api/discussion
                if (threadTopMsgId > 0 && forum) {
                    loadTopicHeader()
                }
                val historyTop = ForumIo.historyThreadId(threadTopMsgId)
                if (historyTop > 0) {
                    val savedRead =
                        warmup?.let { cache ->
                            if (cache.usesIoDispatcher) {
                                withContext(Dispatchers.IO) {
                                    cache.discussionReadMax(
                                        chatId,
                                        historyTop,
                                    )
                                }
                            } else {
                                cache.discussionReadMax(chatId, historyTop)
                            }
                        } ?: 0
                    dispatch(Msg.ReadInbox(maxOf(state().readInboxMaxId, savedRead)))
                    val initial = warmup?.initialHistory(chatId, HISTORY_CACHE_LIMIT, HISTORY_FIRST_LIMIT)
                    if (gen != historyGen) return@launch
                    val cachedThread =
                        filterThreadMessages(
                            initial?.first.orEmpty(),
                            threadTopMsgId,
                            forum,
                        ).let(::contiguousHistoryFromNewest)
                    if (cachedThread.isNotEmpty()) {
                        publishPaintedHistory(
                            cachedThread,
                            fromCache = true,
                            liveEdge = true,
                            generation = gen,
                        )
                        if (gen != historyGen) return@launch
                        dispatch(Msg.Loading(false))
                        resolveSendersLater(state().messages)
                    } else if (!hasMemory) {
                        dispatch(Msg.Loading(true))
                    }
                    AppLog.api("dialog", "getReplies start chat=${chatId.value} top=$historyTop")
                    when (
                        val result =
                            retryHistoryRead(gen) {
                                client.getReplies(chatId, historyTop, HISTORY_FIRST_LIMIT)
                            }
                    ) {
                        is Outcome.Ok -> {
                            if (gen != historyGen) return@launch
                            serverHistoryBoundaryId = result.value.minOfOrNull { it.id.id }
                            publishPaintedHistory(
                                result.value,
                                fromCache = false,
                                liveEdge = true,
                                generation = gen,
                            )
                            if (gen != historyGen) return@launch
                            resolveSendersLater(state().messages)
                            dispatch(
                                Msg.HasOlder(
                                    historyHasMore(
                                        result.value.size,
                                        HISTORY_FIRST_LIMIT,
                                    ) || cachedOlderTail.isNotEmpty(),
                                ),
                            )
                            val persist =
                                suspend {
                                    warmup?.upsertMessages(result.value)
                                    sessionStore?.upsertPeerMins(result.value)
                                }
                            if (warmup?.usesIoDispatcher == true) {
                                withContext(Dispatchers.IO) { persist() }
                            } else {
                                persist()
                            }
                        }

                        is Outcome.Err -> {
                            handleHistoryFailure(gen, result.telegramError)
                        }
                    }
                    if (gen != historyGen) return@launch
                    dispatch(Msg.Loading(false))
                    loadChatProfile()
                    return@launch
                }
                val remembered = warmup?.recentHistory?.peek(chatId.value).orEmpty()
                if (remembered.isNotEmpty()) {
                    publishPaintedHistory(
                        remembered,
                        fromCache = true,
                        liveEdge = true,
                        generation = gen,
                    )
                    if (gen != historyGen) return@launch
                    dispatch(Msg.Loading(false))
                }
                val initial = warmup?.initialHistory(chatId, HISTORY_CACHE_LIMIT, HISTORY_FIRST_LIMIT)
                val persisted = initial?.first.orEmpty()
                if (gen != historyGen) return@launch
                val cached =
                    persisted
                        .ifEmpty { remembered }
                        .replaceComposedDialogSeed(cachedChat)
                        .let(::contiguousHistoryFromNewest)
                val lastId = cachedChat?.lastMessageId ?: 0
                val newestCachedId = cached.maxOfOrNull { it.id.id } ?: 0
                if (cached.isNotEmpty()) {
                    AppLog.api(
                        "dialog",
                        "cache hit chat=${chatId.value} count=${cached.size} lastId=$lastId",
                    )
                    publishPaintedHistory(
                        cached,
                        fromCache = true,
                        liveEdge = true,
                        generation = gen,
                    )
                    if (gen != historyGen) return@launch
                    dispatch(Msg.Loading(false))
                    resolveSendersLater(state().messages)
                } else if (!hasMemory) {
                    dispatch(Msg.Loading(true))
                }
                val metadataJob = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                    try {
                        hydratePinned(gen)
                        hydrateSenderTags(gen)
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Exception) {
                        AppLog.warn("dialog", "cached metadata unavailable")
                    }
                }
                val slice = initial?.second
                if (gen != historyGen) return@launch
                if (slice != null && slice.rows.isNotEmpty() && cached.isEmpty()) {
                    publishPaintedHistory(
                        slice.rows,
                        fromCache = true,
                        liveEdge = true,
                        generation = gen,
                    )
                }
                val sliceNewestId = slice?.rows?.maxOfOrNull { it.id.id } ?: newestCachedId
                val coveredLatest =
                    slice != null && slice.covered && slice.confirmedEnd && slice.rows.isNotEmpty() &&
                        (lastId <= 0 || sliceNewestId >= lastId)
                if (coveredLatest) {
                    serverHistoryBoundaryId = slice.rows.minOf { it.id.id }
                    dispatch(Msg.HasOlder(!slice.confirmedStart))
                    dispatch(Msg.Loading(false))
                    metadataJob.join()
                    loadPinned()
                    loadChatProfile()
                    completeInitialHistoryNavigation()
                    return@launch
                }
                AppLog.api(
                    "dialog",
                    "getHistory start chat=${chatId.value} lastId=$lastId newest=$newestCachedId",
                )
                val readBoundary = state().readInboxMaxId
                val seekUnreadDirectly =
                    anchorToUnread &&
                        readBoundary > 0 &&
                        (
                            unread >= HISTORY_FIRST_LIMIT ||
                                (lastId > readBoundary && lastId - readBoundary >= HISTORY_FIRST_LIMIT)
                            )
                val historyAt = PerfLog.nowMs()
                PerfLog.event("history", "phase=start")
                if (seekUnreadDirectly) {
                    unreadAroundGeneration = gen
                    when (
                        val result =
                            retryHistoryRead(gen) {
                                topicOrHistoryPage(
                                    limit = HISTORY_FIRST_LIMIT,
                                    offsetId = readBoundary,
                                    addOffset = -UNREAD_SEEK_NEWER,
                                )
                            }
                    ) {
                        is Outcome.Ok -> {
                            val rows = result.value
                            PerfLog.event(
                                "history",
                                "phase=page elapsed_ms=${PerfLog.nowMs() - historyAt} result=ok count=${rows.size}",
                            )
                            if (gen != historyGen) return@launch
                            val oldest = rows.minOfOrNull { it.id.id }
                            val newest = rows.maxOfOrNull { it.id.id }
                            val atLiveEdge = lastId > 0 && newest != null && newest >= lastId
                            cachedOlderTail = emptyList()
                            serverHistoryBoundaryId = oldest
                            newerHistoryCursor = null
                            activeNewerRequestId = null
                            publishPaintedHistory(
                                rows,
                                fromCache = false,
                                liveEdge = atLiveEdge,
                                generation = gen,
                            )
                            if (gen != historyGen) return@launch
                            dispatch(
                                Msg.HasOlder(
                                    oldest != null &&
                                        !org.monogram.feature.dialog.atHistoryOldest(oldest),
                                ),
                            )
                            val visible =
                                filterThreadMessages(
                                    visibleMessages(rows),
                                    threadTopMsgId,
                                    state().isForum,
                                )
                            val anchor =
                                unreadAnchorId(
                                    messages = visible.sortedByDescending { it.id.id },
                                    unreadCount = state().unreadCount,
                                    readInboxMaxId = readBoundary,
                                    hasOlder =
                                        oldest != null &&
                                            !org.monogram.feature.dialog.atHistoryOldest(oldest),
                                    hasNewer = !atLiveEdge,
                                )
                            if (anchor != null) {
                                rememberUnreadAnchor(anchor)
                                dispatch(Msg.Anchor(anchor, atTop = true))
                            }
                            val persist =
                                suspend {
                                    warmup?.upsertMessages(rows)
                                    sessionStore?.upsertPeerMins(rows)
                                }
                            if (warmup?.usesIoDispatcher == true) {
                                withContext(Dispatchers.IO) { persist() }
                            } else {
                                persist()
                            }
                            resolveSendersLater(state().messages)
                        }

                        is Outcome.Err -> {
                            PerfLog.event(
                                "history",
                                "phase=page elapsed_ms=${PerfLog.nowMs() - historyAt} result=err",
                            )
                            handleHistoryFailure(gen, result.telegramError)
                        }
                    }
                } else {
                    var reusePrepared = opening && threadTopMsgId == 0 && pendingJump <= 0
                    val result = retryHistoryRead(gen) {
                        val page = olderHistoryPage(HISTORY_FIRST_LIMIT, offsetId = 0, reusePrepared = reusePrepared)
                        reusePrepared = false
                        page
                    }
                    when (result) {
                        is Outcome.Ok -> {
                            val (messages, rawCount, next) = result.value
                            PerfLog.event(
                                "history",
                                "phase=page elapsed_ms=${PerfLog.nowMs() - historyAt} result=ok count=${messages.size}",
                            )
                            if (gen != historyGen) return@launch
                            val vanished =
                                cached.map { it.id.id }.toSet() - messages.map { it.id.id }.toSet()
                            AppLog.api(
                                "dialog",
                                "network chat=${chatId.value} count=${messages.size} " + "vanished=${vanished.size}" +
                                    if (vanished.isEmpty()) {
                                        ""
                                    } else {
                                        " ids=${vanished.take(12).joinToString(",")}"
                                    },
                            )
                            serverHistoryBoundaryId = next
                            publishPaintedHistory(
                                messages,
                                fromCache = false,
                                liveEdge = true,
                                generation = gen,
                            )
                            if (gen != historyGen) return@launch
                            dispatch(
                                Msg.HasOlder(
                                    (
                                        next != null &&
                                            historyHasMore(
                                                rawCount,
                                                HISTORY_FIRST_LIMIT,
                                            )
                                    ) || cached.size > rawCount || cachedOlderTail.isNotEmpty(),
                                ),
                            )
                            val persist =
                                suspend {
                                    warmup?.upsertMessages(messages)
                                    warmup?.pruneMissingLatest(chatId, messages)
                                    sessionStore?.upsertPeerMins(messages)
                                }
                            if (warmup?.usesIoDispatcher == true) {
                                withContext(Dispatchers.IO) { persist() }
                            } else {
                                persist()
                            }
                            if (gen == historyGen && threadTopMsgId == 0) {
                                warmup?.recentHistory?.remember(chatId.value, state().messages)
                            }
                            resolveSendersLater(state().messages)
                        }

                        is Outcome.Err -> {
                            PerfLog.event(
                                "history",
                                "phase=page elapsed_ms=${PerfLog.nowMs() - historyAt} result=err",
                            )
                            handleHistoryFailure(gen, result.telegramError)
                        }
                    }
                }
                if (gen != historyGen) return@launch
                dispatch(Msg.Loading(false))
                loadPinned()
                loadChatProfile()
                completeInitialHistoryNavigation()
            }
    }

    private fun completeInitialHistoryNavigation() {
        val jump = pendingJump
        if (jump > 0) {
            pendingJump = 0
            jumpToMessageId(jump)
        } else {
            continueUnreadPaging()
        }
    }

    internal fun rememberPinned() {
        val current = state()
        val evicted = memory.pins.put(chatId.value, current.pinnedMessages, current.pinnedIndex)
        val ids = current.pinnedMessages.map { it.id.id }
        scope.launch {
            forgetEvictedDialogMeta(sessionStore, evicted, ::pinnedMetaKey)
            sessionStore?.writeMeta(pinnedMetaKey(chatId.value), ids.joinToString(","))
            if (current.pinnedMessages.isNotEmpty()) {
                warmup?.upsertMessages(current.pinnedMessages)
            }
        }
    }

    internal fun loadChatProfile() {
        val request = ++profileRequest
        val revision = accessRevision
        scope.launch {
            val previousAccess = warmup?.chat(chatId)?.confirmedAccess
            when (val result = client.getProfileInBackground(chatId)) {
                is Outcome.Ok -> {
                    if (request != profileRequest || result.value.id != chatId) return@launch
                    appliedProfileRequest = request
                    val profile = result.value
                    dispatch(Msg.IsBot(profile.isBot))
                    val keepTopicTitle =
                        state().inForumTopic || ForumIo.historyThreadId(threadTopMsgId) > 0 ||
                            threadTopMsgId == org.monogram.core.models.GENERAL_FORUM_TOPIC_ID
                    if (!keepTopicTitle) {
                        val title = preferredPeerTitle(profile.title, state().title, chatId.value)
                        if (!isPlaceholderPeerTitle(
                                title,
                                chatId.value,
                            ) && state().title != title
                        ) {
                            dispatch(Msg.Title(title))
                        }
                    }
                    when (profile.kind) {
                        "channel" -> {
                            peerIsChannel = true
                            peerIsGroup = false
                            dispatch(Msg.IsChannel(true))
                            dispatch(Msg.IsGroup(false))
                        }

                        "group", "chat" -> {
                            peerIsGroup = true
                            peerIsChannel = false
                            dispatch(Msg.IsGroup(true))
                            dispatch(Msg.IsChannel(false))
                        }

                        else -> {
                            Unit
                        }
                    }
                    val shown = shownMuted()
                    if (state().muted != shown) dispatch(Msg.Membership(muted = shown))
                    dispatch(
                        Msg.ChatProfile(
                            members = profile.membersCount,
                            online = profile.onlineCount,
                            authoritative = true,
                        ),
                    )
                    dispatch(Msg.EmojiStatus(profile.emojiStatusDocumentId))
                    if (profile.avatarCacheKey != null) {
                        dispatch(Msg.PhotoCacheKey(profile.avatarCacheKey))
                    }
                    if (!state().isGroup && !state().isChannel) {
                        dispatch(Msg.PeerStatus(profile.status, profile.statusAt))
                        dispatch(Msg.Membership(blockedByMe = profile.blockedByMe))
                    }
                    val access = profile.chatAccess?.takeIf { accessRevision == revision }
                    access?.let {
                        accessRevision++
                        dispatch(Msg.Rights(it))
                    }
                    warmup?.applyProfileToChat(profile.copy(chatAccess = access), previousAccess)
                    sessionStore?.upsertProfile(profile)
                    if (state().isGroup) loadAdminTags()
                }

                is Outcome.Err -> {
                    Unit
                }
            }
        }
    }

    internal fun loadAdminTags() {
        if (!state().isGroup) return
        scope.launch {
            when (val result = client.getGroupAdminTags(chatId)) {
                is Outcome.Ok -> {
                    val tags = mergeSenderTags(result.value, state().senders)
                    dispatch(Msg.SenderTags(tags))
                    val evicted = memory.tags.put(chatId.value, tags)
                    forgetEvictedDialogMeta(sessionStore, evicted, ::tagsMetaKey)
                    sessionStore?.writeMeta(tagsMetaKey(chatId.value), encodeSenderTags(tags))
                }

                is Outcome.Err -> {
                    Unit
                }
            }
        }
    }

    internal fun loadRecentReactions() {
        if (memory.cacheAccountGlobals && memory.recentReactions != null) {
            if (state().recentReactions.isEmpty()) {
                dispatch(Msg.RecentReactions(memory.recentReactions.orEmpty()))
            }
            return
        }
        scope.launch {
            when (val result = client.getRecentReactions()) {
                is Outcome.Ok -> {
                    if (memory.cacheAccountGlobals) memory.recentReactions = result.value
                    dispatch(Msg.RecentReactions(result.value))
                }
                is Outcome.Err -> Unit
            }
        }
    }

    private fun shownMuted(): Boolean {
        val defaults = notifyDefaults ?: return rawMuted
        return defaults.mutes(
            Chat(
                id = chatId,
                title = state().title,
                isChannel = peerIsChannel,
                isGroup = peerIsGroup,
                muted = rawMuted,
                muteOverride = muteOverride,
            ),
        )
    }

    private fun loadDialogNotifyDefaults() {
        scope.launch {
            val (users, chats, broadcasts) =
                coroutineScope {
                    val users = async { (client.getNotifySettings("users") as? Outcome.Ok)?.value }
                    val chats = async { (client.getNotifySettings("chats") as? Outcome.Ok)?.value }
                    val broadcasts = async { (client.getNotifySettings("broadcasts") as? Outcome.Ok)?.value }
                    Triple(users.await(), chats.await(), broadcasts.await())
                }
            val loaded =
                NotifyDefaults(
                    users = users ?: return@launch,
                    chats = chats ?: return@launch,
                    broadcasts = broadcasts ?: return@launch,
                )
            notifyDefaults = loaded
            if (memory.cacheAccountGlobals) memory.notifyDefaults = loaded
            val shown = shownMuted()
            if (state().muted != shown) dispatch(Msg.Membership(muted = shown))
        }
    }

    private fun applyPeerNotify(
        muteUntil: Int,
        specified: Boolean,
    ) {
        if (!specified) {
            if (muteOverride) return
            val shown = shownMuted()
            if (state().muted != shown) dispatch(Msg.Membership(muted = shown))
            scope.launch {
                rememberMute(shown, isOverride = false)
            }
            return
        }
        val now = (System.currentTimeMillis() / 1000L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val muted = NotifySettings(muteUntil = muteUntil).isMuted(now)
        rawMuted = muted
        muteOverride = true
        dispatch(Msg.Membership(muted = muted))
        scope.launch {
            rememberMute(muted, isOverride = true)
        }
    }

    internal fun readOnlyBar() {
        val current = state()
        when (
            readOnlyBarAction(
                isChannel = current.isChannel,
                isGroup = current.isGroup,
                left = current.left,
                muted = current.muted,
                blockedByMe = current.blockedByMe,
                accessKnown = current.accessKnown,
                canView = current.canView,
                canSendPlain = current.canSendPlain,
                canSendPhotos = current.canSendPhotos,
                canSendStructured = current.canSendPolls,
            )
        ) {
            ReadOnlyBarAction.Join -> joinChat()
            ReadOnlyBarAction.Unblock -> unblockUser()
            ReadOnlyBarAction.Mute -> setDialogMuted(true)
            ReadOnlyBarAction.Unmute -> setDialogMuted(false)
            ReadOnlyBarAction.Restricted -> Unit
        }
    }

    private fun setDialogMuted(muted: Boolean) {
        scope.launch {
            val until = if (muted) Int.MAX_VALUE else 0
            when (
                val result =
                    client.updateNotifySettings(
                        peerKind = "peer",
                        settings = NotifySettings(muteUntil = until),
                        chatId = chatId,
                    )
            ) {
                is Outcome.Ok -> {
                    rawMuted = muted
                    muteOverride = true
                    dispatch(Msg.Membership(muted = muted))
                    rememberMute(muted, isOverride = true)
                }

                is Outcome.Err -> {
                    dispatch(Msg.Error(result.telegramError))
                }
            }
        }
    }

    private fun joinChat() {
        scope.launch {
            when (val result = client.joinChat(chatId)) {
                is Outcome.Ok -> {
                    if (!result.value.joined) return@launch
                    accessRevision++
                    dispatch(
                        Msg.Membership(
                            left = false,
                            canSendPlain = result.value.canSendPlain,
                            canSendPhotos = result.value.canSendPhotos,
                            canSendPolls = result.value.canSendPolls,
                        ),
                    )
                    rememberChat {
                        it.copy(
                            left = false,
                            canSendPlain = result.value.canSendPlain,
                            canSendPhotos = result.value.canSendPhotos,
                            canSendPolls = result.value.canSendPolls,
                        )
                    }
                    loadChatProfile()
                }

                is Outcome.Err -> {
                    dispatch(Msg.Error(result.telegramError))
                }
            }
        }
    }

    private fun unblockUser() {
        scope.launch {
            when (val result = client.unblockUser(chatId)) {
                is Outcome.Ok -> {
                    dispatch(Msg.Membership(blockedByMe = false))
                    sessionStore?.readProfile(chatId.value)?.let { profile ->
                        sessionStore.upsertProfile(profile.copy(blockedByMe = false))
                    }
                }

                is Outcome.Err -> {
                    dispatch(Msg.Error(result.telegramError))
                }
            }
        }
    }

    private suspend fun rememberMute(
        muted: Boolean,
        isOverride: Boolean,
    ) {
        // A notification change must not republish the cached row as fresh access data.
        rememberChat { it.copy(muted = muted, muteOverride = isOverride, accessKnown = false) }
    }

    private suspend fun rememberChat(transform: (Chat) -> Chat) {
        val current =
            warmup?.chat(chatId) ?: Chat(
                id = chatId,
                title = state().title,
                isChannel = state().isChannel,
                isGroup = state().isGroup,
                left = state().left,
                muted = state().muted,
                canSendPlain = state().canSendPlain,
                canSendPhotos = state().canSendPhotos,
                canSendPolls = state().canSendPolls,
            )
        val next = transform(current)
        warmup?.upsertChats(listOf(next))
        client.noteLocalChat(next)
    }

    internal fun resolveSendersLater(messages: List<Message>) {
        scope.launch { resolveSenders(messages) }
    }

    internal suspend fun resolveSenders(messages: List<Message>) {
        if (!state().isGroup) return
        val knownBeforeRead = state().senders
        val pending =
            messages
                .asSequence()
                .filter { !it.outgoing }
                .mapNotNull { it.senderId }
                .filter { it !in knownBeforeRead }
                .distinct()
                .toList()
        val profiles: Map<PeerId, Profile?> =
            if (pending.isEmpty()) {
                emptyMap()
            } else {
                sessionStore
                    ?.let { store ->
                        withContext(Dispatchers.IO) {
                            pending.associateWith { store.readProfile(it.value) }
                        }
                    }.orEmpty()
            }
        val current = state()
        if (!current.isGroup) return
        val resolved = LinkedHashMap<PeerId, Profile>()
        messages.forEach { message ->
            if (message.outgoing) return@forEach
            val senderId = message.senderId ?: return@forEach
            val messageKey = message.senderPhotoCacheKey?.takeIf { it.isNotBlank() }
            val existing = resolved[senderId]
            if (senderId in current.senders || existing != null) {
                if (existing != null && existing.avatarCacheKey.isNullOrBlank() && messageKey != null) {
                    resolved[senderId] = existing.copy(avatarCacheKey = messageKey)
                }
                return@forEach
            }
            val cached = profiles[senderId]
            val title =
                cached?.title?.takeIf { it.isNotBlank() }
                    ?: message.senderName?.takeIf { it.isNotBlank() } ?: return@forEach
            val profile =
                (
                    cached ?: Profile(
                        id = senderId,
                        kind = "user",
                        title = title,
                    )
                ).copy(
                    title = title,
                    emojiStatusDocumentId =
                        cached?.emojiStatusDocumentId
                            ?: message.senderEmojiStatusDocumentId,
                )
            resolved[senderId] =
                if (profile.avatarCacheKey.isNullOrBlank() && messageKey != null) {
                    profile.copy(avatarCacheKey = messageKey)
                } else {
                    profile
                }
        }
        if (resolved.isNotEmpty()) {
            dispatch(Msg.Senders(resolved))
            val tags = mergeSenderTags(state().senderTags, state().senders)
            dispatch(Msg.SenderTags(tags))
            memory.tags.put(chatId.value, tags)
        }
        val missingAvatars =
            resolved.entries
                .filter { it.value.avatarCacheKey.isNullOrBlank() }
                .take(8)
        if (missingAvatars.isNotEmpty()) {
            val semaphore = Semaphore(4)
            val fetched = coroutineScope {
                missingAvatars.map { (id, placeholder) ->
                    async {
                        if (!state().isGroup || state().senders[id] !== placeholder) return@async null
                        val result = semaphore.withPermit {
                            if (!state().isGroup || state().senders[id] !== placeholder) {
                                null
                            } else {
                                client.getProfileInBackground(id)
                            }
                        }
                        if (result is Outcome.Ok && state().isGroup && state().senders[id] === placeholder) {
                            sessionStore?.upsertProfile(result.value)
                            id to result.value
                        } else {
                            null
                        }
                    }
                }.awaitAll().filterNotNull()
            }
            if (fetched.isNotEmpty()) {
                dispatch(Msg.Senders(fetched.toMap()))
            }
        }
    }
}
