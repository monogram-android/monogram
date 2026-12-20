package org.monogram.mtproto

import uniffi.monogram_mtproto.AiTextResultDto
import uniffi.monogram_mtproto.AiTextToneDto
import uniffi.monogram_mtproto.AuthCodeSent
import uniffi.monogram_mtproto.AuthSignedIn
import uniffi.monogram_mtproto.BotCallbackAnswerDto
import uniffi.monogram_mtproto.ChatDto
import uniffi.monogram_mtproto.ContactsSearchDto
import uniffi.monogram_mtproto.DeviceSessionDto
import uniffi.monogram_mtproto.DialogsPageDto
import uniffi.monogram_mtproto.DiscussionDto
import uniffi.monogram_mtproto.FolderDto
import uniffi.monogram_mtproto.ForumTopicsPageDto
import uniffi.monogram_mtproto.GlobalMessageSearchDto
import uniffi.monogram_mtproto.InlineBotResultsDto
import uniffi.monogram_mtproto.InstantViewDto
import uniffi.monogram_mtproto.MessageDto
import uniffi.monogram_mtproto.MessagesPageDto
import uniffi.monogram_mtproto.MtprotoException
import uniffi.monogram_mtproto.NotifyExceptionDto
import uniffi.monogram_mtproto.NotifySettingsDto
import uniffi.monogram_mtproto.OutboxReadDto
import uniffi.monogram_mtproto.PollVotersDto
import uniffi.monogram_mtproto.ProfileDto
import uniffi.monogram_mtproto.QrLoginDto
import uniffi.monogram_mtproto.ReactionChoiceDto
import uniffi.monogram_mtproto.ReactionPeersDto
import uniffi.monogram_mtproto.ReadParticipantsDto
import uniffi.monogram_mtproto.ReadReceiptConfigDto
import uniffi.monogram_mtproto.ResolvedPeerDto
import uniffi.monogram_mtproto.SavedGifDto
import uniffi.monogram_mtproto.StickerCatalogDto
import uniffi.monogram_mtproto.StickerListDto
import uniffi.monogram_mtproto.StickerPackDto
import uniffi.monogram_mtproto.TextToolTextDto
import uniffi.monogram_mtproto.TextToolsAvailabilityDto
import uniffi.monogram_mtproto.TextToolsConfigDto
import uniffi.monogram_mtproto.UpdateBatchDto
import uniffi.monogram_mtproto.UpdateDrainDto
import uniffi.monogram_mtproto.UpdateEventDto
import uniffi.monogram_mtproto.UpdatesStateDto
import uniffi.monogram_mtproto.UploadItemDto

/**
 * Low-level UniFFI surface backed by the Mono MTProto runtime.
 */
data class NativeJoinResult(
    val joined: Boolean,
    val canSendPlain: Boolean,
    val canSendPhotos: Boolean,
    val canSendPolls: Boolean = false,
)

interface MtprotoNative {
    fun passkeysEnabled(handle: Long): Boolean = false

    fun initPasskeyLogin(handle: Long): uniffi.monogram_mtproto.PasskeyLoginOptionsDto = throw UnsupportedOperationException("passkeys")

    fun finishPasskeyLogin(
        handle: Long,
        credential: uniffi.monogram_mtproto.PasskeyCredentialDto,
        dcId: Int,
        authKeyId: Long,
    ): AuthSignedIn = throw UnsupportedOperationException("passkeys")

    fun initPasskeyRegistration(handle: Long): String = throw UnsupportedOperationException("passkeys")

    fun registerPasskey(
        handle: Long,
        credential: uniffi.monogram_mtproto.PasskeyCredentialDto,
    ): uniffi.monogram_mtproto.PasskeyDto = throw UnsupportedOperationException("passkeys")

    fun getPasskeys(handle: Long): List<uniffi.monogram_mtproto.PasskeyDto> = throw UnsupportedOperationException("passkeys")

    fun deletePasskey(
        handle: Long,
        id: String,
    ): Boolean = throw UnsupportedOperationException("passkeys")

    fun exportLoginToken(handle: Long): QrLoginDto = throw UnsupportedOperationException("QR login")

    fun pollLoginToken(handle: Long): Boolean = throw UnsupportedOperationException("QR login")

    fun getDeviceSessions(handle: Long): List<DeviceSessionDto> = throw UnsupportedOperationException("device sessions")

    fun acceptLoginToken(
        handle: Long,
        token: ByteArray,
    ): DeviceSessionDto = throw UnsupportedOperationException("QR login")

    fun revokeDeviceSession(
        handle: Long,
        hash: Long,
    ): Unit = throw UnsupportedOperationException("device session revocation")

    fun setTransportMode(mode: String) = Unit

    fun setProxy(
        kind: String,
        host: String,
        port: Int,
        username: String?,
        password: String?,
        secret: ByteArray,
    ) = Unit

    fun pingProxy(
        kind: String,
        host: String,
        port: Int,
        username: String?,
        password: String?,
        secret: ByteArray,
    ): Long = throw UnsupportedOperationException("proxy ping")

    fun clearProxy() = Unit

    fun createRequestControl(): Long = 0L

    fun bindRequestControl(id: Long): Long = 0L

    fun cancelRequestControl(id: Long) = Unit

    fun promoteRequestControl(
        id: Long,
        dispatchClass: Int,
    ) = Unit

    fun releaseRequestControl(id: Long) = Unit

    /** Dispatch class for the request on this thread. */
    fun setDispatchClass(classId: Int) = Unit

    /** Applies the "Faster downloads" setting: media lanes and parts in flight. */
    fun setDownloadConcurrency(
        lanes: Int,
        parts: Int,
    ) = Unit

    /** Effective `[lanes, parts]` after native clamping. */
    fun downloadConcurrency(): List<Int> = listOf(0, 0)

    /** Upload part size in KiB. 32 is default; 512 speeds up large sends. */
    fun setFilePartKib(kib: Int) = Unit

    /** Download chunk size in KiB. 128 is default; 512 speeds up downloads. */
    fun setDownloadChunkKib(kib: Int) = Unit

    /** Current download chunk size in KiB. */
    fun downloadChunkKib(): Int = 0

    /** Native download progress. Path is the destination/staging file. */
    fun setDownloadProgressListener(listener: ((String, Long, Long) -> Unit)?) = Unit

    fun libraryVersion(): String

    /** Telegram TL layer compiled into the native library. */
    fun apiLayer(): Int = 0

    fun setInitConnectionInfo(
        deviceModel: String,
        systemVersion: String,
        appVersion: String,
        systemLangCode: String,
        langPack: String,
        langCode: String,
    ) = Unit

    /** Switches Rust netcode timing spans on or off (off by default). */
    fun perfSetEnabled(enabled: Boolean) = Unit

    /** JSON timing snapshot of the Rust side; `reset` clears the window. */
    fun perfSnapshot(reset: Boolean): String = "{}"

    fun createClient(
        apiId: Int,
        apiHash: String,
        sessionPath: String,
    ): Long

    @Throws(MtprotoException::class)
    fun setTestDc(
        handle: Long,
        enabled: Boolean,
    ) = Unit

    fun usesTestDc(handle: Long): Boolean = false

    @Throws(MtprotoException::class)
    fun isAuthorized(handle: Long): Boolean

    @Throws(MtprotoException::class)
    fun connect(handle: Long)

    fun destroyClient(handle: Long)

    fun clientExists(handle: Long): Boolean = false

    fun clientApiId(handle: Long): Int = 0

    @Throws(MtprotoException::class)
    fun sendAuthCode(
        handle: Long,
        phone: String,
    ): AuthCodeSent

    @Throws(MtprotoException::class)
    fun resendAuthCode(
        handle: Long,
        phone: String,
        phoneCodeHash: String,
    ): AuthCodeSent = sendAuthCode(handle, phone)

    @Throws(MtprotoException::class)
    fun signIn(
        handle: Long,
        phone: String,
        phoneCodeHash: String,
        phoneCode: String,
    ): AuthSignedIn

    @Throws(MtprotoException::class)
    fun checkPassword(
        handle: Long,
        password: String,
    ): AuthSignedIn

    @Throws(MtprotoException::class)
    fun logout(handle: Long)

    @Throws(MtprotoException::class)
    fun getChats(handle: Long): List<ChatDto>

    @Throws(MtprotoException::class)
    fun getChatsPage(handle: Long): DialogsPageDto = throw UnsupportedOperationException("dialog paging")

    fun getWallpapers(
        handle: Long,
        hash: Long,
    ): uniffi.monogram_mtproto.WallpaperCatalogDto = error("Wallpaper catalog unavailable")

    fun downloadWallpaper(
        handle: Long,
        id: Long,
        accessHash: Long,
        destPath: String,
    ): String = error("Wallpaper download unavailable")

    @Throws(MtprotoException::class)
    fun getWebPage(
        handle: Long,
        url: String,
        hash: Int,
    ): InstantViewDto = throw MtprotoException.Message("instant view requires native rebuild")

    @Throws(MtprotoException::class)
    fun getWebPagePreview(
        handle: Long,
        message: String,
    ): InstantViewDto = getWebPage(handle, message, 0)

    @Throws(MtprotoException::class)
    fun getFolders(handle: Long): List<FolderDto>

    @Throws(MtprotoException::class)
    fun getFolderDialogs(
        handle: Long,
        ids: List<Long>,
    ): List<ChatDto> = emptyList()

    @Throws(MtprotoException::class)
    fun updateFolder(
        handle: Long,
        folder: FolderDto,
    ): Unit = throw MtprotoException.Message("update folder requires native rebuild")

    @Throws(MtprotoException::class)
    fun deleteFolder(
        handle: Long,
        id: Int,
    ): Unit = throw MtprotoException.Message("delete folder requires native rebuild")

    @Throws(MtprotoException::class)
    fun updateFolderOrder(
        handle: Long,
        order: List<Int>,
    ): Unit = throw MtprotoException.Message("folder order requires native rebuild")

    @Throws(MtprotoException::class)
    fun getHistory(
        handle: Long,
        chatId: Long,
        limit: Int,
    ): List<MessageDto>

    @Throws(MtprotoException::class)
    fun getMessage(
        handle: Long,
        chatId: Long,
        messageId: Int,
    ): MessageDto? = throw MtprotoException.Message("message lookup requires native rebuild")

    @Throws(MtprotoException::class)
    fun getHistoryPage(
        handle: Long,
        chatId: Long,
        limit: Int,
        offsetId: Int,
        offsetDate: Int,
        addOffset: Int,
    ): uniffi.monogram_mtproto.HistoryPageDto

    @Throws(MtprotoException::class)
    fun getReplies(
        handle: Long,
        chatId: Long,
        msgId: Int,
        limit: Int,
        offsetId: Int,
        addOffset: Int,
    ): List<MessageDto> = throw MtprotoException.Message("replies require native rebuild")

    @Throws(MtprotoException::class)
    fun getNewerHistoryPage(
        handle: Long,
        chatId: Long,
        limit: Int,
        offsetId: Int,
    ): uniffi.monogram_mtproto.HistoryPageDto = throw MtprotoException.Message("newer history paging requires native rebuild")

    @Throws(MtprotoException::class)
    fun getNewerRepliesPage(
        handle: Long,
        chatId: Long,
        msgId: Int,
        limit: Int,
        offsetId: Int,
    ): uniffi.monogram_mtproto.HistoryPageDto = throw MtprotoException.Message("newer replies paging requires native rebuild")

    @Throws(MtprotoException::class)
    fun getForumTopics(
        handle: Long,
        chatId: Long,
        offsetDate: Int,
        offsetId: Int,
        offsetTopic: Int,
        limit: Int,
    ): ForumTopicsPageDto = throw MtprotoException.Message("forum topics require native rebuild")

    @Throws(MtprotoException::class)
    fun getForumTopicsById(
        handle: Long,
        chatId: Long,
        topicIds: List<Int>,
    ): ForumTopicsPageDto = throw MtprotoException.Message("forum topics require native rebuild")

    @Throws(MtprotoException::class)
    fun editForumTopicHidden(
        handle: Long,
        chatId: Long,
        topicId: Int,
        hidden: Boolean,
    ): Unit = throw MtprotoException.Message("edit forum topic requires native rebuild")

    @Throws(MtprotoException::class)
    fun loadMoreChats(
        handle: Long,
        offsetDate: Int,
        offsetId: Int,
        offsetPeerId: Long,
        folderId: Int,
    ): List<ChatDto>

    @Throws(MtprotoException::class)
    fun loadMoreChatsPage(
        handle: Long,
        offsetDate: Int,
        offsetId: Int,
        offsetPeerId: Long,
        folderId: Int,
    ): DialogsPageDto = throw UnsupportedOperationException("dialog paging")

    @Throws(MtprotoException::class)
    fun searchMessages(
        handle: Long,
        chatId: Long,
        query: String,
        limit: Int,
    ): List<MessageDto>

    @Throws(MtprotoException::class)
    fun searchMessagesFiltered(
        handle: Long,
        chatId: Long,
        query: String,
        filter: String,
        offsetId: Int,
        addOffset: Int,
        limit: Int,
    ): List<MessageDto> = throw MtprotoException.Message("filtered search requires native rebuild")

    @Throws(MtprotoException::class)
    fun searchMessagesPage(
        handle: Long,
        chatId: Long,
        query: String,
        filter: String,
        offsetId: Int,
        addOffset: Int,
        limit: Int,
    ): MessagesPageDto = throw MtprotoException.Message("search page requires native rebuild")

    @Throws(MtprotoException::class)
    fun contactsSearch(
        handle: Long,
        query: String,
        limit: Int,
    ): ContactsSearchDto = throw MtprotoException.Message("contacts search requires native rebuild")

    @Throws(MtprotoException::class)
    fun searchGlobal(
        handle: Long,
        query: String,
        offsetRate: Int,
        offsetPeerId: Long,
        offsetId: Int,
        limit: Int,
        folderId: Int = 0,
    ): GlobalMessageSearchDto = throw MtprotoException.Message("global search requires native rebuild")

    @Throws(MtprotoException::class)
    fun getPinnedMessages(
        handle: Long,
        chatId: Long,
        limit: Int,
    ): List<MessageDto>

    @Throws(MtprotoException::class)
    fun getMessageReadParticipants(
        handle: Long,
        chatId: Long,
        msgId: Int,
    ): ReadParticipantsDto = throw MtprotoException.Message("read participants require native rebuild")

    @Throws(MtprotoException::class)
    fun getMessageReactionsPage(
        handle: Long,
        chatId: Long,
        messageId: Int,
        offset: String?,
    ): uniffi.monogram_mtproto.ReactionPeersDto =
        if (offset == null) {
            getMessageReactionsList(handle, chatId, messageId)
        } else {
            throw MtprotoException.Message("reaction pages require native rebuild")
        }

    fun getPollVotesPage(
        handle: Long,
        chatId: Long,
        messageId: Int,
        offset: String?,
    ): uniffi.monogram_mtproto.PollVotersDto =
        if (offset == null) {
            getPollVotes(
                handle,
                chatId,
                messageId,
            )
        } else {
            throw MtprotoException.Message("poll pages require native rebuild")
        }

    fun getMessageReactionsList(
        handle: Long,
        chatId: Long,
        messageId: Int,
    ): ReactionPeersDto = throw MtprotoException.Message("reaction list requires native rebuild")

    @Throws(MtprotoException::class)
    fun getPollVotes(
        handle: Long,
        chatId: Long,
        messageId: Int,
    ): PollVotersDto = throw MtprotoException.Message("poll votes require native rebuild")

    @Throws(MtprotoException::class)
    fun getOutboxReadDate(
        handle: Long,
        chatId: Long,
        msgId: Int,
    ): OutboxReadDto = throw MtprotoException.Message("outbox read date requires native rebuild")

    @Throws(MtprotoException::class)
    fun getReadReceiptConfig(handle: Long): ReadReceiptConfigDto =
        ReadReceiptConfigDto(
            chatReadMarkSizeThreshold = 100,
            chatReadMarkExpirePeriod = 604800,
            pmReadDateExpirePeriod = 604800,
            fromServer = false,
        )

    fun importContacts(
        handle: Long,
        contacts: List<uniffi.monogram_mtproto.ContactImportSpec>,
    ): uniffi.monogram_mtproto.ContactImportResult = throw MtprotoException.Message("contact import unavailable")

    fun sendLocationWithOptions(
        handle: Long,
        chatId: Long,
        spec: uniffi.monogram_mtproto.LocationSendSpec,
        replyToMsgId: Int,
        topMsgId: Int,
        randomId: Long,
        options: uniffi.monogram_mtproto.SendOptions,
    ): uniffi.monogram_mtproto.OutgoingMessageResult = throw MtprotoException.Message("location send unavailable")

    fun sendContactWithOptions(
        handle: Long,
        chatId: Long,
        spec: uniffi.monogram_mtproto.ContactSendSpec,
        replyToMsgId: Int,
        topMsgId: Int,
        randomId: Long,
        options: uniffi.monogram_mtproto.SendOptions,
    ): uniffi.monogram_mtproto.OutgoingMessageResult = throw MtprotoException.Message("contact send unavailable")

    fun sendChecklistWithOptions(
        handle: Long,
        chatId: Long,
        spec: uniffi.monogram_mtproto.ChecklistSendSpec,
        replyToMsgId: Int,
        topMsgId: Int,
        randomId: Long,
        options: uniffi.monogram_mtproto.SendOptions,
    ): uniffi.monogram_mtproto.OutgoingMessageResult = throw MtprotoException.Message("checklist send unavailable")

    fun sendPollWithOptions(
        handle: Long,
        chatId: Long,
        spec: uniffi.monogram_mtproto.PollSendSpec,
        replyToMsgId: Int,
        topMsgId: Int,
        randomId: Long,
        options: uniffi.monogram_mtproto.SendOptions,
    ): uniffi.monogram_mtproto.OutgoingMessageResult = throw MtprotoException.Message("poll send unavailable")

    fun sendDiceWithOptions(
        handle: Long,
        chatId: Long,
        emoticon: String,
        replyToMsgId: Int,
        topMsgId: Int,
        randomId: Long,
        options: uniffi.monogram_mtproto.SendOptions,
    ): uniffi.monogram_mtproto.OutgoingMessageResult = throw MtprotoException.Message("dice send requires native rebuild")

    fun sendTextMessageWithOptions(
        handle: Long,
        chatId: Long,
        text: String,
        replyToMsgId: Int,
        entitiesJson: String?,
        topMsgId: Int,
        webpageUrl: String?,
        randomId: Long,
        options: uniffi.monogram_mtproto.SendOptions,
    ): uniffi.monogram_mtproto.OutgoingMessageResult = throw MtprotoException.Message("send options require native rebuild")

    fun getScheduledHistory(
        handle: Long,
        chatId: Long,
    ): List<uniffi.monogram_mtproto.ScheduledMessageDto> = throw MtprotoException.Message("scheduled messages require native rebuild")

    fun getScheduledMessages(
        handle: Long,
        chatId: Long,
        ids: List<Int>,
    ): List<uniffi.monogram_mtproto.ScheduledMessageDto> = throw MtprotoException.Message("scheduled messages require native rebuild")

    fun sendScheduledMessages(
        handle: Long,
        chatId: Long,
        ids: List<Int>,
    ): Unit = throw MtprotoException.Message("scheduled messages require native rebuild")

    fun deleteScheduledMessages(
        handle: Long,
        chatId: Long,
        ids: List<Int>,
    ): Unit = throw MtprotoException.Message("scheduled messages require native rebuild")

    fun editScheduledMessage(
        handle: Long,
        chatId: Long,
        messageId: Int,
        scheduleDate: Int,
        text: String?,
        entitiesJson: String?,
        noWebpage: Boolean,
    ): Unit = throw MtprotoException.Message("scheduled messages require native rebuild")

    fun getCloudDrafts(handle: Long): List<uniffi.monogram_mtproto.CloudDraft> =
        throw MtprotoException.Message("cloud drafts require native rebuild")

    fun saveCloudDraft(
        handle: Long,
        draft: uniffi.monogram_mtproto.CloudDraft,
    ): Unit = throw MtprotoException.Message("cloud drafts require native rebuild")

    @Throws(MtprotoException::class)
    fun sendTextMessage(
        handle: Long,
        chatId: Long,
        text: String,
        replyToMsgId: Int = 0,
        entitiesJson: String? = null,
        topMsgId: Int = 0,
        webpageUrl: String? = null,
        randomId: Long = 0,
    ): MessageDto

    @Throws(MtprotoException::class)
    fun sendPhotoMessage(
        handle: Long,
        chatId: Long,
        path: String,
        caption: String,
        replyToMsgId: Int = 0,
        topMsgId: Int = 0,
        entitiesJson: String? = null,
    ): MessageDto

    fun replaceUploadedMedia(
        handle: Long,
        chatId: Long,
        messageId: Int,
        expectedKey: String,
        item: UploadItemDto,
    ): MessageDto = throw MtprotoException.Message("media replacement requires native rebuild")

    @Throws(MtprotoException::class)
    fun sendUploadedMedia(
        handle: Long,
        chatId: Long,
        item: UploadItemDto,
        replyToMsgId: Int = 0,
        topMsgId: Int = 0,
        entitiesJson: String? = null,
    ): MessageDto = throw MtprotoException.Message("upload requires native rebuild")

    @Throws(MtprotoException::class)
    fun sendUploadedAlbum(
        handle: Long,
        chatId: Long,
        items: List<UploadItemDto>,
        replyToMsgId: Int = 0,
        topMsgId: Int = 0,
    ): List<MessageDto> = throw MtprotoException.Message("albums require native rebuild")

    fun sendUploadedMediaWithOptions(
        handle: Long,
        chatId: Long,
        item: UploadItemDto,
        replyToMsgId: Int,
        topMsgId: Int,
        entitiesJson: String?,
        options: uniffi.monogram_mtproto.SendOptions,
    ): uniffi.monogram_mtproto.OutgoingMessageResult = throw MtprotoException.Message("upload options require native rebuild")

    fun sendUploadedAlbumWithOptions(
        handle: Long,
        chatId: Long,
        items: List<UploadItemDto>,
        replyToMsgId: Int,
        topMsgId: Int,
        options: uniffi.monogram_mtproto.SendOptions,
    ): List<uniffi.monogram_mtproto.OutgoingMessageResult> = throw MtprotoException.Message("album options require native rebuild")

    @Throws(MtprotoException::class)
    fun editTextMessage(
        handle: Long,
        chatId: Long,
        messageId: Int,
        text: String,
        entitiesJson: String? = null,
    ): MessageDto

    @Throws(MtprotoException::class)
    fun deleteMessage(
        handle: Long,
        chatId: Long,
        messageId: Int,
        revoke: Boolean,
    )

    @Throws(MtprotoException::class)
    fun forwardMessages(
        handle: Long,
        fromChatId: Long,
        messageIds: List<Int>,
        toChatId: Long,
        dropAuthor: Boolean,
    ): List<MessageDto>

    @Throws(MtprotoException::class)
    fun readHistory(
        handle: Long,
        chatId: Long,
        maxId: Int,
    )

    /** Acknowledges the supplied mention/reaction message ids without clearing the dialog. */
    @Throws(MtprotoException::class)
    fun readMessageContents(
        handle: Long,
        chatId: Long,
        messageIds: List<Int>,
    ): Unit = throw MtprotoException.Message("message contents require native rebuild")

    /** `messages.markDialogUnread`: toggles the manual unread mark on a dialog. */
    @Throws(MtprotoException::class)
    fun markDialogUnread(
        handle: Long,
        chatId: Long,
        unread: Boolean,
    )

    /** `messages.getUnreadMentions` */
    @Throws(MtprotoException::class)
    fun getUnreadMentions(
        handle: Long,
        chatId: Long,
        offsetId: Int,
        addOffset: Int,
        limit: Int,
        topMsgId: Int,
    ): List<MessageDto> = throw MtprotoException.Message("unread mentions require native rebuild")

    /** `messages.readMentions` */
    @Throws(MtprotoException::class)
    fun readMentions(
        handle: Long,
        chatId: Long,
        topMsgId: Int,
    ): Unit = throw MtprotoException.Message("unread mentions require native rebuild")

    /** `messages.getUnreadReactions` */
    @Throws(MtprotoException::class)
    fun getUnreadReactions(
        handle: Long,
        chatId: Long,
        offsetId: Int,
        addOffset: Int,
        limit: Int,
        topMsgId: Int,
    ): List<MessageDto> = throw MtprotoException.Message("unread reactions require native rebuild")

    /** `messages.readReactions` */
    @Throws(MtprotoException::class)
    fun readReactions(
        handle: Long,
        chatId: Long,
        topMsgId: Int,
    ): Unit = throw MtprotoException.Message("unread reactions require native rebuild")

    @Throws(MtprotoException::class)
    fun readDiscussion(
        handle: Long,
        chatId: Long,
        msgId: Int,
        readMaxId: Int,
    ): Unit = throw MtprotoException.Message("forum topics require native rebuild")

    @Throws(MtprotoException::class)
    fun setTyping(
        handle: Long,
        chatId: Long,
        typing: Boolean,
    )

    @Throws(MtprotoException::class)
    fun updateStatus(
        handle: Long,
        offline: Boolean,
    )

    @Throws(MtprotoException::class)
    fun registerDevice(
        handle: Long,
        tokenType: Int,
        token: String,
        secret: ByteArray,
        noMuted: Boolean,
        appSandbox: Boolean,
        otherUids: List<Long> = emptyList(),
    )

    @Throws(MtprotoException::class)
    fun unregisterDevice(
        handle: Long,
        tokenType: Int,
        token: String,
        otherUids: List<Long> = emptyList(),
    )

    @Throws(MtprotoException::class)
    fun getNotifySettings(
        handle: Long,
        peerKind: String,
        chatId: Long,
    ): NotifySettingsDto

    @Throws(MtprotoException::class)
    fun updateNotifySettings(
        handle: Long,
        peerKind: String,
        chatId: Long,
        showPreviews: Boolean?,
        silent: Boolean,
        muteUntil: Int,
        storiesMuted: Boolean,
        sound: String,
    )

    @Throws(MtprotoException::class)
    fun resetNotifySettings(handle: Long)

    /** `channels.joinChannel` or `messages.addChatUser`. `joined` is false when membership was not granted. */
    @Throws(MtprotoException::class)
    fun joinChat(
        handle: Long,
        chatId: Long,
    ): NativeJoinResult

    /** `contacts.unblock` for a user peer. */
    @Throws(MtprotoException::class)
    fun unblockUser(
        handle: Long,
        chatId: Long,
    )

    @Throws(MtprotoException::class)
    fun setContactJoinedSilent(
        handle: Long,
        silent: Boolean,
    )

    @Throws(MtprotoException::class)
    fun getNotifyExceptions(
        handle: Long,
        compareSound: Boolean,
    ): List<NotifyExceptionDto>

    @Throws(MtprotoException::class)
    fun decryptPushPayload(
        secret: ByteArray,
        payload: String,
    ): String

    @Throws(MtprotoException::class)
    fun getProfile(
        handle: Long,
        peerId: Long,
    ): ProfileDto

    @Throws(MtprotoException::class)
    fun getGroupAdminTags(
        handle: Long,
        chatId: Long,
    ): String

    /** `messages.getSearchCounters` counts per filter, as compact JSON. */
    @Throws(MtprotoException::class)
    fun getSearchCounters(
        handle: Long,
        chatId: Long,
        filters: List<String>,
    ): String

    /** Participant page with roles, as compact JSON. */
    @Throws(MtprotoException::class)
    fun getParticipants(
        handle: Long,
        chatId: Long,
        filter: String,
        query: String,
        offset: Int,
        limit: Int,
    ): String

    /** Groups and channels shared with a user, as compact JSON. */
    @Throws(MtprotoException::class)
    fun getCommonChats(
        handle: Long,
        userId: Long,
        maxId: Long,
        limit: Int,
    ): String

    @Throws(MtprotoException::class)
    fun startUpdates(handle: Long)

    fun suspendSettledBackgroundUpdates(handle: Long): Long? = null

    fun requestBackgroundUpdateDifference(handle: Long): Boolean = false

    /**
     * Offscreen channels use `messages.getPeerDialogs`. The open chat stays on
     * channel difference through the native history cursor.
     */
    fun updateLazySyncConfig(
        handle: Long,
        lazy: Boolean,
        exceptions: List<Long>,
    ) = Unit

    @Throws(MtprotoException::class)
    fun clearActiveDialog(handle: Long) = Unit

    fun setVisibleUpdateDialog(handle: Long, peerId: Long?) = Unit

    @Throws(MtprotoException::class)
    fun drainUpdates(handle: Long): List<UpdateEventDto>

    @Throws(MtprotoException::class)
    fun drainUpdateBatches(handle: Long): UpdateDrainDto =
        UpdateDrainDto(
            batches = emptyList(),
            liveEvents = drainUpdates(handle),
            replayRequired = false,
        )

    @Throws(MtprotoException::class)
    fun pendingUpdateBatches(handle: Long): List<UpdateBatchDto> = emptyList()

    @Throws(MtprotoException::class)
    fun acknowledgeUpdateBatch(
        handle: Long,
        accountGeneration: Long,
        batchId: Long,
    ) = Unit

    @Throws(MtprotoException::class)
    fun downloadMessageMediaChecked(
        handle: Long,
        chatId: Long,
        messageId: Int,
        destPath: String,
        expectedCacheKey: String,
        kind: String,
        offset: Long?,
    ): String = throw MtprotoException.Message("checked media download unavailable")

    @Throws(MtprotoException::class)
    fun downloadMessageMedia(
        handle: Long,
        chatId: Long,
        messageId: Int,
        destPath: String,
    ): String

    fun downloadMessageMediaChunk(
        handle: Long,
        chatId: Long,
        messageId: Int,
        destPath: String,
        offset: Long,
    ): String = throw MtprotoException.Message("media streaming unavailable")

    @Throws(MtprotoException::class)
    fun downloadMessageThumb(
        handle: Long,
        chatId: Long,
        messageId: Int,
        destPath: String,
    ): String = downloadMessageMedia(handle, chatId, messageId, destPath)

    fun peekMessageInlineThumb(
        handle: Long,
        chatId: Long,
        messageId: Int,
    ): ByteArray? = null

    fun peekPeerInlineThumb(
        handle: Long,
        peerId: Long,
    ): ByteArray? = null

    @Throws(MtprotoException::class)
    fun downloadMessageDisplay(
        handle: Long,
        chatId: Long,
        messageId: Int,
        destPath: String,
    ): String = downloadMessageMedia(handle, chatId, messageId, destPath)

    @Throws(MtprotoException::class)
    fun downloadCustomEmoji(
        handle: Long,
        documentId: Long,
        destPath: String,
    ): String = throw MtprotoException.Message("custom emoji requires native rebuild")

    @Throws(MtprotoException::class)
    fun getStickerPack(
        handle: Long,
        documentId: Long,
    ): StickerPackDto = throw MtprotoException.Message("sticker pack requires native rebuild")

    @Throws(MtprotoException::class)
    fun getStickerSet(
        handle: Long,
        setId: Long,
        accessHash: Long,
    ): StickerPackDto = throw MtprotoException.Message("sticker set requires native rebuild")

    @Throws(MtprotoException::class)
    fun getAllStickers(
        handle: Long,
        hash: Long,
    ): StickerCatalogDto = throw MtprotoException.Message("sticker catalog requires native rebuild")

    @Throws(MtprotoException::class)
    fun getEmojiStickers(
        handle: Long,
        hash: Long,
    ): StickerCatalogDto = throw MtprotoException.Message("emoji stickers require native rebuild")

    @Throws(MtprotoException::class)
    fun getStickers(
        handle: Long,
        emoticon: String,
        hash: Long,
    ): StickerListDto = throw MtprotoException.Message("sticker suggestions require native rebuild")

    @Throws(MtprotoException::class)
    fun resolveUsername(
        handle: Long,
        username: String,
    ): ResolvedPeerDto = throw MtprotoException.Message("resolve username requires native rebuild")

    @Throws(MtprotoException::class)
    fun getInlineBotResults(
        handle: Long,
        chatId: Long,
        botId: Long,
        query: String,
        offset: String,
    ): InlineBotResultsDto = throw MtprotoException.Message("inline bots require native rebuild")

    @Throws(MtprotoException::class)
    fun sendInlineBotResult(
        handle: Long,
        chatId: Long,
        queryId: Long,
        resultId: String,
        replyToMsgId: Int,
        topMsgId: Int,
    ): MessageDto = throw MtprotoException.Message("inline send requires native rebuild")

    @Throws(MtprotoException::class)
    fun getSavedGifs(handle: Long): List<SavedGifDto> = throw MtprotoException.Message("saved gifs requires native rebuild")

    @Throws(MtprotoException::class)
    fun getBotCallbackAnswer(
        handle: Long,
        chatId: Long,
        messageId: Int,
        dataHex: String,
    ): BotCallbackAnswerDto = throw MtprotoException.Message("bot callback requires native rebuild")

    @Throws(MtprotoException::class)
    fun toggleTodoCompleted(
        handle: Long,
        chatId: Long,
        messageId: Int,
        completed: List<Int>,
        incompleted: List<Int>,
    ): Unit = throw MtprotoException.Message("todo toggle requires native rebuild")

    @Throws(MtprotoException::class)
    fun editLiveLocation(
        handle: Long,
        chatId: Long,
        messageId: Int,
        latitude: Double?,
        longitude: Double?,
        heading: Int?,
        stopped: Boolean,
    ): Unit = throw UnsupportedOperationException("editLiveLocation")

    fun sendLocation(
        handle: Long,
        chatId: Long,
        latitude: Double,
        longitude: Double,
        livePeriodSeconds: Int,
        heading: Int,
        replyToMsgId: Int,
    ): Unit = throw MtprotoException.Message("location send requires native rebuild")

    @Throws(MtprotoException::class)
    fun removeChecklistItem(
        handle: Long,
        chatId: Long,
        messageId: Int,
        edit: uniffi.monogram_mtproto.ChecklistTextEditDto,
    ): Unit = throw UnsupportedOperationException("removeChecklistItem")

    fun editChecklistText(
        handle: Long,
        chatId: Long,
        messageId: Int,
        edit: uniffi.monogram_mtproto.ChecklistTextEditDto,
    ): Unit = throw UnsupportedOperationException("editChecklistText")

    fun editChecklistTitle(
        handle: Long,
        chatId: Long,
        messageId: Int,
        title: String,
    ): Unit = throw MtprotoException.Message("checklist editing unavailable")

    fun closePoll(
        handle: Long,
        chatId: Long,
        messageId: Int,
    ): Unit = throw MtprotoException.Message("poll close requires native rebuild")

    fun sendPollVote(
        handle: Long,
        chatId: Long,
        messageId: Int,
        options: List<ByteArray>,
    ): Unit = throw MtprotoException.Message("poll vote requires native rebuild")

    @Throws(MtprotoException::class)
    fun appendTodoItems(
        handle: Long,
        chatId: Long,
        messageId: Int,
        firstId: Int,
        titles: List<String>,
    ): Unit = throw MtprotoException.Message("checklist append requires native rebuild")

    @Throws(MtprotoException::class)
    fun sendSavedGif(
        handle: Long,
        chatId: Long,
        documentId: Long,
        replyToMsgId: Int,
        topMsgId: Int = 0,
    ): MessageDto = throw MtprotoException.Message("saved gifs requires native rebuild")

    @Throws(MtprotoException::class)
    fun sendSticker(
        handle: Long,
        chatId: Long,
        setId: Long,
        accessHash: Long,
        documentId: Long,
        replyToMsgId: Int,
        topMsgId: Int,
        randomId: Long,
    ): MessageDto = throw MtprotoException.Message("sending stickers requires native rebuild")

    @Throws(MtprotoException::class)
    fun sendReaction(
        handle: Long,
        chatId: Long,
        messageId: Int,
        emoticon: String,
        documentId: Long,
    ): Unit = throw MtprotoException.Message("reactions require native rebuild")

    @Throws(MtprotoException::class)
    fun getDiscussionMessage(
        handle: Long,
        chatId: Long,
        messageId: Int,
    ): DiscussionDto = throw MtprotoException.Message("discussion requires native rebuild")

    @Throws(MtprotoException::class)
    fun getRecentReactions(handle: Long): List<ReactionChoiceDto> = throw MtprotoException.Message("reactions require native rebuild")

    @Throws(MtprotoException::class)
    fun animatedEmojiMax(handle: Long): Int = 0

    @Throws(MtprotoException::class)
    fun customEmojiIsFree(
        handle: Long,
        documentId: Long,
    ): Boolean = false

    @Throws(MtprotoException::class)
    fun getUpdatesState(handle: Long): UpdatesStateDto

    /** Manual/auto translation availability plus per-peer restrictions. */
    @Throws(MtprotoException::class)
    fun getTextToolsAvailability(
        handle: Long,
        chatId: Long,
    ): TextToolsAvailabilityDto = throw MtprotoException.Message("text tools requires native rebuild")

    /** `translations_manual_enabled` / `translations_auto_enabled`, normalized. */
    @Throws(MtprotoException::class)
    fun getTextToolsConfig(handle: Long): TextToolsConfigDto = throw MtprotoException.Message("text tools requires native rebuild")

    @Throws(MtprotoException::class)
    fun translateMessageTexts(
        handle: Long,
        chatId: Long,
        messageIds: List<Int>,
        toLang: String,
    ): List<TextToolTextDto> = throw MtprotoException.Message("text tools requires native rebuild")

    @Throws(MtprotoException::class)
    fun translateTexts(
        handle: Long,
        texts: List<TextToolTextDto>,
        toLang: String,
    ): List<TextToolTextDto> = throw MtprotoException.Message("text tools requires native rebuild")

    @Throws(MtprotoException::class)
    fun summarizeMessageText(
        handle: Long,
        chatId: Long,
        messageId: Int,
        toLang: String?,
        tone: String? = null,
    ): TextToolTextDto = throw MtprotoException.Message("text tools requires native rebuild")

    @Throws(MtprotoException::class)
    fun composeTextWithAi(
        handle: Long,
        text: TextToolTextDto,
        proofread: Boolean,
        emojify: Boolean,
        toLang: String?,
        tone: String?,
    ): AiTextResultDto = throw MtprotoException.Message("text tools requires native rebuild")

    @Throws(MtprotoException::class)
    fun getAiTextTones(handle: Long): List<AiTextToneDto> = throw MtprotoException.Message("text tools requires native rebuild")

    @Throws(MtprotoException::class)
    fun togglePeerTextTranslations(
        handle: Long,
        chatId: Long,
        disabled: Boolean,
    ): Unit = throw MtprotoException.Message("text tools requires native rebuild")

    @Throws(MtprotoException::class)
    fun createAiTextTone(
        handle: Long,
        title: String,
        prompt: String,
        emojiId: Long,
        displayAuthor: Boolean,
    ): AiTextToneDto = throw MtprotoException.Message("text tools requires native rebuild")

    @Throws(MtprotoException::class)
    fun updateAiTextTone(
        handle: Long,
        key: String,
        title: String,
        prompt: String,
        emojiId: Long,
        displayAuthor: Boolean,
    ): AiTextToneDto = throw MtprotoException.Message("text tools requires native rebuild")

    @Throws(MtprotoException::class)
    fun saveAiTextTone(
        handle: Long,
        key: String,
        unsave: Boolean,
    ): Unit = throw MtprotoException.Message("text tools requires native rebuild")

    @Throws(MtprotoException::class)
    fun deleteAiTextTone(
        handle: Long,
        key: String,
    ): Unit = throw MtprotoException.Message("text tools requires native rebuild")

    @Throws(MtprotoException::class)
    fun getAiTextTone(
        handle: Long,
        key: String,
    ): AiTextToneDto = throw MtprotoException.Message("text tools requires native rebuild")

    @Throws(MtprotoException::class)
    fun getAiTextToneExample(
        handle: Long,
        key: String,
    ): TextToolTextDto = throw MtprotoException.Message("text tools requires native rebuild")

    object Stub : MtprotoNative by MtprotoNativeStub

    object UniFfi : MtprotoNative by MtprotoNativeUniFfi
}
