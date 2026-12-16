package com.novastore.app.domain.usecase

import com.novastore.app.core.common.AppResult
import com.novastore.app.core.downloader.api.DownloadRequester
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Runs "Update all" in the APPLICATION scope instead of a screen's
 * ViewModel: the user taps "Update all", minimizes Nova Store and every
 * update keeps downloading and installing. While it runs, the download
 * service stays in the foreground so Android does not kill the process.
 * Apps that Android lets update silently are installed without a tap;
 * the others each get their own "tap to install" notification.
 */
@Singleton
class UpdateAllController @Inject constructor(
    private val updateAll: UpdateAllUseCase,
    private val downloadRequester: DownloadRequester,
    private val installNotifier: com.novastore.app.core.installer.InstallNotifier,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val running = MutableStateFlow(false)
    val inProgress: StateFlow<Boolean> = running.asStateFlow()

    private val lastResult = MutableStateFlow<AppResult<UpdateAllUseCase.Summary>?>(null)
    val result: StateFlow<AppResult<UpdateAllUseCase.Summary>?> = lastResult.asStateFlow()

    /** Starts "Update all" unless it is already running. Returns false when it was. */
    fun start(onFinished: (AppResult<UpdateAllUseCase.Summary>) -> Unit = {}): Boolean {
        synchronized(this) {
            if (running.value) return false
            running.value = true
        }
        lastResult.value = null
        downloadRequester.acquireKeepAlive(KEEP_ALIVE_TAG)
        installNotifier.batchActive = true
        scope.launch {
            val outcome = try {
                updateAll()
            } catch (t: Throwable) {
                if (t is kotlinx.coroutines.CancellationException) throw t
                AppResult.failure(com.novastore.app.core.model.NovaError.Unknown(userMessage = t.message ?: "Update all failed"))
            } finally {
                downloadRequester.releaseKeepAlive(KEEP_ALIVE_TAG)
                installNotifier.batchActive = false
                running.value = false
            }
            lastResult.value = outcome
            onFinished(outcome)
        }
        return true
    }

    /** Background auto-update: runs (or joins) "Update all" and waits until it ends. */
    suspend fun runAndAwait() {
        start()
        inProgress.first { !it }
    }

    fun clearResult() {
        lastResult.value = null
    }

    private companion object {
        const val KEEP_ALIVE_TAG = "update_all"
    }
}
