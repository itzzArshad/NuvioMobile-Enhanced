package com.nuvio.app.features.downloads

import com.nuvio.app.features.streams.StreamBehaviorHints
import com.nuvio.app.features.streams.StreamItem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DownloadSourceMatchingTest {
    private fun source(
        filename: String,
        addonId: String = "addon:one",
        bingeGroup: String? = null,
        name: String = "One",
    ) = StreamItem(
        name = name,
        url = "https://example.com/$filename",
        addonName = "One",
        addonId = addonId,
        behaviorHints = StreamBehaviorHints(bingeGroup = bingeGroup, filename = filename),
    )

    @Test
    fun `prefers the shared binge group over a closer looking release`() {
        val reference = source("Show.S01E01.1080p.WEB-DL.x265-AAA.mkv", bingeGroup = "g1")
        val sameGroup = source("Show.S01E02.1080p.BluRay.x264-BBB.mkv", bingeGroup = "g1")
        val lookalike = source("Show.S01E02.1080p.WEB-DL.x265-AAA.mkv", bingeGroup = "g2")

        assertEquals(sameGroup, findMatchingSource(reference, listOf(lookalike, sameGroup)))
    }

    @Test
    fun `picks the same release group among sources with the same resolution`() {
        val reference = source("Show.S01E01.1080p.WEB-DL.x265-AAA.mkv")
        val other = source("Show.S01E02.1080p.WEB-DL.x265-BBB.mkv")
        val same = source("Show.S01E02.1080p.WEB-DL.x264-AAA.mkv")

        assertEquals(same, findMatchingSource(reference, listOf(other, same)))
    }

    @Test
    fun `falls back to the same resolution when the binge group is missing`() {
        val reference = source("Show.S01E01.720p.WEB-DL.x265-AAA.mkv", bingeGroup = "g1")
        val fullHd = source("Show.S01E02.1080p.WEB-DL.x265-AAA.mkv")
        val hd = source("Show.S01E02.720p.HDTV.x264-CCC.mkv")

        assertEquals(hd, findMatchingSource(reference, listOf(fullHd, hd)))
    }

    @Test
    fun `never matches another resolution or another add-on`() {
        val reference = source("Show.S01E01.1080p.WEB-DL.x265-AAA.mkv", bingeGroup = "g1")
        val candidates = listOf(
            source("Show.S01E02.2160p.WEB-DL.x265-AAA.mkv"),
            source("Show.S01E02.1080p.WEB-DL.x265-AAA.mkv", addonId = "addon:two", bingeGroup = "g1"),
        )

        assertNull(findMatchingSource(reference, candidates))
    }

    @Test
    fun `matches by name when no resolution is known`() {
        val reference = source("first.mkv", name = "Server A")
        val serverB = source("second.mkv", name = "Server B")
        val serverA = source("third.mkv", name = "Server A")

        assertEquals(serverA, findMatchingSource(reference, listOf(serverB, serverA)))
    }
}
