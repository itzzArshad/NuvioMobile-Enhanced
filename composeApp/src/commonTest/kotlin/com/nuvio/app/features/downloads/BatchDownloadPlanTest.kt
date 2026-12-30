package com.nuvio.app.features.downloads

import com.nuvio.app.features.details.MetaDetails
import com.nuvio.app.features.details.MetaVideo
import com.nuvio.app.features.streams.AddonStreamGroup
import com.nuvio.app.features.streams.StreamItem
import com.nuvio.app.features.streams.mergedByAddon
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BatchDownloadPlanTest {
    private fun video(season: Int, episode: Int) =
        MetaVideo(id = "show:$season:$episode", title = "E$episode", season = season, episode = episode)

    private fun planned(season: Int, vararg items: Pair<Int, EpisodePlanStatus>) = PlannedSeasonEpisodes(
        season = season,
        episodes = items.map { (episode, status) -> PlannedEpisodeItem(video(season, episode), status) },
    )

    private fun stream(addon: String, name: String) =
        StreamItem(name = name, url = "https://example.test/$name", addonName = addon, addonId = addon)

    @Test fun `picking one episode after all leaves only that episode`() {
        val loading = EpisodePlanStatus.Loading
        val plan = BatchDownloadPlan(
            meta = MetaDetails(id = "show", type = "series", name = "Show"),
            seasonPlans = mapOf(1 to planned(1, 1 to loading, 2 to EpisodePlanStatus.Ready, 3 to loading), 2 to planned(2, 1 to loading)),
            selectedEpisodeKeys = setOf(batchEpisodeKey(1, 2)),
        )
        val kept = plan.withoutDeselectedEpisodes()
        assertEquals(listOf<Int?>(2), kept.seasonPlans.getValue(1).episodes.map { it.episode.episode })
        assertTrue(kept.seasonPlans.getValue(2).episodes.isEmpty())
        assertTrue(plan.seasonPlans.getValue(1).isPlanning)
        assertFalse(kept.seasonPlans.getValue(1).isPlanning)
    }

    @Test fun `sources go back under their addon`() {
        val streams = listOf(stream("A", "1"), stream("B", "2"), stream("A", "3"))
        assertEquals(
            listOf("A" to listOf<String?>("1", "3"), "B" to listOf<String?>("2")),
            streams.groupedByAddon().map { group -> group.addonName to group.streams.map { it.name } },
        )
    }

    @Test fun `groups without downloadable sources only stay while searching`() {
        val groups = listOf(
            AddonStreamGroup("A", "A", listOf(stream("A", "yes"), stream("A", "no"))),
            AddonStreamGroup("B", "B", listOf(stream("B", "no"))),
            AddonStreamGroup("C", "C", emptyList(), isLoading = true),
        )
        val shown = groups.downloadableGroups { it.name == "yes" }
        assertEquals(listOf("A" to 1, "C" to 0), shown.map { it.addonName to it.streams.size })
    }

    @Test fun `an addon searches until its last source answers`() {
        val answered = AddonStreamGroup("P", "P", listOf(stream("P", "1")))
        val pending = AddonStreamGroup("P", "P", emptyList(), isLoading = true)
        val merged = listOf(answered, pending).mergedByAddon().single()
        assertEquals(1, merged.streams.size)
        assertTrue(merged.isLoading)
        assertFalse(listOf(answered, answered).mergedByAddon().single().isLoading)
    }
}
