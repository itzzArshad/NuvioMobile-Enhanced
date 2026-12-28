package com.nuvio.app.features.downloads

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.nuvio.app.features.streams.StreamItem
import com.nuvio.app.features.streams.StreamSourcePrefillSelector
import com.nuvio.app.features.streams.releaseSummary
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.downloads_stream_fallback_title
import org.jetbrains.compose.resources.stringResource

private const val DIALOG_LIST_HEIGHT_FRACTION = 0.42f

/** How tall a list in a dialog may grow, leaving room for the dialog's title and buttons. */
@Composable
internal fun dialogListMaxHeight(): Dp {
    val windowHeight = LocalWindowInfo.current.containerSize.height
    return with(LocalDensity.current) { windowHeight.toDp() * DIALOG_LIST_HEIGHT_FRACTION }.coerceAtLeast(160.dp)
}

/** Sources to pick from, with their quality and size. [busyStream] shows a spinner and blocks picking. */
@Composable
internal fun DownloadSourceList(
    streams: List<StreamItem>,
    isCurrent: (StreamItem) -> Boolean,
    onSelect: (StreamItem) -> Unit,
    busyStream: StreamItem? = null,
) {
    LazyColumn(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = dialogListMaxHeight()),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        items(streams) { stream ->
            DownloadSourceRow(
                stream = stream,
                isCurrent = isCurrent(stream),
                isBusy = stream == busyStream,
                enabled = busyStream == null,
                onClick = { onSelect(stream) },
            )
        }
    }
}

@Composable
private fun DownloadSourceRow(
    stream: StreamItem,
    isCurrent: Boolean,
    isBusy: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val summary = remember(stream) { stream.releaseSummary(StreamSourcePrefillSelector.sizeBytes(stream)) }
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick),
        shape = RoundedCornerShape(8.dp),
        color = if (isCurrent) colors.primaryContainer.copy(alpha = 0.5f) else colors.surfaceVariant.copy(alpha = 0.35f),
        border = if (isCurrent) BorderStroke(1.5.dp, colors.primary) else null,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                val provider = stream.sourceName?.takeIf { it.isNotBlank() } ?: stream.addonName
                if (provider.isNotBlank()) {
                    Text(
                        text = provider,
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = colors.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    text = summary.releaseName
                        ?: stream.name?.takeIf { it.isNotBlank() }
                        ?: stringResource(Res.string.downloads_stream_fallback_title),
                    style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold),
                    color = colors.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (summary.details.isNotBlank()) {
                    Text(
                        text = summary.details,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (isCurrent) colors.primary else colors.onSurfaceVariant,
                    )
                }
            }
            if (isBusy) {
                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
            } else if (isCurrent) {
                Icon(
                    imageVector = Icons.Rounded.Check,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = colors.primary,
                )
            }
        }
    }
}
