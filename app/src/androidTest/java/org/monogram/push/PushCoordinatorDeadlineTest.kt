package org.monogram.push

import android.app.NotificationManager
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.arkivanov.mvikotlin.main.store.DefaultStoreFactory
import java.io.File
import java.lang.reflect.Proxy
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.startCoroutineUninterceptedOrReturn
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.monogram.core.common.Outcome
import org.monogram.core.common.push.NotificationLocalStore
import org.monogram.core.database.SessionMetadataStore
import org.monogram.core.models.Folder
import org.monogram.core.models.NotifyDefaults
import org.monogram.core.models.NotifySettings
import org.monogram.core.models.PeerId
import org.monogram.network.bridge.MtprotoClient
import org.monogram.network.http.MediaRepository

@RunWith(AndroidJUnit4::class)
class PushCoordinatorDeadlineTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val account = 987654321013L
    private val chat = 876543210124L

    @Test
    fun settingsDeadlineStillDeliversWithAvailablePolicy() = runBlocking {
        scenario(settingsStalled = true)
    }

    @Test
    fun settingsDeadlinePreservesKnownMute() = runBlocking {
        scenario(settingsStalled = true, muted = true)
    }

    @Test
    fun folderDeadlineStillDeliversWithCachedPolicy() = runBlocking {
        scenario(folderStalled = true)
    }

    @Test
    fun folderFailureStillDeliversWithCachedPolicy() = runBlocking {
        scenario(folderFailed = true)
    }

    @Suppress("UNCHECKED_CAST")
    private suspend fun scenario(
        settingsStalled: Boolean = false,
        folderStalled: Boolean = false,
        folderFailed: Boolean = false,
        muted: Boolean = false,
    ) {
        if (Build.VERSION.SDK_INT >= 33) {
            InstrumentationRegistry.getInstrumentation().uiAutomation
                .executeShellCommand("pm grant ${context.packageName} android.permission.POST_NOTIFICATIONS")
                .use { descriptor -> java.io.FileInputStream(descriptor.fileDescriptor).use { it.readBytes() } }
        }
        val prefs = context.getSharedPreferences("monogram_notifications_$account", 0)
        prefs.edit().clear().commit()
        val store = NotificationLocalStore(context, account)
        val folder = Folder(id = 99123, title = "Groups", includeGroups = true)
        val folderLookup = CompletableDeferred<Unit>()
        val settingsLookup = CompletableDeferred<Unit>()
        val client = Proxy.newProxyInstance(
            MtprotoClient::class.java.classLoader,
            arrayOf(MtprotoClient::class.java),
        ) { _, method, args ->
            when (method.name) {
                "isLocallyAuthorized" -> Outcome.Ok(true)
                "getNotifySettings" -> {
                    settingsLookup.complete(Unit)
                    if (settingsStalled) {
                        val wait: suspend () -> Any? = { awaitCancellation() }
                        wait.startCoroutineUninterceptedOrReturn(args!!.last() as Continuation<Any?>)
                    } else {
                        Outcome.Ok(NotifySettings())
                    }
                }
                "getNotifyExceptions" -> Outcome.Ok(emptyList<Any>())
                "getFolders" -> Outcome.Ok(listOf(folder))
                "getFolderDialogs" -> {
                    folderLookup.complete(Unit)
                    if (folderStalled) {
                        val wait: suspend () -> Any? = { awaitCancellation() }
                        wait.startCoroutineUninterceptedOrReturn(args!!.last() as Continuation<Any?>)
                    } else {
                        Outcome.Err("offline")
                    }
                }
                "connect", "getHistoryPage" -> Outcome.Err("offline")
                else -> error("unexpected ${method.name}")
            }
        } as MtprotoClient
        if (!settingsStalled) {
            store.notifyDefaults = NotifyDefaults()
            store.notifyExceptions = emptyList()
        }
        if (muted) store.cacheNotifySettings("users", 0, NotifySettings(muteUntil = Int.MAX_VALUE))
        if (folderStalled || folderFailed) store.setFolderMuted(folder.id, true)
        val media = MediaRepository(File(context.cacheDir, "push-deadline-test"))
        val coordinator = PushCoordinator(context, client, store, media, DefaultStoreFactory(), SessionMetadataStore())
        try {
            NotificationChannels.ensure(context)
            coordinator.setAccountUserId(account)
            if (folderStalled || folderFailed) coordinator.folders = listOf(folder)
            val completed = CompletableDeferred<Unit>()
            coordinator.handleDecryptedFcmPayload(
                """{"loc_key":"MESSAGE_TEXT","loc_args":["Synthetic","deadline"],"custom":{"from_id":$chat,"msg_id":1}}""",
            ) { completed.complete(Unit) }
            withTimeout(8_000) { completed.await() }
            if (settingsStalled) assertEquals(Unit, withTimeout(1_000) { settingsLookup.await() })
            if (folderStalled || folderFailed) assertEquals(Unit, withTimeout(1_000) { folderLookup.await() })
            if (muted) {
                assertFalse(store.notificationLedger(chat).pending.containsKey(1))
            } else {
                assertEquals(setOf(1), store.notificationLedger(chat).pending.keys)
                val manager = context.getSystemService(NotificationManager::class.java)
                withTimeout(3_000) {
                    while (manager.activeNotifications.none { it.id == NotificationPresenter.notificationId(chat, account) }) delay(10)
                }
                assertNotNull(manager.activeNotifications.firstOrNull { it.id == NotificationPresenter.notificationId(chat, account) })
            }
        } finally {
            coordinator.stop()
            media.shutdown()
            NotificationPresenter.ordered { NotificationPresenter.cancel(context, chat, accountUserId = account) }
            prefs.edit().clear().commit()
        }
    }
}
