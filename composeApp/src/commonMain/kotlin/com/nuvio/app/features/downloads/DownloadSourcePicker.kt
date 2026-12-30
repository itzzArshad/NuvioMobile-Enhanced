package com.nuvio.app.features.downloads

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import com.nuvio.app.features.details.MetaDetails
import com.nuvio.app.features.details.MetaDetailsRepository
import com.nuvio.app.features.details.MetaVideo
import com.nuvio.app.features.details.findEmbeddedStreams
import com.nuvio.app.features.streams.AddonStreamGroup
import com.nuvio.app.features.streams.StreamItem
import com.nuvio.app.features.streams.StreamSourceLoader
import com.nuvio.app.features.streams.runCatchingUnlessCancelled
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val SOURCE_PICKER_TIMEOUT_MS = 30_000L

/** What [DownloadSourcePickerDialog] picks a source for, and what it does with the chosen one. */
internal class DownloadSourcePickerTarget(
    val heading: DownloadSourceHeading,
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
    heading = DownloadSourceHeading(
        title = title,
        logo = logo,
        background = background ?: poster,
        season = seasonNumber,
        episode = episodeNumber,
        episodeTitle = episodeTitle,
        episodeThumbnail = episodeThumbnail,
    ),
    contentType = contentType,
    metaType = parentMetaType,
    metaId = parentMetaId,
    videoId = videoId,
    season = seasonNumber,
    episode = episodeNumber,
    isCurrent = ::isFrom,
    download = { DownloadsRepository.replaceSource(this, it) },
)

internal fun MetaDetails.sourceHeading(video: MetaVideo, target: BatchEpisodeTarget) = DownloadSourceHeading(
    title = name,
    logo = logo,
    background = background ?: poster,
    season = target.season,
    episode = target.episode,
    episodeTitle = video.title,
    episodeThumbnail = video.thumbnail,
)

internal fun DownloadPreparation.sourcePickerTarget() = DownloadSourcePickerTarget(
    heading = meta.sourceHeading(item.episode, target),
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
    var groups by remember { mutableStateOf<List<AddonStreamGroup>>(emptyList()) }
    var isLoading by remember { mutableStateOf(true) }
    var busyStream by remember { mutableStateOf<StreamItem?>(null) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(attempt) {
        isLoading = true
        groups = emptyList()
        errorMessage = null
        // Shows sources as they arrive, like the source page of playback.
        val updates = Channel<List<AddonStreamGroup>>(Channel.CONFLATED)
        val display = launch {
            for (update in updates) groups = update
        }
        val loaded = withContext(Dispatchers.Default) {
            runCatchingUnlessCancelled {
                StreamSourceLoader.loadStreamGroups(
                    type = target.contentType,
                    videoId = target.videoId,
                    season = target.season,
                    episode = target.episode,
                    embeddedStreams = MetaDetailsRepository.peek(target.metaType, target.metaId)
                        ?.findEmbeddedStreams(target.videoId)
                        .orEmpty(),
                    timeoutMs = SOURCE_PICKER_TIMEOUT_MS,
                    onUpdate = { updates.trySend(it.downloadableGroups { stream -> stream.canBeDownloaded() }) },
                ).downloadableGroups { it.canBeDownloaded() }
            }.getOrElse { emptyList() }
        }
        display.cancel()
        groups = loaded
        isLoading = false
    }

    DownloadSourceScreen(
        heading = target.heading,
        groups = groups,
        isCurrent = target.isCurrent,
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
        onDismiss = onDismiss,
        isLoading = isLoading,
        busyStream = busyStream,
        errorMessage = errorMessage,
        onRefresh = { attempt++ },
    )
}
