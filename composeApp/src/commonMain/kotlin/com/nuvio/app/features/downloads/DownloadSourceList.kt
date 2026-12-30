package com.nuvio.app.features.downloads

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nuvio.app.core.ui.NuvioBackButton
import com.nuvio.app.core.ui.RefreshPopupWindowSize
import com.nuvio.app.features.debrid.DebridSettingsRepository
import com.nuvio.app.features.details.MetaScreenSettingsRepository
import com.nuvio.app.features.player.FullscreenPlayerDialog
import com.nuvio.app.features.streams.AddonStreamGroup
import com.nuvio.app.features.streams.LocalStreamHighlight
import com.nuvio.app.features.streams.MobileStreamsLayout
import com.nuvio.app.features.streams.StreamBadgeSettingsRepository
import com.nuvio.app.features.streams.StreamItem
import com.nuvio.app.features.streams.StreamsEmptyStateReason
import com.nuvio.app.features.streams.StreamsUiState
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.downloads_stream_selected
import org.jetbrains.compose.resources.stringResource

private const val DIALOG_LIST_HEIGHT_FRACTION = 0.42f

/** How tall a list in a dialog may grow, leaving room for the dialog's title and buttons. */
@Composable
internal fun dialogListMaxHeight(): Dp {
    val windowHeight = LocalWindowInfo.current.containerSize.height
    return with(LocalDensity.current) { windowHeight.toDp() * DIALOG_LIST_HEIGHT_FRACTION }.coerceAtLeast(160.dp)
}

/** What a source is picked for, as the header of the source page shows it. */
internal data class DownloadSourceHeading(
    val title: String,
    val logo: String?,
    val background: String?,
    val season: Int?,
    val episode: Int?,
    val episodeTitle: String?,
    val episodeThumbnail: String?,
)

/** The sources that can be downloaded; groups still searching stay, so their progress shows. */
internal fun List<AddonStreamGroup>.downloadableGroups(canDownload: (StreamItem) -> Boolean): List<AddonStreamGroup> =
    map { group -> group.copy(streams = group.streams.filter(canDownload)) }
        .filter { it.isLoading || it.streams.isNotEmpty() }

/** Puts streams loaded as one list back under the addon each came from. */
internal fun List<StreamItem>.groupedByAddon(): List<AddonStreamGroup> =
    groupBy { it.addonId }.map { (addonId, streams) ->
        AddonStreamGroup(addonName = streams.first().addonName, addonId = addonId, streams = streams)
    }

/**
 * The source page of playback, picking a source to download instead of one to play.
 * [busyStream] is being prepared, which blocks picking. [notice] shows above the sources.
 */
@Composable
internal fun DownloadSourceScreen(
    heading: DownloadSourceHeading,
    groups: List<AddonStreamGroup>,
    isCurrent: (StreamItem) -> Boolean,
    onSelect: (StreamItem) -> Unit,
    onDismiss: () -> Unit,
    isLoading: Boolean = false,
    busyStream: StreamItem? = null,
    errorMessage: String? = null,
    onRefresh: (() -> Unit)? = null,
    notice: (@Composable () -> Unit)? = null,
) {
    val displaySettings by remember {
        StreamBadgeSettingsRepository.ensureLoaded()
        StreamBadgeSettingsRepository.uiState
    }.collectAsStateWithLifecycle()
    val debridSettings by remember {
        DebridSettingsRepository.ensureLoaded()
        DebridSettingsRepository.uiState
    }.collectAsStateWithLifecycle()
    val metaScreenSettings by remember {
        MetaScreenSettingsRepository.ensureLoaded()
        MetaScreenSettingsRepository.uiState
    }.collectAsStateWithLifecycle()
    var selectedFilter by remember { mutableStateOf<String?>(null) }
    var searchQuery by remember { mutableStateOf("") }
    val uiState = remember(groups, selectedFilter, isLoading) {
        StreamsUiState(
            groups = groups,
            activeAddonIds = groups.mapTo(mutableSetOf()) { it.addonId },
            selectedFilter = selectedFilter,
            isAnyLoading = isLoading,
            emptyStateReason = StreamsEmptyStateReason.NoStreamsFound.takeIf { groups.isEmpty() && !isLoading },
        )
    }
    val selectedLabel = stringResource(Res.string.downloads_stream_selected)
    val latestIsCurrent by rememberUpdatedState(isCurrent)
    val highlight = remember(selectedLabel) {
        { stream: StreamItem -> selectedLabel.takeIf { latestIsCurrent(stream) } }
    }
    val isEpisode = heading.season != null && heading.episode != null
    val thumbnail = heading.episodeThumbnail?.takeIf { isEpisode && it.isNotBlank() }

    FullscreenPlayerDialog(onDismiss = onDismiss) {
        RefreshPopupWindowSize()
        Box(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
            CompositionLocalProvider(LocalStreamHighlight provides highlight) {
                MobileStreamsLayout(
                    downloadStatus = { modifier ->
                        if (errorMessage != null || notice != null) {
                            Column(modifier = modifier) {
                                errorMessage?.let {
                                    Text(
                                        text = it,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.error,
                                    )
                                }
                                notice?.invoke()
                            }
                        }
                    },
                    isEpisode = isEpisode,
                    showSearchField = displaySettings.showStreamSearch,
                    searchQuery = searchQuery,
                    onSearchQueryChange = { searchQuery = it },
                    backgroundMode = displaySettings.backgroundMode,
                    title = heading.title,
                    logo = heading.logo,
                    heroArtwork = thumbnail ?: heading.background?.takeIf { it.isNotBlank() },
                    seasonNumber = heading.season,
                    episodeNumber = heading.episode,
                    episodeTitle = heading.episodeTitle,
                    blurEpisodeThumbnail = thumbnail != null && metaScreenSettings.blurUnwatchedEpisodes,
                    uiState = uiState,
                    debridEnabled = debridSettings.canResolvePlayableLinks,
                    appendInstantServiceToDefaultName = debridSettings.canResolvePlayableLinks && !debridSettings.hasCustomStreamFormatting,
                    resumePositionMs = null,
                    resumeProgressFraction = null,
                    onStreamSelected = { stream, _, _ -> if (busyStream == null) onSelect(stream) },
                    onStreamLongPress = {},
                    onRefresh = onRefresh,
                    onFilterSelected = { selectedFilter = it },
                    offersPlayBest = false,
                )
            }
            if (busyStream != null) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.55f))
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = {},
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator()
                }
            }
            // Above the cover, so a source that takes long can be left.
            NuvioBackButton(
                onClick = onDismiss,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Start))
                    .padding(start = 12.dp, top = 8.dp)
                    .size(40.dp),
                containerColor = MaterialTheme.colorScheme.background.copy(alpha = 0.45f),
                contentColor = MaterialTheme.colorScheme.onBackground,
            )
        }
    }
}
