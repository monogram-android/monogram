package org.monogram.feature.chats.ui

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.monogram.core.common.Outcome
import org.monogram.core.models.Chat
import org.monogram.core.models.PeerId
import org.monogram.network.http.MediaRepository
import org.monogram.network.http.TelegramInlineThumbPeek
import org.monogram.network.http.TelegramMediaFetcher
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicInteger

class ChatRowPhotoPreviewTest {
    @get:Rule
    val compose = createComposeRule()

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun showsEmbeddedPhotoWithoutDownloadableThumbnailKey() {
        val jpeg = ByteArrayOutputStream().use { output ->
            val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(android.graphics.Color.GREEN)
            bitmap.compress(Bitmap.CompressFormat.JPEG, 90, output)
            bitmap.recycle()
            output.toByteArray()
        }
        val downloads = AtomicInteger()
        val peeks = AtomicInteger()
        val repository = MediaRepository(
            cacheRoot = temp.newFolder(),
            inlineThumbPeek = TelegramInlineThumbPeek { _, _ ->
                peeks.incrementAndGet()
                jpeg
            },
            telegramFetcher = TelegramMediaFetcher { _, _, _, _, _ ->
                downloads.incrementAndGet()
                Outcome.Err("missing thumbnail")
            },
        )
        try {
            val chat = Chat(
                id = PeerId(1),
                title = "Photo chat",
                unreadCount = 0,
                lastMessageId = 2,
                lastMessageDate = 1L,
                lastMessageMediaKind = "photo",
            )
            compose.setContent {
                MaterialTheme {
                    Box(Modifier.width(320.dp).testTag("chat-row")) {
                        ChatRow(
                            chat = chat,
                            selected = false,
                            savedMessages = false,
                            mediaRepository = repository,
                            showAvatar = false,
                            showReadStatus = false,
                            texts = chatListTexts(),
                            onClick = {},
                            onAvatarClick = null,
                        )
                    }
                }
            }
            compose.waitUntil("The row requests the embedded thumbnail", timeoutMillis = 5_000) {
                peeks.get() > 0
            }
            compose.waitUntil("The row renders the embedded thumbnail", timeoutMillis = 5_000) {
                val pixels = compose.onNodeWithTag("chat-row").captureToImage().toPixelMap()
                (0 until pixels.height).any { y ->
                    (0 until pixels.width).any { x ->
                        val pixel = pixels[x, y]
                        pixel.green > 0.9f && pixel.red < 0.1f && pixel.blue < 0.1f
                    }
                }
            }
            assertEquals(0, downloads.get())
        } finally {
            repository.shutdown()
        }
    }
}
