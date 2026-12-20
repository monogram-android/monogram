package org.monogram.mtproto

import android.graphics.Bitmap
import android.graphics.Color
import android.util.Base64
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.monogram_mtproto.CloudDraft
import uniffi.monogram_mtproto.MtprotoException
import java.nio.ByteBuffer

class NativeApiContractTest {
    @Test
    fun pickerVpxScalesColorAndAlphaBeforeCopyingThemToKotlin() {
        val packet = Base64.decode(
            "gkmDQgAB8AH2ADgkHBhKAAAwYAAAJ7///iIj/////MNX/////qOwAA==",
            Base64.DEFAULT,
        )
        val colorHandle = VpxNative.create()
        val alphaHandle = VpxNative.create()
        try {
            val color = requireNotNull(VpxNative.decode(colorHandle, packet, 16))
            val alpha = requireNotNull(VpxNative.decodeAlpha(alphaHandle, packet, 16))
            assertEquals(16u, color.width)
            assertEquals(16u, color.height)
            assertEquals(16 * 16 * 4, color.rgba.size)
            assertEquals(color.width, alpha.width)
            assertEquals(color.height, alpha.height)
            assertEquals(16 * 16, alpha.alpha.size)
        } finally {
            VpxNative.destroy(colorHandle)
            VpxNative.destroy(alphaHandle)
        }
    }

    @Test
    fun pickerH264DecodesAndScalesIntoTheSuppliedBitmap() {
        val redFrame = Base64.decode(
            "AAAAAWdCwArclsBEAAADAAQAAAMACjxIngAAAAFozg8sgAAAAWWIhAS8RigACovHAAEo2OAAL60nXXg=",
            Base64.DEFAULT,
        )
        val packet = ByteBuffer.allocateDirect(redFrame.size).apply { put(redFrame) }
        for (config in listOf(Bitmap.Config.ARGB_8888, Bitmap.Config.RGB_565)) {
            val bitmap = Bitmap.createBitmap(16, 16, config)
            val handle = PickerH264.open()
            assertTrue(handle != 0L)
            try {
                assertEquals(1, PickerH264.decode(handle, packet, redFrame.size, bitmap))
                val pixel = bitmap.getPixel(8, 8)
                assertTrue(Color.red(pixel) > 220)
                assertTrue(Color.green(pixel) < 30)
                assertTrue(Color.blue(pixel) < 30)
                assertEquals(255, Color.alpha(pixel))
                assertEquals(1, PickerH264.decode(handle, packet, redFrame.size, null))
            } finally {
                PickerH264.destroy(handle)
                bitmap.recycle()
            }
        }
    }

    @Test
    fun rebuiltLibrarySmokeTestCoversGeneratedBindingAndLifecycle() {
        val native = MtprotoNativeLoader.loadOrStub()
        assertNotSame(MtprotoNative.Stub, native)
        assertTrue(native.libraryVersion().contains("layer 233"))
        assertEquals(233, native.apiLayer())
        assertNotNull(uniffi.monogram_mtproto.generateQrCode("synthetic-login", 16u))

        native.setDownloadChunkKib(512)
        assertEquals(512, native.downloadChunkKib())

        val session =
            InstrumentationRegistry
                .getInstrumentation()
                .targetContext
                .cacheDir
                .resolve("native-api-contract-${System.nanoTime()}.session")
        val handle = native.createClient(1, "synthetic-api-hash", session.absolutePath)
        try {
            assertTrue(native.clientExists(handle))
            assertEquals(1, native.clientApiId(handle))
            assertFalse(native.usesTestDc(handle))
            assertFalse(native.isAuthorized(handle))
            assertNull(native.suspendSettledBackgroundUpdates(handle))
            assertFalse(native.requestBackgroundUpdateDifference(handle))
            native.setTestDc(handle, true)
            assertTrue(native.usesTestDc(handle))
            native.setTestDc(handle, false)
            assertFalse(native.usesTestDc(handle))
        } finally {
            native.destroyClient(handle)
            session.delete()
        }
    }

    @Test
    fun dialogPageEntryPointsRejectUnknownHandles() {
        assertThrows(MtprotoException::class.java) {
            uniffi.monogram_mtproto.getChatsPage(0uL)
        }
        assertThrows(MtprotoException::class.java) {
            uniffi.monogram_mtproto.loadMoreChatsPage(0uL, 100, 1, -39L, 0)
        }
        assertThrows(MtprotoException::class.java) {
            uniffi.monogram_mtproto.getHistoryPage(0uL, 7L, 80, 42, 0, 0)
        }
        val native = MtprotoNativeLoader.loadOrStub()
        assertNotSame(MtprotoNative.Stub, native)
        assertThrows(MtprotoException::class.java) {
            native.getNewerHistoryPage(0L, 7L, 80, 42)
        }
        assertThrows(MtprotoException::class.java) {
            native.getNewerRepliesPage(0L, 7L, 11, 80, 42)
        }
    }

    @Test
    fun messagingEntryPointsLoadAndRejectUnknownHandles() {
        val native = MtprotoNativeLoader.loadOrStub()
        assertNotSame(MtprotoNative.Stub, native)
        assertEquals(233, native.apiLayer())
        val draft = CloudDraft(7L, 0, "synthetic draft", null, 0, 0, false, false)
        val upload =
            uniffi.monogram_mtproto.UploadItemDto(
                path = "synthetic-unused",
                kind = "photo",
                mimeType = "image/jpeg",
                fileName = "fixture.jpg",
                caption = "synthetic caption",
                entitiesJson = null,
                duration = 0,
                width = 0,
                height = 0,
                randomId = 123L,
            )
        val calls: List<() -> Unit> =
            listOf(
                { native.replaceUploadedMedia(0L, 7L, 37, "fixture", upload.copy(caption = "")) },
                { native.sendUploadedMedia(0L, 7L, upload) },
                { native.sendUploadedAlbum(0L, 7L, listOf(upload)) },
                { native.sendSticker(0L, 7L, 27L, 82L, 19L, 37, 11, 123L) },
                {
                    native.sendUploadedMediaWithOptions(
                        0L,
                        7L,
                        upload,
                        0,
                        0,
                        null,
                        uniffi.monogram_mtproto.SendOptions(
                            silent = true,
                            noWebpage = false,
                            scheduleDate = 0x7ffffffe,
                        ),
                    )
                },
                {
                    native.sendUploadedAlbumWithOptions(
                        0L,
                        7L,
                        listOf(upload),
                        0,
                        0,
                        uniffi.monogram_mtproto.SendOptions(
                            silent = true,
                            noWebpage = false,
                            scheduleDate = 0x7ffffffe,
                        ),
                    )
                },
                { native.getMessageReactionsPage(0L, 7L, 37, "fixture") },
                { native.getPollVotesPage(0L, 7L, 37, "fixture") },
                {
                    native.sendDiceWithOptions(
                        0L,
                        7L,
                        "🎲",
                        0,
                        0,
                        123L,
                        uniffi.monogram_mtproto.SendOptions(
                            silent = true,
                            noWebpage = false,
                            scheduleDate = null,
                        ),
                    )
                },
                { native.toggleTodoCompleted(0L, 7L, 37, listOf(0), emptyList()) },
                { native.appendTodoItems(0L, 7L, 37, 1, listOf("Fixture item")) },
                {
                    native.sendPollWithOptions(
                        0L,
                        7L,
                        uniffi.monogram_mtproto.PollSendSpec(
                            "Synthetic question",
                            listOf("First", "Second"),
                            true,
                            false,
                            false,
                            null,
                            null,
                        ),
                        0,
                        0,
                        123L,
                        uniffi.monogram_mtproto.SendOptions(
                            silent = false,
                            noWebpage = false,
                            scheduleDate = null,
                        ),
                    )
                },
                {
                    native.sendChecklistWithOptions(
                        0L,
                        7L,
                        uniffi.monogram_mtproto.ChecklistSendSpec(
                            "Synthetic list",
                            listOf("First", "Second"),
                            true,
                            false,
                        ),
                        0,
                        0,
                        123L,
                        uniffi.monogram_mtproto.SendOptions(
                            silent = false,
                            noWebpage = false,
                            scheduleDate = null,
                        ),
                    )
                },
                {
                    native.importContacts(
                        0L,
                        listOf(
                            uniffi.monogram_mtproto.ContactImportSpec(
                                123L,
                                "+15555550123",
                                "Synthetic",
                                "Contact",
                            ),
                        ),
                    )
                },
                {
                    native.sendLocationWithOptions(
                        0L,
                        7L,
                        uniffi.monogram_mtproto.LocationSendSpec(0.0, 0.0, 900, null),
                        0,
                        0,
                        123L,
                        uniffi.monogram_mtproto.SendOptions(false, false, null),
                    )
                },
                {
                    native.sendContactWithOptions(
                        0L,
                        7L,
                        uniffi.monogram_mtproto.ContactSendSpec(
                            "+15555550123",
                            "Synthetic",
                            "Contact",
                            "",
                        ),
                        0,
                        0,
                        123L,
                        uniffi.monogram_mtproto.SendOptions(
                            silent = false,
                            noWebpage = false,
                            scheduleDate = null,
                        ),
                    )
                },
                { native.editLiveLocation(0L, 7L, 37, null, null, null, true) },
                {
                    native.removeChecklistItem(
                        0L,
                        7L,
                        37,
                        uniffi.monogram_mtproto.ChecklistTextEditDto(0, "", null, "Old", null),
                    )
                },
                {
                    native.editChecklistText(
                        0L,
                        7L,
                        37,
                        uniffi.monogram_mtproto.ChecklistTextEditDto(
                            null,
                            "Synthetic title",
                            null,
                            "Old",
                            null,
                        ),
                    )
                },
                { native.editChecklistTitle(0L, 7L, 37, "Synthetic title") },
                { native.closePoll(0L, 7L, 37) },
                { native.getMessage(0L, 7L, 37) },
                { native.getCloudDrafts(0L) },
                { native.saveCloudDraft(0L, draft) },
                {
                    native.sendTextMessageWithOptions(
                        0L,
                        7L,
                        "synthetic draft",
                        0,
                        null,
                        0,
                        null,
                        123L,
                        uniffi.monogram_mtproto.SendOptions(
                            silent = true,
                            noWebpage = true,
                            scheduleDate = 0x7ffffffe,
                        ),
                    )
                },
                { native.getScheduledHistory(0L, 7L) },
                { native.getScheduledMessages(0L, 7L, listOf(1)) },
                { native.sendScheduledMessages(0L, 7L, listOf(1)) },
                { native.deleteScheduledMessages(0L, 7L, listOf(1)) },
                { native.editScheduledMessage(0L, 7L, 1, 0x7ffffffe, "replacement", null, false) },
            )
        calls.forEach { call -> assertThrows(MtprotoException::class.java) { call() } }
    }

    @Test
    fun textToolsEntryPointsLoadAndRejectUnknownHandles() {
        val native = MtprotoNativeLoader.loadOrStub()
        assertNotSame(MtprotoNative.Stub, native)
        assertEquals(233, native.apiLayer())
        val text =
            uniffi.monogram_mtproto.TextToolTextDto(text = "synthetic text", entitiesJson = null)
        val calls: List<() -> Unit> =
            listOf(
                { native.getTextToolsAvailability(0L, 7L) },
                { native.getTextToolsConfig(0L) },
                { native.translateMessageTexts(0L, 7L, listOf(37), "en") },
                { native.translateTexts(0L, listOf(text), "en") },
                { native.summarizeMessageText(0L, 7L, 37, null) },
                { native.composeTextWithAi(0L, text, true, false, null, null) },
                { native.getAiTextTones(0L) },
                { native.togglePeerTextTranslations(0L, 7L, true) },
                { native.createAiTextTone(0L, "Synthetic tone", "synthetic prompt", 0L, false) },
                {
                    native.updateAiTextTone(
                        0L,
                        "synthetic-tone",
                        "Synthetic tone",
                        "synthetic prompt",
                        0L,
                        false,
                    )
                },
                { native.saveAiTextTone(0L, "synthetic-tone", false) },
                { native.deleteAiTextTone(0L, "synthetic-tone") },
                { native.getAiTextTone(0L, "synthetic-tone") },
                { native.getAiTextToneExample(0L, "synthetic-tone") },
            )
        calls.forEach { call -> assertThrows(MtprotoException::class.java) { call() } }
    }
}
