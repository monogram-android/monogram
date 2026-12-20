package org.monogram.feature.dialog.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.monogram.core.models.TextEntity
import org.monogram.core.ui.ComposerSlotAction
import org.monogram.core.ui.theme.MonogramTheme
import org.monogram.feature.dialog.R

class ComposerEmojiEditingTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun emojiShortcutRemainsEnabledWhileEditing() {
        val actions = mutableListOf<ComposerSlotAction>()
        compose.setContent {
            EditingComposer(TextFieldValue("Existing message"), onSlot = actions::add)
        }
        compose
            .onNodeWithContentDescription(compose.activity.getString(R.string.dialog_panel_emoji))
            .assertIsEnabled()
            .performClick()
        compose
            .onNodeWithContentDescription(compose.activity.getString(R.string.dialog_attach))
            .assertIsNotEnabled()
        compose.runOnIdle { assertEquals(listOf(ComposerSlotAction.Emoji), actions) }
    }

    @Test
    fun staleCustomEmojiEntityDoesNotCrashAnEmptyEditor() {
        val value = mutableStateOf(TextFieldValue())
        compose.setContent {
            EditingComposer(
                value = value.value,
                entities = listOf(TextEntity("custom_emoji", 0, 2, "123")),
                onChange = { value.value = it },
            )
        }
        compose.waitForIdle()
        compose.onNode(hasSetTextAction()).performTextInput("🙂")
        compose.waitForIdle()
        compose.onNode(hasSetTextAction()).performTextClearance()
        compose.waitForIdle()
        compose.runOnIdle { assertEquals("", value.value.text) }
    }

    @Test
    fun composerExpandsAndCollapsesWithoutMovingTheSendButtonOrLosingFocus() {
        val value = mutableStateOf(TextFieldValue())
        compose.setContent {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                Box(Modifier.width(320.dp)) {
                    EditingComposer(value.value, onChange = { value.value = it }, onOpenEditor = {}, onWritingTools = {})
                }
            }
        }
        val field = compose.onNode(hasSetTextAction())
        val attach = compose.onNodeWithContentDescription(compose.activity.getString(R.string.dialog_attach))
        val emoji = compose.onNodeWithContentDescription(compose.activity.getString(R.string.dialog_panel_emoji))
        val writingTools = compose.onNodeWithContentDescription(compose.activity.getString(R.string.dialog_tools_ai))
        val fullscreen = compose.onNodeWithContentDescription(compose.activity.getString(R.string.dialog_editor_open))
        val send = compose.onNodeWithContentDescription(compose.activity.getString(R.string.dialog_editing))
        fun textLayout(): TextLayoutResult {
            val layouts = mutableListOf<TextLayoutResult>()
            field.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            return layouts.single()
        }

        fun lastLineCenter(): Float {
            val layout = textLayout()
            val lastLine = layout.lineCount - 1
            return field.fetchSemanticsNode().boundsInRoot.top +
                (layout.getLineTop(lastLine) + layout.getLineBottom(lastLine)) / 2
        }

        writingTools.assertDoesNotExist()
        fullscreen.assertDoesNotExist()
        field.performTextInput("Hello")
        writingTools.assertExists()
        fullscreen.assertDoesNotExist()
        val compactField = field.fetchSemanticsNode().boundsInRoot
        val compactSend = send.fetchSemanticsNode().boundsInRoot
        assertEquals(compactSend.center.y, attach.fetchSemanticsNode().boundsInRoot.center.y, 2f)
        assertEquals(compactSend.center.y, emoji.fetchSemanticsNode().boundsInRoot.center.y, 2f)
        assertEquals(compactSend.center.y, lastLineCenter(), 2f)

        field.performTextInput("\nSecond line")
        fullscreen.assertDoesNotExist()
        field.performTextInput("\nThird line")
        field.assertIsFocused()
        val expandedField = field.fetchSemanticsNode().boundsInRoot
        val attachBounds = attach.fetchSemanticsNode().boundsInRoot
        val emojiBounds = emoji.fetchSemanticsNode().boundsInRoot
        val toolsBounds = writingTools.fetchSemanticsNode().boundsInRoot
        val fullscreenBounds = fullscreen.fetchSemanticsNode().boundsInRoot
        assertEquals(compactField.left, expandedField.left, 1f)
        assertTrue(attachBounds.right <= expandedField.left)
        assertTrue(expandedField.right <= toolsBounds.left)
        assertTrue(expandedField.bottom > attachBounds.center.y)
        assertTrue(fullscreenBounds.bottom <= toolsBounds.top)
        assertEquals(emojiBounds.center.x, fullscreenBounds.center.x, 1f)
        assertEquals(attachBounds.center.y, toolsBounds.center.y, 1f)
        assertEquals(attachBounds.center.y, emojiBounds.center.y, 1f)
        assertEquals(attachBounds.center.y, lastLineCenter(), 2f)
        assertEquals(compactSend, send.fetchSemanticsNode().boundsInRoot)

        val spacedDraft = "Hello world\n\n\n\n\n\nayahhahshshshshshshs\n\nafafa"
        field.performTextReplacement(spacedDraft)
        field.performTextInputSelection(TextRange(spacedDraft.indexOf("ayah") - 1))
        val paragraphLayout = textLayout()
        val paragraphField = field.fetchSemanticsNode().boundsInRoot
        assertEquals(10, paragraphLayout.lineCount)
        val paragraphScroll = field.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        assertTrue(paragraphScroll.maxValue() > 0f)
        val firstVisibleLine = paragraphLayout.getLineForVerticalPosition(paragraphScroll.value() + 1f)
        assertEquals(paragraphLayout.getLineTop(firstVisibleLine), paragraphScroll.value(), 1f)
        assertEquals(
            paragraphLayout.getLineBottom(firstVisibleLine + 5),
            paragraphScroll.value() + paragraphField.height,
            2f,
        )
        assertEquals(compactSend, send.fetchSemanticsNode().boundsInRoot)

        field.performTextReplacement(List(14) { "Line ${it + 1}" }.joinToString("\n"))
        val longLayout = textLayout()
        val scrollRange = field.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        field.performTouchInput {
            val lineHeight = longLayout.getLineBottom(0) - longLayout.getLineTop(0)
            swipe(center, center + Offset(0f, lineHeight * 1.6f), durationMillis = 500)
        }
        compose.waitForIdle()
        val scroll = scrollRange.value()
        assertTrue(scroll > 0f && scroll < scrollRange.maxValue())
        val viewportEnd = scroll + field.fetchSemanticsNode().boundsInRoot.height
        assertTrue((0 until longLayout.lineCount).any { abs(longLayout.getLineTop(it) - scroll) <= 1f })
        assertTrue((0 until longLayout.lineCount).any { abs(longLayout.getLineBottom(it) - viewportEnd) <= 2f })
        assertEquals(compactSend, send.fetchSemanticsNode().boundsInRoot)

        field.performTextReplacement("A long line that wraps even when it contains no newline")
        fullscreen.assertExists()
        field.performTextReplacement("Short again")
        fullscreen.assertDoesNotExist()
        writingTools.assertExists()
        field.performTextClearance()
        field.assertIsFocused()
        writingTools.assertDoesNotExist()
        fullscreen.assertDoesNotExist()
    }

    @Test
    fun customEmojiOutsideEditedTextIsIgnored() {
        compose.setContent {
            EditingComposer(
                value = TextFieldValue("Text"),
                entities =
                    listOf(
                        TextEntity("custom_emoji", -1, 2, "123"),
                        TextEntity("custom_emoji", 4, 2, "456"),
                        TextEntity("custom_emoji", 0, 0, "789"),
                    ),
            )
        }
        compose.waitForIdle()
        compose.onNode(hasSetTextAction()).assertExists()
    }

    @OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
    @Composable
    private fun EditingComposer(
        value: TextFieldValue,
        entities: List<TextEntity> = emptyList(),
        onChange: (TextFieldValue) -> Unit = {},
        onSlot: (ComposerSlotAction) -> Unit = {},
        onOpenEditor: (() -> Unit)? = null,
        onWritingTools: (() -> Unit)? = null,
    ) {
        MonogramTheme(dynamicColor = false) {
            DialogWriteBar(
                composer = value,
                onComposerChange = onChange,
                onOpenEditor = onOpenEditor,
                onWritingTools = onWritingTools,
                draftEntities = entities,
                sending = false,
                canSendPlain = true,
                canSendPhotos = true,
                isChannel = false,
                editing = true,
                editingBody = "Existing message",
                replyBody = null,
                pendingAttach = emptyList(),
                hasFailed = false,
                onSend = {},
                onSlot = onSlot,
                onRetryFailed = {},
                onCancelEdit = {},
                onClearReply = {},
                onClearAttach = {},
            )
        }
    }
}
