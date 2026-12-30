package com.novastore.app.data.repository

import com.novastore.app.core.common.AppResult
import com.novastore.app.core.common.DispatcherProvider
import com.novastore.app.core.database.dao.CatalogDao
import com.novastore.app.core.database.dao.RepositoryDao
import com.novastore.app.core.database.entity.RemoteAppEntity
import com.novastore.app.core.datastore.SettingsDataStore
import com.novastore.app.core.model.AppLanguage
import com.novastore.app.core.model.AppReview
import com.novastore.app.core.model.AppVersion
import com.novastore.app.core.model.RemoteApp
import com.novastore.app.core.model.RemoteAppDetails
import com.novastore.app.data.mapper.remoteDetails
import com.novastore.app.data.mapper.toModel
import com.novastore.app.data.websource.ApkComboClient
import com.novastore.app.data.websource.ApkPureClient
import com.novastore.app.data.websource.GitHubClient
import com.novastore.app.data.websource.GitLabClient
import com.novastore.app.data.websource.PlayReviewsClient
import com.novastore.app.data.websource.PlayWebClient
import com.novastore.app.domain.repository.CatalogRepository
import com.novastore.app.domain.repository.PlayStoreRepository
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.lastOrNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Read access to the app catalog: F-Droid repositories, the Nova Web Catalog
 * (anonymous public Play pages), the GitHub and GitLab release catalogs, and
 * the community mirror chain for anonymous downloads.
 *
 * Access tiers, fully automatic:
 *  - **Signed-in session** — the native Play protocol (search, details,
 *    versions, delivery);
 *  - **Nova Web Catalog** — anonymous play.google.com pages (search, details,
 *    screenshots, ratings, full descriptions, user reviews);
 *  - **GitHub / GitLab** — release-tracked open-source apps;
 *  - **Community mirrors** — APKPure then APKCombo: anonymous version
 *    histories merged into details so every app shows an up-to-date
 *    "available version" list even when nobody is signed in.
 */
@Singleton
class CatalogRepositoryImpl @Inject constructor(
    private val catalogDao: CatalogDao,
    private val repositoryDao: RepositoryDao,
    private val playStoreRepository: PlayStoreRepository,
    private val playWebClient: PlayWebClient,
    private val apkPureClient: ApkPureClient,
    private val apkComboClient: ApkComboClient,
    private val uptodownClient: com.novastore.app.data.websource.UptodownClient,
    private val apkMirrorClient: com.novastore.app.data.websource.ApkMirrorClient,
    private val gitHubClient: GitHubClient,
    private val gitLabClient: GitLabClient,
    private val codebergClient: com.novastore.app.data.websource.CodebergClient,
    private val playReviewsClient: PlayReviewsClient,
    private val settingsDataStore: SettingsDataStore,
    private val screenshotProber: FdroidScreenshotProber,
    private val storefrontCache: com.novastore.app.data.websource.StorefrontDiskCache,
    private val httpClient: okhttp3.OkHttpClient,
    private val dispatcherProvider: DispatcherProvider,
) : CatalogRepository {

    override suspend fun search(query: String): AppResult<List<RemoteApp>> =
        AppResult.success(remember(mergedSearch(query)))

    /** Last-shown list entry per package (bounded). */
    private val previews = object : android.util.LruCache<String, RemoteApp>(PREVIEW_CACHE) {}

    private fun remember(apps: List<RemoteApp>): List<RemoteApp> {
        apps.forEach { app -> if (app.name.isNotBlank()) previews.put(app.packageName, app) }
        return apps
    }

    override fun preview(packageName: String): RemoteApp? = previews.get(packageName)

    override suspend fun resolveStoreLink(raw: String): com.novastore.app.core.model.StoreLink? =
        withContext(dispatcherProvider.io) {
            val direct = com.novastore.app.core.model.StoreLinks.parse(raw)
            if (direct is com.novastore.app.core.model.StoreLink.App) return@withContext direct
            var current = com.novastore.app.core.model.StoreLinks.extractUrl(raw) ?: return@withContext direct
            if (!current.startsWith("http")) return@withContext direct
            // Follow redirects by hand: every hop is checked, and a landing
            // page mentioning a store link is scanned as well.
            val client = httpClient.newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .callTimeout(8, java.util.concurrent.TimeUnit.SECONDS)
                .build()
            repeat(MAX_REDIRECTS) {
                val request = okhttp3.Request.Builder().url(current)
                    .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126 Mobile Safari/537.36")
                    .build()
                val response = runCatching { client.newCall(request).execute() }.getOrNull() ?: return@withContext direct
                response.use { res ->
                    val location = res.header("Location")
                    if (location != null) {
                        val next = runCatching { java.net.URI(current).resolve(location).toString() }.getOrDefault(location)
                        val parsed = com.novastore.app.core.model.StoreLinks.parse(next)
                        if (parsed is com.novastore.app.core.model.StoreLink.App) return@withContext parsed
                        if (!next.startsWith("http")) return@withContext direct
                        current = next
                    } else {
                        // Landing page: look for a store link inside it.
                        val body = runCatching { res.peekBody(LANDING_PEEK_BYTES).string() }.getOrDefault("")
                        val found = STORE_LINK_IN_PAGE.find(body)?.value?.replace("&amp;", "&")
                        val parsed = found?.let { com.novastore.app.core.model.StoreLinks.parse(it) }
                        return@withContext if (parsed is com.novastore.app.core.model.StoreLink.App) parsed else direct
                    }
                }
            }
            direct
        }

    override suspend fun playStorefront(shelf: String?): List<RemoteApp> = remember(playStorefrontRaw(shelf))

    private suspend fun playStorefrontRaw(shelf: String?): List<RemoteApp> {
        if (!settingsDataStore.playWebCatalogEnabledSnapshot()) return emptyList()
        val language = languageTag()
        val key = "${shelf ?: "home"}-$language"
        val cached = storefrontCache.read(key)
        if (cached != null && cached.second) return cached.first
        val fresh = enrichWithPlay(runCatching { playWebClient.collection(shelf, language) }.getOrDefault(emptyList()))
        if (fresh.isNotEmpty()) {
            storefrontCache.write(key, fresh)
            return fresh
        }
        // Offline or a blocked page: yesterday's shelf beats an empty one.
        return cached?.first ?: emptyList()
    }

    /**
     * The public storefront pages carry names and icons only. One bulk Play
     * request per 50 apps adds the real rating, downloads, size and price —
     * then it is cached with the shelf, so lists and rows are never "empty"
     * cards. Bounded in time: a slow/throttled Play never delays the shelf.
     */
    private suspend fun enrichWithPlay(apps: List<RemoteApp>): List<RemoteApp> {
        if (apps.isEmpty()) return apps
        val summaries = kotlinx.coroutines.withTimeoutOrNull(ENRICH_TIMEOUT_MS) {
            runCatching { playStoreRepository.summaries(apps.map { it.packageName }) }.getOrNull()
        } ?: return apps
        return apps.map { app ->
            val play = summaries[app.packageName] ?: return@map app
            app.copy(
                rating = app.rating ?: play.rating,
                downloads = app.downloads ?: play.downloads,
                sizeBytes = app.sizeBytes ?: play.sizeBytes,
                developer = app.developer ?: play.developer,
                summary = app.summary ?: play.summary,
                isFree = play.isFree,
                containsAds = play.containsAds,
                altIconUrl = play.iconUrl?.takeIf { it != app.iconUrl },
            )
        }
    }

    /**
     * Local catalog search that tolerates how people type names: the whole
     * phrase, the phrase without spaces ("alpha messenger" finds
     * AlphaMessenger, "zephyr browser" finds com.zephyr.browser) and every
     * word on its own, in any order.
     */
    private suspend fun searchCatalog(query: String): List<RemoteAppEntity> {
        val phrase = query.trim()
        val compact = phrase.filter { it.isLetterOrDigit() }.ifEmpty { phrase }
        val direct = catalogDao.search(phrase, compact)
        val words = phrase.split(WORD_SPLIT).filter { it.length >= 2 }.distinct()
        val anchor = words.maxByOrNull { it.length }
        val byWords = if (words.size < 2 || anchor == null) emptyList() else catalogDao.search(anchor, anchor, WORD_SEARCH_LIMIT).filter { app ->
            words.all { word ->
                app.name.contains(word, ignoreCase = true) ||
                    app.packageName.contains(word, ignoreCase = true) ||
                    app.summary?.contains(word, ignoreCase = true) == true
            }
        }
        return (direct + byWords).distinctBy { it.source to it.packageName }
            .sortedBy { relevance(it, phrase, compact, words) } // stable: keeps name / repo order within a tier
    }

    /** Lower is better: exact name, then name prefix, name, package, words, description. */
    private fun relevance(app: RemoteAppEntity, phrase: String, compact: String, words: List<String>): Int {
        val name = app.name.trim()
        val compactName = name.filter { it.isLetterOrDigit() }
        val compactPackage = app.packageName.filter { it.isLetterOrDigit() }
        return when {
            name.equals(phrase, ignoreCase = true) || compactName.equals(compact, ignoreCase = true) -> 0
            name.startsWith(phrase, ignoreCase = true) || compactName.startsWith(compact, ignoreCase = true) -> 1
            name.contains(phrase, ignoreCase = true) || compactName.contains(compact, ignoreCase = true) -> 2
            app.packageName.equals(phrase, ignoreCase = true) -> 0
            compactPackage.contains(compact, ignoreCase = true) -> 3
            words.size > 1 && words.all { name.contains(it, ignoreCase = true) } -> 4
            else -> 5
        }
    }

    override suspend fun searchLocal(query: String): List<RemoteApp> = withContext(dispatcherProvider.io) {
        remember(
            searchCatalog(query)
                .distinctBy { it.packageName }
                .map { it.toModel() }
                .take(SEARCH_LIMIT),
        )
    }

    private suspend fun mergedSearch(query: String): List<RemoteApp> {
        var last: List<RemoteApp> = emptyList()
        progressiveSearch(query).collect { last = it }
        return last
    }

    override fun searchProgressive(query: String): Flow<List<RemoteApp>> =
        progressiveSearch(query).map { remember(it) }

    /**
     * Every source runs CONCURRENTLY and the merged list is emitted again
     * each time one of them answers: the local catalog and the fastest
     * network source show up at once instead of everything waiting for the
     * slowest one (Play web page, GitLab). Each network source has its own
     * time limit, so one hanging server never keeps the search "loading".
     * The merge order stays deterministic whatever the arrival order.
     */
    private fun progressiveSearch(query: String): Flow<List<RemoteApp>> = kotlinx.coroutines.flow.channelFlow {
        val trimmed = query.trim()
        val lock = kotlinx.coroutines.sync.Mutex()
        var fdroid: List<RemoteApp> = emptyList()
        var exactPlay: RemoteApp? = null
        var playNative: List<RemoteApp> = emptyList()
        var playWeb: List<RemoteApp> = emptyList()
        var github: List<RemoteApp> = emptyList()
        var gitlab: List<RemoteApp> = emptyList()
        var codeberg: List<RemoteApp> = emptyList()
        var linked: RemoteApp? = null

        // Network answers wait for the local catalog, so the list never
        // shows Play results first and then jumps when local ones land.
        val localDone = kotlinx.coroutines.CompletableDeferred<Unit>()

        suspend fun publish(update: () -> Unit) {
            localDone.await()
            val merged = lock.withLock {
                update()
                mergeSearch(query, fdroid, listOfNotNull(exactPlay) + playNative + playWeb, github + gitlab + codeberg)
                    .let { list -> linked?.let { link -> listOf(link) + list.filterNot { it.packageName == link.packageName } } ?: list }
            }
            send(merged)
        }

        suspend fun <T> timed(limitMs: Long, block: suspend () -> T): T? =
            kotlinx.coroutines.withTimeoutOrNull(limitMs) { runCatching { block() }.getOrNull() }

        launch(dispatcherProvider.io) {
            val local = runCatching {
                searchCatalog(query)
                    .distinctBy { it.packageName } // the preferred repository comes first
                    .map { it.toModel() }
            }.getOrDefault(emptyList())
            lock.withLock { fdroid = local }
            localDone.complete(Unit)
            publish {}
        }
        // Native Play protocol (account OR anonymous session) and the public
        // web catalog run side by side: each finds apps the other misses.
        launch(dispatcherProvider.io) {
            val found = timed(PLAY_SEARCH_TIMEOUT_MS) { playStoreRepository.search(query) }.orEmpty()
            publish { playNative = found }
        }
        launch(dispatcherProvider.io) {
            if (!settingsDataStore.playWebCatalogEnabledSnapshot()) return@launch
            val found = timed(PLAY_SEARCH_TIMEOUT_MS) { playWebClient.search(query, languageTag()) }.orEmpty()
            if (found.isNotEmpty()) publish { playWeb = found }
        }
        // A package-name query resolves that exact app directly.
        if (PACKAGE_NAME.matches(trimmed)) {
            launch(dispatcherProvider.io) {
                val app = timed(PLAY_SEARCH_TIMEOUT_MS) { playStoreRepository.getAppDetails(trimmed)?.app }
                if (app != null) publish { exactPlay = app }
            }
        }
        launch(dispatcherProvider.io) {
            if (!settingsDataStore.githubCatalogEnabledSnapshot()) return@launch
            val found = timed(DEV_SEARCH_TIMEOUT_MS) { gitHubClient.search(query) }.orEmpty()
            if (found.isNotEmpty()) publish { github = found }
        }
        launch(dispatcherProvider.io) {
            if (!settingsDataStore.gitlabCatalogEnabledSnapshot()) return@launch
            val found = timed(DEV_SEARCH_TIMEOUT_MS) { gitLabClient.search(query) }.orEmpty()
            if (found.isNotEmpty()) publish { gitlab = found }
        }
        launch(dispatcherProvider.io) {
            if (!settingsDataStore.codebergCatalogEnabledSnapshot()) return@launch
            // Codeberg's own search is often closed to anonymous clients (429):
            // repository indexes that name a Codeberg project fill in.
            val found = timed(DEV_SEARCH_TIMEOUT_MS) { codebergClient.search(query) }.orEmpty()
                .ifEmpty { codebergFromCatalog(query) }
            if (found.isNotEmpty()) publish { codeberg = found }
        }
        // A pasted repository link opens that project directly.
        if (REPO_LINK.containsMatchIn(trimmed)) {
            launch(dispatcherProvider.io) {
                val app = timed(DEV_SEARCH_TIMEOUT_MS) { appFromLink(trimmed) }
                if (app != null) publish { linked = app }
            }
        }
    }.buffer(kotlinx.coroutines.channels.Channel.CONFLATED)

    /** Exact package match first; package-like queries favour Play, free text the local catalog. */
    private fun mergeSearch(
        query: String,
        fdroid: List<RemoteApp>,
        playAll: List<RemoteApp>,
        dev: List<RemoteApp>,
    ): List<RemoteApp> {
        val play = playAll.distinctBy { it.packageName }
        val exact = mutableListOf<RemoteApp>()
        val playResults = mutableListOf<RemoteApp>()
        val fdroidResults = mutableListOf<RemoteApp>()
        for (app in play) (if (app.packageName.equals(query, ignoreCase = true)) exact else playResults).add(app)
        for (app in fdroid) (if (app.packageName.equals(query, ignoreCase = true)) exact else fdroidResults).add(app)
        val ordered = if (query.contains('.')) {
            exact + playResults + fdroidResults
        } else {
            exact + fdroidResults + playResults
        }
        // GitHub / GitLab come last but always keep their place: a long store
        // list used to push them past the limit, so their filter chip showed
        // "nothing found".
        return ordered
            .distinctBy { it.source to it.packageName }
            .take(SEARCH_LIMIT) +
            dev.distinctBy { it.source to it.packageName }
    }

    override suspend fun getAppDetails(packageName: String): AppResult<RemoteAppDetails?> =
        AppResult.success(appDetailsProgressive(packageName).lastOrNull())

    /**
     * Details in stages, so the page fills in instead of waiting for the
     * slowest server: the local catalog listing at once, then the Google Play
     * enrichment (fetched in parallel with the repository screenshot probe),
     * then mirror versions when nothing else carries a build. The last
     * emission is the complete page; it is cached for a few minutes so a
     * second visit is instant.
     */
    override fun appDetailsProgressive(packageName: String): Flow<RemoteAppDetails?> = channelFlow {
        detailsCache[packageName]?.takeIf { System.currentTimeMillis() - it.first < DETAILS_CACHE_MS }?.let {
            send(it.second)
            return@channelFlow
        }
        val result: RemoteAppDetails? = when {
            gitHubClient.isSyntheticPackage(packageName) -> githubDetails(packageName)
            gitLabClient.isSyntheticPackage(packageName) -> gitlabDetails(packageName)
            codebergClient.isSyntheticPackage(packageName) -> codebergDetails(packageName)
            else -> {
                val localApp = runCatching { catalogDao.getApp(packageName) }.getOrNull()
                val local = localApp?.let { remoteDetails(it, catalogDao.getVersions(packageName)) }
                if (local != null) send(local)
                // Fastlane screenshots shipped inside the repository itself.
                val shots = async {
                    if (localApp == null || local == null || local.screenshots.isNotEmpty()) return@async emptyList()
                    val repoBase = runCatching { repositoryDao.get(localApp.source)?.baseUrl }.getOrNull()
                        ?: return@async emptyList()
                    runCatching { screenshotProber.probeScreenshots(repoBase, packageName) }.getOrDefault(emptyList())
                }
                val play = async { playDetails(packageName) }
                val fdroid = local?.let { details ->
                    shots.await().takeIf { it.isNotEmpty() }?.let { details.copy(screenshots = it) } ?: details
                }
                val merged = mergeDetails(fdroid, play.await())
                if (merged != null && merged.versions.isEmpty()) send(merged) // page now, versions next
                // The Install button appears with the FIRST mirror that
                // answers; slower mirrors and the backup gallery follow.
                val withVersions = mergeMirrorVersions(merged, packageName) { partial -> send(partial) }
                if (withVersions != null && withVersions.screenshots.isEmpty()) send(withVersions)
                withBackupScreenshots(withVersions, packageName)
            }
        }
        if (result != null) {
            if (detailsCache.size > DETAILS_CACHE_SIZE) detailsCache.clear()
            detailsCache[packageName] = System.currentTimeMillis() to result
        }
        send(result)
    }.flowOn(dispatcherProvider.io)

    private val detailsCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, RemoteAppDetails>>()

    /**
     * Native Play details (account or anonymous session) carry the exact
     * version for THIS device; the web catalog fills in when Play's protocol
     * is unreachable, and enriches the listing.
     */
    private suspend fun playDetails(packageName: String): RemoteAppDetails? {
        val native = runCatching { playStoreRepository.getAppDetails(packageName) }.getOrNull()
        val web = if (settingsDataStore.playWebCatalogEnabledSnapshot() &&
            (native == null || native.screenshots.isEmpty() || native.description.isNullOrBlank())
        ) {
            runCatching { playWebClient.details(packageName, languageTag()) }.getOrNull()
        } else {
            null
        }
        return when {
            native == null -> web
            web == null -> native
            else -> native.copy(
                app = native.app.copy(
                    iconUrl = native.app.iconUrl ?: web.app.iconUrl,
                    altIconUrl = web.app.iconUrl?.takeIf { it != native.app.iconUrl },
                ),
                developerEmail = native.developerEmail ?: web.developerEmail,
                description = native.description?.takeIf { it.isNotBlank() } ?: web.description,
                screenshots = native.screenshots.ifEmpty { web.screenshots },
                ratingHistogram = native.ratingHistogram ?: web.ratingHistogram,
                updatedMillis = native.updatedMillis ?: web.updatedMillis,
                releasedMillis = native.releasedMillis ?: web.releasedMillis,
            )
        }
    }

    private suspend fun githubDetails(packageName: String): RemoteAppDetails? {
        val fullName = gitHubClient.fullNameOf(packageName) ?: return null
        val details = runCatching { gitHubClient.details(fullName) }.getOrNull() ?: return null
        val releases = runCatching { gitHubClient.releases(fullName) }.getOrDefault(emptyList())
        return details.copy(versions = releases)
    }

    private suspend fun codebergDetails(packageName: String): RemoteAppDetails? {
        val fullName = codebergClient.fullNameOf(packageName) ?: return null
        val details = runCatching { codebergClient.details(fullName) }.getOrNull() ?: return null
        val releases = runCatching { codebergClient.releases(fullName) }.getOrDefault(emptyList())
        return details.copy(versions = releases)
    }

    /** Catalog apps whose source code lives on Codeberg, as Codeberg release entries. */
    private suspend fun codebergFromCatalog(query: String): List<RemoteApp> =
        runCatching { searchCatalog(query) }.getOrDefault(emptyList())
            .mapNotNull { entity ->
                val fullName = entity.sourceCodeUrl?.let { codebergClient.fullNameFromUrl(it) } ?: return@mapNotNull null
                RemoteApp(
                    packageName = codebergClient.syntheticPackage(fullName),
                    name = entity.name,
                    summary = entity.summary,
                    developer = entity.developer ?: fullName.substringBefore('/'),
                    iconUrl = entity.iconUrl,
                    license = entity.license,
                    categories = listOf("Codeberg"),
                    source = com.novastore.app.core.model.SOURCE_CODEBERG,
                    updatedMillis = entity.lastUpdatedAt,
                )
            }
            .distinctBy { it.packageName }
            .take(30)

    /** A GitHub / GitLab / Codeberg repository link → that project as a catalog entry. */
    private suspend fun appFromLink(text: String): RemoteApp? {
        gitHubClient.fullNameFromUrl(text)?.let { return gitHubClient.details(it)?.app }
        codebergClient.fullNameFromUrl(text)?.let { return codebergClient.details(it)?.app }
        gitLabClient.projectPathFromUrl(text)?.let { return gitLabClient.detailsFor(it)?.app }
        return null
    }

    private suspend fun gitlabDetails(packageName: String): RemoteAppDetails? {
        val projectId = gitLabClient.projectIdOf(packageName) ?: return null
        val details = runCatching { gitLabClient.details(projectId) }.getOrNull() ?: return null
        val releases = runCatching { gitLabClient.releases(projectId, packageName) }.getOrDefault(emptyList())
        return details.copy(versions = releases)
    }

    override suspend fun getReviews(packageName: String): List<AppReview> =
        withContext(dispatcherProvider.io) {
            if (com.novastore.app.core.model.isReleaseCatalogKey(packageName)) {
                return@withContext emptyList()
            }
            val language = settingsDataStore.appLanguage.first()
            val tag = language.tag ?: Locale.getDefault().toLanguageTag()
            runCatching { playReviewsClient.reviews(packageName, tag) }.getOrDefault(emptyList())
        }

    /**
     * Anonymous tier: when nobody signed in, the community mirror chain
     * (APKPure → APKCombo) fills the "available version" list so every app
     * can be installed/updated without an account.
     */
    /**
     * Google Play's pages gave no screenshots (blocked, region, outage):
     * APKPure's gallery first, Uptodown's next — a page is never left bare.
     */
    /** One row per build: direct downloads before APKMirror's window, a plain APK before a bundle. */
    private fun pickMirrorBuilds(all: List<com.novastore.app.core.model.AppVersion>) =
        com.novastore.app.core.model.withoutApkMirrorWhenDirect(all).groupBy { it.versionCode }
            .map { (_, same) ->
                same.minWith(
                    compareBy<com.novastore.app.core.model.AppVersion>(
                        { if (it.source == com.novastore.app.core.model.SOURCE_APKMIRROR) 1 else 0 },
                        { if (it.artifactType == com.novastore.app.core.model.ArtifactType.APK) 0 else 1 },
                    ),
                )
            }
            .sortedByDescending { it.versionCode }

    private suspend fun withBackupScreenshots(details: RemoteAppDetails?, packageName: String): RemoteAppDetails? {
        if (details == null || details.screenshots.isNotEmpty()) return details
        val backup = runCatching { apkPureClient.screenshots(packageName) }.getOrDefault(emptyList())
            .ifEmpty { runCatching { uptodownClient.screenshots(packageName) }.getOrDefault(emptyList()) }
        return if (backup.isEmpty()) details else details.copy(screenshots = backup)
    }

    private suspend fun mergeMirrorVersions(
        details: RemoteAppDetails?,
        packageName: String,
        onPartial: suspend (RemoteAppDetails) -> Unit = {},
    ): RemoteAppDetails? {
        if (details == null) return null
        if (details.versions.isNotEmpty()) return details
        if (settingsDataStore.apkPureMirrorEnabledSnapshot()) {
            // All mirrors at once, each answer shown as soon as it arrives;
            // every build shows where it comes from.
            val answers = kotlinx.coroutines.channels.Channel<List<com.novastore.app.core.model.AppVersion>>(3)
            val found = mutableListOf<com.novastore.app.core.model.AppVersion>()
            coroutineScope {
                launch { answers.send(runCatching { apkPureClient.versions(packageName) }.getOrDefault(emptyList())) }
                launch { answers.send(runCatching { uptodownClient.versions(packageName) }.getOrDefault(emptyList())) }
                launch { answers.send(runCatching { apkMirrorClient.versions(packageName) }.getOrDefault(emptyList())) }
                repeat(3) { round ->
                    val answer = answers.receive()
                    if (answer.isEmpty()) return@repeat
                    found += answer
                    // An APKMirror-only answer waits: a one-tap source may still come.
                    if (round < 2 && found.any { it.source != com.novastore.app.core.model.SOURCE_APKMIRROR }) {
                        onPartial(details.copy(versions = pickMirrorBuilds(found)))
                    }
                }
            }
            if (found.isNotEmpty()) return details.copy(versions = pickMirrorBuilds(found))
        }
        if (settingsDataStore.apkComboMirrorEnabledSnapshot()) {
            val comboVersions = runCatching { apkComboClient.versions(packageName) }.getOrDefault(emptyList())
            if (comboVersions.isNotEmpty()) return details.copy(versions = comboVersions)
        }
        return details
    }

    /**
     * Merge rules:
     *  - only one source present → that one wins;
     *  - both present → F-Droid metadata/description/versions plus Play
     *    enrichment (screenshots, video, rating, downloads, price).
     */
    private fun mergeDetails(fdroid: RemoteAppDetails?, play: RemoteAppDetails?): RemoteAppDetails? {
        if (fdroid == null) return play
        if (play == null) return fdroid

        val app = fdroid.app.copy(
            rating = fdroid.app.rating ?: play.app.rating,
            downloads = fdroid.app.downloads ?: play.app.downloads,
            sizeBytes = fdroid.app.sizeBytes ?: play.app.sizeBytes,
            updatedMillis = play.app.updatedMillis ?: fdroid.app.updatedMillis,
            containsAds = play.app.containsAds,
            isFree = play.app.isFree,
            // Play icons are always served; repository icon paths sometimes
            // 404 (moved files) — Play first, the repository icon as fallback.
            iconUrl = play.app.iconUrl ?: fdroid.app.iconUrl,
            altIconUrl = fdroid.app.iconUrl?.takeIf { it != play.app.iconUrl },
            summary = fdroid.app.summary ?: play.app.summary,
        )
        return fdroid.copy(
            app = app,
            // Play's own build rides along: an app installed from Play (or
            // signed with the Play key) is updated from Play, an app installed
            // from F-Droid keeps its F-Droid builds — the details screen picks
            // by signing key.
            versions = fdroid.versions + play.versions.filter { it.source == com.novastore.app.core.model.SOURCE_PLAY },
            // Play descriptions are the full listing text; F-Droid summaries stay authoritative.
            description = play.description ?: fdroid.description,
            changelog = fdroid.changelog ?: play.changelog,
            screenshots = if (play.screenshots.isNotEmpty()) play.screenshots else fdroid.screenshots,
            videoUrl = play.videoUrl,
            ratingCount = play.ratingCount ?: fdroid.ratingCount,
            developerEmail = play.developerEmail ?: fdroid.developerEmail,
            price = play.price,
            ratingHistogram = play.ratingHistogram,
            updatedMillis = play.updatedMillis,
            releasedMillis = play.releasedMillis,
            permissions = play.permissions,
            dependencies = play.dependencies,
            developerAddress = play.developerAddress,
            productInfo = play.productInfo,
            uploadDate = play.uploadDate,
        )
    }

    override fun observeRecentlyAdded(limit: Int): Flow<List<RemoteApp>> =
        catalogDao.observeRecent(limit).map { entities -> entities.map { it.toModel() } }

    override fun observeCategories(): Flow<List<String>> =
        catalogDao.observeCategoryStrings().map { rows ->
            rows.flatMap { it.split(CATEGORY_SEPARATOR) }
                .filter { it.isNotBlank() }
                .distinct()
                .sorted()
        }

    override suspend fun listByCategory(category: String?, offset: Int, limit: Int): List<RemoteApp> =
        withContext(dispatcherProvider.io) {
            val entities = if (category.isNullOrBlank()) {
                catalogDao.listRecent(offset, limit)
            } else {
                catalogDao.listByCategory(category, offset, limit)
            }
            remember(entities.map { it.toModel() })
        }

    override suspend fun getVersionsFor(packageNames: Collection<String>): Map<String, List<AppVersion>> =
        packageNames.distinct()
            .chunked(QUERY_CHUNK) // stay below SQLite's bound-parameter limit
            .flatMap { chunk -> catalogDao.getVersionsFor(chunk) }
            .map { it.toModel() }
            .groupBy { it.packageName }

    /** Resolves the catalog content language: the app language or the device default. */
    private suspend fun languageTag(): String {
        val language = settingsDataStore.appLanguage.first()
        return language.tag ?: Locale.getDefault().toLanguageTag()
    }

    private companion object {
        const val CATEGORY_SEPARATOR = "|"
        const val SEARCH_LIMIT = 120
        /** Per-source limits: one slow server never holds the search open. */
        const val PLAY_SEARCH_TIMEOUT_MS = 9_000L
        const val DEV_SEARCH_TIMEOUT_MS = 10_000L
        const val WORD_SEARCH_LIMIT = 2_000
        const val DETAILS_CACHE_MS = 10 * 60_000L
        const val DETAILS_CACHE_SIZE = 60
        val WORD_SPLIT = Regex("[\\s,]+")
        const val QUERY_CHUNK = 500
        const val PREVIEW_CACHE = 2000
        const val MAX_REDIRECTS = 6
        const val LANDING_PEEK_BYTES = 512L * 1024
        val STORE_LINK_IN_PAGE = Regex("""(https://play\.google\.com/store/apps/details\?id=[A-Za-z0-9._]+|market://details\?id=[A-Za-z0-9._]+)""")
        const val ENRICH_TIMEOUT_MS = 8_000L
        val REPO_LINK = Regex("""(?i)(github\.com|gitlab\.com|codeberg\.org)/[^/\s]+/[^/\s]+""")
        val PACKAGE_NAME = Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+)+$")
    }
}
