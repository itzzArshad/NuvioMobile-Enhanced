package com.nuvio.app.features.streams

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.nuvio.app.core.ui.nuvio
import com.nuvio.app.features.downloads.DownloadItem
import com.nuvio.app.features.downloads.DownloadProgressBar
import com.nuvio.app.features.downloads.DownloadStatus
import com.nuvio.app.features.downloads.DownloadsRepository
import com.nuvio.app.features.downloads.activeStatusText
import com.nuvio.app.features.downloads.animatedDownloadProgress
import com.nuvio.app.features.downloads.canBeDownloaded
import com.nuvio.app.features.downloads.isFrom
import com.nuvio.app.features.downloads.knownProgress
import com.nuvio.app.features.downloads.rememberDownloadSpeeds
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.action_resume
import nuvio.composeapp.generated.resources.action_retry
import nuvio.composeapp.generated.resources.compose_action_pause
import nuvio.composeapp.generated.resources.compose_settings_root_downloads_title
import nuvio.composeapp.generated.resources.downloads_download_source
import nuvio.composeapp.generated.resources.downloads_pick_other_below
import nuvio.composeapp.generated.resources.downloads_status_failed
import org.jetbrains.compose.resources.stringResource

/** What the source page's cards need to offer and show the download of this title. */
internal class StreamDownloads(
    /** This title's download, from whichever source, if there is one. */
    val item: State<DownloadItem?>,
    /** The source whose link is being prepared after a tap on its download button. */
    val preparing: State<StreamItem?>,
    val onDownload: (StreamItem) -> Unit,
    val onOpenDownloads: () -> Unit,
)

/** Set only on the source page, so source lists elsewhere show no download buttons. */
internal val LocalStreamDownloads = staticCompositionLocalOf<StreamDownloads?> { null }

/** Downloads [stream], or shows how its download is going. */
@Composable
internal fun StreamCardDownloadButton(stream: StreamItem) {
    val downloads = LocalStreamDownloads.current ?: return
    val isOffered = remember(stream) { !stream.isLocalDownload && stream.canBeDownloaded() }
    if (!isOffered) return
    val item by remember(downloads, stream) { derivedStateOf { downloads.item.value?.takeIf { it.isFrom(stream) } } }
    val isPreparing by remember(downloads, stream) { derivedStateOf { downloads.preparing.value == stream } }
    val current = item
    val label = stringResource(Res.string.downloads_download_source)

    IconButton(
        onClick = {
            when {
                isPreparing -> Unit
                current == null || current.status == DownloadStatus.Failed -> downloads.onDownload(stream)
                else -> downloads.onOpenDownloads()
            }
        },
    ) {
        when {
            isPreparing -> CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 2.dp, color = Color.White)
            current == null -> Icon(Icons.Rounded.Download, contentDescription = label, tint = Color.White)
            current.status == DownloadStatus.Failed ->
                Icon(Icons.Rounded.Refresh, contentDescription = label, tint = MaterialTheme.nuvio.colors.danger)
            current.status == DownloadStatus.Completed ->
                Icon(Icons.Rounded.Check, contentDescription = label, tint = MaterialTheme.colorScheme.primary)
            else -> DownloadRing(progress = current.knownProgress, spins = current.status == DownloadStatus.Downloading)
        }
    }
}

@Composable
private fun DownloadRing(progress: Float?, spins: Boolean) {
    Box(contentAlignment = Alignment.Center) {
        if (progress == null && spins) {
            CircularProgressIndicator(modifier = Modifier.size(28.dp), strokeWidth = 2.dp)
        } else {
            val animated = animatedDownloadProgress(progress ?: 0f)
            CircularProgressIndicator(
                progress = { animated },
                modifier = Modifier.size(28.dp),
                strokeWidth = 2.dp,
                trackColor = Color.White.copy(alpha = 0.2f),
                gapSize = 0.dp,
            )
        }
        Icon(
            imageVector = Icons.Rounded.Download,
            contentDescription = stringResource(Res.string.compose_settings_root_downloads_title),
            tint = Color.White,
            modifier = Modifier.size(16.dp),
        )
    }
}

/** Opens the Downloads page; shows the progress of all running downloads and marks failed ones. */
@Composable
internal fun StreamsDownloadsButton(items: List<DownloadItem>, onClick: () -> Unit) {
    val active = items.filter { it.isActive }
    val hasFailed = items.any { it.status == DownloadStatus.Failed }
    Box(
        modifier = Modifier
            .size(40.dp)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.background.copy(alpha = 0.45f))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        if (active.isEmpty()) {
            Icon(
                imageVector = Icons.Rounded.Download,
                contentDescription = stringResource(Res.string.compose_settings_root_downloads_title),
                tint = MaterialTheme.colorScheme.onBackground,
            )
        } else {
            DownloadRing(
                progress = active.map { it.progressFraction }.average().toFloat().takeIf { it > 0f },
                spins = true,
            )
        }
        if (hasFailed) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(6.dp)
                    .size(8.dp)
                    .background(MaterialTheme.nuvio.colors.danger, CircleShape),
            )
        }
    }
}

/** How this title's download is going, shown above its sources. */
@Composable
internal fun StreamDownloadStatusCard(
    item: DownloadItem,
    onOpenDownloads: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.nuvio.colors
    val speeds = rememberDownloadSpeeds(listOf(item))
    val hasFailed = item.status == DownloadStatus.Failed
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.72f))
            .clickable(onClick = onOpenDownloads)
            .padding(start = 14.dp, top = 8.dp, bottom = 8.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = if (hasFailed) {
                    item.errorMessage ?: stringResource(Res.string.downloads_status_failed)
                } else {
                    activeStatusText(item, speeds[item.id])
                },
                style = MaterialTheme.typography.bodyMedium,
                color = if (hasFailed) colors.danger else colors.textPrimary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (hasFailed) {
                Text(
                    text = stringResource(Res.string.downloads_pick_other_below),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.textSecondary,
                )
            } else {
                DownloadProgressBar(
                    progress = when {
                        item.knownProgress != null -> animatedDownloadProgress(item.progressFraction)
                        item.status == DownloadStatus.Downloading -> null
                        else -> 0f
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        IconButton(onClick = { DownloadsRepository.togglePause(item.id) }) {
            val (icon, label) = when {
                item.isActive -> Icons.Rounded.Pause to Res.string.compose_action_pause
                hasFailed -> Icons.Rounded.Refresh to Res.string.action_retry
                else -> Icons.Rounded.PlayArrow to Res.string.action_resume
            }
            Icon(imageVector = icon, contentDescription = stringResource(label), tint = colors.textPrimary)
        }
    }
}
