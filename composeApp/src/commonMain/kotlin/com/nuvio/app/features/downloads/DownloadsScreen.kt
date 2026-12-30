package com.nuvio.app.features.downloads

import com.nuvio.app.core.ui.NativeToolbarActionsEffect
import com.nuvio.app.core.ui.NativeToolbarAction
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Settings
import com.nuvio.app.core.ui.nuvio
import androidx.compose.material3.Icon
import androidx.compose.material3.Checkbox
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TextButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nuvio.app.core.ui.NuvioActionLabel
import com.nuvio.app.core.ui.NuvioScreen
import com.nuvio.app.core.ui.NuvioScreenHeader
import com.nuvio.app.core.ui.NuvioSectionLabel
import com.nuvio.app.core.ui.NuvioStatusModal
import com.nuvio.app.core.ui.NuvioToastController
import com.nuvio.app.core.ui.NuvioTokens
import com.nuvio.app.core.ui.PlatformBackHandler
import com.nuvio.app.core.ui.nuvio
import com.nuvio.app.core.ui.nuvioTypeScale
import com.nuvio.app.features.watched.WatchedRepository
import com.nuvio.app.features.watchprogress.WatchProgressRepository
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.action_cancel
import nuvio.composeapp.generated.resources.action_delete
import nuvio.composeapp.generated.resources.action_delete_confirm_message
import nuvio.composeapp.generated.resources.compose_settings_page_root
import nuvio.composeapp.generated.resources.compose_settings_root_downloads_title
import nuvio.composeapp.generated.resources.downloads_delete_message
import nuvio.composeapp.generated.resources.downloads_delete_title
import nuvio.composeapp.generated.resources.downloads_delete_selected_title
import nuvio.composeapp.generated.resources.downloads_deselect_all
import nuvio.composeapp.generated.resources.downloads_select_all
import nuvio.composeapp.generated.resources.downloads_select_episodes
import nuvio.composeapp.generated.resources.downloads_selected_count
import nuvio.composeapp.generated.resources.downloads_empty_message
import nuvio.composeapp.generated.resources.downloads_empty_title
import nuvio.composeapp.generated.resources.downloads_episodes
import nuvio.composeapp.generated.resources.downloads_open_directory
import nuvio.composeapp.generated.resources.downloads_open_directory_failed
import nuvio.composeapp.generated.resources.downloads_pause_all
import nuvio.composeapp.generated.resources.downloads_resume_all
import nuvio.composeapp.generated.resources.downloads_retry_all
import nuvio.composeapp.generated.resources.downloads_section_active
import nuvio.composeapp.generated.resources.downloads_section_downloaded
import nuvio.composeapp.generated.resources.downloads_show_downloads
import nuvio.composeapp.generated.resources.downloads_titles
import nuvio.composeapp.generated.resources.downloads_watched_count
import nuvio.composeapp.generated.resources.episodes_season
import nuvio.composeapp.generated.resources.episodes_specials
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

@Composable
fun DownloadsScreen(
    onBack: () -> Unit,
    onOpenDownload: (DownloadItem) -> Unit,
    onOpenDetails: (DownloadItem) -> Unit,
    initialShowId: String? = null,
    onNavigateToShow: ((showId: String, title: String) -> Unit)? = null,
    onBackFromShow: (() -> Unit)? = null,
    onOpenSettings: (() -> Unit)? = null,
    nativeToolbarOwner: Any? = null,
) {
    val uiState by remember {
        DownloadsRepository.ensureLoaded()
        DownloadsRepository.uiState
    }.collectAsStateWithLifecycle()
    val watchProgressState by remember {
        WatchProgressRepository.ensureLoaded()
        WatchProgressRepository.uiState
    }.collectAsStateWithLifecycle()
    val watchedState by remember {
        WatchedRepository.ensureLoaded()
        WatchedRepository.uiState
    }.collectAsStateWithLifecycle()
    LaunchedEffect(uiState.completedItems.size) {
        DownloadsRepository.markCompletedSeen()
    }

    var selectedShowId by rememberSaveable(initialShowId) { mutableStateOf(initialShowId) }
    var actionsItemId by rememberSaveable { mutableStateOf<String?>(null) }
    var deleteItemId by rememberSaveable { mutableStateOf<String?>(null) }
    var selectionMode by remember(selectedShowId) { mutableStateOf(false) }
    var selectedEpisodeIds by remember(selectedShowId) { mutableStateOf(emptySet<String>()) }
    var bulkDeleteVisible by remember { mutableStateOf(false) }
    // Only what the page offers for selection: on the main page a download that finishes meanwhile
    // moves to Downloaded, and must not be deleted with the rest.
    val selectableIds = remember(selectedShowId, uiState.items) {
        uiState.items.selectableDownloadIds(selectedShowId)
    }
    LaunchedEffect(selectableIds) {
        selectedEpisodeIds = selectedEpisodeIds intersect selectableIds
        if (selectableIds.isEmpty()) selectionMode = false
    }
    val onToggleSelect: (Collection<String>) -> Unit = { ids ->
        selectedEpisodeIds = selectedEpisodeIds.toggleAll(ids)
    }
    val onExitSelection: () -> Unit = {
        selectionMode = false
        selectedEpisodeIds = emptySet()
    }
    val selectionBar: @Composable () -> Unit = {
        SelectionBar(
            selectedCount = selectedEpisodeIds.size,
            allSelected = selectedEpisodeIds.size == selectableIds.size,
            onToggleAll = { onToggleSelect(selectableIds) },
            onExitSelection = onExitSelection,
            onRequestDelete = { if (selectedEpisodeIds.isNotEmpty()) bulkDeleteVisible = true },
        )
    }
    var sourcePickerTarget by remember { mutableStateOf<DownloadSourcePickerTarget?>(null) }
    val preparations by BatchDownloadQueuer.preparations.collectAsStateWithLifecycle()
    val speeds = rememberDownloadSpeeds(uiState.items)
    val watchStatusOf = remember(watchProgressState, watchedState) {
        { item: DownloadItem -> item.watchStatus(watchProgressState) }
    }
    val selectedShowTitle = remember(selectedShowId, uiState.items) {
        selectedShowId?.let { showId ->
            uiState.items.firstOrNull { it.isEpisode && it.parentMetaId == showId }?.title
        }
    }
    val onOpenActions: (DownloadItem) -> Unit = { actionsItemId = it.id }
    val onChooseSource: (DownloadItem) -> Unit = { sourcePickerTarget = it.sourcePickerTarget() }

    val openFolderLabel = stringResource(Res.string.downloads_open_directory)
    val openFolderFailedText = stringResource(Res.string.downloads_open_directory_failed)
    val settingsLabel = stringResource(Res.string.compose_settings_page_root)
    val showsSettingsAction = selectedShowId == null && onOpenSettings != null
    NativeToolbarActionsEffect(
        owner = nativeToolbarOwner,
        actions = buildList {
            add(NativeToolbarAction(id = "folder", systemImage = "folder", label = openFolderLabel))
            if (showsSettingsAction) {
                add(NativeToolbarAction(id = "settings", systemImage = "gearshape", label = settingsLabel))
            }
        },
        onAction = { actionId ->
            when (actionId) {
                "folder" -> if (!DownloadsPlatformDownloader.openDownloadsDirectory()) NuvioToastController.show(openFolderFailedText)
                "settings" -> onOpenSettings?.invoke()
            }
        },
    )

    PlatformBackHandler(enabled = selectedShowId != null && onBackFromShow == null) {
        selectedShowId = null
    }
    PlatformBackHandler(enabled = selectionMode, onBack = onExitSelection)

    NuvioScreen {
        stickyHeader {
            NuvioScreenHeader(
                title = if (selectedShowId == null) {
                    stringResource(Res.string.compose_settings_root_downloads_title)
                } else {
                    selectedShowTitle ?: stringResource(Res.string.downloads_show_downloads)
                },
                onBack = {
                    if (selectedShowId != null) {
                        onBackFromShow?.invoke() ?: run { selectedShowId = null }
                    } else {
                        onBack()
                    }
                },
                actions = {
                    if (nativeToolbarOwner != null) return@NuvioScreenHeader
                    OpenDownloadsFolderButton(tint = MaterialTheme.nuvio.colors.textPrimary)
                    if (selectedShowId == null && onOpenSettings != null) {
                        IconButton(onClick = onOpenSettings) {
                            Icon(
                                imageVector = Icons.Rounded.Settings,
                                contentDescription = stringResource(Res.string.compose_settings_page_root),
                                tint = MaterialTheme.nuvio.colors.textPrimary,
                            )
                        }
                    }
                },
            )
        }

        val showId = selectedShowId
        if (showId == null) {
            downloadsRootContent(
                items = uiState.items,
                preparations = preparations,
                onChoosePreparationSource = { sourcePickerTarget = it.sourcePickerTarget() },
                onChooseSource = onChooseSource,
                speeds = speeds,
                watchStatusOf = watchStatusOf,
                onPlay = onOpenDownload,
                onOpenShow = { item ->
                    onNavigateToShow?.invoke(item.parentMetaId, item.title) ?: run { selectedShowId = item.parentMetaId }
                },
                onOpenActions = onOpenActions,
                selectionMode = selectionMode,
                selectionBar = selectionBar,
                isSelected = { id -> selectedEpisodeIds.contains(id) },
                onToggleSelect = onToggleSelect,
                onEnterSelection = { selectionMode = true },
            )
        } else {
            downloadsShowContent(
                episodes = uiState.items
                    .filter { it.isEpisode && it.parentMetaId == showId }
                    .sortedForSeriesDownloads(),
                onChooseSource = onChooseSource,
                speeds = speeds,
                watchStatusOf = watchStatusOf,
                onPlay = onOpenDownload,
                onOpenActions = onOpenActions,
                selectionMode = selectionMode,
                selectionBar = selectionBar,
                isSelected = { id -> selectedEpisodeIds.contains(id) },
                onToggleSelect = { id -> onToggleSelect(listOf(id)) },
                onEnterSelection = { selectionMode = true },
            )
        }
    }

    val actionsItem = actionsItemId?.let { id -> uiState.items.firstOrNull { it.id == id } }
    DownloadActionSheet(
        item = actionsItem,
        watchStatus = actionsItem?.let(watchStatusOf) ?: DownloadWatchStatus(),
        onDismiss = { actionsItemId = null },
        onPlay = { actionsItem?.let(onOpenDownload) },
        onToggleTransfer = { actionsItem?.toggleTransfer() },
        onChooseSource = { actionsItem?.let(onChooseSource) },
        onOpenDetails = { actionsItem?.let(onOpenDetails) },
        onDelete = { deleteItemId = actionsItem?.id },
    )

    sourcePickerTarget?.let { target ->
        DownloadSourcePickerDialog(target = target, onDismiss = { sourcePickerTarget = null })
    }

    val deleteItem = deleteItemId?.let { id -> uiState.items.firstOrNull { it.id == id } }
    if (deleteItem != null) {
        DeleteDownloadDialog(
            item = deleteItem,
            onConfirm = {
                DownloadsRepository.cancelDownload(deleteItem.id)
                deleteItemId = null
            },
            onDismiss = { deleteItemId = null },
        )
    }

    val ids = selectedEpisodeIds intersect selectableIds
    if (bulkDeleteVisible && ids.isNotEmpty()) {
        NuvioStatusModal(
            title = stringResource(Res.string.downloads_delete_selected_title, ids.size),
            message = stringResource(Res.string.action_delete_confirm_message),
            isVisible = true,
            destructive = true,
            confirmText = stringResource(Res.string.action_delete),
            dismissText = stringResource(Res.string.action_cancel),
            onConfirm = {
                DownloadsRepository.cancelDownloads(ids)
                bulkDeleteVisible = false
                onExitSelection()
            },
            onDismiss = { bulkDeleteVisible = false },
        )
    }
}

@Composable
private fun SelectionBar(
    selectedCount: Int,
    allSelected: Boolean,
    onToggleAll: () -> Unit,
    onExitSelection: () -> Unit,
    onRequestDelete: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        TextButton(onClick = onExitSelection) {
            Text(text = stringResource(Res.string.action_cancel))
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = stringResource(Res.string.downloads_selected_count, selectedCount),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.nuvio.colors.textMuted,
            )
            SelectAllLabel(allSelected = allSelected, onClick = onToggleAll)
        }
        TextButton(onClick = onRequestDelete, enabled = selectedCount > 0) {
            Text(
                text = stringResource(Res.string.action_delete),
                color = if (selectedCount > 0) MaterialTheme.colorScheme.error else MaterialTheme.nuvio.colors.textMuted,
            )
        }
    }
}

@Composable
private fun SelectAllLabel(allSelected: Boolean, onClick: () -> Unit) {
    NuvioActionLabel(
        text = stringResource(if (allSelected) Res.string.downloads_deselect_all else Res.string.downloads_select_all),
        onClick = onClick,
    )
}

/** Names the show its unfinished episodes belong to, with an action for all of them. */
@Composable
private fun ActiveShowHeader(
    group: ActiveDownloadGroup,
    selecting: Boolean,
    allSelected: Boolean,
    onToggleSelect: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = NuvioTokens.Space.s8),
        horizontalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s12),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = group.title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.nuvio.colors.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = pluralStringResource(Res.plurals.downloads_episodes, group.items.size, group.items.size),
                style = MaterialTheme.nuvioTypeScale.bodySm,
                color = MaterialTheme.nuvio.colors.textMuted,
            )
        }
        when {
            group.items.size < 2 -> Unit
            selecting -> SelectAllLabel(allSelected = allSelected, onClick = onToggleSelect)
            else -> NuvioActionLabel(
                text = transferAllText(group.items),
                onClick = { DownloadsRepository.toggleShowPause(group.parentMetaId) },
            )
        }
    }
}

/** Pause, resume or retry: what tapping the shared action of [items] does. */
@Composable
private fun transferAllText(items: List<DownloadItem>): String = stringResource(
    when {
        items.any { it.isActive } -> Res.string.downloads_pause_all
        items.any { it.status == DownloadStatus.Paused } -> Res.string.downloads_resume_all
        else -> Res.string.downloads_retry_all
    },
)

@Composable
private fun SelectableEpisodeRow(
    item: DownloadItem,
    selected: Boolean,
    onToggle: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onToggle)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Checkbox(checked = selected, onCheckedChange = { onToggle() })
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = item.episodeDisplayTitle(),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.nuvio.colors.textPrimary,
                maxLines = 1,
            )
            Text(
                text = formatBytes(item.sizeOnDiskBytes),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.nuvio.colors.textMuted,
            )
        }
    }
}

private fun LazyListScope.downloadsRootContent(
    items: List<DownloadItem>,
    preparations: List<DownloadPreparation>,
    onChoosePreparationSource: (DownloadPreparation) -> Unit,
    onChooseSource: (DownloadItem) -> Unit,
    speeds: Map<String, Long>,
    watchStatusOf: (DownloadItem) -> DownloadWatchStatus,
    onPlay: (DownloadItem) -> Unit,
    onOpenShow: (DownloadItem) -> Unit,
    onOpenActions: (DownloadItem) -> Unit,
    selectionMode: Boolean,
    selectionBar: @Composable () -> Unit,
    isSelected: (String) -> Boolean,
    onToggleSelect: (Collection<String>) -> Unit,
    onEnterSelection: () -> Unit,
) {
    val preparingCount = preparations.count { !it.hasFailed }
    if (preparingCount > 0) {
        item(key = "preparing") { PreparingDownloadsRow(count = preparingCount) }
    }
    items(items = preparations.filter { it.hasFailed }, key = { "preparation:${it.id}" }) { preparation ->
        FailedPreparationRow(
            preparation = preparation,
            onRetry = { BatchDownloadQueuer.retry(preparation) },
            onChooseSource = { onChoosePreparationSource(preparation) },
            onDismiss = { BatchDownloadQueuer.dismiss(preparation.id) },
        )
    }

    if (items.isEmpty()) {
        if (preparations.isNotEmpty()) return
        item(key = "empty") {
            DownloadsEmptyState(
                title = stringResource(Res.string.downloads_empty_title),
                message = stringResource(Res.string.downloads_empty_message),
            )
        }
        return
    }

    val activeGroups = items.activeDownloadGroups()
    val activeItems = activeGroups.flatMap { it.items }
    val entries = items.downloadedEntries()

    item(key = "summary") {
        val titleCount = items.distinctBy { it.parentMetaId }.size
        SummaryText(
            listOf(
                pluralStringResource(Res.plurals.downloads_titles, titleCount, titleCount),
                formatBytes(items.sumOf { it.sizeOnDiskBytes }),
            ),
        )
    }

    if (activeItems.isNotEmpty()) {
        item(key = "active_header") {
            if (selectionMode) {
                selectionBar()
                return@item
            }
            // With a single show, its own header already offers this for all of its episodes.
            val showsTransferAll = activeItems.size > 1 && (activeGroups.size > 1 || !activeGroups.first().isShow)
            SectionHeader(
                title = stringResource(Res.string.downloads_section_active),
                actionText = if (showsTransferAll) transferAllText(activeItems) else null,
                onAction = {
                    if (activeItems.any { it.isActive }) {
                        DownloadsRepository.pauseActiveDownloads()
                    } else {
                        DownloadsRepository.resumeOrRetryAllDownloads()
                    }
                },
                secondaryActionText = stringResource(Res.string.downloads_select_episodes),
                onSecondaryAction = onEnterSelection,
            )
        }
        activeGroups.forEach { group ->
            if (group.isShow) {
                item(key = group.key) {
                    val ids = group.items.map { it.id }
                    ActiveShowHeader(
                        group = group,
                        selecting = selectionMode,
                        allSelected = ids.all(isSelected),
                        onToggleSelect = { onToggleSelect(ids) },
                    )
                }
            }
            items(items = group.items, key = { it.id }) { item ->
                ActiveDownloadRow(
                    item = item,
                    speedBytesPerSecond = speeds[item.id],
                    inShowPage = false,
                    underShowHeader = group.isShow,
                    selected = if (selectionMode) isSelected(item.id) else null,
                    onToggleSelect = { onToggleSelect(listOf(item.id)) },
                    onToggle = item::toggleTransfer,
                    onChooseSource = { onChooseSource(item) },
                    onOpenActions = { onOpenActions(item) },
                )
            }
        }
    }

    if (entries.isNotEmpty()) {
        item(key = "downloaded_header") {
            SectionHeader(title = stringResource(Res.string.downloads_section_downloaded))
        }
        items(items = entries, key = { it.key }) { entry ->
            when (entry) {
                is DownloadedEntry.Movie -> DownloadedMovieRow(
                    item = entry.item,
                    watchStatus = watchStatusOf(entry.item),
                    onPlay = { onPlay(entry.item) },
                    onOpenActions = { onOpenActions(entry.item) },
                )
                is DownloadedEntry.Show -> DownloadedShowRow(
                    cover = entry.episodes.first(),
                    episodeCount = entry.episodes.size,
                    sizeBytes = entry.episodes.sumOf { it.sizeOnDiskBytes },
                    downloadingCount = entry.downloadingCount,
                    onOpen = { onOpenShow(entry.episodes.first()) },
                )
            }
        }
    }

    item(key = "downloads_device_storage_bar") {
        DeviceStorageBar(
            appDownloadsBytes = items.sumOf { it.downloadedBytes },
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 12.dp),
        )
    }
}

private fun LazyListScope.downloadsShowContent(
    episodes: List<DownloadItem>,
    onChooseSource: (DownloadItem) -> Unit,
    speeds: Map<String, Long>,
    watchStatusOf: (DownloadItem) -> DownloadWatchStatus,
    onPlay: (DownloadItem) -> Unit,
    onOpenActions: (DownloadItem) -> Unit,
    selectionMode: Boolean,
    selectionBar: @Composable () -> Unit,
    isSelected: (String) -> Boolean,
    onToggleSelect: (String) -> Unit,
    onEnterSelection: () -> Unit,
) {
    if (episodes.isEmpty()) {
        item(key = "empty") {
            DownloadsEmptyState(title = stringResource(Res.string.downloads_empty_title))
        }
        return
    }

    item(key = "summary") {
        val watchedCount = episodes.count { watchStatusOf(it).isWatched }
        SummaryText(
            listOfNotNull(
                pluralStringResource(Res.plurals.downloads_episodes, episodes.size, episodes.size),
                formatBytes(episodes.sumOf { it.sizeOnDiskBytes }),
                stringResource(Res.string.downloads_watched_count, watchedCount).takeIf { watchedCount > 0 },
            ),
        )
    }

    item(key = "selection_bar") {
        if (selectionMode) {
            selectionBar()
        } else {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                NuvioActionLabel(text = stringResource(Res.string.downloads_select_episodes), onClick = onEnterSelection)
            }
        }
    }

    episodes
        .groupBy { it.seasonNumber ?: 0 }
        .toList()
        .sortedBy { (season, _) -> season }
        .forEach { (season, seasonEpisodes) ->
            item(key = "season_$season") {
                SectionHeader(
                    title = if (season == 0) {
                        stringResource(Res.string.episodes_specials)
                    } else {
                        stringResource(Res.string.episodes_season, season)
                    },
                    detail = listOf(
                        pluralStringResource(Res.plurals.downloads_episodes, seasonEpisodes.size, seasonEpisodes.size),
                        formatBytes(seasonEpisodes.sumOf { it.sizeOnDiskBytes }),
                    ).joinToString(DownloadTextSeparator),
                )
            }
            items(items = seasonEpisodes, key = { it.id }) { item ->
                if (selectionMode) {
                    SelectableEpisodeRow(
                        item = item,
                        selected = isSelected(item.id),
                        onToggle = { onToggleSelect(item.id) },
                    )
                } else if (item.status == DownloadStatus.Completed) {
                    DownloadedEpisodeRow(
                        item = item,
                        watchStatus = watchStatusOf(item),
                        onPlay = { onPlay(item) },
                        onOpenActions = { onOpenActions(item) },
                    )
                } else {
                    ActiveDownloadRow(
                        item = item,
                        speedBytesPerSecond = speeds[item.id],
                        inShowPage = true,
                        onToggle = item::toggleTransfer,
                        onChooseSource = { onChooseSource(item) },
                        onOpenActions = { onOpenActions(item) },
                    )
                }
            }
        }
}

@Composable
private fun SummaryText(parts: List<String>) {
    Text(
        text = parts.joinToString(DownloadTextSeparator),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.nuvio.colors.textSecondary,
    )
}

@Composable
private fun SectionHeader(
    title: String,
    detail: String? = null,
    actionText: String? = null,
    onAction: () -> Unit = {},
    secondaryActionText: String? = null,
    onSecondaryAction: () -> Unit = {},
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = NuvioTokens.Space.s8),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        NuvioSectionLabel(text = title)
        when {
            actionText != null || secondaryActionText != null -> Row(
                horizontalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s16),
            ) {
                secondaryActionText?.let { NuvioActionLabel(text = it, onClick = onSecondaryAction) }
                actionText?.let { NuvioActionLabel(text = it, onClick = onAction) }
            }
            detail != null -> Text(
                text = detail,
                style = MaterialTheme.nuvioTypeScale.bodySm,
                color = MaterialTheme.nuvio.colors.textMuted,
            )
        }
    }
}

@Composable
private fun DownloadsEmptyState(
    title: String,
    message: String? = null,
) {
    val tokens = MaterialTheme.nuvio
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = NuvioTokens.Space.s24, vertical = NuvioTokens.Space.s64),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s8),
    ) {
        Box(
            modifier = Modifier
                .padding(bottom = NuvioTokens.Space.s8)
                .size(NuvioTokens.Space.s64)
                .clip(tokens.shapes.avatar)
                .background(tokens.colors.surfaceCard),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Rounded.Download,
                contentDescription = null,
                tint = tokens.colors.textMuted,
                modifier = Modifier.size(NuvioTokens.Icon.xl),
            )
        }
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            color = tokens.colors.textPrimary,
            textAlign = TextAlign.Center,
        )
        if (message != null) {
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium,
                color = tokens.colors.textMuted,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun DeleteDownloadDialog(
    item: DownloadItem,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val name = listOfNotNull(item.title, item.episodeCode()).joinToString(" ")
    val sizeBytes = item.sizeOnDiskBytes
    NuvioStatusModal(
        title = stringResource(Res.string.downloads_delete_title, name),
        message = if (sizeBytes > 0L) {
            stringResource(Res.string.downloads_delete_message, formatBytes(sizeBytes))
        } else {
            stringResource(Res.string.action_delete_confirm_message)
        },
        isVisible = true,
        destructive = true,
        confirmText = stringResource(Res.string.action_delete),
        dismissText = stringResource(Res.string.action_cancel),
        onConfirm = onConfirm,
        onDismiss = onDismiss,
    )
}

private sealed interface DownloadedEntry {
    val key: String
    val addedAtEpochMs: Long

    data class Movie(val item: DownloadItem) : DownloadedEntry {
        override val key: String get() = item.id
        override val addedAtEpochMs: Long get() = item.createdAtEpochMs
    }

    data class Show(
        val episodes: List<DownloadItem>,
        val downloadingCount: Int,
    ) : DownloadedEntry {
        override val key: String get() = "show:${episodes.first().parentMetaId}"
        override val addedAtEpochMs: Long get() = episodes.maxOf { it.createdAtEpochMs }
    }
}

private fun List<DownloadItem>.downloadedEntries(): List<DownloadedEntry> {
    val completed = filter { it.status == DownloadStatus.Completed }
    val downloadingByShow = filter { it.isEpisode && it.status != DownloadStatus.Completed }
        .groupingBy { it.parentMetaId }
        .eachCount()
    val movies = completed
        .filterNot { it.isEpisode }
        .map { DownloadedEntry.Movie(it) }
    val shows = completed
        .filter { it.isEpisode }
        .groupBy { it.parentMetaId }
        .map { (showId, episodes) ->
            DownloadedEntry.Show(
                episodes = episodes.sortedForSeriesDownloads(),
                downloadingCount = downloadingByShow[showId] ?: 0,
            )
        }
    return (movies + shows).sortedByDescending { it.addedAtEpochMs }
}

private fun DownloadItem.toggleTransfer() {
    when (status) {
        DownloadStatus.Downloading, DownloadStatus.Queued -> DownloadsRepository.pauseDownload(id)
        DownloadStatus.Paused, DownloadStatus.Failed -> DownloadsRepository.resumeDownload(id)
        DownloadStatus.Completed -> Unit
    }
}
