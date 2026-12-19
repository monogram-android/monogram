package org.monogram.feature.dialog.ui

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.monogram.core.common.Outcome
import org.monogram.core.models.Message
import org.monogram.core.models.MessageId
import org.monogram.core.models.PeerId
import org.monogram.core.ui.theme.MonogramTheme
import org.monogram.network.http.MediaRepository
import org.monogram.network.http.TelegramInlineThumbPeek
import org.monogram.network.http.TelegramMediaFetcher
import java.io.ByteArrayOutputStream

class PinnedMessagePreviewTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun pinnedPhotoShowsEmbeddedPreviewWhenThumbnailDownloadFails() {
        val jpeg = ByteArrayOutputStream().use { output ->
            val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(android.graphics.Color.GREEN)
            bitmap.compress(Bitmap.CompressFormat.JPEG, 90, output)
            bitmap.recycle()
            output.toByteArray()
        }
        val repository = MediaRepository(
            cacheRoot = temp.newFolder(),
            telegramFetcher = TelegramMediaFetcher { _, _, _, _, _ -> Outcome.Err("missing thumbnail") },
            inlineThumbPeek = TelegramInlineThumbPeek { _, _ -> jpeg },
        )
        try {
            val pin = Message(
                id = MessageId(PeerId(1), 2),
                senderId = null,
                text = null,
                date = 0L,
                outgoing = false,
                mediaKind = "photo",
                mediaCacheKey = "photo:pinned-preview",
            )
            compose.setContent {
                MonogramTheme {
                    Box(Modifier.width(320.dp).testTag("pinned-bar")) {
                        PinnedMessageBar(pin, 1, repository, onJump = {}, onOpenList = {})
                    }
                }
            }
            compose.waitUntil(timeoutMillis = 5_000) {
                val pixels = compose.onNodeWithTag("pinned-bar").captureToImage().toPixelMap()
                val thumbnail = pixels[pixels.width * 36 / 320, pixels.height / 2]
                thumbnail.green > 0.9f && thumbnail.red < 0.1f && thumbnail.blue < 0.1f
            }
        } finally {
            repository.shutdown()
        }
    }
}
