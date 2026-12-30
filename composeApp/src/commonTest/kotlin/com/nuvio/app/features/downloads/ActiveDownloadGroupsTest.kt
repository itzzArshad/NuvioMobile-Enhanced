package com.nuvio.app.features.downloads

import kotlin.test.Test
import kotlin.test.assertEquals

class ActiveDownloadGroupsTest {
    private fun item(
        show: String,
        episode: Int?,
        status: DownloadStatus = DownloadStatus.Paused,
        season: Int? = if (episode == null) null else 1,
        createdAt: Long = 0,
    ) = DownloadItem(
        id = "$show-$season-$episode",
        contentType = if (episode == null) "movie" else "series",
        parentMetaId = show,
        parentMetaType = if (episode == null) "movie" else "series",
        videoId = "$show:$season:$episode",
        title = show,
        seasonNumber = season,
        episodeNumber = episode,
        streamTitle = "stream",
        providerName = "provider",
        sourceUrl = "https://example.test/video.mkv",
        fileName = "$show-$episode.mkv",
        status = status,
        createdAtEpochMs = createdAt,
        updatedAtEpochMs = 0,
    )

    private fun List<DownloadItem>.grouped() =
        activeDownloadGroups().map { group -> group.title to group.items.map { it.episodeNumber } }

    @Test fun `keeps the episodes of each show together`() {
        val items = listOf(
            item("Ekaki", 5, DownloadStatus.Failed),
            item("Single Papa", 2, createdAt = 1),
            item("Single Papa", 1, createdAt = 2),
            item("Ekaki", 2, createdAt = 3),
        )
        assertEquals(listOf("Ekaki" to listOf(2, 5), "Single Papa" to listOf(1, 2)), items.grouped())
    }

    @Test fun `the downloading title comes first`() {
        val items = listOf(item("Waiting", 1), item("Running", 1, DownloadStatus.Downloading, createdAt = 9))
        assertEquals(listOf("Running", "Waiting"), items.grouped().map { it.first })
    }

    @Test fun `leaves out completed downloads`() {
        val items = listOf(item("Show", 1, DownloadStatus.Completed), item("Show", 2), item("Done", 1, DownloadStatus.Completed))
        assertEquals(listOf("Show" to listOf<Int?>(2)), items.grouped())
    }

    @Test fun `orders seasons before episodes and keeps movies apart`() {
        val items = listOf(item("Show", 1, season = 2), item("Show", 9, season = 1), item("Movie", null, createdAt = 1))
        val groups = items.activeDownloadGroups()
        assertEquals(listOf(true, false), groups.map { it.isShow })
        assertEquals(listOf(1 to 9, 2 to 1), groups.first().items.map { it.seasonNumber to it.episodeNumber })
    }

    @Test fun `the main page offers unfinished downloads and a show page all its episodes`() {
        val items = listOf(item("A", 1, DownloadStatus.Completed), item("A", 2), item("B", 1), item("M", null))
        assertEquals(setOf("A-1-2", "B-1-1", "M-null-null"), items.selectableDownloadIds(showId = null))
        assertEquals(setOf("A-1-1", "A-1-2"), items.selectableDownloadIds(showId = "A"))
    }

    @Test fun `select all completes a partial selection and then clears it`() {
        val all = setOf("a", "b")
        assertEquals(all, setOf("a").toggleAll(all))
        assertEquals(emptySet(), all.toggleAll(all))
        assertEquals(setOf("other"), setOf("a", "b", "other").toggleAll(all))
    }
}
