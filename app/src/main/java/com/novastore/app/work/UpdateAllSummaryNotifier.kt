package com.novastore.app.work

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.novastore.app.MainActivity
import com.novastore.app.NovaStoreApp
import com.novastore.app.R
import com.novastore.app.core.common.AppResult
import com.novastore.app.core.datastore.SettingsDataStore
import com.novastore.app.core.installer.InstallNotifier
import com.novastore.app.domain.usecase.UpdateAllController
import com.novastore.app.domain.usecase.UpdateAllUseCase
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * One notification for a finished "Update all" / auto-update run instead
 * of one card per app: "Updated: 12" + "3 waiting for a tap · 1 failed",
 * with the app names. Shown when Nova Store is not on screen (the Updates
 * screen shows its own summary).
 */
@Singleton
class UpdateAllSummaryNotifier @Inject constructor(
    @ApplicationContext private val context: Context,
    private val controller: UpdateAllController,
    private val installNotifier: InstallNotifier,
    private val settingsDataStore: SettingsDataStore,
) {
    fun start(scope: CoroutineScope) {
        scope.launch {
            var last: AppResult<UpdateAllUseCase.Summary>? = controller.result.value
            controller.result.collect { result ->
                if (result == null || result === last) return@collect
                last = result
                if (result is AppResult.Success) runCatching { publish(result.value) }
            }
        }
    }

    @Suppress("MissingPermission")
    private suspend fun publish(summary: UpdateAllUseCase.Summary) {
        if (summary.total == 0) return
        if (installNotifier.isAppInForeground()) return
        if (!settingsDataStore.snapshot().notificationsEnabled) return
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return

        val installed = summary.results.filter { it.outcome == UpdateAllUseCase.Outcome.INSTALLED }
        val waiting = summary.results.filter { it.outcome == UpdateAllUseCase.Outcome.AWAITING_USER_CONFIRMATION }
        val failed = summary.results.filter { it.outcome == UpdateAllUseCase.Outcome.FAILED }

        val title = when {
            installed.isNotEmpty() -> context.getString(R.string.summary_updated, installed.size)
            waiting.isNotEmpty() -> context.getString(R.string.summary_waiting_title, waiting.size)
            else -> context.getString(R.string.summary_failed_title, failed.size)
        }
        val details = buildList {
            if (waiting.isNotEmpty() && installed.isNotEmpty()) add(context.getString(R.string.summary_waiting, waiting.size))
            if (failed.isNotEmpty() && (installed.isNotEmpty() || waiting.isNotEmpty())) {
                add(context.getString(R.string.summary_failed, failed.size))
            }
        }.joinToString(" · ")

        val inbox = NotificationCompat.InboxStyle().setBigContentTitle(title)
        installed.take(MAX_LINES).forEach { inbox.addLine("✓ ${it.appName}") }
        waiting.take(MAX_LINES).forEach { inbox.addLine("⏳ ${it.appName}") }
        failed.take(MAX_LINES).forEach { inbox.addLine("✗ ${it.appName}") }
        if (details.isNotEmpty()) inbox.setSummaryText(details)

        val open = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID,
            Intent(context, MainActivity::class.java)
                .setAction(MainActivity.ACTION_OPEN_UPDATES)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val names = (installed + waiting + failed).joinToString(", ") { it.appName }
        val notification = NotificationCompat.Builder(context, NovaStoreApp.CHANNEL_UPDATES)
            .setSmallIcon(R.drawable.ic_stat_nova)
            .setContentTitle(title)
            .setContentText(details.ifEmpty { names })
            .setStyle(inbox)
            .setContentIntent(open)
            .setAutoCancel(true)
            .setSilent(failed.isEmpty() && waiting.isEmpty())
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
        runCatching { manager.notify(NOTIFICATION_ID, notification) }
    }

    private companion object {
        const val NOTIFICATION_ID = 4301
        const val MAX_LINES = 8
    }
}
