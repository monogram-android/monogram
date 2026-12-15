package org.monogram

import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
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
    fun measureTenPhotoAlbumToSavedMessages() = runBlocking {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue("requires explicit approval to send ten photos to Saved Messages", arguments.getString("sendLiveAlbumToSelf") == "true")
        val expectedUserId = arguments.getString("liveAlbumAccountId")?.toLongOrNull()
        require(expectedUserId != null && expectedUserId > 0) { "An approved liveAlbumAccountId is required" }
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as MonogramApp
        assertTrue("startup services", app.awaitReadyBlocking())
        assertTrue("the approved account must be active", app.accountRegistry.activeUserId == expectedUserId)
        val client = app.client
        val self = withTimeoutOrNull(60_000) { client.getProfile(PeerId(0L)) }
        val profile = (self as? Outcome.Ok)?.value
        assertTrue("the active Telegram session must match the approved account", profile?.isSelf == true && profile.id.value == expectedUserId)
        val destination = PeerId(expectedUserId)

        val directory = File(app.cacheDir, "perf-album-${SystemClock.elapsedRealtimeNanos()}")
        check(directory.mkdir())
        try {
            val items = withContext(Dispatchers.IO) { albumFixture(directory) }
            val fixtureBytes = items.sumOf { File(it.path).length() }
            assertTrue("the approved account must still be active", app.client === client && app.accountRegistry.activeUserId == expectedUserId)
            val started = SystemClock.elapsedRealtime()
            val sent = withTimeoutOrNull(180_000) {
                client.sendUploadedAlbumWithOptions(destination, items, MessageSendOptions(silent = true))
            }
            val elapsed = (SystemClock.elapsedRealtime() - started).coerceAtLeast(1L)
            val error = (sent as? Outcome.Err)?.telegramError
            val result = when (sent) {
                null -> "timeout"
                is Outcome.Err -> sent.telegramError.kind.name
                is Outcome.Ok -> "ok"
            }
            Log.i(
                PerfLog.TAG,
                "HARNESS live_album result=$result photos=${items.size} fixture_bytes=$fixtureBytes ms=$elapsed " +
                    "fixture_bytes_per_second=${fixtureBytes * 1000L / elapsed} premium=${profile?.isPremium} " +
                    "retry_after_s=${error?.retryAfterSeconds ?: 0}",
            )
            assertTrue("live album send failed or timed out", sent is Outcome.Ok)
            val photos = (sent as Outcome.Ok).value.filterIsInstance<OutgoingMessageResult.Sent>().map { it.message }
            assertEquals("sent photo receipts", items.size, photos.size)
            assertTrue("all receipts belong to one album in Saved Messages", photos.first().groupedId != null &&
                photos.all { it.groupedId == photos.first().groupedId && it.id.chatId == destination && it.mediaKind == "photo" })
            assertEquals("server message order follows fixture order", items.map { it.caption }, photos.sortedBy { it.id.id }.map { it.text })
        } finally {
            directory.listFiles()?.forEach { it.delete() }
            directory.delete()
        }
    }

    private fun albumFixture(directory: File): List<UploadItem> {
        val width = 768
        val height = 1024
        val randomIds = SecureRandom()
        val usedIds = mutableSetOf<Long>()
        return List(10) { index ->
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
}
