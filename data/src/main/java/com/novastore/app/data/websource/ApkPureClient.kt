package com.novastore.app.data.websource

import com.novastore.app.core.common.DispatcherProvider
import com.novastore.app.core.model.AppVersion
import com.novastore.app.core.model.ArtifactType
import com.novastore.app.core.model.SOURCE_APKPURE
import java.io.IOException
import java.net.URLDecoder
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Nova community mirror backed by APKPure's app API (api.pureapk.com).
 *
 * The API is the one APKPure's own Android client uses, so it answers
 * ordinary phones: no web pages, no browser checks, no browser hand-off.
 * One request per app returns its recent builds as signed download links
 * that already carry everything Nova needs (type, size, version name and
 * code), matched to this phone's CPU and Android version.
 *
 * Honest limitations: the mirror is a public service; some networks or
 * regions may block it. Every failure degrades gracefully.
 */
@Singleton
class ApkPureClient @Inject constructor(
    baseClient: OkHttpClient,
    private val dispatcherProvider: DispatcherProvider,
) {

    data class DownloadSpec(
        val url: String,
        val fileName: String,
        val sizeBytes: Long?,
        val isBundle: Boolean,
    )

    private data class Build(val version: AppVersion, val url: String, val fetchedAt: Long)

    private val http: OkHttpClient = baseClient.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .build()

    private val requestGate = Semaphore(4)

    /** package -> latest build (detail endpoint, a few KB). */
    private val latestCache = ConcurrentHashMap<String, List<Build>>()
    /** package -> screenshot URLs from the detail listing. */
    private val screenshotCache = ConcurrentHashMap<String, Pair<Long, List<String>>>()

    /** package -> full history (version endpoint, up to several MB). */
    private val historyCache = ConcurrentHashMap<String, List<Build>>()

    // ------------------------------------------------------------------
    // Public API
    // ------------------------------------------------------------------

    /**
     * Version history of [packageName], newest first. Empty when the mirror
     * does not know the app or is unreachable.
     */
    suspend fun versions(packageName: String): List<AppVersion> =
        withContext(dispatcherProvider.io) {
            latest(packageName, maxAge = VERSIONS_TTL).map { it.version }
        }

    /** Bulk lookup used by the update scan — parallel but bounded. */
    suspend fun versionsFor(packageNames: Collection<String>): Map<String, List<AppVersion>> =
        coroutineScope {
            packageNames.distinct().map { pkg ->
                async(dispatcherProvider.io) {
                    requestGate.withPermit {
                        pkg to runCatching { versions(pkg) }.getOrDefault(emptyList())
                    }
                }
            }.awaitAll()
                .filter { it.second.isNotEmpty() }
                .toMap()
        }

    /**
     * The signed download link of one build. Links expire, so a listing
     * older than [LINK_TTL] is fetched again first.
     */
    suspend fun resolveDownload(packageName: String, versionCode: Long): DownloadSpec? =
        withContext(dispatcherProvider.io) {
            // The latest build is what nearly every install wants; the full
            // history (large for big apps) is only read for older builds.
            val build = latest(packageName, maxAge = LINK_TTL)
                .firstOrNull { it.version.versionCode == versionCode }
                ?: history(packageName, maxAge = LINK_TTL)
                    .firstOrNull { it.version.versionCode == versionCode }
                ?: return@withContext null
            val bundle = build.version.artifactType == ArtifactType.APK_SET
            DownloadSpec(
                url = build.url,
                fileName = "$packageName-$versionCode." + if (bundle) "xapk" else "apk",
                sizeBytes = build.version.size,
                isBundle = bundle,
            )
        }

    /**
     * Store screenshots of [packageName] (full size, in order) — the backup
     * gallery when Google Play's pages give none. Empty when unknown.
     */
    suspend fun screenshots(packageName: String): List<String> =
        withContext(dispatcherProvider.io) {
            val now = System.currentTimeMillis()
            screenshotCache[packageName]?.takeIf { now - it.first < VERSIONS_TTL }?.let { return@withContext it.second }
            val body = fetch(detailUrl(packageName)) ?: return@withContext emptyList()
            val shots = SCREENSHOT_URL.findAll(body)
                .mapNotNull { m -> m.groupValues[2].toIntOrNull()?.let { it to m.groupValues[1] } }
                .distinctBy { it.first }
                .sortedBy { it.first }
                .map { (_, base) -> "$base?fakeurl=1&type=.jpg" }
                .toList()
            screenshotCache[packageName] = now to shots
            shots
        }

    /** True when the mirror answers at all (used for honest status UI). */
    suspend fun isReachable(): Boolean = withContext(dispatcherProvider.io) {
        fetch(detailUrl("com.android.chrome")) != null
    }

    // ------------------------------------------------------------------

    private fun latest(packageName: String, maxAge: Long): List<Build> =
        cached(latestCache, packageName, maxAge, detailUrl(packageName))

    private fun history(packageName: String, maxAge: Long): List<Build> =
        cached(historyCache, packageName, maxAge, "$API/m/v3/cms/app_version?hl=en-US&package_name=$packageName")

    private fun cached(
        cache: ConcurrentHashMap<String, List<Build>>,
        packageName: String,
        maxAge: Long,
        url: String,
    ): List<Build> {
        val now = System.currentTimeMillis()
        cache[packageName]?.let { hit ->
            if (hit.isNotEmpty() && now - hit.first().fetchedAt < maxAge) return hit
        }
        val body = fetch(url) ?: return cache[packageName].orEmpty()
        val parsed = parseBuilds(packageName, body, now)
        if (parsed.isNotEmpty()) cache[packageName] = parsed
        return parsed
    }

    private fun detailUrl(packageName: String) =
        "$API/m/v3/app/detail?hl=en-US&package_name=$packageName"

    private fun fetch(url: String): String? =
        try {
            val abis = android.os.Build.SUPPORTED_ABIS.joinToString(",").ifEmpty { "arm64-v8a" }
            val request = Request.Builder().url(url).get()
                .header("x-sv", android.os.Build.VERSION.SDK_INT.toString())
                .header("x-abis", abis)
                .header("x-gp", "1")
                .build()
            http.newCall(request).execute().use { r ->
                if (r.isSuccessful) r.body?.bytes()?.toString(Charsets.ISO_8859_1) else null
            }
        } catch (e: IOException) {
            null
        }

    // ------------------------------------------------------------------
    // Parsing
    // ------------------------------------------------------------------

    /**
     * The listing is a binary message; its download links are plain text
     * inside it. Each link's "c" parameter holds the build's metadata:
     * "1|CATEGORY|base64(dev=…&t=apk|xapk&s=size&vn=name&vc=code)".
     * One build may be listed as APK and XAPK: the plain APK wins.
     */
    private fun parseBuilds(packageName: String, body: String, now: Long): List<Build> {
        val byCode = LinkedHashMap<Long, Build>()
        for (match in DOWNLOAD_URL.findAll(body)) {
            val url = match.value
            val meta = metaOf(url) ?: continue
            if (meta["pkg"] != null && meta["pkg"] != packageName) continue
            val code = meta["vc"]?.toLongOrNull() ?: continue
            val bundle = meta["t"].equals("xapk", ignoreCase = true) ||
                match.groupValues[1].equals("XAPK", ignoreCase = true)
            val existing = byCode[code]
            if (existing != null && (bundle || existing.version.artifactType == ArtifactType.APK)) continue
            byCode[code] = Build(
                version = AppVersion(
                    packageName = packageName,
                    versionCode = code,
                    versionName = meta["vn"]?.takeIf { it.isNotBlank() } ?: "v$code",
                    source = SOURCE_APKPURE,
                    size = meta["s"]?.toLongOrNull(),
                    downloadUrl = "", // resolved fresh at download time
                    sha256 = null,
                    minSdk = null,
                    targetSdk = null,
                    addedAt = null,
                    artifactType = if (bundle) ArtifactType.APK_SET else ArtifactType.APK,
                    signer = null,
                    nativeCode = emptyList(),
                ),
                url = url,
                fetchedAt = now,
            )
        }
        return byCode.values.sortedByDescending { it.version.versionCode }.take(VERSIONS_LIMIT)
    }

    private fun metaOf(url: String): Map<String, String>? = runCatching {
        val query = url.substringAfter('?', "")
        val params = query.split('&').associate {
            it.substringBefore('=') to URLDecoder.decode(it.substringAfter('=', ""), "UTF-8")
        }
        val encoded = params["c"]?.split('|')?.getOrNull(2) ?: return null
        val decoded = String(Base64.getUrlDecoder().decode(padded(encoded.replace('+', '-').replace('/', '_'))))
        val meta = decoded.split('&').associate {
            it.substringBefore('=') to URLDecoder.decode(it.substringAfter('=', ""), "UTF-8")
        }.toMutableMap()
        params["_p"]?.let { p ->
            runCatching { String(Base64.getUrlDecoder().decode(padded(p))) }.getOrNull()
                ?.let { meta["pkg"] = it }
        }
        meta
    }.getOrNull()

    private fun padded(s: String): String = s.trimEnd('=') + "=".repeat((4 - s.trimEnd('=').length % 4) % 4)

    // ------------------------------------------------------------------

    private companion object {
        const val API = "https://api.pureapk.com"
        const val VERSIONS_LIMIT = 12
        const val VERSIONS_TTL = 6 * 60 * 60 * 1000L
        /** Signed links live about a day; refresh well before that. */
        const val LINK_TTL = 60 * 60 * 1000L

        /** ".../screen-3.jpg" — group 1: the image without query, group 2: its index. */
        val SCREENSHOT_URL = Regex("""(https://image\.winudf\.com/v2/image1/[A-Za-z0-9_=-]+/screen-(\d+)\.jpg)""")

        val DOWNLOAD_URL = Regex("""https://download\.pureapk\.com/b/([A-Za-z]+)/[A-Za-z0-9._~%/?=&|+-]+""")
    }
}
