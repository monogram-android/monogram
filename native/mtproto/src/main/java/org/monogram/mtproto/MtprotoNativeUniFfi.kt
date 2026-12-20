package org.monogram.mtproto

import uniffi.monogram_mtproto.AiTextResultDto
import uniffi.monogram_mtproto.AiTextToneDto
import uniffi.monogram_mtproto.AuthCodeSent
import uniffi.monogram_mtproto.AuthSignedIn
import uniffi.monogram_mtproto.BotCallbackAnswerDto
import uniffi.monogram_mtproto.ChatDto
import uniffi.monogram_mtproto.ContactsSearchDto
import uniffi.monogram_mtproto.DialogsPageDto
import uniffi.monogram_mtproto.DiscussionDto
import uniffi.monogram_mtproto.FolderDto
import uniffi.monogram_mtproto.ForumTopicsPageDto
import uniffi.monogram_mtproto.GlobalMessageSearchDto
import uniffi.monogram_mtproto.InitConnectionInfo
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
import uniffi.monogram_mtproto.uniffiEnsureInitialized
import java.io.File
import uniffi.monogram_mtproto.acceptLoginToken as nativeAcceptLoginToken
import uniffi.monogram_mtproto.acknowledgeUpdateBatch as nativeAcknowledgeUpdateBatch
import uniffi.monogram_mtproto.animatedEmojiMax as nativeAnimatedEmojiMax
import uniffi.monogram_mtproto.apiLayer as nativeApiLayer
import uniffi.monogram_mtproto.appendTodoItems as nativeAppendTodoItems
import uniffi.monogram_mtproto.checkPassword as nativeCheckPassword
import uniffi.monogram_mtproto.clearActiveDialog as nativeClearActiveDialog
import uniffi.monogram_mtproto.setVisibleUpdateDialog as nativeSetVisibleUpdateDialog
import uniffi.monogram_mtproto.clearProxy as nativeClearProxy
import uniffi.monogram_mtproto.clientApiId as nativeClientApiId
import uniffi.monogram_mtproto.clientExists as nativeClientExists
import uniffi.monogram_mtproto.clientUsesTestDc as nativeClientUsesTestDc
import uniffi.monogram_mtproto.composeTextWithAi as nativeComposeTextWithAi
import uniffi.monogram_mtproto.connect as nativeConnect
import uniffi.monogram_mtproto.contactsSearch as nativeContactsSearch
import uniffi.monogram_mtproto.createAiTextTone as nativeCreateAiTextTone
import uniffi.monogram_mtproto.createEncryptedClient as nativeCreateEncryptedClient
import uniffi.monogram_mtproto.customEmojiIsFree as nativeCustomEmojiIsFree
import uniffi.monogram_mtproto.decryptPushPayload as nativeDecryptPushPayload
import uniffi.monogram_mtproto.deleteAiTextTone as nativeDeleteAiTextTone
import uniffi.monogram_mtproto.deleteFolder as nativeDeleteFolder
import uniffi.monogram_mtproto.deleteMessage as nativeDeleteMessage
import uniffi.monogram_mtproto.destroyClient as nativeDestroyClient
import uniffi.monogram_mtproto.downloadCustomEmoji as nativeDownloadCustomEmoji
import uniffi.monogram_mtproto.downloadMessageMedia as nativeDownloadMessageMedia
import uniffi.monogram_mtproto.downloadMessageThumb as nativeDownloadMessageThumb
import uniffi.monogram_mtproto.drainUpdates as nativeDrainUpdates
import uniffi.monogram_mtproto.editForumTopicHidden as nativeEditForumTopicHidden
import uniffi.monogram_mtproto.editTextMessage as nativeEditTextMessage
import uniffi.monogram_mtproto.forwardMessages as nativeForwardMessages
import uniffi.monogram_mtproto.getAiTextTone as nativeGetAiTextTone
import uniffi.monogram_mtproto.getAiTextToneExample as nativeGetAiTextToneExample
import uniffi.monogram_mtproto.getAiTextTones as nativeGetAiTextTones
import uniffi.monogram_mtproto.getAllStickers as nativeGetAllStickers
import uniffi.monogram_mtproto.getBotCallbackAnswer as nativeGetBotCallbackAnswer
import uniffi.monogram_mtproto.getChats as nativeGetChats
import uniffi.monogram_mtproto.getChatsPage as nativeGetChatsPage
import uniffi.monogram_mtproto.getCommonChats as nativeGetCommonChats
import uniffi.monogram_mtproto.getDeviceSessions as nativeGetDeviceSessions
import uniffi.monogram_mtproto.getDiscussionMessage as nativeGetDiscussionMessage
import uniffi.monogram_mtproto.getEmojiStickers as nativeGetEmojiStickers
import uniffi.monogram_mtproto.getFolderDialogs as nativeGetFolderDialogs
import uniffi.monogram_mtproto.getFolders as nativeGetFolders
import uniffi.monogram_mtproto.getForumTopics as nativeGetForumTopics
import uniffi.monogram_mtproto.getForumTopicsById as nativeGetForumTopicsById
import uniffi.monogram_mtproto.getGroupAdminTags as nativeGetGroupAdminTags
import uniffi.monogram_mtproto.getHistory as nativeGetHistory
import uniffi.monogram_mtproto.getHistoryPage as nativeGetHistoryPage
import uniffi.monogram_mtproto.getInlineBotResults as nativeGetInlineBotResults
import uniffi.monogram_mtproto.getMessageReactionsList as nativeGetMessageReactionsList
import uniffi.monogram_mtproto.getMessageReadParticipants as nativeGetMessageReadParticipants
import uniffi.monogram_mtproto.getNotifyExceptions as nativeGetNotifyExceptions
import uniffi.monogram_mtproto.getNotifySettings as nativeGetNotifySettings
import uniffi.monogram_mtproto.getOutboxReadDate as nativeGetOutboxReadDate
import uniffi.monogram_mtproto.getParticipants as nativeGetParticipants
import uniffi.monogram_mtproto.getPinnedMessages as nativeGetPinnedMessages
import uniffi.monogram_mtproto.getPollVotes as nativeGetPollVotes
import uniffi.monogram_mtproto.getProfile as nativeGetProfile
import uniffi.monogram_mtproto.getReadReceiptConfig as nativeGetReadReceiptConfig
import uniffi.monogram_mtproto.getRecentReactions as nativeGetRecentReactions
import uniffi.monogram_mtproto.getReplies as nativeGetReplies
import uniffi.monogram_mtproto.getSavedGifs as nativeGetSavedGifs
import uniffi.monogram_mtproto.getSearchCounters as nativeGetSearchCounters
import uniffi.monogram_mtproto.getStickerPack as nativeGetStickerPack
import uniffi.monogram_mtproto.getStickerSet as nativeGetStickerSet
import uniffi.monogram_mtproto.getStickers as nativeGetStickers
import uniffi.monogram_mtproto.getTextToolsAvailability as nativeGetTextToolsAvailability
import uniffi.monogram_mtproto.getTextToolsConfig as nativeGetTextToolsConfig
import uniffi.monogram_mtproto.getUnreadMentions as nativeGetUnreadMentions
import uniffi.monogram_mtproto.getUnreadReactions as nativeGetUnreadReactions
import uniffi.monogram_mtproto.getUpdatesState as nativeGetUpdatesState
import uniffi.monogram_mtproto.getWebPage as nativeGetWebPage
import uniffi.monogram_mtproto.getWebPagePreview as nativeGetWebPagePreview
import uniffi.monogram_mtproto.isAuthorized as nativeIsAuthorized
import uniffi.monogram_mtproto.joinChat as nativeJoinChat
import uniffi.monogram_mtproto.libraryVersion as nativeLibraryVersion
import uniffi.monogram_mtproto.loadMoreChats as nativeLoadMoreChats
import uniffi.monogram_mtproto.loadMoreChatsPage as nativeLoadMoreChatsPage
import uniffi.monogram_mtproto.logout as nativeLogout
import uniffi.monogram_mtproto.markDialogUnread as nativeMarkDialogUnread
import uniffi.monogram_mtproto.peekMessageInlineThumb as nativePeekMessageInlineThumb
import uniffi.monogram_mtproto.peekPeerInlineThumb as nativePeekPeerInlineThumb
import uniffi.monogram_mtproto.pendingUpdateBatches as nativePendingUpdateBatches
import uniffi.monogram_mtproto.pingProxy as nativePingProxy
import uniffi.monogram_mtproto.readDiscussion as nativeReadDiscussion
import uniffi.monogram_mtproto.readHistory as nativeReadHistory
import uniffi.monogram_mtproto.readMentions as nativeReadMentions
import uniffi.monogram_mtproto.readMessageContents as nativeReadMessageContents
import uniffi.monogram_mtproto.readReactions as nativeReadReactions
import uniffi.monogram_mtproto.registerDevice as nativeRegisterDevice
import uniffi.monogram_mtproto.replaceUploadedMedia as nativeReplaceUploadedMedia
import uniffi.monogram_mtproto.requestBackgroundUpdateDifference as nativeRequestBackgroundUpdateDifference
import uniffi.monogram_mtproto.resendAuthCode as nativeResendAuthCode
import uniffi.monogram_mtproto.resetNotifySettings as nativeResetNotifySettings
import uniffi.monogram_mtproto.resolveUsername as nativeResolveUsername
import uniffi.monogram_mtproto.revokeDeviceSession as nativeRevokeDeviceSession
import uniffi.monogram_mtproto.saveAiTextTone as nativeSaveAiTextTone
import uniffi.monogram_mtproto.searchGlobal as nativeSearchGlobal
import uniffi.monogram_mtproto.searchMessages as nativeSearchMessages
import uniffi.monogram_mtproto.searchMessagesFiltered as nativeSearchMessagesFiltered
import uniffi.monogram_mtproto.searchMessagesPage as nativeSearchMessagesPage
import uniffi.monogram_mtproto.sendAuthCode as nativeSendAuthCode
import uniffi.monogram_mtproto.sendInlineBotResult as nativeSendInlineBotResult
import uniffi.monogram_mtproto.sendLocation as nativeSendLocation
import uniffi.monogram_mtproto.sendPhotoMessage as nativeSendPhotoMessage
import uniffi.monogram_mtproto.sendPollVote as nativeSendPollVote
import uniffi.monogram_mtproto.sendReaction as nativeSendReaction
import uniffi.monogram_mtproto.sendSavedGif as nativeSendSavedGif
import uniffi.monogram_mtproto.sendSticker as nativeSendSticker
import uniffi.monogram_mtproto.sendTextMessage as nativeSendTextMessage
import uniffi.monogram_mtproto.sendUploadedAlbum as nativeSendUploadedAlbum
import uniffi.monogram_mtproto.sendUploadedAlbumWithOptions as nativeSendUploadedAlbumWithOptions
import uniffi.monogram_mtproto.sendUploadedMedia as nativeSendUploadedMedia
import uniffi.monogram_mtproto.sendUploadedMediaWithOptions as nativeSendUploadedMediaWithOptions
import uniffi.monogram_mtproto.setClientTestDc as nativeSetClientTestDc
import uniffi.monogram_mtproto.setContactJoinedSilent as nativeSetContactJoinedSilent
import uniffi.monogram_mtproto.setInitConnectionInfo as nativeSetInitConnectionInfo
import uniffi.monogram_mtproto.setProxy as nativeSetProxy
import uniffi.monogram_mtproto.setTransportMode as nativeSetTransportMode
import uniffi.monogram_mtproto.setTyping as nativeSetTyping
import uniffi.monogram_mtproto.signIn as nativeSignIn
import uniffi.monogram_mtproto.startUpdates as nativeStartUpdates
import uniffi.monogram_mtproto.summarizeMessageText as nativeSummarizeMessageText
import uniffi.monogram_mtproto.suspendSettledBackgroundUpdates as nativeSuspendSettledBackgroundUpdates
import uniffi.monogram_mtproto.togglePeerTextTranslations as nativeTogglePeerTextTranslations
import uniffi.monogram_mtproto.toggleTodoCompleted as nativeToggleTodoCompleted
import uniffi.monogram_mtproto.translateMessageTexts as nativeTranslateMessageTexts
import uniffi.monogram_mtproto.translateTexts as nativeTranslateTexts
import uniffi.monogram_mtproto.unblockUser as nativeUnblockUser
import uniffi.monogram_mtproto.unregisterDevice as nativeUnregisterDevice
import uniffi.monogram_mtproto.updateAiTextTone as nativeUpdateAiTextTone
import uniffi.monogram_mtproto.updateFolder as nativeUpdateFolder
import uniffi.monogram_mtproto.updateFolderOrder as nativeUpdateFolderOrder
import uniffi.monogram_mtproto.updateLazySyncConfig as nativeUpdateLazySyncConfig
import uniffi.monogram_mtproto.updateNotifySettings as nativeUpdateNotifySettings
import uniffi.monogram_mtproto.updateStatus as nativeUpdateStatus

object MtprotoNativeUniFfi : MtprotoNative {
    override fun getDeviceSessions(handle: Long) = nativeGetDeviceSessions(handle.toULong())

    override fun acceptLoginToken(
        handle: Long,
        token: ByteArray,
    ) = nativeAcceptLoginToken(handle.toULong(), token)

    override fun revokeDeviceSession(
        handle: Long,
        hash: Long,
    ) = nativeRevokeDeviceSession(handle.toULong(), hash)

    override fun passkeysEnabled(handle: Long) = uniffi.monogram_mtproto.passkeysEnabled(handle.toULong())

    override fun initPasskeyLogin(handle: Long) = uniffi.monogram_mtproto.initPasskeyLogin(handle.toULong())

    override fun finishPasskeyLogin(
        handle: Long,
        credential: uniffi.monogram_mtproto.PasskeyCredentialDto,
        dcId: Int,
        authKeyId: Long,
    ) = uniffi.monogram_mtproto.finishPasskeyLogin(handle.toULong(), credential, dcId, authKeyId)

    override fun initPasskeyRegistration(handle: Long) = uniffi.monogram_mtproto.initPasskeyRegistration(handle.toULong())

    override fun registerPasskey(
        handle: Long,
        credential: uniffi.monogram_mtproto.PasskeyCredentialDto,
    ) = uniffi.monogram_mtproto.registerPasskey(handle.toULong(), credential)

    override fun getPasskeys(handle: Long) = uniffi.monogram_mtproto.getPasskeys(handle.toULong())

    override fun deletePasskey(
        handle: Long,
        id: String,
    ) = uniffi.monogram_mtproto.deletePasskey(handle.toULong(), id)

    override fun exportLoginToken(handle: Long) = uniffi.monogram_mtproto.exportLoginToken(handle.toULong())

    override fun pollLoginToken(handle: Long) = uniffi.monogram_mtproto.pollLoginToken(handle.toULong())

    override fun downloadMessageMediaChecked(
        handle: Long,
        chatId: Long,
        messageId: Int,
        destPath: String,
        expectedCacheKey: String,
        kind: String,
        offset: Long?,
    ): String =
        uniffi.monogram_mtproto.downloadMessageMediaChecked(
            handle.toULong(),
            chatId,
            messageId,
            destPath,
            expectedCacheKey,
            kind,
            offset,
        )

    override fun downloadMessageMediaChunk(
        handle: Long,
        chatId: Long,
        messageId: Int,
        destPath: String,
        offset: Long,
    ): String =
        uniffi.monogram_mtproto.downloadMessageMediaChunk(
            handle.toULong(),
            chatId,
            messageId,
            destPath,
            offset,
        )

    override fun createRequestControl(): Long = uniffi.monogram_mtproto.createRequestControl().toLong()

    override fun bindRequestControl(id: Long): Long = uniffi.monogram_mtproto.bindRequestControl(id.toULong()).toLong()

    override fun cancelRequestControl(id: Long) = uniffi.monogram_mtproto.cancelRequestControl(id.toULong())

    override fun promoteRequestControl(
        id: Long,
        dispatchClass: Int,
    ) = uniffi.monogram_mtproto.promoteRequestControl(id.toULong(), dispatchClass)

    override fun releaseRequestControl(id: Long) = uniffi.monogram_mtproto.releaseRequestControl(id.toULong())

    override fun setDispatchClass(classId: Int) = uniffi.monogram_mtproto.setDispatchClass(classId)

    override fun setDownloadConcurrency(
        lanes: Int,
        parts: Int,
    ) = uniffi.monogram_mtproto.setDownloadConcurrency(lanes, parts)

    override fun downloadConcurrency(): List<Int> = uniffi.monogram_mtproto.downloadConcurrency()

    override fun setFilePartKib(kib: Int) = uniffi.monogram_mtproto.setFilePartKib(kib)

    override fun setDownloadChunkKib(kib: Int) = uniffi.monogram_mtproto.setDownloadChunkKib(kib)

    override fun downloadChunkKib(): Int = uniffi.monogram_mtproto.downloadChunkKib()

    override fun setDownloadProgressListener(listener: ((String, Long, Long) -> Unit)?) {
        val cb = listener ?: return
        uniffi.monogram_mtproto.setDownloadProgressListener(
            object : uniffi.monogram_mtproto.DownloadProgressListener {
                override fun onProgress(
                    path: String,
                    downloaded: Long,
                    total: Long,
                ) {
                    cb(path, downloaded, total)
                }
            },
        )
    }

    init {
        uniffiEnsureInitialized()
    }

    override fun setTransportMode(mode: String) = nativeSetTransportMode(mode)

    override fun setProxy(
        kind: String,
        host: String,
        port: Int,
        username: String?,
        password: String?,
        secret: ByteArray,
    ) = nativeSetProxy(kind, host, port.toUShort(), username, password, secret)

    override fun pingProxy(
        kind: String,
        host: String,
        port: Int,
        username: String?,
        password: String?,
        secret: ByteArray,
    ): Long = nativePingProxy(kind, host, port.toUShort(), username, password, secret)

    override fun clearProxy() = nativeClearProxy()

    override fun libraryVersion(): String = nativeLibraryVersion()

    override fun apiLayer(): Int = nativeApiLayer().toInt()

    override fun setInitConnectionInfo(
        deviceModel: String,
        systemVersion: String,
        appVersion: String,
        systemLangCode: String,
        langPack: String,
        langCode: String,
    ) = nativeSetInitConnectionInfo(
        InitConnectionInfo(
            deviceModel = deviceModel,
            systemVersion = systemVersion,
            appVersion = appVersion,
            systemLangCode = systemLangCode,
            langPack = langPack,
            langCode = langCode,
        ),
    )

    override fun perfSetEnabled(enabled: Boolean) = uniffi.monogram_mtproto.perfSetEnabled(enabled)

    override fun perfSnapshot(reset: Boolean): String = uniffi.monogram_mtproto.perfSnapshot(reset)

    override fun createClient(
        apiId: Int,
        apiHash: String,
        sessionPath: String,
    ): Long {
        val key =
            try {
                SessionKeyStore.loadOrCreate(sessionPath)
            } catch (_: Exception) {
                throw MtprotoException.Message("session key unavailable")
            }
        return try {
            nativeCreateEncryptedClient(
                apiId,
                apiHash,
                File(sessionPath).canonicalPath,
                key,
            ).toLong()
        } finally {
            key.fill(0)
        }
    }

    override fun setTestDc(
        handle: Long,
        enabled: Boolean,
    ) {
        nativeSetClientTestDc(handle.toULong(), enabled)
    }

    override fun usesTestDc(handle: Long): Boolean = nativeClientUsesTestDc(handle.toULong())

    override fun isAuthorized(handle: Long): Boolean = nativeIsAuthorized(handle.toULong())

    override fun connect(handle: Long) {
        nativeConnect(handle.toULong())
    }

    override fun destroyClient(handle: Long) {
        nativeDestroyClient(handle.toULong())
    }

    override fun clientExists(handle: Long): Boolean = nativeClientExists(handle.toULong())

    override fun clientApiId(handle: Long): Int = nativeClientApiId(handle.toULong())

    override fun sendAuthCode(
        handle: Long,
        phone: String,
    ): AuthCodeSent = nativeSendAuthCode(handle.toULong(), phone)

    override fun resendAuthCode(
        handle: Long,
        phone: String,
        phoneCodeHash: String,
    ): AuthCodeSent = nativeResendAuthCode(handle.toULong(), phone, phoneCodeHash)

    override fun signIn(
        handle: Long,
        phone: String,
        phoneCodeHash: String,
        phoneCode: String,
    ): AuthSignedIn = nativeSignIn(handle.toULong(), phone, phoneCodeHash, phoneCode)

    override fun checkPassword(
        handle: Long,
        password: String,
    ): AuthSignedIn = nativeCheckPassword(handle.toULong(), password)

    override fun logout(handle: Long) {
        nativeLogout(handle.toULong())
    }

    override fun getChats(handle: Long): List<ChatDto> = nativeGetChats(handle.toULong())

    override fun getChatsPage(handle: Long): DialogsPageDto = nativeGetChatsPage(handle.toULong())

    override fun getWallpapers(
        handle: Long,
        hash: Long,
    ) = uniffi.monogram_mtproto.getWallpapers(handle.toULong(), hash)

    override fun downloadWallpaper(
        handle: Long,
        id: Long,
        accessHash: Long,
        destPath: String,
    ) = uniffi.monogram_mtproto.downloadWallpaper(handle.toULong(), id, accessHash, destPath)

    override fun getWebPage(
        handle: Long,
        url: String,
        hash: Int,
    ): InstantViewDto = nativeGetWebPage(handle.toULong(), url, hash)

    override fun getWebPagePreview(
        handle: Long,
        message: String,
    ): InstantViewDto = nativeGetWebPagePreview(handle.toULong(), message)

    override fun getFolders(handle: Long): List<FolderDto> = nativeGetFolders(handle.toULong())

    override fun getFolderDialogs(
        handle: Long,
        ids: List<Long>,
    ): List<ChatDto> = nativeGetFolderDialogs(handle.toULong(), ids)

    override fun updateFolder(
        handle: Long,
        folder: FolderDto,
    ) = nativeUpdateFolder(handle.toULong(), folder)

    override fun deleteFolder(
        handle: Long,
        id: Int,
    ) = nativeDeleteFolder(handle.toULong(), id)

    override fun updateFolderOrder(
        handle: Long,
        order: List<Int>,
    ) = nativeUpdateFolderOrder(handle.toULong(), order)

    override fun getHistory(
        handle: Long,
        chatId: Long,
        limit: Int,
    ): List<MessageDto> = nativeGetHistory(handle.toULong(), chatId, limit)

    override fun getMessage(
        handle: Long,
        chatId: Long,
        messageId: Int,
    ): MessageDto? = uniffi.monogram_mtproto.getMessage(handle.toULong(), chatId, messageId)

    override fun getHistoryPage(
        handle: Long,
        chatId: Long,
        limit: Int,
        offsetId: Int,
        offsetDate: Int,
        addOffset: Int,
    ) = nativeGetHistoryPage(handle.toULong(), chatId, limit, offsetId, offsetDate, addOffset)

    override fun getReplies(
        handle: Long,
        chatId: Long,
        msgId: Int,
        limit: Int,
        offsetId: Int,
        addOffset: Int,
    ): List<MessageDto> = nativeGetReplies(handle.toULong(), chatId, msgId, limit, offsetId, addOffset)

    override fun getNewerHistoryPage(
        handle: Long,
        chatId: Long,
        limit: Int,
        offsetId: Int,
    ) = uniffi.monogram_mtproto.getNewerHistoryPage(handle.toULong(), chatId, limit, offsetId)

    override fun getNewerRepliesPage(
        handle: Long,
        chatId: Long,
        msgId: Int,
        limit: Int,
        offsetId: Int,
    ) = uniffi.monogram_mtproto.getNewerRepliesPage(handle.toULong(), chatId, msgId, limit, offsetId)

    override fun getForumTopics(
        handle: Long,
        chatId: Long,
        offsetDate: Int,
        offsetId: Int,
        offsetTopic: Int,
        limit: Int,
    ): ForumTopicsPageDto = nativeGetForumTopics(handle.toULong(), chatId, offsetDate, offsetId, offsetTopic, limit)

    override fun getForumTopicsById(
        handle: Long,
        chatId: Long,
        topicIds: List<Int>,
    ): ForumTopicsPageDto = nativeGetForumTopicsById(handle.toULong(), chatId, topicIds)

    override fun editForumTopicHidden(
        handle: Long,
        chatId: Long,
        topicId: Int,
        hidden: Boolean,
    ) {
        nativeEditForumTopicHidden(handle.toULong(), chatId, topicId, hidden)
    }

    override fun loadMoreChats(
        handle: Long,
        offsetDate: Int,
        offsetId: Int,
        offsetPeerId: Long,
        folderId: Int,
    ): List<ChatDto> = nativeLoadMoreChats(handle.toULong(), offsetDate, offsetId, offsetPeerId, folderId)

    override fun loadMoreChatsPage(
        handle: Long,
        offsetDate: Int,
        offsetId: Int,
        offsetPeerId: Long,
        folderId: Int,
    ): DialogsPageDto = nativeLoadMoreChatsPage(handle.toULong(), offsetDate, offsetId, offsetPeerId, folderId)

    override fun searchMessages(
        handle: Long,
        chatId: Long,
        query: String,
        limit: Int,
    ): List<MessageDto> = nativeSearchMessages(handle.toULong(), chatId, query, limit)

    override fun searchMessagesFiltered(
        handle: Long,
        chatId: Long,
        query: String,
        filter: String,
        offsetId: Int,
        addOffset: Int,
        limit: Int,
    ): List<MessageDto> =
        nativeSearchMessagesFiltered(
            handle.toULong(),
            chatId,
            query,
            filter,
            offsetId,
            addOffset,
            limit,
        )

    override fun searchMessagesPage(
        handle: Long,
        chatId: Long,
        query: String,
        filter: String,
        offsetId: Int,
        addOffset: Int,
        limit: Int,
    ): MessagesPageDto =
        nativeSearchMessagesPage(
            handle.toULong(),
            chatId,
            query,
            filter,
            offsetId,
            addOffset,
            limit,
        )

    override fun contactsSearch(
        handle: Long,
        query: String,
        limit: Int,
    ): ContactsSearchDto = nativeContactsSearch(handle.toULong(), query, limit)

    override fun searchGlobal(
        handle: Long,
        query: String,
        offsetRate: Int,
        offsetPeerId: Long,
        offsetId: Int,
        limit: Int,
        folderId: Int,
    ): GlobalMessageSearchDto =
        nativeSearchGlobal(
            handle.toULong(),
            query,
            offsetRate,
            offsetPeerId,
            offsetId,
            limit,
            folderId,
        )

    override fun getPinnedMessages(
        handle: Long,
        chatId: Long,
        limit: Int,
    ): List<MessageDto> = nativeGetPinnedMessages(handle.toULong(), chatId, limit)

    override fun getMessageReadParticipants(
        handle: Long,
        chatId: Long,
        msgId: Int,
    ): ReadParticipantsDto = nativeGetMessageReadParticipants(handle.toULong(), chatId, msgId)

    override fun getMessageReactionsPage(
        handle: Long,
        chatId: Long,
        messageId: Int,
        offset: String?,
    ) = uniffi.monogram_mtproto.getMessageReactionsPage(handle.toULong(), chatId, messageId, offset)

    override fun getPollVotesPage(
        handle: Long,
        chatId: Long,
        messageId: Int,
        offset: String?,
    ) = uniffi.monogram_mtproto.getPollVotesPage(handle.toULong(), chatId, messageId, offset)

    override fun getMessageReactionsList(
        handle: Long,
        chatId: Long,
        messageId: Int,
    ): ReactionPeersDto = nativeGetMessageReactionsList(handle.toULong(), chatId, messageId)

    override fun getPollVotes(
        handle: Long,
        chatId: Long,
        messageId: Int,
    ): PollVotersDto = nativeGetPollVotes(handle.toULong(), chatId, messageId)

    override fun getOutboxReadDate(
        handle: Long,
        chatId: Long,
        msgId: Int,
    ): OutboxReadDto = nativeGetOutboxReadDate(handle.toULong(), chatId, msgId)

    override fun getReadReceiptConfig(handle: Long): ReadReceiptConfigDto = nativeGetReadReceiptConfig(handle.toULong())

    override fun importContacts(
        handle: Long,
        contacts: List<uniffi.monogram_mtproto.ContactImportSpec>,
    ) = uniffi.monogram_mtproto.importContacts(handle.toULong(), contacts)

    override fun sendLocationWithOptions(
        handle: Long,
        chatId: Long,
        spec: uniffi.monogram_mtproto.LocationSendSpec,
        replyToMsgId: Int,
        topMsgId: Int,
        randomId: Long,
        options: uniffi.monogram_mtproto.SendOptions,
    ) = uniffi.monogram_mtproto.sendLocationWithOptions(
        handle.toULong(),
        chatId,
        spec,
        replyToMsgId,
        topMsgId,
        randomId,
        options,
    )

    override fun sendContactWithOptions(
        handle: Long,
        chatId: Long,
        spec: uniffi.monogram_mtproto.ContactSendSpec,
        replyToMsgId: Int,
        topMsgId: Int,
        randomId: Long,
        options: uniffi.monogram_mtproto.SendOptions,
    ) = uniffi.monogram_mtproto.sendContactWithOptions(
        handle.toULong(),
        chatId,
        spec,
        replyToMsgId,
        topMsgId,
        randomId,
        options,
    )

    override fun sendChecklistWithOptions(
        handle: Long,
        chatId: Long,
        spec: uniffi.monogram_mtproto.ChecklistSendSpec,
        replyToMsgId: Int,
        topMsgId: Int,
        randomId: Long,
        options: uniffi.monogram_mtproto.SendOptions,
    ) = uniffi.monogram_mtproto.sendChecklistWithOptions(
        handle.toULong(),
        chatId,
        spec,
        replyToMsgId,
        topMsgId,
        randomId,
        options,
    )

    override fun sendPollWithOptions(
        handle: Long,
        chatId: Long,
        spec: uniffi.monogram_mtproto.PollSendSpec,
        replyToMsgId: Int,
        topMsgId: Int,
        randomId: Long,
        options: uniffi.monogram_mtproto.SendOptions,
    ) = uniffi.monogram_mtproto.sendPollWithOptions(
        handle.toULong(),
        chatId,
        spec,
        replyToMsgId,
        topMsgId,
        randomId,
        options,
    )

    override fun sendDiceWithOptions(
        handle: Long,
        chatId: Long,
        emoticon: String,
        replyToMsgId: Int,
        topMsgId: Int,
        randomId: Long,
        options: uniffi.monogram_mtproto.SendOptions,
    ) = uniffi.monogram_mtproto.sendDiceWithOptions(
        handle.toULong(),
        chatId,
        emoticon,
        replyToMsgId,
        topMsgId,
        randomId,
        options,
    )

    override fun sendTextMessageWithOptions(
        handle: Long,
        chatId: Long,
        text: String,
        replyToMsgId: Int,
        entitiesJson: String?,
        topMsgId: Int,
        webpageUrl: String?,
        randomId: Long,
        options: uniffi.monogram_mtproto.SendOptions,
    ): uniffi.monogram_mtproto.OutgoingMessageResult =
        uniffi.monogram_mtproto.sendTextMessageWithOptions(
            handle.toULong(),
            chatId,
            text,
            replyToMsgId,
            entitiesJson,
            topMsgId,
            webpageUrl,
            randomId,
            options,
        )

    override fun getScheduledHistory(
        handle: Long,
        chatId: Long,
    ): List<uniffi.monogram_mtproto.ScheduledMessageDto> = uniffi.monogram_mtproto.getScheduledHistory(handle.toULong(), chatId)

    override fun getScheduledMessages(
        handle: Long,
        chatId: Long,
        ids: List<Int>,
    ): List<uniffi.monogram_mtproto.ScheduledMessageDto> = uniffi.monogram_mtproto.getScheduledMessages(handle.toULong(), chatId, ids)

    override fun sendScheduledMessages(
        handle: Long,
        chatId: Long,
        ids: List<Int>,
    ) = uniffi.monogram_mtproto.sendScheduledMessages(handle.toULong(), chatId, ids)

    override fun deleteScheduledMessages(
        handle: Long,
        chatId: Long,
        ids: List<Int>,
    ) = uniffi.monogram_mtproto.deleteScheduledMessages(handle.toULong(), chatId, ids)

    override fun editScheduledMessage(
        handle: Long,
        chatId: Long,
        messageId: Int,
        scheduleDate: Int,
        text: String?,
        entitiesJson: String?,
        noWebpage: Boolean,
    ) = uniffi.monogram_mtproto.editScheduledMessage(
        handle.toULong(),
        chatId,
        messageId,
        scheduleDate,
        text,
        entitiesJson,
        noWebpage,
    )

    override fun getCloudDrafts(handle: Long): List<uniffi.monogram_mtproto.CloudDraft> =
        uniffi.monogram_mtproto.getCloudDrafts(handle.toULong())

    override fun saveCloudDraft(
        handle: Long,
        draft: uniffi.monogram_mtproto.CloudDraft,
    ) = uniffi.monogram_mtproto.saveCloudDraft(handle.toULong(), draft)

    override fun sendTextMessage(
        handle: Long,
        chatId: Long,
        text: String,
        replyToMsgId: Int,
        entitiesJson: String?,
        topMsgId: Int,
        webpageUrl: String?,
        randomId: Long,
    ): MessageDto =
        nativeSendTextMessage(
            handle.toULong(),
            chatId,
            text,
            replyToMsgId,
            entitiesJson,
            topMsgId,
            webpageUrl,
            randomId,
        )

    override fun sendPhotoMessage(
        handle: Long,
        chatId: Long,
        path: String,
        caption: String,
        replyToMsgId: Int,
        topMsgId: Int,
        entitiesJson: String?,
    ): MessageDto =
        nativeSendPhotoMessage(
            handle.toULong(),
            chatId,
            path,
            caption,
            replyToMsgId,
            topMsgId,
            entitiesJson,
        )

    override fun replaceUploadedMedia(
        handle: Long,
        chatId: Long,
        messageId: Int,
        expectedKey: String,
        item: UploadItemDto,
    ): MessageDto = nativeReplaceUploadedMedia(handle.toULong(), chatId, messageId, expectedKey, item)

    override fun sendUploadedMedia(
        handle: Long,
        chatId: Long,
        item: UploadItemDto,
        replyToMsgId: Int,
        topMsgId: Int,
        entitiesJson: String?,
    ): MessageDto =
        nativeSendUploadedMedia(
            handle.toULong(),
            chatId,
            item,
            replyToMsgId,
            topMsgId,
            entitiesJson,
        )

    override fun sendUploadedAlbum(
        handle: Long,
        chatId: Long,
        items: List<UploadItemDto>,
        replyToMsgId: Int,
        topMsgId: Int,
    ): List<MessageDto> =
        nativeSendUploadedAlbum(
            handle.toULong(),
            chatId,
            items,
            replyToMsgId,
            topMsgId,
        )

    override fun sendUploadedMediaWithOptions(
        handle: Long,
        chatId: Long,
        item: UploadItemDto,
        replyToMsgId: Int,
        topMsgId: Int,
        entitiesJson: String?,
        options: uniffi.monogram_mtproto.SendOptions,
    ): uniffi.monogram_mtproto.OutgoingMessageResult =
        nativeSendUploadedMediaWithOptions(
            handle.toULong(),
            chatId,
            item,
            replyToMsgId,
            topMsgId,
            entitiesJson,
            options,
        )

    override fun sendUploadedAlbumWithOptions(
        handle: Long,
        chatId: Long,
        items: List<UploadItemDto>,
        replyToMsgId: Int,
        topMsgId: Int,
        options: uniffi.monogram_mtproto.SendOptions,
    ): List<uniffi.monogram_mtproto.OutgoingMessageResult> =
        nativeSendUploadedAlbumWithOptions(
            handle.toULong(),
            chatId,
            items,
            replyToMsgId,
            topMsgId,
            options,
        )

    override fun editTextMessage(
        handle: Long,
        chatId: Long,
        messageId: Int,
        text: String,
        entitiesJson: String?,
    ): MessageDto = nativeEditTextMessage(handle.toULong(), chatId, messageId, text, entitiesJson)

    override fun forwardMessages(
        handle: Long,
        fromChatId: Long,
        messageIds: List<Int>,
        toChatId: Long,
        dropAuthor: Boolean,
    ): List<MessageDto> = nativeForwardMessages(handle.toULong(), fromChatId, messageIds, toChatId, dropAuthor)

    override fun deleteMessage(
        handle: Long,
        chatId: Long,
        messageId: Int,
        revoke: Boolean,
    ) {
        nativeDeleteMessage(handle.toULong(), chatId, messageId, revoke)
    }

    override fun readHistory(
        handle: Long,
        chatId: Long,
        maxId: Int,
    ) {
        nativeReadHistory(handle.toULong(), chatId, maxId)
    }

    override fun readMessageContents(
        handle: Long,
        chatId: Long,
        messageIds: List<Int>,
    ) {
        nativeReadMessageContents(handle.toULong(), chatId, messageIds)
    }

    override fun markDialogUnread(
        handle: Long,
        chatId: Long,
        unread: Boolean,
    ) {
        nativeMarkDialogUnread(handle.toULong(), chatId, unread)
    }

    override fun getUnreadMentions(
        handle: Long,
        chatId: Long,
        offsetId: Int,
        addOffset: Int,
        limit: Int,
        topMsgId: Int,
    ): List<MessageDto> = nativeGetUnreadMentions(handle.toULong(), chatId, offsetId, addOffset, limit, topMsgId)

    override fun readMentions(
        handle: Long,
        chatId: Long,
        topMsgId: Int,
    ) {
        nativeReadMentions(handle.toULong(), chatId, topMsgId)
    }

    override fun getUnreadReactions(
        handle: Long,
        chatId: Long,
        offsetId: Int,
        addOffset: Int,
        limit: Int,
        topMsgId: Int,
    ): List<MessageDto> = nativeGetUnreadReactions(handle.toULong(), chatId, offsetId, addOffset, limit, topMsgId)

    override fun readReactions(
        handle: Long,
        chatId: Long,
        topMsgId: Int,
    ) {
        nativeReadReactions(handle.toULong(), chatId, topMsgId)
    }

    override fun readDiscussion(
        handle: Long,
        chatId: Long,
        msgId: Int,
        readMaxId: Int,
    ) {
        nativeReadDiscussion(handle.toULong(), chatId, msgId, readMaxId)
    }

    override fun setTyping(
        handle: Long,
        chatId: Long,
        typing: Boolean,
    ) {
        nativeSetTyping(handle.toULong(), chatId, typing)
    }

    override fun updateStatus(
        handle: Long,
        offline: Boolean,
    ) {
        nativeUpdateStatus(handle.toULong(), offline)
    }

    override fun registerDevice(
        handle: Long,
        tokenType: Int,
        token: String,
        secret: ByteArray,
        noMuted: Boolean,
        appSandbox: Boolean,
        otherUids: List<Long>,
    ) {
        nativeRegisterDevice(
            handle.toULong(),
            tokenType,
            token,
            secret,
            noMuted,
            appSandbox,
            otherUids,
        )
    }

    override fun unregisterDevice(
        handle: Long,
        tokenType: Int,
        token: String,
        otherUids: List<Long>,
    ) {
        nativeUnregisterDevice(handle.toULong(), tokenType, token, otherUids)
    }

    override fun getNotifySettings(
        handle: Long,
        peerKind: String,
        chatId: Long,
    ): NotifySettingsDto = nativeGetNotifySettings(handle.toULong(), peerKind, chatId)

    override fun updateNotifySettings(
        handle: Long,
        peerKind: String,
        chatId: Long,
        showPreviews: Boolean?,
        silent: Boolean,
        muteUntil: Int,
        storiesMuted: Boolean,
        sound: String,
    ) {
        nativeUpdateNotifySettings(
            handle.toULong(),
            peerKind,
            chatId,
            showPreviews,
            silent,
            muteUntil,
            storiesMuted,
            sound,
        )
    }

    override fun resetNotifySettings(handle: Long) {
        nativeResetNotifySettings(handle.toULong())
    }

    override fun joinChat(
        handle: Long,
        chatId: Long,
    ): NativeJoinResult {
        val joined = nativeJoinChat(handle.toULong(), chatId)
        return NativeJoinResult(
            joined = joined.joined,
            canSendPlain = joined.canSendPlain,
            canSendPhotos = joined.canSendPhotos,
            canSendPolls = joined.canSendPolls,
        )
    }

    override fun unblockUser(
        handle: Long,
        chatId: Long,
    ) {
        nativeUnblockUser(handle.toULong(), chatId)
    }

    override fun setContactJoinedSilent(
        handle: Long,
        silent: Boolean,
    ) {
        nativeSetContactJoinedSilent(handle.toULong(), silent)
    }

    override fun getNotifyExceptions(
        handle: Long,
        compareSound: Boolean,
    ): List<NotifyExceptionDto> = nativeGetNotifyExceptions(handle.toULong(), compareSound)

    override fun decryptPushPayload(
        secret: ByteArray,
        payload: String,
    ): String = nativeDecryptPushPayload(secret, payload)

    override fun getProfile(
        handle: Long,
        peerId: Long,
    ): ProfileDto = nativeGetProfile(handle.toULong(), peerId)

    override fun getGroupAdminTags(
        handle: Long,
        chatId: Long,
    ): String = nativeGetGroupAdminTags(handle.toULong(), chatId)

    override fun getSearchCounters(
        handle: Long,
        chatId: Long,
        filters: List<String>,
    ): String = nativeGetSearchCounters(handle.toULong(), chatId, filters)

    override fun getParticipants(
        handle: Long,
        chatId: Long,
        filter: String,
        query: String,
        offset: Int,
        limit: Int,
    ): String = nativeGetParticipants(handle.toULong(), chatId, filter, query, offset, limit)

    override fun getCommonChats(
        handle: Long,
        userId: Long,
        maxId: Long,
        limit: Int,
    ): String = nativeGetCommonChats(handle.toULong(), userId, maxId, limit)

    override fun startUpdates(handle: Long) {
        nativeStartUpdates(handle.toULong())
    }

    override fun suspendSettledBackgroundUpdates(handle: Long): Long? =
        nativeSuspendSettledBackgroundUpdates(handle.toULong())?.toLong()

    override fun requestBackgroundUpdateDifference(handle: Long): Boolean =
        nativeRequestBackgroundUpdateDifference(handle.toULong())

    override fun updateLazySyncConfig(
        handle: Long,
        lazy: Boolean,
        exceptions: List<Long>,
    ) {
        nativeUpdateLazySyncConfig(handle.toULong(), lazy, exceptions)
    }

    override fun clearActiveDialog(handle: Long) {
        nativeClearActiveDialog(handle.toULong())
    }

    override fun setVisibleUpdateDialog(handle: Long, peerId: Long?) {
        nativeSetVisibleUpdateDialog(handle.toULong(), peerId)
    }

    override fun drainUpdates(handle: Long): List<UpdateEventDto> =
        nativeDrainUpdates(handle.toULong()).let { it.batches.flatMap { batch -> batch.events } + it.liveEvents }

    override fun drainUpdateBatches(handle: Long): UpdateDrainDto = nativeDrainUpdates(handle.toULong())

    override fun pendingUpdateBatches(handle: Long): List<UpdateBatchDto> = nativePendingUpdateBatches(handle.toULong())

    override fun acknowledgeUpdateBatch(
        handle: Long,
        accountGeneration: Long,
        batchId: Long,
    ) {
        nativeAcknowledgeUpdateBatch(handle.toULong(), accountGeneration, batchId)
    }

    override fun downloadMessageMedia(
        handle: Long,
        chatId: Long,
        messageId: Int,
        destPath: String,
    ): String = nativeDownloadMessageMedia(handle.toULong(), chatId, messageId, destPath)

    override fun downloadMessageThumb(
        handle: Long,
        chatId: Long,
        messageId: Int,
        destPath: String,
    ): String = nativeDownloadMessageThumb(handle.toULong(), chatId, messageId, destPath)

    override fun peekMessageInlineThumb(
        handle: Long,
        chatId: Long,
        messageId: Int,
    ): ByteArray? = nativePeekMessageInlineThumb(handle.toULong(), chatId, messageId)

    override fun peekPeerInlineThumb(
        handle: Long,
        peerId: Long,
    ): ByteArray? = nativePeekPeerInlineThumb(handle.toULong(), peerId)

    override fun downloadMessageDisplay(
        handle: Long,
        chatId: Long,
        messageId: Int,
        destPath: String,
    ): String = nativeDownloadMessageMedia(handle.toULong(), chatId, messageId, destPath)

    override fun downloadCustomEmoji(
        handle: Long,
        documentId: Long,
        destPath: String,
    ): String = nativeDownloadCustomEmoji(handle.toULong(), documentId, destPath)

    override fun getStickerPack(
        handle: Long,
        documentId: Long,
    ): StickerPackDto = nativeGetStickerPack(handle.toULong(), documentId)

    override fun getStickerSet(
        handle: Long,
        setId: Long,
        accessHash: Long,
    ): StickerPackDto = nativeGetStickerSet(handle.toULong(), setId, accessHash)

    override fun getAllStickers(
        handle: Long,
        hash: Long,
    ): StickerCatalogDto = nativeGetAllStickers(handle.toULong(), hash)

    override fun getEmojiStickers(
        handle: Long,
        hash: Long,
    ): StickerCatalogDto = nativeGetEmojiStickers(handle.toULong(), hash)

    override fun getStickers(
        handle: Long,
        emoticon: String,
        hash: Long,
    ): StickerListDto = nativeGetStickers(handle.toULong(), emoticon, hash)

    override fun resolveUsername(
        handle: Long,
        username: String,
    ): ResolvedPeerDto = nativeResolveUsername(handle.toULong(), username)

    override fun getInlineBotResults(
        handle: Long,
        chatId: Long,
        botId: Long,
        query: String,
        offset: String,
    ): InlineBotResultsDto = nativeGetInlineBotResults(handle.toULong(), chatId, botId, query, offset)

    override fun sendInlineBotResult(
        handle: Long,
        chatId: Long,
        queryId: Long,
        resultId: String,
        replyToMsgId: Int,
        topMsgId: Int,
    ): MessageDto =
        nativeSendInlineBotResult(
            handle.toULong(),
            chatId,
            queryId,
            resultId,
            replyToMsgId,
            topMsgId,
        )

    override fun getSavedGifs(handle: Long): List<SavedGifDto> = nativeGetSavedGifs(handle.toULong())

    override fun getBotCallbackAnswer(
        handle: Long,
        chatId: Long,
        messageId: Int,
        dataHex: String,
    ): BotCallbackAnswerDto = nativeGetBotCallbackAnswer(handle.toULong(), chatId, messageId, dataHex)

    override fun toggleTodoCompleted(
        handle: Long,
        chatId: Long,
        messageId: Int,
        completed: List<Int>,
        incompleted: List<Int>,
    ) {
        nativeToggleTodoCompleted(handle.toULong(), chatId, messageId, completed, incompleted)
    }

    override fun editLiveLocation(
        handle: Long,
        chatId: Long,
        messageId: Int,
        latitude: Double?,
        longitude: Double?,
        heading: Int?,
        stopped: Boolean,
    ) = uniffi.monogram_mtproto.editLiveLocation(
        handle.toULong(),
        chatId,
        messageId,
        latitude,
        longitude,
        heading,
        stopped,
    )

    override fun sendLocation(
        handle: Long,
        chatId: Long,
        latitude: Double,
        longitude: Double,
        livePeriodSeconds: Int,
        heading: Int,
        replyToMsgId: Int,
    ) {
        nativeSendLocation(
            handle.toULong(),
            chatId,
            latitude,
            longitude,
            livePeriodSeconds,
            heading,
            replyToMsgId,
        )
    }

    override fun removeChecklistItem(
        handle: Long,
        chatId: Long,
        messageId: Int,
        edit: uniffi.monogram_mtproto.ChecklistTextEditDto,
    ) = uniffi.monogram_mtproto.removeChecklistItem(handle.toULong(), chatId, messageId, edit)

    override fun editChecklistText(
        handle: Long,
        chatId: Long,
        messageId: Int,
        edit: uniffi.monogram_mtproto.ChecklistTextEditDto,
    ) = uniffi.monogram_mtproto.editChecklistText(handle.toULong(), chatId, messageId, edit)

    override fun editChecklistTitle(
        handle: Long,
        chatId: Long,
        messageId: Int,
        title: String,
    ) = uniffi.monogram_mtproto.editChecklistTitle(handle.toULong(), chatId, messageId, title)

    override fun closePoll(
        handle: Long,
        chatId: Long,
        messageId: Int,
    ) = uniffi.monogram_mtproto.closePoll(handle.toULong(), chatId, messageId)

    override fun sendPollVote(
        handle: Long,
        chatId: Long,
        messageId: Int,
        options: List<ByteArray>,
    ) {
        nativeSendPollVote(handle.toULong(), chatId, messageId, options)
    }

    override fun appendTodoItems(
        handle: Long,
        chatId: Long,
        messageId: Int,
        firstId: Int,
        titles: List<String>,
    ) {
        nativeAppendTodoItems(handle.toULong(), chatId, messageId, firstId, titles)
    }

    override fun sendSavedGif(
        handle: Long,
        chatId: Long,
        documentId: Long,
        replyToMsgId: Int,
        topMsgId: Int,
    ): MessageDto = nativeSendSavedGif(handle.toULong(), chatId, documentId, replyToMsgId, topMsgId)

    override fun sendSticker(
        handle: Long,
        chatId: Long,
        setId: Long,
        accessHash: Long,
        documentId: Long,
        replyToMsgId: Int,
        topMsgId: Int,
        randomId: Long,
    ): MessageDto = nativeSendSticker(
        handle.toULong(), chatId, setId, accessHash, documentId, replyToMsgId, topMsgId, randomId,
    )

    override fun sendReaction(
        handle: Long,
        chatId: Long,
        messageId: Int,
        emoticon: String,
        documentId: Long,
    ) {
        nativeSendReaction(handle.toULong(), chatId, messageId, emoticon, documentId)
    }

    override fun getDiscussionMessage(
        handle: Long,
        chatId: Long,
        messageId: Int,
    ): DiscussionDto = nativeGetDiscussionMessage(handle.toULong(), chatId, messageId)

    override fun animatedEmojiMax(handle: Long): Int = nativeAnimatedEmojiMax(handle.toULong())

    override fun customEmojiIsFree(
        handle: Long,
        documentId: Long,
    ): Boolean = nativeCustomEmojiIsFree(handle.toULong(), documentId)

    override fun getRecentReactions(handle: Long): List<ReactionChoiceDto> = nativeGetRecentReactions(handle.toULong())

    override fun getUpdatesState(handle: Long): UpdatesStateDto = nativeGetUpdatesState(handle.toULong())

    override fun getTextToolsAvailability(
        handle: Long,
        chatId: Long,
    ): TextToolsAvailabilityDto = nativeGetTextToolsAvailability(handle.toULong(), chatId)

    override fun getTextToolsConfig(handle: Long): TextToolsConfigDto = nativeGetTextToolsConfig(handle.toULong())

    override fun translateMessageTexts(
        handle: Long,
        chatId: Long,
        messageIds: List<Int>,
        toLang: String,
    ): List<TextToolTextDto> = nativeTranslateMessageTexts(handle.toULong(), chatId, messageIds, toLang)

    override fun translateTexts(
        handle: Long,
        texts: List<TextToolTextDto>,
        toLang: String,
    ): List<TextToolTextDto> = nativeTranslateTexts(handle.toULong(), texts, toLang)

    override fun summarizeMessageText(
        handle: Long,
        chatId: Long,
        messageId: Int,
        toLang: String?,
        tone: String?,
    ): TextToolTextDto = nativeSummarizeMessageText(handle.toULong(), chatId, messageId, toLang, tone)

    override fun composeTextWithAi(
        handle: Long,
        text: TextToolTextDto,
        proofread: Boolean,
        emojify: Boolean,
        toLang: String?,
        tone: String?,
    ): AiTextResultDto = nativeComposeTextWithAi(handle.toULong(), text, proofread, emojify, toLang, tone)

    override fun getAiTextTones(handle: Long): List<AiTextToneDto> = nativeGetAiTextTones(handle.toULong())

    override fun togglePeerTextTranslations(
        handle: Long,
        chatId: Long,
        disabled: Boolean,
    ) {
        nativeTogglePeerTextTranslations(handle.toULong(), chatId, disabled)
    }

    override fun createAiTextTone(
        handle: Long,
        title: String,
        prompt: String,
        emojiId: Long,
        displayAuthor: Boolean,
    ): AiTextToneDto = nativeCreateAiTextTone(handle.toULong(), title, prompt, emojiId, displayAuthor)

    override fun updateAiTextTone(
        handle: Long,
        key: String,
        title: String,
        prompt: String,
        emojiId: Long,
        displayAuthor: Boolean,
    ): AiTextToneDto = nativeUpdateAiTextTone(handle.toULong(), key, title, prompt, emojiId, displayAuthor)

    override fun saveAiTextTone(
        handle: Long,
        key: String,
        unsave: Boolean,
    ) {
        nativeSaveAiTextTone(handle.toULong(), key, unsave)
    }

    override fun deleteAiTextTone(
        handle: Long,
        key: String,
    ) {
        nativeDeleteAiTextTone(handle.toULong(), key)
    }

    override fun getAiTextTone(
        handle: Long,
        key: String,
    ): AiTextToneDto = nativeGetAiTextTone(handle.toULong(), key)

    override fun getAiTextToneExample(
        handle: Long,
        key: String,
    ): TextToolTextDto = nativeGetAiTextToneExample(handle.toULong(), key)
}
