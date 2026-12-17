package org.monogram.push

import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.suspendCancellableCoroutine
import org.monogram.core.common.push.PushChannelKind
import org.monogram.core.common.push.PushPayload
import org.monogram.core.database.OfflineWarmup
import org.monogram.core.models.PeerId
import java.util.WeakHashMap

/** Serializes committed reads with concurrent unread checks and notification posts. */
internal object NotificationReadGuard {
    private val locks = WeakHashMap<OfflineWarmup, AccountReadWriteLock>()

    private fun lockFor(cache: OfflineWarmup): AccountReadWriteLock =
        synchronized(locks) { locks.getOrPut(cache) { AccountReadWriteLock() } }

    suspend fun <T> withAccount(
        cache: OfflineWarmup,
        action: suspend () -> T,
    ): T = lockFor(cache).withWriteLock(action)

    suspend fun <T> withUnreadCheck(
        cache: OfflineWarmup,
        action: suspend () -> T,
    ): T = lockFor(cache).withReadLock(action)

    fun appliesTo(payload: PushPayload): Boolean =
        !payload.scheduled && payload.channelKind in
            setOf(
                PushChannelKind.Private,
                PushChannelKind.Group,
                PushChannelKind.Channel,
            ) && listOf("MESSAGE_", "CHAT_MESSAGE_", "CHANNEL_MESSAGE_").any(payload.locKey::startsWith)

    suspend fun isRead(
        cache: OfflineWarmup,
        chatId: Long?,
        messageId: Int?,
        topicId: Int?,
    ): Boolean {
        if (chatId == null || chatId == 0L || messageId == null || messageId <= 0) return false
        val peer = PeerId(chatId)
        val inbox = cache.chat(peer)?.readInboxMaxId ?: 0
        val discussion = topicId?.takeIf { it > 0 }?.let { cache.discussionReadMax(peer, it) } ?: 0
        return messageId <= maxOf(inbox, discussion)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal class AccountReadWriteLock {
    private class Waiter(
        val writer: Boolean,
        val cont: CancellableContinuation<Unit>,
        var granted: Boolean = false,
        var cancelled: Boolean = false,
    )

    private var activeReaders = 0
    private var activeWriter = false
    private val waiters = ArrayDeque<Waiter>()

    suspend fun <T> withReadLock(action: suspend () -> T): T {
        acquireRead()
        try {
            return action()
        } finally {
            releaseRead()
        }
    }

    suspend fun <T> withWriteLock(action: suspend () -> T): T {
        acquireWrite()
        try {
            return action()
        } finally {
            releaseWrite()
        }
    }

    private suspend fun acquireRead() {
        val acquired =
            synchronized(this) {
                if (!activeWriter && waiters.none { it.writer }) {
                    activeReaders++
                    true
                } else {
                    false
                }
            }
        if (acquired) return
        suspendCancellableCoroutine<Unit> { cont ->
            var waiter: Waiter? = null
            val grantedNow =
                synchronized(this) {
                    if (!activeWriter && waiters.none { it.writer }) {
                        activeReaders++
                        true
                    } else {
                        waiter = Waiter(writer = false, cont = cont).also(waiters::addLast)
                        false
                    }
                }
            if (grantedNow) {
                cont.resume(Unit) { _, _, _ -> releaseRead() }
                return@suspendCancellableCoroutine
            }
            val queued = checkNotNull(waiter)
            cont.invokeOnCancellation {
                val toResume =
                    synchronized(this) {
                        queued.cancelled = true
                        if (!queued.granted) {
                            waiters.remove(queued)
                            drainLocked()
                        } else {
                            emptyList()
                        }
                    }
                resumeAll(toResume)
            }
        }
    }

    private suspend fun acquireWrite() {
        val acquired =
            synchronized(this) {
                if (!activeWriter && activeReaders == 0 && waiters.isEmpty()) {
                    activeWriter = true
                    true
                } else {
                    false
                }
            }
        if (acquired) return
        suspendCancellableCoroutine<Unit> { cont ->
            var waiter: Waiter? = null
            val grantedNow =
                synchronized(this) {
                    if (!activeWriter && activeReaders == 0 && waiters.isEmpty()) {
                        activeWriter = true
                        true
                    } else {
                        waiter = Waiter(writer = true, cont = cont).also(waiters::addLast)
                        false
                    }
                }
            if (grantedNow) {
                cont.resume(Unit) { _, _, _ -> releaseWrite() }
                return@suspendCancellableCoroutine
            }
            val queued = checkNotNull(waiter)
            cont.invokeOnCancellation {
                val toResume =
                    synchronized(this) {
                        queued.cancelled = true
                        if (!queued.granted) {
                            waiters.remove(queued)
                            drainLocked()
                        } else {
                            emptyList()
                        }
                    }
                resumeAll(toResume)
            }
        }
    }

    private fun releaseRead() {
        val toResume =
            synchronized(this) {
                activeReaders--
                drainLocked()
            }
        resumeAll(toResume)
    }

    private fun releaseWrite() {
        val toResume =
            synchronized(this) {
                activeWriter = false
                drainLocked()
            }
        resumeAll(toResume)
    }

    private fun drainLocked(): List<Pair<Boolean, CancellableContinuation<Unit>>> {
        val toResume = mutableListOf<Pair<Boolean, CancellableContinuation<Unit>>>()
        while (true) {
            while (waiters.isNotEmpty() && waiters.first().cancelled) {
                waiters.removeFirst()
            }
            val head = waiters.firstOrNull() ?: break
            if (head.writer) {
                if (activeWriter || activeReaders > 0) break
                waiters.removeFirst()
                head.granted = true
                activeWriter = true
                toResume += true to head.cont
                break
            } else {
                if (activeWriter) break
                waiters.removeFirst()
                head.granted = true
                activeReaders++
                toResume += false to head.cont
            }
        }
        return toResume
    }

    private fun resumeAll(toResume: List<Pair<Boolean, CancellableContinuation<Unit>>>) {
        toResume.forEach { (isWriter, cont) ->
            cont.resume(Unit) { _, _, _ ->
                if (isWriter) releaseWrite() else releaseRead()
            }
        }
    }
}
