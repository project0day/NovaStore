package com.novastore.app.core.downloader

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import android.text.format.Formatter
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.novastore.app.core.downloader.api.DownloadTaskInfo
import com.novastore.app.core.model.DownloadState
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.launch

/**
 * Keeps downloads (and "Update all") running while Nova Store is minimized:
 * a foreground worker whose notification shows the live progress — app
 * name, percent, speed and time left, or "N apps" with one line each.
 */
@HiltWorker
class DownloadWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParameters: WorkerParameters,
    private val downloadEngine: DownloadEngine,
) : CoroutineWorker(appContext, workerParameters) {

    @OptIn(kotlinx.coroutines.FlowPreview::class)
    override suspend fun doWork(): Result = coroutineScope {
        // Android 12+ may refuse a foreground start from the background; the
        // worker then still runs as an expedited job.
        runCatching { setForeground(createForegroundInfo(emptyList())) }
        downloadEngine.kickQueue()

        val progressJob = launch {
            downloadEngine.observeQueue()
                .sample(NOTIFICATION_REFRESH_MS)
                .collect { tasks -> updateNotification(tasks) }
        }

        // Stay alive while the engine has work; constraints are enforced by
        // the engine itself based on user settings.
        var idleTicks = 0
        while (!isStopped) {
            if (downloadEngine.hasPendingWork()) {
                idleTicks = 0
            } else {
                idleTicks++
                if (idleTicks >= IDLE_TICKS_BEFORE_FINISH) break
            }
            delay(POLL_MS)
        }
        progressJob.cancel()
        Result.success()
    }

    override suspend fun getForegroundInfo(): ForegroundInfo = createForegroundInfo(emptyList())

    @Suppress("MissingPermission")
    private fun updateNotification(tasks: List<DownloadTaskInfo>) {
        val manager = NotificationManagerCompat.from(applicationContext)
        if (!manager.areNotificationsEnabled()) return
        runCatching { manager.notify(NOTIFICATION_ID, buildNotification(tasks)) }
    }

    private fun createForegroundInfo(tasks: List<DownloadTaskInfo>): ForegroundInfo {
        val notification = buildNotification(tasks)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(all: List<DownloadTaskInfo>): Notification {
        val context = applicationContext
        val active = all.filter { it.state == DownloadState.DOWNLOADING || it.state == DownloadState.QUEUED }
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
        context.packageManager.getLaunchIntentForPackage(context.packageName)?.let { launch ->
            builder.setContentIntent(
                PendingIntent.getActivity(context, NOTIFICATION_ID, launch, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE),
            )
        }

        when {
            active.isEmpty() -> {
                val working = downloadEngine.isHeldAlive()
                builder.setContentTitle(context.getString(if (working) R.string.dl_installing_title else R.string.dl_preparing_title))
                    .setProgress(0, 0, true)
            }
            active.size == 1 -> {
                val task = active.first()
                builder.setContentTitle(task.appName)
                    .setContentText(describe(task))
                applyProgress(builder, task.downloadedBytes, task.totalBytes)
            }
            else -> {
                val downloaded = active.sumOf { it.downloadedBytes }
                val total = active.takeIf { list -> list.all { (it.totalBytes ?: 0) > 0 } }?.sumOf { it.totalBytes ?: 0 }
                val speed = active.sumOf { it.speedBytesPerSec ?: 0 }
                val title = context.getString(R.string.dl_many_title, active.size)
                val summary = if (speed > 0) context.getString(R.string.dl_speed, Formatter.formatShortFileSize(context, speed)) else null
                val inbox = NotificationCompat.InboxStyle().setBigContentTitle(title)
                active.take(MAX_LINES).forEach { inbox.addLine("${it.appName} — ${describe(it)}") }
                if (summary != null) inbox.setSummaryText(summary)
                builder.setContentTitle(title)
                    .setContentText(active.joinToString(", ") { it.appName })
                    .setSubText(summary)
                    .setStyle(inbox)
                    .setNumber(active.size)
                applyProgress(builder, downloaded, total)
            }
        }
        return builder.build()
    }

    private fun applyProgress(builder: NotificationCompat.Builder, done: Long, total: Long?) {
        if (total != null && total > 0) {
            builder.setProgress(PROGRESS_MAX, ((done * PROGRESS_MAX) / total).toInt().coerceIn(0, PROGRESS_MAX), false)
        } else {
            builder.setProgress(0, 0, true)
        }
    }

    /** "45% · 3.2 MB/s · 0:12 left" (queued: "Waiting…"). */
    private fun describe(task: DownloadTaskInfo): String {
        val context = applicationContext
        if (task.state == DownloadState.QUEUED) return context.getString(R.string.dl_waiting)
        val parts = mutableListOf<String>()
        if ((task.totalBytes ?: 0) > 0) parts += "${task.progressPercent}%"
        task.speedBytesPerSec?.takeIf { it > 0 }?.let {
            parts += context.getString(R.string.dl_speed, Formatter.formatShortFileSize(context, it))
        }
        task.etaMillis?.takeIf { it > 0 }?.let { eta ->
            val seconds = eta / 1000
            parts += context.getString(R.string.dl_left, "%d:%02d".format(seconds / 60, seconds % 60))
        }
        return parts.joinToString(" · ")
    }

    companion object {
        const val UNIQUE_WORK_NAME = "nova_download_queue"
        private const val CHANNEL_ID = "downloads"
        private const val NOTIFICATION_ID = 42
        private const val POLL_MS = 2_000L
        private const val NOTIFICATION_REFRESH_MS = 1_000L
        /** Grace period after the last download: verification + install follow. */
        private const val IDLE_TICKS_BEFORE_FINISH = 10
        private const val PROGRESS_MAX = 1000
        private const val MAX_LINES = 6
    }
}
