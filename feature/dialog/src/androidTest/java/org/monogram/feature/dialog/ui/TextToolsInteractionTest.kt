package org.monogram.feature.dialog.ui

import android.content.ClipboardManager
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.monogram.core.common.telegram.TelegramError
import org.monogram.core.models.Message
import org.monogram.core.models.MessageId
import org.monogram.core.models.PeerId
import org.monogram.core.models.TextEntity
import org.monogram.core.models.TextToolText
import org.monogram.core.models.TextToolsAvailability
import org.monogram.core.ui.components.languageDisplayName
import org.monogram.core.ui.theme.MonogramTheme
import org.monogram.feature.dialog.DialogTextToolsState
import org.monogram.feature.dialog.InlineTranslation
import org.monogram.feature.dialog.R
import org.monogram.feature.dialog.TextToolsAction

class TextToolsInteractionTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun summaryReplacesBodyAndOriginalRestoresRichCodeBlock() {
        val original = "val answer = 42"
        val message =
            Message(
                MessageId(PeerId(5), 11),
                null,
                original,
                10,
                outgoing = false,
                entities = listOf(TextEntity("pre", 0, original.length, "kotlin")),
            )
        val summary = "Defines the answer."
        compose.setContent {
            MonogramTheme(dynamicColor = false) {
                MessageBubble(
                    message,
                    null,
                    showSender = false,
                    joinsMessageAbove = false,
                    joinsMessageBelow = false,
                    mediaRepository = null,
                    inlineTranslation =
                        InlineTranslation(
                            message,
                            TextToolText(summary),
                            summary = true,
                        ),
                )
            }
        }
        val summaryLabel = compose.activity.getString(R.string.dialog_tools_summary_result)
        val showOriginal = compose.activity.getString(R.string.dialog_tools_show_original)
        compose.onNodeWithText(summaryLabel).assertIsDisplayed()
        compose.onNodeWithText(summary).assertIsDisplayed()
        compose.onNodeWithText(original).assertDoesNotExist()

        compose.onNodeWithText(showOriginal).performClick()
        compose.onNodeWithText(original).assertIsDisplayed()
        compose.onNodeWithText("KOTLIN").assertIsDisplayed()
        compose.onNodeWithText(summary).assertDoesNotExist()

        compose.onNodeWithText(summaryLabel).performClick()
        compose.onNodeWithText(summary).assertIsDisplayed()
        compose.onNodeWithText("KOTLIN").assertDoesNotExist()
    }

    @Test
    fun translationBarTogglesChatInOneTap() {
        var state by mutableStateOf(
            DialogTextToolsState(
                availability = TextToolsAvailability(),
                chatAllowed = true,
            ),
        )
        var lastAction: TextToolsAction? = null
        compose.setContent {
            MonogramTheme(dynamicColor = false) {
                Column {
                    val onAction: (TextToolsAction) -> Unit = { action ->
                        lastAction = action
                        if (action is TextToolsAction.ChatEnabled) state = state.copy(chatEnabled = action.enabled)
                    }
                    DialogTranslationMenu(state, onAction)
                    DialogRequestNotice(chatTranslationFailures(state, chatBarVisible = true, onAction = onAction))
                }
            }
        }
        val translate = compose.activity.getString(
            R.string.dialog_tools_target_language,
            languageDisplayName(state.targetLanguage)
        )
        val active = compose.activity.getString(
            R.string.dialog_tools_translated_language,
            languageDisplayName(state.targetLanguage),
        )
        compose.onNodeWithText(translate).assertDoesNotExist()
        compose.runOnIdle { state = state.copy(hasChatTranslationContent = true) }
        compose.onNodeWithText(translate).performClick()
        val flood = TelegramError.parse("FLOOD_WAIT_17")
        compose.runOnIdle {
            assertEquals(TextToolsAction.ChatEnabled(true), lastAction)
            state = state.copy(chatError = flood, hasChatTranslationContent = false)
        }
        compose.onNodeWithText(compose.activity.getString(org.monogram.core.ui.R.string.status_flood_wait, 17))
            .assertIsDisplayed()
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.dialog_retry_load)).assertDoesNotExist()
        compose.onNodeWithText(active).performClick()
        compose.runOnIdle {
            assertEquals(TextToolsAction.ChatEnabled(false), lastAction)
            state =
                state.copy(
                    availability = TextToolsAvailability(peerTranslationsDisabled = true),
                    chatError = null,
                    peerError = TelegramError.parse("RPC 500: INTERNAL"),
                )
        }
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.dialog_retry_load))
            .performClick()
        compose.runOnIdle { assertEquals(TextToolsAction.PeerDisabled(false), lastAction) }
    }

    @Test
    fun simultaneousFailuresShareNoticeAndRetryAction() {
        var retrying by mutableStateOf(true)
        var retries = 0
        val error = TelegramError.parse("RPC 500: INTERNAL")
        compose.setContent {
            MonogramTheme(dynamicColor = false) {
                DialogRequestNotice(
                    listOf(
                        DialogRequestFailure("history", error) { retries++ },
                        DialogRequestFailure("translation-availability", error) { retries++ },
                    ),
                    retrying = retrying,
                )
            }
        }
        val retryLabel = compose.activity.getString(R.string.dialog_retry_load)
        val genericError = compose.activity.getString(org.monogram.core.ui.R.string.status_generic)
        compose.onAllNodesWithText(genericError).assertCountEquals(1)
        compose.onNodeWithText(compose.activity.getString(R.string.dialog_request_retrying)).assertIsDisplayed()
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.dialog_copy_error_details)).assertIsDisplayed()
        compose.onNodeWithContentDescription(retryLabel).assertDoesNotExist()
        compose.runOnIdle { retrying = false }
        compose.onAllNodesWithContentDescription(retryLabel).assertCountEquals(1)
        compose.onNodeWithContentDescription(retryLabel).performClick()
        compose.runOnIdle { assertEquals(2, retries) }
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.dialog_copy_error_details)).performClick()
        val clipboard = compose.activity.getSystemService(ClipboardManager::class.java)
        compose.waitUntil {
            val details = clipboard.primaryClip?.getItemAt(0)?.text?.toString()
            details?.contains("history kind=Internal code=500") == true &&
                details.contains("translation-availability kind=Internal code=500")
        }
    }

    @Test
    fun shorterTranslationKeepsTheMessageBubbleWidth() {
        val original = "Le magasin situé près de la gare est fermé pour le reste de la journée."
        val translated = "Closed today."
        val message = Message(MessageId(PeerId(5), 12), null, original, 10, outgoing = false)
        lateinit var timestamp: String
        compose.setContent {
            MonogramTheme(dynamicColor = false) {
                timestamp = messageTime(message.date)
                MessageBubble(
                    message,
                    null,
                    showSender = false,
                    joinsMessageAbove = false,
                    joinsMessageBelow = false,
                    mediaRepository = null,
                    inlineTranslation = InlineTranslation(message, TextToolText(translated)),
                )
            }
        }
        val time = compose.onNodeWithText(timestamp)
        compose.onNodeWithText(translated).assertIsDisplayed()
        val translatedEdge = time.fetchSemanticsNode().boundsInRoot.right
        compose.onNodeWithText(compose.activity.getString(R.string.dialog_tools_show_original)).performClick()
        compose.onNodeWithText(original).assertIsDisplayed()
        assertEquals(translatedEdge, time.fetchSemanticsNode().boundsInRoot.right, 1f)
        compose.onNodeWithText(compose.activity.getString(R.string.dialog_tools_show_translation)).performClick()
        assertEquals(translatedEdge, time.fetchSemanticsNode().boundsInRoot.right, 1f)
    }

    @Test
    fun translationSwapsInPlaceAndUnchangedTextHasNoToggle() {
        val original = "Bonjour"
        val quote = "Bonne nuit"
        val translatedQuote = "Good night"
        val message = Message(MessageId(PeerId(5), 11), null, original, 10, outgoing = false, replyQuote = quote)
        var translated by mutableStateOf("Hello")
        lateinit var timestamp: String
        compose.setContent {
            MonogramTheme(dynamicColor = false) {
                timestamp = messageTime(message.date)
                MessageBubble(
                    message,
                    null,
                    showSender = false,
                    joinsMessageAbove = false,
                    joinsMessageBelow = false,
                    mediaRepository = null,
                    inlineTranslation = InlineTranslation(message, TextToolText(translated)),
                    translatedQuote = TextToolText(translatedQuote),
                )
            }
        }
        val showOriginal = compose.activity.getString(R.string.dialog_tools_show_original)
        val showTranslation = compose.activity.getString(R.string.dialog_tools_show_translation)
        compose.onNodeWithText("Hello").assertIsDisplayed()
        compose.onNodeWithText(original).assertDoesNotExist()
        val quoteBounds = compose.onNodeWithText(translatedQuote).fetchSemanticsNode().boundsInRoot
        val bodyBounds = compose.onNodeWithText("Hello").fetchSemanticsNode().boundsInRoot
        val timeBounds = compose.onNodeWithText(timestamp).fetchSemanticsNode().boundsInRoot
        org.junit.Assert.assertTrue(quoteBounds.bottom <= bodyBounds.top && bodyBounds.bottom <= timeBounds.top)
        compose.onNodeWithText(showOriginal).performClick()
        compose.onNodeWithText(original).assertIsDisplayed()
        compose.onNodeWithText(quote).assertIsDisplayed()
        compose.onNodeWithText("Hello").assertDoesNotExist()
        compose.onNodeWithText(showTranslation).performClick()
        compose.onNodeWithText("Hello").assertIsDisplayed()
        compose.onNodeWithText(translatedQuote).assertIsDisplayed()
        compose.runOnIdle { translated = " BONJOUR " }
        compose.onNodeWithText(original).assertIsDisplayed()
        compose.onNodeWithText(showOriginal).assertDoesNotExist()
        compose.onNodeWithText(showTranslation).assertDoesNotExist()
        compose.runOnIdle { translated = "  " }
        compose.onNodeWithText(original).assertIsDisplayed()
        compose.onNodeWithText(showOriginal).assertDoesNotExist()
    }
}
