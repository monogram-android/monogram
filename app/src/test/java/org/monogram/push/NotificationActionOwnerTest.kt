package org.monogram.push

import android.content.Intent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.monogram.AccountRecord
import org.monogram.core.common.Outcome
import java.io.File

class NotificationActionOwnerTest {
    private class RecordingHandler : AccountPushHandler {
        var handledCount = 0
        override fun setForeground(value: Boolean) = Unit
        override suspend fun unregisterPush() = Unit
        override fun stop() = Unit
        override fun onFcmToken(token: String, onComplete: (() -> Unit)?) = Unit
        override fun handleFcm(payload: String?, onComplete: (() -> Unit)?) = Unit
        override fun decryptFcmPayload(cipher: String): Outcome<String> = Outcome.Err("unused")
        override fun handleDecryptedFcmPayload(json: String, ingress: FcmIngressTiming?, onComplete: (() -> Unit)?) = Unit
        override fun handleNotificationAction(intent: Intent, done: () -> Unit) {
            handledCount++
            done()
        }
    }

    private fun account(id: Long, legacy: Boolean = false) = AccountRecord(
        userId = id,
        dcId = 1,
        sessionPath = File("session-$id"),
        databaseName = if (legacy) "monogram.db" else "monogram-account-$id.db",
        mediaPath = File("media-$id"),
    )

    @Test
    fun qualifiedActionsRequireRegisteredOwner() {
        val accounts = listOf(account(1, legacy = true), account(2))
        assertEquals(2L, notificationActionOwner(2, accounts))
        assertNull(notificationActionOwner(3, accounts))
    }

    @Test
    fun notificationTapSwitchesToOwningAccountBeforeOpeningChat() {
        val accounts = listOf(account(1, legacy = true), account(2))
        assertEquals(NotificationAccountRoute.Switch(2), notificationAccountRoute(2, 1, accounts))
        assertEquals(NotificationAccountRoute.Open, notificationAccountRoute(2, 2, accounts))
        assertEquals(NotificationAccountRoute.Reject, notificationAccountRoute(3, 1, accounts))
    }

    @Test
    fun unqualifiedActionsRequireSingleLegacyAccount() {
        assertEquals(1L, notificationActionOwner(0, listOf(account(1, legacy = true))))
        assertNull(notificationActionOwner(0, listOf(account(1))))
        assertNull(notificationActionOwner(0, listOf(account(1, legacy = true), account(2))))
    }

    @Test
    fun secondaryAccountActionWaitsForPushReadyBeforeRouting() =
        runBlocking {
            val ready = CompletableDeferred<Unit>()
            val pushReady = CompletableDeferred<Unit>()
            val accounts = listOf(account(1, legacy = true), account(2))
            val coordinators = mutableMapOf<Long, AccountPushHandler>(1L to RecordingHandler())
            val secondary = RecordingHandler()

            ready.complete(Unit)
            val dispatch = async(start = CoroutineStart.UNDISPATCHED) {
                awaitAndDispatchNotificationAction(
                    awaitPushReady = { pushReady.await() },
                    accountId = 2L,
                    accounts = { accounts },
                    coordinatorFor = coordinators::get,
                ) { handler ->
                    handler.handleNotificationAction(Intent()) {}
                }
            }

            assertFalse(dispatch.isCompleted)
            coordinators[2L] = secondary
            pushReady.complete(Unit)

            assertTrue(dispatch.await())
            assertEquals(1, secondary.handledCount)
        }
}
