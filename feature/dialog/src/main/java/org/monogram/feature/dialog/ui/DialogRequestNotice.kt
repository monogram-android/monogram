package org.monogram.feature.dialog.ui

import android.content.ClipData
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.monogram.core.common.telegram.TelegramError
import org.monogram.core.ui.components.toUiMessage
import org.monogram.feature.dialog.DialogTextToolsState
import org.monogram.feature.dialog.R
import org.monogram.feature.dialog.TextToolsAction
import java.time.Instant

internal data class DialogRequestFailure(
    val operation: String,
    val error: TelegramError,
    val retry: (() -> Unit)? = null,
)

internal val DialogTextToolsState.hasChatTranslationRequestContext: Boolean
    get() = providerConfigured && chatEnabledPreference &&
        (chatEnabled || hasChatTranslationContent || peerError != null)

internal fun chatTranslationFailures(
    state: DialogTextToolsState,
    chatBarVisible: Boolean,
    selectedError: TelegramError? = null,
    onAction: (TextToolsAction) -> Unit,
): List<DialogRequestFailure> = buildList {
    val chatTranslationRelevant = chatBarVisible && state.hasChatTranslationRequestContext
    if (selectedError != null || chatTranslationRelevant) {
        val availabilityError = selectedError ?: state.availabilityError
            ?: state.peerLookupDiagnostic?.takeUnless { state.customProvider }
            ?: state.availability?.peerLookupError?.takeUnless { state.customProvider }?.let { TelegramError.parse(it) }
            ?: state.premiumLookupError?.takeUnless { state.chatAllowed }
        availabilityError?.let {
            add(DialogRequestFailure("translation-availability", it) { onAction(TextToolsAction.RetryAvailability) })
        }
    }
    if (chatTranslationRelevant) {
        state.chatError?.takeIf { state.chatEnabled }?.let {
            add(DialogRequestFailure("translate-chat", it) { onAction(TextToolsAction.RetryChat) })
        }
        state.peerError?.let {
            val disable = state.availability?.peerTranslationsDisabled != true
            add(DialogRequestFailure("translation-setting", it) { onAction(TextToolsAction.PeerDisabled(disable)) })
        }
    }
}

@Composable
internal fun DialogRequestNotice(
    failures: List<DialogRequestFailure>,
    retrying: Boolean = false,
) {
    if (failures.isEmpty() && !retrying) return
    val scheme = MaterialTheme.colorScheme
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val messages = mutableListOf<String>()
    val retryActions = mutableListOf<DialogRequestFailure>()
    for (failure in failures) {
        key(failure.operation) {
            val error = failure.error
            val serverWait = error.retryAfterSeconds
                ?: error.argument.takeIf { error.kind == TelegramError.Kind.Flood }
                ?: 0
            var waitSeconds by remember(error) { mutableIntStateOf(serverWait) }
            LaunchedEffect(error) {
                while (waitSeconds > 0) {
                    delay(1_000)
                    waitSeconds--
                }
            }
            messages += if (error.premiumFlood) {
                stringResource(R.string.dialog_tools_premium_quota)
            } else {
                error.toUiMessage(waitSeconds)
            }
            if (failure.retry != null && waitSeconds <= 0 && !error.premiumFlood &&
                error.kind != TelegramError.Kind.FreshAuthorization && error.kind != TelegramError.Kind.Session
            ) {
                retryActions += failure
            }
        }
    }
    val readActions = retryActions.filterNot { it.operation == "translation-setting" }
    val actions = readActions.ifEmpty { retryActions }
    if (retrying) messages += stringResource(R.string.dialog_request_retrying)

    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
        shape = RoundedCornerShape(20.dp),
        color = if (failures.isEmpty()) scheme.surfaceContainerHigh else scheme.errorContainer,
        contentColor = if (failures.isEmpty()) scheme.onSurfaceVariant else scheme.onErrorContainer,
    ) {
        Row(
            Modifier.padding(start = 16.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                Modifier.weight(1f).padding(vertical = 12.dp).semantics { liveRegion = LiveRegionMode.Polite },
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                messages.distinct().forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
            }
            if (failures.isNotEmpty()) {
                IconButton(onClick = {
                    val details = failures.joinToString("\n", transform = DialogRequestFailure::diagnosticLine)
                    scope.launch { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("", details))) }
                }) {
                    Icon(Icons.Outlined.ContentCopy, stringResource(R.string.dialog_copy_error_details))
                }
            }
            if (!retrying && actions.isNotEmpty()) {
                IconButton(onClick = { actions.forEach { it.retry?.invoke() } }) {
                    Icon(Icons.Outlined.Refresh, stringResource(R.string.dialog_retry_load))
                }
            }
        }
    }
}

internal fun DialogRequestFailure.diagnosticLine(): String = buildString {
    append(operation).append(" kind=").append(error.kind)
    append(" code=").append(error.httpCode)
    error.diagnostic?.let {
        append(" stage=").append(it.stage.name.lowercase())
        append(" request=").append(it.operation)
        it.nativeStage?.let { stage -> append(" native_stage=").append(stage) }
        if (!error.isRpcError && !error.recognized) append(" code_source=fallback")
        append(" utc=").append(Instant.ofEpochMilli(it.occurredAtMillis))
    }
    val code = error.pattern?.takeIf { error.recognized && it.matches(Regex("[A-Za-z0-9_%]{1,80}")) }
        ?: error.type.takeIf { error.isRpcError && it in setOf("INTERNAL", "RPC_CALL_FAIL", "WORKER_BUSY_TOO_LONG_RETRY") }
    code?.let { append(" rpc=").append(it) }
    error.retryAfterSeconds?.let { append(" wait=").append(it).append('s') }
}
