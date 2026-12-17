package org.monogram

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.monogram.core.models.Profile
import org.monogram.feature.chats.AccountMenuItem
import org.monogram.network.http.MediaRepository

internal data class StartupSteps(
    val openDatabase: suspend () -> Unit,
    val createClient: suspend () -> Unit,
    val installImageCache: suspend () -> Unit,
    val installAppearance: suspend () -> Unit = {},
    val cleanup: suspend () -> Unit,
    val prewarm: suspend () -> Unit,
    val mediaMigration: suspend () -> Unit,
    val maintainCache: suspend () -> Unit = {},
    val installDownloadSettings: suspend () -> Unit,
    val createMedia: suspend () -> Unit,
    val createPush: suspend () -> Unit,
    val startPush: () -> Unit = {},
    val startAccounts: suspend () -> Unit = {},
    val startSponsor: () -> Unit = {},
    val startAppUpdate: () -> Unit = {},
)

internal suspend fun runFirstPaintStartup(
    background: CoroutineScope,
    steps: StartupSteps,
) {
    coroutineScope {
        val images = async { steps.installImageCache() }
        val appearance = async { steps.installAppearance() }
        steps.openDatabase()
        steps.createClient()
        steps.cleanup()
        background.launch { steps.prewarm() }

        steps.installDownloadSettings()
        steps.createMedia()
        steps.createPush()
        images.await()
        appearance.await()
    }
}

internal suspend fun startAfterFirstPaint(
    steps: StartupSteps,
    background: CoroutineScope,
) {
    background.launch { steps.maintainCache() }
    steps.startPush()
    steps.startAccounts()
    steps.startSponsor()
    steps.startAppUpdate()
}

internal class StartupPushReadiness {
    private val allReady = CompletableDeferred<Unit>()
    private val owners = MutableStateFlow<Set<Long>?>(emptySet())
    private val preferred = MutableStateFlow<Long?>(null)

    val isComplete: Boolean get() = allReady.isCompleted
    val preferredOwner: Long? get() = preferred.value

    suspend fun await(owner: Long? = null) {
        if (owner != null) {
            preferred.value = owner
            try {
                if (owners.first { it == null || owner in it } != null) return
            } finally {
                preferred.compareAndSet(owner, null)
            }
        }
        allReady.await()
    }

    fun markOwnerReady(owner: Long) {
        owners.update { it?.plus(owner) }
    }

    fun complete(error: Throwable? = null) {
        if (error == null) allReady.complete(Unit) else allReady.completeExceptionally(error)
        owners.value = null
    }
}

internal suspend fun prepareStartupAccounts(
    accounts: List<AccountRecord>,
    activeUserId: Long?,
    onUnavailable: () -> Unit,
    preferredUserId: () -> Long? = { null },
    prepare: suspend (AccountRecord) -> Unit,
): Set<Long> {
    val pending = accounts.sortedBy { it.userId != activeUserId }.toMutableList()
    val ready = mutableSetOf<Long>()
    while (pending.isNotEmpty()) {
        val preferred = preferredUserId()
        val index = pending.indexOfFirst { it.userId == preferred }.coerceAtLeast(0)
        val account = pending.removeAt(index)
        try {
            prepare(account)
            ready += account.userId
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (account.userId == activeUserId) throw error
            onUnavailable()
        }
    }
    return ready
}

internal data class AccountMenuMetadata(
    val authorized: Boolean,
    val profile: Profile?,
    val mediaRepository: MediaRepository?,
)

internal suspend fun buildAccountMenuItems(
    accounts: List<AccountRecord>,
    activeUserId: Long?,
    fallbackTitle: (Long) -> String,
    onError: () -> Unit,
    readAccount: suspend (AccountRecord) -> AccountMenuMetadata,
): List<AccountMenuItem> =
    accounts.map { account ->
        try {
            val info = readAccount(account)
            val title = info.profile?.title?.takeIf { it.isNotBlank() } ?: fallbackTitle(account.userId)
            AccountMenuItem(
                userId = account.userId,
                title = title,
                needsSignIn = !info.authorized,
                active = account.userId == activeUserId,
                avatarCacheKey = info.profile?.avatarCacheKey,
                mediaRepository = info.mediaRepository,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            onError()
            AccountMenuItem(
                userId = account.userId,
                title = fallbackTitle(account.userId),
                active = account.userId == activeUserId,
                unavailable = true,
            )
        }
    }
