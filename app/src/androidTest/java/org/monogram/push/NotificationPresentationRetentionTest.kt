package org.monogram.push

import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.monogram.core.common.push.NotificationDecision
import org.monogram.core.common.push.NotificationLedger
import org.monogram.core.common.push.NotificationLocalStore
import org.monogram.core.common.push.PushChannelKind
import org.monogram.core.common.push.parsePushPayload

@RunWith(AndroidJUnit4::class)
class NotificationPresentationRetentionTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val root = File(instrumentation.targetContext.cacheDir, "presentation-retention-${UUID.randomUUID()}")
    private val context = object : ContextWrapper(instrumentation.targetContext) {
        override fun getNoBackupFilesDir() = root
        override fun getApplicationContext(): Context = this
    }
    private val account = 987654321022L
    private val chat = 876543210133L
    private val id = NotificationPresenter.notificationId(chat, account)
    private val local = NotificationLocalStore(context, account)
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val decision = NotificationDecision(true, true, false, false, false, false, PushChannelKind.Private)

    @After
    fun cleanUp() = runBlocking {
        NotificationPresenter.ordered {
            NotificationPresenter.cancel(context, chat, accountUserId = account)
            local.saveNotificationLedger(chat, NotificationLedger())
            root.deleteRecursively()
            Unit
        }
    }

    @Test
    fun recoversFreshLegacyRecord() = runBlocking {
        val (instance, revision) = postSeed()
        val journal = journal(chat)
        val legacy = record(chat, instance, revision + 1)
        journal.writeText(legacy.toString())
        assertTrue(journal.setLastModified(System.currentTimeMillis() - 60_000))
        val modified = journal.lastModified()

        NotificationPresenter.recoverDeferredPosts(context, account, isAuthorized = { true }) {
            assertEquals(modified, journal.lastModified())
            return@recoverDeferredPosts { decision }
        }

        assertFalse(journal.exists())
        val posted = checkNotNull(manager.activeNotifications.firstOrNull { it.id == id }).notification
        assertEquals(revision + 1, posted.extras.getLong(REVISION))
        val messages = checkNotNull(NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(posted)).messages
        assertEquals(listOf("Synthetic deferred preview"), messages.map { it.text.toString() })
    }

    @Test
    fun discoveryPrunesExpiredFutureAndMalformedRecords() = runBlocking {
        val now = System.currentTimeMillis()
        val expiredLegacy = journal(chat).apply {
            writeText(record(chat, "expired", 1).toString())
            assertTrue(setLastModified(now - RETENTION_MS))
        }
        val expired = journal(chat + 1).apply {
            writeText(record(chat + 1, "expired", 1, now - RETENTION_MS).toString())
            assertTrue(setLastModified(now))
        }
        val future = journal(chat + 2).apply {
            writeText(record(chat + 2, "future", 1, now + RETENTION_MS).toString())
        }
        val malformed = journal(chat + 3).apply { writeText("{") }
        val otherAccount = account + 1
        val fresh = journal(chat, otherAccount).apply {
            writeText(record(chat, "fresh", 1, now).put("account", otherAccount).toString())
        }
        val ledger = NotificationLedger().append(1, null)
        local.saveNotificationLedger(chat, ledger)

        NotificationPresenter.recoverDeferredPosts(context, account, isAuthorized = { true }) {
            error("Invalid presentations must be discarded during discovery")
        }

        listOf(expiredLegacy, expired, future, malformed).forEach { assertFalse(it.exists()) }
        assertTrue(fresh.exists())
        assertEquals(ledger, local.notificationLedger(chat))
        assertFalse(manager.activeNotifications.any { it.id == id })
    }

    @Test
    fun recoveryPrunesRecordThatExpiresWhilePreparingPolicy() = runBlocking {
        val (instance, revision) = postSeed()
        val journal = journal(chat)
        val expiresAt = System.currentTimeMillis() + 5_000
        journal.writeText(record(chat, instance, revision + 1, expiresAt - RETENTION_MS).toString())
        var prepared = false

        NotificationPresenter.recoverDeferredPosts(context, account, isAuthorized = { true }) {
            prepared = true
            delay((expiresAt - System.currentTimeMillis()).coerceAtLeast(0))
            return@recoverDeferredPosts { error("Expired presentation must not reach policy evaluation") }
        }

        assertTrue(prepared)
        assertFalse(journal.exists())
        val posted = checkNotNull(manager.activeNotifications.firstOrNull { it.id == id }).notification
        assertEquals(revision, posted.extras.getLong(REVISION))
    }

    @Test
    fun finalRecoveryLeavesNewerSameIdRecordForItsOwnPass() = runBlocking {
        val (instance, revision) = postSeed()
        val journal = journal(chat)
        val initial = record(chat, instance, revision + 1, System.currentTimeMillis() - 60_000)
        journal.writeText(initial.toString())
        val newer = initial.put("saved_at", System.currentTimeMillis()).toString()

        NotificationPresenter.recoverDeferredPosts(context, account, isAuthorized = { true }) {
            NotificationPresenter.ordered { journal.writeText(newer) }
            return@recoverDeferredPosts { error("The old recovery reference must not evaluate the replacement") }
        }

        assertEquals(newer, journal.readText())
        val posted = checkNotNull(manager.activeNotifications.firstOrNull { it.id == id }).notification
        assertEquals(revision, posted.extras.getLong(REVISION))
    }

    @Test
    @SdkSuppress(minSdkVersion = 30)
    fun failedAtomicRenameUsesImmediateFallback() = runBlocking {
        postSeed {
            val journal = journal(chat)
            // AtomicFile can write staging but cannot rename it over a nonempty directory.
            check(journal.mkdir())
            check(File(journal, "blocker").createNewFile())
            var posted = false
            NotificationPresenter.show(context, payload(2), decision, accountUserId = account) { posted = true }
            assertTrue("An unreadable save must fall back to immediate posting", posted)
        }
        Unit
    }

    private suspend fun postSeed(afterSeed: () -> Unit = {}): Pair<String, Long> {
        if (Build.VERSION.SDK_INT >= 33) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        }
        NotificationPresenter.ordered {
            NotificationPresenter.cancel(context, chat, accountUserId = account)
            local.saveNotificationLedger(chat, NotificationLedger())
            NotificationChannels.ensure(context)
            NotificationPresenter.show(context, payload(1), decision, accountUserId = account)
            afterSeed()
        }
        val extras = withTimeout(3_000) {
            var active = manager.activeNotifications.firstOrNull { it.id == id }
            while (active == null) {
                delay(10)
                active = manager.activeNotifications.firstOrNull { it.id == id }
            }
            active.notification.extras
        }
        return checkNotNull(extras.getString("org.monogram.push.instance")) to extras.getLong(REVISION)
    }

    private fun payload(messageId: Int) = parsePushPayload(
        """{"loc_key":"MESSAGE_TEXT","loc_args":["Synthetic","message-$messageId"],"custom":{"from_id":$chat,"msg_id":$messageId}}""",
    )

    private fun journal(chat: Long, owner: Long = account): File {
        val directory = File(root, "notification-presentations")
        check(directory.isDirectory || directory.mkdirs())
        return File(directory, "${NotificationPresenter.notificationId(chat, owner)}.json")
    }

    private fun record(chat: Long, instance: String, revision: Long, savedAt: Long? = null) = JSONObject().apply {
        put("version", if (savedAt == null) 1 else 2)
        if (savedAt != null) put("saved_at", savedAt)
        put("account", account)
        put("chat", chat)
        put("instance", instance)
        put("revision", revision)
        put("kind", PushChannelKind.Private.name)
        put("title", "Synthetic sender")
        put("preview", true)
        put("ledger", NotificationLedger().append(2, null).encode())
        put("messages", JSONArray().put(JSONObject().apply {
            put("id", 2)
            put("text", "Synthetic deferred preview")
            put("time", System.currentTimeMillis())
        }))
    }

    private companion object {
        const val REVISION = "org.monogram.push.revision"
        const val RETENTION_MS = 24 * 60 * 60 * 1_000L
    }
}
