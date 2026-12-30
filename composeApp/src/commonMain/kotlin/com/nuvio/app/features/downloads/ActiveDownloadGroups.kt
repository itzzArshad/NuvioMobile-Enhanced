package com.nuvio.app.features.downloads

/** The unfinished downloads of one title: a movie on its own, or the episodes of a show. */
internal data class ActiveDownloadGroup(
    val parentMetaId: String,
    val isShow: Boolean,
    val items: List<DownloadItem>,
) {
    val key: String get() = "active:${if (isShow) "show" else "movie"}:$parentMetaId"
    val title: String get() = items.first().title
}

/**
 * Unfinished downloads by title. The title with the most pressing item comes first, and the
 * episodes of a show stay in episode order, so rows do not jump about as their status changes.
 */
internal fun List<DownloadItem>.activeDownloadGroups(): List<ActiveDownloadGroup> =
    filter { it.status != DownloadStatus.Completed }
        .groupBy { it.isEpisode to it.parentMetaId }
        .map { (key, items) ->
            val (isShow, parentMetaId) = key
            ActiveDownloadGroup(
                parentMetaId = parentMetaId,
                isShow = isShow,
                items = items.sortedForSeriesDownloads(),
            )
        }
        .sortedWith(
            compareBy<ActiveDownloadGroup> { group -> group.items.minOf { it.status.urgency } }
                .thenBy { group -> group.items.minOf { it.createdAtEpochMs } },
        )

/** What is happening now comes first, then what needs attention, then what is waiting. */
private val DownloadStatus.urgency: Int
    get() = when (this) {
        DownloadStatus.Downloading -> 0
        DownloadStatus.Failed -> 1
        DownloadStatus.Paused -> 2
        DownloadStatus.Queued, DownloadStatus.Completed -> 3
    }

/** The downloads the page offers for selection: those of [showId], or every unfinished one on the main page. */
internal fun List<DownloadItem>.selectableDownloadIds(showId: String?): Set<String> =
    filter { item ->
        if (showId == null) item.status != DownloadStatus.Completed else item.isEpisode && item.parentMetaId == showId
    }.mapTo(linkedSetOf()) { it.id }

/** Deselects [ids] when all of them are selected; otherwise selects the rest of them. */
internal fun Set<String>.toggleAll(ids: Collection<String>): Set<String> =
    if (containsAll(ids)) this - ids.toSet() else this + ids
