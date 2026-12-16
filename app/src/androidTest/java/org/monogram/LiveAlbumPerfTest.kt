package org.monogram

import android.graphics.Bitmap
import android.net.TrafficStats
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.monogram.core.common.Outcome
import org.monogram.core.common.PerfLog
import org.monogram.core.models.MessageSendOptions
import org.monogram.core.models.OutgoingMessageResult
import org.monogram.core.models.PeerId
import org.monogram.core.models.UploadItem
import java.io.File
import java.security.SecureRandom
import java.util.Random

class LiveAlbumPerfTest {
    @Test
    fun measureTenPhotoAlbumToSavedMessages() = runBlocking<Unit> {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue("requires explicit approval to send ten photos to Saved Messages", arguments.getString("sendLiveAlbumToSelf") == "true")
        val comparison = LiveSendComparisonEvidence.fromArguments(arguments, LiveSendComparisonEvidence.Fixture.ALBUM)
        var fixtureDirectory: File? = null
        var sendUnsettled = false
        var reason = "preflight"
        try {
            val expectedUserId = arguments.getString("liveAlbumAccountId")?.toLongOrNull()
            require(expectedUserId != null && expectedUserId > 0) { "An approved liveAlbumAccountId is required" }
            val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as MonogramApp
            assertTrue("startup services", app.awaitReadyBlocking())
            assertTrue("the approved account must be active", app.accountRegistry.activeUserId == expectedUserId)
            val client = app.client
            val self = withTimeoutOrNull(60_000) { client.getProfile(PeerId(0L)) }
            val profile = (self as? Outcome.Ok)?.value
            check(profile?.isSelf == true && profile.id.value == expectedUserId) {
                "The active Telegram session must match the approved account"
            }
            val destination = PeerId(expectedUserId)

            reason = "fixture_setup"
            val directory = File(app.cacheDir, "perf-album-${SystemClock.elapsedRealtimeNanos()}")
            check(directory.mkdir())
            fixtureDirectory = directory
            val items = withContext(Dispatchers.IO) { albumFixture(directory) }
            val fixtureBytes = items.sumOf { File(it.path).length() }

            reason = "send_setup"
            val uid = app.applicationInfo.uid
            val rxBefore = TrafficStats.getUidRxBytes(uid)
            val txBefore = TrafficStats.getUidTxBytes(uid)
            val cpuBefore = Process.getElapsedCpuTime()
            val started = SystemClock.elapsedRealtime()
            val measured = withTimeoutOrNull(180_000) {
                comparison.captureComparisonSend {
                    assertTrue("the approved account must still be active", app.client === client && app.accountRegistry.activeUserId == expectedUserId)
                    reason = "send_exception"
                    sendUnsettled = true
                    val bridgeStarted = if (comparison == null) started else SystemClock.elapsedRealtime()
                    val outcome = client.sendUploadedAlbumWithOptions(destination, items, MessageSendOptions(silent = true))
                    outcome to (SystemClock.elapsedRealtime() - bridgeStarted)
                }
            }
            if (measured == null) {
                reason = "send_timeout"
                error("Live album send timed out")
            }
            sendUnsettled = false
            val (sent, bridgeElapsed) = measured
            val elapsed = if (comparison == null) SystemClock.elapsedRealtime() - started else bridgeElapsed
            val cpuMs = Process.getElapsedCpuTime() - cpuBefore
            val rxBytes = trafficDelta(rxBefore, TrafficStats.getUidRxBytes(uid))
            val txBytes = trafficDelta(txBefore, TrafficStats.getUidTxBytes(uid))
            val receipts = when (sent) {
                is Outcome.Err -> {
                    val telegramError = sent.telegramError
                    reason = "send_error kind=${telegramError.kind.name} retry_after_s=${telegramError.retryAfterSeconds ?: 0}"
                    error("Live album send failed")
                }
                is Outcome.Ok -> sent.value
            }

            reason = "receipts"
            val photos = receipts.filterIsInstance<OutgoingMessageResult.Sent>().map { it.message }
            assertEquals("total album receipts", items.size, receipts.size)
            assertEquals("sent photo receipts", items.size, photos.size)
            val groupId = photos.first().groupedId
            assertTrue("all receipts belong to one photo album in Saved Messages", groupId != null && groupId != 0L &&
                photos.all { it.groupedId == groupId && it.id.chatId == destination && it.mediaKind == "photo" })
            val messageIds = photos.map { it.id.id }
            assertTrue("receipts have positive server message IDs", messageIds.all { it > 0 })
            assertEquals("unique server message IDs", items.size, messageIds.toSet().size)
            assertTrue(
                "server message order follows fixture order",
                photos.sortedBy { it.id.id }.map { it.text } == items.map { it.caption },
            )

            Log.i(
                PerfLog.TAG,
                "HARNESS live_album result=ok photos=${photos.size} fixture_bytes=$fixtureBytes send_call_ms=$elapsed " +
                    "app_uid_rx_bytes=${rxBytes ?: "unavailable"} app_uid_tx_bytes=${txBytes ?: "unavailable"} " +
                    "process_cpu_ms=$cpuMs premium=${profile.isPremium}",
            )
        } catch (failure: Throwable) {
            if (failure is CancellationException) reason = "cancelled"
            val result = if (reason == "receipts") "invalid" else "failure"
            Log.w(PerfLog.TAG, "HARNESS live_album result=$result reason=$reason")
            throw failure
        } finally {
            if (sendUnsettled) {
                // Cancelling the bridge waiter can leave its blocking native worker using the files.
                Log.w(
                    PerfLog.TAG,
                    "HARNESS live_album_cleanup staging=retained native_worker=unconfirmed reason=$reason" +
                        if (comparison == null) " fixture_dir=${fixtureDirectory?.name}" else "",
                )
            } else {
                fixtureDirectory?.let { directory ->
                    directory.listFiles()?.forEach { it.delete() }
                    directory.delete()
                }
            }
        }
        comparison?.verifyAfterReceipt(FIXTURE_PHOTOS.toLong())
    }

    private fun trafficDelta(before: Long, after: Long): Long? =
        if (before >= 0L && after >= before) after - before else null

    private fun albumFixture(directory: File): List<UploadItem> {
        val width = 768
        val height = 1024
        val randomIds = SecureRandom()
        val usedIds = mutableSetOf<Long>()
        return List(FIXTURE_PHOTOS) { index ->
            val pixels = Random(index.toLong())
            val bitmap = Bitmap.createBitmap(IntArray(width * height) { pixels.nextInt() or 0xff000000.toInt() }, width, height, Bitmap.Config.ARGB_8888)
            val file = directory.resolve("photo-$index.jpg")
            try {
                file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 86, it)) }
            } finally {
                bitmap.recycle()
            }
            var randomId: Long
            do {
                randomId = randomIds.nextLong()
            } while (randomId == 0L || !usedIds.add(randomId))
            UploadItem(
                path = file.absolutePath,
                kind = "photo",
                mimeType = "image/jpeg",
                fileName = file.name,
                caption = "Monogram album fixture ${index + 1}",
                width = width,
                height = height,
                randomId = randomId,
            )
        }
    }

    private companion object {
        const val FIXTURE_PHOTOS = 10
    }
}
