package org.monogram.push

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.AtomicFile
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.app.RemoteInput
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.content.LocusIdCompat
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.monogram.BubbleActivity
import org.monogram.MainActivity
import org.monogram.R
import org.monogram.core.common.push.BadgeSettings
import org.monogram.core.common.push.NotificationBadgePlan
import org.monogram.core.common.push.NotificationBatch
import org.monogram.core.common.push.NotificationConversation
import org.monogram.core.common.push.NotificationDecision
import org.monogram.core.common.push.NotificationLedger
import org.monogram.core.common.push.NotificationLocalStore
import org.monogram.core.common.push.NotificationMessage
import org.monogram.core.common.push.PeerNotificationMode
import org.monogram.core.common.push.PushChannelKind
import org.monogram.core.common.push.PushPayload
import org.monogram.core.common.push.bubbleFromShortcut
import org.monogram.core.common.push.callNotice
import org.monogram.core.common.push.conversationStyle
import org.monogram.core.common.push.evictedShareChatIds
import org.monogram.core.common.push.mayPostNotifications
import org.monogram.core.common.push.notificationHttpUrl
import org.monogram.core.common.push.parsePushPayload
import org.monogram.core.common.push.rankedShareChatIds
import org.monogram.core.common.push.shadeText
import org.monogram.core.common.push.shouldAttachBubble
import org.monogram.core.common.push.shouldAutoExpandBubble
import org.monogram.core.common.push.shouldRetryPostWithoutBubble
import java.io.DataInputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.coroutines.resume

internal fun isLegacyNotification(
    owner: Long,
    child: Boolean,
    legacySummary: Boolean,
): Boolean = owner <= 0L && (child || legacySummary)

internal class DeferredNotificationTiming {
    private val arrivals = ArrayDeque<Pair<Int, () -> Unit>>()

    fun update(
        messageIds: Set<Int>,
        arrivalId: Int,
        onPosted: (() -> Unit)?,
    ) {
        arrivals.removeAll { (messageId, _) -> messageId !in messageIds }
        if (arrivalId <= 0 || arrivalId !in messageIds || onPosted == null) return
        // Repeated deliveries can share one row, so they also need a bound of their own.
        if (arrivals.size == NotificationLedger.MAX_PENDING) arrivals.removeFirst()
        arrivals.addLast(arrivalId to onPosted)
    }

    fun drainEnqueued(messageIds: Set<Int>): List<() -> Unit> {
        // The payload's rows may be a subset of the unread ledger, including with previews hidden.
        val represented = arrivals.filter { (messageId, _) -> messageId in messageIds }.map { it.second }
        arrivals.clear()
        return represented
    }

    fun onEnqueued(messageIds: Set<Int>) {
        drainEnqueued(messageIds).forEach { onPosted -> runCatching(onPosted) }
    }
}

object NotificationPresenter {
    const val ACTION_OPEN_CHAT = "org.monogram.push.OPEN_CHAT"
    const val ACTION_REPLY = "org.monogram.push.REPLY"
    const val ACTION_MARK_READ = "org.monogram.push.MARK_READ"
    const val ACTION_MUTE = "org.monogram.push.MUTE"
    const val ACTION_OPEN_NOTIFICATIONS = "org.monogram.push.OPEN_NOTIFICATIONS"

    /** Fired when the user clears a chat notification from the shade. */
    const val ACTION_DISMISS = "org.monogram.push.DISMISS"
    const val EXTRA_CHAT_ID = "chat_id"
    const val EXTRA_MESSAGE_ID = "monogram_message_id"
    const val EXTRA_MAX_ID = "max_id"
    const val EXTRA_ACCOUNT_USER_ID = "account_user_id"
    const val KEY_TEXT_REPLY = "push_reply_text"

    const val GROUP_KEY = NotificationConversation.GROUP_KEY

    private fun groupKey(accountUserId: Long?): String = accountUserId?.let { "$GROUP_KEY.account.$it" } ?: GROUP_KEY

    /** Chat ids keep the sign bit clear, so the group summary can never collide with a chat id. */
    private const val SUMMARY_ID = Int.MIN_VALUE

    private const val MAX_SUMMARY_LINES = 5
    private const val EXTRA_BATCH_MESSAGE_ID = "org.monogram.push.batch_msg_id"
    private const val EXTRA_BATCH_EDITED = "org.monogram.push.batch_edited"
    private const val EXTRA_BATCH_TOPIC_ID = "org.monogram.push.batch_topic_id"

    private const val SYSTEM_UI_PACKAGE = "com.android.systemui"
    private const val BUBBLE_HEIGHT_DP = 600

    /** Accent Android tints the small icon and app name with, matching the launcher mark. */
    private const val NOTIFICATION_COLOR = 0xFF3E6F87.toInt()

    /** Last alert time per notification id, so a burst updates without beeping per message. */
    private val lastAlertAt = java.util.concurrent.ConcurrentHashMap<Int, Long>()

    /** Marks a notification that only counts hidden messages instead of listing their bodies. */
    private const val HIDDEN_MESSAGE_ID = -1

    private const val EXTRA_CHILD = "org.monogram.push.child"
    private const val EXTRA_UNREAD_COUNT = "org.monogram.push.unread_count"
    private const val EXTRA_REVISION = "org.monogram.push.revision"
    private const val EXTRA_INSTANCE = "org.monogram.push.instance"
    private const val EXTRA_CHANNEL_KIND = "org.monogram.push.channel_kind"
    private const val EXTRA_POLICY_INPUTS = "org.monogram.push.policy_inputs"
    private const val EXTRA_SHOW_IDENTITY = "org.monogram.push.show_identity"
    private const val MAX_PRESENTATIONS = 50
    private const val MAX_PRESENTATION_BYTES = 262_144
    private const val PRESENTATION_RETENTION_MS = 24 * 60 * 60 * 1_000L
    private const val MAX_DEFERRED_POST_ATTEMPTS = 3
    internal const val ACTIVE_MATERIALIZATION_WAIT_MS = 15_000L
    private const val ACTIVE_MATERIALIZATION_POLL_MS = 250L
    private val pendingPosts = mutableMapOf<Int, Pair<Notification, Long>>()
    private val lastPostAt = mutableMapOf<Int, Long>()
    private val lastQuietVisual = mutableMapOf<Int, Pair<Int, Pair<String?, String?>>>()
    private val observedActiveInstances = linkedSetOf<String>()

    internal class DeferredPolicy(
        val isCurrent: () -> Boolean,
        val decide: (PushPayload) -> NotificationDecision?,
        val requestRecovery: () -> Unit,
    )

    private val deferredPolicies = ConcurrentHashMap<Long, DeferredPolicy>()

    private data class PresentationRef(
        val account: Long,
        val chat: Long,
        val instance: String,
        val revision: Long,
        val savedAt: Long,
    )

    private data class SavedPresentation(
        val ref: PresentationRef,
        val data: JSONObject,
    )

    private abstract class DeferredPost(
        var ref: PresentationRef,
    ) : Runnable

    private class TimedPresentation(
        var candidate: Notification,
    ) {
        val arrivals = DeferredNotificationTiming()
        var onExactPost: (() -> Unit)? = null

        fun matches(
            notification: Notification,
            instance: String? = notification.extras.getString(EXTRA_INSTANCE),
        ): Boolean =
            candidate.extras.getLong(EXTRA_ACCOUNT_USER_ID) == notification.extras.getLong(EXTRA_ACCOUNT_USER_ID) &&
                candidate.extras.getLong(EXTRA_CHAT_ID) == notification.extras.getLong(EXTRA_CHAT_ID) &&
                candidate.extras.getString(EXTRA_INSTANCE) == instance
    }

    private val timedPresentations = linkedMapOf<Int, TimedPresentation>()
    private val deferredPosts = mutableMapOf<Int, DeferredPost>()
    private val deferredSummaries = mutableMapOf<Long?, Runnable>()
    private val summaryBadges = mutableMapOf<Long?, BadgeSettings>()
    private val enqueueQuota = EnqueueQuotaWindow(limit = 4, windowMs = 1_300L, minIntervalMs = 250L)
    private val recoveredAccounts = mutableSetOf<Long>()
    private val accountBarrierLock = ReentrantReadWriteLock()
    private val idLocks = KeyedLocks()
    private val stateLock = Any()
    private val summaryLock = Any()
    private val shortcutLock = Any()

    internal fun hasPendingPost(
        chatId: Long,
        accountUserId: Long? = null,
    ): Boolean = synchronized(stateLock) { notificationId(chatId, accountUserId) in pendingPosts }

    internal fun shouldAwaitActiveMaterialization(
        activePresent: Boolean,
        instanceObserved: Boolean,
        lastPostAtMs: Long?,
        nowMs: Long,
    ): Boolean =
        !activePresent &&
            !instanceObserved &&
            lastPostAtMs != null &&
            nowMs - lastPostAtMs in 0L until ACTIVE_MATERIALIZATION_WAIT_MS

    private fun recordObservedActiveInstance(instance: String?) {
        if (instance.isNullOrEmpty()) return
        synchronized(stateLock) {
            recordObservedActiveInstanceLocked(instance)
        }
    }

    private fun recordObservedActiveInstanceLocked(instance: String?) {
        if (instance.isNullOrEmpty()) return
        observedActiveInstances.remove(instance)
        if (observedActiveInstances.size >= MAX_PRESENTATIONS * 2) {
            observedActiveInstances.remove(observedActiveInstances.first())
        }
        observedActiveInstances.add(instance)
    }

    private val postHandler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
    private val workerCounter = AtomicInteger()
    private val presentationScheduler =
        NotificationLaneScheduler(
            Executors.newFixedThreadPool(4) { runnable ->
                Thread(runnable, "monogram-notify-${workerCounter.incrementAndGet()}").apply { isDaemon = true }
            },
        )

    private inline fun <T> withIdLock(
        id: Int,
        block: () -> T,
    ): T {
        val readLock = accountBarrierLock.readLock()
        readLock.lock()
        val entry = idLocks.lock(id)
        try {
            return block()
        } finally {
            idLocks.unlock(id, entry)
            readLock.unlock()
        }
    }

    private inline fun <T> withGlobalBarrier(block: () -> T): T {
        val writeLock = accountBarrierLock.writeLock()
        writeLock.lock()
        try {
            return block()
        } finally {
            writeLock.unlock()
        }
    }

    internal fun enqueue(block: () -> Unit) {
        presentationScheduler.enqueue(block)
    }

    internal fun enqueueForId(
        id: Int,
        block: () -> Unit,
    ) {
        presentationScheduler.enqueueForKey(id, block)
    }

    internal fun enqueueForChat(
        chatId: Long,
        accountUserId: Long? = null,
        block: () -> Unit,
    ) {
        enqueueForId(notificationId(chatId, accountUserId.takeIf { it != 0L }), block)
    }

    internal fun bindDeferredPolicy(
        account: Long,
        policy: DeferredPolicy,
    ) {
        deferredPolicies[account] = policy
    }

    internal fun unbindDeferredPolicy(
        account: Long,
        policy: DeferredPolicy,
    ) {
        deferredPolicies.remove(account, policy)
    }

    private fun deferredPolicy(account: Long?): DeferredPolicy? = account?.let(deferredPolicies::get)

    internal suspend fun <T> orderedForAccount(
        account: Long,
        block: (Long) -> T,
    ): T = presentationScheduler.orderedBarrier { block(account) }

    internal suspend fun <T> orderedForId(
        id: Int,
        block: () -> T,
    ): T = presentationScheduler.orderedForKey(id, block)

    internal suspend fun <T> orderedForChat(
        chatId: Long,
        account: Long,
        block: (Long) -> T,
    ): T = orderedForId(notificationId(chatId, account.takeIf { it != 0L })) { block(account) }

    internal suspend fun <T> orderedForPayload(
        payload: PushPayload,
        account: Long,
        block: (Long) -> T,
    ): T = orderedForId(notificationIdFor(payload, account.takeIf { it != 0L })) { block(account) }

    internal suspend fun <T> ordered(block: () -> T): T = presentationScheduler.ordered(block)

    private fun discardDeferredPost(
        id: Int,
        keepTiming: Boolean = false,
    ) {
        val removed =
            synchronized(stateLock) {
                if (!keepTiming) timedPresentations.remove(id)
                deferredPosts.remove(id)
            }
        removed?.let { postHandler.removeCallbacks(it) }
    }

    private fun trackPresentation(
        id: Int,
        notification: Notification,
        arrivalId: Int = 0,
        onPosted: (() -> Unit)? = null,
        previous: Notification = notification,
    ) {
        val messageIds = timingMessageIds(notification)
        synchronized(stateLock) {
            val timing =
                timedPresentations.remove(id)?.takeIf { it.matches(notification, previous.extras.getString(EXTRA_INSTANCE)) }
                    ?: if (onPosted != null) TimedPresentation(notification) else return
            timing.candidate = notification
            // A quiet visual repaint (or an ID-less payload) only has timing for its exact submission.
            timing.onExactPost = onPosted.takeIf { arrivalId <= 0 }
            timing.arrivals.update(messageIds, arrivalId, onPosted)
            if (timedPresentations.size == MAX_PRESENTATIONS) timedPresentations.remove(timedPresentations.keys.first())
            timedPresentations[id] = timing
        }
    }

    private fun forgetPresentationTiming(
        id: Int,
        ref: PresentationRef,
    ) {
        synchronized(stateLock) {
            val candidate = timedPresentations[id]?.candidate?.extras ?: return
            if (candidate.getLong(EXTRA_ACCOUNT_USER_ID) == ref.account && candidate.getLong(EXTRA_CHAT_ID) == ref.chat &&
                candidate.getString(EXTRA_INSTANCE) == ref.instance && candidate.getLong(EXTRA_REVISION) == ref.revision
            ) {
                timedPresentations.remove(id)
            }
        }
    }

    private fun postNotification(
        context: Context,
        id: Int,
        notification: Notification,
        reserved: Boolean = false,
    ): Result<Unit> =
        runCatching {
            val windowCount =
                if (reserved) {
                    synchronized(stateLock) {
                        enqueueQuota.currentCount(android.os.SystemClock.elapsedRealtime())
                    }
                } else {
                    reserveEnqueueSlotBlocking()
                }
            NotificationManagerCompat.from(context).notify(id, notification)
            if (notification.extras.getBoolean(EXTRA_CHILD)) {
                synchronized(stateLock) {
                    lastPostAt[id] = android.os.SystemClock.elapsedRealtime()
                }
            }
            org.monogram.core.common.PerfLog.mark(
                "notification:enqueue",
                0,
                "summary=${notification.flags and Notification.FLAG_GROUP_SUMMARY != 0} window_count=$windowCount",
            )
        }

    private fun timingMessageIds(notification: Notification): Set<Int> =
        batchMessages(notification)
            .map { it.messageId }
            .filter { it > 0 }
            .takeLast(NotificationBatch.MAX_MESSAGES)
            .toSet()

    private fun postPresentation(
        context: Context,
        id: Int,
        notification: Notification,
        reserved: Boolean = false,
    ): Result<Unit> =
        postNotification(context, id, notification, reserved = reserved).onSuccess {
            runCatching { completePresentationTiming(id, notification) }
        }

    private fun completePresentationTiming(
        id: Int,
        notification: Notification,
    ) {
        val messageIds = timingMessageIds(notification)
        val callbacks =
            synchronized(stateLock) {
                val timing = timedPresentations[id] ?: return
                if (!timing.matches(notification) || notification.extras.getLong(EXTRA_REVISION) <
                    timing.candidate.extras.getLong(EXTRA_REVISION)
                ) {
                    return
                }
                timedPresentations.remove(id)
                val list = timing.arrivals.drainEnqueued(messageIds).toMutableList()
                if (notification === timing.candidate) timing.onExactPost?.let(list::add)
                list
            }
        callbacks.forEach { callback -> runCatching(callback) }
    }

    private fun updateDelay(slots: Int = 1): Long =
        synchronized(stateLock) {
            enqueueQuota.delayMs(android.os.SystemClock.elapsedRealtime(), slots)
        }

    private fun tryReserveEnqueueSlots(slots: Int = 1): Long =
        synchronized(stateLock) {
            enqueueQuota.tryReserve(android.os.SystemClock.elapsedRealtime(), slots)
        }

    private fun reserveEnqueueSlotBlocking(): Int {
        while (true) {
            val waitMs =
                synchronized(stateLock) {
                    val now = android.os.SystemClock.elapsedRealtime()
                    val delay = enqueueQuota.tryReserve(now, 1)
                    if (delay == 0L) return enqueueQuota.currentCount(now)
                    delay
                }
            try {
                Thread.sleep(waitMs)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return synchronized(stateLock) {
                    enqueueQuota.forceRecord(android.os.SystemClock.elapsedRealtime())
                }
            }
        }
    }

    private fun presentationFile(
        context: Context,
        id: Int,
    ): AtomicFile = AtomicFile(File(context.noBackupFilesDir, "notification-presentations/$id.json"))

    private fun presentationIds(context: Context): List<Int> =
        File(context.noBackupFilesDir, "notification-presentations")
            .listFiles()
            .orEmpty()
            .mapNotNull {
                it.name
                    .removeSuffix(".bak")
                    .removeSuffix(".new")
                    .removeSuffix(".json")
                    .toIntOrNull()
            }.distinct()

    private fun readPresentationBytes(file: AtomicFile): ByteArray? =
        file.openRead().use { stream ->
            val size = stream.channel.size()
            if (size > MAX_PRESENTATION_BYTES) return@use null
            val bytes = ByteArray(size.toInt())
            DataInputStream(stream).readFully(bytes)
            bytes.takeIf { stream.read() == -1 }
        }

    private fun readPresentation(
        context: Context,
        id: Int,
        expected: PresentationRef? = null,
    ): SavedPresentation? {
        val file = presentationFile(context, id)
        val base = file.baseFile
        val saved =
            try {
                readPresentationBytes(file)?.let { bytes ->
                    val data = JSONObject(bytes.toString(Charsets.UTF_8))
                    val savedAt =
                        when (data.getInt("version")) {
                            // Read the mtime after AtomicFile has restored any legacy backup.
                            1 -> {
                                base.lastModified()
                            }

                            2 -> {
                                when (val timestamp = data.opt("saved_at")) {
                                    is Int -> timestamp.toLong()
                                    is Long -> timestamp
                                    else -> return@let null
                                }
                            }

                            else -> {
                                return@let null
                            }
                        }
                    val ref =
                        PresentationRef(
                            data.getLong("account"),
                            data.getLong("chat"),
                            data.getString("instance"),
                            data.getLong("revision"),
                            savedAt,
                        )
                    SavedPresentation(ref, data)
                }
            } catch (_: FileNotFoundException) {
                if (expected == null && !base.exists() && !File("${base.path}.bak").exists()) file.delete()
                return null
            } catch (_: IOException) {
                return null
            } catch (_: JSONException) {
                null
            }
        // A delayed callback may only prune the record it was scheduled for.
        if (expected != null && saved?.ref != expected) return null
        val now = System.currentTimeMillis()
        if (saved == null || saved.ref.savedAt <= 0L || saved.ref.savedAt > now ||
            now - saved.ref.savedAt >= PRESENTATION_RETENTION_MS ||
            saved.ref.chat == 0L || saved.ref.revision <= 0L || saved.ref.instance.isEmpty() ||
            notificationId(saved.ref.chat, saved.ref.account.takeUnless { it == 0L }) != id ||
            saved.data.optJSONArray("messages") == null
        ) {
            file.delete()
            return null
        }
        return saved
    }

    private fun savePresentation(
        context: Context,
        id: Int,
        notification: Notification,
        ledger: NotificationLedger,
        rewrite: PresentationRef? = null,
    ): PresentationRef? {
        val started =
            org.monogram.core.common.PerfLog
                .nowMs()
        val saved =
            runCatching {
                val file = presentationFile(context, id)
                val directory = file.baseFile.parentFile!!
                check(directory.isDirectory || directory.mkdirs())
                if (!file.baseFile.exists() && presentationIds(context).size >= MAX_PRESENTATIONS) {
                    presentationIds(context).take(MAX_PRESENTATIONS).forEach { readPresentation(context, it) }
                    check(presentationIds(context).size < MAX_PRESENTATIONS)
                }
                val messages = JSONArray()
                batchMessages(notification).takeLast(NotificationBatch.MAX_MESSAGES).forEach { message ->
                    messages.put(
                        JSONObject().apply {
                            put("id", message.messageId)
                            put("text", message.text.take(4096))
                            put("time", message.timestamp)
                            put("outgoing", message.outgoing)
                            put("sender", message.senderName?.take(256))
                            put("sender_key", message.senderKey?.take(256))
                            put("topic", message.topicId)
                            put("picture", message.pictureUri)
                            put("mime", message.pictureMimeType)
                            put("edited", message.edited)
                        },
                    )
                }
                val data =
                    JSONObject().apply {
                        put("version", 2)
                        put("account", notification.extras.getLong(EXTRA_ACCOUNT_USER_ID))
                        put("chat", notification.extras.getLong(EXTRA_CHAT_ID))
                        put("instance", notification.extras.getString(EXTRA_INSTANCE))
                        put("kind", notification.extras.getString(EXTRA_CHANNEL_KIND))
                        put("revision", notification.extras.getLong(EXTRA_REVISION))
                        put("preview", notification.extras.getBoolean("org.monogram.push.preview", true))
                        put("show_identity", notification.extras.getBoolean(EXTRA_SHOW_IDENTITY, true))
                        put(
                            "title",
                            notification.extras
                                .getCharSequence(NotificationCompat.EXTRA_TITLE)
                                ?.toString()
                                ?.take(256),
                        )
                        put(
                            "conversation",
                            NotificationCompat.MessagingStyle
                                .extractMessagingStyleFromNotification(notification)
                                ?.conversationTitle
                                ?.toString()
                                ?.take(256),
                        )
                        put("number", notification.number)
                        put("count", notification.extras.getInt(EXTRA_UNREAD_COUNT))
                        put("ledger", ledger.encode())
                        put("messages", messages)
                    }
                if (rewrite != null) check(readPresentation(context, id, rewrite) != null)
                val savedAt = rewrite?.savedAt ?: System.currentTimeMillis()
                val bytes = data.put("saved_at", savedAt).toString().toByteArray(Charsets.UTF_8)
                check(bytes.size <= MAX_PRESENTATION_BYTES)
                val stream = file.startWrite()
                try {
                    stream.write(bytes)
                    file.finishWrite(stream)
                } catch (failure: Exception) {
                    file.failWrite(stream)
                    throw failure
                }
                // AtomicFile can log a commit failure without throwing. Verify what readers can see.
                check(readPresentationBytes(file)?.contentEquals(bytes) == true)
                PresentationRef(
                    data.getLong("account"),
                    data.getLong("chat"),
                    data.getString("instance"),
                    data.getLong("revision"),
                    savedAt,
                )
            }.getOrNull()
        org.monogram.core.common.PerfLog.mark(
            "notification:presentation_commit",
            org.monogram.core.common.PerfLog
                .nowMs() - started,
            "success=${saved != null}",
        )
        return saved
    }

    internal suspend fun recoverDeferredPosts(
        context: Context,
        account: Long,
        isAuthorized: () -> Boolean,
        prepareDecision: suspend (Long) -> ((PushPayload) -> NotificationDecision?),
    ) {
        var claimed = false
        try {
            val candidates =
                ordered {
                    withGlobalBarrier {
                        val added = synchronized(stateLock) { isAuthorized() && recoveredAccounts.add(account) }
                        if (!added) return@withGlobalBarrier emptyList()
                        claimed = true
                        presentationIds(context).take(MAX_PRESENTATIONS).mapNotNull { id ->
                            val ref = readPresentation(context, id)?.ref ?: return@mapNotNull null
                            if (ref.account != account) return@mapNotNull null
                            id to ref
                        }
                    }
                }.toMutableList()
            val local = NotificationLocalStore(context, account)
            // Each post gets one more pass to confirm the revision, including silent Android quota drops.
            repeat(MAX_DEFERRED_POST_ATTEMPTS + 1) { attempt ->
                if (candidates.isEmpty() || !isAuthorized()) return
                delay(1_000)
                val iterator = candidates.iterator()
                while (iterator.hasNext()) {
                    if (!isAuthorized()) return
                    val (id, ref) = iterator.next()
                    val confirmed =
                        orderedForId(id) {
                            recoverDeferredPost(context, id, ref, local, isAuthorized, decide = null)
                        }
                    if (confirmed) iterator.remove()
                    if (confirmed || attempt == MAX_DEFERRED_POST_ATTEMPTS) continue
                    val wait = updateDelay()
                    if (wait > 0L) delay(wait)
                    val decide =
                        try {
                            prepareDecision(ref.chat)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            org.monogram.core.common.AppLog
                                .warn("notify", "recovery settings unavailable")
                            continue
                        }
                    val complete =
                        orderedForId(id) {
                            recoverDeferredPost(context, id, ref, local, isAuthorized, decide)
                        }
                    if (complete) iterator.remove()
                }
            }
        } finally {
            if (claimed) synchronized(stateLock) { recoveredAccounts.remove(account) }
        }
    }

    private fun recoverDeferredPost(
        context: Context,
        id: Int,
        ref: PresentationRef,
        local: NotificationLocalStore,
        isAuthorized: () -> Boolean,
        decide: ((PushPayload) -> NotificationDecision?)?,
    ): Boolean =
        withIdLock(id) {
            if (!isAuthorized() || synchronized(stateLock) { id in deferredPosts }) return true
            val data = readPresentation(context, id, ref)?.data ?: return true
            val (account, chat, instance, revision) = ref
            val manager = NotificationManagerCompat.from(context)

            fun activePost(): Notification? =
                manager.activeNotifications.firstOrNull { it.id == id }?.notification?.takeIf {
                    it.extras.getLong(EXTRA_ACCOUNT_USER_ID) == account &&
                        it.extras.getLong(EXTRA_CHAT_ID) == chat &&
                        it.extras.getString(EXTRA_INSTANCE) == instance &&
                        it.extras.getBoolean(EXTRA_CHILD)
                }
            val file = presentationFile(context, id)
            val post = activePost()
            if (post == null || post.extras.getLong(EXTRA_REVISION) > revision) {
                file.delete()
                return true
            }
            val postedRevision = post.extras.getLong(EXTRA_REVISION)
            val channel = if (Build.VERSION.SDK_INT >= 26) post.channelId else NotificationChannels.OTHER
            if (!local.notificationsEnabled || !notificationsEnabled(context) || !channelEnabled(context, channel)) {
                file.delete()
                return true
            }
            if (postedRevision < revision && (decide == null || updateDelay() > 0)) return false
            val current = local.notificationLedger(chat)
            var ledger = current
            NotificationLedger.decode(data.optString("ledger")).pending.forEach { (messageId, topic) ->
                if (messageId !in ledger.pending && ledger.accepts(messageId)) ledger = ledger.append(messageId, topic)
            }

            fun persistLedger() {
                if (ledger != current || local.notificationLedgerNeedsRetry(chat)) local.saveNotificationLedger(chat, ledger)
            }
            if (postedRevision == revision) {
                if (readPresentation(context, id, ref) == null) return true
                persistLedger()
                if (local.notificationLedgerNeedsRetry(chat)) return false
                file.delete()
                scheduleSummary(context, local.badgeSettings(), account)
                return true
            }
            checkNotNull(decide)
            val seed = deferredSeed(chat, data.optString("kind"))
            val rows = data.optJSONArray("messages") ?: JSONArray()
            val presentable =
                (0 until minOf(rows.length(), NotificationBatch.MAX_MESSAGES)).mapNotNull { index ->
                    val row = rows.optJSONObject(index) ?: return@mapNotNull null
                    val messageId = row.optInt("id")
                    if (messageId > 0 && messageId !in ledger.pending) return@mapNotNull null
                    val topic = row.optInt("topic").takeIf { it > 0 } ?: ledger.pending[messageId]
                    row to topic
                }
            if (presentable.isEmpty()) {
                file.delete()
                return true
            }
            val topics = (presentable.map { it.second } + ledger.pending.values).distinct()
            val decisions = topics.associateWith { decide(seed.copy(topicId = it)) ?: return false }
            val eligibleTopics = decisions.filterValues { it.show }
            val eligible = presentable.filter { (_, topic) -> topic in eligibleTopics }
            if (!isAuthorized()) return true
            synchronized(stateLock) {
                if (pendingPosts[id]?.first?.extras?.getLong(EXTRA_REVISION) == revision) pendingPosts.remove(id)
            }
            if (eligible.isEmpty()) {
                if (readPresentation(context, id, ref) != null) file.delete()
                return true
            }
            val preview =
                data.optBoolean("preview") && post.extras.getBoolean("org.monogram.push.preview", true) &&
                    eligibleTopics.values.all { it.preview }
            val showIdentity = preview && data.optBoolean("show_identity", true) && eligible.size == presentable.size
            val messages =
                eligible.map { (row, topic) ->
                    NotificationMessage(
                        row.optInt("id"),
                        if (preview) row.optString("text") else context.getString(R.string.push_hidden_body),
                        row.optLong("time"),
                        outgoing = row.optBoolean("outgoing"),
                        senderName = if (showIdentity && row.has("sender")) row.optString("sender") else null,
                        senderKey = if (showIdentity && row.has("sender_key")) row.optString("sender_key") else null,
                        topicId = topic,
                        pictureUri = if (preview && row.has("picture")) row.optString("picture") else null,
                        pictureMimeType = row.optString("mime", "image/jpeg"),
                        edited = row.optBoolean("edited"),
                    )
                }
            val title = if (showIdentity) data.optString("title") else context.getString(R.string.push_hidden_title)
            val count = maxOf(messages.size, ledger.pending.values.count { it in eligibleTopics })
            val replacement =
                builderFor(
                    context,
                    id,
                    channel,
                    title,
                    chat,
                    senderPerson(title, NotificationConversation.peerPersonKey(chat), null),
                    messages,
                    count =
                        if (data.optInt("number") == 0) {
                            0
                        } else if (data.optInt("number") == 1 && data.optInt("count") > 1) {
                            1
                        } else {
                            count
                        },
                    shortcutId = if (showIdentity) shortcutId(chat, account) else null,
                    largeIcon = if (showIdentity) post.getLargeIcon() else null,
                    pictureUri = null,
                    pictureBitmap = null,
                    conversationTitle = if (showIdentity && data.has("conversation")) data.optString("conversation") else null,
                    messageSenderName = null,
                    allowReply = true,
                    silent = true,
                    onlyAlertOnce = true,
                    maxId = 0,
                    category = NotificationCompat.CATEGORY_MESSAGE,
                    stayUntilOpened = false,
                    unreadCount = count,
                    accountUserId = account,
                    instance = instance,
                ).apply {
                    extras.putBoolean("org.monogram.push.preview", preview)
                    extras.putBoolean(EXTRA_SHOW_IDENTITY, showIdentity)
                    extras.putString(EXTRA_CHANNEL_KIND, seed.channelKind.name)
                    extras.putLong(EXTRA_REVISION, revision)
                }.build()
            if (readPresentation(context, id, ref) == null) return true
            persistLedger()
            if (activePost()?.extras?.getLong(EXTRA_REVISION) != postedRevision) return false
            if (!isAuthorized()) return true
            if (!local.notificationsEnabled || !notificationsEnabled(context) || !channelEnabled(context, channel)) {
                file.delete()
                return true
            }
            if (decisions.any { (topic, decision) ->
                    val latest = decide(seed.copy(topicId = topic))
                    latest == null || latest.show != decision.show || (preview && latest.show && !latest.preview)
                }
            ) {
                return false
            }
            if (readPresentation(context, id, ref) == null) return true
            if (!isAuthorized()) return true
            if (activePost()?.extras?.getLong(EXTRA_REVISION) != postedRevision) return false
            if (postPresentation(context, id, replacement).isFailure) {
                org.monogram.core.common.AppLog
                    .warn("notify", "recovery post failed; presentation retained")
            }
            false
        }

    private fun deferredSeed(
        chat: Long,
        kind: String?,
    ): PushPayload =
        parsePushPayload("""{"loc_key":"MESSAGE_TEXT","loc_args":[]}""").copy(
            chatId = chat,
            channelKind =
                PushChannelKind.entries.firstOrNull { it.name == kind } ?: when {
                    chat > 0 -> PushChannelKind.Private
                    chat <= -org.monogram.core.models.CHANNEL_PEER_OFFSET -> PushChannelKind.Channel
                    else -> PushChannelKind.Group
                },
        )

    private fun deferPost(
        context: Context,
        id: Int,
        notification: Notification,
        badge: BadgeSettings,
        accountUserId: Long?,
        ledger: NotificationLedger =
            NotificationLocalStore(context, accountUserId)
                .notificationLedger(notification.extras.getLong(EXTRA_CHAT_ID)),
        arrivalId: Int = 0,
        onPosted: (() -> Unit)? = null,
    ): Boolean {
        val policy = deferredPolicy(accountUserId)
        val ref = savePresentation(context, id, notification, ledger) ?: return false
        trackPresentation(id, notification, arrivalId, onPosted)
        queueDeferredPost(context, id, notification, ref, badge, accountUserId, retryAttempt = 0, queuedPolicy = policy)
        return true
    }

    private fun queueDeferredPost(
        context: Context,
        id: Int,
        notification: Notification,
        ref: PresentationRef,
        badge: BadgeSettings,
        accountUserId: Long?,
        retryAttempt: Int,
        queuedPolicy: DeferredPolicy?,
    ) {
        val existing =
            synchronized(stateLock) {
                pendingPosts[id] = notification to android.os.SystemClock.elapsedRealtime()
                deferredPosts[id]?.also { it.ref = ref }
            }
        if (existing != null) return
        val app = context.applicationContext
        val flush =
            object : DeferredPost(ref) {
                override fun run() =
                    enqueueForId(id) {
                        withIdLock(id) {
                            val isCurrentFlush = synchronized(stateLock) { deferredPosts[id] === this }
                            if (!isCurrentFlush) return@withIdLock
                            val manager = NotificationManagerCompat.from(app)
                            val peekLatest = synchronized(stateLock) { pendingPosts[id]?.first }
                            val activeNow = manager.activeNotifications.firstOrNull { it.id == id }?.notification
                            if (activeNow != null) {
                                recordObservedActiveInstance(activeNow.extras.getString(EXTRA_INSTANCE))
                            }
                            if (peekLatest != null) {
                                val instance = peekLatest.extras.getString(EXTRA_INSTANCE)
                                val (instanceObserved, postedAt) =
                                    synchronized(stateLock) {
                                        (instance != null && instance in observedActiveInstances) to lastPostAt[id]
                                    }
                                if (shouldAwaitActiveMaterialization(
                                        activePresent = activeNow != null,
                                        instanceObserved = instanceObserved,
                                        lastPostAtMs = postedAt,
                                        nowMs = android.os.SystemClock.elapsedRealtime(),
                                    )
                                ) {
                                    postHandler.postDelayed(this, ACTIVE_MATERIALIZATION_POLL_MS)
                                    return@withIdLock
                                }
                            }
                            val delay = tryReserveEnqueueSlots(1)
                            if (delay > 0) {
                                postHandler.postDelayed(this, delay)
                                return@withIdLock
                            }
                            val latest =
                                synchronized(stateLock) {
                                    deferredPosts.remove(id)
                                    pendingPosts.remove(id)?.first
                                }
                            val policy = deferredPolicy(accountUserId) ?: queuedPolicy
                            if (latest == null || policy?.isCurrent?.invoke() == false || readPresentation(app, id, this.ref) == null) {
                                forgetPresentationTiming(id, this.ref)
                                return@withIdLock
                            }
                            val local = NotificationLocalStore(app, accountUserId)
                            val channel =
                                if (Build.VERSION.SDK_INT >=
                                    Build.VERSION_CODES.O
                                ) {
                                    latest.channelId
                                } else {
                                    NotificationChannels.OTHER
                                }

                            fun canReplace() =
                                local.notificationsEnabled && notificationsEnabled(app) && channelEnabled(app, channel) &&
                                    manager.activeNotifications.any {
                                        it.id == id &&
                                            it.notification.extras.getString(EXTRA_INSTANCE) == latest.extras.getString(EXTRA_INSTANCE) &&
                                            it.notification.extras.getLong(EXTRA_REVISION) <= latest.extras.getLong(EXTRA_REVISION)
                                    }
                            if (!canReplace()) {
                                presentationFile(app, id).delete()
                                forgetPresentationTiming(id, this.ref)
                                return@withIdLock
                            }
                            val replacement =
                                if (policy == null) {
                                    latest
                                } else {
                                    revalidateDeferredPost(
                                        app,
                                        id,
                                        latest,
                                        channel,
                                        accountUserId,
                                        local,
                                        policy,
                                        this.ref,
                                        canReplace = ::canReplace,
                                    )
                                        ?: return@withIdLock
                                }
                            if (readPresentation(app, id, this.ref) == null || policy?.isCurrent?.invoke() == false || !canReplace()) {
                                forgetPresentationTiming(id, this.ref)
                                return@withIdLock
                            }
                            val posted = postPresentation(app, id, replacement, reserved = true).isSuccess
                            if (posted) {
                                synchronized(stateLock) {
                                    pendingPosts[id] = replacement to android.os.SystemClock.elapsedRealtime()
                                }
                                if (latest.extras.getBoolean("org.monogram.push.preview", true) &&
                                    !replacement.extras.getBoolean("org.monogram.push.preview", true)
                                ) {
                                    redactSummary(app, accountUserId)
                                }
                            } else {
                                org.monogram.core.common.AppLog
                                    .warn("notify", "deferred post failed; presentation retained")
                            }
                            confirmPresentation(app, id, replacement, this.ref, badge, accountUserId, retryAttempt, policy)
                            if (posted) scheduleSummary(app, badge, accountUserId)
                        }
                    }
            }
        synchronized(stateLock) {
            deferredPosts[id] = flush
        }
        postHandler.postDelayed(flush, 1_000)
    }

    private fun revalidateDeferredPost(
        context: Context,
        id: Int,
        post: Notification,
        channel: String,
        account: Long?,
        local: NotificationLocalStore,
        policy: DeferredPolicy,
        presentation: PresentationRef? = null,
        canReplace: () -> Boolean,
    ): Notification? {
        val chat = post.extras.getLong(EXTRA_CHAT_ID)
        val ledger = local.notificationLedger(chat)
        val original = batchMessages(post)
        val messages = original.filter { it.messageId <= 0 || it.messageId in ledger.pending }
        val seed = deferredSeed(chat, post.extras.getString(EXTRA_CHANNEL_KIND))
        val inputs = post.extras.getBundle(EXTRA_POLICY_INPUTS)

        fun policyInput(
            key: String,
            topic: Int?,
        ): PushPayload {
            val input = inputs?.getBundle(key)
            return seed.copy(
                topicId = topic,
                locKey = input?.getString("locKey") ?: seed.locKey,
                mention = input?.getBoolean("mention") == true,
                channelKind = PushChannelKind.entries.firstOrNull { it.name == input?.getString("kind") } ?: seed.channelKind,
            )
        }
        val rowInputs = messages.associateWith { policyInput(it.policyKey(), it.topicId ?: ledger.pending[it.messageId]) }
        val ledgerInputs = ledger.pending.map { (messageId, topic) -> policyInput(messageId.toString(), topic) }
        val decisions =
            (rowInputs.values + ledgerInputs).toSet().associateWith { input ->
                policy.decide(input) ?: run {
                    policy.requestRecovery()
                    return null
                }
            }
        val eligible = decisions.values.filter { it.show }
        val kept = messages.filter { decisions.getValue(rowInputs.getValue(it)).show }

        fun policyStillApplies(preview: Boolean): Boolean =
            decisions.all { (input, decision) ->
                val latest = policy.decide(input)
                latest != null && latest.show == decision.show && (!preview || !latest.show || latest.preview)
            }
        if (kept.isEmpty()) {
            if (policyStillApplies(preview = false)) {
                if (policy.isCurrent() && (presentation == null || readPresentation(context, id, presentation) != null)) {
                    presentationFile(context, id).delete()
                    presentation?.let { forgetPresentationTiming(id, it) }
                }
            } else {
                policy.requestRecovery()
            }
            return null
        }
        val hadPreview = post.extras.getBoolean("org.monogram.push.preview", true)
        val preview = hadPreview && eligible.all { it.preview }
        val count = maxOf(kept.size, ledgerInputs.count { decisions.getValue(it).show })
        val number = if (post.number == 0 || eligible.none { it.badge }) 0 else NotificationBadgePlan.number(count, local.badgeSettings())
        if (kept.size == original.size && preview == hadPreview &&
            count == post.extras.getInt(EXTRA_UNREAD_COUNT) && number == post.number
        ) {
            if (policyStillApplies(preview)) return post
            policy.requestRecovery()
            return null
        }

        // The queued title and person can come from a row removed by the current policy.
        val showIdentity = preview && post.extras.getBoolean(EXTRA_SHOW_IDENTITY, true) && kept.size == original.size
        val title =
            if (showIdentity) {
                post.extras
                    .getCharSequence(NotificationCompat.EXTRA_TITLE)
                    ?.toString()
                    .orEmpty()
            } else {
                accountQualifiedNotificationTitle(
                    context.getString(R.string.push_hidden_title),
                    accountLabel(context, account),
                    accountCount(context),
                )
            }
        val shown =
            if (showIdentity) {
                kept
            } else {
                kept.map { message ->
                    message.copy(
                        text = if (preview) message.text else context.getString(R.string.push_hidden_body),
                        senderName = null,
                        senderKey = null,
                        pictureUri = if (preview) message.pictureUri else null,
                    )
                }
            }
        val replacement =
            builderFor(
                context,
                id,
                channel,
                title,
                chat,
                senderPerson(title, NotificationConversation.peerPersonKey(chat), null),
                shown,
                count = number,
                shortcutId = if (showIdentity && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) post.shortcutId else null,
                largeIcon = if (showIdentity) post.getLargeIcon() else null,
                pictureUri = null,
                pictureBitmap = null,
                conversationTitle =
                    if (showIdentity) {
                        NotificationCompat.MessagingStyle
                            .extractMessagingStyleFromNotification(post)
                            ?.conversationTitle
                            ?.toString()
                    } else {
                        null
                    },
                messageSenderName = null,
                allowReply = chat != 0L,
                silent = true,
                onlyAlertOnce = true,
                maxId = 0,
                category = NotificationCompat.CATEGORY_MESSAGE,
                stayUntilOpened = false,
                unreadCount = count,
                accountUserId = account,
                instance = post.extras.getString(EXTRA_INSTANCE),
            ).apply {
                extras.putBoolean("org.monogram.push.preview", preview)
                extras.putBoolean(EXTRA_SHOW_IDENTITY, showIdentity)
                extras.putString(EXTRA_CHANNEL_KIND, seed.channelKind.name)
                extras.putLong(EXTRA_REVISION, post.extras.getLong(EXTRA_REVISION))
                extras.putBundle(EXTRA_POLICY_INPUTS, inputs)
            }.build()
        if (presentation != null && savePresentation(context, id, replacement, ledger, rewrite = presentation) == null) {
            policy.requestRecovery()
            return null
        }
        if (!canReplace()) return null
        if (!policyStillApplies(preview)) {
            policy.requestRecovery()
            return null
        }
        return replacement
    }

    private fun confirmPresentation(
        context: Context,
        id: Int,
        notification: Notification,
        ref: PresentationRef,
        badge: BadgeSettings,
        accountUserId: Long?,
        retryAttempt: Int = 0,
        policy: DeferredPolicy? = deferredPolicy(accountUserId),
    ) {
        postHandler.postDelayed({
            enqueueForId(id) {
                withIdLock(id) {
                    if (synchronized(stateLock) { id in deferredPosts }) return@withIdLock
                    val file = presentationFile(context, id)
                    if (readPresentation(context, id, ref) == null) {
                        forgetPresentationTiming(id, ref)
                        return@withIdLock
                    }
                    val active =
                        NotificationManagerCompat
                            .from(context)
                            .activeNotifications
                            .firstOrNull { it.id == id }
                            ?.notification
                    if (active == null || active.extras.getString(EXTRA_INSTANCE) != notification.extras.getString(EXTRA_INSTANCE) ||
                        active.extras.getLong(EXTRA_REVISION) >= notification.extras.getLong(EXTRA_REVISION)
                    ) {
                        file.delete()
                        forgetPresentationTiming(id, ref)
                    } else if (retryAttempt + 1 < MAX_DEFERRED_POST_ATTEMPTS) {
                        org.monogram.core.common.PerfLog
                            .mark("notification:deferred_retry", 0)
                        queueDeferredPost(context, id, notification, ref, badge, accountUserId, retryAttempt + 1, policy)
                    } else {
                        forgetPresentationTiming(id, ref)
                        org.monogram.core.common.AppLog
                            .warn("notify", "deferred post unconfirmed; presentation retained")
                    }
                }
            }
        }, 1_000)
    }

    private fun scheduleSummary(
        context: Context,
        badge: BadgeSettings,
        accountUserId: Long?,
        delay: Long = 1_000,
    ) {
        val app = context.applicationContext
        val refresh =
            synchronized(summaryLock) {
                summaryBadges[accountUserId] = badge
                if (accountUserId in deferredSummaries) return
                val runnable =
                    object : Runnable {
                        override fun run() =
                            enqueue {
                                synchronized(summaryLock) {
                                    if (deferredSummaries[accountUserId] !== this) return@synchronized
                                    deferredSummaries.remove(accountUserId)
                                    val latestBadge = summaryBadges.remove(accountUserId) ?: badge
                                    val started =
                                        org.monogram.core.common.PerfLog
                                            .nowMs()
                                    refreshSummaryNow(app, latestBadge, accountUserId)
                                    org.monogram.core.common.PerfLog.mark(
                                        "notification:summary",
                                        org.monogram.core.common.PerfLog
                                            .nowMs() - started,
                                    )
                                }
                            }
                    }
                deferredSummaries[accountUserId] = runnable
                runnable
            }
        postHandler.postDelayed(refresh, delay)
    }

    private fun redactSummary(
        context: Context,
        accountUserId: Long?,
    ) {
        synchronized(summaryLock) {
            val id = summaryId(accountUserId)
            val summary =
                NotificationManagerCompat
                    .from(context)
                    .activeNotifications
                    .firstOrNull { it.id == id && it.notification.flags and Notification.FLAG_GROUP_SUMMARY != 0 }
                    ?.notification ?: return
            val channel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) summary.channelId else NotificationChannels.OTHER
            val redacted =
                summaryBuilder(context, channel, accountUserId)
                    .setContentText(summary.extras.getCharSequence(NotificationCompat.EXTRA_TEXT))
                    .setNumber(summary.number)
                    .build()
            postNotification(context, id, redacted)
        }
    }

    internal fun clearLegacyNotifications(context: Context) {
        withGlobalBarrier {
            val prefs = context.getSharedPreferences("notification_migrations", Context.MODE_PRIVATE)
            if (prefs.getBoolean("account_scoped_shade", false)) return
            try {
                val manager = NotificationManagerCompat.from(context)
                val old =
                    manager.activeNotifications.filter { active ->
                        active.tag == null &&
                            isLegacyNotification(
                                active.notification.extras.getLong(EXTRA_ACCOUNT_USER_ID, 0L),
                                active.notification.extras.getBoolean(EXTRA_CHILD),
                                active.id == SUMMARY_ID && active.notification.flags and Notification.FLAG_GROUP_SUMMARY != 0,
                            )
                    }
                old.forEach {
                    manager.cancel(it.id)
                    discardDeferredPost(it.id)
                    presentationFile(context, it.id).delete()
                    synchronized(stateLock) { pendingPosts.remove(it.id) }
                    lastAlertAt.remove(it.id)
                }
                removeShareShortcuts(context, NotificationLocalStore(context).shareChatIds)
                prefs.edit().putBoolean("account_scoped_shade", true).commit()
            } catch (_: Exception) {
                org.monogram.core.common.AppLog
                    .warn("notify", "legacy notification cleanup deferred")
            }
        }
    }

    fun show(
        context: Context,
        payload: PushPayload,
        decision: NotificationDecision,
        folderId: Int? = null,
        avatarFile: File? = null,
        mode: PeerNotificationMode? = null,
        badge: BadgeSettings = BadgeSettings(),
        quiet: Boolean = false,
        pictureFile: File? = null,
        accountUserId: Long? = null,
        onPosted: (() -> Unit)? = null,
    ) {
        if (!decision.show) return
        val local = NotificationLocalStore(context, accountUserId)
        if (!local.notificationsEnabled || !notificationsEnabled(context)) return
        if (!mayPostNotifications(
                Build.VERSION.SDK_INT,
                ContextCompat.checkSelfPermission(
                    context,
                    android.Manifest.permission.POST_NOTIFICATIONS,
                ) == android.content.pm.PackageManager.PERMISSION_GRANTED,
            )
        ) {
            return
        }
        val chatId = payload.chatId ?: 0L
        val id = notificationIdFor(payload, accountUserId)
        withIdLock(id) {
            val active = activeBatch(context, id)
            val storedLedger = local.notificationLedger(chatId)
            var ledger = storedLedger
            if (!quiet && active == null && ledger.pending.isNotEmpty()) ledger = ledger.dismiss()
            val messageId = payload.messageId ?: 0
            if (!quiet && chatId != 0L && !ledger.accepts(messageId)) return
            val previousLedger = ledger
            if (!quiet && messageId in ledger.pending && active != null &&
                active.messages.none { it.messageId == messageId } &&
                active.messages.any { it.messageId >= messageId }
            ) {
                return
            }
            if (!quiet && chatId != 0L) ledger = ledger.append(messageId, payload.topicId)
            val preview = decision.preview && (!quiet || active?.preview != false)
            // A quiet repaint only refreshes a notification that is still in the shade.
            val quietVisual =
                if (quiet) messageId to (avatarFile?.absolutePath to pictureFile?.absolutePath) else null
            if (quiet &&
                (
                    active == null ||
                        active.messages.none {
                            it.messageId == payload.messageId
                        } || (messageId > 0 && messageId !in ledger.pending) ||
                        (avatarFile == null && pictureFile == null && preview == active.preview) ||
                        synchronized(stateLock) { lastQuietVisual[id] } == quietVisual
                )
            ) {
                return
            }
            val accountLabel = accountLabel(context, accountUserId)
            val baseTitle =
                if (preview) payload.title else context.getString(R.string.push_hidden_title)
            val title =
                accountQualifiedNotificationTitle(baseTitle, accountLabel, accountCount(context))
            val body = shadeText(preview, payload.body, context.getString(R.string.push_hidden_body))
            val channel =
                NotificationChannels.channelFor(
                    context = context,
                    kind = decision.channelKind,
                    folderId = folderId,
                    chatId = chatId,
                    chatTitle = payload.title,
                    custom = mode != null && !mode.isDefault,
                    sound = decision.sound,
                    popup = decision.popup,
                    store = local,
                )
            if (!channelEnabled(context, channel)) return
            val avatarBitmap = if (preview) avatarBitmap(avatarFile) else null
            val avatar = avatarBitmap?.let { IconCompat.createWithBitmap(it) }
            val now = System.currentTimeMillis()
            val repeated =
                payload.messageId?.takeIf { it > 0 }?.let { messageId ->
                    messageId in previousLedger.pending || active?.messages?.any { it.messageId == messageId } == true
                } == true
            val rawStyle = conversationStyle(payload, quiet || repeated, lastAlertAt[id] ?: 0L, now)
            val style =
                if (preview) {
                    rawStyle
                } else {
                    rawStyle.copy(
                        personName = title,
                        conversationTitle = null,
                        shortcutLabel = title,
                        messageSenderName = null,
                    )
                }
            val call = callNotice(payload.locKey, canAnswer = false, fullScreenAllowed = false)
            val person =
                senderPerson(
                    style.personName.ifBlank { title },
                    style.personKey ?: NotificationConversation.peerPersonKey(chatId),
                    avatar,
                )
            val shortcutId = style.shortcutId?.let { shortcutId(chatId, accountUserId) }
            val demoted = shortcutId != null && isConversationDemoted(context, shortcutId)
            val bubbleIcon =
                if (shouldAttachBubble(
                        enabled = NotificationLocalStore(context, accountUserId).bubblesEnabled,
                        conversation = shortcutId != null,
                        demoted = demoted,
                    )
                ) {
                    bubbleIcon(context, chatId, avatarBitmap)
                } else {
                    null
                }
            val shortcutPublished =
                shortcutId != null && !demoted &&
                    publishConversationShortcut(
                        context = context,
                        shortcutId = shortcutId,
                        chatId = chatId,
                        label =
                            accountQualifiedNotificationTitle(
                                style.shortcutLabel ?: title,
                                accountLabel,
                                accountCount(context),
                            ),
                        locusId = style.locusId ?: shortcutId,
                        person = person,
                        icon =
                            bubbleIcon ?: avatar ?: IconCompat.createWithResource(
                                context,
                                R.mipmap.ic_launcher,
                            ),
                        messageId = payload.messageId ?: 0,
                        bubble = bubbleIcon != null,
                        accountUserId = accountUserId,
                    )
            val incoming =
                NotificationMessage(
                    payload.messageId ?: 0,
                    body,
                    System.currentTimeMillis(),
                    outgoing = payload.scheduled,
                    senderName = style.messageSenderName,
                    senderKey = style.messagePersonKey,
                    topicId = payload.topicId,
                    pictureUri = if (preview) pictureUri(context, pictureFile)?.toString() else null,
                    pictureMimeType =
                        pictureFile?.let { file ->
                            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                            BitmapFactory.decodeFile(file.absolutePath, options)
                            options.outMimeType
                        } ?: "image/jpeg",
                )
            val previous =
                active?.messages.orEmpty().filter {
                    it.messageId != HIDDEN_MESSAGE_ID && (chatId == 0L || it.messageId <= 0 || it.messageId in ledger.pending)
                }
            val hidden = !preview
            val batch =
                if (quiet) {
                    incoming.pictureUri?.let { uri ->
                        NotificationBatch.attachPicture(
                            previous,
                            incoming.messageId,
                            uri,
                            incoming.pictureMimeType,
                        )
                    } ?: previous
                } else {
                    NotificationBatch.append(previous, incoming)
                }
            val count = maxOf(batch.size, ledger.pending.size)
            val shown =
                if (hidden) {
                    batch.map {
                        it.copy(text = body, senderName = null, senderKey = null, pictureUri = null)
                    }
                } else {
                    batch
                }
            if (shown.isEmpty()) return
            val silent =
                !style.countsAsNewAlert || payload.silent || (!decision.sound && mode?.sound != false)
            val builder =
                builderFor(
                    context = context,
                    id = id,
                    channel = channel,
                    title = title,
                    chatId = chatId,
                    person = person,
                    messages = shown,
                    count =
                        if (decision.badge) {
                            NotificationBadgePlan.number(count, badge)
                        } else {
                            0
                        },
                    unreadCount = count,
                    shortcutId = shortcutId,
                    largeIcon = avatarBitmap?.let { Icon.createWithBitmap(it) },
                    pictureUri = null,
                    pictureBitmap = null,
                    conversationTitle = style.conversationTitle,
                    messageSenderName = style.messageSenderName,
                    allowReply = style.reply,
                    silent = silent,
                    onlyAlertOnce = style.onlyAlertOnce || silent,
                    maxId = payload.maxId ?: 0,
                    category =
                        if (call.categoryCall) {
                            NotificationCompat.CATEGORY_CALL
                        } else if (call.call) {
                            NotificationCompat.CATEGORY_MISSED_CALL
                        } else {
                            NotificationCompat.CATEGORY_MESSAGE
                        },
                    stayUntilOpened = call.staysUntilOpened,
                    accountUserId = accountUserId,
                    instance = active?.instance,
                )
            builder.extras.putBoolean("org.monogram.push.preview", preview)
            builder.extras.putString(EXTRA_CHANNEL_KIND, decision.channelKind.name)
            if (deferredPolicy(accountUserId) != null) {
                builder.extras.putBundle(
                    EXTRA_POLICY_INPUTS,
                    Bundle().apply {
                        shown.forEach { message ->
                            val key = message.policyKey()
                            val matchesIncoming =
                                message.messageId == incoming.messageId &&
                                    (message.messageId > 0 || message.timestamp == incoming.timestamp)
                            if (matchesIncoming) {
                                putBundle(
                                    key,
                                    Bundle().apply {
                                        putString("locKey", payload.locKey)
                                        putBoolean("mention", payload.mention)
                                        putString("kind", decision.channelKind.name)
                                    },
                                )
                            } else {
                                active?.policyInputs?.getBundle(key)?.let { putBundle(key, it) }
                            }
                        }
                    },
                )
            }
            val bubbleShortcut =
                shortcutId?.takeIf {
                    bubbleFromShortcut(Build.VERSION.SDK_INT, it) && shortcutPublished && bubbleIcon != null
                }
            if (bubbleShortcut != null) {
                builder.setBubbleMetadata(
                    shortcutBubble(
                        bubbleShortcut,
                        suppressNotification = false,
                        expand = shouldAutoExpandBubble(true),
                    ),
                )
            }
            val hideSummaryPreview = !preview && active?.preview == true
            val arrivalId = if (quiet) 0 else messageId
            val shouldDefer =
                synchronized(stateLock) {
                    id in deferredPosts || lastPostAt[id]?.let { android.os.SystemClock.elapsedRealtime() - it < 1_000 } == true
                }
            if (chatId != 0L && active?.instance != null && !call.call && preview == active.preview && shouldDefer) {
                if (deferPost(
                        context,
                        id,
                        builder.setSilent(true).setOnlyAlertOnce(true).build(),
                        badge,
                        accountUserId,
                        ledger,
                        arrivalId,
                        onPosted,
                    )
                ) {
                    synchronized(stateLock) {
                        if (quietVisual != null) lastQuietVisual[id] = quietVisual else lastQuietVisual.remove(id)
                    }
                    if (!quiet &&
                        (ledger != storedLedger || local.notificationLedgerNeedsRetry(chatId))
                    ) {
                        local.saveNotificationLedger(chatId, ledger)
                    }
                    return
                }
                // Keep the saved revision's flush when its proposed replacement could not be journaled.
                if (synchronized(stateLock) { id in deferredPosts }) return
            }
            if (style.countsAsNewAlert && !payload.silent && (decision.sound || mode?.sound == false)) {
                lastAlertAt[id] = now
            }
            var notification = builder.build()
            discardDeferredPost(id, keepTiming = true)
            val hadPresentation = presentationFile(context, id).baseFile.exists()
            val retained = if (hadPresentation) savePresentation(context, id, notification, ledger) else null
            val trackTiming = retained != null || synchronized(stateLock) { id in timedPresentations }
            if (trackTiming) trackPresentation(id, notification, arrivalId, onPosted)
            var posted = postPresentation(context, id, notification)
            if (shouldRetryPostWithoutBubble(bubbleShortcut != null, posted.isFailure)) {
                notification = builder.setBubbleMetadata(null).build()
                if (trackTiming) trackPresentation(id, notification, onPosted = onPosted.takeIf { arrivalId <= 0 })
                posted = postPresentation(context, id, notification)
            }
            if (hideSummaryPreview) redactSummary(context, accountUserId)
            if (retained != null) {
                confirmPresentation(context, id, notification, retained, badge, accountUserId)
            } else {
                if (posted.isFailure) synchronized(stateLock) { timedPresentations.remove(id) }
                if (hadPresentation) deferredPolicy(accountUserId)?.requestRecovery?.invoke()
            }
            if (posted.isFailure) {
                org.monogram.core.common.AppLog
                    .warn("notify", "post failed")
            } else {
                if (!trackTiming) onPosted?.let { runCatching(it) }
                synchronized(stateLock) {
                    pendingPosts[id] = notification to android.os.SystemClock.elapsedRealtime()
                    if (quietVisual != null) lastQuietVisual[id] = quietVisual else lastQuietVisual.remove(id)
                }
                if (chatId != 0L && !quiet &&
                    (ledger != storedLedger || local.notificationLedgerNeedsRetry(chatId))
                ) {
                    local.saveNotificationLedger(chatId, ledger)
                }
                scheduleSummary(context, badge, accountUserId)
            }
        }
    }

    /**
     * Drops the conversation shortcut of a chat once the notification is cleared so a read chat
     * does not keep occupying a conversation slot.
     */

    /**
     * URI for a notification picture plus a read grant to SystemUI, which renders the notification.
     * A grant failure returns null so the notification is posted without the image instead of
     * showing a broken attachment.
     */
    private fun pictureUri(
        context: Context,
        file: File?,
    ): Uri? {
        if (file == null || !file.isFile) return null
        val uri =
            runCatching {
                FileProvider.getUriForFile(context, "${context.packageName}.files", file)
            }.getOrNull() ?: return null
        val granted =
            runCatching {
                context.grantUriPermission(
                    SYSTEM_UI_PACKAGE,
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }.isSuccess
        return uri.takeIf { granted }
    }

    fun removeShortcut(
        context: Context,
        chatId: Long,
        accountUserId: Long? = null,
    ) {
        if (chatId == 0L) return
        removeShareShortcuts(context, listOf(chatId), accountUserId)
    }

    private fun rememberShareChat(
        context: Context,
        chatId: Long,
        accountUserId: Long? = null,
    ): Int {
        val local = NotificationLocalStore(context, accountUserId)
        val maxCount = ShortcutManagerCompat.getMaxShortcutCountPerActivity(context)
        val (evicted, rank) =
            synchronized(shortcutLock) {
                val previous = local.shareChatIds
                val next = rankedShareChatIds(previous, chatId, maxCount)
                if (next != previous) local.shareChatIds = next
                evictedShareChatIds(previous, next) to next.indexOf(chatId).coerceAtLeast(0)
            }
        removeShareShortcuts(context, evicted, accountUserId)
        return rank
    }

    private fun removeShareShortcuts(
        context: Context,
        chatIds: List<Long>,
        accountUserId: Long? = null,
    ) {
        val ids = chatIds.filter { it != 0L }.map { shortcutId(it, accountUserId) }
        if (ids.isEmpty()) return
        runCatching {
            ShortcutManagerCompat.removeDynamicShortcuts(context, ids)
            if (Build.VERSION.SDK_INT >= 30) {
                ShortcutManagerCompat.removeLongLivedShortcuts(
                    context,
                    ids,
                )
            }
        }
    }

    /** A demoted conversation stays cached and is no longer dynamic. Do not push it back. */
    private fun isConversationDemoted(
        context: Context,
        shortcutId: String,
    ): Boolean {
        if (Build.VERSION.SDK_INT < 30) return false
        val cached =
            runCatching {
                ShortcutManagerCompat.getShortcuts(context, ShortcutManagerCompat.FLAG_MATCH_CACHED)
            }.getOrDefault(emptyList())
        val match = cached.firstOrNull { it.id == shortcutId } ?: return false
        return match.isCached && !match.isDynamic
    }

    /**
     * Drops every notification and conversation shortcut. Called on logout/session revoke so a
     * signed-out account leaves no chat names, avatars or reply actions behind in the shade.
     */
    fun clear(
        context: Context,
        accountUserId: Long? = null,
    ) = withGlobalBarrier {
        val local = NotificationLocalStore(context, accountUserId)
        synchronized(stateLock) {
            if (accountUserId == null) recoveredAccounts.clear() else recoveredAccounts.remove(accountUserId)
            timedPresentations.values.removeAll {
                accountUserId == null || it.candidate.extras.getLong(EXTRA_ACCOUNT_USER_ID) == accountUserId
            }
        }
        val cancelledSummaries =
            synchronized(summaryLock) {
                deferredSummaries.keys.toList().filter { accountUserId == null || it == accountUserId }.mapNotNull { owner ->
                    summaryBadges.remove(owner)
                    deferredSummaries.remove(owner)
                }
            }
        cancelledSummaries.forEach { postHandler.removeCallbacks(it) }
        presentationIds(context).forEach { id ->
            val owner = readPresentation(context, id)?.ref?.account
            if (accountUserId == null || owner == accountUserId) {
                discardDeferredPost(id)
                synchronized(stateLock) { pendingPosts.remove(id) }
                presentationFile(context, id).delete()
            }
        }
        val chatIds = local.notificationChatIds().toList()
        if (accountUserId == null) {
            val ids = synchronized(stateLock) { deferredPosts.keys.toList() }
            ids.forEach { discardDeferredPost(it) }
            synchronized(stateLock) {
                lastPostAt.clear()
                lastQuietVisual.clear()
                pendingPosts.clear()
            }
        } else {
            chatIds.forEach { chatId ->
                val id = notificationId(chatId, accountUserId)
                discardDeferredPost(id)
                synchronized(stateLock) {
                    lastPostAt.remove(id)
                    lastQuietVisual.remove(id)
                    pendingPosts.remove(id)
                }
            }
        }
        local.clearNotificationLedgers()
        if (accountUserId == null) {
            runCatching { NotificationManagerCompat.from(context).cancelAll() }
        } else {
            val manager = NotificationManagerCompat.from(context)
            manager.activeNotifications
                .filter {
                    it.notification.extras.getLong(EXTRA_ACCOUNT_USER_ID, 0L) == accountUserId
                }.forEach { manager.cancel(it.id) }
            chatIds.forEach { chatId -> manager.cancel(notificationId(chatId, accountUserId)) }
            manager.cancel(notificationId(SUMMARY_ID.toLong(), accountUserId))
            removeShareShortcuts(context, chatIds, accountUserId)
        }
        runCatching {
            if (accountUserId == null) lastAlertAt.clear()
        }
    }

    fun clearDisabled(
        context: Context,
        accountUserId: Long? = null,
    ) {
        withGlobalBarrier {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val manager = NotificationManagerCompat.from(context)
            manager.activeNotifications.forEach { active ->
                val owner =
                    active.notification.extras
                        .getLong(EXTRA_ACCOUNT_USER_ID, 0L)
                        .takeIf { it > 0L }
                if (owner != accountUserId && !(owner == null && accountUserId == null)) return@forEach
                val channel = manager.getNotificationChannel(active.notification.channelId)
                if (channel?.importance == android.app.NotificationManager.IMPORTANCE_NONE) {
                    discardDeferredPost(active.id)
                    synchronized(stateLock) { pendingPosts.remove(active.id) }
                    presentationFile(context, active.id).delete()
                    manager.cancel(active.id)
                }
            }
        }
    }

    fun cancel(
        context: Context,
        chatId: Long,
        badge: BadgeSettings = BadgeSettings(),
        accountUserId: Long? = null,
    ) {
        val id = notificationId(chatId, accountUserId)
        withIdLock(id) {
            discardDeferredPost(id)
            presentationFile(context, id).delete()
            synchronized(stateLock) {
                lastPostAt.remove(id)
                lastQuietVisual.remove(id)
                pendingPosts.remove(id)
            }
            val local = NotificationLocalStore(context, accountUserId)
            val previousLedger = local.notificationLedger(chatId)
            val dismissed = previousLedger.dismiss()
            if (dismissed != previousLedger) local.saveNotificationLedger(chatId, dismissed)
            NotificationManagerCompat.from(context).cancel(id)
            scheduleSummary(context, badge, accountUserId)
        }
    }

    fun suppressVisibleBubble(
        context: Context,
        chatId: Long,
        bubblesEnabled: Boolean,
        accountUserId: Long? = null,
    ): Boolean {
        if (!bubblesEnabled || Build.VERSION.SDK_INT < 30) return false
        val id = notificationId(chatId, accountUserId)
        return withIdLock(id) {
            val active =
                NotificationManagerCompat.from(context).activeNotifications.firstOrNull { it.id == id }
                    ?: return false
            val post = active.notification
            if (post.flags and Notification.FLAG_BUBBLE == 0) return false
            val metadata = post.bubbleMetadata ?: return false
            val shortcutId = metadata.shortcutId ?: return false
            discardDeferredPost(id)
            presentationFile(context, id).delete()
            synchronized(stateLock) { pendingPosts.remove(id) }
            if (metadata.isNotificationSuppressed && !metadata.autoExpandBubble) return true
            runCatching {
                val builder =
                    Notification.Builder
                        .recoverBuilder(context, post)
                        .setOnlyAlertOnce(true)
                        .setNumber(0)
                        .setBubbleMetadata(
                            Notification.BubbleMetadata
                                .Builder(shortcutId)
                                .setDesiredHeight(BUBBLE_HEIGHT_DP)
                                .setSuppressNotification(true)
                                .setAutoExpandBubble(false)
                                .build(),
                        )
                postNotification(context, id, builder.build()).getOrThrow()
            }.isSuccess
        }
    }

    /**
     * Re-posts the collapsed chat batch so the repeat timer alerts again. Returns false when the
     * notification is no longer in the shade.
     */
    fun realert(
        context: Context,
        chatId: Long,
        accountUserId: Long? = null,
    ): Boolean {
        val local = NotificationLocalStore(context, accountUserId)
        if (!local.notificationsEnabled || !notificationsEnabled(context)) return false
        val id = notificationId(chatId, accountUserId)
        return withIdLock(id) {
            val post = activeNotification(context, id) ?: return false
            val title =
                post.extras
                    .getCharSequence(NotificationCompat.EXTRA_TITLE)
                    ?.toString()
                    .orEmpty()
            val messages = batchMessages(post).ifEmpty { return false }
            val icon = post.getLargeIcon()
            val iconCompat =
                icon?.let { candidate ->
                    runCatching { candidate.loadDrawable(context)?.toBitmap() }
                        .getOrNull()
                        ?.let { IconCompat.createWithBitmap(it) }
                }
            val person = senderPerson(title, NotificationConversation.peerPersonKey(chatId), iconCompat)
            val builder =
                builderFor(
                    context = context,
                    id = id,
                    channel =
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            post.channelId
                        } else {
                            NotificationChannels.OTHER
                        },
                    title = title,
                    chatId = chatId,
                    person = person,
                    messages = messages,
                    count =
                        NotificationBadgePlan.number(
                            post.extras.getInt(EXTRA_UNREAD_COUNT, messages.size),
                            local.badgeSettings(),
                        ),
                    unreadCount = post.extras.getInt(EXTRA_UNREAD_COUNT, messages.size),
                    shortcutId =
                        if (chatId != 0L &&
                            post.extras.getBoolean(EXTRA_SHOW_IDENTITY, true)
                        ) {
                            shortcutId(chatId, accountUserId)
                        } else {
                            null
                        },
                    largeIcon = icon,
                    pictureUri = null,
                    pictureBitmap = null,
                    conversationTitle =
                        NotificationCompat.MessagingStyle
                            .extractMessagingStyleFromNotification(
                                post,
                            )?.conversationTitle
                            ?.toString(),
                    messageSenderName = null,
                    allowReply = chatId != 0L,
                    silent = false,
                    onlyAlertOnce = false,
                    maxId = 0,
                    category = NotificationCompat.CATEGORY_MESSAGE,
                    stayUntilOpened = false,
                    accountUserId = accountUserId,
                    instance = post.extras.getString(EXTRA_INSTANCE),
                )
            builder.extras.putBoolean(
                "org.monogram.push.preview",
                post.extras.getBoolean("org.monogram.push.preview", true),
            )
            builder.extras.putString(EXTRA_CHANNEL_KIND, post.extras.getString(EXTRA_CHANNEL_KIND))
            builder.extras.putBundle(EXTRA_POLICY_INPUTS, post.extras.getBundle(EXTRA_POLICY_INPUTS))
            builder.extras.putBoolean(EXTRA_SHOW_IDENTITY, post.extras.getBoolean(EXTRA_SHOW_IDENTITY, true))
            if (!(
                    Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || ContextCompat.checkSelfPermission(
                        context,
                        android.Manifest.permission.POST_NOTIFICATIONS,
                    ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                )
            ) {
                return false
            }
            val replacement = builder.build()
            if (!channelEnabled(context, replacement.channelId)) return false
            discardDeferredPost(id, keepTiming = true)
            postPresentation(context, id, replacement).isSuccess.also { success ->
                if (success) {
                    synchronized(stateLock) {
                        pendingPosts[id] = replacement to android.os.SystemClock.elapsedRealtime()
                    }
                }
            }
        }
    }

    private fun summaryId(accountUserId: Long?): Int = accountUserId?.let { notificationId(SUMMARY_ID.toLong(), it) } ?: SUMMARY_ID

    private fun accountLabel(
        context: Context,
        accountUserId: Long?,
    ): String? {
        if (accountUserId == null) return null
        val app = context.applicationContext as? org.monogram.MonogramApp ?: return null
        return runCatching {
            val accounts = app.accountRegistry.all()
            if (accounts.size < 2 || accounts.none { it.userId == accountUserId }) {
                null
            } else {
                "${context.getString(org.monogram.feature.settings.R.string.settings_account)} $accountUserId"
            }
        }.getOrNull()
    }

    private fun accountCount(context: Context): Int =
        runCatching {
            (context.applicationContext as? org.monogram.MonogramApp)?.accountRegistry?.all()?.size ?: 0
        }.getOrDefault(0)

    internal fun accountQualifiedNotificationTitle(
        title: String,
        accountLabel: String?,
        accountCount: Int,
    ): String = if (accountCount > 1 && accountLabel != null) "$title · $accountLabel" else title

    internal fun shortcutId(
        chatId: Long,
        accountUserId: Long?,
    ): String = accountUserId?.let { "account:$it:chat:$chatId" } ?: "chat:$chatId"

    private fun notificationsEnabled(context: Context): Boolean = NotificationManagerCompat.from(context).areNotificationsEnabled()

    private fun channelEnabled(
        context: Context,
        channelId: String,
    ): Boolean {
        if (!notificationsEnabled(context)) return false
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return true
        val manager =
            context.getSystemService(android.app.NotificationManager::class.java) ?: return false
        return manager.getNotificationChannel(channelId)?.importance != android.app.NotificationManager.IMPORTANCE_NONE
    }

    fun notificationId(
        chatId: Long,
        accountUserId: Long? = null,
    ): Int =
        if (accountUserId == null) {
            (chatId xor (chatId ushr 32)).toInt() and Int.MAX_VALUE
        } else {
            var hash = accountUserId xor (accountUserId ushr 32)
            hash = hash * 31 + chatId
            (hash xor (hash ushr 32)).toInt() and Int.MAX_VALUE
        }

    fun notificationActionsEnabled(
        context: Context,
        chatId: Long,
        accountUserId: Long? = null,
    ): Boolean {
        if (!notificationsEnabled(context)) return false
        val notification =
            activeNotification(context, notificationId(chatId, accountUserId)) ?: return false
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return true
        return NotificationManagerCompat
            .from(context)
            .getNotificationChannel(notification.channelId)
            ?.importance != android.app.NotificationManager.IMPORTANCE_NONE
    }

    /**
     * Payloads without a chat (contact joined, pinned, authorization) still need a stable id, so
     * different kinds do not overwrite each other in the shade.
     */
    fun notificationIdFor(
        payload: PushPayload,
        accountUserId: Long? = null,
    ): Int =
        payload.chatId?.let { notificationId(it, accountUserId) } ?: if (accountUserId == null) {
            "loc:${payload.locKey}".hashCode() and Int.MAX_VALUE
        } else {
            notificationId("loc:${payload.locKey}".hashCode().toLong(), accountUserId)
        }

    private fun builderFor(
        context: Context,
        id: Int,
        channel: String,
        title: String,
        chatId: Long,
        person: Person,
        messages: List<NotificationMessage>,
        count: Int,
        shortcutId: String?,
        largeIcon: Icon?,
        pictureUri: Uri?,
        pictureBitmap: Bitmap?,
        conversationTitle: String?,
        messageSenderName: String?,
        allowReply: Boolean,
        silent: Boolean,
        onlyAlertOnce: Boolean,
        maxId: Int,
        category: String,
        stayUntilOpened: Boolean,
        unreadCount: Int = count,
        accountUserId: Long? = null,
        instance: String? = null,
    ): NotificationCompat.Builder {
        val last = messages.last()
        val messageId = last.messageId.takeIf { it > 0 } ?: 0
        val self = selfPerson(context)
        val style = NotificationCompat.MessagingStyle(self)
        messages.forEach { message ->
            val senderName = message.senderName
            val author =
                when {
                    message.outgoing -> {
                        self
                    }

                    senderName != null -> {
                        senderPerson(
                            senderName,
                            message.senderKey ?: NotificationConversation.senderPersonKey(senderName),
                            null,
                        )
                    }

                    messageSenderName != null -> {
                        senderPerson(
                            messageSenderName,
                            person.key ?: NotificationConversation.peerPersonKey(chatId),
                            null,
                        )
                    }

                    else -> {
                        person
                    }
                }
            val entry =
                NotificationCompat.MessagingStyle.Message(message.text, message.timestamp, author)
            if (message.messageId != 0) {
                entry.extras.putInt(
                    EXTRA_BATCH_MESSAGE_ID,
                    message.messageId,
                )
            }
            if (message.edited) entry.extras.putBoolean(EXTRA_BATCH_EDITED, true)
            message.topicId?.let { entry.extras.putInt(EXTRA_BATCH_TOPIC_ID, it) }
            // Keep attachments with their message across thumbnail and avatar refreshes.
            message.pictureUri?.let { entry.setData(message.pictureMimeType, Uri.parse(it)) }
            style.addMessage(entry)
        }
        conversationTitle?.let { style.setConversationTitle(it) }
        val pictureStyle =
            pictureBitmap?.let {
                NotificationCompat.BigPictureStyle().bigPicture(it).setSummaryText(last.text)
            }
        val builder =
            NotificationCompat
                .Builder(context, channel)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setSmallIcon(R.drawable.ic_notification)
                .setColor(NOTIFICATION_COLOR)
                .setContentTitle(title)
                .setWhen(last.timestamp)
                .setContentText(last.text)
                .setStyle(pictureStyle ?: style)
                .setNumber(count)
                // Telegram shows the unread count for a collapsed chat (NotificationsController:5657).
                .apply {
                    if (unreadCount > 1) {
                        setSubText(
                            context.resources.getQuantityString(
                                R.plurals.push_new_messages,
                                unreadCount,
                                unreadCount,
                            ),
                        )
                    }
                }.setCategory(category)
                .setGroup(groupKey(accountUserId))
                .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
                .setAutoCancel(!stayUntilOpened)
                .setOnlyAlertOnce(onlyAlertOnce)
                .apply {
                    accountUserId?.let { extras.putLong(EXTRA_ACCOUNT_USER_ID, it) }
                }.setContentIntent(
                    pendingActivity(
                        context,
                        id,
                        openChatIntent(context, chatId, messageId, accountUserId),
                    ),
                ).setPriority(
                    if (silent) NotificationCompat.PRIORITY_DEFAULT else NotificationCompat.PRIORITY_HIGH,
                )
        if (shortcutId != null) builder.setShortcutId(shortcutId)
        builder.addPerson(person)
        if (largeIcon != null) builder.setLargeIcon(largeIcon)
        builder.setDeleteIntent(
            dismissIntent(
                context,
                id,
                chatId,
                messages.maxOf { it.messageId },
                accountUserId,
            ),
        )
        if (allowReply && chatId != 0L) {
            openLinkAction(context, id, last.text)?.let { builder.addAction(it) }
            builder
                .addAction(replyAction(context, id, chatId, messageId, maxId, accountUserId))
                .addAction(markReadAction(context, id, chatId, messageId, maxId, accountUserId))
                .addAction(muteAction(context, id, chatId, accountUserId))
                .addAction(notificationSettingsAction(context, id, accountUserId))
        }
        if (silent) builder.setSilent(true)
        builder.extras.putBoolean(EXTRA_CHILD, true)
        builder.extras.putLong(EXTRA_CHAT_ID, chatId)
        builder.extras.putString(EXTRA_INSTANCE, instance ?: UUID.randomUUID().toString())
        builder.extras.putInt(EXTRA_UNREAD_COUNT, unreadCount)
        builder.extras.putLong(EXTRA_REVISION, android.os.SystemClock.elapsedRealtimeNanos())
        return builder
    }

    private class ActiveBatch(
        val messages: List<NotificationMessage>,
        val count: Int,
        val preview: Boolean,
        val instance: String?,
        val policyInputs: Bundle?,
    )

    private fun activeNotification(
        context: Context,
        id: Int,
    ): Notification? {
        val active =
            NotificationManagerCompat
                .from(context)
                .activeNotifications
                .firstOrNull { it.id == id }
                ?.notification
        recordObservedActiveInstance(active?.extras?.getString(EXTRA_INSTANCE))
        return reconcilePendingPost(id, active)
    }

    private fun reconcilePendingPost(
        id: Int,
        active: Notification?,
    ): Notification? =
        synchronized(stateLock) {
            recordObservedActiveInstanceLocked(active?.extras?.getString(EXTRA_INSTANCE))
            val cached = pendingPosts[id] ?: return active
            if (id in deferredPosts) return cached.first
            if (active == null) {
                val instance = cached.first.extras.getString(EXTRA_INSTANCE)
                val observed = instance != null && instance in observedActiveInstances
                if (shouldAwaitActiveMaterialization(
                        activePresent = false,
                        instanceObserved = observed,
                        lastPostAtMs = cached.second,
                        nowMs = android.os.SystemClock.elapsedRealtime(),
                    )
                ) {
                    return cached.first
                }
            } else if (cached.first.extras.getLong(EXTRA_REVISION) >
                active.extras.getLong(
                    EXTRA_REVISION,
                )
            ) {
                return cached.first
            }
            pendingPosts.remove(id)
            active
        }

    private fun activeBatch(
        context: Context,
        id: Int,
    ): ActiveBatch? {
        val active = activeNotification(context, id) ?: return null
        return ActiveBatch(
            batchMessages(active),
            active.extras.getInt(EXTRA_UNREAD_COUNT, active.number.coerceAtLeast(0)),
            active.extras.getBoolean("org.monogram.push.preview", true),
            active.extras.getString(EXTRA_INSTANCE),
            active.extras.getBundle(EXTRA_POLICY_INPUTS),
        )
    }

    private fun NotificationMessage.policyKey(): String = if (messageId > 0) messageId.toString() else "time:$timestamp"

    private fun batchMessages(notification: Notification): List<NotificationMessage> {
        val style =
            NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(notification)
        val userKey = style?.user?.key
        return style?.messages.orEmpty().mapNotNull { message ->
            val text = message.text?.toString() ?: return@mapNotNull null
            NotificationMessage(
                messageId = message.extras.getInt(EXTRA_BATCH_MESSAGE_ID, 0),
                text = text,
                timestamp = message.timestamp,
                outgoing = NotificationConversation.isOutgoing(message.person?.key, userKey),
                senderName = message.person?.name?.toString(),
                senderKey = message.person?.key,
                edited = message.extras.getBoolean(EXTRA_BATCH_EDITED),
                topicId = message.extras.getInt(EXTRA_BATCH_TOPIC_ID, 0).takeIf { it > 0 },
                pictureUri = message.dataUri?.toString(),
                pictureMimeType = message.dataMimeType ?: "image/jpeg",
            )
        }
    }

    private fun selfPerson(context: Context): Person =
        Person
            .Builder()
            .setName(context.getString(R.string.push_you))
            .setKey(NotificationConversation.SELF_PERSON_KEY)
            .build()

    private fun senderPerson(
        name: String,
        key: String,
        avatar: IconCompat?,
    ): Person =
        Person
            .Builder()
            .setName(name)
            .setKey(key)
            .apply { if (avatar != null) setIcon(avatar) }
            .build()

    /** Re-posts the collapsed batch summary, or clears it when a chat notification left the shade. */
    fun refreshSummary(
        context: Context,
        badge: BadgeSettings = BadgeSettings(),
        accountUserId: Long? = null,
    ) {
        scheduleSummary(context, badge, accountUserId)
    }

    private fun refreshSummaryNow(
        context: Context,
        badge: BadgeSettings,
        accountUserId: Long? = null,
    ) {
        if (!NotificationLocalStore(
                context,
                accountUserId,
            ).notificationsEnabled || !notificationsEnabled(context)
        ) {
            return
        }
        val manager = NotificationManagerCompat.from(context)
        val summaryId = summaryId(accountUserId)
        val groupKey = groupKey(accountUserId)
        val snapshot = manager.activeNotifications
        val activeSummary =
            snapshot
                .firstOrNull {
                    it.id == summaryId && it.notification.flags and Notification.FLAG_GROUP_SUMMARY != 0
                }?.notification
        val active =
            snapshot.filter { active ->
                val owner =
                    active.notification.extras
                        .getLong(EXTRA_ACCOUNT_USER_ID, 0L)
                        .takeIf { it > 0L }
                owner == accountUserId || (owner == null && accountUserId == null)
            }
        val posts = active.associate { it.id to (it.notification to it.postTime) }.toMutableMap()
        val pendingIds = synchronized(stateLock) { pendingPosts.keys.toList() }
        if (pendingIds.isNotEmpty()) {
            val visible = snapshot.associateBy { it.id }
            pendingIds.forEach { id ->
                val visiblePost = visible[id]?.notification
                val current = if (synchronized(stateLock) { id in deferredPosts }) visiblePost else reconcilePendingPost(id, visiblePost)
                if (current == null) {
                    posts.remove(id)
                } else {
                    posts[id] = current to current.`when`
                }
            }
        }
        val children =
            posts
                .map { (id, value) -> Triple(id, value.first, value.second) }
                .filter { (_, notification, _) ->
                    notification.extras
                        .getLong(EXTRA_ACCOUNT_USER_ID, 0L)
                        .takeIf { it > 0L } == accountUserId &&
                        (
                            notification.group == GROUP_KEY || notification.group == groupKey ||
                                notification.extras.getBoolean(
                                    EXTRA_CHILD,
                                )
                        ) && notification.flags and Notification.FLAG_GROUP_SUMMARY == 0
                }.sortedByDescending { it.third }
        if (children.size < 2) {
            if (activeSummary == null) return
            val child = children.singleOrNull()
            if (child == null) {
                manager.cancel(summaryId)
                return
            }
            val visibleChild = snapshot.firstOrNull { it.id == child.first }?.notification
            if (visibleChild != null && visibleChild.group != activeSummary.group && child.second.group != activeSummary.group) {
                manager.cancel(summaryId)
                return
            }
            if (synchronized(stateLock) { child.first in deferredPosts } || visibleChild == null) {
                scheduleSummary(context, badge, accountUserId)
                return
            }
            val delay = tryReserveEnqueueSlots(1)
            if (delay > 0) {
                scheduleSummary(context, badge, accountUserId, delay)
                return
            }
            val detached =
                Notification.Builder
                    .recoverBuilder(context, child.second)
                    .setGroup(null)
                    .setOnlyAlertOnce(true)
                    .build()
            if (postNotification(context, child.first, detached, reserved = true).isSuccess) {
                synchronized(stateLock) {
                    val existing = pendingPosts[child.first]?.first
                    if (child.first !in deferredPosts &&
                        (existing == null || existing.extras.getLong(EXTRA_REVISION) <= detached.extras.getLong(EXTRA_REVISION))
                    ) {
                        pendingPosts[child.first] = detached to android.os.SystemClock.elapsedRealtime()
                    }
                }
            }
            // A summary cancellation cascades to its children. Android can silently drop the detach update.
            scheduleSummary(context, badge, accountUserId)
            return
        }
        val regroup =
            synchronized(stateLock) {
                children.filter { it.second.group != groupKey && it.first !in deferredPosts }
            }
        val delay = tryReserveEnqueueSlots(minOf(regroup.size, 2) + 1)
        if (delay > 0) {
            scheduleSummary(context, badge, accountUserId, delay)
            return
        }
        // Group-only repaints must not acknowledge a newer content revision that Android dropped.
        regroup.take(2).forEach { child ->
            val grouped =
                NotificationCompat
                    .Builder(context, child.second)
                    .setGroup(groupKey)
                    .setSilent(true)
                    .setOnlyAlertOnce(true)
                    .build()
            if (postNotification(context, child.first, grouped, reserved = true).isSuccess) {
                synchronized(stateLock) {
                    val existing = pendingPosts[child.first]?.first
                    if (child.first !in deferredPosts &&
                        (existing == null || existing.extras.getLong(EXTRA_REVISION) <= grouped.extras.getLong(EXTRA_REVISION))
                    ) {
                        pendingPosts[child.first] = grouped to android.os.SystemClock.elapsedRealtime()
                    }
                }
            }
        }
        if (regroup.size > 2) {
            scheduleSummary(context, badge, accountUserId)
            return
        }
        val channel =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                activeSummary?.channelId ?: children.first().second.channelId
            } else {
                NotificationChannels.OTHER
            }
        val total =
            children.sumOf {
                it.second.extras.getInt(
                    EXTRA_UNREAD_COUNT,
                    it.second.number.coerceAtLeast(1),
                )
            }
        val lines = NotificationCompat.InboxStyle()
        children.take(MAX_SUMMARY_LINES).forEach { (id, notification, _) ->
            val pendingHidden =
                synchronized(stateLock) {
                    pendingPosts[id]?.first?.extras?.getBoolean("org.monogram.push.preview", true) == false
                }
            if (notification.extras.getBoolean("org.monogram.push.preview", true) && pendingHidden) {
                lines.addLine(context.getString(R.string.push_hidden_body))
                return@forEach
            }
            val title =
                notification.extras
                    .getCharSequence(NotificationCompat.EXTRA_TITLE)
                    ?.toString()
            val text =
                notification.extras
                    .getCharSequence(NotificationCompat.EXTRA_TEXT)
                    ?.toString()
            val line =
                listOfNotNull(
                    title?.takeIf { it.isNotBlank() },
                    text?.takeIf { it.isNotBlank() },
                ).joinToString(": ")
            if (line.isNotBlank()) lines.addLine(line)
        }
        if (children.size > MAX_SUMMARY_LINES) {
            lines.setSummaryText(
                context.getString(
                    R.string.push_more_chats,
                    children.size - MAX_SUMMARY_LINES,
                ),
            )
        }
        val summary =
            summaryBuilder(context, channel, accountUserId)
                .setContentText(context.resources.getQuantityString(R.plurals.push_new_messages, total, total))
                .setStyle(lines)
                .setNumber(NotificationBadgePlan.number(total, badge))
                .build()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || ContextCompat.checkSelfPermission(
                context,
                android.Manifest.permission.POST_NOTIFICATIONS,
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            postNotification(context, summaryId, summary, reserved = true)
        }
    }

    private fun summaryBuilder(
        context: Context,
        channel: String,
        accountUserId: Long?,
    ): NotificationCompat.Builder =
        NotificationCompat
            .Builder(context, channel)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(NOTIFICATION_COLOR)
            .setContentTitle(context.getString(R.string.app_name))
            .setGroup(groupKey(accountUserId))
            .setGroupSummary(true)
            .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setAutoCancel(true)
            .apply { accountUserId?.let { extras.putLong(EXTRA_ACCOUNT_USER_ID, it) } }
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(pendingActivity(context, summaryId(accountUserId), openAppIntent(context)))

    private fun openLinkAction(
        context: Context,
        id: Int,
        body: String,
    ): NotificationCompat.Action? {
        val url = notificationHttpUrl(body) ?: return null
        val intent =
            Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val pending =
            PendingIntent.getActivity(
                context,
                id xor 3,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or immutableFlags(),
            )
        return NotificationCompat.Action
            .Builder(
                0,
                context.getString(R.string.push_open_link),
                pending,
            ).build()
    }

    private fun replyAction(
        context: Context,
        id: Int,
        chatId: Long,
        messageId: Int,
        maxId: Int,
        accountUserId: Long? = null,
    ): NotificationCompat.Action {
        val remote =
            RemoteInput
                .Builder(KEY_TEXT_REPLY)
                .setLabel(context.getString(R.string.push_reply_hint))
                .build()
        val intent =
            Intent(context, NotificationActionReceiver::class.java)
                .setAction(ACTION_REPLY)
                .putExtra(EXTRA_CHAT_ID, chatId)
                .putExtra(EXTRA_MESSAGE_ID, messageId)
                .putExtra(EXTRA_MAX_ID, maxId)
                .putExtra(EXTRA_ACCOUNT_USER_ID, accountUserId ?: 0L)
        val pending =
            PendingIntent.getBroadcast(
                context,
                id xor 1,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or mutableFlags(),
            )
        return NotificationCompat.Action
            .Builder(
                R.drawable.ic_push_reply,
                context.getString(R.string.push_reply),
                pending,
            ).addRemoteInput(remote)
            .setAllowGeneratedReplies(true)
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
            .setShowsUserInterface(false)
            .build()
    }

    private fun markReadAction(
        context: Context,
        id: Int,
        chatId: Long,
        messageId: Int,
        maxId: Int,
        accountUserId: Long? = null,
    ): NotificationCompat.Action {
        val intent =
            Intent(context, NotificationActionReceiver::class.java)
                .setAction(ACTION_MARK_READ)
                .putExtra(EXTRA_CHAT_ID, chatId)
                .putExtra(EXTRA_MESSAGE_ID, messageId)
                .putExtra(EXTRA_MAX_ID, maxId)
                .putExtra(EXTRA_ACCOUNT_USER_ID, accountUserId ?: 0L)
        val pending =
            PendingIntent.getBroadcast(
                context,
                id xor 2,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or immutableFlags(),
            )
        return NotificationCompat.Action
            .Builder(
                R.drawable.ic_push_read,
                context.getString(R.string.push_mark_read),
                pending,
            ).setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ)
            .setShowsUserInterface(false)
            .build()
    }

    private fun muteAction(
        context: Context,
        id: Int,
        chatId: Long,
        accountUserId: Long? = null,
    ): NotificationCompat.Action {
        val intent =
            Intent(context, NotificationActionReceiver::class.java)
                .setAction(ACTION_MUTE)
                .putExtra(EXTRA_CHAT_ID, chatId)
                .putExtra(EXTRA_ACCOUNT_USER_ID, accountUserId ?: 0L)
        val pending =
            PendingIntent.getBroadcast(
                context,
                id xor 8,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or immutableFlags(),
            )
        return NotificationCompat.Action
            .Builder(
                R.drawable.ic_push_read,
                context.getString(R.string.push_mute_hour),
                pending,
            ).setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_MUTE)
            .setShowsUserInterface(false)
            .build()
    }

    private fun notificationSettingsAction(
        context: Context,
        id: Int,
        accountUserId: Long?,
    ): NotificationCompat.Action {
        val pending =
            pendingActivity(
                context,
                id xor 16,
                openNotificationsIntent(context, accountUserId),
            )
        return NotificationCompat.Action
            .Builder(
                R.drawable.ic_notification,
                context.getString(R.string.push_notification_settings),
                pending,
            ).build()
    }

    fun showNotSent(
        context: Context,
        chatId: Long,
        accountUserId: Long? = null,
    ) {
        val id = notificationId(chatId, accountUserId)
        withIdLock(id) {
            val post = activeNotification(context, id) ?: return
            val messages =
                batchMessages(post) +
                    NotificationMessage(
                        0,
                        context.getString(R.string.push_not_sent),
                        System.currentTimeMillis(),
                    )
            repost(
                context,
                chatId,
                post,
                messages,
                silent = true,
                onlyAlertOnce = true,
                accountUserId = accountUserId,
            )
        }
    }

    fun editMessage(
        context: Context,
        chatId: Long,
        messageId: Int,
        text: String,
        badge: BadgeSettings,
        hideMedia: Boolean = false,
        accountUserId: Long? = null,
    ) {
        val id = notificationId(chatId, accountUserId)
        withIdLock(id) {
            val post = activeNotification(context, id) ?: return
            if (!post.extras.getBoolean("org.monogram.push.preview", true)) return
            val messages = batchMessages(post)
            if (messages.none { it.messageId == messageId }) return
            synchronized(stateLock) { lastQuietVisual.remove(id) }
            repost(
                context,
                chatId,
                post,
                messages.map {
                    if (it.messageId == messageId) {
                        it.copy(
                            text = text,
                            edited = true,
                            pictureUri = if (hideMedia) null else it.pictureUri,
                        )
                    } else {
                        it
                    }
                },
                silent = true,
                onlyAlertOnce = true,
                badge = badge,
                accountUserId = accountUserId,
                immediate = hideMedia,
            )
        }
    }

    fun dropUnscopedMessages(
        context: Context,
        ids: Set<Int>,
        badge: BadgeSettings,
        accountUserId: Long? = null,
    ) = withGlobalBarrier {
        val local = NotificationLocalStore(context, accountUserId)
        val activeChats =
            NotificationManagerCompat.from(context).activeNotifications.mapNotNull {
                it.notification.shortcutId
                    ?.removePrefix("chat:")
                    ?.toLongOrNull()
            }
        (local.notificationChatIds() + activeChats)
            .filter {
                it != 0L && it > -org.monogram.core.models.CHANNEL_PEER_OFFSET
            }.forEach { dropMessages(context, it, ids, null, badge, accountUserId = accountUserId) }
    }

    fun dropMessages(
        context: Context,
        chatId: Long,
        dropIds: Set<Int>,
        upTo: Int?,
        badge: BadgeSettings,
        topicId: Int? = null,
        accountUserId: Long? = null,
        dismissed: Boolean = false,
    ): Boolean {
        val id = notificationId(chatId, accountUserId)
        return withIdLock(id) {
            val post = activeNotification(context, id)
            val local = NotificationLocalStore(context, accountUserId)
            val activeMessageIds =
                post
                    ?.let(::batchMessages)
                    ?.map { it.messageId }
                    ?.toSet()
                    .orEmpty()
            val dropPlan =
                planDropMessages(
                    hasActivePost = post != null,
                    activeMessageIds = activeMessageIds,
                    dropIds = dropIds,
                    upTo = upTo,
                    topicId = topicId,
                    readLedger = { local.notificationLedger(chatId) },
                    saveLedger = { updated -> local.saveNotificationLedger(chatId, updated) },
                )
            if (!dropPlan.mutate || post == null) return dropPlan.hasRemainingState
            synchronized(stateLock) { lastQuietVisual.remove(id) }
            val ledger = dropPlan.ledger
            val messages = batchMessages(post)
            val kept =
                if (topicId == null) {
                    NotificationBatch.retain(messages, dropIds, upTo)
                } else {
                    messages.filter { message ->
                        message.topicId != topicId ||
                            NotificationBatch
                                .retain(listOf(message), dropIds, upTo)
                                .isNotEmpty()
                    }
                }
            val remaining =
                kept.ifEmpty {
                    ledger.pending.entries.toList().takeLast(8).map { (messageId, topic) ->
                        NotificationMessage(
                            messageId,
                            context.getString(R.string.push_hidden_body),
                            System.currentTimeMillis(),
                            topicId = topic,
                        )
                    }
                }
            if (remaining.isEmpty()) {
                if (upTo == null ||
                    !suppressVisibleBubble(
                        context,
                        chatId,
                        NotificationLocalStore(context, accountUserId).bubblesEnabled,
                        accountUserId,
                    )
                ) {
                    cancel(context, chatId, badge, accountUserId)
                    false
                } else {
                    true
                }
            } else {
                val replaceDismissed =
                    dismissed && synchronized(stateLock) { id in deferredPosts } &&
                        NotificationManagerCompat.from(context).activeNotifications.none { it.id == id }
                repost(
                    context,
                    chatId,
                    post,
                    remaining,
                    silent = true,
                    onlyAlertOnce = true,
                    badge = badge,
                    accountUserId = accountUserId,
                    replaceDismissed = replaceDismissed,
                )
                true
            }
        }
    }

    private fun repost(
        context: Context,
        chatId: Long,
        post: Notification,
        messages: List<NotificationMessage>,
        silent: Boolean,
        onlyAlertOnce: Boolean,
        accountUserId: Long? = null,
        badge: BadgeSettings = NotificationLocalStore(context, accountUserId).badgeSettings(),
        immediate: Boolean = false,
        replaceDismissed: Boolean = false,
    ) {
        val local = NotificationLocalStore(context, accountUserId)
        if (messages.isEmpty() || !local.notificationsEnabled || !notificationsEnabled(context)) return
        val id = notificationId(chatId, accountUserId)
        val title =
            post.extras
                .getCharSequence(NotificationCompat.EXTRA_TITLE)
                ?.toString()
                .orEmpty()
        val icon = post.getLargeIcon()
        val iconCompat =
            icon?.let { candidate ->
                runCatching { candidate.loadDrawable(context)?.toBitmap() }
                    .getOrNull()
                    ?.let { IconCompat.createWithBitmap(it) }
            }
        val person = senderPerson(title, NotificationConversation.peerPersonKey(chatId), iconCompat)
        val pendingCount = local.notificationLedger(chatId).pending.size
        val unreadCount = maxOf(messages.size, pendingCount)
        val builder =
            builderFor(
                context = context,
                id = id,
                channel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) post.channelId else NotificationChannels.OTHER,
                title = title,
                chatId = chatId,
                person = person,
                messages = messages,
                count = NotificationBadgePlan.number(unreadCount, badge),
                unreadCount = unreadCount,
                shortcutId =
                    if (chatId != 0L &&
                        post.extras.getBoolean(EXTRA_SHOW_IDENTITY, true)
                    ) {
                        shortcutId(chatId, accountUserId)
                    } else {
                        null
                    },
                largeIcon = icon,
                pictureUri = null,
                pictureBitmap = null,
                conversationTitle =
                    NotificationCompat.MessagingStyle
                        .extractMessagingStyleFromNotification(
                            post,
                        )?.conversationTitle
                        ?.toString(),
                messageSenderName = null,
                allowReply = chatId != 0L,
                silent = silent,
                onlyAlertOnce = onlyAlertOnce,
                maxId = 0,
                category = NotificationCompat.CATEGORY_MESSAGE,
                stayUntilOpened = false,
                accountUserId = accountUserId,
                instance = if (replaceDismissed) null else post.extras.getString(EXTRA_INSTANCE),
            )

        if (!mayPostNotifications(
                Build.VERSION.SDK_INT,
                ContextCompat.checkSelfPermission(
                    context,
                    android.Manifest.permission.POST_NOTIFICATIONS,
                ) == android.content.pm.PackageManager.PERMISSION_GRANTED,
            )
        ) {
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && NotificationManagerCompat
                .from(context)
                .getNotificationChannel(
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) post.channelId else NotificationChannels.OTHER,
                )?.importance == android.app.NotificationManager.IMPORTANCE_NONE
        ) {
            return
        }
        builder.extras.putBoolean(
            "org.monogram.push.preview",
            post.extras.getBoolean("org.monogram.push.preview", true),
        )
        builder.extras.putString(EXTRA_CHANNEL_KIND, post.extras.getString(EXTRA_CHANNEL_KIND))
        builder.extras.putBundle(EXTRA_POLICY_INPUTS, post.extras.getBundle(EXTRA_POLICY_INPUTS))
        builder.extras.putBoolean(EXTRA_SHOW_IDENTITY, post.extras.getBoolean(EXTRA_SHOW_IDENTITY, true))
        if (Build.VERSION.SDK_INT >= 30) {
            post.bubbleMetadata?.shortcutId?.let {
                builder.setBubbleMetadata(
                    shortcutBubble(
                        it,
                        suppressNotification = false,
                        expand = false,
                    ),
                )
            }
        }
        var replacement = builder.build()
        if (immediate || replaceDismissed) discardDeferredPost(id, keepTiming = true)
        if (replaceDismissed) {
            synchronized(stateLock) { pendingPosts.remove(id) }
            val policy = deferredPolicy(accountUserId)
            if (policy != null) {
                val channel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) post.channelId else NotificationChannels.OTHER

                fun canPost() =
                    policy.isCurrent() && local.notificationsEnabled && notificationsEnabled(context) &&
                        channelEnabled(context, channel) && NotificationManagerCompat.from(context).activeNotifications.none { it.id == id }
                if (!canPost()) return
                replacement = revalidateDeferredPost(
                    context,
                    id,
                    replacement,
                    channel,
                    accountUserId,
                    local,
                    policy,
                    canReplace = ::canPost,
                ) ?: return
                if (!canPost()) return
            }
        }
        if (synchronized(stateLock) { id in deferredPosts } && deferPost(context, id, replacement, badge, accountUserId)) {
            return
        }
        discardDeferredPost(id, keepTiming = true)
        val hadPresentation = presentationFile(context, id).baseFile.exists()
        val retained = savePresentation(context, id, replacement, local.notificationLedger(chatId))
        trackPresentation(id, replacement, previous = post)
        if (postPresentation(context, id, replacement).isSuccess) {
            synchronized(stateLock) {
                pendingPosts[id] = replacement to android.os.SystemClock.elapsedRealtime()
            }
            scheduleSummary(context, badge, accountUserId)
        } else if (retained == null) {
            synchronized(stateLock) { timedPresentations.remove(id) }
        }
        if (retained != null) {
            confirmPresentation(context, id, replacement, retained, badge, accountUserId)
        } else if (hadPresentation && !replaceDismissed) {
            deferredPolicy(accountUserId)?.requestRecovery?.invoke()
        }
    }

    private fun shortcutBubble(
        shortcutId: String,
        suppressNotification: Boolean,
        expand: Boolean,
    ): NotificationCompat.BubbleMetadata =
        NotificationCompat.BubbleMetadata
            .Builder(shortcutId)
            .setDesiredHeight(BUBBLE_HEIGHT_DP)
            .setAutoExpandBubble(expand)
            .setSuppressNotification(suppressNotification)
            .build()

    private fun publishConversationShortcut(
        context: Context,
        shortcutId: String,
        chatId: Long,
        label: String,
        locusId: String,
        person: Person,
        icon: IconCompat,
        messageId: Int,
        bubble: Boolean,
        accountUserId: Long? = null,
    ): Boolean {
        val rank = rememberShareChat(context, chatId, accountUserId)
        val shortcutPerson =
            Person
                .Builder()
                .setName(person.name)
                .setKey(person.key)
                .setUri(person.uri)
                .setIcon(person.icon)
                .setBot(person.isBot)
                .setImportant(true)
                .build()
        val shortcut =
            ShortcutInfoCompat
                .Builder(context, shortcutId)
                .setShortLabel(label.take(30).ifBlank { context.getString(R.string.app_name) })
                .setLongLabel(label)
                .setLocusId(LocusIdCompat(locusId))
                .setLongLived(true)
                .setIsConversation()
                .setRank(rank)
                .setPerson(shortcutPerson)
                .setIcon(icon)
                .setIntent(
                    if (bubble) {
                        bubbleChatIntent(context, chatId, messageId, accountUserId)
                    } else {
                        openChatIntent(context, chatId, messageId, accountUserId)
                    },
                ).build()
        return runCatching {
            ShortcutManagerCompat.pushDynamicShortcut(
                context,
                shortcut,
            )
        }.isSuccess
    }

    internal fun bubbleChatIntent(
        context: Context,
        chatId: Long,
        messageId: Int,
        accountUserId: Long? = null,
    ): Intent =
        Intent(context, BubbleActivity::class.java)
            .setAction(ACTION_OPEN_CHAT)
            .putExtra(EXTRA_CHAT_ID, chatId)
            .putExtra(EXTRA_MESSAGE_ID, messageId)
            .putExtra(EXTRA_ACCOUNT_USER_ID, accountUserId ?: 0L)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /** 108dp adaptive canvas; the picture stays inside the 72dp safe zone so the bubble is not a white ring. */
    private fun bubbleIcon(
        context: Context,
        chatId: Long,
        avatar: Bitmap?,
    ): IconCompat? {
        val density = context.resources.displayMetrics.density
        val canvasPx = (108f * density).toInt().coerceAtLeast(1)
        val safePx = (72f * density).toInt().coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(canvasPx, canvasPx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val inset = (canvasPx - safePx) / 2f
        val dest = RectF(inset, inset, inset + safePx, inset + safePx)
        val source =
            avatar ?: run {
                val drawable = context.getDrawable(R.mipmap.ic_launcher)
                val fallback = Bitmap.createBitmap(safePx, safePx, Bitmap.Config.ARGB_8888)
                drawable?.setBounds(0, 0, safePx, safePx)
                drawable?.draw(Canvas(fallback))
                fallback
            }
        canvas.save()
        canvas.clipPath(Path().apply { addOval(dest, Path.Direction.CW) })
        canvas.drawBitmap(
            source,
            null,
            dest,
            Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG),
        )
        canvas.restore()
        if (Build.VERSION.SDK_INT < 30) return IconCompat.createWithAdaptiveBitmap(bitmap)
        val file = File(context.cacheDir, "bubbles/$chatId.png")
        file.parentFile?.mkdirs()
        val written =
            runCatching {
                file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            }.isSuccess
        if (!written) return null
        val uri = pictureUri(context, file) ?: return null
        return IconCompat.createWithAdaptiveBitmapContentUri(uri)
    }

    private fun openNotificationsIntent(
        context: Context,
        accountUserId: Long?,
    ): Intent =
        Intent(context, MainActivity::class.java)
            .putExtra(
                EXTRA_ACCOUNT_USER_ID,
                accountUserId ?: 0L,
            ).setAction(ACTION_OPEN_NOTIFICATIONS)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)

    private fun pendingActivity(
        context: Context,
        requestCode: Int,
        intent: Intent,
    ): PendingIntent =
        PendingIntent.getActivity(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or immutableFlags(),
        )

    private fun dismissIntent(
        context: Context,
        id: Int,
        chatId: Long,
        maxId: Int,
        accountUserId: Long? = null,
    ): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            id xor 4,
            Intent(context, NotificationActionReceiver::class.java)
                .setAction(ACTION_DISMISS)
                // A deferred replacement must not update the visible notification's dismissal watermark.
                .setData(Uri.parse("monogram-dismiss://notification/$id/$maxId"))
                .putExtra(EXTRA_CHAT_ID, chatId)
                .putExtra(EXTRA_MESSAGE_ID, maxId)
                .putExtra(EXTRA_ACCOUNT_USER_ID, accountUserId ?: 0L),
            PendingIntent.FLAG_UPDATE_CURRENT or immutableFlags(),
        )

    private fun immutableFlags(): Int = if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0

    private fun mutableFlags(): Int = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0

    private fun openChatIntent(
        context: Context,
        chatId: Long,
        messageId: Int,
        accountUserId: Long? = null,
    ): Intent =
        Intent(context, MainActivity::class.java)
            .setAction(ACTION_OPEN_CHAT)
            .putExtra(EXTRA_CHAT_ID, chatId)
            .putExtra(EXTRA_MESSAGE_ID, messageId)
            .putExtra(EXTRA_ACCOUNT_USER_ID, accountUserId ?: 0L)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)

    private fun openAppIntent(context: Context): Intent =
        Intent(
            context,
            MainActivity::class.java,
        ).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)

    /** Bounded decode for the big-picture style; the file cap is enforced by the coordinator. */
    private fun decodePicture(file: File): Bitmap? = runCatching { BitmapFactory.decodeFile(file.absolutePath) }.getOrNull()

    private fun avatarBitmap(file: File?): Bitmap? {
        if (file == null || !file.isFile) return null
        val decoded = BitmapFactory.decodeFile(file.absolutePath) ?: return null
        return roundBitmap(decoded)
    }

    private fun roundBitmap(src: Bitmap): Bitmap {
        val size = minOf(src.width, src.height).coerceAtLeast(1)
        val x = (src.width - size) / 2
        val y = (src.height - size) / 2
        val squared = Bitmap.createBitmap(src, x, y, size, size)
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.shader = BitmapShader(squared, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        val r = size / 2f
        canvas.drawCircle(r, r, r, paint)
        return out
    }
}

internal data class NotificationDropResult(
    val mutate: Boolean,
    val ledger: NotificationLedger,
    val hasRemainingState: Boolean,
)

internal fun hasDropTarget(
    hasActivePost: Boolean,
    activeMessageIds: Set<Int>,
    ledger: NotificationLedger,
    dropIds: Set<Int>,
    upTo: Int?,
    topicId: Int?,
): Boolean {
    val ledgerMatches =
        ledger.pending.any { (msgId, topic) ->
            (topicId == null || topic == topicId) &&
                (msgId in dropIds || (upTo != null && (upTo == Int.MAX_VALUE || msgId <= upTo)))
        }
    if (ledgerMatches) return true
    if (!hasActivePost) return false
    if (upTo != null) return true
    return activeMessageIds.any { it in dropIds }
}

internal fun planDropMessages(
    hasActivePost: Boolean,
    activeMessageIds: Set<Int>,
    dropIds: Set<Int>,
    upTo: Int?,
    topicId: Int?,
    readLedger: () -> NotificationLedger,
    saveLedger: (NotificationLedger) -> Unit,
): NotificationDropResult {
    val previousLedger = readLedger()
    val ledger = previousLedger.retain(dropIds, upTo, topicId)
    if (ledger != previousLedger) saveLedger(ledger)
    if (!hasDropTarget(hasActivePost, activeMessageIds, previousLedger, dropIds, upTo, topicId)) {
        return NotificationDropResult(
            mutate = false,
            ledger = ledger,
            hasRemainingState = hasActivePost || ledger.pending.isNotEmpty(),
        )
    }
    return NotificationDropResult(
        mutate = true,
        ledger = ledger,
        hasRemainingState = hasActivePost || ledger.pending.isNotEmpty(),
    )
}

internal class KeyedLocks {
    internal class Entry(
        val lock: ReentrantLock = ReentrantLock(),
        var refs: Int = 0,
    )

    private val entries = HashMap<Int, Entry>()

    fun lock(key: Int): Entry {
        val entry =
            synchronized(entries) {
                entries.getOrPut(key) { Entry() }.also { it.refs++ }
            }
        entry.lock.lock()
        return entry
    }

    fun unlock(
        key: Int,
        entry: Entry,
    ) {
        entry.lock.unlock()
        synchronized(entries) {
            if (--entry.refs == 0) entries.remove(key)
        }
    }
}

internal class NotificationLaneScheduler(
    private val executor: Executor,
) {
    private class Lane {
        val queue = ArrayDeque<Runnable>()
        var running = false
    }

    private class PendingBarrier(
        val task: Runnable,
        val deferredKeyed: ArrayDeque<Pair<Int, Runnable>> = ArrayDeque(),
    )

    private val lanes = HashMap<Int, Lane>()
    private val pendingBarriers = ArrayDeque<PendingBarrier>()
    private var barrierRunning = false
    private var postBarrierKeyed = ArrayDeque<Pair<Int, Runnable>>()

    fun enqueue(block: () -> Unit) {
        executor.execute(block)
    }

    fun enqueueForKey(
        key: Int,
        block: () -> Unit,
    ) {
        val shouldStart =
            synchronized(lanes) {
                if (pendingBarriers.isNotEmpty()) {
                    pendingBarriers.last().deferredKeyed.addLast(key to Runnable(block))
                    false
                } else if (barrierRunning) {
                    postBarrierKeyed.addLast(key to Runnable(block))
                    false
                } else {
                    val lane = lanes.getOrPut(key) { Lane() }
                    lane.queue.addLast(Runnable(block))
                    if (lane.running) {
                        false
                    } else {
                        lane.running = true
                        true
                    }
                }
            }
        if (shouldStart) {
            executor.execute { drain(key) }
        }
    }

    fun enqueueBarrier(block: () -> Unit) {
        val startNow =
            synchronized(lanes) {
                if (!barrierRunning && pendingBarriers.isEmpty() && lanes.isEmpty()) {
                    barrierRunning = true
                    true
                } else {
                    pendingBarriers.addLast(PendingBarrier(Runnable(block)))
                    false
                }
            }
        if (startNow) {
            executor.execute { runBarrier(Runnable(block)) }
        }
    }

    private fun drain(key: Int) {
        var completedNormally = false
        try {
            while (true) {
                var barrierToRun: Runnable? = null
                val next =
                    synchronized(lanes) {
                        val lane =
                            lanes[key] ?: run {
                                completedNormally = true
                                return
                            }
                        if (lane.queue.isEmpty()) {
                            lane.running = false
                            lanes.remove(key)
                            if (lanes.isEmpty() && !barrierRunning && pendingBarriers.isNotEmpty()) {
                                val popped = pendingBarriers.removeFirst()
                                barrierRunning = true
                                postBarrierKeyed = popped.deferredKeyed
                                barrierToRun = popped.task
                            }
                            completedNormally = true
                            null
                        } else {
                            lane.queue.removeFirst()
                        }
                    }
                if (next == null) {
                    barrierToRun?.let { task -> executor.execute { runBarrier(task) } }
                    return
                }
                next.run()
            }
        } finally {
            if (!completedNormally) {
                var barrierToRun: Runnable? = null
                val hasMore =
                    synchronized(lanes) {
                        val lane = lanes[key]
                        if (lane == null) {
                            false
                        } else if (lane.queue.isEmpty()) {
                            lane.running = false
                            lanes.remove(key)
                            if (lanes.isEmpty() && !barrierRunning && pendingBarriers.isNotEmpty()) {
                                val popped = pendingBarriers.removeFirst()
                                barrierRunning = true
                                postBarrierKeyed = popped.deferredKeyed
                                barrierToRun = popped.task
                            }
                            false
                        } else {
                            true
                        }
                    }
                if (hasMore) executor.execute { drain(key) }
                barrierToRun?.let { task -> executor.execute { runBarrier(task) } }
            }
        }
    }

    private fun runBarrier(task: Runnable) {
        try {
            task.run()
        } finally {
            val startKeys = mutableListOf<Int>()
            var nextBarrier: Runnable? = null
            synchronized(lanes) {
                barrierRunning = false
                val deferred = postBarrierKeyed
                postBarrierKeyed = ArrayDeque()
                while (deferred.isNotEmpty()) {
                    val (key, block) = deferred.removeFirst()
                    val lane = lanes.getOrPut(key) { Lane() }
                    lane.queue.addLast(block)
                    if (!lane.running) {
                        lane.running = true
                        startKeys.add(key)
                    }
                }
                if (lanes.isEmpty() && pendingBarriers.isNotEmpty()) {
                    val popped = pendingBarriers.removeFirst()
                    barrierRunning = true
                    postBarrierKeyed = popped.deferredKeyed
                    nextBarrier = popped.task
                }
            }
            for (key in startKeys) {
                executor.execute { drain(key) }
            }
            nextBarrier?.let { next -> executor.execute { runBarrier(next) } }
        }
    }

    suspend fun <T> ordered(block: () -> T): T = orderedOn(::enqueue, block)

    suspend fun <T> orderedForKey(
        key: Int,
        block: () -> T,
    ): T = orderedOn({ enqueueForKey(key, it) }, block)

    suspend fun <T> orderedBarrier(block: () -> T): T = orderedOn(::enqueueBarrier, block)

    private suspend fun <T> orderedOn(
        submit: (() -> Unit) -> Unit,
        block: () -> T,
    ): T {
        val result = CompletableDeferred<Result<T>>()
        val state = AtomicInteger(0)
        try {
            suspendCancellableCoroutine<Unit> { continuation ->
                continuation.invokeOnCancellation { state.compareAndSet(0, 2) }
                submit {
                    if (!state.compareAndSet(0, 1)) return@submit
                    result.complete(runCatching(block))
                    continuation.resume(Unit)
                }
            }
        } finally {
            // A claimed mutation must finish before its caller releases account/read guards.
            if (state.get() == 1) withContext(NonCancellable) { result.await() }
        }
        return result.await().getOrThrow()
    }
}

/** Tracks the per-second Android notification enqueue quota so concurrent workers cannot overshoot it. */
internal class EnqueueQuotaWindow(
    private val limit: Int = 4,
    private val windowMs: Long = 1_000L,
    private val minIntervalMs: Long = 0L,
) {
    private val timestamps = ArrayDeque<Long>()

    private fun prune(nowMs: Long) {
        while (timestamps.isNotEmpty() && nowMs - timestamps.first() >= windowMs) {
            timestamps.removeFirst()
        }
    }

    fun currentCount(nowMs: Long): Int {
        prune(nowMs)
        return timestamps.size
    }

    fun delayMs(
        nowMs: Long,
        slots: Int = 1,
    ): Long {
        prune(nowMs)
        val windowWait = if (timestamps.size + slots <= limit) 0L else (timestamps.first() + windowMs - nowMs).coerceAtLeast(1L)
        val spacingWait =
            if (minIntervalMs > 0L && timestamps.isNotEmpty()) {
                (timestamps.last() + minIntervalMs - nowMs).coerceAtLeast(0L)
            } else {
                0L
            }
        return maxOf(windowWait, spacingWait)
    }

    fun tryReserve(
        nowMs: Long,
        slots: Int = 1,
    ): Long {
        val wait = delayMs(nowMs, slots)
        if (wait == 0L) repeat(slots) { timestamps.addLast(nowMs) }
        return wait
    }

    fun forceRecord(nowMs: Long): Int {
        prune(nowMs)
        timestamps.addLast(nowMs)
        return timestamps.size
    }
}
