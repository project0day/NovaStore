package com.novastore.app

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import com.novastore.app.core.datastore.SettingsDataStore
import com.novastore.app.core.downloader.api.DownloadRequester
import com.novastore.app.domain.repository.AccountRepository
import com.novastore.app.work.WorkScheduler
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.annotation.ExperimentalCoilApi
import coil.disk.DiskCache
import coil.memory.MemoryCache
import dagger.hilt.android.HiltAndroidApp
import java.io.File
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

@HiltAndroidApp
class NovaStoreApp : Application(), Configuration.Provider, ImageLoaderFactory {

    @Inject
    lateinit var workerFactory: HiltWorkerFactory

    @Inject
    lateinit var workScheduler: WorkScheduler

    @Inject
    lateinit var accountRepository: AccountRepository

    @Inject
    lateinit var downloadRequester: DownloadRequester

    @Inject
    lateinit var settingsDataStore: SettingsDataStore

    @Inject
    lateinit var scanProgressNotifier: com.novastore.app.work.ScanProgressNotifier

    @Inject
    lateinit var packageChangeReceiver: com.novastore.app.receiver.PackageChangeReceiver

    @Inject
    lateinit var updateNotifier: com.novastore.app.work.UpdateNotifier

    @Inject
    lateinit var updateAllSummaryNotifier: com.novastore.app.work.UpdateAllSummaryNotifier

    @Inject
    lateinit var shizukuAccess: com.novastore.app.core.installer.ShizukuAccess

    @Inject
    lateinit var settingsRepository: com.novastore.app.domain.repository.SettingsRepository

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .build()

    /**
     * Process-wide Coil ImageLoader — every AsyncImage resolves it through
     * the Application's [ImageLoaderFactory] implementation. Tuning: memory
     * cache at 20% of max memory, a 256 MB disk cache under
     * cacheDir/nova_image_cache, Cache-Control headers ignored (icon CDNs
     * and mirrors send hostile no-cache headers that would starve the disk
     * cache) and a short 120 ms global crossfade. Previously no shared
     * loader config existed, so home-grid cells decoded without any cache
     * sizing — a major source of home-screen jank.
     */
    @OptIn(ExperimentalCoilApi::class)
    override fun newImageLoader(): ImageLoader =
        ImageLoader.Builder(this)
            .memoryCache {
                MemoryCache.Builder(this@NovaStoreApp)
                    .maxSizePercent(0.20)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(File(cacheDir, "nova_image_cache"))
                    .maxSizeBytes(IMAGE_DISK_CACHE_BYTES)
                    .build()
            }
            .respectCacheHeaders(false)
            .crossfade(IMAGE_CROSSFADE_MILLIS)
            .build()

    override fun onCreate() {
        super.onCreate()
        // Play picks language splits by this locale: always the phone's
        // language, never Nova's own in-app language.
        com.novastore.playapi.PlayLocale.provider = {
            android.content.res.Resources.getSystem().configuration.locales[0]
        }
        // Error texts from the data/install layers follow the app language.
        com.novastore.app.core.ui.ErrorTranslator.install(this)
        createNotificationChannels()
        // Visible progress for repository loading / update scans.
        scanProgressNotifier.start(appScope)
        // "Updates available" follows the update list from every scan source.
        updateNotifier.start(appScope)
        // Installed/Updates lists follow installs and uninstalls instantly.
        runCatching { packageChangeReceiver.register(this, appScope) }
        // One summary notification per finished "Update all" / auto-update.
        updateAllSummaryNotifier.start(appScope)
        // Shizuku binder arrives asynchronously: follow it from the start.
        runCatching { shizukuAccess.start() }
        trackVisibility()
        followShizukuGrant()
        // Schedule the update scan and the auto-update from settings, and
        // re-schedule whenever one of their settings changes.
        appScope.launch {
            settingsDataStore.settings
                .map { s ->
                    listOf(s.automaticUpdates, s.autoUpdateNightOnly, s.wifiOnly, s.chargingOnly, s.schedule, s.mobileDataAllowed)
                }
                .distinctUntilChanged()
                .collect {
                    runCatching { workScheduler.schedulePeriodicScan() }
                    runCatching { workScheduler.scheduleAutoUpdate() }
                }
        }
        // Restore the persisted Google Play session (if any) in the background.
        appScope.launch { accountRepository.start() }
        // Housekeeping: auto-clean completed downloads past their age.
        appScope.launch {
            runCatching {
                val days = settingsDataStore.downloadsAutoCleanDaysSnapshot()
                if (days > 0) {
                    downloadRequester.purgeCompletedOlderThan(TimeUnit.DAYS.toMillis(days.toLong()))
                }
            }
        }
    }

    /**
     * Feeds [com.novastore.app.core.common.AppVisibility]. When the user
     * leaves the store, the "Updates available" card is refreshed (silently:
     * what was on screen already counts as seen). While a store screen is
     * visible, a running Shizuku that has not allowed Nova Store yet is
     * asked once per launch — so one tap on "Allow" makes every later
     * update install without any dialog.
     */
    /** The Shizuku "Allow Nova Store?" prompt is shown at most once per launch. */
    @Volatile
    private var askedShizuku = false

    private fun askShizukuOnce() {
        if (askedShizuku || !com.novastore.app.core.common.AppVisibility.isVisible) return
        if (shizukuAccess.state.value == com.novastore.app.core.installer.ShizukuState.PERMISSION_REQUIRED) {
            askedShizuku = true
            shizukuAccess.requestPermission()
        }
    }

    private fun trackVisibility() {

        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: android.app.Activity) {
                com.novastore.app.core.common.AppVisibility.onResumed()
                val state = runCatching { shizukuAccess.refresh() }.getOrNull()
                if (!askedShizuku && state == com.novastore.app.core.installer.ShizukuState.PERMISSION_REQUIRED) {
                    askedShizuku = true
                    shizukuAccess.requestPermission()
                }
            }

            override fun onActivityPaused(activity: android.app.Activity) {
                com.novastore.app.core.common.AppVisibility.onPaused()
                appScope.launch {
                    kotlinx.coroutines.delay(1_500)
                    if (!com.novastore.app.core.common.AppVisibility.isVisible) updateNotifier.refresh()
                }
            }

            override fun onActivityCreated(activity: android.app.Activity, savedInstanceState: android.os.Bundle?) = Unit
            override fun onActivityStarted(activity: android.app.Activity) = Unit
            override fun onActivityStopped(activity: android.app.Activity) = Unit
            override fun onActivitySaveInstanceState(activity: android.app.Activity, outState: android.os.Bundle) = Unit
            override fun onActivityDestroyed(activity: android.app.Activity) = Unit
        })
    }

    /** Shizuku access granted → silent installation is switched on right away. */
    private fun followShizukuGrant() {
        appScope.launch {
            var previous = shizukuAccess.state.value
            shizukuAccess.state.collect { state ->
                val granted = previous == com.novastore.app.core.installer.ShizukuState.PERMISSION_REQUIRED &&
                    state == com.novastore.app.core.installer.ShizukuState.READY
                previous = state
                // Shizuku started while a store screen is open: ask right away.
                if (state == com.novastore.app.core.installer.ShizukuState.PERMISSION_REQUIRED) askShizukuOnce()
                // Shizuku uninstalled: leave the Shizuku-only mode.
                if (state == com.novastore.app.core.installer.ShizukuState.NOT_INSTALLED) {
                    settingsRepository.update { current ->
                        if (current.installationMode == com.novastore.app.core.model.InstallationMode.SHIZUKU) {
                            current.copy(installationMode = com.novastore.app.core.model.InstallationMode.AUTOMATIC)
                        } else {
                            current
                        }
                    }
                }
                if (granted) {
                    settingsRepository.update { current ->
                        current.copy(
                            confirmBeforeInstallation = false,
                            installationMode = when (current.installationMode) {
                                com.novastore.app.core.model.InstallationMode.STANDARD,
                                com.novastore.app.core.model.InstallationMode.MANAGED,
                                -> com.novastore.app.core.model.InstallationMode.AUTOMATIC
                                else -> current.installationMode
                            },
                        )
                    }
                }
            }
        }
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannels(
            listOf(
                NotificationChannel(
                    CHANNEL_UPDATES,
                    getString(R.string.channel_updates),
                    NotificationManager.IMPORTANCE_DEFAULT,
                ),
                NotificationChannel(
                    CHANNEL_DOWNLOADS,
                    getString(R.string.channel_downloads),
                    NotificationManager.IMPORTANCE_LOW,
                ),
                NotificationChannel(
                    CHANNEL_INSTALLATION,
                    getString(R.string.channel_installation),
                    NotificationManager.IMPORTANCE_HIGH,
                ),
                // Repository / update-scan progress: visible in the shade and
                // status bar (LOW channels are hidden in "silent" sections on
                // many ROMs), but the notification itself never makes a sound.
                NotificationChannel(
                    CHANNEL_SCAN,
                    getString(R.string.channel_scan),
                    NotificationManager.IMPORTANCE_DEFAULT,
                ).apply {
                    setSound(null, null)
                    enableVibration(false)
                    setShowBadge(false)
                },
                NotificationChannel(
                    CHANNEL_ERRORS,
                    getString(R.string.channel_errors),
                    NotificationManager.IMPORTANCE_DEFAULT,
                ),
            ),
        )
    }

    companion object {
        private const val IMAGE_DISK_CACHE_BYTES = 256L * 1024 * 1024
        private const val IMAGE_CROSSFADE_MILLIS = 120
        const val CHANNEL_UPDATES = "updates"
        const val CHANNEL_DOWNLOADS = "downloads"
        const val CHANNEL_INSTALLATION = "installation"
        const val CHANNEL_ERRORS = "errors"
        const val CHANNEL_SCAN = "scan_progress"
    }
}
