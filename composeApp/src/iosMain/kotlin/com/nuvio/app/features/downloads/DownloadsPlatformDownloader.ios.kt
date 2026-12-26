package com.nuvio.app.features.downloads

import platform.UIKit.UIApplicationWillEnterForegroundNotification
import platform.UIKit.UIApplicationDidEnterBackgroundNotification
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSLock
import platform.UIKit.UIBackgroundTaskInvalid
import kotlinx.atomicfu.locks.synchronized
import kotlinx.atomicfu.locks.SynchronizedObject
import com.nuvio.app.core.logging.InAppLogger
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.download_failed
import nuvio.composeapp.generated.resources.downloads_error_finalize_file_failed
import nuvio.composeapp.generated.resources.downloads_error_open_partial_file_failed
import nuvio.composeapp.generated.resources.downloads_error_partial_file_not_open
import nuvio.composeapp.generated.resources.downloads_error_write_partial_file_failed
import nuvio.composeapp.generated.resources.network_request_failed_http
import org.jetbrains.compose.resources.getString
import platform.Foundation.NSDate
import platform.Foundation.NSError
import platform.Foundation.NSFileManager
import platform.Foundation.NSHTTPURLResponse
import platform.Foundation.NSHomeDirectory
import platform.Foundation.NSMutableURLRequest
import platform.Foundation.NSData
import platform.Foundation.NSURLErrorCancelled
import platform.Foundation.NSURLErrorDomain
import platform.Foundation.NSURLSessionDownloadTaskResumeData
import platform.Foundation.dataWithContentsOfFile
import platform.Foundation.writeToFile
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSURL
import platform.Foundation.NSURLIsExcludedFromBackupKey
import platform.Foundation.NSURLRequestReloadIgnoringLocalCacheData
import platform.Foundation.NSURLSession
import platform.Foundation.NSURLSessionConfiguration
import platform.Foundation.NSURLSessionDownloadDelegateProtocol
import platform.Foundation.NSURLSessionDownloadTask
import platform.Foundation.NSURLResponse
import platform.Foundation.NSURLSessionDataDelegateProtocol
import platform.Foundation.NSURLSessionDataTask
import platform.Foundation.NSURLSessionTask
import platform.Foundation.NSURLSessionTaskStateRunning
import platform.Foundation.NSURLSessionTaskStateSuspended
import platform.Foundation.setHTTPMethod
import platform.Foundation.setValue
import platform.Foundation.timeIntervalSince1970
import platform.Foundation.valueForHTTPHeaderField
import platform.UIKit.UIApplication
import platform.UIKit.UIApplicationDidBecomeActiveNotification
import platform.UIKit.UIApplicationState
import platform.UIKit.UIApplicationWillResignActiveNotification
import platform.posix.FILE
import platform.posix.fclose
import platform.posix.fflush
import platform.posix.fopen
import platform.posix.fread
import platform.posix.fwrite
import platform.darwin.NSObject
import platform.darwin.DISPATCH_TIME_NOW
import platform.darwin.dispatch_after
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import platform.darwin.dispatch_time

private const val BACKGROUND_SESSION_IDENTIFIER = "com.nuvio.app.downloads"
private const val DOWNLOAD_RESOURCE_TIMEOUT_SECONDS = 24.0 * 60.0 * 60.0
private const val LEGACY_DOWNLOAD_REQUEST_TIMEOUT_SECONDS = 30.0
private const val MAX_ATTEMPTS_WITHOUT_PROGRESS = 2
private const val RETRY_DELAY_MS = 2_000L
private const val ADOPTION_GRACE_NANOSECONDS = 3_000_000_000L
private const val TORRENT_DOWNLOAD_REQUEST_TIMEOUT_SECONDS = 5.0 * 60.0
private const val PROGRESS_MIN_INTERVAL_SECONDS = 0.5
private const val PROGRESS_MIN_BYTE_DELTA = 512L * 1024L

private val backgroundSessionCompletionHandlers = mutableMapOf<String, () -> Unit>()

/**
 * Addon subtitles are fetched alongside the video. The download itself runs on a background
 * NSURLSession with no coroutine of its own, so the subtitle fetch gets a scope here and is
 * tracked per download so cancelling the download cancels it too.
 */
private val subtitlePreparationScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
private val subtitleJobsLock = SynchronizedObject()
private val subtitlePreparationJobs = mutableMapOf<String, Job>()

@OptIn(ExperimentalForeignApi::class)
private fun prepareDownloadSubtitles(downloadId: String, request: DownloadPlatformRequest) {
    cancelDownloadSubtitles(downloadId)
    val destinationUri = resolveDownloadsBaseDirectory().withAccess { downloadsDirectory ->
        NSURL.fileURLWithPath("$downloadsDirectory/${request.destinationFileName}").absoluteString
    } ?: return
    val job = subtitlePreparationScope.launch {
        try {
            DownloadSubtitles.prepare(request.item, destinationUri)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Throwable) {
            // Bundled subtitles are best effort; never fail the video download over them.
        }
    }
    synchronized(subtitleJobsLock) { subtitlePreparationJobs[downloadId] = job }
    job.invokeOnCompletion {
        synchronized(subtitleJobsLock) {
            if (subtitlePreparationJobs[downloadId] === job) subtitlePreparationJobs.remove(downloadId)
        }
    }
}

private fun cancelDownloadSubtitles(downloadId: String) {
    synchronized(subtitleJobsLock) { subtitlePreparationJobs.remove(downloadId) }?.cancel()
}

fun handleDownloadsBackgroundEvents(
    identifier: String,
    completionHandler: () -> Unit,
) {
    backgroundSessionCompletionHandlers[identifier] = completionHandler
    IosBackgroundDownloadCoordinator.ensureSessionCreated()
}

private val hybridHandlesLock = SynchronizedObject()
private val hybridHandles = mutableMapOf<String, HybridDownloadsTaskHandle>()
private var downloadsBackgroundTaskId: ULong = UIBackgroundTaskInvalid

private fun registerHybridHandle(handle: HybridDownloadsTaskHandle) {
    synchronized(hybridHandlesLock) { hybridHandles[handle.downloadId] = handle }
}

private fun unregisterHybridHandle(handle: HybridDownloadsTaskHandle) {
    synchronized(hybridHandlesLock) {
        if (hybridHandles[handle.downloadId] === handle) hybridHandles.remove(handle.downloadId)
    }
}

private fun currentHandles(): List<HybridDownloadsTaskHandle> =
    synchronized(hybridHandlesLock) { hybridHandles.values.toList() }

private fun handlesRunningInApp(): List<HybridDownloadsTaskHandle> = currentHandles().filter { it.isRunningInApp }

private var isLeavingForeground = false
private var hasEnteredBackground = false
private val torrentsPausedForBackground = mutableSetOf<String>()

/** Whether a transfer that starts now must already run without the app. */
private fun startsInSystemDownloader(): Boolean = backgroundDownloadsEnabled() &&
    (isLeavingForeground || UIApplication.sharedApplication.applicationState == UIApplicationState.UIApplicationStateBackground)

/**
 * The app is about to leave the screen. Everything goes to the system downloader now, queued
 * downloads included: iOS postpones transfers that start once the app is in the background, and
 * a suspended app can't start the next one in the queue.
 */
private fun handOffForLeavingForeground() {
    if (isLeavingForeground) return
    isLeavingForeground = true
    hasEnteredBackground = false
    if (!backgroundDownloadsEnabled()) return
    val handles = handlesRunningInApp().filterNot { it.isTorrent }
    InAppLogger.info("Downloads/iOS", "App leaves the foreground, handing off ${handles.size} in-app download(s)")
    handles.forEach { it.handOffToBackgroundSession() }
    DownloadsRepository.startQueuedDownloadsForBackground()
    finishPreparingInBackground()
}

private fun returnToForeground() {
    if (!isLeavingForeground) return
    isLeavingForeground = false
    // Control Center or an alert covers the app only for a moment; go on in the app as before.
    if (!hasEnteredBackground) currentHandles().forEach { it.returnToApp() }
    hasEnteredBackground = false
    DownloadsRepository.onReturnedFromBackground()
    val torrents = torrentsPausedForBackground.toList()
    torrentsPausedForBackground.clear()
    if (torrents.isNotEmpty()) DownloadsRepository.resumeDownloads(torrents)
}

/**
 * Best effort: uses the few seconds iOS allows after leaving to finish subtitle downloads, and to
 * turn chosen episodes whose links are still being prepared into downloads.
 */
private fun finishPreparingInBackground() {
    val jobs = synchronized(subtitleJobsLock) { subtitlePreparationJobs.values.toList() }
    if (jobs.isEmpty() && !BatchDownloadQueuer.isPreparing) return
    val application = UIApplication.sharedApplication
    var taskId = UIBackgroundTaskInvalid
    val end = {
        if (taskId != UIBackgroundTaskInvalid) application.endBackgroundTask(taskId)
        taskId = UIBackgroundTaskInvalid
    }
    taskId = application.beginBackgroundTaskWithName("NuvioDownloadPreparation") { end() }
    subtitlePreparationScope.launch {
        BatchDownloadQueuer.awaitPrepared()
        dispatch_async(dispatch_get_main_queue()) {
            if (isLeavingForeground) DownloadsRepository.startQueuedDownloadsForBackground()
        }
        jobs.joinAll()
        dispatch_async(dispatch_get_main_queue()) { end() }
    }
}

fun pauseDownloadsForAppBackground() {
    hasEnteredBackground = true
    currentHandles().forEach { it.keepInBackgroundSession() }
    if (handlesRunningInApp().isEmpty()) return
    if (backgroundDownloadsEnabled()) {
        moveInAppDownloadsOffForSuspension()
        return
    }
    if (downloadsBackgroundTaskId != UIBackgroundTaskInvalid) return
    val application = UIApplication.sharedApplication
    val taskId = application.beginBackgroundTaskWithName("NuvioDownloadsHandoff") {
        moveInAppDownloadsOffForSuspension()
        endDownloadsBackgroundTask()
    }
    if (taskId == UIBackgroundTaskInvalid) {
        moveInAppDownloadsOffForSuspension()
        return
    }
    downloadsBackgroundTaskId = taskId
}

private var appLifecycleObserversInstalled = false

private fun ensureAppLifecycleObservers() {
    if (appLifecycleObserversInstalled) return
    appLifecycleObserversInstalled = true
    val center = NSNotificationCenter.defaultCenter
    val observe = { name: String?, action: () -> Unit ->
        center.addObserverForName(name, null, NSOperationQueue.mainQueue) { _ -> action() }
        Unit
    }
    observe(UIApplicationWillResignActiveNotification, ::handOffForLeavingForeground)
    observe(UIApplicationDidEnterBackgroundNotification, ::pauseDownloadsForAppBackground)
    observe(UIApplicationWillEnterForegroundNotification, ::resumeDownloadsForAppForeground)
    observe(UIApplicationDidBecomeActiveNotification, ::returnToForeground)
}

fun resumeDownloadsForAppForeground() {
    endDownloadsBackgroundTask()
}

private fun endDownloadsBackgroundTask() {
    val taskId = downloadsBackgroundTaskId
    if (taskId == UIBackgroundTaskInvalid) return
    downloadsBackgroundTaskId = UIBackgroundTaskInvalid
    UIApplication.sharedApplication.endBackgroundTask(taskId)
}

private fun moveInAppDownloadsOffForSuspension() {
    val handles = handlesRunningInApp()
    if (handles.isEmpty()) return
    if (backgroundDownloadsEnabled()) {
        handles.forEach { it.handOffToBackgroundSession() }
    } else {
        DownloadsRepository.pauseActiveDownloads()
    }
}

private fun backgroundDownloadsEnabled(): Boolean {
    DownloadsSettingsRepository.ensureLoaded()
    return DownloadsSettingsRepository.backgroundDownloads.value
}

private fun hasResumeData(fileName: String): Boolean =
    NSFileManager.defaultManager.fileExistsAtPath(resumeDataPath(fileName, cellular = true)) ||
        NSFileManager.defaultManager.fileExistsAtPath(resumeDataPath(fileName, cellular = false))

@OptIn(ExperimentalForeignApi::class)
internal actual object DownloadsPlatformDownloader {
    // A running task's bytes live only in its resume data, which carries the task's cellular rule.
    // So a transfer started under Wi-Fi-only stays Wi-Fi-only until it finishes, even after mobile
    // data is allowed; restarting it under the new rule would discard its progress.
    actual val restartKeepsProgress: Boolean
        get() = true

    actual fun start(
        request: DownloadPlatformRequest,
        onProgress: (downloadedBytes: Long, totalBytes: Long?) -> Unit,
        onSuccess: (localFileUri: String, totalBytes: Long?) -> Unit,
        onFailure: (message: String) -> Unit,
        onPaused: () -> Unit,
        onQueued: () -> Unit,
    ): DownloadsTaskHandle {
        ensureAppLifecycleObservers()
        prepareDownloadSubtitles(request.item.id, request)
        lateinit var handle: HybridDownloadsTaskHandle
        val callbacks = DownloadCallbacks(
            onProgress = onProgress,
            onSuccess = { uri, total ->
                unregisterHybridHandle(handle)
                onSuccess(uri, total)
            },
            onFailure = { message ->
                unregisterHybridHandle(handle)
                onFailure(message)
            },
        )
        handle = HybridDownloadsTaskHandle(request.item.id, request, callbacks)
        registerHybridHandle(handle)
        handle.start()
        return handle
    }

    actual fun continuesWithoutApp(item: DownloadItem): Boolean =
        BackgroundTransferRecords[item.id]?.isUnfinished == true

    actual fun restoreItem(item: DownloadItem): DownloadItem {
        if (item.status != DownloadStatus.Downloading) return item
        val record = BackgroundTransferRecords[item.id]
        // The file only gets its final name once it is complete, so finding it is proof enough.
        val finishedUri = resolveLocalFileUri(record?.localFileUri, item.fileName)
        return when {
            finishedUri != null -> {
                BackgroundTransferRecords.remove(item.id)
                val size = record?.totalBytes ?: finishedUri.toLocalPath()?.let(::fileSizeOrNull)
                item.copy(
                    status = DownloadStatus.Completed,
                    localFileUri = finishedUri,
                    downloadedBytes = size ?: item.downloadedBytes,
                    totalBytes = size ?: item.totalBytes,
                    errorMessage = null,
                )
            }
            record?.errorMessage != null -> {
                BackgroundTransferRecords.remove(item.id)
                item.copy(status = DownloadStatus.Failed, errorMessage = record.errorMessage)
            }
            record != null && record.isUnfinished -> item
            backgroundDownloadsEnabled() -> item.copy(status = DownloadStatus.Queued, errorMessage = null)
            else -> item.copy(status = DownloadStatus.Paused, errorMessage = null)
        }
    }

    actual fun pauseRestoredItem(item: DownloadItem) = Unit

    actual fun clearUnfinishedTransfers() = Unit

    actual fun removeFile(localFileUri: String?): Boolean {
        if (localFileUri.isNullOrBlank()) return false
        return resolveDownloadsBaseDirectory().withAccess { downloadsDirectory ->
            val path = localFileUri.toLocalPath() ?: return@withAccess false
            if (NSFileManager.defaultManager.fileExistsAtPath(path)) {
                return@withAccess removePathIfExists(path)
            }

            val fileName = path.substringAfterLast('/').takeIf { it.isNotBlank() } ?: return@withAccess false
            removePathIfExists("$downloadsDirectory/$fileName")
        }
    }

    actual fun removePartialFile(destinationFileName: String): Boolean =
        resolveDownloadsBaseDirectory().withAccess { downloadsDirectory ->
            val destinationPath = "$downloadsDirectory/$destinationFileName"
            NSURL.fileURLWithPath(destinationPath).absoluteString?.let { uri ->
                DownloadSubtitleStorage(uri).remove()
            }
            IosBackgroundDownloadCoordinator.discardResumeData(destinationFileName)
            removePathIfExists("$destinationPath.part")
        }

    actual fun resolveLocalFileUri(localFileUri: String?, destinationFileName: String): String? =
        resolveDownloadsBaseDirectory().withAccess { downloadsDirectory ->
            localFileUri?.toLocalPath()
                ?.takeIf { NSFileManager.defaultManager.fileExistsAtPath(it) }
                ?.let { path ->
                    return@withAccess NSURL.fileURLWithPath(path).absoluteString ?: "file://$path"
                }

            val fileName = destinationFileName.trim().takeIf { it.isNotBlank() }
                ?: localFileUri?.toLocalPath()?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
                ?: return@withAccess null
            val currentPath = "$downloadsDirectory/$fileName"
            if (NSFileManager.defaultManager.fileExistsAtPath(currentPath)) {
                NSURL.fileURLWithPath(currentPath).absoluteString ?: "file://$currentPath"
            } else {
                null
            }
        }

    actual fun openDownloadsDirectory(): Boolean =
        resolveDownloadsBaseDirectory().withAccess { downloadsDirectory ->
            val fileUrl = NSURL.fileURLWithPath(downloadsDirectory).absoluteString
                ?.takeIf { it.startsWith("file://") }
                ?: return@withAccess false
            val url = NSURL(string = "shareddocuments://" + fileUrl.removePrefix("file://"))
            val application = UIApplication.sharedApplication
            if (!application.canOpenURL(url)) return@withAccess false

            application.openURL(
                url = url,
                options = emptyMap<Any?, Any>(),
                completionHandler = null,
            )
            true
        }
}

private class HybridDownloadsTaskHandle(
    val downloadId: String,
    private val request: DownloadPlatformRequest,
    private val callbacks: DownloadCallbacks,
) : DownloadsTaskHandle {
    private var inApp: LegacyDownloadsTaskHandle? = null
    private var wasJustHandedOff = false
    private var isCancelled = false

    val isRunningInApp: Boolean
        get() = inApp != null

    val isTorrent: Boolean
        get() = request.item.torrentSource != null

    fun start() {
        when {
            isTorrent -> startInApp()
            IosBackgroundDownloadCoordinator.isTracking(downloadId) -> startInBackgroundSession()
            BackgroundTransferRecords[downloadId]?.isUnfinished == true ->
                IosBackgroundDownloadCoordinator.adopt(downloadId, request, callbacks) {
                    if (!isCancelled) startAnew()
                }
            else -> startAnew()
        }
    }

    private fun startAnew() {
        if (hasResumeData(request.destinationFileName) || startsInSystemDownloader()) {
            startInBackgroundSession()
        } else {
            startInApp()
        }
    }

    private fun startInApp() {
        inApp = startLegacyDownload(request, callbacks.onProgress, callbacks.onSuccess, callbacks.onFailure)
    }

    private fun startInBackgroundSession() {
        IosBackgroundDownloadCoordinator.startOrResume(downloadId, request, callbacks)
    }

    fun handOffToBackgroundSession() {
        if (isTorrent) {
            // Peers need a running app; the download goes on by itself when the app is back.
            torrentsPausedForBackground += downloadId
            DownloadsRepository.pauseDownload(downloadId)
            return
        }
        val current = inApp ?: return
        inApp = null
        wasJustHandedOff = true
        current.stopForHandoff()
        InAppLogger.info("Downloads/iOS", "Continuing download $downloadId in the background session")
        startInBackgroundSession()
    }

    /** Undoes a handoff made moments ago; the app's own partial file has nearly everything. */
    fun returnToApp() {
        if (!wasJustHandedOff || isCancelled) return
        wasJustHandedOff = false
        IosBackgroundDownloadCoordinator.abandon(downloadId)
        startInApp()
    }

    fun keepInBackgroundSession() {
        wasJustHandedOff = false
    }

    override fun cancel() {
        isCancelled = true
        unregisterHybridHandle(this)
        cancelDownloadSubtitles(downloadId)
        inApp?.cancel()
        inApp = null
        IosBackgroundDownloadCoordinator.cancelDownload(downloadId)
    }
}

private class DownloadCallbacks(
    val onProgress: (downloadedBytes: Long, totalBytes: Long?) -> Unit,
    val onSuccess: (localFileUri: String, totalBytes: Long?) -> Unit,
    val onFailure: (message: String) -> Unit,
)

/** Bookkeeping for one transfer in the system downloader, alive only as long as this process is. */
private class ActiveDownload(
    val request: DownloadPlatformRequest,
    /** Null while looking for a task that an earlier run of the app started. */
    var taskIdentifier: ULong?,
    var callbacks: DownloadCallbacks?,
    /** The cellular rule this transfer runs under; resume data keeps it. */
    val allowsCellular: Boolean,
    val resumedFromData: Boolean = false,
    var hasReceivedData: Boolean = false,
    var retriedWithoutRange: Boolean = false,
    var lastProgressBytes: Long = -1L,
    var lastProgressTimestampSeconds: Double = 0.0,
)

@OptIn(ExperimentalForeignApi::class)
private val IosBackgroundDownloadCoordinator: IosBackgroundDownloadCoordinatorImpl by lazy {
    IosBackgroundDownloadCoordinatorImpl()
}

@OptIn(ExperimentalForeignApi::class)
private class IosBackgroundDownloadCoordinatorImpl : NSObject(), NSURLSessionDownloadDelegateProtocol {
    /** Guards the maps below: the app calls in on the main thread, the session on its own queue. */
    private val lock = SynchronizedObject()
    private var session: NSURLSession? = null
    private val activeDownloads = mutableMapOf<String, ActiveDownload>()
    private val tasksByDownloadId = mutableMapOf<String, NSURLSessionDownloadTask>()
    private val pendingPauses = mutableMapOf<String, PendingPause>()

    private class PendingPause(val fileName: String) {
        var discard: Boolean = false
        var deferredStart: (() -> Unit)? = null
    }

    fun ensureSessionCreated(): NSURLSession = synchronized(lock) {
        session?.let { return@synchronized it }
        DownloadsSettingsRepository.ensureLoaded()
        val configuration = NSURLSessionConfiguration.backgroundSessionConfigurationWithIdentifier(
            BACKGROUND_SESSION_IDENTIFIER,
        ).apply {
            timeoutIntervalForResource = DOWNLOAD_RESOURCE_TIMEOUT_SECONDS
            allowsCellularAccess = true // Each request carries the Wi-Fi-only rule; the session is created once.
            sessionSendsLaunchEvents = true
            discretionary = false
            // The whole queue is handed over when the app leaves the screen, so this is what keeps
            // the system from downloading every queued episode from one server at once.
            HTTPMaximumConnectionsPerHost =
                DownloadsSettingsRepository.concurrencyLimit(DownloadConcurrencyLimit.TotalDownloads).toLong()
        }
        NSURLSession.sessionWithConfiguration(
            configuration = configuration,
            delegate = this,
            delegateQueue = NSOperationQueue().apply { maxConcurrentOperationCount = 1 },
        ).also { session = it }
    }

    fun startOrResume(
        downloadId: String,
        request: DownloadPlatformRequest,
        callbacks: DownloadCallbacks?,
        ignorePartialFile: Boolean = false,
    ) {
        val isHandled = synchronized(lock) {
            val existing = activeDownloads[downloadId]
            val pending = pendingPauses[downloadId]
            when {
                existing != null -> {
                    existing.callbacks = callbacks ?: existing.callbacks
                    true
                }
                pending != null -> {
                    pending.deferredStart = { startOrResume(downloadId, request, callbacks, ignorePartialFile) }
                    true
                }
                else -> false
            }
        }
        if (isHandled) return

        if (ignorePartialFile) {
            removeResumeData(request.destinationFileName)
        } else {
            val resumed = takeResumeData(request.destinationFileName)
            if (resumed != null) {
                val (resumeData, allowsCellular) = resumed
                launchTask(
                    downloadId = downloadId,
                    task = ensureSessionCreated().downloadTaskWithResumeData(resumeData),
                    request = request,
                    callbacks = callbacks,
                    allowsCellular = allowsCellular,
                    resumedFromData = true,
                )
                return
            }
        }

        val resumeFromBytes = if (ignorePartialFile) 0L else partialFileBytes(request.destinationFileName)
        val nativeRequest = buildRequest(request, rangeStart = resumeFromBytes.takeIf { it > 0L })
        callbacks?.onProgress?.invoke(resumeFromBytes, null)
        launchTask(
            downloadId = downloadId,
            task = ensureSessionCreated().downloadTaskWithRequest(nativeRequest),
            request = request,
            callbacks = callbacks,
            allowsCellular = nativeRequest.allowsCellularAccess,
            resumedFromData = false,
            retriedWithoutRange = ignorePartialFile,
        )
    }

    private fun launchTask(
        downloadId: String,
        task: NSURLSessionDownloadTask,
        request: DownloadPlatformRequest,
        callbacks: DownloadCallbacks?,
        allowsCellular: Boolean,
        resumedFromData: Boolean,
        retriedWithoutRange: Boolean = false,
    ) {
        task.taskDescription = downloadId
        // Written before the task starts, so it can't finish without a record.
        BackgroundTransferRecords[downloadId] = BackgroundTransferRecord(request.destinationFileName, allowsCellular)
        synchronized(lock) {
            activeDownloads[downloadId] = ActiveDownload(
                request = request,
                taskIdentifier = task.taskIdentifier,
                callbacks = callbacks,
                allowsCellular = allowsCellular,
                resumedFromData = resumedFromData,
                retriedWithoutRange = retriedWithoutRange,
            )
            tasksByDownloadId[downloadId] = task
        }
        task.resume()
    }

    /**
     * Takes over a transfer that an earlier run of the app started. The system may still be
     * downloading it, or be about to report how it ended; when it does neither, [onMissing] runs.
     */
    fun adopt(
        downloadId: String,
        request: DownloadPlatformRequest,
        callbacks: DownloadCallbacks,
        onMissing: () -> Unit,
    ) {
        val entry = ActiveDownload(
            request = request,
            taskIdentifier = null,
            callbacks = callbacks,
            allowsCellular = BackgroundTransferRecords[downloadId]?.allowsCellular ?: mobileDataAllowed(),
        )
        synchronized(lock) { activeDownloads[downloadId] = entry }
        findSystemTask(downloadId) { task ->
            if (task != null) {
                val isCurrent = synchronized(lock) {
                    val current = activeDownloads[downloadId] === entry
                    if (current) {
                        entry.taskIdentifier = task.taskIdentifier
                        tasksByDownloadId[downloadId] = task
                    }
                    current
                }
                if (isCurrent) {
                    task.resume()
                    reportProgress(
                        downloadId = downloadId,
                        downloadedBytes = resumeOffset(task) + task.countOfBytesReceived,
                        totalBytes = task.countOfBytesExpectedToReceive.takeIf { it > 0L }?.let { resumeOffset(task) + it },
                    )
                }
                return@findSystemTask
            }
            // A finished task is no longer listed, but its result may still be on its way.
            dispatch_after(
                dispatch_time(DISPATCH_TIME_NOW, ADOPTION_GRACE_NANOSECONDS),
                dispatch_get_main_queue(),
            ) {
                val isMissing = synchronized(lock) {
                    val missing = activeDownloads[downloadId] === entry && entry.taskIdentifier == null
                    if (missing) activeDownloads.remove(downloadId)
                    missing
                }
                if (isMissing) {
                    InAppLogger.info("Downloads/iOS", "Background transfer $downloadId is gone, starting it again")
                    BackgroundTransferRecords.remove(downloadId)
                    onMissing()
                }
            }
        }
    }

    private fun findSystemTask(downloadId: String, onResult: (NSURLSessionDownloadTask?) -> Unit) {
        ensureSessionCreated().getTasksWithCompletionHandler { _, _, downloadTasks ->
            onResult(
                downloadTasks.orEmpty()
                    .filterIsInstance<NSURLSessionDownloadTask>()
                    .firstOrNull { task ->
                        task.taskDescription == downloadId &&
                            (task.state == NSURLSessionTaskStateRunning || task.state == NSURLSessionTaskStateSuspended)
                    },
            )
        }
    }

    /** Stops the transfer and keeps what the system can resume from. */
    fun cancelDownload(downloadId: String) {
        val record = BackgroundTransferRecords[downloadId]
        BackgroundTransferRecords.remove(downloadId)
        val (active, knownTask) = synchronized(lock) {
            activeDownloads.remove(downloadId) to tasksByDownloadId.remove(downloadId)
        }
        val fileName = active?.request?.destinationFileName ?: record?.fileName
        if (fileName == null) {
            knownTask?.cancel()
            return
        }
        val allowsCellular = active?.allowsCellular ?: record?.allowsCellular ?: mobileDataAllowed()
        val pending = PendingPause(fileName)
        synchronized(lock) { pendingPauses[downloadId] = pending }
        val stop: (NSURLSessionDownloadTask?) -> Unit = { task ->
            if (task == null) {
                finishPause(downloadId, pending, null, allowsCellular)
            } else {
                task.cancelByProducingResumeData { data -> finishPause(downloadId, pending, data, allowsCellular) }
            }
        }
        if (knownTask != null) stop(knownTask) else findSystemTask(downloadId, stop)
    }

    private fun finishPause(downloadId: String, pending: PendingPause, resumeData: NSData?, allowsCellular: Boolean) {
        dispatch_async(dispatch_get_main_queue()) {
            synchronized(lock) {
                if (pendingPauses[downloadId] === pending) pendingPauses.remove(downloadId)
            }
            if (!pending.discard) {
                if (resumeData != null) {
                    writeResumeData(pending.fileName, resumeData, allowsCellular)
                } else {
                    InAppLogger.warn(
                        "Downloads/iOS",
                        "The server of $downloadId gives no resume point; continuing from the part saved in the app",
                    )
                }
            }
            pending.deferredStart?.invoke()
        }
    }

    /** Drops a transfer that was handed over moments ago, so the app can go on from its own partial file. */
    fun abandon(downloadId: String) {
        BackgroundTransferRecords.remove(downloadId)
        val task = synchronized(lock) {
            activeDownloads.remove(downloadId)
            tasksByDownloadId.remove(downloadId)
        }
        task?.cancel()
    }

    fun isTracking(downloadId: String): Boolean = synchronized(lock) {
        activeDownloads.containsKey(downloadId) || pendingPauses.containsKey(downloadId)
    }

    fun discardResumeData(fileName: String) {
        synchronized(lock) {
            pendingPauses.values
                .filter { it.fileName == fileName }
                .forEach { it.discard = true }
        }
        removeResumeData(fileName)
    }

    /** The bookkeeping of [task], or null when the download was cancelled or has a newer task. */
    private fun activeFor(task: NSURLSessionTask): Pair<String, ActiveDownload>? {
        val downloadId = task.taskDescription ?: return null
        return synchronized(lock) {
            val active = activeDownloads[downloadId] ?: return@synchronized null
            if (active.taskIdentifier == null) {
                active.taskIdentifier = task.taskIdentifier
                (task as? NSURLSessionDownloadTask)?.let { tasksByDownloadId[downloadId] = it }
            }
            if (active.taskIdentifier == task.taskIdentifier) downloadId to active else null
        }
    }

    private fun forget(downloadId: String): ActiveDownload? = synchronized(lock) {
        tasksByDownloadId.remove(downloadId)
        activeDownloads.remove(downloadId)
    }

    private fun isKnown(downloadId: String): Boolean =
        synchronized(lock) { activeDownloads.containsKey(downloadId) || pendingPauses.containsKey(downloadId) }

    override fun URLSession(
        session: NSURLSession,
        downloadTask: NSURLSessionDownloadTask,
        didResumeAtOffset: Long,
        expectedTotalBytes: Long,
    ) {
        val (downloadId, active) = activeFor(downloadTask) ?: return
        // A task that began in the middle of the file must also continue from there. If the system
        // counted from the start instead, its bytes don't fit behind the app's partial file.
        val continuedAt = parseContentRangeStart(
            (downloadTask.response as? NSHTTPURLResponse)?.valueForHTTPHeaderField("Content-Range"),
        )
        if (continuedAt != null && continuedAt != resumeOffset(downloadTask) + didResumeAtOffset) {
            forget(downloadId)
            downloadTask.cancel()
            startOrResume(downloadId, active.request, active.callbacks)
            return
        }
        reportProgress(
            downloadId = downloadId,
            downloadedBytes = resumeOffset(downloadTask) + didResumeAtOffset,
            totalBytes = expectedTotalBytes.takeIf { it > 0L }?.let { resumeOffset(downloadTask) + it },
        )
    }

    override fun URLSession(
        session: NSURLSession,
        downloadTask: NSURLSessionDownloadTask,
        didWriteData: Long,
        totalBytesWritten: Long,
        totalBytesExpectedToWrite: Long,
    ) {
        val (downloadId, active) = activeFor(downloadTask) ?: return
        active.hasReceivedData = true
        reportProgress(
            downloadId = downloadId,
            downloadedBytes = resumeOffset(downloadTask) + totalBytesWritten,
            totalBytes = totalBytesExpectedToWrite.takeIf { it > 0L }
                ?.let { resumeOffset(downloadTask) + it },
        )
    }

    override fun URLSession(
        session: NSURLSession,
        downloadTask: NSURLSessionDownloadTask,
        didFinishDownloadingToURL: NSURL,
    ) {
        val downloadId = downloadTask.taskDescription ?: return
        val active = activeFor(downloadTask)?.second
        // With no bookkeeping but a record, the app was ended while the system went on downloading.
        val record = if (active == null && !isKnown(downloadId)) {
            BackgroundTransferRecords[downloadId]?.takeIf { it.isUnfinished }
        } else {
            null
        }
        val fileName = active?.request?.destinationFileName ?: record?.fileName
        if (fileName == null) {
            removePathIfExists(didFinishDownloadingToURL.path.orEmpty())
            return
        }

        val response = downloadTask.response as? NSHTTPURLResponse
        val statusCode = response?.statusCode?.toInt() ?: 200
        val contentRange = response?.valueForHTTPHeaderField("Content-Range")
        if (statusCode == 416) {
            if (partialFileBytes(fileName).let { it > 0L && it == parseContentRangeTotal(contentRange) }) {
                finish(downloadId, fileName, storeFinishedFile(fileName, receivedPath = null))
                return
            }
            removePartFile(fileName)
            forget(downloadId)
            BackgroundTransferRecords.remove(downloadId)
            if (active != null && !active.retriedWithoutRange) {
                startOrResume(downloadId, active.request, active.callbacks, ignorePartialFile = true)
            } else {
                active?.callbacks?.onFailure?.invoke(httpFailureMessage(statusCode))
            }
            return
        }

        val result = if (statusCode in 200..299) {
            storeFinishedFile(
                fileName = fileName,
                receivedPath = didFinishDownloadingToURL.path.orEmpty(),
                appendAt = if (statusCode == 206) resumeOffset(downloadTask) else 0L,
                expectedTotal = if (statusCode == 206) parseContentRangeTotal(contentRange) else null,
            )
        } else {
            StoredFile.Failed(httpFailureMessage(statusCode))
        }
        finish(downloadId, fileName, result)
    }

    private fun httpFailureMessage(statusCode: Int): String =
        runBlocking { getString(Res.string.network_request_failed_http, statusCode) }

    private fun finish(downloadId: String, fileName: String, result: StoredFile) {
        val callbacks = forget(downloadId)?.callbacks
        if (callbacks != null) {
            BackgroundTransferRecords.remove(downloadId)
            when (result) {
                is StoredFile.Stored -> callbacks.onSuccess(result.localFileUri, result.totalBytes)
                is StoredFile.Failed -> callbacks.onFailure(result.message)
            }
            return
        }
        // Nobody is listening in this process; the downloads list reads this when it loads.
        val cellular = BackgroundTransferRecords[downloadId]?.allowsCellular ?: false
        BackgroundTransferRecords[downloadId] = when (result) {
            is StoredFile.Stored -> BackgroundTransferRecord(
                fileName = fileName,
                allowsCellular = cellular,
                localFileUri = result.localFileUri,
                totalBytes = result.totalBytes,
            )
            is StoredFile.Failed -> BackgroundTransferRecord(fileName, cellular, errorMessage = result.message)
        }
    }

    override fun URLSession(
        session: NSURLSession,
        task: NSURLSessionTask,
        didCompleteWithError: NSError?,
    ) {
        if (didCompleteWithError == null) return
        val downloadId = task.taskDescription ?: return
        val newResumeData = didCompleteWithError.userInfo[NSURLSessionDownloadTaskResumeData] as? NSData
        val active = activeFor(task)?.second
        if (active == null) {
            if (isKnown(downloadId)) return
            // Stopped while the app was gone, for example because the user swiped it away. Keep the
            // resume point and drop the record: the download is queued again when the list loads.
            BackgroundTransferRecords[downloadId]?.takeIf { it.isUnfinished }?.let { record ->
                newResumeData?.let { writeResumeData(record.fileName, it, record.allowsCellular) }
                BackgroundTransferRecords.remove(downloadId)
            }
            return
        }

        forget(downloadId)
        BackgroundTransferRecords.remove(downloadId)
        newResumeData?.let { writeResumeData(active.request.destinationFileName, it, active.allowsCellular) }
        val stoppedBySystem = didCompleteWithError.domain == NSURLErrorDomain &&
            didCompleteWithError.code == NSURLErrorCancelled
        // Resume data can be stale. Only then go on without it; any other error must keep the bytes.
        val resumeDataWasRejected = active.resumedFromData && !active.hasReceivedData && newResumeData == null
        if (stoppedBySystem || resumeDataWasRejected) {
            startOrResume(downloadId, active.request, active.callbacks)
            return
        }
        active.callbacks?.onFailure?.invoke(didCompleteWithError.localizedDescription)
    }

    override fun URLSessionDidFinishEventsForBackgroundURLSession(session: NSURLSession) {
        val identifier = session.configuration.identifier ?: return
        // UIKit needs this on the main thread, and after the list has handled the finished transfers.
        dispatch_async(dispatch_get_main_queue()) {
            backgroundSessionCompletionHandlers.remove(identifier)?.invoke()
        }
    }

    private fun reportProgress(downloadId: String, downloadedBytes: Long, totalBytes: Long?) {
        val callbacks = synchronized(lock) {
            val active = activeDownloads[downloadId] ?: return
            val now = NSDate().timeIntervalSince1970
            val reachedEnd = totalBytes != null && downloadedBytes >= totalBytes
            if (
                active.lastProgressBytes >= 0L &&
                !reachedEnd &&
                downloadedBytes - active.lastProgressBytes < PROGRESS_MIN_BYTE_DELTA &&
                now - active.lastProgressTimestampSeconds < PROGRESS_MIN_INTERVAL_SECONDS
            ) {
                return
            }
            active.lastProgressBytes = downloadedBytes
            active.lastProgressTimestampSeconds = now
            active.callbacks
        }
        callbacks?.onProgress?.invoke(downloadedBytes, totalBytes)
    }

    private fun resumeOffset(downloadTask: NSURLSessionDownloadTask): Long {
        val rangeHeader = downloadTask.originalRequest?.valueForHTTPHeaderField("Range") ?: return 0L
        return rangeHeader.removePrefix("bytes=").substringBefore('-').toLongOrNull() ?: 0L
    }

    private fun buildRequest(request: DownloadPlatformRequest, rangeStart: Long?): NSMutableURLRequest {
        val nativeRequest = NSMutableURLRequest(
            uRL = NSURL(string = request.sourceUrl),
            cachePolicy = NSURLRequestReloadIgnoringLocalCacheData,
            timeoutInterval = DOWNLOAD_RESOURCE_TIMEOUT_SECONDS,
        )
        nativeRequest.setHTTPMethod("GET")
        request.sourceHeaders.forEach { (key, value) -> nativeRequest.setValue(value, forHTTPHeaderField = key) }
        if (rangeStart != null && rangeStart > 0L) {
            nativeRequest.setValue("bytes=$rangeStart-", forHTTPHeaderField = "Range")
        }
        nativeRequest.setAllowsCellularAccess(mobileDataAllowed())
        return nativeRequest
    }
}

private sealed interface StoredFile {
    data class Stored(val localFileUri: String, val totalBytes: Long?) : StoredFile
    data class Failed(val message: String) : StoredFile
}

private fun partialFileBytes(fileName: String): Long =
    resolveDownloadsBaseDirectory().withAccess { fileSizeOrNull("$it/$fileName.part") ?: 0L }

private fun removePartFile(fileName: String) {
    resolveDownloadsBaseDirectory().withAccess { removePathIfExists("$it/$fileName.part") }
}

/**
 * Turns received bytes into the finished download: on their own, or behind the first [appendAt]
 * bytes the app saved itself. With no [receivedPath] the app's partial file is already complete.
 * On a mismatch the partial file is left alone, so a retry goes on from it.
 */
private fun storeFinishedFile(
    fileName: String,
    receivedPath: String?,
    appendAt: Long = 0L,
    expectedTotal: Long? = null,
): StoredFile =
    resolveDownloadsBaseDirectory().withAccess { directory ->
        val partPath = "$directory/$fileName.part"
        val destinationPath = "$directory/$fileName"
        val isPartComplete = when {
            receivedPath == null -> true
            expectedTotal != null && fileSizeOrNull(receivedPath)?.plus(appendAt) != expectedTotal -> false
            appendAt <= 0L -> {
                removePathIfExists(partPath)
                moveOrCopy(receivedPath, partPath)
            }
            // Bytes from another position would give a file that looks finished but can't play.
            fileSizeOrNull(partPath) != appendAt -> false
            else -> copyByAppending(receivedPath, partPath)
        }
        if (isPartComplete) removePathIfExists(destinationPath)
        if (isPartComplete && moveOrCopy(partPath, destinationPath)) {
            StoredFile.Stored(
                localFileUri = NSURL.fileURLWithPath(destinationPath).absoluteString ?: "file://$destinationPath",
                totalBytes = fileSizeOrNull(destinationPath),
            )
        } else {
            StoredFile.Failed(runBlocking { getString(Res.string.downloads_error_finalize_file_failed) })
        }
    }

@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
private fun moveOrCopy(fromPath: String, toPath: String): Boolean {
    val manager = NSFileManager.defaultManager
    val moveError = memScoped {
        val error = alloc<ObjCObjectVar<NSError?>>()
        if (manager.moveItemAtPath(fromPath, toPath, error.ptr)) return true
        error.value
    }
    InAppLogger.warn(
        "Downloads/iOS",
        "move failed from=$fromPath to=$toPath domain=${moveError?.domain} code=${moveError?.code} ${moveError?.localizedDescription}",
    )
    val copyError = memScoped {
        val error = alloc<ObjCObjectVar<NSError?>>()
        if (manager.copyItemAtPath(fromPath, toPath, error.ptr)) {
            manager.removeItemAtPath(fromPath, null)
            return true
        }
        error.value
    }
    InAppLogger.warn(
        "Downloads/iOS",
        "copy failed from=$fromPath to=$toPath domain=${copyError?.domain} code=${copyError?.code} ${copyError?.localizedDescription}",
    )
    return copyByAppending(fromPath, toPath)
}

@OptIn(ExperimentalForeignApi::class)
private fun copyByAppending(fromPath: String, toPath: String): Boolean {
    val input = fopen(fromPath, "rb") ?: return false
    val output = fopen(toPath, "ab")
    if (output == null) {
        fclose(input)
        return false
    }

    val ok = runCatching {
        val buffer = ByteArray(64 * 1024)
        buffer.usePinned { pinned ->
            while (true) {
                val read = fread(pinned.addressOf(0), 1uL, buffer.size.convert(), input).toInt()
                if (read <= 0) break
                val written = fwrite(pinned.addressOf(0), 1uL, read.convert(), output).toInt()
                if (written != read) return@usePinned false
            }
            true
        }
    }.getOrDefault(false)

    fclose(input)
    val isFlushed = fclose(output) == 0
    if (ok && isFlushed) {
        NSFileManager.defaultManager.removeItemAtPath(fromPath, null)
    }
    return ok && isFlushed
}

private data class DownloadsBaseDirectory(val path: String, val scopedUrl: NSURL?)

@OptIn(ExperimentalForeignApi::class)
private fun downloadsDirectoryPath(): String {
    val root = NSHomeDirectory().trimEnd('/')
    val path = "$root/Documents/nuvio_downloads"
    NSFileManager.defaultManager.createDirectoryAtPath(
        path = path,
        withIntermediateDirectories = true,
        attributes = null,
        error = null,
    )
    excludeFromBackupOnce(path)
    return path
}

private var downloadsExcludedFromBackup = false

/**
 * Downloads can be many GB and can be downloaded again, so they must not be part of iCloud or
 * computer backups. The flag is set on the folder and covers everything inside it, files that
 * were downloaded before this change included.
 */
@OptIn(ExperimentalForeignApi::class)
private fun excludeFromBackupOnce(path: String) {
    if (downloadsExcludedFromBackup) return
    val excluded = NSURL.fileURLWithPath(path)
        .setResourceValue(true, forKey = NSURLIsExcludedFromBackupKey, error = null)
    if (excluded) downloadsExcludedFromBackup = true
}

@OptIn(ExperimentalForeignApi::class)
private fun resolveDownloadsBaseDirectory(): DownloadsBaseDirectory {
    val bookmarkBase64 = DownloadsSettingsRepository.downloadLocationUri.value
    val resolvedUrl = bookmarkBase64?.let(::resolveDownloadLocationBookmark)
    val resolvedPath = resolvedUrl?.path
    return if (resolvedUrl != null && resolvedPath != null) {
        DownloadsBaseDirectory(resolvedPath, resolvedUrl)
    } else {
        DownloadsBaseDirectory(downloadsDirectoryPath(), null)
    }
}

private fun <T> DownloadsBaseDirectory.withAccess(block: (String) -> T): T {
    val started = scopedUrl?.startAccessingSecurityScopedResource() ?: false
    try {
        return block(path)
    } finally {
        if (started) scopedUrl?.stopAccessingSecurityScopedResource()
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun removePathIfExists(path: String): Boolean {
    if (!NSFileManager.defaultManager.fileExistsAtPath(path)) return true
    return NSFileManager.defaultManager.removeItemAtPath(path, null)
}

@OptIn(ExperimentalForeignApi::class)
private fun fileSizeOrNull(path: String): Long? {
    val attrs = NSFileManager.defaultManager.attributesOfItemAtPath(path, error = null)
    val value = attrs?.get("NSFileSize")
    return when (value) {
        is Long -> value
        is Number -> value.toLong()
        else -> null
    }
}

private fun String.toLocalPath(): String? {
    val value = trim()
    if (value.startsWith("file:")) {
        return NSURL(string = value).path ?: value.removePrefix("file://")
    }
    return value.takeIf { it.isNotBlank() }
}

@OptIn(ExperimentalForeignApi::class)
private fun resumeDataDirectoryPath(): String {
    val path = "${NSHomeDirectory().trimEnd('/')}/Library/Application Support/nuvio_download_resume"
    NSFileManager.defaultManager.createDirectoryAtPath(
        path = path,
        withIntermediateDirectories = true,
        attributes = null,
        error = null,
    )
    return path
}

private fun mobileDataAllowed(): Boolean {
    DownloadsSettingsRepository.ensureLoaded()
    return DownloadsSettingsRepository.allowMobileDataDownloads.value
}

// Resume data keeps the request it was created with, including its cellular rule, so it is
// filed by that rule. Wi-Fi-only data is always safe to reuse; cellular data only while allowed.
private fun resumeDataPath(fileName: String, cellular: Boolean): String =
    "${resumeDataDirectoryPath()}/$fileName${if (cellular) "" else ".wifi"}.resumedata"

private fun removeResumeData(fileName: String) {
    removePathIfExists(resumeDataPath(fileName, cellular = true))
    removePathIfExists(resumeDataPath(fileName, cellular = false))
}

@OptIn(ExperimentalForeignApi::class)
private fun writeResumeData(fileName: String, data: NSData, cellular: Boolean) {
    removeResumeData(fileName)
    data.writeToFile(resumeDataPath(fileName, cellular), atomically = true)
}

@OptIn(ExperimentalForeignApi::class)
private fun takeResumeData(fileName: String): Pair<NSData, Boolean>? {
    val candidates = if (mobileDataAllowed()) listOf(true, false) else listOf(false)
    val taken = candidates.firstNotNullOfOrNull { cellular ->
        NSData.dataWithContentsOfFile(resumeDataPath(fileName, cellular))
            ?.takeIf { it.length > 0uL }
            ?.let { it to cellular }
    }
    removeResumeData(fileName)
    return taken
}

@OptIn(ExperimentalForeignApi::class)
private fun startLegacyDownload(
    request: DownloadPlatformRequest,
    onProgress: (downloadedBytes: Long, totalBytes: Long?) -> Unit,
    onSuccess: (localFileUri: String, totalBytes: Long?) -> Unit,
    onFailure: (message: String) -> Unit,
): LegacyDownloadsTaskHandle {
    val job = SupervisorJob()
    val scope = CoroutineScope(job + Dispatchers.Default)
    val handle = LegacyDownloadsTaskHandle(request.item.id, job)

    scope.launch {
        val base = resolveDownloadsBaseDirectory()
        val scopedStarted = base.scopedUrl?.startAccessingSecurityScopedResource() ?: false
        val destinationPath = "${base.path}/${request.destinationFileName}"
        val tempPath = "$destinationPath.part"

        suspend fun requestFrom(request: DownloadPlatformRequest, offset: Long): IosDownloadResult =
            performLegacyDownloadRequest(
                request = request,
                rangeStart = offset.takeIf { it > 0L },
                resumeFromBytes = offset,
                tempPath = tempPath,
                handle = handle,
                onProgress = onProgress,
            )

        /** Goes on from the saved bytes after a dropped connection, as long as that gets further. */
        suspend fun requestWithRetries(request: DownloadPlatformRequest): Pair<Long, IosDownloadResult> {
            var attemptsWithoutProgress = 0
            while (true) {
                val offset = fileSizeOrNull(tempPath)?.coerceAtLeast(0L) ?: 0L
                try {
                    return offset to requestFrom(request, offset)
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (error: Exception) {
                    // Torrent streams have their own retry loop, which also reopens the stream.
                    if (request.item.torrentSource != null) throw error
                    val hasProgressed = (fileSizeOrNull(tempPath) ?: 0L) > offset
                    attemptsWithoutProgress = if (hasProgressed) 0 else attemptsWithoutProgress + 1
                    if (attemptsWithoutProgress >= MAX_ATTEMPTS_WITHOUT_PROGRESS) throw error
                    InAppLogger.info("Downloads/iOS", "Connection lost, continuing download: ${error.message}")
                    delay(RETRY_DELAY_MS)
                }
            }
        }

        suspend fun fetch(request: DownloadPlatformRequest): Long? {
            var (resumeFromBytes, result) = requestWithRetries(request)

            // Nothing left to request: either every byte is here already, or the file is a different one.
            val hasEveryByte = result.statusCode == 416 && resumeFromBytes > 0L &&
                parseContentRangeTotal(result.contentRange) == resumeFromBytes
            if (result.statusCode == 416 && resumeFromBytes > 0L && !hasEveryByte) {
                removePathIfExists(tempPath)
                resumeFromBytes = 0L
                result = requestFrom(request, 0L)
            }

            if (!hasEveryByte && result.statusCode !in 200..299) {
                error(getString(Res.string.network_request_failed_http, result.statusCode))
            }

            val isPartialResume = result.statusCode == 206 && resumeFromBytes > 0L
            val totalBytes = if (hasEveryByte) {
                resumeFromBytes
            } else {
                resolveTotalBytes(
                    startingBytes = if (isPartialResume) resumeFromBytes else 0L,
                    isPartialResume = isPartialResume,
                    contentRangeHeader = result.contentRange,
                    contentLength = result.contentLength,
                )
            }

            removePathIfExists(destinationPath)
            if (!moveOrCopy(tempPath, destinationPath)) {
                error(getString(Res.string.downloads_error_finalize_file_failed))
            }

            return totalBytes
        }

        try {
            IosBackgroundDownloadCoordinator.discardResumeData(request.destinationFileName)
            val torrentSource = request.item.torrentSource
            val totalBytes = if (torrentSource == null) {
                fetch(request)
            } else {
                transferFromTorrentStream(
                    item = request.item,
                    source = torrentSource,
                    partialBytes = { fileSizeOrNull(tempPath) ?: 0L },
                ) { streamUrl ->
                    fetch(DownloadPlatformRequest(request.item.copy(sourceUrl = streamUrl, sourceHeaders = emptyMap())))
                }
            }
            val localFileUri = NSURL.fileURLWithPath(destinationPath).absoluteString ?: "file://$destinationPath"
            onSuccess(localFileUri, totalBytes ?: fileSizeOrNull(destinationPath))
        } catch (_: CancellationException) {
            handle.cancelNativeTask()
        } catch (error: Throwable) {
            InAppLogger.warn("Downloads/iOS", "legacy download failed: ${error.message}")
            onFailure(error.message ?: getString(Res.string.download_failed))
        } finally {
            if (scopedStarted) base.scopedUrl?.stopAccessingSecurityScopedResource()
        }
    }

    return handle
}

private class LegacyDownloadsTaskHandle(
    private val downloadId: String,
    private val job: Job,
) : DownloadsTaskHandle {
    private var task: NSURLSessionTask? = null
    private var session: NSURLSession? = null
    private var delegate: IosDownloadDelegate? = null

    fun attach(task: NSURLSessionTask, session: NSURLSession, delegate: IosDownloadDelegate) {
        this.task = task
        this.session = session
        this.delegate = delegate
    }

    fun stopForHandoff() {
        delegate?.stopWriting()
        cancelNativeTask()
        job.cancel()
    }

    override fun cancel() {
        cancelDownloadSubtitles(downloadId)
        // Late data must not land in the partial file while a quick resume already reads its size.
        delegate?.stopWriting()
        cancelNativeTask()
        job.cancel()
    }

    fun cancelNativeTask() {
        task?.cancel()
        session?.invalidateAndCancel()
        task = null
        session = null
    }
}

internal data class IosDownloadResult(
    val statusCode: Int,
    val contentRange: String?,
    val contentLength: Long?,
)

@OptIn(ExperimentalForeignApi::class)
internal class IosDownloadDelegate(
    private val attemptedRangeRequest: Boolean,
    private val resumeFromBytes: Long,
    private val tempPath: String,
    private val onProgress: (downloadedBytes: Long, totalBytes: Long?) -> Unit,
) : NSObject(), NSURLSessionDataDelegateProtocol {
    private val completion = CompletableDeferred<IosDownloadResult>()
    private var result: IosDownloadResult? = null
    private var fileError: Throwable? = null
    private var outputFile: CPointer<FILE>? = null
    private var startingBytesForResponse = 0L
    private var bytesWrittenForResponse = 0L
    private var totalBytesForResponse: Long? = null
    private var lastProgressBytes = -1L
    private var lastProgressTimestampSeconds = 0.0
    private val writeLock = NSLock()
    private var writingStopped = false

    suspend fun awaitCompletion(): IosDownloadResult = completion.await()

    fun stopWriting() {
        writeLock.lock()
        writingStopped = true
        writeLock.unlock()
    }

    override fun URLSession(
        session: NSURLSession,
        dataTask: NSURLSessionDataTask,
        didReceiveResponse: NSURLResponse,
        completionHandler: (Long) -> Unit,
    ) {
        val nextResult = didReceiveResponse.toIosDownloadResult()
        result = nextResult

        if (nextResult.statusCode in 200..299) {
            val isPartialResume = attemptedRangeRequest && nextResult.statusCode == 206 && resumeFromBytes > 0L
            startingBytesForResponse = if (isPartialResume) resumeFromBytes else 0L
            bytesWrittenForResponse = 0L
            totalBytesForResponse = resolveTotalBytes(
                startingBytes = startingBytesForResponse,
                isPartialResume = isPartialResume,
                contentRangeHeader = nextResult.contentRange,
                contentLength = nextResult.contentLength,
            )

            outputFile = fopen(tempPath, if (isPartialResume) "ab" else "wb") ?: run {
                fileError = IllegalStateException(runBlocking { getString(Res.string.downloads_error_open_partial_file_failed) })
                null
            }

            reportProgress(startingBytesForResponse, totalBytesForResponse)
        }

        completionHandler(1L)
    }

    override fun URLSession(
        session: NSURLSession,
        dataTask: NSURLSessionDataTask,
        didReceiveData: NSData,
    ) {
        writeLock.lock()
        try {
            writeReceivedData(didReceiveData)
        } finally {
            writeLock.unlock()
        }
    }

    private fun writeReceivedData(didReceiveData: NSData) {
        val statusCode = result?.statusCode ?: return
        if (statusCode !in 200..299 || fileError != null || writingStopped) return

        val file = outputFile ?: run {
            fileError = IllegalStateException(runBlocking { getString(Res.string.downloads_error_partial_file_not_open) })
            return
        }

        val bytesToWrite = didReceiveData.length.toLong()
        val wrote = fwrite(
            didReceiveData.bytes,
            1.convert(),
            bytesToWrite.convert(),
            file,
        ).toLong()
        if (wrote != bytesToWrite) {
            fileError = IllegalStateException(runBlocking { getString(Res.string.downloads_error_write_partial_file_failed) })
            return
        }
        fflush(file)

        bytesWrittenForResponse += bytesToWrite
        reportProgress(
            downloadedBytes = startingBytesForResponse + bytesWrittenForResponse,
            totalBytes = totalBytesForResponse,
        )
    }

    override fun URLSession(
        session: NSURLSession,
        task: NSURLSessionTask,
        didCompleteWithError: NSError?,
    ) {
        closeOutputFile()

        if (didCompleteWithError != null) {
            completion.completeExceptionally(IllegalStateException(didCompleteWithError.localizedDescription))
            return
        }

        val error = fileError
        if (error != null) {
            completion.completeExceptionally(error)
            return
        }

        val response = result ?: task.response.toIosDownloadResult()
        if (attemptedRangeRequest && response.statusCode == 206) {
            val expectedSize = parseContentRangeTotal(response.contentRange)
            if (expectedSize == null || fileSizeOrNull(tempPath) != expectedSize) {
                completion.completeExceptionally(
                    IllegalStateException(runBlocking { getString(Res.string.downloads_error_finalize_file_failed) }),
                )
                return
            }
        }
        completion.complete(response)
    }

    private fun closeOutputFile() {
        outputFile?.let { file ->
            fflush(file)
            fclose(file)
        }
        outputFile = null
    }

    private fun reportProgress(downloadedBytes: Long, totalBytes: Long?) {
        val normalizedDownloadedBytes = downloadedBytes.coerceAtLeast(0L)
        val now = NSDate().timeIntervalSince1970
        val byteDelta = normalizedDownloadedBytes - lastProgressBytes
        val timeDelta = now - lastProgressTimestampSeconds
        val reachedEnd = totalBytes != null && normalizedDownloadedBytes >= totalBytes

        if (
            lastProgressBytes >= 0L &&
            !reachedEnd &&
            byteDelta < PROGRESS_MIN_BYTE_DELTA &&
            timeDelta < PROGRESS_MIN_INTERVAL_SECONDS
        ) {
            return
        }

        lastProgressBytes = normalizedDownloadedBytes
        lastProgressTimestampSeconds = now
        onProgress(normalizedDownloadedBytes, totalBytes)
    }
}

private fun NSURLResponse?.toIosDownloadResult(): IosDownloadResult {
    val httpResponse = this as? NSHTTPURLResponse
    return IosDownloadResult(
        statusCode = httpResponse?.statusCode?.toInt() ?: 200,
        contentRange = httpResponse?.valueForHTTPHeaderField("Content-Range"),
        contentLength = httpResponse
            ?.valueForHTTPHeaderField("Content-Length")
            ?.toLongOrNull()
            ?.takeIf { it > 0L },
    )
}

@OptIn(ExperimentalForeignApi::class)
private suspend fun performLegacyDownloadRequest(
    request: DownloadPlatformRequest,
    rangeStart: Long?,
    resumeFromBytes: Long,
    tempPath: String,
    handle: LegacyDownloadsTaskHandle,
    onProgress: (downloadedBytes: Long, totalBytes: Long?) -> Unit,
): IosDownloadResult {
    val requestTimeoutSeconds = if (request.item.torrentSource != null) {
        TORRENT_DOWNLOAD_REQUEST_TIMEOUT_SECONDS
    } else {
        LEGACY_DOWNLOAD_REQUEST_TIMEOUT_SECONDS
    }
    val nativeRequest = NSMutableURLRequest(
        uRL = NSURL(string = request.sourceUrl),
        cachePolicy = NSURLRequestReloadIgnoringLocalCacheData,
        timeoutInterval = requestTimeoutSeconds,
    )
    nativeRequest.setHTTPMethod("GET")
    nativeRequest.setAllowsCellularAccess(mobileDataAllowed())
    request.sourceHeaders.forEach { (key, value) ->
        nativeRequest.setValue(value, forHTTPHeaderField = key)
    }
    if (rangeStart != null && rangeStart > 0L) {
        nativeRequest.setValue("bytes=$rangeStart-", forHTTPHeaderField = "Range")
    }

    val delegate = IosDownloadDelegate(
        attemptedRangeRequest = rangeStart != null && rangeStart > 0L,
        resumeFromBytes = resumeFromBytes,
        tempPath = tempPath,
        onProgress = onProgress,
    )
    val configuration = NSURLSessionConfiguration.defaultSessionConfiguration().apply {
        timeoutIntervalForRequest = requestTimeoutSeconds
        timeoutIntervalForResource = DOWNLOAD_RESOURCE_TIMEOUT_SECONDS
        waitsForConnectivity = true
    }
    val session = NSURLSession.sessionWithConfiguration(
        configuration = configuration,
        delegate = delegate,
        delegateQueue = NSOperationQueue().apply { maxConcurrentOperationCount = 1 },
    )
    val task = session.dataTaskWithRequest(nativeRequest)

    handle.attach(task, session, delegate)
    onProgress(resumeFromBytes.coerceAtLeast(0L), null)
    task.resume()

    return try {
        delegate.awaitCompletion()
    } finally {
        session.finishTasksAndInvalidate()
    }
}

private fun resolveTotalBytes(
    startingBytes: Long,
    isPartialResume: Boolean,
    contentRangeHeader: String?,
    contentLength: Long?,
): Long? {
    parseContentRangeTotal(contentRangeHeader)?.let { return it }
    val normalizedLength = contentLength?.takeIf { it > 0L } ?: return null
    return if (isPartialResume && startingBytes > 0L) startingBytes + normalizedLength else normalizedLength
}

private fun parseContentRangeStart(headerValue: String?): Long? =
    headerValue?.substringAfter("bytes ", missingDelimiterValue = "")
        ?.substringBefore('-', missingDelimiterValue = "")
        ?.trim()
        ?.toLongOrNull()

private fun parseContentRangeTotal(headerValue: String?): Long? {
    val value = headerValue?.trim().orEmpty()
    if (value.isBlank()) return null
    val slashIndex = value.lastIndexOf('/')
    if (slashIndex == -1 || slashIndex == value.lastIndex) return null
    val totalPart = value.substring(slashIndex + 1).trim()
    if (totalPart == "*") return null
    return totalPart.toLongOrNull()?.takeIf { it > 0L }
}
