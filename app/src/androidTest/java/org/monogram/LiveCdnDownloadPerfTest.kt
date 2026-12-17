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
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.monogram.core.common.Outcome
import org.monogram.core.common.PerfLog
import org.monogram.core.models.PeerId
import org.monogram.network.http.MediaFetchKind
import org.monogram.network.http.MediaPriority
import uniffi.monogram_mtproto.perfSetEnabled
import uniffi.monogram_mtproto.perfSnapshot
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest

class LiveCdnDownloadPerfTest {
    @Test
    fun measureVerifiedCdnDownload() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("requires explicit read-only CDN trial approval", args.getString("liveCdnDownload") == "true")
        check(args.getString("liveCdnArtifactVerified") == "true") {
            "Verify the installed APK contains the expected native arm and evidence probe before running"
        }
        val arm = requireNotNull(CdnComparisonEvidence.Arm.entries.singleOrNull { it.argument == args.getString("liveCdnArm") }) {
            "Specify the expected CDN arm"
        }
        val accountId = requireNotNull(args.getString("liveCdnAccountId")?.toLongOrNull()?.takeIf { it > 0 })
        val messageId = requireNotNull(args.getString("liveCdnMessageId")?.toIntOrNull()?.takeIf { it > 0 })
        val expectedHash = requireNotNull(args.getString("liveCdnSha256")?.lowercase()?.takeIf { SHA256.matches(it) }) {
            "Provide the known fixture SHA-256"
        }
        check(infoLogging()) { "Set log.tag.monogram.perf to INFO for a single native recording window" }
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as MonogramApp
        check(app.awaitReadyBlocking()) { "Startup services not ready" }
        val client = app.client
        val peer = PeerId(accountId)
        fun requireActiveAccount() {
            check(app.client === client && app.accountRegistry.activeUserId == accountId) { "Approved account is not active" }
        }
        requireActiveAccount()
        val profile = (withTimeout(60_000) { client.getProfile(PeerId(0L)) } as? Outcome.Ok)?.value
        check(profile?.isSelf == true && profile.id == peer) { "Approved account does not match the self profile" }
        requireActiveAccount()
        val message = checkNotNull(
            (withTimeout(60_000) { client.getMessage(peer, messageId) } as? Outcome.Ok)?.value,
        ) { "Approved Saved Messages fixture unavailable" }
        check(message.id.chatId == peer && message.id.id == messageId) { "Unexpected fixture identity" }
        val mediaKey = checkNotNull(message.mediaCacheKey) { "Fixture has no usable media identity" }
        val fixtureBytes = checkNotNull(message.fileSize?.takeIf { it in 50L * MIB..200L * MIB && it % (128 * 1024) != 0L }) {
            "Use a 50–200 MiB fixture with a short nonempty tail in both arms"
        }
        val directory = Files.createTempDirectory(app.cacheDir.toPath(), "perf-cdn-").toFile()
        val output = directory.resolve("media")
        var workerUnconfirmed = false
        var terminal = "preflight"
        try {
            requireActiveAccount()
            var snapshot: String? = null
            terminal = "recorder"
            val measured = try {
                perfSetEnabled(true)
                perfSnapshot(true)
                withTimeout(180_000) {
                    requireActiveAccount()
                    ensureActive()
                    val uid = Process.myUid()
                    val rxBefore = TrafficStats.getUidRxBytes(uid)
                    val txBefore = TrafficStats.getUidTxBytes(uid)
                    val cpuBefore = Process.getElapsedCpuTime()
                    val started = SystemClock.elapsedRealtimeNanos()
                    terminal = "transfer"
                    workerUnconfirmed = true
                    val outcome = client.downloadMessageMediaChecked(
                        peer, messageId, output.absolutePath, mediaKey, MediaFetchKind.Full, MediaPriority.VISIBLE,
                    ).also { workerUnconfirmed = false }
                    Measured(
                        outcome,
                        ((SystemClock.elapsedRealtimeNanos() - started) / 1_000).coerceAtLeast(1L),
                        delta(rxBefore, TrafficStats.getUidRxBytes(uid)),
                        delta(txBefore, TrafficStats.getUidTxBytes(uid)),
                        delta(cpuBefore, Process.getElapsedCpuTime()),
                    )
                }.also { snapshot = runCatching { perfSnapshot(true) }.getOrNull() }
            } finally {
                perfSetEnabled(false)
            }
            val (outcome, elapsedUs, rx, tx, cpu) = measured
            terminal = "verify"
            val captured = CdnComparisonEvidence.assess(arm, snapshot.takeIf { infoLogging() })
            val result = when {
                outcome !is Outcome.Ok -> "download_failed"
                app.client !== client || app.accountRegistry.activeUserId != accountId -> "account_changed"
                File(outcome.value).canonicalFile != output.canonicalFile || output.length() != fixtureBytes -> "invalid_output"
                sha256(output) != expectedHash -> "invalid_digest"
                app.client !== client || app.accountRegistry.activeUserId != accountId -> "account_changed"
                else -> captured.result
            }
            val throughput = (fixtureBytes * 1_000_000L / elapsedUs).takeIf { result == "verified" }
            Log.i(
                PerfLog.TAG,
                "HARNESS live_cdn arm=${arm.argument} result=$result native_result=${captured.result} " +
                    "fixture_bytes=$fixtureBytes download_call_us=$elapsedUs bytes_per_second=${throughput ?: "unavailable"} " +
                    "cdn_publish_us=${captured.publishedUs ?: "unavailable"} cdn_logical_requests=${captured.requests ?: "unavailable"} " +
                    "process_media_flood_waits=${captured.mediaFloodWaits ?: "unavailable"} " +
                    "app_uid_rx_bytes=${rx ?: "unavailable"} app_uid_tx_bytes=${tx ?: "unavailable"} process_cpu_ms=${cpu ?: "unavailable"}",
            )
            terminal = "reported"
            check(result == "verified") { "CDN trial was not verified ($result)" }
        } catch (failure: CancellationException) {
            Log.w(PerfLog.TAG, "HARNESS live_cdn arm=${arm.argument} result=cancelled_or_timeout stage=$terminal")
            throw failure
        } catch (failure: Exception) {
            if (terminal != "reported") {
                Log.w(PerfLog.TAG, "HARNESS live_cdn arm=${arm.argument} result=error stage=$terminal")
            }
            throw failure
        } finally {
            if (workerUnconfirmed) {
                Log.w(PerfLog.TAG, "HARNESS live_cdn_cleanup staging=retained native_worker=unconfirmed directory=${directory.name}")
            } else if (!directory.deleteRecursively()) {
                Log.w(PerfLog.TAG, "HARNESS live_cdn_cleanup staging=retained reason=delete_failed")
            }
        }
    }

    private suspend fun sha256(file: File): String = withContext(Dispatchers.IO) {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                ensureActive()
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun delta(before: Long, after: Long): Long? = (after - before).takeIf { before >= 0L && after >= before }

    private fun infoLogging(): Boolean = !PerfLog.isEnabled() && Log.isLoggable(PerfLog.TAG, Log.INFO)

    private data class Measured(
        val outcome: Outcome<String>,
        val elapsedUs: Long,
        val uidRxBytes: Long?,
        val uidTxBytes: Long?,
        val cpuMs: Long?,
    )

    private companion object {
        val SHA256 = Regex("[0-9a-f]{64}")
        const val MIB = 1024L * 1024L
    }
}
