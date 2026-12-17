package org.monogram.push

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.net.ConnectivityManager
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.os.UserHandle
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.monogram.AccountRegistry
import org.monogram.MonogramApp
import org.monogram.core.common.push.NotificationDecision
import org.monogram.core.common.push.NotificationLocalStore
import org.monogram.core.common.push.PushChannelKind
import org.monogram.core.common.push.parsePushPayload
import org.monogram.core.database.DatabaseProvider
import org.monogram.core.database.SessionMetadataStore
import org.monogram.core.models.AuthSession
import org.monogram.core.models.NotifyDefaults
import org.monogram.core.models.PeerId

@RunWith(AndroidJUnit4::class)
class ProductionNotificationStartupTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val app get() = context.applicationContext as MonogramApp
    private val local get() = NotificationLocalStore(context, ACCOUNT)
    private val id = NotificationPresenter.notificationId(CHAT, ACCOUNT)
    private val state get() = File(context.noBackupFilesDir, "notification-startup-test-seed")
    private val presentation get() =
        File(context.noBackupFilesDir, "notification-presentations/$id.json")

    @Test
    fun seedOfflineAccountAndKill() = runBlocking {
        requirePhase("seed")
        withTimeout(15_000) { app.awaitReady() }
        val registry = AccountRegistry(context.filesDir).also { it.load() }
        check(registry.all().isEmpty() && !state.exists()) { "Requires a fresh disposable installation" }
        check(!SessionMetadataStore(DatabaseProvider.get(context)).isAuthorized()) {
            "Refusing to seed over existing authorization"
        }
        val session = AuthSession(PeerId(ACCOUNT), 2)
        val account = registry.ensure(session)
        check(!account.sessionPath.exists()) { "The fixture must not use a native session" }
        SessionMetadataStore(DatabaseProvider.get(context, ACCOUNT)).saveAuthorized(session)
        local.notifyDefaults = NotifyDefaults()
        local.notifyExceptions = emptyList()

        if (Build.VERSION.SDK_INT >= 33) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        NotificationPresenter.ordered {
            NotificationChannels.ensure(context)
            show(1)
        }
        withTimeout(3_000) { while (visible()?.unreadCount() != 1) delay(10) }
        NotificationPresenter.ordered {
            val first = checkNotNull(visible())
            show(2)
            assertEquals(setOf(1, 2), local.notificationLedger(CHAT).pending.keys)
            assertTrue(presentation.isFile)
            assertEquals(first.revision(), visible()?.revision())
            state.writeText(listOf(Process.myPid(), first.instance(), first.revision()).joinToString("\n"))
            instrumentation.sendStatus(0, Bundle().apply { putString("stream", "\nnotification-startup: seed_verified\n") })
            Process.killProcess(Process.myPid())
        }
    }

    @Test
    fun appStartupRecoversWithoutRedelivery() = runBlocking {
        requirePhase("verify")
        val (pid, instance, revision) = state.readLines()
        assertNotEquals("verification must run in a fresh process", pid.toInt(), Process.myPid())
        var startupReady = false
        try {
            withTimeout(15_000) {
                app.awaitReady()
                startupReady = true
                while (presentation.exists() || visible()?.unreadCount() != 2) delay(20)
            }
        } catch (timeout: TimeoutCancellationException) {
            val post = visible()
            val manager = context.getSystemService(NotificationManager::class.java)
            throw AssertionError(
                "Startup recovery timed out: ready=$startupReady " +
                    "notifications_enabled=${manager.areNotificationsEnabled()} " +
                    "presentation_exists=${presentation.exists()} visible=${post != null} " +
                    "same_instance=${post?.extras?.getString("org.monogram.push.instance") == instance} " +
                    "unread_count=${post?.unreadCount()}",
                timeout,
            )
        }
        assertEquals(ACCOUNT, app.accountRegistry.activeUserId)
        val recovered = checkNotNull(visible())
        assertEquals(instance, recovered.instance())
        assertTrue("the queued revision must replace the visible seed", recovered.revision() > revision.toLong())
        val style = checkNotNull(NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(recovered))
        assertEquals(listOf("startup-message-1", "startup-message-2"), style.messages.map { it.text.toString() })
        assertEquals(setOf(1, 2), local.notificationLedger(CHAT).pending.keys)
        assertFalse(presentation.exists())
        NotificationPresenter.ordered { NotificationPresenter.cancel(context, CHAT, accountUserId = ACCOUNT) }
    }

    private fun requirePhase(phase: String) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("notificationStartupFixture") == phase)
        check(Process.myUserHandle() != UserHandle.getUserHandleForUid(0)) {
            "Refusing to seed or verify in the primary Android user"
        }
        check(Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) == 1 &&
            context.getSystemService(ConnectivityManager::class.java).activeNetwork == null
        ) { "Use an offline disposable Android user; never use a live account" }
    }

    private fun show(message: Int) {
        val payload = parsePushPayload(
            """{"loc_key":"MESSAGE_TEXT","loc_args":["Startup fixture","startup-message-$message"],"custom":{"from_id":$CHAT,"msg_id":$message}}""",
        )
        NotificationPresenter.show(
            context, payload, NotificationDecision(true, true, false, false, false, false, PushChannelKind.Private),
            accountUserId = ACCOUNT,
        )
    }

    private fun visible(): Notification? =
        context.getSystemService(NotificationManager::class.java).activeNotifications
            .firstOrNull { it.id == id }?.notification

    private fun Notification.instance(): String = checkNotNull(extras.getString("org.monogram.push.instance"))
    private fun Notification.revision(): Long = extras.getLong("org.monogram.push.revision")
    private fun Notification.unreadCount(): Int = extras.getInt("org.monogram.push.unread_count")

    private companion object {
        const val ACCOUNT = 987654321015L
        const val CHAT = 876543210125L
    }
}
