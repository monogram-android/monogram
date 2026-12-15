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
import org.monogram.core.common.push.PushPayload
import org.monogram.core.common.push.bubbleFromShortcut
import org.monogram.core.common.push.callNotice
import org.monogram.core.common.push.conversationStyle
import org.monogram.core.common.push.decideNotification
import org.monogram.core.common.push.evictedShareChatIds
import org.monogram.core.common.push.mayPostNotifications
import org.monogram.core.common.push.notificationHttpUrl
import org.monogram.core.common.push.parsePushPayload
import org.monogram.core.common.push.rankedShareChatIds
import org.monogram.core.common.push.shadeText
import org.monogram.core.common.push.shouldAttachBubble
import org.monogram.core.common.push.shouldAutoExpandBubble
import org.monogram.core.common.push.shouldRetryPostWithoutBubble
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import kotlin.coroutines.resume
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

internal fun isLegacyNotification(
    owner: Long,
    child: Boolean,
    legacySummary: Boolean,
): Boolean = owner <= 0L && (child || legacySummary)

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
    private val summariesPosted = mutableSetOf<Long?>()
    private const val EXTRA_UNREAD_COUNT = "org.monogram.push.unread_count"
    private const val EXTRA_REVISION = "org.monogram.push.revision"
    private const val EXTRA_INSTANCE = "org.monogram.push.instance"
    private const val EXTRA_CHANNEL_KIND = "org.monogram.push.channel_kind"
    private const val MAX_PRESENTATIONS = 50
    private const val MAX_PRESENTATION_BYTES = 262_144
    private val pendingPosts = mutableMapOf<Int, Pair<Notification, Long>>()
    private val lastPostAt = mutableMapOf<Int, Long>()
    private val lastQuietVisual = mutableMapOf<Int, Pair<Int, Pair<String?, String?>>>()
    private val deferredPosts = mutableMapOf<Int, Runnable>()
    private val deferredSummaries = mutableMapOf<Long?, Runnable>()
    private val summaryBadges = mutableMapOf<Long?, BadgeSettings>()
    private val enqueueTimes = ArrayDeque<Long>()
    private val recoveredAccounts = mutableSetOf<Long>()

    @Synchronized
    internal fun hasPendingPost(chatId: Long, accountUserId: Long? = null): Boolean =
        notificationId(chatId, accountUserId) in pendingPosts
    private val postHandler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
    private val presentationWorker = Executors.newSingleThreadExecutor()

    internal fun enqueue(block: () -> Unit) {
        presentationWorker.execute(block)
    }

    internal suspend fun <T> orderedForAccount(account: Long, block: (Long) -> T): T =
        ordered { block(account) }

    internal suspend fun <T> ordered(block: () -> T): T {
        val result = CompletableDeferred<Result<T>>()
        val state = AtomicInteger(0)
        try {
            suspendCancellableCoroutine<Unit> { continuation ->
                continuation.invokeOnCancellation { state.compareAndSet(0, 2) }
                presentationWorker.execute {
                    if (!state.compareAndSet(0, 1)) return@execute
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

    private fun discardDeferredPost(id: Int) {
        deferredPosts.remove(id)?.let { postHandler.removeCallbacks(it) }
    }

    private fun postNotification(
        context: Context,
        id: Int,
        notification: Notification,
    ): Result<Unit> = runCatching {
        NotificationManagerCompat.from(context).notify(id, notification)
        val now = android.os.SystemClock.elapsedRealtime()
        enqueueTimes.addLast(now)
        while (enqueueTimes.isNotEmpty() && now - enqueueTimes.first() >= 1_000) enqueueTimes.removeFirst()
        if (notification.extras.getBoolean(EXTRA_CHILD)) {
            lastPostAt[id] = android.os.SystemClock.elapsedRealtime()
        }
        org.monogram.core.common.PerfLog.mark("notification:enqueue", 0,
            "summary=${notification.flags and Notification.FLAG_GROUP_SUMMARY != 0} window_count=${enqueueTimes.size}")
    }

    private fun updateDelay(slots: Int = 1): Long {
        val now = android.os.SystemClock.elapsedRealtime()
        while (enqueueTimes.isNotEmpty() && now - enqueueTimes.first() >= 1_000) enqueueTimes.removeFirst()
        return if (enqueueTimes.size + slots <= 4) 0 else (enqueueTimes.first() + 1_000 - now).coerceAtLeast(1)
    }

    private fun presentationFile(context: Context, id: Int): AtomicFile =
        AtomicFile(File(context.noBackupFilesDir, "notification-presentations/$id.json"))

    private fun presentationIds(context: Context): List<Int> =
        File(context.noBackupFilesDir, "notification-presentations").listFiles().orEmpty()
            .mapNotNull { it.name.removeSuffix(".bak").removeSuffix(".new").removeSuffix(".json").toIntOrNull() }
            .distinct()

    private fun readPresentation(context: Context, id: Int): JSONObject? = runCatching {
        presentationFile(context, id).openRead().use { stream ->
            check(stream.channel.size() <= MAX_PRESENTATION_BYTES)
            JSONObject(stream.bufferedReader().readText()).also { check(it.getInt("version") == 1) }
        }
    }.getOrNull()

    private fun savePresentation(
        context: Context,
        id: Int,
        notification: Notification,
        ledger: NotificationLedger,
    ): Boolean {
        val started = org.monogram.core.common.PerfLog.nowMs()
        val saved = runCatching {
            val file = presentationFile(context, id)
            val directory = file.baseFile.parentFile!!
            check(directory.isDirectory || directory.mkdirs())
            check(file.baseFile.exists() || presentationIds(context).size < MAX_PRESENTATIONS)
            val messages = JSONArray()
            batchMessages(notification).takeLast(NotificationBatch.MAX_MESSAGES).forEach { message ->
                messages.put(JSONObject().apply {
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
                })
            }
            val data = JSONObject().apply {
                put("version", 1)
                put("account", notification.extras.getLong(EXTRA_ACCOUNT_USER_ID))
                put("chat", notification.extras.getLong(EXTRA_CHAT_ID))
                put("instance", notification.extras.getString(EXTRA_INSTANCE))
                put("kind", notification.extras.getString(EXTRA_CHANNEL_KIND))
                put("revision", notification.extras.getLong(EXTRA_REVISION))
                put("preview", notification.extras.getBoolean("org.monogram.push.preview", true))
                put("title", notification.extras.getCharSequence(NotificationCompat.EXTRA_TITLE)?.toString()?.take(256))
                put("conversation", NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(notification)?.conversationTitle?.toString()?.take(256))
                put("number", notification.number)
                put("count", notification.extras.getInt(EXTRA_UNREAD_COUNT))
                put("ledger", ledger.encode())
                put("messages", messages)
            }.toString().toByteArray(Charsets.UTF_8)
            check(data.size <= MAX_PRESENTATION_BYTES)
            val stream = file.startWrite()
            try {
                stream.write(data)
                file.finishWrite(stream)
            } catch (failure: Exception) {
                file.failWrite(stream)
                throw failure
            }
        }.isSuccess
        org.monogram.core.common.PerfLog.mark("notification:presentation_commit",
            org.monogram.core.common.PerfLog.nowMs() - started, "success=$saved")
        return saved
    }

    @Synchronized
    internal fun recoverDeferredPosts(context: Context, account: Long, isAuthorized: () -> Boolean) {
        if (!isAuthorized() || !recoveredAccounts.add(account)) return
        val manager = NotificationManagerCompat.from(context)
        val active = manager.activeNotifications.associateBy { it.id }
        presentationIds(context).take(MAX_PRESENTATIONS).forEach { id ->
                if (id in deferredPosts) return@forEach
                val file = presentationFile(context, id)
                val data = readPresentation(context, id)
                val post = active[id]?.notification
                if (data != null && data.optLong("account") != account) return@forEach
                val chat = data?.optLong("chat") ?: 0L
                if (data == null || post == null || chat == 0L || notificationId(chat, account) != id ||
                    post.extras.getLong(EXTRA_ACCOUNT_USER_ID, 0L) != account ||
                    post.extras.getString(EXTRA_INSTANCE) != data.optString("instance") ||
                    !post.extras.getBoolean(EXTRA_CHILD)
                ) {
                    file.delete()
                    return@forEach
                }
                val local = NotificationLocalStore(context, account)
                val seed = parsePushPayload("""{"loc_key":"MESSAGE_TEXT","loc_args":[]}""").copy(
                    chatId = chat,
                    channelKind = runCatching {
                        org.monogram.core.common.push.PushChannelKind.valueOf(data.getString("kind"))
                    }.getOrElse { when {
                        chat > 0 -> org.monogram.core.common.push.PushChannelKind.Private
                        chat <= -org.monogram.core.models.CHANNEL_PEER_OFFSET -> org.monogram.core.common.push.PushChannelKind.Channel
                        else -> org.monogram.core.common.push.PushChannelKind.Group
                    } },
                )
                val defaults = local.notifyDefaults
                val peerSettings = local.notifyExceptions
                    ?.lastOrNull { it.chatId.value == chat && it.topicId == null }
                    ?.let { mapOf(chat to it.settings) }
                    .orEmpty()
                val policy = local.policy(
                    defaults?.users ?: org.monogram.core.models.NotifySettings(),
                    defaults?.chats ?: org.monogram.core.models.NotifySettings(),
                    defaults?.broadcasts ?: org.monogram.core.models.NotifySettings(),
                    peerSettings, emptySet(),
                ).copy(topicExceptions = local.notifyExceptions.orEmpty().mapNotNull { exception ->
                    exception.topicId?.let { (exception.chatId.value to it) to exception.settings }
                }.toMap())
                val now = (System.currentTimeMillis() / 1000).toInt()
                val decision = decideNotification(seed, policy, now, false)
                val channel = if (Build.VERSION.SDK_INT >= 26) post.channelId else NotificationChannels.OTHER
                if (!decision.show || !channelEnabled(context, channel)) {
                    file.delete()
                    return@forEach
                }
                val current = local.notificationLedger(chat)
                var ledger = current
                NotificationLedger.decode(data.optString("ledger")).pending.forEach { (messageId, topic) ->
                    if (ledger.accepts(messageId)) ledger = ledger.append(messageId, topic)
                }
                if (ledger != current) local.saveNotificationLedger(chat, ledger)
                if (post.extras.getLong(EXTRA_REVISION) >= data.optLong("revision")) {
                    file.delete()
                    return@forEach
                }
                val rows = data.optJSONArray("messages") ?: JSONArray()
                val preview = decision.preview && data.optBoolean("preview") && post.extras.getBoolean("org.monogram.push.preview", true) &&
                    (0 until minOf(rows.length(), NotificationBatch.MAX_MESSAGES)).all { index ->
                        val topic = rows.optJSONObject(index)?.optInt("topic")?.takeIf { it > 0 }
                        decideNotification(seed.copy(topicId = topic), policy, now, false).preview
                    }
                val messages = (0 until minOf(rows.length(), NotificationBatch.MAX_MESSAGES)).mapNotNull { index ->
                    val row = rows.optJSONObject(index) ?: return@mapNotNull null
                    val messageId = row.optInt("id")
                    if (messageId > 0 && messageId !in ledger.pending) return@mapNotNull null
                    NotificationMessage(messageId,
                        if (preview) row.optString("text") else context.getString(R.string.push_hidden_body),
                        row.optLong("time"), outgoing = row.optBoolean("outgoing"),
                        senderName = if (preview && row.has("sender")) row.optString("sender") else null,
                        senderKey = if (preview && row.has("sender_key")) row.optString("sender_key") else null,
                        topicId = row.optInt("topic").takeIf { it > 0 },
                        pictureUri = if (preview && row.has("picture")) row.optString("picture") else null,
                        pictureMimeType = row.optString("mime", "image/jpeg"), edited = row.optBoolean("edited"))
                }
                if (messages.isEmpty()) {
                    file.delete()
                    return@forEach
                }
                val title = if (preview) data.optString("title") else context.getString(R.string.push_hidden_title)
                val count = maxOf(messages.size, ledger.pending.size)
                val replacement = builderFor(context, id, channel, title, chat,
                    senderPerson(title, NotificationConversation.peerPersonKey(chat), null), messages,
                    count = if (data.optInt("number") == 0) 0 else if (data.optInt("number") == 1 && data.optInt("count") > 1) 1 else count,
                    shortcutId = shortcutId(chat, account), largeIcon = if (preview) post.getLargeIcon() else null,
                    pictureUri = null, pictureBitmap = null,
                    conversationTitle = if (preview && data.has("conversation")) data.optString("conversation") else null,
                    messageSenderName = null, allowReply = true, silent = true, onlyAlertOnce = true,
                    maxId = 0, category = NotificationCompat.CATEGORY_MESSAGE, stayUntilOpened = false,
                    unreadCount = count, accountUserId = account, instance = post.extras.getString(EXTRA_INSTANCE),
                ).apply {
                    extras.putBoolean("org.monogram.push.preview", preview)
                    extras.putString(EXTRA_CHANNEL_KIND, seed.channelKind.name)
                }.build()
                deferPost(context, id, replacement, local.badgeSettings(), account, isAuthorized = isAuthorized)
            }
    }

    private fun deferPost(
        context: Context,
        id: Int,
        notification: Notification,
        badge: BadgeSettings,
        accountUserId: Long?,
        onPosted: (() -> Unit)? = null,
        ledger: NotificationLedger = NotificationLocalStore(context, accountUserId)
            .notificationLedger(notification.extras.getLong(EXTRA_CHAT_ID)),
        retryAttempt: Int = 0,
        isAuthorized: () -> Boolean = { true },
    ): Boolean {
        if (!savePresentation(context, id, notification, ledger)) return false
        pendingPosts[id] = notification to android.os.SystemClock.elapsedRealtime()
        if (id in deferredPosts) return true
        val app = context.applicationContext
        val flush = object : Runnable {
            override fun run() = enqueue {
                synchronized(this@NotificationPresenter) {
                    if (deferredPosts[id] !== this) return@synchronized
                    val delay = updateDelay()
                    if (delay > 0) {
                        postHandler.postDelayed(this, delay)
                        return@synchronized
                    }
                    deferredPosts.remove(id)
                    val latest = pendingPosts[id]?.first ?: return@synchronized
                    val manager = NotificationManagerCompat.from(app)
                    if (!isAuthorized() || !NotificationLocalStore(app, accountUserId).notificationsEnabled ||
                        !notificationsEnabled(app) ||
                        !channelEnabled(app, if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) latest.channelId else NotificationChannels.OTHER) ||
                        manager.activeNotifications.none {
                            it.id == id && it.notification.extras.getString(EXTRA_INSTANCE) == latest.extras.getString(EXTRA_INSTANCE)
                        }
                    ) {
                        pendingPosts.remove(id)
                        presentationFile(app, id).delete()
                        return@synchronized
                    }
                    if (postNotification(app, id, latest).isSuccess) {
                        pendingPosts[id] = latest to android.os.SystemClock.elapsedRealtime()
                        onPosted?.invoke()
                        scheduleSummary(app, badge, accountUserId)
                        confirmPresentation(app, id, latest, badge, accountUserId, retryAttempt, isAuthorized)
                    } else {
                        org.monogram.core.common.AppLog.warn("notify", "deferred post failed; presentation retained")
                    }
                }
            }
        }
        deferredPosts[id] = flush
        postHandler.postDelayed(flush, 1_000)
        return true
    }

    private fun confirmPresentation(
        context: Context,
        id: Int,
        notification: Notification,
        badge: BadgeSettings,
        accountUserId: Long?,
        retryAttempt: Int = 0,
        isAuthorized: () -> Boolean = { true },
    ) {
        postHandler.postDelayed({ enqueue {
            synchronized(this@NotificationPresenter) {
                if (id in deferredPosts) return@synchronized
                val file = presentationFile(context, id)
                val saved = readPresentation(context, id)
                    ?: return@synchronized
                if (saved.optLong("revision") != notification.extras.getLong(EXTRA_REVISION)) return@synchronized
                val active = NotificationManagerCompat.from(context).activeNotifications.firstOrNull { it.id == id }?.notification
                if (active == null || active.extras.getString(EXTRA_INSTANCE) != notification.extras.getString(EXTRA_INSTANCE) ||
                    active.extras.getLong(EXTRA_REVISION) >= notification.extras.getLong(EXTRA_REVISION)
                ) {
                    file.delete()
                } else if (retryAttempt < 2) {
                    org.monogram.core.common.PerfLog.mark("notification:deferred_retry", 0)
                    // Retain the journal until Android confirms this revision, including silent quota drops.
                    deferPost(context, id, notification, badge, accountUserId, retryAttempt = retryAttempt + 1, isAuthorized = isAuthorized)
                } else {
                    org.monogram.core.common.AppLog.warn("notify", "deferred post unconfirmed; presentation retained")
                }
            }
        } }, 1_000)
    }

    private fun scheduleSummary(context: Context, badge: BadgeSettings, accountUserId: Long?, delay: Long = 1_000) {
        summaryBadges[accountUserId] = badge
        if (accountUserId in deferredSummaries) return
        val app = context.applicationContext
        val refresh = object : Runnable {
            override fun run() = enqueue {
                synchronized(this@NotificationPresenter) {
                    if (deferredSummaries[accountUserId] !== this) return@synchronized
                    deferredSummaries.remove(accountUserId)
                    val latestBadge = summaryBadges.remove(accountUserId) ?: badge
                    val started = org.monogram.core.common.PerfLog.nowMs()
                    refreshSummaryNow(app, latestBadge, accountUserId)
                    org.monogram.core.common.PerfLog.mark("notification:summary",
                        org.monogram.core.common.PerfLog.nowMs() - started)
                }
            }
        }
        deferredSummaries[accountUserId] = refresh
        postHandler.postDelayed(refresh, delay)
    }

    private fun invalidateSummary(context: Context, accountUserId: Long?) {
        NotificationManagerCompat.from(context).cancel(summaryId(accountUserId))
        summariesPosted.remove(accountUserId)
    }

    @Synchronized
    internal fun clearLegacyNotifications(context: Context) {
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
                pendingPosts.remove(it.id)
                lastAlertAt.remove(it.id)
            }
            removeShareShortcuts(context, NotificationLocalStore(context).shareChatIds)
            summariesPosted.remove(null)
            prefs.edit().putBoolean("account_scoped_shade", true).commit()
        } catch (_: Exception) {
            org.monogram.core.common.AppLog
                .warn("notify", "legacy notification cleanup deferred")
        }
    }

    @Synchronized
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
        ) return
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
                    lastQuietVisual[id] == quietVisual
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
        if (!preview && active?.preview == true) invalidateSummary(context, accountUserId)
        if (chatId != 0L && active?.instance != null && !call.call && preview == active.preview &&
            (id in deferredPosts || lastPostAt[id]?.let { android.os.SystemClock.elapsedRealtime() - it < 1_000 } == true)
        ) {
            if (deferPost(context, id, builder.setSilent(true).setOnlyAlertOnce(true).build(), badge, accountUserId, onPosted, ledger)) {
                if (quietVisual != null) lastQuietVisual[id] = quietVisual else lastQuietVisual.remove(id)
                if (!quiet && (ledger != storedLedger || local.notificationLedgerNeedsRetry(chatId))) local.saveNotificationLedger(chatId, ledger)
                return
            }
        }
        if (style.countsAsNewAlert && !payload.silent && (decision.sound || mode?.sound == false)) {
            lastAlertAt[id] = now
        }
        var notification = builder.build()
        discardDeferredPost(id)
        val retained = presentationFile(context, id).baseFile.exists() && savePresentation(context, id, notification, ledger)
        if (!retained) presentationFile(context, id).delete()
        var posted = postNotification(context, id, notification)
        if (shouldRetryPostWithoutBubble(bubbleShortcut != null, posted.isFailure)) {
            notification = builder.setBubbleMetadata(null).build()
            posted = postNotification(context, id, notification)
        }
        if (posted.isFailure) {
            org.monogram.core.common.AppLog
                .warn("notify", "post failed")
        } else {
            onPosted?.invoke()
            pendingPosts[id] = notification to android.os.SystemClock.elapsedRealtime()
            if (retained) confirmPresentation(context, id, notification, badge, accountUserId)
            if (quietVisual != null) lastQuietVisual[id] = quietVisual else lastQuietVisual.remove(id)
            if (chatId != 0L && !quiet && (ledger != storedLedger || local.notificationLedgerNeedsRetry(chatId))) local.saveNotificationLedger(chatId, ledger)
            scheduleSummary(context, badge, accountUserId)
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
        val previous = local.shareChatIds
        val next = rankedShareChatIds(previous, chatId, maxCount)
        removeShareShortcuts(context, evictedShareChatIds(previous, next), accountUserId)
        if (next != previous) local.shareChatIds = next
        return next.indexOf(chatId).coerceAtLeast(0)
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
    @Synchronized
    fun clear(
        context: Context,
        accountUserId: Long? = null,
    ) {
        val local = NotificationLocalStore(context, accountUserId)
        if (accountUserId == null) recoveredAccounts.clear() else recoveredAccounts.remove(accountUserId)
        deferredSummaries.keys.toList().filter { accountUserId == null || it == accountUserId }.forEach { owner ->
            deferredSummaries.remove(owner)?.let { postHandler.removeCallbacks(it) }
            summaryBadges.remove(owner)
        }
        presentationIds(context).forEach { id ->
                val owner = readPresentation(context, id)?.optLong("account")
                if (accountUserId == null || owner == accountUserId) {
                    discardDeferredPost(id)
                    pendingPosts.remove(id)
                    presentationFile(context, id).delete()
                }
            }
        val chatIds = local.notificationChatIds().toList()
        if (accountUserId == null) {
            deferredPosts.keys.toList().forEach(::discardDeferredPost)
            lastPostAt.clear()
            lastQuietVisual.clear()
            pendingPosts.clear()
            summariesPosted.clear()
        } else {
            summariesPosted.remove(accountUserId)
            chatIds.forEach { chatId ->
                discardDeferredPost(notificationId(chatId, accountUserId))
                lastPostAt.remove(notificationId(chatId, accountUserId))
                lastQuietVisual.remove(notificationId(chatId, accountUserId))
                pendingPosts.remove(notificationId(chatId, accountUserId))
            }
        }
        local.clearNotificationLedgers()
        if (accountUserId == null) {
            runCatching { NotificationManagerCompat.from(context).cancelAll() }
        } else {
            val manager = NotificationManagerCompat.from(context)
            manager.activeNotifications.filter {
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

    @Synchronized
    fun clearDisabled(
        context: Context,
        accountUserId: Long? = null,
    ) {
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
                pendingPosts.remove(active.id)
                presentationFile(context, active.id).delete()
                manager.cancel(active.id)
            }
        }
    }

    @Synchronized
    fun cancel(
        context: Context,
        chatId: Long,
        badge: BadgeSettings = BadgeSettings(),
        accountUserId: Long? = null,
    ) {
        discardDeferredPost(notificationId(chatId, accountUserId))
        presentationFile(context, notificationId(chatId, accountUserId)).delete()
        lastPostAt.remove(notificationId(chatId, accountUserId))
        lastQuietVisual.remove(notificationId(chatId, accountUserId))
        pendingPosts.remove(notificationId(chatId, accountUserId))
        val local = NotificationLocalStore(context, accountUserId)
        val previousLedger = local.notificationLedger(chatId)
        val dismissed = previousLedger.dismiss()
        if (dismissed != previousLedger) local.saveNotificationLedger(chatId, dismissed)
        NotificationManagerCompat.from(context).cancel(notificationId(chatId, accountUserId))
        invalidateSummary(context, accountUserId)
        scheduleSummary(context, badge, accountUserId)
    }

    @Synchronized
    fun suppressVisibleBubble(
        context: Context,
        chatId: Long,
        bubblesEnabled: Boolean,
        accountUserId: Long? = null,
    ): Boolean {
        if (!bubblesEnabled || Build.VERSION.SDK_INT < 30) return false
        val id = notificationId(chatId, accountUserId)
        val active =
            NotificationManagerCompat.from(context).activeNotifications.firstOrNull { it.id == id }
                ?: return false
        val post = active.notification
        if (post.flags and Notification.FLAG_BUBBLE == 0) return false
        val metadata = post.bubbleMetadata ?: return false
        val shortcutId = metadata.shortcutId ?: return false
        discardDeferredPost(id)
        presentationFile(context, id).delete()
        pendingPosts.remove(id)
        if (metadata.isNotificationSuppressed && !metadata.autoExpandBubble) return true
        return runCatching {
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

    /**
     * Re-posts the collapsed chat batch so the repeat timer alerts again. Returns false when the
     * notification is no longer in the shade.
     */
    @Synchronized
    fun realert(
        context: Context,
        chatId: Long,
        accountUserId: Long? = null,
    ): Boolean {
        val local = NotificationLocalStore(context, accountUserId)
        if (!local.notificationsEnabled || !notificationsEnabled(context)) return false
        val id = notificationId(chatId, accountUserId)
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
                shortcutId = if (chatId != 0L) shortcutId(chatId, accountUserId) else null,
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
        discardDeferredPost(id)
        return postNotification(context, id, replacement).isSuccess.also { success ->
            if (success) pendingPosts[id] = replacement to android.os.SystemClock.elapsedRealtime()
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
        return reconcilePendingPost(id, active)
    }

    private fun reconcilePendingPost(
        id: Int,
        active: Notification?,
    ): Notification? {
        val cached = pendingPosts[id] ?: return active
        if (id in deferredPosts) return cached.first
        if (active == null) {
            if (android.os.SystemClock.elapsedRealtime() - cached.second < 500) return cached.first
        } else if (cached.first.extras.getLong(EXTRA_REVISION) >
            active.extras.getLong(
                EXTRA_REVISION,
            )
        ) {
            return cached.first
        }
        pendingPosts.remove(id)
        return active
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
        )
    }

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
    @Synchronized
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
        val active =
            snapshot.filter { active ->
                val owner =
                    active.notification.extras
                        .getLong(EXTRA_ACCOUNT_USER_ID, 0L)
                        .takeIf { it > 0L }
                owner == accountUserId || (owner == null && accountUserId == null)
            }
        val posts = active.associate { it.id to (it.notification to it.postTime) }.toMutableMap()
        if (pendingPosts.isNotEmpty()) {
            val visible = snapshot.associateBy { it.id }
            pendingPosts.keys.toList().forEach { id ->
                val visiblePost = visible[id]?.notification
                val current = if (id in deferredPosts) visiblePost else reconcilePendingPost(id, visiblePost)
                if (current == null) {
                    posts.remove(id)
                } else {
                    posts[id] = current to current.`when`
                }
            }
        }
        val children = posts.map { (id, value) -> Triple(id, value.first, value.second) }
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
        val regroup = children.filter { it.second.group != groupKey && it.first !in deferredPosts }
        val needed = if (children.size < 2) children.size else minOf(regroup.size, 3) + 1
        val delay = updateDelay(needed)
        if (delay > 0) {
            scheduleSummary(context, badge, accountUserId, delay)
            return
        }
        if (children.size < 2) {
            val hadSummary =
                summariesPosted.remove(accountUserId) || active.any { it.id == summaryId }
            if (hadSummary) {
                manager.cancel(summaryId)
                children.singleOrNull()?.let { child ->
                    if (child.first in deferredPosts) return@let
                    val detached =
                        NotificationCompat
                            .Builder(context, child.second)
                            .setGroup(null)
                            .setSilent(true)
                            .setOnlyAlertOnce(true)
                            .build()
                    if (postNotification(context, child.first, detached).isSuccess && child.first !in deferredPosts) {
                        pendingPosts[child.first] = detached to android.os.SystemClock.elapsedRealtime()
                    }
                }
            }
            return
        }
        // Group-only repaints must not acknowledge a newer content revision that Android dropped.
        regroup.take(3).forEach { child ->
            val grouped =
                NotificationCompat
                    .Builder(context, child.second)
                    .setGroup(groupKey)
                    .setSilent(true)
                    .setOnlyAlertOnce(true)
                    .build()
            if (postNotification(context, child.first, grouped).isSuccess && child.first !in deferredPosts) {
                pendingPosts[child.first] = grouped to android.os.SystemClock.elapsedRealtime()
            }
        }
        if (regroup.size > 3) {
            scheduleSummary(context, badge, accountUserId)
            return
        }
        val channel =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                active.firstOrNull { it.id == summaryId }?.notification?.channelId
                    ?: children.first().second.channelId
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
        children.take(MAX_SUMMARY_LINES).forEach { child ->
            val title =
                child.second.extras
                    .getCharSequence(NotificationCompat.EXTRA_TITLE)
                    ?.toString()
            val text =
                child.second.extras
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
            NotificationCompat
                .Builder(context, channel)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setSmallIcon(R.drawable.ic_notification)
                .setColor(NOTIFICATION_COLOR)
                .setContentTitle(context.getString(R.string.app_name))
                .setContentText(
                    context.resources.getQuantityString(
                        R.plurals.push_new_messages,
                        total,
                        total,
                    ),
                ).setStyle(lines)
                .setNumber(NotificationBadgePlan.number(total, badge))
                .setGroup(groupKey)
                .setGroupSummary(true)
                .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setAutoCancel(true)
                .apply {
                    accountUserId?.let { extras.putLong(EXTRA_ACCOUNT_USER_ID, it) }
                }.setOnlyAlertOnce(true)
                .setSilent(true)
                .setContentIntent(pendingActivity(context, summaryId, openAppIntent(context)))
                .build()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || ContextCompat.checkSelfPermission(
                context,
                android.Manifest.permission.POST_NOTIFICATIONS,
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            if (postNotification(context, summaryId, summary).isSuccess) {
                summariesPosted.add(
                    accountUserId,
                )
            }
        }
    }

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

    @Synchronized
    fun showNotSent(
        context: Context,
        chatId: Long,
        accountUserId: Long? = null,
    ) {
        val id = notificationId(chatId, accountUserId)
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

    @Synchronized
    fun editMessage(
        context: Context,
        chatId: Long,
        messageId: Int,
        text: String,
        badge: BadgeSettings,
        hideMedia: Boolean = false,
        accountUserId: Long? = null,
    ) {
        val post = activeNotification(context, notificationId(chatId, accountUserId)) ?: return
        if (!post.extras.getBoolean("org.monogram.push.preview", true)) return
        val messages = batchMessages(post)
        if (messages.none { it.messageId == messageId }) return
        lastQuietVisual.remove(notificationId(chatId, accountUserId))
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

    @Synchronized
    fun dropUnscopedMessages(
        context: Context,
        ids: Set<Int>,
        badge: BadgeSettings,
        accountUserId: Long? = null,
    ) {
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

    @Synchronized
    fun dropMessages(
        context: Context,
        chatId: Long,
        dropIds: Set<Int>,
        upTo: Int?,
        badge: BadgeSettings,
        topicId: Int? = null,
        accountUserId: Long? = null,
    ): Boolean {
        val id = notificationId(chatId, accountUserId)
        val post = activeNotification(context, id)
        val local = NotificationLocalStore(context, accountUserId)
        val activeMessageIds = post?.let(::batchMessages)?.map { it.messageId }?.toSet().orEmpty()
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
        lastQuietVisual.remove(id)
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
        return if (remaining.isEmpty()) {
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
            repost(
                context,
                chatId,
                post,
                remaining,
                silent = true,
                onlyAlertOnce = true,
                badge = badge,
                accountUserId = accountUserId,
            )
            true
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
                shortcutId = if (chatId != 0L) shortcutId(chatId, accountUserId) else null,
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
                instance = post.extras.getString(EXTRA_INSTANCE),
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
        val replacement = builder.build()
        invalidateSummary(context, accountUserId)
        if (immediate) discardDeferredPost(id)
        if (id in deferredPosts && deferPost(context, id, replacement, badge, accountUserId)) {
            return
        }
        val retained = savePresentation(context, id, replacement, local.notificationLedger(chatId))
        if (!retained) presentationFile(context, id).delete()
        if (postNotification(context, id, replacement).isSuccess) {
            pendingPosts[id] = replacement to android.os.SystemClock.elapsedRealtime()
            if (retained) confirmPresentation(context, id, replacement, badge, accountUserId)
            scheduleSummary(context, badge, accountUserId)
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
    val ledgerMatches = ledger.pending.any { (msgId, topic) ->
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
