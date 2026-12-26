package com.nuvio.app.features.downloads

import com.nuvio.app.features.debrid.DirectDebridPlaybackResolver
import com.nuvio.app.features.p2p.P2pSettingsRepository
import com.nuvio.app.features.streams.SmartStreamInfo
import com.nuvio.app.features.streams.SmartStreamQuality
import com.nuvio.app.features.streams.StreamItem
import com.nuvio.app.features.streams.releaseGroupOf

/**
 * The source among [candidates] that is the same release as [reference] for another episode.
 *
 * It must come from the same add-on. A shared binge group, which add-ons set on the episodes of
 * one release, is the surest sign; otherwise the resolution must be the same. Of several such
 * sources, the one that shares the most other traits wins, and ties keep the input order.
 */
internal fun findMatchingSource(reference: StreamItem, candidates: List<StreamItem>): StreamItem? {
    val sameAddon = candidates.filter { it.addonId == reference.addonId }
    val wanted = SmartStreamQuality.cached(reference)
    val group = reference.bingeGroupOrNull()
    val matches = sameAddon.filter { group != null && it.bingeGroupOrNull() == group }.ifEmpty {
        sameAddon.filter { candidate ->
            if (wanted.resolution == null) {
                candidate.streamLabel == reference.streamLabel
            } else {
                SmartStreamQuality.cached(candidate).resolution == wanted.resolution
            }
        }
    }
    val releaseGroup = reference.releaseGroup()
    return matches.maxByOrNull { candidate ->
        val sameReleaseGroup = releaseGroup != null && releaseGroup.equals(candidate.releaseGroup(), ignoreCase = true)
        (if (sameReleaseGroup) RELEASE_GROUP_SCORE else 0) + sharedTraits(wanted, SmartStreamQuality.cached(candidate))
    }
}

private const val RELEASE_GROUP_SCORE = 10

private fun sharedTraits(wanted: SmartStreamInfo, candidate: SmartStreamInfo): Int = listOf(
    wanted.resolution == candidate.resolution,
    wanted.source == candidate.source,
    wanted.codec == candidate.codec,
    wanted.hdr == candidate.hdr,
    wanted.languages == candidate.languages,
    wanted.instant == candidate.instant,
).count { it }

private fun StreamItem.bingeGroupOrNull(): String? = behaviorHints.bingeGroup?.trim()?.takeIf { it.isNotEmpty() }

private fun StreamItem.releaseGroup(): String? =
    behaviorHints.filename?.takeIf { it.isNotBlank() }?.let(::releaseGroupOf)

/** Whether choosing this source can lead to a download, directly or after resolving its link. */
internal fun StreamItem.canBeDownloaded(): Boolean =
    behaviorHints.clearKeys == null && (
        isDownloadableDirectUrl(playableDirectUrl) ||
            needsServerPreparation ||
            DirectDebridPlaybackResolver.shouldResolveToPlayableStream(this) ||
            canBeDownloadedFromPeers()
        )

/** Whether this is a torrent that Nuvio may download from other peers itself. */
internal fun StreamItem.canBeDownloadedFromPeers(): Boolean {
    if (playableDirectUrl != null || p2pInfoHash == null || !P2pSettingsRepository.isVisible) return false
    P2pSettingsRepository.ensureLoaded()
    return P2pSettingsRepository.uiState.value.p2pEnabled
}
