package org.monogram.feature.chats

import android.content.Context
import com.arkivanov.decompose.ComponentContext
import com.arkivanov.mvikotlin.core.instancekeeper.getStore
import com.arkivanov.mvikotlin.core.store.StoreFactory
import com.arkivanov.mvikotlin.extensions.coroutines.stateFlow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import org.monogram.core.common.push.NotificationLocalStore
import org.monogram.core.database.OfflineWarmup
import org.monogram.core.database.SessionMetadataStore
import org.monogram.core.models.Folder
import org.monogram.core.models.Message
import org.monogram.core.models.PeerId
import org.monogram.network.bridge.MtprotoClient
import org.monogram.network.bridge.session.ProxyConnectionStatus
import org.monogram.network.http.MediaRepository

@OptIn(ExperimentalCoroutinesApi::class)
class ChatsComponent(
    componentContext: ComponentContext,
    storeFactory: StoreFactory,
    private val client: MtprotoClient,
    warmup: OfflineWarmup?,
    sessionStore: SessionMetadataStore?,
    notifications: NotificationLocalStore? = null,
    val mediaRepository: MediaRepository? = null,
    private val onOpenChat: (PeerId, Boolean, Int) -> Unit,
    private val onWarmChat: (PeerId, Boolean) -> Unit = { _, _ -> },
    private val onOpenProfile: (PeerId) -> Unit = {},
    private val onOpenSelfProfile: () -> Unit = {},
    private val onOpenSettings: () -> Unit = {},
    private val onOpenProxy: () -> Unit = {},
    private val onOpenFolders: () -> Unit = {},
    val accountMenuItems: StateFlow<List<AccountMenuItem>?> = MutableStateFlow(emptyList()),
    private val onSwitchAccount: (Long) -> Unit = {},
    private val onAddAccount: () -> Unit = {},
) : ComponentContext by componentContext {
    private val store =
        instanceKeeper.getStore {
            ChatsStoreFactory(storeFactory, client, warmup, sessionStore, notifications).create()
        }

    val state: StateFlow<ChatsStore.State> = store.stateFlow

    internal suspend fun observeConnectionStatus(context: Context) {
        withContext(Dispatchers.Main.immediate) {
            client.observeConnectionStatus(context).collect { status ->
                store.accept(ChatsStore.Intent.ConnectionStatusChanged(status))
            }
        }
    }

    fun onRefresh() = store.accept(ChatsStore.Intent.Refresh)

    fun onLoadMore() = store.accept(ChatsStore.Intent.LoadMore)

    fun onQueryChanged(value: String) = store.accept(ChatsStore.Intent.QueryChanged(value))

    fun onRetrySearch() = store.accept(ChatsStore.Intent.RetrySearch)

    fun onMarkRead(chatIds: List<PeerId>) = store.accept(ChatsStore.Intent.MarkRead(chatIds))

    fun onMarkUnread(
        chatId: PeerId,
        unread: Boolean,
    ) = store.accept(ChatsStore.Intent.MarkUnread(chatId, unread))

    fun onFolderSelected(
        folderId: Int?,
        folder: Folder?,
    ) = store.accept(ChatsStore.Intent.FolderSelected(folderId, folder))

    fun onFolderBadgeFiltersChanged(folders: List<Folder>) = store.accept(ChatsStore.Intent.FolderBadgeFiltersChanged(folders))

    internal fun setFolderBadgeListVisible(visible: Boolean) = store.accept(ChatsStore.Intent.FolderBadgeListVisible(visible))

    fun onFolderUnderfilled(
        folderId: Int,
        remainingPages: Int,
    ) = store.accept(ChatsStore.Intent.FolderUnderfilled(folderId, remainingPages))

    fun onChatPress(
        id: PeerId,
        pressed: Boolean,
    ) {
        val chat = state.value.chat(id)
        if (!pressed || (chat != null && !chat.isForum && !chat.left && chat.canView)) {
            onWarmChat(id, pressed)
        }
    }

    fun onChatClick(id: PeerId) {
        openChat(id, messageId = 0)
    }

    fun onSearchMessageClick(message: Message) {
        val (peer, messageId) = searchMessageJump(message)
        openChat(peer, messageId)
    }

    private fun openChat(
        id: PeerId,
        messageId: Int,
    ) {
        val forum = state.value.chat(id)?.isForum == true
        onOpenChat(id, forum, messageId)
    }

    fun onPeerProfile(id: PeerId) = onOpenProfile(id)

    fun onOpenSelfProfile() = onOpenSelfProfile.invoke()

    fun onOpenSettings() = onOpenSettings.invoke()

    fun onOpenProxy() = onOpenProxy.invoke()

    fun onOpenFolders() = onOpenFolders.invoke()

    fun switchAccount(userId: Long) = onSwitchAccount(userId)

    fun addAccount() = onAddAccount()

    fun proxyConnectionStatus(): ProxyConnectionStatus = client.proxyConnectionStatus()
}
