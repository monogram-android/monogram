package org.monogram.feature.dialog.store


import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.monogram.core.common.AppLog
import org.monogram.core.common.Outcome
import org.monogram.core.common.PerfLog
import org.monogram.core.common.telegram.TelegramError
import org.monogram.core.markup.forSend
import org.monogram.core.models.Dice
import org.monogram.core.models.FixedLinkPreviewRules
import org.monogram.core.models.ForumIo
import org.monogram.core.models.Message
import org.monogram.core.models.MessageId
import org.monogram.core.models.MessageSendOptions
import org.monogram.core.models.StickerPack
import org.monogram.core.models.StyledText
import org.monogram.core.models.TextEntities
import org.monogram.core.models.TextEntity
import org.monogram.core.models.UploadItem
import org.monogram.core.models.prepareComposerText
import org.monogram.core.models.remapTextEntities
import org.monogram.core.ui.AppearanceSettings
import org.monogram.feature.dialog.DialogStore
import org.monogram.feature.dialog.checklistEditEntities
import org.monogram.feature.dialog.isTransientSendFailure
import org.monogram.feature.dialog.localMediaCacheKey
import org.monogram.feature.dialog.localMediaPath
import org.monogram.feature.dialog.nextRetryText
import org.monogram.feature.dialog.releaseAttachCopy
import org.monogram.network.bridge.MtprotoClient
import kotlin.coroutines.cancellation.CancellationException

internal fun DialogExecutor.replaceAttachment(intent: DialogStore.Intent.ReplaceAttachment) {
    val current = snapshot()
    val original = current.editing
    val allowed =
        original != null && !current.sending && current.canView && !current.left && !current.blockedByMe &&
                original.id.chatId == chatId && original.id.id == intent.messageId && original.id.id > 0 &&
                original.outgoing && !original.pending && original.mediaCacheKey == intent.expectedKey &&
                intent.expectedKey.isNotBlank() && original.mediaKind in setOf(
            "photo",
            "video",
            "document"
        ) &&
                intent.item.kind == original.mediaKind && intent.item.caption.isEmpty() && intent.item.captionEntities.isEmpty() &&
                (if (original.mediaKind == "document") current.canSendPlain else current.canSendPhotos)
    val discarded = if (allowed) current.pendingAttach else listOf(intent.item)
    if (allowed) emit(Msg.PendingAttach(listOf(intent.item)))
    work.launch(kotlinx.coroutines.Dispatchers.IO) {
        discarded.filter { item ->
            if (allowed) item.path != intent.item.path
            else current.pendingAttach.none { it.path == item.path }
        }.forEach { releaseAttachCopy(it.path) }
    }
}

private fun DialogExecutor.sendAttachmentReplacement(
    intent: DialogStore.Intent.ReplaceAttachment,
    prepared: StyledText,
    captured: DialogStore.State,
    consumeDraft: Boolean,
) {
    work.launch {
        var admitted = false
        try {
            val current = snapshot()
            val original = current.editing ?: return@launch
            if (current.sending || !current.canView || current.left || current.blockedByMe || original.id.chatId != chatId || original.id.id != intent.messageId || original.id.id <= 0 || !original.outgoing || original.pending || original.mediaCacheKey != intent.expectedKey || intent.expectedKey.isBlank() || original.mediaKind !in setOf(
                    "photo", "video", "document"
                ) || intent.item.kind != original.mediaKind || intent.item.caption.isNotEmpty() || intent.item.captionEntities.isNotEmpty() || (if (original.mediaKind == "document") !current.canSendPlain else !current.canSendPhotos)
            ) return@launch
            val epoch = warmup?.outgoingAccountEpoch()
            emit(Msg.Sending(true))
            admitted = true
            val result =
                client.replaceUploadedMedia(chatId, original.id.id, intent.expectedKey, intent.item)
            if (epoch != null && !warmup.outgoingAccountIsCurrent(epoch)) return@launch
            when (result) {
                is Outcome.Err -> handleError(result.telegramError, false)
                is Outcome.Ok -> {
                    if (epoch != null && warmup?.outgoingAccountIsCurrent(epoch) != true) return@launch
                    val row = result.value
                    if (row.id != original.id || row.mediaKind != original.mediaKind || row.groupedId != original.groupedId) return@launch
                    if (epoch != null && !warmup.applyMessageRead(
                            epoch, chatId, original.id.id, row
                        )
                    ) return@launch
                    emit(Msg.MessageEdited(row))
                    if (snapshot().editing?.id == original.id && snapshot().editing?.mediaCacheKey == intent.expectedKey) {
                        val unchanged = snapshot().composerRevision == captured.composerRevision
                        emit(Msg.PendingAttach(emptyList()))
                        emit(Msg.Editing(row))
                        if (unchanged) {
                            if (prepared.text == row.text.orEmpty() && prepared.entities == row.entities) {
                                finishComposerEdit()
                            } else {
                                admitted = false
                                emit(Msg.Sending(false))
                                send(prepared.text, prepared, snapshot(), consumeDraft)
                            }
                        }
                    }
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Throwable) {
            handleError(TelegramError.parse("Request failed"), false)
        } finally {
            if (admitted) emit(Msg.Sending(false))
            if (snapshot().pendingAttach.none { it.path == intent.item.path }) {
                withContext(kotlinx.coroutines.NonCancellable + kotlinx.coroutines.Dispatchers.IO) {
                    releaseAttachCopy(intent.item.path)
                }
            }
        }
    }
}

internal fun DialogExecutor.sendUpload(
    path: String,
    kind: String,
    fileName: String = "",
    mimeType: String = "",
    duration: Int = 0,
    width: Int = 0,
    height: Int = 0,
    caption: String? = null,
    captionEntities: List<TextEntity> = emptyList(),
) {
    if (path.isBlank() || !snapshot().canSendComposerContent) return
    if ((kind == "photo" || kind == "video") && !snapshot().canSendPhotos) return
    val file = java.io.File(path)
    if (!file.isFile || file.length() <= 0L) return
    emit(Msg.ComposerPanel(null))
    val current = snapshot()
    if (caption == null && current.draft.isNotEmpty()) {
        work.launch {
            val wire = prepareDraftPayload(current.draft, current)
            if (snapshot().draft == current.draft) applyDraft("")
            sendUpload(
                path, kind, fileName, mimeType, duration, width, height, wire.text, wire.entities
            )
        }
        return
    }
    val text = caption.orEmpty()
    if (caption == null && text.isNotEmpty()) applyDraft("")
    val reply = current.replyTo
    setComposerReply(null)
    val randomId = pendingRandomId()
    val name = fileName.ifBlank { file.name }.ifBlank { "file" }
    val pending = pendingOutgoing(
        path = path,
        kind = kind,
        caption = text.ifBlank { null },
        fileName = name,
        fileSize = file.length(),
        duration = duration,
        width = width,
        height = height,
        randomId = randomId,
        groupedId = null,
        reply = reply,
        replyMessageId = current.composerReplyId,
        entities = captionEntities,
    )
    emit(Msg.Append(pending))
    work.launch {
        warmup?.upsertMessages(listOf(pending))
        val (replyId, topId) = ForumIo.sendReplyIds(threadTopMsgId, current.composerReplyId)
        val item = UploadItem(
            path = path,
            kind = kind,
            mimeType = mimeType,
            fileName = name,
            caption = text,
            captionEntities = captionEntities,
            duration = duration,
            width = width,
            height = height,
            randomId = randomId,
        )
        finishOutgoingSend(
            pendingId = pending.id.id,
            result = client.sendUploadedMedia(
                chatId, item, replyId, topId, TextEntities.serialize(captionEntities)
            ),
            randomId = randomId,
        )
    }
}

internal fun DialogExecutor.sendAlbum(items: List<UploadItem>, useDraft: Boolean = true) {
    if (!snapshot().canSendComposerContent) return
    if (items.isEmpty() || items.size > 10) return
    val kinds = items.map { it.kind }
    val photos = kinds.all { it == "photo" || it == "video" }
    val documents = kinds.all { it == "document" }
    if (!photos && !documents) return
    if (photos && !snapshot().canSendPhotos) return
    emit(Msg.ComposerPanel(null))
    val current = snapshot()
    val draft = if (useDraft) current.draft.trim() else ""
    if (draft.isNotEmpty() && items.first().caption.isBlank()) {
        work.launch {
            val wire = prepareDraftPayload(current.draft, current)
            if (snapshot().draft == current.draft) applyDraft("")
            sendAlbum(items.mapIndexed { index, item ->
                if (index == 0) item.copy(
                    caption = wire.text, captionEntities = wire.entities
                ) else item
            })
        }
        return
    }
    val reply = current.replyTo
    setComposerReply(null)
    val groupedId = pendingRandomId()
    val pending = items.mapIndexed { index, raw ->
        val file = java.io.File(raw.path)
        val randomId = if (raw.randomId != 0L) raw.randomId else pendingRandomId()
        val caption = raw.caption.ifBlank {
            if (index == 0) draft else ""
        }
        val name = raw.fileName.ifBlank { file.name }.ifBlank { "file" }
        pendingOutgoing(
            path = raw.path,
            kind = raw.kind,
            caption = caption.ifBlank { null },
            fileName = name,
            fileSize = file.length().takeIf { it > 0L },
            duration = raw.duration,
            width = raw.width,
            height = raw.height,
            randomId = randomId,
            groupedId = groupedId,
            reply = reply.takeIf { index == 0 },
            replyMessageId = current.composerReplyId.takeIf { index == 0 },
            entities = raw.captionEntities,
        ) to raw.copy(
            fileName = name,
            caption = caption,
            randomId = randomId,
        )
    }.filter { java.io.File(it.second.path).isFile }
    if (pending.isEmpty()) return
    pending.forEach { emit(Msg.Append(it.first)) }
    work.launch {
        warmup?.upsertMessages(pending.map { it.first })
        val (replyId, topId) = ForumIo.sendReplyIds(threadTopMsgId, current.composerReplyId)
        when (val result = client.sendUploadedAlbum(
            chatId,
            pending.map { it.second },
            replyId,
            topId,
        )) {
            is Outcome.Ok -> {
                pending.forEachIndexed { index, (local, _) ->
                    val sent = result.value.getOrNull(index)
                    if (sent != null) {
                        replaceOutgoing(local.id.id, sent, local.randomId)
                    }
                }
                if (result.value.size > pending.size) {
                    result.value.drop(pending.size).forEach { emit(Msg.Append(it)) }
                    warmup?.upsertMessages(result.value.drop(pending.size))
                }
            }

            is Outcome.Err -> {
                pending.forEach { (local, _) ->
                    failOrKeepOutgoing(
                        local.id.id, result.telegramError
                    )
                }
            }
        }
    }
}

internal fun DialogExecutor.pendingOutgoing(
    path: String,
    kind: String,
    caption: String?,
    fileName: String,
    fileSize: Long?,
    duration: Int,
    width: Int,
    height: Int,
    randomId: Long,
    groupedId: Long?,
    reply: Message?,
    entities: List<TextEntity>,
    replyMessageId: Int? = reply?.id?.id,
): Message {
    val replyIds = ForumIo.sendReplyIds(threadTopMsgId, replyMessageId)
    return Message(
        id = MessageId(chatId, pendingMessageId()),
        senderId = null,
        text = caption?.takeIf { it.isNotBlank() },
        date = System.currentTimeMillis() / 1000,
        outgoing = true,
        mediaCacheKey = localMediaCacheKey(path),
        mediaKind = kind,
        thumbCacheKey = localMediaCacheKey(path),
        mediaDuration = duration.takeIf { it > 0 },
        mediaWidth = width.takeIf { it > 0 },
        mediaHeight = height.takeIf { it > 0 },
        groupedId = groupedId,
        fileName = fileName.takeIf { it.isNotBlank() },
        fileSize = fileSize?.takeIf { it > 0L },
        pending = true,
        randomId = randomId,
        replyQuote = reply?.text,
        replyToMsgId = replyIds.first.takeIf { it > 0 },
        replyToTopId = replyIds.second.takeIf { it > 0 },
        forumTopic = ForumIo.historyThreadId(threadTopMsgId) > 0,
        entities = entities,
    )
}

internal suspend fun DialogExecutor.finishOutgoingSend(
    pendingId: Int,
    result: Outcome<Message>,
    randomId: Long? = null,
) {
    when (result) {
        is Outcome.Ok -> replaceOutgoing(pendingId, result.value, randomId)
        is Outcome.Err -> failOrKeepOutgoing(pendingId, result.telegramError)
    }
}

internal suspend fun DialogExecutor.replaceOutgoing(
    pendingId: Int,
    sent: Message,
    randomId: Long? = null,
) {
    if (sent.id.id <= 0) return
    val currentMessages = snapshot().messages
    val effectiveRandomId =
        sent.randomId?.takeIf { it != 0L }
            ?: randomId?.takeIf { it != 0L }
            ?: currentMessages.firstOrNull { it.id.id == pendingId }?.randomId?.takeIf { it != 0L }
    val pending =
        currentMessages.firstOrNull { it.id.id == pendingId }
            ?: effectiveRandomId?.let { rid -> currentMessages.firstOrNull { it.randomId == rid } }
            ?: currentMessages.firstOrNull { it.id.id == sent.id.id }
    val base = if (sent.entities.isEmpty() && sent.text == pending?.text) {
        sent.copy(entities = pending?.entities.orEmpty())
    } else sent
    val resolved = base.copy(randomId = base.randomId?.takeIf { it != 0L } ?: effectiveRandomId)
    emit(Msg.ReplacePending(pendingId, resolved))
    warmup?.reconcileOutgoing(pendingId, resolved, effectiveRandomId)
    val local = localMediaPath(pending?.mediaCacheKey)
    if (local != null && snapshot().messages.none { localMediaPath(it.mediaCacheKey) == local }) {
        releaseAttachCopy(local)
    }
}

internal suspend fun DialogExecutor.failOrKeepOutgoing(pendingId: Int, error: TelegramError) {
    if (isTransientSendFailure(error)) {
        AppLog.warn("dialog", error.logLine())
        return
    }
    warmup?.markMessageFailed(chatId, pendingId)
    emit(Msg.MarkFailed(pendingId))
    handleError(error, false)
}

internal suspend fun DialogExecutor.absorbIncoming(
    incoming: Message, matchPendingByRandomIdOnly: Boolean = false
) {
    val current = snapshot()
    val existing = current.messages.firstOrNull { it.id.id == incoming.id.id }
    if (existing != null) {
        if (existing != incoming) {
            emit(Msg.Append(incoming))
            resolveSendersLater(listOf(incoming))
            sessionStore?.upsertPeerMins(listOf(incoming))
        }
        return
    }
    val pending = if (matchPendingByRandomIdOnly) current.messages.firstOrNull {
        incoming.randomId != null && incoming.randomId != 0L && it.randomId == incoming.randomId && (it.pending || it.failed || it.id.id < 0)
    } else matchingPending(current.messages, incoming)
    if (pending != null) {
        PerfLog.event("send", "phase=pending_reconcile via=new_message")
        replaceOutgoing(pending.id.id, incoming.copy(outgoing = true), pending.randomId)
        return
    }
    val newest = current.messages.maxOfOrNull { it.id.id } ?: 0
    if (!incomingFitsOpenWindow(current.hasNewer, newest, incoming.id.id)) {
        if (!incoming.outgoing) emit(Msg.UnreadCount(snapshot().unreadCount + 1))
        warmup?.upsertMessages(listOf(incoming))
        sessionStore?.upsertPeerMins(listOf(incoming))
        return
    }
    emit(Msg.Append(incoming))
    resolveSendersLater(listOf(incoming))
    sessionStore?.upsertPeerMins(listOf(incoming))
}

/** Native text sends may mint a different random_id. Bind only when this chat has one pending. */
internal fun DialogExecutor.uniqueUnmatchedPending(): Message? {
    val unmatched = snapshot().messages.filter {
        it.outgoing && it.pending && !it.failed && (it.randomId ?: 0L) != 0L && it.id.id < 0
    }
    return unmatched.singleOrNull()
}

internal fun DialogExecutor.bindPendingId(randomId: Long, messageId: Int) {
    val pending = snapshot().messages.firstOrNull {
        it.randomId == randomId && (it.pending || it.failed || it.id.id < 0)
    } ?: uniqueUnmatchedPending() ?: return
    val mappedRandomId = pending.randomId ?: randomId
    PerfLog.event("send", "phase=update_message_id")
    emit(Msg.BindPending(mappedRandomId, messageId))
    work.launch {
        val bound = pending.copy(
            id = MessageId(pending.id.chatId, messageId),
            pending = false,
            failed = false,
        )
        warmup?.reconcileOutgoing(pending.id.id, bound, pending.randomId)
    }
}

internal fun DialogExecutor.sendSavedGif(documentId: Long) {
    if (!snapshot().canSendComposerContent) return
    if (snapshot().sending) return
    emit(Msg.Sending(true))
    emit(Msg.GifPicker(false))
    emit(Msg.ComposerPanel(null))
    val (replyId, topId) = ForumIo.sendReplyIds(threadTopMsgId, snapshot().composerReplyId)
    work.launch {
        when (val result = client.sendSavedGif(chatId, documentId, replyId, topId)) {
            is Outcome.Ok -> {
                emit(Msg.Append(result.value))
                warmup?.upsertMessages(listOf(result.value))
                setComposerReply(null)
            }

            is Outcome.Err -> handleError(result.telegramError, false)
        }
        emit(Msg.Sending(false))
    }
}

internal fun DialogExecutor.sendSticker(pack: StickerPack, documentId: Long) {
    val current = snapshot()
    if (!current.canSendComposerContent || current.sending) return
    val randomId = pendingRandomId()
    val (replyId, topId) = ForumIo.sendReplyIds(threadTopMsgId, current.composerReplyId)
    val pending = Message(
        id = MessageId(chatId, pendingMessageId()),
        senderId = null,
        text = null,
        date = System.currentTimeMillis() / 1000,
        outgoing = true,
        mediaCacheKey = "doc:$documentId",
        mediaKind = "sticker",
        pending = true,
        randomId = randomId,
        replyQuote = current.replyTo?.text,
        replyToMsgId = replyId.takeIf { it > 0 },
        replyToTopId = topId.takeIf { it > 0 },
        forumTopic = ForumIo.historyThreadId(threadTopMsgId) > 0,
    )
    emit(Msg.Sending(true))
    emit(Msg.ComposerPanel(null))
    emit(Msg.Append(pending))
    work.launch {
        try {
            warmup?.upsertMessages(listOf(pending))
            when (val result = client.sendSticker(chatId, pack.id, pack.accessHash, documentId, replyId, topId, randomId)) {
                is Outcome.Ok -> {
                    replaceOutgoing(pending.id.id, result.value, randomId)
                    if (snapshot().composerReplyId == current.composerReplyId) setComposerReply(null)
                }

                is Outcome.Err -> {
                    if (!isTransientSendFailure(result.telegramError)) {
                        warmup?.deleteMessages(chatId, listOf(pending.id.id))
                        emit(Msg.Drop(pending.id.id))
                    }
                    handleError(result.telegramError, false)
                }
            }
        } finally {
            emit(Msg.Sending(false))
        }
    }
}

internal suspend fun DialogExecutor.styleForSend(parsed: StyledText): StyledText =
    filterComposerPayload(parsed, client, isPremium())

internal suspend fun filterComposerPayload(
    parsed: StyledText, client: MtprotoClient, premium: Boolean
): StyledText {
    val documentIds = parsed.entities.asSequence().filter { it.kind == "custom_emoji" }
        .mapNotNull { it.url?.toLongOrNull()?.takeIf { id -> id > 0 } }.distinct().toList()
    if (documentIds.isEmpty()) return parsed.forSend(isPremium = premium)

    val maxCustomEmoji = when (val result = client.animatedEmojiMax()) {
        is Outcome.Ok -> result.value.coerceAtLeast(0)
        is Outcome.Err -> null
    }
    val freeUrls = if (premium) {
        emptySet()
    } else {
        documentIds.filter { id ->
            when (val result = client.customEmojiIsFree(id)) {
                is Outcome.Ok -> result.value
                is Outcome.Err -> false
            }
        }.mapTo(linkedSetOf()) { it.toString() }
    }
    return parsed.forSend(
        isPremium = premium,
        maxCustomEmoji = maxCustomEmoji,
        freeCustomEmojiUrls = freeUrls,
    )
}

internal fun webpageUrlForSend(text: String, current: DialogStore.State): String? {
    if (current.linkPreviewHidden) return null
    val urls = FixedLinkPreviewRules.urls(text)
    val selected =
        current.linkPreviewChoice?.takeIf { it in urls } ?: urls.firstOrNull() ?: return null
    val fixed = if (AppearanceSettings.state.value.fixLinkPreviews) {
        FixedLinkPreviewRules.previewUrlFor(
            selected,
            current.linkPreviewUrl.takeIf { current.linkPreviewFixed },
        )
    } else {
        null
    }
    val page = fixed ?: selected
    return page.takeIf { urls.size > 1 || page != urls.first() }
}

internal suspend fun DialogExecutor.prepareDraftPayload(
    raw: String, current: DialogStore.State
): StyledText {
    val mentions = current.draftMentions.map { mention ->
        TextEntity("mention_name", mention.start, mention.length, mention.peerId.value.toString())
    }
    val parsed = withContext(markupContext) {
        prepareComposerText(
            raw,
            current.draftFormatting && isPremium(),
            remapTextEntities(current.draft, raw, current.draftEntities + mentions)
        )
    }
    return styleForSend(parsed)
}

internal fun DialogExecutor.send(
    overrideText: String? = null,
    prepared: StyledText? = null,
    captured: DialogStore.State? = null,
    consumeDraft: Boolean = true,
) {
    val current = captured ?: snapshot()
    if (!current.canSendComposerContent || !snapshot().canSendComposerContent) return
    val raw = overrideText ?: current.draft
    if (prepared == null && current.editing?.checklist != null && !current.draftFormatting) {
        val entities = remapTextEntities(
            current.draft, raw, current.checklistEditEntities()
        )
        editChecklistText(
            current.editing,
            StyledText(raw, entities),
            current.editingChecklistItemId,
            current.composerRevision
        )
        return
    }
    if (prepared == null && warmup != null && Dice.emoticonForSend(raw) != null && current.draftEntities.isEmpty() && !current.draftFormatting && current.pendingAttach.isEmpty() && current.editing == null && current.forwardMessage == null) {
        queueTextSend(raw.trim(), MessageSendOptions())
        return
    }
    if (prepared == null) {
        if (current.sending) return
        emit(Msg.Sending(true))
        work.launch {
            var releaseSending = true
            try {
                val wire =
                    current.draftPreview?.takeIf { raw == current.draft && (!current.draftFormatting || isPremium()) }
                        ?: prepareDraftPayload(raw, current)
                if (current.editing != null) {
                    releaseSending = false
                    emit(Msg.Sending(false))
                    send(raw, wire, current, consumeDraft)
                } else {
                    send(raw, wire, current, consumeDraft)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Throwable) {
                AppLog.warn("dialog", "formatting failed")
            } finally {
                if (releaseSending) emit(Msg.Sending(false))
            }
        }
        return
    }
    val text = raw.trim()
    val attach = current.pendingAttach
    val editing = current.editing
    if (editing != null) {
        if (attach.isNotEmpty()) {
            if (!current.sending && attach.size == 1) {
                sendAttachmentReplacement(
                    DialogStore.Intent.ReplaceAttachment(
                        editing.id.id,
                        editing.mediaCacheKey.orEmpty(),
                        attach.single()
                    ),
                    prepared, current, consumeDraft,
                )
            }
            return
        }
        if (editing.checklist != null) {
            editChecklistText(
                editing, prepared, current.editingChecklistItemId, current.composerRevision
            )
            return
        }
        if (current.sending || (text.isEmpty() && editing.mediaKind !in setOf(
                "photo",
                "video",
                "document"
            )) || !current.canSendPlain
        ) return
        emit(Msg.Sending(true))
        work.launch {
            try {
                val styled = prepared
                when (val result = client.editText(
                    chatId,
                    editing.id.id,
                    styled.text,
                    TextEntities.serialize(styled.entities),
                )) {
                    is Outcome.Ok -> {
                        emit(Msg.ReplacePending(editing.id.id, result.value))
                        warmup?.upsertMessages(listOf(result.value))
                        if (consumeDraft && snapshot().draft == current.draft && snapshot().editing?.id == editing.id) {
                            finishComposerEdit()
                        }
                    }

                    is Outcome.Err -> handleError(result.telegramError, false)
                }
            } catch (error: kotlinx.coroutines.CancellationException) {
                throw error
            } catch (_: Throwable) {
                AppLog.warn("dialog", "edit failed")
            } finally {
                emit(Msg.Sending(false))
            }
        }
        return
    }
    if (text.isEmpty() && attach.isEmpty()) return
    if (attach.isNotEmpty()) {
        val photos = attach.any { it.kind == "photo" || it.kind == "video" }
        if (photos && !current.canSendPhotos) return
        if (!photos && !current.canSendPlain) return
        if (consumeDraft && (snapshot().draft == current.draft || snapshot().draft == raw)) applyDraft("")
        emit(Msg.PendingAttach(emptyList()))
        if (attach.size > 1) {
            sendAlbum(
                attach.mapIndexed { index, item ->
                    if (index == 0 && prepared.text.isNotEmpty()) item.copy(
                        caption = prepared.text, captionEntities = prepared.entities
                    ) else item
                },
            )
        } else {
            val item = attach.first()
            sendUpload(
                path = item.path,
                kind = item.kind,
                fileName = item.fileName,
                mimeType = item.mimeType,
                duration = item.duration,
                width = item.width,
                height = item.height,
                caption = prepared.text.ifEmpty { item.caption },
                captionEntities = if (prepared.text.isNotEmpty()) prepared.entities else item.captionEntities,
            )
        }
        return
    }
    if (!current.canSendPlain) return
    val (replyId, topId) = ForumIo.sendReplyIds(threadTopMsgId, current.composerReplyId)
    val pendingId = pendingMessageId()
    val randomId = pendingRandomId()
    val sendOp = sendSeq.incrementAndGet()
    inFlightSends += 1
    if (consumeDraft && (snapshot().draft == current.draft || snapshot().draft == raw)) applyDraft("")
    if (consumeDraft) {
        emit(Msg.PendingAttach(emptyList()))
        setComposerReply(null)
    }
    PerfLog.event("send", "id=$sendOp phase=intent")
    val pending = Message(
        id = MessageId(chatId, pendingId),
        senderId = null,
        text = prepared.text.ifEmpty { null },
        date = System.currentTimeMillis() / 1000,
        outgoing = true,
        pending = true,
        randomId = randomId,
        replyQuote = current.replyTo?.text,
        replyToMsgId = replyId.takeIf { it > 0 },
        replyToTopId = topId.takeIf { it > 0 },
        forumTopic = ForumIo.historyThreadId(threadTopMsgId) > 0,
        entities = prepared.entities,
    )
    emit(Msg.Append(pending))
    PerfLog.event("send", "id=$sendOp phase=pending_append")
    work.launch {
        try {
            warmup?.upsertMessages(listOf(pending))
            val wire = prepared
            val entitiesJson = TextEntities.serialize(wire.entities)
            PerfLog.event("send", "id=$sendOp phase=bridge_send")
            val webpageUrl = webpageUrlForSend(wire.text, current)
            val result = client.sendText(
                chatId,
                wire.text,
                replyId,
                entitiesJson,
                topId,
                webpageUrl,
                randomId,
            )
            PerfLog.event(
                "send",
                "id=$sendOp phase=rpc_done result=${if (result is Outcome.Ok) "ok" else "err"}",
            )
            when (result) {
                is Outcome.Ok -> {
                    val sent = if (result.value.entities.isEmpty() && wire.entities.isNotEmpty()) {
                        result.value.copy(entities = wire.entities)
                    } else {
                        result.value
                    }
                    replaceOutgoing(pendingId, sent, randomId)
                    PerfLog.event("send", "id=$sendOp phase=pending_reconcile")
                }

                is Outcome.Err -> failOrKeepOutgoing(pendingId, result.telegramError)
            }
        } catch (error: kotlinx.coroutines.CancellationException) {
            throw error
        } catch (_: Throwable) {
            AppLog.warn("dialog", "send failed")
            if (consumeDraft && inFlightSends == 1 && snapshot().draft.isEmpty()) {
                applyDraft(raw)
                emit(Msg.DraftFormatting(current.draftFormatting))
                emit(Msg.DraftEntities(current.draftEntities))
                scheduleDraftPreview()
            }
        } finally {
            inFlightSends -= 1
        }
    }
}

internal fun DialogExecutor.delete(messageId: Int, revoke: Boolean) {
    emit(Msg.Drop(messageId))
    work.launch {
        warmup?.deleteMessage(chatId, messageId)
        when (val result = client.deleteMessage(chatId, messageId, revoke)) {
            is Outcome.Ok -> Unit
            is Outcome.Err -> {
                handleError(result.telegramError, false)
                refresh()
            }
        }
    }
}

internal fun DialogExecutor.retryFailed() {
    val failed = snapshot().messages.firstOrNull { it.failed && it.outgoing } ?: return
    val localPath = localMediaPath(failed.mediaCacheKey)
    if (localPath != null && !failed.mediaKind.isNullOrBlank()) {
        val group = failed.groupedId
        val batch = if (group != null) {
            snapshot().messages.filter {
                it.failed && it.outgoing && it.groupedId == group
            }.asReversed()
        } else {
            listOf(failed)
        }
        batch.forEach { emit(Msg.Drop(it.id.id)) }
        if (batch.size > 1) {
            sendAlbum(
                batch.mapNotNull { message ->
                    val path = localMediaPath(message.mediaCacheKey) ?: return@mapNotNull null
                    UploadItem(
                        path = path,
                        kind = message.mediaKind.orEmpty(),
                        fileName = message.fileName.orEmpty(),
                        caption = message.text.orEmpty(),
                        captionEntities = message.entities,
                        duration = message.mediaDuration ?: 0,
                        width = message.mediaWidth ?: 0,
                        height = message.mediaHeight ?: 0,
                    )
                },
                useDraft = false,
            )
        } else {
            sendUpload(
                path = localPath,
                kind = failed.mediaKind.orEmpty(),
                fileName = failed.fileName.orEmpty(),
                duration = failed.mediaDuration ?: 0,
                width = failed.mediaWidth ?: 0,
                height = failed.mediaHeight ?: 0,
                caption = failed.text.orEmpty(),
                captionEntities = failed.entities,
            )
        }
        return
    }
    val text = nextRetryText(snapshot().messages) ?: return
    emit(Msg.Drop(failed.id.id))
    send(
        text,
        StyledText(text, failed.entities),
        snapshot().copy(editing = null, pendingAttach = emptyList()),
        consumeDraft = false
    )
}

