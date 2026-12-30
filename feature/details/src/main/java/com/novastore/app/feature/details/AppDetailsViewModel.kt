package com.novastore.app.feature.details

import android.os.Build
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.novastore.app.core.common.AppResult
import com.novastore.app.core.model.AppReview
import com.novastore.app.core.model.AppVersion
import com.novastore.app.core.model.InstallResult
import com.novastore.app.core.model.InstallationMode
import com.novastore.app.core.model.InstalledApp
import com.novastore.app.core.model.RemoteAppDetails
import com.novastore.app.core.model.SOURCE_APKPURE
import com.novastore.app.core.model.UpdateCandidate
import com.novastore.app.core.model.UpdateState
import com.novastore.app.core.ui.R as UiR
import com.novastore.app.core.downloader.api.DownloadTaskInfo
import com.novastore.app.domain.repository.InstalledAppsRepository
import com.novastore.app.domain.repository.SettingsRepository
import com.novastore.app.domain.repository.UpdatesRepository
import com.novastore.app.domain.usecase.DownloadUpdateUseCase
import com.novastore.app.domain.usecase.GetAppDetailsUseCase
import com.novastore.app.domain.usecase.GetAppReviewsUseCase
import com.novastore.app.domain.usecase.GetDownloadQueueUseCase
import com.novastore.app.domain.usecase.InstallPackageUseCase
import com.novastore.app.domain.usecase.VerifyArtifactUseCase
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class DetailsAction { INSTALL, UPDATE, UP_TO_DATE, UNAVAILABLE }

/** Why the action button is disabled — rendered localized in the UI. */
enum class UnavailableReason { NO_VERSIONS, INCOMPATIBLE, SIGNATURE, PAID }

/** Localizable post-install / management notices. */
sealed class DetailsNotice {
    /** Install finished; [version] is the installed version name. */
    data class Installed(val version: String?) : DetailsNotice()

    /** Android shows a system confirmation dialog. */
    data object NeedsConfirmation : DetailsNotice()

    /** Installation failed. */
    data object InstallFailed : DetailsNotice()

    /** The user dismissed the system install dialog — neutral, not red. */
    data object InstallCancelled : DetailsNotice()

    /** Uninstall was launched in the system. */
    data object UninstallStarted : DetailsNotice()
}

data class AppDetailsUiState(
    val loading: Boolean = true,
    val details: RemoteAppDetails? = null,
    val installed: InstalledApp? = null,
    /** The release page (GitHub / GitLab / Codeberg) this app's updates come from, if any. */
    val releaseLink: com.novastore.app.domain.repository.ReleaseTrackingRepository.Link? = null,
    /** The version Nova Store would install: compatible device, matching signature. */
    val bestVersion: AppVersion? = null,
    val action: DetailsAction = DetailsAction.UNAVAILABLE,
    /** Why nothing can be installed, when [action] is UNAVAILABLE. */
    val unavailableReason: UnavailableReason? = null,
    val busy: Boolean = false,
    val error: String? = null,
    /** Localized error banner, a core/ui string resource (mirror-browser cases). */
    val errorRes: Int? = null,
    val notice: DetailsNotice? = null,
    /** Latest user reviews from the anonymous Play feed; empty when none. */
    val reviews: List<AppReview> = emptyList(),
    /** True while the review feed is being fetched. */
    val reviewsLoading: Boolean = false,
    /** What the list showed for this app — instant header while loading. */
    val preview: com.novastore.app.core.model.RemoteApp? = null,
    /**
     * The page is on screen but more is still arriving (Google Play rating,
     * screenshots, mirror versions): empty blocks show placeholders, not gaps.
     */
    val enriching: Boolean = false,
    /**
     * The installed app is signed with a different key than the offered
     * build (a mod or a rebuilt copy): it cannot be updated in place.
     */
    val foreignSignature: Boolean = false,
    /** APKMirror's download page, shown in the in-app APKMirror window. */
    val apkMirrorPage: String? = null,
) {
    val isInstalled: Boolean get() = installed != null
    val updateAvailable: Boolean get() = action == DetailsAction.UPDATE
}

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class AppDetailsViewModel @Inject constructor(
    private val getAppDetails: GetAppDetailsUseCase,
    private val getAppReviews: GetAppReviewsUseCase,
    private val downloadUpdate: DownloadUpdateUseCase,
    private val verifyArtifact: VerifyArtifactUseCase,
    private val installPackage: InstallPackageUseCase,
    private val installedAppsRepository: InstalledAppsRepository,
    private val updatesRepository: UpdatesRepository,
    private val settingsRepository: SettingsRepository,
    private val settingsDataStore: com.novastore.app.core.datastore.SettingsDataStore,
    private val catalogRepository: com.novastore.app.domain.repository.CatalogRepository,
    private val releaseTracking: com.novastore.app.domain.repository.ReleaseTrackingRepository,
    private val playStoreRepository: com.novastore.app.domain.repository.PlayStoreRepository,
    downloadQueue: GetDownloadQueueUseCase,
) : ViewModel() {

    private val state = MutableStateFlow(AppDetailsUiState())
    val uiState: StateFlow<AppDetailsUiState> = state.asStateFlow()

    private var packageName: String? = null

    /**
     * The installed package behind this page. Same as [packageName], except
     * for release-page apps (`github.owner.repo`): their real package is
     * known once Nova installed them.
     */
    private var installedPackage: String? = null

    /**
     * Live download task for the app on screen — REAL progress (percent,
     * bytes, speed, ETA) for the busy bar. The screen swaps the indeterminate
     * "busy" indicator for a determinate one whenever this task reports
     * DOWNLOADING, so an install shows an actual moving scale instead of a
     * fast cycling bar.
     */
    private val packageFlow = MutableStateFlow<String?>(null)
    val downloadTask: StateFlow<DownloadTaskInfo?> = packageFlow
        .flatMapLatest { pkg ->
            if (pkg == null) {
                flowOf(null)
            } else {
                downloadQueue().map { tasks -> tasks.firstOrNull { it.packageName == pkg } }
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    /** Heart state of the app on screen. */
    val isFavorite: StateFlow<Boolean> = kotlinx.coroutines.flow.combine(
        settingsDataStore.favorites,
        packageFlow,
    ) { favorites, pkg -> pkg != null && favorites.any { it.packageName == pkg } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    fun toggleFavorite() {
        val pkg = packageName ?: return
        val ui = state.value
        val entry = com.novastore.app.core.datastore.FavoriteApp(
            packageName = pkg,
            name = ui.details?.app?.name ?: ui.installed?.appName ?: pkg,
            iconUrl = ui.details?.app?.iconUrl,
        )
        viewModelScope.launch { settingsDataStore.setFavorite(entry, !isFavorite.value) }
    }

    private var loadJob: kotlinx.coroutines.Job? = null

    fun load(pkg: String) {
        if (packageName == pkg && (state.value.details != null || loadJob?.isActive == true)) {
            packageFlow.value = pkg
            return
        }
        packageName = pkg
        installedPackage = pkg
        packageFlow.value = pkg
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            state.update {
                it.copy(
                    loading = true,
                    enriching = true,
                    error = null,
                    errorRes = null,
                    reviews = emptyList(),
                    reviewsLoading = false,
                    preview = catalogRepository.preview(pkg),
                    details = null,
                    releaseLink = null,
                    foreignSignature = false,
                )
            }
            launch {
                val flagged = runCatching {
                    updatesRepository.currentCandidates().any {
                        it.installed.packageName == pkg &&
                            it.confidence == com.novastore.app.core.model.UpdateConfidence.FOREIGN_SIGNATURE
                    }
                }.getOrDefault(false)
                if (flagged && packageName == pkg) state.update { it.copy(foreignSignature = true) }
            }
            // Everything starts at once: reviews no longer wait for the page.
            // Synthetic GitHub/GitLab release apps have no Play review feed.
            val releaseKey = com.novastore.app.core.model.isReleaseCatalogKey(pkg)
            if (!releaseKey) {
                loadReviews(pkg)
            }
            val installedLookup = async {
                val real = if (releaseKey) runCatching { releaseTracking.packageFor(pkg) }.getOrNull() else pkg
                installedPackage = real
                real?.let { installedAppsRepository.refresh(it) }
            }
            launch {
                installedLookup.await()
                val link = runCatching { releaseTracking.linkFor(installedPackage ?: pkg) }.getOrNull()
                if (packageName == pkg) state.update { it.copy(releaseLink = link) }
            }
            try {
                getAppDetails.progressive(pkg).collect { details ->
                    val installed = installedLookup.await()
                    state.update {
                        resolve(it.copy(details = details ?: it.details, installed = installed, loading = details == null && it.details == null))
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                state.update { it.copy(error = t.message ?: t::class.simpleName) }
            }
            val installed = installedLookup.await()
            state.update { resolve(it.copy(installed = installed, loading = false, enriching = false)) }
        }
    }

    /** Fetches the anonymous Play review feed; failures degrade to no reviews. */
    private fun loadReviews(pkg: String) {
        viewModelScope.launch {
            state.update { it.copy(reviewsLoading = true) }
            val reviews = try {
                getAppReviews(pkg)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                emptyList()
            }
            // A different package was opened while the feed was in flight.
            if (packageName == pkg) {
                state.update { it.copy(reviews = reviews, reviewsLoading = false) }
            }
        }
    }

    /** Download → verify → install the best available version. */
    fun installOrUpdate() {
        val current = state.value
        val version = current.bestVersion ?: return
        val appName = current.details?.app?.name ?: version.packageName
        viewModelScope.launch {
            // The mirror-takeover notice stays visible through the busy phase;
            // it is replaced by the final install result below.
            state.update { ui ->
                ui.copy(
                    busy = true,
                    error = null,
                    errorRes = null,
                    notice = null,
                )
            }

            val installed = current.installed ?: InstalledApp(
                packageName = version.packageName,
                appName = appName,
                versionName = null,
                versionCode = 0,
                firstInstallTime = 0,
                lastUpdateTime = 0,
                installerSource = null,
                signingCertDigest = null,
                isSystemApp = false,
            )
            val requested = UpdateCandidate(installed = installed, available = version, source = version.source)
            // Mirror/web versions are delivered by Google Play when it has the build.
            val candidate = downloadUpdate.prepare(requested)
            // An APKMirror build is fetched in the in-app APKMirror window;
            // the file it hands over continues below on the next pass.
            if (candidate.available.source == com.novastore.app.core.model.SOURCE_APKMIRROR &&
                !playStoreRepository.hasMirrorOverride(version.packageName)
            ) {
                val page = playStoreRepository.apkMirrorPage(version.packageName, candidate.available.versionCode)
                if (page != null) {
                    state.update { it.copy(busy = false, apkMirrorPage = page) }
                    return@launch
                }
            }
            updatesRepository.saveCandidate(candidate, UpdateState.DISCOVERED)

            val file = when (val download = downloadUpdate(candidate)) {
                is AppResult.Failure -> {
                    android.util.Log.w("NovaInstall", "download failed: ${download.error}")
                    return@launch fail(download.error.localizedMessage)
                }
                is AppResult.Success -> download.value
            }
            val verified = when (val verification = verifyArtifact(candidate, file)) {
                is AppResult.Failure -> {
                    android.util.Log.w("NovaInstall", "verification failed: ${verification.error}")
                    if (verification.error is com.novastore.app.core.model.NovaError.SignatureMismatch &&
                        current.installed != null
                    ) {
                        // Same verdict as the Updates screen: a clear choice, not an error.
                        updatesRepository.saveCandidate(
                            candidate.copy(confidence = com.novastore.app.core.model.UpdateConfidence.FOREIGN_SIGNATURE),
                            UpdateState.DISCOVERED,
                        )
                        state.update { it.copy(busy = false, foreignSignature = true, error = null, errorRes = null) }
                        return@launch
                    }
                    return@launch fail(verification.error.localizedMessage)
                }
                is AppResult.Success -> verification.value
            }

            val settings = settingsRepository.settings.first()
            val mode = if (settings.confirmBeforeInstallation) InstallationMode.STANDARD else settings.installationMode
            when (val install = installPackage(verified.plan, mode)) {
                is AppResult.Failure -> {
                    android.util.Log.w("NovaInstall", "install failed: ${install.error}")
                    return@launch fail(install.error.localizedMessage)
                }
                is AppResult.Success -> {
                    val notice = when (install.value) {
                        is InstallResult.Success -> {
                            updatesRepository.remove(version.packageName)
                            updatesRepository.clearFinished()
                            DetailsNotice.Installed(version.versionName)
                        }
                        is InstallResult.UserActionRequired -> DetailsNotice.NeedsConfirmation
                        is InstallResult.Cancelled -> DetailsNotice.InstallCancelled
                        is InstallResult.Failure -> DetailsNotice.InstallFailed
                    }
                    // Release-page apps install under their real package.
                    val realPackage = verified.plan.packageName
                    if (realPackage != version.packageName) installedPackage = realPackage
                    val refreshed = installedAppsRepository.refresh(realPackage)
                    state.update { resolve(it.copy(installed = refreshed, busy = false, notice = notice)) }
                }
            }
        }
    }

    private fun fail(message: String) {
        state.update { it.copy(busy = false, error = message, errorRes = null, notice = null) }
    }

    private fun failLocalized(res: Int) {
        state.update { it.copy(busy = false, error = null, errorRes = res, notice = null) }
    }

    /** Picks the version to install and the action to offer. */
    private fun resolve(ui: AppDetailsUiState): AppDetailsUiState {
        val details = ui.details ?: return ui.copy(bestVersion = null, action = DetailsAction.UNAVAILABLE)
        val installed = ui.installed
        val deviceAbis = Build.SUPPORTED_ABIS.toSet()

        val runnable = details.versions.filter { version ->
            (version.minSdk == null || version.minSdk!! <= Build.VERSION.SDK_INT) &&
                (version.nativeCode.isEmpty() || version.nativeCode.any { it in deviceAbis })
        }
        val installable = runnable.filter { version ->
            val installedSigner = installed?.signingCertDigest
            installedSigner == null || version.signer == null || version.signer.equals(installedSigner, ignoreCase = true)
        }
        // Paid Play builds can not be delivered without a purchase — they
        // never become the install target while anything free exists.
        val deliverable = installable.filterNot { it.isPaid }
        val best = pickBest(deliverable, installed)
        val paidOnly = best == null && installable.any { it.isPaid }

        // Same version NAME = same release, whatever the codes say (device
        // variants, mirror codes) — never an "11.0.3 → 11.0.3" Update button.
        val sameVersion = best != null && installed != null &&
            normalize(best.versionName) != null &&
            normalize(best.versionName) == normalize(installed.versionName)
        val sameMirrorVersion = sameVersion
        val effectiveBest = if (sameMirrorVersion) null else best

        val (action, reason) = when {
            paidOnly -> DetailsAction.UNAVAILABLE to UnavailableReason.PAID
            best == null && details.versions.isEmpty() ->
                DetailsAction.UNAVAILABLE to UnavailableReason.NO_VERSIONS
            best == null && runnable.isEmpty() ->
                DetailsAction.UNAVAILABLE to UnavailableReason.INCOMPATIBLE
            best == null ->
                DetailsAction.UNAVAILABLE to UnavailableReason.SIGNATURE
            sameMirrorVersion -> DetailsAction.UP_TO_DATE to null
            installed == null -> DetailsAction.INSTALL to null
            effectiveBest != null && isNewerThanInstalled(effectiveBest, installed) ->
                DetailsAction.UPDATE to null
            else -> DetailsAction.UP_TO_DATE to null
        }
        return ui.copy(bestVersion = effectiveBest ?: best, action = action, unavailableReason = reason)
    }

    /**
     * Version choice by signing key: Android only accepts an update signed
     * like the installed app. Repository builds with a matching signer win;
     * otherwise Google Play's own build (the developer's key); then any other
     * source. For fresh installs: repository → Play → mirrors/releases.
     */
    private fun pickBest(installable: List<AppVersion>, installed: InstalledApp?): AppVersion? {
        val signer = installed?.signingCertDigest
        val verified = installable.filter { it.signer != null && (signer == null || it.signer.equals(signer, ignoreCase = true)) }
        val play = installable.filter { it.source == com.novastore.app.core.model.SOURCE_PLAY }
        val rest = installable.filter { it.signer == null && it.source != com.novastore.app.core.model.SOURCE_PLAY }
        val groups = if (installed != null && signer != null) {
            listOf(installable.filter { it.signer != null && it.signer.equals(signer, ignoreCase = true) }, play, rest)
        } else {
            listOf(verified, play, rest)
        }
        return groups.firstOrNull { it.isNotEmpty() }?.let {
            com.novastore.app.core.model.preferDirectDownload(it, installed?.versionCode?.toLong()?.takeIf { code -> code > 0 })
        }
    }

    /** Mirror codes are not Android versionCodes: their NAME must be newer. */
    private fun isNewerThanInstalled(version: AppVersion, installed: InstalledApp): Boolean {
        if (version.source in com.novastore.app.core.model.RELEASE_SOURCES) {
            return com.novastore.app.core.model.ReleaseVersions.isNewer(installed.versionName, version.versionName) == true
        }
        if (isMirrorSource(version.source)) {
            val available = normalize(version.versionName) ?: return false
            val current = normalize(installed.versionName) ?: return false
            return com.novastore.app.core.model.VersionComparator.compareVersionNames(current, available) < 0
        }
        return version.versionCode > installed.versionCode
    }

    private fun isMirrorSource(source: String): Boolean =
        com.novastore.app.core.model.isMirrorSource(source)

    private fun normalize(name: String?): String? =
        name?.trim()?.removePrefix("v")?.removePrefix("V")?.lowercase()?.takeIf { it.isNotEmpty() }

    /** The APKMirror window caught the file: Nova downloads, checks and installs it. */
    fun onApkMirrorFile(url: String, fileName: String, sizeBytes: Long?) {
        val version = state.value.bestVersion ?: return
        state.update { it.copy(apkMirrorPage = null) }
        viewModelScope.launch {
            playStoreRepository.registerMirrorOverride(version.packageName, url, fileName, sizeBytes, version.versionCode)
            installOrUpdate()
        }
    }

    fun closeApkMirror() {
        state.update { it.copy(apkMirrorPage = null) }
    }

    fun dismissNotice() {
        state.update { it.copy(notice = null) }
    }

    fun dismissError() {
        state.update { it.copy(error = null, errorRes = null) }
    }

    // ------------------------------------------------------------------
    // Local app management (installed apps that may not be in the catalog)
    // ------------------------------------------------------------------

    /** Hides this exact update of a differently signed app. */
    fun hideForeignUpdate() {
        val pkg = installedPackage ?: packageName ?: return
        val code = state.value.bestVersion?.versionCode ?: return
        viewModelScope.launch {
            settingsDataStore.ignoreVersion(pkg, code)
            updatesRepository.remove(pkg)
            state.update { it.copy(foreignSignature = false) }
        }
    }

    /** Clears the verdict and tries the update again (it is checked anew). */
    fun retryForeignUpdate() {
        val pkg = installedPackage ?: packageName ?: return
        viewModelScope.launch {
            updatesRepository.remove(pkg)
            state.update { it.copy(foreignSignature = false) }
            installOrUpdate()
        }
    }

    /** Opens the Android uninstall confirmation for this package. */
    fun uninstall() {
        val pkg = installedPackage ?: packageName ?: return
        viewModelScope.launch {
            when (val result = installedAppsRepository.uninstall(pkg)) {
                is AppResult.Failure -> state.update { it.copy(error = result.error.localizedMessage) }
                is AppResult.Success -> state.update { it.copy(notice = DetailsNotice.UninstallStarted) }
            }
        }
    }

    /** Launches the app's main activity. */
    fun openApp() {
        val pkg = installedPackage ?: packageName ?: return
        viewModelScope.launch {
            when (val result = installedAppsRepository.openApp(pkg)) {
                is AppResult.Failure -> state.update { it.copy(error = result.error.localizedMessage) }
                is AppResult.Success -> Unit
            }
        }
    }

    /** Opens the system App info settings page. */
    fun openAppSettings() {
        val pkg = installedPackage ?: packageName ?: return
        viewModelScope.launch {
            when (val result = installedAppsRepository.openAppSettings(pkg)) {
                is AppResult.Failure -> state.update { it.copy(error = result.error.localizedMessage) }
                is AppResult.Success -> Unit
            }
        }
    }

    /** Stops following release-page updates for the installed app on this page. */
    fun stopReleaseUpdates() {
        val pkg = installedPackage ?: packageName ?: return
        viewModelScope.launch {
            runCatching { releaseTracking.untrack(pkg) }
            state.update { it.copy(releaseLink = null) }
        }
    }

    /** Re-reads the installed state (e.g. after returning from the system dialog). */
    fun refreshInstalledState() {
        val pkg = installedPackage ?: packageName ?: return
        viewModelScope.launch {
            val installed = installedAppsRepository.refresh(pkg)
            state.update { it.copy(installed = installed).let(::resolve) }
        }
    }
}
