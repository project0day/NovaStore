package com.novastore.app.data.websource

import com.novastore.app.core.common.DispatcherProvider
import com.novastore.app.core.model.AppVersion
import com.novastore.app.core.model.ArtifactType
import com.novastore.app.core.model.RemoteApp
import com.novastore.app.core.model.RemoteAppDetails
import com.novastore.app.core.model.SOURCE_CODEBERG
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

/**
 * Nova Codeberg catalog — apps published as APK assets on codeberg.org
 * releases (Forgejo API, no account needed).
 *
 * Codeberg sometimes switches its search off under load (it then answers
 * plain text); search simply returns nothing then, while releases of known
 * repositories keep working.
 */
@Singleton
class CodebergClient @Inject constructor(
    baseClient: OkHttpClient,
    private val dispatcherProvider: DispatcherProvider,
) {

    private val http: OkHttpClient = baseClient.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .addInterceptor { chain ->
            chain.proceed(
                chain.request().newBuilder()
                    .header("User-Agent", NOVA_UA)
                    .header("Accept", "application/json")
                    .build(),
            )
        }
        .build()

    private val searchCache = ConcurrentHashMap<String, Pair<Long, List<RemoteApp>>>()
    private val detailsCache = ConcurrentHashMap<String, Pair<Long, RemoteAppDetails?>>()
    private val releasesCache = ConcurrentHashMap<String, Pair<Long, List<Pair<AppVersion, Boolean>>>>()

    // ------------------------------------------------------------------
    // Search
    // ------------------------------------------------------------------

    suspend fun search(query: String): List<RemoteApp> = withContext(dispatcherProvider.io) {
        val cached = searchCache[query]
        if (cached != null && System.currentTimeMillis() - cached.first < SEARCH_TTL) {
            return@withContext cached.second
        }
        val results = runCatching { fetchSearch(query) }.getOrDefault(emptyList())
        if (results.isEmpty()) return@withContext results // unavailable is not "nothing"
        searchCache[query] = System.currentTimeMillis() to results
        if (searchCache.size > CACHE_MAX) {
            searchCache.entries.sortedBy { it.value.first }.take(4).forEach { searchCache.remove(it.key) }
        }
        results
    }

    private fun fetchSearch(query: String): List<RemoteApp> {
        val data = getJsonObject(
            "$API/repos/search?q=${urlEncode(query)}&limit=40&sort=stars&order=desc&archived=false",
        )?.optJSONArray("data") ?: return emptyList()
        return (0 until data.length()).mapNotNull { data.optJSONObject(it) }
            .filter { isAndroidApp(it) }
            .take(SEARCH_LIMIT)
            .map { repoToRemoteApp(it) }
    }

    /** Codeberg has no "Android app" flag: topics, language and description tell. */
    private fun isAndroidApp(repo: JSONObject): Boolean {
        if (repo.optBoolean("archived") || repo.optBoolean("fork") || repo.optBoolean("mirror")) return false
        val topics = repo.optJSONArray("topics")?.let { t -> (0 until t.length()).map { t.optString(it).lowercase() } }
            .orEmpty()
        val text = (repo.optString("description") + " " + repo.optString("name")).lowercase()
        val language = repo.optString("language").lowercase()
        val android = topics.any { it.contains("android") || it == "fdroid" || it == "f-droid" } ||
            text.contains("android")
        return android && language !in NON_APP_LANGUAGES &&
            !LIBRARY_NAME.containsMatchIn(repo.optString("name"))
    }

    private fun repoToRemoteApp(repo: JSONObject): RemoteApp {
        val fullName = repo.optString("full_name")
        return RemoteApp(
            packageName = syntheticPackage(fullName),
            name = repo.optString("name", fullName),
            summary = repo.optString("description").takeIf { it.isNotBlank() },
            developer = repo.optJSONObject("owner")?.optString("login"),
            iconUrl = repo.optString("avatar_url").takeIf { it.isNotBlank() }
                ?: repo.optJSONObject("owner")?.optString("avatar_url"),
            altIconUrl = repo.optJSONObject("owner")?.optString("avatar_url"),
            license = null,
            categories = listOf("Codeberg"),
            source = SOURCE_CODEBERG,
            downloads = repo.optLong("stars_count", 0),
            updatedMillis = parseIsoDate(repo.optString("updated_at")),
        )
    }

    // ------------------------------------------------------------------
    // Details
    // ------------------------------------------------------------------

    suspend fun details(fullName: String): RemoteAppDetails? = withContext(dispatcherProvider.io) {
        val key = fullName.lowercase()
        val cached = detailsCache[key]
        if (cached != null && System.currentTimeMillis() - cached.first < DETAILS_TTL) {
            return@withContext cached.second
        }
        val repo = getJsonObject("$API/repos/${repoPath(fullName)}") ?: return@withContext cached?.second
        val app = repoToRemoteApp(repo)
        val details = RemoteAppDetails(
            app = app,
            description = repo.optString("description").takeIf { it.isNotBlank() },
            changelog = null,
            website = repo.optString("website").takeIf { it.isNotBlank() },
            sourceCodeUrl = repo.optString("html_url").takeIf { it.isNotBlank() } ?: "$WEB/$fullName",
            versions = emptyList(), // filled by releases()
            ratingHistogram = null,
        )
        detailsCache[key] = System.currentTimeMillis() to details
        if (detailsCache.size > CACHE_MAX * 4) detailsCache.clear()
        details
    }

    // ------------------------------------------------------------------
    // Releases → versions
    // ------------------------------------------------------------------

    suspend fun releases(fullName: String): List<AppVersion> = entries(fullName).map { it.first }

    /** Stable releases only, unless the project publishes nothing else. */
    suspend fun updateVersions(fullName: String): List<AppVersion> {
        val all = entries(fullName)
        return (all.filterNot { it.second }.ifEmpty { all }).map { it.first }
    }

    private suspend fun entries(fullName: String): List<Pair<AppVersion, Boolean>> =
        withContext(dispatcherProvider.io) {
            val key = fullName.lowercase()
            val cached = releasesCache[key]
            if (cached != null && System.currentTimeMillis() - cached.first < RELEASES_TTL) {
                return@withContext cached.second
            }
            val fresh = runCatching { fetchReleases(fullName) }.getOrNull()
                ?: return@withContext cached?.second.orEmpty()
            releasesCache[key] = System.currentTimeMillis() to fresh
            if (releasesCache.size > CACHE_MAX * 4) {
                releasesCache.entries.sortedBy { it.value.first }.take(12).forEach { releasesCache.remove(it.key) }
            }
            fresh
        }

    private fun fetchReleases(fullName: String): List<Pair<AppVersion, Boolean>>? {
        val releases = getJsonArray("$API/repos/${repoPath(fullName)}/releases?limit=30") ?: return null
        val pkg = syntheticPackage(fullName)
        val project = fullName.substringAfter('/')
        val versions = mutableListOf<Pair<AppVersion, Boolean>>()
        for (i in 0 until releases.length()) {
            val release = releases.optJSONObject(i) ?: continue
            if (release.optBoolean("draft")) continue
            val assets = release.optJSONArray("assets") ?: continue
            val files = (0 until assets.length()).mapNotNull { assets.optJSONObject(it) }
            val asset = ReleaseAssets.pick(files, project) { it.optString("name", "") } ?: continue
            versions += AppVersion(
                packageName = pkg,
                versionCode = asset.optLong("id", 0),
                versionName = release.optString("tag_name").removePrefix("v").ifBlank { null },
                source = SOURCE_CODEBERG,
                size = asset.optLong("size", 0).takeIf { it > 0 },
                downloadUrl = asset.optString("browser_download_url"),
                sha256 = null,
                minSdk = null,
                targetSdk = null,
                addedAt = parseIsoDate(release.optString("published_at")),
                artifactType = ArtifactType.APK,
                signer = null,
                nativeCode = emptyList(),
            ) to release.optBoolean("prerelease")
        }
        return versions.sortedByDescending { it.first.versionCode }.take(VERSIONS_LIMIT)
    }

    // ------------------------------------------------------------------
    // Keys and links
    // ------------------------------------------------------------------

    /** `owner/repo` → stable catalog key `codeberg.owner.repo`. */
    fun syntheticPackage(fullName: String): String = "codeberg." + fullName.lowercase().replace('/', '.')

    fun isSyntheticPackage(packageName: String): Boolean = packageName.startsWith("codeberg.")

    /** Owners never contain dots; repository names may. */
    fun fullNameOf(packageName: String): String? {
        if (!isSyntheticPackage(packageName)) return null
        val rest = packageName.removePrefix("codeberg.")
        val dot = rest.indexOf('.').takeIf { it > 0 } ?: return null
        return rest.substring(0, dot) + "/" + rest.substring(dot + 1)
    }

    /** "https://codeberg.org/owner/repo(/anything)" → "owner/repo". */
    fun fullNameFromUrl(url: String): String? {
        val m = CODEBERG_URL.find(url.trim()) ?: return null
        val repo = m.groupValues[2].removeSuffix(".git")
        return "${m.groupValues[1]}/$repo".takeIf { repo.isNotBlank() }
    }

    // ------------------------------------------------------------------
    // HTTP
    // ------------------------------------------------------------------

    private fun getJsonArray(url: String): JSONArray? = getText(url)?.let { runCatching { JSONArray(it) }.getOrNull() }

    private fun getJsonObject(url: String): JSONObject? = getText(url)?.let { runCatching { JSONObject(it) }.getOrNull() }

    private fun getText(url: String): String? = try {
        http.newCall(Request.Builder().url(url).get().build()).execute().use { r ->
            if (!r.isSuccessful) null else r.body?.string()
        }
    } catch (e: IOException) {
        null
    }

    private fun urlEncode(value: String): String = java.net.URLEncoder.encode(value, "UTF-8")

    private fun repoPath(fullName: String): String = fullName.split('/').joinToString("/") { urlEncode(it) }

    private fun parseIsoDate(text: String?): Long? {
        if (text.isNullOrBlank()) return null
        return runCatching { java.time.OffsetDateTime.parse(text).toInstant().toEpochMilli() }.getOrNull()
    }

    private companion object {
        const val API = "https://codeberg.org/api/v1"
        const val WEB = "https://codeberg.org"
        const val NOVA_UA = "NovaStore/5.0 (Android app catalog client)"
        const val SEARCH_LIMIT = 20
        const val VERSIONS_LIMIT = 12
        const val SEARCH_TTL = 10 * 60 * 1000L
        const val DETAILS_TTL = 10 * 60 * 1000L
        const val RELEASES_TTL = 10 * 60 * 1000L
        const val CACHE_MAX = 16
        val NON_APP_LANGUAGES = setOf("python", "shell", "go", "rust", "c", "c++", "html", "css", "javascript", "typescript")
        val LIBRARY_NAME = Regex("(?i)(library|-lib$|^lib-|sdk|helper|-plugin|demo|sample|example|tutorial)")
        val CODEBERG_URL = Regex("""(?i)^(?:https?://)?(?:www\.)?codeberg\.org/([A-Za-z0-9._-]+)/([A-Za-z0-9._-]+)""")
    }
}
