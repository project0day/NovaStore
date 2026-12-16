package com.novastore.app.work

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.novastore.app.core.common.AppResult
import com.novastore.app.core.datastore.SettingsDataStore
import com.novastore.app.core.model.UpdateConfidence
import com.novastore.app.domain.repository.UpdatesRepository
import com.novastore.app.domain.usecase.CheckForUpdatesUseCase
import com.novastore.app.domain.usecase.UpdateAllController
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import java.util.Calendar

/**
 * "Automatic updates" for real: checks for updates and installs them all
 * in the background (the same pipeline as "Update all"). Scheduled by
 * [WorkScheduler] — at night by default, on Wi-Fi / while charging as set
 * in Settings. Silent where Android allows it (Shizuku, root, apps Nova
 * Store installed); the rest get one "tap to install" notification each.
 */
@HiltWorker
class AutoUpdateWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParameters: WorkerParameters,
    private val settingsDataStore: SettingsDataStore,
    private val checkForUpdates: CheckForUpdatesUseCase,
    private val updatesRepository: UpdatesRepository,
    private val updateAllController: UpdateAllController,
) : CoroutineWorker(appContext, workerParameters) {

    override suspend fun doWork(): Result {
        val settings = settingsDataStore.snapshot()
        if (!settings.automaticUpdates) return Result.success()
        if (settings.autoUpdateNightOnly && !isNight()) return Result.success()

        if (checkForUpdates() is AppResult.Failure) {
            return if (runAttemptCount < MAX_ATTEMPTS) Result.retry() else Result.success()
        }
        val ignored = settingsDataStore.ignoredUpdatesSnapshot()
        val pending = updatesRepository.currentCandidates()
            .filter { it.confidence == UpdateConfidence.EXACT }
            .filterNot { c ->
                val pkg = c.installed.packageName
                pkg in ignored || "$pkg@${c.available.versionCode}" in ignored
            }
        if (pending.isEmpty()) return Result.success()

        updateAllController.runAndAwait()
        return Result.success()
    }

    /** Night window, with slack for Doze delaying the job a little. */
    private fun isNight(): Boolean {
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        return hour in NIGHT_START_HOUR until NIGHT_END_HOUR
    }

    companion object {
        const val UNIQUE_NAME = "nova_auto_update"
        const val NIGHT_START_HOUR = 2
        const val NIGHT_END_HOUR = 7
        private const val MAX_ATTEMPTS = 3
    }
}
