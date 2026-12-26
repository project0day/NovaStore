package com.novastore.app.data.repository

import com.novastore.app.core.common.DispatcherProvider
import com.novastore.app.core.database.dao.CatalogDao
import com.novastore.app.core.datastore.SettingsDataStore
import com.novastore.app.core.model.AppVersion
import com.novastore.app.core.model.InstalledApp
import com.novastore.app.core.model.SOURCE_CODEBERG
import com.novastore.app.core.model.SOURCE_GITHUB
import com.novastore.app.core.model.SOURCE_GITLAB
import com.novastore.app.data.websource.CodebergClient
import com.novastore.app.data.websource.GitHubClient
import com.novastore.app.data.websource.GitLabClient
import com.novastore.app.domain.repository.ReleaseTrackingRepository
import com.novastore.app.domain.repository.ReleaseTrackingRepository.Link
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.withContext

/**
 * Release-page links, stored as "pkg=catalogKey" in the settings store.
 *
 * Automatic links come from repository metadata: F-Droid / IzzyOnDroid
 * entries name the app's source repository, and that repository's release
 * page is where its developer publishes the builds people install by hand.
 */
@Singleton
class ReleaseTrackingRepositoryImpl @Inject constructor(
    private val settingsDataStore: SettingsDataStore,
    private val catalogDao: CatalogDao,
    private val gitHubClient: GitHubClient,
    private val gitLabClient: GitLabClient,
    private val codebergClient: CodebergClient,
    private val dispatcherProvider: DispatcherProvider,
) : ReleaseTrackingRepository {

    /** gitlab path → numeric catalog key, so a path is resolved once. */
    private val gitlabKeys = ConcurrentHashMap<String, String>()

    /** Release answers for automatic links, kept longer: the GitHub API allows 60 calls an hour. */
    private val discoveredVersions = ConcurrentHashMap<String, Pair<Long, List<AppVersion>>>()

    override suspend fun track(packageName: String, catalogKey: String) {
        if (packageName.isBlank() || !com.novastore.app.core.model.isReleaseCatalogKey(catalogKey)) return
        settingsDataStore.setReleaseLink(packageName, catalogKey)
    }

    override suspend fun untrack(packageName: String) {
        settingsDataStore.blockReleaseLink(packageName)
    }

    override suspend fun markForeign(packageName: String) {
        settingsDataStore.blockReleaseLink(packageName)
    }

    override suspend fun links(): Map<String, Link> =
        settingsDataStore.releaseLinksSnapshot().mapNotNull { (pkg, key) -> linkOf(pkg, key, explicit = true) }
            .associateBy { it.packageName }

    override suspend fun linkFor(packageName: String): Link? {
        settingsDataStore.releaseLinksSnapshot()[packageName]?.let { return linkOf(packageName, it, explicit = true) }
        if (packageName in settingsDataStore.releaseLinksBlockedSnapshot()) return null
        return discover(packageName)
    }

    override suspend fun packageFor(catalogKey: String): String? =
        settingsDataStore.releaseLinksSnapshot().entries.firstOrNull { it.value == catalogKey }?.key

    override suspend fun resolveLinks(
        installed: List<InstalledApp>,
        candidatesForDiscovery: Set<String>,
    ): List<Link> = withContext(dispatcherProvider.io) {
        val installedNames = installed.map { it.packageName }.toSet()
        val explicit = links().filterKeys { it in installedNames }
        val blocked = settingsDataStore.releaseLinksBlockedSnapshot()
        val discovered = mutableListOf<Link>()
        for (pkg in candidatesForDiscovery) {
            if (discovered.size >= MAX_DISCOVERED) break
            if (pkg !in installedNames || pkg in explicit || pkg in blocked) continue
            runCatching { discover(pkg) }.getOrNull()?.let { discovered += it }
        }
        explicit.values.toList() + discovered
    }

    override suspend fun updateVersions(link: Link): List<AppVersion> = withContext(dispatcherProvider.io) {
        if (!link.explicit) {
            discoveredVersions[link.catalogKey]
                ?.takeIf { System.currentTimeMillis() - it.first < DISCOVERED_TTL_MS }
                ?.let { return@withContext it.second }
        }
        val versions = runCatching {
            when (link.source) {
                SOURCE_GITHUB -> gitHubClient.updateVersions(link.project)
                SOURCE_CODEBERG -> codebergClient.updateVersions(link.project)
                SOURCE_GITLAB -> {
                    val id = gitLabClient.projectIdOf(link.catalogKey)?.toString() ?: link.project
                    gitLabClient.updateVersionsFor(id, link.catalogKey)
                }
                else -> emptyList()
            }
        }.getOrDefault(emptyList())
        if (!link.explicit && versions.isNotEmpty()) {
            discoveredVersions[link.catalogKey] = System.currentTimeMillis() to versions
        }
        versions
    }

    // ------------------------------------------------------------------

    private fun linkOf(packageName: String, catalogKey: String, explicit: Boolean): Link? = when {
        gitHubClient.isSyntheticPackage(catalogKey) -> gitHubClient.fullNameOf(catalogKey)
            ?.let { Link(packageName, catalogKey, SOURCE_GITHUB, it, explicit) }
        codebergClient.isSyntheticPackage(catalogKey) -> codebergClient.fullNameOf(catalogKey)
            ?.let { Link(packageName, catalogKey, SOURCE_CODEBERG, it, explicit) }
        gitLabClient.isSyntheticPackage(catalogKey) ->
            Link(packageName, catalogKey, SOURCE_GITLAB, catalogKey.substringAfter('.').substringAfter('.'), explicit)
        else -> null
    }

    /** A link from the source-code URL that repository metadata gives for this package. */
    private suspend fun discover(packageName: String): Link? {
        val url = runCatching { catalogDao.getApp(packageName)?.sourceCodeUrl }.getOrNull() ?: return null
        gitHubClient.fullNameFromUrl(url)?.let { fullName ->
            return Link(packageName, gitHubClient.syntheticPackage(fullName), SOURCE_GITHUB, fullName, explicit = false)
        }
        codebergClient.fullNameFromUrl(url)?.let { fullName ->
            return Link(packageName, codebergClient.syntheticPackage(fullName), SOURCE_CODEBERG, fullName, explicit = false)
        }
        gitLabClient.projectPathFromUrl(url)?.let { path ->
            val key = gitlabKeys[path]
                ?: runCatching { gitLabClient.detailsFor(path)?.app?.packageName }.getOrNull()?.also { gitlabKeys[path] = it }
                ?: return null
            return Link(packageName, key, SOURCE_GITLAB, path, explicit = false)
        }
        return null
    }

    private companion object {
        /** Automatic links checked per scan: keeps well inside GitHub's anonymous quota. */
        const val MAX_DISCOVERED = 15
        const val DISCOVERED_TTL_MS = 6 * 60 * 60 * 1000L
    }
}
