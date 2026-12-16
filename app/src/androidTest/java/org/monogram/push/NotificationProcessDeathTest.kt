package org.monogram.push

import android.app.NotificationManager
import android.os.Build
import android.os.Process
import androidx.core.app.NotificationCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.arkivanov.mvikotlin.main.store.DefaultStoreFactory
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.monogram.R
import org.monogram.core.common.Outcome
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
import org.monogram.network.bridge.MtprotoUpdate
import org.monogram.network.http.MediaRepository
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class NotificationProcessDeathTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val account = 987654321012L
    private val chat = 876543210123L
    private val topic = 31
    private val folder = Folder(id = 49031, title = "Synthetic Recovery", includeNonContacts = true)
    private val local get() = NotificationLocalStore(context, account)
    private val decision = NotificationDecision(true, true, false, false, false, false, PushChannelKind.Private)

    private fun payload(id: Int) =
        parsePushPayload(
            """{"loc_key":"MESSAGE_TEXT","loc_args":["Synthetic","message-$id"],"custom":{"from_id":$chat,"msg_id":$id,"topic_id":${if (id == 2) topic else 0}}}""",
        )

    private fun posted() =
        context
            .getSystemService(NotificationManager::class.java)
            .activeNotifications
            .firstOrNull { it.id == NotificationPresenter.notificationId(chat, account) }

    private fun unreadCount() = posted()?.notification?.extras?.getInt("org.monogram.push.unread_count")

    private fun presentation() =
        File(
            context.noBackupFilesDir,
            "notification-presentations/${NotificationPresenter.notificationId(chat, account)}.json",
        )

    private suspend fun postSeed() {
        if (Build.VERSION.SDK_INT >= 33) {
            InstrumentationRegistry
                .getInstrumentation()
                .uiAutomation
                .grantRuntimePermission(context.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        }
        NotificationPresenter.ordered {
            NotificationPresenter.cancel(context, chat, accountUserId = account)
            local.saveNotificationLedger(chat, NotificationLedger())
            NotificationChannels.ensure(context)
            NotificationPresenter.show(context, payload(1), decision, accountUserId = account)
        }
        withTimeout(12_000) { while (posted() == null) delay(25) }
    }

    private suspend fun postSeedWithRetainedPresentation() {
        postSeed()
        NotificationPresenter.ordered {
            val extras = checkNotNull(posted()).notification.extras
            val file = presentation()
            file.parentFile!!.mkdirs()
            file.writeText(
                JSONObject()
                    .apply {
                        put("version", 1)
                        put("account", account)
                        put("chat", chat)
                        put("instance", extras.getString("org.monogram.push.instance"))
                        put("kind", PushChannelKind.Private.name)
                        put("revision", extras.getLong("org.monogram.push.revision") + 1)
                        put("preview", true)
                        put("title", "Synthetic")
                        put("ledger", local.notificationLedger(chat).append(3, null).encode())
                        put(
                            "messages",
                            JSONArray(
                                listOf(1, 3).map { id ->
                                    JSONObject().put("id", id).put("text", "message-$id")
                                },
                            ),
                        )
                    }.toString(),
            )
        }
    }

    private fun createCoordinator(
        client: MtprotoClient,
        media: MediaRepository,
    ) = PushCoordinator(
        context,
        client,
        local,
        media,
        DefaultStoreFactory(),
        object : SessionMetadataStore() {
            override suspend fun isAuthorized() = true

            override suspend fun readAuthorizedUserId() = PeerId(account)
        },
        otherAccountUserIds = { listOf(account) },
    )

    @Test
    fun prepareAndKill() =
        runBlocking {
            if (InstrumentationRegistry.getArguments().getString("processDeathPhase") != "prepare") return@runBlocking
            postSeed()
            NotificationPresenter.ordered {
                var postedBeforeReturn = false
                NotificationPresenter.show(
                    context,
                    payload(2),
                    decision,
                    accountUserId = account,
                    onPosted = { postedBeforeReturn = true },
                )
                NotificationPresenter.show(context, payload(3), decision, accountUserId = account)
                assertFalse("follow-up content must coalesce", postedBeforeReturn)
                assertEquals(setOf(1, 2, 3), local.notificationLedger(chat).pending.keys)
                assertTrue(presentation().isFile)
                assertEquals(1, unreadCount())
                Process.killProcess(Process.myPid())
            }
        }

    @Test
    fun verifyBurstSurvivesKillWithoutRedelivery() =
        runBlocking {
            if (InstrumentationRegistry.getArguments().getString("processDeathPhase") != "verify") return@runBlocking
            val policy = InstrumentationRegistry.getArguments().getString("recoveryPolicy")
            val topicSettings =
                when (policy) {
                    "topicMute" -> NotifySettings(muteUntil = Int.MAX_VALUE, showPreviews = false)
                    "topicPreview" -> NotifySettings(showPreviews = false)
                    else -> null
                }
            val lookups = AtomicInteger()
            val countBeforeMembership = AtomicInteger()
            local.notifyDefaults = NotifyDefaults()
            local.notifyExceptions = listOfNotNull(topicSettings?.let { NotifyException("peer", PeerId(chat), it, topic) })
            local.setFolderMuted(folder.id, true)
            val media = MediaRepository(File(context.cacheDir, "notification-process-death"))
            lateinit var coordinator: PushCoordinator
            val client =
                Proxy.newProxyInstance(
                    MtprotoClient::class.java.classLoader,
                    arrayOf(MtprotoClient::class.java),
                ) { _, method, _ ->
                    check(method.name == "getFolderDialogs") { "Unexpected native call to ${method.name}" }
                    if (lookups.incrementAndGet() == 2) {
                        countBeforeMembership.set(unreadCount() ?: 0)
                        coordinator.folders =
                            if (policy == "folderMute") {
                                listOf(folder.copy(chatIds = listOf(PeerId(chat))))
                            } else {
                                listOf(folder.copy(excludeChatIds = listOf(PeerId(chat))))
                            }
                    }
                    Outcome.Err("offline")
                } as MtprotoClient
            coordinator = createCoordinator(client, media)
            try {
                assertEquals(setOf(1, 2, 3), local.notificationLedger(chat).pending.keys)
                coordinator.folders = listOf(folder)
                coordinator.setAccountUserId(account)
                val deadline = android.os.SystemClock.elapsedRealtime() + 6_000
                while (presentation().exists() && android.os.SystemClock.elapsedRealtime() < deadline) delay(10)
                assertFalse("recovery must resolve the presentation", presentation().exists())
                assertEquals(2, lookups.get())
                assertEquals(1, countBeforeMembership.get())
                val expected =
                    when (policy) {
                        "folderMute" -> listOf("message-1")
                        "topicMute" -> listOf("message-1", "message-3")
                        "topicPreview" -> List(3) { context.getString(R.string.push_hidden_body) }
                        else -> listOf("message-1", "message-2", "message-3")
                    }
                val messages =
                    androidx.core.app.NotificationCompat.MessagingStyle
                        .extractMessagingStyleFromNotification(posted()!!.notification)!!
                        .messages
                assertEquals(expected.size, unreadCount())
                assertEquals(expected, messages.map { it.text.toString() })
                assertEquals(setOf(1, 2, 3), local.notificationLedger(chat).pending.keys)
            } finally {
                coordinator.stop()
                media.shutdown()
                NotificationPresenter.ordered {
                    NotificationPresenter.cancel(context, chat, accountUserId = account)
                }
                local.notifyDefaults = null
                local.notifyExceptions = null
                local.setFolderMuted(folder.id, false)
            }
        }

    @Test
    @SdkSuppress(minSdkVersion = 30)
    fun failedDeferredJournalWriteKeepsSavedPresentationRetryable() =
        runBlocking {
            if (InstrumentationRegistry.getArguments().getString("processDeathPhase") != null) return@runBlocking
            val journal = presentation()
            val staging = File("${journal.path}.new")
            val blocker = File(staging, "blocker")
            val instanceKey = "org.monogram.push.instance"
            val revisionKey = "org.monogram.push.revision"
            var preview = true
            val policy =
                NotificationPresenter.DeferredPolicy(
                    isCurrent = { true },
                    decide = { decision.copy(preview = preview) },
                    requestRecovery = {},
                )
            NotificationPresenter.bindDeferredPolicy(account, policy)
            try {
                if (Build.VERSION.SDK_INT >= 33) {
                    InstrumentationRegistry
                        .getInstrumentation()
                        .uiAutomation
                        .grantRuntimePermission(context.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
                }
                val (savedRevision, savedInstance) =
                    NotificationPresenter.orderedForChat(chat, account) {
                        NotificationPresenter.cancel(context, chat, accountUserId = account)
                        local.saveNotificationLedger(chat, NotificationLedger())
                        NotificationChannels.ensure(context)
                        NotificationPresenter.show(context, payload(1), decision, accountUserId = account)
                        assertFalse(journal.exists())
                        // Submit immediately so msg 2 deterministically enters the <1s deferred path.
                        NotificationPresenter.show(context, payload(2), decision, accountUserId = account)
                        assertTrue("deferred presentation journal must be created", journal.exists())
                        val saved = journal.readText()
                        val snapshot = JSONObject(saved)
                        val revision = snapshot.getLong("revision")
                        val instance = snapshot.getString("instance")
                        assertTrue(revision > 0L)
                        assertTrue(instance.isNotEmpty())

                        // A directory at AtomicFile's staging path prevents replacing the saved revision.
                        check(staging.mkdir())
                        try {
                            check(blocker.createNewFile())
                            var fallbackPosted = false
                            NotificationPresenter.show(
                                context,
                                payload(3),
                                decision,
                                accountUserId = account,
                                onPosted = { fallbackPosted = true },
                            )
                            assertFalse(fallbackPosted)
                            assertEquals(saved, journal.readText())
                            assertEquals(setOf(1, 2), local.notificationLedger(chat).pending.keys)
                        } finally {
                            blocker.delete()
                            staging.delete()
                        }

                        local.saveNotificationLedger(chat, local.notificationLedger(chat).retain(setOf(1), upTo = null))
                        preview = false
                        revision to instance
                    }

                withTimeout(15_000) {
                    while (journal.exists() || posted()?.notification?.extras?.getLong(revisionKey) != savedRevision) delay(25)
                }
                val recovered = checkNotNull(posted()).notification
                assertEquals(savedInstance, recovered.extras.getString(instanceKey))
                val messages = checkNotNull(NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(recovered)).messages
                assertEquals(listOf(context.getString(R.string.push_hidden_body)), messages.map { it.text.toString() })
                val ledger = local.notificationLedger(chat)
                assertEquals(setOf(2), ledger.pending.keys)
                assertEquals(setOf(1), ledger.deleted)
            } finally {
                NotificationPresenter.unbindDeferredPolicy(account, policy)
                NotificationPresenter.ordered {
                    NotificationPresenter.cancel(context, chat, accountUserId = account)
                    local.saveNotificationLedger(chat, NotificationLedger())
                }
            }
        }

    @Test
    fun retriesRetainedPresentationAfterSettingsRefresh() =
        runBlocking {
            if (InstrumentationRegistry.getArguments().getString("processDeathPhase") != null) return@runBlocking
            val lookups = AtomicInteger()
            val client =
                Proxy.newProxyInstance(
                    MtprotoClient::class.java.classLoader,
                    arrayOf(MtprotoClient::class.java),
                ) { _, method, _ ->
                    when (method.name) {
                        "getFolderDialogs" -> {
                            lookups.incrementAndGet()
                            Outcome.Err("offline")
                        }

                        "getNotifySettings" -> {
                            Outcome.Ok(NotifySettings())
                        }

                        "getNotifyExceptions" -> {
                            Outcome.Ok(emptyList<NotifyException>())
                        }

                        "getFolders" -> {
                            Outcome.Ok(listOf(folder.copy(excludeChatIds = listOf(PeerId(chat)))))
                        }

                        else -> {
                            error("Unexpected native call to ${method.name}")
                        }
                    }
                } as MtprotoClient
            local.notifyDefaults = NotifyDefaults()
            local.notifyExceptions = emptyList()
            local.setFolderMuted(folder.id, true)
            val media = MediaRepository(File(context.cacheDir, "notification-process-death"))
            val coordinator = createCoordinator(client, media)
            try {
                postSeedWithRetainedPresentation()
                coordinator.folders = listOf(folder)
                coordinator.setAccountUserId(account)
                withTimeout(6_000) { while (lookups.get() < 3) delay(10) }
                delay(1_200)
                assertEquals(3, lookups.get())
                assertEquals(1, unreadCount())
                assertTrue(presentation().isFile)

                coordinator.refreshNotifySettings()

                withTimeout(6_000) { while (presentation().exists()) delay(10) }
                assertEquals(2, unreadCount())
                assertEquals(setOf(1, 3), local.notificationLedger(chat).pending.keys)
                assertEquals(3, lookups.get())
            } finally {
                coordinator.stop()
                media.shutdown()
                NotificationPresenter.ordered {
                    NotificationPresenter.cancel(context, chat, accountUserId = account)
                }
                local.notifyDefaults = null
                local.notifyExceptions = null
                local.setFolderMuted(folder.id, false)
            }
        }

    @Test
    fun retriesRetainedPresentationAfterFolderUpdate() =
        runBlocking {
            if (InstrumentationRegistry.getArguments().getString("processDeathPhase") != null) return@runBlocking
            val updates = MutableSharedFlow<MtprotoUpdate>()
            val folderReads = AtomicInteger()
            val client =
                Proxy.newProxyInstance(
                    MtprotoClient::class.java.classLoader,
                    arrayOf(MtprotoClient::class.java),
                ) { _, method, _ ->
                    when (method.name) {
                        "updates" -> {
                            updates
                        }

                        "sessionLost" -> {
                            emptyFlow<Unit>()
                        }

                        "isLocallyAuthorized" -> {
                            Outcome.Ok(true)
                        }

                        "getNotifySettings" -> {
                            Outcome.Ok(NotifySettings())
                        }

                        "getNotifyExceptions" -> {
                            Outcome.Ok(emptyList<NotifyException>())
                        }

                        "getFolders" -> {
                            folderReads.incrementAndGet()
                            Outcome.Err("offline")
                        }

                        else -> {
                            error("Unexpected native call to ${method.name}")
                        }
                    }
                } as MtprotoClient
            local.notifyDefaults = NotifyDefaults()
            local.notifyExceptions = emptyList()
            local.setFolderMuted(folder.id, true)
            val media = MediaRepository(File(context.cacheDir, "notification-process-death"))
            val coordinator = createCoordinator(client, media)
            try {
                postSeedWithRetainedPresentation()
                coordinator.start()
                withTimeout(6_000) { updates.subscriptionCount.first { it > 0 } }
                coordinator.setAccountUserId(account)
                withTimeout(6_000) { while (folderReads.get() < 3) delay(10) }
                // The confirmation-only pass follows the last policy attempt by one second.
                delay(1_500)
                assertEquals(3, folderReads.get())
                assertEquals(1, unreadCount())
                assertTrue(presentation().isFile)

                val resolvedFolder = folder.copy(excludeChatIds = listOf(PeerId(chat)))
                withTimeout(6_000) {
                    updates.emit(MtprotoUpdate.FoldersChanged(listOf(resolvedFolder)))
                    while (presentation().exists()) delay(10)
                }
                assertEquals(2, unreadCount())
                assertEquals(setOf(1, 3), local.notificationLedger(chat).pending.keys)
                assertEquals(3, folderReads.get())
            } finally {
                coordinator.stop()
                media.shutdown()
                NotificationPresenter.ordered {
                    NotificationPresenter.cancel(context, chat, accountUserId = account)
                }
                local.notifyDefaults = null
                local.notifyExceptions = null
                local.setFolderMuted(folder.id, false)
            }
        }
}
