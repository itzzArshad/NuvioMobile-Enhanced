package com.nuvio.app.features.downloads

import com.nuvio.app.features.debrid.DebridProviders
import com.nuvio.app.features.debrid.DebridSettingsRepository
import com.nuvio.app.features.debrid.DirectDebridPlayableResult
import com.nuvio.app.features.debrid.DirectDebridPlaybackResolver
import com.nuvio.app.features.debrid.toastMessage
import com.nuvio.app.features.servers.ServerStreams
import com.nuvio.app.features.servers.serverDownloadMessage
import com.nuvio.app.features.streams.StreamItem
import com.nuvio.app.features.streams.isResolverDependent
import kotlinx.coroutines.CancellationException
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.downloads_source_unavailable
import org.jetbrains.compose.resources.getString

internal sealed interface DownloadSourceResolution {
    data class Ready(val stream: StreamItem) : DownloadSourceResolution

    /** [message] is shown to the user. */
    data class Failed(val message: String) : DownloadSourceResolution
}

/** Turns a source the user chose into one a download can start from. */
internal object DownloadSourceResolver {
    suspend fun resolve(candidate: StreamItem, season: Int?, episode: Int?): DownloadSourceResolution {
        if (candidate.needsServerPreparation) {
            return try {
                DownloadSourceResolution.Ready(ServerStreams.prepareDownload(candidate))
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                DownloadSourceResolution.Failed(error.serverDownloadMessage())
            }
        }
        if (isDownloadableDirectUrl(candidate.playableDirectUrl)) return DownloadSourceResolution.Ready(candidate)

        if (DirectDebridPlaybackResolver.shouldResolveToPlayableStream(candidate)) {
            val resolved = DirectDebridPlaybackResolver.resolveToPlayableStream(candidate, season, episode)
            return if (resolved is DirectDebridPlayableResult.Success && isDownloadableDirectUrl(resolved.stream.playableDirectUrl)) {
                DownloadSourceResolution.Ready(resolved.stream)
            } else {
                DownloadSourceResolution.Failed(
                    resolved.takeUnless { it is DirectDebridPlayableResult.Success }?.toastMessage() ?: unavailableMessage(),
                )
            }
        }

        if (candidate.canBeDownloadedFromPeers()) return DownloadSourceResolution.Ready(candidate)
        if (candidate.isResolverDependent() && isDebridKeyMissing(candidate)) {
            DirectDebridPlayableResult.MissingApiKey.toastMessage()?.let { return DownloadSourceResolution.Failed(it) }
        }
        return DownloadSourceResolution.Failed(unavailableMessage())
    }

    private suspend fun unavailableMessage(): String = getString(Res.string.downloads_source_unavailable)

    private fun isDebridKeyMissing(candidate: StreamItem): Boolean {
        val settings = DebridSettingsRepository.snapshot()
        val providerId = DebridProviders.byId(candidate.clientResolve?.service)?.id ?: settings.activeResolverProviderId
        return settings.apiKeyFor(providerId).isBlank() || !settings.hasResolverProvider || !settings.canResolvePlayableLinks
    }
}
