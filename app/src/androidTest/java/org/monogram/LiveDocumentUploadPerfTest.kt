package org.monogram

import android.net.TrafficStats
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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

class LiveDocumentUploadPerfTest {
    @Test
    fun measure100MbDocumentToSavedMessages() = runBlocking<Unit> {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(
            "requires explicit approval to upload a 100 MB document to Saved Messages",
            arguments.getString("sendLiveDocumentToSelf") == "true",
        )
        val comparison = LiveSendComparisonEvidence.fromArguments(arguments, LiveSendComparisonEvidence.Fixture.UPLOAD)
        var fixtureFile: File? = null
        var sendUnsettled = false
        var reason = "preflight"
        try {
            val approvedUserId = arguments.getString("liveDocumentAccountId")?.toLongOrNull()?.takeIf { it > 0L }
                ?: throw AssertionError("A positive liveDocumentAccountId is required")
            val destination = PeerId(approvedUserId)
            val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as MonogramApp
            assertTrue("startup services", app.awaitReadyBlocking())
            val client = app.client

            fun requireActiveAccount() {
                assertTrue("the approved account must be active", app.client === client && app.accountRegistry.activeUserId == approvedUserId)
            }

            suspend fun requireApprovedSelf() {
                requireActiveAccount()
                val result = withTimeoutOrNull(60_000L) { client.getProfile(PeerId(0L)) }
                val profile = (result as? Outcome.Ok)?.value
                assertTrue("the self profile must match the approved account", profile?.isSelf == true && profile.id == destination)
                requireActiveAccount()
            }

            requireApprovedSelf()

            reason = "fixture_setup"
            val file = File.createTempFile("perf-document-", ".bin", app.cacheDir)
            fixtureFile = file
            withContext(Dispatchers.IO) {
                val random = Random(0L)
                val buffer = ByteArray(64 * 1024)
                var remaining = FIXTURE_BYTES
                file.outputStream().use { output ->
                    while (remaining > 0L) {
                        ensureActive()
                        random.nextBytes(buffer)
                        val count = minOf(remaining, buffer.size.toLong()).toInt()
                        output.write(buffer, 0, count)
                        remaining -= count
                    }
                }
            }
            assertTrue("exact staged document size", file.length() == FIXTURE_BYTES)
            val random = SecureRandom()
            var randomId: Long
            do {
                randomId = random.nextLong() and Long.MAX_VALUE
            } while (randomId == 0L)
            val item = UploadItem(
                path = file.absolutePath,
                kind = "document",
                mimeType = "application/octet-stream",
                fileName = FIXTURE_NAME,
                randomId = randomId,
            )

            reason = "send_preflight"
            requireApprovedSelf()
            val uid = app.applicationInfo.uid
            val rxBefore = TrafficStats.getUidRxBytes(uid)
            val txBefore = TrafficStats.getUidTxBytes(uid)
            val cpuBefore = Process.getElapsedCpuTime()
            val measured = withTimeoutOrNull(600_000L) {
                ensureActive()
                comparison.captureComparisonSend {
                    requireActiveAccount()
                    reason = "send_exception"
                    sendUnsettled = true
                    val started = SystemClock.elapsedRealtime()
                    val outcome = client.sendUploadedMediaWithOptions(destination, item, MessageSendOptions(silent = true))
                    outcome to (SystemClock.elapsedRealtime() - started)
                }
            }
            if (measured == null) {
                reason = "send_timeout"
                error("Live document upload timed out")
            }
            sendUnsettled = false
            val (sent, elapsed) = measured
            val cpuMs = Process.getElapsedCpuTime() - cpuBefore
            val rxBytes = trafficDelta(rxBefore, TrafficStats.getUidRxBytes(uid))
            val txBytes = trafficDelta(txBefore, TrafficStats.getUidTxBytes(uid))
            val result = when (sent) {
                is Outcome.Err -> {
                    reason = "send_error kind=${sent.telegramError.kind.name}"
                    error("Live document upload failed")
                }
                is Outcome.Ok -> sent.value
            }

            reason = "receipt"
            val receipt = (result as? OutgoingMessageResult.Sent)?.message
                ?: throw AssertionError("An immediate sent receipt is required")
            assertTrue("receipt identifies a server message in Saved Messages", receipt.id.chatId == destination && receipt.id.id > 0)
            assertTrue("receipt sender matches the approved account when present", receipt.senderId == null || receipt.senderId == destination)
            assertTrue("single document receipt is ungrouped", receipt.groupedId == null)
            assertTrue("receipt filename matches when present", receipt.fileName == null || receipt.fileName == FIXTURE_NAME)
            assertTrue("receipt byte size matches when present", receipt.fileSize == null || receipt.fileSize == FIXTURE_BYTES)

            requireActiveAccount()
            // The short send mapping omits media metadata. Resolve the exact acknowledged message.
            val document = if (receipt.mediaKind == null || receipt.fileName == null || receipt.fileSize == null) {
                val lookup = withTimeoutOrNull(60_000L) { client.getMessage(destination, receipt.id.id) }
                (lookup as? Outcome.Ok)?.value ?: throw AssertionError("The acknowledged document could not be read")
            } else {
                receipt
            }
            requireActiveAccount()
            assertTrue("document matches the acknowledged message", document.id == receipt.id)
            assertTrue("document sender matches the approved account when present", document.senderId == null || document.senderId == destination)
            assertTrue("expected one ungrouped document", document.mediaKind == "document" && document.groupedId == null)
            assertTrue("expected fixture filename", document.fileName == FIXTURE_NAME)
            assertTrue("expected exact server document size", document.fileSize == FIXTURE_BYTES)

            ensureActive()
            Log.i(
                PerfLog.TAG,
                "HARNESS live_document_upload result=ok fixture_bytes=$FIXTURE_BYTES " +
                    "reported_document_bytes=${document.fileSize ?: "unavailable"} send_call_ms=$elapsed " +
                    "app_uid_rx_bytes=${rxBytes ?: "unavailable"} app_uid_tx_bytes=${txBytes ?: "unavailable"} " +
                    "process_cpu_ms=$cpuMs",
            )
        } catch (failure: Throwable) {
            if (failure is CancellationException) reason = "cancelled"
            val result = if (reason == "receipt") "invalid" else "failure"
            Log.w(PerfLog.TAG, "HARNESS live_document_upload result=$result reason=$reason")
            if (failure !is Exception || failure is CancellationException) throw failure
            throw AssertionError("Live document upload failed ($reason)")
        } finally {
            if (sendUnsettled) {
                // A cancelled bridge waiter can leave the native worker using the staged file.
                Log.w(PerfLog.TAG, "HARNESS live_document_upload_cleanup staging=retained native_worker=unconfirmed reason=$reason")
            } else if (fixtureFile?.delete() == false) {
                Log.w(PerfLog.TAG, "HARNESS live_document_upload_cleanup staging=retained reason=delete_failed")
            }
        }
        comparison?.verifyAfterReceipt(FIXTURE_BYTES)
    }

    private fun trafficDelta(before: Long, after: Long): Long? =
        if (before >= 0L && after >= before) after - before else null

    private companion object {
        const val FIXTURE_BYTES = 100_000_000L
        const val FIXTURE_NAME = "monogram-perf-document-100mb.bin"
    }
}
