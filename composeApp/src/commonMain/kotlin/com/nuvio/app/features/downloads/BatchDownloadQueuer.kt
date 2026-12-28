package com.nuvio.app.features.downloads

import com.nuvio.app.core.logging.InAppLogger
import com.nuvio.app.core.ui.NuvioToastController
import com.nuvio.app.features.details.MetaDetails
import com.nuvio.app.features.details.MetaVideo
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.streams.StreamItem
import com.nuvio.app.features.streams.runCatchingUnlessCancelled
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.batch_download_failed_multiple
import nuvio.composeapp.generated.resources.batch_download_failed_single
import nuvio.composeapp.generated.resources.downloads_source_unavailable
import org.jetbrains.compose.resources.getString

/** One planned episode (or a movie) with the source chosen for it. */
internal data class BatchQueueItem(
    val season: Int,
    val episode: MetaVideo,
    val stream: StreamItem,
)

/** A chosen source on its way to becoming a download, or that could not become one. */
internal data class DownloadPreparation(
    val meta: MetaDetails,
    val item: BatchQueueItem,
    val target: BatchEpisodeTarget,
    val errorMessage: String? = null,
) {
    val id: String get() = "${meta.id}|${target.season}|${target.episode}"
    val hasFailed: Boolean get() = errorMessage != null
}

/**
 * Turns the sources chosen in the batch download dialog into downloads: resolves debrid links
 * to direct ones, then enqueues each item, in the background.
 */
internal object BatchDownloadQueuer {
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate +
            CoroutineExceptionHandler { _, e -> InAppLogger.warn("Downloads/Batch", "Queue job failed: ${e.message}") },
    )

    /** Parent of every running queue job; replaced when queued work must stop. */
    private var queueJob = SupervisorJob()

    private val _preparations = MutableStateFlow<List<DownloadPreparation>>(emptyList())

    /** Sources being prepared, and those that failed until they are retried or dismissed. */
    val preparations: StateFlow<List<DownloadPreparation>> = _preparations.asStateFlow()

    fun queue(meta: MetaDetails, items: List<BatchQueueItem>) {
        prepare(items.map { DownloadPreparation(meta, it, meta.batchTargetFor(it.episode, it.season)) })
    }

    fun retry(preparation: DownloadPreparation) = prepare(listOf(preparation.copy(errorMessage = null)))

    fun dismiss(id: String) {
        _preparations.update { current -> current.filterNot { it.id == id } }
    }

    private fun prepare(preparations: List<DownloadPreparation>) {
        val newIds = preparations.mapTo(mutableSetOf()) { it.id }
        _preparations.update { current -> current.filterNot { it.id in newIds } + preparations }

        val startingProfileId = ProfileRepository.activeProfileId
        scope.launch(queueJob + Dispatchers.Default) {
            var failedCount = 0
            for (preparation in preparations) {
                if (ProfileRepository.activeProfileId != startingProfileId) return@launch
                val target = preparation.target
                val resolution = runCatchingUnlessCancelled {
                    DownloadSourceResolver.resolve(preparation.item.stream, target.season, target.episode)
                }.getOrElse { DownloadSourceResolution.Failed(getString(Res.string.downloads_source_unavailable)) }

                withContext(Dispatchers.Main) {
                    if (ProfileRepository.activeProfileId != startingProfileId) return@withContext
                    val error = when (resolution) {
                        is DownloadSourceResolution.Failed -> resolution.message
                        is DownloadSourceResolution.Ready ->
                            enqueue(preparation, resolution.stream).takeUnless { it.isSuccess }?.toastMessage()
                    }
                    if (error == null) {
                        dismiss(preparation.id)
                    } else {
                        InAppLogger.warn("Downloads/Batch", "Could not queue S${target.season}E${target.episode}: $error")
                        failedCount++
                        _preparations.update { current ->
                            current.map { if (it.id == preparation.id) it.copy(errorMessage = error) else it }
                        }
                    }
                }
            }
            if (failedCount > 0 && ProfileRepository.activeProfileId == startingProfileId) {
                val message = if (failedCount == 1) {
                    Res.string.batch_download_failed_single
                } else {
                    Res.string.batch_download_failed_multiple
                }
                withContext(Dispatchers.Main) { NuvioToastController.show(getString(message, failedCount)) }
            }
        }
    }

    /** Whether some chosen sources have yet to become downloads. */
    val isPreparing: Boolean
        get() = _preparations.value.any { !it.hasFailed }

    /** Waits for the sources that are being prepared now. */
    suspend fun awaitPrepared() {
        queueJob.children.toList().joinAll()
    }

    /** Stops queue work that hasn't finished, e.g. when the profile changes. */
    fun clearLocalState() {
        queueJob.cancel()
        queueJob = SupervisorJob()
        _preparations.value = emptyList()
    }

    /** Downloads [preparation]'s episode from [stream], whose link must already be resolved. */
    fun enqueue(preparation: DownloadPreparation, stream: StreamItem): DownloadEnqueueResult {
        val (meta, item, target) = preparation
        val episodeDetails = item.episode.takeUnless { target.isSingleTitle }
        return DownloadsRepository.enqueueFromStream(
            contentType = meta.type,
            videoId = target.streamVideoId,
            parentMetaId = meta.id,
            parentMetaType = meta.type,
            title = meta.name,
            logo = meta.logo,
            poster = meta.poster,
            background = meta.background,
            seasonNumber = target.season,
            episodeNumber = target.episode,
            episodeTitle = episodeDetails?.title,
            episodeThumbnail = episodeDetails?.thumbnail,
            stream = stream,
            showMeta = meta,
        )
    }
}
