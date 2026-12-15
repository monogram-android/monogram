package org.monogram.push

import android.app.NotificationManager
import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.arkivanov.mvikotlin.main.store.DefaultStoreFactory
import java.io.File
import java.lang.reflect.Proxy
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.monogram.core.common.push.NotificationDecision
import org.monogram.core.common.push.NotificationLedger
import org.monogram.core.common.push.NotificationLocalStore
import org.monogram.core.common.push.PushChannelKind
import org.monogram.core.common.push.parsePushPayload
import org.monogram.core.database.SessionMetadataStore
import org.monogram.core.models.PeerId
import org.monogram.network.bridge.MtprotoClient
import org.monogram.network.http.MediaRepository

@RunWith(AndroidJUnit4::class)
class NotificationProcessDeathTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val account = 987654321012L
    private val chat = 876543210123L
    private val local get() = NotificationLocalStore(context, account)
    private val decision = NotificationDecision(true, true, false, false, false, false, PushChannelKind.Private)
    private fun payload(id: Int) = parsePushPayload(
        """{"loc_key":"MESSAGE_TEXT","loc_args":["Synthetic","message-$id"],"custom":{"from_id":$chat,"msg_id":$id}}"""
    )
    private fun posted() = context.getSystemService(NotificationManager::class.java).activeNotifications
        .firstOrNull { it.id == NotificationPresenter.notificationId(chat, account) }

    @Test
    fun prepareAndKill() = runBlocking {
        if (InstrumentationRegistry.getArguments().getString("processDeathPhase") != "prepare") return@runBlocking
        InstrumentationRegistry.getInstrumentation().uiAutomation
            .executeShellCommand("pm grant ${context.packageName} android.permission.POST_NOTIFICATIONS").close()
        NotificationPresenter.ordered {
            NotificationPresenter.cancel(context, chat, accountUserId = account)
            local.saveNotificationLedger(chat, NotificationLedger())
            NotificationChannels.ensure(context)
            NotificationPresenter.show(context, payload(1), decision, accountUserId = account)
        }
        val deadline = android.os.SystemClock.elapsedRealtime() + 3_000
        while (posted() == null && android.os.SystemClock.elapsedRealtime() < deadline) android.os.SystemClock.sleep(10)
        assertNotNull(posted())
        NotificationPresenter.ordered {
            var postedBeforeReturn = false
            NotificationPresenter.show(
                context, payload(2), decision, accountUserId = account,
                onPosted = { postedBeforeReturn = true },
            )
            assertFalse("follow-up content must coalesce", postedBeforeReturn)
            assertEquals(setOf(1, 2), local.notificationLedger(chat).pending.keys)
            assertTrue(java.io.File(context.noBackupFilesDir,
                "notification-presentations/${NotificationPresenter.notificationId(chat, account)}.json").isFile)
            assertEquals(1, posted()!!.notification.extras.getInt("org.monogram.push.unread_count"))
            Process.killProcess(Process.myPid())
        }
    }

    @Test
    fun verifyBurstSurvivesKillWithoutRedelivery() = runBlocking {
        if (InstrumentationRegistry.getArguments().getString("processDeathPhase") != "verify") return@runBlocking
        val media = MediaRepository(File(context.cacheDir, "notification-process-death"))
        val client = Proxy.newProxyInstance(
            MtprotoClient::class.java.classLoader,
            arrayOf(MtprotoClient::class.java),
        ) { _, method, _ -> error("Unexpected native call to ${method.name}") } as MtprotoClient
        val coordinator = PushCoordinator(
            context, client, local, media, DefaultStoreFactory(),
            object : SessionMetadataStore() {
                override suspend fun isAuthorized() = true

                override suspend fun readAuthorizedUserId() = PeerId(account)
            },
            otherAccountUserIds = { listOf(account) },
        )
        try {
            assertEquals(setOf(1, 2), local.notificationLedger(chat).pending.keys)
            coordinator.setAccountUserId(account)
            val deadline = android.os.SystemClock.elapsedRealtime() + 6_000
            while (posted()?.notification?.extras?.getInt("org.monogram.push.unread_count") != 2 &&
                android.os.SystemClock.elapsedRealtime() < deadline) delay(10)
            assertEquals(2, posted()!!.notification.extras.getInt("org.monogram.push.unread_count"))
            val messages = androidx.core.app.NotificationCompat.MessagingStyle
                .extractMessagingStyleFromNotification(posted()!!.notification)!!.messages
            assertEquals(listOf("message-1", "message-2"), messages.map { it.text.toString() })
            assertEquals(setOf(1, 2), local.notificationLedger(chat).pending.keys)
        } finally {
            coordinator.stop()
            media.shutdown()
            NotificationPresenter.ordered {
                NotificationPresenter.cancel(context, chat, accountUserId = account)
            }
        }
    }
}
