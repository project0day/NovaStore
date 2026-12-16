package com.novastore.app.core.downloader

import android.content.Context
import com.novastore.app.core.common.AppResult
import com.novastore.app.core.common.DispatcherProvider
import com.novastore.app.core.database.dao.DownloadDao
import com.novastore.app.core.database.entity.DownloadEntity
import com.novastore.app.core.datastore.SettingsDataStore
import com.novastore.app.core.model.DownloadState
import com.novastore.app.core.model.NovaError
import com.novastore.app.core.network.monitor.NetworkStatusMonitor
import com.novastore.app.core.downloader.api.DownloadRequest
import com.novastore.app.core.downloader.api.DownloadRequester
import com.novastore.app.core.downloader.api.DownloadSplit
import com.novastore.app.core.downloader.api.DownloadTaskInfo
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import com.novastore.app.core.model.SOURCE_PLAY
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import javax.inject.Singleton
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Production download engine:
 *  - persistent queue (Room), restored after process restart;
 *  - configurable concurrency;
 *  - pause / resume / cancel / retry with exponential backoff;
 *  - HTTP Range resume when the server supports it;
 *  - progress, speed and ETA via live state;
 *  - streaming to disk — large APKs are never held in RAM;
 *  - Google Play split-APK sets: the base file is downloaded (and resumed)
 *    like any artifact, then each split is fetched sequentially into the
 *    same completed directory as a sibling of the base file.
 */
@Singleton
class DownloadEngine @Inject constructor(
    @ApplicationContext private val context: Context,
    private val okHttpClient: OkHttpClient,
    private val downloadDao: DownloadDao,
    private val settingsDataStore: SettingsDataStore,
    private val networkStatusMonitor: NetworkStatusMonitor,
    private val linkRefresher: dagger.Lazy<com.novastore.app.core.downloader.api.DownloadLinkRefresher>,
    private val dispatcherProvider: DispatcherProvider,
) : DownloadRequester {

    private enum class Control { RUNNING, PAUSE, CANCEL }

    data class LiveProgress(
        val taskId: Long,
        val downloadedBytes: Long,
        val totalBytes: Long?,
        val speedBytesPerSec: Long?,
        val etaMillis: Long?,
    )

    private val scope = CoroutineScope(SupervisorJob() + dispatcherProvider.io)
    private val liveProgress = MutableSharedFlow<Map<Long, LiveProgress>>(replay = 1)
    private val control = ConcurrentHashMap<Long, Control>()
    private val activeJobs = ConcurrentHashMap<Long, Job>()
    private var queueLoop: Job? = null

    /**
     * Split files of an in-flight download, keyed by "packageName:versionCode".
     * Google Play delivery URLs are single-use, so every enqueue refreshes
     * the list — re-enqueueing a resumed task replaces stale URLs.
     */
    private val splitsByTask = ConcurrentHashMap<String, List<DownloadSplit>>()

    /** When the links of a task (base + splits) were last resolved. */
    private val linksFetchedAt = ConcurrentHashMap<String, Long>()

    /** External keep-alive holds (e.g. "Update all" while it verifies/installs). */
    private val keepAliveHolds = ConcurrentHashMap.newKeySet<String>()

    /** Tasks whose server refused parallel ranges: single connection from now on. */
    private val noSegmentTasks = ConcurrentHashMap.newKeySet<Long>()

    /**
     * Downloads use HTTP/1.1 so parallel segments really open separate TCP
     * connections (HTTP/2 would multiplex them over one throttled socket).
     */
    private val segmentClient: OkHttpClient by lazy {
        okHttpClient.newBuilder()
            .protocols(listOf(okhttp3.Protocol.HTTP_1_1))
            .connectionPool(okhttp3.ConnectionPool(MAX_SEGMENTS * 3, 1, java.util.concurrent.TimeUnit.MINUTES))
            .build()
    }

    init {
        liveProgress.tryEmit(emptyMap())
    }

    override fun acquireKeepAlive(tag: String) {
        keepAliveHolds += tag
        ensureBackgroundWorker()
    }

    override fun releaseKeepAlive(tag: String) {
        keepAliveHolds -= tag
    }

    /**
     * Starts the foreground download worker: without it Android freezes or
     * kills Nova Store a few seconds after it is minimized and downloads
     * stall. KEEP: a running worker simply keeps going.
     */
    private fun ensureBackgroundWorker() {
        runCatching {
            androidx.work.WorkManager.getInstance(context).enqueueUniqueWork(
                DownloadWorker.UNIQUE_WORK_NAME,
                androidx.work.ExistingWorkPolicy.KEEP,
                androidx.work.OneTimeWorkRequestBuilder<DownloadWorker>()
                    .setExpedited(androidx.work.OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                    .build(),
            )
        }
    }

    // ------------------------------------------------------------------
    // DownloadRequester API
    // ------------------------------------------------------------------

    override suspend fun enqueue(request: DownloadRequest): Long = withContext(dispatcherProvider.io) {
        splitsByTask[taskKey(request.packageName, request.versionCode)] = request.splits
        linksFetchedAt[taskKey(request.packageName, request.versionCode)] = now()

        val existing = downloadDao.getForPackage(request.packageName, request.versionCode)
        if (existing != null && existing.state !in TERMINAL_STATES) {
            // The caller just resolved fresh links: store them, so a resumed
            // task never reuses an expired URL.
            val restart = existing.state == STATE_PAUSED || existing.state == STATE_FAILED
            downloadDao.upsert(
                existing.copy(
                    url = request.url,
                    state = if (restart) STATE_QUEUED else existing.state,
                    lastError = if (restart) null else existing.lastError,
                    attempts = if (restart) 0 else existing.attempts,
                    updatedAt = now(),
                ),
            )
            kickQueue()
            ensureBackgroundWorker()
            return@withContext existing.taskId
        }

        val downloadDir = File(context.cacheDir, DOWNLOAD_DIR).apply { mkdirs() }
        val localPath = File(downloadDir, "${request.packageName}_${request.versionCode}.apk").absolutePath

        val id = downloadDao.upsert(
            DownloadEntity(
                packageName = request.packageName,
                appName = request.appName,
                versionCode = request.versionCode,
                versionName = request.versionName,
                url = request.url,
                fileName = request.fileName,
                localPath = localPath,
                sha256 = request.sha256,
                size = request.size,
                downloadedBytes = 0,
                state = STATE_QUEUED,
                attempts = 0,
                lastError = null,
                source = request.source,
                createdAt = now(),
                updatedAt = now(),
            ),
        )
        kickQueue()
        ensureBackgroundWorker()
        id
    }

    override suspend fun pause(packageName: String) {
        findTask(packageName)?.let { control[it.taskId] = Control.PAUSE }
    }

    override suspend fun resume(packageName: String) {
        findTask(packageName)?.let {
            downloadDao.updateState(it.taskId, STATE_QUEUED, now())
            control.remove(it.taskId)
            kickQueue()
            ensureBackgroundWorker()
        }
    }

    override suspend fun cancel(packageName: String) {
        findTask(packageName)?.let {
            control[it.taskId] = Control.CANCEL
            downloadDao.updateState(it.taskId, STATE_CANCELLED, now())
            cleanupPartFile(it)
            cleanupSplitFiles(it)
        }
    }

    override suspend fun retry(packageName: String) {
        findTask(packageName)?.let {
            downloadDao.updateProgress(it.taskId, STATE_QUEUED, 0, now(), null, 0)
            cleanupPartFile(it)
            cleanupSplitFiles(it)
            control.remove(it.taskId)
            noSegmentTasks.remove(it.taskId)
            kickQueue()
            ensureBackgroundWorker()
        }
    }

    override fun observeQueue(): Flow<List<DownloadTaskInfo>> =
        combine(downloadDao.observeAll(), liveProgress) { entities, live ->
            entities.map { entity ->
                val progress = live[entity.taskId]
                DownloadTaskInfo(
                    taskId = entity.taskId,
                    packageName = entity.packageName,
                    appName = entity.appName,
                    versionCode = entity.versionCode,
                    versionName = entity.versionName,
                    fileName = entity.fileName,
                    state = entity.state.toDownloadState(),
                    downloadedBytes = progress?.downloadedBytes ?: entity.downloadedBytes,
                    totalBytes = progress?.totalBytes ?: entity.size,
                    speedBytesPerSec = progress?.speedBytesPerSec,
                    etaMillis = progress?.etaMillis,
                    attempts = entity.attempts,
                    lastError = entity.lastError,
                )
            }
        }.distinctUntilChanged()

    override fun observe(packageName: String): Flow<DownloadTaskInfo?> =
        observeQueue().map { list -> list.firstOrNull { it.packageName == packageName } }

    override suspend fun getCompletedFile(packageName: String, versionCode: Long): File? =
        withContext(dispatcherProvider.io) {
            val entity = downloadDao.getCompleted(packageName, versionCode) ?: return@withContext null
            val file = File(entity.localPath)
            if (file.exists() && file.length() > 0) file else null
        }

    override suspend fun getCompletedFiles(packageName: String, versionCode: Long): List<File> =
        withContext(dispatcherProvider.io) {
            val entity = downloadDao.getCompleted(packageName, versionCode) ?: return@withContext emptyList()
            val base = File(entity.localPath)
            if (!base.exists() || base.length() == 0L) return@withContext emptyList()
            // Splits are stored as siblings named "<pkg>_<vc>_<split name>".
            val prefix = "${packageName}_${versionCode}_"
            val splits = base.parentFile
                ?.listFiles { file -> file.isFile && file.name.startsWith(prefix) && !file.name.endsWith(PART_SUFFIX) }
                ?.sortedBy { it.name }
                .orEmpty()
            listOf(base) + splits
        }

    override suspend fun awaitCompletion(packageName: String, versionCode: Long): AppResult<File> {
        val terminal = observeQueue()
            .map { list -> list.firstOrNull { it.packageName == packageName && it.versionCode == versionCode } }
            .firstOrNull { task -> task != null && task.state in TERMINAL_DOWNLOAD_STATES }
            ?: return AppResult.failure(NovaError.Unknown(userMessage = "The download task was not found."))

        return when (terminal.state) {
            DownloadState.COMPLETED -> {
                val entity = downloadDao.getForPackage(packageName, versionCode)
                val file = entity?.let { File(it.localPath) }
                if (file != null && file.exists() && file.length() > 0) {
                    AppResult.success(file)
                } else {
                    AppResult.failure(NovaError.DownloadFailed())
                }
            }
            DownloadState.FAILED -> AppResult.failure(
                NovaError.DownloadFailed(userMessage = terminal.lastError ?: "The download failed."),
            )
            DownloadState.CANCELLED -> AppResult.failure(NovaError.DownloadCancelled)
            else -> AppResult.failure(NovaError.Unknown())
        }
    }

    /** True when the queue has work to do (used by the background worker). */
    suspend fun hasPendingWork(): Boolean {
        if (keepAliveHolds.isNotEmpty()) return true
        val active = activeJobs.isNotEmpty()
        val queued = downloadDao.activeTasks().any { it.state == STATE_QUEUED }
        return active || queued
    }

    /** True while an external pipeline (e.g. "Update all") holds the service. */
    fun isHeldAlive(): Boolean = keepAliveHolds.isNotEmpty()

    override suspend fun clearCompleted(): Int = withContext(dispatcherProvider.io) {
        val rows = downloadDao.completedTasks()
        rows.forEach { removeFiles(it) }
        rows.forEach { downloadDao.deleteById(it.taskId) }
        rows.size
    }

    override suspend fun clearFinished(): Int = withContext(dispatcherProvider.io) {
        val rows = downloadDao.finishedTasks()
        rows.forEach { downloadDao.deleteById(it.taskId) }
        rows.size
    }

    override suspend fun purgeCompletedOlderThan(maxAgeMillis: Long): Int =
        withContext(dispatcherProvider.io) {
            if (maxAgeMillis <= 0) return@withContext 0
            val cutoff = now() - maxAgeMillis
            val rows = downloadDao.completedOlderThan(cutoff)
            rows.forEach { removeFiles(it) }
            rows.forEach { downloadDao.deleteById(it.taskId) }
            rows.size
        }

    /** Deletes the artifact files (base + splits + parts) of one download. */
    private fun removeFiles(entity: DownloadEntity) {
        runCatching {
            File(entity.localPath).delete()
            cleanupPartFile(entity)
            cleanupSplitFiles(entity)
        }
    }

    /** Wakes the processing loop; also called by the WorkManager worker. */
    fun kickQueue() {
        synchronized(this) {
            if (queueLoop?.isActive == true) return
            queueLoop = scope.launch { processQueueLoop() }
        }
    }

    // ------------------------------------------------------------------
    // Queue processing
    // ------------------------------------------------------------------

    private suspend fun processQueueLoop() {
        while (scope.isActive) {
            val settings = settingsDataStore.snapshot()

            if (!networkStatusMonitor.isCurrentlyOnline()) {
                delay(NETWORK_POLL_MS)
                continue
            }
            val unmetered = networkStatusMonitor.isCurrentlyUnmetered()
            // "Wi-Fi only" governs background auto-updates (WorkManager constraints);
            // downloads the user starts are only held back by "Mobile data allowed".
            val meteredBlocked = !settings.mobileDataAllowed && !unmetered
            if (meteredBlocked) {
                delay(NETWORK_POLL_MS)
                continue
            }

            val queued = downloadDao.activeTasks().filter { it.state == STATE_QUEUED }
            val active = activeJobs.size
            if (queued.isEmpty() && active == 0) break // idle; a kick restarts the loop

            val capacity = max(0, settings.maxConcurrentDownloads - active)
            queued.take(capacity).forEach { entity ->
                startTask(entity)
            }
            delay(QUEUE_POLL_MS)
        }
    }

    private fun startTask(entity: DownloadEntity) {
        if (activeJobs.containsKey(entity.taskId)) return
        val job = scope.launch { executeDownload(entity.taskId) }
        activeJobs[entity.taskId] = job
        job.invokeOnCompletion { activeJobs.remove(entity.taskId) }
    }

    private suspend fun executeDownload(taskId: Long) {
        val entity = refreshLinksIfNeeded(getEntity(taskId) ?: return) ?: return
        downloadDao.updateState(taskId, STATE_DOWNLOADING, now())
        control[taskId] = Control.RUNNING

        val splits = splitsByTask[taskKey(entity.packageName, entity.versionCode)].orEmpty()
        val splitsTotal = splits.sumOf { it.size ?: 0L }

        val finalFile = File(entity.localPath)
        val partFile = File(entity.localPath + PART_SUFFIX)

        // A previous attempt may have finalized the base APK and then failed
        // while fetching splits — resume from the completed base instead of
        // re-downloading it.
        val baseAlreadyFinal = finalFile.exists() && finalFile.length() > 0 && !partFile.exists()

        try {
            var bytesSoFar: Long
            var total: Long? = null

            val segmented = if (!baseAlreadyFinal && !partFile.exists() && segmentationAllowed(entity)) {
                downloadSegmented(taskId, entity, partFile, splitsTotal)
            } else {
                SegmentOutcome.Skipped
            }

            if (segmented is SegmentOutcome.Stopped) {
                return
            } else if (segmented is SegmentOutcome.Done) {
                bytesSoFar = segmented.bytes
                total = segmented.bytes
                if (!looksLikeZipContainer(partFile)) {
                    partFile.delete()
                    throw IOException("Downloaded file is not a valid package (no ZIP header)")
                }
                if (finalFile.exists()) finalFile.delete()
                if (!partFile.renameTo(finalFile)) {
                    throw IOException("Could not finalize the downloaded file")
                }
            } else if (baseAlreadyFinal) {
                bytesSoFar = finalFile.length()
                total = entity.size?.takeIf { it > 0 } ?: bytesSoFar
                downloadDao.updateProgress(taskId, STATE_DOWNLOADING, bytesSoFar, now(), null, entity.attempts)
                publishProgress(taskId, bytesSoFar, withSplits(total, splitsTotal), null, null)
            } else {
                bytesSoFar = if (partFile.exists()) partFile.length() else 0L

                val requestBuilder = Request.Builder().url(entity.url)
                if (bytesSoFar > 0) {
                    requestBuilder.header("Range", "bytes=$bytesSoFar-")
                }

                okHttpClient.newCall(requestBuilder.build()).execute().use { response ->
                    val resumed = response.code == 206 && bytesSoFar > 0
                    if (!response.isSuccessful) {
                        throw IOException("HTTP ${response.code}")
                    }
                    if (bytesSoFar > 0 && response.code != 206) {
                        // Server does not support Range: restart from scratch.
                        partFile.delete()
                        bytesSoFar = 0
                    }
                    val body = response.body ?: throw IOException("Empty response body")

                    // HTTP 200 ≠ APK: mirrors behind anti-bot protection answer
                    // with a Cloudflare interstitial / HTML wrapper served with
                    // a SUCCESS code. Saving that as "app.apk" only moves the
                    // failure into the installer; refuse document content
                    // types here, before a single byte reaches the disk.
                    val contentType = response.header("Content-Type")
                        ?.substringBefore(';')
                        ?.trim()
                        ?.lowercase()
                    if (contentType != null && contentType in TEXT_CONTENT_TYPES) {
                        throw IOException("Server returned a web page ($contentType) instead of the app package")
                    }

                    val contentLength = body.contentLength()
                    val expectedSize = entity.size
                    total = when {
                        contentLength > 0 && resumed -> contentLength + bytesSoFar
                        contentLength > 0 -> contentLength
                        expectedSize != null && expectedSize > 0 -> expectedSize
                        else -> null
                    }

                    // Storage pre-check (base + splits).
                    val needed = (total ?: 0) - bytesSoFar + splitsTotal
                    if (needed > 0 && !hasFreeSpace(needed + STORAGE_HEADROOM)) {
                        markFailed(taskId, NovaError.InsufficientStorage.userMessage)
                        return
                    }

                    val append = resumed && bytesSoFar > 0
                    partFile.parentFile?.mkdirs()
                    FileOutputStream(partFile, append).use { output ->
                        val input = body.byteStream()
                        val buffer = ByteArray(BUFFER_SIZE)
                        var lastDbUpdate = 0L
                        var speedWindowStart = now()
                        var speedWindowBytes = 0L
                        var speedBps: Long? = null

                        while (true) {
                            when (control[taskId]) {
                                Control.PAUSE -> {
                                    output.flush()
                                    downloadDao.updateProgress(taskId, STATE_PAUSED, bytesSoFar, now(), null, entity.attempts)
                                    publishProgress(taskId, bytesSoFar, total, null, null)
                                    control.remove(taskId)
                                    return
                                }
                                Control.CANCEL -> {
                                    output.flush()
                                    partFile.delete()
                                    downloadDao.updateProgress(taskId, STATE_CANCELLED, 0, now(), null, entity.attempts)
                                    control.remove(taskId)
                                    return
                                }
                                else -> Unit
                            }

                            val read = input.read(buffer)
                            if (read == -1) break
                            output.write(buffer, 0, read)
                            bytesSoFar += read
                            speedWindowBytes += read

                            val currentTime = now()
                            val elapsed = currentTime - speedWindowStart
                            if (elapsed >= SPEED_WINDOW_MS) {
                                speedBps = speedWindowBytes * 1000 / elapsed
                                speedWindowStart = currentTime
                                speedWindowBytes = 0
                            }
                            if (currentTime - lastDbUpdate >= DB_UPDATE_MS) {
                                lastDbUpdate = currentTime
                                downloadDao.updateProgress(taskId, STATE_DOWNLOADING, bytesSoFar, currentTime, null, entity.attempts)
                                val totalSnapshot = total
                                val speedSnapshot = speedBps
                                val eta = if (totalSnapshot != null && totalSnapshot > bytesSoFar && speedSnapshot != null && speedSnapshot > 0) {
                                    (totalSnapshot - bytesSoFar) * 1000 / speedSnapshot
                                } else null
                                publishProgress(taskId, bytesSoFar, withSplits(total, splitsTotal), speedBps, eta)
                            }
                        }
                        output.flush()
                    }

                    if (bytesSoFar == 0L) {
                        throw IOException("Downloaded file is empty")
                    }

                    // Magic bytes: APK, XAPK and APKM are all ZIP containers
                    // and must start with the "PK" local-file-header magic.
                    // A renamed HTML page or a truncated redirect body fails
                    // here instead of failing later in the installer.
                    if (!looksLikeZipContainer(partFile)) {
                        partFile.delete()
                        throw IOException("Downloaded file is not a valid package (no ZIP header)")
                    }

                    if (finalFile.exists()) finalFile.delete()
                    if (!partFile.renameTo(finalFile)) {
                        throw IOException("Could not finalize the downloaded file")
                    }
                }
            }

            // Split APKs (if any) are fetched sequentially after the base file.
            val splitBytes = downloadSplits(taskId, entity, splits, baseBytes = bytesSoFar, baseTotal = total)

            val done = bytesSoFar + splitBytes
            downloadDao.updateProgress(taskId, STATE_COMPLETED, done, now(), null, entity.attempts)
            publishProgress(taskId, done, withSplits(total, splitsTotal), null, null)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            if (t is PauseRequested) {
                val bytes = liveProgress.replayCache.firstOrNull()?.get(taskId)?.downloadedBytes ?: 0L
                downloadDao.updateProgress(taskId, STATE_PAUSED, bytes, now(), null, entity.attempts)
                return
            }
            val attempts = (getEntity(taskId)?.attempts ?: 0) + 1
            if (attempts >= MAX_ATTEMPTS) {
                markFailed(taskId, t.message ?: NovaError.DownloadFailed().userMessage)
            } else {
                // Transient failure: re-queue with exponential backoff.
                downloadDao.updateProgress(taskId, STATE_QUEUED, 0, now(), t.message, attempts)
                delay(backoffMillis(attempts))
                kickQueue()
            }
        } finally {
            control.remove(taskId)
            liveProgress.tryEmit(liveProgress.replayCache.firstOrNull()?.minus(taskId) ?: emptyMap())
        }
    }

    /**
     * Downloads the splits into the base file's directory as
     * "<pkg>_<vc>_<split name>", [SPLIT_PARALLELISM] at a time (Play apps
     * ship 3–10 splits: fetching them one after another wasted most of the
     * line). Progress, speed and ETA stream live; pause and cancel are
     * honoured mid-file. Already present splits are skipped, so a retry only
     * fetches what is missing. Returns the split bytes on disk.
     */
    private suspend fun downloadSplits(
        taskId: Long,
        entity: DownloadEntity,
        splits: List<DownloadSplit>,
        baseBytes: Long,
        baseTotal: Long?,
    ): Long {
        if (splits.isEmpty()) return 0L
        val splitsTotal = splits.sumOf { it.size ?: 0L }
        val total = withSplits(baseTotal, splitsTotal)
        val cumulative = AtomicLong(baseBytes)
        val parent = File(entity.localPath).parentFile
        val reporter = ProgressReporter(taskId, entity.attempts, cumulative, total)
        val gate = Semaphore(SPLIT_PARALLELISM)

        coroutineScope {
            splits.map { split ->
                launch(dispatcherProvider.io) {
                    gate.withPermit { fetchSplit(taskId, entity, split, parent, cumulative, reporter) }
                }
            }
        }
        when (control[taskId]) {
            Control.PAUSE -> throw PauseRequested()
            Control.CANCEL -> throw IOException("Download cancelled")
            else -> Unit
        }
        reporter.tick(force = true)
        return cumulative.get() - baseBytes
    }

    private suspend fun fetchSplit(
        taskId: Long,
        entity: DownloadEntity,
        split: DownloadSplit,
        parent: File?,
        cumulative: AtomicLong,
        reporter: ProgressReporter,
    ) {
        if (isStopRequested(taskId)) return
        val target = File(parent, splitFileName(entity.packageName, entity.versionCode, split.name))
        if (target.exists() && target.length() > 0) {
            cumulative.addAndGet(target.length())
            return
        }
        val part = File(target.absolutePath + PART_SUFFIX)
        part.parentFile?.mkdirs()
        part.delete()

        val request = Request.Builder().url(split.url).build()
        okHttpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("Split ${split.name}: HTTP ${response.code}")
            val body = response.body ?: throw IOException("Split ${split.name}: empty body")
            FileOutputStream(part).use { output ->
                val input = body.byteStream()
                val buffer = ByteArray(BUFFER_SIZE)
                while (true) {
                    if (isStopRequested(taskId)) return
                    coroutineContext.ensureActive()
                    val read = input.read(buffer)
                    if (read == -1) break
                    output.write(buffer, 0, read)
                    cumulative.addAndGet(read.toLong())
                    reporter.tick()
                }
                output.flush()
            }
            if (part.length() == 0L) throw IOException("Split ${split.name} is empty")
            if (!looksLikeZipContainer(part)) {
                part.delete()
                throw IOException("Split ${split.name} is not a valid APK (no ZIP header)")
            }
            if (target.exists()) target.delete()
            if (!part.renameTo(target)) throw IOException("Could not finalize split ${split.name}")
        }
    }

    // ------------------------------------------------------------------
    // Multi-connection (segmented) download
    // ------------------------------------------------------------------

    private sealed interface SegmentOutcome {
        /** Not applicable: use the single-connection path. */
        data object Skipped : SegmentOutcome
        /** Paused / cancelled / failed for good — state already written. */
        data object Stopped : SegmentOutcome
        /** The whole file is in the .part file. */
        data class Done(val bytes: Long) : SegmentOutcome
    }

    /** The server answered a range request with something other than 206. */
    private class SegmentsRefused(message: String) : IOException(message)

    /** Pause requested while splits were downloading. */
    private class PauseRequested : IOException("Paused")

    /**
     * Google Play delivery URLs are handed out per download and must not be
     * hammered with parallel ranges; every other host (GitHub, F-Droid,
     * mirrors) gets several connections. A server that refuses once is
     * remembered and served over one connection afterwards.
     */
    private fun segmentationAllowed(entity: DownloadEntity): Boolean =
        entity.source != SOURCE_PLAY && entity.taskId !in noSegmentTasks

    private fun isStopRequested(taskId: Long): Boolean =
        control[taskId] == Control.PAUSE || control[taskId] == Control.CANCEL

    /**
     * Downloads a large file over [MAX_SEGMENTS] parallel HTTP ranges, each
     * into its own "<part>.segN" file, so an interrupted download resumes
     * every segment where it stopped. Segments are then joined in place
     * (appended to segment 0) — peak disk use stays near the file size.
     */
    private suspend fun downloadSegmented(
        taskId: Long,
        entity: DownloadEntity,
        partFile: File,
        splitsTotal: Long,
    ): SegmentOutcome {
        val meta = File(partFile.path + META_SUFFIX)
        var total = if (meta.exists()) runCatching { meta.readText().trim().toLong() }.getOrNull() else null
        if (total == null) {
            total = probeRangeTotal(entity.url) ?: return SegmentOutcome.Skipped
            if (total < MIN_SEGMENTED_SIZE) return SegmentOutcome.Skipped
            if (!hasFreeSpace(total + total / segmentCount(total) + splitsTotal + STORAGE_HEADROOM)) {
                markFailed(taskId, NovaError.InsufficientStorage.userMessage)
                return SegmentOutcome.Stopped
            }
            partFile.parentFile?.mkdirs()
            meta.writeText(total.toString())
        }
        val count = segmentCount(total)
        val segmentLength = total / count
        val ranges = (0 until count).map { i ->
            val start = i * segmentLength
            val end = if (i == count - 1) total - 1 else start + segmentLength - 1
            start to end
        }
        val files = ranges.indices.map { File(partFile.path + ".seg$it") }
        val downloaded = AtomicLong(files.sumOf { if (it.exists()) it.length() else 0L })
        val progressTotal = withSplits(total, splitsTotal)
        val reporter = ProgressReporter(taskId, entity.attempts, downloaded, progressTotal)
        reporter.tick(force = true)

        try {
            coroutineScope {
                ranges.forEachIndexed { index, (start, end) ->
                    launch(dispatcherProvider.io) {
                        fetchSegment(taskId, entity.url, files[index], start, end, downloaded, reporter)
                    }
                }
            }
        } catch (refused: SegmentsRefused) {
            noSegmentTasks += taskId
            files.forEach { it.delete() }
            meta.delete()
            return SegmentOutcome.Skipped
        }

        when (control[taskId]) {
            Control.PAUSE -> {
                downloadDao.updateProgress(taskId, STATE_PAUSED, downloaded.get(), now(), null, entity.attempts)
                control.remove(taskId)
                return SegmentOutcome.Stopped
            }
            Control.CANCEL -> {
                files.forEach { it.delete() }
                meta.delete()
                downloadDao.updateProgress(taskId, STATE_CANCELLED, 0, now(), null, entity.attempts)
                control.remove(taskId)
                return SegmentOutcome.Stopped
            }
            else -> Unit
        }

        // Join: append segments 1..N to segment 0, deleting each right away.
        val head = files.first()
        FileOutputStream(head, true).channel.use { out ->
            for (file in files.drop(1)) {
                java.io.FileInputStream(file).channel.use { input ->
                    var position = 0L
                    val size = input.size()
                    while (position < size) {
                        position += input.transferTo(position, size - position, out)
                    }
                }
                file.delete()
            }
        }
        if (head.length() != total) {
            files.forEach { it.delete() }
            meta.delete()
            throw IOException("Downloaded size mismatch (${head.length()} of $total bytes)")
        }
        if (partFile.exists()) partFile.delete()
        if (!head.renameTo(partFile)) throw IOException("Could not finalize the downloaded file")
        meta.delete()
        return SegmentOutcome.Done(total)
    }

    private suspend fun fetchSegment(
        taskId: Long,
        url: String,
        file: File,
        start: Long,
        end: Long,
        downloaded: AtomicLong,
        reporter: ProgressReporter,
    ) {
        val length = end - start + 1
        var have = if (file.exists()) file.length() else 0L
        if (have > length) {
            downloaded.addAndGet(-have)
            file.delete()
            have = 0L
        }
        if (have == length) return

        val request = Request.Builder()
            .url(url)
            .header("Range", "bytes=${start + have}-$end")
            .build()
        segmentClient.newCall(request).execute().use { response ->
            if (response.code != 206) throw SegmentsRefused("HTTP ${response.code} for a range request")
            val body = response.body ?: throw IOException("Empty response body")
            FileOutputStream(file, true).use { output ->
                val input = body.byteStream()
                val buffer = ByteArray(BUFFER_SIZE)
                while (have < length) {
                    if (isStopRequested(taskId)) return
                    coroutineContext.ensureActive()
                    val read = input.read(buffer)
                    if (read == -1) break
                    val usable = min(read.toLong(), length - have).toInt()
                    output.write(buffer, 0, usable)
                    have += usable
                    downloaded.addAndGet(usable.toLong())
                    reporter.tick()
                }
                output.flush()
            }
        }
        if (have < length) throw IOException("Connection closed early (segment at $start)")
    }

    /**
     * One-byte range probe: returns the full size when the server serves
     * byte ranges of a binary file, null otherwise (single connection then).
     */
    private fun probeRangeTotal(url: String): Long? = runCatching {
        val request = Request.Builder().url(url).header("Range", "bytes=0-0").build()
        segmentClient.newCall(request).execute().use { response ->
            if (response.code != 206) return@use null
            val type = response.header("Content-Type")?.substringBefore(';')?.trim()?.lowercase()
            if (type != null && type in TEXT_CONTENT_TYPES) return@use null
            response.header("Content-Range")
                ?.substringAfterLast('/')
                ?.trim()
                ?.toLongOrNull()
                ?.takeIf { it > 0 }
        }
    }.getOrNull()

    private fun segmentCount(total: Long): Int =
        (total / SEGMENT_TARGET_SIZE).toInt().coerceIn(2, MAX_SEGMENTS)

    /**
     * Throttled progress publisher shared by parallel connections: live
     * progress + speed + ETA for the UI and notification, plus the
     * persisted byte count, at most every [DB_UPDATE_MS].
     */
    private inner class ProgressReporter(
        private val taskId: Long,
        private val attempts: Int,
        private val counter: AtomicLong,
        private val total: Long?,
    ) {
        private var lastUpdate = 0L
        private var windowStart = now()
        private var windowBytes = counter.get()
        private var speed: Long? = null

        suspend fun tick(force: Boolean = false) {
            val time = now()
            val (current, speedSnapshot) = synchronized(this) {
                if (!force && time - lastUpdate < DB_UPDATE_MS) return
                lastUpdate = time
                val bytes = counter.get()
                val elapsed = time - windowStart
                if (elapsed >= SPEED_WINDOW_MS) {
                    speed = ((bytes - windowBytes) * 1000 / elapsed).coerceAtLeast(0)
                    windowStart = time
                    windowBytes = bytes
                }
                bytes to speed
            }
            val eta = if (total != null && total > current && speedSnapshot != null && speedSnapshot > 0) {
                (total - current) * 1000 / speedSnapshot
            } else null
            publishProgress(taskId, current, total, speedSnapshot, eta)
            downloadDao.updateProgress(taskId, STATE_DOWNLOADING, current, time, null, attempts)
        }
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------


    /**
     * Google Play delivery URLs expire: a task resumed after a long pause, or
     * restored after the process was killed (its split list lived only in
     * memory), asks for a fresh delivery first. Returns the entity to
     * download, or null when the task was marked failed.
     */
    private suspend fun refreshLinksIfNeeded(entity: DownloadEntity): DownloadEntity? {
        if (entity.source != SOURCE_PLAY) return entity
        val key = taskKey(entity.packageName, entity.versionCode)
        val fetchedAt = linksFetchedAt[key]
        val known = splitsByTask.containsKey(key)
        if (known && fetchedAt != null && now() - fetchedAt < LINK_MAX_AGE_MS) return entity
        val fresh = runCatching {
            linkRefresher.get().refresh(entity.packageName, entity.versionCode, entity.source)
        }.getOrNull()
        if (fresh == null) {
            if (known) return entity
            markFailed(entity.taskId, "Download link expired. Tap Retry to request a fresh one.")
            return null
        }
        splitsByTask[key] = fresh.splits
        linksFetchedAt[key] = now()
        val updated = entity.copy(url = fresh.url, updatedAt = now())
        downloadDao.upsert(updated)
        return updated
    }
    private fun taskKey(packageName: String, versionCode: Long): String = "$packageName:$versionCode"

    private fun splitFileName(packageName: String, versionCode: Long, splitName: String): String =
        "${packageName}_${versionCode}_${splitName}"

    /** Combines the base size with the split sizes for progress reporting. */
    private fun withSplits(baseTotal: Long?, splitsTotal: Long): Long? =
        if (baseTotal != null && splitsTotal > 0) baseTotal + splitsTotal else baseTotal

    private fun splitsFor(entity: DownloadEntity): List<DownloadSplit> =
        splitsByTask[taskKey(entity.packageName, entity.versionCode)].orEmpty()

    private suspend fun findTask(packageName: String): DownloadEntity? {
        val active = downloadDao.activeTasks().firstOrNull { it.packageName == packageName }
        if (active != null) return active
        return downloadDao.observeAll().first().firstOrNull { it.packageName == packageName }
    }

    private suspend fun getEntity(taskId: Long): DownloadEntity? =
        downloadDao.observeAll().first().firstOrNull { it.taskId == taskId }

    private suspend fun markFailed(taskId: Long, message: String) {
        downloadDao.updateProgress(taskId, STATE_FAILED, 0, now(), message, MAX_ATTEMPTS)
    }

    /** Deletes the .part file plus any parallel-segment files and their size marker. */
    private fun cleanupPartFile(entity: DownloadEntity) {
        val part = File(entity.localPath + PART_SUFFIX)
        part.delete()
        part.parentFile
            ?.listFiles { file -> file.name.startsWith(part.name + ".") }
            ?.forEach { it.delete() }
    }

    /** Deletes split files and their .part siblings of one download. */
    private fun cleanupSplitFiles(entity: DownloadEntity) {
        val base = File(entity.localPath)
        val prefix = "${entity.packageName}_${entity.versionCode}_"
        base.parentFile
            ?.listFiles { file -> file.name.startsWith(prefix) }
            ?.forEach { it.delete() }
    }

    private fun hasFreeSpace(bytes: Long): Boolean {
        val stats = android.os.StatFs(context.cacheDir.absolutePath)
        return stats.availableBytes >= bytes
    }

    /**
     * Content sniff: APK / XAPK / APKM artifacts are ZIP containers. The
     * signature is the two-byte "PK" prefix; the local-file-header variant
     * (0x0304), the empty-archive (0x0506) and the spanned (0x0708) variants
     * are all accepted, so an "empty" zip or a split container is not a
     * false negative.
     */
    private fun looksLikeZipContainer(file: File): Boolean {
        if (file.length() < 4L) return false
        return runCatching {
            java.io.RandomAccessFile(file, "r").use { raf ->
                val header = ByteArray(2)
                raf.readFully(header)
                header[0] == 'P'.code.toByte() && header[1] == 'K'.code.toByte()
            }
        }.getOrDefault(false)
    }

    private fun publishProgress(
        taskId: Long,
        downloaded: Long,
        total: Long?,
        speedBps: Long?,
        eta: Long?,
    ) {
        val current = liveProgress.replayCache.firstOrNull() ?: emptyMap()
        liveProgress.tryEmit(current + (taskId to LiveProgress(taskId, downloaded, total, speedBps, eta)))
    }

    private fun now(): Long = System.currentTimeMillis()

    private fun backoffMillis(attempt: Int): Long =
        min(MAX_BACKOFF_MS, (BASE_BACKOFF_MS.toDouble() * Math.pow(2.0, (attempt - 1).toDouble())).toLong()) +
            (0..JITTER_MS).random()

    private fun String.toDownloadState(): DownloadState =
        runCatching { DownloadState.valueOf(this) }.getOrDefault(DownloadState.QUEUED)

    companion object {
        const val DOWNLOAD_DIR = "downloads"
        private const val PART_SUFFIX = ".part"
        private const val META_SUFFIX = ".meta"
        /** Files from this size on use parallel connections. */
        private const val MIN_SEGMENTED_SIZE = 8L * 1024 * 1024
        private const val SEGMENT_TARGET_SIZE = 8L * 1024 * 1024
        private const val MAX_SEGMENTS = 4
        /** Google Play delivery links older than this are re-resolved before use. */
        private const val LINK_MAX_AGE_MS = 10 * 60_000L
        private const val SPLIT_PARALLELISM = 3
        private const val BUFFER_SIZE = 64 * 1024
        private const val QUEUE_POLL_MS = 500L
        private const val NETWORK_POLL_MS = 3_000L
        private const val DB_UPDATE_MS = 400L
        private const val SPEED_WINDOW_MS = 1_000L
        private const val MAX_ATTEMPTS = 5
        private const val BASE_BACKOFF_MS = 1_000L
        private const val MAX_BACKOFF_MS = 60_000L
        private const val JITTER_MS = 500
        private const val STORAGE_HEADROOM = 32L * 1024 * 1024
        private const val STATE_QUEUED = "QUEUED"
        private const val STATE_DOWNLOADING = "DOWNLOADING"
        private const val STATE_PAUSED = "PAUSED"
        private const val STATE_COMPLETED = "COMPLETED"
        private const val STATE_FAILED = "FAILED"
        private const val STATE_CANCELLED = "CANCELLED"

        /** Content types that can never be an app package artifact. */
        private val TEXT_CONTENT_TYPES = setOf(
            "text/html",
            "text/plain",
            "application/json",
            "application/xhtml+xml",
            "text/xml",
            "application/xml",
        )
        private val TERMINAL_STATES = setOf(STATE_COMPLETED, STATE_CANCELLED)
        private val TERMINAL_DOWNLOAD_STATES = setOf(
            DownloadState.COMPLETED,
            DownloadState.FAILED,
            DownloadState.CANCELLED,
        )
    }
}
