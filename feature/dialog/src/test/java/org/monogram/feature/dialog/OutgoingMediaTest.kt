package org.monogram.feature.dialog

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.monogram.core.common.telegram.TelegramError
import org.monogram.core.models.Message
import org.monogram.core.models.MessageId
import org.monogram.core.models.PeerId
import org.monogram.feature.dialog.store.matchingPending
import org.monogram.feature.dialog.ui.downloadProgressFraction
import java.io.File

class OutgoingMediaTest {
    @Test
    fun localMediaKeyRoundTripsPath() {
        val path = "/data/cache/attach-1.jpg"
        assertEquals(path, localMediaPath(localMediaCacheKey(path)))
        assertNull(localMediaPath("photo:1:2"))
        assertNull(localMediaPath(null))
    }

    @Test
    fun parseUpdateMessageIdReadsRandomAndServerId() {
        assertEquals(99L to 44, parseUpdateMessageId("UpdateMessageId:99:44"))
        assertNull(parseUpdateMessageId("UpdateMessageId"))
        assertNull(parseUpdateMessageId("UpdateMessageId:0:12"))
        assertNull(parseUpdateMessageId("UpdateMessageId:9:0"))
        assertNull(parseUpdateMessageId("difference_too_long"))
    }

    @Test
    fun timeoutIsTransientSendFailure() {
        val timeout = TelegramError.parse("rpc timeout")
        assertTrue(isTransientSendFailure(timeout))
        assertFalse(isTransientSendFailure(TelegramError.parse("RPC 400: MEDIA_EMPTY")))
    }

    @Test
    fun matchingPendingUsesOldestSameKind() {
        val chat = PeerId(5)
        val older = Message(
            id = MessageId(chat, -2),
            senderId = null,
            text = null,
            date = 1L,
            outgoing = true,
            mediaKind = "photo",
            pending = true,
            randomId = 1L,
        )
        val newer = older.copy(id = MessageId(chat, -1), randomId = 2L)
        val incoming = older.copy(
            id = MessageId(chat, 44),
            pending = false,
            randomId = null,
        )
        val matched = matchingPending(listOf(newer, older), incoming)
        assertEquals(-2, matched?.id?.id)
        val pin = older.copy(mediaKind = "geo", fileName = "{\"lat\":1.0,\"long\":2.0}")
        val second = pin.copy(id = MessageId(chat, -3), randomId = 3)
        val receipt = pin.copy(id = MessageId(chat, 45), pending = false, randomId = null)
        assertNull(matchingPending(listOf(pin, second), receipt))
        assertNull(matchingPending(listOf(pin.copy(randomId = null)), receipt))
        assertEquals(second, matchingPending(listOf(pin, second), receipt.copy(randomId = 3)))
        assertNull(
            matchingPending(
                listOf(pin, second),
                receipt.copy(randomId = 3, outgoing = false)
            )
        )
        assertNull(
            matchingPending(
                listOf(pin, second),
                receipt.copy(id = MessageId(PeerId(6), 45), randomId = 3)
            )
        )
    }

    @Test
    fun partProgressIsNotDeliveryAndRowStaysPendingUntilServerId() {
        assertEquals(0.5f, downloadProgressFraction(4L, 8L))
        assertEquals(1f, downloadProgressFraction(8L, 8L))
        assertNull(downloadProgressFraction(1L, 0L))
        assertTrue(staysPendingUntilMessageId(pending = true, messageId = -3))
        assertTrue(staysPendingUntilMessageId(pending = false, messageId = -1))
        assertFalse(staysPendingUntilMessageId(pending = false, messageId = 44))
    }

    @Test
    fun localOutgoingFileRequiresExistingPath() {
        val missing = localOutgoingFile(localMediaCacheKey("/no/such/file.jpg"))
        assertNull(missing)
        val file = File.createTempFile("outgoing", ".jpg").apply { writeBytes(byteArrayOf(1)) }
        assertEquals(file.absolutePath, localOutgoingFile(localMediaCacheKey(file.absolutePath))?.absolutePath)
    }

    @Test
    fun matchingPendingNormalizesOutgoingTextAndAlbumGroupedId() {
        val chat = PeerId(5)
        val pendingText = Message(
            id = MessageId(chat, -1),
            senderId = null,
            text = "  hi\r\nthere  ",
            date = 10L,
            outgoing = true,
            pending = true,
            randomId = 7L,
        )
        val echoedText = pendingText.copy(
            id = MessageId(chat, 55),
            text = "hi\nthere",
            pending = false,
            randomId = null,
        )
        assertEquals(pendingText, matchingPending(listOf(pendingText), echoedText))

        val pendingAlbum = Message(
            id = MessageId(chat, -2),
            senderId = null,
            text = "cap",
            date = 11L,
            outgoing = true,
            mediaKind = "photo",
            groupedId = -999L,
            pending = true,
            randomId = 8L,
        )
        val echoedAlbum = pendingAlbum.copy(
            id = MessageId(chat, 56),
            groupedId = 123456789L,
            pending = false,
            randomId = null,
        )
        assertEquals(pendingAlbum, matchingPending(listOf(pendingAlbum), echoedAlbum))
    }
}
