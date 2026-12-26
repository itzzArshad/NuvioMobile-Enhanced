package com.nuvio.app.features.downloads

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.nuvio.app.core.ui.DialogButton
import com.nuvio.app.core.ui.DialogButtonStyle
import com.nuvio.app.core.ui.DialogButtons
import com.nuvio.app.core.ui.DialogSurface
import com.nuvio.app.features.details.MetaDetailsRepository
import com.nuvio.app.features.details.findEmbeddedStreams
import com.nuvio.app.features.streams.StreamItem
import com.nuvio.app.features.streams.StreamSourceLoader
import com.nuvio.app.features.streams.runCatchingUnlessCancelled
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.action_cancel
import nuvio.composeapp.generated.resources.action_retry
import nuvio.composeapp.generated.resources.downloads_choose_source_title
import nuvio.composeapp.generated.resources.downloads_no_sources
import org.jetbrains.compose.resources.stringResource

private const val SOURCE_PICKER_TIMEOUT_MS = 30_000L

/** What [DownloadSourcePickerDialog] picks a source for, and what it does with the chosen one. */
internal class DownloadSourcePickerTarget(
    val label: String,
    val contentType: String,
    val metaType: String,
    val metaId: String,
    val videoId: String,
    val season: Int?,
    val episode: Int?,
    val isCurrent: (StreamItem) -> Boolean,
    val download: (StreamItem) -> DownloadEnqueueResult,
)

/** Whether this download came from [stream]. */
internal fun DownloadItem.isFrom(stream: StreamItem): Boolean =
    providerAddonId == stream.addonId && streamTitle == stream.streamLabel && streamSubtitle == stream.streamSubtitle

internal fun DownloadItem.sourcePickerTarget() = DownloadSourcePickerTarget(
    label = listOfNotNull(title, episodeCode()).joinToString(" "),
    contentType = contentType,
    metaType = parentMetaType,
    metaId = parentMetaId,
    videoId = videoId,
    season = seasonNumber,
    episode = episodeNumber,
    isCurrent = ::isFrom,
    download = { DownloadsRepository.replaceSource(this, it) },
)

internal fun DownloadPreparation.sourcePickerTarget() = DownloadSourcePickerTarget(
    label = listOfNotNull(meta.name, item.episode.title.takeUnless { target.isSingleTitle }).joinToString(DownloadTextSeparator),
    contentType = meta.type,
    metaType = meta.type,
    metaId = meta.id,
    videoId = target.streamVideoId,
    season = target.season,
    episode = target.episode,
    isCurrent = { it == item.stream },
    download = { stream ->
        BatchDownloadQueuer.enqueue(this, stream).also { if (it.isSuccess) BatchDownloadQueuer.dismiss(id) }
    },
)

/** Looks up the sources of one title and downloads it from the one the user picks. */
@Composable
internal fun DownloadSourcePickerDialog(
    target: DownloadSourcePickerTarget,
    onDismiss: () -> Unit,
) {
    var attempt by remember { mutableIntStateOf(0) }
    var streams by remember { mutableStateOf<List<StreamItem>?>(null) }
    var busyStream by remember { mutableStateOf<StreamItem?>(null) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(attempt) {
        streams = null
        streams = withContext(Dispatchers.Default) {
            runCatchingUnlessCancelled {
                StreamSourceLoader.loadStreams(
                    type = target.contentType,
                    videoId = target.videoId,
                    season = target.season,
                    episode = target.episode,
                    embeddedStreams = MetaDetailsRepository.peek(target.metaType, target.metaId)
                        ?.findEmbeddedStreams(target.videoId)
                        .orEmpty(),
                    timeoutMs = SOURCE_PICKER_TIMEOUT_MS,
                ).filter { it.canBeDownloaded() }
            }.getOrElse { emptyList() }
        }
    }

    DialogSurface(
        scrollContent = false,
        onDismissRequest = onDismiss,
        title = stringResource(Res.string.downloads_choose_source_title),
        message = target.label,
    ) {
        val loaded = streams
        when {
            loaded == null -> Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 32.dp),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator()
            }
            loaded.isEmpty() -> Text(
                text = stringResource(Res.string.downloads_no_sources),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            else -> DownloadSourceList(
                streams = loaded,
                isCurrent = target.isCurrent,
                busyStream = busyStream,
                onSelect = { stream ->
                    busyStream = stream
                    errorMessage = null
                    scope.launch {
                        val error = when (val resolution = DownloadSourceResolver.resolve(stream, target.season, target.episode)) {
                            is DownloadSourceResolution.Failed -> resolution.message
                            is DownloadSourceResolution.Ready ->
                                target.download(resolution.stream).takeUnless { it.isSuccess }?.toastMessage()
                        }
                        busyStream = null
                        // Stay open after an error, so the next source is one tap away.
                        if (error == null) onDismiss() else errorMessage = error
                    }
                },
            )
        }
        errorMessage?.let {
            Text(text = it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }
        DialogButtons {
            DialogButton(
                text = stringResource(Res.string.action_cancel),
                onClick = onDismiss,
                style = DialogButtonStyle.Secondary,
            )
            if (loaded?.isEmpty() == true) {
                DialogButton(
                    text = stringResource(Res.string.action_retry),
                    onClick = { attempt++ },
                    style = DialogButtonStyle.Primary,
                )
            }
        }
    }
}
