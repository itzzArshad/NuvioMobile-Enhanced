package com.nuvio.app.core.i18n

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import nuvio.composeapp.generated.resources.*
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString

/**
 * Safe, cached accessor for string resources from NON-suspend / background code.
 *
 * Why this exists: on Kotlin/Native, `runBlocking { getString(...) }` spins up a
 * transient event loop bound to the current worker. When several of these run
 * concurrently (e.g. the parallel source / stream fetch during "change source"
 * or a batch download), one worker can be torn down while another coroutine is
 * still trying to schedule onto it. That throws
 * `IllegalStateException: Worker is already terminated`, which is uncaught and
 * aborts the app (SIGABRT). It was crashing repeatedly during source selection
 * on iOS.
 *
 * Fix: resolve each string ONCE with plain suspend getString (no runBlocking)
 * and cache the result. Call [ensureBlockingStringsWarmed] before any concurrent
 * fan-out so the hot path only ever reads the cache — zero runBlocking, so the
 * race can no longer happen there.
 */

private val cacheLock = SynchronizedObject()
private val cache = HashMap<StringResource, String>()

private val warmMutex = Mutex()
private var warmed = false

private fun cached(resource: StringResource): String? = synchronized(cacheLock) { cache[resource] }

private fun store(resource: StringResource, value: String) {
    synchronized(cacheLock) { cache[resource] = value }
}

/** No-arg string. A cache hit returns synchronously; a miss resolves once (no lock held across the call). */
fun blockingString(resource: StringResource): String {
    cached(resource)?.let { return it }
    val value = runBlocking { getString(resource) }
    store(resource, value)
    return value
}

/** Formatted string. Not cached (arguments vary); resolved on demand. */
fun blockingString(resource: StringResource, vararg formatArgs: Any): String =
    runBlocking { getString(resource, *formatArgs) }

/**
 * Resolve and cache every string used on concurrent code paths, sequentially and
 * with plain suspend getString (no runBlocking, no concurrency). Idempotent and
 * cheap after the first call. Call this before fanning out source/stream work.
 */
suspend fun ensureBlockingStringsWarmed() {
    if (warmed) return
    warmMutex.withLock {
        if (warmed) return
        for (resource in warmResources) {
            val value = runCatching { getString(resource) }.getOrNull() ?: continue
            store(resource, value)
        }
        warmed = true
    }
}

/** Strings reached from background parsing / the parallel source fetch (all no-arg). */
private val warmResources: List<StringResource> by lazy {
    listOf(
        Res.string.generic_addon,
        Res.string.generic_trailer,
        Res.string.generic_unknown,
        Res.string.source_embedded,
        Res.string.provider_downloaded,
        Res.string.cloud_stream_source,
        Res.string.streams_plugin_repository_fallback,
        Res.string.debrid_missing_api_key,
        Res.string.debrid_not_cached,
        Res.string.debrid_stream_stale,
        Res.string.debrid_resolve_failed,
        Res.string.rating_audience_score,
        Res.string.details_episode_badge_file,
        Res.string.person_role_creator,
        Res.string.person_role_director,
        Res.string.person_role_writer,
        Res.string.trakt_user_fallback,
        Res.string.download_failed,
        Res.string.servers_resume_row,
        Res.string.addons_error_enter_url,
        Res.string.collections_import_error_empty_json,
        Res.string.collections_tab_all,
        Res.string.settings_notifications_permission_disabled,
        Res.string.settings_debrid_template_default_format,
        Res.string.settings_debrid_template_original_format,
    )
}
