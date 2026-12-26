package com.nuvio.app.features.downloads

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import platform.Foundation.NSUserDefaults

/**
 * What the app must remember about a transfer it gave to the system downloader. The system keeps
 * downloading after iOS ends the app, so a transfer can finish in a process that knows nothing
 * else about it. The record says where its file belongs and, once finished, how it ended.
 */
@Serializable
internal data class BackgroundTransferRecord(
    val fileName: String,
    val allowsCellular: Boolean,
    val localFileUri: String? = null,
    val totalBytes: Long? = null,
    val errorMessage: String? = null,
) {
    val isUnfinished: Boolean get() = localFileUri == null && errorMessage == null
}

/** Stored per device, not per profile: download ids are unique and tasks outlive profile switches. */
internal object BackgroundTransferRecords {
    private const val STORAGE_KEY = "downloads_background_transfers"

    private val lock = SynchronizedObject()
    private val json = Json { ignoreUnknownKeys = true }
    private var loaded: MutableMap<String, BackgroundTransferRecord>? = null

    operator fun get(downloadId: String): BackgroundTransferRecord? =
        synchronized(lock) { records()[downloadId] }

    operator fun set(downloadId: String, record: BackgroundTransferRecord) {
        synchronized(lock) {
            records()[downloadId] = record
            save()
        }
    }

    fun remove(downloadId: String) {
        synchronized(lock) {
            if (records().remove(downloadId) != null) save()
        }
    }

    private fun records(): MutableMap<String, BackgroundTransferRecord> = loaded ?: run {
        val stored = NSUserDefaults.standardUserDefaults.stringForKey(STORAGE_KEY)
        val decoded = stored?.let {
            runCatching { json.decodeFromString<Map<String, BackgroundTransferRecord>>(it) }.getOrNull()
        }
        decoded.orEmpty().toMutableMap().also { loaded = it }
    }

    private fun save() {
        NSUserDefaults.standardUserDefaults.setObject(json.encodeToString(records().toMap()), forKey = STORAGE_KEY)
    }
}
