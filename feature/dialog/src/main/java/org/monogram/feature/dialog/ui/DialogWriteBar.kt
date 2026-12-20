@file:OptIn(ExperimentalFoundationApi::class)

package org.monogram.feature.dialog.ui

import android.content.res.Configuration
import android.net.Uri
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.content.MediaType
import androidx.compose.foundation.content.ReceiveContentListener
import androidx.compose.foundation.content.TransferableContent
import androidx.compose.foundation.content.consume
import androidx.compose.foundation.content.contentReceiver
import androidx.compose.foundation.content.hasMediaType
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.contextmenu.provider.LocalTextContextMenuDropdownProvider
import androidx.compose.foundation.text.contextmenu.provider.LocalTextContextMenuToolbarProvider
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.OpenInFull
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalTextToolbar
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ScrollAxisRange
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.verticalScrollAxisRange
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import org.monogram.core.models.StyledText
import org.monogram.core.models.TextEntity
import org.monogram.core.models.UploadItem
import org.monogram.core.models.WebpagePreview
import org.monogram.core.ui.AppearanceSettings
import org.monogram.core.ui.ComposerSlotAction
import org.monogram.core.ui.ExpressiveDefaults
import org.monogram.core.ui.canSend
import org.monogram.core.ui.components.ChatComposerLayout
import org.monogram.core.ui.theme.MonogramTheme
import org.monogram.feature.dialog.R
import org.monogram.feature.dialog.ReadOnlyBarAction
import org.monogram.feature.dialog.readOnlyBarAction
import java.io.File
import java.net.URI
import kotlin.math.abs
import kotlin.math.roundToInt

@OptIn(
    ExperimentalMaterial3Api::class,
    ExperimentalMaterial3ExpressiveApi::class,
    ExperimentalFoundationApi::class,
)
@Composable
internal fun DialogWriteBar(
    composer: TextFieldValue,
    onComposerChange: (TextFieldValue) -> Unit,
    draftFormatting: Boolean = false,
    markdownAvailable: Boolean = false,
    onOpenEditor: (() -> Unit)? = null,
    onWritingTools: (() -> Unit)? = null,
    draftPreview: StyledText? = null,
    draftHasMarkdown: Boolean = false,
    draftHasEntities: Boolean = false,
    draftEntities: List<TextEntity> = emptyList(),
    onDraftFormatting: (Boolean) -> Unit = {},
    sending: Boolean,
    accessKnown: Boolean = true,
    canView: Boolean = true,
    canSendPlain: Boolean,
    canSendPhotos: Boolean,
    canSendStructured: Boolean = false,
    isChannel: Boolean,
    isGroup: Boolean = false,
    left: Boolean = false,
    muted: Boolean = false,
    blockedByMe: Boolean = false,
    onReadOnlyBar: () -> Unit = {},
    editing: Boolean,
    editingBody: String,
    replyBody: String?,
    pendingAttach: List<UploadItem>,
    hasFailed: Boolean,
    onSend: () -> Unit,
    sendMenu: (@Composable () -> Unit)? = null,
    onSendLongClick: (() -> Unit)? = null,
    onReplaceAttachment: (() -> Unit)? = null,
    onSlot: (ComposerSlotAction) -> Unit = {},
    onRetryFailed: () -> Unit,
    onCancelEdit: () -> Unit,
    onClearReply: () -> Unit,
    onClearAttach: () -> Unit,
    onReceiveMedia: (List<Uri>, TransferableContent?) -> Unit = { _, _ -> },
    onSelectionMenuVisibilityChange: (Boolean) -> Unit = {},
    onLineCount: (Int) -> Unit = {},
    hint: String? = null,
    composerFocusSeq: Int = 0,
    linkPreview: WebpagePreview? = null,
    linkPreviewLoading: Boolean = false,
    linkPreviewHidden: Boolean = false,
    linkPreviewUrls: List<String> = emptyList(),
    linkPreviewChoice: String? = null,
    onSelectLinkPreview: (String) -> Unit = {},
    onDismissLinkPreview: () -> Unit = {},
    onRestoreLinkPreview: () -> Unit = {},
    panelOpen: Boolean = false,
    onClosePanel: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val keyboard = LocalSoftwareKeyboardController.current
    val composerFocus = remember {
        FocusRequester()
    }
    val closePanel = rememberUpdatedState(onClosePanel)
    var panelWasOpen by remember { mutableStateOf(panelOpen) }
    LaunchedEffect(panelOpen) {
        val closedAfterPanel = panelWasOpen && !panelOpen
        panelWasOpen = panelOpen
        if (closedAfterPanel) {
            composerFocus.requestFocus()
            keyboard?.show()
        }
    }
    LaunchedEffect(composerFocusSeq) {
        if (composerFocusSeq <= 0) return@LaunchedEffect
        composerFocus.requestFocus()
        keyboard?.show()
    }
    val appearance by AppearanceSettings.state.collectAsStateWithLifecycle()
    val canCompose =
        !accessKnown || (canView && !left && !blockedByMe && (canSendPlain || canSendPhotos || canSendStructured))
    val readOnly = remember { MutableTransitionState(!canCompose) }
    readOnly.targetState = !canCompose
    val motion = MaterialTheme.motionScheme
    AnimatedVisibility(
        visibleState = readOnly,
        modifier = modifier,
        enter = fadeIn(motion.fastEffectsSpec()) + slideInVertically(motion.fastSpatialSpec()) { it / 2 },
        exit = fadeOut(motion.fastEffectsSpec()) + slideOutVertically(motion.fastSpatialSpec()) { it / 2 },
    ) {
        ReadOnlyActionBar(
            action = readOnlyBarAction(
                isChannel = isChannel,
                isGroup = isGroup,
                left = left,
                muted = muted,
                blockedByMe = blockedByMe,
                accessKnown = accessKnown,
                canView = canView,
                canSendPlain = canSendPlain,
                canSendPhotos = canSendPhotos,
                canSendStructured = canSendStructured,
            ),
            onClick = onReadOnlyBar,
            isChannel = isChannel,
        )
    }
    if (readOnly.currentState || readOnly.targetState) return

    val sendEnabled = when {
        !accessKnown || !canView || left || blockedByMe || sending -> {
            false
        }

        editing -> {
            (composer.text.isNotBlank() && canSendPlain) || (pendingAttach.isNotEmpty() && canSendPhotos)
        }

        else -> {
            (composer.text.isNotBlank() && canSendPlain) || (pendingAttach.isNotEmpty() && canSendPhotos)
        }
    }
    val scheme = MaterialTheme.colorScheme

    Surface(
        modifier = modifier.fillMaxWidth(),
        color = scheme.surfaceContainer,
        contentColor = scheme.onSurface,
    ) {
        Column(
            modifier = Modifier
                .navigationBarsPadding()
                .padding(start = 8.dp, end = 8.dp, top = 4.dp, bottom = 6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            val currentFormattingCallback by rememberUpdatedState(onDraftFormatting)
            val setFormatting =
                remember { { enabled: Boolean -> currentFormattingCallback(enabled) } }
            ComposerFormattingActions(
                markdownAvailable,
                draftHasMarkdown,
                draftFormatting,
                setFormatting,
            )
            ComposerSendPreview(
                draftPreview,
                composer.text.isNotEmpty() && ((markdownAvailable && draftFormatting) || draftHasEntities),
            )
            if (hasFailed) {
                TextButton(
                    onClick = onRetryFailed,
                    shapes = ExpressiveDefaults.buttonShapesFor(ButtonDefaults.MinHeight),
                ) {
                    Text(stringResource(R.string.dialog_retry))
                }
            }
            if (editing) {
                WriteBarContext(
                    title = stringResource(R.string.dialog_editing),
                    body = editingBody,
                    onClear = onCancelEdit,
                    leading = onReplaceAttachment?.let { replace ->
                        {
                            FilledTonalIconButton(
                                onClick = replace,
                                enabled = !sending,
                                shapes = IconButtonDefaults.shapes(),
                                modifier = Modifier.size(48.dp),
                            ) {
                                Icon(
                                    Icons.Outlined.PhotoLibrary,
                                    contentDescription = stringResource(R.string.dialog_replace_attachment),
                                    modifier = Modifier.size(24.dp),
                                )
                            }
                        }
                    },
                )
            }
            replyBody?.let { body ->
                WriteBarContext(
                    title = stringResource(R.string.dialog_replying),
                    body = body,
                    onClear = onClearReply,
                )
            }
            LinkPreviewWriteBar(
                urls = linkPreviewUrls,
                choice = linkPreviewChoice,
                preview = linkPreview,
                loading = linkPreviewLoading,
                hidden = linkPreviewHidden,
                onSelect = onSelectLinkPreview,
                onDismiss = onDismissLinkPreview,
                onRestore = onRestoreLinkPreview,
            )
            if (pendingAttach.isNotEmpty()) {
                WriteBarContext(
                    title = when {
                        pendingAttach.size > 1 -> stringResource(R.string.dialog_attach)
                        pendingAttach.first().kind == "video" -> stringResource(R.string.dialog_media_video)
                        pendingAttach.first().kind == "document" -> stringResource(R.string.dialog_media_document)
                        else -> stringResource(R.string.dialog_media_photo)
                    },
                    body = if (pendingAttach.size > 1) pendingAttach.size.toString() else "",
                    onClear = onClearAttach,
                    leading = {
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            pendingAttach.take(4).forEach { item ->
                                AsyncImage(
                                    model = File(item.path),
                                    contentDescription = stringResource(R.string.dialog_attach),
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier
                                        .size(32.dp)
                                        .clip(MaterialTheme.shapes.extraSmall),
                                )
                            }
                        }
                    },
                    clearDescription = stringResource(R.string.dialog_attach_remove),
                )
            }
            val leftAction = appearance.leftComposerAction
            val rightAction = appearance.rightComposerAction
            val writingTools = onWritingTools?.takeIf { appearance.showAiWritingButton }
            ChatComposerLayout(
                style = appearance.composerStyle,
                leftAction = leftAction,
                rightAction = rightAction,
                leftEnabled = if (editing) {
                    leftAction == ComposerSlotAction.Emoji
                } else {
                    leftAction.canSend(
                        canSendPlain,
                        canSendPhotos,
                        canSendStructured,
                    )
                },
                rightEnabled = if (editing) {
                    rightAction == ComposerSlotAction.Emoji
                } else {
                    rightAction.canSend(
                        canSendPlain,
                        canSendPhotos,
                        canSendStructured,
                    )
                },
                sendEnabled = sendEnabled,
                sending = sending,
                editing = editing,
                leftDescription = composerSlotDescription(leftAction),
                rightDescription = composerSlotDescription(rightAction),
                sendDescription = stringResource(if (editing) R.string.dialog_editing else R.string.dialog_send),
                onLeft = {
                    keyboard?.hide()
                    onSlot(leftAction)
                },
                onRight = {
                    keyboard?.hide()
                    onSlot(rightAction)
                },
                onSend = onSend,
                sendMenu = sendMenu,
                onSendLongClick = onSendLongClick,
                sendOptionsDescription = stringResource(R.string.dialog_send_options),
                draftText = composer.text,
                trailingAction = if (writingTools == null) null else {
                    {
                        IconButton(
                            onClick = writingTools,
                            enabled = !sending,
                            colors = IconButtonDefaults.iconButtonColors(contentColor = scheme.primary),
                            modifier = Modifier.size(40.dp).clip(CircleShape),
                        ) {
                            Icon(
                                Icons.Outlined.AutoAwesome,
                                stringResource(R.string.dialog_tools_ai),
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }
                },
                topTrailing = if (onOpenEditor == null) null else {
                    {
                        IconButton(
                            onClick = onOpenEditor,
                            colors = IconButtonDefaults.iconButtonColors(contentColor = scheme.onSurfaceVariant),
                            modifier = Modifier.size(40.dp),
                        ) {
                            Icon(
                                Icons.Outlined.OpenInFull,
                                stringResource(R.string.dialog_editor_open),
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                },
            ) {
                val fieldStyle = MaterialTheme.typography.bodyLarge.copy(
                    color = scheme.onSurface,
                    platformStyle = PlatformTextStyle(includeFontPadding = false),
                    lineHeightStyle = LineHeightStyle(
                        alignment = LineHeightStyle.Alignment.Center,
                        trim = LineHeightStyle.Trim.None,
                    ),
                )
                val lineHeight = with(LocalDensity.current) { fieldStyle.lineHeight.toDp() }
                val verticalPadding = ((48.dp - lineHeight) / 2).coerceIn(8.dp, 14.dp)
                Box(
                    Modifier.fillMaxWidth().padding(vertical = verticalPadding),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    val measurer = rememberTextMeasurer()
                    if (composer.text.isEmpty()) {
                        Text(
                            text = hint ?: stringResource(R.string.dialog_message_hint),
                            style = fieldStyle,
                            color = scheme.onSurfaceVariant,
                        )
                    }
                    val textFieldState = rememberTextFieldState(
                        initialText = composer.text,
                        initialSelection = composer.selection,
                    )
                    val textScroll = rememberScrollState()
                    var textLayout by remember { mutableStateOf<TextLayoutResult?>(null) }
                    LaunchedEffect(textScroll, textFieldState) {
                        snapshotFlow {
                            val scroll = textScroll.value
                            val layout = textLayout
                            if (layout == null || textScroll.isScrollInProgress || scroll == 0 || scroll == textScroll.maxValue) {
                                scroll
                            } else {
                                // Keep the viewport on a whole line after scrolling without losing the visible caret.
                                val topLine = layout.getLineForVerticalPosition(scroll.toFloat())
                                val lineStart = layout.getLineTop(topLine).roundToInt()
                                val lineEnd = layout.getLineBottom(topLine).roundToInt().coerceAtMost(textScroll.maxValue)
                                val cursor = layout.getCursorRect(textFieldState.selection.end.coerceIn(0, layout.layoutInput.text.length))
                                val viewport = textScroll.viewportSize
                                val cursorVisible = cursor.bottom > scroll && cursor.top < scroll + viewport
                                listOf(lineStart, lineEnd)
                                    .filter { !cursorVisible || (cursor.bottom > it && cursor.top < it + viewport) }
                                    .minByOrNull { abs(it - scroll) } ?: scroll
                            }
                        }.collect { target ->
                            if (!textScroll.isScrollInProgress && textScroll.value != target) textScroll.scrollTo(target)
                        }
                    }
                    val latestComposer by rememberUpdatedState(composer)
                    val publishedEdits = remember { mutableListOf<TextFieldValue>() }
                    val latestComposerChange by rememberUpdatedState(onComposerChange)
                    val latestReceiveMedia by rememberUpdatedState(onReceiveMedia)
                    LaunchedEffect(textFieldState) {
                        snapshotFlow {
                            TextFieldValue(
                                text = textFieldState.text.toString(),
                                selection = textFieldState.selection,
                                composition = textFieldState.composition,
                            )
                        }.collect { updated ->
                            if (updated != latestComposer) {
                                publishedEdits.add(updated)
                                latestComposerChange(updated)
                            }
                        }
                    }
                    LaunchedEffect(composer.text, composer.selection) {
                        val acknowledged = publishedEdits.indexOfLast {
                            it.text == composer.text && it.selection == composer.selection
                        }
                        if (acknowledged >= 0) {
                            // Parent acknowledgements can arrive after the IME has advanced.
                            publishedEdits.subList(0, acknowledged + 1).clear()
                            return@LaunchedEffect
                        }
                        publishedEdits.clear()
                        val fieldText = textFieldState.text.toString()
                        val fieldSelection = textFieldState.selection
                        if (fieldText == composer.text && fieldSelection == composer.selection) {
                            return@LaunchedEffect
                        }
                        textFieldState.edit {
                            // Replacing an unchanged buffer collapses IME selection, so
                            // the next Delete only removes the last glyph.
                            if (fieldText != composer.text) {
                                replace(0, length, composer.text)
                            }
                            selection = composer.selection
                        }
                    }
                    val receiveMedia = remember(canSendPhotos, editing) {
                        ReceiveContentListener { content ->
                            if (!canSendPhotos || editing || !content.hasMediaType(MediaType.Image)) {
                                content
                            } else {
                                val uris = buildList {
                                    val clip = content.clipEntry.clipData
                                    for (index in 0 until clip.itemCount) {
                                        clip.getItemAt(index).uri?.let(::add)
                                    }
                                }.distinct().filter { uri ->
                                    runCatching {
                                        context.contentResolver.getType(uri)
                                            ?.startsWith("image/") == true
                                    }.getOrDefault(false)
                                }
                                if (uris.isNotEmpty()) latestReceiveMedia(uris, content)
                                content.consume { it.uri in uris }
                            }
                        }
                    }
                    val emojiSpans = remember(composer.text, draftEntities) {
                        composerEmojiSpans(composer.text) + draftEntities.asSequence()
                            .filter { it.kind == "custom_emoji" }.mapNotNull { entity ->
                                val documentId =
                                    entity.url?.toLongOrNull() ?: return@mapNotNull null
                                ComposerEmojiSpan(
                                    documentId = documentId,
                                    displayStart = entity.offset,
                                    displayLength = entity.length,
                                )
                            }.toList()
                    }.distinctBy { it.displayStart to it.documentId }
                    var fieldWidth by remember { mutableIntStateOf(0) }
                    val latestSelectionMenuVisibilityChange by rememberUpdatedState(
                        onSelectionMenuVisibilityChange,
                    )
                    val textToolbar = remember {
                        ComposerTextToolbar { latestSelectionMenuVisibilityChange(it) }
                    }
                    val textContextMenu = remember {
                        ComposerTextContextMenu { latestSelectionMenuVisibilityChange(it) }
                    }
                    CompositionLocalProvider(
                        LocalTextToolbar provides textToolbar,
                        LocalTextContextMenuToolbarProvider provides textContextMenu,
                        LocalTextContextMenuDropdownProvider provides textContextMenu,
                    ) {
                        Box(Modifier.fillMaxWidth()) {
                            BasicTextField(
                                state = textFieldState,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .semantics {
                                        verticalScrollAxisRange = ScrollAxisRange(
                                            value = { textScroll.value.toFloat() },
                                            maxValue = { textScroll.maxValue.toFloat() },
                                        )
                                    }
                                    .focusRequester(composerFocus)
                                    .closePanelOnTap(panelOpen) {
                                        closePanel.value()
                                    }
                                    .contentReceiver(receiveMedia)
                                    .onPreviewKeyEvent { event ->
                                        if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                                        if (event.key != Key.Backspace && event.key != Key.Delete) {
                                            return@onPreviewKeyEvent false
                                        }
                                        val range = textFieldState.selection
                                        if (!composerDeleteRemovesSelection(range)) return@onPreviewKeyEvent false
                                        textFieldState.edit {
                                            replace(range.min, range.max, "")
                                            selection = TextRange(range.min)
                                        }
                                        true
                                    }
                                    .onSizeChanged { fieldWidth = it.width },
                                enabled = accessKnown && (editing || canSendPlain),
                                outputTransformation = null,
                                textStyle = fieldStyle,
                                cursorBrush = SolidColor(scheme.primary),
                                scrollState = textScroll,
                                lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = 6),
                                onTextLayout = { layout ->
                                    textLayout = layout()
                                    textLayout?.let { onLineCount(it.lineCount) }
                                },
                                keyboardOptions = KeyboardOptions(
                                    capitalization = KeyboardCapitalization.Sentences,
                                    keyboardType = KeyboardType.Text,
                                    imeAction = if (appearance.sendByEnter) ImeAction.Send else ImeAction.Default,
                                ),
                                onKeyboardAction = {
                                    if (appearance.sendByEnter && sendEnabled) onSend()
                                },
                            )
                            if (emojiSpans.isNotEmpty() && fieldWidth > 0) {
                                val collapsed =
                                    collapseCustomEmojiMarkdown(composer.text)?.text?.text
                                        ?: composer.text
                                val layout = measurer.measure(
                                    text = collapsed,
                                    style = fieldStyle,
                                    constraints = Constraints(maxWidth = fieldWidth),
                                )
                                emojiSpans.forEach { span ->
                                    if (span.displayStart !in collapsed.indices || span.displayLength <= 0) {
                                        return@forEach
                                    }
                                    val box = layout.getBoundingBox(span.displayStart)
                                    Box(
                                        modifier = Modifier.offset {
                                            IntOffset(box.left.toInt(), box.top.toInt())
                                        },
                                    ) {
                                        CustomEmojiGlyph(
                                            documentId = span.documentId,
                                            fallback = "🙂",
                                            size = 20.dp,
                                            compact = true,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun LinkPreviewWriteBar(
    urls: List<String>,
    choice: String?,
    preview: WebpagePreview?,
    loading: Boolean,
    hidden: Boolean,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
    onRestore: () -> Unit,
) {
    val showChips = urls.size > 1
    val showCard = loading || hidden || preview?.hasContent == true
    AnimatedVisibility(
        visible = showChips || showCard,
        enter = fadeIn(animationSpec = tween(200)) + expandVertically(animationSpec = tween(200)),
        exit = fadeOut(animationSpec = tween(150)) + shrinkVertically(animationSpec = tween(150)),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (showChips) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(start = 8.dp, end = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    urls.forEach { url ->
                        val selected = url == choice
                        val label = composerLinkPreviewTabLabel(url)
                        val description = stringResource(R.string.dialog_link_preview_choice, label)
                        FilterChip(
                            selected = selected,
                            onClick = {
                                if (!selected || hidden) onSelect(url)
                            },
                            label = {
                                Text(
                                    text = label,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                            modifier = Modifier
                                .widthIn(max = 144.dp)
                                .semantics { contentDescription = description },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                                selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
                            ),
                        )
                    }
                }
            }
            when {
                loading -> {
                    WriteBarContext(
                        title = stringResource(R.string.dialog_link_preview_loading),
                        body = "",
                        onClear = onDismiss,
                    )
                }

                hidden -> {
                    TextButton(onClick = onRestore) {
                        Text(stringResource(R.string.dialog_restore_preview))
                    }
                }

                else -> {
                    preview?.takeIf { it.hasContent }?.let { page ->
                        WriteBarContext(
                            title = page.siteName?.takeIf { it.isNotBlank() }
                                ?: page.title?.takeIf { it.isNotBlank() } ?: page.url,
                            body = page.description?.takeIf { it.isNotBlank() }
                                ?: page.title.orEmpty(),
                            onClear = onDismiss,
                        )
                    }
                }
            }
        }
    }
}

internal fun composerLinkPreviewTabLabel(url: String): String {
    val host =
        runCatching { URI(url).host }.getOrNull()?.removePrefix("www.")?.takeIf { it.isNotBlank() }
    return host ?: url
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ReadOnlyActionBar(
    action: ReadOnlyBarAction,
    onClick: () -> Unit,
    isChannel: Boolean,
    modifier: Modifier = Modifier,
) {
    val label = stringResource(
        when (action) {
            ReadOnlyBarAction.Join -> {
                R.string.dialog_join
            }

            ReadOnlyBarAction.Mute -> {
                R.string.dialog_mute
            }

            ReadOnlyBarAction.Unmute -> {
                R.string.dialog_unmute
            }

            ReadOnlyBarAction.Unblock -> {
                R.string.dialog_unblock
            }

            ReadOnlyBarAction.Restricted -> {
                // Read-only broadcast channels don't need a posting action or a notice.
                if (!isChannel) {
                    RestrictionBar(
                        text = stringResource(R.string.dialog_cant_send),
                        modifier = modifier,
                    )
                }
                return
            }
        },
    )
    val motion = MaterialTheme.motionScheme
    Surface(
        modifier = modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        Button(
            onClick = onClick,
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            shapes = ExpressiveDefaults.buttonShapesFor(ButtonDefaults.MinHeight),
        ) {
            AnimatedContent(
                targetState = label,
                transitionSpec = {
                    (fadeIn(motion.fastEffectsSpec()) + slideInVertically(motion.fastSpatialSpec()) { it / 3 }).togetherWith(
                        fadeOut(motion.fastEffectsSpec()) + slideOutVertically(motion.fastSpatialSpec()) { -it / 3 },
                    )
                },
                label = "readOnlyAction",
            ) { text ->
                Text(text)
            }
        }
    }
}

@Composable
internal fun RestrictionBar(
    text: String,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceContainer,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 12.dp),
        )
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun WriteBarContext(
    title: String,
    body: String,
    onClear: () -> Unit,
    leading: (@Composable () -> Unit)? = null,
    clearDescription: String = stringResource(R.string.dialog_cancel),
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 8.dp, end = 0.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        leading?.invoke()
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (body.isNotBlank()) {
                Text(
                    text = body,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        IconButton(
            onClick = onClear,
            modifier = Modifier.size(IconButtonDefaults.smallContainerSize()),
            shapes = ExpressiveDefaults.iconButtonShapes(),
        ) {
            Icon(
                imageVector = Icons.Outlined.Close,
                contentDescription = clearDescription,
                modifier = Modifier.size(IconButtonDefaults.smallIconSize),
            )
        }
    }
}

@Preview(showBackground = true, name = "Idle light")
@Preview(
    showBackground = true,
    uiMode = Configuration.UI_MODE_NIGHT_YES,
    name = "Idle dark",
)
@Composable
private fun DialogWriteBarIdlePreview() {
    MonogramTheme(dynamicColor = false) {
        DialogWriteBar(
            composer = TextFieldValue(""),
            onComposerChange = {},
            sending = false,
            canSendPlain = true,
            canSendPhotos = true,
            isChannel = false,
            editing = false,
            editingBody = "",
            replyBody = null,
            pendingAttach = emptyList(),
            hasFailed = false,
            onSend = {},
            onRetryFailed = {},
            onCancelEdit = {},
            onClearReply = {},
            onClearAttach = {},
        )
    }
}

@Preview(showBackground = true, name = "Ready + reply")
@Composable
private fun DialogWriteBarReadyPreview() {
    MonogramTheme(dynamicColor = false) {
        DialogWriteBar(
            composer = TextFieldValue("Hello there"),
            onComposerChange = {},
            sending = false,
            canSendPlain = true,
            canSendPhotos = true,
            isChannel = false,
            editing = false,
            editingBody = "",
            replyBody = "Previous message that is being quoted",
            pendingAttach = emptyList(),
            hasFailed = true,
            onSend = {},
            onRetryFailed = {},
            onCancelEdit = {},
            onClearReply = {},
            onClearAttach = {},
        )
    }
}

@Preview(showBackground = true, name = "Multi-link preview")
@Composable
private fun DialogWriteBarLinkPreviewPreview() {
    MonogramTheme(dynamicColor = false) {
        DialogWriteBar(
            composer = TextFieldValue("https://example.com https://x.com/a"),
            onComposerChange = {},
            sending = false,
            canSendPlain = true,
            canSendPhotos = true,
            isChannel = false,
            editing = false,
            editingBody = "",
            replyBody = null,
            pendingAttach = emptyList(),
            hasFailed = false,
            onSend = {},
            onRetryFailed = {},
            onCancelEdit = {},
            onClearReply = {},
            onClearAttach = {},
            linkPreview = WebpagePreview(
                url = "https://example.com",
                title = "Example",
                siteName = "example.com",
                description = "Sample page",
            ),
            linkPreviewUrls = listOf("https://example.com", "https://x.com/a"),
            linkPreviewChoice = "https://example.com",
        )
    }
}

/** A sideways drag on the writebar must not start the chat-back swipe. */
internal fun Modifier.blockWriteBarChatSwipe(): Modifier = pointerInput(Unit) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        val slop = viewConfiguration.touchSlop
        var horizontal = false
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            val change = event.changes.firstOrNull { it.id == down.id } ?: break
            if (!horizontal) {
                val delta = change.position - down.position
                if (abs(delta.y) > slop && abs(delta.y) >= abs(delta.x)) break
                if (abs(delta.x) <= slop) {
                    if (!change.pressed) break
                    continue
                }
                horizontal = true
            }
            change.consume()
            if (!change.pressed) break
        }
    }
}

/** A tap on the field closes the open panel. A sideways drag does not close the chat. */
private fun Modifier.closePanelOnTap(
    enabled: Boolean,
    onTap: () -> Unit,
): Modifier {
    if (!enabled) return this
    return pointerInput(Unit) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            val slop = viewConfiguration.touchSlop
            var moved = false
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Final)
                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                val delta = change.position - down.position
                if (abs(delta.x) > slop || abs(delta.y) > slop) moved = true
                if (!change.pressed) {
                    if (!moved) onTap()
                    break
                }
            }
        }
    }
}

@Composable
private fun composerSlotDescription(action: ComposerSlotAction): String = when (action) {
    ComposerSlotAction.None -> ""
    ComposerSlotAction.Emoji -> stringResource(R.string.dialog_panel_emoji)
    ComposerSlotAction.Stickers -> stringResource(R.string.dialog_panel_stickers)
    ComposerSlotAction.Gifs -> stringResource(R.string.dialog_saved_gifs)
    ComposerSlotAction.Attach -> stringResource(R.string.dialog_attach)
    ComposerSlotAction.Photos -> stringResource(R.string.dialog_attach_gallery)
    ComposerSlotAction.File -> stringResource(R.string.dialog_attach_file)
    ComposerSlotAction.Location -> stringResource(R.string.dialog_location_action)
}

@Preview(showBackground = true, name = "Readonly channel")
@Composable
private fun DialogWriteBarRestrictedPreview() {
    MonogramTheme(dynamicColor = false) {
        DialogWriteBar(
            composer = TextFieldValue(""),
            onComposerChange = {},
            sending = false,
            canSendPlain = false,
            canSendPhotos = false,
            isChannel = true,
            editing = false,
            editingBody = "",
            replyBody = null,
            pendingAttach = emptyList(),
            hasFailed = false,
            onSend = {},
            onRetryFailed = {},
            onCancelEdit = {},
            onClearReply = {},
            onClearAttach = {},
        )
    }
}

@Composable
private fun ComposerFormattingActions(
    markdownAvailable: Boolean,
    draftHasMarkdown: Boolean,
    draftFormatting: Boolean,
    onDraftFormatting: (Boolean) -> Unit,
) {
    AnimatedVisibility(
        visible = markdownAvailable && (draftHasMarkdown || draftFormatting),
        enter = fadeIn(MaterialTheme.motionScheme.fastEffectsSpec()) + expandVertically(
            MaterialTheme.motionScheme.fastSpatialSpec(),
        ),
        exit = fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()) + shrinkVertically(
            MaterialTheme.motionScheme.fastSpatialSpec(),
        ),
    ) {
        FilterChip(
            selected = draftFormatting,
            onClick = { onDraftFormatting(!draftFormatting) },
            label = { Text(stringResource(R.string.dialog_send_formatted)) },
        )
    }
}

@Composable
private fun ComposerSendPreview(
    preview: StyledText?,
    enabled: Boolean,
) {
    var displayed by remember { mutableStateOf<StyledText?>(null) }
    LaunchedEffect(preview, enabled) {
        if (!enabled) {
            displayed = null
        } else if (preview != null) {
            displayed = preview
        }
    }
    val current = displayed?.takeIf { enabled && it.text.isNotEmpty() } ?: return
    RichMessageContent(
        text = current.text,
        entities = current.entities,
        contentColor = MaterialTheme.colorScheme.onSurface,
        linkColor = MaterialTheme.colorScheme.primary,
        revealSpoilers = true,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 120.dp)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 8.dp),
    )
}
