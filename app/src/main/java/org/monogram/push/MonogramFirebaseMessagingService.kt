package org.monogram.push

import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import org.monogram.MonogramApp
import org.monogram.core.common.AppLog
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
        val started = PerfLog.nowMs()
        PerfLog.event(if (message == null) "push:fcm_deleted" else "push:fcm_received")
        val ready = app.awaitPushReadyBlocking()
        PerfLog.mark("push:ready_wait", PerfLog.nowMs() - started, "ready=$ready")
        if (!ready) return
        val data = message?.data
        if (data != null) AppLog.api("fcm", "data keys=${data.keys.joinToString()}")
        val latch = CountDownLatch(1)
        app.handleFcm(data?.get("p")) { latch.countDown() }
        latch.await(20, TimeUnit.SECONDS)
    }
}
