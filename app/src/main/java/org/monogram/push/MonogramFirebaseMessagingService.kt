package org.monogram.push

import android.os.SystemClock.elapsedRealtime
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import org.monogram.MonogramApp
import org.monogram.core.common.PerfLog
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class MonogramFirebaseMessagingService : FirebaseMessagingService() {
    override fun onNewToken(token: String) {
        val app = application as? MonogramApp ?: return
        if (!app.awaitPushReadyBlocking()) return
        val latch = CountDownLatch(1)
        app.pushRouter.onFcmToken(token) { latch.countDown() }
        latch.await(20, TimeUnit.SECONDS)
    }

    override fun onMessageReceived(message: RemoteMessage) = routeMessage(message)

    override fun onDeletedMessages() = routeMessage(null)

    private fun routeMessage(message: RemoteMessage?) {
        val app = application as? MonogramApp ?: return
        val started = elapsedRealtime()
        val ingress = FcmIngressTiming.start()
        val deadline = started + FCM_MESSAGE_BUDGET_MS
        PerfLog.event(if (message == null) "push:fcm_deleted" else "push:fcm_received")
        val payload = message?.data?.get("p")
        val ready = app.awaitFcmReadyBlocking(payload, (deadline - elapsedRealtime()).coerceAtLeast(0L))
        ingress?.mark("ready_wait", if (ready) "result=ready" else "result=not_ready")
        PerfLog.mark("push:ready_wait", elapsedRealtime() - started, "ready=$ready")
        if (!ready) return
        val latch = CountDownLatch(1)
        app.handleFcm(payload, ingress) { latch.countDown() }
        if (!latch.await((deadline - elapsedRealtime()).coerceAtLeast(0L), TimeUnit.MILLISECONDS)) {
            ingress?.mark("callback_wait", "result=deadline")
        }
    }

    private companion object {
        const val FCM_MESSAGE_BUDGET_MS = 20_000L
    }
}
