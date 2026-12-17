package org.monogram.push

import android.app.Notification
import android.app.NotificationManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.arkivanov.mvikotlin.main.store.DefaultStoreFactory
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.monogram.R
import org.monogram.core.common.push.BadgeSettings
import org.monogram.core.common.push.NotificationDecision
import org.monogram.core.common.push.NotificationLedger
import org.monogram.core.common.push.NotificationLocalStore
import org.monogram.core.common.push.PushChannelKind
import org.monogram.core.common.push.parsePushPayload
import org.monogram.core.database.SessionMetadataStore
import org.monogram.core.models.Folder
import org.monogram.core.models.NotifyDefaults
import org.monogram.core.models.NotifyException
import org.monogram.core.models.NotifySettings
import org.monogram.core.models.PeerId
import org.monogram.network.bridge.MtprotoClient
import org.monogram.network.http.MediaRepository
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentLinkedQueue

@RunWith(AndroidJUnit4::class)
class DeferredShadePolicyTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val account = 987654321013L
    private val chat = 876543210124L
    private val topic = 31
    private val folder = Folder(id = 49032, title = "Synthetic", chatIds = listOf(PeerId(chat)))
    private val local = NotificationLocalStore(context, account)
    private val id = NotificationPresenter.notificationId(chat, account)
    private val journal = File(context.noBackupFilesDir, "notification-presentations/$id.json")
    private val decision = NotificationDecision(true, true, false, false, false, false, PushChannelKind.Private)

    @Test
    fun topicPreviewChangeRedactsDeferredBatch() =
        deferredBurst(
            expected = List(3) { context.getString(R.string.push_hidden_body) },
            hidden = true,
        ) {
            local.notifyExceptions = listOf(NotifyException("peer", PeerId(chat), NotifySettings(showPreviews = false), topic))
        }

    @Test
    fun dismissalReplacementRechecksTopicPreview() =
        deferredBurst(
            expected = List(2) { context.getString(R.string.push_hidden_body) },
            hidden = true,
            dismissFirst = true,
        ) {
            local.notifyExceptions = listOf(NotifyException("peer", PeerId(chat), NotifySettings(showPreviews = false), topic))
        }

    @Test
    fun topicMuteKeepsOtherDeferredRows() =
        deferredBurst(
            expected = listOf("message-1", "message-3"),
            enqueuedArrivals = listOf(3),
        ) {
            local.notifyExceptions = listOf(NotifyException("peer", PeerId(chat), NotifySettings(muteUntil = Int.MAX_VALUE), topic))
        }

    @Test
    fun topicMuteStillAllowsDeferredMention() =
        deferredBurst(
            expected = listOf("message-1", "message-2", "message-3"),
            mention = true,
        ) {
            local.notifyExceptions = listOf(NotifyException("peer", PeerId(chat), NotifySettings(muteUntil = Int.MAX_VALUE), topic))
        }

    @Test
    fun folderMuteSuppressesDeferredReplacement() =
        deferredBurst(expected = listOf("message-1"), enqueuedArrivals = emptyList()) {
            local.setFolderMuted(folder.id, true)
            it.folders = listOf(folder)
        }

    @Test
    fun peerMuteSuppressesDeferredReplacement() =
        deferredBurst(expected = listOf("message-1"), enqueuedArrivals = emptyList()) {
            local.notifyExceptions = listOf(NotifyException("peer", PeerId(chat), NotifySettings(muteUntil = Int.MAX_VALUE)))
        }

    @Test
    fun unresolvedFolderPolicyRetainsJournal() =
        deferredBurst(
            expected = listOf("message-1"),
            enqueuedArrivals = emptyList(),
            retainsJournal = true,
        ) {
            local.setFolderMuted(folder.id, true)
        }

    private fun deferredBurst(
        expected: List<String>,
        enqueuedArrivals: List<Int> = listOf(2, 3),
        hidden: Boolean = false,
        mention: Boolean = false,
        retainsJournal: Boolean = false,
        dismissFirst: Boolean = false,
        changePolicy: (PushCoordinator) -> Unit,
    ) = runBlocking {
        if (Build.VERSION.SDK_INT >= 33) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        }
        val client =
            Proxy.newProxyInstance(MtprotoClient::class.java.classLoader, arrayOf(MtprotoClient::class.java)) { _, method, _ ->
                error("Unexpected native call to ${method.name}")
            } as MtprotoClient
        val media = MediaRepository(File(context.cacheDir, "notification-deferred-policy"))
        val coordinator =
            PushCoordinator(
                context,
                client,
                local,
                media,
                DefaultStoreFactory(),
                object : SessionMetadataStore() {
                    // Keep process-death recovery from racing the runtime flush under test.
                    override suspend fun isAuthorized() = false

                    override suspend fun readAuthorizedUserId() = PeerId(account)
                },
                otherAccountUserIds = { listOf(account) },
            )
        val arrivals = ConcurrentLinkedQueue<Int>()
        try {
            coordinator.setAccountUserId(account)
            local.notifyDefaults = NotifyDefaults()
            local.notifyExceptions = emptyList()
            local.setFolderMuted(folder.id, false)
            NotificationPresenter.ordered {
                NotificationPresenter.cancel(context, chat, accountUserId = account)
                local.saveNotificationLedger(chat, NotificationLedger())
                NotificationChannels.ensure(context)
                NotificationPresenter.show(context, payload(1), decision, accountUserId = account)
            }
            withTimeout(3_000) { while (active()?.let(::texts) != listOf("message-1")) delay(10) }
            NotificationPresenter.ordered {
                NotificationPresenter.show(
                    context,
                    payload(2, mention),
                    decision,
                    accountUserId = account,
                    onPosted = { arrivals.add(2) },
                )
                NotificationPresenter.show(
                    context,
                    payload(3),
                    decision,
                    accountUserId = account,
                    onPosted = { arrivals.add(3) },
                )
                assertTrue(arrivals.isEmpty())
                assertTrue(journal.isFile)
                changePolicy(coordinator)
            }
            if (dismissFirst) {
                context.getSystemService(NotificationManager::class.java).cancel(id)
                withTimeout(800) { while (active() != null) delay(10) }
                NotificationPresenter.ordered {
                    assertTrue(
                        NotificationPresenter
                            .dropMessages(context, chat, emptySet(), 1, BadgeSettings(), accountUserId = account, dismissed = true),
                    )
                }
            }
            withTimeout(8_000) {
                if (retainsJournal) {
                    while (NotificationPresenter.hasPendingPost(chat, account)) delay(10)
                } else {
                    while (journal.exists()) delay(10)
                }
            }
            assertEquals(retainsJournal, journal.isFile)
            val notification = checkNotNull(active())
            assertEquals(enqueuedArrivals, arrivals.toList())
            assertEquals(expected, texts(notification))
            assertEquals(expected.size, notification.extras.getInt("org.monogram.push.unread_count"))
            assertEquals(if (dismissFirst) setOf(2, 3) else setOf(1, 2, 3), local.notificationLedger(chat).pending.keys)
            if (hidden) {
                assertEquals(
                    context.getString(R.string.push_hidden_title),
                    notification.extras.getCharSequence(NotificationCompat.EXTRA_TITLE).toString(),
                )
                assertFalse(notification.extras.getBoolean("org.monogram.push.preview"))
            }
        } finally {
            coordinator.stop()
            media.shutdown()
            NotificationPresenter.ordered {
                NotificationPresenter.cancel(context, chat, accountUserId = account)
                local.saveNotificationLedger(chat, NotificationLedger())
            }
            local.notifyDefaults = null
            local.notifyExceptions = null
            local.setFolderMuted(folder.id, false)
        }
    }

    private fun payload(
        messageId: Int,
        mention: Boolean = false,
    ) = parsePushPayload(
        """{"loc_key":"MESSAGE_TEXT","loc_args":["Synthetic","message-$messageId"],"custom":{"from_id":$chat,"msg_id":$messageId,"topic_id":${if (messageId == 2) topic else 0},"mention":$mention}}""",
    )

    private fun active() =
        context
            .getSystemService(NotificationManager::class.java)
            .activeNotifications
            .firstOrNull { it.id == id }
            ?.notification

    private fun texts(notification: Notification) =
        NotificationCompat.MessagingStyle
            .extractMessagingStyleFromNotification(notification)
            ?.messages
            .orEmpty()
            .map { it.text.toString() }
}
