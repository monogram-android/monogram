package org.monogram.push

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import org.monogram.MonogramApp

class NotificationActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as? MonogramApp ?: return
        val pending = goAsync()
        var handedOff = false
        app.launchWhenPushReady {
            try {
                handedOff = dispatchNotificationAction(
                    accountId = intent.getLongExtra(NotificationPresenter.EXTRA_ACCOUNT_USER_ID, 0L),
                    accounts = app.accountRegistry.all(),
                    coordinatorFor = app.pushRouter::coordinator,
                ) { coordinator ->
                    coordinator.handleNotificationAction(intent) { pending.finish() }
                }
            } finally {
                if (!handedOff) pending.finish()
            }
        }.invokeOnCompletion { error ->
            if (error != null && !handedOff) pending.finish()
        }
    }
}

internal suspend fun awaitAndDispatchNotificationAction(
    awaitPushReady: suspend () -> Unit,
    accountId: Long,
    accounts: () -> List<org.monogram.AccountRecord>,
    coordinatorFor: (Long) -> AccountPushHandler?,
    handle: (AccountPushHandler) -> Unit,
): Boolean {
    awaitPushReady()
    return dispatchNotificationAction(accountId, accounts(), coordinatorFor, handle)
}

internal fun dispatchNotificationAction(
    accountId: Long,
    accounts: List<org.monogram.AccountRecord>,
    coordinatorFor: (Long) -> AccountPushHandler?,
    handle: (AccountPushHandler) -> Unit,
): Boolean {
    val owner = notificationActionOwner(accountId, accounts) ?: return false
    val coordinator = coordinatorFor(owner) ?: return false
    handle(coordinator)
    return true
}

internal sealed interface NotificationAccountRoute {
    data object Reject : NotificationAccountRoute
    data object Open : NotificationAccountRoute
    data class Switch(val userId: Long) : NotificationAccountRoute
}

internal fun notificationAccountRoute(
    accountId: Long,
    activeUserId: Long?,
    accounts: List<org.monogram.AccountRecord>,
): NotificationAccountRoute {
    val owner =
        notificationActionOwner(accountId, accounts) ?: return NotificationAccountRoute.Reject
    return if (owner == activeUserId) NotificationAccountRoute.Open
    else NotificationAccountRoute.Switch(owner)
}

internal fun notificationActionOwner(
    accountId: Long, accounts: List<org.monogram.AccountRecord>
): Long? = if (accountId > 0L) accounts.firstOrNull { it.userId == accountId }?.userId
else if (accountId == 0L) accounts.singleOrNull()
    ?.takeIf { it.databaseName == "monogram.db" }?.userId
else null
