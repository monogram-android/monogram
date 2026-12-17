@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package org.monogram.feature.settings.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Article
import androidx.compose.material.icons.automirrored.outlined.InsertDriveFile
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.BugReport
import androidx.compose.material.icons.outlined.CellTower
import androidx.compose.material.icons.outlined.DeleteSweep
import androidx.compose.material.icons.outlined.EmojiEmotions
import androidx.compose.material.icons.outlined.Gif
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.RestartAlt
import androidx.compose.material.icons.outlined.SignalCellularAlt
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material.icons.outlined.Videocam
import androidx.compose.material.icons.outlined.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import org.monogram.core.common.MediaCacheLimit
import org.monogram.core.common.Outcome
import org.monogram.core.models.PeerId
import org.monogram.core.models.peerAvatarCacheKey
import org.monogram.core.ui.AutoDownloadNetwork
import org.monogram.core.ui.AutoDownloadPreset
import org.monogram.core.ui.DownloadSettings
import org.monogram.core.ui.DownloadState
import org.monogram.core.ui.components.AppModalSheet
import org.monogram.core.ui.components.ItemPosition
import org.monogram.core.ui.components.PeerAvatar
import org.monogram.core.ui.components.SectionHeader
import org.monogram.core.ui.components.SettingsCard
import org.monogram.core.ui.components.SettingsCardRow
import org.monogram.core.ui.components.SettingsGroupCorner
import org.monogram.core.ui.components.SettingsTile
import org.monogram.core.ui.loading.MonogramLoading
import org.monogram.core.ui.loading.MonogramLoadingInlineSize
import org.monogram.core.ui.rememberCacheGeneration
import org.monogram.core.ui.rememberEnsuredFile
import org.monogram.core.ui.rememberStrippedPreview
import org.monogram.feature.settings.R
import org.monogram.feature.settings.SettingsStore
import org.monogram.feature.settings.selectableCacheKinds
import org.monogram.feature.settings.selectedCacheBytes
import org.monogram.feature.settings.storageKinds
import org.monogram.network.http.FileCache
import org.monogram.network.http.MediaPriority
import org.monogram.network.http.MediaRepository
import java.util.Locale

private val StorageRowTopShape = RoundedCornerShape(
    topStart = SettingsGroupCorner,
    topEnd = SettingsGroupCorner,
)
private val StorageRowMiddleShape = RoundedCornerShape(0.dp)
private val StorageRowBottomShape = RoundedCornerShape(
    bottomStart = SettingsGroupCorner,
    bottomEnd = SettingsGroupCorner,
)
private val StorageRowStandaloneShape = RoundedCornerShape(SettingsGroupCorner)

@Composable
private fun storageCategoryIcon(kind: String): ImageVector =
    when (kind) {
        FileCache.KIND_PHOTOS -> Icons.Outlined.Image
        FileCache.KIND_VIDEOS -> Icons.Outlined.Videocam
        FileCache.KIND_FILES -> Icons.AutoMirrored.Outlined.InsertDriveFile
        FileCache.KIND_STICKERS -> Icons.Outlined.EmojiEmotions
        FileCache.KIND_GIFS -> Icons.Outlined.Gif
        else -> Icons.Outlined.Storage
    }

@Composable
private fun storageCategoryColor(kind: String): Color =
    when (kind) {
        FileCache.KIND_PHOTOS -> MaterialTheme.colorScheme.primary
        FileCache.KIND_VIDEOS -> MaterialTheme.colorScheme.tertiary
        FileCache.KIND_FILES -> MaterialTheme.colorScheme.secondary
        FileCache.KIND_STICKERS -> MaterialTheme.colorScheme.error
        FileCache.KIND_GIFS -> MaterialTheme.colorScheme.onPrimaryContainer
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

@Composable
private fun ChatStorageRow(
    row: SettingsStore.CacheChatRow,
    mediaRepository: MediaRepository?,
    position: ItemPosition,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val peerId = remember(row.chatId) { PeerId(row.chatId) }
    val cacheKey = peerAvatarCacheKey(peerId, row.photoCacheKey)
    val avatarFile =
        rememberEnsuredFile(
            generation =
                rememberCacheGeneration(
                    remember(mediaRepository, peerId, cacheKey) {
                        mediaRepository?.cacheGeneration(cacheKey)
                    },
                ),
            identity = Triple(mediaRepository, row.chatId, cacheKey),
            resolve = {
                mediaRepository?.cachedFile(cacheKey)
            },
            deferWhileScrolling = true,
            ensure = {
                val repo = mediaRepository ?: return@rememberEnsuredFile null
                when (val result = repo.ensureLocalAvatar(peerId, cacheKey, MediaPriority.THUMB)) {
                    is Outcome.Ok -> result.value
                    is Outcome.Err -> repo.cachedAvatar(peerId)
                }
            },
        )
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape =
            when (position) {
                ItemPosition.TOP -> StorageRowTopShape
                ItemPosition.MIDDLE -> StorageRowMiddleShape
                ItemPosition.BOTTOM -> StorageRowBottomShape
                ItemPosition.STANDALONE -> StorageRowStandaloneShape
            },
        modifier =
            Modifier
                .fillMaxWidth()
                .alpha(if (enabled) 1f else 0.5f)
                .clickable(enabled = enabled, onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            PeerAvatar(
                title = row.title,
                size = 40.dp,
                imageFile = avatarFile,
                previewBytes =
                    rememberStrippedPreview(
                        identity = Triple(mediaRepository, peerId, cacheKey),
                        demand = avatarFile == null && row.photoCacheKey != null,
                    ) {
                        mediaRepository?.peerInlineThumbJpeg(peerId, cacheKey)
                    },
            )
            Spacer(Modifier.width(16.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(text = row.title, style = MaterialTheme.typography.bodyLarge)
                Text(
                    text = formatBytes(row.bytes),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

internal fun LazyListScope.dataItems(
    cacheBytes: Long,
    cacheByKind: Map<String, Long>,
    cacheChats: List<SettingsStore.CacheChatRow>,
    cacheMessage: String?,
    loading: Boolean,
    download: DownloadState,
    onOpenAutoDownload: (AutoDownloadNetwork) -> Unit,
    cacheLimitLabel: String,
    onPickLimit: () -> Unit,
    onClear: () -> Unit,
    onClearChat: (Long) -> Unit,
    onOpenDebugStats: (() -> Unit)? = null,
    onOpenLogs: (() -> Unit)? = null,
    mediaRepository: MediaRepository? = null,
) {
    item { Spacer(Modifier.height(8.dp)) }
    item(key = "cache-summary") {
        val photosColor = storageCategoryColor(FileCache.KIND_PHOTOS)
        val videosColor = storageCategoryColor(FileCache.KIND_VIDEOS)
        val filesColor = storageCategoryColor(FileCache.KIND_FILES)
        val stickersColor = storageCategoryColor(FileCache.KIND_STICKERS)
        val gifsColor = storageCategoryColor(FileCache.KIND_GIFS)
        val otherColor = storageCategoryColor(FileCache.KIND_OTHER)
        val slices = remember(cacheByKind, photosColor, videosColor, filesColor, stickersColor, gifsColor, otherColor) {
            listOf(
                photosColor to (cacheByKind[FileCache.KIND_PHOTOS] ?: 0L),
                videosColor to (cacheByKind[FileCache.KIND_VIDEOS] ?: 0L),
                filesColor to (cacheByKind[FileCache.KIND_FILES] ?: 0L),
                stickersColor to (cacheByKind[FileCache.KIND_STICKERS] ?: 0L),
                gifsColor to (cacheByKind[FileCache.KIND_GIFS] ?: 0L),
                otherColor to (cacheByKind[FileCache.KIND_OTHER] ?: 0L),
            ).filter { it.second > 0L }
        }
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .clip(MaterialTheme.shapes.extraLarge)
                    .background(MaterialTheme.colorScheme.surfaceContainerLow)
                    .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = stringResource(R.string.settings_cache),
                style = MaterialTheme.typography.titleLargeEmphasized,
            )
            Spacer(Modifier.height(20.dp))
            Box(contentAlignment = Alignment.Center) {
                StorageRing(slices = slices)
                Text(
                    text = formatBytes(cacheBytes),
                    style = MaterialTheme.typography.headlineSmallEmphasized,
                    modifier = Modifier.width(132.dp),
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                )
            }
            Spacer(Modifier.height(12.dp))
            Text(
                text = stringResource(R.string.settings_cache_size, formatBytes(cacheBytes)),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val extra = cacheMessage?.removePrefix("cleared:")?.toLongOrNull()
            if (extra != null) {
                Text(
                    text = stringResource(R.string.settings_cache_cleared, formatBytes(extra)),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(20.dp))
            Button(
                onClick = onClear,
                enabled = !loading && selectableCacheKinds(cacheByKind).isNotEmpty(),
                shapes = ButtonDefaults.shapes(),
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 56.dp),
            ) {
                MonogramLoading(
                    visible = loading,
                    size = MonogramLoadingInlineSize,
                )
                if (!loading) {
                    Icon(Icons.Outlined.DeleteSweep, contentDescription = null)
                }
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.settings_clear_cache))
            }
        }
    }
    item { Spacer(Modifier.height(8.dp)) }
    item {
        SettingsTile(
            icon = Icons.Outlined.Storage,
            title = stringResource(R.string.settings_cache_limit),
            subtitle = cacheLimitLabel,
            iconColor = MaterialTheme.colorScheme.primary,
            position = ItemPosition.STANDALONE,
            onClick = onPickLimit,
            trailingContent = { DataChevron() },
        )
    }
    item { Spacer(Modifier.height(8.dp)) }
    storageKinds.forEachIndexed { index, kind ->
        item(key = "cache-kind:$kind") {
            val bytes = cacheByKind[kind] ?: 0L
            SettingsCard(
                position =
                    when (index) {
                        0 -> ItemPosition.TOP
                        storageKinds.lastIndex -> ItemPosition.BOTTOM
                        else -> ItemPosition.MIDDLE
                    },
            ) {
                SettingsCardRow(
                    icon = storageCategoryIcon(kind),
                    title = stringResource(storageKindLabel(kind)),
                    iconColor = storageCategoryColor(kind),
                    titleColor =
                        if (bytes > 0L) {
                            MaterialTheme.colorScheme.onSurface
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    trailingContent = {
                        Text(
                            text = formatBytes(bytes),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    },
                )
            }
        }
    }
    item { SectionHeader(stringResource(R.string.settings_storage_chats)) }
    if (cacheChats.isEmpty()) {
        item {
            Text(
                text = stringResource(R.string.settings_storage_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
    } else {
        cacheChats.forEachIndexed { index, row ->
            item(key = "cache-chat:${row.chatId}") {
                ChatStorageRow(
                    row = row,
                    mediaRepository = mediaRepository,
                    position =
                        when {
                            cacheChats.size == 1 -> ItemPosition.STANDALONE
                            index == 0 -> ItemPosition.TOP
                            index == cacheChats.lastIndex -> ItemPosition.BOTTOM
                            else -> ItemPosition.MIDDLE
                        },
                    enabled = !loading,
                    onClick = { onClearChat(row.chatId) },
                )
            }
        }
    }
    item { Spacer(Modifier.height(8.dp)) }
    item { SectionHeader(stringResource(R.string.settings_autodownload)) }
    item {
        SettingsTile(
            icon = Icons.Outlined.Wifi,
            title = stringResource(R.string.settings_autodownload_wifi),
            subtitle = autoDownloadPresetSummary(download.wifi),
            iconColor = MaterialTheme.colorScheme.primary,
            position = ItemPosition.TOP,
            onClick = { onOpenAutoDownload(AutoDownloadNetwork.Wifi) },
            trailingContent = { DataChevron() },
        )
    }
    item {
        SettingsTile(
            icon = Icons.Outlined.SignalCellularAlt,
            title = stringResource(R.string.settings_autodownload_mobile),
            subtitle = autoDownloadPresetSummary(download.mobile),
            iconColor = MaterialTheme.colorScheme.secondary,
            position = ItemPosition.MIDDLE,
            onClick = { onOpenAutoDownload(AutoDownloadNetwork.Mobile) },
            trailingContent = { DataChevron() },
        )
    }
    item {
        SettingsTile(
            icon = Icons.Outlined.CellTower,
            title = stringResource(R.string.settings_autodownload_roaming),
            subtitle = autoDownloadPresetSummary(download.roaming),
            iconColor = MaterialTheme.colorScheme.tertiary,
            position = ItemPosition.BOTTOM,
            onClick = { onOpenAutoDownload(AutoDownloadNetwork.Roaming) },
            trailingContent = { DataChevron() },
        )
    }
    item { Spacer(Modifier.height(8.dp)) }
    item {
        SettingsTile(
            icon = Icons.Outlined.RestartAlt,
            title = stringResource(R.string.settings_autodownload_reset),
            subtitle = stringResource(R.string.settings_autodownload_reset_sub),
            iconColor = MaterialTheme.colorScheme.error,
            position = ItemPosition.STANDALONE,
            onClick = DownloadSettings::resetAutoDownload,
        )
    }
    if (onOpenLogs != null || onOpenDebugStats != null) {
        item { Spacer(Modifier.height(8.dp)) }
        if (onOpenLogs != null) {
            item {
                SettingsTile(
                    icon = Icons.AutoMirrored.Outlined.Article,
                    title = stringResource(R.string.settings_logs),
                    subtitle = stringResource(R.string.settings_logs_sub),
                    iconColor = MaterialTheme.colorScheme.primary,
                    position = if (onOpenDebugStats != null) ItemPosition.TOP else ItemPosition.STANDALONE,
                    onClick = onOpenLogs,
                    trailingContent = { DataChevron() },
                )
            }
        }
        if (onOpenDebugStats != null) {
            item {
                SettingsTile(
                    icon = Icons.Outlined.BugReport,
                    title = stringResource(R.string.settings_debug_stats),
                    subtitle = stringResource(R.string.settings_debug_stats_sub),
                    iconColor = MaterialTheme.colorScheme.tertiary,
                    position = if (onOpenLogs != null) ItemPosition.BOTTOM else ItemPosition.STANDALONE,
                    onClick = onOpenDebugStats,
                    trailingContent = { DataChevron() },
                )
            }
        }
        item {
            val network = download.activeNetwork
            SettingsTile(
                icon = Icons.Outlined.CellTower,
                title = stringResource(R.string.settings_debug_simulate_network),
                subtitle =
                    stringResource(
                        when (network) {
                            AutoDownloadNetwork.Wifi -> R.string.settings_debug_simulate_wifi
                            AutoDownloadNetwork.Mobile -> R.string.settings_debug_simulate_mobile
                            AutoDownloadNetwork.Roaming -> R.string.settings_debug_simulate_roaming
                        },
                    ),
                iconColor = MaterialTheme.colorScheme.secondary,
                position = ItemPosition.STANDALONE,
                onClick = DownloadSettings::cycleDebugNetwork,
            )
        }
    }
    item { Spacer(Modifier.height(8.dp)) }
    item { SectionHeader(stringResource(R.string.settings_autoplay)) }
    item {
        SettingsTile(
            icon = Icons.Outlined.Gif,
            title = stringResource(R.string.settings_autoplay_gifs),
            iconColor = MaterialTheme.colorScheme.primary,
            position = ItemPosition.TOP,
            onClick = { DownloadSettings.setAutoplayGifs(!download.autoplayGifs) },
            trailingContent = {
                Switch(
                    checked = download.autoplayGifs,
                    onCheckedChange = DownloadSettings::setAutoplayGifs,
                )
            },
        )
    }
    item {
        SettingsTile(
            icon = Icons.Outlined.Videocam,
            title = stringResource(R.string.settings_autoplay_videos),
            subtitle = stringResource(R.string.settings_autoplay_videos_sub),
            iconColor = MaterialTheme.colorScheme.secondary,
            position = ItemPosition.BOTTOM,
            onClick = { DownloadSettings.setAutoplayVideos(!download.autoplayVideos) },
            trailingContent = {
                Switch(
                    checked = download.autoplayVideos,
                    onCheckedChange = DownloadSettings::setAutoplayVideos,
                )
            },
        )
    }
}

internal fun storageKindLabel(kind: String): Int =
    when (kind) {
        FileCache.KIND_PHOTOS -> R.string.settings_storage_photos
        FileCache.KIND_VIDEOS -> R.string.settings_storage_videos
        FileCache.KIND_FILES -> R.string.settings_storage_files
        FileCache.KIND_STICKERS -> R.string.settings_storage_stickers
        FileCache.KIND_GIFS -> R.string.settings_storage_gifs
        else -> R.string.settings_storage_other
    }

@Composable
internal fun cacheLimitLabel(limit: MediaCacheLimit): String =
    when (limit) {
        MediaCacheLimit.MB_500 -> stringResource(R.string.settings_cache_limit_500)
        MediaCacheLimit.GB_1 -> stringResource(R.string.settings_cache_limit_1)
        MediaCacheLimit.GB_2 -> stringResource(R.string.settings_cache_limit_2)
        MediaCacheLimit.GB_5 -> stringResource(R.string.settings_cache_limit_5)
        MediaCacheLimit.GB_10 -> stringResource(R.string.settings_cache_limit_10)
        MediaCacheLimit.UNLIMITED -> stringResource(R.string.settings_cache_unlimited)
    }

@Composable
internal fun CacheLimitPickerDialog(
    current: MediaCacheLimit,
    onSelect: (MediaCacheLimit) -> Unit,
    onDismiss: () -> Unit,
) {
    AppModalSheet(onDismissRequest = onDismiss) {
        Text(
            text = stringResource(R.string.settings_cache_limit),
            style = MaterialTheme.typography.headlineSmallEmphasized,
            modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
        )
        Column(
            modifier =
                Modifier
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState())
                    .selectableGroup()
                    .padding(horizontal = 16.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            MediaCacheLimit.entries.forEach { limit ->
                val checked = limit == current
                SettingsCard(selected = checked) {
                    SettingsCardRow(
                        icon = Icons.Outlined.Storage,
                        title = cacheLimitLabel(limit),
                        iconColor = MaterialTheme.colorScheme.primary,
                        modifier =
                            Modifier.selectable(
                                selected = checked,
                                role = Role.RadioButton,
                                onClick = { onSelect(limit) },
                            ),
                        trailingContent = {
                            RadioButton(selected = checked, onClick = null)
                        },
                    )
                }
            }
        }
    }
}

@Composable
internal fun CacheClearDialog(
    byKind: Map<String, Long>,
    selected: Set<String>,
    onToggle: (String) -> Unit,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val selectedBytes = selectedCacheBytes(byKind, selected)
    AppModalSheet(onDismissRequest = onDismiss) {
        Column(Modifier.padding(horizontal = 24.dp, vertical = 8.dp)) {
            Text(
                text = stringResource(R.string.settings_clear_cache),
                style = MaterialTheme.typography.headlineSmallEmphasized,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = formatBytes(selectedBytes),
                style = MaterialTheme.typography.headlineLargeEmphasized,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        Column(
            modifier =
                Modifier
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 8.dp),
        ) {
            val kinds = selectableCacheKinds(byKind)
            kinds.forEachIndexed { index, kind ->
                val checked = kind in selected
                SettingsCard(
                    selected = checked,
                    position =
                        when {
                            kinds.size == 1 -> ItemPosition.STANDALONE
                            index == 0 -> ItemPosition.TOP
                            index == kinds.lastIndex -> ItemPosition.BOTTOM
                            else -> ItemPosition.MIDDLE
                        },
                ) {
                    SettingsCardRow(
                        icon = storageCategoryIcon(kind),
                        title = stringResource(storageKindLabel(kind)),
                        subtitle = formatBytes(byKind[kind] ?: 0L),
                        iconColor = MaterialTheme.colorScheme.primary,
                        modifier =
                            Modifier.toggleable(
                                value = checked,
                                role = Role.Checkbox,
                                onValueChange = { onToggle(kind) },
                            ),
                        trailingContent = {
                            Checkbox(checked = checked, onCheckedChange = null)
                        },
                    )
                }
            }
            Text(
                text =
                    stringResource(
                        R.string.settings_clear_cache_selected,
                        formatBytes(selectedBytes),
                    ),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 16.dp),
            )
        }
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onDismiss, modifier = Modifier.weight(1f)) {
                Text(stringResource(R.string.settings_cancel))
            }
            Button(
                onClick = onConfirm,
                enabled = selectedBytes > 0L,
                shapes = ButtonDefaults.shapes(),
                modifier =
                    Modifier
                        .weight(1f)
                        .heightIn(min = 56.dp),
            ) {
                Icon(Icons.Outlined.DeleteSweep, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.settings_clear_cache_action))
            }
        }
    }
}

@Composable
internal fun CacheChatClearSheet(
    bytesLabel: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AppModalSheet(onDismissRequest = onDismiss) {
        Text(
            text = stringResource(R.string.settings_storage_clear_chat),
            style = MaterialTheme.typography.headlineSmallEmphasized,
            modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
        )
        Text(
            text = stringResource(R.string.settings_clear_cache_confirm, bytesLabel),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
        )
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onDismiss, modifier = Modifier.weight(1f)) {
                Text(stringResource(R.string.settings_cancel))
            }
            Button(
                onClick = onConfirm,
                shapes = ButtonDefaults.shapes(),
                modifier =
                    Modifier
                        .weight(1f)
                        .heightIn(min = 56.dp),
            ) {
                Text(stringResource(R.string.settings_clear_cache_action))
            }
        }
    }
}

internal fun formatBytes(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024) return String.format(Locale.US, "%.1f KB", kb)
    val mb = kb / 1024.0
    return String.format(Locale.US, "%.1f MB", mb)
}

@Composable
internal fun autoDownloadPresetSummary(preset: AutoDownloadPreset): String {
    if (!preset.enabled) return stringResource(R.string.settings_autodownload_off)
    val parts =
        buildList {
            if (preset.photos) add(stringResource(R.string.settings_autodownload_summary_photos))
            if (preset.videos) {
                add(
                    stringResource(
                        R.string.settings_autodownload_summary_videos,
                        formatAutoDownloadLimit(preset.maxVideoBytes),
                    ),
                )
            }
            if (preset.gifs) {
                add(
                    stringResource(
                        R.string.settings_autodownload_summary_gifs,
                        formatAutoDownloadLimit(preset.maxGifBytes),
                    ),
                )
            }
            if (preset.files) {
                add(
                    stringResource(
                        R.string.settings_autodownload_summary_files,
                        formatAutoDownloadLimit(preset.maxFileBytes),
                    ),
                )
            }
        }
    return parts.joinToString(", ").ifEmpty { stringResource(R.string.settings_autodownload_off) }
}

@Composable
private fun DataChevron() {
    Icon(
        Icons.AutoMirrored.Outlined.KeyboardArrowRight,
        contentDescription = null,
        modifier = Modifier.size(20.dp),
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
