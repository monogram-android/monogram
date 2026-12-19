package org.monogram.feature.dialog.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.AutoFixHigh
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Spellcheck
import androidx.compose.material.icons.outlined.CommentsDisabled
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Translate
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.arkivanov.decompose.extensions.compose.subscribeAsState
import kotlinx.coroutines.launch
import org.monogram.core.common.telegram.TelegramError
import org.monogram.core.models.AiTextTone
import org.monogram.core.models.Poll
import org.monogram.core.models.TextToolText
import org.monogram.core.models.poll
import org.monogram.core.ui.components.LanguagePickerSheet
import org.monogram.core.ui.components.languageDisplayName
import org.monogram.core.ui.loading.MonogramLoading
import org.monogram.core.ui.loading.MonogramLoadingInlineSize
import org.monogram.feature.dialog.AiComposerState
import org.monogram.feature.dialog.AiTextTab
import org.monogram.feature.dialog.DialogComponent
import org.monogram.feature.dialog.DialogStore
import org.monogram.feature.dialog.DialogTextToolsState
import org.monogram.feature.dialog.PollTranslation
import org.monogram.feature.dialog.R
import org.monogram.feature.dialog.TextToolsAction

@Composable
internal fun DialogTranslationMenu(
    state: DialogTextToolsState,
    onAction: (TextToolsAction) -> Unit,
) {
    val availability = state.availability
    val visible = state.hasChatTranslationRequestContext &&
        (availability?.chatTranslation == true || state.availabilityError != null)
    val peerDisabled = availability?.peerTranslationsDisabled == true
    if (!state.customProvider && (!state.chatAllowed || availability?.peerLookupError != null) &&
        state.availabilityError == null && state.peerError == null
    ) return
    val canTranslate = state.showChatTranslation && state.chatAllowed && !state.peerSaving
    var choosingLanguage by rememberSaveable { mutableStateOf(false) }

    AnimatedVisibility(
        visible = visible && !(peerDisabled && state.customProvider && state.availabilityError == null),
        enter = expandVertically() + fadeIn(),
        exit = shrinkVertically() + fadeOut(),
    ) {
        TranslationBarActions(state, canTranslate, onAction) { choosingLanguage = true }
    }
    if (choosingLanguage && visible && canTranslate) {
        LanguagePicker(state.targetLanguage, onSelect = {
            choosingLanguage = false
            if (it != state.targetLanguage) onAction(TextToolsAction.Language(it))
        }, onDismiss = { choosingLanguage = false })
    }
}

@Composable
private fun TranslationBarActions(
    state: DialogTextToolsState,
    canTranslate: Boolean,
    onAction: (TextToolsAction) -> Unit,
    chooseLanguage: () -> Unit,
) {
    val availability = state.availability
    val peerDisabled = availability?.peerTranslationsDisabled == true
    val translating = state.chatEnabled
    var expanded by remember { mutableStateOf(false) }
    val scheme = MaterialTheme.colorScheme
    val container by animateColorAsState(if (translating) scheme.secondaryContainer else scheme.surfaceContainerHigh)
    val content by animateColorAsState(if (translating) scheme.onSecondaryContainer else scheme.onSurfaceVariant)
    val loading = state.chatLoading || state.peerSaving
    val language = languageDisplayName(state.targetLanguage)
    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
        shape = RoundedCornerShape(20.dp),
        color = container,
        contentColor = content,
    ) {
        Row(
            Modifier.fillMaxWidth()
                .toggleable(translating, enabled = translating || canTranslate, role = Role.Switch) {
                    onAction(TextToolsAction.ChatEnabled(it))
                }
                .heightIn(min = 48.dp)
                .padding(start = 12.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            AnimatedContent(
                targetState = loading,
                modifier = Modifier.size(18.dp),
                transitionSpec = { fadeIn() togetherWith fadeOut() },
                contentAlignment = Alignment.Center,
                label = "translation progress",
            ) {
                if (it) CircularProgressIndicator(Modifier.size(16.dp), color = content, strokeWidth = 2.dp)
                else Icon(Icons.Outlined.Translate, contentDescription = null, modifier = Modifier.size(18.dp))
            }
            Text(
                text = when {
                    loading -> stringResource(R.string.dialog_tools_translating)
                    translating -> stringResource(R.string.dialog_tools_translated_language, language)
                    canTranslate -> stringResource(R.string.dialog_tools_target_language, language)
                    else -> stringResource(R.string.dialog_tools_translate_chat)
                },
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                IconButton(onClick = { expanded = true }, modifier = Modifier.size(32.dp)) {
                    Icon(Icons.Outlined.MoreVert, stringResource(R.string.dialog_tools_settings), Modifier.size(20.dp))
                }
                DropdownMenu(
                    expanded = expanded,
                    onDismissRequest = { expanded = false },
                    shape = RoundedCornerShape(20.dp),
                    containerColor = scheme.surfaceContainerHigh,
                ) {
                    if (!peerDisabled) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.dialog_tools_translation_language)) },
                            leadingIcon = { Icon(Icons.Outlined.Language, null, Modifier.size(20.dp)) },
                            trailingIcon = {
                                Text(language, Modifier.widthIn(max = 88.dp), color = scheme.onSurfaceVariant,
                                    style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            },
                            enabled = canTranslate,
                            onClick = {
                                expanded = false
                                chooseLanguage()
                            },
                        )
                    }
                    if (availability?.chatTranslation == true && !state.customProvider) {
                        DropdownMenuItem(
                            text = {
                                Text(stringResource(if (peerDisabled) R.string.dialog_tools_peer_enable else R.string.dialog_tools_peer_disabled))
                            },
                            leadingIcon = {
                                Icon(if (peerDisabled) Icons.Outlined.Translate else Icons.Outlined.CommentsDisabled, null, Modifier.size(20.dp))
                            },
                            enabled = !state.peerSaving,
                            onClick = {
                                expanded = false
                                onAction(TextToolsAction.PeerDisabled(!peerDisabled))
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun DialogTextToolsPages(
    component: DialogComponent,
    state: DialogStore.State,
    composer: MutableState<TextFieldValue>,
    inEditor: Boolean = false,
    onApplyEditor: ((AiComposerState, TextToolText) -> Unit)? = null,
) {
    val editorSlot by component.editorSlot.subscribeAsState()
    if ((editorSlot.child != null) != inEditor) return
    val tools = state.textTools
    val motion = MaterialTheme.motionScheme
    val slot by component.textToolsSlot.subscribeAsState()
    tools.messageResult?.takeIf { !inEditor && slot.child == null }?.let { result ->
        TextToolsPage(
            title = stringResource(if (result.summary) R.string.dialog_tools_summary_result else R.string.dialog_tools_translate),
            onBack = { component.onTextTools(TextToolsAction.CloseResult) },
        ) {
            Column(
                Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                LanguageButton(tools.targetLanguage) {
                    component.onTextTools(
                        TextToolsAction.Language(
                            it,
                        ),
                    )
                }
                Text(
                    stringResource(if (result.summary) R.string.dialog_tools_summary_scope else R.string.dialog_tools_translation_scope),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (result.summary && !tools.customProvider) {
                    LaunchedEffect(result.source.id.id) { component.onTextTools(TextToolsAction.LoadTones) }
                    if (tools.tones.isNotEmpty()) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            tools.tones.take(6).forEach { tone ->
                                FilterChip(
                                    selected = result.tone == tone.key,
                                    onClick = {
                                        component.onTextTools(
                                            TextToolsAction.SummaryTone(
                                                tone.key,
                                            ),
                                        )
                                    },
                                    label = { Text(tone.title) },
                                )
                            }
                        }
                    }
                }
                var showOriginal by rememberSaveable(
                    result.source.id.id,
                    result.summary,
                ) { mutableStateOf(false) }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = !showOriginal,
                        onClick = { showOriginal = false },
                        label = {
                            Text(stringResource(if (result.summary) R.string.dialog_tools_summary_result else R.string.dialog_tools_result))
                        },
                    )
                    FilterChip(selected = showOriginal, onClick = { showOriginal = true }, label = {
                        Text(stringResource(R.string.dialog_tools_original))
                    })
                }
                AnimatedContent(
                    targetState = showOriginal,
                    transitionSpec = {
                        fadeIn(motion.fastEffectsSpec()) togetherWith fadeOut(motion.fastEffectsSpec())
                    },
                    label = "text-tool-result",
                ) { original ->
                    SelectionContainer {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            if (original) {
                                result.source.poll?.let { ToolPollText(originalPollTranslation(it)) }
                                    ?: ToolRichText(
                                        TextToolText(
                                            result.source.text.orEmpty(),
                                            result.source.entities,
                                        ),
                                    )
                            } else {
                                result.result?.let { ToolRichText(it) }
                                result.poll?.let { ToolPollText(it) }
                            }
                        }
                    }
                }
                if (result.loading) {
                    ToolProgress { component.onTextTools(TextToolsAction.CancelRequest) }
                }
                result.error?.let {
                    TextToolsError(it, { component.onTextTools(TextToolsAction.Retry) })
                }
                if (!showOriginal && !result.loading) {
                    val text = result.result?.text ?: result.poll?.let { poll ->
                        (listOf(poll.question) + poll.answers + listOfNotNull(poll.solution)).joinToString(
                            "\n",
                        ) { it.text }
                    }
                    text?.let { ToolResultActions(it) }
                    if (text == null && result.error == null) {
                        TextButton(onClick = { component.onTextTools(TextToolsAction.Retry) }) {
                            Text(stringResource(R.string.dialog_tools_generate))
                        }
                    }
                }
            }
        }
    }
    slot.child?.let { child ->
        val configuration = child.configuration
        LaunchedEffect(configuration, tools.composer, tools.customProvider) {
            if (configuration == DialogComponent.TextToolsScreen.Settings || configuration == DialogComponent.TextToolsScreen.TonesFromSettings || (configuration == DialogComponent.TextToolsScreen.Composer && tools.composer == null) || (configuration == DialogComponent.TextToolsScreen.Tones && tools.customProvider)) {
                component.backTextToolsScreen()
            }
        }
        if (configuration == DialogComponent.TextToolsScreen.Settings || configuration == DialogComponent.TextToolsScreen.TonesFromSettings) {
            return
        }
        CompositionLocalProvider(LocalDialogMedia provides component.mediaRepository) {
            val managing = configuration == DialogComponent.TextToolsScreen.Tones
            AiWritingSheet(
                managing = managing,
                onBack = component::backTextToolsScreen,
            ) {
                if (managing) {
                    TextTonesPage(component, tools)
                } else {
                    AiComposerPage(component, tools, composer, onApplyEditor)
                }
            }
        }
    }
}

@Composable
@OptIn(ExperimentalMaterial3Api::class)
private fun AiWritingSheet(
    managing: Boolean,
    onBack: () -> Unit,
    content: @Composable () -> Unit,
) {
    val sheetState = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
    )
    val scope = rememberCoroutineScope()
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(Unit) { keyboard?.hide() }
    ModalBottomSheet(
        onDismissRequest = {
            onBack()
            if (managing) scope.launch { sheetState.show() }
        },
        sheetState = sheetState,
        sheetMaxWidth = 640.dp,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        tonalElevation = 0.dp,
    ) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth().heightIn(max = maxHeight * 0.82f)) {
                Row(
                    modifier = Modifier.widthIn(max = 600.dp).fillMaxWidth()
                        .align(Alignment.CenterHorizontally).padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (managing) {
                        IconButton(onClick = onBack) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.dialog_back))
                        }
                    }
                    Text(
                        stringResource(if (managing) R.string.dialog_tools_manage_tones else R.string.dialog_tools_ai),
                        style = MaterialTheme.typography.titleLarge,
                        modifier = Modifier.weight(1f),
                    )
                    if (!managing) {
                        IconButton(onClick = {
                            scope.launch {
                                sheetState.hide()
                                if (!sheetState.isVisible) onBack()
                            }
                        }) {
                            Icon(Icons.Outlined.Close, stringResource(org.monogram.core.ui.R.string.media_preview_close))
                        }
                    }
                }
                content()
            }
        }
    }
}

@Composable
private fun TextToolsPage(
    title: String,
    onBack: () -> Unit,
    content: @Composable () -> Unit,
) {
    BackHandler(onBack = onBack)
    val motion = MaterialTheme.motionScheme
    val visible = remember { MutableTransitionState(false).apply { targetState = true } }
    Dialog(
        onDismissRequest = onBack,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        AnimatedVisibility(
            visibleState = visible,
            enter = fadeIn(motion.fastEffectsSpec()),
            exit = fadeOut(motion.fastEffectsSpec()),
        ) {
            Surface(
                modifier = Modifier.fillMaxSize(),
                color = MaterialTheme.colorScheme.surface,
            ) {
                Column(
                    Modifier
                        .fillMaxSize()
                        .safeDrawingPadding()
                        .imePadding(),
                ) {
                    TopAppBar(
                        title = { Text(title) },
                        navigationIcon = {
                            IconButton(onClick = onBack) {
                                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.dialog_cancel))
                            }
                        },
                    )
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                        Box(
                            Modifier
                                .fillMaxSize()
                                .fillMaxSize(),
                        ) { content() }
                    }
                }
            }
        }
    }
}

@Composable
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
private fun AiComposerPage(
    component: DialogComponent,
    tools: DialogTextToolsState,
    field: MutableState<TextFieldValue>,
    onApplyEditor: ((AiComposerState, TextToolText) -> Unit)?,
) {
    val composer = tools.composer ?: return
    val tab = composer.tab
    val tone = composer.tone
    val emojify = composer.emojify

    fun options(
        nextTab: AiTextTab = tab,
        nextTone: String? = tone,
        nextEmoji: Boolean = emojify,
    ) {
        component.onTextTools(TextToolsAction.ComposerOptions(nextTab, nextTone, nextEmoji))
    }
    LaunchedEffect(tools.tonesLoaded, tools.tones, tone) {
        if (tools.tonesLoaded && tools.tones.none { it.key == tone }) {
            component.onTextTools(
                TextToolsAction.ComposerOptions(tab, tools.tones.firstOrNull()?.key, emojify),
            )
        }
    }
    Column(Modifier.fillMaxWidth()) {
      Column(
        Modifier
            .weight(1f, fill = false)
            .widthIn(max = 600.dp)
            .fillMaxWidth()
            .align(Alignment.CenterHorizontally)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
      ) {
        if (!tools.providerConfigured) {
            TextToolsProviderHint()
        }
        Row(
            Modifier.fillMaxWidth().selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            AiTextTab.entries.forEach { item ->
                val selected = tab == item
                val (icon, label) = when (item) {
                    AiTextTab.Translate -> Icons.Outlined.Translate to R.string.dialog_tools_translate
                    AiTextTab.Style -> Icons.Outlined.AutoFixHigh to R.string.dialog_tools_style
                    AiTextTab.Proofread -> Icons.Outlined.Spellcheck to R.string.dialog_tools_proofread
                }
                val container by androidx.compose.animation.animateColorAsState(
                    if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                    label = "aiModeContainer",
                )
                Surface(
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(18.dp),
                    color = container,
                    contentColor = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                ) {
                    Column(
                        Modifier.fillMaxWidth()
                            .selectable(selected, role = Role.Tab) { options(nextTab = item) }
                            .padding(horizontal = 4.dp, vertical = 8.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp))
                        Text(
                            stringResource(label),
                            style = MaterialTheme.typography.labelLarge,
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                        )
                    }
                }
            }
        }
        if (tab == AiTextTab.Translate) {
            LanguageButton(tools.targetLanguage) {
                component.onTextTools(TextToolsAction.Language(it))
            }
        }
        if (tab == AiTextTab.Style) {
            if (tools.customProvider) {
                OutlinedTextField(
                    value = tone.orEmpty(),
                    onValueChange = { options(nextTone = it.take(1024).takeIf(String::isNotBlank)) },
                    label = { Text(stringResource(R.string.dialog_tools_tone_prompt)) },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 2,
                )
            } else {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(stringResource(R.string.dialog_tools_style), style = MaterialTheme.typography.titleSmall)
                    TextButton(onClick = component::openTextToolsTones) {
                        Text(stringResource(R.string.dialog_tools_manage_tones))
                    }
                }
            }
            if (tools.tonesLoading) CircularProgressIndicator()
            if (tools.tones.isNotEmpty()) {
                val initialTone = tools.tones.indexOfFirst { it.key == tone }.coerceAtLeast(0)
                LazyRow(
                    modifier = Modifier.fillMaxWidth().selectableGroup(),
                    state = rememberLazyListState(initialFirstVisibleItemIndex = initialTone),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(tools.tones, key = AiTextTone::key) { item ->
                        val selected = tone == item.key
                        val container by androidx.compose.animation.animateColorAsState(
                            if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHighest,
                            label = "toneContainer",
                        )
                        Surface(
                            shape = RoundedCornerShape(18.dp),
                            color = container,
                            contentColor = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                        ) {
                            Column(
                                Modifier.widthIn(min = 64.dp)
                                    .selectable(selected, role = Role.RadioButton) { options(nextTone = item.key) }
                                    .padding(horizontal = 10.dp, vertical = 9.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                item.iconContent(animate = selected)?.invoke()
                                Text(item.title, style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }
                }
            } else if (tools.tonesLoaded) {
                Text(stringResource(R.string.dialog_tools_no_tones))
            }
            tools.toneError?.let {
                TextToolsError(it, { component.onTextTools(TextToolsAction.LoadTones) })
            }
        }
        Row(
            Modifier.fillMaxWidth().heightIn(min = 32.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                stringResource(if (composer.start == 0 && composer.end == composer.original.text.length) R.string.dialog_tools_original else R.string.dialog_editor_selection),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (tab == AiTextTab.Style) {
                Row(
                    Modifier.heightIn(min = 48.dp)
                        .toggleable(emojify, role = Role.Checkbox) { options(nextEmoji = it) },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Checkbox(checked = emojify, onCheckedChange = null)
                    Text(stringResource(R.string.dialog_tools_emoji), style = MaterialTheme.typography.labelLarge)
                }
            }
        }
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLowest,
        ) {
            SelectionContainer(Modifier.padding(16.dp)) { ToolRichText(composer.input) }
        }
        if (composer.stale) {
            Text(
                stringResource(R.string.dialog_tools_draft_changed),
                color = MaterialTheme.colorScheme.error,
            )
        }
        if (composer.loading) ToolProgress { component.onTextTools(TextToolsAction.CancelRequest) }
        composer.error?.let { TextToolsError(it, { component.onTextTools(TextToolsAction.Retry) }) }
        AnimatedContent(targetState = composer.result, label = "aiResult") { result ->
          result?.let { generated ->
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(24.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            stringResource(R.string.dialog_tools_result),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        ToolResultActions(generated.result.text)
                    }
                    SelectionContainer { ToolRichText(generated.result) }
                    generated.diff?.let { diff ->
                        var showDiff by rememberSaveable { mutableStateOf(false) }
                        TextButton(onClick = { showDiff = !showDiff }) {
                            Text(stringResource(R.string.dialog_tools_changes))
                        }
                        if (showDiff) ToolDiffText(diff)
                    }
                }
            }
          }
        }
      }
      Row(
          modifier = Modifier.widthIn(max = 600.dp).fillMaxWidth().align(Alignment.CenterHorizontally).padding(horizontal = 16.dp, vertical = 8.dp),
          horizontalArrangement = Arrangement.spacedBy(12.dp),
          verticalAlignment = Alignment.CenterVertically,
      ) {
          val generated = composer.result
          if (generated == null) {
              Button(
                  modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                  shape = RoundedCornerShape(28.dp),
                  onClick = { component.onTextTools(TextToolsAction.Compose(tab, tone, emojify && tab == AiTextTab.Style)) },
                  enabled = tools.providerConfigured && !composer.loading && !composer.stale && (tab != AiTextTab.Style || tone != null || emojify),
              ) {
                  if (composer.loading) LoadingIndicator(modifier = Modifier.size(24.dp))
                  else Text(stringResource(R.string.dialog_tools_generate))
              }
          } else {
              FilledTonalButton(
                  onClick = { component.onTextTools(TextToolsAction.Compose(tab, tone, emojify && tab == AiTextTab.Style)) },
                  enabled = tools.providerConfigured && !composer.loading && !composer.stale,
                  modifier = Modifier.weight(1f).heightIn(min = 56.dp),
              ) {
                  Text(stringResource(R.string.dialog_tools_regenerate))
              }
              Button(
                  onClick = {
                      if (onApplyEditor != null) {
                          onApplyEditor(composer, generated.result)
                      } else {
                          val old = field.value
                          val end = composer.start + generated.result.text.length
                          component.onTextTools(TextToolsAction.Apply)
                          if (component.state.value.textTools.composer == null) {
                              val draft = component.state.value.draft
                              field.value = old.copy(
                                  text = draft,
                                  selection = if (composer.start == 0 && composer.end == composer.original.text.length) TextRange(draft.length) else TextRange(composer.start, end),
                                  composition = null,
                              )
                          }
                      }
                  },
                  enabled = !composer.loading && !composer.stale,
                  modifier = Modifier.weight(1f).heightIn(min = 56.dp),
                  shape = RoundedCornerShape(28.dp),
              ) {
                  Text(stringResource(R.string.dialog_tools_replace_draft))
              }
          }
      }
    }
}

@Composable
private fun TextTonesPage(
    component: DialogComponent,
    tools: DialogTextToolsState,
) {
    var edit by remember { mutableStateOf<AiTextTone?>(null) }
    var creating by rememberSaveable { mutableStateOf(false) }
    var resolve by rememberSaveable { mutableStateOf("") }
    var deleting by remember { mutableStateOf<AiTextTone?>(null) }
    val context = LocalContext.current
    Column(Modifier.fillMaxWidth()) {
      Column(
        Modifier.weight(1f, fill = false).widthIn(max = 600.dp).fillMaxWidth().align(Alignment.CenterHorizontally)
            .verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
      ) {
        Text(
            stringResource(R.string.dialog_tools_styles_hint),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (tools.tonesLoading || tools.toneBusy) CircularProgressIndicator()
        tools.toneError?.let {
            TextToolsError(it, { component.onTextTools(TextToolsAction.LoadTones) })
        }
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        tools.tones.forEachIndexed { index, tone ->
            val active = tools.composer?.tone == tone.key
            val cardShape = RoundedCornerShape(
                topStart = if (index == 0) 20.dp else 4.dp,
                topEnd = if (index == 0) 20.dp else 4.dp,
                bottomStart = if (index == tools.tones.lastIndex) 20.dp else 4.dp,
                bottomEnd = if (index == tools.tones.lastIndex) 20.dp else 4.dp,
            )
            Surface(
                modifier = Modifier.clickable(enabled = tools.composer != null) {
                    val composer = tools.composer ?: return@clickable
                    component.onTextTools(
                        TextToolsAction.ComposerOptions(AiTextTab.Style, tone.key, composer.emojify),
                    )
                    component.backTextToolsScreen()
                },
                color = if (active) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainer,
                shape = cardShape,
            ) {
              Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    val icon = tone.iconContent(animate = false)
                    Box(Modifier.size(32.dp), contentAlignment = Alignment.Center) {
                        if (icon != null) {
                            icon()
                        } else {
                            Surface(shape = CircleShape, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                                Box(Modifier.size(32.dp), contentAlignment = Alignment.Center) {
                                    Text(tone.title.take(1), style = MaterialTheme.typography.labelLarge)
                                }
                            }
                        }
                    }
                    Text(tone.title, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                    if (active) Icon(Icons.Outlined.Check, contentDescription = null, tint = MaterialTheme.colorScheme.onPrimaryContainer)
                }
            if (!tone.key.startsWith("default:")) {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (tone.creator) {
                        TextButton(onClick = {
                            edit = tone
                        }) { Text(stringResource(R.string.dialog_edit)) }
                    }
                    TextButton(
                        onClick = {
                            component.onTextTools(TextToolsAction.ToneExample(tone.key))
                        },
                        enabled = !tools.toneBusy,
                    ) { Text(stringResource(R.string.dialog_tools_example)) }
                    TextButton(onClick = {
                        context.startActivity(
                            android.content.Intent.createChooser(
                                android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                                    type = "text/plain"
                                    putExtra(
                                        android.content.Intent.EXTRA_TEXT,
                                        "https://t.me/addstyle/${tone.key}",
                                    )
                                },
                                null,
                            ),
                        )
                    }) { Text(stringResource(R.string.dialog_instant_view_share)) }
                    TextButton(onClick = {
                        if (tone.creator) {
                            deleting = tone
                        } else {
                            component.onTextTools(
                                TextToolsAction.SaveTone(
                                    tone.key,
                                    true,
                                ),
                            )
                        }
                    }, enabled = !tools.toneBusy) {
                        Text(
                            stringResource(if (tone.creator) R.string.dialog_delete else R.string.dialog_tools_remove_tone),
                        )
                    }
                }
            }
              }
            }
        }
        }
        if (tools.tonesLoaded && tools.tones.isEmpty()) Text(stringResource(R.string.dialog_tools_no_tones))
        Surface(shape = RoundedCornerShape(24.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.dialog_tools_import_style), style = MaterialTheme.typography.titleMedium)
                OutlinedTextField(
                    value = resolve,
                    onValueChange = { resolve = it },
                    singleLine = true,
                    label = { Text(stringResource(R.string.dialog_tools_tone_link)) },
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth(),
                )
                FilledTonalButton(
                    onClick = { component.onTextTools(TextToolsAction.ResolveTone(resolve)) },
                    enabled = resolve.isNotBlank() && !tools.toneBusy,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(R.string.dialog_tools_preview_tone)) }
            }
        }
        tools.resolvedTone?.let { tone ->
            ToneLabel(tone)
            tone.prompt?.let { Text(it) }
            Row {
                TextButton(
                    onClick = {
                        component.onTextTools(TextToolsAction.ToneExample(tone.key))
                    },
                    enabled = !tools.toneBusy,
                ) { Text(stringResource(R.string.dialog_tools_example)) }
                if (tools.tones.none {
                        it.key == tone.key
                    }) {
                    TextButton(
                        onClick = {
                            component.onTextTools(TextToolsAction.SaveTone(tone.key))
                        },
                        enabled = !tools.toneBusy,
                    ) { Text(stringResource(R.string.dialog_tools_save_tone)) }
                }
            }
        }
        tools.toneExample?.let { ToolRichText(it) }
      }
      Button(
          onClick = { creating = true },
          modifier = Modifier.widthIn(max = 600.dp).fillMaxWidth().align(Alignment.CenterHorizontally).padding(horizontal = 16.dp, vertical = 8.dp).heightIn(min = 56.dp),
          shape = RoundedCornerShape(28.dp),
      ) { Text(stringResource(R.string.dialog_tools_create_tone)) }
    }
    if (creating || edit != null) {
        ToneEditor(edit, tools, component) {
            creating = false
            edit = null
        }
    }
    deleting?.let { tone ->
        AlertDialog(
            onDismissRequest = {
                deleting = null
            },
            text = { Text(stringResource(R.string.dialog_tools_delete_tone_confirm, tone.title)) },
            confirmButton = {
                TextButton(onClick = {
                    component.onTextTools(TextToolsAction.DeleteTone(tone.key))
                    deleting = null
                }) { Text(stringResource(R.string.dialog_delete)) }
            },
            dismissButton = {
                TextButton(onClick = {
                    deleting = null
                }) { Text(stringResource(R.string.dialog_cancel)) }
            },
        )
    }
}

@Composable
private fun ToneEditor(
    tone: AiTextTone?,
    tools: DialogTextToolsState,
    component: DialogComponent,
    onDismiss: () -> Unit,
) {
    var title by rememberSaveable(tone?.key) { mutableStateOf(tone?.title.orEmpty()) }
    var prompt by rememberSaveable(tone?.key) { mutableStateOf(tone?.prompt.orEmpty()) }
    var author by rememberSaveable(tone?.key) { mutableStateOf(false) }
    var submitted by remember { mutableStateOf(false) }
    LaunchedEffect(tools.toneBusy, tools.toneError, submitted) {
        if (submitted && !tools.toneBusy && tools.toneError == null) onDismiss()
    }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier.widthIn(max = 560.dp).fillMaxWidth().padding(horizontal = 24.dp),
            shape = RoundedCornerShape(28.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = 640.dp).imePadding(),
            ) {
                Text(
                    stringResource(if (tone == null) R.string.dialog_tools_create_tone else R.string.dialog_edit),
                    style = MaterialTheme.typography.headlineSmall,
                    modifier = Modifier.padding(start = 24.dp, top = 24.dp, end = 24.dp, bottom = 16.dp),
                )
                Column(
                    modifier = Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())
                        .padding(horizontal = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    OutlinedTextField(
                        value = title,
                        onValueChange = { if (it.length <= 12) title = it },
                        label = { Text(stringResource(R.string.dialog_tools_tone_title)) },
                        supportingText = { Text("${title.length}/12") },
                        singleLine = true,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = prompt,
                        onValueChange = { if (it.length <= 1024) prompt = it },
                        label = { Text(stringResource(R.string.dialog_tools_tone_prompt)) },
                        supportingText = { Text("${prompt.length}/1024") },
                        minLines = 4,
                        maxLines = 8,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(stringResource(R.string.dialog_tools_display_author), style = MaterialTheme.typography.bodyLarge)
                            Switch(checked = author, onCheckedChange = { author = it })
                        }
                    }
                    tools.toneError?.let { TextToolsError(it, null) }
                    if (tools.toneBusy) CircularProgressIndicator()
                }
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = onDismiss) { Text(stringResource(R.string.dialog_cancel)) }
                    Button(
                        onClick = {
                            component.onTextTools(
                                TextToolsAction.WriteTone(
                                    tone?.key,
                                    title,
                                    prompt,
                                    tone?.emojiId ?: 0,
                                    author,
                                ),
                            )
                            submitted = true
                        },
                        enabled = !tools.toneBusy && title.isNotBlank() && prompt.isNotBlank(),
                        shape = RoundedCornerShape(24.dp),
                    ) { Text(stringResource(R.string.dialog_tools_save_tone)) }
                }
            }
        }
    }
}

@Composable
private fun ToneLabel(tone: AiTextTone) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        tone.iconContent()?.invoke()
        Text(tone.title)
    }
}

private fun AiTextTone.iconContent(animate: Boolean? = null): (@Composable () -> Unit)? {
    val fallback = when (key) {
        "default:formal" -> "🤝"
        "default:corp", "default:corporate" -> "💼"
        "default:zen" -> "🗿"
        "default:tribal" -> "🥁"
        "default:short" -> "🎯"
        "default:biblical" -> "📜"
        "default:viking" -> "🪓"
        "default:voice" -> "🎙️"
        else -> null
    }
    return when {
        emojiId != 0L -> ({ CustomEmojiGlyph(emojiId, fallback = fallback ?: "✨", size = 24.dp, animate = animate) })
        fallback != null -> ({ Text(fallback, style = MaterialTheme.typography.bodyMedium) })
        else -> null
    }
}

@Composable
internal fun ToolRichText(value: TextToolText) {
    MessageText(
        value.text,
        value.entities,
        MaterialTheme.colorScheme.onSurface,
        MaterialTheme.colorScheme.primary,
        revealSpoilers = true,
    )
}

@Composable
private fun ToolPollText(value: PollTranslation) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        ToolRichText(value.question)
        value.answers.forEach { answer ->
            ToolRichText(
                TextToolText(
                    "• ${answer.text}", answer.entities.map { it.copy(offset = it.offset + 2) }),
            )
        }
        value.solution?.let { ToolRichText(it) }
    }
}

private fun originalPollTranslation(poll: Poll): PollTranslation = PollTranslation(
    question = TextToolText(poll.question, emptyList()),
    answers = poll.answers.map { TextToolText(it.text, emptyList()) },
    solution = poll.solution.takeIf { it.isNotBlank() }?.let { TextToolText(it, emptyList()) },
)

/**
 * Proofread diffs arrive as `diff_insert`/`diff_delete`/`diff_replace` entities over the rewritten text;
 * `diff_replace` carries the replaced original in [org.monogram.core.models.TextEntity.oldText].
 */
@Composable
internal fun ToolDiffText(value: TextToolText) {
    val added = MaterialTheme.colorScheme.primary
    val removed = MaterialTheme.colorScheme.error
    val annotated = remember(value) {
        buildAnnotatedString {
            var cursor = 0
            value.entities.filter { it.kind.startsWith("diff_") }.sortedBy { it.offset }
                .forEach { entity ->
                    val start = entity.offset.coerceIn(cursor, value.text.length)
                    val end = (entity.offset + entity.length).coerceIn(start, value.text.length)
                    if (start > cursor) append(value.text.substring(cursor, start))
                    val span = value.text.substring(start, end)
                    when (entity.kind) {
                        "diff_delete" -> {
                            withStyle(
                                SpanStyle(
                                    color = removed,
                                    textDecoration = TextDecoration.LineThrough,
                                ),
                            ) { append(span) }
                        }

                        "diff_replace" -> {
                            entity.oldText?.takeIf { it.isNotBlank() }?.let { old ->
                                withStyle(
                                    SpanStyle(
                                        color = removed,
                                        textDecoration = TextDecoration.LineThrough,
                                    ),
                                ) { append(old) }
                            }
                            withStyle(SpanStyle(color = added)) { append(span) }
                        }

                        else -> {
                            withStyle(SpanStyle(color = added)) { append(span) }
                        }
                    }
                    cursor = end
                }
            if (cursor < value.text.length) append(value.text.substring(cursor))
        }
    }
    Text(annotated, style = MaterialTheme.typography.bodyMedium)
}

@Composable
private fun ToolProgress(onCancel: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        MonogramLoading(size = MonogramLoadingInlineSize, status = null)
        Text(
            text = stringResource(R.string.dialog_tools_working),
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium,
        )
        TextButton(onClick = onCancel) { Text(stringResource(R.string.dialog_cancel)) }
    }
}

@Composable
private fun ToolResultActions(text: String) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        IconButton(onClick = {
            scope.launch {
                clipboard.setClipEntry(ClipEntry(android.content.ClipData.newPlainText("", text)))
            }
        }, modifier = Modifier.size(32.dp)) { Icon(Icons.Outlined.ContentCopy, contentDescription = stringResource(R.string.dialog_copy), modifier = Modifier.size(18.dp)) }
        IconButton(onClick = {
            context.startActivity(
                android.content.Intent.createChooser(
                    android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(android.content.Intent.EXTRA_TEXT, text)
                    },
                    null,
                ),
            )
        }, modifier = Modifier.size(32.dp)) { Icon(Icons.Outlined.Share, contentDescription = stringResource(R.string.dialog_instant_view_share), modifier = Modifier.size(18.dp)) }
    }
}

@Composable
internal fun TextToolsProviderHint() {
    Text(
        stringResource(R.string.dialog_tools_provider_required),
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        color = MaterialTheme.colorScheme.error,
    )
}

@Composable
internal fun TextToolsError(
    error: TelegramError,
    retry: (() -> Unit)?,
) {
    DialogRequestNotice(listOf(DialogRequestFailure("text-tools", error, retry)))
}

@Composable
private fun PreferenceRow(
    label: String,
    checked: Boolean,
    enabled: Boolean = true,
    onChange: (Boolean) -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(
                min = 48.dp,
            )
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Switch,
                onValueChange = onChange,
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(label, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}

@Composable
private fun LanguageButton(
    code: String,
    onSelect: (String) -> Unit,
) {
    var picker by rememberSaveable { mutableStateOf(false) }
    TextButton(onClick = {
        picker = true
    }) { Text(stringResource(R.string.dialog_tools_target_language, languageDisplayName(code))) }
    if (picker) {
        LanguagePicker(code, {
            onSelect(it)
            picker = false
        }, { picker = false })
    }
}

@Composable
private fun LanguagePicker(
    selected: String,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    LanguagePickerSheet(
        title = stringResource(R.string.dialog_tools_languages),
        searchLabel = stringResource(R.string.dialog_tools_search_language),
        emptyLabel = stringResource(R.string.dialog_tools_no_languages),
        doneLabel = stringResource(R.string.dialog_select_done),
        clearSearchLabel = stringResource(R.string.dialog_search_clear),
        selected = selected,
        onSelect = onSelect,
        onDismiss = onDismiss,
    )
}
